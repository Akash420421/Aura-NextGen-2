package com.example.gemini.data.agent.zcode

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Persisted preferences for ZCode (model ref, thinking/thought level, and execution mode). */
class ZcodePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("zcode_prefs", Context.MODE_PRIVATE)

    private val _model = MutableStateFlow(prefs.getString(KEY_MODEL, "").orEmpty())
    /** Composite `"providerId/modelId"` or blank for ZCode's configured default. */
    val model: StateFlow<String> = _model.asStateFlow()

    private val _thoughtLevel = MutableStateFlow(prefs.getString(KEY_THOUGHT_LEVEL, "enabled").orEmpty().ifBlank { "enabled" })
    val thoughtLevel: StateFlow<String> = _thoughtLevel.asStateFlow()

    private val _permissionMode = MutableStateFlow(prefs.getString(KEY_MODE, MODE_BUILD).orEmpty().ifBlank { MODE_BUILD })
    val permissionMode: StateFlow<String> = _permissionMode.asStateFlow()

    fun setModel(id: String) {
        prefs.edit().putString(KEY_MODEL, id).apply()
        _model.value = id
    }

    fun setThoughtLevel(level: String) {
        val clean = level.trim().ifBlank { "enabled" }
        prefs.edit().putString(KEY_THOUGHT_LEVEL, clean).apply()
        _thoughtLevel.value = clean
    }

    fun setPermissionMode(mode: String) {
        val clean = if (mode in MODES) mode else MODE_BUILD
        prefs.edit().putString(KEY_MODE, clean).apply()
        _permissionMode.value = clean
    }

    companion object {
        private const val KEY_MODEL = "model"
        private const val KEY_THOUGHT_LEVEL = "thought_level"
        private const val KEY_MODE = "permission_mode"

        const val MODE_BUILD = "build"
        const val MODE_EDIT = "edit"
        const val MODE_PLAN = "plan"
        const val MODE_GUARDED = "guarded"
        const val MODE_YOLO = "yolo"

        val MODES = listOf(MODE_BUILD, MODE_EDIT, MODE_GUARDED, MODE_PLAN, MODE_YOLO)

        fun modeLabel(mode: String): String = when (mode) {
            MODE_BUILD -> "Build (Ask permissions)"
            MODE_EDIT -> "Auto-Edit"
            MODE_GUARDED -> "Guarded"
            MODE_PLAN -> "Plan (Read-only)"
            MODE_YOLO -> "YOLO (Auto approve)"
            else -> mode
        }

        fun splitModelRef(compositeId: String): Pair<String, String>? {
            val clean = compositeId.trim()
            val slash = clean.indexOf('/')
            if (slash <= 0 || slash >= clean.length - 1) return null
            return clean.substring(0, slash) to clean.substring(slash + 1)
        }
    }
}
