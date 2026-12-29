package dev.t4xsuite.tests

import dev.t4xsuite.proxy.FakeIpDns
import dev.t4xsuite.proxy.TransparentProxyBridge
import dev.t4xsuite.proxy.TunPacketEngine
import dev.t4xsuite.proxy.VpnNioEventLoop
import dev.t4xsuite.proxy.CertificateAuthorityCore
import dev.t4xsuite.proxy.LocalProxy
import dev.t4xsuite.proxy.InterceptedRequest
import dev.t4xsuite.proxy.ExchangeState
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.SelectionKey
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/** Executed by test_ui_contract.py against the complete production packet/bridge classes. */
private fun word(b: ByteArray, p: Int) = ((b[p].toInt() and 255) shl 8) or (b[p + 1].toInt() and 255)
private fun number(b: ByteArray, p: Int) = (word(b, p) shl 16) or word(b, p + 2)
private fun setWord(b: ByteArray, p: Int, n: Int) { b[p] = (n ushr 8).toByte(); b[p + 1] = n.toByte() }
private fun setNumber(b: ByteArray, p: Int, n: Int) { setWord(b, p, n ushr 16); setWord(b, p + 2, n) }
private fun ip(b: ByteArray, p: Int) = (p until p + 4).joinToString(".") { (b[it].toInt() and 255).toString() }
private fun internetChecksum(b: ByteArray, offset: Int, length: Int): Int {
    var sum = 0L
    var p = offset
    while (p + 1 < offset + length) {
        sum += ((b[p].toInt() and 255) shl 8) or (b[p + 1].toInt() and 255)
        p += 2
    }
    if (p < offset + length) sum += (b[p].toInt() and 255) shl 8
    while (sum ushr 16 != 0L) sum = (sum and 0xffff) + (sum ushr 16)
    return sum.inv().toInt() and 0xffff
}
private fun setInternetChecksum(b: ByteArray, offset: Int, length: Int, field: Int) {
    setWord(b, field, 0)
    setWord(b, field, internetChecksum(b, offset, length))
}
private fun dns(name: String, type: Int, edns: Boolean = false): ByteArray {
    val q = ByteArrayOutputStream()
    q.write(byteArrayOf(0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, if (edns) 1 else 0))
    name.split('.').forEach { q.write(it.length); q.write(it.toByteArray(Charsets.US_ASCII)) }
    q.write(byteArrayOf(0, (type ushr 8).toByte(), type.toByte(), 0, 1))
    if (edns) q.write(byteArrayOf(0, 0, 41, 4, 0, 0, 0, 0, 0, 0, 0)) // Empty EDNS0 OPT record.
    return q.toByteArray()
}
private fun hello(host: String?): ByteArray {
    val name = host.orEmpty().toByteArray(Charsets.US_ASCII)
    val names = byteArrayOf(0, 0, name.size.toByte()) + name
    val list = byteArrayOf(0, names.size.toByte()) + names
    val extension = if (host == null) byteArrayOf() else byteArrayOf(0, 0, 0, list.size.toByte()) + list
    val body = byteArrayOf(3, 3) + ByteArray(32) + byteArrayOf(0, 0, 2, 0x13, 1, 1, 0, 0, extension.size.toByte()) + extension
    val handshake = byteArrayOf(1, 0, 0, body.size.toByte()) + body
    return byteArrayOf(22, 3, 1, 0, handshake.size.toByte()) + handshake
}
private fun packet(port: Int, payload: ByteArray, tcp: Boolean = false, seq: Int = 0, ack: Int = 0, flags: Int = 0): ByteArray {
    val b = ByteArray((if (tcp) 40 else 28) + payload.size)
    b[0] = 0x45; setWord(b, 2, b.size); b[8] = 64; b[9] = if (tcp) 6 else 17
    byteArrayOf(10, 77, 0, 2, 8, 8, 8, 8).copyInto(b, 12)
    setWord(b, 20, 53000); setWord(b, 22, port)
    if (tcp) {
        setNumber(b, 24, seq); setNumber(b, 28, ack); b[32] = 0x50; b[33] = flags.toByte(); setWord(b, 34, 65535)
    } else setWord(b, 24, payload.size + 8)
    payload.copyInto(b, if (tcp) 40 else 28)
    setInternetChecksum(b, 0, 20, 10)
    return b
}
private fun scaledSyn(scale: Int, sequence: Int = 100): ByteArray {
    val b = packet(443, byteArrayOf(), true, sequence, 0, 2).copyOf(48)
    setWord(b, 2, b.size); b[32] = 0x70
    byteArrayOf(2, 4, 5, 120, 1, 3, 3, scale.toByte()).copyInto(b, 40)
    return b
}
private fun validChecksum(b: ByteArray): Boolean {
    var sum = 0L
    b.indices.step(2).forEach { p ->
        sum += ((b[p].toInt() and 255) shl 8) + if (p + 1 < b.size) b[p + 1].toInt() and 255 else 0
    }
    while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
    return sum == 65535L
}
private fun checkPacket(b: ByteArray) {
    check(word(b, 2) == b.size && b[8].toInt() == 64 && validChecksum(b.copyOfRange(0, 20)))
    val segment = b.copyOfRange(20, b.size)
    val pseudo = b.copyOfRange(12, 20) + byteArrayOf(0, b[9], (segment.size ushr 8).toByte(), segment.size.toByte())
    check(validChecksum(pseudo + segment)) { "transport checksum failed: size=${segment.size}, udp=${word(b, 26)}" }
    if (b[9].toInt() == 17) check(word(b, 26) != 0 && word(b, 24) == segment.size)
}
internal fun ipv6Packet(protocol: Int, dataSize: Int = 0, sequence: Int = -1, flags: Int = 2): ByteArray {
    val header = if (protocol == 6) 20 else 8
    return ByteArray(40 + header + dataSize).also { b ->
        b[0] = 0x60; setWord(b, 4, b.size - 40); b[6] = protocol.toByte(); b[7] = 37
        InetAddress.getByName("fd00:7434:78::2").address.copyInto(b, 8)
        InetAddress.getByName("2606:4700:4700::1111").address.copyInto(b, 24)
        setWord(b, 40, 53000); setWord(b, 42, 443)
        if (protocol == 6) {
            setNumber(b, 44, sequence); b[52] = 0x50; b[53] = flags.toByte()
        } else setWord(b, 44, b.size - 40)
        for (i in 40 + header until b.size) b[i] = (i * 17).toByte()
        val pseudo = b.copyOfRange(8, 40) + ByteArray(8).also {
            setNumber(it, 0, b.size - 40); it[7] = protocol.toByte()
        } + b.copyOfRange(40, b.size)
        val c = internetChecksum(pseudo, 0, pseudo.size)
        setWord(b, if (protocol == 6) 56 else 46, if (c == 0 && protocol == 17) 65535 else c)
    }
}

internal fun checkIpv6Refusal(original: ByteArray, reply: ByteArray) {
    val tcp = original[6].toInt() == 6
    check(reply.size == if (tcp) 60 else 48 + minOf(original.size, 1232))
    check(reply[0].toInt() == 0x60 && word(reply, 4) == reply.size - 40)
    check(reply[6].toInt() == if (tcp) 6 else 58)
    check(reply[7].toInt() == 64 && reply.sliceArray(1..3).all { it == 0.toByte() })
    check(reply.copyOfRange(8, 24).contentEquals(original.copyOfRange(24, 40)))
    check(reply.copyOfRange(24, 40).contentEquals(original.copyOfRange(8, 24)))
    val pseudo = reply.copyOfRange(8, 40) + ByteArray(8).also {
        setNumber(it, 0, reply.size - 40); it[7] = reply[6]
    } + reply.copyOfRange(40, reply.size)
    check(validChecksum(pseudo))
    if (tcp) {
        check(word(reply, 40) == word(original, 42) && word(reply, 42) == word(original, 40))
        check(number(reply, 44) == 0 && number(reply, 48) == number(original, 44) + 1)
        check(reply[52].toInt() == 0x50 && reply[53].toInt() == 0x14)
        check(word(reply, 54) == 0 && word(reply, 58) == 0)
    } else {
        check(reply[40].toInt() == 1 && reply[41].toInt() == 4 && number(reply, 44) == 0)
        check(reply.copyOfRange(48, reply.size).contentEquals(original.copyOf(minOf(original.size, 1232))))
    }
}

internal fun malformedIpv6Packets(): List<ByteArray> {
    val syn = ipv6Packet(6)
    val udp = ipv6Packet(17)
    return (1 until 60).map { syn.copyOf(it) } + (40 until 60).map { n ->
        syn.copyOf(n).also { setWord(it, 4, n - 40) }
    } + listOf(
        syn.copyOf().also { setWord(it, 4, 65535) },
        syn.copyOf().also { it[52] = 0x40 },
        syn.copyOf().also { it[52] = 0x60 },
        ipv6Packet(6, flags = 0x12), ipv6Packet(6, flags = 0x10),
        udp.copyOf(47).also { setWord(it, 4, 7) },
        udp.copyOf().also { setWord(it, 44, 7) },
        udp.copyOf().also { setWord(it, 44, 9) }
    ) + listOf(0, 43, 44, 58, 60).map { protocol -> syn.copyOf().also { it[6] = protocol.toByte() } }
}

private class Endpoint : TunPacketEngine.Listener {
    val output = mutableListOf<ByteArray>()
    val delivered = mutableListOf<ByteArray>()
    var flowId = 0L
    var udpCalls = 0
    var closed = 0
    var ackBeforeDelivery = false
    val deliveryAcks = mutableListOf<Int>()
    val halfCloseAcks = mutableListOf<Int>()
    override fun writePacket(packet: ByteArray) { output.add(packet) }
    override fun openTcp(flowId: Long, destinationAddress: String, destinationPort: Int) { this.flowId = flowId }
    override fun tcpData(flowId: Long, data: ByteArray) {
        ackBeforeDelivery = output.last()[33].toInt() == 0x10 && number(output.last(), 28) == 101 + data.size
        delivered.add(data)
        deliveryAcks.add(number(output.last(), 28))
    }
    override fun tcpHalfClosed(flowId: Long) { halfCloseAcks.add(number(output.last(), 28)) }
    override fun closeTcp(flowId: Long) { closed++ }
    override fun udpPacket(flowId: Long, destinationAddress: String, destinationPort: Int, data: ByteArray) { udpCalls++ }
    override fun closeUdp(flowId: Long) = Unit
}

private class PacketFixture(scale: Int? = null, initial: Int = 100) : AutoCloseable {
    val endpoint = Endpoint()
    val engine = TunPacketEngine(endpoint)
    val syn: ByteArray
    var server: Int
    var client = initial + 1
    init {
        engine.process(if (scale == null) packet(443, byteArrayOf(), true, initial, 0, 2) else scaledSyn(scale, initial))
        syn = endpoint.output.single()
        server = number(syn, 24) + 1
        send()
        endpoint.output.clear()
    }
    fun send(flags: Int = 0x10, data: ByteArray = byteArrayOf(), sequence: Int = client,
             acknowledgement: Int = server, window: Int = 65535) {
        engine.process(packet(443, data, true, sequence, acknowledgement, flags).also { setWord(it, 34, window) })
    }
    override fun close() { engine.close() }
}

private fun readHeader(socket: Socket): String {
    val bytes = ByteArrayOutputStream()
    while (!bytes.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
        val n = socket.getInputStream().read(); check(n >= 0); bytes.write(n)
        check(bytes.size() <= 32 * 1024)
    }
    return bytes.toString("ISO-8859-1")
}

/** Actual engine + production selector + real loopback channels, not a translated bridge. */
private class NioEndpoint(private val proxyPort: Int, private val configureTcp: (Socket) -> Unit = {}) : TunPacketEngine.Listener, AutoCloseable {
    val packets = ConcurrentHashMap<Int, LinkedBlockingQueue<ByteArray>>()
    val bridges = ConcurrentHashMap<Long, TransparentProxyBridge>()
    val callbackThreads = ConcurrentHashMap.newKeySet<String>()
    val error = AtomicReference<Throwable>()
    val resets = AtomicInteger()
    val protected = AtomicInteger()
    val relayInterests = LinkedBlockingQueue<Int>()
    val udpReplies = LinkedBlockingQueue<ByteArray>()
    val engine = TunPacketEngine(this)
    val loop = VpnNioEventLoop(
        protectDatagram = { check(!it.isConnected); protected.incrementAndGet(); true },
        udpResponse = { id, bytes -> engine.sendUdpResponse(id, bytes); Unit },
        maintenance = { engine.tick() },
        fatalError = { error.compareAndSet(null, it); Unit }
    )

    override fun writePacket(packet: ByteArray) {
        if (packet[9].toInt() == 17) { udpReplies.add(packet); return }
        checkPacket(packet)
        if (packet[33].toInt() and 4 != 0) resets.incrementAndGet()
        packets.computeIfAbsent(word(packet, 22)) { LinkedBlockingQueue() }.add(packet)
    }
    override fun openTcp(flowId: Long, destinationAddress: String, destinationPort: Int) {
        val bridge = TransparentProxyBridge(proxyPort, destinationAddress, destinationPort, {
            check(!it.isConnected); configureTcp(it); protected.incrementAndGet(); true
        }, object : TransparentProxyBridge.Callbacks {
            override fun connected() {
                callbackThreads.add(Thread.currentThread().name)
                loop.selector.keys().firstOrNull { it.attachment() === bridges[flowId] }
                    ?.let { relayInterests.add(it.interestOps()) }
            }
            override fun serverData(data: ByteArray) { check(engine.sendTcpData(flowId, data)) }
            override fun serverEof() { engine.finishTcp(flowId) }
            override fun failed() { engine.failTcp(flowId) }
            override fun readAllowance() = engine.tcpReadAllowance(flowId)
            override fun clientBytesWritten(count: Int) { engine.tcpBytesWritten(flowId, count) }
        }, loop, engine.fakeDns::resolve)
        bridges[flowId] = bridge; bridge.start()
    }
    override fun tcpData(flowId: Long, data: ByteArray) { check(bridges.getValue(flowId).clientData(data)) }
    override fun tcpHalfClosed(flowId: Long) { bridges[flowId]?.clientHalfClose() }
    override fun closeTcp(flowId: Long) { bridges.remove(flowId)?.close() }
    override fun tcpWindowChanged(flowId: Long) { bridges[flowId]?.windowChanged() }
    override fun udpPacket(flowId: Long, destinationAddress: String, destinationPort: Int, data: ByteArray) {
        loop.udpPacket(flowId, destinationAddress, destinationPort, data)
    }
    override fun closeUdp(flowId: Long) { loop.closeUdp(flowId) }
    fun next(port: Int, timeout: Long = 5): ByteArray =
        checkNotNull(packets.computeIfAbsent(port) { LinkedBlockingQueue() }.poll(timeout, TimeUnit.SECONDS)) { "No packet for $port" }

    inner class Client(val port: Int, val dstPort: Int, val address: String = "8.8.8.8") {
        var sequence = 101
        var acknowledgement = 0
        var window = 65535
        init {
            send(2, byteArrayOf(), 100)
            val syn = next(port)
            check(syn[33].toInt() and 255 == 0x12 && word(syn, 34) == 65535)
            check((syn[32].toInt() and 255) ushr 4 == 6 && word(syn, 42) == 1400)
            acknowledgement = number(syn, 24) + 1
            send(0x10)
        }
        fun send(flags: Int, data: ByteArray = byteArrayOf(), seq: Int = sequence) {
            val bytes = packet(dstPort, data, true, seq, acknowledgement, flags)
            setWord(bytes, 20, port); setWord(bytes, 34, window)
            address.split('.').map { it.toInt().toByte() }.toByteArray().copyInto(bytes, 16)
            engine.process(bytes)
        }
        fun data(bytes: ByteArray) { send(0x18, bytes); sequence += bytes.size }
        fun fin() { send(0x11); sequence++ }
        fun readToFin(): ByteArray {
            val body = ByteArrayOutputStream()
            while (true) {
                val bytes = next(port)
                check(bytes[33].toInt() and 4 == 0) { "Unexpected RST" }
                val header = (bytes[32].toInt() ushr 4 and 15) * 4
                val size = bytes.size - 20 - header
                val fin = bytes[33].toInt() and 1 != 0
                if (size > 0) {
                    check(number(bytes, 24) == acknowledgement)
                    body.write(bytes, 20 + header, size); acknowledgement += size
                }
                if (fin) {
                    check(number(bytes, 24) == acknowledgement)
                    check(bytes[33].toInt() and 0x11 == 0x11 && word(bytes, 34) == 65535)
                    acknowledgement++
                }
                if (size > 0 || fin) send(0x10)
                if (fin) return body.toByteArray()
            }
        }
    }

    override fun close() {
        engine.close(); loop.close()
        check(loop.awaitTermination(3, TimeUnit.SECONDS)) { "Selector did not stop" }
        error.get()?.let { throw it }
    }
}

/** Test transport only: JSSE's real SSLSocket reads/writes production TUN TCP packets.
 * No TLS records are synthesized, decrypted or rewritten by this adapter. */
private class PacketSocket(private val endpoint: NioEndpoint, private val client: NioEndpoint.Client) : Socket() {
    private var finished = false
    private val input = object : InputStream() {
        private var pending = byteArrayOf()
        private var offset = 0
        private var eof = false
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
        }
        override fun read(bytes: ByteArray, start: Int, length: Int): Int {
            if (length == 0) return 0
            while (offset == pending.size && !eof) {
                val packet = endpoint.next(client.port)
                synchronized(client) {
                    val flags = packet[33].toInt() and 255
                    check(flags and 4 == 0) { "RST during real TLS exchange" }
                    val header = (packet[32].toInt() ushr 4 and 15) * 4
                    pending = packet.copyOfRange(20 + header, packet.size); offset = 0
                    // Includes pure ACKs: they must not consume sequence space.
                    check(number(packet, 24) == client.acknowledgement) { "Invalid TLS stream sequence" }
                    client.acknowledgement += pending.size
                    if (flags and 1 != 0) { client.acknowledgement++; eof = true }
                    if (pending.isNotEmpty() || eof) client.send(0x10)
                }
            }
            if (offset == pending.size) return -1
            val count = minOf(length, pending.size - offset)
            pending.copyInto(bytes, start, offset, offset + count); offset += count
            return count
        }
    }
    private val output = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))
        override fun write(bytes: ByteArray, start: Int, length: Int) {
            synchronized(client) {
                check(!finished)
                var offset = start
                while (offset < start + length) {
                    val end = minOf(offset + 1400, start + length)
                    client.data(bytes.copyOfRange(offset, end)); offset = end
                }
            }
        }
    }
    override fun getInputStream(): InputStream = input
    override fun getOutputStream(): OutputStream = output
    override fun isConnected() = true
    override fun isBound() = true
    override fun isClosed() = finished
    override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()
    override fun getPort() = client.dstPort
    override fun close() { synchronized(client) { if (!finished) { client.fin(); finished = true } } }
}

private fun realTlsThroughTun() {
    val ca = TestCertificates.ca
    val leaf = TestCertificates.leaf("localhost")
    val password = "vpn-fixture".toCharArray()
    val keys = KeyStore.getInstance("JKS").apply {
        load(null, null)
        setKeyEntry("server", leaf.pair.private, password, arrayOf(leaf.certificate, ca.certificate))
    }
    val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
    val serverContext = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
    val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null); setCertificateEntry("fixture", ca.certificate)
    }
    val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
    val clientContext = SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }
    val previous = SSLContext.getDefault()
    SSLContext.setDefault(clientContext) // LocalProxy still performs normal CA/hostname verification.
    try {
        (serverContext.serverSocketFactory.createServerSocket(0, 8, InetAddress.getLoopbackAddress()) as SSLServerSocket).use { upstream ->
            upstream.soTimeout = 8000
            val failure = AtomicReference<Throwable>()
            val proxy = LocalProxy(object : LocalProxy.Listener {
                override fun changed() = Unit
                override fun waiting(request: InterceptedRequest) { request.continueOriginal() }
            })
            proxy.start()
            proxy.setTlsInspection(true, ca)
            val unboundUpstreams = AtomicInteger()
            proxy.setSocketProtector { socket ->
                check(socket.channel == null)
                val simulatedAndroidProtect: (Socket) -> Boolean = { it.isBound }
                if (!socket.isBound) {
                    unboundUpstreams.incrementAndGet()
                    check(!simulatedAndroidProtect(socket)) // Android rejects protect(Socket) before a descriptor exists.
                    socket.bind(java.net.InetSocketAddress(0)) // Match the service's bind-before-protect override.
                }
                simulatedAndroidProtect(socket)
            }
            try {
                for ((index, method) in listOf("GET", "POST").withIndex()) {
                    val requestBody = if (method == "POST") "posted through TUN\u00ff\r\n" else ""
                    val responseBody = "$method response\u0000\r\n" + "tls-body-".repeat(2000)
                    val received = AtomicReference<String>()
                    val peer = Thread {
                        try { upstream.accept().use { socket ->
                            socket.soTimeout = 5000
                            val header = readHeader(socket)
                            check(header.startsWith("$method /vpn-$index HTTP/1.1\r\n"))
                            val length = header.lineSequence().firstOrNull { it.startsWith("Content-Length:", true) }
                                ?.substringAfter(':')?.trim()?.toInt() ?: 0
                            val body = socket.getInputStream().readNBytes(length).toString(Charsets.ISO_8859_1)
                            check(body == requestBody); received.set(body)
                            socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: ${responseBody.length}\r\nConnection: close\r\n\r\n" +
                                responseBody).toByteArray(Charsets.ISO_8859_1))
                        } } catch (error: Throwable) { failure.set(error) }
                    }.apply { isDaemon = true; start() }
                    NioEndpoint(proxy.port, { it.sendBufferSize = 1024 }).use { endpoint ->
                        val answer = checkNotNull(endpoint.engine.fakeDns.answer(dns("localhost", 1)))
                        // An ephemeral port keeps this fixture runnable without privileged-port access.
                        val client = endpoint.Client(48000 + index, upstream.localPort, ip(answer, answer.size - 4))
                        PacketSocket(endpoint, client).use { transport ->
                            (clientContext.socketFactory.createSocket(transport, "localhost", upstream.localPort, true) as SSLSocket).use { tls ->
                                tls.sslParameters = tls.sslParameters.apply {
                                    endpointIdentificationAlgorithm = "HTTPS"
                                    applicationProtocols = arrayOf("http/1.1")
                                }
                                // No additional client bytes can wake the bridge while JSSE waits here.
                                tls.startHandshake()
                                check(endpoint.callbackThreads == setOf("t4xsuite-vpn-nio"))
                                val request = "$method /vpn-$index HTTP/1.1\r\nHost: localhost:${upstream.localPort}\r\nContent-Length: ${requestBody.length}\r\nConnection: close\r\n\r\n$requestBody"
                                tls.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
                                val header = try { readHeader(tls) } catch (error: Throwable) {
                                    failure.get()?.let { error.addSuppressed(it) }
                                    throw AssertionError("TLS response missing for $method; history=${proxy.history().map { "${it.method}:${it.state}:${it.status}" }}", error)
                                }
                                check(header.startsWith("HTTP/1.1 200 OK\r\n"))
                                check(tls.getInputStream().readNBytes(responseBody.length).toString(Charsets.ISO_8859_1) == responseBody)
                                check(tls.getInputStream().read() == -1)
                            }
                        }
                        check(endpoint.resets.get() == 0)
                    }
                    peer.join(6000); check(!peer.isAlive); failure.get()?.let { throw it }
                    check(received.get() == requestBody)
                    val row = proxy.history().first { it.method == method }
                    check(row.state == ExchangeState.FORWARDED && row.status == 200)
                    check(row.request.endsWith("\r\n\r\n$requestBody") && row.responseBody.toString(Charsets.ISO_8859_1) == responseBody)
                    check(proxy.history().none { it.method == "CONNECT" })
                }
                check(unboundUpstreams.get() == 2)
            } finally { proxy.stop() }
        }
    } finally { SSLContext.setDefault(previous) }
}

fun runVpnCaptureTests() {
    var passed = 0
    fun test(name: String, block: () -> Unit) { block(); passed++; println("PASS $name") }
    test("Kotlin IPv6 stateless SYN and UDP refusals validate headers, checksums and 1280-byte quote cap") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        for (packet in listOf(ipv6Packet(6), ipv6Packet(6, sequence = 123), ipv6Packet(17),
            ipv6Packet(17, 1), ipv6Packet(17, 1452))) {
            engine.process(packet)
            checkIpv6Refusal(packet, endpoint.output.removeAt(0))
        }
        malformedIpv6Packets().forEach { engine.process(it) }
        engine.process(byteArrayOf())
        engine.process(ipv6Packet(6), -1)
        engine.process(ipv6Packet(6), 61)
        engine.tick()
        check(endpoint.output.isEmpty() && endpoint.flowId == 0L && endpoint.udpCalls == 0)
        engine.close(); engine.process(ipv6Packet(6)); check(endpoint.output.isEmpty())
    }
    test("Post-EOF write/shutdown IOException and late errors preserve response and FIN without RST") {
        // Real socket EOF first; close the selector's channel to deterministically force the late IOException.
        for (halfClose in listOf(false, true)) ServerSocket(0).use { server ->
            val failure = AtomicReference<Throwable>()
            val peer = Thread {
                try { server.accept().use {
                    it.soTimeout = 4000; readHeader(it)
                    it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                } } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(server.localPort).use { endpoint ->
                val client = endpoint.Client(49000, 80)
                client.data("GET / HTTP/1.1\r\nHost: eof.test\r\n\r\n".toByteArray())
                check(String(client.readToFin()).endsWith("\r\n\r\nOK"))
                val done = CountDownLatch(1)
                check(endpoint.loop.execute {
                    try {
                        val bridge = endpoint.bridges.values.single()
                        val channelField = bridge.javaClass.getDeclaredField("channel").apply { isAccessible = true }
                        (channelField.get(bridge) as java.nio.channels.SocketChannel).close()
                        if (halfClose) bridge.clientHalfClose() else client.data(ByteArray(4096) { 21 })
                        bridge.javaClass.getDeclaredMethod("pump").apply { isAccessible = true }.invoke(bridge)
                        val buffered = bridge.javaClass.getDeclaredField("bufferedBytes").apply { isAccessible = true }
                        check(buffered.getInt(bridge) == 0)
                        bridge.error(java.net.SocketException("Broken pipe / ECONNRESET secret.eof.test"))
                    } catch (error: Throwable) { failure.compareAndSet(null, error) }
                    finally { done.countDown() }
                })
                check(done.await(4, TimeUnit.SECONDS)); failure.get()?.let { throw it }
                check(endpoint.resets.get() == 0)
            }
            peer.join(5000); check(!peer.isAlive); failure.get()?.let { throw it }
        }
        PacketFixture().use { f ->
            f.send(window = 0)
            val response = ByteArray(5000) { it.toByte() }
            check(f.engine.sendTcpData(f.endpoint.flowId, response))
            f.engine.finishTcp(f.endpoint.flowId)
            f.engine.failTcp(f.endpoint.flowId) // Even a rejected post-EOF bridge enqueue cannot erase pending bytes.
            check(f.endpoint.output.isEmpty())
            f.send(window = 65535)
            check(f.endpoint.output.flatMap { it.drop(40) }.toByteArray().contentEquals(response))
            check(f.endpoint.output.count { it[33].toInt() and 1 != 0 } == 1)
            val emitted = f.endpoint.output.map { it.clone() }
            f.engine.failTcp(f.endpoint.flowId)
            check(f.endpoint.output.size == emitted.size && emitted.indices.all { emitted[it].contentEquals(f.endpoint.output[it]) })
            check(f.endpoint.output.none { it[33].toInt() and 4 != 0 })
        }
    }
    test("RFC 7323 client-negotiated windows scale with exact options and legacy SYN compatibility") {
        val opening = Endpoint()
        TunPacketEngine(opening).also { engine ->
            engine.process(scaledSyn(7).also { setWord(it, 34, 512) })
            check(engine.tcpReadAllowance(opening.flowId) == 511) // SYN's incoming window is unscaled too.
            engine.close()
        }
        PacketFixture().use { f ->
            check(f.syn.size == 44 && f.syn[32].toInt() == 0x60 && word(f.syn, 34) == 65535)
            check(f.syn.copyOfRange(40, 44).contentEquals(byteArrayOf(2, 4, 5, 120)))
            check(f.engine.tcpReadAllowance(f.endpoint.flowId) == 65535)
        }
        for (scale in listOf(7, 255)) PacketFixture(scale).use { f ->
            checkPacket(f.syn)
            check(f.syn.size == 48 && f.syn[32].toInt() == 0x70 && word(f.syn, 34) == 65535)
            check(f.syn.copyOfRange(40, 48).contentEquals(byteArrayOf(2, 4, 5, 120, 1, 3, 3, 2)))
            f.send(window = 1024)
            val expectedWindow = if (scale == 7) 131072 else 2 * 1024 * 1024
            check(f.engine.tcpReadAllowance(f.endpoint.flowId) == minOf(expectedWindow, 256 * 1024))
            val response = ByteArray(100_000) { (it % 251).toByte() }
            check(f.engine.sendTcpData(f.endpoint.flowId, response))
            check(f.endpoint.output.sumOf { it.size - 40 } == response.size) // >65535 outstanding before any ACK.
            check(f.endpoint.output.flatMap { it.drop(40) }.toByteArray().contentEquals(response))
            check(f.endpoint.output.all { word(it, 34) == 65535 })
            f.endpoint.output.forEach(::checkPacket)
            f.send(0x18, ByteArray(1400), window = 1024)
            check(word(f.endpoint.output.last(), 34) == (256 * 1024 - 1400) / 4)
            f.engine.tcpBytesWritten(f.endpoint.flowId, 1400)
            check(word(f.endpoint.output.last(), 34) == 65535)
        }
        PacketFixture(7).use { f ->
            var left = 256 * 1024 - 3
            while (left > 0) {
                val count = minOf(left, 1400)
                f.send(0x18, ByteArray(count)); f.client += count; left -= count
            }
            check(word(f.endpoint.output.last(), 34) == 0) // Never over-advertise a sub-scale remainder.
            val before = f.endpoint.output.size
            f.engine.tcpBytesWritten(f.endpoint.flowId, 1)
            check(f.endpoint.output.size == before)
            f.engine.tcpBytesWritten(f.endpoint.flowId, 1396)
            check(f.endpoint.output.size == before + 1 && word(f.endpoint.output.last(), 34) == 350)
        }
    }
    test("Partial overlap and OOO TLS ClientHello drain exactly once with cumulative ACK before every enqueue") {
        for (initial in listOf(100, Int.MAX_VALUE - 500)) PacketFixture(initial = initial).use { f ->
            val prefix = hello("ooo.test")
            // Add a valid TLS padding extension to make this a >1600-byte, multi-segment ClientHello.
            val padding = ByteArray(2200)
            val bytes = prefix + byteArrayOf(0, 21, (padding.size ushr 8).toByte(), padding.size.toByte()) + padding
            setWord(bytes, 3, bytes.size - 5)
            bytes[6] = ((bytes.size - 9) ushr 16).toByte(); setWord(bytes, 7, bytes.size - 9)
            setWord(bytes, 50, word(prefix, 50) + padding.size + 4)
            check(dev.t4xsuite.proxy.ClientHelloSni.inspect(bytes).hostname == "ooo.test")
            val start = f.client
            f.send(0x18, bytes.copyOfRange(1000, bytes.size), sequence = start + 1000)
            check(f.endpoint.delivered.isEmpty() && number(f.endpoint.output.last(), 28) == start)
            f.send(0x18, bytes.copyOfRange(0, 700))
            check(number(f.endpoint.output.last(), 28) == start + 700)
            f.send(0x19, bytes.copyOfRange(500, bytes.size), sequence = start + 500)
            check(f.endpoint.delivered.flatMap { it.toList() }.toByteArray().contentEquals(bytes))
            check(f.endpoint.deliveryAcks == listOf(start + 700, start + bytes.size + 1))
            check(f.endpoint.halfCloseAcks == listOf(start + bytes.size + 1))
            val count = f.endpoint.delivered.size
            f.send(0x19, bytes.copyOfRange(500, bytes.size), sequence = start + 500)
            check(f.endpoint.delivered.size == count)
            f.endpoint.output.forEach(::checkPacket)
        }
        PacketFixture().use { f ->
            val bytes = ByteArray(2100) { it.toByte() }
            f.send(0x19, bytes.copyOfRange(1400, 2100), sequence = f.client + 1400)
            f.send(0x18, bytes.copyOfRange(700, 1600), sequence = f.client + 700)
            f.send(0x18, bytes.copyOfRange(0, 1000))
            check(f.endpoint.delivered.flatMap { it.toList() }.toByteArray().contentEquals(bytes))
            check(f.endpoint.deliveryAcks.all { it == f.client + 2101 })
            check(f.endpoint.halfCloseAcks.single() == f.client + 2101)
        }
        PacketFixture().use { f ->
            f.send(0x18, byteArrayOf(1, 2, 3)); f.client += 3
            f.send(0x11, byteArrayOf(1, 2, 3), sequence = f.client - 3)
            check(f.endpoint.delivered.size == 1 && f.endpoint.halfCloseAcks.single() == f.client + 1)
        }
    }
    test("OOO segment and byte caps bound copied data and reset clears the flow") {
        for (size in listOf(1, 2048, 4096)) PacketFixture().use { f ->
            repeat(17) { i -> f.send(0x18, ByteArray(size) { i.toByte() }, sequence = f.client + 1 + i * size) }
            f.send(0x18, byteArrayOf(99))
            val retained = minOf(16, 32 * 1024 / size)
            check(f.endpoint.delivered.sumOf { it.size } == 1 + retained * size)
            check(number(f.endpoint.output.last(), 28) == f.client + 1 + retained * size)
            f.engine.failTcp(f.endpoint.flowId)
            check(f.endpoint.closed == 1 && f.endpoint.output.last()[33].toInt() == 0x14)
            f.engine.process(packet(443, byteArrayOf(), true, 100, 0, 2))
            f.server = number(f.endpoint.output.last(), 24) + 1
            f.endpoint.delivered.clear(); f.send(0x18, byteArrayOf(42))
            check(f.endpoint.delivered.single().contentEquals(byteArrayOf(42)))
        }
        PacketFixture().use { f ->
            var left = 256 * 1024 - 500
            while (left > 0) {
                val count = minOf(left, 1400)
                f.send(0x18, ByteArray(count)); f.client += count; left -= count
            }
            f.send(0x18, ByteArray(600), sequence = f.client + 1) // Fits OOO caps, not the combined receive budget.
            f.send(0x18, byteArrayOf(1))
            check(number(f.endpoint.output.last(), 28) == f.client + 1)
            check(f.endpoint.delivered.sumOf { it.size } == 256 * 1024 - 499)
        }
    }
    test("Three duplicate ACKs fast retransmit oldest outstanding data and advancing ACK resets count") {
        PacketFixture(7).use { f ->
            val bytes = ByteArray(3000) { it.toByte() }
            check(f.engine.sendTcpData(f.endpoint.flowId, bytes))
            val first = f.endpoint.output.first()
            f.endpoint.output.clear()
            repeat(2) { f.send() }
            check(f.endpoint.output.isEmpty())
            f.send()
            val retry = f.endpoint.output.single()
            check(number(retry, 24) == number(first, 24) && retry.copyOfRange(40, retry.size).contentEquals(first.copyOfRange(40, first.size)))
            checkPacket(retry)
            f.endpoint.output.clear()
            f.server += 1400; f.send()
            repeat(2) { f.send() }
            check(f.endpoint.output.isEmpty())
            f.send()
            check(number(f.endpoint.output.single(), 24) == f.server)
            f.endpoint.output.clear()
            f.send(window = 0); repeat(3) { f.send(window = 1) }
            check(f.endpoint.output.isEmpty()) // Window-changing ACKs are not duplicate loss signals.
        }
    }
    test("Zero-window probes never consume retries and a pure ACK with old sequence reopens delivery") {
        PacketFixture().use { f ->
            f.send(window = 0)
            check(f.engine.sendTcpData(f.endpoint.flowId, byteArrayOf(1, 2, 3)))
            f.engine.finishTcp(f.endpoint.flowId)
            val at = System.nanoTime() / 1_000_000L
            repeat(8) { i ->
                f.engine.tick(at + (i + 1) * 1001L)
                val probe = f.endpoint.output.last()
                check(probe.size == 40 && probe[33].toInt() == 0x10 && number(probe, 24) == f.server - 1)
                checkPacket(probe)
            }
            check(f.endpoint.output.size == 8 && f.endpoint.closed == 0)
            f.endpoint.output.clear()
            f.send(sequence = f.client - 1, window = 65535)
            check(f.endpoint.output.sumOf { it.size - 40 } == 3)
            check(f.endpoint.output.last()[33].toInt() == 0x11)
        }
        PacketFixture().use { f ->
            check(f.engine.sendTcpData(f.endpoint.flowId, byteArrayOf(9)))
            f.send(window = 0); f.endpoint.output.clear()
            val at = System.nanoTime() / 1_000_000L
            repeat(8) { f.engine.tick(at + (it + 1) * 1001L) }
            check(f.endpoint.output.size == 8 && f.endpoint.output.none { it[33].toInt() and 4 != 0 })
            f.send(window = 65535)
            f.engine.tick(at + 9009)
            check(f.endpoint.output.last().copyOfRange(40, 41).contentEquals(byteArrayOf(9)))
        }
    }
    test("FIN_WAIT starts at emitted FIN not EOF and a closing tuple accepts a fresh SYN") {
        PacketFixture().use { f ->
            f.send(window = 0)
            val response = ByteArray(6000) { it.toByte() }
            check(f.engine.sendTcpData(f.endpoint.flowId, response))
            val at = System.nanoTime() / 1_000_000L
            f.engine.finishTcp(f.endpoint.flowId, at)
            f.engine.tick(at + 11_000)
            check(f.endpoint.closed == 0 && f.engine.tcpReadAllowance(f.endpoint.flowId) == 0)
            f.endpoint.output.clear()
            f.send(window = 65535)
            check(f.endpoint.output.sumOf { it.size - 40 } == response.size && f.endpoint.output.last()[33].toInt() == 0x11)
            val oldId = f.endpoint.flowId
            f.engine.process(packet(443, byteArrayOf(), true, 9000, 0, 2))
            check(f.endpoint.closed == 1 && f.endpoint.flowId != oldId)
            check(f.endpoint.output.last()[33].toInt() == 0x12 && number(f.endpoint.output.last(), 28) == 9001)
            f.engine.failTcp(oldId)
            check(f.endpoint.output.last()[33].toInt() == 0x12)
        }
        PacketFixture().use { f ->
            val at = System.nanoTime() / 1_000_000L
            f.engine.finishTcp(f.endpoint.flowId, at)
            f.engine.tick(at + 9999); check(f.endpoint.closed == 0)
            f.engine.tick(at + 10000); check(f.endpoint.closed == 1)
        }
        PacketFixture().use { f ->
            f.send(0x11, window = 0) // Both directions close, but response/FIN are still window-blocked.
            check(f.engine.sendTcpData(f.endpoint.flowId, byteArrayOf(1, 2, 3)))
            f.engine.finishTcp(f.endpoint.flowId)
            check(f.endpoint.output.none { it[33].toInt() and 1 != 0 })
            val oldId = f.endpoint.flowId
            f.engine.process(packet(443, byteArrayOf(), true, 9000, 0, 2))
            check(f.endpoint.flowId != oldId && f.endpoint.closed == 1)
            check(f.endpoint.output.last()[33].toInt() == 0x12)
            check(f.endpoint.output.none { it[33].toInt() and 4 != 0 })
        }
    }
    test("Failure diagnostics contain only safe metadata and EOF errors never call failed") {
        val loop = VpnNioEventLoop()
        try {
            val details = mutableListOf<String>()
            var failures = 0
            fun bridge() = TransparentProxyBridge(1, "secret.address.test", 443, { true }, object : TransparentProxyBridge.Callbacks {
                override fun connected() = Unit
                override fun serverData(data: ByteArray) = Unit
                override fun serverEof() = Unit
                override fun failed() { failures++ }
            }, loop, { null }, { details.add(it) })
            val abort = bridge()
            abort.error(IOException("secret.address.test 192.0.2.1 https://secret/ Authorization: private body"))
            check(failures == 1 && details.single() == "phase=CLASSIFYING destinationPort=443 connected=false inputFinished=false exception=IOException")
            val timeout = bridge()
            timeout.javaClass.getDeclaredField("connected").apply { isAccessible = true }.setBoolean(timeout, false)
            // A non-null channel avoids classification and deterministically exercises the timeout branch.
            val channel = java.nio.channels.SocketChannel.open()
            timeout.javaClass.getDeclaredField("channel").apply { isAccessible = true }.set(timeout, channel)
            timeout.tick(Long.MAX_VALUE)
            check(failures == 2 && details.last().endsWith("exception=SocketTimeoutException") && !channel.isOpen)
            val eof = bridge()
            eof.javaClass.getDeclaredField("inputFinished").apply { isAccessible = true }.setBoolean(eof, true)
            eof.error(java.net.SocketException("ECONNRESET secret"))
            check(failures == 2 && details.size == 2)
        } finally { loop.close(); check(loop.awaitTermination(3, TimeUnit.SECONDS)) }
    }
    test("CONNECT diagnostics distinguish rejection status, clean EOF, and socket IO without traffic data") {
        val sensitive = listOf("sensitive.example", "192.0.2.77", "https://sensitive.example/")
        fun assertSafe(detail: String) {
            sensitive.forEach { check(it !in detail) { "Sensitive CONNECT data leaked: $detail" } }
        }
        fun bridgeDiagnostic(port: Int): String {
            val loop = VpnNioEventLoop()
            val details = LinkedBlockingQueue<String>()
            val failed = CountDownLatch(1)
            val bridge = TransparentProxyBridge(port, "192.0.2.77", 443, { true }, object : TransparentProxyBridge.Callbacks {
                override fun connected() = Unit
                override fun serverData(data: ByteArray) = Unit
                override fun serverEof() = error("CONNECT response EOF must fail, not report tunnel EOF")
                override fun failed() { failed.countDown() }
            }, loop, { null }, { details.add(it) })
            try {
                bridge.start()
                check(bridge.clientData(hello("sensitive.example")))
                val detail = checkNotNull(details.poll(5, TimeUnit.SECONDS)) { "Missing CONNECT diagnostic" }
                check(failed.await(2, TimeUnit.SECONDS))
                return detail
            } finally {
                bridge.close()
                loop.close()
                check(loop.awaitTermination(3, TimeUnit.SECONDS))
            }
        }

        val proxy = LocalProxy(object : LocalProxy.Listener {
            override fun changed() = Unit
            override fun waiting(request: InterceptedRequest) = Unit
        })
        val rejectedUnbound = AtomicInteger()
        proxy.setSocketProtector { socket ->
            check(socket.channel == null && !socket.isBound && !socket.isConnected)
            rejectedUnbound.incrementAndGet()
            false
        }
        proxy.start()
        try {
            val detail = bridgeDiagnostic(proxy.port)
            check("status=502" in detail) { detail }
            assertSafe(detail)
            check(rejectedUnbound.get() == 1)
        } finally { proxy.stop() }

        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            val peerFailure = AtomicReference<Throwable>()
            val peer = Thread {
                try { server.accept().use { socket ->
                    socket.soTimeout = 4000
                    check(readHeader(socket).startsWith("CONNECT sensitive.example:443 HTTP/1.1\r\n"))
                    val body = "sensitive.example 192.0.2.77 https://sensitive.example/"
                    socket.getOutputStream().write(("HTTP/1.1 503 Service Unavailable\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
                        .toByteArray(Charsets.ISO_8859_1))
                } } catch (failure: Throwable) { peerFailure.set(failure) }
            }.apply { isDaemon = true; start() }
            val detail = bridgeDiagnostic(server.localPort)
            peer.join(5000)
            check(!peer.isAlive); peerFailure.get()?.let { throw it }
            check("status=503" in detail) { detail }
            assertSafe(detail)
        }

        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            val peerFailure = AtomicReference<Throwable>()
            val peer = Thread {
                try { server.accept().use { socket -> socket.soTimeout = 4000; readHeader(socket) } }
                catch (failure: Throwable) { peerFailure.set(failure) }
            }.apply { isDaemon = true; start() }
            val detail = bridgeDiagnostic(server.localPort)
            peer.join(5000)
            check(!peer.isAlive); peerFailure.get()?.let { throw it }
            check("outcome=upstream_eof" in detail) { detail }
            assertSafe(detail)
        }

        val loop = VpnNioEventLoop()
        val details = mutableListOf<String>()
        val bridge = TransparentProxyBridge(1, "192.0.2.77", 443, { true }, object : TransparentProxyBridge.Callbacks {
            override fun connected() = Unit
            override fun serverData(data: ByteArray) = Unit
            override fun serverEof() = Unit
            override fun failed() = Unit
        }, loop, { null }, { details.add(it) })
        try {
            val phase = bridge.javaClass.getDeclaredField("phase").apply { isAccessible = true }
            phase.set(bridge, phase.type.enumConstants.first { it.toString() == "CONNECT_RESPONSE" })
            bridge.javaClass.getDeclaredField("connected").apply { isAccessible = true }.setBoolean(bridge, true)
            bridge.error(IOException("sensitive.example 192.0.2.77 https://sensitive.example/"))
            val detail = details.single()
            check("exception=IOException" in detail && "outcome=socket_io" in detail) { detail }
            assertSafe(detail)
        } finally { loop.close(); check(loop.awaitTermination(3, TimeUnit.SECONDS)) }
    }
    test("Real SSLSocket handshake and HTTPS GET/POST through TUN, bridge and LocalProxy retain decrypted history") {
        realTlsThroughTun()
    }
    test("Fake-IP A/AAAA/HTTPS replies reverse tuples with valid IPv4 and UDP checksums") {
        val endpoint = Endpoint()
        val engine = TunPacketEngine(endpoint)
        var fakeIp = ""
        for (type in listOf(1, 28, 65)) {
            val query = dns("ExAmPle.test", type)
            engine.process(packet(53, query))
            val reply = endpoint.output.last()
            checkPacket(reply)
            check(ip(reply, 12) == "8.8.8.8" && ip(reply, 16) == "10.77.0.2")
            check(word(reply, 20) == 53 && word(reply, 22) == 53000)
            val body = reply.copyOfRange(28, reply.size)
            check(word(body, 0) == 0x1234 && word(body, 2) == 0x8580 && word(body, 4) == 1)
            check(word(body, 6) == if (type == 1) 1 else 0)
            check(word(body, 8) == 0 && word(body, 10) == 0)
            check(body.copyOfRange(12, query.size).contentEquals(query.copyOfRange(12, query.size)))
            if (type == 1) {
                val p = query.size
                check(word(body, p) == 0xc00c && word(body, p + 2) == 1 && word(body, p + 4) == 1)
                check(number(body, p + 6) == 60 && word(body, p + 10) == 4)
                fakeIp = ip(body, p + 12)
                check(engine.fakeDns.resolve(fakeIp) == "example.test")
            } else check(body.size == query.size)
        }
        engine.process(packet(53, dns("example.test", 1)))
        check(ip(endpoint.output.last(), endpoint.output.last().size - 4) == fakeIp)
        check(endpoint.udpCalls == 0 && engine.fakeDns.size == 1)
        engine.close()
        val count = endpoint.output.size
        engine.process(packet(53, dns("after.stop", 1)))
        check(endpoint.output.size == count)
    }
    test("EDNS0 OPT Additional records are ignored for Fake-IP A and AAAA") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        for (type in listOf(1, 28)) {
            val query = dns("brave-edns.test", type, edns = true)
            check(word(query, 10) == 1)
            engine.process(packet(53, query))
            val reply = endpoint.output.last()
            checkPacket(reply)
            val body = reply.copyOfRange(28, reply.size)
            check(word(body, 2) == 0x8580 && word(body, 4) == 1)
            check(word(body, 6) == if (type == 1) 1 else 0)
            check(word(body, 10) == 0) // OPT bytes are deliberately absent from the reply.
            check(body.copyOfRange(12, query.size - 11).contentEquals(query.copyOfRange(12, query.size - 11)))
        }
        check(engine.fakeDns.size == 1 && endpoint.udpCalls == 0)
        engine.close()
    }
    test("DoH canary receives NXDOMAIN without allocating a fake address") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        val query = dns("UsE-aPpLiCaTiOn-DnS.NeT", 1, edns = true)
        engine.process(packet(53, query))
        val reply = endpoint.output.single()
        checkPacket(reply)
        val body = reply.copyOfRange(28, reply.size)
        check(word(body, 2) == 0x8583 && word(body, 4) == 1)
        check(word(body, 6) == 0 && word(body, 8) == 0 && word(body, 10) == 0)
        check(body.copyOfRange(12, body.size).contentEquals(query.copyOfRange(12, query.size - 11)))
        check(engine.fakeDns.size == 0)
        engine.close()
    }
    test("Odd-length synthesized DNS payload uses RFC checksum padding") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        engine.process(packet(53, dns("a", 1)))
        val reply = endpoint.output.single()
        check(reply.size % 2 == 1)
        checkPacket(reply)
        engine.close()
    }
    test("Fake-IP allocation is deterministic, collision-safe and bounded without stale-IP reuse") {
        val map = FakeIpDns()
        val other = FakeIpDns()
        val allocated = HashSet<String>()
        repeat(4096) { i ->
            val domain = "host$i.test"
            val reply = checkNotNull(map.answer(dns(domain, 1)))
            val addr = ip(reply, reply.size - 4)
            val numeric = addr.split('.').fold(0L) { n, part -> (n shl 8) + part.toInt() }
            check(numeric in 0xc612000aL..0xc613fffeL && allocated.add(addr))
            check(map.resolve(addr) == domain)
            if (i == 0) check(reply.contentEquals(other.answer(dns(domain, 1))))
        }
        check(map.size == 4096)
        check(word(checkNotNull(map.answer(dns("overflow.test", 1))), 2) and 15 == 2)
        check(map.size == 4096 && allocated.all { map.resolve(it) != null })
        check(word(checkNotNull(map.answer(dns("host0.test", 1))), 6) == 1)
    }
    test("Malformed DNS never reaches external UDP forwarding") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        val query = dns("example.test", 1)
        for (n in 0 until query.size) engine.process(packet(53, query.copyOf(n)))
        engine.process(packet(53, query.copyOf().also { it[12] = 0xc0.toByte(); it[13] = 12 }))
        engine.process(packet(53, query.copyOf().also { it[5] = 2 }))
        check(endpoint.udpCalls == 0 && endpoint.output.isEmpty())
        engine.close()
    }
    test("UDP/443 returns RFC 792 ICMP port unreachable with valid checksums and original quote") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        val base = packet(443, byteArrayOf(9, 8, 7, 6, 5))
        val original = ByteArray(base.size + 4)
        base.copyInto(original, 0, 0, 20)
        original[0] = 0x46 // Exercise preservation of a 24-byte IPv4 header with options.
        byteArrayOf(1, 1, 1, 1).copyInto(original, 20)
        base.copyInto(original, 24, 20, base.size)
        setWord(original, 2, original.size)
        setInternetChecksum(original, 0, 24, 10)
        check((original[0].toInt() and 0xff) == 0x46 && word(original, 26) == 443)
        check(validChecksum(original.copyOfRange(0, 24)))

        engine.process(original)
        val reply = endpoint.output.single()
        val originalHeaderLength = 24
        val expectedLength = 20 + 8 + originalHeaderLength + 8
        check(reply.size == expectedLength && word(reply, 2) == expectedLength)
        check((reply[0].toInt() and 0xff) == 0x45 && reply[1].toInt() == 0)
        check((reply[8].toInt() and 0xff) == 64 && (reply[9].toInt() and 0xff) == 1)
        check(ip(reply, 12) == "8.8.8.8" && ip(reply, 16) == "10.77.0.2")
        check(validChecksum(reply.copyOfRange(0, 20)))
        check((reply[20].toInt() and 0xff) == 3 && (reply[21].toInt() and 0xff) == 3)
        check(reply.copyOfRange(24, 28).all { it.toInt() == 0 })
        check(validChecksum(reply.copyOfRange(20, reply.size)))
        check(reply.copyOfRange(28, reply.size).contentEquals(original.copyOfRange(0, originalHeaderLength + 8)))
        check(endpoint.udpCalls == 0) // No callback is made that could create a protected DatagramChannel.

        val fragmented = original.clone().also { setWord(it, 6, 0x2000); setInternetChecksum(it, 0, 24, 10) }
        engine.process(fragmented)
        check(endpoint.output.size == 1 && endpoint.udpCalls == 0)
        engine.close()
    }
    test("TCP ACK precedes delivery; duplicate ACK/data do not flood; closed flows get valid RST") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        fun tcp(seq: Int, ack: Int, flags: Int, payload: String = "") = packet(443, payload.toByteArray(), true, seq, ack, flags)
        engine.process(tcp(100, 0, 2))
        val serverNext = number(endpoint.output.single(), 24) + 1
        endpoint.output.clear()
        repeat(20) { engine.process(tcp(101, serverNext, 0x10)) }
        check(endpoint.output.isEmpty())
        engine.process(tcp(101, serverNext, 0x18, "hello"))
        check(endpoint.ackBeforeDelivery && endpoint.delivered.size == 1)
        checkPacket(endpoint.output.single())
        engine.process(tcp(101, serverNext, 0x18, "hello"))
        check(endpoint.delivered.size == 1 && endpoint.output.size == 2 && number(endpoint.output.last(), 28) == 106)
        engine.failTcp(endpoint.flowId)
        engine.process(tcp(106, serverNext, 0x10))
        check(endpoint.output.last()[33].toInt() == 4 && number(endpoint.output.last(), 24) == serverNext)
        checkPacket(endpoint.output.last())
        engine.close()
    }
    test("TCP/853 SYN gets immediate RST+ACK without opening a bridge") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        for (flags in listOf(0x02, 0x12)) {
            val clientSequence = 0x12345678 + endpoint.output.size
            engine.process(packet(853, byteArrayOf(), true, seq = clientSequence, ack = 0x76543210, flags = flags))
            val reply = endpoint.output.last()
            checkPacket(reply)
            check(reply[33].toInt() and 0xff == 0x14)
            check(number(reply, 24) == 0 && number(reply, 28) == clientSequence + 1)
        }
        check(endpoint.output.size == 2)
        check(endpoint.flowId == 0L)
        engine.close()
    }
    test("TCP FIN is sent once even after ACK; half-close finishes cleanly") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        engine.process(packet(443, byteArrayOf(), true, 100, 0, 2))
        val seq = number(endpoint.output.single(), 24) + 1
        engine.process(packet(443, byteArrayOf(), true, 101, seq, 0x10))
        engine.finishTcp(endpoint.flowId)
        engine.process(packet(443, byteArrayOf(), true, 101, seq + 1, 0x10))
        check(endpoint.output.count { it[33].toInt() and 1 != 0 } == 1)
        engine.process(packet(443, byteArrayOf(), true, 101, seq + 1, 0x11))
        check(endpoint.closed == 1)
        engine.process(packet(443, byteArrayOf(), true, 101, seq + 1, 0x11)) // Lost final ACK / duplicate FIN.
        check(endpoint.output.last()[33].toInt() == 0x10 && number(endpoint.output.last(), 28) == 102)
        check(endpoint.closed == 1 && endpoint.output.none { it[33].toInt() and 4 != 0 })
        engine.close()
    }
    test("RFC 793 SYN/data/ACK/FIN sequence space and EOF wait for queued response bytes") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        var clientSequence = 0x7ffffffe
        fun send(flags: Int, acknowledgement: Int, window: Int = 65535, data: ByteArray = byteArrayOf()) {
            engine.process(packet(443, data, true, clientSequence, acknowledgement, flags).also { setWord(it, 34, window) })
        }
        send(2, 0); clientSequence++
        val syn = endpoint.output.single()
        var expected = number(syn, 24) + 1 // SYN consumes exactly one byte.
        check(number(syn, 28) == clientSequence)
        send(0x10, expected, 0)
        send(0x18, expected, 0, byteArrayOf(1, 2, 3)); clientSequence += 3 // Client sequence wraps.
        check(number(endpoint.output.last(), 24) == expected && endpoint.output.last()[33].toInt() == 0x10)
        endpoint.output.clear()
        val response = ByteArray(2817) { (it % 251).toByte() }
        check(engine.sendTcpData(endpoint.flowId, response))
        check(endpoint.output.isEmpty()) // No bytes or FIN can cross a zero window.
        engine.finishTcp(endpoint.flowId)
        check(endpoint.output.isEmpty())
        val received = ByteArrayOutputStream()
        var finCount = 0
        while (finCount == 0) {
            send(0x10, expected, 700)
            val emitted = endpoint.output.toList(); endpoint.output.clear()
            check(emitted.isNotEmpty())
            for (segment in emitted) {
                checkPacket(segment)
                check(number(segment, 24) == expected)
                val bytes = segment.copyOfRange(40, segment.size)
                received.write(bytes); expected += bytes.size // Not the IP/TCP header length.
                if (segment[33].toInt() and 1 != 0) {
                    check(received.size() == response.size && bytes.isEmpty())
                    expected++; finCount++
                }
            }
        }
        check(received.toByteArray().contentEquals(response) && finCount == 1)
        send(0x10, expected)
        send(0x11, expected); clientSequence++
        check(number(endpoint.output.last(), 24) == expected && number(endpoint.output.last(), 28) == clientSequence)
        check(endpoint.output.last()[33].toInt() == 0x10) // ACK consumes no sequence space, even after FIN.
        engine.close()
    }
    test("80 simultaneous engine/selector TLS flows complete with zero admission RSTs and clean EOF FIN+ACK") {
        val count = 80
        val headers = CountDownLatch(count)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(count)
        val error = AtomicReference<Throwable>()
        val payload = hello("burst.test")
        ServerSocket(0, 256, InetAddress.getLoopbackAddress()).use { server ->
            val acceptor = Thread {
                try {
                    repeat(count) {
                        val socket = server.accept()
                        Thread {
                            try {
                                socket.use {
                                    it.soTimeout = 8000
                                    check(readHeader(it).startsWith("CONNECT burst.test:443 HTTP/1.1\r\n"))
                                    headers.countDown(); check(release.await(8, TimeUnit.SECONDS))
                                    it.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                                    val bytes = it.getInputStream().readNBytes(payload.size)
                                    check(bytes.contentEquals(payload))
                                    it.getOutputStream().write(bytes); it.shutdownOutput()
                                    check(it.getInputStream().read() == -1)
                                }
                            } catch (failure: Throwable) { error.compareAndSet(null, failure) }
                            finally { finished.countDown() }
                        }.apply { isDaemon = true; start() }
                    }
                } catch (failure: Throwable) { error.compareAndSet(null, failure) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(server.localPort).use { endpoint ->
                val clients = (0 until count).map { endpoint.Client(40000 + it, 443) }
                clients.forEach { it.data(payload) }
                try {
                    check(headers.await(8, TimeUnit.SECONDS)) { "Only ${count - headers.count} simultaneous channels connected" }
                    check(endpoint.resets.get() == 0 && endpoint.protected.get() == count)
                    release.countDown()
                    clients.forEach { check(it.readToFin().contentEquals(payload)); it.fin() }
                    check(finished.await(8, TimeUnit.SECONDS))
                    error.get()?.let { throw it }
                    check(endpoint.resets.get() == 0)
                    check(endpoint.callbackThreads == setOf("t4xsuite-vpn-nio"))
                } finally { release.countDown(); acceptor.join(1000) }
            }
        }
    }
    test("Fake-IP hostname precedes SNI; fragmented CONNECT response and prefetched tunnel bytes stay intact") {
        for (sni in listOf("different.test", null)) ServerSocket(0).use { server ->
            val error = AtomicReference<Throwable>()
            val payload = hello(sni)
            val peer = Thread {
                try { server.accept().use {
                    it.soTimeout = 4000
                    check(readHeader(it).startsWith("CONNECT exact.test:443 HTTP/1.1\r\nHost: exact.test:443\r\n"))
                    it.getOutputStream().write("HTTP/1.1 200 OK\r\nX-Test: yes\r\n".toByteArray())
                    it.getOutputStream().write("\r\nPRE".toByteArray())
                    check(it.getInputStream().readNBytes(payload.size).contentEquals(payload))
                    it.getOutputStream().write(payload); it.shutdownOutput()
                    check(it.getInputStream().read() == -1)
                } } catch (failure: Throwable) { error.set(failure) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(server.localPort).use { endpoint ->
                val answer = checkNotNull(endpoint.engine.fakeDns.answer(dns("exact.test", 1)))
                val client = endpoint.Client(41000, 443, ip(answer, answer.size - 4))
                client.data(payload.copyOf(2)); client.data(payload.copyOfRange(2, payload.size))
                check(client.readToFin().contentEquals("PRE".toByteArray() + payload))
                client.fin(); peer.join(5000); check(!peer.isAlive)
                error.get()?.let { throw it }; check(endpoint.resets.get() == 0)
            }
        }
    }
    test("CONNECT 200 immediately rearms partial ClientHello writes and drains queued data before client FIN") {
        ServerSocket(0).use { server ->
            server.receiveBufferSize = 8192
            val headerRead = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            val payload = hello("queued.test") + ByteArray(220 * 1024) { (it % 251).toByte() }
            val peer = Thread {
                try { server.accept().use { socket ->
                    socket.soTimeout = 6000
                    check(readHeader(socket).startsWith("CONNECT queued.test:443 HTTP/1.1\r\n"))
                    headerRead.countDown(); check(release.await(4, TimeUnit.SECONDS))
                    socket.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                    // The bridge must flush without another client packet or timer tick.
                    check(socket.getInputStream().readNBytes(payload.size).contentEquals(payload))
                    check(socket.getInputStream().read() == -1)
                    socket.getOutputStream().write("DRAINED".toByteArray()); socket.shutdownOutput()
                } } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(server.localPort, { it.sendBufferSize = 1024 }).use { endpoint ->
                val client = endpoint.Client(41500, 443)
                client.data(payload.copyOfRange(0, 2))
                client.data(payload.copyOfRange(2, hello("queued.test").size))
                check(headerRead.await(4, TimeUnit.SECONDS))
                val zeroReadChecked = CountDownLatch(1)
                check(endpoint.loop.execute {
                    try {
                        val bridge = endpoint.bridges.values.single()
                        val key = endpoint.loop.selector.keys().single { it.attachment() === bridge }
                        // Force a real nonblocking read with no bytes available, not a mocked EOF.
                        bridge.javaClass.getDeclaredMethod("readReady").apply { isAccessible = true }.invoke(bridge)
                        check(key.isValid && key.channel().isOpen)
                        check(key.interestOps() == SelectionKey.OP_READ) // No pre-200 writable spin.
                    } catch (error: Throwable) { failure.set(error) }
                    finally { zeroReadChecked.countDown() }
                })
                check(zeroReadChecked.await(3, TimeUnit.SECONDS)); failure.get()?.let { throw it }
                var offset = hello("queued.test").size
                while (offset < payload.size) {
                    val end = minOf(offset + 1400, payload.size)
                    client.data(payload.copyOfRange(offset, end)); offset = end
                }
                client.fin(); release.countDown()
                check(String(client.readToFin()) == "DRAINED")
                val interests = checkNotNull(endpoint.relayInterests.poll(3, TimeUnit.SECONDS))
                check(interests and (SelectionKey.OP_READ or SelectionKey.OP_WRITE) ==
                    (SelectionKey.OP_READ or SelectionKey.OP_WRITE))
                peer.join(7000); check(!peer.isAlive); failure.get()?.let { throw it }
                check(endpoint.resets.get() == 0)
            }
        }
    }
    test("All eight plaintext HTTP methods forward origin-form natively, without CONNECT") {
        for (method in listOf("GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH", "TRACE")) ServerSocket(0).use { server ->
            val error = AtomicReference<Throwable>()
            val peer = Thread {
                try { server.accept().use {
                    it.soTimeout = 4000
                    check(readHeader(it) == "$method http://plain.test:80/path?q=1 HTTP/1.1\r\nHost: plain.test\r\nContent-Length: 3\r\n\r\n")
                    check(String(it.getInputStream().readNBytes(3)) == "abc")
                    it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                    it.shutdownOutput(); check(it.getInputStream().read() == -1)
                } } catch (failure: Throwable) { error.set(failure) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(server.localPort).use { endpoint ->
                val client = endpoint.Client(42000, 80)
                client.data(method.take(1).toByteArray())
                client.data("${method.drop(1)} /path?q=1 HTTP/1.1\r\nHost: plain.test\r\nContent-Length: 3\r\n\r\nabc".toByteArray())
                check(String(client.readToFin()).endsWith("\r\n\r\nOK")); client.fin()
                peer.join(5000); check(!peer.isAlive); error.get()?.let { throw it }
                check(endpoint.resets.get() == 0)
            }
        }
    }
    test("Raw TCP bypasses LocalProxy and client FIN drains bytes before shutdownOutput") {
        ServerSocket(0).use { server ->
            val error = AtomicReference<Throwable>()
            val payload = byteArrayOf(1, 2, 3, 0, 4, 5)
            val peer = Thread {
                try { server.accept().use {
                    it.soTimeout = 4000
                    check(it.getInputStream().readBytes().contentEquals(payload))
                    it.getOutputStream().write(payload); it.shutdownOutput()
                } } catch (failure: Throwable) { error.set(failure) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(1).use { endpoint ->
                val client = endpoint.Client(43000, server.localPort, "127.0.0.1")
                client.data(payload); client.fin()
                check(client.readToFin().contentEquals(payload))
                peer.join(5000); check(!peer.isAlive); error.get()?.let { throw it }
                check(endpoint.resets.get() == 0 && endpoint.protected.get() == 1)
            }
        }
    }
    test("Client zero window pauses OP_READ and reopening drains a large response without RST or loss") {
        ServerSocket(0).use { server ->
            val error = AtomicReference<Throwable>()
            val headerRead = CountDownLatch(1)
            val writeResponse = CountDownLatch(1)
            val payload = ByteArray(320 * 1024) { (it % 251).toByte() }
            val peer = Thread {
                try { server.accept().use {
                    it.soTimeout = 8000
                    readHeader(it); headerRead.countDown(); check(writeResponse.await(4, TimeUnit.SECONDS))
                    it.getOutputStream().write(payload); it.shutdownOutput()
                    check(it.getInputStream().read() == -1)
                } } catch (failure: Throwable) { error.set(failure) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(server.localPort).use { endpoint ->
                val client = endpoint.Client(44000, 80)
                client.data("GET / HTTP/1.1\r\nHost: window.test\r\n\r\n".toByteArray())
                check(headerRead.await(4, TimeUnit.SECONDS))
                client.window = 0; client.send(0x10)
                while (endpoint.packets.getValue(client.port).poll() != null) { /* Drain request ACKs only. */ }
                writeResponse.countDown()
                check(endpoint.packets.getValue(client.port).poll(200, TimeUnit.MILLISECONDS) == null)
                client.window = 700; client.send(0x10)
                check(client.readToFin().contentEquals(payload)); client.fin()
                peer.join(5000); check(!peer.isAlive); error.get()?.let { throw it }
                check(endpoint.resets.get() == 0)
            }
        }
    }
    test("Protected non-DNS UDP shares the TCP selector and returns a checksummed reply") {
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 4000
            val error = AtomicReference<Throwable>()
            val peer = Thread {
                try {
                    val request = DatagramPacket(ByteArray(1024), 1024); server.receive(request)
                    server.send(DatagramPacket(request.data, request.length, request.socketAddress))
                } catch (failure: Throwable) { error.set(failure) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(1).use { endpoint ->
                val query = packet(server.localPort, "udp".toByteArray())
                byteArrayOf(127, 0, 0, 1).copyInto(query, 16)
                endpoint.engine.process(query)
                val reply = checkNotNull(endpoint.udpReplies.poll(4, TimeUnit.SECONDS))
                checkPacket(reply); check(String(reply.copyOfRange(28, reply.size)) == "udp")
                check(endpoint.protected.get() == 1)
                peer.join(5000); check(!peer.isAlive); error.get()?.let { throw it }
            }
        }
    }
    test("Transport failures produce RST, never EOF FIN; bounded mailboxes and selector Stop have no worker pool") {
        val unusedPort = ServerSocket(0).use { it.localPort }
        NioEndpoint(unusedPort).use { endpoint ->
            val client = endpoint.Client(45000, 443)
            client.data(hello("refused.test"))
            var reset: ByteArray
            do { reset = endpoint.next(client.port) } while (reset[33].toInt() and 4 == 0)
            check(reset[33].toInt() and 255 == 0x14 && endpoint.resets.get() == 1)
        }
        ServerSocket(0).use { server ->
            val failure = AtomicReference<Throwable>()
            val peer = Thread {
                try { server.accept().use {
                    it.soTimeout = 4000; readHeader(it)
                    it.getOutputStream().write("HTTP/1.1 502 Rejected\r\n\r\n".toByteArray())
                } } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(server.localPort).use { endpoint ->
                val client = endpoint.Client(45001, 443)
                client.data(hello("rejected.test"))
                var aborted = false
                while (!aborted) {
                    val reply = endpoint.next(client.port)
                    check(reply[33].toInt() and 1 == 0) { "CONNECT failure incorrectly reported as EOF FIN" }
                    aborted = reply[33].toInt() and 4 != 0
                }
                check(endpoint.resets.get() == 1)
            }
            peer.join(5000); check(!peer.isAlive); failure.get()?.let { throw it }
        }
        val loop = VpnNioEventLoop()
        var failures = 0
        val bridge = TransparentProxyBridge(1, "127.0.0.1", 1, { true }, object : TransparentProxyBridge.Callbacks {
            override fun connected() = Unit
            override fun serverData(data: ByteArray) = Unit
            override fun serverEof() = Unit
            override fun failed() { failures++ }
        }, loop, { null })
        check(bridge.clientData(ByteArray(256 * 1024)))
        check(!bridge.clientData(byteArrayOf(1)))
        bridge.close(); loop.close()
        check(loop.awaitTermination(3, TimeUnit.SECONDS)); check(failures == 0)
    }
    test("256-flow SYN admission never resets; idle abort is not EOF and FIN_WAIT expiry stays bounded") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        repeat(257) { index ->
            engine.process(packet(443, byteArrayOf(), true, 100, 0, 2).also { setWord(it, 20, 30000 + index) })
        }
        check(endpoint.output.size == 256 && endpoint.output.none { it[33].toInt() and 4 != 0 })
        val at = System.nanoTime() / 1_000_000L
        engine.tick(at + 120_001L)
        check(endpoint.output.count { it[33].toInt() and 4 != 0 } == 256)
        check(endpoint.output.none { it[33].toInt() and 1 != 0 })
        engine.tick(at + 131_001L)
        check(endpoint.output.count { it[33].toInt() and 4 != 0 } == 256)
        engine.process(packet(443, byteArrayOf(), true, 100, 0, 2))
        val nextSequence = number(endpoint.output.last(), 24) + 1
        engine.process(packet(443, byteArrayOf(), true, 101, nextSequence, 0x10))
        engine.finishTcp(endpoint.flowId, at + 131_001L)
        check(endpoint.output.count { it[33].toInt() and 1 != 0 } == 1)
        engine.tick(at + 141_002L)
        check(endpoint.closed == 257)
        engine.close()
    }
    test("Receive-window credit bounds stalled upstream data and reopens after actual write credit") {
        val endpoint = Endpoint(); val engine = TunPacketEngine(endpoint)
        engine.process(packet(443, byteArrayOf(), true, 100, 0, 2))
        val server = number(endpoint.output.single(), 24) + 1
        var sequence = 101
        engine.process(packet(443, byteArrayOf(), true, sequence, server, 0x10))
        var remaining = 256 * 1024
        while (remaining > 0) {
            val size = minOf(1400, remaining)
            engine.process(packet(443, ByteArray(size), true, sequence, server, 0x18))
            sequence += size; remaining -= size
        }
        check(endpoint.delivered.sumOf { it.size } == 256 * 1024)
        check(number(endpoint.output.last(), 28) == sequence && word(endpoint.output.last(), 34) == 0)
        engine.process(packet(443, byteArrayOf(1), true, sequence, server, 0x18))
        check(number(endpoint.output.last(), 28) == sequence && word(endpoint.output.last(), 34) == 0)
        engine.tcpBytesWritten(endpoint.flowId, 65535)
        check(word(endpoint.output.last(), 34) == 65535)
        engine.process(packet(443, byteArrayOf(1), true, sequence, server, 0x18))
        check(number(endpoint.output.last(), 28) == sequence + 1)
        val count = endpoint.output.size
        repeat(20) { engine.process(packet(443, byteArrayOf(), true, sequence, server, 0x10)) } // Keepalive sequence.
        check(endpoint.output.size == count && endpoint.output.none { it[33].toInt() and 4 != 0 })
        engine.close()
    }
    test("Partial NIO writes drain a 256 KiB client stream before FIN with a slow upstream") {
        ServerSocket(0).use { server ->
            server.receiveBufferSize = 8192
            val release = CountDownLatch(1)
            val error = AtomicReference<Throwable>()
            val payload = ByteArray(256 * 1024) { (1 + it % 250).toByte() }
            val peer = Thread {
                try { server.accept().use {
                    it.soTimeout = 10000
                    check(release.await(4, TimeUnit.SECONDS))
                    check(it.getInputStream().readBytes().contentEquals(payload))
                    it.getOutputStream().write("DRAINED".toByteArray()); it.shutdownOutput()
                } } catch (failure: Throwable) { error.set(failure) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(1, { it.sendBufferSize = 4096 }).use { endpoint ->
                val client = endpoint.Client(46000, server.localPort, "127.0.0.1")
                var p = 0
                while (p < payload.size) {
                    val end = minOf(p + 1400, payload.size)
                    client.data(payload.copyOfRange(p, end)); p = end
                }
                client.fin()
                check(endpoint.packets.getValue(client.port).any { word(it, 34) < 65535 })
                release.countDown()
                check(String(client.readToFin()) == "DRAINED")
                peer.join(10000); check(!peer.isAlive); error.get()?.let { throw it }
                check(endpoint.resets.get() == 0)
            }
        }
    }
    test("Fragmented SNI and no-SNI IP fallback use CONNECT while absolute HTTP stays byte-exact") {
        for (mode in 0..2) ServerSocket(0).use { server ->
            val error = AtomicReference<Throwable>()
            val payload = if (mode == 2) "GET http://absolute.test:80/path HTTP/1.1\r\nHost: absolute.test\r\n\r\n".toByteArray()
                          else hello(if (mode == 0) "fragmented.test" else null)
            val peer = Thread {
                try { server.accept().use {
                    it.soTimeout = 4000
                    val header = readHeader(it)
                    if (mode == 2) check(header.toByteArray().contentEquals(payload))
                    else {
                        val host = if (mode == 0) "fragmented.test" else "8.8.8.8"
                        check(header.startsWith("CONNECT $host:443 HTTP/1.1\r\n"))
                        it.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                        check(it.getInputStream().readNBytes(payload.size).contentEquals(payload))
                    }
                    it.getOutputStream().write(payload); it.shutdownOutput()
                    check(it.getInputStream().read() == -1)
                } } catch (failure: Throwable) { error.set(failure) }
            }.apply { isDaemon = true; start() }
            NioEndpoint(server.localPort).use { endpoint ->
                val client = endpoint.Client(47000, if (mode == 2) 80 else 443)
                payload.indices.forEach { client.data(byteArrayOf(payload[it])) }
                check(client.readToFin().contentEquals(payload)); client.fin()
                peer.join(5000); check(!peer.isAlive); error.get()?.let { throw it }
                check(endpoint.resets.get() == 0)
            }
        }
    }
    println("$passed VPN capture JVM tests passed")
}
