package dev.t4xsuite.proxy

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.FilterReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.net.URI
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.ext.DefaultHandler2

/** Offline, transactional import. The returned list uses the History API's newest-first convention.
 * Only one bounded JSON entry / XML item / transcript block is staged at a time. */
internal object SessionImporter {
    private const val MAX_FILE = 100_663_296L
    private const val PEEK = 65_536
    private const val MAX_DEPTH = 24
    private const val MAX_WIRE = PlainHttpRequest.MAX_HEAD + PlainHttpRequest.MAX_BODY
    private const val MAX_TOKEN = ((MAX_WIRE + 2) / 3) * 4 + 1024
    private val token = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

    private fun checkpoint() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Import cancelled")
    }

    fun read(input: InputStream): List<ProxyExchange> {
        val counted = object : FilterInputStream(input) {
            var bytes = 0L
            private fun count(n: Int) { if (n > 0) { bytes += n; require(bytes <= MAX_FILE) { "Import exceeds 96 MiB" } } }
            override fun read(): Int { checkpoint(); return `in`.read().also { if (it >= 0) count(1) } }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                checkpoint()
                return `in`.read(b, off, minOf(len.toLong(), MAX_FILE - bytes + 1).toInt()).also(::count)
            }
        }
        return BufferedInputStream(counted, PEEK).use { stream ->
            stream.mark(PEEK)
            val prefix = ByteArray(PEEK)
            var length = 0
            while (length < prefix.size) {
                val n = stream.read(prefix, length, prefix.size - length)
                if (n < 0) break
                require(n > 0) { "Unreadable import" }
                length += n
            }
            stream.reset()
            val peek = prefix.copyOf(length).toString(Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
            when {
                // A native file may have more than one peek window of leading whitespace.
                // Ambiguous JSON headers still go to v1 rather than narrowing its accepted schema.
                peek.isEmpty() -> ProxySession.read(stream)
                peek.startsWith("{") -> {
                    // Native v1 requires 'format' first. Let its parser own every validation rule.
                    val first = runCatching { JsonReader(peek.reader()).use { it.beginObject(); it.nextName() } }.getOrNull()
                    if (first == null || first == "format") ProxySession.read(stream) else ImportState().json(stream)
                }
                peek.startsWith("<") -> {
                    require(!Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(peek)) { "XML declarations forbidden" }
                    ImportState().xml(stream)
                }
                else -> ImportState().transcript(stream)
            }.also { checkpoint() }
        }
    }

    private class ImportState {
        private val history = ExchangeHistory()
        private var records = 0L
        private fun add(row: ProxyExchange) {
            checkpoint()
            require(++records <= ExchangeHistory.MAX_EXCHANGES) { "Too many imported exchanges" }
            history.add(row.copy(id = records))
        }

        private fun reader(input: InputStream): JsonReader {
            val utf8 = InputStreamReader(input, Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT))
            // Bound lexical tokens before JsonReader can allocate a large String, including skipped data.
            val bounded = object : FilterReader(utf8) {
                var quoted = false; var escaped = false; var length = 0
                override fun read(b: CharArray, off: Int, len: Int): Int {
                    checkpoint()
                    val n = super.read(b, off, len)
                    for (i in off until off + maxOf(0, n)) {
                        val c = b[i]
                        if (quoted) {
                            require(++length <= MAX_TOKEN) { "Import token too large" }
                            if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') { quoted = false; length = 0 }
                        } else if (c == '"') { quoted = true; length = 0 }
                        else if (!c.isWhitespace() && c !in "{}[],:") require(++length <= 64)
                        else length = 0
                    }
                    return n
                }
            }
            return JsonReader(bounded).apply { strictness = Strictness.STRICT }
        }

        private class Budget { var nodes = 0; var chars = 0 }
        private fun value(json: JsonReader, depth: Int = 0, budget: Budget = Budget(), keep: Boolean = true): JsonElement {
            checkpoint()
            require(depth <= MAX_DEPTH && ++budget.nodes <= 30_000) { "Import structure too large/deep" }
            fun text(): String = json.nextString().also {
                budget.chars += it.length
                require(budget.chars <= 5 * MAX_TOKEN) { "Import entry too large" }
            }
            return when (json.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    val obj = JsonObject(); val names = HashSet<String>()
                    json.beginObject()
                    while (json.hasNext()) {
                        val name = json.nextName()
                        budget.chars += name.length
                        require(name.length <= 256 && names.add(name) && names.size <= 256 && budget.chars <= 5 * MAX_TOKEN) { "Duplicate/oversized JSON key" }
                        val child = value(json, depth + 1, budget, keep)
                        if (keep) obj.add(name, child)
                    }
                    json.endObject(); obj
                }
                JsonToken.BEGIN_ARRAY -> {
                    val array = JsonArray(); json.beginArray()
                    while (json.hasNext()) { val child = value(json, depth + 1, budget, keep); if (keep) array.add(child) }
                    json.endArray(); array
                }
                JsonToken.STRING -> text().let { if (keep) JsonPrimitive(it) else JsonNull.INSTANCE }
                JsonToken.NUMBER -> text().let { if (keep) JsonPrimitive(java.math.BigDecimal(it)) else JsonNull.INSTANCE }
                JsonToken.BOOLEAN -> json.nextBoolean().let { if (keep) JsonPrimitive(it) else JsonNull.INSTANCE }
                JsonToken.NULL -> { json.nextNull(); JsonNull.INSTANCE }
                else -> error("Invalid JSON value")
            }
        }

        fun json(input: InputStream): List<ProxyExchange> = reader(input).use { json ->
            var har = false; var items = false; var info = false
            val names = HashSet<String>()
            json.beginObject()
            while (json.hasNext()) {
                val name = json.nextName(); require(name.length <= 256 && names.add(name) && names.size <= 256)
                when (name) {
                    "log" -> { require(!items); har = true; harLog(json) }
                    "info" -> {
                        val schema = value(json).asJsonObject.text("schema")
                        require(schema in setOf("https://schema.getpostman.com/json/collection/v2.0.0/collection.json",
                            "https://schema.getpostman.com/json/collection/v2.1.0/collection.json")) { "Unsupported Postman collection" }
                        info = true
                    }
                    "item" -> { require(!har); items = true; postmanItems(json, 1) }
                    else -> value(json, keep = false)
                }
            }
            json.endObject()
            require(har || items && info) { "Unsupported session JSON" }
            require(json.peek() == JsonToken.END_DOCUMENT) { "Trailing JSON data" }
            history.snapshot()
        }

        private fun harLog(json: JsonReader) {
            var entries = false; var version = ""
            val names = HashSet<String>(); json.beginObject()
            while (json.hasNext()) {
                val name = json.nextName(); require(name.length <= 256 && names.add(name) && names.size <= 256)
                when (name) {
                    "version" -> version = json.nextString()
                    "entries" -> {
                        entries = true; json.beginArray()
                        while (json.hasNext()) {
                            val entry = value(json).asJsonObject
                            val req = entry.getAsJsonObject("request") ?: error("Missing HAR request")
                            val resp = entry.getAsJsonObject("response") ?: error("Missing HAR response")
                            val post = req.getAsJsonObject("postData")
                            val content = resp.getAsJsonObject("content")
                            add(exchange(req.text("method"), req.text("url"), headers(req), body(post),
                                resp.int("status"), resp.text("statusText"), headers(resp), body(content),
                                req.text("httpVersion") + " " + resp.text("httpVersion"),
                                entry.has("_webSocketMessages"), entry.text("startedDateTime"),
                                entry.get("time")?.asDouble?.coerceAtLeast(0.0)?.also { require(it.isFinite() && it < Long.MAX_VALUE) }?.toLong() ?: 0,
                                content?.text("mimeType").orEmpty(), decoded = true))
                        }
                        json.endArray()
                    }
                    else -> value(json, keep = false)
                }
            }
            json.endObject(); require(entries && version == "1.2") { "Expected HAR 1.2 log.entries" }
        }

        private fun postmanItems(json: JsonReader, depth: Int) {
            require(depth <= MAX_DEPTH) { "Postman folder depth exceeds 24" }
            json.beginArray()
            while (json.hasNext()) {
                var req: JsonElement? = null; var responses: JsonElement? = null; var folder = false
                var streamedResponses = false; var exampleCount = 0
                val names = HashSet<String>(); json.beginObject()
                while (json.hasNext()) {
                    val name = json.nextName(); require(name.length <= 256 && names.add(name) && names.size <= 256)
                    when (name) {
                        "item" -> { folder = true; postmanItems(json, depth + 1) }
                        "request" -> req = value(json)
                        "response" -> {
                            val parent = req
                            if (parent == null) responses = value(json) else {
                                streamedResponses = true; json.beginArray()
                                while (json.hasNext()) {
                                    val response = value(json).asJsonObject
                                    add(postman(response.get("originalRequest") ?: parent, response)); exampleCount++
                                }
                                json.endArray()
                            }
                        }
                        else -> value(json, keep = false)
                    }
                }
                json.endObject()
                require(!(folder && req != null)) { "Ambiguous Postman item" }
                if (req != null) {
                    if (streamedResponses) {
                        if (exampleCount == 0) add(postman(req, null))
                    } else {
                        val examples = responses?.asJsonArray
                        if (examples == null || examples.size() == 0) add(postman(req, null))
                        else for (example in examples) {
                            val response = example.asJsonObject
                            add(postman(response.get("originalRequest") ?: req, response))
                        }
                    }
                }
            }
            json.endArray()
        }

        private fun postman(request: JsonElement, response: JsonObject?): ProxyExchange {
            val req = if (request.isJsonPrimitive) JsonObject().apply { addProperty("url", request.asString) } else request.asJsonObject
            val url = req.get("url") ?: error("Missing Postman URL")
            val address = if (url.isJsonPrimitive) url.asString else url.asJsonObject.let { obj ->
                obj.text("raw").ifEmpty {
                    fun parts(key: String, separator: String): String = obj.get(key)?.let {
                        if (it.isJsonArray) it.asJsonArray.joinToString(separator) { part -> part.asString } else it.asString
                    }.orEmpty()
                    val query = obj.getAsJsonArray("query")?.filter { !it.asJsonObject.disabled() }?.joinToString("&") {
                        val item = it.asJsonObject; form(item.text("key")) + "=" + form(item.text("value"))
                    }.orEmpty()
                    obj.text("protocol").ifEmpty { "https" } + "://" + parts("host", ".") +
                        obj.text("port").let { if (it.isEmpty()) "" else ":$it" } + "/" + parts("path", "/") +
                        if (query.isEmpty()) "" else "?$query"
                }
            }
            val body = req.getAsJsonObject("body")
            var mime = ""
            val bytes = when (body?.text("mode")) {
                null, "", "raw" -> body(body, "raw")
                "urlencoded" -> {
                    mime = "application/x-www-form-urlencoded"
                    body.getAsJsonArray("urlencoded").filter { !it.asJsonObject.disabled() }.joinToString("&") {
                        val item = it.asJsonObject; form(item.text("key")) + "=" + form(item.text("value"))
                    }.toByteArray(Charsets.UTF_8).also { require(it.size <= PlainHttpRequest.MAX_BODY) }
                }
                "formdata" -> {
                    val boundary = "t4xsuite-import-boundary"
                    mime = "multipart/form-data; boundary=$boundary"
                    val out = ByteArrayOutputStream()
                    fun append(text: String) {
                        val bytes = text.toByteArray(Charsets.UTF_8)
                        require(out.size() + bytes.size <= PlainHttpRequest.MAX_BODY)
                        out.write(bytes)
                    }
                    for (field in body.getAsJsonArray("formdata")) {
                        val item = field.asJsonObject
                        if (item.disabled()) continue
                        require(item.text("type") in setOf("", "text")) { "Postman file bodies cannot be imported offline" }
                        val name = item.text("key"); val text = item.text("value")
                        require(name.all { it.code in 32..126 && it != '"' && it != '\\' } && !text.contains(boundary))
                        append("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$text\r\n")
                    }
                    append("--$boundary--\r\n"); out.toByteArray()
                }
                "graphql" -> {
                    mime = "application/json"
                    val graphql = body.getAsJsonObject("graphql")
                    val document = JsonObject().apply { addProperty("query", graphql.text("query")) }
                    val variables = graphql.text("variables")
                    if (variables.isNotBlank()) JsonReader(variables.reader()).use { json ->
                        json.strictness = Strictness.STRICT
                        val parsed = value(json)
                        require(parsed.isJsonObject && json.peek() == JsonToken.END_DOCUMENT)
                        document.add("variables", parsed)
                    }
                    document.toString().toByteArray(Charsets.UTF_8).also { require(it.size <= PlainHttpRequest.MAX_BODY) }
                }
                else -> error("Postman file bodies cannot be imported offline")
            }
            val requestHeaders = headers(req, "header").toMutableList()
            if (mime.startsWith("multipart/")) requestHeaders.removeAll { it.first.equals("Content-Type", true) }
            if (mime.isNotEmpty() && requestHeaders.none { it.first.equals("Content-Type", true) }) requestHeaders += "Content-Type" to mime
            return exchange(req.text("method").ifEmpty { "GET" }, address, requestHeaders, bytes,
                response?.int("code") ?: 0, response?.text("status").orEmpty(), response?.let { headers(it, "header") }.orEmpty(),
                body(response, "body"), "", false, "", 0, "", decoded = true)
        }

        fun xml(input: InputStream): List<ProxyExchange> {
            val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = false; isValidating = false }
            val features = listOf(XMLConstants.FEATURE_SECURE_PROCESSING to true,
                "http://apache.org/xml/features/disallow-doctype-decl" to true,
                "http://xml.org/sax/features/external-general-entities" to false,
                "http://xml.org/sax/features/external-parameter-entities" to false,
                "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false)
            features.forEach { (name, enabled) -> runCatching { factory.setFeature(name, enabled) } }
            val parser = factory.newSAXParser().xmlReader
            features.forEach { (name, enabled) -> runCatching { parser.setFeature(name, enabled) } }
            val handler = object : DefaultHandler2() {
                var depth = 0; var field = ""; var encoded = false; var text = StringBuilder()
                var request: ByteArray? = null; var response: ByteArray? = null; var url = ""; var time = ""
                var seen = HashSet<String>()
                override fun startDTD(name: String?, publicId: String?, systemId: String?) { throw SAXException("DOCTYPE forbidden") }
                override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException("External entity forbidden")
                override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?): InputSource = throw SAXException("External entity forbidden")
                override fun error(e: SAXParseException) { throw e }
                override fun fatalError(e: SAXParseException) { throw e }
                override fun warning(e: SAXParseException) { throw e }
                override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                    checkpoint(); require(++depth <= MAX_DEPTH)
                    when (depth) {
                        1 -> require(qName == "items") { "Expected Burp items" }
                        2 -> {
                            require(qName == "item"); request = null; response = null; url = ""; time = ""; seen = HashSet()
                        }
                        3 -> {
                            field = qName; text = StringBuilder(); require(seen.add(field) && seen.size <= 256)
                            val base64 = attributes.getValue("base64")
                            require(base64 == null || base64 == "true" || base64 == "false")
                            encoded = base64 == "true"
                        }
                        else -> error("Nested Burp field")
                    }
                }
                override fun characters(ch: CharArray, start: Int, length: Int) {
                    checkpoint()
                    if (depth == 3) { require(text.length + length <= 2 * MAX_TOKEN); text.append(ch, start, length) }
                }
                override fun endElement(uri: String?, localName: String?, qName: String) {
                    if (depth == 3) {
                        fun wire(): ByteArray = if (encoded) decode64(text.toString(), MAX_WIRE) else {
                            require(text.all { it.code <= 255 }) { "Non-byte Burp wire text" }
                            text.toString().toByteArray(Charsets.ISO_8859_1).also { require(it.size <= MAX_WIRE) }
                        }
                        when (field) {
                            "request" -> request = wire()
                            "response" -> response = wire()
                            "url" -> { require(text.length <= PlainHttpRequest.MAX_HEAD); url = text.toString() }
                            "time" -> time = text.toString().take(128)
                        }
                        text = StringBuilder()
                    } else if (depth == 2) {
                        add(rawExchange(request ?: error("Missing Burp request"), response, url, time, allowHttp2 = true))
                    }
                    depth--
                }
            }
            // Mandatory portable backstop: fail closed if a parser cannot install the lexical handler.
            parser.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
            parser.contentHandler = handler; parser.entityResolver = handler; parser.errorHandler = handler
            // Bound markup/attribute/entity tokens before SAX allocates them. CDATA and comments may
            // span a whole bounded body; ordinary tags stay within the existing HTTP header budget.
            val lexical = object : FilterInputStream(input) {
                var markup = false; var quote = 0; var length = 0; var textLength = 0; var tail = 0
                var mode = ""; var prefix = StringBuilder()
                private fun scan(b: Int) {
                    if (b < 0) return
                    if (!markup) {
                        if (b == 60) { markup = true; quote = 0; length = 0; mode = ""; prefix = StringBuilder(); textLength = 0 }
                        else { require(++textLength <= 2 * MAX_TOKEN) { "XML text too large" }; return }
                    }
                    require(++length <= 2 * MAX_TOKEN) { "XML token too large" }
                    tail = ((tail shl 8) or b) and 0xffffff
                    if (prefix.length < 9) {
                        prefix.append(b.toChar())
                        if (prefix.length == 4 && prefix.toString() == "<!--") mode = "comment"
                        if (prefix.length == 9 && prefix.toString() == "<![CDATA[") mode = "cdata"
                    }
                    if (mode.isNotEmpty()) {
                        if (mode == "comment" && tail == 0x2d2d3e || mode == "cdata" && tail == 0x5d5d3e) markup = false
                    } else {
                        require(length <= PlainHttpRequest.MAX_HEAD) { "XML tag too large" }
                        if (quote != 0) { if (b == quote) quote = 0 }
                        else if (b == 34 || b == 39) quote = b
                        else if (b == 62) markup = false
                    }
                }
                override fun read(): Int = `in`.read().also(::scan)
                override fun read(b: ByteArray, off: Int, len: Int): Int = `in`.read(b, off, len).also { n ->
                    checkpoint()
                    for (i in off until off + maxOf(n, 0)) scan(b[i].toInt() and 255)
                }
            }
            parser.parse(InputSource(lexical))
            return history.snapshot()
        }

        fun transcript(input: InputStream): List<ProxyExchange> {
            var block = ByteArrayOutputStream()
            var protectedUntil = 0
            fun separatorIsBody(): Boolean {
                if (block.size() < protectedUntil) return true
                val bytes = block.toByteArray()
                val request = runCatching { raw(bytes) }.getOrNull() ?: return false
                val framed = request.headers.any { it.first.equals("Content-Length", true) || it.first.equals("Transfer-Encoding", true) }
                val length = if (framed) try { entity(request, prefix = true).consumed }
                    catch (e: IncompleteBody) { protectedUntil = request.offset + e.needed; return true } else null
                val text = request.body.toString(Charsets.ISO_8859_1)
                val offset = if (length != null) length else if (text.startsWith("HTTP/1.")) 0
                    else Regex("(?:\\r?\\n)(?=HTTP/1\\.[01] [1-5][0-9]{2})").find(text)?.range?.last?.plus(1) ?: return false
                var start = request.offset + offset
                while (start < bytes.size && bytes[start] in byteArrayOf(10, 13)) start++
                val response = if (start < bytes.size) runCatching { raw(bytes.copyOfRange(start, bytes.size)) }.getOrNull() else null
                if (response != null) try { entity(response, prefix = true) }
                    catch (e: IncompleteBody) { protectedUntil = start + response.offset + e.needed; return true }
                return bytes.size < protectedUntil
            }
            fun finish() {
                val bytes = block.toByteArray()
                if (bytes.any { it != 10.toByte() && it != 13.toByte() }) {
                    var start = 0
                    while (start < bytes.size && bytes[start] in byteArrayOf(10, 13)) start++
                    val message = bytes.copyOfRange(start, bytes.size)
                    val request = raw(message)
                    val framed = request.headers.any { it.first.equals("Content-Length", true) || it.first.equals("Transfer-Encoding", true) }
                    val length = if (framed) entity(request, prefix = true).consumed else null
                    val tail = message.copyOfRange(request.offset, message.size)
                    val split = if (length != null) length else {
                        val wire = tail.toString(Charsets.ISO_8859_1)
                        if (wire.startsWith("HTTP/1.")) 0 else Regex("(?:\\r?\\n)(?=HTTP/1\\.[01] [1-5][0-9]{2})").find(wire)?.range?.last?.plus(1) ?: tail.size
                    }
                    require(split in 0..tail.size)
                    var responseStart = request.offset + split
                    while (responseStart < message.size && message[responseStart] in byteArrayOf(10, 13)) responseStart++
                    val response = if (responseStart == message.size) null else message.copyOfRange(responseStart, message.size).let { bytes ->
                        val parsed = raw(bytes)
                        val framed = parsed.headers.any { it.first.equals("Content-Length", true) || it.first.equals("Transfer-Encoding", true) }
                        if (!framed) bytes else {
                            val end = parsed.offset + entity(parsed, prefix = true).consumed
                            require(end in parsed.offset..bytes.size && bytes.copyOfRange(end, bytes.size).all { it == 10.toByte() || it == 13.toByte() })
                            bytes.copyOfRange(0, end)
                        }
                    }
                    add(rawExchange(message.copyOfRange(0, request.offset + split), response))
                }
                block = ByteArrayOutputStream(); protectedUntil = 0
            }
            while (true) {
                checkpoint()
                val line = ByteArrayOutputStream()
                while (true) {
                    val b = input.read(); if (b < 0) break
                    line.write(b); require(line.size() <= MAX_WIRE)
                    if (b == 10) break
                }
                if (line.size() == 0) break
                val bytes = line.toByteArray()
                if (block.size() == 0 && bytes.all { it == 10.toByte() || it == 13.toByte() }) continue
                if (bytes.toString(Charsets.ISO_8859_1).trimEnd('\r', '\n') in setOf("===", "---") && !separatorIsBody()) finish()
                else { require(block.size() + bytes.size <= 2 * MAX_WIRE); block.write(bytes) }
            }
            finish(); require(records > 0) { "No HTTP requests" }
            return history.snapshot()
        }
    }

    private fun JsonObject.text(name: String): String = get(name)?.takeUnless { it.isJsonNull }?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "Expected string: $name" }; it.asString
    }.orEmpty()
    private fun JsonObject.int(name: String): Int = get(name)?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber); it.asBigDecimal.intValueExact()
    } ?: error("Missing $name")
    private fun JsonObject.disabled(): Boolean = get("disabled")?.asBoolean ?: false
    private fun headers(obj: JsonObject, key: String = "headers"): List<Pair<String, String>> =
        obj.getAsJsonArray(key)?.filter { !it.asJsonObject.disabled() }?.map {
            val header = it.asJsonObject
            header.text(if (key == "header") "key" else "name") to header.text("value")
        }.orEmpty().also { require(it.size <= 100) { "Too many headers" } }
    private fun form(text: String) = java.net.URLEncoder.encode(text, "UTF-8")
    private fun decode64(text: String, limit: Int): ByteArray {
        require(text.length <= ((limit + 2) / 3) * 4 + PlainHttpRequest.MAX_HEAD)
        val compact = text.filterNot { it == ' ' || it == '\t' || it == '\r' || it == '\n' }
        return Base64.getDecoder().decode(compact).also { require(it.size <= limit) { "Imported body too large" } }
    }
    private fun body(obj: JsonObject?, key: String = "text"): ByteArray {
        val text = obj?.text(key).orEmpty()
        val encoding = obj?.text("encoding").orEmpty()
        require(encoding.isEmpty() || encoding.equals("base64", true)) { "Unsupported body encoding" }
        return if (encoding.isNotEmpty()) decode64(text, PlainHttpRequest.MAX_BODY)
        else text.toByteArray(Charsets.UTF_8).also { require(it.size <= PlainHttpRequest.MAX_BODY) { "Imported body too large" } }
    }

    private data class Raw(val line: String, val headers: List<Pair<String, String>>, val body: ByteArray, val offset: Int)
    private class IncompleteBody(val needed: Int) : IllegalArgumentException("Incomplete HTTP body")
    private data class Entity(val bytes: ByteArray, val consumed: Int)
    private fun entity(message: Raw, prefix: Boolean = false): Entity {
        val lengths = message.headers.filter { it.first.equals("Content-Length", true) }
        val transfers = message.headers.filter { it.first.equals("Transfer-Encoding", true) }
        require(lengths.size <= 1 && transfers.size <= 1 && !(lengths.isNotEmpty() && transfers.isNotEmpty())) { "Ambiguous HTTP framing" }
        val bytes = message.body
        val result = if (transfers.isEmpty()) {
            val size = if (lengths.isEmpty()) bytes.size else lengths.single().second.let {
                require(it.isNotEmpty() && it.all { c -> c in '0'..'9' })
                it.toIntOrNull() ?: error("Invalid Content-Length")
            }
            require(size <= PlainHttpRequest.MAX_BODY)
            if (bytes.size < size) throw IncompleteBody(size)
            Entity(bytes.copyOfRange(0, size), size)
        } else {
            require(transfers.single().second.equals("chunked", true)) { "Unsupported Transfer-Encoding" }
            var cursor = 0; var metadata = 0
            val out = ByteArrayOutputStream()
            fun line(): String {
                val start = cursor
                while (cursor + 1 < bytes.size && !(bytes[cursor] == 13.toByte() && bytes[cursor + 1] == 10.toByte())) {
                    cursor++; require(metadata + cursor - start <= PlainHttpRequest.MAX_HEAD)
                }
                if (cursor + 1 >= bytes.size) throw IncompleteBody(bytes.size + 1)
                val text = bytes.copyOfRange(start, cursor).toString(Charsets.ISO_8859_1)
                cursor += 2; metadata += cursor - start
                require(metadata <= PlainHttpRequest.MAX_HEAD && text.all { it.code in 32..126 || it == '\t' })
                return text
            }
            while (true) {
                checkpoint()
                val sizeText = line().substringBefore(';')
                require(sizeText.isNotEmpty() && sizeText.length <= 8 && sizeText.all { it in "0123456789abcdefABCDEF" })
                val size = sizeText.toLong(16)
                require(size <= PlainHttpRequest.MAX_BODY - out.size()) { "Imported body too large" }
                if (size == 0L) {
                    while (true) {
                        val trailer = line(); if (trailer.isEmpty()) break
                        require(token.matches(trailer.substringBefore(':')) && ':' in trailer)
                    }
                    break
                }
                val end = cursor + size.toInt()
                if (bytes.size < end + 2) throw IncompleteBody(end + 2)
                require(bytes[end] == 13.toByte() && bytes[end + 1] == 10.toByte()) { "Invalid HTTP chunk" }
                out.write(bytes, cursor, size.toInt()); cursor = end + 2
            }
            Entity(out.toByteArray(), cursor)
        }
        require(prefix || result.consumed == bytes.size) { "Trailing HTTP body bytes" }
        return result
    }
    private fun raw(bytes: ByteArray): Raw {
        require(bytes.size <= 2 * MAX_WIRE)
        // Search only the bounded header prefix; body bytes never pass through a Unicode decoder.
        val prefix = bytes.copyOfRange(0, minOf(bytes.size, PlainHttpRequest.MAX_HEAD + 4)).toString(Charsets.ISO_8859_1)
        val crlf = prefix.indexOf("\r\n\r\n")
        val lf = prefix.indexOf("\n\n")
        val split = if (crlf >= 0 && (lf < 0 || crlf < lf)) crlf else lf
        require(split in 1..PlainHttpRequest.MAX_HEAD) { "Missing/oversized HTTP headers" }
        val offset = split + if (split == crlf) 4 else 2
        val lines = prefix.substring(0, split).split(Regex("\r?\n"))
        require(lines.size <= 101)
        val headers = lines.drop(1).map {
            val colon = it.indexOf(':'); require(colon > 0)
            it.substring(0, colon) to it.substring(colon + 1).trim()
        }
        return Raw(lines.first(), headers, bytes.copyOfRange(offset, bytes.size), offset)
    }

    private fun rawExchange(request: ByteArray, response: ByteArray?, url: String = "", time: String = "", allowHttp2: Boolean = false): ProxyExchange {
        val req = raw(request)
        val line = req.line.split(' ')
        require(line.size == 3 && Regex(if (allowHttp2) "HTTP/(?:1\\.[01]|2(?:\\.0)?)" else "HTTP/1\\.[01]").matches(line[2])) { "Invalid HTTP request line" }
        require(line[1].startsWith('/') || line[1].startsWith("http://") || line[1].startsWith("https://")) { "Invalid HTTP request target" }
        val host = req.headers.singleOrNull { it.first.equals("Host", true) }?.second.orEmpty()
        val address = if (line[1].startsWith("http://") || line[1].startsWith("https://")) line[1]
            else if (url.isNotEmpty()) url else "http://$host${line[1]}"
        val resp = response?.takeIf { it.isNotEmpty() }?.let(::raw)
        val status = resp?.line?.split(' ', limit = 3)
        if (status != null) require(status.size >= 2 && Regex("HTTP/(?:1\\.[01]|2(?:\\.0)?)").matches(status[0]))
        return exchange(line[0], address, req.headers, entity(req).bytes, status?.get(1)?.toIntOrNull() ?: if (resp == null) 0 else error("Invalid status"),
            status?.getOrNull(2).orEmpty(), resp?.headers.orEmpty(), resp?.let { entity(it).bytes } ?: byteArrayOf(),
            line[2] + " " + status?.first().orEmpty(), false, time, 0, "", decoded = false)
    }

    private fun exchange(method: String, url: String, requestHeaders: List<Pair<String, String>>, requestBody: ByteArray,
                         status: Int, reason: String, responseHeaders: List<Pair<String, String>>, responseBody: ByteArray,
                         version: String, websocket: Boolean, time: String, elapsed: Long, mime: String, decoded: Boolean): ProxyExchange {
        checkpoint()
        require(token.matches(method) && !method.equals("CONNECT", true)) { "Invalid request method" }
        val uri = URI(url)
        require(uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null &&
            (uri.port == -1 || uri.port in 1..65535)) { "Invalid HTTP URL" }
        val address = uri.toASCIIString().substringBefore('#')
        require(address.length <= PlainHttpRequest.MAX_HEAD && time.length <= 128)
        require(status == 0 || status in 100..599)
        require(reason.all { it.code in 32..126 }) { "Invalid HTTP status text" }
        val strip = setOf("host", "content-length", "transfer-encoding", "connection", "proxy-connection", "keep-alive", "te", "trailer",
            "expect", "upgrade", "proxy-authorization") + if (decoded) setOf("content-encoding") else emptySet()
        fun clean(headers: List<Pair<String, String>>): List<Pair<String, String>> {
            require(headers.size <= 100)
            val connection = headers.filter { it.first.equals("Connection", true) }.flatMap { it.second.split(',') }
                .map { it.trim().lowercase(Locale.ROOT) }.toSet()
            return headers.filter { (name, value) ->
                require((token.matches(name) || name in setOf(":authority", ":method", ":path", ":scheme", ":status")) && name.length <= 256)
                require(value.all { it.code in 32..255 && it.code != 127 || it == '\t' }) { "Invalid HTTP header" }
                !name.startsWith(':') && name.lowercase(Locale.ROOT) !in strip + connection
            }
        }
        require(requestBody.size <= PlainHttpRequest.MAX_BODY && responseBody.size <= PlainHttpRequest.MAX_BODY)
        fun head(first: String, headers: List<Pair<String, String>>, suffix: String): String =
            (first + "\r\n" + headers.joinToString("") { "${it.first}: ${it.second}\r\n" } + suffix + "\r\n").also {
                require(it.length <= PlainHttpRequest.MAX_HEAD) { "Imported headers too large" }
            }
        val reqHead = head("${method.uppercase(Locale.ROOT)} $address HTTP/1.1", clean(requestHeaders),
            "Host: ${uri.rawAuthority}\r\nContent-Length: ${requestBody.size}\r\n")
        val wire = reqHead + requestBody.toString(Charsets.ISO_8859_1)
        require(PlainHttpRequest.parse(wire.toByteArray(Charsets.ISO_8859_1), uri.scheme.lowercase(Locale.ROOT)) != null) { "Invalid imported request" }
        val bodyless = method.equals("HEAD", true) || status in 100..199 || status == 204 || status == 304
        val bytes = if (bodyless) byteArrayOf() else responseBody
        val respHeaders = clean(responseHeaders).toMutableList()
        if (mime.isNotEmpty() && respHeaders.none { it.first.equals("Content-Type", true) }) respHeaders += "Content-Type" to mime
        // Validate a synthesized MIME header by the same rules as source headers.
        clean(respHeaders)
        val respHead = if (status == 0) "" else head("HTTP/1.1 $status $reason", respHeaders,
            if (status in 100..199 || status == 204) "" else "Content-Length: ${bytes.size}\r\n")
        val contentType = respHeaders.firstOrNull { it.first.equals("Content-Type", true) }?.second.orEmpty()
        val requestType = requestHeaders.firstOrNull { it.first.equals("Content-Type", true) }?.second.orEmpty()
        val protocol = when {
            websocket || status == 101 -> "WebSocket"
            contentType.substringBefore(';').trim().equals("text/event-stream", true) -> "SSE"
            listOf(contentType, requestType).any { it.trimStart().startsWith("application/grpc", true) } -> "gRPC"
            version.contains("HTTP/2", true) || version.equals("h2", true) -> "HTTP/2"
            else -> "HTTP/1.1"
        }
        return ProxyExchange(0, method.uppercase(Locale.ROOT), address, uri.scheme.equals("https", true), time,
            if (status == 0) ExchangeState.CAPTURED else ExchangeState.FORWARDED, status, wire, respHead, bytes,
            contentType, elapsed, protocol = protocol)
    }
}
