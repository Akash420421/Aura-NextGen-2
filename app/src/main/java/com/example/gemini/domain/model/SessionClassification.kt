package com.example.gemini.domain.model

/**
 * Authoritative conversation classification helpers.
 * Runtime voice routing must rely on explicit session type / store membership,
 * never on matching substrings in user-visible conversation titles.
 */
object SessionClassification {
    const val SESSION_TYPE_CHAT = "CHAT"
    const val SESSION_TYPE_VOICE = "VOICE"

    fun normalizeSessionType(raw: String?): String =
        if (raw.equals(SESSION_TYPE_VOICE, ignoreCase = true)) SESSION_TYPE_VOICE else SESSION_TYPE_CHAT

    fun isVoiceSessionType(raw: String?): Boolean =
        raw.equals(SESSION_TYPE_VOICE, ignoreCase = true)

    fun isVoiceConversation(
        conv: Conversation?,
        knownVoiceSessionIds: Set<String> = emptySet(),
        activeVoiceConvId: String? = null
    ): Boolean {
        if (conv == null) return false
        if (isVoiceSessionType(conv.sessionType)) return true
        if (conv.id in knownVoiceSessionIds) return true
        if (!activeVoiceConvId.isNullOrBlank() && conv.id == activeVoiceConvId) return true
        return false
    }

    /**
     * Conservative v2 -> v3 migration rule: keep VOICE only when explicit voice evidence exists
     * (`via_voice = 1` message history, a `voice_sessions/` backup file, or legacy auto-generated
     * `"Voice Session..."` prefix when stored as VOICE). Normal chats that happen to contain
     * "voice" in their title are repaired to CHAT without deleting any rows.
     */
    fun resolveLegacySessionType(
        storedType: String?,
        hasViaVoiceMessages: Boolean,
        hasLegacyVoiceFile: Boolean,
        title: String?
    ): String {
        if (hasViaVoiceMessages || hasLegacyVoiceFile) return SESSION_TYPE_VOICE
        val normalized = normalizeSessionType(storedType)
        if (normalized == SESSION_TYPE_VOICE && title?.trim()?.startsWith("Voice Session", ignoreCase = true) == true) {
            return SESSION_TYPE_VOICE
        }
        return SESSION_TYPE_CHAT
    }
}
