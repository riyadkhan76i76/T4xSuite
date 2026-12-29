package dev.t4xsuite.tests

import dev.t4xsuite.core.NativeCore
import dev.t4xsuite.core.ReactorSession
import dev.t4xsuite.core.VpnSocketProtector
import dev.t4xsuite.proxy.ExchangeState
import dev.t4xsuite.proxy.FakeIpDns
import dev.t4xsuite.proxy.InterceptedRequest
import dev.t4xsuite.proxy.LocalProxy
import dev.t4xsuite.proxy.TunPacketEngine
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private fun nw(b: ByteArray, p: Int) = ((b[p].toInt() and 255) shl 8) or (b[p + 1].toInt() and 255)
private fun nn(b: ByteArray, p: Int) = (nw(b, p) shl 16) or nw(b, p + 2)
private fun ns(b: ByteArray, p: Int, n: Int) { b[p] = (n ushr 8).toByte(); b[p + 1] = n.toByte() }
private fun nl(b: ByteArray, p: Int, n: Int) { ns(b, p, n ushr 16); ns(b, p + 2, n) }
private fun nc(b: ByteArray): Int {
    var sum = 0L
    for (p in b.indices step 2) sum += ((b[p].toInt() and 255) shl 8) + if (p + 1 < b.size) b[p + 1].toInt() and 255 else 0
    while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
    return sum.inv().toInt() and 65535
}
private fun nativeChecksums(b: ByteArray) {
    val h = (b[0].toInt() and 15) * 4
    ns(b, 10, 0); ns(b, 10, nc(b.copyOfRange(0, h)))
    val field = if (b[9].toInt() == 6) h + 16 else h + 6
    ns(b, field, 0)
    val n = b.size - h
    val pseudo = b.copyOfRange(12, 20) + byteArrayOf(0, b[9], (n ushr 8).toByte(), n.toByte())
    val c = nc(pseudo + b.copyOfRange(h, b.size))
    ns(b, field, if (c == 0 && b[9].toInt() == 17) 65535 else c)
}
private fun nativePacket(port: Int, data: ByteArray = byteArrayOf(), tcp: Boolean = false, seq: Int = 100,
                         ack: Int = 0, flags: Int = 2, window: Int = 65535, scale: Int? = null,
                         dst: Int = 0x08080808, sport: Int = 53000): ByteArray {
    val th = if (tcp) if (scale == null) 20 else 28 else 8
    return ByteArray(20 + th + data.size).also { b ->
        b[0] = 0x45; ns(b, 2, b.size); b[8] = 64; b[9] = if (tcp) 6 else 17
        nl(b, 12, 0x0a4d0002); nl(b, 16, dst); ns(b, 20, sport); ns(b, 22, port)
        if (tcp) {
            nl(b, 24, seq); nl(b, 28, ack); b[32] = ((th / 4) shl 4).toByte(); b[33] = flags.toByte(); ns(b, 34, window)
            if (scale != null) byteArrayOf(2, 4, 5, 120, 1, 3, 3, scale.toByte()).copyInto(b, 40)
        } else ns(b, 24, th + data.size)
        data.copyInto(b, 20 + th); nativeChecksums(b)
    }
}
private fun nativeDns(name: String, type: Int = 1, edns: Boolean = false): ByteArray = ByteArrayOutputStream().apply {
    write(byteArrayOf(0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, if (edns) 1 else 0))
    name.split('.').forEach { write(it.length); write(it.toByteArray()) }
    write(byteArrayOf(0, (type ushr 8).toByte(), type.toByte(), 0, 1))
    if (edns) write(byteArrayOf(0, 0, 41, 4, 0, 0, 0, 0, 0, 0, 0))
}.toByteArray()
private fun nativeHello(host: String, keyShareBytes: Int = 0): ByteArray {
    val name = host.toByteArray()
    val names = byteArrayOf(0, 0, name.size.toByte()) + name
    val list = byteArrayOf(0, names.size.toByte()) + names
    fun word(n: Int) = byteArrayOf((n ushr 8).toByte(), n.toByte())
    val share = if (keyShareBytes == 0) byteArrayOf() else
        word(51) + word(keyShareBytes + 6) + word(keyShareBytes + 4) + word(0x11ec) + word(keyShareBytes) + ByteArray(keyShareBytes) { 7 } +
            word(21) + word(400) + ByteArray(400)
    val extension = share + byteArrayOf(0, 0, 0, list.size.toByte()) + list
    val body = byteArrayOf(3, 3) + ByteArray(32) + byteArrayOf(0, 0, 2, 0x13, 1, 1, 0) + word(extension.size) + extension
    val handshake = byteArrayOf(1, (body.size ushr 16).toByte(), (body.size ushr 8).toByte(), body.size.toByte()) + body
    return byteArrayOf(22, 3, 1) + word(handshake.size) + handshake
}
private fun assertNativePacket(b: ByteArray) {
    if (b[0].toInt() ushr 4 and 15 == 6) {
        check(nw(b, 4) == b.size - 40)
        val n = b.size - 40
        check(nc(b.copyOfRange(8, 40) + byteArrayOf(0, 0, (n ushr 8).toByte(), n.toByte(), 0, 0, 0, b[6]) + b.copyOfRange(40, b.size)) == 0)
        return
    }
    check(nw(b, 2) == b.size && nc(b.copyOfRange(0, 20)) == 0)
    if (b[9].toInt() == 1) check(nc(b.copyOfRange(20, b.size)) == 0)
    else {
        val n = b.size - 20
        check(nc(b.copyOfRange(12, 20) + byteArrayOf(0, b[9], (n ushr 8).toByte(), n.toByte()) + b.copyOfRange(20, b.size)) == 0)
    }
}
private fun fdCount() = checkNotNull(File("/proc/self/fd").list()).size
private fun eventuallyNative(block: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!block()) { check(System.nanoTime() < deadline) { "Native worker did not release resources" }; Thread.sleep(5) }
}
private class ReactorTun(proxyPort: Int = 1, mtu: Int = 1500,
                         protector: VpnSocketProtector = VpnSocketProtector { true }) : AutoCloseable {
    val fds = NativeCore.createTestTunPair()
    val handle = NativeCore.startReactor(protector, fds[0], proxyPort, mtu)
    init { check(handle != 0L) }
    fun send(b: ByteArray) { check(NativeCore.writeTestFd(fds[1], b) == b.size) }
    fun next(timeout: Int = 3000): ByteArray = checkNotNull(NativeCore.readTestFd(fds[1], 65535, timeout)) { "No reactor TUN packet" }.also(::assertNativePacket)
    fun dns(name: String, type: Int = 1, edns: Boolean = false): ByteArray {
        send(nativePacket(53, nativeDns(name, type, edns))); return next().let { it.copyOfRange(28, it.size) }
    }
    override fun close() { NativeCore.stopReactor(handle); NativeCore.closeTestFd(fds[1]) }
}

private class NativeTun(port: Int = 1, protector: VpnSocketProtector = VpnSocketProtector { true }) : AutoCloseable {
    val fds = NativeCore.createTestTunPair()
    val handle = NativeCore.startVpnEngine(protector, fds[0], port)
    init { check(handle != 0L) }
    fun send(b: ByteArray) { check(NativeCore.writeTestFd(fds[1], b) == b.size) }
    fun next(timeout: Int = 3000): ByteArray = checkNotNull(NativeCore.readTestFd(fds[1], 65535, timeout)) { "No native TUN packet" }.also(::assertNativePacket)
    fun matching(test: (ByteArray) -> Boolean): ByteArray {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) { check(System.nanoTime() < deadline); val b = next(); if (test(b)) return b }
    }
    fun dns(name: String, type: Int = 1, edns: Boolean = false): ByteArray {
        send(nativePacket(53, nativeDns(name, type, edns))); return next().let { it.copyOfRange(28, it.size) }
    }
    inner class Client(val port: Int = 80, val dst: Int = 0x08080808, scale: Int? = null, initial: Int = 100) {
        var sequence = initial + 1
        var acknowledgement = 0
        var window = 65535
        init {
            send(nativePacket(port, tcp = true, seq = initial, scale = scale, dst = dst))
            val syn = next(); check(syn[33].toInt() == 0x12 && nn(syn, 28) == sequence)
            if (scale != null) check(syn.copyOfRange(40, 48).contentEquals(byteArrayOf(2, 4, 5, 120, 1, 3, 3, 2)))
            acknowledgement = nn(syn, 24) + 1; ack()
        }
        fun packet(data: ByteArray = byteArrayOf(), flags: Int = 0x10, seq: Int = sequence) =
            nativePacket(port, data, true, seq, acknowledgement, flags, window, dst = dst)
        fun ack() = send(packet())
        fun data(data: ByteArray) { send(packet(data, 0x18)); sequence += data.size }
        fun fin() { send(packet(flags = 0x11)); sequence++ }
        fun readToFin(): ByteArray {
            val body = ByteArrayOutputStream()
            while (true) {
                val b = next(); val flags = b[33].toInt() and 255
                check(flags and 4 == 0) { "Native engine emitted RST during relay" }
                val h = (b[32].toInt() ushr 4 and 15) * 4 + 20
                if (b.size > h || flags and 1 != 0) {
                    check(nn(b, 24) == acknowledgement)
                    body.write(b, h, b.size - h); acknowledgement += b.size - h
                    if (flags and 1 != 0) acknowledgement++
                    ack()
                }
                if (flags and 1 != 0) return body.toByteArray()
            }
        }
    }
    override fun close() { NativeCore.stopVpnEngine(handle); NativeCore.closeTestFd(fds[1]) }
}
private fun nativeHeader(s: Socket): String {
    val b = ByteArrayOutputStream()
    while (!b.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
        val n = s.getInputStream().read(); check(n >= 0); b.write(n); check(b.size() <= 32768)
    }
    return b.toString("ISO-8859-1")
}
private fun nativeServer(block: (ServerSocket, AtomicReference<Throwable>) -> Unit, peer: (Socket) -> Unit) {
    ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
        server.soTimeout = 5000
        val error = AtomicReference<Throwable>()
        val worker = Thread {
            try { server.accept().use { it.soTimeout = 5000; peer(it) } }
            catch (e: Throwable) { error.set(e) }
        }.apply { isDaemon = true; start() }
        block(server, error)
        worker.join(6000); check(!worker.isAlive); error.get()?.let { throw it }
    }
}

fun runNativeVpnTests() {
    check(NativeCore.isAvailable.get())
    var passed = 0
    fun test(name: String, block: () -> Unit) { block(); passed++; println("PASS native VPN $name") }
    test("IPv6 fast refusals match Kotlin byte-for-byte without protection or flow allocation") {
        val protects = AtomicInteger()
        NativeTun(protector = VpnSocketProtector { protects.incrementAndGet(); false }).use { tun ->
            for (packet in listOf(ipv6Packet(6), ipv6Packet(6, sequence = 123), ipv6Packet(17),
                ipv6Packet(17, 1), ipv6Packet(17, 1452))) {
                val output = mutableListOf<ByteArray>()
                val endpoint = object : TunPacketEngine.Listener {
                    override fun writePacket(packet: ByteArray) { output.add(packet) }
                    override fun openTcp(flowId: Long, destinationAddress: String, destinationPort: Int) = error("IPv6 flow")
                    override fun tcpData(flowId: Long, data: ByteArray) = error("IPv6 data")
                    override fun tcpHalfClosed(flowId: Long) = error("IPv6 FIN")
                    override fun closeTcp(flowId: Long) = error("IPv6 close")
                    override fun udpPacket(flowId: Long, destinationAddress: String, destinationPort: Int, data: ByteArray) = error("IPv6 UDP")
                    override fun closeUdp(flowId: Long) = error("IPv6 UDP close")
                }
                TunPacketEngine(endpoint).process(packet)
                tun.send(packet)
                val reply = tun.next()
                checkIpv6Refusal(packet, reply)
                check(reply.contentEquals(output.single()))
            }
            malformedIpv6Packets().forEach(tun::send)
            check(NativeCore.readTestFd(tun.fds[1], 65535, 100) == null)
            check(tun.dns("still-alive.test").isNotEmpty() && protects.get() == 0)
        }
    }
    test("Fake-IP checksums, EDNS0, canary, empty AAAA/HTTPS and 16384 stable mappings") {
        NativeTun().use { t ->
            val first = t.dns("host0.test", edns = true)
            check(first.contentEquals(FakeIpDns().answer(nativeDns("host0.test", edns = true))))
            val ip = nn(first, first.size - 4)
            check(ip.toLong() and 0xffffffffL in 0xc612000aL..0xc613fffeL)
            val addresses = hashSetOf(ip)
            for (i in 1 until 16384) {
                val r = t.dns("host$i.test"); check(nw(r, 6) == 1); check(addresses.add(nn(r, r.size - 4)))
            }
            check(nw(t.dns("overflow.test"), 2) and 15 == 2)
            check(t.dns("HOST0.TEST").takeLast(4) == first.takeLast(4))
            check(nw(t.dns("UsE-ApPlIcAtIoN-DnS.NeT"), 2) and 15 == 3)
            for (kind in listOf(28, 65, 16)) { val r = t.dns("other.test", kind, true); check(nw(r, 2) and 15 == 0 && nw(r, 6) == 0 && nw(r, 10) == 0) }
            for (name in listOf("_service.test", "-bad.test", "bad-.test")) {
                for (kind in listOf(1, 28)) check(t.dns(name, kind).contentEquals(FakeIpDns().answer(nativeDns(name, kind))))
            }
        }
    }
    test("Private DNS TCP853 SYN immediately resets without a socket") {
        val calls = AtomicInteger()
        NativeTun(protector = VpnSocketProtector { calls.incrementAndGet(); true }).use { t ->
            t.send(nativePacket(853, tcp = true, seq = Int.MAX_VALUE))
            val b = t.next(); check(b[33].toInt() == 0x14 && nn(b, 28) == Int.MIN_VALUE && nn(b, 24) == 0)
            check(calls.get() == 0)
        }
    }
    test("QUIC gets RFC792 ICMP port unreachable including IPv4 options") {
        NativeTun(protector = VpnSocketProtector { error("QUIC opened a socket") }).use { t ->
            val base = nativePacket(443, byteArrayOf(1, 2, 3))
            val b = (base.take(20) + listOf<Byte>(1, 1, 1, 1) + base.drop(20)).toByteArray()
            b[0] = 0x46; ns(b, 2, b.size); nativeChecksums(b)
            t.send(b); val r = t.next()
            check(r[9].toInt() == 1 && r[20].toInt() == 3 && r[21].toInt() == 3)
            check(r.copyOfRange(28, r.size).contentEquals(b.copyOfRange(0, 32)))
        }
    }
    test("invalid IPv4, transport checksums, fragments and truncated DNS drop cleanly") {
        NativeTun().use { t ->
            val b = nativePacket(53, nativeDns("valid.test"))
            for (n in 1 until b.size) t.send(b.copyOf(n))
            t.send(b.copyOf().also { it[it.lastIndex] = 2 })
            t.send(b.copyOf().also { ns(it, 6, 0x2000); nativeChecksums(it) })
            t.send(nativePacket(853, tcp = true).also { it[36] = (it[36].toInt() xor 1).toByte() })
            t.send(b.copyOf().also { it[0] = 0x65 })
            check(NativeCore.readTestFd(t.fds[1], 65535, 100) == null)
            check(nw(t.dns("valid.test"), 6) == 1)
        }
    }
    test("plain HTTP rewrite, protected callback, scaled handshake, ordered EOF and FIN") {
        val calls = AtomicInteger()
        nativeServer({ server, _ ->
            NativeTun(server.localPort, VpnSocketProtector { fd ->
                check(java.nio.file.Files.readSymbolicLink(File("/proc/self/fd/$fd").toPath()).toString().startsWith("socket:")); calls.incrementAndGet(); true
            }).use { t ->
                val c = t.Client(scale = 7, initial = Int.MAX_VALUE - 2)
                c.data("G".toByteArray()); c.data("ET /path?q=1 HTTP/1.1\r\nHost: plain.test\r\n\r\n".toByteArray())
                check(String(c.readToFin()) == "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK")
                // A late retransmission cannot replace the observed EOF with RST.
                t.send(c.packet("\r\n\r\n".toByteArray(), 0x18, c.sequence - 4)); check(t.next()[33].toInt() == 0x10)
                c.fin(); val ack = t.next(); check(ack[33].toInt() == 0x10)
            }
        }, { s ->
            check(nativeHeader(s) == "GET http://plain.test:80/path?q=1 HTTP/1.1\r\nHost: plain.test\r\n\r\n")
            s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray()); s.shutdownOutput()
            check(s.getInputStream().read() == -1)
        })
        check(calls.get() == 1)
    }
    test("fragmented SNI CONNECT200, prefetched bytes and queued TLS preserve stream") {
        val hello = nativeHello("sni.test")
        nativeServer({ server, _ ->
            NativeTun(server.localPort).use { t ->
                val r = t.dns("mapped.test"); val dst = nn(r, r.size - 4)
                val c = t.Client(443, dst)
                c.data(hello.copyOf(2)); c.data(hello.copyOfRange(2, hello.size)); c.fin()
                check(c.readToFin().contentEquals("PRE".toByteArray() + hello))
            }
        }, { s ->
            check(nativeHeader(s).startsWith("CONNECT mapped.test:443 HTTP/1.1\r\n"))
            s.getOutputStream().write("HTTP/1.1 200 OK\r\nX-Test: 1\r\n".toByteArray())
            s.getOutputStream().write("\r\nPRE".toByteArray())
            check(s.getInputStream().readNBytes(hello.size).contentEquals(hello)); check(s.getInputStream().read() == -1)
            s.getOutputStream().write(hello); s.shutdownOutput()
        })
    }
    test("two MTU-sized PQ ClientHello segments wait for late SNI on a cached raw IPv4") {
        val hello = nativeHello("pq-browser.test", 1216)
        check(hello.size > 1600 && hello.size < 2100)
        val calls = AtomicInteger()
        nativeServer({ server, _ ->
            NativeTun(server.localPort, VpnSocketProtector { calls.incrementAndGet(); true }).use { t ->
                val c = t.Client(443)
                c.data(hello.copyOf(1460))
                t.matching { nn(it, 28) == c.sequence }
                check(calls.get() == 0) { "CONNECT opened before second ClientHello segment" }
                c.data(hello.copyOfRange(1460, hello.size)); c.fin()
                check(c.readToFin().contentEquals(hello))
            }
        }, { s ->
            check(nativeHeader(s).startsWith("CONNECT pq-browser.test:443 HTTP/1.1\r\n"))
            s.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
            check(s.getInputStream().readBytes().contentEquals(hello))
            s.getOutputStream().write(hello); s.shutdownOutput()
        })
        check(calls.get() == 1)
    }
    test("incomplete TLS header falls back at the 500ms assembly deadline without another packet") {
        nativeServer({ server, _ ->
            NativeTun(server.localPort).use { t ->
                val c = t.Client(443)
                val start = System.nanoTime()
                c.data(byteArrayOf(22, 3, 1, 7, 0))
                check(String(c.readToFin()) == "deadline")
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                check(elapsed in 350..950) { "Assembly deadline took ${elapsed}ms" }
            }
        }, { s ->
            check(nativeHeader(s).startsWith("CONNECT 8.8.8.8:443 HTTP/1.1\r\n"))
            s.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\ndeadline".toByteArray()); s.shutdownOutput()
            check(s.getInputStream().readNBytes(5).contentEquals(byteArrayOf(22, 3, 1, 7, 0)))
        })
    }
    test("real LocalProxy forwards rewritten Fake-IP HTTP and captures history") {
        val proxy = LocalProxy(object : LocalProxy.Listener {
            override fun changed() = Unit
            override fun waiting(request: InterceptedRequest) { error("Unexpected intercept") }
        })
        val upstreamProtection = AtomicInteger()
        proxy.setSocketProtector { check(!it.isConnected); upstreamProtection.incrementAndGet(); true }
        proxy.start()
        try {
            nativeServer({ server, _ ->
                NativeTun(proxy.port).use { t ->
                    val answer = t.dns("localhost")
                    val c = t.Client(server.localPort, nn(answer, answer.size - 4))
                    c.data("GET /native HTTP/1.1\r\nHost: localhost:${server.localPort}\r\nConnection: close\r\n\r\n".toByteArray())
                    val response = String(c.readToFin())
                    check(response.startsWith("HTTP/1.1 200 ") && response.endsWith("\r\n\r\nNATIVE"))
                    eventuallyNative { proxy.history().any { it.method == "GET" && it.state == ExchangeState.FORWARDED && it.status == 200 } }
                }
            }, { socket ->
                check(nativeHeader(socket).startsWith("GET /native HTTP/1.1\r\n"))
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\nNATIVE".toByteArray())
            })
            check(upstreamProtection.get() == 1)
        } finally { proxy.stop() }
    }
    test("unmapped SNI and pre200 EOF/rejection abort with RST") {
        for (response in listOf("", "HTTP/1.1 503 Rejected\r\n\r\n")) {
            nativeServer({ server, _ ->
                NativeTun(server.localPort).use { t ->
                    val c = t.Client(443)
                    val ordinary = nativeHello("sni.test")
                    // Split the handshake across TLS records as well as TCP packets.
                    val hello = byteArrayOf(22, 3, 1, 0, 8) + ordinary.copyOfRange(5, 13) +
                        byteArrayOf(22, 3, 1, 0, (ordinary.size - 13).toByte()) + ordinary.copyOfRange(13, ordinary.size)
                    c.data(hello.copyOf(2)); c.data(hello.copyOfRange(2, hello.size))
                    val r = t.matching { it[33].toInt() and 5 != 0 }; check(r[33].toInt() and 4 != 0)
                }
            }, { s ->
                check(nativeHeader(s).startsWith("CONNECT sni.test:443 HTTP/1.1\r\n")); s.getOutputStream().write(response.toByteArray())
            })
        }
    }
    test("protect false/exception prevents connect and returns RST") {
        for (throws in listOf(false, true)) {
            val calls = AtomicInteger()
            NativeTun(protector = VpnSocketProtector { calls.incrementAndGet(); if (throws) throw IllegalStateException("fixture"); false }).use { t ->
                val c = t.Client(); c.data("GET / HTTP/1.1\r\nHost: denied.test\r\n\r\n".toByteArray())
                check(t.matching { it[33].toInt() and 4 != 0 }[33].toInt() == 0x14); check(calls.get() == 1)
            }
        }
    }
    test("raw TCP OOO overlap drains once before client FIN") {
        val payload = ByteArray(6000) { (1 + it % 250).toByte() }
        nativeServer({ server, _ ->
            NativeTun().use { t ->
                val c = t.Client(server.localPort, 0x7f000001)
                t.send(c.packet(payload.copyOfRange(2000, payload.size), 0x19, c.sequence + 2000))
                t.send(c.packet(payload.copyOfRange(0, 3000), 0x18))
                c.sequence += payload.size + 1
                check(c.readToFin().contentEquals(payload))
            }
        }, { s ->
            check(s.getInputStream().readBytes().contentEquals(payload)); s.getOutputStream().write(payload); s.shutdownOutput()
        })
    }
    test("UDP protected direct datagrams return valid checksums") {
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 4000
            val calls = AtomicInteger()
            NativeTun(protector = VpnSocketProtector { calls.incrementAndGet(); true }).use { t ->
                t.send(nativePacket(server.localPort, "udp".toByteArray(), dst = 0x7f000001))
                val p = DatagramPacket(ByteArray(1024), 1024); server.receive(p); server.send(DatagramPacket(p.data, p.length, p.socketAddress))
                val r = t.next(); check(String(r.copyOfRange(28, r.size)) == "udp" && calls.get() == 1)
            }
        }
    }
    test("stop never joins blocked protector, stale handles safe, all descriptors released") {
        // Warm JVM /proc plumbing before the baseline descriptor count.
        fdCount(); val before = fdCount()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val t = NativeTun(protector = VpnSocketProtector { entered.countDown(); check(release.await(4, TimeUnit.SECONDS)); true })
        val c = t.Client(); c.data("GET / HTTP/1.1\r\nHost: stop.test\r\n\r\n".toByteArray()); check(entered.await(3, TimeUnit.SECONDS))
        val at = System.nanoTime(); NativeCore.stopVpnEngine(t.handle)
        check(System.nanoTime() - at < TimeUnit.MILLISECONDS.toNanos(100))
        release.countDown(); t.close()
        eventuallyNative { fdCount() <= before }
        NativeCore.stopVpnEngine(t.handle); NativeCore.stopVpnEngine(Long.MAX_VALUE)
        repeat(40) { NativeTun().close() }
        eventuallyNative { fdCount() <= before }
        for (port in listOf(0, 65536)) {
            val fds = NativeCore.createTestTunPair()
            check(NativeCore.startVpnEngine(VpnSocketProtector { true }, fds[0], port) == 0L)
            NativeCore.closeTestFd(fds[1])
        }
        for (fd in listOf(-1, Int.MAX_VALUE)) check(NativeCore.startVpnEngine(VpnSocketProtector { true }, fd, 1) == 0L)
        eventuallyNative { fdCount() <= before }
    }
    println("$passed native VPN host JNI groups passed")
}

fun runReactorTests() {
    check(NativeCore.isAvailable.get())
    var passed = 0
    fun test(name: String, block: () -> Unit) { block(); passed++; println("PASS reactor $name") }

    test("startup reports zero counters and shutdown joins without leaking descriptors") {
        fdCount(); val before = fdCount()
        repeat(8) {
            ReactorTun().use { t ->
                check(NativeCore.isReactorRunning(t.handle))
                val telemetry = checkNotNull(NativeCore.reactorTelemetry(t.handle))
                check(telemetry.rxBytes == 0L && telemetry.txBytes == 0L)
                check(telemetry.activeTcp == 0L && telemetry.activeUdp == 0L)
                check(telemetry.dnsQueries == 0L && telemetry.quicBlocked == 0L)
                val at = System.nanoTime()
                NativeCore.stopReactor(t.handle)
                check(System.nanoTime() - at < TimeUnit.SECONDS.toNanos(2))
                check(!NativeCore.isReactorRunning(t.handle))
            }
        }
        eventuallyNative { fdCount() <= before }
        for (port in listOf(0, 65536)) {
            val fds = NativeCore.createTestTunPair()
            check(NativeCore.startReactor(VpnSocketProtector { true }, fds[0], port, 1500) == 0L)
            NativeCore.closeTestFd(fds[1])
        }
        check(NativeCore.startReactor(VpnSocketProtector { true }, -1, 1, 1500) == 0L)
        NativeCore.stopReactor(0L)
        NativeCore.stopReactor(Long.MAX_VALUE)
        check(NativeCore.reactorTelemetry(Long.MAX_VALUE) == null)
        check(NativeCore.takeSessionInfo(Long.MAX_VALUE, 1234) == null)
        eventuallyNative { fdCount() <= before }
    }

    test("FakeDNS answers and rx/DNS counters advance without per-packet JNI") {
        ReactorTun().use { t ->
            val answer = t.dns("reactor-telemetry.test")
            check(nw(answer, 6) == 1)
            val telemetry = checkNotNull(NativeCore.reactorTelemetry(t.handle))
            check(telemetry.dnsQueries == 1L)
            check(telemetry.rxBytes > 0L)
            check(telemetry.activeUdp == 0L)
        }
    }

    test("production reactor returns NODATA for AAAA and keeps IPv4 Fake-IP A answers") {
        ReactorTun().use { t ->
            val aaaa = t.dns("dual-stack.test", 28)
            check(nw(aaaa, 0) == 0x1234)
            check(nw(aaaa, 2) and 15 == 0) // NOERROR, empty answer section.
            check(nw(aaaa, 6) == 0 && nw(aaaa, 10) == 0)
            check(aaaa.size == 12 + 17 + 4) // question only, no RR appended.

            val a = t.dns("dual-stack.test", 1)
            check(nw(a, 2) and 15 == 0 && nw(a, 6) == 1)
            val ip = nn(a, a.size - 4)
            check(ip.toLong() and 0xffffffffL in 0xc612000aL..0xc613fffeL)
        }
    }

    test("UDP/443 returns ICMP port unreachable and counts QUIC downgrades") {
        val protects = AtomicInteger()
        ReactorTun(protector = VpnSocketProtector { protects.incrementAndGet(); true }).use { t ->
            t.send(nativePacket(443, byteArrayOf(1, 2, 3)))
            val r = t.next()
            check(r[9].toInt() == 1 && r[20].toInt() == 3 && r[21].toInt() == 3)
            check(protects.get() == 0)
            check(NativeCore.reactorTelemetry(t.handle)?.quicBlocked == 1L)
        }
    }

    test("TCP/853 resets immediately without a flow or socket") {
        val protects = AtomicInteger()
        ReactorTun(protector = VpnSocketProtector { protects.incrementAndGet(); true }).use { t ->
            t.send(nativePacket(853, tcp = true, seq = Int.MAX_VALUE))
            val b = t.next()
            check(b[33].toInt() == 0x14 && nn(b, 28) == Int.MIN_VALUE && nn(b, 24) == 0)
            check(protects.get() == 0)
            check(NativeCore.reactorTelemetry(t.handle)?.activeTcp == 0L)
        }
    }

    test("redirected TCP exposes a one-shot original destination to LocalProxy") {
        val proxy = LocalProxy(object : LocalProxy.Listener {
            override fun changed() = Unit
            override fun waiting(request: InterceptedRequest) = Unit
        })
        proxy.start()
        try {
            ReactorTun(proxy.port).use { t ->
                val captured = AtomicReference<ReactorSession?>()
                val takenPort = AtomicInteger()
                val latch = CountDownLatch(1)
                proxy.sessionLookup = { port ->
                    NativeCore.takeSessionInfo(t.handle, port).also { session ->
                        if (session != null) { captured.set(session); takenPort.set(port); latch.countDown() }
                    }
                }
                val answer = t.dns("native-reactor.test")
                val dst = nn(answer, answer.size - 4)
                t.send(nativePacket(80, tcp = true, dst = dst))
                val synAck = t.next()
                check(synAck[33].toInt() == 0x12)
                check(latch.await(5, TimeUnit.SECONDS)) { "Redirected accept did not reach LocalProxy" }
                val session = checkNotNull(captured.get())
                check(session.domain == "native-reactor.test")
                check(session.originalHost == "198.18.${dst ushr 8 and 255}.${dst and 255}")
                check(session.originalPort == 80)
                check(session.clientHost == "10.77.0.2" && session.clientPort == 53000)
                check(takenPort.get() in 1..65535)
                check(NativeCore.takeSessionInfo(t.handle, takenPort.get()) == null)
                check(NativeCore.reactorTelemetry(t.handle)?.activeTcp == 1L)
            }
        } finally {
            proxy.sessionLookup = null
            proxy.stop()
        }
    }

    test("rapid start/stop plus duplicate and concurrent stops stay idempotent and leak-free") {
        fdCount(); val before = fdCount()
        repeat(24) {
            val t = ReactorTun()
            check(NativeCore.isReactorRunning(t.handle))
            NativeCore.stopReactor(t.handle)
            NativeCore.stopReactor(t.handle) // Duplicate stop must be a no-op.
            check(!NativeCore.isReactorRunning(t.handle))
            check(NativeCore.reactorTelemetry(t.handle) == null)
            NativeCore.closeTestFd(t.fds[1])
        }
        repeat(8) {
            val t = ReactorTun()
            val gate = CountDownLatch(1)
            val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
            val stoppers = (0 until 8).map {
                Thread {
                    try { gate.await(); NativeCore.stopReactor(t.handle) }
                    catch (error: Throwable) { errors.add(error) }
                }.apply { isDaemon = true; start() }
            }
            gate.countDown()
            stoppers.forEach { it.join(5000); check(!it.isAlive) { "Concurrent stop worker stuck" } }
            check(errors.isEmpty()) { "Concurrent stop failed: ${errors.first()}" }
            check(!NativeCore.isReactorRunning(t.handle))
            check(NativeCore.reactorTelemetry(t.handle) == null)
            NativeCore.closeTestFd(t.fds[1])
        }
        // Immediate shutdown without ever writing a packet exercises the startup/join race.
        repeat(16) {
            val fds = NativeCore.createTestTunPair()
            val handle = NativeCore.startReactor(VpnSocketProtector { true }, fds[0], 1, 1500)
            check(handle != 0L)
            NativeCore.stopReactor(handle)
            NativeCore.closeTestFd(fds[1])
        }
        eventuallyNative { fdCount() <= before }
    }

    test("stale reactor and invalid source-port lookups fail closed") {
        val t = ReactorTun()
        val stale = t.handle
        NativeCore.stopReactor(stale)
        check(NativeCore.takeSessionInfo(stale, 1234) == null)
        check(NativeCore.reactorTelemetry(stale) == null)
        check(NativeCore.takeSessionInfo(0L, 1234) == null)
        for (port in listOf(-1, 0, 65536, Int.MIN_VALUE, Int.MAX_VALUE)) {
            check(NativeCore.takeSessionInfo(stale, port) == null)
            check(NativeCore.takeSessionInfo(0L, port) == null)
        }
        NativeCore.closeTestFd(t.fds[1])
    }
    println("$passed reactor host JNI groups passed")
}
