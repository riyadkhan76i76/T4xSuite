package dev.t4xsuite.tests

import dev.t4xsuite.core.H2Event
import dev.t4xsuite.core.H2Head
import dev.t4xsuite.core.H2Session
import dev.t4xsuite.core.NativeProtocols
import dev.t4xsuite.core.WsDirection
import dev.t4xsuite.core.WsEvent
import dev.t4xsuite.core.WsSession
import dev.t4xsuite.proxy.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory

fun runProxyRegressions(test: (String, () -> Unit) -> Unit) {
    test("editor accepts Android LF headers and recalculates POST length") {
        val original = "POST https://example.test/a HTTP/1.1\r\nHost: example.test\r\nContent-Length: 1\r\n\r\nx"
        val edit = original.replace("\r\n", "\n").replace("\n\nx", "\n\nlonger body")
        val prepared = HttpMessageEditor.request(edit, original)
        check(prepared.contains("Content-Length: 11\r\n"))
        check(PlainHttpRequest.validEdited(prepared, original))
        check(prepared.endsWith("longer body"))
    }
    test("editor accepts same-origin relative paths and preserves body bytes") {
        val original = "PUT https://example.test:8443/a HTTP/1.1\r\nHost: example.test:8443\r\nContent-Length: 1\r\n\r\nx"
        val candidate = "PUT /b?q=2 HTTP/1.1\nHost: example.test:8443\n\na\r\nb\n"
        val wire = HttpMessageEditor.request(candidate, original)
        check(wire.startsWith("PUT https://example.test:8443/b?q=2 HTTP/1.1\r\n"))
        check(wire.endsWith("a\r\nb\n"))
        check(wire.contains("Content-Length: 5\r\n"))
    }
    test("editor rejects host changes, duplicate or incomplete framing and lossy Unicode") {
        val original = "GET https://example.test/a HTTP/1.1\r\nHost: example.test\r\n\r\n"
        val invalid = listOf(
            original.replace("example.test", "elsewhere.test"),
            original.replace("https://", "http://"),
            original.replace("Host: example.test", "Host: example.test\r\nContent-Length: 0\r\nContent-Length: 0"),
            original.replace("Host: example.test", "Host: example.test\r\nTransfer-Encoding: chunked"),
            original + "🙂",
            original.replace("HTTP/1.1", "HTTP/2"),
        )
        invalid.forEach { candidate -> check(runCatching { HttpMessageEditor.request(candidate, original) }.isFailure) }
    }
    test("relative or invalid-port raw requests fail closed without throwing") {
        listOf("/path", "http://example.test:0/", "http://example.test:65536/").forEach { url ->
            val raw = "GET $url HTTP/1.1\r\nHost: example.test\r\n\r\n"
            check(PlainHttpRequest.parse(raw.toByteArray(), null) == null)
        }
    }
    test("unchanged HTTPS Forward is one-shot and keeps original bytes") {
        val raw = "GET https://example.test/a HTTP/1.1\r\nHost: example.test\r\n\r\n"
        val row = ProxyExchange(1, "GET", "https://example.test/a", true, "now", ExchangeState.PAUSED, request = raw)
        val paused = InterceptedRequest(row, raw)
        check(paused.isPending)
        check(paused.continueOriginal())
        check(!paused.isPending)
        check(!paused.continueOriginal())
        check((paused.await() as Decision.Forward).request == raw)
    }
    test("inline response editor normalizes LF and updates body length") {
        val raw = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
        val row = ProxyExchange(1, "GET", "http://example.test/a", false, "now", ExchangeState.PAUSED)
        val paused = InterceptedResponse(row, raw)
        check(paused.continueWith(HttpMessageEditor.response("HTTP/1.1 200 OK\nContent-Length: 2\n\nupdated")))
        check(!paused.isPending)
        check((paused.await() as ResponseDecision.Forward).response.endsWith("Content-Length: 7\r\n\r\nupdated"))
    }
    test("HTTPS inspection forwards unchanged traffic instead of Invalid edited request") {
        withHttpsFixture(inspect = true) { proxy, port, received ->
            val response = sendThroughProxy(httpsRequest(port), proxy.port)
            check(response.contains("200 OK") && response.endsWith("fixture javascript")) { response }
            check(received.get().startsWith("GET /page?q=1 HTTP/1.1"))
            val row = proxy.history().first { it.method == "GET" }
            check(row.request.startsWith("GET https://"))
        }
    }
    test("HTTPS inline edit forwards canonical request and updates history") {
        withHttpsFixture(inspect = true, intercept = { pending ->
            val edited = pending.exchange.request.replace("GET ", "PUT ")
                .replace("/page?q=1", "/edited").replace("\r\n", "\n") + "payload"
            check(pending.continueWith(HttpMessageEditor.request(edited, pending.exchange.request)))
        }) { proxy, port, received ->
            val response = sendThroughProxy(httpsRequest(port), proxy.port)
            check(response.endsWith("fixture javascript")) { response }
            check(received.get().startsWith("PUT /edited HTTP/1.1")) { received.get() }
            check(received.get().contains("Content-Length: 7\r\n"))
            check(proxy.history().any { it.method == "PUT" && it.target.endsWith("/edited") && it.request.endsWith("payload") })
        }
    }
    test("HTTPS proxy supports an encrypted CONNECT tunnel") {
        withHttpsFixture(inspect = false) { proxy, port, received ->
            val result = sendThroughProxy(httpsRequest(port), proxy.port)
            check(result.endsWith("fixture javascript")) { result }
            check(received.get().startsWith("GET /page?q=1 HTTP/1.1"))
            check(proxy.history().all { it.method == "CONNECT" && it.request.isEmpty() })
        }
    }
    test("direct HTTPS Repeater rejects a trusted certificate for the wrong hostname") {
        withHttpsFixture(inspect = false, expectServerFailure = true) { proxy, port, _ ->
            val raw = httpsRequest(port).replace("localhost", "127.0.0.1")
            proxy.stop()
            check(runCatching { RepeaterClient.send(raw) }.isFailure)
        }
    }
    test("HTTP replay handles LF input and History is newest first") {
        ServerSocket(0).use { upstream ->
            val failure = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    repeat(2) {
                        upstream.accept().use { peer ->
                            peer.soTimeout = 5000
                            readFixtureRequest(peer)
                            peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                        }
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val proxy = LocalProxy(silentListener())
            proxy.start()
            try {
                repeat(2) { i ->
                    val authority = "127.0.0.1:${upstream.localPort}"
                    val raw = HttpMessageEditor.request("GET http://$authority/$i HTTP/1.1\nHost: $authority\n\n")
                    check(sendThroughProxy(raw, proxy.port).endsWith("ok"))
                }
                check(proxy.history().map { it.target.substringAfterLast('/') } == listOf("1", "0"))
                worker.join(5000)
                failure.get()?.let { throw AssertionError("HTTP fixture failed", it) }
            } finally { proxy.stop() }
        }
    }
    test("response interception preserves browser cookies and JavaScript response bytes") {
        ServerSocket(0).use { upstream ->
            val failure = AtomicReference<Throwable?>()
            val body = "<script>document.title='working';</script>"
            val worker = Thread {
                try {
                    upstream.accept().use { peer ->
                        peer.soTimeout = 5000
                        readFixtureRequest(peer)
                        peer.getOutputStream().write(("HTTP/1.1 200 OK\r\nSet-Cookie: session=fixture; HttpOnly\r\n" +
                            "Content-Type: text/html\r\nContent-Length: ${body.length}\r\n\r\n$body").toByteArray())
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val proxy = LocalProxy(object : LocalProxy.Listener {
                override fun changed() = Unit
                override fun waiting(request: InterceptedRequest) = Unit
                override fun waiting(response: InterceptedResponse) { check(response.continueOriginal()) }
            })
            proxy.start()
            proxy.setInterceptResponses(true)
            try {
                val authority = "127.0.0.1:${upstream.localPort}"
                val response = sendThroughProxy("GET http://$authority/page HTTP/1.1\r\nHost: $authority\r\n\r\n", proxy.port)
                check(response.contains("set-cookie: session=fixture; HttpOnly", true)) { response }
                check(response.endsWith(body)) { response }
                check(proxy.pendingResponses().isEmpty())
                worker.join(5000)
                failure.get()?.let { throw AssertionError("Response fixture failed", it) }
            } finally { proxy.stop() }
        }
    }
    test("turning interception off releases originals and clears pending cards") {
        val waiting = CountDownLatch(1)
        val holder = AtomicReference<InterceptedRequest>()
        val proxy = LocalProxy(object : LocalProxy.Listener {
            override fun changed() = Unit
            override fun waiting(request: InterceptedRequest) { holder.set(request); waiting.countDown() }
        })
        ServerSocket(0).use { upstream ->
            val worker = Thread {
                upstream.accept().use { peer ->
                    peer.soTimeout = 5000
                    readFixtureRequest(peer)
                    peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray())
                }
            }.apply { isDaemon = true; start() }
            proxy.start()
            proxy.setIntercept(true)
            try {
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 5000
                    val authority = "127.0.0.1:${upstream.localPort}"
                    client.getOutputStream().write("GET http://$authority/a HTTP/1.1\r\nHost: $authority\r\n\r\n".toByteArray())
                    check(waiting.await(5, TimeUnit.SECONDS))
                    check(proxy.pending().size == 1)
                    proxy.setIntercept(false)
                    check(proxy.pending().isEmpty())
                    check(!holder.get().isPending)
                    check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).endsWith("ok"))
                }
                worker.join(5000)
            } finally { proxy.stop() }
        }
    }
    test("direct HTTPS Repeater works with proxy stopped and inspection enabled") {
        withHttpsFixture(inspect = true) { proxy, port, received ->
            proxy.setIntercept(true)
            proxy.setInterceptResponses(true)
            proxy.stop()
            val response = RepeaterClient.send(httpsRequest(port))
            check(response.endsWith("fixture javascript")) { response }
            check(received.get().startsWith("GET /page?q=1 HTTP/1.1"))
            check(proxy.history().isEmpty() && proxy.pending().isEmpty())
        }
    }
    test("direct HTTPS Repeater ignores running proxy interception") {
        withHttpsFixture(inspect = true) { proxy, port, _ ->
            proxy.setIntercept(true)
            proxy.setInterceptResponses(true)
            check(RepeaterClient.send(httpsRequest(port)).endsWith("fixture javascript"))
            check(proxy.history().isEmpty() && proxy.pending().isEmpty() && proxy.pendingResponses().isEmpty())
        }
    }
    test("direct HTTPS Repeater rejects an untrusted certificate") {
        val systemContext = SSLContext.getDefault()
        withHttpsFixture(inspect = false, expectServerFailure = true) { proxy, port, _ ->
            proxy.stop()
            val testContext = SSLContext.getDefault()
            try {
                SSLContext.setDefault(systemContext)
                check(runCatching { RepeaterClient.send(httpsRequest(port)) }.isFailure)
            } finally { SSLContext.setDefault(testContext) }
        }
    }
    requestQueueRegressions(test)
    interceptRuleRegressions(test)
    inspectedPostRegressions(test)
    responseInterceptionRegressions(test)
    uploadRegressions(test)
    streamingUploadRegressions(test)
    webSocketRegressions(test)
    runRepeaterRegressions(test)
}

private fun interceptRuleRegressions(test: (String, () -> Unit) -> Unit) {
    test("intercept rules disabled and empty includes preserve admission") {
        check(InterceptRuleConfig().matches("OPTIONS", "https://example.test/a.css", "image/png"))
        check(InterceptRuleConfig(enabled = true, excludeExtensions = emptyList()).matches("HEAD", "https://example.test/a", null))
    }
    test("intercept scope includes exclusions wildcard and case insensitive regex") {
        for (mode in InterceptPatternMode.entries) {
            val include = when (mode) {
                InterceptPatternMode.SUBSTRING -> "example.test"
                InterceptPatternMode.WILDCARD -> "*.example.test"
                InterceptPatternMode.REGEX -> "^api\\.example\\.test$"
            }
            val config = InterceptRuleConfig(true, InterceptScope.HOST, mode, listOf(include), listOf("blocked.example.test"))
            check(config.validate() == null)
            check(config.matches("GET", "https://API.example.test/api?q=.css", null))
            check(!config.matches("GET", "https://blocked.example.test/api", null))
            check(!config.matches("GET", "https://other.test/api?example.test", null))
        }
        val urls = InterceptRuleConfig(enabled = true, includePatterns = listOf("/api", "/auth"), excludePatterns = listOf("logout"))
        check(urls.matches("GET", "https://example.test/auth", null))
        check(!urls.matches("GET", "https://example.test/api/logout", null))
        check(InterceptRuleConfig(patternMode = InterceptPatternMode.REGEX, includePatterns = listOf("[")).validate() != null)
    }
    test("intercept extensions ignore query and fragment and static defaults reset") {
        val config = InterceptRuleConfig(enabled = true, includeExtensions = listOf(".json", "HTML"))
        check(config.matches("GET", "https://example.test/a.JSON?x=.css#png", null))
        check(!config.matches("GET", "https://example.test/a.css?x=.json", null))
        check(!config.matches("GET", "https://example.test/no-extension", null))
        for (extension in InterceptRuleConfig.DEFAULT_STATIC_EXTENSIONS)
            check(!InterceptRuleConfig(enabled = true).matches("GET", "https://example.test/a.$extension", null))
        check(InterceptRuleConfig(enabled = true, excludeExtensions = emptyList()).matches("GET", "https://example.test/a.css", null))
    }
    test("intercept glob anchors question marks and regex work limits skip interception") {
        val glob = InterceptRuleConfig(enabled = true, patternMode = InterceptPatternMode.WILDCARD,
            includePatterns = listOf("https://*.test/api/?"), excludePatterns = listOf("*/api/x"))
        check(glob.matches("GET", "https://example.test/api/y", null))
        check(!glob.matches("GET", "https://example.test/api/x", null))
        check(!glob.matches("GET", "https://example.test/api/yy", null))
        val expensive = InterceptRuleConfig(enabled = true, patternMode = InterceptPatternMode.REGEX,
            excludePatterns = listOf("(a+)+$"))
        check(!expensive.matches("GET", "https://example.test/" + "a".repeat(12_000) + "!", null))
        check(InterceptRuleConfig(includePatterns = List(129) { "a" }).validate() != null)
        check(InterceptRuleConfig(includePatterns = listOf("a".repeat(513))).validate() != null)
    }
    test("intercept MIME and method filters compose and missing request type passes") {
        val config = InterceptRuleConfig(enabled = true, mimeTypes = listOf("application/json", "text/*"), methods = listOf("GET", "POST"))
        check(config.matches("GET", "https://example.test/api", null))
        check(config.matches("post", "https://example.test/api", "Application/JSON; charset=utf-8"))
        check(config.matches("GET", "https://example.test/api", "text/html", response = true))
        check(!config.matches("PUT", "https://example.test/api", "application/json"))
        check(!config.matches("GET", "https://example.test/api", "image/png", response = true))
        check(!config.matches("GET", "https://example.test/api", null, response = true))
        check(InterceptRuleConfig(methods = listOf("CONNECT")).validate() != null)
    }
    test("intercept snapshots detach collections and private Gson round trips") {
        val includes = mutableListOf("/api")
        val config = InterceptRuleConfig(enabled = true, includePatterns = includes).snapshot()
        includes.clear()
        check(config.includePatterns == listOf("/api"))
        check(runCatching { (config.includePatterns as MutableList<String>).clear() }.isFailure)
        val gson = com.google.gson.Gson()
        check(gson.fromJson(gson.toJson(config), InterceptRuleConfig::class.java).snapshot() == config)
        check(runCatching { gson.fromJson("{\"scope\":null}", InterceptRuleConfig::class.java).snapshot() }.isFailure)
    }
    test("LocalProxy nonmatches auto-forward without consuming a request number") {
        RequestQueueFixture().use { fixture ->
            fixture.proxy.interceptRules = InterceptRuleConfig(enabled = true, includePatterns = listOf("/api"))
            check(fixture.send("/static.css").getInputStream().readBytes().toString(Charsets.ISO_8859_1).endsWith("ok"))
            check(fixture.waiting.isEmpty() && fixture.proxy.pending().isEmpty())
            check(fixture.enqueue("/api").queueNumber == 1)
            fixture.proxy.resolveAllPaused(drop = true)
            fixture.proxy.interceptRules = InterceptRuleConfig(enabled = false, includePatterns = listOf("never"))
            check(fixture.enqueue("/static.css").queueNumber == 1)
        }
    }
    test("LocalProxy evaluates response MIME immediately before queueing") {
        RequestQueueFixture().use { fixture ->
            fixture.proxy.setInterceptResponses(true)
            fixture.proxy.interceptRules = InterceptRuleConfig(enabled = true, mimeTypes = listOf("application/json"))
            val request = fixture.enqueue("/api") // Missing request Content-Type must pass.
            check(request.continueOriginal())
            check(fixture.clients.last().getInputStream().readBytes().toString(Charsets.ISO_8859_1).endsWith("ok"))
            check(fixture.responses.isEmpty() && fixture.proxy.pendingResponses().isEmpty())
            fixture.proxy.interceptRules = InterceptRuleConfig(enabled = true, mimeTypes = listOf("text/*"))
            check(fixture.enqueue("/api").continueOriginal())
            val response = checkNotNull(fixture.responses.poll(5, TimeUnit.SECONDS))
            check(response.isPending && response.continueOriginal())
        }
    }
    test("LocalProxy composes real host method and request Content-Type admission") {
        RequestQueueFixture().use { fixture ->
            fixture.proxy.interceptRules = InterceptRuleConfig(enabled = true, scope = InterceptScope.HOST,
                includePatterns = listOf("127.0.0.1"), mimeTypes = listOf("application/json"), methods = listOf("POST"))
            for ((method, mime) in listOf("PUT" to "application/json", "POST" to "image/png")) {
                val client = fixture.send("/api", method, mime)
                check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).endsWith("ok"))
                check(fixture.waiting.isEmpty())
            }
            fixture.send("/api", "POST", "application/json; charset=utf-8")
            val request = checkNotNull(fixture.waiting.poll(5, TimeUnit.SECONDS))
            check(request.queueNumber == 1 && request.drop())
        }
    }
    test("LocalProxy matches the final Match and Replace request and response headers") {
        RequestQueueFixture().use { fixture ->
            fixture.proxy.interceptRules = InterceptRuleConfig(enabled = true, mimeTypes = listOf("application/json"))
            fixture.proxy.matchReplaceRules = listOf(
                MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_HEADER, match = "", replace = "Content-Type: application/json"),
                MatchReplaceRule(enabled = true, type = MatchReplaceType.RESPONSE_HEADER, match = "Content-Type: text/plain", replace = "Content-Type: application/json"))
            fixture.proxy.setInterceptResponses(true)
            fixture.send("/api")
            val request = checkNotNull(fixture.waiting.poll(5, TimeUnit.SECONDS))
            check("Content-Type: application/json" in request.rawRequest && request.continueOriginal())
            val response = checkNotNull(fixture.responses.poll(5, TimeUnit.SECONDS))
            check("Content-Type: application/json" in response.rawResponse && response.continueOriginal())
        }
    }
    for (drop in listOf(false, true)) test("atomic mixed bulk drop=$drop resolves originals once and restarts request numbering") {
        RequestQueueFixture().use { fixture ->
            fixture.proxy.setInterceptResponses(true)
            check(fixture.enqueue("/response").continueOriginal())
            val response = checkNotNull(fixture.responses.poll(5, TimeUnit.SECONDS))
            val requests = (1..3).map { fixture.enqueue("/api$it") }
            val wires = requests.map { it.rawRequest }
            val responseWire = response.rawResponse
            check(fixture.proxy.resolveAllPaused(drop) == 4)
            check(requests.all { !it.isPending && !it.drop() } && !response.isPending && !response.drop())
            if (drop) {
                check(requests.all { it.await() == Decision.Drop } && response.await() == ResponseDecision.Drop)
            } else {
                check(requests.map { (it.await() as Decision.Forward).request } == wires)
                check((response.await() as ResponseDecision.Forward).response == responseWire)
            }
            check(fixture.proxy.pending().isEmpty())
            // Forwarded requests may subsequently create new responses, outside the batch snapshot.
            fixture.proxy.setInterceptResponses(false)
            check(fixture.proxy.pendingResponses().isEmpty())
            check(fixture.enqueue("/fresh").queueNumber == 1)
            check(fixture.proxy.resolveAllPaused(drop = true) == 1)
            check(fixture.proxy.resolveAllPaused(drop = true) == 0)
        }
    }
    test("bulk races individual decisions and concurrent admission without duplicate completion") {
        RequestQueueFixture().use { fixture ->
            val originals = (1..8).map { fixture.enqueue("/original$it") }
            val start = CountDownLatch(1)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
            try {
                val bulk = pool.submit<Int> { start.await(); fixture.proxy.resolveAllPaused(drop = true) }
                val individual = pool.submit { start.await(); originals.forEach { it.drop() } }
                val admission = pool.submit<Socket> { start.await(); fixture.send("/concurrent") }
                start.countDown()
                bulk.get(5, TimeUnit.SECONDS); individual.get(5, TimeUnit.SECONDS); admission.get(5, TimeUnit.SECONDS)
                val concurrent = checkNotNull(fixture.waiting.poll(5, TimeUnit.SECONDS))
                check(originals.all { !it.isPending && it.await() == Decision.Drop })
                if (concurrent.isPending) {
                    check(concurrent.queueNumber == 1)
                    check(fixture.proxy.pending() == listOf(concurrent))
                } else check(concurrent.await() == Decision.Drop)
                fixture.proxy.resolveAllPaused(drop = true)
                check(fixture.enqueue("/fresh").queueNumber == 1)
            } finally { pool.shutdownNow() }
        }
    }
    test("bulk Forward resolves captured HTTP1.0 originals without applying the HTTP1.1 edit validator") {
        RequestQueueFixture(responseVersion = "HTTP/1.0").use { fixture ->
            fixture.proxy.setInterceptResponses(true)
            check(fixture.enqueue("/response").continueOriginal())
            val response = checkNotNull(fixture.responses.poll(5, TimeUnit.SECONDS))
            check(response.rawResponse.startsWith("HTTP/1.0 200"))
            val request = fixture.enqueue("/request")
            check(fixture.proxy.resolveAllPaused(drop = false) == 2)
            fixture.proxy.setInterceptResponses(false)
            check(!request.isPending && !response.isPending)
            check((response.await() as ResponseDecision.Forward).response == response.rawResponse)
            check(fixture.clients.first().getInputStream().readBytes().toString(Charsets.ISO_8859_1) == response.rawResponse)
            check(fixture.proxy.pending().isEmpty() && fixture.proxy.pendingResponses().isEmpty())
            check(fixture.enqueue("/fresh").queueNumber == 1)
        }
    }
}

private fun inspectedPostRegressions(test: (String, () -> Unit) -> Unit) {
    test("paused POST snapshot survives History mutation and remains the edit validation baseline") {
        val raw = "POST https://example.test/api HTTP/1.1\r\nHost: example.test\r\nContent-Length: 7\r\n\r\na=1&b=2"
        val row = ProxyExchange(1, "POST", "https://example.test/api", true, "now", ExchangeState.PAUSED, request = raw)
        val paused = InterceptedRequest(row, raw)
        row.request = raw.substringBefore("\r\n\r\n") + "\r\n\r\n"
        check(paused.rawRequest == raw)
        val edited = HttpMessageEditor.request(paused.rawRequest.replace("a=1&b=2", "a=longer&b=2"), paused.rawRequest)
        check(paused.continueWith(edited))
        check((paused.await() as Decision.Forward).request.endsWith("a=longer&b=2"))
    }
    test("manual decision timeout covers 120s and restores normal socket timeout on success and failure") {
        val proxy = LocalProxy(silentListener())
        val wait = LocalProxy::class.java.getDeclaredMethod("withInterceptionTimeout", Socket::class.java, kotlin.jvm.functions.Function0::class.java)
            .apply { isAccessible = true }
        Socket().use { browser ->
            browser.soTimeout = 15_000
            val decision = { check(browser.soTimeout >= 120_000); "forward" }
            check(wait.invoke(proxy, browser, decision) == "forward")
            check(browser.soTimeout == 15_000)
            val failed = { check(browser.soTimeout >= 120_000); error("cancelled wait") }
            check(runCatching { wait.invoke(proxy, browser, failed) }.isFailure)
            check(browser.soTimeout == 15_000)
        }
    }
    for (form in listOf(false, true)) for (chunked in listOf(false, true)) for (edit in listOf(false, true)) {
        test("split TLS POST waits for full ${if (form) "form" else "JSON"} body, ${if (edit) "edited" else "unchanged"} Forward and keep-alive (chunked=$chunked)") {
            // One exact-limit entity crosses many TLS records and exercises the complete preview snapshot.
            val padding = if (!form && !chunked && !edit) "x".repeat(PlainHttpRequest.MAX_BODY - 12) else "x".repeat(20_000)
            val body = if (form) "name=alice&note=a%2Bb%0D%0A&padding=$padding" else "{\"value\":\"$padding\"}"
            if (!form && !chunked && !edit) check(body.length == PlainHttpRequest.MAX_BODY)
            val forwarded = if (edit) body.replace("xxx", "edited-value\r\n\u00e9") else body
            val responseBody = "<html><script>window.loaded=true;</script>" + "response-\u00e9".repeat(10_000) + "</html>"
            val pending = java.util.concurrent.LinkedBlockingQueue<InterceptedRequest>()
            val connections = java.util.concurrent.atomic.AtomicInteger()
            val dials = java.util.concurrent.atomic.AtomicInteger()
            val idleClosed = CountDownLatch(1)
            val directory = java.nio.file.Files.createTempDirectory(java.io.File("build").toPath(), "inspected-post-").toFile()
            try {
                withHttpsFixture(inspect = true, intercept = { pending.add(it) }, spoolDirectory = directory,
                    serverExchanges = 2, serverExchange = { peer ->
                        when (connections.incrementAndGet()) {
                            1 -> {
                                val received = readFixtureRequest(peer)
                                check(received.startsWith("POST /api HTTP/1.1\r\n"))
                                check(received.substringAfter("\r\n\r\n") == forwarded)
                                check("Content-Length: ${forwarded.length}\r\n" in received)
                                check("Transfer-Encoding:" !in received && "Trailer:" !in received)
                                peer.getOutputStream().apply {
                                    write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${responseBody.length}\r\n\r\n".toByteArray())
                                    val bytes = responseBody.toByteArray(Charsets.ISO_8859_1)
                                    for (offset in bytes.indices step 4093) { write(bytes, offset, minOf(4093, bytes.size - offset)); flush() }
                                }
                                check(peer.getInputStream().read() == -1) { "Origin connection held during the next pause" }
                                idleClosed.countDown()
                            }
                            2 -> {
                                val next = readFixtureRequest(peer)
                                check(next.startsWith("POST /next HTTP/1.1") && next.endsWith("second=body"))
                                peer.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nsecond".toByteArray()); flush() }
                                check(readFixtureRequest(peer).startsWith("GET /last HTTP/1.1"))
                                peer.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nlast".toByteArray()); flush() }
                            }
                            else -> error("Unexpected POST replay or extra origin connection")
                        }
                    }) { proxy, port, _ ->
                    proxy.setSocketProtector { dials.incrementAndGet(); true }
                    withInspectedBrowser(proxy, port) { browser ->
                        fun send(text: String) { browser.getOutputStream().apply { write(text.toByteArray(Charsets.ISO_8859_1)); flush() } }
                        val authority = "localhost:$port"
                        val framing = if (chunked) "Transfer-Encoding: chunked\r\nTrailer: X-End" else "Content-Length: ${body.length}"
                        send("POST /api HTTP/1.1\r\nHost: $authority\r\nContent-Type: ${if (form) "application/x-www-form-urlencoded" else "application/json"}\r\n$framing\r\n\r\n")
                        check(pending.poll(100, TimeUnit.MILLISECONDS) == null) { "Queued headers before body arrived" }
                        if (chunked) send("${body.length.toString(16)};part=one\r\n")
                        send(body.take(7))
                        check(pending.poll(100, TimeUnit.MILLISECONDS) == null) { "Queued a partial TLS upload" }
                        for (offset in 7 until body.length step 4093) send(body.substring(offset, minOf(body.length, offset + 4093)))
                        if (chunked) {
                            send("\r\n0\r\nX-End: intact\r\n")
                            check(pending.poll(100, TimeUnit.MILLISECONDS) == null) { "Queued before consuming trailers" }
                            send("\r\n")
                        }
                        val paused = checkNotNull(pending.poll(5, TimeUnit.SECONDS))
                        val snapshot = paused.rawRequest
                        check(snapshot.startsWith("POST https://$authority/api HTTP/1.1\r\n"))
                        check(snapshot.substringAfter("\r\n\r\n") == body)
                        check("Content-Length: ${body.length}\r\n" in snapshot)
                        check(proxy.pending() == listOf(paused) && dials.get() == 0)
                        if (!form && !chunked && !edit) {
                            // Real user think time exceeds the old browser/origin 15s timeout.
                            check(!CountDownLatch(1).await(16, TimeUnit.SECONDS))
                            check(paused.isPending && dials.get() == 0)
                        }
                        if (edit) {
                            val candidate = snapshot.substringBefore("\r\n\r\n").replace("\r\n", "\n") + "\n\n" + forwarded
                            check(paused.continueWith(HttpMessageEditor.request(candidate, snapshot)))
                        } else check(paused.continueOriginal())
                        check(!paused.continueOriginal())
                        check(readFixtureRequest(browser).substringAfter("\r\n\r\n") == responseBody) { "Truncated browser response" }
                        send("POST /next HTTP/1.1\r\nHost: $authority\r\nContent-Length: 11\r\n\r\nsecond=body")
                        val second = checkNotNull(pending.poll(5, TimeUnit.SECONDS))
                        check(idleClosed.await(5, TimeUnit.SECONDS))
                        check(dials.get() == 1 && second.rawRequest.endsWith("second=body"))
                        check(second.continueOriginal())
                        check(readFixtureRequest(browser).endsWith("\r\n\r\nsecond"))
                        proxy.setIntercept(false)
                        send("GET /last HTTP/1.1\r\nHost: $authority\r\nConnection: close\r\n\r\n")
                        check(readFixtureRequest(browser).endsWith("\r\n\r\nlast"))
                        check(browser.getInputStream().read() == -1)
                        check(dials.get() == 2 && connections.get() == 2)
                        check(paused.rawRequest == snapshot)
                        dev.t4xsuite.contracts.proxyhistory.waitUntil {
                            proxy.history().size == 3 && proxy.history().all { it.state == ExchangeState.FORWARDED && !it.requestBodySpooling && !it.responseBodySpooling }
                        }
                        val stored = proxy.history().single { it.target.endsWith("/api") }
                        check(stored.requestBodySpool != null && stored.request.endsWith("\r\n\r\n"))
                        check(proxy.materialize(stored).request.substringAfter("\r\n\r\n") == forwarded)
                        check(proxy.materialize(stored).responseBody.toString(Charsets.ISO_8859_1) == responseBody)
                        check(proxy.pending().isEmpty())
                    }
                }
            } finally { directory.deleteRecursively() }
        }
    }
}

private fun responseInterceptionRegressions(test: (String, () -> Unit) -> Unit) {
    fun gzip(bytes: ByteArray) = java.io.ByteArrayOutputStream().also { out ->
        java.util.zip.GZIPOutputStream(out).use { it.write(bytes) }
    }.toByteArray()
    fun compressedResponse(bytes: ByteArray, encoding: String, type: String = "application/json") =
        "HTTP/1.1 200 OK\r\nContent-Type: $type; charset=utf-8\r\nContent-Encoding: $encoding\r\nContent-Length: ${bytes.size}\r\n\r\n" +
            bytes.toString(Charsets.ISO_8859_1)
    test("intercept decoding supports aliases and deflate with exact original forwarding") {
        val bytes = "{\"ok\":true,\"message\":\"café 世界🙂\"}".toByteArray()
        val deflate = java.io.ByteArrayOutputStream().also { out -> java.util.zip.DeflaterOutputStream(out).use { it.write(bytes) } }.toByteArray()
        for ((encoding, encoded) in listOf("gzip" to gzip(bytes), "x-gzip" to gzip(bytes), "deflate" to deflate) +
            ResponseCompressionFixtures.all.map { it.encoding to it.json }) {
            val raw = compressedResponse(encoded, encoding)
            val view = HttpMessageEditor.interceptedResponse(raw)
            check(view.decoded && view.editable && "\n  \"ok\": true" in view.preview)
            check(view.forward() == raw && view.forward(view.editorText) == raw)
            check("[Display:" !in view.editorText)
            val changed = view.forward(view.editorText.replace("true", "false"))
            val body = changed.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            check("Content-Encoding:" !in changed && "Transfer-Encoding:" !in changed)
            check("Content-Length: ${body.size}\r\n" in changed && "false" in body.toString(Charsets.UTF_8))
            if (encoding in listOf("gzip", "x-gzip", "deflate")) check("café 世界🙂" in body.toString(Charsets.UTF_8))
        }
    }
    test("intercept corrupt unsupported and expansion-limit responses preserve raw editable bytes") {
        val overLimit = gzip(ByteArray(RepeaterClient.MAX_RESPONSE + 1) { 65 })
        for ((encoding, bytes) in listOf("gzip" to byteArrayOf(1, 2), "unknown" to byteArrayOf(3, 4), "gzip" to overLimit) +
            ResponseCompressionFixtures.all.map { it.encoding to it.json.copyOf(8) }) {
            val raw = compressedResponse(bytes, encoding)
            val view = HttpMessageEditor.interceptedResponse(raw)
            check(!view.decoded && view.editorText == raw && "hex view" in view.preview)
            check(view.forward(view.editorText) == raw)
        }
        val plain = "x".repeat(600 * 1024)
        val view = HttpMessageEditor.interceptedResponse(compressedResponse(gzip(plain.toByteArray()), "gzip", "text/plain"))
        check(view.decoded && view.editorText.substringAfter("\r\n\r\n") == plain)
        val rawPlain = "HTTP/1.1 200 OK\r\nContent-Length: ${plain.length}\r\n\r\n$plain"
        val rawView = HttpMessageEditor.interceptedResponse(rawPlain)
        check(rawView.editable && rawView.editorText == rawPlain && rawView.preview == rawPlain)
        val nativeAvailable = dev.t4xsuite.core.NativeCore.isAvailable.getAndSet(false)
        try {
            val raw = compressedResponse(ResponseCompressionFixtures.all.first().json, "br")
            val unavailable = HttpMessageEditor.interceptedResponse(raw)
            check(!unavailable.decoded && "hex view" in unavailable.preview && unavailable.forward(unavailable.editorText) == raw)
        } finally { dev.t4xsuite.core.NativeCore.isAvailable.set(nativeAvailable) }
    }
    test("intercept large encoded previews are bounded and cannot forward partial edits") {
        for ((encoding, bytes) in listOf("gzip" to gzip("readable prefix".repeat(30_000).toByteArray())) +
            ResponseCompressionFixtures.all.map { it.encoding to it.bomb }) {
            val raw = compressedResponse(bytes + ByteArray(600 * 1024) { 65 }, encoding, "text/plain")
            val view = HttpMessageEditor.interceptedResponse(raw)
            check(view.decoded && !view.editable && view.preview.length < WorkbenchTools.MAX_TEXT + PlainHttpRequest.MAX_HEAD)
            check(view.forward() == raw && view.forward(view.editorText) == raw)
            check(runCatching { view.forward(view.editorText + "edit") }.isFailure)
        }
    }
    test("decoded response edits remove encoding framing and count UTF-8 bytes") {
        val raw = compressedResponse(gzip("café".toByteArray()), "gzip", "text/plain").replace("charset=utf-8", "charset=iso-8859-1")
        val view = HttpMessageEditor.interceptedResponse(raw)
        val changed = view.forward("HTTP/1.1 200 OK\nContent-Encoding: br\nTransfer-Encoding: chunked\n" +
            "Content-Length: 999\nContent-Type: text/plain; charset=iso-8859-1\n\ncafé 世界🙂")
        val body = changed.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
        check(body.contentEquals("café 世界🙂".toByteArray(Charsets.UTF_8)))
        check("Content-Length: ${body.size}\r\n" in changed && "charset=utf-8" in changed)
        check("Content-Encoding" !in changed && "Transfer-Encoding" !in changed)
        check(runCatching { view.forward(view.editorText + "x".repeat(PlainHttpRequest.MAX_BODY)) }.isFailure)
    }
    for (encoding in listOf("br", "gzip")) for (html in listOf(false, true))
        for (tls in listOf(false, true)) for (chunked in listOf(false, true)) for (action in listOf("queue", "unchanged editor", "edited")) {
        test("compressed intercept $encoding html=$html tls=$tls chunked=$chunked $action") {
            val plain = if (html) ResponseCompressionFixtures.HTML else ResponseCompressionFixtures.JSON
            val encoded = if (encoding == "gzip") gzip(plain.toByteArray()) else
                ResponseCompressionFixtures.all.first { it.encoding == "br" }.let { if (html) it.html else it.json }
            val directory = java.nio.file.Files.createTempDirectory(java.io.File("build").toPath(), "compressed-pause-").toFile()
            val callbackFailure = AtomicReference<Throwable?>()
            val expected = AtomicReference<ByteArray>()
            val decide: (InterceptedResponse) -> Unit = { paused ->
                try {
                    val raw = paused.rawResponse
                    check(raw.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1).contentEquals(encoded))
                    val view = HttpMessageEditor.interceptedResponse(raw)
                    check(view.decoded && view.editable)
                    check(if (html) "<html>\n<p>safe</p>\n</html>" in view.preview else "\n  \"ok\": true" in view.preview)
                    check(view.editorText == view.preview && "[Display:" !in view.editorText)
                    val text = if (action == "edited") view.editorText.replace(if (html) "safe" else "true", "café 世界🙂") else view.editorText
                    val wire = if (action == "queue") view.forward() else view.forward(text)
                    expected.set(if (action == "edited") wire.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1) else encoded)
                    if (action == "queue") check(paused.continueOriginal()) else check(paused.continueWith(wire))
                    check(!paused.continueOriginal() && paused.rawResponse == raw)
                } catch (error: Throwable) { callbackFailure.set(error); paused.drop() }
            }
            val origin: (Socket) -> Unit = { peer ->
                readFixtureRequest(peer)
                val framing = if (chunked) "Transfer-Encoding: chunked" else "Content-Length: ${encoded.size}"
                val head = "HTTP/1.1 200 OK\r\nContent-Type: ${if (html) "text/html" else "application/json"}; charset=utf-8\r\n" +
                    "Content-Encoding: $encoding\r\nSet-Cookie: session=intact\r\n$framing\r\nConnection: close\r\n\r\n"
                peer.getOutputStream().apply {
                    write(head.toByteArray())
                    if (chunked) write("${encoded.size.toString(16)}\r\n".toByteArray())
                    write(encoded)
                    if (chunked) write("\r\n0\r\n\r\n".toByteArray())
                    flush()
                }
            }
            val exercise: (LocalProxy, Int) -> Unit = { proxy, port ->
                proxy.setInterceptResponses(true)
                val authority = "${if (tls) "localhost" else "127.0.0.1"}:$port"
                val delivered = sendThroughProxy("GET ${if (tls) "https" else "http"}://$authority/page HTTP/1.1\r\nHost: $authority\r\n\r\n", proxy.port)
                callbackFailure.get()?.let { throw AssertionError("Compressed interception failed", it) }
                val body = delivered.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                check(delivered.startsWith("HTTP/1.1 200 OK\r\n") && body.contentEquals(expected.get()))
                check("Content-Length: ${body.size}\r\n" in delivered && "Transfer-Encoding:" !in delivered)
                check(("Content-Encoding: $encoding\r\n" in delivered) == (action != "edited"))
                check("Set-Cookie: session=intact\r\n" in delivered)
                if (action == "edited") check("café 世界🙂" in body.toString(Charsets.UTF_8))
                dev.t4xsuite.contracts.proxyhistory.waitUntil { proxy.history().any { it.state == ExchangeState.FORWARDED && it.responseBodySpool != null && !it.responseBodySpooling } }
                val stored = proxy.materialize(proxy.history().first { it.method == "GET" })
                check(stored.responseBody.contentEquals(body) && stored.responseHeaders == delivered.substringBefore("\r\n\r\n") + "\r\n\r\n")
            }
            try {
                if (tls) withHttpsFixture(inspect = true, interceptResponse = decide, serverExchange = origin, spoolDirectory = directory) { proxy, port, _ -> exercise(proxy, port) }
                else ServerSocket(0).use { upstream ->
                    val failure = AtomicReference<Throwable?>()
                    val worker = Thread { try { upstream.accept().use(origin) } catch (error: Throwable) { failure.set(error) } }.apply { isDaemon = true; start() }
                    val proxy = LocalProxy(object : LocalProxy.Listener {
                        override fun changed() = Unit
                        override fun waiting(request: InterceptedRequest) { request.continueOriginal() }
                        override fun waiting(response: InterceptedResponse) { decide(response) }
                    }, directory)
                    proxy.start()
                    try { exercise(proxy, upstream.localPort); worker.join(5000); check(!worker.isAlive); failure.get()?.let { throw it } }
                    finally { proxy.stop() }
                }
            } finally { directory.deleteRecursively() }
        }
    }
    test("oversized manual chunked response replays buffered wire prefix and streams intact without a pause") {
        ServerSocket(0).use { upstream ->
            val part = "x".repeat(600_000)
            val wire = "927c0;first=yes\r\n$part\r\n927c0;second=yes\r\n$part\r\n0\r\nX-End: intact\r\n\r\n"
            val failure = AtomicReference<Throwable?>()
            val worker = Thread {
                try { upstream.accept().use { peer ->
                    peer.soTimeout = 5000; readFixtureRequest(peer)
                    peer.getOutputStream().apply {
                        write(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: X-End\r\nConnection: close\r\n\r\n" + wire).toByteArray()); flush()
                    }
                } } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val proxy = LocalProxy(object : LocalProxy.Listener {
                override fun changed() = Unit
                override fun waiting(request: InterceptedRequest) = Unit
                override fun waiting(response: InterceptedResponse) { error("Oversized response queued") }
            })
            proxy.start(); proxy.setInterceptResponses(true)
            try {
                val authority = "127.0.0.1:${upstream.localPort}"
                val delivered = sendThroughProxy("GET http://$authority/ HTTP/1.1\r\nHost: $authority\r\n\r\n", proxy.port)
                check(delivered.startsWith("HTTP/1.1 200 OK\r\n"))
                check(delivered.substringAfter("\r\n\r\n") == wire)
                check("Transfer-Encoding: chunked\r\n" in delivered && "Content-Length:" !in delivered)
                worker.join(5000); check(!worker.isAlive)
                failure.get()?.let { throw AssertionError("Oversized response fixture failed", it) }
                check(proxy.pendingResponses().isEmpty())
            } finally { proxy.stop() }
        }
    }
    for (wire in listOf(
        "Content-Length: 4\r\n\r\nab",
        "Transfer-Encoding: chunked\r\n\r\n4\r\nab",
        "Transfer-Encoding: chunked\r\n\r\n2\r\nab\r\n0\r\nX-End: unfinished\r\n",
        "Transfer-Encoding: chunked\r\n\r\n2\r\nab!\n0\r\n\r\n",
    )) test("incomplete or malformed intercepted response fails before enqueue (${wire.replace("\r\n", "|")})") {
        ServerSocket(0).use { upstream ->
            val worker = Thread { upstream.accept().use { peer ->
                readFixtureRequest(peer)
                peer.getOutputStream().write(("HTTP/1.1 200 OK\r\n$wire").toByteArray())
            } }.apply { isDaemon = true; start() }
            val queued = java.util.concurrent.atomic.AtomicInteger()
            val proxy = LocalProxy(object : LocalProxy.Listener {
                override fun changed() = Unit
                override fun waiting(request: InterceptedRequest) = Unit
                override fun waiting(response: InterceptedResponse) { queued.incrementAndGet(); response.continueOriginal() }
            })
            proxy.start(); proxy.setInterceptResponses(true)
            try {
                val authority = "127.0.0.1:${upstream.localPort}"
                val delivered = sendThroughProxy("GET http://$authority/ HTTP/1.1\r\nHost: $authority\r\n\r\n", proxy.port)
                check(delivered.startsWith("HTTP/1.1 502 ")) { delivered }
                check(queued.get() == 0 && proxy.pendingResponses().isEmpty())
                worker.join(5000); check(!worker.isAlive)
            } finally { proxy.stop() }
        }
    }
    test("paused response snapshot survives History mutation and keeps its one-shot decision") {
        val raw = "HTTP/1.1 200 OK\r\nContent-Length: 7\r\n\r\na=1&b=2"
        val row = ProxyExchange(1, "GET", "https://example.test/", true, "now", ExchangeState.PAUSED)
        val paused = InterceptedResponse(row, raw)
        row.responseHeaders = ""; row.responseBody = ByteArray(0)
        check(paused.rawResponse == raw)
        check(paused.continueOriginal())
        paused.cancel()
        check(!paused.drop() && !paused.continueOriginal())
        check((paused.await() as ResponseDecision.Forward).response == raw)
    }
    for (tls in listOf(false, true)) for (chunked in listOf(false, true)) for (edit in listOf(false, true)) {
        test("split ${if (tls) "inspected HTTPS" else "HTTP"} response capture, pause, ${if (edit) "edited" else "unchanged"} Forward and reuse (chunked=$chunked)") {
            val start = "<html><script>window.loaded=true;</script>\r\n"
            val end = "\r\n<script>window.finished=true;</script></html>"
            val body = start + "\u00e9".repeat(PlainHttpRequest.MAX_BODY - start.length - end.length) + end
            val forwarded = if (edit) body.replace("window.loaded=true", "window.loaded='edited and longer'")
                .replace("\u00e9".repeat(100), "payload") else body
            val pending = java.util.concurrent.LinkedBlockingQueue<InterceptedResponse>()
            val headSent = CountDownLatch(1); val sendPrefix = CountDownLatch(1)
            val prefixSent = CountDownLatch(1); val sendRest = CountDownLatch(1)
            val restSent = CountDownLatch(1); val sendEnd = CountDownLatch(1)
            val nextReceived = CountDownLatch(1); val finishNext = CountDownLatch(1)
            val directory = java.nio.file.Files.createTempDirectory(java.io.File("build").toPath(), "response-pause-").toFile()
            val origin: (Socket) -> Unit = { peer ->
                peer.soTimeout = 25_000
                check(readFixtureRequest(peer).startsWith("GET /page HTTP/1.1"))
                fun send(text: String) { peer.getOutputStream().apply { write(text.toByteArray(Charsets.ISO_8859_1)); flush() } }
                val framing = if (chunked) "Transfer-Encoding: chunked\r\nTrailer: X-End" else "Content-Length: ${body.length}"
                send("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=iso-8859-1\r\nSet-Cookie: session=intact; HttpOnly\r\n$framing\r\n\r\n")
                headSent.countDown(); check(sendPrefix.await(5, TimeUnit.SECONDS))
                if (chunked) send("7;stage=prefix\r\n")
                send(body.take(7)); prefixSent.countDown(); check(sendRest.await(5, TimeUnit.SECONDS))
                if (chunked) send("\r\n${(body.length - 7).toString(16)};stage=body\r\n")
                for (offset in 7 until body.length - 1 step 4093) send(body.substring(offset, minOf(body.length - 1, offset + 4093)))
                if (chunked) send(body.takeLast(1) + "\r\n0;done=yes\r\nX-End: fully-consumed\r\n")
                restSent.countDown(); check(sendEnd.await(5, TimeUnit.SECONDS))
                send(if (chunked) "\r\n" else body.takeLast(1))
                check(readFixtureRequest(peer).startsWith("GET /next HTTP/1.1")) { "Upstream not reusable after response Forward" }
                nextReceived.countDown(); check(finishNext.await(5, TimeUnit.SECONDS))
                send("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nnext")
            }
            val exercise: (LocalProxy, Int) -> Unit = { proxy, port ->
                proxy.setInterceptResponses(true)
                fun browserExchange(browser: Socket) {
                    browser.soTimeout = 25_000
                    val authority = "${if (tls) "localhost" else "127.0.0.1"}:$port"
                    fun request(path: String, close: Boolean = false) {
                        val target = if (tls) path else "http://$authority$path"
                        browser.getOutputStream().apply {
                            write(("GET $target HTTP/1.1\r\nHost: $authority\r\n" +
                                (if (close) "Connection: close\r\n" else "") + "\r\n").toByteArray()); flush()
                        }
                    }
                    request("/page")
                    check(headSent.await(5, TimeUnit.SECONDS))
                    check(pending.poll(100, TimeUnit.MILLISECONDS) == null) { "Queued headers without body" }
                    sendPrefix.countDown(); check(prefixSent.await(5, TimeUnit.SECONDS))
                    check(pending.poll(100, TimeUnit.MILLISECONDS) == null) { "Queued partial entity" }
                    sendRest.countDown(); check(restSent.await(5, TimeUnit.SECONDS))
                    check(pending.poll(100, TimeUnit.MILLISECONDS) == null) { "Queued before final body byte/trailer terminator" }
                    sendEnd.countDown()
                    val paused = checkNotNull(pending.poll(5, TimeUnit.SECONDS))
                    val snapshot = paused.rawResponse
                    check(snapshot.startsWith("HTTP/1.1 200 OK\r\n"))
                    check(snapshot.substringAfter("\r\n\r\n") == body)
                    check("Content-Length: ${body.length}\r\n" in snapshot)
                    check("Transfer-Encoding:" !in snapshot && "Trailer:" !in snapshot)
                    check("Set-Cookie: session=intact; HttpOnly\r\n" in snapshot)
                    check(proxy.pendingResponses() == listOf(paused))
                    dev.t4xsuite.contracts.proxyhistory.waitUntil { proxy.history().single().state == ExchangeState.PAUSED }
                    check(proxy.history().single().responseBodySpool == null)
                    check(!proxy.history().single().responseBodySpooling)
                    browser.soTimeout = 100
                    check(runCatching { browser.getInputStream().read() }.exceptionOrNull() is java.net.SocketTimeoutException) {
                        "Browser received response before Forward"
                    }
                    browser.soTimeout = 25_000
                    if (tls && !chunked && !edit) {
                        check(!CountDownLatch(1).await(16, TimeUnit.SECONDS))
                        check(paused.isPending) { "Response expired at the normal 15s timeout" }
                    }
                    if (edit) {
                        val candidate = snapshot.substringBefore("\r\n\r\n").replace("text/html", "application/javascript").replace("\r\n", "\n") + "\n\n" + forwarded
                        check(paused.continueWith(HttpMessageEditor.response(candidate)))
                    } else check(paused.continueOriginal())
                    check(!paused.continueOriginal())
                    val delivered = readFixtureRequest(browser)
                    check(delivered.startsWith("HTTP/1.1 200 OK\r\n"))
                    check(delivered.substringAfter("\r\n\r\n") == forwarded) { "Truncated or corrupted browser entity" }
                    check("Content-Length: ${forwarded.length}\r\n" in delivered)
                    check("Transfer-Encoding:" !in delivered && "Trailer:" !in delivered)
                    check(paused.rawResponse == snapshot)
                    proxy.setInterceptResponses(false)
                    request("/next", close = true)
                    check(nextReceived.await(5, TimeUnit.SECONDS))
                    // The proxy is reading the next origin response, after restoring its browser timeout.
                    val clientsField = LocalProxy::class.java.getDeclaredField("clients").apply { isAccessible = true }
                    @Suppress("UNCHECKED_CAST") val clients = clientsField.get(proxy) as Set<Socket>
                    check(synchronized(clients) { clients.single().soTimeout == 15_000 }) { "Decision timeout leaked into next exchange" }
                    finishNext.countDown()
                    check(readFixtureRequest(browser).endsWith("\r\n\r\nnext"))
                    check(browser.getInputStream().read() == -1)
                    dev.t4xsuite.contracts.proxyhistory.waitUntil {
                        proxy.history().size == 2 && proxy.history().all { it.state == ExchangeState.FORWARDED && !it.responseBodySpooling }
                    }
                    val stored = proxy.history().single { it.target.endsWith("/page") }
                    check(stored.responseBodySpool != null && stored.responseBody.isEmpty())
                    check(proxy.materialize(stored).responseBody.toString(Charsets.ISO_8859_1) == forwarded) { "History spooled stale original entity" }
                    check(stored.responseMime == if (edit) "application/javascript" else "text/html")
                    check(proxy.pendingResponses().isEmpty())
                }
                if (tls) withInspectedBrowser(proxy, port, ::browserExchange)
                else Socket("127.0.0.1", proxy.port).use(::browserExchange)
            }
            try {
                if (tls) withHttpsFixture(inspect = true, interceptResponse = { pending.add(it) }, serverExchange = origin,
                    spoolDirectory = directory) { proxy, port, _ -> exercise(proxy, port) }
                else ServerSocket(0).use { upstream ->
                    val failure = AtomicReference<Throwable?>()
                    val worker = Thread {
                        try { upstream.accept().use(origin) } catch (error: Throwable) { failure.set(error) }
                    }.apply { isDaemon = true; start() }
                    val proxy = LocalProxy(object : LocalProxy.Listener {
                        override fun changed() = Unit
                        override fun waiting(request: InterceptedRequest) { check(request.continueOriginal()) }
                        override fun waiting(response: InterceptedResponse) { pending.add(response) }
                    }, directory)
                    proxy.start()
                    try {
                        exercise(proxy, upstream.localPort)
                        worker.join(5000); check(!worker.isAlive)
                        failure.get()?.let { throw AssertionError("HTTP response fixture failed", it) }
                    } finally { proxy.stop() }
                }
            } finally {
                sendPrefix.countDown(); sendRest.countDown(); sendEnd.countDown(); finishNext.countDown()
                directory.deleteRecursively()
            }
        }
    }
}

private fun withInspectedBrowser(proxy: LocalProxy, port: Int, block: (javax.net.ssl.SSLSocket) -> Unit) {
    Socket("127.0.0.1", proxy.port).use { raw ->
        raw.soTimeout = 25_000
        raw.getOutputStream().apply { write("CONNECT localhost:$port HTTP/1.1\r\nHost: localhost:$port\r\n\r\n".toByteArray()); flush() }
        check(readFixtureRequest(raw, body = false).startsWith("HTTP/1.1 200"))
        (SSLContext.getDefault().socketFactory.createSocket(raw, "localhost", port, true) as javax.net.ssl.SSLSocket).use { browser ->
            browser.soTimeout = 25_000
            browser.sslParameters = browser.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            browser.startHandshake()
            block(browser)
        }
    }
}

private fun requestQueueRegressions(test: (String, () -> Unit) -> Unit) {
    for (forwardFirst in listOf(true, false)) test("request FIFO keeps #2/#3 and appends #4 after ${if (forwardFirst) "Forward" else "Drop"} #1") {
        RequestQueueFixture().use { fixture ->
            val requests = (1..3).map { fixture.enqueue("/$it") }
            check(fixture.proxy.pending() == requests)
            check(requests.map { it.queueNumber } == listOf(1, 2, 3))
            check(requests.map { it.exchange.target.substringAfterLast('/') } == listOf("1", "2", "3"))
            // Invalid edits cannot resolve a request or consume/reset its queue number.
            check(!requests[1].continueWith("invalid"))
            check(if (forwardFirst) requests[0].continueOriginal() else requests[0].drop())
            val fourth = fixture.enqueue("/4")
            check(fixture.proxy.pending() == requests.drop(1) + fourth)
            check(fixture.proxy.pending().map { it.queueNumber } == listOf(2, 3, 4))
            check(fixture.proxy.pending()[0] === requests[1])
            // Repeated snapshots represent UI recreation without allocating new numbers/models.
            repeat(3) { check(fixture.proxy.pending().map { it.queueNumber } == listOf(2, 3, 4)) }
        }
    }
    for (clear in listOf("forward", "drop", "toggle", "stop", "timeout")) test("request sequence resets to #1 when the last pending request clears via $clear") {
        RequestQueueFixture().use { fixture ->
            val first = fixture.enqueue("/first")
            val last = fixture.enqueue("/last")
            check(first.drop())
            check(last.queueNumber == 2)
            when (clear) {
                "forward" -> check(last.continueOriginal())
                "drop" -> check(last.drop())
                "toggle" -> { fixture.proxy.setIntercept(false); fixture.proxy.setIntercept(true) }
                "stop" -> { fixture.proxy.stop(); fixture.proxy.start(); fixture.proxy.setIntercept(true) }
                "timeout" -> {
                    // Interrupt the real wait to deterministically exercise its timeout/cleanup branch.
                    checkNotNull(fixture.workers.poll(5, TimeUnit.SECONDS))
                    checkNotNull(fixture.workers.poll(5, TimeUnit.SECONDS)).interrupt()
                    check(fixture.clients[1].getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 504"))
                    check(last.exchange.state == ExchangeState.FAILED)
                }
            }
            check(fixture.proxy.pending().isEmpty())
            check(!last.isPending)
            check(fixture.enqueue("/fresh").queueNumber == 1)
        }
    }
    for (forwardAll in listOf(true, false)) test("request sequence resets after ${if (forwardAll) "Forward all" else "Drop all"}") {
        RequestQueueFixture().use { fixture ->
            repeat(3) { fixture.enqueue("/$it") }
            fixture.proxy.pending().forEach { check(if (forwardAll) it.continueOriginal() else it.drop()) }
            check(fixture.proxy.pending().isEmpty())
            check(fixture.enqueue("/fresh").queueNumber == 1)
        }
    }
    test("concurrent request admission stays FIFO with unique numbers and queue overflow consumes no number") {
        RequestQueueFixture().use { fixture ->
            val senders = java.util.concurrent.Executors.newFixedThreadPool(8)
            try {
                val sends = (1..16).map { i -> senders.submit<Socket> { fixture.send("/$i") } }
                sends.forEach { it.get(5, TimeUnit.SECONDS) }
                repeat(16) { check(fixture.waiting.poll(5, TimeUnit.SECONDS) != null) }
                check(fixture.proxy.pending().map { it.queueNumber } == (1..16).toList())
                val overflow = fixture.send("/overflow")
                check(overflow.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 503"))
                check(fixture.proxy.pending().first().drop())
                check(fixture.enqueue("/after-overflow").queueNumber == 17)
                check(fixture.proxy.pending().map { it.queueNumber } == (2..17).toList())
            } finally { senders.shutdownNow() }
        }
    }
    test("pending responses do not prevent an empty request queue restarting at #1") {
        RequestQueueFixture().use { fixture ->
            fixture.proxy.setInterceptResponses(true)
            val first = fixture.enqueue("/response")
            check(first.continueOriginal())
            val response = checkNotNull(fixture.responses.poll(5, TimeUnit.SECONDS))
            check(fixture.proxy.pending().isEmpty() && fixture.proxy.pendingResponses() == listOf(response))
            check(fixture.enqueue("/fresh").queueNumber == 1)
            check(fixture.proxy.pendingResponses() == listOf(response) && response.isPending)
        }
    }
}

/** Real loopback admission and decisions; only the deadline test interrupts a production wait. */
private class RequestQueueFixture(private val responseVersion: String = "HTTP/1.1") : AutoCloseable {
    @Volatile private var closing = false
    private val upstream = ServerSocket(0)
    val waiting = java.util.concurrent.LinkedBlockingQueue<InterceptedRequest>()
    val workers = java.util.concurrent.LinkedBlockingQueue<Thread>()
    val responses = java.util.concurrent.LinkedBlockingQueue<InterceptedResponse>()
    val clients = java.util.Collections.synchronizedList(mutableListOf<Socket>())
    private val failure = AtomicReference<Throwable?>()
    val proxy = LocalProxy(object : LocalProxy.Listener {
        override fun changed() = Unit
        override fun waiting(request: InterceptedRequest) {
            workers.add(Thread.currentThread())
            waiting.add(request)
        }
        override fun waiting(response: InterceptedResponse) { responses.add(response) }
    })
    private val origin = Thread {
        try {
            while (!upstream.isClosed) upstream.accept().use { peer ->
                peer.soTimeout = 5000
                readFixtureRequest(peer)
                peer.getOutputStream().write("$responseVersion 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
            }
        } catch (error: Throwable) {
            if (!closing && (error !is java.net.SocketException || !upstream.isClosed)) failure.set(error)
        }
    }.apply { isDaemon = true; start() }

    init { proxy.start(); proxy.setIntercept(true) }

    fun send(path: String, method: String = "GET", contentType: String? = null): Socket = Socket("127.0.0.1", proxy.port).also { client ->
        clients.add(client)
        client.soTimeout = 5000
        val authority = "127.0.0.1:${upstream.localPort}"
        client.getOutputStream().apply {
            val type = contentType?.let { "Content-Type: $it\r\n" }.orEmpty()
            write("$method http://$authority$path HTTP/1.1\r\nHost: $authority\r\n${type}Connection: close\r\n\r\n".toByteArray()); flush()
        }
    }

    fun enqueue(path: String): InterceptedRequest {
        send(path)
        return checkNotNull(waiting.poll(5, TimeUnit.SECONDS)) { "Request did not enter the queue: $path" }
    }

    override fun close() {
        closing = true
        proxy.stop()
        synchronized(clients) { clients.forEach { it.close() } }
        upstream.close()
        origin.join(5000)
        check(!origin.isAlive)
        failure.get()?.let { throw AssertionError("Request queue origin failed", it) }
    }
}

private fun webSocketRegressions(test: (String, () -> Unit) -> Unit) {
    val greeting = byteArrayOf(0x81.toByte(), 2, 'h'.code.toByte(), 'i'.code.toByte())
    val frame = byteArrayOf(0x82.toByte(), 0x83.toByte(), 1, 2, 3, 4, 0, 0, 0)
    val reply = byteArrayOf(0x82.toByte(), 3, 1, 2, 3)
    fun origin(peer: Socket) {
        peer.soTimeout = 5000
        val head = readFixtureRequest(peer)
        check(head.startsWith("GET /socket HTTP/1.1") && "Connection: Upgrade" in head && "Upgrade: websocket" in head) { head }
        peer.getOutputStream().apply {
            write("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n".toByteArray() + greeting); flush()
        }
        WsSession.open(WsDirection.CLIENT_TO_SERVER)!!.use { session ->
            val decoded = session.feed(peer.getInputStream().readNBytes(frame.size)) ?: error("origin decode failed")
            val decodedFrame = decoded.filterIsInstance<WsEvent.Frame>().single()
            check(decodedFrame.masked && decodedFrame.opcode == 0x2 &&
                decodedFrame.payload.contentEquals(byteArrayOf(1, 2, 3))) { "$decoded" }
        }
        peer.getOutputStream().apply { write(reply); flush() }
    }
    fun client(proxy: LocalProxy, port: Int, secure: Boolean) {
        Socket("127.0.0.1", proxy.port).use { raw ->
            raw.soTimeout = 5000
            val authority = "${if (secure) "localhost" else "127.0.0.1"}:$port"
            val peer = if (secure) {
                raw.getOutputStream().apply { write("CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n".toByteArray()); flush() }
                check(readFixtureRequest(raw, body = false).startsWith("HTTP/1.1 200"))
                (SSLContext.getDefault().socketFactory.createSocket(raw, "localhost", port, true) as javax.net.ssl.SSLSocket).apply {
                    soTimeout = 5000
                    sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    startHandshake()
                }
            } else raw
            try {
                val target = if (secure) "/socket" else "http://$authority/socket"
                peer.getOutputStream().apply {
                    write("GET $target HTTP/1.1\r\nHost: $authority\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n".toByteArray()); flush()
                }
                check(readFixtureRequest(peer, body = false).startsWith("HTTP/1.1 101"))
                check(peer.getInputStream().readNBytes(greeting.size).contentEquals(greeting)) { "greeting" }
                peer.getOutputStream().apply { write(frame); flush() }
                val received = peer.getInputStream().readNBytes(reply.size)
                check(received.contentEquals(reply)) { "reply " + received.joinToString(" ") { (it.toInt() and 0xff).toString(16) } }
                check(peer.getInputStream().read() == -1) { "eof" }
                check(proxy.history().single { it.method == "GET" }.let { it.status == 101 && it.state == ExchangeState.FORWARDED }) { "history" }
                val row = proxy.history().single { it.method == "GET" }
                check(row.protocol == "WebSocket") { "protocol ${row.protocol}" }
                // Relay threads append frame lines after the socket write, so await the log instead of racing.
                dev.t4xsuite.contracts.proxyhistory.waitUntil {
                    val log = proxy.history().single { it.method == "GET" }.streamLog
                    "[CLIENT -> SERVER] BINARY 3 B 01 02 03" in log &&
                        "[SERVER -> CLIENT] BINARY 3 B 01 02 03" in log &&
                        "[SERVER -> CLIENT] TEXT 2 B \"hi\"" in log
                }
                check(proxy.historyBytes() == proxy.history().sumOf { it.retainedBytes() }) { "ring accounting" }
            } finally { if (peer !== raw) peer.close() }
        }
    }
    test("plain HTTP WebSocket 101 records handshake then relays prefetched and bidirectional binary frames") {
        ServerSocket(0).use { server ->
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor(); val proxy = LocalProxy(silentListener())
            try {
                val producer = executor.submit { server.accept().use(::origin) }
                proxy.start(); proxy.setInterceptResponses(true)
                client(proxy, server.localPort, false)
                producer.get(8, TimeUnit.SECONDS)
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    test("inspected HTTPS WebSocket 101 preserves verified TLS and switches to binary relay") {
        withHttpsFixture(inspect = true, serverExchange = ::origin) { proxy, port, _ ->
            proxy.setInterceptResponses(true)
            client(proxy, port, true)
        }
    }
    test("RFC 8441 extended CONNECT bridges an HTTP/2 WebSocket to an HTTP/1.1 origin") {
        val clientFrame = byteArrayOf(0x82.toByte(), 0x83.toByte(), 1, 2, 3, 4, 0, 0, 0)
        val reply = byteArrayOf(0x82.toByte(), 3, 1, 2, 3)
        val webSocketOrigin: (Socket) -> Unit = { peer ->
            val head = readFixtureRequest(peer, body = false)
            check(head.startsWith("GET /socket HTTP/1.1")) { "extended CONNECT origin wire: $head" }
            check(head.contains("Upgrade: websocket", true) && head.contains("Connection: Upgrade", true)) { head }
            check(head.contains("Sec-WebSocket-Extensions: permessage-deflate", true)) { head }
            val key = head.lineSequence().first { it.startsWith("Sec-WebSocket-Key:", true) }
                .substringAfter(':').trim()
            val accept = dev.t4xsuite.core.NativeProtocols.wsAcceptKey(key) ?: error("accept key failed")
            peer.getOutputStream().apply {
                write(("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\nSec-WebSocket-Extensions: permessage-deflate\r\n" +
                    "Sec-WebSocket-Protocol: chat\r\n\r\n").toByteArray()); flush()
            }
            WsSession.open(WsDirection.CLIENT_TO_SERVER)!!.use { session ->
                val decoded = session.feed(peer.getInputStream().readNBytes(clientFrame.size))
                    ?: error("extended CONNECT origin decode failed")
                val frame = decoded.filterIsInstance<WsEvent.Frame>().single()
                check(frame.masked && frame.opcode == 0x2 &&
                    frame.payload.contentEquals(byteArrayOf(1, 2, 3))) { "$decoded" }
            }
            peer.getOutputStream().apply { write(reply); flush() }
        }
        withHttpsFixture(inspect = true, serverExchange = webSocketOrigin) { proxy, port, _ ->
            Socket("127.0.0.1", proxy.port).use { raw ->
                raw.soTimeout = 8000
                val authority = "localhost:$port"
                raw.getOutputStream().apply {
                    write("CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n".toByteArray()); flush()
                }
                check(readFixtureRequest(raw, body = false).startsWith("HTTP/1.1 200"))
                (SSLContext.getDefault().socketFactory.createSocket(raw, "localhost", port, true) as javax.net.ssl.SSLSocket).use { browser ->
                    browser.soTimeout = 8000
                    browser.sslParameters = browser.sslParameters.apply {
                        endpointIdentificationAlgorithm = "HTTPS"; applicationProtocols = arrayOf("h2")
                    }
                    browser.startHandshake()
                    check(browser.applicationProtocol == "h2") { "browser ALPN ${browser.applicationProtocol}" }
                    H2Session.open(true)!!.use { session ->
                        browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                        val headers = NativeProtocols.h2Http1ToHeaders(H2Head("CONNECT", "/socket", "https",
                            "websocket", null, listOf("Host" to authority,
                                "Sec-WebSocket-Key" to "dGhlIHNhbXBsZSBub25jZQ==",
                                "Sec-WebSocket-Version" to "13",
                                "Sec-WebSocket-Extensions" to "permessage-deflate"), emptySet()))!!
                        check(session.sendHeaders(1, headers, false))
                        check(session.sendData(1, clientFrame, false))
                        browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                        val events = ArrayList<H2Event>()
                        while (events.none { it is H2Event.End && it.response && it.streamId == 1 }) {
                            val buffer = ByteArray(16 * 1024)
                            val count = browser.getInputStream().read(buffer)
                            check(count >= 0) { "proxy closed the extended CONNECT" }
                            val fed = session.feed(buffer.copyOf(count)) ?: error("client HTTP/2 error")
                            fed.filterIsInstance<H2Event.Failure>().firstOrNull()?.let {
                                error("client HTTP/2 failure ${it.code}: ${it.message}")
                            }
                            events += fed
                            browser.getOutputStream().apply { write(session.takeOutbound()); flush() }
                        }
                        val response = events.filterIsInstance<H2Event.Headers>()
                            .single { it.response && it.streamId == 1 }
                        val responseHead = NativeProtocols.h2HeadersToHttp1(response.headers)
                        check(responseHead?.status == 200) { "extended CONNECT status" }
                        check(responseHead!!.headers.any { (name, value) ->
                            name.equals("sec-websocket-extensions", true) &&
                                value.split(',').any { it.trim().startsWith("permessage-deflate", true) }
                        }) { "${responseHead.headers}" }
                        check(responseHead.headers.any { (name, value) ->
                            name.equals("sec-websocket-protocol", true) && value == "chat"
                        }) { "${responseHead.headers}" }
                        val body = events.filterIsInstance<H2Event.Data>()
                            .filter { it.streamId == 1 && it.payload.isNotEmpty() }
                            .map { it.payload }.reduceOrNull { a, b -> a + b } ?: ByteArray(0)
                        check(body.contentEquals(reply)) { "extended CONNECT body" }
                    }
                }
            }
            check(proxy.history().any { it.method == "CONNECT" && it.status == 200 }) { "extended CONNECT history" }
            val row = proxy.history().single { it.method == "CONNECT" }
            check(row.protocol == "WebSocket") { "extended CONNECT protocol ${row.protocol}" }
            check(row.responseHeaders.startsWith("HTTP/1.1 200\r\n") &&
                "Sec-WebSocket-Extensions: permessage-deflate" in row.responseHeaders &&
                "Sec-WebSocket-Protocol: chat" in row.responseHeaders) { row.responseHeaders }
            check("[CLIENT -> SERVER] BINARY 3 B 01 02 03" in row.streamLog) { row.streamLog }
            check("[SERVER -> CLIENT] BINARY 3 B 01 02 03" in row.streamLog) { row.streamLog }
        }
    }
    test("WebSocket invalid or duplicate accept and ambiguous framing never enter raw relay") {
        for (extra in listOf("Sec-WebSocket-Accept: wrong\r\n",
            "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\nSec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n",
            "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\nContent-Length: 0\r\n")) {
            ServerSocket(0).use { server ->
                val executor = java.util.concurrent.Executors.newSingleThreadExecutor(); val proxy = LocalProxy(silentListener())
                try {
                    val producer = executor.submit { server.accept().use { peer ->
                        peer.soTimeout = 5000; readFixtureRequest(peer)
                        peer.getOutputStream().apply { write(("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n$extra\r\n").toByteArray() + greeting); flush() }
                        check(peer.getInputStream().read() == -1) { "eof" }
                    } }
                    proxy.start()
                    Socket("127.0.0.1", proxy.port).use { peer ->
                        peer.soTimeout = 5000; val authority = "127.0.0.1:${server.localPort}"
                        peer.getOutputStream().write("GET http://$authority/socket HTTP/1.1\r\nHost: $authority\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n".toByteArray())
                        check(peer.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 502"))
                    }
                    producer.get(8, TimeUnit.SECONDS)
                } finally { proxy.stop(); executor.shutdownNow() }
            }
        }
    }
}

private fun uploadRegressions(test: (String, () -> Unit) -> Unit) {
    test("binary Content-Length and chunked uploads preserve NUL and all byte values") {
        val body = ByteArray(256) { it.toByte() }
        for (chunked in listOf(false, true)) ServerSocket(0).use { server ->
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor(); val proxy = LocalProxy(silentListener())
            try {
                val origin = executor.submit { server.accept().use { peer ->
                    peer.soTimeout = 5000
                    check(readFixtureRequest(peer).substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1).contentEquals(body))
                    peer.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                } }
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { peer ->
                    peer.soTimeout = 5000; val authority = "127.0.0.1:${server.localPort}"
                    val framing = if (chunked) "Transfer-Encoding: chunked" else "Content-Length: 256"
                    peer.getOutputStream().apply {
                        write("POST http://$authority/ HTTP/1.1\r\nHost: $authority\r\n$framing\r\n\r\n".toByteArray())
                        if (chunked) write("100\r\n".toByteArray())
                        write(body)
                        if (chunked) write("\r\n0\r\n\r\n".toByteArray())
                        flush()
                    }
                    check(peer.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 204"))
                }
                origin.get(8, TimeUnit.SECONDS)
                dev.t4xsuite.contracts.proxyhistory.waitUntil { proxy.history().singleOrNull()?.state == ExchangeState.FORWARDED }
                check(proxy.history().single().request.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1).contentEquals(body))
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    test("chunked POST decodes extensions and trailers before editing and the next keep-alive request") {
        ServerSocket(0).use { server ->
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val proxy = LocalProxy(silentListener())
            try {
                val origin = executor.submit {
                    server.accept().use { peer ->
                        peer.soTimeout = 5000
                        val post = readFixtureRequest(peer)
                        check(post.startsWith("POST /upload HTTP/1.1") && post.endsWith("XYZdef")) { post }
                        check("Content-Length: 6" in post && "Transfer-Encoding:" !in post && "Trailer:" !in post)
                        peer.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray()); flush() }
                        check(readFixtureRequest(peer).startsWith("GET /next HTTP/1.1"))
                        peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                    }
                }
                proxy.start()
                proxy.matchReplaceRules = listOf(MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_BODY, match = "abc", replace = "XYZ"))
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 5000
                    val authority = "127.0.0.1:${server.localPort}"
                    client.getOutputStream().apply { write(("POST http://$authority/upload HTTP/1.1\r\nHost: $authority\r\nTransfer-Encoding: chunked\r\nTrailer: X-End\r\n\r\n" +
                        "3;part=one\r\nabc\r\n3\r\ndef\r\n0\r\nX-End: intact\r\n\r\n" +
                        "GET http://$authority/next HTTP/1.1\r\nHost: $authority\r\nConnection: close\r\n\r\n").toByteArray()); flush() }
                    val result = client.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                    check(result.split("HTTP/1.1 200 OK").size == 3) { result }
                }
                origin.get(8, TimeUnit.SECONDS)
                dev.t4xsuite.contracts.proxyhistory.waitUntil { proxy.history().size == 2 && proxy.history().all { it.state == ExchangeState.FORWARDED } }
                check(proxy.history().last().request.endsWith("XYZdef"))
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    for (chunked in listOf(false, true)) test("Expect forwards origin 103/100, streams upload and reuses framing (chunked=$chunked)") {
        ServerSocket(0).use { server ->
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val partial = CountDownLatch(1)
            val proxy = LocalProxy(silentListener())
            val first = if (chunked) "3;part=one\r\na\u0000c" else "a\u0000c"
            val rest = if (chunked) "\r\n3\r\ndef\r\n0\r\nX-End: intact\r\n\r\n" else "def"
            try {
                val origin = executor.submit {
                    server.accept().use { peer ->
                        peer.soTimeout = 5000
                        val head = readFixtureRequest(peer, body = false)
                        check("Expect: 100-continue" in head && "X-Upload: yes" in head) { head }
                        check(("Transfer-Encoding: chunked" in head) == chunked)
                        peer.getOutputStream().apply { write("HTTP/1.1 103 Early Hints\r\nLink: </style.css>\r\n\r\nHTTP/1.1 100 Continue\r\n\r\n".toByteArray()); flush() }
                        check(peer.getInputStream().readNBytes(first.length).toString(Charsets.ISO_8859_1) == first)
                        partial.countDown()
                        check(peer.getInputStream().readNBytes(rest.length).toString(Charsets.ISO_8859_1) == rest)
                        peer.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray()); flush() }
                        check(readFixtureRequest(peer).startsWith("GET /next HTTP/1.1"))
                        peer.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                }
                proxy.start()
                proxy.matchReplaceRules = listOf(MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_HEADER, match = "", replace = "X-Upload: yes"))
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 5000
                    val authority = "127.0.0.1:${server.localPort}"
                    fun send(text: String) { client.getOutputStream().apply { write(text.toByteArray()); flush() } }
                    send("POST http://$authority/upload HTTP/1.1\r\nHost: $authority\r\nExpect: 100-continue\r\n" +
                        (if (chunked) "Transfer-Encoding: chunked" else "Content-Length: 6") + "\r\n\r\n")
                    check(readFixtureRequest(client, body = false).startsWith("HTTP/1.1 103"))
                    check(readFixtureRequest(client, body = false).startsWith("HTTP/1.1 100"))
                    send(first); check(partial.await(3, TimeUnit.SECONDS)) { "Upload was buffered until complete" }; send(rest)
                    check(readFixtureRequest(client).endsWith("ok"))
                    send("GET http://$authority/next HTTP/1.1\r\nHost: $authority\r\nConnection: close\r\n\r\n")
                    check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 204"))
                }
                origin.get(8, TimeUnit.SECONDS)
                dev.t4xsuite.contracts.proxyhistory.waitUntil { proxy.history().size == 2 && proxy.history().all { it.state == ExchangeState.FORWARDED } }
                check(proxy.history().last().request.endsWith("a\u0000cdef"))
            } finally { partial.countDown(); proxy.stop(); executor.shutdownNow() }
        }
    }
    test("Expect ignored by origin releases the waiting client after 1s and suppresses a late duplicate 100") {
        ServerSocket(0).use { server ->
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor(); val proxy = LocalProxy(silentListener())
            try {
                val origin = executor.submit { server.accept().use { peer ->
                    peer.soTimeout = 5000; check("Expect: 100-continue" in readFixtureRequest(peer, body = false))
                    check(peer.getInputStream().readNBytes(3).toString(Charsets.ISO_8859_1) == "abc")
                    peer.getOutputStream().apply { write("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray()); flush() }
                } }
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 3000; val authority = "127.0.0.1:${server.localPort}"
                    client.getOutputStream().write("POST http://$authority/ HTTP/1.1\r\nHost: $authority\r\nContent-Length: 3\r\nExpect: 100-continue\r\n\r\n".toByteArray())
                    check(readFixtureRequest(client, body = false).startsWith("HTTP/1.1 100"))
                    client.getOutputStream().apply { write("abc".toByteArray()); flush() }
                    check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1) == "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
                }
                origin.get(8, TimeUnit.SECONDS)
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    test("partial Expect response header timeout fails without guessing a second header boundary") {
        ServerSocket(0).use { server ->
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor(); val proxy = LocalProxy(silentListener())
            try {
                val origin = executor.submit { server.accept().use { peer ->
                    peer.soTimeout = 5000; readFixtureRequest(peer, body = false)
                    peer.getOutputStream().apply { write("HTTP/1.1 100 Cont".toByteArray()); flush() }
                    check(peer.getInputStream().read() == -1) { "eof" }
                } }
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 3000; val authority = "127.0.0.1:${server.localPort}"
                    client.getOutputStream().write("POST http://$authority/ HTTP/1.1\r\nHost: $authority\r\nContent-Length: 3\r\nExpect: 100-continue\r\n\r\n".toByteArray())
                    val response = client.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                    check(response.startsWith("HTTP/1.1 502") && "100 Continue" !in response)
                }
                origin.get(8, TimeUnit.SECONDS)
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    test("inspected TLS chunked Expect upload forwards original framing and records canonical entity") {
        val body = "3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n"
        withHttpsFixture(inspect = true, serverExchange = { peer ->
            val head = readFixtureRequest(peer, body = false)
            check("Transfer-Encoding: chunked" in head && "Expect: 100-continue" in head)
            peer.getOutputStream().apply { write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); flush() }
            check(peer.getInputStream().readNBytes(body.length).toString(Charsets.ISO_8859_1) == body)
            peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
        }) { proxy, port, _ ->
            val raw = "POST https://localhost:$port/upload HTTP/1.1\r\nHost: localhost:$port\r\nTransfer-Encoding: chunked\r\nExpect: 100-continue\r\n\r\n$body"
            val result = sendThroughProxy(raw, proxy.port)
            check(result.startsWith("HTTP/1.1 100 Continue") && result.endsWith("\r\n\r\nok"))
            dev.t4xsuite.contracts.proxyhistory.waitUntil { proxy.history().any { it.method == "POST" && it.state == ExchangeState.FORWARDED } }
            check(proxy.history().first { it.method == "POST" }.request.endsWith("abcdef"))
        }
    }
    test("Expect final rejection does not wait for an unsent body or reuse that client") {
        ServerSocket(0).use { server ->
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor(); val proxy = LocalProxy(silentListener())
            try {
                val origin = executor.submit { server.accept().use { peer ->
                    peer.soTimeout = 5000; readFixtureRequest(peer, body = false)
                    peer.getOutputStream().apply { write("HTTP/1.1 417 Expectation Failed\r\nContent-Length: 0\r\n\r\n".toByteArray()); flush() }
                    check(peer.getInputStream().read() == -1) { "eof" }
                } }
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 3000; val authority = "127.0.0.1:${server.localPort}"
                    client.getOutputStream().write("POST http://$authority/ HTTP/1.1\r\nHost: $authority\r\nContent-Length: 6\r\nExpect: 100-continue\r\n\r\n".toByteArray())
                    check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 417"))
                }
                origin.get(8, TimeUnit.SECONDS)
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    test("ambiguous chunked requests, unsafe trailers and oversized chunks terminate before reuse") {
        for (extra in listOf("Transfer-Encoding: chunked\r\nContent-Length: 1\r\n\r\nx", "Transfer-Encoding: gzip\r\n\r\nx",
            "Transfer-Encoding: chunked\r\n\r\n0\r\nHost: attacker.test\r\n\r\n", "Transfer-Encoding: chunked\r\n\r\n100001\r\n",
            "Transfer-Encoding: chunked\r\n\r\n1\r\nxXX")) {
            val proxy = LocalProxy(silentListener()); proxy.start()
            proxy.matchReplaceRules = listOf(MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_BODY, match = "x", replace = "x"))
            try { Socket("127.0.0.1", proxy.port).use { client ->
                client.soTimeout = 3000
                client.getOutputStream().write("POST http://127.0.0.1:1/ HTTP/1.1\r\nHost: 127.0.0.1:1\r\n$extra".toByteArray())
                check(!client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 200"))
                check(proxy.history().isEmpty())
            } } finally { proxy.stop() }
        }
    }
}

private fun streamingUploadRegressions(test: (String, () -> Unit) -> Unit) {
    test("header transforms cannot reopen a client that originally requested Connection close") {
        ServerSocket(0).use { server ->
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val proxy = LocalProxy(silentListener())
            try {
                val origin = executor.submit { server.accept().use { peer ->
                    peer.soTimeout = 5000
                    check("Connection: close" !in readFixtureRequest(peer))
                    peer.getOutputStream().apply { write("HTTP/1.1 204 No Content\r\n\r\n".toByteArray()); flush() }
                    check(peer.getInputStream().read() == -1) { "eof" }
                } }
                proxy.start()
                proxy.matchReplaceRules = listOf(MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_HEADER,
                    match = "^Connection: close$", replace = "", isRegex = true))
                val authority = "127.0.0.1:${server.localPort}"
                val raw = "GET http://$authority/first HTTP/1.1\r\nHost: $authority\r\nConnection: close\r\n\r\n" +
                    "GET http://$authority/second HTTP/1.1\r\nHost: $authority\r\n\r\n"
                check(sendThroughProxy(raw, proxy.port) == "HTTP/1.1 204 No Content\r\n\r\n")
                origin.get(8, TimeUnit.SECONDS)
                check(proxy.history().size == 1)
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    test("inspected HTTPS streams a large binary upload and retains only a canonical prefix") {
        val body = ByteArray(PlainHttpRequest.MAX_BODY + 17) { (it % 251).toByte() }
        withHttpsFixture(inspect = true, serverExchange = { peer ->
            check(readFixtureRequest(peer).substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1).contentEquals(body))
            peer.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
        }) { proxy, port, _ ->
            val raw = "POST https://localhost:$port/upload HTTP/1.1\r\nHost: localhost:$port\r\nContent-Length: ${body.size}\r\n\r\n" + body.toString(Charsets.ISO_8859_1)
            check(sendThroughProxy(raw, proxy.port).startsWith("HTTP/1.1 204"))
            dev.t4xsuite.contracts.proxyhistory.waitUntil { proxy.history().any { it.method == "POST" && it.state == ExchangeState.FORWARDED } }
            val captured = proxy.history().single { it.method == "POST" }.request
            check(captured.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1).contentEquals(body.copyOf(PlainHttpRequest.MAX_BODY)))
            check("Content-Length: ${PlainHttpRequest.MAX_BODY}\r\n" in captured)
        }
    }
    test("manual Expect queues the complete body after local Continue without an early origin dial") {
        ServerSocket(0).use { server ->
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val dials = java.util.concurrent.atomic.AtomicInteger()
            val proxy = LocalProxy(object : LocalProxy.Listener {
                override fun changed() = Unit
                override fun waiting(request: InterceptedRequest) {
                    check(dials.get() == 0 && request.rawRequest.endsWith("abcdef"))
                    check(request.continueOriginal())
                }
            })
            proxy.setSocketProtector { dials.incrementAndGet(); true }
            try {
                val origin = executor.submit { server.accept().use { peer ->
                    peer.soTimeout = 5000
                    val raw = readFixtureRequest(peer)
                    check(raw.endsWith("abcdef") && "Expect:" !in raw)
                    peer.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                } }
                proxy.start(); proxy.setIntercept(true)
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 5000
                    val authority = "127.0.0.1:${server.localPort}"
                    client.getOutputStream().apply { write("POST http://$authority/ HTTP/1.1\r\nHost: $authority\r\nContent-Length: 6\r\nExpect: 100-continue\r\n\r\n".toByteArray()); flush() }
                    check(readFixtureRequest(client, body = false).startsWith("HTTP/1.1 100"))
                    check(dials.get() == 0 && proxy.pending().isEmpty())
                    client.getOutputStream().apply { write("abcdef".toByteArray()); flush() }
                    check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 204"))
                }
                origin.get(8, TimeUnit.SECONDS)
            } finally { proxy.stop(); executor.shutdownNow() }
        }
    }
    for (chunked in listOf(false, true)) for (expect in listOf(false, true))
        test("large upload streams before completion with exact 1 MiB History prefix (chunked=$chunked expect=$expect)") {
            ServerSocket(0).use { server ->
                val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
                val directory = java.nio.file.Files.createTempDirectory(java.io.File("build").toPath(), "upload-prefix-").toFile()
                val proxy = LocalProxy(silentListener(), directory)
                val prefixArrived = CountDownLatch(1)
                val body = ByteArray(PlainHttpRequest.MAX_BODY + 8193) { (it % 251).toByte() }
                val duplicate = "X-Note:\t first \t\r\nx-NOTE:second\r\nCookie: a=1\r\nCookie: b=2\r\n"
                try {
                    val origin = executor.submit {
                        server.accept().use { peer ->
                            peer.soTimeout = 6000
                            val head = readFixtureRequest(peer, body = false)
                            check(head.startsWith("POST /changed?q=new HTTP/1.1")) { head }
                            check(duplicate in head && "X-Upload: yes\r\n" in head) { head }
                            if (expect) peer.getOutputStream().apply { write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); flush() }
                            val wirePrefix = (if (chunked) "${body.size.toString(16)};part=one\r\n".toByteArray() else byteArrayOf()) + body.copyOfRange(0, 8192)
                            check(peer.getInputStream().readNBytes(wirePrefix.size).contentEquals(wirePrefix))
                            prefixArrived.countDown()
                            check(peer.getInputStream().readNBytes(body.size - 8192).contentEquals(body.copyOfRange(8192, body.size)))
                            if (chunked) {
                                val end = "\r\n0\r\nX-End: intact\r\n\r\n".toByteArray()
                                check(peer.getInputStream().readNBytes(end.size).contentEquals(end))
                            }
                            peer.getOutputStream().apply { write("HTTP/1.1 204 No Content\r\n\r\n".toByteArray()); flush() }
                            check(readFixtureRequest(peer).startsWith("GET /next HTTP/1.1"))
                            peer.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                    }
                    proxy.start(); proxy.setIntercept(true)
                    proxy.interceptRules = InterceptRuleConfig(enabled = true, includePatterns = listOf("/manual"))
                    proxy.matchReplaceRules = listOf(
                        MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_HEADER, match = "", replace = "X-Upload: yes"),
                        MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_FIRST_LINE, match = "/upload", replace = "/changed"),
                        MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_PARAM_VALUE, match = "old", replace = "new"))
                    Socket("127.0.0.1", proxy.port).use { client ->
                        client.soTimeout = 6000
                        val authority = "127.0.0.1:${server.localPort}"
                        val framing = if (chunked) "Transfer-Encoding: chunked\r\nTrailer: X-End" else "Content-Length: ${body.size}"
                        client.getOutputStream().apply {
                            write(("POST http://$authority/upload?q=old HTTP/1.1\r\nHost: $authority\r\n$duplicate$framing\r\n" +
                                (if (expect) "Expect: 100-continue\r\n" else "") + "\r\n").toByteArray())
                            flush()
                        }
                        if (expect) check(readFixtureRequest(client, body = false).startsWith("HTTP/1.1 100"))
                        client.getOutputStream().apply {
                            if (chunked) write("${body.size.toString(16)};part=one\r\n".toByteArray())
                            write(body, 0, 8192); flush()
                        }
                        check(prefixArrived.await(3, TimeUnit.SECONDS)) { "Upload buffered before origin received prefix" }
                        client.getOutputStream().apply {
                            write(body, 8192, body.size - 8192)
                            if (chunked) write("\r\n0\r\nX-End: intact\r\n\r\n".toByteArray())
                            write("GET http://$authority/next HTTP/1.1\r\nHost: $authority\r\nConnection: close\r\n\r\n".toByteArray()); flush()
                        }
                        val response = client.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                        check(response.split("HTTP/1.1 204").size == 3) { response }
                    }
                    origin.get(8, TimeUnit.SECONDS)
                    dev.t4xsuite.contracts.proxyhistory.waitUntil { proxy.history().size == 2 && proxy.history().last().requestBodySpool != null }
                    val row = proxy.history().last()
                    check(row.state == ExchangeState.FORWARDED && row.requestBodySpool!!.length == PlainHttpRequest.MAX_BODY)
                    check(proxy.loadBody(row.requestBodySpool!!).contentEquals(body.copyOf(PlainHttpRequest.MAX_BODY)))
                    check(proxy.pending().isEmpty())
                } finally {
                    proxy.stop(); executor.shutdownNow()
                    directory.listFiles()?.forEach { it.delete() }; directory.delete()
                }
            }
        }
    test("large intercepted and body-edited uploads return 413 without dialing or enqueueing") {
        for (manual in listOf(false, true)) for (chunked in listOf(false, true)) for (expect in listOf(false, true)) {
            val proxy = LocalProxy(silentListener())
            val dials = java.util.concurrent.atomic.AtomicInteger()
            proxy.setSocketProtector { dials.incrementAndGet(); true }
            proxy.start(); proxy.setIntercept(manual)
            if (!manual) proxy.matchReplaceRules = listOf(MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_BODY, match = "x", replace = "y"))
            try {
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 4000
                    val framing = if (chunked) "Transfer-Encoding: chunked" else "Content-Length: ${PlainHttpRequest.MAX_BODY + 1}"
                    client.getOutputStream().apply {
                        write(("POST http://127.0.0.1:1/manual HTTP/1.1\r\nHost: 127.0.0.1:1\r\n$framing\r\n" +
                            (if (expect) "Expect: 100-continue\r\n" else "") + "\r\n").toByteArray()); flush()
                    }
                    if (chunked) {
                        if (expect) check(readFixtureRequest(client, body = false).startsWith("HTTP/1.1 100"))
                        client.getOutputStream().apply { write("100001\r\n".toByteArray()); flush() }
                    }
                    check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 413"))
                }
                check(dials.get() == 0 && proxy.pending().isEmpty())
            } finally { proxy.stop() }
        }
    }
    test("form parameter rules buffer large bodies even with repeated Content-Type fields") {
        val proxy = LocalProxy(silentListener()); proxy.start()
        proxy.matchReplaceRules = listOf(MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_PARAM_VALUE, match = "x", replace = "y"))
        try {
            val raw = "POST http://127.0.0.1:1/form HTTP/1.1\r\nHost: 127.0.0.1:1\r\n" +
                "Content-Type: text/plain\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: ${PlainHttpRequest.MAX_BODY + 1}\r\n\r\n"
            check(sendThroughProxy(raw, proxy.port).startsWith("HTTP/1.1 413"))
            check(proxy.history().isEmpty())
        } finally { proxy.stop() }
    }
    test("benign duplicate headers survive editor and parser while routing and framing duplicates fail closed") {
        val raw = "GET http://example.test/a HTTP/1.1\r\nHost: example.test\r\nX-Test:\t first \t\r\nx-test:second\r\nCookie: a=1\r\nCookie: b=2\r\n\r\n"
        check(PlainHttpRequest.parse(raw.toByteArray())!!.raw == raw)
        check(HttpMessageEditor.request(raw, raw) == raw)
        for (value in listOf("\u000bvalue", "value\u000c", "value\u007f")) {
            val candidate = raw.replace("second", value)
            check(PlainHttpRequest.parse(candidate.toByteArray()) == null)
            check(runCatching { HttpMessageEditor.request(candidate, raw) }.isFailure)
        }
        for (field in listOf("Host: example.test", "Content-Length: 0", "Transfer-Encoding: chunked", "Expect: 100-continue", "Upgrade: websocket", "Proxy-Authorization: Basic eA==")) {
            val extra = "$field\r\n${field.lowercase()}\r\n"
            val candidate = raw.replace("X-Test:", extra + "X-Test:")
            check(PlainHttpRequest.parse(candidate.toByteArray()) == null)
            check(runCatching { HttpMessageEditor.request(candidate, raw) }.isFailure)
            val proxy = LocalProxy(silentListener()); proxy.start()
            try {
                check(sendThroughProxy(candidate, proxy.port).startsWith("HTTP/1.1 502"))
                check(proxy.history().isEmpty())
            } finally { proxy.stop() }
        }
        val injection = MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_HEADER, match = "second", replace = "second\r\nInjected: yes")
        check(MatchReplaceEngine.applyRequestRules(PlainHttpRequest.parse(raw.toByteArray())!!, listOf(injection)).raw == raw)
        for (field in listOf("Connection: content-length", "Connection: X-Test", "TE: trailers", "Keep-Alive: timeout=5")) {
            check(PlainHttpRequest.parse(raw.replace("X-Test:", "$field\r\nX-Test:").toByteArray()) == null)
        }
    }
    test("malformed streamed chunks and unsafe trailers close both sides without parsing another request") {
        for (wire in listOf("1;=bad\r\nx\r\n0\r\n\r\n", "1;part=\"unterminated\r\nx\r\n0\r\n\r\n",
            "1\r\nxXX", "2\r\nx", "10000001\r\n", "0\r\nHost: attacker.test\r\n\r\n", "0\r\nTE: trailers\r\n\r\n")) {
            ServerSocket(0).use { server ->
                val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
                val proxy = LocalProxy(silentListener())
                try {
                    val origin = executor.submit<String> { server.accept().use { peer ->
                        peer.soTimeout = 5000
                        val head = readFixtureRequest(peer, body = false)
                        check("Transfer-Encoding: chunked" in head)
                        peer.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                    } }
                    proxy.start()
                    Socket("127.0.0.1", proxy.port).use { client ->
                        client.soTimeout = 5000
                        val authority = "127.0.0.1:${server.localPort}"
                        client.getOutputStream().apply {
                            write("POST http://$authority/upload HTTP/1.1\r\nHost: $authority\r\nTransfer-Encoding: chunked\r\n\r\n$wire".toByteArray()); flush()
                            if (wire != "2\r\nx") write("GET http://$authority/next HTTP/1.1\r\nHost: $authority\r\n\r\n".toByteArray())
                            flush()
                        }
                        client.shutdownOutput()
                        check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).startsWith("HTTP/1.1 502"))
                    }
                    val forwarded = origin.get(8, TimeUnit.SECONDS)
                    check("attacker.test" !in forwarded && "TE: trailers" !in forwarded && "GET /next" !in forwarded)
                    dev.t4xsuite.contracts.proxyhistory.waitUntil { proxy.history().singleOrNull()?.state == ExchangeState.FAILED }
                } finally { proxy.stop(); executor.shutdownNow() }
            }
        }
    }
}

private fun httpsRequest(port: Int) = "GET https://localhost:$port/page?q=1 HTTP/1.1\r\nHost: localhost:$port\r\n\r\n"

private fun silentListener() = object : LocalProxy.Listener {
    override fun changed() = Unit
    override fun waiting(request: InterceptedRequest) { request.continueOriginal() }
}

/** Test-scoped CA trust, always restored; production never installs a permissive trust manager. */
private fun withHttpsFixture(
    inspect: Boolean,
    intercept: ((InterceptedRequest) -> Unit)? = null,
    expectServerFailure: Boolean = false,
    serverExchange: ((Socket) -> Unit)? = null,
    spoolDirectory: java.io.File? = null,
    serverExchanges: Int = 1,
    interceptResponse: ((InterceptedResponse) -> Unit)? = null,
    block: (LocalProxy, Int, AtomicReference<String>) -> Unit,
) {
    val ca = TestCertificates.ca
    val leaf = TestCertificates.leaf("localhost")
    val password = "fixture".toCharArray()
    val keys = KeyStore.getInstance("JKS").apply {
        load(null, null)
        setKeyEntry("server", leaf.pair.private, password, arrayOf(leaf.certificate, ca.certificate))
    }
    val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
    val serverContext = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
    val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("fixture", ca.certificate) }
    val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
    val clientContext = SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }
    val previous = SSLContext.getDefault()
    SSLContext.setDefault(clientContext)
    try {
        (serverContext.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { upstream ->
            upstream.soTimeout = 30000
            val received = AtomicReference("")
            val failure = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    repeat(serverExchanges) { upstream.accept().use { peer ->
                        peer.soTimeout = 8000
                        if (serverExchange != null) serverExchange(peer) else {
                            received.set(readFixtureRequest(peer))
                            val body = "fixture javascript"
                            peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                        }
                    } }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val proxy = LocalProxy(object : LocalProxy.Listener {
                override fun changed() = Unit
                override fun waiting(request: InterceptedRequest) { intercept?.invoke(request) ?: request.continueOriginal() }
                override fun waiting(response: InterceptedResponse) { interceptResponse?.invoke(response) ?: response.continueOriginal() }
            }, spoolDirectory)
            proxy.start()
            proxy.setTlsInspection(inspect, if (inspect) ca else null)
            proxy.setIntercept(intercept != null)
            try {
                block(proxy, upstream.localPort, received)
                worker.join(10000)
                check(!worker.isAlive) { "TLS fixture did not finish" }
                if (!expectServerFailure) failure.get()?.let { throw AssertionError("TLS fixture failed", it) }
            } finally { proxy.stop() }
        }
    } finally { SSLContext.setDefault(previous) }
}

private fun readFixtureRequest(socket: Socket, body: Boolean = true): String {
    val input = socket.getInputStream()
    val out = java.io.ByteArrayOutputStream()
    var tail = 0
    while (out.size() < PlainHttpRequest.MAX_HEAD) {
        val next = input.read()
        check(next >= 0) { "Incomplete fixture request" }
        out.write(next)
        tail = (tail shl 8) or next
        if (tail == 0x0D0A0D0A) {
            val header = out.toString(Charsets.ISO_8859_1.name())
            val length = header.lineSequence().firstOrNull { it.startsWith("Content-Length:", true) }
                ?.substringAfter(':')?.trim()?.toInt() ?: 0
            if (body && header.contains("Transfer-Encoding: chunked", true)) {
                fun line(): String {
                    val bytes = java.io.ByteArrayOutputStream()
                    while (true) {
                        val b = input.read(); check(b >= 0)
                        if (b == 13) { check(input.read() == 10); return bytes.toString("ISO-8859-1") }
                        bytes.write(b)
                    }
                }
                while (true) {
                    val size = line().substringBefore(';').toInt(16)
                    if (size == 0) { while (line().isNotEmpty()) Unit; break }
                    val bytes = input.readNBytes(size); check(bytes.size == size); out.write(bytes)
                    check(line().isEmpty())
                }
            } else if (body) { val bytes = input.readNBytes(length); check(bytes.size == length); out.write(bytes) }
            return out.toString(Charsets.ISO_8859_1.name())
        }
    }
    error("Fixture headers too large")
}

/** Proxy-only test driver; the production Repeater deliberately has no proxy transport. */
private fun sendThroughProxy(raw: String, proxyPort: Int): String = Socket("127.0.0.1", proxyPort).use { socket ->
    socket.soTimeout = 8000
    val uri = java.net.URI(raw.substringBefore("\r\n").split(' ')[1])
    fun exchange(peer: Socket, wire: String): String {
        peer.getOutputStream().apply { write(wire.toByteArray(Charsets.ISO_8859_1)); flush() }
        return peer.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
    }
    if (uri.scheme == "https") {
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val authority = "$host:$port"
        socket.getOutputStream().apply {
            write("CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n".toByteArray())
            flush()
        }
        val head = java.io.ByteArrayOutputStream()
        var tail = 0
        while (tail != 0x0D0A0D0A) {
            val next = socket.getInputStream().read()
            check(next >= 0 && head.size() < PlainHttpRequest.MAX_HEAD)
            head.write(next)
            tail = (tail shl 8) or next
        }
        check(head.toString("ISO-8859-1").startsWith("HTTP/1.1 200"))
        val factory = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
        (factory.createSocket(socket, host, port, true) as javax.net.ssl.SSLSocket).use { tls ->
            tls.soTimeout = 8000
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            tls.startHandshake()
            val path = uri.rawPath.ifEmpty { "/" } + uri.rawQuery?.let { "?$it" }.orEmpty()
            exchange(tls, "${raw.substringBefore(' ')} $path HTTP/1.1" + raw.substring(raw.indexOf("\r\n")))
        }
    } else exchange(socket, raw)
}
