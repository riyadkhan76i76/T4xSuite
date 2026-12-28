package dev.t4xsuite.proxy

import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ArrayBlockingQueue

enum class ExchangeState { CONNECTED, CAPTURED, PAUSED, FORWARDED, DROPPED, FAILED }

/** Live SSE/WebSocket detail log retained per History row, independent of the body prefix. */
internal const val MAX_SESSION_STREAM_LOG = 64 * 1024

data class ProxyExchange(
    val id: Long,
    @Volatile var method: String,
    @Volatile var target: String,
    val isHttps: Boolean,
    val time: String,
    @Volatile var state: ExchangeState,
    @Volatile var status: Int = 0,
    @Volatile var request: String = "",
    @Volatile var responseHeaders: String = "",
    @Volatile var responseBody: ByteArray = ByteArray(0),
    @Volatile var responseMime: String = "text/plain",
    @Volatile var elapsedMs: Long = 0,
    @Volatile var requestBodySpool: HistoryBodyRef? = null,
    @Volatile var responseBodySpool: HistoryBodyRef? = null,
    @Volatile var requestBodySpooling: Boolean = false,
    @Volatile var responseBodySpooling: Boolean = false,
    /** Negotiated application protocol for the History label, never the replay wire syntax. */
    @Volatile var protocol: String = "HTTP/1.1",
    /** Bounded decoded SSE events or WebSocket frames, appended while the stream is still open. */
    @Volatile var streamLog: String = "",
)

data class HistoryBodySpan(val bodyOffset: Int, val spoolOffset: Long, var length: Int)
data class HistoryBodyRef(val offset: Long, val length: Int, val epoch: Long = 0,
                          val spans: List<HistoryBodySpan> = emptyList())

/** Positional cache reads never allocate more than one viewer page; eviction fails closed. */
internal fun readSpoolChunk(file: File, offset: Long, length: Int, maxBytes: Int): ByteArray {
    if (offset < 0 || length < 0 || maxBytes <= 0) return ByteArray(0)
    val count = minOf(length, maxBytes, WorkbenchTools.CHUNK_BYTES)
    return runCatching {
        RandomAccessFile(file, "r").use { input ->
            if (offset > input.length() || length.toLong() > input.length() - offset) return@use ByteArray(0)
            val bytes = ByteArray(count)
            val buffer = java.nio.ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                if (input.channel.read(buffer, offset + buffer.position()) <= 0) return@use ByteArray(0)
            }
            bytes
        }
    }.getOrElse { ByteArray(0) }
}

/** Two fixed-size cache segments, with generation-checked logical offsets and no compaction. */
internal class HistoryBodySpool(directory: File) {
    companion object {
        const val MAX_CAPTURE = 16 * 1024 * 1024
        const val SEGMENT_BYTES = 32 * 1024 * 1024
        const val MAX_DISK_BYTES = 2 * SEGMENT_BYTES
    }
    private val files = arrayOf(File(directory, "segment_0"), File(directory, "segment_1"))
    private val segmentGenerations = longArrayOf(-1L, -1L)
    private var logicalEnd = 0L
    private var epoch = 0L
    private var writer: RandomAccessFile? = null
    private var writerSlot = -1
    private var purged = false
    private val io = ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(16), { r -> Thread(r, "t4xsuite-history-spool").apply { isDaemon = true } }, ThreadPoolExecutor.CallerRunsPolicy())
    private val lock = Any()

    init {
        directory.mkdirs()
        File(directory, "bodies.bin").delete()
        directory.listFiles()?.filter { it.name.startsWith("stream-") && it.name.endsWith(".body") }?.forEach { it.delete() }
        // Initialize before live streams can acquire an epoch; no startup/purge race.
        clearSegmentsLocked()
    }

    private fun clearSegmentsLocked(deleteFiles: Boolean = false) = synchronized(lock) {
        epoch++
        logicalEnd = 0
        runCatching { writer?.close() }; writer = null; writerSlot = -1
        segmentGenerations.fill(-1L)
        purged = deleteFiles
        files.forEach { file ->
            if (deleteFiles) file.delete() else RandomAccessFile(file, "rw").use { it.setLength(0) }
        }
    }

    /** Appends across the two bounded segments; a recycled generation invalidates old spans. */
    private fun appendLocked(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size): Long {
        check(!purged) { "Spool has been purged." }
        val start = logicalEnd
        var source = offset
        var remaining = count
        while (remaining > 0) {
            val generation = logicalEnd / SEGMENT_BYTES
            val slot = (generation % 2).toInt()
            val inSegment = (logicalEnd % SEGMENT_BYTES).toInt()
            if (segmentGenerations[slot] != generation) {
                writer?.close(); writer = null; writerSlot = -1
                RandomAccessFile(files[slot], "rw").use { it.setLength(0) }
                segmentGenerations[slot] = generation
            }
            val amount = minOf(remaining, SEGMENT_BYTES - inSegment)
            if (writerSlot != slot || writer == null) {
                writer?.close()
                writer = RandomAccessFile(files[slot], "rw")
                writerSlot = slot
            }
            writer!!.seek(inSegment.toLong())
            writer!!.write(bytes, source, amount)
            logicalEnd += amount
            source += amount
            remaining -= amount
        }
        return start
    }

    private fun spansFor(bodyOffset: Int, spoolOffset: Long, count: Int): List<HistoryBodySpan> {
        val result = ArrayList<HistoryBodySpan>(2)
        var body = bodyOffset
        var spool = spoolOffset
        var remaining = count
        while (remaining > 0) {
            val piece = minOf(remaining, SEGMENT_BYTES - (spool % SEGMENT_BYTES).toInt())
            result += HistoryBodySpan(body, spool, piece)
            body += piece
            spool += piece
            remaining -= piece
        }
        return result
    }

    fun append(bytes: ByteArray): CompletableFuture<HistoryBodyRef> {
        val owned = bytes.copyOf()
        return CompletableFuture.supplyAsync({ synchronized(lock) {
            val start = appendLocked(owned)
            HistoryBodyRef(start, owned.size, epoch, spansFor(0, start, owned.size))
        } }, io)
    }

    @Synchronized fun appendNow(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size): HistoryBodyRef = synchronized(lock) {
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count)
        val start = appendLocked(bytes, offset, count)
        HistoryBodyRef(start, count, epoch, spansFor(0, start, count))
    }

    /** A live stream retains only its first [maxCapture] bytes directly in the quota-bounded segments. */
    fun capture(maxCapture: Long = MAX_CAPTURE.toLong()) = synchronized(lock) { Capture(epoch, maxCapture) }

    inner class Capture(private val captureEpoch: Long, private val maxCapture: Long = MAX_CAPTURE.toLong()) {
        private var length = 0
        private val spans = ArrayList<HistoryBodySpan>()

        @Synchronized fun add(bytes: ByteArray, count: Int) {
            require(count in 0..bytes.size)
            val retained = minOf(count.toLong(), (maxCapture - length).coerceAtLeast(0L)).toInt()
            if (retained <= 0) return
            synchronized(lock) {
                if (captureEpoch != epoch) return
                val offset = appendLocked(bytes, 0, retained)
                for (part in spansFor(length, offset, retained)) {
                    val previous = spans.lastOrNull()
                    val sameSegment = previous != null && previous.spoolOffset / SEGMENT_BYTES == part.spoolOffset / SEGMENT_BYTES
                    if (previous != null && sameSegment && previous.bodyOffset + previous.length == part.bodyOffset &&
                        previous.spoolOffset + previous.length == part.spoolOffset) {
                        previous.length += part.length
                    } else {
                        spans += part
                    }
                }
                length += retained
            }
        }

        @Synchronized fun finish(): CompletableFuture<HistoryBodyRef>? {
            synchronized(lock) {
                if (length == 0 || captureEpoch != epoch) return null
                val refs = spans.map { it.copy() }
                val offset = refs.firstOrNull()?.spoolOffset ?: return null
                return CompletableFuture.completedFuture(HistoryBodyRef(offset, length, captureEpoch, refs))
            }
        }

        @Synchronized fun discard() { spans.clear(); length = 0 }
    }

    fun readChunk(offset: Long, length: Int, maxBytes: Int = WorkbenchTools.CHUNK_BYTES): ByteArray = synchronized(lock) {
        readChunkLocked(offset, length, maxBytes, null)
    }

    /** Reference-aware read protects old History rows from Clear and segment reuse. */
    fun readChunk(ref: HistoryBodyRef, bodyOffset: Int, maxBytes: Int = WorkbenchTools.CHUNK_BYTES): ByteArray = synchronized(lock) {
        if (bodyOffset !in 0..ref.length || ref.epoch != epoch) return@synchronized ByteArray(0)
        if (ref.spans.isEmpty()) return@synchronized readChunkLocked(ref.offset + bodyOffset, ref.length - bodyOffset, maxBytes, ref.epoch)
        if (bodyOffset == ref.length || maxBytes <= 0) return@synchronized ByteArray(0)
        val wanted = minOf(ref.length - bodyOffset, maxBytes, WorkbenchTools.CHUNK_BYTES)
        val result = ByteArray(wanted)
        var bodyCursor = bodyOffset
        var copied = 0
        for (span in ref.spans) {
            if (bodyCursor >= span.bodyOffset + span.length) continue
            if (bodyCursor < span.bodyOffset) return@synchronized ByteArray(0)
            val within = bodyCursor - span.bodyOffset
            val part = readChunkLocked(span.spoolOffset + within, span.length - within, wanted - copied, ref.epoch)
            if (part.isEmpty()) return@synchronized ByteArray(0)
            part.copyInto(result, copied)
            copied += part.size
            bodyCursor += part.size
            if (copied == wanted) return@synchronized result
        }
        ByteArray(0)
    }

    private fun readChunkLocked(offset: Long, length: Int, maxBytes: Int, expectedEpoch: Long?): ByteArray {
        if (offset < 0 || length < 0 || maxBytes <= 0 || (expectedEpoch != null && expectedEpoch != epoch) || offset >= logicalEnd)
            return ByteArray(0)
        val generation = offset / SEGMENT_BYTES
        val slot = (generation % 2).toInt()
        if (segmentGenerations[slot] != generation) return ByteArray(0)
        val inSegment = (offset % SEGMENT_BYTES).toInt()
        val count = minOf(length, maxBytes, WorkbenchTools.CHUNK_BYTES, SEGMENT_BYTES - inSegment,
            (logicalEnd - offset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        return readSpoolChunk(files[slot], inSegment.toLong(), count, count)
    }

    /** Reads at most the requested prefix using positional reads, never materializing the entity tail. */
    fun readPrefix(ref: HistoryBodyRef, maxBytes: Int): ByteArray = synchronized(lock) {
        require(maxBytes >= 0)
        if (ref.epoch != epoch) return@synchronized ByteArray(0)
        val result = java.io.ByteArrayOutputStream(minOf(ref.length, maxBytes))
        var cursor = 0
        while (cursor < minOf(ref.length, maxBytes)) {
            val chunk = readChunk(ref, cursor, minOf(WorkbenchTools.CHUNK_BYTES, maxBytes - cursor))
            if (chunk.isEmpty()) break
            result.write(chunk)
            cursor += chunk.size
        }
        result.toByteArray()
    }

    fun prettyCompressedPrefix(ref: HistoryBodyRef, headers: String, wireSize: Int = ref.length): String? {
        if (wireSize <= WorkbenchTools.SMART_DECODE_BYTES || !RepeaterClient.hasSupportedContentEncoding(headers)) return null
        val prefix = readPrefix(ref, WorkbenchTools.MAX_TEXT)
        // History stores entity bytes after removing HTTP chunk framing.
        val entityHeaders = headers.lineSequence()
            .filterNot { it.substringBefore(':').equals("transfer-encoding", true) }
            .joinToString("\r\n")
        val decoded = RepeaterClient.captureLargePrefix(entityHeaders, prefix, wireSize)
        return decoded?.takeIf { it.textBody != null && it.decodedBodyBytes != null }?.prettyText
    }

    fun read(ref: HistoryBodyRef, maxBytes: Int = PlainHttpRequest.MAX_BODY): ByteArray = synchronized(lock) {
        require(ref.length >= 0 && ref.offset >= 0 && maxBytes in 0..PlainHttpRequest.MAX_BODY)
        val result = ByteArray(minOf(ref.length, maxBytes))
        var cursor = 0
        while (cursor < result.size) {
            val chunk = readChunk(ref, cursor, result.size - cursor)
            check(chunk.isNotEmpty()) { "History spool entry unavailable" }
            chunk.copyInto(result, cursor); cursor += chunk.size
        }
        result
    }

    fun clearAsync() = clearSegmentsLocked()
    fun clearNow() = clearSegmentsLocked()
    fun purgeFilesNow() = clearSegmentsLocked(deleteFiles = true)
    fun activate() = synchronized(lock) { if (purged) clearSegmentsLocked() }
    fun search(query: String, refs: List<HistoryBodyRef>): IntArray = synchronized(lock) {
        refs.indices.filter { index ->
            val ref = refs[index]
            if (ref.epoch != epoch || ref.length !in 0..HistoryBodySpool.MAX_CAPTURE ||
                ref.spans.any { span -> segmentGenerations[((span.spoolOffset / SEGMENT_BYTES) % 2).toInt()] != span.spoolOffset / SEGMENT_BYTES }) return@filter false
            val overlap = (query.length.toLong() * 4 + 4).coerceAtMost(ref.length.toLong()).toInt()
            var cursor = 0
            var tail = ByteArray(0)
            while (cursor < ref.length) {
                val chunk = readChunk(ref, cursor, WorkbenchTools.CHUNK_BYTES)
                if (chunk.isEmpty()) return@filter false
                val combined = ByteArray(tail.size + chunk.size)
                tail.copyInto(combined)
                chunk.copyInto(combined, tail.size)
                if (combined.toString(Charsets.UTF_8).contains(query, true) ||
                    combined.toString(Charsets.ISO_8859_1).contains(query, true)) return@filter true
                tail = if (overlap == 0) ByteArray(0) else combined.copyOfRange((combined.size - overlap).coerceAtLeast(0), combined.size)
                cursor += chunk.size
            }
            query.isEmpty()
        }.toIntArray()
    }
    fun close() { io.execute { synchronized(lock) { writer?.close(); writer = null; writerSlot = -1 } }; io.shutdown() }
}

/** Conservative retained heap estimate: UTF-16 strings, byte arrays and per-entry/map overhead.
 * This bounds the history owner, not sockets, temporary codec buffers or the process heap. */
internal fun ProxyExchange.retainedBytes(): Long = 1024L + responseBody.size +
    2L * (method.length.toLong() + target.length + time.length + request.length + responseHeaders.length +
        responseMime.length + protocol.length + streamLog.length)

/** Display counts independently of paging; matching is relevant only to search/filter results. */
internal fun formatHistoryCounter(shownCount: Int, retainedCount: Int, retainedBytes: Long,
                                  query: String = "", hasFilter: Boolean = false): String {
    val matching = if (query.isNotBlank() || hasFilter) "$shownCount / $retainedCount matching · " else ""
    return matching + "$retainedCount / 10,000 retained · " +
        String.format(Locale.ROOT, "%.1f / 48 MiB", retainedBytes / (1024.0 * 1024.0))
}

/** Oldest-first ring. Retained records are snapshots: live workers never mutate the store's values.
 * Published response arrays are owned, write-once capture buffers and are not copied on each update. */
internal class ExchangeHistory {
    companion object {
        const val MAX_EXCHANGES = 10_000
        const val MAX_BYTES = 48L * 1024 * 1024
    }
    private val entries = LinkedHashMap<Long, ProxyExchange>()
    @get:Synchronized var retainedBytes = 0L
        private set

    @Synchronized fun add(row: ProxyExchange) {
        val snapshot = row.copy()
        entries.remove(row.id)?.let { retainedBytes -= it.retainedBytes() }
        entries[row.id] = snapshot
        retainedBytes += snapshot.retainedBytes()
        trim()
    }

    @Synchronized fun update(row: ProxyExchange) {
        if (!entries.containsKey(row.id)) return // Clear/eviction must never resurrect an in-flight row.
        val snapshot = row.copy()
        retainedBytes += snapshot.retainedBytes() - entries.getValue(row.id).retainedBytes()
        entries[row.id] = snapshot // Replacing a value does not change insertion/eviction order.
        trim()
    }

    /** Remove only metadata; append-only body references belonging to other rows stay valid. */
    @Synchronized fun removeById(id: Long): Boolean {
        val removed = entries.remove(id) ?: return false
        retainedBytes = (retainedBytes - removed.retainedBytes()).coerceAtLeast(0L)
        return true
    }

    private fun trim() {
        val oldest = entries.entries.iterator()
        while ((entries.size > MAX_EXCHANGES || retainedBytes > MAX_BYTES) && oldest.hasNext()) {
            retainedBytes -= oldest.next().value.retainedBytes()
            oldest.remove()
        }
    }

    @Synchronized fun snapshot(): List<ProxyExchange> = entries.values.toList().asReversed()
    @Synchronized fun find(id: Long): ProxyExchange? = entries[id]
    @Synchronized fun clear() { entries.clear(); retainedBytes = 0 }
}

/** Versioned streaming Gson codec. No CA/key, browser storage, executable objects or network work.
 * Byte-oriented request/response fields use Base64, including NUL/non-UTF8 response bytes. */
internal object ProxySession {
    private const val MAX_WIRE = PlainHttpRequest.MAX_HEAD + PlainHttpRequest.MAX_BODY
    private const val MAX_TOKEN = ((MAX_WIRE + 2) / 3) * 4 + 1024
    private const val MAX_FILE = 96L * 1024 * 1024
    private val gson = com.google.gson.Gson()

    fun write(output: java.io.OutputStream, newestFirst: List<ProxyExchange>, materialize: (ProxyExchange) -> ProxyExchange = { it }) {
        gson.newJsonWriter(java.io.OutputStreamWriter(output, Charsets.UTF_8)).use { json ->
            json.beginObject().name("format").value("t4xsuite-session").name("version").value(1)
                .name("exchanges").beginArray()
            for (metadata in newestFirst.asReversed()) {
                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                val row = materialize(metadata)
                fun wire(value: String) = java.util.Base64.getEncoder().encodeToString(value.toByteArray(Charsets.ISO_8859_1))
                json.beginObject().name("method").value(row.method).name("target").value(row.target)
                    .name("isHttps").value(row.isHttps).name("status").value(row.status)
                    .name("elapsedMs").value(row.elapsedMs).name("time").value(row.time)
                    .name("state").value(row.state.name).name("requestBase64").value(wire(row.request))
                    .name("responseHeadersBase64").value(wire(row.responseHeaders))
                    .name("responseBodyBase64").value(java.util.Base64.getEncoder().encodeToString(row.responseBody.copyOfRange(0, minOf(row.responseBody.size, PlainHttpRequest.MAX_BODY))))
                    .name("responseMime").value(row.responseMime)
                    // Normalize the optional tail so any captured row stays inside the read bounds.
                    .name("protocol").value(row.protocol.take(32).ifEmpty { "HTTP/1.1" })
                    .name("streamLog").value(row.streamLog.take(MAX_SESSION_STREAM_LOG)).endObject()
            }
            json.endArray().endObject()
        }
    }

    fun read(input: java.io.InputStream): List<ProxyExchange> {
        // Limit bytes before UTF-8 decoding, then token length before Gson allocates a String.
        val bounded = object : java.io.FilterInputStream(input) {
            var bytes = 0L
            private fun count(n: Int) { if (n > 0) { bytes += n; require(bytes <= MAX_FILE) { "Session file exceeds 96 MiB" } } }
            override fun read(): Int = super.read().also { if (it >= 0) count(1) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = `in`.read(b, off, len).also { count(it) }
        }
        val utf8 = java.io.InputStreamReader(bounded, Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT))
        val tokens = object : java.io.FilterReader(utf8) {
            var quoted = false; var escaped = false; var length = 0
            override fun read(b: CharArray, off: Int, len: Int): Int {
                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                val n = super.read(b, off, len)
                for (i in off until off + maxOf(0, n)) {
                    val c = b[i]
                    if (quoted) {
                        require(++length <= MAX_TOKEN) { "Session field too large" }
                        if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') { quoted = false; length = 0 }
                    } else if (c == '"') { quoted = true; length = 0 }
                    else if (!c.isWhitespace() && c !in "{}[],:" ) { require(++length <= 64) { "Invalid session token" } }
                    else length = 0
                }
                return n
            }
        }
        return gson.newJsonReader(tokens).use { json ->
            json.strictness = com.google.gson.Strictness.STRICT
            fun name(expected: String) { require(json.nextName() == expected) { "Invalid session field; expected $expected" } }
            fun text(limit: Int): String = json.nextString().also { require(it.length <= limit) { "Session field too large" } }
            fun bytes(limit: Int): ByteArray {
                val value = text(((limit + 2) / 3) * 4)
                require(value.length % 4 == 0 && value.all { it.isLetterOrDigit() && it.code < 128 || it in "+/=" }) { "Invalid Base64" }
                return java.util.Base64.getDecoder().decode(value).also { require(it.size <= limit) { "Session payload too large" } }
            }
            val retained = ExchangeHistory()
            json.beginObject(); name("format"); require(text(32) == "t4xsuite-session") { "Not a T4xSuite session" }
            name("version"); require(json.nextInt() == 1) { "Unsupported session version" }
            name("exchanges"); json.beginArray()
            var count = 0L
            while (json.hasNext()) {
                require(++count <= ExchangeHistory.MAX_EXCHANGES) { "Too many session exchanges" }
                json.beginObject()
                name("method"); val method = text(PlainHttpRequest.MAX_HEAD)
                name("target"); val target = text(PlainHttpRequest.MAX_HEAD)
                name("isHttps"); val https = json.nextBoolean()
                name("status"); val status = json.nextInt().also { require(it in 0..999) }
                name("elapsedMs"); val elapsed = json.nextLong().also { require(it >= 0) }
                name("time"); val time = text(128)
                name("state"); val state = ExchangeState.valueOf(text(32))
                name("requestBase64"); val request = bytes(MAX_WIRE).toString(Charsets.ISO_8859_1)
                name("responseHeadersBase64"); val headers = bytes(PlainHttpRequest.MAX_HEAD + 1024).toString(Charsets.ISO_8859_1)
                name("responseBodyBase64"); val body = bytes(PlainHttpRequest.MAX_BODY)
                name("responseMime"); val mime = text(PlainHttpRequest.MAX_HEAD)
                // Optional v1 tail keeps sessions exported before protocol/stream logging readable.
                var protocol = "HTTP/1.1"
                var streamLog = ""
                if (json.peek() != com.google.gson.stream.JsonToken.END_OBJECT) {
                    name("protocol"); protocol = text(32).also { require(it.isNotEmpty()) { "Invalid protocol label" } }
                    if (json.peek() != com.google.gson.stream.JsonToken.END_OBJECT) {
                        name("streamLog"); streamLog = text(MAX_SESSION_STREAM_LOG + 32)
                    }
                }
                json.endObject()
                if (request.isNotEmpty()) {
                    require(method != "CONNECT") { "CONNECT captures must not contain decrypted requests" }
                    val parsed = PlainHttpRequest.parse(request.toByteArray(Charsets.ISO_8859_1), if (https) "https" else "http")
                    require(parsed != null && parsed.method == method && parsed.target == target) { "Invalid replay request" }
                }
                retained.add(ProxyExchange(count, method, target, https, time,
                    if (state == ExchangeState.PAUSED) ExchangeState.CAPTURED else state, status, request, headers, body, mime, elapsed,
                    protocol = protocol, streamLog = streamLog))
            }
            json.endArray(); json.endObject()
            require(json.peek() == com.google.gson.stream.JsonToken.END_DOCUMENT) { "Trailing session data" }
            retained.snapshot()
        }
    }
}

enum class InterceptPatternMode { SUBSTRING, WILDCARD, REGEX }
enum class InterceptScope { URL, HOST }

/** Android-free admission rules. Empty include lists mean any; exclusions always win. */
data class InterceptRuleConfig(
    val enabled: Boolean = false,
    val scope: InterceptScope = InterceptScope.URL,
    val patternMode: InterceptPatternMode = InterceptPatternMode.SUBSTRING,
    val includePatterns: List<String> = emptyList(),
    val excludePatterns: List<String> = emptyList(),
    val includeExtensions: List<String> = emptyList(),
    val excludeExtensions: List<String> = DEFAULT_STATIC_EXTENSIONS,
    val mimeTypes: List<String> = emptyList(),
    val methods: List<String> = emptyList(),
) {
    fun validate(): String? = runCatching {
        require(scope in InterceptScope.entries && patternMode in InterceptPatternMode.entries) { "Invalid scope or pattern mode." }
        val lists = listOf(includePatterns, excludePatterns, includeExtensions, excludeExtensions, mimeTypes, methods)
        require(lists.all { it.size <= 128 && it.all { value -> value.isNotBlank() && value.length <= 512 } }) { "Use at most 128 entries per filter, each up to 512 characters." }
        require(methods.all { it in listOf("GET", "POST", "PUT", "PATCH", "DELETE") }) { "Unsupported method filter." }
        if (patternMode == InterceptPatternMode.REGEX) (includePatterns + excludePatterns).forEach { java.util.regex.Pattern.compile(it, java.util.regex.Pattern.CASE_INSENSITIVE) }
    }.exceptionOrNull()?.let { it.message ?: "Invalid intercept rules" }

    /** Copy every list: runtime publication never retains a caller's mutable collection. */
    fun snapshot(): InterceptRuleConfig {
        require(validate() == null) { validate().orEmpty() }
        fun freeze(values: List<String>) = java.util.Collections.unmodifiableList(values.toList())
        return copy(includePatterns = freeze(includePatterns), excludePatterns = freeze(excludePatterns),
            includeExtensions = freeze(includeExtensions), excludeExtensions = freeze(excludeExtensions),
            mimeTypes = freeze(mimeTypes), methods = freeze(methods))
    }

    fun matches(method: String, url: String, contentType: String?, response: Boolean = false): Boolean {
        if (!enabled) return true
        return try { matchesEnabled(method, url, contentType, response) }
        catch (_: IllegalArgumentException) { false }
        catch (_: StackOverflowError) { false }
    }

    private fun matchesEnabled(method: String, url: String, contentType: String?, response: Boolean): Boolean {
        if (methods.isNotEmpty() && method.uppercase(java.util.Locale.ROOT) !in methods) return false
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        val value = if (scope == InterceptScope.HOST) uri?.host.orEmpty() else url
        val regexInput = RuleText(value)
        fun pattern(pattern: String, candidate: String): Boolean = when (patternMode) {
            InterceptPatternMode.SUBSTRING -> candidate.contains(pattern, ignoreCase = true)
            InterceptPatternMode.WILDCARD -> wildcard(pattern, candidate)
            InterceptPatternMode.REGEX -> java.util.regex.Pattern.compile(pattern, java.util.regex.Pattern.CASE_INSENSITIVE).matcher(regexInput).find()
        }
        if (includePatterns.isNotEmpty() && includePatterns.none { pattern(it, value) }) return false
        if (excludePatterns.any { pattern(it, value) }) return false
        val path = uri?.rawPath ?: url.substringBefore('?').substringBefore('#')
        val extension = path.substringAfterLast('/').substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        fun extensionMatches(values: List<String>) = values.any { it.trim().removePrefix(".").equals(extension, true) }
        if (includeExtensions.isNotEmpty() && !extensionMatches(includeExtensions)) return false
        if (extensionMatches(excludeExtensions)) return false
        if (mimeTypes.isNotEmpty()) {
            val mime = contentType?.substringBefore(';')?.trim().orEmpty()
            // Most requests have no Content-Type. They must still be eligible for interception.
            if (mime.isEmpty()) return !response
            if (mimeTypes.none { wildcard(it, mime) }) return false
        }
        return true
    }

    companion object {
        val DEFAULT_STATIC_EXTENSIONS: List<String> = java.util.Collections.unmodifiableList(listOf(
            "css", "js", "png", "jpg", "jpeg", "gif", "svg", "ico", "webp", "woff", "woff2", "ttf", "eot", "map"))

        private fun wildcard(pattern: String, value: String): Boolean {
            var p = 0; var v = 0; var star = -1; var retry = 0
            while (v < value.length) {
                when {
                    p < pattern.length && (pattern[p] == '?' || pattern[p].equals(value[v], ignoreCase = true)) -> { p++; v++ }
                    p < pattern.length && pattern[p] == '*' -> { star = p++; retry = v }
                    star >= 0 -> { p = star + 1; v = ++retry }
                    else -> return false
                }
            }
            while (p < pattern.length && pattern[p] == '*') p++
            return p == pattern.length
        }
    }

    private class RuleBudget { var remaining = 4_000_000; val deadline = System.nanoTime() + 100_000_000L }
    private class RuleText(private val text: String, private val start: Int = 0,
                           override val length: Int = text.length, private val budget: RuleBudget = RuleBudget()) : CharSequence {
        override fun get(index: Int): Char {
            require(--budget.remaining > 0 && !Thread.currentThread().isInterrupted && System.nanoTime() < budget.deadline) { "Intercept regex work limit" }
            return text[start + index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = RuleText(text, start + startIndex, endIndex - startIndex, budget)
        override fun toString() = text.substring(start, start + length)
    }
}

class InterceptedRequest(
    val exchange: ProxyExchange,
    initial: String,
    private val answer: CompletableFuture<Decision> = CompletableFuture(),
    val queueNumber: Int = 1,
    private val decisionLock: Any = Any(),
    private val onResolved: (InterceptedRequest) -> Unit = {},
) {
    /** Complete canonical request, independent of mutable/spooled History metadata. */
    val rawRequest: String = initial
    private val original get() = rawRequest
    private val completed = AtomicBoolean(false)

    val isPending: Boolean get() = !completed.get()

    fun continueOriginal(): Boolean = resolve(Decision.Forward(original))

    fun continueWith(edited: String): Boolean {
        if (completed.get() || !PlainHttpRequest.validEdited(edited, original)) return false
        return resolve(Decision.Forward(edited))
    }

    fun drop(): Boolean = resolve(Decision.Drop)

    /** Queue removal/reset and the decision become visible atomically with request admission. */
    private fun resolve(decision: Decision, cancelled: Boolean = false): Boolean = synchronized(decisionLock) {
        if (!completed.compareAndSet(false, true)) return false
        when {
            cancelled || decision == Decision.Timeout -> exchange.state = ExchangeState.FAILED
            decision == Decision.Drop -> exchange.state = ExchangeState.DROPPED
        }
        onResolved(this)
        answer.complete(decision)
    }

    fun await(): Decision = try {
        answer.get(120, TimeUnit.SECONDS)
    } catch (_: Exception) {
        resolve(Decision.Timeout)
        answer.join()
    }

    fun cancel() {
        resolve(Decision.Drop, cancelled = true)
    }
}

sealed interface Decision {
    data class Forward(val request: String) : Decision
    data object Drop : Decision
    data object Timeout : Decision
}

class InterceptedResponse(
    val exchange: ProxyExchange,
    initial: String,
    private val answer: CompletableFuture<ResponseDecision> = CompletableFuture(),
    private val decisionLock: Any = Any(),
    private val onResolved: (InterceptedResponse) -> Unit = {},
) {
    /** Complete canonical response, independent of mutable/spooled History metadata. */
    val rawResponse: String = initial
    private val original get() = rawResponse
    private val completed = AtomicBoolean(false)

    val isPending: Boolean get() = !completed.get()

    fun continueOriginal(): Boolean = resolve(ResponseDecision.Forward(original))

    fun continueWith(edited: String): Boolean {
        if (!ResponseEditor.validEdited(edited, original)) return false
        return resolve(ResponseDecision.Forward(edited))
    }

    fun drop(): Boolean = resolve(ResponseDecision.Drop)

    private fun resolve(decision: ResponseDecision, cancelled: Boolean = false): Boolean = synchronized(decisionLock) {
        if (!completed.compareAndSet(false, true)) return false
        when {
            cancelled || decision == ResponseDecision.Timeout -> exchange.state = ExchangeState.FAILED
            decision == ResponseDecision.Drop -> exchange.state = ExchangeState.DROPPED
        }
        onResolved(this)
        answer.complete(decision)
    }

    fun await(): ResponseDecision = try {
        answer.get(120, TimeUnit.SECONDS)
    } catch (_: Exception) {
        resolve(ResponseDecision.Timeout)
        answer.join()
    }

    fun cancel() {
        resolve(ResponseDecision.Drop, cancelled = true)
    }
}

sealed interface ResponseDecision {
    data class Forward(val response: String) : ResponseDecision
    data object Drop : ResponseDecision
    data object Timeout : ResponseDecision
}

private object ResponseEditor {
    fun validEdited(candidate: String, original: String): Boolean {
        val bytes = candidate.toByteArray(Charsets.ISO_8859_1)
        if (bytes.size > PlainHttpRequest.MAX_HEAD + PlainHttpRequest.MAX_BODY) return false
        val split = candidate.indexOf("\r\n\r\n")
        if (split !in 1..PlainHttpRequest.MAX_HEAD) return false
        val lines = candidate.substring(0, split).split("\r\n")
        if (lines.size > 101 || !Regex("HTTP/1\\.1 [1-5][0-9]{2}(?: [\\x20-\\x7E]*)?").matches(lines.firstOrNull().orEmpty())) return false
        val headers = lines.drop(1).map { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) return false
            val name = line.substring(0, colon)
            val value = line.substring(colon + 1).trim()
            if (!Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+").matches(name) || value.any { it.code < 0x20 && it != '\t' || it.code == 0x7f }) return false
            name.lowercase(Locale.ROOT) to value
        }
        if (headers.groupBy { it.first }.any { it.value.size > 1 && it.key in setOf("content-length", "transfer-encoding") }) return false
        if (headers.any { it.first == "transfer-encoding" }) return false
        val declared = headers.singleOrNull { it.first == "content-length" }?.second?.toLongOrNull()
        if (headers.any { it.first == "content-length" } && declared == null) return false
        val length = declared ?: 0L
        if (length !in 0..PlainHttpRequest.MAX_BODY || bytes.size != split + 4 + length.toInt()) return false
        return original.substringBefore("\r\n").startsWith("HTTP/")
    }
}

/**
 * Workbench request-line versions. Repeater/cURL may author `HTTP/2`, `HTTP/2.0`
 * or `HTTP/1.0`; the stored wire text is kept verbatim and [PlainHttpRequest.version]
 * normalizes it. Proxy/browser parsing stays HTTP/1.1-only.
 */
internal val WORKBENCH_REQUEST_VERSIONS = setOf("HTTP/1.1", "HTTP/1.0", "HTTP/2", "HTTP/2.0")

/** Normalized request-line version: HTTP/2 and HTTP/2.0 both mean the HTTP/2 semantics. */
internal fun normalizedRequestVersion(token: String): String? = when (token.uppercase(Locale.ROOT)) {
    "HTTP/1.1" -> "HTTP/1.1"
    "HTTP/1.0" -> "HTTP/1.0"
    "HTTP/2", "HTTP/2.0" -> "HTTP/2"
    else -> null
}

data class PlainHttpRequest(val method: String, val authority: String, val target: String, val raw: String,
                            val scheme: String = "http", val version: String = "HTTP/1.1") {
    companion object {
        const val MAX_HEAD = 32 * 1024
        const val MAX_BODY = 1024 * 1024
        internal val SINGLE_HEADERS = setOf("host", "content-length", "transfer-encoding", "expect", "upgrade", "proxy-authorization")
        private val TOKEN = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
        private val AUTHORITY = Regex("(?:[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:.]+])(?::[0-9]{1,5})?")

        fun parse(bytes: ByteArray, requiredScheme: String? = "http",
                  allowWorkbenchVersions: Boolean = false): PlainHttpRequest? {
            val raw = bytes.toString(Charsets.ISO_8859_1)
            if (raw.length > MAX_HEAD + MAX_BODY) return null
            val split = raw.indexOf("\r\n\r\n")
            if (split !in 1..MAX_HEAD) return null
            val head = raw.substring(0, split)
            val lines = head.split("\r\n")
            if (lines.size > 101 || lines.any { '\n' in it || '\r' in it || '\u0000' in it }) return null
            val line = lines.first().split(' ')
            if (line.size != 3 || !TOKEN.matches(line[0])) return null
            // Proxy/browser traffic must stay HTTP/1.1; only the workbench opts into HTTP/2/1.0 lines.
            val version = if (allowWorkbenchVersions) {
                if (line[2].uppercase(Locale.ROOT) !in WORKBENCH_REQUEST_VERSIONS) return null
                normalizedRequestVersion(line[2]) ?: return null
            } else {
                if (line[2] != "HTTP/1.1") return null
                "HTTP/1.1"
            }
            val url = try { java.net.URI(line[1]) } catch (_: Exception) { return null }
            if ((requiredScheme != null && !url.scheme.equals(requiredScheme, true)) ||
                (requiredScheme == null && url.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) ||
                url.rawUserInfo != null || url.host.isNullOrBlank() || url.rawFragment != null ||
                (url.port != -1 && url.port !in 1..65535)) return null
            val headers = lines.drop(1).map { text ->
                val index = text.indexOf(':')
                if (index !in 1..256 || text.startsWith(' ') || text.startsWith('\t')) return null
                val name = text.substring(0, index)
                val value = text.substring(index + 1)
                if (!TOKEN.matches(name) || value.any { (it.code < 0x20 && it != '\t') || it.code == 0x7f }) return null
                name.lowercase(Locale.ROOT) to value.trim()
            }
            if (headers.groupBy { it.first }.any { it.value.size > 1 && it.key in SINGLE_HEADERS }) return null
            if (headers.any { it.first in setOf("transfer-encoding", "expect", "proxy-authorization", "te", "trailer", "keep-alive") }) return null
            val upgrade = headers.singleOrNull { it.first == "upgrade" }?.second
            val connection = headers.filter { it.first in setOf("connection", "proxy-connection") }
                .flatMap { it.second.split(',') }.map { it.trim().lowercase(Locale.ROOT) }
            if (connection.any { it !in setOf("close", "keep-alive", "upgrade") }) return null
            if (upgrade != null && (!upgrade.equals("websocket", true) || "upgrade" !in connection || line[0] != "GET")) return null
            if (upgrade != null) {
                val key = headers.singleOrNull { it.first == "sec-websocket-key" }?.second ?: return null
                if (headers.singleOrNull { it.first == "sec-websocket-version" }?.second != "13" ||
                    runCatching { java.util.Base64.getDecoder().decode(key).size }.getOrNull() != 16 || "close" in connection) return null
            }
            if ("upgrade" in connection && upgrade == null) return null
            val lengths = headers.filter { it.first == "content-length" }.map { it.second }
            if (lengths.size > 1) return null
            if (lengths.any { it.isEmpty() || it.any { char -> char !in '0'..'9' } }) return null
            val length = lengths.firstOrNull()?.toLongOrNull() ?: if (lengths.isEmpty()) 0 else return null
            if (length !in 0..MAX_BODY.toLong() || bytes.size != split + 4 + length.toInt() || (upgrade != null && length != 0L)) return null
            val authority = url.rawAuthority ?: return null
            if (!AUTHORITY.matches(authority) || authority.contains('@')) return null
            val hostHeaders = headers.filter { it.first == "host" }
            if (hostHeaders.size != 1 || !hostHeaders.single().second.equals(authority, true)) return null
            return PlainHttpRequest(line[0].uppercase(Locale.ROOT), authority, line[1], raw,
                url.scheme.lowercase(Locale.ROOT), version)
        }

        fun validEdited(candidate: String, original: String): Boolean {
            if (candidate.toByteArray(Charsets.ISO_8859_1).size > MAX_HEAD + MAX_BODY) return false
            val candidateBytes = candidate.toByteArray(Charsets.ISO_8859_1)
            val before = parse(original.toByteArray(Charsets.ISO_8859_1), null) ?: return false
            val parsed = parse(candidateBytes, before.scheme) ?: return false
            if (parsed.method == "CONNECT") return false
            if (!parsed.authority.equals(before.authority, true)) return false
            return true
        }
    }
}
