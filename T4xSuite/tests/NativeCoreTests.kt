package dev.t4xsuite.tests

import dev.t4xsuite.core.NativeCore
import dev.t4xsuite.core.NativeProtocols
import dev.t4xsuite.core.GrpcFrame
import dev.t4xsuite.core.H2Event
import dev.t4xsuite.core.H2Session
import dev.t4xsuite.core.GrpcSession
import dev.t4xsuite.core.ProtocolHeader
import dev.t4xsuite.core.ProtoEdit
import dev.t4xsuite.core.ProtoMessage
import dev.t4xsuite.core.ProtoValue
import dev.t4xsuite.core.SseItem
import dev.t4xsuite.core.SseSession
import dev.t4xsuite.core.WsDirection
import dev.t4xsuite.core.WsEvent
import dev.t4xsuite.core.WsOpcode
import dev.t4xsuite.core.WsSession
import dev.t4xsuite.hub.HubEngine
import dev.t4xsuite.proxy.*
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/** Fixed libbrotli/libzstd reference vectors; tests need no encoder or extra JVM dependency. */
internal object ResponseCompressionFixtures {
    const val JSON = "{\"ok\":true}"
    const val HTML = "<html><p>safe</p></html>"
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    data class Fixture(val encoding: String, val json: ByteArray, val html: ByteArray, val bomb: ByteArray)
    val all = listOf(
        Fixture("br", hex("0b05807b226f6b223a747275657d03"),
            hex("1b170000043c64b9d85317c836390821f82495aa5512068dbbb918a5"),
            hex("5b00000840022f1e0b44f7fe00")),
        Fixture("zstd", hex("28b52ffd04585900007b226f6b223a747275657d6abe13c7"),
            hex("28b52ffd0458c100003c68746d6c3e3c703e736166653c2f703e3c2f68746d6c3e0d66ce8d"),
            // Unknown-size streaming RLE frame: 524,289 copies of 'x'.
            hex("28b52ffd0058020010780200107802001078020010780b000078"))
    )
}

/** Fixed vectors in the Linux cdylib. No test JNI methods are packaged on Android. */
private object CodecFixtures {
    private external fun nativeRun(vector: Int, chunk: Int): ByteArray?

    fun verify() {
        val expected = listOf(
            "/fixture 204".toByteArray(),
            "café".toByteArray() + byteArrayOf(3, 0xe8.toByte()) + "done".toByteArray(),
            "data: café\n\ndata: tail\n\n".toByteArray(),
            byteArrayOf(11, 16, 42, 12, 24, 0x96.toByte(), 1, 34, 2, 111, 107, 42, 1, -1)
        )
        check(nativeRun(0, 0) == null && nativeRun(1, Int.MAX_VALUE) == null)
        for ((vector, bytes) in expected.withIndex()) {
            check(nativeRun(4, 1) == null) { "JNI unwind sentinel missing" }
            for (chunk in listOf(1, 3, 4096)) {
                check(bytes.contentEquals(nativeRun(vector, chunk))) { "Codec fixture $vector, chunk $chunk" }
            }
        }
        println("PASS native codec fixtures and JNI unwind recovery")
    }
}

/** Production session facade round trips through the real cdylib on the host. */
private object ProtocolSessions {
    private fun h2Events(session: H2Session, bytes: ByteArray): List<H2Event> =
        session.feed(bytes) ?: error("HTTP/2 feed failed")

    fun verify() {
        H2Session.open(true)!!.use { client ->
            H2Session.open(false)!!.use { server ->
                check(client.sendHeaders(1, listOf(
                    ProtocolHeader.of(":method", "GET"),
                    ProtocolHeader.of(":scheme", "https"),
                    ProtocolHeader.of(":path", "/phase2"),
                    ProtocolHeader.of(":authority", "example.invalid"),
                    ProtocolHeader.of("x-label", "café", 2)
                ), endStream = false))
                check(client.sendData(1, "hi".toByteArray(), endStream = true))
                val request = h2Events(server, client.takeOutbound())
                val headers = request.filterIsInstance<H2Event.Headers>().single()
                check(!headers.response && headers.streamId == 1)
                check(headers.headers.first { it.nameText == "x-label" }.indexing == 2)
                check(request.filterIsInstance<H2Event.Data>().single().payload.contentEquals("hi".toByteArray()))
                check(request.any { it is H2Event.End && it.streamId == 1 })

                check(server.sendHeaders(1, listOf(ProtocolHeader.of(":status", "200")), endStream = false))
                check(server.sendData(1, "ok".toByteArray(), endStream = true))
                val response = h2Events(client, server.takeOutbound())
                check(response.filterIsInstance<H2Event.Headers>().single().response)
                check(response.filterIsInstance<H2Event.Data>().single().payload.contentEquals("ok".toByteArray()))
                check(response.any { it is H2Event.End && it.streamId == 1 })
                client.consumeWindow(1, 2)
                check(client.pendingBytes() >= 0)
                check(client.streamState(1) in 0..6)
            }
        }
        H2Session.open(true)!!.use { session ->
            check(session.peerMaxConcurrentStreams() == null)
            fun settingsFrame(value: Int): ByteArray =
                byteArrayOf(0, 0, 6, 4, 0, 0, 0, 0, 0, 0, 3,
                    (value ushr 24).toByte(), (value ushr 16).toByte(),
                    (value ushr 8).toByte(), value.toByte())
            check(session.feed(settingsFrame(7)) != null)
            check(session.peerMaxConcurrentStreams() == 7)
            check(session.feed(settingsFrame(0)) != null)
            check(session.peerMaxConcurrentStreams() == 0)
            check(session.feed(settingsFrame(-1)) != null)
            check(session.peerMaxConcurrentStreams() == Int.MAX_VALUE)
        }
        val plain = ProtocolHeader.of(":status", "204")
        check(NativeProtocols.h2HeadersToHttp1(listOf(plain))?.status == 204)
        val requestHead = dev.t4xsuite.core.H2Head(
            "GET", "/phase2", "https", null, null,
            listOf("Host" to "example.invalid"), emptySet()
        )
        check(NativeProtocols.h2Http1ToHeaders(requestHead)?.isNotEmpty() == true)

        val key = "dGhlIHNhbXBsZSBub25jZQ=="
        check(NativeProtocols.wsAcceptKey(key) == "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")
        check(NativeProtocols.wsVerifyAcceptKey(key, "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="))
        val wire = NativeProtocols.wsEncodeFragmented(WsOpcode.TEXT, "café".toByteArray(), 2)!! +
            NativeProtocols.wsEncodeCloseFrame(1000, "done")!!
        WsSession.open(WsDirection.SERVER_TO_CLIENT)!!.use { session ->
            val events = ArrayList<WsEvent>()
            var offset = 0
            while (offset < wire.size) {
                val step = minOf(3, wire.size - offset)
                events += session.feed(wire.copyOfRange(offset, offset + step)) ?: error("WS feed failed")
                offset += step
            }
            check(events.filterIsInstance<WsEvent.Message>().single().payload.contentEquals("café".toByteArray()))
            check(events.any { it is WsEvent.Frame && it.opcode == WsOpcode.CLOSE })
            val stats = session.stats()!!
            check(stats.framesDecoded == 4L && stats.messagesDecoded == 1L && stats.closeReceived)
            check(session.isClosed)
        }

        SseSession.open(true)!!.use { session ->
            val first = session.feed("data: one\n\n".toByteArray())!!
            check((first.single() as SseItem.Event).data == "one")
            check(session.feed("data: tail".toByteArray())!!.isEmpty())
            val tail = session.flush()!!
            check((tail.single() as SseItem.Event).data == "tail")
            val stats = session.stats()!!
            check(stats.eventsEmitted == 2L && stats.hadUnterminatedTail)
            val encoded = NativeProtocols.sseEncode(listOf(SseItem.Event(null, null, "x", null)))!!
            check(encoded.contentEquals("data: x\n\n".toByteArray()))
        }

        GrpcSession.open("application/grpc")!!.use { session ->
            val frames = session.feed(byteArrayOf(0, 0, 0, 0, 2, 8, 42))!!
            val message = frames.filterIsInstance<GrpcFrame.Message>().single()
            check(!message.compressed)
            val decoded = NativeProtocols.protoDecode(message.payload)!!
            check(decoded.fields.single().let { it.number == 1 && (it.value as ProtoValue.Varint).value == 42L })
            val edited = NativeProtocols.protoEdit(message.payload, listOf(
                ProtoEdit.SetVarint(1, 150),
                ProtoEdit.SetString(2, "ok"),
                ProtoEdit.Remove(3)
            ))!!
            check(NativeProtocols.protoDecode(edited)!!.fields.map { it.number } == listOf(1, 2))
            check(session.finish()!!.isEmpty())
            check(session.stats()!!.messagesDecoded == 1L)
        }
        check(NativeProtocols.grpcMode("application/grpc-web-text+proto") == "grpc-web-text")
        check(NativeProtocols.grpcMode("text/plain") == null)
        val status = NativeProtocols.grpcStatus(listOf("grpc-status" to "0", "grpc-message" to "ok"))!!
        check(status.code == 0 && status.name == "OK" && status.message == "ok")
        val encodedMessage = NativeProtocols.grpcEncodeMessage("café x")!!
        check(NativeProtocols.grpcDecodeMessage(encodedMessage) == "café x")
        println("PASS native HTTP/2, WebSocket, SSE, gRPC and Protobuf sessions")
    }
}

/** Concurrency and abrupt-EOF regressions for the process-wide native session registry. */
private object ProtocolStress {
    fun verify() {
        // ALPN itself is advisory: only a literal h2 selects HTTP/2.
        for ((input, expected) in listOf(
            null to "http/1.1", "" to "http/1.1", "http/1.1" to "http/1.1",
            "h2" to "h2", "H2" to "h2", "spdy/3" to "http/1.1"
        )) {
            check(selectedHttpProtocol(input) == expected) { "ALPN '$input' selected ${selectedHttpProtocol(input)}" }
        }
        println("PASS ALPN null/empty/unknown values fall back to HTTP/1.1")

        val workers = 8
        val iterations = 600
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val threads = (0 until workers).map { worker ->
            Thread({
                try {
                    start.await()
                    for (index in 0 until iterations) {
                        when ((worker + index) % 4) {
                            0 -> H2Session.open(index % 2 == 0).let { session ->
                                checkNotNull(session) { "HTTP/2 session leaked or cap reached at $index" }
                                runCatching { session.feed(byteArrayOf(0x50, 0x52, 0x49, 0x20)) }
                                session.close(); session.close()
                                check(!session.isValid && session.feed(byteArrayOf(0)) == null)
                            }
                            1 -> WsSession.open(
                                if (index % 2 == 0) WsDirection.CLIENT_TO_SERVER else WsDirection.SERVER_TO_CLIENT
                            ).let { session ->
                                checkNotNull(session) { "WebSocket session leaked or cap reached at $index" }
                                runCatching { session.feed(byteArrayOf(0x81.toByte())) }
                                session.close(); session.close()
                                check(!session.isValid && session.feed(byteArrayOf(0)) == null)
                            }
                            2 -> SseSession.open(index % 2 == 0).let { session ->
                                checkNotNull(session) { "SSE session leaked or cap reached at $index" }
                                runCatching { session.feed("data: partial".toByteArray()) }
                                session.close(); session.close()
                                check(!session.isValid && session.feed(byteArrayOf(0)) == null)
                            }
                            else -> GrpcSession.open("application/grpc").let { session ->
                                checkNotNull(session) { "gRPC session leaked or cap reached at $index" }
                                runCatching { session.feed(byteArrayOf(0, 0, 0, 0, 5, 8)) }
                                session.close(); session.close()
                                check(!session.isValid && session.feed(byteArrayOf(0)) == null)
                            }
                        }
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                }
            }, "protocol-stress-$worker").apply { isDaemon = true; start() }
        }
        start.countDown()
        threads.forEach { it.join(30_000); check(!it.isAlive) { "Protocol stress worker stuck" } }
        failure.get()?.let { throw AssertionError("Concurrent protocol session stress failed", it) }
        println("PASS concurrent HTTP/2/WebSocket/SSE/gRPC sessions survive abrupt EOF and double close")
    }
}

fun runNativeCoreTests() {
    check(NativeCore.isAvailable.get()) { "JVM tests must load the real Rust library" }
    CodecFixtures.verify()
    ProtocolSessions.verify()
    ProtocolStress.verify()
    for (fixture in ResponseCompressionFixtures.all) {
        val decode = if (fixture.encoding == "br") NativeCore::decompressBrotli else NativeCore::decompressZstd
        check(decode(fixture.json, ResponseCompressionFixtures.JSON.length)!!.decodeToString() == ResponseCompressionFixtures.JSON)
        check(decode(fixture.html, 64)!!.decodeToString() == ResponseCompressionFixtures.HTML)
        for (end in 0 until fixture.json.size) check(decode(fixture.json.copyOf(end), 64) == null)
        check(decode(byteArrayOf(1, 2, 3), 64) == null)
        check(decode(fixture.json, 4) == null && decode(fixture.json, 0) == null && decode(fixture.json, -1) == null)
        check(decode(fixture.bomb, 512 * 1024) == null)
        check(decode(fixture.bomb, 512 * 1024 + 1)!!.size == 512 * 1024 + 1)
        val prefixDecode = if (fixture.encoding == "br") NativeCore::decompressBrotliPrefix else NativeCore::decompressZstdPrefix
        check(prefixDecode(fixture.bomb + ByteArray(256 * 1024) { 65 }, 256 * 1024)?.size == 256 * 1024)
        check(prefixDecode(byteArrayOf(1, 2, 3), 256 * 1024) == null)
        check(decode(ByteArray(2 * 1024 * 1024 + 1), 64) == null)
        // Exercise actual JNI null input and verify no exception remains pending.
        val method = NativeCore::class.java.getDeclaredMethod(
            if (fixture.encoding == "br") "nativeDecompressBrotli" else "nativeDecompressZstd",
            ByteArray::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
        check(method.invoke(NativeCore, null, 64) == null)
        check(decode(fixture.json, 64) != null)
    }
    val file = File.createTempFile("native-spool-", ".bin", File("build"))
    try {
        file.writeBytes("xxHELLOyy--hello--absent".toByteArray())
        val offsets = longArrayOf(2, 11, 18, -1, Long.MAX_VALUE)
        val lengths = intArrayOf(5, 5, 6, 2, 3)
        check(NativeCore.searchSpool(file.path, "HeLlO", offsets, lengths).contentEquals(intArrayOf(0, 1)))
        check(NativeCore.searchSpool(file.path, "", offsets, lengths).contentEquals(intArrayOf(0, 1, 2)))
        check(NativeCore.searchSpool(file.path, "hello", offsets, intArrayOf(5)).contentEquals(intArrayOf(0)))
        check(NativeCore.searchSpool(file.path, "hello", longArrayOf(0), intArrayOf(2 * 1024 * 1024 + 1)).isEmpty())
        RandomAccessFile(file, "rw").use { it.setLength(4) }
        check(NativeCore.searchSpool(file.path, "he", offsets, lengths).isEmpty())
        file.delete()
        check(NativeCore.searchSpool(file.path, "", offsets, lengths).isEmpty())
        // Bounded buffers and batching at both realistic ring sizes. Warm the native matcher first.
        file.writeBytes("some response NeEdLe bytes".toByteArray())
        for (count in listOf(72, 10000)) {
            val starts = LongArray(count)
            val sizes = IntArray(count) { file.length().toInt() }
            val start = System.nanoTime()
            check(NativeCore.searchSpool(file.path, "needle", starts, sizes).size == count)
            val ms = (System.nanoTime() - start) / 1_000_000
            check(ms < 2000) { "Spool batch unexpectedly slow: ${ms}ms" }
            println("PASS native spool $count spans: ${ms}ms (host only)")
        }
        val available = NativeCore.isAvailable.getAndSet(false)
        try {
            check(NativeCore.searchSpool(file.path, "NEEDLE", longArrayOf(0), intArrayOf(file.length().toInt())).contentEquals(intArrayOf(0)))
            file.writeBytes("cafÉ".toByteArray(Charsets.ISO_8859_1))
            check(NativeCore.searchSpool(file.path, "café", longArrayOf(0), intArrayOf(4)).contentEquals(intArrayOf(0)))
        } finally { NativeCore.isAvailable.set(available) }
        // Race pread with truncation: an incomplete span must never match its prefix.
        repeat(20) {
            file.writeBytes(ByteArray(65536) { 'a'.code.toByte() })
            val truncate = Thread { RandomAccessFile(file, "rw").use { it.setLength(0) } }.apply { start() }
            NativeCore.searchSpool(file.path, "missing", LongArray(64), IntArray(64) { 65536 }).also { check(it.isEmpty()) }
            truncate.join()
        }
    } finally { file.delete() }

    val spoolDirectory = java.nio.file.Files.createTempDirectory(File("build").toPath(), "native-spool-store-").toFile()
    val spool = HistoryBodySpool(spoolDirectory)
    try {
        val first = spool.append("first body".toByteArray()).get()
        val second = spool.append("NeEdLe response".toByteArray()).get()
        check(spool.search("needle", listOf(first, second)).contentEquals(intArrayOf(1)))
        check(spool.read(first).decodeToString() == "first body")
    } finally {
        spool.close()
        File(spoolDirectory, "bodies.bin").delete()
        spoolDirectory.delete()
    }

    val flag = BooleanArray(1)
    fun parse(text: String, max: Int = 100): List<String>? =
        NativeCore.parseCrtDomains(text.toByteArray(), "EXAMPLE.COM.", max, flag)?.toList()
    val keys = listOf("name_value", "common_name", "dns_names", "dns_name", "subdomains", "domains", "domain", "subdomain", "host", "name", "sub", "fqdn", "hostname", "value")
    val json = keys.mapIndexed { i, key -> "\"$key\":\"*.h$i.EXAMPLE.com.\\nshared.example.com\"" }.joinToString(",", "{", "}")
    check(parse(json) == ((0..13).map { "h$it.example.com" } + "shared.example.com").sorted())
    check(!flag[0])
    check(parse("[\"a.example.com\",\"*.A.example.com.\",\"foreign.test\",\"badexample.com\",\"-bad.example.com\"]") == listOf("a.example.com"))
    check(parse("{\"sub\":\"b.example.com\"}\n{\"fqdn\":\"a.example.com\"}") == listOf("a.example.com", "b.example.com"))
    check(parse("*.B.example.com.\r\na.example.com\nA.example.com") == listOf("a.example.com", "b.example.com"))
    check(parse("[\"foreign.test\",\"a.example.com\",\"b.example.com\"]", 1) == listOf("a.example.com") && flag[0])
    check(parse("[]") == emptyList<String>() && !flag[0])
    for (bad in listOf("[{", "[\"unterminated", "{\"name_value\":\"x\\q\"}", "[]garbage", "[1,]", "{\"x\":}")) check(parse(bad) == null) { bad }
    check(parse("[{\"sub\":\"a.example.com", 1) == null)
    check(NativeCore.parseCrtDomains(byteArrayOf(91, 34, -1, 34, 93), "example.com", 10, flag) == null)
    check(parse("[]", 0) == null)
    // Caller-visible strict diagnostic and valid empty results remain distinct.
    check(HubEngine.parseCrtNameResponse("[]".byteInputStream(), apexDomain = "example.com").isEmpty())
    check(runCatching { HubEngine.parseCrtNameResponse("[{".byteInputStream()) }.exceptionOrNull()?.message == "Malformed CRT JSON")

    fun replace(bytes: ByteArray, pattern: String, replacement: String, regex: Boolean = false, limit: Int = 10000) =
        NativeCore.matchReplaceAll(bytes, pattern, replacement, isRegex = regex, maxOutputBytes = limit)
    val high = ByteArray(128) { (it + 128).toByte() }
    check(replace(high + "token".toByteArray() + high, "token", "é")!!.contentEquals(high + byteArrayOf(-23) + high))
    check(replace(byteArrayOf(-128, -1), "[\\x80-\\xFF]", "X", true)!!.contentEquals("XX".toByteArray()))
    check(replace("aa".toByteArray(), "a", "\$1/\$0")!!.toString(Charsets.ISO_8859_1) == "\$1/\$0\$1/\$0")
    check(replace("ab".toByteArray(), "(a)", "\$1", true) == null)
    check(replace("ab".toByteArray(), "a(?=b)", "x", true) == null)
    check(replace("aa".toByteArray(), "(a)\\1", "x", true) == null)
    check(replace("aaa".toByteArray(), "a*", "X", true) == null)
    check(replace("aa".toByteArray(), "a", "xxx", limit = 5) == null)
    check(replace("aa".toByteArray(), "a", "xxx", limit = 6)!!.size == 6)
    check(replace(byteArrayOf(), "", "", limit = 0)!!.isEmpty())
    check(NativeCore.matchReplaceAll("AbA".toByteArray(), "a", "x", true, false, 3)!!.decodeToString() == "xbx")
    // Any accepted native regex must agree with Java on byte-oriented editor text.
    var accepted = 0
    for (pattern in listOf("a+", "a*", "a*?", "a++a", "a?+a", "a{1,2}+a", "(a|aa)", "[[:alpha:]]", "a$", ".", "\\w+", "\\s", "\\v", "\\b")) {
        for (text in listOf("", "aaa", "aba", "a\n", "a\r", "a\u0085", "éa", "alpha:")) {
            val actual = replace(text.toByteArray(Charsets.ISO_8859_1), pattern, "X", true) ?: continue
            val expected = java.util.regex.Pattern.compile(pattern).matcher(text).replaceAll("X").toByteArray(Charsets.ISO_8859_1)
            check(actual.contentEquals(expected)) { "Native/Java mismatch: $pattern / ${text.toByteArray(Charsets.ISO_8859_1).contentToString()}" }
            accepted++
        }
    }
    check(accepted > 30)
    val original = PlainHttpRequest.parse("POST http://example.com/ HTTP/1.1\r\nHost: example.com\r\nContent-Length: 2\r\n\r\nab".toByteArray(), null)!!
    fun rule(match: String, replacement: String, regex: Boolean = false) = MatchReplaceRule(enabled = true, type = MatchReplaceType.REQUEST_BODY, match = match, replace = replacement, isRegex = regex)
    check(MatchReplaceEngine.applyRequestRules(original, listOf(rule("a(?=b)", "x", true))).raw.endsWith("xb"))
    check(MatchReplaceEngine.applyRequestRules(original, listOf(rule("(a)", "\$1\$1", true))).raw.endsWith("aab"))
    check(MatchReplaceEngine.applyRequestRules(original, listOf(rule("a*", "X", true))).raw.endsWith("XXbX"))
    val large = original.copy(raw = original.raw.substringBefore("\r\n\r\n") + "\r\n\r\n" + "a".repeat(PlainHttpRequest.MAX_BODY))
    check(MatchReplaceEngine.applyRequestRules(large, listOf(rule("a", "aa"))) == large)
    val available = NativeCore.isAvailable.getAndSet(false)
    try {
        for (fixture in ResponseCompressionFixtures.all) {
            check(NativeCore.decompressBrotli(fixture.json, 64) == null)
            check(NativeCore.decompressZstd(fixture.json, 64) == null)
        }
        check(NativeCore.matchReplaceAll(byteArrayOf(1), ".", "x", isRegex = true, maxOutputBytes = 2) == null)
        check(HubEngine.parseCrtNameResponse("[\"a.example.com\"]".byteInputStream()) == listOf("a.example.com"))
        check(MatchReplaceEngine.applyRequestRules(original, listOf(rule("a", "x"))).raw.endsWith("xb"))
    } finally { NativeCore.isAvailable.set(available) }
    println("PASS native JNI spool / CRT / Latin-1 regex and Kotlin fallback contracts")
}
