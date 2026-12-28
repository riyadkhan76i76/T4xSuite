package dev.t4xsuite.tests

import dev.t4xsuite.core.NativeProtocols
import dev.t4xsuite.core.WsDirection
import dev.t4xsuite.core.WsEvent
import dev.t4xsuite.core.WsSession
import dev.t4xsuite.proxy.ExchangeState
import dev.t4xsuite.proxy.InterceptedRequest
import dev.t4xsuite.proxy.LocalProxy
import dev.t4xsuite.proxy.WS_DEFLATE_MAX_FRAME_BYTES
import dev.t4xsuite.proxy.WS_DEFLATE_MAX_MESSAGE_BYTES
import dev.t4xsuite.proxy.WsDeflateCodec
import dev.t4xsuite.proxy.WsDeflateConfig
import dev.t4xsuite.proxy.parseWsDeflateConfig
import dev.t4xsuite.proxy.wsFrameLogLine
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater

private fun deflatePayload(deflater: Deflater, bytes: ByteArray): ByteArray {
    deflater.setInput(bytes)
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(256)
    while (true) {
        val count = deflater.deflate(buffer, 0, buffer.size, Deflater.SYNC_FLUSH)
        if (count <= 0) break
        out.write(buffer, 0, count)
    }
    val raw = out.toByteArray()
    check(raw.size >= 4) { "missing sync flush tail: ${raw.size}" }
    check(raw[raw.size - 4] == 0.toByte() && raw[raw.size - 3] == 0.toByte() &&
        raw[raw.size - 2] == (-1).toByte() && raw[raw.size - 1] == (-1).toByte())
    return raw.copyOfRange(0, raw.size - 4)
}

private fun deflateOnce(bytes: ByteArray): ByteArray {
    val deflater = Deflater(6, true)
    return try { deflatePayload(deflater, bytes) } finally { deflater.end() }
}

private fun wsFrameLogFrame(opcode: Int, payload: ByteArray, fin: Boolean = true, rsv1: Boolean = false) =
    WsEvent.Frame(fin, rsv1, opcode, false, payload)

private fun readWsHeader(socket: Socket): String {
    val out = ByteArrayOutputStream()
    var tail = 0
    while (out.size() < 64 * 1024) {
        val next = socket.getInputStream().read()
        check(next >= 0) { "Incomplete WebSocket header" }
        out.write(next)
        tail = (tail shl 8) or next
        if (tail == 0x0d0a0d0a) return out.toString(Charsets.ISO_8859_1.name())
    }
    error("WebSocket header too large")
}

private fun readWsBytes(socket: Socket, size: Int): ByteArray {
    val bytes = ByteArray(size)
    var offset = 0
    while (offset < size) {
        val count = socket.getInputStream().read(bytes, offset, size - offset)
        check(count > 0) { "Incomplete WebSocket bytes" }
        offset += count
    }
    return bytes
}

fun runWebSocketDeflateTests(test: (String, () -> Unit) -> Unit) {
    test("RFC 7692 negotiation parses response headers only and validates parameters") {
        check(parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\n\r\n") ==
            WsDeflateConfig.DISABLED)
        val enabled = parseWsDeflateConfig(
            "HTTP/1.1 101 Switching Protocols\r\n" +
                "sec-websocket-extensions: x-test; note=\"a,b;c\", PerMessage-Deflate\r\n\r\n")
        check(enabled.enabled && !enabled.clientNoContextTakeover && !enabled.serverNoContextTakeover)
        check(enabled.clientMaxWindowBits == 15 && enabled.serverMaxWindowBits == 15)

        val negotiated = parseWsDeflateConfig(
            "HTTP/1.1 200 OK\r\n" +
                "SEC-WEBSOCKET-EXTENSIONS: other; value=\"quoted\"\r\n" +
                "Sec-WebSocket-Extensions: permessage-deflate; client_no_context_takeover; " +
                "server_no_context_takeover; server_max_window_bits=\"12\"; client_max_window_bits=8\r\n\r\n")
        check(negotiated == WsDeflateConfig(true, true, true, 8, 12)) { "$negotiated" }

        val request = "GET /socket HTTP/1.1\r\nHost: example.test\r\n" +
            "Sec-WebSocket-Extensions: permessage-deflate\r\n\r\n"
        check(!parseWsDeflateConfig(request).enabled)
        check(!parseWsDeflateConfig("HTTP/1.1 403 Forbidden\r\nSec-WebSocket-Extensions: permessage-deflate\r\n\r\n").enabled)

        val validBoundaries = parseWsDeflateConfig(
            "HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Extensions: permessage-deflate; " +
                "server_max_window_bits=8; client_max_window_bits=15\r\n\r\n")
        check(validBoundaries.enabled && validBoundaries.serverMaxWindowBits == 8 && validBoundaries.clientMaxWindowBits == 15)
        val invalid = listOf(
            "permessage-deflate; server_max_window_bits=7",
            "permessage-deflate; server_max_window_bits=16",
            "permessage-deflate; client_max_window_bits=",
            "permessage-deflate; client_max_window_bits=\"10",
            "permessage-deflate; server_max_window_bits",
            "permessage-deflate; server_no_context_takeover=1",
            "permessage-deflate; client_no_context_takeover=\"\"",
            "permessage-deflate; unknown_flag",
            "permessage-deflate; server_max_window_bits=12; server_max_window_bits=12",
            "permessage-deflate; server_max_window_bits=\"x\"",
            "not-permessage-deflate; server_max_window_bits=12"
        )
        for (value in invalid) {
            val parsed = parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\n" +
                "Sec-WebSocket-Extensions: $value\r\n\r\n")
            check(!parsed.enabled) { value }
        }
    }

    test("RFC 7692 codec decodes context-takeover messages and resets only for no-context directions") {
        val config = parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\n" +
            "Sec-WebSocket-Extensions: permessage-deflate\r\n\r\n")
        check(config.enabled)
        val deflater = Deflater(6, true)
        val codec = WsDeflateCodec(WsDirection.SERVER_TO_CLIENT, config)
        try {
            val firstText = "hello hello hello"
            val first = deflatePayload(deflater, firstText.toByteArray())
            val firstLine = codec.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(1, first, rsv1 = true))
            check("[SERVER -> CLIENT] TEXT ${first.size} B compressed [deflate ${first.size} B -> ${firstText.length} B] \"$firstText\"" ==
                firstLine) { firstLine }

            val secondText = "hello hello hello again"
            val second = deflatePayload(deflater, secondText.toByteArray())
            val secondLine = codec.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(1, second, rsv1 = true))
            check("compressed [deflate ${second.size} B -> ${secondText.length} B] \"$secondText\"" in secondLine) { secondLine }
            check("context lost" !in secondLine)
        } finally {
            codec.close()
            deflater.end()
        }

        val noContext = parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\n" +
            "Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover\r\n\r\n")
        val reset = WsDeflateCodec(WsDirection.SERVER_TO_CLIENT, noContext)
        try {
            val bad = reset.logLine("SERVER -> CLIENT", wsFrameLogFrame(1, byteArrayOf(0x07), rsv1 = true))
            check("[deflate error]" in bad) { bad }
            val recovered = reset.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(1, deflateOnce("recovered".toByteArray()), rsv1 = true))
            check("-> 9 B] \"recovered\"" in recovered) { recovered }
            check("context lost" !in recovered)
        } finally {
            reset.close()
        }
    }

    test("RFC 7692 codec handles fragmentation, interleaved control frames and empty messages") {
        val config = parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\n" +
            "Sec-WebSocket-Extensions: permessage-deflate\r\n\r\n")
        val text = "fragmented hello world"
        val compressed = deflateOnce(text.toByteArray())
        val cut1 = maxOf(1, compressed.size / 3)
        val cut2 = maxOf(cut1 + 1, compressed.size * 2 / 3)
        val codec = WsDeflateCodec(WsDirection.CLIENT_TO_SERVER, config)
        try {
            val first = codec.logLine("CLIENT -> SERVER",
                wsFrameLogFrame(1, compressed.copyOfRange(0, minOf(cut1, compressed.size)), fin = false, rsv1 = true))
            check("TEXT" in first && "(fragmented)" in first && "compressed [deflate" in first &&
                "so far" in first && "deflate error" !in first) { first }
            val ping = codec.logLine("CLIENT -> SERVER", wsFrameLogFrame(9, byteArrayOf(0x70)))
            check(ping == "[CLIENT -> SERVER] PING 1 B 70") { ping }
            val second = codec.logLine("CLIENT -> SERVER",
                wsFrameLogFrame(0, compressed.copyOfRange(minOf(cut1, compressed.size), minOf(cut2, compressed.size)),
                    fin = false, rsv1 = false))
            check("CONTINUATION" in second && "(fragmented)" in second && "compressed [deflate" in second &&
                "so far" in second) { second }
            val pong = codec.logLine("CLIENT -> SERVER", wsFrameLogFrame(10, byteArrayOf(1, 2)))
            check(pong == "[CLIENT -> SERVER] PONG 2 B 01 02") { pong }
            val last = codec.logLine("CLIENT -> SERVER",
                wsFrameLogFrame(0, compressed.copyOfRange(minOf(cut2, compressed.size), compressed.size),
                    fin = true, rsv1 = false))
            check("CONTINUATION" in last && "compressed [deflate ${compressed.size} B -> ${text.length} B] \"$text\"" in last &&
                "deflate error" !in last) { last }

            val empty = codec.logLine("CLIENT -> SERVER",
                wsFrameLogFrame(1, byteArrayOf(0), fin = true, rsv1 = true))
            check("[CLIENT -> SERVER] TEXT 1 B compressed [deflate 1 B -> 0 B] \"\"" == empty) { empty }
        } finally {
            codec.close()
        }
    }

    test("WebSocket previews are strict UTF-8, bounded and escape controls") {
        val bangla = "আ".repeat(200)
        val banglaFrame = wsFrameLogFrame(1, bangla.toByteArray())
        val banglaLine = wsFrameLogLine("SERVER -> CLIENT", banglaFrame)
        check("invalid UTF-8" !in banglaLine && banglaLine.startsWith("[SERVER -> CLIENT] TEXT 600 B \"") &&
            "…\"" in banglaLine && 'আ' in banglaLine) { banglaLine }
        val emoji = "🙂".repeat(140)
        val emojiLine = wsFrameLogLine("SERVER -> CLIENT", wsFrameLogFrame(1, emoji.toByteArray()))
        check("invalid UTF-8" !in emojiLine && "…\"" in emojiLine && "🙂" in emojiLine) { emojiLine }

        check(wsFrameLogLine("X", wsFrameLogFrame(1, byteArrayOf(0xC3.toByte(), 0x28))) ==
            "[X] TEXT 2 B [invalid UTF-8; hex] c3 28")
        val controls = "\r\n\t\u0001\u007f\u0085"
        check(wsFrameLogLine("X", wsFrameLogFrame(1, controls.toByteArray())) ==
            "[X] TEXT 7 B \"\\r\\n\\t\\x01\\x7f\\x85\"")
        val binary = ByteArray(80) { 7 }
        val binaryLine = wsFrameLogLine("X", wsFrameLogFrame(2, binary))
        check(binaryLine.startsWith("[X] BINARY 80 B 07 07") && binaryLine.endsWith("…") && binaryLine.length < 240)

        val config = WsDeflateConfig.DISABLED
        val codec = WsDeflateCodec(WsDirection.SERVER_TO_CLIENT, config)
        try {
            val binaryDecoded = ByteArray(80) { it.toByte() }
            val line = codec.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(2, deflateOnce(binaryDecoded), rsv1 = true))
            check(!line.contains("compressed [deflate")) { line }
            val negotiated = WsDeflateCodec(WsDirection.SERVER_TO_CLIENT,
                parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Extensions: permessage-deflate\r\n\r\n"))
            try {
                val decodedLine = negotiated.logLine("SERVER -> CLIENT",
                    wsFrameLogFrame(2, deflateOnce(binaryDecoded), rsv1 = true))
                check("BINARY" in decodedLine && "-> 80 B] 00 01 02" in decodedLine &&
                    decodedLine.endsWith("…")) { decodedLine }
            } finally { negotiated.close() }
        } finally {
            codec.close()
        }
    }

    test("RFC 7692 codec failures are bounded, mark takeover desync and keep a clean close") {
        val takeover = WsDeflateCodec(WsDirection.SERVER_TO_CLIENT,
            parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Extensions: permessage-deflate\r\n\r\n"))
        try {
            val bad = takeover.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(1, byteArrayOf(0x07), rsv1 = true))
            check("[deflate error]" in bad) { bad }
            val lost = takeover.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(1, deflateOnce("after error".toByteArray()), rsv1 = true))
            check("[deflate context lost]" in lost && "after error" !in lost) { lost }
        } finally { takeover.close() }

        val noContext = WsDeflateCodec(WsDirection.SERVER_TO_CLIENT,
            parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover\r\n\r\n"))
        try {
            val bad = noContext.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(1, byteArrayOf(0x07), fin = false, rsv1 = true))
            check("[deflate error]" in bad) { bad }
            val continuation = noContext.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(0, byteArrayOf(0), fin = true))
            check("[deflate error]" in continuation) { continuation }
            val recovered = noContext.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(1, deflateOnce("recovered".toByteArray()), rsv1 = true))
            check("-> 9 B] \"recovered\"" in recovered && "context lost" !in recovered) { recovered }
        } finally { noContext.close() }

        val capped = WsDeflateCodec(WsDirection.SERVER_TO_CLIENT,
            parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Extensions: permessage-deflate\r\n\r\n"))
        try {
            val oversized = ByteArray(WS_DEFLATE_MAX_MESSAGE_BYTES + 1) { 65 }
            val line = capped.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(1, deflateOnce(oversized), rsv1 = true))
            check("[deflate error]" in line && "exceeds 1 MiB" in line && line.length < 240) { line }
        } finally { capped.close() }

        val frameLimited = WsDeflateCodec(WsDirection.SERVER_TO_CLIENT,
            parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Extensions: permessage-deflate\r\n\r\n"))
        try {
            val line = frameLimited.logLine("SERVER -> CLIENT",
                wsFrameLogFrame(1, ByteArray(WS_DEFLATE_MAX_FRAME_BYTES + 1), rsv1 = true))
            check("[deflate error]" in line && "exceeds 4 MiB" in line) { line }
        } finally { frameLimited.close() }

        val concurrent = WsDeflateCodec(WsDirection.SERVER_TO_CLIENT,
            parseWsDeflateConfig("HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Extensions: permessage-deflate\r\n\r\n"))
        val compressed = deflateOnce("threaded".toByteArray())
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                repeat(500) { concurrent.logLine("SERVER -> CLIENT", wsFrameLogFrame(1, compressed, rsv1 = true)) }
            } catch (error: Throwable) { failure.set(error) }
        }
        worker.start()
        concurrent.close()
        concurrent.close()
        worker.join(5000)
        check(!worker.isAlive && failure.get() == null) { "${failure.get()}" }
        val afterClose = concurrent.logLine("SERVER -> CLIENT", wsFrameLogFrame(1, compressed, rsv1 = true))
        check("compressed [deflate" !in afterClose && "[deflate error]" !in afterClose) { afterClose }
    }

    test("plain WebSocket 101 display-decompresses without touching wire frames or extension headers") {
        val clientText = "hello from client"
        val serverText = "hello from server"
        val clientCompressed = deflateOnce(clientText.toByteArray())
        val serverCompressed = deflateOnce(serverText.toByteArray())
        val corruptCompressed = byteArrayOf(0x07)
        val afterCompressed = deflateOnce("after desync".toByteArray())
        val serverWire = NativeProtocols.wsEncodeFrame(1, true, true, serverCompressed, client = false)!!
        val corruptWire = NativeProtocols.wsEncodeFrame(1, true, true, corruptCompressed, client = false)!!
        val afterWire = NativeProtocols.wsEncodeFrame(1, true, true, afterCompressed, client = false)!!
        val clientWire = NativeProtocols.wsEncodeFrame(1, true, true, clientCompressed, client = true)!!
        ServerSocket(0).use { server ->
            val executor = Executors.newSingleThreadExecutor()
            val failure = AtomicReference<Throwable?>()
            val proxy = LocalProxy(object : LocalProxy.Listener {
                override fun changed() = Unit
                override fun waiting(request: InterceptedRequest) { request.continueOriginal() }
            })
            try {
                val origin = executor.submit {
                    try {
                        server.accept().use { peer ->
                            peer.soTimeout = 8000
                            val head = readWsHeader(peer)
                            check("Sec-WebSocket-Extensions: permessage-deflate" in head) { head }
                            peer.getOutputStream().apply {
                                write(("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                                    "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n" +
                                    "Sec-WebSocket-Extensions: permessage-deflate\r\n\r\n").toByteArray())
                                write(serverWire)
                                write(corruptWire)
                                write(afterWire)
                                flush()
                            }
                            WsSession.open(WsDirection.CLIENT_TO_SERVER)!!.use { session ->
                                val received = readWsBytes(peer, clientWire.size)
                                val decoded = session.feed(received) ?: error("origin decode failed")
                                val frame = decoded.filterIsInstance<WsEvent.Frame>().single()
                                check(frame.rsv1 && frame.opcode == 1 && frame.payload.contentEquals(clientCompressed)) {
                                    "$decoded"
                                }
                            }
                            dev.t4xsuite.contracts.proxyhistory.waitUntil {
                                val log = proxy.history().singleOrNull()?.streamLog.orEmpty()
                                "hello from server" in log && "hello from client" in log &&
                                    "[deflate error]" in log && "[deflate context lost]" in log
                            }
                        }
                    } catch (error: Throwable) { failure.set(error) }
                }
                proxy.start()
                Socket("127.0.0.1", proxy.port).use { client ->
                    client.soTimeout = 8000
                    val authority = "127.0.0.1:${server.localPort}"
                    client.getOutputStream().apply {
                        write(("GET http://$authority/socket HTTP/1.1\r\nHost: $authority\r\n" +
                            "Connection: Upgrade\r\nUpgrade: websocket\r\n" +
                            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                            "Sec-WebSocket-Version: 13\r\n" +
                            "Sec-WebSocket-Extensions: permessage-deflate\r\n\r\n").toByteArray())
                        flush()
                    }
                    val response = readWsHeader(client)
                    check(response.startsWith("HTTP/1.1 101 Switching Protocols\r\n")) { response }
                    check("Sec-WebSocket-Extensions: permessage-deflate\r\n" in response) { response }
                    check(readWsBytes(client, serverWire.size).contentEquals(serverWire)) { "wire frame changed" }
                    check(readWsBytes(client, corruptWire.size).contentEquals(corruptWire)) { "corrupt wire changed" }
                    check(readWsBytes(client, afterWire.size).contentEquals(afterWire)) { "post-error wire changed" }
                    client.getOutputStream().apply { write(clientWire); flush() }
                    check(client.getInputStream().read() == -1)
                }
                origin.get(8, TimeUnit.SECONDS)
                failure.get()?.let { throw AssertionError("origin fixture failed", it) }
                val row = proxy.history().single { it.method == "GET" }
                check(row.protocol == "WebSocket" && row.status == 101 && row.state == ExchangeState.FORWARDED)
                check(row.responseHeaders.startsWith("HTTP/1.1 101 Switching Protocols\r\n"))
                check("Sec-WebSocket-Extensions: permessage-deflate" in row.responseHeaders)
                val log = row.streamLog
                check("[SERVER -> CLIENT] TEXT ${serverCompressed.size} B compressed [deflate ${serverCompressed.size} B -> ${serverText.length} B] \"$serverText\"" in log) { log }
                check("[CLIENT -> SERVER] TEXT ${clientCompressed.size} B compressed [deflate ${clientCompressed.size} B -> ${clientText.length} B] \"$clientText\"" in log) { log }
                check("[SERVER -> CLIENT] TEXT 1 B compressed [deflate error] invalid deflate stream" in log) { log }
                check("[SERVER -> CLIENT] TEXT ${afterCompressed.size} B compressed [deflate context lost]" in log) { log }
            } finally {
                proxy.stop()
                executor.shutdownNow()
                server.close()
            }
        }
    }
}
