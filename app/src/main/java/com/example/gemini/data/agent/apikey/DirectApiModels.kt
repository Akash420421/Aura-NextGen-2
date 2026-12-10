package com.example.gemini.data.agent.apikey

import com.example.gemini.domain.model.ChatMessage
import kotlinx.serialization.Serializable

/** Wire protocol supported by Direct API Key providers. */
@Serializable
enum class ApiDialect {
    OPENAI_COMPAT,
    ANTHROPIC
}

/** Provider definition (either built-in preset or user-added custom endpoint). */
@Serializable
data class ApiProviderConfig(
    val id: String,
    val name: String,
    val baseUrl: String,
    val dialect: ApiDialect = ApiDialect.OPENAI_COMPAT,
    val defaultModels: List<String> = emptyList(),
    val isBuiltIn: Boolean = false,
    val docsHint: String = "",
    val systemPrompt: String = ""
)

@Serializable
data class DirectApiTestStatus(
    val ok: Boolean,
    val message: String,
    val checkedAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class StoredDirectConversation(
    val id: String,
    val title: String,
    val modelId: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val archived: Boolean = false,
    val workspaceUri: String = ""
)

@Serializable
data class StoredDirectChatFile(
    val id: String,
    val messages: List<ChatMessage> = emptyList()
)

object DirectApiPresets {
    const val MODEL_SEP = "::"

    val BUILT_IN: List<ApiProviderConfig> = listOf(
        ApiProviderConfig(
            id = "openai",
            name = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            dialect = ApiDialect.OPENAI_COMPAT,
            defaultModels = listOf("gpt-4o", "gpt-4o-mini", "o3-mini"),
            isBuiltIn = true,
            docsHint = "platform.openai.com/api-keys"
        ),
        ApiProviderConfig(
            id = "xai",
            name = "SuperGrok (xAI)",
            baseUrl = "https://api.x.ai/v1",
            dialect = ApiDialect.OPENAI_COMPAT,
            defaultModels = listOf("grok-3", "grok-3-mini", "grok-2-latest"),
            isBuiltIn = true,
            docsHint = "console.x.ai"
        ),
        ApiProviderConfig(
            id = "anthropic",
            name = "Anthropic",
            baseUrl = "https://api.anthropic.com/v1",
            dialect = ApiDialect.ANTHROPIC,
            defaultModels = listOf(
                "claude-sonnet-4-20250514",
                "claude-3-7-sonnet-20250219",
                "claude-3-5-haiku-20241022"
            ),
            isBuiltIn = true,
            docsHint = "console.anthropic.com"
        ),
        ApiProviderConfig(
            id = "openrouter",
            name = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            dialect = ApiDialect.OPENAI_COMPAT,
            defaultModels = listOf(
                "anthropic/claude-sonnet-4",
                "openai/gpt-4o",
                "google/gemini-2.5-pro"
            ),
            isBuiltIn = true,
            docsHint = "openrouter.ai/keys"
        ),
        ApiProviderConfig(
            id = "google",
            name = "Google Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            dialect = ApiDialect.OPENAI_COMPAT,
            defaultModels = listOf("gemini-2.5-pro", "gemini-2.5-flash", "gemini-2.5-flash-lite"),
            isBuiltIn = true,
            docsHint = "aistudio.google.com/apikey"
        )
    )

    fun makeFullModelId(providerId: String, modelId: String): String =
        "${providerId.trim()}$MODEL_SEP${modelId.trim()}"

    fun parseFullModelId(fullId: String): Pair<String, String>? {
        val idx = fullId.indexOf(MODEL_SEP)
        if (idx <= 0 || idx + MODEL_SEP.length >= fullId.length) return null
        val p = fullId.substring(0, idx).trim()
        val m = fullId.substring(idx + MODEL_SEP.length).trim()
        if (p.isEmpty() || m.isEmpty()) return null
        return p to m
    }

    /** Normalizes user-entered URLs so `/chat/completions`, `/messages`, `/models`, and trailing slashes don't duplicate. */
    fun normalizeBaseUrl(raw: String): String {
        var url = raw.trim().trimEnd('/')
        val suffixes = listOf("/chat/completions", "/messages", "/models")
        for (suffix in suffixes) {
            if (url.endsWith(suffix, ignoreCase = true)) {
                url = url.dropLast(suffix.length).trimEnd('/')
            }
        }
        return url
    }
}
