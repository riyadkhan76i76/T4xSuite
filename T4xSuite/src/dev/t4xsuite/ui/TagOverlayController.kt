package dev.t4xsuite.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.t4xsuite.proxy.ProxyExchange
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.max

/**
 * Low-overhead Android WebView host for the bundled TriggerTap Turbo NFYX8N v7.2.3 userscript
 * (`assets/triggertap.user.js`, restyled to match the T4xSuite crimson/obsidian design).
 *
 * Tuned for zero-lag operation inside ProxyActivity:
 * - Single cached script buffer loaded at background thread priority (no duplicate RAM copy).
 * - Document-start injection via `WebViewCompat.addDocumentStartJavaScript` with fast-exit
 *   frame guard (zero redundant 2 MB IPC re-injections on `onPageFinished`).
 * - Hardware-layered draggable badge to prevent CPU re-rasterization during drag/scroll.
 */
class TagOverlayController(
    activity: ProxyActivity,
    private val root: FrameLayout,
    private val historyProvider: () -> List<ProxyExchange>,
    private val exchangeReader: (Long) -> ProxyExchange?,
    private val onSendToRepeater: (rawRequest: String, scheme: String) -> Unit,
    private val prefixReader: (dev.t4xsuite.proxy.HistoryBodyRef, Int) -> ByteArray = { _, _ -> ByteArray(0) },
) {
    companion object {
        const val PICK_FILE_REQUEST = 7401
        private const val SCRIPT_ASSET_PATH = "triggertap.user.js"
        private const val PREFS_NAME = "t4x_overlay_prefs_v1"
        private const val KEY_BADGE_X = "badge_x"
        private const val KEY_BADGE_Y = "badge_y"
        private const val TAG_OVERLAY_MARKER = "t4x_tag_overlay_view"
        private const val BORDER_RED_BRIGHT = 0xD8F87171.toInt()
        private const val COLOR_GREEN_DOT = 0xFF10B981.toInt()
        private const val TOGGLE_PROBE_JS =
            "(function(){var c=window.__TT_ANDROID_CTRL__;return (c&&typeof c.toggleHud==='function')?c.toggleHud():'missing';})();"
        private const val HIDE_HUD_JS =
            "(function(){var c=window.__TT_ANDROID_CTRL__;if(c&&typeof c.hideHud==='function'){return Boolean(c.hideHud());}return false;})();"
        private const val SHOW_IF_OPEN_JS =
            "(function(){var c=window.__TT_ANDROID_CTRL__;if(c&&!c._userClosed&&typeof c.showHud==='function'){return Boolean(c.showHud());}return false;})();"
        private const val HISTORY_SYNC_DEBOUNCE_MS = 200L
        private const val HISTORY_DISPATCH_TIMEOUT_MS = 1500L
        private const val HISTORY_SEED_MAX_ITEMS = 18
        private const val HISTORY_LIVE_MAX_ITEMS = 16
        private const val HISTORY_SCAN_WINDOW = 160
        private const val HISTORY_MAX_BODY_BYTES = 8192
        private const val HISTORY_MAX_REQ_CHARS = 2048
        private const val HISTORY_MAX_STREAM_CHARS = 6000
        private const val HISTORY_MAX_TRACKED_STREAMS = 128
        private val STATIC_ASSET_REGEX = Regex("\\.(png|jpe?g|gif|webp|svg|ico|woff2?|ttf|otf|css|map|mp3|mp4|webm|ogg|wav)(\\?|$)", RegexOption.IGNORE_CASE)
        private val NOISE_HOST_REGEX = Regex("(doubleclick|googlesyndication|googletagmanager|google-analytics|facebook\\.net|recaptcha|hcaptcha|cloudflareinsights|hotjar|clarity\\.ms|taboola|outbrain|adservice|sentry\\.io|autofill\\.googleapis\\.com)", RegexOption.IGNORE_CASE)
    }

    private val activityRef = WeakReference(activity)
    private var webViewRef: WeakReference<WebView>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "t4x-triggertap-loader").apply { isDaemon = true }
    }
    private val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val density = activity.resources.displayMetrics.density

    private var overlayLayer: FrameLayout? = null
    private var badgeView: FrameLayout? = null
    private var badgeTagText: TextView? = null
    private var badgeArmedDot: View? = null
    private var badgeX = prefs.getFloat(KEY_BADGE_X, -1f)
    private var badgeY = prefs.getFloat(KEY_BADGE_Y, -1f)
    private var safeBottom = 0
    private var dotVisible = false
    private var hudOpenedByUser = false
    private var scriptActivated = false

    @Volatile
    private var wrappedScript: String? = null

    @Volatile
    private var disposed = false

    private var docStartHandler: ScriptHandler? = null
    private var docStartInstalledOn: WeakReference<WebView>? = null
    private var pendingFallbackInject = false
    private var fallbackInjectInFlight = false
    private var lastFallbackUrl: String? = null

    @Volatile
    private var historySeeded = false

    @Volatile
    private var lastSeenHistoryId = 0L

    @Volatile
    private var historyDispatchInFlight = false

    @Volatile
    private var historyScanScheduled = false

    @Volatile
    private var historyRescanPending = false

    private val streamLogLengths = object : LinkedHashMap<Long, Int>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Int>?): Boolean =
            size > HISTORY_MAX_TRACKED_STREAMS
    }
    private val historySyncRunnable = Runnable {
        historyScanScheduled = false
        runHistoryScanAsync()
    }
    private val historyDispatchTimeoutRunnable = Runnable {
        historyDispatchInFlight = false
    }

    init {
        buildOverlay(activity)
        loadScriptAsync(activity.applicationContext)
    }

    private fun dp(v: Int): Int = (v * density).toInt()

    private fun roundBg(fill: Int, radiusDp: Int, stroke: Int? = null, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != null) setStroke(dp(strokeDp), stroke)
        }

    private fun buildOverlay(activity: ProxyActivity) {
        val layer = FrameLayout(activity).apply {
            tag = TAG_OVERLAY_MARKER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = false
            isFocusable = false
        }
        layer.setOnApplyWindowInsetsListener { _, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val nextBottom = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()
                ).bottom
                if (nextBottom != safeBottom) {
                    safeBottom = nextBottom
                    positionBadgeDefault()
                }
            }
            insets
        }
        overlayLayer = layer
        root.addView(layer)
        buildFloatingBadge(activity, layer)
    }

    private fun buildFloatingBadge(activity: ProxyActivity, parent: FrameLayout) {
        val size = dp(56)
        val badge = FrameLayout(activity).apply {
            tag = TAG_OVERLAY_MARKER
            layoutParams = FrameLayout.LayoutParams(size, size)
            elevation = dp(10).toFloat()
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            contentDescription = "Toggle TriggerTap v7.2.3 Overlay"
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xE8DC2626.toInt(), 0xF53B080F.toInt(), 0xFA120406.toInt())
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(1), BORDER_RED_BRIGHT)
            }
        }

        val icon = ImageView(activity).apply {
            val iconId = activity.resources.getIdentifier("ic_t4xsuite", "drawable", activity.packageName)
            if (iconId != 0) setImageDrawable(activity.getDrawable(iconId)?.mutate())
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
        }
        badge.addView(icon)

        val pill = TextView(activity).apply {
            text = "TT"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(20)
            setPadding(dp(4), 0, dp(4), 0)
            background = roundBg(0xFFDC2626.toInt(), 10, 0xCCFECACA.toInt(), 1)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(18),
                Gravity.TOP or Gravity.END
            )
        }
        badgeTagText = pill
        badge.addView(pill)

        val activeDot = View(activity).apply {
            visibility = View.GONE
            background = roundBg(COLOR_GREEN_DOT, 7, 0xFFD1FAE5.toInt(), 1)
            layoutParams = FrameLayout.LayoutParams(dp(12), dp(12), Gravity.BOTTOM or Gravity.START).apply {
                bottomMargin = dp(2)
                marginStart = dp(2)
            }
        }
        badgeArmedDot = activeDot
        badge.addView(activeDot)

        val dragSlop = dp(6).toFloat()
        val edgePad = dp(4).toFloat()
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var moved = false
        badge.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = v.x
                    startY = v.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!moved && hypot(dx, dy) > dragSlop) moved = true
                    if (moved) {
                        val maxX = max(edgePad, (parent.width - v.width - edgePad))
                        val maxY = max(edgePad, (parent.height - v.height - edgePad))
                        v.x = (startX + dx).coerceIn(edgePad, maxX)
                        v.y = (startY + dy).coerceIn(edgePad, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        badgeX = v.x
                        badgeY = v.y
                        prefs.edit().putFloat(KEY_BADGE_X, badgeX).putFloat(KEY_BADGE_Y, badgeY).apply()
                    } else {
                        v.performClick()
                        toggleInjectedHud()
                    }
                    true
                }
                else -> false
            }
        }

        badgeView = badge
        parent.addView(badge)
        parent.post { positionBadgeDefault() }
    }

    private fun positionBadgeDefault() {
        val b = badgeView ?: return
        val parent = overlayLayer ?: return
        if (parent.width <= 0 || parent.height <= 0) return
        val bw = if (b.width > 0) b.width else dp(56)
        val bh = if (b.height > 0) b.height else dp(56)
        val edgePad = dp(4).toFloat()
        if (badgeX >= 0f && badgeY >= 0f) {
            b.x = badgeX.coerceIn(edgePad, max(edgePad, (parent.width - bw - edgePad)))
            b.y = badgeY.coerceIn(edgePad, max(edgePad, (parent.height - bh - edgePad)))
        } else {
            b.x = (parent.width - bw - dp(14)).toFloat()
            b.y = (parent.height - bh - dp(92) - safeBottom).toFloat()
        }
    }

    private fun loadScriptAsync(context: Context) {
        ioExecutor.execute {
            val loaded = runCatching {
                context.assets.open(SCRIPT_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrNull() ?: return@execute
            if (disposed) return@execute
            // Single wrapped buffer only (avoids holding two ~4 MB UTF-16 copies in memory).
            // Fast-skips non-HTTP pages, blank/srcdoc/data/blob frames, and already-booted windows.
            val header = "(function(){try{if(window.__TRIGGERTAP_ACTIVE__||!/^https?:$/i.test(location.protocol))return;" +
                "window.__TT_START_HIDDEN__=true;" +
                "window.__TT_APP_DATA_ONLY__=true;" +
                "if(window.self!==window.top){var _h=String(location.hostname||'').toLowerCase();" +
                "if(!_h||/(doubleclick|googlesyndication|googletagmanager|google-analytics|facebook\\.net|recaptcha|hcaptcha|cloudflareinsights|hotjar|clarity\\.ms|taboola|outbrain|adservice|sentry\\.io|intercom|crisp\\.chat|tawk\\.to|zendesk|livechat)/i.test(_h))return;}" +
                "}catch(e){return;}\n"
            wrappedScript = StringBuilder(loaded.length + header.length + 12)
                .append(header)
                .append(loaded)
                .append("\n})();")
                .toString()
            mainHandler.post {
                if (disposed) {
                    wrappedScript = null
                    return@post
                }
                val wv = webViewRef?.get() ?: return@post
                if (!scriptActivated) return@post
                val installed = installDocumentStartIfSupported(wv)
                if (pendingFallbackInject && isHttpUrl(wv.url)) {
                    pendingFallbackInject = false
                    if (!installed) injectNow(wv, showAfter = hudOpenedByUser)
                }
            }
        }
    }

    private fun isHttpUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)
    }

    private fun installDocumentStartIfSupported(webView: WebView): Boolean {
        val script = wrappedScript ?: return false
        if (docStartInstalledOn?.get() === webView && docStartHandler != null) return true
        if (!runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }.getOrDefault(false)) {
            return false
        }
        runCatching { docStartHandler?.remove() }
        docStartHandler = null
        docStartInstalledOn = null
        val handler = runCatching {
            WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*"))
        }.getOrNull()
        if (handler != null) {
            docStartHandler = handler
            docStartInstalledOn = WeakReference(webView)
            return true
        }
        return false
    }

    fun attachWebView(webView: WebView) {
        webViewRef = WeakReference(webView)
        mainHandler.post {
            if (disposed) return@post
            val http = isHttpUrl(webView.url)
            updateActiveIndicator(http)
            // Stay 100% zero-overhead until the user explicitly taps the red TT badge.
            if (!scriptActivated) return@post
            val installed = installDocumentStartIfSupported(webView)
            if (http && !installed) {
                if (wrappedScript != null) {
                    injectNow(webView, showAfter = false)
                } else {
                    pendingFallbackInject = true
                }
            }
        }
    }

    fun onPageStarted(view: WebView?, url: String?) {
        if (disposed || view == null) return
        if (webViewRef?.get() !== view) webViewRef = WeakReference(view)
        val http = isHttpUrl(url)
        updateActiveIndicator(http)
        historySeeded = false
        if (!http) {
            hudOpenedByUser = false
            lastFallbackUrl = null
            return
        }
        if (!scriptActivated) return
        val installed = installDocumentStartIfSupported(view)
        if (!installed) {
            if (wrappedScript != null) {
                if (lastFallbackUrl != url) {
                    lastFallbackUrl = url
                    injectNow(view, showAfter = false)
                }
            } else {
                pendingFallbackInject = true
            }
        }
    }

    fun onPageFinished(view: WebView?, url: String?) {
        if (disposed || view == null) return
        if (webViewRef?.get() !== view) webViewRef = WeakReference(view)
        val http = isHttpUrl(url)
        updateActiveIndicator(http)
        if (!http) {
            hudOpenedByUser = false
            return
        }
        // When user has not activated TriggerTap, run ZERO JS/IPC on the page.
        if (!scriptActivated) return
        // Keep HUD open across SPA reloads/redirects if the user opened it; only hide when closed.
        if (hudOpenedByUser) {
            runCatching { view.evaluateJavascript(SHOW_IF_OPEN_JS, null) }
        } else {
            runCatching { view.evaluateJavascript(HIDE_HUD_JS, null) }
        }
        // When DOCUMENT_START_SCRIPT is active, skip the 2 MB fallback probe entirely to avoid IPC lag.
        if (docStartHandler != null) return
        if (lastFallbackUrl == url || fallbackInjectInFlight) return
        if (wrappedScript != null) {
            lastFallbackUrl = url
            injectNow(view, showAfter = hudOpenedByUser)
        } else {
            pendingFallbackInject = true
        }
    }

    private fun updateActiveIndicator(httpActive: Boolean) {
        if (dotVisible == httpActive) return
        dotVisible = httpActive
        badgeArmedDot?.visibility = if (httpActive) View.VISIBLE else View.GONE
    }

    private fun injectNow(webView: WebView, showAfter: Boolean) {
        val script = wrappedScript ?: return
        if (fallbackInjectInFlight) return
        fallbackInjectInFlight = true
        runCatching {
            webView.evaluateJavascript(script) {
                fallbackInjectInFlight = false
                if (showAfter && !disposed) {
                    runCatching {
                        webView.evaluateJavascript(
                            "window.__TT_ANDROID_CTRL__ && window.__TT_ANDROID_CTRL__.showHud()",
                            null
                        )
                    }
                }
                if (!disposed && scriptActivated) {
                    scheduleHistorySync(immediate = true)
                }
            }
        }.onFailure {
            fallbackInjectInFlight = false
        }
    }

    private fun toggleInjectedHud() {
        val act = activityRef.get() ?: return
        val wv = webViewRef?.get()
        if (wv == null || !isHttpUrl(wv.url)) {
            Toast.makeText(act, "Open a website in Browser tab first to launch TriggerTap v7.2.3", Toast.LENGTH_SHORT).show()
            return
        }
        if (!scriptActivated) {
            scriptActivated = true
            hudOpenedByUser = true
            if (wrappedScript != null) {
                installDocumentStartIfSupported(wv)
                injectNow(wv, showAfter = true)
            } else {
                pendingFallbackInject = true
                Toast.makeText(act, "Loading TriggerTap v7.2.3…", Toast.LENGTH_SHORT).show()
            }
            return
        }
        wv.evaluateJavascript(TOGGLE_PROBE_JS) { result ->
            if (disposed) return@evaluateJavascript
            when (result?.trim('"')) {
                "shown" -> hudOpenedByUser = true
                "hidden" -> hudOpenedByUser = false
                else -> {
                    if (wrappedScript != null) {
                        hudOpenedByUser = true
                        installDocumentStartIfSupported(wv)
                        injectNow(wv, showAfter = true)
                    } else {
                        pendingFallbackInject = true
                        Toast.makeText(act, "Loading TriggerTap v7.2.3…", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    fun onExchangesUpdated() {
        if (disposed || !scriptActivated) return
        scheduleHistorySync(immediate = false)
    }

    private fun scheduleHistorySync(immediate: Boolean) {
        if (disposed || !scriptActivated) return
        if (historyDispatchInFlight) {
            historyRescanPending = true
            return
        }
        if (historyScanScheduled) {
            if (immediate) {
                mainHandler.removeCallbacks(historySyncRunnable)
                mainHandler.post(historySyncRunnable)
            }
            return
        }
        historyScanScheduled = true
        mainHandler.removeCallbacks(historySyncRunnable)
        mainHandler.postDelayed(historySyncRunnable, if (immediate) 0L else HISTORY_SYNC_DEBOUNCE_MS)
    }

    private fun isNoiseHistoryRow(row: ProxyExchange): Boolean {
        val target = row.target
        if (target.isBlank()) return true
        val mime = row.responseMime.lowercase()
        if (mime.startsWith("image/") || mime.startsWith("font/") || mime.startsWith("audio/") ||
            mime.startsWith("video/") || mime.contains("text/css")
        ) {
            return true
        }
        if (STATIC_ASSET_REGEX.containsMatchIn(target)) return true
        if (NOISE_HOST_REGEX.containsMatchIn(target)) return true
        return false
    }

    private fun looksTextualBody(mime: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val m = mime.lowercase()
        if (m.contains("json") || m.contains("text") || m.contains("xml") || m.contains("javascript") ||
            m.contains("event-stream") || m.contains("grpc") || m.contains("x-www-form-urlencoded")
        ) {
            return true
        }
        val limit = minOf(bytes.size, 64)
        for (i in 0 until limit) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 32 || b == 9 || b == 10 || b == 13) continue
            return b == '{'.code || b == '['.code || b == '<'.code
        }
        return false
    }

    private fun decodeBodyPrefix(headers: String, bytes: ByteArray): ByteArray {
        if (bytes.size < 2) return bytes
        val isGzipMagic = (bytes[0].toInt() and 0xFF) == 0x1F && (bytes[1].toInt() and 0xFF) == 0x8B
        val hasGzipHeader = headers.contains("content-encoding: gzip", ignoreCase = true) ||
            headers.contains("content-encoding:gzip", ignoreCase = true)
        if (!isGzipMagic && !hasGzipHeader) return bytes
        return runCatching {
            java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(bytes)).use { input ->
                val out = java.io.ByteArrayOutputStream(minOf(HISTORY_MAX_BODY_BYTES, bytes.size * 2))
                val buf = ByteArray(1024)
                while (out.size() < HISTORY_MAX_BODY_BYTES) {
                    val n = input.read(buf, 0, minOf(buf.size, HISTORY_MAX_BODY_BYTES - out.size()))
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.getOrDefault(bytes)
    }

    private fun extractRowPayload(row: ProxyExchange, streamDeltaOnly: String?): String {
        val sb = StringBuilder(512)
        if (!streamDeltaOnly.isNullOrBlank()) {
            val clipped = if (streamDeltaOnly.length > HISTORY_MAX_STREAM_CHARS) {
                streamDeltaOnly.substring(streamDeltaOnly.length - HISTORY_MAX_STREAM_CHARS)
            } else {
                streamDeltaOnly
            }
            sb.append(clipped)
            return sb.toString()
        }
        sb.append(row.status).append(' ').append(row.method).append(' ').append(row.target)
        val reqBody = row.request.substringAfter("\r\n\r\n", "")
        if (reqBody.isNotBlank()) {
            sb.append('\n')
            if (reqBody.length > HISTORY_MAX_REQ_CHARS) {
                sb.append(reqBody, 0, HISTORY_MAX_REQ_CHARS)
            } else {
                sb.append(reqBody)
            }
        } else {
            val reqRef = row.requestBodySpool
            if (reqRef != null && reqRef.length > 0) {
                val reqPrefix = runCatching { prefixReader(reqRef, HISTORY_MAX_REQ_CHARS) }.getOrNull()
                if (reqPrefix != null && reqPrefix.isNotEmpty()) {
                    val reqDecoded = runCatching { String(reqPrefix, Charsets.UTF_8) }.getOrNull()
                    if (!reqDecoded.isNullOrBlank()) sb.append('\n').append(reqDecoded)
                }
            }
        }
        val rawBodyBytes = if (row.responseBody.isNotEmpty()) {
            row.responseBody
        } else {
            val respRef = row.responseBodySpool
            if (respRef != null && respRef.length > 0) {
                runCatching { prefixReader(respRef, HISTORY_MAX_BODY_BYTES) }.getOrNull() ?: ByteArray(0)
            } else {
                ByteArray(0)
            }
        }
        if (rawBodyBytes.isNotEmpty()) {
            val bodyBytes = decodeBodyPrefix(row.responseHeaders, rawBodyBytes)
            if (looksTextualBody(row.responseMime, bodyBytes)) {
                val count = minOf(bodyBytes.size, HISTORY_MAX_BODY_BYTES)
                val decoded = runCatching { String(bodyBytes, 0, count, Charsets.UTF_8) }.getOrNull()
                if (!decoded.isNullOrBlank()) {
                    sb.append('\n').append(decoded)
                }
            }
        }
        val stream = row.streamLog
        if (stream.isNotBlank()) {
            sb.append('\n')
            if (stream.length > HISTORY_MAX_STREAM_CHARS) {
                sb.append(stream, stream.length - HISTORY_MAX_STREAM_CHARS, stream.length)
            } else {
                sb.append(stream)
            }
        }
        return sb.toString()
    }

    private fun resolveHistorySource(row: ProxyExchange): Pair<String, String> {
        val proto = row.protocol.uppercase()
        val mime = row.responseMime.lowercase()
        return when {
            proto.contains("WS") || proto.contains("WEBSOCKET") || mime.contains("websocket") -> "WS-IN" to "WS"
            proto.contains("SSE") || mime.contains("event-stream") -> "SSE" to "SSE"
            proto.contains("GRPC") || mime.contains("grpc") -> "API-RES" to "GRPC"
            else -> "API-RES" to "HTTP"
        }
    }

    private fun appendJsonString(out: StringBuilder, value: String) {
        out.append('"')
        for (i in value.indices) {
            val c = value[i]
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\u000C' -> out.append("\\f")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c == '\u2028' -> out.append("\\u2028")
                c == '\u2029' -> out.append("\\u2029")
                c.code < 0x20 -> out.append(String.format(java.util.Locale.ROOT, "\\u%04x", c.code))
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    private data class HistoryPayloadItem(
        val key: String,
        val src: String,
        val kind: String,
        val text: String,
        val allowClick: Boolean,
    )

    private fun runHistoryScanAsync() {
        if (disposed || !scriptActivated || historyDispatchInFlight) return
        val act = activityRef.get()
        if (act == null || act.isFinishing || act.isDestroyed) return
        runCatching {
            ioExecutor.execute {
                if (disposed || !scriptActivated) return@execute
                val rows = runCatching { historyProvider() }.getOrNull() ?: return@execute
                if (rows.isEmpty()) return@execute

                val batch = ArrayList<HistoryPayloadItem>(HISTORY_SEED_MAX_ITEMS)
                // ExchangeHistory.snapshot() is already newest-first; scan only a bounded head window.
                val window = if (rows.size > HISTORY_SCAN_WINDOW) rows.subList(0, HISTORY_SCAN_WINDOW) else rows
                synchronized(streamLogLengths) {
                    if (!historySeeded) {
                        var maxId = lastSeenHistoryId
                        for (row in window) {
                            if (row.id > maxId) maxId = row.id
                            if (row.streamLog.isNotEmpty()) {
                                streamLogLengths[row.id] = row.streamLog.length
                            }
                            if (batch.size < HISTORY_SEED_MAX_ITEMS && !isNoiseHistoryRow(row)) {
                                val (src, kind) = resolveHistorySource(row)
                                val payload = extractRowPayload(row, null)
                                if (payload.isNotBlank()) {
                                    batch.add(HistoryPayloadItem("id:${row.id}", src, kind, payload, allowClick = false))
                                }
                            }
                        }
                        lastSeenHistoryId = maxId
                        historySeeded = true
                    } else {
                        var maxId = lastSeenHistoryId
                        val candidates = ArrayList<ProxyExchange>(HISTORY_LIVE_MAX_ITEMS)
                        for (row in window) {
                            val isNew = row.id > lastSeenHistoryId
                            val prevLen = streamLogLengths[row.id] ?: -1
                            val hasDelta = !isNew && row.streamLog.isNotEmpty() && prevLen >= 0 && row.streamLog.length > prevLen
                            if (isNew || hasDelta) candidates.add(row)
                        }
                        // Process oldest-to-newest among the new window entries so tag/click order matches live arrival.
                        for (idx in candidates.size - 1 downTo 0) {
                            val row = candidates[idx]
                            if (row.id > maxId) maxId = row.id
                            if (isNoiseHistoryRow(row)) {
                                if (row.streamLog.isNotEmpty()) streamLogLengths[row.id] = row.streamLog.length
                                continue
                            }
                            if (batch.size >= HISTORY_LIVE_MAX_ITEMS) break
                            val prevLen = streamLogLengths[row.id] ?: -1
                            val isDelta = row.id <= lastSeenHistoryId && prevLen >= 0 && row.streamLog.length > prevLen
                            val deltaText = if (isDelta) row.streamLog.substring(prevLen) else null
                            if (row.streamLog.isNotEmpty()) streamLogLengths[row.id] = row.streamLog.length
                            val (src, kind) = resolveHistorySource(row)
                            val payload = extractRowPayload(row, deltaText)
                            if (payload.isNotBlank()) {
                                val key = if (isDelta) "st:${row.id}:${row.streamLog.length}" else "id:${row.id}"
                                batch.add(HistoryPayloadItem(key, src, kind, payload, allowClick = true))
                            }
                        }
                        lastSeenHistoryId = maxId
                    }
                }

                if (batch.isEmpty() || disposed) return@execute
                val js = buildString(1024) {
                    append("(function(){var c=window.__TT_ANDROID_CTRL__;if(!c||typeof c.ingestHistory!=='function')return 0;return c.ingestHistory([")
                    for (i in batch.indices) {
                        if (i > 0) append(',')
                        val it = batch[i]
                        append("{\"key\":")
                        appendJsonString(this, it.key)
                        append(",\"src\":")
                        appendJsonString(this, it.src)
                        append(",\"kind\":")
                        appendJsonString(this, it.kind)
                        append(",\"text\":")
                        appendJsonString(this, it.text)
                        append(",\"allowClick\":")
                        append(if (it.allowClick) "true" else "false")
                        append('}')
                    }
                    append("]);})();")
                }

                mainHandler.post {
                    if (disposed || !scriptActivated) return@post
                    val host = activityRef.get()
                    val wv = webViewRef?.get()
                    if (host == null || host.isFinishing || host.isDestroyed || wv == null || !isHttpUrl(wv.url)) return@post
                    if (historyDispatchInFlight) {
                        historyRescanPending = true
                        return@post
                    }
                    historyDispatchInFlight = true
                    mainHandler.removeCallbacks(historyDispatchTimeoutRunnable)
                    mainHandler.postDelayed(historyDispatchTimeoutRunnable, HISTORY_DISPATCH_TIMEOUT_MS)
                    runCatching {
                        wv.evaluateJavascript(js) {
                            historyDispatchInFlight = false
                            mainHandler.removeCallbacks(historyDispatchTimeoutRunnable)
                            if (historyRescanPending && !disposed && scriptActivated) {
                                historyRescanPending = false
                                scheduleHistorySync(immediate = false)
                            }
                        }
                    }.onFailure {
                        historyDispatchInFlight = false
                        mainHandler.removeCallbacks(historyDispatchTimeoutRunnable)
                        historyRescanPending = false
                    }
                }
            }
        }
    }

    fun handleBack(): Boolean {
        if (!hudOpenedByUser) return false
        val wv = webViewRef?.get()
        hudOpenedByUser = false
        if (wv != null) {
            runCatching { wv.evaluateJavascript(HIDE_HUD_JS, null) }
            return true
        }
        return false
    }

    @Suppress("UNUSED_PARAMETER")
    fun onDocumentResult(resultCode: Int, data: Intent?) {
        // File Analyzer uploads inside the injected script use ProxyActivity's onShowFileChooser.
    }

    fun detachUi() {
        disposed = true
        historyScanScheduled = false
        historyDispatchInFlight = false
        historyRescanPending = false
        historySeeded = false
        synchronized(streamLogLengths) { streamLogLengths.clear() }
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { docStartHandler?.remove() }
        docStartHandler = null
        docStartInstalledOn = null
        wrappedScript = null
        overlayLayer?.let { layer ->
            runCatching { root.removeView(layer) }
        }
        overlayLayer = null
        badgeView = null
        badgeTagText = null
        badgeArmedDot = null
        runCatching { ioExecutor.shutdownNow() }
    }
}
