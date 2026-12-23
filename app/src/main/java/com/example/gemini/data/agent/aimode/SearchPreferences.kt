package com.example.gemini.data.agent.aimode

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.net.URLEncoder

private val Context.searchDataStore by preferencesDataStore(name = "search_prefs")

/** Tools exposed inside Google Search AI Mode's composer menu (`rns18c_0.json`). */
enum class SearchTool(
    val id: String,
    val label: String,
    val menuText: String,
    val subtitle: String,
    val paramKey: String,
    val paramValue: String
) {
    NONE("none", "Search", "", "Standard AI Mode search", "", ""),
    CREATE_IMAGES("imgn", "Create images", "Create images", "Create images, illustrations, and art", "imgn", "1"),
    CANVAS("rc", "Canvas", "Canvas", "Workspace to create, edit, and save", "rc", "1"),
    TASK_AGENT("task", "Task Agent", "Task Agent", "Multi-step task assistance", "", "");

    companion object {
        fun fromId(raw: String?): SearchTool = when (raw?.trim()?.lowercase()) {
            "imgn", "create_images", "images", "image" -> CREATE_IMAGES
            "rc", "canvas" -> CANVAS
            "task", "task_agent" -> TASK_AGENT
            else -> NONE
        }
    }
}

/** Abstraction over Search preferences so unit tests can use an in-memory fake. */
interface SearchSettingsStore {
    val pageUrl: StateFlow<String>
    val selectedModelId: StateFlow<String>
    val selectedTool: StateFlow<SearchTool>
    val language: StateFlow<String>
    val region: StateFlow<String>
    fun setPageUrl(url: String)
    fun setSelectedModelId(modelId: String)
    fun setSelectedTool(tool: SearchTool)
    fun setLanguage(lang: String)
    fun setRegion(region: String)
}

/** DataStore-backed preferences for the hidden Google Search AI Mode bridge agent. */
class SearchPreferences(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) : SearchSettingsStore {

    private val dataStore = context.applicationContext.searchDataStore

    private val _pageUrl = MutableStateFlow(DEFAULT_URL)
    override val pageUrl: StateFlow<String> = _pageUrl.asStateFlow()

    private val _selectedModelId = MutableStateFlow(DEFAULT_MODEL_ID)
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    private val _selectedTool = MutableStateFlow(SearchTool.NONE)
    override val selectedTool: StateFlow<SearchTool> = _selectedTool.asStateFlow()

    private val _language = MutableStateFlow(DEFAULT_LANG)
    override val language: StateFlow<String> = _language.asStateFlow()

    private val _region = MutableStateFlow(DEFAULT_REGION)
    override val region: StateFlow<String> = _region.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .catch { /* Keep defaults on transient read failure */ }
                .collect { prefs ->
                    prefs[KEY_PAGE_URL]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                        val normalized = normalizeUrl(raw)
                        if (isValidGoogleSearchUrl(normalized)) {
                            _pageUrl.value = normalized
                        } else {
                            setPageUrl(DEFAULT_URL)
                        }
                    }
                    prefs[KEY_SELECTED_MODEL_ID]?.trim()?.takeIf { it.isNotEmpty() }?.let { saved ->
                        val known = SearchPageScript.staticModels.firstOrNull {
                            it.id.equals(saved, ignoreCase = true) ||
                                it.label.equals(saved, ignoreCase = true)
                        }
                        _selectedModelId.value = known?.id ?: saved
                    }
                    _selectedTool.value = SearchTool.fromId(prefs[KEY_TOOL])
                    prefs[KEY_LANG]?.trim()?.takeIf { it.isNotEmpty() }?.let { _language.value = it }
                    prefs[KEY_REGION]?.trim()?.takeIf { it.isNotEmpty() }?.let { _region.value = it }
                }
        }
    }

    override fun setPageUrl(url: String) {
        val normalized = normalizeUrl(url)
        if (!isValidGoogleSearchUrl(normalized)) return
        _pageUrl.value = normalized
        scope.launch {
            runCatching { dataStore.edit { it[KEY_PAGE_URL] = normalized } }
        }
    }

    override fun setSelectedModelId(modelId: String) {
        val clean = modelId.trim().ifEmpty { DEFAULT_MODEL_ID }
        _selectedModelId.value = clean
        scope.launch {
            runCatching { dataStore.edit { it[KEY_SELECTED_MODEL_ID] = clean } }
        }
    }

    override fun setSelectedTool(tool: SearchTool) {
        _selectedTool.value = tool
        scope.launch {
            runCatching { dataStore.edit { it[KEY_TOOL] = tool.id } }
        }
    }

    override fun setLanguage(lang: String) {
        val clean = lang.trim().lowercase().ifEmpty { DEFAULT_LANG }
        _language.value = clean
        scope.launch {
            runCatching { dataStore.edit { it[KEY_LANG] = clean } }
        }
    }

    override fun setRegion(region: String) {
        val clean = region.trim().lowercase().ifEmpty { DEFAULT_REGION }
        _region.value = clean
        scope.launch {
            runCatching { dataStore.edit { it[KEY_REGION] = clean } }
        }
    }

    companion object {
        const val DEFAULT_LANG = "en"
        const val DEFAULT_REGION = "us"
        const val DEFAULT_URL = "https://www.google.com/search?udm=50&hl=en&gl=us"
        const val DEFAULT_MODEL_ID = "hydrogen"

        private val KEY_PAGE_URL = stringPreferencesKey("page_url")
        private val KEY_SELECTED_MODEL_ID = stringPreferencesKey("selected_model_id")
        private val KEY_TOOL = stringPreferencesKey("tool")
        private val KEY_LANG = stringPreferencesKey("lang")
        private val KEY_REGION = stringPreferencesKey("region")

        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return DEFAULT_URL
            return if (trimmed.contains("://")) trimmed else "https://$trimmed"
        }

        fun isValidGoogleSearchUrl(url: String): Boolean =
            SearchPageScript.isGoogleSearchHost(url)

        fun buildSearchUrl(lang: String = DEFAULT_LANG, region: String = DEFAULT_REGION): String {
            val hl = URLEncoder.encode(lang.trim().lowercase().ifEmpty { DEFAULT_LANG }, "UTF-8")
            val gl = URLEncoder.encode(region.trim().lowercase().ifEmpty { DEFAULT_REGION }, "UTF-8")
            return "https://www.google.com/search?udm=50&hl=$hl&gl=$gl"
        }
    }
}
