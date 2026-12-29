package dev.t4xsuite.tests

import dev.t4xsuite.proxy.HttpMessageEditor
import dev.t4xsuite.proxy.PlainHttpRequest
import dev.t4xsuite.proxy.RepeaterClient
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

fun runRepeaterRegressions(test: (String, () -> Unit) -> Unit) {
    test("Repeater accepts bracketed IPv6 URL, Host, origin-form and cURL without literal SNI") {
        for (authority in listOf("[::1]", "[2606:4700:4700::1111]:8443", "[::ffff:192.0.2.1]:80")) {
            for (scheme in listOf("http", "https")) {
                val raw = HttpMessageEditor.request("GET $scheme://$authority/a?q=1 HTTP/1.1\nHost: $authority\n\n")
                val parsed = checkNotNull(dev.t4xsuite.proxy.PlainHttpRequest.parse(raw.toByteArray(), null))
                check(parsed.authority == authority && parsed.scheme == scheme)
                check(HttpMessageEditor.request("GET /a?q=1 HTTP/1.1\nHost: $authority", repeaterScheme = scheme) == raw)
                check(HttpMessageEditor.request("curl '$scheme://$authority/a?q=1'").contains("Host: $authority\r\n"))
                val host = HttpMessageEditor.targetHost(java.net.URI(parsed.target))
                check('[' !in host && ']' !in host)
                val params = RepeaterClient.tlsParameters(host, javax.net.ssl.SSLParameters())
                check(params.endpointIdentificationAlgorithm == "HTTPS" && params.serverNames.isEmpty())
            }
        }
        check(RepeaterClient.tlsParameters("127.0.0.1", javax.net.ssl.SSLParameters()).serverNames.isEmpty())
        val params = RepeaterClient.tlsParameters("example.test", javax.net.ssl.SSLParameters())
        check((params.serverNames.single() as javax.net.ssl.SNIHostName).asciiName == "example.test")
        for (authority in listOf("[::1", "::1]", "[:::1]", "[]", "::1", "[::1]:0", "[::1]:65536",
            "[::1]:", "user@[::1]", "[fe80::1%eth0]", "[fe80::1%25eth0]", "[::1]evil")) {
            check(runCatching { HttpMessageEditor.request("GET http://$authority/ HTTP/1.1\nHost: $authority\n\n") }.isFailure)
            check(runCatching { HttpMessageEditor.request("GET / HTTP/1.1\nHost: $authority", repeaterScheme = "http") }.isFailure)
            check(runCatching { HttpMessageEditor.request("curl 'http://$authority/'") }.isFailure)
        }
        check(runCatching { HttpMessageEditor.request("GET http://[::1]/ HTTP/1.1\nHost: [::2]\n\n") }.isFailure)
    }
    test("Repeater parses HTTP/2 and HTTP/2.0 drafts with relative and full-URL targets") {
        for (version in listOf("HTTP/2", "HTTP/2.0", "http/2", "Http/2.0")) {
            // Relative target: Repeater's transport choice supplies the scheme.
            val relative = HttpMessageEditor.request("GET /p?q=1 $version\nHost: example.test\n\n", repeaterScheme = "https")
            check(relative.startsWith("GET https://example.test/p?q=1 $version\r\n")) { relative }
            val parsedRelative = checkNotNull(PlainHttpRequest.parse(relative.toByteArray(), null, allowWorkbenchVersions = true))
            check(parsedRelative.version == "HTTP/2" && parsedRelative.scheme == "https" &&
                parsedRelative.target == "https://example.test/p?q=1")
            // Full URL target.
            val absolute = HttpMessageEditor.request("POST https://example.test/a?b=2 $version\nHost: example.test\nContent-Length: 1\n\nx")
            val parsedAbsolute = checkNotNull(PlainHttpRequest.parse(absolute.toByteArray(), null, allowWorkbenchVersions = true))
            check(parsedAbsolute.version == "HTTP/2" && parsedAbsolute.method == "POST" &&
                parsedAbsolute.authority == "example.test" && absolute.startsWith("POST https://example.test/a?b=2 $version"))
            // The proxy/browser parser still refuses anything but HTTP/1.1.
            check(PlainHttpRequest.parse(relative.toByteArray(), null) == null)
        }
        // An explicit HTTP/1.1 or HTTP/1.0 line stays on its own version and normalizes 1.0 separately.
        val http11 = checkNotNull(PlainHttpRequest.parse(
            HttpMessageEditor.request("GET http://example.test/ HTTP/1.1\nHost: example.test\n\n").toByteArray(), null,
            allowWorkbenchVersions = true))
        check(http11.version == "HTTP/1.1")
        val http10 = checkNotNull(PlainHttpRequest.parse(
            HttpMessageEditor.request("GET http://example.test/ HTTP/1.0\nHost: example.test\n\n").toByteArray(), null,
            allowWorkbenchVersions = true))
        check(http10.version == "HTTP/1.0")
        // Unknown or downgraded versions stay rejected.
        for (bad in listOf("HTTP/3", "HTTP/2.1", "HTTP/1.2", "h2")) {
            check(PlainHttpRequest.parse("GET http://example.test/ $bad\r\nHost: example.test\r\n\r\n".toByteArray(),
                null, allowWorkbenchVersions = true) == null) { "accepted $bad" }
        }
        check(dev.t4xsuite.proxy.normalizedRequestVersion("HTTP/2.0") == "HTTP/2")
        check(dev.t4xsuite.proxy.normalizedRequestVersion("http/1.0") == "HTTP/1.0")
        check(dev.t4xsuite.proxy.normalizedRequestVersion("HTTP/9") == null)
    }
    test("HTTP/2 drafts dispatch with h2 ALPN and RFC 9113 field filtering, HTTP/1.1 drafts keep HTTP/1.1") {
        check(dev.t4xsuite.proxy.RepeaterClient.upstreamAlpn("HTTP/2").contentEquals(arrayOf("h2", "http/1.1")))
        check(dev.t4xsuite.proxy.RepeaterClient.upstreamAlpn("HTTP/1.1").contentEquals(arrayOf("http/1.1")))
        check(dev.t4xsuite.proxy.RepeaterClient.upstreamAlpn("HTTP/1.0").contentEquals(arrayOf("http/1.1")))
        // Without the native framer an h2 offer would have no reader, so only HTTP/1.1 is offered.
        check(dev.t4xsuite.proxy.RepeaterClient.upstreamAlpn("HTTP/2", h2FramerAvailable = false)
            .contentEquals(arrayOf("http/1.1")))
        check(dev.t4xsuite.proxy.RepeaterClient.wireDroppedFields("HTTP/2") ==
            setOf("connection", "proxy-connection", "keep-alive", "transfer-encoding", "upgrade", "te", "trailer"))
        check(dev.t4xsuite.proxy.RepeaterClient.wireDroppedFields("HTTP/1.1").isEmpty())
        // The h2 drop set is the shared RFC 9113 filter used by the proxy's HTTP/2 upstream path.
        val draft = listOf("Host" to "example.test", "Connection" to "keep-alive", "Keep-Alive" to "timeout=5",
            "Proxy-Connection" to "keep-alive", "TE" to "trailers", "Accept" to "*/*")
        val kept = dev.t4xsuite.proxy.h2RequestFields(draft).map { it.first }
        check("Connection" !in kept && "Keep-Alive" !in kept && "Proxy-Connection" !in kept)
        // `te: trailers` is the one TE form RFC 9113 permits, so it survives alongside ordinary fields.
        check(kept == listOf("Host", "TE", "Accept")) { kept.toString() }
    }
    test("HTTP/2 drafts send HTTP/1.1 wire framing to a loopback origin without hop-by-hop fields") {
        withHttpFixture(2, { peer, index ->
            val received = readDirectRequest(peer)
            val first = received.substringBefore("\r\n")
            // Both drafts normalize to HTTP/1.1 wire framing: the sender only speaks HTTP/1.1.
            check(first == "GET /path?q=1 HTTP/1.1") { "wire: $first" }
            check(!received.contains("Connection: keep-alive")) { received }
            check(!received.contains("Proxy-Connection", true)) { received }
            check(!received.contains("Keep-Alive", true)) { received }
            check(received.contains("Connection: close\r\n")) { received }
            reply(peer, if (index == 0) "http2-ok" else "http11-ok")
        }) { port ->
            val draft = "GET http://127.0.0.1:$port/path?q=1 HTTP/2\r\nHost: 127.0.0.1:$port\r\n" +
                "Connection: keep-alive\r\nKeep-Alive: timeout=5\r\nProxy-Connection: keep-alive\r\n\r\n"
            check(RepeaterClient.send(draft).endsWith("http2-ok"))
            val explicit = "GET http://127.0.0.1:$port/path?q=1 HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                "Connection: keep-alive\r\n\r\n"
            check(RepeaterClient.send(explicit).endsWith("http11-ok"))
        }
    }
    test("cURL --http2, --http2-prior-knowledge, --http1.1 and --http1.0 set the request-line version") {
        for (flag in listOf("--http2", "--http2-prior-knowledge")) {
            val result = checkNotNull(HttpMessageEditor.fromCurl("curl $flag 'https://example.test/a?b=2'"))
            // fromCurl returns origin-form for an unsent draft; the send path restores the absolute URL.
            check(result.raw.startsWith("GET /a?b=2 HTTP/2\r\n")) { "${result.raw}" }
            check(HttpMessageEditor.request(result.raw, repeaterScheme = "https")
                .startsWith("GET https://example.test/a?b=2 HTTP/2\r\n"))
            check(result.scheme == "https")
            // The origin-form draft carries no scheme; the send normalization promotes it to a full URL.
            check(PlainHttpRequest.parse(result.raw.toByteArray(), null, allowWorkbenchVersions = true) == null)
            val parsed = checkNotNull(PlainHttpRequest.parse(HttpMessageEditor.request(result.raw, repeaterScheme = "https")
                .toByteArray(), null, allowWorkbenchVersions = true))
            check(parsed.version == "HTTP/2" && parsed.authority == "example.test" && parsed.target.contains("?b=2"))
            // The URL and headers survive untouched apart from the selected version token.
            check("Host: example.test\r\n" in result.raw && result.raw.substringAfter("\r\n").startsWith("Host:"))
        }
        val http11 = checkNotNull(HttpMessageEditor.fromCurl("curl --http2 --http1.1 https://example.test/x"))
        check(http11.raw.startsWith("GET /x HTTP/1.1\r\n")) { http11.raw }
        val http10 = checkNotNull(HttpMessageEditor.fromCurl("curl --http1.0 https://example.test/x -H 'X-Test: yes'"))
        check(http10.raw.startsWith("GET /x HTTP/1.0\r\n")) { http10.raw }
        check("X-Test: yes\r\n" in http10.raw)
        // An inline form and a body still frame correctly.
        val data = checkNotNull(HttpMessageEditor.fromCurl("curl --http2 -X POST https://example.test/x --data-raw ab"))
        check(data.raw.startsWith("POST /x HTTP/2\r\n")) { data.raw }
        check(data.raw.endsWith("\r\n\r\nab"))
        // The exporter round-trips the explicit version flag.
        check("  --http2 \\\n" in HttpMessageEditor.copyAsCurl("GET https://example.test/ HTTP/2\r\nHost: example.test\r\n\r\n"))
        check("--http2" !in HttpMessageEditor.copyAsCurl("GET https://example.test/ HTTP/1.1\r\nHost: example.test\r\n\r\n"))
    }
    test("HTTP/2 draft negotiates h2 and reads a framed origin response") {
        if (!dev.t4xsuite.core.NativeCore.isAvailable.get()) {
            println("SKIP HTTP/2 native framer unavailable on this host")
            return@test
        }
        val leaf = TestCertificates.leaf("localhost")
        val password = "fixture".toCharArray()
        val keys = java.security.KeyStore.getInstance("JKS").apply {
            load(null, null)
            setKeyEntry("server", leaf.pair.private, password, arrayOf(leaf.certificate, TestCertificates.ca.certificate))
        }
        val km = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keys, password) }
        val serverContext = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
        val trust = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply {
            load(null, null); setCertificateEntry("fixture", TestCertificates.ca.certificate)
        }
        val tm = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(trust) }
        val clientContext = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }
        val previous = javax.net.ssl.SSLContext.getDefault()
        javax.net.ssl.SSLContext.setDefault(clientContext)
        try {
            (serverContext.serverSocketFactory.createServerSocket(0, 4,
                java.net.InetAddress.getByName("127.0.0.1")) as javax.net.ssl.SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val failure = AtomicReference<Throwable?>()
                val worker = Thread {
                    try {
                        (server.accept() as javax.net.ssl.SSLSocket).use { peer ->
                            peer.soTimeout = 8000
                            peer.sslParameters = peer.sslParameters.apply { applicationProtocols = arrayOf("h2", "http/1.1") }
                            peer.setHandshakeApplicationProtocolSelector { _, protocols ->
                                if ("h2" in protocols) "h2" else null
                            }
                            peer.startHandshake()
                            check(peer.applicationProtocol == "h2") { "origin ALPN ${peer.applicationProtocol}" }
                            dev.t4xsuite.core.H2Session.open(false)!!.use { session ->
                                peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                val preface = ByteArray(24)
                                var offset = 0
                                while (offset < preface.size) {
                                    val count = peer.getInputStream().read(preface, offset, preface.size - offset)
                                    check(count > 0); offset += count
                                }
                                check(session.feed(preface) != null)
                                var path: String? = null
                                var fields: List<Pair<String, String>> = emptyList()
                                var done = false
                                while (!done) {
                                    val buffer = ByteArray(16 * 1024)
                                    val count = peer.getInputStream().read(buffer)
                                    check(count > 0)
                                    val events = session.feed(buffer.copyOf(count)) ?: error("origin HTTP/2 error")
                                    for (event in events) {
                                        if (event is dev.t4xsuite.core.H2Event.Headers && !event.response) {
                                            val head = dev.t4xsuite.core.NativeProtocols.h2HeadersToHttp1(event.headers)
                                            path = head?.target
                                            fields = head?.headers.orEmpty()
                                        }
                                        if (event is dev.t4xsuite.core.H2Event.End && !event.response) done = true
                                    }
                                    peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                                }
                                check(path == "/h2-draft?q=1") { "origin path: $path" }
                                // RFC 9113 fields are absent; regular fields and the body arrived.
                                check(fields.none { it.first.equals("connection", true) || it.first.equals("keep-alive", true) }) {
                                    fields.toString()
                                }
                                check(session.sendHeaders(1, listOf(
                                    dev.t4xsuite.core.ProtocolHeader.of(":status", "200"),
                                    dev.t4xsuite.core.ProtocolHeader.of("content-type", "text/plain"),
                                    dev.t4xsuite.core.ProtocolHeader.of("content-length", "7"),
                                    dev.t4xsuite.core.ProtocolHeader.of("connection", "close")
                                ), false))
                                check(session.sendData(1, "h2-body".toByteArray(), true))
                                peer.getOutputStream().apply { write(session.takeOutbound()); flush() }
                            }
                        }
                    } catch (error: Throwable) { failure.set(error) }
                }.apply { isDaemon = true; start() }
                val draft = "GET https://localhost:${server.localPort}/h2-draft?q=1 HTTP/2\r\n" +
                    "Host: localhost:${server.localPort}\r\nConnection: keep-alive\r\nKeep-Alive: timeout=5\r\n\r\n"
                val response = RepeaterClient.send(draft)
                worker.join(8000)
                check(!worker.isAlive) { "h2 origin fixture did not finish" }
                failure.get()?.let { throw it }
                // The retained editor text renders the negotiated protocol and response body.
                check(response.startsWith("HTTP/2 200")) { response }
                check(!response.contains("Connection:", true)) { response }
                check(response.endsWith("h2-body")) { "[" + response.replace("\r","\\r").replace("\n","\\n") + "]" }
            }
        } finally { javax.net.ssl.SSLContext.setDefault(previous) }
    }
    test("HTTP/2 draft falls back to HTTP/1.1 wire when ALPN selects http/1.1") {
        val leaf = TestCertificates.leaf("localhost")
        val password = "fixture".toCharArray()
        val keys = java.security.KeyStore.getInstance("JKS").apply {
            load(null, null)
            setKeyEntry("server", leaf.pair.private, password, arrayOf(leaf.certificate, TestCertificates.ca.certificate))
        }
        val km = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keys, password) }
        val serverContext = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
        val trust = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply {
            load(null, null); setCertificateEntry("fixture", TestCertificates.ca.certificate)
        }
        val tm = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(trust) }
        val clientContext = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }
        val previous = javax.net.ssl.SSLContext.getDefault()
        javax.net.ssl.SSLContext.setDefault(clientContext)
        try {
            (serverContext.serverSocketFactory.createServerSocket(0, 4,
                java.net.InetAddress.getByName("127.0.0.1")) as javax.net.ssl.SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val failure = AtomicReference<Throwable?>()
                val worker = Thread {
                    try {
                        (server.accept() as javax.net.ssl.SSLSocket).use { peer ->
                            peer.soTimeout = 8000
                            peer.sslParameters = peer.sslParameters.apply { applicationProtocols = arrayOf("http/1.1") }
                            peer.setHandshakeApplicationProtocolSelector { _, protocols ->
                                if ("http/1.1" in protocols) "http/1.1" else null
                            }
                            peer.startHandshake()
                            check(peer.applicationProtocol == "http/1.1") { "origin ALPN ${peer.applicationProtocol}" }
                            val received = readDirectRequest(peer)
                            check(received.startsWith("GET /fallback?q=1 HTTP/1.1\r\n")) { received }
                            check(received.contains("Connection: close\r\n")) { received }
                            check(!received.contains("Keep-Alive:", true) && !received.contains("Proxy-Connection:", true)) { received }
                            reply(peer, "http11-fallback")
                        }
                    } catch (error: Throwable) { failure.set(error) }
                }.apply { isDaemon = true; start() }
                val draft = "GET https://localhost:${server.localPort}/fallback?q=1 HTTP/2\r\n" +
                    "Host: localhost:${server.localPort}\r\nConnection: keep-alive\r\nKeep-Alive: timeout=5\r\n\r\n"
                val response = RepeaterClient.send(draft)
                worker.join(8000)
                check(!worker.isAlive) { "HTTP/1.1 fallback fixture did not finish" }
                failure.get()?.let { throw it }
                check(response.startsWith("HTTP/1.1 200")) { response }
                check(response.endsWith("http11-fallback")) { response }
            }
        } finally { javax.net.ssl.SSLContext.setDefault(previous) }
    }
    test("direct Repeater sends an IPv6 literal to an IPv6-only loopback listener") {
        ServerSocket(0, 1, java.net.InetAddress.getByName("::1")).use { server ->
            server.soTimeout = 5000
            val failure = AtomicReference<Throwable>()
            val worker = Thread {
                try {
                    server.accept().use { peer ->
                        peer.soTimeout = 5000
                        val raw = readDirectRequest(peer)
                        check(raw.startsWith("GET /ipv6?q=1 HTTP/1.1\r\n"))
                        check(raw.contains("Host: [::1]:${server.localPort}\r\n"))
                        reply(peer, "ipv6-ok")
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val raw = HttpMessageEditor.request("GET http://[::1]:${server.localPort}/ipv6?q=1 HTTP/1.1\nHost: [::1]:${server.localPort}\n\n")
            check(RepeaterClient.send(raw).endsWith("ipv6-ok"))
            worker.join(6000); check(!worker.isAlive); failure.get()?.let { throw it }
        }
    }
    test("Repeater disk capture retains 16 MiB with 64 KiB positional pages and releases on resend/close") {
        val directory = java.nio.file.Files.createTempDirectory("repeater-pages-").toFile()
        try {
            withHttpFixture(2, { peer, index ->
                readDirectRequest(peer)
                if (index == 0) {
                    val length = RepeaterClient.MAX_CAPTURE + 8192
                    runCatching {
                        peer.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Length: $length\r\nContent-Type: application/json\r\n\r\n".toByteArray())
                            val buffer = ByteArray(8192) { 65 }
                            repeat(length / buffer.size) { write(buffer) }; flush()
                        }
                    }
                } else reply(peer, "{\"ok\":true}")
            }) { port ->
                val raw = HttpMessageEditor.request("GET http://127.0.0.1:$port/ HTTP/1.1\nHost: 127.0.0.1:$port\n\n")
                val first = RepeaterClient.newCall(raw).executeResponse(directory)
                check(first.capturedSize == 16 * 1024 * 1024 && first.truncated && first.largePayload)
                check(first.wireBytes.isEmpty() && first.rawBodyBytes.isEmpty() && first.decodedBodyBytes == null)
                check(first.textBody == null && first.prettyText.isEmpty() && first.displayText.isEmpty())
                val source = first.spool!!
                check(source.reference.offset == 0L && source.reference.length == first.capturedSize)
                check(source.readChunk(65536, Int.MAX_VALUE).size == 65536)
                check(source.readChunk(source.length - 17, 65536).contentEquals(ByteArray(17) { 65 }))
                val file = directory.listFiles()!!.first { it.name == "segment_0" }
                java.io.RandomAccessFile(file, "rw").use { it.setLength(1) }
                check(source.readChunk(0, 65536).isEmpty())
                file.delete()
                check(source.readChunk(0, 65536).isEmpty())
                first.release() // Same release operation used by tab resend and close.
                check(directory.listFiles()!!.none { it.length() > 0 } && source.readChunk(0, 1).isEmpty())
                val second = RepeaterClient.newCall(raw).executeResponse(directory)
                check(!second.largePayload && second.prettyText.contains("\"ok\": true"))
                check(second.metadataOnly().wireBytes.isEmpty())
                second.release()
                check(directory.listFiles()!!.none { it.length() > 0 })
            }
        } finally { directory.listFiles()?.forEach { it.delete() }; directory.delete() }
    }
    test("Repeater without cache has a bounded 512 KiB fallback") {
        withHttpFixture(1, { peer, _ ->
            readDirectRequest(peer)
            peer.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Length: 600000\r\n\r\n".toByteArray())
                runCatching { repeat(75) { write(ByteArray(8192) { 120 }) }; flush() }
            }
        }) { port ->
            val response = RepeaterClient.newCall("GET http://127.0.0.1:$port/ HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n").executeResponse()
            check(response.capturedSize == 524288 && response.truncated)
            response.release()
        }
    }
    test("direct Repeater sends repeatedly without any proxy or total-send quota") {
        withHttpFixture(40, { peer, index ->
            val request = readDirectRequest(peer)
            check(request.startsWith("GET /send/$index?q=1 HTTP/1.1\r\n")) { request }
            check(request.contains("Connection: close\r\n"))
            check(!request.contains("Proxy-Connection:", true))
            reply(peer, "result-$index")
        }) { port ->
            repeat(40) { index ->
                val raw = HttpMessageEditor.request("GET http://127.0.0.1:$port/send/$index?q=1 HTTP/1.1\nHost: 127.0.0.1:$port\nProxy-Connection: keep-alive\n\n")
                check(RepeaterClient.send(raw).endsWith("result-$index"))
            }
        }
    }
    test("direct Repeater preserves POST edits and repairs body length") {
        withHttpFixture(1, { peer, _ ->
            val received = readDirectRequest(peer)
            check(received.startsWith("POST / HTTP/1.1\r\n"))
            check(received.contains("Content-Length: 12\r\n") && received.endsWith("changed body"))
            reply(peer, "posted", "201 Created")
        }) { port ->
            val raw = HttpMessageEditor.request("POST http://127.0.0.1:$port HTTP/1.1\nHost: 127.0.0.1:$port\nContent-Length: 1\n\nchanged body")
            val response = RepeaterClient.send(raw)
            check(response.startsWith("HTTP/1.1 201 Created") && response.endsWith("posted"))
        }
    }
    test("Content-Length response completes while server keeps its connection open") {
        val finished = CountDownLatch(1)
        withHttpFixture(1, { peer, _ ->
            readDirectRequest(peer)
            reply(peer, "ready")
            check(finished.await(3, TimeUnit.SECONDS)) { "Repeater incorrectly waited for server close" }
        }) { port ->
            try { check(RepeaterClient.send(get(port)).endsWith("ready")) }
            finally { finished.countDown() }
        }
    }
    test("chunked response and trailers complete without waiting for server close") {
        val finished = CountDownLatch(1)
        withHttpFixture(1, { peer, _ ->
            readDirectRequest(peer)
            peer.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\nX-Final: yes\r\n\r\n".toByteArray()); flush()
            }
            check(finished.await(3, TimeUnit.SECONDS))
        }) { port ->
            try {
                val response = RepeaterClient.send(get(port))
                check(response.contains("hello") && response.endsWith("X-Final: yes\r\n\r\n"))
            } finally { finished.countDown() }
        }
    }
    test("HEAD and no-body statuses do not wait for advertised response bodies") {
        val responses = listOf("HTTP/1.1 200 OK\r\nContent-Length: 999\r\n\r\n", "HTTP/1.1 204 No Content\r\n\r\n", "HTTP/1.1 304 Not Modified\r\n\r\n")
        val completed = List(3) { CountDownLatch(1) }
        withHttpFixture(3, { peer, index ->
            readDirectRequest(peer)
            peer.getOutputStream().apply { write(responses[index].toByteArray()); flush() }
            check(completed[index].await(3, TimeUnit.SECONDS))
        }) { port ->
            repeat(3) { index ->
                try {
                    val raw = if (index == 0) get(port).replaceFirst("GET", "HEAD") else get(port)
                    check(RepeaterClient.send(raw) == responses[index])
                } finally { completed[index].countDown() }
            }
        }
    }
    test("informational and error statuses remain visible in direct response") {
        withHttpFixture(1, { peer, _ ->
            readDirectRequest(peer)
            peer.getOutputStream().apply {
                write("HTTP/1.1 103 Early Hints\r\nLink: </style.css>\r\n\r\n".toByteArray())
            }
            reply(peer, "missing", "404 Not Found")
        }) { port ->
            val response = RepeaterClient.send(get(port))
            check(response.contains("103 Early Hints") && response.contains("404 Not Found") && response.endsWith("missing"))
        }
    }
    test("close-delimited responses remain readable") {
        withHttpFixture(1, { peer, _ ->
            readDirectRequest(peer)
            peer.getOutputStream().write("HTTP/1.0 200 OK\r\n\r\nclose-delimited".toByteArray())
        }) { port -> check(RepeaterClient.send(get(port)).endsWith("close-delimited")) }
    }
    test("cancel closes a waiting direct send and a new send succeeds") {
        val waiting = CountDownLatch(1)
        withHttpFixture(2, { peer, index ->
            readDirectRequest(peer)
            if (index == 0) { waiting.countDown(); check(peer.getInputStream().read() == -1) }
            else reply(peer, "after cancel")
        }) { port ->
            val call = RepeaterClient.newCall(get(port))
            val failure = AtomicReference<Throwable?>()
            val worker = Thread { try { call.execute(); error("Cancelled call completed") } catch (problem: Throwable) { failure.set(problem) } }
                .apply { isDaemon = true; start() }
            check(waiting.await(3, TimeUnit.SECONDS))
            call.cancel()
            worker.join(3000)
            check(!worker.isAlive && failure.get() is java.io.IOException && call.isCancelled)
            check(RepeaterClient.send(get(port)).endsWith("after cancel"))
        }
    }
    test("cancel before execution does not open a network connection") {
        ServerSocket(0).use { server ->
            server.soTimeout = 100
            val call = RepeaterClient.newCall(get(server.localPort))
            call.cancel()
            check(runCatching { call.execute() }.exceptionOrNull() is java.io.InterruptedIOException)
            check(runCatching { server.accept().close() }.exceptionOrNull() is java.net.SocketTimeoutException)
        }
    }
    test("a failed connection does not prevent the next direct send") {
        val closedPort = ServerSocket(0).use { it.localPort }
        check(runCatching { RepeaterClient.send(get(closedPort)) }.isFailure)
        withHttpFixture(1, { peer, _ -> readDirectRequest(peer); reply(peer, "recovered") }) { port ->
            check(RepeaterClient.send(get(port)).endsWith("recovered"))
        }
    }
    test("Repeater metrics measure plain HTTP phases and exact wire sizes") {
        val receivedRef = AtomicReference<String>()
        withHttpFixture(1, { peer, _ ->
            receivedRef.set(readDirectRequest(peer))
            val body = "hello"
            peer.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                flush()
            }
        }) { port ->
            val raw = "POST http://127.0.0.1:$port/test HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Length: 3\r\n\r\nabc"
            val call = RepeaterClient.newCall(raw)
            val response = call.executeResponse()
            check(response.decodedBodyBytes?.toString(Charsets.ISO_8859_1) == "hello")
            val metrics = checkNotNull(call.metrics)
            val received = receivedRef.get()
            val split = received.indexOf("\r\n\r\n") + 4
            val uploadHeaderBytes = received.substring(0, split).toByteArray(Charsets.ISO_8859_1).size.toLong()
            check(metrics.totalNanos > 0L && metrics.othersNanos >= 0L)
            check(metrics.dnsNanos == null) { "IP literal must not report DNS" }
            check(metrics.socketNanos != null && metrics.socketNanos!! > 0L)
            check(metrics.sslNanos == null) { "Plain HTTP must not report TLS" }
            check(metrics.uploadNanos != null && metrics.uploadNanos!! > 0L)
            check(metrics.responseNanos != null && metrics.responseNanos!! > 0L)
            check(metrics.downloadNanos != null && metrics.downloadNanos!! > 0L)
            val recorded = listOfNotNull(metrics.dnsNanos, metrics.socketNanos, metrics.sslNanos,
                metrics.uploadNanos, metrics.responseNanos, metrics.downloadNanos).sum()
            check(metrics.othersNanos == (metrics.totalNanos - recorded).coerceAtLeast(0L))
            check(metrics.uploadHeaderBytes == uploadHeaderBytes && metrics.uploadBodyBytes == 3L)
            check(metrics.uploadHeaderBytesWireExact && metrics.uploadBodyBytesWireExact)
            val headerBytes = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\n"
                .toByteArray(Charsets.ISO_8859_1).size.toLong()
            check(metrics.downloadHeaderBytes == headerBytes && metrics.downloadBodyWireBytes == 5L)
            check(metrics.downloadBodyDecodedBytes == 5L && !metrics.downloadCompressed && !metrics.downloadTruncated)
            check(metrics.downloadHeaderBytesWireExact && metrics.downloadBodyWireBytesWireExact)
            check(!metrics.downloadBodyWireBytesIncludeChunkFraming)
            check(metrics.protocol == "HTTP/1.1" && metrics.remoteIp == "127.0.0.1" && metrics.remotePort == port)
            check(metrics.tlsVersion == null && metrics.cipherSuite == null && metrics.alpn == null)
            check(!metrics.reusedConnection && metrics.fallbackNote == null && metrics.routingWarning == null)
        }
        val closedPort = ServerSocket(0).use { it.localPort }
        val failed = RepeaterClient.newCall(get(closedPort))
        check(runCatching { failed.executeResponse() }.isFailure)
        check(failed.metrics == null) { "Failed sends must not expose partial or stale metrics" }
    }
    test("Repeater metrics separate chunked compressed wire bytes from decoded bytes") {
        val plain = "gzip-metrics-body"
        val compressed = java.io.ByteArrayOutputStream().also { sink ->
            java.util.zip.GZIPOutputStream(sink).use { it.write(plain.toByteArray()) }
        }.toByteArray()
        withHttpFixture(1, { peer, _ ->
            readDirectRequest(peer)
            val head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n"
            peer.getOutputStream().apply {
                write(head.toByteArray())
                write(Integer.toHexString(compressed.size).toByteArray())
                write("\r\n".toByteArray())
                write(compressed)
                write("\r\n0\r\n\r\n".toByteArray())
                flush()
            }
        }) { port ->
            val call = RepeaterClient.newCall(get(port))
            val response = call.executeResponse()
            check(response.decodedBodyBytes?.toString(Charsets.ISO_8859_1) == plain)
            val metrics = checkNotNull(call.metrics)
            val headerBytes = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n"
                .toByteArray(Charsets.ISO_8859_1).size.toLong()
            val chunkedBodyWire = (Integer.toHexString(compressed.size).length + 2 + compressed.size + 2 + 5).toLong()
            check(metrics.downloadCompressed)
            check(metrics.downloadBodyWireBytesIncludeChunkFraming)
            check(metrics.downloadHeaderBytes == headerBytes)
            check(metrics.downloadBodyWireBytes == chunkedBodyWire) { "${metrics.downloadBodyWireBytes} vs $chunkedBodyWire" }
            check(metrics.downloadBodyDecodedBytes == plain.length.toLong())
            check(metrics.downloadHeaderBytesWireExact && metrics.downloadBodyWireBytesWireExact)
        }
    }
    test("oversized direct response is bounded and visibly marked") {
        withHttpFixture(1, { peer, _ ->
            readDirectRequest(peer)
            peer.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Length: ${RepeaterClient.MAX_RESPONSE}\r\n\r\n".toByteArray())
                write(ByteArray(RepeaterClient.MAX_RESPONSE) { 120 }); flush()
            }
        }) { port ->
            val response = RepeaterClient.send(get(port))
            check(response.endsWith("[Response capture truncated at 2 MiB]"))
            check(response.length <= RepeaterClient.MAX_RESPONSE + 100)
        }
    }
    test("ambiguous or incomplete responses fail instead of hanging") {
        val replies = listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nx",
        )
        withHttpFixture(2, { peer, index -> readDirectRequest(peer); peer.getOutputStream().write(replies[index].toByteArray()) }) { port ->
            repeat(2) { check(runCatching { RepeaterClient.send(get(port)) }.isFailure) }
        }
    }
}

private fun get(port: Int) = "GET http://127.0.0.1:$port/test HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n"

private fun reply(peer: Socket, body: String, status: String = "200 OK") {
    peer.getOutputStream().apply {
        write("HTTP/1.1 $status\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
        flush()
    }
}

private fun withHttpFixture(count: Int, handle: (Socket, Int) -> Unit, block: (Int) -> Unit) {
    ServerSocket(0).use { server ->
        server.soTimeout = 6000
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                repeat(count) { index -> server.accept().use { peer -> peer.soTimeout = 5000; handle(peer, index) } }
            } catch (problem: Throwable) { failure.set(problem) }
        }.apply { isDaemon = true; start() }
        try { block(server.localPort) }
        finally {
            worker.join(7000)
            check(!worker.isAlive) { "Direct fixture did not complete" }
            failure.get()?.let { throw AssertionError("Direct fixture failed", it) }
        }
    }
}

private fun readDirectRequest(peer: Socket): String {
    val input = peer.getInputStream()
    val out = java.io.ByteArrayOutputStream()
    var tail = 0
    while (out.size() < 32 * 1024) {
        val next = input.read()
        check(next >= 0)
        out.write(next)
        tail = (tail shl 8) or next
        if (tail == 0x0D0A0D0A) {
            val header = out.toString("ISO-8859-1")
            val length = header.lineSequence().firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
            repeat(length) { val byte = input.read(); check(byte >= 0); out.write(byte) }
            return out.toString("ISO-8859-1")
        }
    }
    error("Fixture request too large")
}
