package dev.t4xsuite.core

import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean

@FunctionalInterface
fun interface VpnSocketProtector { fun protectFd(fd: Int): Boolean }

/** Original destination captured by the reactor before a TCP flow was redirected to LocalProxy. */
data class ReactorSession(
    val domain: String?,
    val originalHost: String,
    val originalPort: Int,
    val clientHost: String,
    val clientPort: Int,
)

/** Packed reactor counters; sampled on demand, never per packet. */
data class ReactorTelemetry(
    val rxBytes: Long,
    val txBytes: Long,
    val activeTcp: Long,
    val activeUdp: Long,
    val dnsQueries: Long,
    val quicBlocked: Long,
)

/** Optional native data/VPN core. Nullable data results and zero VPN handles select Kotlin fallbacks. */
object NativeCore {
    private external fun nativeStartReactor(protector: VpnSocketProtector, tunFd: Int, localProxyPort: Int, mtu: Int): Long
    private external fun nativeStopReactor(handle: Long)
    private external fun nativeIsReactorRunning(handle: Long): Boolean
    private external fun nativeTakeSessionInfo(handle: Long, localSrcPort: Int): Array<String>?
    private external fun nativeGetReactorTelemetry(handle: Long): LongArray?

    val isAvailable = AtomicBoolean(runCatching { System.loadLibrary("t4x_core") }.isSuccess)

    private external fun nativeStartVpnEngine(protector: VpnSocketProtector, tunFd: Int, localProxyPort: Int): Long
    private external fun nativeStopVpnEngine(handle: Long)
    private external fun nativeIsVpnEngineRunning(handle: Long): Boolean

    /** JNI consumes tunFd even on setup failure; LinkageError means ownership never transferred. */
    fun startVpnEngine(protector: VpnSocketProtector, tunFd: Int, localProxyPort: Int): Long = try {
        nativeStartVpnEngine(protector, tunFd, localProxyPort)
    } catch (error: LinkageError) { isAvailable.set(false); throw error }

    // A running engine must still be stopped if a different optional JNI call disabled availability.
    fun stopVpnEngine(handle: Long) { if (handle != 0L) nativeStopVpnEngine(handle) }
    internal fun isVpnEngineRunning(handle: Long) = nativeIsVpnEngineRunning(handle)

    /** JNI takes ownership of tunFd and closes it exactly once, including every setup failure. */
    fun startReactor(protector: VpnSocketProtector, tunFd: Int, localProxyPort: Int, mtu: Int): Long = try {
        nativeStartReactor(protector, tunFd, localProxyPort, mtu)
    } catch (error: LinkageError) { isAvailable.set(false); throw error }

    fun stopReactor(handle: Long) { if (handle != 0L) nativeStopReactor(handle) }
    internal fun isReactorRunning(handle: Long) = handle != 0L && nativeIsReactorRunning(handle)

    /** Removes the one-shot redirect record keyed by the outbound loopback source port. */
    fun takeSessionInfo(handle: Long, localSrcPort: Int): ReactorSession? {
        if (handle == 0L || localSrcPort !in 1..65535) return null
        val values = nativeCall { nativeTakeSessionInfo(handle, localSrcPort) } ?: return null
        if (values.size != 5) return null
        val originalPort = values[2].toIntOrNull() ?: return null
        val clientPort = values[4].toIntOrNull() ?: return null
        return ReactorSession(values[0].ifBlank { null }, values[1], originalPort, values[3], clientPort)
    }

    fun reactorTelemetry(handle: Long): ReactorTelemetry? {
        if (handle == 0L) return null
        val values = nativeCall { nativeGetReactorTelemetry(handle) } ?: return null
        if (values.size != 6) return null
        return ReactorTelemetry(values[0], values[1], values[2], values[3], values[4], values[5])
    }

    // Test FD entry points are exported only by the host Linux library.
    private external fun nativeCreateTestTunPair(): IntArray
    private external fun nativeWriteTestFd(fd: Int, packet: ByteArray): Int
    private external fun nativeReadTestFd(fd: Int, maxBytes: Int, timeoutMs: Int): ByteArray?
    private external fun nativeCloseTestFd(fd: Int)
    internal fun createTestTunPair() = nativeCreateTestTunPair()
    internal fun writeTestFd(fd: Int, packet: ByteArray) = nativeWriteTestFd(fd, packet)
    internal fun readTestFd(fd: Int, maxBytes: Int, timeoutMs: Int) = nativeReadTestFd(fd, maxBytes, timeoutMs)
    internal fun closeTestFd(fd: Int) = nativeCloseTestFd(fd)

    private external fun nativeSearchSpool(spoolPath: String, query: String, offsets: LongArray, lengths: IntArray): IntArray?
    private external fun nativeParseCrtDomains(jsonBytes: ByteArray, baseDomain: String, maxDomains: Int, outTruncated: BooleanArray): Array<String>?
    private external fun nativeMatchReplaceAll(inputLatin1: ByteArray, pattern: String, replacement: String, ignoreCase: Boolean, isRegex: Boolean, maxOutputBytes: Int): ByteArray?
    private external fun nativeDecompressBrotli(data: ByteArray, maxOutputBytes: Int): ByteArray?
    private external fun nativeDecompressZstd(data: ByteArray, maxOutputBytes: Int): ByteArray?
    private external fun nativeDecompressBrotliPrefix(data: ByteArray, maxOutputBytes: Int): ByteArray?
    private external fun nativeDecompressZstdPrefix(data: ByteArray, maxOutputBytes: Int): ByteArray?

    // Phone-side protocol sessions. Handles are opaque and must be destroyed.
    external fun nativeH2Create(client: Boolean): Long
    external fun nativeH2Feed(handle: Long, input: ByteArray): ByteArray?
    external fun nativeH2SendHeaders(handle: Long, streamId: Int, headers: ByteArray, end: Boolean): Boolean
    external fun nativeH2SendData(handle: Long, streamId: Int, payload: ByteArray, end: Boolean): Boolean
    external fun nativeH2SendRst(handle: Long, streamId: Int, errorCode: Int): Boolean
    external fun nativeH2SendGoaway(handle: Long, lastStreamId: Int, errorCode: Int): Boolean
    external fun nativeH2ConsumeWindow(handle: Long, streamId: Int, bytes: Int): Boolean
    external fun nativeH2TakeOutbound(handle: Long): ByteArray?
    external fun nativeH2Pending(handle: Long): Int
    external fun nativeH2StreamState(handle: Long, streamId: Int): Int
    external fun nativeH2PeerConnect(handle: Long): Boolean
    external fun nativeH2PeerMaxStreams(handle: Long): Int
    external fun nativeH2Destroy(handle: Long)
    external fun nativeH2HeadersToHttp1(headers: ByteArray): ByteArray?
    external fun nativeH2Http1ToHeaders(head: ByteArray, raw: Boolean): ByteArray?

    external fun nativeWsCreate(serverToClient: Boolean): Long
    external fun nativeWsFeed(handle: Long, input: ByteArray): ByteArray?
    external fun nativeWsStats(handle: Long): LongArray?
    external fun nativeWsIsClosed(handle: Long): Boolean
    external fun nativeWsDestroy(handle: Long)
    external fun nativeWsAcceptKey(key: String): String?
    external fun nativeWsVerifyAcceptKey(key: String, accept: String): Boolean
    external fun nativeWsEncodeClientFrame(opcode: Int, fin: Boolean, rsv1: Boolean, payload: ByteArray, key: ByteArray): ByteArray?
    external fun nativeWsEncodeServerFrame(opcode: Int, fin: Boolean, rsv1: Boolean, payload: ByteArray): ByteArray?
    external fun nativeWsEncodeCloseFrame(code: Int, reason: String, mask: Boolean, key: ByteArray): ByteArray?
    external fun nativeWsEncodeFragmented(opcode: Int, rsv1: Boolean, payload: ByteArray, maxFragment: Int, keys: ByteArray): ByteArray?

    external fun nativeSseCreate(emitUnterminated: Boolean): Long
    external fun nativeSseFeed(handle: Long, input: ByteArray): ByteArray?
    external fun nativeSseFlush(handle: Long): ByteArray?
    external fun nativeSseSkipOversized(handle: Long)
    external fun nativeSseStats(handle: Long): LongArray?
    external fun nativeSseDestroy(handle: Long)
    external fun nativeSseEncode(items: ByteArray): ByteArray?

    external fun nativeGrpcCreate(contentType: String, maxBytes: Int): Long
    external fun nativeGrpcFeed(handle: Long, input: ByteArray): ByteArray?
    external fun nativeGrpcFinish(handle: Long): ByteArray?
    external fun nativeGrpcStats(handle: Long): LongArray?
    external fun nativeGrpcDestroy(handle: Long)
    external fun nativeGrpcDetectMode(contentType: String): String?
    external fun nativeGrpcDecodeMessage(message: String): String?
    external fun nativeGrpcEncodeMessage(message: String): String?
    external fun nativeGrpcStatus(trailers: ByteArray): ByteArray?
    external fun nativeProtoDecode(bytes: ByteArray): ByteArray?
    external fun nativeProtoEncode(packed: ByteArray): ByteArray?
    external fun nativeProtoEdit(input: ByteArray, operations: ByteArray): ByteArray?

    private inline fun <T> nativeCall(call: () -> T): T? {
        if (!isAvailable.get()) return null
        return try { call() } catch (_: LinkageError) { isAvailable.set(false); null }
    }

    fun searchSpool(spoolPath: String, query: String, offsets: LongArray, lengths: IntArray): IntArray {
        // Unicode case folding and Latin-1 queries retain the existing Kotlin semantics.
        if (query.all { it.code < 128 }) nativeCall { nativeSearchSpool(spoolPath, query, offsets, lengths) }?.let { return it }
        return runCatching {
            RandomAccessFile(spoolPath, "r").use { file ->
                val scratch = ByteArray(lengths.maxOrNull()?.coerceIn(0, 2 * 1024 * 1024) ?: 0)
                offsets.indices.filter { i ->
                    if (Thread.currentThread().isInterrupted) return@filter false
                    val length = lengths.getOrNull(i) ?: return@filter false
                    val offset = offsets[i]
                    if (offset < 0 || length !in 0..scratch.size || offset > file.length() - length) return@filter false
                    runCatching {
                        file.seek(offset); file.readFully(scratch, 0, length)
                        String(scratch, 0, length, Charsets.UTF_8).contains(query, true) ||
                            String(scratch, 0, length, Charsets.ISO_8859_1).contains(query, true)
                    }.getOrDefault(false)
                }.toIntArray()
            }
        }.getOrDefault(IntArray(0))
    }

    fun parseCrtDomains(jsonBytes: ByteArray, baseDomain: String, maxDomains: Int, outTruncated: BooleanArray): Array<String>? {
        if (outTruncated.isNotEmpty()) outTruncated[0] = false
        return nativeCall { nativeParseCrtDomains(jsonBytes, baseDomain.trim().trimEnd('.').lowercase(java.util.Locale.ROOT), maxDomains, outTruncated) }
    }

    fun matchReplaceAll(inputLatin1: ByteArray, pattern: String, replacement: String, ignoreCase: Boolean = false,
                        isRegex: Boolean = false, maxOutputBytes: Int): ByteArray? = nativeCall {
        nativeMatchReplaceAll(inputLatin1, pattern, replacement, ignoreCase, isRegex, maxOutputBytes)
    }

    fun decompressBrotli(data: ByteArray, maxOutputBytes: Int): ByteArray? = nativeCall {
        nativeDecompressBrotli(data, maxOutputBytes)
    }

    fun decompressZstd(data: ByteArray, maxOutputBytes: Int): ByteArray? = nativeCall {
        nativeDecompressZstd(data, maxOutputBytes)
    }

    fun decompressBrotliPrefix(data: ByteArray, maxOutputBytes: Int): ByteArray? = nativeCall {
        nativeDecompressBrotliPrefix(data, maxOutputBytes)
    }

    fun decompressZstdPrefix(data: ByteArray, maxOutputBytes: Int): ByteArray? = nativeCall {
        nativeDecompressZstdPrefix(data, maxOutputBytes)
    }
}
