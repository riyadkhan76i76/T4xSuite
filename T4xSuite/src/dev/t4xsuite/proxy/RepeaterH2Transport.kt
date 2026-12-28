package dev.t4xsuite.proxy

import dev.t4xsuite.core.H2Event
import dev.t4xsuite.core.H2Head
import dev.t4xsuite.core.H2Session
import dev.t4xsuite.core.NativeCore
import dev.t4xsuite.core.NativeProtocols
import java.io.EOFException
import java.io.IOException
import java.net.URI
import java.util.Locale
import javax.net.ssl.SSLSocket

/**
 * Direct HTTP/2 transport for Repeater. The verified TLS socket carries RFC 9113 frames from
 * the native Sans-I/O client session; response status/fields are re-rendered as `HTTP/2` text
 * for the existing editor, while every socket and session is released by its owning `use` block.
 */
internal object RepeaterH2Transport {
    /** Optional lifecycle callbacks so callers can record timing/byte metrics without changing framing. */
    interface ExchangeHooks {
        fun uploadStarted() = Unit
        fun uploadFinished() = Unit
        fun responseHeaders() = Unit
        fun responseData(bytes: Long) = Unit
        fun completed() = Unit
    }

    /** Offer `h2` only when the native framer is loaded; otherwise stay on HTTP/1.1 wire. */
    fun upstreamAlpn(version: String, h2FramerAvailable: Boolean = NativeCore.isAvailable.get()): Array<String> =
        if (version == "HTTP/2" && h2FramerAvailable) arrayOf("h2", "http/1.1") else arrayOf("http/1.1")

    /** Fields dropped when an `HTTP/2` draft falls back to HTTP/1.1 wire text. */
    fun wireDroppedFields(version: String): Set<String> =
        if (version == "HTTP/2")
            setOf("connection", "proxy-connection", "keep-alive", "transfer-encoding", "upgrade", "te", "trailer")
        else emptySet()

    /** Pump one request/response exchange through a negotiated `h2` connection. */
    fun exchange(tls: SSLSocket, request: PlainHttpRequest, path: String,
                 directory: java.io.File?, limit: Int, hooks: ExchangeHooks? = null): RepeaterBodySpool {
        val spool = RepeaterBodySpool(directory, limit)
        try {
            val session = H2Session.open(true) ?: throw IOException("HTTP/2 client session unavailable")
            session.use { h2 ->
                hooks?.uploadStarted()
                tls.getOutputStream().apply { write(h2.takeOutbound()); flush() }
                val authority = URI(request.target).rawAuthority ?: throw IOException("Missing HTTP/2 authority")
                val body = request.raw.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                val declared = request.raw.substringBefore("\r\n\r\n").split("\r\n").drop(1)
                    .map { it.substringBefore(':') to it.substringAfter(':').trim() }
                val fields = ArrayList<Pair<String, String>>()
                fields += "Host" to authority
                for ((name, value) in h2RequestFields(declared)) {
                    val lower = name.trim().lowercase(Locale.ROOT)
                    if (lower == "host" || lower == "content-length") continue
                    fields += name to value
                }
                if (body.isNotEmpty()) fields += "Content-Length" to body.size.toString()
                val head = H2Head(request.method, path, "https", null, null, fields, emptySet())
                val headers = NativeProtocols.h2Http1ToHeaders(head)
                    ?: throw IOException("Invalid HTTP/2 request headers")
                if (!h2.sendHeaders(1, headers, body.isEmpty())) throw IOException("HTTP/2 request headers rejected")
                if (body.isNotEmpty() && !h2.sendData(1, body, true)) throw IOException("HTTP/2 request body rejected")
                tls.getOutputStream().apply { write(h2.takeOutbound()); flush() }
                hooks?.uploadFinished()
                var responseHeadersSeen = false
                while (true) {
                    val buffer = ByteArray(16 * 1024)
                    val count = tls.getInputStream().read(buffer)
                    if (count < 0) throw EOFException("Upstream HTTP/2 closed before the response ended.")
                    val events = h2.feed(buffer.copyOf(count)) ?: throw IOException("Upstream HTTP/2 protocol error")
                    for (event in events) when (event) {
                        is H2Event.Headers -> {
                            if (!event.response) continue
                            val responseHead = NativeProtocols.h2HeadersToHttp1(event.headers)
                                ?: throw IOException("Invalid upstream HTTP/2 response headers")
                            if (!responseHeadersSeen) { responseHeadersSeen = true; hooks?.responseHeaders() }
                            val status = responseHead.status ?: throw IOException("Missing upstream status")
                            val kept = h2ResponseFields(status, request.method, responseHead.headers, null)
                            val text = "HTTP/2 $status" +
                                kept.joinToString("") { "\r\n${it.first}: ${it.second}" } + "\r\n\r\n"
                            spool.headers += text
                            // The spool holds editor wire text, so the synthetic HTTP/2 head is written too.
                            val headBytes = text.toByteArray(Charsets.ISO_8859_1)
                            val keep = minOf(headBytes.size.toLong(), limit - spool.size().toLong()).toInt()
                            if (keep > 0) spool.write(headBytes, 0, keep)
                            if (keep < headBytes.size) spool.truncated = true
                        }
                        is H2Event.Data -> {
                            if (!event.response) continue
                            h2.consumeWindow(1, event.flowLength)
                            val keep = minOf(event.payload.size.toLong(), limit - spool.size().toLong()).toInt()
                            if (keep > 0) spool.write(event.payload, 0, keep)
                            if (keep < event.payload.size) spool.truncated = true
                            if (keep > 0) hooks?.responseData(keep.toLong())
                        }
                        is H2Event.End -> if (event.response) {
                            hooks?.completed()
                            return spool.apply { finish() }
                        }
                        is H2Event.Trailers -> spool.trailers += event.headers.joinToString("") {
                            "${it.nameText}: ${it.valueText}\r\n"
                        }
                        is H2Event.Reset -> throw IOException("Upstream HTTP/2 stream reset")
                        is H2Event.Goaway -> throw IOException("Upstream HTTP/2 connection closed")
                        is H2Event.Failure -> throw IOException("Upstream HTTP/2 error ${event.code}: ${event.message}")
                        is H2Event.Discarded, is H2Event.PushPromise -> Unit
                    }
                    val out = h2.takeOutbound()
                    if (out.isNotEmpty()) tls.getOutputStream().apply { write(out); flush() }
                }
            }
        } catch (error: Throwable) {
            spool.close(); throw error
        }
    }
}
