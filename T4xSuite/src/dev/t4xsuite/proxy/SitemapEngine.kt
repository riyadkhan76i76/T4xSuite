package dev.t4xsuite.proxy

import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

typealias BodyRef = HistoryBodyRef
typealias SitemapSnapshot = SitemapEngine.Result

/** Explicit target session; History ingestion can proceed while robots verification is blocked. */
class SitemapEngine(private val bodyLoader: (BodyRef) -> ByteArray? = { null }) {
    enum class Source(val label: String) { HISTORY("History"), ROBOTS("Robots"), HTML("HTML"), JS_JSON("JS/JSON"), LOCATION("Location") }
    data class Parameter(val name: String, val kind: String)
    data class Endpoint(val url: String, val method: String = "GET", val status: Int? = null,
        val mime: String = "", val parameters: Set<Parameter> = emptySet(), val sources: Set<Source> = emptySet(),
        val historyStatus: Int? = null, val robotsStatus: Int? = null) {
        val path: String get() = URI(url).rawPath.ifEmpty { "/" }
        val key: String get() = "$method $path"
        val displayedStatuses: List<Pair<Source, Int>> get() = buildList {
            historyStatus?.let { add(Source.HISTORY to it) }
            robotsStatus?.let { add(Source.ROBOTS to it) }
            if (isEmpty()) status?.let { add((sources.firstOrNull() ?: Source.HISTORY) to it) }
        }
        val displayStatus: Int? get() = robotsStatus ?: historyStatus ?: status
        val isJs: Boolean get() = path.substringAfterLast('.').lowercase(Locale.ROOT) in setOf("js", "mjs", "cjs") || mime.contains("javascript", true)
        val isStatic: Boolean get() = isJs || path.substringAfterLast('.').lowercase(Locale.ROOT) in STATIC_EXTENSIONS ||
            mime.startsWith("image/") || mime.startsWith("audio/") || mime.startsWith("video/") || mime.startsWith("font/") || mime == "text/css"
    }
    data class Filter(val keyword: String = "", val sources: Set<Source> = emptySet(), val statuses: Set<Int> = emptySet(),
        val hideStatic: Boolean = false, val hideJs: Boolean = false, val hasParams: Boolean = false, val hideHistory404: Boolean = false) {
        fun matches(row: Endpoint): Boolean =
            (sources.isEmpty() || row.sources.any { it in sources }) &&
            (statuses.isEmpty() || row.displayedStatuses.any { it.second / 100 in statuses }) &&
            (!hideStatic || !row.isStatic) && (!hideJs || !row.isJs) && (!hasParams || row.parameters.isNotEmpty()) &&
            (!hideHistory404 || Source.HISTORY !in row.sources || (row.historyStatus ?: row.status) != 404) &&
            (keyword.isBlank() || (listOf(row.url, row.method, row.displayedStatuses.joinToString(" ") { it.second.toString() }, row.mime) +
                row.parameters.map { it.name } + row.sources.map { it.label }).any { it.contains(keyword.trim(), true) })
    }
    data class Directory(val path: String, val count: Int, val directories: List<Directory>, val endpoints: List<Endpoint>)
    data class Result(val target: String, val endpoints: List<Endpoint>, val warnings: List<String>, val revision: Long = 0) {
        fun tree(filter: Filter = Filter()): Directory = directory("/", endpoints.filter(filter::matches))
    }

    private val enabled = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val robotsStarted = AtomicBoolean(false)
    private val lock = Any()
    private val stateLock = Any()
    private val ingestionLock = Any()
    private var active: HttpURLConnection? = null
    private val runners = mutableSetOf<Thread>()
    private val probes = java.util.ArrayDeque<URI>()
    private val endpoints = linkedMapOf<String, Endpoint>()
    private val warnings = linkedSetOf<String>()
    private var origin: URI? = null
    private var onProgress: (SitemapSnapshot) -> Unit = {}
    private var revision = 0L
    private val historyIds = mutableMapOf<String, Long>()
    private data class Seen(var metadata: List<Any?> = emptyList(), var request: List<Any?> = emptyList(), var response: List<Any?> = emptyList())
    private val processedExchangeIds = mutableMapOf<Long, Seen>()
    private var historyGeneration = Long.MIN_VALUE
    val isEnabled: Boolean get() = enabled.get()
    val pendingProbeCount: Int get() = synchronized(lock) { probes.size }

    fun enable() { check(!started.get()); enabled.set(true) }

    /** Mark OFF/clear queue synchronously; potentially blocking disconnect never runs on the UI caller. */
    fun cancel() {
        val connection = synchronized(lock) {
            enabled.set(false); probes.clear(); runners.forEach { it.interrupt() }; active.also { active = null }
        }
        if (connection != null) Thread({ runCatching { connection.disconnect() } }, "t4xsuite-sitemap-close")
            .apply { isDaemon = true; start() }
    }

    fun begin(target: URI, onProgress: (SitemapSnapshot) -> Unit = {}) {
        check(isEnabled) { "Sitemap is OFF" }
        check(started.compareAndSet(false, true)) { "Create a new engine for each target" }
        synchronized(stateLock) {
            origin = checkNotNull(normalizeTarget(target.toString())).resolve("/")
            this.onProgress = onProgress
            publish()
        }
    }

    fun discover(target: URI, history: List<ProxyExchange>, onProgress: (SitemapSnapshot) -> Unit = {}): Result {
        begin(target, onProgress)
        ingest(history)
        return probeRobots()
    }

    private fun <T> working(work: () -> T): T {
        synchronized(lock) { checkpoint(); runners.add(Thread.currentThread()) }
        try { return work() } finally { synchronized(lock) { runners.remove(Thread.currentThread()) } }
    }

    /** Scan lightweight revisions, then decode only new/changed request or response bodies. */
    fun ingest(history: List<ProxyExchange>, generation: Long = 0): Result = working { synchronized(ingestionLock) {
        if (historyGeneration != generation) { processedExchangeIds.clear(); historyGeneration = generation }
        val origin = checkNotNull(origin)
        val rows = history.asSequence().filter { !it.method.equals("CONNECT", true) }
            .filter { normalizeTarget(it.target)?.let { uri -> sameOrigin(origin, uri) } == true }
            .sortedByDescending { it.id }.toList()
        processedExchangeIds.keys.retainAll(rows.map { it.id }.toSet())
        for ((index, row) in rows.withIndex()) {
            checkpoint()
            val uri = normalizeTarget(row.target) ?: continue
            val seen = processedExchangeIds.getOrPut(row.id) { Seen() }
            val metadata = listOf(row.method, row.target, row.status, row.responseMime, row.responseHeaders)
            val params = queryParameters(uri).toMutableSet()
            if (metadata != seen.metadata) {
                add(uri, Source.HISTORY, row.method, row.status.takeIf { it in 100..599 }, row.responseMime, params, row.id)
                seen.metadata = metadata
            }
            if (index >= MAX_EXCHANGES) continue
            val requestSignature = listOf(row.request, row.requestBodySpool, row.requestBodySpooling)
            if (seen.request != requestSignature) {
                val requestBody = if (row.requestBodySpooling && row.requestBodySpool == null) null else body(row.requestBodySpool,
                    row.request.substringAfter("\r\n\r\n", "").take(MAX_BODY).toByteArray(Charsets.ISO_8859_1))
                val requestHead = row.request.substringBefore("\r\n\r\n")
                val requestText = requestBody?.let { decode(requestHead, it) }
                if (requestText != null) {
                    val type = header(requestHead, "Content-Type").lowercase(Locale.ROOT)
                    if (type.startsWith("application/x-www-form-urlencoded")) params += formParameters(requestText, "form")
                    if (type.contains("json")) params += jsonParameters(requestText)
                }
                add(uri, Source.HISTORY, row.method, row.status.takeIf { it in 100..599 }, row.responseMime, params, row.id)
                if (requestText != null) mine(uri, requestText, header(requestHead, "Content-Type"))
                seen.request = requestSignature
            }
            val responseSignature = listOf(row.responseHeaders, row.responseMime, row.responseBodySpool,
                row.responseBodySpooling, System.identityHashCode(row.responseBody), row.responseBody.size)
            if (seen.response != responseSignature) {
                header(row.responseHeaders, "Location").takeIf { it.isNotBlank() }?.let { resolve(uri, it)?.let { link -> add(link, Source.LOCATION) } }
                (if (row.responseBodySpooling && row.responseBodySpool == null) null else body(row.responseBodySpool, row.responseBody))?.let { bytes ->
                    decode(row.responseHeaders, bytes)?.let { mine(uri, it, row.responseMime) }
                }
                seen.response = responseSignature
            }
        }
        snapshot()
    } }

    /** Called once per target session, on a network worker separate from live ingestion. */
    fun probeRobots(): Result = working {
        check(robotsStarted.compareAndSet(false, true)) { "Robots already scanned for this target" }
        val origin = checkNotNull(origin)
        try {
            checkpoint()
            val robots = try { fetch(origin.resolve("/robots.txt"), MAX_ROBOTS) } catch (failure: Exception) {
                checkpoint(); warn("robots.txt unavailable; History results retained."); return@working snapshot()
            }
            val paths = if (robots.status == 200) parseRobots(origin, robots.body.toString(Charsets.UTF_8)) else emptyList()
            synchronized(lock) { checkpoint(); probes.addAll(paths) }
            if (paths.isNotEmpty()) {
                val missing = origin.resolve("/.t4x-missing-${UUID.randomUUID()}")
                // No robots path is requested until the random baseline has completed successfully.
                val baseline = runCatching { fetch(missing, MAX_PROBE_BODY) }.getOrElse {
                    checkpoint(); warn("Soft-404 baseline unavailable; robots probes skipped."); return@working snapshot()
                }
                while (true) {
                    checkpoint()
                    val path = synchronized(lock) { probes.pollFirst() } ?: break
                    Thread.sleep(PROBE_DELAY_MS)
                    checkpoint()
                    val response = try { fetch(path, MAX_PROBE_BODY) } catch (failure: Exception) {
                        checkpoint(); warn("Some robots probes failed."); continue
                    }
                    if (response.status != 404 && fingerprint(response, path) != fingerprint(baseline, missing))
                        add(path, Source.ROBOTS, status = response.status, mime = response.mime)
                }
            }
            checkpoint()
            snapshot()
        } finally { synchronized(lock) { probes.clear() } }
    }

    fun snapshot(): SitemapSnapshot = synchronized(stateLock) {
        Result(checkNotNull(origin).toString(), java.util.Collections.unmodifiableList(endpoints.values.toList()),
            java.util.Collections.unmodifiableList(warnings.toList()), revision)
    }
    private fun publish() { checkpoint(); revision++; onProgress(snapshot()) }
    private fun warn(message: String) = synchronized(stateLock) { if (warnings.add(message)) publish() }
    private fun checkpoint() { if (!enabled.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("Sitemap stopped") }
    private fun body(ref: BodyRef?, memory: ByteArray): ByteArray? {
        checkpoint()
        val bytes = if (ref == null) memory else runCatching { bodyLoader(ref) }.getOrNull() ?: return null
        checkpoint()
        return bytes.takeIf { it.size <= MAX_BODY } ?: bytes.copyOf(MAX_BODY)
    }
    private fun decode(headers: String, bytes: ByteArray): String? {
        checkpoint()
        return runCatching { RepeaterClient.decodeDiscoveryBody(headers, bytes, MAX_BODY) }.getOrNull()
    }
    private fun add(uri: URI, source: Source, method: String = "GET", status: Int? = null, mime: String = "", parameters: Set<Parameter> = emptySet(), historyId: Long = -1) = synchronized(stateLock) {
        checkpoint()
        if (!Regex("[A-Z]{1,20}").matches(method)) return@synchronized
        val row = Endpoint(uri.toASCIIString(), method, status, mime, (parameters + queryParameters(uri)).take(MAX_PARAMS).toSet(), setOf(source),
            historyStatus = status.takeIf { source == Source.HISTORY }, robotsStatus = status.takeIf { source == Source.ROBOTS })
        val old = endpoints[row.key]
        val newestHistory = source == Source.HISTORY && status != null && historyId >= (historyIds[row.key] ?: -1)
        if (newestHistory && (old != null || endpoints.size < MAX_ENDPOINTS)) historyIds[row.key] = historyId
        if (old == null) {
            if (endpoints.size < MAX_ENDPOINTS) endpoints[row.key] = row else warn("Endpoint limit reached ($MAX_ENDPOINTS).")
        } else endpoints[row.key] = old.copy(status = if (newestHistory) status else old.status ?: status, mime = if (newestHistory && mime.isNotEmpty()) mime else old.mime.ifEmpty { mime },
            url = if (newestHistory) row.url else old.url,
            parameters = (old.parameters + row.parameters).take(MAX_PARAMS).toSet(), sources = old.sources + source,
            historyStatus = if (newestHistory) status else old.historyStatus,
            robotsStatus = old.robotsStatus ?: if (source == Source.ROBOTS) status else null)
        endpoints[row.key]?.let { merged ->
            endpoints[row.key] = merged.copy(parameters = java.util.Collections.unmodifiableSet(merged.parameters.toSet()),
                sources = java.util.Collections.unmodifiableSet(merged.sources.toSet()))
        }
        if (endpoints[row.key] != old || source == Source.ROBOTS && endpoints[row.key] != null) publish()
    }

    private fun mine(base: URI, text: String, mime: String) {
        var remaining = MAX_CANDIDATES
        if (mime.contains("html", true) || text.trimStart().startsWith('<')) {
            for (match in ATTRIBUTES.findAll(text)) {
                checkpoint(); if (--remaining < 0) break
                val value = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: continue
                resolve(base, value.replace("&amp;", "&"))?.let { add(it, Source.HTML) }
            }
        }
        for (match in QUOTED.findAll(text)) {
            checkpoint(); if (--remaining < 0) break
            val value = match.groupValues[1].replace("\\/", "/")
            if (value.startsWith('/') || value.startsWith("http://", true) || value.startsWith("https://", true))
                resolve(base, value)?.let { add(it, Source.JS_JSON) }
        }
    }

    private data class Reply(val status: Int, val body: ByteArray, val mime: String)
    private fun fetch(uri: URI, limit: Int): Reply {
        checkpoint()
        val connection = uri.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            synchronized(lock) { checkpoint(); active = connection }
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 6_000; connection.readTimeout = 8_000
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", "T4xSuite-Sitemap/1.6.0")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Connection", "close")
            checkpoint()
            val status = connection.responseCode
            require(status in 100..599) { "Invalid HTTP status" }
            checkpoint()
            val out = ByteArrayOutputStream()
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            stream?.use { input ->
                val buffer = ByteArray(8192)
                while (out.size() < limit) {
                    checkpoint()
                    val count = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
                    if (count < 0) break
                    out.write(buffer, 0, count)
                }
            }
            return Reply(status, out.toByteArray(), connection.contentType.orEmpty().substringBefore(';').lowercase(Locale.ROOT))
        } finally { synchronized(lock) { if (active === connection) active = null }; connection.disconnect() }
    }

    private fun fingerprint(reply: Reply, uri: URI): String {
        val text = reply.body.toString(Charsets.UTF_8).replace(uri.toString(), "{path}").let {
            if (uri.rawPath.length > 1) it.replace(uri.rawPath, "{path}") else it
        }
            .replace(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F-]{27,}"), "{id}").replace(Regex("\\s+"), " ").trim()
        return "${reply.status}:${reply.mime}:" + java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val MAX_EXCHANGES = 250
        const val MAX_BODY = 1024 * 1024
        const val MAX_ROBOTS = 256 * 1024
        const val MAX_PROBES = 64
        const val MAX_PROBE_BODY = 16 * 1024
        const val PROBE_DELAY_MS = 120L
        const val MAX_ENDPOINTS = 4096
        const val MAX_PARAMS = 128
        const val MAX_CANDIDATES = 512
        private val STATIC_EXTENSIONS = setOf("css", "png", "jpg", "jpeg", "gif", "svg", "ico", "webp", "avif", "woff", "woff2", "ttf", "eot", "map", "mp3", "mp4", "webm", "pdf")
        private val ATTRIBUTES = Regex("""(?i)\b(?:href|src|action|data-src)\s*=\s*(?:"([^"<>]{1,4096})"|'([^'<>]{1,4096})'|([^\s<>"']{1,4096}))""")
        private val QUOTED = Regex("""["'`]([^"'`\r\n<>]{1,4096})["'`]""")
        private fun header(headers: String, name: String) = headers.lineSequence().firstOrNull { it.substringBefore(':').equals(name, true) }?.substringAfter(':', "")?.trim().orEmpty()
        private fun port(uri: URI) = if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80
        fun sameOrigin(a: URI, b: URI) = a.scheme.equals(b.scheme, true) && a.host.equals(b.host, true) && port(a) == port(b)

        /** Credential-free HTTP(S) only; bare authorities prefer the most recently observed scheme. */
        fun normalizeTarget(value: String, history: List<ProxyExchange> = emptyList()): URI? = runCatching {
            val raw = value.trim()
            require(raw.isNotEmpty() && raw.length <= 4096 && raw.none { it.isWhitespace() || it.code < 32 || it == '\\' })
            val explicit = raw.startsWith("http://", true) || raw.startsWith("https://", true)
            val provisional = URI(if (explicit) raw else "https://$raw")
            require(provisional.scheme.lowercase(Locale.ROOT) in setOf("http", "https") && !provisional.host.isNullOrBlank() &&
                provisional.rawUserInfo == null && provisional.port in -1..65535 && provisional.port != 0)
            val scheme = if (explicit) provisional.scheme.lowercase(Locale.ROOT) else history.asSequence()
                .filterNot { it.method.equals("CONNECT", true) }.sortedByDescending { it.id }
                .mapNotNull { runCatching { URI(it.target) }.getOrNull() }
                .firstOrNull { it.host.equals(provisional.host, true) && it.rawUserInfo == null && it.scheme in setOf("http", "https") }?.scheme ?: "https"
            val host = provisional.host.lowercase(Locale.ROOT).removeSurrounding("[", "]")
            val authorityHost = if (host.contains(':')) "[$host]" else host
            val authority = authorityHost + if (provisional.port > 0 && provisional.port != if (scheme == "https") 443 else 80) ":${provisional.port}" else ""
            val path = provisional.rawPath.orEmpty().ifEmpty { "/" }
            require(safePath(path))
            URI("$scheme://$authority$path" + provisional.rawQuery?.let { "?$it" }.orEmpty()).also { require(it.toASCIIString().length <= 4096) }
        }.getOrNull()

        private fun safePath(path: String): Boolean {
            if (path.length > 4096 || path.count { it == '/' } > 32 || path.startsWith("//")) return false
            var decoded = path
            repeat(3) {
                if (decoded.any { it == '\\' || it.code < 32 || it.code == 127 } || decoded.split('/').any { it == "." || it == ".." }) return false
                decoded = runCatching { URLDecoder.decode(decoded.replace("+", "%2B"), "UTF-8") }.getOrElse { return false }
            }
            return !decoded.contains('%') && decoded.none { it == '\\' || it.code < 32 || it.code == 127 } && decoded.split('/').none { it == "." || it == ".." }
        }
        fun resolve(base: URI, candidate: String): URI? = runCatching {
            require(candidate.isNotBlank() && !candidate.startsWith('#') && !candidate.startsWith("//") && !candidate.startsWith("\\"))
            val relative = URI(candidate)
            require(safePath(relative.rawPath.orEmpty()))
            val result = normalizeTarget(base.resolve(relative).toString()) ?: return null
            result.takeIf { sameOrigin(base, it) }
        }.getOrNull()

        fun historyTargets(history: List<ProxyExchange>): List<URI> = history.asSequence()
            .filterNot { it.method.equals("CONNECT", true) }.sortedByDescending { it.id }.mapNotNull { normalizeTarget(it.target) }
            .map { URI("${it.scheme}://${it.rawAuthority}/") }.distinctBy { it.toString() }.toList()

        fun parseRobots(origin: URI, text: String): List<URI> {
            val found = linkedSetOf<URI>()
            for (line in text.take(MAX_ROBOTS).lineSequence()) {
                val clean = line.substringBefore('#').trim()
                val kind = clean.substringBefore(':').lowercase(Locale.ROOT)
                if (kind !in setOf("allow", "disallow", "sitemap") || ':' !in clean) continue
                val path = clean.substringAfter(':').trim().removeSuffix("$").removeSuffix("*")
                if (path.isEmpty() || '*' in path || '$' in path || !(path.startsWith('/') || kind == "sitemap")) continue
                resolve(origin, path)?.let { found += it }
                if (found.size == MAX_PROBES) break
            }
            return found.toList()
        }
        private fun formParameters(text: String, kind: String): Set<Parameter> = text.split('&', limit = MAX_PARAMS + 1).take(MAX_PARAMS).mapNotNull {
            runCatching { URLDecoder.decode(it.substringBefore('='), "UTF-8") }.getOrNull()?.takeIf { name -> name.isNotBlank() && name.length <= 128 && name.none { c -> c.code < 32 } }?.let { name -> Parameter(name, kind) }
        }.toSet()
        private fun queryParameters(uri: URI) = uri.rawQuery?.let { formParameters(it, "query") } ?: emptySet()
        private fun jsonParameters(text: String): Set<Parameter> = Regex(""""([^"\\\r\n]{1,128})"\s*:""").findAll(text).take(MAX_PARAMS).map { Parameter(it.groupValues[1], "JSON") }.toSet()

        fun repeaterDraft(row: Endpoint): Pair<String, String> {
            val uri = checkNotNull(normalizeTarget(row.url))
            require(Regex("[A-Z]{1,20}").matches(row.method) && row.method != "CONNECT")
            val raw = "${row.method} ${uri.toASCIIString()} HTTP/1.1\r\nHost: ${uri.rawAuthority}\r\nConnection: close\r\n\r\n"
            check(PlainHttpRequest.parse(raw.toByteArray(Charsets.ISO_8859_1), uri.scheme) != null)
            return raw to uri.scheme
        }
        private fun directory(path: String, rows: List<Endpoint>): Directory {
            val own = mutableListOf<Endpoint>()
            val children = sortedMapOf<String, MutableList<Endpoint>>()
            rows.forEach { row ->
                val rest = row.path.removePrefix(path)
                val slash = rest.indexOf('/')
                if (row.path != path.removeSuffix("/") && slash >= 0 && rest.isNotEmpty())
                    children.getOrPut(path + rest.substring(0, slash + 1)) { mutableListOf() }
            }
            for (row in rows) {
                if (row.path == path.removeSuffix("/")) { own += row; continue }
                val rest = row.path.removePrefix(path)
                val slash = rest.indexOf('/')
                if (slash < 0 && path + rest + "/" in children) children.getValue(path + rest + "/").add(row)
                else if (slash < 0 || rest.isEmpty()) own += row
                else children.getOrPut(path + rest.substring(0, slash + 1)) { mutableListOf() }.add(row)
            }
            return Directory(path, rows.size, children.map { (child, entries) -> directory(child, entries) }, own.sortedBy { it.key })
        }
    }
}
