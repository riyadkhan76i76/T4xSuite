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
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.WebView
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
        private const val KEY_AUTO_SCROLL = "auto_scroll_log"
        private const val KEY_AUTO_TAG = "auto_apply_tags"
        private const val MAX_ANALYZE_BYTES = 20L * 1024L * 1024L
        private const val MAX_PREVIEW_CHARS = 8000
        private const val MAX_LOG_ENTRIES = 24
        private const val MAX_AUTO_PLACED_TAGS = 3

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
        private val PATH_SPLIT_RX = Regex("[/?&=._-]+")
        private val AUTO_TAG_CATS = setOf("FULL-WS", "JSON-SMS", "STATE", "FLAG", "EVENT", "API-SIG")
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
        val needsJson: Boolean,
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

    private data class MatchClickLogEntry(
        val time: String,
        val tag: String,
        val status: String, // "CLICKED" | "CD" | "1x/R" | "NO_TARGET" | "BLOCKED" | "NO_MATCH"
        val detail: String,
        val latencyMs: Double?,
    )

    private val tags = mutableListOf<TagRule>()
    @Volatile private var compiledRules: List<CompiledRule> = emptyList()

    // Clicker state
    private var clickerPrefs = ClickerPrefs()
    @Volatile private var armed = false
    @Volatile private var autoArmOnAdd = true
    @Volatile private var autoApplyTags = true
    @Volatile private var autoScrollLog = true
    @Volatile private var firedThisRound = false
    @Volatile private var lastClickAtMs = 0L
    private var lockedViewRef: WeakReference<View>? = null
    private var clickHits = 0
    private var lastStatusNote: Pair<Boolean, String>? = null
    private var lastMatchMs: Double? = null
    private var lastClickMs: Double? = null
    private var lastLatencyMs: Double? = null
    private var lastTriggeredLabel: String? = null
    private val matchClickLog = mutableListOf<MatchClickLogEntry>()
    private var matchLogSeq = 0
    private var autoPlacedCount = 0
    private val dismissedAutoPatterns = mutableSetOf<String>()
    private var pickingView = false
    private var pinPlacing = false
    private var pinX = 0f
    private var pinY = 0f

    // TriggerTap v5.0 panel state
    private var v5Panel: String? = "find"
    private var findFilter = "all"
    private var seqLookbackMs = 3500L
    private val seqEnabledCats = TriggerTapEngine.NetAssetCategory.entries.toMutableSet()
    private var histMinSamples = 1
    private var histMinConf = 10
    private var contentAnalyzeInput = ""
    private val ucmieDisabledIds = mutableSetOf<Int>()

    // Round scanner state
    private var watchingRounds = false
    private val manualRounds = mutableListOf<RoundSnapshot>()
    private val activeRoundExchanges = mutableListOf<ProxyExchange>()
    private val seenRoundIds = mutableSetOf<Long>()
    private val seenTriggerIds = mutableSetOf<Long>()
    private val lastRespLenById = HashMap<Long, Int>()
    private val lastStreamLogLenById = HashMap<Long, Int>()
    private val lastStreamTailById = HashMap<Long, String>()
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

    @Volatile private var cachedExchanges: List<ProxyExchange> = emptyList()
    @Volatile private var cachedMatchedCount = 0
    @Volatile private var cachedExchangeTags: Map<Long, List<TagRule>> = emptyMap()
    @Volatile private var cachedTagCounts: Map<String, Int> = emptyMap()
    @Volatile private var cachedSuggestions: List<String> = emptyList()
    private val timeFmt = java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    // Background job tracking & cached TriggerTap V5 analytics (zero main-thread blocking)
    @Volatile private var matchJobGen = 0
    @Volatile private var v5JobGen = 0
    @Volatile private var scanJobGen = 0
    @Volatile private var scanLoading = false
    @Volatile private var liveViewsPostPending = false
    private var v5CacheKey = ""
    private var v5DiscoveredTags: List<TriggerTapEngine.DiscoveredLiveTag> = emptyList()
    private var v5SeqReport: TriggerTapEngine.PreCrashSequenceReport? = null
    private var v5Multipliers: List<Double> = emptyList()
    private var v5DeepCandidates: List<TriggerTapEngine.MultiSourceTagCandidate> = emptyList()
    private var v5Loading = false

    // Lightweight live-updated views inside Tags tab (avoid tearing down whole ScrollView)
    private var liveMatchStatsView: TextView? = null
    private var liveMatchNoteView: TextView? = null
    private var liveMatchLogWrap: LinearLayout? = null
    private var liveMatchLogScroll: ScrollView? = null
    private var liveMatchLogBox: LinearLayout? = null
    private var liveMatchLogCountView: TextView? = null
    private var autoScrollTrackView: FrameLayout? = null
    private var autoScrollThumbView: View? = null
    private var autoScrollLabelView: TextView? = null
    private var v5ContentContainer: LinearLayout? = null
    private var lastRenderedLogSeq = -1
    private var lastRenderedStatsLine = ""
    private var lastRenderedNoteKey = ""

    private var lastRenderedFilesSig = ""
    private var lastFilesRenderAtMs = 0L
    private var lastSeenExchangeCount = 0
    private var lastStreamLenSum = 0L
    private var pendingRefresh = false
    private val refreshRunnable = Runnable {
        pendingRefresh = false
        if (detached) return@Runnable
        scheduleRecomputeMatches {
            if (detached) return@scheduleRecomputeMatches
            updateBadgeAndStats()
            if (!isOpen) return@scheduleRecomputeMatches
            when (activeTab) {
                OverlayTab.TAGS -> {
                    updateLiveMatchViews()
                    // Refresh cached V5 analytics gently when panel is visible (throttled in ensureV5DataAsync)
                    if (v5Panel != null) ensureV5DataAsync(forceIfStale = false)
                }
                OverlayTab.FILES -> {
                    val now = SystemClock.elapsedRealtime()
                    val sig = "${cachedExchanges.size}:${cachedExchanges.firstOrNull()?.id ?: 0L}:$cachedMatchedCount"
                    if (sig != lastRenderedFilesSig && now - lastFilesRenderAtMs >= 900L) {
                        lastRenderedFilesSig = sig
                        lastFilesRenderAtMs = now
                        renderActiveTab()
                    }
                }
                else -> {}
            }
        }
    }

    init {
        loadState()
        recompileRules()
        val initial = runCatching { historyProvider() }.getOrDefault(emptyList())
        initial.forEach {
            seenTriggerIds.add(it.id)
            if (it.responseBody.isNotEmpty()) lastRespLenById[it.id] = it.responseBody.size
            if (it.streamLog.isNotEmpty()) {
                lastStreamLogLenById[it.id] = it.streamLog.length
                lastStreamTailById[it.id] = it.streamLog.takeLast(128)
            }
        }
        cachedExchanges = initial
        mountUi(activity)
        updateBadgeAndStats()
        scheduleRecomputeMatches {
            if (!detached) {
                updateBadgeAndStats()
                if (isOpen && activeTab == OverlayTab.TAGS) renderActiveTab()
            }
        }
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
        autoScrollLog = prefs.getBoolean(KEY_AUTO_SCROLL, true)
        autoApplyTags = prefs.getBoolean(KEY_AUTO_TAG, true)
    }

    private fun saveTags() {
        val snap = ArrayList(tags)
        prefs.edit().putString(KEY_TAGS, gson.toJson(snap)).apply()
    }

    private fun saveClicker() {
        val snap = clickerPrefs
        prefs.edit().putString(KEY_CLICKER, gson.toJson(snap)).apply()
    }

    private fun saveOverlayToggles() {
        prefs.edit()
            .putBoolean(KEY_AUTO_SCROLL, autoScrollLog)
            .putBoolean(KEY_AUTO_TAG, autoApplyTags)
            .apply()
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
                needsJson = TriggerTapEngine.needsJsonParsing(t.pattern, t.mode),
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
        liveMatchStatsView = null
        liveMatchNoteView = null
        liveMatchLogWrap = null
        liveMatchLogScroll = null
        liveMatchLogBox = null
        liveMatchLogCountView = null
        autoScrollTrackView = null
        autoScrollThumbView = null
        autoScrollLabelView = null
        v5ContentContainer = null
        targetRingView = null
        pinOverlayView = null
        pickerBannerView = null
        activityRef.clear()
    }

    fun onExchangesUpdated() {
        if (detached) return
        val current = runCatching { historyProvider() }.getOrDefault(emptyList())
        val fresh = ArrayList<ProxyExchange>()
        val freshStreamDeltas = ArrayList<String>()
        var streamLenSum = 0L
        for (ex in current) {
            val sLen = ex.streamLog.length
            val rLen = ex.responseBody.size
            if (sLen > 0) streamLenSum += sLen
            if (seenTriggerIds.add(ex.id)) {
                fresh.add(ex)
                if (rLen > 0) lastRespLenById[ex.id] = rLen
                if (sLen > 0) {
                    lastStreamLogLenById[ex.id] = sLen
                    lastStreamTailById[ex.id] = ex.streamLog.takeLast(128)
                    val initTail = if (sLen > 4096) ex.streamLog.substring(sLen - 4096) else ex.streamLog
                    if (initTail.isNotBlank() && freshStreamDeltas.size < 24) freshStreamDeltas.add(initTail)
                }
            } else {
                // Catch HTTP response bodies that arrive AFTER the initial CONNECTED row!
                val prevRespLen = lastRespLenById[ex.id] ?: 0
                if (rLen > prevRespLen) {
                    lastRespLenById[ex.id] = rLen
                    fresh.add(ex)
                }
                // Live WebSocket / SSE frames append to ex.streamLog (including rolling tail updates at 64KB!)
                if (sLen > 0) {
                    val prevLen = lastStreamLogLenById[ex.id] ?: 0
                    val prevTail = lastStreamTailById[ex.id]
                    val curTail = ex.streamLog.takeLast(128)
                    if (sLen > prevLen) {
                        val delta = ex.streamLog.substring(prevLen, sLen)
                        lastStreamLogLenById[ex.id] = sLen
                        lastStreamTailById[ex.id] = curTail
                        if (delta.isNotBlank() && freshStreamDeltas.size < 24) freshStreamDeltas.add(delta)
                    } else if (prevTail != null && curTail != prevTail) {
                        // Rolling buffer trimmed from front — extract only newly appended suffix
                        val delta = extractRollingDelta(ex.streamLog, prevTail)
                        lastStreamLogLenById[ex.id] = sLen
                        lastStreamTailById[ex.id] = curTail
                        if (delta.isNotBlank() && freshStreamDeltas.size < 24) freshStreamDeltas.add(delta)
                    } else if (prevTail == null) {
                        lastStreamLogLenById[ex.id] = sLen
                        lastStreamTailById[ex.id] = curTail
                    }
                }
            }
        }
        // Keep bounded maps if history grows huge
        if (lastStreamLogLenById.size > 400) {
            val alive = current.asSequence().filter { it.streamLog.isNotEmpty() }.map { it.id }.toHashSet()
            lastStreamLogLenById.keys.retainAll(alive)
            lastStreamTailById.keys.retainAll(alive)
        }
        if (lastRespLenById.size > 1500) {
            val aliveIds = current.asSequence().take(800).map { it.id }.toHashSet()
            lastRespLenById.keys.retainAll(aliveIds)
        }
        cachedExchanges = current
        lastStreamLenSum = streamLenSum

        if (fresh.isNotEmpty() || freshStreamDeltas.isNotEmpty()) {
            // Auto reset 1x/R latch on round-end / crash / next-round markers (HTTP or live WS frame)
            if (firedThisRound) {
                val sawReset = fresh.any(::isCrashMarker) || freshStreamDeltas.any {
                    val low = it.lowercase(Locale.ROOT)
                    (low.contains("crash") || low.contains("bust") || low.contains("final") || low.contains("end") ||
                        low.contains("mult") || low.contains("coef") || low.contains("flew") || low.contains("explode") ||
                        low.contains("settled") || low.contains("gameover") || low.contains("waiting") || low.contains("betting") ||
                        low.contains("new_round") || low.contains("round_end") || low.contains("\"state\":3") || low.contains("\"state\":4")) &&
                        (TriggerTapEngine.extractCrashMultiplierFromPacket(it) >= 1.0 || TriggerTapEngine.isCrashLikeTagText(it) ||
                            low.contains("waiting") || low.contains("new_round") || low.contains("betting") ||
                            low.contains("\"state\":3") || low.contains("\"state\":4"))
                }
                if (sawReset) firedThisRound = false
            }
            if (watchingRounds && fresh.isNotEmpty()) {
                for (ex in fresh) {
                    if (seenRoundIds.add(ex.id)) {
                        activeRoundExchanges.add(ex)
                    }
                }
            }
            // Ultra-fast <1ms match + real WebView touch click on every matching HTTP response or live WS frame
            if (armed) {
                var triggered = false
                for (delta in freshStreamDeltas) {
                    if (matchAndFire(delta)) {
                        triggered = true
                        break
                    }
                }
                if (!triggered) {
                    for (ex in fresh.take(24)) {
                        if (TriggerTapEngine.isBinaryExchange(ex)) continue
                        if (matchAndFire(buildFastHaystack(ex))) break
                    }
                }
                if (triggered || matchClickLog.isNotEmpty()) {
                    scheduleLiveMatchViewsUpdate()
                }
            }
        }

        val countChanged = current.size != lastSeenExchangeCount
        lastSeenExchangeCount = current.size
        if ((fresh.isNotEmpty() || freshStreamDeltas.isNotEmpty() || countChanged) && !pendingRefresh) {
            pendingRefresh = true
            mainHandler.postDelayed(refreshRunnable, 450L)
        }
    }

    private fun scheduleLiveMatchViewsUpdate() {
        if (detached || !isOpen || activeTab != OverlayTab.TAGS || liveViewsPostPending) return
        liveViewsPostPending = true
        mainHandler.post {
            liveViewsPostPending = false
            if (!detached && isOpen && activeTab == OverlayTab.TAGS) {
                updateLiveMatchViews()
            }
        }
    }

    private fun extractRollingDelta(streamLog: String, prevTail: String): String {
        val anchorLen = min(48, prevTail.length)
        if (anchorLen > 0) {
            val anchor = prevTail.substring(prevTail.length - anchorLen)
            val idx = streamLog.lastIndexOf(anchor)
            if (idx >= 0) {
                val start = idx + anchorLen
                if (start < streamLog.length) return streamLog.substring(start)
                return ""
            }
        }
        return if (streamLog.length > 4096) streamLog.substring(streamLog.length - 4096) else streamLog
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
        updateBadgeAndStats()
        updateTabBar()
        renderActiveTab()
        scheduleRecomputeMatches {
            if (!detached) {
                updateBadgeAndStats()
                if (isOpen && activeTab == OverlayTab.FILES) renderActiveTab()
            }
        }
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
        liveMatchStatsView = null
        liveMatchNoteView = null
        liveMatchLogBox = null
        v5ContentContainer = null
        body.removeAllViews()
        when (activeTab) {
            OverlayTab.TAGS -> renderTagsTab(ctx, body)
            OverlayTab.FILES -> {
                lastRenderedFilesSig = "${cachedExchanges.size}:${cachedExchanges.firstOrNull()?.id ?: 0L}:$cachedMatchedCount"
                lastFilesRenderAtMs = SystemClock.elapsedRealtime()
                renderFilesTab(ctx, body)
            }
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
            val modes = listOf("Contains", "Exact", "JSON / KV", "Regex")
            val modeValues = listOf("contains", "exact", "json", "regex")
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
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.MONOSPACE
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(4)
                }
            }
            val autoArmCheck = CheckBox(ctx).apply {
                text = "Arm"
                isChecked = autoArmOnAdd
                setTextColor(TEXT_SOFT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                typeface = Typeface.MONOSPACE
                setOnCheckedChangeListener { _, checked -> autoArmOnAdd = checked }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(2)
                }
            }
            val autoTagCheck = CheckBox(ctx).apply {
                text = "Auto"
                isChecked = autoApplyTags
                setTextColor(TEXT_EMERALD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                typeface = Typeface.MONOSPACE
                setOnCheckedChangeListener { _, checked ->
                    autoApplyTags = checked
                    saveOverlayToggles()
                    if (checked) {
                        val disc = v5DiscoveredTags
                        if (disc.isNotEmpty()) autoApplyDiscoveredTags(disc)
                        else ensureV5DataAsync(forceIfStale = true)
                    }
                    updateBadgeAndStats()
                    renderActiveTab()
                }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(2)
                }
            }
            val spacer = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
            val errView = monoText(ctx, "", 9f, TEXT_AMBER).apply {
                visibility = View.GONE
                layoutParams = topMargin(4)
            }
            val addBtn = crimsonBtn(ctx, if (autoArmOnAdd) "+ ADD & ARM" else "+ ADD TAG") {
                val raw = patternInput.text.toString().trim()
                if (raw.isEmpty()) return@crimsonBtn
                val reqMode = modeValues[modeSpinner.selectedItemPosition]
                if (reqMode == "regex" && runCatching { Pattern.compile(raw) }.isFailure) {
                    errView.text = "Invalid regular expression."
                    errView.visibility = View.VISIBLE
                    return@crimsonBtn
                }
                val parts = if (reqMode == "regex") listOf(raw) else TriggerTapEngine.parseTagList(raw)
                val items = if (parts.isNotEmpty()) parts else listOf(raw)
                val customLabel = labelInput.text.toString().trim()
                items.forEachIndexed { idx, item ->
                    val effMode = TriggerTapEngine.autoDetectMode(item, reqMode)
                    val label = if (items.size == 1 && customLabel.isNotEmpty()) customLabel
                    else item.trim('"', '\'', '{', '}').take(16).ifEmpty { "Tag ${idx + 1}" }
                    tags.add(0, TagRule("tag-${System.currentTimeMillis()}-$idx", label, item, effMode, caseCheck.isChecked, true))
                }
                saveTags()
                recompileRules()
                scheduleRecomputeMatches {
                    if (!detached) updateBadgeAndStats()
                }
                if (autoArmOnAdd) {
                    snapshotSeenExchanges()
                    firedThisRound = false
                    lastClickAtMs = 0L
                    armed = true
                    val joined = items.joinToString(", ")
                    lastStatusNote = when {
                        !clickerPrefs.locked || clickerPrefs.target == null ->
                            false to "Added ${items.size} tag(s) & Armed. Lock a target button first."
                        TriggerTapEngine.isPostCrashTagPattern(joined) ->
                            false to "Warning: Post-Crash tag! Round closes before this tag."
                        else ->
                            true to "Added & Armed (${items.size}) — instant click ready on match."
                    }
                }
                updateBadgeAndStats()
                renderActiveTab()
            }
            ctrlRow.addView(modeSpinner)
            ctrlRow.addView(caseCheck)
            ctrlRow.addView(autoArmCheck)
            ctrlRow.addView(autoTagCheck)
            ctrlRow.addView(spacer)
            ctrlRow.addView(addBtn)
            addView(ctrlRow)
            addView(monoText(ctx, "Multi-tag comma list, JSON {\"k\":\"v\"}, KV k=v, JSONPath $.k", 7.8f, TEXT_MUTED).apply {
                layoutParams = topMargin(4)
            })
            addView(errView)
        }
        body.addView(formCard)

        // Compact Instant Match-Click Bar inside Tags tab
        body.addView(buildTagsMatchClickBar(ctx))

        // Suggested tags from captured traffic (computed asynchronously on worker)
        val suggestions = cachedSuggestions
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
                        scheduleRecomputeMatches {
                            if (!detached) updateBadgeAndStats()
                        }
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
                            scheduleRecomputeMatches {
                                if (!detached) updateBadgeAndStats()
                            }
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
                        dismissedAutoPatterns.add(tag.pattern.lowercase(Locale.ROOT))
                        tags.removeAll { it.id == tag.id }
                        if (activeTagId == tag.id) activeTagId = null
                        saveTags()
                        recompileRules()
                        scheduleRecomputeMatches {
                            if (!detached) updateBadgeAndStats()
                        }
                        updateBadgeAndStats()
                        renderActiveTab()
                    }
                }
                row.addView(delBtn)
                body.addView(row)
            }
        }

        // TriggerTap v5.0 Engine panel (Find | Seq | Deep | Dist | Hist | UCMIE)
        body.addView(buildTriggerTapV5Panel(ctx))
    }

    private fun buildTagsMatchClickBar(ctx: ProxyActivity): LinearLayout = cardBox(ctx, border = BORDER_RED).apply {
        layoutParams = topMargin(7)
        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(monoText(ctx, if (armed) "ARMED ON" else "PAUSED", 8.5f, if (armed) TEXT_EMERALD else TEXT_SOFT, bold = true).apply {
                setPadding(dp(7), dp(4), dp(7), dp(4))
                background = roundBg(if (armed) BG_EMERALD_SOFT else 0x66450A0A.toInt(), 5, if (armed) BORDER_EMERALD else BORDER_RED_SOFT, 1)
                setOnClickListener {
                    armed = !armed
                    if (armed) {
                        snapshotSeenExchanges()
                        firedThisRound = false
                        lastClickAtMs = 0L
                        lastStatusNote = if (clickerPrefs.locked && clickerPrefs.target != null) {
                            true to "Armed ON — watching live HTTP & WS frames."
                        } else {
                            false to "Armed ON — lock a target button to auto-click."
                        }
                    } else {
                        lastStatusNote = null
                    }
                    updateBadgeAndStats()
                    renderActiveTab()
                }
            })

            val tgt = clickerPrefs.target
            val tgtLabel = if (clickerPrefs.locked && tgt != null) "⊕ ${tgt.label}" else "⊕ Pick Target"
            addView(monoText(ctx, tgtLabel, 8.5f, if (clickerPrefs.locked && tgt != null) TEXT_EMERALD else TEXT_AMBER, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(4), dp(6), dp(4))
                background = roundBg(if (clickerPrefs.locked && tgt != null) BG_EMERALD_SOFT else BG_AMBER_SOFT, 5, if (clickerPrefs.locked && tgt != null) BORDER_EMERALD else BORDER_AMBER, 1)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(5)
                    marginEnd = dp(5)
                }
                setOnClickListener {
                    if (clickerPrefs.locked && tgt != null) {
                        activeTab = OverlayTab.AUTO
                        updateTabBar()
                        renderActiveTab()
                    } else {
                        pinPlacing = false
                        pinOverlayView?.visibility = View.GONE
                        pickingView = true
                        pickerBannerView?.visibility = View.VISIBLE
                        closePanel()
                    }
                }
            })

            addView(monoText(ctx, if (autoApplyTags) "AUTO-TAG" else "MANUAL", 8f, if (autoApplyTags) TEXT_EMERALD else TEXT_MUTED, bold = true).apply {
                setPadding(dp(5), dp(4), dp(5), dp(4))
                background = roundBg(if (autoApplyTags) BG_EMERALD_SOFT else 0x55000000.toInt(), 5, if (autoApplyTags) BORDER_EMERALD else BORDER_RED_SOFT, 1)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    autoApplyTags = !autoApplyTags
                    saveOverlayToggles()
                    if (autoApplyTags) {
                        val disc = v5DiscoveredTags
                        if (disc.isNotEmpty()) autoApplyDiscoveredTags(disc)
                        else ensureV5DataAsync(forceIfStale = true)
                    }
                    renderActiveTab()
                }
            })

            addView(monoText(ctx, if (clickerPrefs.roundOnce) "1×/R" else "∞/R", 8.5f, if (clickerPrefs.roundOnce) Color.WHITE else TEXT_MUTED, bold = true).apply {
                setPadding(dp(6), dp(4), dp(6), dp(4))
                background = roundBg(if (clickerPrefs.roundOnce) 0x66DC2626.toInt() else 0x55000000.toInt(), 5, if (clickerPrefs.roundOnce) BORDER_RED_BRIGHT else BORDER_RED_SOFT, 1)
                setOnClickListener {
                    clickerPrefs = clickerPrefs.copy(roundOnce = !clickerPrefs.roundOnce)
                    if (!clickerPrefs.roundOnce) firedThisRound = false
                    saveClicker()
                    renderActiveTab()
                }
            })
        }
        addView(topRow)

        val actRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = topMargin(6)
            addView(crimsonBtn(ctx, "MATCH NOW") {
                handleMatchNow()
                renderActiveTab()
            }.apply {
                setPadding(dp(6), dp(5), dp(6), dp(5))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(emeraldBtn(ctx, "MATCH TEST") {
                runMatchTest()
                renderActiveTab()
            }.apply {
                setPadding(dp(6), dp(5), dp(6), dp(5))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(5)
                }
            })
            val cdBox = styledInput(ctx, "CD").apply {
                setText(clickerPrefs.cooldownMs.toString())
                inputType = InputType.TYPE_CLASS_NUMBER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                setPadding(dp(5), dp(4), dp(5), dp(4))
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(50), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(5)
                }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val ms = s?.toString()?.toLongOrNull()?.coerceIn(0L, 10000L) ?: return
                        if (ms != clickerPrefs.cooldownMs) {
                            clickerPrefs = clickerPrefs.copy(cooldownMs = ms)
                            saveClicker()
                        }
                    }
                })
            }
            addView(cdBox)
        }
        addView(actRow)

        val statsView = monoText(ctx, formatMatchStatsLine(), 8f, TEXT_SOFT, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundBg(0x88000000.toInt(), 5, 0x30EF4444.toInt(), 1)
            layoutParams = topMargin(5)
        }
        liveMatchStatsView = statsView
        addView(statsView)

        if (firedThisRound) {
            addView(darkBtn(ctx, "↺ UNLOCK 1×/R LOCK") {
                firedThisRound = false
                lastStatusNote = true to "Round lock cleared."
                renderActiveTab()
            }.apply {
                setPadding(dp(6), dp(4), dp(6), dp(4))
                layoutParams = topMargin(5)
            })
        }

        val noteView = monoText(ctx, "", 8.5f, TEXT_AMBER).apply {
            setPadding(dp(6), dp(4), dp(6), dp(4))
            layoutParams = topMargin(5)
            visibility = View.GONE
        }
        liveMatchNoteView = noteView
        addView(noteView)

        val logWrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = roundBg(0x88000000.toInt(), 6, 0x35EF4444.toInt(), 1)
            layoutParams = topMargin(5)
        }
        val feedHeader = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        val feedCountView = monoText(ctx, "MATCHED FEED (${matchClickLog.size})", 7.8f, TEXT_MUTED, bold = true).apply {
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        liveMatchLogCountView = feedCountView
        feedHeader.addView(feedCountView)

        val switchRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(1), dp(2), dp(1))
            setOnClickListener {
                autoScrollLog = !autoScrollLog
                saveOverlayToggles()
                updateAutoScrollSwitchUi()
                if (autoScrollLog) {
                    liveMatchLogScroll?.post { liveMatchLogScroll?.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
        val switchLabel = monoText(ctx, "AUTO-SCROLL", 7.3f, if (autoScrollLog) TEXT_EMERALD else TEXT_MUTED, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(5)
            }
        }
        val switchTrack = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(14))
        }
        val switchThumb = View(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(10), dp(10)).apply {
                gravity = (if (autoScrollLog) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
                marginStart = dp(2)
                marginEnd = dp(2)
            }
        }
        switchTrack.addView(switchThumb)
        switchRow.addView(switchLabel)
        switchRow.addView(switchTrack)
        feedHeader.addView(switchRow)
        autoScrollLabelView = switchLabel
        autoScrollTrackView = switchTrack
        autoScrollThumbView = switchThumb
        updateAutoScrollSwitchUi()

        logWrap.addView(feedHeader)

        val logScroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = true
            isNestedScrollingEnabled = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(104))
        }
        val logBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        logScroll.addView(logBox)
        logWrap.addView(logScroll)
        liveMatchLogWrap = logWrap
        liveMatchLogScroll = logScroll
        liveMatchLogBox = logBox
        lastRenderedLogSeq = -1
        lastRenderedStatsLine = ""
        lastRenderedNoteKey = ""
        addView(logWrap)
        updateLiveMatchViews()
    }

    private fun updateAutoScrollSwitchUi() {
        val lbl = autoScrollLabelView
        val track = autoScrollTrackView
        val thumb = autoScrollThumbView
        if (lbl != null) {
            lbl.setTextColor(if (autoScrollLog) TEXT_EMERALD else TEXT_MUTED)
        }
        if (track != null) {
            track.background = roundBg(
                if (autoScrollLog) 0x80059669.toInt() else 0x803F0D14.toInt(),
                7,
                if (autoScrollLog) BORDER_EMERALD else BORDER_RED_SOFT,
                1,
            )
        }
        if (thumb != null) {
            thumb.background = roundBg(if (autoScrollLog) Color.WHITE else TEXT_MUTED, 5)
            val lp = (thumb.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(dp(10), dp(10))
            lp.gravity = (if (autoScrollLog) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
            lp.marginStart = dp(2)
            lp.marginEnd = dp(2)
            thumb.layoutParams = lp
        }
    }

    private fun formatMatchStatsLine(): String =
        "MATCH ${lastMatchMs?.let { "%.1f".format(it) } ?: "--"}  ·  CLK ${lastClickMs?.let { "%.1f".format(it) } ?: "--"}  ·  TOT ${lastLatencyMs?.let { "%.1f".format(it) } ?: "--"}ms  ·  HIT $clickHits"

    private fun updateLiveMatchViews() {
        val ctx = activityRef.get() ?: return
        val statsLine = formatMatchStatsLine()
        if (statsLine != lastRenderedStatsLine) {
            lastRenderedStatsLine = statsLine
            liveMatchStatsView?.text = statsLine
        }
        val nv = liveMatchNoteView
        if (nv != null) {
            val notePair = lastStatusNote
            val noteKey = if (notePair != null) "${notePair.first}|${notePair.second}" else ""
            if (noteKey != lastRenderedNoteKey) {
                lastRenderedNoteKey = noteKey
                if (notePair != null) {
                    val (ok, note) = notePair
                    nv.text = note
                    nv.setTextColor(if (ok) TEXT_EMERALD else TEXT_AMBER)
                    nv.background = roundBg(if (ok) BG_EMERALD_SOFT else BG_AMBER_SOFT, 5, if (ok) BORDER_EMERALD else BORDER_AMBER, 1)
                    nv.visibility = View.VISIBLE
                } else {
                    nv.visibility = View.GONE
                }
            }
        }
        val lb = liveMatchLogBox
        val ls = liveMatchLogScroll
        if (lb != null && ls != null && matchLogSeq != lastRenderedLogSeq) {
            lastRenderedLogSeq = matchLogSeq
            liveMatchLogCountView?.text = "MATCHED FEED (${matchClickLog.size})"
            lb.removeAllViews()
            if (matchClickLog.isEmpty()) {
                lb.addView(monoText(ctx, "Waiting for live matched messages...", 7.8f, TEXT_MUTED).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(4), dp(14), dp(4), dp(14))
                })
            } else {
                // Chronological order (oldest top -> newest bottom) so auto-scroll locks cleanly to the latest incoming message.
                for (i in matchClickLog.size - 1 downTo 0) {
                    val entry = matchClickLog[i]
                    val statusCol = when (entry.status) {
                        "CLICKED" -> TEXT_EMERALD
                        "NO_TARGET", "CD", "1x/R" -> TEXT_AMBER
                        else -> TEXT_SOFT
                    }
                    lb.addView(LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(1), 0, dp(1))
                        addView(monoText(ctx, "${entry.time} ", 7.3f, TEXT_MUTED))
                        addView(monoText(ctx, entry.tag, 7.6f, TEXT_PRIMARY, bold = true).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        val lat = entry.latencyMs?.let { " %.1fms".format(it) } ?: ""
                        addView(monoText(ctx, "${entry.status}$lat", 7.3f, statusCol, bold = true))
                    })
                }
                if (autoScrollLog) {
                    ls.post { ls.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
    }

    private fun buildTriggerTapV5Panel(ctx: ProxyActivity): LinearLayout = cardBox(ctx, border = BORDER_RED_SOFT).apply {
        layoutParams = topMargin(9)
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(monoText(ctx, "TRIGGERTAP V5.0 ENGINE", 9f, TEXT_SOFT, bold = true).apply {
                letterSpacing = 0.12f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(monoText(ctx, if (v5Panel != null) "OPEN" else "MIN", 8f, TEXT_MUTED, bold = true).apply {
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = roundBg(0x66450A0A.toInt(), 4, BORDER_RED_SOFT, 1)
            })
        }
        addView(head)

        val tabs = listOf(
            "find" to "FIND",
            "seq" to "SEQ",
            "deep" to "DEEP",
            "dist" to "DIST",
            "hist" to "HIST",
            "ucmie" to "UCMIE",
        )
        val tabRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = topMargin(6)
            tabs.forEachIndexed { idx, (id, lbl) ->
                val active = v5Panel == id
                addView(monoText(ctx, lbl, 7.8f, if (active) Color.WHITE else TEXT_MUTED, bold = true).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(2), dp(5), dp(2), dp(5))
                    background = roundBg(if (active) 0xCC991B1B.toInt() else 0x66000000.toInt(), 6, if (active) BORDER_RED_BRIGHT else 0x30EF4444.toInt(), 1)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(3)
                    }
                    setOnClickListener {
                        v5Panel = if (v5Panel == id) null else id
                        renderActiveTab()
                    }
                })
            }
        }
        addView(tabRow)

        val activePanel = v5Panel ?: return@apply
        val contentHost = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        v5ContentContainer = contentHost
        addView(contentHost)
        renderV5PanelContent(ctx, contentHost, activePanel)
        ensureV5DataAsync(forceIfStale = true)
    }

    private fun currentV5CacheKey(): String {
        val snap = cachedExchanges
        return "${snap.size}:${snap.firstOrNull()?.id ?: 0L}:$lastStreamLenSum:$seqLookbackMs"
    }

    private fun ensureV5DataAsync(forceIfStale: Boolean) {
        if (detached || worker.isShutdown) return
        val panel = v5Panel ?: return
        val key = currentV5CacheKey()
        if (v5Loading || (!forceIfStale && key == v5CacheKey)) return
        if (key == v5CacheKey && (panel == "find" || v5SeqReport != null)) return

        val snap = cachedExchanges
        val lb = seqLookbackMs
        val prevDisc = v5DiscoveredTags
        val prevSeq = v5SeqReport
        val prevDeep = v5DeepCandidates
        val prevMults = v5Multipliers
        val gen = ++v5JobGen
        v5Loading = true

        val submitted = runCatching {
            worker.execute {
                val disc = if (panel == "find" || prevDisc.isEmpty()) {
                    TriggerTapEngine.discoverLiveTags(snap)
                } else prevDisc
                val seq = if (panel == "seq" || panel == "deep" || panel == "hist" || prevSeq == null) {
                    TriggerTapEngine.buildPreCrashSequenceReport(snap, lb)
                } else prevSeq
                val deep = if (panel == "deep") {
                    TriggerTapEngine.runDeepMultiSourceScan(snap, seq)
                } else prevDeep
                val mults = if (panel == "dist" || panel == "ucmie") {
                    TriggerTapEngine.extractAllCrashMultipliers(snap)
                } else prevMults

                mainHandler.post {
                    if (detached || gen != v5JobGen) return@post
                    v5Loading = false
                    v5CacheKey = key
                    v5DiscoveredTags = disc
                    v5SeqReport = seq
                    v5DeepCandidates = deep
                    v5Multipliers = mults
                    val autoAdded = if (autoApplyTags && disc.isNotEmpty()) autoApplyDiscoveredTags(disc) else false
                    val ctx = activityRef.get() ?: return@post
                    if (isOpen && activeTab == OverlayTab.TAGS) {
                        if (autoAdded) {
                            renderActiveTab()
                        } else {
                            val host = v5ContentContainer ?: return@post
                            val curPanel = v5Panel ?: return@post
                            renderV5PanelContent(ctx, host, curPanel)
                        }
                    }
                }
            }
        }
        if (submitted.isFailure) v5Loading = false
    }

    private fun autoApplyDiscoveredTags(discovered: List<TriggerTapEngine.DiscoveredLiveTag>): Boolean {
        if (!autoApplyTags || autoPlacedCount >= MAX_AUTO_PLACED_TAGS) return false
        val existingLow = tags.map { it.pattern.lowercase(Locale.ROOT) }.toHashSet()
        var addedAny = false
        var firstAddedId: String? = null
        var firstAddedLabel = ""
        for (dt in discovered) {
            if (autoPlacedCount >= MAX_AUTO_PLACED_TAGS) break
            val clean = dt.tag.trim()
            if (clean.length < 3) continue
            val low = clean.lowercase(Locale.ROOT)
            if (low in existingLow || low in dismissedAutoPatterns) continue
            if (TriggerTapEngine.isPureMultiplierTagText(clean) || TriggerTapEngine.isAnalyticsOrNoiseTag(clean)) continue
            if (dt.isPostCrash) continue
            if (!dt.oncePerRound && dt.cat !in AUTO_TAG_CATS) continue
            val effMode = TriggerTapEngine.autoDetectMode(clean, dt.mode)
            val nid = "tag-auto-${System.currentTimeMillis()}-$autoPlacedCount"
            val label = clean.trim('"', '\'', '{', '}').take(16).ifEmpty { "Auto" }
            tags.add(0, TagRule(nid, label, clean, effMode, false, true))
            existingLow.add(low)
            autoPlacedCount++
            if (firstAddedId == null) {
                firstAddedId = nid
                firstAddedLabel = label
            }
            addedAny = true
        }
        if (addedAny) {
            saveTags()
            recompileRules()
            if (firstAddedId != null && clickerPrefs.triggerTagId.isBlank()) {
                clickerPrefs = clickerPrefs.copy(triggerTagId = firstAddedId)
                saveClicker()
            }
            if (autoArmOnAdd && !armed) {
                snapshotSeenExchanges()
                firedThisRound = false
                lastClickAtMs = 0L
                armed = true
            }
            lastStatusNote = true to "Auto-placed tag \"$firstAddedLabel\" (${tags.size} rules active)."
            scheduleRecomputeMatches {
                if (!detached) updateBadgeAndStats()
            }
            updateBadgeAndStats()
        }
        return addedAny
    }

    private fun renderV5PanelContent(ctx: ProxyActivity, host: LinearLayout, activePanel: String) {
        host.removeAllViews()
        if (v5Loading && v5CacheKey.isEmpty() && cachedExchanges.isNotEmpty()) {
            host.addView(monoText(ctx, "Analyzing recent traffic...", 8.5f, TEXT_MUTED).apply {
                gravity = Gravity.CENTER
                layoutParams = topMargin(8)
            })
            return
        }
        val seqReport = v5SeqReport ?: TriggerTapEngine.PreCrashSequenceReport(emptyList(), emptyList(), emptyList(), emptyMap())
        val mults = v5Multipliers

        with(host) {
        when (activePanel) {
            "find" -> {
                val all = v5DiscoveredTags
                val visible = all.filter {
                    when (findFilter) {
                        "once" -> it.oncePerRound
                        "json" -> it.mode == "json" || it.cat in setOf("FULL-WS", "JSON-SMS", "STATE", "FLAG")
                        "wsapi" -> it.cat in setOf("FULL-WS", "JSON-SMS", "API-SIG", "EVENT")
                        else -> true
                    }
                }
                val fRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = topMargin(6)
                    listOf("all" to "ALL ${all.size}", "once" to "1×/R", "json" to "JSON", "wsapi" to "WS/API").forEach { (fid, flbl) ->
                        val sel = findFilter == fid
                        addView(monoText(ctx, flbl, 7.8f, if (sel) Color.WHITE else TEXT_MUTED, bold = true).apply {
                            setPadding(dp(6), dp(3), dp(6), dp(3))
                            background = roundBg(if (sel) 0x88DC2626.toInt() else 0x55000000.toInt(), 4, if (sel) BORDER_RED_BRIGHT else BORDER_RED_SOFT, 1)
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                marginEnd = dp(4)
                            }
                            setOnClickListener {
                                findFilter = fid
                                renderActiveTab()
                            }
                        })
                    }
                }
                addView(fRow)
                if (visible.isEmpty()) {
                    addView(monoText(ctx, "No discovered tags yet. Browse/capture traffic first.", 8.5f, TEXT_MUTED).apply {
                        gravity = Gravity.CENTER
                        layoutParams = topMargin(8)
                    })
                } else {
                    visible.take(20).forEach { item ->
                        addView(LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(7), dp(5), dp(6), dp(5))
                            background = roundBg(0x66000000.toInt(), 7, if (item.oncePerRound && !item.isPostCrash) BORDER_EMERALD else BORDER_RED_SOFT, 1)
                            layoutParams = topMargin(5)
                            addView(LinearLayout(ctx).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                val flags = buildString {
                                    append("[${item.cat}]")
                                    if (item.oncePerRound) append(" 1×/R")
                                    if (item.isPostCrash) append(" POST")
                                }
                                addView(monoText(ctx, flags, 7.5f, if (item.oncePerRound && !item.isPostCrash) TEXT_EMERALD else TEXT_SOFT, bold = true))
                                addView(monoText(ctx, item.tag, 9f, TEXT_PRIMARY, bold = true).apply {
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                })
                                val meta = "${item.hits} hit · ${item.roundsHit}/${item.totalRounds}R · sc ${item.score}${item.lastDeltaMs?.let { " · -${it}ms" } ?: ""}"
                                addView(monoText(ctx, meta, 7.5f, TEXT_MUTED))
                            })
                            addView(LinearLayout(ctx).apply {
                                orientation = LinearLayout.VERTICAL
                                addView(crimsonBtn(ctx, "Use+Arm") {
                                    applyPatternRule(item.tag, item.mode, true)
                                    renderActiveTab()
                                }.apply { setPadding(dp(6), dp(3), dp(6), dp(3)) })
                                val b2 = LinearLayout(ctx).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    layoutParams = topMargin(3)
                                    addView(darkBtn(ctx, "+Add") {
                                        applyPatternRule(item.tag, item.mode, false)
                                        renderActiveTab()
                                    }.apply { setPadding(dp(5), dp(2), dp(5), dp(2)) })
                                    addView(darkBtn(ctx, "Cp") {
                                        copyText(ctx, item.tag)
                                    }.apply {
                                        setPadding(dp(5), dp(2), dp(5), dp(2))
                                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                            marginStart = dp(3)
                                        }
                                    })
                                }
                                addView(b2)
                            })
                        })
                    }
                }
            }

            "seq" -> {
                val lbRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = topMargin(6)
                    addView(monoText(ctx, "Lookback", 8f, TEXT_MUTED).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    listOf(500L to "0.5s", 1500L to "1.5s", 3500L to "3.5s", 10000L to "10s").forEach { (ms, lbl) ->
                        val sel = seqLookbackMs == ms
                        addView(monoText(ctx, lbl, 7.8f, if (sel) Color.WHITE else TEXT_MUTED, bold = true).apply {
                            setPadding(dp(6), dp(3), dp(6), dp(3))
                            background = roundBg(if (sel) 0x88DC2626.toInt() else 0x55000000.toInt(), 4, BORDER_RED_SOFT, 1)
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                marginStart = dp(3)
                            }
                            setOnClickListener {
                                seqLookbackMs = ms
                                renderActiveTab()
                            }
                        })
                    }
                }
                addView(lbRow)

                val catScroll = HorizontalScrollView(ctx).apply {
                    isHorizontalScrollBarEnabled = false
                    layoutParams = topMargin(5)
                }
                val catRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                TriggerTapEngine.NetAssetCategory.entries.forEach { cat ->
                    val on = cat in seqEnabledCats
                    val cnt = seqReport.categoryCounts[cat] ?: 0
                    catRow.addView(monoText(ctx, "${cat.label} $cnt", 7.8f, if (on) TEXT_PRIMARY else TEXT_MUTED).apply {
                        setPadding(dp(6), dp(3), dp(6), dp(3))
                        background = roundBg(if (on) 0x557F1D1D.toInt() else 0x44000000.toInt(), 4, if (on) BORDER_RED_SOFT else 0x20EF4444.toInt(), 1)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(4)
                        }
                        setOnClickListener {
                            if (!seqEnabledCats.remove(cat)) seqEnabledCats.add(cat)
                            renderActiveTab()
                        }
                    })
                }
                catScroll.addView(catRow)
                addView(catScroll)

                seqReport.topAssets.filter { it.netCat in seqEnabledCats }.take(5).forEach { asset ->
                    addView(LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(7), dp(4), dp(6), dp(4))
                        background = roundBg(0x66000000.toInt(), 6, BORDER_RED_SOFT, 1)
                        layoutParams = topMargin(4)
                        addView(LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            addView(monoText(ctx, "[${asset.netCat.label}] ${asset.fileName}", 8.5f, TEXT_PRIMARY, bold = true).apply {
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            })
                            addView(monoText(ctx, "${asset.hitPct}% (${asset.crashHits}/${asset.totalCrashes}) · -${asset.avgDeltaMs}ms · ±${asset.jitterMs}ms", 7.5f, TEXT_MUTED))
                        })
                        addView(crimsonBtn(ctx, "+Use") {
                            applyPatternRule(asset.candidateTag, "contains", true)
                            renderActiveTab()
                        }.apply { setPadding(dp(6), dp(3), dp(6), dp(3)) })
                    })
                }

                seqReport.chains.forEach { ch ->
                    addView(monoText(ctx, "${ch.chain}  (x${ch.count} · -${ch.avgEndDeltaMs}ms)", 7.8f, TEXT_SOFT).apply {
                        setPadding(dp(6), dp(4), dp(6), dp(4))
                        background = roundBg(0x55000000.toInt(), 5, 0x30EF4444.toInt(), 1)
                        layoutParams = topMargin(4)
                    })
                }

                if (seqReport.sequences.isEmpty()) {
                    addView(monoText(ctx, "No crash sequences detected yet.", 8.5f, TEXT_MUTED).apply {
                        gravity = Gravity.CENTER
                        layoutParams = topMargin(6)
                    })
                } else {
                    seqReport.sequences.take(3).forEach { seq ->
                        addView(LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(6), dp(5), dp(6), dp(5))
                            background = roundBg(0x77000000.toInt(), 6, BORDER_RED_SOFT, 1)
                            layoutParams = topMargin(5)
                            val mTxt = if (seq.crashMult > 0) " ${"%.2f".format(seq.crashMult)}x" else ""
                            addView(monoText(ctx, "CRASH$mTxt  ·  ${seq.crashTime}", 8f, TEXT_SOFT, bold = true))
                            seq.items.filter { it.netCat in seqEnabledCats }.takeLast(6).forEachIndexed { idx, it ->
                                addView(LinearLayout(ctx).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                    layoutParams = topMargin(2)
                                    addView(monoText(ctx, "#${idx + 1} [${it.netCat.label}] ${it.fileName} ", 7.6f, TEXT_PRIMARY).apply {
                                        maxLines = 1
                                        ellipsize = TextUtils.TruncateAt.END
                                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                    })
                                    addView(monoText(ctx, "-${it.deltaBeforeCrashMs}ms ", 7.5f, TEXT_MUTED))
                                    addView(darkBtn(ctx, "+Use") {
                                        applyPatternRule(it.tagHint.ifEmpty { it.cleanPath }, "contains", true)
                                        renderActiveTab()
                                    }.apply { setPadding(dp(4), dp(1), dp(4), dp(1)) })
                                })
                            }
                        })
                    }
                }
            }

            "deep" -> {
                val cands = v5DeepCandidates
                if (cands.isEmpty()) {
                    addView(monoText(ctx, "No multi-source tag candidates yet.", 8.5f, TEXT_MUTED).apply {
                        gravity = Gravity.CENTER
                        layoutParams = topMargin(8)
                    })
                } else {
                    cands.take(15).forEach { cand ->
                        addView(LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(7), dp(5), dp(6), dp(5))
                            background = roundBg(0x66000000.toInt(), 6, BORDER_RED_SOFT, 1)
                            layoutParams = topMargin(4)
                            addView(LinearLayout(ctx).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                addView(monoText(ctx, cand.tag, 8.8f, TEXT_PRIMARY, bold = true).apply {
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                })
                                val info = "[${cand.sources.joinToString(",")}] · sc ${cand.score}" +
                                    (if (cand.hitPct > 0) " · ${cand.hitPct}%" else "") +
                                    (cand.avgDeltaMs?.let { " · -${it}ms" } ?: "")
                                addView(monoText(ctx, info, 7.5f, TEXT_MUTED))
                            })
                            addView(crimsonBtn(ctx, "Use") {
                                applyPatternRule(cand.tag, "contains", true)
                                renderActiveTab()
                            }.apply { setPadding(dp(6), dp(3), dp(6), dp(3)) })
                            addView(darkBtn(ctx, "+Add") {
                                applyPatternRule(cand.tag, "contains", false)
                                renderActiveTab()
                            }.apply {
                                setPadding(dp(5), dp(3), dp(5), dp(3))
                                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                    marginStart = dp(3)
                                }
                            })
                        })
                    }
                }
            }

            "dist" -> {
                val stats = TriggerTapEngine.computeCrashRangeDistribution(mults)
                val kpis = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = topMargin(6)
                    addView(metricTile(ctx, "TOTAL", stats.total.toString()))
                    addView(metricTile(ctx, "AVG", "${stats.avg}x").apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4) })
                    addView(metricTile(ctx, "MED", "${stats.median}x").apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4) })
                    addView(metricTile(ctx, "2X+", "${stats.above2xPct}%").apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4) })
                }
                addView(kpis)
                stats.buckets.forEach { bk ->
                    addView(LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = topMargin(6)
                        addView(LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            addView(monoText(ctx, bk.label, 8f, TEXT_SOFT).apply {
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            })
                            addView(monoText(ctx, "${bk.count} (${bk.pct}%)", 8f, TEXT_MUTED))
                        })
                        val track = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            background = roundBg(0x66000000.toInt(), 3)
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).apply { topMargin = dp(2) }
                            val fillW = (if (bk.count > 0) max(2, bk.pct) else 0).toFloat()
                            val restW = (100f - fillW).coerceAtLeast(0f)
                            if (fillW > 0f) {
                                addView(View(ctx).apply {
                                    background = roundBg(bk.color, 3)
                                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, fillW)
                                })
                            }
                            if (restW > 0f) {
                                addView(View(ctx).apply {
                                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, restW)
                                })
                            }
                        }
                        addView(track)
                    })
                }
            }

            "hist" -> {
                val cfgRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = topMargin(6)
                    addView(monoText(ctx, "MinR:", 8f, TEXT_MUTED))
                    addView(styledInput(ctx, "1").apply {
                        setText(histMinSamples.toString())
                        inputType = InputType.TYPE_CLASS_NUMBER
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                        layoutParams = LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(3) }
                        addTextChangedListener(object : TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                            override fun afterTextChanged(s: Editable?) {
                                histMinSamples = (s?.toString()?.toIntOrNull() ?: 1).coerceIn(1, 20)
                            }
                        })
                    })
                    addView(monoText(ctx, "Conf%:", 8f, TEXT_MUTED).apply { setPadding(dp(8), 0, 0, 0) })
                    addView(styledInput(ctx, "10").apply {
                        setText(histMinConf.toString())
                        inputType = InputType.TYPE_CLASS_NUMBER
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                        layoutParams = LinearLayout.LayoutParams(dp(46), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(3) }
                        addTextChangedListener(object : TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                            override fun afterTextChanged(s: Editable?) {
                                histMinConf = (s?.toString()?.toIntOrNull() ?: 10).coerceIn(0, 100)
                            }
                        })
                    })
                    addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                    addView(darkBtn(ctx, "Apply") { renderActiveTab() }.apply { setPadding(dp(6), dp(3), dp(6), dp(3)) })
                }
                addView(cfgRow)

                val preds = TriggerTapEngine.computeHistoricalTagPredictions(seqReport, histMinSamples, histMinConf)
                if (preds.isEmpty()) {
                    addView(monoText(ctx, "No historical predictions match thresholds yet.", 8.5f, TEXT_MUTED).apply {
                        gravity = Gravity.CENTER
                        layoutParams = topMargin(6)
                    })
                } else {
                    preds.take(10).forEach { p ->
                        addView(LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(7), dp(5), dp(6), dp(5))
                            background = roundBg(0x66000000.toInt(), 6, BORDER_RED_SOFT, 1)
                            layoutParams = topMargin(4)
                            addView(LinearLayout(ctx).apply {
                                orientation = LinearLayout.HORIZONTAL
                                addView(monoText(ctx, p.tag, 8.8f, TEXT_PRIMARY, bold = true).apply {
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                })
                                addView(monoText(ctx, "${p.confidence}%", 8f, TEXT_SOFT, bold = true))
                            })
                            addView(LinearLayout(ctx).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                layoutParams = topMargin(2)
                                val varTxt = if (p.isVariableTiming) " · VAR p10:${p.p10OffsetMs}" else ""
                                addView(monoText(ctx, "n=${p.samples} · -${p.predOffsetMs}ms · ±${p.jitterMs}ms$varTxt", 7.5f, TEXT_MUTED).apply {
                                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                })
                                addView(crimsonBtn(ctx, "Use") {
                                    applyPatternRule(p.tag, "contains", true)
                                    renderActiveTab()
                                }.apply { setPadding(dp(5), dp(2), dp(5), dp(2)) })
                                addView(darkBtn(ctx, "+Add") {
                                    applyPatternRule(p.tag, "contains", false)
                                    renderActiveTab()
                                }.apply {
                                    setPadding(dp(4), dp(2), dp(4), dp(2))
                                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(3) }
                                })
                            })
                        })
                    }
                }

                // Content / Payload Tag Analyzer
                addView(divider(ctx, 0x30EF4444.toInt()).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, max(1, dp(1) / 2)).apply { topMargin = dp(8) }
                })
                val caHead = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = topMargin(6)
                    addView(monoText(ctx, "CONTENT TAG ANALYZER", 8.2f, TEXT_SOFT, bold = true).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    addView(darkBtn(ctx, "Load Last") {
                        val latest = cachedExchanges.firstOrNull() ?: return@darkBtn
                        val raw = TriggerTapEngine.bodyTextOf(latest, 4000).ifBlank { "${latest.method} ${TriggerTapEngine.pathOf(latest)}" }
                        contentAnalyzeInput = TriggerTapEngine.prettyJsonIfPossible(raw)
                        renderActiveTab()
                    }.apply { setPadding(dp(6), dp(2), dp(6), dp(2)) })
                }
                addView(caHead)
                val caInput = EditText(ctx).apply {
                    hint = "Paste WS / API JSON payload..."
                    setHintTextColor(0x75FCA5A5.toInt())
                    setTextColor(TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                    typeface = Typeface.MONOSPACE
                    minLines = 2
                    maxLines = 4
                    setText(contentAnalyzeInput)
                    setPadding(dp(7), dp(5), dp(7), dp(5))
                    background = roundBg(BG_INPUT, 6, BORDER_RED_SOFT, 1)
                    layoutParams = topMargin(4)
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            contentAnalyzeInput = s?.toString().orEmpty()
                        }
                        override fun afterTextChanged(s: Editable?) {}
                    })
                }
                addView(caInput)
                addView(darkBtn(ctx, "ANALYZE PAYLOAD") { renderActiveTab() }.apply {
                    setPadding(dp(6), dp(4), dp(6), dp(4))
                    layoutParams = topMargin(4)
                })
                val caSugs = TriggerTapEngine.suggestTagsForContent(contentAnalyzeInput, tags.map { it.pattern })
                caSugs.forEach { s ->
                    addView(LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(6), dp(4), dp(6), dp(4))
                        background = roundBg(0x66000000.toInt(), 5, BORDER_RED_SOFT, 1)
                        layoutParams = topMargin(4)
                        addView(LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            addView(monoText(ctx, s.tag, 8.5f, TEXT_PRIMARY, bold = true).apply {
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            })
                            addView(monoText(ctx, "${s.reason} · sc ${s.score}${if (s.alreadyActive) " · ACTIVE" else ""}", 7.5f, TEXT_MUTED))
                        })
                        addView(crimsonBtn(ctx, "Use") {
                            applyPatternRule(s.tag, "contains", true)
                            renderActiveTab()
                        }.apply { setPadding(dp(5), dp(2), dp(5), dp(2)) })
                    })
                }
            }

            "ucmie" -> {
                val snap = TriggerTapEngine.evaluateUcmieSnapshot(cachedExchanges, mults, ucmieDisabledIds)
                addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = roundBg(0x45450A0A.toInt(), 7, BORDER_RED_SOFT, 1)
                    layoutParams = topMargin(6)
                    addView(LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(monoText(ctx, snap.signal, 10f, TEXT_PRIMARY, bold = true).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        addView(monoText(ctx, "${snap.activeModules}/20 ON", 8.5f, TEXT_SOFT, bold = true))
                    })
                    addView(monoText(ctx, "Conf ${snap.confidence}% · Rel ${snap.reliability}% · Src ${snap.indepSources} · R ${snap.roundsCount}", 7.8f, TEXT_MUTED))
                })

                val r1 = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = topMargin(5)
                    addView(metricTile(ctx, "EMA5/13", "${snap.ema5}/${snap.ema13}"))
                    addView(metricTile(ctx, "RSI7/SUP", "${snap.rsi7}/${snap.support}x").apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4) })
                    addView(metricTile(ctx, "WILSON 2X", "${snap.wilsonPct}%").apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4) })
                }
                val r2 = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = topMargin(4)
                    addView(metricTile(ctx, "CHI2", "${snap.chi2}${if (snap.chi2Passed) " ✓" else "" }"))
                    addView(metricTile(ctx, "RUNS Z", "${snap.runsZ}${if (snap.runsPassed) " ✓" else "" }").apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4) })
                    addView(metricTile(ctx, "EVENTS", snap.eventsCount.toString()).apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4) })
                }
                addView(r1)
                addView(r2)

                snap.modules.chunked(2).forEach { pair ->
                    addView(LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = topMargin(4)
                        pair.forEachIndexed { idx, mod ->
                            addView(LinearLayout(ctx).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(dp(6), dp(4), dp(6), dp(4))
                                background = roundBg(if (mod.enabled) 0x45450A0A.toInt() else 0x55000000.toInt(), 5, if (mod.enabled) BORDER_RED_SOFT else 0x20EF4444.toInt(), 1)
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    if (idx > 0) marginStart = dp(4)
                                }
                                addView(monoText(ctx, mod.code, 7.6f, if (mod.enabled) TEXT_PRIMARY else TEXT_MUTED, bold = mod.enabled).apply {
                                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                })
                                addView(monoText(ctx, if (mod.enabled) mod.score.toString() else "OFF", 7.4f, if (mod.enabled) TEXT_SOFT else TEXT_MUTED))
                                setOnClickListener {
                                    if (!ucmieDisabledIds.remove(mod.id)) ucmieDisabledIds.add(mod.id)
                                    renderActiveTab()
                                }
                            })
                        }
                    })
                }
            }
        }
        }
    }

    private fun snapshotSeenExchanges() {
        seenTriggerIds.clear()
        lastRespLenById.clear()
        lastStreamLogLenById.clear()
        lastStreamTailById.clear()
        cachedExchanges.forEach {
            seenTriggerIds.add(it.id)
            if (it.responseBody.isNotEmpty()) lastRespLenById[it.id] = it.responseBody.size
            if (it.streamLog.isNotEmpty()) {
                lastStreamLogLenById[it.id] = it.streamLog.length
                lastStreamTailById[it.id] = it.streamLog.takeLast(128)
            }
        }
    }

    private fun pushMatchClickLog(tag: String, status: String, detail: String, latencyMs: Double? = null) {
        val now = synchronized(timeFmt) { timeFmt.format(java.util.Date()) }
        matchClickLog.add(0, MatchClickLogEntry(now, tag.take(20), status, detail.take(64), latencyMs))
        while (matchClickLog.size > MAX_LOG_ENTRIES) matchClickLog.removeAt(matchClickLog.size - 1)
        matchLogSeq++
    }

    private fun applyPatternRule(pattern: String, requestedMode: String, setAsTrigger: Boolean) {
        val clean = pattern.trim()
        if (clean.isEmpty()) return
        val effMode = TriggerTapEngine.autoDetectMode(clean, requestedMode)
        val existingIdx = tags.indexOfFirst { it.pattern.equals(clean, ignoreCase = true) }
        val chosenId = if (existingIdx >= 0) {
            tags[existingIdx] = tags[existingIdx].copy(enabled = true, mode = effMode)
            tags[existingIdx].id
        } else {
            val nid = "tag-${System.currentTimeMillis()}-${(Math.random() * 999).toInt()}"
            val label = clean.trim('"', '\'', '{', '}').take(16).ifEmpty { "Tag" }
            tags.add(0, TagRule(nid, label, clean, effMode, false, true))
            nid
        }
        saveTags()
        recompileRules()
        scheduleRecomputeMatches {
            if (!detached) updateBadgeAndStats()
        }
        if (setAsTrigger) {
            clickerPrefs = clickerPrefs.copy(triggerTagId = chosenId)
            saveClicker()
            if (autoArmOnAdd) {
                snapshotSeenExchanges()
                firedThisRound = false
                lastClickAtMs = 0L
                armed = true
                lastStatusNote = if (clickerPrefs.locked && clickerPrefs.target != null) {
                    true to "Active & Armed \"${clean.take(20)}\" — instant click on match."
                } else {
                    false to "Armed \"${clean.take(20)}\" — lock a target button first."
                }
            }
        }
        updateBadgeAndStats()
    }

    private fun handleMatchNow() {
        recompileRules()
        val rules = if (clickerPrefs.triggerTagId.isNotBlank()) {
            compiledRules.filter { it.id == clickerPrefs.triggerTagId }
        } else compiledRules
        if (rules.isEmpty()) {
            lastStatusNote = false to "Add and enable at least one Tag rule first."
            return
        }
        if (cachedExchanges.isEmpty()) {
            lastStatusNote = false to "No captured traffic yet. Capture traffic or run Match Test."
            pushMatchClickLog("SCAN", "NO_MATCH", "No traffic")
            return
        }
        val anyJson = rules.any { it.needsJson }
        val slice = if (cachedExchanges.size > 120) cachedExchanges.take(120) else cachedExchanges
        for (ex in slice) {
            if (TriggerTapEngine.isBinaryExchange(ex)) continue
            val hay = buildFastHaystack(ex)
            val low = hay.lowercase(Locale.ROOT)
            val parsedJson = if (anyJson && (hay.contains('{') || hay.contains('['))) {
                TriggerTapEngine.extractAllJsonObjects(hay, 3)
            } else null
            val t0 = System.nanoTime()
            val hit = rules.firstOrNull { testCompiled(it, hay, low, parsedJson) }
            if (hit != null) {
                val mMs = max(0.01, (System.nanoTime() - t0) / 1_000_000.0)
                lastMatchMs = mMs
                if (!clickerPrefs.locked || clickerPrefs.target == null) {
                    lastTriggeredLabel = hit.label
                    lastStatusNote = false to "Matched \"${hit.label}\" — lock a target button to click."
                    pushMatchClickLog(hit.label, "NO_TARGET", "Matched ${pathOf(ex)}", mMs)
                    return
                }
                fireLockedClick(hit.label, t0, mMs)
                return
            }
        }
        lastStatusNote = false to "No captured exchange matched active tag(s)."
        pushMatchClickLog("SCAN", "NO_MATCH", "Checked ${slice.size} item(s)")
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
                            snapshotSeenExchanges()
                            lastClickAtMs = 0L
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
                            if (manualRounds.isNotEmpty()) scheduleAnalyzeRounds(manualRounds.toList(), "manual", req)
                            else if (scanResult != null) scheduleAutoScanHistory()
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
                        scheduleAnalyzeRounds(manualRounds.toList(), "manual", clickerPrefs.requiredRounds)
                    }
                    renderActiveTab()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(darkBtn(ctx, if (scanLoading) "SCANNING..." else "AUTO-SCAN") {
                    scheduleAutoScanHistory()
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
                val webViewAt = findWebViewAt(root, tx, ty)
                val found = if (webViewAt != null) null else findClickableAt(root, tx, ty)
                val label = when {
                    webViewAt != null -> "WebView (${tx.roundToInt()},${ty.roundToInt()})"
                    found != null -> describeView(found)
                    else -> "Point (${tx.roundToInt()},${ty.roundToInt()})"
                }
                // Always store "point" for WebView so fireLockedClick dispatches real touchscreen DOWN/UP at (tx, ty)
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
        return if (container !is WebView && container.isClickable && container.isEnabled) container else null
    }

    private fun findWebViewAt(container: View, x: Float, y: Float): WebView? {
        if (container.tag == TAG_OVERLAY_MARKER || container.visibility != View.VISIBLE) return null
        val loc = IntArray(2)
        val rootLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        container.getLocationOnScreen(loc)
        val lx = loc[0] - rootLoc[0]
        val ly = loc[1] - rootLoc[1]
        if (x < lx || x > lx + container.width || y < ly || y > ly + container.height) return null

        if (container is WebView) return container
        if (container is ViewGroup) {
            for (i in container.childCount - 1 downTo 0) {
                val hit = findWebViewAt(container.getChildAt(i), x, y)
                if (hit != null) return hit
            }
        }
        return null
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
    private fun matchAndFire(haystack: String, allowBypassLocks: Boolean = false): Boolean {
        if (!allowBypassLocks && !armed) return false

        val rules = if (clickerPrefs.triggerTagId.isNotBlank()) {
            compiledRules.filter { it.id == clickerPrefs.triggerTagId }
        } else compiledRules
        if (rules.isEmpty()) return false

        val t0 = System.nanoTime()
        val lower = haystack.lowercase(Locale.ROOT)
        val parsedJson = if (rules.any { it.needsJson } && (haystack.contains('{') || haystack.contains('['))) {
            TriggerTapEngine.extractAllJsonObjects(haystack, 3)
        } else null
        for (rule in rules) {
            if (testCompiled(rule, haystack, lower, parsedJson)) {
                val mMs = max(0.01, (System.nanoTime() - t0) / 1_000_000.0)
                lastMatchMs = mMs
                if (!clickerPrefs.locked || clickerPrefs.target == null) {
                    lastTriggeredLabel = rule.label
                    lastStatusNote = false to "Tag \"${rule.label}\" matched! Lock a target button to click."
                    pushMatchClickLog(rule.label, "NO_TARGET", "Lock target button", mMs)
                    return false
                }
                val now = SystemClock.elapsedRealtime()
                if (!allowBypassLocks && clickerPrefs.roundOnce && firedThisRound) {
                    // If a new round's tag arrives after a quiet gap (>= max(cooldown, 2500ms)),
                    // auto-unlock so sites with unusual round-end events still click every round.
                    val roundResetMs = max(clickerPrefs.cooldownMs, 2500L)
                    if (now - lastClickAtMs >= roundResetMs) {
                        firedThisRound = false
                    } else {
                        pushMatchClickLog(rule.label, "1x/R", "Blocked by 1×/R lock", mMs)
                        return false
                    }
                }
                if (!allowBypassLocks && now - lastClickAtMs < clickerPrefs.cooldownMs) {
                    pushMatchClickLog(rule.label, "CD", "Cooldown ${clickerPrefs.cooldownMs}ms", mMs)
                    return false
                }
                val ok = fireLockedClick(rule.label, t0, mMs)
                if (ok && !allowBypassLocks && clickerPrefs.roundOnce) {
                    firedThisRound = true
                }
                return ok
            }
        }
        return false
    }

    private fun runMatchTest() {
        recompileRules()
        val rule = if (clickerPrefs.triggerTagId.isNotBlank()) {
            tags.firstOrNull { it.id == clickerPrefs.triggerTagId && it.enabled }
        } else tags.firstOrNull { it.enabled }
        if (rule == null) {
            lastStatusNote = false to "Enable at least one Tag rule first."
            return
        }
        val tgt = clickerPrefs.target
        if (!clickerPrefs.locked || tgt == null) {
            lastStatusNote = false to "Lock a target button first before Match Test."
            pushMatchClickLog(rule.label, "NO_TARGET", "Lock target for test")
            return
        }
        val sample = TriggerTapEngine.buildSyntheticMatchPayload(rule.pattern, rule.mode)
        val ok = matchAndFire(sample, allowBypassLocks = true)
        if (!ok) lastStatusNote = false to "Rule \"${rule.label}\" did not match synthetic test."
    }

    private fun fireLockedClick(label: String, startNano: Long = System.nanoTime(), matchDurationMs: Double? = null): Boolean {
        val tgt = clickerPrefs.target ?: run {
            lastStatusNote = false to "No target button locked."
            pushMatchClickLog(label, "NO_TARGET", "No target locked")
            return false
        }
        val c0 = System.nanoTime()
        val hitView = lockedViewRef?.get()?.takeIf { it.isAttachedToWindow && it.isShown && it !is WebView }
            ?: if (tgt.mode == "view") findClickableAt(root, tgt.x, tgt.y)?.also { lockedViewRef = WeakReference(it) } else null

        val dispatchOk = runCatching {
            if (hitView != null && tgt.mode == "view" && hitView !is WebView) {
                hitView.performClick()
            } else {
                dispatchTouchTap(tgt.x, tgt.y)
            }
        }.getOrDefault(false)

        val clkMs = max(0.01, (System.nanoTime() - c0) / 1_000_000.0)
        val totMs = max(0.01, (System.nanoTime() - startNano) / 1_000_000.0)
        if (!dispatchOk) {
            lastStatusNote = false to "Unable to click target on current screen."
            pushMatchClickLog(label, "BLOCKED", "Dispatch failed", totMs)
            return false
        }
        lastClickAtMs = SystemClock.elapsedRealtime()
        if (matchDurationMs != null) lastMatchMs = matchDurationMs
        lastClickMs = clkMs
        lastLatencyMs = totMs
        lastTriggeredLabel = label
        clickHits++
        lastStatusNote = true to "Clicked \"${tgt.label}\" in %.2f ms".format(totMs)
        pushMatchClickLog(label, "CLICKED", "→ ${tgt.label}", totMs)
        mainHandler.post { flashTargetRing() }
        return true
    }

    /**
     * Dispatches a genuine touchscreen ACTION_DOWN followed 24ms later by ACTION_UP
     * directly to the deepest WebView (or non-overlay target view) at exact view-local coordinates.
     * Calling webView.performClick() never clicks HTML/canvas buttons inside the webpage.
     */
    private fun dispatchTouchTap(x: Float, y: Float): Boolean {
        val target = findWebViewAt(root, x, y) ?: findNonOverlayChild(x, y) ?: return false
        val rootLoc = IntArray(2)
        val cLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        target.getLocationOnScreen(cLoc)
        val dx = (x - (cLoc[0] - rootLoc[0])).coerceIn(1f, max(1f, target.width - 1f))
        val dy = (y - (cLoc[1] - rootLoc[1])).coerceIn(1f, max(1f, target.height - 1f))
        val downTime = SystemClock.uptimeMillis()

        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val downCoords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = dx
            this.y = dy
            pressure = 1f
            size = 1f
        })

        val downEvent = MotionEvent.obtain(
            downTime, downTime, MotionEvent.ACTION_DOWN,
            1, props, downCoords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        val handledDown = target.dispatchTouchEvent(downEvent)
        downEvent.recycle()

        // Post ACTION_UP slightly later so Chromium WebView processes DOWN before UP.
        val targetRef = WeakReference(target)
        mainHandler.postDelayed({
            val v = targetRef.get() ?: return@postDelayed
            if (!v.isAttachedToWindow) return@postDelayed
            val upCoords = arrayOf(MotionEvent.PointerCoords().apply {
                this.x = dx
                this.y = dy
                pressure = 0f
                size = 1f
            })
            val upEvent = MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
                1, props, upCoords, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            runCatching { v.dispatchTouchEvent(upEvent) }
            upEvent.recycle()
        }, 24L)

        return handledDown || target is WebView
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
    private fun scheduleRecomputeMatches(onDone: (() -> Unit)? = null) {
        if (detached || worker.isShutdown) return
        val snapshot = cachedExchanges.let { if (it.size > 150) it.take(150) else it }
        val rules = compiledRules
        val tagSnapshot = tags.toList()
        val tagById = HashMap<String, TagRule>(tagSnapshot.size)
        tagSnapshot.forEach { tagById[it.id] = it }
        val anyJson = rules.any { it.needsJson }
        val gen = ++matchJobGen

        runCatching {
            worker.execute {
            val newExchangeTags = HashMap<Long, List<TagRule>>(snapshot.size)
            val newTagCounts = HashMap<String, Int>(tagSnapshot.size)
            tagSnapshot.forEach { newTagCounts[it.id] = 0 }
            var matchedFiles = 0

            for (ex in snapshot) {
                if (gen != matchJobGen) return@execute
                val hay = buildFastHaystack(ex)
                val lower = hay.lowercase(Locale.ROOT)
                val parsedJson = if (anyJson && !TriggerTapEngine.isBinaryExchange(ex) && (hay.contains('{') || hay.contains('['))) {
                    TriggerTapEngine.extractAllJsonObjects(hay, 3)
                } else null
                val list = ArrayList<TagRule>()
                for (r in rules) {
                    if (testCompiled(r, hay, lower, parsedJson)) {
                        val tr = tagById[r.id] ?: continue
                        list.add(tr)
                        newTagCounts[tr.id] = (newTagCounts[tr.id] ?: 0) + 1
                    }
                }
                newExchangeTags[ex.id] = list
                if (list.isNotEmpty()) matchedFiles++
            }
            val newSuggestions = buildSuggestions(snapshot, tagSnapshot)

            mainHandler.post {
                if (detached || gen != matchJobGen) return@post
                cachedExchangeTags = newExchangeTags
                cachedTagCounts = newTagCounts
                cachedMatchedCount = matchedFiles
                cachedSuggestions = newSuggestions
                onDone?.invoke()
            }
        }
        }
    }

    private fun testCompiled(
        rule: CompiledRule,
        hay: String,
        lowerHay: String,
        preParsedJson: List<com.google.gson.JsonElement>? = null,
    ): Boolean {
        return TriggerTapEngine.matchesRule(
            pattern = rule.pattern,
            mode = rule.mode,
            caseSensitive = rule.caseSensitive,
            rawText = hay,
            lowerText = lowerHay,
            compiledRegex = rule.regex,
            preParsedJson = preParsedJson,
        )
    }

    private fun buildFastHaystack(ex: ProxyExchange): String {
        if (TriggerTapEngine.isBinaryExchange(ex)) {
            return "${ex.method} ${ex.target}\n${ex.responseMime}\n${ex.status}\n${ex.responseHeaders}"
        }
        val bodySample = TriggerTapEngine.bodyTextOf(ex, 4096)
        return "${ex.method} ${ex.target}\n${ex.responseMime}\n${ex.status}\n${ex.request.take(1024)}\n${ex.responseHeaders.take(1024)}\n$bodySample"
    }

    private fun buildSuggestions(snapshot: List<ProxyExchange>, tagSnapshot: List<TagRule>): List<String> {
        val existing = tagSnapshot.map { it.pattern.lowercase(Locale.ROOT) }.toSet()
        val freq = HashMap<String, Int>()
        snapshot.take(50).forEach { ex ->
            pathOf(ex).split(PATH_SPLIT_RX).forEach { seg ->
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
        val sample = TriggerTapEngine.bodyTextOf(ex, 2048)
        if (sample.isNotEmpty()) {
            if (TriggerTapEngine.extractCrashMultiplierFromPacket(sample) >= 1.0) return true
            if (TriggerTapEngine.isCrashLikeTagText(sample)) return true
        }
        return false
    }

    private fun scheduleAutoScanHistory() {
        if (detached || worker.isShutdown) return
        val snap = cachedExchanges.let { if (it.size > 180) it.take(180) else it }
        val req = clickerPrefs.requiredRounds
        val gen = ++scanJobGen
        scanLoading = true
        val submitted = runCatching {
            worker.execute {
                val ordered = snap.reversed()
                val rounds = mutableListOf<RoundSnapshot>()
                val cur = mutableListOf<ProxyExchange>()
                for (ex in ordered) {
                    if (gen != scanJobGen) return@execute
                    cur.add(ex)
                    if (isCrashMarker(ex)) {
                        rounds.add(RoundSnapshot(rounds.size + 1, cur.toList()))
                        cur.clear()
                    }
                }
                if (cur.isNotEmpty()) rounds.add(RoundSnapshot(rounds.size + 1, cur.toList()))
                val mode = if (rounds.size > 1) "marker" else "single"
                val result = analyzeRounds(rounds, mode, req)
                mainHandler.post {
                    if (detached || gen != scanJobGen) return@post
                    scanLoading = false
                    scanResult = result
                    candidateFilter = if (result.verifiedCount > 0) CandidateFilter.VERIFIED else CandidateFilter.ALL
                    if (autoApplyTags) {
                        val best = result.candidates.firstOrNull { it.verified } ?: result.candidates.firstOrNull { it.onceEveryRound }
                        if (best != null && best.pattern.lowercase(Locale.ROOT) !in dismissedAutoPatterns &&
                            tags.none { it.pattern.equals(best.pattern, ignoreCase = true) }
                        ) {
                            applyCandidate(best)
                        }
                    }
                    if (isOpen && (activeTab == OverlayTab.AUTO || activeTab == OverlayTab.TAGS)) renderActiveTab()
                }
            }
        }
        if (submitted.isFailure) scanLoading = false
    }

    private fun scheduleAnalyzeRounds(roundsSnap: List<RoundSnapshot>, mode: String, req: Int) {
        if (detached || worker.isShutdown) return
        val gen = ++scanJobGen
        scanLoading = true
        val submitted = runCatching {
            worker.execute {
                val result = analyzeRounds(roundsSnap, mode, req)
                mainHandler.post {
                    if (detached || gen != scanJobGen) return@post
                    scanLoading = false
                    scanResult = result
                    candidateFilter = if (result.verifiedCount > 0) CandidateFilter.VERIFIED else CandidateFilter.ALL
                    if (autoApplyTags) {
                        val best = result.candidates.firstOrNull { it.verified }
                        if (best != null && best.pattern.lowercase(Locale.ROOT) !in dismissedAutoPatterns &&
                            tags.none { it.pattern.equals(best.pattern, ignoreCase = true) }
                        ) {
                            applyCandidate(best)
                        }
                    }
                    if (isOpen && (activeTab == OverlayTab.AUTO || activeTab == OverlayTab.TAGS)) renderActiveTab()
                }
            }
        }
        if (submitted.isFailure) scanLoading = false
    }

    private fun analyzeRounds(rounds: List<RoundSnapshot>, mode: String, req: Int): RoundScanResult {
        val keyHits = LinkedHashMap<String, Triple<String, String, MutableMap<Int, Int>>>()
        val preCrashKeys = mutableSetOf<String>()
        val fileKeys = mutableSetOf<String>()

        for (round in rounds) {
            val tailStart = max(0, round.exchanges.size - 4)
            round.exchanges.forEachIndexed { idx, ex ->
                if (TriggerTapEngine.isNetNoiseAssetUrl(ex.target)) return@forEachIndexed
                val p = pathOf(ex)
                val tokens = mutableListOf<Triple<String, String, Boolean>>()
                if (p.length > 2) tokens.add(Triple(p.substringBefore('?'), "path:${p.substringBefore('?')}", FILE_EXT_RX.matcher(p).find()))
                val text = TriggerTapEngine.bodyTextOf(ex, 16_384)
                if (text.isNotEmpty() && !TriggerTapEngine.isHeartbeatPacket(text)) {
                    val discovered = TriggerTapEngine.discoverLiveTags(listOf(ex))
                    discovered.take(8).forEach { dt ->
                        if (!TriggerTapEngine.isPureMultiplierTagText(dt.tag) && !TriggerTapEngine.isAnalyticsOrNoiseTag(dt.tag)) {
                            tokens.add(Triple(dt.tag, "tt:${dt.tag}", false))
                        }
                    }
                    val m = TOKEN_KEY_RX.matcher(text)
                    var found = 0
                    while (m.find() && found < 6) {
                        val valStr = m.group(2) ?: continue
                        if (!TriggerTapEngine.isPureMultiplierTagText(valStr) && !TriggerTapEngine.isAnalyticsOrNoiseTag(valStr)) {
                            tokens.add(Triple(valStr, "ev:$valStr", false))
                            found++
                        }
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
                mode = TriggerTapEngine.autoDetectMode(info.second, "contains"),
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
        val effMode = TriggerTapEngine.autoDetectMode(cand.pattern, cand.mode)
        val existing = tags.firstOrNull { it.pattern.equals(cand.pattern, ignoreCase = true) }
        val id = if (existing != null) {
            val idx = tags.indexOf(existing)
            if (idx >= 0) tags[idx] = existing.copy(enabled = true, mode = effMode)
            existing.id
        } else {
            val nid = "tag-${System.currentTimeMillis()}"
            tags.add(0, TagRule(nid, cand.label, cand.pattern, effMode, false, true))
            nid
        }
        clickerPrefs = clickerPrefs.copy(triggerTagId = id)
        saveTags()
        saveClicker()
        recompileRules()
        scheduleRecomputeMatches {
            if (!detached) updateBadgeAndStats()
        }
        if (cand.verified || autoArmOnAdd) {
            snapshotSeenExchanges()
            firedThisRound = false
            lastClickAtMs = 0L
            armed = true
            lastStatusNote = if (cand.verified) {
                true to "Verified (${cand.consecutiveStreak}/${cand.requiredRounds}R) & Armed \"${cand.label}\""
            } else {
                true to "Added & Armed \"${cand.label}\" (${cand.consecutiveStreak}/${cand.requiredRounds}R)"
            }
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
            val full = if (ex.responseBody.isNotEmpty() || ex.streamLog.isNotEmpty()) ex else runCatching { exchangeReader(ex.id) }.getOrNull() ?: ex
            val raw = TriggerTapEngine.bodyTextOf(full, 16_384)
            TriggerTapEngine.prettyJsonIfPossible(raw)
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
