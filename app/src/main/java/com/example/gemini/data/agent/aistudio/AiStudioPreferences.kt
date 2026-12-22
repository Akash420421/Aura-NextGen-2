package com.example.gemini.data.agent.aistudio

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

private val Context.aiStudioDataStore by preferencesDataStore(name = "aistudio_prefs")

/** Abstraction over AI Studio settings so unit tests can use an in-memory fake. */
interface AiStudioSettingsStore {
    val pageUrl: StateFlow<String>
    val selectedModelId: StateFlow<String>
    fun setPageUrl(url: String)
    fun setSelectedModelId(modelId: String)
}

/** DataStore-backed preferences for the hidden AI Studio Build-page agent. */
class AiStudioPreferences(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) : AiStudioSettingsStore {

    private val dataStore = context.applicationContext.aiStudioDataStore

    private val _pageUrl = MutableStateFlow(DEFAULT_URL)
    override val pageUrl: StateFlow<String> = _pageUrl.asStateFlow()

    private val _selectedModelId = MutableStateFlow(DEFAULT_MODEL_ID)
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .catch { /* Ignore transient read failures and keep defaults */ }
                .collect { prefs ->
                    val storedUrl = prefs[KEY_PAGE_URL]?.trim()
                    if (!storedUrl.isNullOrEmpty()) {
                        _pageUrl.value = normalizeUrl(storedUrl)
                    }
                    val storedModel = prefs[KEY_SELECTED_MODEL_ID]?.trim()
                    if (!storedModel.isNullOrEmpty()) {
                        _selectedModelId.value = storedModel
                    }
                }
        }
    }

    override fun setPageUrl(url: String) {
        val normalized = normalizeUrl(url)
        _pageUrl.value = normalized
        scope.launch {
            runCatching {
                dataStore.edit { prefs ->
                    prefs[KEY_PAGE_URL] = normalized
                }
            }
        }
    }

    override fun setSelectedModelId(modelId: String) {
        val clean = modelId.trim().ifEmpty { DEFAULT_MODEL_ID }
        _selectedModelId.value = clean
        scope.launch {
            runCatching {
                dataStore.edit { prefs ->
                    prefs[KEY_SELECTED_MODEL_ID] = clean
                }
            }
        }
    }

    companion object {
        const val DEFAULT_URL = "https://aistudio.google.com/app/build"
        const val DEFAULT_MODEL_ID = "gemini-2.5-pro"

        private val KEY_PAGE_URL = stringPreferencesKey("page_url")
        private val KEY_SELECTED_MODEL_ID = stringPreferencesKey("selected_model_id")

        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return DEFAULT_URL
            return if (trimmed.contains("://")) trimmed else "https://$trimmed"
        }
    }
}
