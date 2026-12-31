package com.example.gemini.data.live

import java.util.Locale

/**
 * Context-aware normalizer and hallucination filter for Hindi/Hinglish live speech transcripts.
 * Repairs common domain/app/ordinal ASR confusions (without altering normal everyday Hindi/currency)
 * and suppresses foreign-language noise hallucinations (e.g., spurious Spanish/subtitle filler).
 */
object HindiAsrNormalizer {

    data class ScreenContextHint(
        val foregroundPackage: String = "",
        val isMcqOrExam: Boolean = false,
        val isBrowser: Boolean = false,
        val isAuraForeground: Boolean = false
    )

    private val ITALIAN_OR_EUROPEAN_FILLER_PHRASES = listOf(
        "mi scusi",
        "mi scuzi",
        "non ho capito",
        "puoi ripetere",
        "non lo so",
        "grazie mille",
        "buongiorno a tutti",
        "buonasera",
        "arrivederci",
        "sottotitoli",
        "per favore",
        "che cosa"
    )

    private val SPANISH_OR_PORTUGUESE_FILLER_PHRASES = listOf(
        "gracias por ver",
        "muchas gracias",
        "por favor",
        "buenos dias",
        "buenos días",
        "buenas noches",
        "buenas tardes",
        "hola a todos",
        "nos vemos",
        "bienvenidos",
        "subtítulos",
        "subtitulos",
        "suscríbete",
        "suscribete",
        "yo calla",
        "pero bien",
        "qué ha pasado",
        "que ha pasado",
        "esto qué es",
        "esto que es",
        "obrigado por assistir",
        "abre instagram",
        "abrir instagram",
        "leer el"
    )

    private val GERMAN_OR_VIETNAMESE_SHORT_HALLUCINATIONS = setOf(
        "hallo", "tschüss", "danke", "bitte", "jawohl", "guten tag",
        "não", "nao", "sim", "olá", "obrigado", "obrigada",
        "hồ", "ho", "vâng", "không", "cảm ơn",
        "abre", "leer", "si", "sí",
        "salud", "en abril", "ablam", "auschwitz", "nareszcie",
        "dobrze", "dziękuję", "dziekuje", "proszę", "prosze",
        "grazie", "bueno", "entonces", "perdón", "perdon", "disculpa",
        "alors", "voilà", "voila", "c'est", "cest", "bonjour", "salut", "merci"
    )

    private val EUROPEAN_ASR_HALLUCINATION_PHRASES = listOf(
        "en abril", "auschwitz", "nareszcie", "dziękuję", "proszę",
        "salud", "ablam", "c'est la", "bonjour à", "guten tag"
    )

    private val SHORT_TWO_CHAR_ALLOWLIST = setOf(
        "tv", "pc", "dj", "gm", "gn", "hr", "cm", "km", "kg", "mb", "gb"
    )

    private val FOREIGN_FILLER_PHRASES = listOf(
        "amara.org",
        "merci d'avoir",
        "sous-titres",
        "продолжение следует",
        "спасибо за просмотр",
        "подписывайтесь",
        "thank you for watching",
        "thanks for watching",
        "please subscribe",
        "like and subscribe",
        "subtitles by",
        "transcribed by",
        "captioning"
    )

    private val NON_SPEECH_BRACKETED_REGEX = Regex(
        """^[\[\(\*<\{]?\s*(?:nospeech|no[\s_-]*speech(?:[\s_-]*(?:detected|recognized|found))?|speech[\s_-]*not[\s_-]*detected|blank[\s_-]*audio|no[\s_-]*audio|music|applause|laughter|silence|silent|pause|wait|noise|inaudible|background\s+noise|background\s+music|singing|cough|sigh|typing|static|hum|música|aplausos|risas|संगीत|ताली|शोर)\s*[\]\)\*>\}]*$""",
        RegexOption.IGNORE_CASE
    )
    private val SYSTEM_NOISE_TAG_REGEX = Regex(
        """(?iu)</?\s*(?:nospeech|no[\s_-]*speech(?:[\s_-]*(?:detected|recognized|found))?|speech[\s_-]*not[\s_-]*detected|blank[\s_-]*audio|no[\s_-]*audio|silence|silent|pause|music|noise|inaudible|laughter|applause)\s*/?\s*>|<!--[\s\S]*?(?:SILENT|PAUSE|NO[\s_-]*SPEECH|SILENCE)[\s\S]*?-->|<!--\s*-->|[\[\(\{]\s*(?:nospeech|no[\s_-]*speech(?:[\s_-]*(?:detected|recognized|found))?|speech[\s_-]*not[\s_-]*detected|blank[\s_-]*audio|no[\s_-]*audio|music|applause|silence|silent|pause|inaudible|noise)\s*[\]\)\}]"""
    )
    private val SPANISH_ACCENT_OR_FILLER_REGEX = Regex(
        """(?iu)(?:[ñ¿¡áéíóúãõçàèìòù]|[\u1EA0-\u1EF9]|(?<!\p{L})(?:gracias|subt[ií]tulos|suscr[ií]bete|bienvenidos|entonces|tambi[eé]n|buenos|buenas|siguiente|m[uú]sica|aplausos|hablamos|abre|leer)(?!\p{L}))"""
    )
    private val CJK_KANA_HANGUL_REGEX = Regex("[\\u3040-\\u30FF\\u4E00-\\u9FFF\\uAC00-\\uD7AF]+")
    private val CYRILLIC_REGEX = Regex("[\\u0400-\\u04FF]+")
    private val ARABIC_REGEX = Regex("[\\u0600-\\u06FF]+")
    private val LATIN_OR_DEVANAGARI_REGEX = Regex("[a-zA-Z\\u0900-\\u097F]+")

    private val META_SUITE_REGEX = Regex(
        """(?iu)(?<!\p{L})(?:meta\s+(?:melt|sweet|suit|swit)|melt\s+(?:suite|sweet|suit|wal[aei]|plugin|plugins|tool|tools|extension|extensions|ka\s+(?:kya\s+)?scene)|meetha\s+sweet)(?!\p{L})"""
    )
    private val ANTIGEM_ALIAS_REGEX = Regex(
        """(?iu)(?<!\p{L})(?:anti[\s-]?(?:jam|gem|jen|zam)|aunty\s+gem)(?!\p{L})"""
    )
    private val INBUILT_BROWSER_REGEX = Regex(
        """(?iu)(?<!\p{L})(?:in[\s-]?(?:build|built|bill|bil)\s+browser)(?!\p{L})"""
    )
    private val INCOGNITO_REGEX = Regex(
        """(?iu)(?<!\p{L})(?:in[\s-]?cognit[oe]|in[\s-]?cognitive|inkinido|cognito|cognition)(?=\s*(?:tab|mode|mood|kholo|open|window|$|[,.?!]))"""
    )
    private val THREE_DOTS_REGEX = Regex(
        """(?iu)(?<!\p{L})(?:3|three|teen)\s*(?:dot|dots|doubt|daat|point|bindu|line|lines)(?!\p{L})"""
    )
    private val ORDINAL_RUPEE_SLIP_REGEX = Regex(
        """(?iu)(?<!\p{L})(\d{1,3})\s*(?:rupaye|rupay|rupee|rupees|rs\.?|रुपये|रुपए)\s+(k[aei]|wal[aei])(?=\s+(?:answer|ans|option|vikalp|tick|kya|batao|karo|lagao|kaunsa|solve|$|[?,.!]))"""
    )
    private val ORDINAL_EXAM_RUPEE_REGEX = Regex(
        """(?iu)(?<!\p{L})(\d{1,3})\s*(?:rupaye|rupay|rupee|rupees|rs\.?|रुपये|रुपए)(?:\s+(k[aei]|wal[aei]))?(?!\p{L})"""
    )
    private val REAL_MONEY_WORDS_REGEX = Regex(
        """(?iu)(?<!\p{L})(?:recharge|price|cost|petrol|kharcha|bhejo|pay|payment|upi|gpay|phonepe|paytm|paisa|paise|note|coin|balance|bill|total|discount|offer)(?!\p{L})"""
    )
    private val EXAM_CUED_WORDS_REGEX = Regex(
        """(?iu)(?<!\p{L})(?:question|sawaal|sawal|mcq|option|vikalp|answer|tick|next|prev|previous|exam|quiz|test)(?!\p{L})"""
    )

    // Normalize common Devanagari control/direction/volume vocabulary so local deterministic parsers
    // handle Hindi-script ASR transcripts identically to Romanized Hinglish.
    private val DEVANAGARI_DIGITS_MAP = mapOf(
        '०' to '0', '१' to '1', '२' to '2', '३' to '3', '४' to '4',
        '५' to '5', '६' to '6', '७' to '7', '८' to '8', '९' to '9'
    )
    private fun dw(pattern: String): Regex =
        Regex("(?<![\\u0900-\\u097F])(?:$pattern)(?![\\u0900-\\u097F])")

    private val DEVANAGARI_TERM_REPLACEMENTS: List<Pair<Regex, String>> = listOf(
        dw("वॉल्यूम|वाल्यूम|वोल्यूम|वल्यूम") to "volume",
        dw("आवाज़|आवाज|अवाज़|अवाज|साउंड") to "awaz",
        dw("मीडिया") to "media",
        dw("रिंगटोन") to "ringtone",
        dw("अलार्म") to "alarm",
        dw("बढ़ा\\s*दो|बढ़ा\\s*दे|बढ़ाओ|तेज़\\s*करो|तेज\\s*करो") to "badhao",
        dw("घटा\\s*दो|घटा\\s*दे|घटाओ") to "ghatao",
        dw("कम\\s*कर\\s*दो|कम\\s*कर\\s*दे|कम\\s*करो|कम") to "kam",
        dw("अनम्यूट|अन-म्यूट") to "unmute",
        dw("म्यूट|साइलेंट") to "mute",
        dw("फुल|पूरा|ज़्यादा|ज्यादा") to "zyada",
        dw("थोड़ा|थोडा|हल्का") to "thoda",
        dw("परसेंट|प्रतिशत|फ़ीसदी|फीसदी") to "percent",
        dw("स्क्रॉल") to "scroll",
        dw("स्वाइप|स्वाईप") to "swipe",
        dw("नीचे|निचे") to "neeche",
        dw("ऊपर|उपर") to "upar",
        dw("रील्स|रील") to "reel",
        dw("शॉर्ट्स|शॉर्ट|वीडियो") to "short",
        dw("अगली|अगला|आगे") to "agla",
        dw("पिछली|पिछला|पीछे") to "pichla",
        dw("लेफ्ट|बाएं|बाएँ|बायें") to "left",
        dw("राइट|दाएं|दाएँ|दायें") to "right",
        dw("कार्ड") to "card",
        dw("कर\\s*दो|कर\\s*दे|करो|कीजिए") to "karo",
        dw("बार") to "baar",
        dw("मत|नहीं|ना") to "nahi",
        dw("कितना|कितनी|चेक|बताओ") to "kitna"
    )
    private val SWIPE_FIVE_ASR_REGEX = Regex(
        """(?iu)\b((?:left|right|upar|neeche|card)\s+(?:to|tu|se|side|mein|par|pe)?\s*(?:left|right|card)?)\s*five\b"""
    )

    /**
     * Strips inline ASR noise/control tags such as `<nospeech></nospeech>`, `[music]`, `(silence)`.
     */
    fun stripSystemNoiseTags(input: String): String {
        if (input.isBlank()) return ""
        return SYSTEM_NOISE_TAG_REGEX.replace(input, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /**
     * Normalizes Hindi/Hinglish transcripts conservatively using foreground screen context.
     */
    fun normalize(input: String, hint: ScreenContextHint = ScreenContextHint()): String {
        val cleaned = stripSystemNoiseTags(input)
        if (cleaned.isBlank()) return ""
        var text = AuraBrandAliasNormalizer.normalize(cleaned)

        if (text.any { it in '\u0900'..'\u097F' }) {
            val mappedDigits = StringBuilder(text.length)
            for (ch in text) {
                mappedDigits.append(DEVANAGARI_DIGITS_MAP[ch] ?: ch)
            }
            text = mappedDigits.toString()
            for ((rx, repl) in DEVANAGARI_TERM_REPLACEMENTS) {
                text = rx.replace(text, " $repl ")
            }
            text = text.replace(Regex("\\s+"), " ").trim()
        }
        text = text.replace(Regex("""(?iu)\b(left|right)\s+tu\s+(left|right)\b""")) {
            "${it.groupValues[1]} to ${it.groupValues[2]}"
        }
        text = SWIPE_FIVE_ASR_REGEX.replace(text) { "${it.groupValues[1].trim()} swipe" }

        text = ANTIGEM_ALIAS_REGEX.replace(text, "Aura AI")
        text = INBUILT_BROWSER_REGEX.replace(text, "In-Built Browser")
        text = INCOGNITO_REGEX.replace(text, "Incognito")
        text = THREE_DOTS_REGEX.replace(text, "3 dots")
        // Hinglish Reel/Comment ASR repairs ("Cebit this reel" -> "Save this reel")
        text = Regex("""(?iu)(?<!\p{L})(?:cebit|cevit|savit|sabot|sebit|save it)\s+(this\s+reel|reel)(?!\p{L})""")
            .replace(text) { "save ${it.groupValues[1]}" }

        val lower = text.lowercase(Locale.ROOT)
        val hasIceContext = lower.contains("baraf") || lower.contains("ice") || lower.contains("pighal")
        if (!hasIceContext) {
            text = META_SUITE_REGEX.replace(text) { m ->
                val raw = m.value.lowercase(Locale.ROOT)
                when {
                    raw.contains("wale") -> "Meta Suite wale"
                    raw.contains("wala") -> "Meta Suite wala"
                    raw.contains("wali") -> "Meta Suite wali"
                    raw.contains("extension") -> "Meta Suite extension"
                    raw.contains("plugin") -> "Meta Suite plugin"
                    raw.contains("tool") -> "Meta Suite tool"
                    raw.contains("ka kya scene") -> "Meta Suite ka kya scene"
                    raw.contains("ka scene") -> "Meta Suite ka scene"
                    else -> "Meta Suite"
                }
            }
        }

        // Repair Hindi ordinal misheard as currency ("15ve ka" -> "15 rupaye ka")
        val hasMoneyWord = REAL_MONEY_WORDS_REGEX.containsMatchIn(text)
        if (!hasMoneyWord) {
            text = ORDINAL_RUPEE_SLIP_REGEX.replace(text) { m ->
                val num = m.groupValues[1].toIntOrNull()
                val suffix = m.groupValues[2].trim()
                if (num != null && num in 1..250) {
                    if (suffix.isNotEmpty()) "${num}ve $suffix" else "${num}ve"
                } else {
                    m.value
                }
            }
            if (hint.isMcqOrExam || EXAM_CUED_WORDS_REGEX.containsMatchIn(text)) {
                text = ORDINAL_EXAM_RUPEE_REGEX.replace(text) { m ->
                    val num = m.groupValues[1].toIntOrNull()
                    val suffix = m.groupValues[2].trim()
                    if (num != null && num in 1..250) {
                        if (suffix.isNotEmpty()) "${num}ve $suffix" else "${num}ve"
                    } else {
                        m.value
                    }
                }
            }
        }

        return text
    }

    private val BARE_SILENCE_LEAK_REGEX = Regex(
        """(?iu)^(?:silent|silence|stay\s+silent|no[\s_-]*speech(?:[\s_-]*(?:detected|recognized|found))?|nospeech|no[\s_-]*audio|blank[\s_-]*audio|speech[\s_-]*not[\s_-]*detected|nothing\s+to\s+say)(?:[\s.,!?;:]+(?:silent|silence|no[\s_-]*speech))*[\s.,!?;:]*$"""
    )

    fun isAssistantNoiseLeakChunk(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return false
        if (NON_SPEECH_BRACKETED_REGEX.matches(trimmed)) return true
        val stripped = stripSystemNoiseTags(trimmed)
        if (stripped.isBlank()) return true
        return BARE_SILENCE_LEAK_REGEX.matches(stripped)
    }

    private val MEANINGLESS_NON_CONVERSATIONAL_SOLO = setOf(
        "um", "umm", "ummm", "uh", "uhh", "uhhh", "er", "err", "ah", "ahh", "ahhh",
        "sh", "shh", "shhh", "hm", "hmm", "hmmm", "mm", "mmm", "tsk", "cough", "ahem",
        "silent", "silence"
    )

    /**
     * Returns true when a transcript chunk is clearly ambient noise, a meaningless cough/filler sound,
     * or a spurious foreign-language ASR hallucination.
     */
    fun isNoiseOrForeignHallucination(
        text: String,
        activeLanguageTag: String = "auto"
    ): Boolean {
        val stripped = stripSystemNoiseTags(text)
        val trimmed = stripped.trim()
        if (trimmed.length < 2) return true
        if (!trimmed.any { it.isLetterOrDigit() }) return true
        if (NON_SPEECH_BRACKETED_REGEX.matches(trimmed)) return true

        val lower = trimmed.lowercase(Locale.ROOT)
        val alphaOnly = lower.replace(Regex("[^\\p{L}\\s]"), " ").replace(Regex("\\s+"), " ").trim()
        if (alphaOnly in MEANINGLESS_NON_CONVERSATIONAL_SOLO) return true

        // Reject unrecognized 2-char consonant gibberish / stray non-ASCII shards while keeping real short words
        val hasDevanagari = trimmed.any { it in '\u0900'..'\u097F' }
        val hasDigit = trimmed.any { it.isDigit() }
        if (!hasDevanagari && !hasDigit && alphaOnly.length in 1..2 && alphaOnly !in SHORT_TWO_CHAR_ALLOWLIST) {
            val hasAsciiVowel = alphaOnly.any { it in "aeiouy" }
            val allBasicAscii = alphaOnly.all { it in 'a'..'z' || it == ' ' }
            if (!allBasicAscii || !hasAsciiVowel) {
                return true
            }
        }

        val langLower = activeLanguageTag.trim().lowercase(Locale.ROOT)
        val allowSpanishOrPortuguese = langLower.startsWith("es") || langLower.startsWith("pt")
        val allowItalian = langLower.startsWith("it")
        val allowGermanOrViet = langLower.startsWith("de") || langLower.startsWith("vi")
        val allowOtherEuropean = allowSpanishOrPortuguese || allowItalian || allowGermanOrViet ||
            langLower.startsWith("fr") || langLower.startsWith("pl")
        if (!allowOtherEuropean && (alphaOnly in GERMAN_OR_VIETNAMESE_SHORT_HALLUCINATIONS ||
                EUROPEAN_ASR_HALLUCINATION_PHRASES.any { alphaOnly == it || lower.contains(it) })
        ) {
            return true
        }

        if (!allowSpanishOrPortuguese && (trimmed.contains("¿") || trimmed.contains("¡"))) return true
        if (!allowSpanishOrPortuguese && SPANISH_ACCENT_OR_FILLER_REGEX.containsMatchIn(trimmed)) return true
        if (!allowSpanishOrPortuguese && SPANISH_OR_PORTUGUESE_FILLER_PHRASES.any { lower.contains(it) }) return true
        if (!allowItalian && ITALIAN_OR_EUROPEAN_FILLER_PHRASES.any { lower.contains(it) }) return true
        if (FOREIGN_FILLER_PHRASES.any { lower.contains(it) }) return true

        val allowCyrillic = langLower.startsWith("ru")
        val allowCjk = langLower.startsWith("ja") || langLower.startsWith("ko") || langLower.startsWith("zh")
        val allowArabic = langLower.startsWith("ar") || langLower.startsWith("ur")
        val hasExpectedLatinOrDev = LATIN_OR_DEVANAGARI_REGEX.containsMatchIn(trimmed)

        if (!allowCyrillic && CYRILLIC_REGEX.findAll(trimmed).sumOf { it.value.length } >= 2) return true
        if (!allowCjk && CJK_KANA_HANGUL_REGEX.findAll(trimmed).sumOf { it.value.length } >= 2) return true
        if (!allowArabic && ARABIC_REGEX.findAll(trimmed).sumOf { it.value.length } >= 2) return true
        if (!allowCyrillic && CYRILLIC_REGEX.containsMatchIn(trimmed) && !hasExpectedLatinOrDev) return true
        if (!allowCjk && CJK_KANA_HANGUL_REGEX.containsMatchIn(trimmed) && !hasExpectedLatinOrDev) return true
        if (!allowArabic && ARABIC_REGEX.containsMatchIn(trimmed) && !hasExpectedLatinOrDev) return true

        // Reject recurring Hindi/auto ASR garbage hallucinations ("Kardashian", "verde", "poja poja")
        if (!allowSpanishOrPortuguese && alphaOnly in setOf("verde", "poja", "poja poja", "kardashian")) {
            return true
        }

        // Fallback script check for unrecognized non-Latin/non-Devanagari short tokens
        if (!allowOtherEuropean && !allowCyrillic && !allowCjk && !allowArabic && !hasExpectedLatinOrDev) {
            return true
        }

        return false
    }
}
