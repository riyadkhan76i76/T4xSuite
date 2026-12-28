package dev.t4xsuite.ui

/** Bounded, inert display projections. These helpers never execute markup or send traffic. */
internal object BrowserSource {
    const val MAX_JSON = 524_288
    const val MAX_SYNTAX = 131_072
    const val MAX_HIGHLIGHTS = 500
    const val MAX_COPY_BYTES = 256 * 1024
    data class CookiePair(val name: String, val value: String)
    data class CookieWrite(val name: String, val value: String, val domain: String = "",
        val path: String = "/", val maxAge: String = "", val sameSite: String = "Default",
        val secure: Boolean = false, val httpOnly: Boolean = false)

    fun cookieUrl(value: String): java.net.URI {
        require(value.length <= 8192 && value.none { it.isWhitespace() || it.isISOControl() }) { "Enter a credential-free HTTP or HTTPS URL." }
        val uri = runCatching { java.net.URI(value) }.getOrNull()
        require(uri != null && uri.scheme?.lowercase(java.util.Locale.ROOT) in setOf("http", "https") &&
            !uri.host.isNullOrBlank() && uri.rawUserInfo == null && (uri.port == -1 || uri.port in 1..65535)) {
            "Enter a credential-free HTTP or HTTPS URL."
        }
        return uri
    }

    /** CookieManager reads pairs only: duplicate names and '=' inside values are preserved. */
    fun parseCookieHeader(header: String?): List<CookiePair> = header.orEmpty().split(';').mapNotNull { part ->
        val pair = part.trim(); val split = pair.indexOf('=')
        if (split <= 0 || pair.any { it.isISOControl() }) null
        else CookiePair(pair.substring(0, split).trim(), pair.substring(split + 1))
    }

    fun setCookieHeader(targetUrl: String, cookie: CookieWrite): String {
        val uri = cookieUrl(targetUrl)
        val fields = listOf(cookie.name, cookie.value, cookie.domain, cookie.path, cookie.maxAge, cookie.sameSite)
        require(fields.none { field -> field.any { it.isISOControl() } }) { "Cookie fields cannot contain control characters (including CR, LF or NUL)." }
        require(cookie.name.isNotEmpty() && cookie.name.all { it in '!'..'~' && it !in "()<>@,;:\\\"/[]?={} " }) { "Enter a valid cookie name." }
        require(cookie.value.all { it in '!'..'~' && it !in "\";\\," }) { "Cookie value must use printable cookie characters without spaces, quotes, commas, semicolons or backslashes." }
        val host = uri.host.lowercase(java.util.Locale.ROOT)
        val domain = cookie.domain.removePrefix(".").lowercase(java.util.Locale.ROOT)
        require(cookie.domain.isEmpty() || (domain.isNotEmpty() && domain.split('.').all { label ->
            label.isNotEmpty() && label.first() != '-' && label.last() != '-' && label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        } && (host == domain || host.endsWith(".$domain")))) { "Domain must match the target host or a parent domain." }
        require(cookie.path.startsWith('/') && cookie.path.all { it in ' '..'~' && it != ';' }) { "Path must start with / and contain no semicolons or controls." }
        require(cookie.maxAge.isEmpty() || (Regex("-?[0-9]+").matches(cookie.maxAge) && cookie.maxAge.toLongOrNull() != null)) { "Max-Age must be a whole number of seconds." }
        require(cookie.sameSite in setOf("Default", "Lax", "Strict", "None")) { "Invalid SameSite selection." }
        val secure = cookie.secure || cookie.sameSite == "None"
        require(!secure || uri.scheme.equals("https", true)) { "Secure and SameSite=None cookies require an HTTPS target URL." }
        require(!cookie.name.startsWith("__Secure-") || secure) { "__Secure- cookies require Secure." }
        require(!cookie.name.startsWith("__Host-") || (secure && cookie.domain.isEmpty() && cookie.path == "/")) { "__Host- cookies require Secure, Path=/ and no Domain." }
        return buildString {
            append(cookie.name).append('=').append(cookie.value)
            if (cookie.domain.isNotEmpty()) append("; Domain=").append(cookie.domain)
            append("; Path=").append(cookie.path)
            if (cookie.maxAge.isNotEmpty()) append("; Max-Age=").append(cookie.maxAge)
            if (cookie.sameSite != "Default") append("; SameSite=").append(cookie.sameSite)
            if (secure) append("; Secure")
            if (cookie.httpOnly) append("; HttpOnly")
        }
    }

    /** Read APIs cannot recover original scopes; try host and dotted-domain cookies at the selected path. */
    fun deleteCookieHeaders(targetUrl: String, name: String, path: String = "/"): List<String> {
        val uri = cookieUrl(targetUrl)
        val secure = uri.scheme.equals("https", true)
        val base = CookieWrite(name, "", path = path, maxAge = "0", secure = secure)
        val host = uri.host.removeSurrounding("[", "]")
        val scopes = if (host.contains(':') || host.all { it.isDigit() || it == '.' } || name.startsWith("__Host-"))
            listOf("") else listOf("", ".$host")
        return scopes.map { setCookieHeader(targetUrl, base.copy(domain = it)) + "; Expires=Thu, 01 Jan 1970 00:00:00 GMT" }
    }
    data class Ink(val start: Int, val end: Int, val color: Int)
    private val voidTags = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")

    private fun checkpoint() {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
    }

    private fun tagEnd(source: String, start: Int, limit: Int = source.length): Int {
        if (source.startsWith("<!--", start)) {
            val end = source.indexOf("-->", start + 4)
            return if (end < 0) limit else minOf(end + 3, limit)
        }
        var quote = ' '; var i = start + 1
        while (i < limit) {
            val c = source[i++]
            if (quote != ' ') { if (c == quote) quote = ' ' }
            else if (c == '\'' || c == '"') quote = c
            else if (c == '>') return i
        }
        return limit
    }

    /** Best-effort indentation only; quoted attributes, comments and raw-text bodies stay intact.
     * Reserve room for the entire unformatted remainder before inserting any whitespace. */
    fun pretty(source: String): String {
        require(source.length <= MAX_JSON)
        val out = StringBuilder(source.length)
        var i = 0; var depth = 0; var rawTag = ""; var previousTag = false
        while (i < source.length) {
            checkpoint()
            if (rawTag.isNotEmpty()) {
                val close = source.indexOf("</$rawTag", i, ignoreCase = true)
                if (close < 0) { out.append(source, i, source.length); break }
                out.append(source, i, close); i = close; rawTag = ""; previousTag = false
            }
            if (source[i] != '<') {
                val end = source.indexOf('<', i).let { if (it < 0) source.length else it }
                out.append(source, i, end); i = end; previousTag = false; continue
            }
            val end = tagEnd(source, i)
            val closing = source.startsWith("</", i)
            var nameEnd = i + if (closing) 2 else 1
            val nameStart = nameEnd
            while (nameEnd < end && (source[nameEnd].isLetterOrDigit() || source[nameEnd] in ":-")) nameEnd++
            val name = source.substring(nameStart, nameEnd).lowercase(java.util.Locale.ROOT)
            if (closing) depth = (depth - 1).coerceAtLeast(0)
            val indent = if (previousTag) "\n" + "  ".repeat(depth.coerceAtMost(32)) else ""
            if (out.length + indent.length + source.length - i > MAX_JSON) {
                out.append(source, i, source.length); break
            }
            out.append(indent).append(source, i, end)
            if (!closing && name.isNotEmpty() && name !in voidTags && !source.substring(i, end).endsWith("/>")) {
                depth = (depth + 1).coerceAtMost(32)
                if (name in setOf("script", "style", "pre", "textarea")) rawTag = name
            }
            i = end; previousTag = true
        }
        return out.toString()
    }

    /** Linear tokenizer, at most 131,072 UTF-16 units and 4,096 syntax spans. */
    fun syntax(value: String): List<Ink> {
        var limit = minOf(value.length, MAX_SYNTAX)
        if (limit in 1 until value.length && value[limit - 1].isHighSurrogate() && value[limit].isLowSurrogate()) limit--
        val source = value.take(limit)
        val spans = ArrayList<Ink>()
        fun ink(start: Int, end: Int, color: Int) {
            if (end > start && spans.size < 4096) spans.add(Ink(start, end, color))
        }
        var i = 0
        while (i < limit && spans.size < 4096) {
            checkpoint()
            if (source[i] != '<') { i++; continue }
            val end = tagEnd(source, i, limit)
            if (source.startsWith("<!--", i)) {
                ink(i, end, 0xFF8E9BAE.toInt()); i = end; continue
            }
            var p = i + 1
            if (p < end && source[p] == '/') p++
            while (p < end && !source[p].isWhitespace() && source[p] !in ">/") p++
            ink(i, p, 0xFF78B9E8.toInt())
            while (p < end) {
                val c = source[p]
                if (c == '\'' || c == '"') {
                    val start = p++
                    while (p < end && source[p] != c) p++
                    if (p < end) p++
                    ink(start, p, 0xFF76C182.toInt())
                } else if (!c.isWhitespace() && c !in "=/>" ) {
                    val start = p++
                    while (p < end && !source[p].isWhitespace() && source[p] !in "=/>\"'") p++
                    ink(start, p, 0xFFD6B56D.toInt())
                } else p++
            }
            ink(maxOf(i, end - 1), end, 0xFF78B9E8.toInt()); i = end
        }
        return spans
    }

    /** KMP avoids adversarial repeated-prefix quadratic search; offsets refer to the display. */
    fun matches(source: String, query: String): IntArray {
        if (query.isEmpty()) return IntArray(0)
        fun fold(c: Char) = c.uppercaseChar().lowercaseChar()
        val needle = query.map(::fold)
        val prefix = IntArray(needle.size)
        var j = 0
        for (i in 1 until needle.size) {
            while (j > 0 && needle[i] != needle[j]) j = prefix[j - 1]
            if (needle[i] == needle[j]) j++
            prefix[i] = j
        }
        val offsets = ArrayList<Int>(); j = 0
        source.forEachIndexed { i, char ->
            if (i % 4096 == 0) checkpoint()
            val c = fold(char)
            while (j > 0 && c != needle[j]) j = prefix[j - 1]
            if (c == needle[j]) j++
            if (j == needle.size) { offsets.add(i - j + 1); j = prefix[j - 1] }
        }
        return offsets.toIntArray()
    }

    fun repeaterDraft(value: String): Pair<String, String> {
        require(value.length <= 8192 && value.none { it.isWhitespace() || it.isISOControl() }) { "Invalid page URL" }
        val uri = java.net.URI(java.net.URI(value).toASCIIString())
        val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT)
        require(scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
            (uri.port == -1 || uri.port in 1..65535)) { "Only credential-free HTTP(S) pages can be drafted" }
        val url = uri.toASCIIString().substringBefore('#')
        return "GET $url HTTP/1.1\r\nHost: ${uri.rawAuthority}\r\n\r\n" to scheme!!
    }
}
