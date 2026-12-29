package dev.t4xsuite.ui

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.t4xsuite.proxy.ProxyExchange
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure browser/device-local TriggerTap v5.0 / v7.2.3 passive analysis & tag-matching engine
 * for the native Android TagOverlayController (dev.t4xsuite).
 *
 * Includes:
 * - SignalR \x1e multi-frame splitting, JSON/KV/JSONPath subset matcher, regex/exact/contains
 * - Quote/brace/bracket-safe multi-tag list parser (parseTagList)
 * - Heartbeat & noise filtering + crash/post-crash/waiting-phase classifiers
 * - Live Tag Discovery (FULL-WS, JSON-SMS, EVENT, STATE, FLAG, FIELD, XML, API-SIG, TEXT)
 * - Pre-Crash File & Network Sequence Correlation
 * - Deep Multi-Source Tag Scan
 * - Crash Range Distribution
 * - Historical Tag Prediction (MAD jitter / p10 / p90 / confidence)
 * - Content / Payload Tag Analyzer
 * - UCMIE V1.0 20-module passive statistical analytics
 *
 * Excludes unsafe/disallowed features: isTrusted spoofing, maskNative/anti-bot evasion,
 * frame-holding gates, sandbox/CORS bypass, dynamic code execution, and external relay/MQTT.
 */
object TriggerTapEngine {

    enum class NetAssetCategory(val label: String) {
        WS("WS"),
        FETCH_XHR("Fetch/XHR"),
        JS("JS"),
        CSS("CSS"),
        DOC("Doc"),
        WASM("Wasm"),
        FONT("Font"),
        MEDIA("Media"),
    }

    data class DiscoveredLiveTag(
        val tag: String,
        val cat: String,
        val mode: String, // "contains" | "json"
        val hits: Int,
        val roundsHit: Int,
        val totalRounds: Int,
        val oncePerRound: Boolean,
        val isPostCrash: Boolean,
        val lastDeltaMs: Long?,
        val score: Int,
        val sample: String,
    )

    data class PreCrashSequenceItem(
        val netCat: NetAssetCategory,
        val fileName: String,
        val cleanPath: String,
        val tagHint: String,
        val deltaBeforeCrashMs: Long,
        val time: String,
    )

    data class PreCrashSequence(
        val id: String,
        val crashTime: String,
        val crashMult: Double,
        val items: List<PreCrashSequenceItem>,
    )

    data class PreCrashAssetCorr(
        val key: String,
        val netCat: NetAssetCategory,
        val fileName: String,
        val cleanPath: String,
        val candidateTag: String,
        val crashHits: Int,
        val totalCrashes: Int,
        val hitPct: Int,
        val avgDeltaMs: Long,
        val jitterMs: Long,
    )

    data class PreCrashChain(
        val chain: String,
        val count: Int,
        val avgEndDeltaMs: Long,
    )

    data class PreCrashSequenceReport(
        val sequences: List<PreCrashSequence>,
        val topAssets: List<PreCrashAssetCorr>,
        val chains: List<PreCrashChain>,
        val categoryCounts: Map<NetAssetCategory, Int>,
    )

    data class MultiSourceTagCandidate(
        val tag: String,
        val sources: List<String>,
        val score: Int,
        val crashHits: Int,
        val totalCrashes: Int,
        val hitPct: Int,
        val avgDeltaMs: Long?,
    )

    data class CrashRangeBucket(
        val label: String,
        val minVal: Double,
        val maxVal: Double,
        val count: Int,
        val pct: Int,
        val color: Int,
    )

    data class CrashRangeDistStats(
        val total: Int,
        val avg: String,
        val median: String,
        val above2xPct: Int,
        val buckets: List<CrashRangeBucket>,
    )

    data class RobustHistStats(
        val median: Long,
        val mean: Long,
        val jitter: Long,
        val p10: Long,
        val p90: Long,
    )

    data class HistTagPrediction(
        val tag: String,
        val samples: Int,
        val confidence: Int,
        val predOffsetMs: Long,
        val jitterMs: Long,
        val p10OffsetMs: Long,
        val p90OffsetMs: Long,
        val isVariableTiming: Boolean,
    )

    data class ContentTagSuggestion(
        val tag: String,
        val score: Int,
        val reason: String,
        val alreadyActive: Boolean,
    )

    data class UcmieModuleOutput(
        val id: Int,
        val code: String,
        val group: String,
        val enabled: Boolean,
        val score: Int,
    )

    data class UcmieSnapshot(
        val signal: String,
        val confidence: Int,
        val reliability: Int,
        val indepSources: Int,
        val activeModules: Int,
        val roundsCount: Int,
        val eventsCount: Int,
        val ema5: Double,
        val ema13: Double,
        val rsi7: Double,
        val support: Double,
        val chi2: Double,
        val chi2Passed: Boolean,
        val runsZ: Double,
        val runsPassed: Boolean,
        val wilsonPct: Double,
        val modules: List<UcmieModuleOutput>,
    )

    private data class UcmieDef(val id: Int, val code: String, val group: String)
    private data class KvCond(val path: String, val op: String, val expectedRaw: String)
    private data class SemanticTag(val tag: String, val cat: String)

    private val SEMANTIC_SIG_KEYS = setOf(
        "event", "eventtype", "ev", "type", "action", "act", "command", "cmd", "op", "signal",
        "method", "topic", "target", "status", "state", "newstate", "newstateid", "stage",
        "phase", "step", "mode", "result", "outcome", "reason", "gamestate", "roundstate", "roundstatus",
    )

    private val FLAG_KEYS = setOf(
        "active", "running", "waiting", "betting", "started", "ended", "finished", "closed",
        "cancashout", "cashout", "cashoutavailable", "isopen", "allowbet", "allowcashout",
        "won", "win", "iswin", "enabled", "disabled", "success", "ok",
    )

    private val WRAPPER_KEYS = setOf(
        "data", "payload", "message", "msg", "body", "params", "d", "p", "args", "arguments",
        "result", "info", "game", "round", "state", "status", "action", "event", "type",
    )

    private val SKIP_CONTAINER_KEYS = setOf(
        "bets", "activebets", "otherbets", "userbets", "playerbets", "mybets", "players", "users",
        "winners", "losers", "cashouts", "history", "previous", "lastrounds", "roundhistory",
        "gamehistory", "pastrounds", "roundresults", "results", "stats", "recent", "notifications",
        "events", "leaderboard", "top", "statistics", "chat", "messages", "onlineplayers", "clients",
    )

    private val VOLATILE_KEY_RX = Pattern.compile(
        "(coef|coeff|multiplier|mult|curmul|currentmult|crashpoint|crashvalue|winmul|odd|odds|ratio|rate|payout|winamount|profit|balance|timestamp|time|ts|unix|nonce|seq|msgid|packetid|tick|elapsed|duration|progress|seed|hash|signature|sig|md5|sha|hmac|token|jwt|session)",
        Pattern.CASE_INSENSITIVE,
    )

    private val PURE_MULT_RX = Pattern.compile("^\\s*\\d+(?:[.,]\\d+)?\\s*[x×]?\\s*$", Pattern.CASE_INSENSITIVE)
    private val CRASH_TAG_RX = Pattern.compile(
        "(crash|busted|\\bbust\\b|round[_-]?end|roundend|game[_-]?over|gameover|flew[_-]?away|flewaway|fly[_-]?away|explode|exploded|finish(?:ed)?|round[_-]?close|end[_-]?game|final[_-]?mult|stop[_-]?game)",
        Pattern.CASE_INSENSITIVE,
    )
    private val POST_CRASH_RX = Pattern.compile(
        "(crash|busted|\\bbust\\b|round[_-]?end|game[_-]?over|flew[_-]?away|explode|settled|payout[_-]?done|history|previous[_-]?round|last[_-]?rounds)",
        Pattern.CASE_INSENSITIVE,
    )
    private val WAITING_TAG_RX = Pattern.compile(
        "(waiting|wait[_-]?bet|place[_-]?bet|betting[_-]?open|new[_-]?round|round[_-]?start|take[_-]?off|countdown|next[_-]?round|starting[_-]?in)",
        Pattern.CASE_INSENSITIVE,
    )
    private val NOISE_URL_RX = Pattern.compile(
        "(google-analytics|googletagmanager|doubleclick|facebook\\.net|hotjar|sentry\\.io|datadoghq|clarity\\.ms|intercom|zendesk|favicon\\.ico|fonts\\.googleapis|fonts\\.gstatic|cloudflareinsights)",
        Pattern.CASE_INSENSITIVE,
    )
    private val NOISE_TAG_RX = Pattern.compile(
        "^(ping|pong|heartbeat|hb|keepalive|welcome|confirm_subscription|ack|ok|null|true|false|undefined|gzip|deflate|utf-?8|br|http|https|html|text|json)$",
        Pattern.CASE_INSENSITIVE,
    )
    private val CRASH_MULT_RX = Pattern.compile(
        "\"(?:crash(?:Point|Value|Mult|Multiplier|Coef)?|final(?:Mult|Multiplier|Coef)?|end(?:Mult|Multiplier)|bust(?:ed)?(?:At|Point|Mult)?|result(?:Mult|Coef)?|stop(?:Mult|Coef)?)\"\\s*:\\s*\"?(\\d{1,5}(?:\\.\\d{1,4})?)\"?",
        Pattern.CASE_INSENSITIVE,
    )
    private val KV_RX = Pattern.compile("^([a-zA-Z_][a-zA-Z0-9_.-]*)\\s*(==|!=|>=|<=|>|<|=)\\s*(.+)$")
    private val JSON_KV_START_RX = Pattern.compile("^\"[^\"]+\"\\s*:")
    private val TOKEN_SPLIT_RX = Pattern.compile("[\\s,;\"'{}\\[\\]():=/]+")
    private val XML_HEAD_RX = Pattern.compile("^<([a-zA-Z_][a-zA-Z0-9_.:-]{1,40})([^>]{0,360})>")
    private val XML_ATTR_RX = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_.:-]{1,28})\\s*=\\s*\"([^\"]{1,36})\"")
    private val TIME_HMS_RX = Pattern.compile("(\\d{1,2}):(\\d{2}):(\\d{2})(?:\\.(\\d{1,3}))?")
    private val B64_CAND_RX = Pattern.compile("\\b[A-Za-z0-9+/]{24,}={0,2}\\b")
    private val EVENT_VAL_RX = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_.-]{2,32}$")
    private val kvRegexCache = ConcurrentHashMap<String, Pattern>()

    private val CAT_PRIORITY = mapOf(
        "FULL-WS" to 95,
        "JSON-SMS" to 88,
        "EVENT" to 82,
        "STATE" to 76,
        "FLAG" to 72,
        "API-SIG" to 68,
        "XML" to 65,
        "FIELD" to 58,
        "TEXT" to 45,
    )

    private val UCMIE_DEFS = listOf(
        UcmieDef(1, "ACIE", "round_history"),
        UcmieDef(2, "MSET9", "risk_gate"),
        UcmieDef(3, "UCF-ASE-X", "meta_calibration"),
        UcmieDef(4, "CONSENSUS-16", "meta_calibration"),
        UcmieDef(5, "STAT-500R", "round_history"),
        UcmieDef(6, "FORENSIC-5S", "forensic_timing"),
        UcmieDef(7, "SMS-TIER", "sms_dom"),
        UcmieDef(8, "SMS-SEQ", "sms_dom"),
        UcmieDef(9, "CHART-200R", "round_history"),
        UcmieDef(10, "PREFLIGHT-PF", "provably_fair"),
        UcmieDef(11, "UNIFIED-FLOOR", "risk_gate"),
        UcmieDef(12, "PREROUND-RISK", "risk_gate"),
        UcmieDef(13, "HIST-TAG-PRED", "sms_dom"),
        UcmieDef(14, "CADENCE", "forensic_timing"),
        UcmieDef(15, "CAUSAL-KIN", "forensic_timing"),
        UcmieDef(16, "SMS-LOCK", "sms_dom"),
        UcmieDef(17, "SELF-CORRECTOR", "meta_calibration"),
        UcmieDef(18, "API-PRO", "http_api"),
        UcmieDef(19, "NET-TAP", "ws_stream"),
        UcmieDef(20, "TARGET-MOB", "sms_dom"),
    )

    // ==================== PARSING & MATCHING ====================

    /** Quote/brace/bracket-safe comma/newline multi-tag list splitter (matches TriggerTap parseTagList). */
    fun parseTagList(rawInput: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var braceDepth = 0
        var bracketDepth = 0
        var inQuote = '\u0000'
        var escaped = false

        for (i in rawInput.indices) {
            val ch = rawInput[i]
            if (escaped) {
                cur.append(ch)
                escaped = false
                continue
            }
            if (ch == '\\' && inQuote != '\u0000') {
                cur.append(ch)
                escaped = true
                continue
            }
            if (inQuote != '\u0000') {
                if (ch == '\n' || ch == '\r') {
                    inQuote = '\u0000'
                    braceDepth = 0
                    bracketDepth = 0
                    val broken = cur.toString().trim()
                    if (broken.isNotEmpty()) out.add(broken)
                    cur.setLength(0)
                    continue
                }
                cur.append(ch)
                if (ch == inQuote) inQuote = '\u0000'
                continue
            }
            if (ch == '"' || ch == '\'') {
                inQuote = ch
                cur.append(ch)
                continue
            }
            when (ch) {
                '{' -> braceDepth++
                '}' -> if (braceDepth > 0) braceDepth--
                '[' -> bracketDepth++
                ']' -> if (bracketDepth > 0) bracketDepth--
            }
            if ((ch == ',' || ch == '\n' || ch == '\r') && braceDepth == 0 && bracketDepth == 0) {
                val tok = cur.toString().trim()
                if (tok.isNotEmpty()) out.add(tok)
                cur.setLength(0)
                continue
            }
            cur.append(ch)
        }
        val tail = cur.toString().trim()
        if (tail.isNotEmpty()) out.add(tail)
        return out
    }

    fun autoDetectMode(pattern: String, requestedMode: String): String {
        if (requestedMode != "contains") return requestedMode
        val t = pattern.trim()
        return if (
            t.startsWith("{") ||
            t.startsWith("$.") ||
            t.startsWith("$..") ||
            t.startsWith("$[") ||
            JSON_KV_START_RX.matcher(t).find() ||
            KV_RX.matcher(t).matches()
        ) {
            "json"
        } else {
            "contains"
        }
    }

    fun isHeartbeatPacket(rawText: String): Boolean {
        val s = rawText.trim()
        if (s.isEmpty()) return true
        if (s == "2" || s == "3" || s == "h" || s == "o" || s.equals("ping", true) || s.equals("pong", true) || s.equals("hb", true)) {
            return true
        }
        if (s.startsWith("{") && s.length <= 96) {
            if (s.contains("\"ping\"") || s.contains("\"pong\"") || s.contains("\"welcome\"") || s.contains("\"confirm_subscription\"") || s.contains("\"type\":6")) {
                val obj = runCatching { JsonParser.parseString(s).asJsonObject }.getOrNull()
                val t = obj?.get("type")
                if (t != null && t.isJsonPrimitive) {
                    val tv = t.asString
                    if (tv == "6" || tv == "ping" || tv == "pong" || tv == "welcome" || tv == "confirm_subscription") return true
                }
            }
        }
        return false
    }

    fun prettyJsonIfPossible(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || (!trimmed.startsWith("{") && !trimmed.startsWith("["))) return raw
        return runCatching {
            val el = JsonParser.parseString(trimmed)
            com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(el)
        }.getOrDefault(raw)
    }

    fun decodeExtras(raw: String): String {
        if (raw.isEmpty()) return ""
        val extra = StringBuilder()
        val m = B64_CAND_RX.matcher(raw)
        var count = 0
        while (m.find() && count < 2) {
            val cand = m.group()
            val decoded = runCatching {
                val bytes = Base64.getDecoder().decode(cand)
                val str = String(bytes, StandardCharsets.UTF_8)
                val printable = str.count { it == '\n' || it == '\r' || it == '\t' || it in ' '..'~' }
                if (str.length >= 4 && printable.toDouble() / str.length >= 0.8) str else null
            }.getOrNull()
            if (decoded != null) {
                extra.append('\n').append(decoded.take(600))
                count++
            }
        }
        return extra.toString()
    }

    private fun sliceBalancedJson(str: String, startIdx: Int): String? {
        if (startIdx < 0 || startIdx >= str.length) return null
        val open = str[startIdx]
        val close = when (open) {
            '{' -> '}'
            '[' -> ']'
            else -> return null
        }
        var depth = 0
        var inStr = false
        var esc = false
        for (i in startIdx until str.length) {
            val ch = str[i]
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return str.substring(startIdx, i + 1)
                }
            }
        }
        return null
    }

    private fun unwrapNestedJson(el: JsonElement, depth: Int): JsonElement {
        if (depth > 3) return el
        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
            val s = el.asString.trim()
            if ((s.startsWith("{") && s.endsWith("}")) || (s.startsWith("[") && s.endsWith("]"))) {
                val inner = runCatching { JsonParser.parseString(s) }.getOrNull()
                if (inner != null && (inner.isJsonObject || inner.isJsonArray)) {
                    return unwrapNestedJson(inner, depth + 1)
                }
            }
        }
        return el
    }

    fun extractAllJsonObjects(rawText: String, maxObjects: Int = 6): List<JsonElement> {
        if (rawText.isEmpty() || (!rawText.contains('{') && !rawText.contains('['))) return emptyList()
        val out = ArrayList<JsonElement>()
        val parts = if (rawText.contains('\u001e')) rawText.split('\u001e') else listOf(rawText)
        for (part in parts) {
            if (out.size >= maxObjects) break
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            var from = 0
            while (out.size < maxObjects && from < trimmed.length) {
                val iObj = trimmed.indexOf('{', from)
                val iArr = trimmed.indexOf('[', from)
                val start = when {
                    iObj >= 0 && iArr >= 0 -> min(iObj, iArr)
                    iObj >= 0 -> iObj
                    else -> iArr
                }
                if (start < 0) break
                val sliced = sliceBalancedJson(trimmed, start) ?: break
                from = start + sliced.length
                val parsed = runCatching { JsonParser.parseString(sliced) }.getOrNull()
                if (parsed != null && (parsed.isJsonObject || parsed.isJsonArray)) {
                    out.add(unwrapNestedJson(parsed, 0))
                }
            }
        }
        return out
    }

    private fun parseTagJson(rawPattern: String): JsonElement? {
        val t = rawPattern.trim()
        if (t.isEmpty()) return null
        val candidate = when {
            (t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]")) -> t
            JSON_KV_START_RX.matcher(t).find() -> "{$t}"
            else -> return null
        }
        return runCatching { JsonParser.parseString(candidate) }.getOrNull()
    }

    private fun parseKvCond(rawPattern: String): KvCond? {
        val t = rawPattern.trim()
        if (t.startsWith("{") || t.startsWith("[") || t.contains("://") || JSON_KV_START_RX.matcher(t).find()) return null
        val m = KV_RX.matcher(t)
        return if (m.matches()) KvCond(m.group(1).orEmpty(), m.group(2).orEmpty(), m.group(3).orEmpty().trim()) else null
    }

    private fun lookupJsonPath(root: JsonElement, path: String, caseSensitive: Boolean): JsonElement? {
        val cleanPath = path.replace(Regex("^\\$\\.?"), "").replace(Regex("\\[(\\d+)]"), ".$1")
        val parts = cleanPath.split('.').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        var cur: JsonElement = root
        for (part in parts) {
            if (cur.isJsonObject) {
                val obj = cur.asJsonObject
                val key = if (caseSensitive) {
                    if (obj.has(part)) part else return null
                } else {
                    obj.keySet().firstOrNull { it.equals(part, ignoreCase = true) } ?: return null
                }
                cur = obj.get(key)
            } else if (cur.isJsonArray) {
                val idx = part.toIntOrNull() ?: return null
                val arr = cur.asJsonArray
                if (idx !in 0 until arr.size()) return null
                cur = arr.get(idx)
            } else {
                return null
            }
        }
        return cur
    }

    private fun findKeyDeep(node: JsonElement, key: String, caseSensitive: Boolean, depth: Int = 0): JsonElement? {
        if (depth > 6) return null
        if (node.isJsonObject) {
            val obj = node.asJsonObject
            val hit = if (caseSensitive) {
                if (obj.has(key)) key else null
            } else {
                obj.keySet().firstOrNull { it.equals(key, ignoreCase = true) }
            }
            if (hit != null) return obj.get(hit)
            for (k in obj.keySet()) {
                val found = findKeyDeep(obj.get(k), key, caseSensitive, depth + 1)
                if (found != null) return found
            }
        } else if (node.isJsonArray) {
            val arr = node.asJsonArray
            for (i in 0 until min(arr.size(), 10)) {
                val found = findKeyDeep(arr.get(i), key, caseSensitive, depth + 1)
                if (found != null) return found
            }
        }
        return null
    }

    private fun evalKvComparison(actual: JsonElement, op: String, expectedRaw: String, caseSensitive: Boolean): Boolean {
        val expUnquoted = expectedRaw.trim().trim('"', '\'')
        val actStr = if (actual.isJsonPrimitive) actual.asString else actual.toString()
        val actNum = actStr.replace(Regex("[x×%]$", RegexOption.IGNORE_CASE), "").toDoubleOrNull()
        val expNum = expUnquoted.replace(Regex("[x×%]$", RegexOption.IGNORE_CASE), "").toDoubleOrNull()
        if (actNum != null && expNum != null) {
            return when (op) {
                "=", "==" -> abs(actNum - expNum) < 1e-6
                "!=" -> abs(actNum - expNum) >= 1e-6
                ">" -> actNum > expNum
                ">=" -> actNum >= expNum
                "<" -> actNum < expNum
                "<=" -> actNum <= expNum
                else -> false
            }
        }
        val eq = if (caseSensitive) actStr == expUnquoted else actStr.equals(expUnquoted, ignoreCase = true)
        return when (op) {
            "=", "==" -> eq
            "!=" -> !eq
            else -> false
        }
    }

    private fun jsonValuesMatch(hay: JsonElement, needle: JsonElement, caseSensitive: Boolean, depth: Int = 0): Boolean {
        if (depth > 6) return false
        if (needle.isJsonObject) {
            val nObj = needle.asJsonObject
            if (hay.isJsonObject) {
                val hObj = hay.asJsonObject
                var allMatched = true
                for (nk in nObj.keySet()) {
                    val hv = findKeyDeep(hObj, nk, caseSensitive)
                    if (hv == null) {
                        allMatched = false
                        break
                    }
                    if (!jsonValuesMatch(hv, nObj.get(nk), caseSensitive, depth + 1)) {
                        allMatched = false
                        break
                    }
                }
                if (allMatched && nObj.size() > 0) return true
                for (hk in hObj.keySet()) {
                    if (jsonValuesMatch(hObj.get(hk), needle, caseSensitive, depth + 1)) return true
                }
                return false
            }
            if (hay.isJsonArray) {
                val arr = hay.asJsonArray
                for (i in 0 until min(arr.size(), 12)) {
                    if (jsonValuesMatch(arr.get(i), needle, caseSensitive, depth + 1)) return true
                }
            }
            return false
        }
        if (needle.isJsonArray && hay.isJsonArray) {
            val nArr = needle.asJsonArray
            val hArr = hay.asJsonArray
            for (i in 0 until nArr.size()) {
                val ne = nArr.get(i)
                var found = false
                for (j in 0 until min(hArr.size(), 20)) {
                    if (jsonValuesMatch(hArr.get(j), ne, caseSensitive, depth + 1)) {
                        found = true
                        break
                    }
                }
                if (!found) return false
            }
            return true
        }
        if (needle.isJsonPrimitive && hay.isJsonPrimitive) {
            val np = needle.asJsonPrimitive
            val hp = hay.asJsonPrimitive
            if (np.isBoolean && hp.isBoolean) return np.asBoolean == hp.asBoolean
            if (np.isNumber && hp.isNumber) return abs(np.asDouble - hp.asDouble) < 1e-6
            return if (caseSensitive) hp.asString == np.asString else hp.asString.equals(np.asString, ignoreCase = true)
        }
        return false
    }

    /** Returns true when a rule may require JSON parsing or KV/JSONPath lookup. */
    fun needsJsonParsing(pattern: String, mode: String): Boolean {
        val clean = pattern.trim()
        if (clean.isEmpty() || mode == "regex" || mode == "exact") return false
        if (mode == "json") return true
        val c0 = clean[0]
        if (c0 == '{' || c0 == '[' || c0 == '$') return true
        if (JSON_KV_START_RX.matcher(clean).find()) return true
        return parseKvCond(clean) != null
    }

    private fun getCachedKvPattern(path: String, caseSensitive: Boolean): Pattern {
        val key = (if (caseSensitive) "1:" else "0:") + path
        val cached = kvRegexCache[key]
        if (cached != null) return cached
        if (kvRegexCache.size > 96) kvRegexCache.clear()
        val compiled = Pattern.compile(
            "\\b${Pattern.quote(path)}\\b\\s*(?:==|=|:)\\s*\"?([^\",\\s}\\]]+)\"?",
            if (caseSensitive) 0 else Pattern.CASE_INSENSITIVE,
        )
        kvRegexCache[key] = compiled
        return compiled
    }

    /** Unified TriggerTap matcher supporting \x1e SignalR frames, JSON subset, KV, JSONPath, regex, exact, contains. */
    fun matchesRule(
        pattern: String,
        mode: String,
        caseSensitive: Boolean,
        rawText: String,
        lowerText: String,
        compiledRegex: Pattern?,
        preParsedJson: List<JsonElement>? = null,
    ): Boolean {
        val clean = pattern.trim()
        if (clean.isEmpty()) return false

        if (rawText.contains('\u001e')) {
            for (part in rawText.split('\u001e')) {
                val pt = part.trim()
                if (pt.isNotEmpty() && matchesRule(clean, mode, caseSensitive, pt, pt.lowercase(Locale.ROOT), compiledRegex)) {
                    return true
                }
            }
            return false
        }

        if (mode == "regex") {
            return compiledRegex?.matcher(rawText)?.find() == true
        }

        val needle = if (caseSensitive) clean else clean.lowercase(Locale.ROOT)
        val hs = if (caseSensitive) rawText else lowerText
        val unescapedHs = if (hs.contains("\\\"")) hs.replace("\\\"", "\"") else ""

        if (mode == "exact") {
            val trimRaw = rawText.trim()
            if (trimRaw == clean || hs.trim() == needle) return true
            val unquoted = needle.trim('"', '\'')
            if (unquoted.isNotEmpty() && hs.trim() == unquoted) return true
            return TOKEN_SPLIT_RX.split(hs).any { it == needle }
        }

        val isJsonOrKv = mode == "json" ||
            clean.startsWith("{") ||
            clean.startsWith("[") ||
            clean.startsWith("$.") ||
            clean.startsWith("$..") ||
            clean.startsWith("$[") ||
            JSON_KV_START_RX.matcher(clean).find()

        // Ultra-fast path for plain contains rules: skip JSON parsing & KV regex entirely!
        val kv = if (isJsonOrKv || clean.contains('=') || clean.contains('<') || clean.contains('>')) {
            parseKvCond(clean)
        } else null

        if (isJsonOrKv || kv != null) {
            val jsonObjs = preParsedJson ?: if (rawText.contains('{') || rawText.contains('[')) {
                extractAllJsonObjects(rawText, 3)
            } else emptyList()

            // JSONPath ($.foo.bar or $..foo)
            if (clean.startsWith("$.") || clean.startsWith("$..") || clean.startsWith("$[")) {
                val isDeep = clean.startsWith("$..")
                val key = clean.removePrefix("$..").substringBefore('.').substringBefore('[')
                for (jo in jsonObjs) {
                    if (isDeep && key.isNotEmpty() && findKeyDeep(jo, key, caseSensitive) != null) return true
                    if (!isDeep && lookupJsonPath(jo, clean, caseSensitive) != null) return true
                }
                return false
            }

            // KV comparison (e.g. state=3, mult>=2.0)
            if (kv != null) {
                for (jo in jsonObjs) {
                    val v = lookupJsonPath(jo, kv.path, caseSensitive) ?: findKeyDeep(jo, kv.path, caseSensitive)
                    if (v != null && evalKvComparison(v, kv.op, kv.expectedRaw, caseSensitive)) return true
                }
                val eqVal = getCachedKvPattern(kv.path, caseSensitive).matcher(rawText)
                if (eqVal.find()) {
                    val found = eqVal.group(1).orEmpty()
                    if (evalKvComparison(JsonPrimitive(found), kv.op, kv.expectedRaw, caseSensitive)) return true
                }
            }

            // Deep JSON subset matching (e.g. {"event":"crash"} or "event":"crash")
            if (isJsonOrKv) {
                val tagJson = parseTagJson(clean)
                if (tagJson != null && jsonObjs.isNotEmpty()) {
                    for (jo in jsonObjs) {
                        if (jsonValuesMatch(jo, tagJson, caseSensitive)) return true
                    }
                    if (mode == "json") return false
                }
            }
        }

        // Fast substring, unescaped quotes, and whitespace-compact matching
        if (hs.contains(needle)) return true
        if (unescapedHs.isNotEmpty() && unescapedHs.contains(needle)) return true
        val unquoted = needle.trim('"', '\'')
        if (unquoted.length >= 2 && (hs.contains(unquoted) || (unescapedHs.isNotEmpty() && unescapedHs.contains(unquoted)))) {
            return true
        }
        val compactNeedle = needle.replace(Regex("\\s+"), "")
        if (compactNeedle.length >= 3 && hs.length <= 24_000 && hs.replace(Regex("\\s+"), "").contains(compactNeedle)) return true
        return false
    }

    /** Generates a matching synthetic payload for Match Test across contains/exact/regex/json/KV/JSONPath. */
    fun buildSyntheticMatchPayload(pattern: String, mode: String): String {
        val p = pattern.trim()
        return when {
            mode == "regex" -> p.replace("\\b", "").replace("^", "").replace("$", "")
            mode == "exact" -> p
            mode == "json" || p.startsWith("{") || JSON_KV_START_RX.matcher(p).find() -> when {
                (p.startsWith("{") && p.endsWith("}")) || (p.startsWith("[") && p.endsWith("]")) -> p
                JSON_KV_START_RX.matcher(p).find() -> "{$p}"
                p.startsWith("$.") -> {
                    val key = p.replace(Regex("^\\$\\.+"), "").substringBefore('.').ifEmpty { "test" }
                    "{\"$key\":1}"
                }
                else -> {
                    val kv = parseKvCond(p)
                    if (kv != null) {
                        val vr = kv.expectedRaw.trim('"', '\'')
                        val num = vr.toDoubleOrNull()
                        when {
                            vr.equals("true", true) || vr.equals("false", true) -> "{\"${kv.path}\":${vr.lowercase(Locale.ROOT)}}"
                            num != null -> "{\"${kv.path}\":$vr}"
                            else -> "{\"${kv.path}\":\"$vr\"}"
                        }
                    } else p
                }
            }
            else -> "MATCH_TEST $p"
        }
    }

    // ==================== CLASSIFIERS ====================

    fun isPureMultiplierTagText(tag: String): Boolean = PURE_MULT_RX.matcher(tag).matches()

    fun isCrashLikeTagText(str: String): Boolean = CRASH_TAG_RX.matcher(str).find()

    fun isPostCrashTagPattern(rawTags: String): Boolean = POST_CRASH_RX.matcher(rawTags).find()

    fun isWaitingOrBetPhaseTag(tag: String): Boolean = WAITING_TAG_RX.matcher(tag).find()

    fun isNetNoiseAssetUrl(url: String): Boolean = NOISE_URL_RX.matcher(url).find()

    fun isAnalyticsOrNoiseTag(tag: String): Boolean {
        val t = tag.trim()
        if (t.length < 3) return true
        return NOISE_TAG_RX.matcher(t).matches() || isNetNoiseAssetUrl(t)
    }

    fun isMultiplierOrVolatileKey(key: String): Boolean = VOLATILE_KEY_RX.matcher(key).find()

    fun extractCrashMultiplierFromPacket(rawText: String): Double {
        if (rawText.isEmpty()) return 0.0
        val m = CRASH_MULT_RX.matcher(rawText)
        while (m.find()) {
            val v = m.group(1)?.toDoubleOrNull() ?: continue
            if (v in 1.0..100000.0) return v
        }
        return 0.0
    }

    // ==================== EXCHANGE HELPERS ====================

    fun hostOf(ex: ProxyExchange): String =
        runCatching { URI(ex.target).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: ex.target.substringBefore('/')

    fun pathOf(ex: ProxyExchange): String =
        runCatching {
            val u = URI(ex.target)
            (u.rawPath ?: "/").ifEmpty { "/" } + (u.rawQuery?.let { "?$it" } ?: "")
        }.getOrNull() ?: "/"

    fun isBinaryExchange(ex: ProxyExchange): Boolean {
        val m = ex.responseMime.lowercase(Locale.ROOT)
        return m.startsWith("image/") || m.startsWith("audio/") || m.startsWith("video/") || m.startsWith("font/") || m.contains("wasm")
    }

    fun bodyTextOf(ex: ProxyExchange, maxBytes: Int = 4096): String {
        val binary = isBinaryExchange(ex)
        val bodyPart = if (!binary && ex.responseBody.isNotEmpty()) {
            String(ex.responseBody, 0, min(ex.responseBody.size, maxBytes), StandardCharsets.UTF_8)
        } else ""
        val streamPart = if (ex.streamLog.isNotEmpty()) {
            val len = ex.streamLog.length
            if (len > maxBytes) ex.streamLog.substring(len - maxBytes) else ex.streamLog
        } else ""
        return when {
            bodyPart.isNotEmpty() && streamPart.isNotEmpty() -> "$bodyPart\n$streamPart"
            streamPart.isNotEmpty() -> streamPart
            else -> bodyPart
        }
    }

    fun classifyCategory(ex: ProxyExchange): NetAssetCategory {
        val p = pathOf(ex).substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        val mime = ex.responseMime.lowercase(Locale.ROOT)
        val proto = ex.protocol.lowercase(Locale.ROOT)
        if (ex.streamLog.isNotEmpty() || proto.contains("ws") || ex.target.startsWith("ws://") || ex.target.startsWith("wss://") || p.contains("socket") || mime.contains("event-stream")) {
            return NetAssetCategory.WS
        }
        if (p.endsWith(".wasm") || mime.contains("wasm")) return NetAssetCategory.WASM
        if (mime.contains("javascript") || p.endsWith(".js") || p.endsWith(".mjs") || p.endsWith(".cjs")) return NetAssetCategory.JS
        if (mime.contains("css") || p.endsWith(".css")) return NetAssetCategory.CSS
        if (mime.contains("font") || p.endsWith(".woff") || p.endsWith(".woff2") || p.endsWith(".ttf") || p.endsWith(".otf")) return NetAssetCategory.FONT
        if (mime.contains("image") || mime.contains("audio") || mime.contains("video")) return NetAssetCategory.MEDIA
        if (mime.contains("html") || p.endsWith(".html") || p.endsWith(".htm") || p.endsWith(".php")) return NetAssetCategory.DOC
        return NetAssetCategory.FETCH_XHR
    }

    private fun cleanPathParts(path: String): Pair<String, String> {
        val noQ = path.substringBefore('?').substringBefore('#')
        val segs = noQ.split('/').filter { it.isNotEmpty() }
        val fileName = (if (segs.isNotEmpty()) segs.last() else "/").take(64)
        val cleanPath = when {
            segs.size >= 2 -> "/${segs.takeLast(2).joinToString("/")}"
            segs.size == 1 -> "/${segs[0]}"
            else -> "/"
        }.take(96)
        return fileName to cleanPath
    }

    private fun parseTimeMs(timeStr: String, fallbackIdx: Long): Long {
        val m = TIME_HMS_RX.matcher(timeStr)
        if (m.find()) {
            val h = m.group(1)?.toLongOrNull() ?: 0L
            val minV = m.group(2)?.toLongOrNull() ?: 0L
            val sec = m.group(3)?.toLongOrNull() ?: 0L
            val ms = m.group(4)?.padEnd(3, '0')?.toLongOrNull() ?: 0L
            return ((h * 3600L + minV * 60L + sec) * 1000L) + ms
        }
        return fallbackIdx * 250L
    }

    // ==================== TAG DISCOVERY (FULL-WS / JSON-SMS / XML / API-SIG) ====================

    private fun extractSemanticTags(rawText: String): List<SemanticTag> {
        val out = ArrayList<SemanticTag>()
        val seen = HashSet<String>()
        fun push(tag: String, cat: String) {
            val clean = tag.trim()
            if (clean.length !in 2..118 || !seen.add(clean)) return
            if (isPureMultiplierTagText(clean) || isAnalyticsOrNoiseTag(clean)) return
            out.add(SemanticTag(clean, cat))
        }

        if (isHeartbeatPacket(rawText)) return out

        val jsonObjs = extractAllJsonObjects(rawText, 4)
        if (jsonObjs.isEmpty()) {
            val t = rawText.trim()
            if (t.startsWith("<") && t.length >= 4 && !t.startsWith("<!DOCTYPE") && !t.startsWith("<html")) {
                val xm = XML_HEAD_RX.matcher(t)
                if (xm.find()) {
                    val tagName = xm.group(1).orEmpty()
                    if (tagName.isNotEmpty() && !isPureMultiplierTagText(tagName)) push("<$tagName", "XML")
                    val am = XML_ATTR_RX.matcher(xm.group(2).orEmpty())
                    var cnt = 0
                    while (am.find() && cnt < 5) {
                        val k = am.group(1).orEmpty()
                        val v = am.group(2).orEmpty().trim()
                        if (v.isNotEmpty() && !isMultiplierOrVolatileKey(k) && !isPureMultiplierTagText(v)) {
                            push("$k=\"$v\"", "STATE")
                            cnt++
                        }
                    }
                }
            }
            return out
        }

        for (root in jsonObjs) {
            if (out.size >= 16) break
            // 1) Individual JSON semantic tags
            fun walk(node: JsonElement, depth: Int) {
                if (depth > 5 || out.size >= 14) return
                if (node.isJsonArray) {
                    val arr = node.asJsonArray
                    if (depth == 0 && arr.size() > 0 && arr.get(0).isJsonPrimitive && arr.get(0).asJsonPrimitive.isString) {
                        val s0 = arr.get(0).asString.trim()
                        if (s0.length in 2..48 && !isPureMultiplierTagText(s0)) push("\"$s0\"", "EVENT")
                    }
                    for (i in 0 until min(arr.size(), 5)) walk(arr.get(i), depth + 1)
                    return
                }
                if (!node.isJsonObject) return
                val obj = node.asJsonObject
                var count = 0
                for (k in obj.keySet()) {
                    if (count++ >= 32 || out.size >= 14) break
                    val lk = k.lowercase(Locale.ROOT)
                    if (lk in SKIP_CONTAINER_KEYS || isMultiplierOrVolatileKey(k)) continue
                    val v = obj.get(k)
                    if (v.isJsonPrimitive) {
                        val p = v.asJsonPrimitive
                        when {
                            p.isString -> {
                                val sv = p.asString.trim()
                                if (sv.isNotEmpty() && sv.length <= 42 && !isPureMultiplierTagText(sv) && (lk in SEMANTIC_SIG_KEYS || EVENT_VAL_RX.matcher(sv).matches())) {
                                    push("\"$k\":\"$sv\"", if (lk in SEMANTIC_SIG_KEYS) "JSON-SMS" else "FIELD")
                                }
                            }
                            p.isBoolean -> push("\"$k\":${p.asBoolean}", "FLAG")
                            p.isNumber -> {
                                val d = p.asDouble
                                if (d == floor(d) && d in -10.0..999.0 && (lk in SEMANTIC_SIG_KEYS || lk in FLAG_KEYS)) {
                                    push("\"$k\":${d.toInt()}", "STATE")
                                }
                            }
                        }
                    } else if (v.isJsonObject || v.isJsonArray) {
                        walk(v, depth + 1)
                    }
                }
            }
            walk(root, 0)

            // 2) Compound FULL-WS signature (up to 3 non-volatile semantic pairs)
            val comp = JsonObject()
            fun collectCompound(node: JsonElement, depth: Int) {
                if (depth > 4 || comp.size() >= 3) return
                if (node.isJsonArray) {
                    val arr = node.asJsonArray
                    for (i in 0 until min(arr.size(), 4)) {
                        if (comp.size() >= 3) break
                        collectCompound(arr.get(i), depth + 1)
                    }
                    return
                }
                if (!node.isJsonObject) return
                val obj = node.asJsonObject
                for (k in obj.keySet()) {
                    if (comp.size() >= 3) break
                    val lk = k.lowercase(Locale.ROOT)
                    if (lk in SKIP_CONTAINER_KEYS || isMultiplierOrVolatileKey(k) || lk in WRAPPER_KEYS) continue
                    val v = obj.get(k)
                    if (v.isJsonPrimitive) {
                        val p = v.asJsonPrimitive
                        val add = p.isBoolean ||
                            (p.isNumber && p.asDouble == floor(p.asDouble) && p.asDouble in -10.0..999.0 && (lk in SEMANTIC_SIG_KEYS || lk in FLAG_KEYS)) ||
                            (p.isString && p.asString.trim().length in 1..28 && !isPureMultiplierTagText(p.asString.trim()) && !p.asString.trim().startsWith("http"))
                        if (add && !comp.has(k)) comp.add(k, if (p.isString) JsonPrimitive(p.asString.trim()) else p)
                    }
                }
                for (k in obj.keySet()) {
                    if (comp.size() >= 3) break
                    if (k.lowercase(Locale.ROOT) !in SKIP_CONTAINER_KEYS && !isMultiplierOrVolatileKey(k)) {
                        val v = obj.get(k)
                        if (v.isJsonObject || v.isJsonArray) collectCompound(v, depth + 1)
                    }
                }
            }
            collectCompound(root, 0)
            if (comp.size() >= 2) {
                val str = comp.toString()
                if (str.length <= 115) push(str, "FULL-WS")
            }
        }
        return out
    }

    /** TriggerTap discoverNonMultiplierTags-style scanner across recent HTTP, WebSocket streamLog, JSON & XML. */
    fun discoverLiveTags(exchanges: List<ProxyExchange>): List<DiscoveredLiveTag> {
        val ordered = exchanges
            .asSequence()
            .filter { !isNetNoiseAssetUrl(it.target) && !isBinaryExchange(it) }
            .sortedBy { it.id }
            .toList()
            .let { if (it.size > 60) it.takeLast(60) else it }
        if (ordered.isEmpty()) return emptyList()

        val roundById = HashMap<Long, Int>()
        val roundEndMs = HashMap<Int, Long>()
        var curRound = 0
        var lastMs = -1L
        ordered.forEachIndexed { idx, ex ->
            val tMs = parseTimeMs(ex.time, idx.toLong())
            if (lastMs >= 0L && tMs - lastMs >= 5000L) {
                roundEndMs[curRound] = lastMs
                curRound++
            }
            roundById[ex.id] = curRound
            roundEndMs[curRound] = tMs
            lastMs = tMs
            val body = bodyTextOf(ex, 800)
            if (isCrashLikeTagText("${pathOf(ex)}\n$body")) {
                roundEndMs[curRound] = tMs
                curRound++
                lastMs = -1L
            }
        }
        val totalRounds = max(1, roundById.values.toSet().size)

        class Acc(var cat: String, var hits: Int = 0, val perRound: HashMap<Int, Int> = HashMap(), var lastDelta: Long? = null, val sample: String)
        val map = LinkedHashMap<String, Acc>()

        fun record(tag: String, cat: String, rIdx: Int, deltaMs: Long, sample: String) {
            val clean = tag.trim()
            if (clean.length !in 3..118 || isPureMultiplierTagText(clean) || isAnalyticsOrNoiseTag(clean)) return
            val existing = map[clean]
            if (existing == null) {
                map[clean] = Acc(cat, 1, hashMapOf(rIdx to 1), deltaMs, sample.take(120))
            } else {
                if ((CAT_PRIORITY[cat] ?: 0) > (CAT_PRIORITY[existing.cat] ?: 0)) existing.cat = cat
                existing.hits++
                existing.perRound[rIdx] = (existing.perRound[rIdx] ?: 0) + 1
                existing.lastDelta = deltaMs
            }
        }

        ordered.forEachIndexed { idx, ex ->
            val rIdx = roundById[ex.id] ?: 0
            val tMs = parseTimeMs(ex.time, idx.toLong())
            val endMs = roundEndMs[rIdx] ?: tMs
            val deltaMs = max(0L, endMs - tMs)

            val (_, cleanPath) = cleanPathParts(pathOf(ex))
            if (cleanPath != "/" && !cleanPath.endsWith(".js") && !cleanPath.endsWith(".css") && !cleanPath.endsWith(".png") && !cleanPath.endsWith(".jpg") && !cleanPath.endsWith(".svg")) {
                record(cleanPath, "API-SIG", rIdx, deltaMs, "${ex.method} ${pathOf(ex)}")
            }

            // Inspect bounded response body AND unique recent lines of live streamLog (WS/SSE frames)
            val chunks = LinkedHashSet<String>()
            if (ex.responseBody.isNotEmpty()) {
                chunks.add(String(ex.responseBody, 0, min(ex.responseBody.size, 4096), StandardCharsets.UTF_8))
            }
            if (ex.streamLog.isNotEmpty()) {
                val tail = if (ex.streamLog.length > 6_000) ex.streamLog.substring(ex.streamLog.length - 6_000) else ex.streamLog
                tail.split('\n', '\u001e').takeLast(12).forEach { ln ->
                    val tr = ln.trim()
                    if (tr.isNotEmpty() && tr.length <= 4000) chunks.add(tr)
                }
            }

            for (chunk in chunks) {
                if (isHeartbeatPacket(chunk)) continue
                val sigs = extractSemanticTags(chunk)
                if (sigs.isNotEmpty()) {
                    for (s in sigs) record(s.tag, s.cat, rIdx, deltaMs, chunk)
                } else if (chunk.length in 3..72 && chunk.any { it.isLetter() } && !isWaitingOrBetPhaseTag(chunk)) {
                    record(chunk, "TEXT", rIdx, deltaMs, chunk)
                }
            }
        }

        return map.entries.map { (tag, acc) ->
            val roundsHit = acc.perRound.size
            val maxTick = acc.perRound.values.maxOrNull() ?: 0
            val once = roundsHit >= 1 && maxTick == 1
            val isPost = isCrashLikeTagText(tag)
            val isJson = acc.cat in setOf("FULL-WS", "JSON-SMS", "STATE", "FLAG", "FIELD") || tag.startsWith("{")
            val basePri = CAT_PRIORITY[acc.cat] ?: 45
            val score = (basePri * 0.65 + (if (once) 18 else 0) + min(16.0, (roundsHit.toDouble() / totalRounds) * 16.0) - (if (isPost) 20 else 0))
                .roundToInt().coerceIn(5, 99)
            DiscoveredLiveTag(
                tag = tag,
                cat = acc.cat,
                mode = if (isJson) "json" else "contains",
                hits = acc.hits,
                roundsHit = roundsHit,
                totalRounds = totalRounds,
                oncePerRound = once,
                isPostCrash = isPost,
                lastDeltaMs = acc.lastDelta,
                score = score,
                sample = acc.sample,
            )
        }.sortedWith(
            compareBy<DiscoveredLiveTag> { it.isPostCrash }
                .thenByDescending { it.oncePerRound }
                .thenByDescending { it.score }
                .thenByDescending { it.roundsHit }
        ).take(40)
    }

    // ==================== STATS, SEQUENCE, DEEP SCAN, DIST, HIST, UCMIE ====================

    fun computeRobustHistStats(arr: List<Long>): RobustHistStats {
        if (arr.isEmpty()) return RobustHistStats(0L, 0L, 0L, 0L, 0L)
        val sorted = arr.sorted()
        val n = sorted.size
        val med = if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) / 2L
        val mean = (sorted.sum().toDouble() / n).toLong()
        val p10 = sorted[((n - 1) * 0.1).roundToInt().coerceIn(0, n - 1)]
        val p90 = sorted[((n - 1) * 0.9).roundToInt().coerceIn(0, n - 1)]
        val absDevs = sorted.map { abs(it - med) }.sorted()
        val mad = absDevs[n / 2]
        val jitter = (mad * 1.4826).roundToInt().toLong()
        return RobustHistStats(med, mean, jitter, p10, p90)
    }

    fun computeHistConfidence(samples: Int, jitterMs: Long): Int {
        if (samples <= 0) return 0
        val sampleFactor = min(1.0, samples / 5.0)
        val jitterPenalty = min(0.65, jitterMs / 1600.0)
        return ((45.0 + sampleFactor * 50.0) * (1.0 - jitterPenalty)).roundToInt().coerceIn(5, 98)
    }

    fun extractAllCrashMultipliers(exchanges: List<ProxyExchange>): List<Double> {
        val out = ArrayList<Double>()
        val recent = exchanges
            .asSequence()
            .filter { !isNetNoiseAssetUrl(it.target) && !isBinaryExchange(it) }
            .sortedBy { it.id }
            .toList()
            .let { if (it.size > 120) it.takeLast(120) else it }
        for (ex in recent) {
            val txt = bodyTextOf(ex, 3000)
            if (txt.isEmpty()) continue
            val low = txt.lowercase(Locale.ROOT)
            if (!low.contains("crash") && !low.contains("mult") && !low.contains("coef") && !low.contains("bust") && !low.contains("final") && !low.contains("stop")) {
                continue
            }
            val m = extractCrashMultiplierFromPacket(txt)
            if (m in 1.0..100000.0) out.add((m * 100.0).roundToInt() / 100.0)
        }
        return out
    }

    fun computeCrashRangeDistribution(multipliers: List<Double>): CrashRangeDistStats {
        val vals = multipliers.filter { it >= 1.0 }
        val total = vals.size
        val b0 = intArrayOf(0, 0, 0, 0, 0)
        val labels = listOf("1.00–1.49x", "1.50–1.99x", "2.00–4.99x", "5.00–9.99x", "10.00x+")
        val mins = listOf(1.0, 1.5, 2.0, 5.0, 10.0)
        val maxs = listOf(1.5, 2.0, 5.0, 10.0, Double.POSITIVE_INFINITY)
        val colors = listOf(0xFFFB7185.toInt(), 0xFFFBBF24.toInt(), 0xFF38BDF8.toInt(), 0xFFA78BFA.toInt(), 0xFF34D399.toInt())

        if (total == 0) {
            return CrashRangeDistStats(0, "0.00", "0.00", 0, labels.indices.map {
                CrashRangeBucket(labels[it], mins[it], maxs[it], 0, 0, colors[it])
            })
        }
        var sum = 0.0
        var above2 = 0
        for (v in vals) {
            sum += v
            if (v >= 2.0) above2++
            when {
                v < 1.5 -> b0[0]++
                v < 2.0 -> b0[1]++
                v < 5.0 -> b0[2]++
                v < 10.0 -> b0[3]++
                else -> b0[4]++
            }
        }
        val sorted = vals.sorted()
        val med = if (sorted.size % 2 == 1) sorted[sorted.size / 2] else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) * 0.5
        return CrashRangeDistStats(
            total = total,
            avg = "%.2f".format(Locale.ROOT, sum / total),
            median = "%.2f".format(Locale.ROOT, med),
            above2xPct = ((above2.toDouble() / total) * 100.0).roundToInt(),
            buckets = labels.indices.map {
                CrashRangeBucket(labels[it], mins[it], maxs[it], b0[it], ((b0[it].toDouble() / total) * 100.0).roundToInt(), colors[it])
            },
        )
    }

    fun buildPreCrashSequenceReport(exchanges: List<ProxyExchange>, lookbackMs: Long = 3500L): PreCrashSequenceReport {
        val catCounts = HashMap<NetAssetCategory, Int>()
        NetAssetCategory.entries.forEach { catCounts[it] = 0 }

        class Enriched(
            val ex: ProxyExchange,
            val tsMs: Long,
            val netCat: NetAssetCategory,
            val fileName: String,
            val cleanPath: String,
            val tagHint: String,
            val crashMult: Double,
            val isCrash: Boolean,
        )

        val ordered = exchanges
            .asSequence()
            .filter { !isNetNoiseAssetUrl(it.target) }
            .sortedBy { it.id }
            .toList()
            .let { if (it.size > 100) it.takeLast(100) else it }
        val enriched = ordered.mapIndexed { idx, ex ->
            val cat = classifyCategory(ex)
            catCounts[cat] = (catCounts[cat] ?: 0) + 1
            val (fn, cp) = cleanPathParts(pathOf(ex))
            val body = bodyTextOf(ex, 2048)
            val sigs = if (body.isNotEmpty() && !isBinaryExchange(ex)) extractSemanticTags(body) else emptyList()
            val hint = sigs.firstOrNull()?.tag ?: cp
            val cm = if (body.isNotEmpty()) extractCrashMultiplierFromPacket(body) else 0.0
            val isCrash = cm >= 1.0 || isCrashLikeTagText("${pathOf(ex)}\n${body.take(800)}")
            Enriched(ex, parseTimeMs(ex.time, idx.toLong()), cat, fn, cp, hint, cm, isCrash)
        }

        val sequences = ArrayList<PreCrashSequence>()
        class CorrAcc(val netCat: NetAssetCategory, val fileName: String, val cleanPath: String, val tag: String, var hits: Int = 0, val deltas: ArrayList<Long> = ArrayList())
        val corrMap = LinkedHashMap<String, CorrAcc>()
        val chainMap = LinkedHashMap<String, ArrayList<Long>>()

        enriched.forEachIndexed { idx, entry ->
            if (!entry.isCrash) return@forEachIndexed
            val items = ArrayList<PreCrashSequenceItem>()
            for (j in max(0, idx - 60) until idx) {
                val prev = enriched[j]
                val delta = max(0L, entry.tsMs - prev.tsMs)
                if (delta <= lookbackMs) {
                    items.add(PreCrashSequenceItem(prev.netCat, prev.fileName, prev.cleanPath, prev.tagHint, delta, prev.ex.time))
                }
            }
            if (items.isEmpty()) return@forEachIndexed
            sequences.add(0, PreCrashSequence("seq_${entry.ex.id}_${sequences.size + 1}", entry.ex.time, if (entry.crashMult >= 1.0) entry.crashMult else 0.0, items.takeLast(90)))

            val seen = HashSet<String>()
            val recent = ArrayList<PreCrashSequenceItem>()
            for (it in items) {
                if (it.deltaBeforeCrashMs > 5500L) continue
                val key = "${it.netCat.name}|${it.cleanPath.ifEmpty { it.fileName }}"
                if (!seen.add(key)) continue
                recent.add(it)
                val c = corrMap.getOrPut(key) { CorrAcc(it.netCat, it.fileName, it.cleanPath, it.tagHint.ifEmpty { it.cleanPath }) }
                c.hits++
                c.deltas.add(it.deltaBeforeCrashMs)
            }
            if (recent.size >= 2) {
                val ch = recent.takeLast(3).joinToString(" → ") { it.netCat.label } + " → CRASH"
                chainMap.getOrPut(ch) { ArrayList() }.add(recent.last().deltaBeforeCrashMs)
            }
        }

        val totalCrashes = max(1, sequences.size)
        val topAssets = corrMap.entries.map { (key, c) ->
            val avg = if (c.deltas.isEmpty()) 0L else (c.deltas.sum().toDouble() / c.deltas.size).roundToInt().toLong()
            val jit = if (c.deltas.size < 2) 0L else ((c.deltas.maxOrNull() ?: 0L) - (c.deltas.minOrNull() ?: 0L)) / 2L
            PreCrashAssetCorr(key, c.netCat, c.fileName, c.cleanPath, c.tag, c.hits, totalCrashes, min(100, (c.hits * 100) / totalCrashes), avg, jit)
        }.sortedWith(compareByDescending<PreCrashAssetCorr> { it.crashHits }.thenBy { it.jitterMs }.thenBy { it.avgDeltaMs }).take(8)

        val chains = chainMap.entries.filter { it.value.size >= 2 }.map { (ch, deltas) ->
            PreCrashChain(ch, deltas.size, (deltas.sum().toDouble() / deltas.size).roundToInt().toLong())
        }.sortedByDescending { it.count }.take(4)

        return PreCrashSequenceReport(sequences.take(24), topAssets, chains, catCounts)
    }

    fun runDeepMultiSourceScan(exchanges: List<ProxyExchange>, seqReport: PreCrashSequenceReport): List<MultiSourceTagCandidate> {
        class Agg(val sources: HashSet<String> = HashSet(), var score: Int = 0, var crashHits: Int = 0, val deltas: ArrayList<Long> = ArrayList())
        val agg = LinkedHashMap<String, Agg>()
        val totalCrashes = max(1, seqReport.sequences.size)

        fun add(tag: String, src: String, weight: Int, hits: Int = 0, delta: Long? = null) {
            val t = tag.trim()
            if (t.length !in 3..118 || isPureMultiplierTagText(t) || isWaitingOrBetPhaseTag(t) || isAnalyticsOrNoiseTag(t)) return
            val a = agg.getOrPut(t) { Agg() }
            a.sources.add(src)
            a.score += weight
            if (hits > a.crashHits) a.crashHits = hits
            if (delta != null && delta >= 0L) a.deltas.add(delta)
        }

        for (cr in seqReport.topAssets) {
            val pct = cr.crashHits.toDouble() / totalCrashes
            add(cr.candidateTag, cr.netCat.label, (20 + pct * 45 + if (cr.crashHits >= 2) 15 else 0).roundToInt(), cr.crashHits, cr.avgDeltaMs)
        }
        for (ex in exchanges.take(50)) {
            if (isNetNoiseAssetUrl(ex.target) || isBinaryExchange(ex)) continue
            val cat = classifyCategory(ex)
            val (_, cp) = cleanPathParts(pathOf(ex))
            if (cp != "/") add(cp, cat.label, 8)
            val body = bodyTextOf(ex, 2048)
            if (body.isNotEmpty()) {
                for (s in extractSemanticTags(body).take(4)) {
                    add(s.tag, if (cat == NetAssetCategory.WS) "WS" else "Fetch/XHR", 16)
                }
            }
        }
        return agg.entries.map { (tag, a) ->
            val avg = if (a.deltas.isEmpty()) null else (a.deltas.sum().toDouble() / a.deltas.size).roundToInt().toLong()
            val hitPct = if (a.crashHits > 0) min(100, (a.crashHits * 100) / totalCrashes) else 0
            MultiSourceTagCandidate(tag, a.sources.toList(), min(100, a.score + if (a.sources.size >= 2) 14 else 0), a.crashHits, totalCrashes, hitPct, avg)
        }.sortedWith(compareByDescending<MultiSourceTagCandidate> { it.score }.thenByDescending { it.crashHits }).take(20)
    }

    fun computeHistoricalTagPredictions(seqReport: PreCrashSequenceReport, minSamples: Int = 1, minConf: Int = 10): List<HistTagPrediction> {
        val byTag = LinkedHashMap<String, ArrayList<Long>>()
        for (seq in seqReport.sequences) {
            val seen = HashSet<String>()
            for (it in seq.items) {
                if (it.tagHint.isEmpty() || !seen.add(it.tagHint) || isPureMultiplierTagText(it.tagHint)) continue
                byTag.getOrPut(it.tagHint) { ArrayList() }.add(it.deltaBeforeCrashMs)
            }
        }
        val out = ArrayList<HistTagPrediction>()
        for ((tag, deltas) in byTag) {
            if (deltas.size < minSamples) continue
            val st = computeRobustHistStats(deltas)
            val conf = computeHistConfidence(deltas.size, st.jitter)
            if (conf < minConf) continue
            out.add(HistTagPrediction(tag, deltas.size, conf, st.median, st.jitter, st.p10, st.p90, st.jitter >= 350L && deltas.size >= 3))
        }
        return out.sortedWith(compareByDescending<HistTagPrediction> { it.confidence }.thenByDescending { it.samples }.thenBy { it.jitterMs }).take(12)
    }

    fun suggestTagsForContent(rawContent: String, activePatterns: List<String>): List<ContentTagSuggestion> {
        val text = rawContent.trim()
        if (text.isEmpty()) return emptyList()
        val activeSet = activePatterns.map { it.trim().lowercase(Locale.ROOT) }.toSet()
        val out = ArrayList<ContentTagSuggestion>()
        val seen = HashSet<String>()
        fun push(tag: String, score: Int, reason: String) {
            val c = tag.trim()
            if (c.length !in 3..120 || !seen.add(c) || isPureMultiplierTagText(c) || isAnalyticsOrNoiseTag(c)) return
            out.add(ContentTagSuggestion(c, score.coerceIn(10, 99), reason, c.lowercase(Locale.ROOT) in activeSet))
        }
        for (s in extractSemanticTags(text)) push(s.tag, if (s.cat == "FULL-WS") 92 else if (s.cat == "JSON-SMS") 80 else 64, s.cat)
        if (out.isEmpty()) {
            val first = text.split('\n').map { it.trim() }.firstOrNull { it.length in 3..96 && !isPureMultiplierTagText(it) }
            if (first != null) push(first, 55, "TEXT")
        }
        return out.sortedByDescending { it.score }.take(6)
    }

    private fun calcEma(arr: List<Double>, period: Int): Double {
        if (arr.isEmpty()) return 0.0
        val k = 2.0 / (period + 1)
        var v = arr[0]
        for (i in 1 until arr.size) v = arr[i] * k + v * (1.0 - k)
        return (v * 100.0).roundToInt() / 100.0
    }

    private fun calcRsi(arr: List<Double>, period: Int): Double {
        if (arr.size < period + 1) return 50.0
        var g = 0.0
        var l = 0.0
        val s = min(period, arr.size - 1)
        for (i in arr.size - s until arr.size) {
            val d = arr[i] - arr[i - 1]
            if (d >= 0) g += d else l += abs(d)
        }
        if (l < 1e-6) return if (g > 0) 100.0 else 50.0
        return ((100.0 - 100.0 / (1.0 + (g / s) / (l / s))) * 10.0).roundToInt() / 10.0
    }

    private fun calcChiSquare(mults: List<Double>): Pair<Double, Boolean> {
        val n = mults.size
        if (n < 12) return 0.0 to false
        val obs = IntArray(4)
        for (m in mults) {
            when {
                m < 1.5 -> obs[0]++
                m < 2.0 -> obs[1]++
                m < 5.0 -> obs[2]++
                else -> obs[3]++
            }
        }
        val expR = doubleArrayOf(0.34, 0.17, 0.30, 0.19)
        var chi2 = 0.0
        for (k in 0..3) {
            val e = max(1.0, n * expR[k])
            chi2 += ((obs[k] - e) * (obs[k] - e)) / e
        }
        return ((chi2 * 100.0).roundToInt() / 100.0) to (chi2 < 7.815)
    }

    private fun calcRunsTest(mults: List<Double>): Pair<Double, Boolean> {
        val n = mults.size
        if (n < 12) return 0.0 to false
        var n1 = 0
        var n2 = 0
        var runs = 0
        var prev: Boolean? = null
        for (m in mults) {
            val hi = m >= 2.0
            if (hi) n1++ else n2++
            if (prev == null || prev != hi) {
                runs++
                prev = hi
            }
        }
        if (n1 == 0 || n2 == 0) return 3.0 to false
        val expR = (2.0 * n1 * n2) / n + 1.0
        val sd = sqrt(max(0.0001, (2.0 * n1 * n2 * (2.0 * n1 * n2 - n)) / (n.toDouble() * n * max(1, n - 1))))
        val z = (runs - expR) / sd
        return ((z * 100.0).roundToInt() / 100.0) to (abs(z) <= 1.96)
    }

    fun evaluateUcmieSnapshot(
        exchanges: List<ProxyExchange>,
        multipliers: List<Double>,
        disabledIds: Set<Int> = emptySet(),
        strongThreshold: Int = 70,
    ): UcmieSnapshot {
        val n = multipliers.size
        val rec30 = multipliers.takeLast(30)
        val wRate = if (rec30.isEmpty()) 0.0 else rec30.count { it >= 2.0 }.toDouble() / rec30.size
        val (chi2, chiPassed) = calcChiSquare(multipliers.takeLast(500))
        val (runsZ, runsPassed) = calcRunsTest(multipliers.takeLast(500))
        val ema5 = calcEma(multipliers.takeLast(200), 5)
        val ema13 = calcEma(multipliers.takeLast(200), 13)
        val rsi7 = calcRsi(multipliers.takeLast(200), 7)
        val sorted80 = multipliers.takeLast(80).sorted()
        val support = if (sorted80.isEmpty()) 1.1 else max(1.0, sorted80[(sorted80.size * 0.2).toInt()])
        val hasApi = exchanges.any { classifyCategory(it) == NetAssetCategory.FETCH_XHR }
        val hasWs = exchanges.any { classifyCategory(it) == NetAssetCategory.WS }

        val activeGroups = HashSet<String>()
        var activeCnt = 0
        val modules = UCMIE_DEFS.map { def ->
            if (def.id in disabledIds) {
                UcmieModuleOutput(def.id, def.code, def.group, false, 0)
            } else {
                activeCnt++
                val score = when (def.id) {
                    1 -> if (n < 10) 45 else (45 + wRate * 42).roundToInt().coerceIn(15, 92)
                    2 -> if (exchanges.isNotEmpty()) 92 else 55
                    5 -> if (n < 12) 40 else (40 + (if (chiPassed) 18 else 0) + (if (runsPassed) 18 else 0) + wRate * 20).roundToInt().coerceAtMost(90)
                    9 -> if (n < 10) 45 else (50 + if (ema5 >= ema13) 14 else -8).coerceAtMost(88)
                    18 -> if (hasApi) 72 else 42
                    19 -> if (hasWs) 75 else 40
                    else -> if (n < 10) 46 else (48 + wRate * 34).roundToInt().coerceAtMost(88)
                }
                if (score >= 60) activeGroups.add(def.group)
                UcmieModuleOutput(def.id, def.code, def.group, true, score)
            }
        }
        val avgScore = modules.filter { it.enabled }.map { it.score }.average().takeIf { !it.isNaN() } ?: 0.0
        val conf = (avgScore * if (n < 15) 0.72 else 1.0).roundToInt().coerceIn(10, 92)
        val signal = when {
            n < 10 -> "INSUFFICIENT DATA"
            conf >= strongThreshold && activeGroups.size >= 3 -> "STRONG"
            conf >= max(55, strongThreshold - 15) -> "MODERATE"
            conf >= 45 -> "WEAK"
            else -> "NO SIGNAL"
        }
        return UcmieSnapshot(
            signal = signal,
            confidence = conf,
            reliability = (50 + activeGroups.size * 7 + min(n, 60) * 0.35).roundToInt().coerceIn(20, 95),
            indepSources = activeGroups.size,
            activeModules = activeCnt,
            roundsCount = n,
            eventsCount = exchanges.size,
            ema5 = ema5,
            ema13 = ema13,
            rsi7 = rsi7,
            support = (support * 100.0).roundToInt() / 100.0,
            chi2 = chi2,
            chi2Passed = chiPassed,
            runsZ = runsZ,
            runsPassed = runsPassed,
            wilsonPct = (wRate * 1000.0).roundToInt() / 10.0,
            modules = modules,
        )
    }
}
