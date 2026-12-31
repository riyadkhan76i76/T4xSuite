package dev.t4xsuite.proxy

import dev.t4xsuite.core.GrpcFrame
import dev.t4xsuite.core.GrpcSession
import dev.t4xsuite.core.H2Event
import dev.t4xsuite.core.H2Head
import dev.t4xsuite.core.H2Session
import dev.t4xsuite.core.NativeProtocols
import dev.t4xsuite.core.ProtocolHeader
import dev.t4xsuite.core.ReactorSession
import dev.t4xsuite.core.SseItem
import dev.t4xsuite.core.SseSession
import dev.t4xsuite.core.WsDirection
import dev.t4xsuite.core.WsEvent
import dev.t4xsuite.core.WsSession
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.InetAddress
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLEngine
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import kotlin.concurrent.withLock

private const val H2_MAX_REQUEST_BODY = 16 * 1024 * 1024
/** A worker may wait on client flow control for this long before the stream is failed. */
private const val H2_STREAM_PROGRESS_NANOS = 120_000_000_000L
/** Read/copy staging for HTTP/2 DATA; native framing still slices to any smaller peer frame limit. */
private const val H2_IO_BUFFER_BYTES = 16 * 1024
/** Bounded per-connection coalescing batch before a wire write/flush. */
private const val H2_WRITE_BATCH_BYTES = 64 * 1024
/** Maximum delay before a partial batch is flushed so streaming stays low-latency. */
private const val H2_WRITE_FLUSH_DELAY_MS = 2L
/** Binary media chunks keep only a small History prefix instead of the full HTML/JSON capture. */
private const val MEDIA_CAPTURE_BYTES = 256L * 1024L
/** Cap buffered manual response interception bodies so large bundles stream directly without OOM/ANR. */
private const val MAX_INTERCEPT_BODY = 2 * 1024 * 1024

/** Live SSE/WebSocket detail log retained per History row, independent of the body prefix. */
private const val MAX_STREAM_LOG = MAX_SESSION_STREAM_LOG
private const val STREAM_LOG_TRUNCATED = "[stream log truncated]"

private class H2Pending(val id: Int, val head: H2Head) {
    val body = ByteArrayOutputStream()
    var complete = false
    var dispatched = false
}

/** One RFC 8441 extended CONNECT stream bridged to an HTTP/1.1 WebSocket origin. */
private class H2Tunnel(
    val streamId: Int,
    val origin: Socket,
    val clientToOrigin: WsSession,
    val originToClient: WsSession,
    val clientToOriginDeflate: WsDeflateCodec,
    val originToClientDeflate: WsDeflateCodec
) {
    val outbound = java.util.concurrent.ArrayBlockingQueue<ByteArray>(64)
    /** Client DATA queued for the single reader-thread WsSession owner. */
    val inbound = java.util.concurrent.ArrayBlockingQueue<ByteArray>(64)
    val aborted = java.util.concurrent.atomic.AtomicBoolean(false)
    val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Live History row for decoded frame logging; assigned once the upgrade succeeds. */
    @Volatile var row: ProxyExchange? = null
}
/** Signals that a stream or its whole connection was cancelled while a worker was waiting. */
private class H2StreamAbortedException : IOException("HTTP/2 stream aborted")
private class UpstreamH2GoawayException(val streamId: Int, val lastStreamId: Int, val errorCode: Int) :
    IOException("Upstream HTTP/2 GOAWAY last=$lastStreamId stream=$streamId code=$errorCode")
private class UpstreamH2ResetException(val errorCode: Int) : IOException("Upstream HTTP/2 reset code=$errorCode")
private class UpstreamH2StaleException(cause: Throwable?) :
    IOException("Upstream HTTP/2 connection failed", cause)

/** Per-stream upstream H2 flow-control queue cap; strictly below the native 1 MiB connection window. */
private const val UPSTREAM_H2_STREAM_QUEUE_BYTES = 256 * 1024
private const val UPSTREAM_H2_STREAM_QUEUE_EVENTS = 1024
private const val UPSTREAM_H2_STREAM_QUEUE_HEADERS = 16
private const val UPSTREAM_H2_WINDOW_FLUSH_BYTES = 32 * 1024
private const val UPSTREAM_H2_NONSTREAMING_TIMEOUT_MS = 15_000
private const val UPSTREAM_H2_STREAMING_TIMEOUT_MS = 75_000
private const val UPSTREAM_H2_BODY_CHUNK = 16 * 1024

internal sealed interface UpstreamH2QueuedEvent {
    data class Headers(val headers: List<ProtocolHeader>) : UpstreamH2QueuedEvent
    data class Data(val payload: ByteArray, val flowLength: Int) : UpstreamH2QueuedEvent {
        val chargedBytes = maxOf(flowLength, payload.size)
    }
    object End : UpstreamH2QueuedEvent
    data class Trailers(val headers: List<ProtocolHeader>) : UpstreamH2QueuedEvent
}

/** Access under the stream's queueLock. Trailers and End have two reserved slots. */
internal class UpstreamH2ResponseQueue {
    private val events = ArrayDeque<UpstreamH2QueuedEvent>()
    private var queuedHeaders = 0
    private var terminalQueued = 0
    var queuedBytes = 0
        private set

    fun isEmpty() = events.isEmpty()

    fun offer(event: UpstreamH2QueuedEvent): Boolean {
        when (event) {
            is UpstreamH2QueuedEvent.Data -> {
                if (events.size >= UPSTREAM_H2_STREAM_QUEUE_EVENTS ||
                    event.chargedBytes > UPSTREAM_H2_STREAM_QUEUE_BYTES - queuedBytes) return false
                queuedBytes += event.chargedBytes
            }
            is UpstreamH2QueuedEvent.Headers -> {
                if (events.size >= UPSTREAM_H2_STREAM_QUEUE_EVENTS ||
                    queuedHeaders >= UPSTREAM_H2_STREAM_QUEUE_HEADERS) return false
                queuedHeaders++
            }
            UpstreamH2QueuedEvent.End, is UpstreamH2QueuedEvent.Trailers -> {
                if (terminalQueued >= 2) return false
                terminalQueued++
            }
        }
        events.addLast(event)
        return true
    }

    fun poll(): UpstreamH2QueuedEvent? {
        val event = events.removeFirstOrNull() ?: return null
        when (event) {
            is UpstreamH2QueuedEvent.Data -> queuedBytes -= event.chargedBytes
            is UpstreamH2QueuedEvent.Headers -> queuedHeaders--
            UpstreamH2QueuedEvent.End, is UpstreamH2QueuedEvent.Trailers -> terminalQueued--
        }
        return event
    }

    fun clear() {
        events.clear()
        queuedBytes = 0
        queuedHeaders = 0
        terminalQueued = 0
    }
}

private class UpstreamH2Stream(val streamId: Int) {
    val queueLock = java.util.concurrent.locks.ReentrantLock()
    val queueCondition = queueLock.newCondition()
    val queue = UpstreamH2ResponseQueue()
    @Volatile var cancelled = false
    @Volatile var failed = false
    @Volatile var resetSent = false
    @Volatile var streaming = false
    @Volatile var terminal: Throwable? = null
    @Volatile var discardQueued = false
}

private class UpstreamH2RequestBody(val headers: List<ProtocolHeader>, val body: ByteArray)

private val upstreamH2FlushExecutor = ThreadPoolExecutor(8, 8, 30L, TimeUnit.SECONDS,
    java.util.concurrent.LinkedBlockingQueue<Runnable>(),
    ThreadFactory { task -> Thread(task, "t4xsuite-h2-upstream-flush").apply { isDaemon = true } }).apply {
    allowCoreThreadTimeOut(true)
}
/** RFC 9113 connection-specific field names the HTTP/2 sender never forwards. */
internal val H2_HOP = setOf("connection", "proxy-connection", "keep-alive", "transfer-encoding", "upgrade")

/** Body-capable methods whose empty body may legitimately carry an explicit zero length. */
internal val H2_BODY_METHODS = setOf("POST", "PUT", "PATCH")

/** Normalized upstream HTTP/2 pool key. Distinct hosts and SNIs never coalesce. */
internal class UpstreamH2Key(scheme: String, host: String, port: Int, sni: String?) {
    val scheme: String = scheme.lowercase(Locale.ROOT)
    val host: String = host.lowercase(Locale.ROOT)
    val port: Int = port
    val sni: String? = sni?.lowercase(Locale.ROOT)

    override fun equals(other: Any?): Boolean =
        other is UpstreamH2Key && scheme == other.scheme && host == other.host &&
            this.port == other.port && sni == other.sni

    override fun hashCode(): Int {
        var result = scheme.hashCode()
        result = 31 * result + host.hashCode()
        result = 31 * result + port
        result = 31 * result + (sni?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String = "UpstreamH2Key($scheme,$host,$port,$sni)"
}

/** One reusable upstream HTTP/2 connection's pure state. */
internal class UpstreamH2PoolEntry(
    val key: UpstreamH2Key,
    val createdNanos: Long,
    var peerMaxStreams: Int? = null,
    val fallbackCap: Int = UpstreamH2PoolState.DEFAULT_FALLBACK_CAP,
    var lastUsedNanos: Long = createdNanos
) {
    var draining: Boolean = false
    var closed: Boolean = false
    var exhausted: Boolean = false
    var receivedGoawayLastId: Int? = null
    var nextStreamId: Int = 1
    var activeStreams: Set<Int> = emptySet()
}

internal data class UpstreamH2GoawayPartition(val unprocessed: Set<Int>, val inFlight: Set<Int>)

internal data class UpstreamH2DialReservation(val id: Long, val key: UpstreamH2Key)

/**
 * Pure zero-I/O upstream HTTP/2 pool state and retry/selection rules. It owns no sockets,
 * threads, clocks or timers; callers pass explicit nanosecond timestamps and perform I/O.
 */
internal class UpstreamH2PoolState(
    val maxConnectionsPerKey: Int = 2,
    val maxTotalConnections: Int = 32,
    val idleTtlMs: Long = 60_000L,
    val fallbackCap: Int = DEFAULT_FALLBACK_CAP
) {
    companion object {
        const val DEFAULT_MAX_CONNECTIONS_PER_KEY = 2
        const val DEFAULT_MAX_TOTAL_CONNECTIONS = 32
        const val DEFAULT_IDLE_TTL_MS = 60_000L
        const val DEFAULT_FALLBACK_CAP = 32
    }

    internal val entries = ArrayList<UpstreamH2PoolEntry>()
    private val reservations = LinkedHashMap<Long, UpstreamH2DialReservation>()
    private var nextReservationId = 1L
    internal val maxDrainingPerKey = 2
    internal val maxTotalDraining = 16

    internal val inFlightDials: List<UpstreamH2DialReservation> get() = reservations.values.toList()

    private fun liveEntries() = entries.filter { !it.closed }

    private fun usable(entry: UpstreamH2PoolEntry) =
        !entry.closed && !entry.draining && !entry.exhausted && entry.peerMaxStreams != 0

    internal fun connectionCount(key: UpstreamH2Key): Int =
        liveEntries().count { it.key == key && usable(it) } + reservations.values.count { it.key == key }

    internal fun totalConnectionCount(): Int = liveEntries().count(::usable) + reservations.size

    internal fun drainingCount(key: UpstreamH2Key): Int = liveEntries().count { it.key == key && !usable(it) }
    internal fun totalDrainingCount(): Int = liveEntries().count { !usable(it) }

    internal fun effectiveMaxStreams(entry: UpstreamH2PoolEntry): Int {
        val cap = entry.fallbackCap.coerceAtLeast(0)
        val peer = entry.peerMaxStreams ?: return cap
        if (peer <= 0) return 0
        return minOf(peer, cap)
    }

    internal fun canAcceptNewStream(entry: UpstreamH2PoolEntry): Boolean {
        if (entry.closed || entry.draining || entry.exhausted) return false
        if (entry.nextStreamId < 0 || entry.nextStreamId % 2 == 0) return false
        return entry.activeStreams.size < effectiveMaxStreams(entry)
    }

    /** Odd stream IDs only; issuing Int.MAX_VALUE marks the entry exhausted without +2 overflow. */
    internal fun allocateStreamId(entry: UpstreamH2PoolEntry, nowNanos: Long = entry.lastUsedNanos): Int? {
        if (!canAcceptNewStream(entry)) return null
        val id = entry.nextStreamId
        if (id > Int.MAX_VALUE - 2) {
            entry.exhausted = true
            entry.draining = true
        } else {
            entry.nextStreamId = id + 2
        }
        entry.activeStreams = entry.activeStreams + id
        entry.lastUsedNanos = maxOf(entry.lastUsedNanos, nowNanos)
        return id
    }

    internal fun releaseStream(entry: UpstreamH2PoolEntry, streamId: Int, nowNanos: Long = entry.lastUsedNanos) {
        entry.activeStreams = entry.activeStreams - streamId
        entry.lastUsedNanos = maxOf(entry.lastUsedNanos, nowNanos)
    }

    internal fun select(key: UpstreamH2Key, nowNanos: Long): UpstreamH2PoolEntry? {
        evictIdle(nowNanos)
        return entries.asSequence()
            .filter { it.key == key && canAcceptNewStream(it) }
            .minByOrNull { it.lastUsedNanos }
    }

    internal fun onGoaway(entry: UpstreamH2PoolEntry, lastStreamId: Int): UpstreamH2GoawayPartition {
        entry.draining = true
        val cutoff = minOf(entry.receivedGoawayLastId ?: lastStreamId, lastStreamId)
        entry.receivedGoawayLastId = cutoff
        val unprocessed = entry.activeStreams.filter { it > cutoff }.toSet()
        val inFlight = entry.activeStreams.filter { it <= cutoff }.toSet()
        return UpstreamH2GoawayPartition(unprocessed, inFlight)
    }

    internal fun evictIdle(nowNanos: Long): List<UpstreamH2PoolEntry> {
        val ttlNanos = idleTtlMs.coerceAtLeast(0L) * 1_000_000L
        val removed = ArrayList<UpstreamH2PoolEntry>()
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val expired = entry.activeStreams.isEmpty() && nowNanos >= entry.lastUsedNanos &&
                nowNanos - entry.lastUsedNanos >= ttlNanos
            if (entry.activeStreams.isEmpty() && (entry.closed || expired)) {
                iterator.remove()
                removed += entry
            }
        }
        return removed
    }

    private fun lruIdleCandidate(key: UpstreamH2Key? = null): UpstreamH2PoolEntry? =
        entries.asSequence()
            .filter { !it.closed && it.activeStreams.isEmpty() && (key == null || it.key == key) }
            .minByOrNull { it.lastUsedNanos }

    /** Evicts the least-recently-used idle connection, never one with active streams. */
    internal fun evictLruIdle(): UpstreamH2PoolEntry? {
        val victim = lruIdleCandidate() ?: return null
        entries.remove(victim)
        return victim
    }

    /**
     * Reserves an in-flight cold-dial slot. Usable entries and reservations count toward
     * per-key/total limits; only idle entries may be LRU-evicted to make room.
     */
    internal fun reserveDial(key: UpstreamH2Key, nowNanos: Long): UpstreamH2DialReservation? {
        if (maxConnectionsPerKey <= 0 || maxTotalConnections <= 0) return null
        evictIdle(nowNanos)
        entries.removeAll { it.activeStreams.isEmpty() && !usable(it) }
        if (drainingCount(key) >= maxDrainingPerKey || totalDrainingCount() >= maxTotalDraining) return null
        while (connectionCount(key) >= maxConnectionsPerKey) {
            val victim = lruIdleCandidate(key) ?: return null
            entries.remove(victim)
        }
        while (totalConnectionCount() >= maxTotalConnections) {
            val victim = lruIdleCandidate() ?: return null
            entries.remove(victim)
        }
        val reservation = UpstreamH2DialReservation(nextReservationId++, key)
        reservations[reservation.id] = reservation
        return reservation
    }

    /**
     * Releases [reservationId] when supplied, then reports whether adding a completed cold dial
     * would exceed a limit. Existing healthy entries are never evicted by this check.
     */
    internal fun shouldDiscardExcessDial(key: UpstreamH2Key, reservationId: Long? = null): Boolean {
        if (reservationId != null) reservations.remove(reservationId)
        return connectionCount(key) >= maxConnectionsPerKey ||
            totalConnectionCount() >= maxTotalConnections
    }

    internal fun shouldDiscardExcessDial(reservation: UpstreamH2DialReservation): Boolean =
        shouldDiscardExcessDial(reservation.key, reservation.id)

    /** Completes a dial, releasing its reservation; null means discard cleanly without eviction. */
    internal fun finishDial(reservation: UpstreamH2DialReservation, peerMaxStreams: Int?,
                            nowNanos: Long): UpstreamH2PoolEntry? {
        if (reservations.remove(reservation.id) == null) return null
        if (connectionCount(reservation.key) >= maxConnectionsPerKey ||
            totalConnectionCount() >= maxTotalConnections) return null
        val entry = UpstreamH2PoolEntry(reservation.key, nowNanos, peerMaxStreams, fallbackCap)
        entries += entry
        return entry
    }
}

/** Pool only verified HTTPS h2 hop with a fully buffered body and no RFC 8441 extended CONNECT. */
internal fun canPool(scheme: String, alpn: String?, hasBufferedBody: Boolean, isExtendedConnect: Boolean): Boolean =
    scheme == "https" && alpn == "h2" && hasBufferedBody && !isExtendedConnect

/** GOAWAY-unprocessed requests may be retried once only before any header bytes were sent. */
internal fun canRetryGoawayUnprocessed(headersSent: Boolean, bodyInMemory: Boolean, retryCount: Int): Boolean =
    !headersSent && bodyInMemory && retryCount == 0

/** Only REFUSED_STREAM (7) is retryable once before headers with an in-memory body. */
internal fun canRetryReset(errorCode: Int, headersSent: Boolean, bodyInMemory: Boolean, retryCount: Int): Boolean =
    errorCode == 7 && !headersSent && bodyInMemory && retryCount == 0

private val H2_STALE_IO_RETRY_METHODS = setOf("GET", "HEAD", "OPTIONS")

/** Stale reused-connection I/O may retry once only for safe idempotent methods before headers. */
internal fun canRetryStaleIo(method: String, reused: Boolean, headersSent: Boolean,
                             bodyInMemory: Boolean, retryCount: Int): Boolean =
    reused && !headersSent && bodyInMemory && retryCount == 0 &&
        method.uppercase(Locale.ROOT) in H2_STALE_IO_RETRY_METHODS

/** Connection-listed field names, which RFC 9113 forbids alongside the framing fields above. */
internal fun h2ConnectionTokens(fields: List<Pair<String, String>>): Set<String> =
    fields.filter { it.first.equals("connection", true) || it.first.equals("proxy-connection", true) }
        .flatMap { it.second.split(',') }
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() }
        .toSet()

/** RFC 9113 request fields: no empty names, hop-by-hop or connection-listed fields, TE only for trailers. */
internal fun h2RequestFields(fields: List<Pair<String, String>>): List<Pair<String, String>> {
    val listed = h2ConnectionTokens(fields)
    return fields.filter { (name, value) ->
        val lower = name.trim().lowercase(Locale.ROOT)
        lower.isNotEmpty() && lower !in H2_HOP && lower !in listed &&
            (lower != "te" || value.trim().equals("trailers", true))
    }
}

/** HTTP/2 response fields: drop connection-specific/listed fields and recompute any declared length. */
internal fun h2ResponseFields(status: Int, method: String, fields: List<Pair<String, String>>,
                              length: Long?): List<Pair<String, String>> {
    val listed = h2ConnectionTokens(fields)
    val declared = fields.singleOrNull { it.first.equals("content-length", true) }?.second?.toLongOrNull()
    val kept = fields.filterNot { (name, _) ->
        val lower = name.trim().lowercase(Locale.ROOT)
        lower.isEmpty() || lower in H2_HOP || lower in listed || lower == "content-length" ||
            lower == "te"
    }
    val noBody = method.equals("HEAD", true) || status in 100..199 || status == 204 || status == 304
    // HEAD/304 keep the representation length the origin declared; 1xx/204 must not carry one.
    val output = when {
        status in 100..199 || status == 204 -> null
        noBody -> declared
        length != null && length >= 0 -> length
        else -> null
    }
    return if (output == null) kept else kept + ("Content-Length" to output.toString())
}

/**
 * History label for a completed exchange: an application protocol that owns the
 * connection replaces the negotiated transport, which stays HTTP/1.1 or HTTP/2.
 */
internal fun historyProtocol(transport: String, contentType: String?): String {
    val media = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return when {
        media == "text/event-stream" -> "SSE"
        media.startsWith("application/grpc") -> "gRPC"
        else -> transport
    }
}

/** Case-insensitive binary-media classifier for video/audio bodies and googlevideo CDN hosts. */
internal fun isStreamingMedia(contentType: String?, host: String?): Boolean {
    val media = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (media.startsWith("video/") || media.startsWith("audio/")) return true
    return host?.lowercase(Locale.ROOT)?.endsWith(".googlevideo.com") == true
}

/** Media, SSE and chunked entities stream: they get the long read timeout and the small History cap. */
internal fun isStreamingResponse(contentType: String?, transferEncoding: String?, host: String?): Boolean {
    if (transferEncoding != null) return true
    val media = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return media == "text/event-stream" || isStreamingMedia(contentType, host)
}

/** IPv4 addresses from a fresh resolution, used only after an all-IPv6 candidate set failed. */
internal fun ipv4FallbackAddresses(addresses: Array<InetAddress>): List<InetAddress> =
    addresses.filterIsInstance<Inet4Address>().distinct()

/** One bounded History log line per decoded SSE item. */
internal fun sseLogLine(item: SseItem): String = when (item) {
    is SseItem.Comment -> "[SSE] comment: ${item.text.take(512)}"
    is SseItem.Event -> buildString {
        append("[SSE] event")
        item.eventType?.let { append(" type=").append(it.take(128)) }
        item.id?.let { append(" id=").append(it.take(128)) }
        item.retryMs?.let { append(" retry=").append(it) }
        append(" data=").append(item.data.take(512).replace("\n", "\\n"))
    }
    is SseItem.Failure -> "[SSE] decode stopped: ${item.message.take(256)}"
}

/** Transport-only retry guard: trust, interruption and Stop failures are terminal. */
private fun ipv4RetryAllowed(candidates: List<InetAddress>, failure: Throwable, active: () -> Boolean): Boolean {
    if (candidates.isEmpty() || candidates.any { it is Inet4Address }) return false
    if (!active() || Thread.currentThread().isInterrupted || failure is java.io.InterruptedIOException) return false
    val causes = generateSequence<Throwable>(failure) { it.cause }.take(32).toList()
    if (causes.any { it is java.security.GeneralSecurityException || it is javax.net.ssl.SSLPeerUnverifiedException }) return false
    if (failure is javax.net.ssl.SSLHandshakeException &&
        causes.none { it is SocketTimeoutException || it is java.net.SocketException || it is EOFException }) return false
    return true
}

/** Retries an IPv6-only failure set with IPv4 addresses resolved later, never after IPv4 already failed. */
internal fun connectWithIpv4Fallback(candidates: List<InetAddress>, fallback: () -> List<InetAddress>,
    port: Int, initial: Socket, open: () -> Socket, close: (Socket) -> Unit,
    active: () -> Boolean): Socket {
    try {
        return connectUpstreamAddresses(candidates, port, initial, open, close, active)
    } catch (failure: Throwable) {
        if (!ipv4RetryAllowed(candidates, failure, active)) throw failure
        val v4 = ipv4FallbackAddresses(fallback().toTypedArray())
        if (v4.isEmpty()) throw failure
        return connectUpstreamAddresses(v4, port, open(), open, close, active)
    }
}

/** Same IPv4 fallback for verified TLS: trust failures are terminal, not retried here. */
internal fun connectInspectedWithIpv4Fallback(candidates: List<InetAddress>, fallback: () -> List<InetAddress>,
    port: Int, initial: Socket, open: () -> Socket, close: (Socket) -> Unit, active: () -> Boolean,
    handshake: (Socket, Int) -> Socket): Socket {
    try {
        return connectInspectedAddresses(candidates, port, initial, open, close, active, handshake)
    } catch (failure: Throwable) {
        if (!ipv4RetryAllowed(candidates, failure, active)) throw failure
        val v4 = ipv4FallbackAddresses(fallback().toTypedArray())
        if (v4.isEmpty()) throw failure
        return connectInspectedAddresses(v4, port, open(), open, close, active, handshake)
    }
}


/**
 * Socket facade that replays one already-peeked byte to JSSE. The wrapped
 * stream is a PushbackInputStream over the real client socket.
 */
private class PrefixedSocket(
    private val delegate: Socket,
    private val prefixedInput: InputStream
) : Socket() {
    override fun getInputStream(): InputStream = prefixedInput
    override fun getOutputStream() = delegate.getOutputStream()
    override fun close() = delegate.close()
    override fun isClosed(): Boolean = delegate.isClosed
    override fun isConnected(): Boolean = delegate.isConnected
    override fun isBound(): Boolean = delegate.isBound
    override fun getInetAddress(): InetAddress = delegate.inetAddress
    override fun getPort(): Int = delegate.port
    override fun getLocalAddress(): InetAddress = delegate.localAddress
    override fun getLocalPort(): Int = delegate.localPort
    override fun getRemoteSocketAddress() = delegate.remoteSocketAddress
    override fun getLocalSocketAddress() = delegate.localSocketAddress
    override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
    override fun getSoTimeout(): Int = delegate.soTimeout
    override fun setTcpNoDelay(on: Boolean) { delegate.tcpNoDelay = on }
    override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay
    override fun setSoLinger(on: Boolean, linger: Int) = delegate.setSoLinger(on, linger)
    override fun getSoLinger(): Int = delegate.soLinger
    override fun setKeepAlive(on: Boolean) { delegate.keepAlive = on }
    override fun getKeepAlive(): Boolean = delegate.keepAlive
    override fun setReceiveBufferSize(size: Int) { delegate.receiveBufferSize = size }
    override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize
    override fun setSendBufferSize(size: Int) { delegate.sendBufferSize = size }
    override fun getSendBufferSize(): Int = delegate.sendBufferSize
    override fun setTrafficClass(value: Int) { delegate.trafficClass = value }
    override fun getTrafficClass(): Int = delegate.trafficClass
    override fun setReuseAddress(on: Boolean) { delegate.reuseAddress = on }
    override fun getReuseAddress(): Boolean = delegate.reuseAddress
    override fun shutdownInput() = delegate.shutdownInput()
    override fun shutdownOutput() = delegate.shutdownOutput()
    override fun toString(): String = delegate.toString()
}

private fun randomWebSocketKey(): String {
    val bytes = ByteArray(16)
    java.security.SecureRandom().nextBytes(bytes)
    return java.util.Base64.getEncoder().encodeToString(bytes)
}


/**
 * ALPN is advisory. A null, empty or unknown value (pre-handshake, refused
 * negotiation or an older peer) stays on the HTTP/1.1 path instead of throwing.
 */
internal fun selectedHttpProtocol(protocol: String?): String =
    if (protocol != null && protocol.equals("h2", ignoreCase = true)) "h2" else "http/1.1"

/** Keep resolver order within each family and retain IPv6-only/NAT64 destinations. */
internal fun ipv4FirstAddresses(addresses: Array<InetAddress>): List<InetAddress> =
    addresses.sortedBy { if (it is Inet4Address) 0 else 1 }

/** A post-DNS budget shared by staggered attempts; callers own protection and registration. */
internal fun connectUpstreamAddresses(candidates: List<InetAddress>, port: Int, initial: Socket,
    open: () -> Socket, close: (Socket) -> Unit, active: () -> Boolean): Socket {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    if (candidates.size <= 1) {
        try {
            if (!active()) throw IOException("Proxy stopped")
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val address = candidates.firstOrNull() ?: throw IOException("No upstream address")
            initial.connect(InetSocketAddress(address, port), 8_000)
            if (!active()) throw IOException("Proxy stopped")
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            return initial
        } catch (error: Throwable) { close(initial); throw error }
    }
    val lock = java.lang.Object()
    val owned = mutableListOf(initial)
    val threads = mutableListOf<Thread>()
    var winner: Socket? = null
    var delivered: Socket? = null
    var finished = false
    var inFlight = 0
    var next = 0
    var launchAt = System.nanoTime()
    var failure: IOException = IOException("No upstream address")
    var failureIndex = -1
    try {
        while (true) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            if (!active()) throw IOException("Proxy stopped")
            synchronized(lock) {
                winner?.let { delivered = it; return it }
                val now = System.nanoTime()
                if (now >= deadline || next == candidates.size && inFlight == 0) throw failure
                if (next < candidates.size && inFlight < 4 && now >= launchAt) {
                    val index = next++
                    val socket = if (index == 0) initial else open().also { owned.add(it) }
                    inFlight++
                    launchAt = now + TimeUnit.MILLISECONDS.toNanos(250)
                    val thread = Thread({
                        var connected = false
                        try {
                            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                            if (remaining <= 0) throw SocketTimeoutException("Upstream connect timed out")
                            socket.connect(InetSocketAddress(candidates[index], port), remaining.toInt().coerceAtLeast(1))
                            synchronized(lock) {
                                if (!finished && winner == null && active()) { winner = socket; connected = true }
                            }
                        } catch (error: IOException) {
                            synchronized(lock) { if (index > failureIndex) { failure = error; failureIndex = index } }
                        } finally {
                            if (!connected) close(socket)
                            synchronized(lock) { inFlight--; lock.notifyAll() }
                        }
                    }, "t4xsuite-connect").apply { isDaemon = true }
                    threads.add(thread); thread.start()
                } else {
                    val untilLaunch = if (next < candidates.size && inFlight < 4) launchAt - now else deadline - now
                    lock.wait(minOf(50L, TimeUnit.NANOSECONDS.toMillis(minOf(deadline - now, untilLaunch))).coerceAtLeast(1))
                }
            }
        }
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw java.io.InterruptedIOException("Upstream connect interrupted")
    } finally {
        synchronized(lock) { finished = true }
        owned.filter { it !== delivered }.forEach(close)
        threads.forEach { it.interrupt() }
    }
}

private val tlsDeadlines = java.util.concurrent.ScheduledThreadPoolExecutor(1,
    ThreadFactory { task -> Thread(task, "t4xsuite-tls-deadline").apply { isDaemon = true } }).apply {
    removeOnCancelPolicy = true
}

/** Shared delayed flush for small HTTP/2 batches; cancelled per batch/connection. */
private val h2FlushDeadlines = java.util.concurrent.ScheduledThreadPoolExecutor(1,
    ThreadFactory { task -> Thread(task, "t4xsuite-h2-flush").apply { isDaemon = true } }).apply {
    removeOnCancelPolicy = true
}

/** All retries finish before HTTP is written. Trust/protocol failures are terminal. */
internal fun connectInspectedAddresses(candidates: List<InetAddress>, port: Int, initial: Socket,
    open: () -> Socket, close: (Socket) -> Unit, active: () -> Boolean,
    handshake: (Socket, Int) -> Socket): Socket {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    var failure: IOException = IOException("No upstream address")
    try {
        for ((index, address) in candidates.take(3).withIndex()) {
            if (!active()) throw IOException("Proxy stopped")
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).toInt()
            if (remaining <= 0) throw SocketTimeoutException("Upstream TLS connection timed out")
            val raw = if (index == 0) initial else open()
            var result: Socket? = null
            val expired = java.util.concurrent.atomic.AtomicBoolean()
            val timeout = tlsDeadlines.schedule({ expired.set(true); close(raw) }, remaining.toLong(), TimeUnit.MILLISECONDS)
            try {
                raw.connect(InetSocketAddress(address, port), remaining)
                val handshakeMs = minOf(6_000, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).toInt())
                if (handshakeMs <= 0) throw SocketTimeoutException("Upstream TLS connection timed out")
                val handshakeTimeout = tlsDeadlines.schedule({ expired.set(true); close(raw) }, handshakeMs.toLong(), TimeUnit.MILLISECONDS)
                try { result = handshake(raw, handshakeMs) } finally { handshakeTimeout.cancel(false) }
                if (expired.get() || System.nanoTime() >= deadline) throw SocketTimeoutException("Upstream TLS connection timed out")
                if (!active()) throw IOException("Proxy stopped")
                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                result.soTimeout = 15_000
                return result
            } catch (error: IOException) {
                close(result ?: raw)
                // Inspect the complete cause chain before classifying transport errors.
                val causes = generateSequence<Throwable>(error) { it.cause }.take(32).toList()
                if (causes.any { it is java.security.GeneralSecurityException || it is javax.net.ssl.SSLPeerUnverifiedException } ||
                    error is javax.net.ssl.SSLHandshakeException && causes.none { it is SocketTimeoutException || it is java.net.SocketException || it is EOFException }) throw error
                if (!expired.get() && causes.none { it is SocketTimeoutException || it is java.net.SocketException || it is EOFException }) throw error
                failure = if (expired.get()) SocketTimeoutException("Upstream TLS handshake timed out") else error
            } catch (error: Throwable) {
                close(result ?: raw)
                throw error
            } finally { timeout.cancel(false) }
        }
        throw failure
    } catch (error: Throwable) { close(initial); throw error }
}

/** First-party apexes whose rotating subdomains may share one wildcard leaf certificate. */
private val SAFE_WILDCARD_PARENTS = setOf(
    "googlevideo.com", "ytimg.com", "ggpht.com", "gvt1.com", "gvt2.com", "gstatic.com",
    "googleapis.com", "youtube.com", "fbcdn.net", "cdninstagram.com", "tiktokcdn.com",
    "nflxvideo.net", "twimg.com", "ttvnw.net"
)

/** Strict dotted-quad check that never performs a name lookup. */
private fun isIpv4LeafHost(value: String): Boolean {
    val parts = value.split('.')
    if (parts.size != 4) return false
    return parts.all { it.isNotEmpty() && it.length <= 3 && it.all { ch -> ch in '0'..'9' } && it.toInt() <= 255 }
}

/**
 * Maps an inspection host to its certificate identity without any DNS lookup. Rotating subdomains
 * of the explicit first-party [SAFE_WILDCARD_PARENTS] allowlist collapse to one wildcard so they
 * share a cached server context; apexes, deeper labels, shared CDNs, public suffixes and IP
 * literals stay exact.
 */
internal fun leafCertificateHost(host: String): String {
    var clean = host.trim()
    if (clean.startsWith("[")) clean = clean.substring(1)
    if (clean.endsWith("]")) clean = clean.substring(0, clean.length - 1)
    if (clean.endsWith(".")) clean = clean.substring(0, clean.length - 1)
    clean = clean.lowercase(Locale.ROOT)
    if (clean.isEmpty() || clean.contains(':') || clean.contains('*') || clean.contains("..") ||
        clean.any { it.isWhitespace() } || isIpv4LeafHost(clean)) return clean
    val firstDot = clean.indexOf('.')
    if (firstDot <= 0) return clean
    val parent = clean.substring(firstDot + 1)
    return if (parent in SAFE_WILDCARD_PARENTS) "*.$parent" else clean
}

private const val LEAF_KEY_ALIAS = "leaf"

/** In-memory server key manager for one inspected leaf; avoids a per-host PKCS12 KeyStore. */
private class LeafKeyManager(
    private val chain: Array<X509Certificate>,
    private val privateKey: PrivateKey
) : X509ExtendedKeyManager() {
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(LEAF_KEY_ALIAS)
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
        if (keyType != null && keyType.equals(privateKey.algorithm, ignoreCase = true)) LEAF_KEY_ALIAS else null
    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
        if (keyType != null && keyType.equals(privateKey.algorithm, ignoreCase = true)) LEAF_KEY_ALIAS else null
    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        if (alias == LEAF_KEY_ALIAS) chain.clone() else null
    override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == LEAF_KEY_ALIAS) privateKey else null
}

/** Builds one browser-facing server SSLContext for an issued leaf, capping its server session cache. */
internal fun buildLeafServerContext(caCertificate: X509Certificate, leaf: CertificateAuthorityCore.Identity): SSLContext {
    val context = SSLContext.getInstance("TLS")
    context.init(arrayOf(LeafKeyManager(arrayOf(leaf.certificate, caCertificate), leaf.pair.private)), null, null)
    context.serverSessionContext?.let { it.sessionCacheSize = 16; it.sessionTimeout = 300 }
    return context
}

/** Explicit browser-only local HTTP proxy; HTTPS decryption is disabled unless configured with a generated CA. */
class LocalProxy(private val listener: Listener, spoolDirectory: java.io.File? = null) {
    private val maxActiveClients = 128
    private val maxUploadBytes = 256L * 1024 * 1024
    private class UploadLimit : IOException("Request body too large")
    interface Listener {
        fun changed()
        fun waiting(request: InterceptedRequest)
        fun waiting(response: InterceptedResponse) = Unit
    }

    private val serial = AtomicLong()
    private val crlf = byteArrayOf(13, 10)
    private val headerName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private val statusLine = Regex("HTTP/1\\.[01] [1-5][0-9]{2}(?: [\\x20-\\x7E]*)?")
    private val runningFlag = AtomicReference(false)
    private val historyLock = Any()
    private var history = ExchangeHistory()
    private var lastStreamNotify = 0L
    private val bodySpool = spoolDirectory?.let(::HistoryBodySpool)
    @Volatile var historyGeneration = 0L
        private set
    private val pending = ArrayBlockingQueue<InterceptedRequest>(16)
    private val requestQueueLock = Any()
    // Shared by both admissions, all decisions, bulk snapshots and request numbering.
    private var requestQueueSequence = 0
    private val pendingResponses = ArrayBlockingQueue<InterceptedResponse>(16)
    private val clients = java.util.Collections.synchronizedSet(mutableSetOf<Socket>())
    private val sockets = java.util.Collections.synchronizedSet(mutableSetOf<Socket>())
    private val upstreamH2Pool = UpstreamH2Pool()
    @Volatile private var io = ioPool()
    @Volatile private var tunnelIo = tunnelPool()
    private val leafContexts = object : LinkedHashMap<String, SSLContext>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SSLContext>?) = size > 256
    }
    /** Single-flight builders keyed like [leafContexts]; touched only under `synchronized(leafContexts)`. */
    private val inFlightLeafContexts = HashMap<String, CompletableFuture<SSLContext>>()
    private var leafCacheEpoch = 0L
    /** Shared per-CA leaf key, independent of [leafContexts]; never take this lock with the cache lock. */
    private val leafKeyLock = Any()
    private var leafKeyCa: X509Certificate? = null
    private var leafKeyPair: KeyPair? = null
    @Volatile private var acceptor = Executors.newSingleThreadExecutor(daemon("t4xsuite-listener"))
    @Volatile private var server: ServerSocket? = null
    @Volatile var interceptHttp: Boolean = false
        private set
    @Volatile var interceptResponses: Boolean = false
        private set
    @Volatile var tlsInspection: Boolean = false
        private set
    @Volatile var matchReplaceRules: List<MatchReplaceRule> = emptyList()
    @Volatile var interceptRules: InterceptRuleConfig = InterceptRuleConfig().snapshot()
        set(value) { field = value.snapshot() }
    @Volatile private var caIdentity: CertificateAuthorityCore.Identity? = null
    @Volatile private var socketProtector: ((Socket) -> Boolean)? = null
    /** One-shot lookup keyed by the reactor's outbound loopback source port. */
    @Volatile var sessionLookup: ((Int) -> ReactorSession?)? = null
    @Volatile var port: Int = 0
        private set
    val running: Boolean get() = runningFlag.get()

    /** Installs the active VPN's bypass hook for every new upstream socket. */
    fun setSocketProtector(protector: ((Socket) -> Boolean)?) {
        socketProtector = protector
    }

    @Synchronized fun start(inspectionCa: CertificateAuthorityCore.Identity? = null) {
        if (running) return
        if (io.isShutdown) io = ioPool()
        if (tunnelIo.isShutdown) tunnelIo = tunnelPool()
        if (acceptor.isShutdown) acceptor = Executors.newSingleThreadExecutor(daemon("t4xsuite-listener"))
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress("127.0.0.1", 0), 64)
        server = socket
        port = socket.localPort
        synchronized(leafContexts) {
            leafCacheEpoch++
            leafContexts.clear()
            inFlightLeafContexts.clear()
            caIdentity = inspectionCa
        }
        tlsInspection = inspectionCa != null
        runningFlag.set(true)
        synchronized(historyLock) { history.clear(); historyGeneration++; bodySpool?.clearAsync() }
        val workers = io
        acceptor.submit {
            while (running && server === socket) {
                try {
                    val client = socket.accept()
                    val accepted = synchronized(clients) {
                        if (!running || server !== socket || clients.size >= maxActiveClients) false
                        else { trackSocket(client); clients.add(client); true }
                    }
                    if (!accepted) { reject(client); continue }
                    try {
                        workers.execute {
                            try { handle(client) }
                            finally { clients.remove(client); sockets.remove(client); runCatching { client.close() } }
                        }
                    } catch (_: RejectedExecutionException) {
                        clients.remove(client)
                        sockets.remove(client)
                        reject(client)
                    }
                } catch (_: Exception) {
                    if (running) listener.changed()
                }
            }
        }
        listener.changed()
    }

    @Synchronized fun stop() {
        if (!runningFlag.getAndSet(false)) return
        val oldServer = server
        server = null
        port = 0
        synchronized(requestQueueLock) {
            interceptHttp = false
            pending.toList().forEach { it.cancel() }
            interceptResponses = false
            pendingResponses.toList().forEach { it.cancel() }
            requestQueueSequence = 0
        }
        val oldAcceptor = acceptor
        val oldIo = io
        val oldTunnelIo = tunnelIo
        io = ioPool()
        tunnelIo = tunnelPool()
        acceptor = Executors.newSingleThreadExecutor(daemon("t4xsuite-listener"))
        runCatching { upstreamH2Pool.closeAll() }
        val activeClients = synchronized(clients) { clients.toList().also { clients.clear() } }
        val openSockets = synchronized(sockets) { sockets.toList().also { sockets.clear() } }
        oldServer?.let { runCatching { it.close() } }
        Thread({
            (activeClients + openSockets).distinct().forEach { runCatching { it.close() } }
            oldAcceptor.shutdownNow()
            oldIo.shutdownNow()
            oldTunnelIo.shutdownNow()
        }, "t4xsuite-proxy-stop").apply { isDaemon = true; start() }
        interceptResponses = false
        tlsInspection = false
        synchronized(leafContexts) {
            leafCacheEpoch++
            leafContexts.clear()
            inFlightLeafContexts.clear()
            caIdentity = null
        }
        listener.changed()
    }

    fun setInterceptResponses(enabled: Boolean) {
        synchronized(requestQueueLock) {
            interceptResponses = enabled
            if (!enabled) pendingResponses.toList().forEach { it.continueOriginal() }
        }
        listener.changed()
    }

    fun setTlsInspection(enabled: Boolean, ca: CertificateAuthorityCore.Identity? = caIdentity) {
        if (enabled && ca == null) throw IllegalStateException("A generated CA is required")
        synchronized(leafContexts) {
            if (caIdentity !== ca) {
                leafCacheEpoch++
                leafContexts.clear()
                inFlightLeafContexts.clear()
            }
            caIdentity = ca
        }
        tlsInspection = enabled
        listener.changed()
    }


    fun setIntercept(enabled: Boolean) {
        synchronized(requestQueueLock) {
            interceptHttp = enabled
            if (!enabled) {
                pending.toList().forEach { it.continueOriginal() }
                requestQueueSequence = 0
            }
        }
        listener.changed()
    }

    fun history(): List<ProxyExchange> = synchronized(historyLock) { history.snapshot() }
    fun historyExchange(id: Long): ProxyExchange? = synchronized(historyLock) { history.find(id) }
    fun historyBytes(): Long = synchronized(historyLock) { history.retainedBytes }

    /** Metadata-only deletion shares the update lock; late capture/spool updates cannot reinsert it. */
    fun removeHistoryExchange(id: Long): Boolean {
        val removed = synchronized(historyLock) {
            history.removeById(id).also { if (it) historyGeneration++ }
        }
        if (removed) listener.changed()
        return removed
    }

    /** Called only after a whole session has been validated on the session worker. */
    fun restoreHistory(newestFirst: List<ProxyExchange>, expectedGeneration: Long): Int? {
        val restored = ExchangeHistory()
        newestFirst.asReversed().forEach { restored.add(it.copy(id = serial.incrementAndGet())) }
        val count = synchronized(historyLock) {
            if (historyGeneration != expectedGeneration) return null
            history = restored
            historyGeneration++
            history.snapshot().size
        }
        listener.changed()
        return count
    }
    /** FIFO enqueue order, independent of History's newest-first exchange IDs. */
    fun pending(): List<InterceptedRequest> = synchronized(requestQueueLock) { pending.toList() }
    fun pendingResponses(): List<InterceptedResponse> = synchronized(requestQueueLock) { pendingResponses.toList() }

    /** Fixed mixed snapshot. Admissions and individual decisions cannot interleave this batch. */
    fun resolveAllPaused(drop: Boolean): Int {
        val count = synchronized(requestQueueLock) {
            val requests = pending.toList()
            val responses = pendingResponses.toList()
            requests.forEach { if (drop) it.drop() else it.continueOriginal() }
            responses.forEach { if (drop) it.drop() else it.continueOriginal() }
            requestQueueSequence = 0
            requests.size + responses.size
        }
        listener.changed()
        return count
    }

    private fun removePendingResponse(response: InterceptedResponse) = synchronized(requestQueueLock) {
        pendingResponses.remove(response)
        Unit
    }

    private fun removePendingRequest(request: InterceptedRequest) = synchronized(requestQueueLock) {
        pending.remove(request)
        if (pending.isEmpty()) requestQueueSequence = 0
    }

    fun clearHistory() {
        synchronized(historyLock) { history.clear(); historyGeneration++; bodySpool?.clearAsync() }
        listener.changed()
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 15_000
            val peerPort = (client.remoteSocketAddress as? InetSocketAddress)?.port
            val redirected = peerPort?.let { sessionLookup?.invoke(it) }
            if (redirected != null) {
                handleRedirected(client, redirected)
                return
            }
            val input = client.getInputStream()
            val first = readHeader(input) ?: return
            if (first.size > PlainHttpRequest.MAX_HEAD) { respond(client, 431, "Request headers too large"); return }
            val line = first.toString(StandardCharsets.ISO_8859_1).substringBefore("\r\n")
            if (line.startsWith("CONNECT ")) {
                tunnel(client, first, line)
                return
            }
            val request = readRequest(input, "http", null, prefetched = first, client = client) ?: run { respond(client, 400, "Malformed or unsupported HTTP request"); return }
            persistent(client, request)
        } catch (_: UploadLimit) {
            runCatching { respond(client, 413, "Request body too large") }
        } catch (_: Exception) {
            runCatching { respond(client, 502, "Proxy connection failed") }
        }
    }

    /**
     * A TUN-redirected flow arrives without CONNECT. The reactor recorded the
     * original destination before dialing loopback, so repair the origin-form
     * HTTP request line, or drive the TLS path directly, using that record.
     */
    private fun handleRedirected(client: Socket, session: ReactorSession) {
        if (session.domain.isNullOrBlank() && isFakeDnsLiteral(session.originalHost)) {
            // The recorded destination is only a FakeDNS placeholder that lives in
            // this process; dialing it upstream would re-enter the TUN. Drop the
            // redirected client instead of creating a synthetic-IP loop.
            runCatching { client.close() }
            return
        }
        val host = session.domain?.takeIf { it.isNotBlank() } ?: session.originalHost
        if (session.originalPort == 443) {
            tunnelRedirected(client, host, session.originalPort)
            return
        }
        val input = PushbackInputStream(client.getInputStream(), 8)
        val first = input.read()
        if (first < 0) return
        input.unread(first)
        if (first == 0x16 || first == 0x80) {
            tunnelRedirected(PrefixedSocket(client, input), host, session.originalPort)
            return
        }
        val header = readHeader(input) ?: return
        if (header.size > PlainHttpRequest.MAX_HEAD) { respond(client, 431, "Request headers too large"); return }
        val rewritten = rewriteRedirectedHeader(header, redirectAuthority(session, host))
        val request = readRequest(input, "http", null, prefetched = rewritten, client = client)
            ?: run { respond(client, 400, "Malformed or unsupported HTTP request"); return }
        persistent(client, request)
    }

    /**
     * True when a redirected original destination is a FakeDNS placeholder
     * (`198.18.0.0/15` or `fd00:7434:78:1::/64`) rather than a routable
     * destination. Brackets and an IPv6 `%zone` suffix are stripped first.
     */
    private fun isFakeDnsLiteral(host: String): Boolean {
        var value = host.trim()
        if (value.startsWith("[")) value = value.substring(1)
        if (value.endsWith("]")) value = value.substring(0, value.length - 1)
        value = value.substringBefore('%')
        if (value.isEmpty()) return false
        parseIpv4Literal(value)?.let { return (it ushr 17) == (0xc6120000.toInt() ushr 17) }
        return ipv6PrefixIsFakeDns(value)
    }

    /** Strict dotted-quad parse returning the big-endian address or null; never performs name lookup. */
    private fun parseIpv4Literal(value: String): Int? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        var address = 0
        for (part in parts) {
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
            val octet = part.toInt()
            if (octet > 255) return null
            address = (address shl 8) or octet
        }
        return address
    }

    /**
     * FakeDNS IPv6 lives in `fd00:7434:0078:0001::/64`. Those leading hextets are
     * non-zero, so `::` can never elide them and they stay literal at the front.
     */
    private fun ipv6PrefixIsFakeDns(value: String): Boolean {
        if (!value.contains(':')) return false
        val groups = value.substringBefore("::").split(':')
        val prefix = intArrayOf(0xfd00, 0x7434, 0x0078, 0x0001)
        if (groups.size < prefix.size) return false
        for (index in prefix.indices) {
            val group = groups[index]
            if (group.isEmpty() || group.length > 4 || group.any { it !in "0123456789abcdefABCDEF" }) return false
            if (group.toInt(16) != prefix[index]) return false
        }
        return true
    }

    private fun redirectAuthority(session: ReactorSession, host: String): String {
        val literal = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return if (session.originalPort == 80) literal else "$literal:${session.originalPort}"
    }

    private fun rewriteRedirectedHeader(header: ByteArray, authority: String): ByteArray {
        val text = header.toString(StandardCharsets.ISO_8859_1)
        val end = text.indexOf("\r\n")
        if (end < 0) return header
        val parts = text.substring(0, end).split(' ')
        if (parts.size != 3 || !parts[1].startsWith("/")) return header
        return ("${parts[0]} http://$authority${parts[1]} ${parts[2]}" + text.substring(end))
            .toByteArray(StandardCharsets.ISO_8859_1)
    }

    private fun tunnelRedirected(client: Socket, host: String, port: Int) {
        val authority = if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
        val row = ProxyExchange(serial.incrementAndGet(), "CONNECT", authority.take(255), true, now(), ExchangeState.CONNECTED)
        add(row)
        val tunnelHistory = TunnelHistory(row.id)
        var upstream: Socket? = null
        try {
            if (tlsInspection) {
                inspectTls(client, host, port, row, tunnelHistory, established = false)
                row.status = 200
                if (row.state != ExchangeState.FAILED) row.state = ExchangeState.FORWARDED
                changed(row)
                return
            }
            val remote = dialUpstream(host, port).also { upstream = it }
            row.status = 200
            changed(row)
            relayDuplex(client, remote, halfClose = true)
            row.state = ExchangeState.FORWARDED
        } catch (_: Exception) {
            row.state = ExchangeState.FAILED
        } finally {
            closeUpstream(upstream)
            row.elapsedMs = 0
            changed(row)
        }
    }

    /** One worker owns both sides; only a fully consumed framed exchange permits reuse. */
    private data class Upload(val chunked: Boolean, val length: Long, val expect: Boolean = false, val trailer: String? = null)
    private data class Inbound(val request: PlainHttpRequest, val upload: Upload? = null, val keepAlive: Boolean = true)
    private class TunnelHistory(var connectEntryId: Long?)

    private fun persistent(client: Socket, first: Inbound,
                           tlsHost: String? = null, tlsPort: Int = 443, tunnelHistory: TunnelHistory? = null) {
        var remote: Socket? = null
        var authority = first.request.authority
        var request = first
        val input = PushbackInputStream(client.getInputStream(), 1)
        val inspectionCa = caIdentity
        fun active() = running && (tlsHost == null || (tlsInspection && caIdentity === inspectionCa))
        fun connect(): Socket {
            closeUpstream(remote)
            val url = java.net.URI(request.request.target)
            if (tlsHost != null) return dialInspectedUpstream(tlsHost, tlsPort).also { remote = it }
            val raw = dialUpstream(url.host, if (url.port > 0) url.port else 80)
            remote = raw
            return raw
        }
        try {
            while (active()) {
                if (!authority.equals(request.request.authority, true)) {
                    closeUpstream(remote); remote = null; authority = request.request.authority
                }
                client.soTimeout = 15_000
                if (!plain(client, request, input, remote, ::connect, {
                        closeUpstream(remote); remote = null
                    }, tunnelHistory)) return
                // Observe an origin's idle FIN too, without another reader thread or a busy loop.
                // A partial next header is read under the normal timeout, never restarted after a timeout.
                val idleStarted = System.nanoTime()
                while (active()) {
                    client.soTimeout = 1_000
                    try {
                        val next = input.read()
                        if (next < 0) return
                        input.unread(next)
                        break
                    } catch (_: SocketTimeoutException) {
                        val idleSeconds = if (synchronized(clients) { clients.size } > 48) 2L else 15L
                        if (System.nanoTime() - idleStarted >= TimeUnit.SECONDS.toNanos(idleSeconds) || !upstreamIdle(checkNotNull(remote))) return
                    }
                }
                if (!active()) return
                client.soTimeout = 15_000
                request = readRequest(input, if (tlsHost == null) "http" else "https", tlsHost, tlsPort, client = client) ?: return
            }
        } catch (_: UploadLimit) {
            runCatching { respond(client, 413, "Request body too large") }
        } finally { closeUpstream(remote) }
    }

    private fun closeUpstream(socket: Socket?) {
        socket ?: return
        runCatching { socket.close() }
        sockets.remove(socket)
    }

    private fun upstreamIdle(socket: Socket): Boolean {
        if (socket.isClosed || socket.isInputShutdown || socket.isOutputShutdown) return false
        val timeout = socket.soTimeout
        return try {
            socket.soTimeout = 1
            if (socket.getInputStream().read() < 0) false else throw IOException("Unexpected idle upstream bytes")
        } catch (_: SocketTimeoutException) { true }
        catch (_: java.net.SocketException) { false }
        catch (_: javax.net.ssl.SSLException) { false }
        finally { socket.soTimeout = timeout }
    }

    private fun permitsKeepAlive(wire: String): Boolean = wire.startsWith("HTTP/1.1 ").let { response ->
        (response || wire.substringBefore("\r\n").endsWith(" HTTP/1.1")) &&
            wire.substringBefore("\r\n\r\n").lineSequence().drop(1)
                .filter { it.substringBefore(':').equals("connection", true) }
                .none { it.substringAfter(':').split(',').any { token -> token.trim().equals("close", true) } }
    }

    private fun plain(client: Socket, inbound: Inbound, clientIn: InputStream, connected: Socket?, reconnect: () -> Socket,
                      disconnect: () -> Unit,
                      tunnelHistory: TunnelHistory?): Boolean {
        var available = connected
        val incoming = inbound.request
        // Admission and transformations were selected before consuming or streaming the entity.
        val original = incoming
        val row = ProxyExchange(serial.incrementAndGet(), original.method, original.target, original.scheme == "https", now(), ExchangeState.CAPTURED,
            request = original.raw)
        if (row.method != "CONNECT" && tunnelHistory != null) {
            add(row, supersededConnectId = tunnelHistory.connectEntryId)
            tunnelHistory.connectEntryId = null
        } else add(row)
        var wire = original.raw
        var queueFull = false
        val paused = synchronized(requestQueueLock) {
            if (!running || inbound.upload != null || !interceptHttp || !interceptRules.matches(original.method, original.target,
                    original.raw.substringBefore("\r\n\r\n").split("\r\n").drop(1)
                        .firstOrNull { it.substringBefore(':').equals("Content-Type", true) }?.substringAfter(':')?.trim())) null else {
                val request = InterceptedRequest(row, wire, queueNumber = requestQueueSequence + 1,
                    decisionLock = requestQueueLock, onResolved = ::removePendingRequest)
                if (pending.offer(request)) {
                    requestQueueSequence = request.queueNumber
                    row.state = ExchangeState.PAUSED
                    request
                } else { queueFull = true; null }
            }
        }
        if (queueFull) { row.state = ExchangeState.FAILED; respond(client, 503, "Interception queue full"); changed(row); return false }
        if (paused != null) {
            // Never hold an origin's idle connection through a manual decision, even on reuse.
            disconnect()
            available = null
            val decision = withInterceptionTimeout(client) {
                listener.waiting(paused)
                // Spool the final request once, after Forward (edits may replace its entity).
                changed(row, spoolRequest = false)
                paused.await()
            }
            wire = when (decision) {
                is Decision.Forward -> decision.request
                Decision.Drop -> { respond(client, 451, "Request dropped in T4X-SUITE"); changed(row); return false }
                Decision.Timeout -> { respond(client, 504, "Request interception timed out"); changed(row); return false }
            }
        }
        val edited = PlainHttpRequest.parse(wire.toByteArray(StandardCharsets.ISO_8859_1), original.scheme) ?: run {
            row.state = ExchangeState.FAILED; respond(client, 400, "Invalid edited request"); changed(row); return false
        }
        if (inbound.upload != null && edited.raw.substringAfter("\r\n\r\n").isNotEmpty()) {
            row.state = ExchangeState.FAILED; respond(client, 400, "Expect headers cannot contain an edited body"); changed(row); return false
        }
        row.request = edited.raw
        row.method = edited.method
        row.target = edited.target
        row.state = ExchangeState.CAPTURED
        changed(row)
        val started = System.nanoTime()
        val clientOut = ClientOutput(client.getOutputStream())
        var originPersistent = false
        var uploadComplete = inbound.upload == null
        try {
            var upstream = available?.takeIf { upstreamIdle(it) } ?: reconnect()
            val reused = available != null && upstream === available
            upstream.soTimeout = 15_000
            run {
                val normalized = normalize(edited).toByteArray(StandardCharsets.ISO_8859_1)
                // An idle FIN can race the preflight probe. Retry once only for safe, bodyless requests,
                // before any response bytes; never replay a POST or a partially received response.
                fun forwardUpload() {
                    val body = readUpload(clientIn, checkNotNull(inbound.upload), upstream.getOutputStream(), maxUploadBytes)
                    row.request = canonicalRequest(edited.raw.substringBefore("\r\n\r\n") + "\r\n\r\n", body)
                    uploadComplete = true
                    changed(row)
                }
                fun nextResponse(): ByteArray {
                    upstream.soTimeout = if (uploadComplete) 15_000 else 1_000
                    return try {
                        readHeader(upstream.getInputStream()) ?: throw EOFException()
                    } catch (timeout: SocketTimeoutException) {
                        if (uploadComplete) throw timeout
                        // Some HTTP/1.1 origins ignore Expect. Release the waiting client after 1s;
                        // a timeout after even one response-header byte is wrapped and cannot enter here.
                        clientOut.apply { write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); flush() }
                        forwardUpload()
                        upstream.soTimeout = 15_000
                        readHeader(upstream.getInputStream()) ?: throw EOFException()
                    } finally { upstream.soTimeout = 15_000 }
                }
                fun sendHead(): ByteArray {
                    val upload = inbound.upload
                    if (upload == null) upstream.getOutputStream().apply { write(normalized); flush() }
                    else {
                        val head = normalized.toString(StandardCharsets.ISO_8859_1).substringBefore("\r\n\r\n")
                            .split("\r\n").filterNot { it.substringBefore(':').equals("content-length", true) }
                        val framing = if (upload.chunked) "Transfer-Encoding: chunked" else "Content-Length: ${upload.length}"
                        upstream.getOutputStream().apply {
                            val extra = listOfNotNull(if (upload.expect) "Expect: 100-continue" else null,
                                upload.trailer?.let { "Trailer: $it" })
                            write((head + framing + extra + "" + "").joinToString("\r\n").toByteArray(StandardCharsets.ISO_8859_1)); flush()
                        }
                        if (!upload.expect) forwardUpload()
                    }
                    return nextResponse()
                }
                var response = try { sendHead() } catch (error: IOException) {
                    if (inbound.upload != null || !reused || edited.method !in setOf("GET", "HEAD", "OPTIONS") ||
                        edited.raw.substringAfter("\r\n\r\n").isNotEmpty() ||
                        (error !is EOFException && error !is java.net.SocketException && error !is javax.net.ssl.SSLException)) throw error
                    upstream = reconnect()
                    upstream.soTimeout = 15_000
                    sendHead()
                }
                val remote = upstream
                var interim = 0
                while (responseStatus(response) in 100..199 && responseStatus(response) != 101) {
                    if (++interim > 16 || response.size > PlainHttpRequest.MAX_HEAD)
                        throw IOException("Unsupported informational response")
                    responseFields(response)
                    val lateContinue = responseStatus(response) == 100 && inbound.upload != null && uploadComplete
                    if (!lateContinue) clientOut.apply { write(response); flush() }
                    if (responseStatus(response) == 100 && !uploadComplete) {
                        forwardUpload()
                    }
                    response = nextResponse()
                }
                if (response.size > PlainHttpRequest.MAX_HEAD) throw java.io.IOException("Response headers too large")
                originPersistent = permitsKeepAlive(response.toString(StandardCharsets.ISO_8859_1))
                row.responseHeaders = response.toString(StandardCharsets.ISO_8859_1).take(PlainHttpRequest.MAX_HEAD)
                row.status = responseStatus(response)
                changed(row)
                if (row.status == 101) {
                    val fields = responseFields(response)
                    val requestFields = headerValue(edited.raw.substringBefore("\r\n\r\n").toByteArray(StandardCharsets.ISO_8859_1))
                    val requestKey = requestFields["sec-websocket-key"].orEmpty()
                    val suppliedAccept = fields.singleOrNull { it.first == "sec-websocket-accept" }?.second.orEmpty()
                    val fallbackAccept = java.util.Base64.getEncoder().encodeToString(
                        java.security.MessageDigest.getInstance("SHA-1")
                            .digest((requestKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(StandardCharsets.US_ASCII)))
                    if (!requestFields["upgrade"].equals("websocket", true) ||
                        fields.singleOrNull { it.first == "upgrade" }?.second?.equals("websocket", true) != true ||
                        !(NativeProtocols.wsVerifyAcceptKey(requestKey, suppliedAccept) || suppliedAccept == fallbackAccept) ||
                        !fields.any { it.first == "connection" && it.second.split(',').any { token -> token.trim().equals("upgrade", true) } } ||
                        fields.any { it.first in setOf("content-length", "transfer-encoding") }) throw IOException("Invalid WebSocket upgrade")
                    clientOut.apply { write(response); flush() }
                    row.protocol = "WebSocket"
                    row.state = ExchangeState.FORWARDED; changed(row)
                    relayWebSocket(client, remote, row)
                    return false
                }
                if (interceptResponses || matchReplaceRules.any { it.enabled && it.type in setOf(MatchReplaceType.RESPONSE_HEADER, MatchReplaceType.RESPONSE_BODY) })
                    relayInterceptedResponse(remote, client, response, edited.method, row, clientOut)
                else relayResponse(remote, response, edited.method, row, clientOut)
            }
            if (row.state != ExchangeState.DROPPED && row.state != ExchangeState.FAILED) row.state = ExchangeState.FORWARDED
            val fields = headerValue(row.responseHeaders.toByteArray(StandardCharsets.ISO_8859_1))
            val framed = edited.method == "HEAD" || row.status in setOf(204, 304) ||
                fields.containsKey("content-length") || fields["transfer-encoding"].equals("chunked", true)
            return uploadComplete && row.state == ExchangeState.FORWARDED && framed && originPersistent &&
                inbound.keepAlive && permitsKeepAlive(incoming.raw) && permitsKeepAlive(edited.raw) && permitsKeepAlive(row.responseHeaders)
        } catch (_: ClientWriteFailure) {
            // Browser navigation/cancel after response delivery began is a successful capture, not an origin failure.
            row.state = if (row.status >= 200 || row.status == 101) ExchangeState.FORWARDED else ExchangeState.FAILED
            return false
        } catch (_: Exception) {
            if (row.status != 101 || row.state != ExchangeState.FORWARDED) row.state = ExchangeState.FAILED
            if (!clientOut.started) runCatching { respond(client, 502, "Upstream request failed") }
            return false
        } finally {
            row.elapsedMs = (System.nanoTime() - started) / 1_000_000
            changed(row)
        }
    }

    // ---------------------------------------------------------------------
    // Upstream HTTP/2 connection pool (Phase 1.2B).
    // Lock DAG: poolLock -> conn.sessionLock; writeLock -> conn.sessionLock.
    // No socket I/O is performed while holding poolLock or conn.sessionLock.
    // ---------------------------------------------------------------------

    private sealed interface UpstreamAttempt
    private class PooledAttempt(val conn: UpstreamH2Conn, val stream: UpstreamH2Stream,
                                val reused: Boolean) : UpstreamAttempt
    private class Http1Attempt(val tls: SSLSocket) : UpstreamAttempt

    private inner class UpstreamH2Conn(
        val entry: UpstreamH2PoolEntry,
        val tls: SSLSocket,
        val session: H2Session
    ) {
        val sessionLock = java.util.concurrent.locks.ReentrantLock()
        val sessionCondition = sessionLock.newCondition()
        val writeLock = java.util.concurrent.locks.ReentrantLock()
        val flushRequested = java.util.concurrent.atomic.AtomicBoolean(false)
        val asyncFlushQueued = java.util.concurrent.atomic.AtomicBoolean(false)
        private val tlsClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val streams = HashMap<Int, UpstreamH2Stream>()
        var pendingWindowFlushBytes = 0
        var lastAllocationSendFailed = false
        var readerThread: Thread? = null
        @Volatile var nativeClosed = false
        @Volatile var closed = false
        @Volatile var closeCause: Throwable? = null
        @Volatile var ready = false
        @Volatile var draining = false

        fun closeTlsOnce() {
            if (tlsClosed.compareAndSet(false, true)) closeUpstream(tls)
        }

        /** Lost-wakeup-free flush; flag is always set before trying the write lock. */
        fun flushOutbound(nonBlocking: Boolean) {
            flushRequested.set(true)
            while (flushRequested.get()) {
                if (nonBlocking) {
                    if (!writeLock.tryLock()) return
                } else {
                    writeLock.lock()
                }
                var failure: IOException? = null
                try {
                    if (!flushRequested.getAndSet(false)) continue
                    val pending = sessionLock.withLock {
                        if (nativeClosed) ByteArray(0) else session.takeOutbound()
                    }
                    if (pending.isNotEmpty()) {
                        tls.getOutputStream().apply {
                            write(pending)
                            flush()
                        }
                    }
                } catch (e: IOException) {
                    failure = e
                    flushRequested.set(false)
                } finally {
                    writeLock.unlock()
                }
                if (failure != null) {
                    upstreamH2Pool.evictAndClose(this, failure)
                    return
                }
                sessionLock.withLock { sessionCondition.signalAll() }
            }
        }

        fun failAllStreamsLocked(cause: Throwable?) {
            val failure = UpstreamH2StaleException(cause)
            for (stream in streams.values) {
                // EOF can follow a complete response before the worker has drained DATA and End.
                stream.queueLock.withLock {
                    if (stream.terminal == null) stream.terminal = failure
                    stream.failed = true
                    stream.queueCondition.signalAll()
                }
            }
            streams.clear()
            sessionCondition.signalAll()
        }

        fun markStreaming(stream: UpstreamH2Stream, streaming: Boolean) {
            sessionLock.lock()
            try {
                if (!stream.cancelled && !stream.failed) stream.streaming = streaming
            } finally { sessionLock.unlock() }
        }

        /** Worker receive-window return for the drained chunk, including padding-only frames. */
        fun consumeUpstreamWindow(stream: UpstreamH2Stream, flowLength: Int) {
            if (flowLength <= 0) return
            var attempts = 0
            while (true) {
                var flush = false
                var accepted = false
                sessionLock.lock()
                try {
                    if (nativeClosed || closed || stream.cancelled || stream.failed) return
                    if (session.consumeWindow(stream.streamId, flowLength)) {
                        accepted = true
                        pendingWindowFlushBytes += flowLength
                        val queueEmpty = stream.queueLock.withLock { stream.queue.isEmpty() }
                        if (pendingWindowFlushBytes >= UPSTREAM_H2_WINDOW_FLUSH_BYTES || queueEmpty) {
                            pendingWindowFlushBytes = 0
                            flush = true
                        }
                    } else {
                        if (stream.cancelled || stream.failed || nativeClosed || closed) return
                        flush = true
                    }
                } finally { sessionLock.unlock() }
                if (flush) flushOutbound(false)
                if (accepted) return
                sessionLock.lock()
                try {
                    if (stream.cancelled || stream.failed || nativeClosed || closed || streams[stream.streamId] !== stream) return
                    if (++attempts > 8) throw UpstreamH2StaleException(IOException("Upstream HTTP/2 flow-control stalled"))
                    sessionCondition.awaitNanos(1_000_000L)
                }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
                finally { sessionLock.unlock() }
            }
        }

        /** Send request body chunks; Backpressure flushes before awaiting sessionCondition. */
        fun sendRequestBody(stream: UpstreamH2Stream, body: ByteArray) {
            if (body.isEmpty()) return
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
            var offset = 0
            while (offset < body.size) {
                val end = minOf(offset + UPSTREAM_H2_BODY_CHUNK, body.size)
                val chunk = body.copyOfRange(offset, end)
                val last = end == body.size
                var accepted = false
                var timedOut = false
                while (!accepted) {
                    sessionLock.lock()
                    try {
                        if (nativeClosed || closed) throw UpstreamH2StaleException(closeCause)
                        if (stream.cancelled) throw H2StreamAbortedException()
                        if (stream.failed) throw stream.terminal ?: UpstreamH2StaleException(closeCause)
                        accepted = session.sendData(stream.streamId, chunk, last)
                    } finally { sessionLock.unlock() }
                    if (accepted) {
                        flushOutbound(false)
                        break
                    }
                    flushOutbound(false)
                    sessionLock.lock()
                    try {
                        if (nativeClosed || closed) throw UpstreamH2StaleException(closeCause)
                        if (stream.cancelled) throw H2StreamAbortedException()
                        if (stream.failed) throw stream.terminal ?: UpstreamH2StaleException(closeCause)
                        accepted = session.sendData(stream.streamId, chunk, last)
                        if (!accepted) {
                            val remaining = deadline - System.nanoTime()
                            if (remaining <= 0) {
                                timedOut = true
                                break
                            }
                            try { sessionCondition.awaitNanos(minOf(remaining, 250_000_000L)) }
                            catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw IOException("Interrupted") }
                        }
                    } finally { sessionLock.unlock() }
                    if (accepted) {
                        flushOutbound(false)
                        break
                    }
                    if (timedOut) break
                }
                if (timedOut) {
                    upstreamH2Pool.resetStream(this, stream, 8)
                    throw IOException("Upstream HTTP/2 request body flow-control timeout")
                }
                offset = end
            }
        }

        fun nextResponseEvent(stream: UpstreamH2Stream): UpstreamH2QueuedEvent {
            val queueLock = stream.queueLock
            var event: UpstreamH2QueuedEvent? = null
            var failure: Throwable? = null
            var timedOut = false
            queueLock.lock()
            try {
                while (event == null && failure == null) {
                    if (stream.cancelled) { failure = H2StreamAbortedException(); break }
                    if (stream.discardQueued && stream.failed) {
                        failure = stream.terminal ?: UpstreamH2StaleException(closeCause)
                        break
                    }
                    val queued = stream.queue.poll()
                    if (queued != null) {
                        event = queued
                        break
                    }
                    if (stream.failed) {
                        failure = stream.terminal ?: UpstreamH2StaleException(closeCause)
                        break
                    }
                    val waitNanos = TimeUnit.MILLISECONDS.toNanos(
                        (if (stream.streaming) UPSTREAM_H2_STREAMING_TIMEOUT_MS
                        else UPSTREAM_H2_NONSTREAMING_TIMEOUT_MS).toLong())
                    val remaining = stream.queueCondition.awaitNanos(waitNanos)
                    if (remaining <= 0) { timedOut = true; break }
                }
            } finally { queueLock.unlock() }
            failure?.let { throw it }
            if (timedOut) {
                upstreamH2Pool.resetStream(this, stream, 8)
                throw IOException("Upstream HTTP/2 stream timeout")
            }
            return event!!
        }
    }

    private inner class UpstreamH2Pool {
        val state = UpstreamH2PoolState()
        val poolLock = java.util.concurrent.locks.ReentrantLock()
        val poolChanged = poolLock.newCondition()
        val conns = java.util.IdentityHashMap<UpstreamH2PoolEntry, UpstreamH2Conn>()

        private fun clearQueuedLocked(stream: UpstreamH2Stream) {
            stream.queueLock.withLock {
                stream.queue.clear()
                stream.queueCondition.signalAll()
            }
        }

        /** Caller holds poolLock then conn.sessionLock; native close is idempotent. */
        private fun evictLocked(conn: UpstreamH2Conn, cause: Throwable?): Boolean {
            if (conns[conn.entry] === conn) conns.remove(conn.entry)
            state.entries.remove(conn.entry)
            conn.entry.draining = true
            conn.entry.closed = true
            conn.closed = true
            val first = !conn.nativeClosed
            if (first) {
                conn.nativeClosed = true
                conn.closeCause = cause ?: IOException("Upstream HTTP/2 connection closed")
                runCatching { conn.session.close() }
            }
            conn.failAllStreamsLocked(cause)
            conn.sessionCondition.signalAll()
            poolChanged.signalAll()
            return first
        }

        fun evictAndClose(conn: UpstreamH2Conn, cause: Throwable?) {
            poolLock.lock()
            try {
                conn.sessionLock.lock()
                try { evictLocked(conn, cause) } finally { conn.sessionLock.unlock() }
            } finally { poolLock.unlock() }
            conn.closeTlsOnce()
        }

        fun releaseReservation(reservation: UpstreamH2DialReservation) {
            poolLock.lock()
            try {
                state.shouldDiscardExcessDial(reservation)
                poolChanged.signalAll()
            } finally { poolLock.unlock() }
        }

        fun releaseActiveStream(conn: UpstreamH2Conn, stream: UpstreamH2Stream) {
            var closeConn = false
            poolLock.lock()
            try {
                state.releaseStream(conn.entry, stream.streamId, System.nanoTime())
                conn.sessionLock.lock()
                try {
                    if ((conn.draining || conn.entry.draining) && !conn.entry.closed && conn.entry.activeStreams.isEmpty()) {
                        evictLocked(conn, null)
                        closeConn = true
                    }
                } finally { conn.sessionLock.unlock() }
                poolChanged.signalAll()
            } finally { poolLock.unlock() }
            if (closeConn) conn.closeTlsOnce()
        }

        /** Caller holds conn.sessionLock. */
        private fun resetStreamLocked(conn: UpstreamH2Conn, stream: UpstreamH2Stream, code: Int): Boolean {
            if (conn.streams[stream.streamId] === stream) conn.streams.remove(stream.streamId)
            if (stream.resetSent) return false
            stream.resetSent = true
            if (conn.nativeClosed || conn.closed) return false
            return conn.session.reset(stream.streamId, code)
        }

        /** Caller holds poolLock then conn.sessionLock. */
        private fun allocateOnLocked(conn: UpstreamH2Conn, headers: List<ProtocolHeader>,
                                     endStream: Boolean, nowNanos: Long, initializing: Boolean = false): UpstreamH2Stream? {
            conn.lastAllocationSendFailed = false
            if ((!initializing && !conn.ready) || conn.nativeClosed || conn.closed || conn.entry.closed ||
                conn.draining || conn.entry.draining) return null
            // The reader may have fed SETTINGS but still be waiting for poolLock in afterFeed.
            conn.entry.peerMaxStreams = conn.session.peerMaxConcurrentStreams()
            val streamId = state.allocateStreamId(conn.entry, nowNanos) ?: return null
            val stream = UpstreamH2Stream(streamId)
            conn.streams[streamId] = stream
            if (!conn.session.sendHeaders(streamId, headers, endStream)) {
                conn.lastAllocationSendFailed = true
                conn.streams.remove(streamId)
                state.releaseStream(conn.entry, streamId, nowNanos)
                return null
            }
            return stream
        }

        fun resetStream(conn: UpstreamH2Conn, stream: UpstreamH2Stream, code: Int) {
            var wrote = false
            conn.sessionLock.lock()
            try {
                wrote = resetStreamLocked(conn, stream, code)
                conn.sessionCondition.signalAll()
            } finally { conn.sessionLock.unlock() }
            if (wrote) conn.flushOutbound(false)
            releaseActiveStream(conn, stream)
        }

        fun cancelStream(conn: UpstreamH2Conn, stream: UpstreamH2Stream, code: Int) {
            var wrote = false
            conn.sessionLock.lock()
            try {
                stream.cancelled = true
                stream.failed = true
                stream.discardQueued = true
                if (stream.terminal == null) stream.terminal = H2StreamAbortedException()
                wrote = resetStreamLocked(conn, stream, code)
                clearQueuedLocked(stream)
                conn.sessionCondition.signalAll()
            } finally { conn.sessionLock.unlock() }
            if (wrote) requestFlushAsync(conn)
            releaseActiveStream(conn, stream)
        }

        fun releaseStream(conn: UpstreamH2Conn, stream: UpstreamH2Stream, resetCode: Int?) {
            var wrote = false
            conn.sessionLock.lock()
            try {
                if (resetCode != null) {
                    if (!stream.resetSent) wrote = resetStreamLocked(conn, stream, resetCode)
                    else if (conn.streams[stream.streamId] === stream) conn.streams.remove(stream.streamId)
                } else if (conn.streams[stream.streamId] === stream) {
                    conn.streams.remove(stream.streamId)
                }
                conn.sessionCondition.signalAll()
            } finally { conn.sessionLock.unlock() }
            if (wrote) conn.flushOutbound(false)
            releaseActiveStream(conn, stream)
        }

        fun requestFlushAsync(conn: UpstreamH2Conn) {
            if (!conn.asyncFlushQueued.compareAndSet(false, true)) return
            try {
                upstreamH2FlushExecutor.execute {
                    conn.asyncFlushQueued.set(false)
                    runCatching { conn.flushOutbound(false) }
                }
            } catch (_: RejectedExecutionException) {
                conn.asyncFlushQueued.set(false)
                runCatching { conn.flushOutbound(nonBlocking = true) }
            }
        }

        private fun reconcileRemovedLocked(closing: MutableList<UpstreamH2Conn>) {
            val removed = conns.keys.filter { it !in state.entries }
            for (entry in removed) {
                val conn = conns[entry] ?: continue
                conn.sessionLock.lock()
                try {
                    evictLocked(conn, IOException("Upstream HTTP/2 pool evicted"))
                } finally { conn.sessionLock.unlock() }
                closing += conn
            }
        }

        fun acquire(host: String, port: Int, key: UpstreamH2Key,
                    headers: List<ProtocolHeader>, endStream: Boolean): UpstreamAttempt? {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (true) {
                var acquired: PooledAttempt? = null
                var reservation: UpstreamH2DialReservation? = null
                var stop = false
                val stale = ArrayList<UpstreamH2Conn>()
                poolLock.lock()
                try {
                    val now = System.nanoTime()
                    if (!running || deadline - now <= 0) return null
                    val entry = state.select(key, now)
                    if (entry != null) {
                        val conn = conns[entry]
                        if (conn == null) {
                            state.entries.remove(entry)
                        } else {
                            var stream: UpstreamH2Stream? = null
                            conn.sessionLock.lock()
                            try {
                                if (conn.nativeClosed || conn.closed || conn.entry.closed) {
                                    evictLocked(conn, IOException("Upstream HTTP/2 connection unusable"))
                                    stale += conn
                                } else if (conn.ready) {
                                    stream = allocateOnLocked(conn, headers, endStream, now)
                                    if (stream == null && conn.lastAllocationSendFailed) {
                                        evictLocked(conn, IOException("Upstream HTTP/2 headers rejected"))
                                        stale += conn
                                    }
                                }
                            } finally { conn.sessionLock.unlock() }
                            if (stream != null) acquired = PooledAttempt(conn, stream, reused = true)
                        }
                    } else {
                        reservation = state.reserveDial(key, now)
                    }
                    reconcileRemovedLocked(stale)
                    // Wait once, with only poolLock held, so startup and release cannot miss a waiter.
                    if (acquired == null && reservation == null && stale.isEmpty()) {
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0 || state.maxConnectionsPerKey <= 0 || state.maxTotalConnections <= 0) stop = true
                        else try { poolChanged.awaitNanos(minOf(remaining, 50_000_000L)) }
                        catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            stop = true
                        }
                    }
                } finally { poolLock.unlock() }
                for (conn in stale) conn.closeTlsOnce()
                val ready = acquired
                if (ready != null) {
                    ready.conn.flushOutbound(false)
                    return ready
                }
                if (stop) return null
                val res = reservation
                if (res != null) {
                    val result = dialWithReservation(host, port, key, res, headers, endStream)
                    if (result != null) return result
                }
            }
        }

        private fun dialWithReservation(host: String, port: Int, key: UpstreamH2Key,
                                        reservation: UpstreamH2DialReservation,
                                        headers: List<ProtocolHeader>, endStream: Boolean): UpstreamAttempt? {
            var reservationHeld = true
            var dialTls: SSLSocket? = null
            var opened: H2Session? = null
            var createdConn: UpstreamH2Conn? = null
            try {
                dialTls = dialInspectedUpstream(host, port, arrayOf("h2", "http/1.1")) as SSLSocket
                val alpn = negotiatedProtocol(dialTls)
                if (!canPool("https", alpn, hasBufferedBody = true, isExtendedConnect = false)) {
                    releaseReservation(reservation)
                    reservationHeld = false
                    val fallback = dialTls
                    dialTls = null
                    return Http1Attempt(fallback)
                }
                if (!running) throw IOException("Proxy stopped")
                opened = H2Session.open(true) ?: throw IOException("Upstream HTTP/2 session unavailable")
                var entry: UpstreamH2PoolEntry? = null
                poolLock.lock()
                try {
                    if (!running) throw IOException("Proxy stopped")
                    entry = state.finishDial(reservation, null, System.nanoTime())
                    reservationHeld = false
                    if (entry != null) {
                        val conn = UpstreamH2Conn(entry, dialTls!!, opened!!)
                        createdConn = conn
                        conns[entry] = conn
                        poolChanged.signalAll()
                    }
                } finally { poolLock.unlock() }
                if (entry == null) return null
                val conn = createdConn!!
                dialTls = null
                opened = null
                var stream: UpstreamH2Stream? = null
                poolLock.lock()
                try {
                    conn.sessionLock.lock()
                    try {
                        if (conn.nativeClosed || conn.closed) throw IOException("Upstream HTTP/2 connection closed")
                        stream = allocateOnLocked(conn, headers, endStream, System.nanoTime(), initializing = true)
                        if (stream == null) {
                            // A fresh connection has no siblings and no reader to finish cleanup.
                            evictLocked(conn, IOException("Upstream HTTP/2 first stream unavailable"))
                        }
                    } finally { conn.sessionLock.unlock() }
                } finally { poolLock.unlock() }
                val newStream = stream
                if (newStream == null) {
                    conn.closeTlsOnce()
                    createdConn = null
                    return null
                }
                startReader(conn)
                conn.flushOutbound(false)
                poolLock.lock()
                try {
                    // A fast peer may already have sent a complete response and closed.
                    if (!conn.closed) conn.ready = true
                    poolChanged.signalAll()
                } finally { poolLock.unlock() }
                createdConn = null
                return PooledAttempt(conn, newStream, reused = false)
            } catch (failure: Throwable) {
                val conn = createdConn
                if (conn != null) {
                    poolLock.lock()
                    try {
                        conn.sessionLock.lock()
                        try { evictLocked(conn, failure) } finally { conn.sessionLock.unlock() }
                    } finally { poolLock.unlock() }
                    conn.closeTlsOnce()
                    createdConn = null
                }
                throw failure
            } finally {
                if (reservationHeld) releaseReservation(reservation)
                val tlsLeft = dialTls
                if (createdConn == null && tlsLeft != null) closeUpstream(tlsLeft)
                val sessionLeft = opened
                if (sessionLeft != null) runCatching { sessionLeft.close() }
            }
        }

        private fun startReader(conn: UpstreamH2Conn) {
            val thread = Thread({ runReader(conn) }, "t4xsuite-h2-upstream-reader").apply { isDaemon = true }
            conn.readerThread = thread
            thread.start()
        }

        private fun enqueueLocked(conn: UpstreamH2Conn, stream: UpstreamH2Stream,
                                  event: UpstreamH2QueuedEvent, releaseIds: MutableList<Int>) {
            stream.queueLock.withLock {
                if (stream.cancelled || stream.failed) return
                if (stream.queue.offer(event)) {
                    stream.queueCondition.signalAll()
                    return
                }
            }
            overflowLocked(conn, stream, releaseIds)
        }

        private fun overflowLocked(conn: UpstreamH2Conn, stream: UpstreamH2Stream, releaseIds: MutableList<Int>) {
            stream.failed = true
            stream.discardQueued = true
            if (stream.terminal == null) stream.terminal = IOException("Upstream HTTP/2 stream queue overflow")
            clearQueuedLocked(stream)
            resetStreamLocked(conn, stream, 8)
            conn.sessionCondition.signalAll()
            if (stream.streamId !in releaseIds) releaseIds += stream.streamId
        }

        private fun dispatchResetLocked(conn: UpstreamH2Conn, streamId: Int, code: Int,
                                        releaseIds: MutableList<Int>) {
            val stream = conn.streams.remove(streamId) ?: return
            stream.failed = true
            stream.discardQueued = true
            if (stream.terminal == null) stream.terminal = UpstreamH2ResetException(code)
            stream.resetSent = true
            clearQueuedLocked(stream)
            conn.sessionCondition.signalAll()
            if (streamId !in releaseIds) releaseIds += streamId
        }

        private fun afterFeed(conn: UpstreamH2Conn, peerMax: Int?, goawayLast: Int,
                              releaseIds: List<Int>): Boolean {
            var closeTls = false
            poolLock.lock()
            try {
                if (peerMax != null && !conn.entry.closed) conn.entry.peerMaxStreams = peerMax
                if (goawayLast >= 0 && !conn.entry.closed) state.onGoaway(conn.entry, goawayLast)
                conn.sessionLock.lock()
                try {
                    val now = System.nanoTime()
                    for (id in releaseIds) state.releaseStream(conn.entry, id, now)
                    if (conn.entry.draining && !conn.entry.closed && conn.entry.activeStreams.isEmpty()) {
                        evictLocked(conn, null)
                        closeTls = true
                    }
                } finally { conn.sessionLock.unlock() }
                poolChanged.signalAll()
            } finally { poolLock.unlock() }
            if (closeTls) conn.closeTlsOnce()
            return !conn.closed
        }

        private fun runReader(conn: UpstreamH2Conn) {
            try {
                val input = conn.tls.getInputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val timeout = nextReaderTimeoutMs(conn)
                    try { conn.tls.soTimeout = timeout } catch (e: IOException) {
                        evictAndClose(conn, e)
                        return
                    }
                    val count = try {
                        input.read(buffer)
                    } catch (_: SocketTimeoutException) {
                        if (evictIfIdleExpired(conn)) return
                        if (conn.flushRequested.get()) conn.flushOutbound(false)
                        continue
                    } catch (e: IOException) {
                        evictAndClose(conn, e)
                        return
                    }
                    if (count < 0) {
                        evictAndClose(conn, EOFException("Upstream HTTP/2 closed"))
                        return
                    }
                    if (count == 0) continue
                    val bytes = buffer.copyOf(count)
                    var feedFailure: Throwable? = null
                    var peerMax: Int? = null
                    var goawayLast = -1
                    val releaseIds = ArrayList<Int>()
                    conn.sessionLock.lock()
                    try {
                        if (conn.nativeClosed || conn.closed) return
                        val events = try { conn.session.feed(bytes) } catch (_: Throwable) { null }
                        if (events == null) {
                            feedFailure = IOException("Upstream HTTP/2 protocol error")
                        } else {
                            for (event in events) when (event) {
                                is H2Event.Headers -> if (event.response) {
                                    val stream = conn.streams[event.streamId]
                                    if (stream != null) enqueueLocked(conn, stream,
                                        UpstreamH2QueuedEvent.Headers(event.headers), releaseIds)
                                }
                                is H2Event.Data -> if (event.response) {
                                    val stream = conn.streams[event.streamId]
                                    if (stream != null) enqueueLocked(conn, stream,
                                        UpstreamH2QueuedEvent.Data(event.payload, event.flowLength), releaseIds)
                                }
                                is H2Event.End -> if (event.response) {
                                    val stream = conn.streams[event.streamId]
                                    if (stream != null) enqueueLocked(conn, stream,
                                        UpstreamH2QueuedEvent.End, releaseIds)
                                }
                                is H2Event.Trailers -> {
                                    val stream = conn.streams[event.streamId]
                                    if (stream != null) enqueueLocked(conn, stream,
                                        UpstreamH2QueuedEvent.Trailers(event.headers), releaseIds)
                                }
                                is H2Event.Reset -> dispatchResetLocked(conn, event.streamId, event.errorCode, releaseIds)
                                is H2Event.Goaway -> {
                                    conn.draining = true
                                    goawayLast = if (goawayLast < 0) event.lastStreamId else minOf(goawayLast, event.lastStreamId)
                                    val ids = conn.streams.keys.filter { it > event.lastStreamId }
                                    for (id in ids) {
                                        val stream = conn.streams.remove(id) ?: continue
                                        stream.failed = true
                                        stream.discardQueued = true
                                        if (stream.terminal == null) {
                                            stream.terminal = UpstreamH2GoawayException(id, event.lastStreamId, event.errorCode)
                                        }
                                        clearQueuedLocked(stream)
                                        if (id !in releaseIds) releaseIds += id
                                    }
                                }
                                is H2Event.Discarded -> Unit
                                is H2Event.PushPromise -> Unit
                                is H2Event.Failure -> feedFailure = IOException(
                                    "Upstream HTTP/2 error ${event.code}: ${event.message}")
                            }
                            if (feedFailure == null) {
                                peerMax = conn.session.peerMaxConcurrentStreams()
                                conn.sessionCondition.signalAll()
                            }
                        }
                    } finally {
                        conn.sessionLock.unlock()
                    }
                    if (feedFailure != null) {
                        evictAndClose(conn, feedFailure)
                        return
                    }
                    val alive = afterFeed(conn, peerMax, goawayLast, releaseIds)
                    if (!alive) return
                    conn.flushOutbound(false)
                }
            } catch (failure: Throwable) {
                evictAndClose(conn, failure)
            }
        }

        private fun nextReaderTimeoutMs(conn: UpstreamH2Conn): Int {
            poolLock.lock()
            try {
                conn.sessionLock.lock()
                try {
                    if (conn.streams.isEmpty()) {
                        val ttlMs = state.idleTtlMs.coerceAtLeast(0L)
                        if (ttlMs <= 0L) return 1
                        val elapsed = System.nanoTime() - conn.entry.lastUsedNanos
                        val remaining = ttlMs * 1_000_000L - elapsed
                        return ((remaining.coerceAtLeast(0L) + 999_999L) / 1_000_000L)
                            .coerceIn(1L, ttlMs).toInt()
                    }
                    return if (conn.streams.values.any { !it.streaming }) UPSTREAM_H2_NONSTREAMING_TIMEOUT_MS
                    else UPSTREAM_H2_STREAMING_TIMEOUT_MS
                } finally { conn.sessionLock.unlock() }
            } finally { poolLock.unlock() }
        }

        private fun evictIfIdleExpired(conn: UpstreamH2Conn): Boolean {
            var close = false
            poolLock.lock()
            try {
                conn.sessionLock.lock()
                try {
                    if (conn.closed || conn.nativeClosed) {
                        close = true
                    } else {
                        val ttlNanos = state.idleTtlMs.coerceAtLeast(0L) * 1_000_000L
                        val now = System.nanoTime()
                        if (conn.entry.activeStreams.isEmpty() &&
                            now - conn.entry.lastUsedNanos >= ttlNanos) {
                            evictLocked(conn, IOException("Upstream HTTP/2 idle timeout"))
                            close = true
                        }
                    }
                } finally { conn.sessionLock.unlock() }
            } finally { poolLock.unlock() }
            if (close) conn.closeTlsOnce()
            return close
        }

        fun closeAll() {
            val closing = ArrayList<UpstreamH2Conn>()
            poolLock.lock()
            try {
                val entries = state.entries.toList()
                for (entry in entries) {
                    val conn = conns.remove(entry) ?: continue
                    conn.sessionLock.lock()
                    try {
                        evictLocked(conn, IOException("Proxy stopped"))
                    } finally { conn.sessionLock.unlock() }
                    closing += conn
                }
                state.entries.clear()
                poolChanged.signalAll()
            } finally { poolLock.unlock() }
            for (conn in closing) conn.closeTlsOnce()
        }
    }

    // ---------------------------------------------------------------------
    // Client-facing HTTP/2 termination (RFC 9113) and HTTP/1.1 bridging.
    // RFC 8441 extended CONNECT is refused rather than half-implemented.
    // ---------------------------------------------------------------------

    private fun h2Connection(client: SSLSocket, host: String, port: Int, tunnelHistory: TunnelHistory?) {
        H2ServerConnection(client, host, port, tunnelHistory).run()
    }

    private inner class H2ServerConnection(
        private val client: SSLSocket,
        private val host: String,
        private val port: Int,
        private val tunnelHistory: TunnelHistory?
    ) {
        private val session = H2Session.open(false) ?: throw IOException("HTTP/2 session unavailable")
        private val input: InputStream
        private val output: OutputStream
        init {
            try {
                input = client.getInputStream()
                output = client.getOutputStream()
            } catch (error: Throwable) {
                // A reset between the TLS handshake and stream lookup must not leak the native handle.
                session.close()
                throw error
            }
        }

        /** Guards every server-session JNI call and all mutable connection state. */
        private val sessionLock = java.util.concurrent.locks.ReentrantLock()
        private val sessionCondition = sessionLock.newCondition()
        /** Guards wire writes only; it is never acquired while [sessionLock] is held. */
        private val writeLock = java.util.concurrent.locks.ReentrantLock()
        /** Wire bytes drained from the native session, guarded by [writeLock]. */
        private val outbound = ByteArrayOutputStream(H2_WRITE_BATCH_BYTES)
        private var flushScheduled: java.util.concurrent.ScheduledFuture<*>? = null
        private val flushRequested = java.util.concurrent.atomic.AtomicBoolean(false)
        private val immediateFlush = java.util.concurrent.atomic.AtomicBoolean(false)
        /** Bounded worker pool: a worker may block on flow control or an origin, never on client input. */
        private val workerPool = ThreadPoolExecutor(8, 8, 30L, TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue<Runnable>(), daemon("t4xsuite-h2-worker")).apply {
            allowCoreThreadTimeOut(true)
        }
        // All of the following are sessionLock-guarded.
        private val streams = java.util.TreeMap<Int, H2Pending>()
        private val aborted = HashSet<Int>()
        private val ready = java.util.ArrayDeque<H2Pending>()
        private val tunnels = java.util.TreeMap<Int, H2Tunnel>()
        /** Client-facing origin sockets owned by live streams, cancelled by a client RST_STREAM. */
        private val activeUpstreams = HashMap<Int, Socket>()
        /** Pooled upstream H2 stream cancel handles, invoked only outside [sessionLock]. */
        private val activePooledCancels = HashMap<Int, () -> Unit>()
        private var ended = false
        private var closed = false

        fun run() {
            try {
                val preface = readExact(input, 24) ?: throw IOException("Missing HTTP/2 preface")
                if (preface.toString(StandardCharsets.ISO_8859_1) != "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n")
                    throw IOException("Invalid HTTP/2 preface")
                feedBytes(preface).forEach(::dispatch)
                while (running) {
                    if (sessionLock.withLock { ended || closed }) break
                    val dispatched = readClientBytes() ?: break
                    dispatched.forEach(::dispatch)
                    drainTunnels()
                    // A worker that lost the write lock leaves the flag set; drain it after every poll
                    // (including idle timeouts) so client-bound frames cannot wait for the next read.
                    if (flushRequested.get() || immediateFlush.get()) flushOutbound()
                }
            } finally {
                shutdown()
            }
        }

        /** This thread is the only reader of [input]; the read always happens outside all locks. */
        private fun readClientBytes(): List<H2Pending>? {
            // Poll while a worker owns a stream/tunnel so an asynchronously registered tunnel
            // (extended CONNECT) and origin->client frames are drained promptly; idle stays at 15s.
            client.soTimeout = sessionLock.withLock {
                if (tunnels.isEmpty() && streams.isEmpty()) 15_000 else 25
            }
            val buffer = ByteArray(16 * 1024)
            val count = try { input.read(buffer) } catch (_: SocketTimeoutException) { return emptyList() }
            if (count < 0) return null
            return feedBytes(buffer.copyOf(count))
        }

        /**
         * Ingests client bytes under [sessionLock], then performs the upstream-side work (origin
         * writes, tunnel shutdowns, socket closes, credit retries) and wire flush outside it.
         */
        private fun feedBytes(bytes: ByteArray): List<H2Pending> {
            val dispatched = ArrayList<H2Pending>()
            val tunnelInbound = ArrayList<Pair<H2Tunnel, ByteArray>>()
            val credit = ArrayList<Pair<Int, Int>>()
            val shutdownTunnels = ArrayList<H2Tunnel>()
            val endedTunnels = ArrayList<H2Tunnel>()
            val cancelledUpstreams = ArrayList<Socket>()
            val cancelledPooled = ArrayList<() -> Unit>()
            sessionLock.lock()
            try {
                if (closed) return emptyList()
                val events = session.feed(bytes) ?: throw IOException("HTTP/2 protocol error")
                for (event in events) when (event) {
                    is H2Event.Headers -> {
                        if (event.response || event.streamId in aborted) continue
                        if (streams[event.streamId] != null) { resetLocked(event.streamId, 1); continue }
                        val head = NativeProtocols.h2HeadersToHttp1(event.headers)
                            ?: throw IOException("Invalid HTTP/2 request headers")
                        val pending = H2Pending(event.streamId, head)
                        streams[event.streamId] = pending
                        if (head.protocol != null) {
                            if (head.method != "CONNECT" || !head.protocol.equals("websocket", true)) {
                                resetLocked(event.streamId, 1)
                                continue
                            }
                            // Extended CONNECT keeps the stream open, so it cannot wait for END_STREAM.
                            pending.dispatched = true
                            ready.add(pending)
                        }
                    }
                    is H2Event.Data -> {
                        if (event.response || event.streamId in aborted) continue
                        val tunnel = tunnels[event.streamId]
                        if (tunnel != null) {
                            if (event.payload.isNotEmpty()) tunnelInbound += tunnel to event.payload
                            if (!tunnel.aborted.get() && event.flowLength > 0) credit += event.streamId to event.flowLength
                            continue
                        }
                        val stream = streams[event.streamId] ?: continue
                        if (stream.body.size() + event.payload.size > H2_MAX_REQUEST_BODY) {
                            resetLocked(event.streamId, 8)
                            continue
                        }
                        stream.body.write(event.payload)
                        if (event.flowLength > 0) credit += event.streamId to event.flowLength
                    }
                    is H2Event.End -> {
                        if (event.response || event.streamId in aborted) continue
                        val tunnel = tunnels[event.streamId]
                        if (tunnel != null) { shutdownTunnels += tunnel; continue }
                        val stream = streams[event.streamId] ?: continue
                        stream.complete = true
                        if (!stream.dispatched) { stream.dispatched = true; ready.add(stream) }
                    }
                    is H2Event.Trailers -> {
                        val tunnel = tunnels[event.streamId]
                        if (tunnel != null) endedTunnels += tunnel else resetLocked(event.streamId, 1)
                    }
                    is H2Event.Reset -> {
                        // Track only a live stream: a late reset for an unknown id must not grow [aborted] forever.
                        if (streams.containsKey(event.streamId)) aborted += event.streamId
                        streams.remove(event.streamId)
                        activeUpstreams.remove(event.streamId)?.let { cancelledUpstreams += it }
                        activePooledCancels.remove(event.streamId)?.let { cancelledPooled += it }
                        tunnels.remove(event.streamId)?.let { endedTunnels += it }
                    }
                    is H2Event.Goaway -> ended = true
                    is H2Event.Discarded -> Unit
                    is H2Event.PushPromise -> Unit
                    is H2Event.Failure -> throw IOException("HTTP/2 error ${event.code}: ${event.message}")
                }
                while (true) {
                    val pending = ready.pollFirst() ?: break
                    if (pending.id !in aborted) dispatched += pending
                }
                sessionCondition.signalAll()
            } finally { sessionLock.unlock() }
            for ((tunnel, payload) in tunnelInbound) {
                if (tunnel.aborted.get()) continue
                val queued = runCatching { tunnel.inbound.offer(payload, 1, TimeUnit.SECONDS) }.getOrDefault(false)
                if (!queued) { finishTunnel(tunnel); reset(tunnel.streamId, 8) }
            }
            for (tunnel in shutdownTunnels) if (!tunnel.aborted.get()) runCatching { tunnel.origin.shutdownOutput() }
            for (tunnel in endedTunnels) finishTunnel(tunnel)
            for (socket in cancelledUpstreams) runCatching { socket.close() }
            for (cancel in cancelledPooled) runCatching { cancel() }
            applyCredit(credit)
            flushOutbound()
            return dispatched
        }

        /**
         * Drain native outbound into the bounded per-connection batch under the write lock. Bursts
         * flush once at [H2_WRITE_BATCH_BYTES] or after [H2_WRITE_FLUSH_DELAY_MS]; never blocks a
         * caller that lost the lock to a slow client write (the flag remains for the lock owner).
         */
        private fun flushOutbound(force: Boolean = false) {
            if (force) immediateFlush.set(true)
            flushRequested.set(true)
            drainOutbound()
        }

        private fun drainOutbound() {
            while (flushRequested.get() || immediateFlush.get()) {
                if (!writeLock.tryLock()) return
                try {
                    while (true) {
                        val force = immediateFlush.getAndSet(false)
                        val drain = flushRequested.getAndSet(false)
                        if (!drain && !force) break
                        if (drain) drainNativeOutboundLocked()
                        if (outbound.size() > 0) {
                            if (force || outbound.size() >= H2_WRITE_BATCH_BYTES) flushWireLocked()
                            else ensureFlushScheduledLocked()
                        }
                    }
                } finally { writeLock.unlock() }
            }
        }

        /** Caller holds [writeLock]; lock order is always writeLock -> sessionLock. */
        private fun drainNativeOutboundLocked() {
            val chunk = sessionLock.withLock { session.takeOutbound() }
            if (chunk.isNotEmpty()) outbound.write(chunk)
        }

        /** Caller holds [writeLock]. One delayed task flushes partial batches without per-frame timers. */
        private fun ensureFlushScheduledLocked() {
            if (flushScheduled != null) return
            flushScheduled = h2FlushDeadlines.schedule({ flushOutbound(force = true) },
                H2_WRITE_FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
        }

        /** Caller holds [writeLock]. Serializes one wire write and flush for the whole batch. */
        private fun flushWireLocked() {
            val pendingSchedule = flushScheduled
            flushScheduled = null
            pendingSchedule?.cancel(false)
            val count = outbound.size()
            if (count == 0) return
            try { outbound.writeTo(output) } finally { outbound.reset() }
            output.flush()
        }

        /** Final shutdown drain: blocks once so a queued GOAWAY/RST_STREAM still reaches the wire. */
        private fun flushOutboundBlocking() {
            flushRequested.set(true)
            immediateFlush.set(true)
            writeLock.lock()
            try {
                val pendingSchedule = flushScheduled
                flushScheduled = null
                pendingSchedule?.cancel(false)
                while (true) {
                    val force = immediateFlush.getAndSet(false)
                    val drain = flushRequested.getAndSet(false)
                    if (!drain && !force) break
                    if (drain) drainNativeOutboundLocked()
                    if (outbound.size() > 0) flushWireLocked()
                }
                drainNativeOutboundLocked()
                if (outbound.size() > 0) flushWireLocked()
            } finally { writeLock.unlock() }
        }

        private fun shutdown() {
            val cancelledUpstreams = ArrayList<Socket>()
            val cancelledPooled = ArrayList<() -> Unit>()
            sessionLock.withLock {
                closed = true
                ended = true
                sessionCondition.signalAll()
                cancelledUpstreams += activeUpstreams.values
                activeUpstreams.clear()
                cancelledPooled += activePooledCancels.values
                activePooledCancels.clear()
            }
            for (socket in cancelledUpstreams) runCatching { socket.close() }
            for (cancel in cancelledPooled) runCatching { cancel() }
            val tunnelsToClose = sessionLock.withLock { tunnels.values.toList().also { tunnels.clear() } }
            for (tunnel in tunnelsToClose) { tunnel.aborted.set(true); closeTunnel(tunnel) }
            workerPool.shutdownNow()
            runCatching { flushOutboundBlocking() }
            sessionLock.withLock { runCatching { session.close() } }
        }

        private fun dispatch(stream: H2Pending) {
            try {
                workerPool.execute { handle(stream) }
            } catch (_: RejectedExecutionException) {
                // The connection is stopping; the pending stream is dropped with it.
            }
        }

        /** Worker-only retry of client receive-window credit, bounded and never on the reader thread. */
        private fun applyCredit(credit: List<Pair<Int, Int>>) {
            if (credit.isEmpty()) return
            credit@ for ((streamId, flow) in credit) {
                var attempts = 0
                while (true) {
                    val accepted: Boolean
                    sessionLock.lock()
                    try {
                        if (closed || aborted.contains(streamId)) {
                            continue@credit
                        }
                        accepted = session.consumeWindow(streamId, flow)
                    } finally { sessionLock.unlock() }
                    if (accepted) break
                    // Room is only freed by draining control output; batch accepted updates with feed's flush.
                    flushOutbound()
                    if (++attempts > 8) { reset(streamId, 8); break }
                }
            }
        }

        /** Queue-bound wait for the reader to make progress; never reads the client socket. */
        private fun awaitStream(streamId: Int) {
            sessionLock.lock()
            try {
                if (closed || aborted.contains(streamId)) throw H2StreamAbortedException()
                sessionCondition.await(250, TimeUnit.MILLISECONDS)
            } finally { sessionLock.unlock() }
        }

        private fun resetLocked(streamId: Int, code: Int) {
            aborted += streamId
            streams.remove(streamId)
            session.reset(streamId, code)
        }

        private fun reset(streamId: Int, code: Int) {
            sessionLock.withLock { resetLocked(streamId, code) }
            runCatching { flushOutbound() }
        }

        private fun sendData(streamId: Int, payload: ByteArray, endStreamFlag: Boolean = false) {
            if (payload.isEmpty()) {
                if (endStreamFlag) endStream(streamId)
                return
            }
            var lastPending = Int.MAX_VALUE
            var deadline = System.nanoTime() + H2_STREAM_PROGRESS_NANOS
            // Queue the payload; output backpressure is retried after a flush, never by reading input.
            while (true) {
                var accepted = false
                var pending = 0
                sessionLock.lock()
                try {
                    if (closed || aborted.contains(streamId)) throw H2StreamAbortedException()
                    pending = session.pendingBytes()
                    accepted = session.sendData(streamId, payload, endStreamFlag)
                } finally { sessionLock.unlock() }
                if (pending < lastPending) { lastPending = pending; deadline = System.nanoTime() + H2_STREAM_PROGRESS_NANOS }
                // Drain the accepted DATA into the bounded batch (or its flush timer) immediately.
                flushOutbound()
                if (accepted) break
                if (System.nanoTime() > deadline) throw IOException("HTTP/2 flow-control timeout")
                awaitStream(streamId)
            }
            // Wait for the peer's window and the reader to drain queued DATA.
            while (true) {
                var pending = 0
                sessionLock.lock()
                try {
                    if (closed || aborted.contains(streamId)) throw H2StreamAbortedException()
                    pending = session.pendingBytes()
                } finally { sessionLock.unlock() }
                if (pending == 0) return
                flushOutbound()
                if (pending < lastPending) { lastPending = pending; deadline = System.nanoTime() + H2_STREAM_PROGRESS_NANOS }
                if (System.nanoTime() > deadline) throw IOException("HTTP/2 flow-control timeout")
                awaitStream(streamId)
            }
        }

        private fun endStream(streamId: Int) {
            val accepted = sessionLock.withLock {
                if (closed || aborted.contains(streamId)) throw H2StreamAbortedException()
                session.sendData(streamId, ByteArray(0), true)
            }
            if (!accepted) throw IOException("HTTP/2 END_STREAM rejected")
            flushOutbound()
        }

        private fun sendHeaders(streamId: Int, status: Int, fields: List<Pair<String, String>>, end: Boolean) {
            val head = H2Head(null, null, null, null, status, fields, emptySet())
            val headers = NativeProtocols.h2Http1ToHeaders(head) ?: throw IOException("Invalid HTTP/2 response headers")
            val accepted = sessionLock.withLock {
                if (closed || aborted.contains(streamId)) throw H2StreamAbortedException()
                session.sendHeaders(streamId, headers, end)
            }
            if (!accepted) throw IOException("HTTP/2 HEADERS rejected")
            flushOutbound()
        }

        private fun sendTrailers(streamId: Int, fields: List<Pair<String, String>>) {
            val headers = fields.map { ProtocolHeader.of(it.first.lowercase(Locale.ROOT), it.second) }
            val accepted = sessionLock.withLock {
                if (closed || aborted.contains(streamId)) throw H2StreamAbortedException()
                session.sendHeaders(streamId, headers, true)
            }
            if (!accepted) throw IOException("HTTP/2 trailers rejected")
            flushOutbound()
        }

        private fun sendError(stream: H2Pending, status: Int, text: String) {
            val streamId = stream.id
            try {
                val body = text.toByteArray()
                val isHead = stream.head.method.equals("HEAD", true)
                sendHeaders(streamId, status,
                    listOf("content-type" to "text/plain; charset=utf-8", "content-length" to body.size.toString()), end = isHead)
                if (isHead) return
                sendData(streamId, body)
                endStream(streamId)
            } catch (_: Exception) { reset(streamId, 8) }
        }

        private fun isAbortedOrClosed(streamId: Int): Boolean =
            sessionLock.withLock { closed || aborted.contains(streamId) }

        private fun registerUpstream(streamId: Int, socket: Socket) {
            val rejected: Boolean
            sessionLock.lock()
            try {
                rejected = closed || aborted.contains(streamId)
                if (!rejected) activeUpstreams[streamId] = socket
            } finally { sessionLock.unlock() }
            if (rejected) {
                // A late-connected socket must never leak once its stream is already cancelled.
                closeUpstream(socket)
                throw H2StreamAbortedException()
            }
        }

        private fun clearUpstream(streamId: Int): Socket? = sessionLock.withLock { activeUpstreams.remove(streamId) }

        private fun registerPooledUpstream(streamId: Int, cancel: () -> Unit) {
            val rejected = sessionLock.withLock {
                val no = closed || aborted.contains(streamId)
                if (!no) activePooledCancels[streamId] = cancel
                no
            }
            if (rejected) {
                runCatching { cancel() }
                throw H2StreamAbortedException()
            }
        }

        private fun clearPooledUpstream(streamId: Int) {
            sessionLock.withLock { activePooledCancels.remove(streamId) }
        }

        private fun handle(stream: H2Pending) {
            val streamId = stream.id
            try {
                if (stream.head.protocol != null) {
                    extendedConnect(stream)
                    return
                }
                exchange(stream)
            } catch (_: UploadLimit) {
                runCatching { sendError(stream, 413, "Request body too large") }
            } catch (_: ClientWriteFailure) {
                // The browser cancelled after delivery began.
            } catch (e: Exception) {
                if (e !is H2StreamAbortedException && !isAbortedOrClosed(streamId)) {
                    runCatching { sendError(stream, 502, "Upstream request failed") }
                }
            } finally {
                var upstream: Socket? = null
                sessionLock.lock()
                try {
                    streams.remove(streamId)
                    aborted.remove(streamId)
                    upstream = activeUpstreams.remove(streamId)
                    activePooledCancels.remove(streamId)
                } finally { sessionLock.unlock() }
                runCatching { upstream?.close() }
            }
        }

        private fun extendedConnect(stream: H2Pending) {
            val head = stream.head
            val authority = head.headers.firstOrNull { it.first.equals("Host", true) }?.second
                ?.takeIf { it.isNotEmpty() } ?: throw IOException("Missing HTTP/2 authority")
            val target = head.target?.takeIf { it.startsWith("/") } ?: throw IOException("Unsupported HTTP/2 path")
            if (head.scheme != null && !head.scheme.equals("https", true)) throw IOException("Unsupported HTTP/2 scheme")
            val supplied = head.headers.firstOrNull { it.first.equals("sec-websocket-key", true) }
                ?.second?.trim()?.takeIf { it.isNotEmpty() }
            val key = supplied ?: randomWebSocketKey()
            val version = head.headers.firstOrNull { it.first.equals("sec-websocket-version", true) }?.second?.trim()
            if (version != null && version != "13") throw IOException("Unsupported WebSocket version")
            val origin = dialInspectedUpstream(host, port, arrayOf("http/1.1"))
            var started = false
            var createdTunnel: H2Tunnel? = null
            try {
                origin.soTimeout = 15_000
                val request = StringBuilder()
                request.append("GET ").append(target).append(" HTTP/1.1\r\n")
                request.append("Host: ").append(authority).append("\r\n")
                request.append("Connection: Upgrade\r\nUpgrade: websocket\r\n")
                request.append("Sec-WebSocket-Key: ").append(key).append("\r\n")
                request.append("Sec-WebSocket-Version: 13\r\n")
                for ((name, value) in h2RequestFields(head.headers)) {
                    val lower = name.trim().lowercase(Locale.ROOT)
                    if (lower in setOf("host", "sec-websocket-key", "sec-websocket-version", "content-length")) continue
                    request.append(name).append(": ").append(value).append("\r\n")
                }
                request.append("\r\n")
                origin.getOutputStream().apply {
                    write(request.toString().toByteArray(StandardCharsets.ISO_8859_1)); flush()
                }
                val response = readHeader(origin.getInputStream())
                    ?: throw EOFException("Missing WebSocket upgrade")
                if (response.size > PlainHttpRequest.MAX_HEAD) throw IOException("WebSocket upgrade headers too large")
                if (responseStatus(response) != 101) throw IOException("WebSocket upgrade refused")
                val fields = responseFields(response)
                val accept = fields.singleOrNull { it.first == "sec-websocket-accept" }?.second.orEmpty()
                if (!fields.any { it.first == "upgrade" && it.second.equals("websocket", true) } ||
                    !fields.any { it.first == "connection" && it.second.split(',').any { token -> token.trim().equals("upgrade", true) } } ||
                    !NativeProtocols.wsVerifyAcceptKey(key, accept) ||
                    fields.any { it.first in setOf("content-length", "transfer-encoding") })
                    throw IOException("Invalid WebSocket upgrade")
                val negotiated = fields.filter {
                    it.first == "sec-websocket-protocol" || it.first == "sec-websocket-extensions"
                }
                val responseText = response.toString(StandardCharsets.ISO_8859_1)
                val deflateConfig = parseWsDeflateConfig(responseText)
                val negotiatedLines = responseText.split("\r\n").drop(1).filter { line ->
                    val name = line.substringBefore(':').trim()
                    name.equals("sec-websocket-protocol", true) ||
                        name.equals("sec-websocket-extensions", true)
                }
                val responseHeaders = "HTTP/1.1 200\r\n" +
                    (if (negotiatedLines.isEmpty()) "" else negotiatedLines.joinToString("\r\n") + "\r\n") + "\r\n"
                started = true
                sendHeaders(stream.id, 200, negotiated, false)
                val (clientToOrigin, originToClient) = openWebSocketPair()
                var clientCodec: WsDeflateCodec? = null
                val serverCodec = try {
                    clientCodec = WsDeflateCodec(WsDirection.CLIENT_TO_SERVER, deflateConfig)
                    WsDeflateCodec(WsDirection.SERVER_TO_CLIENT, deflateConfig)
                } catch (error: Throwable) {
                    clientCodec?.close()
                    runCatching { clientToOrigin.close() }
                    runCatching { originToClient.close() }
                    throw error
                }
                val tunnel = H2Tunnel(stream.id, origin, clientToOrigin, originToClient, clientCodec!!, serverCodec)
                createdTunnel = tunnel
                val row = ProxyExchange(serial.incrementAndGet(), "CONNECT", "https://$authority$target", true, now(),
                    ExchangeState.FORWARDED, status = 200,
                    request = "CONNECT https://$authority$target HTTP/1.1\r\nHost: $authority\r\n:protocol: websocket\r\n\r\n",
                    responseHeaders = responseHeaders, protocol = "WebSocket")
                tunnel.row = row
                sessionLock.lock()
                try {
                    if (closed || aborted.contains(stream.id)) throw H2StreamAbortedException()
                    tunnels[stream.id] = tunnel
                    // Hand any DATA that arrived before the handshake to the reader's relay queue,
                    // so the WsSession keeps a single (reader) owner.
                    if (stream.body.size() > 0) tunnel.inbound.offer(stream.body.toByteArray())
                    stream.body.reset()
                } finally { sessionLock.unlock() }
                if (tunnelHistory != null) {
                    add(row, supersededConnectId = tunnelHistory.connectEntryId)
                    tunnelHistory.connectEntryId = null
                } else add(row)
                changed(row)
                if (stream.complete) runCatching { origin.shutdownOutput() }
                tunnelIo.submit { readOrigin(tunnel) }
            } catch (_: Exception) {
                if (started) {
                    val tunnel = sessionLock.withLock { tunnels.remove(stream.id) }
                    when {
                        tunnel != null -> finishTunnel(tunnel)
                        createdTunnel != null -> closeTunnel(createdTunnel!!)
                        else -> closeUpstream(origin)
                    }
                    reset(stream.id, 8)
                } else {
                    closeUpstream(origin)
                    runCatching { sendError(stream, 502, "WebSocket upgrade failed") }
                }
            }
        }

        private fun relayClientData(tunnel: H2Tunnel, payload: ByteArray) {
            if (tunnel.aborted.get()) return
            try {
                val events = tunnel.clientToOrigin.feed(payload)
                    ?: throw IOException("WebSocket decode failed")
                val output = tunnel.origin.getOutputStream()
                for (event in events) when (event) {
                    is WsEvent.Frame -> {
                        val wire = NativeProtocols.wsEncodeFrame(event.opcode, event.fin, event.rsv1,
                            event.payload, client = true) ?: throw IOException("WebSocket encode failed")
                        output.write(wire)
                        tunnel.row?.let { appendStreamLog(it, tunnel.clientToOriginDeflate.logLine("CLIENT -> SERVER", event)) }
                    }
                    is WsEvent.Message -> Unit
                    is WsEvent.Failure -> throw IOException("WebSocket error ${event.code}: ${event.message}")
                }
                output.flush()
            } catch (_: Exception) {
                finishTunnel(tunnel)
                reset(tunnel.streamId, 8)
            }
        }

        /** Origin frames are queued so the connection thread remains the only H2 session user. */
        private fun readOrigin(tunnel: H2Tunnel) {
            try {
                val input = tunnel.origin.getInputStream()
                val buffer = ByteArray(16 * 1024)
                while (running && !tunnel.aborted.get()) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    val events = tunnel.originToClient.feed(buffer.copyOf(count))
                        ?: throw IOException("WebSocket decode failed")
                    for (event in events) when (event) {
                        is WsEvent.Frame -> {
                            val wire = NativeProtocols.wsEncodeFrame(event.opcode, event.fin, event.rsv1,
                                event.payload, client = false) ?: throw IOException("WebSocket encode failed")
                            tunnel.row?.let { appendStreamLog(it, tunnel.originToClientDeflate.logLine("SERVER -> CLIENT", event)) }
                            while (!tunnel.aborted.get()) {
                                if (tunnel.outbound.offer(wire, 200, TimeUnit.MILLISECONDS)) break
                            }
                        }
                        is WsEvent.Message -> Unit
                        is WsEvent.Failure -> throw IOException("WebSocket error ${event.code}: ${event.message}")
                    }
                }
            } catch (_: Exception) {
                // A closed origin ends the WebSocket; the sentinel below still releases the stream.
            } finally {
                while (!tunnel.aborted.get()) {
                    if (tunnel.outbound.offer(ByteArray(0), 200, TimeUnit.MILLISECONDS)) break
                }
            }
        }

        private fun drainTunnels() {
            val snapshot = sessionLock.withLock { tunnels.values.toList() }
            if (snapshot.isEmpty()) {
                if (flushRequested.get() || immediateFlush.get()) flushOutbound()
                return
            }
            val toClose = ArrayList<H2Tunnel>()
            // Client->origin relay stays on the reader thread (single WsSession owner), outside any lock.
            for (tunnel in snapshot) {
                if (tunnel.aborted.get()) { if (detachTunnel(tunnel)) toClose += tunnel; continue }
                while (!tunnel.aborted.get()) {
                    val payload = tunnel.inbound.poll() ?: break
                    relayClientData(tunnel, payload)
                }
            }
            sessionLock.lock()
            try {
                for (tunnel in tunnels.values.toList()) {
                    if (tunnel.aborted.get()) { if (detachTunnel(tunnel)) toClose += tunnel; continue }
                    while (session.pendingBytes() < 256 * 1024) {
                        val frame = tunnel.outbound.poll() ?: break
                        if (frame.isEmpty()) {
                            session.sendData(tunnel.streamId, ByteArray(0), true)
                            if (detachTunnel(tunnel)) toClose += tunnel
                            break
                        }
                        if (!session.sendData(tunnel.streamId, frame, false)) {
                            if (detachTunnel(tunnel)) toClose += tunnel
                            session.reset(tunnel.streamId, 8)
                            break
                        }
                    }
                }
            } finally { sessionLock.unlock() }
            for (tunnel in toClose) closeTunnel(tunnel)
            flushOutbound()
        }

        /** Marks a tunnel aborted and removes it from [tunnels]; callers close its sockets outside the lock. */
        private fun detachTunnel(tunnel: H2Tunnel): Boolean {
            if (!tunnel.aborted.compareAndSet(false, true)) return false
            sessionLock.withLock { tunnels.remove(tunnel.streamId) }
            return true
        }

        private fun finishTunnel(tunnel: H2Tunnel) {
            if (detachTunnel(tunnel)) closeTunnel(tunnel)
        }

        private fun closeTunnel(tunnel: H2Tunnel) {
            runCatching { tunnel.clientToOrigin.close() }
            runCatching { tunnel.originToClient.close() }
            closeUpstream(tunnel.origin)
            tunnel.clientToOriginDeflate.close()
            tunnel.originToClientDeflate.close()
        }

        private fun exchange(stream: H2Pending) {
            val head = stream.head
            val method = head.method?.takeIf { it.isNotEmpty() } ?: throw IOException("Missing HTTP/2 method")
            val target = head.target?.takeIf { it.startsWith("/") } ?: throw IOException("Unsupported HTTP/2 path")
            if (head.scheme != null && !head.scheme.equals("https", true)) throw IOException("Unsupported HTTP/2 scheme")
            val authority = head.headers.firstOrNull { it.first.equals("Host", true) }?.second
                ?.takeIf { it.isNotEmpty() } ?: throw IOException("Missing HTTP/2 authority")
            val url = "https://$authority$target"
            val body = stream.body.toByteArray()
            val type = head.headers.firstOrNull { it.first.equals("content-type", true) }?.second
            val rules = matchReplaceRules.toList().filter { it.enabled }
            val requestRules = rules.filter {
                it.type in setOf(MatchReplaceType.REQUEST_FIRST_LINE, MatchReplaceType.REQUEST_HEADER,
                    MatchReplaceType.REQUEST_BODY, MatchReplaceType.REQUEST_PARAM_NAME, MatchReplaceType.REQUEST_PARAM_VALUE)
            }
            val manual = interceptHttp && interceptRules.matches(method, url, type)
            if (body.size > PlainHttpRequest.MAX_BODY && (manual || requestRules.isNotEmpty()))
                throw UploadLimit()
            val raw = h2RequestRaw(method, url, head.headers, body)
            var wire = raw
            if (body.size <= PlainHttpRequest.MAX_BODY) {
                val parsed = PlainHttpRequest.parse(raw.toByteArray(StandardCharsets.ISO_8859_1), "https")
                    ?: throw IOException("Invalid HTTP/2 request")
                wire = MatchReplaceEngine.applyRequestRules(parsed, rules).raw
            }
            val row = ProxyExchange(serial.incrementAndGet(), method, url, true, now(),
                ExchangeState.CAPTURED, request = wire, protocol = "HTTP/2")
            if (tunnelHistory != null) {
                add(row, supersededConnectId = tunnelHistory.connectEntryId)
                tunnelHistory.connectEntryId = null
            } else add(row)
            var paused: InterceptedRequest? = null
            if (interceptHttp && body.size <= PlainHttpRequest.MAX_BODY) {
                val current = PlainHttpRequest.parse(wire.toByteArray(StandardCharsets.ISO_8859_1), "https")
                    ?: throw IOException("Invalid HTTP/2 request")
                val contentType = current.raw.substringBefore("\r\n\r\n").split("\r\n").drop(1)
                    .firstOrNull { it.substringBefore(':').equals("content-type", true) }?.substringAfter(':')?.trim()
                if (interceptRules.matches(current.method, current.target, contentType)) {
                    synchronized(requestQueueLock) {
                        if (!running) return
                        val request = InterceptedRequest(row, wire, queueNumber = requestQueueSequence + 1,
                            decisionLock = requestQueueLock, onResolved = ::removePendingRequest)
                        if (pending.offer(request)) {
                            requestQueueSequence = request.queueNumber
                            row.state = ExchangeState.PAUSED
                            paused = request
                        } else {
                            row.state = ExchangeState.FAILED
                            changed(row)
                            sendError(stream, 503, "Interception queue full")
                            return
                        }
                    }
                }
            }
            paused?.let { request ->
                changed(row, spoolRequest = false)
                // H2 workers wait on CompletableFuture, not socket reads; do not overwrite the shared 25ms reader poll.
                val decision = run {
                    listener.waiting(request)
                    request.await()
                }
                when (decision) {
                    is Decision.Forward -> wire = decision.request
                    Decision.Drop -> {
                        row.state = ExchangeState.DROPPED
                        changed(row)
                        sendError(stream, 451, "Request dropped in T4X-SUITE")
                        return
                    }
                    Decision.Timeout -> {
                        row.state = ExchangeState.FAILED
                        changed(row)
                        sendError(stream, 504, "Request interception timed out")
                        return
                    }
                }
                if (PlainHttpRequest.parse(wire.toByteArray(StandardCharsets.ISO_8859_1), "https") == null) {
                    row.state = ExchangeState.FAILED
                    changed(row)
                    sendError(stream, 400, "Invalid edited request")
                    return
                }
            }
            row.request = wire
            row.state = ExchangeState.CAPTURED
            changed(row)
            val started = System.nanoTime()
            try {
                forwardH2(stream, wire, row, rules)
                if (row.state != ExchangeState.DROPPED && row.state != ExchangeState.FAILED) row.state = ExchangeState.FORWARDED
            } catch (failure: Exception) {
                row.state = if (row.status >= 200) ExchangeState.FORWARDED else ExchangeState.FAILED
                throw failure
            } finally {
                row.elapsedMs = (System.nanoTime() - started) / 1_000_000
                changed(row)
            }
        }

        private fun h2RequestRaw(method: String, url: String, headers: List<Pair<String, String>>, body: ByteArray): String {
            val builder = StringBuilder()
            builder.append(method).append(' ').append(url).append(" HTTP/1.1\r\n")
            // History keeps HTTP/1.1 wire syntax; upstream HTTP/2 filtering happens only at send time.
            for ((name, value) in headers) {
                val lower = name.trim().lowercase(Locale.ROOT)
                if (lower.isEmpty() || lower == "host" || lower == "content-length" || lower in H2_HOP ||
                    lower == "te" || lower == "trailer") continue
                builder.append(name).append(": ").append(value).append("\r\n")
            }
            val authority = java.net.URI(url).rawAuthority ?: ""
            builder.append("Host: ").append(authority).append("\r\n")
            // Do not invent a zero length on body-less methods; keep the client's own framing when it
            // sent a Content-Length, and always emit the real length once body bytes exist.
            if (body.isNotEmpty() || headers.any { it.first.equals("content-length", true) })
                builder.append("Content-Length: ").append(body.size).append("\r\n")
            builder.append("\r\n")
            if (body.isNotEmpty()) builder.append(body.toString(StandardCharsets.ISO_8859_1))
            return builder.toString()
        }

        private fun h2OriginRequest(wire: String): String {
            val split = wire.indexOf("\r\n\r\n")
            if (split < 0) throw IOException("Invalid request")
            val lines = wire.substring(0, split).split("\r\n")
            val start = lines.first().split(' ')
            if (start.size != 3) throw IOException("Invalid request line")
            val uri = java.net.URI(start[1])
            val target = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
            val fields = lines.drop(1).filter { ':' in it }
                .map { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
            val kept = h2RequestFields(fields).map { (name, value) -> "$name: $value" }
            return (listOf("${start[0]} $target HTTP/1.1") + kept).joinToString("\r\n") +
                "\r\n\r\n" + wire.substring(split + 4)
        }

        private fun parseUpstreamH2Request(wire: String): UpstreamH2RequestBody {
            val split = wire.indexOf("\r\n\r\n")
            if (split < 0) throw IOException("Invalid request")
            val lines = wire.substring(0, split).split("\r\n")
            val start = lines.first().split(' ')
            if (start.size != 3) throw IOException("Invalid request line")
            val uri = java.net.URI(start[1])
            val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
            val authority = uri.rawAuthority ?: throw IOException("Missing authority")
            val method = start[0]
            val fields = ArrayList<Pair<String, String>>()
            fields += "Host" to authority
            val requestFields = lines.drop(1).filter { ':' in it }
                .map { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
            val clientDeclaredLength = requestFields.any { it.first.equals("content-length", true) }
            for ((name, value) in h2RequestFields(requestFields)) {
                val lower = name.trim().lowercase(Locale.ROOT)
                if (lower == "host" || lower == "content-length") continue
                fields += name to value
            }
            val body = wire.substring(split + 4).toByteArray(StandardCharsets.ISO_8859_1)
            if (body.isNotEmpty() || (clientDeclaredLength && method.uppercase(Locale.ROOT) in H2_BODY_METHODS))
                fields += "Content-Length" to body.size.toString()
            val head = H2Head(method, path, "https", null, null, fields, emptySet())
            val headers = NativeProtocols.h2Http1ToHeaders(head)
                ?: throw IOException("Invalid upstream HTTP/2 headers")
            return UpstreamH2RequestBody(headers, body)
        }

        private fun forwardH2(stream: H2Pending, wire: String, row: ProxyExchange, rules: List<MatchReplaceRule>) {
            val request = parseUpstreamH2Request(wire)
            val key = UpstreamH2Key("https", host, port, if (!host.contains(':')) host else null)
            var retryCount = 0
            var headersSent = false
            while (true) {
                val attempt = upstreamH2Pool.acquire(host, port, key, request.headers, request.body.isEmpty())
                    ?: throw IOException("Upstream HTTP/2 pool unavailable")
                if (attempt is Http1Attempt) {
                    val tls = attempt.tls
                    registerUpstream(stream.id, tls)
                    try {
                        forwardUpstreamHttp1(stream, tls, wire, row, rules)
                    } finally {
                        clearUpstream(stream.id)
                        closeUpstream(tls)
                    }
                    return
                }
                val pooled = attempt as PooledAttempt
                var completed = false
                var retry = false
                var failure: Throwable? = null
                val cancel = { upstreamH2Pool.cancelStream(pooled.conn, pooled.stream, 8) }
                try {
                    registerPooledUpstream(stream.id, cancel)
                    forwardUpstreamH2Pooled(stream, pooled.conn, pooled.stream, request, row, rules) {
                        headersSent = true
                    }
                    completed = true
                } catch (e: UpstreamH2GoawayException) {
                    if (e.streamId > e.lastStreamId &&
                        canRetryGoawayUnprocessed(headersSent, true, retryCount)) {
                        retry = true
                    } else {
                        failure = IOException("Upstream HTTP/2 close")
                    }
                } catch (e: UpstreamH2ResetException) {
                    if (canRetryReset(e.errorCode, headersSent, true, retryCount)) retry = true
                    else failure = IOException("Upstream HTTP/2 reset")
                } catch (e: UpstreamH2StaleException) {
                    if (canRetryStaleIo(row.method, pooled.reused, headersSent, true, retryCount)) retry = true
                    else failure = IOException("Upstream HTTP/2 connection failed", e)
                } finally {
                    clearPooledUpstream(stream.id)
                    upstreamH2Pool.releaseStream(pooled.conn, pooled.stream, if (completed) null else 8)
                }
                failure?.let { throw it }
                if (retry) {
                    retryCount++
                    continue
                }
                return
            }
        }

        private fun sendDataChunked(streamId: Int, body: ByteArray, endStreamAtEnd: Boolean) {
            if (body.isEmpty()) {
                if (endStreamAtEnd) endStream(streamId)
                return
            }
            var offset = 0
            while (offset < body.size) {
                val count = minOf(H2_IO_BUFFER_BYTES, body.size - offset)
                val end = endStreamAtEnd && offset + count >= body.size
                sendData(streamId, body.copyOfRange(offset, offset + count), endStreamFlag = end)
                offset += count
            }
        }

        private fun shouldBufferH2Response(method: String, status: Int, mime: String, transfer: String?,
                                           declaredLength: Long?, rules: List<MatchReplaceRule>): Boolean {
            val hasBodyRules = rules.any { it.type == MatchReplaceType.RESPONSE_BODY }
            if (!interceptResponses && !hasBodyRules) return false
            if (isStreamingResponse(mime, transfer, host) || mime.equals("text/event-stream", true)) return false
            val noBody = method.equals("HEAD", true) || status in 100..199 || status == 204 || status == 304
            if (noBody) return declaredLength == null || declaredLength == 0L
            val maxBuf = if (interceptResponses && !hasBodyRules) MAX_INTERCEPT_BODY.toLong() else PlainHttpRequest.MAX_BODY.toLong()
            if (declaredLength != null && declaredLength !in 0L..maxBuf) return false
            return true
        }

        private fun deliverH2Response(stream: H2Pending, status: Int, rawHeaders: List<Pair<String, String>>,
                                      body: ByteArray, row: ProxyExchange, rules: List<MatchReplaceRule>,
                                      onHeadersSent: () -> Unit) {
            val statusLine = "HTTP/1.1 $status"
            val noBody = row.method.equals("HEAD", true) || status in 100..199 || status == 204 || status == 304
            val cleanFields = rawHeaders.filterNot {
                it.first.equals("transfer-encoding", true) || it.first.equals("trailer", true)
            }
            val activeRules = if (noBody) rules.filterNot { it.type == MatchReplaceType.RESPONSE_BODY } else rules
            val modified = MatchReplaceEngine.applyResponseRules(statusLine, cleanFields, body, activeRules, row.method)
            val safeFields = modified.headers.filterNot {
                it.first.equals("transfer-encoding", true) ||
                    it.first.equals("trailer", true) ||
                    (!noBody && it.first.equals("content-length", true))
            }
            val canonical = (listOf(statusLine) +
                safeFields.map { (name, value) -> "$name: $value" } +
                (if (noBody) emptyList() else listOf("Content-Length: ${modified.body.size}")) +
                "" +
                modified.body.toString(StandardCharsets.ISO_8859_1)
            ).joinToString("\r\n")
            val canonicalHead = canonical.substringBefore("\r\n\r\n") + "\r\n\r\n"
            row.status = status
            row.responseHeaders = canonicalHead
            row.responseBody = modified.body
            row.responseMime = responseMime(canonicalHead.toByteArray(StandardCharsets.ISO_8859_1))
            row.protocol = historyProtocol("HTTP/2", row.responseMime)
            var queueFull = false
            val paused = if (canonicalHead.length > PlainHttpRequest.MAX_HEAD) null else synchronized(requestQueueLock) {
                if (!running || !interceptResponses || !interceptRules.matches(row.method, row.target, row.responseMime, response = true)) null else {
                    val interceptedResponse = InterceptedResponse(row, canonical, decisionLock = requestQueueLock, onResolved = ::removePendingResponse)
                    if (pendingResponses.offer(interceptedResponse)) {
                        row.state = ExchangeState.PAUSED
                        interceptedResponse
                    } else {
                        queueFull = true
                        null
                    }
                }
            }
            if (queueFull) {
                // Queue is full: pass the response through cleanly instead of killing the page load with 503.
                row.state = ExchangeState.FORWARDED
                val outFields = h2ResponseFields(
                    status,
                    row.method,
                    safeFields,
                    if (noBody) null else modified.body.size.toLong()
                )
                changed(row)
                sendHeaders(stream.id, status, outFields, noBody || modified.body.isEmpty())
                onHeadersSent()
                if (!noBody && modified.body.isNotEmpty()) sendDataChunked(stream.id, modified.body, endStreamAtEnd = true)
                return
            }
            if (paused == null) {
                val outFields = h2ResponseFields(
                    status,
                    row.method,
                    safeFields,
                    if (noBody) null else modified.body.size.toLong()
                )
                changed(row)
                sendHeaders(stream.id, status, outFields, noBody || modified.body.isEmpty())
                onHeadersSent()
                if (!noBody && modified.body.isNotEmpty()) sendDataChunked(stream.id, modified.body, endStreamAtEnd = true)
                return
            }
            onHeadersSent()
            val decision = try {
                // H2 workers wait on CompletableFuture, not socket reads; do not overwrite the shared 25ms reader poll.
                listener.waiting(paused)
                changed(row, spoolResponse = false)
                paused.await()
            } finally { removePendingResponse(paused) }
            when (decision) {
                is ResponseDecision.Forward -> {
                    val split = decision.response.indexOf("\r\n\r\n")
                    if (split < 0) throw IOException("Invalid edited response")
                    val editedHead = decision.response.substring(0, split)
                    val editedLines = editedHead.split("\r\n")
                    val editedStatus = responseStatus(editedHead.toByteArray(StandardCharsets.ISO_8859_1))
                    if (editedStatus in 100..199) throw IOException("Edited response must be final")
                    val editedBody = decision.response.substring(split + 4).toByteArray(StandardCharsets.ISO_8859_1)
                    val editedNoBody = row.method.equals("HEAD", true) || editedStatus in setOf(204, 304)
                    if (editedNoBody && editedBody.isNotEmpty()) throw IOException("Body forbidden for edited response")
                    val editedFields = editedLines.drop(1).map {
                        it.substringBefore(':') to it.substringAfter(':').trim()
                    }
                    val outFields = h2ResponseFields(
                        editedStatus,
                        row.method,
                        editedFields,
                        if (editedNoBody) null else editedBody.size.toLong()
                    )
                    row.responseHeaders = editedHead + "\r\n\r\n"
                    row.responseBody = editedBody
                    row.status = editedStatus
                    row.responseMime = responseMime(row.responseHeaders.toByteArray(StandardCharsets.ISO_8859_1))
                    row.protocol = historyProtocol("HTTP/2", row.responseMime)
                    row.state = ExchangeState.FORWARDED
                    changed(row)
                    sendHeaders(stream.id, editedStatus, outFields, editedNoBody || editedBody.isEmpty())
                    if (!editedNoBody && editedBody.isNotEmpty()) sendDataChunked(stream.id, editedBody, endStreamAtEnd = true)
                }
                ResponseDecision.Drop -> {
                    sendError(stream, 451, "Response dropped in T4X-SUITE")
                    changed(row)
                }
                ResponseDecision.Timeout -> {
                    sendError(stream, 504, "Response interception timed out")
                    changed(row)
                }
            }
        }

        private fun forwardUpstreamH2Pooled(stream: H2Pending, conn: UpstreamH2Conn, upstreamStream: UpstreamH2Stream,
                                            request: UpstreamH2RequestBody, row: ProxyExchange,
                                            rules: List<MatchReplaceRule>, onHeadersSent: () -> Unit) {
            conn.sendRequestBody(upstreamStream, request.body)
            val headerRules = rules.filter { it.type == MatchReplaceType.RESPONSE_HEADER }
            var live: LiveSse? = null
            val capture = CaptureBuffer(row, { bytes, count -> live?.feed(bytes, count) },
                mediaCaptureCap(row.responseMime, host))
            var clientEnded = false
            var intercepted = false
            var buffering = false
            var bufferedStatus = 0
            var bufferedHeaders: List<Pair<String, String>> = emptyList()
            var bufferedOutFields: List<Pair<String, String>> = emptyList()
            val bufferedBody = ByteArrayOutputStream()
            fun flushBufferedToStream() {
                if (!buffering) return
                buffering = false
                sendHeaders(stream.id, bufferedStatus, bufferedOutFields, false)
                onHeadersSent()
                val prefix = bufferedBody.toByteArray()
                bufferedBody.reset()
                if (prefix.isNotEmpty()) {
                    capture.add(prefix, prefix.size)
                    sendDataChunked(stream.id, prefix, endStreamAtEnd = false)
                }
            }
            try {
                var done = false
                while (!done) {
                    val event = conn.nextResponseEvent(upstreamStream)
                    when (event) {
                        is UpstreamH2QueuedEvent.Headers -> {
                            if (clientEnded) continue
                            val upstreamHead = NativeProtocols.h2HeadersToHttp1(event.headers)
                                ?: throw IOException("Invalid upstream response headers")
                            val status = upstreamHead.status ?: throw IOException("Missing upstream status")
                            if (status in 100..199 && status != 101) continue
                            val noBody = row.method.equals("HEAD", true) || status == 204 || status == 304
                            val originLength = upstreamHead.headers
                                .singleOrNull { it.first.equals("content-length", true) }?.second?.toLongOrNull()
                            val headerMime = upstreamHead.headers
                                .firstOrNull { it.first.equals("content-type", true) }?.second
                                ?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() } ?: "text/plain"
                            if (shouldBufferH2Response(row.method, status, headerMime, null, originLength, rules)) {
                                if (noBody) {
                                    deliverH2Response(stream, status, upstreamHead.headers, ByteArray(0), row, rules, onHeadersSent)
                                    intercepted = true
                                    clientEnded = true
                                    return
                                }
                                val modified = MatchReplaceEngine.applyResponseRules("HTTP/1.1 $status",
                                    upstreamHead.headers, ByteArray(0), headerRules, row.method)
                                bufferedStatus = status
                                bufferedHeaders = upstreamHead.headers
                                bufferedOutFields = h2ResponseFields(status, row.method, modified.headers, originLength)
                                row.status = status
                                row.responseHeaders = "HTTP/1.1 $status" +
                                    bufferedOutFields.joinToString("") { "\r\n${it.first}: ${it.second}" } + "\r\n\r\n"
                                row.responseMime = responseMime(row.responseHeaders.toByteArray(StandardCharsets.ISO_8859_1))
                                row.protocol = historyProtocol("HTTP/2", row.responseMime)
                                conn.markStreaming(upstreamStream, false)
                                buffering = true
                                continue
                            }
                            val modified = MatchReplaceEngine.applyResponseRules("HTTP/1.1 $status",
                                upstreamHead.headers, ByteArray(0), headerRules, row.method)
                            val outFields = h2ResponseFields(status, row.method, modified.headers, originLength)
                            row.status = status
                            row.responseHeaders = "HTTP/1.1 $status" +
                                outFields.joinToString("") { "\r\n${it.first}: ${it.second}" } + "\r\n\r\n"
                            row.responseMime = responseMime(row.responseHeaders.toByteArray(StandardCharsets.ISO_8859_1))
                            row.protocol = historyProtocol("HTTP/2", row.responseMime)
                            val streaming = isStreamingResponse(row.responseMime, null, host)
                            conn.markStreaming(upstreamStream, streaming)
                            if (row.protocol == "SSE") live = LiveSse(row)
                            changed(row)
                            sendHeaders(stream.id, status, outFields, noBody)
                            onHeadersSent()
                            if (noBody) {
                                clientEnded = true
                                return
                            }
                        }
                        is UpstreamH2QueuedEvent.Data -> {
                            conn.consumeUpstreamWindow(upstreamStream, event.flowLength)
                            if (clientEnded) continue
                            if (event.payload.isEmpty()) continue
                            if (buffering) {
                                if (bufferedBody.size() + event.payload.size <= PlainHttpRequest.MAX_BODY) {
                                    bufferedBody.write(event.payload)
                                    continue
                                }
                                flushBufferedToStream()
                            }
                            capture.add(event.payload, event.payload.size)
                            sendData(stream.id, event.payload)
                        }
                        is UpstreamH2QueuedEvent.End -> {
                            if (buffering) {
                                buffering = false
                                deliverH2Response(stream, bufferedStatus, bufferedHeaders, bufferedBody.toByteArray(), row, rules, onHeadersSent)
                                intercepted = true
                                clientEnded = true
                            } else if (!clientEnded) {
                                endStream(stream.id)
                                clientEnded = true
                            }
                            done = true
                        }
                        is UpstreamH2QueuedEvent.Trailers -> {
                            if (clientEnded) continue
                            if (buffering) flushBufferedToStream()
                            val trailers = event.headers.map { it.nameText to it.valueText }
                            sendTrailers(stream.id, trailers)
                            clientEnded = true
                            done = true
                        }
                    }
                }
            } finally {
                var flushWindow = false
                conn.sessionLock.lock()
                try {
                    if (!conn.closed && !conn.nativeClosed && conn.pendingWindowFlushBytes > 0) {
                        conn.pendingWindowFlushBytes = 0
                        flushWindow = true
                    }
                } finally { conn.sessionLock.unlock() }
                if (flushWindow) {
                    runCatching { conn.flushOutbound(false) }
                }
                live?.close()
                if (!intercepted) capture.finish()
            }
        }

        private fun forwardUpstreamHttp1(stream: H2Pending, tls: SSLSocket, wire: String,
                                         row: ProxyExchange, rules: List<MatchReplaceRule>) {
            tls.getOutputStream().apply {
                write(h2OriginRequest(wire).toByteArray(StandardCharsets.ISO_8859_1)); flush()
            }
            tls.soTimeout = 15_000
            var response = readHeader(tls.getInputStream()) ?: throw EOFException("Missing upstream response")
            var interim = 0
            while (responseStatus(response) in 100..199) {
                if (++interim > 16 || response.size > PlainHttpRequest.MAX_HEAD)
                    throw IOException("Unsupported informational response")
                response = readHeader(tls.getInputStream()) ?: throw EOFException("Missing upstream response")
            }
            if (response.size > PlainHttpRequest.MAX_HEAD) throw IOException("Response headers too large")
            val status = responseStatus(response)
            val lines = response.toString(StandardCharsets.ISO_8859_1).split("\r\n")
            val fields = responseFields(response)
            val method = row.method
            val noBody = method.equals("HEAD", true) || status in 100..199 || status == 204 || status == 304
            val transfer = fields.singleOrNull { it.first == "transfer-encoding" }?.second
            val length = fields.singleOrNull { it.first == "content-length" }?.second?.toLongOrNull()
            val mime = responseMime(response)
            val streaming = isStreamingResponse(mime, transfer, host)
            val fixedEmpty = transfer == null && length == 0L
            val bodyless = noBody || fixedEmpty
            val headerRules = rules.filter { it.type == MatchReplaceType.RESPONSE_HEADER }
            if (shouldBufferH2Response(method, status, mime, transfer, length, rules)) {
                val rawHeaderFields = lines.drop(1).filter { ':' in it }
                    .map { it.substringBefore(':') to it.substringAfter(':').trim() }
                if (bodyless) {
                    deliverH2Response(stream, status, rawHeaderFields, ByteArray(0), row, rules) {}
                    return
                }
                val bodyInput = java.io.BufferedInputStream(tls.getInputStream(), H2_IO_BUFFER_BYTES)
                val modified = MatchReplaceEngine.applyResponseRules(lines.first(), fields, ByteArray(0), headerRules, method)
                val outFields = h2ResponseFields(status, method, modified.headers, length)
                when {
                    transfer != null -> {
                        val wireBuf = ByteArrayOutputStream()
                        val entity = ByteArrayOutputStream()
                        tls.soTimeout = 75_000
                        try {
                            copyChunked(bodyInput, wireBuf, entity = entity, maxEntity = PlainHttpRequest.MAX_BODY.toLong())
                            deliverH2Response(stream, status, rawHeaderFields, entity.toByteArray(), row, rules) {}
                            return
                        } catch (limit: ChunkEntityLimit) {
                            wireBuf.write(limit.line); wireBuf.write(crlf)
                            val replay = java.io.SequenceInputStream(java.io.ByteArrayInputStream(wireBuf.toByteArray()), bodyInput)
                            row.status = status
                            row.responseHeaders = lines.first() + outFields.joinToString("") { "\r\n${it.first}: ${it.second}" } + "\r\n\r\n"
                            row.responseMime = responseMime(row.responseHeaders.toByteArray(StandardCharsets.ISO_8859_1))
                            row.protocol = historyProtocol("HTTP/2", row.responseMime)
                            changed(row)
                            sendHeaders(stream.id, status, outFields, false)
                            val capture = CaptureBuffer(row, maxCaptureBytes = mediaCaptureCap(row.responseMime, host))
                            try { copyChunkedToH2(stream.id, replay, capture) } finally { capture.finish() }
                            return
                        } finally { tls.soTimeout = 15_000 }
                    }
                    length != null -> {
                        val body = readExact(bodyInput, length.toInt()) ?: throw EOFException("Truncated response body")
                        deliverH2Response(stream, status, rawHeaderFields, body, row, rules) {}
                        return
                    }
                    else -> {
                        val prefix = ByteArrayOutputStream()
                        val tmp = ByteArray(H2_IO_BUFFER_BYTES)
                        var overflow: ByteArray? = null
                        while (true) {
                            val count = bodyInput.read(tmp)
                            if (count < 0) break
                            if (prefix.size() + count > PlainHttpRequest.MAX_BODY) {
                                overflow = tmp.copyOf(count)
                                break
                            }
                            prefix.write(tmp, 0, count)
                        }
                        if (overflow == null) {
                            deliverH2Response(stream, status, rawHeaderFields, prefix.toByteArray(), row, rules) {}
                            return
                        }
                        row.status = status
                        row.responseHeaders = lines.first() + outFields.joinToString("") { "\r\n${it.first}: ${it.second}" } + "\r\n\r\n"
                        row.responseMime = responseMime(row.responseHeaders.toByteArray(StandardCharsets.ISO_8859_1))
                        row.protocol = historyProtocol("HTTP/2", row.responseMime)
                        changed(row)
                        sendHeaders(stream.id, status, outFields, false)
                        val capture = CaptureBuffer(row, maxCaptureBytes = mediaCaptureCap(row.responseMime, host))
                        try {
                            val firstPart = prefix.toByteArray()
                            if (firstPart.isNotEmpty()) {
                                capture.add(firstPart, firstPart.size)
                                sendDataChunked(stream.id, firstPart, endStreamAtEnd = false)
                            }
                            capture.add(overflow, overflow.size)
                            sendDataChunked(stream.id, overflow, endStreamAtEnd = false)
                            copyUntilCloseToH2(stream.id, bodyInput, capture, streaming)
                            endStream(stream.id)
                        } finally { capture.finish() }
                        return
                    }
                }
            }
            tls.soTimeout = if (streaming) 75_000 else 15_000
            val modified = MatchReplaceEngine.applyResponseRules(lines.first(), fields, ByteArray(0), headerRules, method)
            val outFields = h2ResponseFields(status, method, modified.headers, length)
            row.status = status
            row.responseHeaders = lines.first() + outFields.joinToString("") { "\r\n${it.first}: ${it.second}" } + "\r\n\r\n"
            row.responseMime = responseMime(row.responseHeaders.toByteArray(StandardCharsets.ISO_8859_1))
            row.protocol = historyProtocol("HTTP/2", row.responseMime)
            changed(row)
            sendHeaders(stream.id, status, outFields, bodyless)
            if (bodyless) return
            val live = if (row.protocol == "SSE") LiveSse(row) else null
            val capture = CaptureBuffer(row, { bytes, count -> live?.feed(bytes, count) },
                mediaCaptureCap(row.responseMime, host))
            try {
                // Decode HTTP/1.1 response framing before it reaches the H2 DATA sink; never forward
                // chunk-size lines, CRLFs or chunk trailers as body bytes.
                val bodyInput = java.io.BufferedInputStream(tls.getInputStream(), H2_IO_BUFFER_BYTES)
                when {
                    transfer != null -> copyChunkedToH2(stream.id, bodyInput, capture)
                    length != null -> copyExactToH2(stream.id, bodyInput, length, capture, streaming)
                    else -> {
                        copyUntilCloseToH2(stream.id, bodyInput, capture, streaming)
                        endStream(stream.id)
                    }
                }
            } finally {
                live?.close()
                capture.finish()
            }
        }

        /** Fixed-length upstream body: the last DATA frame carries END_STREAM directly. */
        private fun copyExactToH2(streamId: Int, input: InputStream, length: Long,
                                  capture: CaptureBuffer?, streaming: Boolean) {
            if (!streaming && length > 64L * 1024 * 1024) throw IOException("Response body too large")
            if (length <= 0L) { endStream(streamId); return }
            val buffer = ByteArray(H2_IO_BUFFER_BYTES)
            var remaining = length
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) throw EOFException("Truncated response body")
                capture?.add(buffer, count)
                remaining -= count
                sendData(streamId, buffer.copyOf(count), endStreamFlag = remaining == 0L)
            }
        }

        /** Close-delimited streaming body: flush each block promptly, then end on EOF. */
        private fun copyUntilCloseToH2(streamId: Int, input: InputStream, capture: CaptureBuffer?,
                                       streaming: Boolean) {
            val buffer = ByteArray(H2_IO_BUFFER_BYTES)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) return
                total += count
                if (!streaming && total > 64L * 1024 * 1024) throw IOException("Response body too large")
                capture?.add(buffer, count)
                sendData(streamId, buffer.copyOf(count))
            }
        }

        /**
         * HTTP/1.1 chunked upstream body decoded into H2 DATA/trailers. The final payload block is
         * held only while the next chunk header is already buffered, so a terminating chunk can put
         * END_STREAM on that DATA frame; when the origin pauses, the held block is flushed at once
         * so live streaming never waits for a future chunk.
         */
        private fun copyChunkedToH2(streamId: Int, input: InputStream, capture: CaptureBuffer) {
            val buffer = ByteArray(H2_IO_BUFFER_BYTES)
            var trailerBytes = 0
            var total = 0L
            var pending: ByteArray? = null
            while (true) {
                val line = readCrlfLine(input) ?: throw EOFException("Truncated chunk header")
                val chunkLine = line.toString(StandardCharsets.ISO_8859_1)
                val sizeText = chunkLine.substringBefore(';').trimEnd(' ', '\t')
                if (sizeText.isEmpty() || sizeText.any { it !in "0123456789abcdefABCDEF" })
                    throw IOException("Invalid chunk size")
                if (!validChunkExtensions(chunkLine.substring(sizeText.length)))
                    throw IOException("Invalid chunk extension")
                val size = sizeText.toLongOrNull(16) ?: throw IOException("Invalid chunk size")
                if (size > Long.MAX_VALUE - total) throw IOException("Response body too large")
                total += size
                if (size == 0L) {
                    val trailers = ArrayList<Pair<String, String>>()
                    while (true) {
                        val trailer = readCrlfLine(input) ?: throw EOFException("Truncated chunk trailer")
                        trailerBytes += trailer.size + 2
                        if (trailerBytes > PlainHttpRequest.MAX_HEAD) throw IOException("Response trailers too large")
                        if (trailer.isEmpty()) break
                        val text = trailer.toString(StandardCharsets.ISO_8859_1)
                        val name = text.substringBefore(':')
                        if (':' !in text || !headerName.matches(name) || forbiddenTrailer(name) ||
                            text.any { it.code < 32 && it != '\t' || it.code == 127 })
                            throw IOException("Invalid response trailer")
                        trailers += name to text.substringAfter(':').trim()
                    }
                    val held = pending
                    pending = null
                    if (trailers.isNotEmpty()) {
                        if (held != null) sendData(streamId, held)
                        sendTrailers(streamId, trailers)
                    } else if (held != null) {
                        sendData(streamId, held, endStreamFlag = true)
                    } else {
                        endStream(streamId)
                    }
                    return
                }
                pending?.let { sendData(streamId, it) }
                pending = null
                var remaining = size
                while (remaining > 0) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count < 0) throw EOFException("Truncated chunked response")
                    capture.add(buffer, count)
                    remaining -= count
                    val payload = buffer.copyOf(count)
                    if (remaining > 0) sendData(streamId, payload) else pending = payload
                }
                val cr = input.read()
                val lf = input.read()
                if (cr != '\r'.code || lf != '\n'.code) throw IOException("Malformed chunk terminator")
                if (pending != null && input.available() <= 0) {
                    pending?.let { sendData(streamId, it) }
                    pending = null
                }
            }
        }

        private fun flushUpstream(upstream: H2Session, tls: SSLSocket) {
            val out = upstream.takeOutbound()
            if (out.isNotEmpty()) tls.getOutputStream().apply { write(out); flush() }
        }

        /** Returns upstream DATA credit; a rejected call is retried only after flushing its control output. */
        private fun consumeUpstream(upstream: H2Session, tls: SSLSocket, bytes: Int) {
            if (bytes <= 0) return
            var attempts = 0
            while (!upstream.consumeWindow(1, bytes)) {
                if (++attempts > 8) throw IOException("Upstream HTTP/2 flow-control stalled")
                flushUpstream(upstream, tls)
            }
            flushUpstream(upstream, tls)
        }

        private fun forwardUpstreamH2(stream: H2Pending, tls: SSLSocket, wire: String,
                                      row: ProxyExchange, rules: List<MatchReplaceRule>) {
            val upstream = H2Session.open(true) ?: throw IOException("HTTP/2 client session unavailable")
            try {
                tls.getOutputStream().apply { write(upstream.takeOutbound()); flush() }
                val split = wire.indexOf("\r\n\r\n")
                if (split < 0) throw IOException("Invalid request")
                val lines = wire.substring(0, split).split("\r\n")
                val start = lines.first().split(' ')
                if (start.size != 3) throw IOException("Invalid request line")
                val uri = java.net.URI(start[1])
                val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
                val authority = uri.rawAuthority ?: throw IOException("Missing authority")
                val method = start[0]
                val fields = ArrayList<Pair<String, String>>()
                fields += "Host" to authority
                val requestFields = lines.drop(1).filter { ':' in it }
                    .map { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
                val clientDeclaredLength = requestFields.any { it.first.equals("content-length", true) }
                for ((name, value) in h2RequestFields(requestFields)) {
                    val lower = name.trim().lowercase(Locale.ROOT)
                    if (lower == "host" || lower == "content-length") continue
                    fields += name to value
                }
                val body = wire.substring(split + 4).toByteArray(StandardCharsets.ISO_8859_1)
                // Never invent a zero length on a body-less method; keep the client's own zero only
                // for body-capable methods, and always send the real length once body bytes exist.
                if (body.isNotEmpty() || (clientDeclaredLength && method.uppercase(Locale.ROOT) in H2_BODY_METHODS))
                    fields += "Content-Length" to body.size.toString()
                val head = H2Head(method, path, "https", null, null, fields, emptySet())
                val headers = NativeProtocols.h2Http1ToHeaders(head)
                    ?: throw IOException("Invalid upstream HTTP/2 headers")
                if (!upstream.sendHeaders(1, headers, body.isEmpty()))
                    throw IOException("HTTP/2 request headers rejected")
                if (body.isNotEmpty() && !upstream.sendData(1, body, true))
                    throw IOException("HTTP/2 request body rejected")
                tls.getOutputStream().apply { write(upstream.takeOutbound()); flush() }
                val headerRules = rules.filter { it.type == MatchReplaceType.RESPONSE_HEADER }
                var live: LiveSse? = null
                val capture = CaptureBuffer(row, { bytes, count -> live?.feed(bytes, count) },
                    mediaCaptureCap(row.responseMime, host))
                var streaming = false
                var clientEnded = false
                try {
                    var done = false
                    while (!done) {
                        tls.soTimeout = if (streaming) 75_000 else 15_000
                        val buffer = ByteArray(16 * 1024)
                        val count = try { tls.getInputStream().read(buffer) }
                            catch (_: SocketTimeoutException) { throw IOException("Upstream HTTP/2 timeout") }
                        if (count < 0) throw EOFException("Upstream HTTP/2 closed")
                        val events = upstream.feed(buffer.copyOf(count))
                            ?: throw IOException("Upstream HTTP/2 protocol error")
                        // Flush PING/SETTINGS ACKs before DATA can block on the client's receive window.
                        flushUpstream(upstream, tls)
                        for (event in events) when (event) {
                            is H2Event.Headers -> {
                                if (!event.response || clientEnded) continue
                                val upstreamHead = NativeProtocols.h2HeadersToHttp1(event.headers)
                                    ?: throw IOException("Invalid upstream response headers")
                                val status = upstreamHead.status ?: throw IOException("Missing upstream status")
                                // Interim informational responses must not close the stream or overwrite
                                // the final row (HTTP/2 forbids 101); keep reading until final headers.
                                if (status in 100..199 && status != 101) continue
                                val noBody = row.method.equals("HEAD", true) || status == 204 || status == 304
                                val modified = MatchReplaceEngine.applyResponseRules("HTTP/1.1 $status",
                                    upstreamHead.headers, ByteArray(0), headerRules, row.method)
                                // Preserve a valid origin representation length on an unmodified 200;
                                // an origin that omitted it (e.g. application/vnd.yt-ump) stays absent.
                                val originLength = upstreamHead.headers
                                    .singleOrNull { it.first.equals("content-length", true) }?.second?.toLongOrNull()
                                val outFields = h2ResponseFields(status, row.method, modified.headers, originLength)
                                row.status = status
                                row.responseHeaders = "HTTP/1.1 $status" +
                                    outFields.joinToString("") { "\r\n${it.first}: ${it.second}" } + "\r\n\r\n"
                                row.responseMime = responseMime(row.responseHeaders.toByteArray(StandardCharsets.ISO_8859_1))
                                row.protocol = historyProtocol("HTTP/2", row.responseMime)
                                streaming = isStreamingResponse(row.responseMime, null, host)
                                if (row.protocol == "SSE") live = LiveSse(row)
                                changed(row)
                                sendHeaders(stream.id, status, outFields, noBody)
                                // A bodyless final response ends the stream in these headers; never let
                                // a stray origin END_STREAM send a second END_STREAM (ProtocolError).
                                if (noBody) { clientEnded = true; return }
                            }
                            is H2Event.Data -> {
                                if (!event.response || clientEnded) {
                                    continue
                                }
                                consumeUpstream(upstream, tls, event.flowLength)
                                capture.add(event.payload, event.payload.size)
                                sendData(stream.id, event.payload)
                            }
                            is H2Event.End -> if (event.response) {
                                if (!clientEnded) { endStream(stream.id); clientEnded = true }
                                done = true
                            }
                            is H2Event.Trailers -> {
                                if (clientEnded) continue
                                val trailers = event.headers.map { it.nameText to it.valueText }
                                sendTrailers(stream.id, trailers)
                                clientEnded = true
                            }
                            is H2Event.Reset -> throw IOException("Upstream HTTP/2 reset")
                            is H2Event.Goaway -> if (!done) throw IOException("Upstream HTTP/2 closed")
                            is H2Event.Discarded -> Unit
                            is H2Event.PushPromise -> Unit
                            is H2Event.Failure -> throw IOException("Upstream HTTP/2 error ${event.code}: ${event.message}")
                        }
                        flushUpstream(upstream, tls)
                    }
                } finally {
                    live?.close()
                    capture.finish()
                }
            } finally { upstream.close() }
        }

        private fun h2ResponseFields(status: Int, method: String, fields: List<Pair<String, String>>,
                                     length: Long?): List<Pair<String, String>> =
            dev.t4xsuite.proxy.h2ResponseFields(status, method, fields, length)
    }

    private fun tunnel(client: Socket, header: ByteArray, line: String) {
        val connectParts = line.split(' ')
        val authority = connectParts.getOrNull(1)
        val row = ProxyExchange(serial.incrementAndGet(), "CONNECT", authority?.take(255) ?: "(invalid)", true, now(), ExchangeState.CONNECTED)
        add(row)
        val tunnelHistory = TunnelHistory(row.id)
        val parsed = authority?.let { runCatching { java.net.URI("http://$it") }.getOrNull() }
        val host = parsed?.host
        if (connectParts.size != 3 || connectParts[0] != "CONNECT" || connectParts[2] != "HTTP/1.1" ||
            host == null || parsed.port !in 1..65535 || parsed.rawUserInfo != null ||
            parsed.rawPath.isNotEmpty() || parsed.rawQuery != null || parsed.rawFragment != null ||
            !Regex("(?:[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:.]+]):[0-9]{1,5}").matches(authority.orEmpty()) ||
            header.size > PlainHttpRequest.MAX_HEAD) {
            row.state = ExchangeState.FAILED; respond(client, 400, "Invalid CONNECT target"); changed(row); return
        }
        var upstream: Socket? = null
        try {
            if (tlsInspection) {
                inspectTls(client, host, parsed.port, row, tunnelHistory)
                row.status = 200
                if (row.state != ExchangeState.FAILED) row.state = ExchangeState.FORWARDED
                changed(row)
                return
            }
            val remote = dialUpstream(host, parsed.port).also { upstream = it }
            client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            client.getOutputStream().flush()
            row.status = 200
            changed(row)
            relayDuplex(client, remote, halfClose = true)
            row.state = ExchangeState.FORWARDED
        } catch (_: Exception) {
            row.state = ExchangeState.FAILED
            // Never inject plaintext HTTP into an already established TLS byte stream.
            if (row.status != 200) runCatching { respond(client, 502, "HTTPS tunnel unavailable") }
        } finally {
            closeUpstream(upstream)
            row.elapsedMs = 0
            changed(row)
        }
    }

    private fun inspectTls(client: Socket, host: String, port: Int, row: ProxyExchange, tunnelHistory: TunnelHistory,
                           established: Boolean = true) {
        val ca = caIdentity ?: throw java.io.IOException("HTTPS inspection CA unavailable")
        var browserTls: SSLSocket? = null
        try {
            val serverContext = leafContext(ca, host)
            if (established) client.getOutputStream().apply {
                write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray()); flush()
            }
            row.status = 200
            changed(row)
            browserTls = (serverContext.socketFactory.createSocket(client, host, client.port, false) as SSLSocket).apply {
                useClientMode = false
                soTimeout = 15_000
                sslParameters = sslParameters.apply { applicationProtocols = arrayOf("h2", "http/1.1") }
                startHandshake()
            }
            if (negotiatedProtocol(browserTls!!) == "h2") {
                h2Connection(browserTls!!, host, port, tunnelHistory)
                return
            }
            val request = try { readRequest(browserTls!!.getInputStream(), "https", host, port, client = browserTls!!) }
                catch (_: UploadLimit) { respond(browserTls!!, 413, "Request body too large"); return }
                ?: throw java.io.IOException("Unsupported TLS request")
            // The persistent loop dials and verifies upstream TLS only after a Forward decision.
            persistent(browserTls!!, request, tlsHost = host, tlsPort = port, tunnelHistory = tunnelHistory)
        } finally {
            runCatching { browserTls?.close() }
        }
    }

    /** Reads the negotiated value without failing pre- or post-handshake edge states. */
    private fun negotiatedProtocol(tls: SSLSocket): String =
        selectedHttpProtocol(runCatching { tls.applicationProtocol }.getOrNull())

    /** Manual decisions may take 120s; restore the exchange's normal read timeout afterward. */
    private fun <T> withInterceptionTimeout(client: Socket, wait: () -> T): T {
        val timeout = client.soTimeout
        client.soTimeout = 125_000
        return try { wait() } finally { if (!client.isClosed) client.soTimeout = timeout }
    }

    private fun upstreamTls(upstreamRaw: Socket, host: String, port: Int, handshakeMs: Int,
                            alpn: Array<String> = arrayOf("http/1.1")): SSLSocket {
        val tls = SSLContext.getDefault().socketFactory.createSocket(upstreamRaw, host, port, true) as SSLSocket
        try {
            tls.soTimeout = handshakeMs.coerceAtMost(6_000)
            tls.sslParameters = tls.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                if (!host.contains(':')) serverNames = listOf(SNIHostName(host))
                applicationProtocols = alpn
            }
            tls.startHandshake()
            tls.soTimeout = 15_000
            trackSocket(tls)
            sockets.remove(upstreamRaw)
            return tls
        } catch (failure: Exception) { closeUpstream(tls); closeUpstream(upstreamRaw); throw failure }
    }

    /**
     * Returns the shared leaf server context for [host], single-flighted so concurrent hosts build
     * one context and never call JSSE's blocking keygen while holding the cache lock.
     */
    private fun leafContext(ca: CertificateAuthorityCore.Identity, host: String): SSLContext {
        val certHost = leafCertificateHost(host)
        val currentCa = ca
        var future: CompletableFuture<SSLContext>? = null
        var epoch = 0L
        var creator = false
        synchronized(leafContexts) {
            if (!running || caIdentity !== currentCa) throw IOException("HTTPS inspection CA changed")
            leafContexts[certHost]?.let { return it }
            val pending = inFlightLeafContexts[certHost]
            if (pending != null) {
                future = pending
            } else {
                val created = CompletableFuture<SSLContext>()
                inFlightLeafContexts[certHost] = created
                future = created
                epoch = leafCacheEpoch
                creator = true
            }
        }
        val pendingFuture = checkNotNull(future)
        if (!creator) {
            return try {
                pendingFuture.get()
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (failed: ExecutionException) {
                throw failed.cause ?: failed
            }
        }
        var result: SSLContext? = null
        var failure: Throwable? = null
        try {
            val leafPair = leafKeyPairFor(currentCa)
            val leaf = CertificateAuthorityCore.issueServer(currentCa, certHost, leafPair)
            result = buildLeafServerContext(currentCa.certificate, leaf)
        } catch (t: Throwable) {
            failure = t
        } finally {
            val completed = result
            synchronized(leafContexts) {
                if (completed != null && leafCacheEpoch == epoch) leafContexts[certHost] = completed
                if (inFlightLeafContexts[certHost] === pendingFuture) inFlightLeafContexts.remove(certHost)
            }
            if (completed != null) pendingFuture.complete(completed)
            else pendingFuture.completeExceptionally(failure ?: IllegalStateException("Leaf SSLContext build failed"))
        }
        return result ?: throw (failure ?: IllegalStateException("Leaf SSLContext build failed"))
    }

    /** Lazily generates one RSA-2048 key per CA identity, reused by every host of that CA. */
    private fun leafKeyPairFor(ca: CertificateAuthorityCore.Identity): KeyPair {
        synchronized(leafKeyLock) {
            val existing = leafKeyPair
            if (existing != null && leafKeyCa == ca.certificate) return existing
            val generated = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            leafKeyCa = ca.certificate
            leafKeyPair = generated
            return generated
        }
    }

    private fun readRequest(input: InputStream, scheme: String, tlsHost: String?, tlsPort: Int = 443, prefetched: ByteArray? = null, client: Socket): Inbound? {
        val head = prefetched ?: readHeader(input) ?: return null
        if (head.size > PlainHttpRequest.MAX_HEAD) throw java.io.IOException("Request headers too large")
        val rawHead = head.toString(StandardCharsets.ISO_8859_1)
        val lines = rawHead.substringBefore("\r\n\r\n").split("\r\n")
        if (lines.size > 101 || lines.drop(1).any { line ->
                ':' !in line || !headerName.matches(line.substringBefore(':')) ||
                    line.any { it.code < 32 && it != '\t' || it.code == 127 }
            }) throw IOException("Malformed request headers")
        val names = lines.drop(1).map { it.substringBefore(':').lowercase(Locale.ROOT) }
        if (names.groupingBy { it }.eachCount().any { (name, count) -> count > 1 && name in PlainHttpRequest.SINGLE_HEADERS })
            throw java.io.IOException("Duplicate request framing")
        val headers = headerValue(head)
        val transfer = headers["transfer-encoding"]
        val expect = headers["expect"]
        if ((transfer != null && (!transfer.equals("chunked", true) || headers.containsKey("content-length"))) ||
            (expect != null && !expect.equals("100-continue", true)) || headers.containsKey("te") ||
            (headers.containsKey("trailer") && transfer == null) || (expect != null && headers.containsKey("upgrade")))
            throw java.io.IOException("Unsupported request framing")
        val lengthText = headers["content-length"]
        if (lengthText != null && (lengthText.isEmpty() || lengthText.any { it !in '0'..'9' })) throw IOException("Invalid request length")
        val length = lengthText?.toLongOrNull() ?: if (lengthText == null) 0L else -1L
        if (length < 0) throw IOException("Invalid request length")
        if (length > maxUploadBytes) throw UploadLimit()
        if (headers.containsKey("upgrade") && (transfer != null || length > 0)) throw IOException("Upgrade body is unsupported")
        val trailers = lines.drop(1).filter { it.substringBefore(':').equals("trailer", true) }
            .flatMap { it.substringAfter(':').split(',') }
        trailers.forEach { name ->
            val field = name.trim()
            if (!headerName.matches(field) || forbiddenTrailer(field)) throw IOException("Invalid request trailer declaration")
        }
        val startLine = rawHead.substringBefore("\r\n").split(' ')
        if (startLine.size != 3) return null
        val target = if (startLine[1].startsWith("/")) {
            val authority = headers["host"] ?: return null
            "$scheme://$authority${startLine[1]}"
        } else startLine[1]
        val absolute = rawHead.replaceFirst(startLine[1], target)
        // Validate authority/header syntax before waiting for a body or contacting an origin.
        val skeleton = canonicalRequest(absolute, ByteArray(0))
        val parsed = PlainHttpRequest.parse(skeleton.toByteArray(StandardCharsets.ISO_8859_1), scheme) ?: return null
        if (tlsHost != null) {
            val url = java.net.URI(parsed.target)
            if (!url.host.equals(tlsHost, true) || (if (url.port > 0) url.port else 443) != tlsPort)
                throw IOException("TLS authority changed")
        }
        val rules = matchReplaceRules.toList()
        val headerRules = rules.filter { it.type != MatchReplaceType.REQUEST_BODY }
        val transformed = MatchReplaceEngine.applyRequestRules(parsed, headerRules, headersOnly = true)
        val type = transformed.raw.substringBefore("\r\n\r\n").split("\r\n").drop(1)
            .firstOrNull { it.substringBefore(':').equals("content-type", true) }?.substringAfter(':')?.trim()
        val manual = interceptHttp && interceptRules.matches(transformed.method, transformed.target, type)
        val formBody = transformed.raw.substringBefore("\r\n\r\n").split("\r\n").drop(1).any {
            it.substringBefore(':').equals("content-type", true) &&
                it.substringAfter(':').substringBefore(';').trim().equals("application/x-www-form-urlencoded", true)
        }
        val bodyRules = rules.any { it.enabled && (it.type == MatchReplaceType.REQUEST_BODY ||
            (it.type in setOf(MatchReplaceType.REQUEST_PARAM_NAME, MatchReplaceType.REQUEST_PARAM_VALUE) &&
                formBody)) }
        val upload = Upload(transfer != null, length, expect != null, trailers.takeIf { it.isNotEmpty() }?.joinToString(",") { it.trim() })
        if (!manual && !bodyRules && (transfer != null || length > 0 || expect != null))
            return Inbound(transformed, upload, keepAlive = permitsKeepAlive(parsed.raw))
        if (length > PlainHttpRequest.MAX_BODY) throw UploadLimit()
        if (expect != null) client.getOutputStream().apply { write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); flush() }
        val body = try { readUpload(input, upload) } catch (_: ChunkEntityLimit) { throw UploadLimit() }
        val complete = PlainHttpRequest.parse(canonicalRequest(absolute, body).toByteArray(StandardCharsets.ISO_8859_1), scheme) ?: return null
        return Inbound(MatchReplaceEngine.applyRequestRules(complete, rules), keepAlive = permitsKeepAlive(parsed.raw))
    }

    private fun canonicalRequest(head: String, body: ByteArray): String {
        val fields = head.substringBefore("\r\n\r\n").split("\r\n").filterNot {
            it.substringBefore(':').lowercase(Locale.ROOT) in setOf("content-length", "transfer-encoding", "expect", "trailer")
        }
        return (fields + "Content-Length: ${body.size}" + "" + body.toString(StandardCharsets.ISO_8859_1)).joinToString("\r\n")
    }

    /** Decode one entity while retaining only its first 1 MiB; wire framing is forwarded unchanged. */
    private fun readUpload(input: InputStream, upload: Upload, upstream: java.io.OutputStream? = null,
                           maxEntity: Long = PlainHttpRequest.MAX_BODY.toLong()): ByteArray {
        val body = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) = super.write(bytes, offset, minOf(length, PlainHttpRequest.MAX_BODY - size()))
        }
        val output = upstream ?: object : java.io.OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
        }
        if (upload.chunked) copyChunked(input, output, entity = body, maxEntity = maxEntity)
        else copyExact(input, output, upload.length, streaming = true, entity = body)
        output.flush()
        return body.toByteArray()
    }

    private fun normalize(request: PlainHttpRequest): String {
        val split = request.raw.indexOf("\r\n\r\n")
        val lines = request.raw.substring(0, split).split("\r\n")
        val path = java.net.URI(request.target).rawPath.ifEmpty { "/" } +
            java.net.URI(request.target).rawQuery?.let { "?$it" }.orEmpty()
        val start = "${request.method} $path HTTP/1.1"
        val kept = lines.drop(1).filterNot { it.substringBefore(':').equals("proxy-connection", true) || it.substringBefore(':').equals("connection", true) }
        val upgrade = lines.drop(1).any { it.substringBefore(':').equals("upgrade", true) }
        val connection = if (upgrade) listOf("Connection: Upgrade") else if (permitsKeepAlive(request.raw)) emptyList() else listOf("Connection: close")
        return (listOf(start) + kept + connection + "" + request.raw.substring(split + 4)).joinToString("\r\n")
    }

    private fun readHeader(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        while (out.size() <= PlainHttpRequest.MAX_HEAD) {
            val value = try { input.read() } catch (error: IOException) {
                if (out.size() > 0) throw IOException("Truncated HTTP header", error)
                throw error
            }
            if (value < 0) {
                if (out.size() != 0) throw IOException("Truncated HTTP header")
                return null
            }
            out.write(value)
            matched = when {
                matched == 0 && value == 13 -> 1
                matched == 1 && value == 10 -> 2
                matched == 2 && value == 13 -> 3
                matched == 3 && value == 10 -> return out.toByteArray()
                value == 13 -> 1
                else -> 0
            }
        }
        return out.toByteArray()
    }

    private fun headerValue(bytes: ByteArray): Map<String, String> {
        val lines = bytes.toString(StandardCharsets.ISO_8859_1).split("\r\n").drop(1)
        return lines.filter { ':' in it }.associate { it.substringBefore(':').trim().lowercase(Locale.ROOT) to it.substringAfter(':').trim() }
    }

    private fun readExact(input: InputStream, size: Int): ByteArray? {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = input.read(bytes, offset, size - offset)
            if (read < 0) return null
            offset += read
        }
        return bytes
    }

    private fun responseStatus(bytes: ByteArray): Int = bytes.toString(StandardCharsets.ISO_8859_1)
        .substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull() ?: 0

    private fun responseFields(header: ByteArray): List<Pair<String, String>> {
        val lines = header.toString(StandardCharsets.ISO_8859_1).split("\r\n").dropLastWhile { it.isEmpty() }
        if (lines.size > 101 || !statusLine.matches(lines.firstOrNull().orEmpty()))
            throw IOException("Invalid upstream status line")
        val fields = lines.drop(1).map { line ->
            val colon = line.indexOf(':')
            val name = line.substringBefore(':')
            if (colon <= 0 || !headerName.matches(name) ||
                line.any { it.code < 32 && it != '\t' || it.code == 127 }) throw IOException("Malformed upstream response header")
            name.lowercase(Locale.ROOT) to line.substring(colon + 1).trim()
        }
        if (fields.groupBy { it.first }.any { (name, values) -> values.size > 1 && name in setOf("content-length", "transfer-encoding") })
            throw IOException("Ambiguous upstream response framing")
        val length = fields.singleOrNull { it.first == "content-length" }?.second
        if (length != null && (length.isEmpty() || length.any { it !in '0'..'9' } || length.toLongOrNull() == null))
            throw IOException("Invalid upstream Content-Length")
        val transfer = fields.singleOrNull { it.first == "transfer-encoding" }?.second
        if (transfer != null && (!transfer.equals("chunked", true) || length != null)) throw IOException("Conflicting or unsupported upstream framing")
        return fields
    }

    private fun relayResponse(remote: Socket, header: ByteArray, method: String, row: ProxyExchange, out: ClientOutput,
                              input: InputStream = remote.getInputStream()) {
        val lines = header.toString(StandardCharsets.ISO_8859_1).split("\r\n")
        val fields = responseFields(header)
        val length = fields.singleOrNull { it.first == "content-length" }?.second?.toLong()
        val transfer = fields.singleOrNull { it.first == "transfer-encoding" }?.second

        // Streaming entities retain their framing and bytes; header rules can still operate.
        val ruleFields = lines.drop(1).dropLastWhile { it.isEmpty() }.map { it.substringBefore(':') to it.substringAfter(':').trim() }
        val modified = MatchReplaceEngine.applyResponseRules(lines.first(), ruleFields, ByteArray(0),
            matchReplaceRules.filter { it.type == MatchReplaceType.RESPONSE_HEADER }, requestMethod = method)
        // The real method drives noBody, but a header rule must never change the framing of bytes
        // already read from upstream: restore the origin Content-Length/Transfer-Encoding that
        // applyResponseRules may have recomputed for a non-HEAD response with an empty placeholder body.
        val framing = ruleFields.filter {
            it.first.equals("content-length", true) || it.first.equals("transfer-encoding", true)
        }
        val rewritten = if (modified.headers == ruleFields) modified.headers
            else modified.headers.filterNot {
                it.first.equals("content-length", true) || it.first.equals("transfer-encoding", true)
            } + framing
        val outgoing = if (rewritten == ruleFields) header else
            (listOf(lines.first()) + rewritten.map { "${it.first}: ${it.second}" } + "" + "").joinToString("\r\n").toByteArray(StandardCharsets.ISO_8859_1)
        row.responseHeaders = outgoing.toString(StandardCharsets.ISO_8859_1)
        row.responseMime = responseMime(outgoing)
        row.protocol = historyProtocol("HTTP/1.1", row.responseMime)
        val host = runCatching { java.net.URI(row.target).host }.getOrNull()
        val streaming = isStreamingResponse(responseMime(header), transfer, host) ||
            isStreamingResponse(row.responseMime, transfer, host)
        remote.soTimeout = if (streaming) 75_000 else 15_000
        val status = responseStatus(header)
        val live = if (row.protocol == "SSE") LiveSse(row) else null
        val capture = CaptureBuffer(row, { bytes, count -> live?.feed(bytes, count) }, mediaCaptureCap(row.responseMime, host))
        try {
            out.write(outgoing); out.flush()
            if (method.equals("HEAD", true) || status in 100..199 || status == 204 || status == 304) return
            when {
                transfer != null -> copyChunked(input, out, capture)
                length != null -> copyExact(input, out, length, capture, streaming)
                else -> copyUntilClose(input, out, capture, streaming)
            }
            out.flush()
        } finally {
            live?.close()
            capture.finish()
        }
    }

    private fun relayInterceptedResponse(remote: Socket, client: Socket, header: ByteArray, method: String, row: ProxyExchange, out: ClientOutput) {
        val status = responseStatus(header)
        val lines = header.toString(StandardCharsets.ISO_8859_1).split("\r\n").filter { it.isNotEmpty() }
        val fields = responseFields(header)
        val chunked = fields.any { it.first == "transfer-encoding" }
        if (chunked && !interceptResponses) {
            relayResponse(remote, header, method, row, out)
            return
        }
        val declaredLength = fields.singleOrNull { it.first == "content-length" }?.second?.toLongOrNull()
        val noBody = method.equals("HEAD", true) || status in 100..199 || status == 204 || status == 304
        // The manual editor validates entity length; representation-only lengths must stay on the wire.
        val maxInterceptBytes = MAX_INTERCEPT_BODY.toLong()
        if (responseMime(header).equals("text/event-stream", true) ||
            (noBody && fields.any { it.first == "content-length" } && declaredLength != 0L) ||
            (!noBody &&
             (!chunked && (declaredLength == null || declaredLength !in 0..maxInterceptBytes)))) {
            relayResponse(remote, header, method, row, out)
            return
        }
        val body = when {
            method.equals("HEAD", true) || status in 100..199 || status == 204 || status == 304 -> ByteArray(0)
            chunked -> {
                // Keep a bounded wire prefix so oversized entities can resume ordinary streaming.
                val wire = ByteArrayOutputStream()
                val entity = ByteArrayOutputStream()
                remote.soTimeout = 75_000
                try {
                    copyChunked(remote.getInputStream(), wire, entity = entity, maxEntity = maxInterceptBytes)
                } catch (limit: ChunkEntityLimit) {
                    wire.write(limit.line); wire.write(crlf)
                    val replay = java.io.SequenceInputStream(java.io.ByteArrayInputStream(wire.toByteArray()), remote.getInputStream())
                    relayResponse(remote, header, method, row, out, replay)
                    return
                } finally { remote.soTimeout = 15_000 }
                entity.toByteArray()
            }
            else -> {
                readExact(remote.getInputStream(), declaredLength!!.toInt()) ?: throw EOFException("Truncated response")
            }
        }
        val rules = if (method.equals("HEAD", true) || chunked) matchReplaceRules.filterNot { it.type == MatchReplaceType.RESPONSE_BODY } else matchReplaceRules
        val ruleFields = lines.drop(1).map { it.substringBefore(':') to it.substringAfter(':').trim() }
        val modified = MatchReplaceEngine.applyResponseRules(lines.first(), ruleFields, body, rules, method)
        row.responseBody = modified.body
        // Preserve end-to-end cookies/auth headers in browser traffic and History.
        val safeFields = modified.headers.filterNot { it.first.equals("transfer-encoding", true) ||
            (chunked && it.first.equals("trailer", true)) || (!noBody && it.first.equals("content-length", true)) }
        val canonical = (listOf(lines.first()) + safeFields.map { (name, value) -> "$name: $value" } +
            (if (noBody) emptyList() else listOf("Content-Length: ${modified.body.size}")) + "" + modified.body.toString(StandardCharsets.ISO_8859_1)).joinToString("\r\n")
        row.responseHeaders = canonical.substringBefore("\r\n\r\n") + "\r\n\r\n"
        row.responseMime = responseMime(canonical.substringBefore("\r\n\r\n").toByteArray(StandardCharsets.ISO_8859_1))
        row.protocol = historyProtocol("HTTP/1.1", row.responseMime)
        val paused = synchronized(requestQueueLock) {
            if (!running || !interceptResponses || !interceptRules.matches(method, row.target, row.responseMime, response = true)) null else {
                val response = InterceptedResponse(row, canonical, decisionLock = requestQueueLock, onResolved = ::removePendingResponse)
                if (pendingResponses.offer(response)) {
                    row.state = ExchangeState.PAUSED
                    response
                } else null
            }
        }
        if (paused == null) {
            out.apply { write(canonical.toByteArray(StandardCharsets.ISO_8859_1)); flush() }
            return
        }
        val decision = try {
            withInterceptionTimeout(client) {
                listener.waiting(paused)
                // Only the final Forward entity belongs in the History spool.
                changed(row, spoolResponse = false)
                paused.await()
            }
        } finally { removePendingResponse(paused) }
        when (decision) {
            is ResponseDecision.Forward -> out.apply {
                val editedStatus = responseStatus(decision.response.toByteArray(StandardCharsets.ISO_8859_1))
                if (editedStatus in 100..199) throw IOException("Edited response must be final")
                if ((method.equals("HEAD", true) || editedStatus in setOf(204, 304)) &&
                    decision.response.substringAfter("\r\n\r\n").isNotEmpty()) throw IOException("Body forbidden for edited response")
                row.responseHeaders = decision.response.substringBefore("\r\n\r\n") + "\r\n\r\n"
                row.responseBody = decision.response.substringAfter("\r\n\r\n").toByteArray(StandardCharsets.ISO_8859_1)
                row.status = responseStatus(decision.response.substringBefore("\r\n\r\n").toByteArray(StandardCharsets.ISO_8859_1))
                row.responseMime = responseMime(row.responseHeaders.toByteArray(StandardCharsets.ISO_8859_1))
                write(decision.response.toByteArray(StandardCharsets.ISO_8859_1)); flush()
            }
            ResponseDecision.Drop -> respond(client, 451, "Response dropped in T4X-SUITE")
            ResponseDecision.Timeout -> respond(client, 504, "Response interception timed out")
        }
    }

    private fun copyExact(input: InputStream, output: java.io.OutputStream, length: Long, capture: CaptureBuffer? = null,
                          streaming: Boolean = false, buffer: ByteArray = ByteArray(H2_IO_BUFFER_BYTES), entity: java.io.OutputStream? = null) {
        if (!streaming && length > 64L * 1024 * 1024) throw java.io.IOException("Response body too large")
        var remaining = length
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw EOFException("Truncated response body")
            capture?.add(buffer, count)
            entity?.write(buffer, 0, count)
            output.write(buffer, 0, count); output.flush()
            remaining -= count
        }
    }

    private fun copyUntilClose(input: InputStream, output: java.io.OutputStream, capture: CaptureBuffer? = null, streaming: Boolean = false) {
        val buffer = ByteArray(H2_IO_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            total += count
            if (!streaming && total > 64L * 1024 * 1024) throw java.io.IOException("Response body too large")
            capture?.add(buffer, count)
            output.write(buffer, 0, count); output.flush()
        }
    }

    private class ChunkEntityLimit(val line: ByteArray) : IOException("Chunked body exceeds edit limit")

    private fun copyChunked(input: InputStream, output: java.io.OutputStream, capture: CaptureBuffer? = null,
                            entity: java.io.OutputStream? = null, maxEntity: Long = Long.MAX_VALUE) {
        val buffer = ByteArray(H2_IO_BUFFER_BYTES)
        var trailerBytes = 0
        var metadataBytes = 0
        var total = 0L
        while (true) {
            val line = readCrlfLine(input) ?: throw EOFException("Truncated chunk header")
            val chunkLine = line.toString(StandardCharsets.ISO_8859_1)
            val sizeText = chunkLine.substringBefore(';').trimEnd(' ', '\t')
            if (sizeText.isEmpty() || sizeText.any { it !in "0123456789abcdefABCDEF" }) throw IOException("Invalid chunk size")
            if (!validChunkExtensions(chunkLine.substring(sizeText.length))) throw IOException("Invalid chunk extension")
            val size = sizeText.toLongOrNull(16) ?: throw java.io.IOException("Invalid chunk size")
            if (size > maxEntity - total) throw ChunkEntityLimit(line)
            total += size
            if (entity != null) {
                metadataBytes += line.size + 4
                if (metadataBytes > PlainHttpRequest.MAX_HEAD) throw IOException("Request chunk metadata too large")
            }
            output.write(line); output.write(crlf); output.flush()
            if (size == 0L) {
                while (true) {
                    val trailer = readCrlfLine(input) ?: throw EOFException("Truncated chunk trailer")
                    trailerBytes += trailer.size + 2
                    if (trailerBytes > PlainHttpRequest.MAX_HEAD) throw IOException("Response trailers too large")
                    if (trailer.isNotEmpty()) {
                        val text = trailer.toString(StandardCharsets.ISO_8859_1)
                        val name = text.substringBefore(':')
                        if (':' !in text || !headerName.matches(name) ||
                            forbiddenTrailer(name) ||
                            text.any { it.code < 32 && it != '\t' || it.code == 127 }) throw IOException("Invalid response trailer")
                    }
                    output.write(trailer); output.write(crlf)
                    if (trailer.isEmpty()) { output.flush(); return }
                }
            }
            copyExact(input, output, size, capture, streaming = true, buffer = buffer, entity = entity)
            val cr = input.read(); val lf = input.read()
            if (cr != '\r'.code || lf != '\n'.code) throw java.io.IOException("Malformed chunk terminator")
            output.write(crlf)
            output.flush()
        }
    }

    private fun forbiddenTrailer(name: String) = name.lowercase(Locale.ROOT) in setOf(
        "content-length", "transfer-encoding", "host", "connection", "proxy-connection", "keep-alive", "te",
        "expect", "upgrade", "trailer", "authorization", "proxy-authorization")

    private fun validChunkExtensions(text: String): Boolean {
        // Linear token/quoted-string parsing keeps adversarial long extensions off the regex stack.
        var at = 0
        fun whitespace() { while (at < text.length && text[at] in " \t") at++ }
        fun token(): Boolean {
            val start = at
            while (at < text.length && (text[at] in 'a'..'z' || text[at] in 'A'..'Z' ||
                    text[at] in '0'..'9' || text[at] in "!#$%&'*+.^_`|~-")) at++
            return at > start
        }
        while (at < text.length) {
            whitespace()
            if (at >= text.length || text[at++] != ';') return false
            whitespace()
            if (!token()) return false
            whitespace()
            if (at < text.length && text[at] == '=') {
                at++; whitespace()
                if (at < text.length && text[at] == '"') {
                    at++
                    var closed = false
                    while (at < text.length) {
                        var char = text[at++]
                        if (char == '"') { closed = true; break }
                        if (char == '\\') { if (at >= text.length) return false; char = text[at++] }
                        if (char.code < 32 && char != '\t' || char.code == 127) return false
                    }
                    if (!closed) return false
                } else if (!token()) return false
            }
        }
        return true
    }

    private fun readCrlfLine(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        while (out.size() <= PlainHttpRequest.MAX_HEAD) {
            val value = input.read()
            if (value < 0) return null
            if (value == '\r'.code) {
                if (input.read() != '\n'.code) throw java.io.IOException("Malformed line ending")
                return out.toByteArray()
            }
            if (value == '\n'.code) throw java.io.IOException("Malformed line ending")
            out.write(value)
        }
        throw java.io.IOException("Response line too large")
    }

    private inner class LiveSse(private val row: ProxyExchange) {
        private val session = runCatching { SseSession.open(false) }.getOrNull()
        private var failed = false

        fun feed(bytes: ByteArray, count: Int) {
            val decoder = session ?: return
            if (failed) return
            val items = runCatching { decoder.feed(bytes.copyOf(count)) }.getOrNull() ?: run {
                failed = true
                return
            }
            for (item in items) {
                appendStreamLog(row, sseLogLine(item))
                if (item is SseItem.Failure) failed = true
            }
        }

        fun close() {
            val decoder = session ?: return
            try {
                if (!failed) runCatching { decoder.flush() }.getOrNull()?.forEach { appendStreamLog(row, sseLogLine(it)) }
            } finally { runCatching { decoder.close() } }
        }
    }

    /** Bounded live History log: decoded frames/events appear before the stream ends. */
    private fun appendStreamLog(row: ProxyExchange, line: String) {
        var publish = false
        synchronized(historyLock) {
            if (history.find(row.id) == null) return
            val current = row.streamLog
            val header = STREAM_LOG_TRUNCATED + "\n"
            val body = if (current.startsWith(header)) current.substring(header.length) else current
            val limit = maxOf(256, MAX_STREAM_LOG - header.length)
            val entry = line.take(maxOf(0, limit - 1)) + "\n"
            row.streamLog = if (body.length + entry.length > limit) {
                val keep = maxOf(0, limit - entry.length)
                val tail = if (keep > 0 && body.length > keep) body.substring(body.length - keep) else ""
                header + tail + entry
            } else if (body !== current) {
                header + body + entry
            } else {
                body + entry
            }
            history.update(row)
            val now = System.nanoTime()
            if (now - lastStreamNotify >= TimeUnit.MILLISECONDS.toNanos(150)) {
                lastStreamNotify = now
                publish = true
            }
        }
        if (publish) listener.changed()
    }

    private inner class CaptureBuffer(private val row: ProxyExchange,
                                      private val onEntity: ((ByteArray, Int) -> Unit)? = null,
                                      private val maxCaptureBytes: Long = HistoryBodySpool.MAX_CAPTURE.toLong()) {
        private val disk = bodySpool?.capture(maxCaptureBytes)
        private val out = if (disk == null) ByteArrayOutputStream() else null
        private var available = true
        fun add(bytes: ByteArray, count: Int) {
            if (!available) return
            onEntity?.invoke(bytes, count)
            if (disk != null) try { disk.add(bytes, count) } catch (_: IOException) {
                available = false; disk.discard()
            }
            else out!!.write(bytes, 0, minOf(count.toLong(), (maxCaptureBytes - out.size()).coerceAtLeast(0L)).toInt())
        }
        fun finish() {
            if (!available) return
            if (disk == null) { row.responseBody = out!!.toByteArray(); return }
            if (synchronized(historyLock) { history.find(row.id) == null }) { disk.discard(); return }
            val saved = try { disk.finish() } catch (_: IOException) { disk.discard(); null } ?: return
            row.responseBodySpooling = true
            saved.whenComplete { ref, _ ->
                synchronized(historyLock) {
                    row.responseBodySpool = ref
                    row.responseBodySpooling = false
                    history.update(row)
                }
                listener.changed()
            }
        }
    }

    private class ClientWriteFailure(cause: IOException) : IOException(cause)
    /** Only downstream writes qualify as a browser cancellation; upstream read/framing errors remain failures. */
    private class ClientOutput(private val output: java.io.OutputStream) : java.io.OutputStream() {
        var started = false
            private set
        override fun write(value: Int) {
            started = true
            try { output.write(value) } catch (error: IOException) { throw ClientWriteFailure(error) }
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            started = true
            try { output.write(bytes, offset, length) } catch (error: IOException) { throw ClientWriteFailure(error) }
        }
        override fun flush() { try { output.flush() } catch (error: IOException) { throw ClientWriteFailure(error) } }
    }

    private fun responseMime(header: ByteArray): String = header.toString(StandardCharsets.ISO_8859_1).lineSequence()
        .firstOrNull { it.substringBefore(':').trim().equals("content-type", true) }
        ?.substringAfter(':')?.trim()?.substringBefore(';')?.takeIf { it.isNotBlank() } ?: "text/plain"

    /** Binary media bodies keep a 256 KiB History prefix; other entities keep the 16 MiB default. */
    private fun mediaCaptureCap(contentType: String?, host: String?): Long =
        if (isStreamingMedia(contentType, host)) MEDIA_CAPTURE_BYTES else HistoryBodySpool.MAX_CAPTURE.toLong()

    private fun respond(client: Socket, code: Int, text: String) {
        val body = text.toByteArray()
        client.getOutputStream().apply {
            write("HTTP/1.1 $code $text\r\nConnection: close\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
            write(body); flush()
        }
    }

    private fun add(row: ProxyExchange, supersededConnectId: Long? = null) {
        synchronized(historyLock) {
            // Reclaim the tunnel's budget before adding its first decrypted request, so trimming
            // cannot evict an unrelated oldest row just to retain a superseded CONNECT.
            if (supersededConnectId != null && history.removeById(supersededConnectId)) historyGeneration++
            history.add(row)
        }
        listener.changed()
    }

    private fun changed(row: ProxyExchange, spoolRequest: Boolean = true, spoolResponse: Boolean = true) {
        spoolBodies(row, spoolRequest, spoolResponse)
        synchronized(historyLock) { history.update(row) }
        listener.changed()
    }

    private fun spoolBodies(row: ProxyExchange, spoolRequest: Boolean, spoolResponse: Boolean) {
        val spool = bodySpool ?: return
        synchronized(historyLock) {
            if (history.find(row.id) == null) return
            val request = row.request
            val delimiter = if (request.contains("\r\n\r\n")) "\r\n\r\n" else "\n\n"
            val split = request.indexOf(delimiter)
            if (spoolRequest && split >= 0 && row.requestBodySpool == null && !row.requestBodySpooling) {
                val body = request.substring(split + delimiter.length).toByteArray(StandardCharsets.ISO_8859_1)
                row.request = request.substring(0, split + delimiter.length)
                if (body.isNotEmpty()) {
                    row.requestBodySpooling = true
                    spool.append(body).thenAccept { ref ->
                        row.requestBodySpool = ref
                        row.requestBodySpooling = false
                        synchronized(historyLock) { history.update(row) }
                        listener.changed()
                    }
                }
            }
            val response = row.responseBody
            if (spoolResponse && response.isNotEmpty() && row.responseBodySpool == null && !row.responseBodySpooling) {
                row.responseBody = ByteArray(0)
                row.responseBodySpooling = true
                spool.append(response).thenAccept { ref ->
                    row.responseBodySpool = ref
                    row.responseBodySpooling = false
                    synchronized(historyLock) { history.update(row) }
                    listener.changed()
                }
            }
        }
    }

    fun loadBody(ref: HistoryBodyRef): ByteArray = bodySpool?.read(ref) ?: ByteArray(0)

    fun loadBodyChunk(ref: HistoryBodyRef, offset: Int, maxBytes: Int = WorkbenchTools.CHUNK_BYTES): ByteArray {
        if (offset !in 0..ref.length) return ByteArray(0)
        return bodySpool?.readChunk(ref, offset, maxBytes) ?: ByteArray(0)
    }

    fun loadBodyPrefix(ref: HistoryBodyRef, maxBytes: Int): ByteArray = bodySpool?.readPrefix(ref, maxBytes) ?: ByteArray(0)
    fun prettyCompressedPrefix(ref: HistoryBodyRef, headers: String, wireSize: Int = ref.length): String? =
        bodySpool?.prettyCompressedPrefix(ref, headers, wireSize)

    /** Generation-aware paged scan for both body directions; metadata and live bodies stay in Kotlin. */
    fun searchHistoryBodies(rows: List<ProxyExchange>, query: String): Set<Long> {
        val refs = ArrayList<HistoryBodyRef>()
        val ids = ArrayList<Long>()
        rows.forEach { row ->
            row.requestBodySpool?.let { refs += it; ids += row.id }
            row.responseBodySpool?.let { refs += it; ids += row.id }
        }
        return bodySpool?.search(query, refs)?.asSequence()?.mapNotNull { ids.getOrNull(it) }?.toSet() ?: emptySet()
    }

    fun materialize(row: ProxyExchange): ProxyExchange = row.copy(
        request = row.request + (row.requestBodySpool?.let { loadBody(it).toString(StandardCharsets.ISO_8859_1) } ?: ""),
        responseBody = row.responseBodySpool?.let(::loadBody) ?: row.responseBody.copyOf(),
    )

    private fun now(): String = java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(java.util.Date())

    private fun copy(from: Socket, to: Socket, closeOnEof: Boolean = false) {
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            val buffer = ByteArray(8192)
            while (running && !from.isClosed && !to.isClosed) {
                val count = try {
                    input.read(buffer)
                } catch (_: SocketTimeoutException) {
                    // The peer direction reached EOF and this half-close stalled;
                    // drain quietly instead of letting the read fault escape.
                    break
                }
                if (count < 0) break
                output.write(buffer, 0, count)
                output.flush()
            }
            // This direction finished: give the surviving direction a bounded
            // window to drain so a half-closed zombie cannot pin a pool thread.
            runCatching { to.soTimeout = 10_000 }
        } catch (error: Exception) {
            // A failed direction cannot drain: release the peer reader instead of leaking a worker.
            runCatching { from.close() }
            runCatching { to.close() }
            throw error
        } finally {
            runCatching { to.shutdownOutput() }
            if (closeOnEof) { runCatching { from.close() }; runCatching { to.close() } }
        }
    }

    /** Opens both WebSocket directions, closing the first if the second is refused. */
    private fun openWebSocketPair(): Pair<WsSession, WsSession> {
        val clientToOrigin = WsSession.open(WsDirection.CLIENT_TO_SERVER)
            ?: throw IOException("WebSocket session unavailable")
        val originToClient = try {
            WsSession.open(WsDirection.SERVER_TO_CLIENT)
                ?: throw IOException("WebSocket session unavailable")
        } catch (error: Throwable) {
            runCatching { clientToOrigin.close() }
            throw error
        }
        return clientToOrigin to originToClient
    }

    /** WebSocket bytes are decoded and re-encoded through the native sessions. */
    private fun relayWebSocket(client: Socket, remote: Socket, row: ProxyExchange? = null) {
        client.soTimeout = 0; remote.soTimeout = 0
        val (upstream, downstream) = openWebSocketPair()
        val tasks = ArrayList<java.util.concurrent.Future<*>>(2)
        var clientDeflate: WsDeflateCodec? = null
        var serverDeflate: WsDeflateCodec? = null
        try {
            val config = row?.responseHeaders?.let(::parseWsDeflateConfig) ?: WsDeflateConfig.DISABLED
            val clientCodec = WsDeflateCodec(WsDirection.CLIENT_TO_SERVER, config)
            clientDeflate = clientCodec
            val serverCodec = WsDeflateCodec(WsDirection.SERVER_TO_CLIENT, config)
            serverDeflate = serverCodec
            val relay = tunnelIo
            val a = relay.submit {
                copyWebSocket(client, remote, upstream, true, row, clientCodec)
            }.also { tasks.add(it) }
            val b = relay.submit {
                copyWebSocket(remote, client, downstream, false, row, serverCodec)
            }.also { tasks.add(it) }
            runCatching { a.get() }
            runCatching { b.get() }
        } finally {
            runCatching { upstream.close() }
            runCatching { downstream.close() }
            closeUpstream(remote)
            runCatching { client.close() }
            tasks.forEach { it.cancel(true) }
            clientDeflate?.close()
            serverDeflate?.close()
        }
    }

    private fun copyWebSocket(from: Socket, to: Socket, session: WsSession, fromClient: Boolean,
                              row: ProxyExchange?, deflate: WsDeflateCodec) {
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            val buffer = ByteArray(8192)
            while (running && !from.isClosed && !to.isClosed) {
                val count = input.read(buffer)
                if (count < 0) break
                val events = session.feed(buffer.copyOf(count)) ?: throw IOException("WebSocket decode failed")
                for (event in events) {
                    when (event) {
                        is WsEvent.Frame -> {
                            val encoded = NativeProtocols.wsEncodeFrame(event.opcode, event.fin, event.rsv1,
                                event.payload, client = fromClient) ?: throw IOException("WebSocket encode failed")
                            output.write(encoded); output.flush()
                            if (row != null) appendStreamLog(row,
                                deflate.logLine(if (fromClient) "CLIENT -> SERVER" else "SERVER -> CLIENT", event))
                        }
                        is WsEvent.Message -> Unit
                        is WsEvent.Failure -> throw IOException("WebSocket error ${event.code}: ${event.message}")
                    }
                }
            }
        } catch (_: Exception) {
            // Either side closing ends the WebSocket relay; the surviving reader is released below.
        } finally {
            runCatching { from.close() }
            runCatching { to.close() }
        }
    }

    /** Raw protocol relay uses the same bounded daemon pool for CONNECT and WebSocket. */
    private fun relayDuplex(client: Socket, remote: Socket, halfClose: Boolean = false) {
        client.soTimeout = 0; remote.soTimeout = 0
        val tasks = ArrayList<java.util.concurrent.Future<*>>(2)
        try {
            val relay = tunnelIo
            val a = relay.submit { copy(client, remote, closeOnEof = !halfClose) }.also { tasks.add(it) }
            val b = relay.submit { copy(remote, client, closeOnEof = !halfClose) }.also { tasks.add(it) }
            a.get(); b.get()
        } finally {
            closeUpstream(remote)
            runCatching { client.close() }
            tasks.forEach { it.cancel(true) }
        }
    }

    private fun dialUpstream(host: String, port: Int): Socket {
        // Retain protect-before-resolution too: a denied VPN hook must not trigger a DNS lookup.
        val pending = openUpstreamSocket()
        try {
            val resolved = InetAddress.getAllByName(host)
            val candidates = ipv4FirstAddresses(resolved)
            // A strict CDN can resolve to IPv6 first while only IPv4 is routable; retry v4 once.
            return connectWithIpv4Fallback(candidates, { InetAddress.getAllByName(host).toList() }, port, pending,
                ::openUpstreamSocket, { closeUpstream(it) }, { running })
        } catch (error: Throwable) { closeUpstream(pending); throw error }
    }

    private fun dialInspectedUpstream(host: String, port: Int,
                                      alpn: Array<String> = arrayOf("http/1.1")): Socket {
        val initial = openUpstreamSocket()
        try {
            val resolved = InetAddress.getAllByName(host)
            val candidates = ipv4FirstAddresses(resolved)
            return connectInspectedWithIpv4Fallback(candidates, { InetAddress.getAllByName(host).toList() }, port,
                initial, ::openUpstreamSocket, { closeUpstream(it) }, { running },
                { raw, timeout -> upstreamTls(raw, host, port, timeout, alpn) })
        } catch (error: Throwable) { closeUpstream(initial); throw error }
    }

    /** Admission caps all active/queued clients at 128; the executor queue is bounded too. */
    private fun ioPool() = ThreadPoolExecutor(128, 128, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(128), daemon("t4xsuite-io"), ThreadPoolExecutor.AbortPolicy())

    private fun tunnelPool() = ThreadPoolExecutor(0, 128, 30L, TimeUnit.SECONDS,
        SynchronousQueue<Runnable>(), daemon("t4xsuite-tunnel"), ThreadPoolExecutor.AbortPolicy())

    private fun trackSocket(socket: Socket): Socket = synchronized(sockets) {
        if (!running) { socket.close(); throw java.io.IOException("Proxy stopped") }
        sockets.add(socket)
        socket
    }

    private fun openUpstreamSocket(): Socket {
        val socket = Socket()
        try {
            val protector = socketProtector
            if (protector != null && !protector(socket)) throw java.io.IOException("Could not protect upstream socket from VPN routing")
            return trackSocket(socket)
        } catch (failure: Throwable) {
            runCatching { socket.close() }
            throw failure
        }
    }

    private fun reject(client: Socket) {
        try { if (running) runCatching { respond(client, 503, "Proxy connection capacity exhausted") } }
        finally { runCatching { client.close() } }
    }

    private fun daemon(name: String): ThreadFactory = ThreadFactory { runnable -> Thread(runnable, name).apply { isDaemon = true } }
}
