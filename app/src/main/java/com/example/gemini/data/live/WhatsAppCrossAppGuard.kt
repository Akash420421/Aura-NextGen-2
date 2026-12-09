package com.example.gemini.data.live

import java.util.Locale

/**
 * Prevents accidental WhatsApp launches/sends when the user is inside Instagram, YouTube, Chrome,
 * Facebook, or Snapchat unless they explicitly asked for WhatsApp.
 */
object WhatsAppCrossAppGuard {

    private val SOCIAL_OR_BROWSER_PACKAGE_TOKENS = listOf(
        "instagram",
        "youtube",
        "chrome",
        "facebook",
        "snapchat"
    )

    private val EXPLICIT_WHATSAPP_TOKENS = listOf(
        "whatsapp",
        "whats app",
        "watsapp",
        "what's app",
        "wa pe",
        "wa par",
        "wa me"
    )

    private val SOCIAL_INTERACTION_TOKENS = listOf(
        "comment",
        "reel",
        "reels",
        "shorts",
        "short",
        "like",
        "subscribe",
        "follow",
        "share"
    )

    fun isSocialOrBrowserForeground(foregroundPackage: String?): Boolean {
        val pkg = foregroundPackage?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (pkg.isEmpty()) return false
        return SOCIAL_OR_BROWSER_PACKAGE_TOKENS.any { pkg.contains(it) }
    }

    fun hasExplicitWhatsAppIntent(utterance: String): Boolean {
        val text = utterance.trim().lowercase(Locale.ROOT)
        if (text.isEmpty()) return false
        return EXPLICIT_WHATSAPP_TOKENS.any { text.contains(it) }
    }

    fun shouldBlockCrossAppSend(
        foregroundPackage: String?,
        lastUserUtterance: String,
        openOnly: Boolean,
        draftOnly: Boolean,
        argConfirmed: Boolean
    ): Boolean {
        if (openOnly || draftOnly) return false
        if (!isSocialOrBrowserForeground(foregroundPackage)) return false

        val explicitWa = hasExplicitWhatsAppIntent(lastUserUtterance)
        if (explicitWa) return false

        val spokenLower = lastUserUtterance.lowercase(Locale.ROOT)
        val hasSocialCue = SOCIAL_INTERACTION_TOKENS.any { spokenLower.contains(it) }
        // Even if the model flagged confirmed=true from a vague phrase like "comment bhej",
        // never jump to WhatsApp while in a social/browser app without explicit "WhatsApp".
        if (hasSocialCue) return true
        return !argConfirmed
    }
}
