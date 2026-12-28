package dev.t4xsuite.hub

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.ConnectException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** Standalone engines only: no Android, proxy runtime, WebView, VPN or AI dependencies. */
object HubEngine {
    private const val CRT_CONNECT_TIMEOUT_MS = 6000
    private const val CRT_READ_TIMEOUT_MS = 10000
    private const val CRT_SOURCE_ATTEMPTS = 2
    private const val CRT_RETRY_DELAY_MS = 250L
    private val CRT_TRANSIENT_STATUS_CODES = setOf(429, 500, 502, 503, 504)
    private val commonKeys = setOf("schema", "id", "type", "name", "version", "author", "description", "icon_svg", "icon_base64")
    private val versionPattern = Regex("(0|[1-9][0-9]*)(\\.(0|[1-9][0-9]*))*(-[0-9A-Za-z-]+(\\.[0-9A-Za-z-]+)*)?(\\+[0-9A-Za-z-]+(\\.[0-9A-Za-z-]+)*)?")

    /** Shared by SAF imports, inline JSON and direct engine callers; bad entries never poison a run. */
    private class FuzzWordFilter(var truncated: Boolean = false, var skippedWords: Int = 0) {
        val words = LinkedHashSet<String>()
        private var bytes = 0
        fun skip(oversized: Boolean = false) { skippedWords++; truncated = truncated || oversized }
        fun add(raw: String) {
            val word = raw.removePrefix("\uFEFF").trim(' ')
            if (word.isBlank() || word.startsWith('#')) return
            if (word.length > HubLimits.MAX_FUZZ_WORD_CHARS) { skip(true); return }
            if (word.any { it.isISOControl() }) { skip(); return }
            if (word in words) return
            val size = word.toByteArray(Charsets.UTF_8).size
            if (words.size >= HubLimits.MAX_FUZZ_WORDS || bytes + size > HubLimits.MAX_FUZZ_WORDLIST_BYTES) {
                truncated = true; return
            }
            words.add(word); bytes += size
        }
        fun result() = FuzzWordlist(frozen(words), truncated, skippedWords)
    }

    /** Never readLine(): one hostile line must not allocate the entire document. */
    fun readFuzzWordlist(input: InputStream, cancellation: FuzzCancellation = FuzzCancellation()): FuzzWordlist {
        val filter = FuzzWordFilter()
        val line = ByteArrayOutputStream(256)
        var bytes = 0; var overflow = false
        fun flush() {
            if (overflow) filter.skip(true) else {
                try { filter.add(decodeUtf8(line.toByteArray())) }
                catch (_: java.nio.charset.CharacterCodingException) { filter.skip() }
            }
            line.reset(); overflow = false
        }
        val registration = cancellation.register { runCatching { input.close() } }
        try {
            val buffer = ByteArray(8192)
            loop@ while (bytes < HubLimits.MAX_FUZZ_WORDLIST_BYTES) {
                cancellation.check()
                val count = input.read(buffer, 0, minOf(buffer.size, HubLimits.MAX_FUZZ_WORDLIST_BYTES - bytes))
                if (count < 0) { flush(); return filter.result() }
                bytes += count
                for (i in 0 until count) {
                    val b = buffer[i].toInt() and 255
                    if (b == 10 || b == 13) {
                        flush()
                        if (filter.words.size == HubLimits.MAX_FUZZ_WORDS) {
                            filter.truncated = true
                            break@loop
                        }
                    } else if (line.size() < 2048) line.write(b) else overflow = true
                }
            }
            // At the byte cap a partial line is deliberately discarded, never turned into a word.
            filter.truncated = true
            return filter.result()
        } finally { cancellation.unregister(registration) }
    }

    fun parseFuzzConfig(json: String, importedWords: List<String> = emptyList()): FuzzConfig {
        return parseFuzzConfig(parseFuzzEnvelope(json), importedWords)
    }

    internal fun parseFuzzEnvelope(json: String): JsonObject = parseJson(json, HubLimits.MAX_FUZZ_CONFIG_BYTES,
        HubLimits.MAX_FUZZ_WORDS, 100_600, 64).objectValue()

    internal fun parseFuzzConfig(obj: JsonObject, importedWords: List<String> = emptyList()): FuzzConfig {
        obj.onlyKeys(setOf("url", "wordlistId", "words", "method", "headers", "body", "threads", "delayMs",
            "autoCalibrate", "recursive", "maxDepth", "extensions", "matchCodes", "filterCodes", "filterSizes", "filterWords", "action"))
        fun text(key: String, default: String, max: Int): String = if (!obj.has(key)) default else {
            val value = obj[key]; require(value.isJsonPrimitive && value.asJsonPrimitive.isString)
            value.asString.also { requireUtf8Size(it, max) }
        }
        fun number(key: String, default: Int): Int = if (!obj.has(key)) default else {
            val value = obj[key]; require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber && Regex("-?[0-9]{1,9}").matches(value.asString))
            value.asInt
        }
        fun flag(key: String, default: Boolean): Boolean = if (!obj.has(key)) default else {
            val value = obj[key]; require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean); value.asBoolean
        }
        fun list(key: String, max: Int): List<JsonElement> = if (!obj.has(key)) emptyList() else {
            require(obj[key].isJsonArray && obj[key].asJsonArray.size() <= max); obj[key].asJsonArray.toList()
        }
        fun codes(key: String, default: Set<Int> = emptySet()): Set<Int> = if (!obj.has(key)) default else
            list(key, 500).map { it.intValue(100, 599) }.toSet()
        fun metrics(key: String) = list(key, 1000).map {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber && Regex("[0-9]{1,5}").matches(it.asString))
            it.asInt.also { n -> require(n in 0..HubLimits.MAX_FUZZ_RESPONSE_BYTES) }
        }.toSet()
        val headers = if (!obj.has("headers")) emptyMap() else {
            val values = obj["headers"].objectValue(); require(values.size() <= 64)
            values.entrySet().associate { (key, value) -> key to value.stringValue(HubLimits.MAX_HTML_BRIDGE_HEADERS_BYTES) }
        }
        val filter = FuzzWordFilter()
        importedWords.forEach(filter::add)
        list("words", HubLimits.MAX_FUZZ_WORDS).forEach {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "Words must be strings" }
            filter.add(it.asString)
        }
        return validateFuzzConfig(FuzzConfig(text("url", "", 4096), frozen(filter.words), text("method", "GET", 8), headers,
            text("body", "", HubLimits.MAX_HTML_BRIDGE_REQUEST_BYTES), number("threads", 8), number("delayMs", 0),
            flag("autoCalibrate", true), flag("recursive", false), number("maxDepth", 1),
            list("extensions", 16).map { it.stringValue(16) }, codes("matchCodes", FuzzConfig("", emptyList()).matchCodes),
            codes("filterCodes"), metrics("filterSizes"), metrics("filterWords"), filter.truncated, filter.skippedWords))
    }

    private fun validateFuzzConfig(config: FuzzConfig): FuzzConfig {
        val uri = httpUri(config.url)
        require(!uri.rawAuthority.contains("FUZZ")) { "FUZZ must stay within the target origin" }
        require(config.method in setOf("GET", "HEAD", "POST", "PUT", "OPTIONS")) { "Unsupported fuzz method" }
        require(config.body.isEmpty() || config.method !in setOf("GET", "HEAD")) { "GET/HEAD cannot carry a body" }
        requireUtf8Size(config.body, HubLimits.MAX_HTML_BRIDGE_REQUEST_BYTES)
        require(config.headers.size <= 64)
        var headerBytes = 0
        config.headers.forEach { (key, value) ->
            require(key.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,128}")) && key.lowercase(Locale.ROOT) !in
                setOf("host", "content-length", "connection", "transfer-encoding", "proxy-authorization", "accept-encoding")) { "Invalid or restricted header" }
            require(value.none { it < ' ' || it == '\u007f' }) { "Invalid header value" }
            headerBytes += key.toByteArray(Charsets.UTF_8).size + value.toByteArray(Charsets.UTF_8).size
        }
        require(headerBytes <= HubLimits.MAX_HTML_BRIDGE_HEADERS_BYTES)
        require(config.words.size <= HubLimits.MAX_FUZZ_WORDS)
        val filter = FuzzWordFilter(config.truncated, config.skippedWords)
        config.words.forEach(filter::add)
        require(filter.words.isNotEmpty()) { "No usable words remain after filtering" }
        require(config.extensions.size <= 16 && config.extensions.all { Regex("\\.?[A-Za-z0-9_-]{1,15}").matches(it) })
        require((config.matchCodes + config.filterCodes).all { it in 100..599 })
        require((config.filterSizes + config.filterWords).all { it in 0..HubLimits.MAX_FUZZ_RESPONSE_BYTES })
        val hasMarker = "FUZZ" in config.url || "FUZZ" in config.body || config.headers.any { "FUZZ" in it.value }
        val url = if (hasMarker) uri.toASCIIString() else "${uri.scheme}://${uri.rawAuthority}${uri.rawPath.trimEnd('/')}/FUZZ" +
            (uri.rawQuery?.let { "?$it" } ?: "")
        return config.copy(url = url, words = frozen(filter.words), truncated = filter.truncated, skippedWords = filter.skippedWords,
            threads = config.threads.coerceIn(1, 24), delayMs = config.delayMs.coerceIn(0, 2000),
            maxDepth = config.maxDepth.coerceIn(1, 3), extensions = config.extensions.map { ".${it.removePrefix(".")}" }.distinct())
    }

    /** Only `threads` long-lived tasks are submitted; payload products and recursion stay lazy. */
    fun runFuzz(config: FuzzConfig, cancellation: FuzzCancellation = FuzzCancellation(),
                onProgress: (FuzzResult) -> Unit = {}): FuzzResult =
        runFuzzWithTransport(config, cancellation, onProgress, ::fuzzRequest)

    /** Same scheduler/budgets; deterministic transport permits a full 100k budget regression offline. */
    internal fun runFuzzWithTransport(config: FuzzConfig, cancellation: FuzzCancellation = FuzzCancellation(),
                onProgress: (FuzzResult) -> Unit = {},
                transport: (FuzzConfig, String, String, Int, FuzzCancellation) -> Pair<FuzzHit, Boolean>): FuzzResult {
        val c = validateFuzzConfig(config)
        val start = System.nanoTime()
        val lock = Any()
        var sent = 0; var errors = 0; var limited = 0; var waf = false; var truncated = c.truncated
        var hitBytes = 0; var baseline: FuzzBaseline? = null
        val hits = ArrayList<FuzzHit>()
        fun snapshot(includeHits: Boolean = true): FuzzResult = synchronized(lock) {
            val elapsed = (System.nanoTime() - start) / 1_000_000
            FuzzResult(totalSent = sent, elapsedMs = elapsed, reqPerSec = sent * 1000.0 / maxOf(1, elapsed),
                errorCount = errors, rateLimitCount = limited, wafDetected = waf,
                wafHint = when { waf -> "Cloudflare challenge detected; reduce threads or delay and review authorization."
                    limited > 0 -> "HTTP 429 rate limiting; reduce threads or increase delay."
                    errors > 0 -> "Network, TLS or timeout errors; check target reachability."; else -> "" },
                truncated = truncated, calibratedBaseline = baseline, hits = if (includeHits) frozen(hits) else emptyList(),
                cancelled = cancellation.isCancelled, skippedWords = c.skippedWords)
        }
        fun request(url: String, word: String, depth: Int): FuzzHit? {
            cancellation.check()
            synchronized(lock) { if (sent >= HubLimits.MAX_FUZZ_REQUESTS) { truncated = true; return null }; sent++ }
            return try {
                val encoded = URLEncoder.encode(word, "UTF-8").replace("+", "%20").replace("%2F", "/")
                val expanded = replaceFuzzBounded(url, encoded, 4096)
                val response = transport(c, expanded, word, depth, cancellation)
                synchronized(lock) { if (response.first.status == 429) limited++; waf = waf || response.second }
                response.first
            } catch (_: Exception) {
                if (!cancellation.isCancelled && !Thread.currentThread().isInterrupted) synchronized(lock) { errors++ }
                null
            }
        }
        data class Pass(val template: String, val depth: Int, var index: Int = 0)
        val passes = java.util.ArrayDeque<Pass>()
        passes.add(Pass(c.url, 0))
        val directories = HashSet<String>()
        var directoryBytes = 0
        val variants = listOf("") + c.extensions
        fun next(): Triple<String, String, Int>? = synchronized(lock) {
            if (sent >= HubLimits.MAX_FUZZ_REQUESTS) { if (passes.isNotEmpty()) truncated = true; return null }
            while (passes.isNotEmpty()) {
                val pass = passes.first
                if (pass.index >= c.words.size * variants.size) { passes.removeFirst(); continue }
                val index = pass.index++
                val base = c.words[index / variants.size]
                val ext = variants[index % variants.size]
                // Extension variants apply to directory words, never duplicate an existing file suffix.
                if (ext.isNotEmpty() && base.substringAfterLast('/').contains('.')) continue
                val word = base.trimEnd('/') + ext + if (ext.isEmpty() && base.endsWith('/')) "/" else ""
                return Triple(pass.template, word, pass.depth)
            }
            null
        }
        val pool = java.util.concurrent.ThreadPoolExecutor(c.threads, c.threads, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.ArrayBlockingQueue<Runnable>(c.threads), { task ->
                Thread(task, "t4xsuite-fuzz-worker").apply { isDaemon = true }
            }, java.util.concurrent.ThreadPoolExecutor.AbortPolicy())
        val jobs = ArrayList<java.util.concurrent.Future<*>>()
        val registration = cancellation.register { pool.shutdownNow(); synchronized(jobs) { jobs.forEach { it.cancel(true) } } }
        try {
            if (c.autoCalibrate && !cancellation.isCancelled) {
                val uri = httpUri(c.url)
                val origin = "${uri.scheme}://${uri.rawAuthority}"
                val a = request("$origin/t4x_cal_${java.util.UUID.randomUUID()}", "t4x_cal", 0)
                val b = request("$origin/t4x_cal_${java.util.UUID.randomUUID()}", "t4x_cal", 0)
                if (a != null && b != null && a.status != 404 && a.status == b.status && (a.length == b.length || a.words == b.words)) {
                    baseline = FuzzBaseline(a.status, a.length, a.words, a.length == b.length, a.words == b.words)
                }
            }
            repeat(c.threads) {
                if (cancellation.isCancelled) return@repeat
                val job = pool.submit {
                    try {
                        while (!cancellation.isCancelled) {
                            val task = next() ?: break
                            cancellation.pause(c.delayMs)
                            val hit = request(task.first, task.second, task.third)
                            if (hit != null) synchronized(lock) {
                                val cal = baseline
                                val wildcard = cal != null && hit.status == cal.calibratedStatus &&
                                    ((cal.matchLength && hit.length == cal.calibratedLength) || (cal.matchWords && hit.words == cal.calibratedWords))
                                if (!wildcard && hit.status in c.matchCodes && hit.status !in c.filterCodes &&
                                    hit.length !in c.filterSizes && hit.words !in c.filterWords) {
                                    val size = 128 + hit.url.length * 2 + hit.word.length * 2 + hit.location.length * 2
                                    if (hits.size < HubLimits.MAX_FUZZ_HITS && hitBytes + size <= HubLimits.MAX_FUZZ_HIT_BYTES) {
                                        hits.add(hit); hitBytes += size
                                    } else truncated = true
                                    val uri = URI(hit.url)
                                    val path = uri.rawPath.trimEnd('/')
                                    if (c.recursive && "FUZZ" in URI(c.url).rawPath && hit.depth < c.maxDepth &&
                                        hit.status in setOf(200, 301, 302, 307, 308, 403) &&
                                        (uri.rawPath.endsWith('/') || '.' !in uri.path.trimEnd('/').substringAfterLast('/'))) {
                                        val template = "${uri.scheme}://${uri.rawAuthority}$path/FUZZ" + (uri.rawQuery?.let { "?$it" } ?: "")
                                        if (template !in directories) {
                                            if (directories.size < 2500 && directoryBytes + template.length * 2 <= 4 * 1024 * 1024 && template.length <= 4096) {
                                                directories.add(template); directoryBytes += template.length * 2
                                                passes.add(Pass(template, hit.depth + 1))
                                            } else truncated = true
                                        }
                                    }
                                }
                            }
                        }
                    } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                }
                synchronized(jobs) { jobs.add(job) }
                if (cancellation.isCancelled) job.cancel(true)
            }
            // Coordinator alone publishes bounded snapshots, at most four per second.
            while (synchronized(jobs) { jobs.any { !it.isDone } } && !cancellation.isCancelled) {
                onProgress(snapshot())
                cancellation.pause(250)
            }
            synchronized(jobs) { jobs.toList() }.filter { !it.isCancelled }.forEach { it.get() }
        } catch (_: InterruptedException) {
            cancellation.cancel(); Thread.currentThread().interrupt()
        } catch (_: java.util.concurrent.CancellationException) { cancellation.cancel() }
        catch (failure: java.util.concurrent.RejectedExecutionException) { if (!cancellation.isCancelled) throw failure }
        finally {
            cancellation.unregister(registration)
            pool.shutdownNow()
            synchronized(jobs) { jobs.forEach { it.cancel(true) } }
            // Close active connections even if a worker failed before normal cleanup.
            cancellation.closeConnections()
        }
        return snapshot()
    }

    private fun fuzzRequest(config: FuzzConfig, url: String, word: String, depth: Int,
                            cancellation: FuzzCancellation): Pair<FuzzHit, Boolean> {
        val target = httpUri(url)
        val connection = target.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        val started = System.nanoTime()
        val registration = cancellation.registerConnection(connection)
        try {
            cancellation.check()
            connection.connectTimeout = 6000; connection.readTimeout = 8000
            connection.instanceFollowRedirects = false; connection.useCaches = false; connection.requestMethod = config.method
            connection.setRequestProperty("User-Agent", HubLimits.USER_AGENT)
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Connection", "close")
            var headerBytes = 0
            config.headers.forEach { (key, value) ->
                val replacement = replaceFuzzBounded(value, word, HubLimits.MAX_HTML_BRIDGE_HEADERS_BYTES)
                headerBytes += key.length + replacement.toByteArray(Charsets.UTF_8).size
                require(headerBytes <= HubLimits.MAX_HTML_BRIDGE_HEADERS_BYTES) { "Expanded headers exceed limit" }
                connection.setRequestProperty(key, replacement)
            }
            val body = replaceFuzzBounded(config.body, word, HubLimits.MAX_HTML_BRIDGE_REQUEST_BYTES)
            if (body.isNotEmpty()) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true; connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { cancellation.check(); it.write(bytes) }
            }
            val status = connection.responseCode
            var length = 0; var words = 0; var lines = 0; var inWord = false; var last = -1
            val snippet = ByteArrayOutputStream(4096)
            val buffer = ByteArray(4096)
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            stream?.use { input ->
                while (length < HubLimits.MAX_FUZZ_RESPONSE_BYTES) {
                    cancellation.check()
                    val count = input.read(buffer, 0, minOf(buffer.size, HubLimits.MAX_FUZZ_RESPONSE_BYTES - length))
                    if (count < 0) break
                    if (snippet.size() < 4096) snippet.write(buffer, 0, minOf(count, 4096 - snippet.size()))
                    length += count
                    for (i in 0 until count) {
                        val b = buffer[i].toInt() and 255
                        val whitespace = b in 9..13 || b == 32
                        if (!whitespace && !inWord) words++
                        inWord = !whitespace
                        if (b == 10) lines++
                        last = b
                    }
                }
            }
            if (length > 0 && last != 10) lines++
            val text = snippet.toString("UTF-8")
            val waf = status in setOf(403, 503) && (connection.getHeaderField("cf-mitigated") != null ||
                text.contains("Attention Required! | Cloudflare", true) || text.contains("Just a moment...", true))
            return FuzzHit(target.toASCIIString(), word, depth, status, length, words, lines,
                (System.nanoTime() - started) / 1_000_000, connection.getHeaderField("Location").orEmpty().take(2048)) to waf
        } finally { cancellation.unregisterConnection(registration); connection.disconnect() }
    }

    /** Preflight expansion length before replace allocates; repeated markers cannot amplify memory. */
    private fun replaceFuzzBounded(template: String, word: String, maxBytes: Int): String {
        var count = 0; var index = template.indexOf("FUZZ")
        while (index >= 0) { count++; index = template.indexOf("FUZZ", index + 4) }
        require(template.length.toLong() + count.toLong() * (word.length - 4) <= maxBytes) { "Expanded FUZZ value exceeds limit" }
        return template.replace("FUZZ", word).also { requireUtf8Size(it, maxBytes) }
    }

    /** Metadata-only classification; CONNECT tunnels never expose a script body. */
    fun isJavaScriptCapture(method: String, url: String, mime: String, contentType: String?): Boolean {
        if (method.equals("CONNECT", ignoreCase = true)) return false
        if (listOf(mime, contentType.orEmpty()).any { it.contains("javascript", true) || it.contains("ecmascript", true) }) return true
        val path = runCatching { URI(url.substringBefore('?').substringBefore('#')).path.orEmpty() }.getOrDefault("")
        return listOf(".js", ".mjs", ".cjs").any { path.endsWith(it, ignoreCase = true) }
    }

    /** Truncated UTF-8 inspection text, never an unbounded inflate or a replay-byte transformation. */
    fun decodeJsResponseBytes(rawBytes: ByteArray, contentEncoding: String?, maxChars: Int = 1_048_576): String {
        require(maxChars >= 0) { "Negative JavaScript text limit" }
        val limit = minOf(maxChars, 1_048_576)
        if (limit == 0) return ""
        fun text(input: InputStream): String = input.use {
            val output = ByteArrayOutputStream(minOf(limit, 8192))
            val buffer = ByteArray(minOf(limit, 8192))
            while (output.size() < limit) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = it.read(buffer, 0, minOf(buffer.size, limit - output.size()))
                if (count < 0) break
                output.write(buffer, 0, count)
            }
            output.toByteArray().toString(Charsets.UTF_8).take(limit)
        }
        val encoding = contentEncoding.orEmpty().trim().lowercase(Locale.ROOT)
        val gzipMagic = rawBytes.size >= 2 && rawBytes[0] == 0x1f.toByte() && rawBytes[1] == 0x8b.toByte()
        try {
            if (gzipMagic || encoding == "gzip" || encoding == "x-gzip") return text(GZIPInputStream(rawBytes.inputStream()))
            if (encoding == "deflate") {
                try { return text(InflaterInputStream(rawBytes.inputStream())) }
                catch (_: java.io.IOException) {
                    // Some HTTP servers send raw DEFLATE instead of the zlib wrapper.
                    val inflater = Inflater(true)
                    try { return text(InflaterInputStream(rawBytes.inputStream(), inflater)) }
                    finally { inflater.end() }
                }
            }
        } catch (_: java.io.IOException) { /* Invalid compression: bounded raw UTF-8 fallback. */ }
        return text(rawBytes.inputStream())
    }

    fun parseModule(rawJson: String, builtIn: Boolean): HubModule {
        val obj = parseJson(rawJson, HubLimits.MAX_MODULE_BYTES).objectValue()
        require(obj.string("schema", 32) == HubLimits.SCHEMA) { "Unsupported module schema" }
        val section = section(obj)
        val engine = if (section == HubSection.TOOLS) {
            val wire = obj.string("engine", 32)
            ToolEngine.values().firstOrNull { it.wire == wire } ?: error("Unsupported tool engine")
        } else null
        val configKeys = when (section) {
            HubSection.TOOLS -> setOf("engine") + when (engine) {
                ToolEngine.HTTP_PROBE -> setOf("paths", "match_statuses", "method")
                ToolEngine.REGEX_EXTRACT -> setOf("regex_rules")
                else -> setOf("html_content")
            }
            HubSection.PAYLOADS -> setOf("category", "payloads")
            HubSection.WIKI -> setOf("content_md")
        }
        obj.onlyKeys(commonKeys + configKeys)
        val iconSvg = obj.optionalString("icon_svg", HubLimits.MAX_SVG_BYTES)?.also { parseSvgIcon(it) }
        val iconBase64 = obj.optionalString("icon_base64", HubLimits.MAX_BASE64_CHARS)?.also { decodeIconBase64(it) }
        val paths = if (engine == ToolEngine.HTTP_PROBE) obj.array("paths", HubLimits.MAX_PATHS).map { element ->
            element.stringValue(2048).also { validatePath(it) }
        } else emptyList()
        val statuses = if (obj.has("match_statuses")) obj.array("match_statuses", 500).map { it.intValue(100, 599) }.toSet()
            else setOf(200, 204, 301, 302, 401, 403)
        val method = if (obj.has("method")) obj.string("method", 8) else "GET"
        require(method == "GET" || method == "HEAD") { "Probe method must be GET or HEAD" }
        val rules = if (engine == ToolEngine.REGEX_EXTRACT) obj.array("regex_rules", HubLimits.MAX_RULES).map { element ->
            val rule = element.objectValue()
            rule.onlyKeys(setOf("label", "pattern", "group"))
            RegexRule(rule.string("label", 64), rule.string("pattern", 2048),
                if (rule.has("group")) rule.get("group").intValue(0, 32) else 0).also { validateRule(it) }
        } else emptyList()
        return HubModule(
            id = obj.string("id", 64).also { validateId(it) }, section = section,
            name = obj.string("name", 80), version = obj.string("version", 64).also { validateVersion(it) },
            author = if (obj.has("author")) obj.string("author", 64) else "Community",
            description = obj.string("description", 180), builtIn = builtIn,
            iconSvg = iconSvg, iconBase64 = iconBase64, engine = engine,
            paths = frozen(paths), matchStatuses = Collections.unmodifiableSet(LinkedHashSet(statuses)), method = method,
            regexRules = frozen(rules),
            htmlContent = if (engine == ToolEngine.HTML_APP) obj.string("html_content", HubLimits.MAX_HTML_BYTES)
                .also { requireUtf8Size(it, HubLimits.MAX_HTML_BYTES) } else null,
            category = if (section == HubSection.PAYLOADS) obj.string("category", 80) else "",
            payloads = if (section == HubSection.PAYLOADS) frozen(obj.array("payloads", HubLimits.MAX_PAYLOADS)
                .map { it.stringValue(HubLimits.MAX_PAYLOAD_CHARS) }) else emptyList(),
            contentMd = if (section == HubSection.WIKI) obj.string("content_md", HubLimits.MAX_WIKI_BYTES)
                .also { requireUtf8Size(it, HubLimits.MAX_WIKI_BYTES) } else "",
        )
    }

    /** Bundled input is in canonical asset order; overrides retain that ID's slot and remain removable. */
    fun mergeModules(bundled: List<HubModule>, installed: List<HubModule>, installOrder: Map<String, Long>): List<HubModule> {
        val merged = LinkedHashMap<String, HubModule>()
        val bundledOrder = bundled.mapIndexed { index, module ->
            require(module.builtIn && merged.put(module.id, module) == null) { "Duplicate/invalid built-in identity" }
            module.id to index
        }.toMap()
        for (module in installed) {
            val old = merged[module.id]
            require(old == null || module.section == old.section) { "Module section cannot change" }
            if (old == null || compareVersions(module.version, old.version) > 0) merged[module.id] = module
        }
        return frozen(merged.values.sortedWith(compareBy<HubModule> { it.section.ordinal }
            .thenBy { bundledOrder[it.id] ?: Int.MAX_VALUE }
            .thenBy { installOrder[it.id] ?: 0L }.thenBy { it.id }))
    }

    /** Sequence numbers avoid clock changes/ties. Missing legacy orders are zero, tied by ID. */
    internal fun recordModuleInstall(orders: Map<String, Long>, installedIds: Set<String>, id: String): Map<String, Long> {
        validateId(id)
        val result = LinkedHashMap<String, Long>()
        // Prune deleted modules and reservations left by a failed module-file write.
        installedIds.sorted().forEach { result[it] = orders[it] ?: 0L }
        if (id !in result) {
            val last = result.values.maxOrNull() ?: 0L
            require(last < Long.MAX_VALUE) { "Module install order exhausted" }
            result[id] = last + 1
        }
        return Collections.unmodifiableMap(result)
    }

    internal fun parseModuleInstallOrder(json: String): Map<String, Long> {
        val root = parseJson(json, HubLimits.MAX_INSTALL_ORDER_BYTES).objectValue()
        val result = LinkedHashMap<String, Long>()
        for ((id, value) in root.entrySet()) {
            validateId(id)
            require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber &&
                Regex("0|[1-9][0-9]{0,18}").matches(value.asString)) { "Invalid module install order" }
            result[id] = value.asString.toLong()
        }
        return Collections.unmodifiableMap(result)
    }

    internal fun serializeModuleInstallOrder(orders: Map<String, Long>): String = JsonObject().apply {
        orders.toSortedMap().forEach { (id, order) ->
            validateId(id)
            require(order >= 0) { "Invalid module install order" }
            addProperty(id, order)
        }
    }.toString().also { requireUtf8Size(it, HubLimits.MAX_INSTALL_ORDER_BYTES) }

    /** Filtering is a subsequence of the ordered store snapshot in every Hub tab. */
    fun filterModules(modules: List<HubModule>, section: HubSection, query: String): List<HubModule> {
        val term = query.trim()
        return frozen(modules.filter { module ->
            module.section == section && (term.isEmpty() || listOf(module.name, module.description, module.author, module.category)
                .any { it.contains(term, ignoreCase = true) })
        })
    }

    fun compareVersions(a: String, b: String): Int {
        validateVersion(a); validateVersion(b)
        val left = a.substringBefore('+').substringBefore('-').split('.')
        val right = b.substringBefore('+').substringBefore('-').split('.')
        for (i in 0 until maxOf(left.size, right.size)) {
            val result = compareNumeric(left.getOrElse(i) { "0" }, right.getOrElse(i) { "0" })
            if (result != 0) return result
        }
        val ap = a.substringBefore('+').substringAfter('-', "")
        val bp = b.substringBefore('+').substringAfter('-', "")
        if (ap.isEmpty() || bp.isEmpty()) return when { ap == bp -> 0; ap.isEmpty() -> 1; else -> -1 }
        val aa = ap.split('.'); val bb = bp.split('.')
        for (i in 0 until minOf(aa.size, bb.size)) {
            val an = aa[i].all(Char::isDigit); val bn = bb[i].all(Char::isDigit)
            val result = when { an && bn -> compareNumeric(aa[i], bb[i]); an -> -1; bn -> 1; else -> aa[i].compareTo(bb[i]) }
            if (result != 0) return result
        }
        return aa.size.compareTo(bb.size)
    }

    fun parseStoreIndex(json: String): List<StoreCatalogEntry> {
        val root = parseJson(json, HubLimits.MAX_INDEX_BYTES)
        // Catalogs may be a bare array, a modules envelope, or one bare entry.
        val array = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject -> root.asJsonObject.let { obj ->
                when {
                    obj.has("modules") -> {
                        obj.onlyKeys(setOf("modules"))
                        val entries = obj.get("modules")
                        require(entries != null && entries.isJsonArray) { "Expected catalog modules array" }
                        entries.asJsonArray
                    }
                    obj.has("id") && obj.has("path") -> JsonArray().apply { add(obj) }
                    else -> throw IllegalArgumentException("Expected catalog modules array or entry")
                }
            }
            else -> throw IllegalArgumentException("Expected catalog array or object")
        }
        require(array.size() <= 1000) { "Too many catalog entries" }
        val ids = HashSet<String>()
        return frozen(array.map { element ->
            val obj = element.objectValue()
            obj.onlyKeys(commonKeys - "schema" + "path")
            StoreCatalogEntry(
                obj.string("id", 64).also { validateId(it); require(ids.add(it)) { "Duplicate catalog id" } },
                section(obj), obj.string("name", 80), obj.string("version", 64).also { validateVersion(it) },
                if (obj.has("author")) obj.string("author", 64) else "Community", obj.string("description", 180),
                obj.string("path", 256).also { validateStorePath(it) },
                obj.optionalString("icon_svg", HubLimits.MAX_SVG_BYTES)?.also { parseSvgIcon(it) },
                obj.optionalString("icon_base64", HubLimits.MAX_BASE64_CHARS)?.also { decodeIconBase64(it) },
            )
        })
    }

    fun findAvailableUpdates(installed: List<HubModule>, catalog: List<StoreCatalogEntry>): Map<String, StoreCatalogEntry> {
        val updates = LinkedHashMap<String, StoreCatalogEntry>()
        for (local in installed) for (entry in catalog) {
            if (local.id == entry.id && local.section == entry.section && compareVersions(entry.version, local.version) > 0 &&
                (updates[entry.id] == null || compareVersions(entry.version, updates.getValue(entry.id).version) > 0)) updates[entry.id] = entry
        }
        return Collections.unmodifiableMap(updates)
    }

    fun fetchStoreIndex(baseUrl: String = HubLimits.DEFAULT_STORE_URL, cachedEtag: String? = null): StoreIndexResponse {
        val base = httpUri(baseUrl.trimEnd('/'))
        require(base.rawQuery == null) { "Store URL cannot have a query" }
        cachedEtag?.let { require(it.length <= 1024 && it.none { c -> c < ' ' || c == '\u007f' }) { "Invalid ETag" } }
        val connection = URI(base.toASCIIString().trimEnd('/') + "/index.json").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = 8000; connection.readTimeout = 12000
            connection.instanceFollowRedirects = false; connection.useCaches = false
            connection.setRequestProperty("User-Agent", HubLimits.USER_AGENT)
            connection.setRequestProperty("Accept", "application/json")
            cachedEtag?.let { connection.setRequestProperty("If-None-Match", it) }
            val status = connection.responseCode
            val etag = connection.getHeaderField("ETag")?.takeIf { it.length <= 1024 && it.none { c -> c < ' ' || c == '\u007f' } }
            return when (status) {
                304 -> StoreIndexResponse(true, etag ?: cachedEtag, null)
                200 -> {
                    if (connection.contentLengthLong > HubLimits.MAX_INDEX_BYTES) {
                        throw StoreCatalogFormatException("Catalog exceeds 512 KiB")
                    }
                    val bytes = try { connection.inputStream.use { readBytes(it, HubLimits.MAX_INDEX_BYTES) } }
                    catch (error: IllegalArgumentException) {
                        throw StoreCatalogFormatException(error.message ?: "Catalog exceeds 512 KiB", error)
                    }
                    val json = try { decodeUtf8(bytes) }
                    catch (error: Exception) { throw StoreCatalogFormatException("Catalog is not valid UTF-8", error) }
                    try { parseStoreIndex(json) }
                    catch (error: Exception) { throw StoreCatalogFormatException(error.message ?: "Invalid catalog", error) }
                    StoreIndexResponse(false, etag, json)
                }
                else -> throw StoreHttpException(status)
            }
        } catch (error: java.io.IOException) {
            if (error is StoreHttpException || error is StoreCatalogFormatException) throw error
            throw StoreNetworkException(error)
        } finally { connection.disconnect() }
    }

    fun runHttpProbe(baseUrl: String, paths: List<String>, matchStatuses: Set<Int>,
                     isCancelled: () -> Boolean, onHit: (ProbeHit) -> Unit,
                     onProgress: (checked: Int, total: Int, hits: Int) -> Unit = { _, _, _ -> }) =
        probe(baseUrl, paths, matchStatuses, "GET", isCancelled, onHit, onProgress)

    /** Module overload preserves a validated HEAD configuration. Nothing starts automatically. */
    fun runHttpProbe(baseUrl: String, module: HubModule, isCancelled: () -> Boolean,
                     onHit: (ProbeHit) -> Unit, onProgress: (checked: Int, total: Int, hits: Int) -> Unit = { _, _, _ -> }) {
        require(module.section == HubSection.TOOLS && module.engine == ToolEngine.HTTP_PROBE)
        probe(baseUrl, module.paths, module.matchStatuses, module.method, isCancelled, onHit, onProgress)
    }

    private fun probe(baseUrl: String, paths: List<String>, statuses: Set<Int>, method: String,
                      isCancelled: () -> Boolean, onHit: (ProbeHit) -> Unit,
                      onProgress: (checked: Int, total: Int, hits: Int) -> Unit) {
        val base = httpUri(baseUrl)
        require(paths.size in 1..HubLimits.MAX_PATHS && statuses.isNotEmpty() && statuses.all { it in 100..599 })
        require(method == "GET" || method == "HEAD")
        val targets = paths.map { validatePath(it); base.resolve(it) }
        fun cancelled() = Thread.currentThread().isInterrupted || isCancelled()
        var hits = 0
        for ((index, target) in targets.withIndex()) {
            if (index > 0) repeat(6) {
                if (cancelled()) return
                try { Thread.sleep(20) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
            }
            if (cancelled()) return
            val connection = target.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
            var checked = true
            val hit = try {
                connection.connectTimeout = 6000; connection.readTimeout = 8000
                connection.instanceFollowRedirects = false; connection.useCaches = false
                connection.requestMethod = method
                connection.setRequestProperty("User-Agent", HubLimits.USER_AGENT)
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                if (status !in statuses || cancelled()) null else {
                    val stream = if (status >= 400) connection.errorStream else connection.inputStream
                    val snippet = stream?.use { String(readPrefix(it, 4096, ::cancelled), Charsets.UTF_8) }.orEmpty()
                    val declaredSize = connection.contentLengthLong
                    ProbeHit(target.toASCIIString(), paths[index], status, snippet,
                        declaredSize.takeIf { it >= 0 } ?: snippet.toByteArray(Charsets.UTF_8).size.toLong(), declaredSize >= 0)
                }
            } catch (_: java.io.IOException) { null } finally { connection.disconnect() }
            if (Thread.currentThread().isInterrupted || isCancelled()) { checked = false }
            if (checked) {
                if (hit != null) { onHit(hit); hits++ }
                onProgress(index + 1, targets.size, hits)
            } else return
        }
    }

    /** External scripts are reduced to unique, absolute HTTP(S) URLs before any fetch occurs. */
    fun extractScriptUrls(html: String, baseUrl: String, maxScripts: Int = 25): List<String> {
        require(maxScripts in 1..25 && html.length <= 1024 * 1024)
        val base = httpUri(baseUrl)
        val tags = Regex("(?is)<script\\b([^>]*)>")
        val src = Regex("(?is)\\bsrc\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))")
        val result = LinkedHashSet<String>()
        for (match in tags.findAll(html)) {
            val attribute = src.find(match.groupValues[1]) ?: continue
            val raw = attribute.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: continue
            val resolved = runCatching { base.resolve(raw.trim()).normalize() }.getOrNull() ?: continue
            if (resolved.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https") || resolved.host.isNullOrBlank() || resolved.rawUserInfo != null) continue
            result.add(resolved.toASCIIString())
            if (result.size == maxScripts) break
        }
        return frozen(result.toList())
    }

    /** Returns inline script bodies only; external script tags are fetched separately. */
    fun extractInlineScripts(html: String): List<String> {
        require(html.length <= 1024 * 1024)
        val result = ArrayList<String>()
        val script = Regex("(?is)<script\\b([^>]*)>(.*?)</script\\s*>")
        val src = Regex("(?is)\\bsrc\\s*=")
        for (match in script.findAll(html)) if (!src.containsMatchIn(match.groupValues[1])) {
            val body = match.groupValues[2]
            if (body.isNotBlank()) result += body
        }
        return frozen(result)
    }

    /** Shared preflight for the intentionally bounded html_app HTTP bridge. */
    fun validateHtmlAppBridgeRequest(method: String, url: String, headersJson: String, body: String) {
        require(method.length in 1..16 && method.all { it.isLetterOrDigit() || it in "!#$%&'*+-.^_`|~" }) { "Invalid method" }
        require(headersJson.toByteArray(Charsets.UTF_8).size <= HubLimits.MAX_HTML_BRIDGE_HEADERS_BYTES) { "Headers exceed 16 KiB" }
        require(body.toByteArray(Charsets.UTF_8).size <= HubLimits.MAX_HTML_BRIDGE_REQUEST_BYTES) { "Request body exceeds 128 KiB" }
        httpUri(url)
    }

    fun runRegexExtract(sourceName: String, content: String, rules: List<RegexRule>): List<ExtractFinding> {
        require(sourceName.isNotBlank() && sourceName.length <= 256)
        require(content.length <= HubLimits.MAX_REGEX_CONTENT_CHARS && rules.size in 1..HubLimits.MAX_RULES)
        val patterns = rules.map { validateRule(it) }
        val input = BudgetText(content, RegexBudget())
        val findings = ArrayList<ExtractFinding>()
        val seen = HashSet<Pair<String, String>>()
        try {
            for ((index, pattern) in patterns.withIndex()) {
                input.checkBudget()
                val rule = rules[index]
                val matcher = pattern.toPattern().matcher(input)
                while (matcher.find()) {
                    input.checkBudget()
                    val start = matcher.start(rule.group); val end = matcher.end(rule.group)
                    if (start < 0 || end <= start || end - start > 4096) continue
                    val value = content.substring(start, end)
                    if (seen.add(rule.label to value)) findings += ExtractFinding(sourceName, rule.label, value, start)
                    if (findings.size == HubLimits.MAX_FINDINGS) return frozen(findings)
                }
            }
        } catch (_: StackOverflowError) { throw IllegalArgumentException("Regex nesting exceeds engine budget") }
        return frozen(findings)
    }

    /** Token streaming, including inside giant name_value strings; never calls readText/nextString on the response. */
    fun parseCrtNameResponse(stream: InputStream, maxSubdomains: Int = 50000, apexDomain: String? = null): List<String> {
        val apex = apexDomain?.let(::normalizeCrtApex)
        require(maxSubdomains in 1..HubLimits.MAX_CRT_NAMES)
        if (!dev.t4xsuite.core.NativeCore.isAvailable.get()) return CrtNames(stream, maxSubdomains, apex).parse()
        val bytes = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var nextAttempt = chunk.size
        val truncated = BooleanArray(1)
        while (true) {
            require(!Thread.currentThread().isInterrupted) { "CRT parsing cancelled" }
            val count = stream.read(chunk, 0, minOf(chunk.size, 64 * 1024 * 1024 - bytes.size() + 1))
            require(count <= 0 || bytes.size().toLong() + count <= 64L * 1024 * 1024) { "CRT response exceeds streaming budget" }
            if (count > 0) bytes.write(chunk, 0, count)
            require(bytes.size() <= 64 * 1024 * 1024) { "CRT response exceeds streaming budget" }
            if (count < 0 || bytes.size() >= nextAttempt) {
                val names = dev.t4xsuite.core.NativeCore.parseCrtDomains(bytes.toByteArray(), apex.orEmpty(), maxSubdomains, truncated)
                if (names != null && (count < 0 || truncated[0])) return Collections.unmodifiableList(names.toList())
                if (count < 0) throw IllegalArgumentException("Malformed CRT JSON")
                nextAttempt = (nextAttempt.toLong() * 2).coerceAtMost(64L * 1024 * 1024).toInt()
            }
        }
    }

    /** Fixed CT sources only, direct verified TLS, bounded streaming and no redirects. */
    fun fetchCrtSubdomains(apexDomain: String, isCancelled: () -> Boolean = { false }): List<String> =
        lookupCrtSubdomains(apexDomain, isCancelled) { endpoint, apex ->
            val source = URI(endpoint)
            val connection = source.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                connection.connectTimeout = CRT_CONNECT_TIMEOUT_MS
                connection.readTimeout = CRT_READ_TIMEOUT_MS
                connection.instanceFollowRedirects = false; connection.useCaches = false
                connection.setRequestProperty("Accept", "text/plain, application/json")
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.setRequestProperty("User-Agent", HubLimits.USER_AGENT)
                val status = connection.responseCode
                if (status != 200) throw CrtHttpException(source.host, status)
                connection.inputStream.use { input ->
                    parseCrtNameResponse(object : java.io.FilterInputStream(input) {
                        private fun checkCancelled() {
                            if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
                        }
                        override fun read(): Int { checkCancelled(); return super.read() }
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            checkCancelled(); return super.read(bytes, offset, length)
                        }
                    }, HubLimits.MAX_CRT_APP_NAMES, apex)
                }
            } finally { connection.disconnect() }
        }

    /** A nonempty HTTP 200 primary result is final; only failures/empty results use the fallback. */
    internal fun lookupCrtSubdomains(apexDomain: String, isCancelled: () -> Boolean,
                                    lookup: (endpoint: String, apex: String) -> List<String>): List<String> {
        val apex = normalizeCrtApex(apexDomain)
        val encoded = URLEncoder.encode(apex, "UTF-8")
        val endpoints = listOf("https://crt.name/v1/search?apex=$encoded",
            "https://crt.sh/?q=%25.$encoded&output=json")
        var succeeded = false
        val errors = ArrayList<String>()
        for (endpoint in endpoints) {
            if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
            var lastFailure: Exception? = null
            for (attempt in 0 until CRT_SOURCE_ATTEMPTS) {
                try {
                    val names = lookup(endpoint, apex)
                    if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
                    succeeded = true
                    val retained = LinkedHashSet<String>()
                    for (name in names) {
                        retained.add(name)
                        if (retained.size == HubLimits.MAX_CRT_APP_NAMES) break
                    }
                    if (retained.isNotEmpty()) return frozen(retained.sorted())
                    lastFailure = null
                    break
                } catch (failure: Exception) {
                    if (failure is InterruptedException || isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
                    lastFailure = failure
                    if (!isTransientCrtFailure(failure) || attempt + 1 == CRT_SOURCE_ATTEMPTS) break
                    waitForCrtRetry(attempt + 1, isCancelled)
                }
            }
            if (lastFailure != null) errors += "${URI(endpoint).host}: ${crtFailureDetail(lastFailure)}"
        }
        if (succeeded) return emptyList()
        throw java.io.IOException("Certificate lookup failed: ${errors.joinToString("; ")}")
    }

    /** A mini-app gets a bounded number of completed lookups; failed attempts can be retried. */
    class CrtLookupQuota(private val allowance: Int = HubLimits.MAX_CRT_APP_CALLS) {
        private var completed = 0

        init { require(allowance > 0) }

        @Synchronized fun tryAcquire(): Boolean {
            if (completed >= allowance) return false
            completed++
            return true
        }

        @Synchronized fun refund() { if (completed > 0) completed-- }

        @Synchronized fun reset() { completed = 0 }

        @Synchronized fun used(): Int = completed
    }

    internal class CrtHttpException(host: String, val statusCode: Int) : java.io.IOException(
        "$host returned HTTP $statusCode${if (statusCode in CRT_TRANSIENT_STATUS_CODES) " (temporary)" else ""}",
    )

    private fun isTransientCrtFailure(failure: Exception): Boolean {
        if (failure is CrtHttpException) return failure.statusCode in CRT_TRANSIENT_STATUS_CODES
        if (failure is SocketTimeoutException || failure is ConnectException || failure is java.io.EOFException) return true
        if (failure is java.io.IOException) return true
        val message = failure.message.orEmpty()
        return Regex("HTTP\\s+(429|500|502|503|504)\\b").containsMatchIn(message)
    }

    private fun waitForCrtRetry(attempt: Int, isCancelled: () -> Boolean) {
        var remaining = CRT_RETRY_DELAY_MS * attempt
        while (remaining > 0) {
            if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
            try {
                val sleep = minOf(remaining, 50L)
                Thread.sleep(sleep)
                remaining -= sleep
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedException()
            }
        }
    }

    private fun crtFailureDetail(failure: Exception?): String = failure?.message?.take(160)?.ifBlank { null }
        ?: failure?.javaClass?.simpleName?.take(80)
        ?: "request failed"

    private fun normalizeCrtApex(value: String): String {
        val apex = value.trim().trimEnd('.').lowercase(Locale.ROOT)
        require(apex.length <= 253 && apex.contains('.') && apex.split('.').all {
            Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?").matches(it)
        } && !apex.all { it.isDigit() || it == '.' }) { "Enter a valid apex domain." }
        return apex
    }

    internal fun validateId(id: String) {
        require(HubLimits.ID_PATTERN.matches(id) && id != "..") { "Invalid module id" }
    }

    private fun validateVersion(value: String) {
        require(value.length <= 64 && versionPattern.matches(value)) { "Invalid module version" }
        val pre = value.substringBefore('+').substringAfter('-', "")
        require(pre.split('.').none { it.length > 1 && it.all(Char::isDigit) && it.startsWith('0') }) { "Invalid prerelease version" }
    }

    private fun compareNumeric(a: String, b: String): Int = if (a.length == b.length) a.compareTo(b) else a.length.compareTo(b.length)
    private fun section(obj: JsonObject): HubSection {
        val type = obj.string("type", 16)
        return HubSection.values().firstOrNull { it.wire == type } ?: error("Unsupported module type")
    }

    private fun validateRule(rule: RegexRule): Regex {
        require(rule.label.isNotBlank() && rule.label.length <= 64 && rule.pattern.isNotBlank() && rule.pattern.length <= 2048)
        val regex = try { Regex(rule.pattern) } catch (_: StackOverflowError) { throw IllegalArgumentException("Regex too complex") }
        require(rule.group in 0..minOf(32, regex.toPattern().matcher("").groupCount())) { "Invalid regex capture group" }
        return regex
    }

    fun normalizeHttpUrl(value: String): String = httpUri(value).toASCIIString()

    private fun httpUri(value: String): URI {
        require(value.length <= 4096 && value.none { it <= ' ' || it == '\u007f' || it == '\\' }) { "Invalid HTTP URL" }
        val uri = URI(value)
        require(uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") && !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null && uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535)) { "Invalid HTTP(S) target" }
        return if (uri.rawPath.isNullOrEmpty()) URI("${uri.scheme}://${uri.rawAuthority}/${uri.rawQuery?.let { "?$it" }.orEmpty()}") else uri
    }

    private fun validatePath(value: String) {
        require(value.length in 1..2048 && value.startsWith('/') && !value.startsWith("//") &&
            value.none { it <= ' ' || it == '\u007f' || it == '\\' }) { "Invalid probe path" }
        val uri = URI(value)
        require(!uri.isAbsolute && uri.rawAuthority == null && uri.rawFragment == null) { "Probe path must stay on target" }
    }

    private fun validateStorePath(value: String) {
        require(value.length <= 256 && value.endsWith(".t4x") && value.split('/').all {
            it.isNotEmpty() && it != "." && it != ".." && Regex("[a-zA-Z0-9._-]+").matches(it)
        }) { "Catalog path must be a relative .t4x path" }
    }

    internal fun decodeIconBase64(value: String): ByteArray {
        require(value.isNotEmpty() && value.length <= HubLimits.MAX_BASE64_CHARS) { "Invalid Base64 icon size" }
        val bytes = Base64.getDecoder().decode(value)
        require(bytes.isNotEmpty() && Base64.getEncoder().encodeToString(bytes) == value) { "Invalid padded Base64 icon" }
        return bytes
    }

    /** Deliberately small SVG vocabulary: no entities, namespaces, links, CSS, transforms or executable elements. */
    internal fun parseSvgIcon(svg: String): SvgIcon {
        requireUtf8Size(svg, HubLimits.MAX_SVG_BYTES)
        val lower = svg.lowercase(Locale.ROOT)
        require("<svg" in lower && "</svg>" in lower && listOf("<script", "onload", "onerror", "javascript:",
            "http://", "https://", "<!", "<?", "&").none { it in lower }) { "Unsafe SVG icon" }
        var root: Map<String, String>? = null
        val shapes = ArrayList<SvgShape>()
        var depth = 0
        val paintKeys = setOf("fill", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin", "fill-rule")
        val handler = object : DefaultHandler() {
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException("No entities")
            override fun characters(ch: CharArray, start: Int, length: Int) {
                require((start until start + length).all { ch[it].isWhitespace() }) { "SVG text unsupported" }
            }
            override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                require(uri.isEmpty() && depth < 2) { "Unsupported SVG nesting" }
                val allowed = when (qName) {
                    "svg" -> { require(depth == 0 && root == null); setOf("viewBox", "width", "height") + paintKeys }
                    "path" -> setOf("d") + paintKeys
                    "circle" -> setOf("cx", "cy", "r") + paintKeys
                    "rect" -> setOf("x", "y", "width", "height", "rx", "ry") + paintKeys
                    else -> throw IllegalArgumentException("Unsupported SVG element")
                }
                require(qName == "svg" || depth == 1)
                val attrs = LinkedHashMap<String, String>()
                for (i in 0 until attributes.length) {
                    val key = attributes.getQName(i); val value = attributes.getValue(i)
                    require(key in allowed && attrs.put(key, value) == null) { "Unsupported SVG attribute" }
                    when (key) {
                        "viewBox" -> Unit
                        "d" -> parseSvgPath(value)
                        "fill", "stroke" -> require(value in setOf("none", "currentColor") || Regex("#[0-9A-Fa-f]{3}([0-9A-Fa-f]{3})?").matches(value))
                        "stroke-linecap" -> require(value in setOf("butt", "round", "square"))
                        "stroke-linejoin" -> require(value in setOf("miter", "round", "bevel"))
                        "fill-rule" -> require(value in setOf("nonzero", "evenodd"))
                        else -> value.toFloat().also { n -> require(n.isFinite() && kotlin.math.abs(n) <= 10000 &&
                            (key !in setOf("width", "height", "r", "rx", "ry", "stroke-width") || n >= 0)) }
                    }
                }
                if (qName == "svg") root = attrs else {
                    require(shapes.size < 256)
                    require(when (qName) { "path" -> attrs.containsKey("d"); "circle" -> attrs.containsKey("r"); else -> attrs.keys.containsAll(setOf("width", "height")) })
                    shapes += SvgShape(qName, Collections.unmodifiableMap(attrs))
                }
                depth++
            }
            override fun endElement(uri: String, localName: String, qName: String) { depth-- }
            override fun error(e: org.xml.sax.SAXParseException) { throw e }
            override fun fatalError(e: org.xml.sax.SAXParseException) { throw e }
        }
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
        val reader = factory.newSAXParser().xmlReader
        reader.contentHandler = handler; reader.entityResolver = handler; reader.errorHandler = handler
        reader.parse(InputSource(StringReader(svg)))
        val attrs = requireNotNull(root)
        val box = attrs["viewBox"]?.trim()?.split(Regex("[ ,\\s]+"))?.map(String::toFloat) ?: listOf(0f, 0f, 24f, 24f)
        require(box.size == 4 && box.all { it.isFinite() && kotlin.math.abs(it) <= 10000 } && box[2] in 1f..4096f && box[2] == box[3] && shapes.isNotEmpty()) { "SVG requires a bounded square viewBox" }
        return SvgIcon(frozen(box), Collections.unmodifiableMap(attrs), frozen(shapes))
    }

    /** Bounded basic path parser; unsupported SVG commands fail closed before Android rendering. */
    internal fun parseSvgPath(data: String): List<SvgPathCommand> {
        require(data.length in 1..8192)
        val tokenPattern = Regex("[MmLlHhVvCcQqZz]|[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
        val tokens = ArrayList<String>(); var end = 0
        for (match in tokenPattern.findAll(data)) {
            require(data.substring(end, match.range.first).all { it.isWhitespace() || it == ',' }) { "Unsupported SVG path token" }
            tokens += match.value; end = match.range.last + 1
        }
        require(data.substring(end).all { it.isWhitespace() || it == ',' } && tokens.isNotEmpty())
        val result = ArrayList<SvgPathCommand>(); var i = 0; var verb: Char? = null
        fun isCommand(value: String) = value.length == 1 && value[0] in "MmLlHhVvCcQqZz"
        while (i < tokens.size) {
            if (isCommand(tokens[i])) verb = tokens[i++][0]
            val command = requireNotNull(verb) { "SVG path must begin with M" }
            require(result.isNotEmpty() || command.uppercaseChar() == 'M')
            val count = when (command.uppercaseChar()) { 'M', 'L' -> 2; 'H', 'V' -> 1; 'C' -> 6; 'Q' -> 4; else -> 0 }
            require(i + count <= tokens.size && result.size < 1024)
            val values = (0 until count).map {
                require(!isCommand(tokens[i])) { "Missing SVG path coordinate" }
                tokens[i++].toFloat().also { n -> require(n.isFinite() && kotlin.math.abs(n) <= 10000) }
            }
            result += SvgPathCommand(command, frozen(values))
            verb = when (command) { 'M' -> 'L'; 'm' -> 'l'; 'Z', 'z' -> null; else -> command }
        }
        return frozen(result)
    }

    internal fun parseJson(raw: String, maxBytes: Int, maxArrayItems: Int = 10000,
                           maxNodes: Int = Int.MAX_VALUE, maxObjectKeys: Int = Int.MAX_VALUE): JsonElement {
        requireUtf8Size(raw, maxBytes)
        JsonReader(StringReader(raw)).use { reader ->
            reader.strictness = Strictness.STRICT
            var nodes = 0
            fun value(depth: Int): JsonElement {
                require(++nodes <= maxNodes) { "JSON item budget exceeded" }
                require(depth <= 24) { "JSON too deeply nested" }
                return when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> JsonObject().apply {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            require(size() < maxObjectKeys) { "Too many JSON object fields" }
                            val name = reader.nextName()
                            require(!has(name)) { "Duplicate JSON key" }
                            add(name, value(depth + 1))
                        }
                        reader.endObject()
                    }
                    JsonToken.BEGIN_ARRAY -> JsonArray().apply {
                        reader.beginArray()
                        while (reader.hasNext()) { require(size() < maxArrayItems); add(value(depth + 1)) }
                        reader.endArray()
                    }
                    JsonToken.STRING -> JsonPrimitive(reader.nextString())
                    JsonToken.NUMBER -> {
                        val number = reader.nextString()
                        require(number.length <= 128) { "JSON number too long" }
                        JsonPrimitive(java.math.BigDecimal(number))
                    }
                    JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
                    JsonToken.NULL -> { reader.nextNull(); JsonNull.INSTANCE }
                    else -> throw IllegalArgumentException("Invalid JSON value")
                }
            }
            val result = value(0)
            require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing JSON" }
            return result
        }
    }

    internal fun requireUtf8Size(value: String, max: Int) {
        require(value.length <= max && value.toByteArray(Charsets.UTF_8).size <= max) { "Text exceeds $max bytes" }
    }
    internal fun decodeUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    internal fun readBytes(input: InputStream, max: Int): ByteArray {
        val output = ByteArrayOutputStream(minOf(max, 8192)); val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer, 0, minOf(buffer.size, max - output.size() + 1))
            if (count < 0) return output.toByteArray()
            require(output.size() + count <= max) { "Input exceeds $max bytes" }
            output.write(buffer, 0, count)
        }
    }
    private fun readPrefix(input: InputStream, max: Int, cancelled: () -> Boolean): ByteArray {
        val output = ByteArrayOutputStream(max); val buffer = ByteArray(1024)
        while (output.size() < max && !cancelled()) {
            val count = input.read(buffer, 0, minOf(buffer.size, max - output.size()))
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
    private fun JsonElement.objectValue(): JsonObject { require(isJsonObject) { "Expected JSON object" }; return asJsonObject }
    private fun JsonObject.onlyKeys(keys: Set<String>) { require(keySet().all { it in keys }) { "Unknown module/catalog field" } }
    private fun JsonObject.string(key: String, max: Int): String = get(key)?.stringValue(max) ?: throw IllegalArgumentException("Missing $key")
    private fun JsonObject.optionalString(key: String, max: Int): String? = if (has(key)) string(key, max) else null
    private fun JsonElement.stringValue(max: Int): String {
        require(isJsonPrimitive && asJsonPrimitive.isString) { "Expected JSON string" }
        return asString.also { require(it.isNotBlank() && it.length <= max && '\u0000' !in it) { "Blank or oversized text" } }
    }
    private fun JsonObject.array(key: String, max: Int): JsonArray {
        val value = get(key); require(value != null && value.isJsonArray && value.asJsonArray.size() in 1..max) { "Missing/invalid $key" }
        return value.asJsonArray
    }
    private fun JsonElement.intValue(min: Int, max: Int): Int {
        require(isJsonPrimitive && asJsonPrimitive.isNumber && Regex("[0-9]{1,4}").matches(asString)) { "Expected integer" }
        return asInt.also { require(it in min..max) { "Integer out of range" } }
    }
    private fun <T> frozen(values: Collection<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
}

/** Dialog cancellation owns live connections and callbacks; registration is race-safe with close. */
class FuzzCancellation {
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val callbacks = java.util.concurrent.ConcurrentHashMap<Any, () -> Unit>()
    private val connections = java.util.concurrent.ConcurrentHashMap<Any, HttpURLConnection>()
    val isCancelled: Boolean get() = cancelled.get()
    fun check() { if (isCancelled || Thread.currentThread().isInterrupted) throw InterruptedException("Fuzz cancelled") }
    fun register(action: () -> Unit): Any {
        val key = Any(); callbacks[key] = action
        if (isCancelled) callbacks.remove(key)?.invoke()
        return key
    }
    fun unregister(key: Any) { callbacks.remove(key) }
    internal fun registerConnection(connection: HttpURLConnection): Any {
        val key = Any(); connections[key] = connection
        if (isCancelled) { connections.remove(key); connection.disconnect(); throw InterruptedException() }
        return key
    }
    internal fun unregisterConnection(key: Any) { connections.remove(key) }
    internal fun closeConnections() { connections.entries.forEach { (key, connection) ->
        if (connections.remove(key) != null) runCatching { connection.disconnect() }
    } }
    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        callbacks.entries.forEach { (key, action) -> if (callbacks.remove(key) != null) runCatching(action) }
        // The coordinator closes connections in finally. Platform disconnect may
        // wait for an active read lock and must not block dialog/UI cancellation.
    }
    internal fun pause(milliseconds: Int) {
        var left = milliseconds
        do { check(); val part = minOf(left, 20); if (part > 0) Thread.sleep(part.toLong()); left -= part } while (left > 0)
    }
}

/** Typed refresh failures let the native Store distinguish server status from catalog validation. */
class StoreHttpException(val statusCode: Int) : java.io.IOException("Store returned HTTP $statusCode")

class StoreNetworkException(cause: java.io.IOException) : java.io.IOException("Store network failure", cause)

class StoreCatalogFormatException(message: String, cause: Throwable? = null) : java.io.IOException(message, cause) {
    // Never echo JSON-reader paths, remote values, URLs or response snippets in a diagnostic.
    val safeDetail: String = when {
        message in setOf("Catalog exceeds 512 KiB", "Catalog is not valid UTF-8", "HTTP 304 without cached catalog",
            "Expected catalog modules array", "Expected catalog modules array or entry", "Expected catalog array or object",
            "Too many catalog entries", "Duplicate catalog id", "Unknown module/catalog field", "Expected JSON object",
            "Expected JSON string", "Blank or oversized text", "Duplicate JSON key", "JSON too deeply nested", "Trailing JSON") -> message
        message.matches(Regex("Missing (id|type|name|version|description|path)")) -> message
        message.startsWith("Input exceeds ") || message.startsWith("Text exceeds ") -> "Catalog exceeds 512 KiB"
        else -> "Invalid JSON, metadata, path or icon"
    }
}

/** Counts actual matcher character accesses, so catastrophic backtracking cannot outlive a worker timeout. */
private class RegexBudget {
    private var remaining = 4_000_000
    private val deadline = System.nanoTime() + 2_000_000_000L
    init { require(!Thread.currentThread().isInterrupted) { "Regex cancelled" } }
    fun spend() {
        require(--remaining >= 0) { "Regex work budget exceeded" }
        if ((remaining and 1023) == 0) require(!Thread.currentThread().isInterrupted && System.nanoTime() < deadline) { "Regex cancelled or timed out" }
    }
}
private class BudgetText(private val value: String, private val budget: RegexBudget,
                         private val start: Int = 0, override val length: Int = value.length) : CharSequence {
    fun checkBudget() = budget.spend()
    override fun get(index: Int): Char { budget.spend(); require(index in 0 until length); return value[start + index] }
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        require(startIndex in 0..endIndex && endIndex <= length)
        return BudgetText(value, budget, start + startIndex, endIndex - startIndex)
    }
    override fun toString(): String = value.substring(start, start + length)
}

/** Small streaming JSON tokenizer. Irrelevant strings are discarded character by character. */
private class CrtNames(stream: InputStream, private val limit: Int, private val apex: String?) {
    private val bounded = object : java.io.FilterInputStream(stream) {
        private var bytesRead = 0
        private fun record(count: Int) {
            if (count > 0) bytesRead += count
            require(bytesRead <= 64 * 1024 * 1024) { "CRT response exceeds streaming budget" }
        }
        override fun read(): Int = super.read().also { if (it >= 0) record(1) }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
            super.read(bytes, offset, minOf(length, 64 * 1024 * 1024 - bytesRead + 1)).also { record(it) }
    }
    private val reader = InputStreamReader(bounded, Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)).buffered(8192)
    private var next = -2
    private var chars = 0
    private val names = LinkedHashSet<String>()
    private val dnsKeys = setOf("name_value", "common_name", "dns_names", "dns_name", "subdomains", "domains", "domain", "subdomain", "host", "name", "sub", "fqdn", "hostname", "value")
    private val labelPattern = Regex("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")
    private val numberPattern = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
    private class Full : RuntimeException(null, null, false, false)
    init {
        require(limit in 1..HubLimits.MAX_CRT_NAMES)
        require(!Thread.currentThread().isInterrupted) { "CRT parsing cancelled" }
    }
    private fun peek(): Int { if (next == -2) next = reader.read(); return next }
    private fun take(): Int {
        val c = peek(); next = -2
        require(++chars <= 64 * 1024 * 1024) { "CRT response exceeds streaming budget" }
        if ((chars and 8191) == 0) require(!Thread.currentThread().isInterrupted) { "CRT parsing cancelled" }
        return c
    }
    private fun whitespace() { while (peek() == 32 || peek() == 9 || peek() == 10 || peek() == 13) take() }
    private fun expect(c: Char) { require(take() == c.code) { "Malformed CRT JSON" } }
    private fun addName(value: String) {
        val name = value.trim().removePrefix("*.").trimEnd('.').lowercase(Locale.ROOT)
        if (name.length !in 3..253 || '.' !in name || name.split('.').any {
            it.length !in 1..63 || !labelPattern.matches(it)
        }) return
        if (apex != null && name != apex && !name.endsWith(".$apex")) return
        names.add(name)
        if (names.size == limit) throw Full()
    }
    private fun string(emit: (Char) -> Unit) {
        expect('"')
        while (true) {
            val c = take(); require(c >= 32) { "Unterminated CRT string" }
            if (c == 34) return
            if (c != 92) { emit(c.toChar()); continue }
            val escaped = when (val e = take()) {
                34, 47, 92 -> e.toChar()
                98 -> '\b'; 102 -> '\u000c'; 110 -> '\n'; 114 -> '\r'; 116 -> '\t'
                117 -> {
                    var n = 0
                    repeat(4) { val digit = Character.digit(take().toChar(), 16); require(digit >= 0); n = n * 16 + digit }
                    n.toChar()
                }
                else -> throw IllegalArgumentException("Invalid CRT JSON escape")
            }
            emit(escaped)
        }
    }
    private fun nameString() {
        val part = StringBuilder(); var overflow = false
        fun flush() { if (!overflow) addName(part.toString()); part.setLength(0); overflow = false }
        string { c -> if (c == '\n' || c == '\r') flush() else if (part.length < 255) part.append(c) else overflow = true }
        flush()
    }
    private fun value(depth: Int, capture: Boolean = false) {
        require(depth <= 24) { "CRT JSON too deeply nested" }
        whitespace()
        when (peek()) {
            123 -> {
                take(); whitespace()
                if (peek() == 125) { take(); return }
                while (true) {
                    val key = StringBuilder()
                    string { if (key.length < 256) key.append(it) else throw IllegalArgumentException("CRT key too long") }
                    whitespace(); expect(':'); value(depth + 1, key.toString() in dnsKeys); whitespace()
                    if (peek() == 125) { take(); break }
                    expect(','); whitespace()
                }
            }
            91 -> {
                take(); whitespace()
                if (peek() == 93) { take(); return }
                while (true) {
                    value(depth + 1, true); whitespace()
                    if (peek() == 93) { take(); break }
                    expect(',')
                }
            }
            34 -> if (capture) nameString() else string { }
            else -> {
                val token = StringBuilder()
                while (peek() != -1 && peek().toChar() !in " \t\r\n,]}") {
                    require(token.length < 128); token.append(take().toChar())
                }
                require(token.toString() in setOf("null", "true", "false") || numberPattern.matches(token)) { "Malformed CRT value" }
            }
        }
    }
    fun parse(): List<String> {
        try {
            whitespace()
            if (peek() == 123 || peek() == 91 || peek() == 34) {
                while (peek() != -1) { value(0, true); whitespace() }
            } else {
                val line = StringBuilder(); var overflow = false
                while (true) {
                    val c = take()
                    if (c == -1 || c == 10 || c == 13) {
                        if (!overflow) addName(line.toString())
                        line.setLength(0); overflow = false
                        if (c == -1) break
                    } else if (line.length < 255) line.append(c.toChar()) else overflow = true
                }
            }
        } catch (_: Full) { /* The caller's limit is a hard cap, including retained names. */ }
        return Collections.unmodifiableList(names.sorted())
    }
}
