package dev.t4xsuite.contracts.matchreplace

import dev.t4xsuite.proxy.*
import com.google.gson.Gson
import dev.t4xsuite.tests.TestCertificates
import dev.t4xsuite.contracts.proxyhistory.readHead
import dev.t4xsuite.contracts.proxyhistory.send
import dev.t4xsuite.contracts.proxyhistory.waitUntil
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.*

private fun rule(type: MatchReplaceType, match: String, replace: String, regex: Boolean = false) =
    MatchReplaceRule(enabled = true, type = type, match = match, replace = replace, isRegex = regex)
private fun request(body: String = "", query: String = "", extra: String = "", scheme: String = "http") =
    requireNotNull(PlainHttpRequest.parse(("POST $scheme://example.test/path$query HTTP/1.1\r\nHost: example.test\r\n" + extra +
        "Content-Length: ${body.length}\r\n\r\n$body").toByteArray(Charsets.ISO_8859_1), scheme))
private fun apply(request: PlainHttpRequest, vararg rules: MatchReplaceRule) = MatchReplaceEngine.applyRequestRules(request, rules.toList())
private fun response(body: String, vararg rules: MatchReplaceRule, fields: List<Pair<String, String>> = listOf("Content-Length" to body.length.toString())) =
    MatchReplaceEngine.applyResponseRules("HTTP/1.1 200 OK", fields, body.toByteArray(Charsets.ISO_8859_1), rules.toList())

fun runTests() {
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS Match & Replace: $name") }
    test("starter inventory is valid, disabled and independent") {
        val rules = MatchReplaceEngine.defaultStarterRules()
        check(rules.size == 3 && rules.none { it.enabled } && MatchReplaceEngine.validateRules(rules) == null)
        check(rules.map { it.comment } == listOf("Bypass IP restriction header", "Emulate iPhone User-Agent", "Strip HSTS response header"))
        check(apply(request(), *rules.toTypedArray()).raw == request().raw)
    }
    test("all field bounds, blank matches, invalid syntax, duplicates and 64-rule cap") {
        for (type in MatchReplaceType.entries) {
            val header = type == MatchReplaceType.REQUEST_HEADER || type == MatchReplaceType.RESPONSE_HEADER
            check((MatchReplaceEngine.validateRule(rule(type, "", "X-Test: value")) == null) == header)
            check(MatchReplaceEngine.validateRule(rule(type, " ", "x")) != null)
        }
        val valid = rule(MatchReplaceType.REQUEST_BODY, "a", "b")
        check(MatchReplaceEngine.validateRule(valid.copy(match = "[", isRegex = true))!!.contains("regular expression"))
        check(MatchReplaceEngine.validateRule(valid.copy(match = "a".repeat(513))) != null)
        check(MatchReplaceEngine.validateRule(valid.copy(replace = "a".repeat(2049))) != null)
        check(MatchReplaceEngine.validateRule(valid.copy(comment = "a".repeat(121))) != null)
        check(MatchReplaceEngine.validateRules(List(64) { valid.copy(id = "$it") }) == null)
        check(MatchReplaceEngine.validateRules(List(65) { valid.copy(id = "$it") }) != null)
        check(MatchReplaceEngine.validateRules(listOf(valid, valid)) != null)
        for (header in listOf("Missing colon", "X: a\r\nInjected: b", "Bad Name: x", "X: a\nb", "X: \u0000"))
            check(MatchReplaceEngine.validateRule(rule(MatchReplaceType.REQUEST_HEADER, "", header)) != null)
    }
    test("Gson preserves all rule fields, empty lists and maximum escaped rule sets") {
        val gson = Gson()
        val maximum = List(64) { index ->
            MatchReplaceRule(id = "rule-$index", enabled = index % 2 == 0,
                type = MatchReplaceType.entries[index % MatchReplaceType.entries.size],
                match = "<>&=".repeat(128), replace = "<>&=".repeat(512),
                comment = "<>&=".repeat(30), isRegex = index % 2 != 0)
        }
        check(MatchReplaceEngine.validateRules(maximum) == null)
        val json = gson.toJson(maximum)
        check(json.length > 512 * 1024 && json.length <= 2 * 1024 * 1024)
        check(gson.fromJson(json, Array<MatchReplaceRule>::class.java).toList() == maximum)
        check(gson.fromJson(gson.toJson(emptyList<MatchReplaceRule>()), Array<MatchReplaceRule>::class.java).isEmpty())
    }
    test("request header append, literal replacement, regex capture, deletion and order") {
        val result = apply(request(extra = "User-Agent: Desktop\r\nX-Remove: yes\r\n"),
            rule(MatchReplaceType.REQUEST_HEADER, "", "X-Test: one"),
            rule(MatchReplaceType.REQUEST_HEADER, "X-Test: one", "X-Test: two"),
            rule(MatchReplaceType.REQUEST_HEADER, "^User-Agent: (.*)$", "User-Agent: Mobile/$1", true),
            rule(MatchReplaceType.REQUEST_HEADER, "^X-Remove:.*$", "", true))
        check("X-Test: two\r\n" in result.raw && "User-Agent: Mobile/Desktop\r\n" in result.raw && "X-Remove" !in result.raw)
    }
    test("response headers append, regex replace/delete and preserve repeated cookies") {
        val result = response("old", rule(MatchReplaceType.RESPONSE_HEADER, "", "X-Added: yes"),
            rule(MatchReplaceType.RESPONSE_HEADER, "^X-Added:.*$", "X-Added: changed", true),
            rule(MatchReplaceType.RESPONSE_HEADER, "^Strict-Transport-Security:.*$", "", true),
            fields = listOf("Content-Length" to "3", "Strict-Transport-Security" to "max-age=100", "Set-Cookie" to "a=1", "Set-Cookie" to "b=2"))
        check("X-Added" to "changed" in result.headers && result.headers.none { it.first == "Strict-Transport-Security" })
        check(result.headers.count { it.first == "Set-Cookie" } == 2)
    }
    test("request and response body edits preserve Latin-1 bytes and recalculate length") {
        val request = apply(request("caf\u00e9"), rule(MatchReplaceType.REQUEST_BODY, "caf", "coffee"))
        check(request.raw.endsWith("coffee\u00e9") && "Content-Length: 7\r\n" in request.raw)
        val response = response("old\u00ff", rule(MatchReplaceType.RESPONSE_BODY, "old", "new-long"))
        check(response.body.contentEquals("new-long\u00ff".toByteArray(Charsets.ISO_8859_1)))
        check("Content-Length" to "9" in response.headers)
        val get = requireNotNull(PlainHttpRequest.parse("GET http://example.test/ HTTP/1.1\r\nHost: example.test\r\n\r\n".toByteArray()))
        check("Content-Length: 1" in apply(get, rule(MatchReplaceType.REQUEST_BODY, "^$", "x", true)).raw)
    }
    test("query and form names/values encode delimiters safely and preserve untouched bytes") {
        val input = request("old=a%2Bb&keep=%2f&old=one+two&flag&empty=", "?old=a%2Bb&keep=%2f&old=one+two&flag&empty=",
            "Content-Type: application/x-www-form-urlencoded; charset=UTF-8\r\n")
        val result = apply(input, rule(MatchReplaceType.REQUEST_PARAM_NAME, "old", "new&key"),
            rule(MatchReplaceType.REQUEST_PARAM_VALUE, "a+b", "x=y &\u00e9"), rule(MatchReplaceType.REQUEST_PARAM_VALUE, "one two", "three four"))
        val expected = "new%26key=x%3Dy+%26%C3%A9&keep=%2f&new%26key=three+four&flag&empty="
        check(result.target.endsWith("?$expected") && result.raw.endsWith("\r\n\r\n$expected"))
        check("Content-Length: ${expected.length}\r\n" in result.raw)
        check(apply(request("old=1", extra = "Content-Type: text/plain\r\n"), rule(MatchReplaceType.REQUEST_PARAM_NAME, "old", "new")).raw.endsWith("old=1"))
    }
    test("first line supports method/path edits and retains HTTP/HTTPS authority and scheme") {
        for (scheme in listOf("http", "https")) {
            val input = request(scheme = scheme)
            val result = apply(input, rule(MatchReplaceType.REQUEST_FIRST_LINE, "POST (.*)/path HTTP/1\\.1", "PUT $1/new?x=1 HTTP/1.1", true))
            check(result.method == "PUT" && result.target == "$scheme://example.test/new?x=1")
            for ((from, to) in listOf("example.test" to "evil.test", "$scheme://" to "${if (scheme == "http") "https" else "http"}://", "POST" to "CONNECT", "HTTP/1.1" to "HTTP/2"))
                check(apply(input, rule(MatchReplaceType.REQUEST_FIRST_LINE, from, to)) == input)
        }
    }
    test("header injection, Host and framing edits cannot invalidate requests") {
        val input = request("abc", extra = "X-Test: a\r\n")
        val rejected = apply(input, rule(MatchReplaceType.REQUEST_HEADER, "X-Test: a", "X-Test: b\r\nInjected: c"))
        check(rejected == input)
        for (bad in listOf(rule(MatchReplaceType.REQUEST_HEADER, "", "Host: evil.test"),
            rule(MatchReplaceType.REQUEST_HEADER, "Host: example.test", "Host: evil.test"),
            rule(MatchReplaceType.REQUEST_HEADER, "Content-Length: 3", "Content-Length: 1"),
            rule(MatchReplaceType.REQUEST_HEADER, "", "Transfer-Encoding: chunked"),
            rule(MatchReplaceType.REQUEST_HEADER, "", "TE: trailers"),
            rule(MatchReplaceType.REQUEST_HEADER, "", "Trailer: X-Test"),
            rule(MatchReplaceType.REQUEST_HEADER, "X-Test: a", "invalid"))) check(apply(input, bad) == input)
    }
    test("expansion, invalid replacement groups, hostile regex and header caps retain valid input") {
        val input = request("a".repeat(PlainHttpRequest.MAX_BODY))
        check(apply(input, rule(MatchReplaceType.REQUEST_BODY, "a", "aa")) == input)
        val smaller = request("a".repeat(16000) + "!")
        check(apply(smaller, rule(MatchReplaceType.REQUEST_BODY, "(a+)+$", "x", true)) == smaller)
        check(apply(request("aa"), rule(MatchReplaceType.REQUEST_BODY, "(a)", "$9", true)) == request("aa"))
        check(response("a".repeat(PlainHttpRequest.MAX_BODY), rule(MatchReplaceType.RESPONSE_BODY, "a", "aa")).body.size == PlainHttpRequest.MAX_BODY)
        val many = (1..98).joinToString("") { "X-$it: x\r\n" }
        val bounded = request(extra = many)
        check(apply(bounded, rule(MatchReplaceType.REQUEST_HEADER, "", "X-Overflow: x")) == bounded)
    }
    test("chunked, HEAD and no-body statuses keep framing; body rules never edit chunk syntax") {
        val fields = listOf("Transfer-Encoding" to "chunked", "X-Test" to "a")
        val result = response("3\r\nold\r\n0\r\n\r\n", rule(MatchReplaceType.RESPONSE_BODY, "old", "longer"),
            rule(MatchReplaceType.RESPONSE_HEADER, "Transfer-Encoding: chunked", "Content-Length: 3"), fields = fields)
        check(result.headers == fields && result.body.toString(Charsets.ISO_8859_1).contains("old"))
        for (status in listOf("HTTP/1.1 204 No Content", "HTTP/1.1 304 Not Modified", "HTTP/1.1 101 Switching Protocols")) {
            val out = MatchReplaceEngine.applyResponseRules(status, listOf("Content-Length" to "100"), ByteArray(0), listOf(rule(MatchReplaceType.RESPONSE_BODY, "^$", "oops", true)))
            check(out.body.isEmpty() && out.headers.single().second == "100")
        }
        val head = MatchReplaceEngine.applyResponseRules("HTTP/1.1 200 OK", listOf("Content-Length" to "100"), ByteArray(0),
            listOf(rule(MatchReplaceType.RESPONSE_HEADER, "", "X-Test: yes")), "HEAD")
        check(head.body.isEmpty() && "Content-Length" to "100" in head.headers)
    }

    val active = listOf(rule(MatchReplaceType.REQUEST_HEADER, "", "X-Rule: active"),
        rule(MatchReplaceType.REQUEST_FIRST_LINE, "/before", "/after"),
        rule(MatchReplaceType.REQUEST_BODY, "old", "new-long"),
        rule(MatchReplaceType.RESPONSE_HEADER, "^Strict-Transport-Security:.*$", "", true),
        rule(MatchReplaceType.RESPONSE_HEADER, "", "X-Reply: active"),
        rule(MatchReplaceType.RESPONSE_BODY, "old", "rewritten"))
    fun listener() = object : LocalProxy.Listener {
        override fun changed() = Unit
        override fun waiting(request: InterceptedRequest) {
            check(request.exchange.target.endsWith("/after"))
            check(request.exchange.request.contains("X-Rule: active"))
            check(request.continueOriginal())
        }
        override fun waiting(response: InterceptedResponse) {
            check(response.exchange.responseBody.toString(Charsets.ISO_8859_1) == "rewritten")
            check(response.exchange.responseHeaders.contains("X-Reply: active"))
            check(response.continueOriginal())
        }
    }
    fun upstream(peer: Socket, transformed: Boolean, chunked: Boolean = false, head: Boolean = false) {
        peer.soTimeout = 8000
        val headers = readHead(peer)
        check(headers.startsWith("${if (head) "HEAD" else "POST"} /${if (transformed) "after" else "before"} HTTP/1.1"))
        check(("X-Rule: active" in headers) == transformed)
        if (!head) {
            val expected = if (transformed) "new-long" else "old"
            val body = ByteArray(expected.length)
            java.io.DataInputStream(peer.getInputStream()).readFully(body)
            check(body.toString(Charsets.ISO_8859_1) == expected)
            check("Content-Length: ${expected.length}\r\n" in headers)
        }
        send(peer, "HTTP/1.1 200 OK\r\nStrict-Transport-Security: max-age=100\r\n" +
            (if (chunked) "Transfer-Encoding: chunked" else "Content-Length: 3") + "\r\nConnection: close\r\n\r\n" +
            if (head) "" else if (chunked) "3\r\nold\r\n0\r\n\r\n" else "old")
    }
    fun client(peer: Socket, authority: String, absolute: Boolean, transformed: Boolean, chunked: Boolean = false, head: Boolean = false,
               capturedChunked: Boolean = false) {
        peer.soTimeout = 8000
        send(peer, "${if (head) "HEAD" else "POST"} ${if (absolute) "http://$authority" else ""}/before HTTP/1.1\r\nHost: $authority\r\n" +
            if (head) "\r\n" else "Content-Length: 3\r\n\r\nold")
        val reply = peer.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
        check(reply.startsWith("HTTP/1.1 200")) { reply }
        check(("X-Reply: active" in reply) == transformed && ("Strict-Transport-Security:" in reply) != transformed)
        check(reply.substringAfter("\r\n\r\n") == if (head) "" else if (capturedChunked) "old" else if (chunked) "3\r\nold\r\n0\r\n\r\n" else if (transformed) "rewritten" else "old") { reply }
        if (capturedChunked) check("Content-Length: 3\r\n" in reply && "Transfer-Encoding:" !in reply) { reply }
        if (!chunked) check("Content-Length: ${if (transformed && !head) 9 else 3}\r\n" in reply) { reply }
    }
    test("live HTTP rules precede manual waits, History and forwarding; streaming/HEAD remain framed") {
        for (pause in listOf(false, true)) for (variant in listOf("buffered", "chunked", "head")) {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 8000
                val worker = Executors.newSingleThreadExecutor()
                val proxy = LocalProxy(if (variant == "buffered") listener() else object : LocalProxy.Listener {
                    override fun changed() = Unit
                    override fun waiting(request: InterceptedRequest) { check(request.continueOriginal()) }
                    override fun waiting(response: InterceptedResponse) { check(response.continueOriginal()) }
                })
                try {
                    proxy.start(); proxy.setIntercept(pause); proxy.setInterceptResponses(pause)
                    proxy.matchReplaceRules = active // A running proxy picks up the new snapshot immediately.
                    val future = worker.submit { server.accept().use { upstream(it, true, variant == "chunked", variant == "head") } }
                    Socket("127.0.0.1", proxy.port).use { client(it, "127.0.0.1:${server.localPort}", true, true, variant == "chunked", variant == "head",
                        capturedChunked = pause && variant == "chunked") }
                    future.get(10, TimeUnit.SECONDS)
                    waitUntil { proxy.history().singleOrNull()?.state == ExchangeState.FORWARDED }
                    val row = proxy.history().single()
                    check(row.target.endsWith("/after") && "X-Rule: active" in row.request && "X-Reply: active" in row.responseHeaders)
                    if (variant == "buffered") check(row.responseBody.toString(Charsets.ISO_8859_1) == "rewritten")
                } finally { proxy.stop(); worker.shutdownNow() }
            }
        }
    }
    test("real inspected HTTPS applies both directions; opaque CONNECT leaves TLS bytes untouched") {
        val ca = TestCertificates.ca
        val leaf = TestCertificates.leaf("localhost")
        val keys = KeyStore.getInstance("PKCS12").apply {
            load(null, null); setKeyEntry("server", leaf.pair.private, null, arrayOf(leaf.certificate, ca.certificate))
        }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, null) }
        val serverContext = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("fixture", ca.certificate) }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        val browserContext = SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }
        val previous = SSLContext.getDefault()
        SSLContext.setDefault(browserContext)
        try { for (inspect in listOf(true, false)) {
            serverContext.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 8000
                val worker = Executors.newSingleThreadExecutor()
                val proxy = LocalProxy(listener())
                try {
                    proxy.matchReplaceRules = active
                    proxy.start(if (inspect) ca else null)
                    if (inspect) { proxy.setIntercept(true); proxy.setInterceptResponses(true) }
                    val future = worker.submit { server.accept().use { upstream(it, inspect) } }
                    Socket("127.0.0.1", proxy.port).use { raw ->
                        raw.soTimeout = 8000
                        val authority = "localhost:${server.localPort}"
                        send(raw, "CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n")
                        check(readHead(raw).startsWith("HTTP/1.1 200"))
                        (browserContext.socketFactory.createSocket(raw, "localhost", server.localPort, true) as SSLSocket).use { tls ->
                            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS"; applicationProtocols = arrayOf("http/1.1") }
                            tls.startHandshake(); client(tls, authority, false, inspect)
                        }
                    }
                    future.get(10, TimeUnit.SECONDS)
                    waitUntil { proxy.history().all { it.state == ExchangeState.FORWARDED } }
                    check(proxy.history().count { it.method != "CONNECT" } == if (inspect) 1 else 0)
                } finally { proxy.stop(); worker.shutdownNow() }
            }
        } } finally { SSLContext.setDefault(previous) }
    }
    println("PASS $count Match & Replace groups (MatchReplaceTestsKt)")
}
