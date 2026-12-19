package com.example.gemini.data.agent

import android.content.Context
import android.content.SharedPreferences
import com.example.gemini.domain.model.AgentKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Per-agent custom system prompts persisted locally and prepended to the first
 * user turn sent to that agent on the wire (leaving the visible chat bubble clean).
 */
object AgentSystemPrompts {
    private const val PREFS_NAME = "aura_agent_system_prompts"
    private const val INSTRUCTION_PREFIX = "[System instruction]\n"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _prompts = MutableStateFlow<Map<AgentKind, String>>(emptyMap())
    val prompts: StateFlow<Map<AgentKind, String>> = _prompts.asStateFlow()

    /** Safe to call multiple times; loads persisted prompts once. */
    fun init(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = sp
            val loaded = mutableMapOf<AgentKind, String>()
            for (kind in AgentKind.entries) {
                val value = sp.getString(kind.name, null)?.trim().orEmpty()
                if (value.isNotEmpty()) {
                    loaded[kind] = value
                }
            }
            _prompts.value = loaded
        }
    }

    fun get(kind: AgentKind): String = _prompts.value[kind].orEmpty()

    fun set(kind: AgentKind, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            clear(kind)
            return
        }
        synchronized(this) {
            prefs?.edit()?.putString(kind.name, trimmed)?.apply()
            val updated = _prompts.value.toMutableMap()
            updated[kind] = trimmed
            _prompts.value = updated
        }
    }

    fun clear(kind: AgentKind) {
        synchronized(this) {
            prefs?.edit()?.remove(kind.name)?.apply()
            if (kind in _prompts.value) {
                val updated = _prompts.value.toMutableMap()
                updated.remove(kind)
                _prompts.value = updated
            }
        }
    }

    fun applyToMessage(
        kind: AgentKind,
        message: String,
        isFirstUserTurn: Boolean = true
    ): String {
        val prompt = get(kind).trim()
        if (prompt.isEmpty() || !isFirstUserTurn || message.startsWith(INSTRUCTION_PREFIX)) {
            return message
        }
        return "$INSTRUCTION_PREFIX$prompt\n\n[User message]\n$message"
    }
}
