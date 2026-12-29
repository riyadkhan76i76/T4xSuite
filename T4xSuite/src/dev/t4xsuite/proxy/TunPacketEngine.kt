package dev.t4xsuite.proxy

import java.net.InetAddress
import java.net.IDN
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Session-scoped, network-free DNS. Never recycle a live mapping to a different host. */
class FakeIpDns {
    private val fakeToDomain = ConcurrentHashMap<String, String>()
    private val domainToFake = ConcurrentHashMap<String, String>()

    fun resolve(fakeIp: String): String? = fakeToDomain[fakeIp]
    val size: Int get() = domainToFake.size

    @Synchronized
    private fun allocate(domain: String): String? {
        domainToFake[domain]?.let { return it }
        if (domainToFake.size >= 4096) return null // SERVFAIL rather than misroute cached addresses.
        val first = 0xc612000aL // 198.18.0.10
        val count = 0xc613fffeL - first + 1 // through 198.19.255.254
        var slot = (domain.hashCode().toLong() and 0xffffffffL) % count
        repeat(4097) {
            val value = first + slot
            val ip = "${value ushr 24}.${value ushr 16 and 255}.${value ushr 8 and 255}.${value and 255}"
            if (!fakeToDomain.containsKey(ip)) {
                fakeToDomain[ip] = domain
                domainToFake[domain] = ip
                return ip
            }
            slot = (slot + 1) % count
        }
        return null
    }

    /** One ordinary, uncompressed IN question; EDNS is safely omitted from the reply. */
    fun answer(query: ByteArray): ByteArray? {
        if (query.size < 17) return null
        fun u16(p: Int) = ((query[p].toInt() and 255) shl 8) or (query[p + 1].toInt() and 255)
        val flags = u16(2)
        val qdCount = u16(4)
        if (flags and 0xf800 != 0 || qdCount != 1) return null
        var p = 12
        val labels = ArrayList<String>()
        while (p < query.size) {
            val length = query[p++].toInt() and 255
            if (length == 0) break
            if (length > 63 || p + length >= query.size) return null
            val label = String(query, p, length, Charsets.US_ASCII)
            if (label.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it != '-' && it != '_' }) return null
            labels.add(label)
            p += length
        }
        if (p + 4 > query.size || labels.isEmpty()) return null
        val domain = labels.joinToString(".").lowercase(Locale.ROOT)
        if (domain.length > 253) return null
        val type = u16(p)
        val qclass = u16(p + 2)
        p += 4
        val dohCanary = domain.equals("use-application-dns.net", ignoreCase = true)
        val validHost = runCatching { IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES) }.isSuccess
        val ip = if (!dohCanary && type == 1 && qclass == 1 && validHost) allocate(domain) else null
        val rcode = when {
            dohCanary -> 3 // NXDOMAIN signals browsers to use the system DNS resolver instead of DoH.
            qclass != 1 -> 5
            type == 1 && ip == null -> 2
            else -> 0
        }
        val reply = ByteArray(p + if (ip != null) 16 else 0)
        query.copyInto(reply, 0, 0, 2) // transaction ID
        reply[2] = 0x85.toByte(); reply[3] = (0x80 or rcode).toByte() // QR/AA/RD/RA
        reply[5] = 1
        reply[7] = if (ip != null) 1 else 0
        query.copyInto(reply, 12, 12, p)
        if (ip != null) {
            val rr = byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4) +
                ip.split('.').map { it.toInt().toByte() }.toByteArray()
            rr.copyInto(reply, p)
        }
        return reply
    }
}

/** Small IPv4 TCP/UDP user-space endpoint for packets read from an Android TUN. */
class TunPacketEngine(private val listener: Listener) {
    val fakeDns = FakeIpDns()
    interface Listener {
        fun writePacket(packet: ByteArray)
        fun openTcp(flowId: Long, destinationAddress: String, destinationPort: Int)
        fun tcpData(flowId: Long, data: ByteArray)
        fun tcpHalfClosed(flowId: Long)
        fun closeTcp(flowId: Long)
        fun tcpWindowChanged(flowId: Long) = Unit
        fun udpPacket(flowId: Long, destinationAddress: String, destinationPort: Int, data: ByteArray)
        fun closeUdp(flowId: Long)
    }

    private data class Tuple(val source: Int, val sourcePort: Int, val destination: Int, val destinationPort: Int)
    private data class IpPacket(val source: Int, val destination: Int, val protocol: Int, val headerLength: Int,
                               val offset: Int, val length: Int)
    private data class TcpSegment(val sequence: Int, var flags: Int, var data: ByteArray,
                                  var sentAt: Long, var retries: Int = 0) {
        val sequenceLength: Int get() = data.size + (if (flags and SYN != 0) 1 else 0) + (if (flags and FIN != 0) 1 else 0)
    }
    private data class ReceivedSegment(val sequence: Int, val data: ByteArray, val fin: Boolean)
    private class TcpFlow(val id: Long, val tuple: Tuple, clientInitial: Int, serverInitial: Int, now: Long) {
        var receiveNext = clientInitial + 1
        var sendUna = serverInitial
        var sendNext = serverInitial
        var peerWindow = 65_535
        var windowScalingEnabled = false
        var peerWindowScale = 0
        var localWindowScale = 0
        var dupAckCount = 0
        var lastProbeAt = now
        var lastActivity = now
        var clientFinished = false
        var serverFinished = false
        var finSent = false
        var reset = false
        var transportClosed = false
        var closingAt: Long? = null
        var receiveBuffered = 0
        var advertisedWindow = 65_535
        var peerMss = MAX_TCP_PAYLOAD
        val pending = ArrayDeque<ByteArray>()
        val outstanding = ArrayDeque<TcpSegment>()
        var pendingBytes = 0
        val outOfOrder = ArrayList<ReceivedSegment>()
        var outOfOrderBytes = 0
    }
    private class UdpFlow(val id: Long, val tuple: Tuple, var lastActivity: Long)

    private val lock = Any()
    private var closed = false
    private val ids = AtomicInteger()
    private val flowsByTuple = HashMap<Tuple, TcpFlow>()
    private val tcpById = HashMap<Long, TcpFlow>()
    private val udpByTuple = HashMap<Tuple, UdpFlow>()
    private val udpById = HashMap<Long, UdpFlow>()
    private val random = SecureRandom()

    /** IPv4 endpoint and stateless IPv6 refusal; unsupported/fragmented traffic is dropped. */
    fun process(packet: ByteArray, length: Int = packet.size) {
        if (length <= 0 || length > packet.size) return
        if (packet[0].toInt() ushr 4 and 0xf == 6) {
            synchronized(lock) { if (!closed) rejectIpv6(packet, length) }
            return
        }
        val ip = parseIp(packet, length) ?: return
        if (ip.protocol != PROTOCOL_TCP && ip.protocol != PROTOCOL_UDP) return
        val sourcePort: Int
        val destinationPort: Int
        val transportLength = ip.length - ip.headerLength
        if (transportLength < if (ip.protocol == PROTOCOL_TCP) 20 else 8) return
        sourcePort = u16(packet, ip.offset + ip.headerLength)
        destinationPort = u16(packet, ip.offset + ip.headerLength + 2)
        val tuple = Tuple(ip.source, sourcePort, ip.destination, destinationPort)
        synchronized(lock) {
            if (closed) return
            if (ip.protocol == PROTOCOL_TCP) processTcp(packet, ip, tuple)
            else processUdp(packet, ip, tuple)
        }
    }

    /** Called by a connected transparent bridge when bytes arrive from the proxy. */
    fun sendTcpData(flowId: Long, data: ByteArray): Boolean = synchronized(lock) {
        val flow = tcpById[flowId] ?: return false
        if (flow.reset || flow.serverFinished || data.isEmpty()) return !flow.reset
        if (data.size > MAX_BUFFERED_TCP - flow.pendingBytes - flow.outstanding.sumOf { it.data.size }) {
            return false
        }
        flow.pending.addLast(data.copyOf())
        flow.pendingBytes += data.size
        flow.lastActivity = now()
        flush(flow)
        true
    }

    /** Read only bytes the app can currently accept; zero removes the channel's OP_READ. */
    fun tcpReadAllowance(flowId: Long): Int = synchronized(lock) {
        val flow = tcpById[flowId] ?: return 0
        if (flow.reset || flow.serverFinished) return 0
        minOf(MAX_BUFFERED_TCP - flow.pendingBytes - flow.outstanding.sumOf { it.data.size },
            flow.peerWindow - flow.pendingBytes - flow.outstanding.sumOf { it.sequenceLength }).coerceAtLeast(0)
    }

    /** Releases app-to-upstream bytes only after the selector has actually written them. */
    fun tcpBytesWritten(flowId: Long, count: Int) = synchronized(lock) {
        val flow = tcpById[flowId] ?: return
        flow.receiveBuffered = (flow.receiveBuffered - count).coerceAtLeast(0)
        val window = receiveWindow(flow)
        val advertisedZero = flow.advertisedWindow == 0 ||
            (flow.windowScalingEnabled && flow.advertisedWindow < (1 shl flow.localWindowScale))
        if (window > flow.advertisedWindow && (advertisedZero && (!flow.windowScalingEnabled || window >= MAX_TCP_PAYLOAD) ||
                !advertisedZero && window - flow.advertisedWindow >= MAX_TCP_PAYLOAD))
            emitAck(flow)
    }

    /** Half-closes the server-to-client TCP direction after proxy EOF. */
    fun finishTcp(flowId: Long, atMillis: Long = now()) = synchronized(lock) {
        val flow = tcpById[flowId] ?: return
        if (flow.reset || flow.serverFinished) return
        flow.serverFinished = true
        flush(flow, atMillis)
        maybeRemove(flow)
    }

    /** Transport/policy failures abort with RST; only upstream EOF uses finishTcp/FIN. */
    fun failTcp(flowId: Long) = synchronized(lock) {
        tcpById[flowId]?.let(::reset)
    }

    /** Returns one upstream UDP datagram as a packet addressed back to the app. */
    fun sendUdpResponse(flowId: Long, data: ByteArray): Boolean = synchronized(lock) {
        val flow = udpById[flowId] ?: return false
        flow.lastActivity = now()
        if (data.size > MAX_UDP_PAYLOAD) return false
        emitUdp(flow, data)
        true
    }

    /** Periodic expiry and bounded TCP retransmission. Call approximately once per second. */
    fun tick(atMillis: Long = now()) = synchronized(lock) {
        tcpById.values.toList().forEach { flow ->
            val closingAt = flow.closingAt
            if (closingAt != null && atMillis - closingAt >= FIN_WAIT_MS) {
                removeTcp(flow)
            } else if (closingAt == null && atMillis - flow.lastActivity >= TCP_IDLE_MS) {
                reset(flow)
            } else {
                if (flow.peerWindow == 0 && (flow.pending.isNotEmpty() || flow.outstanding.isNotEmpty() ||
                        (flow.serverFinished && !flow.finSent)) && atMillis - flow.lastProbeAt >= RETRANSMIT_MS) {
                    flow.lastProbeAt = atMillis
                    emitTcp(flow, flow.sendUna - 1, ACK, ByteArray(0))
                }
                val oldest = flow.outstanding.firstOrNull()
                if (oldest != null && flow.peerWindow > 0 && atMillis - oldest.sentAt >= RETRANSMIT_MS) {
                    if (oldest.retries >= MAX_RETRIES) {
                        if (!flow.serverFinished) reset(flow)
                    }
                    else {
                        oldest.retries++
                        oldest.sentAt = atMillis
                        emitTcp(flow, oldest.sequence, oldest.flags, oldest.data)
                    }
                }
            }
        }
        udpById.values.toList().filter { atMillis - it.lastActivity > UDP_IDLE_MS }.forEach { flow ->
            udpById.remove(flow.id)
            udpByTuple.remove(flow.tuple)
            listener.closeUdp(flow.id)
        }
    }

    fun close() = synchronized(lock) {
        closed = true
        tcpById.values.toList().forEach { removeTcp(it) }
        udpById.values.toList().forEach { flow ->
            udpById.remove(flow.id); udpByTuple.remove(flow.tuple); listener.closeUdp(flow.id)
        }
    }

    private fun processTcp(packet: ByteArray, ip: IpPacket, tuple: Tuple) {
        val start = ip.offset + ip.headerLength
        val headerLength = ((packet[start + 12].toInt() ushr 4) and 0x0f) * 4
        if (headerLength < 20 || start + headerLength > ip.offset + ip.length) return
        val flags = packet[start + 13].toInt() and 0xff
        val sequence = i32(packet, start + 4)
        val acknowledgement = i32(packet, start + 8)
        val window = u16(packet, start + 14)
        val payloadStart = start + headerLength
        val payloadLength = ip.offset + ip.length - payloadStart
        var flow = flowsByTuple[tuple]

        if (tuple.destinationPort == 853 && flags and SYN != 0) {
            // Refuse DNS-over-TLS immediately so Android can retry over local UDP/53.
            sendSynReset(tuple, sequence)
            return
        }

        if (flags and RST != 0) {
            if (flow != null) removeTcp(flow)
            return
        }
        if (flow != null && flags and SYN != 0 && flags and ACK == 0 &&
                (flow.finSent || (flow.clientFinished && flow.serverFinished))) {
            removeTcp(flow)
            flow = null
        }
        if (flow == null) {
            if (flags and SYN == 0 || flags and ACK != 0) {
                sendReset(tuple, sequence, acknowledgement, flags, payloadLength)
                return
            }
            if (tcpById.size >= MAX_TCP_FLOWS) return // Drop excess SYNs for retry, never admission RSTs.
            val serverInitial = random.nextInt()
            flow = TcpFlow(nextId(), tuple, sequence, serverInitial, now())
            flow.peerWindow = window
            var option = start + 20
            while (option < start + headerLength) {
                val kind = packet[option].toInt() and 255
                if (kind == 0) break
                if (kind == 1) { option++; continue }
                if (option + 1 >= start + headerLength) break
                val size = packet[option + 1].toInt() and 255
                if (size < 2 || option + size > start + headerLength) break
                if (kind == 2 && size == 4) flow.peerMss = u16(packet, option + 2).coerceIn(1, MAX_TCP_PAYLOAD)
                if (kind == 3 && size == 3) {
                    flow.windowScalingEnabled = true
                    flow.peerWindowScale = (packet[option + 2].toInt() and 255).coerceIn(0, 14)
                    flow.localWindowScale = 2
                }
                option += size
            }
            flowsByTuple[tuple] = flow
            tcpById[flow.id] = flow
            val synAck = TcpSegment(serverInitial, SYN or ACK, ByteArray(0), now())
            flow.sendNext += synAck.sequenceLength // SYN consumes one sequence number, unlike a pure ACK.
            flow.outstanding.addLast(synAck)
            emitTcp(flow, serverInitial, synAck.flags, synAck.data)
            listener.openTcp(flow.id, address(tuple.destination), tuple.destinationPort)
            return
        }

        flow.lastActivity = now()
        if (flags and SYN != 0) {
            // A retransmitted opening SYN gets the same SYN/ACK, not a second flow.
            flow.outstanding.firstOrNull { it.flags and SYN != 0 }?.let {
                it.sentAt = now(); emitTcp(flow, it.sequence, it.flags, it.data)
            }
            return
        }
        if (flags and ACK != 0) {
            if (seqAfter(acknowledgement, flow.sendNext)) { emitAck(flow); return }
            if (!seqBefore(acknowledgement, flow.sendUna)) {
                val scaledWindow = (window.toLong() shl flow.peerWindowScale).coerceAtMost(MAX_PEER_WINDOW.toLong()).toInt()
                if (acknowledgement == flow.sendUna && payloadLength == 0 && flags and FIN == 0 &&
                        scaledWindow == flow.peerWindow && flow.outstanding.isNotEmpty()) {
                    flow.dupAckCount++
                    if (flow.dupAckCount == 3) {
                        val oldest = flow.outstanding.first()
                        oldest.sentAt = now()
                        emitTcp(flow, oldest.sequence, oldest.flags, oldest.data)
                    }
                } else flow.dupAckCount = 0
                flow.peerWindow = scaledWindow
                acknowledge(flow, acknowledgement)
            }
        }

        val hasPayload = payloadLength > 0
        val fin = flags and FIN != 0
        if (hasPayload || fin) {
            if (flow.clientFinished) { emitAck(flow); return }
            val trimmed = trimReceived(flow, ReceivedSegment(sequence,
                packet.copyOfRange(payloadStart, payloadStart + payloadLength), fin))
            val deliveries = ArrayList<ByteArray>()
            val wasFinished = flow.clientFinished
            if (trimmed != null) {
                if (trimmed.sequence == flow.receiveNext) {
                    if (trimmed.data.size <= MAX_BUFFERED_TCP - flow.receiveBuffered - flow.outOfOrderBytes) {
                        receiveSegment(flow, trimmed, deliveries)
                        drainOutOfOrder(flow, deliveries)
                    }
                } else if (seqAfter(trimmed.sequence, flow.receiveNext) &&
                        flow.outOfOrder.size < MAX_OOO_SEGMENTS &&
                        trimmed.data.size <= MAX_OOO_BYTES - flow.outOfOrderBytes &&
                        trimmed.data.size <= MAX_BUFFERED_TCP - flow.receiveBuffered - flow.outOfOrderBytes &&
                        flow.outOfOrder.none { it.sequence == trimmed.sequence && it.data.contentEquals(trimmed.data) && it.fin == trimmed.fin }) {
                    flow.outOfOrder.add(trimmed)
                    flow.outOfOrderBytes += trimmed.data.size
                }
            }
            // One cumulative ACK covers the entire contiguous drain BEFORE any bridge enqueue.
            emitAck(flow)
            deliveries.forEach { data -> listener.tcpData(flow.id, data) }
            if (!wasFinished && flow.clientFinished) listener.tcpHalfClosed(flow.id)
        }
        if (flow.reset) return
        flush(flow)
        listener.tcpWindowChanged(flow.id)
        maybeRemove(flow)
    }

    private fun trimReceived(flow: TcpFlow, segment: ReceivedSegment): ReceivedSegment? {
        if (!seqBefore(segment.sequence, flow.receiveNext)) return segment
        val alreadyReceived = flow.receiveNext - segment.sequence
        if (alreadyReceived < 0) return null // Ambiguous half-sequence-space distance is not a valid overlap.
        return when {
            alreadyReceived < segment.data.size -> ReceivedSegment(flow.receiveNext,
                segment.data.copyOfRange(alreadyReceived, segment.data.size), segment.fin)
            alreadyReceived == segment.data.size && segment.fin && !flow.clientFinished ->
                ReceivedSegment(flow.receiveNext, ByteArray(0), true)
            else -> null
        }
    }

    private fun receiveSegment(flow: TcpFlow, segment: ReceivedSegment, deliveries: MutableList<ByteArray>) {
        if (segment.data.isNotEmpty()) {
            flow.receiveNext += segment.data.size
            flow.receiveBuffered += segment.data.size
            deliveries.add(segment.data)
        }
        if (segment.fin) { flow.receiveNext++; flow.clientFinished = true }
    }

    private fun drainOutOfOrder(flow: TcpFlow, deliveries: MutableList<ByteArray>) {
        while (!flow.clientFinished) {
            val next = flow.outOfOrder.filter { !seqAfter(it.sequence, flow.receiveNext) }
                .minByOrNull { it.sequence - flow.receiveNext } ?: break
            flow.outOfOrder.remove(next)
            flow.outOfOrderBytes -= next.data.size
            val trimmed = trimReceived(flow, next) ?: continue
            receiveSegment(flow, trimmed, deliveries)
        }
        if (flow.clientFinished) { flow.outOfOrder.clear(); flow.outOfOrderBytes = 0 }
    }

    private fun processUdp(packet: ByteArray, ip: IpPacket, tuple: Tuple) {
        val start = ip.offset + ip.headerLength
        val udpLength = u16(packet, start + 4)
        if (udpLength < 8 || udpLength > ip.length - ip.headerLength) return
        val payload = packet.copyOfRange(start + 8, start + udpLength)
        if (payload.size > MAX_UDP_PAYLOAD) return
        if (tuple.destinationPort == 443) {
            emitIcmpPortUnreachable(packet, ip)
            return // Refuse QUIC without creating a UDP relay flow.
        }
        if (tuple.destinationPort == 53) {
            fakeDns.answer(payload)?.let { emitUdp(tuple, it) }
            return
        }
        if (udpById.size >= MAX_UDP_FLOWS && udpByTuple[tuple] == null) return
        val flow = udpByTuple[tuple] ?: UdpFlow(nextId(), tuple, now()).also {
            udpByTuple[tuple] = it
            udpById[it.id] = it
        }
        flow.lastActivity = now()
        listener.udpPacket(flow.id, address(tuple.destination), tuple.destinationPort, payload)
    }

    private fun acknowledge(flow: TcpFlow, acknowledgement: Int) {
        if (seqBefore(acknowledgement, flow.sendUna) || seqAfter(acknowledgement, flow.sendNext)) return
        if (seqAfter(acknowledgement, flow.sendUna)) {
            flow.sendUna = acknowledgement
            flow.dupAckCount = 0
        }
        while (flow.outstanding.isNotEmpty()) {
            val segment = flow.outstanding.first()
            val end = segment.sequence + segment.sequenceLength
            if (seqAtOrAfter(acknowledgement, end)) {
                flow.outstanding.removeFirst()
                continue
            }
            val consumed = acknowledgement - segment.sequence
            if (consumed > 0 && segment.data.isNotEmpty() && consumed < segment.data.size) {
                segment.data = segment.data.copyOfRange(consumed, segment.data.size)
                segment.flags = segment.flags or ACK
                flow.outstanding.removeFirst()
                flow.outstanding.addFirst(segment.copy(sequence = acknowledgement))
            }
            break
        }
    }

    private fun flush(flow: TcpFlow, atMillis: Long = now()) {
        while (flow.pending.isNotEmpty()) {
            val outstandingBytes = flow.outstanding.sumOf { it.sequenceLength }
            val available = (flow.peerWindow - outstandingBytes).coerceAtLeast(0)
            if (available == 0) break
            val chunk = flow.pending.first()
            val count = minOf(flow.peerMss, available, chunk.size)
            if (count <= 0) break
            val bytes = chunk.copyOfRange(0, count)
            if (count == chunk.size) flow.pending.removeFirst()
            else {
                flow.pending.removeFirst()
                flow.pending.addFirst(chunk.copyOfRange(count, chunk.size))
            }
            flow.pendingBytes -= count
            val segment = TcpSegment(flow.sendNext, ACK or PSH, bytes, now())
            flow.sendNext += count
            flow.outstanding.addLast(segment)
            emitTcp(flow, segment.sequence, segment.flags, segment.data)
        }
        if (flow.pending.isEmpty() && flow.serverFinished) sendFin(flow, atMillis)
    }

    private fun sendFin(flow: TcpFlow, atMillis: Long) {
        if (!flow.serverFinished || flow.finSent || flow.pending.isNotEmpty()) return
        if (flow.peerWindow - flow.outstanding.sumOf { it.sequenceLength } <= 0) return
        val segment = TcpSegment(flow.sendNext, FIN or ACK, ByteArray(0), now())
        flow.sendNext++
        flow.finSent = true
        flow.closingAt = atMillis
        flow.outstanding.addLast(segment)
        emitTcp(flow, segment.sequence, segment.flags, segment.data)
    }

    private fun emitAck(flow: TcpFlow) = emitTcp(flow, flow.sendNext, ACK, ByteArray(0))

    private fun reset(flow: TcpFlow) {
        if (flow.reset) return
        if (flow.serverFinished) { maybeRemove(flow); return } // Never clobber queued data/FIN after EOF.
        flow.reset = true
        emitTcp(flow, flow.sendNext, RST or ACK, ByteArray(0))
        removeTcp(flow)
    }

    private fun removeTcp(flow: TcpFlow) {
        if (tcpById.remove(flow.id) != null) {
            flowsByTuple.remove(flow.tuple)
            flow.outOfOrder.clear(); flow.outOfOrderBytes = 0
            closeTransport(flow)
        }
    }

    private fun closeTransport(flow: TcpFlow) {
        if (!flow.transportClosed) { flow.transportClosed = true; listener.closeTcp(flow.id) }
    }

    private fun maybeRemove(flow: TcpFlow) {
        // Keep the tuple through FIN_WAIT so a retransmitted FIN receives ACK, not an unknown-flow RST.
        if (flow.clientFinished && flow.finSent && flow.pending.isEmpty() && flow.outstanding.isEmpty()) closeTransport(flow)
    }

    private fun emitTcp(flow: TcpFlow, sequence: Int, flags: Int, payload: ByteArray) {
        val tuple = flow.tuple
        val syn = flags and SYN != 0
        val headerLength = if (syn) { if (flow.windowScalingEnabled) 28 else 24 } else 20
        val tcp = ByteArray(headerLength + payload.size)
        put16(tcp, 0, tuple.destinationPort); put16(tcp, 2, tuple.sourcePort)
        put32(tcp, 4, sequence); put32(tcp, 8, flow.receiveNext)
        tcp[12] = ((headerLength / 4) shl 4).toByte()
        tcp[13] = flags.toByte()
        flow.advertisedWindow = receiveWindow(flow)
        val rawWin = flow.advertisedWindow
        val encodedWindow = if (!syn && flow.windowScalingEnabled)
            (rawWin ushr flow.localWindowScale).coerceIn(0, 65_535) else rawWin.coerceAtMost(65_535)
        put16(tcp, 14, encodedWindow)
        if (syn) {
            tcp[20] = 2; tcp[21] = 4; put16(tcp, 22, MAX_TCP_PAYLOAD)
            if (flow.windowScalingEnabled) { tcp[24] = 1; tcp[25] = 3; tcp[26] = 3; tcp[27] = 2 }
        }
        payload.copyInto(tcp, headerLength)
        put16(tcp, 16, transportChecksum(tuple.destination, tuple.source, PROTOCOL_TCP, tcp))
        emitIp(tuple.destination, tuple.source, PROTOCOL_TCP, tcp)
    }

    private fun emitUdp(flow: UdpFlow, payload: ByteArray) {
        emitUdp(flow.tuple, payload)
    }

    private fun emitUdp(tuple: Tuple, payload: ByteArray) {
        val udp = ByteArray(8 + payload.size)
        put16(udp, 0, tuple.destinationPort); put16(udp, 2, tuple.sourcePort)
        put16(udp, 4, udp.size); payload.copyInto(udp, 8)
        val checksum = transportChecksum(tuple.destination, tuple.source, PROTOCOL_UDP, udp)
        put16(udp, 6, if (checksum == 0) 0xffff else checksum)
        emitIp(tuple.destination, tuple.source, PROTOCOL_UDP, udp)
    }

    private fun sendReset(tuple: Tuple, seq: Int, ack: Int, flags: Int, dataLength: Int) {
        val tcp = ByteArray(20)
        put16(tcp, 0, tuple.destinationPort); put16(tcp, 2, tuple.sourcePort)
        if (flags and ACK != 0) {
            put32(tcp, 4, ack); put32(tcp, 8, 0); tcp[13] = RST.toByte()
        } else {
            put32(tcp, 4, 0)
            put32(tcp, 8, seq + dataLength + (if (flags and SYN != 0) 1 else 0) + (if (flags and FIN != 0) 1 else 0))
            tcp[13] = (RST or ACK).toByte()
        }
        tcp[12] = 0x50
        put16(tcp, 16, transportChecksum(tuple.destination, tuple.source, PROTOCOL_TCP, tcp))
        emitIp(tuple.destination, tuple.source, PROTOCOL_TCP, tcp)
    }

    private fun sendSynReset(tuple: Tuple, clientSequence: Int) {
        val tcp = ByteArray(20)
        put16(tcp, 0, tuple.destinationPort); put16(tcp, 2, tuple.sourcePort)
        put32(tcp, 4, 0); put32(tcp, 8, clientSequence + 1)
        tcp[12] = 0x50
        tcp[13] = (RST or ACK).toByte()
        put16(tcp, 16, transportChecksum(tuple.destination, tuple.source, PROTOCOL_TCP, tcp))
        emitIp(tuple.destination, tuple.source, PROTOCOL_TCP, tcp)
    }

    private fun emitIp(source: Int, destination: Int, protocol: Int, payload: ByteArray) {
        if (payload.size + 20 > IPV4_MAX) return
        val packet = ByteArray(20 + payload.size)
        packet[0] = 0x45
        put16(packet, 2, packet.size)
        put16(packet, 4, ids.incrementAndGet())
        packet[8] = 64
        packet[9] = protocol.toByte()
        put32(packet, 12, source); put32(packet, 16, destination)
        put16(packet, 10, checksum(packet, 0, 20))
        payload.copyInto(packet, 20)
        listener.writePacket(packet)
    }

    private fun emitIcmpPortUnreachable(original: ByteArray, ip: IpPacket) {
        val icmp = ByteArray(8 + ip.headerLength + 8)
        icmp[0] = ICMP_DESTINATION_UNREACHABLE.toByte()
        icmp[1] = ICMP_PORT_UNREACHABLE.toByte()
        original.copyInto(icmp, 8, ip.offset, ip.offset + ip.headerLength + 8)
        put16(icmp, 2, checksum(icmp, 0, icmp.size))
        emitIp(ip.destination, ip.source, PROTOCOL_ICMP, icmp)
    }

    private fun rejectIpv6(packet: ByteArray, length: Int) {
        if (length < 40) return
        val end = 40 + u16(packet, 4)
        if (end > length) return
        val payloadLength = end - 40
        val protocol: Int
        val payload: ByteArray
        val checksumField: Int
        when (packet[6].toInt() and 0xff) {
            PROTOCOL_TCP -> {
                if (payloadLength < 20 || packet[53].toInt() and (SYN or ACK) != SYN) return
                val headerLength = (packet[52].toInt() ushr 4 and 0xf) * 4
                if (headerLength < 20 || headerLength > payloadLength) return
                protocol = PROTOCOL_TCP
                payload = ByteArray(20)
                put16(payload, 0, u16(packet, 42)); put16(payload, 2, u16(packet, 40))
                put32(payload, 8, i32(packet, 44) + 1)
                payload[12] = 0x50; payload[13] = (RST or ACK).toByte()
                checksumField = 16
            }
            PROTOCOL_UDP -> {
                if (payloadLength < 8 || u16(packet, 44) !in 8..payloadLength) return
                protocol = 58 // ICMPv6 Destination Unreachable / Port Unreachable.
                payload = ByteArray(8 + minOf(end, 1280 - 48))
                payload[0] = 1; payload[1] = 4
                packet.copyInto(payload, 8, 0, payload.size - 8)
                checksumField = 2
            }
            else -> return // No IPv6 extension-header parsing or flow state.
        }
        val reply = ByteArray(40 + payload.size)
        reply[0] = 0x60; put16(reply, 4, payload.size)
        reply[6] = protocol.toByte(); reply[7] = 64
        packet.copyInto(reply, 8, 24, 40); packet.copyInto(reply, 24, 8, 24)
        val pseudo = ByteArray(40 + payload.size)
        reply.copyInto(pseudo, 0, 8, 40)
        put32(pseudo, 32, payload.size); pseudo[39] = protocol.toByte()
        payload.copyInto(pseudo, 40)
        put16(payload, checksumField, checksum(pseudo, 0, pseudo.size))
        payload.copyInto(reply, 40)
        listener.writePacket(reply)
    }

    private fun parseIp(packet: ByteArray, length: Int): IpPacket? {
        if (length < 20 || packet.size < length || packet[0].toInt() ushr 4 and 0xf != 4) return null
        val headerLength = (packet[0].toInt() and 0xf) * 4
        if (headerLength < 20 || headerLength > 60 || length < headerLength) return null
        val total = u16(packet, 2)
        if (total < headerLength || total > length) return null
        val fragment = u16(packet, 6)
        if (fragment and 0x3fff != 0) return null // No fragment reassembly in this bounded engine.
        return IpPacket(i32(packet, 12), i32(packet, 16), packet[9].toInt() and 0xff, headerLength, 0, total)
    }

    private fun nextId(): Long = ids.incrementAndGet().toLong() and 0xffffffffL
    // Four bytes always produce an Inet4Address with a numeric host address.
    private fun address(value: Int): String = InetAddress.getByAddress(byteArrayOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()
    )).hostAddress!!

    companion object {
        private const val PROTOCOL_TCP = 6
        private const val PROTOCOL_ICMP = 1
        private const val PROTOCOL_UDP = 17
        private const val ICMP_DESTINATION_UNREACHABLE = 3
        private const val ICMP_PORT_UNREACHABLE = 3
        private const val SYN = 0x02
        private const val ACK = 0x10
        private const val RST = 0x04
        private const val PSH = 0x08
        private const val FIN = 0x01
        private const val IPV4_MAX = 65_535
        private const val MAX_TCP_FLOWS = 256
        private const val MAX_UDP_FLOWS = 256
        private const val MAX_TCP_PAYLOAD = 1400
        private const val MAX_UDP_PAYLOAD = 65_507
        private const val MAX_BUFFERED_TCP = 256 * 1024
        private const val MAX_PEER_WINDOW = 2 * 1024 * 1024
        private const val MAX_OOO_SEGMENTS = 16
        private const val MAX_OOO_BYTES = 32 * 1024
        private const val TCP_IDLE_MS = 120_000L
        private const val FIN_WAIT_MS = 10_000L
        private const val UDP_IDLE_MS = 45_000L
        private const val RETRANSMIT_MS = 1_000L
        private const val MAX_RETRIES = 5

        private fun now() = System.nanoTime() / 1_000_000L
        private fun receiveWindow(flow: TcpFlow) = minOf(if (flow.windowScalingEnabled) MAX_BUFFERED_TCP else 65_535,
            MAX_BUFFERED_TCP - flow.receiveBuffered - flow.outOfOrderBytes).coerceAtLeast(0)
        private fun seqBefore(a: Int, b: Int) = a - b < 0
        private fun seqAfter(a: Int, b: Int) = a - b > 0
        private fun seqAtOrAfter(a: Int, b: Int) = a == b || seqAfter(a, b)
        private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)
        private fun i32(b: ByteArray, o: Int) = (b[o].toInt() shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or
            ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)
        private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte() }
        private fun put32(b: ByteArray, o: Int, v: Int) { b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte(); b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte() }
        private fun checksum(bytes: ByteArray, offset: Int, length: Int): Int {
            var sum = 0L
            var i = offset
            while (i + 1 < offset + length) {
                sum += ((bytes[i].toInt() and 0xff) shl 8) or (bytes[i + 1].toInt() and 0xff)
                i += 2
            }
            if (i < offset + length) sum += (bytes[i].toInt() and 0xff) shl 8
            while (sum ushr 16 != 0L) sum = (sum and 0xffff) + (sum ushr 16)
            return sum.inv().toInt() and 0xffff
        }
        private fun transportChecksum(source: Int, destination: Int, protocol: Int, segment: ByteArray): Int {
            val pseudo = ByteArray(12 + segment.size)
            put32(pseudo, 0, source); put32(pseudo, 4, destination)
            pseudo[9] = protocol.toByte(); put16(pseudo, 10, segment.size)
            segment.copyInto(pseudo, 12)
            return checksum(pseudo, 0, pseudo.size)
        }
    }
}
