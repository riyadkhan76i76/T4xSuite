package dev.t4xsuite.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.gson.Gson
import com.google.gson.JsonParser
import dev.t4xsuite.proxy.ProxyExchange
import java.lang.ref.WeakReference
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.regex.Pattern
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Native Android floating Crimson Tag Overlay (Tags | Files | Auto | Scan)
 * hosted directly inside ProxyActivity's root FrameLayout without extra permissions.
 */
class TagOverlayController(
    activity: ProxyActivity,
    private val root: FrameLayout,
    private val historyProvider: () -> List<ProxyExchange>,
    private val exchangeReader: (Long) -> ProxyExchange?,
    private val onSendToRepeater: (rawRequest: String, scheme: String) -> Unit,
) {
    companion object {
        const val PICK_FILE_REQUEST = 7401
        private const val PREFS_NAME = "t4x_overlay_prefs_v1"
        private const val KEY_TAGS = "tags_json"
        private const val KEY_CLICKER = "clicker_json"
        private const val KEY_BADGE_X = "badge_x"
        private const val KEY_BADGE_Y = "badge_y"
        private const val MAX_ANALYZE_BYTES = 20L * 1024L * 1024L
        private const val MAX_PREVIEW_CHARS = 8000

        private const val BG_PANEL = 0xF5120508.toInt()
        private const val BG_HEADER = 0x99380B12.toInt()
        private const val BG_CARD = 0xB8090204.toInt()
        private const val BG_INPUT = 0xFF140508.toInt()
        private const val BG_DARK_ROW = 0x80000000.toInt()
        private const val BG_ACTIVE_ROW = 0x45DC2626.toInt()
        private const val BG_CRIMSON_BTN = 0xCC991B1B.toInt()
        private const val BG_EMERALD_SOFT = 0x40059669.toInt()
        private const val BG_AMBER_SOFT = 0x45B45309.toInt()
        private const val BORDER_RED = 0x88EF4444.toInt()
        private const val BORDER_RED_SOFT = 0x45EF4444.toInt()
        private const val BORDER_RED_BRIGHT = 0xD8F87171.toInt()
        private const val BORDER_EMERALD = 0xCC6EE7B7.toInt()
        private const val BORDER_AMBER = 0xCCFBBF24.toInt()
        private const val TEXT_PRIMARY = 0xFFFEF2F2.toInt()
        private const val TEXT_SOFT = 0xFFFECACA.toInt()
        private const val TEXT_MUTED = 0xB8FCA5A5.toInt()
        private const val TEXT_EMERALD = 0xFFA7F3D0.toInt()
        private const val TEXT_AMBER = 0xFFFDE68A.toInt()
        private const val COLOR_RED_DOT = 0xFFEF4444.toInt()
        private const val COLOR_GREEN_DOT = 0xFF10B981.toInt()

        private val CRASH_HINTS = listOf(
            "crash", "round_end", "roundend", "gameover", "game_over",
            "bust", "busted", "explode", "exploded", "finish", "ended", "result"
        )
        private val FILE_EXT_RX = Pattern.compile("\\.(json|js|mjs|css|wasm|txt|xml|csv|bin|cfg|data)(\\?|#|$)", Pattern.CASE_INSENSITIVE)
        private val HASH_RX = Pattern.compile("\\b[a-f0-9]{32,64}\\b", Pattern.CASE_INSENSITIVE)
        private val DECIMAL_RX = Pattern.compile("\\b\\d+\\.\\d{1,4}\\b")
        private val TOKEN_KEY_RX = Pattern.compile("\"(event|type|action|cmd|command|op|state|status|phase|signal|msg|message|code|name|topic|route)\"\\s*:\\s*\"([a-zA-Z0-9_.:/-]{2,36})\"", Pattern.CASE_INSENSITIVE)
        private val URL_RX = Pattern.compile("https?://", Pattern.CASE_INSENSITIVE)
        private val JSON_KEY_RX = Pattern.compile("\"[a-zA-Z0-9_-]+\"\\s*:")
        private val AUTH_RX = Pattern.compile("\\b(token|bearer|auth|session|cookie|jwt)\\b", Pattern.CASE_INSENSITIVE)
        private const val TAG_OVERLAY_MARKER = "t4x_tag_overlay_view"
        private val ERR_RX = Pattern.compile("\\b(error|failed|denied|timeout|exception)\\b", Pattern.CASE_INSENSITIVE)
        private val TOKEN_SPLIT_RX = Pattern.compile("[\\s,;\"'{}\\[\\]():=/]+")
    }

    private enum class OverlayTab(val label: String) {
        TAGS("Tags"), FILES("Files"), AUTO("Auto"), SCAN("Scan")
    }

    private enum class FileFilter(val label: String) {
        ALL("All"), TAGGED("Tagged"), OK2XX("2xx"), ERR("Err")
    }

    private enum class CandidateFilter(val label: String) {
        ALL("All"), VERIFIED("Verified"), ONCE("1×/R"), PRECRASH("Pre-Crash"), FILES("Files")
    }

    private data class TagRule(
        val id: String,
        val label: String,
        val pattern: String,
        val mode: String, // "contains" | "exact" | "regex"
        val caseSensitive: Boolean,
        val enabled: Boolean,
    )

    private data class CompiledRule(
        val id: String,
        val label: String,
        val pattern: String,
        val mode: String,
        val caseSensitive: Boolean,
        val lowerPattern: String,
        val regex: Pattern?,
    )

    private data class LockedTarget(
        val label: String,
        val x: Float,
        val y: Float,
        val viewId: Int,
        val mode: String, // "view" | "point"
    )

    private data class ClickerPrefs(
        val target: LockedTarget? = null,
        val locked: Boolean = false,
        val roundOnce: Boolean = true,
        val cooldownMs: Long = 800L,
        val triggerTagId: String = "",
        val requiredRounds: Int = 2,
    )

    private data class RoundSnapshot(
        val id: Int,
        val exchanges: List<ProxyExchange>,
    )

    private data class DiscoveredCandidate(
        val key: String,
        val label: String,
        val pattern: String,
        val mode: String,
        val roundsHit: Int,
        val totalRounds: Int,
        val consecutiveStreak: Int,
        val requiredRounds: Int,
        val verified: Boolean,
        val onceEveryRound: Boolean,
        val inPreCrashWindow: Boolean,
        val isFileLoad: Boolean,
    )

    private data class RoundScanResult(
        val totalRounds: Int,
        val requiredRounds: Int,
        val detectionMode: String,
        val verifiedCount: Int,
        val candidates: List<DiscoveredCandidate>,
    )

    private data class FileAnalysis(
        val name: String,
        val sizeBytes: Long,
        val printableRatio: Double,
        val lineCount: Int,
        val isJson: Boolean,
        val jsonKeys: List<String>,
        val hashLikeCount: Int,
        val numberSamples: List<String>,
        val keywordCounts: List<Pair<String, Int>>,
        val sha256: String?,
        val preview: String,
        val truncated: Boolean,
    )

    private val activityRef = WeakReference(activity)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "t4x-tag-overlay").apply { isDaemon = true }
    }
    private val gson = Gson()
    private val prefs = activity.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var detached = false
    private var isOpen = false
    private var activeTab = OverlayTab.TAGS
    private var fileFilter = FileFilter.ALL
    private var fileSearch = ""
    private var activeTagId: String? = null
    private val expandedHosts = mutableSetOf<String>()
    private var selectedExchangeId: Long? = null
    private var previewSide = "response"

    private val tags = mutableListOf<TagRule>()
    @Volatile private var compiledRules: List<CompiledRule> = emptyList()

    // Clicker state
    private var clickerPrefs = ClickerPrefs()
    @Volatile private var armed = false
    @Volatile private var firedThisRound = false
    @Volatile private var lastClickAtMs = 0L
    private var lockedViewRef: WeakReference<View>? = null
    private var clickHits = 0
    private var lastStatusNote: Pair<Boolean, String>? = null
    private var lastLatencyMs: Double? = null
    private var lastTriggeredLabel: String? = null
    private var pickingView = false
    private var pinPlacing = false
    private var pinX = 0f
    private var pinY = 0f

    // Round scanner state
    private var watchingRounds = false
    private val manualRounds = mutableListOf<RoundSnapshot>()
    private val activeRoundExchanges = mutableListOf<ProxyExchange>()
    private val seenRoundIds = mutableSetOf<Long>()
    private val seenTriggerIds = mutableSetOf<Long>()
    private var scanResult: RoundScanResult? = null
    private var candidateFilter = CandidateFilter.ALL

    // File analyzer state
    private var fileAnalysis: FileAnalysis? = null
    private var analyzingFile = false
    private var analyzeError: String? = null

    // UI elements
    private var overlayLayer: FrameLayout? = null
    private var badgeView: FrameLayout? = null
    private var badgeCountText: TextView? = null
    private var badgeArmedDot: View? = null
    private var panelView: LinearLayout? = null
    private var headerFilesCount: TextView? = null
    private var headerTagsCount: TextView? = null
    private var headerMatchedCount: TextView? = null
    private var bodyContainer: LinearLayout? = null
    private val tabButtons = mutableMapOf<OverlayTab, TextView>()
    private var targetRingView: FrameLayout? = null
    private var pinOverlayView: FrameLayout? = null
    private var pinCoordLabel: TextView? = null
    private var pickerBannerView: FrameLayout? = null

    private var badgeX = -1f
    private var badgeY = -1f
    private var panelX = -1f
    private var panelY = -1f
    private var safeTop = 0
    private var safeBottom = 0

    private var cachedExchanges: List<ProxyExchange> = emptyList()
    private var cachedMatchedCount = 0
    private val cachedExchangeTags = HashMap<Long, List<TagRule>>()
    private val cachedTagCounts = HashMap<String, Int>()
    private var pendingRefresh = false
    private val refreshRunnable = Runnable {
        pendingRefresh = false
        if (!detached) {
            recomputeMatches()
            updateBadgeAndStats()
            if (isOpen && activeTab != OverlayTab.SCAN) {
                renderActiveTab()
            }
        }
    }

    init {
        loadState()
        recompileRules()
        val initial = runCatching { historyProvider() }.getOrDefault(emptyList())
        initial.forEach { seenTriggerIds.add(it.id) }
        cachedExchanges = initial
        recomputeMatches()
        mountUi(activity)
        updateBadgeAndStats()
    }

    private fun dp(value: Int): Int {
        val ctx = activityRef.get() ?: return value
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            ctx.resources.displayMetrics
        ).roundToInt()
    }

    private fun defaultTags(): List<TagRule> = listOf(
        TagRule("tag-json", "JSON", "application/json", "contains", false, true),
        TagRule("tag-auth", "Auth", "authorization", "contains", false, true),
        TagRule("tag-api", "API", "/api/", "contains", false, true),
    )

    private fun loadState() {
        val rawTags = prefs.getString(KEY_TAGS, null)
        val loaded = if (!rawTags.isNullOrBlank()) {
            runCatching {
                gson.fromJson(rawTags, Array<TagRule>::class.java)?.toList()?.filter {
                    it.id.isNotBlank() && it.pattern.isNotBlank()
                }
            }.getOrNull()
        } else null
        tags.clear()
        tags.addAll(if (!loaded.isNullOrEmpty()) loaded else defaultTags())

        val rawClicker = prefs.getString(KEY_CLICKER, null)
        clickerPrefs = if (!rawClicker.isNullOrBlank()) {
            runCatching { gson.fromJson(rawClicker, ClickerPrefs::class.java) }.getOrNull() ?: ClickerPrefs()
        } else ClickerPrefs()
        if (clickerPrefs.requiredRounds != 3) {
            clickerPrefs = clickerPrefs.copy(requiredRounds = 2)
        }

        badgeX = prefs.getFloat(KEY_BADGE_X, -1f)
        badgeY = prefs.getFloat(KEY_BADGE_Y, -1f)
    }

    private fun saveTags() {
        prefs.edit().putString(KEY_TAGS, gson.toJson(tags)).apply()
    }

    private fun saveClicker() {
        prefs.edit().putString(KEY_CLICKER, gson.toJson(clickerPrefs)).apply()
    }

    private fun recompileRules() {
        compiledRules = tags.mapNotNull { t ->
            if (!t.enabled || t.pattern.trim().isEmpty()) return@mapNotNull null
            val rx = if (t.mode == "regex") {
                runCatching {
                    Pattern.compile(t.pattern, if (t.caseSensitive) 0 else Pattern.CASE_INSENSITIVE)
                }.getOrNull()
            } else null
            CompiledRule(
                id = t.id,
                label = t.label,
                pattern = t.pattern,
                mode = t.mode,
                caseSensitive = t.caseSensitive,
                lowerPattern = t.pattern.lowercase(Locale.ROOT),
                regex = rx,
            )
        }
    }

    fun handleBack(): Boolean {
        if (pickingView) {
            pickingView = false
            pickerBannerView?.visibility = View.GONE
            return true
        }
        if (pinPlacing) {
            pinPlacing = false
            pinOverlayView?.visibility = View.GONE
            return true
        }
        if (isOpen) {
            closePanel()
            return true
        }
        return false
    }

    fun detachUi() {
        detached = true
        mainHandler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        overlayLayer?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlayLayer = null
        badgeView = null
        panelView = null
        bodyContainer = null
        targetRingView = null
        pinOverlayView = null
        pickerBannerView = null
        activityRef.clear()
    }

    fun onExchangesUpdated() {
        if (detached) return
        val current = runCatching { historyProvider() }.getOrDefault(emptyList())
        val fresh = ArrayList<ProxyExchange>()
        for (ex in current) {
            if (seenTriggerIds.add(ex.id)) {
                fresh.add(ex)
            }
        }
        cachedExchanges = current

        if (fresh.isNotEmpty()) {
            // Auto reset 1x/R latch on crash marker
            if (firedThisRound && fresh.any(::isCrashMarker)) {
                firedThisRound = false
            }
            if (watchingRounds) {
                for (ex in fresh) {
                    if (seenRoundIds.add(ex.id)) {
                        activeRoundExchanges.add(ex)
                    }
                }
            }
            // Sub-millisecond match + click trigger path
            if (armed && clickerPrefs.locked && clickerPrefs.target != null) {
                for (ex in fresh) {
                    if (matchAndFire(buildHaystack(ex))) break
                }
            }
        }

        if (!pendingRefresh) {
            pendingRefresh = true
            mainHandler.postDelayed(refreshRunnable, 120L)
        }
    }

    fun onDocumentResult(resultCode: Int, data: Intent?) {
        val ctx = activityRef.get() ?: return
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        analyzingFile = true
        analyzeError = null
        if (isOpen && activeTab == OverlayTab.SCAN) renderActiveTab()
        worker.execute {
            val result = runCatching { analyzeUri(ctx, uri) }
            mainHandler.post {
                if (detached) return@post
                analyzingFile = false
                result.onSuccess { fileAnalysis = it }
                    .onFailure { analyzeError = it.message ?: "Unable to analyze file." }
                if (isOpen && activeTab == OverlayTab.SCAN) renderActiveTab()
            }
        }
    }

    private fun mountUi(activity: ProxyActivity) {
        val layer = FrameLayout(activity).apply {
            tag = TAG_OVERLAY_MARKER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            clipChildren = false
            clipToPadding = false
            elevation = dp(24).toFloat()
        }
        overlayLayer = layer
        root.addView(layer)

        layer.setOnApplyWindowInsetsListener { _, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val safe = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                safeTop = safe.top
                safeBottom = safe.bottom
                positionBadgeDefault()
                updateTargetRing()
            }
            insets
        }
        layer.requestApplyInsets()

        buildTargetRing(activity, layer)
        buildPinOverlay(activity, layer)
        buildPickerBanner(activity, layer)
        buildFloatingBadge(activity, layer)
        buildPanel(activity, layer)
        updateTargetRing()
    }

    private fun buildFloatingBadge(activity: ProxyActivity, parent: FrameLayout) {
        val size = dp(56)
        val badge = FrameLayout(activity).apply {
            tag = TAG_OVERLAY_MARKER
            layoutParams = FrameLayout.LayoutParams(size, size)
            elevation = dp(12).toFloat()
            contentDescription = "Open T4xSuite Tag Overlay"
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

        val countBadge = TextView(activity).apply {
            text = "0"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(20)
            setPadding(dp(4), 0, dp(4), 0)
            background = roundBg(0xFFDC2626.toInt(), 10, 0xCCFECACA.toInt(), 1)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(19),
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(0)
                marginEnd = dp(0)
            }
        }
        badgeCountText = countBadge
        badge.addView(countBadge)

        val armedDot = View(activity).apply {
            visibility = View.GONE
            background = roundBg(COLOR_GREEN_DOT, 7, 0xFFD1FAE5.toInt(), 1)
            layoutParams = FrameLayout.LayoutParams(dp(13), dp(13), Gravity.BOTTOM or Gravity.START).apply {
                bottomMargin = dp(2)
                marginStart = dp(2)
            }
        }
        badgeArmedDot = armedDot
        badge.addView(armedDot)

        // Tap opens overlay, drag moves badge anywhere on screen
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
                    if (hypot(dx, dy) > dp(6)) moved = true
                    if (moved) {
                        val maxX = max(dp(4).toFloat(), (parent.width - v.width - dp(4)).toFloat())
                        val maxY = max(dp(4).toFloat(), (parent.height - v.height - dp(4)).toFloat())
                        v.x = (startX + dx).coerceIn(dp(4).toFloat(), maxX)
                        v.y = (startY + dy).coerceIn(dp(4).toFloat(), maxY)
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
                        openPanel()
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
        if (badgeX >= 0f && badgeY >= 0f) {
            b.x = badgeX.coerceIn(dp(4).toFloat(), max(dp(4).toFloat(), (parent.width - bw - dp(4)).toFloat()))
            b.y = badgeY.coerceIn(dp(4).toFloat(), max(dp(4).toFloat(), (parent.height - bh - dp(4)).toFloat()))
        } else {
            b.x = (parent.width - bw - dp(14)).toFloat()
            b.y = (parent.height - bh - dp(92) - safeBottom).toFloat()
        }
    }

    private fun buildPanel(activity: ProxyActivity, parent: FrameLayout) {
        val panel = LinearLayout(activity).apply {
            tag = TAG_OVERLAY_MARKER
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            elevation = dp(16).toFloat()
            background = roundBg(BG_PANEL, 18, BORDER_RED, 1)
            layoutParams = FrameLayout.LayoutParams(
                dp(344),
                dp(500)
            )
        }

        // Draggable Header
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(9), dp(10), dp(9))
            background = GradientDrawable().apply {
                setColor(BG_HEADER)
                cornerRadii = floatArrayOf(
                    dp(18).toFloat(), dp(18).toFloat(),
                    dp(18).toFloat(), dp(18).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }

        val iconCircle = FrameLayout(activity).apply {
            background = roundBg(0xB8000000.toInt(), 13, BORDER_RED, 1)
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                marginEnd = dp(8)
            }
            val icon = ImageView(activity).apply {
                val iconId = activity.resources.getIdentifier("ic_t4xsuite", "drawable", activity.packageName)
                if (iconId != 0) setImageDrawable(activity.getDrawable(iconId)?.mutate())
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER)
            }
            addView(icon)
        }
        header.addView(iconCircle)

        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(monoText(activity, "TAG OVERLAY", 11f, TEXT_SOFT, bold = true).apply {
                letterSpacing = 0.12f
            })
            val subRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(View(activity).apply {
                    background = roundBg(COLOR_RED_DOT, 3)
                    layoutParams = LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(5) }
                })
                addView(monoText(activity, "LOCAL WORKBENCH", 8.5f, TEXT_MUTED, bold = false).apply {
                    letterSpacing = 0.14f
                })
            }
            addView(subRow)
        }
        header.addView(titleCol)

        val hideBtn = TextView(activity).apply {
            text = "HIDE"
            setTextColor(TEXT_SOFT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.1f
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundBg(0xB8450A0A.toInt(), 7, BORDER_RED_BRIGHT, 1)
            setOnClickListener { closePanel() }
        }
        header.addView(hideBtn)

        // Header drag handler
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        header.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = panel.x
                    startY = panel.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    val maxX = max(dp(6).toFloat(), (parent.width - panel.width - dp(6)).toFloat())
                    val maxY = max(dp(6).toFloat(), (parent.height - panel.height - dp(6)).toFloat())
                    panel.x = (startX + dx).coerceIn(dp(6).toFloat(), maxX)
                    panel.y = (startY + dy).coerceIn(max(safeTop + dp(6), dp(6)).toFloat(), maxY)
                    panelX = panel.x
                    panelY = panel.y
                    true
                }
                else -> false
            }
        }
        panel.addView(header)
        panel.addView(divider(activity, BORDER_RED_SOFT))

        // Stats Strip
        val statsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0x90000000.toInt())
        }
        val fVal = monoText(activity, "0", 11f, TEXT_PRIMARY, bold = true).apply { gravity = Gravity.CENTER }
        val tVal = monoText(activity, "0", 11f, TEXT_PRIMARY, bold = true).apply { gravity = Gravity.CENTER }
        val mVal = monoText(activity, "0", 11f, 0xFFFCA5A5.toInt(), bold = true).apply { gravity = Gravity.CENTER }
        headerFilesCount = fVal
        headerTagsCount = tVal
        headerMatchedCount = mVal
        statsRow.addView(statCell(activity, fVal, "FILES"))
        statsRow.addView(vDivider(activity, BORDER_RED_SOFT))
        statsRow.addView(statCell(activity, tVal, "TAGS"))
        statsRow.addView(vDivider(activity, BORDER_RED_SOFT))
        statsRow.addView(statCell(activity, mVal, "MATCHED"))
        panel.addView(statsRow)
        panel.addView(divider(activity, BORDER_RED_SOFT))

        // Sub-tab Bar
        val tabBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0x75000000.toInt())
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        OverlayTab.entries.forEachIndexed { idx, tab ->
            val btn = TextView(activity).apply {
                text = tab.label.uppercase(Locale.ROOT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(7), dp(4), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(4)
                }
                setOnClickListener {
                    activeTab = tab
                    updateTabBar()
                    renderActiveTab()
                }
            }
            tabButtons[tab] = btn
            tabBar.addView(btn)
        }
        panel.addView(tabBar)
        panel.addView(divider(activity, BORDER_RED_SOFT))

        // Scrollable Body
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isFillViewport = false
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(12))
        }
        bodyContainer = body
        scroll.addView(body)
        panel.addView(scroll)

        panelView = panel
        parent.addView(panel)
        updateTabBar()
    }

    private fun openPanel() {
        val panel = panelView ?: return
        val parent = overlayLayer ?: return
        isOpen = true
        badgeView?.visibility = View.GONE

        val w = min(dp(356), parent.width - dp(20)).coerceAtLeast(dp(260))
        val h = min(dp(530), parent.height - dp(128) - safeTop - safeBottom).coerceAtLeast(dp(320))
        panel.layoutParams = FrameLayout.LayoutParams(w, h)
        panel.visibility = View.VISIBLE
        panel.post {
            if (panelX >= 0f && panelY >= 0f) {
                val maxX = max(dp(6).toFloat(), (parent.width - w - dp(6)).toFloat())
                val maxY = max(dp(6).toFloat(), (parent.height - h - dp(6)).toFloat())
                panel.x = panelX.coerceIn(dp(6).toFloat(), maxX)
                panel.y = panelY.coerceIn(max(safeTop + dp(6), dp(6)).toFloat(), maxY)
            } else {
                panel.x = ((parent.width - w) / 2f).coerceAtLeast(dp(8).toFloat())
                panel.y = (parent.height - h - dp(86) - safeBottom).toFloat().coerceAtLeast((safeTop + dp(12)).toFloat())
            }
        }
        recomputeMatches()
        updateBadgeAndStats()
        updateTabBar()
        renderActiveTab()
    }

    private fun closePanel() {
        isOpen = false
        panelView?.visibility = View.GONE
        badgeView?.visibility = View.VISIBLE
        updateBadgeAndStats()
    }

    private fun updateTabBar() {
        tabButtons.forEach { (tab, btn) ->
            val active = tab == activeTab
            btn.setTextColor(if (active) Color.WHITE else TEXT_MUTED)
            btn.background = if (active) {
                roundBg(0x55DC2626.toInt(), 8, BORDER_RED_BRIGHT, 1)
            } else {
                roundBg(0x66000000.toInt(), 8, 0x35EF4444.toInt(), 1)
            }
        }
    }

    private fun updateBadgeAndStats() {
        badgeCountText?.text = cachedMatchedCount.toString()
        badgeArmedDot?.visibility = if (armed && clickerPrefs.locked && clickerPrefs.target != null) View.VISIBLE else View.GONE
        headerFilesCount?.text = cachedExchanges.size.toString()
        headerTagsCount?.text = tags.count { it.enabled }.toString()
        headerMatchedCount?.text = cachedMatchedCount.toString()
    }

    private fun renderActiveTab() {
        val ctx = activityRef.get() ?: return
        val body = bodyContainer ?: return
        body.removeAllViews()
        when (activeTab) {
            OverlayTab.TAGS -> renderTagsTab(ctx, body)
            OverlayTab.FILES -> renderFilesTab(ctx, body)
            OverlayTab.AUTO -> renderAutoTab(ctx, body)
            OverlayTab.SCAN -> renderScanTab(ctx, body)
        }
    }

    // ==================== TAGS TAB ====================
    private fun renderTagsTab(ctx: ProxyActivity, body: LinearLayout) {
        val formCard = cardBox(ctx).apply {
            addView(monoText(ctx, "NEW TAG RULE", 9f, TEXT_MUTED, bold = true).apply { letterSpacing = 0.16f })
            val inputRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(6)
            }
            val labelInput = styledInput(ctx, "Label (e.g. Login)").apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val patternInput = styledInput(ctx, "Match text / regex").apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                    marginStart = dp(6)
                }
            }
            inputRow.addView(labelInput)
            inputRow.addView(patternInput)
            addView(inputRow)

            val ctrlRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = topMargin(7)
            }
            val modes = listOf("Contains", "Exact", "Regex")
            val modeSpinner = Spinner(ctx).apply {
                adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, modes).apply {
                    setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
                background = roundBg(BG_INPUT, 6, BORDER_RED_SOFT, 1)
                setPadding(dp(4), dp(2), dp(4), dp(2))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32))
            }
            val caseCheck = CheckBox(ctx).apply {
                text = "Aa"
                setTextColor(TEXT_SOFT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(6)
                }
            }
            val spacer = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
            val errView = monoText(ctx, "", 9f, TEXT_AMBER).apply {
                visibility = View.GONE
                layoutParams = topMargin(4)
            }
            val addBtn = crimsonBtn(ctx, "+ ADD TAG") {
                val pattern = patternInput.text.toString().trim()
                if (pattern.isEmpty()) return@crimsonBtn
                val mode = modes[modeSpinner.selectedItemPosition].lowercase(Locale.ROOT)
                if (mode == "regex" && runCatching { Pattern.compile(pattern) }.isFailure) {
                    errView.text = "Invalid regular expression."
                    errView.visibility = View.VISIBLE
                    return@crimsonBtn
                }
                val label = labelInput.text.toString().trim().ifEmpty { pattern.take(14) }
                tags.add(0, TagRule("tag-${System.currentTimeMillis()}", label, pattern, mode, caseCheck.isChecked, true))
                saveTags()
                recompileRules()
                recomputeMatches()
                updateBadgeAndStats()
                renderActiveTab()
            }
            ctrlRow.addView(modeSpinner)
            ctrlRow.addView(caseCheck)
            ctrlRow.addView(spacer)
            ctrlRow.addView(addBtn)
            addView(ctrlRow)
            addView(errView)
        }
        body.addView(formCard)

        // Suggested tags from captured traffic
        val suggestions = buildSuggestions()
        if (suggestions.isNotEmpty()) {
            body.addView(monoText(ctx, "SUGGESTED FROM TRAFFIC", 8.5f, TEXT_MUTED, bold = true).apply {
                letterSpacing = 0.14f
                layoutParams = topMargin(10)
            })
            val chipScroll = HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = topMargin(4)
            }
            val chipRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            suggestions.forEach { term ->
                chipRow.addView(TextView(ctx).apply {
                    text = "+ $term"
                    setTextColor(TEXT_SOFT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                    typeface = Typeface.MONOSPACE
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    background = roundBg(0x457F1D1D.toInt(), 6, BORDER_RED_SOFT, 1)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(5)
                    }
                    setOnClickListener {
                        tags.add(0, TagRule("tag-${System.currentTimeMillis()}-$term", term.uppercase(Locale.ROOT).take(12), term, "contains", false, true))
                        saveTags()
                        recompileRules()
                        recomputeMatches()
                        updateBadgeAndStats()
                        renderActiveTab()
                    }
                })
            }
            chipScroll.addView(chipRow)
            body.addView(chipScroll)
        }

        // Tag rules list
        if (tags.isEmpty()) {
            body.addView(cardBox(ctx).apply {
                layoutParams = topMargin(10)
                addView(monoText(ctx, "No tags configured yet.", 10.5f, TEXT_MUTED).apply { gravity = Gravity.CENTER })
            })
        } else {
            tags.forEach { tag ->
                val count = cachedTagCounts[tag.id] ?: 0
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(8), dp(8), dp(8))
                    background = roundBg(
                        if (tag.enabled) 0x40450A0A.toInt() else 0x55000000.toInt(),
                        10,
                        if (tag.enabled) BORDER_RED_SOFT else 0x25EF4444.toInt(),
                        1
                    )
                    layoutParams = topMargin(6)
                }

                val leftClick = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(View(ctx).apply {
                        background = roundBg(
                            if (tag.enabled) COLOR_RED_DOT else 0xFF450A0A.toInt(),
                            5,
                            if (tag.enabled) 0xAAEF4444.toInt() else BORDER_RED_SOFT,
                            1
                        )
                        layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) }
                    })
                    addView(LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        val topLine = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            addView(monoText(ctx, tag.label, 10.5f, TEXT_PRIMARY, bold = true))
                            addView(monoText(ctx, " ${tag.mode.uppercase(Locale.ROOT)}", 7.5f, TEXT_MUTED).apply {
                                setPadding(dp(4), 0, 0, 0)
                            })
                        }
                        addView(topLine)
                        addView(monoText(ctx, tag.pattern, 9.5f, TEXT_MUTED).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                    })
                    setOnClickListener {
                        val idx = tags.indexOfFirst { it.id == tag.id }
                        if (idx >= 0) {
                            tags[idx] = tags[idx].copy(enabled = !tags[idx].enabled)
                            saveTags()
                            recompileRules()
                            recomputeMatches()
                            updateBadgeAndStats()
                            renderActiveTab()
                        }
                    }
                }
                row.addView(leftClick)

                val countPill = monoText(ctx, count.toString(), 9.5f, TEXT_SOFT, bold = true).apply {
                    setPadding(dp(7), dp(3), dp(7), dp(3))
                    background = roundBg(0x88000000.toInt(), 5, BORDER_RED_SOFT, 1)
                    setOnClickListener {
                        activeTagId = tag.id
                        fileFilter = FileFilter.ALL
                        activeTab = OverlayTab.FILES
                        updateTabBar()
                        renderActiveTab()
                    }
                }
                row.addView(countPill)

                val delBtn = monoText(ctx, "✕", 11f, TEXT_MUTED, bold = true).apply {
                    setPadding(dp(8), dp(4), dp(4), dp(4))
                    setOnClickListener {
                        tags.removeAll { it.id == tag.id }
                        if (activeTagId == tag.id) activeTagId = null
                        saveTags()
                        recompileRules()
                        recomputeMatches()
                        updateBadgeAndStats()
                        renderActiveTab()
                    }
                }
                row.addView(delBtn)
                body.addView(row)
            }
        }
    }

    // ==================== FILES TAB ====================
    private fun renderFilesTab(ctx: ProxyActivity, body: LinearLayout) {
        val searchBox = styledInput(ctx, "Search host, path, tag...").apply {
            setText(fileSearch)
            setSelection(text.length)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    fileSearch = s?.toString().orEmpty()
                }
                override fun afterTextChanged(s: Editable?) {
                    // Debounced refresh
                    mainHandler.removeCallbacks(refreshRunnable)
                    mainHandler.postDelayed(refreshRunnable, 180L)
                }
            })
        }
        body.addView(searchBox)

        val filterRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = topMargin(6)
        }
        FileFilter.entries.forEach { f ->
            val selected = fileFilter == f && activeTagId == null
            filterRow.addView(monoText(ctx, f.label.uppercase(Locale.ROOT), 8.5f, if (selected) Color.WHITE else TEXT_MUTED, bold = true).apply {
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = roundBg(
                    if (selected) 0x55DC2626.toInt() else 0x66000000.toInt(),
                    5,
                    if (selected) BORDER_RED_BRIGHT else 0x35EF4444.toInt(),
                    1
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    fileFilter = f
                    activeTagId = null
                    renderActiveTab()
                }
            })
        }
        activeTagId?.let { tid ->
            val tLabel = tags.firstOrNull { it.id == tid }?.label ?: "Active"
            filterRow.addView(monoText(ctx, "$tLabel ×", 8.5f, Color.WHITE, bold = true).apply {
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = roundBg(0x66B91C1C.toInt(), 5, BORDER_RED_BRIGHT, 1)
                setOnClickListener {
                    activeTagId = null
                    renderActiveTab()
                }
            })
        }
        body.addView(filterRow)

        val q = fileSearch.trim().lowercase(Locale.ROOT)
        val grouped = LinkedHashMap<String, MutableList<ProxyExchange>>()
        for (ex in cachedExchanges) {
            val matched = cachedExchangeTags[ex.id] ?: emptyList()
            if (activeTagId != null && matched.none { it.id == activeTagId }) continue
            if (fileFilter == FileFilter.TAGGED && matched.isEmpty()) continue
            if (fileFilter == FileFilter.OK2XX && ex.status !in 200..299) continue
            if (fileFilter == FileFilter.ERR && ex.status < 400) continue
            val host = hostOf(ex)
            val path = pathOf(ex)
            if (q.isNotEmpty()) {
                val tagStr = matched.joinToString(" ") { "${it.label} ${it.pattern}" }
                val hay = "${ex.method} $host $path ${ex.status} ${ex.responseMime} $tagStr".lowercase(Locale.ROOT)
                if (!hay.contains(q)) continue
            }
            grouped.getOrPut(host) { mutableListOf() }.add(ex)
        }

        if (grouped.isEmpty()) {
            body.addView(cardBox(ctx).apply {
                layoutParams = topMargin(10)
                addView(monoText(ctx, "No matching captured files.", 10.5f, TEXT_MUTED).apply { gravity = Gravity.CENTER })
            })
            return
        }

        grouped.entries.sortedByDescending { it.value.size }.forEach { (host, items) ->
            val open = expandedHosts.contains(host) || grouped.size <= 2
            val folder = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = roundBg(0x66000000.toInt(), 10, BORDER_RED_SOFT, 1)
                layoutParams = topMargin(6)
            }
            val head = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(0x45450A0A.toInt())
                setPadding(dp(10), dp(7), dp(10), dp(7))
                addView(monoText(ctx, if (open) "▾" else "▸", 10f, COLOR_RED_DOT, bold = true))
                addView(monoText(ctx, " $host", 10.5f, TEXT_PRIMARY, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(monoText(ctx, items.size.toString(), 9.5f, TEXT_MUTED))
                setOnClickListener {
                    if (!expandedHosts.add(host)) expandedHosts.remove(host)
                    renderActiveTab()
                }
            }
            folder.addView(head)

            if (open) {
                items.take(40).forEach { ex ->
                    val selected = selectedExchangeId == ex.id
                    val matched = cachedExchangeTags[ex.id] ?: emptyList()
                    val rowWrap = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundColor(if (selected) BG_ACTIVE_ROW else Color.TRANSPARENT)
                        setPadding(dp(10), dp(6), dp(10), dp(6))
                        setOnClickListener {
                            selectedExchangeId = if (selected) null else ex.id
                            renderActiveTab()
                        }
                    }
                    val topLine = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(monoText(ctx, ex.method, 9.5f, 0xFFFCA5A5.toInt(), bold = true))
                        addView(monoText(ctx, " ${pathOf(ex)}", 9.5f, TEXT_SOFT).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        val stColor = when {
                            ex.status >= 400 -> TEXT_SOFT
                            ex.status >= 300 -> TEXT_AMBER
                            else -> TEXT_EMERALD
                        }
                        val stBg = when {
                            ex.status >= 400 -> 0x55DC2626.toInt()
                            ex.status >= 300 -> BG_AMBER_SOFT
                            else -> BG_EMERALD_SOFT
                        }
                        addView(monoText(ctx, ex.status.toString(), 8.5f, stColor, bold = true).apply {
                            setPadding(dp(5), dp(1), dp(5), dp(1))
                            background = roundBg(stBg, 4)
                        })
                    }
                    rowWrap.addView(topLine)
                    if (matched.isNotEmpty()) {
                        val chipLine = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            layoutParams = topMargin(3)
                            matched.take(5).forEach { tg ->
                                addView(monoText(ctx, tg.label.uppercase(Locale.ROOT), 7.5f, TEXT_SOFT, bold = true).apply {
                                    setPadding(dp(5), dp(1), dp(5), dp(1))
                                    background = roundBg(0xAA450A0A.toInt(), 4, BORDER_RED_SOFT, 1)
                                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                        marginEnd = dp(4)
                                    }
                                })
                            }
                        }
                        rowWrap.addView(chipLine)
                    }
                    folder.addView(divider(ctx, 0x25EF4444.toInt()))
                    folder.addView(rowWrap)
                }
            }
            body.addView(folder)
        }

        // Inspector for selected exchange
        val selId = selectedExchangeId ?: return
        val selected = cachedExchanges.firstOrNull { it.id == selId } ?: return
        val inspector = cardBox(ctx, border = BORDER_RED_BRIGHT).apply {
            layoutParams = topMargin(8)
            val topActions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                listOf("response", "request", "headers").forEach { side ->
                    val active = previewSide == side
                    addView(monoText(ctx, side.uppercase(Locale.ROOT), 8.5f, if (active) Color.WHITE else TEXT_MUTED, bold = true).apply {
                        setPadding(dp(6), dp(4), dp(6), dp(4))
                        background = if (active) roundBg(0x66DC2626.toInt(), 4) else null
                        setOnClickListener {
                            previewSide = side
                            renderActiveTab()
                        }
                    })
                }
                addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                addView(monoText(ctx, "COPY", 8.5f, TEXT_SOFT, bold = true).apply {
                    setPadding(dp(7), dp(4), dp(7), dp(4))
                    background = roundBg(0x66000000.toInt(), 4, BORDER_RED_SOFT, 1)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(5)
                    }
                    setOnClickListener {
                        copyText(ctx, previewContent(selected))
                    }
                })
                addView(crimsonBtn(ctx, "REPEATER") {
                    val full = runCatching { exchangeReader(selected.id) }.getOrNull() ?: selected
                    val req = full.request.ifBlank {
                        "GET ${pathOf(selected)} HTTP/1.1\r\nHost: ${hostOf(selected)}\r\n\r\n"
                    }
                    val scheme = if (full.isHttps) "https" else "http"
                    closePanel()
                    onSendToRepeater(req, scheme)
                })
            }
            addView(topActions)

            val previewText = previewContent(selected).take(3500).ifBlank { "(empty body)" }
            addView(monoText(ctx, previewText, 9f, TEXT_SOFT).apply {
                setBackgroundColor(0xBB000000.toInt())
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = topMargin(6)
                setTextIsSelectable(true)
            })
        }
        body.addView(inspector)
    }

    // ==================== AUTO TAB ====================
    private fun renderAutoTab(ctx: ProxyActivity, body: LinearLayout) {
        val clickerCard = cardBox(ctx, border = BORDER_RED).apply {
            val headRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(monoText(ctx, "CLICKER · <1ms ENGINE", 9f, TEXT_SOFT, bold = true).apply {
                    letterSpacing = 0.12f
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(monoText(
                    ctx,
                    if (armed) "ARMED ON" else "PAUSED",
                    9f,
                    if (armed) TEXT_EMERALD else TEXT_SOFT,
                    bold = true
                ).apply {
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    background = roundBg(
                        if (armed) BG_EMERALD_SOFT else 0x66450A0A.toInt(),
                        6,
                        if (armed) BORDER_EMERALD else BORDER_RED_SOFT,
                        1
                    )
                    setOnClickListener {
                        armed = !armed
                        if (armed) {
                            seenTriggerIds.clear()
                            cachedExchanges.forEach { seenTriggerIds.add(it.id) }
                            firedThisRound = false
                            lastStatusNote = if (clickerPrefs.locked && clickerPrefs.target != null) {
                                true to "Armed ON — watching live captures."
                            } else {
                                false to "Armed ON, lock a target button first."
                            }
                        } else {
                            lastStatusNote = null
                        }
                        updateBadgeAndStats()
                        renderActiveTab()
                    }
                })
            }
            addView(headRow)

            // Target Status
            val tgt = clickerPrefs.target
            val statusBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = roundBg(BG_INPUT, 8, BORDER_RED_SOFT, 1)
                layoutParams = topMargin(6)
                val line = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(monoText(ctx, if (tgt != null) "⊕ ${tgt.label}" else "No target button locked", 10f, TEXT_PRIMARY, bold = true).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    val badgeTxt = when {
                        firedThisRound -> "FIRED 1×R"
                        clickerPrefs.locked && tgt != null -> "LOCKED"
                        else -> "UNLOCKED"
                    }
                    val badgeBg = when {
                        firedThisRound -> BG_AMBER_SOFT
                        clickerPrefs.locked && tgt != null -> BG_EMERALD_SOFT
                        else -> 0x66450A0A.toInt()
                    }
                    val badgeCol = when {
                        firedThisRound -> TEXT_AMBER
                        clickerPrefs.locked && tgt != null -> TEXT_EMERALD
                        else -> TEXT_MUTED
                    }
                    addView(monoText(ctx, badgeTxt, 8f, badgeCol, bold = true).apply {
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                        background = roundBg(badgeBg, 4)
                    })
                }
                addView(line)
                if (tgt != null) {
                    addView(monoText(ctx, "(${tgt.x.roundToInt()}, ${tgt.y.roundToInt()}) · ${tgt.mode} · Hits: $clickHits${lastLatencyMs?.let { " · %.2f ms".format(it) } ?: ""}", 8.5f, TEXT_MUTED).apply {
                        layoutParams = topMargin(2)
                    })
                }
            }
            addView(statusBox)

            // Action Grid Row 1
            val r1 = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(6)
            }
            r1.addView(crimsonBtn(ctx, "⊕ PICK BUTTON") {
                pinPlacing = false
                pinOverlayView?.visibility = View.GONE
                pickingView = true
                pickerBannerView?.visibility = View.VISIBLE
                closePanel()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            r1.addView(darkBtn(ctx, if (pinPlacing) "CANCEL PIN" else "◎ PIN X,Y") {
                pickingView = false
                pickerBannerView?.visibility = View.GONE
                pinPlacing = !pinPlacing
                if (pinPlacing) {
                    val parent = overlayLayer
                    val cur = clickerPrefs.target
                    pinX = cur?.x ?: ((parent?.width ?: 400) * 0.5f)
                    pinY = cur?.y ?: ((parent?.height ?: 800) * 0.45f)
                    updatePinOverlay()
                    pinOverlayView?.visibility = View.VISIBLE
                } else {
                    pinOverlayView?.visibility = View.GONE
                }
                renderActiveTab()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6)
                }
            })
            addView(r1)

            // Action Grid Row 2
            val r2 = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(6)
            }
            r2.addView(darkBtn(ctx, "▶ TEST CLICK") {
                fireLockedClick("TEST")
                renderActiveTab()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            r2.addView(emeraldBtn(ctx, "⚡ MATCH TEST") {
                runMatchTest()
                renderActiveTab()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6)
                }
            })
            addView(r2)

            // Trigger Tag + Cooldown + Round-Once row
            val optRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = topMargin(6)
            }
            val onceBtn = monoText(ctx, if (clickerPrefs.roundOnce) "1×/R ON" else "1×/R OFF", 8.5f, if (clickerPrefs.roundOnce) TEXT_EMERALD else TEXT_MUTED, bold = true).apply {
                setPadding(dp(7), dp(5), dp(7), dp(5))
                background = roundBg(if (clickerPrefs.roundOnce) BG_EMERALD_SOFT else 0x55000000.toInt(), 5, if (clickerPrefs.roundOnce) BORDER_EMERALD else BORDER_RED_SOFT, 1)
                setOnClickListener {
                    clickerPrefs = clickerPrefs.copy(roundOnce = !clickerPrefs.roundOnce)
                    firedThisRound = false
                    saveClicker()
                    renderActiveTab()
                }
            }
            val resetLatch = darkBtn(ctx, "↺ RESET") {
                firedThisRound = false
                lastStatusNote = true to "Round lock cleared."
                renderActiveTab()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(6)
                }
            }
            val unlockBtn = darkBtn(ctx, "UNLOCK") {
                clickerPrefs = clickerPrefs.copy(locked = false)
                saveClicker()
                updateTargetRing()
                updateBadgeAndStats()
                renderActiveTab()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(6)
                }
            }
            optRow.addView(onceBtn)
            optRow.addView(resetLatch)
            optRow.addView(unlockBtn)
            addView(optRow)

            // Trigger rule spinner
            val ruleOptions = mutableListOf("Trigger: Any enabled tag")
            tags.forEach { ruleOptions.add("Tag: ${it.label}") }
            val currentIdx = if (clickerPrefs.triggerTagId.isBlank()) 0
            else (tags.indexOfFirst { it.id == clickerPrefs.triggerTagId } + 1).coerceAtLeast(0)
            val ruleSpinner = Spinner(ctx).apply {
                adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, ruleOptions)
                setSelection(currentIdx)
                background = roundBg(BG_INPUT, 6, BORDER_RED_SOFT, 1)
                layoutParams = topMargin(6)
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        val nextId = if (position == 0) "" else tags.getOrNull(position - 1)?.id.orEmpty()
                        if (nextId != clickerPrefs.triggerTagId) {
                            clickerPrefs = clickerPrefs.copy(triggerTagId = nextId)
                            saveClicker()
                        }
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            }
            addView(ruleSpinner)

            lastStatusNote?.let { (ok, note) ->
                addView(monoText(ctx, note, 9f, if (ok) TEXT_EMERALD else TEXT_AMBER).apply {
                    setPadding(dp(7), dp(5), dp(7), dp(5))
                    background = roundBg(if (ok) BG_EMERALD_SOFT else BG_AMBER_SOFT, 6, if (ok) BORDER_EMERALD else BORDER_AMBER, 1)
                    layoutParams = topMargin(6)
                })
            }
        }
        body.addView(clickerCard)

        // Round Tag Finder Card (2R / 3R)
        val scannerCard = cardBox(ctx).apply {
            layoutParams = topMargin(8)
            val headRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(monoText(ctx, "ROUND TAG FINDER", 9f, TEXT_SOFT, bold = true).apply {
                    letterSpacing = 0.12f
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                listOf(2, 3).forEach { req ->
                    val sel = clickerPrefs.requiredRounds == req
                    addView(monoText(ctx, "${req}R", 8.5f, if (sel) Color.WHITE else TEXT_MUTED, bold = true).apply {
                        setPadding(dp(7), dp(3), dp(7), dp(3))
                        background = roundBg(if (sel) 0x66DC2626.toInt() else 0x55000000.toInt(), 4, if (sel) BORDER_RED_BRIGHT else BORDER_RED_SOFT, 1)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = dp(4)
                        }
                        setOnClickListener {
                            clickerPrefs = clickerPrefs.copy(requiredRounds = req)
                            saveClicker()
                            if (manualRounds.isNotEmpty()) scanResult = analyzeRounds(manualRounds, "manual", req)
                            else if (scanResult != null) runAutoScanHistory()
                            renderActiveTab()
                        }
                    })
                }
            }
            addView(headRow)

            val btnRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(6)
                addView(crimsonBtn(ctx, if (watchingRounds) "MARK CRASH" else "WATCH LIVE") {
                    if (!watchingRounds) {
                        seenRoundIds.clear()
                        cachedExchanges.forEach { seenRoundIds.add(it.id) }
                        activeRoundExchanges.clear()
                        watchingRounds = true
                    } else {
                        manualRounds.add(RoundSnapshot(manualRounds.size + 1, activeRoundExchanges.toList()))
                        activeRoundExchanges.clear()
                        firedThisRound = false
                        scanResult = analyzeRounds(manualRounds, "manual", clickerPrefs.requiredRounds)
                    }
                    renderActiveTab()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(darkBtn(ctx, "AUTO-SCAN") {
                    runAutoScanHistory()
                    renderActiveTab()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(6)
                    }
                })
                addView(darkBtn(ctx, "CLR") {
                    watchingRounds = false
                    manualRounds.clear()
                    activeRoundExchanges.clear()
                    scanResult = null
                    renderActiveTab()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(6)
                    }
                })
            }
            addView(btnRow)

            if (watchingRounds) {
                addView(monoText(ctx, "Recording round ${manualRounds.size + 1} · ${activeRoundExchanges.size} req captured", 8.5f, TEXT_EMERALD).apply {
                    layoutParams = topMargin(5)
                })
            }

            scanResult?.let { res ->
                addView(monoText(ctx, "Rounds: ${res.totalRounds} (${res.detectionMode}) · Verified: ${res.verifiedCount} (${res.requiredRounds}R streak)", 8.5f, TEXT_MUTED).apply {
                    layoutParams = topMargin(6)
                })
                val fScroll = HorizontalScrollView(ctx).apply {
                    isHorizontalScrollBarEnabled = false
                    layoutParams = topMargin(5)
                }
                val fRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                CandidateFilter.entries.forEach { cf ->
                    val sel = candidateFilter == cf
                    fRow.addView(monoText(ctx, cf.label.uppercase(Locale.ROOT), 8f, if (sel) Color.WHITE else TEXT_MUTED, bold = true).apply {
                        setPadding(dp(6), dp(3), dp(6), dp(3))
                        background = roundBg(if (sel) 0x55DC2626.toInt() else 0x55000000.toInt(), 4, if (sel) BORDER_RED_BRIGHT else 0x30EF4444.toInt(), 1)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(4)
                        }
                        setOnClickListener {
                            candidateFilter = cf
                            renderActiveTab()
                        }
                    })
                }
                fScroll.addView(fRow)
                addView(fScroll)

                val visible = res.candidates.filter {
                    when (candidateFilter) {
                        CandidateFilter.ALL -> true
                        CandidateFilter.VERIFIED -> it.verified
                        CandidateFilter.ONCE -> it.onceEveryRound
                        CandidateFilter.PRECRASH -> it.inPreCrashWindow
                        CandidateFilter.FILES -> it.isFileLoad
                    }
                }.take(16)

                if (visible.isEmpty()) {
                    addView(monoText(ctx, "No candidates match this filter.", 9f, TEXT_MUTED).apply { layoutParams = topMargin(6) })
                } else {
                    visible.forEach { cand ->
                        val cRow = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(8), dp(6), dp(8), dp(6))
                            background = roundBg(0x66000000.toInt(), 7, if (cand.verified) BORDER_EMERALD else BORDER_RED_SOFT, 1)
                            layoutParams = topMargin(5)
                            addView(LinearLayout(ctx).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                addView(monoText(ctx, "${cand.label} (${cand.consecutiveStreak}/${cand.requiredRounds}R)", 9.5f, if (cand.verified) TEXT_EMERALD else TEXT_PRIMARY, bold = true))
                                addView(monoText(ctx, cand.pattern, 8.5f, TEXT_MUTED).apply {
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                })
                            })
                            addView(crimsonBtn(ctx, if (cand.verified) "ARM" else "ADD") {
                                applyCandidate(cand)
                                renderActiveTab()
                            })
                        }
                        addView(cRow)
                    }
                }
            }
        }
        body.addView(scannerCard)
    }

    // ==================== SCAN TAB ====================
    private fun renderScanTab(ctx: ProxyActivity, body: LinearLayout) {
        body.addView(crimsonBtn(ctx, if (analyzingFile) "ANALYZING LOCALLY..." else "⇪ SELECT LOCAL FILE (MAX 20 MB)") {
            if (analyzingFile) return@crimsonBtn
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            runCatching { ctx.startActivityForResult(intent, PICK_FILE_REQUEST) }
                .onFailure { Toast.makeText(ctx, "No file picker available.", Toast.LENGTH_SHORT).show() }
        }.apply {
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })

        body.addView(monoText(ctx, "100% device-local inspection · nothing is uploaded", 8.5f, TEXT_MUTED).apply {
            gravity = Gravity.CENTER
            layoutParams = topMargin(5)
        })

        analyzeError?.let { err ->
            body.addView(monoText(ctx, err, 9.5f, TEXT_AMBER).apply {
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = roundBg(BG_AMBER_SOFT, 8, BORDER_AMBER, 1)
                layoutParams = topMargin(8)
            })
        }

        val res = fileAnalysis ?: return
        val card = cardBox(ctx).apply {
            layoutParams = topMargin(8)
            val titleRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(monoText(ctx, res.name, 10.5f, TEXT_PRIMARY, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(monoText(ctx, formatBytes(res.sizeBytes), 9.5f, TEXT_MUTED))
            }
            addView(titleRow)

            val g1 = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(6)
                addView(metricTile(ctx, "PRINTABLE", "${res.printableRatio}%"))
                addView(metricTile(ctx, "JSON VALID", if (res.isJson) "YES" else "NO").apply {
                    (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
                })
            }
            val g2 = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(6)
                addView(metricTile(ctx, "HASH TOKENS", res.hashLikeCount.toString()))
                addView(metricTile(ctx, "LINES", res.lineCount.toString()).apply {
                    (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
                })
            }
            addView(g1)
            addView(g2)

            res.sha256?.let {
                addView(monoText(ctx, "SHA-256: $it…", 8.5f, TEXT_MUTED).apply { layoutParams = topMargin(6) })
            }
            if (res.jsonKeys.isNotEmpty()) {
                addView(monoText(ctx, "Keys: ${res.jsonKeys.joinToString(", ")}", 8.5f, TEXT_SOFT).apply { layoutParams = topMargin(5) })
            }
            res.keywordCounts.forEach { (k, c) ->
                val kr = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = topMargin(3)
                    addView(monoText(ctx, k, 9f, TEXT_MUTED).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    addView(monoText(ctx, c.toString(), 9f, TEXT_PRIMARY, bold = true))
                }
                addView(kr)
            }
            if (res.numberSamples.isNotEmpty()) {
                addView(monoText(ctx, "Decimals: ${res.numberSamples.joinToString(", ")}", 8.5f, TEXT_SOFT).apply { layoutParams = topMargin(5) })
            }
            val previewHead = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = topMargin(7)
                addView(monoText(ctx, "SAFE PREVIEW${if (res.truncated) " (TRUNCATED)" else ""}", 8f, TEXT_MUTED).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(monoText(ctx, "COPY", 8.5f, TEXT_SOFT, bold = true).apply {
                    setOnClickListener { copyText(ctx, res.preview) }
                })
            }
            addView(previewHead)
            addView(monoText(ctx, res.preview.ifBlank { "(empty file)" }, 8.5f, TEXT_SOFT).apply {
                setBackgroundColor(0xBB000000.toInt())
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = topMargin(4)
                setTextIsSelectable(true)
            })
        }
        body.addView(card)
    }

    // ==================== VISUAL PICKER & TARGET RING ====================
    private fun buildTargetRing(activity: ProxyActivity, parent: FrameLayout) {
        val ring = FrameLayout(activity).apply {
            tag = TAG_OVERLAY_MARKER
            visibility = View.GONE
            background = roundBg(0x28EF4444.toInt(), 18, BORDER_RED_BRIGHT, 2)
            layoutParams = FrameLayout.LayoutParams(dp(36), dp(36))
            addView(View(activity).apply {
                background = roundBg(COLOR_RED_DOT, 3)
                layoutParams = FrameLayout.LayoutParams(dp(6), dp(6), Gravity.CENTER)
            })
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        targetRingView = ring
        parent.addView(ring)
    }

    private fun updateTargetRing() {
        val ring = targetRingView ?: return
        val tgt = clickerPrefs.target
        if (pinPlacing || !clickerPrefs.locked || tgt == null) {
            ring.visibility = View.GONE
            return
        }
        ring.visibility = View.VISIBLE
        ring.background = roundBg(
            if (armed) 0x35EF4444.toInt() else 0x1CEF4444.toInt(),
            18,
            if (armed) BORDER_RED_BRIGHT else BORDER_RED_SOFT,
            2
        )
        ring.x = tgt.x - dp(18)
        ring.y = tgt.y - dp(18)
    }

    private fun flashTargetRing() {
        val ring = targetRingView ?: return
        ring.background = roundBg(0x6610B981.toInt(), 18, BORDER_EMERALD, 2)
        ring.scaleX = 1.4f
        ring.scaleY = 1.4f
        ring.animate().scaleX(1f).scaleY(1f).setDuration(260L).withEndAction {
            updateTargetRing()
        }.start()
    }

    private fun buildPinOverlay(activity: ProxyActivity, parent: FrameLayout) {
        val pin = FrameLayout(activity).apply {
            tag = TAG_OVERLAY_MARKER
            visibility = View.GONE
            elevation = dp(18).toFloat()
            layoutParams = FrameLayout.LayoutParams(dp(112), dp(112))
        }
        val coord = monoText(activity, "0,0", 8.5f, TEXT_SOFT, bold = true).apply {
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = roundBg(0xEE140407.toInt(), 5, BORDER_RED_BRIGHT, 1)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        }
        pinCoordLabel = coord
        pin.addView(coord)

        val circle = FrameLayout(activity).apply {
            background = roundBg(0x45DC2626.toInt(), 24, BORDER_RED_BRIGHT, 2)
            layoutParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER)
            addView(monoText(activity, "⊕", 20f, Color.WHITE, bold = true).apply { gravity = Gravity.CENTER })
        }
        pin.addView(circle)

        val lockBtn = monoText(activity, "LOCK HERE", 9f, Color.WHITE, bold = true).apply {
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundBg(0xFFDC2626.toInt(), 6, 0xFFFCA5A5.toInt(), 1)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            setOnClickListener {
                clickerPrefs = clickerPrefs.copy(
                    target = LockedTarget("Pin (${pinX.roundToInt()},${pinY.roundToInt()})", pinX, pinY, View.NO_ID, "point"),
                    locked = true
                )
                lockedViewRef = null
                saveClicker()
                pinPlacing = false
                pinOverlayView?.visibility = View.GONE
                lastStatusNote = true to "Locked (${pinX.roundToInt()}, ${pinY.roundToInt()})"
                updateTargetRing()
                updateBadgeAndStats()
                if (isOpen && activeTab == OverlayTab.AUTO) renderActiveTab()
            }
        }
        pin.addView(lockBtn)

        var downRawX = 0f
        var downRawY = 0f
        var ox = 0f
        var oy = 0f
        pin.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    ox = pinX
                    oy = pinY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    pinX = (ox + (ev.rawX - downRawX)).coerceIn(dp(12).toFloat(), max(dp(12).toFloat(), (parent.width - dp(12)).toFloat()))
                    pinY = (oy + (ev.rawY - downRawY)).coerceIn(dp(12).toFloat(), max(dp(12).toFloat(), (parent.height - dp(12)).toFloat()))
                    updatePinOverlay()
                    true
                }
                else -> false
            }
        }

        pinOverlayView = pin
        parent.addView(pin)
    }

    private fun updatePinOverlay() {
        val pin = pinOverlayView ?: return
        pin.x = pinX - dp(56)
        pin.y = pinY - dp(56)
        pinCoordLabel?.text = "${pinX.roundToInt()},${pinY.roundToInt()}"
    }

    private fun buildPickerBanner(activity: ProxyActivity, parent: FrameLayout) {
        val catcher = FrameLayout(activity).apply {
            tag = TAG_OVERLAY_MARKER
            visibility = View.GONE
            elevation = dp(20).toFloat()
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(0x28000000)
        }
        val pill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(10), dp(8))
            background = roundBg(0xF0140407.toInt(), 22, BORDER_RED_BRIGHT, 1)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(22) + safeTop
            }
            addView(monoText(activity, "⊕ Tap any button to lock", 10f, TEXT_SOFT, bold = true))
            addView(monoText(activity, "CANCEL", 9f, Color.WHITE, bold = true).apply {
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = roundBg(0xAA7F1D1D.toInt(), 10, BORDER_RED_SOFT, 1)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(10)
                }
                setOnClickListener {
                    pickingView = false
                    catcher.visibility = View.GONE
                    openPanel()
                }
            })
        }
        catcher.addView(pill)

        catcher.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_UP) {
                val tx = ev.x
                val ty = ev.y
                pickingView = false
                catcher.visibility = View.GONE
                val found = findClickableAt(root, tx, ty)
                val label = found?.let(::describeView) ?: "Point (${tx.roundToInt()},${ty.roundToInt()})"
                clickerPrefs = clickerPrefs.copy(
                    target = LockedTarget(label, tx, ty, found?.id ?: View.NO_ID, if (found != null) "view" else "point"),
                    locked = true
                )
                lockedViewRef = found?.let(::WeakReference)
                saveClicker()
                lastStatusNote = true to "Locked \"$label\" (${tx.roundToInt()}, ${ty.roundToInt()})"
                updateTargetRing()
                activeTab = OverlayTab.AUTO
                openPanel()
                true
            } else {
                ev.actionMasked == MotionEvent.ACTION_DOWN
            }
        }
        pickerBannerView = catcher
        parent.addView(catcher)
    }

    private fun findClickableAt(container: View, x: Float, y: Float): View? {
        if (container.tag == TAG_OVERLAY_MARKER || container.visibility != View.VISIBLE) return null
        val loc = IntArray(2)
        val rootLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        container.getLocationOnScreen(loc)
        val lx = loc[0] - rootLoc[0]
        val ly = loc[1] - rootLoc[1]
        if (x < lx || x > lx + container.width || y < ly || y > ly + container.height) return null

        if (container is ViewGroup) {
            for (i in container.childCount - 1 downTo 0) {
                val child = container.getChildAt(i)
                val hit = findClickableAt(child, x, y)
                if (hit != null) return hit
            }
        }
        return if (container.isClickable && container.isEnabled) container else null
    }

    private fun describeView(v: View): String {
        val desc = v.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotEmpty()) return desc.take(24)
        if (v is TextView) {
            val txt = v.text?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            if (txt.isNotEmpty()) return txt.take(24)
        }
        return v.javaClass.simpleName.take(20)
    }

    // ==================== <1ms CLICKER ENGINE ====================
    private fun matchAndFire(haystack: String): Boolean {
        if (!armed || !clickerPrefs.locked || clickerPrefs.target == null) return false
        if (clickerPrefs.roundOnce && firedThisRound) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastClickAtMs < clickerPrefs.cooldownMs) return false

        val rules = if (clickerPrefs.triggerTagId.isNotBlank()) {
            compiledRules.filter { it.id == clickerPrefs.triggerTagId }
        } else compiledRules
        if (rules.isEmpty()) return false

        val t0 = System.nanoTime()
        val lower = haystack.lowercase(Locale.ROOT)
        for (rule in rules) {
            if (testCompiled(rule, haystack, lower)) {
                val ok = fireLockedClick(rule.label, t0)
                if (ok && clickerPrefs.roundOnce) {
                    firedThisRound = true
                }
                return ok
            }
        }
        return false
    }

    private fun runMatchTest() {
        val tgt = clickerPrefs.target
        if (!clickerPrefs.locked || tgt == null) {
            lastStatusNote = false to "Lock a target button first before Match Test."
            return
        }
        val rule = if (clickerPrefs.triggerTagId.isNotBlank()) {
            tags.firstOrNull { it.id == clickerPrefs.triggerTagId && it.enabled }
        } else tags.firstOrNull { it.enabled }
        if (rule == null) {
            lastStatusNote = false to "Enable at least one Tag rule first."
            return
        }
        val prevArmed = armed
        val prevFired = firedThisRound
        val prevLast = lastClickAtMs
        armed = true
        firedThisRound = false
        lastClickAtMs = 0L
        val sample = if (rule.mode == "regex") rule.pattern.replace("\\b", "").replace("^", "").replace("$", "") else "MATCH_TEST ${rule.pattern}"
        val ok = matchAndFire(sample)
        armed = prevArmed
        firedThisRound = prevFired
        lastClickAtMs = prevLast
        if (!ok) lastStatusNote = false to "Rule \"${rule.label}\" did not match synthetic test."
    }

    private fun fireLockedClick(label: String, startNano: Long = System.nanoTime()): Boolean {
        val tgt = clickerPrefs.target ?: run {
            lastStatusNote = false to "No target button locked."
            return false
        }
        val hitView = lockedViewRef?.get()?.takeIf { it.isAttachedToWindow && it.isShown }
            ?: findClickableAt(root, tgt.x, tgt.y)?.also { lockedViewRef = WeakReference(it) }

        val dispatchOk = runCatching {
            if (hitView != null && tgt.mode == "view") {
                hitView.performClick()
            } else {
                val rootLoc = IntArray(2)
                root.getLocationOnScreen(rootLoc)
                val now = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, tgt.x, tgt.y, 0)
                val up = MotionEvent.obtain(now, now + 4L, MotionEvent.ACTION_UP, tgt.x, tgt.y, 0)
                // Dispatch directly to root excluding overlay layer
                val target = findNonOverlayChild(tgt.x, tgt.y)
                if (target != null) {
                    val cLoc = IntArray(2)
                    target.getLocationOnScreen(cLoc)
                    val dx = tgt.x - (cLoc[0] - rootLoc[0])
                    val dy = tgt.y - (cLoc[1] - rootLoc[1])
                    val cd = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, dx, dy, 0)
                    val cu = MotionEvent.obtain(now, now + 4L, MotionEvent.ACTION_UP, dx, dy, 0)
                    target.dispatchTouchEvent(cd)
                    target.dispatchTouchEvent(cu)
                    cd.recycle()
                    cu.recycle()
                }
                down.recycle()
                up.recycle()
                true
            }
        }.getOrDefault(false)

        val ms = max(0.01, (System.nanoTime() - startNano) / 1_000_000.0)
        if (!dispatchOk) {
            lastStatusNote = false to "Unable to click target on current screen."
            return false
        }
        lastClickAtMs = SystemClock.elapsedRealtime()
        lastLatencyMs = ms
        lastTriggeredLabel = label
        clickHits++
        lastStatusNote = true to "Clicked \"${tgt.label}\" in %.2f ms".format(ms)
        mainHandler.post { flashTargetRing() }
        return true
    }

    private fun findNonOverlayChild(x: Float, y: Float): View? {
        for (i in root.childCount - 1 downTo 0) {
            val child = root.getChildAt(i)
            if (child.tag == TAG_OVERLAY_MARKER || child.visibility != View.VISIBLE) continue
            if (x >= child.x && x <= child.x + child.width && y >= child.y && y <= child.y + child.height) {
                return child
            }
        }
        return null
    }

    // ==================== MATCHING & ROUND SCANNER ====================
    private fun recomputeMatches() {
        cachedExchangeTags.clear()
        cachedTagCounts.clear()
        tags.forEach { cachedTagCounts[it.id] = 0 }
        var matchedFiles = 0
        val rules = compiledRules
        for (ex in cachedExchanges) {
            val hay = buildHaystack(ex)
            val lower = hay.lowercase(Locale.ROOT)
            val list = ArrayList<TagRule>()
            for (r in rules) {
                if (testCompiled(r, hay, lower)) {
                    val tr = tags.firstOrNull { it.id == r.id } ?: continue
                    list.add(tr)
                    cachedTagCounts[tr.id] = (cachedTagCounts[tr.id] ?: 0) + 1
                }
            }
            cachedExchangeTags[ex.id] = list
            if (list.isNotEmpty()) matchedFiles++
        }
        cachedMatchedCount = matchedFiles
    }

    private fun testCompiled(rule: CompiledRule, hay: String, lowerHay: String): Boolean {
        if (rule.mode == "regex") {
            return rule.regex?.matcher(hay)?.find() == true
        }
        val src = if (rule.caseSensitive) hay else lowerHay
        val tgt = if (rule.caseSensitive) rule.pattern else rule.lowerPattern
        if (rule.mode == "exact") {
            return TOKEN_SPLIT_RX.split(src).any { it == tgt }
        }
        return src.contains(tgt)
    }

    private fun buildHaystack(ex: ProxyExchange): String {
        val bodySample = if (ex.responseBody.isNotEmpty()) {
            String(ex.responseBody, 0, min(ex.responseBody.size, 8192), StandardCharsets.UTF_8)
        } else ""
        return "${ex.method} ${ex.target}\n${ex.responseMime}\n${ex.status}\n${ex.request}\n${ex.responseHeaders}\n$bodySample"
    }

    private fun buildSuggestions(): List<String> {
        val existing = tags.map { it.pattern.lowercase(Locale.ROOT) }.toSet()
        val freq = HashMap<String, Int>()
        cachedExchanges.take(80).forEach { ex ->
            pathOf(ex).split(Regex("[/?&=._-]+")).forEach { seg ->
                if (seg.length in 3..18 && seg[0].isLetter()) {
                    val low = seg.lowercase(Locale.ROOT)
                    if (low !in existing && low !in setOf("http", "https", "html", "json", "true", "false")) {
                        freq[low] = (freq[low] ?: 0) + 1
                    }
                }
            }
        }
        return freq.entries.sortedByDescending { it.value }.take(6).map { it.key }
    }

    private fun isCrashMarker(ex: ProxyExchange): Boolean {
        val path = pathOf(ex).lowercase(Locale.ROOT)
        if (CRASH_HINTS.any { path.contains(it) }) return true
        if (ex.responseBody.isNotEmpty()) {
            val sample = String(ex.responseBody, 0, min(ex.responseBody.size, 2048), StandardCharsets.UTF_8).lowercase(Locale.ROOT)
            if (CRASH_HINTS.any { sample.contains("\"$it\"") }) return true
        }
        return false
    }

    private fun runAutoScanHistory() {
        val ordered = cachedExchanges.reversed()
        val rounds = mutableListOf<RoundSnapshot>()
        val cur = mutableListOf<ProxyExchange>()
        for (ex in ordered) {
            cur.add(ex)
            if (isCrashMarker(ex)) {
                rounds.add(RoundSnapshot(rounds.size + 1, cur.toList()))
                cur.clear()
            }
        }
        if (cur.isNotEmpty()) rounds.add(RoundSnapshot(rounds.size + 1, cur.toList()))
        val mode = if (rounds.size > 1) "marker" else "single"
        scanResult = analyzeRounds(rounds, mode, clickerPrefs.requiredRounds)
        candidateFilter = if ((scanResult?.verifiedCount ?: 0) > 0) CandidateFilter.VERIFIED else CandidateFilter.ALL
    }

    private fun analyzeRounds(rounds: List<RoundSnapshot>, mode: String, req: Int): RoundScanResult {
        val keyHits = LinkedHashMap<String, Triple<String, String, MutableMap<Int, Int>>>()
        val preCrashKeys = mutableSetOf<String>()
        val fileKeys = mutableSetOf<String>()

        for (round in rounds) {
            val tailStart = max(0, round.exchanges.size - 4)
            round.exchanges.forEachIndexed { idx, ex ->
                val p = pathOf(ex)
                val tokens = mutableListOf<Triple<String, String, Boolean>>()
                if (p.length > 2) tokens.add(Triple(p.substringBefore('?'), "path:${p.substringBefore('?')}", FILE_EXT_RX.matcher(p).find()))
                if (ex.responseBody.isNotEmpty()) {
                    val text = String(ex.responseBody, 0, min(ex.responseBody.size, 16_384), StandardCharsets.UTF_8)
                    val m = TOKEN_KEY_RX.matcher(text)
                    var found = 0
                    while (m.find() && found < 8) {
                        val valStr = m.group(2) ?: continue
                        tokens.add(Triple(valStr, "ev:$valStr", false))
                        found++
                    }
                }
                for ((pattern, key, isFile) in tokens) {
                    val entry = keyHits.getOrPut(key) { Triple(pattern.takeLast(18), pattern, HashMap()) }
                    entry.third[round.id] = (entry.third[round.id] ?: 0) + 1
                    if (idx >= tailStart) preCrashKeys.add(key)
                    if (isFile) fileKeys.add(key)
                }
            }
        }

        val candidates = keyHits.entries.map { (key, info) ->
            val hitsByRound = info.third
            val hitCount = hitsByRound.size
            var maxStreak = 0
            var curStreak = 0
            for (r in rounds) {
                if (hitsByRound.containsKey(r.id)) {
                    curStreak++
                    if (curStreak > maxStreak) maxStreak = curStreak
                } else {
                    curStreak = 0
                }
            }
            val onceEvery = hitCount > 0 && hitsByRound.values.all { it == 1 }
            DiscoveredCandidate(
                key = key,
                label = info.first.ifBlank { info.second.take(14) },
                pattern = info.second,
                mode = "contains",
                roundsHit = hitCount,
                totalRounds = rounds.size,
                consecutiveStreak = maxStreak,
                requiredRounds = req,
                verified = rounds.size >= req && maxStreak >= req,
                onceEveryRound = onceEvery,
                inPreCrashWindow = preCrashKeys.contains(key),
                isFileLoad = fileKeys.contains(key),
            )
        }.sortedWith(
            compareByDescending<DiscoveredCandidate> { it.verified }
                .thenByDescending { it.consecutiveStreak }
                .thenByDescending { it.onceEveryRound }
                .thenByDescending { it.inPreCrashWindow }
        )

        return RoundScanResult(
            totalRounds = rounds.size,
            requiredRounds = req,
            detectionMode = mode,
            verifiedCount = candidates.count { it.verified },
            candidates = candidates,
        )
    }

    private fun applyCandidate(cand: DiscoveredCandidate) {
        val existing = tags.firstOrNull { it.pattern.equals(cand.pattern, ignoreCase = true) }
        val id = if (existing != null) {
            val idx = tags.indexOf(existing)
            if (idx >= 0) tags[idx] = existing.copy(enabled = true)
            existing.id
        } else {
            val nid = "tag-${System.currentTimeMillis()}"
            tags.add(0, TagRule(nid, cand.label, cand.pattern, cand.mode, false, true))
            nid
        }
        clickerPrefs = clickerPrefs.copy(triggerTagId = id)
        saveTags()
        saveClicker()
        recompileRules()
        recomputeMatches()
        if (cand.verified) {
            seenTriggerIds.clear()
            cachedExchanges.forEach { seenTriggerIds.add(it.id) }
            firedThisRound = false
            armed = true
            lastStatusNote = true to "Verified (${cand.consecutiveStreak}/${cand.requiredRounds}R) & Armed \"${cand.label}\""
        } else {
            lastStatusNote = false to "Added \"${cand.label}\" · waiting ${cand.requiredRounds}R streak."
        }
        updateBadgeAndStats()
    }

    // ==================== LOCAL FILE ANALYZER ====================
    private fun analyzeUri(ctx: Context, uri: Uri): FileAnalysis {
        var name = "local-file"
        var size = 0L
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx)
                if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
            }
        }
        if (size > MAX_ANALYZE_BYTES) {
            throw IllegalArgumentException("File is ${formatBytes(size)}. Maximum local limit is 20 MB.")
        }
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16_384)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_ANALYZE_BYTES) {
                    throw IllegalArgumentException("File exceeds 20 MB local limit.")
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: throw IllegalStateException("Cannot open selected file.")

        val sampleLen = min(bytes.size, 262_144)
        var printable = 0
        for (i in 0 until sampleLen) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 9 || b == 10 || b == 13 || b in 32..126 || b >= 128) printable++
        }
        val ratio = if (sampleLen == 0) 100.0 else ((printable.toDouble() / sampleLen) * 1000.0).roundToInt() / 10.0

        val sha256 = runCatching {
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }.take(24)
        }.getOrNull()

        val textSlice = if (bytes.size > 512_000) bytes.copyOf(512_000) else bytes
        val text = String(textSlice, StandardCharsets.UTF_8)
        val lineCount = if (text.isEmpty()) 0 else text.count { it == '\n' } + 1

        var isJson = false
        val jsonKeys = mutableListOf<String>()
        if (bytes.size <= 2 * 1024 * 1024) {
            runCatching {
                val el = JsonParser.parseString(String(bytes, StandardCharsets.UTF_8))
                isJson = true
                if (el.isJsonObject) {
                    jsonKeys.addAll(el.asJsonObject.keySet().take(12))
                } else if (el.isJsonArray) {
                    jsonKeys.add("Array(${el.asJsonArray.size()})")
                }
            }
        }

        val hashes = mutableSetOf<String>()
        val hm = HASH_RX.matcher(text)
        while (hm.find()) hashes.add(hm.group())

        val decimals = linkedSetOf<String>()
        val dm = DECIMAL_RX.matcher(text)
        while (dm.find() && decimals.size < 12) decimals.add(dm.group())

        val keywords = listOf(
            "HTTP / URLs" to countMatches(URL_RX, text),
            "JSON Keys" to countMatches(JSON_KEY_RX, text),
            "Tokens / Auth" to countMatches(AUTH_RX, text),
            "Errors / Status" to countMatches(ERR_RX, text),
        )

        val clean = text.replace(Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]"), ".")
        val truncated = bytes.size > textSlice.size || clean.length > MAX_PREVIEW_CHARS

        return FileAnalysis(
            name = name,
            sizeBytes = bytes.size.toLong(),
            printableRatio = ratio,
            lineCount = lineCount,
            isJson = isJson,
            jsonKeys = jsonKeys,
            hashLikeCount = hashes.size,
            numberSamples = decimals.toList(),
            keywordCounts = keywords,
            sha256 = sha256,
            preview = clean.take(MAX_PREVIEW_CHARS),
            truncated = truncated,
        )
    }

    private fun countMatches(p: Pattern, text: String): Int {
        val m = p.matcher(text)
        var c = 0
        while (m.find()) c++
        return c
    }

    // ==================== HELPERS ====================
    private fun hostOf(ex: ProxyExchange): String =
        runCatching { URI(ex.target).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: ex.target.substringBefore('/')

    private fun pathOf(ex: ProxyExchange): String =
        runCatching {
            val u = URI(ex.target)
            (u.rawPath ?: "/").ifEmpty { "/" } + (u.rawQuery?.let { "?$it" } ?: "")
        }.getOrNull() ?: "/"

    private fun previewContent(ex: ProxyExchange): String = when (previewSide) {
        "request" -> ex.request
        "headers" -> ex.responseHeaders
        else -> {
            val full = if (ex.responseBody.isNotEmpty()) ex else runCatching { exchangeReader(ex.id) }.getOrNull() ?: ex
            if (full.responseBody.isEmpty()) "" else String(full.responseBody, 0, min(full.responseBody.size, 16_384), StandardCharsets.UTF_8)
        }
    }

    private fun formatBytes(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
        else -> "%.2f MB".format(b / (1024.0 * 1024.0))
    }

    private fun copyText(ctx: Context, value: String) {
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("T4xSuite", value))
            Toast.makeText(ctx, "Copied.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun roundBg(fill: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0 && strokeColor != 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun monoText(ctx: Context, text: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            typeface = Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
        }

    private fun styledInput(ctx: Context, hint: String): EditText = EditText(ctx).apply {
        this.hint = hint
        setHintTextColor(0x75FCA5A5.toInt())
        setTextColor(TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        typeface = Typeface.MONOSPACE
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setPadding(dp(8), dp(6), dp(8), dp(6))
        background = roundBg(BG_INPUT, 7, BORDER_RED_SOFT, 1)
    }

    private fun cardBox(ctx: Context, border: Int = BORDER_RED_SOFT): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(10), dp(9), dp(10), dp(9))
        background = roundBg(BG_CARD, 11, border, 1)
    }

    private fun statCell(ctx: Context, valueView: TextView, label: String): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(4), dp(6), dp(4), dp(6))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        addView(valueView)
        addView(monoText(ctx, label, 7.5f, TEXT_MUTED).apply { letterSpacing = 0.16f })
    }

    private fun metricTile(ctx: Context, label: String, value: String): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(7), dp(5), dp(7), dp(5))
        background = roundBg(0x38450A0A.toInt(), 6, 0x35EF4444.toInt(), 1)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        addView(monoText(ctx, label, 7.5f, TEXT_MUTED))
        addView(monoText(ctx, value, 10.5f, TEXT_PRIMARY, bold = true))
    }

    private fun crimsonBtn(ctx: Context, label: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        setTextColor(TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(7), dp(10), dp(7))
        background = roundBg(BG_CRIMSON_BTN, 7, BORDER_RED_BRIGHT, 1)
        setOnClickListener { onClick() }
    }

    private fun darkBtn(ctx: Context, label: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        setTextColor(TEXT_SOFT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(7), dp(10), dp(7))
        background = roundBg(BG_DARK_ROW, 7, BORDER_RED_SOFT, 1)
        setOnClickListener { onClick() }
    }

    private fun emeraldBtn(ctx: Context, label: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        setTextColor(TEXT_EMERALD)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(7), dp(10), dp(7))
        background = roundBg(BG_EMERALD_SOFT, 7, BORDER_EMERALD, 1)
        setOnClickListener { onClick() }
    }

    private fun divider(ctx: Context, color: Int): View = View(ctx).apply {
        setBackgroundColor(color)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, max(1, dp(1) / 2))
    }

    private fun vDivider(ctx: Context, color: Int): View = View(ctx).apply {
        setBackgroundColor(color)
        layoutParams = LinearLayout.LayoutParams(max(1, dp(1) / 2), ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun topMargin(dpVal: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(dpVal)
        }
}
