package dev.t4xsuite.ai

enum class AiProtocol(
    val displayName: String,
    val defaultBaseUrl: String,
) {
    OPENAI("OpenAI", "https://api.openai.com/v1"),
    OPENAI_COMPATIBLE("OpenAI-Compatible", "https://api.openai.com/v1"),
    ANTHROPIC("Anthropic", "https://api.anthropic.com/v1"),
}

data class AiModelSpec(
    val id: String,
    val label: String = "",
    val contextWindow: Int = 128_000,
)

data class AiProfile(
    val id: String,
    val name: String,
    val protocol: AiProtocol,
    val baseUrl: String = defaultAiBaseUrl(protocol),
    val apiKey: String,
    val models: List<AiModelSpec>,
    val allowInsecureHttp: Boolean = false,
)

fun defaultAiBaseUrl(protocol: AiProtocol): String = protocol.defaultBaseUrl

/** Turns provider IDs into a short human-readable name without requiring Android APIs. */
fun deriveModelLabel(modelId: String): String {
    val value = stripModelPrefix(modelId)
    if (value.isBlank()) return ""
    val parts = value.replace('_', '-').split('-').filter { it.isNotBlank() }.toMutableList()
    if (parts.lastOrNull()?.matches(Regex("\\d{8}")) == true) parts.removeAt(parts.lastIndex)
    if (parts.isEmpty()) return ""

    val words = mutableListOf<String>()
    var index = 0
    while (index < parts.size) {
        val part = parts[index]
        if (part.matches(Regex("\\d+(?:\\.\\d+)?"))) {
            val version = mutableListOf(part)
            while (index + version.size < parts.size && parts[index + version.size].matches(Regex("\\d+"))) {
                version += parts[index + version.size]
            }
            words += version.joinToString(".")
            index += version.size
            continue
        }
        val readable = when (part.lowercase()) {
            "gpt" -> "GPT"
            "claude" -> "Claude"
            "gemini" -> "Gemini"
            "llama" -> "Llama"
            else -> part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
        if (index == 0 && part.equals("gpt", true) && index + 1 < parts.size) {
            val next = parts[index + 1]
            words += "$readable-$next"
            index += 2
        } else {
            words += readable
            index++
        }
    }
    return words.joinToString(" ")
}

/** Parses the compact model editor syntax while retaining entry order. */
fun parseModelSpecs(rawInput: String, fetchedLabels: Map<String, String> = emptyMap()): List<AiModelSpec> {
    val result = LinkedHashMap<String, AiModelSpec>()
    rawInput.split(',', '\n').forEach { rawEntry ->
        val entry = stripModelPrefix(rawEntry)
        if (entry.isBlank()) return@forEach
        val pieces = entry.split('|', limit = 2)
        val left = pieces[0].trim()
        val explicitLabel = pieces.getOrNull(1)?.trim().orEmpty()
        val contextMatch = Regex("^(.*?):([0-9]+)$").matchEntire(left)
        val id = (contextMatch?.groupValues?.get(1) ?: left).trim()
        if (id.isBlank()) return@forEach
        val context = contextMatch?.groupValues?.get(2)?.toIntOrNull()
            ?.coerceIn(1, 10_000_000) ?: 128_000
        val label = explicitLabel.ifBlank { fetchedLabels[id].orEmpty() }.ifBlank { deriveModelLabel(id) }
        result.putIfAbsent(id, AiModelSpec(id = id, label = label, contextWindow = context))
    }
    return result.values.toList()
}

private fun stripModelPrefix(value: String): String = value.trim().replace(
    Regex("(?i)^models?\\s*:\\s*"), "",
)

data class AiSelection(val profileId: String, val modelId: String)

data class HistorySummary(
    val id: Long,
    val method: String,
    val host: String,
    val path: String,
    val status: Int,
    val mime: String,
    val reqBytes: Int,
    val respBytes: Int,
    val isHttps: Boolean,
)

data class AiMessage(
    val id: Long,
    val role: String,
    val content: String,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolCalls: List<AiToolCall> = emptyList(),
    val timestampMs: Long = 0L,
)

data class AiToolCall(val id: String, val name: String, val argumentsJson: String)

data class AiUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val estimated: Boolean = true,
)

data class AiContextStats(
    val usedTokens: Int,
    val contextWindow: Int,
    val totalInputTokens: Int,
    val totalOutputTokens: Int,
    val cacheReadTokens: Int,
    val messageCount: Int,
    val estimated: Boolean,
)

data class ParsedMention(val kind: String, val targetId: Long? = null, val rawToken: String)

data class AiToolDefinition(val name: String, val description: String, val parametersJson: String)

interface AiAppDataBridge {
    fun listHistoryIndex(limit: Int, smartJunkFilter: Boolean): List<HistorySummary>
    fun searchHistory(query: String, limit: Int, smartJunkFilter: Boolean): List<HistorySummary>
    fun readHistoryExchange(id: Long, part: String, maxChars: Int, redactSecrets: Boolean): String
    fun readRepeaterTab(tabNumber: Int?, maxChars: Int, redactSecrets: Boolean): String
    fun listRepeaterTabs(): String
    fun readPausedProxy(maxChars: Int, redactSecrets: Boolean): String
    fun draftToRepeater(rawRequest: String, isHttps: Boolean): String
}
