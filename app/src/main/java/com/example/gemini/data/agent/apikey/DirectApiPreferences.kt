package com.example.gemini.data.agent.apikey

import android.content.Context
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ModelFamily
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Local settings for the standalone `API Key` tier: encrypted API keys, built-in + custom endpoints,
 * cached or manually added model IDs, and selected default model (`providerId::modelId`).
 */
class DirectApiPreferences(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _providers = MutableStateFlow<List<ApiProviderConfig>>(emptyList())
    val providers: StateFlow<List<ApiProviderConfig>> = _providers.asStateFlow()

    private val _configuredProviderIds = MutableStateFlow<Set<String>>(emptySet())
    val configuredProviderIds: StateFlow<Set<String>> = _configuredProviderIds.asStateFlow()

    private val _cachedModelsByProvider = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val cachedModelsByProvider: StateFlow<Map<String, List<String>>> = _cachedModelsByProvider.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow("")
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    private val _testStatuses = MutableStateFlow<Map<String, DirectApiTestStatus>>(emptyMap())
    val testStatuses: StateFlow<Map<String, DirectApiTestStatus>> = _testStatuses.asStateFlow()

    private val _catalogProviders = MutableStateFlow<List<CatalogProviderEntry>>(emptyList())
    val catalogProviders: StateFlow<List<CatalogProviderEntry>> = _catalogProviders.asStateFlow()

    private val _catalogUpdatedAtMs = MutableStateFlow(prefs.getLong(KEY_CATALOG_UPDATED_AT, 0L))
    val catalogUpdatedAtMs: StateFlow<Long> = _catalogUpdatedAtMs.asStateFlow()

    init {
        reloadAll()
    }

    fun reloadAll() {
        val custom = loadCustomProviders()
        val overrides = loadBaseUrlOverrides()
        val mergedBuiltIn = DirectApiPresets.BUILT_IN.map { preset ->
            val overrideUrl = overrides[preset.id]
            if (!overrideUrl.isNullOrBlank()) preset.copy(baseUrl = overrideUrl) else preset
        }
        val customIds = custom.map { it.id }.toSet()
        val allProviders = mergedBuiltIn.filter { it.id !in customIds } + custom
        _providers.value = allProviders

        val configured = allProviders
            .filter { !getApiKey(it.id).isNullOrBlank() }
            .map { it.id }
            .toSet()
        _configuredProviderIds.value = configured

        val cachedModels = loadModelsMap()
        _cachedModelsByProvider.value = cachedModels
        _testStatuses.value = loadTestStatuses()

        val models = buildAiModelList(allProviders, configured, cachedModels)
        _availableModels.value = models

        val saved = prefs.getString(KEY_SELECTED_MODEL, "")?.trim().orEmpty()
        val resolved = when {
            saved.isNotBlank() && models.any { it.id == saved } -> saved
            saved.isNotBlank() && DirectApiPresets.parseFullModelId(saved)?.first in configured -> saved
            else -> models.firstOrNull()?.id.orEmpty()
        }
        _selectedModelId.value = resolved
    }

    fun getApiKey(providerId: String): String? =
        ApiKeyCrypto.decrypt(prefs.getString("$KEY_API_PREFIX$providerId", null))

    fun maskedKey(providerId: String): String =
        ApiKeyCrypto.maskKey(getApiKey(providerId))

    fun hasAnyConfiguredKey(): Boolean = _configuredProviderIds.value.isNotEmpty()

    fun setApiKey(providerId: String, rawKey: String) {
        val clean = rawKey.trim()
        prefs.edit().apply {
            if (clean.isEmpty()) {
                remove("$KEY_API_PREFIX$providerId")
            } else {
                putString("$KEY_API_PREFIX$providerId", ApiKeyCrypto.encrypt(clean))
            }
        }.apply()
        clearTestStatus(providerId)
        reloadAll()
    }

    fun updateProviderBaseUrl(providerId: String, baseUrl: String) {
        val normalized = DirectApiPresets.normalizeBaseUrl(baseUrl)
        val builtIn = DirectApiPresets.BUILT_IN.find { it.id == providerId }
        if (builtIn != null) {
            val overrides = loadBaseUrlOverrides().toMutableMap()
            if (normalized.isBlank() || normalized == builtIn.baseUrl) {
                overrides.remove(providerId)
            } else {
                overrides[providerId] = normalized
            }
            prefs.edit().putString(KEY_URL_OVERRIDES, json.encodeToString(overrides)).apply()
        } else {
            val custom = loadCustomProviders().map {
                if (it.id == providerId) it.copy(baseUrl = normalized.ifBlank { it.baseUrl }) else it
            }
            prefs.edit().putString(KEY_CUSTOM_PROVIDERS, json.encodeToString(custom)).apply()
        }
        clearTestStatus(providerId)
        reloadAll()
    }

    fun upsertCustomProvider(provider: ApiProviderConfig, initialApiKey: String? = null) {
        val cleanId = provider.id.trim().lowercase()
            .replace(Regex("[^a-z0-9_-]"), "-")
            .trim('-')
            .ifBlank { "custom-${System.currentTimeMillis()}" }
        val normalized = provider.copy(
            id = cleanId,
            name = provider.name.trim().ifBlank { cleanId },
            baseUrl = DirectApiPresets.normalizeBaseUrl(provider.baseUrl),
            isBuiltIn = false,
            defaultModels = provider.defaultModels.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        )
        val current = loadCustomProviders().filterNot { it.id == cleanId }.toMutableList()
        current.add(normalized)
        prefs.edit().putString(KEY_CUSTOM_PROVIDERS, json.encodeToString(current)).apply()
        if (normalized.defaultModels.isNotEmpty()) {
            setProviderModels(cleanId, normalized.defaultModels, reload = false)
        }
        if (!initialApiKey.isNullOrBlank()) {
            prefs.edit().putString("$KEY_API_PREFIX$cleanId", ApiKeyCrypto.encrypt(initialApiKey.trim())).apply()
        }
        reloadAll()
    }

    fun deleteCustomProvider(providerId: String) {
        if (DirectApiPresets.BUILT_IN.any { it.id == providerId }) return
        val remaining = loadCustomProviders().filterNot { it.id == providerId }
        val models = loadModelsMap().toMutableMap().apply { remove(providerId) }
        val statuses = loadTestStatuses().toMutableMap().apply { remove(providerId) }
        prefs.edit()
            .putString(KEY_CUSTOM_PROVIDERS, json.encodeToString(remaining))
            .putString(KEY_MODELS_MAP, json.encodeToString(models))
            .putString(KEY_TEST_STATUSES, json.encodeToString(statuses))
            .remove("$KEY_API_PREFIX$providerId")
            .apply()
        reloadAll()
    }

    fun modelsForProvider(providerId: String): List<String> {
        val cached = _cachedModelsByProvider.value[providerId].orEmpty()
        val defaults = _providers.value.find { it.id == providerId }?.defaultModels.orEmpty()
        return (cached + defaults).distinct()
    }

    fun setProviderModels(providerId: String, models: List<String>, reload: Boolean = true) {
        val clean = models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val current = loadModelsMap().toMutableMap()
        if (clean.isEmpty()) current.remove(providerId) else current[providerId] = clean
        prefs.edit().putString(KEY_MODELS_MAP, json.encodeToString(current)).apply()
        if (reload) reloadAll()
    }

    fun addCustomModel(providerId: String, modelId: String) {
        val clean = modelId.trim()
        if (clean.isEmpty()) return
        val merged = (listOf(clean) + modelsForProvider(providerId)).distinct()
        setProviderModels(providerId, merged)
        setSelectedModel(DirectApiPresets.makeFullModelId(providerId, clean))
    }

    fun removeCustomModel(providerId: String, modelId: String) {
        val current = (loadModelsMap()[providerId] ?: modelsForProvider(providerId)).filterNot { it == modelId }
        setProviderModels(providerId, current)
    }

    fun setSelectedModel(fullModelId: String) {
        val clean = fullModelId.trim()
        prefs.edit().putString(KEY_SELECTED_MODEL, clean).apply()
        _selectedModelId.value = clean
    }

    fun setTestStatus(providerId: String, ok: Boolean, message: String) {
        val current = loadTestStatuses().toMutableMap()
        current[providerId] = DirectApiTestStatus(ok = ok, message = message, checkedAtMs = System.currentTimeMillis())
        prefs.edit().putString(KEY_TEST_STATUSES, json.encodeToString(current)).apply()
        _testStatuses.value = current
    }

    /** Loads cached `models.dev` catalog from `filesDir` with fallback to bundled `assets/models_dev_catalog.json`. */
    fun loadCachedOrBundledCatalog(): List<CatalogProviderEntry> {
        val cacheFile = File(appContext.filesDir, ModelsDevCatalogParser.CACHE_FILENAME)
        val cachedParsed = runCatching {
            if (cacheFile.exists() && cacheFile.length() > 16L) {
                ModelsDevCatalogParser.parse(cacheFile.readText())
            } else emptyList()
        }.getOrDefault(emptyList())

        val resolved = if (cachedParsed.isNotEmpty()) {
            cachedParsed
        } else {
            runCatching {
                appContext.assets.open(ModelsDevCatalogParser.ASSET_FILENAME)
                    .bufferedReader().use { ModelsDevCatalogParser.parse(it.readText()) }
            }.getOrDefault(emptyList())
        }
        if (resolved.isNotEmpty()) {
            _catalogProviders.value = resolved
        }
        return resolved
    }

    fun saveCatalogSnapshot(entries: List<CatalogProviderEntry>) {
        if (entries.isEmpty()) return
        val compact = ModelsDevCatalogParser.toCompactCacheJson(entries)
        val cacheFile = File(appContext.filesDir, ModelsDevCatalogParser.CACHE_FILENAME)
        cacheFile.writeText(compact)
        val now = System.currentTimeMillis()
        prefs.edit().putLong(KEY_CATALOG_UPDATED_AT, now).apply()
        _catalogUpdatedAtMs.value = now
        _catalogProviders.value = entries
    }

    /** Adds or updates a provider from the `models.dev` catalog and returns its normalized provider ID. */
    fun addFromCatalog(
        entry: CatalogProviderEntry,
        initialApiKey: String? = null,
        customBaseUrl: String? = null
    ): String {
        val cleanId = entry.id.trim().lowercase()
            .replace(Regex("[^a-z0-9_-]"), "-")
            .trim('-')
            .ifBlank { "custom-${System.currentTimeMillis()}" }
        val builtIn = DirectApiPresets.BUILT_IN.find { it.id == cleanId }
        val catalogModels = entry.prioritizedModels(80)
        if (builtIn != null) {
            if (!customBaseUrl.isNullOrBlank()) {
                updateProviderBaseUrl(builtIn.id, customBaseUrl)
            }
            if (catalogModels.isNotEmpty()) {
                val merged = (modelsForProvider(builtIn.id) + catalogModels).distinct()
                setProviderModels(builtIn.id, merged, reload = false)
            }
            if (!initialApiKey.isNullOrBlank()) {
                setApiKey(builtIn.id, initialApiKey)
            } else {
                reloadAll()
            }
            return builtIn.id
        }

        val resolvedUrl = DirectApiPresets.normalizeBaseUrl(customBaseUrl ?: entry.baseUrl)
        val cfg = entry.toProviderConfig().copy(
            id = cleanId,
            baseUrl = resolvedUrl,
            defaultModels = catalogModels.take(30)
        )
        upsertCustomProvider(cfg, initialApiKey = initialApiKey)
        if (catalogModels.isNotEmpty()) {
            val merged = (modelsForProvider(cleanId) + catalogModels).distinct()
            setProviderModels(cleanId, merged)
        }
        return cleanId
    }

    private fun clearTestStatus(providerId: String) {
        val current = loadTestStatuses().toMutableMap()
        if (current.remove(providerId) != null) {
            prefs.edit().putString(KEY_TEST_STATUSES, json.encodeToString(current)).apply()
            _testStatuses.value = current
        }
    }

    private fun buildAiModelList(
        providers: List<ApiProviderConfig>,
        configured: Set<String>,
        cachedModels: Map<String, List<String>>
    ): List<AiModel> {
        val result = mutableListOf<AiModel>()
        for (provider in providers) {
            if (provider.id !in configured) continue
            val ids = (cachedModels[provider.id].orEmpty() + provider.defaultModels).distinct()
            for ((index, rawId) in ids.withIndex()) {
                val fullId = DirectApiPresets.makeFullModelId(provider.id, rawId)
                val family = when {
                    rawId.contains("claude", ignoreCase = true) -> ModelFamily.CLAUDE
                    rawId.contains("gemini", ignoreCase = true) -> ModelFamily.GEMINI
                    else -> ModelFamily.OTHER
                }
                val thinking = rawId.contains("thinking", ignoreCase = true) ||
                    rawId.contains("reason", ignoreCase = true) ||
                    rawId.contains("o1", ignoreCase = true) ||
                    rawId.contains("o3", ignoreCase = true) ||
                    rawId.contains("r1", ignoreCase = true) ||
                    rawId.contains("grok-3", ignoreCase = true) ||
                    rawId.contains("claude-3-7", ignoreCase = true) ||
                    rawId.contains("claude-sonnet-4", ignoreCase = true) ||
                    rawId.contains("gemini-2.5", ignoreCase = true)
                result += AiModel(
                    id = fullId,
                    displayName = rawId,
                    family = family,
                    supportsThinking = thinking,
                    description = "${provider.name} · ${if (provider.dialect == ApiDialect.ANTHROPIC) "Anthropic API" else "OpenAI-compat"}",
                    isDefault = result.isEmpty() && index == 0,
                    key = fullId,
                    baseName = rawId,
                    tier = provider.name
                )
            }
        }
        return result
    }

    private fun loadCustomProviders(): List<ApiProviderConfig> {
        val raw = prefs.getString(KEY_CUSTOM_PROVIDERS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<ApiProviderConfig>>(raw) }.getOrDefault(emptyList())
    }

    private fun loadBaseUrlOverrides(): Map<String, String> {
        val raw = prefs.getString(KEY_URL_OVERRIDES, null) ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
    }

    private fun loadModelsMap(): Map<String, List<String>> {
        val raw = prefs.getString(KEY_MODELS_MAP, null) ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, List<String>>>(raw) }.getOrDefault(emptyMap())
    }

    private fun loadTestStatuses(): Map<String, DirectApiTestStatus> {
        val raw = prefs.getString(KEY_TEST_STATUSES, null) ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, DirectApiTestStatus>>(raw) }.getOrDefault(emptyMap())
    }

    companion object {
        private const val PREFS_NAME = "aura_direct_api_prefs"
        private const val KEY_API_PREFIX = "key_"
        private const val KEY_CUSTOM_PROVIDERS = "custom_providers_json"
        private const val KEY_URL_OVERRIDES = "override_urls_json"
        private const val KEY_MODELS_MAP = "models_json"
        private const val KEY_SELECTED_MODEL = "selected_model"
        private const val KEY_TEST_STATUSES = "test_status_json"
        private const val KEY_CATALOG_UPDATED_AT = "models_dev_catalog_updated_at"
    }
}
