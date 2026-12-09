package com.example.gemini.data.agent.apikey

import com.example.gemini.domain.model.TokenUsage
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

data class SseDelta(
    val reasoningDelta: String = "",
    val contentDelta: String = "",
    val usage: TokenUsage? = null,
    val reportedModel: String? = null,
    val errorMessage: String? = null,
    val done: Boolean = false
)

/** Pure Kotlin SSE + model catalog + error payload parser shared by runtime & JVM tests. */
object DirectApiSseParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val THOUGHT_BLOCK_RE = Regex(
        "<!--\\s*thought(?:\\s*:[^>]*)?\\s*-->[\\s\\S]*?<!--\\s*/thought\\s*-->",
        RegexOption.IGNORE_CASE
    )
    private val ERROR_BLOCK_RE = Regex(
        "<!--\\s*error\\s*-->[\\s\\S]*?<!--\\s*/error\\s*-->",
        RegexOption.IGNORE_CASE
    )

    fun parseOpenAiSseData(data: String): SseDelta? {
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed == "[DONE]") return SseDelta(done = true)

        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
        extractErrorFromObject(obj)?.let { err ->
            return SseDelta(errorMessage = err)
        }

        val reportedModel = obj.str("model")
        val usage = obj.obj("usage")?.let { u ->
            val prompt = u.int("prompt_tokens") ?: 0
            val out = u.int("completion_tokens") ?: 0
            val total = u.int("total_tokens") ?: (prompt + out)
            val cached = u.obj("prompt_tokens_details")?.int("cached_tokens") ?: 0
            val cost = u.double("cost") ?: u.double("total_cost")
            TokenUsage(
                promptTokens = prompt,
                outputTokens = out,
                cachedTokens = cached,
                totalTokens = total,
                costUsd = cost,
                model = reportedModel
            )
        }

        var reasoning = ""
        var content = ""
        val firstChoice = obj.arr("choices")?.firstOrNull() as? JsonObject
        val delta = firstChoice?.obj("delta") ?: firstChoice?.obj("message")
        if (delta != null) {
            reasoning = delta.str("reasoning_content")
                ?: delta.str("reasoning")
                ?: delta.str("thinking")
                ?: ""
            content = extractTextField(delta["content"])
        }

        if (reasoning.isEmpty() && content.isEmpty() && usage == null && reportedModel == null) {
            return null
        }
        return SseDelta(
            reasoningDelta = reasoning,
            contentDelta = content,
            usage = usage,
            reportedModel = reportedModel
        )
    }

    fun parseAnthropicSseEvent(eventType: String, data: String): SseDelta? {
        val trimmed = data.trim()
        if (eventType.equals("message_stop", ignoreCase = true)) return SseDelta(done = true)
        if (eventType.equals("ping", ignoreCase = true) || trimmed.isEmpty()) return null

        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
        val type = eventType.ifBlank { obj.str("type").orEmpty() }.lowercase()

        return when (type) {
            "error" -> SseDelta(errorMessage = extractErrorFromObject(obj) ?: "Anthropic API error")
            "message_start" -> {
                val msg = obj.obj("message")
                val model = msg?.str("model")
                val u = msg?.obj("usage")
                val usage = if (u != null) {
                    val input = u.int("input_tokens") ?: 0
                    val cacheRead = u.int("cache_read_input_tokens") ?: 0
                    val cacheCreate = u.int("cache_creation_input_tokens") ?: 0
                    TokenUsage(
                        promptTokens = input,
                        cachedTokens = cacheRead,
                        cacheCreationTokens = cacheCreate,
                        totalTokens = input,
                        model = model
                    )
                } else null
                if (model == null && usage == null) null else SseDelta(reportedModel = model, usage = usage)
            }
            "content_block_delta" -> {
                val delta = obj.obj("delta") ?: return null
                when (delta.str("type")) {
                    "thinking_delta" -> SseDelta(reasoningDelta = delta.str("thinking").orEmpty())
                    "text_delta" -> SseDelta(contentDelta = delta.str("text").orEmpty())
                    else -> null
                }
            }
            "message_delta" -> {
                val out = obj.obj("usage")?.int("output_tokens") ?: return null
                SseDelta(usage = TokenUsage(outputTokens = out, totalTokens = out))
            }
            "message_stop" -> SseDelta(done = true)
            else -> null
        }
    }

    fun parseModelsCatalog(jsonBody: String, @Suppress("UNUSED_PARAMETER") dialect: ApiDialect): List<String> {
        val root = runCatching { json.parseToJsonElement(jsonBody) }.getOrNull() ?: return emptyList()
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> root.arr("data") ?: root.arr("models") ?: root.arr("items")
            else -> null
        } ?: return emptyList()

        return array.mapNotNull { el ->
            when (el) {
                is JsonPrimitive -> el.contentOrNull
                is JsonObject -> {
                    val raw = el.str("id") ?: el.str("name") ?: el.str("model")
                    raw?.removePrefix("models/")
                }
                else -> null
            }?.trim()?.takeIf { it.isNotEmpty() }
        }.distinct()
    }

    fun extractHttpErrorMessage(statusCode: Int, responseBody: String?): String {
        val trimmed = responseBody?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            if (obj != null) {
                extractErrorFromObject(obj)?.let { return it }
            }
            return trimmed.take(260)
        }
        return "HTTP $statusCode"
    }

    fun buildStructuredErrorBlock(providerName: String, statusCode: Int?, rawError: String): String {
        val clean = rawError.trim().ifBlank { "Request failed" }
        val lower = clean.lowercase()
        val isAuth = statusCode == 401 || statusCode == 403 ||
            lower.contains("invalid api key") ||
            lower.contains("incorrect api key") ||
            lower.contains("authentication_error") ||
            lower.contains("unauthorized") ||
            lower.contains("api key not set")
        val isBilling = statusCode == 402 ||
            lower.contains("insufficient_quota") ||
            lower.contains("credit balance") ||
            lower.contains("billing")
        val isMissingModel = statusCode == 404 ||
            lower.contains("model_not_found") ||
            lower.contains("does not exist")
        val isRateLimit = statusCode == 429 || lower.contains("rate limit")
        val isNetwork = statusCode == null && (
            lower.contains("unable to resolve host") ||
                lower.contains("failed to connect") ||
                lower.contains("timeout") ||
                lower.contains("socket")
            )

        val title = when {
            lower.contains("api key not set") || lower.contains("no api key") -> "API Key Not Configured"
            isAuth -> "API Key Rejected"
            isBilling -> "Quota or Billing Issue"
            isRateLimit -> "Rate Limit Exceeded"
            isMissingModel -> "Model or Endpoint Not Found"
            isNetwork -> "Cannot Reach $providerName"
            else -> "$providerName Request Failed"
        }

        val userMessage = when {
            lower.contains("api key not set") || lower.contains("no api key") ->
                "Add an API key for $providerName in API Key Settings before sending messages."
            isAuth ->
                "$providerName rejected this API key. Verify or replace your key in API Key Settings.\n\n$clean"
            isMissingModel ->
                "$providerName could not find this model or endpoint. Fetch models or check the base URL in API Key Settings.\n\n$clean"
            else -> clean
        }

        val action = if (isAuth || isMissingModel || lower.contains("api key not set") || lower.contains("no api key")) {
            "api_key_settings"
        } else null

        val errObj = buildJsonObject {
            put("title", title)
            put("userMessage", userMessage)
            put("shortError", clean.lines().firstOrNull().orEmpty().take(160))
            put("fullError", clean)
            if (statusCode != null) put("errorCode", statusCode)
            if (action != null) put("action", action)
        }
        return "<!-- error -->\n${json.encodeToString(errObj)}\n<!-- /error -->"
    }

    fun formatAssistantContent(
        thoughtText: String,
        answerText: String,
        streamingThought: Boolean,
        errorBlock: String? = null
    ): String {
        val parts = mutableListOf<String>()
        val trimmedThought = thoughtText.trim()
        if (trimmedThought.isNotEmpty()) {
            val tag = if (streamingThought) "<!-- thought:streaming -->" else "<!-- thought -->"
            parts += "$tag\n$trimmedThought\n<!-- /thought -->"
        }
        val trimmedAnswer = answerText.trimEnd()
        if (trimmedAnswer.isNotBlank()) {
            parts += trimmedAnswer
        }
        if (!errorBlock.isNullOrBlank()) {
            parts += errorBlock.trim()
        }
        return parts.joinToString("\n\n").trim()
    }

    fun stripAssistantMetaForHistory(content: String): String =
        content
            .replace(THOUGHT_BLOCK_RE, "")
            .replace(ERROR_BLOCK_RE, "")
            .trim()

    private fun extractErrorFromObject(obj: JsonObject): String? {
        val err = obj["error"] ?: return obj.str("message") ?: obj.str("detail")
        return when (err) {
            is JsonPrimitive -> err.contentOrNull
            is JsonObject -> err.str("message") ?: err.str("error") ?: err.str("type") ?: err.str("code")
            else -> null
        }?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractTextField(el: JsonElement?): String = when (el) {
        is JsonPrimitive -> el.contentOrNull.orEmpty()
        is JsonArray -> el.mapNotNull { item ->
            (item as? JsonObject)?.str("text") ?: (item as? JsonPrimitive)?.contentOrNull
        }.joinToString("")
        else -> ""
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.double(key: String): Double? =
        (this[key] as? JsonPrimitive)?.doubleOrNull

    private fun JsonObject.obj(key: String): JsonObject? =
        this[key] as? JsonObject

    private fun JsonObject.arr(key: String): JsonArray? =
        this[key] as? JsonArray
}
