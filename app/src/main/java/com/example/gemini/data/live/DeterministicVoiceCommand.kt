package com.example.gemini.data.live

import java.util.Locale

enum class VoiceCommandAction {
    MUTE_MIC,
    UNMUTE_MIC,
    STOP_PLAYBACK,
    END_VOICE_SESSION,
    ENABLE_ADVANCED_MODE,
    ENABLE_SMART_ADVANCED_MODE,
    DISABLE_ADVANCED_MODE,
    PAUSE_MEDIA,
    RESUME_MEDIA,
    NEXT_MEDIA,
    PREVIOUS_MEDIA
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

    private val EXACT_UNMUTE_MIC = setOf(
        "unmute",
        "unmute karo",
        "unmute kar do",
        "mic on",
        "mic on karo",
        "mic chalu karo",
        "mike on karo",
        "wake up",
        "wake up aura",
        "hello aura",
        "hey aura",
        "hi aura",
        "ok aura",
        "aura",
        "jarvis",
        "hey jarvis",
        "ok jarvis",
        "okay jarvis",
        "hi jarvis",
        "hello jarvis",
        "suno jarvis"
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
        "rehne do",
        "rehne do ab",
        "rehne do yaar",
        "rehne do abhi",
        "chhodo",
        "chhod do",
        "chhod do ab",
        "chhodo yaar",
        "mat bolo",
        "bolna mat",
        "ab mat bolo",
        "kuch mat bolo",
        "kuchh mat bolo",
        "jab tak tera naam na lu",
        "jab tak tera naam na lun",
        "jab tak tera naam nahi lu",
        "jab tak tera naam nahi lun",
        "jab tak naam na lu",
        "jab tak naam na lun",
        "jab tak main na bolu",
        "jab tak main na bolun",
        "jab tak aura na bolu",
        "jab tak aura na bolun",
        "chup",
        "chup ho ja",
        "chup ho jao",
        "chup rah",
        "chup raho",
        "chup reh",
        "chup rahiyo",
        "ab chup ho ja",
        "ab chup reh",
        "abhi mat bol",
        "abhi mat bolo",
        "bol mat",
        "sun mat",
        "tujhse nahi bol raha",
        "main tujhse nahi bol raha",
        "tujhe nahi kaha",
        "maine tujhe nahi kaha",
        "shant ho ja",
        "shant ho jao",
        "be quiet",
        "quiet",
        "shut up",
        "cancel"
    )

    private val EXACT_ENABLE_SMART_ADVANCED = setOf(
        "live calling",
        "live calling mode",
        "live calling mode on",
        "live calling mode on karo",
        "live calling mode chalu karo",
        "live call mode",
        "live call",
        "call mode on",
        "live voice mode",
        "switch live calling mode",
        "switch to live calling mode",
        "smart advanced",
        "smart advanced mode",
        "switch smart advanced mode",
        "switch to smart advanced mode",
        "smart advanced mode on",
        "smart advanced mode on karo",
        "smart advanced mode on kar do",
        "smart advanced mode chalu karo",
        "smart advanced mode chalu kar do",
        "smart advanced mode start",
        "smart advanced mode start karo",
        "smart advanced mode me switch karo",
        "smart advanced mode mein switch karo",
        "smart advanced mode me jao",
        "smart advanced mode mein jao",
        "smart advanced mode me aao",
        "smart advanced mode me aaja",
        "smart advanced mode mein aao",
        "smart advanced mode mein aaja",
        "enable smart advanced mode",
        "turn on smart advanced mode",
        "activate smart advanced mode",
        "smart mode",
        "smart mode on",
        "smart mode on karo",
        "smart mode on kar do",
        "smart mode chalu karo",
        "smart voice mode",
        "switch smart mode",
        "switch to smart mode",
        "hybrid mode",
        "hybrid mode on",
        "hybrid mode chalu karo",
        "auto router mode",
        "auto route mode"
    )

    private val EXACT_ENABLE_ADVANCED = setOf(
        "switch advanced mode",
        "switch to advanced mode",
        "switch advanced voice mode",
        "switch to advanced voice mode",
        "advanced voice mode",
        "advanced voice mode on",
        "advanced voice mode on karo",
        "advanced voice mode chalu karo",
        "advanced voice mode me switch karo",
        "advanced voice mode mein switch karo",
        "bhai advanced voice mode",
        "bhai advanced voice mode me switch kar ja",
        "advanced mode",
        "advanced mode on",
        "advanced mode on karo",
        "advanced mode on kar do",
        "advanced mode chalu karo",
        "advanced mode chalu kar do",
        "advanced mode start",
        "advanced mode start karo",
        "advanced mode me switch karo",
        "advanced mode mein switch karo",
        "advanced mode me jao",
        "advanced mode mein jao",
        "advanced mode me aao",
        "advanced mode me aaja",
        "advanced mode mein aao",
        "advanced mode mein aaja",
        "advanced mode enable",
        "enable advanced mode",
        "turn on advanced mode",
        "activate advanced mode",
        "switch agent mode",
        "switch to agent mode",
        "agent mode on",
        "agent mode on karo",
        "agent mode chalu karo",
        "switch jarvis mode",
        "switch to jarvis mode",
        "jarvis mode on",
        "jarvis mode on karo",
        "jarvis mode chalu karo"
    )

    private val EXACT_DISABLE_ADVANCED = setOf(
        "switch normal mode",
        "switch to normal mode",
        "normal mode",
        "normal mode on",
        "normal mode on karo",
        "normal mode me wapas",
        "normal mode mein wapas",
        "normal mode me wapas aao",
        "normal mode me wapas aaja",
        "normal mode mein wapas aao",
        "normal mode mein wapas aaja",
        "normal mode me jao",
        "normal mode mein jao",
        "normal mode me aaja",
        "normal mode me aao",
        "normal mode me aa ja",
        "normal mode me aa jao",
        "normal mode me aja",
        "normal mode mein aaja",
        "normal mode mein aao",
        "normal mode mein aa jao",
        "normal mode me aana",
        "normal mode mein aana",
        "wapas normal mode",
        "wapas normal mode me aao",
        "wapas normal mode me aaja",
        "normal me aaja",
        "normal me aao",
        "normal mode karo",
        "normal mode kar do",
        "normal mode chalu karo",
        "normal voice mode",
        "normal voice mode me aaja",
        "normal voice mode me aao",
        "switch to normal voice mode",
        "switch back to normal mode",
        "exit advanced mode",
        "leave advanced mode",
        "disable advanced mode",
        "turn off advanced mode",
        "advanced mode off",
        "advanced mode off karo",
        "advanced mode band karo",
        "advanced mode band kar do",
        "smart advanced mode off",
        "smart advanced mode off karo",
        "smart advanced mode band karo",
        "smart advanced mode band kar do",
        "smart mode off",
        "smart mode off karo",
        "smart mode band karo",
        "hybrid mode off",
        "hybrid mode band karo",
        "agent mode off",
        "agent mode band karo",
        "jarvis mode off",
        "jarvis mode band karo"
    )

    private val SILENT_STANDBY_WITH_NEGATION = setOf(
        "mat bolo",
        "bolna mat",
        "ab mat bolo",
        "kuch mat bolo",
        "kuchh mat bolo",
        "jab tak tera naam na lu",
        "jab tak tera naam na lun",
        "jab tak tera naam nahi lu",
        "jab tak tera naam nahi lun",
        "jab tak naam na lu",
        "jab tak naam na lun",
        "jab tak main na bolu",
        "jab tak main na bolun",
        "jab tak aura na bolu",
        "jab tak aura na bolun",
        "tujhse nahi bol raha",
        "main tujhse nahi bol raha",
        "tujhe nahi kaha",
        "maine tujhe nahi kaha",
        "abhi mat bol",
        "abhi mat bolo",
        "bol mat"
    )

    // Multi-sentence silent standby ("Chup ho ja ... jab main tera naam lunga jabhi boliyo",
    // "main tujhse nahi bol raha ... chup rahiyo")
    private val MULTI_SENTENCE_SILENT_STANDBY_REGEX = Regex(
        """(?iu)(?:(?:chup(?:\s+ho\s+ja(?:o)?|\s+rah(?:o|iyo)?|\s+reh)?|shant\s+ho\s+ja(?:o)?|mat\s+bol(?:o)?|bolna\s+mat).{0,65}(?:naam|jab\s+tak|boliyo|bolna\s+mat|mat\s+bol)|jab\s+tak.{0,45}(?:naam|aura|main).{0,35}(?:na\s+lu|nahi\s+lu|lunga|lungi|bolu|bolun|jabhi\s+boliyo|tab\s+tak\s+chup|mat\s+bol)|(?:tujhse|tujhe)\s+nahi\s+(?:bol\s+rah|kaha|keh\s+rah))"""
    )

    private val EXACT_PAUSE_MEDIA = setOf(
        "pause",
        "pause music",
        "pause media",
        "pause song",
        "pause karo",
        "pause kar do",
        "pause kar de",
        "music pause",
        "music pause karo",
        "media pause",
        "media pause karo",
        "song pause",
        "song pause karo",
        "gaana pause",
        "gaana pause karo",
        "gana pause",
        "gaana roko",
        "gaana rok do",
        "gana roko",
        "music roko",
        "music rok do",
        "media roko",
        "gaana band karo",
        "gaana band kar do",
        "gana band karo",
        "song band karo",
        "music band karo",
        "music band kar do",
        "music stop karo",
        "song stop karo",
        "gaana stop karo"
    )

    private val EXACT_RESUME_MEDIA = setOf(
        "play",
        "resume",
        "resume music",
        "resume media",
        "resume song",
        "play music",
        "play media",
        "play song",
        "music play",
        "music play karo",
        "media play",
        "media play karo",
        "song play",
        "song play karo",
        "play karo",
        "play kar do",
        "music chalao",
        "music chala do",
        "media chalao",
        "media chala do",
        "song chalao",
        "song chala do",
        "gaana chalao",
        "gaana chala do",
        "gana chalao",
        "gaana bajao",
        "gaana baja do",
        "gana bajao",
        "music bajao",
        "song bajao",
        "music chalu karo",
        "gaana chalu karo",
        "continue music",
        "continue song"
    )

    private val EXACT_NEXT_MEDIA = setOf(
        "next",
        "next song",
        "next music",
        "next track",
        "next media",
        "next gaana",
        "next gana",
        "next karo",
        "next kar do",
        "song next",
        "skip song",
        "skip track",
        "agla gaana",
        "agla gana",
        "agla song",
        "agli song",
        "agla music",
        "agla bajao",
        "agla laga do",
        "gaana change karo",
        "gaana change kar do",
        "gaana badlo",
        "gaana badal do",
        "song change karo",
        "song change kar do",
        "music change karo",
        "change song",
        "change gaana",
        "gaana change kar do",
        "gaana change kar de",
        "song change kar de",
        "dusra gaana",
        "doosra gaana",
        "dusra gana",
        "dusra song",
        "doosra song",
        "dusra gaana lagao",
        "dusra gaana bajao",
        "dusra gaana chalao"
    )

    private val EXACT_PREVIOUS_MEDIA = setOf(
        "previous",
        "prev",
        "previous song",
        "previous track",
        "prev song",
        "previous music",
        "previous media",
        "previous gaana",
        "previous karo",
        "pichla gaana",
        "pichhla gaana",
        "pichla gana",
        "pichla song",
        "pichhla song",
        "pichli song",
        "back song",
        "go back song",
        "previous lagao",
        "pichla gaana lagao",
        "pichla gaana bajao",
        "pichla gaana chalao"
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
        // Explicit silent-standby phrases legitimately contain "mat"/"na"/"nahi" ("mat bolo",
        // "jab tak tera naam nahi lun", multi-sentence "chup ho ja ... jab main tera naam lunga jabhi boliyo").
        if (normalized in SILENT_STANDBY_WITH_NEGATION) return VoiceCommandAction.STOP_PLAYBACK
        if (MULTI_SENTENCE_SILENT_STANDBY_REGEX.containsMatchIn(normalized)) {
            return VoiceCommandAction.STOP_PLAYBACK
        }
        if (NEGATION_WORDS.containsMatchIn(normalized)) return null

        // Deterministic media transport commands must be matched BEFORE the generic
        // media/volume guard because their phrases legitimately contain "media"/"music"/"gaana".
        when {
            normalized in EXACT_PAUSE_MEDIA -> return VoiceCommandAction.PAUSE_MEDIA
            normalized in EXACT_RESUME_MEDIA -> return VoiceCommandAction.RESUME_MEDIA
            normalized in EXACT_NEXT_MEDIA -> return VoiceCommandAction.NEXT_MEDIA
            normalized in EXACT_PREVIOUS_MEDIA -> return VoiceCommandAction.PREVIOUS_MEDIA
        }

        // Never hijack longer task sentences ("Instagram pe scroll stop mat karo", "media mute karo").
        if (normalized.contains("volume") || normalized.contains("media") ||
            normalized.contains("ringtone") || normalized.contains("alarm") ||
            normalized.contains("awaz") && !normalized.contains("bolna")
        ) {
            return null
        }

        return when {
            normalized in EXACT_END_SESSION -> VoiceCommandAction.END_VOICE_SESSION
            normalized in EXACT_DISABLE_ADVANCED -> VoiceCommandAction.DISABLE_ADVANCED_MODE
            normalized in EXACT_ENABLE_SMART_ADVANCED -> VoiceCommandAction.ENABLE_SMART_ADVANCED_MODE
            normalized in EXACT_ENABLE_ADVANCED -> VoiceCommandAction.ENABLE_ADVANCED_MODE
            normalized in EXACT_MUTE_MIC -> VoiceCommandAction.MUTE_MIC
            normalized in EXACT_UNMUTE_MIC -> VoiceCommandAction.UNMUTE_MIC
            normalized in EXACT_STOP_PLAYBACK -> VoiceCommandAction.STOP_PLAYBACK
            else -> null
        }
    }

    private val WAKE_PHRASE_REGEX = Regex(
        """(?iu)^\s*(?:(?:hello|hey|hi|ok|okay|suno|sun)\s+)?(?:aura|aurora|ora|jarvis)(?:[\s,.!?]+(?:suno|sun|help|wake\s*up|listen|bolo|batao|bhai|please|yaar))?\s*[,.!?]*$|^\s*(?:hello|hey|hi|ok|okay|suno|sun)\s+(?:aura|aurora|ora|jarvis)\b""",
        RegexOption.IGNORE_CASE
    )

    /** True ONLY when the user explicitly addresses Aura/Jarvis (never casual mentions inside another sentence). */
    fun isWakePhrase(rawUtterance: String): Boolean {
        if (rawUtterance.isBlank()) return false
        val normalized = HindiAsrNormalizer.normalize(mapDevanagariControlPhrases(rawUtterance.trim()))
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isBlank()) return false
        if (normalized == "aura" || normalized == "aurora" || normalized == "jarvis") return true
        return WAKE_PHRASE_REGEX.containsMatchIn(normalized)
    }

    /** True when the utterance is an explicit unmute/listen-again command (works during silent standby). */
    fun isUnmuteCommand(rawUtterance: String): Boolean {
        val action = classify(rawUtterance)
        return action == VoiceCommandAction.UNMUTE_MIC
    }

    private fun mapDevanagariControlPhrases(input: String): String {
        return input
            .replace(Regex("""(?iu)\bmute\s+(?:हो\s*जाओ|हो\s*जा|कर\s*दो|कर\s*दे|करो|कर)(?![\u0900-\u097F])"""), "mute")
            .replace(Regex("""(?iu)\b(?:mic|mike)\s+म्यूट(?:\s*(?:कर\s*दो|करो|कर))?(?![\u0900-\u097F])"""), "mic mute")
            .replace(Regex("""(?iu)\b(?:call\s+|phone\s+)?(?:cut|kat)\s*(?:कर\s*के|करके|कर\s*दे|कर\s*दो|करो|कर|काट\s*दो)(?![\u0900-\u097F])"""), "cut karke")
            .replace(Regex("""(?iu)\b(?:voice(?:\s*mode)?|session)\s*(?:बंद|ऑफ)\s*(?:कर\s*दो|कर\s*दे|करो)?(?![\u0900-\u097F])"""), "voice mode band karo")
            .replace(Regex("""(?<![\u0900-\u097F])(?:म्यूट\s*हो\s*जाओ|म्यूट\s*हो\s*जा|म्यूट\s*कर\s*दो|म्यूट\s*करो|माइक\s*म्यूट\s*करो|माइक\s*म्यूट|म्यूट)(?![\u0900-\u097F])"""), "mute")
            .replace(Regex("""(?<![\u0900-\u097F])(?:कट\s*कर\s*के|कट\s*करके|कट\s*कर\s*दे|कट\s*कर\s*दो|कट\s*करो|कट\s*कर|कॉल\s*कट\s*करो|कॉल\s*काट\s*दो|फोन\s*काट\s*दो|काट\s*दो)(?![\u0900-\u097F])"""), "cut karke")
            .replace(Regex("""(?iu)जब\s*तक\s*(?:मैं\s+)?(?:तेरा\s+)?(?:नाम\s*(?:नहीं|ना|न)\s*(?:लूँ|लूं|लू|लेता|लेती)|औरा\s*(?:नहीं|ना|न)\s*(?:बोलूँ|बोलूं|बोलू|कहूँ|कहूं))(?:\s*(?:तब\s*तक\s*)?(?:कुछ\s*)?(?:चुप\s*रहो|मत\s*बोलो|बोलना\s*मत))?"""), "jab tak tera naam na lun")
            .replace(Regex("""(?<![\u0900-\u097F])(?:चुप\s*हो\s*जाओ|चुप\s*हो\s*जा|चुप\s*रहो|चुप\s*रह|चुप|बोलना\s*बंद\s*करो|बंद\s*करो\s*बोलना|बोलना\s*मत|मत\s*बोलो|अब\s*मत\s*बोलो|कुछ\s*मत\s*बोलो|शांत\s*हो\s*जा|रुक\s*जाओ|रुक\s*जा|रुको|बस\s*करो|रोक\s*दो|रहने\s*दो|रहने\s*दो\s*अब|छोड़\s*दो|छोड़ो|स्टॉप)(?![\u0900-\u097F])"""), "stop")
            .replace(Regex("""(?<![\u0900-\u097F])(?:अनम्यूट|माइक\s*(?:चालू|ऑन)\s*करो|वेक\s*अप|जागो|हैलो\s*औरा|हे\s*जार्विस|ओके\s*जार्विस|सुनो\s*जार्विस|जार्विस)(?![\u0900-\u097F])"""), "unmute")
            .replace(Regex("""(?iu)(?:स्विच\s*(?:टू\s*)?)?(?:स्मार्ट\s*(?:एडवांस्ड|एडवांस|advanced)|एडवांस्ड|एडवांस|smart\s*advanced|advanced|smart|स्मार्ट|हाइब्रिड|hybrid)\s*मोड\s*(?:ऑफ|बंद)(?:\s*(?:कर\s*दो|कर\s*दे|करो))?"""), "advanced mode off")
            .replace(Regex("""(?iu)(?:स्विच\s*(?:टू\s*)?)?(?:स्मार्ट\s*(?:एडवांस्ड|एडवांस|advanced)?|smart\s*advanced|हाइब्रिड|hybrid)\s*मोड(?!\s*(?:ऑफ|बंद|off\b))(?:\s*(?:ऑन|चालू|स्टार्ट|में\s*स्विच|में\s*जाओ))?(?:\s*(?:कर\s*दो|कर\s*दे|करो))?"""), "switch smart advanced mode")
            .replace(Regex("""(?iu)(?:स्विच\s*(?:टू\s*)?)?(?:एडवांस्ड|एडवांस|advanced)\s*मोड(?!\s*(?:ऑफ|बंद|off\b))(?:\s*(?:ऑन|चालू|स्टार्ट|में\s*स्विच|में\s*जाओ))?(?:\s*(?:कर\s*दो|कर\s*दे|करो))?"""), "switch advanced mode")
            .replace(Regex("""(?iu)(?:स्विच\s*(?:टू\s*)?)?(?:नॉर्मल|normal)\s*(?:वॉइस\s*)?मोड\s*(?:में|मे|पर)\s*(?:वापस\s*)?(?:आ\s*जाओ|आ\s*जा|आओ|आ\s*ओ|जाओ|आ)"""), "normal mode me aaja")
            .replace(Regex("""(?iu)(?:वापस\s*)?(?:नॉर्मल|normal)\s*(?:वॉइस\s*)?मोड(?:\s*(?:ऑन|चालू|में\s*वापस(?:\s*आओ|\s*आ\s*जाओ|\s*जाओ)?|में\s*जाओ|पर\s*वापस(?:\s*आओ|\s*जाओ)?))?(?:\s*(?:कर\s*दो|कर\s*दे|करो))?"""), "switch normal mode")
            .replace(Regex("""(?iu)(?:म्यूजिक|म्युजिक|गाना|गाने|गीत|सॉन्ग|music|song|gaana)\s*(?:बंद|रोक|पॉज|pause)(?:\s*(?:कर\s*दो|कर\s*दे|करो|दो))?"""), "pause media")
            .replace(Regex("""(?iu)(?:म्यूजिक|म्युजिक|गाना|गाने|गीत|सॉन्ग|music|song|gaana)\s*(?:चला\s*दो|चलाओ|बजा\s*दो|बजाओ|चालू\s*करो|play|laga\s*do|lagao|chalao|bajao)(?:\s*(?:कर\s*दो|कर\s*दे|करो|दो))?"""), "resume media")
            .replace(Regex("""(?iu)(?:अगला|अगली|नेक्स्ट|next)\s*(?:गाना|गीत|सॉन्ग|song|gaana|track|music)(?:\s*(?:चलाओ|बजाओ|लगाओ|chalao|bajao|lagao))?"""), "next song")
            .replace(Regex("""(?iu)(?:गाना|गीत|सॉन्ग|song|gaana)\s*(?:बदल\s*दो|बदलो|change|badlo)(?:\s*(?:कर\s*दो|कर\s*दे|करो|दो))?"""), "next song")
            .replace(Regex("""(?iu)(?:पिछला|पिछली|प्रीवियस|previous|prev)\s*(?:गाना|गीत|सॉन्ग|song|gaana|track|music)(?:\s*(?:चलाओ|बजाओ|लगाओ|chalao|bajao|lagao))?"""), "previous song")
    }
}
