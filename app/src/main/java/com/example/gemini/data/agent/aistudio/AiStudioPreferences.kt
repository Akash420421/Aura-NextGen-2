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

/** Execution modes offered by Google AI Studio Build's composer selector. */
enum class AiStudioMode(
    val id: String,
    val label: String,
    val subtitle: String,
    val locked: Boolean = false
) {
    DEFAULT("default", "Default", "Builds straight away"),
    PLAN("plan", "Plan", "Plans before building"),
    MAX("max", "Max", "Locked in AI Studio", locked = true);

    companion object {
        fun fromId(raw: String?): AiStudioMode =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}

/** Abstraction over AI Studio settings so unit tests can use an in-memory fake. */
interface AiStudioSettingsStore {
    val pageUrl: StateFlow<String>
    val selectedModelId: StateFlow<String>
    val selectedMode: StateFlow<AiStudioMode>
    val cachedPlan: StateFlow<String>
    val customInstructions: StateFlow<String>
    fun setPageUrl(url: String)
    fun setSelectedModelId(modelId: String)
    fun setSelectedMode(mode: AiStudioMode)
    fun setCachedPlan(plan: String)
    fun setCustomInstructions(text: String)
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

    private val _selectedMode = MutableStateFlow(AiStudioMode.DEFAULT)
    override val selectedMode: StateFlow<AiStudioMode> = _selectedMode.asStateFlow()

    private val _cachedPlan = MutableStateFlow("")
    override val cachedPlan: StateFlow<String> = _cachedPlan.asStateFlow()

    private val _customInstructions = MutableStateFlow("")
    override val customInstructions: StateFlow<String> = _customInstructions.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .catch { /* Ignore transient read failures and keep defaults */ }
                .collect { prefs ->
                    val storedUrl = prefs[KEY_PAGE_URL]?.trim()
                    if (!storedUrl.isNullOrEmpty()) {
                        val normalized = normalizeUrl(storedUrl)
                        if (isLegacyBuildUrl(normalized)) {
                            // Old default /app/build is retired; AI Studio Build now lives at /app/apps.
                            setPageUrl(DEFAULT_URL)
                        } else {
                            _pageUrl.value = normalized
                        }
                    }
                    val storedModel = prefs[KEY_SELECTED_MODEL_ID]?.trim()
                    if (!storedModel.isNullOrEmpty()) {
                        val known = AiStudioPageScript.staticModels.firstOrNull {
                            it.id.equals(storedModel, ignoreCase = true) ||
                                it.label.equals(storedModel, ignoreCase = true)
                        }
                        if (known != null) {
                            _selectedModelId.value = known.id
                        } else {
                            // Migrate retired model ids (e.g. gemini-2.5-pro / gemini-3-flash) to the current default.
                            setSelectedModelId(DEFAULT_MODEL_ID)
                        }
                    }
                    val storedMode = AiStudioMode.fromId(prefs[KEY_MODE])
                    _selectedMode.value = if (storedMode.locked) AiStudioMode.DEFAULT else storedMode
                    val storedPlan = AiStudioPageScript.sanitizePlan(prefs[KEY_CACHED_PLAN])
                    if (storedPlan != null) {
                        _cachedPlan.value = storedPlan
                    }
                    prefs[KEY_CUSTOM_INSTRUCTIONS]?.let { saved ->
                        _customInstructions.value = saved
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

    override fun setSelectedMode(mode: AiStudioMode) {
        val resolved = if (mode.locked) AiStudioMode.DEFAULT else mode
        _selectedMode.value = resolved
        scope.launch {
            runCatching {
                dataStore.edit { prefs ->
                    prefs[KEY_MODE] = resolved.id
                }
            }
        }
    }

    override fun setCachedPlan(plan: String) {
        val clean = if (plan.isBlank()) "" else (AiStudioPageScript.sanitizePlan(plan) ?: return)
        _cachedPlan.value = clean
        scope.launch {
            runCatching {
                dataStore.edit { prefs ->
                    if (clean.isEmpty()) {
                        prefs.remove(KEY_CACHED_PLAN)
                    } else {
                        prefs[KEY_CACHED_PLAN] = clean
                    }
                }
            }
        }
    }

    override fun setCustomInstructions(text: String) {
        _customInstructions.value = text
        scope.launch {
            runCatching {
                dataStore.edit { prefs ->
                    if (text.isEmpty()) {
                        prefs.remove(KEY_CUSTOM_INSTRUCTIONS)
                    } else {
                        prefs[KEY_CUSTOM_INSTRUCTIONS] = text
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_URL = "https://aistudio.google.com/app/apps"
        const val LANDING_URL = "https://aistudio.google.com/app/apps"
        const val DEFAULT_MODEL_ID = "gemini-helium"

        private val KEY_PAGE_URL = stringPreferencesKey("page_url")
        private val KEY_SELECTED_MODEL_ID = stringPreferencesKey("selected_model_id")
        private val KEY_MODE = stringPreferencesKey("mode")
        private val KEY_CACHED_PLAN = stringPreferencesKey("cached_plan")
        private val KEY_CUSTOM_INSTRUCTIONS = stringPreferencesKey("custom_instructions")

        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return DEFAULT_URL
            return if (trimmed.contains("://")) trimmed else "https://$trimmed"
        }

        private fun isLegacyBuildUrl(url: String): Boolean {
            val clean = url.substringBefore('?').substringBefore('#').trimEnd('/').lowercase()
            return clean == "https://aistudio.google.com/app/build" ||
                clean == "https://aistudio.google.com/app/prompts/new_chat"
        }
    }
}
