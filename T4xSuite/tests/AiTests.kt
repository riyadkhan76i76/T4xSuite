package dev.t4xsuite.tests

import com.google.gson.JsonParser
import dev.t4xsuite.ai.AiAppDataBridge
import dev.t4xsuite.ai.AiClient
import dev.t4xsuite.ai.AiClientException
import dev.t4xsuite.ai.AiContextBuilder
import dev.t4xsuite.ai.AiMessage
import dev.t4xsuite.ai.AiModelSpec
import dev.t4xsuite.ai.AiProfile
import dev.t4xsuite.ai.AiProtocol
import dev.t4xsuite.ai.AiToolCall
import dev.t4xsuite.ai.HistorySummary
import dev.t4xsuite.ai.deriveModelLabel
import dev.t4xsuite.ai.fetchModels
import dev.t4xsuite.ai.parseModelSpecs
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

object AiTests {
    fun runAll(): Int {
        var passed = 0
        fun test(name: String, block: () -> Unit) {
            block()
            passed++
            println("PASS AI $name")
        }

        test("mentions, tool schemas and bundled guide") {
            val mentions = AiContextBuilder.parseMentions("@history @history#42 @repeater @repeater#3 @proxy test@history.com")
            check(mentions.map { it.kind } == listOf("history", "history", "repeater", "repeater", "proxy"))
            check(mentions[1].targetId == 42L && mentions[3].targetId == 3L)
            check(mentions.last().rawToken == "@proxy")
            check(AiContextBuilder.parseMentions("@HiStOrY#9 @REPEATER#8 @proxy, @repeater#9 @history#999999999999999999999").size == 3)
            val bridge = FakeBridge()
            val context = AiContextBuilder.buildMentionContext(mentions.take(1), bridge, true, true, true)
            check(context.contains("api.target.test/a | 200 | json"))
            check(bridge.indexCalls == 1 && bridge.exchangeCalls == 0)
            val definitions = AiContextBuilder.toolDefinitions()
            check(definitions.map { it.name } == listOf("search_history", "get_history_exchange", "get_repeater_tab", "get_paused_proxy", "draft_to_repeater"))
            check(definitions.all { JsonParser.parseString(it.parametersJson).isJsonObject })
            val guide = java.io.File("assets/ai/app.md").readText()
            for (required in listOf("@history#<id>", "@repeater#<1-8>", "search_history", "NEVER auto-sends")) check(required in guide)
        }

        test("junk filtering and duplicate compact History rows") {
            check(AiContextBuilder.DEFAULT_TRACKER_PATTERNS.size == 38)
            for (enabled in listOf(false, true)) check(AiContextBuilder.isJunkHistoryEntry("CONNECT", "x.test", "/", "", enabled))
            check(AiContextBuilder.isJunkHistoryEntry("OPTIONS", "api.test", "/", "", true))
            check(!AiContextBuilder.isJunkHistoryEntry("OPTIONS", "api.test", "/", "", false))
            check(AiContextBuilder.isJunkHistoryEntry("GET", "cdn.test", "/img%2Epng", "application/octet-stream", true))
            check(AiContextBuilder.isJunkHistoryEntry("GET", "sub.google-analytics.com", "/collect", "application/json", true))
            check(!AiContextBuilder.isJunkHistoryEntry("GET", "api.test", "/v1", "application/json", true))
            val rows = listOf(
                history(148, "/ping"), history(147, "/ping"), history(146, "/ping"),
                history(145, "/other"), history(144, "/tunnel", method = "CONNECT"),
            )
            val compact = AiContextBuilder.formatCompactHistoryIndex(rows, 25)
            check(compact.lines().size == 2 && compact.startsWith("#148 | GET | api.target.test/ping | 200 | json | 120B/45B (x3)")) { compact }
            check("CONNECT" !in compact)
        }

        test("header redaction, noise stripping, binary omission and bounded text") {
            val raw = "GET / HTTP/1.1\r\nHost: target.test\r\nAuthorization: Bearer secret\r\nCookie: sid=abc\r\nsec-fetch-site: same-origin\r\nAccept-Language: en\r\nX-Custom: keep\r\nContent-Type: application/json\r\n\r\nbody"
            val redacted = AiContextBuilder.redactHeaders(raw)
            check("Bearer secret" !in redacted && "sid=abc" !in redacted && "[REDACTED]" in redacted)
            val stripped = AiContextBuilder.stripNoiseHeaders(raw)
            check("GET / HTTP/1.1" in stripped && "Host: target.test" in stripped && "Content-Type: application/json" in stripped)
            check("X-Custom: keep" in stripped && "sec-fetch-site" !in stripped && "Accept-Language" !in stripped && stripped.endsWith("body"))
            check(AiContextBuilder.sanitizeBodyPreview(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47), "image/png", 50).contains("4 bytes omitted"))
            check(AiContextBuilder.sanitizeBodyPreview("abcdefghij".toByteArray(), "text/plain", 4) == "abcd\n[... truncated 6 chars]")
        }

        test("token estimates and pair-safe history compaction") {
            check(AiContextBuilder.estimateTokens("abcde") == 2)
            val messages = listOf(
                AiMessage(1, "system", "rules"),
                AiMessage(2, "user", "old"),
                AiMessage(3, "assistant", "", toolCalls = listOf(AiToolCall("call", "get_history_exchange", "{\"id\":1}"))),
                AiMessage(4, "tool", "exchange", toolCallId = "call"),
                AiMessage(5, "user", "latest"),
            )
            val compact = AiContextBuilder.compactHistory(messages, maxMessages = 4, maxTotalChars = 100)
            check(compact.first().role == "system" && compact.none { it.content == "old" })
            check(compact.any { it.toolCalls.any { call -> call.id == "call" } })
            check(compact.any { it.role == "tool" && it.toolCallId == "call" })
            val tighter = AiContextBuilder.compactHistory(messages, maxMessages = 3, maxTotalChars = 100)
            check(tighter.none { it.toolCalls.isNotEmpty() || it.role == "tool" })
            check(AiContextBuilder.compactHistory(messages, maxMessages = 1).map { it.role } == listOf("system"))
        }

        test("provider variants and model specification helpers") {
            check(AiProtocol.values().toList() == listOf(AiProtocol.OPENAI, AiProtocol.OPENAI_COMPATIBLE, AiProtocol.ANTHROPIC))
            check(AiProtocol.OPENAI.displayName == "OpenAI")
            check(AiProtocol.OPENAI_COMPATIBLE.displayName == "OpenAI-Compatible")
            check(AiProtocol.ANTHROPIC.displayName == "Anthropic")
            check(deriveModelLabel("Models: gpt-6.1-sol") == "GPT-6.1 Sol")
            check(deriveModelLabel("gpt-4.1-mini") == "GPT-4.1 Mini")
            check(deriveModelLabel("Model: claude-sonnet-4-5-20250929") == "Claude Sonnet 4.5")
            val specs = parseModelSpecs("Models: gpt-6.1-sol:128000, gpt-4.1-mini\nclaude-sonnet-4-5-20250929|Claude Sonnet 4.5\ngpt-6.1-sol")
            check(specs.map { it.id } == listOf("gpt-6.1-sol", "gpt-4.1-mini", "claude-sonnet-4-5-20250929"))
            check(specs[0].contextWindow == 128_000 && specs[0].label == "GPT-6.1 Sol")
            check(parseModelSpecs("custom-model", mapOf("custom-model" to "Custom Display")).single().label == "Custom Display")
        }

        test("fetches OpenAI, compatible and Anthropic model lists") {
            MockServer(3) { socket, index, headers, _ ->
                check(headers.contains("user-agent: T4xSuite-Android/1.6.0", true))
                check(headers.contains("accept: application/json", true))
                when (index) {
                    0 -> {
                        check(headers.startsWith("GET /v1/models HTTP/1.1"))
                        check(headers.contains("authorization: Bearer unit-test-key", true))
                        respondJson(socket, """{"data":[{"id":"gpt-6.1-sol","name":"GPT Astra","context_length":131072},{"id":"gpt-6.1-sol"},{"id":"gpt-4.1-mini"}]}""")
                    }
                    1 -> {
                        check(headers.startsWith("GET /v1/models HTTP/1.1"))
                        check(headers.contains("authorization: Bearer unit-test-key", true))
                        respondJson(socket, """[{"id":"gateway-model","display_name":"Gateway Model","context_window":64000}]""")
                    }
                    else -> {
                        check(headers.startsWith("GET /v1/models HTTP/1.1"))
                        check(headers.contains("x-api-key: unit-test-key", true))
                        check(headers.contains("anthropic-version: 2023-06-01", true))
                        respondJson(socket, """{"data":[{"id":"claude-sonnet-4-5-20250929","display_name":"Claude Sonnet 4.5"}]}""")
                    }
                }
            }.use { server ->
                val openAi = fetchModels(AiProtocol.OPENAI, "http://127.0.0.1:${server.port}/v1", "unit-test-key", true)
                check(openAi.size == 2 && openAi.first { it.id == "gpt-6.1-sol" }.contextWindow == 131072)
                check(openAi.first { it.id == "gpt-6.1-sol" }.label == "GPT Astra")
                val compatible = fetchModels(AiProtocol.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.port}/v1/chat/completions", "unit-test-key", true)
                check(compatible.single() == AiModelSpec("gateway-model", "Gateway Model", 64000))
                val anthropic = fetchModels(AiProtocol.ANTHROPIC, "http://127.0.0.1:${server.port}/v1/messages", "unit-test-key", true)
                check(anthropic.single().contextWindow == 200_000 && anthropic.single().label == "Claude Sonnet 4.5")
            }
            val blocked = runCatching { fetchModels(AiProtocol.OPENAI, "http://127.0.0.1:1/v1", "unit-test-key") }.exceptionOrNull()
            check(blocked?.message?.contains("Cleartext") == true)
            MockServer(1) { socket, _, _, _ ->
                val bytes = "{\"error\":\"bad unit-test-key\"}".toByteArray(StandardCharsets.UTF_8)
                socket.getOutputStream().write("HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
                socket.getOutputStream().flush()
            }.use { server ->
                val error = runCatching { fetchModels(AiProtocol.OPENAI, "http://127.0.0.1:${server.port}/v1", "unit-test-key", true) }.exceptionOrNull()
                check(error is AiClientException && "unit-test-key" !in error.message.orEmpty() && "[REDACTED]" in error.message.orEmpty())
            }
        }

        test("OpenAI Responses SSE text, tools, stateless input and usage") {
            MockServer(2) { socket, index, headers, body ->
                check(headers.startsWith("POST /v1/responses HTTP/1.1"))
                check(headers.contains("authorization: Bearer unit-test-key", true))
                check(headers.contains("accept: text/event-stream", true))
                check(headers.contains("content-type: application/json", true))
                check(headers.contains("user-agent: T4xSuite-Android/1.6.0", true))
                val request = JsonParser.parseString(body).asJsonObject
                check(request.get("model").asString == "mock-model")
                check(request.get("stream").asBoolean && !request.get("store").asBoolean)
                check(request.get("instructions").asString == "static guide\n\nagent guide")
                val tools = request.getAsJsonArray("tools")
                check(tools.all { it.asJsonObject.get("type").asString == "function" && !it.asJsonObject.has("function") })
                check(tools[0].asJsonObject.has("name") && tools[0].asJsonObject.has("description") && tools[0].asJsonObject.has("parameters"))
                val input = request.getAsJsonArray("input").map { it.asJsonObject }
                if (index == 0) {
                    check(input.single().get("role").asString == "user" && input.single().get("content").asString == "inspect")
                    respondSse(socket, """
                        event: response.output_text.delta
                        data: {"type":"response.output_text.delta","delta":"Looking it up."}

                        event: response.output_item.added
                        data: {"type":"response.output_item.added","output_index":1,"item":{"id":"fc_item_1","type":"function_call","call_id":"call-1","name":"get_history_exchange","arguments":""}}

                        event: response.function_call_arguments.delta
                        data: {"type":"response.function_call_arguments.delta","item_id":"fc_item_1","output_index":1,"delta":"{\"id\":42,\"part\":\"both\"}"}

                        event: response.function_call_arguments.done
                        data: {"type":"response.function_call_arguments.done","item_id":"fc_item_1","output_index":1,"arguments":"{\"id\":42,\"part\":\"both\"}"}

                        event: response.output_item.done
                        data: {"type":"response.output_item.done","output_index":1,"item":{"id":"fc_item_1","type":"function_call","call_id":"call-1","name":"get_history_exchange","arguments":"{\"id\":42,\"part\":\"both\"}"}}

                        event: response.completed
                        data: {"type":"response.completed","response":{"usage":{"input_tokens":31,"output_tokens":5,"input_tokens_details":{"cached_tokens":11}},"output":[{"id":"fc_item_1","type":"function_call","call_id":"call-1","name":"get_history_exchange","arguments":"{\"id\":42,\"part\":\"both\"}"}]}}

                    """.trimIndent() + "\n")
                } else {
                    val call = input.first { it.get("type")?.asString == "function_call" }
                    check(call.get("call_id").asString == "call-1" && call.get("name").asString == "get_history_exchange")
                    check(call.get("arguments").asString == "{\"id\":42,\"part\":\"both\"}")
                    val output = input.first { it.get("type")?.asString == "function_call_output" }
                    check(output.get("call_id").asString == "call-1" && output.get("output").asString.contains("captured body"))
                    check(input.any { it.get("role")?.asString == "assistant" && it.get("content")?.asString == "Looking it up." })
                    respondSse(socket, """
                        event: response.output_text.delta
                        data: {"type":"response.output_text.delta","delta":"Done"}

                        event: response.completed
                        data: {"type":"response.completed","response":{"usage":{"input_tokens":20,"output_tokens":2,"input_tokens_details":{"cached_tokens":4}},"output":[{"type":"message","content":[{"type":"output_text","text":"Done"}]}]}}

                    """.trimIndent() + "\n")
                }
            }.use { server ->
                val bridge = FakeBridge()
                val profile = profile(AiProtocol.OPENAI, "http://127.0.0.1:${server.port}/v1", true)
                val chunks = StringBuilder()
                val result = AiClient(profile, "mock-model", bridge, "static guide", "agent guide")
                    .run(listOf(AiMessage(1, "user", "inspect")), { chunks.append(it) })
                check(result.text == "Looking it up.Done" && chunks.toString() == result.text)
                check(result.usage == dev.t4xsuite.ai.AiUsage(51, 7, 15, false))
                check(bridge.exchangeCalls == 1 && bridge.lastExchangeId == 42L)
            }
        }

        test("OpenAI Responses JSON fallback and 404 chat fallback are normalized and cached") {
            MockServer(1) { socket, _, headers, body ->
                check(headers.startsWith("POST /v1/responses HTTP/1.1"))
                check(headers.contains("accept: text/event-stream", true))
                val request = JsonParser.parseString(body).asJsonObject
                check(request.get("store").asBoolean.not())
                respondJson(socket, """{"output":[{"type":"message","content":[{"type":"output_text","text":"JSON response"}]}],"usage":{"input_tokens":8,"output_tokens":3}}""")
            }.use { server ->
                val result = AiClient(profile(AiProtocol.OPENAI,
                    "http://127.0.0.1:${server.port}/v1/responses///", true), "m", FakeBridge(), "guide")
                    .run(listOf(AiMessage(1, "user", "hello")))
                check(result.text == "JSON response" && result.usage == dev.t4xsuite.ai.AiUsage(8, 3, 0, false))
            }
            MockServer(3) { socket, index, headers, _ ->
                if (index == 0) {
                    check(headers.startsWith("POST /v1/responses HTTP/1.1"))
                    respondStatus(socket, 404, "{\"error\":\"Responses unavailable\"}")
                } else {
                    check(headers.startsWith("POST /v1/chat/completions HTTP/1.1"))
                    respondJson(socket, """{"choices":[{"message":{"content":"chat fallback"}}]}""")
                }
            }.use { server ->
                val base = "http://127.0.0.1:${server.port}/v1/chat/completions/"
                val first = AiClient(profile(AiProtocol.OPENAI, base, true), "m", FakeBridge(), "")
                    .run(listOf(AiMessage(1, "user", "first")))
                val second = AiClient(profile(AiProtocol.OPENAI, base, true), "m", FakeBridge(), "")
                    .run(listOf(AiMessage(2, "user", "second")))
                check(first.text == "chat fallback" && second.text == "chat fallback")
            }
        }

        test("OpenAI-Compatible detects and caches Responses-only gateways") {
            MockServer(3) { socket, index, headers, _ ->
                if (index == 0) {
                    check(headers.startsWith("POST /v1/chat/completions HTTP/1.1"))
                    respondStatus(socket, 400, "{\"error\":{\"code\":\"chat_completions_disabled\",\"message\":\"Use /responses\"}}")
                } else {
                    check(headers.startsWith("POST /v1/responses HTTP/1.1"))
                    respondJson(socket, """{"output":[{"type":"message","content":[{"type":"output_text","text":"compatible response"}]}]}""")
                }
            }.use { server ->
                val base = "http://127.0.0.1:${server.port}/v1"
                val first = AiClient(profile(AiProtocol.OPENAI_COMPATIBLE, base, true), "m", FakeBridge(), "")
                    .run(listOf(AiMessage(1, "user", "first")))
                val second = AiClient(profile(AiProtocol.OPENAI_COMPATIBLE, base, true), "m", FakeBridge(), "")
                    .run(listOf(AiMessage(2, "user", "second")))
                check(first.text == "compatible response" && second.text == "compatible response")
            }
            MockServer(1) { socket, _, headers, _ ->
                check(headers.startsWith("POST /v1/responses HTTP/1.1"))
                respondJson(socket, """{"output":[{"type":"message","content":[{"type":"output_text","text":"explicit response"}]}]}""")
            }.use { server ->
                val result = AiClient(profile(AiProtocol.OPENAI_COMPATIBLE,
                    "http://127.0.0.1:${server.port}/v1/responses", true), "m", FakeBridge(), "")
                    .run(listOf(AiMessage(3, "user", "explicit")))
                check(result.text == "explicit response")
            }
        }

        test("Responses errors scrub API keys and HTTP requires explicit opt-in") {
            val blocked = runCatching {
                AiClient(profile(AiProtocol.OPENAI, "http://127.0.0.1:1/v1"), "m", FakeBridge(), "").run(emptyList())
            }.exceptionOrNull()
            check(blocked?.message?.contains("Cleartext") == true)
            MockServer(1) { socket, _, headers, _ ->
                check(headers.startsWith("POST /v1/responses HTTP/1.1"))
                respondStatus(socket, 401, "{\"error\":{\"message\":\"invalid unit-test-key\"}}")
            }.use { server ->
                val error = runCatching {
                    AiClient(profile(AiProtocol.OPENAI, "http://127.0.0.1:${server.port}/v1", true), "m", FakeBridge(), "")
                        .run(listOf(AiMessage(1, "user", "hello")))
                }.exceptionOrNull()
                check(error is AiClientException && "unit-test-key" !in error.message.orEmpty() && "[REDACTED]" in error.message.orEmpty())
                check(error.cause == null)
            }
        }

        test("OpenAI SSE text, tool loop, usage and cleartext guard") {
            MockServer(2) { socket, index, headers, body ->
                check(headers.contains("authorization: Bearer unit-test-key", true))
                val request = JsonParser.parseString(body).asJsonObject
                if (index == 0) {
                    check(request.get("stream").asBoolean && request.getAsJsonObject("stream_options").get("include_usage").asBoolean)
                    val first = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-1","type":"function","function":{"name":"get_history_exchange","arguments":"{\"id\":"}}]}}]}""" + "\n\n"
                    val second = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"42,\"part\":\"both\"}"}}]}}]}""" + "\n\n"
                    val usage = """data: {"choices":[],"usage":{"prompt_tokens":31,"completion_tokens":4}}""" + "\n\n"
                    respondSse(socket, first + second + usage + "data: [DONE]\n\n")
                } else {
                    val assistant = request.getAsJsonArray("messages").map { it.asJsonObject }.first { it.has("tool_calls") }
                    check(assistant.getAsJsonArray("tool_calls")[0].asJsonObject.getAsJsonObject("function").get("arguments").asJsonPrimitive.isString)
                    val tool = request.getAsJsonArray("messages").map { it.asJsonObject }.first { it.get("role")?.asString == "tool" }
                    check(tool.get("tool_call_id").asString == "call-1" && tool.get("content").asString.contains("captured body"))
                    respondSse(socket, "data: {\"choices\":[{\"delta\":{\"content\":\"Done\"}}]}\n\n" +
                        "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":2}}\n\n" + "data: [DONE]\n\n")
                }
            }.use { server ->
                val bridge = FakeBridge()
                val profile = profile(AiProtocol.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.port}/v1", allowHttp = true)
                val chunks = StringBuilder()
                val result = AiClient(profile, "mock-model", bridge, "static guide").run(listOf(AiMessage(1, "user", "inspect")), { chunks.append(it) })
                check(result.text == "Done" && chunks.toString() == "Done")
                check(result.usage == dev.t4xsuite.ai.AiUsage(51, 6, 0, false))
                check(bridge.exchangeCalls == 1 && bridge.lastExchangeId == 42L)
            }
            val blocked = AiClient(profile(AiProtocol.OPENAI_COMPATIBLE, "http://127.0.0.1:1/v1"), "m", FakeBridge(), "")
            check(runCatching { blocked.run(emptyList()) }.exceptionOrNull()?.message?.contains("Cleartext") == true)
        }

        test("Anthropic SSE cache blocks, tool results and cache usage") {
            MockServer(2) { socket, index, _, body ->
                val request = JsonParser.parseString(body).asJsonObject
                val system = request.getAsJsonArray("system")
                check(system.size() == 2 && system.all { it.asJsonObject.getAsJsonObject("cache_control").get("type").asString == "ephemeral" })
                check(request.get("stream").asBoolean && request.get("max_tokens").asInt == 4096)
                if (index == 0) {
                    val events = """
                        event: message_start
                        data: {"type":"message_start","message":{"usage":{"input_tokens":44,"cache_read_input_tokens":11}}}

                        event: content_block_start
                        data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tool-1","name":"search_history","input":{}}}

                        event: content_block_delta
                        data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"query\":\"api\",\"limit\":5}"}}

                        event: message_delta
                        data: {"type":"message_delta","usage":{"output_tokens":3}}

                        event: message_stop
                        data: {"type":"message_stop"}

                    """.trimIndent() + "\n"
                    respondSse(socket, events)
                } else {
                    check(request.getAsJsonArray("messages").any { message ->
                        message.asJsonObject.get("content").isJsonArray && message.asJsonObject.getAsJsonArray("content").any {
                            it.asJsonObject.get("type")?.asString == "tool_result" && it.asJsonObject.get("tool_use_id")?.asString == "tool-1"
                        }
                    })
                    val events = """
                        event: message_start
                        data: {"type":"message_start","message":{"usage":{"input_tokens":30,"cache_read_input_tokens":8}}}

                        event: content_block_start
                        data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                        event: content_block_delta
                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Found it."}}

                        event: message_delta
                        data: {"type":"message_delta","usage":{"output_tokens":7}}

                        event: message_stop
                        data: {"type":"message_stop"}

                    """.trimIndent() + "\n"
                    respondSse(socket, events)
                }
            }.use { server ->
                val bridge = FakeBridge()
                val profile = profile(AiProtocol.ANTHROPIC, "http://127.0.0.1:${server.port}/v1", allowHttp = true)
                val result = AiClient(profile, "claude-mock", bridge, "app guide", "agent rules").run(listOf(AiMessage(2, "user", "search")))
                check(result.text == "Found it.")
                check(result.usage == dev.t4xsuite.ai.AiUsage(74, 10, 19, false))
                check(bridge.searchCalls == 1)
            }
        }

        test("API key is scrubbed from provider errors") {
            MockServer(1) { socket, _, _, _ ->
                val body = "{\"error\":\"bad key unit-test-key\"}"
                val bytes = body.toByteArray(StandardCharsets.UTF_8)
                socket.getOutputStream().write("HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
                socket.getOutputStream().flush()
            }.use { server ->
                val profile = profile(AiProtocol.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.port}/v1", allowHttp = true)
                val error = runCatching { AiClient(profile, "m", FakeBridge(), "").run(emptyList()) }.exceptionOrNull()
                check(error is AiClientException && "unit-test-key" !in error.message.orEmpty() && "[REDACTED]" in error.message.orEmpty())
                check(error.cause == null)
            }
        }

        test("JSON fallback, omitted usage and full endpoint paths") {
            MockServer(1) { socket, _, headers, _ ->
                check(headers.startsWith("POST /v1/chat/completions HTTP/1.1"))
                val body = """{"choices":[{"message":{"content":"Fallback"}}]}"""
                // A compatible server may omit Content-Type and use EOF framing.
                socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n" + body).toByteArray())
                socket.getOutputStream().flush()
            }.use { server ->
                val result = AiClient(profile(AiProtocol.OPENAI_COMPATIBLE,
                    "http://127.0.0.1:${server.port}/v1/chat/completions///", true), "m", FakeBridge(), "guide")
                    .run(listOf(AiMessage(1, "user", "hello")))
                check(result.text == "Fallback" && result.usage.estimated && result.usage.inputTokens > 0)
            }
        }

        test("tool execution is bounded to four rounds") {
            val requests = AtomicInteger()
            MockServer(5) { socket, index, _, _ ->
                requests.incrementAndGet()
                val call = """{"choices":[{"message":{"content":"","tool_calls":[{"id":"round-$index","function":{"name":"get_history_exchange","arguments":"{\"id\":42}"}}]}}]}"""
                val bytes = call.toByteArray()
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
            }.use { server ->
                val bridge = FakeBridge()
                val result = AiClient(profile(AiProtocol.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.port}/v1", true), "m", bridge, "")
                    .run(listOf(AiMessage(1, "user", "inspect")))
                check(bridge.exchangeCalls == AiClient.MAX_TOOL_ROUNDS && requests.get() == 5)
                check(result.messages.last().toolCalls.isEmpty())
            }
        }

        test("mention context and tool output stay bounded and redacted") {
            val bridge = object : AiAppDataBridge by FakeBridge() {
                override fun readRepeaterTab(tabNumber: Int?, maxChars: Int, redactSecrets: Boolean): String {
                    check(tabNumber == 3 && maxChars == 6000 && redactSecrets)
                    return "GET / HTTP/1.1\r\nCookie: secret\r\nSec-CH-UA: junk\r\n\r\n" + "x".repeat(10_000)
                }
                override fun readPausedProxy(maxChars: Int, redactSecrets: Boolean): String {
                    check(maxChars == 4000 && redactSecrets)
                    return "p".repeat(10_000)
                }
            }
            val mentions = AiContextBuilder.parseMentions("@repeater#3 @proxy")
            val context = AiContextBuilder.buildMentionContext(mentions, bridge, true, true, true)
            check("secret" !in context && "Sec-CH-UA" !in context && "[REDACTED]" in context)
            check(context.length <= 6000 + 4000 + "@repeater#3\n\n\n@proxy\n".length)
        }

        test("mid-stream cancellation disconnects the active socket") {
            val requestReceived = CountDownLatch(1)
            val peerClosed = CountDownLatch(1)
            MockServer(1, requestReceived) { socket, _, _, _ ->
                val output = socket.getOutputStream()
                output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: 100000000\r\nConnection: keep-alive\r\n\r\n".toByteArray())
                output.write("data: {\"choices\":[{\"delta\":{\"content\":\"hold\"}}]}\n\n".toByteArray())
                output.flush()
                socket.soTimeout = 4_000
                try { while (socket.getInputStream().read() >= 0) Unit } catch (_: java.net.SocketException) { }
                peerClosed.countDown()
            }.use { server ->
                val client = AiClient(profile(AiProtocol.OPENAI_COMPATIBLE, "http://127.0.0.1:${server.port}/v1", allowHttp = true), "m", FakeBridge(), "")
                val textArrived = CountDownLatch(1)
                val failure = AtomicReference<Throwable?>()
                val worker = Thread {
                    try { client.run(listOf(AiMessage(3, "user", "wait")), onText = { if (it.contains("hold")) textArrived.countDown() }) }
                    catch (error: Throwable) { failure.set(error) }
                }.apply { isDaemon = true; start() }
                check(requestReceived.await(2, TimeUnit.SECONDS))
                check(textArrived.await(2, TimeUnit.SECONDS))
                val beforeCancel = System.nanoTime()
                client.cancel()
                check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beforeCancel) < 2_000) { "cancel blocked" }
                worker.join(3_000)
                check(!worker.isAlive) { "client remained blocked after disconnect" }
                check(peerClosed.await(2, TimeUnit.SECONDS)) { "server did not observe client socket close" }
                check(failure.get() is java.util.concurrent.CancellationException)
            }
        }

        test("HTTPS preserves hostname and trust checks and cancels TLS reads") {
            val ca = TestCertificates.ca
            val leaf = TestCertificates.leaf("localhost")
            val password = "fixture".toCharArray()
            val keys = java.security.KeyStore.getInstance("JKS").apply {
                load(null, null)
                setKeyEntry("server", leaf.pair.private, password, arrayOf(leaf.certificate, ca.certificate))
            }
            val km = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
            val serverContext = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
            val trust = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("fixture", ca.certificate) }
            val tm = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
            val clientContext = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }
            val previous = javax.net.ssl.HttpsURLConnection.getDefaultSSLSocketFactory()
            try {
                javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(clientContext.socketFactory)
                val tlsServer = serverContext.serverSocketFactory.createServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
                val peerClosed = CountDownLatch(1)
                MockServer(3, server = tlsServer, allowHandshakeFailure = true) { socket, _, _, _ ->
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: 100000000\r\nConnection: close\r\n\r\ndata: {\"choices\":[{\"delta\":{\"content\":\"hold\"}}]}\n\n".toByteArray())
                    socket.getOutputStream().flush()
                    socket.soTimeout = 4000
                    try { while (socket.getInputStream().read() >= 0) Unit } catch (_: java.net.SocketException) { }
                    peerClosed.countDown()
                }.use { server ->
                    val client = AiClient(profile(AiProtocol.OPENAI_COMPATIBLE, "https://localhost:${server.port}/v1"), "m", FakeBridge(), "")
                    val arrived = CountDownLatch(1)
                    val error = AtomicReference<Throwable?>()
                    val worker = Thread {
                        try { client.run(listOf(AiMessage(1, "user", "wait")), onText = { arrived.countDown() }) }
                        catch (failure: Throwable) { error.set(failure) }
                    }.apply { isDaemon = true; start() }
                    check(arrived.await(3, TimeUnit.SECONDS))
                    client.cancel()
                    worker.join(2000)
                    check(!worker.isAlive && error.get() is java.util.concurrent.CancellationException)
                    check(peerClosed.await(2, TimeUnit.SECONDS))
                    val wrongHost = runCatching { AiClient(profile(AiProtocol.OPENAI_COMPATIBLE, "https://127.0.0.1:${server.port}/v1"), "m", FakeBridge(), "").run(emptyList()) }
                    check(wrongHost.isFailure)
                    javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(previous)
                    val untrusted = runCatching { AiClient(profile(AiProtocol.OPENAI_COMPATIBLE, "https://localhost:${server.port}/v1"), "m", FakeBridge(), "").run(emptyList()) }
                    check(untrusted.isFailure)
                }
            } finally {
                javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(previous)
            }
        }

        println("$passed AI tests passed.")
        return passed
    }

    private fun profile(protocol: AiProtocol, baseUrl: String, allowHttp: Boolean = false) = AiProfile(
        id = "test", name = "Test", protocol = protocol, baseUrl = baseUrl, apiKey = "unit-test-key",
        models = listOf(AiModelSpec("mock-model")), allowInsecureHttp = allowHttp,
    )

    private fun history(id: Long, path: String, method: String = "GET") = HistorySummary(
        id, method, "api.target.test", path, 200, "application/json", 120, 45, true,
    )

    private class FakeBridge : AiAppDataBridge {
        var indexCalls = 0
        var exchangeCalls = 0
        var searchCalls = 0
        var lastExchangeId = 0L
        override fun listHistoryIndex(limit: Int, smartJunkFilter: Boolean): List<HistorySummary> {
            indexCalls++
            check(limit == 60)
            return listOf(history(1, "/a"))
        }
        override fun searchHistory(query: String, limit: Int, smartJunkFilter: Boolean): List<HistorySummary> {
            searchCalls++
            check(query == "api")
            return listOf(history(8, "/search"))
        }
        override fun readHistoryExchange(id: Long, part: String, maxChars: Int, redactSecrets: Boolean): String {
            exchangeCalls++
            lastExchangeId = id
            check(part == "both" && maxChars == 6_000 && redactSecrets)
            return "GET / HTTP/1.1\r\nHost: api.target.test\r\nAuthorization: [REDACTED]\r\n\r\ncaptured body"
        }
        override fun readRepeaterTab(tabNumber: Int?, maxChars: Int, redactSecrets: Boolean) = "Repeater tab ${tabNumber ?: "active"}"
        override fun listRepeaterTabs() = "1: GET /"
        override fun readPausedProxy(maxChars: Int, redactSecrets: Boolean) = "Paused request"
        override fun draftToRepeater(rawRequest: String, isHttps: Boolean) = "Draft created"
    }

    private class MockServer(
        expectedRequests: Int,
        requestLatch: CountDownLatch? = null,
        private val server: ServerSocket = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1")),
        private val allowHandshakeFailure: Boolean = false,
        private val handler: (Socket, Int, String, String) -> Unit,
    ) : AutoCloseable {
        val port: Int get() = server.localPort
        private val index = AtomicInteger()
        private val closed = AtomicInteger()
        private val failure = AtomicReference<Throwable?>()
        private val closing = java.util.concurrent.atomic.AtomicBoolean()
        private val peers = java.util.concurrent.CopyOnWriteArrayList<Socket>()
        private val workers = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        private val acceptThread = Thread {
            while (!server.isClosed && closed.get() < expectedRequests) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                val current = index.getAndIncrement()
                peers += socket
                val worker = Thread {
                    socket.use { peer ->
                        try {
                            peer.soTimeout = 5_000
                            val input = peer.getInputStream()
                            val requestLine = checkNotNull(readLine(input))
                            val headers = StringBuilder(requestLine).append('\n')
                            var length = 0
                            while (true) {
                                val line = readLine(input) ?: break
                                if (line.isEmpty()) break
                                headers.append(line).append('\n')
                                if (line.startsWith("Content-Length:", true)) length = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                            val requestBody = input.readNBytes(length).toString(StandardCharsets.UTF_8)
                            requestLatch?.countDown()
                            handler(peer, current, headers.toString(), requestBody)
                        } catch (error: Throwable) {
                            val expectedTlsDisconnect = allowHandshakeFailure &&
                                (error is javax.net.ssl.SSLException || error is java.net.SocketException)
                            val expectedCleanup = closing.get() && error is java.net.SocketException
                            if (!expectedTlsDisconnect && !expectedCleanup) failure.compareAndSet(null, error)
                        } finally {
                            closed.incrementAndGet()
                            peers.remove(peer)
                        }
                    }
                }.apply { isDaemon = true; start() }
                workers += worker
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            closing.set(true)
            server.close()
            peers.forEach { runCatching { it.close() } }
            acceptThread.join(1_000)
            workers.forEach { it.join(1_000) }
            failure.get()?.let { throw AssertionError("Mock server failed", it) }
        }

    }

    private fun respondSse(socket: Socket, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
        socket.getOutputStream().flush()
    }

    private fun respondStatus(socket: Socket, status: Int, body: String) {
        val reason = when (status) { 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; else -> "Error" }
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        socket.getOutputStream().write("HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
        socket.getOutputStream().flush()
    }

    private fun respondJson(socket: Socket, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
        socket.getOutputStream().flush()
    }

    private fun readLine(input: InputStream): String? {
        val output = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next < 0) return if (output.size() == 0) null else output.toString(StandardCharsets.ISO_8859_1.name())
            if (next == '\n'.code) break
            if (next != '\r'.code) output.write(next)
        }
        return output.toString(StandardCharsets.ISO_8859_1.name())
    }
}
