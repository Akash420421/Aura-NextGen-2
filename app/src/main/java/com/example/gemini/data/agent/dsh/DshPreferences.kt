package com.example.gemini.data.agent.dsh

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * dsh choices the app remembers: the model and reasoning effort for new chats. A model is "provider/model" (provider
 * ids never hold a "/", model ids may: "openrouter/deepseek/deepseek-v4-flash"). Blank = dsh's default route
 * (Settings → DeepSeek Harness → Providers).
 */
class DshPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("dsh_prefs", Context.MODE_PRIVATE)

    private val _model = MutableStateFlow(prefs.getString(KEY_MODEL, "").orEmpty())
    val model: StateFlow<String> = _model.asStateFlow()

    private val _effort = MutableStateFlow(prefs.getString(KEY_EFFORT, "").orEmpty())
    /** Reasoning effort ("low", "high", "max"…); blank = the model's default. */
    val effort: StateFlow<String> = _effort.asStateFlow()

    fun setModel(id: String) {
        prefs.edit().putString(KEY_MODEL, id).apply()
        _model.value = id
    }

    fun setEffort(effort: String) {
        prefs.edit().putString(KEY_EFFORT, effort).apply()
        _effort.value = effort
    }

    /** The model picker's provider chip last picked ("" = All). */
    fun pickerProvider(): String = prefs.getString(KEY_PICKER_PROVIDER, "").orEmpty()

    fun setPickerProvider(id: String) {
        prefs.edit().putString(KEY_PICKER_PROVIDER, id).apply()
    }

    companion object {
        private const val KEY_MODEL = "model"
        private const val KEY_EFFORT = "effort"
        private const val KEY_PICKER_PROVIDER = "picker_provider"

        /** "provider" + "model" → "provider/model" ("" when either is missing). */
        fun join(provider: String?, model: String?): String =
            if (provider.isNullOrBlank() || model.isNullOrBlank()) "" else "$provider/$model"

        /** "provider/model" → provider. */
        fun providerOf(id: String): String = id.substringBefore('/', "")

        /** "provider/model" → model. */
        fun modelOf(id: String): String = id.substringAfter('/', id)
    }
}
