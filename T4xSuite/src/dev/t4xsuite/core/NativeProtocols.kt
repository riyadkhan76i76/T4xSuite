package dev.t4xsuite.core

import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/**
 * Kotlin facades for the native Sans-I/O protocol sessions.
 *
 * A session holds one opaque native handle and is safe to use from a single
 * worker. [AutoCloseable.close] releases the native state even when the caller
 * aborts mid-stream. Decoders never receive a direct buffer: each feed returns
 * one packed byte array of events that is copied into ordinary Kotlin values.
 */
object NativeProtocols {
    const val H2_MAX_WINDOW = 1_048_576
    const val GRPC_MAX_MESSAGE_BYTES = 16 * 1024 * 1024

    private val random = SecureRandom()

    fun randomKey(): ByteArray = ByteArray(4).also { random.nextBytes(it) }

    // ---- HTTP/2 ---------------------------------------------------------

    fun h2HeadersToHttp1(headers: List<ProtocolHeader>): H2Head? =
        NativeCore.nativeH2HeadersToHttp1(packHeaders(headers))?.let(::parseH2Head)

    fun h2Http1ToHeaders(head: H2Head, raw: Boolean = false): List<ProtocolHeader>? =
        NativeCore.nativeH2Http1ToHeaders(packH2Head(head), raw)?.let(::parseHeaders)

    // ---- WebSocket ------------------------------------------------------

    fun wsAcceptKey(key: String): String? = NativeCore.nativeWsAcceptKey(key)

    fun wsVerifyAcceptKey(key: String, accept: String): Boolean =
        NativeCore.nativeWsVerifyAcceptKey(key, accept)

    fun wsEncodeFrame(
        opcode: Int,
        fin: Boolean = true,
        rsv1: Boolean = false,
        payload: ByteArray,
        client: Boolean = false,
        key: ByteArray = randomKey()
    ): ByteArray? = if (client) {
        NativeCore.nativeWsEncodeClientFrame(opcode, fin, rsv1, payload, key)
    } else {
        NativeCore.nativeWsEncodeServerFrame(opcode, fin, rsv1, payload)
    }

    fun wsEncodeCloseFrame(
        code: Int?,
        reason: String = "",
        client: Boolean = false,
        key: ByteArray = if (client) randomKey() else ByteArray(0)
    ): ByteArray? = NativeCore.nativeWsEncodeCloseFrame(code ?: -1, reason, client, key)

    fun wsEncodeFragmented(
        opcode: Int,
        payload: ByteArray,
        maxFragmentBytes: Int,
        rsv1: Boolean = false,
        client: Boolean = false
    ): ByteArray? {
        require(maxFragmentBytes > 0)
        val frames = ((payload.size + maxFragmentBytes - 1) / maxFragmentBytes).coerceAtLeast(1)
        val keys = if (client) ByteArray(frames * 4).also { random.nextBytes(it) } else ByteArray(0)
        return NativeCore.nativeWsEncodeFragmented(opcode, rsv1, payload, maxFragmentBytes, keys)
    }

    // ---- Server-Sent Events --------------------------------------------

    fun sseEncode(items: List<SseItem>): ByteArray? =
        NativeCore.nativeSseEncode(packSseItems(items))

    // ---- gRPC -----------------------------------------------------------

    fun grpcMode(contentType: String): String? = NativeCore.nativeGrpcDetectMode(contentType)

    fun grpcDecodeMessage(value: String): String? = NativeCore.nativeGrpcDecodeMessage(value)

    fun grpcEncodeMessage(value: String): String? = NativeCore.nativeGrpcEncodeMessage(value)

    fun grpcStatus(trailers: List<Pair<String, String>>): GrpcStatus? =
        NativeCore.nativeGrpcStatus(packTrailers(trailers))?.let(::parseGrpcStatus)

    // ---- Protobuf -------------------------------------------------------

    fun protoDecode(bytes: ByteArray): ProtoMessage? =
        NativeCore.nativeProtoDecode(bytes)?.let(::parseProtoMessage)

    fun protoEncode(message: ProtoMessage): ByteArray? =
        NativeCore.nativeProtoEncode(packProtoMessage(message))

    fun protoEdit(message: ByteArray, edits: List<ProtoEdit>): ByteArray? =
        NativeCore.nativeProtoEdit(message, packProtoEdits(edits))
}

// ---------------------------------------------------------------------------
// HTTP/2 values
// ---------------------------------------------------------------------------

class ProtocolHeader(
    val name: ByteArray,
    val value: ByteArray,
    val indexing: Int = 0
) {
    val nameText: String get() = name.toString(Charsets.ISO_8859_1)
    val valueText: String get() = value.toString(Charsets.ISO_8859_1)

    override fun toString(): String = "$nameText: $valueText"

    companion object {
        fun of(name: String, value: String, indexing: Int = 0) = ProtocolHeader(
            name.toByteArray(Charsets.ISO_8859_1),
            value.toByteArray(Charsets.ISO_8859_1),
            indexing
        )
    }
}

class H2Head(
    val method: String?,
    val target: String?,
    val scheme: String?,
    val protocol: String?,
    val status: Int?,
    val headers: List<Pair<String, String>>,
    val neverIndex: Set<String>
)

sealed interface H2Event {
    data class Headers(val response: Boolean, val streamId: Int, val headers: List<ProtocolHeader>) : H2Event
    data class Data(val response: Boolean, val streamId: Int, val flowLength: Int, val payload: ByteArray) : H2Event
    data class End(val response: Boolean, val streamId: Int) : H2Event
    data class Trailers(val streamId: Int, val headers: List<ProtocolHeader>) : H2Event
    data class Reset(val streamId: Int, val errorCode: Int) : H2Event
    data class PushPromise(val streamId: Int, val promisedId: Int, val headers: List<ProtocolHeader>) : H2Event
    data class Goaway(val lastStreamId: Int, val errorCode: Int) : H2Event
    data class Discarded(val streamId: Int, val flowLength: Int) : H2Event
    data class Failure(val code: Int, val message: String) : H2Event {
        val http2Error: Boolean get() = true
    }
}

class H2Session private constructor(private var handle: Long) : AutoCloseable {
    companion object {
        fun open(client: Boolean): H2Session? =
            NativeCore.nativeH2Create(client).takeIf { it != 0L }?.let(::H2Session)
    }

    val isValid: Boolean get() = handle != 0L

    fun feed(input: ByteArray): List<H2Event>? =
        if (handle == 0L) null else NativeCore.nativeH2Feed(handle, input)?.let(::parseH2Events)

    fun takeOutbound(): ByteArray =
        if (handle == 0L) ByteArray(0) else NativeCore.nativeH2TakeOutbound(handle) ?: ByteArray(0)

    fun sendHeaders(streamId: Int, headers: List<ProtocolHeader>, endStream: Boolean): Boolean =
        handle != 0L && NativeCore.nativeH2SendHeaders(handle, streamId, packHeaders(headers), endStream)

    fun sendData(streamId: Int, payload: ByteArray, endStream: Boolean): Boolean =
        handle != 0L && NativeCore.nativeH2SendData(handle, streamId, payload, endStream)

    fun reset(streamId: Int, errorCode: Int = 8): Boolean =
        handle != 0L && NativeCore.nativeH2SendRst(handle, streamId, errorCode)

    fun goaway(lastStreamId: Int, errorCode: Int = 0): Boolean =
        handle != 0L && NativeCore.nativeH2SendGoaway(handle, lastStreamId, errorCode)

    fun consumeWindow(streamId: Int, bytes: Int): Boolean =
        handle != 0L && NativeCore.nativeH2ConsumeWindow(handle, streamId, bytes)

    fun pendingBytes(): Int = if (handle == 0L) 0 else NativeCore.nativeH2Pending(handle)

    /** 0 idle, 1 reserved-local, 2 reserved-remote, 3 open, 4 half-closed-local, 5 half-closed-remote, 6 closed. */
    fun streamState(streamId: Int): Int =
        if (handle == 0L) -1 else NativeCore.nativeH2StreamState(handle, streamId)

    fun peerConnectProtocol(): Boolean =
        handle != 0L && NativeCore.nativeH2PeerConnect(handle)

    /** Peer SETTINGS_MAX_CONCURRENT_STREAMS (ID 3): null until sent; explicit 0 stays 0. */
    fun peerMaxConcurrentStreams(): Int? {
        if (handle == 0L) return null
        val value = NativeCore.nativeH2PeerMaxStreams(handle)
        return if (value < 0) null else value
    }

    override fun close() {
        val current = handle
        handle = 0L
        if (current != 0L) runCatching { NativeCore.nativeH2Destroy(current) }
    }
}

// ---------------------------------------------------------------------------
// WebSocket values
// ---------------------------------------------------------------------------

sealed interface WsEvent {
    data class Frame(
        val fin: Boolean,
        val rsv1: Boolean,
        val opcode: Int,
        val masked: Boolean,
        val payload: ByteArray
    ) : WsEvent

    data class Message(val opcode: Int, val rsv1: Boolean, val payload: ByteArray) : WsEvent

    data class Failure(val code: Int, val message: String) : WsEvent
}

data class WsStats(
    val framesDecoded: Long,
    val messagesDecoded: Long,
    val wireBytes: Long,
    val payloadBytes: Long,
    val pings: Long,
    val pongs: Long,
    val closeReceived: Boolean
)

class WsSession private constructor(private var handle: Long) : AutoCloseable {
    companion object {
        fun open(direction: WsDirection): WsSession? =
            NativeCore.nativeWsCreate(direction == WsDirection.SERVER_TO_CLIENT)
                .takeIf { it != 0L }?.let(::WsSession)
    }

    val isValid: Boolean get() = handle != 0L
    val isClosed: Boolean get() = handle != 0L && NativeCore.nativeWsIsClosed(handle)

    fun feed(input: ByteArray): List<WsEvent>? =
        if (handle == 0L) null else NativeCore.nativeWsFeed(handle, input)?.let(::parseWsEvents)

    fun stats(): WsStats? {
        if (handle == 0L) return null
        val values = NativeCore.nativeWsStats(handle) ?: return null
        if (values.size < 7) return null
        return WsStats(values[0], values[1], values[2], values[3], values[4], values[5], values[6] != 0L)
    }

    override fun close() {
        val current = handle
        handle = 0L
        if (current != 0L) runCatching { NativeCore.nativeWsDestroy(current) }
    }
}

enum class WsDirection { CLIENT_TO_SERVER, SERVER_TO_CLIENT }

object WsOpcode {
    const val CONTINUATION = 0
    const val TEXT = 1
    const val BINARY = 2
    const val CLOSE = 8
    const val PING = 9
    const val PONG = 10
}

// ---------------------------------------------------------------------------
// Server-Sent Events values
// ---------------------------------------------------------------------------

sealed interface SseItem {
    data class Event(
        val id: String?,
        val eventType: String?,
        val data: String,
        val retryMs: Long?
    ) : SseItem

    data class Comment(val text: String) : SseItem

    data class Failure(val code: Int, val message: String) : SseItem
}

data class SseStats(
    val bytesReceived: Long,
    val eventsEmitted: Long,
    val commentsEmitted: Long,
    val hadUnterminatedTail: Boolean
)

class SseSession private constructor(private var handle: Long) : AutoCloseable {
    companion object {
        fun open(emitUnterminatedOnEof: Boolean = true): SseSession? =
            NativeCore.nativeSseCreate(emitUnterminatedOnEof).takeIf { it != 0L }?.let(::SseSession)
    }

    val isValid: Boolean get() = handle != 0L

    fun feed(input: ByteArray): List<SseItem>? =
        if (handle == 0L) null else NativeCore.nativeSseFeed(handle, input)?.let(::parseSseItems)

    fun flush(): List<SseItem>? =
        if (handle == 0L) null else NativeCore.nativeSseFlush(handle)?.let(::parseSseItems)

    fun skipOversizedEvent() {
        if (handle != 0L) runCatching { NativeCore.nativeSseSkipOversized(handle) }
    }

    fun stats(): SseStats? {
        if (handle == 0L) return null
        val values = NativeCore.nativeSseStats(handle) ?: return null
        if (values.size < 4) return null
        return SseStats(values[0], values[1], values[2], values[3] != 0L)
    }

    override fun close() {
        val current = handle
        handle = 0L
        if (current != 0L) runCatching { NativeCore.nativeSseDestroy(current) }
    }
}

// ---------------------------------------------------------------------------
// gRPC values
// ---------------------------------------------------------------------------

sealed interface GrpcFrame {
    data class Message(val compressed: Boolean, val payload: ByteArray) : GrpcFrame
    data class Trailers(val headers: List<Pair<String, String>>) : GrpcFrame
    data class CompressedTrailers(val payload: ByteArray) : GrpcFrame
    data class Failure(val code: Int, val message: String) : GrpcFrame
}

data class GrpcStats(
    val framesDecoded: Long,
    val messagesDecoded: Long,
    val trailersDecoded: Long,
    val compressedFrames: Long,
    val wireBytes: Long
)

data class GrpcStatus(val code: Int, val name: String, val message: String?)

class GrpcSession private constructor(private var handle: Long) : AutoCloseable {
    companion object {
        fun open(contentType: String, maxBytes: Int = NativeProtocols.GRPC_MAX_MESSAGE_BYTES): GrpcSession? =
            NativeCore.nativeGrpcCreate(contentType, maxBytes).takeIf { it != 0L }?.let(::GrpcSession)
    }

    val isValid: Boolean get() = handle != 0L

    fun feed(input: ByteArray): List<GrpcFrame>? =
        if (handle == 0L) null else NativeCore.nativeGrpcFeed(handle, input)?.let(::parseGrpcFrames)

    fun finish(): List<GrpcFrame>? =
        if (handle == 0L) null else NativeCore.nativeGrpcFinish(handle)?.let(::parseGrpcFrames)

    fun stats(): GrpcStats? {
        if (handle == 0L) return null
        val values = NativeCore.nativeGrpcStats(handle) ?: return null
        if (values.size < 5) return null
        return GrpcStats(values[0], values[1], values[2], values[3], values[4])
    }

    override fun close() {
        val current = handle
        handle = 0L
        if (current != 0L) runCatching { NativeCore.nativeGrpcDestroy(current) }
    }
}

// ---------------------------------------------------------------------------
// Protobuf values
// ---------------------------------------------------------------------------

data class ProtoMessage(val fields: List<ProtoField>)

data class ProtoField(val number: Int, val value: ProtoValue)

sealed interface ProtoValue {
    data class Varint(val value: Long) : ProtoValue
    data class Fixed64(val value: Long) : ProtoValue
    data class Text(val value: String) : ProtoValue
    data class Embedded(val message: ProtoMessage) : ProtoValue
    data class Bytes(val value: ByteArray) : ProtoValue
    data class Group(val message: ProtoMessage) : ProtoValue
    data class Fixed32(val value: Int) : ProtoValue
}

sealed interface ProtoEdit {
    data class SetVarint(val field: Int, val value: Long) : ProtoEdit
    data class SetString(val field: Int, val value: String) : ProtoEdit
    data class SetBytes(val field: Int, val value: ByteArray) : ProtoEdit
    data class Remove(val field: Int) : ProtoEdit
}

// ---------------------------------------------------------------------------
// Packing helpers
// ---------------------------------------------------------------------------

private class PackWriter {
    private val out = ByteArrayOutputStream()

    fun u8(value: Int) {
        out.write(value and 0xff)
    }

    fun u32(value: Int) {
        val v = value.toLong() and 0xffffffffL
        out.write((v ushr 24).toInt() and 0xff)
        out.write((v ushr 16).toInt() and 0xff)
        out.write((v ushr 8).toInt() and 0xff)
        out.write(v.toInt() and 0xff)
    }

    fun u64(value: Long) {
        var v = value
        for (shift in 56 downTo 0 step 8) {
            out.write((v ushr shift).toInt() and 0xff)
        }
    }

    fun bytes(value: ByteArray) {
        u32(value.size)
        out.write(value, 0, value.size)
    }

    fun string(value: String) = bytes(value.toByteArray(Charsets.UTF_8))

    fun optString(value: String?) {
        if (value == null) u8(0) else {
            u8(1)
            string(value)
        }
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

private class PackReader(private val data: ByteArray) {
    private var offset = 0

    fun u8(): Int {
        check(offset < data.size) { "Truncated protocol event" }
        return data[offset++].toInt() and 0xff
    }

    fun u32(): Int {
        val value = u32Long()
        check(value <= Int.MAX_VALUE) { "Protocol count out of range" }
        return value.toInt()
    }

    fun u32Long(): Long {
        var value = 0L
        repeat(4) { value = (value shl 8) or u8().toLong() }
        return value
    }

    fun u64(): Long {
        var value = 0L
        repeat(8) { value = (value shl 8) or u8().toLong() }
        return value
    }

    fun bytes(): ByteArray {
        val count = u32()
        check(offset + count <= data.size) { "Truncated protocol payload" }
        val result = data.copyOfRange(offset, offset + count)
        offset += count
        return result
    }

    fun string(): String = bytes().toString(Charsets.UTF_8)

    fun optString(): String? = when (u8()) {
        0 -> null
        1 -> string()
        else -> throw IllegalStateException("Invalid optional string marker")
    }

    fun atEnd(): Boolean = offset == data.size
}

private fun packHeaders(headers: List<ProtocolHeader>): ByteArray = PackWriter().apply {
    u32(headers.size)
    for (header in headers) {
        bytes(header.name)
        bytes(header.value)
        u8(header.indexing)
    }
}.toByteArray()

private fun parseHeaders(data: ByteArray): List<ProtocolHeader> {
    val reader = PackReader(data)
    val count = reader.u32()
    check(count in 0..65_536)
    val headers = ArrayList<ProtocolHeader>(count)
    repeat(count) {
        headers += ProtocolHeader(reader.bytes(), reader.bytes(), reader.u8())
    }
    check(reader.atEnd())
    return headers
}

private fun packH2Head(head: H2Head): ByteArray = PackWriter().apply {
    optString(head.method)
    optString(head.target)
    optString(head.scheme)
    optString(head.protocol)
    val status = head.status
    if (status == null) u8(0) else {
        u8(1)
        u32(status)
    }
    u32(head.headers.size)
    for ((name, value) in head.headers) {
        string(name)
        string(value)
    }
    val never = head.neverIndex.sorted()
    u32(never.size)
    for (name in never) string(name)
}.toByteArray()

private fun parseH2Head(data: ByteArray): H2Head {
    val reader = PackReader(data)
    val method = reader.optString()
    val target = reader.optString()
    val scheme = reader.optString()
    val protocol = reader.optString()
    val status = when (reader.u8()) {
        0 -> null
        1 -> reader.u32()
        else -> throw IllegalStateException("Invalid HTTP/2 status marker")
    }
    val count = reader.u32()
    check(count in 0..65_536)
    val headers = ArrayList<Pair<String, String>>(count)
    repeat(count) { headers += reader.string() to reader.string() }
    val neverCount = reader.u32()
    check(neverCount in 0..65_536)
    val never = LinkedHashSet<String>(neverCount)
    repeat(neverCount) { never += reader.string() }
    check(reader.atEnd())
    return H2Head(method, target, scheme, protocol, status, headers, never)
}

private fun parseH2Events(data: ByteArray): List<H2Event> {
    val reader = PackReader(data)
    val events = ArrayList<H2Event>()
    while (!reader.atEnd()) {
        when (val kind = reader.u8()) {
            1 -> events += H2Event.Headers(false, reader.u32(), parseHeaders(reader.bytes()))
            2 -> {
                val stream = reader.u32()
                val flow = reader.u32()
                events += H2Event.Data(false, stream, flow, reader.bytes())
            }
            3 -> events += H2Event.End(false, reader.u32())
            4 -> events += H2Event.Headers(true, reader.u32(), parseHeaders(reader.bytes()))
            5 -> {
                val stream = reader.u32()
                val flow = reader.u32()
                events += H2Event.Data(true, stream, flow, reader.bytes())
            }
            6 -> events += H2Event.End(true, reader.u32())
            7 -> events += H2Event.Trailers(reader.u32(), parseHeaders(reader.bytes()))
            8 -> events += H2Event.Reset(reader.u32(), reader.u32())
            9 -> {
                val stream = reader.u32()
                val promised = reader.u32()
                events += H2Event.PushPromise(stream, promised, parseHeaders(reader.bytes()))
            }
            10 -> events += H2Event.Goaway(reader.u32(), reader.u32())
            11 -> events += H2Event.Discarded(reader.u32(), reader.u32())
            12 -> events += H2Event.Failure(reader.u32(), reader.string())
            else -> throw IllegalStateException("Unknown HTTP/2 event $kind")
        }
    }
    return events
}

private fun parseWsEvents(data: ByteArray): List<WsEvent> {
    val reader = PackReader(data)
    val events = ArrayList<WsEvent>()
    while (!reader.atEnd()) {
        when (val kind = reader.u8()) {
            1 -> events += WsEvent.Frame(
                fin = reader.u8() != 0,
                rsv1 = reader.u8() != 0,
                opcode = reader.u8(),
                masked = reader.u8() != 0,
                payload = reader.bytes()
            )
            2 -> events += WsEvent.Message(reader.u8(), reader.u8() != 0, reader.bytes())
            3 -> events += WsEvent.Failure(reader.u32(), reader.string())
            else -> throw IllegalStateException("Unknown WebSocket event $kind")
        }
    }
    return events
}

private fun packSseItems(items: List<SseItem>): ByteArray = PackWriter().apply {
    u32(items.size)
    for (item in items) {
        when (item) {
            is SseItem.Event -> {
                u8(1)
                optString(item.id)
                optString(item.eventType)
                string(item.data)
                if (item.retryMs == null) u8(0) else {
                    u8(1)
                    u64(item.retryMs)
                }
            }
            is SseItem.Comment -> {
                u8(2)
                string(item.text)
            }
            is SseItem.Failure -> throw IllegalArgumentException("Cannot encode an SSE failure item")
        }
    }
}.toByteArray()

private fun parseSseItems(data: ByteArray): List<SseItem> {
    val reader = PackReader(data)
    val items = ArrayList<SseItem>()
    while (!reader.atEnd()) {
        when (val kind = reader.u8()) {
            1 -> {
                val id = reader.optString()
                val type = reader.optString()
                val text = reader.string()
                val retry = when (reader.u8()) {
                    0 -> null
                    1 -> reader.u64()
                    else -> throw IllegalStateException("Invalid SSE retry marker")
                }
                items += SseItem.Event(id, type, text, retry)
            }
            2 -> items += SseItem.Comment(reader.string())
            3 -> items += SseItem.Failure(reader.u32(), reader.string())
            else -> throw IllegalStateException("Unknown SSE item $kind")
        }
    }
    return items
}

private fun packTrailers(trailers: List<Pair<String, String>>): ByteArray = PackWriter().apply {
    u32(trailers.size)
    for ((name, value) in trailers) {
        string(name)
        string(value)
    }
}.toByteArray()

private fun parseGrpcStatus(data: ByteArray): GrpcStatus {
    val reader = PackReader(data)
    val code = reader.u32()
    val name = reader.string()
    val message = reader.optString()
    check(reader.atEnd())
    return GrpcStatus(code, name, message)
}

private fun parseGrpcFrames(data: ByteArray): List<GrpcFrame> {
    val reader = PackReader(data)
    val frames = ArrayList<GrpcFrame>()
    while (!reader.atEnd()) {
        when (val kind = reader.u8()) {
            1 -> frames += GrpcFrame.Message(reader.u8() != 0, reader.bytes())
            2 -> {
                val count = reader.u32()
                check(count in 0..65_536)
                val trailers = ArrayList<Pair<String, String>>(count)
                repeat(count) { trailers += reader.string() to reader.string() }
                frames += GrpcFrame.Trailers(trailers)
            }
            3 -> frames += GrpcFrame.CompressedTrailers(reader.bytes())
            4 -> frames += GrpcFrame.Failure(reader.u32(), reader.string())
            else -> throw IllegalStateException("Unknown gRPC event $kind")
        }
    }
    return frames
}

private fun packProtoMessage(message: ProtoMessage): ByteArray = PackWriter().apply {
    u32(message.fields.size)
    for (field in message.fields) {
        u32(field.number)
        when (val value = field.value) {
            is ProtoValue.Varint -> {
                u8(0)
                u64(value.value)
            }
            is ProtoValue.Fixed64 -> {
                u8(1)
                u64(value.value)
            }
            is ProtoValue.Text -> {
                u8(2)
                string(value.value)
            }
            is ProtoValue.Embedded -> {
                u8(3)
                val nested = packProtoMessage(value.message)
                bytes(nested)
            }
            is ProtoValue.Bytes -> {
                u8(4)
                bytes(value.value)
            }
            is ProtoValue.Group -> {
                u8(5)
                val nested = packProtoMessage(value.message)
                bytes(nested)
            }
            is ProtoValue.Fixed32 -> {
                u8(6)
                u32(value.value)
            }
        }
    }
}.toByteArray()

private fun parseProtoMessage(data: ByteArray): ProtoMessage = parseProtoMessage(PackReader(data), 0)

private fun parseProtoMessage(reader: PackReader, depth: Int): ProtoMessage {
    check(depth <= 32) { "Protobuf nesting is too deep" }
    val count = reader.u32()
    check(count in 0..65_536)
    val fields = ArrayList<ProtoField>(count)
    repeat(count) {
        val number = reader.u32()
        val value = when (val kind = reader.u8()) {
            0 -> ProtoValue.Varint(reader.u64())
            1 -> ProtoValue.Fixed64(reader.u64())
            2 -> ProtoValue.Text(reader.string())
            3 -> ProtoValue.Embedded(parseProtoMessage(reader, depth + 1))
            4 -> ProtoValue.Bytes(reader.bytes())
            5 -> ProtoValue.Group(parseProtoMessage(reader, depth + 1))
            6 -> ProtoValue.Fixed32(reader.u32())
            else -> throw IllegalStateException("Unknown Protobuf value $kind")
        }
        fields += ProtoField(number, value)
    }
    return ProtoMessage(fields)
}

private fun packProtoEdits(edits: List<ProtoEdit>): ByteArray = PackWriter().apply {
    u32(edits.size)
    for (edit in edits) {
        when (edit) {
            is ProtoEdit.SetVarint -> {
                u8(1)
                u32(edit.field)
                u64(edit.value)
            }
            is ProtoEdit.SetString -> {
                u8(2)
                u32(edit.field)
                string(edit.value)
            }
            is ProtoEdit.SetBytes -> {
                u8(3)
                u32(edit.field)
                bytes(edit.value)
            }
            is ProtoEdit.Remove -> {
                u8(4)
                u32(edit.field)
            }
        }
    }
}.toByteArray()
