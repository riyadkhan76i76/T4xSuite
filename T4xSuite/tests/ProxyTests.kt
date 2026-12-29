package dev.t4xsuite.tests

import dev.t4xsuite.proxy.Decision
import dev.t4xsuite.proxy.InterceptedRequest
import dev.t4xsuite.proxy.InterceptedResponse
import dev.t4xsuite.proxy.NotificationContent
import dev.t4xsuite.proxy.NotificationUpdates
import dev.t4xsuite.proxy.PlainHttpRequest
import dev.t4xsuite.proxy.ProxyExchange
import dev.t4xsuite.proxy.ExchangeState
import dev.t4xsuite.proxy.CertificateAuthorityCore
import dev.t4xsuite.proxy.TunPacketEngine
import dev.t4xsuite.proxy.ClientHelloSni
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private fun request(target: String = "http://example.test/a?x=1", extra: String = "", body: String = "") =
    "GET $target HTTP/1.1\r\nHost: ${java.net.URI(target).rawAuthority}\r\n$extra\r\n${body}"

private fun packetAddress(ip: String): Int = ip.split('.').fold(0) { value, part -> (value shl 8) or part.toInt() }
private fun put16(packet: ByteArray, offset: Int, value: Int) { packet[offset] = (value ushr 8).toByte(); packet[offset + 1] = value.toByte() }
private fun put32(packet: ByteArray, offset: Int, value: Int) {
    packet[offset] = (value ushr 24).toByte(); packet[offset + 1] = (value ushr 16).toByte()
    packet[offset + 2] = (value ushr 8).toByte(); packet[offset + 3] = value.toByte()
}
private fun tunPacket(source: String, destination: String, sourcePort: Int, destinationPort: Int,
                      protocol: Int, sequence: Int = 0, acknowledgement: Int = 0, flags: Int = 0,
                      payload: ByteArray = ByteArray(0)): ByteArray {
    val transportSize = if (protocol == 6) 20 else 8
    val packet = ByteArray(20 + transportSize + payload.size)
    packet[0] = 0x45; put16(packet, 2, packet.size); packet[8] = 64; packet[9] = protocol.toByte()
    put32(packet, 12, packetAddress(source)); put32(packet, 16, packetAddress(destination))
    if (protocol == 6) {
        put16(packet, 20, sourcePort); put16(packet, 22, destinationPort)
        put32(packet, 24, sequence); put32(packet, 28, acknowledgement)
        packet[32] = 0x50; packet[33] = flags.toByte(); put16(packet, 34, 65_535)
    } else {
        put16(packet, 20, sourcePort); put16(packet, 22, destinationPort)
        put16(packet, 24, 8 + payload.size)
    }
    payload.copyInto(packet, 20 + transportSize)
    return packet
}
private fun read16(packet: ByteArray, offset: Int) = ((packet[offset].toInt() and 0xff) shl 8) or (packet[offset + 1].toInt() and 0xff)
private fun read32(packet: ByteArray, offset: Int) = (packet[offset].toInt() shl 24) or
    ((packet[offset + 1].toInt() and 0xff) shl 16) or ((packet[offset + 2].toInt() and 0xff) shl 8) or
    (packet[offset + 3].toInt() and 0xff)

private fun clientHello(host: String): ByteArray {
    val name = host.toByteArray(Charsets.US_ASCII)
    val sniName = byteArrayOf(0, (name.size ushr 8).toByte(), name.size.toByte()) + name
    val sniList = byteArrayOf((sniName.size ushr 8).toByte(), sniName.size.toByte()) + sniName
    val extension = byteArrayOf(0, 0, (sniList.size ushr 8).toByte(), sniList.size.toByte()) + sniList
    val extensions = byteArrayOf((extension.size ushr 8).toByte(), extension.size.toByte()) + extension
    val helloBody = byteArrayOf(3, 3) + ByteArray(32) + byteArrayOf(0, 0, 2, 0x13, 1, 1, 0) + extensions
    val handshake = byteArrayOf(1, (helloBody.size ushr 16).toByte(), (helloBody.size ushr 8).toByte(), helloBody.size.toByte()) + helloBody
    return byteArrayOf(22, 3, 1, (handshake.size ushr 8).toByte(), handshake.size.toByte()) + handshake
}

/** Real production-issued test certificates, shared only within this test JVM.
 * Trust is still installed/restored by each fixture; unknown roots stay unknown.
 */
object TestCertificates {
    val ca by lazy { CertificateAuthorityCore.newCa() }
    val otherCa by lazy { CertificateAuthorityCore.newCa() }
    private val leaves = java.util.concurrent.ConcurrentHashMap<String, CertificateAuthorityCore.Identity>()
    fun leaf(host: String, untrusted: Boolean = false): CertificateAuthorityCore.Identity =
        leaves.computeIfAbsent("$untrusted:$host") {
            CertificateAuthorityCore.issueServer(if (untrusted) otherCa else ca, host)
        }
}

/** Simulates a connect that only finishes when closed; no unroutable-network timing dependency. */
private class DialSocket(private val connectAction: (DialSocket, Int) -> Unit) : Socket() {
    val closed = CountDownLatch(1)
    val finished = CountDownLatch(1)
    /** Last endpoint attempted, so fallback tests can prove which family was dialed. */
    @Volatile var endpoint: java.net.InetSocketAddress? = null
    override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
        check(endpoint is java.net.InetSocketAddress && !endpoint.isUnresolved && timeout in 1..8000)
        this.endpoint = endpoint
        try { connectAction(this, timeout) }
        catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("Simulated connect interrupted")
        }
        finally { finished.countDown() }
    }
    override fun close() { super.close(); closed.countDown() }
}

fun runProxyTests() {
    var passed = 0
    fun test(name: String, block: () -> Unit) {
        block()
        passed++
        println("PASS $name")
    }

    test("shared notification skips identical copy, coalesces stats and resets on ownership changes") {
        val updates = NotificationUpdates(250L)
        val card = NotificationContent("proxy", "0 paused", "inspection on")
        check(updates.changed(card))
        updates.posted(card, 100L)
        check(!updates.changed(card.copy()))
        check(updates.changed(card.copy(title = "VPN")))
        check(updates.changed(card.copy(text = "1 paused")))
        check(updates.changed(card.copy(details = "inspection off")))
        for (now in listOf(350L, 657L, 1_100L, 2_099L)) check(now + updates.delayMillis(now) == 2_100L)
        check(updates.delayMillis(2_100L) == 0L)
        updates.checked(2_100L)
        check(!updates.changed(card) && updates.delayMillis(2_100L) == 250L)
        updates.posted(card, 2_200L) // Explicit foreground promotion bypasses the stats deadline.
        check(updates.delayMillis(2_200L) == 2_000L)
        updates.reset()
        check(updates.changed(card) && updates.delayMillis(2_201L) == 0L)
    }

    test("upstream ordering prefers IPv4 and retains IPv6 including IPv6-only resolver results") {
        val v6a = java.net.InetAddress.getByName("2001:db8::1")
        val v6b = java.net.InetAddress.getByName("64:ff9b::c000:201")
        val v4a = java.net.InetAddress.getByName("192.0.2.1")
        val v4b = java.net.InetAddress.getByName("192.0.2.2")
        check(dev.t4xsuite.proxy.ipv4FirstAddresses(arrayOf(v6a, v4a, v6b, v4b)) == listOf(v4a, v4b, v6a, v6b))
        check(dev.t4xsuite.proxy.ipv4FirstAddresses(arrayOf(v6a, v6b)) == listOf(v6a, v6b))
        check(dev.t4xsuite.proxy.ipv4FirstAddresses(emptyArray()).isEmpty())
    }
    test("staggered upstream failover returns a later success while the first connect is stalled and closes losers") {
        val attempts = java.util.Collections.synchronizedList(mutableListOf<DialSocket>())
        val first = DialSocket { socket, _ ->
            check(Thread.currentThread().isDaemon)
            socket.closed.await(5, TimeUnit.SECONDS)
            throw java.io.IOException("closed stalled attempt")
        }.also { attempts.add(it) }
        val later = DialSocket { _, _ -> check(Thread.currentThread().isDaemon) }
        val addresses = listOf(java.net.InetAddress.getByName("192.0.2.1"), java.net.InetAddress.getByName("::1"))
        val start = System.nanoTime()
        val result = dev.t4xsuite.proxy.connectUpstreamAddresses(addresses, 80, first,
            { attempts.add(later); later }, { it.close() }, { true })
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        check(result === later && !later.isClosed && first.isClosed)
        check(elapsed in 200..1400) { "Later success waited $elapsed ms" }
        check(first.finished.await(1, TimeUnit.SECONDS))
        result.close()
    }
    test("single-address upstream connect stays on its caller and preserves the exact failure") {
        val caller = Thread.currentThread()
        val failure = java.net.ConnectException("single failure")
        val socket = DialSocket { _, timeout -> check(Thread.currentThread() === caller && timeout == 8000); throw failure }
        val result = runCatching { dev.t4xsuite.proxy.connectUpstreamAddresses(
            listOf(java.net.InetAddress.getLoopbackAddress()), 80, socket, { error("Unexpected extra socket") }, { it.close() }, { true }) }
        check(result.exceptionOrNull() === failure && socket.isClosed)
    }
    test("upstream racing caps concurrent attempts at four and interruption closes every registered attempt") {
        val attempts = java.util.Collections.synchronizedList(mutableListOf<DialSocket>())
        val four = CountDownLatch(4); val fifth = CountDownLatch(5)
        fun open() = DialSocket { socket, _ ->
            four.countDown(); fifth.countDown()
            socket.closed.await(5, TimeUnit.SECONDS)
            throw java.io.IOException("cancelled")
        }.also { attempts.add(it) }
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val initial = open()
        val caller = Thread {
            try { dev.t4xsuite.proxy.connectUpstreamAddresses(List(8) { java.net.InetAddress.getLoopbackAddress() },
                80, initial, ::open, { it.close() }, { true }); error("Unexpected success") }
            catch (error: Throwable) { failure.set(error) }
        }.apply { isDaemon = true; start() }
        check(four.await(3, TimeUnit.SECONDS))
        check(!fifth.await(350, TimeUnit.MILLISECONDS))
        caller.interrupt(); caller.join(2000)
        check(!caller.isAlive && failure.get() is java.io.InterruptedIOException)
        check(attempts.size == 4 && attempts.all { it.isClosed && it.finished.await(1, TimeUnit.SECONDS) })
    }
    test("upstream racing observes Stop and closes an in-flight socket without another launch") {
        val started = CountDownLatch(1)
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        val socket = DialSocket { peer, _ -> started.countDown(); peer.closed.await(5, TimeUnit.SECONDS); throw java.io.IOException("stopped") }
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val caller = Thread {
            try { dev.t4xsuite.proxy.connectUpstreamAddresses(List(2) { java.net.InetAddress.getLoopbackAddress() },
                80, socket, { error("Stop must prevent another launch") }, { it.close() }, active::get) }
            catch (error: Throwable) { failure.set(error) }
        }.apply { isDaemon = true; start() }
        check(started.await(1, TimeUnit.SECONDS)); active.set(false); caller.join(2000)
        check(!caller.isAlive && failure.get()?.message == "Proxy stopped" && socket.isClosed)
        check(socket.finished.await(1, TimeUnit.SECONDS))
    }
    test("failed upstream race preserves the last candidate IOException and closes all sockets") {
        val firstFailure = java.net.ConnectException("first candidate")
        val lastFailure = java.net.ConnectException("last candidate")
        val first = DialSocket { _, _ -> throw firstFailure }
        val last = DialSocket { _, _ -> throw lastFailure }
        val result = runCatching { dev.t4xsuite.proxy.connectUpstreamAddresses(List(2) { java.net.InetAddress.getLoopbackAddress() },
            80, first, { last }, { it.close() }, { true }) }
        check(result.exceptionOrNull() === lastFailure && first.isClosed && last.isClosed)
    }
    test("inspected upstream retries transport failures before HTTP with three attempts and normal read timeout") {
        val attempts = mutableListOf<DialSocket>()
        val handshakes = java.util.concurrent.atomic.AtomicInteger()
        fun open() = DialSocket { _, _ -> }.also { attempts.add(it) }
        val initial = open()
        val result = dev.t4xsuite.proxy.connectInspectedAddresses(List(5) { java.net.InetAddress.getLoopbackAddress() },
            443, initial, ::open, { it.close() }, { true }, { socket, timeout ->
                check(timeout in 1..6000)
                when (handshakes.incrementAndGet()) {
                    1 -> throw java.net.SocketTimeoutException("handshake timeout")
                    2 -> throw java.net.SocketException("Connection reset")
                }
                socket
            })
        check(attempts.size == 3 && attempts.take(2).all { it.isClosed })
        check(result === attempts.last() && result.soTimeout == 15000); result.close()
        attempts.clear()
        check(runCatching { dev.t4xsuite.proxy.connectInspectedAddresses(List(5) { java.net.InetAddress.getLoopbackAddress() },
            443, open(), ::open, { it.close() }, { true }, { _, _ -> throw java.net.SocketException("reset") }) }.isFailure)
        check(attempts.size == 3 && attempts.all { it.isClosed })
    }
    test("inspected upstream certificate and hostname failures never retry") {
        for (failure in listOf(javax.net.ssl.SSLHandshakeException("certificate rejected").apply {
            initCause(java.security.cert.CertificateException("untrusted"))
        }, javax.net.ssl.SSLPeerUnverifiedException("hostname mismatch"), javax.net.ssl.SSLProtocolException("invalid TLS record"))) {
            val socket = DialSocket { _, _ -> }
            val result = runCatching { dev.t4xsuite.proxy.connectInspectedAddresses(List(3) { java.net.InetAddress.getLoopbackAddress() },
                443, socket, { error("Trust failure retried") }, { it.close() }, { true }, { _, _ -> throw failure }) }
            check(result.exceptionOrNull() === failure && socket.isClosed)
        }
    }
    test("inspected upstream handshake deadline closes a stalled socket within six seconds") {
        val socket = DialSocket { _, _ -> }
        val start = System.nanoTime()
        val result = runCatching { dev.t4xsuite.proxy.connectInspectedAddresses(listOf(java.net.InetAddress.getLoopbackAddress()),
            443, socket, { error("Unexpected retry") }, { it.close() }, { true }, { _, timeout ->
                check(timeout in 1..6000)
                check(socket.closed.await(7, TimeUnit.SECONDS))
                throw java.net.SocketException("closed handshake")
            }) }
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        check(result.exceptionOrNull() is java.net.SocketTimeoutException && socket.isClosed && elapsed in 5500..7500)
    }
    test("inspected upstream shares one eight-second deadline across stalled handshakes") {
        val attempts = mutableListOf<DialSocket>()
        fun open() = DialSocket { _, _ -> }.also { attempts.add(it) }
        val start = System.nanoTime()
        val result = runCatching { dev.t4xsuite.proxy.connectInspectedAddresses(List(3) { java.net.InetAddress.getLoopbackAddress() },
            443, open(), ::open, { it.close() }, { true }, { raw, timeout ->
                if (attempts.size == 2) check(timeout in 1..2500)
                check((raw as DialSocket).closed.await(7, TimeUnit.SECONDS))
                throw java.net.SocketException("closed handshake")
            }) }
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        check(result.exceptionOrNull() is java.net.SocketTimeoutException && elapsed in 7500..9500)
        check(attempts.size == 2 && attempts.all { it.isClosed })
    }
    test("all-IPv6 upstream failure retries the IPv4 addresses a fresh resolution returns") {
        val v6 = java.net.InetAddress.getByName("2001:db8::25")
        val v4 = java.net.InetAddress.getByName("192.0.2.25")
        val first = DialSocket { _, _ -> throw java.net.ConnectException("no IPv6 route") }
        val second = DialSocket { _, _ -> }
        var resolved = 0
        val result = dev.t4xsuite.proxy.connectWithIpv4Fallback(listOf(v6), {
            check(++resolved == 1); listOf(v6, v4)
        }, 443, first, { second }, { it.close() }, { true })
        check(result === second && !second.isClosed && first.isClosed)
        check(second.endpoint?.address == v4) { "Fallback dialed ${second.endpoint}" }
        result.close()
    }
    test("IPv4 fallback is skipped when an IPv4 candidate already failed or the retry resolves none") {
        val v6 = java.net.InetAddress.getByName("2001:db8::26")
        val v4 = java.net.InetAddress.getByName("192.0.2.26")
        val mixedFailure = java.net.ConnectException("both families failed")
        val mixed = DialSocket { _, _ -> throw mixedFailure }
        var retried = false
        val mixedResult = runCatching { dev.t4xsuite.proxy.connectWithIpv4Fallback(listOf(v4), {
            retried = true; listOf(v4)
        }, 443, mixed, { error("IPv4 already failed; no second dial") }, { it.close() }, { true }) }
        check(mixedResult.exceptionOrNull() === mixedFailure && !retried && mixed.isClosed)
        val empty = DialSocket { _, _ -> throw java.net.ConnectException("no route") }
        var resolutions = 0
        val emptyResult = runCatching { dev.t4xsuite.proxy.connectWithIpv4Fallback(listOf(v6), {
            resolutions++; listOf(v6)
        }, 443, empty, { error("No IPv4 address to dial") }, { it.close() }, { true }) }
        check(emptyResult.exceptionOrNull() is java.net.ConnectException && resolutions == 1)
    }
    test("verified TLS IPv4 fallback retries transport failures but never a trust failure") {
        val v6 = java.net.InetAddress.getByName("2001:db8::27")
        val v4 = java.net.InetAddress.getByName("192.0.2.27")
        val attempts = mutableListOf<DialSocket>()
        fun open() = DialSocket { _, _ -> }.also { attempts.add(it) }
        val handshakes = java.util.concurrent.atomic.AtomicInteger()
        val result = dev.t4xsuite.proxy.connectInspectedWithIpv4Fallback(listOf(v6), { listOf(v6, v4) },
            443, open(), ::open, { it.close() }, { true }, { socket, _ ->
                if (handshakes.incrementAndGet() == 1) throw java.net.SocketException("IPv6 reset")
                socket
            })
        check(attempts.size == 2 && attempts.first().isClosed && result === attempts.last())
        check(result.endpoint?.address == v4) { "TLS fallback dialed ${result.endpoint}" }
        result.close()
        val trusted = DialSocket { _, _ -> }
        val failure = javax.net.ssl.SSLPeerUnverifiedException("hostname mismatch")
        val rejected = runCatching { dev.t4xsuite.proxy.connectInspectedWithIpv4Fallback(listOf(v6), {
            error("Trust failure must not retry IPv4")
        }, 443, trusted, { error("Trust failure must not dial again") }, { it.close() }, { true }, { _, _ -> throw failure }) }
        check(rejected.exceptionOrNull() === failure && trusted.isClosed)
    }
    test("HTTP/2 header filtering drops connection-specific fields and keeps only te: trailers") {
        val request = listOf(
            "Host" to "example.test", "Connection" to "keep-alive, X-Hop", "Keep-Alive" to "timeout=5",
            "Proxy-Connection" to "keep-alive", "Transfer-Encoding" to "chunked", "Upgrade" to "h2c",
            "X-Hop" to "listed", "TE" to "Trailers", "te" to "gzip", "" to "nameless",
            "Trailer" to "X-Trailer", "Accept" to "*/*")
        check(dev.t4xsuite.proxy.h2RequestFields(request) ==
            listOf("Host" to "example.test", "TE" to "Trailers", "Trailer" to "X-Trailer", "Accept" to "*/*")) {
            "${dev.t4xsuite.proxy.h2RequestFields(request)}"
        }
        val response = listOf("Content-Type" to "text/plain", "Connection" to "close",
            "Transfer-Encoding" to "chunked", "Content-Length" to "12", "TE" to "trailers", "X-Kept" to "1")
        check(dev.t4xsuite.proxy.h2ResponseFields(200, "GET", response, 12L) ==
            listOf("Content-Type" to "text/plain", "X-Kept" to "1", "Content-Length" to "12")) {
            "${dev.t4xsuite.proxy.h2ResponseFields(200, "GET", response, 12L)}"
        }
        // 204/1xx must not carry a length; HEAD/304 keep the representation length the origin declared.
        check(dev.t4xsuite.proxy.h2ResponseFields(204, "GET", response, 12L) ==
            listOf("Content-Type" to "text/plain", "X-Kept" to "1"))
        check(dev.t4xsuite.proxy.h2ResponseFields(200, "HEAD", response, 12L) ==
            listOf("Content-Type" to "text/plain", "X-Kept" to "1", "Content-Length" to "12"))
        check(dev.t4xsuite.proxy.h2ResponseFields(304, "GET", response, 12L) ==
            listOf("Content-Type" to "text/plain", "X-Kept" to "1", "Content-Length" to "12"))
        // A bounded entity length replaces the declared value; no length at all stays absent.
        check(dev.t4xsuite.proxy.h2ResponseFields(200, "GET", response, 7L).last() == ("Content-Length" to "7"))
        check(dev.t4xsuite.proxy.h2ResponseFields(200, "GET", response, null).none { it.first == "Content-Length" })
    }
    test("History protocol labels prefer the negotiated transport and surface SSE and gRPC") {
        check(dev.t4xsuite.proxy.historyProtocol("HTTP/2", "text/html") == "HTTP/2")
        check(dev.t4xsuite.proxy.historyProtocol("HTTP/1.1", null) == "HTTP/1.1")
        check(dev.t4xsuite.proxy.historyProtocol("HTTP/2", "TEXT/EVENT-STREAM; charset=utf-8") == "SSE")
        check(dev.t4xsuite.proxy.historyProtocol("HTTP/1.1", "application/grpc+proto") == "gRPC")
        check(dev.t4xsuite.proxy.historyProtocol("HTTP/1.1", "application/json") == "HTTP/1.1")
    }
    test("live stream log lines are bounded and describe frames, close codes and SSE items") {
        fun frame(opcode: Int, payload: ByteArray, fin: Boolean = true) =
            dev.t4xsuite.core.WsEvent.Frame(fin, false, opcode, false, payload)
        check(dev.t4xsuite.proxy.wsFrameLogLine("CLIENT -> SERVER", frame(2, byteArrayOf(1, 2, 3))) ==
            "[CLIENT -> SERVER] BINARY 3 B 01 02 03")
        check(dev.t4xsuite.proxy.wsFrameLogLine("SERVER -> CLIENT", frame(1, "hi\nthere".toByteArray(), fin = false)) ==
            "[SERVER -> CLIENT] TEXT 8 B (fragmented) \"hi\\nthere\"")
        check(dev.t4xsuite.proxy.wsFrameLogLine("SERVER -> CLIENT", frame(8, byteArrayOf(0x03, 0xE8.toByte()))) ==
            "[SERVER -> CLIENT] CLOSE 2 B close 1000")
        check(dev.t4xsuite.proxy.wsFrameLogLine("SERVER -> CLIENT", frame(9, ByteArray(0))) ==
            "[SERVER -> CLIENT] PING 0 B ")
        check(dev.t4xsuite.proxy.wsFrameLogLine("CLIENT -> SERVER", frame(2, ByteArray(80) { 7 })).endsWith("…")) {
            "binary preview is capped"
        }
        check(dev.t4xsuite.proxy.wsFrameLogLine("CLIENT -> SERVER", frame(1, "x".repeat(600).toByteArray())).length < 600)
        check(dev.t4xsuite.proxy.sseLogLine(dev.t4xsuite.core.SseItem.Event("7", "update", "data", 1500)) ==
            "[SSE] event type=update id=7 retry=1500 data=data")
        check(dev.t4xsuite.proxy.sseLogLine(dev.t4xsuite.core.SseItem.Comment("keep".repeat(300))).length ==
            "[SSE] comment: ".length + 512)
        check(dev.t4xsuite.proxy.sseLogLine(dev.t4xsuite.core.SseItem.Failure(1, "m".repeat(400))).length ==
            "[SSE] decode stopped: ".length + 256)
    }
    test("LocalProxy dials an IPv6-only upstream after binding and protecting its socket") {
        ServerSocket(0, 1, java.net.InetAddress.getByName("::1")).use { upstream ->
            upstream.soTimeout = 5000
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
            val server = Thread {
                try {
                    upstream.accept().use { peer ->
                        peer.soTimeout = 5000
                        val input = peer.getInputStream(); var tail = 0; var size = 0
                        while (tail != 0x0d0a0d0a) {
                            val byte = input.read(); check(byte >= 0 && size++ < 32768)
                            tail = (tail shl 8) or byte
                        }
                        peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: close\r\n\r\nipv6-ok".toByteArray())
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val protects = java.util.concurrent.atomic.AtomicInteger()
            val proxy = dev.t4xsuite.proxy.LocalProxy(object : dev.t4xsuite.proxy.LocalProxy.Listener {
                override fun changed() = Unit
                override fun waiting(request: InterceptedRequest) = Unit
            })
            proxy.setSocketProtector { socket ->
                check(!socket.isConnected); socket.bind(java.net.InetSocketAddress(0))
                protects.incrementAndGet(); true
            }
            proxy.start()
            try {
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 5000
                    val authority = "[::1]:${upstream.localPort}"
                    client.getOutputStream().write("GET http://$authority/ HTTP/1.1\r\nHost: $authority\r\nConnection: close\r\n\r\n".toByteArray())
                    check(client.getInputStream().readBytes().toString(Charsets.ISO_8859_1).endsWith("ipv6-ok"))
                }
                server.join(6000); check(!server.isAlive); failure.get()?.let { throw it }
                check(protects.get() == 1)
            } finally { proxy.stop() }
        }
    }
    test("absolute target and body preserved") {
        val raw = "POST http://example.test:8080/path?q=1 HTTP/1.1\r\nHost: example.test:8080\r\nContent-Length: 3\r\n\r\nabc"
        val parsed = checkNotNull(PlainHttpRequest.parse(raw.toByteArray(Charsets.ISO_8859_1)))
        check(parsed.target == "http://example.test:8080/path?q=1")
        check(parsed.authority == "example.test:8080")
        check(parsed.raw == raw)
    }

    test("reject malformed, duplicate framing and host ambiguity") {
        val valid = request()
        val cases = listOf(
            valid.replace("Host: example.test", "Host: example.test\r\nHost: example.test"),
            valid.replace("Host: example.test", "Host: example.test\r\nContent-Length: 0\r\nContent-Length: 0"),
            valid.replace("Host: example.test", "Host: attacker.test"),
            valid.replace("GET http", "GET /relative"),
            valid.replace("GET ", "GET  "),
            valid + "extra",
            valid.replace("Host:", " Transfer-Encoding:") + "\r\nchunked",
        )
        cases.forEach { check(PlainHttpRequest.parse(it.toByteArray(Charsets.ISO_8859_1)) == null) }
        check(PlainHttpRequest.parse(ByteArray(PlainHttpRequest.MAX_HEAD + PlainHttpRequest.MAX_BODY + 1)) == null)
    }

    test("edited requests preserve host and validate exact body framing") {
        val original = request()
        check(PlainHttpRequest.validEdited(original.replace("/a?x=1", "/changed"), original))
        check(!PlainHttpRequest.validEdited(original.replace("example.test", "elsewhere.test"), original))
        val post = "POST http://example.test/ HTTP/1.1\r\nHost: example.test\r\nContent-Length: 1\r\n\r\nx"
        check(!PlainHttpRequest.validEdited(post.replace("\r\n\r\nx", "\r\n\r\nxy"), post))
    }

    test("WebSocket handshake validation accepts only a bodyless HTTP1 GET with Connection Upgrade") {
        val raw = request(extra = "Connection: keep-alive, Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n")
        check(PlainHttpRequest.parse(raw.toByteArray()) != null)
        check(PlainHttpRequest.parse(raw.replace("websocket", "h2c").toByteArray()) == null)
        check(PlainHttpRequest.parse(raw.replace("Connection: keep-alive, Upgrade\r\n", "").toByteArray()) == null)
        check(PlainHttpRequest.parse(raw.replace("GET ", "POST ").toByteArray()) == null)
        check(PlainHttpRequest.parse(raw.replace("dGhlIHNhbXBsZSBub25jZQ==", "invalid").toByteArray()) == null)
        check(PlainHttpRequest.parse(raw.replace("Version: 13", "Version: 12").toByteArray()) == null)
    }

    test("interception is one-shot and drop updates state") {
        val exchange = ProxyExchange(1, "GET", "http://example.test/", false, "now", ExchangeState.PAUSED, request = request())
        val pending = InterceptedRequest(exchange, exchange.request)
        check(pending.drop())
        check(!pending.drop())
        check(pending.await() == Decision.Drop)
        check(exchange.state == ExchangeState.DROPPED)
    }

    test("response interception validates body framing and is one-shot") {
        val raw = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
        val exchange = ProxyExchange(2, "GET", "http://example.test/", false, "now", ExchangeState.PAUSED)
        val paused = InterceptedResponse(exchange, raw)
        check(!paused.continueWith(raw.replace("Content-Length: 2", "Content-Length: 3")))
        val edited = raw.replace("ok", "hi")
        check(paused.continueWith(edited))
        check(!paused.continueWith(raw))
        check((paused.await() as dev.t4xsuite.proxy.ResponseDecision.Forward).response == edited)
    }

    test("request decision deadline resolves once and removes the pending item before waking its worker") {
        val raw = request()
        val row = ProxyExchange(1, "GET", "http://example.test/", false, "now", ExchangeState.PAUSED, request = raw)
        var deadline: Pair<Long, TimeUnit>? = null
        val answer = object : java.util.concurrent.CompletableFuture<Decision>() {
            override fun get(timeout: Long, unit: TimeUnit): Decision {
                deadline = timeout to unit
                throw java.util.concurrent.TimeoutException("forced decision deadline")
            }
        }
        var removals = 0
        val paused = InterceptedRequest(row, raw, answer, queueNumber = 7, onResolved = {
            check(!it.isPending && !answer.isDone)
            removals++
        })
        check(paused.await() == Decision.Timeout)
        check(deadline == (120L to TimeUnit.SECONDS))
        check(paused.queueNumber == 7 && row.state == ExchangeState.FAILED && removals == 1)
        check(!paused.drop() && !paused.continueOriginal())
        paused.cancel()
        check(removals == 1)
    }

    test("local CA is self-signed and leaf is host-scoped") {
        val ca = TestCertificates.ca
        ca.certificate.verify(ca.pair.public)
        check(ca.certificate.basicConstraints >= 0)
        val leaf = TestCertificates.leaf("localhost")
        leaf.certificate.verify(ca.pair.public)
        check(leaf.certificate.basicConstraints < 0)
        check(leaf.certificate.subjectAlternativeNames.any { it[1] == "localhost" })
    }

    test("TUN TCP handshake, bidirectional payload and ACK sequencing") {
        val output = mutableListOf<ByteArray>()
        var opened = 0L
        val clientBytes = mutableListOf<ByteArray>()
        val engine = TunPacketEngine(object : TunPacketEngine.Listener {
            override fun writePacket(packet: ByteArray) { output.add(packet) }
            override fun openTcp(flowId: Long, destinationAddress: String, destinationPort: Int) {
                check(destinationAddress == "8.8.8.8" && destinationPort == 443); opened = flowId
            }
            override fun tcpData(flowId: Long, data: ByteArray) { clientBytes.add(data) }
            override fun tcpHalfClosed(flowId: Long) = Unit
            override fun closeTcp(flowId: Long) = Unit
            override fun udpPacket(flowId: Long, destinationAddress: String, destinationPort: Int, data: ByteArray) = Unit
            override fun closeUdp(flowId: Long) = Unit
        })
        engine.process(tunPacket("10.0.0.2", "8.8.8.8", 53000, 443, 6, sequence = 100, flags = 0x02))
        check(opened != 0L && output.size == 1)
        val synAck = output.removeAt(0)
        check(read16(synAck, 22) == 53000 && synAck[33].toInt() and 0x12 == 0x12)
        val serverNext = read32(synAck, 24) + 1
        engine.sendTcpData(opened, "OK".toByteArray())
        val response = output.removeAt(0)
        check(read32(response, 24) == serverNext && response.copyOfRange(40, response.size).contentEquals("OK".toByteArray()))
        engine.process(tunPacket("10.0.0.2", "8.8.8.8", 53000, 443, 6, sequence = 101,
            acknowledgement = serverNext + 2, flags = 0x10))
        engine.process(tunPacket("10.0.0.2", "8.8.8.8", 53000, 443, 6, sequence = 101,
            acknowledgement = serverNext + 2, flags = 0x18, payload = "GET /".toByteArray()))
        check(clientBytes.size == 1 && clientBytes.single().toString(Charsets.US_ASCII) == "GET /")
        check(read32(output.last(), 28) == 106)
        engine.close()
    }

    test("TUN UDP response reverses tuple and malformed/fragmented packets are rejected") {
        val output = mutableListOf<ByteArray>()
        var flow = 0L
        var received = ByteArray(0)
        val engine = TunPacketEngine(object : TunPacketEngine.Listener {
            override fun writePacket(packet: ByteArray) { output.add(packet) }
            override fun openTcp(flowId: Long, destinationAddress: String, destinationPort: Int) = Unit
            override fun tcpData(flowId: Long, data: ByteArray) = Unit
            override fun tcpHalfClosed(flowId: Long) = Unit
            override fun closeTcp(flowId: Long) = Unit
            override fun udpPacket(flowId: Long, destinationAddress: String, destinationPort: Int, data: ByteArray) {
                check(destinationAddress == "1.1.1.1" && destinationPort == 123); flow = flowId; received = data
            }
            override fun closeUdp(flowId: Long) = Unit
        })
        engine.process(tunPacket("10.0.0.2", "1.1.1.1", 54000, 123, 17, payload = byteArrayOf(1, 2, 3)))
        check(flow != 0L && received.contentEquals(byteArrayOf(1, 2, 3)))
        check(engine.sendUdpResponse(flow, byteArrayOf(9, 8)))
        val reply = output.single()
        check((reply[9].toInt() and 0xff) == 17 && read16(reply, 20) == 123 && read16(reply, 22) == 54000)
        check(reply.copyOfRange(28, reply.size).contentEquals(byteArrayOf(9, 8)))
        val count = output.size
        val malformed = tunPacket("10.0.0.2", "1.1.1.1", 54000, 53, 17).also { it[0] = 0x60 }
        engine.process(malformed)
        val fragmented = tunPacket("10.0.0.2", "1.1.1.1", 54000, 53, 17).also { put16(it, 6, 0x2000) }
        engine.process(fragmented)
        check(output.size == count)
        engine.close()
    }

    test("TLS ClientHello SNI waits for complete records and normalizes hostnames") {
        val hello = clientHello("ExAmPle.test")
        check(!ClientHelloSni.inspect(hello.copyOfRange(0, hello.size - 4)).complete)
        val parsed = ClientHelloSni.inspect(hello)
        check(parsed.complete && parsed.hostname == "example.test")
        check(ClientHelloSni.inspect("GET /".toByteArray()).let { it.complete && it.hostname == null })
    }

    test("proxy forwards request path and a bounded response") {
        ServerSocket(0).use { upstream ->
            val received = java.util.concurrent.atomic.AtomicReference<String>()
            val server = Thread {
                upstream.accept().use { peer ->
                    peer.soTimeout = 3000
                    val input = peer.getInputStream()
                    val bytes = java.io.ByteArrayOutputStream()
                    var state = 0
                    while (state < 4) {
                        val byte = input.read()
                        if (byte < 0) break
                        bytes.write(byte)
                        state = when {
                            state == 0 && byte == 13 -> 1
                            state == 1 && byte == 10 -> 2
                            state == 2 && byte == 13 -> 3
                            state == 3 && byte == 10 -> 4
                            byte == 13 -> 1
                            else -> 0
                        }
                    }
                    received.set(bytes.toString(Charsets.ISO_8859_1.name()))
                    val body = "ok".toByteArray()
                    peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n".toByteArray() + body)
                }
            }.apply { isDaemon = true; start() }
            val changed = CountDownLatch(1)
            val proxy = dev.t4xsuite.proxy.LocalProxy(object : dev.t4xsuite.proxy.LocalProxy.Listener {
                override fun changed() { changed.countDown() }
                override fun waiting(request: InterceptedRequest) = Unit
            })
            proxy.start()
            try {
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 5000
                    val authority = "127.0.0.1:${upstream.localPort}"
                    client.getOutputStream().write("GET http://$authority/path?q=1 HTTP/1.1\r\nHost: $authority\r\n\r\n".toByteArray())
                    val response = client.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                    check(response.contains("HTTP/1.1 200 OK"))
                    check(response.endsWith("ok"))
                }
                server.join(3000)
                check(received.get().startsWith("GET /path?q=1 HTTP/1.1")) { received.get() }
                check(proxy.history().first().status == 200)
            } finally {
                proxy.stop()
            }
        }
    }

    runProxyRegressions(::test)
    runWebSocketDeflateTests(::test)
    println("$passed proxy tests passed.")
    AiTests.runAll()
}
