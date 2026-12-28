package dev.t4xsuite.hub

/** Wire format v1. Limits apply to untrusted imports as well as bundled modules. */
object HubLimits {
    const val SCHEMA = "t4x-module-v1"
    const val DEFAULT_STORE_URL = "https://raw.githubusercontent.com/tausifzaman/T4xSuite/main/store"
    const val MAX_MODULE_BYTES = 1024 * 1024
    const val MAX_INDEX_BYTES = 512 * 1024
    const val MAX_INSTALL_ORDER_BYTES = 1024 * 1024
    const val MAX_SVG_BYTES = 16 * 1024
    const val MAX_BASE64_CHARS = 32 * 1024
    const val MAX_HTML_BYTES = 512 * 1024
    const val MAX_WIKI_BYTES = 256 * 1024
    const val MAX_PATHS = 500
    const val MAX_RULES = 64
    const val MAX_PAYLOADS = 2000
    const val MAX_PAYLOAD_CHARS = 4096
    const val MAX_FINDINGS = 2000
    const val MAX_REGEX_CONTENT_CHARS = 2 * 1024 * 1024
    const val MAX_CRT_NAMES = 100_000
    const val MAX_HTML_BRIDGE_HEADERS_BYTES = 16 * 1024
    const val MAX_HTML_BRIDGE_REQUEST_BYTES = 128 * 1024
    const val MAX_HTML_BRIDGE_RESPONSE_BYTES = 512 * 1024
    const val MAX_HTML_BRIDGE_RESPONSE_HEADERS_BYTES = 32 * 1024
    const val MAX_HTML_BRIDGE_HTTP_CALLS = 25
    const val MAX_CRT_APP_CALLS = 20
    const val MAX_CRT_APP_NAMES = 50_000
    const val MAX_FUZZ_WORDLIST_BYTES = 6 * 1024 * 1024
    const val MAX_FUZZ_WORDS = 100_000
    const val MAX_FUZZ_WORD_CHARS = 512
    const val MAX_FUZZ_REQUESTS = 100_000
    const val MAX_FUZZ_HITS = 2500
    const val MAX_FUZZ_RESPONSE_BYTES = 64 * 1024
    const val MAX_FUZZ_CONFIG_BYTES = 8 * 1024 * 1024
    const val MAX_FUZZ_HIT_BYTES = 4 * 1024 * 1024
    const val USER_AGENT = "T4xSuite-Android/1.6.0"
    val ID_PATTERN = Regex("[a-z0-9._-]{2,64}")
}

enum class HubSection(val wire: String, val label: String) {
    TOOLS("tool", "Tools"), PAYLOADS("payload", "Payloads"), WIKI("wiki", "Wiki")
}

enum class ToolEngine(val wire: String) {
    HTTP_PROBE("http_probe"), REGEX_EXTRACT("regex_extract"), HTML_APP("html_app")
}

data class RegexRule(val label: String, val pattern: String, val group: Int = 0)

/** Parsed collections are defensive, unmodifiable snapshots. No executable code is loaded. */
data class HubModule(
    val id: String,
    val section: HubSection,
    val name: String,
    val version: String,
    val author: String = "Community",
    val description: String,
    val builtIn: Boolean,
    val iconSvg: String? = null,
    val iconBase64: String? = null,
    val engine: ToolEngine? = null,
    val paths: List<String> = emptyList(),
    val matchStatuses: Set<Int> = setOf(200, 204, 301, 302, 401, 403),
    val method: String = "GET",
    val regexRules: List<RegexRule> = emptyList(),
    val htmlContent: String? = null,
    val category: String = "",
    val payloads: List<String> = emptyList(),
    val contentMd: String = "",
)

data class StoreCatalogEntry(
    val id: String,
    val section: HubSection,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    val path: String,
    val iconSvg: String? = null,
    val iconBase64: String? = null,
)

/** A 304 has no indexJson: retain the previously validated cached document. */
data class StoreIndexResponse(val notModified: Boolean, val etag: String?, val indexJson: String?)
data class StoreCache(val etag: String?, val indexJson: String, val entries: List<StoreCatalogEntry>)
data class ProbeHit(
    val url: String,
    val path: String,
    val status: Int,
    val snippet: String,
    val responseSize: Long = -1,
    val responseSizeIsDeclared: Boolean = false,
)
data class ExtractFinding(val sourceName: String, val label: String, val value: String, val offset: Int)

internal data class SvgShape(val kind: String, val attributes: Map<String, String>)
internal data class SvgIcon(val viewBox: List<Float>, val attributes: Map<String, String>, val shapes: List<SvgShape>)
internal data class SvgPathCommand(val verb: Char, val values: List<Float>)

data class FuzzWordlist(val words: List<String>, val truncated: Boolean, val skippedWords: Int = 0)
data class FuzzConfig(
    val url: String, val words: List<String>, val method: String = "GET",
    val headers: Map<String, String> = emptyMap(), val body: String = "",
    val threads: Int = 8, val delayMs: Int = 0, val autoCalibrate: Boolean = true,
    val recursive: Boolean = false, val maxDepth: Int = 1, val extensions: List<String> = emptyList(),
    val matchCodes: Set<Int> = setOf(200, 201, 204, 301, 302, 307, 308, 401, 403, 405, 500),
    val filterCodes: Set<Int> = emptySet(), val filterSizes: Set<Int> = emptySet(), val filterWords: Set<Int> = emptySet(),
    val truncated: Boolean = false, val skippedWords: Int = 0,
)
data class FuzzHit(val url: String, val word: String, val depth: Int, val status: Int,
    val length: Int, val words: Int, val lines: Int, val durationMs: Long, val location: String)
data class FuzzBaseline(val calibratedStatus: Int, val calibratedLength: Int, val calibratedWords: Int,
    val matchLength: Boolean, val matchWords: Boolean)
data class FuzzResult(val ok: Boolean = true, val totalSent: Int, val elapsedMs: Long, val reqPerSec: Double,
    val errorCount: Int, val rateLimitCount: Int, val wafDetected: Boolean, val wafHint: String,
    val truncated: Boolean, val calibratedBaseline: FuzzBaseline?, val hits: List<FuzzHit>, val cancelled: Boolean = false,
    val skippedWords: Int = 0)
