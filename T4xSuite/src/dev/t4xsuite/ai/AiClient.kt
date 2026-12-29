package dev.t4xsuite.ai

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.InputStream
import java.net.InetAddress
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

data class AiResult(val text: String, val messages: List<AiMessage>, val usage: AiUsage)

class AiClientException(message: String, cause: Throwable? = null) : IOException(message, cause)

private class AiHttpException(val status: Int, val responseBody: String, message: String) : IOException(message)

private const val AI_USER_AGENT = "T4xSuite-Android/1.6.0"

private data class NormalizedAiBase(val uri: URI, val key: String, val explicitlyResponses: Boolean)

private fun normalizeAiBase(baseUrl: String, allowInsecureHttp: Boolean): NormalizedAiBase {
    val raw = baseUrl.trim().trimEnd('/')
    val uri = try { URI(raw) } catch (_: Exception) { throw AiClientException("Invalid AI endpoint URL") }
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "https" && scheme != "http") throw AiClientException("AI endpoint must use HTTPS")
    if (scheme == "http" && !allowInsecureHttp) throw AiClientException("Cleartext HTTP AI endpoints are disabled")
    if (uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
        throw AiClientException("Invalid AI endpoint URL")
    }
    var path = uri.path.orEmpty().trimEnd('/')
    val explicitlyResponses = path.endsWith("/responses")
    listOf("/chat/completions", "/responses", "/messages").firstOrNull(path::endsWith)?.let { path = path.removeSuffix(it).trimEnd('/') }
    val normalized = URI(scheme, null, uri.host, uri.port, path, null, null)
    return NormalizedAiBase(normalized, normalized.toASCIIString(), explicitlyResponses)
}

private fun endpointUrl(base: NormalizedAiBase, suffix: String): URL {
    val path = base.uri.path.orEmpty().trimEnd('/')
    val finalPath = (if (path.isBlank()) "" else path) + "/" + suffix.trimStart('/')
    return URI(base.uri.scheme, null, base.uri.host, base.uri.port, finalPath, null, null).toURL()
}

/** Fetches provider model metadata without changing the chat client state. */
fun fetchModels(
    protocol: AiProtocol,
    baseUrl: String,
    apiKey: String,
    allowInsecureHttp: Boolean = false,
): List<AiModelSpec> {
    if (apiKey.isBlank()) throw AiClientException("API key is required to fetch models")
    val endpoint = try {
        modelEndpointUrl(protocol, baseUrl, allowInsecureHttp)
    } catch (error: Throwable) {
        throw AiClientException(scrubAiApiKey(error.message ?: error.javaClass.simpleName, apiKey))
    }
    var connection: HttpURLConnection? = null
    try {
        connection = (endpoint.openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = AiClient.CONNECT_TIMEOUT_MS
            readTimeout = AiClient.READ_TIMEOUT_MS
            requestMethod = "GET"
            doOutput = false
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", AI_USER_AGENT)
            setRequestProperty("Accept", "application/json")
            when (protocol) {
                AiProtocol.OPENAI, AiProtocol.OPENAI_COMPATIBLE -> setRequestProperty("Authorization", "Bearer $apiKey")
                AiProtocol.ANTHROPIC -> {
                    setRequestProperty("x-api-key", apiKey)
                    setRequestProperty("anthropic-version", AiClient.ANTHROPIC_VERSION)
                }
            }
        }
        val status = connection.responseCode
        if (status !in 200..299) {
            val body = connection.errorStream?.use { it.reader(StandardCharsets.UTF_8).readBounded(AiClient.MAX_ERROR_CHARS) }.orEmpty()
            throw AiClientException("AI models endpoint returned HTTP $status${if (body.isBlank()) "" else ": $body"}")
        }
        val body = connection.inputStream.use { it.reader(StandardCharsets.UTF_8).readJsonDocument(AiClient.MAX_RESPONSE_CHARS) }
        val parsed = parseFetchedModels(JsonParser.parseString(body), protocol)
        if (parsed.isEmpty()) throw AiClientException("AI models endpoint returned no models")
        return parsed
    } catch (error: Throwable) {
        if (error is AiClientException) {
            throw AiClientException(scrubAiApiKey(error.message ?: "AI model fetch failed", apiKey))
        }
        throw AiClientException(scrubAiApiKey(error.message ?: error.javaClass.simpleName, apiKey))
    } finally {
        connection?.disconnect()
    }
}

private fun modelEndpointUrl(protocol: AiProtocol, baseUrl: String, allowInsecureHttp: Boolean): URL {
    val base = normalizeAiBase(baseUrl, allowInsecureHttp)
    return endpointUrl(base, "models")
}

private fun parseFetchedModels(root: JsonElement, protocol: AiProtocol): List<AiModelSpec> {
    val items = when {
        root.isJsonArray -> root.asJsonArray
        root.isJsonObject -> root.asJsonObject.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
        else -> null
    } ?: return emptyList()
    val models = LinkedHashMap<String, AiModelSpec>()
    items.forEach { item ->
        if (!item.isJsonObject) return@forEach
        val obj = item.asJsonObject
        val id = obj.get("id")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString?.trim().orEmpty()
        if (id.isBlank()) return@forEach
        val label = listOf("display_name", "name").asSequence()
            .mapNotNull { key -> obj.get(key)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString?.trim() }
            .firstOrNull { it.isNotBlank() }
            ?: deriveModelLabel(id)
        val context = listOf("context_length", "context_window").asSequence()
            .mapNotNull { key -> obj.get(key)?.let { runCatching { it.asInt }.getOrNull() } }
            .firstOrNull { it > 0 }
            ?: if (protocol == AiProtocol.ANTHROPIC && id.startsWith("claude", true)) 200_000 else 128_000
        models.putIfAbsent(id, AiModelSpec(id, label, context.coerceIn(1, 10_000_000)))
    }
    return models.values.sortedWith(compareBy<AiModelSpec> { it.label.lowercase(Locale.ROOT) }.thenBy { it.id })
}

private fun scrubAiApiKey(message: String, apiKey: String): String {
    var result = message
    if (apiKey.isNotEmpty()) {
        result = result.replace(apiKey, "[REDACTED]")
        val encoded = runCatching { URLEncoder.encode(apiKey, StandardCharsets.UTF_8.name()) }.getOrNull()
        if (!encoded.isNullOrEmpty() && encoded != apiKey) result = result.replace(encoded, "[REDACTED]")
    }
    return result.take(AiClient.MAX_ERROR_CHARS)
}

/** Direct, cancellable OpenAI-compatible / Anthropic client. Each instance executes one conversation. */
class AiClient(
    private val profile: AiProfile,
    private val modelId: String,
    private val bridge: AiAppDataBridge,
    private val appMd: String,
    private val agentMd: String = "",
    private val redactSecrets: Boolean = true,
    private val stripNoiseHeaders: Boolean = true,
    private val smartJunkFilter: Boolean = true,
) {
    private val cancelled = AtomicBoolean(false)
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)
    private val activeTlsSocket = AtomicReference<Socket?>(null)
    private val started = AtomicBoolean(false)
    private val messageIds = AtomicLong(System.currentTimeMillis())

    fun cancel() {
        cancelled.set(true)
        // Close the owned TLS socket before disconnect: JDK response stream
        // locks otherwise make disconnect wait for a blocking read.
        activeTlsSocket.getAndSet(null)?.let { runCatching { it.close() } }
        activeConnection.getAndSet(null)?.disconnect()
    }

    fun run(
        inputMessages: List<AiMessage>,
        onText: (String) -> Unit = {},
        onToolActivity: (toolName: String, summary: String) -> Unit = { _, _ -> },
    ): AiResult {
        check(started.compareAndSet(false, true)) { "This AI client has already been used" }
        val base = normalizeAiBase(profile.baseUrl, profile.allowInsecureHttp)
        val messages = AiContextBuilder.compactHistory(inputMessages, 40, 180_000).toMutableList()
        val allText = StringBuilder()
        var totalInput = 0
        var totalOutput = 0
        var totalCache = 0
        var estimated = false
        var toolRounds = 0

        try {
            checkCancelled()
            // Resolve only the latest user prompt, never refetch earlier mentions.
            val latestUser = messages.indexOfLast { it.role.equals("user", true) }
            if (latestUser >= 0) messages[latestUser] = injectMentionContext(listOf(messages[latestUser])).single()
            while (true) {
                checkCancelled()
                val responseAndWire = when (profile.protocol) {
                    AiProtocol.OPENAI, AiProtocol.OPENAI_COMPATIBLE -> requestOpenAi(base, messages, onText, allText)
                    AiProtocol.ANTHROPIC -> anthropicRequest(messages).toString().let { wire ->
                        request(endpointUrl(base, "messages"), wire, onText, allText) to wire
                    }
                }
                val response = responseAndWire.first
                val wire = responseAndWire.second
                val usage = response.usage.let { current ->
                    if (current.estimated) current.copy(
                        inputTokens = AiContextBuilder.estimateTokens(wire),
                        outputTokens = AiContextBuilder.estimateTokens(response.text + response.calls.joinToString("") { it.argumentsJson }),
                    ) else current
                }
                totalInput += usage.inputTokens
                totalOutput += usage.outputTokens
                totalCache += usage.cacheReadTokens
                estimated = estimated || usage.estimated

                val assistant = AiMessage(nextId(), "assistant", response.text, toolCalls = response.calls)
                if (response.calls.isEmpty()) {
                    messages += assistant
                    val finalUsage = AiUsage(totalInput, totalOutput, totalCache, estimated)
                    return AiResult(allText.toString(), messages.toList(), finalUsage)
                }
                if (toolRounds >= MAX_TOOL_ROUNDS) {
                    messages += assistant.copy(toolCalls = emptyList())
                    val finalUsage = AiUsage(totalInput, totalOutput, totalCache, estimated)
                    return AiResult(allText.toString(), messages.toList(), finalUsage)
                }
                messages += assistant
                for (call in response.calls) {
                    checkCancelled()
                    val result = runTool(call, onToolActivity)
                    messages += AiMessage(nextId(), "tool", result, toolCallId = call.id, toolName = call.name)
                }
                toolRounds++
                val compacted = AiContextBuilder.compactHistory(messages, 40, 180_000)
                messages.clear()
                messages.addAll(compacted)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (cancelled.get()) throw CancellationException("AI request cancelled")
            val detail = scrub(error.message ?: error.javaClass.simpleName)
            // Do not retain provider/bridge exceptions as causes: their messages
            // may contain credentials even when the top-level message is safe.
            throw AiClientException(detail)
        } finally {
            activeConnection.getAndSet(null)?.disconnect()
        }
    }


    private fun injectMentionContext(input: List<AiMessage>): List<AiMessage> = input.map { message ->
        if (!message.role.equals("user", true)) return@map message
        val mentions = AiContextBuilder.parseMentions(message.content)
        if (mentions.isEmpty()) return@map message
        val context = AiContextBuilder.buildMentionContext(mentions, bridge, redactSecrets, stripNoiseHeaders, smartJunkFilter)
        if (context.isBlank()) message else message.copy(content = message.content + "\n\n[Selected T4xSuite context]\n" + context)
    }

    private fun openAiRequest(messages: List<AiMessage>): JsonObject = JsonObject().apply {
        addProperty("model", modelId)
        addProperty("stream", true)
        add("stream_options", JsonObject().apply { addProperty("include_usage", true) })
        add("messages", JsonArray().also { array ->
            if (appMd.isNotBlank()) array.add(JsonObject().apply { addProperty("role", "system"); addProperty("content", appMd) })
            if (agentMd.isNotBlank()) array.add(JsonObject().apply { addProperty("role", "system"); addProperty("content", agentMd) })
            messages.forEach { message ->
                val item = JsonObject().apply {
                    addProperty("role", message.role.lowercase(Locale.ROOT))
                    if (message.role.equals("tool", true)) {
                        addProperty("tool_call_id", message.toolCallId.orEmpty())
                        addProperty("content", message.content)
                    } else {
                        addProperty("content", message.content)
                        if (message.toolCalls.isNotEmpty()) add("tool_calls", JsonArray().also { calls ->
                            message.toolCalls.forEach { call ->
                                calls.add(JsonObject().apply {
                                    addProperty("id", call.id)
                                    addProperty("type", "function")
                                    add("function", JsonObject().apply {
                                        addProperty("name", call.name)
                                        addProperty("arguments", call.argumentsJson)
                                    })
                                })
                            }
                        })
                    }
                }
                array.add(item)
            }
        })
        add("tools", JsonArray().also { array ->
            AiContextBuilder.toolDefinitions().forEach { definition ->
                array.add(JsonObject().apply {
                    addProperty("type", "function")
                    add("function", JsonObject().apply {
                        addProperty("name", definition.name)
                        addProperty("description", definition.description)
                        add("parameters", AiContextBuilder.schemaObject(definition))
                    })
                })
            }
        })
    }

    private fun openAiResponsesRequest(messages: List<AiMessage>): JsonObject = JsonObject().apply {
        addProperty("model", modelId)
        addProperty("instructions", listOf(appMd, agentMd).filter { it.isNotBlank() }.joinToString("\n\n"))
        add("input", JsonArray().also { input ->
            messages.forEach { message ->
                when {
                    message.role.equals("user", true) -> input.add(JsonObject().apply {
                        addProperty("role", "user"); addProperty("content", message.content)
                    })
                    message.role.equals("assistant", true) -> {
                        if (message.content.isNotBlank()) input.add(JsonObject().apply {
                            addProperty("role", "assistant"); addProperty("content", message.content)
                        })
                        message.toolCalls.forEach { call -> input.add(JsonObject().apply {
                            addProperty("type", "function_call")
                            addProperty("call_id", call.id)
                            addProperty("name", call.name)
                            addProperty("arguments", call.argumentsJson)
                        }) }
                    }
                    message.role.equals("tool", true) -> input.add(JsonObject().apply {
                        addProperty("type", "function_call_output")
                        addProperty("call_id", message.toolCallId.orEmpty())
                        addProperty("output", message.content)
                    })
                    else -> Unit
                }
            }
        })
        add("tools", JsonArray().also { array ->
            AiContextBuilder.toolDefinitions().forEach { definition ->
                array.add(JsonObject().apply {
                    addProperty("type", "function")
                    addProperty("name", definition.name)
                    addProperty("description", definition.description)
                    add("parameters", AiContextBuilder.schemaObject(definition))
                })
            }
        })
        addProperty("stream", true)
        addProperty("store", false)
    }

    private fun preferResponses(base: NormalizedAiBase): Boolean {
        if (base.explicitlyResponses) return true
        return preferResponsesByBaseUrl[base.key] ?: (profile.protocol == AiProtocol.OPENAI)
    }

    private fun requestOpenAi(
        base: NormalizedAiBase,
        messages: List<AiMessage>,
        onText: (String) -> Unit,
        allText: StringBuilder,
    ): Pair<ProviderResponse, String> {
        val useResponses = preferResponses(base)
        val initialLength = allText.length
        val initialWire = (if (useResponses) openAiResponsesRequest(messages) else openAiRequest(messages)).toString()
        try {
            val response = request(endpointUrl(base, if (useResponses) "responses" else "chat/completions"), initialWire,
                onText, allText, responsesApi = useResponses)
            if (base.explicitlyResponses) preferResponsesByBaseUrl.putIfAbsent(base.key, true)
            return response to initialWire
        } catch (failure: AiHttpException) {
            if (allText.length != initialLength) throw failure
            val fallbackTo = when {
                profile.protocol == AiProtocol.OPENAI && useResponses && failure.status in setOf(404, 405, 501) -> false
                profile.protocol == AiProtocol.OPENAI_COMPATIBLE && !useResponses && failure.status in setOf(400, 404, 405) &&
                    listOf("chat_completions_disabled", "unsupported", "/responses").any { failure.responseBody.contains(it, true) } -> true
                else -> null
            } ?: throw failure
            preferResponsesByBaseUrl[base.key] = fallbackTo
            val fallbackWire = (if (fallbackTo) openAiResponsesRequest(messages) else openAiRequest(messages)).toString()
            val response = request(endpointUrl(base, if (fallbackTo) "responses" else "chat/completions"), fallbackWire,
                onText, allText, responsesApi = fallbackTo)
            return response to fallbackWire
        }
    }

    private fun anthropicRequest(messages: List<AiMessage>): JsonObject = JsonObject().apply {
        addProperty("model", modelId)
        addProperty("max_tokens", 4096)
        addProperty("stream", true)
        add("system", JsonArray().also { blocks ->
            if (appMd.isNotBlank()) blocks.add(cachedSystemBlock(appMd))
            if (agentMd.isNotBlank()) blocks.add(cachedSystemBlock(agentMd))
            messages.filter { it.role.equals("system", true) && it.content.isNotBlank() }.forEach { message ->
                blocks.add(JsonObject().apply { addProperty("type", "text"); addProperty("text", message.content) })
            }
        })
        add("messages", JsonArray().also { array ->
            messages.forEach { message ->
                when {
                    message.role.equals("system", true) -> Unit
                    message.role.equals("tool", true) -> appendAnthropicMessage(array, JsonObject().apply {
                        addProperty("role", "user")
                        add("content", JsonArray().also { content -> content.add(JsonObject().apply {
                            addProperty("type", "tool_result")
                            addProperty("tool_use_id", message.toolCallId.orEmpty())
                            addProperty("content", message.content)
                        }) })
                    })
                    else -> {
                        val blocks = JsonArray()
                        if (message.content.isNotEmpty()) blocks.add(JsonObject().apply { addProperty("type", "text"); addProperty("text", message.content) })
                        message.toolCalls.forEach { call ->
                            blocks.add(JsonObject().apply {
                                addProperty("type", "tool_use")
                                addProperty("id", call.id)
                                addProperty("name", call.name)
                                add("input", parseArguments(call.argumentsJson))
                            })
                        }
                        appendAnthropicMessage(array, JsonObject().apply {
                            addProperty("role", message.role.lowercase(Locale.ROOT))
                            add("content", if (blocks.size() == 1 && message.toolCalls.isEmpty()) blocks[0].asJsonObject.get("text") else blocks)
                        })
                    }
                }
            }
        })
        add("tools", JsonArray().also { array ->
            AiContextBuilder.toolDefinitions().forEach { definition ->
                array.add(JsonObject().apply {
                    addProperty("name", definition.name)
                    addProperty("description", definition.description)
                    add("input_schema", AiContextBuilder.schemaObject(definition))
                })
            }
        })
    }

    private fun cachedSystemBlock(text: String) = JsonObject().apply {
        addProperty("type", "text")
        addProperty("text", text)
        add("cache_control", JsonObject().apply { addProperty("type", "ephemeral") })
    }

    private fun appendAnthropicMessage(array: JsonArray, item: JsonObject) {
        val previous = array.lastOrNull()?.asJsonObject
        if (previous == null || previous.get("role") != item.get("role")) { array.add(item); return }
        fun blocks(content: JsonElement): JsonArray = if (content.isJsonArray) content.asJsonArray else JsonArray().apply {
            add(JsonObject().apply { addProperty("type", "text"); add("text", content) })
        }
        val combined = blocks(previous.get("content"))
        combined.addAll(blocks(item.get("content")))
        previous.add("content", combined)
    }

    private fun request(
        endpoint: URL,
        payload: String,
        onText: (String) -> Unit,
        allText: StringBuilder,
        responsesApi: Boolean = false,
    ): ProviderResponse {
        checkCancelled()
        val connection = (endpoint.openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "POST"
            doOutput = true
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", if (responsesApi) "application/json" else "application/json; charset=utf-8")
            setRequestProperty("Accept", if (responsesApi) "text/event-stream" else "text/event-stream, application/json")
            setRequestProperty("User-Agent", AI_USER_AGENT)
            when (profile.protocol) {
                AiProtocol.OPENAI, AiProtocol.OPENAI_COMPATIBLE -> setRequestProperty("Authorization", "Bearer ${profile.apiKey}")
                AiProtocol.ANTHROPIC -> {
                    setRequestProperty("x-api-key", profile.apiKey)
                    setRequestProperty("anthropic-version", ANTHROPIC_VERSION)
                }
            }
        }
        // Keep platform trust and hostname verification; no custom TLS overrides.
        if (connection is HttpsURLConnection) {
            connection.sslSocketFactory = TrackingTlsFactory(connection.sslSocketFactory)
        }
        activeConnection.set(connection)
        if (cancelled.get()) connection.disconnect()
        try {
            connection.outputStream.use { output -> output.write(payload.toByteArray(StandardCharsets.UTF_8)) }
            checkCancelled()
            val status = connection.responseCode
            if (status !in 200..299) {
                val body = connection.errorStream?.use { input ->
                    if (connection is HttpsURLConnection) input.reader(StandardCharsets.UTF_8).readBounded(MAX_ERROR_CHARS)
                    else {
                        val bytes = ByteArray(minOf(input.available(), MAX_ERROR_CHARS))
                        val count = if (bytes.isEmpty()) 0 else input.read(bytes)
                        String(bytes, 0, maxOf(0, count), StandardCharsets.UTF_8)
                    }
                }.orEmpty()
                throw AiHttpException(status, body, "AI endpoint returned HTTP $status${if (body.isBlank()) "" else ": $body"}")
            }
            val type = connection.contentType.orEmpty().lowercase(Locale.ROOT)
            val input = connection.inputStream
            val cancellable = if (connection is HttpsURLConnection) input else cleartextInput(input, connection.contentLengthLong)
            val reader = BufferedReader(InputStreamReader(cancellable, StandardCharsets.UTF_8))
            reader.mark(1024)
            var first = reader.read()
            var inspected = 1
            while (first >= 0 && first.toChar().isWhitespace() && inspected < 1024) { first = reader.read(); inspected++ }
            reader.reset()
            return if (first == '{'.code || type.contains("application/json") && !type.contains("event-stream")) {
                val body = reader.readJsonDocument(MAX_RESPONSE_CHARS)
                when {
                    responsesApi -> parseResponsesJson(JsonParser.parseString(body).asJsonObject, onText, allText)
                    profile.protocol == AiProtocol.OPENAI || profile.protocol == AiProtocol.OPENAI_COMPATIBLE -> parseOpenAiJson(JsonParser.parseString(body).asJsonObject, onText, allText)
                    else -> parseAnthropicJson(JsonParser.parseString(body).asJsonObject, onText, allText)
                }
            } else {
                when {
                    responsesApi -> readResponsesSse(reader, onText, allText)
                    profile.protocol == AiProtocol.OPENAI || profile.protocol == AiProtocol.OPENAI_COMPATIBLE -> readOpenAiSse(reader, onText, allText)
                    else -> readAnthropicSse(reader, onText, allText)
                }
            }
        } catch (error: Throwable) {
            if (cancelled.get()) throw CancellationException("AI request cancelled")
            throw error
        } finally {
            activeTlsSocket.getAndSet(null)?.let { runCatching { it.close() } }
            if (activeConnection.compareAndSet(connection, null)) connection.disconnect()
        }
    }

    /** Opt-in HTTP has no socket factory hook. Read only available decoded bytes
     * so disconnect never waits behind a stalled MeteredStream read. SSE uses its
     * protocol terminator (or Content-Length); incomplete streams time out at 60s. */
    private fun cleartextInput(input: InputStream, length: Long): InputStream = object : InputStream() {
        var remaining = length
        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 0xff
        }
        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            if (remaining == 0L) return -1
            val start = System.nanoTime()
            while (true) {
                checkCancelled()
                val available = input.available()
                if (available > 0) {
                    val read = input.read(bytes, offset, minOf(count, available))
                    if (remaining > 0 && read > 0) remaining -= read
                    return read
                }
                if (System.nanoTime() - start >= READ_TIMEOUT_MS * 1_000_000L) throw SocketTimeoutException("AI stream read timed out")
                Thread.sleep(20)
            }
        }
        override fun available(): Int = input.available()
    }

    /** Delegates all TLS construction to the platform unchanged; only retains
     * the connection-owned socket for cancellation. Never changes trust or names. */
    private inner class TrackingTlsFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        private fun track(socket: Socket): Socket {
            activeTlsSocket.set(socket)
            if (cancelled.get()) socket.close()
            return socket
        }
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(): Socket = track(delegate.createSocket())
        override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket = track(delegate.createSocket(socket, host, port, autoClose))
        override fun createSocket(host: String, port: Int): Socket = track(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = track(delegate.createSocket(host, port, local, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket = track(delegate.createSocket(host, port))
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = track(delegate.createSocket(host, port, local, localPort))
    }

    private fun readOpenAiSse(reader: BufferedReader, onText: (String) -> Unit, allText: StringBuilder): ProviderResponse {
        val state = OpenAiState()
        var event = StringBuilder()
        while (true) {
            checkCancelled()
            val line = reader.readBoundedLine(MAX_RESPONSE_CHARS) ?: break
            if (line.isEmpty()) {
                if (event.isNotEmpty()) {
                    val data = event.toString().trimEnd('\n')
                    event = StringBuilder()
                    if (data == "[DONE]") break
                    consumeOpenAiData(data, state, onText, allText)
                }
            } else if (line.startsWith("data:")) {
                event.append(line.substring(5).trimStart()).append('\n')
                require(event.length <= MAX_RESPONSE_CHARS) { "AI event is too large" }
            }
        }
        if (event.isNotEmpty()) {
            val data = event.toString().trimEnd('\n')
            if (data != "[DONE]") consumeOpenAiData(data, state, onText, allText)
        }
        checkCancelled()
        return state.result()
    }

    private fun consumeOpenAiData(data: String, state: OpenAiState, onText: (String) -> Unit, allText: StringBuilder) {
        if (data.isBlank()) return
        val root = runCatching { JsonParser.parseString(data).asJsonObject }.getOrElse { throw AiClientException("Malformed AI stream event") }
        if (root.has("error")) throw AiClientException("AI provider error: ${root.get("error")}")
        root.getAsJsonObjectOrNull("usage")?.let { state.readUsage(it) }
        val choices = root.getAsJsonArrayOrNull("choices") ?: return
        if (choices.size() == 0) return
        val first = choices[0].asJsonObject
        val delta = first.getAsJsonObjectOrNull("delta")
        val message = first.getAsJsonObjectOrNull("message")
        val content = delta?.get("content")?.takeUnless { it.isJsonNull }?.asStringOrNull()
            ?: message?.get("content")?.takeUnless { it.isJsonNull }?.asStringOrNull()
        if (!content.isNullOrEmpty()) {
            require(allText.length + content.length <= MAX_RESPONSE_CHARS) { "AI response is too large" }
            state.text.append(content)
            allText.append(content)
            onText(content)
        }
        val calls = delta?.getAsJsonArrayOrNull("tool_calls") ?: message?.getAsJsonArrayOrNull("tool_calls")
        calls?.forEach { item ->
            val call = item.asJsonObject
            val index = call.get("index")?.asIntOrNull() ?: state.calls.size
            require(index in 0 until MAX_TOOL_CALLS) { "Too many AI tool calls" }
            val slot = state.calls.getOrPut(index) { MutableToolCall() }
            call.get("id")?.asStringOrNull()?.let { require(slot.id.length + it.length <= 256) { "AI tool id is too long" }; slot.id.append(it) }
            call.getAsJsonObjectOrNull("function")?.let { function ->
                function.get("name")?.asStringOrNull()?.let { require(slot.name.length + it.length <= 128) { "AI tool name is too long" }; slot.name.append(it) }
                function.get("arguments")?.asStringOrNull()?.let { if (slot.arguments.length < MAX_TOOL_ARGUMENT_CHARS) slot.arguments.append(it.take(MAX_TOOL_ARGUMENT_CHARS - slot.arguments.length)) }
            }
        }
    }

    private fun parseOpenAiJson(root: JsonObject, onText: (String) -> Unit, allText: StringBuilder): ProviderResponse {
        if (root.has("error")) throw AiClientException("AI provider error: ${root.get("error")}")
        val state = OpenAiState()
        root.getAsJsonObjectOrNull("usage")?.let(state::readUsage)
        val choice = root.getAsJsonArrayOrNull("choices")?.firstOrNull()?.asJsonObject
        val message = choice?.getAsJsonObjectOrNull("message")
        val content = message?.get("content")?.asStringOrNull().orEmpty()
        if (content.isNotEmpty()) { state.text.append(content); allText.append(content); onText(content) }
        message?.getAsJsonArrayOrNull("tool_calls")?.forEachIndexed { index, item ->
            val call = item.asJsonObject
            val function = call.getAsJsonObjectOrNull("function")
            state.calls[index] = MutableToolCall(
                call.get("id")?.asStringOrNull().orEmpty(), function?.get("name")?.asStringOrNull().orEmpty(),
                function?.get("arguments")?.asStringOrNull().orEmpty(),
            )
        }
        return state.result()
    }

    private fun readResponsesSse(reader: BufferedReader, onText: (String) -> Unit, allText: StringBuilder): ProviderResponse {
        val state = ResponsesState()
        var eventName = ""
        var data = StringBuilder()
        var completed = false
        while (!completed) {
            checkCancelled()
            val line = reader.readBoundedLine(MAX_RESPONSE_CHARS) ?: break
            if (line.isEmpty()) {
                if (data.isNotEmpty()) completed = consumeResponsesEvent(eventName, data.toString().trimEnd('\n'), state, onText, allText)
                eventName = ""
                data = StringBuilder()
            } else if (line.startsWith("event:")) {
                eventName = line.substringAfter(':').trim()
            } else if (line.startsWith("data:")) {
                data.append(line.substringAfter(':').trimStart()).append('\n')
                require(data.length <= MAX_RESPONSE_CHARS) { "AI event is too large" }
            }
        }
        if (!completed && data.isNotEmpty()) consumeResponsesEvent(eventName, data.toString().trimEnd('\n'), state, onText, allText)
        checkCancelled()
        return state.result()
    }

    /** Returns true after a completed or failed response event. */
    private fun consumeResponsesEvent(
        eventName: String,
        data: String,
        state: ResponsesState,
        onText: (String) -> Unit,
        allText: StringBuilder,
    ): Boolean {
        if (data.isBlank() || data == "[DONE]") return data == "[DONE]"
        val root = runCatching { JsonParser.parseString(data).asJsonObject }
            .getOrElse { throw AiClientException("Malformed AI stream event") }
        val type = eventName.ifBlank { root.string("type").orEmpty() }
        if (type == "error" || type == "response.failed" || root.has("error")) {
            throw AiClientException("AI provider error: ${responsesErrorMessage(root)}")
        }
        when (type) {
            "response.output_text.delta" -> root.string("delta")?.let { state.appendText(it, onText, allText) }
            "response.output_item.added", "response.output_item.done" -> {
                val item = root.getAsJsonObjectOrNull("item")
                if (item != null) {
                    state.readOutputItem(item, root.get("output_index")?.asIntOrNull(), type.endsWith(".done"))
                }
            }
            "response.function_call_arguments.delta" -> {
                state.appendArguments(root.string("item_id"), root.get("output_index")?.asIntOrNull(), root.string("delta").orEmpty())
            }
            "response.function_call_arguments.done" -> {
                state.completeArguments(root.string("item_id"), root.get("output_index")?.asIntOrNull(), root.string("arguments"))
            }
            "response.completed" -> {
                val response = root.getAsJsonObjectOrNull("response") ?: root
                response.getAsJsonObjectOrNull("usage")?.let(state::readUsage)
                val outputText = StringBuilder()
                response.getAsJsonArrayOrNull("output")?.forEachIndexed { index, itemElement ->
                    if (!itemElement.isJsonObject) return@forEachIndexed
                    val item = itemElement.asJsonObject
                    state.readOutputItem(item, item.get("output_index")?.asIntOrNull() ?: index, replaceArguments = true)
                    state.outputText(item)?.let(outputText::append)
                }
                if (state.text.isEmpty() && outputText.isNotEmpty()) state.appendText(outputText.toString(), onText, allText)
                return true
            }
        }
        return false
    }

    private fun parseResponsesJson(root: JsonObject, onText: (String) -> Unit, allText: StringBuilder): ProviderResponse {
        if (root.has("error")) throw AiClientException("AI provider error: ${responsesErrorMessage(root)}")
        val state = ResponsesState()
        root.getAsJsonObjectOrNull("usage")?.let(state::readUsage)
        root.getAsJsonArrayOrNull("output")?.forEachIndexed { index, itemElement ->
            if (!itemElement.isJsonObject) return@forEachIndexed
            val item = itemElement.asJsonObject
            state.readOutputItem(item, item.get("output_index")?.asIntOrNull() ?: index, replaceArguments = true)
            state.outputText(item)?.let { state.appendText(it, onText, allText) }
        }
        return state.result()
    }

    private fun responsesErrorMessage(root: JsonObject): String {
        val responseError = root.getAsJsonObjectOrNull("response")?.getAsJsonObjectOrNull("error")
        val error = root.getAsJsonObjectOrNull("error") ?: responseError
        return error?.string("message") ?: root.string("message") ?: error?.toString() ?: root.toString()
    }

    private fun readAnthropicSse(reader: BufferedReader, onText: (String) -> Unit, allText: StringBuilder): ProviderResponse {
        val state = AnthropicState()
        val indexes = LinkedHashMap<Int, MutableToolCall>()
        var eventName = ""
        var data = StringBuilder()
        while (true) {
            checkCancelled()
            val line = reader.readBoundedLine(MAX_RESPONSE_CHARS) ?: break
            if (line.isEmpty()) {
                if (data.isNotEmpty()) consumeAnthropicEvent(eventName, data.toString().trimEnd('\n'), state, indexes, onText, allText)
                if (eventName == "message_stop") break
                eventName = ""
                data = StringBuilder()
            } else if (line.startsWith("event:")) {
                eventName = line.substringAfter(':').trim()
            } else if (line.startsWith("data:")) {
                data.append(line.substringAfter(':').trimStart()).append('\n')
                require(data.length <= MAX_RESPONSE_CHARS) { "AI event is too large" }
            }
        }
        if (data.isNotEmpty()) consumeAnthropicEvent(eventName, data.toString().trimEnd('\n'), state, indexes, onText, allText)
        checkCancelled()
        state.calls.putAll(indexes)
        return state.result()
    }

    private fun consumeAnthropicEvent(
        eventName: String,
        data: String,
        state: AnthropicState,
        calls: LinkedHashMap<Int, MutableToolCall>,
        onText: (String) -> Unit,
        allText: StringBuilder,
    ) {
        if (data.isBlank()) return
        val root = runCatching { JsonParser.parseString(data).asJsonObject }.getOrElse { throw AiClientException("Malformed AI stream event") }
        if (eventName == "error" || root.get("type")?.asStringOrNull() == "error") throw AiClientException("AI provider error: ${root.get("error")}")
        when (eventName.ifBlank { root.get("type")?.asStringOrNull().orEmpty() }) {
            "message_start" -> root.getAsJsonObjectOrNull("message")?.getAsJsonObjectOrNull("usage")?.let(state::readUsage)
            "content_block_start" -> {
                val index = root.get("index")?.asIntOrNull() ?: return
                val block = root.getAsJsonObjectOrNull("content_block") ?: return
                if (block.get("type")?.asStringOrNull() == "tool_use") {
                    require(calls.size < MAX_TOOL_CALLS) { "Too many AI tool calls" }
                    val input = block.get("input")
                    val initial = if (input == null || input.isJsonNull || input.isJsonObject && input.asJsonObject.size() == 0) "" else input.toString()
                    calls[index] = MutableToolCall(block.get("id")?.asStringOrNull().orEmpty(), block.get("name")?.asStringOrNull().orEmpty(), initial)
                }
            }
            "content_block_delta" -> {
                val index = root.get("index")?.asIntOrNull() ?: return
                val delta = root.getAsJsonObjectOrNull("delta") ?: return
                when (delta.get("type")?.asStringOrNull()) {
                    "text_delta" -> delta.get("text")?.asStringOrNull()?.let { text ->
                        require(allText.length + text.length <= MAX_RESPONSE_CHARS) { "AI response is too large" }
                        state.text.append(text); allText.append(text); onText(text)
                    }
                    "input_json_delta" -> delta.get("partial_json")?.asStringOrNull()?.let { partial ->
                        calls.getOrPut(index) { MutableToolCall() }.let { slot ->
                            if (slot.arguments.length < MAX_TOOL_ARGUMENT_CHARS) slot.arguments.append(partial.take(MAX_TOOL_ARGUMENT_CHARS - slot.arguments.length))
                        }
                    }
                }
            }
            "message_delta" -> root.getAsJsonObjectOrNull("usage")?.let(state::readUsage)
            else -> Unit
        }
    }

    private fun parseAnthropicJson(root: JsonObject, onText: (String) -> Unit, allText: StringBuilder): ProviderResponse {
        if (root.has("error")) throw AiClientException("AI provider error: ${root.get("error")}")
        val state = AnthropicState()
        root.getAsJsonObjectOrNull("usage")?.let(state::readUsage)
        root.getAsJsonArrayOrNull("content")?.forEachIndexed { index, blockElement ->
            val block = blockElement.asJsonObject
            when (block.get("type")?.asStringOrNull()) {
                "text" -> block.get("text")?.asStringOrNull()?.let { text -> state.text.append(text); allText.append(text); onText(text) }
                "tool_use" -> state.calls[index] = MutableToolCall(
                    block.get("id")?.asStringOrNull().orEmpty(), block.get("name")?.asStringOrNull().orEmpty(),
                    block.get("input")?.toString().orEmpty(),
                )
            }
        }
        return state.result()
    }

    private fun runTool(call: AiToolCall, activity: (String, String) -> Unit): String {
        val args = runCatching { JsonParser.parseString(call.argumentsJson).asJsonObject }
            .getOrElse { return "Tool error: invalid JSON arguments" }
        var resultLimit = 6_000
        val result = try {
            when (call.name) {
                "search_history" -> {
                    activity(call.name, "Searching History metadata")
                    val query = args.string("query").orEmpty().take(512)
                    val limit = args.int("limit")?.coerceIn(1, 60) ?: 20
                    val smart = smartJunkFilter || args.boolean("smart_junk_filter") == true
                    AiContextBuilder.formatCompactHistoryIndex(bridge.searchHistory(query, limit, smart).filterNot {
                        AiContextBuilder.isJunkHistoryEntry(it.method, it.host, it.path, it.mime, smart)
                    }, 25)
                }
                "get_history_exchange" -> {
                    activity(call.name, "Reading the selected History exchange")
                    val id = args.long("id") ?: return "Tool error: missing exchange id"
                    val part = args.string("part") ?: "both"
                    if (id < 0 || part !in listOf("request", "response", "both")) return "Tool error: invalid exchange selection"
                    resultLimit = (args.int("max_chars") ?: 6_000).coerceIn(1, 6_000)
                    bridge.readHistoryExchange(id, part, resultLimit, redactSecrets || args.boolean("redact_secrets") == true)
                }
                "get_repeater_tab" -> {
                    activity(call.name, "Reading the selected Repeater tab")
                    val tab = args.int("tab_number")
                    if (tab != null && tab !in 1..8) return "Tool error: invalid Repeater tab"
                    resultLimit = (args.int("max_chars") ?: 6_000).coerceIn(1, 6_000)
                    bridge.readRepeaterTab(tab, resultLimit, redactSecrets || args.boolean("redact_secrets") == true)
                }
                "get_paused_proxy" -> {
                    activity(call.name, "Reading the paused intercepted exchange")
                    resultLimit = (args.int("max_chars") ?: 4_000).coerceIn(1, 4_000)
                    bridge.readPausedProxy(resultLimit, redactSecrets || args.boolean("redact_secrets") == true)
                }
                "draft_to_repeater" -> {
                    activity(call.name, "Drafting a request in Repeater; it will not be sent")
                    val raw = args.string("raw_request") ?: return "Tool error: missing raw_request"
                    val https = args.boolean("is_https") ?: return "Tool error: missing is_https"
                    if (raw.length > 64 * 1024 || !Regex("^[A-Z]+ \\S+ HTTP/1\\.1\\r?\\n").containsMatchIn(raw)) {
                        return "Tool error: expected a bounded raw HTTP/1.1 request"
                    }
                    bridge.draftToRepeater(raw, https)
                }
                else -> return "Tool error: unsupported tool"
            }
        } catch (error: Throwable) {
            if (cancelled.get()) throw CancellationException("AI request cancelled")
            "Tool error: ${scrub(error.message ?: error.javaClass.simpleName)}"
        }
        val redacted = if (redactSecrets || args.boolean("redact_secrets") == true) AiContextBuilder.redactHeaders(result) else result
        val prepared = if (stripNoiseHeaders) AiContextBuilder.stripNoiseHeaders(redacted) else redacted
        return prepared.take(resultLimit)
    }

    private fun parseArguments(json: String): JsonElement = runCatching { JsonParser.parseString(json) }.getOrElse { JsonObject() }
    private fun nextId() = messageIds.incrementAndGet()
    private fun checkCancelled() { if (cancelled.get()) throw CancellationException("AI request cancelled") }

    private fun scrub(message: String): String {
        var result = message
        val key = profile.apiKey
        if (key.isNotEmpty()) {
            result = result.replace(key, "[REDACTED]", ignoreCase = false)
            val encoded = runCatching { URLEncoder.encode(key, StandardCharsets.UTF_8.name()) }.getOrNull()
            if (!encoded.isNullOrEmpty() && encoded != key) result = result.replace(encoded, "[REDACTED]", ignoreCase = false)
        }
        return result.take(MAX_ERROR_CHARS)
    }

    private data class ProviderResponse(val text: String, val calls: List<AiToolCall>, val usage: AiUsage)

    private class MutableToolCall(id: String = "", name: String = "", arguments: String = "") {
        val id = StringBuilder(id)
        val name = StringBuilder(name)
        val arguments = StringBuilder(arguments)
    }

    private inner class ResponsesState {
        val text = StringBuilder()
        val calls = LinkedHashMap<Int, MutableToolCall>()
        private val itemIndexes = HashMap<String, Int>()
        private var inputTokens = 0
        private var outputTokens = 0
        private var cacheReadTokens = 0
        private var sawUsage = false

        private fun slot(outputIndex: Int?, itemId: String?): MutableToolCall {
            val index = itemId?.let(itemIndexes::get) ?: outputIndex ?: calls.keys.maxOrNull()?.plus(1) ?: 0
            require(index >= 0) { "Invalid AI tool output index" }
            if (index !in calls) require(calls.size < MAX_TOOL_CALLS) { "Too many AI tool calls" }
            if (!itemId.isNullOrBlank()) itemIndexes[itemId] = index
            return calls.getOrPut(index) { MutableToolCall() }
        }

        fun readOutputItem(item: JsonObject, outputIndex: Int?, replaceArguments: Boolean) {
            when (item.string("type")) {
                "function_call" -> {
                    val itemId = item.string("id")
                    val call = slot(outputIndex, itemId)
                    item.string("call_id")?.takeIf { it.isNotBlank() }?.let {
                        require(it.length <= 256) { "AI tool id is too long" }
                        call.id.setLength(0); call.id.append(it)
                    }
                    if (call.id.isEmpty() && !itemId.isNullOrBlank()) call.id.append(itemId)
                    item.string("name")?.let { call.name.setLength(0); call.name.append(it.take(128)) }
                    item.get("arguments")?.takeUnless { it.isJsonNull }?.let { value ->
                        val arguments = value.asStringOrNull() ?: value.toString()
                        if (replaceArguments) {
                            call.arguments.setLength(0)
                            call.arguments.append(arguments.take(MAX_TOOL_ARGUMENT_CHARS))
                        } else if (call.arguments.isEmpty() && arguments.isNotBlank() && arguments != "{}") {
                            call.arguments.append(arguments.take(MAX_TOOL_ARGUMENT_CHARS))
                        }
                    }
                }
            }
        }

        fun appendArguments(itemId: String?, outputIndex: Int?, delta: String) {
            if (delta.isEmpty()) return
            val call = slot(outputIndex, itemId)
            require(call.arguments.length + delta.length <= MAX_TOOL_ARGUMENT_CHARS) { "AI tool arguments are too large" }
            call.arguments.append(delta)
        }

        fun completeArguments(itemId: String?, outputIndex: Int?, arguments: String?) {
            if (arguments == null) return
            val call = slot(outputIndex, itemId)
            call.arguments.setLength(0)
            call.arguments.append(arguments.take(MAX_TOOL_ARGUMENT_CHARS))
        }

        fun outputText(item: JsonObject): String? {
            if (item.string("type") != "message") return null
            val content = item.getAsJsonArrayOrNull("content") ?: return null
            return content.mapNotNull { element ->
                if (!element.isJsonObject) null else {
                    val block = element.asJsonObject
                    if (block.string("type") == "output_text") block.string("text") else null
                }
            }.joinToString("").takeIf { it.isNotEmpty() }
        }

        fun appendText(value: String, onText: (String) -> Unit, allText: StringBuilder) {
            if (value.isEmpty()) return
            require(allText.length + value.length <= MAX_RESPONSE_CHARS) { "AI response is too large" }
            text.append(value)
            allText.append(value)
            onText(value)
        }

        fun readUsage(usage: JsonObject) {
            inputTokens = usage.get("input_tokens")?.asIntOrNull() ?: inputTokens
            outputTokens = usage.get("output_tokens")?.asIntOrNull() ?: outputTokens
            usage.getAsJsonObjectOrNull("input_tokens_details")?.get("cached_tokens")?.asIntOrNull()?.let { cacheReadTokens = it }
            sawUsage = true
        }

        fun result() = ProviderResponse(text.toString(), calls.toSortedMap().values.map {
            AiToolCall(it.id.toString(), it.name.toString(), it.arguments.toString().ifBlank { "{}" })
        }, AiUsage(inputTokens, outputTokens, cacheReadTokens, !sawUsage))
    }

    private inner class OpenAiState {
        val text = StringBuilder()
        val calls = LinkedHashMap<Int, MutableToolCall>()
        var inputTokens = 0
        var outputTokens = 0
        var cacheReadTokens = 0
        var sawUsage = false
        fun readUsage(usage: JsonObject) {
            inputTokens = usage.get("prompt_tokens")?.asIntOrNull() ?: usage.get("input_tokens")?.asIntOrNull() ?: inputTokens
            outputTokens = usage.get("completion_tokens")?.asIntOrNull() ?: usage.get("output_tokens")?.asIntOrNull() ?: outputTokens
            (usage.getAsJsonObjectOrNull("prompt_tokens_details") ?: usage.getAsJsonObjectOrNull("input_tokens_details"))
                ?.get("cached_tokens")?.asIntOrNull()?.let { cacheReadTokens = it }
            sawUsage = true
        }
        fun result() = ProviderResponse(text.toString(), calls.toSortedMap().values.map {
            AiToolCall(it.id.toString(), it.name.toString(), it.arguments.toString().ifBlank { "{}" })
        }, AiUsage(inputTokens, outputTokens, cacheReadTokens, !sawUsage))
    }

    private inner class AnthropicState {
        val text = StringBuilder()
        val calls = LinkedHashMap<Int, MutableToolCall>()
        var inputTokens = 0
        var outputTokens = 0
        var cacheReadTokens = 0
        var sawUsage = false
        fun readUsage(usage: JsonObject) {
            usage.get("input_tokens")?.asIntOrNull()?.let { inputTokens = it }
            usage.get("output_tokens")?.asIntOrNull()?.let { outputTokens = it }
            usage.get("cache_read_input_tokens")?.asIntOrNull()?.let { cacheReadTokens = it }
            sawUsage = true
        }
        fun result() = ProviderResponse(text.toString(), calls.toSortedMap().values.map {
            AiToolCall(it.id.toString(), it.name.toString(), it.arguments.toString().ifBlank { "{}" })
        }, AiUsage(inputTokens, outputTokens, cacheReadTokens, !sawUsage))
    }

    private fun JsonObject.getAsJsonObjectOrNull(name: String): JsonObject? = get(name)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.getAsJsonArrayOrNull(name: String): JsonArray? = get(name)?.takeIf { it.isJsonArray }?.asJsonArray
    private fun JsonElement.asStringOrNull(): String? = runCatching { if (isJsonNull) null else asString }.getOrNull()
    private fun JsonElement.asIntOrNull(): Int? = runCatching { asInt }.getOrNull()
    private fun JsonElement.asLongOrNull(): Long? = runCatching { asLong }.getOrNull()
    private fun JsonObject.string(name: String): String? = get(name)?.asStringOrNull()
    private fun JsonObject.int(name: String): Int? = get(name)?.asIntOrNull()
    private fun JsonObject.long(name: String): Long? = get(name)?.asLongOrNull()
    private fun JsonObject.boolean(name: String): Boolean? = get(name)?.let { runCatching { it.asBoolean }.getOrNull() }

    companion object {
        private val preferResponsesByBaseUrl = ConcurrentHashMap<String, Boolean>()
        const val MAX_TOOL_ROUNDS = 4
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        const val ANTHROPIC_VERSION = "2023-06-01"
        private const val MAX_TOOL_CALLS = 16
        private const val MAX_TOOL_ARGUMENT_CHARS = 64 * 1024
        const val MAX_ERROR_CHARS = 4_000
        const val MAX_RESPONSE_CHARS = 1_000_000
    }
}

private fun java.io.Reader.readBounded(limit: Int): String {
    val output = StringBuilder(minOf(limit, 16 * 1024))
    val buffer = CharArray(4096)
    while (output.length < limit) {
        val count = read(buffer, 0, minOf(buffer.size, limit - output.length))
        if (count < 0) break
        output.append(buffer, 0, count)
    }
    return output.toString()
}

private fun BufferedReader.readBoundedLine(limit: Int): String? {
    val line = StringBuilder()
    while (true) {
        val char = read()
        if (char < 0) return if (line.isEmpty()) null else line.toString().trimEnd('\r')
        if (char == '\n'.code) return line.toString().trimEnd('\r')
        require(line.length < limit) { "AI event line is too large" }
        line.append(char.toChar())
    }
}

private fun java.io.Reader.readJsonDocument(limit: Int): String {
    val output = StringBuilder()
    var depth = 0
    var quoted = false
    var escaped = false
    while (output.length < limit) {
        val next = read()
        if (next < 0) break
        val char = next.toChar()
        output.append(char)
        if (quoted) {
            if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == '"') quoted = false
        } else when (char) {
            '"' -> quoted = true
            '{', '[' -> depth++
            '}', ']' -> { depth--; if (depth == 0) return output.toString() }
        }
    }
    throw AiClientException("Incomplete or oversized AI JSON response")
}
