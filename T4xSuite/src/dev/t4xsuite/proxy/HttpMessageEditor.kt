package dev.t4xsuite.proxy

import java.net.URI
import java.util.Base64

/** UI-only canonicalization. The network parser remains strict and rejects ambiguous framing. */
object HttpMessageEditor {
    // HTTP presentation palette only; never used to parse, validate or send traffic.
    fun methodColorHex(method: String): String = when (method) {
        "GET" -> "#76C182"
        "POST" -> "#E0B170"
        "PUT" -> "#5D83D4"
        "PATCH" -> "#CE75A6"
        "DELETE" -> "#CC5652"
        "HEAD" -> "#C353D7"
        "OPTIONS" -> "#C1B4E9"
        "CONNECT" -> "#DBDBDB"
        "TRACE" -> "#D9D9D9"
        else -> "#DADADA"
    }

    fun statusColorHex(status: Int): String? = when (status) {
        in 200..299 -> "#76C182"
        in 400..599 -> "#CC5652"
        else -> null
    }
    // End HTTP presentation palette.

    // Workbench exports: validation is shared with direct sends; no shell/interpreter execution.
    fun copyAsCurl(text: String, scheme: String = "https"): String {
        val raw = request(text, repeaterScheme = scheme)
        val parsed = PlainHttpRequest.parse(raw.toByteArray(Charsets.ISO_8859_1), null, allowWorkbenchVersions = true)!!
        fun quote(s: String): String {
            if (s.all { it.code in 1..127 }) return "'" + s.replace("'", "'\"'\"'") + "'"
            require(s.all { it.code in 1..255 }) { "Request contains non-byte text." }
            // Bash/ANSI-C quoting preserves non-ASCII wire bytes instead of terminal UTF-8.
            return "$'" + buildString { s.forEach { c -> append(when (c) {
                '\\' -> "\\\\"; '\'' -> "\\'"; else -> if (c.code in 32..126) c.toString() else "\\x%02x".format(c.code)
            }) } } + "'"
        }
        val fields = raw.substringBefore("\r\n\r\n").split("\r\n").drop(1)
            .filterNot { it.substringBefore(':').equals("Content-Length", true) }
        val body = raw.substringAfter("\r\n\r\n")
        val protocolFlag = if (parsed.version == "HTTP/2") listOf("  --http2")
            else if (parsed.version == "HTTP/1.0") listOf("  --http1.0") else emptyList()
        return (listOf("curl -X ${quote(parsed.method)} ${quote(parsed.target)}", "  --globoff --path-as-is") +
            protocolFlag + fields.map { "  -H ${quote(it)}" } +
            if (body.isNotEmpty()) listOf("  --data-raw ${quote(body)}") else emptyList())
            .joinToString(" \\\n")
    }

    fun copyAsPython(text: String, scheme: String = "https"): String {
        val raw = request(text, repeaterScheme = scheme)
        val parsed = PlainHttpRequest.parse(raw.toByteArray(Charsets.ISO_8859_1), null, allowWorkbenchVersions = true)!!
        fun literal(s: String, bytes: Boolean = false): String = (if (bytes) "b" else "") + "'" + buildString {
            s.forEach { c -> when (c) {
                '\\' -> append("\\\\"); '\'' -> append("\\'"); '\r' -> append("\\r"); '\n' -> append("\\n"); '\t' -> append("\\t")
                else -> if (c.code in 32..126) append(c) else if (c.code <= 255) append("\\x%02x".format(c.code)) else append("\\u%04x".format(c.code))
            } }
        } + "'"
        val fields = raw.substringBefore("\r\n\r\n").split("\r\n").drop(1)
            .filterNot { it.substringBefore(':').equals("Content-Length", true) }
        return "import requests\n\nresponse = requests.request(\n    ${literal(parsed.method)},\n    ${literal(parsed.target)},\n    headers={\n" +
            fields.joinToString("\n") { "        ${literal(it.substringBefore(':'))}: ${literal(it.substringAfter(':').trim())}," } +
            "\n    },\n    data=${literal(raw.substringAfter("\r\n\r\n"), true)},\n    timeout=30,\n    allow_redirects=False,\n)\nprint(response.status_code)\nprint(response.text)\n"
    }
    // End workbench exports.

    /**
     * A `HTTP/2`/`HTTP/2.0` workbench draft is normalized to HTTP/1.1 wire syntax: RFC 9113
     * connection-specific fields (hop-by-hop names, names listed in `Connection`, `TE` and
     * `Trailer`) are removed before strict parsing, so a draft copied from a browser or cURL
     * never fails validation over fields HTTP/1.1 wire cannot carry; this sender has no
     * transfer coding, so every `TE` goes too. Other versions return the text unchanged.
     */
    internal fun stripH2DraftFields(text: String): String {
        val separator = Regex("\r?\n\r?\n").find(text) ?: return text
        val head = text.substring(0, separator.range.first).replace("\r\n", "\n")
        val lines = head.split('\n')
        val start = lines.firstOrNull()?.split(' ') ?: return text
        if (start.size != 3 || normalizedRequestVersion(start[2]) != "HTTP/2") return text
        val fields = lines.drop(1).map { it.substringBefore(':').lowercase(java.util.Locale.ROOT) to it.substringAfter(':', "").trim() }
        val listed = h2ConnectionTokens(fields)
        val kept = lines.drop(1).filterNot { line ->
            val lower = line.substringBefore(':').lowercase(java.util.Locale.ROOT)
            lower in H2_HOP || lower in listed || lower == "trailer" || lower == "te"
        }
        return (listOf(lines.first()) + kept).joinToString("\r\n") + "\r\n\r\n" + text.substring(separator.range.last + 1)
    }

    fun request(text: String, original: String? = null, repeaterScheme: String? = null): String {
        val curl = if (original == null) fromCurl(text) else null
        val input = curl?.raw ?: if (original == null) normalizeHeaderOnlyRequest(text) else text
        var wire = canonical(input)
        if (original == null) wire = stripH2DraftFields(wire)
        if (original != null) {
            val before = PlainHttpRequest.parse(original.toByteArray(Charsets.ISO_8859_1), null)
                ?: throw IllegalArgumentException("The original request is unavailable.")
            val first = wire.substringBefore("\r\n").split(' ')
            if (first.size == 3 && first[1].startsWith('/') && !first[1].startsWith("//")) {
                wire = "${first[0]} ${before.scheme}://${before.authority}${first[1]} ${first[2]}" +
                    wire.substring(wire.indexOf("\r\n"))
            }
            require(PlainHttpRequest.validEdited(wire, original)) {
                "Use METHOD URL HTTP/1.1, one matching Host header, and keep the original host and scheme. Chunked requests are not editable."
            }
        } else {
            // Origin-form is opt-in for Repeater only; intercepted edits retain their original checks.
            if (curl != null || repeaterScheme != null) {
                val first = wire.substringBefore("\r\n").split(' ')
                if (first.size == 3 && first[1].startsWith('/') && !first[1].startsWith("//")) {
                    val scheme = curl?.scheme ?: repeaterScheme
                    require(scheme in setOf("http", "https")) { "Choose HTTP or HTTPS for this target." }
                    val hosts = wire.substringBefore("\r\n\r\n").split("\r\n").drop(1)
                        .filter { it.substringBefore(':').equals("Host", true) }
                    require(hosts.size == 1) { "Supply exactly one Host header." }
                    wire = "${first[0]} $scheme://${hosts.single().substringAfter(':').trim()}${first[1]} ${first[2]}" +
                        wire.substring(wire.indexOf("\r\n"))
                }
            }
            val parsed = PlainHttpRequest.parse(wire.toByteArray(Charsets.ISO_8859_1), null, allowWorkbenchVersions = true)
            require(parsed != null && parsed.method != "CONNECT") {
                "Use METHOD http(s)://host/path HTTP/1.1, HTTP/1.0 or HTTP/2 and one matching Host header. Chunked requests are not supported."
            }
            targetHost(URI(parsed.target))
        }
        return wire
    }

    fun response(text: String): String = canonical(text)

    /** A worker-built presentation, kept separate from the immutable forwarding snapshot. */
    class ResponseProjection internal constructor(
        private val original: String,
        val preview: String,
        val editorText: String,
        val decoded: Boolean,
        val editable: Boolean
    ) {
        fun forward(text: String? = null): String {
            if (text == null || text == editorText) return original
            require(editable) { "This is a bounded response preview. Forward preserves the complete original response." }
            return if (decoded) decodedResponse(text) else response(text)
        }
    }

    fun interceptedResponse(raw: String, method: String = "GET"): ResponseProjection {
        val split = raw.indexOf("\r\n\r\n")
        require(split in 1..PlainHttpRequest.MAX_HEAD)
        val large = raw.length > WorkbenchTools.SMART_DECODE_BYTES
        val head = raw.substring(0, split + 4)
        val encoded = head.lineSequence().any { it.substringBefore(':').equals("Content-Encoding", true) }
        if (large && !encoded) return ResponseProjection(raw, raw, raw, false, true)
        val capture = if (large) RepeaterClient.captureLargePrefix(head,
            raw.substring(split + 4, minOf(raw.length, split + 4 + WorkbenchTools.MAX_TEXT))
                .toByteArray(Charsets.ISO_8859_1), raw.length)
        else RepeaterClient.capture(raw, method, maxDecodedBytes = RepeaterClient.MAX_RESPONSE)
        val decoded = encoded && capture?.textBody != null && capture.decodedBodyBytes != null
        val body = capture?.textBody?.let { RepeaterClient.prettyBody(it, capture.contentType) }
        val notice = "\n[Bounded preview; Forward preserves the complete original response.]"
        val editor = when {
            large -> (if (body != null) head + body else raw.take(WorkbenchTools.MAX_TEXT)) + notice
            decoded -> head + body.orEmpty()
            else -> raw
        }
        var previewEnd = minOf(body?.length ?: 0, WorkbenchTools.MAX_TEXT)
        if (body != null && previewEnd in 1 until body.length && body[previewEnd - 1].isHighSurrogate() && body[previewEnd].isLowSurrogate()) previewEnd--
        val preview = if (body != null) head + body.take(previewEnd) +
            (if (large || body.length > WorkbenchTools.MAX_TEXT) notice else "")
            else capture?.prettyText?.takeIf { it.length > head.length } ?: editor.take(WorkbenchTools.MAX_TEXT)
        return ResponseProjection(raw, preview, editor, decoded, !large)
    }

    /** Convert a changed decoded body to UTF-8, then use the existing strict byte editor. */
    private fun decodedResponse(text: String): String {
        require(text.length <= RepeaterClient.MAX_RESPONSE + PlainHttpRequest.MAX_HEAD) { "Message exceeds the edit limit." }
        val separator = Regex("\r?\n\r?\n").find(text)
            ?: throw IllegalArgumentException("Leave a blank line between headers and body.")
        val head = text.substring(0, separator.range.first).replace("\r\n", "\n")
        require(head.all { it.code <= 255 } && '\r' !in head && '\u0000' !in head) { "Use byte-oriented headers with LF or CRLF line endings." }
        val body = text.substring(separator.range.last + 1)
        val bytes = Charsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .let { encoder -> runCatching { encoder.encode(java.nio.CharBuffer.wrap(body)) }
                .getOrElse { throw IllegalArgumentException("Body contains invalid Unicode.") } }
        require(bytes.remaining() <= PlainHttpRequest.MAX_BODY) { "UTF-8 body exceeds 1 MiB." }
        val wireBody = ByteArray(bytes.remaining()).also { bytes.get(it) }.toString(Charsets.ISO_8859_1)
        val lines = head.split('\n').filterNot {
            it.substringBefore(':').lowercase(java.util.Locale.ROOT) in setOf("content-encoding", "transfer-encoding", "content-length", "trailer")
        }.map { line ->
            if (line.substringBefore(':').equals("Content-Type", true)) {
                val charset = Regex("charset\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^;\\s]+)", RegexOption.IGNORE_CASE)
                if (charset.containsMatchIn(line)) line.replace(charset, "charset=utf-8") else "$line; charset=utf-8"
            } else line
        }
        return canonical((lines + "Content-Length: ${wireBody.length}").joinToString("\r\n") + "\r\n\r\n" + wireBody)
    }

    /** URI validates IPv6 syntax; sockets/TLS need its host without authority brackets. */
    internal fun targetHost(uri: URI): String {
        require(uri.rawUserInfo == null && '%' !in uri.rawAuthority.orEmpty() && !uri.host.isNullOrBlank()) {
            "Use a valid host or bracketed IPv6 literal without credentials or a zone ID."
        }
        return uri.host.removeSurrounding("[", "]")
    }

    data class CurlRequest(val raw: String, val scheme: String)

    private val CURL_PREFIX = Regex(
        "^\\s*(?:(?:sudo|env|command)\\s+(?:-{1,2}\\S*\\s+|\\S+=\\S*\\s+)*)*(?:\\S*[/\\\\])?curl(?:\\.exe)?(?:\\s|$)",
        RegexOption.IGNORE_CASE
    )
    private val HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private val CARET_ESCAPES = charArrayOf('"', '&', '|', '<', '>', '^')
    // Short flags that never take a value; clustering stops at the first value-taking flag.
    private val SHORT_BOOLEAN = "viIsSkLgfN46OJGhqVZ".toSet()
    private val SHORT_VALUE = "XHAebudFTowmxUrzcDKCEQtyY".toSet()
    // Import-only options: values are consumed so the next word is never mistaken for a URL.
    private val IGNORED_VALUE_OPTIONS = setOf(
        "-o", "--output", "-w", "--write-out", "-m", "--max-time", "--connect-timeout", "--retry",
        "--retry-delay", "--retry-max-time", "-x", "--proxy", "--proxy-user", "-U", "--noproxy",
        "--resolve", "--connect-to", "--interface", "--local-port", "--dns-servers", "--doh-url",
        "--cacert", "--capath", "--cert", "--cert-type", "--key", "--key-type", "--pass", "--ciphers",
        "--curves", "--pinnedpubkey", "--max-redirs", "--limit-rate", "-r", "--range", "-z",
        "--time-cond", "-c", "--cookie-jar", "-D", "--dump-header", "--trace", "--trace-ascii",
        "--stderr", "--config", "-K", "--max-filesize", "-C", "-E", "-Q", "-t", "-y", "-Y"
    )
    private val LONG_VALUE_OPTIONS = setOf(
        "--url", "--request", "--header", "--user-agent", "--referer", "--cookie", "--user",
        "--oauth2-bearer", "--data", "--data-raw", "--data-binary", "--data-ascii", "--data-urlencode",
        "--form", "--form-string", "--upload-file", "--json"
    ) + IGNORED_VALUE_OPTIONS.filter { it.startsWith("--") }

    /** True when the text starts with a curl invocation, optionally behind sudo/env or an absolute path. */
    fun isCurlCommand(text: String): Boolean = CURL_PREFIX.containsMatchIn(text)

    /** Parse data, never execute a shell, read local files, bypass TLS or follow redirects. */
    fun fromCurl(text: String): CurlRequest? {
        if (!isCurlCommand(text)) return null
        require(text.length <= PlainHttpRequest.MAX_HEAD + PlainHttpRequest.MAX_BODY) { "cURL exceeds the edit limit." }
        val words = shellWords(text)
        val command = words.indexOfFirst {
            val name = it.substringAfterLast('/').substringAfterLast('\\')
            name.equals("curl", true) || name.equals("curl.exe", true)
        }
        require(command >= 0) { "Start the import with a curl command." }
        val headers = mutableListOf<Pair<String, String>>()
        val suppressed = mutableSetOf<String>()
        val data = mutableListOf<String>()
        val forms = mutableListOf<Pair<String, String>>()
        val cookies = mutableListOf<String>()
        var url: String? = null
        var method: String? = null
        var userAgent: String? = null
        var referer: String? = null
        var credentials: String? = null
        var bearer: String? = null
        var jsonBody: String? = null
        var head = false
        var get = false
        var upload = false
        var compressed = false
        var endOfOptions = false
        // Protocol tokens select the Repeater request-line version; they never touch URL/headers.
        var requestVersion = "HTTP/1.1"
        var i = command + 1

        fun addHeader(name: String, value: String) {
            require(HEADER_NAME.matches(name)) { "Invalid cURL header name." }
            require(value.none { it == '\r' || it == '\n' || it == '\u0000' }) { "Invalid cURL header value." }
            headers.add(name to value)
        }
        fun hasExplicit(name: String) = headers.any { it.first.equals(name, true) }
        fun suppress(name: String) {
            require(HEADER_NAME.matches(name)) { "Invalid cURL header name." }
            suppressed.add(name.lowercase(java.util.Locale.ROOT))
        }
        fun isSuppressed(name: String) = name.lowercase(java.util.Locale.ROOT) in suppressed
        fun take(option: String): String {
            require(i < words.size) { "Missing value for $option." }
            return words[i++]
        }
        fun addHeaderField(field: String) {
            when {
                // `-H ':method: GET'` describes HTTP/2 pseudo-headers, not wire fields.
                field.startsWith(':') -> Unit
                ':' in field -> {
                    val name = field.substringBefore(':')
                    val value = field.substringAfter(':').trim()
                    // curl removes a field when the value is empty, and keeps the
                    // intentional omission instead of synthesizing a default later.
                    if (value.isEmpty()) suppress(name) else addHeader(name, value)
                }
                // `Name;` sends an intentionally empty field, never a default replacement.
                field.endsWith(';') -> {
                    val name = field.dropLast(1).trim()
                    addHeader(name, "")
                    suppress(name)
                }
                else -> throw IllegalArgumentException("Use a literal Name: value cURL header.")
            }
        }
        fun literal(value: String): String {
            // curl would read a local file or stdin here; the importer never touches the filesystem.
            require(!value.startsWith('@')) { "Local file/stdin input is unavailable. Paste the actual data instead." }
            return value
        }
        fun booleanOption(option: String) {
            when (option) {
                "-I", "--head" -> head = true
                "-G", "--get" -> get = true
                "--compressed" -> compressed = true
                "--http2", "--http2-prior-knowledge", "--http3", "--http3-only" -> requestVersion = "HTTP/2"
                "--http1.1" -> requestVersion = "HTTP/1.1"
                "--http1.0" -> requestVersion = "HTTP/1.0"
                "-v", "--verbose", "-i", "--include", "-s", "--silent", "-S", "--show-error",
                "-k", "--insecure", "-L", "--location", "--tr-encoding", "-g", "--globoff",
                "-f", "--fail", "--fail-with-body", "-N", "--no-buffer", "-4", "--ipv4", "-6", "--ipv6",
                "--raw", "--no-keepalive", "--tcp-nodelay", "--path-as-is", "-O", "--remote-name",
                "-J", "--remote-header-name", "--create-dirs", "--tlsv1", "--tlsv1.0", "--tlsv1.1",
                "--tlsv1.2", "--tlsv1.3", "--ssl", "--ssl-reqd",
                "-h", "--help", "-q", "--disable", "-V", "--version", "-Z", "--parallel",
                "--progress-bar", "--no-progress-meter", "--trace-time", "--http0.9" -> Unit
                else -> throw IllegalArgumentException("Unsupported cURL option: $option. No request was sent.")
            }
        }
        fun valueOption(option: String, inline: String?) {
            val value = inline ?: take(option)
            when (option) {
                "-X", "--request" -> method = value
                "-H", "--header" -> addHeaderField(value)
                "-A", "--user-agent" -> {
                    userAgent = value
                    if (value.isEmpty()) suppress("User-Agent")
                }
                "-e", "--referer" -> referer = value
                "-b", "--cookie" -> cookies.add(value)
                "-u", "--user" -> credentials = value
                "--oauth2-bearer" -> bearer = value
                "-d", "--data", "--data-ascii", "--data-binary" -> data.add(literal(value))
                "--data-raw" -> data.add(value)
                "--data-urlencode" -> {
                    require('=' in value || '@' !in value) {
                        "File-backed --data-urlencode is unavailable; paste the value instead."
                    }
                    data.add(if ('=' in value) {
                        val name = value.substringBefore('=')
                        (if (name.isEmpty()) "" else "$name=") + encode(value.substringAfter('='))
                    } else encode(value))
                }
                "-F", "--form", "--form-string" -> {
                    require('=' in value) { "Use --form name=value." }
                    val name = value.substringBefore('=')
                    val item = value.substringAfter('=')
                    require(name.isNotEmpty() && name.length <= 256 && name.none { it.code < 32 || it in "\"\\" } &&
                        ';' !in item && (option == "--form-string" ||
                            !item.startsWith('@') && !item.startsWith('<'))) {
                        "Only literal --form name=value is supported; paste file bodies manually."
                    }
                    forms.add(name to item)
                }
                "-T", "--upload-file" -> upload = true
                "--json" -> jsonBody = value
                "--url" -> {
                    require(url == null) { "Import one URL per request." }
                    url = value
                }
                in IGNORED_VALUE_OPTIONS -> Unit
                else -> throw IllegalArgumentException("Unsupported cURL option: $option. No request was sent.")
            }
        }

        while (i < words.size) {
            val arg = words[i++]
            when {
                endOfOptions || !arg.startsWith('-') || arg == "-" -> {
                    require(url == null) { "Import one URL per request; shell operators are not supported." }
                    url = arg
                }
                arg == "--" -> endOfOptions = true
                arg.startsWith("--") -> {
                    val name = arg.substringBefore('=')
                    val inline = if ('=' in arg) arg.substringAfter('=') else null
                    if (name in LONG_VALUE_OPTIONS) valueOption(name, inline)
                    else {
                        require(inline == null) { "Unsupported cURL option: $arg. No request was sent." }
                        booleanOption(name)
                    }
                }
                else -> {
                    // Clustered short flags stop at the first value-taking flag with an attached value.
                    var j = 1
                    while (j < arg.length) {
                        val flag = arg[j]
                        if (flag in SHORT_BOOLEAN) {
                            booleanOption("-$flag")
                            j++
                            continue
                        }
                        require(flag in SHORT_VALUE) { "Unsupported cURL option: -$flag. No request was sent." }
                        valueOption("-$flag", arg.substring(j + 1).ifEmpty { null })
                        break
                    }
                }
            }
        }
        val target = url ?: throw IllegalArgumentException("Add one HTTP(S) URL to the cURL command.")
        val uri = runCatching { URI(curlUrl(target)) }.getOrNull()
        require(uri != null && uri.scheme?.lowercase() in setOf("http", "https") && uri.host != null &&
            uri.rawUserInfo == null && uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535)) {
            "Use one HTTP(S) URL without embedded credentials or a fragment."
        }
        targetHost(uri)
        val scheme = uri.scheme.lowercase()
        val json = jsonBody
        require(forms.isEmpty() || data.isEmpty()) { "Do not mix --form and --data." }
        require(json == null || (data.isEmpty() && forms.isEmpty())) { "Do not mix --json with --data or --form." }
        require(!get || forms.isEmpty()) { "--get cannot be combined with --form." }
        require(!get || json == null) { "--get cannot be combined with --json." }
        if (compressed && !hasExplicit("Accept-Encoding")) addHeader("Accept-Encoding", "gzip, deflate")
        if (!hasExplicit("Host")) addHeader("Host", uri.rawAuthority)
        require(headers.filter { it.first.equals("Host", true) }.singleOrNull()?.second.equals(uri.rawAuthority, true)) {
            "The Host header must match the cURL URL."
        }
        if (userAgent != null && userAgent.isNotEmpty() && !hasExplicit("User-Agent")) addHeader("User-Agent", userAgent)
        if (referer != null && !hasExplicit("Referer")) addHeader("Referer", referer)
        if (!hasExplicit("Cookie") && cookies.isNotEmpty()) {
            // A bare word without `=`/`;` names a cookie jar file, which is never read.
            require(cookies.all { '=' in it || ';' in it }) {
                "Cookie files are unavailable; paste name=value cookies."
            }
            addHeader("Cookie", cookies.joinToString("; "))
        }
        if (!hasExplicit("Authorization")) {
            if (bearer != null) addHeader("Authorization", "Bearer $bearer")
            else if (credentials != null) {
                val user = if (':' in credentials) credentials else "$credentials:"
                addHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(commandBytes(user)))
            }
        }
        var path = uri.rawPath.orEmpty().ifEmpty { "/" } + uri.rawQuery?.let { "?$it" }.orEmpty()
        val boundary = "----T4xRepeater" + java.util.UUID.randomUUID().toString().replace("-", "")
        var body = when {
            json != null -> json
            forms.isNotEmpty() -> forms.joinToString("") { (name, item) ->
                "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$item\r\n"
            } + "--$boundary--\r\n"
            else -> data.joinToString("&")
        }
        if (get && body.isNotEmpty()) {
            path += (if ('?' in path) "&" else "?") + body
            body = ""
        }
        val verb = method ?: when {
            head -> "HEAD"
            get -> "GET"
            upload -> "PUT"
            json != null || data.isNotEmpty() || forms.isNotEmpty() -> "POST"
            else -> "GET"
        }
        when {
            json != null -> {
                if (!hasExplicit("Content-Type")) addHeader("Content-Type", "application/json")
                if (!hasExplicit("Accept") && !isSuppressed("Accept")) addHeader("Accept", "application/json")
            }
            forms.isNotEmpty() -> {
                require(!hasExplicit("Content-Type")) {
                    "Remove the manual multipart Content-Type so a matching boundary can be generated."
                }
                addHeader("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            data.isNotEmpty() && !get && !hasExplicit("Content-Type") ->
                addHeader("Content-Type", "application/x-www-form-urlencoded")
        }
        // curl sends default UA/Accept fields; preserve explicit removal (`-H "Name:"`,
        // `Name;`, `-A ""`) so researchers can test missing-field behavior.
        if (!hasExplicit("User-Agent") && !isSuppressed("User-Agent")) addHeader("User-Agent", "T4xSuite/1.4")
        if (!hasExplicit("Accept") && !isSuppressed("Accept")) addHeader("Accept", "*/*")
        // Encode command text explicitly to UTF-8 bytes in the existing Latin-1 byte-oriented editor.
        val byteBody = commandBytes(body).toString(Charsets.ISO_8859_1)
        if (!get && byteBody.isEmpty() && (json != null || data.isNotEmpty()) && !hasExplicit("Content-Length")) {
            addHeader("Content-Length", "0")
        }
        val raw = canonical("$verb $path $requestVersion\r\n" +
            headers.joinToString("\r\n") { "${it.first}: ${it.second}" } + "\r\n\r\n" + byteBody)
        // Apply exactly the same strict framing/host/security validator as a manually authored send.
        request(raw, repeaterScheme = scheme)
        return CurlRequest(raw, scheme)
    }

    private fun encode(value: String) = commandBytes(value).joinToString("") { byte ->
        val n = byte.toInt() and 255
        if (n in 65..90 || n in 97..122 || n in 48..57 || n.toChar() in "-._~") n.toChar().toString()
        else "%%%02X".format(java.util.Locale.ROOT, n)
    }

    // ANSI-C octal/hex escapes are bytes, whereas literal Unicode and \u/\U are UTF-8.
    // Private low-surrogate markers survive token joining without confusing the two.
    private fun commandBytes(value: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var start = 0
        var i = 0
        while (i < value.length) {
            if (value[i].isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate()) { i += 2; continue }
            if (value[i].code in 0xdc80..0xdcff) {
                out.write(value.substring(start, i).toByteArray(Charsets.UTF_8))
                out.write(value[i].code - 0xdc00)
                start = i + 1
            } else require(!value[i].isSurrogate()) { "Invalid Unicode in cURL text." }
            i++
        }
        out.write(value.substring(start).toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    /** curl accepts a bare `host[:port]/path`; only an explicit `:443` authority selects HTTPS. */
    private fun curlUrl(text: String): String {
        if ("://" in text) return text
        val authority = text.substringBefore('/').substringBefore('?')
        return (if (authority.endsWith(":443")) "https://" else "http://") + text
    }

    /**
     * Bounded POSIX/CMD/PowerShell tokenization with no expansion, subprocesses or filesystem
     * access. Backslash, caret and backtick line continuations are accepted; single quotes stay
     * strictly literal, double quotes handle `\"`, `\\`, `\$`, CMD `""`, and `$'…'` is ANSI-C.
     */
    private fun shellWords(text: String): List<String> {
        val words = mutableListOf<String>()
        val word = StringBuilder()
        var quote = ' '
        var ansi = false
        var started = false
        var i = 0
        fun flush() {
            if (!started) return
            words.add(word.toString())
            require(words.size <= 512) { "Too many cURL arguments." }
            word.setLength(0)
            started = false
        }
        fun continuation(at: Int): Int = when {
            text.getOrNull(at) == '\n' -> at + 1
            text.getOrNull(at) == '\r' && text.getOrNull(at + 1) == '\n' -> at + 2
            else -> 0
        }
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            when {
                c == '\\' && (quote != '\'' || ansi) -> {
                    if (next == null) throw IllegalArgumentException("Incomplete cURL escape.")
                    val skip = continuation(i + 1)
                    if (skip > 0) i = skip
                    else if (ansi) i = ansiEscape(text, i + 1, word)
                    else {
                        i += 2
                        // POSIX keeps a backslash before any other double-quoted character.
                        if (quote == '"' && next !in charArrayOf('$', '`', '"', '\\')) word.append('\\')
                        word.append(next)
                        started = true
                    }
                }
                quote == '\'' -> {
                    if (c == '\'') { quote = ' '; ansi = false; i++ } else { word.append(c); i++ }
                }
                quote == '"' -> when {
                    // CMD doubles a quote to keep it literal.
                    c == '"' && next == '"' -> { word.append('"'); i += 2 }
                    c == '"' -> { quote = ' '; i++ }
                    c == '$' || c == '`' ->
                        throw IllegalArgumentException("Shell expansion is unavailable; use literal quoted values.")
                    else -> { word.append(c); i++ }
                }
                (c == '^' || c == '`') && continuation(i + 1) > 0 -> i = continuation(i + 1)
                c == '$' && next == '\'' -> { i += 2; quote = '\''; ansi = true; started = true }
                c == '\'' || c == '"' -> { quote = c; ansi = false; i++; started = true }
                c == '^' && next != null && next in CARET_ESCAPES -> { word.append(next); i += 2; started = true }
                c.isWhitespace() -> { flush(); i++ }
                c in charArrayOf(';', '&', '|', '<', '>', '`', '$') ->
                    throw IllegalArgumentException("Shell execution/expansion is unavailable.")
                else -> { word.append(c); i++; started = true }
            }
        }
        require(quote == ' ') { "Close the cURL quote before importing." }
        flush()
        return words
    }

    /** Decode one ANSI-C escape at [at] (just past the backslash) and return the next index. */
    private fun ansiEscape(text: String, at: Int, out: StringBuilder): Int {
        val escape = text[at]
        var i = at + 1
        when (escape) {
            'n' -> out.append('\n')
            'r' -> out.append('\r')
            't' -> out.append('\t')
            'a' -> out.append('\u0007')
            'b' -> out.append('\b')
            'f' -> out.append('\u000c')
            'v' -> out.append('\u000b')
            'e', 'E' -> out.append('\u001b')
            '\\', '\'', '"', '?' -> out.append(escape)
            'x', 'u', 'U' -> {
                val max = if (escape == 'x') 2 else if (escape == 'u') 4 else 8
                val begin = i
                while (i < text.length && i - begin < max && text[i].digitToIntOrNull(16) != null) i++
                require(i > begin && (escape == 'x' || i - begin == max)) { "Invalid ANSI-C hex escape." }
                val point = text.substring(begin, i).toLong(16)
                require(point in 1..0x10ffff && point !in 0xd800..0xdfff) { "Invalid ANSI-C code point." }
                if (escape == 'x' && point >= 128) out.append((0xdc00 + point.toInt()).toChar())
                else out.appendCodePoint(point.toInt())
            }
            in '0'..'7' -> {
                val begin = at
                while (i < text.length && i - begin < 3 && text[i] in '0'..'7') i++
                val byte = text.substring(begin, i).toInt(8)
                require(byte in 1..255) { "ANSI-C byte must be nonzero and at most 255." }
                out.append((if (byte >= 128) 0xdc00 + byte else byte).toChar())
            }
            else -> throw IllegalArgumentException("Unsupported ANSI-C escape: \\$escape")
        }
        return i
    }

    /** Direct-request convenience only. Never infer a body or repair malformed header lines. */
    fun normalizeHeaderOnlyRequest(text: String): String {
        if (text.length > PlainHttpRequest.MAX_HEAD || Regex("\r?\n\r?\n").containsMatchIn(text)) return text
        val head = text.replace("\r\n", "\n").removeSuffix("\n")
        if ('\r' in head || head.any { it.code > 255 || it == '\u0000' }) return text
        val lines = head.split('\n')
        if (lines.size < 2 || !Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+ \\S+ HTTP/(?:1\\.1|1\\.0|2(?:\\.0)?)", RegexOption.IGNORE_CASE)
                .matches(lines.first())) return text
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0 || !Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+").matches(line.substring(0, colon))) return text
            val value = line.substring(colon + 1)
            if (value.any { (it.code < 32 && it != '\t') || it.code == 127 }) return text
            // A declared nonempty body must not silently become an empty request.
            val name = line.substring(0, colon)
            if (name.equals("Transfer-Encoding", true) || name.equals("Content-Length", true) &&
                (!value.trim().matches(Regex("[0-9]+")) || value.trim().toLongOrNull() != 0L)) return text
        }
        return lines.joinToString("\r\n") + "\r\n\r\n"
    }

    private fun canonical(text: String): String {
        require(text.length <= PlainHttpRequest.MAX_HEAD + PlainHttpRequest.MAX_BODY) { "Message exceeds the edit limit." }
        require(text.all { it.code <= 255 } && '\u0000' !in text) {
            "This is a byte-oriented editor. Encode non-Latin text (for example, URL encoding) before sending."
        }
        val separator = Regex("\r?\n\r?\n").find(text)
            ?: throw IllegalArgumentException("Leave a blank line between headers and body.")
        val head = text.substring(0, separator.range.first).replace("\r\n", "\n")
        require('\r' !in head) { "Use LF or CRLF header line endings." }
        val body = text.substring(separator.range.last + 1)
        require(body.length <= PlainHttpRequest.MAX_BODY) { "Body exceeds 1 MiB." }
        val lines = head.split('\n').toMutableList()
        val framing = lines.drop(1).map { it.substringBefore(':').lowercase(java.util.Locale.ROOT) }
        require(framing.groupingBy { it }.eachCount().none { (name, count) -> count > 1 && name in PlainHttpRequest.SINGLE_HEADERS } &&
            "transfer-encoding" !in framing) {
            "Remove duplicate routing/framing headers or Transfer-Encoding."
        }
        val lengthIndex = lines.indexOfFirst { it.substringBefore(':').equals("Content-Length", true) }
        if (lengthIndex >= 0) {
            require(lines[lengthIndex].substringAfter(':', "").trim().matches(Regex("[0-9]+"))) {
                "Content-Length must be a non-negative integer."
            }
            lines[lengthIndex] = "Content-Length: ${body.toByteArray(Charsets.ISO_8859_1).size}"
        } else if (body.isNotEmpty()) {
            lines.add("Content-Length: ${body.toByteArray(Charsets.ISO_8859_1).size}")
        }
        val result = lines.joinToString("\r\n") + "\r\n\r\n" + body
        require(result.indexOf("\r\n\r\n") <= PlainHttpRequest.MAX_HEAD) { "Headers exceed 32 KiB." }
        return result
    }
}

/** Android-free offline codecs and bounded paging contracts. No eval or networking. */
object WorkbenchTools {
    const val MAX_TEXT = 256 * 1024
    const val CHUNK_BYTES = 64 * 1024
    const val SMART_DECODE_BYTES = 512 * 1024
    const val WINDOW_CHARS = 256 * 1024

    interface ChunkSource {
        val length: Int
        val utf8: Boolean get() = false
        fun readChunk(offset: Int, maxBytes: Int = CHUNK_BYTES): ByteArray
    }

    /** Small worker-built projections only; large entities remain in their original spool. */
    class TextSource(value: String) : ChunkSource {
        override val utf8 = true
        private val bytes = value.toByteArray(Charsets.UTF_8)
        override val length get() = bytes.size
        override fun readChunk(offset: Int, maxBytes: Int): ByteArray =
            if (offset !in 0..length || maxBytes <= 0) ByteArray(0)
            else bytes.copyOfRange(offset, offset + minOf(length - offset, maxBytes, CHUNK_BYTES))
    }

    class PrefixSource(prefix: String, private val body: ChunkSource) : ChunkSource {
        private val bytes = prefix.toByteArray(Charsets.ISO_8859_1)
        override val length get() = bytes.size + body.length
        override fun readChunk(offset: Int, maxBytes: Int): ByteArray {
            if (offset !in 0..length || maxBytes <= 0) return byteArrayOf()
            val count = minOf(length - offset, maxBytes, CHUNK_BYTES)
            if (offset >= bytes.size) return body.readChunk(offset - bytes.size, count)
            val head = minOf(count, bytes.size - offset)
            val tail = if (head < count) body.readChunk(0, count - head) else byteArrayOf()
            check(head == count || tail.isNotEmpty()) { "Body cache unavailable" }
            return bytes.copyOfRange(offset, offset + head) + tail
        }
    }

    data class Page(val start: Int, val end: Int, val text: String)
    /** Whole-page eviction keeps the displayed byte range exact, including expanded Hex. */
    class RenderWindow {
        private val pages = java.util.ArrayDeque<Page>()
        var chars = 0; private set
        val start get() = pages.peekFirst()?.start ?: 0
        val end get() = pages.peekLast()?.end ?: 0
        fun append(page: Page): String {
            require(page.text.length <= WINDOW_CHARS && page.end >= page.start)
            pages.addLast(page); chars += page.text.length
            while (chars > WINDOW_CHARS) chars -= pages.removeFirst().text.length
            return buildString(chars) { pages.forEach { append(it.text) } }
        }
    }

    fun page(source: ChunkSource, offset: Int, hex: Boolean = false, utf8: Boolean = false): Page {
        val bytes = source.readChunk(offset, CHUNK_BYTES)
        check(bytes.isNotEmpty() || offset == source.length) { "Body unavailable; cache may have been cleared." }
        var used = bytes.size
        // Leave a split UTF-8 sequence for the next positional read; never split a surrogate.
        if (utf8 && offset + used < source.length) {
            var lead = used - 1
            while (lead >= 0 && bytes[lead].toInt() and 0xc0 == 0x80) lead--
            if (lead >= 0) {
                val n = bytes[lead].toInt() and 255
                val needed = when { n < 0x80 -> 1; n in 0xc2..0xdf -> 2; n in 0xe0..0xef -> 3; n in 0xf0..0xf4 -> 4; else -> 1 }
                if (used - lead < needed) used = lead
            }
        }
        val text = if (hex) chunkHex(bytes, offset) else String(bytes, 0, used, if (utf8) Charsets.UTF_8 else Charsets.ISO_8859_1)
        return Page(offset, offset + used, text)
    }

    /** Compact 32-byte rows keep an entire 64 KiB Hex page below the TextView ceiling. */
    fun chunkHex(bytes: ByteArray, base: Int = 0): String {
        require(bytes.size <= CHUNK_BYTES)
        val alphabet = "0123456789ABCDEF"
        return buildString {
            for (offset in bytes.indices step 32) {
                append((base + offset).toString(16).padStart(8, '0')).append("  ")
                for (column in 0 until 32) {
                    if (column % 4 == 0) append(' ')
                    if (offset + column < bytes.size) {
                        val n = bytes[offset + column].toInt() and 255
                        append(alphabet[n ushr 4]).append(alphabet[n and 15])
                    } else append("  ")
                }
                append(" |")
                for (index in offset until minOf(offset + 32, bytes.size)) {
                    val n = bytes[index].toInt() and 255; append(if (n in 32..126) n.toChar() else '.')
                }
                append("|\n")
            }
        }
    }

    fun rangeNotice(start: Int, end: Int, total: Int): String = "Bytes $start–$end / $total"
    const val MAX_LINES = 2000
    enum class Codec(val label: String) { BASE64("Base64"), URL("URL"), HTML("HTML Entities"), HEX("Hex"), UNICODE("Unicode"), GZIP("Gzip") }

    private fun utf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    private fun checkText(value: String) { require(value.length <= MAX_TEXT) { "Tool input/output exceeds 256 Ki characters." } }

    fun convert(value: String, codec: Codec, encode: Boolean): String {
        checkText(value)
        val bytes = value.toByteArray(Charsets.UTF_8)
        val result = when (codec) {
            Codec.BASE64 -> if (encode) Base64.getEncoder().encodeToString(bytes) else utf8(Base64.getDecoder().decode(value.trim()))
            Codec.URL -> if (encode) java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20") else java.net.URLDecoder.decode(value, "UTF-8")
            Codec.HEX -> if (encode) bytes.joinToString("") { "%02x".format(it.toInt() and 255) } else {
                val compact = value.filterNot { it.isWhitespace() }
                require(compact.length % 2 == 0 && compact.all { it.digitToIntOrNull(16) != null }) { "Use pairs of hexadecimal digits." }
                utf8(ByteArray(compact.length / 2) { compact.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
            }
            Codec.UNICODE -> if (encode) value.map { "\\u%04x".format(it.code) }.joinToString("") else buildString {
                var i = 0
                while (i < value.length) {
                    if (value[i] == '\\' && value.getOrNull(i + 1) == 'u') {
                        require(i + 6 <= value.length) { "Incomplete Unicode escape." }
                        append(value.substring(i + 2, i + 6).toInt(16).toChar()); i += 6
                    } else append(value[i++])
                }
                require(toString().toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == toString()) { "Unpaired Unicode surrogate." }
            }
            Codec.HTML -> if (encode) buildString {
                value.forEach { append(when (it) { '&' -> "&amp;"; '<' -> "&lt;"; '>' -> "&gt;"; '"' -> "&quot;"; '\'' -> "&#39;"; else -> it.toString() }) }
            } else Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos|nbsp);").replace(value) { match ->
                val entity = match.groupValues[1]
                when (entity) {
                    "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; "nbsp" -> "\u00a0"
                    else -> {
                        val point = if (entity.startsWith("#x")) entity.drop(2).toInt(16) else entity.drop(1).toInt()
                        require(Character.isValidCodePoint(point) && point !in 0xd800..0xdfff) { "Invalid HTML entity." }
                        String(Character.toChars(point))
                    }
                }
            }
            Codec.GZIP -> if (encode) {
                val out = java.io.ByteArrayOutputStream()
                java.util.zip.GZIPOutputStream(out).use { it.write(bytes) }
                Base64.getEncoder().encodeToString(out.toByteArray())
            } else {
                val out = java.io.ByteArrayOutputStream()
                java.util.zip.GZIPInputStream(Base64.getDecoder().decode(value.trim()).inputStream()).use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val n = input.read(buffer); if (n < 0) break
                        require(out.size() + n <= MAX_TEXT) { "Gzip output exceeds 256 KiB." }; out.write(buffer, 0, n)
                        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                    }
                }
                utf8(out.toByteArray())
            }
        }
        checkText(result)
        return result
    }

    private fun jsonObject(value: String): com.google.gson.JsonObject {
        checkText(value)
        // Bound nesting before Gson's tree parser. Braces inside strings are not structure.
        var depth = 0; var quoted = false; var escape = false
        for (c in value) {
            if (quoted) { if (escape) escape = false else if (c == '\\') escape = true else if (c == '"') quoted = false }
            else when (c) { '"' -> quoted = true; '{', '[' -> { depth++; require(depth <= 32) { "JSON nesting exceeds 32." } }; '}', ']' -> depth-- }
        }
        val reader = com.google.gson.stream.JsonReader(value.reader()).apply { strictness = com.google.gson.Strictness.STRICT }
        return reader.use {
            val parsed = com.google.gson.JsonParser.parseReader(it)
            require(it.peek() == com.google.gson.stream.JsonToken.END_DOCUMENT && parsed.isJsonObject) { "Supply one JSON object." }
            parsed.asJsonObject
        }
    }
    data class Jwt(val header: String, val payload: String, val expiration: String)
    fun inspectJwt(token: String, nowSeconds: Long = System.currentTimeMillis() / 1000): Jwt {
        checkText(token)
        val parts = token.trim().split('.')
        require(parts.size == 3 && parts[0].startsWith("eyJ")) { "Supply a three-part eyJ… JWT." }
        val header = jsonObject(utf8(Base64.getUrlDecoder().decode(parts[0])))
        val payload = jsonObject(utf8(Base64.getUrlDecoder().decode(parts[1])))
        val expiry = payload.get("exp")?.let {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber) { "exp must be numeric." }
            val seconds = runCatching { it.asBigDecimal }.getOrNull() ?: throw IllegalArgumentException("exp must be numeric.")
            if (seconds <= java.math.BigDecimal.valueOf(nowSeconds)) "Expired" else "Not expired"
        } ?: "No exp claim"
        val pretty = com.google.gson.GsonBuilder().setPrettyPrinting().create()
        return Jwt(pretty.toJson(header), pretty.toJson(payload), "$expiry · signature NOT verified")
    }
    fun tamperJwt(token: String, payload: String, preserveHeader: Boolean): String {
        inspectJwt(token)
        val header = if (preserveHeader) jsonObject(utf8(Base64.getUrlDecoder().decode(token.trim().substringBefore('.'))))
            else jsonObject("{\"alg\":\"none\",\"typ\":\"JWT\"}")
        val claims = jsonObject(payload)
        fun segment(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))
        return (segment(header.toString()) + "." + segment(claims.toString()) + ".").also { checkText(it) }
    }

    data class DiffLine(val kind: Char, val left: String?, val right: String?)
    /** Pure-Kotlin divide-and-conquer LCS: O(N*M) time, O(N+M) space, interruptible. */
    fun diff(a: String, b: String): List<DiffLine> {
        checkText(a); checkText(b)
        require(a.count { it == '\n' } < MAX_LINES && b.count { it == '\n' } < MAX_LINES) { "Diff limit: 2000 lines per slot." }
        val left = a.replace("\r\n", "\n").split('\n'); val right = b.replace("\r\n", "\n").split('\n')
        // Reused across every recursive range: 16,008 bytes of Int payload at 2000 lines.
        // Input strings, split lines and returned DiffLines are separate from this workspace.
        val lengths = IntArray(right.size + 1); val crossings = IntArray(right.size + 1)
        val lines = mutableListOf<DiffLine>()
        fun checkInterrupted() {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        }
        fun midpoint(aStart: Int, aEnd: Int, bStart: Int, bEnd: Int, middle: Int): Int {
            lengths.fill(0, bStart, bEnd + 1)
            // Suffix LCS lengths at the middle row, with one rolling row.
            for (i in aEnd - 1 downTo middle) {
                checkInterrupted()
                var diagonal = 0
                for (j in bEnd - 1 downTo bStart) {
                    val down = lengths[j]
                    lengths[j] = if (left[i] == right[j]) diagonal + 1 else maxOf(down, lengths[j + 1])
                    diagonal = down
                }
            }
            // Propagate where the chosen path first reaches the middle row. Unlike
            // an arbitrary optimal split, this preserves equality-first and then
            // removal-first ties exactly, including duplicate headers/blank lines.
            for (j in bStart..bEnd) crossings[j] = j
            for (i in middle - 1 downTo aStart) {
                checkInterrupted()
                var diagonal = 0; var diagonalCrossing = bEnd
                for (j in bEnd - 1 downTo bStart) {
                    val down = lengths[j]; val downCrossing = crossings[j]
                    when {
                        left[i] == right[j] -> { lengths[j] = diagonal + 1; crossings[j] = diagonalCrossing }
                        down >= lengths[j + 1] -> lengths[j] = down
                        else -> { lengths[j] = lengths[j + 1]; crossings[j] = crossings[j + 1] }
                    }
                    diagonal = down; diagonalCrossing = downCrossing
                }
            }
            return crossings[bStart]
        }
        fun reconstruct(aStart: Int, aEnd: Int, bStart: Int, bEnd: Int) {
            checkInterrupted()
            var i = aStart; var j = bStart
            while (i < aEnd && j < bEnd && left[i] == right[j]) {
                lines.add(DiffLine(' ', left[i++], right[j++]))
            }
            when {
                i == aEnd -> for (k in j until bEnd) lines.add(DiffLine('+', null, right[k]))
                j == bEnd -> for (k in i until aEnd) lines.add(DiffLine('-', left[k], null))
                aEnd - i == 1 -> {
                    var match = j
                    while (match < bEnd && left[i] != right[match]) match++
                    if (match == bEnd) lines.add(DiffLine('-', left[i], null))
                    for (k in j until match) lines.add(DiffLine('+', null, right[k]))
                    if (match < bEnd) {
                        lines.add(DiffLine(' ', left[i], right[match]))
                        for (k in match + 1 until bEnd) lines.add(DiffLine('+', null, right[k]))
                    }
                }
                else -> {
                    val middle = i + (aEnd - i) / 2
                    val split = midpoint(i, aEnd, j, bEnd, middle)
                    // Both children reuse the buffers; only scalar bounds live on
                    // the O(log N) stack. No slices, reversed copies or saved rows.
                    reconstruct(i, middle, j, split)
                    reconstruct(middle, aEnd, split, bEnd)
                }
            }
        }
        reconstruct(0, left.size, 0, right.size)
        return lines
    }
    fun matches(query: String, row: ProxyExchange): Boolean = query.isEmpty() ||
        row.target.contains(query, true) || row.method.contains(query, true) || row.request.contains(query, true) ||
        row.responseHeaders.contains(query, true) || row.responseMime.contains(query, true) || row.status.toString().contains(query, true) ||
        (row.responseBody.isNotEmpty() && (row.responseBody.toString(Charsets.UTF_8).contains(query, true) ||
            row.responseBody.toString(Charsets.ISO_8859_1).contains(query, true)))
}
