package com.example.gemini.domain.model

/** Which coding agent owns a conversation. Fixed when the conversation is created. */
enum class AgentKind(
    val tierTitle: String,
    val tierSubtitle: String,
    val isLegacy: Boolean = false
) {
    AGY("Expert", "Deep reasoning & full autonomy"),
    CLAUDE("Deep Mode", "Deep architectural reasoning", isLegacy = true),
    OPENCODE("Aura Free Models", "Free cloud & everyday coding"),
    CODEX("Intelligent", "Precision logic & verification"),
    DSH("API IDE", "Add your API key and start your IDE"),
    ZCODE("Open Aura IDE", "Fast local & multi-provider coding IDE", isLegacy = true),
    API_KEY("API Key", "Direct OpenAI, Anthropic, Grok & Gemini keys"),
    FREEBUFF("Freebuff", "Free coding TUI models (0 credits)"),
    QWEN("Qwen Code", "Free Qwen Code OAuth & ACP agent"),
    KILO("Kilo", "Kilo ACP agent & free providers"),
    GOOSE("Goose", "Goose ACP agent (free providers)");

    val isCliAgent: Boolean
        get() = this == FREEBUFF || this == QWEN || this == KILO || this == GOOSE

    companion object {
        private val PREFERRED_SWITCHER_ORDER = listOf(AGY, CODEX, OPENCODE, FREEBUFF, QWEN, KILO, GOOSE, DSH, API_KEY)

        /** Parses a persisted agent name, returning null for blank or removed agent names. */
        fun fromStoredName(raw: String?): AgentKind? {
            val norm = raw?.trim()?.uppercase().orEmpty()
            if (norm.isEmpty()) return null
            return entries.firstOrNull { it.name == norm }
        }

        /**
         * Dynamic list of agents for the `+` switcher sheet.
         * Unchecked/disabled agents are omitted when [enabled] is non-empty.
         */
        fun switcherOptions(
            current: AgentKind,
            showLegacy: Boolean = false,
            enabled: Set<AgentKind>? = null
        ): List<AgentKind> {
            val visible = entries.filter { kind ->
                val legacyAllowed = !kind.isLegacy || showLegacy || kind == current
                val enabledAllowed = enabled == null || enabled.isEmpty() || kind in enabled
                legacyAllowed && enabledAllowed
            }
            return PREFERRED_SWITCHER_ORDER.filter { it in visible } +
                visible.filter { it !in PREFERRED_SWITCHER_ORDER }
        }
    }
}
