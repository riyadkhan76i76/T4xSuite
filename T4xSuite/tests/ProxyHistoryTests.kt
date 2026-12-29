package dev.t4xsuite.contracts.proxyhistory

import dev.t4xsuite.proxy.*
import dev.t4xsuite.core.H2Event
import dev.t4xsuite.core.H2Head
import dev.t4xsuite.core.H2Session
import dev.t4xsuite.core.NativeProtocols
import dev.t4xsuite.core.ProtocolHeader
import dev.t4xsuite.tests.TestCertificates
import java.net.Socket
import java.net.ServerSocket
import java.net.InetAddress
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.*

/**
 * JDK 17 has no non-deprecated `Locale` factory; this keeps the Turkish case-folding
 * fixture compiling against the supported toolchain without a build warning.
 */
@Suppress("DEPRECATION")
private fun turkishLocale() = java.util.Locale("tr", "TR")

/** Exercise Android-style unsupported SAX features on the host without Android classes. */
class PortableImportSaxFactory : javax.xml.parsers.SAXParserFactory() {
    private val delegate = javax.xml.parsers.SAXParserFactory.newDefaultInstance()
    override fun setFeature(name: String, value: Boolean) { throw org.xml.sax.SAXNotRecognizedException(name) }
    override fun getFeature(name: String) = false
    override fun newSAXParser(): javax.xml.parsers.SAXParser {
        val actual = delegate.newSAXParser()
        val reader = object : org.xml.sax.helpers.XMLFilterImpl(actual.xmlReader) {
            override fun setFeature(name: String, value: Boolean) { throw org.xml.sax.SAXNotRecognizedException(name) }
        }
        return object : javax.xml.parsers.SAXParser() {
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun getParser(): org.xml.sax.Parser = actual.parser
            override fun getXMLReader(): org.xml.sax.XMLReader = reader
            override fun isNamespaceAware() = false
            override fun isValidating() = false
            override fun setProperty(name: String, value: Any?) = actual.setProperty(name, value)
            override fun getProperty(name: String): Any = actual.getProperty(name)
        }
    }
}

fun quietProxy() = LocalProxy(object : LocalProxy.Listener {
    override fun changed() = Unit
    override fun waiting(request: InterceptedRequest) { request.continueOriginal() }
})
fun readHead(socket: Socket): String {
    val out = ByteArrayOutputStream(); var tail = 0
    while (out.size() < 65536) {
        val next = socket.getInputStream().read(); check(next >= 0) { "Incomplete fixture headers" }
        out.write(next); tail = (tail shl 8) or next
        if (tail == 0x0d0a0d0a) return out.toString("ISO-8859-1")
    }
    error("Fixture headers too large")
}
fun send(socket: Socket, text: String) { socket.getOutputStream().apply { write(text.toByteArray(Charsets.ISO_8859_1)); flush() } }
fun waitUntil(block: () -> Boolean) {
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    while (!block()) { check(System.nanoTime() < end) { "Fixture condition timed out" }; Thread.sleep(2) }
}
@Suppress("UNCHECKED_CAST")
fun sockets(proxy: LocalProxy, field: String): MutableSet<Socket> =
    proxy.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(proxy) as MutableSet<Socket>
fun socketCount(proxy: LocalProxy, field: String): Int { val set = sockets(proxy, field); return synchronized(set) { set.size } }
fun workers(proxy: LocalProxy) = proxy.javaClass.getDeclaredField("io").apply { isAccessible = true }.get(proxy) as ThreadPoolExecutor

fun runTests() {
    var passed = 0
    fun test(name: String, block: () -> Unit) { block(); passed++; println("PASS Proxy/History upgrade: $name") }
    test("History anchor follows prepends, nearest surviving neighbors and clamped replacements") {
        fun page(vararg ids: Long) = ids.map { ProxyExchange(it, "GET", "/", true, "12:00", ExchangeState.FORWARDED) }
        val before = page(8, 5, 7, 4, 3)
        check(historyAnchorPosition(before, page(10, 9) + before, 2, 7) == 4)
        check(historyAnchorPosition(before, page(9, 8, 5, 4), 2, 7) == 3)
        check(historyAnchorPosition(before, page(10, 9, 8, 5, 7), 4, 3) == 4)
        check(historyAnchorPosition(before, page(8, 4), 2, 7) == 1)
        check(historyAnchorPosition(before, page(20, 19), 4, 3) == 1)
        check(historyAnchorPosition(before, before, 3, null) == 3)
        check(historyAnchorPosition(before, emptyList(), 3, 4) == -1)
    }
    test("single-entry metadata deletion reclaims exactly its estimate and rejects late updates") {
        val history = ExchangeHistory()
        val first = ProxyExchange(1, "GET", "https://example.test/one", true, "12:00", ExchangeState.FORWARDED,
            request = "GET /one HTTP/1.1\r\nHost: example.test\r\n\r\n", responseBody = ByteArray(127), streamLog = "event\n")
        val second = first.copy(id = 2, target = "https://example.test/two", responseBody = ByteArray(253))
        history.add(first)
        val firstBytes = history.retainedBytes
        history.add(second)
        check(history.retainedBytes > firstBytes)
        check(history.removeById(second.id))
        check(history.retainedBytes == firstBytes && history.snapshot().map { it.id } == listOf(first.id))
        history.update(second.copy(responseBody = ByteArray(1024), streamLog = "late completion"))
        check(history.find(second.id) == null && history.retainedBytes == firstBytes)
        check(!history.removeById(second.id) && history.retainedBytes == firstBytes)
        check(history.removeById(first.id) && history.retainedBytes == 0L && history.snapshot().isEmpty())
        check(!history.removeById(first.id) && history.retainedBytes == 0L)
    }
    test("single-entry proxy deletion advances generation once and keeps search and protocol filters consistent") {
        val proxy = quietProxy()
        try {
            fun row(id: Long, protocol: String, path: String) = ProxyExchange(id, "GET", "https://example.test/$path", true,
                "12:00", ExchangeState.FORWARDED, status = 200,
                request = "GET /$path HTTP/1.1\r\nHost: example.test\r\n\r\n", responseBody = "needle-$path".toByteArray(),
                responseMime = if (protocol == "SSE") "text/event-stream" else "text/plain", protocol = protocol)
            check(proxy.restoreHistory(listOf(row(3, "SSE", "events"), row(2, "HTTP/2", "api"), row(1, "HTTP/1.1", "keep")),
                proxy.historyGeneration) == 3)
            val initial = proxy.history()
            val removed = initial.first()
            val survivorBytes = ExchangeHistory().apply { initial.drop(1).asReversed().forEach(::add) }.retainedBytes
            val generation = proxy.historyGeneration
            check(initial.filter { WorkbenchTools.matches("needle-events", it) }.map { it.id } == listOf(removed.id))
            check(proxy.removeHistoryExchange(removed.id))
            check(proxy.historyGeneration == generation + 1 && proxy.historyBytes() == survivorBytes)
            check(proxy.historyExchange(removed.id) == null && proxy.history().size == 2)
            check(!proxy.removeHistoryExchange(removed.id) && !proxy.removeHistoryExchange(Long.MAX_VALUE))
            check(proxy.historyGeneration == generation + 1 && proxy.historyBytes() == survivorBytes)
            val retained = proxy.history()
            check(proxy.searchHistoryBodies(retained, "needle-events").isEmpty())
            check(retained.none { WorkbenchTools.matches("events", it) })
            check(retained.none { HistoryFilter.protocolMatches("SSE", it.protocol, it.status, it.responseMime, it.request) })
            check(retained.all { HistoryFilter().matches(it) &&
                HistoryFilter.protocolMatches("HTTP", it.protocol, it.status, it.responseMime, it.request) })
            check(retained.filter { WorkbenchTools.matches("needle-keep", it) }.map { it.id } == listOf(retained.last().id))
            check(proxy.restoreHistory(initial, generation) == null)
            retained.forEach { check(proxy.removeHistoryExchange(it.id)) }
            check(proxy.historyBytes() == 0L && proxy.history().isEmpty())
        } finally { proxy.stop(); proxy.clearHistory() }
    }
    test("16 MiB disk prefix has bounded positional reads and fails closed after truncation or purge") {
        val directory = java.nio.file.Files.createTempDirectory("history-pages-").toFile()
        val spool = HistoryBodySpool(directory)
        try {
            val capture = spool.capture()
            val buffer = ByteArray(8192) { (it % 251).toByte() }
            repeat(HistoryBodySpool.MAX_CAPTURE / buffer.size + 2) { capture.add(buffer, buffer.size) }
            val ref = capture.finish()!!.get(5, TimeUnit.SECONDS)
            check(ref.length == 16 * 1024 * 1024)
            check(spool.readChunk(ref.offset, ref.length, Int.MAX_VALUE).size == 65536)
            val end = spool.readChunk(ref.offset + ref.length - 8192, 8192, 65536)
            check(end.contentEquals(buffer))
            check(spool.read(ref).size == PlainHttpRequest.MAX_BODY)
            check(spool.readChunk(-1, 1).isEmpty() && spool.readChunk(0, -1).isEmpty())
            val file = java.io.File(directory, "segment_0")
            java.io.RandomAccessFile(file, "rw").use { it.setLength(1) }
            check(spool.readChunk(ref.offset, ref.length).isEmpty())
            file.delete()
            check(spool.readChunk(ref.offset, ref.length).isEmpty())
        } finally { spool.close(); directory.listFiles()?.forEach { it.delete() }; directory.delete() }
    }
    test("two 32 MiB History segments cap disk, recycle old spans and preserve reads through proxy stop") {
        val directory = java.nio.file.Files.createTempDirectory("history-rotation-").toFile()
        val spool = HistoryBodySpool(directory)
        val payload = ByteArray(16 * 1024 * 1024) { 66 }
        try {
            val refs = ArrayList<HistoryBodyRef>()
            repeat(5) {
                val capture = spool.capture()
                capture.add(payload, payload.size)
                refs += capture.finish()!!.get(5, TimeUnit.SECONDS)
            }
            check(refs.last().length == payload.size)
            check(spool.readChunk(refs.first(), 0, 8).isEmpty())
            check(spool.readChunk(refs.last(), 0, 8).contentEquals(ByteArray(8) { 66 }))
            check(directory.listFiles()!!.filter { it.name.startsWith("segment_") }.sumOf { it.length() } <= 64L * 1024 * 1024)

            val compressed = java.io.ByteArrayOutputStream().also { out ->
                java.util.zip.GZIPOutputStream(out).use { it.write(("{\"ok\":true}" + " ".repeat(600 * 1024)).toByteArray()) }
            }.toByteArray() + ByteArray(600 * 1024) { 65 }
            val encodedRef = spool.append(compressed).get(5, TimeUnit.SECONDS)
            val pretty = spool.prettyCompressedPrefix(encodedRef,
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n")
            check(pretty != null && "\"ok\": true" in pretty)
        } finally { spool.close(); directory.listFiles()?.forEach { it.delete() }; directory.delete() }
    }
    test("proxy stop leaves captured History response bodies readable until Clear") {
        val directory = java.nio.file.Files.createTempDirectory("history-stop-").toFile()
        val proxy = LocalProxy(object : LocalProxy.Listener {
            override fun changed() = Unit
            override fun waiting(request: InterceptedRequest) = Unit
        }, directory)
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { server ->
                val origin = executor.submit {
                    server.accept().use { peer ->
                        peer.soTimeout = 5000; readHead(peer)
                        send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello")
                    }
                }
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { browser ->
                    browser.soTimeout = 5000
                    send(browser, "GET http://127.0.0.1:${server.localPort}/history HTTP/1.1\r\nHost: 127.0.0.1:${server.localPort}\r\nConnection: close\r\n\r\n")
                    check(browser.getInputStream().readBytes().toString(Charsets.ISO_8859_1).endsWith("hello"))
                }
                origin.get(5, TimeUnit.SECONDS)
                waitUntil { proxy.history().singleOrNull()?.responseBodySpool != null }
                val ref = proxy.history().single().responseBodySpool!!
                proxy.stop()
                check(proxy.loadBody(ref).toString(Charsets.ISO_8859_1) == "hello")
                proxy.clearHistory()
                check(proxy.loadBodyChunk(ref, 0).isEmpty())
            }
        } finally { proxy.stop(); executor.shutdownNow(); proxy.clearHistory(); directory.listFiles()?.forEach { it.delete() }; directory.delete() }
    }
    test("default shows CONNECT and decrypted requests; explicit hiding remains reversible") {
        val defaults = HistoryFilter()
        check(!defaults.active && !defaults.hideConnect)
        check(defaults.matches("CONNECT", "example.test:443") && defaults.matches("connect", "[::1]:443"))
        for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"))
            check(defaults.matches(method, "https://example.test/a.png?x=1"))
        val filter = HistoryFilter(hideConnect = true)
        check(filter.active && filter.matches("GET", "https://example.test/a.png?x=1") && !filter.matches("CONNECT", "example.test:443"))
        check(!HistoryFilter(includePatterns = " ,\n\r ", customExcludedExtensions = " . , ", hideConnect = false).active)
    }
    test("protocol pills AND search filter HTTP, WebSocket, SSE and gRPC with All as default") {
        fun captured(id: Long, protocol: String, target: String, status: Int = 200,
                     mime: String = "text/html", method: String = "GET", requestType: String = "") = ProxyExchange(
            id = id, method = method, target = target, isHttps = true, time = "12:34:56",
            state = ExchangeState.FORWARDED, status = status,
            request = "$method $target HTTP/1.1\r\nHost: example.test\r\n" +
                (if (requestType.isEmpty()) "" else "Content-Type: $requestType\r\n") + "\r\n",
            responseHeaders = "HTTP/1.1 $status OK\r\nContent-Type: $mime\r\n\r\n",
            responseMime = mime, protocol = protocol)
        val plain = captured(1, "HTTP/1.1", "https://example.test/api/plain")
        val h2 = captured(2, "HTTP/2", "https://example.test/api/h2")
        val tunnel = captured(3, "HTTP/1.1", "example.test:443", method = "CONNECT")
        val ws = captured(4, "WebSocket", "https://example.test/socket", status = 101)
        val wsUpgrade = captured(5, "HTTP/1.1", "https://example.test/upgrade", status = 101)
        val wsExtended = captured(6, "WebSocket", "https://example.test/extended")
        val sse = captured(7, "SSE", "https://example.test/events", mime = "text/event-stream; charset=utf-8")
        val sseMime = captured(8, "HTTP/1.1", "https://example.test/events-raw", mime = "text/event-stream")
        val grpc = captured(9, "gRPC", "https://example.test/grpc", mime = "application/grpc+proto")
        val grpcRequest = captured(10, "HTTP/2", "https://example.test/grpc-request", requestType = "application/grpc")
        val all = listOf(plain, h2, tunnel, ws, wsUpgrade, wsExtended, sse, sseMime, grpc, grpcRequest)
        fun selected(protocol: String, query: String = "") = all.filter { row ->
            HistoryFilter().matches(row) &&
                HistoryFilter.protocolMatches(protocol, row.protocol, row.status, row.responseMime, row.request) &&
                WorkbenchTools.matches(query, row)
        }
        check(HistoryFilter.protocolMatches("All", "WebSocket", 101, "text/html", ""))
        check(selected("All") == all)
        check(selected("HTTP") == listOf(plain, h2, tunnel))
        check(selected("WebSocket") == listOf(ws, wsUpgrade, wsExtended))
        check(selected("SSE") == listOf(sse, sseMime))
        check(selected("gRPC") == listOf(grpc, grpcRequest))
        check(selected("HTTP", "api") == listOf(plain, h2))
        check(selected("WebSocket", "socket") == listOf(ws))
        check(selected("SSE", "events") == listOf(sse, sseMime))
        check(selected("gRPC", "grpc") == listOf(grpc, grpcRequest))
        check(selected("HTTP", "events").isEmpty())
        check(selected("WebSocket", "extended") == listOf(wsExtended))
    }
    test("default and blank-query counters omit matching regardless of the displayed page size") {
        val bytes = (4.2 * 1024 * 1024).toLong()
        for (query in listOf("", " \t\n")) for (shown in listOf(0, 30, 95)) {
            check(formatHistoryCounter(shown, 95, bytes, query, HistoryFilter() != HistoryFilter()) ==
                "95 / 10,000 retained · 4.2 / 48 MiB")
        }
        check(formatHistoryCounter(0, 0, 0) == "0 / 10,000 retained · 0.0 / 48 MiB")
    }
    test("search and every individual filter rule show matching over retained with stable MiB formatting") {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            val bytes = (4.2 * 1024 * 1024).toLong()
            check(formatHistoryCounter(12, 95, bytes, "api") ==
                "12 / 95 matching · 95 / 10,000 retained · 4.2 / 48 MiB")
            val filters = listOf(HistoryFilter(includePatterns = "*test*"), HistoryFilter(excludePatterns = "*private*"),
                HistoryFilter(customExcludedExtensions = "png"), HistoryFilter(includeMimes = setOf("JSON")),
                HistoryFilter(includeCodes = setOf("2xx")), HistoryFilter(excludeCodes = setOf("5xx")),
                HistoryFilter(hideImages = true), HistoryFilter(hideTrackers = true), HistoryFilter(hideFonts = true),
                HistoryFilter(hideCss = true), HistoryFilter(hideJs = true), HistoryFilter(hideConnect = true),
                HistoryFilter(hideMedia = true), HistoryFilter(hideHtml = true), HistoryFilter(hideJson = true),
                HistoryFilter(includePatterns = " "))
            for (filter in filters) for (shown in listOf(0, 30, 70)) {
                check(formatHistoryCounter(shown, 95, bytes, " \t", filter != HistoryFilter()) ==
                    "$shown / 95 matching · 95 / 10,000 retained · 4.2 / 48 MiB")
            }
        } finally { java.util.Locale.setDefault(previous) }
    }
    test("explicit filter Reset clears every rule to plain defaults without consulting CA state") {
        for (hideConnect in listOf(false, true)) {
            val state = HistoryDialogState(HistoryFilter(includePatterns = "*test*", excludePatterns = "*private*",
                customExcludedExtensions = "json", includeMimes = setOf("JS", "JSON", "GRAPHQL"),
                includeCodes = setOf("1xx", "2xx"), excludeCodes = setOf("4xx", "5xx"),
                hideImages = true, hideTrackers = true, hideFonts = true, hideCss = true, hideJs = true,
                hideConnect = hideConnect, hideMedia = true, hideHtml = true, hideJson = true))
            state.reset()
            val reset = state.snapshot()
            check(reset == HistoryFilter() && !reset.active)
            check(reset.includePatterns.isEmpty() && reset.excludePatterns.isEmpty() && reset.customExcludedExtensions.isEmpty())
            check(reset.includeMimes.isEmpty() && reset.includeCodes.isEmpty() && reset.excludeCodes.isEmpty())
            check(!reset.hideImages && !reset.hideTrackers && !reset.hideFonts && !reset.hideCss && !reset.hideJs)
            check(!reset.hideMedia && !reset.hideHtml && !reset.hideJson && !reset.hideConnect)
            check(!state.hideValue("CONNECT tunnels") && reset.matches("CONNECT", "test:443"))
            check(reset.matches("GET", "https://other/a.json"))
            state.setHide("CONNECT tunnels", true)
            state.reset()
            check(state.snapshot() == HistoryFilter())
        }
    }
    test("manual CONNECT toggles preserve unrelated rules and reopening retains either choice") {
        val original = HistoryFilter(includePatterns = "*test*", hideImages = true, excludeCodes = setOf("5xx"))
        val state = HistoryDialogState(original)
        for (hidden in listOf(true, false, true, false)) {
            state.setHide("CONNECT tunnels", hidden)
            val selected = state.snapshot()
            check(selected == original.copy(hideConnect = hidden))
            check(selected.matches("CONNECT", "test:443") == !hidden)
            check(selected.matches("GET", "https://test/api") && selected.matches("POST", "https://test/api"))
            check(!selected.matches("GET", "https://test/a.png"))
            val reopened = HistoryDialogState(selected)
            check(reopened.hideValue("CONNECT tunnels") == hidden && reopened.snapshot() == selected)
            reopened.setHide("Images", false)
            check(reopened.hideConnect == hidden)
        }
    }
    test("all five code chips use latest-wins in both directions without clearing other codes") {
        for (range in 1..5) {
            val state = HistoryDialogState()
            val name = "${range}xx"; val other = "${if (range == 5) 1 else range + 1}xx"
            state.setExcludeCode(other, true)
            state.setExcludeCode(name, true)
            state.setIncludeCode(name, true)
            check(state.includeCodes == setOf(name) && state.excludeCodes == setOf(other))
            check(state.snapshot().matches("GET", "https://test/", status = range * 100))
            state.setIncludeCode(other, true)
            state.setExcludeCode(name, true)
            check(state.excludeCodes == setOf(name) && state.includeCodes == setOf(other))
            check(!state.snapshot().matches("GET", "https://test/", status = range * 100))
            state.setIncludeCode(name, false)
            check(state.excludeCodes == setOf(name))
            state.setIncludeCode(name, true)
            state.setExcludeCode(name, false)
            check(name in state.includeCodes && name !in state.excludeCodes)
            state.setIncludeCode(name, false)
            check(state.includeCodes == setOf(other))
        }
    }
    test("JS and JSON MIME and Hide chips use latest-wins and preserve unrelated selections") {
        for (name in listOf("JS", "JSON")) {
            val other = if (name == "JS") "JSON" else "JS"
            val state = HistoryDialogState()
            state.setIncludeMime("GRAPHQL", true)
            state.setHide(other, true)
            state.setHide(name, true)
            state.setIncludeMime(name, true)
            check(state.includeMimes == setOf("GRAPHQL", name) && !state.hideValue(name) && state.hideValue(other))
            check(state.snapshot().matches("GET", "https://test/a.${name.lowercase()}"))
            state.setHide(name, true)
            check(state.includeMimes == setOf("GRAPHQL") && state.hideValue(name) && state.hideValue(other))
            check(!state.snapshot().matches("GET", "https://test/a.${name.lowercase()}"))
            state.setIncludeMime(name, false)
            check(state.hideValue(name))
            state.setIncludeMime(name, true)
            state.setHide(name, false)
            check(name in state.includeMimes && !state.hideValue(name))
            state.setIncludeMime(name, false)
            check(state.includeMimes == setOf("GRAPHQL") && state.hideValue(other))
        }
    }
    test("include MIME chips detect JS, JSON and GraphQL from MIME, decoded paths, URLs and JSON operations") {
        val js = HistoryFilter(includeMimes = setOf("JS"))
        check(js.matches("GET", "https://test/a.js"))
        check(js.matches("GET", "https://test/a%2Emjs"))
        check(js.matches("GET", "https://test/a", responseMime = "application/ecmascript"))
        check(js.matches("GET", "https://test/a", responseHeaders = "HTTP/1.1 200 OK\r\nContent-Type: text/javascript; charset=utf-8\r\n\r\n"))
        check(!js.matches("GET", "https://test/a.json", responseMime = "application/json"))
        val json = HistoryFilter(includeMimes = setOf("JSON"))
        check(json.matches("GET", "https://test/a", responseMime = "application/problem+json"))
        check(json.matches("GET", "https://test/a.json"))
        val graphql = HistoryFilter(includeMimes = setOf("GRAPHQL"))
        check(graphql.matches("GET", "https://test/graphql"))
        check(graphql.matches("POST", "https://test/api", request = "POST / HTTP/1.1\r\nContent-Type: application/graphql\r\n\r\nquery { viewer { id } }"))
        check(graphql.matches("POST", "https://test/api", request = "POST / HTTP/1.1\r\nContent-Type: application/json\r\n\r\n{\"operationName\":\"Lookup\"}"))
        check(!graphql.matches("GET", "https://test/unrelated"))
    }
    test("status code include and exclude chips use numeric HTTP ranges and exclusions win") {
        for (range in 1..5) {
            val code = range * 100
            val chip = "${range}xx"
            check(HistoryFilter(includeCodes = setOf(chip)).matches("GET", "https://test/", status = code))
            check(!HistoryFilter(includeCodes = setOf(chip)).matches("GET", "https://test/", status = 0))
            check(!HistoryFilter(excludeCodes = setOf(chip)).matches("GET", "https://test/", status = code))
            check(HistoryFilter(excludeCodes = setOf(chip)).matches("GET", "https://test/", status = if (range == 5) 499 else (range + 1) * 100))
        }
        val conflict = HistoryFilter(includeCodes = setOf("2xx"), excludePatterns = "*private*")
        check(!conflict.matches("GET", "https://test/private", status = 200))
        check(!HistoryFilter(includeCodes = setOf("2xx")).matches("GET", "https://test/"))
    }
    test("all 38 tracker host patterns safely match only their declared hosts or wildcard subdomains") {
        check(HistoryFilter.TRACKERS.size == 38)
        val filter = HistoryFilter(hideTrackers = true, hideConnect = false)
        for (pattern in HistoryFilter.TRACKERS) {
            val host = pattern.removePrefix("*.")
            if (pattern.startsWith("*.")) {
                check(!filter.matches("GET", "https://sub.$host/pixel"))
                check(filter.matches("GET", "https://$host/pixel"))
            } else {
                check(!filter.matches("GET", "https://$host/pixel"))
                check(filter.matches("GET", "https://sub.$host/pixel"))
            }
            check(filter.matches("GET", "https://$host.evil.test/pixel"))
            check(filter.matches("GET", "https://not-$host/pixel"))
        }
    }
    test("separate asset, media, HTML and JSON hide chips match MIME and extensions") {
        check(!HistoryFilter(hideImages = true).matches("GET", "https://test/a", responseMime = "image/avif"))
        check(!HistoryFilter(hideFonts = true).matches("GET", "https://test/a", responseMime = "font/woff2"))
        check(!HistoryFilter(hideCss = true).matches("GET", "https://test/a", responseMime = "text/css"))
        check(!HistoryFilter(hideJs = true).matches("GET", "https://test/a", responseMime = "application/javascript"))
        check(!HistoryFilter(hideMedia = true).matches("GET", "https://test/a", responseMime = "application/dash+xml"))
        check(!HistoryFilter(hideHtml = true).matches("GET", "https://test/a", responseMime = "application/xhtml+xml"))
        check(!HistoryFilter(hideJson = true).matches("GET", "https://test/a", responseMime = "application/ld+json"))
        for (ext in listOf("mp4", "webm", "mkv", "mp3", "m4a", "wav", "ogg", "aac", "flac", "m3u8", "ts", "mov", "avi"))
            check(!HistoryFilter(hideMedia = true).matches("GET", "https://test/a.$ext"))
        check(!HistoryFilter(hideHtml = true).matches("GET", "https://test/a.htm"))
        check(!HistoryFilter(hideJson = true).matches("GET", "https://test/a.json"))
    }
    test("include lists combine with OR and match URL or domain case insensitively") {
        val filter = HistoryFilter(includePatterns = "*example.com*,\n*.bd\r\napi.test")
        check(filter.active)
        for (url in listOf("https://WWW.Example.COM/a", "https://site.bd/a", "http://api.test:8080/a")) check(filter.matches("GET", url))
        check(!filter.matches("GET", "https://unrelated.test/a"))
        check(!filter.matches("GET", "https://site.bd.evil.test/a"))
    }
    test("exclude terms and endpoints override includes without changing input history") {
        val filter = HistoryFilter(includePatterns = "*example.test*", excludePatterns = "*googleads*,\n*analytics*\n/metrics*")
        val history = listOf("https://example.test/main", "https://example.test/analytics/event", "https://example.test/metrics?q=1", "https://other.test/main")
        val before = history.toList()
        check(history.filter { filter.matches("GET", it) } == listOf(history.first()))
        check(history == before && HistoryFilter().matches("GET", history[1]))
    }
    test("wildcards are anchored globs while regex punctuation remains literal") {
        check(HistoryFilter(includePatterns = "https://*.test/a*").matches("GET", "https://sub.test/abc"))
        check(!HistoryFilter(includePatterns = "https://*.test/a*").matches("GET", "https://sub.test/b"))
        check(HistoryFilter(includePatterns = "*aa").matches("GET", "https://test/aaaa"))
        check(HistoryFilter(includePatterns = "**a**b**").matches("GET", "https://test/ab"))
        check(!HistoryFilter(includePatterns = "a*a").matches("GET", "a"))
        check(HistoryFilter(includePatterns = "[literal]").matches("GET", "broken/[literal]"))
        check(!HistoryFilter(includePatterns = "[literal]").matches("GET", "https://test/l"))
        check(HistoryFilter(includePatterns = "*").matches("GET", "") && !HistoryFilter(excludePatterns = "*").matches("GET", "https://test/"))
    }
    test("every image extension is hidden using the decoded path not query or fragment") {
        val filter = HistoryFilter(hideImages = true, hideConnect = false)
        for (ext in listOf("png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "bmp"))
            check(!filter.matches("GET", "https://test/image.${ext.uppercase()}?v=1#other.json"))
        check(!filter.matches("GET", "https://test/image%2Epng"))
        check(filter.matches("GET", "https://test/api?file=image.png") && filter.matches("GET", "https://test/a#image.png"))
        check(filter.matches("GET", "https://image.png/") && filter.matches("CONNECT", "image.png:443"))
    }
    test("script and font quick filters cover all requested extensions independently") {
        for (ext in listOf("js", "mjs", "css")) {
            check(!HistoryFilter(hideJs = true, hideCss = true).matches("GET", "https://test/a.$ext?v=1"))
            check(HistoryFilter(hideFonts = true).matches("GET", "https://test/a.$ext"))
        }
        for (ext in listOf("woff", "woff2", "ttf", "otf", "eot")) {
            check(!HistoryFilter(hideFonts = true).matches("GET", "https://test/a.$ext"))
            check(HistoryFilter(hideJs = true, hideCss = true).matches("GET", "https://test/a.$ext"))
        }
    }
    test("custom exclusions normalize commas whitespace optional dots and case") {
        val filter = HistoryFilter(customExcludedExtensions = " mp4, .JSON, ping, json,\n ")
        for (ext in listOf("mp4", "JSON", "ping")) check(!filter.matches("POST", "https://test/a.$ext?cache=off"))
        check(filter.matches("GET", "https://test/json") && filter.matches("GET", "https://test/a.json.txt"))
        check(filter.matches("GET", "https://test/a?format=.json"))
    }
    test("CONNECT filtering leaves captured inspected HTTPS requests visible") {
        val filter = HistoryFilter(hideConnect = true)
        check(!filter.matches("CONNECT", "example.test:443") && !filter.matches("connect", "[::1]:443"))
        check(filter.matches("GET", "https://example.test/a") && filter.matches("POST", "https://example.test/a"))
    }
    test("combined conditions and a fresh reset keep the same underlying entries") {
        val filter = HistoryFilter(includePatterns = "*.bd", excludePatterns = "*analytics*", hideImages = true, hideJs = true, hideCss = true,
            hideFonts = true, hideConnect = true, customExcludedExtensions = "json")
        check(filter.matches("GET", "https://example.bd/page"))
        for (path in listOf("a.png", "a.js", "a.css", "a.woff2", "a.json", "analytics")) check(!filter.matches("GET", "https://example.bd/$path"))
        check(!filter.matches("GET", "https://example.com/page") && !filter.matches("CONNECT", "example.bd:443"))
        val reset = HistoryFilter()
        check(!reset.active && !reset.hideConnect && reset.matches("GET", "https://example.bd/a.json") && reset.matches("CONNECT", "example.bd:443"))
    }
    test("malformed targets are safe and locale does not change case folding") {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(turkishLocale())
            check(HistoryFilter(includePatterns = "IMAGE").matches("GET", "https://test/image"))
            check(!HistoryFilter(hideImages = true).matches("GET", "broken path/a.PNG?x=1"))
            check(HistoryFilter().matches("GET", "[invalid%"))
        } finally { java.util.Locale.setDefault(previous) }
    }
    test("128 clients are admitted with 128 workers and overload rejects without leaking sockets") {
        val proxy = quietProxy(); proxy.start(); val clients = mutableListOf<Socket>()
        try {
            repeat(128) { clients.add(Socket("127.0.0.1", proxy.port)) }
            waitUntil { socketCount(proxy, "clients") == 128 }
            val pool = workers(proxy)
            check(pool.corePoolSize == 128 && pool.maximumPoolSize == 128)
            check(pool.queue.size + pool.queue.remainingCapacity() == 128)
            waitUntil { pool.activeCount == 128 && pool.queue.isEmpty() }
            Socket("127.0.0.1", proxy.port).use { extra ->
                extra.soTimeout = 5000
                check(extra.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 503"))
            }
            check(socketCount(proxy, "clients") == 128)
        } finally { clients.forEach { it.close() }; proxy.stop() }
        check(socketCount(proxy, "clients") == 0 && socketCount(proxy, "sockets") == 0)
    }
    test("40 idle keep-alive clients do not starve new HTTP work and load shortens idle expiry") {
        ServerSocket(0, 128, InetAddress.getByName("127.0.0.1")).use { server ->
            val origins = Executors.newCachedThreadPool()
            val clients = mutableListOf<Socket>()
            val peers = java.util.Collections.synchronizedList(mutableListOf<Socket>())
            val failure = AtomicReference<Throwable>()
            val acceptor = Thread {
                try { repeat(51) {
                    val peer = server.accept(); peers.add(peer)
                    origins.submit {
                        try { peer.use {
                            peer.soTimeout = 20000; readHead(peer)
                            send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
                            check(peer.getInputStream().read() == -1)
                        } } catch (error: Throwable) { failure.compareAndSet(null, error) }
                    }
                } } catch (error: Throwable) { if (!server.isClosed) failure.set(error) }
            }.apply { isDaemon = true; start() }
            val proxy = quietProxy(); proxy.start()
            try {
                fun request(): Socket = Socket("127.0.0.1", proxy.port).also { client ->
                    clients.add(client); client.soTimeout = 5000
                    val authority = "127.0.0.1:${server.localPort}"
                    send(client, "GET http://$authority/idle HTTP/1.1\r\nHost: $authority\r\n\r\n")
                    check(readHead(client).startsWith("HTTP/1.1 200"))
                    check(client.getInputStream().readNBytes(2).toString(Charsets.US_ASCII) == "ok")
                }
                repeat(40) { request() }
                val start = System.nanoTime()
                request()
                check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2000)
                clients.first().soTimeout = 250
                check(runCatching { clients.first().getInputStream().read() }.exceptionOrNull() is java.net.SocketTimeoutException)
                repeat(10) { request() }
                // All sessions entered idle while below threshold; the timeout must adapt afterward.
                clients.first().soTimeout = 4000
                check(clients.first().getInputStream().read() == -1)
            } finally {
                clients.forEach { it.close() }; proxy.stop(); server.close()
                acceptor.join(5000); origins.shutdown()
                try { check(origins.awaitTermination(5, TimeUnit.SECONDS)) }
                finally { synchronized(peers) { peers.forEach { it.close() } }; origins.shutdownNow() }
            }
            failure.get()?.let { throw AssertionError("Idle fixture failed", it) }
        }
    }
    test("50 simultaneous HTTP clients all drain queued work without dropped requests") {
        ServerSocket(0, 64, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 15000
            val failure = AtomicReference<Throwable>()
            val upstream = Thread {
                try { repeat(50) { server.accept().use { peer -> peer.soTimeout = 8000; readHead(peer); send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok") } } }
                catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val proxy = quietProxy(); proxy.start(); val callers = Executors.newFixedThreadPool(50)
            try {
                val ready = CountDownLatch(50); val start = CountDownLatch(1)
                val results = (1..50).map { index -> callers.submit<String> {
                    ready.countDown(); check(start.await(8, TimeUnit.SECONDS))
                    Socket("127.0.0.1", proxy.port).use { client ->
                        client.soTimeout = 10000
                        val authority = "127.0.0.1:${server.localPort}"
                        send(client, "GET http://$authority/$index HTTP/1.1\r\nHost: $authority\r\n\r\n")
                        client.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                    }
                } }
                check(ready.await(8, TimeUnit.SECONDS)); start.countDown()
                results.forEach { check(it.get(15, TimeUnit.SECONDS).endsWith("\r\n\r\nok")) }
                upstream.join(10000); check(!upstream.isAlive && failure.get() == null)
                check(proxy.history().size == 50)
            } finally { callers.shutdownNow(); proxy.stop() }
        }
    }
    test("executor rejection closes and removes the admitted socket and restart recreates workers") {
        val proxy = quietProxy(); proxy.start()
        try {
            workers(proxy).shutdown()
            Socket("127.0.0.1", proxy.port).use { client ->
                client.soTimeout = 5000
                check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 503"))
            }
            waitUntil { socketCount(proxy, "clients") == 0 && socketCount(proxy, "sockets") == 0 }
            proxy.stop(); proxy.start()
            check(!workers(proxy).isShutdown && workers(proxy).maximumPoolSize == 128)
        } finally { proxy.stop() }
    }
    test("client EOF half-closes upstream while a late response drains completely") {
        ServerSocket(0).use { server ->
            val failure = AtomicReference<Throwable>()
            val upstream = Thread {
                try { server.accept().use { peer ->
                    peer.soTimeout = 5000
                    check(peer.getInputStream().readBytes().toString(Charsets.ISO_8859_1) == "request-until-fin")
                    send(peer, "late-response-after-fin"); peer.shutdownOutput()
                } } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val proxy = quietProxy(); proxy.start()
            try {
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 8000
                    send(client, "CONNECT 127.0.0.1:${server.localPort} HTTP/1.1\r\nHost: 127.0.0.1:${server.localPort}\r\n\r\n")
                    check(readHead(client).startsWith("HTTP/1.1 200"))
                    send(client, "request-until-fin"); client.shutdownOutput()
                    check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1) == "late-response-after-fin")
                }
                upstream.join(8000); check(!upstream.isAlive && failure.get() == null)
            } finally { proxy.stop() }
        }
    }
    test("upstream EOF does not close the browser write direction prematurely") {
        ServerSocket(0).use { server ->
            val received = AtomicReference<String>(); val failure = AtomicReference<Throwable>()
            val upstream = Thread {
                try { server.accept().use { peer ->
                    peer.soTimeout = 5000; send(peer, "greeting"); peer.shutdownOutput()
                    received.set(peer.getInputStream().readBytes().toString(Charsets.ISO_8859_1))
                } } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val proxy = quietProxy(); proxy.start()
            try {
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 8000
                    send(client, "CONNECT 127.0.0.1:${server.localPort} HTTP/1.1\r\nHost: 127.0.0.1:${server.localPort}\r\n\r\n")
                    check(readHead(client).startsWith("HTTP/1.1 200"))
                    check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1) == "greeting")
                    send(client, "browser-can-still-write"); client.shutdownOutput()
                }
                upstream.join(8000); check(!upstream.isAlive && failure.get() == null && received.get() == "browser-can-still-write")
            } finally { proxy.stop() }
        }
    }
    test("concurrent socket cleanup and stop are race-free over repeated restart cycles") {
        val proxy = quietProxy(); val race = Executors.newFixedThreadPool(2)
        try { repeat(12) {
            proxy.start(); val pool = workers(proxy)
            val clients = (1..48).map { Socket("127.0.0.1", proxy.port) }
            waitUntil { socketCount(proxy, "clients") == 48 }
            val start = CountDownLatch(1)
            val close = race.submit { start.await(); clients.forEach { it.close() } }
            val stop = race.submit { start.await(); proxy.stop() }
            start.countDown(); close.get(8, TimeUnit.SECONDS); stop.get(8, TimeUnit.SECONDS)
            check(socketCount(proxy, "clients") == 0 && socketCount(proxy, "sockets") == 0)
            check(pool.awaitTermination(8, TimeUnit.SECONDS))
        } } finally { proxy.stop(); race.shutdownNow() }
    }
    val ca = TestCertificates.ca
    val capturedHistory = mutableListOf<ProxyExchange>()
    fun tlsFixture(inspect: Boolean = true, wrongHost: Boolean = false, untrusted: Boolean = false,
                   abortHandshake: Boolean = false, persistent: Boolean = false) {
        val leafCa = if (untrusted) TestCertificates.otherCa else ca
        val leaf = TestCertificates.leaf(if (wrongHost) "wrong.test" else "localhost", untrusted)
        val password = "fixture".toCharArray()
        val keys = KeyStore.getInstance("JKS").apply {
            load(null, null); setKeyEntry("server", leaf.pair.private, password, arrayOf(leaf.certificate, leafCa.certificate))
        }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val serverContext = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("fixture", ca.certificate) }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        val clientContext = SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }
        val previous = SSLContext.getDefault()
        SSLContext.setDefault(clientContext)
        try {
            (serverContext.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val offered = AtomicReference<List<String>>(); val failure = AtomicReference<Throwable>()
                val upstream = Thread {
                    if (abortHandshake) return@Thread // Browser trust fails before any lazy upstream dial.
                    try { (server.accept() as SSLSocket).use { peer ->
                        peer.soTimeout = 8000
                        peer.sslParameters = peer.sslParameters.apply { applicationProtocols = arrayOf("h2", "http/1.1") }
                        peer.setHandshakeApplicationProtocolSelector { _, protocols ->
                            offered.set(protocols.toList()); check("http/1.1" in protocols); "http/1.1"
                        }
                        peer.startHandshake(); check(peer.applicationProtocol == "http/1.1") { "origin ALPN ${peer.applicationProtocol}" }
                        if (abortHandshake) check(peer.getInputStream().read() == -1)
                        else {
                            check(readHead(peer).startsWith("GET /alpn HTTP/1.1"))
                            send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n${if (persistent) "" else "Connection: close\r\n"}\r\nok")
                            if (persistent) {
                                check(readHead(peer).startsWith("POST /keep-alive HTTP/1.1"))
                                check(peer.getInputStream().readNBytes(4).toString(Charsets.ISO_8859_1) == "body")
                                send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\npost")
                            }
                        }
                    } } catch (error: Throwable) { failure.set(error) }
                }.apply { isDaemon = true; start() }
                lateinit var proxy: LocalProxy
                proxy = LocalProxy(object : LocalProxy.Listener {
                    override fun changed() = Unit
                    override fun waiting(request: InterceptedRequest) {
                        check(proxy.history().none { it.method == "CONNECT" }) // Removed before an inner request can pause.
                        check(proxy.historyBytes() == proxy.history().sumOf { it.retainedBytes() })
                        check(request.continueOriginal())
                    }
                })
                proxy.start(); proxy.setTlsInspection(inspect, if (inspect) ca else null)
                try {
                    Socket("127.0.0.1", proxy.port).use { raw ->
                        raw.soTimeout = 8000
                        val authority = "localhost:${server.localPort}"
                        send(raw, "CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n")
                        val head = readHead(raw)
                        run {
                            check(head.startsWith("HTTP/1.1 200")) { head }
                            waitUntil { proxy.history().singleOrNull()?.status == 200 }
                            val connect = proxy.history().single()
                            check(connect.method == "CONNECT")
                            val generation = proxy.historyGeneration
                            val browserContext = if (abortHandshake) {
                                val rejectTrust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                                    load(null, null); setCertificateEntry("other", TestCertificates.otherCa.certificate)
                                }
                                val rejectManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(rejectTrust) }
                                SSLContext.getInstance("TLS").apply { init(null, rejectManagers.trustManagers, null) }
                            } else clientContext
                            (browserContext.socketFactory.createSocket(raw, "localhost", server.localPort, true) as SSLSocket).use { browser ->
                                browser.soTimeout = 8000
                                browser.sslParameters = browser.sslParameters.apply {
                                    endpointIdentificationAlgorithm = "HTTPS"; applicationProtocols = arrayOf("http/1.1")
                                }
                                if (abortHandshake) check(runCatching { browser.startHandshake() }.isFailure)
                                else {
                                    browser.startHandshake(); check(browser.applicationProtocol == "http/1.1")
                                    check(proxy.historyExchange(connect.id) != null) // TLS alone must not remove CONNECT.
                                    if (persistent) proxy.setIntercept(true)
                                    send(browser, "GET /alpn HTTP/1.1\r\nHost: $authority\r\n\r\n")
                                    if (wrongHost || untrusted) {
                                        val rejected = browser.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                                        check(rejected.startsWith("HTTP/1.1 502")) { rejected }
                                    } else {
                                        check(readHead(browser).startsWith("HTTP/1.1 200"))
                                        check(browser.getInputStream().readNBytes(2).toString(Charsets.ISO_8859_1) == "ok")
                                        if (inspect) {
                                            waitUntil { proxy.history().singleOrNull()?.state == ExchangeState.FORWARDED }
                                            check(proxy.historyExchange(connect.id) == null && proxy.history().single().method == "GET")
                                            check(proxy.historyGeneration == generation + 1)
                                            check(proxy.historyBytes() == proxy.history().sumOf { it.retainedBytes() })
                                        }
                                        if (persistent) {
                                            // Ordinary reuse here; paused reuse has its own regression.
                                            proxy.setIntercept(false)
                                            send(browser, "POST /keep-alive HTTP/1.1\r\nHost: $authority\r\nContent-Length: 4\r\n\r\nbody")
                                            check(readHead(browser).startsWith("HTTP/1.1 200"))
                                            check(browser.getInputStream().readNBytes(4).toString(Charsets.ISO_8859_1) == "post")
                                        }
                                        check(browser.getInputStream().read() == -1)
                                    }
                                }
                            }
                            if (!inspect || abortHandshake) check(proxy.historyExchange(connect.id) != null)
                            if (persistent) check(proxy.historyGeneration == generation + 1) // Removal occurs only once.
                        }
                    }
                    upstream.join(10000); check(!upstream.isAlive)
                    check(offered.get() == if (abortHandshake) null else listOf("http/1.1")) { "Wrong ALPN offer: ${offered.get()}" }
                    if (wrongHost || untrusted) check(failure.get() != null)
                    else check(failure.get() == null) { "TLS fixture failed: ${failure.get()}" }
                    waitUntil { socketCount(proxy, "clients") == 0 }
                    val retained = proxy.history()
                    check(retained.all { HistoryFilter().matches(it) })
                    capturedHistory.addAll(retained)
                    if (!inspect || abortHandshake) {
                        check(retained.single().method == "CONNECT" && retained.single().request.isEmpty())
                        if (abortHandshake) check(retained.single().state == ExchangeState.FAILED)
                    } else if (wrongHost || untrusted) {
                        check(retained.single().method == "GET" && retained.single().state == ExchangeState.FAILED)
                    } else {
                        check(retained.map { it.method } == if (persistent) listOf("POST", "GET") else listOf("GET"))
                        check(retained.all { it.state == ExchangeState.FORWARDED && it.status == 200 })
                        if (persistent) check(retained.first().request.endsWith("\r\n\r\nbody"))
                    }
                    check(proxy.historyBytes() == retained.sumOf { it.retainedBytes() })
                } finally { proxy.stop() }
            }
        } finally { SSLContext.setDefault(previous) }
    }
    test("inspected upstream and browser TLS explicitly negotiate HTTP1 ALPN with strict trust") { tlsFixture() }
    test("inspected TLS rejects a trusted certificate with the wrong hostname before forwarding HTTP") { tlsFixture(wrongHost = true) }
    test("inspected TLS rejects an untrusted certificate before forwarding HTTP") { tlsFixture(untrusted = true) }
    test("uninspected CONNECT leaves browser TLS ALPN offers unchanged") { tlsFixture(inspect = false) }
    test("inspected GET and keep-alive POST replace CONNECT once with accurate ring bytes") { tlsFixture(persistent = true) }
    test("client TLS trust rejection before inner HTTP preserves the CONNECT diagnostic") { tlsFixture(abortHandshake = true) }
    test("default mixed History shows opaque and browser-rejected tunnels alongside decrypted HTTP and upstream TLS failures") {
        val tunnels = capturedHistory.filter { it.method == "CONNECT" }
        check(tunnels.any { it.state == ExchangeState.FAILED })
        check(tunnels.any { it.state == ExchangeState.FORWARDED && it.status == 200 })
        check(capturedHistory.any { it.method == "GET" } && capturedHistory.any { it.method == "POST" })
        check(capturedHistory.all { HistoryFilter().matches(it) })
        val hidden = capturedHistory.filter { HistoryFilter(hideConnect = true).matches(it) }
        check(hidden == capturedHistory.filter { it.method != "CONNECT" })
        check(capturedHistory.all { HistoryFilter().matches(it) })
    }
    test("invalid and undialable CONNECT entries remain available for diagnostics") {
        for (inspect in listOf(false, true)) {
            val proxy = quietProxy(); proxy.start(if (inspect) ca else null)
            proxy.setSocketProtector { false }
            try {
                val cases = if (inspect) listOf("invalid" to 400) else listOf("invalid" to 400, "127.0.0.1:443" to 502)
                for ((target, code) in cases) {
                    Socket("127.0.0.1", proxy.port).use { client ->
                        client.soTimeout = 5000
                        send(client, "CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n")
                        check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 $code"))
                    }
                }
                waitUntil { socketCount(proxy, "clients") == 0 }
                check(proxy.history().map { it.target } == cases.map { it.first }.reversed())
                check(proxy.history().all { it.method == "CONNECT" && it.state == ExchangeState.FAILED })
                check(proxy.history().all { HistoryFilter().matches(it) })
                check(proxy.historyBytes() == proxy.history().sumOf { it.retainedBytes() })
            } finally { proxy.stop() }
        }
    }
    fun row(id: Long, body: ByteArray = ByteArray(0), https: Boolean = false): ProxyExchange {
        val target = "${if (https) "https" else "http"}://example.test/api/$id"
        return ProxyExchange(id, "GET", target, https, "12:34:56", ExchangeState.FORWARDED, 200,
            "GET $target HTTP/1.1\r\nHost: example.test\r\n\r\n", "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n\r\n", body,
            "application/octet-stream", 123)
    }
    fun encode(rows: List<ProxyExchange>): ByteArray = ByteArrayOutputStream().also { ProxySession.write(it, rows) }.toByteArray()
    fun decode(bytes: ByteArray): List<ProxyExchange> = ProxySession.read(bytes.inputStream())
    fun rejects(bytes: ByteArray) { check(runCatching { decode(bytes) }.isFailure) { "Invalid session was accepted" } }
    fun imported(text: String) = SessionImporter.read(text.byteInputStream())
    val importGson = com.google.gson.Gson()
    fun harEntry(path: String = "/api", version: String = "HTTP/2", status: Int = 200,
                 mime: String = "application/json", payload: String = "{\"ok\":true}", base64: Boolean = false): Map<String, Any> = mapOf(
        "startedDateTime" to "2026-12-16T12:00:00Z", "time" to 12.5,
        "request" to mapOf("method" to "POST", "url" to "https://example.test$path", "httpVersion" to version,
            "headers" to listOf(mapOf("name" to "Host", "value" to "example.test"),
                mapOf("name" to "Content-Length", "value" to "999"), mapOf("name" to "X-Test", "value" to "value")),
            "postData" to mapOf("text" to "cG9zdA==", "encoding" to "base64")),
        "response" to mapOf("status" to status, "statusText" to "OK", "httpVersion" to version,
            "headers" to listOf(mapOf("name" to "Content-Type", "value" to mime),
                mapOf("name" to "Content-Encoding", "value" to "gzip")),
            "content" to mapOf("text" to payload, "encoding" to if (base64) "base64" else "", "mimeType" to mime)))
    fun har(vararg entries: Map<String, Any>) = importGson.toJson(mapOf("log" to mapOf("version" to "1.2", "entries" to entries)))
    fun assertWire(rows: List<ProxyExchange>) { rows.forEach {
        val request = PlainHttpRequest.parse(it.request.toByteArray(Charsets.ISO_8859_1), if (it.isHttps) "https" else "http")
        check(request != null && request.target == it.target && request.method == it.method && request.version == "HTTP/1.1")
        check(it.responseBody.size <= PlainHttpRequest.MAX_BODY)
    } }
    test("multi-format importer delegates native v1 metadata bytes optional tails and validation unchanged") {
        val bytes = encode(listOf(row(2, byteArrayOf(0, -1, 10)), row(1)))
        val restored = SessionImporter.read(bytes.inputStream())
        check(restored.map { it.target } == decode(bytes).map { it.target })
        check(restored.first().responseBody.contentEquals(byteArrayOf(0, -1, 10)))
        val old = bytes.toString(Charsets.UTF_8).replace(Regex(",\"protocol\":\"HTTP/1.1\",\"streamLog\":\"\""), "")
        check(imported(old).all { it.protocol == "HTTP/1.1" && it.streamLog.isEmpty() })
        check(imported(" ".repeat(70_000) + old).size == 2)
        check(imported(old.replaceFirst("{", "{" + " ".repeat(70_000))).size == 2)
        check(runCatching { imported(old.replace("\"version\":1", "\"version\":2")) }.isFailure)
    }
    test("HAR 1.2 reconstructs HTTP1 wire binary bodies and independent HTTP2 SSE gRPC WebSocket labels") {
        val binary = java.util.Base64.getEncoder().encodeToString(byteArrayOf(0, -1, 13, 10))
        val rows = imported(har(harEntry("/first", payload = binary, base64 = true),
            harEntry("/events", mime = "text/event-stream; charset=utf-8"),
            harEntry("/grpc", mime = "application/grpc+proto"), harEntry("/ws", status = 101),
            harEntry("/messages", version = "HTTP/1.1") + ("_webSocketMessages" to emptyList<String>()),
            harEntry("/plain", version = "HTTP/1.0")))
        check(rows.map { it.protocol } == listOf("HTTP/1.1", "WebSocket", "WebSocket", "gRPC", "SSE", "HTTP/2"))
        check(rows.last().responseBody.contentEquals(byteArrayOf(0, -1, 13, 10)))
        check(rows.all { it.request.endsWith("\r\n\r\npost") && "Content-Length: 4\r\n" in it.request && it.elapsedMs == 12L })
        check(rows.all { "Content-Encoding" !in it.responseHeaders })
        check(rows.last().target.endsWith("/first") && rows.first().target.endsWith("/plain"))
        assertWire(rows)
    }
    test("HAR sniffing streams log beyond peek and ignores bounded exporter metadata") {
        val json = "{\"creator\":\"" + "x".repeat(70_000) + "\",\"log\":" + har(harEntry()).substringAfter("\"log\":").dropLast(1) + "}"
        val bytes = json.toByteArray()
        var closed = false
        val source = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 137))
            override fun close() { closed = true; super.close() }
        }
        check(SessionImporter.read(source).size == 1 && closed)
    }
    fun burp(base64: Boolean): String {
        val request = "POST /burp?q=1 HTTP/1.0\r\nHost: example.test\r\nContent-Length: 4\r\n\r\npost"
        val response = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\n\r\nbody"
        fun wire(value: String) = if (base64) java.util.Base64.getEncoder().encodeToString(value.toByteArray(Charsets.ISO_8859_1))
            else value.replace("\r", "&#13;").replace("\n", "&#10;")
        return "<?xml version=\"1.0\"?><items><item><url>https://example.test/burp?q=1</url><time>12:00</time>" +
            "<request base64=\"$base64\">${wire(request)}</request><response base64=\"$base64\">${wire(response)}</response></item></items>"
    }
    test("Burp Save-items Base64 and plain XML reconstruct canonical requests responses and binary bytes") {
        for (base64 in listOf(true, false)) {
            val rows = imported(burp(base64)); assertWire(rows)
            val row = rows.single()
            check(row.target == "https://example.test/burp?q=1" && row.request.endsWith("post") && row.time == "12:00")
            check(row.responseBody.toString(Charsets.UTF_8) == "body" && row.status == 200)
        }
        val binary = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n".toByteArray() + byteArrayOf(0, -1)
        val xml = burp(true).replace(Regex("<response.*?</response>"),
            "<response base64=\"true\">${java.util.Base64.getEncoder().encodeToString(binary)}</response>")
        check(imported(xml).single().responseBody.contentEquals(byteArrayOf(0, -1)))
        val h2Request = java.util.Base64.getEncoder().encodeToString("GET /h2 HTTP/2\r\nHost: example.test\r\n\r\n".toByteArray())
        val h2Xml = burp(true).replace(Regex("<request.*?</request>"), "<request base64=\"true\">$h2Request</request>")
        val h2 = imported(h2Xml).single()
        check(h2.protocol == "HTTP/2"); assertWire(listOf(h2))
    }
    test("Burp XML rejects DTD entities expansion external references and declarations beyond the peek") {
        val xml = burp(false).substringAfter("?>")
        for (declaration in listOf("<!DOCTYPE items SYSTEM \"file:///definitely-not-readable\">",
            "<!DOCTYPE items [<!ENTITY xxe SYSTEM \"http://127.0.0.1:1/xxe\">]>",
            "<!DOCTYPE items [<!ENTITY a \"expanded\">]>", "<!ENTITY xxe SYSTEM \"file:///etc/passwd\">")) {
            for (padding in listOf("", "<!--" + "x".repeat(70_000) + "-->")) {
                check(runCatching { imported("<?xml version=\"1.0\"?>$padding$declaration$xml") }.isFailure)
            }
        }
        for (bad in listOf(burp(true).replace("base64=\"true\"", "base64=\"maybe\""),
            burp(true).replace("<items>", "<other>"), burp(false) + "<items/>",
            burp(true).replace("</items>", ""))) check(runCatching { imported(bad) }.isFailure)
    }
    test("portable SAX lexical handler rejects late DTD even when every secure feature URI is unsupported") {
        val key = "javax.xml.parsers.SAXParserFactory"
        val previous = System.getProperty(key)
        System.setProperty(key, PortableImportSaxFactory::class.java.name)
        try {
            check(imported(burp(true)).size == 1)
            val lateDtd = "<?xml version=\"1.0\"?>" + " ".repeat(70_000) +
                "<!DOCTYPE items [<!ENTITY xxe SYSTEM \"http://127.0.0.1:1/no-request\">]>" + burp(false).substringAfter("?>")
            val failure = runCatching { imported(lateDtd) }.exceptionOrNull()
            check(failure != null && generateSequence(failure) { it.cause }.any { it.message?.contains("DOCTYPE forbidden") == true })
        } finally { if (previous == null) System.clearProperty(key) else System.setProperty(key, previous) }
    }
    fun collection(item: Any, version: String = "2.1.0") = importGson.toJson(mapOf("item" to item,
        "info" to mapOf("name" to "fixture", "schema" to "https://schema.getpostman.com/json/collection/v$version/collection.json")))
    val postmanRequest = mapOf("method" to "POST", "url" to mapOf("raw" to "https://example.test/postman"),
        "header" to listOf(mapOf("key" to "X-Fixture", "value" to "yes"), mapOf("key" to "X-Skip", "value" to "ignored", "disabled" to true)),
        "body" to mapOf("mode" to "raw", "raw" to "{\"key\":\"value\"}"))
    test("Postman v2.0 v2.1 recursively imports folders requests and saved response examples without sending") {
        for (version in listOf("2.0.0", "2.1.0")) {
            val example = mapOf("code" to 200, "status" to "OK", "body" to "data: fixture\n\n",
                "header" to listOf(mapOf("key" to "Content-Type", "value" to "text/event-stream")))
            val items = listOf(mapOf("item" to listOf(mapOf("request" to postmanRequest, "response" to listOf(example, example)))),
                mapOf("request" to "http://example.test/get"))
            val rows = imported(collection(items, version)); assertWire(rows)
            check(rows.size == 3 && rows.first().status == 0 && rows.first().state == ExchangeState.CAPTURED)
            check(rows.drop(1).all { it.protocol == "SSE" && "X-Fixture: yes" in it.request && "X-Skip" !in it.request })
        }
    }
    test("Postman structured URLs form bodies and maximum folder depth are bounded") {
        val request = mapOf("method" to "POST", "url" to mapOf("protocol" to "http", "host" to listOf("example", "test"),
            "path" to listOf("form"), "query" to listOf(mapOf("key" to "q", "value" to "a b"))),
            "body" to mapOf("mode" to "urlencoded", "urlencoded" to listOf(mapOf("key" to "x", "value" to "a+b"))))
        val row = imported(collection(listOf(mapOf("request" to request)))).single()
        check(row.target == "http://example.test/form?q=a+b" && row.request.endsWith("x=a%2Bb"))
        assertWire(listOf(row))
        var items: Any = listOf(mapOf("request" to postmanRequest))
        repeat(23) { items = listOf(mapOf("item" to items)) }
        check(imported(collection(items)).size == 1)
        items = listOf(mapOf("item" to items))
        check(runCatching { imported(collection(items)) }.isFailure)
        check(runCatching { imported(collection(listOf(mapOf("request" to (postmanRequest +
            ("body" to mapOf("mode" to "file", "file" to mapOf("src" to "/etc/passwd")))))))) }.isFailure)
    }
    test("Postman text multipart and GraphQL bodies reconstruct bounded offline request entities") {
        val multipart = postmanRequest + ("body" to mapOf("mode" to "formdata", "formdata" to listOf(
            mapOf("key" to "field", "type" to "text", "value" to "hello π"))))
        val form = imported(collection(listOf(mapOf("request" to multipart)))).single()
        assertWire(listOf(form))
        check("multipart/form-data; boundary=t4xsuite-import-boundary" in form.request)
        check("name=\"field\"" in form.request && "hello π" in form.request.toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8))
        val graphql = postmanRequest + ("body" to mapOf("mode" to "graphql", "graphql" to
            mapOf("query" to "query Fixture { item(id: 1) { name } }", "variables" to "{\"id\":1}")))
        val graph = imported(collection(listOf(mapOf("request" to graphql)))).single()
        check("Content-Type: application/json" in graph.request && "\"variables\":{\"id\":1}" in graph.request)
        assertWire(listOf(graph))
        val file = postmanRequest + ("body" to mapOf("mode" to "formdata", "formdata" to listOf(
            mapOf("key" to "file", "type" to "file", "src" to "/etc/passwd"))))
        check(runCatching { imported(collection(listOf(mapOf("request" to file)))) }.isFailure)
    }
    test("raw HTTP single and separator-delimited request response blocks preserve bodies and valid HTTP1 syntax") {
        val first = "GET /one HTTP/1.0\r\nHost: example.test\r\n\r\nHTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 3\r\n\r\none"
        val second = "POST https://example.test/two HTTP/1.1\r\nHost: example.test\r\nContent-Length: 4\r\n\r\npost"
        for (separator in listOf("===", "---")) {
            // A separator starts on its own line; this response has no declared framing tail.
            val rows = imported(first + "\n$separator\n" + second)
            assertWire(rows)
            check(rows.map { it.target } == listOf("https://example.test/two", "http://example.test/one"))
            check(rows.first().request.endsWith("post") && rows.last().responseBody.toString(Charsets.UTF_8) == "one")
        }
        assertWire(imported("GET /lf HTTP/1.1\nHost: example.test\n\n"))
        check(imported(second).single().request.endsWith("post"))
        val embeddedSeparator = "POST /literal HTTP/1.1\r\nHost: example.test\r\nContent-Length: 4\r\n\r\n---\n"
        check(imported(embeddedSeparator).single().request.endsWith("---\n"))
        val responseSeparator = "GET /literal HTTP/1.1\r\nHost: example.test\r\n\r\n" +
            "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\n===\n"
        check(imported(responseSeparator).single().responseBody.toString(Charsets.UTF_8) == "===\n")
    }
    test("raw and Burp chunked HTTP bodies dechunk safely with exact canonical lengths and no promoted trailers") {
        val request = "POST /chunked HTTP/1.1\r\nHost: example.test\r\nTransfer-Encoding: chunked\r\n\r\n" +
            "4;fixture=yes\r\n---\n\r\n0\r\nX-Trailer: ignored\r\n\r\n"
        val response = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Type: text/plain\r\n\r\n" +
            "4\r\n===\n\r\n0\r\n\r\n"
        val row = imported(request + response).single()
        assertWire(listOf(row))
        check(row.request.endsWith("---\n") && row.responseBody.toString(Charsets.UTF_8) == "===\n")
        check("Transfer-Encoding" !in row.request + row.responseHeaders && "X-Trailer" !in row.request)
        val xml = burp(true).replace(Regex("<request.*?</request>"),
            "<request base64=\"true\">${java.util.Base64.getEncoder().encodeToString(request.toByteArray())}</request>")
            .replace(Regex("<response.*?</response>"),
                "<response base64=\"true\">${java.util.Base64.getEncoder().encodeToString(response.toByteArray())}</response>")
        check(imported(xml).single().responseBody.contentEquals(row.responseBody))
        for (bad in listOf(request.replace("4;fixture=yes", "z"), request.dropLast(3),
            request.replace("Transfer-Encoding: chunked", "Transfer-Encoding: chunked\r\nContent-Length: 4"),
            request.replace("4;fixture=yes", "100001"))) check(runCatching { imported(bad) }.isFailure)
    }
    test("malformed multi-format imports roll back History generation bytes and previously stored records") {
        val proxy = quietProxy()
        try {
            proxy.restoreHistory(listOf(row(1, "keep".toByteArray())), proxy.historyGeneration)
            val generation = proxy.historyGeneration; val before = proxy.history(); val bytes = proxy.historyBytes()
            for ((index, bad) in listOf(har(harEntry()).dropLast(2), har(harEntry()) + "{}", "{\"log\":{\"entries\":[]}}",
                har(harEntry()).replace("X-Test", "X-Test\\r\\nInjected"), har(harEntry()).replace("cG9zdA", "????"),
                collection(listOf(mapOf("request" to (postmanRequest + ("url" to "https://{{host}}/"))))),
                "GET /bad HTTP/1.1\r\nHost: example.test\r\nContent-Length: 5\r\n\r\nx", burp(true).dropLast(3),
                har(harEntry()).replace("POST", "connect")).withIndex()) {
                check(runCatching { proxy.restoreHistory(imported(bad), generation) }.isFailure) { "Accepted malformed fixture $index" }
                check(proxy.historyGeneration == generation && proxy.historyBytes() == bytes && proxy.history() == before)
            }
        } finally { proxy.stop(); proxy.clearHistory() }
    }
    test("multi-format import rejects oversize bodies tokens structure record counts and invalid UTF8") {
        for (bad in listOf(har(harEntry(payload = "x".repeat(PlainHttpRequest.MAX_BODY + 1))),
            har(harEntry(payload = "!", base64 = true)),
            "{\"unknown\":\"" + "x".repeat(1_500_000) + "\"}",
            "{\"unknown\":" + "[".repeat(26) + "0" + "]".repeat(26) + "}")) {
            check(runCatching { imported(bad) }.isFailure)
        }
        val entry = importGson.toJson(harEntry(payload = ""))
        val tooMany = "{\"log\":{\"version\":\"1.2\",\"entries\":[" + (0..10_000).joinToString(",") { entry } + "]}}"
        check(runCatching { imported(tooMany) }.isFailure)
        val invalidUtf8 = har(harEntry()).toByteArray() + byteArrayOf(-1)
        check(runCatching { SessionImporter.read(invalidUtf8.inputStream()) }.isFailure)
    }
    test("streaming HAR trims oldest entries at 48 MiB without retaining the file or all bodies") {
        val file = java.io.File.createTempFile("har-budget-", ".har", java.io.File("build"))
        try {
            file.bufferedWriter().use { writer ->
                writer.write("{\"log\":{\"version\":\"1.2\",\"entries\":[")
                val payload = "x".repeat(PlainHttpRequest.MAX_BODY)
                repeat(55) { if (it > 0) writer.write(","); writer.write(importGson.toJson(harEntry("/$it", payload = payload))) }
                writer.write("]}}")
            }
            val rows = file.inputStream().use { SessionImporter.read(it) }
            check(rows.size in 1..54 && rows.first().target.endsWith("/54"))
            check(rows.sumOf { it.retainedBytes() } <= ExchangeHistory.MAX_BYTES)
            check(rows.zipWithNext().all { (new, old) -> new.id > old.id })
        } finally { file.delete() }
    }
    test("Postman saved examples stream individually beyond the per-entry JSON staging budget") {
        val file = java.io.File.createTempFile("postman-stream-", ".json", java.io.File("build"))
        try {
            file.bufferedWriter().use { writer ->
                writer.write("{\"info\":{\"schema\":\"https://schema.getpostman.com/json/collection/v2.1.0/collection.json\"},\"item\":[{\"request\":")
                writer.write(importGson.toJson(postmanRequest)); writer.write(",\"response\":[")
                val payload = "x".repeat(PlainHttpRequest.MAX_BODY)
                repeat(10) {
                    if (it > 0) writer.write(",")
                    writer.write(importGson.toJson(mapOf("code" to 200, "status" to "OK", "body" to payload)))
                }
                writer.write("]}]}")
            }
            val rows = file.inputStream().use { SessionImporter.read(it) }
            check(rows.size == 10 && rows.all { it.responseBody.size == PlainHttpRequest.MAX_BODY })
            assertWire(rows)
        } finally { file.delete() }
    }
    test("multi-format byte cap and cancellation close the input without committing History") {
        var closed = false; var supplied = 0L
        val prefix = har().toByteArray()
        val endless = object : java.io.InputStream() {
            override fun read(): Int { supplied++; return if (supplied <= prefix.size) prefix[(supplied - 1).toInt()].toInt() else 32 }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                repeat(len) { b[off + it] = read().toByte() }; return len
            }
            override fun close() { closed = true }
        }
        check(runCatching { SessionImporter.read(endless) }.isFailure && closed && supplied == 100_663_297L)
        closed = false
        val source = object : java.io.ByteArrayInputStream(har(harEntry()).toByteArray()) {
            override fun close() { closed = true; super.close() }
        }
        Thread.currentThread().interrupt()
        try { check(runCatching { SessionImporter.read(source) }.isFailure && closed) }
        finally { Thread.interrupted() }
    }
    test("version-1 export materializes records lazily and caps each response body at 1 MiB") {
        val output = ByteArrayOutputStream()
        val order = mutableListOf<Long>()
        ProxySession.write(output, listOf(row(2), row(1))) { metadata ->
            if (order.isNotEmpty()) check(output.size() > 0)
            order += metadata.id
            metadata.copy(responseBody = ByteArray(PlainHttpRequest.MAX_BODY + 8192) { metadata.id.toByte() })
        }
        check(order == listOf(1L, 2L))
        val restored = decode(output.toByteArray())
        check(restored.size == 2 && restored.all { it.responseBody.size == PlainHttpRequest.MAX_BODY })
        check(restored[0].responseBody.all { it == 2.toByte() } && restored[1].responseBody.all { it == 1.toByte() })
    }
    test("session export preserves retained opaque and browser-rejected CONNECT alongside decrypted HTTP and upstream TLS failures") {
        val proxy = quietProxy()
        try {
            check(proxy.restoreHistory(capturedHistory, proxy.historyGeneration) == capturedHistory.size)
            val retained = proxy.history().map(proxy::materialize)
            val saved = encode(retained)
            val loaded = decode(saved)
            check(saved.toString(Charsets.UTF_8).contains("\"version\":1"))
            check(loaded.size == retained.size)
            for ((before, after) in retained.zip(loaded)) {
                check(after.copy(id = before.id, responseBody = before.responseBody) == before)
                check(after.responseBody.contentEquals(before.responseBody))
            }
            check(loaded.any { it.method == "CONNECT" && it.state == ExchangeState.FAILED })
            check(loaded.any { it.method == "CONNECT" && it.state == ExchangeState.FORWARDED && it.status == 200 })
            check(loaded.any { it.method == "GET" } && loaded.any { it.method == "POST" })
            check(loaded.filter { it.method == "CONNECT" }.all { it.request.isEmpty() })
        } finally { proxy.stop() }
    }
    test("tiny exchanges pass the old 500 cap and the oldest evicts only at 10000") {
        val store = ExchangeHistory()
        repeat(10_050) { store.add(row(it.toLong())) }
        val all = store.snapshot()
        check(all.size == 10_000 && all.first().id == 10_049L && all.last().id == 50L)
        check(store.retainedBytes == all.sumOf { it.retainedBytes() } && store.retainedBytes < ExchangeHistory.MAX_BYTES)
    }
    test("48 MiB ring accounts for full UTF16 requests headers metadata and byte bodies") {
        val store = ExchangeHistory()
        repeat(80) {
            store.add(row(it.toLong(), ByteArray(1024 * 1024)).copy(request = "x".repeat(256 * 1024)))
            check(store.retainedBytes <= 48L * 1024 * 1024)
        }
        val all = store.snapshot()
        check(all.size in 25..32 && all.first().id == 79L && all.last().id > 0)
        check(store.retainedBytes == all.sumOf { it.retainedBytes() })
    }
    test("mutable live captures do not change retained snapshots until an accounted update") {
        val store = ExchangeHistory(); val live = row(1)
        store.add(live); val before = store.retainedBytes
        live.request = live.request + "x".repeat(5000); live.responseBody = ByteArray(1024 * 1024)
        live.responseHeaders += "X-Note: " + "h".repeat(3000)
        check(store.retainedBytes == before && store.find(1)!!.responseBody.isEmpty())
        store.update(live)
        check(store.retainedBytes == live.retainedBytes() && store.find(1)!!.request == live.request)
    }
    test("ID removal subtracts the retained snapshot once and preserves other append-only spool offsets") {
        val directory = java.nio.file.Files.createTempDirectory(java.io.File("build").toPath(), "history-remove-").toFile()
        val spool = HistoryBodySpool(directory)
        try {
            val refs = listOf("before", "removed", "after").map { spool.append(it.toByteArray()).get(5, TimeUnit.SECONDS) }
            val store = ExchangeHistory()
            val rows = refs.mapIndexed { index, ref -> row(index.toLong()).copy(responseBodySpool = ref) }
            rows.forEach(store::add)
            check(spool.search("removed", refs).contentEquals(intArrayOf(1)))
            val before = store.retainedBytes
            val removedBytes = rows[1].retainedBytes()
            rows[1].request += "unpublished".repeat(1000)
            val workers = Executors.newFixedThreadPool(2)
            try {
                val start = CountDownLatch(1)
                val removals = (1..2).map { workers.submit<Boolean> { start.await(); store.removeById(1) } }
                start.countDown()
                check(removals.count { it.get(5, TimeUnit.SECONDS) } == 1)
            } finally { workers.shutdownNow() }
            check(store.retainedBytes == before - removedBytes && !store.removeById(999))
            store.update(rows[1]) // Late tunnel completion must never resurrect the entry.
            check(store.snapshot().map { it.id } == listOf(2L, 0L))
            check(store.retainedBytes == store.snapshot().sumOf { it.retainedBytes() })
            val remainingRefs = store.snapshot().mapNotNull { it.responseBodySpool }
            check(spool.search("removed", remainingRefs).isEmpty())
            check(spool.search("before", remainingRefs).contentEquals(intArrayOf(1)))
            check(spool.search("after", remainingRefs).contentEquals(intArrayOf(0)))
            for (index in listOf(0, 2)) {
                check(store.find(index.toLong())!!.responseBodySpool == refs[index])
                check(spool.read(refs[index]).toString(Charsets.UTF_8) == if (index == 0) "before" else "after")
            }
            check(spool.append("next".toByteArray()).get(5, TimeUnit.SECONDS).offset == refs.last().offset + refs.last().length)
            check(store.removeById(0) && store.removeById(2) && store.retainedBytes == 0L)
        } finally { spool.close(); directory.listFiles()?.forEach { it.delete() }; directory.delete() }
    }
    test("History body search scans full retained prefixes across viewer chunk boundaries") {
        val directory = java.nio.file.Files.createTempDirectory("history-search-pages-").toFile()
        val spool = HistoryBodySpool(directory)
        try {
            val body = ByteArray(1_200_000) { 'a'.code.toByte() }
            val needle = "NeedleAcrossPages".toByteArray()
            needle.copyInto(body, 1_100_000)
            val utf8Needle = "café".toByteArray(Charsets.UTF_8)
            utf8Needle.copyInto(body, 65_534)
            val ref = spool.append(body).get(5, TimeUnit.SECONDS)
            check(spool.search("needleacrosspages", listOf(ref)).contentEquals(intArrayOf(0)))
            check(spool.search("café", listOf(ref)).contentEquals(intArrayOf(0)))
            check(spool.search("missing", listOf(ref)).isEmpty())
        } finally { spool.close(); directory.listFiles()?.forEach { it.delete() }; directory.delete() }
    }
    test("growth evicts oldest entries without reordering updated entries or exceeding bytes") {
        val store = ExchangeHistory(); val live = (1L..80L).map { row(it) }
        live.forEach { store.add(it) }
        for (capture in live.asReversed()) {
            capture.responseBody = ByteArray(1024 * 1024)
            store.update(capture)
            check(store.retainedBytes <= ExchangeHistory.MAX_BYTES)
        }
        val all = store.snapshot()
        check(all.size in 40..47 && all.map { it.id } == all.map { it.id }.sortedDescending())
        check(store.retainedBytes == all.sumOf { it.retainedBytes() })
    }
    test("clear eviction oversize records and late updates never resurrect retained payloads") {
        val store = ExchangeHistory(); val live = row(1)
        store.add(live); store.clear(); store.update(live)
        check(store.snapshot().isEmpty() && store.retainedBytes == 0L)
        store.add(row(2).copy(request = "x".repeat((ExchangeHistory.MAX_BYTES / 2).toInt())))
        check(store.snapshot().isEmpty() && store.retainedBytes == 0L)
        store.update(live); check(store.snapshot().isEmpty())
    }
    test("session round trips all metadata Latin1 requests and every response byte without loss") {
        val requestBody = (1..255).map { it.toByte() }.toByteArray().toString(Charsets.ISO_8859_1)
        val source = row(123, ByteArray(256) { it.toByte() }, https = true).let {
            it.copy(method = "POST", request = "POST ${it.target} HTTP/1.1\r\nHost: example.test\r\nContent-Length: 255\r\nCookie: secret=value\r\n\r\n$requestBody",
                responseHeaders = "HTTP/1.1 418 Teapot\r\nSet-Cookie: a=b\r\nX-Bytes: \u00ff\u0080\r\n\r\n", status = 418, elapsedMs = 987654321L)
        }
        val saved = encode(listOf(source))
        check(!saved.toString(Charsets.UTF_8).contains("Cookie: secret=value")) // Encoded, not redacted/encrypted.
        val result = decode(saved).single()
        check(result.copy(id = source.id, responseBody = source.responseBody) == source)
        check(result.responseBody.contentEquals(source.responseBody) && result.request == source.request)
        check(PlainHttpRequest.parse(result.request.toByteArray(Charsets.ISO_8859_1), "https") != null)
        check(HttpMessageEditor.request(result.request, repeaterScheme = "https").contains("POST https://example.test/"))
    }
    test("session export preserves negotiated protocol and stream log and still reads older tails") {
        val source = row(321).copy(protocol = "HTTP/2", streamLog = "[SSE] event data=live\n")
        val saved = encode(listOf(source))
        val loaded = decode(saved).single()
        check(loaded.protocol == "HTTP/2" && loaded.streamLog == "[SSE] event data=live\n")
        check(loaded.copy(id = source.id, responseBody = source.responseBody) == source)
        // Sessions written before these optional fields end after responseMime must stay readable.
        val text = saved.toString(Charsets.UTF_8)
        val cut = text.indexOf(",\"protocol\":")
        check(cut > 0) { "protocol field missing: $text" }
        val legacy = text.removeRange(cut, text.indexOf('}', cut))
        val old = decode(legacy.toByteArray()).single()
        check(old.protocol == "HTTP/1.1" && old.streamLog.isEmpty()) { "legacy ${old.protocol} / ${old.streamLog}" }
        // The writer never emits a value its own reader would reject.
        val normalized = decode(encode(listOf(row(322).copy(protocol = "",
            streamLog = "x".repeat(MAX_SESSION_STREAM_LOG + 512))))).single()
        check(normalized.protocol == "HTTP/1.1") { "normalized protocol ${normalized.protocol}" }
        check(normalized.streamLog.length == MAX_SESSION_STREAM_LOG) { "log ${normalized.streamLog.length}" }
        // Raw sessions with an empty label or an oversized log still fail closed. Gson escapes
        // characters such as '=', so rebuild the tail instead of matching encoded text.
        val tail = text.lastIndexOf("\"protocol\":")
        check(tail > 0) { "protocol field missing" }
        val emptyLabel = text.substring(0, tail) + "\"protocol\":\"\",\"streamLog\":\"\"}"
        rejects(emptyLabel.toByteArray())
        val hugeLog = text.substring(0, tail) +
            "\"protocol\":\"HTTP/2\",\"streamLog\":\"${"x".repeat(MAX_SESSION_STREAM_LOG + 64)}\"}"
        rejects(hugeLog.toByteArray())
    }
    test("protocol and stream log strings are part of the retained byte estimate") {
        val base = row(9)
        val extra = base.copy(protocol = "WebSocket", streamLog = "x".repeat(1024))
        check(extra.retainedBytes() - base.retainedBytes() == 2L * ("WebSocket".length - "HTTP/1.1".length + 1024))
    }
    test("session ordering CONNECT failures empty captures and paused state restore without pending waits") {
        val original = listOf(row(3).copy(state = ExchangeState.PAUSED), row(2).copy(status = 0, state = ExchangeState.FAILED),
            ProxyExchange(1, "CONNECT", "example.test:443", true, "01:02:03", ExchangeState.CONNECTED))
        val loaded = decode(encode(original))
        check(loaded.map { it.target } == original.map { it.target })
        check(loaded.first().state == ExchangeState.CAPTURED && loaded[1].status == 0 && loaded.last().request.isEmpty())
        check(decode(encode(emptyList())).isEmpty())
    }
    test("LocalProxy session replacement uses fresh IDs and generation guards preserve later clears") {
        val proxy = quietProxy()
        val items = (1L..1200L).map { row(it) }.asReversed()
        check(proxy.restoreHistory(items, proxy.historyGeneration) == 1200)
        val firstIds = proxy.history().map { it.id }.toSet()
        check(firstIds.size == items.size && firstIds.all { it > 0 })
        check(proxy.history().map { it.target } == items.map { it.target })
        check(proxy.restoreHistory(items, proxy.historyGeneration) == 1200)
        check(proxy.history().none { it.id in firstIds })
        check(proxy.history().map { it.id }.toSet().size == items.size && proxy.history().all { it.id > 0 })
        val oldGeneration = proxy.historyGeneration; proxy.clearHistory()
        check(proxy.restoreHistory(items, oldGeneration) == null && proxy.historyBytes() == 0L)
        check(proxy.history().isEmpty() && proxy.pending().isEmpty() && proxy.pendingResponses().isEmpty())
    }
    test("real HTTP capture growth publishes accounted response bytes beyond 500 restored records") {
        val proxy = quietProxy(); proxy.start()
        try {
            proxy.restoreHistory((1L..600L).map { row(it) }.asReversed(), proxy.historyGeneration)
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val payload = ByteArray(PlainHttpRequest.MAX_BODY) { (it % 251).toByte() }
                val worker = Executors.newSingleThreadExecutor()
                try {
                    val response = worker.submit {
                        server.accept().use { peer ->
                            peer.soTimeout = 5000; readHead(peer)
                            send(peer, "HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nContent-Type: application/octet-stream\r\n\r\n")
                            peer.getOutputStream().write(payload)
                        }
                    }
                    Socket("127.0.0.1", proxy.port).use { peer ->
                        peer.soTimeout = 5000
                        send(peer, "GET http://localhost:${server.localPort}/large HTTP/1.1\r\nHost: localhost:${server.localPort}\r\n\r\n")
                        readHead(peer)
                        check(peer.getInputStream().readBytes().contentEquals(payload))
                    }
                    response.get(8, TimeUnit.SECONDS)
                    waitUntil { proxy.history().first().responseBody.size == payload.size }
                    val retained = proxy.history()
                    check(retained.size == 601 && retained.first().responseBody.contentEquals(payload))
                    check(proxy.historyBytes() == retained.sumOf { it.retainedBytes() })
                } finally { worker.shutdownNow() }
            }
        } finally { proxy.stop() }
    }
    test("clearing during an actual pending response cannot reinsert the late completed capture") {
        val proxy = LocalProxy(object : LocalProxy.Listener {
            override fun changed() = Unit
            override fun waiting(request: InterceptedRequest) = Unit
            override fun waiting(response: InterceptedResponse) = Unit
        })
        proxy.start(); proxy.setInterceptResponses(true)
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val worker = Executors.newSingleThreadExecutor()
                try {
                    val response = worker.submit {
                        server.accept().use { peer ->
                            peer.soTimeout = 5000; readHead(peer)
                            send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello")
                        }
                    }
                    Socket("127.0.0.1", proxy.port).use { peer ->
                        peer.soTimeout = 5000
                        send(peer, "GET http://localhost:${server.localPort}/pending HTTP/1.1\r\nHost: localhost:${server.localPort}\r\n\r\n")
                        waitUntil { proxy.pendingResponses().size == 1 }
                        waitUntil { proxy.history().firstOrNull()?.responseBody?.size == 5 }
                        check(proxy.historyBytes() == proxy.history().sumOf { it.retainedBytes() })
                        proxy.clearHistory(); proxy.setInterceptResponses(false)
                        readHead(peer); check(peer.getInputStream().readBytes().toString(Charsets.ISO_8859_1) == "hello")
                        waitUntil { socketCount(proxy, "clients") == 0 }
                        check(proxy.history().isEmpty() && proxy.historyBytes() == 0L)
                    }
                    response.get(8, TimeUnit.SECONDS)
                } finally { worker.shutdownNow() }
            }
        } finally { proxy.stop() }
    }
    test("restored sessions honor existing filters and newest first 100 item page boundaries") {
        val items = (1L..350L).map { row(it).copy(target = "http://example.test/${if (it % 2L == 0L) "asset.png" else "api/$it"}", request = "") }.asReversed()
        val loaded = decode(encode(items))
        val filtered = loaded.filter { HistoryFilter(hideImages = true).matches(it.method, it.target) }
        check(loaded.size == 350 && filtered.size == 175)
        check(filtered.take(100).size == 100 && filtered.take(200).size == 175)
        check(filtered.first().target.endsWith("349") && filtered.last().target.endsWith("1"))
    }
    test("malformed sessions unsupported schema duplicates unknown fields and trailing data fail closed") {
        val json = encode(listOf(row(1))).toString(Charsets.UTF_8)
        for (bad in listOf("", "{}", json.dropLast(5), json + "{}", json.replace("\"version\":1", "\"version\":2"),
            json.replace("t4xsuite-session", "other-format"), json.replace("\"status\":200", "\"status\":200,\"status\":201"),
            json.replace("\"elapsedMs\":123", "\"extra\":{},\"elapsedMs\":123"),
            json.replace("\"status\":200", "\"status\":-1"), json.replace("\"elapsedMs\":123", "\"elapsedMs\":-1"))) rejects(bad.toByteArray())
        rejects(byteArrayOf(0xc3.toByte(), 0x28))
    }
    test("corrupt Base64 invalid replay targets methods schemes and body framing are rejected") {
        val json = encode(listOf(row(1, byteArrayOf(1, 2, 3)))).toString(Charsets.UTF_8)
        for (bad in listOf(json.replace("\"responseBodyBase64\":\"AQID\"", "\"responseBodyBase64\":\"!???\""),
            json.replace("\"responseBodyBase64\":\"AQID\"", "\"responseBodyBase64\":\"AQI\""),
            json.replace("\"isHttps\":false", "\"isHttps\":true"), json.replace("\"method\":\"GET\"", "\"method\":\"POST\""),
            json.replace("\"target\":\"http://example.test/api/1\"", "\"target\":\"http://other.test/\""))) rejects(bad.toByteArray())
        rejects(encode(listOf(row(1).copy(request = "GET http://example.test/ HTTP/1.1\r\nHost: other.test\r\n\r\n"))))
        rejects(encode(listOf(row(1).copy(method = "CONNECT"))))
    }
    test("individual payload and Gson token limits reject oversized values before unbounded allocation") {
        val oversized = java.util.Base64.getEncoder().encodeToString(ByteArray(PlainHttpRequest.MAX_BODY + 1))
        rejects(encode(listOf(row(1))).toString(Charsets.UTF_8)
            .replace("\"responseBodyBase64\":\"\"", "\"responseBodyBase64\":\"$oversized\"").toByteArray())
        rejects(encode(listOf(row(1).copy(time = "t".repeat(129)))))
        rejects(encode(listOf(row(1).copy(responseHeaders = "h".repeat(PlainHttpRequest.MAX_HEAD + 1025)))))
        rejects(("{\"format\":\"" + "x".repeat(1500 * 1024) + "\"}").toByteArray())
    }
    test("session entry limit and total byte limit reject safely and close their source") {
        rejects(encode((1L..10_001L).map { row(it) }))
        var closed = false
        val endless = object : java.io.InputStream() {
            override fun read() = 32
            override fun read(b: ByteArray, off: Int, len: Int): Int { java.util.Arrays.fill(b, off, off + len, 32.toByte()); return len }
            override fun close() { closed = true }
        }
        check(runCatching { ProxySession.read(endless) }.isFailure && closed)
    }
    test("streaming session import trims oldest large captures to the same 48 MiB budget") {
        val file = java.io.File.createTempFile("session-budget-", ".json", java.io.File("build"))
        try {
            val body = ByteArray(1024 * 1024)
            file.outputStream().use { ProxySession.write(it, (1L..60L).map { row(it, body) }.asReversed()) }
            val restored = file.inputStream().use { ProxySession.read(it) }
            check(restored.size in 40..47 && restored.first().target.endsWith("/60"))
            check(restored.sumOf { it.retainedBytes() } <= ExchangeHistory.MAX_BYTES)
            check(restored.last().target.substringAfterLast('/').toInt() > 1)
        } finally { file.delete() }
    }
    test("invalid import preserves existing LocalProxy records and codec cancellation closes streams") {
        val proxy = quietProxy(); proxy.restoreHistory(listOf(row(1)), proxy.historyGeneration)
        val before = proxy.history(); val bytes = proxy.historyBytes()
        rejects("{broken".toByteArray())
        check(proxy.history() == before && proxy.historyBytes() == bytes)
        var closed = false
        val input = object : java.io.ByteArrayInputStream(encode(listOf(row(2)))) { override fun close() { closed = true; super.close() } }
        Thread.currentThread().interrupt()
        try { check(runCatching { ProxySession.read(input) }.isFailure && closed) }
        finally { Thread.interrupted() }
    }
    streamingRegressions(::test)
    upstreamH2PoolTests(::test)
    println("$passed Proxy/History behavioral groups passed.")
}

private fun upstreamH2PoolTests(test: (String, () -> Unit) -> Unit) {
    val key = UpstreamH2Key("https", "example.test", 443, "example.test")
    test("upstream H2 pool key normalizes case and isolates scheme host port and SNI") {
        check(UpstreamH2Key("HTTPS", "Example.TEST", 443, "EXAMPLE.test") == key)
        check(UpstreamH2Key("https", "example.test", 443, "example.test").hashCode() == key.hashCode())
        check(UpstreamH2Key("http", "example.test", 443, "example.test") != key)
        check(UpstreamH2Key("https", "other.test", 443, "example.test") != key)
        check(UpstreamH2Key("https", "example.test", 8443, "example.test") != key)
        check(UpstreamH2Key("https", "example.test", 443, null) != key)
        check(UpstreamH2Key("https", "example.test", 443, "") != key)
        check(UpstreamH2Key("https", "example.test", 443, "other.test") != key)
        check(setOf(key, UpstreamH2Key("https", "example.test", 443, "other.test")).size == 2)
    }
    test("upstream H2 pool allocates ascending odd stream IDs without signed overflow") {
        val pool = UpstreamH2PoolState()
        val entry = UpstreamH2PoolEntry(key, createdNanos = 0L)
        val first = pool.allocateStreamId(entry, 1L)
        val second = pool.allocateStreamId(entry, 2L)
        val third = pool.allocateStreamId(entry, 3L)
        check(listOf(first, second, third) == listOf(1, 3, 5))
        check(entry.activeStreams == setOf(1, 3, 5))
        check(entry.nextStreamId == 7)
        first?.let { pool.releaseStream(entry, it) }
        second?.let { pool.releaseStream(entry, it) }
        third?.let { pool.releaseStream(entry, it) }
        check(entry.activeStreams.isEmpty())
        entry.nextStreamId = Int.MAX_VALUE - 2
        val near = pool.allocateStreamId(entry, 4L)
        check(near == Int.MAX_VALUE - 2 && entry.nextStreamId == Int.MAX_VALUE)
        val max = pool.allocateStreamId(entry, 5L)
        check(max == Int.MAX_VALUE)
        check(entry.exhausted && entry.draining)
        check(entry.nextStreamId == Int.MAX_VALUE)
        check(pool.allocateStreamId(entry, 6L) == null)
        val even = UpstreamH2PoolEntry(key, createdNanos = 0L)
        even.nextStreamId = 4
        check(pool.allocateStreamId(even) == null && even.nextStreamId == 4)
        val negative = UpstreamH2PoolEntry(key, createdNanos = 0L)
        negative.nextStreamId = -1
        check(pool.allocateStreamId(negative) == null && negative.nextStreamId == -1)
    }
    test("upstream H2 pool effective stream limit never clamps zero and caps at fallback") {
        val pool = UpstreamH2PoolState()
        val zero = UpstreamH2PoolEntry(key, createdNanos = 0L, peerMaxStreams = 0)
        check(pool.effectiveMaxStreams(zero) == 0)
        check(!pool.canAcceptNewStream(zero))
        check(pool.allocateStreamId(zero) == null)
        check(zero.nextStreamId == 1 && zero.activeStreams.isEmpty())

        val unset = UpstreamH2PoolEntry(key, createdNanos = 0L, peerMaxStreams = null)
        check(pool.effectiveMaxStreams(unset) == 32)
        repeat(32) { check(pool.allocateStreamId(unset, it.toLong()) != null) }
        check(unset.activeStreams.size == 32)
        check(pool.allocateStreamId(unset, 33L) == null)
        check(unset.nextStreamId == 65)

        val huge = UpstreamH2PoolEntry(key, createdNanos = 0L, peerMaxStreams = Int.MAX_VALUE)
        check(pool.effectiveMaxStreams(huge) == 32)
        val small = UpstreamH2PoolEntry(key, createdNanos = 0L, peerMaxStreams = 7)
        check(pool.effectiveMaxStreams(small) == 7)
        val custom = UpstreamH2PoolState(fallbackCap = 3)
        check(custom.effectiveMaxStreams(UpstreamH2PoolEntry(key, 0L, peerMaxStreams = 9, fallbackCap = 3)) == 3)
    }
    test("upstream H2 pool counts entries and dial reservations toward both limits") {
        val pool = UpstreamH2PoolState()
        val reservation1 = pool.reserveDial(key, 0L)
        val reservation2 = pool.reserveDial(key, 0L)
        check(reservation1 != null && reservation2 != null)
        check(pool.connectionCount(key) == 2)
        check(pool.reserveDial(key, 0L) == null)
        check(pool.connectionCount(key) == 2)
        val entry1 = pool.finishDial(reservation1!!, peerMaxStreams = 7, nowNanos = 1L)!!
        check(pool.allocateStreamId(entry1, 2L) == 1)
        check(pool.connectionCount(key) == 2)
        check(pool.reserveDial(key, 2L) == null)
        val entry2 = pool.finishDial(reservation2!!, peerMaxStreams = 7, nowNanos = 3L)!!
        check(pool.allocateStreamId(entry2, 4L) == 1)
        check(pool.entries.size == 2 && pool.connectionCount(key) == 2)
        check(pool.reserveDial(key, 5L) == null)

        val global = UpstreamH2PoolState()
        val keys = (0 until 40).map { UpstreamH2Key("https", "host$it.test", 443, null) }
        val reservations = ArrayList<UpstreamH2DialReservation>()
        for ((index, each) in keys.withIndex()) {
            val reservation = global.reserveDial(each, index.toLong())
            if (reservation != null) reservations += reservation
            check(global.totalConnectionCount() <= 32)
        }
        check(reservations.size == 32)
        check(global.totalConnectionCount() == 32)
        check(global.reserveDial(UpstreamH2Key("https", "overflow.test", 443, null), 41L) == null)
        check(global.totalConnectionCount() == 32)
    }
    test("upstream H2 draining and zero-peer entries use bounded replacement dials") {
        val pool = UpstreamH2PoolState()
        val zero = UpstreamH2PoolEntry(key, 0L, peerMaxStreams = 0)
        zero.activeStreams = setOf(1)
        pool.entries += zero
        val first = pool.reserveDial(key, 1L)
        val second = pool.reserveDial(key, 2L)
        check(first != null && second != null)
        check(pool.reserveDial(key, 3L) == null)
        check(pool.drainingCount(key) == 1 && pool.inFlightDials.size == 2)
        val replacement = checkNotNull(pool.finishDial(first, 1, 4L))
        check(pool.allocateStreamId(replacement) == 1)
        pool.onGoaway(replacement, 1)
        pool.shouldDiscardExcessDial(second)
        check(pool.drainingCount(key) == 2 && pool.reserveDial(key, 5L) == null)
        pool.releaseStream(replacement, 1, 6L)
        check(pool.reserveDial(key, 7L) != null)
        check(replacement !in pool.entries && zero in pool.entries)

        val total = UpstreamH2PoolState()
        repeat(16) { index ->
            val draining = UpstreamH2PoolEntry(UpstreamH2Key("https", "drain$index.test", 443, null), 0L,
                peerMaxStreams = 0)
            draining.activeStreams = setOf(1)
            total.entries += draining
        }
        check(total.totalDrainingCount() == 16)
        check(total.reserveDial(UpstreamH2Key("https", "new.test", 443, null), 1L) == null)
    }
    test("upstream H2 pool discards excess cold dials without evicting healthy entries") {
        val pool = UpstreamH2PoolState()
        val reservation1 = pool.reserveDial(key, 0L)!!
        val healthy1 = pool.finishDial(reservation1, null, 1L)!!
        check(pool.allocateStreamId(healthy1, 2L) == 1)
        val reservation2 = pool.reserveDial(key, 3L)!!
        val healthy2 = UpstreamH2PoolEntry(key, createdNanos = 3L)
        check(pool.allocateStreamId(healthy2, 4L) == 1)
        pool.entries += healthy2
        check(pool.finishDial(reservation2, null, 5L) == null)
        check(pool.inFlightDials.isEmpty())
        check(pool.entries.size == 2 && healthy1 in pool.entries && healthy2 in pool.entries)
        check(healthy1.activeStreams == setOf(1) && healthy2.activeStreams == setOf(1))

        val one = UpstreamH2PoolState(maxConnectionsPerKey = 1, maxTotalConnections = 1)
        val pending = one.reserveDial(key, 0L)!!
        val existing = UpstreamH2PoolEntry(key, createdNanos = 1L)
        one.entries += existing
        check(one.shouldDiscardExcessDial(pending))
        check(one.inFlightDials.isEmpty())
        check(one.entries.single() === existing)
    }
    test("upstream H2 pool idle TTL and LRU eviction skip entries with active streams") {
        val pool = UpstreamH2PoolState()
        val idle = UpstreamH2PoolEntry(key, createdNanos = 0L, lastUsedNanos = 10L)
        val active = UpstreamH2PoolEntry(key, createdNanos = 0L, lastUsedNanos = 20L)
        check(pool.allocateStreamId(active, 21L) == 1)
        pool.entries += idle
        pool.entries += active
        check(pool.evictIdle(60_000L * 1_000_000L + 9L).isEmpty())
        check(pool.evictIdle(60_000L * 1_000_000L + 10L) == listOf(idle))
        check(pool.entries.single() === active)
        pool.evictIdle(10_000_000_000_000L)
        check(pool.entries.single() === active)

        val lru = UpstreamH2PoolState(maxConnectionsPerKey = 2, maxTotalConnections = 2)
        val keyB = UpstreamH2Key("https", "b.test", 443, "b.test")
        val oldIdle = UpstreamH2PoolEntry(key, createdNanos = 0L, lastUsedNanos = 10L)
        val keptActive = UpstreamH2PoolEntry(key, createdNanos = 0L, lastUsedNanos = 20L)
        lru.allocateStreamId(keptActive, 21L)
        lru.entries += oldIdle
        lru.entries += keptActive
        val reservation = lru.reserveDial(keyB, 100L)
        check(reservation != null)
        check(oldIdle !in lru.entries && keptActive in lru.entries)
        check(keptActive.activeStreams == setOf(1))
        check(lru.evictLruIdle() == null)
    }
    test("upstream H2 pool GOAWAY stops new streams and partitions unprocessed from in-flight") {
        val pool = UpstreamH2PoolState()
        val entry = UpstreamH2PoolEntry(key, createdNanos = 0L, peerMaxStreams = 8)
        repeat(4) { check(pool.allocateStreamId(entry, it.toLong()) == it * 2 + 1) }
        pool.entries += entry
        val partition = pool.onGoaway(entry, 3)
        check(entry.draining && entry.receivedGoawayLastId == 3)
        check(partition.unprocessed == setOf(5, 7))
        check(partition.inFlight == setOf(1, 3))
        check(!pool.canAcceptNewStream(entry))
        check(pool.allocateStreamId(entry) == null)
        check(pool.select(key, 10L) == null)
        check(pool.onGoaway(entry, 9) == partition && entry.receivedGoawayLastId == 3)
        check(pool.onGoaway(entry, 1).unprocessed == setOf(3, 5, 7))
    }
    test("upstream H2 queue charges padded DATA and reserves trailers and End at both caps") {
        val queue = UpstreamH2ResponseQueue()
        val padded = UpstreamH2QueuedEvent.Data(ByteArray(0), 256)
        val payload = UpstreamH2QueuedEvent.Data(ByteArray(256), 7)
        repeat(1024) { check(queue.offer(if (it % 2 == 0) padded else payload)) }
        check(queue.queuedBytes == 256 * 1024)
        check(!queue.offer(UpstreamH2QueuedEvent.Data(ByteArray(0), 0)))
        check(queue.poll() === padded && queue.queuedBytes == 256 * 1023)
        check(!queue.offer(UpstreamH2QueuedEvent.Data(ByteArray(257), 7)))
        check(queue.offer(padded))
        val trailers = UpstreamH2QueuedEvent.Trailers(emptyList())
        check(queue.offer(trailers) && queue.offer(UpstreamH2QueuedEvent.End))
        check(!queue.offer(UpstreamH2QueuedEvent.End))
        repeat(1024) { check(queue.poll() is UpstreamH2QueuedEvent.Data) }
        check(queue.queuedBytes == 0 && queue.poll() === trailers)
        check(queue.poll() === UpstreamH2QueuedEvent.End && queue.isEmpty())
        val headers = UpstreamH2QueuedEvent.Headers(emptyList())
        repeat(16) { check(queue.offer(headers)) }
        check(!queue.offer(headers) && queue.poll() === headers && queue.offer(headers))
        check(queue.offer(payload))
        queue.clear()
        check(queue.queuedBytes == 0 && queue.isEmpty() && queue.offer(headers))
    }
    test("upstream H2 pool retry and pooling policies fail closed") {
        check(canRetryReset(7, headersSent = false, bodyInMemory = true, retryCount = 0))
        check(!canRetryReset(7, headersSent = true, bodyInMemory = true, retryCount = 0))
        check(!canRetryReset(7, headersSent = false, bodyInMemory = false, retryCount = 0))
        check(!canRetryReset(7, headersSent = false, bodyInMemory = true, retryCount = 1))
        for (code in listOf(0, 1, 3, 8, 11)) {
            check(!canRetryReset(code, headersSent = false, bodyInMemory = true, retryCount = 0))
        }
        check(canRetryGoawayUnprocessed(headersSent = false, bodyInMemory = true, retryCount = 0))
        check(!canRetryGoawayUnprocessed(headersSent = true, bodyInMemory = true, retryCount = 0))
        check(!canRetryGoawayUnprocessed(headersSent = false, bodyInMemory = false, retryCount = 0))
        check(!canRetryGoawayUnprocessed(headersSent = false, bodyInMemory = true, retryCount = 1))

        for (method in listOf("GET", "get", "HEAD", "head", "OPTIONS", "Options")) {
            check(canRetryStaleIo(method, reused = true, headersSent = false, bodyInMemory = true, retryCount = 0))
        }
        for (method in listOf("POST", "PATCH", "DELETE", "PUT", "CONNECT", "TRACE", "")) {
            check(!canRetryStaleIo(method, reused = true, headersSent = false, bodyInMemory = true, retryCount = 0))
        }
        check(!canRetryStaleIo("GET", reused = false, headersSent = false, bodyInMemory = true, retryCount = 0))
        check(!canRetryStaleIo("GET", reused = true, headersSent = true, bodyInMemory = true, retryCount = 0))
        check(!canRetryStaleIo("GET", reused = true, headersSent = false, bodyInMemory = false, retryCount = 0))
        check(!canRetryStaleIo("GET", reused = true, headersSent = false, bodyInMemory = true, retryCount = 1))

        check(canPool("https", "h2", hasBufferedBody = true, isExtendedConnect = false))
        check(!canPool("http", "h2", hasBufferedBody = true, isExtendedConnect = false))
        check(!canPool("https", "http/1.1", hasBufferedBody = true, isExtendedConnect = false))
        check(!canPool("https", "h2c", hasBufferedBody = true, isExtendedConnect = false))
        check(!canPool("https", null, hasBufferedBody = true, isExtendedConnect = false))
        check(!canPool("https", "h2", hasBufferedBody = false, isExtendedConnect = false))
        check(!canPool("https", "h2", hasBufferedBody = true, isExtendedConnect = true))
    }
}

private fun streamingRegressions(test: (String, () -> Unit) -> Unit) {
    fun line(peer: Socket): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = peer.getInputStream().read(); check(b >= 0)
            if (b == 13) { check(peer.getInputStream().read() == 10); return out.toString("ISO-8859-1") }
            out.write(b); check(out.size() < 65536)
        }
    }
    fun request(peer: Socket, port: Int, path: String = "/stream", close: Boolean = false) {
        send(peer, "GET http://127.0.0.1:$port$path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
            (if (close) "Connection: close\r\n" else "") + "\r\n")
    }
    test("ordinary 64 MiB cap, ambiguous framing and truncated streams fail closed without a second response") {
        val responses = listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: ${64L * 1024 * 1024 + 1}\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nab",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3;stage=bad\r\nab",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabcXX",
            "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nContent-Length: 0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
        )
        for (response in responses) ServerSocket(0).use { server ->
            val executor = Executors.newSingleThreadExecutor(); val proxy = quietProxy()
            try {
                val producer = executor.submit { server.accept().use { peer -> peer.soTimeout = 5000; readHead(peer); send(peer, response) } }
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { browser ->
                    browser.soTimeout = 5000; request(browser, server.localPort)
                    val wire = browser.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                    check(wire.split("HTTP/1.1").size <= 2) { "Injected a second response: $wire" }
                }
                producer.get(8, TimeUnit.SECONDS)
                waitUntil { socketCount(proxy, "clients") == 0 }
                check(proxy.history().single().state == ExchangeState.FAILED)
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    test("BigPipe flushes partial chunks, preserves extensions/trailers beyond 64 MiB and spools only first 16 MiB") {
        val directory = java.nio.file.Files.createTempDirectory(java.io.File("build").toPath(), "bigpipe-").toFile()
        val proxy = LocalProxy(object : LocalProxy.Listener {
            override fun changed() = Unit
            override fun waiting(request: InterceptedRequest) = Unit
        }, directory)
        val executor = Executors.newSingleThreadExecutor()
        val receivedFirst = CountDownLatch(1)
        try { ServerSocket(0).use { server ->
            val prefix = "<script>first()</script>"
            val bulkSize = 64L * 1024 * 1024 + 1
            val producer = executor.submit {
                server.accept().use { peer ->
                    peer.soTimeout = 8000; readHead(peer)
                    send(peer, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Type: text/html\r\nConnection: close\r\n\r\n2000;stage=first\r\n$prefix")
                    check(receivedFirst.await(5, TimeUnit.SECONDS)) { "Partial BigPipe chunk was buffered" }
                    peer.getOutputStream().write(ByteArray(8192 - prefix.length) { 65 })
                    send(peer, "\r\n${bulkSize.toString(16)};stage=second\r\n")
                    val buffer = ByteArray(8192) { 66 }
                    var left = bulkSize
                    while (left > 0) { val n = minOf(left, buffer.size.toLong()).toInt(); peer.getOutputStream().write(buffer, 0, n); left -= n }
                    send(peer, "\r\n0;done=yes\r\nX-Final: intact\r\n\r\n")
                }
            }
            proxy.start()
            Socket("127.0.0.1", proxy.port).use { browser ->
                browser.soTimeout = 5000; request(browser, server.localPort)
                val head = readHead(browser)
                check("Transfer-Encoding: chunked" in head && "Content-Length:" !in head)
                check(line(browser) == "2000;stage=first")
                check(browser.getInputStream().readNBytes(prefix.length).toString(Charsets.ISO_8859_1) == prefix)
                receivedFirst.countDown()
                check(browser.getInputStream().readNBytes(8192 - prefix.length).all { it == 65.toByte() })
                check(line(browser).isEmpty())
                check(line(browser) == "${bulkSize.toString(16)};stage=second")
                val buffer = ByteArray(8192); var left = bulkSize
                while (left > 0) {
                    val n = browser.getInputStream().read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    check(n > 0 && (0 until n).all { buffer[it] == 66.toByte() }); left -= n
                }
                check(line(browser).isEmpty() && line(browser) == "0;done=yes")
                check(line(browser) == "X-Final: intact" && line(browser).isEmpty())
                check(browser.getInputStream().read() == -1)
            }
            producer.get(10, TimeUnit.SECONDS)
            waitUntil { proxy.history().singleOrNull()?.let { it.state == ExchangeState.FORWARDED && it.responseBodySpool != null } == true }
            val row = proxy.history().single()
            check(row.status == 200 && row.responseBody.isEmpty() && row.responseBodySpool!!.length == HistoryBodySpool.MAX_CAPTURE)
            for (offset in 0 until HistoryBodySpool.MAX_CAPTURE step 65536) {
                val captured = proxy.loadBodyChunk(row.responseBodySpool!!, offset, Int.MAX_VALUE)
                check(captured.size == 65536 && captured.indices.all { j ->
                    val i = offset + j
                    captured[j] == (if (i < prefix.length) prefix[i].code else if (i < 8192) 65 else 66).toByte()
                })
            }
            waitUntil { directory.listFiles()!!.none { it.name.startsWith("stream-") } }
        } } finally { receivedFirst.countDown(); proxy.stop(); executor.shutdownNow(); directory.listFiles()?.forEach { it.delete() }; directory.delete() }
    }
    for (framing in listOf("chunked", "length", "eof")) test("SSE $framing events beyond 1 MiB flush incrementally with bounded History despite edit hooks") {
        ServerSocket(0).use { server ->
            val executor = Executors.newSingleThreadExecutor(); val nextEvent = CountDownLatch(1); val finish = CountDownLatch(1)
            val proxy = quietProxy()
            val first = "data: first\n\n"; val second = "data: " + "x".repeat(PlainHttpRequest.MAX_BODY + 256) + "\n\n"
            try {
                val producer = executor.submit {
                    server.accept().use { peer ->
                        peer.soTimeout = 8000; readHead(peer)
                        val frame = when (framing) { "chunked" -> "Transfer-Encoding: chunked\r\n"; "length" -> "Content-Length: ${first.length + second.length}\r\n"; else -> "" }
                        send(peer, "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nConnection: close\r\n$frame\r\n")
                        fun event(text: String) { send(peer, if (framing == "chunked") "${text.length.toString(16)}\r\n$text\r\n" else text) }
                        event(first); check(nextEvent.await(5, TimeUnit.SECONDS)) { "First SSE event was buffered" }
                        event(second); check(finish.await(5, TimeUnit.SECONDS)) { "Second SSE event was buffered" }
                        if (framing == "chunked") send(peer, "0\r\n\r\n")
                    }
                }
                proxy.start(); proxy.setInterceptResponses(true)
                proxy.matchReplaceRules = listOf(MatchReplaceRule(enabled = true, type = MatchReplaceType.RESPONSE_BODY, match = "data", replace = "buffered"))
                Socket("127.0.0.1", proxy.port).use { browser ->
                    browser.soTimeout = 3000; request(browser, server.localPort)
                    check(readHead(browser).startsWith("HTTP/1.1 200"))
                    for ((index, event) in listOf(first, second).withIndex()) {
                        if (framing == "chunked") check(line(browser) == event.length.toString(16))
                        check(browser.getInputStream().readNBytes(event.length).toString(Charsets.ISO_8859_1) == event)
                        if (index == 0) {
                            val active = sockets(proxy, "sockets")
                            check(synchronized(active) { active.any { it.soTimeout == 75_000 } }) { "SSE read-idle timeout was not raised" }
                            // The decoded event is in History before the stream ends.
                            waitUntil { proxy.history().singleOrNull()?.streamLog?.contains("[SSE] event data=first") == true }
                            val live = proxy.history().single()
                            check(live.protocol == "SSE") { "SSE protocol ${live.protocol}" }
                            check(live.state != ExchangeState.FORWARDED) { "Stream already finished" }
                        }
                        if (framing == "chunked") check(line(browser).isEmpty())
                        if (index == 0) nextEvent.countDown() else finish.countDown()
                    }
                    if (framing == "chunked") check(line(browser) == "0" && line(browser).isEmpty())
                    check(browser.getInputStream().read() == -1)
                }
                producer.get(8, TimeUnit.SECONDS)
                waitUntil { proxy.history().single().state == ExchangeState.FORWARDED }
                check(proxy.history().single().status == 200 && proxy.pendingResponses().isEmpty())
                check(proxy.history().single().responseBody.toString(Charsets.ISO_8859_1) == first + second)
                val streamLog = proxy.history().single().streamLog
                check(streamLog.startsWith("[SSE] event data=first\n")) { streamLog.take(200) }
                // The second event exceeds the 1 MiB decoder event cap, so the live log records the
                // decoder stop while the raw bytes still reach the browser and History body.
                check("[SSE] decode stopped:" in streamLog) { streamLog.takeLast(200) }
                check(streamLog.length <= MAX_SESSION_STREAM_LOG + 64) { "stream log ${streamLog.length}" }
                check(proxy.historyBytes() == proxy.history().sumOf { it.retainedBytes() })
            } finally { nextEvent.countDown(); finish.countDown(); proxy.stop(); executor.shutdownNow() }
        }
    }
    test("SSE stream log truncates at the retained cap while the body prefix and wire delivery continue") {
        ServerSocket(0).use { server ->
            val executor = Executors.newSingleThreadExecutor(); val proxy = quietProxy()
            val events = (0 until 4000).map { "data: event-$it\n\n" }
            val payload = events.joinToString("")
            try {
                val producer = executor.submit {
                    server.accept().use { peer ->
                        peer.soTimeout = 8000; readHead(peer)
                        send(peer, "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
                        // Chunk the write so the proxy's 8 KiB capture path sees several reads.
                        for (offset in payload.indices step 8192) send(peer, payload.substring(offset, minOf(payload.length, offset + 8192)))
                    }
                }
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { browser ->
                    browser.soTimeout = 8000; request(browser, server.localPort)
                    check(readHead(browser).startsWith("HTTP/1.1 200"))
                    check(browser.getInputStream().readNBytes(payload.length).toString(Charsets.ISO_8859_1) == payload)
                    check(browser.getInputStream().read() == -1)
                }
                producer.get(8, TimeUnit.SECONDS)
                waitUntil { proxy.history().single().state == ExchangeState.FORWARDED }
                val row = proxy.history().single()
                check(row.protocol == "SSE") { row.protocol }
                check(row.streamLog.length <= MAX_SESSION_STREAM_LOG) { "stream log ${row.streamLog.length}" }
                check(row.streamLog.endsWith("[stream log truncated]")) { row.streamLog.takeLast(120) }
                check(row.streamLog.startsWith("[SSE] event data=event-0\n")) { row.streamLog.take(120) }
                // The live log is independent of the bounded body prefix.
                check(row.responseBody.size == minOf(payload.length, HistoryBodySpool.MAX_CAPTURE))
                check(proxy.historyBytes() == proxy.history().sumOf { it.retainedBytes() })
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    for (chunked in listOf(false, true)) test("early browser reset after streaming 200 stays FORWARDED (chunked=$chunked)") {
        ServerSocket(0).use { server ->
            val executor = Executors.newSingleThreadExecutor(); val cancelled = CountDownLatch(1); val proxy = quietProxy()
            try {
                val producer = executor.submit {
                    server.accept().use { peer ->
                        peer.soTimeout = 8000; readHead(peer)
                        send(peer, "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                            (if (chunked) "Transfer-Encoding: chunked\r\n" else "") + "\r\n" + (if (chunked) "100000\r\n" else "") + "data: started\n\n")
                        check(cancelled.await(5, TimeUnit.SECONDS))
                        runCatching { val buffer = ByteArray(8192) { 65 }; repeat(256) { peer.getOutputStream().write(buffer) } }
                    }
                }
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { browser ->
                    browser.soTimeout = 3000; request(browser, server.localPort)
                    check(readHead(browser).startsWith("HTTP/1.1 200"))
                    if (chunked) check(line(browser) == "100000")
                    check(browser.getInputStream().readNBytes(15).toString(Charsets.ISO_8859_1) == "data: started\n\n")
                    browser.setSoLinger(true, 0)
                }
                cancelled.countDown(); producer.get(8, TimeUnit.SECONDS)
                waitUntil { socketCount(proxy, "clients") == 0 }
                check(proxy.history().single().let { it.status == 200 && it.state == ExchangeState.FORWARDED }) { proxy.history().toString() }
            } finally { cancelled.countDown(); proxy.stop(); executor.shutdownNow() }
        }
    }
    test("plain HTTP sequential and pipelined requests without request pauses reuse origin, rerun hooks and reconnect idle FIN") {
        ServerSocket(0).use { server ->
            server.soTimeout = 8000
            val executor = Executors.newSingleThreadExecutor()
            val proxy = LocalProxy(object : LocalProxy.Listener {
                override fun changed() = Unit
                override fun waiting(request: InterceptedRequest) { check(request.continueOriginal()) }
                override fun waiting(response: InterceptedResponse) { check(response.continueOriginal()) }
            })
            try {
                val producer = executor.submit {
                    server.accept().use { peer ->
                        peer.soTimeout = 8000
                        repeat(3) { i ->
                            val head = readHead(peer); check(head.startsWith("GET /$i ") && "X-Each: yes" in head && "Connection: close" !in head)
                            send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\n$i")
                        }
                    }
                    server.accept().use { peer ->
                        peer.soTimeout = 8000; check(readHead(peer).startsWith("GET /3 "))
                        send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nConnection: close\r\n\r\n3")
                    }
                }
                proxy.start(); proxy.setInterceptResponses(true)
                proxy.matchReplaceRules = listOf(MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_HEADER, match = "", replace = "X-Each: yes"))
                Socket("127.0.0.1", proxy.port).use { browser ->
                    browser.soTimeout = 5000
                    // Queue two complete requests; no parser may consume bytes from the next exchange.
                    request(browser, server.localPort, "/0"); request(browser, server.localPort, "/1")
                    repeat(2) { i -> check(readHead(browser).startsWith("HTTP/1.1 200")); check(browser.getInputStream().read() == '0'.code + i) }
                    request(browser, server.localPort, "/2"); check(readHead(browser).startsWith("HTTP/1.1 200")); check(browser.getInputStream().read() == '2'.code)
                    // The server closed without declaring close; next request still uses this browser socket.
                    request(browser, server.localPort, "/3", close = true)
                    check(readHead(browser).startsWith("HTTP/1.1 200")); check(browser.getInputStream().read() == '3'.code)
                    check(browser.getInputStream().read() == -1)
                }
                producer.get(8, TimeUnit.SECONDS)
                waitUntil { proxy.history().size == 4 && proxy.history().all { it.state == ExchangeState.FORWARDED } }
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    test("inspected TLS persists across sequential exchanges and shares one cached host certificate across connections") {
        val ca = TestCertificates.ca; val leaf = TestCertificates.leaf("localhost"); val password = "fixture".toCharArray()
        val keys = KeyStore.getInstance("JKS").apply { load(null, null); setKeyEntry("server", leaf.pair.private, password, arrayOf(leaf.certificate, ca.certificate)) }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val serverContext = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("fixture", ca.certificate) }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        val clientContext = SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }
        val previous = SSLContext.getDefault(); SSLContext.setDefault(clientContext)
        val proxy = quietProxy(); val executor = Executors.newSingleThreadExecutor()
        try { (serverContext.serverSocketFactory.createServerSocket(0, 8, InetAddress.getLoopbackAddress()) as SSLServerSocket).use { server ->
            server.soTimeout = 8000
            val producer = executor.submit {
                repeat(3) { connection -> server.accept().use { peer ->
                    peer.soTimeout = 8000
                    repeat(if (connection == 2) 1 else 3) { i ->
                        check(readHead(peer).startsWith("GET /$i HTTP/1.1"))
                        send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n${if (i == 2) "Connection: close\r\n" else ""}\r\n$i")
                    }
                    if (connection == 2) check(peer.getInputStream().read() == -1)
                } }
            }
            proxy.start(ca)
            var certificate: ByteArray? = null
            repeat(2) {
                Socket("127.0.0.1", proxy.port).use { raw ->
                    raw.soTimeout = 8000; val authority = "localhost:${server.localPort}"
                    send(raw, "CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n")
                    check(readHead(raw).startsWith("HTTP/1.1 200"))
                    (clientContext.socketFactory.createSocket(raw, "localhost", server.localPort, true) as SSLSocket).use { browser ->
                        browser.soTimeout = 8000
                        browser.sslParameters = browser.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS"; applicationProtocols = arrayOf("http/1.1") }
                        browser.startHandshake()
                        val actual = browser.session.peerCertificates.first().encoded
                        if (certificate == null) certificate = actual else check(certificate!!.contentEquals(actual)) { "Host leaf regenerated" }
                        repeat(3) { i ->
                            send(browser, "GET /$i HTTP/1.1\r\nHost: $authority\r\n\r\n")
                            check(readHead(browser).startsWith("HTTP/1.1 200")); check(browser.getInputStream().read() == '0'.code + i)
                        }
                        check(browser.getInputStream().read() == -1)
                    }
                }
            }
            Socket("127.0.0.1", proxy.port).use { raw ->
                raw.soTimeout = 8000; val authority = "localhost:${server.localPort}"
                send(raw, "CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n")
                check(readHead(raw).startsWith("HTTP/1.1 200"))
                (clientContext.socketFactory.createSocket(raw, "localhost", server.localPort, true) as SSLSocket).use { browser ->
                    browser.soTimeout = 3000
                    browser.sslParameters = browser.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    browser.startHandshake()
                    send(browser, "GET /0 HTTP/1.1\r\nHost: $authority\r\n\r\n")
                    check(readHead(browser).startsWith("HTTP/1.1 200")); check(browser.getInputStream().read() == '0'.code)
                    proxy.setTlsInspection(false)
                    check(browser.getInputStream().read() == -1) { "Disabled inspection retained an idle inspected session" }
                }
            }
            producer.get(10, TimeUnit.SECONDS)
            waitUntil { proxy.history().count { it.method == "GET" && it.state == ExchangeState.FORWARDED && it.status == 200 } == 7 }
            val cache = proxy.javaClass.getDeclaredField("leafContexts").apply { isAccessible = true }.get(proxy) as Map<*, *>
            check(cache.size == 1)
            proxy.setTlsInspection(true, TestCertificates.otherCa); check(cache.isEmpty())
            proxy.stop(); check(cache.isEmpty())
        } } finally { proxy.stop(); executor.shutdownNow(); SSLContext.setDefault(previous) }
    }
    test("inspected leaf hosts collapse to safe wildcards with CA-compatible DER") {
        check(leafCertificateHost("rr1---sn-a.googlevideo.com") == "*.googlevideo.com")
        check(leafCertificateHost("rr2---sn-b.googlevideo.com") == "*.googlevideo.com")
        check(leafCertificateHost("GOOGLEVIDEO.com.") == "googlevideo.com")
        check(leafCertificateHost("[googlevideo.com]") == "googlevideo.com")
        check(leafCertificateHost("sub.ttvnw.net") == "*.ttvnw.net")
        check(leafCertificateHost("[::1]") == "::1")
        for (exact in listOf("app.example.com.bd", "googlevideo.com", ".googlevideo.com",
                "a.b.cloudfront.net", "foo.cloudfront.net", "foo.googleusercontent.com",
                "198.18.0.10", "exa mple.com", "*.googlevideo.com")) {
            check(leafCertificateHost(exact) == exact) { "unexpected wildcard for '$exact'" }
        }
        val ca = TestCertificates.ca
        val leafPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val wildcard = CertificateAuthorityCore.issueServer(ca, "*.googlevideo.com", leafPair)
        check(wildcard.certificate.subjectX500Principal.name.contains("CN=*.googlevideo.com"))
        check(wildcard.certificate.subjectAlternativeNames.any { it.size >= 2 && it[0] == 2 && it[1] == "*.googlevideo.com" })
        check(wildcard.certificate.issuerX500Principal.encoded.contentEquals(ca.certificate.subjectX500Principal.encoded)) {
            "leaf issuer DN must stay byte-identical to the CA subject DN"
        }
        check(wildcard.certificate.publicKey != ca.pair.public)
        val context = buildLeafServerContext(ca.certificate, wildcard)
        check(context.serverSessionContext?.sessionCacheSize == 16)
        check(context.serverSessionContext?.sessionTimeout == 300)
    }
    test("inspected hosts share one CA-bound leaf key across concurrent connections") {
        val ca = TestCertificates.ca
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null); setCertificateEntry("fixture", ca.certificate)
        }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        val clientContext = SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }
        val previous = SSLContext.getDefault(); SSLContext.setDefault(clientContext)
        val proxy = quietProxy(); val executor = Executors.newFixedThreadPool(2)
        try {
            proxy.start(ca)
            val hosts = listOf("alpha.example.com", "rr1---sn-a.googlevideo.com")
            val gate = CountDownLatch(1)
            val issued = hosts.map { host -> executor.submit<X509Certificate> {
                gate.await()
                Socket("127.0.0.1", proxy.port).use { raw ->
                    raw.soTimeout = 8000
                    send(raw, "CONNECT $host:443 HTTP/1.1\r\nHost: $host:443\r\n\r\n")
                    check(readHead(raw).startsWith("HTTP/1.1 200"))
                    (clientContext.socketFactory.createSocket(raw, host, 443, true) as SSLSocket).use { browser ->
                        browser.soTimeout = 8000
                        browser.sslParameters = browser.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                        browser.startHandshake()
                        browser.session.peerCertificates.first() as X509Certificate
                    }
                }
            } }
            gate.countDown()
            val first = issued[0].get(15, TimeUnit.SECONDS)
            val second = issued[1].get(15, TimeUnit.SECONDS)
            check(first.publicKey == second.publicKey) { "inspected hosts did not share one leaf key" }
            check(first.publicKey != ca.pair.public) { "leaf key reused the CA keypair" }
            check(second.subjectX500Principal.name.contains("CN=*.googlevideo.com"))
            val cache = proxy.javaClass.getDeclaredField("leafContexts").apply { isAccessible = true }.get(proxy) as Map<*, *>
            check("*.googlevideo.com" in cache) { "wildcard host was not the cache key: ${cache.keys}" }
        } finally { proxy.stop(); executor.shutdownNow(); SSLContext.setDefault(previous) }
    }
    test("a POST whose origin closes before response is never replayed on another connection") {
        ServerSocket(0).use { server ->
            val executor = Executors.newSingleThreadExecutor(); val proxy = quietProxy()
            try {
                val producer = executor.submit {
                    server.accept().use { peer ->
                        peer.soTimeout = 5000; readHead(peer)
                        send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nx")
                        check(readHead(peer).startsWith("POST /submit "))
                        check(peer.getInputStream().read() == 'x'.code)
                        // The POST was received; dropping its response must not trigger a retry.
                    }
                }
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { browser ->
                    browser.soTimeout = 5000; request(browser, server.localPort, "/first")
                    check(readHead(browser).startsWith("HTTP/1.1 200")); check(browser.getInputStream().read() == 'x'.code)
                    val authority = "127.0.0.1:${server.localPort}"
                    send(browser, "POST http://$authority/submit HTTP/1.1\r\nHost: $authority\r\nContent-Length: 1\r\n\r\nx")
                    check(browser.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 502"))
                }
                producer.get(8, TimeUnit.SECONDS)
                waitUntil { socketCount(proxy, "clients") == 0 }
                check(proxy.history().first().let { it.method == "POST" && it.state == ExchangeState.FAILED })
                server.soTimeout = 100
                check(runCatching { server.accept().use { error("POST was replayed") } }.exceptionOrNull() is java.net.SocketTimeoutException)
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }

    test("TLS HTTP/2 clients bridge to HTTP/1.1 and HTTP/2 origins through native sessions") {
        val leaf = TestCertificates.leaf("localhost")
        val password = "fixture".toCharArray()
        val keys = KeyStore.getInstance("JKS").apply {
            load(null, null)
            setKeyEntry("server", leaf.pair.private, password, arrayOf(leaf.certificate, TestCertificates.ca.certificate))
        }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val serverContext = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null); setCertificateEntry("fixture", TestCertificates.ca.certificate)
        }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        val clientContext = SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }
        val previous = SSLContext.getDefault()
        SSLContext.setDefault(clientContext)
        try {
            (serverContext.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val failure = AtomicReference<Throwable>()
                val origin = Thread {
                    try {
                        repeat(3) { index ->
                            (server.accept() as SSLSocket).use { peer ->
                                peer.soTimeout = 8000
                                peer.sslParameters = peer.sslParameters.apply { applicationProtocols = arrayOf("h2", "http/1.1") }
                                peer.setHandshakeApplicationProtocolSelector { _, protocols ->
                                    if (index == 2 && "h2" in protocols) "h2"
                                    else if ("http/1.1" in protocols) "http/1.1" else null
                                }
                                peer.startHandshake()
                                if (index == 2) {
                                    check(peer.applicationProtocol == "h2") { "origin ALPN ${peer.applicationProtocol}" }
                                    H2Session.open(false)!!.use { session ->
                                        peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                        val preface = ByteArray(24)
                                        var offset = 0
                                        while (offset < preface.size) {
                                            val count = peer.getInputStream().read(preface, offset, preface.size - offset)
                                            check(count > 0)
                                            offset += count
                                        }
                                        check(session.feed(preface) != null)
                                        var path: String? = null
                                        var complete = false
                                        while (!complete) {
                                            val buffer = ByteArray(16 * 1024)
                                            val count = peer.getInputStream().read(buffer)
                                            check(count > 0)
                                            val events = session.feed(buffer.copyOf(count)) ?: error("origin HTTP/2 error")
                                            for (event in events) {
                                                if (event is H2Event.Headers && !event.response) {
                                                    path = NativeProtocols.h2HeadersToHttp1(event.headers)?.target
                                                }
                                                if (event is H2Event.End && !event.response) complete = true
                                            }
                                            peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                        }
                                        check(path == "/h2-upstream") { "HTTP/2 origin path: $path" }
                                        check(session.sendHeaders(1, listOf(
                                            ProtocolHeader.of(":status", "200"),
                                            ProtocolHeader.of("content-type", "text/plain"),
                                            ProtocolHeader.of("content-length", "7")
                                        ), false))
                                        check(session.sendData(1, "h2-body".toByteArray(), true))
                                        peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                    }
                                } else {
                                    check(peer.applicationProtocol == "http/1.1") { "origin ALPN ${peer.applicationProtocol}" }
                                    val request = readHead(peer)
                                    if (index == 0) {
                                        check(request.startsWith("GET /h2-get HTTP/1.1")) { "GET wire: $request" }
                                        send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello")
                                    } else {
                                        check(request.startsWith("POST /h2-post HTTP/1.1")) { "POST wire: $request" }
                                        check(request.contains("Content-Length: 3")) { request }
                                        check(peer.getInputStream().readNBytes(3).toString(Charsets.ISO_8859_1) == "abc")
                                        send(peer, "HTTP/1.1 201 Created\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
                                    }
                                }
                            }
                        }
                    } catch (error: Throwable) { failure.set(error) }
                }.apply { isDaemon = true; start() }
                val proxy = LocalProxy(object : LocalProxy.Listener {
                    override fun changed() = Unit
                    override fun waiting(request: InterceptedRequest) { request.continueOriginal() }
                })
                proxy.start(); proxy.setTlsInspection(true, TestCertificates.ca)
                try {
                    Socket("127.0.0.1", proxy.port).use { raw ->
                        raw.soTimeout = 8000
                        val authority = "localhost:${server.localPort}"
                        send(raw, "CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n")
                        check(readHead(raw).startsWith("HTTP/1.1 200"))
                        (clientContext.socketFactory.createSocket(raw, "localhost", server.localPort, true) as SSLSocket).use { browser ->
                            browser.soTimeout = 8000
                            browser.sslParameters = browser.sslParameters.apply {
                                endpointIdentificationAlgorithm = "HTTPS"; applicationProtocols = arrayOf("h2")
                            }
                            browser.startHandshake()
                            check(browser.applicationProtocol == "h2") { "browser ALPN ${browser.applicationProtocol}" }
                            H2Session.open(true)!!.use { session ->
                                browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                fun requestHeaders(method: String, path: String, length: Int): List<ProtocolHeader> =
                                    NativeProtocols.h2Http1ToHeaders(H2Head(method, path, "https", null, null,
                                        listOf("Host" to authority, "Content-Length" to length.toString()), emptySet()))!!
                                fun exchange(id: Int, method: String, path: String, body: ByteArray): List<H2Event> {
                                    check(session.sendHeaders(id, requestHeaders(method, path, body.size), body.isEmpty()))
                                    if (body.isNotEmpty()) check(session.sendData(id, body, true))
                                    browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                    val found = ArrayList<H2Event>()
                                    while (found.none { it is H2Event.End && it.response && it.streamId == id }) {
                                        val buffer = ByteArray(16 * 1024)
                                        val count = browser.getInputStream().read(buffer)
                                        check(count >= 0) { "proxy closed HTTP/2 connection" }
                                        found += session.feed(buffer.copyOf(count)) ?: error("client HTTP/2 error")
                                        browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                    }
                                    return found
                                }
                                val first = exchange(1, "GET", "/h2-get", ByteArray(0))
                                val firstHeaders = first.filterIsInstance<H2Event.Headers>().single { it.response && it.streamId == 1 }
                                check(NativeProtocols.h2HeadersToHttp1(firstHeaders.headers)?.status == 200) { "first status" }
                                check(first.filterIsInstance<H2Event.Data>().single { it.streamId == 1 && it.payload.isNotEmpty() }
                                    .payload.contentEquals("hello".toByteArray())) { "first body" }
                                val second = exchange(3, "POST", "/h2-post", "abc".toByteArray())
                                val secondHeaders = second.filterIsInstance<H2Event.Headers>().single { it.response && it.streamId == 3 }
                                check(NativeProtocols.h2HeadersToHttp1(secondHeaders.headers)?.status == 201) { "second status" }
                                check(second.filterIsInstance<H2Event.Data>().single { it.streamId == 3 && it.payload.isNotEmpty() }
                                    .payload.contentEquals("ok".toByteArray())) { "second body" }
                                val third = exchange(5, "GET", "/h2-upstream", ByteArray(0))
                                val thirdHeaders = third.filterIsInstance<H2Event.Headers>().single { it.response && it.streamId == 5 }
                                check(NativeProtocols.h2HeadersToHttp1(thirdHeaders.headers)?.status == 200) { "third status" }
                                check(third.filterIsInstance<H2Event.Data>().single { it.streamId == 5 && it.payload.isNotEmpty() }
                                    .payload.contentEquals("h2-body".toByteArray())) { "third body" }
                            }
                        }
                    }
                    origin.join(10000); check(!origin.isAlive)
                    check(failure.get() == null) { "HTTP/2 origin failed: ${failure.get()}" }
                    waitUntil { proxy.history().size == 3 }
                    check(proxy.history().map { it.method to it.status } == listOf("GET" to 200, "POST" to 201, "GET" to 200)) { "history ${proxy.history().map { it.method to it.status }}" }
                    check(proxy.history().all { it.state == ExchangeState.FORWARDED }) { "states ${proxy.history().map { it.state }}" }
                    // History keeps HTTP/1.1 wire syntax but reports the negotiated HTTP/2 transport.
                    check(proxy.history().all { it.protocol == "HTTP/2" }) {
                        "protocols ${proxy.history().map { it.protocol }}"
                    }
                    check(proxy.history().all { it.request.substringBefore("\r\n").endsWith(" HTTP/1.1") }) {
                        "wire ${proxy.history().map { it.request.substringBefore("\r\n") }}"
                    }
                    check(proxy.history().all { it.request.contains("\r\nHost: ") }) { "missing Host" }
                } finally { proxy.stop() }
            }
        } finally { SSLContext.setDefault(previous) }
    }

    test("inspected HTTP/2 streams DATA to the client before the upstream ends the stream") {
        val (serverContext, clientContext) = inspectedH2Contexts("localhost")
        val previous = SSLContext.getDefault()
        SSLContext.setDefault(clientContext)
        try {
            (serverContext.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val failure = AtomicReference<Throwable>()
                val firstChunkReceived = CountDownLatch(1)
                val origin = Thread {
                    try {
                        (server.accept() as SSLSocket).use { peer ->
                            h2OriginHandshake(peer)
                            H2Session.open(false)!!.use { session ->
                                h2ReadPreface(session, peer)
                                h2ReadRequest(session, peer)
                                // A streaming 200 with NO Content-Length, like application/vnd.yt-ump.
                                check(session.sendHeaders(1, listOf(
                                    ProtocolHeader.of(":status", "200"),
                                    ProtocolHeader.of("content-type", "application/vnd.yt-ump")), false))
                                check(session.sendData(1, "chunk-1".toByteArray(), false))
                                peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                // Hold END_STREAM: D5 must deliver the first DATA while upstream stays open.
                                check(firstChunkReceived.await(4, TimeUnit.SECONDS)) { "client never received the first DATA frame" }
                                check(session.sendData(1, "chunk-2".toByteArray(), true))
                                peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                            }
                        }
                    } catch (error: Throwable) { failure.set(error) }
                }.apply { isDaemon = true; start() }
                val proxy = quietProxy()
                proxy.start(); proxy.setTlsInspection(true, TestCertificates.ca)
                try {
                    withInspectedH2Browser(clientContext, proxy, server.localPort) { browser, session ->
                        val head = NativeProtocols.h2Http1ToHeaders(H2Head("GET", "/stream", "https", null, null,
                            listOf("Host" to "localhost:${server.localPort}"), emptySet()))!!
                        check(session.sendHeaders(1, head, true))
                        browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                        var body = ByteArray(0)
                        var first = ByteArray(0)
                        while (first.isEmpty()) {
                            val buffer = ByteArray(16 * 1024)
                            val count = browser.getInputStream().read(buffer)
                            check(count >= 0) { "proxy closed the HTTP/2 connection" }
                            for (event in session.feed(buffer.copyOf(count)) ?: error("client HTTP/2 error")) {
                                if (event is H2Event.Data && event.streamId == 1 && event.payload.isNotEmpty()) {
                                    first = event.payload; body += event.payload
                                }
                            }
                            browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                        }
                        check(first.contentEquals("chunk-1".toByteArray())) { "unexpected first frame: ${first.toList()}" }
                        firstChunkReceived.countDown()
                        var ended = false
                        while (!ended) {
                            val buffer = ByteArray(16 * 1024)
                            val count = browser.getInputStream().read(buffer)
                            check(count >= 0) { "proxy closed the HTTP/2 connection" }
                            for (event in session.feed(buffer.copyOf(count)) ?: error("client HTTP/2 error")) {
                                if (event is H2Event.Data && event.streamId == 1 && event.payload.isNotEmpty()) body += event.payload
                                if (event is H2Event.End && event.response && event.streamId == 1) ended = true
                            }
                            browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                        }
                        check(body.contentEquals("chunk-1chunk-2".toByteArray())) { "streamed body: ${body.toList()}" }
                    }
                    origin.join(10000); check(!origin.isAlive)
                    check(failure.get() == null) { "HTTP/2 streaming origin failed: ${failure.get()}" }
                    waitUntil { proxy.history().size == 1 }
                    check(proxy.history().single().status == 200)
                } finally { proxy.stop() }
            }
        } finally { SSLContext.setDefault(previous) }
    }

    test("inspected HTTP/2 HEAD and 204 responses end once without a double END_STREAM") {
        val (serverContext, clientContext) = inspectedH2Contexts("localhost")
        val previous = SSLContext.getDefault()
        SSLContext.setDefault(clientContext)
        try {
            (serverContext.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val failure = AtomicReference<Throwable>()
                val origin = Thread {
                    try {
                        repeat(2) { index ->
                            (server.accept() as SSLSocket).use { peer ->
                                h2OriginHandshake(peer)
                                H2Session.open(false)!!.use { session ->
                                    h2ReadPreface(session, peer)
                                    val method = NativeProtocols.h2HeadersToHttp1(h2ReadRequest(session, peer))?.method
                                    if (index == 0) {
                                        check(method == "HEAD") { "origin saw $method" }
                                        check(session.sendHeaders(1, listOf(
                                            ProtocolHeader.of(":status", "200"),
                                            ProtocolHeader.of("content-type", "text/plain"),
                                            ProtocolHeader.of("content-length", "5")), true))
                                    } else {
                                        check(method == "GET") { "origin saw $method" }
                                        check(session.sendHeaders(1, listOf(ProtocolHeader.of(":status", "204")), true))
                                    }
                                    peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                }
                            }
                        }
                    } catch (error: Throwable) { failure.set(error) }
                }.apply { isDaemon = true; start() }
                val proxy = quietProxy()
                proxy.start(); proxy.setTlsInspection(true, TestCertificates.ca)
                try {
                    withInspectedH2Browser(clientContext, proxy, server.localPort) { browser, session ->
                        val authority = "localhost:${server.localPort}"
                        fun requestHead(method: String) = NativeProtocols.h2Http1ToHeaders(
                            H2Head(method, "/x", "https", null, null, listOf("Host" to authority), emptySet()))!!
                        val head = h2ClientExchange(session, browser, 1, requestHead("HEAD"))
                        check(head.none { it is H2Event.Reset && it.streamId == 1 }) { "HEAD was reset: $head" }
                        val headHead = head.filterIsInstance<H2Event.Headers>().single { it.response && it.streamId == 1 }
                        check(NativeProtocols.h2HeadersToHttp1(headHead.headers)?.status == 200)
                        check(head.none { it is H2Event.Data && it.streamId == 1 && it.payload.isNotEmpty() }) { "HEAD carried DATA" }
                        val none = h2ClientExchange(session, browser, 3, requestHead("GET"))
                        check(none.none { it is H2Event.Reset && it.streamId == 3 }) { "204 was reset: $none" }
                        val noneHead = none.filterIsInstance<H2Event.Headers>().single { it.response && it.streamId == 3 }
                        check(NativeProtocols.h2HeadersToHttp1(noneHead.headers)?.status == 204)
                        check(none.none { it is H2Event.Data && it.streamId == 3 && it.payload.isNotEmpty() }) { "204 carried DATA" }
                    }
                    origin.join(10000); check(!origin.isAlive)
                    check(failure.get() == null) { "HTTP/2 HEAD/204 origin failed: ${failure.get()}" }
                    waitUntil { proxy.history().size == 2 }
                    check(proxy.history().map { it.status }.sorted() == listOf(200, 204)) { "history ${proxy.history().map { it.status }}" }
                } finally { proxy.stop() }
            }
        } finally { SSLContext.setDefault(previous) }
    }

    fun bodylessH2Fixture(requests: List<Pair<String, Int>>, reset: Boolean) {
        val (serverContext, clientContext) = inspectedH2Contexts("localhost")
        val previous = SSLContext.getDefault()
        SSLContext.setDefault(clientContext)
        try {
            serverContext.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 8000
                val origin = FutureTask<Unit> {
                    // Accept once: all requests must use the same upstream HTTP/2 session.
                    (server.accept() as SSLSocket).use { peer ->
                        h2OriginHandshake(peer)
                        H2Session.open(false)!!.use { session ->
                            h2ReadPreface(session, peer)
                            for ((index, request) in requests.withIndex()) {
                                val id = index * 2 + 1
                                val head = NativeProtocols.h2HeadersToHttp1(h2ReadRequest(session, peer))!!
                                check(head.method == request.first)
                                if (request.first == "POST") {
                                    check(("content-length" to request.second.toString()) in head.headers)
                                }
                                if (reset) {
                                    check(session.reset(id, 8))
                                    peer.outputStream.write(session.takeOutbound())
                                } else {
                                    // Raw HEADERS (END_HEADERS | END_STREAM): HPACK :status 204 (9),
                                    // literal content-length (28) = "0". The native sender rejects it.
                                    peer.outputStream.write(byteArrayOf(0, 0, 5, 1, 5, 0, 0, 0, id.toByte(),
                                        0x89.toByte(), 0x0f, 0x0d, 1, 0x30))
                                }
                                peer.outputStream.flush()
                            }
                        }
                    }
                }
                Thread(origin).apply { isDaemon = true; start() }
                val proxy = quietProxy()
                proxy.start(); proxy.setTlsInspection(true, TestCertificates.ca)
                try {
                    withInspectedH2Browser(clientContext, proxy, server.localPort) { browser, session ->
                        if (reset) browser.soTimeout = 3000
                        for ((index, request) in requests.withIndex()) {
                            val (method, size) = request
                            val id = index * 2 + 1
                            val fields = mutableListOf("Host" to "localhost:${server.localPort}")
                            if (method == "POST") fields += "Content-Length" to size.toString()
                            val headers = NativeProtocols.h2Http1ToHeaders(H2Head(method, "/generate_204", "https",
                                null, null, fields, emptySet()))!!
                            val events = h2ClientExchange(session, browser, id, headers, ByteArray(size))
                            val response = events.filterIsInstance<H2Event.Headers>().single()
                            check(response.response && response.streamId == id)
                            // Exactly HEADERS followed by End excludes DATA (including empty DATA) and trailers.
                            check(events == listOf(response, H2Event.End(true, id)))
                            val head = NativeProtocols.h2HeadersToHttp1(response.headers)!!
                            if (reset) {
                                check(head.status == 502 && ("content-length" to "23") in head.headers)
                                check(("content-type" to "text/plain; charset=utf-8") in head.headers)
                            } else {
                                check(head.status == 204 && head.headers.none { it.first.equals("content-length", true) })
                            }
                        }
                    }
                    origin.get(8, TimeUnit.SECONDS)
                    if (!reset) waitUntil {
                        val rows = proxy.history()
                        rows.size == requests.size && rows.all { it.status == 204 && it.state == ExchangeState.FORWARDED }
                    }
                } finally { proxy.stop() }
            }
        } finally { SSLContext.setDefault(previous) }
    }
    test("pooled HTTP/2 strips a redundant 204 zero length for GET, HEAD and empty or multi-chunk POST") {
        bodylessH2Fixture(listOf("GET" to 0, "HEAD" to 0, "POST" to 0, "POST" to 33_000), reset = false)
    }
    test("HTTP/2 upstream reset ends a HEAD 502 in headers without DATA or a flow-control wait") {
        bodylessH2Fixture(listOf("HEAD" to 0), reset = true)
    }

    test("inspected HTTP/2 body-less requests omit Content-Length and keep origin lengths") {
        // Pure response-field contract: no invented length when the origin omitted it, none for 204/1xx.
        check(dev.t4xsuite.proxy.h2ResponseFields(200, "GET",
            listOf("Content-Type" to "application/vnd.yt-ump"), null).none { it.first == "Content-Length" })
        check(dev.t4xsuite.proxy.h2ResponseFields(204, "GET",
            listOf("Content-Length" to "9"), 9L).none { it.first == "Content-Length" })
        check(dev.t4xsuite.proxy.h2ResponseFields(200, "GET",
            listOf("Content-Length" to "9"), 9L).contains("Content-Length" to "9"))
        val (serverContext, clientContext) = inspectedH2Contexts("localhost")
        val previous = SSLContext.getDefault()
        SSLContext.setDefault(clientContext)
        try {
            (serverContext.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val failure = AtomicReference<Throwable>()
                val requestLengths = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
                val origin = Thread {
                    try {
                        repeat(2) {
                            (server.accept() as SSLSocket).use { peer ->
                                h2OriginHandshake(peer)
                                H2Session.open(false)!!.use { session ->
                                    h2ReadPreface(session, peer)
                                    val request = NativeProtocols.h2HeadersToHttp1(h2ReadRequest(session, peer))!!
                                    requestLengths += request.headers.any { it.first.equals("content-length", true) }
                                    val head = request.method == "HEAD"
                                    check(session.sendHeaders(1, listOf(
                                        ProtocolHeader.of(":status", "200"),
                                        ProtocolHeader.of("content-type", "text/plain"),
                                        ProtocolHeader.of("content-length", "2")), head))
                                    if (!head) check(session.sendData(1, "ok".toByteArray(), true))
                                    peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                }
                            }
                        }
                    } catch (error: Throwable) { failure.set(error) }
                }.apply { isDaemon = true; start() }
                val proxy = quietProxy()
                proxy.start(); proxy.setTlsInspection(true, TestCertificates.ca)
                try {
                    withInspectedH2Browser(clientContext, proxy, server.localPort) { browser, session ->
                        val authority = "localhost:${server.localPort}"
                        fun requestHead(method: String) = NativeProtocols.h2Http1ToHeaders(
                            H2Head(method, "/x", "https", null, null, listOf("Host" to authority), emptySet()))!!
                        val get = h2ClientExchange(session, browser, 1, requestHead("GET"))
                        val getHead = NativeProtocols.h2HeadersToHttp1(
                            get.filterIsInstance<H2Event.Headers>().single { it.response && it.streamId == 1 }.headers)!!
                        check(getHead.headers.any { it.first.equals("content-length", true) && it.second == "2" }) { "origin length lost: ${getHead.headers}" }
                        check(get.filterIsInstance<H2Event.Data>().single { it.streamId == 1 && it.payload.isNotEmpty() }
                            .payload.contentEquals("ok".toByteArray()))
                        val head = h2ClientExchange(session, browser, 3, requestHead("HEAD"))
                        val headHead = NativeProtocols.h2HeadersToHttp1(
                            head.filterIsInstance<H2Event.Headers>().single { it.response && it.streamId == 3 }.headers)!!
                        check(headHead.headers.any { it.first.equals("content-length", true) && it.second == "2" }) { "HEAD length lost: ${headHead.headers}" }
                        check(head.none { it is H2Event.Data && it.streamId == 3 && it.payload.isNotEmpty() })
                    }
                    origin.join(10000); check(!origin.isAlive)
                    check(failure.get() == null) { "HTTP/2 length origin failed: ${failure.get()}" }
                    check(requestLengths == listOf(false, false)) { "invented request Content-Length: $requestLengths" }
                } finally { proxy.stop() }
            }
        } finally { SSLContext.setDefault(previous) }
    }

    test("HTTP/1.1 relayResponse applies rules with the real method and preserves framing") {
        ServerSocket(0).use { server ->
            server.soTimeout = 8000
            val failure = AtomicReference<Throwable>()
            val origin = Thread {
                try {
                    server.accept().use { peer ->
                        peer.soTimeout = 8000
                        readHead(peer)
                        send(peer, "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nX-Origin: yes\r\n" +
                            "Connection: close\r\n\r\ndata: hello\n\n")
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val proxy = quietProxy()
            proxy.matchReplaceRules = listOf(MatchReplaceRule(enabled = true, type = MatchReplaceType.RESPONSE_HEADER,
                match = "X-Origin: yes", replace = "X-Changed: yes"))
            proxy.start()
            try {
                Socket("127.0.0.1", proxy.port).use { browser ->
                    browser.soTimeout = 8000
                    val authority = "127.0.0.1:${server.localPort}"
                    send(browser, "GET http://$authority/events HTTP/1.1\r\nHost: $authority\r\nConnection: close\r\n\r\n")
                    val raw = browser.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                    check(raw.startsWith("HTTP/1.1 200")) { raw }
                    check("X-Changed: yes" in raw) { raw }
                    check("Content-Length: 0" !in raw) { "relayResponse invented a zero length: $raw" }
                    check(raw.endsWith("data: hello\n\n")) { raw }
                }
                origin.join(5000); check(!origin.isAlive)
                check(failure.get() == null) { "HTTP/1.1 relay origin failed: ${failure.get()}" }
            } finally { proxy.stop() }
        }
    }

    test("inspected HTTP/2 dechunks HTTP/1.1 chunked bodies and maps trailers onto final DATA/HEADERS") {
        val (serverContext, clientContext) = inspectedH2Contexts("localhost")
        val previous = SSLContext.getDefault()
        SSLContext.setDefault(clientContext)
        try {
            (serverContext.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val failure = AtomicReference<Throwable>()
                val firstChunkReceived = CountDownLatch(1)
                val origin = Thread {
                    try {
                        repeat(2) { index ->
                            (server.accept() as SSLSocket).use { peer ->
                                peer.soTimeout = 8000
                                peer.sslParameters = peer.sslParameters.apply { applicationProtocols = arrayOf("http/1.1") }
                                peer.setHandshakeApplicationProtocolSelector { _, protocols ->
                                    if ("http/1.1" in protocols) "http/1.1" else null
                                }
                                peer.startHandshake()
                                check(peer.applicationProtocol == "http/1.1") { "origin ALPN ${peer.applicationProtocol}" }
                                readHead(peer)
                                if (index == 0) {
                                    send(peer, "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n" +
                                        "Transfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n")
                                    check(firstChunkReceived.await(4, TimeUnit.SECONDS)) {
                                        "client did not receive the first dechunked chunk"
                                    }
                                    send(peer, "6\r\n world\r\n0\r\n\r\n")
                                } else {
                                    send(peer, "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n" +
                                        "Transfer-Encoding: chunked\r\n\r\n4\r\ndata\r\n0\r\nX-Trailer: yes\r\n\r\n")
                                }
                            }
                        }
                    } catch (error: Throwable) { failure.set(error) }
                }.apply { isDaemon = true; start() }
                val proxy = quietProxy()
                proxy.start(); proxy.setTlsInspection(true, TestCertificates.ca)
                try {
                    withInspectedH2Browser(clientContext, proxy, server.localPort) { browser, session ->
                        val authority = "localhost:${server.localPort}"
                        fun requestHead() = NativeProtocols.h2Http1ToHeaders(H2Head("GET", "/chunked", "https", null, null,
                            listOf("Host" to authority), emptySet()))!!
                        fun exchange(streamId: Int): Pair<String, List<H2Event>> {
                            check(session.sendHeaders(streamId, requestHead(), true))
                            browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                            val events = ArrayList<H2Event>()
                            val body = StringBuilder()
                            var firstDelivered = false
                            while (events.none { it is H2Event.End && it.response && it.streamId == streamId }) {
                                val buffer = ByteArray(16 * 1024)
                                val count = browser.getInputStream().read(buffer)
                                check(count >= 0) { "proxy closed the HTTP/2 connection" }
                                val fed = session.feed(buffer.copyOf(count)) ?: error("client HTTP/2 error")
                                events += fed
                                for (event in fed) if (event is H2Event.Data && event.streamId == streamId) {
                                    body.append(event.payload.toString(Charsets.ISO_8859_1))
                                }
                                browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                if (!firstDelivered && body.toString() == "hello") {
                                    firstDelivered = true
                                    if (streamId == 1) firstChunkReceived.countDown()
                                }
                            }
                            return body.toString() to events
                        }
                        val (firstBody, firstEvents) = exchange(1)
                        firstChunkReceived.countDown()
                        check(firstBody == "hello world") { "HTTP/1.1 chunk framing leaked into H2 body: $firstBody" }
                        check(firstEvents.none { it is H2Event.Data && it.streamId == 1 && it.payload.isEmpty() }) {
                            "separate empty DATA frame used for final END_STREAM"
                        }
                        val (secondBody, secondEvents) = exchange(3)
                        check(secondBody == "data") { "trailing chunk framing leaked into H2 body: $secondBody" }
                        val trailers = secondEvents.filterIsInstance<H2Event.Trailers>().singleOrNull { it.streamId == 3 }
                            ?: error("HTTP/2 trailers missing: $secondEvents")
                        check(trailers.headers.any { it.nameText.equals("x-trailer", true) && it.valueText == "yes" }) {
                            "HTTP/2 trailers lost: ${trailers.headers.map { it.toString() }}"
                        }
                        check(secondEvents.none { it is H2Event.Data && it.streamId == 3 && it.payload.isEmpty() }) {
                            "trailer response emitted an empty DATA frame"
                        }
                    }
                    origin.join(10000); check(!origin.isAlive)
                    check(failure.get() == null) { "HTTP/1.1 chunked origin failed: ${failure.get()}" }
                    waitUntil { proxy.history().size == 2 }
                    check(proxy.history().all { it.status == 200 && it.protocol == "HTTP/2" && it.state == ExchangeState.FORWARDED }) {
                        "chunked history ${proxy.history().map { "${it.status}/${it.protocol}/${it.state}" }}"
                    }
                    check(proxy.history().map { it.responseBody.toString(Charsets.ISO_8859_1) }.toSet() == setOf("hello world", "data")) {
                        "chunked history bodies ${proxy.history().map { it.responseBody.toString(Charsets.ISO_8859_1) }}"
                    }
                } finally { proxy.stop() }
            }
        } finally { SSLContext.setDefault(previous) }
    }
}

/** TLS server/client contexts for an inspected HTTP/2 fixture whose origin leaf is [host]. */
private fun inspectedH2Contexts(host: String): Pair<SSLContext, SSLContext> {
    val leaf = TestCertificates.leaf(host)
    val password = "fixture".toCharArray()
    val keys = KeyStore.getInstance("JKS").apply {
        load(null, null)
        setKeyEntry("server", leaf.pair.private, password, arrayOf(leaf.certificate, TestCertificates.ca.certificate))
    }
    val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
    val server = SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
    val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null); setCertificateEntry("fixture", TestCertificates.ca.certificate)
    }
    val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
    val client = SSLContext.getInstance("TLS").apply { init(null, trustManagers.trustManagers, null) }
    return server to client
}

/** Negotiates h2 on an accepted inspected-origin connection. */
private fun h2OriginHandshake(peer: SSLSocket) {
    peer.soTimeout = 8000
    peer.sslParameters = peer.sslParameters.apply { applicationProtocols = arrayOf("h2") }
    peer.setHandshakeApplicationProtocolSelector { _, protocols -> if ("h2" in protocols) "h2" else null }
    peer.startHandshake()
    check(peer.applicationProtocol == "h2") { "origin ALPN ${peer.applicationProtocol}" }
}

/** Writes the origin settings and consumes the client preface. */
private fun h2ReadPreface(session: H2Session, peer: SSLSocket) {
    peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
    val preface = ByteArray(24)
    var offset = 0
    while (offset < preface.size) {
        val count = peer.getInputStream().read(preface, offset, preface.size - offset)
        check(count > 0)
        offset += count
    }
    check(session.feed(preface) != null)
    peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
}

/** Reads one origin request until its END_STREAM and returns the request headers. */
private fun h2ReadRequest(session: H2Session, peer: SSLSocket): List<ProtocolHeader> {
    val headers = ArrayList<ProtocolHeader>()
    while (true) {
        val buffer = ByteArray(16 * 1024)
        val count = peer.getInputStream().read(buffer)
        check(count > 0) { "origin request read failed" }
        val events = session.feed(buffer.copyOf(count)) ?: error("origin HTTP/2 error")
        for (event in events) {
            if (event is H2Event.Headers && !event.response) { headers.clear(); headers.addAll(event.headers) }
            if (event is H2Event.End && !event.response) {
                peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                return headers
            }
        }
        peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
    }
}

/** Sends one client request and reads until its final response END_STREAM. */
private fun h2ClientExchange(session: H2Session, browser: SSLSocket, id: Int,
                             headers: List<ProtocolHeader>, body: ByteArray = ByteArray(0)): List<H2Event> {
    check(session.sendHeaders(id, headers, body.isEmpty()))
    if (body.isNotEmpty()) check(session.sendData(id, body, true))
    browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
    val found = ArrayList<H2Event>()
    while (found.none { it is H2Event.End && it.response && it.streamId == id }) {
        val buffer = ByteArray(16 * 1024)
        val count = browser.getInputStream().read(buffer)
        check(count >= 0) { "proxy closed the HTTP/2 connection" }
        found.addAll(session.feed(buffer.copyOf(count)) ?: error("client HTTP/2 error"))
        browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
    }
    return found
}

/** Opens an h2 browser session through the proxy and runs [block] with the live socket/session. */
private fun withInspectedH2Browser(clientContext: SSLContext, proxy: LocalProxy, originPort: Int,
                                   block: (SSLSocket, H2Session) -> Unit) {
    Socket("127.0.0.1", proxy.port).use { raw ->
        raw.soTimeout = 8000
        val authority = "localhost:$originPort"
        send(raw, "CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n")
        check(readHead(raw).startsWith("HTTP/1.1 200"))
        (clientContext.socketFactory.createSocket(raw, "localhost", originPort, true) as SSLSocket).use { browser ->
            browser.soTimeout = 8000
            browser.sslParameters = browser.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"; applicationProtocols = arrayOf("h2")
            }
            browser.startHandshake()
            check(browser.applicationProtocol == "h2") { "browser ALPN ${browser.applicationProtocol}" }
            H2Session.open(true)!!.use { session ->
                browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                block(browser, session)
            }
        }
    }
}


// @production ProxyHistoryTests_1

private class FilterInput(var value: String) { fun setText(text: String) { value = text } }

private class HistoryDialogState(val original: HistoryFilter = HistoryFilter()) {
    val include = FilterInput(original.includePatterns)
    val exclude = FilterInput(original.excludePatterns)
    val extensions = FilterInput(original.customExcludedExtensions)
    fun includePatternsValue() = include.value
    fun excludePatternsValue() = exclude.value
    fun extensionsValue() = extensions.value

// @production ProxyHistoryTests_2

// @production ProxyHistoryTests_3

// @production ProxyHistoryTests_4

    fun reset() {

// @production ProxyHistoryTests_5

    }
    fun snapshot(): HistoryFilter = 
// @production ProxyHistoryTests_6

}
