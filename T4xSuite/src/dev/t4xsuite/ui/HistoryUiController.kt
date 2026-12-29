package dev.t4xsuite.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Activity.RESULT_OK
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT as MATCH
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT as CONTENT
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.t4xsuite.proxy.ExchangeState
import dev.t4xsuite.proxy.ProxyExchange
import dev.t4xsuite.proxy.ProxyRuntime
import dev.t4xsuite.proxy.ProxySession
import dev.t4xsuite.proxy.RepeaterClient
import dev.t4xsuite.proxy.SessionImporter
import dev.t4xsuite.proxy.WorkbenchTools
import dev.t4xsuite.proxy.formatHistoryCounter
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** One History page per Activity. The host owns navigation and the shared workbench workers. */
internal class HistoryUiController(private val host: Host) {
    interface Host {
        val activity: Activity
        val liquid: LiquidUi
        val proxy: ProxyRuntime
        val caInstalled: Boolean
        val sessionAlive: AtomicBoolean
        val historyVisible: Boolean
        val searchWorker: ThreadPoolExecutor
        val toolWorker: Executor
        fun canPublishHistory(historyRenderEpoch: AtomicLong, epoch: Long): Boolean
        fun layout(top: Int): LinearLayout.LayoutParams
        fun methodPill(value: String, foreground: Int): TextView
        fun historyAiTrigger(): View
        fun showObsidianConfirmDialog(badge: String, badgeColor: Int, title: String, message: String,
                                      negativeLabel: String, positiveLabel: String, onPositive: () -> Unit)
        fun startActivityForResult(intent: Intent, requestCode: Int)
        fun toast(message: String)
        fun createChunkViewer(output: TextView, range: TextView?, container: ScrollView): DetailViewer
        fun showExchangeTools(exchange: ProxyExchange)
        fun openRepeaterDraft(rawRequest: String, scheme: String)
    }

    interface DetailViewer {
        fun cancel()
        fun start(create: () -> WorkbenchTools.ChunkSource, hex: Boolean = false, utf8: Boolean? = null, valid: () -> Boolean)
    }

    // Keep History callbacks separate from the Activity's coalesced render and other routes.
    private val main = Handler(Looper.getMainLooper())
    private val activity get() = host.activity
    private val resources get() = activity.resources
    private val contentResolver get() = activity.contentResolver
    private val liquid get() = host.liquid
    private val proxy get() = host.proxy
    private val caInstalled get() = host.caInstalled
    private val sessionAlive get() = host.sessionAlive
    private val searchWorker get() = host.searchWorker
    private val toolWorker get() = host.toolWorker
    private fun dp(value: Int) = liquid.dp(value)
    private fun colors() = liquid.colors
    private fun text(value: String, size: Int, color: Int) = liquid.text(value, size, color)
    private fun round(color: Int, radius: Int) = liquid.shape(color, radius)
    private fun layout(top: Int = 0) = host.layout(top)
    private fun actionButton(value: String, click: () -> Unit) = liquid.button(value, click = click)
    private val methodPill = host::methodPill
    private val showExchangeTools = host::showExchangeTools

    private var detachControls: (() -> Unit)? = null
    private val filterDialogs = mutableSetOf<AlertDialog>()
    private var historyRows: ListView? = null
    private val historyAdapter = HistoryAdapter()
    private var activeSwipe: HistoryViewHolder? = null
    private var pendingRefresh = false
    private var historyCount: TextView? = null
    private var historyFilterPreview: TextView? = null
    private var historyEmpty: TextView? = null
    @Volatile private var historyFilter = HistoryFilter()
    @Volatile private var historyProtocol = "All"
    private var visibleHistoryLimit = 30
    private val historyRenderEpoch = AtomicLong()
    private var historyRenderFuture: java.util.concurrent.Future<*>? = null
    private val historyExpanded = mutableSetOf<Long>()
    private val historyResponses = mutableSetOf<Long>()
    private var historySave: TextView? = null
    private var historyLoad: TextView? = null
    private val historyProtocolPills = linkedMapOf<String, TextView>()
    private var sessionBusy = false
    private var sessionPickerRequest = 0
    private val sessionStream = java.util.concurrent.atomic.AtomicReference<java.io.Closeable?>()
    private val sessionWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "t4xsuite-session").apply { isDaemon = true }
    }
    private val historyPageUpdate = Runnable {
        if (sessionAlive.get() && !activity.isFinishing && !activity.isDestroyed) refresh()
    }
    private var historyQuery = ""
    private val historySearchEpoch = AtomicLong()
    private val historySearchRefresh = Runnable { if (sessionAlive.get()) renderHistory() }

    fun createPage(): LinearLayout = buildHistoryPage()

    fun setBottomPadding(bottom: Int) {
        val list = historyRows ?: return
        if (list.paddingBottom != bottom) list.setPadding(0, 0, 0, bottom)
    }

    fun refresh() {
        if (host.historyVisible) renderHistory()
    }

    fun onRouteChange(changed: Boolean) {
        if (!changed) return
        historyRenderEpoch.incrementAndGet()
        historyRenderFuture?.cancel(true)
        pendingRefresh = false
        main.removeCallbacks(historyPageUpdate)
        forEachHolder { it.cancelDetails() }
    }

    private inline fun forEachHolder(action: (HistoryViewHolder) -> Unit) {
        val list = historyRows ?: return
        for (index in 0 until list.childCount) {
            val holder = list.getChildAt(index)?.tag as? HistoryViewHolder ?: continue
            action(holder)
        }
    }

    fun passesFilter(row: ProxyExchange): Boolean {
        val filter = historyFilter
        val candidate = if (filter.needsGraphqlBody) runCatching { proxy.materialize(row) }.getOrDefault(row) else row
        return filter.matches(candidate)
    }

    fun close() {
        historyRenderEpoch.incrementAndGet()
        historyRenderFuture?.cancel(true)
        sessionWorker.shutdownNow()
        runCatching { sessionStream.getAndSet(null)?.close() }
        sessionPickerRequest = 0
        pendingRefresh = false
        forEachHolder { it.dispose() }
        historyRows?.adapter = null
        historyAdapter.page = emptyList()
        main.removeCallbacks(historyPageUpdate)
        main.removeCallbacks(historySearchRefresh)
        main.removeCallbacksAndMessages(null)
        filterDialogs.toList().forEach { it.dismiss() }
        filterDialogs.clear()
        detachControls?.invoke()
        detachControls = null
        historyExpanded.clear()
        historyResponses.clear()
        historyProtocolPills.clear()
        historyRows = null
        historyCount = null
        historyFilterPreview = null
        historyEmpty = null
        historySave = null
        historyLoad = null
    }

    // Trim the outside edge of each row, preserving the rounded visual heights and gap.
    private val controlTrim get() = dp(5)
    private val controlHeight get() = dp(48) - controlTrim

    private fun buildHistoryPage(): LinearLayout = with(activity) {
        val content = liquid.column()
        fun controlsLayout(top: Int = 0) = layout(top).apply {
            leftMargin = dp(14)
            rightMargin = dp(14)
        }
        val header = liquid.row()
        header.addView(text("History", 21, colors().foreground).apply {
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        val filter = android.widget.ImageButton(this).apply {
            val icon = getDrawable(resources.getIdentifier("ic_liquid_filter", "drawable", packageName))!!.mutate()
            icon.setTint(0xFFB83B37.toInt())
            setImageDrawable(icon)
            scaleType = ImageView.ScaleType.CENTER
            background = null
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = "Filter history"
            tooltipText = "Filter history"
            isFocusable = true
            LiquidMotion.press(this)
            setOnClickListener { showHistoryFilter() }
        }
        val ai = host.historyAiTrigger()
        header.addView(ai, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
        header.addView(filter, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
        content.addView(header, controlsLayout())
        val searchSurface = android.graphics.drawable.GradientDrawable().apply {
            setColor(0xFF0F141D.toInt())
            cornerRadius = dp(28).toFloat()
            setStroke(dp(1), 0xFF232B38.toInt())
        }
        val searchCapsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = searchSurface
            minimumHeight = dp(48)
            setPaddingRelative(dp(16), 0, dp(16), 0)
        }
        val searchIcon = ImageView(this).apply {
            setImageResource(resources.getIdentifier("ic_liquid_search", "drawable", packageName))
            scaleType = ImageView.ScaleType.FIT_CENTER
            imageTintList = android.content.res.ColorStateList.valueOf(0xFF8E9BAE.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        searchCapsule.addView(searchIcon, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(8) })
        val searchWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                historyQuery = s.toString(); historySearchEpoch.incrementAndGet()
                resetHistoryPage(); main.removeCallbacks(historySearchRefresh); main.postDelayed(historySearchRefresh, 40)
            }
        }
        val searchInput = liquid.workbenchField("Search URL, headers and request/response bodies", limit = 4096).apply {
            background = null
            minHeight = dp(48)
            setPadding(0, dp(14), 0, dp(14))
            setTextColor(0xFFF2F4F7.toInt())
            setHintTextColor(0xFF8E9BAE.toInt())
            setOnFocusChangeListener { _, focused ->
                val stroke = if (focused) (1.5f * resources.displayMetrics.density + .5f).toInt() else dp(1)
                searchSurface.setStroke(stroke, if (focused) 0xFFD6B56D.toInt() else 0xFF232B38.toInt())
                searchSurface.invalidateSelf()
                searchIcon.imageTintList = android.content.res.ColorStateList.valueOf(if (focused) 0xFFD6B56D.toInt() else 0xFF8E9BAE.toInt())
            }
            minLines = 1; maxLines = 1; setSingleLine(true)
            addTextChangedListener(searchWatcher)
        }
        searchCapsule.addView(searchInput, LinearLayout.LayoutParams(0, CONTENT, 1f))
        content.addView(searchCapsule, controlsLayout(top = 4))
        historyCount = text(formatHistoryCounter(0, 0, 0), 12, colors().secondary)
        content.addView(historyCount, controlsLayout(top = 4))
        val toolbar = liquid.row()
        historySave = historyActionButton("Save session", "ic_liquid_export",
            0xFFD6B56D.toInt(), 0xFFE6ECF5.toInt(), 0x1FFFFFFF) {
            chooseSessionDocument(save = true)
        }
        historyLoad = historyActionButton("Load session", "ic_liquid_upload",
            0xFF9FB0C7.toInt(), 0xFFE6ECF5.toInt(), 0x1FFFFFFF) {
            chooseSessionDocument(save = false)
        }
        toolbar.addView(historySave, LinearLayout.LayoutParams(0, controlHeight, 1f))
        toolbar.addView(historyLoad, LinearLayout.LayoutParams(0, controlHeight, 1f).apply { marginStart = dp(6) })
        toolbar.addView(historyActionButton("Clear history", "ic_liquid_trash",
            0xFFD96B66.toInt(), 0xFFE7B8B6.toInt(), 0x1AD96B66) {
            resetHistoryPage(clearCards = true)
            proxy.clearHistory()
            renderHistory()
        }.apply {
            contentDescription = "Clear in-memory history"
        },
            LinearLayout.LayoutParams(0, controlHeight, 1f).apply { marginStart = dp(6) })
        content.addView(toolbar, controlsLayout())
        val protocolRow = liquid.row()
        val protocolScroll = android.widget.HorizontalScrollView(this).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        historyProtocolPills.clear()
        for ((index, label) in listOf("All", "HTTP", "WebSocket", "SSE", "gRPC").withIndex()) {
            val pill = liquid.historyProtocolPill(label, historyProtocol == label) {
                selectHistoryProtocol(label)
            }
            pill.minHeight = controlHeight
            styleHistoryProtocolPill(pill, historyProtocol == label)
            historyProtocolPills[label] = pill
            protocolRow.addView(pill, LinearLayout.LayoutParams(CONTENT, controlHeight).apply {
                if (index > 0) marginStart = dp(4)
            })
        }
        protocolScroll.addView(protocolRow, FrameLayout.LayoutParams(CONTENT, controlHeight))
        content.addView(protocolScroll, controlsLayout())
        // Measure the original padding/minimum widths, never a previous fitted width. Integer
        // remainders go to individual sides so the last pill ends exactly at the toolbar edge.
        fun fitProtocolPills() {
            val availableWidth = protocolScroll.width - protocolScroll.paddingLeft - protocolScroll.paddingRight
            if (availableWidth <= 0) return
            val pills = historyProtocolPills.values.toList()
            val naturalWidths = pills.map { pill ->
                pill.setPadding(dp(9), 0, dp(9), pill.paddingBottom)
                pill.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(controlHeight, View.MeasureSpec.EXACTLY))
                pill.measuredWidth
            }
            val totalNaturalWidth = naturalWidths.sum() + dp(4) * (pills.size - 1)
            val fit = resources.configuration.screenWidthDp >= 340 && resources.configuration.fontScale <= 1.25f &&
                availableWidth >= totalNaturalWidth
            val extra = if (fit) availableWidth - totalNaturalWidth else 0
            pills.forEachIndexed { index, pill ->
                val left = extra / 10 + if (index * 2 < extra % 10) 1 else 0
                val right = extra / 10 + if (index * 2 + 1 < extra % 10) 1 else 0
                pill.setPadding(dp(9) + left, 0, dp(9) + right, pill.paddingBottom)
                val width = naturalWidths[index] + left + right
                if (pill.layoutParams.width != width) {
                    pill.layoutParams = (pill.layoutParams as LinearLayout.LayoutParams).apply { this.width = width }
                }
            }
            if (fit) protocolScroll.scrollTo(0, 0)
        }
        val fitOnLayout = View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) fitProtocolPills()
        }
        val initialFit = Runnable { fitProtocolPills() }
        protocolScroll.addOnLayoutChangeListener(fitOnLayout)
        protocolScroll.post(initialFit)
        historyEmpty = text("No traffic yet · Start proxy to capture traffic", 12, colors().secondary).apply {
            textSize = 12.5f
            background = null
            includeFontPadding = false
            setLineSpacing(0f, 1f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPaddingRelative(0, dp(5), 0, dp(5))
        }
        content.addView(historyEmpty, controlsLayout())
        // Only paint the table through the last exchange. Short pages, the footer and dock
        // clearance must still show the wallpaper even though the list fills its viewport.
        val table = object : LinearLayout(activity) {
            private val surface = liquid.shape(0xFF0F141D.toInt(), 10, 0xFF232B38.toInt())
            init {
                orientation = VERTICAL
                setPadding(dp(1), dp(1), dp(1), dp(1))
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(10).toFloat())
                    }
                }
                clipToOutline = true
            }

            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                val list = historyRows ?: return
                val last = historyAdapter.page.lastIndex - list.firstVisiblePosition
                val end = when {
                    list.visibility == GONE -> getChildAt(1).bottom
                    last < 0 -> list.top
                    else -> list.top + (list.getChildAt(last)?.bottom ?: list.height)
                }
                surface.setBounds(0, 0, width, minOf(height, end + paddingBottom))
                surface.draw(canvas)
                super.dispatchDraw(canvas)
            }
        }
        val columns = liquid.row().apply {
            setBackgroundColor(0xFF141922.toInt())
            setPadding(dp(6), dp(10), dp(6), dp(10))
        }
        for ((caption, width) in listOf("METHOD" to 58, "STATUS" to 34, "HOST / PATH" to 0, "TAP >" to 14)) {
            columns.addView(text(caption, 10, 0xFF8E9BAE.toInt()).apply {
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                if (caption == "TAP >") visibility = View.GONE
            }, LinearLayout.LayoutParams(dp(width), CONTENT, if (width == 0) 1f else 0f).apply {
                if (caption == "METHOD") marginEnd = dp(4)
                if (caption == "STATUS") marginEnd = dp(6)
                if (caption == "TAP >") marginStart = dp(4)
            })
        }
        table.addView(columns)
        table.addView(View(this).apply { setBackgroundColor(0xFF232B38.toInt()) }, LinearLayout.LayoutParams(MATCH, dp(1)))
        historyRows = ListView(this).apply {
            divider = null
            dividerHeight = 0
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            cacheColorHint = Color.TRANSPARENT
            clipToPadding = false
            setPadding(0, 0, 0, dp(12))
            setItemsCanFocus(true) // Allow deliberate selection inside the inspector.
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            emptyView = historyEmpty
            adapter = historyAdapter
            setRecyclerListener { (it.tag as? HistoryViewHolder)?.onScrapped() }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView, state: Int) = Unit
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) = table.invalidate()
            })
        }
        table.addView(historyRows, LinearLayout.LayoutParams(MATCH, 0, 1f))
        content.addView(table, LinearLayout.LayoutParams(MATCH, 0, 1f))
        detachControls = {
            searchInput.removeTextChangedListener(searchWatcher)
            searchInput.onFocusChangeListener = null
            protocolScroll.removeOnLayoutChangeListener(fitOnLayout)
            protocolScroll.removeCallbacks(initialFit)
            filter.setOnClickListener(null)
            ai.setOnClickListener(null)
            for (index in 0 until toolbar.childCount) toolbar.getChildAt(index).setOnClickListener(null)
            historyProtocolPills.values.forEach { it.setOnClickListener(null) }
        }
        LiquidMotion.watch(content)
        return content
    }

    private fun olderFooter() = FrameLayout(activity).apply {
        layoutParams = AbsListView.LayoutParams(MATCH, CONTENT)
        val inset = dp(14) - dp(1)
        setPadding(inset, dp(12) + dp(1), inset, 0)
        addView(actionButton("Load older exchanges") {
            visibleHistoryLimit = (visibleHistoryLimit + 100).coerceAtMost(10_000)
            renderHistory()
        }.apply {
            isFocusableInTouchMode = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFD6B56D.toInt())
            backgroundTintList = null
            val drawable = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF141922.toInt())
                setStroke(dp(1), 0xFF2D3542.toInt())
                cornerRadius = dp(8).toFloat()
            }
            background = android.graphics.drawable.InsetDrawable(drawable, 0, dp(7), 0, dp(7))
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(14), 0, dp(14), 0)
            elevation = 0f
            stateListAnimator = null
        }, FrameLayout.LayoutParams(MATCH, CONTENT))
    }

    private fun resetHistoryPage(clearCards: Boolean = false) {
        visibleHistoryLimit = 30
        main.removeCallbacks(historyPageUpdate)
        if (clearCards) {
            if (historyProtocol != "All") {
                historyProtocol = "All"
                styleHistoryProtocolPills()
            }
            pendingRefresh = false
            forEachHolder { it.cancelDetails() }
            historyExpanded.clear()
            historyResponses.clear()
            historyAdapter.replace(emptyList(), false)
        }
    }

    private fun selectHistoryProtocol(protocol: String) {
        if (historyProtocol == protocol) return
        historyProtocol = protocol
        styleHistoryProtocolPills()
        resetHistoryPage()
        renderHistory()
    }

    private fun styleHistoryProtocolPills() {
        historyProtocolPills.forEach { (label, pill) ->
            styleHistoryProtocolPill(pill, label == historyProtocol)
            pill.contentDescription = "$label protocol filter" + if (label == historyProtocol) ", selected" else ""
        }
    }

    private fun styleHistoryProtocolPill(pill: TextView, selected: Boolean) {
        liquid.styleHistoryProtocolPill(pill, selected)
        pill.textSize = 12f
        val material = (pill.background as android.graphics.drawable.InsetDrawable).drawable
            as android.graphics.drawable.RippleDrawable
        for (index in 0 until material.numberOfLayers) {
            (material.getDrawable(index) as? android.graphics.drawable.GradientDrawable)?.cornerRadius =
                15.5f * resources.displayMetrics.density
        }
        val inset = kotlin.math.ceil(8.5f * resources.displayMetrics.density).toInt()
        pill.setPadding(pill.paddingLeft, 0, pill.paddingRight, controlTrim)
        pill.background = object : android.graphics.drawable.InsetDrawable(material, 0, inset - controlTrim, 0, inset) {
            override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
        }
    }

    /** History session actions: 30–31dp obsidian micro-cards in 43dp touch targets. */
    private fun historyActionButton(label: String, iconName: String, iconTint: Int,
                                    textColor: Int, rippleColor: Int, click: () -> Unit): TextView =
        liquid.historyToolbarButton(label, click).apply {
            val disabledInk = 0xFF7E8794.toInt()
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            setLineSpacing(0f, 1f)
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            minHeight = controlHeight
            minimumHeight = controlHeight
            setPaddingRelative(dp(6), controlTrim, dp(6), 0)
            setTextColor(android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(textColor, disabledInk)))
            val icon = activity.getDrawable(resources.getIdentifier(iconName, "drawable", activity.packageName))!!.mutate().apply {
                setBounds(0, 0, dp(13), dp(13))
                setTintList(android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
                    intArrayOf(iconTint, disabledInk)))
            }
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(5)
            // One shared obsidian glass body: #111723 → #0A0E15 inside a 1dp slate hairline whose
            // top edge stays slightly brighter. Semantic accents live on the icon/label only.
            fun glass(enabled: Boolean): android.graphics.drawable.Drawable {
                val rim = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                    if (enabled) intArrayOf(0xFF303B4D.toInt(), 0xFF202938.toInt())
                    else intArrayOf(0xFF343A44.toInt(), 0xFF2B3039.toInt())).apply {
                    cornerRadius = dp(10).toFloat()
                }
                val body = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                    if (enabled) intArrayOf(0xFF111723.toInt(), 0xFF0A0E15.toInt())
                    else intArrayOf(0xFF171A20.toInt(), 0xFF12151A.toInt())).apply {
                    cornerRadius = dp(9).toFloat()
                }
                return android.graphics.drawable.LayerDrawable(arrayOf(rim, body)).apply {
                    setLayerInset(1, dp(1), dp(1), dp(1), dp(1))
                }
            }
            val fill = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), glass(false))
                addState(intArrayOf(), glass(true))
            }
            val inset = kotlin.math.ceil(8.5f * resources.displayMetrics.density).toInt()
            // Feedback is bounded to the micro-card; the full target stays clickable and the
            // inherited LiquidMotion press scale already yields to reduced-motion settings.
            background = object : android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(rippleColor), fill, liquid.shape(Color.WHITE, 10)),
                0, inset, 0, inset - controlTrim) {
                override fun getPadding(padding: android.graphics.Rect): Boolean { padding.setEmpty(); return false }
            }
        }

    private fun chooseSessionDocument(save: Boolean) {
        if (sessionBusy) return
        host.showObsidianConfirmDialog(
            badge = if (save) "SESSION EXPORT" else "SESSION IMPORT", badgeColor = 0xFFD6B56D.toInt(),
            title = if (save) "Save session?" else "Load session?",
            message = if (save) "Exports all retained exchanges, including unredacted URLs, headers, cookies and bodies. Store and share the file securely."
                else "Load T4xSuite .json, HAR .har/.json, Burp .xml, Postman .json or raw HTTP .http/.txt. Replaces in-memory History after validating the entire file within the 10,000-exchange / 48 MiB budget. Protocol filter resets to All. No requests are sent or interception settings changed.",
            negativeLabel = "Cancel", positiveLabel = "Continue") {
                if (sessionBusy) return@showObsidianConfirmDialog
                val intent = Intent(if (save) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (save) "application/json" else "*/*"
                    if (save) {
                        putExtra(Intent.EXTRA_TITLE, "t4xsuite-session.json")
                    } else {
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "application/har+json",
                            "text/xml", "application/xml", "text/plain", "application/octet-stream"))
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload"))
                        }
                    }
                }
                sessionPickerRequest = if (save) 6101 else 6102
                setSessionBusy(true)
                try { host.startActivityForResult(intent, sessionPickerRequest) }
                catch (_: Exception) {
                    sessionPickerRequest = 0; setSessionBusy(false)
                    host.toast("No document picker is available.")
                }
            }
    }

    private fun setSessionBusy(busy: Boolean) {
        sessionBusy = busy
        historySave?.isEnabled = !busy
        historyLoad?.isEnabled = !busy
    }

    fun onDocumentResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode !in 6101..6102 || requestCode != sessionPickerRequest) return
        sessionPickerRequest = 0
        val uri = data?.data
        if (resultCode != RESULT_OK || uri?.scheme != "content") { setSessionBusy(false); return }
        val generation = proxy.historyGeneration
        sessionWorker.execute {
            var message = "Session operation failed; History was not replaced."
            var loaded = false
            try {
                if (!sessionAlive.get()) return@execute
                if (requestCode == 6101) {
                    val output = contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("Document cannot be opened")
                    sessionStream.set(output)
                    if (!sessionAlive.get() || Thread.currentThread().isInterrupted) { output.close(); return@execute }
                    output.use { ProxySession.write(it, proxy.history(), proxy::materialize) }
                    message = "Session saved. File contains unredacted capture data."
                } else {
                    val input = contentResolver.openInputStream(uri) ?: throw java.io.IOException("Document cannot be opened")
                    sessionStream.set(input)
                    if (!sessionAlive.get() || Thread.currentThread().isInterrupted) { input.close(); return@execute }
                    val restored = input.use { SessionImporter.read(it) }
                    if (!sessionAlive.get() || Thread.currentThread().isInterrupted) return@execute
                    val count = proxy.restoreHistory(restored, generation)
                        ?: throw java.io.IOException("History changed while loading; try again")
                    loaded = true
                    message = "Loaded $count exchanges within the 48 MiB retention budget."
                }
            } catch (_: Exception) {
                message = if (requestCode == 6101) "Session could not be saved; the destination may contain an incomplete file."
                    else "Session was not loaded. File invalid, unavailable, over limit, or History cleared/restarted during import."
            } finally { sessionStream.set(null) }
            main.post {
                if (!sessionAlive.get() || activity.isFinishing || activity.isDestroyed) return@post
                setSessionBusy(false)
                if (loaded) { resetHistoryPage(clearCards = true); renderHistory() }
                host.toast(message)
            }
        }
    }

    /** Session-local display predicate only; patterns are literal except for '*' wildcards. */
    private data class HistoryFilter(
        val includePatterns: String = "", val includeMimes: Set<String> = emptySet(),
        val includeCodes: Set<String> = emptySet(), val excludePatterns: String = "",
        val customExcludedExtensions: String = "", val hideImages: Boolean = false,
        val hideTrackers: Boolean = false, val hideFonts: Boolean = false,
        val hideCss: Boolean = false, val hideJs: Boolean = false, val hideConnect: Boolean = false,
        val hideMedia: Boolean = false, val hideHtml: Boolean = false, val hideJson: Boolean = false,
        val excludeCodes: Set<String> = emptySet()
    ) {
        companion object {
            val TRACKERS = listOf(
                "*.google-analytics.com", "*.googletagmanager.com", "*.app-measurement.com", "*.crashlytics.com",
                "firebaselogging-pa.googleapis.com", "*.googleadservices.com", "*.googlesyndication.com", "*.doubleclick.net",
                "adservice.google.com", "connect.facebook.net", "pixel.facebook.com", "an.facebook.com", "ep1.facebook.com", "ep2.facebook.com",
                "*.appsflyer.com", "*.branch.io", "*.mixpanel.com", "*.amplitude.com", "*.segment.io", "*.segment.com",
                "*.posthog.com", "*.clevertap-prod.com", "*.moengage.com", "*.clarity.ms", "*.hotjar.com", "*.hotjar.io",
                "*.uxcam.com", "*.datadoghq.com", "*.newrelic.com", "*.nr-data.net", "analytics.tiktok.com", "business-api.tiktok.com",
                "snap.licdn.com", "px.ads.linkedin.com", "bat.bing.com", "tr.snapchat.com", "analytics.twitter.com", "static.ads-twitter.com"
            )

            /** Selected pill AND rule: the recorded transport/application label plus MIME/status evidence. */
            fun protocolMatches(selected: String, recorded: String, status: Int, responseMime: String, request: String): Boolean {
                val choice = selected.trim().lowercase(java.util.Locale.ROOT)
                if (choice.isEmpty() || choice == "all") return true
                val media = responseMime.substringBefore(';').trim().lowercase(java.util.Locale.ROOT)
                val requestTypes = request.substringBefore("\r\n\r\n").substringBefore("\n\n").lineSequence()
                    .filter { it.substringBefore(':').trim().equals("Content-Type", true) }
                    .map { it.substringAfter(':').trim().lowercase(java.util.Locale.ROOT) }
                    .toList()
                val webSocket = recorded.equals("WebSocket", true) || status == 101
                val sse = recorded.equals("SSE", true) || media.contains("text/event-stream")
                val grpc = recorded.equals("gRPC", true) || media.startsWith("application/grpc") ||
                    requestTypes.any { it.startsWith("application/grpc") }
                return when (choice) {
                    "http" -> !webSocket && !sse && !grpc
                    "websocket" -> webSocket
                    "sse" -> sse
                    "grpc" -> grpc
                    else -> true
                }
            }
        }
        private fun terms(value: String) = value.split(',', '\n', '\r').map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }
        private val included = terms(includePatterns).map { it.split('*') }
        private val excluded = terms(excludePatterns).map { it.split('*') }
        private val trackerPatterns = TRACKERS.map { it.split('*') }
        private val extensions = terms(customExcludedExtensions).map { it.removePrefix(".") }.filter { it.isNotEmpty() }.toSet()
        private val hiddenExtensions = extensions +
            (if (hideImages) setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "bmp") else emptySet()) +
            (if (hideJs) setOf("js", "mjs") else emptySet()) +
            (if (hideCss) setOf("css") else emptySet()) +
            (if (hideFonts) setOf("woff", "woff2", "ttf", "otf", "eot") else emptySet()) +
            (if (hideMedia) setOf("mp4", "webm", "mkv", "mp3", "m4a", "wav", "ogg", "aac", "flac", "m3u8", "ts", "mov", "avi") else emptySet()) +
            (if (hideHtml) setOf("html", "htm") else emptySet()) +
            (if (hideJson) setOf("json") else emptySet())
        val needsGraphqlBody = "GRAPHQL" in includeMimes
        val active = included.isNotEmpty() || excluded.isNotEmpty() || extensions.isNotEmpty() ||
            includeMimes.isNotEmpty() || includeCodes.isNotEmpty() || excludeCodes.isNotEmpty() ||
            hideImages || hideTrackers || hideFonts || hideCss || hideJs || hideConnect || hideMedia || hideHtml || hideJson

        private fun matchesPattern(pieces: List<String>, value: String): Boolean {
            if (pieces.size == 1) return value.contains(pieces.single())
            if (!value.startsWith(pieces.first()) || !value.endsWith(pieces.last())) return false
            var offset = pieces.first().length
            val end = value.length - pieces.last().length
            for (piece in pieces.drop(1).dropLast(1)) {
                if (piece.isEmpty()) continue
                val found = value.indexOf(piece, offset)
                if (found < 0 || found + piece.length > end) return false
                offset = found + piece.length
            }
            return offset <= end
        }

        fun matches(exchange: ProxyExchange): Boolean = matches(exchange.method, exchange.target, exchange.status,
            exchange.responseMime, exchange.responseHeaders, exchange.request, exchange.responseBody)

        private fun contentTypes(message: String): List<String> = message.substringBefore("\r\n\r\n").substringBefore("\n\n")
            .lineSequence().filter { it.substringBefore(':').trim().equals("Content-Type", true) }
            .map { it.substringAfter(':').trim().lowercase(java.util.Locale.ROOT) }.toList()

        private fun graphqlPayload(body: String): Boolean = runCatching {
            fun operation(value: com.google.gson.JsonElement): Boolean = value.isJsonObject &&
                listOf("query", "operationName").any { key -> value.asJsonObject.get(key)?.let {
                    it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString.isNotBlank()
                } == true }
            val value = com.google.gson.JsonParser.parseString(body)
            operation(value) || (value.isJsonArray && value.asJsonArray.any { operation(it) })
        }.getOrDefault(false)

        fun matches(method: String, target: String, status: Int = 0, responseMime: String = "",
                    responseHeaders: String = "", request: String = "", responseBody: ByteArray = ByteArray(0)): Boolean {
            if (!active) return true
            val connect = method.equals("CONNECT", true)
            if (hideConnect && connect) return false
            val uri = runCatching { java.net.URI(if (connect) "https://$target" else target) }.getOrNull()
            val path = uri?.rawPath.orEmpty() + uri?.rawQuery?.let { "?$it" }.orEmpty()
            val candidates = listOf(target, uri?.host.orEmpty(), path).map { it.lowercase(java.util.Locale.ROOT) }
            fun any(patterns: List<List<String>>) = patterns.any { pattern -> candidates.any { matchesPattern(pattern, it) } }
            if (any(excluded)) return false
            val host = uri?.host.orEmpty().lowercase(java.util.Locale.ROOT).trimEnd('.')
            if (hideTrackers && host.isNotEmpty() && trackerPatterns.any { pattern ->
                    if (pattern.size == 1) host == pattern.single() else matchesPattern(pattern, host)
                }) return false
            fun codeMatches(codes: Set<String>) = status in 100..599 && "${status / 100}xx" in codes
            if (codeMatches(excludeCodes)) return false
            // Extensions describe the decoded URL path, never query values, fragments or domains.
            val file = (uri?.path ?: target.substringBefore('?').substringBefore('#')).substringAfterLast('/')
            val extension = if (connect) "" else file.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
            if (extension in hiddenExtensions) return false
            val mimes = listOf(responseMime.lowercase(java.util.Locale.ROOT)) + contentTypes(responseHeaders)
            val js = extension in setOf("js", "mjs") || mimes.any { "javascript" in it || "ecmascript" in it }
            val json = extension == "json" || mimes.any { "json" in it }
            if (hideImages && mimes.any { it.startsWith("image/") }) return false
            if (hideFonts && mimes.any { it.startsWith("font/") || "font" in it || "opentype" in it }) return false
            if (hideCss && mimes.any { it.substringBefore(';').trim() == "text/css" }) return false
            if (hideJs && js) return false
            if (hideMedia && mimes.any { it.startsWith("audio/") || it.startsWith("video/") ||
                    it.substringBefore(';').trim() in setOf("application/vnd.apple.mpegurl", "application/dash+xml") }) return false
            if (hideHtml && mimes.any { it.substringBefore(';').trim() in setOf("text/html", "application/xhtml+xml") }) return false
            if (hideJson && json) return false
            if (included.isNotEmpty() && !any(included)) return false
            if (includeCodes.isNotEmpty() && !codeMatches(includeCodes)) return false
            if (includeMimes.isNotEmpty() && !includeMimes.any { mime -> when (mime) {
                "JS" -> js
                "JSON" -> json
                "GRAPHQL" -> "graphql" in target.lowercase(java.util.Locale.ROOT) ||
                    "graphql" in uri?.path.orEmpty().lowercase(java.util.Locale.ROOT) ||
                    (mimes + contentTypes(request)).any { it.substringBefore(';').trim() == "application/graphql" } ||
                    uri?.query.orEmpty().split('&').any { it.substringBefore('=') in setOf("query", "operationName") && it.substringAfter('=', "").isNotBlank() } ||
                    graphqlPayload(request.substringAfter("\r\n\r\n", request.substringAfter("\n\n", ""))) ||
                    graphqlPayload(responseBody.toString(Charsets.UTF_8))
                else -> false
            } }) return false
            return true
        }
    }

    // Ring order is insertion order; concurrent captures need not arrive in numeric ID order.
    private fun historyAnchorPosition(previous: List<ProxyExchange>, next: List<ProxyExchange>,
                                      first: Int, anchorId: Long?): Int {
        if (next.isEmpty()) return -1
        val fallback = first.coerceIn(0, next.lastIndex)
        if (anchorId == null) return fallback
        val match = next.indexOfFirst { it.id == anchorId }
        if (match >= 0) return match
        // Search outwards only on eviction/filtering, preferring the next older row on ties.
        val positions = HashMap<Long, Int>(next.size)
        next.forEachIndexed { index, row -> positions[row.id] = index }
        for (distance in 1..previous.size) {
            positions[previous.getOrNull(first + distance)?.id]?.let { return it }
            positions[previous.getOrNull(first - distance)?.id]?.let { return it }
        }
        return fallback
    }

    private fun showHistoryFilter() = with(activity) {
        val p = colors()
        val original = historyFilter
        val content = liquid.column().apply { setPadding(dp(20), dp(8), dp(20), dp(12)) }
        content.addView(text("Choose what to include or exclude. Changes preview live; captured history is retained.", 13, p.secondary), layout())
        fun input(parent: LinearLayout, label: String, value: String, example: String, top: Int = 16): EditText {
            parent.addView(text(label, 14, p.foreground), layout(top = top))
            return EditText(this).apply {
                setText(value)
                hint = example
                contentDescription = label
                setTextColor(p.foreground)
                setHintTextColor(p.muted)
                textSize = 14f
                minHeight = dp(48)
                maxLines = 4
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                filters = arrayOf(android.text.InputFilter.LengthFilter(4096))
                background = round(p.editor, 12)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                parent.addView(this, layout(top = 6))
            }
        }
        val mimeNames = listOf("JS", "JSON", "GRAPHQL")
        val codeNames = listOf("1xx", "2xx", "3xx", "4xx", "5xx")
        val hideNames = listOf("Images", "Trackers", "Fonts", "CSS", "JS", "CONNECT tunnels", "Media", "HTML", "JSON")
        var includeMimes = original.includeMimes.toSet()
        var includeCodes = original.includeCodes.toSet()
        var excludeCodes = original.excludeCodes.toSet()
        var hideImages = original.hideImages
        var hideTrackers = original.hideTrackers
        var hideFonts = original.hideFonts
        var hideCss = original.hideCss
        var hideJs = original.hideJs
        var hideConnect = original.hideConnect
        var hideMedia = original.hideMedia
        var hideHtml = original.hideHtml
        var hideJson = original.hideJson
        var editing = false
        var applied = false
        lateinit var include: EditText
        lateinit var exclude: EditText
        lateinit var extensions: EditText
        fun includePatternsValue() = include.text.toString()
        fun excludePatternsValue() = exclude.text.toString()
        fun extensionsValue() = extensions.text.toString()
        fun applyLivePreview() {
            if (editing) return
            historyFilter = HistoryFilter(
                includePatterns = includePatternsValue(), includeMimes = includeMimes, includeCodes = includeCodes,
                excludePatterns = excludePatternsValue(), customExcludedExtensions = extensionsValue(),
                hideImages = hideImages, hideTrackers = hideTrackers, hideFonts = hideFonts, hideCss = hideCss,
                hideJs = hideJs, hideConnect = hideConnect, hideMedia = hideMedia, hideHtml = hideHtml,
                hideJson = hideJson, excludeCodes = excludeCodes
            )
            resetHistoryPage()
            historyFilterPreview?.text = "Updating matches… · history retained"
            renderHistory()
        }
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val includeSection = liquid.column()
        val excludeSection = liquid.column()
        fun modeButton(label: String, active: Boolean): Pair<TextView, (Boolean) -> Unit> {
            val button = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 13f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                isAllCaps = false
                minHeight = dp(48)
            }
            val paint: (Boolean) -> Unit = { on ->
                val fill = if (!on) 0xFF141922.toInt() else if (active) 0xFF162D21.toInt() else 0xFF2D1618.toInt()
                val stroke = if (!on) 0xFF2D3542.toInt() else if (active) 0xFF76C182.toInt() else 0xFFCC5652.toInt()
                val shape = android.graphics.drawable.GradientDrawable().apply {
                    setColor(fill); cornerRadius = dp(8).toFloat(); setStroke(dp(1), stroke)
                }
                button.background = shape
                button.setTextColor(if (!on) 0xFFC5D0DC.toInt() else stroke)
                button.isSelected = on
            }
            paint(false)
            return button to paint
        }
        val (includeTab, paintIncludeTab) = modeButton("Include", true)
        val (excludeTab, paintExcludeTab) = modeButton("Exclude", false)
        modeRow.addView(includeTab, LinearLayout.LayoutParams(0, CONTENT, 1f))
        modeRow.addView(excludeTab, LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(6) })
        content.addView(modeRow, layout(top = 12))
        fun showSection(includeMode: Boolean) {
            includeSection.visibility = if (includeMode) View.VISIBLE else View.GONE
            excludeSection.visibility = if (includeMode) View.GONE else View.VISIBLE
            paintIncludeTab(includeMode)
            paintExcludeTab(!includeMode)
        }
        includeTab.setOnClickListener { showSection(true) }
        excludeTab.setOnClickListener { showSection(false) }
        content.addView(includeSection, layout(top = 8))
        content.addView(excludeSection, layout(top = 8))
        showSection(true)
        fun sectionLabel(parent: LinearLayout, label: String) {
            parent.addView(text(label, 13, 0xFFD6B56D.toInt()).apply {
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
            }, layout(top = 12))
        }
        include = input(includeSection, "Include URL / Domain patterns", original.includePatterns, "*example.com*, *.bd", 0)
        exclude = input(excludeSection, "Exclude URL / Domain / Endpoint patterns", original.excludePatterns, "*googleads*, *analytics*, /metrics*", 0)
        extensions = input(excludeSection, "Custom Excluded Extensions", original.customExcludedExtensions, "mp4, json, ping", 12)
        data class Chip(val view: TextView, var selected: Boolean, val current: () -> Boolean,
                        val change: (Boolean) -> Unit, val includeMode: Boolean)
        val chips = mutableListOf<Chip>()
        fun paintChip(chip: Chip) {
            val idle = 0xFF141922.toInt()
            val green = 0xFF76C182.toInt()
            val red = 0xFFCC5652.toInt()
            val accent = if (chip.includeMode) green else red
            val shape = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (chip.selected) if (chip.includeMode) 0xFF162D21.toInt() else 0xFF2D1618.toInt() else idle)
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), if (chip.selected) accent else 0xFF2D3542.toInt())
            }
            chip.view.background = android.graphics.drawable.InsetDrawable(shape, 0, dp(8), 0, dp(8))
            chip.view.setTextColor(if (chip.selected) accent else 0xFFC5D0DC.toInt())
            chip.view.isSelected = chip.selected
        }
        fun refreshChipsAndPreview() {
            chips.forEach { it.selected = it.current(); paintChip(it) }
            applyLivePreview()
        }
        fun chipRow(parent: LinearLayout, labels: List<String>, includeMode: Boolean, top: Int = 0,
                    selected: (String) -> Boolean, changed: (String, Boolean) -> Unit) {
            labels.chunked(3).forEachIndexed { index, rowLabels ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                rowLabels.forEachIndexed { column, label ->
                    val button = TextView(this).apply {
                        text = label; gravity = Gravity.CENTER; textSize = 12f
                        typeface = Typeface.create("sans-serif", Typeface.BOLD)
                        minHeight = dp(48); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                        isClickable = true; isFocusable = true; setPadding(dp(2), 0, dp(2), 0)
                    }
                    val chip = Chip(button, selected(label), { selected(label) }, { value ->
                        changed(label, value)
                        refreshChipsAndPreview()
                    }, includeMode)
                    chips.add(chip); paintChip(chip)
                    button.setOnClickListener { chip.selected = !chip.selected; chip.change(chip.selected) }
                    row.addView(button, LinearLayout.LayoutParams(0, dp(48), if (label == "CONNECT tunnels") 1.45f else 1f).apply {
                        if (column > 0) marginStart = dp(6)
                    })
                }
                parent.addView(row, layout(top = if (index == 0) top else 0))
            }
        }
        fun setIncludeMime(name: String, on: Boolean) {
            includeMimes = if (on) includeMimes + name else includeMimes - name
            if (on && name == "JS") hideJs = false
            if (on && name == "JSON") hideJson = false
        }
        fun setIncludeCode(name: String, on: Boolean) {
            includeCodes = if (on) includeCodes + name else includeCodes - name
            if (on) excludeCodes = excludeCodes - name
        }
        fun setExcludeCode(name: String, on: Boolean) {
            excludeCodes = if (on) excludeCodes + name else excludeCodes - name
            if (on) includeCodes = includeCodes - name
        }
        fun resetChipState() {
            val draftFilter = HistoryFilter()
            includeMimes = draftFilter.includeMimes; includeCodes = draftFilter.includeCodes; excludeCodes = draftFilter.excludeCodes
            hideImages = draftFilter.hideImages; hideTrackers = draftFilter.hideTrackers; hideFonts = draftFilter.hideFonts
            hideCss = draftFilter.hideCss; hideJs = draftFilter.hideJs; hideConnect = draftFilter.hideConnect
            hideMedia = draftFilter.hideMedia; hideHtml = draftFilter.hideHtml; hideJson = draftFilter.hideJson
        }
        sectionLabel(includeSection, "Mime")
        chipRow(includeSection, mimeNames, true, selected = { it in includeMimes }, changed = ::setIncludeMime)
        sectionLabel(includeSection, "Code")
        chipRow(includeSection, codeNames, true, selected = { it in includeCodes }, changed = ::setIncludeCode)
        sectionLabel(excludeSection, "Hide")
        fun hideValue(label: String) = when (label) {
            "Images" -> hideImages; "Trackers" -> hideTrackers; "Fonts" -> hideFonts; "CSS" -> hideCss
            "JS" -> hideJs; "CONNECT tunnels" -> hideConnect; "Media" -> hideMedia; "HTML" -> hideHtml; else -> hideJson
        }
        fun setHide(label: String, value: Boolean) {
            when (label) {
                "Images" -> hideImages = value; "Trackers" -> hideTrackers = value; "Fonts" -> hideFonts = value
                "CSS" -> hideCss = value; "JS" -> hideJs = value
                "CONNECT tunnels" -> hideConnect = value
                "Media" -> hideMedia = value; "HTML" -> hideHtml = value; "JSON" -> hideJson = value
            }
            if (value && label in setOf("JS", "JSON")) includeMimes = includeMimes - label
        }
        chipRow(excludeSection, hideNames, false, selected = ::hideValue, changed = ::setHide)
        sectionLabel(excludeSection, "Code")
        chipRow(excludeSection, codeNames, false, selected = { it in excludeCodes }, changed = ::setExcludeCode)
        val preview = text("", 12, p.gold).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        content.addView(preview, layout(top = 12))
        historyFilterPreview = preview
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { applyLivePreview() }
        }
        listOf(include, exclude, extensions).forEach { it.addTextChangedListener(watcher) }
        val dialog = AlertDialog.Builder(this).setTitle("Filter history")
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("Cancel", null).setNeutralButton("Reset", null).setPositiveButton("Apply", null).create()
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(round(0xFF0F141D.toInt(), 22))
            @Suppress("DEPRECATION")
            dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(p.secondary)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).apply {
                setTextColor(p.error)
                setOnClickListener {
                    editing = true
                    listOf(include, exclude, extensions).forEach { it.setText("") }
                    resetChipState()
                    editing = false
                    showSection(true)
                    refreshChipsAndPreview()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                setTextColor(p.gold)
                setOnClickListener { applied = true; dialog.dismiss() }
            }
            applyLivePreview()
        }
        dialog.setOnDismissListener {
            filterDialogs.remove(dialog)
            listOf(include, exclude, extensions).forEach { it.removeTextChangedListener(watcher) }
            historyFilterPreview = null
            if (!sessionAlive.get()) return@setOnDismissListener
            if (!applied) {
                historyFilter = original
                resetHistoryPage()
                renderHistory()
            }
        }
        filterDialogs.add(dialog)
        dialog.show()
    }

    private fun renderHistory() {
        if (historyRows == null) return
        main.removeCallbacks(historyPageUpdate)
        if (activeSwipe != null) { pendingRefresh = true; return }
        pendingRefresh = false
        val generation = proxy.historyGeneration
        val history = proxy.history()
        val epoch = historyRenderEpoch.incrementAndGet()
        val query = historyQuery
        val filter = historyFilter
        val protocol = historyProtocol
        val limit = visibleHistoryLimit
        searchWorker.queue.clear()
        historyRenderFuture?.cancel(true)
        try { historyRenderFuture = searchWorker.submit {
            val metadataMatches = if (query.isEmpty()) emptySet() else history.asSequence()
                .filter { WorkbenchTools.matches(query, it) }.map { it.id }.toSet()
            if (Thread.currentThread().isInterrupted || historyRenderEpoch.get() != epoch) return@submit
            val bodyMatches = if (query.isEmpty()) emptySet() else
                proxy.searchHistoryBodies(history.filter { it.id !in metadataMatches }, query)
            val filtered = history.filter { row ->
                if (!sessionAlive.get() || Thread.currentThread().isInterrupted || historyRenderEpoch.get() != epoch || !host.historyVisible) return@submit
                val filterExchange = if (filter.needsGraphqlBody) runCatching { proxy.materialize(row) }.getOrDefault(row) else row
                val matchesFilter = filter.matches(filterExchange) &&
                    HistoryFilter.protocolMatches(protocol, filterExchange.protocol, filterExchange.status,
                        filterExchange.responseMime, filterExchange.request)
                matchesFilter && (query.isEmpty() || row.id in metadataMatches || row.id in bodyMatches)
            }
            val visible = filtered.take(limit)
            main.post {
                if (host.canPublishHistory(historyRenderEpoch, epoch)) {
                    if (proxy.historyGeneration == generation) applyHistoryRender(history, visible, filtered.size)
                    else renderHistory()
                }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) { }
    }

    private fun applyHistoryRender(history: List<ProxyExchange>, page: List<ProxyExchange>, visibleCount: Int) {
        // A search already in flight can finish after the gesture has claimed the row.
        if (activeSwipe != null) { pendingRefresh = true; return }
        if (historyExpanded.isNotEmpty() || historyResponses.isNotEmpty()) {
            val ids = history.map { it.id }.toSet()
            historyExpanded.retainAll(ids)
            historyResponses.retainAll(ids)
        }
        historyCount?.text = formatHistoryCounter(page.size, history.size, proxy.historyBytes(),
            historyQuery, historyFilter != HistoryFilter() || historyProtocol != "All")
        historyFilterPreview?.text = "$visibleCount / ${history.size} matching · history retained"
        val noMatches = history.isNotEmpty() && page.isEmpty()
        historyEmpty?.text = when {
            noMatches -> "No matching traffic · Adjust or reset History filters"
            proxy.running -> "Listening locally · Waiting for traffic"
            else -> "No traffic yet · Start proxy to capture traffic"
        }
        historyAdapter.replace(page, visibleCount > page.size || page.size == visibleHistoryLimit)
    }

    private inner class HistoryAdapter : BaseAdapter() {
        var page: List<ProxyExchange> = emptyList()
        private var hasFooter = false
        private var inspecting = false

        override fun getCount() = page.size + if (hasFooter) 1 else 0
        override fun getItem(position: Int) = page.getOrNull(position)
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (position == page.size) 1 else 0
        override fun hasStableIds() = true
        // LocalProxy assigns fresh positive serials on both capture and session replacement.
        override fun getItemId(position: Int) = getItem(position)?.id ?: Long.MIN_VALUE

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val exchange = getItem(position) ?: return convertView ?: olderFooter()
            val holder = convertView?.tag as? HistoryViewHolder ?: HistoryViewHolder()
            holder.bindRow(position, exchange)
            return holder.root
        }

        fun replace(next: List<ProxyExchange>, more: Boolean) {
            val list = historyRows ?: return
            val footer = next.isNotEmpty() && more
            val inspection = caInstalled && proxy.tlsInspection
            if (page == next && hasFooter == footer && inspecting == inspection) {
                // Route changes cancel viewers even if no captures changed while away.
                forEachHolder { it.resumeDetails() }
                return
            }
            val first = list.firstVisiblePosition
            val child = list.getChildAt(0)
            val topOffset = (child?.top ?: list.paddingTop) - list.paddingTop
            val atTop = first == 0 && kotlin.math.abs(topOffset) <= dp(2)
            val anchorId = (child?.tag as? HistoryViewHolder)?.id
            val position = if (atTop) 0 else historyAnchorPosition(page, next, first, anchorId)
            page = next
            hasFooter = footer
            inspecting = inspection
            notifyDataSetChanged()
            if (page.isNotEmpty()) {
                val offset = if (!atTop && page[position].id == anchorId) topOffset else 0
                list.setSelectionFromTop(position, offset)
            }
        }
    }

    /** Stable timeline rows preserve expanded state and scroll positions on live updates. */
    private inner class HistoryViewHolder() {
        var id = Long.MIN_VALUE
            private set
        val root = FrameLayout(activity).apply {
            layoutParams = AbsListView.LayoutParams(MATCH, CONTENT)
            tag = this@HistoryViewHolder
        }
        val card = liquid.column()
        private val trashIcon = activity.getDrawable(resources.getIdentifier("ic_liquid_trash", "drawable", activity.packageName))!!.mutate().apply {
            setTint(0xFFB83B37.toInt())
        }
        private val deleteBackdrop = object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun draw(canvas: android.graphics.Canvas) {
                val dx = card.translationX
                if (dx == 0f) return
                val width = bounds.width()
                val height = bounds.height()
                val save = canvas.save()
                // Paint only the exposed strip, including while the transparent row slides back.
                if (dx > 0f) canvas.clipRect(0f, 0f, dx, height.toFloat())
                else canvas.clipRect(width + dx, 0f, width.toFloat(), height.toFloat())
                canvas.drawColor(0xFFB83B37.toInt())
                val cx = if (dx > 0f) dp(28).toFloat() else width - dp(28).toFloat()
                val cy = dp(24).toFloat()
                paint.color = 0xFFFFE9E7.toInt()
                canvas.drawCircle(cx, cy, dp(18).toFloat(), paint)
                val half = dp(12)
                trashIcon.setBounds(cx.toInt() - half, cy.toInt() - half, cx.toInt() + half, cy.toInt() + half)
                trashIcon.draw(canvas)
                canvas.restoreToCount(save)
            }
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(filter: android.graphics.ColorFilter?) = Unit
            @Suppress("OVERRIDE_DEPRECATION")
            override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        private val backdrop = View(activity).apply {
            background = deleteBackdrop
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val trafficRow = FrameLayout(activity).apply { minimumHeight = dp(48) }
        private val accent = View(activity).apply { setBackgroundColor(0xFFD6B56D.toInt()) }
        private val method = methodPill("", colors().secondary).apply {
            isSingleLine = true
            maxLines = 1
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        private val status = text("—", 11, colors().secondary).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        private val hostPath = text("", 12, 0xFF8E9BAE.toInt()).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val chevron = text(">", 12, 0xFF8E9BAE.toInt()).apply { gravity = Gravity.END }
        private val meta = text("", 12, colors().secondary)
        private val details = text("Loading exchange…", 12, colors().secondary).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        private val detailScroll = ScrollView(activity).apply {
            isFillViewport = true
            addView(details, FrameLayout.LayoutParams(MATCH, CONTENT))
        }
        private val detailViewer = host.createChunkViewer(details, null, detailScroll)
        private val detailPanel = liquid.column().apply {
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(12))
            LiquidMotion.watch(this)
        }
        private val detailTabs = liquid.row()
        private var requestSelected: Boolean? = null
        private val replay = liquid.historyCardButton("Send to Repeater") { withHistoryExchange(id) { sendToRepeater(it) } }
        private val tunnelNote = text("Install CA certificate from Proxy tab to decrypt and inspect HTTPS traffic.", 12, 0xFFD6B56D.toInt())
        private var expanded = false
        private var rowIndex = 0
        private var detailGeneration = 0
        private var viewerEpoch = -1L
        private var signature: List<Any?>? = null
        private var swipeAnimator: ValueAnimator? = null
        private var trackingHeader = false
        private var horizontal = false
        private var vertical = false
        private var ticked = false
        private val attachment = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { cancelDetails() }
        }

        fun dispose() {
            cancelDetails()
            root.removeOnAttachStateChangeListener(attachment)
            trafficRow.setOnTouchListener(null)
            trafficRow.setOnClickListener(null)
            detailScroll.setOnTouchListener(null)
            for (index in 0 until detailTabs.childCount) detailTabs.getChildAt(index).setOnClickListener(null)
            for (index in 0 until detailPanel.childCount) detailPanel.getChildAt(index).setOnClickListener(null)
        }

        // ListView temporarily scraps even unchanged stable IDs during a data refresh.
        // Keep their viewer/selection if reattached during the same layout pass.
        private val releaseIfUnused = Runnable {
            if ((historyRows?.indexOfChild(root) ?: -1) < 0) cancelDetails()
        }

        fun onScrapped() {
            if (activeSwipe === this) cancelSwipe()
            if (viewerEpoch >= 0) main.post(releaseIfUnused)
        }

        private fun stopViewer() {
            if (viewerEpoch < 0) return
            viewerEpoch = -1L
            detailGeneration++
            detailViewer.cancel()
            details.clearFocus()
            details.text = "Loading exchange…"
            detailScroll.scrollTo(0, 0)
        }

        fun resumeDetails() {
            if (expanded && viewerEpoch != historySearchEpoch.get()) loadHistoryDetails()
        }

        fun cancelDetails() {
            main.removeCallbacks(releaseIfUnused)
            stopViewer()
            cancelSwipe()
        }

        private fun cancelSwipe() {
            swipeAnimator?.cancel()
            swipeAnimator = null
            if (horizontal) trafficRow.parent?.requestDisallowInterceptTouchEvent(false)
            trackingHeader = false
            horizontal = false
            vertical = false
            ticked = false
            setSwipeTranslation(0f)
            releaseSwipe()
        }

        private fun releaseSwipe() {
            if (activeSwipe !== this) return
            activeSwipe = null
            // Recycling can happen inside ListView.layoutChildren; publish outside that pass.
            if (pendingRefresh) main.post(historyPageUpdate)
        }

        init {
            val cells = liquid.row().apply {
                minimumHeight = dp(48)
                setPadding(dp(6), 0, dp(6), 0)
            }
            val methodCell = liquid.row().apply { addView(method, LinearLayout.LayoutParams(CONTENT, CONTENT)) }
            cells.addView(methodCell, LinearLayout.LayoutParams(dp(58), CONTENT).apply { marginEnd = dp(4) })
            cells.addView(status, LinearLayout.LayoutParams(dp(34), CONTENT).apply { marginEnd = dp(6) })
            cells.addView(hostPath, LinearLayout.LayoutParams(0, CONTENT, 1f))
            cells.addView(chevron, LinearLayout.LayoutParams(dp(14), CONTENT).apply { marginStart = dp(4) })
            trafficRow.addView(cells, FrameLayout.LayoutParams(MATCH, CONTENT))
            trafficRow.addView(accent, FrameLayout.LayoutParams(dp(3), dp(48), Gravity.START))
            trafficRow.isFocusable = true
            trafficRow.isFocusableInTouchMode = false
            trafficRow.setOnClickListener {
                if (activeSwipe != null) return@setOnClickListener
                expanded = !expanded
                if (!expanded) stopViewer()
                if (expanded) historyExpanded.add(id) else historyExpanded.remove(id)
                updateRowAppearance()
                LiquidMotion.expand(detailPanel, expanded)
                if (expanded) loadHistoryDetails()
            }
            root.addView(backdrop, FrameLayout.LayoutParams(MATCH, 0))
            root.addView(card, FrameLayout.LayoutParams(MATCH, CONTENT))
            card.addView(trafficRow)
            attachHistorySwipe()
            val requestTab = liquid.historyInspectorTab("Request", false) { selectHistoryDetail(true) }
            val responseTab = liquid.historyInspectorTab("Response", false) { selectHistoryDetail(false) }
            detailTabs.addView(requestTab, LinearLayout.LayoutParams(0, CONTENT, 1f))
            detailTabs.addView(responseTab, LinearLayout.LayoutParams(0, CONTENT, 1f).apply { marginStart = dp(4) })
            detailPanel.addView(detailTabs, layout())
            detailPanel.addView(meta, layout(top = 8))
            detailPanel.addView(replay, layout(top = 8))
            detailPanel.addView(tunnelNote, layout(top = 8))
            detailPanel.addView(detailScroll, LinearLayout.LayoutParams(MATCH, dp(320)).apply { topMargin = dp(6) })
            detailPanel.addView(liquid.cardTextButton("Export / Copy · Tools") { withHistoryExchange(id) { showExchangeTools(it) } }, layout(top = 8))
            card.addView(detailPanel)
            card.addView(View(activity).apply { setBackgroundColor(0xFF1F2633.toInt()) }, LinearLayout.LayoutParams(MATCH, dp(1)))
            root.addOnAttachStateChangeListener(attachment)
        }

        private fun setSwipeTranslation(dx: Float) {
            card.translationX = dx
            val height = if (dx == 0f) 0 else card.height
            if (backdrop.layoutParams.height != height) {
                backdrop.layoutParams = backdrop.layoutParams.apply { this.height = height }
            }
            backdrop.visibility = if (dx == 0f) View.GONE else View.VISIBLE
            backdrop.alpha = if (dx == 0f) 0f else 1f
            deleteBackdrop.invalidateSelf()
        }

        private fun attachHistorySwipe() {
            val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
            var downX = 0f
            var downY = 0f
            // Only the header owns this gesture; selectable details and buttons are siblings.
            trafficRow.setOnTouchListener(View.OnTouchListener { view, event ->
                // Ignore the rest of a stream if its DOWN belonged to a different binding
                // or landed while a previous row was settling.
                if (event.actionMasked == MotionEvent.ACTION_DOWN) trackingHeader = activeSwipe == null
                if (!trackingHeader) return@OnTouchListener true
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX; downY = event.rawY
                        horizontal = false; vertical = false; ticked = false
                        false // Keep native click/ripple/TalkBack handling for ordinary taps.
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (!horizontal && !vertical) {
                            if (kotlin.math.abs(dx) > touchSlop && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                                horizontal = true
                                activeSwipe = this
                                view.parent?.requestDisallowInterceptTouchEvent(true)
                                // Cancel the native pending click/long-press only after claiming a swipe.
                                val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                                view.onTouchEvent(cancel)
                                cancel.recycle()
                            } else if (kotlin.math.abs(dy) > touchSlop) vertical = true
                        }
                        if (!horizontal) false else {
                            setSwipeTranslation(dx.coerceIn(-card.width.toFloat(), card.width.toFloat()))
                            if (!ticked && kotlin.math.abs(dx) >= card.width * 0.45f) {
                                ticked = true
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) vertical = true
                        else trackingHeader = false
                        if (!horizontal) false else {
                            view.parent?.requestDisallowInterceptTouchEvent(false)
                            if (event.actionMasked == MotionEvent.ACTION_UP) {
                                setSwipeTranslation((event.rawX - downX).coerceIn(-card.width.toFloat(), card.width.toFloat()))
                                if (!ticked && kotlin.math.abs(card.translationX) >= card.width * 0.45f) {
                                    ticked = true
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                }
                            }
                            val commit = event.actionMasked == MotionEvent.ACTION_UP &&
                                kotlin.math.abs(card.translationX) >= card.width * 0.45f
                            horizontal = false
                            vertical = true
                            settleHistorySwipe(commit)
                            true
                        }
                    }
                    else -> horizontal
                }
            })
        }

        private fun settleHistorySwipe(commit: Boolean) {
            val swipedId = id
            val from = card.translationX
            val target = if (!commit) 0f else if (from > 0f) card.width.toFloat() else -card.width.toFloat()
            fun finish() {
                if (id != swipedId || activeSwipe !== this) return
                releaseSwipe()
                if (commit && sessionAlive.get()) removeSwipedHistoryCard()
            }
            if (!LiquidMotion.enabled(card)) {
                setSwipeTranslation(target)
                finish()
                return
            }
            var cancelled = false
            swipeAnimator = ValueAnimator.ofFloat(from, target).apply {
                duration = 180L
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener {
                    if (id == swipedId && swipeAnimator === it) setSwipeTranslation(it.animatedValue as Float)
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (!cancelled && swipeAnimator === animation && id == swipedId) {
                            swipeAnimator = null
                            finish()
                        }
                    }
                })
            }
            swipeAnimator?.start()
        }

        private fun removeSwipedHistoryCard() {
            proxy.removeHistoryExchange(id)
            historyExpanded.remove(id)
            historyResponses.remove(id)
            historyRenderEpoch.incrementAndGet()
            stopViewer()
            historyAdapter.replace(historyAdapter.page.filterNot { it.id == id }, historyAdapter.count > historyAdapter.page.size)
            renderHistory()
        }

        private fun resetView(view: View, visibility: Int = View.VISIBLE) {
            view.animate().cancel()
            view.translationX = 0f
            view.translationY = 0f
            view.alpha = 1f
            view.scaleX = 1f
            view.scaleY = 1f
            view.isPressed = false
            view.visibility = visibility
        }

        fun bindRow(index: Int, exchange: ProxyExchange) {
            main.removeCallbacks(releaseIfUnused)
            cancelSwipe()
            if (id != exchange.id) {
                root.cancelPendingInputEvents()
                stopViewer()
                signature = null
                id = exchange.id
            }
            resetView(root)
            (root.layoutParams as AbsListView.LayoutParams).height = CONTENT
            resetView(card)
            resetView(trafficRow)
            resetView(backdrop, View.GONE)
            backdrop.alpha = 0f
            backdrop.layoutParams.height = 0
            rowIndex = index
            expanded = id in historyExpanded
            if (!expanded) stopViewer()
            resetView(detailPanel, if (expanded) View.VISIBLE else View.GONE)
            detailPanel.layoutParams.height = CONTENT
            selectHistoryDetail(id !in historyResponses, binding = true)
            bind(exchange)
            updateRowAppearance()
            resumeDetails()
        }

        private fun updateRowAppearance() {
            trafficRow.setBackgroundColor(if (expanded) 0xFF191712.toInt() else if (rowIndex % 2 == 1) 0xFF0B0F16.toInt() else Color.TRANSPARENT)
            accent.visibility = if (expanded) View.VISIBLE else View.INVISIBLE
            trafficRow.isSelected = expanded
            trafficRow.contentDescription = "${method.text} ${status.text} ${hostPath.text}. ${if (expanded) "Hide details" else "Show request and response"}"
        }

        fun bind(exchange: ProxyExchange) {
            val current = listOf(exchange.method, exchange.target, exchange.state, exchange.status,
                exchange.elapsedMs, exchange.responseHeaders.hashCode(), exchange.responseBody.size, exchange.request.length,
                exchange.requestBodySpool, exchange.responseBodySpool, exchange.protocol, exchange.streamLog.length,
                caInstalled, proxy.tlsInspection)
            if (signature == current) return
            signature = current
            replay.visibility = if (exchange.request.isNotBlank() && exchange.method != "CONNECT") View.VISIBLE else View.GONE
            tunnelNote.visibility = if (exchange.method == "CONNECT" && exchange.protocol != "WebSocket") View.VISIBLE else View.GONE
            val inspecting = caInstalled && proxy.tlsInspection
            tunnelNote.text = if (inspecting)
                "TLS tunnel established · decrypted HTTPS requests are logged separately."
            else "Install CA certificate from Proxy tab to decrypt and inspect HTTPS traffic."
            tunnelNote.setTextColor(if (inspecting) colors().secondary else 0xFFD6B56D.toInt())
            tunnelNote.typeface = if (inspecting) Typeface.DEFAULT else Typeface.DEFAULT_BOLD
            method.text = exchange.method
            method.setTextColor(liquid.methodColor(exchange.method))
            status.text = exchange.status.takeIf { it > 0 }?.toString() ?: "—"
            status.contentDescription = if (exchange.status > 0) "HTTP status ${exchange.status}" else "HTTP status not available"
            method.contentDescription = "HTTP method ${exchange.method}"
            status.setTextColor(liquid.statusColor(exchange.status))
            val uri = runCatching { android.net.Uri.parse(exchange.target) }.getOrNull()
            val domain = if (exchange.method == "CONNECT") exchange.target else uri?.encodedAuthority ?: exchange.target
            val fullPath = if (exchange.method == "CONNECT") "CONNECT / encrypted HTTPS" else uri?.encodedPath.orEmpty().ifEmpty { "/" } + if (uri?.encodedQuery != null) "?${uri.encodedQuery}" else ""
            hostPath.text = SpannableStringBuilder().apply {
                append(domain)
                if (domain.isNotEmpty()) {
                    setSpan(ForegroundColorSpan(0xFFF2F4F7.toInt()), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                append(" $fullPath")
            }
            chevron.text = if (exchange.state == ExchangeState.PAUSED) "Ⅱ" else ">"
            // The recorded protocol is the negotiated one; only an opaque CONNECT stays a tunnel label.
            val protocol = if (exchange.method == "CONNECT" && exchange.protocol != "WebSocket") "TLS tunnel" else exchange.protocol
            val timing = if (exchange.elapsedMs > 0) " · ${exchange.elapsedMs} ms" else ""
            meta.text = "${exchange.time} · $protocol\n${exchange.state.name.lowercase(java.util.Locale.ROOT)}$timing"
            if (expanded) loadHistoryDetails()
        }

        private fun selectHistoryDetail(request: Boolean, binding: Boolean = false) {
            if (requestSelected == request) return
            requestSelected = request
            detailTabs.getChildAt(0)?.apply {
                liquid.styleCardTextButton(this as TextView, selected = request)
                alpha = if (request) 1f else .72f
            }
            detailTabs.getChildAt(1)?.apply {
                liquid.styleCardTextButton(this as TextView, selected = !request)
                alpha = if (request) .72f else 1f
            }
            if (!binding) {
                if (request) historyResponses.remove(id) else historyResponses.add(id)
                loadHistoryDetails()
            }
        }

        private fun loadHistoryDetails() {
            if (!expanded) return
            val id = this.id
            val detailToken = ++detailGeneration
            val request = requestSelected ?: return
            val generation = historySearchEpoch.get()
            viewerEpoch = generation
            detailViewer.start({ historyDetailSource(id, request) }, valid = {
                expanded && detailGeneration == detailToken && historySearchEpoch.get() == generation &&
                    this.id == id && host.historyVisible
            })
        }
    }

    private fun historyDetailSource(id: Long, request: Boolean): WorkbenchTools.ChunkSource {
        val row = checkNotNull(proxy.historyExchange(id)) { "Exchange no longer retained." }
        val ref = if (request) row.requestBodySpool else row.responseBodySpool
        val rawHead = if (request) row.request.substringBefore("\r\n\r\n") else row.responseHeaders.substringBefore("\r\n\r\n")
        val memory = if (request) row.request.substringAfter("\r\n\r\n", "").toByteArray(Charsets.ISO_8859_1) else row.responseBody
        val size = ref?.length ?: memory.size
        if (size + rawHead.length <= WorkbenchTools.SMART_DECODE_BYTES) {
            val bytes = ref?.let(proxy::loadBody) ?: memory
            val full = if (request) row.copy(request = rawHead + "\r\n\r\n" + bytes.toString(Charsets.ISO_8859_1)) else row.copy(responseBody = bytes)
            return WorkbenchTools.TextSource(historyExchangeDetails(full, request))
        }
        val displayHead = rawHead.replace("\r\n", "\n") + "\n\n"
        if (!request && size > WorkbenchTools.SMART_DECODE_BYTES && RepeaterClient.hasSupportedContentEncoding(rawHead)) {
            val decoded = ref?.let { proxy.prettyCompressedPrefix(it, displayHead.replace("\n", "\r\n"), size + rawHead.length) }
            if (decoded != null) return WorkbenchTools.TextSource(decoded)
        }
        val body = object : WorkbenchTools.ChunkSource {
            override val length = size
            override fun readChunk(offset: Int, maxBytes: Int): ByteArray = ref?.let { proxy.loadBodyChunk(it, offset, maxBytes) }
                ?: memory.copyOfRange(offset, offset + minOf(maxBytes, WorkbenchTools.CHUNK_BYTES, size - offset))
        }
        return WorkbenchTools.PrefixSource(displayHead, body)
    }

    private fun historyExchangeDetails(exchange: ProxyExchange, request: Boolean): String {
        if (exchange.method == "CONNECT" && exchange.protocol != "WebSocket") return if (request)
            "${exchange.method} ${exchange.target}\n\nCONNECT tunnel request; encrypted tunnel contents are not retained."
        else "Encrypted CONNECT tunnel; no decrypted response is available."
        fun section(rawHeaders: String, bodyOverride: String? = null): String {
            val headerText = rawHeaders.substringBefore("\r\n\r\n").substringBefore("\n\n")
            val body = bodyOverride ?: rawHeaders.substringAfter("\r\n\r\n", rawHeaders.substringAfter("\n\n", ""))
            return headerText.replace("\r\n", "\n") + "\n\n" + if (body.isEmpty()) "[No body]" else body
        }
        if (request) return section(historyRequestLine(exchange))
        val streamLog = if (exchange.streamLog.isEmpty()) "" else
            "\n\nLive ${exchange.protocol} log\n\n" + exchange.streamLog
        if (exchange.responseHeaders.isEmpty()) return "No response was captured.\n[No body]" + streamLog
        val renderedBody = runCatching {
            val responseHead = exchange.responseHeaders.substringBefore("\r\n\r\n").substringBefore("\n\n")
                // History already removed chunk framing; only the decoder's local header copy changes.
                .lineSequence().filterNot { it.substringBefore(':').equals("transfer-encoding", true) }
                .joinToString("\r\n")
            val response = RepeaterClient.capture(responseHead + "\r\n\r\n" +
                exchange.responseBody.toString(Charsets.ISO_8859_1), exchange.method)
            response.prettyText.removePrefix(response.rawHeaders)
        }.getOrElse {
            "[Response body display unavailable; ${exchange.responseBody.size} captured bytes retained.]"
        }
        return section(exchange.responseHeaders, renderedBody) + streamLog +
            if (exchange.state == ExchangeState.FAILED) "\n\nExchange failed; no additional error detail retained." else ""
    }

    /**
     * History shows the negotiated request line so the row badge and the inspector agree.
     * Only the displayed first line changes: capture, export, Decoder, Comparer and Intruder
     * keep the HTTP/1.1 wire syntax because that is what can be replayed.
     */
    private fun historyRequestLine(exchange: ProxyExchange): String {
        if (exchange.protocol != "HTTP/2" || exchange.request.isEmpty()) return exchange.request
        val split = exchange.request.indexOf("\r\n")
        if (split <= 0) return exchange.request
        val first = exchange.request.substring(0, split).split(' ')
        if (first.size != 3 || first[2] != "HTTP/1.1") return exchange.request
        return "${first[0]} ${first[1]} HTTP/2" + exchange.request.substring(split)
    }

    /** Send to Repeater keeps the displayed HTTP/2 line, which the editor accepts as a draft. */
    private fun historyRequestForRepeater(exchange: ProxyExchange): String = historyRequestLine(exchange)

    private fun withHistoryExchange(id: Long, action: (ProxyExchange) -> Unit) {
        try { toolWorker.execute {
            val exchange = runCatching { proxy.historyExchange(id)?.let(proxy::materialize) }.getOrNull()
            main.post { if (sessionAlive.get() && exchange != null) action(exchange) }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            Toast.makeText(activity, "History operation is busy.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun sendToRepeater(exchange: ProxyExchange) {
        if (exchange.method == "CONNECT" || exchange.request.isBlank()) {
            host.toast("Encrypted tunnels have no captured request. Enable CA-backed HTTPS inspection to capture replayable HTTPS requests.")
            return
        }
        host.openRepeaterDraft(historyRequestForRepeater(exchange), if (exchange.isHttps) "https" else "http")
    }
}
