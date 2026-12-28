package dev.t4xsuite.ui

import android.app.AlertDialog
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.EditText
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.t4xsuite.hub.HubEngine
import dev.t4xsuite.hub.HubLimits
import dev.t4xsuite.hub.HubModule
import dev.t4xsuite.hub.HubSection
import dev.t4xsuite.hub.HubStore
import dev.t4xsuite.hub.StoreCatalogEntry
import dev.t4xsuite.hub.ToolEngine
import dev.t4xsuite.hub.FuzzCancellation
import dev.t4xsuite.hub.FuzzWordlist
import dev.t4xsuite.hub.FuzzResult
import dev.t4xsuite.hub.renderModuleIcon
import dev.t4xsuite.proxy.PlainHttpRequest
import dev.t4xsuite.proxy.ProxyExchange
import dev.t4xsuite.proxy.ProxyRuntime
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** Native Hub presentation. Parsing, storage, catalog checks and downloads stay on one owned worker. */
internal class HubUiController(
    private val activity: ProxyActivity,
    private val onRepeaterPayload: (String) -> Unit,
    private val onLoadIntruder: (List<String>) -> Unit,
    private val onRepeaterDraft: (String) -> Unit,
) {
    companion object {
        const val IMPORT_REQUEST = 6202
        const val SAVE_TEXT_REQUEST = 6203
        const val WORDLIST_REQUEST = 6204
        private const val BG = 0xFF080A0E.toInt()
        private const val SURFACE_DARK = 0xFF0F141D.toInt()
        private const val SURFACE = 0xFF141922.toInt()
        private const val STROKE = 0xFF232B38.toInt()
        private const val FG = 0xFFF2F4F7.toInt()
        private const val SECONDARY = 0xFFC5D0DC.toInt()
        private const val MUTED = 0xFF8E9BAE.toInt()
        private const val GOLD = 0xFFD6B56D.toInt()
        private const val RED = 0xFFCC5652.toInt()
        private const val EMERALD = 0xFF76C182.toInt()
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "t4xsuite-hub-worker").apply { isDaemon = true }
    }
    private val store = HubStore(activity.applicationContext)
    private val dialogs = linkedSetOf<AlertDialog>()
    private var pending: Future<*>? = null
    @Volatile private var alive = true
    private var section = HubSection.TOOLS
    private var modules: List<HubModule> = emptyList()
    private var catalog: List<StoreCatalogEntry> = emptyList()
    private var updates: Map<String, StoreCatalogEntry> = emptyMap()
    private var hubScrollView: ScrollView? = null
    private var uploadFooter: TextView? = null
    private var moduleHost: LinearLayout? = null
    private var searchQuery = ""
    private var searchField: EditText? = null
    private var clearance = 0
    private val sectionButtons = linkedMapOf<HubSection, SectionButton>()
    private val colorEvaluator = ArgbEvaluator()
    private var storeDialog: AlertDialog? = null
    private var storeStatus: TextView? = null
    private var storeDiagnostic: TextView? = null
    private var storeStatusDot: View? = null
    private var storeRows: LinearLayout? = null
    private var storeRefreshTarget: FrameLayout? = null
    private var storeRefreshLabel: TextView? = null
    private var storeSearchField: EditText? = null
    private val storeFilterTargets = linkedMapOf<String, TextView>()
    private var storeFilter = "All"
    private var storeQuery = ""
    private var storeSyncing = false
    private var storeHasSynced = false
    private val busyIds = mutableSetOf<String>()
    private val runnerScopes = mutableMapOf<AlertDialog, RunnerScope>()
    private var pendingTextSave: PendingTextSave? = null
    private var pendingWordlist: PendingWordlist? = null
    private val miniApps = linkedSetOf<WebView>()

    private class RunnerScope(val parent: RunnerScope? = null) {
        val cancelled = AtomicBoolean(false)
        val jobs = linkedSetOf<Future<*>>()
        val resources = FuzzCancellation()
        /** Fresh for every opened runner; failed lookups refund their reservation. */
        val crtQuota = HubEngine.CrtLookupQuota()
        @Volatile var wordlist: Pair<String, FuzzWordlist>? = null
        private var analysis: RunnerScope? = null
        @Synchronized fun add(job: Future<*>) { jobs += job; if (cancelled.get()) job.cancel(true) }
        @Synchronized fun forget(job: Future<*>) { jobs.remove(job) }
        @Synchronized fun cancelAnalysis() { analysis?.cancel(); analysis = null }
        @Synchronized fun startAnalysis(): RunnerScope {
            cancelAnalysis()
            return RunnerScope(this).also { analysis = it; if (cancelled.get()) it.cancel() }
        }
        @Synchronized fun cancel() {
            cancelled.set(true); resources.cancel(); wordlist = null
            crtQuota.reset()
            cancelAnalysis(); jobs.toList().forEach { it.cancel(true) }; jobs.clear()
        }
    }

    private data class PendingTextSave(val scope: RunnerScope, val content: String)
    private data class PendingWordlist(val scope: RunnerScope, val result: java.util.concurrent.CompletableFuture<Uri?>)

    private class SectionButton(
        val target: FrameLayout, val surface: HubSurface, val caption: TextView, val icon: ImageView,
        var progress: Float = 0f, var animator: ValueAnimator? = null,
    )

    /** Local, unblurred surface: independent base/smoke layers and a fractional-pixel gradient rim. */
    internal class HubSurface(
        var fill: Int, private val radius: Float, var rimStart: Int, var rimEnd: Int,
        var rimWidth: Float, private val smoke: IntArray? = null,
    ) : Drawable() {
        var overlay: Int = Color.TRANSPARENT
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var drawableAlpha = 255

        override fun draw(canvas: Canvas) {
            rect.set(bounds)
            paint.style = Paint.Style.FILL
            paint.shader = null
            paint.color = fill
            paint.alpha = Color.alpha(fill) * drawableAlpha / 255
            canvas.drawRoundRect(rect, radius, radius, paint)
            if (overlay != Color.TRANSPARENT) {
                paint.color = overlay
                paint.alpha = Color.alpha(overlay) * drawableAlpha / 255
                canvas.drawRoundRect(rect, radius, radius, paint)
            }
            paint.color = Color.WHITE
            paint.alpha = drawableAlpha
            smoke?.let {
                paint.shader = LinearGradient(rect.left, rect.top, rect.right, rect.bottom, it, null, Shader.TileMode.CLAMP)
                canvas.drawRoundRect(rect, radius, radius, paint)
            }
            rect.inset(rimWidth / 2f, rimWidth / 2f)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = rimWidth
            paint.shader = LinearGradient(rect.left, rect.top, rect.right, rect.bottom, rimStart, rimEnd, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, (radius - rimWidth / 2f).coerceAtLeast(0f), (radius - rimWidth / 2f).coerceAtLeast(0f), paint)
            paint.shader = null
        }

        override fun setAlpha(alpha: Int) { drawableAlpha = alpha; invalidateSelf() }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
        @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun createPage(): View {
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }
        val scroll = ScrollView(activity).apply {
            clipToPadding = false
            isFillViewport = false
            addView(body, FrameLayout.LayoutParams(-1, -2))
        }
        hubScrollView = scroll
        val header = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
        }
        header.addView(label("HUB", 20, FG, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(headerActionTarget("Import .t4x", "upload", true, ::pickModule), LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(4) })
        header.addView(headerActionTarget("Store", "shop", false, ::openStore), LinearLayout.LayoutParams(-2, dp(48)))
        body.addView(header, params())

        val segments = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        HubSection.values().forEach { item ->
            val segment = segmentButton(item)
            sectionButtons[item] = segment
            segments.addView(segment.target, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                if (item != HubSection.WIKI) marginEnd = dp(6)
            })
        }
        body.addView(segments, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })

        val searchHost = FrameLayout(activity).apply { minimumHeight = dp(48) }
        val searchSurface = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(4), 0)
            background = searchBackground(false)
        }
        val searchIconId = activity.resources.getIdentifier("ic_liquid_search", "drawable", activity.packageName)
        searchSurface.addView(ImageView(activity).apply {
            setImageDrawable(activity.getDrawable(searchIconId)?.mutate())
            imageTintList = android.content.res.ColorStateList.valueOf(GOLD)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = null
        }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(7) })
        var clearButton: TextView? = null
        val search = EditText(activity).apply {
            textSize = 13f
            setTextColor(FG)
            setHintTextColor(0xFF8E9BAE.toInt())
            hint = "Search tools..."
            maxLines = 1
            setSingleLine(true)
            includeFontPadding = false
            background = null
            setPadding(0, 0, 0, 0)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setOnFocusChangeListener { _, focused -> searchSurface.background = searchBackground(focused) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString().orEmpty()
                    clearButton?.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
                    showModules()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        searchField = search
        searchSurface.addView(search, LinearLayout.LayoutParams(0, -1, 1f))
        val clearSearch = TextView(activity).apply {
            text = "×"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(SECONDARY)
            contentDescription = "Clear Hub search"
            minWidth = dp(48)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { search.setText(""); search.requestFocus() }
        }
        clearButton = clearSearch
        searchHost.addView(searchSurface, FrameLayout.LayoutParams(-1, dp(42), Gravity.CENTER))
        // The entire 48dp row focuses the editor; clear keeps its own 48dp touch target.
        searchHost.setOnClickListener {
            search.requestFocus()
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .showSoftInput(search, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        searchHost.addView(clearSearch,
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL))
        search.setPadding(0, 0, dp(48), 0)
        body.addView(searchHost, params(top = 10))

        moduleHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(moduleHost, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            weight = 0f
            topMargin = dp(8)
        })
        paintSegments()
        showModules()
        submit {
            val loaded = store.loadModules()
            val cache = store.loadStoreCache()
            val available = cache?.entries.orEmpty()
            main.post {
                if (!alive) return@post
                modules = loaded
                catalog = available
                updates = HubEngine.findAvailableUpdates(modules, catalog)
                showModules()
            }
        }
        val footer = TextView(activity).apply {
            text = "Upload your own .t4x tool here"
            textSize = 12f
            setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.ITALIC)
            paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
            setTextColor(0xFFD6B56D.toInt())
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            minHeight = dp(48)
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            contentDescription = "Upload your own .t4x tool here on GitHub"
            background = null
            isClickable = true
            isFocusable = true
            setOnClickListener {
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/tausifzaman/T4xSuite")))
                }.onFailure { toast("No browser available to open GitHub.") }
            }
        }
        uploadFooter = footer
        val page = FrameLayout(activity).apply {
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
            addView(footer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        }
        footer.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) setDockClearance(clearance)
        }
        setDockClearance(clearance)
        return page
    }

    fun setDockClearance(value: Int) {
        clearance = value.coerceAtLeast(0)
        val footer = uploadFooter ?: return
        val bottom = clearance + if (clearance > 0) dp(8) else 0
        (footer.layoutParams as FrameLayout.LayoutParams).let { params ->
            if (params.bottomMargin != bottom) { params.bottomMargin = bottom; footer.layoutParams = params }
        }
        val padding = bottom + maxOf(dp(48), footer.height) + dp(8)
        hubScrollView?.let { scroll ->
            if (scroll.paddingBottom != padding) scroll.setPadding(0, 0, 0, padding)
        }
    }

    fun handleBack(): Boolean {
        val dialog = dialogs.lastOrNull { it.isShowing } ?: return false
        dialog.dismiss()
        return true
    }

    fun onPause() { paintSegments(); miniApps.toList().forEach { runCatching { it.onPause() } } }
    fun onResume() { miniApps.toList().forEach { runCatching { it.onResume() } } }

    fun onDocumentResult(resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (resultCode != android.app.Activity.RESULT_OK || uri?.scheme != "content") return
        submit {
            try {
                val displayName = activity.contentResolver.query(
                    uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                )?.use { cursor ->
                    val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
                }
                if (displayName?.endsWith(".t4x", ignoreCase = true) != true) {
                    main.post { if (alive) Toast.makeText(activity, "Please select a .t4x module file.", Toast.LENGTH_LONG).show() }
                    return@submit
                }
                val raw = activity.contentResolver.openInputStream(uri)?.use(::readBounded)
                    ?: throw java.io.IOException("Document unavailable")
                val installed = store.importModule(raw)
                val all = store.loadModules()
                main.post {
                    if (!alive) return@post
                    modules = all
                    section = installed.section
                    updates = HubEngine.findAvailableUpdates(modules, catalog)
                    paintSegments(); showModules()
                    Toast.makeText(activity, "Installed '${installed.name}' into ${installed.section.label}", Toast.LENGTH_LONG).show()
                }
            } catch (_: Exception) {
                main.post { if (alive) Toast.makeText(activity, "Module import failed. Check that this is a valid, newer .t4x file.", Toast.LENGTH_LONG).show() }
            }
        }
    }

    fun onSaveDocumentResult(resultCode: Int, data: Intent?) {
        val pending = pendingTextSave ?: return
        pendingTextSave = null
        val uri = data?.data
        if (resultCode != android.app.Activity.RESULT_OK || uri?.scheme != "content" || pending.scope.cancelled.get()) return
        try {
            val job = worker.submit {
                try {
                    if (pending.scope.cancelled.get() || Thread.currentThread().isInterrupted) return@submit
                    val bytes = pending.content.toByteArray(StandardCharsets.UTF_8)
                    activity.contentResolver.openOutputStream(uri, "w")?.use { output ->
                        var offset = 0
                        while (offset < bytes.size) {
                            if (pending.scope.cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException()
                            val size = minOf(8192, bytes.size - offset)
                            output.write(bytes, offset, size); offset += size
                        }
                    } ?: throw java.io.IOException("Could not open selected document")
                    main.post { if (alive && !pending.scope.cancelled.get()) toast("Text file saved.") }
                } catch (_: Exception) { main.post { if (alive && !pending.scope.cancelled.get()) toast("Text file could not be saved.") } }
            }
            pending.scope.add(job)
        } catch (_: java.util.concurrent.RejectedExecutionException) { toast("Hub worker is shutting down.") }
    }

    fun onWordlistDocumentResult(resultCode: Int, data: Intent?) {
        val pending = pendingWordlist ?: return
        pendingWordlist = null
        val uri = data?.data?.takeIf { resultCode == android.app.Activity.RESULT_OK && it.scheme == "content" }
        pending.result.complete(if (pending.scope.cancelled.get()) null else uri)
    }

    fun close() {
        if (!alive) return
        alive = false
        pendingWordlist?.result?.complete(null)
        pendingWordlist = null
        pending?.cancel(true)
        worker.shutdownNow()
        dialogs.toList().forEach { runCatching { it.dismiss() } }
        runnerScopes.values.toList().forEach(RunnerScope::cancel)
        runnerScopes.clear()
        pendingTextSave?.scope?.cancel()
        pendingTextSave = null
        miniApps.toList().forEach { runCatching { it.stopLoading(); it.removeJavascriptInterface("T4x"); it.destroy() } }
        miniApps.clear()
        dialogs.clear()
        storeDialog = null
        storeStatus = null
        storeDiagnostic = null
        storeStatusDot = null
        storeRows = null
        storeRefreshTarget = null
        storeRefreshLabel = null
        storeSearchField = null
        storeFilterTargets.clear()
        storeSyncing = false
        sectionButtons.values.forEach { it.animator?.cancel() }
        sectionButtons.clear()
        searchField = null
        hubScrollView = null
        uploadFooter = null
        moduleHost = null
    }

    private fun pickModule() {
        try {
            activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "application/octet-stream"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/octet-stream"))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload"))
                }
            }, IMPORT_REQUEST)
        } catch (_: Exception) {
            Toast.makeText(activity, "No document picker is available.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun headerActionTarget(text: String, iconName: String, iconLeading: Boolean, action: () -> Unit): View {
        val target = FrameLayout(activity).apply {
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = text
            setOnClickListener { action() }
            LiquidMotion.press(this)
        }
        val visual = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            background = shape(SURFACE, 8, STROKE)
        }
        val drawableId = activity.resources.getIdentifier("ic_liquid_$iconName", "drawable", activity.packageName)
        val icon = ImageView(activity).apply {
            setImageDrawable(activity.getDrawable(drawableId)?.mutate())
            imageTintList = android.content.res.ColorStateList.valueOf(GOLD)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = null
        }
        val caption = label(text, 11, FG, bold = true)
        if (iconLeading) {
            visual.addView(icon, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(5) })
            visual.addView(caption, LinearLayout.LayoutParams(-2, -2))
        } else {
            visual.addView(caption, LinearLayout.LayoutParams(-2, -2))
            visual.addView(icon, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginStart = dp(5) })
        }
        target.addView(visual, FrameLayout.LayoutParams(-2, dp(32), Gravity.CENTER))
        return target
    }

    private fun segmentButton(item: HubSection): SectionButton {
        val surface = hubSurface(0xCC0E1219.toInt(), 20, 0xFF283140.toInt())
        val visual = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(6), 0, dp(6), 0)
            background = surface
        }
        val iconName = when (item) {
            HubSection.TOOLS -> "wrench"
            HubSection.PAYLOADS -> "play"
            HubSection.WIKI -> "book_bookmark"
        }
        val icon = ImageView(activity).apply {
            val id = activity.resources.getIdentifier("ic_liquid_$iconName", "drawable", activity.packageName)
            setImageDrawable(activity.getDrawable(id)?.mutate())
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        visual.addView(icon, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) })
        val caption = label(item.label, 13, SECONDARY, bold = true).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        visual.addView(caption, LinearLayout.LayoutParams(-2, -2))
        val target = FrameLayout(activity).apply {
            minimumHeight = dp(48)
            isFocusable = true
            isClickable = true
            contentDescription = "${item.label} modules"
            setOnClickListener {
                if (section == item) return@setOnClickListener
                section = item
                paintSegments(animate = true)
                showModules()
            }
            addView(visual, FrameLayout.LayoutParams(-1, dp(38), Gravity.CENTER))
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) { paintSegments() }
            })
        }
        return SectionButton(target, surface, caption, icon)
    }

    private fun paintSegments(animate: Boolean = false) {
        searchField?.hint = "Search ${section.label.lowercase()}..."
        sectionButtons.forEach { (item, button) ->
            val selected = item == section
            button.target.isSelected = selected
            button.animator?.cancel()
            button.animator = null
            val end = if (selected) 1f else 0f
            if (animate && button.target.isLaidOut && button.target.isAttachedToWindow && LiquidMotion.enabled(button.target)) {
                button.animator = ValueAnimator.ofFloat(button.progress, end).apply {
                    duration = 200L
                    interpolator = AccelerateDecelerateInterpolator()
                    addUpdateListener { paintSegment(button, it.animatedValue as Float) }
                    start()
                }
            } else {
                paintSegment(button, end)
            }
        }
    }

    private fun paintSegment(button: SectionButton, progress: Float) {
        fun blend(from: Int, to: Int) = colorEvaluator.evaluate(progress, from, to) as Int
        button.progress = progress
        button.surface.apply {
            fill = blend(0xCC0E1219.toInt(), 0xFF111318.toInt())
            overlay = blend(0x00D6B56D, 0x26D6B56D)
            rimStart = blend(0xFF283140.toInt(), GOLD)
            rimEnd = blend(0xFF283140.toInt(), 0x66D6B56D)
            rimWidth = (1f + .2f * progress) * activity.resources.displayMetrics.density
            invalidateSelf()
        }
        button.caption.setTextColor(blend(SECONDARY, FG))
        button.icon.imageTintList = android.content.res.ColorStateList.valueOf(blend(SECONDARY, GOLD))
    }

    private fun searchBackground(focused: Boolean) = hubSurface(
        0xFF0D1016.toInt(), 21, if (focused) GOLD else 0x55D6B56D,
        strokeWidth = if (focused) 1.5f else 1f,
    )

    private fun hubSurface(fill: Int, radius: Int, rimStart: Int, rimEnd: Int = rimStart,
                           strokeWidth: Float = 1f, smoke: IntArray? = null) = HubSurface(
        fill, dp(radius).toFloat(), rimStart, rimEnd, strokeWidth * activity.resources.displayMetrics.density, smoke,
    )

    private fun showModules() {
        val host = moduleHost ?: return
        host.removeAllViews()
        val query = searchQuery.trim()
        val selected = HubEngine.filterModules(modules, section, query)
        if (selected.isEmpty()) {
            val message = if (query.isEmpty()) "No ${section.label.lowercase()} modules yet. Import a .t4x file or browse the Store."
                else "No ${section.label.lowercase()} modules match your search."
            host.addView(label(message, 13, SECONDARY), params(top = 8))
            return
        }
        selected.chunked(2).forEachIndexed { rowIndex, rowModules ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            rowModules.forEachIndexed { index, module ->
                row.addView(moduleCard(module), LinearLayout.LayoutParams(0, dp(228), 1f).apply {
                    if (index == 0) marginEnd = dp(8)
                })
            }
            if (rowModules.size == 1) {
                row.addView(View(activity).apply { visibility = View.INVISIBLE }, LinearLayout.LayoutParams(0, 1, 1f))
            }
            host.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                weight = 0f
                topMargin = dp(if (rowIndex == 0) 0 else 10)
            })
        }
    }

    private fun moduleCard(module: HubModule): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(12))
            background = hubSurface(0xFF0B0E14.toInt(), 16, 0x78D6B56D, 0xFF2E3644.toInt(),
                smoke = intArrayOf(0x26D6B56D, 0x10D6B56D, 0x05080A0E))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                when (module.section) {
                    HubSection.WIKI -> showWiki(module)
                    HubSection.PAYLOADS -> showPayloadPack(module)
                    HubSection.TOOLS -> openToolRunner(module)
                }
            }
        }
        val iconFrame = FrameLayout(activity).apply {
            background = hubSurface(0xFF141820.toInt(), 12, 0x88D6B56D.toInt(), strokeWidth = 1.2f)
        }
        iconFrame.addView(ImageView(activity).apply {
            setImageDrawable(renderModuleIcon(activity, module, dp(24)))
            imageTintList = android.content.res.ColorStateList.valueOf(GOLD)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "${module.name} icon"
        }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(iconFrame, LinearLayout.LayoutParams(dp(44), dp(44)))
        topRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        updates[module.id]?.let { entry ->
            topRow.addView(label("Update", 10, GOLD, bold = true).apply {
                setPadding(dp(6), dp(3), dp(6), dp(3)); background = hubSurface(0x3323220F, 10, 0x66D6B56D)
                contentDescription = "Update available: version ${entry.version}"
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
        topRow.addView(label(">", 18, GOLD, bold = true).apply {
            gravity = Gravity.CENTER
            background = hubSurface(0xFF141820.toInt(), 14, 0x66D6B56D)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(28), dp(28)))
        card.addView(topRow, params())
        card.addView(label(module.name, 14, FG, bold = true).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        }, params(top = 10))
        card.addView(label(module.description, 12, 0xFFB8C4D2.toInt()).apply {
            maxLines = 5; ellipsize = TextUtils.TruncateAt.END
        }, params(top = 6))
        card.addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f))
        val credit = SpannableStringBuilder("by ${module.author} · v${module.version}")
        val versionStart = credit.indexOf(" · v").coerceAtLeast(0)
        if (versionStart > 0) credit.setSpan(ForegroundColorSpan(0xFF8E9BAE.toInt()), versionStart, credit.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        footer.addView(label(credit, 11, GOLD).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (!module.builtIn) {
            footer.addView(ImageButton(activity).apply {
                setImageResource(android.R.drawable.ic_menu_delete)
                imageTintList = android.content.res.ColorStateList.valueOf(RED)
                scaleType = ImageView.ScaleType.FIT_CENTER
                backgroundTintList = null
                background = object : android.graphics.drawable.InsetDrawable(
                    shape(0xFF161215.toInt(), 6, 0xFF4A2528.toInt()), dp(13), dp(13), dp(13), dp(13)) {
                    override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
                }
                minimumWidth = dp(48); minimumHeight = dp(48)
                setPadding(dp(17.5f), dp(17.5f), dp(17.5f), dp(17.5f))
                elevation = 0f; stateListAnimator = null
                contentDescription = "Delete ${module.name}"
                isFocusable = true
                isClickable = true
                setOnClickListener { confirmDelete(module) }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        // Reserve the same footer height for built-in and imported cards.
        card.addView(footer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
        return card
    }

    private fun confirmDelete(module: HubModule) {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = shape(SURFACE_DARK, 14, STROKE)
        }
        card.addView(label("Delete module?", 17, FG, bold = true), params(bottom = 10))
        card.addView(label("Remove '${module.name}' from this device? Built-in content, if any, will remain available.", 13, SECONDARY), params(bottom = 12))
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val dialog = AlertDialog.Builder(activity).setView(card).create()
        actions.addView(actionButton("Cancel", false) { dialog.dismiss() }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        actions.addView(actionButton("Delete", false) {
            dialog.dismiss()
            submit {
                val removed = runCatching { store.removeModule(module.id) }.getOrDefault(false)
                val loaded = store.loadModules()
                main.post {
                    if (!alive) return@post
                    modules = loaded
                    updates = HubEngine.findAvailableUpdates(modules, catalog)
                    showModules()
                    if (!removed) toast("Module could not be removed.")
                }
            }
        }.apply { setTextColor(RED) }, LinearLayout.LayoutParams(0, dp(48), 1f))
        card.addView(actions, params())
        track(dialog)
        dialog.show()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }

    private fun openToolRunner(module: HubModule) {
        when (module.engine) {
            ToolEngine.HTTP_PROBE -> showHttpProbeRunner(module)
            ToolEngine.REGEX_EXTRACT -> showRegexRunner(module)
            ToolEngine.HTML_APP -> showHtmlAppRunner(module)
            null -> showCardDialog(module.name, label("This tool has no supported runner.", 13, SECONDARY))
        }
    }

    private fun showHttpProbeRunner(module: HubModule) {
        val scope = RunnerScope()
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(label("Target URL", 12, SECONDARY, true), params(bottom = 5))
        val target = inputField("https://example.com", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI)
        content.addView(target, params(bottom = 8))
        content.addView(label("Recent History hosts · tap to use", 11, SECONDARY), params(bottom = 4))
        val recent = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        content.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(recent, FrameLayout.LayoutParams(-2, -2))
        }, LinearLayout.LayoutParams(-1, dp(52)))
        val start = actionButton("Start Scan", true) {}
        val progress = label("Ready · ${module.paths.size} paths · 0 hits", 12, GOLD)
        content.addView(start, params(top = 5, bottom = 6))
        content.addView(progress, params(bottom = 8))
        val hits = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(label("Matches", 13, FG, true), params(bottom = 4))
        content.addView(hits, params())
        var running = false
        var generation = 0
        var task: Future<*>? = null
        fun stop() {
            if (!running) return
            running = false; generation++; task?.cancel(true); task = null
            start.text = "Start Scan"
            progress.text = "Stopped · ${module.paths.size} paths configured"
        }
        start.setOnClickListener {
            if (running) { stop(); return@setOnClickListener }
            val raw = target.text?.toString()?.trim().orEmpty()
            val normalized = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) raw else "https://$raw"
            if (runCatching { URI(normalized).let { it.scheme in setOf("http", "https") && !it.host.isNullOrBlank() && it.rawUserInfo == null } }.getOrDefault(false).not()) {
                progress.text = "Enter a valid HTTP(S) target URL."; return@setOnClickListener
            }
            running = true; generation++; val run = generation; hits.removeAllViews()
            start.text = "Stop"; progress.text = "Checked 0 / ${module.paths.size} · 0 hits"
            try {
                task = worker.submit {
                    try {
                        HubEngine.runHttpProbe(normalized, module, { scope.cancelled.get() || Thread.currentThread().isInterrupted },
                            onHit = { hit -> main.post {
                                if (!alive || scope.cancelled.get() || generation != run) return@post
                                val row = LinearLayout(activity).apply {
                                    orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(7), dp(8), dp(7)); background = shape(BG, 8, STROKE)
                                }
                                val codeColor = if (hit.status == 200) 0xFF76C182.toInt() else if (hit.status == 403) GOLD else SECONDARY
                                row.addView(label("[${hit.status}] ${hit.path}", 12, codeColor, true), params())
                                val sizeText = when {
                                    hit.responseSizeIsDeclared -> "${hit.responseSize} bytes"
                                    hit.responseSize >= 0 -> "${hit.responseSize} bytes sampled · 4 KiB prefix cap"
                                    else -> "size unavailable"
                                }
                                row.addView(label(sizeText, 11, SECONDARY), params(top = 3))
                                row.addView(actionButton("Send to Repeater", false) {
                                    requestForUrl(hit.url)?.let { draftFromRunner(scope, it) } ?: toast("This result cannot be drafted as an HTTP request.")
                                }, params(top = 3))
                                hits.addView(row, params(bottom = 5))
                            } },
                            onProgress = { checked, total, count -> main.post {
                                if (alive && !scope.cancelled.get() && generation == run) progress.text = "Checked $checked / $total · $count hits"
                            } })
                        main.post { if (alive && generation == run) { running = false; task = null; start.text = "Start Scan" } }
                    } catch (failure: Exception) {
                        main.post { if (alive && !scope.cancelled.get() && generation == run) {
                            running = false; task = null; start.text = "Start Scan"
                            progress.text = failure.message?.take(180) ?: "Scan failed."
                        } }
                    }
                }.also(scope::add)
            } catch (_: java.util.concurrent.RejectedExecutionException) { running = false; start.text = "Start Scan"; progress.text = "Hub worker is busy." }
        }
        loadRecentHosts(scope) { hosts ->
            if (!alive || scope.cancelled.get()) return@loadRecentHosts
            hosts.take(12).forEach { (scheme, host) ->
                val chip = actionButton(host, false) { target.setText("$scheme://$host/") }
                recent.addView(chip, LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(5) })
            }
            if (hosts.isEmpty()) recent.addView(label("No captured hosts yet", 11, SECONDARY).apply { gravity = Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(-2, dp(48)))
        }
        showRunnerDialog(module.name, content, scope, onDismiss = { running = false; task?.cancel(true); task = null })
    }

    private fun showRegexRunner(module: HubModule) {
        val scope = RunnerScope()
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val tabs = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val pane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val status = label("Choose a source to analyze.", 12, SECONDARY)
        val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val tabNames = listOf("Website URL", "JS URL List", "From History")
        val tabButtons = tabNames.map { name -> actionButton(name, false) {} }
        tabButtons.forEachIndexed { index, chip ->
            tabs.addView(chip, LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (index > 0) marginStart = dp(4) })
        }
        content.addView(tabs, params(bottom = 8))
        content.addView(pane, params())
        content.addView(status, params(top = 8, bottom = 6))
        content.addView(label("Findings", 13, FG, true), params(bottom = 4))
        content.addView(results, params())
        var mode = 0
        fun setMode(selected: Int) {
            scope.cancelAnalysis()
            mode = selected; pane.removeAllViews(); results.removeAllViews()
            status.text = "Choose a source to analyze."
            tabButtons.forEachIndexed { index, button -> button.background = shape(if (index == selected) 0x3323220F else SURFACE, 8, if (index == selected) GOLD else STROKE); button.setTextColor(if (index == selected) GOLD else SECONDARY) }
            when (selected) {
                0 -> {
                    pane.addView(label("Website URL · HTML is limited to 1 MiB; at most 25 external scripts are fetched sequentially.", 11, SECONDARY), params(bottom = 5))
                    val url = inputField("https://example.com", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI)
                    pane.addView(url, params(bottom = 6))
                    pane.addView(actionButton("Analyze Website", true) {
                        val value = normalizeHttpUrl(url.text?.toString().orEmpty())
                        if (value == null) { status.text = "Enter a valid HTTP(S) URL."; return@actionButton }
                        analyzeWebsite(scope.startAnalysis(), module, value, status, results)
                    }, params())
                }
                1 -> {
                    pane.addView(label("One HTTP(S) .js URL per line · maximum 25 URLs · redirects are not followed.", 11, SECONDARY), params(bottom = 5))
                    val urls = inputField("https://example.com/app.js", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_VARIATION_URI).apply {
                        minHeight = dp(112); gravity = Gravity.TOP or Gravity.START; setSingleLine(false)
                    }
                    pane.addView(urls, params(bottom = 6))
                    pane.addView(actionButton("Analyze URL List", true) {
                        val items = urls.text?.toString().orEmpty().lineSequence().map(String::trim).filter(String::isNotEmpty).distinct().toList()
                        if (items.isEmpty() || items.size > 25 || items.any { normalizeScriptUrl(it) == null }) { status.text = "Enter 1–25 valid HTTP(S) .js URLs."; return@actionButton }
                         analyzeUrlList(scope.startAnalysis(), module, items.map { normalizeScriptUrl(it)!! }, status, results)
                    }, params())
                }
                else -> {
                    pane.addView(label("Captured JavaScript responses are read lazily from History on the worker and analyzed offline.", 11, SECONDARY), params(bottom = 6))
                    val captures = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    pane.addView(captures, params())
                    status.text = "Loading JavaScript captures…"
                    submitRunner(scope) {
                        val rows = activity.hubHistorySnapshot().filter(::isJavaScriptCapture)
                        main.post {
                            if (!alive || scope.cancelled.get() || mode != 2) return@post
                            captures.removeAllViews()
                            if (rows.isEmpty()) status.text = "No captured .js / JavaScript responses found."
                            else {
                                status.text = "${rows.size} captured JavaScript responses · select one to analyze offline."
                                rows.take(100).forEach { row ->
                                    val bodyBytes = row.responseBodySpool?.length ?: row.responseBody.size
                                    val item = actionButton("${row.method} · ${row.target.take(100)} · $bodyBytes B", false) {
                                        if (row.responseBodySpooling) status.text = "History is still archiving this response. Try again shortly."
                                        else if (bodyBytes > HubLimits.MAX_REGEX_CONTENT_CHARS * 4L) status.text = "Captured JavaScript exceeds the 8 MiB read limit."
                                        else analyzeHistoryCapture(scope.startAnalysis(), module, row.id, status, results)
                                    }
                                    captures.addView(item, params(bottom = 4))
                                }
                                if (rows.size > 100) captures.addView(label("Showing first 100 matching captures.", 11, GOLD), params())
                            }
                        }
                    }
                }
            }
        }
        tabButtons.forEachIndexed { index, button -> button.setOnClickListener { setMode(index) } }
        setMode(0)
        showRunnerDialog(module.name, content, scope)
    }

    private fun analyzeWebsite(scope: RunnerScope, module: HubModule, pageUrl: String, status: TextView, results: LinearLayout) {
        results.removeAllViews(); status.text = "Fetching website HTML…"
        submitRunner(scope) {
            val findings = ArrayList<dev.t4xsuite.hub.ExtractFinding>()
            val html = fetchText(pageUrl, 1024 * 1024, scope)
            val scripts = HubEngine.extractScriptUrls(html, pageUrl, 25)
            var index = 0
            var skipped = 0
            for (inline in HubEngine.extractInlineScripts(html)) {
                if (scope.cancelled.get()) throw InterruptedException()
                addFindings(findings, HubEngine.runRegexExtract("${pageUrl.take(230)} · inline ${++index}", inline, module.regexRules))
            }
            scripts.forEachIndexed { scriptIndex, scriptUrl ->
                if (scope.cancelled.get()) throw InterruptedException()
                main.post { if (alive && !scope.cancelled.get()) status.text = "Fetching script ${scriptIndex + 1} / ${scripts.size}…" }
                val content = runCatching { fetchText(scriptUrl, HubLimits.MAX_REGEX_CONTENT_CHARS * 2, scope) }.getOrElse {
                    if (it is InterruptedException || scope.cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException()
                    skipped++; return@forEachIndexed
                }
                addFindings(findings, HubEngine.runRegexExtract(scriptUrl.take(256), content, module.regexRules))
            }
            publishFindings(scope, "Analyzed HTML and ${scripts.size - skipped} external scripts · $skipped skipped", findings, status, results)
        }
    }

    private fun analyzeUrlList(scope: RunnerScope, module: HubModule, urls: List<String>, status: TextView, results: LinearLayout) {
        results.removeAllViews(); status.text = "Fetching 0 / ${urls.size} scripts…"
        submitRunner(scope) {
            val findings = ArrayList<dev.t4xsuite.hub.ExtractFinding>()
            var skipped = 0
            urls.forEachIndexed { index, url ->
                if (scope.cancelled.get()) throw InterruptedException()
                main.post { if (alive && !scope.cancelled.get()) status.text = "Fetching ${index + 1} / ${urls.size} scripts…" }
                val content = runCatching { fetchText(url, HubLimits.MAX_REGEX_CONTENT_CHARS * 2, scope) }.getOrElse {
                    if (it is InterruptedException || scope.cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException()
                    skipped++; return@forEachIndexed
                }
                addFindings(findings, HubEngine.runRegexExtract(url.take(256), content, module.regexRules))
            }
            publishFindings(scope, "Analyzed ${urls.size - skipped} script sources · $skipped skipped", findings, status, results)
        }
    }

    private fun analyzeHistoryCapture(scope: RunnerScope, module: HubModule, id: Long, status: TextView, results: LinearLayout) {
        results.removeAllViews(); status.text = "Reading captured response offline…"
        submitRunner(scope) {
            val exchange = activity.hubReadHistory(id) ?: error("History capture is no longer retained.")
            val source = exchange.responseBody.toString(StandardCharsets.UTF_8)
            require(source.length <= HubLimits.MAX_REGEX_CONTENT_CHARS) { "Captured JavaScript exceeds the 2 Mi character analysis limit." }
            val findings = HubEngine.runRegexExtract(exchange.target.take(256), source, module.regexRules)
            publishFindings(scope, "Analyzed captured response offline", findings, status, results)
        }
    }

    private fun publishFindings(scope: RunnerScope, summary: String, findings: List<dev.t4xsuite.hub.ExtractFinding>, status: TextView, results: LinearLayout) {
        main.post {
            if (!alive || scope.cancelled.get()) return@post
            status.text = "$summary · ${findings.size} findings"
            results.removeAllViews()
            if (findings.isEmpty()) { results.addView(label("No matches found.", 12, SECONDARY), params()); return@post }
            findings.take(200).groupBy { it.label }.forEach { (rule, grouped) ->
                results.addView(label("$rule · ${grouped.size}", 12, GOLD, true), params(top = 8, bottom = 4))
                grouped.forEach { finding ->
                    val row = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(7), dp(8), dp(7)); background = shape(BG, 8, STROKE) }
                    row.addView(label(finding.value, 12, FG).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }, params())
                    row.addView(label(finding.sourceName, 10, SECONDARY).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, params(top = 3))
                    val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    actions.addView(actionButton("Copy", false) { copyText("$rule finding", finding.value) }, LinearLayout.LayoutParams(0, dp(48), 1f))
                    if (rule.contains("endpoint", true) || rule.contains("api", true) || finding.value.startsWith("/" ) || finding.value.startsWith("http", true)) {
                        actions.addView(actionButton("Send to Repeater", false) {
                            requestForFinding(finding)?.let { draftFromRunner(scope, it) } ?: toast("This finding is not a valid HTTP endpoint.")
                        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(5) })
                    }
                    row.addView(actions, params(top = 3)); results.addView(row, params(bottom = 5))
                }
            }
            if (findings.size > 200) results.addView(label("Showing first 200 of ${findings.size} findings.", 11, GOLD), params(top = 6))
        }
    }

    private fun addFindings(destination: MutableList<dev.t4xsuite.hub.ExtractFinding>, incoming: List<dev.t4xsuite.hub.ExtractFinding>) {
        val remaining = HubLimits.MAX_FINDINGS - destination.size
        if (remaining > 0) destination.addAll(incoming.take(remaining))
    }

    private fun showHtmlAppRunner(module: HubModule) {
        val scope = RunnerScope()
        val targetHeight = (activity.resources.displayMetrics.heightPixels * 0.82f).toInt()
        val web = WebView(activity).apply {
            setBackgroundColor(0xFF080A0E.toInt())
            isFocusable = true
            isFocusableInTouchMode = true
            requestFocus()
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                // Explicitly disable both file URL privileges on older WebViews.
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                blockNetworkLoads = true
                setSupportMultipleWindows(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            addJavascriptInterface(HtmlAppBridge(scope), "T4x")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true.also {
                    // Two explicit outbound links only; documents never navigate inside the bridge WebView.
                    if (request?.isForMainFrame == true && request.hasGesture() && request.url.toString() in setOf(
                            "https://github.com/tausifzaman/T4xSuite/releases/latest",
                            "https://raw.githubusercontent.com/danielmiessler/SecLists/master/Discovery/Web-Content/raft-medium-directories.txt")) {
                        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                            .onFailure { toast("No browser available to open this link.") }
                    }
                }
                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true
                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: android.net.http.SslError?) { handler?.cancel() }
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    return blockedResource()
                }
            }
        }
        miniApps.add(web)
        showRunnerDialog(module.name, web, scope, scrollContent = false, targetHeight = targetHeight, onDismiss = {
            miniApps.remove(web)
            runCatching { web.stopLoading(); web.removeJavascriptInterface("T4x"); web.destroy() }
        })
        val policy = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; connect-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'\">"
        val source = module.htmlContent.orEmpty()
        // Establish the host policy before parsing any untrusted markup, even comments or malformed heads.
        val htmlContent = "<!doctype html><html><head>$policy</head><body>$source</body></html>"
        web.loadDataWithBaseURL("https://t4xsuite.local/", htmlContent, "text/html", "UTF-8", null)
    }

    private inner class HtmlAppBridge(private val scope: RunnerScope) {
        private val httpCalls = java.util.concurrent.atomic.AtomicInteger()
        private val fuzzBusy = AtomicBoolean(false)
        @Volatile private var fuzzRunId = ""
        @Volatile private var fuzzToken: FuzzCancellation? = null
        @Volatile private var fuzzResult: FuzzResult? = null
        @Volatile private var fuzzError: String? = null
        @Volatile private var fuzzJob: Future<*>? = null

        init {
            scope.resources.register {
                fuzzToken?.cancel(); fuzzJob?.cancel(true); fuzzResult = null; fuzzError = null
            }
        }

        @JavascriptInterface fun getAppInfo(): String = try {
            check(alive && !scope.cancelled.get()) { "Mini-app is closed." }
            val info = runCatching { activity.packageManager.getPackageInfo(activity.packageName, 0) }.getOrNull()
            JsonObject().apply {
                addProperty("ok", true); addProperty("versionName", info?.versionName ?: "1.6.0")
                addProperty("versionCode", info?.longVersionCode ?: 16L)
            }.toString()
        } catch (failure: Exception) { historyError(failure.message ?: "App info unavailable.") }

        @JavascriptInterface fun pickWordlistFile(): String {
            if (!alive || scope.cancelled.get()) return "{\"ok\":false,\"cancelled\":true}"
            check(Looper.myLooper() != Looper.getMainLooper()) { "Picker cannot block the UI thread" }
            val result = java.util.concurrent.CompletableFuture<Uri?>()
            val registration = scope.resources.register { result.complete(null) }
            try {
                main.post {
                    if (!alive || scope.cancelled.get()) { result.complete(null); return@post }
                    if (pendingWordlist != null) { result.completeExceptionally(IllegalStateException("A wordlist picker is already pending.")); return@post }
                    scope.wordlist = null
                    pendingWordlist = PendingWordlist(scope, result)
                    try {
                        activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE); type = "text/plain"
                        }, WORDLIST_REQUEST)
                    } catch (_: Exception) {
                        pendingWordlist = null
                        result.completeExceptionally(IllegalStateException("No document picker is available."))
                    }
                }
                val uri = result.get() ?: return "{\"ok\":false,\"cancelled\":true}"
                return bridgeWorker(scope) {
                    val name = activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (column >= 0 && cursor.moveToFirst()) cursor.getString(column)?.take(160) else null
                    } ?: "wordlist.txt"
                    require(name.endsWith(".txt", true)) { "Select a .txt wordlist." }
                    val parsed = activity.contentResolver.openInputStream(uri)?.use { HubEngine.readFuzzWordlist(it, scope.resources) }
                        ?: error("Document unavailable.")
                    scope.resources.check()
                    val id = java.util.UUID.randomUUID().toString()
                    scope.wordlist = id to parsed
                    if (scope.cancelled.get()) { scope.wordlist = null; throw InterruptedException() }
                    JsonObject().apply {
                        addProperty("ok", true); addProperty("wordlistId", id); addProperty("name", name)
                        addProperty("count", parsed.words.size); addProperty("truncated", parsed.truncated)
                        addProperty("skippedWords", parsed.skippedWords)
                        add("preview", JsonArray().apply { parsed.words.take(50).forEach { add(it) } })
                    }.toString()
                }
            } catch (failure: Exception) {
                return if (scope.cancelled.get() || failure is InterruptedException) "{\"ok\":false,\"cancelled\":true}"
                    else historyError(failure.cause?.message ?: failure.message ?: "Wordlist import failed.")
            } finally { scope.resources.unregister(registration) }
        }

        /** Default is synchronous; start/poll/cancel keep a page responsive without extra bridge methods. */
        @JavascriptInterface fun fuzz(configJson: String): String = try {
            check(alive && !scope.cancelled.get()) { "Mini-app is closed." }
            val obj = HubEngine.parseFuzzEnvelope(configJson)
            val action = obj["action"]?.asString ?: "run"
            require(action in setOf("run", "start", "poll", "cancel")) { "Unknown fuzz action." }
            if (action == "poll" || action == "cancel") {
                require(obj.keySet().all { it in setOf("action", "runId") } && obj["runId"]?.asString == fuzzRunId && fuzzRunId.isNotEmpty()) { "Unknown fuzz run." }
                if (action == "cancel") fuzzToken?.cancel()
                fuzzSnapshot()
            } else {
                check(fuzzBusy.compareAndSet(false, true)) { "A fuzz run is already active." }
                try {
                    val imported = obj["wordlistId"]?.let { value ->
                        val list = scope.wordlist
                        require(value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString == list?.first) { "Wordlist expired; upload it again." }
                        list!!.second
                    }
                    val config = HubEngine.parseFuzzConfig(obj, imported?.words.orEmpty()).let {
                        it.copy(truncated = it.truncated || imported?.truncated == true,
                            skippedWords = it.skippedWords + (imported?.skippedWords ?: 0))
                    }
                    val token = FuzzCancellation(); fuzzToken = token
                    fuzzRunId = java.util.UUID.randomUUID().toString(); fuzzResult = null; fuzzError = null
                    val owner = scope.resources.register { token.cancel() }
                    if (action == "start") {
                        val job = object : java.util.concurrent.FutureTask<Unit>(java.util.concurrent.Callable {
                            try {
                                val result = HubEngine.runFuzz(config, token) { if (!scope.cancelled.get()) fuzzResult = it }
                                if (!scope.cancelled.get()) fuzzResult = result
                            } catch (failure: Exception) { if (!scope.cancelled.get()) fuzzError = failure.message?.take(300) ?: "Fuzz failed." }
                            finally { scope.resources.unregister(owner); fuzzBusy.set(false) }
                        }) {
                            override fun done() { scope.forget(this) }
                        }
                        fuzzJob = job; scope.add(job)
                        worker.execute(job)
                        fuzzSnapshot()
                    } else {
                        try { bridgeWorker(scope) { com.google.gson.Gson().toJson(HubEngine.runFuzz(config, token)) } }
                        finally { scope.resources.unregister(owner); fuzzBusy.set(false) }
                    }
                } catch (failure: Exception) { fuzzBusy.set(false); throw failure }
            }
        } catch (failure: Exception) { historyError(failure.message ?: "Fuzz failed.") }

        private fun fuzzSnapshot(): String {
            if (!fuzzBusy.get()) fuzzJob?.let { scope.forget(it); fuzzJob = null }
            val json = fuzzResult?.let { com.google.gson.Gson().toJsonTree(it).asJsonObject } ?: JsonObject().apply { addProperty("ok", true) }
            fuzzError?.let { json.addProperty("ok", false); json.addProperty("error", it) }
            json.addProperty("runId", fuzzRunId); json.addProperty("running", fuzzBusy.get())
            return json.toString()
        }

        @JavascriptInterface fun draftToRepeater(rawRequest: String) = toRepeater(rawRequest)

        @JavascriptInterface fun listHistoryJs(): String = try {
            bridgeWorker(scope) {
                val items = JsonArray()
                ProxyRuntime.history().asSequence().filter { row ->
                    HubEngine.isJavaScriptCapture(row.method, row.target, row.responseMime, responseHeader(row, "Content-Type"))
                }.take(250).forEach { row ->
                    if (scope.cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException()
                    items.add(JsonObject().apply {
                        addProperty("id", row.id); addProperty("domain", historyDomain(row.target))
                        addProperty("method", row.method); addProperty("status", row.status)
                        addProperty("url", row.target); addProperty("mime", row.responseMime)
                        addProperty("sizeBytes", row.responseBodySpool?.length ?: row.responseBody.size)
                    })
                }
                JsonObject().apply { addProperty("ok", true); add("items", items) }.toString()
            }
        } catch (failure: Exception) { historyError(failure.message ?: "History listing failed.") }

        @JavascriptInterface fun readHistoryJsBody(exchangeId: Long): String = try {
            bridgeWorker(scope) {
                val generation = ProxyRuntime.historyGeneration
                val row = ProxyRuntime.historyExchange(exchangeId) ?: error("History capture is no longer retained.")
                require(HubEngine.isJavaScriptCapture(row.method, row.target, row.responseMime, responseHeader(row, "Content-Type"))) {
                    "History capture is not JavaScript."
                }
                check(!row.responseBodySpooling) { "History is still archiving this response. Try again shortly." }
                val size = row.responseBodySpool?.length ?: row.responseBody.size
                require(size in 0..8 * 1024 * 1024) { "Captured JavaScript exceeds the 8 MiB read limit." }
                // Materialize only the response, not request bodies or sensitive request headers.
                val raw = row.responseBodySpool?.let { ProxyRuntime.loadBody(it) } ?: row.responseBody
                check(raw.size == size) { "History response body is unavailable." }
                val body = HubEngine.decodeJsResponseBytes(raw, responseHeader(row, "Content-Encoding"), maxChars = 1_048_576)
                check(generation == ProxyRuntime.historyGeneration && ProxyRuntime.historyExchange(exchangeId) === row) {
                    "History capture changed or is no longer retained."
                }
                check(alive && !scope.cancelled.get() && !Thread.currentThread().isInterrupted) { "Mini-app is closed." }
                JsonObject().apply {
                    addProperty("ok", true); addProperty("id", row.id)
                    addProperty("domain", historyDomain(row.target)); addProperty("url", row.target)
                    addProperty("body", body)
                }.toString()
            }
        } catch (failure: Exception) { historyError(failure.message ?: "History response read failed.") }

        private fun responseHeader(row: ProxyExchange, name: String): String? = row.responseHeaders.lineSequence()
            .firstOrNull { it.substringBefore(':').equals(name, ignoreCase = true) }?.substringAfter(':')?.trim()

        private fun historyDomain(url: String): String = runCatching { URI(url).host?.lowercase(java.util.Locale.ROOT) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: "unknown"

        private fun historyError(message: String): String = JsonObject().apply {
            addProperty("ok", false); addProperty("error", message.take(300))
        }.toString()

        @JavascriptInterface fun copy(text: String) {
            if (text.length > 256 * 1024) { main.post { toast("Clipboard limit: 256 KiB.") }; return }
            main.post { if (alive && !scope.cancelled.get()) copyText("Hub mini-app", text) }
        }

        @JavascriptInterface fun toRepeater(rawRequest: String) {
            if (rawRequest.length > PlainHttpRequest.MAX_HEAD + PlainHttpRequest.MAX_BODY || rawRequest.contains('\u0000')) return
            main.post { if (alive && !scope.cancelled.get()) draftFromRunner(scope, rawRequest) }
        }

        @JavascriptInterface fun saveTextFile(suggestedName: String, content: String) {
            if (content.toByteArray(StandardCharsets.UTF_8).size > 16 * 1024 * 1024) { main.post { toast("Text export exceeds 16 MiB.") }; return }
            val name = suggestedName.filter { it.isLetterOrDigit() || it in "._-" }.take(100).ifBlank { "t4xsuite-export.txt" }
            main.post {
                if (!alive || scope.cancelled.get() || pendingTextSave != null) { toast("A text export is already pending."); return@post }
                pendingTextSave = PendingTextSave(scope, content)
                try {
                    activity.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE); type = "text/plain"; putExtra(Intent.EXTRA_TITLE, name)
                    }, SAVE_TEXT_REQUEST)
                } catch (_: Exception) { pendingTextSave = null; toast("No document picker is available.") }
            }
        }

        @JavascriptInterface fun httpRequest(method: String, url: String, headersJson: String, body: String): String {
            if (httpCalls.incrementAndGet() > HubLimits.MAX_HTML_BRIDGE_HTTP_CALLS) return bridgeError("Mini-app HTTP request limit reached.")
            return try { bridgeWorker(scope) { executeBridgeHttp(scope, method, url, headersJson, body) } }
            catch (failure: Exception) { bridgeError(failure.message ?: "Request failed.") }
        }

        @JavascriptInterface fun fetchCrtSubdomains(apexDomain: String): String = try {
            // HubLimits.MAX_CRT_APP_CALLS is the per-runner completed-lookup allowance.
            require(scope.crtQuota.tryAcquire()) { "Mini-app certificate lookup limit reached for this runner." }
            try {
                bridgeWorker(scope) {
                    val names = HubEngine.fetchCrtSubdomains(apexDomain) { scope.cancelled.get() }
                    JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("count", names.size)
                        addProperty("truncated", names.size >= HubLimits.MAX_CRT_APP_NAMES)
                        add("subdomains", JsonArray().apply { names.forEach { add(it) } })
                    }.toString()
                }
            } catch (failure: Exception) {
                // A timeout/502 fallback failure is not a successful lookup and must not
                // make later searches hit the quota before the runner allowance is used.
                scope.crtQuota.refund()
                throw failure
            }
        } catch (failure: Exception) {
            JsonObject().apply { addProperty("ok", false); addProperty("count", 0); add("subdomains", JsonArray()); addProperty("error", failure.message?.take(300) ?: "Certificate lookup failed") }.toString()
        }

        private fun bridgeError(message: String) = JsonObject().apply {
            addProperty("status", 0); add("headers", JsonObject()); addProperty("body", ""); addProperty("error", message.take(300))
        }.toString()
    }

    private fun <T> bridgeWorker(scope: RunnerScope, action: () -> T): T {
        check(!scope.cancelled.get() && alive) { "Mini-app is closed." }
        val job = worker.submit(java.util.concurrent.Callable { if (scope.cancelled.get()) throw InterruptedException(); action() })
        scope.add(job)
        return try { job.get() } catch (failure: java.util.concurrent.ExecutionException) {
            throw IllegalStateException(failure.cause?.message?.take(300) ?: "Request failed.")
        } finally { scope.forget(job) }
    }

    private fun executeBridgeHttp(scope: RunnerScope, methodRaw: String, url: String, headersJson: String, body: String): String {
        return try {
            HubEngine.validateHtmlAppBridgeRequest(methodRaw, url, headersJson, body)
            val parsed = HubEngine.parseJson(headersJson.ifBlank { "{}" }, HubLimits.MAX_HTML_BRIDGE_HEADERS_BYTES)
            require(parsed.isJsonObject && parsed.asJsonObject.size() <= 64) { "Headers must be a JSON object with at most 64 entries." }
            val requestBody = body.toByteArray(StandardCharsets.UTF_8)
            val method = methodRaw.uppercase(java.util.Locale.ROOT)
            require(method in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")) { "Unsupported method." }
            require((method !in setOf("GET", "HEAD") || requestBody.isEmpty())) { "GET and HEAD requests cannot include a body." }
            val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                connection.connectTimeout = 8000; connection.readTimeout = 12000; connection.instanceFollowRedirects = false; connection.useCaches = false
                connection.requestMethod = method; connection.setRequestProperty("User-Agent", HubLimits.USER_AGENT)
                parsed.asJsonObject.entrySet().forEach { (key, value) ->
                    require(key.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,128}")) && key.lowercase() !in setOf("host", "content-length", "connection", "transfer-encoding", "proxy-authorization")) { "Invalid or restricted header." }
                    require(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Header values must be strings." }
                    val text = value.asString
                    require(text.none { it == '\r' || it == '\n' || it == '\u0000' }) { "Invalid header value." }
                    connection.setRequestProperty(key, text)
                }
                if (requestBody.isNotEmpty()) { connection.doOutput = true; connection.outputStream.use { it.write(requestBody) } }
                if (scope.cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException()
                val status = connection.responseCode
                val input = if (status >= 400) connection.errorStream else connection.inputStream
                val response = input?.use { readBounded(it, HubLimits.MAX_HTML_BRIDGE_RESPONSE_BYTES, scope) } ?: byteArrayOf()
                val result = JsonObject().apply {
                    addProperty("status", status)
                    val headers = JsonObject()
                    var headerBytes = 0
                    connection.headerFields.filterKeys { it != null }.forEach { (key, values) ->
                        headerBytes += key.toByteArray(StandardCharsets.UTF_8).size
                        values.orEmpty().forEach { headerBytes += it.toByteArray(StandardCharsets.UTF_8).size }
                        require(headerBytes <= HubLimits.MAX_HTML_BRIDGE_RESPONSE_HEADERS_BYTES) { "Response headers exceed 32 KiB." }
                        headers.add(key, JsonArray().apply { values.orEmpty().forEach { add(it) } })
                    }
                    add("headers", headers); addProperty("body", HubEngine.decodeUtf8(response)); add("error", com.google.gson.JsonNull.INSTANCE)
                }
                result.toString()
            } finally { connection.disconnect() }
        } catch (failure: Exception) {
            JsonObject().apply { addProperty("status", 0); add("headers", JsonObject()); addProperty("body", ""); addProperty("error", failure.message?.take(300) ?: "Request failed") }.toString()
        }
    }

    private fun blockedResource() = WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(ByteArray(0)))

    private fun showRunnerDialog(title: String, content: View, scope: RunnerScope, scrollContent: Boolean = true,
                                 targetHeight: Int? = null, onDismiss: () -> Unit = {}): AlertDialog {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            background = shape(SURFACE_DARK, 14, STROKE)
            // A weighted WebView needs a finite root height before the dialog's first measurement.
            if (targetHeight != null) layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, targetHeight)
        }
        var owned: AlertDialog? = null
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
        header.addView(label(title, 17, FG, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(actionButton("Close", false) { owned?.dismiss() }, LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(8) })
        card.addView(header, params(bottom = 10))
        val body = if (scrollContent) ScrollView(activity).apply { clipToPadding = false; addView(content, FrameLayout.LayoutParams(-1, -2)) } else content
        card.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val dialog = AlertDialog.Builder(activity).setView(card).create(); owned = dialog
        dialogs.add(dialog); runnerScopes[dialog] = scope
        dialog.setOnDismissListener {
            dialogs.remove(dialog); runnerScopes.remove(dialog); scope.cancel()
            onDismiss()
        }
        dialog.show()
        // HTML inputs are not native EditTexts, so AlertDialog may block their IME.
        if (content is WebView) dialog.window?.apply {
            clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            )
            @Suppress("DEPRECATION")
            setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            )
        }
        // AlertDialog may replace the supplied root params while attaching its custom view.
        if (targetHeight != null) card.layoutParams = card.layoutParams.apply { height = targetHeight }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.94f).toInt(),
                targetHeight ?: (activity.resources.displayMetrics.heightPixels * .84f).toInt())
        }
        return dialog
    }

    private fun inputField(hintText: String, inputType: Int) = android.widget.EditText(activity).apply {
        hint = hintText; this.inputType = inputType; textSize = 13f; setTextColor(FG); setHintTextColor(SECONDARY)
        minHeight = dp(48); setPadding(dp(10), dp(8), dp(10), dp(8)); background = shape(BG, 8, STROKE)
    }

    private fun submitRunner(scope: RunnerScope, task: () -> Unit) {
        if (!alive || scope.cancelled.get()) return
        try { scope.add(worker.submit { if (!scope.cancelled.get()) try { task() } catch (failure: Exception) {
            if (!scope.cancelled.get() && failure !is InterruptedException) main.post { if (alive && !scope.cancelled.get()) toast(failure.message?.take(180) ?: "Tool operation failed.") }
        } }) } catch (_: java.util.concurrent.RejectedExecutionException) { toast("Hub worker is busy.") }
    }

    private fun loadRecentHosts(scope: RunnerScope, publish: (List<Pair<String, String>>) -> Unit) = submitRunner(scope) {
        val hosts = activity.hubHistorySnapshot().mapNotNull { exchange ->
            runCatching { URI(exchange.target).takeIf { it.host != null }?.let { (if (exchange.isHttps) "https" else "http") to it.rawAuthority } }.getOrNull()
        }.distinct().take(24)
        main.post { if (alive && !scope.cancelled.get()) publish(hosts) }
    }

    private fun isJavaScriptCapture(exchange: ProxyExchange): Boolean {
        val path = runCatching { URI(exchange.target).path.orEmpty() }.getOrDefault("").lowercase(java.util.Locale.ROOT)
        return path.endsWith(".js") || exchange.responseMime.contains("javascript", true) || exchange.responseMime.contains("ecmascript", true)
    }

    private fun normalizeHttpUrl(raw: String): String? {
        val value = raw.trim().let { if (it.startsWith("http://", true) || it.startsWith("https://", true)) it else "https://$it" }
        return runCatching { HubEngine.normalizeHttpUrl(value) }.getOrNull()
    }

    private fun normalizeScriptUrl(raw: String): String? {
        val value = normalizeHttpUrl(raw) ?: return null
        return runCatching { URI(value).takeIf { it.path.orEmpty().endsWith(".js", true) }?.toASCIIString() }.getOrNull()
    }

    private fun fetchText(rawUrl: String, maxBytes: Int, scope: RunnerScope): String {
        val url = normalizeHttpUrl(rawUrl) ?: error("Invalid HTTP(S) URL.")
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = 8000; connection.readTimeout = 12000; connection.instanceFollowRedirects = false; connection.useCaches = false
            connection.setRequestProperty("User-Agent", HubLimits.USER_AGENT); connection.setRequestProperty("Accept-Encoding", "identity")
            require(connection.contentLengthLong <= maxBytes || connection.contentLengthLong < 0) { "Response exceeds ${maxBytes / 1024} KiB." }
            val code = connection.responseCode
            require(code in 200..299) { "HTTP $code while fetching source." }
            return connection.inputStream.use { HubEngine.decodeUtf8(readBounded(it, maxBytes, scope)) }
        } finally { connection.disconnect() }
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int, scope: RunnerScope): ByteArray {
        val output = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024)); val buffer = ByteArray(8192)
        while (true) {
            if (scope.cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException()
            val count = input.read(buffer); if (count < 0) break
            require(output.size() + count <= maxBytes) { "Response exceeds ${maxBytes / 1024} KiB." }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun requestForUrl(raw: String): String? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
        val target = uri.rawPath.orEmpty().ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
        return "GET ${uri.scheme}://${uri.rawAuthority}$target HTTP/1.1\r\nHost: ${uri.rawAuthority}\r\nConnection: close\r\n\r\n"
    }

    private fun draftFromRunner(scope: RunnerScope, rawRequest: String) {
        val owner = scope.parent ?: scope
        runnerScopes.entries.firstOrNull { it.value === owner }?.key?.dismiss()
        onRepeaterDraft(rawRequest)
    }

    private fun requestForFinding(finding: dev.t4xsuite.hub.ExtractFinding): String? {
        val destination = runCatching {
            val base = URI(finding.sourceName.substringBefore(" · inline"))
            val value = finding.value.trim().trim('"', '\'', '`')
            if (value.startsWith("http://", true) || value.startsWith("https://", true)) URI(value) else base.resolve(if (value.startsWith('/')) value else "/$value")
        }.getOrNull() ?: return null
        return requestForUrl(destination.toASCIIString())
    }

    private fun showWiki(module: HubModule) {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val source = module.contentMd.replace("\r\n", "\n")
        val lines = source.split('\n')
        val prose = StringBuilder()
        var inFence = false
        var code = StringBuilder()
        fun flushProse() {
            if (prose.isNotEmpty()) {
                content.addView(TextView(activity).apply {
                    text = markdown(prose.toString())
                    textSize = 13f
                    setTextColor(FG)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setTextIsSelectable(true)
                }, params(bottom = 8))
                prose.clear()
            }
        }
        fun flushCode() {
            val raw = code.toString().trimEnd('\n')
            val block = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = shape(BG, 8, STROKE)
            }
            block.addView(TextView(activity).apply {
                text = raw
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(SECONDARY)
                setTextIsSelectable(true)
            }, params())
            block.addView(actionButton("Copy", true) { copyText("Wiki code", raw) }, params(top = 6))
            content.addView(block, params(bottom = 10))
            code = StringBuilder()
        }
        lines.forEach { line ->
            if (line.trimStart().startsWith("```")) {
                if (inFence) flushCode() else flushProse()
                inFence = !inFence
            } else if (inFence) code.append(line).append('\n')
            else prose.append(line).append('\n')
        }
        if (inFence) flushCode() else flushProse()
        showCardDialog(module.name, content)
    }

    private fun markdown(source: String): CharSequence {
        val result = SpannableStringBuilder()
        source.lines().forEachIndexed { index, original ->
            if (index > 0) result.append('\n')
            var line = original
            var heading = 0
            for (level in 1..3) {
                val marker = "#".repeat(level) + " "
                if (line.startsWith(marker)) { heading = level; line = line.drop(marker.length); break }
            }
            if (line.startsWith("- ") || line.startsWith("* ")) line = "• " + line.drop(2)
            val begin = result.length
            appendInline(result, line)
            if (heading > 0 && result.length > begin) {
                result.setSpan(StyleSpan(Typeface.BOLD), begin, result.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                result.setSpan(RelativeSizeSpan(if (heading == 1) 1.2f else if (heading == 2) 1.12f else 1.06f), begin, result.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                result.setSpan(ForegroundColorSpan(GOLD), begin, result.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return result
    }

    private fun appendInline(out: SpannableStringBuilder, text: String) {
        var index = 0
        while (index < text.length) {
            val marker = when {
                text.startsWith("**", index) -> "**"
                text[index] == '`' -> "`"
                text[index] == '*' || text[index] == '_' -> text[index].toString()
                else -> ""
            }
            val end = if (marker.isEmpty()) -1 else text.indexOf(marker, index + marker.length)
            if (end > index + marker.length) {
                val start = out.length
                val value = text.substring(index + marker.length, end)
                out.append(value)
                when (marker) {
                    "**" -> out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    "`" -> {
                        out.setSpan(TypefaceSpan(Typeface.MONOSPACE), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(ForegroundColorSpan(GOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(BackgroundColorSpan(SURFACE), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    else -> out.setSpan(StyleSpan(Typeface.ITALIC), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                index = end + marker.length
            } else out.append(text[index++])
        }
    }

    private fun showPayloadPack(module: HubModule) {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var closePack: (() -> Unit)? = null
        content.addView(label("${module.category} · ${module.payloads.size} payloads", 12, GOLD), params(bottom = 8))
        content.addView(actionButton("Copy all", true) { copyText("${module.name} payloads", module.payloads.joinToString("\n")) }, params(bottom = 6))
        content.addView(actionButton("Load in Intruder", false) { closePack?.invoke(); onLoadIntruder(module.payloads) }, params(bottom = 10))
        module.payloads.forEachIndexed { index, payload ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            row.addView(TextView(activity).apply {
                text = payload
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(FG)
                setPadding(dp(9), dp(8), dp(9), dp(8))
                background = shape(BG, 7, STROKE)
                setTextIsSelectable(true)
            }, params())
            val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(payloadActionButton("Copy", false) { copyText("Payload ${index + 1}", payload) }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(5) })
            actions.addView(payloadActionButton("To Repeater", true) { closePack?.invoke(); onRepeaterPayload(payload) }, LinearLayout.LayoutParams(0, dp(48), 1f))
            row.addView(actions, params(top = 2))
            content.addView(row, params(bottom = 7))
        }
        val dialog = showCardDialog(module.name, content)
        closePack = { dialog.dismiss() }
    }

    private fun payloadActionButton(text: String, repeater: Boolean, action: () -> Unit): TextView =
        actionButton(text, false, action).apply {
            setTextColor(if (repeater) GOLD else SECONDARY)
            backgroundTintList = null
            background = object : android.graphics.drawable.InsetDrawable(
                shape(if (repeater) 0xFF1C1A14.toInt() else 0xFF141922.toInt(), 8,
                    if (repeater) 0x66D6B56D else 0xFF232B38.toInt()), 0, dp(9), 0, dp(9)) {
                override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
            }
            minimumHeight = dp(48)
            elevation = 0f
        }

    private fun openStore() {
        if (storeDialog?.isShowing == true) return
        storeFilter = "All"
        storeQuery = ""
        storeHasSynced = false
        val metrics = activity.resources.displayMetrics
        val narrow = metrics.widthPixels * .94f / metrics.density < 360f || activity.resources.configuration.fontScale > 1.2f
        val shortViewport = metrics.heightPixels * .84f / metrics.density < 560f || activity.resources.configuration.fontScale > 1.2f

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = shape(SURFACE_DARK, 16, STROKE)
        }
        val header = LinearLayout(activity).apply {
            gravity = if (narrow) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        val shopId = activity.resources.getIdentifier("ic_liquid_shop", "drawable", activity.packageName)
        header.addView(FrameLayout(activity).apply {
            background = shape(0xFF171A1C.toInt(), 11, GOLD)
            addView(ImageView(activity).apply {
                setImageDrawable(activity.getDrawable(shopId)?.mutate()?.also { it.setTint(GOLD) })
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = null
            }, FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(10) })
        val brand = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        brand.addView(label("T4X Module Store", 17, FG, bold = true), params())
        brand.addView(label("Verified GitHub catalog", 11, MUTED), params(top = 3))
        header.addView(brand, if (narrow) LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
            else LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(actionButton("Close", false) { storeDialog?.dismiss() }, LinearLayout.LayoutParams(-2, dp(48)).apply {
            if (narrow) gravity = Gravity.END else marginStart = dp(8)
        })
        card.addView(header, params(bottom = 12))

        val syncStrip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = shape(BG, 10, STROKE)
        }
        storeStatusDot = View(activity).apply { background = shape(MUTED, 8, MUTED) }
        syncStrip.addView(storeStatusDot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(8) })
        storeStatus = label("Syncing catalog...", 12, SECONDARY).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        syncStrip.addView(storeStatus, LinearLayout.LayoutParams(0, -2, 1f))
        storeRefreshTarget = FrameLayout(activity).apply {
            minimumWidth = dp(48); minimumHeight = dp(48)
            isFocusable = true; isClickable = true
            contentDescription = "Check Updates"
            setOnClickListener { refreshStore() }
            val visual = label("Check Updates", 12, BG, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(11), 0, dp(11), 0)
                background = shape(GOLD, 8, GOLD)
            }
            storeRefreshLabel = visual
            addView(visual, FrameLayout.LayoutParams(-2, dp(34), Gravity.CENTER))
            LiquidMotion.press(this)
        }
        syncStrip.addView(storeRefreshTarget, LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(6) })
        card.addView(syncStrip, params(bottom = 10))
        storeDiagnostic = label("", 12, RED).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        card.addView(storeDiagnostic, params(bottom = 8))

        storeSearchField = EditText(activity).apply {
            textSize = 12f
            setTextColor(FG); setHintTextColor(MUTED)
            hint = "Search store by name, author, or description..."
            maxLines = 1
            setSingleLine(true)
            filters = arrayOf(android.text.InputFilter.LengthFilter(4096))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(12), 0, dp(12), 0)
            background = shape(BG, 8, 0xFF2D3542.toInt())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    storeQuery = s?.toString().orEmpty().trim()
                    renderStoreRows()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        card.addView(storeSearchField, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(4) })

        val filterContent = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        storeFilterTargets.clear()
        listOf("All", "Tools", "Payloads", "Wiki", "Updates").forEach { name ->
            val chip = storeFilterChip(name)
            storeFilterTargets[name] = chip.second
            filterContent.addView(chip.first, LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(5) })
        }
        val filterScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            addView(filterContent, FrameLayout.LayoutParams(-2, dp(48)))
        }
        card.addView(filterScroll, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(8) })

        storeRows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        if (shortViewport) card.addView(storeRows, params())
        else card.addView(ScrollView(activity).apply {
            clipToPadding = false
            isFillViewport = false
            addView(storeRows, FrameLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        updateStoreFilterStyles()

        val dialogContent: View = if (shortViewport) ScrollView(activity).apply {
            isFillViewport = false
            addView(card, FrameLayout.LayoutParams(-1, -2))
        } else card
        val dialog = AlertDialog.Builder(activity).setView(dialogContent).create()
        storeDialog = dialog
        track(dialog)
        dialog.show()
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * .94f).toInt(),
                (activity.resources.displayMetrics.heightPixels * .84f).toInt())
        }
        renderStoreRows()
        // Refresh on every open; this also guarantees an uncached/empty catalog fetch starts immediately.
        refreshStore()
    }

    private fun refreshStore() {
        val requestedDialog = storeDialog ?: return
        if (storeSyncing) return
        storeSyncing = true
        setStoreStatus("Syncing catalog...", MUTED)
        storeDiagnostic?.visibility = View.GONE
        updateStoreRefreshButton()
        val installedSnapshot = modules
        submit {
            var cached: dev.t4xsuite.hub.StoreCache? = null
            try {
                cached = store.loadStoreCache()
                val cachedEntries = cached?.entries
                if (cachedEntries != null) main.post {
                    if (!alive || storeDialog !== requestedDialog || !requestedDialog.isShowing) return@post
                    catalog = cachedEntries
                    updates = HubEngine.findAvailableUpdates(modules, catalog)
                    renderStoreRows()
                }
                val result = store.refreshStoreIndex()
                val installed = store.loadModules()
                val available = HubEngine.findAvailableUpdates(installed, result.entries)
                main.post {
                    if (!alive || storeDialog !== requestedDialog || !requestedDialog.isShowing) return@post
                    modules = installed
                    catalog = result.entries
                    updates = available
                    storeSyncing = false
                    storeHasSynced = true
                    setStoreStatus("Synced · ${catalog.size} modules", EMERALD)
                    showModules()
                    updateStoreRefreshButton()
                    renderStoreRows()
                }
            } catch (error: Exception) {
                val lastGood = cached ?: runCatching { store.loadStoreCache() }.getOrNull()
                val installed = runCatching { store.loadModules() }.getOrDefault(installedSnapshot)
                main.post {
                    if (!alive || storeDialog !== requestedDialog || !requestedDialog.isShowing) return@post
                    modules = installed
                    if (lastGood != null) catalog = lastGood.entries
                    updates = HubEngine.findAvailableUpdates(modules, catalog)
                    storeSyncing = false
                    val diagnostic = storeErrorMessage(error)
                    if (lastGood != null && error is dev.t4xsuite.hub.StoreNetworkException) {
                        setStoreStatus("Cached offline · ${catalog.size} modules", MUTED)
                        storeDiagnostic?.text = diagnostic
                        storeDiagnostic?.visibility = View.VISIBLE
                    } else setStoreStatus(diagnostic, RED)
                    updateStoreRefreshButton()
                    renderStoreRows()
                    showModules()
                }
            }
        }
    }

    private fun renderStoreRows() {
        val rows = storeRows ?: return
        rows.removeAllViews()
        val query = storeQuery.lowercase(java.util.Locale.ROOT)
        val visible = catalog.filter { entry ->
            val update = updates.containsKey(entry.id)
            val categoryMatch = when (storeFilter) {
                "Tools" -> entry.section == HubSection.TOOLS
                "Payloads" -> entry.section == HubSection.PAYLOADS
                "Wiki" -> entry.section == HubSection.WIKI
                "Updates" -> update
                else -> true
            }
            categoryMatch && (query.isEmpty() || listOf(entry.name, entry.author, entry.description)
                .any { it.lowercase(java.util.Locale.ROOT).contains(query) })
        }
        if (visible.isEmpty()) {
            val message = when {
                catalog.isEmpty() && storeSyncing -> "Syncing catalog..."
                catalog.isEmpty() -> "Catalog is empty. Check back after the next store sync."
                else -> "No modules match this filter."
            }
            rows.addView(label(message, 12, MUTED).apply { setPadding(dp(2), dp(14), dp(2), dp(14)) }, params())
            return
        }
        visible.forEach { entry ->
            val local = modules.firstOrNull { it.id == entry.id && it.section == entry.section }
            val isUpdate = local != null && HubEngine.compareVersions(entry.version, local.version) > 0
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = hubSurface(0xFF0B0E14.toInt(), 12,
                    if (isUpdate) 0xFF3A3222.toInt() else 0xFF332D20.toInt(),
                    if (isUpdate) 0xFF3A3222.toInt() else STROKE,
                    smoke = intArrayOf(0x12D6B56D, 0x08D6B56D, 0x05080A0E))
            }
            val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val preview = entry.asModule()
            top.addView(FrameLayout(activity).apply {
                background = shape(0xFF141922.toInt(), 10, GOLD)
                addView(ImageView(activity).apply {
                    setImageDrawable(renderModuleIcon(activity, preview, dp(30)))
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    contentDescription = "${entry.name} icon"
                }, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(10) })
            val details = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
            val titleLine = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            titleLine.addView(label(entry.name, 14, FG, bold = true).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            titleLine.addView(storeBadge(entry.section.wire.uppercase(java.util.Locale.ROOT), 0xFF1F1B12.toInt(), GOLD),
                LinearLayout.LayoutParams(-2, dp(25)).apply { marginStart = dp(5) })
            details.addView(titleLine, params())
            val versionText = if (isUpdate) "v${local?.version} → v${entry.version}" else "v${entry.version}"
            val versionFill = if (isUpdate) 0xFF162D21.toInt() else 0xFF141922.toInt()
            val versionInk = if (isUpdate) EMERALD else MUTED
            details.addView(storeBadge(versionText, versionFill, versionInk), LinearLayout.LayoutParams(-2, dp(23)).apply { topMargin = dp(5) })
            top.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(top, params())
            row.addView(label(entry.description, 12, 0xFFB8C4D2.toInt()).apply {
                maxLines = 3; ellipsize = TextUtils.TruncateAt.END
            }, params(top = 9))
            val footer = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            footer.addView(label("by ${entry.author}", 11, MUTED).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            val installing = entry.id in busyIds
            val actionText = when { installing -> "Installing..."; isUpdate -> "Update"; local == null -> "Install"; else -> "Installed ✓" }
            val action = storeInstallButton(actionText, when {
                installing || local != null && !isUpdate -> "muted"
                isUpdate -> "update"
                else -> "install"
            }) { installEntry(entry) }
            action.isEnabled = !installing && (local == null || isUpdate)
            if (!action.isEnabled) action.alpha = .78f
            footer.addView(action, LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(8) })
            row.addView(footer, params(top = 8))
            rows.addView(row, params(bottom = 8))
        }
    }

    private fun storeFilterChip(name: String): Pair<FrameLayout, TextView> {
        val target = FrameLayout(activity).apply {
            minimumWidth = dp(48); minimumHeight = dp(48)
            isFocusable = true; isClickable = true
            contentDescription = "$name store filter"
            setOnClickListener { storeFilter = name; updateStoreFilterStyles(); renderStoreRows() }
            LiquidMotion.press(this)
        }
        val visual = label(name, 11, SECONDARY, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
        }
        target.addView(visual, FrameLayout.LayoutParams(-2, dp(30), Gravity.CENTER))
        return target to visual
    }

    private fun updateStoreFilterStyles() {
        storeFilterTargets.forEach { (name, chip) ->
            val active = name == storeFilter
            chip.setTextColor(if (active) GOLD else SECONDARY)
            chip.background = shape(if (active) 0xFF231E12.toInt() else 0xFF141922.toInt(), 15,
                if (active) GOLD else STROKE)
            chip.isSelected = active
        }
    }

    private fun storeBadge(text: String, fill: Int, ink: Int): TextView = label(text, 10, ink, bold = true).apply {
        gravity = Gravity.CENTER
        maxLines = 1
        maxWidth = dp(220)
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(7), 0, dp(7), 0)
        background = shape(fill, 7, if (ink == GOLD || ink == EMERALD) ink else STROKE)
    }

    private fun storeInstallButton(text: String, style: String, action: () -> Unit): TextView = label(text, 12, when (style) {
        "install" -> BG
        "update" -> EMERALD
        else -> MUTED
    }, bold = true).apply {
        gravity = Gravity.CENTER
        minWidth = dp(78); minHeight = dp(48)
        setPadding(dp(11), 0, dp(11), 0)
        background = when (style) {
            "install" -> shape(GOLD, 8, GOLD)
            "update" -> shape(0xFF162D21.toInt(), 8, EMERALD)
            else -> shape(0xFF141922.toInt(), 8, STROKE)
        }
        isFocusable = true; isClickable = true
        LiquidMotion.press(this)
        setOnClickListener { if (isEnabled) action() }
    }

    private fun setStoreStatus(text: String, color: Int) {
        storeStatus?.text = text
        storeStatus?.setTextColor(color)
        storeStatusDot?.background = shape(color, 8, color)
    }

    private fun updateStoreRefreshButton() {
        val text = when { storeSyncing -> "Syncing..."; storeHasSynced -> "Refresh"; else -> "Check Updates" }
        storeRefreshLabel?.text = text
        storeRefreshTarget?.contentDescription = text
        storeRefreshTarget?.isEnabled = !storeSyncing
        storeRefreshTarget?.alpha = if (storeSyncing) .58f else 1f
    }

    private fun storeErrorMessage(error: Throwable): String = when (error) {
        is dev.t4xsuite.hub.StoreHttpException -> "Store HTTP ${error.statusCode} · unable to load catalog"
        is dev.t4xsuite.hub.StoreCatalogFormatException -> "Catalog format error · check store/index.json · ${error.safeDetail}"
        is dev.t4xsuite.hub.StoreNetworkException -> "Network error · check connection and retry"
        else -> "Store storage error · unable to load catalog"
    }

    private fun installEntry(entry: StoreCatalogEntry) {
        if (!busyIds.add(entry.id)) return
        val requestedDialog = storeDialog
        renderStoreRows()
        submit {
            try {
                val url = URL("${HubLimits.DEFAULT_STORE_URL.trimEnd('/')}/${entry.path}")
                require(url.protocol == "https" && url.host == "raw.githubusercontent.com") { "Invalid Store host" }
                val connection = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
                val raw = try {
                    connection.connectTimeout = 8000
                    connection.readTimeout = 12000
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.setRequestProperty("User-Agent", HubLimits.USER_AGENT)
                    connection.setRequestProperty("Accept", "application/json")
                    require(connection.responseCode == HttpURLConnection.HTTP_OK) { "Module download failed" }
                    require(connection.contentLengthLong <= HubLimits.MAX_MODULE_BYTES) { "Module file too large" }
                    connection.inputStream.use(::readBounded)
                } finally { connection.disconnect() }
                val parsed = HubEngine.parseModule(raw, false)
                require(parsed.id == entry.id && parsed.section == entry.section && parsed.version == entry.version) { "Catalog/module metadata mismatch" }
                if (Thread.currentThread().isInterrupted || !alive) throw InterruptedException()
                store.importModule(raw)
                val installed = store.loadModules()
                main.post {
                    if (!alive) return@post
                    busyIds.remove(entry.id)
                    modules = installed
                    updates = HubEngine.findAvailableUpdates(modules, catalog)
                    toast("Installed '${parsed.name}' · v${parsed.version}")
                    renderStoreRows(); showModules()
                }
            } catch (_: Exception) {
                main.post {
                    if (!alive) return@post
                    busyIds.remove(entry.id)
                    if (storeDialog === requestedDialog) {
                        storeDiagnostic?.text = "Could not install module · retry or check module metadata"
                        storeDiagnostic?.visibility = View.VISIBLE
                    }
                    renderStoreRows()
                }
            }
        }
    }

    private fun StoreCatalogEntry.asModule() = HubModule(
        id = id, section = section, name = name, version = version, author = author,
        description = description, builtIn = false, iconSvg = iconSvg, iconBase64 = iconBase64,
    )

    private fun showCardDialog(title: String, content: View): AlertDialog {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            background = shape(SURFACE_DARK, 14, STROKE)
        }
        var ownedDialog: AlertDialog? = null
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
        header.addView(label(title, 17, FG, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(actionButton("Close", false) { ownedDialog?.dismiss() }, LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(8) })
        card.addView(header, params(bottom = 10))
        val scroll = ScrollView(activity).apply {
            clipToPadding = false
            isFillViewport = false
            addView(content, FrameLayout.LayoutParams(-1, -2))
        }
        card.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val dialog = AlertDialog.Builder(activity).setView(card).create()
        ownedDialog = dialog
        track(dialog)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val width = (activity.resources.displayMetrics.widthPixels * .94f).toInt()
            val height = (activity.resources.displayMetrics.heightPixels * .84f).toInt()
            setLayout(width, height)
        }
        return dialog
    }

    private fun track(dialog: AlertDialog) {
        dialogs.add(dialog)
        dialog.setOnDismissListener {
            dialogs.remove(dialog)
            if (storeDialog === dialog) {
                storeDialog = null; storeStatus = null; storeDiagnostic = null; storeStatusDot = null; storeRows = null
                storeRefreshTarget = null; storeRefreshLabel = null; storeSearchField = null
                storeFilterTargets.clear(); storeSyncing = false
            }
        }
    }

    private fun actionButton(text: String, primary: Boolean, action: () -> Unit): TextView = label(text, 12, if (primary) GOLD else SECONDARY, bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(10), 0, dp(10), 0)
        background = shape(if (primary) 0x3323220F else SURFACE, 8, if (primary) GOLD else STROKE)
        isFocusable = true
        isClickable = true
        LiquidMotion.press(this)
        setOnClickListener { action() }
    }

    private fun copyText(label: String, value: String) {
        if (value.toByteArray(Charsets.UTF_8).size > 256 * 1024) {
            toast("Clipboard limit: 256 KiB.")
            return
        }
        try {
            val clip = ClipData.newPlainText(label, value)
            clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            (activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(clip)
            toast("$label copied.")
        } catch (_: Exception) { toast("Clipboard unavailable.") }
    }

    private fun readBounded(input: java.io.InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val count = input.read(buffer)
            if (count < 0) break
            require(out.size() + count <= HubLimits.MAX_MODULE_BYTES) { "Module file too large" }
            out.write(buffer, 0, count)
        }
        return HubEngine.decodeUtf8(out.toByteArray())
    }

    private fun submit(task: () -> Unit) {
        if (!alive) return
        try { pending = worker.submit { if (alive) task() } }
        catch (_: java.util.concurrent.RejectedExecutionException) { }
    }

    private fun toast(value: String) = Toast.makeText(activity, value, Toast.LENGTH_SHORT).show()

    private fun label(value: CharSequence, size: Int, color: Int, bold: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        includeFontPadding = false
        if (bold) typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }

    private fun params(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        if (top != 0) topMargin = dp(top)
        if (bottom != 0) bottomMargin = dp(bottom)
    }

    private fun shape(fill: Int, radiusDp: Int, stroke: Int) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(radiusDp).toFloat(); setStroke(dp(1), stroke)
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + .5f).toInt()
    private fun dp(value: Float) = (value * activity.resources.displayMetrics.density + .5f).toInt()

}
