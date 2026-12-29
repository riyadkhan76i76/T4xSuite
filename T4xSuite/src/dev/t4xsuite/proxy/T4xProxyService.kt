package dev.t4xsuite.proxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import dev.t4xsuite.ui.ProxyActivity

/** Foreground owner for the process-scoped loopback proxy. */
class T4xProxyService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        T4xNotification.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            // A foreground-service start must be promoted immediately on every command.
            startForegroundNow()
            if (intent?.action == ACTION_STOP_PROXY) {
                ProxyRuntime.stopProxy(this)
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
        } catch (failure: Throwable) {
            ProxyRuntime.recordError(failure)
            ProxyRuntime.stopProxy(this)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        ProxyRuntime.stopProxy(this)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        stopForegroundCompat()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNow() {
        val (notification, content) = T4xNotification.build(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
        T4xNotification.setProxyForeground(true)
        T4xNotification.posted(content)
    }

    /** Detach only while the VPN still owns the shared card; otherwise remove it. */
    private fun stopForegroundCompat() {
        if (!foregroundStarted) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { stopForegroundCompat() }
            return
        }
        foregroundStarted = false
        T4xNotification.setProxyForeground(false)
        if (T4xNotification.isVpnForeground() && ProxyRuntime.get(applicationContext).vpnRunning) {
            stopForeground(STOP_FOREGROUND_DETACH)
            T4xNotification.requestUpdate(this)
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            T4xNotification.cancel(this)
        }
    }

    companion object {
        const val ACTION_STOP_PROXY = "dev.t4xsuite.proxy.action.STOP_PROXY"
        const val NOTIFICATION_ID = T4xNotification.ID
    }
}

/**
 * One silent foreground card shared by the loopback proxy and selected-app VPN.
 * Notifications are built and posted on the main thread; no LocalProxy/reactor
 * lock is held while notifying, and a monotonic revision rejects stale updates.
 */
internal object T4xNotification {
    const val ID = 0x5458
    private const val CHANNEL_ID = "t4xsuite_proxy"
    private const val CHANNEL_NAME = "T4X-SUITE proxy & VPN"
    private const val VPN_STATUS = "IPv4/IPv6 TCP/UDP capture is active"
    private const val CONTENT_REQUEST = 4101
    private const val STOP_REQUEST = 4102

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var requestedRevision = 0L
    private var appliedRevision = 0L
    private var proxyForeground = false
    private var vpnForeground = false
    private val updates = NotificationUpdates(ProxyRuntime.NOTIFICATION_THROTTLE_MS)
    private var pendingStats: Runnable? = null

    private data class Snapshot(
        val proxyReady: Boolean,
        val proxyPort: Int,
        val requests: Int,
        val responses: Int,
        val tlsInspection: Boolean,
        val vpnActive: Boolean,
        val telemetry: dev.t4xsuite.core.ReactorTelemetry?,
    )

    fun ensureChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
            description = "Silent loopback proxy and selected-app VPN status"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun setProxyForeground(active: Boolean) {
        synchronized(lock) { proxyForeground = active; resetLocked() }
    }

    fun setVpnForeground(active: Boolean) {
        synchronized(lock) { vpnForeground = active; resetLocked() }
    }

    private fun resetLocked() {
        appliedRevision = ++requestedRevision
        pendingStats?.let { main.removeCallbacks(it) }
        pendingStats = null
        updates.reset()
    }

    fun posted(content: NotificationContent, revision: Long? = null) {
        synchronized(lock) {
            if (revision == null || revision == appliedRevision) updates.posted(content, SystemClock.uptimeMillis())
        }
    }

    fun isProxyForeground(): Boolean = synchronized(lock) { proxyForeground }

    fun isVpnForeground(): Boolean = synchronized(lock) { vpnForeground }

    /** One trailing read of current state for both proxy callbacks and the VPN health poll. */
    fun requestStatsUpdate(app: Context) {
        synchronized(lock) {
            if (pendingStats != null || (!proxyForeground && !vpnForeground)) return
            val task = object : Runnable {
                override fun run() {
                    val revision = synchronized(lock) {
                        if (pendingStats !== this) return
                        val now = SystemClock.uptimeMillis()
                        // A foreground or explicit refresh may have advanced the deadline.
                        val delay = updates.delayMillis(now)
                        if (delay > 0) {
                            main.postDelayed(this, delay)
                            return
                        }
                        pendingStats = null
                        updates.checked(now)
                        ++requestedRevision
                    }
                    if (ProxyRuntime.running || ProxyRuntime.vpnRunning) publish(app, revision)
                }
            }
            pendingStats = task
            main.postDelayed(task, updates.delayMillis(SystemClock.uptimeMillis()))
        }
    }

    /** Coalesces background refreshes onto the main thread without a stale overwrite. */
    fun requestUpdate(context: Context) {
        val app = context.applicationContext
        val revision = synchronized(lock) { ++requestedRevision }
        if (Looper.myLooper() == Looper.getMainLooper()) publish(app, revision)
        else main.post { publish(app, revision) }
    }

    private fun publish(app: Context, revision: Long) {
        synchronized(lock) {
            if (revision <= appliedRevision) return
            appliedRevision = revision
            if (!proxyForeground && !vpnForeground) return
        }
        val content = content(app)
        synchronized(lock) {
            if (revision != appliedRevision || !updates.changed(content)) return
        }
        val notification = build(app, content)
        app.getSystemService(NotificationManager::class.java).notify(ID, notification)
        posted(content, revision)
    }

    /** Shared shutdown: clears pending revisions and removes the card if no service owns it. */
    fun cancel(context: Context) {
        val app = context.applicationContext
        synchronized(lock) { resetLocked() }
        main.post {
            val remove = synchronized(lock) { !proxyForeground && !vpnForeground }
            if (remove) app.getSystemService(NotificationManager::class.java).cancel(ID)
        }
    }

    /** Foreground promotion always builds a fresh card, even when a sibling owns the same ID. */
    fun build(context: Context): Pair<Notification, NotificationContent> {
        val content = content(context)
        return build(context, content) to content
    }

    private fun content(context: Context): NotificationContent {
        val snapshot = snapshot(context)
        val paused = snapshot.requests + snapshot.responses
        val proxyLine = "127.0.0.1:${snapshot.proxyPort} · $paused paused"
        val telemetry = snapshot.telemetry
        val counters = if (telemetry == null) "" else
            " · ↓${humanBytes(telemetry.txBytes)} ↑${humanBytes(telemetry.rxBytes)}" +
                " · ${telemetry.activeTcp} TCP/${telemetry.activeUdp} UDP"
        val traffic = if (telemetry == null) "" else
            " · ↓${humanBytes(telemetry.txBytes)} ↑${humanBytes(telemetry.rxBytes)}"
        val vpnText = "$VPN_STATUS$counters"
        val title: String
        val text: String
        val details: String
        when {
            snapshot.proxyReady && snapshot.vpnActive -> {
                title = "T4X-SUITE VPN & local proxy"
                text = proxyLine + traffic
                details = "$proxyLine\n$vpnText"
            }
            snapshot.proxyReady -> {
                title = "T4X-SUITE local proxy"
                text = proxyLine
                details = "$proxyLine\nPaused: ${snapshot.requests} request(s), ${snapshot.responses} response(s)\n" +
                    "HTTPS inspection: ${if (snapshot.tlsInspection) "On" else "Off"}"
            }
            snapshot.vpnActive -> {
                title = "T4X-SUITE selected-app VPN"
                text = vpnText
                details = vpnText
            }
            else -> {
                title = "T4X-SUITE local proxy"
                text = "Proxy stopped"
                details = "Proxy stopped"
            }
        }
        return NotificationContent(title, text, details)
    }

    private fun build(context: Context, content: NotificationContent): Notification {
        val appIcon = context.resources.getIdentifier("ic_t4xsuite", "drawable", context.packageName)
        val pauseIcon = context.resources.getIdentifier("ic_liquid_pause", "drawable", context.packageName)
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(appIcon)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(Notification.BigTextStyle().bigText(content.details))
            .setContentIntent(contentIntent(context))
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(context, pauseIcon),
                "Stop", stopIntent(context)).build())
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun snapshot(context: Context): Snapshot {
        val runtime = ProxyRuntime.get(context)
        val proxyReady = runtime.running && runtime.port > 0
        val vpnActive = runtime.vpnRunning
        return Snapshot(
            proxyReady = proxyReady,
            proxyPort = if (proxyReady) runtime.port else 0,
            requests = if (proxyReady) runtime.pending().size else 0,
            responses = if (proxyReady) runtime.pendingResponses().size else 0,
            tlsInspection = proxyReady && runtime.tlsInspection,
            vpnActive = vpnActive,
            telemetry = if (vpnActive) runtime.transportTelemetry else null,
        )
    }

    private fun contentIntent(context: Context): PendingIntent {
        val intent = Intent(context, ProxyActivity::class.java)
            .putExtra(ProxyActivity.EXTRA_ROUTE, ProxyActivity.ROUTE_PROXY)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(context, CONTENT_REQUEST, intent, pendingFlags())
    }

    private fun stopIntent(context: Context): PendingIntent {
        val intent = Intent(context, T4xProxyService::class.java).setAction(T4xProxyService.ACTION_STOP_PROXY)
        return PendingIntent.getService(context, STOP_REQUEST, intent, pendingFlags())
    }

    private fun pendingFlags() = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun humanBytes(value: Long): String = when {
        value >= 1L shl 30 -> String.format(java.util.Locale.ROOT, "%.1f GiB", value / (1L shl 30).toDouble())
        value >= 1L shl 20 -> String.format(java.util.Locale.ROOT, "%.1f MiB", value / (1L shl 20).toDouble())
        value >= 1L shl 10 -> String.format(java.util.Locale.ROOT, "%.1f KiB", value / (1L shl 10).toDouble())
        else -> "$value B"
    }
}
