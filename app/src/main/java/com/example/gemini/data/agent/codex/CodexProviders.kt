package com.example.gemini.data.agent.codex

import kotlinx.serialization.Serializable

// ---------------------------------------------------------------- custom providers (/api/codex/providers)

/** One model of a custom provider. */
@Serializable
data class CodexProviderModel(
    val id: String,
    val name: String? = null,
    /** Context window in tokens; 0 = the provider's default, else Codex's 272K. */
    val context_length: Long = 0,
    val max_output_tokens: Long = 0,
    /** Reasoning efforts the model takes, least first; empty = no reasoning parameter is sent. */
    val efforts: List<String> = emptyList(),
    val default_effort: String = "",
    /** The model reads images. */
    val images: Boolean = false,
    /** Where a fetched model's capabilities came from ("endpoint + models.dev"); not saved. */
    val detected: String = ""
)

/**
 * An OpenAI Responses-compatible API (Sail, OpenRouter, a gateway, a local server). Codex calls {base_url}/responses.
 * The bridge never sends the key back, only [api_key_hint].
 */
@Serializable
data class CodexProvider(
    val id: String = "",
    val name: String = "",
    val base_url: String = "",
    /** Only sent when saving; blank keeps the saved key. */
    val api_key: String? = null,
    val api_key_hint: String? = null,
    /** The key is read by Codex from this environment variable on the server instead. */
    val env_key: String = "",
    val headers: Map<String, String> = emptyMap(),
    val query_params: Map<String, String> = emptyMap(),
    /** Send the Codex CLI's client name ("codex_cli_rs") instead of "aura", for relays that only take official clients. */
    val official_client: Boolean = false,
    /** 0 = Codex's default, -1 = never retry, otherwise 1..10. */
    val max_retries: Int = 0,
    /** A reply whose stream sends nothing for this long ends (0 = Codex's default). */
    val idle_timeout_sec: Int = 0,
    /** Context window of models that have none of their own; 0 = Codex's 272K. */
    val default_context: Long = 0,
    /** The id it had in config.toml when it was imported (chats started there keep working). */
    val config_id: String = "",
    val models: List<CodexProviderModel> = emptyList()
)

/** A provider set up by hand in config.toml. */
@Serializable
data class CodexConfigProvider(
    val id: String = "",
    val name: String = "",
    val base_url: String = "",
    /** config.toml's model_provider is this one: every chat on Codex's own models goes to it. */
    val default: Boolean = false,
    val imported: Boolean = false
)

@Serializable
data class CodexProvidersResponse(
    val success: Boolean = false,
    val providers: List<CodexProvider> = emptyList(),
    /** Only when asked for (the providers page): config.toml's own providers. */
    val config_providers: List<CodexConfigProvider>? = null,
    /** config.toml sends chats on Codex's own models to this provider instead of the ChatGPT login. */
    val config_default: String? = null,
    val error: String? = null
)

@Serializable
data class CodexProviderResponse(
    val success: Boolean = false,
    val provider: CodexProvider? = null,
    val error: String? = null,
    val warning: String? = null,
    /** An imported provider whose key could not be found: it has to be entered. */
    val needs_key: Boolean = false
)

@Serializable
data class CodexProviderTestResult(
    val ok: Boolean = false,
    val status: Int = 0,
    val latency_ms: Long = 0,
    val model: String = "",
    val reply: String = "",
    val error: String = "",
    val hint: String = "",
    val url: String = ""
)

@Serializable
data class CodexProviderTestResponse(val success: Boolean = false, val result: CodexProviderTestResult? = null, val error: String? = null)

@Serializable
data class CodexFetchModelsResponse(val success: Boolean = false, val models: List<CodexProviderModel> = emptyList(), val error: String? = null)

@Serializable
data class CodexSwitchResponse(val success: Boolean = false, val threadId: String? = null, val forked: Boolean = false, val error: String? = null)

/** A move of the chat on screen to another provider, waiting for the user's answer. */
data class CodexProviderSwitch(val modelId: String, val fromLabel: String, val toLabel: String)

/** "@provider/model" → the provider id; "" for a model of Codex's own provider. */
fun codexProviderOf(modelId: String?): String =
    if (modelId != null && modelId.startsWith("@") && modelId.indexOf('/') > 1) modelId.substring(1, modelId.indexOf('/')) else ""

/** "@provider/model" → "model"; anything else as it is. */
fun codexRawModel(modelId: String): String = if (codexProviderOf(modelId).isNotEmpty()) modelId.substringAfter('/') else modelId

/** "1M" / "1.5M" / "384K" / "900". */
fun codexTokenLabel(n: Long): String = when {
    n >= 1_000_000 -> {
        val m = Math.round(n / 100_000.0) / 10.0
        if (m % 1.0 == 0.0) "${m.toLong()}M" else String.format(java.util.Locale.US, "%.1fM", m)
    }
    n >= 1000 -> "${(n + 500) / 1000}K"
    else -> n.toString()
}

/** "1M context · 384K output", or null when the window is not known. */
fun CodexProviderModel.sizeLabel(provider: CodexProvider? = null): String? {
    val ctx = context_length.takeIf { it > 0 } ?: provider?.default_context?.takeIf { it > 0 } ?: return null
    return if (max_output_tokens > 0) "${codexTokenLabel(ctx)} context · ${codexTokenLabel(max_output_tokens)} output"
    else "${codexTokenLabel(ctx)} context"
}

/** "efforts low–max" or "no reasoning". */
fun CodexProviderModel.effortLabel(): String =
    if (efforts.isEmpty()) "no reasoning"
    else "efforts " + if (efforts.size == 1) efforts.first() else "${efforts.first()}–${efforts.last()}"
