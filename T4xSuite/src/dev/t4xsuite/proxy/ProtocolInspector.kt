package dev.t4xsuite.proxy

import dev.t4xsuite.core.GrpcFrame
import dev.t4xsuite.core.GrpcSession
import dev.t4xsuite.core.NativeCore
import dev.t4xsuite.core.NativeProtocols
import dev.t4xsuite.core.ProtoMessage
import dev.t4xsuite.core.ProtoValue
import dev.t4xsuite.core.SseItem
import dev.t4xsuite.core.SseSession
import java.util.Locale

/**
 * Bounded protocol-aware rendering for already captured response bodies.
 *
 * Sessions are created and closed on the caller's worker. Decoding failures
 * fall back to the ordinary text/hex view instead of failing the exchange.
 */
object ProtocolInspector {
    private const val MAX_DETAIL = 128 * 1024
    private const val MAX_ITEMS = 4096
    private const val CHUNK = 4096
    private const val MAX_GRPC_MESSAGES = 64

    data class Result(val summary: String, val detail: String?)

    fun inspect(contentType: String, body: ByteArray): Result? {
        if (!NativeCore.isAvailable.get() || body.isEmpty()) return null
        val media = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return when {
            media == "text/event-stream" -> inspectSse(body)
            media.startsWith("application/grpc") -> inspectGrpc(contentType, media, body)
            else -> null
        }
    }

    private fun inspectSse(body: ByteArray): Result? {
        val session = SseSession.open(true) ?: return null
        return try {
            val items = ArrayList<SseItem>()
            var failure: String? = null
            var offset = 0
            while (offset < body.size && items.size < MAX_ITEMS) {
                if (Thread.currentThread().isInterrupted) return null
                val count = minOf(CHUNK, body.size - offset)
                val batch = session.feed(body.copyOfRange(offset, offset + count)) ?: break
                offset += count
                for (item in batch) {
                    if (item is SseItem.Failure) {
                        failure = "SSE decode stopped: ${item.message}"
                        break
                    }
                    items += item
                }
                if (failure != null) break
            }
            if (failure == null && offset >= body.size && items.size < MAX_ITEMS) {
                session.flush()?.forEach {
                    if (it is SseItem.Failure) failure = "SSE decode stopped: ${it.message}" else items += it
                }
            }
            val events = items.count { it is SseItem.Event }
            val comments = items.count { it is SseItem.Comment }
            val detail = renderSse(items, failure)
            Result(
                "SSE: $events event${if (events == 1) "" else "s"}, $comments comment${if (comments == 1) "" else "s"}" +
                    (failure?.let { " (${it})" } ?: ""),
                detail
            )
        } catch (_: RuntimeException) {
            null
        } finally {
            session.close()
        }
    }

    private fun renderSse(items: List<SseItem>, failure: String?): String {
        val out = StringBuilder()
        for (item in items) {
            if (out.length >= MAX_DETAIL) { out.append("\n[SSE detail truncated]\n"); break }
            when (item) {
                is SseItem.Comment -> out.append(": ").append(item.text).append('\n')
                is SseItem.Event -> {
                    item.id?.let { out.append("id: ").append(it).append('\n') }
                    item.eventType?.let { out.append("event: ").append(it).append('\n') }
                    item.retryMs?.let { out.append("retry: ").append(it).append('\n') }
                    for (line in item.data.split('\n')) out.append("data: ").append(line).append('\n')
                    out.append('\n')
                }
                is SseItem.Failure -> Unit
            }
        }
        failure?.let { out.append(it).append('\n') }
        return out.toString()
    }

    private fun inspectGrpc(contentType: String, media: String, body: ByteArray): Result? {
        val session = GrpcSession.open(contentType) ?: return null
        return try {
            val frames = ArrayList<GrpcFrame>()
            var failure: String? = null
            var offset = 0
            while (offset < body.size && frames.size < MAX_ITEMS) {
                if (Thread.currentThread().isInterrupted) return null
                val count = minOf(CHUNK, body.size - offset)
                val batch = session.feed(body.copyOfRange(offset, offset + count)) ?: break
                offset += count
                for (frame in batch) {
                    if (frame is GrpcFrame.Failure) {
                        failure = frame.message
                        break
                    }
                    frames += frame
                }
                if (failure != null) break
            }
            if (failure == null && offset >= body.size) {
                session.finish()?.forEach {
                    if (it is GrpcFrame.Failure) failure = it.message else frames += it
                }
            }
            val messages = frames.filterIsInstance<GrpcFrame.Message>()
            val trailers = frames.filterIsInstance<GrpcFrame.Trailers>().lastOrNull()?.headers.orEmpty()
            val status = if (trailers.isEmpty()) null else NativeProtocols.grpcStatus(trailers)
            val summary = buildString {
                append("gRPC: ").append(messages.size).append(" message").append(if (messages.size == 1) "" else "s")
                if (trailers.isNotEmpty()) append(", trailers")
                status?.let { append(", status ").append(it.code).append(' ').append(it.name) }
                failure?.let { append(" (").append(it).append(')') }
            }
            Result(summary, renderGrpc(media, messages, trailers, failure))
        } catch (_: RuntimeException) {
            null
        } finally {
            session.close()
        }
    }

    private fun renderGrpc(
        media: String,
        messages: List<GrpcFrame.Message>,
        trailers: List<Pair<String, String>>,
        failure: String?
    ): String {
        val out = StringBuilder()
        val json = media.contains("+json") || media.endsWith("-json")
        for ((index, message) in messages.withIndex()) {
            if (out.length >= MAX_DETAIL) { out.append("\n[gRPC detail truncated]\n"); break }
            if (index >= MAX_GRPC_MESSAGES) { out.append("[Remaining messages omitted]\n"); break }
            out.append("Message ").append(index + 1)
            if (message.compressed) out.append(" (compressed payload)")
            out.append(": ").append(message.payload.size).append(" bytes\n")
            val decoded = if (json) null else NativeProtocols.protoDecode(message.payload)
            when {
                decoded != null -> renderProto(out, decoded, 0)
                json -> out.append(runCatching { message.payload.toString(Charsets.UTF_8) }.getOrDefault("")).append('\n')
                else -> out.append(hex(message.payload)).append('\n')
            }
            out.append('\n')
        }
        if (trailers.isNotEmpty()) {
            out.append("[Trailers]\n")
            for ((name, value) in trailers) out.append(name).append(": ").append(value).append('\n')
        }
        failure?.let { out.append("\n").append(it).append('\n') }
        return out.toString()
    }

    private fun renderProto(out: StringBuilder, message: ProtoMessage, depth: Int) {
        if (depth > 16 || out.length >= MAX_DETAIL) return
        for (field in message.fields.take(512)) {
            val indent = "  ".repeat(depth)
            out.append(indent).append(field.number).append(": ")
            when (val value = field.value) {
                is ProtoValue.Varint -> out.append(value.value).append(" (varint)\n")
                is ProtoValue.Fixed64 -> out.append(value.value).append(" (fixed64)\n")
                is ProtoValue.Fixed32 -> out.append(value.value).append(" (fixed32)\n")
                is ProtoValue.Text -> out.append('"').append(escape(value.value)).append("\"\n")
                is ProtoValue.Bytes -> out.append(hex(value.value)).append('\n')
                is ProtoValue.Embedded -> {
                    out.append("{\n")
                    renderProto(out, value.message, depth + 1)
                    out.append(indent).append("}\n")
                }
                is ProtoValue.Group -> {
                    out.append("group {\n")
                    renderProto(out, value.message, depth + 1)
                    out.append(indent).append("}\n")
                }
            }
        }
    }

    private fun escape(value: String): String = buildString {
        for (char in value.take(MAX_DETAIL)) {
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code in 32..126 || char.code >= 160) append(char) else append("\\u").append(char.code.toString(16).padStart(4, '0'))
            }
        }
    }

    private fun hex(bytes: ByteArray): String {
        val text = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            text.append("0123456789abcdef"[value ushr 4]).append("0123456789abcdef"[value and 0x0f])
        }
        return text.toString()
    }
}
