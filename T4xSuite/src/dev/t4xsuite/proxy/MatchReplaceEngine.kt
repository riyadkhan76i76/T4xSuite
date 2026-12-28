package dev.t4xsuite.proxy

import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.regex.Pattern

enum class MatchReplaceType(val label: String) {
    REQUEST_HEADER("Request header"), REQUEST_BODY("Request body"),
    RESPONSE_HEADER("Response header"), RESPONSE_BODY("Response body"),
    REQUEST_PARAM_NAME("Request param name"), REQUEST_PARAM_VALUE("Request param value"),
    REQUEST_FIRST_LINE("Request first line")
}

data class MatchReplaceRule(
    val id: String = UUID.randomUUID().toString(), val enabled: Boolean = false,
    val type: MatchReplaceType, val match: String, val replace: String,
    val comment: String = "", val isRegex: Boolean = false,
)

data class ModifiedResponse(val statusLine: String, val headers: List<Pair<String, String>>, val body: ByteArray)

/** Ordered, byte-oriented edits. Invalid/over-budget edits leave the preceding message intact. */
object MatchReplaceEngine {
    const val MAX_RULES = 64
    private val token = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

    /** Null means valid; otherwise the returned message is suitable for inline feedback. */
    fun validateRule(rule: MatchReplaceRule): String? {
        requireNotNull(rule.type) { "Rule type is required." }
        if (rule.id.isBlank() || rule.id.length > 120) return "Rule ID is invalid."
        if (rule.match.length > 512) return "Match must be at most 512 characters."
        if (rule.replace.length > 2048) return "Replace must be at most 2,048 characters."
        if (rule.comment.length > 120) return "Comment must be at most 120 characters."
        val header = rule.type == MatchReplaceType.REQUEST_HEADER || rule.type == MatchReplaceType.RESPONSE_HEADER
        if (rule.match.isBlank() && !(header && rule.match.isEmpty())) return "Match cannot be blank for this rule type."
        if (header && rule.match.isEmpty() && parseHeader(rule.replace) == null) return "Enter one valid Name: Value header without CR/LF."
        if (rule.isRegex && rule.match.isNotEmpty()) {
            try { Regex(rule.match) } catch (_: IllegalArgumentException) { return "Invalid regular expression. Check the pattern syntax." }
        }
        return null
    }

    fun validateRules(rules: List<MatchReplaceRule>): String? {
        if (rules.size > MAX_RULES) return "At most 64 rules are allowed."
        if (rules.map { it.id }.distinct().size != rules.size) return "Rule IDs must be unique."
        return rules.firstNotNullOfOrNull(::validateRule)
    }

    fun defaultStarterRules(): List<MatchReplaceRule> = listOf(
        MatchReplaceRule(type = MatchReplaceType.REQUEST_HEADER, match = "", replace = "X-Forwarded-For: 127.0.0.1", comment = "Bypass IP restriction header"),
        MatchReplaceRule(type = MatchReplaceType.REQUEST_HEADER, match = "^User-Agent:.*$", replace = "User-Agent: Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)", comment = "Emulate iPhone User-Agent", isRegex = true),
        MatchReplaceRule(type = MatchReplaceType.RESPONSE_HEADER, match = "^Strict-Transport-Security:.*$", replace = "", comment = "Strip HSTS response header", isRegex = true),
    )

    fun applyRequestRules(request: PlainHttpRequest, rules: List<MatchReplaceRule>, headersOnly: Boolean = false): PlainHttpRequest {
        var current = request
        for (rule in rules.take(MAX_RULES)) {
            if (!rule.enabled || validateRule(rule) != null) continue
            current = guarded(current) {
                var first = "${current.method} ${current.target} HTTP/1.1"
                var headers = readHeaders(current.raw)
                val oldBody = current.raw.substringAfter("\r\n\r\n")
                var body = oldBody
                when (rule.type) {
                    MatchReplaceType.REQUEST_FIRST_LINE -> first = rewrite(first, rule, PlainHttpRequest.MAX_HEAD)
                    MatchReplaceType.REQUEST_HEADER -> headers = rewriteHeaders(headers, rule)
                    MatchReplaceType.REQUEST_BODY -> body = rewrite(body, rule, PlainHttpRequest.MAX_BODY)
                    MatchReplaceType.REQUEST_PARAM_NAME, MatchReplaceType.REQUEST_PARAM_VALUE -> {
                        val query = current.target.substringAfter('?', "")
                        if ('?' in current.target) first = "${current.method} ${current.target.substringBefore('?')}?${parameters(query, rule)} HTTP/1.1"
                        if (!headersOnly && headers.any { it.first.equals("content-type", true) && it.second.substringBefore(';').trim().equals("application/x-www-form-urlencoded", true) })
                            body = parameters(body, rule)
                    }
                    else -> return@guarded current
                }
                if (body != oldBody) headers = lengthHeaders(headers, body.length)
                // Retain untouched field spelling, whitespace and duplicate order through unrelated edits.
                val untouched = current.raw.substringBefore("\r\n\r\n").split("\r\n").drop(1)
                    .groupBy { it.substringBefore(':') to it.substringAfter(':').trim() }
                    .mapValues { java.util.ArrayDeque(it.value) }
                val raw = (listOf(first) + headers.map { field ->
                    untouched[field]?.pollFirst() ?: "${field.first}: ${field.second}"
                }).joinToString("\r\n") + "\r\n\r\n" + body
                if (headers.any { it.first.lowercase(java.util.Locale.ROOT) in setOf("te", "trailer") } ||
                    raw.any { it.code > 255 } || !PlainHttpRequest.validEdited(raw, request.raw)) current
                else PlainHttpRequest.parse(raw.toByteArray(Charsets.ISO_8859_1), request.scheme) ?: current
            }
        }
        return current
    }

    fun applyResponseRules(statusLine: String, headers: List<Pair<String, String>>, body: ByteArray,
                           rules: List<MatchReplaceRule>, requestMethod: String? = null): ModifiedResponse {
        var current = ModifiedResponse(statusLine, headers.toList(), body)
        val noBody = requestMethod.equals("HEAD", true) || statusLine.split(' ').getOrNull(1)?.toIntOrNull().let { it in 100..199 || it == 204 || it == 304 }
        val chunked = headers.any { it.first.equals("transfer-encoding", true) }
        for (rule in rules.take(MAX_RULES)) {
            if (!rule.enabled || validateRule(rule) != null) continue
            current = guarded(current) {
                var fields = current.headers
                var bytes = current.body
                when (rule.type) {
                    MatchReplaceType.RESPONSE_HEADER -> fields = rewriteHeaders(fields, rule)
                    MatchReplaceType.RESPONSE_BODY -> if (!chunked && !noBody && bytes.size <= PlainHttpRequest.MAX_BODY)
                        bytes = rewrite(bytes.toString(Charsets.ISO_8859_1), rule, PlainHttpRequest.MAX_BODY).also {
                            require(it.all { char -> char.code <= 255 })
                        }.toByteArray(Charsets.ISO_8859_1)
                    else -> return@guarded current
                }
                // Header rules cannot change the framing of bytes already read from upstream.
                require(fields.filter { it.first.equals("transfer-encoding", true) } == headers.filter { it.first.equals("transfer-encoding", true) })
                if (!chunked && !noBody) fields = lengthHeaders(fields, bytes.size)
                else require(fields.filter { it.first.equals("content-length", true) } == headers.filter { it.first.equals("content-length", true) })
                require(fields.size <= 100 && fields.all { parseHeader("${it.first}: ${it.second}") != null })
                require(fields.count { it.first.equals("content-length", true) } <= 1)
                require((statusLine + fields.joinToString("") { "\r\n${it.first}: ${it.second}" } + "\r\n\r\n").length <= PlainHttpRequest.MAX_HEAD)
                ModifiedResponse(statusLine, fields, bytes)
            }
        }
        return current
    }

    private fun readHeaders(raw: String) = raw.substringBefore("\r\n\r\n").split("\r\n").drop(1)
        .map { it.substringBefore(':') to it.substringAfter(':').trim() }

    private fun parseHeader(line: String): Pair<String, String>? {
        val name = line.substringBefore(':')
        if (':' !in line || name.length !in 1..256 || !token.matches(name) || line.any {
                it == '\r' || it == '\n' || it.code > 255 || (it.code < 32 && it != '\t') || it.code == 127 }) return null
        return name to line.substringAfter(':').trim()
    }

    private fun rewriteHeaders(headers: List<Pair<String, String>>, rule: MatchReplaceRule): List<Pair<String, String>> {
        if (rule.match.isEmpty()) return headers + requireNotNull(parseHeader(rule.replace))
        return headers.mapNotNull { (name, value) ->
            val line = rewrite("$name: $value", rule, PlainHttpRequest.MAX_HEAD)
            if (line.isBlank()) null else requireNotNull(parseHeader(line))
        }
    }

    private fun lengthHeaders(headers: List<Pair<String, String>>, length: Int) =
        headers.filterNot { it.first.equals("content-length", true) } + ("Content-Length" to length.toString())

    private fun parameters(encoded: String, rule: MatchReplaceRule): String {
        val result = encoded.split('&').joinToString("&") { pair ->
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            fun part(raw: String): String {
                val decoded = URLDecoder.decode(raw, "UTF-8")
                val changed = rewrite(decoded, rule, PlainHttpRequest.MAX_BODY)
                return if (changed == decoded) raw else URLEncoder.encode(changed, "UTF-8")
            }
            if (rule.type == MatchReplaceType.REQUEST_PARAM_NAME) part(key) + (if ('=' in pair) "=$value" else "")
            else key + (if ('=' in pair) "=${part(value)}" else "")
        }
        require(result.length <= PlainHttpRequest.MAX_BODY)
        return result
    }

    private class Budget { var remaining = 4_000_000; val deadline = System.nanoTime() + 100_000_000L }
    private class BudgetText(private val text: String, private val start: Int = 0,
                             override val length: Int = text.length, private val budget: Budget = Budget()) : CharSequence {
        override fun get(index: Int): Char {
            require(--budget.remaining > 0 && !Thread.currentThread().isInterrupted && System.nanoTime() < budget.deadline) { "Regex work limit" }
            return text[start + index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = BudgetText(text, start + startIndex, endIndex - startIndex, budget)
        override fun toString() = text.substring(start, start + length)
    }

    private fun rewrite(text: String, rule: MatchReplaceRule, limit: Int): String {
        require(text.length <= limit)
        if (text.all { it.code <= 255 }) dev.t4xsuite.core.NativeCore.matchReplaceAll(
            text.toByteArray(Charsets.ISO_8859_1), rule.match, rule.replace,
            isRegex = rule.isRegex, maxOutputBytes = limit)?.let { return it.toString(Charsets.ISO_8859_1) }
        val pattern = Pattern.compile(if (rule.isRegex) rule.match else Pattern.quote(rule.match))
        val matcher = pattern.matcher(BudgetText(text))
        val out = StringBuilder()
        var end = 0
        while (matcher.find()) {
            out.append(text, end, matcher.start())
            val replacement = if (!rule.isRegex) rule.replace else {
                // Expand Java/Kotlin-style numbered/named groups within the small replacement only.
                val fragment = StringBuffer()
                matcher.appendReplacement(fragment, rule.replace)
                fragment.substring(matcher.start() - end)
            }
            require(out.length.toLong() + replacement.length <= limit)
            out.append(replacement)
            end = matcher.end()
        }
        require(out.length.toLong() + text.length - end <= limit)
        return out.append(text, end, text.length).toString()
    }

    private inline fun <T> guarded(original: T, action: () -> T): T = try { action() }
        catch (_: IllegalArgumentException) { original }
        catch (_: IndexOutOfBoundsException) { original }
        catch (_: StackOverflowError) { original }
}
