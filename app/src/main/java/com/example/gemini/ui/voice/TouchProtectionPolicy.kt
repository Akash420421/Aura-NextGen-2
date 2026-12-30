package com.example.gemini.ui.voice

import java.util.Locale

/**
 * Pure Kotlin (JVM-testable) intent & unlock policy for Touch Protection (Pocket Mode).
 */
object TouchProtectionPolicy {
    const val SLIDE_UNLOCK_THRESHOLD = 0.86f

    private val ENABLE_PHRASES = listOf(
        "touch protection", "touch protect", "pocket mode", "jeb mode", "pocket lock",
        "touch lock", "touch band karo", "touch band kar do", "touch off karo",
        "screen touch off", "टच प्रोटेक्शन", "पॉकेट मोड", "जेब मोड", "टच बंद करो"
    )

    private val DISABLE_PHRASES = listOf(
        "touch protection off", "disable touch protection", "remove touch protection",
        "touch protection band", "touch protection hata", "pocket mode off",
        "unlock touch", "touch chalu karo", "touch on karo", "टच प्रोटेक्शन बंद",
        "टच प्रोटेक्शन हटाओ", "पॉकेट मोड बंद"
    )

    private val POCKET_CONTEXT_HINTS = listOf(
        "jeb me", "jeb mein", "pocket me", "pocket mein", "put in pocket",
        "keeping in pocket", "bike chala", "chal raha", "walk kar", "running",
        "जेब में", "पॉकेट में", "बाइक चला"
    )

    fun isDisableCommand(raw: String?): Boolean {
        val lower = raw.orEmpty().trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        return DISABLE_PHRASES.any { lower.contains(it) }
    }

    fun isEnableCommand(raw: String?): Boolean {
        val lower = raw.orEmpty().trim().lowercase(Locale.ROOT)
        if (lower.isEmpty() || isDisableCommand(lower)) return false
        return ENABLE_PHRASES.any { lower.contains(it) }
    }

    fun shouldSuggestForPocketContext(raw: String?): Boolean {
        val lower = raw.orEmpty().trim().lowercase(Locale.ROOT)
        if (lower.isEmpty() || isEnableCommand(lower) || isDisableCommand(lower)) return false
        return POCKET_CONTEXT_HINTS.any { lower.contains(it) }
    }

    fun shouldUnlockFromSlide(progressFraction: Float): Boolean =
        progressFraction >= SLIDE_UNLOCK_THRESHOLD
}
