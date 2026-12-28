package dev.t4xsuite.contracts.historyresponse

import dev.t4xsuite.proxy.*
import java.io.ByteArrayOutputStream
import java.util.zip.*
import dev.t4xsuite.tests.ResponseCompressionFixtures
import dev.t4xsuite.core.NativeCore

// @production HistoryResponseTests_1

fun runTests() {
    val json = "{\"ok\":true,\"items\":[1,2]}"
    val request = "GET http://example.test/ HTTP/1.1\r\nHost: example.test\r\n\r\n"
    fun row(body: ByteArray, extra: String = "", type: String = "application/json") = ProxyExchange(
        1, "GET", "http://example.test/", false, "now", ExchangeState.FORWARDED,
        request = request, responseHeaders = "HTTP/1.1 200 OK\r\nContent-Type: $type\r\n" +
            "Set-Cookie: secret-cookie\r\nset-cookie:\tsecond=value; HttpOnly\r\n" +
            "WWW-Authenticate: secret-auth\r\n$extra\r\n",
        responseBody = body)
    fun checkPretty(row: ProxyExchange) {
        val headers = row.responseHeaders
        val bytes = row.responseBody.copyOf()
        val result = historyExchangeDetails(row, false)
        check(result.contains("\n  \"ok\": true")) { result }
        check(result.startsWith(headers.substringBefore("\r\n\r\n").replace("\r\n", "\n") + "\n\n")) { result }
        check("[hidden]" !in result)
        check(row.request == request && row.responseHeaders == headers && row.responseBody.contentEquals(bytes))
    }
    checkPretty(row(json.toByteArray()))
    val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(json.toByteArray()) } }.toByteArray()
    checkPretty(row(gzip, "Content-Encoding: gzip\r\n"))
    // LocalProxy stores entity bytes, not chunk framing, even with this original header.
    checkPretty(row(gzip, "Content-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n"))
    val deflate = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(json.toByteArray()) } }.toByteArray()
    checkPretty(row(deflate, "Content-Encoding: deflate\r\n"))
    for (fixture in ResponseCompressionFixtures.all) {
        val encoding = "Content-Encoding: ${fixture.encoding.uppercase()}; ignored=yes\r\n"
        checkPretty(row(fixture.json, encoding))
        check(historyExchangeDetails(row(fixture.html, encoding, "text/html"), false).contains(ResponseCompressionFixtures.HTML))
        for (bad in listOf(fixture.json.copyOf(8), fixture.bomb)) {
            val shown = historyExchangeDetails(row(bad, encoding), false)
            check("hex view" in shown && "over decoded limit" in shown)
        }
        val available = NativeCore.isAvailable.getAndSet(false)
        try { check("hex view" in historyExchangeDetails(row(fixture.json, encoding), false)) }
        finally { NativeCore.isAvailable.set(available) }
        val large = historyExchangeDetails(row(ByteArray(WorkbenchTools.SMART_DECODE_BYTES + 1), encoding), false)
        check(large.startsWith("HTTP/1.1 200 OK") && "Large payload" !in large && "Showing bytes" !in large)
    }
    val binary = historyExchangeDetails(row(byteArrayOf(0, 1, 2), type = "application/octet-stream"), false)
    check(binary.contains("hex view") && binary.contains("00 01 02")) { binary }
    val invalid = historyExchangeDetails(row(byteArrayOf(31, -117, 0), "Content-Encoding: gzip\r\n"), false)
    check(invalid.contains("unsupported, incomplete or over decoded limit") && invalid.contains("hex view"))
    val bomb = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use {
        it.write(ByteArray(RepeaterClient.MAX_RESPONSE + 1) { 65 })
    } }.toByteArray()
    val bounded = historyExchangeDetails(row(bomb, "Content-Encoding: gzip\r\n"), false)
    check(bounded.contains("over decoded limit") && bounded.length < RepeaterClient.MAX_DISPLAY)
    val noBody = row(ByteArray(0))
    check(historyExchangeDetails(noBody, false).contains("[No body]"))
    check(historyExchangeDetails(noBody, true).contains(request.substringBefore("\r\n")))
    val authRequest = request.substringBefore("\r\n\r\n") + "\r\n" +
        "Authorization: Bearer secret-token\r\naUtHoRiZaTiOn:\tBasic second-token\r\n" +
        "Cookie: sid=secret-cookie; theme=dark\r\nProxy-Authorization: Basic proxy-secret\r\n" +
        "X-Api-Key: custom-secret\r\n\r\n"
    val authRow = noBody.copy(request = authRequest)
    check(historyExchangeDetails(authRow, true) == authRequest.replace("\r\n", "\n") + "[No body]")
    check(authRow.request == authRequest)
    // An inspected HTTP/2 exchange shows the negotiated request line while the stored wire stays HTTP/1.1.
    val h2Wire = "GET http://example.test/a?q=1 HTTP/1.1\r\nHost: example.test\r\n\r\n"
    val h2Row = row(json.toByteArray()).copy(request = h2Wire, protocol = "HTTP/2")
    val h2Request = historyExchangeDetails(h2Row, true)
    check(h2Request.startsWith("GET http://example.test/a?q=1 HTTP/2\n")) { h2Request }
    check(h2Request.substringAfter('\n') == h2Wire.substringAfter("\r\n").replace("\r\n", "\n") + "[No body]") { h2Request }
    check(h2Row.request == h2Wire) { "display must not mutate the stored request" }
    // The response side and the badge label are unchanged by the request-line projection.
    check(historyExchangeDetails(h2Row, false).startsWith("HTTP/1.1 200 OK"))
    // HTTP/1.1, SSE, gRPC and WebSocket rows keep their captured request line verbatim.
    for (label in listOf("HTTP/1.1", "SSE", "gRPC", "WebSocket")) {
        val other = h2Row.copy(protocol = label)
        check(historyExchangeDetails(other, true).startsWith("GET http://example.test/a?q=1 HTTP/1.1\n")) { label }
    }
    // A stored HTTP/1.0 line or a malformed head is never rewritten.
    check(historyExchangeDetails(h2Row.copy(request = "GET /a HTTP/1.0\r\nHost: example.test\r\n\r\n"), true)
        .startsWith("GET /a HTTP/1.0\n"))
    check(historyExchangeDetails(h2Row.copy(request = "garbage"), true) == "garbage\n\n[No body]")
    // No first-line CRLF means nothing is rewritten.
    check(historyExchangeDetails(h2Row.copy(request = "GET http://example.test/a HTTP/2"), true)
        == "GET http://example.test/a HTTP/2\n\n[No body]")
    // The projected line still parses as a Repeater draft and normalizes to HTTP/1.1 wire.
    val draft = historyExchangeDetails(h2Row, true).substringBefore("\n\n").replace("\n", "\r\n") + "\r\n\r\n"
    check(draft.startsWith("GET http://example.test/a?q=1 HTTP/2\r\n"))
    val parsed = checkNotNull(PlainHttpRequest.parse(draft.toByteArray(Charsets.ISO_8859_1), null,
        allowWorkbenchVersions = true))
    check(parsed.version == "HTTP/2" && parsed.authority == "example.test")
    check(RepeaterClient.upstreamAlpn(parsed.version).contentEquals(arrayOf("h2", "http/1.1")))
    // WebSocket handshakes stay visible above the live frame log for both 101 and RFC 8441 200.
    val ws101Headers = "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
        "Sec-WebSocket-Extensions: permessage-deflate\r\n\r\n"
    val ws101Row = ProxyExchange(2, "GET", "http://example.test/socket", false, "now", ExchangeState.FORWARDED,
        request = request, responseHeaders = ws101Headers, responseBody = ByteArray(0),
        protocol = "WebSocket", streamLog = "[SERVER -> CLIENT] TEXT 7 B compressed [deflate 7 B -> 5 B] \"hello\"\n")
    val ws101Details = historyExchangeDetails(ws101Row, false)
    check(ws101Details.startsWith(ws101Headers.removeSuffix("\r\n\r\n").replace("\r\n", "\n") + "\n\n[No body]\n\nLive WebSocket log\n\n")) { ws101Details }
    check(ws101Details.split("HTTP/1.1 101 Switching Protocols").size == 2) { "duplicated handshake status" }
    check(ws101Details.indexOf("Sec-WebSocket-Extensions: permessage-deflate") < ws101Details.indexOf("Live WebSocket log")) { ws101Details }
    val ws200Headers = "HTTP/1.1 200\r\nSec-WebSocket-Protocol: chat\r\n" +
        "Sec-WebSocket-Extensions: permessage-deflate\r\n\r\n"
    val ws200Row = ws101Row.copy(status = 200, responseHeaders = ws200Headers)
    val ws200Details = historyExchangeDetails(ws200Row, false)
    check(ws200Details.startsWith(ws200Headers.removeSuffix("\r\n\r\n").replace("\r\n", "\n") + "\n\n[No body]\n\nLive WebSocket log\n\n")) { ws200Details }
    check(ws200Details.split("HTTP/1.1 200").size == 2) { "duplicated extended CONNECT status" }
    check(ws200Details.indexOf("Sec-WebSocket-Extensions: permessage-deflate") < ws200Details.indexOf("Live WebSocket log")) { ws200Details }
    println("PASS History formatter: JSON, gzip/deflate/br/zstd, HTML, corrupt/bomb/native-unavailable fallback, chunk bypass, unmasked headers, HTTP/2 request line and WebSocket handshake headers")
}
