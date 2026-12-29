package dev.t4xsuite.proxy

import java.io.ByteArrayOutputStream
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.Writer
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import dev.t4xsuite.core.NativeCore
import java.util.zip.Inflater
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** User-triggered direct HTTP(S), independent of browser/proxy/interception state. */
object RepeaterClient {
    /**
     * Repeater's upstream ALPN offer. An explicit `HTTP/2` request line offers `h2` with
     * `http/1.1` fallback when the native HTTP/2 framer is loaded; `HTTP/1.1`/`HTTP/1.0`
     * drafts, cleartext targets and hosts without the framer offer only HTTP/1.1. This is
     * advisory: a server that selects nothing keeps the verified HTTP/1.1 wire path.
     */
    internal fun upstreamAlpn(version: String, h2FramerAvailable: Boolean = NativeCore.isAvailable.get()): Array<String> =
        RepeaterH2Transport.upstreamAlpn(version, h2FramerAvailable)

    /**
     * Fields to drop when an `HTTP/2`/`HTTP/2.0` draft is written as HTTP/1.1 wire text.
     * RFC 9113 connection-specific fields are meaningless to a strict origin, so the
     * normalized send removes them instead of risking PROTOCOL_ERROR or a rejected upgrade.
     */
    internal fun wireDroppedFields(version: String): Set<String> =
        RepeaterH2Transport.wireDroppedFields(version)

    internal fun tlsParameters(host: String, parameters: javax.net.ssl.SSLParameters) = parameters.apply {
        endpointIdentificationAlgorithm = "HTTPS"
        serverNames = if (':' in host || host.all { it.isDigit() || it == '.' }) emptyList()
            else listOf(javax.net.ssl.SNIHostName(host))
    }
    // Intruder Lite uses the exact direct transport below; TLS/capture policy is not configurable.
    const val MAX_FUZZ_REQUESTS = 500
    const val MAX_FUZZ_RETAINED = 32L * 1024 * 1024
    data class FuzzResult(val payload: String, val status: Int, val length: Int, val elapsedMs: Long,
        @Volatile var raw: String?, val error: String?, val truncated: Boolean)

    fun numberPayloads(from: Long, to: Long, step: Long): List<String> {
        require(step != 0L && (from <= to && step > 0 || from >= to && step < 0)) { "Step must move From toward To." }
        val result = mutableListOf<String>(); var n = java.math.BigInteger.valueOf(from)
        val end = java.math.BigInteger.valueOf(to); val delta = java.math.BigInteger.valueOf(step)
        while (if (step > 0) n <= end else n >= end) {
            require(result.size < MAX_FUZZ_REQUESTS) { "Maximum 500 payloads per run." }
            result.add(n.toString()); n += delta
        }
        return result
    }
    fun wordPayloads(text: String): List<String> {
        require(text.length <= 256 * 1024) { "Wordlist exceeds 256 Ki characters." }
        val rows = text.lineSequence().filter { it.isNotEmpty() }.toList()
        require(rows.size in 1..MAX_FUZZ_REQUESTS && rows.all { it.length <= 4096 && it.none { c -> c == '\r' || c == '\n' || c.code > 255 || c == '\u0000' } }) {
            "Use 1–500 nonempty Latin-1 payloads, at most 4096 characters each; no newlines/NUL."
        }
        return rows
    }
    fun fuzzRequest(template: String, payload: String, scheme: String): String {
        require(template.length <= PlainHttpRequest.MAX_HEAD + PlainHttpRequest.MAX_BODY && template.count { it == '§' } in 2..32 && template.count { it == '§' } % 2 == 0) {
            "Mark 1–16 positions with paired §value§ delimiters."
        }
        require(payload.length <= 4096 && payload.none { it == '\r' || it == '\n' || it == '\u0000' || it.code > 255 || it == '§' }) { "Invalid payload bytes." }
        val base = HttpMessageEditor.request(template.replace("§", ""), repeaterScheme = scheme)
        val replaced = buildString {
            var i = 0
            while (i < template.length) {
                if (template[i] != '§') append(template[i++]) else {
                    val end = template.indexOf('§', i + 1); require(end >= 0); append(payload); i = end + 1
                }
            }
        }
        val raw = HttpMessageEditor.request(replaced, repeaterScheme = scheme)
        val before = PlainHttpRequest.parse(base.toByteArray(Charsets.ISO_8859_1), null, allowWorkbenchVersions = true)!!
        val after = PlainHttpRequest.parse(raw.toByteArray(Charsets.ISO_8859_1), null, allowWorkbenchVersions = true)!!
        require(before.scheme == after.scheme && before.authority.equals(after.authority, true) &&
            before.method == after.method && before.version == after.version) {
            "Intruder cannot change the target origin, transport, request version or method."
        }
        return raw
    }
    class FuzzRun(private val template: String, payloads: List<String>, private val scheme: String, private val delayMs: Long) {
        private val payloads = payloads.also { require(it.size in 1..MAX_FUZZ_REQUESTS) }.toList()
        private val cancelled = AtomicBoolean(false)
        private val active = AtomicReference<Call?>()
        private val runner = AtomicReference<Thread?>()
        private val started = AtomicBoolean(false)
        private val responses = java.util.ArrayDeque<FuzzResult>()
        private var retained = 0L
        val isCancelled get() = cancelled.get()
        fun cancel() { cancelled.set(true); active.get()?.cancel(); runner.get()?.interrupt() }
        /** Explicit worker entry. Validate the entire bounded run before opening any socket. */
        fun execute(onResult: (FuzzResult) -> Unit) {
            check(started.compareAndSet(false, true)) { "A run can start only once." }
            runner.set(Thread.currentThread())
            try {
                require(delayMs in 150L..300L)
                payloads.forEach {
                    if (cancelled.get()) return
                    fuzzRequest(template, it, scheme)
                }
                for ((index, payload) in payloads.withIndex()) {
                    if (cancelled.get()) break
                    val call = newCall(fuzzRequest(template, payload, scheme)); active.set(call)
                    if (cancelled.get()) { call.cancel(); break }
                    val start = System.nanoTime()
                    val result = runCatching { call.execute() }
                    val elapsedMs = (System.nanoTime() - start) / 1_000_000
                    active.compareAndSet(call, null)
                    if (cancelled.get()) break
                    val raw = result.getOrNull()
                    val capture = raw?.let { capture(it, template.substringBefore(' ')) }
                    val code = capture?.rawHeaders?.removeSuffix("\r\n\r\n")?.substringAfterLast("\r\n\r\n")
                        ?.substringBefore("\r\n")?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
                    val row = FuzzResult(payload, code, capture?.wireBytes?.size ?: 0, elapsedMs,
                        raw, result.exceptionOrNull()?.message, capture?.truncated == true)
                    if (raw != null) {
                        responses.addLast(row); retained += raw.length * 2L
                        while (retained > MAX_FUZZ_RETAINED && responses.isNotEmpty()) {
                            val old = responses.removeFirst(); retained -= (old.raw?.length ?: 0) * 2L; old.raw = null
                        }
                    }
                    onResult(row)
                    if (index < payloads.lastIndex && !cancelled.get()) Thread.sleep(delayMs)
                }
            } catch (e: InterruptedException) { if (!cancelled.get()) throw e }
            finally { active.getAndSet(null)?.cancel(); runner.set(null) }
        }
    }
    // End Intruder Lite.

    // Compatibility/Intruder RAM capture stays bounded separately from the disk viewer.
    const val MAX_RESPONSE = 2 * 1024 * 1024
    const val MAX_CAPTURE = 16 * 1024 * 1024
    private const val CONNECT_TIMEOUT = 8_000
    private const val READ_TIMEOUT = 30_000

    fun newCall(raw: String): Call = Call(raw)
    fun send(raw: String): String = newCall(raw).execute()

    const val MAX_DISPLAY = 256 * 1024

    /**
     * In-memory per-tab transport metrics for one completed direct send. Null timing phases
     * were genuinely skipped (IP literal DNS, plain HTTP TLS, or no measured phase); others
     * is the clamped remainder after non-overlapping sequential phases. Sizes are raw wire
     * bytes only when the corresponding flag says so; projected H2 headers/body stay null.
     */
    data class RepeaterMetrics(
        val totalNanos: Long,
        val dnsNanos: Long?,
        val socketNanos: Long?,
        val sslNanos: Long?,
        val uploadNanos: Long?,
        val responseNanos: Long?,
        val downloadNanos: Long?,
        val othersNanos: Long,
        val uploadHeaderBytes: Long?,
        val uploadBodyBytes: Long,
        val downloadHeaderBytes: Long?,
        val downloadBodyWireBytes: Long?,
        val downloadBodyDecodedBytes: Long?,
        val downloadCompressed: Boolean,
        val downloadTruncated: Boolean,
        val protocol: String,
        val remoteIp: String?,
        val remotePort: Int?,
        val tlsVersion: String?,
        val cipherSuite: String?,
        val alpn: String?,
        val reusedConnection: Boolean,
        val fallbackNote: String?,
        val routingWarning: String?,
        val uploadHeaderBytesWireExact: Boolean = true,
        val uploadBodyBytesWireExact: Boolean = true,
        val downloadHeaderBytesWireExact: Boolean = false,
        val downloadBodyWireBytesWireExact: Boolean = false,
        val downloadBodyWireBytesIncludeChunkFraming: Boolean = false
    )

    private class NetworkRecorder(private val startNanos: Long) {
        var dnsNanos: Long? = null
        var socketNanos: Long? = null
        var sslNanos: Long? = null
        private var uploadStartNanos: Long? = null
        private var uploadEndNanos: Long? = null
        private var responseStartNanos: Long? = null
        private var endNanos: Long? = null
        var uploadHeaderBytes: Long? = null
        var uploadBodyBytes = 0L
        var uploadHeaderWireExact = false
        var uploadBodyWireExact = false
        var downloadHeaderBytes: Long? = null
        var downloadBodyWireBytes: Long? = null
        var downloadCompressed = false
        var downloadTruncated = false
        var downloadHeaderWireExact = false
        var downloadBodyWireExact = false
        var downloadBodyIncludeChunkFraming = false
        private var downloadTransferEncoded = false
        var protocol = "HTTP/1.1"
        var remoteIp: String? = null
        var remotePort: Int? = null
        var tlsVersion: String? = null
        var cipherSuite: String? = null
        var alpn: String? = null
        var reusedConnection = false
        var fallbackNote: String? = null
        var routingWarning: String? = null

        fun uploadStarted() { if (uploadStartNanos == null) uploadStartNanos = System.nanoTime() }
        fun uploadFinished() { if (uploadEndNanos == null) uploadEndNanos = System.nanoTime() }
        fun responseStarted() { if (responseStartNanos == null) responseStartNanos = System.nanoTime() }
        fun finishNetwork() { if (endNanos == null) endNanos = System.nanoTime() }

        fun captureDownload(spool: RepeaterBodySpool) {
            downloadTruncated = spool.truncated
            val fields = finalResponseFields(spool.headers)
            downloadCompressed = fields.filter { it.first == "content-encoding" }
                .flatMap { it.second.split(',') }
                .map { it.substringBefore(';').trim().lowercase(Locale.ROOT) }
                .any { it.isNotEmpty() && it != "identity" }
            val transfer = fields.filter { it.first == "transfer-encoding" }
                .flatMap { it.second.split(',') }
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
            downloadTransferEncoded = transfer.isNotEmpty()
            if (protocol != "h2") {
                val headerBytes = spool.headers.toByteArray(Charsets.ISO_8859_1).size.toLong()
                downloadHeaderBytes = headerBytes
                downloadBodyWireBytes = (spool.length - headerBytes).coerceAtLeast(0L)
                downloadHeaderWireExact = true
                downloadBodyWireExact = true
                downloadBodyIncludeChunkFraming = transfer.lastOrNull() == "chunked"
            } else {
                // H2 headers are projected text and DATA payloads omit frame/HPACK bytes.
                downloadHeaderBytes = null
                downloadBodyWireBytes = null
                downloadHeaderWireExact = false
                downloadBodyWireExact = false
                downloadBodyIncludeChunkFraming = false
            }
        }

        fun result(decodedBytes: Long?): RepeaterMetrics {
            val end = endNanos ?: System.nanoTime()
            val total = (end - startNanos).coerceAtLeast(1L)
            val uploadStart = uploadStartNanos
            val uploadEnd = uploadEndNanos
            val responseStart = responseStartNanos
            val upload = if (uploadStart != null && uploadEnd != null)
                (uploadEnd - uploadStart).coerceAtLeast(1L) else null
            val response = if (uploadEnd != null && responseStart != null)
                (responseStart - uploadEnd).coerceAtLeast(1L) else null
            val download = if (responseStart != null)
                (end - responseStart).coerceAtLeast(1L) else null
            val recorded = listOfNotNull(dnsNanos, socketNanos, sslNanos, upload, response, download).sum()
            val others = (total - recorded).coerceAtLeast(0L)
            val decoded = decodedBytes ?: if (!downloadCompressed && !downloadTransferEncoded &&
                !downloadTruncated && downloadBodyWireBytes != null) downloadBodyWireBytes else null
            return RepeaterMetrics(
                totalNanos = total, dnsNanos = dnsNanos, socketNanos = socketNanos, sslNanos = sslNanos,
                uploadNanos = upload, responseNanos = response, downloadNanos = download, othersNanos = others,
                uploadHeaderBytes = uploadHeaderBytes, uploadBodyBytes = uploadBodyBytes,
                downloadHeaderBytes = downloadHeaderBytes, downloadBodyWireBytes = downloadBodyWireBytes,
                downloadBodyDecodedBytes = decoded, downloadCompressed = downloadCompressed,
                downloadTruncated = downloadTruncated, protocol = protocol, remoteIp = remoteIp,
                remotePort = remotePort, tlsVersion = tlsVersion, cipherSuite = cipherSuite, alpn = alpn,
                reusedConnection = reusedConnection, fallbackNote = fallbackNote, routingWarning = routingWarning,
                uploadHeaderBytesWireExact = uploadHeaderWireExact, uploadBodyBytesWireExact = uploadBodyWireExact,
                downloadHeaderBytesWireExact = downloadHeaderWireExact,
                downloadBodyWireBytesWireExact = downloadBodyWireExact,
                downloadBodyWireBytesIncludeChunkFraming = downloadBodyIncludeChunkFraming
            )
        }
    }

    private fun finalResponseFields(rawHeaders: String): List<Pair<String, String>> {
        val blocks = rawHeaders.removeSuffix("\r\n\r\n")
        val last = blocks.substringAfterLast("\r\n\r\n", blocks)
        return last.split("\r\n").drop(1).mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim().lowercase(Locale.ROOT) to line.substring(colon + 1).trim()
        }
    }

    private fun isIpLiteral(host: String): Boolean {
        if (':' in host) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all {
            it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) && (it.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun isFakeIp(address: InetAddress): Boolean {
        val bytes = address.address
        if (bytes.size == 4) return (bytes[0].toInt() and 255) == 198 && ((bytes[1].toInt() and 255) and 0xFE) == 18
        if (bytes.size == 16) {
            val prefix = intArrayOf(0xFD, 0x00, 0x74, 0x34, 0x00, 0x78, 0x00, 0x01)
            return prefix.indices.all { (bytes[it].toInt() and 255) == prefix[it] }
        }
        return false
    }

    private fun routingWarning(host: String, remote: InetAddress?): String? {
        if (remote == null) return null
        val loopback = remote.isLoopbackAddress
        val fake = isFakeIp(remote)
        if (!loopback && !fake) return null
        val normalizedHost = host.trimEnd('.')
        if (normalizedHost.equals("localhost", true) || normalizedHost.endsWith(".localhost", true)) return null
        if (isIpLiteral(host)) {
            val target = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (target != null && target.address.contentEquals(remote.address)) return null
        }
        val kind = if (loopback) "loopback address" else "Fake-IP address"
        return "Connected to $kind ${remote.hostAddress} instead of URL host $host."
    }

    private fun normalizeTlsValue(value: String?): String? {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "NONE" || trimmed == "SSL_NULL_WITH_NULL_NULL") return null
        return trimmed
    }

    private fun requestBodyBytes(raw: String): Long {
        val separator = raw.indexOf("\r\n\r\n")
        return if (separator < 0) 0L else raw.substring(separator + 4).toByteArray(Charsets.ISO_8859_1).size.toLong()
    }

    private fun configureH1Upload(recorder: NetworkRecorder, wire: String) {
        val split = wire.indexOf("\r\n\r\n")
        val total = wire.toByteArray(Charsets.ISO_8859_1).size.toLong()
        val headers = if (split >= 0) wire.substring(0, split + 4).toByteArray(Charsets.ISO_8859_1).size.toLong() else total
        recorder.uploadHeaderBytes = headers
        recorder.uploadBodyBytes = (total - headers).coerceAtLeast(0L)
        recorder.uploadHeaderWireExact = true
        recorder.uploadBodyWireExact = true
    }

    private fun h2FallbackNote(version: String, scheme: String, selected: String?): String? {
        if (version != "HTTP/2") return null
        return when {
            selected.equals("h2", true) -> null
            scheme != "https" -> "HTTP/2 draft sent as HTTP/1.1: cleartext target"
            !NativeCore.isAvailable.get() -> "HTTP/2 draft sent as HTTP/1.1: native HTTP/2 unavailable"
            else -> "HTTP/2 draft sent as HTTP/1.1: server did not select h2"
        }
    }

    /** One retained response. Wire bytes never contain display notes or decoded content. */
    data class Response(
        val wireBytes: ByteArray,
        val rawHeaders: String,
        val rawBodyBytes: ByteArray,
        val decodedBodyBytes: ByteArray?,
        val textBody: String?,
        val contentType: String,
        val displayText: String,
        val prettyText: String,
        val truncated: Boolean,
        val spool: RepeaterBodySpool? = null,
        val capturedSize: Int = wireBytes.size,
        val decodeFailure: String? = null
    ) {
        val rawText: String get() = wireBytes.toString(Charsets.ISO_8859_1)
        val isBinary: Boolean get() = textBody == null
        fun hexText(): String = hex(wireBytes)
        fun imageBytes(): ByteArray? = decodedBodyBytes?.let { iconImage(it) }
        val largePayload: Boolean get() = capturedSize > WorkbenchTools.SMART_DECODE_BYTES
        fun metadataOnly(): Response = copy(wireBytes = byteArrayOf(), rawBodyBytes = byteArrayOf(),
            decodedBodyBytes = null, textBody = null, displayText = "", prettyText = "")
        fun release() { spool?.close() }
    }

    /** BitmapFactory does not read ICO containers: unwrap a PNG or ordinary uncompressed DIB. */
    private fun iconImage(bytes: ByteArray): ByteArray {
        if (bytes.size < 6 || bytes[0] != 0.toByte() || bytes[1] != 0.toByte() || bytes[2] != 1.toByte() || bytes[3] != 0.toByte()) return bytes
        val source = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val count = source.getShort(4).toInt() and 65535
        if (count !in 1..256 || 6 + 16 * count > bytes.size) return bytes
        val entries = (0 until count).map { 6 + 16 * it }.sortedByDescending {
            val w = (bytes[it].toInt() and 255).let { n -> if (n == 0) 256 else n }
            val h = (bytes[it + 1].toInt() and 255).let { n -> if (n == 0) 256 else n }
            w * h
        }
        for (entry in entries) {
            val size = source.getInt(entry + 8)
            val offset = source.getInt(entry + 12)
            if (size < 8 || offset < 6 + 16 * count || offset.toLong() + size > bytes.size) continue
            if (bytes.copyOfRange(offset, offset + 8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)))
                return bytes.copyOfRange(offset, offset + size)
            if (size < 40 || source.getInt(offset) != 40) continue
            val width = source.getInt(offset + 4)
            val doubleHeight = source.getInt(offset + 8)
            val bits = source.getShort(offset + 14).toInt() and 65535
            if (width !in 1..256 || doubleHeight !in 2..512 || doubleHeight % 2 != 0 ||
                source.getShort(offset + 12).toInt() != 1 || bits !in setOf(1, 4, 8, 24, 32) || source.getInt(offset + 16) != 0) continue
            val colors = if (bits <= 8) source.getInt(offset + 32).let { if (it == 0) 1 shl bits else it } else 0
            if (colors !in 0..256) continue
            val pixelOffset = 40 + 4 * colors
            val pixelSize = ((width * bits + 31) / 32) * 4 * (doubleHeight / 2)
            if (pixelOffset.toLong() + pixelSize > size) continue
            val bmp = ByteArray(14 + pixelOffset + pixelSize)
            val target = ByteBuffer.wrap(bmp).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bmp[0] = 66; bmp[1] = 77
            target.putInt(2, bmp.size); target.putInt(10, 14 + pixelOffset)
            System.arraycopy(bytes, offset, bmp, 14, bmp.size - 14)
            target.putInt(22, doubleHeight / 2); target.putInt(34, pixelSize)
            return bmp
        }
        return bytes
    }

    /** Compatibility display; transport and callers outside the viewer remain unchanged. */
    fun display(raw: String, method: String = "GET"): String = capture(raw, method).displayText

    /** Conservative linear scan, not a backtracking regex over hostile HTML. Native text only. */
    fun staticHtml(source: String): String {
        require(source.length <= MAX_DISPLAY)
        val result = StringBuilder()
        var cursor = 0
        while (cursor < source.length) {
            val open = source.indexOf('<', cursor)
            if (open < 0) { result.append(source, cursor, source.length); break }
            result.append(source, cursor, open)
            val end = source.indexOf('>', open + 1)
            if (end < 0) { result.append(source, open, source.length); break }
            var nameEnd = open + 1
            while (nameEnd < end && source[nameEnd].isLetter()) nameEnd++
            val name = source.substring(open + 1, nameEnd).lowercase(Locale.ROOT)
            val boundary = nameEnd == end || source[nameEnd].isWhitespace() || source[nameEnd] == '/'
            if (boundary && name in setOf("script", "style", "iframe", "object")) {
                val close = source.indexOf("</$name", end + 1, ignoreCase = true)
                if (close < 0) break // Incomplete active element: omit the remainder rather than interpret it.
                val closeEnd = source.indexOf('>', close + name.length + 2)
                if (closeEnd < 0) break
                cursor = closeEnd + 1
            } else {
                if (!boundary || name !in setOf("img", "embed", "link")) result.append(source, open, end + 1)
                cursor = end + 1
            }
        }
        return result.toString()
    }

    /** Presentation only: parse/decode once off-thread, retain the original capped capture. */
    fun capture(raw: String, method: String = "GET", decodePrefix: Boolean = false,
                capturedSizeOverride: Int? = null, maxDecodedBytes: Int = WorkbenchTools.SMART_DECODE_BYTES): Response {
        require(maxDecodedBytes in 1..MAX_RESPONSE)
        val marker = "\n[Response capture truncated at 2 MiB]"
        val truncated = raw.length == MAX_RESPONSE + marker.length && raw.endsWith(marker)
        val captured = if (truncated) raw.removeSuffix(marker) else raw
        require(captured.length <= MAX_RESPONSE) { "Response exceeds capture limit." }
        val wireBytes = captured.toByteArray(Charsets.ISO_8859_1)
        fun headersOnly(prefix: String): Response = Response(wireBytes, prefix, byteArrayOf(), byteArrayOf(), "", "",
            prefix + if (truncated) marker else "", prefix + if (truncated) marker else "", truncated)
        var offset = 0
        var headEnd: Int
        var fields: List<Pair<String, String>>
        var status: Int
        while (true) {
            headEnd = captured.indexOf("\r\n\r\n", offset)
            if (headEnd < 0) return headersOnly(captured)
            val lines = captured.substring(offset, headEnd).split("\r\n")
            status = lines.first().split(' ').getOrNull(1)?.toIntOrNull() ?: return headersOnly(captured)
            fields = lines.drop(1).map { it.substringBefore(':').lowercase(Locale.ROOT) to it.substringAfter(':', "").trim() }
            if (status !in 100..199 || status == 101) break
            offset = headEnd + 4
        }
        val prefix = captured.substring(0, headEnd + 4)
        if (method.equals("HEAD", true) || status in setOf(101, 204, 304)) return headersOnly(prefix)
        if (wireBytes.size > WorkbenchTools.SMART_DECODE_BYTES && !decodePrefix) {
            val display = prefix + if (truncated) marker else ""
            return Response(wireBytes, prefix, byteArrayOf(), null, null,
                fields.firstOrNull { it.first == "content-type" }?.second.orEmpty(), display, display, truncated)
        }
        val decodeLimit = if (decodePrefix) WorkbenchTools.MAX_TEXT else maxDecodedBytes
        val wireBody = captured.substring(headEnd + 4).toByteArray(Charsets.ISO_8859_1)
        var bytes = wireBody
        val notes = mutableListOf<String>()
        var trailers = ""
        var hexReason: String? = null
        val transfer = fields.filter { it.first == "transfer-encoding" }.flatMap { it.second.split(',') }.map { it.trim().lowercase(Locale.ROOT) }
        if (transfer.isNotEmpty()) {
            if (transfer == listOf("chunked") && !truncated) {
                val decoded = runCatching { dechunk(bytes, decodePrefix) }
                if (decoded.isSuccess) {
                    bytes = decoded.getOrThrow().first
                    trailers = decoded.getOrThrow().second
                    notes.add("dechunked")
                }
                else hexReason = "Incomplete chunk framing"
            } else hexReason = "Encoded or truncated transfer body"
        }
        val encodings = fields.filter { it.first == "content-encoding" }.flatMap { it.second.split(',') }
            .map { it.substringBefore(';').trim().lowercase(Locale.ROOT) }.filter { it != "identity" }
        if (hexReason == null && encodings.isNotEmpty()) {
            val decoded = runCatching {
                decodeContent(bytes, encodings, decodeLimit, decodePrefix)
            }
            if (decoded.isSuccess) { bytes = decoded.getOrThrow(); notes.add(encodings.joinToString(", ") + " decoded") }
            else {
                val unavailable = encodings.any { it == "br" || it == "zstd" } && !NativeCore.isAvailable.get()
                hexReason = "${encodings.joinToString(", ")} encoded body (unsupported, incomplete or over decoded limit)" +
                    if (unavailable) "; native decoder unavailable" else ""
            }
        }
        val type = fields.firstOrNull { it.first == "content-type" }?.second.orEmpty()
        val protocol = if (hexReason == null) ProtocolInspector.inspect(type, bytes) else null
        protocol?.let { notes.add(it.summary) }
        val protocolDetail = protocol?.detail
        val charset = Regex("charset\\s*=\\s*[\"']?([^;\\s\"']+)", RegexOption.IGNORE_CASE).find(type)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        val binaryType = type.substringBefore(';').trim().lowercase(Locale.ROOT).let {
            (it.startsWith("image/") && it != "image/svg+xml") || it.startsWith("audio/") || it.startsWith("video/") ||
                it in setOf("application/octet-stream", "application/pdf", "application/zip", "application/gzip", "application/x-protobuf", "application/protobuf")
        }
        var text: String? = null
        if (hexReason == null && !binaryType) {
            text = when (charset) {
                null, "utf-8", "utf8", "us-ascii" -> runCatching {
                    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                }.getOrNull() ?: if (charset == null && type.startsWith("text/", true)) bytes.toString(Charsets.ISO_8859_1) else null
                "iso-8859-1", "latin1", "latin-1" -> bytes.toString(Charsets.ISO_8859_1)
                else -> null
            }
            if (text?.any { (it.code < 32 && it !in "\r\n\t") || it.code in 127..159 } == true) text = null
        }
        val body = when {
            protocolDetail != null -> protocolDetail
            text != null -> text
            else -> {
                notes.add("${hexReason ?: if (binaryType) "Binary content" else "Non-text or unsupported charset"}; hex view, ${bytes.size} bytes")
                hex(bytes)
            }
        }
        val note = if (notes.isEmpty()) "" else "[Display: ${notes.joinToString("; ")}. Original headers retained.]\n"
        val tail = (if (trailers.isNotEmpty()) "\n[Response trailers]\n$trailers" else "") + if (truncated) marker else ""
        val display = prefix + boundedDisplay(note + body, tail)
        val pretty = if (protocolDetail != null) prefix + boundedDisplay(note + protocolDetail, tail)
            else if (text == null) display else prefix + boundedDisplay(note + prettyJson(text), tail)
        return Response(wireBytes, prefix, wireBody, if (hexReason == null) bytes else null,
            text, type.substringBefore(';').trim().lowercase(Locale.ROOT), display, pretty, truncated,
            capturedSize = capturedSizeOverride ?: wireBytes.size, decodeFailure = hexReason)
    }

    private fun decodeContent(bytes: ByteArray, encodings: List<String>, limit: Int, prefix: Boolean): ByteArray {
        var content = bytes
        for (encoding in encodings.asReversed()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Decode cancelled")
            content = when (encoding) {
                "gzip", "x-gzip" -> GZIPInputStream(content.inputStream()).use { boundedInflate(it, limit, prefix) }
                "deflate" -> runCatching { InflaterInputStream(content.inputStream()).use { boundedInflate(it, limit, prefix) } }
                    .getOrElse {
                        val inflater = Inflater(true)
                        try { InflaterInputStream(content.inputStream(), inflater).use { boundedInflate(it, limit, prefix) } }
                        finally { inflater.end() }
                    }
                "br" -> (if (prefix) NativeCore.decompressBrotliPrefix(content, limit) else NativeCore.decompressBrotli(content, limit))
                    ?: throw IllegalArgumentException("Brotli unavailable, incomplete or over decoded limit")
                "zstd" -> (if (prefix) NativeCore.decompressZstdPrefix(content, limit) else NativeCore.decompressZstd(content, limit))
                    ?: throw IllegalArgumentException("Zstd unavailable, incomplete or over decoded limit")
                else -> throw IllegalArgumentException("Unsupported content encoding: $encoding")
            }
        }
        return content
    }

    /** History entities are already dechunked; decode only a bounded content prefix. */
    fun decodeDiscoveryBody(headers: String, bytes: ByteArray, limit: Int): String? {
        require(limit in 1..1024 * 1024 && bytes.size <= limit)
        val encodings = headers.lineSequence().filter { it.substringBefore(':').equals("Content-Encoding", true) }
            .flatMap { it.substringAfter(':', "").split(',').asSequence() }
            .map { it.substringBefore(';').trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() && it != "identity" }.toList()
        require(encodings.size <= 4)
        val decoded = decodeContent(bytes, encodings, limit, true)
        val type = headers.lineSequence().firstOrNull { it.startsWith("Content-Type:", true) }.orEmpty()
        val charset = Regex("charset\\s*=\\s*[\"']?([^;\\s\"']+)", RegexOption.IGNORE_CASE).find(type)?.groupValues?.get(1)
        return when (charset?.lowercase(Locale.ROOT)) {
            null, "utf-8", "utf8", "us-ascii" -> decoded.toString(Charsets.UTF_8)
            "iso-8859-1", "latin1", "latin-1" -> decoded.toString(Charsets.ISO_8859_1)
            else -> null
        }?.takeIf { text -> text.none { it.code < 32 && it !in "\r\n\t" } }
    }

    /** Decode a bounded compressed prefix for Pretty while leaving the stored wire response untouched. */
    fun captureLargePrefix(headers: String, compressedPrefix: ByteArray, wireSize: Int): Response? {
        if (wireSize <= WorkbenchTools.SMART_DECODE_BYTES || compressedPrefix.isEmpty() ||
            compressedPrefix.size > WorkbenchTools.MAX_TEXT || headers.lineSequence().none { it.startsWith("Content-Encoding:", true) }) return null
        val head = headers.trimEnd('\r', '\n').replace("\r\n", "\n").lineSequence().joinToString("\r\n")
        val raw = head + "\r\n\r\n" + compressedPrefix.toString(Charsets.ISO_8859_1)
        return runCatching { capture(raw, decodePrefix = true, capturedSizeOverride = wireSize) }.getOrNull()
    }

    fun hasSupportedContentEncoding(headers: String): Boolean = headers.lineSequence()
        .filter { it.substringBefore(':').equals("Content-Encoding", true) }
        .flatMap { it.substringAfter(':', "").split(',').asSequence() }
        .map { it.substringBefore(';').trim().lowercase(Locale.ROOT) }
        .any { it in setOf("gzip", "x-gzip", "deflate", "br", "zstd") }

    /** Strict streaming JSON, preserving duplicate names/number lexemes; no recursive tree. */
    private fun prettyJson(text: String): String {
        if (text.length > MAX_DISPLAY) return text
        return runCatching {
            val output = StringBuilder()
            val sink = object : Writer() {
                override fun write(chars: CharArray, offset: Int, length: Int) {
                    require(output.length + length <= MAX_DISPLAY) { "Pretty JSON exceeds display limit." }
                    output.append(chars, offset, length)
                }
                override fun flush() = Unit
                override fun close() = Unit
            }
            val reader = JsonReader(text.reader()).apply { strictness = Strictness.STRICT }
            val writer = JsonWriter(sink).apply { setIndent("  "); strictness = Strictness.STRICT }
            var depth = 0
            var tokens = 0
            while (true) {
                require(++tokens <= 65536 && depth <= 64) { "JSON preview complexity limit." }
                when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> { reader.beginObject(); writer.beginObject(); depth++ }
                    JsonToken.END_OBJECT -> { reader.endObject(); writer.endObject(); depth-- }
                    JsonToken.BEGIN_ARRAY -> { reader.beginArray(); writer.beginArray(); depth++ }
                    JsonToken.END_ARRAY -> { reader.endArray(); writer.endArray(); depth-- }
                    JsonToken.NAME -> writer.name(reader.nextName())
                    JsonToken.STRING -> writer.value(reader.nextString())
                    JsonToken.NUMBER -> writer.jsonValue(reader.nextString())
                    JsonToken.BOOLEAN -> writer.value(reader.nextBoolean())
                    JsonToken.NULL -> { reader.nextNull(); writer.nullValue() }
                    JsonToken.END_DOCUMENT -> break
                }
            }
            writer.close()
            output.toString()
        }.getOrElse { text }
    }

    /** Bounded source formatting only; markup is never rendered or executed. */
    internal fun prettyBody(text: String, contentType: String): String {
        if (text.length > MAX_DISPLAY) return text
        if (contentType !in setOf("text/html", "application/xhtml+xml", "image/svg+xml")) return prettyJson(text)
        val formatted = text.replace("><", ">\n<")
        return if (formatted.length <= MAX_DISPLAY) formatted else text
    }

    private fun boundedDisplay(value: String, suffix: String = ""): String {
        var end = minOf(value.length, MAX_DISPLAY)
        if (end in 1 until value.length && value[end - 1].isHighSurrogate() && value[end].isLowSurrogate()) end--
        return value.substring(0, end) +
            (if (end < value.length) "\n[Display truncated at 262,144 UTF-16 code units]" else "") + suffix
    }

    private fun boundedInflate(input: InputStream, maxOutput: Int = WorkbenchTools.SMART_DECODE_BYTES,
                               stopAtCap: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        try {
            while (true) {
                val remaining = maxOutput - out.size()
                if (remaining == 0 && stopAtCap) return out.toByteArray()
                val count = input.read(buffer, 0, minOf(buffer.size, remaining + if (stopAtCap) 0 else 1))
                if (count < 0) return out.toByteArray()
                require(out.size() + count <= maxOutput) { "Decoded response exceeds ${maxOutput / 1024} KiB." }
                out.write(buffer, 0, count)
            }
        } catch (truncated: java.io.IOException) {
            if (stopAtCap && out.size() > 0) return out.toByteArray()
            throw truncated
        }
    }

    private fun dechunk(bytes: ByteArray, prefixOnly: Boolean = false): Pair<ByteArray, String> {
        val raw = bytes.toString(Charsets.ISO_8859_1)
        val out = ByteArrayOutputStream()
        var offset = 0
        while (true) {
            val end = raw.indexOf("\r\n", offset)
            if (end < offset && prefixOnly) return out.toByteArray() to ""
            require(end >= offset)
            val size = raw.substring(offset, end).substringBefore(';').trim().toLongOrNull(16)
            require(size != null && size >= 0 && (prefixOnly || size <= MAX_RESPONSE))
            offset = end + 2
            if (size == 0L) return out.toByteArray() to raw.substring(offset).removeSuffix("\r\n")
            if (prefixOnly && size > bytes.size - offset) {
                if (offset < bytes.size) out.write(bytes, offset, bytes.size - offset)
                return out.toByteArray() to ""
            }
            if (prefixOnly && offset + size + 2 > bytes.size) {
                out.write(bytes, offset, size.toInt())
                return out.toByteArray() to ""
            }
            require(size <= bytes.size - offset && offset + size + 2 <= bytes.size)
            out.write(bytes, offset, size.toInt())
            offset += size.toInt()
            require(raw.startsWith("\r\n", offset))
            offset += 2
        }
    }

    private fun hex(bytes: ByteArray): String {
        val alphabet = "0123456789ABCDEF"
        val out = StringBuilder()
        // Hex expands bytes; bound before allocating a display-sized string.
        val limit = minOf(bytes.size, 48 * 1024)
        for (offset in 0 until limit step 16) {
            out.append(offset.toString(16).padStart(8, '0')).append("  ")
            for (i in 0..15) {
                if (offset + i < limit) {
                    val n = bytes[offset + i].toInt() and 255
                    out.append(alphabet[n ushr 4]).append(alphabet[n and 15]).append(' ')
                } else out.append("   ")
            }
            out.append(" |")
            for (i in offset until minOf(offset + 16, limit)) {
                val n = bytes[i].toInt() and 255
                out.append(if (n in 32..126) n.toChar() else '.')
            }
            out.append("|\n")
        }
        if (limit < bytes.size) out.append("[Hex preview truncated at 48 KiB; ${bytes.size} captured bytes retained]")
        return out.toString()
    }

    /** One socket per explicit send, with cancellation during connect/TLS/read/write. */
    class Call internal constructor(private val raw: String) {
        private val started = AtomicBoolean(false)
        private val cancelled = AtomicBoolean(false)
        private val activeSocket = AtomicReference<Socket?>()
        private val metricsRef = AtomicReference<RepeaterMetrics?>()
        val isCancelled: Boolean get() = cancelled.get()
        val metrics: RepeaterMetrics? get() = metricsRef.get()

        fun cancel() {
            cancelled.set(true)
            metricsRef.set(null)
            runCatching { activeSocket.get()?.close() }
        }

        fun execute(): String {
            metricsRef.set(null)
            val recorder = NetworkRecorder(System.nanoTime())
            return try {
                executeWire(null, MAX_RESPONSE, recorder).use { capture ->
                    val result = capture.readBounded(MAX_RESPONSE).toString(Charsets.ISO_8859_1) +
                        if (capture.truncated) "\n[Response capture truncated at 2 MiB]" else ""
                    if (!cancelled.get()) metricsRef.set(recorder.result(null))
                    result
                }
            } catch (error: Throwable) {
                metricsRef.set(null)
                throw error
            }
        }

        /** Production keeps wire data on disk; JVM-only callers get a bounded 512 KiB fallback. */
        fun executeResponse(directory: java.io.File? = null): Response {
            metricsRef.set(null)
            val recorder = NetworkRecorder(System.nanoTime())
            val spool = try {
                executeWire(directory, if (directory == null) WorkbenchTools.SMART_DECODE_BYTES else MAX_CAPTURE,
                    recorder, tcpNoDelay = true)
            } catch (error: Throwable) {
                metricsRef.set(null)
                throw error
            }
            return try {
                val response = if (spool.length <= WorkbenchTools.SMART_DECODE_BYTES) {
                    capture(spool.readBounded(WorkbenchTools.SMART_DECODE_BYTES).toString(Charsets.ISO_8859_1), raw.substringBefore(' '))
                        .copy(spool = spool, truncated = spool.truncated)
                } else Response(byteArrayOf(), spool.headers, byteArrayOf(), null, null,
                    spool.headers.lineSequence().firstOrNull { it.startsWith("Content-Type:", true) }?.substringAfter(':')?.trim().orEmpty(),
                    "", "", spool.truncated, spool, spool.length)
                if (!cancelled.get()) metricsRef.set(recorder.result(response.decodedBodyBytes?.size?.toLong()))
                response
            } catch (error: Throwable) {
                metricsRef.set(null)
                spool.close()
                throw error
            }
        }

        private fun executeWire(directory: java.io.File?, limit: Int, recorder: NetworkRecorder,
                                tcpNoDelay: Boolean = false): RepeaterBodySpool {
            check(started.compareAndSet(false, true)) { "Create a new call for each send." }
            checkCancelled()
            require(raw.all { it.code <= 255 }) { "Encode non-Latin request text before sending." }
            // Workbench drafts may carry HTTP/2 or HTTP/1.0 request lines; this sender is HTTP/1.1 wire.
            val request = PlainHttpRequest.parse(raw.toByteArray(Charsets.ISO_8859_1), null, allowWorkbenchVersions = true)
                ?: PlainHttpRequest.parse(HttpMessageEditor.stripH2DraftFields(raw).toByteArray(Charsets.ISO_8859_1), null,
                    allowWorkbenchVersions = true)
            require(request != null && request.method != "CONNECT") { "Invalid HTTP(S) request" }
            val uri = URI(request.target)
            val host = HttpMessageEditor.targetHost(uri)
            val port = if (uri.port > 0) uri.port else if (request.scheme == "https") 443 else 80
            val path = uri.rawPath.orEmpty().ifEmpty { "/" } + uri.rawQuery?.let { "?$it" }.orEmpty()
            val wire = "${request.method} $path HTTP/1.1" +
                withClose(raw, wireDroppedFields(request.version)).substring(raw.indexOf("\r\n"))
            val hooks = object : RepeaterH2Transport.ExchangeHooks {
                override fun uploadStarted() = recorder.uploadStarted()
                override fun uploadFinished() = recorder.uploadFinished()
                override fun responseHeaders() = recorder.responseStarted()
            }
            return Socket(Proxy.NO_PROXY).use { socket ->
                activeSocket.set(socket)
                try {
                    checkCancelled()
                    val resolved: InetAddress = if (isIpLiteral(host)) {
                        InetAddress.getByName(host)
                    } else {
                        val dnsStart = System.nanoTime()
                        val addresses = InetAddress.getAllByName(host)
                        val first = addresses.firstOrNull() ?: throw java.net.UnknownHostException(host)
                        recorder.dnsNanos = (System.nanoTime() - dnsStart).coerceAtLeast(1L)
                        first
                    }
                    checkCancelled()
                    val socketStart = System.nanoTime()
                    socket.connect(InetSocketAddress(resolved, port), CONNECT_TIMEOUT)
                    recorder.socketNanos = (System.nanoTime() - socketStart).coerceAtLeast(1L)
                    socket.soTimeout = READ_TIMEOUT
                    recorder.remoteIp = runCatching { socket.inetAddress?.hostAddress }.getOrNull()
                    recorder.remotePort = runCatching { socket.port }.getOrNull()?.takeIf { it > 0 } ?: port
                    recorder.routingWarning = routingWarning(host, runCatching { socket.inetAddress }.getOrNull())
                    recorder.reusedConnection = false
                    checkCancelled()
                    if (request.scheme == "https") {
                        // Avoid holding small TLS/request writes behind a delayed ACK.
                        if (tcpNoDelay) runCatching { socket.tcpNoDelay = true }
                        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                        val sslStart = System.nanoTime()
                        (factory.createSocket(socket, host, port, true) as SSLSocket).use { tls ->
                            tls.soTimeout = READ_TIMEOUT
                            // An HTTP/2 draft offers h2; a negotiated selection uses native framing,
                            // otherwise the same normalized draft goes to the HTTP/1.1 wire sender.
                            tls.sslParameters = tlsParameters(host, tls.sslParameters).apply {
                                applicationProtocols = upstreamAlpn(request.version)
                            }
                            tls.startHandshake()
                            recorder.sslNanos = (System.nanoTime() - sslStart).coerceAtLeast(1L)
                            checkCancelled()
                            val session = tls.session
                            recorder.tlsVersion = normalizeTlsValue(runCatching { session.protocol }.getOrNull())
                            recorder.cipherSuite = normalizeTlsValue(runCatching { session.cipherSuite }.getOrNull())
                            val selected = runCatching { tls.applicationProtocol }.getOrNull()
                            recorder.alpn = normalizeTlsValue(selected)
                            if (request.version == "HTTP/2" && selected.equals("h2", true)) {
                                recorder.protocol = "h2"
                                recorder.uploadHeaderBytes = null
                                recorder.uploadBodyBytes = requestBodyBytes(request.raw)
                                recorder.uploadHeaderWireExact = false
                                recorder.uploadBodyWireExact = false
                                val spool = RepeaterH2Transport.exchange(tls, request, path, directory, limit, hooks)
                                recorder.finishNetwork()
                                recorder.captureDownload(spool)
                                spool
                            } else {
                                recorder.protocol = "HTTP/1.1"
                                configureH1Upload(recorder, wire)
                                recorder.fallbackNote = h2FallbackNote(request.version, request.scheme, selected)
                                val spool = exchange(tls, wire, request.method, directory, limit, recorder)
                                recorder.finishNetwork()
                                recorder.captureDownload(spool)
                                spool
                            }
                        }
                    } else {
                        recorder.protocol = "HTTP/1.1"
                        configureH1Upload(recorder, wire)
                        recorder.fallbackNote = h2FallbackNote(request.version, request.scheme, null)
                        val spool = exchange(socket, wire, request.method, directory, limit, recorder)
                        recorder.finishNetwork()
                        recorder.captureDownload(spool)
                        spool
                    }
                } finally {
                    activeSocket.compareAndSet(socket, null)
                }
            }
        }

        private fun checkCancelled() {
            if (cancelled.get()) throw InterruptedIOException("Request cancelled.")
        }
    }

    private fun withClose(raw: String, extraDrops: Set<String> = emptySet()): String {
        val split = raw.indexOf("\r\n\r\n")
        val lines = raw.substring(0, split).split("\r\n").filterNot {
            val name = it.substringBefore(':').lowercase(Locale.ROOT)
            name == "connection" || name == "proxy-connection" || name in extraDrops
        }
        return (lines + "Connection: close").joinToString("\r\n") + "\r\n\r\n" + raw.substring(split + 4)
    }

    private fun exchange(socket: Socket, raw: String, method: String, directory: java.io.File?, limit: Int,
                         recorder: NetworkRecorder): RepeaterBodySpool {
        val output = socket.getOutputStream()
        recorder.uploadStarted()
        output.write(raw.toByteArray(Charsets.ISO_8859_1))
        output.flush()
        recorder.uploadFinished()
        val spool = RepeaterBodySpool(directory, limit)
        return try {
            ResponseReader(BufferedInputStream(socket.getInputStream()), spool, limit) {
                recorder.responseStarted()
            }.read(method)
        } catch (error: Throwable) { spool.close(); throw error }
    }

    /** Keep raw status/headers/body, but finish on HTTP framing rather than waiting for EOF. */
    private class ResponseReader(private val input: InputStream, private val out: RepeaterBodySpool,
                                 private val limit: Int, private val onResponseStart: (() -> Unit)? = null) {
        private val buffer = ByteArray(8192)
        private var responseStarted = false

        fun read(method: String): RepeaterBodySpool {
            try {
                var interim = 0
                while (true) {
                    val head = header()
                    out.headers += head
                    val lines = head.removeSuffix("\r\n\r\n").split("\r\n")
                    require(Regex("HTTP/1\\.[01] [1-5][0-9]{2}(?: [\\x20-\\x7E]*)?").matches(lines.first())) { "Invalid response status line." }
                    val status = lines.first().substring(9, 12).toInt()
                    val fields = lines.drop(1).map { line ->
                        val colon = line.indexOf(':')
                        require(colon > 0 && Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+").matches(line.substring(0, colon)) &&
                            line.substring(colon + 1).none { (it.code < 0x20 && it != '\t') || it.code == 0x7f }) { "Invalid response header." }
                        line.substring(0, colon).lowercase(Locale.ROOT) to line.substring(colon + 1).trim()
                    }
                    if (status in 100..199 && status != 101) {
                        require(++interim <= 8) { "Too many informational responses." }
                        continue
                    }
                    if (method == "HEAD" || status in setOf(101, 204, 304)) return result()
                    val transfer = fields.filter { it.first == "transfer-encoding" }.flatMap { it.second.split(',') }
                        .map { it.trim().lowercase(Locale.ROOT) }
                    val lengths = fields.filter { it.first == "content-length" }.map { it.second }
                    require(lengths.size <= 1 && !(transfer.isNotEmpty() && lengths.isNotEmpty())) { "Ambiguous response framing." }
                    when {
                        transfer.lastOrNull() == "chunked" -> chunks()
                        transfer.isNotEmpty() -> untilClose()
                        lengths.isNotEmpty() -> {
                            require(lengths.single().matches(Regex("[0-9]+"))) { "Invalid response Content-Length." }
                            val length = lengths.single().toLongOrNull()
                            require(length != null && length >= 0) { "Invalid response Content-Length." }
                            exactly(length)
                        }
                        else -> untilClose()
                    }
                    return result()
                }
            } catch (_: CaptureLimit) {
                out.truncated = true
                return result()
            }
        }

        private fun result(): RepeaterBodySpool = out.apply { finish() }

        private fun byte(): Int {
            val next = input.read()
            if (next < 0) throw EOFException("Response ended before its declared length.")
            if (!responseStarted) {
                responseStarted = true
                onResponseStart?.invoke()
            }
            if (out.size() >= limit) throw CaptureLimit()
            out.write(next)
            return next
        }

        private fun line(): String {
            val text = ByteArrayOutputStream()
            while (text.size() < PlainHttpRequest.MAX_HEAD) {
                val next = byte()
                if (next == 13) {
                    require(byte() == 10) { "Response requires CRLF line endings." }
                    return text.toString(Charsets.ISO_8859_1.name())
                }
                require(next != 10) { "Response requires CRLF line endings." }
                text.write(next)
            }
            throw IllegalArgumentException("Response line exceeds 32 KiB.")
        }

        private fun header(): String {
            val start = out.size()
            val text = StringBuilder()
            while (true) {
                val next = line()
                require(out.size() - start <= PlainHttpRequest.MAX_HEAD) { "Response headers exceed 32 KiB." }
                text.append(next).append("\r\n")
                if (next.isEmpty()) return text.toString()
            }
        }

        private fun exactly(length: Long) {
            var left = length
            while (left > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), left, (limit - out.size() + 1).toLong()).toInt())
                if (count < 0) throw EOFException("Response ended before its declared length.")
                val keep = minOf(count, limit - out.size())
                out.write(buffer, 0, keep)
                if (keep < count) throw CaptureLimit()
                left -= count
            }
        }

        private fun untilClose() {
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, limit - out.size() + 1))
                if (count < 0) return
                val keep = minOf(count, limit - out.size())
                out.write(buffer, 0, keep)
                if (keep < count) throw CaptureLimit()
            }
        }

        private fun chunks() {
            while (true) {
                val value = line().substringBefore(';').trim()
                require(value.matches(Regex("[0-9A-Fa-f]+"))) { "Invalid chunk size." }
                val size = value.toLongOrNull(16)
                require(size != null && size >= 0) { "Invalid chunk size." }
                if (size == 0L) {
                    val start = out.size()
                    while (true) {
                        val trailer = line()
                        require(out.size() - start <= PlainHttpRequest.MAX_HEAD) { "Response trailers exceed 32 KiB." }
                        if (trailer.isEmpty()) return
                        require(trailer.indexOf(':') > 0) { "Invalid response trailer." }
                        out.trailers += trailer + "\r\n"
                    }
                }
                exactly(size)
                require(byte() == 13 && byte() == 10) { "Invalid chunk terminator." }
            }
        }
    }

    private class CaptureLimit : java.io.IOException()
}

/** Per-response spans in a shared rotating cache; the final owner releases its segments. */
class RepeaterBodySpool(private val directory: java.io.File?, private val limit: Int = if (directory == null) WorkbenchTools.SMART_DECODE_BYTES else RepeaterClient.MAX_CAPTURE) : WorkbenchTools.ChunkSource, java.io.Closeable {
    companion object {
        private val initialized = mutableSetOf<String>()
        private val stores = mutableMapOf<String, HistoryBodySpool>()
        private val owners = mutableMapOf<String, Int>()
        @Synchronized private fun prepare(directory: java.io.File) {
            directory.mkdirs()
            if (initialized.add(directory.canonicalPath)) directory.listFiles()?.filter {
                it.name.startsWith("response-") && it.name.endsWith(".body")
            }?.forEach { it.delete() }
        }
        @Synchronized private fun store(directory: java.io.File): HistoryBodySpool {
            prepare(directory)
            val key = directory.canonicalPath
            owners[key] = (owners[key] ?: 0) + 1
            return stores.getOrPut(key) { HistoryBodySpool(directory) }.also { it.activate() }
        }
        @Synchronized private fun release(directory: java.io.File, store: HistoryBodySpool) {
            val key = directory.canonicalPath
            val remaining = (owners[key] ?: 1) - 1
            if (remaining <= 0) {
                owners.remove(key)
                store.purgeFilesNow()
            } else owners[key] = remaining
        }
        @Synchronized fun purgeDirectory(directory: java.io.File) {
            val canonical = runCatching { directory.canonicalPath }.getOrDefault(directory.absolutePath)
            stores[canonical]?.purgeFilesNow() ?: run {
                directory.listFiles()?.filter { it.name == "segment_0" || it.name == "segment_1" ||
                    it.name.startsWith("response-") && it.name.endsWith(".body") }?.forEach { it.delete() }
            }
        }
    }
    private val segmentStore = directory?.let(::store)
    private data class Span(val localOffset: Int, val ref: HistoryBodyRef)
    private val spans = ArrayList<Span>()
    private class MemoryCapture : ByteArrayOutputStream() {
        fun chunk(offset: Int, count: Int) = buf.copyOfRange(offset, offset + count)
    }
    private var memory = if (segmentStore == null) MemoryCapture() else null
    private val pending = if (segmentStore == null) null else ByteArray(8192)
    private var pendingSize = 0
    private var closed = false
    private var finished = false
    override var length = 0; private set
    val reference: HistoryBodyRef get() = HistoryBodyRef(0, length)
    var headers = ""; internal set
    var trailers = ""; internal set
    var truncated = false; internal set
    init { require(limit in 1..RepeaterClient.MAX_CAPTURE) }
    fun size() = length
    @Synchronized fun write(value: Int) {
        check(!closed && !finished && length < limit)
        val bytes = byteArrayOf(value.toByte())
        write(bytes)
    }
    @Synchronized fun write(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) {
        check(!closed && !finished && length + count.toLong() <= limit)
        if (segmentStore == null) memory!!.write(bytes, offset, count)
        else {
            var source = offset
            var remaining = count
            while (remaining > 0) {
                val copy = minOf(remaining, pending!!.size - pendingSize)
                bytes.copyInto(pending, pendingSize, source, source + copy)
                pendingSize += copy
                source += copy
                remaining -= copy
                length += copy
                if (pendingSize == pending.size) flushPending()
            }
            return
        }
        length += count
    }
    private fun flushPending() {
        if (pendingSize <= 0) return
        val localOffset = length - pendingSize
        val ref = segmentStore!!.appendNow(pending!!, 0, pendingSize)
        spans += Span(localOffset, ref)
        pendingSize = 0
    }
    @Synchronized fun finish() { if (!finished && segmentStore != null) flushPending(); finished = true }
    @Synchronized override fun readChunk(offset: Int, maxBytes: Int): ByteArray {
        if (closed || offset !in 0..length || maxBytes <= 0) return byteArrayOf()
        if (segmentStore != null && pendingSize > 0) flushPending()
        if (segmentStore == null) return memory!!.chunk(offset, minOf(length - offset, maxBytes, WorkbenchTools.CHUNK_BYTES))
        val wanted = minOf(length - offset, maxBytes, WorkbenchTools.CHUNK_BYTES)
        val result = ByteArray(wanted)
        var local = offset
        var copied = 0
        for (span in spans) {
            if (local >= span.localOffset + span.ref.length) continue
            if (local < span.localOffset) return byteArrayOf()
            val inSpan = local - span.localOffset
            val chunk = segmentStore.readChunk(span.ref, inSpan, wanted - copied)
            if (chunk.isEmpty()) return byteArrayOf()
            chunk.copyInto(result, copied)
            copied += chunk.size
            local += chunk.size
            if (copied == wanted) return result
        }
        return byteArrayOf()
    }
    @Synchronized fun readPrefix(offset: Int, maxBytes: Int): ByteArray {
        if (closed || offset !in 0..length || maxBytes <= 0) return byteArrayOf()
        val count = minOf(length - offset, maxBytes, WorkbenchTools.MAX_TEXT)
        val result = ByteArray(minOf(count, WorkbenchTools.MAX_TEXT))
        var cursor = 0
        while (cursor < result.size) {
            val chunk = readChunk(offset + cursor, minOf(result.size - cursor, WorkbenchTools.CHUNK_BYTES))
            if (chunk.isEmpty()) return byteArrayOf()
            chunk.copyInto(result, cursor)
            cursor += chunk.size
        }
        return result
    }
    fun readBounded(maxBytes: Int): ByteArray {
        require(maxBytes in 0..RepeaterClient.MAX_RESPONSE)
        val result = ByteArray(minOf(length, maxBytes)); var cursor = 0
        while (cursor < result.size) {
            val chunk = readChunk(cursor, result.size - cursor)
            check(chunk.isNotEmpty()) { "Response cache unavailable" }
            chunk.copyInto(result, cursor); cursor += chunk.size
        }
        return result
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        memory = null
        spans.clear()
        directory?.let { if (segmentStore != null) release(it, segmentStore) }
    }
}
