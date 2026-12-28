package dev.t4xsuite.proxy

import dev.t4xsuite.core.WsDirection
import dev.t4xsuite.core.WsEvent
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Display-only RFC 7692 limits; wire frames are never rewritten or recompressed. */
internal const val WS_DEFLATE_MAX_FRAME_BYTES = 4 * 1024 * 1024
internal const val WS_DEFLATE_MAX_MESSAGE_BYTES = 1024 * 1024
private const val WS_DEFLATE_WINDOW_MIN = 8
private const val WS_DEFLATE_WINDOW_MAX = 15
private const val WS_TEXT_PREVIEW_BYTES = 512
private const val WS_HEX_PREVIEW_BYTES = 64
private const val WS_DEFLATE_DRAIN_BYTES = 8 * 1024

/** Negotiated permessage-deflate parameters from the server's upgrade response. */
internal data class WsDeflateConfig(
    val enabled: Boolean = false,
    val clientNoContextTakeover: Boolean = false,
    val serverNoContextTakeover: Boolean = false,
    val clientMaxWindowBits: Int = WS_DEFLATE_WINDOW_MAX,
    val serverMaxWindowBits: Int = WS_DEFLATE_WINDOW_MAX
) {
    companion object {
        val DISABLED = WsDeflateConfig()
    }
}

private data class WsExtension(val name: String, val params: List<Pair<String, String?>>)

/**
 * Parses only the Upgrade response headers. Requests, non-101/200 responses and malformed
 * permessage-deflate parameters leave display decompression disabled without affecting relay.
 */
internal fun parseWsDeflateConfig(responseHeaders: String): WsDeflateConfig {
    val lines = responseHeaders.replace("\r\n", "\n").split('\n')
    val status = lines.firstOrNull()?.trim()?.split(' ')?.filter { it.isNotEmpty() }?.getOrNull(1)?.toIntOrNull()
    if (status != 101 && status != 200) return WsDeflateConfig.DISABLED
    val values = lines.drop(1).mapNotNull { line ->
        val colon = line.indexOf(':')
        if (colon <= 0) null
        else if (line.substring(0, colon).trim().equals("Sec-WebSocket-Extensions", true))
            line.substring(colon + 1).trim()
        else null
    }.filter { it.isNotEmpty() }
    for (value in values) {
        val extensions = splitHeaderValue(value, ',') ?: return WsDeflateConfig.DISABLED
        for (raw in extensions) {
            val extension = parseExtension(raw) ?: return WsDeflateConfig.DISABLED
            if (!extension.name.equals("permessage-deflate", true)) continue
            return configFromParams(extension.params) ?: WsDeflateConfig.DISABLED
        }
    }
    return WsDeflateConfig.DISABLED
}

private fun configFromParams(params: List<Pair<String, String?>>): WsDeflateConfig? {
    var clientNoContext = false
    var serverNoContext = false
    var clientWindow = WS_DEFLATE_WINDOW_MAX
    var serverWindow = WS_DEFLATE_WINDOW_MAX
    val seen = HashSet<String>()
    for ((rawName, rawValue) in params) {
        val name = rawName.lowercase(Locale.ROOT)
        if (!seen.add(name)) return null
        when (name) {
            "server_no_context_takeover" -> {
                if (rawValue != null) return null
                serverNoContext = true
            }
            "client_no_context_takeover" -> {
                if (rawValue != null) return null
                clientNoContext = true
            }
            "server_max_window_bits" -> serverWindow = parseWindowBits(rawValue) ?: return null
            "client_max_window_bits" -> clientWindow = parseWindowBits(rawValue) ?: return null
            else -> return null
        }
    }
    return WsDeflateConfig(true, clientNoContext, serverNoContext, clientWindow, serverWindow)
}

private fun parseWindowBits(value: String?): Int? {
    if (value == null || value.isEmpty() || value.length > 3 || value.any { it !in '0'..'9' }) return null
    val bits = value.toIntOrNull() ?: return null
    return bits.takeIf { it in WS_DEFLATE_WINDOW_MIN..WS_DEFLATE_WINDOW_MAX }
}

private fun splitHeaderValue(value: String, delimiter: Char): List<String>? {
    val parts = ArrayList<String>()
    val current = StringBuilder()
    var quoted = false
    var escaped = false
    for (char in value) {
        if (quoted) {
            current.append(char)
            if (escaped) escaped = false
            else if (char == '\\') escaped = true
            else if (char == '"') quoted = false
        } else when {
            char == '"' -> { quoted = true; current.append(char) }
            char == delimiter -> { parts.add(current.toString()); current.setLength(0) }
            else -> current.append(char)
        }
    }
    if (quoted) return null
    parts.add(current.toString())
    return parts
}

private fun findUnquoted(value: String, target: Char): Int {
    var quoted = false
    var escaped = false
    for (index in value.indices) {
        val char = value[index]
        if (quoted) {
            if (escaped) escaped = false
            else if (char == '\\') escaped = true
            else if (char == '"') quoted = false
        } else if (char == '"') quoted = true
        else if (char == target) return index
    }
    return -1
}

private fun isValidToken(value: String): Boolean =
    value.isNotEmpty() && value.all {
        it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' || it in "!#$%&'*+-.^_`|~"
    }

private fun parseExtension(raw: String): WsExtension? {
    val parts = splitHeaderValue(raw, ';') ?: return null
    val name = parts.firstOrNull()?.trim().orEmpty()
    if (!isValidToken(name)) return null
    val params = ArrayList<Pair<String, String?>>()
    for (part in parts.drop(1)) {
        val segment = part.trim()
        if (segment.isEmpty()) return null
        val equal = findUnquoted(segment, '=')
        val paramName = (if (equal < 0) segment else segment.substring(0, equal)).trim()
        if (!isValidToken(paramName)) return null
        val paramValue = if (equal < 0) null else parseHeaderValue(segment.substring(equal + 1).trim()) ?: return null
        params.add(paramName to paramValue)
    }
    return WsExtension(name, params)
}

private fun parseHeaderValue(raw: String): String? {
    if (raw.isEmpty()) return null
    if (raw[0] != '"') {
        if (!isValidToken(raw)) return null
        return raw
    }
    if (raw.length < 2 || raw.last() != '"') return null
    val value = StringBuilder()
    var index = 1
    val end = raw.length - 1
    while (index < end) {
        val char = raw[index++]
        if (char == '\\') {
            if (index >= end) return null
            val escaped = raw[index++]
            if (escaped.code < 0x20 || escaped.code == 0x7f) return null
            value.append(escaped)
        } else if (char == '"' || char.code < 0x20 || char.code == 0x7f) return null
        else value.append(char)
    }
    return value.toString()
}

/**
 * One independent display-only direction codec. Only [logLine] touches the Inflater and every
 * operation (including [close]) shares one lock, so `.end()` never races an `inflate()` call.
 */
internal class WsDeflateCodec(
    private val direction: WsDirection,
    private val config: WsDeflateConfig
) : AutoCloseable {
    private val lock = Any()
    private var inflater: Inflater? = if (config.enabled) Inflater(true) else null
    private val drainBuffer = ByteArray(WS_DEFLATE_DRAIN_BYTES)
    private val tail = byteArrayOf(0, 0, -1, -1)
    private var closed = false
    private var desynced = false
    private var activeOpcode = 0
    private var activeCompressed = false
    private var activeWireBytes = 0L
    private var activeFailed = false
    private var activeErrorMarker: String? = null
    private var activeDecoded: ByteArrayOutputStream? = null
    private var lastFeedFinished = false

    private val noContextTakeover: Boolean = when (direction) {
        WsDirection.CLIENT_TO_SERVER -> config.clientNoContextTakeover
        WsDirection.SERVER_TO_CLIENT -> config.serverNoContextTakeover
    }

    fun logLine(directionLabel: String, frame: WsEvent.Frame): String = synchronized(lock) {
        if (closed || frame.opcode !in 0..2) return@synchronized wsFrameLogLine(directionLabel, frame)
        when (frame.opcode) {
            1, 2 -> newDataFrame(directionLabel, frame)
            0 -> continuationFrame(directionLabel, frame)
            else -> wsFrameLogLine(directionLabel, frame)
        }
    }

    private fun newDataFrame(directionLabel: String, frame: WsEvent.Frame): String {
        if (activeOpcode != 0) abandonActiveForNewMessage()
        activeOpcode = frame.opcode
        activeCompressed = frame.rsv1 && config.enabled
        activeWireBytes = frame.payload.size.toLong()
        activeFailed = false
        activeErrorMarker = null
        if (!activeCompressed) {
            activeDecoded = null
            val line = rawDataFrameLine(directionLabel, frame, frame.opcode)
            if (frame.fin) clearActive()
            return line
        }
        activeDecoded = ByteArrayOutputStream()
        if (desynced) {
            activeFailed = true
            activeErrorMarker = "[deflate context lost]"
            val line = failedFrameLine(directionLabel, frame, activeErrorMarker!!)
            if (frame.fin) clearActive()
            return line
        }
        if (frame.payload.size > WS_DEFLATE_MAX_FRAME_BYTES) {
            return failActive(directionLabel, frame, "compressed frame exceeds 4 MiB")
        }
        val feedError = feed(frame.payload)
        if (feedError != null) return failActive(directionLabel, frame, feedError)
        if (!frame.fin) {
            if (lastFeedFinished) return failActive(directionLabel, frame, "deflate stream ended before final frame")
            return compressedFrameLine(directionLabel, frame, activeOpcode, complete = false)
        }
        if (!lastFeedFinished) {
            val tailError = feed(tail)
            if (tailError != null) return failActive(directionLabel, frame, tailError)
        }
        return completeActive(directionLabel, frame)
    }

    private fun continuationFrame(directionLabel: String, frame: WsEvent.Frame): String {
        if (activeOpcode == 0) return wsFrameLogLine(directionLabel, frame)
        activeWireBytes += frame.payload.size.toLong()
        if (!activeCompressed) {
            val line = rawDataFrameLine(directionLabel, frame, activeOpcode)
            if (frame.fin) clearActive()
            return line
        }
        if (activeFailed) {
            val line = failedFrameLine(directionLabel, frame, activeErrorMarker ?: "[deflate context lost]")
            if (frame.fin) clearActive()
            return line
        }
        if (frame.payload.size > WS_DEFLATE_MAX_FRAME_BYTES) {
            return failActive(directionLabel, frame, "compressed frame exceeds 4 MiB")
        }
        val feedError = feed(frame.payload)
        if (feedError != null) return failActive(directionLabel, frame, feedError)
        if (!frame.fin) {
            if (lastFeedFinished) return failActive(directionLabel, frame, "deflate stream ended before final frame")
            return compressedFrameLine(directionLabel, frame, activeOpcode, complete = false)
        }
        if (!lastFeedFinished) {
            val tailError = feed(tail)
            if (tailError != null) return failActive(directionLabel, frame, tailError)
        }
        return completeActive(directionLabel, frame)
    }

    private fun feed(input: ByteArray): String? {
        val decoder = inflater ?: return "deflate decoder unavailable"
        if (input.isEmpty()) { lastFeedFinished = decoder.finished(); return null }
        if (decoder.remaining != 0) return "deflate input not drained"
        val sink = activeDecoded ?: return "deflate message state unavailable"
        lastFeedFinished = false
        decoder.setInput(input, 0, input.size)
        while (true) {
            val count = try { decoder.inflate(drainBuffer) } catch (_: DataFormatException) {
                return "invalid deflate stream"
            }
            if (count > 0) {
                if (sink.size().toLong() + count > WS_DEFLATE_MAX_MESSAGE_BYTES) return "decoded message exceeds 1 MiB"
                sink.write(drainBuffer, 0, count)
                continue
            }
            if (decoder.finished()) {
                lastFeedFinished = true
                return if (decoder.remaining == 0) null else "trailing bytes after deflate stream"
            }
            if (decoder.needsDictionary()) return "deflate dictionary unavailable"
            if (decoder.needsInput()) {
                if (decoder.remaining != 0) return "unconsumed compressed bytes"
                lastFeedFinished = false
                return null
            }
            return "deflate stream stalled"
        }
    }

    private fun completeActive(directionLabel: String, frame: WsEvent.Frame): String {
        val decoded = activeDecoded?.toByteArray() ?: ByteArray(0)
        val line = compressedFrameLine(directionLabel, frame, activeOpcode, complete = true, decoded = decoded)
        val ended = lastFeedFinished || inflater?.finished() == true
        if (noContextTakeover) resetInflater()
        else if (ended) desynced = true
        clearActive()
        return line
    }

    private fun failActive(directionLabel: String, frame: WsEvent.Frame, detail: String): String {
        val marker = "[deflate error]"
        activeFailed = true
        activeErrorMarker = if (noContextTakeover) marker else "[deflate context lost]"
        activeDecoded = null
        if (noContextTakeover) resetInflater() else desynced = true
        val line = failedFrameLine(directionLabel, frame, "$marker $detail")
        if (frame.fin) clearActive()
        return line
    }

    private fun compressedFrameLine(
        directionLabel: String,
        frame: WsEvent.Frame,
        messageOpcode: Int,
        complete: Boolean,
        decoded: ByteArray = activeDecoded?.toByteArray() ?: ByteArray(0)
    ): String {
        val head = frameHead(directionLabel, frame)
        val progress = if (complete) "compressed [deflate $activeWireBytes B -> ${decoded.size} B]"
        else "compressed [deflate $activeWireBytes B -> ${decoded.size} B so far]"
        val preview = when (messageOpcode) {
            1 -> textPreview(decoded, allowIncomplete = !complete)
            else -> hexPreview(decoded)
        }
        return "$head $progress $preview"
    }

    private fun failedFrameLine(directionLabel: String, frame: WsEvent.Frame, marker: String): String =
        "${frameHead(directionLabel, frame)} compressed $marker"

    private fun rawDataFrameLine(directionLabel: String, frame: WsEvent.Frame, messageOpcode: Int): String {
        if (frame.opcode == messageOpcode && frame.opcode != 0) return wsFrameLogLine(directionLabel, frame)
        val preview = if (messageOpcode == 1) textPreview(frame.payload) else hexPreview(frame.payload)
        return "${frameHead(directionLabel, frame)} $preview"
    }

    private fun frameHead(directionLabel: String, frame: WsEvent.Frame): String {
        val opcode = when (frame.opcode) {
            0 -> "CONTINUATION"; 1 -> "TEXT"; 2 -> "BINARY"; 8 -> "CLOSE"; 9 -> "PING"; 10 -> "PONG"
            else -> "OPCODE ${frame.opcode}"
        }
        return "[$directionLabel] $opcode ${frame.payload.size} B" + if (frame.fin) "" else " (fragmented)"
    }

    private fun abandonActiveForNewMessage() {
        if (activeCompressed && !activeFailed && config.enabled) {
            if (noContextTakeover) resetInflater() else desynced = true
        }
        clearActive()
    }

    private fun clearActive() {
        activeOpcode = 0
        activeCompressed = false
        activeWireBytes = 0L
        activeFailed = false
        activeErrorMarker = null
        activeDecoded = null
    }

    private fun resetInflater() {
        val decoder = inflater ?: return
        runCatching { decoder.reset() }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val decoder = inflater
            inflater = null
            activeDecoded = null
            clearActive()
            if (decoder != null) runCatching { decoder.end() }
        }
    }
}

/** One bounded History log line per decoded WebSocket frame. */
internal fun wsFrameLogLine(direction: String, frame: WsEvent.Frame): String {
    val opcode = when (frame.opcode) {
        0 -> "CONTINUATION"; 1 -> "TEXT"; 2 -> "BINARY"; 8 -> "CLOSE"; 9 -> "PING"; 10 -> "PONG"
        else -> "OPCODE ${frame.opcode}"
    }
    val head = "[$direction] $opcode ${frame.payload.size} B" + if (frame.fin) "" else " (fragmented)"
    return when {
        frame.opcode == 8 && frame.payload.size >= 2 ->
            "$head close ${((frame.payload[0].toInt() and 0xff) shl 8) or (frame.payload[1].toInt() and 0xff)}"
        frame.opcode == 1 || frame.opcode == 0 -> "$head ${textPreview(frame.payload)}"
        else -> "$head ${hexPreview(frame.payload)}"
    }
}

private fun strictUtf8(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String? = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, offset, length)).toString()
} catch (_: CharacterCodingException) {
    null
}

private fun isIncompleteUtf8Tail(bytes: ByteArray, start: Int): Boolean {
    if (start < 0 || start >= bytes.size || bytes.size - start > 3) return false
    val first = bytes[start].toInt() and 0xff
    val needed = when (first) {
        in 0xC2..0xDF -> 2
        in 0xE0..0xEF -> 3
        in 0xF0..0xF4 -> 4
        else -> return false
    }
    if (bytes.size - start >= needed) return false
    for (index in start + 1 until bytes.size) {
        if ((bytes[index].toInt() and 0xc0) != 0x80) return false
    }
    val second = if (start + 1 < bytes.size) bytes[start + 1].toInt() and 0xff else null
    if (second != null) {
        if (first == 0xE0 && second < 0xA0) return false
        if (first == 0xED && second >= 0xA0) return false
        if (first == 0xF0 && second < 0x90) return false
        if (first == 0xF4 && second >= 0x90) return false
    }
    return true
}

private fun textPreview(payload: ByteArray, allowIncomplete: Boolean = false): String {
    val direct = strictUtf8(payload)
    var incomplete = false
    val text = if (direct != null) direct else if (allowIncomplete) {
        var decoded: String? = null
        for (tail in 1..minOf(3, payload.size)) {
            val start = payload.size - tail
            if (!isIncompleteUtf8Tail(payload, start)) continue
            val prefix = strictUtf8(payload, 0, start)
            if (prefix != null) { decoded = prefix; incomplete = true; break }
        }
        decoded
    } else null
    if (text == null) return "[invalid UTF-8; hex] ${hexPreview(payload)}"
    val preview = escapedTextPreview(text)
    return "\"" + preview + (if (incomplete && !preview.endsWith("…")) "…" else "") + "\""
}

private fun escapedTextPreview(text: String): String {
    val out = StringBuilder()
    var bytesUsed = 0
    var index = 0
    var truncated = false
    while (index < text.length) {
        val codePoint = Character.codePointAt(text, index)
        val width = when {
            codePoint < 0x80 -> 1
            codePoint < 0x800 -> 2
            codePoint < 0x10000 -> 3
            else -> 4
        }
        if (bytesUsed + width > WS_TEXT_PREVIEW_BYTES) { truncated = true; break }
        when (codePoint) {
            '\r'.code -> out.append("\\r")
            '\n'.code -> out.append("\\n")
            '\t'.code -> out.append("\\t")
            else -> if (codePoint < 0x20 || codePoint == 0x7f || codePoint in 0x80..0x9f) {
                out.append("\\x")
                val hex = Integer.toHexString(codePoint)
                if (hex.length < 2) out.append('0')
                out.append(hex)
            } else out.appendCodePoint(codePoint)
        }
        bytesUsed += width
        index += Character.charCount(codePoint)
    }
    if (truncated) out.append('…')
    return out.toString()
}

private fun hexPreview(payload: ByteArray): String =
    payload.copyOfRange(0, minOf(payload.size, WS_HEX_PREVIEW_BYTES))
        .joinToString(" ") { String.format(Locale.ROOT, "%02x", it) } +
        if (payload.size > WS_HEX_PREVIEW_BYTES) " …" else ""
