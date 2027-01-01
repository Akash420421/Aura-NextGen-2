package com.example.gemini.data.live

import java.util.Locale

/**
 * Focused conversation target. When set, Aura only answers turns addressed to this target
 * (person, app, or topic) and ignores everything else.
 */
data class VoiceFocus(
    val target: String,
    val rule: String = "",
    val createdAtMs: Long = 0L
) {
    val isActive: Boolean get() = target.isNotBlank()
}

/**
 * Pure-Kotlin policy helpers for sleep/wake phrases, focus gating, ignore_input and resume.
 * Shared by the live voice manager and unit tests.
 */
object VoiceAccessPolicy {
    const val DEFAULT_WAKE_WORD = "Jago Jarvis"

    private val SLEEP_PHRASES = listOf(
        "chup ho ja", "chup ho jao", "chup ho jana", "chup ho jao na",
        "chup raho", "chup rah", "chup rahiyo", "chup reh",
        "abhi mat bolo", "abhi bolna mat", "mat bolo abhi",
        "बिल्कुल चुप", "चुप हो जाओ", "चुप हो जा", "अभी मत बोलो",
        "go to sleep", "sleep now", "stay quiet"
    )

    private val RESUME_PHRASES = listOf(
        "aage bolo", "aage bolo na", "aage chalo", "aage badho", "aage badh",
        "continue karo", "continue", "bolo aage", "बोलो आगे", "आगे बोलो"
    )

    private val FOCUS_CLEAR_PHRASES = listOf(
        "focus hatao", "focus clear", "clear focus", "sabko jawab do", "focus band karo"
    )

    fun normalize(text: String): String {
        return text.lowercase(Locale.ROOT)
            .replace(Regex("[\\p{Punct}]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun isSleepCommand(text: String): Boolean {
        val norm = normalize(text)
        if (norm.isBlank()) return false
        return SLEEP_PHRASES.any { phrase ->
            val p = normalize(phrase)
            if (p.isBlank()) false
            else norm == p || norm.contains(p) ||
                (p.startsWith("chup ho ja") && norm.contains("chup ho ja"))
        }
    }

    fun isResumeCommand(text: String): Boolean {
        val norm = normalize(text)
        if (norm.isBlank()) return false
        val cleaned = norm
            .replace(Regex("\\b(please|plz|na|yaar|zara|abhi|karo|kar\\s+do|kar|jarvis|aura)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return RESUME_PHRASES.any { phrase ->
            val p = normalize(phrase)
            norm == p || cleaned == p
        }
    }

    fun isFocusClearCommand(text: String): Boolean {
        val norm = normalize(text)
        if (norm.isBlank()) return false
        return FOCUS_CLEAR_PHRASES.any { norm.contains(normalize(it)) || it == norm }
    }

    /** Builds the wake phrase list from configured CSV + built-in defaults for the current release. */
    fun buildWakePhrases(configuredRaw: String): List<String> {
        val configured = configuredRaw.split(',', '|', ';')
            .map { normalize(it) }
            .filter { it.isNotBlank() }
        val defaults = listOf(
            normalize(DEFAULT_WAKE_WORD),
            "jago jarvis", "jaago jarvis", "jagoo jarvis", "jago jarvish",
            "jago jervis", "jago jarvas", "jago jarves", "jago jarvys", "jago javis",
            "jagao jarvis", "jago aura", "jago aurora",
            "hey jarvis", "ok jarvis", "hello jarvis", "suno jarvis",
            "hey aura", "ok aura", "hello aura", "suno aura"
        )
        return (configured + defaults).distinct()
    }

    /**
     * Returns the trailing command if [text] contains a wake phrase, otherwise null.
     * Example: "Jago Jarvis aaj mausam kaisa hai" -> "aaj mausam kaisa hai".
     */
    fun detectWakeWord(text: String, configuredRaw: String): WakeMatch? {
        val norm = normalize(text)
        if (norm.isBlank()) return null
        val phrases = buildWakePhrases(configuredRaw).sortedByDescending { it.length }
        for (phrase in phrases) {
            if (phrase.isBlank()) continue
            val re = Regex("(^|\\s)" + Regex.escape(phrase) + "(\\s|$)")
            val m = re.find(norm) ?: continue
            val tail = norm.substring(m.range.last + 1).trim()
            return WakeMatch(matchedPhrase = phrase, trailingText = tail)
        }
        return null
    }

    data class WakeMatch(val matchedPhrase: String, val trailingText: String)

    /**
     * Focus gate: while a focus target is active, only turns that mention the target (or a rule
     * keyword) are answered. Resume commands always pass. Empty focus lets everything through.
     */
    fun isAddressedToFocus(text: String, focus: VoiceFocus?): Boolean {
        if (focus == null || !focus.isActive) return true
        val norm = normalize(text)
        if (norm.isBlank()) return false
        if (isResumeCommand(norm) || isSleepCommand(norm)) return true
        val target = normalize(focus.target)
        val targetTokens = target.split(' ').filter { it.length >= 3 }
        if (target.isNotBlank() && (norm.contains(target) || target.contains(norm))) return true
        if (targetTokens.any { norm.contains(it) }) return true
        val ruleKeywords = normalize(focus.rule)
            .split(' ')
            .filter { it.length >= 4 && it !in setOf("only", "answer", "reply", "karo", "karein", "batao", "sirf") }
        return ruleKeywords.any { norm.contains(it) }
    }

    /**
     * Decides whether a verified user transcript should be suppressed because it is not
     * addressed to the current focus target. Returns true when it must be ignored.
     */
    fun shouldIgnoreForFocus(text: String, focus: VoiceFocus?): Boolean {
        if (focus == null || !focus.isActive) return false
        if (isSleepCommand(text) || isResumeCommand(text) || isWakeWordOnly(text, "")) return false
        return !isAddressedToFocus(text, focus)
    }

    private fun isWakeWordOnly(text: String, configured: String): Boolean =
        detectWakeWord(text, configured)?.let { it.trailingText.isBlank() } == true

    fun buildFocusDirective(focus: VoiceFocus?): String {
        if (focus == null || !focus.isActive) return ""
        return buildString {
            append("[FOCUS_MODE_ACTIVE] target=\"${focus.target}\" rule=\"${focus.rule}\". ")
            append("Only respond to speech addressed to or about this target. ")
            append("Ignore other people, TV, background chatter, and unrelated commands completely (call ignore_input if needed). ")
            append("When the user says 'focus clear' or 'sabko jawab do', focus ends.")
        }
    }

    /** Explicit user-facing hint when enrollment is missing but VAD-only fallback is active. */
    const val VAD_ONLY_FALLBACK_HINT =
        "Voice print enroll nahi hai — sirf awaaz sun raha hoon. Settings me 3-5 samples enroll karo taki sirf aapki awaaz par jawab de."
}
