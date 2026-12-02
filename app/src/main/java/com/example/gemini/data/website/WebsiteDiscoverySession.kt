package com.example.gemini.data.website

import android.content.Context
import android.content.SharedPreferences
import com.example.gemini.data.prompt.AuraPromptBuilder
import java.util.Locale

/**
 * App-side state for the website discovery flow.
 *
 * Voice only hands a `[WEBSITE DISCOVERY MODE]` kickoff to chat. From then on this object keeps
 * the chat in DISCOVERY until the user gives an explicit final confirmation. While the chat is in
 * DISCOVERY, every user message is prefixed with a hidden gate directive telling the agent not to
 * create files, run commands, or start a preview server. On confirmation the gate flips to BUILD
 * and the agent receives the approved-build directive.
 *
 * The state is persisted by chat id, so switching chats or restarting the app does not silently
 * unlock a half-finished discovery.
 */
object WebsiteDiscoverySession {
    private const val PREFS = "aura_website_discovery"
    private const val KEY_CHAT = "chat_id"
    private const val KEY_PHASE = "phase"
    private const val KEY_REQUEST = "request"

    enum class Phase { NONE, DISCOVERY, BUILD }

    private val lock = Any()
    private var prefs: SharedPreferences? = null
    private var chatId: String? = null
    private var phase: Phase = Phase.NONE
    private var initialRequest: String = ""

    fun init(context: Context) {
        if (prefs != null) return
        synchronized(lock) {
            if (prefs != null) return
            val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs = p
            chatId = p.getString(KEY_CHAT, null)?.takeIf { it.isNotBlank() }
            phase = runCatching { Phase.valueOf(p.getString(KEY_PHASE, Phase.NONE.name) ?: Phase.NONE.name) }
                .getOrDefault(Phase.NONE)
            initialRequest = p.getString(KEY_REQUEST, "").orEmpty()
        }
    }

    fun start(chatId: String, initialRequest: String) {
        if (chatId.isBlank()) return
        synchronized(lock) {
            this.chatId = chatId
            this.phase = Phase.DISCOVERY
            this.initialRequest = initialRequest.take(1600)
            persist()
        }
    }

    fun clear() {
        synchronized(lock) {
            chatId = null
            phase = Phase.NONE
            initialRequest = ""
            persist()
        }
    }

    fun isDiscovery(chatId: String?): Boolean = synchronized(lock) {
        chatId != null && chatId == this.chatId && phase == Phase.DISCOVERY
    }

    fun isBuildApproved(chatId: String?): Boolean = synchronized(lock) {
        chatId != null && chatId == this.chatId && phase == Phase.BUILD
    }

    fun activeDiscoveryChatId(): String? = synchronized(lock) {
        if (phase == Phase.DISCOVERY) chatId else null
    }

    fun activeWebsiteChatId(): String? = synchronized(lock) {
        if (phase == Phase.DISCOVERY || phase == Phase.BUILD) chatId else null
    }

    fun activePhase(): Phase = synchronized(lock) { phase }

    fun matchesBuildConfirmation(text: String, summaryShown: Boolean = true): Boolean =
        isBuildConfirmation(text, summaryShown)

    /** Extracts a readable chat/project name even when prefixed with `[WEBSITE DISCOVERY MODE]`. */
    fun extractCleanTitle(rawPrompt: String, maxLen: Int = 48): String {
        val cleaned = rawPrompt
            .replace(Regex("""(?is)\[WEBSITE DISCOVERY[^\]]*\]"""), " ")
            .replace(Regex("""(?i)The user wants to build a website\.\s*(?:Initial request:)?"""), " ")
            .replace("\"", "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return cleaned.take(maxLen).trim().ifBlank { "Website Project" }
    }

    /**
     * Returns the hidden directive to prepend to [message], or null when this chat is not in a
     * website discovery/build flow.
     */
    fun directiveFor(
        chatId: String?,
        message: String,
        recentMessages: List<com.example.gemini.domain.model.ChatMessage> = emptyList()
    ): String? {
        synchronized(lock) {
            if (chatId == null || chatId != this.chatId) return null
            val lastReply = recentMessages.lastOrNull {
                it.role == com.example.gemini.domain.model.MessageRole.ASSISTANT && it.content.isNotBlank()
            }?.content.orEmpty()
            val summaryShown = lastReply.contains("requirements summary", ignoreCase = true) ||
                lastReply.contains("final confirmation", ignoreCase = true) ||
                lastReply.contains("haan build karo", ignoreCase = true) ||
                lastReply.contains("build shuru", ignoreCase = true) ||
                lastReply.contains("start building", ignoreCase = true) ||
                lastReply.contains("shall i start building", ignoreCase = true) ||
                lastReply.contains("build karun", ignoreCase = true)
            return when (phase) {
                Phase.DISCOVERY -> {
                    if (isBuildConfirmation(message, summaryShown)) {
                        phase = Phase.BUILD
                        persist()
                        AuraPromptBuilder.buildApprovedDirective()
                    } else {
                        AuraPromptBuilder.discoveryGateDirective()
                    }
                }
                Phase.BUILD -> null
                Phase.NONE -> null
            }
        }
    }

    /**
     * Explicit confirmation phrases unlock the build anytime; bare "yes" / "ok" / "haan"
     * unlock it once the Requirements Summary / confirmation prompt has been presented.
     */
    private fun isBuildConfirmation(text: String, summaryShown: Boolean = false): Boolean {
        val lower = text.trim().lowercase(Locale.ROOT)
        if (lower.isBlank()) return false
        val phrases = listOf(
            "haan build karo", "haan build kar do", "haan build kardo",
            "ab build karo", "ab build kar do", "ab build kardo",
            "build karo", "build kar do", "build kardo",
            "build start karo", "build shuru karo", "start build", "start building",
            "final confirmation", "confirm kar diya", "confirmed", "approved",
            "haan bana do", "ab bana do", "ab website bana do",
            "yes build it", "yes build", "ok build", "haan build", "go ahead and build", "build it now"
        )
        if (phrases.any { lower.contains(it) }) return true
        if (!summaryShown) return false
        val clean = lower.trimEnd('.', '!', '?', ' ')
        return clean in setOf(
            "yes", "yep", "yeah", "ok", "okay", "sure", "haan", "ha", "ji",
            "go ahead", "proceed", "start", "theek hai", "thik hai", "chalega",
            "perfect", "done", "kar do", "kardo", "banao", "bana do", "yes please"
        )
    }

    private fun persist() {
        prefs?.edit()
            ?.putString(KEY_CHAT, chatId)
            ?.putString(KEY_PHASE, phase.name)
            ?.putString(KEY_REQUEST, initialRequest)
            ?.apply()
    }
}
