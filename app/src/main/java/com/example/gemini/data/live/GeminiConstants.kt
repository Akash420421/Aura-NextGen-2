package com.example.gemini.data.live

object GeminiConstants {
    const val MODEL_3_1_FLASH = "models/gemini-3.1-flash-live-preview"
    const val MODEL_3_8_LIVE = "models/gemini-3.8-live"
    const val MODEL_2_0_FLASH = MODEL_3_1_FLASH

    const val DEFAULT_MODEL = MODEL_3_8_LIVE
    const val DEFAULT_VOICE = "Charon"

    val MALE_VOICES = listOf("Charon", "Orus", "Fenrir", "Puck")
    val DEEP_MALE_VOICES = setOf("Charon", "Orus", "Fenrir")
    val FEMALE_VOICES = setOf("Aoede", "Kore", "Leda", "Zephyr")

    val SUPPORTED_MODELS = listOf(
        MODEL_3_8_LIVE,
        MODEL_3_1_FLASH
    )

    val SUPPORTED_VOICES = listOf(
        "Charon",
        "Orus",
        "Fenrir",
        "Puck",
        "Aoede",
        "Kore",
        "Leda",
        "Zephyr"
    )

    fun resolveLiveVoice(configured: String?, enforcePermanentMale: Boolean): String {
        val raw = configured?.trim().orEmpty()
        val matched = SUPPORTED_VOICES.firstOrNull { it.equals(raw, ignoreCase = true) }
        if (!enforcePermanentMale) {
            return matched ?: DEFAULT_VOICE
        }
        return when {
            matched != null && matched in DEEP_MALE_VOICES -> matched
            else -> DEFAULT_VOICE
        }
    }

    const val WS_BASE_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val SESSION_RENEWAL_MS = 9 * 60 * 1000L // 9 minutes
}
