package dev.t4xsuite.tests

import dev.t4xsuite.proxy.*
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import java.util.zip.DeflaterOutputStream

/** Real loopback requests, with deterministic soft-404 and cancellation fixtures. */
private class SitemapFixture(private val reply: (String) -> Pair<Int, String>) : AutoCloseable {
    private val server = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
    val origin = URI("http://127.0.0.1:${server.localPort}/")
    val requests = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
    private val sockets = java.util.Collections.synchronizedList(mutableListOf<Socket>())
    private val worker = Thread({
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: Exception) { break }
            sockets.add(socket)
            socket.use {
                runCatching {
                    socket.soTimeout = 3000
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val line = reader.readLine() ?: return@runCatching
                    while (!reader.readLine().isNullOrEmpty()) { }
                    val path = line.substringAfter(' ').substringBefore(' ')
                    requests += path to System.nanoTime()
                    val (status, body) = reply(path)
                    val bytes = body.toByteArray()
                    socket.getOutputStream().write(("HTTP/1.1 $status Fixture\r\nContent-Type: text/plain\r\n" +
                        "Location: /redirect-destination\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray() + bytes)
                }
            }
            sockets.remove(socket)
        }
    }, "sitemap-fixture").apply { isDaemon = true; start() }
    override fun close() {
        server.close(); synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
        worker.interrupt(); worker.join(3000); check(!worker.isAlive)
    }
}

private fun sitemapHistory(id: Long, url: String, method: String = "GET", status: Int = 200,
    body: String = "", mime: String = "text/html", request: String = "") =
    ProxyExchange(id, method, url, url.startsWith("https:"), "now", ExchangeState.CAPTURED,
        status = status, responseBody = body.toByteArray(), responseMime = mime, request = request)

fun runSitemapTests() {
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS Sitemap $name") }

    test("OFF forbids body loading and network") {
        SitemapFixture { error("OFF made a request") }.use { fixture ->
            var loads = 0
            val engine = SitemapEngine { loads++; byteArrayOf() }
            val row = sitemapHistory(1, fixture.origin.resolve("/a").toString()).copy(responseBodySpool = HistoryBodyRef(0, 1))
            check(!engine.isEnabled && runCatching { engine.discover(fixture.origin, listOf(row)) }.isFailure)
            check(loads == 0 && fixture.requests.isEmpty() && engine.pendingProbeCount == 0)
            engine.enable(); engine.cancel()
            check(runCatching { engine.discover(fixture.origin, listOf(row)) }.isFailure)
        }
    }
    test("target normalization, observed scheme and CONNECT exclusion") {
        val history = listOf(sitemapHistory(1, "http://example.test/a"), sitemapHistory(2, "https://api.example.test/x"),
            sitemapHistory(3, "https://opaque.test/", "CONNECT"))
        check(SitemapEngine.normalizeTarget("example.test", history).toString() == "http://example.test/")
        check(SitemapEngine.normalizeTarget("new.test").toString() == "https://new.test/")
        check(SitemapEngine.normalizeTarget("HTTPS://EXAMPLE.TEST:443/a#frag").toString() == "https://example.test/a")
        check(SitemapEngine.normalizeTarget("http://[::1]:8080/a").toString() == "http://[::1]:8080/a")
        listOf("https://u:p@example.test/", "ftp://example.test/", "javascript:alert(1)", "x.test:0", "x.test:65536", "x.test/../a", "https://x.test/a\\b", "https://x.test/%252e%252e/a").forEach {
            check(SitemapEngine.normalizeTarget(it) == null) { it }
        }
        check(SitemapEngine.historyTargets(history).map { it.host }.toSet() == setOf("example.test", "api.example.test"))
        val base = URI("https://example.test/dir/page")
        listOf("//evil.test/x", "http://example.test/x", "https://evil.test/x", "../secret", "/%2e%2e/a", "/%255c/x", "data:text/html,a", "#fragment").forEach {
            check(SitemapEngine.resolve(base, it) == null) { it }
        }
        check(SitemapEngine.resolve(base, "child?q=1#frag").toString() == "https://example.test/dir/child?q=1")
    }
    test("robots normalization, same origin, deduplication and 64 cap") {
        val origin = URI("https://example.test/")
        val paths = SitemapEngine.parseRobots(origin, """
            User-agent: *
            Allow: /a/*
            Disallow: /a/ # duplicate
            Disallow: /private*$
            Sitemap: https://example.test/map.xml
            Sitemap: https://evil.test/map.xml
            Allow: /../secret
            Allow: /a/*/unsupported
            Disallow:
        """.trimIndent())
        check(paths.map { it.path } == listOf("/a/", "/private", "/map.xml")) { paths }
        check(SitemapEngine.parseRobots(origin, (1..100).joinToString("\n") { "Allow: /p$it" }).size == 64)
    }
    test("history metadata, compressed mining, parameters and hierarchical deduplication") {
        SitemapFixture { 404 to "missing" }.use { fixture ->
            val root = fixture.origin.toString()
            val html = """<a href="/api/users?id=1">users</a><form action='/login'></form><img src="/img/logo.png"><script>let p="/api/token";</script><a href="https://evil.test/x">bad</a><a href="../escape">bad</a>"""
            val gz = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(html.toByteArray()) } }.toByteArray()
            val row = sitemapHistory(5, root + "page", body = "", request = "POST ${root}page HTTP/1.1\r\nContent-Type: application/json\r\n\r\n{\"user\":1,\"callback\":\"/api/callback\"}")
                .copy(responseHeaders = "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nLocation: /next\r\n", responseBodySpool = HistoryBodyRef(0, gz.size))
            val old = sitemapHistory(1, root + "api/users?id=old", status = 404)
            val newest = sitemapHistory(6, root + "api/users?name=x", status = 201)
            val post = sitemapHistory(7, root + "login", method = "POST", request = "POST ${root}login HTTP/1.1\r\nContent-Type: application/x-www-form-urlencoded\r\n\r\nuser=x&pass=y")
            var loads = 0
            val engine = SitemapEngine { loads++; gz }; engine.enable()
            val result = engine.discover(fixture.origin, listOf(old, row, newest, post, sitemapHistory(8, root, "CONNECT")))
            check(loads == 1)
            val users = result.endpoints.single { it.path == "/api/users" && it.method == "GET" }
            check(users.status == 201 && users.parameters.map { it.name }.containsAll(listOf("name", "id")))
            check(users.sources.containsAll(setOf(SitemapEngine.Source.HISTORY, SitemapEngine.Source.HTML)))
            check(result.endpoints.single { it.path == "/page" }.parameters.any { it.name == "user" && it.kind == "JSON" })
            check(result.endpoints.single { it.path == "/login" && it.method == "POST" }.parameters.map { it.name }.toSet() == setOf("user", "pass"))
            check(result.endpoints.any { it.path == "/api/callback" && SitemapEngine.Source.JS_JSON in it.sources })
            check(result.endpoints.any { it.path == "/next" && SitemapEngine.Source.LOCATION in it.sources })
            check(result.endpoints.none { "evil" in it.url || it.path == "/escape" || it.method == "CONNECT" })
            val tree = result.tree()
            check(tree.count == result.endpoints.size && tree.directories.single { it.path == "/api/" }.count == 3)
            check(result.tree(SitemapEngine.Filter(keyword = "token")).count == 1)
        }
    }
    test("shared gzip, zlib/raw deflate, Brotli/Zstandard and decoded prefix bounds") {
        val text = "{\"path\":\"/api\"}"
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
        val deflate = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
        val raw = deflate.copyOfRange(2, deflate.size - 4)
        for ((encoding, bytes) in listOf("gzip" to gzip, "deflate" to deflate, "deflate" to raw))
            check(RepeaterClient.decodeDiscoveryBody("Content-Encoding: $encoding", bytes, 1024) == text)
        for (fixture in ResponseCompressionFixtures.all)
            check(RepeaterClient.decodeDiscoveryBody("Content-Encoding: ${fixture.encoding}", fixture.json, 1024) == ResponseCompressionFixtures.JSON)
        val bomb = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(ByteArray(2 * 1024 * 1024) { 65 }) } }.toByteArray()
        check(RepeaterClient.decodeDiscoveryBody("Content-Encoding: gzip", bomb, 1024 * 1024)?.length == 1024 * 1024)
        check(runCatching { RepeaterClient.decodeDiscoveryBody("Content-Encoding: unknown", gzip, 1024) }.isFailure)
    }
    test("newest 250 bodies only; older metadata retained and stale bodies fail closed") {
        SitemapFixture { 404 to "missing" }.use { fixture ->
            val rows = (1L..251L).map { sitemapHistory(it, fixture.origin.resolve("/h$it").toString()).copy(responseBodySpool = HistoryBodyRef(it, 1)) }
            val loaded = mutableListOf<Long>()
            val engine = SitemapEngine { loaded += it.offset; null }; engine.enable()
            val result = engine.discover(fixture.origin, rows)
            check(loaded.size == 250 && 1L !in loaded && loaded.first() == 251L)
            check(result.endpoints.size == 251)
        }
        SitemapFixture { 404 to "missing" }.use { fixture ->
            val directory = java.io.File("build/sitemap-spool-test").apply { mkdirs() }
            val spool = HistoryBodySpool(directory)
            try {
                val prefix = "<a href=\"/inside\">x</a>".toByteArray()
                val bytes = prefix + ByteArray(SitemapEngine.MAX_BODY - prefix.size) { 32 } + "<a href=\"/outside\">x</a>".toByteArray()
                val ref = spool.appendNow(bytes)
                val row = sitemapHistory(1, fixture.origin.resolve("/page").toString()).copy(responseBodySpool = ref, responseBodySpooling = true)
                val engine = SitemapEngine { spool.readPrefix(it, SitemapEngine.MAX_BODY) }; engine.enable()
                val result = engine.discover(fixture.origin, listOf(row))
                check(result.endpoints.any { it.path == "/inside" } && result.endpoints.none { it.path == "/outside" })
                spool.clearAsync()
                val staleEngine = SitemapEngine { spool.readPrefix(it, SitemapEngine.MAX_BODY) }; staleEngine.enable()
                check(staleEngine.discover(fixture.origin, listOf(row)).endpoints.map { it.path } == listOf("/page"))
            } finally { spool.purgeFilesNow() }
        }
    }
    test("baseline precedes paced probes; soft/actual 404 excluded; exact status retained without redirects") {
        SitemapFixture { path -> when {
            path == "/robots.txt" -> 200 to "Allow: /ok\nDisallow: /auth\nAllow: /redirect\nAllow: /missing\nAllow: /soft\n"
            path == "/ok" -> 201 to "created"
            path == "/auth" -> 403 to "forbidden"
            path == "/redirect" -> 302 to "redirect"
            path == "/missing" -> 404 to "real missing"
            else -> 200 to "missing $path"
        } }.use { fixture ->
            val engine = SitemapEngine(); engine.enable()
            val history = listOf(sitemapHistory(1, fixture.origin.resolve("/auth").toString(), status = 200))
            val result = engine.discover(fixture.origin, history)
            check(result.endpoints.mapNotNull { it.status?.let { status -> it.path to status } }.toMap() ==
                mapOf("/auth" to 200, "/ok" to 201, "/redirect" to 302)) { result }
            val auth = result.endpoints.single { it.path == "/auth" }
            check(auth.historyStatus == 200 && auth.robotsStatus == 403 && auth.displayedStatuses.toSet() ==
                setOf(SitemapEngine.Source.HISTORY to 200, SitemapEngine.Source.ROBOTS to 403))
            check(SitemapEngine.Filter(statuses = setOf(4)).matches(auth))
            check(result.endpoints.all { SitemapEngine.Source.ROBOTS in it.sources })
            check(auth.sources == setOf(SitemapEngine.Source.HISTORY, SitemapEngine.Source.ROBOTS))
            val calls = fixture.requests.toList()
            check(calls.size == 7 && calls[0].first == "/robots.txt" && calls[1].first.startsWith("/.t4x-missing-"))
            check(calls.drop(1).zipWithNext().all { (a, b) -> b.second - a.second >= 100_000_000 })
            check(calls.none { it.first == "/redirect-destination" } && engine.pendingProbeCount == 0)
            val updated = engine.ingest(history + sitemapHistory(2, fixture.origin.resolve("/auth").toString(), status = 404))
                .endpoints.single { it.path == "/auth" }
            check(updated.historyStatus == 404 && updated.robotsStatus == 403 && auth.historyStatus == 200)
            check(!SitemapEngine.Filter(hideHistory404 = true).matches(updated))
        }
    }
    test("robots failures preserve History and network bodies stay bounded") {
        SitemapFixture { path -> if (path == "/robots.txt") 503 to "unavailable" else 200 to "x" }.use { fixture ->
            val engine = SitemapEngine(); engine.enable()
            check(engine.discover(fixture.origin, listOf(sitemapHistory(1, fixture.origin.resolve("/known").toString()))).endpoints.size == 1)
            check(fixture.requests.size == 1)
        }
        // A robots body larger than 256 KiB must not admit its trailing path.
        SitemapFixture { path -> if (path == "/robots.txt") 200 to ("#" + "x".repeat(SitemapEngine.MAX_ROBOTS) + "\nAllow: /tail") else 200 to "x" }.use { fixture ->
            val engine = SitemapEngine(); engine.enable()
            check(engine.discover(fixture.origin, emptyList()).endpoints.isEmpty() && fixture.requests.size == 1)
        }
    }
    test("filters compose; parameter/source search and method-preserving unsent drafts") {
        val row = SitemapEngine.Endpoint("https://example.test:8443/api?q=1", "POST", 403, "application/json",
            setOf(SitemapEngine.Parameter("token", "JSON")), setOf(SitemapEngine.Source.HISTORY))
        check(SitemapEngine.Filter(keyword = "TOKEN", sources = setOf(SitemapEngine.Source.HISTORY), statuses = setOf(4), hasParams = true).matches(row))
        check(!SitemapEngine.Filter(statuses = setOf(2)).matches(row) && !SitemapEngine.Filter(sources = setOf(SitemapEngine.Source.ROBOTS)).matches(row))
            check(!SitemapEngine.Filter(hideHistory404 = true).matches(row.copy(status = 404)))
            check(SitemapEngine.Filter(hideHistory404 = true).matches(row.copy(status = 404, sources = setOf(SitemapEngine.Source.HTML))))
            check(SitemapEngine.Filter(hideHistory404 = true).matches(row.copy(status = 404, historyStatus = 200,
                sources = setOf(SitemapEngine.Source.HISTORY, SitemapEngine.Source.ROBOTS))))
            check(!SitemapEngine.Filter(hideHistory404 = true).matches(row.copy(status = 200, historyStatus = 404)))
        check(!SitemapEngine.Filter(hideStatic = true).matches(row.copy(url = "https://example.test/a.png")))
        check(!SitemapEngine.Filter(hideJs = true).matches(row.copy(url = "https://example.test/a", mime = "text/javascript")))
        check(!SitemapEngine.Filter(hasParams = true).matches(row.copy(parameters = emptySet())))
        val (draft, scheme) = SitemapEngine.repeaterDraft(row)
        check(scheme == "https" && draft.startsWith("POST https://example.test:8443/api?q=1 HTTP/1.1\r\n"))
        check(PlainHttpRequest.parse(draft.toByteArray(), scheme) != null && draft.endsWith("\r\n\r\n"))
        val plain = SitemapEngine.repeaterDraft(row.copy(url = "http://example.test/"))
        check(plain.second == "http" && PlainHttpRequest.parse(plain.first.toByteArray(), "http") != null)
    }
    test("OFF cancels pending probes immediately during active network read") {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        SitemapFixture { path ->
            if (path == "/robots.txt") 200 to "Allow: /a\nAllow: /b"
            else { reading.countDown(); release.await(3, TimeUnit.SECONDS); 200 to "missing" }
        }.use { fixture ->
            val engine = SitemapEngine(); engine.enable()
            val finished = CountDownLatch(1)
            val worker = Thread { try { runCatching { engine.discover(fixture.origin, emptyList()) } } finally { finished.countDown() } }
            worker.start()
            try {
                check(reading.await(3, TimeUnit.SECONDS) && engine.pendingProbeCount == 2)
                val before = System.nanoTime(); engine.cancel()
                check(System.nanoTime() - before < 250_000_000 && !engine.isEnabled && engine.pendingProbeCount == 0)
            } finally { release.countDown() }
            check(finished.await(4, TimeUnit.SECONDS)); worker.join(1000)
            check(fixture.requests.size == 2)
        }
    }
    test("progress is immutable and live deltas arrive during blocked robots reads") {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        SitemapFixture { path ->
            if (path == "/robots.txt") { reading.countDown(); release.await(3, TimeUnit.SECONDS) }
            404 to "missing"
        }.use { fixture ->
            var loads = 0
            val progress = java.util.Collections.synchronizedList(mutableListOf<SitemapSnapshot>())
            val engine = SitemapEngine { loads++; "<a href='/mined'>ok</a>".toByteArray() }
            engine.enable(); engine.begin(fixture.origin) { progress += it }
            val pending = sitemapHistory(1, fixture.origin.resolve("/page").toString(), status = 0)
                .copy(responseBodySpooling = true)
            engine.ingest(listOf(pending))
            val early = progress.last()
            check(early.endpoints.single().path == "/page")
            val network = Thread { engine.probeRobots() }.apply { start() }
            try {
                check(reading.await(2, TimeUnit.SECONDS))
                val completed = pending.copy(status = 201, responseBodySpooling = false, responseBodySpool = HistoryBodyRef(0, 24))
                val newest = sitemapHistory(2, fixture.origin.resolve("/api/v1/users").toString(), status = 403)
                engine.ingest(listOf(completed, newest))
                check(loads == 1 && engine.snapshot().endpoints.any { it.path == "/mined" })
                check(engine.snapshot().endpoints.single { it.path == "/page" }.historyStatus == 201)
                val size = progress.size
                repeat(3) { engine.ingest(listOf(completed, newest)) }
                check(loads == 1 && progress.size == size)
                val requestCompleted = completed.copy(request = "GET ${completed.target} HTTP/1.1\r\nContent-Type: application/json\r\n\r\n{\"token\":1,\"path\":\"/from-request\"}")
                engine.ingest(listOf(requestCompleted, newest))
                check(loads == 1 && engine.snapshot().endpoints.any { it.path == "/from-request" })
                check(engine.snapshot().endpoints.single { it.path == "/page" }.parameters.any { it.name == "token" })
                val later = sitemapHistory(3, completed.target, status = 202)
                engine.ingest(listOf(requestCompleted, newest, later, sitemapHistory(4, "https://other.test/outside"),
                    sitemapHistory(5, fixture.origin.resolve("/opaque").toString(), "CONNECT")))
                check(engine.snapshot().endpoints.single { it.path == "/page" }.historyStatus == 202)
                check(engine.snapshot().endpoints.none { it.path in setOf("/outside", "/opaque") })
                val redirected = later.copy(responseHeaders = "HTTP/1.1 202 Accepted\r\nLocation: /later-location\r\n")
                engine.ingest(listOf(requestCompleted, newest, redirected))
                check(engine.snapshot().endpoints.any { it.path == "/later-location" && SitemapEngine.Source.LOCATION in it.sources })
                engine.ingest(listOf(requestCompleted), generation = 1)
                check(loads == 2) // A replaced History generation revalidates retained IDs.
                check(early.endpoints.size == 1 && early.endpoints.single().status == null)
                check(runCatching { (early.endpoints as MutableList).clear() }.isFailure)
                check(runCatching { (early.endpoints.single().sources as MutableSet).clear() }.isFailure)
            } finally { release.countDown(); network.join(4000); engine.cancel() }
            check(!network.isAlive)
            check(progress.zipWithNext().all { (a, b) -> b.revision > a.revision })
            val publications = progress.size
            check(runCatching { engine.ingest(listOf(pending)) }.isFailure && progress.size == publications)
        }
    }
    test("recursive folders retain directory endpoints, methods and filtered counts") {
        val paths = listOf("/", "/api", "/api/", "/api/v1/users", "/api/v1/users/42", "/assets/app.js")
        val entries = paths.map { SitemapEngine.Endpoint("https://example.test$it", sources = setOf(SitemapEngine.Source.HTML)) } +
            SitemapEngine.Endpoint("https://example.test/api", method = "POST")
        val result = SitemapEngine.Result("https://example.test/", entries, emptyList())
        val tree = result.tree()
        check(tree.count == 7 && tree.endpoints.single().path == "/")
        val api = tree.directories.single { it.path == "/api/" }
        check(api.count == 5 && api.endpoints.map { it.key }.toSet() == setOf("GET /api", "POST /api", "GET /api/"))
        val users = api.directories.single().directories.single()
        check(users.path == "/api/v1/users/" && users.count == 2)
        check(users.endpoints.any { it.path == "/api/v1/users" } && users.directories.isEmpty())
        check(users.endpoints.size == 2) // Both the endpoint and its leaf child occupy this folder.
        check(result.tree(SitemapEngine.Filter(keyword = "42")).count == 1)
    }
    test("each accepted robots hit publishes before the next probe finishes") {
        val secondProbe = CountDownLatch(1)
        val release = CountDownLatch(1)
        SitemapFixture { path -> when {
            path == "/robots.txt" -> 200 to "Allow: /first\nAllow: /second"
            path == "/first" -> 201 to "created"
            path == "/second" -> { secondProbe.countDown(); release.await(3, TimeUnit.SECONDS); 403 to "forbidden" }
            else -> 404 to "missing"
        } }.use { fixture ->
            val firstPublished = CountDownLatch(1)
            val engine = SitemapEngine(); engine.enable()
            engine.begin(fixture.origin) { if (it.endpoints.any { row -> row.path == "/first" }) firstPublished.countDown() }
            val worker = Thread { engine.probeRobots() }.apply { start() }
            try { check(secondProbe.await(3, TimeUnit.SECONDS)); check(firstPublished.count == 0L) }
            finally { release.countDown(); worker.join(4000); engine.cancel() }
            check(engine.snapshot().endpoints.size == 2 && !worker.isAlive)
        }
    }
    println("PASS $count Sitemap groups")
}
