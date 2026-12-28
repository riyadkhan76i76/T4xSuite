package dev.t4xsuite.proxy

import android.content.Context
import android.content.Intent
import android.net.VpnService
import dev.t4xsuite.core.NativeCore
import dev.t4xsuite.core.ReactorTelemetry
import java.net.Socket
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import com.google.gson.Gson

/** Process-scoped owner for the explicit, loopback-only proxy session. */
object ProxyRuntime : LocalProxy.Listener {
    // Bound listener-driven snapshot checks even when the displayed content stays unchanged.
    internal const val NOTIFICATION_THROTTLE_MS = 250L

    private val runtimeLock = Any()
    private val listeners = CopyOnWriteArraySet<LocalProxy.Listener>()
    @Volatile private var applicationContext: Context? = null
    @Volatile private var localProxy: LocalProxy? = null
    @Volatile private var matchReplaceRules: List<MatchReplaceRule> = emptyList()
    @Volatile private var interceptRules: InterceptRuleConfig = InterceptRuleConfig().snapshot()
    @Volatile private var vpnOwner: VpnService? = null
    @Volatile private var reactorHandle = 0L
    @Volatile var isVpnRunning = false
        internal set
    @Volatile var socketProtector: ((Socket) -> Boolean)? = null
        internal set(value) {
            field = value
            localProxy?.setSocketProtector(value)
        }
    @Volatile private var vpnStartingFlag = false
    @Volatile var lastError: String? = null
        private set

    /** Initializes the singleton lazily and returns the process-scoped runtime. */
    fun get(context: Context): ProxyRuntime {
        synchronized(runtimeLock) {
            val app = context.applicationContext
            applicationContext = app
            if (localProxy == null) {
                val prefs = app.getSharedPreferences("t4x_match_replace", Context.MODE_PRIVATE)
                matchReplaceRules = if (!prefs.contains("initialized")) {
                    MatchReplaceEngine.defaultStarterRules().also {
                        prefs.edit().putString("rules", Gson().toJson(it)).putBoolean("initialized", true).apply()
                    }
                } else runCatching {
                    val json = prefs.getString("rules", "[]") ?: "[]"
                    // Gson escapes HTML-sensitive characters; allow all 64 maximum-size rules to reload.
                    require(json.length <= 2 * 1024 * 1024)
                    val loaded = Gson().fromJson(json, Array<MatchReplaceRule>::class.java).toList()
                    require(MatchReplaceEngine.validateRules(loaded) == null)
                    loaded
                }.getOrDefault(emptyList())
                matchReplaceRules = java.util.Collections.unmodifiableList(matchReplaceRules.toList())
                interceptRules = runCatching {
                    val json = app.getSharedPreferences("t4x_intercept_rules", Context.MODE_PRIVATE).getString("config", null)
                    if (json == null) InterceptRuleConfig().snapshot() else {
                        // Six 128 × 512 filters may expand sixfold through Gson escaping.
                        require(json.length <= 3 * 1024 * 1024)
                        Gson().fromJson(json, InterceptRuleConfig::class.java).snapshot()
                    }
                }.getOrElse { InterceptRuleConfig().snapshot() }
                localProxy = LocalProxy(this, File(app.cacheDir, "t4x_history_spool")).apply {
                    matchReplaceRules = this@ProxyRuntime.matchReplaceRules
                    interceptRules = this@ProxyRuntime.interceptRules
                }
            }
        }
        return this
    }

    fun getMatchReplaceRules(): List<MatchReplaceRule> = matchReplaceRules

    fun getInterceptRules(): InterceptRuleConfig = interceptRules

    fun saveInterceptRules(context: Context, config: InterceptRuleConfig) {
        synchronized(runtimeLock) {
            get(context)
            val snapshot = config.snapshot()
            context.applicationContext.getSharedPreferences("t4x_intercept_rules", Context.MODE_PRIVATE).edit()
                .putString("config", Gson().toJson(snapshot)).apply()
            interceptRules = snapshot
            localProxy?.interceptRules = snapshot
        }
        notifyChanged()
    }

    fun resolveAllPaused(drop: Boolean): Int = proxy.resolveAllPaused(drop)

    fun saveMatchReplaceRules(context: Context, rules: List<MatchReplaceRule>) {
        synchronized(runtimeLock) {
            get(context)
            val snapshot = java.util.Collections.unmodifiableList(rules.toList())
            require(MatchReplaceEngine.validateRules(snapshot) == null) { MatchReplaceEngine.validateRules(snapshot).orEmpty() }
            context.applicationContext.getSharedPreferences("t4x_match_replace", Context.MODE_PRIVATE).edit()
                .putString("rules", Gson().toJson(snapshot)).putBoolean("initialized", true).apply()
            matchReplaceRules = snapshot
            localProxy?.matchReplaceRules = snapshot
        }
        notifyChanged()
    }

    fun toggleMatchReplaceRule(context: Context, id: String) = synchronized(runtimeLock) {
        get(context)
        saveMatchReplaceRules(context, matchReplaceRules.map { if (it.id == id) it.copy(enabled = !it.enabled) else it })
    }

    fun deleteMatchReplaceRule(context: Context, id: String) = synchronized(runtimeLock) {
        get(context)
        saveMatchReplaceRules(context, matchReplaceRules.filterNot { it.id == id })
    }

    fun addListener(listener: LocalProxy.Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: LocalProxy.Listener) {
        listeners.remove(listener)
    }

    @Synchronized
    fun startProxy(context: Context, inspectionCa: CertificateAuthorityCore.Identity?) {
        val app = context.applicationContext
        get(app)
        val proxy = requireNotNull(localProxy)
        var startedHere = false
        lastError = null
        try {
            if (!proxy.running) {
                proxy.start(inspectionCa)
                startedHere = true
            }
            val serviceIntent = Intent(app, T4xProxyService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) app.startForegroundService(serviceIntent)
            else app.startService(serviceIntent)
            notifyChanged()
        } catch (failure: Throwable) {
            if (startedHere) proxy.stop()
            recordError(failure)
            throw failure
        }
    }

    @Synchronized
    fun stopProxy(context: Context) {
        get(context.applicationContext)
        localProxy?.stop()
        stopVpn(context)
        context.applicationContext.stopService(Intent(context.applicationContext, T4xProxyService::class.java))
        T4xNotification.cancel(context.applicationContext)
        notifyChanged()
    }

    @Synchronized
    fun stopVpn(context: Context) {
        val app = context.applicationContext
        T4xVpnService.activeInstance?.shutdownVpn()
        // Even if the service instance was already gone, no stale reactor handle
        // or redirect lookup may survive this explicit stop.
        detachReactor()
        socketProtector = null
        vpnOwner = null
        isVpnRunning = false
        vpnStartingFlag = false
        val stop = Intent(app, T4xVpnService::class.java).setAction(T4xVpnService.ACTION_STOP)
        // Also cancel a queued start whose service has not reached onCreate yet.
        runCatching { app.startService(stop) }
        app.stopService(stop)
        notifyChanged()
    }

    private val proxy: LocalProxy
        get() = requireNotNull(localProxy) { "ProxyRuntime has not been initialized" }

    val running: Boolean get() = proxy.running
    val vpnRunning: Boolean get() = isVpnRunning
    val vpnStarting: Boolean get() = vpnStartingFlag
    val port: Int get() = proxy.port
    val interceptHttp: Boolean get() = proxy.interceptHttp
    val interceptResponses: Boolean get() = proxy.interceptResponses
    val tlsInspection: Boolean get() = proxy.tlsInspection
    val historyGeneration: Long get() = proxy.historyGeneration

    fun setIntercept(enabled: Boolean) = proxy.setIntercept(enabled)
    fun setInterceptResponses(enabled: Boolean) = proxy.setInterceptResponses(enabled)
    fun setTlsInspection(enabled: Boolean, ca: CertificateAuthorityCore.Identity? = null) {
        if (ca == null) proxy.setTlsInspection(enabled)
        else proxy.setTlsInspection(enabled, ca)
        if (running && !isVpnRunning) applicationContext?.let { T4xNotification.requestUpdate(it) }
    }

    fun history(): List<ProxyExchange> = proxy.history()
    fun historyExchange(id: Long): ProxyExchange? = proxy.historyExchange(id)
    fun historyBytes(): Long = proxy.historyBytes()
    fun removeHistoryExchange(id: Long): Boolean = proxy.removeHistoryExchange(id)
    fun restoreHistory(newestFirst: List<ProxyExchange>, expectedGeneration: Long): Int? =
        proxy.restoreHistory(newestFirst, expectedGeneration)
    fun clearHistory() = proxy.clearHistory()
    fun pending(): List<InterceptedRequest> = proxy.pending()
    fun pendingResponses(): List<InterceptedResponse> = proxy.pendingResponses()
    fun materialize(row: ProxyExchange): ProxyExchange = proxy.materialize(row)
    fun searchHistoryBodies(rows: List<ProxyExchange>, query: String): Set<Long> = proxy.searchHistoryBodies(rows, query)
    fun loadBody(ref: HistoryBodyRef): ByteArray = proxy.loadBody(ref)
    fun loadBodyChunk(ref: HistoryBodyRef, offset: Int, maxBytes: Int = WorkbenchTools.CHUNK_BYTES): ByteArray =
        proxy.loadBodyChunk(ref, offset, maxBytes)
    fun loadBodyPrefix(ref: HistoryBodyRef, maxBytes: Int): ByteArray = proxy.loadBodyPrefix(ref, maxBytes)
    fun prettyCompressedPrefix(ref: HistoryBodyRef, headers: String, wireSize: Int = ref.length): String? =
        proxy.prettyCompressedPrefix(ref, headers, wireSize)

    @Synchronized
    fun startVpn(context: Context) {
        val app = context.applicationContext
        get(app)
        vpnStartingFlag = true
        isVpnRunning = false
        lastError = null
        notifyChanged()
        try {
            val intent = Intent(app, T4xVpnService::class.java).setAction(T4xVpnService.ACTION_START)
            app.startService(intent)
        } catch (failure: Throwable) {
            vpnStartingFlag = false
            recordError(failure)
            throw failure
        }
    }

    internal fun attachVpnService(service: VpnService) {
        get(service.applicationContext)
        vpnOwner = service
        socketProtector = { socket: Socket -> service.protect(socket) }
        vpnStartingFlag = false
        isVpnRunning = true
        lastError = null
        notifyChanged()
    }

    /** Installs the reactor's one-shot original-destination lookup for redirected TCP flows. */
    @Synchronized
    internal fun attachReactor(handle: Long) {
        reactorHandle = handle
        localProxy?.sessionLookup = if (handle == 0L) null else { port ->
            NativeCore.takeSessionInfo(handle, port)
        }
    }

    /** Clears both the handle and the lambda that could still reference its SessionTable. */
    @Synchronized
    internal fun detachReactor() {
        localProxy?.sessionLookup = null
        reactorHandle = 0L
    }

    /** Latest packed TUN counters; zero/JVM-only builds simply report null. */
    val transportTelemetry: ReactorTelemetry?
        get() = NativeCore.reactorTelemetry(reactorHandle)

    internal fun detachVpnService(service: VpnService) {
        if (vpnOwner === service) {
            vpnOwner = null
            socketProtector = null
            isVpnRunning = false
            vpnStartingFlag = false
            detachReactor()
            notifyChanged()
        }
    }

    internal fun vpnStartFailed(failure: Throwable) {
        vpnStartingFlag = false
        isVpnRunning = false
        recordError(failure)
    }

    internal fun recordError(failure: Throwable) {
        lastError = failure.message?.takeIf { it.isNotBlank() } ?: failure.toString()
        notifyChanged()
    }

    fun notifyChanged() {
        changed()
    }

    override fun changed() {
        listeners.forEach { listener -> runCatching { listener.changed() } }
        scheduleNotificationUpdate()
    }

    override fun waiting(request: InterceptedRequest) {
        listeners.forEach { listener -> runCatching { listener.waiting(request) } }
        scheduleNotificationUpdate()
    }

    override fun waiting(response: InterceptedResponse) {
        listeners.forEach { listener -> runCatching { listener.waiting(response) } }
        scheduleNotificationUpdate()
    }

    private fun scheduleNotificationUpdate() {
        if (localProxy?.running != true && !isVpnRunning) return
        applicationContext?.let { T4xNotification.requestStatsUpdate(it) }
    }
}
