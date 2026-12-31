package dev.t4xsuite.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.net.Uri
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.ServiceWorkerController
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceError
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import dev.t4xsuite.proxy.InterceptedRequest
import dev.t4xsuite.proxy.InterceptedResponse
import dev.t4xsuite.proxy.InterceptRuleConfig
import dev.t4xsuite.proxy.InterceptPatternMode
import dev.t4xsuite.proxy.InterceptScope
import dev.t4xsuite.proxy.LocalProxy
import dev.t4xsuite.proxy.MatchReplaceEngine
import dev.t4xsuite.proxy.MatchReplaceRule
import dev.t4xsuite.proxy.MatchReplaceType
import dev.t4xsuite.proxy.ProxyRuntime
import dev.t4xsuite.proxy.AppScopeStore
import dev.t4xsuite.proxy.CaptureMode
import dev.t4xsuite.proxy.ProxyExchange
import dev.t4xsuite.proxy.AndroidCaVault
import dev.t4xsuite.proxy.HttpMessageEditor
import dev.t4xsuite.proxy.PlainHttpRequest
import dev.t4xsuite.proxy.RepeaterClient
import dev.t4xsuite.proxy.SitemapEngine
import dev.t4xsuite.proxy.WorkbenchTools
import dev.t4xsuite.ai.AiAppDataBridge
import dev.t4xsuite.ai.AiContextBuilder
import dev.t4xsuite.ai.AiSessionState
import dev.t4xsuite.ai.AiWindowController
import dev.t4xsuite.ai.AiVault
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executor


private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT

/** The browser and proxy are opt-in and share one process-local session. */
class ProxyActivity : Activity(), LocalProxy.Listener {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val proxy by lazy { ProxyRuntime.get(applicationContext) }
    private val caVault by lazy { AndroidCaVault(this) }
    private var route: Route = Route.BROWSER
    private var web: WebView? = null
    private var browserFileChooserCallback: ValueCallback<Array<Uri>>? = null
    private val browserDownloads = mutableSetOf<BrowserDownload>()
    private val browserDownloadDialogs = mutableSetOf<AlertDialog>()
    private var browserDownloadEpoch = 0L
    private var aboutWeb: WebView? = null
    private var address: EditText? = null
    private var browserLoadedUrl: String? = null
    private var browserAddressEdited = false
    private var settingBrowserAddress = false
    private var welcomeActive = true
    private var browserEmptyPage = true
    private var contentFrame: FrameLayout? = null
    private var root: LinearLayout? = null
    private var updateAboutRouteWidth: (() -> Unit)? = null
    private var refreshBrowserAddressUi: (() -> Unit)? = null
    private var aiSessionState = AiSessionState()
    private var aiBridge = AiActivityBridge()
    private var aiController: AiWindowController? = null
    private var tagOverlay: TagOverlayController? = null
    private var browserStatus: TextView? = null
    private var browserProxyStatus: TextView? = null
    private enum class SearchEngine(val label: String, val icon: String, val searchUrl: String) {
        GOOGLE("Google", "ic_engine_google", "https://www.google.com/search?q="),
        DUCKDUCKGO("DuckDuckGo", "ic_engine_duckduckgo", "https://duckduckgo.com/?q="),
        BRAVE("Brave", "ic_engine_brave", "https://search.brave.com/search?q=")
    }
    private var selectedSearchEngine = SearchEngine.GOOGLE
    private var browserEngine: TextView? = null
    private var browserRefresh: View? = null
    private var browserSource: TextView? = null
    private var browserSourceEpoch = 0L
    private var browserSourceDialog: AlertDialog? = null
    private var browserSourcePending = false
    private val browserSourceTimeout = Runnable {
        if (browserSourcePending) { invalidateBrowserSource(); toast("Source inspection timed out. Try again after the page loads.") }
    }
    private var browserProgress: ProgressBar? = null
    private class BrowserDataReset(val setControlsEnabled: (Boolean) -> Unit) {
        var waitingForBlank = true
    }
    private var browserDataReset: BrowserDataReset? = null
    private var browserWelcomeHtml = ""
    private var browserWelcomeAfterBlank = false
    private var browserWelcomeHistoryPending = false
    private var browserFireReset = false
    private var browserNavigationEpoch = 0L
    private var browserFireOverlay: BrowserFireOverlay? = null
    private var finishBrowserFireReset: (() -> Unit)? = null
    private var pausedRows: LinearLayout? = null
    private var queueLabel: TextView? = null
    private enum class ProxySection(val label: String, val icon: String) {
        CONFIG("Config", "wrench"), REQUEST("Request", "proxy"), SITEMAP("Sitemap", "sitemap")
    }
    private var proxySection = ProxySection.CONFIG
    private val proxySections = linkedMapOf<ProxySection, View>()
    private class ProxyPill(val target: FrameLayout, val surface: HubUiController.HubSurface,
                            val caption: TextView, val icon: ImageView, var progress: Float = 0f,
                            var animator: ValueAnimator? = null)
    private val proxyPills = linkedMapOf<ProxySection, ProxyPill>()
    // Activity-local opt-in: intentionally absent from preferences and saved state.
    private var sitemapEnabled = false
    private var sitemapEngine: SitemapEngine? = null
    private var sitemapFuture: java.util.concurrent.Future<*>? = null
    private var sitemapHistoryFuture: java.util.concurrent.Future<*>? = null
    private val sitemapEpoch = java.util.concurrent.atomic.AtomicLong()
    private val sitemapWorker = java.util.concurrent.ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1), { r -> Thread(r, "t4xsuite-sitemap").apply { isDaemon = true } })
    private val sitemapDialogs = mutableSetOf<AlertDialog>()
    private val sitemapHistoryWorker = java.util.concurrent.ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1), { r -> Thread(r, "t4xsuite-sitemap-history").apply { isDaemon = true } })
    private var sitemapHistoryDirty = false
    private var sitemapBindingTarget = false
    private val sitemapProgress = java.util.concurrent.atomic.AtomicReference<Pair<Long, dev.t4xsuite.proxy.SitemapSnapshot>?>()
    private val sitemapPublishPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val sitemapPublish = Runnable {
        sitemapPublishPending.set(false)
        sitemapProgress.getAndSet(null)?.let { (epoch, snapshot) ->
            if (sessionAlive.get() && sitemapEnabled && sitemapEpoch.get() == epoch && snapshot.revision >= (sitemapResult?.revision ?: -1)) {
                sitemapResult = snapshot
                setSitemapStatus("ON · listening" + snapshot.warnings.joinToString(" · ", prefix = if (snapshot.warnings.isEmpty()) "" else " · "))
                renderSitemap()
            }
        }
    }
    private var sitemapTarget: EditText? = null
    private var sitemapToggle: android.widget.Switch? = null
    private var sitemapStatus: TextView? = null
    private var sitemapStatusMessage = "OFF · no discovery"
    private var sitemapMatchingCount = 0
    private var sitemapFiltersButton: TextView? = null
    private var sitemapRows: LinearLayout? = null
    private var sitemapResult: SitemapEngine.Result? = null
    private var sitemapFilter = SitemapEngine.Filter()
    private val sitemapExpanded = mutableSetOf("/")
    private var sitemapVisibleLimit = 200
    private var interceptRulesButton: TextView? = null
    private var dropAllButton: TextView? = null
    private var forwardAllButton: TextView? = null
    private enum class PauseFilter { ALL, REQUEST, RESPONSE }
    private var pauseFilter = PauseFilter.ALL
    private val pauseFilterButtons = linkedMapOf<PauseFilter, TextView>()
    private val pauseCards = linkedMapOf<String, LinearLayout>()
    private var proxyCard: LinearLayout? = null
    private var matchReplaceRows: LinearLayout? = null
    private var matchReplaceCounter: TextView? = null
    private var renderedMatchReplaceRules: List<MatchReplaceRule>? = null
    // Explicit selected-app VPN scope and status.
    private val appScope by lazy { AppScopeStore.get(applicationContext) }
    private var captureBrowserButton: TextView? = null
    private var captureVpnButton: TextView? = null
    private var targetAppBar: LinearLayout? = null
    private var targetAppSummary: TextView? = null
    private var targetChromeWarning: TextView? = null
    private var targetAppPicker: AlertDialog? = null
    private val targetAppLabels = mutableMapOf<String, String>()
    // End capture-scope UI state.
    private var statusLabel: TextView? = null
    private var statusSubtitle: TextView? = null
    private var startButton: TextView? = null
    private var interceptButton: TextView? = null
    private var responseInterceptButton: TextView? = null
    private var tlsButton: TextView? = null
    private var pendingLabel: TextView? = null
    private var statusDot: View? = null
    private var caState: TextView? = null
    private var caExportButton: TextView? = null
    private val historyController = HistoryUiController(HistoryHost())
    private val sessionAlive = java.util.concurrent.atomic.AtomicBoolean(true)
    private val renderPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val waitingSwitchPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private var lastPauseFilterKey: String? = null
    private val interceptWorker = java.util.concurrent.ThreadPoolExecutor(1, 2, 15L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(32), { r -> Thread(r, "t4xsuite-intercept").apply { isDaemon = true } }).apply {
        allowCoreThreadTimeOut(true)
    }
    private val caWorker = java.util.concurrent.ThreadPoolExecutor(1, 1, 15L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(4), { r -> Thread(r, "t4xsuite-ca").apply { isDaemon = true } }).apply {
        allowCoreThreadTimeOut(true)
    }
    private val renderUpdate = Runnable {
        renderPending.set(false)
        if (!isFinishing && !isDestroyed) {
            if (route == Route.BROWSER) {
                if (proxyReady && !proxy.running) clearWebProxy()
                val running = proxy.running
                browserProxyStatus?.apply {
                    text = "•"
                    contentDescription = if (running) "Proxy active" else "Proxy stopped"
                    setTextColor(if (running) 0xFF76C182.toInt() else 0xFF8E9BAE.toInt())
                }
                updateLiveSitemap()
                tagOverlay?.onExchangesUpdated()
            } else {
                render(); updateLiveSitemap(); tagOverlay?.onExchangesUpdated()
            }
        }
    }
    private var browserButton: TextView? = null
    private var proxyTab: TextView? = null
    private var historyButton: TextView? = null
    private var repeaterButton: TextView? = null
    private var aboutButton: TextView? = null
    private var hubButton: TextView? = null
    private var hubController: HubUiController? = null
    private var repeaterEditor: EditText? = null
    private var repeaterResult: TextView? = null
    private var sendButton: TextView? = null
    private var repeaterSwitcher: LinearLayout? = null
    private var repeaterWorkspace: LinearLayout? = null
    private var repeaterRequestPanel: View? = null
    private var repeaterResponsePanel: View? = null
    private var repeaterRequestToggle: TextView? = null
    private var repeaterResponseToggle: TextView? = null
    private var repeaterSchemeButton: TextView? = null
    private var repeaterScheme: String
        get() = currentTab.scheme
        set(value) { currentTab.scheme = value }
    private var repeaterDockClearance = 0
    private enum class ResponseMode(val label: String) { PRETTY("Pretty"), RAW("Raw"), HEX("Hex"), RENDER("Render") }
    private class ResponseViews(
        val capture: RepeaterClient.Response,
        val renderSpannable: android.text.SpannedString,
        val decodedBitmap: android.graphics.Bitmap?,
        val imageContentDescription: String,
        val showHexAction: Boolean,
        val defaultMode: ResponseMode
    )
    private var repeaterResponseViews: ResponseViews?
        get() = currentTab.views
        set(value) { currentTab.views = value }
    private var repeaterDisplayedViews: ResponseViews? = null
    private var repeaterResponseMode: ResponseMode?
        get() = currentTab.mode
        set(value) { currentTab.mode = value }
    private val repeaterResponseTabs = linkedMapOf<ResponseMode, TextView>()
    private var repeaterMetricsTab: TextView? = null
    private var repeaterMetricsScroll: ScrollView? = null
    private var repeaterMetricsContent: LinearLayout? = null
    private var repeaterTextScroll: View? = null
    private var repeaterRenderScroll: View? = null
    private var repeaterRenderImage: ImageView? = null
    private var repeaterRenderText: TextView? = null
    private var repeaterRenderHex: TextView? = null
    private var repeaterResponseStatus: TextView? = null
    private var repeaterViewer: ChunkViewer? = null
    private var lastRunning: Boolean? = null
    private var lastPausedCount = -1
    private var hasCa = false
    private var caInstalled = false
    private var checkingUpdate = false
    private var appUpdateDialog: AlertDialog? = null
    private val liquid by lazy { LiquidUi(this) }
    private var repeaterCall: RepeaterClient.Call?
        get() = currentTab.call
        set(value) { currentTab.call = value }
    private var proxyReady = false
    private var routingGeneration = 0
    private var pendingUrl: String? = null

    companion object {
        const val EXTRA_ROUTE = "dev.t4xsuite.ui.ProxyActivity.ROUTE"
        const val ROUTE_PROXY = "PROXY"
        private const val POST_NOTIFICATIONS_REQUEST = 7401
        private const val VPN_CONSENT_REQUEST = 6301
        private const val REQUEST_BROWSER_FILE_CHOOSER = 6302
        private const val AUTO_UPDATE_RETRY_MS = 5L * 60 * 1000L
        // Process-wide so Activity recreation cannot immediately re-hit a failing endpoint.
        @Volatile private var autoUpdateRetryAfterMs = 0L
        // Process-owned cookie work survives Activity recreation. Clear Data invalidates snapshots.
        private val browserCookieLock = Any()
        private val browserCookieEpoch = java.util.concurrent.atomic.AtomicLong()
        private val browserCookiePending = java.util.concurrent.atomic.AtomicInteger()
        private val browserCookieWorker by lazy {
            android.os.Handler(android.os.HandlerThread("t4xsuite-browser-cookies").apply { start() }.looper)
        }
        private val browserCookieQueue = java.util.ArrayDeque<(() -> Unit) -> Unit>()

        private fun enqueueBrowserCookieWork(work: (() -> Unit) -> Unit) {
            browserCookiePending.incrementAndGet()
            browserCookieWorker.post {
                browserCookieQueue.addLast(work)
                if (browserCookieQueue.size == 1) runNextBrowserCookieWork()
            }
        }

        private fun runNextBrowserCookieWork() {
            val work = browserCookieQueue.peekFirst() ?: return
            val completed = java.util.concurrent.atomic.AtomicBoolean()
            val done = {
                if (completed.compareAndSet(false, true)) browserCookieWorker.post {
                    browserCookieQueue.removeFirst()
                    browserCookiePending.decrementAndGet()
                    runNextBrowserCookieWork()
                }
                Unit
            }
            try { work(done) } catch (_: Exception) { done() }
        }
    }

    // Retained workspace: RAM-only drafts/settings and transient private response spool handles.
    private class RepeaterTab(val id: Int) {
        var raw = ""; var scheme = "https"; var selection = 0
        var views: ResponseViews? = null; var mode: ResponseMode? = null
        var call: RepeaterClient.Call? = null; var responseSelected = false
        var metrics: RepeaterClient.RepeaterMetrics? = null; var showMetrics = false
        var status = "No response yet"; var message = "Send a request to see Pretty, Raw, Hex or a safe static Render preview."
        var color = 0
    }
    private data class CompareSlot(val label: String, val request: String, val response: String, val bytes: Int, val status: Int, val requestBytes: Int)
    private class WorkbenchState {
        val tabs = mutableListOf(RepeaterTab(1)); var selected = 1; var serial = 1
        var owner: java.lang.ref.WeakReference<ProxyActivity>? = null
        var restoreRepeater = false; var rotated = false
        var exitLandscape = false; var floatKb = false; var padVisible = false
        var lastLandscape: Boolean? = null
        val padGeometry = LiquidUi.HttpPadGeometry()
        var slotA: CompareSlot? = null; var slotB: CompareSlot? = null
    }
    private class RetainedActivityState(
        val workbench: WorkbenchState,
        val aiSessionState: AiSessionState,
        val aiBridge: AiActivityBridge,
    )
    private var workbench = WorkbenchState()
    private val currentTab get() = workbench.tabs.first { it.id == workbench.selected }
    private var repeaterTabStrip: LinearLayout? = null
    private var repeaterAiButton: android.widget.ImageButton? = null
    private var repeaterPanels: LinearLayout? = null
    private var rotateChip: TextView? = null
    private var bindingTab = false
    // Repeater presentation only: no traffic/session ownership in the floating shell.
    private var repeaterHeader: LinearLayout? = null
    private var repeaterTabScroll: HorizontalScrollView? = null
    private var repeaterControls: LinearLayout? = null
    private var repeaterControlScroll: HorizontalScrollView? = null
    private var repeaterPadHost: FrameLayout? = null
    private var repeaterPad: FrameLayout? = null
    private var repeaterChrome: ((Boolean, android.view.WindowInsets?) -> Unit)? = null
    private var repeaterToolbarSplit: Boolean? = null
    private var repeaterImeAnimating = false
    private var repeaterDownOutside = false
    private var repeaterDownX = 0f
    private var repeaterDownY = 0f
    // End Repeater presentation fields.
    private val searchWorker = java.util.concurrent.ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1), { r -> Thread(r, "t4xsuite-search").apply { isDaemon = true } })
    private val toolWorker = java.util.concurrent.ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(2), { r -> Thread(r, "t4xsuite-tools").apply { isDaemon = true } })
    private val toolDialogs = mutableSetOf<AlertDialog>()
    private val toolJobs = mutableMapOf<AlertDialog, java.util.concurrent.Future<*>>()
    private var intruderRun: RepeaterClient.FuzzRun? = null
    private var intruderDialog: AlertDialog? = null
    private var wordlistReceiver: ((String) -> Unit)? = null
    private val wordlistStream = java.util.concurrent.atomic.AtomicReference<java.io.Closeable?>()
    // End professional workbench state.

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        proxy.addListener(this)
        val retained = lastNonConfigurationInstance
        workbench = (lastNonConfigurationInstance as? WorkbenchState)
            ?: (retained as? RetainedActivityState)?.workbench ?: workbench
        (retained as? RetainedActivityState)?.let {
            aiSessionState = it.aiSessionState
            aiBridge = it.aiBridge
        }
        aiBridge.attach(this)
        workbench.owner = java.lang.ref.WeakReference(this)
        syncRepeaterOrientation()
        refreshCaState()
        if (state == null) pruneNonGoogleCookiesOnLaunch()
        build()
        bindRepeaterTab()
        if (intent?.getStringExtra(EXTRA_ROUTE) == ROUTE_PROXY) select(Route.PROXY)
        else if (workbench.restoreRepeater) select(Route.REPEATER)
        if (proxy.running) installWebProxy(proxy.port)
        render()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let(::setIntent)
        if (intent?.getStringExtra(EXTRA_ROUTE) == ROUTE_PROXY) select(Route.PROXY)
    }

    override fun onRetainNonConfigurationInstance(): Any {
        saveRepeaterDraft()
        workbench.restoreRepeater = route == Route.REPEATER
        return RetainedActivityState(workbench, aiSessionState, aiBridge)
    }

    override fun onConfigurationChanged(config: android.content.res.Configuration) {
        super.onConfigurationChanged(config)
        syncRepeaterOrientation()
        updateRepeaterLayout()
    }

    // Repeater input dismissal is scoped to this route, never other editors/WebViews.
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (route == Route.REPEATER && event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE && toolDialogs.none { it.isShowing })
            return handleRepeaterShortcut(event.keyCode, event)
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (route == Route.REPEATER && toolDialogs.none { it.isShowing }) {
            fun contains(view: View?): Boolean {
                if (view == null || !view.isShown) return false
                val bounds = android.graphics.Rect(); view.getGlobalVisibleRect(bounds)
                return bounds.contains(event.rawX.toInt(), event.rawY.toInt())
            }
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                repeaterDownX = event.rawX; repeaterDownY = event.rawY
                repeaterDownOutside = !contains(repeaterEditor) && !contains(repeaterPad) && !contains(repeaterHeader)
            }
            if (event.actionMasked == android.view.MotionEvent.ACTION_MOVE &&
                (kotlin.math.abs(event.rawX - repeaterDownX) > android.view.ViewConfiguration.get(this).scaledTouchSlop ||
                    kotlin.math.abs(event.rawY - repeaterDownY) > android.view.ViewConfiguration.get(this).scaledTouchSlop)) repeaterDownOutside = false
            if (event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) repeaterDownOutside = false
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP && repeaterDownOutside) hideRepeaterKeyboard()
        }
        return super.dispatchTouchEvent(event)
    }
    // End Repeater input dispatch.

    override fun onResume() {
        super.onResume()
        runCatching { web?.onResume() }
        runCatching { aboutWeb?.onResume() }
        hubController?.onResume()
        refreshCaStateAsync()
        render()
        maybeCheckForAppUpdateOnEntry()
    }

    private fun refreshCaState() {
        val identity = runCatching { caVault.load() }.getOrNull()
        hasCa = identity != null
        caInstalled = identity != null && caVault.isCaInstalledInUserStore(identity.certificate)
    }

    private fun refreshCaStateAsync() {
        if (!sessionAlive.get()) return
        try {
            caWorker.execute {
                val identity = runCatching { caVault.load() }.getOrNull()
                val nextHasCa = identity != null
                val nextInstalled = identity != null && caVault.isCaInstalledInUserStore(identity.certificate)
                main.post {
                    if (!sessionAlive.get() || isFinishing || isDestroyed) return@post
                    if (hasCa != nextHasCa || caInstalled != nextInstalled) {
                        hasCa = nextHasCa
                        caInstalled = nextInstalled
                        caState?.apply {
                            text = when {
                                hasCa && caInstalled -> "CA stored & installed in Android"
                                hasCa -> "CA stored locally · Not installed in Android Settings"
                                else -> "No local CA · HTTPS inspection unavailable"
                            }
                            setTextColor(if (hasCa && caInstalled) colors().success else colors().gold)
                        }
                        caExportButton?.text = if (hasCa) "Export CA certificate" else "Generate CA"
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // An identical CA refresh is already queued.
        }
    }

    override fun onPause() {
        cancelBrowserFireReset()
        invalidateBrowserSource()
        runCatching { aboutWeb?.onPause() }
        runCatching { web?.onPause() }
        hubController?.onPause()
        super.onPause()
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onBackPressed() {
        if (tagOverlay?.handleBack() == true) return
        if (aiController?.handleBack() == true) return
        if (hubController?.handleBack() == true) return
        if (route != Route.BROWSER) select(Route.BROWSER)
        else if (browserDataReset != null) return
        else if (browserCookiePending.get() > 0) return
        else if (web?.canGoBack() == true) navigateBrowserBack()
        else super.onBackPressed()
    }

    @Suppress("DEPRECATION")
    private fun navigateBrowserBack() {
        val wv = web ?: run { super.onBackPressed(); return }
        val history = wv.copyBackForwardList()
        val currentIdx = history.currentIndex
        val currentUrl = history.currentItem?.url.orEmpty().substringBefore('#')
        var targetIdx = currentIdx - 1
        while (targetIdx >= 0) {
            val candidateUrl = history.getItemAtIndex(targetIdx)?.url.orEmpty().substringBefore('#')
            // Skip duplicate same-URL redirect entries so Back never bounces back to the same page.
            if (candidateUrl == "about:blank") break
            if (candidateUrl.isNotEmpty() && candidateUrl != currentUrl) break
            targetIdx--
        }
        if (targetIdx < 0) {
            super.onBackPressed()
            return
        }
        if (history.getItemAtIndex(targetIdx)?.url == "about:blank") {
            settingBrowserAddress = true
            address?.setText("")
            settingBrowserAddress = false
            browserAddressEdited = false
            browserLoadedUrl = null
            refreshBrowserAddressUi?.invoke()
        }
        wv.goBackOrForward(targetIdx - currentIdx)
    }

    override fun onDestroy() {
        cancelBrowserFireReset()
        hubController?.close()
        hubController = null
        tagOverlay?.detachUi()
        tagOverlay = null
        aiController?.detachUi()
        aiController = null
        aiBridge.detach(this)
        welcomeActive = false
        sessionAlive.set(false)
        invalidateBrowserSource()
        cancelBrowserDownloads()
        stopSitemap()
        sitemapWorker.shutdownNow()
        sitemapHistoryWorker.shutdownNow()
        historyController.close()
        main.removeCallbacks(renderUpdate)
        browserDataReset?.let { main.removeCallbacksAndMessages(it) }
        browserDataReset = null
        browserStatus?.let { main.removeCallbacksAndMessages(it) }
        if (workbench.owner?.get() === this) workbench.owner = null
        repeaterChrome = null
        updateAboutRouteWidth = null
        repeaterViewer?.cancel()
        if (!isChangingConfigurations) workbench.tabs.forEach { it.call?.cancel(); it.call = null; it.views?.capture?.release(); it.views = null; it.metrics = null }
        if (!isChangingConfigurations) dev.t4xsuite.proxy.RepeaterBodySpool.purgeDirectory(java.io.File(cacheDir, "t4x_repeater_spool"))
        intruderRun?.cancel(); intruderRun = null
        wordlistReceiver = null
        runCatching { wordlistStream.getAndSet(null)?.close() }
        searchWorker.shutdownNow(); toolWorker.shutdownNow()
        interceptWorker.shutdownNow()
        caWorker.shutdownNow()
        targetAppPicker?.dismiss()
        toolDialogs.toList().forEach { it.dismiss() }; toolDialogs.clear()
        appUpdateDialog = null
        proxy.removeListener(this)
        clearWebProxy()
        cancelBrowserFileChooser()
        web?.apply { stopLoading(); loadUrl("about:blank"); destroy() }
        web = null
        aboutWeb?.apply { stopLoading(); destroy() }
        aboutWeb = null
        super.onDestroy()
    }

    override fun changed() {
        if (sessionAlive.get() && renderPending.compareAndSet(false, true)) main.postDelayed(renderUpdate, 120L)
    }
    override fun waiting(request: InterceptedRequest) {
        if (!sessionAlive.get()) return
        if (!waitingSwitchPending.compareAndSet(false, true)) { changed(); return }
        main.post {
            waitingSwitchPending.set(false)
            if (!isFinishing && !isDestroyed && request.isPending) {
                if (route == Route.PROXY && proxySection == ProxySection.REQUEST) changed()
                else { selectProxySection(ProxySection.REQUEST); select(Route.PROXY) }
            }
        }
    }
    override fun waiting(response: InterceptedResponse) {
        if (!sessionAlive.get()) return
        if (!waitingSwitchPending.compareAndSet(false, true)) { changed(); return }
        main.post {
            waitingSwitchPending.set(false)
            if (!isFinishing && !isDestroyed && response.isPending) {
                if (route == Route.PROXY && proxySection == ProxySection.REQUEST) changed()
                else { selectProxySection(ProxySection.REQUEST); select(Route.PROXY) }
            }
        }
    }

    private fun build() {
        val p = colors()
        @Suppress("DEPRECATION")
        if (android.os.Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        @Suppress("DEPRECATION")
        window.statusBarColor = p.background
        @Suppress("DEPRECATION")
        window.navigationBarColor = p.background
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = 0 // OBSIDIAN uses light system-bar icons in both modes.

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(liquid.dim("screen_padding"), dp(8), liquid.dim("screen_padding"), dp(8))
        }
        val wallpaper = liquid.wallpaper()
        val wallpaperHost = FrameLayout(this).apply {
            background = wallpaper
            addView(page, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        root = page
        setContentView(wallpaperHost)
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF080A0E.toInt())
                cornerRadius = liquid.dim("panel_radius").toFloat()
                setStroke(dp(1), 0xFF232B38.toInt())
            }
        }
        val headerHost = FrameLayout(this)
        val markId = resources.getIdentifier("ic_t4xsuite", "drawable", packageName)
        val logoBadge = FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xFF0C101C.toInt())
                setStroke(dp(1), 0xFFC8B496.toInt())
            }
            addView(ImageView(this@ProxyActivity).apply {
                setImageResource(markId)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                contentDescription = "T4xSuite"
            }, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        }
        headerHost.addView(logoBadge, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.START or Gravity.CENTER_VERTICAL))
        headerHost.addView(TextView(this).apply {
            text = "t4xsuite"
            isAllCaps = false
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            textSize = 17f
            includeFontPadding = false
            gravity = Gravity.CENTER
            typeface = runCatching { Typeface.createFromAsset(assets, "fonts/yr.otf") }.getOrNull() ?: Typeface.DEFAULT_BOLD
            setTextColor(0xFFBD9C31.toInt())
            setPaddingRelative(dp(48), 0, dp(48), 0)
        }, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        top.addView(headerHost, LinearLayout.LayoutParams(MATCH, dp(36)))
        page.addView(top, layout())

        val overlay = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        val contentFrame = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        this.contentFrame = contentFrame
        page.addView(overlay, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(8) })
        overlay.addView(contentFrame, FrameLayout.LayoutParams(MATCH, MATCH))
        val tabs = liquid.dock(wallpaperHost, wallpaper)
        val tabItems = liquid.dockItems(tabs)
        browserButton = nav("Browser", "browser") { select(Route.BROWSER) }
        proxyTab = nav("Proxy", "proxy") { select(Route.PROXY) }
        historyButton = nav("History", "history") { select(Route.HISTORY) }
        repeaterButton = nav("Repeater", "repeater") { select(Route.REPEATER) }
        hubButton = nav("Hub", "hub") { select(Route.HUB) }
        aboutButton = nav("About", "about") { select(Route.ABOUT) }
        listOf(browserButton!!, proxyTab!!, historyButton!!, repeaterButton!!, hubButton!!, aboutButton!!).forEach { item ->
            tabItems.addView(item, LinearLayout.LayoutParams(dp(60), CONTENT))
        }
        buildProxyControls()

        val browser = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val addressRow = liquid.addressCapsule()
        val addressContents = liquid.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        val addressIcon = ImageView(this).apply {
            setImageResource(resources.getIdentifier("ic_liquid_search", "drawable", packageName))
            scaleType = ImageView.ScaleType.FIT_CENTER
            imageTintList = android.content.res.ColorStateList.valueOf(0xFFC9A227.toInt())
            contentDescription = null
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val addressInput = EditText(this).apply {
            hint = "Search or enter URL"
            contentDescription = "Browser address, HTTP or HTTPS"
            textSize = 14f
            setSingleLine(true)
            setTextColor(0xFF8E9BAE.toInt())
            setHintTextColor(0xFF8E9BAE.toInt())
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            minHeight = liquid.dim("touch_target")
            setPadding(dp(8), 0, dp(8), 0)
            background = null
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
            setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_GO && action != EditorInfo.IME_ACTION_SEARCH && action != EditorInfo.IME_NULL) false
                else { navigate(); true }
            }
        }
        address = addressInput
        val go = liquid.addressGo { navigate() }
        fun updateAddressPresentation() {
            val secure = browserLoadedUrl?.startsWith("https://", ignoreCase = true) == true
            addressRow.setVisualState(addressInput.hasFocus() || browserAddressEdited,
                browserLoadedUrl != null, secure, addressIcon, addressInput, go)
        }
        refreshBrowserAddressUi = { updateAddressPresentation() }
        addressInput.setOnFocusChangeListener { _, _ -> updateAddressPresentation() }
        addressInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!settingBrowserAddress) browserAddressEdited = true
                updateAddressPresentation()
            }
        })
        addressContents.addView(addressIcon, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginStart = dp(8) })
        addressContents.addView(addressInput, LinearLayout.LayoutParams(0, MATCH, 1f))
        val addressDivider = View(this).apply { setBackgroundColor(0xFF2D3542.toInt()) }
        addressContents.addView(addressDivider, LinearLayout.LayoutParams(dp(1), dp(20)).apply { marginStart = dp(2) })
        addressContents.addView(go, LinearLayout.LayoutParams(dp(48), MATCH))
        addressRow.addView(addressContents, FrameLayout.LayoutParams(MATCH, MATCH))
        updateAddressPresentation()
        browser.addView(addressRow, LinearLayout.LayoutParams(MATCH, CONTENT).apply { topMargin = dp(4) })
        fun textWidth(label: TextView, value: CharSequence = label.text): Int =
            kotlin.math.ceil(label.paint.measureText(value.toString()).toDouble()).toInt() +
                label.compoundPaddingLeft + label.compoundPaddingRight
        val proxyStatus = text("•", 18, 0xFF8E9BAE.toInt()).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setSingleLine(true)
            contentDescription = "Proxy stopped"
        }
        browserProxyStatus = proxyStatus
        val engineChip = liquid.browserEngineChip { showSearchEngineSelector() }
        browserEngine = engineChip
        updateSearchEngineChip()
        val browserIdentity = liquid.row().apply {
            addView(proxyStatus, LinearLayout.LayoutParams(CONTENT, CONTENT))
            addView(engineChip, LinearLayout.LayoutParams(CONTENT, dp(48)).apply { marginStart = dp(6) })
        }
        val menuChip = browserMenuChip()
        browserIdentity.addView(menuChip, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
        val metadataSpacer = View(this)
        val modeChip = liquid.browserModeChip().apply { text = "Mobile view" }
        val clearDataChip = browserFireChip()
        val refreshChip = liquid.browserRefreshChip { refreshBrowserPage() }
        val sourceChip = liquid.browserSourceChip { inspectBrowserSource() }
        browserRefresh = refreshChip; browserSource = sourceChip
        val actionChips = listOf(refreshChip, sourceChip, modeChip, clearDataChip)
        val actionGap = dp(2)
        var compactBrowserActions = false
        fun actionWidth(chip: View): Int = maxOf(chip.minimumWidth, when (chip) {
            modeChip -> if (compactBrowserActions) maxOf(textWidth(modeChip, "Mobile"), textWidth(modeChip, "Desktop"))
                else maxOf(textWidth(modeChip, "Mobile view"), textWidth(modeChip, "Desktop view"))
            is TextView -> textWidth(chip)
            else -> dp(48)
        })
        fun actionsWidth(): Int = actionChips.sumOf(::actionWidth) + actionGap * (actionChips.size - 1)
        val browserActions = object : LinearLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                orientation = HORIZONTAL
                actionChips.forEachIndexed { index, chip ->
                    (chip.layoutParams as LinearLayout.LayoutParams).apply {
                        width = actionWidth(chip)
                        marginStart = if (index > 0) actionGap else 0
                        topMargin = 0
                    }
                    if (chip is TextView) { chip.maxLines = 1; chip.ellipsize = TextUtils.TruncateAt.END }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            actionChips.forEachIndexed { index, chip ->
                addView(chip, LinearLayout.LayoutParams(actionWidth(chip), CONTENT).apply {
                    marginStart = if (index > 0) actionGap else 0
                })
            }
        }
        // Extremely narrow/large-font windows can scroll the action line without shrinking targets.
        val browserActionsHost = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(browserActions, ViewGroup.LayoutParams(CONTENT, CONTENT))
        }
        val browserMeta = object : LinearLayout(this) {
            private fun applyDensity(compact: Boolean, dense: Boolean) {
                compactBrowserActions = compact
                val horizontal = if (dense) dp(3) else dp(7)
                listOf(sourceChip, modeChip, clearDataChip).forEach { chip ->
                    if (chip.paddingLeft != horizontal || chip.paddingRight != horizontal)
                        chip.setPadding(horizontal, 0, horizontal, 0)
                }
                val label = if (compact) { if (modeChip.isSelected) "Desktop" else "Mobile" }
                    else if (modeChip.isSelected) "Desktop view" else "Mobile view"
                if (modeChip.text.toString() != label) modeChip.text = label
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = View.MeasureSpec.getSize(widthMeasureSpec)
                val identityWidth = maxOf(dp(8), textWidth(proxyStatus)) + dp(6) +
                    maxOf(dp(48), textWidth(engineChip)) + dp(4) + dp(48)
                // 2dp slack absorbs TextView measure rounding in the fit decision, never in layout.
                val statusWidth = identityWidth + dp(2)
                // Try full labels, then compact labels, then tighter pill padding before stacking.
                applyDensity(compact = false, dense = false)
                if (available < statusWidth + actionGap + actionsWidth()) {
                    applyDensity(compact = true, dense = false)
                    if (available < statusWidth + actionGap + actionsWidth()) applyDensity(compact = true, dense = true)
                }
                val chipWidth = actionsWidth()
                val stacked = resources.configuration.screenWidthDp < 360 ||
                    resources.configuration.fontScale > 1.25f ||
                    available < chipWidth + statusWidth + actionGap
                val next = if (stacked) VERTICAL else HORIZONTAL
                if (orientation != next) orientation = next
                (browserIdentity.layoutParams as LinearLayout.LayoutParams).apply {
                    width = if (stacked) MATCH else identityWidth
                }
                metadataSpacer.visibility = if (stacked) View.GONE else View.VISIBLE
                (browserActionsHost.layoutParams as LinearLayout.LayoutParams).apply {
                    width = if (stacked) MATCH else chipWidth
                    gravity = Gravity.END
                    marginStart = if (stacked) 0 else actionGap
                    topMargin = if (stacked) actionGap else 0
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(browserIdentity, LinearLayout.LayoutParams(CONTENT, CONTENT))
            addView(metadataSpacer, LinearLayout.LayoutParams(0, 0, 1f))
            addView(browserActionsHost, LinearLayout.LayoutParams(CONTENT, CONTENT))
        }
        browser.addView(browserMeta, layout(top = 2))
        browserProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(0xFFC9A227.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.TRANSPARENT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            alpha = 0f
        }
        addressRow.addView(browserProgress, FrameLayout.LayoutParams(MATCH, dp(2), Gravity.BOTTOM))
        val webView = WebView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }
        web = webView
        updateBrowserPageActions()
        // Only the local welcome is transparent; external loads get the stable dark backing before load.
        webView.setBackgroundColor(Color.TRANSPARENT)
        // Only the initial local document owns this native focus action. No JavaScript bridge.
        var welcomeX = 0f
        var welcomeY = 0f
        val tapSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        webView.setOnClickListener {
            if (welcomeActive && webView.url == "about:blank" && browserDataReset == null) focusBrowserAddress()
        }
        webView.setOnTouchListener { view, event ->
            if (!welcomeActive || webView.url != "about:blank" || browserDataReset != null) false
            else {
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { welcomeX = event.x; welcomeY = event.y }
                    android.view.MotionEvent.ACTION_UP -> if (kotlin.math.abs(event.x - welcomeX) <= tapSlop &&
                        kotlin.math.abs(event.y - welcomeY) <= tapSlop) view.performClick()
                }
                true
            }
        }
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            offscreenPreRaster = true
            userAgentString = "$userAgentString T4X-SUITE/1.6"
        }
        runCatching {
            ServiceWorkerController.getInstance().serviceWorkerWebSettings.apply {
                cacheMode = WebSettings.LOAD_NO_CACHE
                allowFileAccess = false
                allowContentAccess = false
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView?, filePathCallback: ValueCallback<Array<Uri>>?,
                                           fileChooserParams: FileChooserParams?): Boolean {
                cancelBrowserFileChooser()
                browserFileChooserCallback = filePathCallback
                if (browserDataReset != null || isFinishing || isDestroyed) {
                    cancelBrowserFileChooser()
                    return true
                }
                return try {
                    val intent = (fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "*/*"
                    }).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }
                    startActivityForResult(Intent.createChooser(intent, "Choose file"), REQUEST_BROWSER_FILE_CHOOSER)
                    true
                } catch (_: ActivityNotFoundException) {
                    // Returning false leaves cancellation to WebView; do not deliver twice.
                    browserFileChooserCallback = null
                    false
                }
            }

            override fun onProgressChanged(view: WebView?, progress: Int) {
                if (browserFireReset || browserEmptyPage) return
                if (browserDataReset != null) return
                browserProgress?.apply {
                    setProgress(progress, LiquidMotion.enabled(this))
                    alpha = if (progress < 100) 1f else 0f
                }
            }
        }
        webView.setDownloadListener { url, userAgent, disposition, mime, length ->
            confirmBrowserDownload(url, userAgent, disposition, mime, length)
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
                if (request.isForMainFrame && request.url.scheme in setOf("https", "http")) welcomeActive = false
                return browserDataReset != null || browserCookiePending.get() > 0 || request.url.scheme !in setOf("https", "http") || browserFireReset
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                invalidateBrowserSource()
                setBrowserBackground(view, url)
                if (browserFireReset) return
                if (browserDataReset != null) return
                if (url?.startsWith("https://") == true || url?.startsWith("http://") == true) {
                    welcomeActive = false
                    browserEmptyPage = false
                }
                updateBrowserPageActions()
                browserLoadedUrl = url?.takeIf {
                    it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
                }
                browserStatus?.setTextColor(p.secondary)
                browserStatus?.visibility = View.GONE
                if (url?.startsWith("https://") == true) showTlsNoticeOnce()
                if (url?.startsWith("https://") == true || url?.startsWith("http://") == true) {
                    settingBrowserAddress = true
                    address?.setText(url.take(1500))
                    settingBrowserAddress = false
                    browserAddressEdited = false
                }
                updateAddressPresentation()
                if (view === webView) tagOverlay?.onPageStarted(view, url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                updateBrowserPageActions()
                if (view != null && view === webView && url == "about:blank" && view.url == url) {
                    browserDataReset?.let { reset -> clearAfterBlank(view, reset) }
                    if (browserWelcomeAfterBlank) {
                        browserWelcomeAfterBlank = false
                        welcomeActive = true
                        browserWelcomeHistoryPending = true
                        view.loadDataWithBaseURL("about:blank", browserWelcomeHtml, "text/html", "UTF-8", null)
                    } else if (browserWelcomeHistoryPending) {
                        browserWelcomeHistoryPending = false
                        view.clearHistory()
                    }
                    if (browserDataReset == null && !browserWelcomeAfterBlank) {
                        settingBrowserAddress = true
                        address?.setText("")
                        settingBrowserAddress = false
                        browserAddressEdited = false
                        browserLoadedUrl = null
                        updateAddressPresentation()
                    }
                }
                if (view === webView) tagOverlay?.onPageFinished(view, url)
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest, error: WebResourceError) {
                if (browserFireReset || browserEmptyPage) return
                if (browserDataReset != null) return
                if (request.isForMainFrame) {
                    browserStatus?.setTextColor(p.error)
                    browserStatus?.text = "Page could not load: ${error.description}. Check the address, proxy and CA settings."
                    browserStatus?.visibility = View.VISIBLE
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) {
                handler.cancel()
                if (browserDataReset != null) return
                if (browserFireReset || browserEmptyPage) return
                val mainHost = view?.url?.let { runCatching { android.net.Uri.parse(it).host }.getOrNull() }?.lowercase()
                val errHost = error.url?.let { runCatching { android.net.Uri.parse(it).host }.getOrNull() }?.lowercase()
                val isMainFrameError = mainHost.isNullOrBlank() || errHost.isNullOrBlank() || errHost == mainHost
                if (!isMainFrameError) return
                browserStatus?.setTextColor(p.error)
                browserStatus?.text = "TLS certificate rejected. Install your exported CA for inspection, or check the site's certificate."
                browserStatus?.visibility = View.VISIBLE
            }
        }
        browserStatus = text("", 12, p.secondary).apply {
            visibility = View.GONE // Errors and explicit Clear Data feedback only.
            background = liquid.shape(p.background, 12)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        browser.addView(browserStatus, layout())
        val browserViewport = liquid.browserViewport(webView)
        // Activity-local only: restore this WebView's exact Mobile defaults, not stored preferences.
        val mobileUserAgent = webView.settings.userAgentString
        val mobileWideViewport = webView.settings.useWideViewPort
        val mobileOverview = webView.settings.loadWithOverviewMode
        val chromeVersion = Regex("""Chrome/[\d.]+""").find(mobileUserAgent)?.value
        val desktopUserAgent = chromeVersion?.let {
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $it Safari/537.36"
        }
        var desktopMode = false
        fun describeBrowserMode() {
            val mode = if (desktopMode) "Desktop view" else "Mobile view"
            modeChip.text = mode
            modeChip.isSelected = desktopMode
            modeChip.contentDescription = if (desktopUserAgent == null) "Mobile view. Desktop view unavailable: WebView Chrome version not reported."
                else if (desktopMode) "Switch to Mobile view" else "Switch to Desktop view"
            if (android.os.Build.VERSION.SDK_INT >= 30) modeChip.stateDescription = mode
        }
        modeChip.isEnabled = desktopUserAgent != null
        describeBrowserMode()
        modeChip.setOnClickListener {
            if (browserCookiePending.get() > 0) return@setOnClickListener
            if (desktopUserAgent != null) {
                invalidateBrowserSource()
                val activeUrl = webView.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                // Stop before changing UA: changing it mid-load can otherwise initiate a second load.
                webView.stopLoading()
                desktopMode = !desktopMode
                webView.settings.apply {
                    useWideViewPort = if (desktopMode) true else mobileWideViewport
                    loadWithOverviewMode = if (desktopMode) true else mobileOverview
                    userAgentString = if (desktopMode) desktopUserAgent else mobileUserAgent
                }
                describeBrowserMode()
                browserViewport.setDesktopMode(desktopMode)
                // Standard MATCH_PARENT viewport: exactly one explicit reload, directly on tap.
                if (activeUrl != null && !isFinishing && !isDestroyed) {
                    webView.clearCache(true)
                    webView.reload()
                }
            }
        }
        fun setBrowserControlsEnabled(enabled: Boolean) {
            go.isEnabled = enabled
            clearDataChip.isEnabled = enabled
            menuChip.isEnabled = enabled
            engineChip.isEnabled = enabled
            modeChip.isEnabled = enabled && desktopUserAgent != null
            updateBrowserPageActions()
        }
        clearDataChip.setOnClickListener { softBrowserFireReset(webView, ::setBrowserControlsEnabled) }
        menuChip.setOnClickListener { showBrowserMenu(webView, ::setBrowserControlsEnabled) }
        browser.addView(browserViewport, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(2) })
        contentFrame.addView(browser, FrameLayout.LayoutParams(MATCH, MATCH))
        LiquidMotion.watch(browser)
        // Web (svgrepo-474090) by Saeedworks, CC Attribution; flattened paths, champagne recolor.
        // Source: https://www.svgrepo.com/svg/474090/web/ ; https://creativecommons.org/licenses/by/4.0/
        webView.loadDataWithBaseURL("about:blank", """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <meta charset="utf-8"><style>
            html,body{background:transparent!important}*{box-sizing:border-box}body{margin:0;color:#F2F4F7;font-family:system-ui,-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif}
            .hero{min-height:80vh;display:flex;flex-direction:column;justify-content:center;align-items:center;text-align:center;padding:20px}
            .emblem-badge{width:76px;height:76px;display:flex;align-items:center;justify-content:center;background:rgba(15,20,29,.74);border:1px solid rgba(214,181,109,.30);border-radius:14px}
            .emblem{width:42px;height:42px;display:block}
            h1{margin:18px 0 0;font-size:20px;line-height:1.2;font-weight:700;letter-spacing:.08em;color:#F2F4F7} .tagline{margin:8px 0 0;font-size:12px;line-height:1.4;color:#8E9BAE}
            .search-prompt{width:100%;max-width:340px;margin-top:22px;background:rgba(15,20,29,.82);border:1px solid #263040;border-radius:14px;padding:13px 16px;display:flex;align-items:center}
            .search-copy{display:flex;align-items:center;gap:10px;min-width:0;text-align:left}.search-copy svg{width:18px;height:18px;flex:0 0 18px}.search-label{font-size:13px;line-height:1.3;color:#C5D0DC;white-space:nowrap}
            .status-row{margin-top:14px;display:flex;gap:8px;flex-wrap:wrap;justify-content:center}.status-pill{background:rgba(15,20,29,.68);border:1px solid #232B38;border-radius:999px;padding:5px 11px;font-size:11px;line-height:1.2;color:#9AA7B8;display:flex;align-items:center;gap:6px}.status-dot{width:6px;height:6px;flex:0 0 6px;border-radius:50%;display:inline-block}.js-dot{background:#76C182}.scope-dot{background:#D6B56D}
            </style></head><body><main class="hero">
            <!-- Web (svgrepo-474090) by Saeedworks, CC Attribution; flattened and recolored champagne gold. Source/license URLs are recorded beside this inline document and in architecture.md. -->
            <div class="emblem-badge"><svg class="emblem" width="42" height="42" viewBox="0 0 24 24" fill="#D6B56D" aria-hidden="true">
            <path d="M15.3222 10.383C15.3796 10.9457 15.4125 11.4903 15.4125 12C15.4125 12.9541 15.2972 14.0315 15.1208 15.1208C14.0315 15.2972 12.9541 15.4125 12 15.4125C11.0502 15.4125 9.97313 15.2975 8.87911 15.1205C8.70281 14.0312 8.5875 12.954 8.5875 12C8.5875 11.4905 8.62039 10.9458 8.67789 10.383C9.82608 10.5668 10.9715 10.6875 12 10.6875C13.0286 10.6875 14.174 10.5668 15.3222 10.383Z"/>
            <path d="M16.8752 10.0994C16.9462 10.7579 16.9875 11.399 16.9875 12C16.9875 12.8769 16.8997 13.8389 16.7599 14.8153C18.7425 14.4016 20.575 13.8731 21.5567 13.5722C21.8739 13.475 21.9986 13.4363 22.1658 13.3694C22.2494 13.336 22.326 13.302 22.4259 13.2543C22.4748 12.843 22.5 12.4244 22.5 12C22.5 10.878 22.324 9.79714 21.9982 8.78346L21.9133 8.81017C20.8868 9.12245 18.9652 9.6745 16.8752 10.0994Z"/>
            <path d="M21.4017 7.31948C20.3698 7.63221 18.579 8.14039 16.6599 8.53603C16.2178 5.84926 15.443 3.16951 15.0702 1.95598C17.8422 2.80227 20.1273 4.76467 21.4017 7.31948Z"/>
            <path d="M15.1117 8.82229C14.0253 8.99781 12.9513 9.1125 12 9.1125C11.0487 9.1125 9.97477 8.99781 8.88843 8.8223C9.30471 6.28005 10.0478 3.68306 10.4278 2.44333C10.525 2.12606 10.5637 2.00144 10.6306 1.83418C10.664 1.75062 10.698 1.67398 10.7457 1.57414C11.157 1.52518 11.5756 1.5 12 1.5C12.4434 1.5 12.8803 1.52748 13.3093 1.58083C13.3184 1.61564 13.3268 1.64679 13.3351 1.67626C13.3597 1.76333 13.3982 1.8857 13.4628 2.09104L13.4696 2.11261C13.7935 3.14223 14.6519 6.01401 15.1117 8.82229Z"/>
            <path d="M7.34004 8.536C7.7801 5.86107 8.54986 3.19576 8.92192 1.98181L8.92983 1.95597C6.15777 2.80225 3.8727 4.76465 2.59835 7.31946C3.63018 7.63219 5.42095 8.14036 7.34004 8.536Z"/>
            <path d="M2.00184 8.78345C1.67598 9.79714 1.5 10.878 1.5 12C1.5 12.4389 1.52693 12.8715 1.57923 13.2963L1.74471 13.3515L1.74603 13.3519L1.74765 13.3525L1.74879 13.3528C1.80205 13.3705 3.36305 13.886 5.41878 14.3975C5.99886 14.5418 6.61307 14.6844 7.24006 14.8151C7.10025 13.8388 7.0125 12.8769 7.0125 12C7.0125 11.3988 7.05374 10.7577 7.12472 10.0994C5.03428 9.67436 3.11218 9.12212 2.08597 8.80989L2.07883 8.80771L2.00184 8.78345Z"/>
            <path d="M12 16.9875C12.8769 16.9875 13.8389 16.8997 14.8153 16.7599C14.4016 18.7425 13.8731 20.575 13.5722 21.5566C13.475 21.8739 13.4363 21.9985 13.3694 22.1658C13.336 22.2494 13.302 22.326 13.2543 22.4259C12.843 22.4748 12.4244 22.5 12 22.5C11.5756 22.5 11.157 22.4748 10.7457 22.4259C10.698 22.326 10.664 22.2494 10.6306 22.1658C10.5637 21.9986 10.525 21.8739 10.4278 21.5567C10.1269 20.5751 9.59846 18.7427 9.18478 16.7603C10.1579 16.8996 11.1201 16.9875 12 16.9875Z"/>
            <path d="M5.0385 15.9259C3.73853 15.6024 2.63135 15.2775 1.95597 15.0702C2.97258 18.4002 5.59982 21.0274 8.92983 22.044L8.92192 22.0182C8.59705 20.9582 7.96897 18.7917 7.52191 16.4784C6.6525 16.3103 5.80722 16.1171 5.0385 15.9259Z"/>
            <path d="M22.0182 15.0781C20.9582 15.403 18.7915 16.0311 16.4781 16.4781C16.0311 18.7915 15.403 20.9581 15.0781 22.0182L15.0702 22.044C18.4002 21.0274 21.0274 18.4002 22.044 15.0702L22.0182 15.0781Z"/>
            <path d="M1.6103 13.323C1.64665 13.3277 1.67628 13.3327 1.68611 13.3349C1.69472 13.337 1.70821 13.3406 1.7131 13.3419L1.72391 13.345L1.72973 13.3468L1.73585 13.3487L1.74098 13.3503C1.7381 13.3494 1.67976 13.3348 1.6103 13.323Z"/>
            </svg></div>
            <h1>T4X BROWSER</h1><div class="tagline">Private · Intercept-Ready · Non-Root</div>
            <div class="search-prompt"><div class="search-copy"><svg viewBox="0 0 24 24" fill="none" stroke="#D6B56D" stroke-width="1.8" stroke-linecap="round" aria-hidden="true"><circle cx="10.8" cy="10.8" r="6.6"/><path d="m16 16 5 5"/></svg><span class="search-label">Tap anywhere to search or enter URL......</span></div></div>
            <div class="status-row"><div class="status-pill"><span class="status-dot js-dot" id="js-dot"></span><span id="js-status">Checking JS...</span></div><div class="status-pill"><span class="status-dot scope-dot"></span><span>Authorized Testing Only</span></div></div>
            </main><script>document.getElementById('js-status').textContent='JS Engine Ready';document.getElementById('js-dot').style.background='#76C182';</script></body></html>
         """.trimIndent().also { browserWelcomeHtml = it }, "text/html", "UTF-8", null)

        val proxyPage = buildProxyPage()
        contentFrame.addView(proxyPage, FrameLayout.LayoutParams(MATCH, MATCH))

        val history = historyController.createPage()
        contentFrame.addView(history, FrameLayout.LayoutParams(MATCH, MATCH))
        val repeaterPage = buildRepeaterPage()
        contentFrame.addView(repeaterPage, FrameLayout.LayoutParams(MATCH, MATCH))
        hubController = HubUiController(this, ::installHubPayload, ::openHubPayloadIntruder, ::hubSendToRepeater)
        val hubPage = hubController!!.createPage()
        // Only the scroll viewport fills the route; Hub content and grid heights wrap their content.
        contentFrame.addView(hubPage, FrameLayout.LayoutParams(MATCH, MATCH))
        val aboutPage = buildAboutPage()
        contentFrame.addView(aboutPage, FrameLayout.LayoutParams(MATCH, MATCH))
        browser.tag = Route.BROWSER
        proxyPage.tag = Route.PROXY
        history.tag = Route.HISTORY
        repeaterPage.tag = Route.REPEATER
        hubPage.tag = Route.HUB
        aboutPage.tag = Route.ABOUT
        overlay.addView(tabs, FrameLayout.LayoutParams(MATCH, CONTENT, Gravity.BOTTOM).apply { bottomMargin = dp(3) })
        updateAboutRouteWidth = {
            // About fills the safe width; Hub supplies its own gutter; History uses 6dp directly.
            // Compensate the header/dock so their geometry stays unchanged on wide routes.
            val safe = if (android.os.Build.VERSION.SDK_INT >= 30) page.rootWindowInsets?.getInsets(
                android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()) else null
            val gutter = liquid.dim("screen_padding")
            val wideRoute = route == Route.ABOUT || route == Route.HUB
            val pad = if (route == Route.HISTORY) dp(6) else if (wideRoute) 0 else gutter
            page.setPadding(pad + (safe?.left ?: 0), page.paddingTop, pad + (safe?.right ?: 0), page.paddingBottom)
            (top.layoutParams as LinearLayout.LayoutParams).let { params ->
                params.leftMargin = gutter - pad
                params.rightMargin = params.leftMargin
                top.layoutParams = params
            }
            (tabs.layoutParams as FrameLayout.LayoutParams).let { params ->
                params.leftMargin = gutter - pad
                params.rightMargin = params.leftMargin
                tabs.layoutParams = params
            }
        }
        fun updateDockClearance() {
            val clearance = if (tabs.visibility == View.VISIBLE) tabs.height + dp(3) else 0
            val bottom = dp(8) + clearance
            if (proxyPage.paddingBottom != bottom) proxyPage.setPadding(0, 0, 0, bottom)
            historyController.setBottomPadding(bottom)
            updateRepeaterClearance(clearance)
            hubController?.setDockClearance(clearance)
            browserViewport.setDockClearance(clearance + if (clearance > 0) dp(8) else 0)
            aboutPage.setPadding(0, 0, 0, clearance + if (clearance > 0) dp(8) else 0)
        }
        // Use actual wrap height (including wrapped labels/large fonts), not a guessed dock size.
        tabs.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateDockClearance() }
        // Repeater alone may expand over app chrome; all other route insets below stay original.
        repeaterChrome = { fullscreen, supplied ->
            val insets = supplied ?: page.rootWindowInsets
            val editing = android.os.Build.VERSION.SDK_INT >= 30 && insets?.isVisible(android.view.WindowInsets.Type.ime()) == true
            top.visibility = if (fullscreen || editing) View.GONE else View.VISIBLE
            tabs.visibility = if (fullscreen || editing) View.GONE else View.VISIBLE
            val safe = if (android.os.Build.VERSION.SDK_INT >= 30) insets?.getInsets(android.view.WindowInsets.Type.systemBars() or
                android.view.WindowInsets.Type.displayCutout() or android.view.WindowInsets.Type.ime()) else null
            val pad = if (fullscreen) 0 else liquid.dim("screen_padding")
            page.setPadding(pad + (safe?.left ?: 0), (if (fullscreen) 0 else dp(8)) + (safe?.top ?: 0),
                pad + (safe?.right ?: 0), (if (fullscreen) 0 else dp(8)) + (safe?.bottom ?: 0))
            (overlay.layoutParams as LinearLayout.LayoutParams).let { params ->
                val gap = if (fullscreen) 0 else dp(8)
                if (params.topMargin != gap) { params.topMargin = gap; overlay.layoutParams = params }
            }
            updateDockClearance()
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) page.setWindowInsetsAnimationCallback(object : android.view.WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onPrepare(animation: android.view.WindowInsetsAnimation) {
                if (route == Route.REPEATER && animation.typeMask and android.view.WindowInsets.Type.ime() != 0) repeaterImeAnimating = true
            }
            override fun onProgress(insets: android.view.WindowInsets, running: MutableList<android.view.WindowInsetsAnimation>): android.view.WindowInsets {
                if (route == Route.REPEATER) { repeaterChrome?.invoke(repeaterSplitActive(), insets); keepRepeaterCursorVisible() }
                return insets
            }
            override fun onEnd(animation: android.view.WindowInsetsAnimation) {
                repeaterImeAnimating = false
                if (route == Route.REPEATER) { page.requestApplyInsets(); keepRepeaterCursorVisible() }
            }
        })
        page.setOnApplyWindowInsetsListener { view, insets ->
            if (route == Route.REPEATER) {
                if (!repeaterImeAnimating) repeaterChrome?.invoke(repeaterSplitActive(), insets)
                keepRepeaterCursorVisible()
                return@setOnApplyWindowInsetsListener insets
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val safe = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout() or android.view.WindowInsets.Type.ime())
                val pad = liquid.dim("screen_padding")
                view.setPadding(pad + safe.left, dp(8) + safe.top, pad + safe.right, dp(8) + safe.bottom)
                if (route == Route.ABOUT || route == Route.HUB || route == Route.HISTORY) updateAboutRouteWidth?.invoke()
                val editing = insets.isVisible(android.view.WindowInsets.Type.ime())
                top.visibility = if (editing) View.GONE else View.VISIBLE
                tabs.visibility = if (editing) View.GONE else View.VISIBLE
                updateDockClearance()
            }
            insets
        }
        page.requestApplyInsets()
        select(Route.BROWSER)
        aiController = AiWindowController(this, wallpaperHost, aiBridge, aiSessionState)
        tagOverlay = TagOverlayController(this, wallpaperHost, ::aiHistoryRows, ::aiHistoryRead, ::openRepeaterDraft, proxy::loadBodyPrefix).also { controller ->
            web?.let { controller.attachWebView(it) }
        }
    }

    private fun setBrowserBackground(view: WebView?, url: String?) {
        val external = url?.startsWith("https://", ignoreCase = true) == true ||
            url?.startsWith("http://", ignoreCase = true) == true
        if (external) welcomeActive = false
        view?.setBackgroundColor(if (external) colors().background else Color.TRANSPARENT)
    }

    private fun focusBrowserAddress() {
        val input = address ?: return
        input.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private fun buildAboutPage(): FrameLayout {
        val assetUrl = "file:///android_asset/about.html"
        val allowedAssets = setOf(assetUrl, "file:///android_asset/pic.jpg", "file:///android_asset/ic_t4xsuite.svg")
        val view = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            contentDescription = "About T4X-SUITE, version 1.6.0 and developer information"
            settings.apply {
                javaScriptEnabled = false
                domStorageEnabled = false
                allowFileAccess = true // Only this isolated, static asset view; Browser stays false.
                allowContentAccess = false
                @Suppress("DEPRECATION")
                setAllowFileAccessFromFileURLs(false)
                @Suppress("DEPRECATION")
                setAllowUniversalAccessFromFileURLs(false)
                blockNetworkLoads = true
                loadsImagesAutomatically = true
                blockNetworkImage = false // Local artwork is enabled; network loads remain blocked above.
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    if (request.isForMainFrame && request.hasGesture() && uri.scheme in setOf("http", "https")) {
                        if (uri.toString().equals("https://github.com/tausifzaman/T4xSuite/releases/latest", ignoreCase = true)) {
                            checkForAppUpdate()
                        } else {
                            openExternalUrl(uri)
                        }
                    }
                    return true // No navigation, external or otherwise, is loaded inside About.
                }
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest): android.webkit.WebResourceResponse? =
                    if (request.url.toString() in allowedAssets) null
                    else android.webkit.WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(byteArrayOf()))
            }
        }
        aboutWeb = view
        view.loadUrl(assetUrl)
        // No glass/window wrapper, horizontal inset, rounded outline or side clipping.
        return FrameLayout(this).apply {
            setPadding(0, 0, 0, 0)
            clipChildren = false
            clipToPadding = false
            clipToOutline = false
            addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        }
    }

    private fun openExternalUrl(uri: android.net.Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No browser available to open this link.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isNewerVersion(remoteTag: String, current: String): Boolean {
        val remoteParts = remoteTag.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val currentParts = current.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(remoteParts.size, currentParts.size)) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun checkForAppUpdate() {
        if (checkingUpdate || isFinishing || isDestroyed) return
        Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show()
        startAppUpdateCheck(silent = false)
    }

    /** Foreground entry hook: silent, at most once per 7 days, never blocks the manual button. */
    private fun maybeCheckForAppUpdateOnEntry() {
        if (checkingUpdate || isFinishing || isDestroyed) return
        val now = System.currentTimeMillis()
        if (now < autoUpdateRetryAfterMs) return
        if (!AppUpdatePrefs.isDue(applicationContext, now)) return
        startAppUpdateCheck(silent = true)
    }

    private fun startAppUpdateCheck(silent: Boolean) {
        if (checkingUpdate || isFinishing || isDestroyed) return
        checkingUpdate = true
        val currentVersion = "1.6.0"
        val releasesUrl = "https://github.com/tausifzaman/T4xSuite/releases/latest"
        Thread {
            var title = "No release info"
            var message = "Could not reach GitHub. Check your internet connection and try again."
            var latestTag = ""
            var releaseUrl = releasesUrl
            var newerRelease = false
            var succeeded = false
            try {
                val conn = (URL("https://api.github.com/repos/tausifzaman/T4xSuite/releases/latest").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    setRequestProperty("User-Agent", "T4xSuite-Android/1.6.0")
                    setRequestProperty("Accept", "application/vnd.github+json")
                }
                try {
                    val code = conn.responseCode
                    when (code) {
                        200 -> {
                            val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                            val json = JsonParser.parseString(body).asJsonObject
                            fun releaseText(name: String) = json.get(name)?.takeUnless { it.isJsonNull }?.asString?.trim().orEmpty()
                            latestTag = releaseText("tag_name")
                            releaseUrl = releaseText("html_url").ifEmpty { releasesUrl }
                            val notes = releaseText("body")
                            newerRelease = latestTag.isNotEmpty() && isNewerVersion(latestTag, currentVersion)
                            if (newerRelease) {
                                title = "Update available"
                                message = notes.ifEmpty { "A newer version of T4xSuite is available on GitHub." }
                            } else if (latestTag.isNotEmpty()) {
                                title = "Up to date"
                                message = "T4xSuite v$currentVersion is up to date." + if (notes.isNotEmpty()) "\n\n$notes" else ""
                            } else {
                                message = "GitHub did not provide a release tag. Try again later."
                            }
                            succeeded = latestTag.isNotEmpty()
                        }
                        404 -> {
                            message = "No published release found yet. Current version: v$currentVersion."
                        }
                        else -> {
                            message = "GitHub returned HTTP $code. Try again later."
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {
                // Keep default offline/network error message.
            }
            main.post {
                checkingUpdate = false
                if (isFinishing || isDestroyed) return@post
                val now = System.currentTimeMillis()
                // Only a completed check defers the next automatic attempt; offline/HTTP errors do not.
                if (succeeded) AppUpdatePrefs.markChecked(applicationContext, now)
                else if (silent) autoUpdateRetryAfterMs = now + AUTO_UPDATE_RETRY_MS
                if (silent && !newerRelease) return@post
                if (silent && appUpdateDialog?.isShowing == true) return@post
                showAppUpdateDialog(currentVersion, latestTag, title, message, releaseUrl, newerRelease)
            }
        }.apply { isDaemon = true; start() }
    }

    private fun showAppUpdateDialog(currentVersion: String, latestTag: String, title: String,
                                    message: String, releaseUrl: String, newerRelease: Boolean) {
        val cleanTag = latestTag.trim()
        val apkDownloadUrl = "https://github.com/tausifzaman/T4xSuite/releases/download/$cleanTag/T4xSuite.apk"
        val gold = 0xFFD6B56D.toInt()
        val ink = 0xFFC5D0DC.toInt()
        fun surface(fill: Int, radius: Int) = android.graphics.drawable.GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), 0xFF232B38.toInt())
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = surface(0xFF0F141D.toInt(), 14)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            addView(text("GITHUB RELEASE", 11, gold))
            addView(text(title, 21, 0xFFF2F4F7.toInt()).apply { typeface = Typeface.DEFAULT_BOLD }, layout(top = 8))
        }
        val badges = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (caption in listOf("Installed · v$currentVersion", "Latest · ${cleanTag.ifEmpty { "Unavailable" }}")) {
            badges.addView(text(caption, 11, gold).apply {
                typeface = Typeface.DEFAULT_BOLD
                background = surface(0xFF1A222D.toInt(), 8)
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }, LinearLayout.LayoutParams(0, CONTENT, 1f).apply {
                if (badges.childCount > 0) marginStart = dp(8)
            })
        }
        card.addView(badges, layout(top = 12))
        val notes = TextView(this).apply {
            text = renderMarkdownSpannable(message)
            textSize = 14f
            setTextColor(ink)
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextIsSelectable(true)
            movementMethod = android.text.method.LinkMovementMethod.getInstance()
            setPadding(0, 0, dp(8), dp(4))
        }
        val notesScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                    dp(320) else minOf(dp(320), View.MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.AT_MOST))
            }
        }.apply {
            isFillViewport = false
            addView(notes, ViewGroup.LayoutParams(MATCH, CONTENT))
        }
        // Weight lets only the notes shrink on short windows; actions stay outside the scroller.
        card.addView(notesScroll, LinearLayout.LayoutParams(MATCH, CONTENT, 1f).apply { topMargin = dp(16) })
        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        fun action(label: String, primary: Boolean = false, click: () -> Unit) = android.widget.Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (primary) 0xFF080A0E.toInt() else gold)
            backgroundTintList = null
            background = surface(if (primary) gold else 0xFF1A222D.toInt(), 8)
            minimumHeight = dp(48)
            minimumWidth = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { click() }
        }
        if (newerRelease && cleanTag.isNotEmpty()) {
            card.addView(action("Download APK", primary = true) {
                // Delegated to the external browser/download handler; no installer or storage permission.
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(apkDownloadUrl)))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, "No browser available to download this APK.", Toast.LENGTH_SHORT).show()
                }
            }, layout(top = 16))
            val secondary = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            secondary.addView(action("Release Page") { openExternalUrl(android.net.Uri.parse(releaseUrl)) },
                LinearLayout.LayoutParams(0, CONTENT, 1f))
            secondary.addView(action("Close") { dialog.dismiss() },
                LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(8) })
            card.addView(secondary, layout(top = 8))
        } else {
            card.addView(action("OK") { dialog.dismiss() }, layout(top = 16))
        }
        toolDialogs.add(dialog)
        appUpdateDialog = dialog
        dialog.setOnDismissListener { toolDialogs.remove(dialog) }
        dialog.show()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    }

    /** Small, display-only Markdown subset; code is literal and never loaded into a WebView. */
    private fun renderMarkdownSpannable(markdown: String): CharSequence {
        val result = SpannableStringBuilder()
        val linkPattern = Regex("""\[([^\]\n]+)]\(([^)\s]*)\)""")
        fun span(value: Any, start: Int, end: Int = result.length) {
            if (end > start) result.setSpan(value, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        fun inline(value: String, depth: Int = 0) {
            var index = 0
            while (index < value.length) {
                val link = if (value[index] == '[') linkPattern.find(value, index)?.takeIf { it.range.first == index } else null
                if (link != null) {
                    val url = link.groupValues[2]
                    if (url.startsWith("https://") || url.startsWith("http://")) {
                        val start = result.length
                        result.append(link.groupValues[1])
                        span(ForegroundColorSpan(0xFFD6B56D.toInt()), start)
                        span(UnderlineSpan(), start)
                        span(object : ClickableSpan() {
                            override fun onClick(widget: View) {
                                try {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                } catch (_: ActivityNotFoundException) {
                                    Toast.makeText(widget.context, "No browser available to open this link.", Toast.LENGTH_SHORT).show()
                                }
                            }
                            override fun updateDrawState(ds: TextPaint) {
                                ds.color = 0xFFD6B56D.toInt()
                                ds.isUnderlineText = true
                            }
                        }, start)
                    } else {
                        result.append(link.value)
                    }
                    index = link.range.last + 1
                    continue
                }
                val marker = when {
                    value[index] == '`' -> "`"
                    value.startsWith("**", index) -> "**"
                    value[index] == '*' -> "*"
                    value[index] == '_' -> "_"
                    else -> ""
                }
                val end = if (marker.isNotEmpty()) value.indexOf(marker, index + marker.length) else -1
                if (end > index + marker.length && depth < 16) {
                    val start = result.length
                    val content = value.substring(index + marker.length, end)
                    if (marker == "`") {
                        result.append(content)
                        span(TypefaceSpan(Typeface.MONOSPACE), start)
                        span(ForegroundColorSpan(0xFFD6B56D.toInt()), start)
                        span(BackgroundColorSpan(0xFF1A222D.toInt()), start)
                    } else {
                        inline(content, depth + 1)
                        span(StyleSpan(if (marker == "**") Typeface.BOLD else Typeface.ITALIC), start)
                    }
                    index = end + marker.length
                } else {
                    result.append(value[index++])
                }
            }
        }
        var fenced = false
        var firstLine = true
        for (line in markdown.replace("\r\n", "\n").split('\n')) {
            if (line.trimStart().startsWith("```")) {
                fenced = !fenced
                continue
            }
            if (!firstLine) result.append('\n')
            firstLine = false
            val start = result.length
            if (fenced) {
                result.append(line)
                span(TypefaceSpan(Typeface.MONOSPACE), start)
                span(ForegroundColorSpan(0xFFC5D0DC.toInt()), start)
                continue
            }
            val heading = when {
                line.startsWith("### ") -> 3
                line.startsWith("## ") -> 2
                line.startsWith("# ") -> 1
                else -> 0
            }
            // Higher-priority heading ink is applied first; inline code keeps its specific gold ink.
            if (heading > 0) {
                val headingStart = result.length
                inline(line.substring(heading + 1))
                span(StyleSpan(Typeface.BOLD), headingStart)
                span(RelativeSizeSpan(when (heading) { 1 -> 1.22f; 2 -> 1.14f; else -> 1.07f }), headingStart)
                if (result.length > headingStart) result.setSpan(ForegroundColorSpan(0xFFF2F4F7.toInt()),
                    headingStart, result.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or (1 shl Spanned.SPAN_PRIORITY_SHIFT))
            } else if (line.startsWith("- ") || line.startsWith("* ")) {
                result.append("• ")
                span(ForegroundColorSpan(0xFFC5D0DC.toInt()), start)
                inline(line.substring(2))
            } else {
                inline(line)
            }
        }
        return result
    }


    private fun browserCapsuleBackground(gold: Boolean = false): android.graphics.drawable.Drawable =
        object : android.graphics.drawable.InsetDrawable(android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x22BD9C31),
            liquid.shape(0xFF0F141D.toInt(), 15, if (gold) 0xFFBD9C31.toInt() else 0xFF232B38.toInt()),
            liquid.shape(Color.WHITE, 15)), 0, dp(9), 0, dp(9)) {
            override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
        }

    private fun browserFireChip() = text("Clear", 12, 0xFFBD9C31.toInt()).apply {
        textSize = 11.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        maxLines = 1
        includeFontPadding = false
        gravity = Gravity.CENTER
        minimumWidth = dp(48); minimumHeight = dp(48)
        setPadding(dp(7), 0, dp(7), 0)
        val icon = getDrawable(resources.getIdentifier("ic_liquid_fire", "drawable", packageName))!!.mutate()
        icon.setTint(0xFFBD9C31.toInt()); icon.setBounds(0, 0, dp(13), dp(13))
        setCompoundDrawablesRelative(null, null, icon, null)
        compoundDrawablePadding = dp(3)
        background = browserCapsuleBackground(gold = true)
        contentDescription = "Clear page and cache. Keep all cookies and site logins."
        isFocusable = true
    }

    private fun browserMenuChip() = android.widget.ImageButton(this).apply {
        val icon = getDrawable(resources.getIdentifier("ic_liquid_grid_menu", "drawable", packageName))!!.mutate()
        setImageDrawable(android.graphics.drawable.LayerDrawable(arrayOf(icon)).apply {
            setLayerSize(0, dp(15), dp(15)); setLayerGravity(0, Gravity.CENTER)
        })
        imageTintList = android.content.res.ColorStateList.valueOf(0xFFC5D0DC.toInt())
        scaleType = ImageView.ScaleType.CENTER
        minimumWidth = dp(48); minimumHeight = dp(48)
        setPadding(0, 0, 0, 0)
        backgroundTintList = null
        background = object : android.graphics.drawable.InsetDrawable(browserCapsuleBackground(), dp(9), 0, dp(9), 0) {
            override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
        }
        contentDescription = "Browser menu"
        isFocusable = true
    }

    /** Draw only on a sibling; website pixels and the live WebView geometry are untouched. */
    private inner class BrowserFireOverlay : View(this@ProxyActivity) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val wave = android.graphics.Path()
        private var phase = 0f
        private var animator: ValueAnimator? = null
        init { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO; isClickable = false }
        fun sweep(midpoint: () -> Unit, finished: () -> Unit) {
            var crossed = false
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 420L
                interpolator = LinearInterpolator()
                addUpdateListener {
                    if (!isAttachedToWindow || !isShown || windowVisibility != View.VISIBLE || !LiquidMotion.enabled(this@BrowserFireOverlay)) {
                        cancelBrowserFireReset(); return@addUpdateListener
                    }
                    phase = it.animatedValue as Float
                    if (!crossed && it.currentPlayTime >= 200L) { crossed = true; midpoint() }
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) { finished() }
                })
                start()
            }
        }
        fun stop() { animator?.removeAllListeners(); animator?.removeAllUpdateListeners(); animator?.cancel(); animator = null }
        override fun onDetachedFromWindow() { cancelBrowserFireReset(); stop(); super.onDetachedFromWindow() }
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != View.VISIBLE) cancelBrowserFireReset()
        }
        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility != View.VISIBLE) cancelBrowserFireReset()
        }
        override fun onDraw(canvas: android.graphics.Canvas) {
            val crest = height * (1.15f - phase * 1.65f)
            val fade = if (phase < .48f) 1f else ((1f - phase) / .52f).coerceIn(0f, 1f)
            paint.shader = android.graphics.LinearGradient(0f, crest - dp(70), 0f, crest + dp(220),
                intArrayOf(0x00BD9C31, 0xDDCF8A34.toInt(), 0xF00F141D.toInt()), null, android.graphics.Shader.TileMode.CLAMP)
            paint.alpha = (220 * fade).toInt()
            wave.reset(); wave.moveTo(0f, height.toFloat()); wave.lineTo(0f, crest)
            val step = width / 8f
            for (i in 0 until 8) {
                val x = i * step
                wave.cubicTo(x + step * .3f, crest - dp(30 + i % 3 * 16),
                    x + step * .6f, crest + dp(24), x + step, crest)
            }
            wave.lineTo(width.toFloat(), height.toFloat()); wave.close(); canvas.drawPath(wave, paint)
            paint.shader = null; paint.color = 0xFFBD9C31.toInt(); paint.alpha = (230 * fade).toInt()
            for (i in 0 until 18) {
                val x = width * ((i * 37 % 101) / 101f)
                val y = crest - dp(18 + i * 19 % 110) - phase * dp(45)
                canvas.drawCircle(x, y, dp(1).toFloat() * (1f + i % 3 * .35f), paint)
            }
        }
    }

    private fun cancelBrowserFireReset() {
        finishBrowserFireReset?.invoke()
    }

    @Suppress("DEPRECATION")
    private fun softBrowserFireReset(webView: WebView, setControlsEnabled: (Boolean) -> Unit) {
        if (web !== webView || browserDataReset != null || browserFireReset || !sessionAlive.get()) return
        browserFireReset = true
        browserNavigationEpoch++
        browserEmptyPage = true; welcomeActive = false
        pendingUrl = null
        invalidateBrowserSource(); cancelBrowserDownloads(); cancelBrowserFileChooser()
        settingBrowserAddress = true; address?.text?.clear(); settingBrowserAddress = false
        browserLoadedUrl = null; browserAddressEdited = false
        address?.let {
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
        }
        browserStatus?.let { main.removeCallbacksAndMessages(it); it.visibility = View.GONE }
        browserProgress?.alpha = 0f
        webView.clearFocus()
        webView.stopLoading(); webView.clearHistory(); webView.clearFormData(); webView.clearCache(true)
        setControlsEnabled(false)
        var blanked = false
        fun midpoint() {
            if (blanked || web !== webView || !sessionAlive.get()) return
            blanked = true
            browserWelcomeAfterBlank = true
            welcomeActive = true
            webView.setBackgroundColor(Color.TRANSPARENT)
            webView.loadUrl("about:blank")
            updateBrowserPageActions()
        }
        finishBrowserFireReset = {
            finishBrowserFireReset = null
            midpoint()
            val overlay = browserFireOverlay
            browserFireOverlay = null
            overlay?.stop(); (overlay?.parent as? ViewGroup)?.removeView(overlay)
            browserFireReset = false
            setControlsEnabled(true)
        }
        val frame = webView.parent as? FrameLayout
        if (frame == null || !frame.isAttachedToWindow || !frame.isShown || frame.windowVisibility != View.VISIBLE || !LiquidMotion.enabled(frame)) {
            cancelBrowserFireReset(); return
        }
        val overlay = BrowserFireOverlay()
        browserFireOverlay = overlay
        frame.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
        overlay.sweep(::midpoint) { cancelBrowserFireReset() }
    }

    private fun showBrowserMenu(webView: WebView, setControlsEnabled: (Boolean) -> Unit) {
        if (browserDataReset != null || browserFireReset || isFinishing || isDestroyed) return
        val card = liquid.column().apply {
            background = liquid.shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(text("Browser menu", 17, colors().foreground), layout().apply { bottomMargin = dp(8) })
        }
        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        fun option(label: String, action: () -> Unit) = liquid.cardTextButton(label) {
            dialog.dismiss(); action()
        }.apply { minimumHeight = dp(48); minHeight = dp(48) }
        card.addView(option("Cookie Editor") { showBrowserCookieEditor() }, layout())
        card.addView(option("Clear Data") { confirmBrowserDataReset(webView, setControlsEnabled) }, layout(top = 4))
        toolDialogs.add(dialog)
        dialog.setOnDismissListener { toolDialogs.remove(dialog) }
        dialog.show()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    }

    private fun showBrowserCookieEditor() {
        if (browserDataReset != null || browserFireReset || isFinishing || isDestroyed) return
        val epoch = browserCookieEpoch.get()
        val alive = java.util.concurrent.atomic.AtomicBoolean(true)
        var busy = false
        var loadedUrl = ""
        val card = object : LinearLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val visible = android.graphics.Rect()
                getWindowVisibleDisplayFrame(visible)
                val cap = minOf((resources.displayMetrics.heightPixels * .86f).toInt(),
                    visible.height().takeIf { it > 0 } ?: resources.displayMetrics.heightPixels,
                    View.MeasureSpec.getSize(heightMeasureSpec).takeIf { it > 0 } ?: Int.MAX_VALUE)
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.EXACTLY))
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = liquid.shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        val heading = liquid.row().apply {
            addView(text("Cookie Editor", 18, colors().foreground), LinearLayout.LayoutParams(0, CONTENT, 1f))
            addView(liquid.cardTextButton("Close") { dialog.dismiss() }.apply { minimumHeight = dp(48) })
        }
        card.addView(heading, layout())
        val form = liquid.column()
        val scroller = ScrollView(this).apply { isFillViewport = false; addView(form, ViewGroup.LayoutParams(MATCH, CONTENT)) }
        card.addView(scroller, LinearLayout.LayoutParams(MATCH, 0, 1f))
        fun field(label: String, value: String = "", cap: Int = 4096): EditText {
            form.addView(text(label, 12, colors().secondary), layout(top = 8))
            return EditText(this).apply {
                setText(value); textSize = 13f; setTextColor(colors().foreground); setHintTextColor(colors().secondary)
                setSingleLine(true); minHeight = dp(48)
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                filters = arrayOf(android.text.InputFilter.LengthFilter(cap))
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
                contentDescription = label
                background = liquid.shape(0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
                setPadding(dp(10), dp(8), dp(10), dp(8))
                form.addView(this, layout(top = 3))
            }
        }
        val initial = web?.url.orEmpty().takeIf { runCatching { BrowserSource.cookieUrl(it) }.isSuccess }.orEmpty()
        val target = field("Target URL", initial, 8192).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val load = liquid.cardTextButton("Load / Refresh") {}.apply { minimumHeight = dp(48) }
        form.addView(load, layout(top = 4))
        form.addView(text("Android CookieManager exposes name=value pairs on read and supports full attributes on write. Original Domain, Path, expiry, SameSite, Secure and HttpOnly attributes are not available. Edit sets the attributes below; deletion tries host/domain scope at the selected Path (default /).", 12, colors().secondary), layout(top = 8))
        val status = text("Enter a target URL and load its cookies.", 12, colors().secondary).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        form.addView(status, layout(top = 8))
        val list = liquid.column()
        form.addView(list, layout(top = 8))
        val composerHeading = text("Add / Edit Cookie", 16, colors().foreground)
        form.addView(composerHeading, layout(top = 12))
        val name = field("Name")
        val value = field("Value")
        val domain = field("Domain (optional)", cap = 253)
        val path = field("Path", "/")
        val maxAge = field("Max-Age (seconds, optional)", cap = 20).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
        }
        form.addView(text("SameSite", 12, colors().secondary), layout(top = 8))
        val sites = listOf("Default", "Lax", "Strict", "None")
        val sameSite = android.widget.Spinner(this).apply {
            minimumHeight = dp(48)
            contentDescription = "SameSite"
            adapter = object : android.widget.ArrayAdapter<String>(this@ProxyActivity, android.R.layout.simple_spinner_item, sites) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getView(position, convertView, parent) as TextView).apply { setTextColor(colors().foreground); minimumHeight = dp(48) }
                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getDropDownView(position, convertView, parent) as TextView).apply {
                        setTextColor(colors().foreground); setBackgroundColor(0xFF0F141D.toInt()); minimumHeight = dp(48)
                    }
            }.apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            background = liquid.shape(0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
        }
        form.addView(sameSite, layout(top = 3))
        fun check(label: String) = android.widget.CheckBox(this).apply {
            text = label; textSize = 13f; setTextColor(colors().foreground); minimumHeight = dp(48)
            buttonTintList = android.content.res.ColorStateList.valueOf(0xFFBD9C31.toInt())
            form.addView(this, layout())
        }
        val secure = check("Secure")
        val httpOnly = check("HttpOnly")
        val reload = check("Reload current page after changes (matching host)")
        sameSite.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (sites[position] == "None") secure.isChecked = true
                secure.isEnabled = sites[position] != "None"
            }
        }
        fun feedback(message: String, error: Boolean = false) {
            status.text = message; status.setTextColor(if (error) colors().error else colors().secondary)
        }
        fun available(): Boolean {
            if (busy) return false
            if (browserCookieEpoch.get() != epoch || browserDataReset != null) {
                feedback("Browser data was reset. Close and reopen Cookie Editor.", true); return false
            }
            return alive.get() && sessionAlive.get()
        }
        fun targetUrl(): String? = runCatching { BrowserSource.cookieUrl(target.text.toString()).toASCIIString() }
            .onFailure { feedback(it.message ?: "Invalid target URL.", true) }.getOrNull()
        lateinit var render: (List<BrowserSource.CookiePair>) -> Unit
        fun readCookies(url: String) {
            if (!available()) return
            busy = true; load.isEnabled = false; feedback("Loading cookies…")
            enqueueBrowserCookieWork { done ->
                val result = runCatching {
                    require(alive.get() && browserCookieEpoch.get() == epoch) { "Cookie operation expired. Reopen the editor." }
                    BrowserSource.parseCookieHeader(CookieManager.getInstance().getCookie(url))
                }
                done()
                main.post {
                    if (!alive.get() || !sessionAlive.get() || !dialog.isShowing) return@post
                    busy = false; load.isEnabled = true
                    if (browserCookieEpoch.get() != epoch) { feedback("Browser data was reset. Reopen Cookie Editor.", true); return@post }
                    result.onSuccess { pairs ->
                        loadedUrl = url; list.removeAllViews(); render(pairs)
                        feedback("${pairs.size} cookies · ${BrowserSource.cookieUrl(url).host}")
                    }.onFailure { feedback(it.message ?: "Could not read cookies.", true) }
                }
            }
        }
        fun writeCookies(url: String, headers: List<String>) {
            if (!available()) return
            val reloadAfter = reload.isChecked
            busy = true; load.isEnabled = false; feedback("Saving cookies…")
            enqueueBrowserCookieWork { done ->
                val cookies = runCatching { CookieManager.getInstance() }.getOrElse {
                    done()
                    main.post {
                        if (alive.get() && sessionAlive.get() && dialog.isShowing) {
                            busy = false; load.isEnabled = true; feedback("Cookie provider unavailable.", true)
                        }
                    }
                    return@enqueueBrowserCookieWork
                }
                fun complete(error: String?) {
                    val failure = runCatching { cookies.flush() }.exceptionOrNull()
                    done()
                    // Publish after done's queue turn releases the process navigation gate.
                    browserCookieWorker.post { main.post publish@{
                        if (!alive.get() || !sessionAlive.get() || !dialog.isShowing) return@publish
                        busy = false; load.isEnabled = true
                        if (browserCookieEpoch.get() != epoch) { feedback("Browser data was reset. Reopen Cookie Editor.", true); return@publish }
                        if (error != null || failure != null) { feedback(error ?: "Cookie flush failed.", true); return@publish }
                        if (reloadAfter && browserDataReset == null && !browserFireReset) {
                            val currentHost = runCatching { BrowserSource.cookieUrl(web?.url.orEmpty()).host }.getOrNull()
                            if (currentHost.equals(BrowserSource.cookieUrl(url).host, ignoreCase = true)) refreshBrowserPage()
                        }
                        readCookies(url)
                    } }
                }
                fun next(index: Int) {
                    if (index == headers.size) { complete(null); return }
                    try {
                        synchronized(browserCookieLock) {
                            if (!alive.get() || browserCookieEpoch.get() != epoch) { complete("Cookie operation expired. Reopen the editor."); return }
                            cookies.setCookie(url, headers[index]) { accepted ->
                                if (accepted) next(index + 1) else complete("WebView rejected this cookie. Check its attributes and domain.")
                            }
                        }
                    } catch (_: Exception) { complete("Could not save this cookie.") }
                }
                next(0)
            }
        }
        render = { pairs ->
            pairs.forEach { pair ->
                val item = liquid.column().apply {
                    background = liquid.shape(0xFF080A0E.toInt(), 10, 0xFF232B38.toInt())
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    addView(text("Name: ${pair.name}", 13, colors().foreground).apply { setTextIsSelectable(true) }, layout())
                    addView(text("Value: ${pair.value}", 12, colors().secondary).apply { setTextIsSelectable(true) }, layout(top = 3))
                }
                val actions = liquid.row()
                actions.addView(liquid.cardTextButton("Edit") {
                    if (available()) {
                        target.setText(loadedUrl); name.setText(pair.name); value.setText(pair.value)
                        domain.setText(""); path.setText("/"); maxAge.setText("")
                        sameSite.setSelection(0); secure.isChecked = false; httpOnly.isChecked = false
                        feedback("Editing ${pair.name}. Choose attributes; original attributes are unavailable.")
                        scroller.post { scroller.smoothScrollTo(0, composerHeading.top) }
                    }
                }.apply { minimumHeight = dp(48) }, LinearLayout.LayoutParams(0, CONTENT, 1f))
                actions.addView(liquid.cardTextButton("Copy") { copyToolText("Cookie", "${pair.name}=${pair.value}") }
                    .apply { minimumHeight = dp(48) }, LinearLayout.LayoutParams(0, CONTENT, 1f))
                actions.addView(liquid.cardTextButton("Delete") {
                    if (available()) runCatching { BrowserSource.deleteCookieHeaders(loadedUrl, pair.name, path.text.toString()) }
                        .onSuccess { writeCookies(loadedUrl, it) }.onFailure { feedback(it.message ?: "Invalid deletion scope.", true) }
                }.apply { minimumHeight = dp(48) }, LinearLayout.LayoutParams(0, CONTENT, 1f))
                item.addView(actions, layout(top = 4)); list.addView(item, layout(top = 6))
            }
        }
        form.addView(liquid.cardTextButton("Save Cookie") {
            if (available()) targetUrl()?.let { url ->
                val cookie = BrowserSource.CookieWrite(name.text.toString(), value.text.toString(), domain.text.toString(),
                    path.text.toString(), maxAge.text.toString(), sites[sameSite.selectedItemPosition], secure.isChecked, httpOnly.isChecked)
                runCatching { BrowserSource.setCookieHeader(url, cookie) }.onSuccess { writeCookies(url, listOf(it)) }
                    .onFailure { feedback(it.message ?: "Invalid cookie.", true) }
            }
        }.apply { minimumHeight = dp(48) }, layout(top = 8))
        load.setOnClickListener { if (available()) targetUrl()?.let(::readCookies) }
        card.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
                // adjustResize/visible-frame cap owns the IME; pad only remaining system edges.
                view.setPadding(dp(16) + bars.left, dp(12) + bars.top, dp(16) + bars.right,
                    dp(12) + if (ime.bottom > 0) 0 else bars.bottom)
                view.requestLayout()
            }
            insets
        }
        toolDialogs.add(dialog)
        dialog.setOnDismissListener { alive.set(false); toolDialogs.remove(dialog) }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            clearFlags(android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            @Suppress("DEPRECATION")
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setLayout((resources.displayMetrics.widthPixels * .94f).toInt(), (resources.displayMetrics.heightPixels * .86f).toInt())
        }
        card.requestApplyInsets()
        if (initial.isNotEmpty()) readCookies(initial)
    }

    private fun confirmBrowserDataReset(webView: WebView, setControlsEnabled: (Boolean) -> Unit) {
        if (web !== webView || browserDataReset != null || isFinishing || isDestroyed) return
        showObsidianConfirmDialog(
            badge = "BROWSER DATA", badgeColor = 0xFFCC5652.toInt(), title = "Clear browser data?",
            message = "Clear this app’s cache, cookies, site storage and Browser back history for all sites? You may be signed out. Proxy History and certificates are not affected.",
             negativeLabel = "Cancel", positiveLabel = "Clear data", isDanger = true) {
                browserNavigationEpoch++
                cancelBrowserFireReset()
                browserWelcomeAfterBlank = false; browserWelcomeHistoryPending = false
                synchronized(browserCookieLock) { browserCookieEpoch.incrementAndGet() }
                val reset = BrowserDataReset(setControlsEnabled)
                browserDataReset = reset
                browserEmptyPage = true
                invalidateBrowserSource()
                updateBrowserPageActions()
                cancelBrowserFileChooser()
                cancelBrowserDownloads()
                pendingUrl = null // Do not resume an old destination when proxy routing becomes ready.
                setControlsEnabled(false)
                browserLoadedUrl = null
                browserAddressEdited = false
                settingBrowserAddress = true
                address?.text?.clear()
                settingBrowserAddress = false
                browserProgress?.alpha = 0f
                showBrowserDataStatus("Clearing browser data…", colors().secondary)
                main.postDelayed({ finishBrowserDataReset(reset, success = false) }, reset, 10_000L)
                try {
                    webView.stopLoading()
                    welcomeActive = false
                    webView.loadUrl("about:blank")
                } catch (_: Exception) {
                    finishBrowserDataReset(reset, success = false)
                }
            }
    }

    private fun showObsidianConfirmDialog(badge: String, badgeColor: Int, title: String, message: String,
                                         negativeLabel: String, positiveLabel: String, isDanger: Boolean = false,
                                         onNegative: () -> Unit = {}, onPositive: () -> Unit) {
        fun surface(fill: Int, radius: Int, stroke: Int = 0xFF232B38.toInt()) =
            android.graphics.drawable.GradientDrawable().apply {
                setColor(fill)
                cornerRadius = dp(radius).toFloat()
                setStroke(dp(1), stroke)
            }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = surface(0xFF0F141D.toInt(), 14)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            addView(text(badge, 10, badgeColor).apply {
                typeface = Typeface.DEFAULT_BOLD
                background = surface(0xFF181E29.toInt(), 6, 0xFF2D3542.toInt())
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }, LinearLayout.LayoutParams(CONTENT, CONTENT))
            addView(text(title, 17, 0xFFF2F4F7.toInt()).apply {
                typeface = Typeface.DEFAULT_BOLD
            }, layout(top = 8))
        }
        val body = text(message, 13, 0xFFC5D0DC.toInt()).apply { setLineSpacing(0f, 1.25f) }
        val bodyScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                    dp(240) else minOf(dp(240), View.MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.AT_MOST))
            }
        }.apply {
            isFillViewport = false
            addView(body, ViewGroup.LayoutParams(MATCH, CONTENT))
        }
        // Only the message shrinks on short windows; both actions remain outside the scroller.
        card.addView(bodyScroll, LinearLayout.LayoutParams(MATCH, CONTENT, 1f).apply { topMargin = dp(10) })
        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        fun action(label: String, positive: Boolean, click: () -> Unit) = android.widget.Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (!positive) 0xFFC5D0DC.toInt() else if (isDanger) 0xFFCC5652.toInt() else 0xFF080A0E.toInt())
            backgroundTintList = null
            val drawable = when {
                !positive -> surface(0xFF080A0E.toInt(), 8)
                isDanger -> surface(0xFF2D1618.toInt(), 8, 0xFFCC5652.toInt())
                else -> surface(0xFFD6B56D.toInt(), 8, 0xFFD6B56D.toInt())
            }
            background = android.graphics.drawable.InsetDrawable(drawable, 0, dp(7), 0, dp(7))
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { click(); dialog.dismiss() }
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(action(negativeLabel, false, onNegative), LinearLayout.LayoutParams(0, CONTENT, 1f))
            addView(View(this@ProxyActivity), LinearLayout.LayoutParams(dp(10), 0))
            addView(action(positiveLabel, true, onPositive), LinearLayout.LayoutParams(0, CONTENT, 1f))
        }
        card.addView(actions, layout(top = 16))
        toolDialogs.add(dialog)
        dialog.setOnDismissListener { toolDialogs.remove(dialog) }
        dialog.show()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    }

    private fun clearAfterBlank(webView: WebView, reset: BrowserDataReset) {
        if (!reset.waitingForBlank) return
        reset.waitingForBlank = false
        // The old page has been replaced: do not let its scripts repopulate storage,
        // and clear back entries after the new document is in history.
        try {
            webView.clearCache(true)
            webView.clearFormData()
            webView.clearHistory()
            WebStorage.getInstance().deleteAllData()
            enqueueBrowserCookieWork { done ->
                // Full reset never restores a launch snapshot, including after its UI timeout.
                try {
                    val cookies = CookieManager.getInstance()
                    cookies.removeAllCookies {
                        val flushed = runCatching { cookies.flush() }.isSuccess // Android may do disk I/O here.
                        done()
                        main.post { finishBrowserDataReset(reset, success = flushed) }
                    }
                } catch (_: Exception) {
                    done()
                    main.post { finishBrowserDataReset(reset, success = false) }
                }
            }
        } catch (_: Exception) {
            finishBrowserDataReset(reset, success = false)
        }
    }

    private fun finishBrowserDataReset(reset: BrowserDataReset, success: Boolean) {
        if (browserDataReset !== reset || isFinishing || isDestroyed) return
        main.removeCallbacksAndMessages(reset)
        browserDataReset = null
        reset.setControlsEnabled(true)
        if (success) showBrowserDataStatus("Browser cache, cookies & storage cleared", colors().success, briefly = true)
        else showBrowserDataStatus("Could not confirm browser data was cleared. Try again.", colors().error)
    }

    private fun showBrowserDataStatus(message: String, color: Int, briefly: Boolean = false) {
        val status = browserStatus ?: return
        main.removeCallbacksAndMessages(status)
        status.setTextColor(color)
        status.text = message
        status.visibility = View.VISIBLE
        if (briefly) {
            val accessibility = getSystemService(android.view.accessibility.AccessibilityManager::class.java)
            val timeout = accessibility.getRecommendedTimeoutMillis(5_000,
                android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT)
            main.postDelayed({ if (status.text == message) status.visibility = View.GONE }, status, timeout.toLong())
        }
    }

    private fun section(title: String, description: String) = liquid.section(title, description)

    private fun proxySection(title: String, description: String) = liquid.section(title, description).apply {
        background = liquid.proxySurface()
        elevation = 0f
    }

    private fun scroll(content: LinearLayout) = ScrollView(this).apply {
        isFillViewport = true
        clipToPadding = false
        setPadding(0, 0, 0, dp(12))
        addView(content, FrameLayout.LayoutParams(MATCH, CONTENT))
        LiquidMotion.watch(this)
    }

    /** Wrap-height controls, stacked on narrow/large-text displays rather than clipped. */
    private fun actions(vararg buttons: TextView) = LinearLayout(this).apply {
        val stacked = resources.configuration.screenWidthDp < 360 || resources.configuration.fontScale > 1.25f
        orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        buttons.forEachIndexed { index, button ->
            addView(button, if (stacked) layout(if (index == 0) 0 else 8)
                else liquid.touch().apply { if (index > 0) marginStart = dp(8) })
        }
    }

    private fun buildProxyControls() {
        val p = colors()
        proxyCard = liquid.panel().apply {
            val radius = liquid.dim("panel_radius").toFloat()
            val base = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF0B0E14.toInt()); cornerRadius = radius
            }
            val smoke = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0x28D6B56D, 0x0FD6B56D, 0x04080A0E)
            ).apply { cornerRadius = radius }
            val edge = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.TRANSPARENT); cornerRadius = radius
                setStroke(dp(1), 0x78D6B56D)
            }
            background = android.graphics.drawable.LayerDrawable(arrayOf(base, smoke, edge))
            elevation = 0f
            addView(buildCaptureModeControls(), layout())
            val state = liquid.row()
            statusDot = View(this@ProxyActivity).apply {
                background = round(p.muted, 5)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                LiquidMotion.watch(this)
            }
            state.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
            statusLabel = text("Proxy stopped", 18, p.foreground).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                LiquidMotion.watch(this)
            }
            state.addView(statusLabel, LinearLayout.LayoutParams(0, CONTENT, 1f))
            addView(state)
            statusSubtitle = text("Loopback browser proxy · selected-app VPN is separate", 12, p.secondary)
            addView(statusSubtitle, layout(top = 6))
            pendingLabel = chip("0 PAUSED", p.secondary, liquid.methodStripColor)
            addView(pendingLabel, layout(top = 8))
            startButton = liquid.proxyControlButton("Start proxy", primary = true) { toggleCapture() }.apply {
                liquid.icon(this, "play", currentTextColor)
                compoundDrawableTintList = textColors
            }
            addView(startButton, layout(top = 12))
        }
        interceptButton = liquid.proxyControlButton("Request interception · Off") { proxy.setIntercept(!proxy.interceptHttp) }
        responseInterceptButton = liquid.proxyControlButton("Response interception · Off") { proxy.setInterceptResponses(!proxy.interceptResponses) }
        tlsButton = liquid.proxyControlButton("HTTPS inspection · Off") { toggleTlsInspection() }
    }

    // Phase 2 capture-scope controls. Selection is consent preparation, never capture.
    private fun buildCaptureModeControls(): LinearLayout = liquid.column().apply {
        val segments = liquid.row()
        captureBrowserButton = liquid.cardTextButton("In-App Browser") { selectCaptureMode(CaptureMode.IN_APP_BROWSER) }
        captureVpnButton = liquid.cardTextButton("External Apps (VPN)") { selectCaptureMode(CaptureMode.EXTERNAL_VPN) }
        segments.addView(captureBrowserButton, LinearLayout.LayoutParams(0, CONTENT, 1f))
        segments.addView(captureVpnButton, LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(4) })
        addView(segments, layout())
        targetAppBar = liquid.column().apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF131923.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0xFF263040.toInt())
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            val row = liquid.row().apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(View(this@ProxyActivity).apply {
                background = liquid.shape(0xFFD6B56D.toInt(), 3)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(8) })
            targetAppSummary = text("No target apps selected", 13, 0xFFF2F4F7.toInt()).apply {
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            row.addView(targetAppSummary, LinearLayout.LayoutParams(0, CONTENT, 1f))
            row.addView(liquid.cardTextButton("Select Apps") { showTargetAppPicker() }.apply {
                setTextColor(0xFFD6B56D.toInt())
                background = object : android.graphics.drawable.InsetDrawable(
                    android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(colors().ripple),
                        liquid.shape(0xFF1E242D.toInt(), 6, 0xFF2D3542.toInt()), liquid.shape(Color.WHITE, 6)),
                    0, dp(10), 0, dp(10)) {
                    override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
                }
            },
                LinearLayout.LayoutParams(CONTENT, CONTENT).apply { marginStart = dp(4) })
            addView(row)
            addView(text("Selected apps only · IPv4 capture; IPv6 fast-fallback", 11, 0xFF8E9BAE.toInt()), layout(top = 4))
            targetChromeWarning = text("Chrome does not trust user-installed CA certificates on Android 7+. Use Brave Browser instead for HTTPS inspection.", 11, 0xFFE0B170.toInt()).apply {
                background = liquid.shape(0xFF2A1E12.toInt(), 8, 0xFFE0B170.toInt())
                setPadding(dp(8), dp(6), dp(8), dp(6))
                visibility = View.GONE
            }
            addView(targetChromeWarning, layout(top = 6))
        }
        addView(targetAppBar, layout(top = 8).apply { bottomMargin = dp(10) })
    }

    private fun selectCaptureMode(mode: CaptureMode) {
        if (proxy.running) return // Stop the existing browser session before changing mode.
        appScope.captureMode = mode
        render()
    }

    private fun renderCaptureMode() {
        val external = appScope.captureMode == CaptureMode.EXTERNAL_VPN
        captureBrowserButton?.let {
            it.isEnabled = !proxy.running
            liquid.styleCardTextButton(it, selected = !external)
        }
        captureVpnButton?.let {
            it.isEnabled = !proxy.running
            liquid.styleCardTextButton(it, selected = external)
        }
        targetAppBar?.visibility = if (external) View.VISIBLE else View.GONE
        val selected = appScope.selectedPackages.sorted()
        targetChromeWarning?.visibility = if (selected.any { it in setOf(
            "com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary") }) View.VISIBLE else View.GONE
        val names = selected.take(3).map { pkg -> targetAppLabels.getOrPut(pkg) {
            runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
        } }
        targetAppSummary?.text = if (selected.isEmpty()) "No target apps selected"
            else "${selected.size} ${if (selected.size == 1) "app" else "apps"} selected · ${names.joinToString(", ")}${if (selected.size > 3) ", …" else ""}"
    }

    private fun toggleCapture() {
        toggleProxy()
    }

    private fun startExternalCapture() {
        if (appScope.selectedPackages.isEmpty()) {
            toast("Select at least one app or browser first.")
            showTargetAppPicker()
            return
        }
        try {
            requestNotificationPermissionIfNeeded()
            refreshCaState()
            val inspectionCa = runCatching { if (caInstalled) caVault.load() else null }.getOrNull()
            ProxyRuntime.startProxy(applicationContext, inspectionCa)
            render()
            val prep = VpnService.prepare(this)
            if (prep != null) startActivityForResult(prep, VPN_CONSENT_REQUEST)
            else startExternalVpn()
        } catch (failure: Throwable) {
            failExternalStart(failure)
        }
    }

    private fun startExternalVpn() {
        try {
            ProxyRuntime.startVpn(applicationContext)
            render()
        } catch (failure: Throwable) {
            failExternalStart(failure)
        }
    }

    private fun failExternalStart(failure: Throwable) {
        ProxyRuntime.recordError(failure)
        ProxyRuntime.stopProxy(applicationContext)
        val message = failure.message?.takeIf { it.isNotBlank() } ?: failure.toString()
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        render()
    }

    private fun showTargetAppPicker() {
        if (targetAppPicker?.isShowing == true) return
        val p = colors()
        val content = liquid.column().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val search = liquid.workbenchField("Search apps by name or package ID", limit = 256).apply {
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        content.addView(search, layout())
        val quick = liquid.row()
        content.addView(HorizontalScrollView(this).apply { addView(quick); isHorizontalScrollBarEnabled = false }, layout())
        val system = android.widget.CheckBox(this).apply {
            text = "Show system apps"
            setTextColor(p.foreground)
            minHeight = dp(48)
        }
        content.addView(system, layout())
        val appRows = liquid.column()
        content.addView(ScrollView(this).apply { addView(appRows) }, LinearLayout.LayoutParams(MATCH, 0, 1f))
        val spinnerView = object : ImageView(this) {
            private var rotationAnimator: ObjectAnimator? = null
            fun stopRotation() {
                rotationAnimator?.cancel()
                rotationAnimator = null
            }
            private fun syncRotation() {
                if (!isAttachedToWindow || !isShown || windowVisibility != View.VISIBLE || !LiquidMotion.enabled(this)) {
                    stopRotation()
                } else if (rotationAnimator == null) {
                    rotationAnimator = ObjectAnimator.ofFloat(this, View.ROTATION, 0f, 360f).apply {
                        duration = 900L
                        interpolator = LinearInterpolator()
                        repeatCount = ValueAnimator.INFINITE
                        start()
                    }
                }
            }
            override fun onAttachedToWindow() { super.onAttachedToWindow(); syncRotation() }
            override fun onDetachedFromWindow() { stopRotation(); super.onDetachedFromWindow() }
            override fun onVisibilityChanged(changedView: View, visibility: Int) {
                super.onVisibilityChanged(changedView, visibility)
                syncRotation()
            }
            override fun onWindowVisibilityChanged(visibility: Int) {
                super.onWindowVisibilityChanged(visibility)
                syncRotation()
            }
        }.apply {
            setImageResource(resources.getIdentifier("ic_liquid_spinner", "drawable", packageName))
            imageTintList = android.content.res.ColorStateList.valueOf(0xFFD6B56D.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val loading = liquid.column().apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(36), 0, dp(36))
            addView(spinnerView, LinearLayout.LayoutParams(dp(32), dp(32)))
            addView(text("Loading installed apps...", 12, 0xFF8E9BAE.toInt()), layout(top = 10).apply { width = CONTENT })
        }
        content.addView(loading, layout())
        fun stopLoading() {
            spinnerView.stopRotation()
            loading.visibility = View.GONE
        }
        val status = text("", 12, p.secondary)
        content.addView(status, layout(top = 4))
        val dialog = AlertDialog.Builder(this).setTitle("Select Apps").setView(content)
            .setNegativeButton("Clear", null).setPositiveButton("Done", null).create()
        targetAppPicker = dialog
        toolDialogs.add(dialog)
        dialog.setOnDismissListener {
            stopLoading()
            toolJobs.remove(dialog)?.cancel(true)
            toolDialogs.remove(dialog)
            targetAppPicker = null
        }
        var apps = emptyList<AppScopeStore.InstalledApp>()
        val browserChips = mutableMapOf<String, TextView>()
        val appChecks = mutableMapOf<String, android.widget.CheckBox>()
        fun bindSelection() {
            val selected = appScope.selectedPackages
            appChecks.forEach { (pkg, check) -> check.isChecked = pkg in selected }
            browserChips.forEach { (pkg, button) -> liquid.styleCardTextButton(button, selected = pkg in selected) }
            status.text = "${selected.size} selected · selection saved locally"
            renderCaptureMode()
        }
        fun setSelected(pkg: String, checked: Boolean) {
            val selected = appScope.selectedPackages
            appScope.selectedPackages = if (checked) selected + pkg else selected - pkg
            bindSelection()
        }
        fun bindApps() {
            appRows.removeAllViews()
            appChecks.clear()
            val query = search.text.toString().trim()
            val visible = apps.filter {
                (system.isChecked || !it.isSystem || it.isBrowser) &&
                    (it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true))
            }
            visible.forEach { app ->
                val row = liquid.row().apply { minimumHeight = dp(56) }
                row.addView(ImageView(this).apply {
                    setImageDrawable(app.icon)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(8) })
                val labels = liquid.column()
                labels.addView(text(app.label, 14, p.foreground))
                labels.addView(text(app.packageName, 12, p.secondary))
                row.addView(labels, LinearLayout.LayoutParams(0, CONTENT, 1f))
                val check = android.widget.CheckBox(this).apply {
                    minWidth = dp(48); minHeight = dp(48)
                    contentDescription = "${app.label}, ${app.packageName}"
                    isChecked = app.packageName in appScope.selectedPackages
                    setOnCheckedChangeListener { _, checked ->
                        if (checked != (app.packageName in appScope.selectedPackages)) setSelected(app.packageName, checked)
                    }
                }
                appChecks[app.packageName] = check
                row.addView(check)
                row.setOnClickListener { check.isChecked = !check.isChecked }
                appRows.addView(row, layout(top = 4))
            }
            if (visible.isEmpty()) appRows.addView(text("No matching apps. Try another search or show system apps.", 12, p.secondary))
            bindSelection()
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { bindApps() }
            override fun afterTextChanged(s: Editable?) {}
        })
        system.setOnCheckedChangeListener { _, _ -> bindApps() }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(round(0xFF0F141D.toInt(), 22))
            setLayout(MATCH, (resources.displayMetrics.heightPixels * .85f).toInt())
            @Suppress("DEPRECATION")
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            appScope.selectedPackages = emptySet()
            bindSelection() // Clear stays open and also clears filtered/hidden selections.
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { dialog.dismiss() }
        try {
            toolJobs[dialog] = toolWorker.submit {
                val result = runCatching { appScope.installedApps(includeSystemApps = true) }
                main.post {
                    toolJobs.remove(dialog)
                    if (!sessionAlive.get() || !dialog.isShowing) return@post
                    stopLoading()
                    result.onSuccess { discovered ->
                        apps = discovered
                        apps.forEach { targetAppLabels[it.packageName] = it.label }
                        apps.filter { it.isBrowser }.forEach { app ->
                            val button = liquid.cardTextButton(app.label) {
                                setSelected(app.packageName, app.packageName !in appScope.selectedPackages)
                            }
                            browserChips[app.packageName] = button
                            quick.addView(button, LinearLayout.LayoutParams(CONTENT, CONTENT).apply { marginEnd = dp(4) })
                        }
                        bindApps()
                    }.onFailure { status.text = "Could not list apps. Close and try again." }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            stopLoading()
            status.text = "Local tools are busy. Close and try again."
        }
    }
    // End Phase 2 capture-scope controls.

    private fun buildProxyPage(): ScrollView {
        val p = colors()
        val content = liquid.column()
        content.addView(liquid.heading("Proxy", "Traffic control / local workspace"))
        proxyPills.values.forEach { it.animator?.cancel() }
        proxyPills.clear()
        proxySections.clear()
        val segments = liquid.row()
        ProxySection.entries.forEach { item ->
            val pill = proxySectionPill(item)
            proxyPills[item] = pill
            segments.addView(pill.target, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                if (item != ProxySection.SITEMAP) marginEnd = dp(6)
            })
        }
        content.addView(segments, layout(top = 8))
        val config = liquid.column()
        config.addView(proxyCard, layout(top = 16))
        config.addView(buildMatchReplaceCard(), layout(top = 12))
        val request = liquid.column()
        interceptRulesButton = matchReplaceButton("Intercept Rules") { showInterceptRules() }
        dropAllButton = matchReplaceButton("Drop All", 0xFFCC5652.toInt()) { proxy.resolveAllPaused(drop = true); changed() }
        forwardAllButton = matchReplaceButton("Forward All") { proxy.resolveAllPaused(drop = false); changed() }
        request.addView(actions(interceptRulesButton!!, dropAllButton!!, forwardAllButton!!), layout(top = 8))
        val queue = liquid.row()
        queue.addView(text("Intercept queue", 18, p.foreground).apply { isAccessibilityHeading = true }, LinearLayout.LayoutParams(0, CONTENT, 1f))
        request.addView(queue, layout(top = 12))
        queueLabel = text("No paused traffic", 12, p.secondary).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        request.addView(queueLabel, layout(top = 4))
        pauseFilterButtons.clear()
        val filterRow = liquid.row()
        listOf(
            PauseFilter.ALL to "All (0)",
            PauseFilter.REQUEST to "↑ Request (0)",
            PauseFilter.RESPONSE to "↓ Response (0)"
        ).forEachIndexed { idx, (filter, label) ->
            val btn = liquid.cardTextButton(label) {
                pauseFilter = filter
                applyPauseFilter(proxy.pending().size, proxy.pendingResponses().size)
            }
            liquid.styleCardTextButton(btn, selected = filter == pauseFilter)
            pauseFilterButtons[filter] = btn
            filterRow.addView(btn, LinearLayout.LayoutParams(0, CONTENT, 1f).apply {
                if (idx > 0) marginStart = dp(6)
            })
        }
        request.addView(filterRow, layout(top = 8))
        pausedRows = liquid.column()
        pauseCards.clear()
        request.addView(pausedRows, layout())
        val intercept = proxySection("Interception", "Pause HTTP and inspected HTTPS inline. Forward sends the original unless edited. Edits recalculate Content-Length. Turning a control off releases its originals; decisions expire after 120 seconds.")
        intercept.addView(tlsButton, layout(top = 12))
        intercept.addView(interceptButton, layout(top = 8))
        intercept.addView(responseInterceptButton, layout(top = 8))
        intercept.addView(text("HTTPS inspection requires a generated and installed CA. Proxy start enables inspection when available; you can turn it off here. Request/response interception default to off.", 12, p.secondary), layout(top = 8))
        config.addView(intercept, layout(top = 16))
        val certificates = proxySection("Certificate / HTTPS lab", "Generate or export the public CA, then install it yourself in Android Settings → Security → Install CA certificate (wording varies). Export is not proof of installation. User CA trust may be restricted; pinning is never bypassed.")
        caState = text("", 12, p.gold)
        certificates.addView(caState, layout(top = 12))
        caExportButton = liquid.proxyControlButton(if (hasCa) "Export CA certificate" else "Generate CA", primary = true) { manageCa() }.apply {
            liquid.icon(this, "export", currentTextColor)
            compoundDrawableTintList = textColors
        }
        certificates.addView(caExportButton, layout(top = 12))
        certificates.addView(liquid.proxyControlButton("Delete CA", danger = true) { deleteCa() }, layout(top = 8))
        config.addView(certificates, layout(top = 12))
        val sitemap = buildSitemapPage()
        proxySections[ProxySection.CONFIG] = config
        proxySections[ProxySection.REQUEST] = request
        proxySections[ProxySection.SITEMAP] = sitemap
        proxySections.values.forEach { content.addView(it, layout()) }
        selectProxySection(proxySection)
        return scroll(content)
    }

    private fun buildSitemapPage(): LinearLayout {
        val p = colors()
        val content = liquid.column()
        val card = liquid.column().apply {
            background = liquid.shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val heading = liquid.row()
        heading.addView(ImageView(this).apply {
            setImageResource(resources.getIdentifier("ic_liquid_sitemap", "drawable", packageName))
            imageTintList = android.content.res.ColorStateList.valueOf(0xFFD6B56D.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) })
        heading.addView(text("Sitemap", 14, p.foreground).apply {
            typeface = Typeface.DEFAULT_BOLD; includeFontPadding = false
            setSingleLine(true); isAccessibilityHeading = true
        })
        sitemapStatus = text("", 11, p.secondary).apply {
            setSingleLine(true); ellipsize = TextUtils.TruncateAt.END; includeFontPadding = false
            background = liquid.shape(0xFF141922.toInt(), 6, 0xFF232B38.toInt())
            setPadding(dp(6), dp(3), dp(6), dp(3))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        heading.addView(sitemapStatus, LinearLayout.LayoutParams(0, CONTENT, 1f).apply {
            marginStart = dp(6); marginEnd = dp(6)
        })
        heading.addView(text("Discovery", 11, p.secondary).apply { setSingleLine(true); includeFontPadding = false })
        sitemapToggle = android.widget.Switch(this).apply {
            contentDescription = "Sitemap discovery"; minHeight = dp(48); minWidth = dp(48)
            isChecked = sitemapEnabled
            setOnCheckedChangeListener { _, checked ->
                if (checked) { sitemapEnabled = true; startSitemap() } else stopSitemap()
            }
        }
        heading.addView(sitemapToggle, LinearLayout.LayoutParams(CONTENT, dp(48)).apply { marginStart = dp(4) })
        card.addView(heading, LinearLayout.LayoutParams(MATCH, dp(48)))
        // Inset visuals keep the entire field's native 48dp input/focus target.
        fun fieldBackground(radius: Int) = object : android.graphics.drawable.InsetDrawable(
            liquid.shape(0xFF080A0E.toInt(), radius, 0xFF232B38.toInt()), 0, dp(6), 0, dp(6)) {
            override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
        }
        val targetRow = liquid.row()
        sitemapTarget = EditText(this).apply {
            hint = "https://example.com or host"; setSingleLine(true); minHeight = dp(48)
            textSize = 12.5f; includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL
            background = fieldBackground(8); setPadding(dp(10), 0, dp(10), 0)
            contentDescription = "Sitemap target"
            setTextColor(p.foreground); setHintTextColor(p.secondary)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setText(sitemapResult?.target.orEmpty())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun afterTextChanged(s: Editable?) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (sitemapBindingTarget) return
                    cancelSitemapWork(); sitemapResult = null; sitemapExpanded.clear(); sitemapExpanded.add("/")
                    renderSitemap(); setSitemapStatus(if (sitemapEnabled) "Target changed · tap Scan" else "OFF · no discovery")
                }
            })
        }
        targetRow.addView(sitemapTarget, LinearLayout.LayoutParams(0, dp(48), 1f))
        targetRow.addView(liquid.sitemapControlButton("Targets") { showSitemapTargets() },
            LinearLayout.LayoutParams(CONTENT, dp(48)).apply { marginStart = dp(6) })
        targetRow.addView(liquid.sitemapControlButton("Scan", primary = true) { startSitemap() },
            LinearLayout.LayoutParams(CONTENT, dp(48)).apply { marginStart = dp(6) })
        card.addView(targetRow, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(6) })
        val searchRow = liquid.row()
        val searchCapsule = liquid.row().apply {
            background = fieldBackground(18); setPadding(dp(10), 0, dp(10), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        searchCapsule.addView(ImageView(this).apply {
            setImageResource(resources.getIdentifier("ic_liquid_search", "drawable", packageName))
            imageTintList = android.content.res.ColorStateList.valueOf(0xFF8E9BAE.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(6) })
        val search = EditText(this).apply {
            hint = "Search paths, params, status..."; setSingleLine(true); minHeight = dp(48)
            textSize = 12.5f; includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL
            background = null; setPadding(0, 0, 0, 0)
            contentDescription = "Search paths, params, status..."
            setTextColor(p.foreground); setHintTextColor(p.secondary); setText(sitemapFilter.keyword)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun afterTextChanged(s: Editable?) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    sitemapFilter = sitemapFilter.copy(keyword = s?.toString().orEmpty()); sitemapVisibleLimit = 200; renderSitemap()
                }
            })
        }
        searchCapsule.addView(search, LinearLayout.LayoutParams(0, dp(48), 1f))
        // Forward taps on the decorative icon/padding to the native editor and keyboard.
        searchCapsule.setOnClickListener {
            search.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .showSoftInput(search, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        searchCapsule.isFocusable = false
        searchRow.addView(searchCapsule, LinearLayout.LayoutParams(0, dp(48), 1f))
        sitemapFiltersButton = liquid.sitemapControlButton("Filters") { showSitemapFilters() }
        searchRow.addView(sitemapFiltersButton, LinearLayout.LayoutParams(CONTENT, dp(48)).apply { marginStart = dp(6) })
        searchRow.addView(liquid.sitemapControlButton("Clear", danger = true) {
            stopSitemap(); sitemapResult = null; sitemapExpanded.clear(); sitemapExpanded.add("/")
            sitemapVisibleLimit = 200; sitemapTarget?.setText(""); renderSitemap()
        }, LinearLayout.LayoutParams(CONTENT, dp(48)).apply { marginStart = dp(6) })
        card.addView(searchRow, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(6) })
        content.addView(card, layout(top = 16))
        sitemapRows = liquid.column()
        content.addView(sitemapRows, layout(top = 6))
        renderSitemap()
        return content
    }

    private fun setSitemapStatus(message: String) {
        sitemapStatusMessage = message
        bindSitemapSummary()
    }

    private fun bindSitemapSummary() {
        val summary = "$sitemapMatchingCount / ${sitemapResult?.endpoints?.size ?: 0} · $sitemapStatusMessage"
        sitemapStatus?.apply {
            text = summary
            contentDescription = "$sitemapMatchingCount matching endpoints, ${sitemapResult?.endpoints?.size ?: 0} total · $sitemapStatusMessage${sitemapResult?.target?.let { " · $it" }.orEmpty()}"
        }
    }

    private fun cancelSitemapWork() {
        sitemapEpoch.incrementAndGet()
        sitemapEngine?.cancel(); sitemapEngine = null
        sitemapFuture?.cancel(true); sitemapFuture = null
        sitemapHistoryFuture?.cancel(true); sitemapHistoryFuture = null
        sitemapWorker.queue.clear()
        sitemapHistoryWorker.queue.clear(); sitemapHistoryDirty = false
        main.removeCallbacks(sitemapPublish); sitemapPublishPending.set(false); sitemapProgress.set(null)
        sitemapDialogs.toList().forEach { it.dismiss() }; sitemapDialogs.clear()
    }

    private fun stopSitemap() {
        sitemapEnabled = false
        cancelSitemapWork()
        sitemapToggle?.isChecked = false
        setSitemapStatus("OFF · no discovery")
    }

    private fun startSitemap() {
        if (!sitemapEnabled || !sessionAlive.get()) { toast("Enable Sitemap discovery first."); return }
        val history = proxy.history()
        val entered = sitemapTarget?.text?.toString().orEmpty()
        val target = if (entered.isBlank()) SitemapEngine.historyTargets(history).firstOrNull()
            else SitemapEngine.normalizeTarget(entered, history)
        if (target == null && entered.isBlank()) { setSitemapStatus("ON · waiting for an HTTP(S) target"); return }
        if (target == null) { setSitemapStatus("Enter a credential-free HTTP(S) target."); return }
        cancelSitemapWork()
        sitemapResult = null; sitemapExpanded.clear(); sitemapExpanded.add("/"); sitemapVisibleLimit = 200
        sitemapBindingTarget = true
        try { sitemapTarget?.setText(target.resolve("/").toString()) } finally { sitemapBindingTarget = false }
        val epoch = sitemapEpoch.get()
        val engine = SitemapEngine { ref ->
            val generation = proxy.historyGeneration
            if (sitemapEpoch.get() != epoch || !sessionAlive.get()) null
            else proxy.loadBodyPrefix(ref, SitemapEngine.MAX_BODY).takeIf { proxy.historyGeneration == generation && sitemapEpoch.get() == epoch }
        }
        sitemapEngine = engine; engine.enable()
        engine.begin(target) { snapshot ->
            if (sitemapEpoch.get() == epoch && sessionAlive.get()) {
                sitemapProgress.updateAndGet { pending ->
                    if (sitemapEpoch.get() != epoch || pending != null &&
                        (pending.first > epoch || pending.first == epoch && pending.second.revision >= snapshot.revision)) pending
                    else epoch to snapshot
                }
                if (sitemapPublishPending.compareAndSet(false, true)) main.postDelayed(sitemapPublish, 120L)
            }
        }
        renderSitemap()
        setSitemapStatus("Discovering ${target.rawAuthority}…")
        updateLiveSitemap()
    }

    /** Runs from the existing runtime observer's coalesced UI callback, regardless of visible route. */
    private fun updateLiveSitemap() {
        if (!sitemapEnabled || !sessionAlive.get()) return
        val engine = sitemapEngine ?: run {
            if (sitemapTarget?.text.isNullOrBlank()) startSitemap()
            return
        }
        sitemapHistoryDirty = true
        if (sitemapHistoryFuture != null) return
        val epoch = sitemapEpoch.get()
        val initial = sitemapFuture == null
        sitemapHistoryDirty = false
        try {
            sitemapHistoryFuture = sitemapHistoryWorker.submit {
                val generation = proxy.historyGeneration
                val history = proxy.history().map { it.copy() }
                val result = runCatching { engine.ingest(history, generation) }
                main.post {
                    if (!sessionAlive.get() || !sitemapEnabled || sitemapEpoch.get() != epoch) return@post
                    sitemapHistoryFuture = null
                    if (result.isFailure) setSitemapStatus("History scan unavailable · tap Scan to retry")
                    if (initial && result.isSuccess) {
                        try {
                            sitemapFuture = sitemapWorker.submit {
                                runCatching { engine.probeRobots() }
                            }
                        } catch (_: java.util.concurrent.RejectedExecutionException) {
                            setSitemapStatus("Network worker stopping · tap Scan to retry")
                        }
                    }
                    if (sitemapHistoryDirty || proxy.historyGeneration != generation) updateLiveSitemap()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { setSitemapStatus("History worker stopping · tap Scan to retry") }
    }

    private fun sitemapDialog(title: String, content: LinearLayout): AlertDialog {
        lateinit var dialog: AlertDialog
        dialog = showWorkbenchDialog(title, content) { sitemapDialogs.remove(dialog) }
        dialog.window?.setBackgroundDrawable(round(0xFF0F141D.toInt(), 22, 0xFF232B38.toInt()))
        sitemapDialogs.add(dialog)
        return dialog
    }

    private fun showSitemapTargets() {
        val content = liquid.column().apply { setPadding(dp(20), dp(8), dp(20), dp(12)) }
        val targets = SitemapEngine.historyTargets(proxy.history())
        lateinit var dialog: AlertDialog
        targets.forEach { target ->
            content.addView(liquid.proxyControlButton(target.toString()) {
                dialog.dismiss(); sitemapTarget?.setText(target.toString())
                if (sitemapEnabled) startSitemap()
            }, layout(top = 4))
        }
        if (targets.isEmpty()) content.addView(text("No HTTP targets in History. Enter a host above; opaque CONNECT tunnels are excluded.", 13, colors().secondary))
        dialog = sitemapDialog("Targets", content)
    }

    private fun showSitemapFilters() {
        val content = liquid.column().apply { setPadding(dp(20), dp(8), dp(20), dp(12)) }
        fun check(label: String, checked: Boolean, change: (Boolean) -> Unit) {
            content.addView(android.widget.CheckBox(this).apply {
                text = label; setTextColor(colors().foreground); minHeight = dp(48); isChecked = checked
                setOnCheckedChangeListener { _, value -> change(value); sitemapVisibleLimit = 200; renderSitemap() }
            }, layout())
        }
        content.addView(text("Sources · none selected shows all", 13, colors().gold))
        SitemapEngine.Source.entries.forEach { source -> check(source.label, source in sitemapFilter.sources) {
            sitemapFilter = sitemapFilter.copy(sources = if (it) sitemapFilter.sources + source else sitemapFilter.sources - source)
        } }
        content.addView(text("Status · none selected shows all", 13, colors().gold), layout(top = 8))
        (1..5).forEach { status -> check("${status}xx", status in sitemapFilter.statuses) {
            sitemapFilter = sitemapFilter.copy(statuses = if (it) sitemapFilter.statuses + status else sitemapFilter.statuses - status)
        } }
        check("Hide static files", sitemapFilter.hideStatic) { sitemapFilter = sitemapFilter.copy(hideStatic = it) }
        check("Hide JS", sitemapFilter.hideJs) { sitemapFilter = sitemapFilter.copy(hideJs = it) }
        check("Has Params", sitemapFilter.hasParams) { sitemapFilter = sitemapFilter.copy(hasParams = it) }
        check("Hide History 404", sitemapFilter.hideHistory404) { sitemapFilter = sitemapFilter.copy(hideHistory404 = it) }
        sitemapDialog("Sitemap filters", content)
    }

    private fun renderSitemap() {
        val rows = sitemapRows ?: return
        rows.removeAllViews()
        val result = sitemapResult
        val tree = result?.tree(sitemapFilter)
        sitemapMatchingCount = tree?.count ?: 0
        bindSitemapSummary()
        sitemapFiltersButton?.apply {
            val active = sitemapFilter.copy(keyword = "") != SitemapEngine.Filter()
            liquid.styleSitemapControlButton(this, selected = active)
            contentDescription = if (active) "Sitemap filters, custom filters active" else "Sitemap filters, defaults"
        }
        if (result == null) { rows.addView(text("Choose a target and enable discovery to build its tree.", 13, colors().secondary)); return }
        checkNotNull(tree)
        if (tree.count == 0) { rows.addView(text("No matching endpoints", 14, colors().secondary), layout(top = 12)); return }
        var shown = 0
        var more = false
        val searching = sitemapFilter.keyword.isNotBlank()
        fun treeRow(depth: Int, folder: Boolean, label: String, chevron: String = "", click: () -> Unit): LinearLayout {
            val row = liquid.row().apply {
                minimumHeight = dp(48); isClickable = true; isFocusable = true
                setPadding(dp(8), 0, dp(8), 0)
                background = liquid.shape(0xFF0F141D.toInt(), 4)
                setOnClickListener { click() }
            }
            repeat(depth) {
                row.addView(FrameLayout(this).apply {
                    addView(View(this@ProxyActivity).apply { setBackgroundColor(0xFF263040.toInt()) },
                        FrameLayout.LayoutParams(dp(1), MATCH, Gravity.CENTER_HORIZONTAL))
                }, LinearLayout.LayoutParams(dp(16), MATCH))
            }
            row.addView(text(chevron, 12, colors().secondary), LinearLayout.LayoutParams(dp(16), CONTENT))
            row.addView(ImageView(this).apply {
                setImageResource(resources.getIdentifier(if (folder) "ic_liquid_folder" else "ic_liquid_file", "drawable", packageName))
                imageTintList = android.content.res.ColorStateList.valueOf(if (folder) 0xFFD6B56D.toInt() else 0xFF8E9BAE.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            row.addView(text(label, 13, if (folder) colors().gold else colors().foreground).apply {
                setSingleLine(true); ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, CONTENT, 1f))
            return row
        }
        fun compactPill(value: String, ink: Int) = liquid.badge(value, ink).apply {
            setSingleLine(true); maxLines = 1; textSize = 9.5f
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        fun branch(directory: SitemapEngine.Directory, depth: Int) {
            if (shown >= sitemapVisibleLimit) { more = true; return }
            val expanded = directory.path in sitemapExpanded || searching
            val label = if (directory.path == "/") java.net.URI(result.target).rawAuthority else directory.path.trimEnd('/').substringAfterLast('/') + "/"
            rows.addView(treeRow(depth, true, "$label  (${directory.count})", if (expanded) "▾" else "▸") {
                if (!sitemapExpanded.add(directory.path)) sitemapExpanded.remove(directory.path)
                renderSitemap()
            }.apply { contentDescription = "${directory.path}, ${directory.count} endpoints, ${if (expanded) "expanded" else "collapsed"}" }, layout())
            shown++
            if (!expanded) return
            directory.endpoints.forEach { row ->
                if (shown >= sitemapVisibleLimit) { more = true; return@forEach }
                val name = row.path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" } +
                    (if (row.path.endsWith('/') && row.path != "/") "/" else "") + java.net.URI(row.url).rawQuery?.let { "?$it" }.orEmpty()
                val card = treeRow(depth + 1, false, name) {
                    if (sitemapEnabled) showSitemapEndpoint(row) else toast("Enable Sitemap to open endpoint actions.")
                }
                val badgeStatuses = row.displayedStatuses
                card.addView(compactPill(row.method, liquid.methodColor(row.method)))
                if (badgeStatuses.isEmpty()) card.addView(compactPill("—", colors().secondary))
                else badgeStatuses.forEach { (source, status) ->
                    val statusColor = when (status / 100) { 2 -> 0xFF76C182.toInt(); 3 -> colors().gold; 4, 5 -> 0xFFCC5652.toInt(); else -> colors().secondary }
                    val label = if (badgeStatuses.size > 1) "${if (source == SitemapEngine.Source.HISTORY) "H" else "R"} $status" else status.toString()
                    card.addView(compactPill(label, statusColor))
                }
                card.contentDescription = "${row.method} ${row.path}, status ${row.status ?: "unknown"}, ${row.parameters.size} parameters, ${row.sources.joinToString { it.label }}"
                rows.addView(card, layout()); shown++
            }
            directory.directories.forEach { branch(it, depth + 1) }
        }
        branch(tree, 0)
        if (more) rows.addView(liquid.proxyControlButton("Show more") { sitemapVisibleLimit += 200; renderSitemap() }, layout(top = 8))
    }

    private fun showSitemapEndpoint(row: SitemapEngine.Endpoint) {
        if (!sitemapEnabled) return
        val content = liquid.column().apply { setPadding(dp(20), dp(8), dp(20), dp(12)) }
        val statusText = row.displayedStatuses.joinToString(" · ") { "${it.first.label}: ${it.second}" }.ifEmpty { "unprobed" }
        content.addView(text("${row.method} ${row.url}\nStatus: $statusText\nMIME: ${row.mime.ifEmpty { "unknown" }}\nSources: ${row.sources.joinToString { it.label }}", 14, colors().foreground).apply { setTextIsSelectable(true) })
        content.addView(text("Parameters\n" + row.parameters.joinToString("\n") { "${it.name} · ${it.kind}" }.ifEmpty { "None observed" }, 13, colors().secondary), layout(top = 12))
        content.addView(liquid.proxyControlButton("Copy URL") { copyToolText("URL", row.url) }, layout(top = 12))
        lateinit var dialog: AlertDialog
        content.addView(liquid.proxyControlButton("Send to Repeater", primary = true) {
            runCatching { SitemapEngine.repeaterDraft(row) }.onSuccess { (raw, scheme) ->
                dialog.dismiss(); openRepeaterDraft(raw, scheme)
            }.onFailure { toast("Could not create a valid request draft.") }
        }, layout(top = 8))
        content.addView(text("Creates an unsent request draft.", 12, colors().secondary), layout(top = 4))
        dialog = sitemapDialog("Endpoint details", content)
    }

    private fun proxySectionPill(item: ProxySection): ProxyPill {
        val surface = HubUiController.HubSurface(0xCC0E1219.toInt(), dp(20).toFloat(),
            0xFF283140.toInt(), 0xFF283140.toInt(), resources.displayMetrics.density)
        val visual = liquid.row().apply {
            gravity = Gravity.CENTER; setPadding(dp(6), 0, dp(6), 0); background = surface
        }
        val icon = ImageView(this).apply {
            val id = resources.getIdentifier("ic_liquid_${item.icon}", "drawable", packageName)
            if (id != 0) setImageDrawable(getDrawable(id)?.mutate())
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        visual.addView(icon, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) })
        val caption = text(item.label, 13, 0xFFC5D0DC.toInt()).apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            includeFontPadding = false; setLineSpacing(0f, 1f)
            setSingleLine(true); ellipsize = TextUtils.TruncateAt.END
        }
        visual.addView(caption, LinearLayout.LayoutParams(CONTENT, CONTENT))
        val target = FrameLayout(this).apply {
            minimumHeight = dp(48); isFocusable = true; isClickable = true
            contentDescription = "Proxy ${item.label}"
            setOnClickListener { if (proxySection != item) selectProxySection(item, animate = true) }
            addView(visual, FrameLayout.LayoutParams(MATCH, dp(38), Gravity.CENTER))
        }
        return ProxyPill(target, surface, caption, icon).also { pill ->
            target.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    pill.animator?.cancel(); pill.animator = null
                    paintProxyPill(pill, if (proxySection == item) 1f else 0f)
                }
            })
        }
    }

    private fun selectProxySection(section: ProxySection, animate: Boolean = false) {
        val changed = proxySection != section
        proxySection = section
        proxySections.forEach { (item, view) -> view.visibility = if (item == section) View.VISIBLE else View.GONE }
        if (changed) (proxySections[section]?.parent?.parent as? ScrollView)?.scrollTo(0, 0)
        proxyPills.forEach { (item, pill) ->
            pill.target.isSelected = item == section
            pill.animator?.cancel(); pill.animator = null
            val end = if (item == section) 1f else 0f
            if (animate && pill.target.isLaidOut && pill.target.isAttachedToWindow && LiquidMotion.enabled(pill.target)) {
                pill.animator = ValueAnimator.ofFloat(pill.progress, end).apply {
                    duration = 200L; interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                    addUpdateListener { paintProxyPill(pill, it.animatedValue as Float) }; start()
                }
            } else paintProxyPill(pill, end)
        }
    }

    private fun paintProxyPill(pill: ProxyPill, progress: Float) {
        fun blend(from: Int, to: Int) = android.animation.ArgbEvaluator().evaluate(progress, from, to) as Int
        pill.progress = progress
        pill.surface.apply {
            fill = blend(0xCC0E1219.toInt(), 0xFF111318.toInt())
            overlay = blend(0x00D6B56D, 0x26D6B56D)
            rimStart = blend(0xFF283140.toInt(), 0xFFD6B56D.toInt())
            rimEnd = blend(0xFF283140.toInt(), 0x66D6B56D)
            rimWidth = (1f + .2f * progress) * resources.displayMetrics.density; invalidateSelf()
        }
        pill.caption.setTextColor(blend(0xFFC5D0DC.toInt(), 0xFFF2F4F7.toInt()))
        pill.icon.imageTintList = android.content.res.ColorStateList.valueOf(blend(0xFFC5D0DC.toInt(), 0xFFD6B56D.toInt()))
    }

    private fun showInterceptRules() {
        val initial = proxy.getInterceptRules()
        val card = liquid.column().apply {
            background = liquid.shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        card.addView(text("Intercept Rules", 18, 0xFFF2F4F7.toInt()).apply { isAccessibilityHeading = true })
        val form = liquid.column()
        val enabled = android.widget.CheckBox(this).apply {
            text = "Enable intercept rules"; setTextColor(0xFFF2F4F7.toInt()); minHeight = dp(48)
            buttonTintList = android.content.res.ColorStateList.valueOf(0xFFD6B56D.toInt())
            isChecked = initial.enabled
        }
        form.addView(enabled)
        form.addView(text("Filters combine with AND; entries within a filter use OR. Exclusions win. Empty filters allow all. Applies to requests and responses when their interception control is on.", 12, 0xFF8E9BAE.toInt()))
        fun chips(label: String, values: List<String>, selected: MutableSet<String>, single: Boolean = false, all: Boolean = false) {
            form.addView(text(label, 12, 0xFF8E9BAE.toInt()), layout(top = 12))
            val row = liquid.row()
            val buttons = linkedMapOf<String, TextView>()
            fun paint() = buttons.forEach { (value, button) ->
                val active = if (value == "ALL") selected.isEmpty() else value in selected
                button.isSelected = active
                button.setTextColor(if (active) 0xFF080A0E.toInt() else 0xFFD6B56D.toInt())
                button.background = android.graphics.drawable.InsetDrawable(liquid.shape(
                    if (active) 0xFFD6B56D.toInt() else 0xFF141922.toInt(), 8, 0xFFD6B56D.toInt()), 0, dp(8), 0, dp(8))
                button.contentDescription = "$value, ${if (active) "selected" else "unselected"}"
            }
            (if (all) listOf("ALL") + values else values).forEach { value ->
                val button = matchReplaceButton(value) {
                    when {
                        value == "ALL" -> selected.clear()
                        single -> { selected.clear(); selected.add(value) }
                        !selected.remove(value) -> selected.add(value)
                    }
                    paint()
                }
                buttons[value] = button
                row.addView(button, LinearLayout.LayoutParams(CONTENT, dp(48)).apply { marginEnd = dp(6) })
            }
            paint()
            form.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) })
        }
        val scopes = mutableSetOf(initial.scope.name)
        chips("Scope target", InterceptScope.entries.map { it.name }, scopes, single = true)
        val modes = mutableSetOf(initial.patternMode.name)
        chips("Pattern mode", InterceptPatternMode.entries.map { it.name }, modes, single = true)
        fun field(label: String, values: List<String>, lines: Boolean = false): EditText {
            form.addView(text(label, 12, 0xFF8E9BAE.toInt()), layout(top = 10))
            return EditText(this).apply {
                setText(values.joinToString(if (lines) "\n" else ", "))
                textSize = 13f; setTextColor(0xFFF2F4F7.toInt()); setHintTextColor(0xFF8E9BAE.toInt())
                hint = if (lines) "One pattern per line" else "Comma-separated; empty allows all"
                typeface = Typeface.MONOSPACE
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                filters = arrayOf(android.text.InputFilter.LengthFilter(65536)); maxLines = 4; minHeight = dp(48)
                background = liquid.shape(0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
                setPadding(dp(10), dp(10), dp(10), dp(10))
                form.addView(this, layout(top = 4))
            }
        }
        val includes = field("Include URL / host patterns", initial.includePatterns, lines = true)
        val excludes = field("Exclude URL / host patterns", initial.excludePatterns, lines = true)
        val includeExtensions = field("Include extensions", initial.includeExtensions)
        val excludeExtensions = field("Exclude extensions", initial.excludeExtensions)
        form.addView(matchReplaceButton("Reset static defaults") {
            includeExtensions.setText("")
            excludeExtensions.setText(InterceptRuleConfig.DEFAULT_STATIC_EXTENSIONS.joinToString(", "))
        })
        val commonMimes = listOf("text/html", "application/json", "text/*", "application/xml", "image/*")
        val mimes = initial.mimeTypes.filter { it in commonMimes }.toMutableSet()
        chips("MIME types", commonMimes, mimes)
        val customMimes = field("Custom MIME types (supports *)", initial.mimeTypes.filterNot { it in commonMimes })
        form.addView(text("Requests without Content-Type pass this filter. Responses use their response Content-Type.", 12, 0xFF8E9BAE.toInt()), layout(top = 4))
        val methods = initial.methods.toMutableSet()
        chips("HTTP methods", listOf("GET", "POST", "PUT", "PATCH", "DELETE"), methods, all = true)
        card.addView(ScrollView(this).apply { addView(form) }, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(12) })
        val error = text("", 12, 0xFFCC5652.toInt()).apply {
            visibility = View.GONE; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        card.addView(error, layout(top = 8))
        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        fun entries(field: EditText, lines: Boolean = false): List<String> =
            field.text.toString().split(if (lines) '\n' else ',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val actions = liquid.row()
        actions.addView(matchReplaceButton("Cancel", 0xFF8E9BAE.toInt()) { dialog.dismiss() }, LinearLayout.LayoutParams(0, CONTENT, 1f))
        actions.addView(matchReplaceButton("Save Rules", primary = true) {
            val config = InterceptRuleConfig(enabled.isChecked, InterceptScope.valueOf(scopes.single()),
                InterceptPatternMode.valueOf(modes.single()), entries(includes, true), entries(excludes, true),
                entries(includeExtensions), entries(excludeExtensions), (mimes + entries(customMimes)).toList(), methods.toList())
            val invalid = config.validate()
            if (invalid != null) { error.text = invalid; error.visibility = View.VISIBLE }
            else { proxy.saveInterceptRules(applicationContext, config); renderPaused(); dialog.dismiss() }
        }, LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(8) })
        card.addView(actions, layout(top = 10))
        toolDialogs.add(dialog)
        dialog.setOnDismissListener { toolDialogs.remove(dialog) }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            @Suppress("DEPRECATION")
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setLayout(minOf(resources.displayMetrics.widthPixels - dp(24), dp(560)), (resources.displayMetrics.heightPixels * .85f).toInt())
        }
    }

    private fun matchReplaceButton(label: String, ink: Int = 0xFFD6B56D.toInt(), primary: Boolean = false,
                                   click: () -> Unit): TextView = android.widget.Button(this).apply {
        text = label; isAllCaps = false; textSize = 12f; typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (primary) 0xFF080A0E.toInt() else ink)
        backgroundTintList = null
        background = object : android.graphics.drawable.InsetDrawable(
            liquid.shape(if (primary) 0xFFD6B56D.toInt() else 0xFF141922.toInt(), 8, ink), 0, dp(8), 0, dp(8)) {
            override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
        }
        minHeight = dp(48); minimumHeight = dp(48); minWidth = dp(48); minimumWidth = dp(48)
        setPadding(dp(8), 0, dp(8), 0); elevation = 0f; stateListAnimator = null
        setOnClickListener { click() }
    }

    private fun buildMatchReplaceCard(): LinearLayout {
        val card = liquid.column().apply {
            background = liquid.shape(0xFF0F141D.toInt(), 16, 0xFF232B38.toInt())
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val header = liquid.row()
        val title = liquid.row()
        title.addView(text("Match & Replace", 15, 0xFFF2F4F7.toInt()).apply { typeface = Typeface.DEFAULT_BOLD; isAccessibilityHeading = true })
        matchReplaceCounter = text("Off", 11, 0xFF8E9BAE.toInt()).apply {
            background = liquid.shape(0xFF141922.toInt(), 6, 0xFF232B38.toInt())
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        title.addView(matchReplaceCounter, LinearLayout.LayoutParams(CONTENT, CONTENT).apply { marginStart = dp(6) })
        header.addView(title, LinearLayout.LayoutParams(0, CONTENT, 1f))
        header.addView(matchReplaceButton("+ Add Rule") { showMatchReplaceEditor() })
        card.addView(header)
        card.addView(text("Auto-modify HTTP and inspected HTTPS requests/responses on the fly.", 12, 0xFF8E9BAE.toInt()), layout(top = 4))
        matchReplaceRows = liquid.column()
        card.addView(matchReplaceRows, layout(top = 8))
        renderedMatchReplaceRules = null
        renderMatchReplace()
        return card
    }

    private fun renderMatchReplace() {
        val rows = matchReplaceRows ?: return
        val rules = proxy.getMatchReplaceRules()
        if (renderedMatchReplaceRules == rules) return
        renderedMatchReplaceRules = rules
        val active = rules.count { it.enabled }
        matchReplaceCounter?.apply {
            text = if (active == 0) "Off" else "$active active"
            setTextColor(if (active == 0) 0xFF8E9BAE.toInt() else 0xFFD6B56D.toInt())
        }
        rows.removeAllViews()
        rules.forEach { rule ->
            val row = liquid.row().apply {
                background = liquid.shape(0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
                setPadding(dp(10), dp(5), dp(10), dp(5))
            }
            row.addView(matchReplaceButton(if (rule.enabled) "● On" else "○ Off",
                if (rule.enabled) 0xFF76C182.toInt() else 0xFF8E9BAE.toInt()) {
                proxy.toggleMatchReplaceRule(applicationContext, rule.id); renderMatchReplace()
            }.apply {
                textSize = 11f
                background = object : android.graphics.drawable.InsetDrawable(
                    liquid.shape(0xFF141922.toInt(), 6, currentTextColor), 0, dp(12), 0, dp(12)) {
                    override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
                }
                setPadding(dp(8), 0, dp(8), 0)
                contentDescription = "${rule.type.label}, ${rule.comment}, ${if (rule.enabled) "on" else "off"}. Toggle rule."
            }, LinearLayout.LayoutParams(CONTENT, dp(48)))
            val detail = liquid.column().apply {
                minimumHeight = dp(48); isFocusable = true
                contentDescription = "Edit ${rule.type.label}: ${rule.comment}"
                setOnClickListener { showMatchReplaceEditor(rule) }
            }
            val caption = liquid.row()
            caption.addView(text(rule.type.label, 11, 0xFFD6B56D.toInt()).apply {
                typeface = Typeface.DEFAULT_BOLD
                background = liquid.shape(0xFF141922.toInt(), 4)
                setPadding(dp(3), dp(2), dp(3), dp(2))
            })
            if (rule.isRegex) caption.addView(text("Regex", 10, 0xFF8E9BAE.toInt()).apply {
                background = liquid.shape(0xFF141922.toInt(), 4, 0xFF232B38.toInt())
                setPadding(dp(3), dp(2), dp(3), dp(2))
            }, LinearLayout.LayoutParams(CONTENT, CONTENT).apply { marginStart = dp(4) })
            caption.addView(text(rule.comment, 12, 0xFFF2F4F7.toInt()).apply {
                setSingleLine(true); ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(4) })
            detail.addView(caption)
            detail.addView(text(if (rule.match.isEmpty()) "+ Add: ${rule.replace}" else "${rule.match}  →  ${rule.replace.ifEmpty { "(remove)" }}", 11, 0xFFC5D0DC.toInt()).apply {
                typeface = Typeface.MONOSPACE; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, layout(top = 1))
            row.addView(detail, LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(8) })
            row.addView(matchReplaceButton("×", 0xFFCC5652.toInt()) {
                showObsidianConfirmDialog("MATCH & REPLACE", 0xFFCC5652.toInt(), "Delete rule?",
                    rule.comment.ifEmpty { rule.type.label }, "Cancel", "Delete", isDanger = true) {
                    proxy.deleteMatchReplaceRule(applicationContext, rule.id); renderMatchReplace()
                }
            }.apply {
                textSize = 12f; gravity = Gravity.CENTER; includeFontPadding = false
                background = object : android.graphics.drawable.InsetDrawable(
                    liquid.shape(0xFF161215.toInt(), 6, 0xFF4A2528.toInt()), dp(12), dp(12), dp(12), dp(12)) {
                    override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
                }
                setPadding(0, 0, 0, 0)
                contentDescription = "Delete ${rule.type.label}: ${rule.comment}"
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            rows.addView(row, layout(top = 4))
        }
        if (rules.isEmpty()) rows.addView(text("No rules. Add a rule to modify traffic.", 12, 0xFF8E9BAE.toInt()))
    }

    private fun showMatchReplaceEditor(existing: MatchReplaceRule? = null) {
        val card = liquid.column().apply {
            background = liquid.shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        card.addView(text(if (existing == null) "Add Match & Replace Rule" else "Edit Match & Replace Rule", 17, 0xFFF2F4F7.toInt()).apply { typeface = Typeface.DEFAULT_BOLD })
        val form = liquid.column()
        form.addView(text("Type", 12, 0xFF8E9BAE.toInt()))
        val types = MatchReplaceType.entries
        val spinner = android.widget.Spinner(this).apply {
            minimumHeight = dp(48)
            background = liquid.shape(0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
            setPaddingRelative(dp(10), 0, dp(36), 0)
            setPopupBackgroundDrawable(liquid.shape(0xFF0F141D.toInt(), 8, 0xFF232B38.toInt()))
            adapter = object : android.widget.ArrayAdapter<String>(this@ProxyActivity, android.R.layout.simple_spinner_item, types.map { it.label }) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getView(position, convertView, parent) as TextView).apply { setTextColor(0xFFF2F4F7.toInt()); textSize = 13f }
                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getDropDownView(position, convertView, parent) as TextView).apply {
                        setTextColor(0xFFF2F4F7.toInt()); setBackgroundColor(0xFF0F141D.toInt()); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL
                    }
            }
            setSelection(types.indexOf(existing?.type ?: MatchReplaceType.REQUEST_HEADER))
        }
        val typeSelector = FrameLayout(this).apply {
            addView(spinner, FrameLayout.LayoutParams(MATCH, CONTENT))
            addView(text("▾", 14, 0xFFD6B56D.toInt()).apply {
                gravity = Gravity.CENTER
                includeFontPadding = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(14) })
        }
        form.addView(typeSelector, layout(top = 4))
        fun field(label: String, value: String, limit: Int, mono: Boolean = true): EditText {
            form.addView(text(label, 12, 0xFF8E9BAE.toInt()), layout(top = 10))
            return EditText(this).apply {
                setText(value); textSize = 13f
                setTextColor(0xFFF2F4F7.toInt()); setHintTextColor(0xFF8E9BAE.toInt())
                if (mono) typeface = Typeface.MONOSPACE
                background = liquid.shape(0xFF080A0E.toInt(), 8, 0xFF232B38.toInt())
                setPadding(dp(10), dp(10), dp(10), dp(10)); minHeight = dp(48)
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                maxLines = 4; filters = arrayOf(android.text.InputFilter.LengthFilter(limit))
                form.addView(this, layout(top = 4))
            }
        }
        val match = field("Match", existing?.match.orEmpty(), 512)
        val replace = field("Replace", existing?.replace.orEmpty(), 2048)
        val comment = field("Comment", existing?.comment.orEmpty(), 120, mono = false).apply { hint = "Optional rule description" }
        val regex = android.widget.CheckBox(this).apply {
            text = "Regex match"; setTextColor(0xFFF2F4F7.toInt()); minHeight = dp(48)
            buttonTintList = android.content.res.ColorStateList.valueOf(0xFFD6B56D.toInt())
            isChecked = existing?.isRegex == true
        }
        form.addView(regex, layout(top = 8))
        fun hints() {
            val header = types[spinner.selectedItemPosition] in setOf(MatchReplaceType.REQUEST_HEADER, MatchReplaceType.RESPONSE_HEADER)
            match.hint = if (header) "Regex / text to match - leave blank to add a new header" else "Text or regex pattern to match"
            replace.hint = if (header) "e.g. X-Custom-IP-Authorization: 127.0.0.1" else "Replacement text"
        }
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { hints() }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        hints()
        card.addView(ScrollView(this).apply { addView(form) }, LinearLayout.LayoutParams(MATCH, CONTENT, 1f).apply { topMargin = dp(12) })
        val error = text("", 12, 0xFFCC5652.toInt()).apply { visibility = View.GONE; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        card.addView(error, layout(top = 8))
        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        val actions = liquid.row()
        actions.addView(matchReplaceButton("Cancel", 0xFF8E9BAE.toInt()) { dialog.dismiss() }, LinearLayout.LayoutParams(0, CONTENT, 1f))
        actions.addView(matchReplaceButton("Save Rule", primary = true) {
            val rule = MatchReplaceRule(id = existing?.id ?: java.util.UUID.randomUUID().toString(), enabled = existing?.enabled ?: true,
                type = types[spinner.selectedItemPosition], match = match.text.toString(), replace = replace.text.toString(),
                comment = comment.text.toString(), isRegex = regex.isChecked)
            val current = proxy.getMatchReplaceRules()
            val updated = if (existing == null) current + rule else current.map { if (it.id == rule.id) rule else it }
            val invalid = MatchReplaceEngine.validateRule(rule) ?: MatchReplaceEngine.validateRules(updated)
            if (invalid != null) { error.text = invalid; error.visibility = View.VISIBLE }
            else {
                proxy.saveMatchReplaceRules(applicationContext, updated)
                renderMatchReplace(); dialog.dismiss()
            }
        }, LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(8) })
        card.addView(actions, layout(top = 10))
        toolDialogs.add(dialog)
        dialog.setOnDismissListener { toolDialogs.remove(dialog) }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            @Suppress("DEPRECATION")
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setLayout(minOf(resources.displayMetrics.widthPixels - dp(24), dp(560)), CONTENT)
        }
    }

    private inner class HistoryHost : HistoryUiController.Host {
        override val activity get() = this@ProxyActivity
        override val liquid get() = this@ProxyActivity.liquid
        override val proxy get() = this@ProxyActivity.proxy
        override val caInstalled get() = this@ProxyActivity.caInstalled
        override val sessionAlive get() = this@ProxyActivity.sessionAlive
        override val historyVisible get() = route == Route.HISTORY
        override val searchWorker get() = this@ProxyActivity.searchWorker
        override val toolWorker get() = this@ProxyActivity.toolWorker
        override fun canPublishHistory(historyRenderEpoch: java.util.concurrent.atomic.AtomicLong, epoch: Long) =
            sessionAlive.get() && historyRenderEpoch.get() == epoch && route == Route.HISTORY

        override fun layout(top: Int) = this@ProxyActivity.layout(top)
        override fun methodPill(value: String, foreground: Int) = this@ProxyActivity.methodPill(value, foreground)
        override fun historyAiTrigger() = aiTrigger("Open AI Assistant") { aiController?.open("history") }
        override fun showObsidianConfirmDialog(badge: String, badgeColor: Int, title: String, message: String,
                                               negativeLabel: String, positiveLabel: String, onPositive: () -> Unit) =
            this@ProxyActivity.showObsidianConfirmDialog(badge, badgeColor, title, message, negativeLabel, positiveLabel,
                onPositive = onPositive)
        override fun startActivityForResult(intent: Intent, requestCode: Int) =
            this@ProxyActivity.startActivityForResult(intent, requestCode)
        override fun toast(message: String) = this@ProxyActivity.toast(message)
        override fun createChunkViewer(output: TextView, range: TextView?, container: ScrollView) =
            ChunkViewer(output, range, container)
        override fun showExchangeTools(exchange: ProxyExchange) = this@ProxyActivity.showExchangeTools(exchange)
        override fun openRepeaterDraft(rawRequest: String, scheme: String) = this@ProxyActivity.openRepeaterDraft(rawRequest, scheme)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_BROWSER_FILE_CHOOSER) {
            val callback = browserFileChooserCallback
            browserFileChooserCallback = null
            val uris = if (resultCode == RESULT_OK) {
                val clip = data?.clipData
                val single = data?.data
                when {
                    clip != null && clip.itemCount > 0 -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }.toTypedArray()
                    single != null -> arrayOf(single)
                    else -> WebChromeClient.FileChooserParams.parseResult(resultCode, data)
                }
            } else null
            callback?.onReceiveValue(uris?.takeIf { it.isNotEmpty() })
            return
        }
        if (requestCode == VPN_CONSENT_REQUEST) {
            if (resultCode == RESULT_OK) startExternalVpn()
            else {
                ProxyRuntime.stopProxy(applicationContext)
                Toast.makeText(this, "VPN consent was not granted; capture did not start.", Toast.LENGTH_SHORT).show()
                render()
            }
            return
        }
        if (requestCode == HubUiController.IMPORT_REQUEST) { hubController?.onDocumentResult(resultCode, data); return }
        if (requestCode == HubUiController.SAVE_TEXT_REQUEST) { hubController?.onSaveDocumentResult(resultCode, data); return }
        if (requestCode == HubUiController.WORDLIST_REQUEST) { hubController?.onWordlistDocumentResult(resultCode, data); return }
        if (requestCode == 6201) { receiveWordlist(resultCode, data); return }
        if (requestCode == TagOverlayController.PICK_FILE_REQUEST) { tagOverlay?.onDocumentResult(resultCode, data); return }
        historyController.onDocumentResult(requestCode, resultCode, data)
    }

    private fun buildRepeaterPage(): FrameLayout {
        val p = colors()
        val page = FrameLayout(this)
        val workspace = liquid.column()
        repeaterWorkspace = workspace
        repeaterHeader = liquid.column()
        repeaterTabStrip = liquid.row()
        repeaterTabScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        repeaterAiButton = aiTrigger("Open AI Assistant") { aiController?.open("repeater") }
        repeaterControls = liquid.row()
        repeaterControlScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(repeaterControls) }
        workspace.addView(repeaterHeader, layout())
        repeaterSchemeButton = liquid.repeaterPill("HTTPS") {
            repeaterScheme = if (repeaterScheme == "https") "http" else "https"
            repeaterSchemeButton?.text = repeaterScheme.uppercase()
            repeaterSchemeButton?.contentDescription = "Target transport: ${repeaterScheme.uppercase()}. Tap to change."
        }.apply { contentDescription = "Target transport: HTTPS. Tap to change." }
        sendButton = liquid.repeaterPill("Send", "send") { sendRepeaterRequest() }
        rotateChip = liquid.repeaterPill("Rotate", "rotate") { toggleRepeaterRotate() }
        val bodyHost = FrameLayout(this)
        val panels = liquid.column()
        repeaterPanels = panels
        bodyHost.addView(panels, FrameLayout.LayoutParams(MATCH, MATCH))
        workspace.addView(bodyHost, LinearLayout.LayoutParams(MATCH, 0, 1f))
        val requestPanel = liquid.column()
        repeaterRequestPanel = requestPanel
        repeaterEditor = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            liquid.editor(this)
            showSoftInputOnFocus = !workbench.floatKb
            setOnKeyListener { _, keyCode, event -> handleRepeaterShortcut(keyCode, event) }
            contentDescription = "Raw HTTP request editor. Paste cURL to import. HTTP syntax colors do not change request bytes."
            hint = "GET /path HTTP/1.1\r\nHost: example.test\r\n\r\n"
            filters = arrayOf(android.text.InputFilter.LengthFilter(1081344))
            setOnClickListener {
                if (text.isEmpty()) {
                    setText("GET https://example.com/ HTTP/1.1\r\nHost: example.com\r\n\r\n")
                    setSelection(text.length)
                }
            }
            addTextChangedListener(object : TextWatcher {
                private var importing = false
                private var pasted = false
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    pasted = count > 1
                }
                override fun afterTextChanged(s: Editable?) {
                    if (s == null || importing || bindingTab) return
                    if (pasted && HttpMessageEditor.isCurlCommand(s.toString())) {
                        runCatching { HttpMessageEditor.fromCurl(s.toString()) }.onSuccess { converted ->
                            if (converted != null) {
                                repeaterScheme = converted.scheme
                                importing = true
                                try { s.replace(0, s.length, converted.raw) } finally { importing = false }
                            }
                        }.onFailure { repeaterResponseStatus?.text = "cURL not imported: ${it.message}" }
                    }
                    val target = s.toString().substringBefore('\n').split(' ').getOrNull(1).orEmpty()
                    val absoluteScheme = target.substringBefore("://", "").takeIf { it in setOf("http", "https") }
                    if (absoluteScheme != null) repeaterScheme = absoluteScheme
                    repeaterSchemeButton?.apply {
                        text = repeaterScheme.uppercase()
                        isEnabled = absoluteScheme == null
                        contentDescription = "Target transport: ${repeaterScheme.uppercase()}. " + if (isEnabled) "Tap to change." else "Edit the absolute request URL to change."
                    }
                    liquid.highlightHttp(s)
                    currentTab.raw = s.toString()
                    currentTab.scheme = repeaterScheme
                }
            })
        }
        requestPanel.addView(repeaterEditor, LinearLayout.LayoutParams(MATCH, 0, 1f))
        panels.addView(requestPanel, LinearLayout.LayoutParams(MATCH, MATCH))
        val responsePanel = liquid.column()
        repeaterResponsePanel = responsePanel
        repeaterResponseStatus = text("No response yet", 12, p.secondary).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        responsePanel.addView(repeaterResponseStatus, layout())
        val responseModes = liquid.row()
        ResponseMode.entries.forEach { mode ->
            val tab = liquid.responseModeTab(mode.label) { selectResponseMode(mode) }
            repeaterResponseTabs[mode] = tab
            responseModes.addView(tab, LinearLayout.LayoutParams(CONTENT, dp(48)))
        }
        responseModes.addView(liquid.responseModeTab("Tools") { showResponseTools() }.apply {
            liquid.selectResponseModeTab(this, false)
        }, LinearLayout.LayoutParams(CONTENT, dp(48)))
        val metricsTab = liquid.responseModeTab("Metrics") { selectMetricsTab() }.apply {
            liquid.selectResponseModeTab(this, false)
        }
        repeaterMetricsTab = metricsTab
        responseModes.addView(metricsTab, LinearLayout.LayoutParams(CONTENT, dp(48)))
        responsePanel.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(responseModes, FrameLayout.LayoutParams(CONTENT, CONTENT))
        }, layout())
        repeaterResult = text("Send a request to see Pretty, Raw, Hex or a safe static Render preview.", 13, p.foreground).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setHorizontallyScrolling(false)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = round(p.editor, 16)
        }
        val horizontal = HorizontalScrollView(this).apply {
            isFillViewport = true
            addView(repeaterResult, FrameLayout.LayoutParams(MATCH, CONTENT))
        }
        val responseContent = FrameLayout(this)
        repeaterTextScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(horizontal, FrameLayout.LayoutParams(MATCH, CONTENT))
        }
        repeaterViewer = ChunkViewer(repeaterResult!!, null, repeaterTextScroll as ScrollView)
        responseContent.addView(repeaterTextScroll, FrameLayout.LayoutParams(MATCH, MATCH))
        val renderContent = liquid.column().apply {
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = round(p.editor, 16)
        }
        repeaterRenderImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            minimumHeight = dp(120)
            maxHeight = dp(480)
            background = liquid.responseCheckerboard()
            visibility = View.GONE
        }
        renderContent.addView(repeaterRenderImage, LinearLayout.LayoutParams(MATCH, CONTENT))
        repeaterRenderText = text("No response yet", 13, p.foreground).apply {
            setTextIsSelectable(true)
            // No LinkMovementMethod, autolinking, URL handlers or remote ImageGetter.
            linksClickable = false
        }
        renderContent.addView(repeaterRenderText, layout(top = 8))
        repeaterRenderHex = actionButton("Switch to Hex") { selectResponseMode(ResponseMode.HEX) }
        renderContent.addView(repeaterRenderHex, layout(top = 8))
        repeaterRenderScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(renderContent, FrameLayout.LayoutParams(MATCH, CONTENT))
            visibility = View.GONE
        }
        responseContent.addView(repeaterRenderScroll, FrameLayout.LayoutParams(MATCH, MATCH))
        val metricsContent = liquid.column().apply {
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = round(p.editor, 16)
        }
        repeaterMetricsContent = metricsContent
        repeaterMetricsScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(metricsContent, FrameLayout.LayoutParams(MATCH, CONTENT))
            visibility = View.GONE
        }
        responseContent.addView(repeaterMetricsScroll, FrameLayout.LayoutParams(MATCH, MATCH))
        responsePanel.addView(responseContent, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(6) })
        selectResponseMode(currentTab.mode ?: ResponseMode.PRETTY)
        panels.addView(responsePanel, LinearLayout.LayoutParams(MATCH, MATCH))
        page.addView(workspace, FrameLayout.LayoutParams(MATCH, MATCH))
        val switcher = liquid.repeaterSwitcher()
        repeaterSwitcher = switcher
        repeaterRequestToggle = liquid.repeaterToggle("Request", "ic_liquid_req_up") { selectRepeaterPanel(false) }
        repeaterResponseToggle = liquid.repeaterToggle("Response", "ic_liquid_resp_down") { selectRepeaterPanel(true) }
        switcher.addView(repeaterRequestToggle, LinearLayout.LayoutParams(0, CONTENT, 1f))
        switcher.addView(repeaterResponseToggle, LinearLayout.LayoutParams(0, CONTENT, 1f))
        page.addView(switcher, FrameLayout.LayoutParams(MATCH, CONTENT, Gravity.BOTTOM).apply { bottomMargin = dp(8) })
        switcher.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateRepeaterClearance(repeaterDockClearance) }
        // Top-level, touch-through overlay: pad geometry never changes workspace/pane bounds.
        val padOverlay = FrameLayout(this).apply { isClickable = false; isFocusable = false; elevation = dp(12).toFloat() }
        repeaterPadHost = padOverlay
        repeaterPad = liquid.httpPad(workbench.padGeometry, { key -> editFromHttpPad(key) }, { updateRepeaterPad() }).apply { visibility = View.GONE }
        padOverlay.addView(repeaterPad, FrameLayout.LayoutParams(0, 0))
        page.addView(padOverlay, FrameLayout.LayoutParams(MATCH, MATCH))
        padOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateRepeaterPad() }
        selectRepeaterPanel(currentTab.responseSelected)
        renderRepeaterTabs()
        rebuildRepeaterToolbar()
        updateRepeaterLayout()
        return page
    }

    private fun updateRepeaterClearance(clearance: Int) {
        repeaterDockClearance = clearance
        val switcher = repeaterSwitcher ?: return
        val params = switcher.layoutParams as? FrameLayout.LayoutParams ?: return
        val margin = clearance + dp(8)
        if (params.bottomMargin != margin) { params.bottomMargin = margin; switcher.layoutParams = params }
        val split = repeaterSplitActive()
        val bottom = if (split) dp(8) else margin + switcher.height + dp(8)
        repeaterWorkspace?.let {
            val edge = if (split) dp(8) else 0
            if (it.paddingBottom != bottom || it.paddingLeft != edge || it.paddingTop != edge)
                it.setPadding(edge, edge, edge, bottom)
        }
    }

    private fun selectRepeaterPanel(response: Boolean) {
        currentTab.responseSelected = response
        val split = repeaterSplitActive()
        repeaterRequestPanel?.visibility = if (response && !split) View.GONE else View.VISIBLE
        repeaterResponsePanel?.visibility = if (response || split) View.VISIBLE else View.GONE
        repeaterRequestToggle?.let { liquid.selectRepeaterToggle(it, !response) }
        repeaterResponseToggle?.let { liquid.selectRepeaterToggle(it, response) }
        if (response && !split && route == Route.REPEATER) {
            hideRepeaterKeyboard()
        }
    }

    private fun isRepeaterLandscape() = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    private fun repeaterSplitActive() = !workbench.exitLandscape && (workbench.rotated || isRepeaterLandscape())

    private fun syncRepeaterOrientation() {
        val landscape = isRepeaterLandscape()
        if (!landscape && workbench.lastLandscape == true) {
            workbench.rotated = false; workbench.exitLandscape = false
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else if (landscape && workbench.lastLandscape == false) workbench.exitLandscape = false
        workbench.lastLandscape = landscape
    }

    private fun updateRepeaterLayout() {
        val split = repeaterSplitActive()
        if (repeaterToolbarSplit != split) rebuildRepeaterToolbar()
        repeaterPanels?.orientation = if (split) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        listOf(repeaterRequestPanel, repeaterResponsePanel).forEach { panel ->
            panel?.layoutParams = if (split) LinearLayout.LayoutParams(0, MATCH, 1f) else LinearLayout.LayoutParams(MATCH, MATCH)
        }
        repeaterSwitcher?.visibility = if (split) View.GONE else View.VISIBLE
        rotateChip?.apply { isSelected = split; text = if (split) "Exit Rotate" else "Rotate" }
        repeaterWorkspace?.background = if (split) liquid.glass(dp(22).toFloat()) else null
        (repeaterWorkspace?.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
            val edge = if (split) dp(8) else 0
            if (params.leftMargin != edge) { params.setMargins(edge, edge, edge, edge); repeaterWorkspace?.layoutParams = params }
        }
        selectRepeaterPanel(currentTab.responseSelected)
        updateRepeaterClearance(repeaterDockClearance)
        updateRepeaterPad()
        if (route == Route.REPEATER) repeaterChrome?.invoke(split, null)
    }

    private fun toggleRepeaterRotate() {
        saveRepeaterDraft()
        val exit = repeaterSplitActive()
        workbench.rotated = !exit
        workbench.exitLandscape = exit && isRepeaterLandscape()
        requestedOrientation = if (exit) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        updateRepeaterLayout()
    }

    private fun rebuildRepeaterToolbar() {
        val split = repeaterSplitActive()
        repeaterToolbarSplit = split
        val header = repeaterHeader ?: return
        val controls = repeaterControls ?: return
        header.removeAllViews(); controls.removeAllViews()
        // Rebuild owns attachment; reused views may still belong to the old session row.
        (repeaterTabScroll?.parent as? ViewGroup)?.removeView(repeaterTabScroll)
        (repeaterTabStrip?.parent as? ViewGroup)?.removeView(repeaterTabStrip)
        (repeaterAiButton?.parent as? ViewGroup)?.removeView(repeaterAiButton)
        // Portrait: exactly two rows. Landscape: one scrollable slim row, sessions first.
        if (split) {
            controls.addView(repeaterTabStrip, LinearLayout.LayoutParams(CONTENT, CONTENT))
            controls.addView(repeaterAiButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        } else {
            val sessionRow = liquid.row().apply { gravity = Gravity.CENTER_VERTICAL }
            repeaterTabScroll?.addView(repeaterTabStrip)
            sessionRow.addView(repeaterTabScroll, LinearLayout.LayoutParams(0, CONTENT, 1f))
            sessionRow.addView(repeaterAiButton, LinearLayout.LayoutParams(dp(48), dp(48)))
            header.addView(sessionRow, layout())
        }
        fun add(view: View?) { if (view != null) controls.addView(view, LinearLayout.LayoutParams(CONTENT, CONTENT).apply { marginEnd = dp(4) }) }
        fun pill(label: String, action: () -> Unit) = liquid.repeaterPill(label, click = action)
        add(sendButton)
        if (split) {
            add(pill("Tools") { showRepeaterToolbarTools() })
            add(pill("KB Mode") { chooseRepeaterKeyboard() })
        } else {
            add(repeaterSchemeButton); add(rotateChip)
            add(pill("Copy") { showExportMenu(repeaterEditor?.text?.toString().orEmpty(), repeaterScheme) })
            add(pill("Decoder") { showDecoder(selectedRequestText()) })
            add(pill("Comparer") { showComparer() })
            add(pill("Intruder") { showIntruder(repeaterEditor?.text?.toString().orEmpty(), repeaterScheme) })
        }
        add(pill("Float KB") { setRepeaterKeyboard(!workbench.floatKb || !workbench.padVisible) }.apply {
            isSelected = workbench.floatKb; contentDescription = "In-App Floating KB. Tap to show, or switch to System KB when visible."
        })
        add(pill("Hide KB") { hideRepeaterKeyboard() })
        if (split) add(rotateChip)
        header.addView(repeaterControlScroll, layout())
    }

    private fun showRepeaterToolbarTools() {
        AlertDialog.Builder(this).setTitle("Repeater tools").setItems(arrayOf("HTTP / HTTPS", "Copy", "Decoder", "Comparer", "Intruder", "Close session")) { _, which ->
            when (which) {
                0 -> if (repeaterSchemeButton?.isEnabled == true) repeaterSchemeButton?.performClick() else toast("Edit the absolute URL to change transport.")
                1 -> showExportMenu(repeaterEditor?.text?.toString().orEmpty(), repeaterScheme)
                2 -> showDecoder(selectedRequestText())
                3 -> showComparer()
                4 -> showIntruder(repeaterEditor?.text?.toString().orEmpty(), repeaterScheme)
                5 -> closeRepeaterTab(currentTab)
            }
        }.show()
    }

    private fun chooseRepeaterKeyboard() {
        AlertDialog.Builder(this).setTitle("KB Mode").setItems(arrayOf("System KB", "In-App Floating KB")) { _, which -> setRepeaterKeyboard(which == 1) }.show()
    }

    private fun setRepeaterKeyboard(floating: Boolean) {
        workbench.floatKb = floating; workbench.padVisible = floating
        selectRepeaterPanel(false)
        repeaterEditor?.apply {
            showSoftInputOnFocus = !floating
            requestFocus()
            val ime = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            if (floating) ime.hideSoftInputFromWindow(windowToken, 0) else ime.showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        updateRepeaterPad(); rebuildRepeaterToolbar()
    }

    private fun hideRepeaterKeyboard() {
        workbench.padVisible = false
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(repeaterEditor?.windowToken, 0)
        repeaterEditor?.clearFocus()
        updateRepeaterPad()
    }

    private fun updateRepeaterPad() {
        val host = repeaterPadHost ?: return
        val pad = repeaterPad ?: return
        val visible = route == Route.REPEATER && workbench.floatKb && workbench.padVisible
        pad.visibility = if (visible) View.VISIBLE else View.GONE
        val geometry = workbench.padGeometry
        val bounds = RepeaterPadMath.fit(host.width, host.height, dp(geometry.widthDp), dp(geometry.heightDp), geometry.x, geometry.y)
        val params = pad.layoutParams as FrameLayout.LayoutParams
        if (params.width != bounds.width || params.height != bounds.height || params.leftMargin != bounds.x || params.topMargin != bounds.y) {
            params.width = bounds.width; params.height = bounds.height
            params.leftMargin = bounds.x; params.topMargin = bounds.y; pad.layoutParams = params
        }
    }

    private fun keepRepeaterCursorVisible() {
        val editor = repeaterEditor ?: return
        if (route == Route.REPEATER && editor.hasFocus()) editor.post {
            if (!isDestroyed && editor.hasFocus()) editor.bringPointIntoView(editor.selectionEnd.coerceAtLeast(0))
        }
    }

    private fun editFromHttpPad(key: String) {
        val editor = repeaterEditor ?: return
        if (key == "Hide") { hideRepeaterKeyboard(); return }
        editor.requestFocus()
        if (key == "Clear") {
            AlertDialog.Builder(this).setTitle("Clear this request?").setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ -> editor.text.clear() }.show()
            return
        }
        if (key == "Paste") { runCatching { editor.onTextContextMenuItem(android.R.id.paste) }.onFailure { toast("Clipboard unavailable.") }; return }
        val connection = editor.onCreateInputConnection(EditorInfo()) ?: return
        connection.beginBatchEdit()
        try {
            connection.finishComposingText()
            if (key == "Backspace") {
                if (editor.selectionStart != editor.selectionEnd) connection.commitText("", 1)
                else connection.deleteSurroundingTextInCodePoints(1, 0)
            } else connection.commitText(when (key) { "Space" -> " "; "Tab" -> "\t"; "Enter" -> "\n"; else -> key }, 1)
        } finally { connection.endBatchEdit() }
        keepRepeaterCursorVisible()
    }

    private fun handleRepeaterShortcut(code: Int, event: android.view.KeyEvent): Boolean {
        if (route != Route.REPEATER) return false
        val send = code == android.view.KeyEvent.KEYCODE_F5 || code == android.view.KeyEvent.KEYCODE_ENTER && event.isCtrlPressed
        val cycle = code == android.view.KeyEvent.KEYCODE_TAB && event.isCtrlPressed
        val escape = code == android.view.KeyEvent.KEYCODE_ESCAPE
        if (!send && !cycle && !escape) return false
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when {
                escape -> hideRepeaterKeyboard()
                cycle -> {
                    saveRepeaterDraft()
                    val index = workbench.tabs.indexOf(currentTab)
                    val step = if (event.isShiftPressed) -1 else 1
                    workbench.selected = workbench.tabs[(index + step + workbench.tabs.size) % workbench.tabs.size].id
                    bindRepeaterTab(); repeaterEditor?.requestFocus()
                }
                send -> if (currentTab.call == null) sendRepeaterRequest()
            }
        }
        return true
    }

    private fun saveRepeaterDraft() {
        currentTab.raw = repeaterEditor?.text?.toString() ?: currentTab.raw
        currentTab.selection = repeaterEditor?.selectionStart?.coerceAtLeast(0) ?: 0
    }

    private fun renderRepeaterTabs() {
        val strip = repeaterTabStrip ?: return
        strip.removeAllViews()
        workbench.tabs.forEach { tab ->
            strip.addView(liquid.workbenchTab("${tab.id}", tab === currentTab, workbench.tabs.size > 1,
                { saveRepeaterDraft(); workbench.selected = tab.id; bindRepeaterTab() }, { closeRepeaterTab(tab, confirmDiscard = false) }),
                LinearLayout.LayoutParams(CONTENT, CONTENT).apply {
                    marginEnd = dp(5); topMargin = dp(2); bottomMargin = dp(2)
                })
        }
        strip.addView(liquid.repeaterSessionAdd { addRepeaterTab() }.apply {
            minWidth = dp(48) // Compact visual pill inside the unchanged accessible target.
            contentDescription = "Add Repeater tab (maximum 8)"
        }, LinearLayout.LayoutParams(CONTENT, CONTENT).apply { topMargin = dp(2); bottomMargin = dp(2) })
    }

    private fun addRepeaterTab(): RepeaterTab? {
        if (workbench.tabs.size >= 8) { toast("Close a tab first (8-tab limit)."); return null }
        saveRepeaterDraft()
        val tab = RepeaterTab(++workbench.serial)
        workbench.tabs.add(tab); workbench.selected = tab.id; bindRepeaterTab()
        return tab
    }

    private fun closeRepeaterTab(tab: RepeaterTab, confirmDiscard: Boolean = true) {
        if (workbench.tabs.size <= 1) return
        fun close() {
            val index = workbench.tabs.indexOf(tab)
            if (index < 0) return
            saveRepeaterDraft(); tab.call?.cancel(); tab.call = null; tab.views?.capture?.release(); tab.views = null
            tab.metrics = null; tab.showMetrics = false
            workbench.tabs.remove(tab)
            if (workbench.selected == tab.id) workbench.selected = workbench.tabs[index.coerceAtMost(workbench.tabs.lastIndex)].id
            bindRepeaterTab()
        }
        if (confirmDiscard && (tab.call != null || tab.raw.isNotBlank() || tab.views != null)) AlertDialog.Builder(this).setTitle("Close tab ${tab.id}?")
            .setMessage("Discard this tab's draft and response and cancel its send?").setNegativeButton("Cancel", null)
            .setPositiveButton("Close") { _, _ -> close() }.show()
        else close()
    }

    private fun bindRepeaterTab(refreshEditor: Boolean = true) {
        val tab = currentTab
        repeaterViewer?.cancel()
        bindingTab = true
        try {
            if (refreshEditor) {
                repeaterEditor?.setText(tab.raw)
                repeaterEditor?.setSelection(tab.selection.coerceIn(0, tab.raw.length))
                repeaterEditor?.text?.let { liquid.highlightHttp(it) }
            }
        } finally { bindingTab = false }
        val absolute = tab.raw.substringBefore('\n').split(' ').getOrNull(1)?.substringBefore("://", "") in setOf("http", "https")
        repeaterSchemeButton?.apply { text = tab.scheme.uppercase(); isEnabled = !absolute }
        repeaterDisplayedViews = null
        repeaterRenderImage?.setImageDrawable(null)
        repeaterResult?.text = tab.message
        if (tab.views == null) repeaterRenderText?.text = tab.message
        if (tab.showMetrics) selectMetricsTab()
        else selectResponseMode(tab.mode ?: tab.views?.defaultMode ?: ResponseMode.PRETTY)
        repeaterResponseStatus?.apply { text = tab.status; setTextColor(if (tab.color == 0) colors().secondary else tab.color) }
        updateRepeaterSendPill()
        renderRepeaterTabs()
        updateRepeaterLayout()
    }

    private fun select(next: Route) {
        val changed = route != next
        if (changed) invalidateBrowserSource()
        val aboutWidthChanged = changed && (route == Route.ABOUT || next == Route.ABOUT || route == Route.HUB || next == Route.HUB ||
            route == Route.HISTORY || next == Route.HISTORY)
        historyController.onRouteChange(changed)
        if (route == Route.REPEATER && next != Route.REPEATER) { hideRepeaterKeyboard(); repeaterChrome?.invoke(false, null) }
        if (route == Route.REPEATER && next != Route.REPEATER && workbench.rotated) {
            workbench.rotated = false
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        route = next
        if (aboutWidthChanged) updateAboutRouteWidth?.invoke()
        val frame = contentFrame ?: return
        for (i in 0 until frame.childCount) {
            val item = frame.getChildAt(i)
            item.visibility = if (item.tag == next) View.VISIBLE else View.GONE
            // Do not alpha-composite live Chromium surfaces during tab transitions.
            if (changed && item.tag == next && next != Route.BROWSER && next != Route.ABOUT) LiquidMotion.enter(item, LiquidMotion.TAB)
        }
        val nav = listOf(Route.BROWSER to browserButton, Route.PROXY to proxyTab, Route.HISTORY to historyButton,
            Route.REPEATER to repeaterButton, Route.HUB to hubButton, Route.ABOUT to aboutButton)
        nav.forEach { (key, view) ->
            view?.apply {
                val selected = key == next
                isSelected = selected
                setTextColor(if (selected) colors().accent else colors().secondary)
                compoundDrawables[1]?.setTint(if (selected) colors().accent else colors().secondary)
                liquid.selectDockItem(this, selected, animate = changed)
            }
        }
        if (next == Route.REPEATER) updateRepeaterLayout()
        render()
    }

    private fun toggleProxy() {
        if (proxy.running || proxy.vpnRunning || proxy.vpnStarting) {
            ProxyRuntime.stopProxy(applicationContext)
            clearWebProxy()
            Toast.makeText(this, "Proxy stopped. Pending requests released.", Toast.LENGTH_SHORT).show()
        } else if (appScope.captureMode == CaptureMode.EXTERNAL_VPN) {
            startExternalCapture()
            return
        } else {
            try {
                requestNotificationPermissionIfNeeded()
                refreshCaState() // Trust-store availability may change while this Activity is stopped.
                val inspectionCa = runCatching { if (caInstalled) caVault.load() else null }.getOrNull()
                ProxyRuntime.startProxy(applicationContext, inspectionCa)
                if (inspectionCa == null) Toast.makeText(this, "Generate and install the CA to enable HTTPS inspection.", Toast.LENGTH_SHORT).show()
                installWebProxy(proxy.port)
            } catch (failure: Throwable) {
                ProxyRuntime.recordError(failure)
                ProxyRuntime.stopProxy(applicationContext)
                pendingUrl = null
                proxyReady = false
                val message = failure.message?.takeIf { it.isNotBlank() } ?: failure.toString()
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                render()
            }
        }
        render()
    }

    /** Browser Go starts only the loopback proxy; External Apps mode belongs to Proxy-tab actions. */
    private fun startBrowserProxy(url: String) {
        if (browserDataReset != null || browserCookiePending.get() > 0) return
        pendingUrl = url
        try {
            requestNotificationPermissionIfNeeded()
            refreshCaState()
            val inspectionCa = runCatching { if (caInstalled) caVault.load() else null }.getOrNull()
            ProxyRuntime.startProxy(applicationContext, inspectionCa)
            if (inspectionCa == null) Toast.makeText(this,
                "Generate and install the CA to enable HTTPS inspection.", Toast.LENGTH_SHORT).show()
            installWebProxy(proxy.port)
        } catch (failure: Throwable) {
            ProxyRuntime.recordError(failure)
            clearWebProxy()
            val message = failure.message?.takeIf { it.isNotBlank() } ?: failure.toString()
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            render()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), POST_NOTIFICATIONS_REQUEST)
        }
    }

    private fun installWebProxy(port: Int) {
        proxyReady = false
        val generation = ++routingGeneration
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            clearWebProxy()
            Toast.makeText(this, "This Android System WebView cannot be routed through the local proxy.", Toast.LENGTH_LONG).show()
            render()
            return
        }
        val config = ProxyConfig.Builder().addProxyRule("127.0.0.1:$port").build()
        ProxyController.getInstance().setProxyOverride(config, Executor { it.run() }) {
            main.post {
                if (isDestroyed || generation != routingGeneration || !proxy.running || proxy.port != port) return@post
                proxyReady = true
                Toast.makeText(this, "In-app browser routed through the local proxy.", Toast.LENGTH_SHORT).show()
                pendingUrl?.let { url -> pendingUrl = null; loadBrowserUrl(url) }
                render()
            }
        }
    }

    private fun clearWebProxy() {
        routingGeneration++
        proxyReady = false
        pendingUrl = null
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            runCatching {
                ProxyController.getInstance().clearProxyOverride(Executor { it.run() }) { }
            }
        }
    }

    private fun updateSearchEngineChip() {
        browserEngine?.apply {
            val icon = getDrawable(resources.getIdentifier(selectedSearchEngine.icon, "drawable", packageName))!!.mutate()
            icon.setBounds(0, 0, dp(15), dp(15))
            compoundDrawableTintList = null
            setCompoundDrawablesRelative(icon, null, null, null)
            contentDescription = "Search engine: ${selectedSearchEngine.label}"
            requestLayout()
        }
    }

    private fun showSearchEngineSelector() {
        if (isFinishing || isDestroyed) return
        val card = liquid.column().apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF0F141D.toInt()); setStroke(dp(1), 0xFF232B38.toInt())
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(18), dp(18), dp(18), dp(18))
            addView(text("Search engine", 17, 0xFFF2F4F7.toInt()).apply { typeface = Typeface.DEFAULT_BOLD }, layout())
        }
        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        SearchEngine.values().forEach { engine ->
            val active = engine == selectedSearchEngine
            val row = liquid.row().apply {
                minimumHeight = dp(48)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                isFocusable = true
                isSelected = active
                contentDescription = "${engine.label}${if (active) ", selected" else ""}"
                background = liquid.shape(if (active) 0xFF181E29.toInt() else Color.TRANSPARENT, 8)
                addView(ImageView(this@ProxyActivity).apply {
                    setImageResource(resources.getIdentifier(engine.icon, "drawable", packageName))
                    imageTintList = null
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(18), dp(18)))
                addView(text(engine.label, 14, 0xFFF2F4F7.toInt()), LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(12) })
                if (active) addView(text("✓", 18, 0xFFD6B56D.toInt()).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(CONTENT, CONTENT))
                setOnClickListener {
                    selectedSearchEngine = engine
                    updateSearchEngineChip()
                    dialog.dismiss()
                }
            }
            card.addView(row, layout(top = 4))
        }
        toolDialogs.add(dialog)
        dialog.setOnDismissListener { toolDialogs.remove(dialog) }
        dialog.show()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    }

    private fun pruneNonGoogleCookiesOnLaunch() {
        val epoch = browserCookieEpoch.get()
        enqueueBrowserCookieWork { done ->
            try {
                val cookies = CookieManager.getInstance()
                val preservedNames = setOf("NID", "AEC", "SOCS", "CONSENT", "__Secure-ENID",
                    "__Secure-1PSID", "__Secure-3PSID", "1P_JAR", "DV", "OTZ", "SID", "HSID",
                    "SSID", "APISID", "SAPISID", "OGPC", "OGP")
                val origins = listOf("https://www.google.com", "https://accounts.google.com",
                    "https://consent.google.com", "https://www.gstatic.com")
                // CookieManager exposes name/value pairs, not original domain/path/expiry metadata.
                // Keep the first value per restored scope/name; never inspect unrelated origins.
                val snapshot = linkedMapOf<Pair<String, String>, String>()
                origins.forEach { origin ->
                    val scope = if (origin == "https://www.gstatic.com") origin else "https://www.google.com"
                    cookies.getCookie(origin).orEmpty().split(';').forEach { pair ->
                        val separator = pair.indexOf('=')
                        if (separator > 0) {
                            val name = pair.substring(0, separator).trim()
                            val value = pair.substring(separator + 1).trim()
                            if (name in preservedNames && value.none { it == '\r' || it == '\n' || it == '\u0000' })
                                snapshot.putIfAbsent(scope to name, value)
                        }
                    }
                }
                if (browserCookieEpoch.get() != epoch) {
                    done()
                    return@enqueueBrowserCookieWork
                }
                cookies.removeAllCookies {
                    try {
                        synchronized(browserCookieLock) {
                            if (browserCookieEpoch.get() == epoch) snapshot.forEach { (key, value) ->
                                val (origin, name) = key
                                val domain = if (origin == "https://www.gstatic.com") "" else "; Domain=.google.com"
                                cookies.setCookie(origin, "$name=$value$domain; SameSite=None; Secure; Path=/")
                            }
                        }
                        cookies.flush()
                    } catch (_: Exception) {
                        // Provider failure must still release the navigation gate.
                    } finally {
                        done()
                    }
                }
            } catch (_: Exception) {
                // A failed snapshot must not trigger a destructive partial cleanup.
                done()
            }
        }
    }

    private fun resolveBrowserInput(input: String): String? {
        if (input.isBlank()) return null
        val hasWhitespace = input.any { it.isWhitespace() }
        if (!hasWhitespace && (input.startsWith("http://", ignoreCase = true) || input.startsWith("https://", ignoreCase = true))) {
            val uri = runCatching { android.net.Uri.parse(input) }.getOrNull()
            return if (uri != null && uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null) input else null
        }
        if (!hasWhitespace) {
            val authority = input.substringBefore('/').substringBefore('?').substringBefore('#')
            if (authority.contains('@')) return null
            if (authority.startsWith("[")) {
                val uri = runCatching { java.net.URI("https://$input") }.getOrNull()
                if (uri != null && uri.host != null && uri.rawUserInfo == null &&
                    (uri.port == -1 || uri.port in 1..65535)) {
                    val loopback = uri.host.removeSurrounding("[", "]") == "::1"
                    return "${if (loopback) "http" else "https"}://$input"
                }
            }
            val host = authority.substringBefore(':').lowercase(java.util.Locale.ROOT)
            val portPart = authority.substringAfter(':', "")
            val validPort = portPart.isEmpty() || portPart.toIntOrNull()?.let { it in 1..65535 } == true
            val isLoopback = host == "localhost" || host == "127.0.0.1" || host.startsWith("127.")
            val isIpv4 = Regex("""^(\d{1,3}\.){3}\d{1,3}$""").matches(host) &&
                host.split('.').all { it.toIntOrNull()?.let { n -> n in 0..255 } == true }
            val isDomain = host.contains('.') && !host.startsWith('.') && !host.endsWith('.') &&
                !host.contains("..") && host.split('.').all { it.isNotEmpty() }
            if (validPort && (isLoopback || isIpv4 || isDomain)) {
                val scheme = if (isLoopback) "http" else "https"
                val candidate = "$scheme://$input"
                val uri = runCatching { android.net.Uri.parse(candidate) }.getOrNull()
                if (uri != null && uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
                    return candidate
                }
            }
        }
        return selectedSearchEngine.searchUrl + URLEncoder.encode(input, "UTF-8")
    }

    private fun navigate() {
        if (browserDataReset != null) return
        if (browserFireReset) return
        if (browserCookiePending.get() > 0) { toast("Preparing browser cookies… Try again in a moment."); return }
        val raw = address?.text?.toString()?.trim().orEmpty()
        val normalized = resolveBrowserInput(raw)
        if (normalized == null) {
            Toast.makeText(this, "Enter a valid HTTP or HTTPS address.", Toast.LENGTH_LONG).show()
            return
        }
        if (!proxy.running) {
            val epoch = browserNavigationEpoch
            showObsidianConfirmDialog(
                badge = "LOCAL PROXY", badgeColor = 0xFFD6B56D.toInt(), title = "Start your local proxy?",
                message = "Your in-app browser will use a loopback-only proxy. HTTPS inspection is enabled only when the app CA is installed; otherwise HTTPS remains an encrypted tunnel.",
                negativeLabel = "Not now", positiveLabel = "Start & continue") {
                    if (epoch == browserNavigationEpoch) startBrowserProxy(normalized)
                }
            return
        }
        if (!proxyReady) {
            pendingUrl = normalized
            installWebProxy(proxy.port)
            return
        }
        loadBrowserUrl(normalized)
    }


    private fun loadBrowserUrl(url: String) {
        if (browserDataReset != null || browserCookiePending.get() > 0) return
        if (browserFireReset) return
        browserWelcomeAfterBlank = false; browserWelcomeHistoryPending = false
        invalidateBrowserSource()
        web?.stopLoading()
        browserStatus?.visibility = View.GONE
        browserProgress?.progress = 0
        browserProgress?.alpha = 0f
        welcomeActive = false
        updateBrowserPageActions()
        val keyboard = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        address?.let { keyboard.hideSoftInputFromWindow(it.windowToken, 0); it.clearFocus() }
        select(Route.BROWSER)
        web?.requestFocus()
        setBrowserBackground(web, url)
        web?.clearCache(true)
        web?.loadUrl(url)
    }

    private fun isBrowserEmptyPage(): Boolean = browserEmptyPage

    private fun updateBrowserPageActions() {
        val enabled = !isBrowserEmptyPage() && browserDataReset == null && sessionAlive.get()
        browserRefresh?.apply { isEnabled = enabled; alpha = if (enabled) 1f else 0.4f }
        browserSource?.apply { isEnabled = enabled && !browserSourcePending; alpha = if (isEnabled) 1f else 0.4f }
    }

    private fun invalidateBrowserSource() {
        browserSourceEpoch++
        browserSourcePending = false
        main.removeCallbacks(browserSourceTimeout)
        browserSourceDialog?.dismiss()
        browserSourceDialog = null
        updateBrowserPageActions()
    }

    private fun refreshBrowserPage() {
        val view = web ?: return
        if (browserCookiePending.get() > 0) return
        if (isBrowserEmptyPage() || browserDataReset != null || isFinishing || isDestroyed) return
        invalidateBrowserSource()
        view.stopLoading()
        browserStatus?.visibility = View.GONE
        view.clearCache(true)
        view.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        view.reload()
    }

    private fun inspectBrowserSource() {
        val view = web ?: return
        if (route != Route.BROWSER || isBrowserEmptyPage() || browserDataReset != null || browserSourcePending || isFinishing || isDestroyed) return
        invalidateBrowserSource()
        val epoch = browserSourceEpoch
        val page = view.url
        browserSourcePending = true; updateBrowserPageActions()
        main.postDelayed(browserSourceTimeout, 5_000L)
        // One-shot top-level DOM snapshot only. No persistent page object or native bridge.
        val script = """
            (function(){try{
              const limit=524288, root=document.documentElement;
              if(!root || !/^(text\/html|application\/xhtml\+xml)$/i.test(document.contentType || '') ||
                 !/^(https?:|about:blank$)/i.test(document.URL)) return {ok:false};
              const url=String(document.URL), title=String(document.title || '').slice(0,1024);
              if(url.length>8192) return {ok:false};
              const full=root.outerHTML;
              if(typeof full!=='string' || !full.length) return {ok:false};
              const result={ok:true,url:url,title:title,html:'',truncated:false};
              let low=0,high=Math.min(full.length,limit);
              while(low<high){const mid=Math.ceil((low+high)/2);result.html=full.slice(0,mid);
                result.truncated=mid<full.length;
                if(JSON.stringify(result).length<=limit)low=mid;else high=mid-1;}
              if(low>0 && low<full.length && /[\uD800-\uDBFF]/.test(full[low-1]) && /[\uDC00-\uDFFF]/.test(full[low]))low--;
              result.html=full.slice(0,low);result.truncated=low<full.length;
              return JSON.stringify(result).length<=limit?result:{ok:false};
            }catch(e){return {ok:false};}})()
        """.trimIndent()
        try { view.evaluateJavascript(script) { raw ->
            if (!sessionAlive.get() || isFinishing || isDestroyed || route != Route.BROWSER ||
                web !== view || view.url != page || epoch != browserSourceEpoch || browserDataReset != null) return@evaluateJavascript
            browserSourcePending = false; main.removeCallbacks(browserSourceTimeout); updateBrowserPageActions()
            runCatching {
                require(raw.length <= BrowserSource.MAX_JSON)
                val value = JsonParser.parseString(raw).asJsonObject
                require(value.get("ok")?.asBoolean == true)
                val html = value.get("html").asString
                require(html.isNotEmpty() && html.length <= BrowserSource.MAX_JSON)
                showBrowserSource(value.get("url").asString, value.get("title").asString, html,
                    value.get("truncated").asBoolean, epoch)
            }.onFailure { toast("Live DOM source is unavailable for this document.") }
        } } catch (_: Exception) { invalidateBrowserSource(); toast("Live DOM source is unavailable.") }
    }

    private fun showBrowserSource(url: String, title: String, raw: String, truncated: Boolean, epoch: Long) {
        val card = liquid.column().apply {
            background = liquid.shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        var generation = 0; var pretty = false; var wrap = true
        var display = raw; var inks = emptyList<BrowserSource.Ink>(); var matches = IntArray(0); var active = 0
        var query = ""; var longestLine = 0
        fun valid() = sessionAlive.get() && !isFinishing && !isDestroyed && dialog.isShowing &&
            route == Route.BROWSER && browserSourceEpoch == epoch
        val header = liquid.row()
        header.addView(text("Live DOM Source", 16, 0xFFF2F4F7.toInt()).apply { typeface = Typeface.DEFAULT_BOLD },
            LinearLayout.LayoutParams(0, CONTENT, 1f))
        header.addView(liquid.browserSourceChip { dialog.dismiss() }.apply {
            text = "Close"; contentDescription = "Close live DOM source"
        }, LinearLayout.LayoutParams(CONTENT, dp(48)))
        card.addView(header)
        card.addView(text(title.take(1024), 12, 0xFFC5D0DC.toInt()).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        card.addView(text(url, 11, 0xFF8E9BAE.toInt()).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setTextIsSelectable(true) })
        card.addView(text("${raw.toByteArray(Charsets.UTF_8).size} bytes · ${raw.length} UTF-16 units" +
            if (truncated) " · TRUNCATED" else " · snapshot", 11, 0xFFD6B56D.toInt()), layout(top = 4))
        val search = liquid.workbenchField("Search source...", limit = 4096).apply {
            setSingleLine(true); minHeight = dp(48); textSize = 12f
            contentDescription = "Search source, case insensitive"
        }
        card.addView(search, layout(top = 6))
        val counter = text("0 / 0", 12, 0xFF8E9BAE.toInt()).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val output = text(raw, 12, 0xFFC5D0DC.toInt()).apply {
            typeface = Typeface.MONOSPACE; setTextIsSelectable(true); linksClickable = false; autoLinkMask = 0
            maxWidth = dp(8192)
            setHorizontallyScrolling(false); setPadding(dp(8), dp(8), dp(8), dp(8))
            background = liquid.shape(0xFF080A0E.toInt(), 8)
        }
        // Both scrollers stay attached for the dialog's lifetime; Wrap only changes bounded width.
        val horizontal = HorizontalScrollView(this).apply {
            isFillViewport = true; addView(output, FrameLayout.LayoutParams(MATCH, CONTENT))
        }
        val vertical = ScrollView(this).apply {
            isFillViewport = true; addView(horizontal, FrameLayout.LayoutParams(MATCH, CONTENT))
        }
        fun updateWidth() {
            val viewport = horizontal.width.coerceAtLeast(dp(48))
            val width = if (wrap) viewport else maxOf(viewport,
                minOf(dp(8192), (output.paint.measureText("M") * longestLine.coerceAtMost(16384)).toInt() + dp(16)))
            if (output.layoutParams.width != width) output.layoutParams = FrameLayout.LayoutParams(width, CONTENT)
            horizontal.isHorizontalScrollBarEnabled = !wrap
            if (wrap) horizontal.scrollTo(0, 0)
        }
        horizontal.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateWidth() }
        fun paintMatches(scroll: Boolean) {
            val styled = android.text.SpannableString(display)
            inks.forEach { styled.setSpan(ForegroundColorSpan(it.color), it.start, it.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            if (matches.isNotEmpty()) {
                active = active.coerceIn(0, matches.lastIndex)
                // Leave one span of the 500-span search budget for active foreground ink.
                val start = (active - 249).coerceIn(0, maxOf(0, matches.size - (BrowserSource.MAX_HIGHLIGHTS - 1)))
                for (index in start until minOf(matches.size, start + BrowserSource.MAX_HIGHLIGHTS - 1)) {
                    if (index == active) continue
                    val at = matches[index]
                    styled.setSpan(android.text.style.BackgroundColorSpan(0xFF29313E.toInt()),
                        at, at + query.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                styled.setSpan(android.text.style.BackgroundColorSpan(0xFF2E2614.toInt()), matches[active], matches[active] + query.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                styled.setSpan(ForegroundColorSpan(0xFFD6B56D.toInt()), matches[active], matches[active] + query.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            output.text = styled
            counter.text = if (matches.isEmpty()) "0 / 0" else "${active + 1} / ${matches.size}"
            updateWidth()
            val token = generation
            val offset = matches.getOrNull(active)
            if (scroll && offset != null) output.post {
                if (valid() && generation == token) output.layout?.let { layout ->
                    val line = layout.getLineForOffset(offset)
                    vertical.smoothScrollTo(0, (layout.getLineTop(line) + output.paddingTop - dp(24)).coerceAtLeast(0))
                    if (!wrap) horizontal.smoothScrollTo((layout.getPrimaryHorizontal(offset).toInt() - dp(24)).coerceAtLeast(0), 0)
                }
            }
        }
        val previous = liquid.browserSourceChip {}.apply { text = "Prev"; contentDescription = "Previous source match" }
        val next = liquid.browserSourceChip {}.apply { text = "Next"; contentDescription = "Next source match" }
        previous.isEnabled = false; next.isEnabled = false
        fun move(step: Int) {
            if (matches.isEmpty()) return
            active = (active + step + matches.size) % matches.size; paintMatches(true)
        }
        previous.setOnClickListener { move(-1) }; next.setOnClickListener { move(1) }
        val navigation = liquid.row().apply {
            addView(counter, LinearLayout.LayoutParams(0, CONTENT, 1f)); addView(previous); addView(next)
        }
        card.addView(navigation)
        card.addView(vertical, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(6) })
        fun cancelJob() {
            toolJobs.remove(dialog)?.let { job -> job.cancel(true); (job as? Runnable)?.let { toolWorker.remove(it) } }
        }
        data class Projection(val text: String, val inks: List<BrowserSource.Ink>, val matches: IntArray, val longestLine: Int)
        val refresh = Runnable {
            if (valid()) {
                val token = ++generation; val prettyNow = pretty; val needle = search.text.toString()
                cancelJob(); previous.isEnabled = false; next.isEnabled = false; counter.text = "Searching…"
                try { toolJobs[dialog] = toolWorker.submit {
                    val result = runCatching {
                        val text = if (prettyNow) BrowserSource.pretty(raw) else raw
                        Projection(text, BrowserSource.syntax(text), BrowserSource.matches(text, needle),
                            text.lineSequence().maxOfOrNull { it.length } ?: 0)
                    }
                    main.post {
                        if (!valid() || generation != token) return@post
                        toolJobs.remove(dialog)
                        result.onSuccess { (text, syntax, offsets, longest) ->
                            display = text; inks = syntax; matches = offsets; query = needle; active = 0
                            longestLine = longest
                            previous.isEnabled = offsets.isNotEmpty(); next.isEnabled = offsets.isNotEmpty()
                            paintMatches(true)
                        }.onFailure { counter.text = "Source processing unavailable" }
                    }
                } } catch (_: java.util.concurrent.RejectedExecutionException) { counter.text = "Viewer busy · edit search to retry" }
            }
        }
        fun schedule() {
            generation++; cancelJob(); previous.isEnabled = false; next.isEnabled = false
            main.removeCallbacks(refresh); main.postDelayed(refresh, 100L)
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { schedule() }
        })
        val prettyButton = liquid.browserSourceChip {}.apply { text = "Pretty" }
        prettyButton.setOnClickListener { pretty = !pretty; prettyButton.text = if (pretty) "Raw" else "Pretty"; schedule() }
        val wrapButton = liquid.browserSourceChip {}.apply { text = "Wrap: On" }
        wrapButton.setOnClickListener { wrap = !wrap; wrapButton.text = if (wrap) "Wrap: On" else "Wrap: Off"; updateWidth() }
        val actions = liquid.row().apply {
            addView(prettyButton); addView(wrapButton)
            addView(liquid.browserSourceChip {
                if (display.toByteArray(Charsets.UTF_8).size > BrowserSource.MAX_COPY_BYTES) toast("Source exceeds the 256 KiB clipboard limit.")
                else copyToolText("Live DOM source", display)
            }.apply { text = "Copy" })
            addView(liquid.browserSourceChip {
                runCatching {
                    val (request, scheme) = BrowserSource.repeaterDraft(url)
                    HttpMessageEditor.request(request, repeaterScheme = scheme)
                    saveRepeaterDraft()
                    if (workbench.tabs.size >= 8 && workbench.tabs.none { it.raw.isBlank() && it.call == null && it.views == null }) {
                        toast("No empty Repeater tab is available (8-tab limit). Nothing sent.")
                    } else { openRepeaterDraft(request, scheme); toast("GET draft opened in Repeater · not sent") }
                }.onFailure { toast(it.message ?: "This page URL cannot be drafted.") }
            }.apply { text = "Send to Repeater"; contentDescription = "Draft page URL as an unsent GET in Repeater" })
        }
        card.addView(HorizontalScrollView(this).apply { addView(actions) }, layout(top = 6))
        card.addView(text("Live DOM snapshot, not original response bytes. Syntax colors: first 128 Ki units. Long unwrapped lines are width-bounded.", 10, 0xFF8E9BAE.toInt()))
        toolDialogs.add(dialog); browserSourceDialog = dialog
        dialog.setOnDismissListener {
            generation++; main.removeCallbacks(refresh); cancelJob(); toolDialogs.remove(dialog)
            if (browserSourceDialog === dialog) browserSourceDialog = null
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            @Suppress("DEPRECATION")
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setLayout((resources.displayMetrics.widthPixels * .94f).toInt(), (resources.displayMetrics.heightPixels * .86f).toInt())
        }
        schedule()
    }

    private fun cancelBrowserFileChooser() {
        val callback = browserFileChooserCallback
        browserFileChooserCallback = null
        callback?.onReceiveValue(null)
    }

    private fun downloadHttpUrl(value: String): URL {
        val uri = java.net.URI(value)
        require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
            (uri.port == -1 || uri.port in 1..65535)) { "Only credential-free HTTP(S) downloads are supported." }
        return uri.toURL()
    }

    private fun confirmBrowserDownload(url: String, userAgent: String?, disposition: String?, mime: String?, length: Long) {
        if (!sessionAlive.get() || browserDataReset != null || isFinishing || isDestroyed) return
        val scheme = url.substringBefore(':').lowercase(java.util.Locale.ROOT)
        if (scheme !in setOf("http", "https", "data", "blob")) {
            showBrowserDataStatus("Download scheme is unsupported.", colors().error); return
        }
        val remote = scheme in setOf("http", "https")
        val source = if (remote) runCatching { downloadHttpUrl(url).host }.getOrElse {
            showBrowserDataStatus("Invalid download address.", colors().error); return
        } else "$scheme: · ${Uri.parse(web?.url.orEmpty()).host ?: "current page"}"
        val mediaType = (mime?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { Regex("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+").matches(it) }
            ?: if (scheme == "data") url.substring(5, minOf(url.length, 256)).substringBefore(',').substringBefore(';')
                .takeIf { Regex("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+").matches(it) } else null)
            ?: "application/octet-stream"
        val guessed = android.webkit.URLUtil.guessFileName(if (remote) url else "download", disposition, mediaType)
        var filename = guessed.map { if (it.isISOControl() || it in "/\\:*?\"<>|" || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069') '_' else it }
            .joinToString("").trim(' ', '.').take(160).ifBlank { "download" }
        val extension = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mediaType)
            ?: when (mediaType) { "application/json" -> "json"; "text/plain" -> "txt"; "application/pdf" -> "pdf"; else -> "bin" }
        if (!filename.contains('.')) filename += ".$extension"
        val referer = web?.url?.let { runCatching { downloadHttpUrl(it).toString() }.getOrNull() }
        val page = web?.url
        val epoch = browserDownloadEpoch
        browserDownloadDialogs.toList().forEach { it.dismiss() }
        val card = liquid.column().apply {
            background = liquid.shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        card.addView(text("BROWSER DOWNLOAD", 10, colors().gold).apply { typeface = Typeface.DEFAULT_BOLD })
        card.addView(text(filename, 17, colors().foreground).apply { setTextIsSelectable(true); maxLines = 3 }, layout(top = 8))
        card.addView(text("$source\n$mediaType · ${if (length >= 0) "$length bytes" else "size unknown"}\nSave to Download/T4X-SUITE", 13, colors().secondary), layout(top = 8))
        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        card.addView(matchReplaceButton("Download", primary = true) {
            dialog.dismiss()
            if (epoch != browserDownloadEpoch || !sessionAlive.get() || browserDataReset != null) return@matchReplaceButton
            if (browserDownloads.size >= 2) { showBrowserDataStatus("Two downloads are already running.", colors().error); return@matchReplaceButton }
            val job = BrowserDownload(epoch, filename, mediaType)
            browserDownloads.add(job)
            showBrowserDataStatus("Downloading $filename…", colors().gold)
            if (scheme == "blob") runCatching { startBrowserBlob(job, url, page) }
                .onFailure { job.blobResult.completeExceptionally(it) }
            job.worker = Thread({
                try {
                    job.checkpoint()
                    when (scheme) {
                        "http", "https" -> job.http(url, userAgent.orEmpty(), referer)
                        "data" -> job.data(url, 32L * 1024 * 1024)
                        "blob" -> {
                            val encoded = job.blobResult.get(10, java.util.concurrent.TimeUnit.SECONDS)
                            job.checkpoint()
                            job.data(JsonParser.parseString(encoded).asString, 16L * 1024 * 1024)
                        }
                    }
                    job.report("Saved $filename to Download/T4X-SUITE", success = true)
                } catch (failure: Exception) {
                    job.report("Download failed: ${failure.message?.take(180) ?: "unavailable data or storage"}", success = false)
                } finally {
                    job.closeResources()
                    main.post { cleanupBrowserBlob(job); browserDownloads.remove(job) }
                }
            }, "t4xsuite-browser-download").apply { isDaemon = true; start() }
        }, layout(top = 12))
        if (remote) card.addView(matchReplaceButton("Open External") {
            dialog.dismiss()
            if (epoch == browserDownloadEpoch && sessionAlive.get() && browserDataReset == null) {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(downloadHttpUrl(url).toString()))) }
                catch (_: Exception) { showBrowserDataStatus("No external browser is available.", colors().error) }
            }
        }, layout())
        card.addView(matchReplaceButton("Cancel", colors().secondary) { dialog.dismiss() }, layout())
        toolDialogs.add(dialog); browserDownloadDialogs.add(dialog)
        dialog.setOnDismissListener { toolDialogs.remove(dialog); browserDownloadDialogs.remove(dialog) }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(minOf(resources.displayMetrics.widthPixels - dp(24), dp(520)), CONTENT)
        }
    }

    /** Resource admission and cancellation share a lock, including late-opened streams. */
    private inner class BrowserDownload(val epoch: Long, val filename: String, val mime: String) {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val blobResult = java.util.concurrent.CompletableFuture<String>()
        val blobKey = "__t4xBlob_" + java.util.UUID.randomUUID().toString().replace("-", "")
        var blobPoll: Runnable? = null
        var blobStarted = false
        @Volatile var worker: Thread? = null
        private val resources = mutableListOf<java.io.Closeable>()
        private var lastProgress = 0L

        fun checkpoint() {
            if (cancelled.get() || !sessionAlive.get() || Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Download cancelled")
        }
        private fun <T : java.io.Closeable> own(stream: T): T = synchronized(resources) {
            if (cancelled.get()) { runCatching { stream.close() }; throw java.io.InterruptedIOException("Download cancelled") }
            resources.add(stream); stream
        }
        fun closeResources() {
            val snapshot = synchronized(resources) { resources.toList().also { resources.clear() } }
            snapshot.forEach { runCatching { it.close() } }
        }
        fun cancel() {
            cancelled.set(true); worker?.interrupt(); blobResult.cancel(true)
            Thread({ closeResources() }, "t4xsuite-download-cancel").apply { isDaemon = true; start() }
        }
        fun report(message: String, success: Boolean) {
            main.post { if (sessionAlive.get() && epoch == browserDownloadEpoch && !cancelled.get() && browserDataReset == null)
                showBrowserDataStatus(message, if (success) colors().success else colors().error) }
        }
        private fun save(input: java.io.InputStream, limit: Long, expected: Long = -1) {
            require(expected <= limit) { "Download exceeds ${limit / 1024 / 1024} MiB limit" }
            checkpoint()
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, filename)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
                put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/T4X-SUITE")
                put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw java.io.IOException("Cannot create download")
            var completed = false
            try {
                checkpoint()
                val output = own(contentResolver.openOutputStream(uri, "w") ?: throw java.io.IOException("Cannot open download"))
                output.use {
                    val buffer = ByteArray(8192); var total = 0L
                    while (true) {
                        checkpoint()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= limit) { "Download exceeds ${limit / 1024 / 1024} MiB limit" }
                        it.write(buffer, 0, count)
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastProgress >= 250L) {
                            lastProgress = now
                            val kib = total / 1024
                            main.post { if (sessionAlive.get() && epoch == browserDownloadEpoch && !cancelled.get() && browserDataReset == null)
                                showBrowserDataStatus("Downloading $filename · $kib KiB", colors().gold) }
                        }
                    }
                    if (expected >= 0 && total != expected) throw java.io.IOException("Incomplete download")
                }
                checkpoint()
                val published = contentResolver.update(uri, android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                }, null, null)
                checkpoint()
                check(published == 1) { "Cannot publish download" }
                completed = true
            } finally { if (!completed) runCatching { contentResolver.delete(uri, null, null) } }
        }
        fun http(value: String, userAgent: String, referer: String?) {
            var url = downloadHttpUrl(value)
            repeat(6) { hop ->
                checkpoint()
                val route = if (proxy.running) java.net.Proxy(java.net.Proxy.Type.HTTP,
                    java.net.InetSocketAddress("127.0.0.1", proxy.port)) else java.net.Proxy.NO_PROXY
                val connection = url.openConnection(route) as HttpURLConnection
                own(java.io.Closeable { connection.disconnect() })
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000; connection.readTimeout = 15_000
                connection.useCaches = false
                fun header(name: String, value: String?) { if (!value.isNullOrBlank() && value.none { it == '\r' || it == '\n' }) connection.setRequestProperty(name, value) }
                header("User-Agent", userAgent)
                header("Cookie", CookieManager.getInstance().getCookie(url.toString()))
                if (referer != null && !(referer.startsWith("https:") && url.protocol == "http")) header("Referer", referer.substringBefore('#'))
                connection.setRequestProperty("Accept-Encoding", "identity")
                try {
                    checkpoint()
                    val code = connection.responseCode
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        require(hop < 5) { "Too many download redirects" }
                        val location = connection.getHeaderField("Location") ?: throw java.io.IOException("Redirect has no address")
                        val next = downloadHttpUrl(URL(url, location).toString())
                        require(!(url.protocol == "https" && next.protocol == "http")) { "HTTPS download downgrade rejected" }
                        url = next
                    } else {
                        require(code in 200..299) { "Server returned HTTP $code" }
                        own(connection.inputStream).use { save(it, 100L * 1024 * 1024, connection.contentLengthLong) }
                        return
                    }
                } finally { connection.disconnect() }
            }
        }
        fun data(value: String, limit: Long) {
            require(value.startsWith("data:", true)) { "Invalid embedded download" }
            val comma = value.indexOf(',')
            require(comma in 5..4096) { "Invalid data URL" }
            // Bound encoded input too; decoding itself streams on this worker with byte-accurate caps.
            require(value.length.toLong() - comma - 1 <= limit * 4) { "Encoded download is too large" }
            val percent = object : java.io.InputStream() {
                var offset = comma + 1
                override fun read(): Int {
                    if (offset >= value.length) return -1
                    val char = value[offset++]
                    if (char == '%') {
                        require(offset + 1 < value.length) { "Invalid percent encoding" }
                        val high = value[offset++].digitToIntOrNull(16); val low = value[offset++].digitToIntOrNull(16)
                        require(high != null && low != null) { "Invalid percent encoding" }
                        return high * 16 + low
                    }
                    require(char.code <= 127) { "Data URL must percent-encode non-ASCII bytes" }
                    return char.code // '+' is literal, never form-decoded to a space.
                }
            }
            val input = if (value.substring(5, comma).split(';').any { it.equals("base64", true) })
                java.util.Base64.getDecoder().wrap(percent) else percent
            own(input).use { save(it, limit) }
        }
    }

    private fun startBrowserBlob(job: BrowserDownload, url: String, page: String?) {
        val view = web ?: run {
            job.blobResult.completeExceptionally(java.io.IOException("Browser unavailable")); return
        }
        if (view.url != page) { job.blobResult.completeExceptionally(java.io.IOException("Download page changed")); return }
        val key = org.json.JSONObject.quote(job.blobKey)
        val quotedUrl = org.json.JSONObject.quote(url).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        job.blobStarted = true
        view.evaluateJavascript("""
            (function(){const k=$key, s={state:'pending',controller:new AbortController(),reader:null,data:null};
              window[k]=s;
              fetch($quotedUrl,{signal:s.controller.signal}).then(r=>{if(!r.ok)throw Error('Blob unavailable');return r.blob();})
                .then(b=>{if(window[k]!==s)return;if(b.size>16*1024*1024)throw Error('Blob exceeds 16 MiB limit');
                  const f=new FileReader();s.reader=f;f.onload=()=>{if(window[k]===s){s.data=f.result;s.state='ready';}};
                  f.onerror=()=>{s.state='error';};f.readAsDataURL(b);})
                .catch(()=>{if(window[k]===s)s.state='error';});return null;})()
        """.trimIndent(), null)
        val deadline = android.os.SystemClock.elapsedRealtime() + 10_000L
        val poll = object : Runnable {
            override fun run() {
                if (job.cancelled.get() || !sessionAlive.get() || job.epoch != browserDownloadEpoch || web !== view || view.url != page ||
                    android.os.SystemClock.elapsedRealtime() >= deadline) {
                    job.blobResult.completeExceptionally(java.io.IOException("Blob download cancelled or timed out")); cleanupBrowserBlob(job); return
                }
                view.evaluateJavascript("(function(){const s=window[$key];return s?s.state:'error';})()") { raw ->
                    if (job.cancelled.get() || job.blobResult.isDone) return@evaluateJavascript
                    when (runCatching { JsonParser.parseString(raw).asString }.getOrDefault("error")) {
                        "pending" -> main.postDelayed(this, 50L)
                        "ready" -> view.evaluateJavascript("(function(){const s=window[$key],d=s&&s.data;return typeof d==='string'&&d.length<=22373720?d:null;})()") { encoded ->
                            if (android.os.SystemClock.elapsedRealtime() < deadline && !job.cancelled.get()) job.blobResult.complete(encoded)
                            else job.blobResult.completeExceptionally(java.io.IOException("Blob download timed out"))
                            cleanupBrowserBlob(job)
                        }
                        else -> { job.blobResult.completeExceptionally(java.io.IOException("Blob unavailable or exceeds 16 MiB limit")); cleanupBrowserBlob(job) }
                    }
                }
            }
        }
        job.blobPoll = poll; main.postDelayed(poll, 50L)
    }

    private fun cleanupBrowserBlob(job: BrowserDownload) {
        job.blobPoll?.let { main.removeCallbacks(it) }; job.blobPoll = null
        if (!job.blobStarted) return
        job.blobStarted = false
        val key = org.json.JSONObject.quote(job.blobKey)
        runCatching { web?.evaluateJavascript("(function(){const k=$key,s=window[k];delete window[k];if(s){s.controller.abort();if(s.reader&&s.reader.readyState===1)s.reader.abort();}})()", null) }
    }

    private fun cancelBrowserDownloads() {
        browserDownloadEpoch++
        browserDownloadDialogs.toList().forEach { it.dismiss() }; browserDownloadDialogs.clear()
        browserDownloads.toList().forEach { cleanupBrowserBlob(it); it.cancel() }; browserDownloads.clear()
    }

    /** Stable cards preserve drafts and cursor positions while unrelated requests complete. */
    private fun renderPaused() {
        val rows = pausedRows ?: return
        val requests = proxy.pending()
        val responses = proxy.pendingResponses()
        val maxCards = 6
        val visibleRequests = when (pauseFilter) {
            PauseFilter.RESPONSE -> emptyList()
            else -> requests.take(maxCards)
        }
        val remainingSlots = (maxCards - visibleRequests.size).coerceAtLeast(0)
        val visibleResponses = when (pauseFilter) {
            PauseFilter.REQUEST -> emptyList()
            else -> responses.take(remainingSlots)
        }
        val active = visibleRequests.map { "request:${it.exchange.id}" }.toSet() +
            visibleResponses.map { "response:${it.exchange.id}" }.toSet()
        pauseCards.keys.toList().filter { it !in active }.forEach { key ->
            pauseCards.remove(key)?.let { removed ->
                rows.removeView(removed)
            }
        }
        visibleRequests.forEach { request ->
            val key = "request:${request.exchange.id}"
            if (key !in pauseCards) {
                val card = interceptionCard(request.exchange, request.rawRequest, false, request.queueNumber) { edited ->
                    if (edited == null) request.continueOriginal()
                    else request.continueWith(HttpMessageEditor.request(edited, request.rawRequest))
                }
                pauseCards[key] = card
                rows.addView(card, layout(top = 12))
                LiquidMotion.enter(card)
            }
        }
        visibleResponses.forEach { response ->
            val key = "response:${response.exchange.id}"
            if (key !in pauseCards) {
                val card = interceptionCard(response.exchange, response.rawResponse, true) { edited ->
                    if (edited == null) response.continueOriginal()
                    else response.continueWith(edited)
                }
                pauseCards[key] = card
                rows.addView(card, layout(top = 12))
                LiquidMotion.enter(card)
            }
        }
        val count = requests.size + responses.size
        proxyPills[ProxySection.REQUEST]?.apply {
            caption.text = "Request ($count)"
            target.contentDescription = "Proxy Request, $count paused messages"
        }
        listOf(dropAllButton, forwardAllButton).forEach { button ->
            button?.isEnabled = count > 0
            button?.alpha = if (count > 0) 1f else .4f
        }
        interceptRulesButton?.apply {
            val enabled = proxy.getInterceptRules().enabled
            text = if (enabled) "● Intercept Rules" else "Intercept Rules"
            contentDescription = "Intercept Rules, ${if (enabled) "enabled" else "disabled"}"
        }
        val shown = visibleRequests.size + visibleResponses.size
        queueLabel?.text = if (count == 0) "No paused traffic · Enable interception in Config"
        else if (count > shown) "${requests.size} request(s) · ${responses.size} response(s) paused · showing first $shown"
        else "${requests.size} request(s) · ${responses.size} response(s) paused"
        applyPauseFilter(requests.size, responses.size)
    }

    private fun applyPauseFilter(requestCount: Int, responseCount: Int) {
        val total = requestCount + responseCount
        val filterKey = "${pauseFilter.ordinal}:$requestCount:$responseCount:${pauseCards.size}"
        if (lastPauseFilterKey == filterKey) return
        lastPauseFilterKey = filterKey
        pauseFilterButtons.forEach { (filter, button) ->
            button.text = when (filter) {
                PauseFilter.ALL -> "All ($total)"
                PauseFilter.REQUEST -> "↑ Request ($requestCount)"
                PauseFilter.RESPONSE -> "↓ Response ($responseCount)"
            }
            liquid.styleCardTextButton(button, selected = pauseFilter == filter)
        }
        pauseCards.forEach { (key, card) ->
            val isResp = key.startsWith("response:")
            val nextVis = when (pauseFilter) {
                PauseFilter.ALL -> View.VISIBLE
                PauseFilter.REQUEST -> if (!isResp) View.VISIBLE else View.GONE
                PauseFilter.RESPONSE -> if (isResp) View.VISIBLE else View.GONE
            }
            if (card.visibility != nextVis) card.visibility = nextVis
        }
    }

    /** Display only: never shorten the capture or raw editor/Forward input. */
    private fun interceptTargetLabel(target: String): String {
        if (target.length <= 120) return target
        var end = 117
        if (target[end - 1].isHighSurrogate() && target[end].isLowSurrogate()) end--
        return target.take(end) + "..."
    }

    private fun interceptionCard(exchange: ProxyExchange, raw: String, response: Boolean, queueNumber: Int? = null, forward: (String?) -> Boolean): LinearLayout {
        val card = liquid.panel()
        LiquidMotion.watch(card)
        val summary = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        summary.addView(methodPill(exchange.method, liquid.methodColor(exchange.method)))
        summary.addView(text(if (response) "RESPONSE · PENDING" else "REQUEST · PENDING", 12, colors().gold).apply {
            setPadding(dp(8), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, CONTENT, 1f))
        if (!response && queueNumber != null) {
            summary.addView(text("#$queueNumber", 12, colors().gold).apply {
                setSingleLine(true)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = liquid.shape(0xFF1E242D.toInt(), 10, 0xFF3A3424.toInt())
                contentDescription = "Pending request #$queueNumber"
            }, LinearLayout.LayoutParams(CONTENT, CONTENT).apply { marginStart = dp(8) })
        }
        card.addView(summary, layout())
        card.addView(text(interceptTargetLabel(exchange.target), 13, colors().foreground).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextIsSelectable(true)
        }, layout(top = 8))
        val maxPreviewChars = 24_000
        val maxSelectableChars = 12_000
        val maxPrettyJsonChars = 48_000
        val maxHighlightChars = 16_000
        fun capPreview(value: String, limit: Int = maxPreviewChars): String {
            if (value.length <= limit) return value
            var end = limit
            if (end > 0 && value[end - 1].isHighSurrogate() && value[end].isLowSurrogate()) end--
            return value.substring(0, end) + "\n\n… (preview capped · Forward preserves full original)"
        }
        fun applyPreviewText(view: TextView, value: CharSequence) {
            view.setTextIsSelectable(value.length <= maxSelectableChars)
            view.text = value
        }
        fun splitMessage(text: String): Pair<String, String> {
            val crlf = text.indexOf("\r\n\r\n")
            val lf = text.indexOf("\n\n")
            return when {
                crlf >= 0 && (lf < 0 || crlf < lf) -> text.substring(0, crlf) to text.substring(crlf + 4)
                lf >= 0 -> text.substring(0, lf) to text.substring(lf + 2)
                else -> text to ""
            }
        }
        fun splitLines(text: String): List<String> {
            if (text.isEmpty()) return emptyList()
            val out = ArrayList<String>(16)
            var start = 0
            val len = text.length
            var i = 0
            while (i < len) {
                val c = text[i]
                if (c == '\r') {
                    out.add(text.substring(start, i))
                    if (i + 1 < len && text[i + 1] == '\n') i++
                    start = i + 1
                } else if (c == '\n') {
                    out.add(text.substring(start, i))
                    start = i + 1
                }
                i++
            }
            out.add(text.substring(start, len))
            return out
        }
        fun utf8ByteCount(s: String): Int {
            var bytes = 0
            var i = 0
            val n = s.length
            while (i < n) {
                val c = s[i].code
                when {
                    c < 0x80 -> bytes++
                    c < 0x800 -> bytes += 2
                    c in 0xD800..0xDBFF && i + 1 < n && s[i + 1].code in 0xDC00..0xDFFF -> { bytes += 4; i++ }
                    else -> bytes += 3
                }
                i++
            }
            return bytes
        }
        fun prettyJsonText(text: String): String {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || trimmed.length > maxPrettyJsonChars) return text
            return when {
                trimmed.startsWith("{") -> runCatching { org.json.JSONObject(trimmed).toString(2) }.getOrDefault(text)
                trimmed.startsWith("[") -> runCatching { org.json.JSONArray(trimmed).toString(2) }.getOrDefault(text)
                else -> text
            }
        }
        fun formatJsonBody(text: String): CharSequence {
            val trimmed = text.trim()
            if (!(trimmed.startsWith("{") || trimmed.startsWith("[")) || text.length > maxHighlightChars) return capPreview(text)
            val out = SpannableStringBuilder(text)
            val n = text.length
            var i = 0
            var spanCount = 0
            while (i < n && spanCount < 1200) {
                val c = text[i]
                when {
                    c == '"' -> {
                        val start = i++
                        while (i < n) {
                            val ch = text[i]
                            if (ch == '\\') { i += 2; continue }
                            i++
                            if (ch == '"') break
                        }
                        var next = i
                        while (next < n && text[next].isWhitespace()) next++
                        val color = if (next < n && text[next] == ':') 0xFFD6B56D.toInt() else 0xFF76C182.toInt()
                        out.setSpan(ForegroundColorSpan(color), start, i.coerceAtMost(n), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        spanCount++
                    }
                    c == '-' || c in '0'..'9' -> {
                        val start = i++
                        while (i < n) {
                            val ch = text[i]
                            if (ch in '0'..'9' || ch == '.' || ch == 'e' || ch == 'E' || ch == '+' || ch == '-') i++
                            else break
                        }
                        out.setSpan(ForegroundColorSpan(0xFFE0B170.toInt()), start, i, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        spanCount++
                    }
                    c == 't' && text.startsWith("true", i) && (i + 4 == n || !text[i + 4].isLetterOrDigit()) -> {
                        out.setSpan(ForegroundColorSpan(0xFFCE75A6.toInt()), i, i + 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i += 4; spanCount++
                    }
                    c == 'f' && text.startsWith("false", i) && (i + 5 == n || !text[i + 5].isLetterOrDigit()) -> {
                        out.setSpan(ForegroundColorSpan(0xFFCE75A6.toInt()), i, i + 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i += 5; spanCount++
                    }
                    c == 'n' && text.startsWith("null", i) && (i + 4 == n || !text[i + 4].isLetterOrDigit()) -> {
                        out.setSpan(ForegroundColorSpan(0xFFCE75A6.toInt()), i, i + 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i += 4; spanCount++
                    }
                    else -> i++
                }
            }
            return out
        }
        fun formatBodySize(bytes: Int): String = when {
            bytes >= 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024 -> String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
        fun bodyContentType(head: String): String = splitLines(head).drop(1)
            .firstOrNull { it.substringBefore(':').equals("Content-Type", true) }
            ?.substringAfter(':', "")?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        fun hasContentEncoding(head: String): Boolean = splitLines(head).drop(1)
            .any { it.substringBefore(':').equals("Content-Encoding", true) && it.substringAfter(':', "").trim().lowercase(java.util.Locale.ROOT) !in setOf("", "identity") }
        fun isBinaryContentType(type: String): Boolean =
            (type.startsWith("image/") && type != "image/svg+xml") || type.startsWith("audio/") || type.startsWith("video/") ||
                type.startsWith("font/") || type in setOf("application/octet-stream", "application/pdf", "application/zip", "application/gzip", "application/wasm", "application/x-protobuf", "application/protobuf")
        fun looksBinaryText(value: String): Boolean {
            if (value.isEmpty()) return false
            val sample = value.length.coerceAtMost(2048)
            var highControl = false
            for (i in 0 until sample) {
                val c = value[i].code
                if (c == 0 || (c < 32 && c != 9 && c != 10 && c != 13)) return true
                if (c in 127..159) highControl = true
            }
            if (!highControl) return false
            val full = if (value.length <= 8192) value else value.take(2048)
            var bytes = full.toByteArray(Charsets.ISO_8859_1)
            if (full.length < value.length) {
                var end = bytes.size
                while (end > 0 && end > bytes.size - 4 && (bytes[end - 1].toInt() and 0xC0) == 0x80) end--
                if (end > 0 && (bytes[end - 1].toInt() and 0xC0) == 0xC0) end--
                bytes = bytes.copyOf(end)
            }
            return runCatching {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                false
            }.getOrDefault(true)
        }
        fun hexPreview(bytes: ByteArray): String {
            val alphabet = "0123456789ABCDEF"
            val limit = minOf(bytes.size, 4 * 1024)
            val out = StringBuilder(limit * 5)
            for (offset in 0 until limit step 16) {
                out.append(offset.toString(16).padStart(8, '0')).append("  ")
                for (i in 0..15) {
                    if (offset + i < limit) {
                        val n = bytes[offset + i].toInt() and 255
                        out.append(alphabet[n ushr 4]).append(alphabet[n and 15]).append(' ')
                    } else out.append("   ")
                }
                out.append(' ')
                for (i in 0..15) {
                    if (offset + i < limit) {
                        val n = bytes[offset + i].toInt() and 255
                        out.append(if (n in 32..126) n.toChar() else '.')
                    }
                }
                if (offset + 16 < limit) out.append('\n')
            }
            if (bytes.size > limit) out.append("\n… (${formatBodySize(bytes.size)} total, showing first ${formatBodySize(limit)})")
            return out.toString()
        }
        fun decodeFormBody(body: String): String {
            val capped = if (body.length > maxPreviewChars) body.substring(0, maxPreviewChars) else body
            val parts = capped.split('&', '\r', '\n').filter { it.isNotEmpty() }.take(200)
            val formatted = parts.joinToString("\n") { pair ->
                val eq = pair.indexOf('=')
                val k = if (eq >= 0) pair.substring(0, eq) else pair
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                val dk = runCatching { java.net.URLDecoder.decode(k, "UTF-8") }.getOrDefault(k)
                val dv = runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
                "$dk = $dv"
            }
            return if (body.length > maxPreviewChars) "$formatted\n… (preview capped · Forward preserves full original)" else formatted
        }
        fun extractRequestQuery(headText: String): String {
            val fromTarget = exchange.target.substringAfter('?', "").substringBefore('#')
            if (fromTarget.isNotEmpty()) return fromTarget
            val firstLine = headText.lineSequence().firstOrNull().orEmpty()
            val reqTarget = firstLine.split(' ').getOrNull(1).orEmpty()
            return reqTarget.substringAfter('?', "").substringBefore('#')
        }
        fun looksLikeFormPayload(text: String): Boolean {
            if (text.length < 3 || text.length > 64_000) return false
            val trimmed = text.trim()
            if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.startsWith("<")) return false
            return trimmed.contains('=') && (trimmed.contains('&') || Regex("^[a-zA-Z0-9_.%+-]+=").containsMatchIn(trimmed))
        }
        fun formatHeadersPreview(head: String): CharSequence {
            val lines = splitLines(capPreview(head, 16_000))
            val out = SpannableStringBuilder()
            lines.forEachIndexed { index, line ->
                if (index > 0) out.append('\n')
                val start = out.length
                out.append(line)
                if (index == 0) {
                    out.setSpan(ForegroundColorSpan(colors().gold), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else {
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        out.setSpan(ForegroundColorSpan(0xFF76C182.toInt()), start, start + colon, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }
            return out
        }
        fun countHeaders(head: String): Int = splitLines(head).drop(1).count { it.contains(':') }
        fun runDecodeAsync(task: () -> Unit, onBusy: () -> Unit) {
            try {
                toolWorker.execute(task)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                try {
                    interceptWorker.execute(task)
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    onBusy()
                }
            }
        }

        val bodyBadge = text("", 11, colors().secondary).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(bodyBadge, layout(top = 4))

        var activeView = 0 // 0 = Raw, 1 = Headers, 2 = Body
        var isEditing = false
        var userPickedTab = false
        var isDirty = false
        var editorsPopulated = !response && raw.length <= maxPreviewChars
        var cachedHead = if (response) "" else splitMessage(raw).first
        var cachedBody = if (response) "" else splitMessage(raw).second
        var pendingTextSync: Runnable? = null

        val tabRaw = liquid.cardTextButton("Raw") {}
        val tabHeaders = liquid.cardTextButton("Headers") {}
        val tabBody = liquid.cardTextButton("Body") {}
        val tabRow = liquid.row().apply {
            addView(tabRaw, LinearLayout.LayoutParams(0, CONTENT, 1f))
            addView(tabHeaders, LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(6) })
            addView(tabBody, LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(6) })
        }
        card.addView(tabRow, layout(top = 8))

        val previewText = text(if (response) "Loading response…" else if (raw.length > maxPreviewChars) capPreview(raw) else raw, 12, colors().foreground).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(response || raw.length <= maxSelectableChars)
            contentDescription = if (response) "Paused response preview" else "Paused raw request preview"
        }
        val preview = ScrollView(this).apply {
            isFillViewport = false
            addView(previewText, ViewGroup.LayoutParams(MATCH, CONTENT))
        }
        val headersPreviewText = text("", 12, colors().foreground).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        val headersPreview = ScrollView(this).apply {
            isFillViewport = false
            addView(headersPreviewText, ViewGroup.LayoutParams(MATCH, CONTENT))
            visibility = View.GONE
        }
        val bodyDecodeNote = text("", 11, colors().gold).apply {
            setPadding(0, 0, 0, dp(6))
            visibility = View.GONE
        }
        val bodyImage = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            maxHeight = dp(180)
            visibility = View.GONE
        }
        val bodyPreviewText = text("", 12, colors().foreground).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        val bodyPreviewContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bodyDecodeNote, layout())
            addView(bodyImage, LinearLayout.LayoutParams(MATCH, CONTENT).apply { bottomMargin = dp(8) })
            addView(bodyPreviewText, ViewGroup.LayoutParams(MATCH, CONTENT))
        }
        val bodyPreview = ScrollView(this).apply {
            isFillViewport = false
            addView(bodyPreviewContent, ViewGroup.LayoutParams(MATCH, CONTENT))
            visibility = View.GONE
        }
        card.addView(preview, LinearLayout.LayoutParams(MATCH, dp(160)).apply { topMargin = dp(8) })
        card.addView(headersPreview, LinearLayout.LayoutParams(MATCH, dp(180)).apply { topMargin = dp(8) })
        card.addView(bodyPreview, LinearLayout.LayoutParams(MATCH, dp(220)).apply { topMargin = dp(8) })

        var pendingRawEditorText: String = if (response) "" else raw
        val editor = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            liquid.editor(this)
            setText(if (editorsPopulated) raw else "")
            minLines = 7; maxLines = 14
            contentDescription = if (response) "Paused response editor" else "Paused raw request editor"
            LiquidMotion.watch(this)
            visibility = View.GONE
        }
        var initialEditorText = if (editorsPopulated) raw else ""
        var projection: HttpMessageEditor.ResponseProjection? = null
        var loadedDecodedPreview: String? = null
        var loadedFormattedBody: CharSequence? = null
        var loadedIsBinary = false
        var loadedImageMeta: String? = null
        var loadedBodyPretty: String? = null
        val (initialHead, initialBody) = if (response) ("" to "") else (cachedHead to cachedBody)
        val headersEditor = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            liquid.editor(this)
            hint = "Start line and HTTP headers"
            setText(if (editorsPopulated) initialHead else "")
            minLines = 6; maxLines = 12
            contentDescription = if (response) "Paused response headers editor" else "Paused request headers editor"
            LiquidMotion.watch(this)
            visibility = View.GONE
        }
        val bodyEditor = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            liquid.editor(this)
            hint = if (response) "Edit response body content" else "No request body for ${exchange.method}. Server body appears in ↓ Response."
            setText(if (editorsPopulated) initialBody else "")
            minLines = 6; maxLines = 14
            contentDescription = if (response) "Paused response body editor" else "Paused request body editor"
            LiquidMotion.watch(this)
            visibility = View.GONE
        }
        card.addView(editor, layout(top = 8))
        card.addView(headersEditor, layout(top = 8))
        card.addView(bodyEditor, layout(top = 8))

        fun applyTabState() {
            liquid.styleCardTextButton(tabRaw, selected = activeView == 0)
            liquid.styleCardTextButton(tabHeaders, selected = activeView == 1)
            liquid.styleCardTextButton(tabBody, selected = activeView == 2)
            preview.visibility = if (!isEditing && activeView == 0) View.VISIBLE else View.GONE
            headersPreview.visibility = if (!isEditing && activeView == 1) View.VISIBLE else View.GONE
            bodyPreview.visibility = if (!isEditing && activeView == 2) View.VISIBLE else View.GONE
            editor.visibility = if (isEditing && activeView == 0) View.VISIBLE else View.GONE
            headersEditor.visibility = if (isEditing && activeView == 1) View.VISIBLE else View.GONE
            bodyEditor.visibility = if (isEditing && activeView == 2) View.VISIBLE else View.GONE
        }

        fun updateMessageViews(headText: String, bodyText: String, useLoadedPreview: Boolean = false) {
            val isUtf8 = response && projection?.decoded == true
            val bytes = if (isUtf8) utf8ByteCount(bodyText) else bodyText.length
            val sizeLabel = formatBodySize(bytes)
            val hdrCount = countHeaders(headText)
            tabHeaders.text = if (hdrCount > 0) "Headers ($hdrCount)" else "Headers"
            tabBody.text = if (bytes > 0) "Body ($sizeLabel)" else "Body"
            applyPreviewText(headersPreviewText, formatHeadersPreview(headText))
            bodyDecodeNote.visibility = View.GONE
            if (bytes <= 0) {
                bodyImage.visibility = View.GONE
                val query = if (!response) extractRequestQuery(headText) else ""
                if (!response && query.isNotEmpty()) {
                    val paramCount = query.split('&').count { it.isNotEmpty() }
                    tabBody.text = "Query ($paramCount)"
                    bodyDecodeNote.text = "0 B HTTP body · ${exchange.method} sent payload in URL query string ($paramCount params)"
                    bodyDecodeNote.visibility = View.VISIBLE
                    applyPreviewText(bodyPreviewText, decodeFormBody(query))
                    bodyPreviewText.setTextColor(colors().foreground)
                    bodyBadge.text = "Query payload · $paramCount params (0 B body)"
                    bodyBadge.setTextColor(colors().gold)
                    return
                }
                applyPreviewText(bodyPreviewText, if (response) "Empty response body (0 B)."
                else "No request body (${exchange.method} request).\n\nThe server's JSON/HTML body arrives in ↓ Response · Pending cards after forwarding this request.")
                bodyPreviewText.setTextColor(colors().secondary)
                bodyBadge.text = if (response) "Empty response body · 0 B" else "Headers only · 0 B body (see ↓ Response for server body)"
                bodyBadge.setTextColor(colors().secondary)
                return
            }
            val type = bodyContentType(headText)
            if (useLoadedPreview && response) {
                val previewBody = loadedDecodedPreview.orEmpty()
                if (previewBody.startsWith("[Display:")) {
                    val nl = previewBody.indexOf('\n')
                    val noteLine = if (nl >= 0) previewBody.substring(0, nl) else previewBody
                    val rest = if (nl >= 0) previewBody.substring(nl + 1) else ""
                    bodyDecodeNote.text = listOfNotNull(loadedImageMeta, noteLine).joinToString("\n")
                    bodyDecodeNote.visibility = View.VISIBLE
                    applyPreviewText(bodyPreviewText, capPreview(rest))
                    bodyPreviewText.setTextColor(colors().foreground)
                    bodyBadge.text = loadedImageMeta ?: "Decoded binary/hex · $sizeLabel"
                    bodyBadge.setTextColor(colors().gold)
                    return
                }
                if (loadedIsBinary || isBinaryContentType(type)) {
                    val sample = if (bodyText.length > 4096) bodyText.substring(0, 4096) else bodyText
                    val rawBytes = sample.toByteArray(Charsets.ISO_8859_1)
                    bodyDecodeNote.text = listOfNotNull(loadedImageMeta, "Binary content · hex view ($sizeLabel)").joinToString("\n")
                    bodyDecodeNote.visibility = View.VISIBLE
                    applyPreviewText(bodyPreviewText, hexPreview(rawBytes))
                    bodyPreviewText.setTextColor(colors().foreground)
                    bodyBadge.text = loadedImageMeta ?: "Binary response · $sizeLabel (hex)"
                    bodyBadge.setTextColor(colors().gold)
                    return
                }
                val formatted = loadedFormattedBody ?: formatJsonBody(capPreview(prettyJsonText(previewBody)))
                applyPreviewText(bodyPreviewText, formatted)
                bodyPreviewText.setTextColor(colors().foreground)
                val encTag = if (projection?.decoded == true) " · decoded" else ""
                bodyBadge.text = "Response body · $sizeLabel$encTag"
                bodyBadge.setTextColor(colors().gold)
                return
            }
            bodyImage.visibility = View.GONE
            if (!response && (type == "application/x-www-form-urlencoded" || (type.startsWith("text/plain") && looksLikeFormPayload(bodyText))) && !looksBinaryText(bodyText)) {
                bodyDecodeNote.text = "Decoded form parameters · $sizeLabel (Edit shows raw payload)"
                bodyDecodeNote.visibility = View.VISIBLE
                applyPreviewText(bodyPreviewText, decodeFormBody(bodyText))
                bodyPreviewText.setTextColor(colors().foreground)
                bodyBadge.text = "Request body · $sizeLabel (form)"
                bodyBadge.setTextColor(colors().gold)
            } else if (!response && hasContentEncoding(headText)) {
                val cardKey = "request:${exchange.id}"
                bodyDecodeNote.text = "Decoding compressed request body · $sizeLabel…"
                bodyDecodeNote.visibility = View.VISIBLE
                applyPreviewText(bodyPreviewText, "Decoding…")
                bodyPreviewText.setTextColor(colors().secondary)
                bodyBadge.text = "Request body · $sizeLabel (decoding)"
                bodyBadge.setTextColor(colors().gold)
                runDecodeAsync({
                    val rawBytes = bodyText.toByteArray(Charsets.ISO_8859_1)
                    val inflated = runCatching {
                        java.util.zip.GZIPInputStream(rawBytes.inputStream()).use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(4096)
                            while (out.size() < 64_000) {
                                val n = input.read(buf, 0, minOf(buf.size, 64_000 - out.size()))
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                            out.toByteArray().toString(Charsets.UTF_8)
                        }
                    }.getOrNull()
                    val isText = inflated != null && !looksBinaryText(inflated)
                    val formatted: CharSequence = if (isText) formatJsonBody(capPreview(prettyJsonText(inflated!!)))
                    else hexPreview(rawBytes)
                    main.post {
                        if (!sessionAlive.get() || pauseCards[cardKey] !== card || isEditing) return@post
                        bodyDecodeNote.text = if (isText) "Decoded compressed request body · $sizeLabel"
                        else "Encoded / binary request body · hex view ($sizeLabel)"
                        bodyDecodeNote.visibility = View.VISIBLE
                        applyPreviewText(bodyPreviewText, formatted)
                        bodyPreviewText.setTextColor(colors().foreground)
                        bodyBadge.text = if (isText) "Request body · $sizeLabel (decoded)"
                        else "Request body · $sizeLabel (hex)"
                        bodyBadge.setTextColor(colors().gold)
                    }
                }, {
                    val sample = if (bodyText.length > 4096) bodyText.substring(0, 4096) else bodyText
                    bodyDecodeNote.text = "Encoded / binary request body · hex view ($sizeLabel)"
                    applyPreviewText(bodyPreviewText, hexPreview(sample.toByteArray(Charsets.ISO_8859_1)))
                    bodyPreviewText.setTextColor(colors().foreground)
                    bodyBadge.text = "Request body · $sizeLabel (hex)"
                })
            } else if (isBinaryContentType(type) || looksBinaryText(bodyText)) {
                val sample = if (bodyText.length > 4096) bodyText.substring(0, 4096) else bodyText
                val rawBytes = sample.toByteArray(if (isUtf8) Charsets.UTF_8 else Charsets.ISO_8859_1)
                bodyDecodeNote.text = "Binary content · hex view ($sizeLabel)"
                bodyDecodeNote.visibility = View.VISIBLE
                applyPreviewText(bodyPreviewText, hexPreview(rawBytes))
                bodyPreviewText.setTextColor(colors().foreground)
                bodyBadge.text = (if (response) "Response" else "Request") + " body · $sizeLabel (hex)"
                bodyBadge.setTextColor(colors().gold)
            } else {
                val cappedBody = if (bodyText.length > maxPreviewChars) bodyText.substring(0, maxPreviewChars) else bodyText
                val decodedText = if (!response && cappedBody.any { it.code in 128..255 }) {
                    runCatching {
                        val b = cappedBody.toByteArray(Charsets.ISO_8859_1)
                        Charsets.UTF_8.newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(b)).toString()
                    }.getOrDefault(cappedBody)
                } else cappedBody
                val pretty = if (bodyText.length <= maxPrettyJsonChars) prettyJsonText(decodedText) else cappedBody
                val display: CharSequence = if (bodyText.length > maxPreviewChars) capPreview(pretty) else formatJsonBody(pretty)
                applyPreviewText(bodyPreviewText, display)
                bodyPreviewText.setTextColor(colors().foreground)
                bodyBadge.text = (if (response) "Response" else "Request") + " body · $sizeLabel"
                bodyBadge.setTextColor(colors().gold)
            }
        }

        tabRaw.setOnClickListener { userPickedTab = true; activeView = 0; applyTabState() }
        tabHeaders.setOnClickListener { userPickedTab = true; activeView = 1; applyTabState() }
        tabBody.setOnClickListener { userPickedTab = true; activeView = 2; applyTabState() }

        if (response) {
            bodyBadge.text = "Loading response body…"
            bodyPreviewText.text = "Loading response body…"
        } else {
            updateMessageViews(initialHead, initialBody)
        }
        applyTabState()

        var syncingMessage = false
        fun ensureEditorsPopulated() {
            if (editorsPopulated) return
            editorsPopulated = true
            syncingMessage = true
            if (editor.text.isEmpty() && pendingRawEditorText.isNotEmpty()) {
                editor.setText(pendingRawEditorText)
                initialEditorText = editor.text.toString()
            }
            headersEditor.setText(cachedHead)
            if (loadedIsBinary) {
                bodyEditor.setText("")
            } else {
                bodyEditor.setText(loadedBodyPretty ?: cachedBody)
            }
            syncingMessage = false
        }
        fun scheduleViewSync(headText: String, bodyText: String) {
            cachedHead = headText
            cachedBody = bodyText
            pendingTextSync?.let { main.removeCallbacks(it) }
            val task = Runnable {
                pendingTextSync = null
                if (!sessionAlive.get() || card.parent == null) return@Runnable
                updateMessageViews(cachedHead, cachedBody, useLoadedPreview = false)
            }
            pendingTextSync = task
            main.postDelayed(task, 120L)
        }
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingMessage) return
                syncingMessage = true
                isDirty = true
                val (h, b) = splitMessage(s?.toString().orEmpty())
                if (editorsPopulated) {
                    if (headersEditor.text.toString() != h) headersEditor.setText(h)
                    if (!loadedIsBinary && bodyEditor.text.toString() != b) bodyEditor.setText(b)
                }
                scheduleViewSync(h, b)
                syncingMessage = false
            }
        })
        headersEditor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingMessage) return
                syncingMessage = true
                isDirty = true
                val nextHead = s?.toString().orEmpty()
                val currentRaw = editor.text.toString()
                val currentBody = splitMessage(currentRaw).second
                val sep = if ("\r\n" in nextHead || "\r\n" in currentRaw) "\r\n\r\n" else "\n\n"
                val combined = nextHead + sep + currentBody
                if (currentRaw != combined) editor.setText(combined)
                scheduleViewSync(nextHead, currentBody)
                syncingMessage = false
            }
        })
        bodyEditor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingMessage) return
                syncingMessage = true
                isDirty = true
                val nextBody = s?.toString().orEmpty()
                val currentRaw = editor.text.toString()
                val head = splitMessage(currentRaw).first
                val sep = if ("\r\n" in head) "\r\n\r\n" else "\n\n"
                val combined = head + sep + nextBody
                if (currentRaw != combined) editor.setText(combined)
                scheduleViewSync(head, nextBody)
                syncingMessage = false
            }
        })
        val error = text("", 12, colors().error).apply { visibility = View.GONE; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        card.addView(error, layout(top = 5))
        val edit = liquid.cardTextButton("Edit") {
            isEditing = !isEditing
            if (isEditing) ensureEditorsPopulated()
            applyTabState()
        }
        if (response) {
            edit.isEnabled = false
            runDecodeAsync({
                val result = runCatching { HttpMessageEditor.interceptedResponse(raw, exchange.method) }
                var decodedBitmap: android.graphics.Bitmap? = null
                var imageMeta: String? = null
                var loadedHead = ""
                var loadedBody = ""
                var previewBody = ""
                var isBin = false
                var prettyBody: String? = null
                var formattedPreview: CharSequence? = null
                var cappedRawPreview = ""
                result.onSuccess {
                    val splitPair = splitMessage(it.editorText)
                    loadedHead = splitPair.first
                    loadedBody = splitPair.second
                    previewBody = splitMessage(it.preview).second
                    cappedRawPreview = capPreview(it.preview)
                    val type = bodyContentType(loadedHead)
                    isBin = !it.decoded && (
                        isBinaryContentType(type) ||
                            previewBody.startsWith("[Display:") ||
                            looksBinaryText(loadedBody)
                        )
                    if (!isBin) {
                        val candidatePretty = if (loadedBody.length <= maxPrettyJsonChars) prettyJsonText(loadedBody) else null
                        if (candidatePretty != null && candidatePretty != loadedBody) prettyBody = candidatePretty
                        val previewSrc = if (previewBody.length <= maxPrettyJsonChars) prettyJsonText(previewBody) else previewBody
                        formattedPreview = formatJsonBody(capPreview(previewSrc))
                    }
                    val splitIdx = raw.indexOf("\r\n\r\n")
                    if (splitIdx >= 0) {
                        val rawHead = raw.substring(0, splitIdx)
                        val rawType = bodyContentType(rawHead)
                        val encoded = hasContentEncoding(rawHead)
                        val candidateBytes = if (encoded) {
                            runCatching { RepeaterClient.capture(raw, exchange.method, maxDecodedBytes = 1024 * 1024).imageBytes() }.getOrNull()
                        } else {
                            val bodyLen = raw.length - (splitIdx + 4)
                            if (bodyLen in 1..(1024 * 1024)) raw.substring(splitIdx + 4).toByteArray(Charsets.ISO_8859_1) else null
                        }
                        if (candidateBytes != null && candidateBytes.isNotEmpty() &&
                            ((rawType.startsWith("image/") && rawType != "image/svg+xml") || responseHasImageMagic(candidateBytes))) {
                            try {
                                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                android.graphics.BitmapFactory.decodeByteArray(candidateBytes, 0, candidateBytes.size, bounds)
                                val sample = responseImageSampleSize(bounds.outWidth, bounds.outHeight)
                                if (sample != null) {
                                    val opts = android.graphics.BitmapFactory.Options().apply {
                                        inSampleSize = sample
                                        inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                                        inScaled = false
                                    }
                                    decodedBitmap = android.graphics.BitmapFactory.decodeByteArray(candidateBytes, 0, candidateBytes.size, opts)
                                    if (decodedBitmap != null) {
                                        val labelType = rawType.substringAfter('/').ifEmpty { "image" }.uppercase(java.util.Locale.ROOT)
                                        imageMeta = "$labelType · ${formatBodySize(candidateBytes.size)} · ${bounds.outWidth}×${bounds.outHeight} px"
                                    }
                                }
                            } catch (_: OutOfMemoryError) {
                                decodedBitmap = null
                            } catch (_: RuntimeException) {
                                decodedBitmap = null
                            }
                        }
                    }
                }
                main.post {
                    if (!sessionAlive.get() || pauseCards["response:${exchange.id}"] !== card) {
                        decodedBitmap?.recycle()
                        return@post
                    }
                    result.onSuccess {
                        syncingMessage = true
                        projection = it
                        cachedHead = loadedHead
                        cachedBody = loadedBody
                        if (it.preview.length <= maxPreviewChars) {
                            previewText.setTextIsSelectable(it.preview.length <= maxSelectableChars)
                            previewText.text = it.preview
                        } else {
                            applyPreviewText(previewText, cappedRawPreview)
                        }
                        pendingRawEditorText = it.editorText
                        if (isEditing) {
                            editorsPopulated = true
                            editor.setText(it.editorText)
                            initialEditorText = editor.text.toString()
                        } else {
                            initialEditorText = it.editorText
                        }
                        loadedDecodedPreview = previewBody
                        loadedFormattedBody = formattedPreview
                        loadedImageMeta = imageMeta
                        loadedIsBinary = isBin
                        loadedBodyPretty = prettyBody
                        if (loadedIsBinary) {
                            bodyEditor.hint = "Binary payload (image / hex preview shown in Body tab). Use Raw only if editing wire bytes."
                            bodyEditor.keyListener = null
                            bodyEditor.setTextIsSelectable(true)
                        }
                        if (isEditing) {
                            headersEditor.setText(loadedHead)
                            bodyEditor.setText(if (loadedIsBinary) "" else (prettyBody ?: loadedBody))
                        }
                        if (decodedBitmap != null) {
                            bodyImage.setImageBitmap(decodedBitmap)
                            bodyImage.contentDescription = imageMeta ?: "Decoded response image"
                            bodyImage.visibility = View.VISIBLE
                        } else {
                            bodyImage.visibility = View.GONE
                        }
                        updateMessageViews(loadedHead, loadedBody, useLoadedPreview = true)
                        if (!it.editable) {
                            editor.keyListener = null; editor.setTextIsSelectable(true)
                            headersEditor.keyListener = null; headersEditor.setTextIsSelectable(true)
                            bodyEditor.keyListener = null; bodyEditor.setTextIsSelectable(true)
                        }
                        syncingMessage = false
                        if (!userPickedTab && loadedBody.isNotEmpty()) {
                            activeView = 2
                            applyTabState()
                        }
                        edit.isEnabled = true
                    }.onFailure {
                        decodedBitmap?.recycle()
                        previewText.text = "Response display unavailable. Forward preserves the original response."
                        bodyBadge.text = "Response body unavailable"
                        bodyPreviewText.text = "Response body unavailable. Forward preserves the original response."
                    }
                }
            }, {
                previewText.text = "Response display busy. Forward preserves the original response."
                bodyBadge.text = "Response body busy"
                bodyPreviewText.text = "Response body busy. Forward preserves the original response."
            })
        }
        val forwardButton = liquid.cardTextButton("Forward", primary = true) {
            try {
                pendingTextSync?.let { main.removeCallbacks(it); pendingTextSync = null }
                val edited = if (!isDirty || !editorsPopulated) null else editor.text.toString().takeIf { it != initialEditorText }
                val wire = if (response && edited != null) checkNotNull(projection).forward(edited) else edited
                if (forward(wire)) changed()
                else {
                    error.text = "The message expired, was already forwarded, or contains invalid framing. Keep a valid HTTP/1.1 start line and headers."
                    error.visibility = View.VISIBLE
                    changed()
                }
            } catch (problem: IllegalArgumentException) {
                error.text = problem.message ?: "Invalid message. Check the request line and headers."
                error.visibility = View.VISIBLE
            } catch (problem: Exception) {
                error.text = problem.message ?: "Could not forward edited message. Try Forward without editing."
                error.visibility = View.VISIBLE
            } catch (_: OutOfMemoryError) {
                error.text = "Message too large to edit safely. Tap Edit off and Forward original."
                error.visibility = View.VISIBLE
            }
        }
        card.addView(actions(edit, forwardButton), layout(top = 12))
        return card
    }

    private fun sendRepeaterRequest() {
        val tab = currentTab
        saveRepeaterDraft()
        repeaterCall?.let { call ->
            call.cancel()
            tab.metrics = null
            tab.status = "Cancel requested"; tab.color = colors().gold
            setRepeaterState("CANCEL REQUESTED", colors().gold)
            sendButton?.text = "Cancel"
            sendButton?.isEnabled = false
            return
        }
        val raw = try {
            val input = HttpMessageEditor.normalizeHeaderOnlyRequest(repeaterEditor?.text?.toString().orEmpty())
            HttpMessageEditor.request(input, repeaterScheme = repeaterScheme)
        }
        catch (error: IllegalArgumentException) {
            tab.message = error.message.orEmpty(); tab.status = "Request validation failed · nothing sent"; tab.color = colors().error
            clearResponseViews()
            repeaterResult?.text = error.message
            setRepeaterState("FAILURE", colors().error)
            repeaterResponseStatus?.text = "Request validation failed · nothing sent"
            selectRepeaterPanel(true)
            return
        }
        val call = RepeaterClient.newCall(raw)
        repeaterCall = call
        tab.status = "Waiting for the target"; tab.message = "Sending directly to target… Proxy and interception are not used."
        tab.color = colors().cyan
        setRepeaterState("SENDING", colors().cyan)
        repeaterResponseStatus?.text = "Waiting for the target"
        sendButton?.text = "Cancel"
        clearResponseViews()
        repeaterResult?.text = "Sending directly to target… Proxy and interception are not used."
        selectRepeaterPanel(true)
        renderRepeaterTabs()
        val ownerState = workbench
        val handler = main
        val spoolDirectory = java.io.File(cacheDir, "t4x_repeater_spool")
        Thread {
            val response = runCatching { call.executeResponse(spoolDirectory) }
            val result = if (call.isCancelled) "Request cancelled. You can send again."
                else response.exceptionOrNull()?.let { "Request failed: ${it.message ?: "network error"}. Check the target and network; HTTPS certificate checks remain enabled. You can edit and send again." }.orEmpty()
            // Only bounded Render data and spool metadata survive on each tab.
            val prepared = if (response.isSuccess && !call.isCancelled) runCatching {
                prepareResponseViews(response.getOrThrow())
            } else null
            if (prepared?.isSuccess != true) response.getOrNull()?.release()
            val headline = response.getOrNull()?.let { responseHeadline(it.rawHeaders) }.orEmpty()
            val statusCode = headline.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            handler.post {
                if (tab in ownerState.tabs && tab.call === call) {
                    tab.call = null
                    tab.metrics = if (!call.isCancelled && response.isSuccess) response.getOrNull()?.let { call.metrics } else null
                    val views = if (!call.isCancelled) prepared?.getOrNull() else null
                    if (views == null) prepared?.getOrNull()?.capture?.release()
                    tab.views = views
                    tab.mode = views?.defaultMode ?: ResponseMode.PRETTY
                    tab.message = if (views == null) {
                        if (call.isCancelled) "Request cancelled. You can send again."
                            else if (response.isFailure) result
                            else "Response display unavailable: ${prepared?.exceptionOrNull()?.message}"
                    } else ""
                    val httpError = statusCode >= 400
                    val state = when {
                        call.isCancelled -> "CANCELLED" to colors().gold
                        response.isFailure || httpError -> "FAILURE" to colors().error
                        statusCode in 300..399 -> "SUCCESS" to colors().gold
                        else -> "SUCCESS" to colors().success
                    }
                    tab.color = if (!call.isCancelled && response.isSuccess && statusCode in 200..599) liquid.statusColor(statusCode) else state.second
                    tab.status = if (call.isCancelled) "Cancelled · ready for another send"
                            else if (response.isFailure) "Network or TLS failure · see details below"
                             else headline + (if (views?.capture?.truncated == true) " · capture truncated" else "") +
                                 (views?.capture?.decodeFailure?.let { " · $it; Hex view" } ?: "")
                    tab.responseSelected = true
                    ownerState.owner?.get()?.let { activity ->
                        if (!activity.isDestroyed) {
                            if (activity.currentTab === tab) activity.bindRepeaterTab(refreshEditor = false) else activity.renderRepeaterTabs()
                        }
                    }
                } else prepared?.getOrNull()?.capture?.release()
            }
        }.apply { isDaemon = true; start() }
    }

    private fun setRepeaterState(value: String, color: Int) {
        repeaterResponseStatus?.apply { text = value; setTextColor(color) }
        updateRepeaterSendPill()
    }

    private fun updateRepeaterSendPill() {
        sendButton?.apply {
            text = if (repeaterCall == null) "Send" else "Cancel"
            isEnabled = repeaterCall?.isCancelled != true
            contentDescription = if (repeaterCall == null) "Send request" else if (isEnabled) "Cancel request" else "Cancellation requested"
            liquid.styleRepeaterPill(this, if (repeaterCall == null) "send" else "cancel")
        }
    }

    /** UI-only reset releases the previous bitmap/capture without changing request state. */
    private fun clearResponseViews() {
        repeaterViewer?.cancel()
        repeaterRenderImage?.setImageDrawable(null)
        repeaterRenderText?.text = "No response yet"
        repeaterResponseViews?.capture?.release()
        repeaterResponseViews = null
        currentTab.metrics = null
        selectResponseMode(ResponseMode.PRETTY)
    }

    /** Local cache switch schedules bounded worker projections; requests and transport stay idle. */
    private fun selectResponseMode(mode: ResponseMode) {
        val views = repeaterResponseViews
        val wasMetrics = currentTab.showMetrics
        if (repeaterResponseMode == mode && repeaterDisplayedViews === views && !wasMetrics) return
        currentTab.showMetrics = false
        repeaterResponseMode = mode
        repeaterDisplayedViews = views
        repeaterViewer?.cancel()
        repeaterMetricsTab?.let { liquid.selectResponseModeTab(it, false) }
        repeaterMetricsScroll?.visibility = View.GONE
        repeaterResponseTabs.forEach { (key, view) -> liquid.selectResponseModeTab(view, key == mode) }
        val render = mode == ResponseMode.RENDER && views?.capture?.largePayload != true
        repeaterTextScroll?.visibility = if (render) View.GONE else View.VISIBLE
        repeaterRenderScroll?.visibility = if (render) View.VISIBLE else View.GONE
        if (views == null) {
            repeaterRenderImage?.visibility = View.GONE
            repeaterRenderHex?.visibility = View.GONE
            return
        }
        if (!render) {
            val tab = currentTab
            repeaterViewer?.start({ repeaterSource(views, mode) }, hex = mode == ResponseMode.HEX,
                utf8 = if (mode == ResponseMode.PRETTY && !views.capture.largePayload) true else null,
                valid = { currentTab === tab && tab.views === views && tab.mode == mode })
            return
        }
        repeaterRenderImage?.apply {
            setImageBitmap(views.decodedBitmap)
            visibility = if (views.decodedBitmap != null) View.VISIBLE else View.GONE
            contentDescription = views.imageContentDescription
        }
        repeaterRenderText?.text = views.renderSpannable
        repeaterRenderHex?.visibility = if (views.showHexAction) View.VISIBLE else View.GONE
    }

    /** Projection creation and bounded spool reads run only on the existing tool worker. */
    private fun repeaterSource(views: ResponseViews, mode: ResponseMode): WorkbenchTools.ChunkSource {
        val spool = checkNotNull(views.capture.spool)
        if (mode != ResponseMode.PRETTY) return spool
        if (views.capture.largePayload) {
            if (!RepeaterClient.hasSupportedContentEncoding(spool.headers)) return spool
            val compressed = spool.readPrefix(spool.headers.length, WorkbenchTools.MAX_TEXT)
            val decoded = RepeaterClient.captureLargePrefix(spool.headers, compressed, spool.length)
            return if (decoded?.textBody != null && decoded.decodedBodyBytes != null)
                WorkbenchTools.TextSource(decoded.prettyText) else spool
        }
        val response = RepeaterClient.capture(spool.readBounded(WorkbenchTools.SMART_DECODE_BYTES).toString(Charsets.ISO_8859_1))
        return WorkbenchTools.TextSource(response.prettyText)
    }

    /** Reject pathological source sizes, then bound rounded-up decoded pixels to 1M. */
    private fun responseImageSampleSize(width: Int, height: Int): Int? {
        if (width !in 1..32768 || height !in 1..32768 || width.toLong() * height > 64L * 1024 * 1024) return null
        var sample = 1
        while ((width.toLong() + sample - 1) / sample > 2048 || (height.toLong() + sample - 1) / sample > 2048 ||
            ((width.toLong() + sample - 1) / sample) * ((height.toLong() + sample - 1) / sample) > 1024L * 1024) sample *= 2
        return sample
    }

    private fun responseHasImageMagic(bytes: ByteArray): Boolean {
        fun matches(offset: Int, vararg signature: Int): Boolean = bytes.size >= offset + signature.size &&
            signature.indices.all { (bytes[offset + it].toInt() and 255) == signature[it] }
        return matches(0, 137, 80, 78, 71, 13, 10, 26, 10) || matches(0, 255, 216, 255) ||
            matches(0, 71, 73, 70, 56, 55, 97) || matches(0, 71, 73, 70, 56, 57, 97) ||
            matches(0, 66, 77) || matches(0, 0, 0, 1, 0) ||
            matches(0, 82, 73, 70, 70) && matches(8, 87, 69, 66, 80)
    }

    private fun responseSpanEnd(value: String): Int {
        var end = minOf(value.length, 16 * 1024)
        if (end in 1 until value.length && value[end - 1].isHighSurrogate() && value[end].isLowSurrogate()) end--
        return end
    }

    /** One bounded worker page per gesture; generation and owner checks protect every callback. */
    private inner class ChunkViewer(private val output: TextView, private val range: TextView?, private val container: ScrollView) : HistoryUiController.DetailViewer {
        private var generation = 0
        private var pending = false
        private var source: WorkbenchTools.ChunkSource? = null
        private var factory: (() -> WorkbenchTools.ChunkSource)? = null
        private var window = WorkbenchTools.RenderWindow()
        private var isHex = false
        private var isUtf8: Boolean? = null
        private var valid: () -> Boolean = { false }
        private val next = Runnable { loadNext() }

        init {
            container.isNestedScrollingEnabled = true
            container.setOnTouchListener { view, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN &&
                    (view.canScrollVertically(1) || view.canScrollVertically(-1)))
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                if (event.actionMasked == android.view.MotionEvent.ACTION_UP || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL)
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                false
            }
        }

        override fun cancel() {
            generation++; pending = false; source = null; factory = null; valid = { false }
            window = WorkbenchTools.RenderWindow()
            main.removeCallbacks(next)
            container.setOnScrollChangeListener(null as View.OnScrollChangeListener?)
            range?.setOnClickListener(null); range?.text = ""
        }

        override fun start(create: () -> WorkbenchTools.ChunkSource, hex: Boolean, utf8: Boolean?, valid: () -> Boolean) {
            cancel(); factory = create; isHex = hex; isUtf8 = utf8; this.valid = valid
            output.text = "Loading 64 KiB…"
            container.scrollTo(0, 0)
            container.setOnScrollChangeListener { _: View, _: Int, y: Int, _: Int, oldY: Int ->
                if (y > oldY && y + container.height >= (container.getChildAt(0)?.height ?: 0) - dp(160)) {
                    main.removeCallbacks(next); main.postDelayed(next, 100)
                }
            }
            // Also supports short/no-line payloads and accessibility without a scroll gesture.
            range?.setOnClickListener { main.removeCallbacks(next); main.postDelayed(next, 100) }
            loadNext()
        }

        private fun loadNext() {
            if (pending || !sessionAlive.get() || !valid()) return
            val previous = source
            if (previous != null && window.end >= previous.length) return
            val token = generation
            val create = factory ?: return
            val pageWindow = window
            val offset = pageWindow.end
            val hex = isHex; val utf8 = isUtf8
            pending = true
            try { toolWorker.execute {
                val result = runCatching {
                    val data = previous ?: create()
                    val oldStart = pageWindow.start
                    val rendered = pageWindow.append(WorkbenchTools.page(data, offset, hex, utf8 ?: data.utf8))
                    val prefix = android.text.SpannableString(rendered.substring(0, responseSpanEnd(rendered)))
                    if (!hex) liquid.highlightHttp(prefix)
                    val complete = android.text.SpannableString(rendered)
                    prefix.getSpans(0, prefix.length, Any::class.java).forEach {
                        complete.setSpan(it, prefix.getSpanStart(it), prefix.getSpanEnd(it), prefix.getSpanFlags(it))
                    }
                    Triple(data, android.text.SpannedString(complete), oldStart != pageWindow.start)
                }
                main.post {
                    if (generation != token) return@post
                    pending = false
                    if (!sessionAlive.get() || !valid()) return@post
                    result.onSuccess { (data, rendered, evicted) ->
                        source = data
                        output.text = rendered
                        range?.text = WorkbenchTools.rangeNotice(pageWindow.start, pageWindow.end, data.length)
                        if (evicted) container.scrollTo(0, 0)
                    }.onFailure { error ->
                        val message = error.message ?: "Body unavailable"
                        if (range == null) output.text = message else range.text = message
                    }
                }
            } } catch (_: java.util.concurrent.RejectedExecutionException) {
                pending = false
                val message = "Viewer busy · try again"
                if (range == null) output.text = message else range.text = message
            }
        }
    }

    /** Runs only inside the send worker. Bounds check precedes any bitmap allocation. */
    private fun prepareResponseViews(response: RepeaterClient.Response): ResponseViews {
        val entity = response.decodedBodyBytes
        val imageCandidate = entity != null && ((response.contentType.startsWith("image/") && response.contentType != "image/svg+xml") || responseHasImageMagic(entity))
        val bytes = if (imageCandidate) response.imageBytes() else null
        var bitmap: android.graphics.Bitmap? = null
        var width = 0
        var height = 0
        var imageNote = ""
        if (bytes != null && bytes.isNotEmpty() && !response.truncated) {
            try {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                width = bounds.outWidth
                height = bounds.outHeight
                // At most 64M source pixels/32K per axis; sample to <=2048 per axis and 1M pixels.
                if (width > 0 && height > 0) {
                    val sample = responseImageSampleSize(width, height)
                    if (sample != null) {
                        val options = android.graphics.BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                            inScaled = false
                        }
                        bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                        if (sample > 1 && bitmap != null) imageNote = "\nPreview downsampled ${sample}× for memory safety."
                    } else imageNote = "\nImage dimensions exceed safe preview limits."
                }
            } catch (_: OutOfMemoryError) { imageNote = "\nImage preview exceeds available memory." }
            catch (_: RuntimeException) { imageNote = "\nImage could not be decoded safely." }
        }
        if (bitmap == null && imageNote.isEmpty() && response.contentType.startsWith("image/") && response.isBinary)
            imageNote = if (response.truncated) "\nIncomplete image capture." else "\nImage is invalid or unsupported by the native decoder."
        // Html.fromHtml is static native text only: no WebView, remote images, scripts or links.
        val preview = response.textBody?.takeIf { !response.largePayload }?.let { body ->
            var end = minOf(body.length, RepeaterClient.MAX_DISPLAY - 128)
            if (end in 1 until body.length && body[end - 1].isHighSurrogate() && body[end].isLowSurrogate()) end--
            val source = body.substring(0, end)
            val text = if (response.contentType in setOf("text/html", "application/xhtml+xml", "image/svg+xml")) {
                val staticHtml = RepeaterClient.staticHtml(source)
                runCatching { android.text.SpannableStringBuilder(android.text.Html.fromHtml(staticHtml,
                    android.text.Html.FROM_HTML_MODE_LEGACY, android.text.Html.ImageGetter { null }, null)).apply {
                    // Keep only native emphasis; drop URL/image/color/size/custom spans entirely.
                    getSpans(0, length, Any::class.java).forEach { if (it !is android.text.style.StyleSpan) removeSpan(it) }
                } }.getOrElse { android.text.SpannableStringBuilder(source) }
            } else android.text.SpannableStringBuilder(source)
            if (end < body.length) text.append("\n[Static preview truncated at 262,144 UTF-16 code units]")
            if (response.truncated) text.append("\n[Response capture truncated]")
            text
        }
        val renderLabel = when {
            bitmap != null -> android.text.SpannedString("$width × $height px · " +
                "${java.text.NumberFormat.getIntegerInstance(java.util.Locale.US).format(entity?.size ?: 0)} B" + imageNote)
            preview != null -> android.text.SpannedString(preview)
            else -> android.text.SpannedString((response.decodeFailure?.let { "$it — switch to Hex" }
                ?: "Binary payload cannot be rendered visually — switch to Hex") + imageNote)
        }
        val imageDescription = if (bitmap != null) "Captured response image, $width by $height pixels" else ""
        val defaultMode = when {
            response.largePayload -> ResponseMode.PRETTY
            bitmap != null -> ResponseMode.RENDER
            response.isBinary -> ResponseMode.HEX
            else -> ResponseMode.PRETTY
        }
        return ResponseViews(response.metadataOnly(), renderLabel,
            bitmap, imageDescription, bitmap == null && preview == null, defaultMode)
    }

    /** Read response-head metadata only, never interpret a status-like line in a body. */
    private fun responseHeadline(raw: String): String {
        var offset = 0
        repeat(9) {
            val end = raw.indexOf("\r\n", offset)
            if (end < 0) return "Response received"
            val status = raw.substring(offset, end)
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: return "Response received"
            if (code !in 100..199 || code == 101) return status
            val headEnd = raw.indexOf("\r\n\r\n", offset)
            if (headEnd < 0) return status
            offset = headEnd + 4
        }
        return "Response received"
    }

    /** Metrics is a separate read-only response view; selecting it never sends or decodes bytes. */
    private fun selectMetricsTab() {
        currentTab.showMetrics = true
        repeaterViewer?.cancel()
        repeaterResponseTabs.forEach { (_, view) -> liquid.selectResponseModeTab(view, false) }
        repeaterMetricsTab?.let { liquid.selectResponseModeTab(it, true) }
        repeaterTextScroll?.visibility = View.GONE
        repeaterRenderScroll?.visibility = View.GONE
        repeaterMetricsScroll?.visibility = View.VISIBLE
        renderRepeaterMetrics()
    }

    private fun renderRepeaterMetrics() {
        val content = repeaterMetricsContent ?: return
        content.removeAllViews()
        val tab = currentTab
        val metrics = tab.metrics
        if (metrics == null) {
            val failed = tab.message.startsWith("Request failed") ||
                tab.status.contains("failure", ignoreCase = true) ||
                tab.status.contains("failed", ignoreCase = true)
            if (failed) {
                content.addView(text("Request failed — no completed metrics", 13, colors().error, true).apply {
                    contentDescription = "Request failed, no completed metrics"
                }, layout())
                if (tab.message.isNotBlank()) content.addView(text(tab.message, 12, colors().secondary).apply {
                    setTextIsSelectable(true)
                }, layout(top = 6))
            } else {
                content.addView(text("Send a request to see Timing, Size and TLS metrics", 13, colors().muted).apply {
                    contentDescription = "Repeater metrics empty"
                }, layout())
            }
            return
        }
        val p = colors()
        val green = p.success
        content.addView(metricSectionHeader("TIMING", formatMetricDuration(metrics.totalNanos)), layout())
        var elapsed = 0L
        fun phase(label: String, nanos: Long?) {
            val start = elapsed
            content.addView(metricTimingRow(label, nanos, start, metrics.totalNanos, green), layout(top = 6))
            if (nanos != null) elapsed += nanos.coerceAtLeast(0L)
        }
        phase("DNS", metrics.dnsNanos)
        phase("Socket", metrics.socketNanos)
        phase("SSL", metrics.sslNanos)
        phase("Upload", metrics.uploadNanos)
        phase("Response", metrics.responseNanos)
        phase("Download", metrics.downloadNanos)
        phase("Others", metrics.othersNanos)

        val uploadHeader = metrics.uploadHeaderBytes
        val downloadHeader = metrics.downloadHeaderBytes
        val downloadWire = metrics.downloadBodyWireBytes
        val uploadTotal = uploadHeader?.let { it + metrics.uploadBodyBytes }
        val downloadTotal = if (downloadHeader != null && downloadWire != null) downloadHeader + downloadWire else null
        val totalWire = if (uploadHeader != null && downloadTotal != null) uploadHeader + metrics.uploadBodyBytes + downloadTotal else null
        content.addView(metricSectionHeader("SIZE", totalWire?.let { formatMetricBytes(it) } ?: "N/A", totalWire != null),
            layout(top = 18))
        content.addView(metricValueRow("Upload",
            uploadTotal?.let { formatMetricBytes(it) } ?: (formatMetricBytes(metrics.uploadBodyBytes) + " (body only)")),
            layout(top = 6))
        content.addView(metricValueRow("Header", uploadHeader?.let { formatMetricBytes(it) } ?: "N/A"), layout(top = 2))
        val uploadBodyLabel = if (metrics.uploadBodyBytesWireExact) "Body" else "Body (payload)"
        content.addView(metricValueRow(uploadBodyLabel, formatMetricBytes(metrics.uploadBodyBytes)), layout(top = 2))
        content.addView(metricValueRow("Download", downloadTotal?.let { formatMetricBytes(it) } ?: "N/A"), layout(top = 8))
        val downloadHeaderLabel = if (downloadHeader != null && !metrics.downloadHeaderBytesWireExact) "Header (projected)" else "Header"
        content.addView(metricValueRow(downloadHeaderLabel, downloadHeader?.let { formatMetricBytes(it) } ?: "N/A"), layout(top = 2))
        val decoded = metrics.downloadBodyDecodedBytes
        val chunked = metrics.downloadBodyWireBytesIncludeChunkFraming
        val (downloadBodyLabel, downloadBodyValue) = when {
            decoded != null -> "Body" to formatMetricBytes(decoded)
            downloadWire != null && chunked -> "Body (wire incl. chunk framing)" to formatMetricBytes(downloadWire)
            downloadWire != null && !metrics.downloadCompressed && !metrics.downloadBodyWireBytesWireExact ->
                "Body (payload)" to formatMetricBytes(downloadWire)
            downloadWire != null && !metrics.downloadCompressed -> "Body" to formatMetricBytes(downloadWire)
            else -> "Body" to "N/A"
        }
        content.addView(metricValueRow(downloadBodyLabel, downloadBodyValue), layout(top = 2))
        if (decoded != null && downloadWire != null && !metrics.downloadCompressed && chunked) {
            content.addView(metricValueRow("Body (wire incl. chunk framing)", formatMetricBytes(downloadWire)), layout(top = 2))
        }
        if (metrics.downloadCompressed && downloadWire != null) {
            content.addView(metricValueRow("Body (Compressed)", formatMetricBytes(downloadWire)), layout(top = 2))
        }
        if (chunked) {
            content.addView(text("Download wire size includes HTTP chunk framing.", 11, p.muted), layout(top = 4))
        }
        if (metrics.downloadTruncated) {
            content.addView(text("(Truncated) Download capture stopped at the response cap; body sizes are captured bytes.",
                11, 0xFFE6B65C.toInt()), layout(top = 4))
        }

        content.addView(metricSectionHeader("CONNECTION & TLS"), layout(top = 18))
        val remote = metrics.remoteIp?.let { ip ->
            val port = metrics.remotePort
            if (port == null) ip else if (':' in ip && !ip.startsWith("[")) "[$ip]:$port" else "$ip:$port"
        } ?: "N/A"
        content.addView(metricValueRow("Protocol", metrics.protocol, selectable = true), layout(top = 6))
        content.addView(metricValueRow("Remote", remote, selectable = true), layout(top = 2))
        content.addView(metricValueRow("TLS", metrics.tlsVersion ?: "N/A"), layout(top = 2))
        content.addView(metricValueRow("Cipher", metrics.cipherSuite ?: "N/A", selectable = true), layout(top = 2))
        content.addView(metricValueRow("ALPN", metrics.alpn ?: "N/A", selectable = true), layout(top = 2))
        content.addView(metricValueRow("Connection", if (metrics.reusedConnection) "Reused" else "New socket",
            selectable = true), layout(top = 2))
        metrics.fallbackNote?.let { note ->
            content.addView(text(note, 11, p.muted), layout(top = 6))
        }
        metrics.routingWarning?.let { warning ->
            content.addView(text(warning, 12, 0xFFE6B65C.toInt()).apply {
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = round(0x2EE6B65C.toInt(), 8, 0x99E6B65C.toInt())
                contentDescription = "Routing warning"
            }, layout(top = 10))
        }
    }

    private fun metricSectionHeader(title: String, total: String? = null, totalKnown: Boolean = true): LinearLayout {
        val row = liquid.row()
        row.addView(text(title, 11, colors().accent, true).apply {
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = .08f
        }, LinearLayout.LayoutParams(0, CONTENT, 1f))
        if (total != null) row.addView(text(total, 12, if (totalKnown) colors().success else colors().muted, true).apply {
            gravity = Gravity.END
        }, LinearLayout.LayoutParams(CONTENT, CONTENT))
        return row
    }

    private fun metricValueRow(label: String, value: String, selectable: Boolean = false): LinearLayout {
        val row = liquid.row()
        row.addView(text(label, 12, colors().secondary), LinearLayout.LayoutParams(0, CONTENT, 1f))
        row.addView(text(value, 12, if (value == "N/A") colors().muted else colors().foreground).apply {
            gravity = Gravity.END
            if (selectable) setTextIsSelectable(true)
        }, LinearLayout.LayoutParams(CONTENT, CONTENT))
        row.minimumHeight = dp(28)
        return row
    }

    private fun metricTimingRow(label: String, nanos: Long?, phaseStart: Long, totalNanos: Long,
                                green: Int): LinearLayout {
        val row = liquid.row()
        row.addView(text(label, 12, colors().secondary), LinearLayout.LayoutParams(dp(68), CONTENT))
        val track = FrameLayout(this).apply { background = round(colors().backgroundSecondary, 4) }
        val guideWidth = dp(1).coerceAtLeast(1)
        track.addView(View(this).apply { setBackgroundColor(colors().stroke) },
            FrameLayout.LayoutParams(guideWidth, MATCH, Gravity.START))
        track.addView(View(this).apply { setBackgroundColor(colors().stroke) },
            FrameLayout.LayoutParams(guideWidth, MATCH, Gravity.END))
        if (nanos != null) {
            val bar = View(this).apply { background = round(green, 3) }
            track.addView(bar, FrameLayout.LayoutParams(0, MATCH).apply { gravity = Gravity.START })
            fun place() {
                val trackWidth = track.width
                if (trackWidth <= 0) return
                val total = totalNanos.coerceAtLeast(1L)
                val rawStart = ((phaseStart.coerceAtLeast(0L).toDouble() / total.toDouble()) * trackWidth).toInt()
                val rawWidth = ((nanos.coerceAtLeast(1L).toDouble() / total.toDouble()) * trackWidth).toInt()
                val sliver = minOf(dp(2).coerceAtLeast(1), trackWidth)
                val barWidth = maxOf(rawWidth, sliver).coerceAtMost(trackWidth).coerceAtLeast(1)
                val barStart = rawStart.coerceIn(0, (trackWidth - barWidth).coerceAtLeast(0))
                val params = bar.layoutParams as FrameLayout.LayoutParams
                params.leftMargin = barStart
                params.width = barWidth
                bar.layoutParams = params
            }
            track.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
            track.post { place() }
        }
        row.addView(track, LinearLayout.LayoutParams(0, dp(10), 1f).apply { marginStart = dp(8); marginEnd = dp(8) })
        val value = if (nanos == null) "N/A" else formatMetricDuration(nanos)
        row.addView(text(value, 12, if (nanos == null) colors().muted else colors().foreground).apply {
            gravity = Gravity.END
        }, LinearLayout.LayoutParams(dp(78), CONTENT))
        row.minimumHeight = dp(28)
        return row
    }

    private fun formatMetricDuration(nanos: Long): String {
        val clamped = nanos.coerceAtLeast(0L)
        return when {
            clamped < 10_000L -> "< 1 ms"
            clamped < 10_000_000L -> String.format(java.util.Locale.US, "%.2f ms", clamped / 1_000_000.0)
            clamped < 1_000_000_000L -> (clamped / 1_000_000L).toString() + " ms"
            else -> String.format(java.util.Locale.US, "%.2f s", clamped / 1_000_000_000.0)
        }
    }

    private fun formatMetricBytes(bytes: Long): String {
        val clamped = bytes.coerceAtLeast(0L)
        return when {
            clamped < 1024L -> clamped.toString() + " B"
            clamped < 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f KB", clamped / 1024.0)
            clamped < 1024L * 1024L * 1024L -> String.format(java.util.Locale.US, "%.2f MB", clamped / (1024.0 * 1024.0))
            else -> String.format(java.util.Locale.US, "%.2f GB", clamped / (1024.0 * 1024.0 * 1024.0))
        }
    }

    // Workbench dialogs/actions. All actions are explicit and local except Intruder Start.
    private fun toast(value: String) = Toast.makeText(this, value, Toast.LENGTH_LONG).show()

    private fun copyToolText(label: String, value: String) {
        if (value.length > 256 * 1024) { toast("Clipboard limit: 256 Ki characters. Select a smaller input."); return }
        val clip = android.content.ClipData.newPlainText(label, value)
        clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        runCatching { (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(clip) }
            .onSuccess { toast("$label copied. Capture data may contain secrets.") }.onFailure { toast("Clipboard unavailable or content too large.") }
    }

    private fun selectedRequestText(): String {
        val editor = repeaterEditor ?: return ""
        val a = minOf(editor.selectionStart, editor.selectionEnd).coerceAtLeast(0)
        val b = maxOf(editor.selectionStart, editor.selectionEnd).coerceAtMost(editor.length())
        return if (b > a) editor.text.substring(a, b) else editor.text.toString()
    }

    private fun toolSeed(value: String): String {
        if (value.length > WorkbenchTools.MAX_TEXT) toast("Tool input limited to the first 256 Ki characters; source is unchanged.")
        return value.take(WorkbenchTools.MAX_TEXT)
    }

    private fun showWorkbenchDialog(title: String, content: LinearLayout, dismissed: () -> Unit = {}): AlertDialog {
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(scroll(content)).setNegativeButton("Close", null).create()
        toolDialogs.add(dialog)
        dialog.setOnDismissListener {
            toolJobs.remove(dialog)?.cancel(true)
            toolDialogs.remove(dialog); dismissed()
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(liquid.glass(dp(22).toFloat()))
            setLayout(MATCH, (resources.displayMetrics.heightPixels * .9f).toInt())
            @Suppress("DEPRECATION")
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        return dialog
    }

    private fun <T> toolTask(dialog: AlertDialog, status: TextView, work: () -> T, discard: (T) -> Unit = {}, done: (T) -> Unit) {
        if (dialog in toolJobs) { toast("Tool is working; wait for this operation."); return }
        status.text = "Working locally…"
        try {
            toolJobs[dialog] = toolWorker.submit {
                val result = runCatching(work)
                main.post {
                    toolJobs.remove(dialog)
                    if (!sessionAlive.get() || !dialog.isShowing) { result.getOrNull()?.let(discard); return@post }
                    result.onSuccess { status.text = "Done · no request sent"; done(it) }
                        .onFailure { status.text = it.message ?: "Invalid input" }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { status.text = "Tool queue is busy; try again." }
    }

    private fun showExportMenu(raw: String, scheme: String) {
        AlertDialog.Builder(this).setTitle("Export / Copy · contains secrets")
            .setItems(arrayOf("Copy as cURL", "Copy as Python")) { _, which ->
                try { toolWorker.execute {
                    val result = runCatching { if (which == 0) HttpMessageEditor.copyAsCurl(raw, scheme) else HttpMessageEditor.copyAsPython(raw, scheme) }
                    main.post { if (sessionAlive.get()) result
                        .onSuccess { copyToolText(if (which == 0) "cURL" else "Python", it) }
                        .onFailure { toast(it.message ?: "Cannot export this request.") }
                    }
                } } catch (_: java.util.concurrent.RejectedExecutionException) { toast("Tool queue is busy; try again.") }
            }.show()
    }

    private fun currentCompareSlot(responseText: String = currentTab.message): CompareSlot {
        val capture = repeaterResponseViews?.capture
        return CompareSlot("Repeater ${currentTab.id}", toolSeed(repeaterEditor?.text?.toString().orEmpty()),
            toolSeed(responseText), capture?.capturedSize ?: 0,
            capture?.let { responseHeadline(it.rawHeaders).split(' ').getOrNull(1)?.toIntOrNull() } ?: 0, repeaterEditor?.length() ?: 0)
    }

    private fun withRepeaterResponseText(action: (String) -> Unit) {
        val tab = currentTab
        val views = tab.views ?: return
        try { toolWorker.execute {
            val result = runCatching {
                val spool = checkNotNull(views.capture.spool)
                if (views.capture.largePayload) spool.readBounded(WorkbenchTools.MAX_TEXT).toString(Charsets.ISO_8859_1)
                else RepeaterClient.capture(spool.readBounded(WorkbenchTools.SMART_DECODE_BYTES).toString(Charsets.ISO_8859_1))
                    .displayText.take(WorkbenchTools.MAX_TEXT)
            }
            main.post { if (sessionAlive.get() && currentTab === tab && tab.views === views) {
                result.onSuccess(action).onFailure { toast("Response cache unavailable") }
            } }
        } } catch (_: java.util.concurrent.RejectedExecutionException) { toast("Tool queue is busy; try again.") }
    }

    private fun chooseCompareSlot(slot: CompareSlot) {
        AlertDialog.Builder(this).setTitle("Send to Comparer")
            .setItems(arrayOf("Slot A", "Slot B")) { _, which ->
                if (which == 0) workbench.slotA = slot else workbench.slotB = slot
                toast("${slot.label} → Slot ${if (which == 0) "A" else "B"}")
                showComparer()
            }.show()
    }

    private fun showRequestTools() {
        AlertDialog.Builder(this).setTitle("Request tools")
            .setItems(arrayOf("Send to Decoder", "Send to Comparer", "Comparer", "Send to Intruder")) { _, which ->
                when (which) {
                    0 -> showDecoder(selectedRequestText())
                    1 -> if (currentTab.views == null) chooseCompareSlot(currentCompareSlot()) else withRepeaterResponseText { chooseCompareSlot(currentCompareSlot(it)) }
                    2 -> showComparer()
                    3 -> showIntruder(repeaterEditor?.text?.toString().orEmpty(), repeaterScheme)
                }
            }.show()
    }

    private fun showResponseTools() {
        val card = liquid.column().apply {
            background = liquid.shape(0xFF0F141D.toInt(), 14, 0xFF232B38.toInt())
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        val header = liquid.row()
        header.addView(liquid.text("REPEATER WORKBENCH", 10, 0xFFD6B56D.toInt(), true).apply {
            typeface = Typeface.DEFAULT_BOLD
            background = liquid.shape(0xFF181E29.toInt(), 6, 0xFF2D3542.toInt())
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }, LinearLayout.LayoutParams(CONTENT, CONTENT))
        header.addView(liquid.text("Response tools", 17, 0xFFF2F4F7.toInt(), true).apply {
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(10) })
        card.addView(header)

        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        fun option(label: String, click: () -> Unit) = liquid.row().apply {
            background = liquid.shape(0xFF141922.toInt(), 8, 0xFF2D3542.toInt())
            foreground = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33C5D0DC.toInt()), null,
                liquid.shape(Color.WHITE, 8))
            minimumHeight = dp(48)
            setPadding(dp(14), 0, dp(14), 0)
            isClickable = true
            isFocusable = true
            addView(liquid.text(label, 13, 0xFFF2F4F7.toInt(), true).apply {
                typeface = Typeface.DEFAULT_BOLD
            },
                LinearLayout.LayoutParams(0, CONTENT, 1f))
            addView(liquid.text(">", 18, 0xFFD6B56D.toInt(), true).apply {
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
            },
                LinearLayout.LayoutParams(dp(20), MATCH))
            setOnClickListener { click(); dialog.dismiss() }
        }
        card.addView(option("Send to Decoder") {
            withRepeaterResponseText { showDecoder(it) }
        }, layout(top = 14))
        card.addView(option("Send to Comparer") { withRepeaterResponseText { chooseCompareSlot(currentCompareSlot(it)) } },
            layout(top = 8))
        card.addView(option("Copy response") { withRepeaterResponseText { copyToolText("Response", it) } }, layout(top = 8))
        card.addView(option("Comparer") { showComparer() },
            layout(top = 8))

        card.addView(liquid.text("Cancel", 13, 0xFFC5D0DC.toInt(), true).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            background = android.graphics.drawable.InsetDrawable(
                liquid.shape(0xFF080A0E.toInt(), 8, 0xFF232B38.toInt()), 0, dp(7), 0, dp(7))
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(10) })

        toolDialogs.add(dialog)
        dialog.setOnDismissListener { toolDialogs.remove(dialog) }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout((resources.displayMetrics.widthPixels * .88f).toInt(), CONTENT)
        }
    }

    private fun showExchangeTools(exchange: ProxyExchange) {
        AlertDialog.Builder(this).setTitle("Exchange tools")
            .setItems(arrayOf("Export / Copy", "Send to Decoder", "Send to Comparer", "Send to Intruder")) { _, which ->
                val scheme = if (exchange.isHttps) "https" else "http"
                when (which) {
                    0 -> showExportMenu(exchange.request, scheme)
                    1 -> AlertDialog.Builder(this).setTitle("Send to Decoder").setItems(arrayOf("Request", "Response")) { _, part ->
                        showDecoder(if (part == 0) exchange.request else exchange.responseHeaders + exchange.responseBody.toString(Charsets.UTF_8))
                    }.show()
                    2 -> chooseCompareSlot(CompareSlot("History ${exchange.id}", toolSeed(exchange.request),
                        toolSeed(exchange.responseHeaders + exchange.responseBody.toString(Charsets.UTF_8)),
                        exchange.responseHeaders.length + exchange.responseBody.size, exchange.status, exchange.request.length))
                    3 -> showIntruder(exchange.request, scheme)
                }
            }.show()
    }

    private fun showDecoder(seed: String = "") {
        val content = liquid.column().apply { setPadding(dp(16), dp(4), dp(16), dp(12)) }
        val input = liquid.workbenchField("Decoder input (UTF-8 text)", toolSeed(seed))
        val output = liquid.workbenchField("Decoder output").apply { keyListener = null; setTextIsSelectable(true) }
        val outputRange = text("", 11, colors().secondary)
        val outputScroll = ScrollView(this).apply { addView(output, FrameLayout.LayoutParams(MATCH, CONTENT)) }
        val outputViewer = ChunkViewer(output, outputRange, outputScroll)
        var outputSpool: dev.t4xsuite.proxy.RepeaterBodySpool? = null
        var outputGeneration = 0
        val status = text("Gzip uses Base64 wire input/output. No networking or signature verification.", 12, colors().secondary)
        val jwtPanel = liquid.column().apply { visibility = View.GONE }
        val header = liquid.workbenchField("JWT Header").apply { keyListener = null }
        val payload = liquid.workbenchField("JWT Payload · editable JSON claims")
        val expiry = text("Signature NOT verified", 12, colors().gold)
        var codec = WorkbenchTools.Codec.BASE64
        lateinit var dialog: AlertDialog
        content.addView(input, layout())
        lateinit var codecs: List<TextView>
        codecs = WorkbenchTools.Codec.entries.map { item -> liquid.cardTextButton(item.label, workbench = true) {
            codec = item; status.text = "${item.label} selected · UTF-8 text${if (item == WorkbenchTools.Codec.GZIP) " / Base64 compressed bytes" else ""}"
            codecs.forEachIndexed { index, button -> liquid.styleCardTextButton(button, selected = WorkbenchTools.Codec.entries[index] == item, workbench = true) }
        }.also { liquid.styleCardTextButton(it, selected = item == codec, workbench = true) } }
        content.addView(liquid.workbenchStrip(*codecs.toTypedArray()), layout(top = 6))
        fun convert(encode: Boolean) {
            if (dialog in toolJobs) { toast("Tool is working; wait for this operation."); return }
            val value = input.text.toString(); val selected = codec
            val token = ++outputGeneration
            outputViewer.cancel(); outputSpool?.close(); outputSpool = null
            toolTask(dialog, status, {
                spoolToolOutput(WorkbenchTools.convert(value, selected, encode))
            }, discard = { it.close() }) { spool ->
                if (outputGeneration != token) spool.close() else {
                    outputSpool = spool
                    outputViewer.start({ spool }, utf8 = true, valid = { dialog.isShowing && outputGeneration == token })
                }
            }
        }
        content.addView(liquid.workbenchStrip(liquid.cardTextButton("Encode", workbench = true) { convert(true) }, liquid.cardTextButton("Decode", workbench = true) { convert(false) },
            liquid.cardTextButton("Copy output", workbench = true) {
                val spool = outputSpool ?: return@cardTextButton
                toolTask(dialog, status, { spool.readBounded(4 * WorkbenchTools.MAX_TEXT).toString(Charsets.UTF_8).take(WorkbenchTools.MAX_TEXT) }) {
                    copyToolText("Decoder output", it)
                }
            }), layout(top = 6))
        content.addView(status, layout(top = 6)); content.addView(outputRange, layout(top = 6))
        content.addView(outputScroll, LinearLayout.LayoutParams(MATCH, dp(240)))
        jwtPanel.addView(text("JWT Inspector · untrusted claims", 16, colors().gold), layout())
        jwtPanel.addView(expiry, layout(top = 6)); jwtPanel.addView(header, layout(top = 6)); jwtPanel.addView(payload, layout(top = 6))
        fun tamper(preserve: Boolean) {
            if (dialog in toolJobs) { toast("Tool is working; wait for this operation."); return }
            val token = input.text.toString(); val claims = payload.text.toString()
            val generation = ++outputGeneration
            toolTask(dialog, status, { spoolToolOutput(WorkbenchTools.tamperJwt(token, claims, preserve)) }, discard = { it.close() }) { spool ->
                if (outputGeneration != generation) { spool.close(); return@toolTask }
                outputViewer.cancel(); outputSpool?.close(); outputSpool = null
                outputSpool = spool
                outputViewer.start({ spool }, utf8 = true, valid = { dialog.isShowing && generation == outputGeneration })
                status.text = "Unsigned/tampered token · empty signature · no request sent"
            }
        }
        jwtPanel.addView(liquid.workbenchStrip(liquid.cardTextButton("Unsigned (alg: none)", workbench = true) { tamper(false) },
            liquid.cardTextButton("Keep header", workbench = true) { tamper(true) }), layout(top = 6))
        content.addView(jwtPanel, layout(top = 12))
        val inspect = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                val token = input.text.toString().trim()
                if (token.startsWith("eyJ") && token.count { it == '.' } == 2) {
                    if (dialog in toolJobs) { main.postDelayed(this, 120); return }
                    toolTask(dialog, status, { WorkbenchTools.inspectJwt(token) }) {
                        if (input.text.toString().trim() == token) {
                            header.setText(it.header); payload.setText(it.payload); expiry.text = it.expiration; jwtPanel.visibility = View.VISIBLE
                        }
                    }
                } else jwtPanel.visibility = View.GONE
            }
        }
        dialog = showWorkbenchDialog("Decoder / JWT", content) {
            main.removeCallbacks(inspect); outputGeneration++; outputViewer.cancel(); outputSpool?.close(); outputSpool = null
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { outputGeneration++; jwtPanel.visibility = View.GONE; main.removeCallbacks(inspect); main.postDelayed(inspect, 300) }
        })
        main.post(inspect)
    }

    private fun spoolToolOutput(value: String): dev.t4xsuite.proxy.RepeaterBodySpool {
        val spool = dev.t4xsuite.proxy.RepeaterBodySpool(java.io.File(cacheDir, "t4x_repeater_spool"))
        return try {
            val bytes = value.toByteArray(Charsets.UTF_8)
            var offset = 0
            while (offset < bytes.size) {
                val count = minOf(8192, bytes.size - offset)
                spool.write(bytes, offset, count); offset += count
            }
            spool.finish(); spool
        } catch (error: Throwable) { spool.close(); throw error }
    }

    private fun showComparer() {
        val content = liquid.column().apply { setPadding(dp(16), dp(4), dp(16), dp(12)) }
        val status = text("Choose two sources with Send to Comparer → Slot A / Slot B. Limit: 256 Ki characters / 2000 lines per slot.", 12, colors().secondary)
        val summary = text("A: ${workbench.slotA?.label ?: "empty"} · B: ${workbench.slotB?.label ?: "empty"}", 12, colors().gold)
        var response = true; var split = false
        lateinit var dialog: AlertDialog
        val left = text("", 13, colors().foreground).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }
        val right = text("", 13, colors().foreground).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true); visibility = View.GONE }
        val output = liquid.column()
        output.addView(left, LinearLayout.LayoutParams(MATCH, CONTENT))
        output.addView(right, LinearLayout.LayoutParams(MATCH, CONTENT))
        val part = liquid.cardTextButton("Response", workbench = true) { response = !response; summary.text = "${if (response) "Response" else "Request"} selected · tap Compare to refresh" }
        part.setOnClickListener {
            response = !response; part.text = if (response) "Response" else "Request"
            liquid.styleCardTextButton(part, selected = response, workbench = true)
        }
        val mode = liquid.cardTextButton("Line-by-line", workbench = true) {}
        mode.setOnClickListener {
            split = !split; mode.text = if (split) "Side-by-side" else "Line-by-line"
            liquid.styleCardTextButton(mode, selected = split, workbench = true)
        }
        liquid.styleCardTextButton(part, selected = response, workbench = true)
        liquid.styleCardTextButton(mode, selected = split, workbench = true)
        content.addView(liquid.workbenchStrip(part, mode, liquid.cardTextButton("Compare", primary = true, workbench = true) {
            val a = workbench.slotA; val b = workbench.slotB
            if (a == null || b == null) { toast("Fill Slot A and Slot B first."); return@cardTextButton }
            val compareResponse = response; val sideBySide = split
            val aText = if (compareResponse) a.response else a.request; val bText = if (compareResponse) b.response else b.request
            toolTask(dialog, status, {
                val lines = WorkbenchTools.diff(aText, bText)
                val l = liquid.diffText(lines.map { it.kind to if (sideBySide) it.left.orEmpty() else it.left ?: it.right.orEmpty() })
                val r = if (sideBySide) liquid.diffText(lines.map { it.kind to it.right.orEmpty() }) else android.text.SpannedString("")
                l to r
            }) { (aDiff, bDiff) ->
                val aSize = if (compareResponse) a.bytes else a.requestBytes
                val bSize = if (compareResponse) b.bytes else b.requestBytes
                summary.text = "${a.label} → ${b.label}\n${if (compareResponse) "Response" else "Request"}: $aSize → $bSize B (Δ ${bSize - aSize}) · status ${a.status} → ${b.status} (Δ ${b.status - a.status})\n− removed/changed · + added/changed; bounded text previews"
                output.orientation = if (sideBySide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                left.layoutParams = if (sideBySide) LinearLayout.LayoutParams(0, CONTENT, 1f) else LinearLayout.LayoutParams(MATCH, CONTENT)
                right.layoutParams = LinearLayout.LayoutParams(0, CONTENT, 1f)
                right.visibility = if (sideBySide) View.VISIBLE else View.GONE
                left.text = aDiff; right.text = bDiff
            }
        }), layout())
        content.addView(summary, layout(top = 8)); content.addView(status, layout(top = 6)); content.addView(output, layout(top = 12))
        dialog = showWorkbenchDialog("Comparer · local diff", content)
    }

    private fun showIntruder(raw: String, scheme: String, initialWordlist: String? = null) {
        if (intruderDialog?.isShowing == true) { toast("Close the current Intruder workspace first."); return }
        if (raw.isBlank() && initialWordlist == null) { toast("A replayable HTTP request is required."); return }
        val content = liquid.column().apply { setPadding(dp(16), dp(4), dp(16), dp(12)) }
        content.addView(text("Authorized targets only. Direct verified TLS; one request at a time, 500 maximum. The target origin/method cannot change. All marked positions receive the same payload.", 12, colors().gold), layout())
        val template = liquid.workbenchField("Request template · mark §value§", raw, 1081344)
        content.addView(template, layout(top = 8))
        content.addView(liquid.cardTextButton("Add § Marker", workbench = true) {
            val a = minOf(template.selectionStart, template.selectionEnd).coerceAtLeast(0)
            val b = maxOf(template.selectionStart, template.selectionEnd).coerceAtLeast(a)
            template.text.replace(a, b, "§${template.text.substring(a, b)}§")
        }, layout(top = 6))
        val from = liquid.workbenchField("From", "1", 20); val to = liquid.workbenchField("To", "10", 20); val step = liquid.workbenchField("Step", "1", 20)
        listOf(from, to, step).forEach { it.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED }
        val numbers = liquid.row().apply { listOf(from, to, step).forEach { addView(it, LinearLayout.LayoutParams(0, CONTENT, 1f)) } }
        val words = liquid.workbenchField("Wordlist · one payload per line", initialWordlist ?: "1\n2\n3")
        var wordMode = initialWordlist != null; var delay = 150L
        if (wordMode) numbers.visibility = View.GONE
        val wordPanel = liquid.column().apply { visibility = if (wordMode) View.VISIBLE else View.GONE; addView(words, layout()) }
        lateinit var dialog: AlertDialog
        val picker = liquid.cardTextButton("Load .txt wordlist", workbench = true) {
            if (intruderRun != null || wordlistReceiver != null) return@cardTextButton
            wordlistReceiver = { value -> if (dialog.isShowing && intruderRun == null) words.setText(value) }
            try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "text/plain" }, 6201) }
            catch (_: Exception) { wordlistReceiver = null; toast("No document picker is available.") }
        }
        wordPanel.addView(picker, layout(top = 6))
        val numberMode = liquid.cardTextButton("Number Range", workbench = true) { if (intruderRun == null) { wordMode = false; numbers.visibility = View.VISIBLE; wordPanel.visibility = View.GONE } }
        val listMode = liquid.cardTextButton("Wordlist", workbench = true) { if (intruderRun == null) { wordMode = true; numbers.visibility = View.GONE; wordPanel.visibility = View.VISIBLE } }
        val pacing = liquid.cardTextButton("Delay: 150 ms", workbench = true) {}
        fun bindIntruderChoices() {
            liquid.styleCardTextButton(numberMode, selected = !wordMode, workbench = true)
            liquid.styleCardTextButton(listMode, selected = wordMode, workbench = true)
            pacing.text = "Delay: $delay ms"
            liquid.styleCardTextButton(pacing, selected = delay == 150L, workbench = true)
        }
        numberMode.setOnClickListener { if (intruderRun == null) { wordMode = false; numbers.visibility = View.VISIBLE; wordPanel.visibility = View.GONE; bindIntruderChoices() } }
        listMode.setOnClickListener { if (intruderRun == null) { wordMode = true; numbers.visibility = View.GONE; wordPanel.visibility = View.VISIBLE; bindIntruderChoices() } }
        pacing.setOnClickListener { if (intruderRun == null) { delay = if (delay == 150L) 300L else 150L; bindIntruderChoices() } }
        bindIntruderChoices()
        content.addView(liquid.workbenchStrip(numberMode, listMode, pacing), layout(top = 6))
        content.addView(numbers, layout(top = 6)); content.addView(wordPanel, layout(top = 6))
        val status = text(if (initialWordlist != null) "Wordlist loaded · no requests sent" else "Ready · no requests sent", 12, colors().secondary).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val results = liquid.column()
        val start = liquid.cardTextButton("Start", primary = true, workbench = true) {}
        val stop = liquid.cardTextButton("Stop", danger = true, workbench = true) { intruderRun?.cancel(); status.text = "Stop requested · cancelling active socket" }.apply { isEnabled = false }
        start.setOnClickListener {
            if (intruderRun != null) return@setOnClickListener
            val payloads = runCatching { if (wordMode) RepeaterClient.wordPayloads(words.text.toString())
                else RepeaterClient.numberPayloads(from.text.toString().toLong(), to.text.toString().toLong(), step.text.toString().toLong()) }
                .getOrElse { status.text = it.message ?: "Invalid payloads"; return@setOnClickListener }
            val run = RepeaterClient.FuzzRun(template.text.toString(), payloads, scheme, delay)
            intruderRun = run; start.isEnabled = false; stop.isEnabled = true; picker.isEnabled = false
            results.removeAllViews(); results.addView(text("Payload | Status Code | Length (Bytes) | Time (ms)", 12, colors().gold), layout())
            status.text = "Validating ${payloads.size} requests before send…"
            var count = 0
            Thread {
                val finished = runCatching { run.execute { row -> main.post {
                    if (sessionAlive.get() && dialog.isShowing && intruderRun === run) {
                        count++; status.text = "$count / ${payloads.size} · ${if (row.error == null) "running" else "request failed"}"
                        results.addView(actionButton("${row.payload.take(60)} | ${row.status} | ${row.length}${if (row.truncated) "+" else ""} | ${row.elapsedMs}") {
                            val response = row.raw
                            if (response == null) toast(row.error ?: "Response evicted from the 32 MiB Intruder budget; metadata retained.")
                            else {
                                val view = liquid.column().apply { setPadding(dp(16), dp(8), dp(16), dp(12)) }
                                view.addView(text("${row.length} captured wire bytes · ${row.elapsedMs} ms${if (row.truncated) " · capture truncated at 2 MiB" else ""}", 12, colors().gold), layout())
                                view.addView(text(response, 13, colors().foreground).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }, layout(top = 8))
                                showWorkbenchDialog("Intruder response · ${row.status}", view)
                            }
                        }, layout(top = 4))
                    }
                } } }
                main.post {
                    if (intruderRun === run) {
                        intruderRun = null
                        if (sessionAlive.get() && dialog.isShowing) {
                            start.isEnabled = true; stop.isEnabled = false; picker.isEnabled = true
                            status.text = if (run.isCancelled) "Stopped · $count results" else if (finished.isFailure) "Run failed: ${finished.exceptionOrNull()?.message}" else "Completed · $count results"
                        }
                    }
                }
            }.apply { name = "t4xsuite-intruder"; isDaemon = true; start() }
        }
        content.addView(liquid.workbenchStrip(start, stop), layout(top = 8)); content.addView(status, layout(top = 6)); content.addView(results, layout(top = 10))
        dialog = showWorkbenchDialog("Intruder Lite", content) {
            intruderRun?.cancel(); intruderRun = null; wordlistReceiver = null; intruderDialog = null
        }
        intruderDialog = dialog
    }

    private fun receiveWordlist(resultCode: Int, data: Intent?) {
        val receiver = wordlistReceiver ?: return
        wordlistReceiver = null
        val uri = data?.data
        if (resultCode != RESULT_OK || uri?.scheme != "content") return
        try {
            toolWorker.execute {
                val result = runCatching {
                    val input = contentResolver.openInputStream(uri) ?: throw java.io.IOException("Cannot open wordlist")
                    wordlistStream.set(input)
                    try { input.use {
                        check(sessionAlive.get())
                        val bytes = java.io.ByteArrayOutputStream(); val buffer = ByteArray(4096)
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                            val n = it.read(buffer); if (n < 0) break
                            require(bytes.size() + n <= 256 * 1024) { "Wordlist exceeds 256 KiB." }; bytes.write(buffer, 0, n)
                        }
                        val value = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString().removePrefix("\uFEFF").replace("\r\n", "\n")
                        RepeaterClient.wordPayloads(value); value
                    } } finally { wordlistStream.compareAndSet(input, null) }
                }
                main.post { if (sessionAlive.get()) result.onSuccess(receiver).onFailure { toast(it.message ?: "Wordlist could not be loaded.") } }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { toast("Tool queue is busy; choose the wordlist again.") }
    }
    // End workbench dialogs/actions.

    private fun openRepeaterDraft(rawRequest: String, scheme: String) {
        saveRepeaterDraft()
        val tab = workbench.tabs.firstOrNull { it.raw.isBlank() && it.call == null && it.views == null }
            ?: addRepeaterTab() ?: return
        workbench.selected = tab.id
        tab.raw = rawRequest
        tab.scheme = scheme
        bindRepeaterTab()
        selectRepeaterPanel(false)
        select(Route.REPEATER)
    }

    internal fun hubHistorySnapshot(): List<ProxyExchange> = proxy.history()

    /** Materializes the selected History capture on the caller's worker thread. */
    internal fun hubReadHistory(id: Long): ProxyExchange? = proxy.historyExchange(id)?.let(proxy::materialize)

    /** Validated, non-sending Hub handoff into a fresh/empty Repeater draft. */
    internal fun hubSendToRepeater(rawRequest: String) {
        val parsed = runCatching {
            require(rawRequest.toByteArray(Charsets.ISO_8859_1).size <= PlainHttpRequest.MAX_HEAD + PlainHttpRequest.MAX_BODY)
            PlainHttpRequest.parse(rawRequest.toByteArray(Charsets.ISO_8859_1), null, allowWorkbenchVersions = true)
        }.getOrNull()
        if (parsed == null || parsed.method == "CONNECT") {
            Toast.makeText(this, "Only a valid non-CONNECT HTTP request can be drafted.", Toast.LENGTH_SHORT).show()
            return
        }
        openRepeaterDraft(parsed.raw, parsed.scheme)
    }

    private fun showResponseInBrowser(exchange: ProxyExchange) {
        if (browserDataReset != null || browserCookiePending.get() > 0) return
        invalidateBrowserSource()
        welcomeActive = false
        browserEmptyPage = false
        updateBrowserPageActions()
        val body = exchange.responseBody.toString(StandardCharsets.UTF_8)
        val safe = body.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#39;")
        val document = "<!doctype html><meta name='viewport' content='width=device-width'><meta charset='utf-8'><pre style='white-space:pre-wrap;word-break:break-word;font:14px monospace;color:${liquid.css(colors().foreground)}'>${safe}</pre>"
        select(Route.BROWSER)
        web?.loadDataWithBaseURL("about:blank", document, "text/html", "UTF-8", null)
        address?.setText("T4X-SUITE response preview · ${safeEndpoint(exchange.target)}")
    }

    private fun manageCa() {
        try {
            if (!caVault.exists()) caVault.create()
            caVault.exportCertificate()
            refreshCaState()
            showCaExportDialog()
            render()
        } catch (_: Exception) {
            Toast.makeText(this, "Could not export the CA certificate. Check available storage and try again.", Toast.LENGTH_LONG).show()
        }
    }

    private fun showCaExportDialog() {
        fun surface(fill: Int, radius: Int, stroke: Int = 0xFF232B38.toInt()) =
            android.graphics.drawable.GradientDrawable().apply {
                setColor(fill)
                setStroke(dp(1), stroke)
                cornerRadius = dp(radius).toFloat()
            }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = surface(0xFF0F141D.toInt(), 14)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            addView(text("HTTPS LAB CA", 10, 0xFFD6B56D.toInt()).apply {
                typeface = Typeface.DEFAULT_BOLD
                background = surface(0xFF181E29.toInt(), 6, 0xFF2D3542.toInt())
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }, LinearLayout.LayoutParams(CONTENT, CONTENT))
            addView(text("CA certificate exported", 17, 0xFFF2F4F7.toInt()).apply {
                typeface = Typeface.DEFAULT_BOLD
            }, layout(top = 8))
        }
        val body = text("Saved to Download/T4X-SUITE/T4X-SUITE-CA.crt. To install it, open Android Settings → Security & privacy → More security settings → Encryption & credentials → Install a certificate → CA certificate, then select the downloaded file. Menu names vary by device. Enable HTTPS inspection here only after installation.", 13, 0xFFC5D0DC.toInt()).apply {
            setLineSpacing(0f, 1.25f)
        }
        val bodyScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                    dp(240) else minOf(dp(240), View.MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.AT_MOST))
            }
        }.apply {
            isFillViewport = false
            addView(body, ViewGroup.LayoutParams(MATCH, CONTENT))
        }
        card.addView(bodyScroll, LinearLayout.LayoutParams(MATCH, CONTENT, 1f).apply { topMargin = dp(10) })
        val dialog = AlertDialog.Builder(this).create().apply { setView(card, 0, 0, 0, 0) }
        card.addView(android.widget.Button(this).apply {
            text = "GOT IT"
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF080A0E.toInt())
            backgroundTintList = null
            val drawable = surface(0xFFD6B56D.toInt(), 8, 0xFFD6B56D.toInt())
            background = android.graphics.drawable.InsetDrawable(drawable, 0, dp(7), 0, dp(7))
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), 0, dp(14), 0)
            elevation = 0f
            stateListAnimator = null
            setOnClickListener { dialog.dismiss() }
        }, layout(top = 16))
        toolDialogs.add(dialog)
        dialog.setOnDismissListener { toolDialogs.remove(dialog) }
        dialog.show()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    }

    private fun deleteCa() {
        AlertDialog.Builder(this).setTitle("Delete T4X-SUITE CA?")
            .setMessage("This removes T4X-SUITE's encrypted signing key. Android's installed user certificate and the exported file must be removed separately in Settings and Downloads.")
            .setNegativeButton("Cancel", null).setPositiveButton("Delete") { _, _ ->
                proxy.setTlsInspection(false)
                runCatching { caVault.delete() }
                refreshCaState()
                render()
            }.show()
    }


    private fun toggleTlsInspection() {
        refreshCaState()
        if (proxy.tlsInspection) {
            proxy.setTlsInspection(false)
            render()
            return
        }
        try {
            if (!caVault.exists()) {
                Toast.makeText(this, "Generate and install the CA in the Proxy tab first.", Toast.LENGTH_LONG).show()
                return
            }
            AlertDialog.Builder(this).setTitle("Enable HTTPS inspection?")
                .setMessage("This decrypts HTTPS only inside T4X-SUITE's browser, after the CA is installed. Sites with pinning or unsupported TLS may fail. Continue only for authorized targets.")
                .setNegativeButton("Cancel", null).setPositiveButton("Enable") { _, _ ->
                    try { proxy.setTlsInspection(true, caVault.load()) }
                    catch (_: Exception) { Toast.makeText(this, "HTTPS inspection could not be enabled.", Toast.LENGTH_LONG).show() }
                    render()
                }.show()
        } catch (_: Exception) {
            Toast.makeText(this, "Generate and install the CA in the Proxy tab first.", Toast.LENGTH_LONG).show()
        }
    }

    private var shownTlsNotice = false
    private fun showTlsNoticeOnce() {
        if (shownTlsNotice) return
        shownTlsNotice = true
        main.post {
            Toast.makeText(this, if (proxy.tlsInspection) "HTTPS inspection is enabled for this browser. Certificate pinning and unsupported TLS may still fail." else "HTTPS is encrypted. T4X-SUITE records only the CONNECT host until you explicitly enable CA-backed inspection.", Toast.LENGTH_LONG).show()
        }
    }

    private fun render() {
        if (root == null) return
        if (proxyReady && !proxy.running) clearWebProxy()
        val running = proxy.running
        val vpnMode = appScope.captureMode == CaptureMode.EXTERNAL_VPN
        val startupError = ProxyRuntime.lastError?.takeIf { !running }
        statusLabel?.text = when {
            vpnMode && ProxyRuntime.isVpnRunning -> "VPN + Proxy active\nSelected apps · 127.0.0.1:${proxy.port}"
            vpnMode && proxy.vpnStarting -> "Starting selected-app VPN…"
            startupError != null -> "${if (vpnMode) "VPN & proxy stopped" else "Proxy stopped"} · $startupError"
            running -> "Proxy active\n127.0.0.1:${proxy.port}"
            vpnMode -> "VPN & proxy stopped"
            else -> "Proxy stopped"
        }
        statusSubtitle?.text = if (vpnMode) "Selected-app VPN + local MITM proxy ready"
            else "Loopback browser proxy · selected-app VPN is separate"
        statusLabel?.setTextColor(if (running) colors().success else if (startupError != null) colors().error else colors().secondary)
        if (lastRunning != running) {
            statusDot?.apply {
                background = round(if (running) colors().success else colors().muted, 5)
                LiquidMotion.enter(this, LiquidMotion.STATUS)
            }
            statusLabel?.let { LiquidMotion.enter(it, LiquidMotion.STATUS) }
            lastRunning = running
        }
        browserProxyStatus?.text = "•"
        browserProxyStatus?.contentDescription = if (running) "Proxy active" else "Proxy stopped"
        browserProxyStatus?.setTextColor(if (running) 0xFF76C182.toInt() else 0xFF8E9BAE.toInt())
        startButton?.let {
            it.text = if (running) "Stop proxy" else if (appScope.captureMode == CaptureMode.EXTERNAL_VPN) "Start VPN & proxy" else "Start proxy"
            liquid.styleProxyControlButton(it, primary = !running, danger = running)
            liquid.icon(it, if (running) "pause" else "play", if (running) colors().error else colors().onAccent)
            it.compoundDrawableTintList = it.textColors
        }
        bindToggle(interceptButton, "Request interception", proxy.interceptHttp)
        renderCaptureMode()
        renderMatchReplace()
        bindToggle(responseInterceptButton, "Response interception", proxy.interceptResponses)
        bindToggle(tlsButton, "HTTPS inspection", proxy.tlsInspection)
        val paused = proxy.pending().size + proxy.pendingResponses().size
        if (lastPausedCount != paused) {
            pendingLabel?.text = "$paused PAUSED"
            pendingLabel?.let { LiquidMotion.enter(it, LiquidMotion.STATUS) }
            proxyTab?.contentDescription = "Proxy, $paused paused messages"
            // Keep label width stable when traffic arrives; badge/counter carries the count.
            lastPausedCount = paused
        }
                caState?.apply {
            text = when {
                hasCa && caInstalled -> "CA stored & installed in Android"
                hasCa -> "CA stored locally · Not installed in Android Settings"
                else -> "No local CA · HTTPS inspection unavailable"
            }
            setTextColor(if (hasCa && caInstalled) colors().success else colors().gold)
        }
        caExportButton?.text = if (hasCa) "Export CA certificate" else "Generate CA"

        renderPaused()
        historyController.refresh()
    }

    private fun bindToggle(button: TextView?, title: String, enabled: Boolean) {
        button?.apply {
            text = "$title · ${if (enabled) "On" else "Off"}"
            isSelected = enabled
            liquid.styleProxyControlButton(this, selected = enabled, toggle = true)
            contentDescription = "$title ${if (enabled) "on" else "off"}. Tap to change."
        }
    }

    private fun aiTrigger(description: String, click: () -> Unit) = android.widget.ImageButton(this).apply {
        val icon = getDrawable(resources.getIdentifier("ic_liquid_ai", "drawable", packageName))!!.mutate()
        setImageDrawable(icon)
        imageTintList = android.content.res.ColorStateList.valueOf(0xFFD6B56D.toInt())
        scaleType = ImageView.ScaleType.CENTER
        background = null
        minimumWidth = dp(48); minimumHeight = dp(48)
        contentDescription = description
        tooltipText = description
        isFocusable = true
        LiquidMotion.press(this)
        setOnClickListener { click() }
    }

    /** Snapshot-only adapters used by the AI worker; no UI tree or interception future escapes. */
    internal fun aiHistoryRows(): List<ProxyExchange> = proxy.history()
    internal fun aiHistoryPasses(row: ProxyExchange): Boolean = historyController.passesFilter(row)
    internal fun aiHistoryRead(id: Long): ProxyExchange? = proxy.historyExchange(id)?.let(proxy::materialize)
    internal fun aiStripNoiseEnabled(): Boolean = runCatching { AiVault(applicationContext).loadConfig().stripNoiseHeaders }.getOrDefault(true)

    internal fun aiRepeaterTabsSnapshot(): String = workbench.tabs.joinToString("\n") { tab ->
        "Tab ${tab.id}${if (tab.id == workbench.selected) " (active)" else ""}${if (tab.raw.isBlank()) " · empty" else ""}"
    }

    internal fun aiRepeaterSnapshot(tabNumber: Int?): Pair<String, dev.t4xsuite.proxy.RepeaterBodySpool?> {
        val tab = if (tabNumber == null) currentTab else workbench.tabs.firstOrNull { it.id == tabNumber }
            ?: return "Repeater tab not found." to null
        val request = if (tab.id == workbench.selected) repeaterEditor?.text?.toString() ?: tab.raw else tab.raw
        return buildString {
            append("Repeater Tab ${tab.id}${if (tab.id == workbench.selected) " (active)" else ""} · ${tab.scheme.uppercase()}\n")
            append("Request:\n").append(request.take(6_000))
        } to tab.views?.capture?.spool
    }

    internal fun aiPausedProxySnapshot(): String {
        val request = proxy.pending().firstOrNull()
        if (request != null) {
            val row = request.exchange
            if (!row.method.equals("CONNECT", true)) return "Paused request #${row.id}:\n${request.rawRequest.take(4_000)}"
        }
        val response = proxy.pendingResponses().firstOrNull() ?: return ""
        val row = response.exchange
        if (row.method.equals("CONNECT", true)) return ""
        val body = AiContextBuilder.sanitizeBodyPreview(row.responseBody, row.responseMime, 2_000)
        return "Paused response #${row.id}:\n${row.responseHeaders}\r\n\r\n$body".take(4_000)
    }

    internal fun aiDraftRequest(rawRequest: String, isHttps: Boolean): String {
        require(rawRequest.length <= 64 * 1024 && Regex("^[A-Z]+ \\S+ HTTP/1\\.1\\r?\\n").containsMatchIn(rawRequest)) {
            "Expected a bounded HTTP/1.1 request draft."
        }
        saveRepeaterDraft()
        val target = workbench.tabs.firstOrNull { it.raw.isBlank() && it.call == null && it.views == null }
            ?: addRepeaterTab() ?: return "No empty Repeater tab is available (8-tab limit)."
        target.raw = rawRequest
        target.scheme = if (isHttps) "https" else "http"
        workbench.selected = target.id
        bindRepeaterTab()
        selectRepeaterPanel(false)
        select(Route.REPEATER)
        return "Drafted to Repeater Tab ${target.id} · not sent"
    }

    private class AiActivityBridge : AiAppDataBridge {
        @Volatile private var owner: java.lang.ref.WeakReference<ProxyActivity>? = null
        fun attach(activity: ProxyActivity) { owner = java.lang.ref.WeakReference(activity) }
        fun detach(activity: ProxyActivity) { if (owner?.get() === activity) owner = null }
        private fun activity() = owner?.get()

        override fun listHistoryIndex(limit: Int, smartJunkFilter: Boolean): List<dev.t4xsuite.ai.HistorySummary> {
            val activity = activity() ?: return emptyList()
            return activity.aiHistoryRows().asSequence().filter { row ->
                !row.method.equals("CONNECT", true) && activity.aiHistoryPasses(row) &&
                    !AiContextBuilder.isJunkHistoryEntry(row.method, historyHost(row), historyPath(row), row.responseMime, smartJunkFilter)
            }.take(limit.coerceIn(1, 60)).map(::summary).toList()
        }

        override fun searchHistory(query: String, limit: Int, smartJunkFilter: Boolean): List<dev.t4xsuite.ai.HistorySummary> {
            val activity = activity() ?: return emptyList()
            val needle = query.trim()
            if (needle.isEmpty()) return listHistoryIndex(limit, smartJunkFilter)
            val matches = mutableListOf<dev.t4xsuite.ai.HistorySummary>()
            for (row in activity.aiHistoryRows()) {
                if (row.method.equals("CONNECT", true) || !activity.aiHistoryPasses(row) ||
                    AiContextBuilder.isJunkHistoryEntry(row.method, historyHost(row), historyPath(row), row.responseMime, smartJunkFilter)) continue
                val full = runCatching { activity.aiHistoryRead(row.id) }.getOrNull() ?: continue
                if (WorkbenchTools.matches(needle, full)) matches += summary(full)
                if (matches.size >= limit.coerceIn(1, 60)) break
            }
            return matches
        }

        override fun readHistoryExchange(id: Long, part: String, maxChars: Int, redactSecrets: Boolean): String {
            val activity = activity() ?: return "History is unavailable."
            val row = activity.aiHistoryRead(id) ?: return "History exchange is no longer retained."
            if (row.method.equals("CONNECT", true) || !activity.aiHistoryPasses(row)) return "History exchange is excluded by the active History filter."
            val limit = maxChars.coerceIn(1, 6_000)
            fun prepare(raw: String): String {
                val safe = if (redactSecrets) AiContextBuilder.redactHeaders(raw) else raw
                return (if (activity.aiStripNoiseEnabled()) AiContextBuilder.stripNoiseHeaders(safe) else safe).take(limit)
            }
            val result = mutableListOf<String>()
            if (part == "request" || part == "both") result += "Request:\n${prepare(row.request)}"
            if (part == "response" || part == "both") {
                val headers = row.responseHeaders.substringBefore("\r\n\r\n").substringBefore("\n\n")
                val body = AiContextBuilder.sanitizeBodyPreview(row.responseBody, row.responseMime, limit)
                result += "Response:\n${prepare("$headers\r\n\r\n$body")}"
            }
            return result.joinToString("\n\n").take(limit)
        }

        override fun readRepeaterTab(tabNumber: Int?, maxChars: Int, redactSecrets: Boolean): String {
            val (request, spool) = onMain<Pair<String, dev.t4xsuite.proxy.RepeaterBodySpool?>>("Repeater is unavailable." to null) { it.aiRepeaterSnapshot(tabNumber) }
            val response = spool?.readChunk(0, 6_000)?.toString(Charsets.ISO_8859_1).orEmpty()
            val raw = request + if (response.isNotEmpty()) "\n\nResponse:\n$response" else ""
            val safe = if (redactSecrets) AiContextBuilder.redactHeaders(raw) else raw
            return (if (activity()?.aiStripNoiseEnabled() != false) AiContextBuilder.stripNoiseHeaders(safe) else safe).take(maxChars.coerceIn(1, 6_000))
        }

        override fun listRepeaterTabs(): String = onMain("") { it.aiRepeaterTabsSnapshot() }

        override fun readPausedProxy(maxChars: Int, redactSecrets: Boolean): String {
            val raw = activity()?.aiPausedProxySnapshot().orEmpty()
            if (raw.isBlank()) return ""
            val safe = if (redactSecrets) AiContextBuilder.redactHeaders(raw) else raw
            return (if (activity()?.aiStripNoiseEnabled() != false) AiContextBuilder.stripNoiseHeaders(safe) else safe).take(maxChars.coerceIn(1, 4_000))
        }

        override fun draftToRepeater(rawRequest: String, isHttps: Boolean): String =
            onMain("Repeater is unavailable.") { it.aiDraftRequest(rawRequest, isHttps) }

        private fun <T> onMain(fallback: T, action: (ProxyActivity) -> T): T {
            val current = activity() ?: return fallback
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return runCatching { action(current) }.getOrDefault(fallback)
            val result = java.util.concurrent.CompletableFuture<T>()
            current.main.post {
                val latest = activity()
                result.complete(if (latest == null || latest.isFinishing || latest.isDestroyed) fallback
                    else runCatching { action(latest) }.getOrDefault(fallback))
            }
            return runCatching { result.get(8, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(fallback)
        }

        private fun historyHost(row: ProxyExchange): String {
            val target = row.target
            return runCatching { java.net.URI(target).host }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: row.request.lineSequence().firstOrNull { it.substringBefore(':').equals("Host", true) }?.substringAfter(':')?.trim().orEmpty()
        }

        private fun historyPath(row: ProxyExchange): String = runCatching {
            val uri = java.net.URI(row.target)
            (uri.rawPath ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        }.getOrDefault(row.target)

        private fun summary(row: ProxyExchange): dev.t4xsuite.ai.HistorySummary = dev.t4xsuite.ai.HistorySummary(
            row.id, row.method, historyHost(row), historyPath(row), row.status, row.responseMime,
            row.request.length, row.responseBody.size, row.isHttps,
        )
    }

    private fun historyHost(row: ProxyExchange): String = runCatching { java.net.URI(row.target).host }.getOrNull().orEmpty()

    private fun safeEndpoint(value: String): String = runCatching {
        val uri = android.net.Uri.parse(value)
        val path = uri.path?.take(120).orEmpty()
        "${uri.host.orEmpty()}$path${if (uri.query != null) "?…" else ""}"
    }.getOrDefault("[invalid target]")

    private fun colors() = liquid.colors

    private fun text(value: String, size: Int, color: Int, bold: Boolean = false) = liquid.text(value, size, color, bold)

    private fun methodPill(value: String, foreground: Int) = chip(value, foreground, liquid.methodStripColor).apply {
        backgroundTintList = null
        background = liquid.methodPillBackground()
    }

    private fun chip(value: String, foreground: Int, background: Int) = text(value, 12, foreground).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = .06f
        setPadding(dp(9), dp(5), dp(9), dp(5))
        this.background = round(background, 10)
        LiquidMotion.watch(this)
    }

    private fun nav(value: String, icon: String, click: () -> Unit) = text(value, 11, colors().secondary).apply {
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        minWidth = dp(60)
        minHeight = dp(48)
        maxLines = 1
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(2), dp(8), dp(2), dp(8))
        val drawable = getDrawable(resources.getIdentifier("ic_liquid_$icon", "drawable", packageName))!!.mutate()
        drawable.setBounds(0, 0, dp(20), dp(20))
        setCompoundDrawables(null, drawable, null, null)
        compoundDrawablePadding = dp(4)
        liquid.dockItem(this)
        isFocusable = true
        contentDescription = "$value destination"
        LiquidMotion.press(this)
        setOnClickListener { click() }
    }

    private fun actionButton(value: String, primary: Boolean = false, danger: Boolean = false, click: () -> Unit) = liquid.button(value, primary, danger, click)

    private fun layout(top: Int = 0) = LinearLayout.LayoutParams(MATCH, CONTENT).apply { topMargin = dp(top) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    private fun round(color: Int, radius: Int, stroke: Int? = null) = liquid.shape(color, radius, stroke)

    private fun installHubPayload(payload: String) {
        select(Route.REPEATER)
        val editor = repeaterEditor ?: return
        val start = minOf(editor.selectionStart, editor.selectionEnd).coerceIn(0, editor.length())
        val end = maxOf(editor.selectionStart, editor.selectionEnd).coerceIn(start, editor.length())
        editor.text.replace(start, end, payload)
        editor.setSelection(start + payload.length)
        saveRepeaterDraft()
        editor.requestFocus()
        toast("Payload inserted into Repeater tab ${currentTab.id}.")
    }

    private fun openHubPayloadIntruder(payloads: List<String>) {
        select(Route.REPEATER)
        saveRepeaterDraft()
        showIntruder(repeaterEditor?.text?.toString().orEmpty(), repeaterScheme, payloads.joinToString("\n"))
    }

    private enum class Route { BROWSER, PROXY, HISTORY, REPEATER, HUB, ABOUT }

}
