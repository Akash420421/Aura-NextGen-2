package com.example.gemini.data.live

import java.util.Locale

enum class VoiceCommandAction {
    MUTE_MIC,
    STOP_PLAYBACK,
    END_VOICE_SESSION
}

/**
 * Pure-Kotlin deterministic voice command classifier for high-reliability local execution
 * on final user transcripts ("mute हो जा", "कट करके", "stop", "ruko", "end call").
 */
object DeterministicVoiceCommand {

    private val WAKE_PREFIX = Regex(
        """^(?:hey\s+aura|ok\s+aura|hi\s+aura|aura|hey\s+jarvis|ok\s+jarvis|jarvis)[,\s]+"""
    )
    private val PUNCT_TRIM = Regex("""[\s.,!?;:"'।|]+$""")
    private val NEGATION_WORDS = Regex("""\b(?:mat|nahi|nahin|dont|don't|do\s+not|never)\b""")

    private val EXACT_MUTE_MIC = setOf(
        "mute",
        "mute me",
        "mute mic",
        "mic mute",
        "mike mute",
        "mic mute karo",
        "mike mute karo",
        "mic mute kar do",
        "mike mute kar do",
        "mute ho ja",
        "mute ho jao",
        "mute kar",
        "mute karo",
        "mute kar do",
        "mute kar de",
        "mic band karo",
        "mike band karo"
    )

    private val EXACT_END_SESSION = setOf(
        "hangup",
        "hang up",
        "end call",
        "end the call",
        "end voice call",
        "end voice mode",
        "end voice session",
        "end session",
        "close voice mode",
        "exit voice mode",
        "stop voice mode",
        "stop voice session",
        "voice mode band karo",
        "voice mode band kar do",
        "voice band karo",
        "voice session band karo",
        "call cut",
        "call cut karo",
        "call cut kar do",
        "call kat karo",
        "call kat kar do",
        "phone cut karo",
        "phone kat karo",
        "cut kar",
        "cut karo",
        "cut kar do",
        "cut kar de",
        "cut karke",
        "cut kar ke",
        "kat kar",
        "kat karo",
        "kat kar do",
        "kat kar de",
        "kat karke",
        "kat kar ke",
        "kaat do",
        "call kaat do",
        "phone kaat do"
    )

    private val EXACT_STOP_PLAYBACK = setOf(
        "stop",
        "stop talking",
        "stop speaking",
        "stop it",
        "ruko",
        "ruk ja",
        "ruk jao",
        "rok do",
        "roko",
        "bas karo",
        "bolna band karo",
        "cancel"
    )

    fun classify(rawUtterance: String): VoiceCommandAction? {
        if (rawUtterance.isBlank()) return null
        val trimmedRaw = rawUtterance.trim()
        val devanagariHandled = mapDevanagariControlPhrases(trimmedRaw)
        val normalized = HindiAsrNormalizer.normalize(devanagariHandled)
            .lowercase(Locale.ROOT)
            .replace(WAKE_PREFIX, "")
            .replace(PUNCT_TRIM, "")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (normalized.isBlank()) return null
        if (NEGATION_WORDS.containsMatchIn(normalized)) return null

        // Never hijack longer task sentences ("Instagram pe scroll stop mat karo", "media mute karo").
        if (normalized.contains("volume") || normalized.contains("media") ||
            normalized.contains("ringtone") || normalized.contains("alarm") ||
            normalized.contains("awaz") && !normalized.contains("bolna")
        ) {
            return null
        }

        return when {
            normalized in EXACT_END_SESSION -> VoiceCommandAction.END_VOICE_SESSION
            normalized in EXACT_MUTE_MIC -> VoiceCommandAction.MUTE_MIC
            normalized in EXACT_STOP_PLAYBACK -> VoiceCommandAction.STOP_PLAYBACK
            else -> null
        }
    }

    private fun mapDevanagariControlPhrases(input: String): String {
        return input
            .replace(Regex("""(?iu)\bmute\s+(?:हो\s*जाओ|हो\s*जा|कर\s*दो|कर\s*दे|करो|कर)(?![\u0900-\u097F])"""), "mute")
            .replace(Regex("""(?iu)\b(?:mic|mike)\s+म्यूट(?:\s*(?:कर\s*दो|करो|कर))?(?![\u0900-\u097F])"""), "mic mute")
            .replace(Regex("""(?iu)\b(?:call\s+|phone\s+)?(?:cut|kat)\s*(?:कर\s*के|करके|कर\s*दे|कर\s*दो|करो|कर|काट\s*दो)(?![\u0900-\u097F])"""), "cut karke")
            .replace(Regex("""(?iu)\b(?:voice(?:\s*mode)?|session)\s*(?:बंद|ऑफ)\s*(?:कर\s*दो|कर\s*दे|करो)?(?![\u0900-\u097F])"""), "voice mode band karo")
            .replace(Regex("""(?<![\u0900-\u097F])(?:म्यूट\s*हो\s*जाओ|म्यूट\s*हो\s*जा|म्यूट\s*कर\s*दो|म्यूट\s*करो|माइक\s*म्यूट\s*करो|माइक\s*म्यूट|म्यूट)(?![\u0900-\u097F])"""), "mute")
            .replace(Regex("""(?<![\u0900-\u097F])(?:कट\s*कर\s*के|कट\s*करके|कट\s*कर\s*दे|कट\s*कर\s*दो|कट\s*करो|कट\s*कर|कॉल\s*कट\s*करो|कॉल\s*काट\s*दो|फोन\s*काट\s*दो|काट\s*दो)(?![\u0900-\u097F])"""), "cut karke")
            .replace(Regex("""(?<![\u0900-\u097F])(?:बोलना\s*बंद\s*करो|बंद\s*करो\s*बोलना|शांत\s*हो\s*जा|रुक\s*जाओ|रुक\s*जा|रुको|बस\s*करो|रोक\s*दो|स्टॉप)(?![\u0900-\u097F])"""), "stop")
    }
}
