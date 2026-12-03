package com.example.gemini.data.voice

import java.util.Locale

/**
 * Structured, whitelisted voice command intent produced by either [FastPathParser]
 * or Gemini Live tool/JSON responses. Every value is clamped and sanitized before routing.
 */
data class VoiceIntentParams(
    val intensity: String? = null,          // "low" | "normal" | "high" | null
    val repeatCount: Int = 1,               // 1..10
    val imageIndexes: List<Int> = emptyList(), // 1..10
    val contactName: String? = null,
    val volumePercent: Int? = null,         // 0..100
    val relative: String? = null,           // "up" | "down" | null
    val mute: Boolean? = null,
    val volumeAction: String? = null,       // "set" | "increase" | "decrease" | "mute" | "unmute" | "get"
    val stream: String = "music",
    val stepPercent: Int = 15,              // 5..50
    val pagerBehavior: Boolean = false
) {
    fun sanitized(): VoiceIntentParams {
        val normIntensity = when (intensity?.trim()?.lowercase(Locale.ROOT)) {
            "low", "small", "short" -> "low"
            "high", "large", "long", "fast" -> "high"
            "normal", "medium", null, "" -> if (intensity.isNullOrBlank()) null else "normal"
            else -> "normal"
        }
        val normRel = when (relative?.trim()?.lowercase(Locale.ROOT)) {
            "up", "increase" -> "up"
            "down", "decrease" -> "down"
            else -> null
        }
        val cleanContact = contactName?.trim()?.takeIf { it.isNotBlank() }?.take(80)
        return copy(
            intensity = normIntensity,
            repeatCount = repeatCount.coerceIn(1, 10),
            imageIndexes = imageIndexes.filter { it in 1..10 }.distinct(),
            contactName = cleanContact,
            volumePercent = volumePercent?.coerceIn(0, 100),
            relative = normRel,
            stepPercent = stepPercent.coerceIn(5, 50),
            stream = stream.trim().lowercase(Locale.ROOT).ifBlank { "music" }
        )
    }
}

data class VoiceIntent(
    val action: String,
    val parameters: VoiceIntentParams = VoiceIntentParams(),
    val confidence: Float = 0f,
    val languageDetected: String = "hinglish",
    val rawUtterance: String = "",
    val source: String = "fast_path"
) {
    fun sanitized(): VoiceIntent {
        val cleanAction = action.trim().lowercase(Locale.ROOT)
        val whitelistedAction = if (cleanAction in ALLOWED_ACTIONS) cleanAction else ACTION_OTHER
        val cleanLang = when (languageDetected.trim().lowercase(Locale.ROOT)) {
            "hi", "hindi" -> "hi"
            "en", "english" -> "en"
            else -> "hinglish"
        }
        return copy(
            action = whitelistedAction,
            parameters = parameters.sanitized(),
            confidence = confidence.coerceIn(0f, 1f),
            languageDetected = cleanLang
        )
    }

    companion object {
        const val ACTION_SCROLL_UP = "scroll_up"
        const val ACTION_SCROLL_DOWN = "scroll_down"
        const val ACTION_SCROLL_LEFT = "scroll_left"
        const val ACTION_SCROLL_RIGHT = "scroll_right"
        const val ACTION_SEND_WHATSAPP_IMAGES = "send_whatsapp_images"
        const val ACTION_SET_VOLUME = "set_volume"
        const val ACTION_OTHER = "other"

        val ALLOWED_ACTIONS = setOf(
            ACTION_SCROLL_UP,
            ACTION_SCROLL_DOWN,
            ACTION_SCROLL_LEFT,
            ACTION_SCROLL_RIGHT,
            ACTION_SEND_WHATSAPP_IMAGES,
            ACTION_SET_VOLUME,
            ACTION_OTHER
        )
    }
}
