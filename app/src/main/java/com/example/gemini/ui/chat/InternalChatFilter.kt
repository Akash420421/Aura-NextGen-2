package com.example.gemini.ui.chat

import com.example.gemini.domain.model.Conversation
import java.util.Locale

/**
 * Identifies automated setup, skill-bootstrap, and internal Jarvis system conversations
 * that should remain hidden from the main chat history drawer without adding UI clutter.
 */
object InternalChatFilter {

    private val INTERNAL_EXACT_TITLES = setOf(
        "adding two new skills",
        "adding new skills",
        "adding a new skill",
        "install skill",
        "installing skill",
        "installing skills",
        "skill bootstrap",
        "skill setup",
        "jarvis bootstrap",
        "jarvis setup",
        "aura setup",
        "agent setup",
        "onboarding setup"
    )

    private val INTERNAL_PREFIXES = listOf(
        "[jarvis]",
        "[system]",
        "[internal]",
        "system setup:",
        "skill bootstrap:",
        "aura internal:",
        "jarvis internal:"
    )

    fun isInternalTitle(title: String?): Boolean {
        val clean = title?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (clean.isEmpty()) return false
        if (clean in INTERNAL_EXACT_TITLES) return true
        return INTERNAL_PREFIXES.any { clean.startsWith(it) }
    }

    fun shouldHideFromMainHistory(
        conversation: Conversation,
        jarvisIds: Set<String>,
        jarvisInAll: String,
        managerIds: Set<String>
    ): Boolean {
        if (isInternalTitle(conversation.title)) return true
        if (conversation.id in jarvisIds) {
            return when (jarvisInAll) {
                "all" -> false
                "text" -> conversation.id !in managerIds
                else -> true
            }
        }
        return false
    }
}
