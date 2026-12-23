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
    ZCODE("Open Aura IDE", "Fast local & multi-provider coding IDE"),
    SEARCH("Search", "Google Search AI Mode via bridge"),
    API_KEY("API Key", "Direct OpenAI, Anthropic, Grok & Gemini keys");

    companion object {
        private val PREFERRED_SWITCHER_ORDER = listOf(AGY, CODEX, OPENCODE, DSH, ZCODE, SEARCH, API_KEY)

        /** Parses a persisted agent name, migrating legacy `"AI_STUDIO"` rows cleanly to [SEARCH]. */
        fun fromStoredName(raw: String?): AgentKind? {
            val norm = raw?.trim()?.uppercase().orEmpty()
            if (norm.isEmpty()) return null
            if (norm == "AI_STUDIO" || norm == "AISTUDIO") return SEARCH
            return entries.firstOrNull { it.name == norm }
        }

        /**
         * Dynamic list of agents for the `+` switcher sheet.
         * Any future [AgentKind] entry added in app updates automatically appears here.
         */
        fun switcherOptions(
            current: AgentKind,
            showLegacy: Boolean = false
        ): List<AgentKind> {
            val visible = entries.filter { !it.isLegacy || showLegacy || it == current }
            return PREFERRED_SWITCHER_ORDER.filter { it in visible } +
                visible.filter { it !in PREFERRED_SWITCHER_ORDER }
        }
    }
}
