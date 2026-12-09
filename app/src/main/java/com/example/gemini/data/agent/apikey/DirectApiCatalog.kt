package com.example.gemini.data.agent.apikey

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Entry parsed from the `models.dev/api.json` provider catalog. */
@Serializable
data class CatalogProviderEntry(
    val id: String,
    val name: String,
    val baseUrl: String,
    val dialect: ApiDialect = ApiDialect.OPENAI_COMPAT,
    val docsHint: String = "",
    val npm: String = "",
    val models: List<String> = emptyList()
) {
    fun prioritizedModels(limit: Int = 60): List<String> {
        if (models.isEmpty()) return emptyList()
        val lowerBad = listOf("embedding", "whisper", "tts", "dall-e", "imagine-video", "imagine-image", "moderation", "realtime")
        val (secondary, primary) = models.partition { id ->
            val l = id.lowercase()
            lowerBad.any { it in l }
        }
        return (primary + secondary).distinct().take(limit)
    }

    fun toProviderConfig(): ApiProviderConfig = ApiProviderConfig(
        id = id,
        name = name,
        baseUrl = baseUrl,
        dialect = dialect,
        defaultModels = prioritizedModels(25),
        isBuiltIn = false,
        docsHint = docsHint
    )
}

object ModelsDevCatalogParser {
    const val CATALOG_URL = "https://models.dev/api.json"
    const val ASSET_FILENAME = "models_dev_catalog.json"
    const val CACHE_FILENAME = "models_dev_catalog_cache.json"

    private val json = Json { ignoreUnknownKeys = true }

    private val KNOWN_API_URLS = mapOf(
        "openai" to "https://api.openai.com/v1",
        "anthropic" to "https://api.anthropic.com/v1",
        "xai" to "https://api.x.ai/v1",
        "google" to "https://generativelanguage.googleapis.com/v1beta/openai",
        "openrouter" to "https://openrouter.ai/api/v1",
        "groq" to "https://api.groq.com/openai/v1",
        "cerebras" to "https://api.cerebras.ai/v1",
        "togetherai" to "https://api.together.xyz/v1",
        "mistral" to "https://api.mistral.ai/v1",
        "deepinfra" to "https://api.deepinfra.com/v1/openai",
        "perplexity" to "https://api.perplexity.ai",
        "cohere" to "https://api.cohere.ai/compatibility/v1",
        "venice" to "https://api.venice.ai/api/v1",
        "vercel" to "https://ai-gateway.vercel.sh/v1",
        "aihubmix" to "https://aihubmix.com/v1"
    )

    private val POPULAR_ORDER = listOf(
        "openai", "anthropic", "xai", "google", "openrouter", "deepseek", "groq",
        "mistral", "togetherai", "fireworks-ai", "cerebras", "perplexity", "deepinfra",
        "cohere", "opencode", "huggingface", "nvidia", "moonshotai", "zhipuai",
        "alibaba", "qwen", "github-models", "vercel"
    ).withIndex().associate { it.value to it.index }

    fun inferDialect(id: String, npm: String, baseUrl: String): ApiDialect {
        val cleanId = id.trim().lowercase()
        val cleanNpm = npm.trim().lowercase()
        val cleanUrl = baseUrl.trim().lowercase()
        return if (
            cleanId == "anthropic" ||
            cleanNpm.contains("anthropic") ||
            cleanUrl.contains("api.anthropic.com")
        ) {
            ApiDialect.ANTHROPIC
        } else {
            ApiDialect.OPENAI_COMPAT
        }
    }

    fun inferBaseUrl(id: String, rawApi: String): String {
        val normalized = DirectApiPresets.normalizeBaseUrl(rawApi)
        if (normalized.isNotBlank()) return normalized
        return KNOWN_API_URLS[id.trim().lowercase()].orEmpty()
    }

    /**
     * Parses both raw `https://models.dev/api.json` (`models` as JsonObject map)
     * and the compact cached/bundled catalog format (`models` as JsonArray of IDs).
     */
    fun parse(rawJson: String): List<CatalogProviderEntry> {
        if (rawJson.isBlank()) return emptyList()
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return emptyList()

        val entries = ArrayList<CatalogProviderEntry>(root.size)
        for ((key, value) in root) {
            val obj = value as? JsonObject ?: continue
            val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { key.trim() }
            if (id.isEmpty()) continue
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { id }
            val rawApi = (obj["api"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val npm = (obj["npm"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val doc = (obj["doc"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val baseUrl = inferBaseUrl(id, rawApi)
            val dialect = inferDialect(id, npm, baseUrl)

            val models = when (val mElem = obj["models"]) {
                is JsonObject -> mElem.keys.map { it.trim() }.filter { it.isNotEmpty() }
                is JsonArray -> mElem.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
                else -> emptyList()
            }

            entries += CatalogProviderEntry(
                id = id,
                name = name,
                baseUrl = baseUrl,
                dialect = dialect,
                docsHint = doc.removePrefix("https://").removePrefix("http://").trimEnd('/'),
                npm = npm,
                models = models.distinct()
            )
        }

        return entries.sortedWith(
            compareBy<CatalogProviderEntry>(
                { POPULAR_ORDER[it.id.lowercase()] ?: Int.MAX_VALUE },
                { it.name.lowercase() },
                { it.id.lowercase() }
            )
        )
    }

    fun toCompactCacheJson(entries: List<CatalogProviderEntry>): String {
        val root = buildJsonObject {
            for (entry in entries) {
                put(entry.id, buildJsonObject {
                    put("id", entry.id)
                    put("name", entry.name)
                    put("api", entry.baseUrl)
                    put("npm", entry.npm)
                    put("doc", entry.docsHint)
                    put("models", buildJsonArray {
                        entry.models.forEach { add(JsonPrimitive(it)) }
                    })
                })
            }
        }
        return json.encodeToString(root)
    }

    fun filter(entries: List<CatalogProviderEntry>, query: String): List<CatalogProviderEntry> {
        val q = query.trim()
        if (q.isEmpty()) return entries
        val nameOrId = ArrayList<CatalogProviderEntry>()
        val metadataOrModel = ArrayList<CatalogProviderEntry>()
        for (entry in entries) {
            when {
                entry.name.contains(q, ignoreCase = true) || entry.id.contains(q, ignoreCase = true) ->
                    nameOrId += entry
                entry.docsHint.contains(q, ignoreCase = true) ||
                    entry.baseUrl.contains(q, ignoreCase = true) ||
                    entry.models.any { it.contains(q, ignoreCase = true) } ->
                    metadataOrModel += entry
            }
        }
        return nameOrId + metadataOrModel
    }
}
