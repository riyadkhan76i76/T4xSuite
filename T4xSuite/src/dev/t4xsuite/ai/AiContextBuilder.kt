package dev.t4xsuite.ai

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

object AiContextBuilder {
    val DEFAULT_TRACKER_PATTERNS: Set<String> = setOf(
        "*.google-analytics.com", "*.googletagmanager.com", "*.app-measurement.com", "*.crashlytics.com",
        "firebaselogging-pa.googleapis.com", "*.googleadservices.com", "*.googlesyndication.com", "*.doubleclick.net",
        "adservice.google.com", "connect.facebook.net", "pixel.facebook.com", "an.facebook.com",
        "ep1.facebook.com", "ep2.facebook.com", "*.appsflyer.com", "*.branch.io", "*.mixpanel.com",
        "*.amplitude.com", "*.segment.io", "*.segment.com", "*.posthog.com", "*.clevertap-prod.com",
        "*.moengage.com", "*.clarity.ms", "*.hotjar.com", "*.hotjar.io", "*.uxcam.com",
        "*.datadoghq.com", "*.newrelic.com", "*.nr-data.net", "analytics.tiktok.com",
        "business-api.tiktok.com", "snap.licdn.com", "px.ads.linkedin.com", "bat.bing.com",
        "tr.snapchat.com", "analytics.twitter.com", "static.ads-twitter.com",
    )

    private val mentionPattern = Regex("(?:^|\\s)(@history(?:#([0-9]+))?|@repeater(?:#([1-8]))?|@proxy)(?![A-Za-z0-9_.#-])", RegexOption.IGNORE_CASE)
    private val secretHeaderNames = setOf("authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key", "x-auth-token")
    private val noiseHeaderNames = setOf(
        "accept-language", "accept-encoding", "upgrade-insecure-requests", "priority", "cache-control", "pragma",
        "etag", "if-none-match", "if-modified-since", "date", "age", "nel", "report-to", "cf-ray", "alt-svc",
    )
    private val binaryExtensions = setOf(
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".woff", ".woff2", ".ttf", ".otf", ".eot",
        ".mp4", ".webm", ".mp3", ".css", ".js.map", ".css.map",
    )

    fun parseMentions(prompt: String): List<ParsedMention> = mentionPattern.findAll(prompt).mapNotNull { match ->
        val raw = match.value.trimStart()
        if (match.groups[2] != null && match.groups[2]!!.value.toLongOrNull() == null) return@mapNotNull null
        when {
            raw.startsWith("@history", true) -> ParsedMention("history", match.groups[2]?.value?.toLongOrNull(), raw)
            raw.startsWith("@repeater", true) -> ParsedMention("repeater", match.groups[3]?.value?.toLongOrNull(), raw)
            else -> ParsedMention("proxy", null, raw)
        }
    }.toList()

    fun isJunkHistoryEntry(
        method: String,
        host: String,
        path: String,
        mime: String,
        smartJunkFilter: Boolean,
        trackerPatterns: Set<String> = DEFAULT_TRACKER_PATTERNS,
    ): Boolean {
        if (method.equals("CONNECT", ignoreCase = true)) return true
        if (!smartJunkFilter) return false
        if (method.equals("OPTIONS", ignoreCase = true)) return true

        val normalizedMime = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (normalizedMime.startsWith("image/") || normalizedMime.startsWith("font/") ||
            normalizedMime.startsWith("audio/") || normalizedMime.startsWith("video/") || normalizedMime == "text/css" ||
            normalizedMime.startsWith("application/font") || normalizedMime.startsWith("application/x-font") ||
            normalizedMime == "application/vnd.ms-fontobject" || normalizedMime.contains("sourcemap") ||
            normalizedMime == "application/source-map") return true

        val decodedPath = runCatching { URLDecoder.decode(path.substringBefore('?').substringBefore('#'), StandardCharsets.UTF_8.name()) }
            .getOrDefault(path.substringBefore('?').substringBefore('#')).lowercase(Locale.ROOT)
        if (binaryExtensions.any(decodedPath::endsWith)) return true

        val normalizedHost = normalizeHost(host)
        return trackerPatterns.any { pattern ->
            val candidate = pattern.trim().lowercase(Locale.ROOT)
            if (candidate.startsWith("*.")) normalizedHost.endsWith(candidate.drop(1))
            else normalizedHost == candidate
        }
    }

    private fun normalizeHost(host: String): String {
        val value = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (value.startsWith("[")) return value.substringBefore(']') + "]"
        return if (value.count { it == ':' } == 1) value.substringBefore(':') else value
    }

    fun formatCompactHistoryIndex(entries: List<HistorySummary>, maxLines: Int = 25): String {
        if (maxLines <= 0) return ""
        data class Group(var latest: HistorySummary, var count: Int)
        val groups = LinkedHashMap<List<Any>, Group>()
        for (entry in entries) {
            if (entry.method.equals("CONNECT", ignoreCase = true)) continue
            val key = listOf(entry.method.uppercase(Locale.ROOT), entry.host.lowercase(Locale.ROOT), entry.path, entry.status)
            val previous = groups[key]
            if (previous != null) {
                previous.count++
                if (entry.id > previous.latest.id) previous.latest = entry
            } else {
                if (groups.size < maxLines) groups[key] = Group(entry, 1)
            }
        }
        return groups.values.take(maxLines).joinToString("\n") { group ->
            val row = group.latest
            val path = row.path.ifBlank { "/" }.let { if (it.startsWith('/')) it else "/$it" }
            val mime = compactMime(row.mime)
            val repeat = if (group.count > 1) " (x${group.count})" else ""
            "#${row.id} | ${row.method.uppercase(Locale.ROOT)} | ${row.host}$path | ${row.status} | $mime | ${row.reqBytes.coerceAtLeast(0)}B/${row.respBytes.coerceAtLeast(0)}B$repeat"
        }
    }

    private fun compactMime(mime: String): String {
        val value = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (value.isBlank()) return "?"
        return when {
            "json" in value -> "json"
            "html" in value -> "html"
            "css" in value -> "css"
            "javascript" in value || value.endsWith("/js") -> "js"
            "xml" in value -> "xml"
            value.startsWith("text/plain") -> "text"
            else -> value.substringAfterLast('/').ifBlank { value }
        }
    }

    fun redactHeaders(rawHttp: String): String = transformHeaders(rawHttp) { name, line ->
        if (name.lowercase(Locale.ROOT) in secretHeaderNames) line.substringBefore(':') + ": [REDACTED]" else line
    }

    fun stripNoiseHeaders(rawHttp: String): String = transformHeaders(rawHttp) { name, line ->
        val lower = name.lowercase(Locale.ROOT)
        if (lower in noiseHeaderNames || lower.startsWith("sec-ch-ua") || lower.startsWith("sec-fetch-")) null else line
    }

    private fun transformHeaders(rawHttp: String, transform: (String, String) -> String?): String {
        val separator = when {
            rawHttp.contains("\r\n\r\n") -> "\r\n\r\n"
            rawHttp.contains("\n\n") -> "\n\n"
            else -> return rawHttp
        }
        val offset = rawHttp.indexOf(separator)
        val head = rawHttp.substring(0, offset)
        val body = rawHttp.substring(offset + separator.length)
        val lines = head.split("\r\n", "\n")
        var discardContinuation = false
        val retained = lines.mapIndexedNotNull { index, line ->
            if (index == 0) line
            else if (line.startsWith(' ') || line.startsWith('\t')) {
                if (discardContinuation) null else line
            }
            else {
                val colon = line.indexOf(':')
                val transformed = if (colon <= 0) line else transform(line.substring(0, colon).trim(), line)
                discardContinuation = transformed == null || transformed != line
                transformed
            }
        }
        return retained.joinToString("\r\n") + separator + body
    }

    fun sanitizeBodyPreview(bodyBytes: ByteArray, contentType: String?, maxChars: Int): String {
        val mime = contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        val gzip = bodyBytes.size >= 2 && bodyBytes[0] == 0x1f.toByte() && bodyBytes[1] == 0x8b.toByte()
        val binaryMime = mime.startsWith("image/") || mime.startsWith("font/") || mime.startsWith("audio/") ||
            mime.startsWith("video/") || mime.contains("gzip") || mime.contains("octet-stream") ||
            mime.startsWith("application/font") || mime.startsWith("application/x-font") || mime == "application/vnd.ms-fontobject" ||
            mime in setOf("application/pdf", "application/zip", "application/x-deflate")
        val binaryBytes = (0 until minOf(bodyBytes.size, 4096)).any { index ->
            val value = bodyBytes[index].toInt() and 0xff
            value == 0 || value < 0x08 || value in 0x0e..0x1f
        }
        if (gzip || binaryMime || binaryBytes) {
            return "[binary/compressed ${bodyBytes.size} bytes omitted]"
        }
        val text = runCatching {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bodyBytes)).toString()
        }.getOrElse { return "[binary/compressed ${bodyBytes.size} bytes omitted]" }
        if (text.length <= maxChars.coerceAtLeast(0)) return text
        var kept = maxChars.coerceAtLeast(0)
        if (kept > 0 && text[kept - 1].isHighSurrogate()) kept--
        return text.take(kept) + "\n[... truncated ${text.length - kept} chars]"
    }

    fun buildMentionContext(
        mentions: List<ParsedMention>,
        bridge: AiAppDataBridge,
        redactSecrets: Boolean,
        stripNoise: Boolean,
        smartJunkFilter: Boolean,
    ): String = mentions.joinToString("\n\n") { mention ->
        val context = when (mention.kind.lowercase(Locale.ROOT)) {
            "history" -> if (mention.targetId == null) {
                formatCompactHistoryIndex(bridge.listHistoryIndex(60, smartJunkFilter).filterNot {
                    isJunkHistoryEntry(it.method, it.host, it.path, it.mime, smartJunkFilter)
                }, 25)
            } else {
                bridge.readHistoryExchange(mention.targetId, "both", 6_000, redactSecrets).let { raw ->
                    val redacted = if (redactSecrets) redactHeaders(raw) else raw
                    val prepared = if (stripNoise) stripNoiseHeaders(redacted) else redacted
                    prepared.take(6_000)
                }
            }
            "repeater" -> {
                val raw = bridge.readRepeaterTab(mention.targetId?.toInt(), 6_000, redactSecrets)
                val redacted = if (redactSecrets) redactHeaders(raw) else raw
                (if (stripNoise) stripNoiseHeaders(redacted) else redacted).take(6_000)
            }
            "proxy" -> {
                val raw = bridge.readPausedProxy(4_000, redactSecrets)
                val redacted = if (redactSecrets) redactHeaders(raw) else raw
                (if (stripNoise) stripNoiseHeaders(redacted) else redacted).take(4_000)
            }
            else -> "Unsupported mention: ${mention.rawToken}"
        }
        "${mention.rawToken}\n$context"
    }

    fun estimateTokens(text: String): Int = (text.length + 3) / 4

    fun compactHistory(messages: List<AiMessage>, maxMessages: Int = 40, maxTotalChars: Int = 180_000): List<AiMessage> {
        if (messages.isEmpty()) return emptyList()
        val systems = messages.filter { it.role.equals("system", true) }
        val turns = ArrayList<MutableList<AiMessage>>()
        var index = 0
        while (index < messages.size) {
            val message = messages[index]
            if (message.role.equals("system", true)) { index++; continue }
            if (message.role.equals("tool", true)) { index++; continue } // Discard orphan tool results.
            val turn = mutableListOf(message)
            if (message.toolCalls.isNotEmpty()) {
                val expected = message.toolCalls.map { it.id }.toSet()
                var next = index + 1
                while (next < messages.size && messages[next].role.equals("tool", true) && messages[next].toolCallId in expected) {
                    turn += messages[next]
                    next++
                }
                // Incomplete exchanges cannot be sent as valid provider history.
                if (turn.drop(1).mapNotNull { it.toolCallId }.toSet() != expected) { index = next; continue }
                index = next
            } else {
                index++
            }
            turns += turn
        }
        val kept = turns.toMutableList()
        fun count() = systems.size + kept.sumOf { it.size }
        fun chars() = systems.sumOf(::messageChars) + kept.sumOf { turn -> turn.sumOf(::messageChars) }
        while (kept.isNotEmpty() && (count() > maxMessages.coerceAtLeast(systems.size) || chars() > maxTotalChars.coerceAtLeast(0))) {
            kept.removeAt(0)
        }
        return systems + kept.flatten()
    }

    private fun messageChars(message: AiMessage): Int = message.content.length + message.toolCalls.sumOf { it.argumentsJson.length + it.name.length + it.id.length }

    fun toolDefinitions(): List<AiToolDefinition> = listOf(
        AiToolDefinition("search_history", "Search the compact History index. Returns metadata only.", """{"type":"object","properties":{"query":{"type":"string"},"limit":{"type":"integer","minimum":1,"maximum":60},"smart_junk_filter":{"type":"boolean"}},"required":["query"]}"""),
        AiToolDefinition("get_history_exchange", "Read one selected History exchange, bounded and optionally redacted.", """{"type":"object","properties":{"id":{"type":"integer"},"part":{"type":"string","enum":["request","response","both"]},"max_chars":{"type":"integer","minimum":1,"maximum":6000},"redact_secrets":{"type":"boolean"}},"required":["id"]}"""),
        AiToolDefinition("get_repeater_tab", "Read an active or numbered Repeater draft and response.", """{"type":"object","properties":{"tab_number":{"type":"integer","minimum":1,"maximum":8},"max_chars":{"type":"integer","minimum":1,"maximum":6000},"redact_secrets":{"type":"boolean"}}}"""),
        AiToolDefinition("get_paused_proxy", "Read the currently paused intercepted request and response.", """{"type":"object","properties":{"max_chars":{"type":"integer","minimum":1,"maximum":4000},"redact_secrets":{"type":"boolean"}}}"""),
        AiToolDefinition("draft_to_repeater", "Create a raw HTTP/1.1 request draft in an empty/new Repeater tab. Never sends it.", """{"type":"object","properties":{"raw_request":{"type":"string"},"is_https":{"type":"boolean"}},"required":["raw_request","is_https"]}"""),
    )

    /** Builds a fresh JSON object for provider serialization without exposing mutable schema state. */
    internal fun schemaObject(definition: AiToolDefinition): JsonObject = JsonParser.parseString(definition.parametersJson).asJsonObject

}
