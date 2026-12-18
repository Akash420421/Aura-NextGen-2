package com.example.gemini.data.live

import java.util.Locale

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

    /**
     * Resolves a dynamic voice switch request into `(voiceName, personaMode)`.
     * Alternates female/male picks if the same voice is already active so "switch voice" feels alive.
     */
    fun resolveDynamicVoiceTarget(
        requestedVoice: String?,
        requestedGender: String?,
        currentVoice: String? = null
    ): Pair<String, String> {
        val rawVoice = requestedVoice?.trim().orEmpty()
        val exact = SUPPORTED_VOICES.firstOrNull { it.equals(rawVoice, ignoreCase = true) }
        if (exact != null) {
            val persona = if (exact in FEMALE_VOICES) "female" else "male"
            return exact to persona
        }
        val genderLower = requestedGender?.trim().orEmpty().lowercase(Locale.ROOT)
        val rawVoiceLower = rawVoice.lowercase(Locale.ROOT)
        val wantsFemale = genderLower.contains("female") ||
            genderLower.contains("woman") ||
            genderLower.contains("girl") ||
            genderLower.contains("ladki") ||
            genderLower.contains("mahila") ||
            rawVoiceLower.contains("female")
        if (wantsFemale) {
            val chosen = if (currentVoice.equals("Aoede", ignoreCase = true)) "Kore" else "Aoede"
            return chosen to "female"
        }
        val chosenMale = if (currentVoice.equals("Charon", ignoreCase = true)) "Orus" else "Charon"
        return chosenMale to "male"
    }

    const val WS_BASE_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val SESSION_RENEWAL_MS = 9 * 60 * 1000L // 9 minutes
}
