package com.example.gemini.data.util

import java.util.Locale

/**
 * Parses English and Hinglish ordinals, repeat counts, and index lists (e.g., "pehli",
 * "teesri", "3 baar", "first three", "last two", "pehli teen", "1, 3, 5").
 */
object OrdinalParser {

    private val ORDINAL_WORDS = mapOf(
        // 1
        "pehli" to 1, "pehla" to 1, "pahli" to 1, "pahla" to 1, "first" to 1, "1st" to 1, "ekdum pehli" to 1,
        // 2
        "dusri" to 2, "dusra" to 2, "doosri" to 2, "doosra" to 2, "second" to 2, "2nd" to 2,
        // 3
        "teesri" to 3, "teesra" to 3, "tisri" to 3, "tisra" to 3, "third" to 3, "3rd" to 3,
        // 4
        "chauthi" to 4, "chautha" to 4, "chauthai" to 4, "fourth" to 4, "4th" to 4,
        // 5
        "paanchvi" to 5, "paanchva" to 5, "panchvi" to 5, "panchva" to 5, "paanchwi" to 5, "fifth" to 5, "5th" to 5,
        // 6
        "chhathi" to 6, "chhatha" to 6, "chhati" to 6, "chhata" to 6, "sixth" to 6, "6th" to 6,
        // 7
        "saatvi" to 7, "saatva" to 7, "satvi" to 7, "satva" to 7, "seventh" to 7, "7th" to 7,
        // 8
        "aathvi" to 8, "aathva" to 8, "athvi" to 8, "athva" to 8, "eighth" to 8, "8th" to 8,
        // 9
        "nauvi" to 9, "nauva" to 9, "navvi" to 9, "navva" to 9, "ninth" to 9, "9th" to 9,
        // 10
        "dasvi" to 10, "dasva" to 10, "daswi" to 10, "tenth" to 10, "10th" to 10
    )

    private val CARDINAL_WORDS = mapOf(
        "ek" to 1, "one" to 1,
        "do" to 2, "two" to 2, "twice" to 2, "dobara" to 2,
        "teen" to 3, "three" to 3, "thrice" to 3,
        "chaar" to 4, "char" to 4, "four" to 4,
        "paanch" to 5, "panch" to 5, "five" to 5,
        "chhah" to 6, "chhe" to 6, "cheh" to 6, "six" to 6,
        "saat" to 7, "sat" to 7, "seven" to 7,
        "aath" to 8, "ath" to 8, "eight" to 8,
        "nau" to 9, "nine" to 9,
        "das" to 10, "ten" to 10
    )

    private val REPEAT_DIGIT_REGEX = Regex(
        """(?i)\b(\d{1,2})\s*(?:baar|bar|times?|x|dafa|martaba|reels?|shorts?|videos?)\b"""
    )
    private val REPEAT_WORD_REGEX = Regex(
        """(?i)\b(ek|one|do|two|teen|three|chaar|char|four|paanch|panch|five|chhah|chhe|cheh|six|saat|sat|seven|aath|ath|eight|nau|nine|das|ten)\s*(?:baar|bar|times?|dafa|martaba|reels?|shorts?|videos?)\b"""
    )
    private val BARE_MULTIPLIER_REGEX = Regex("""(?i)\b(twice|thrice|dobara)\b""")

    /** Parses a single ordinal token ("pehli", "3rd", "dusri") into 1..10, or null. */
    fun parseOrdinalToken(token: String): Int? {
        val clean = token.trim().lowercase(Locale.ROOT)
        ORDINAL_WORDS[clean]?.let { return it }
        val numPrefix = Regex("""^(\d{1,2})(?:st|nd|rd|th)?$""").find(clean)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return numPrefix?.takeIf { it in 1..10 }
    }

    /** Parses a cardinal number word or digit string ("teen", "3") into 1..10, or null. */
    fun parseCardinalToken(token: String): Int? {
        val clean = token.trim().lowercase(Locale.ROOT)
        CARDINAL_WORDS[clean]?.let { return it }
        return clean.toIntOrNull()?.takeIf { it in 1..10 }
    }

    /**
     * Extracts repetition count from phrases such as "3 baar scroll down karo",
     * "do baar next reel", "scroll up twice". Clamped to 1..10. Defaults to 1.
     */
    fun extractRepeatCount(text: String): Int {
        val lower = text.trim().lowercase(Locale.ROOT)
        REPEAT_DIGIT_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            return it.coerceIn(1, 10)
        }
        REPEAT_WORD_REGEX.find(lower)?.groupValues?.getOrNull(1)?.let { word ->
            CARDINAL_WORDS[word]?.let { return it.coerceIn(1, 10) }
        }
        BARE_MULTIPLIER_REGEX.find(lower)?.groupValues?.getOrNull(1)?.let { word ->
            CARDINAL_WORDS[word]?.let { return it.coerceIn(1, 10) }
        }
        return 1
    }

    /**
     * Extracts 1-based image/item indexes (clamped 1..10) from natural Hinglish/English phrases:
     * - "pehli image" -> [1]
     * - "pehli aur teesri" -> [1, 3]
     * - "pehli teen" / "first three" -> [1, 2, 3]
     * - "1, 3, 5" -> [1, 3, 5]
     */
    fun extractIndexes(text: String, totalAvailable: Int = 10): List<Int> {
        val lower = text.trim().lowercase(Locale.ROOT)
        if (lower.isBlank()) return emptyList()

        // "first N" or "pehli N"
        val firstNMatch = Regex("""\b(?:first|pehli|pahli|top|shuru\s+ki)\s+(\d+|ek|one|do|two|teen|three|chaar|char|four|paanch|panch|five|chhe|six|saat|seven|aath|eight|nau|nine|das|ten)\b""")
            .find(lower)
        if (firstNMatch != null) {
            val count = parseCardinalToken(firstNMatch.groupValues[1]) ?: 0
            if (count > 0) {
                return (1..count.coerceAtMost(10)).toList()
            }
        }

        // "last N" or "aakhiri N" (requires totalAvailable > 0)
        val lastNMatch = Regex("""\b(?:last|aakhiri|aakhri|akhiri|akhri|pichli)\s+(\d+|ek|one|do|two|teen|three|chaar|char|four|paanch|panch|five)\b""")
            .find(lower)
        if (lastNMatch != null) {
            val count = parseCardinalToken(lastNMatch.groupValues[1]) ?: 0
            val maxItems = totalAvailable.coerceIn(1, 10)
            if (count > 0) {
                val start = (maxItems - count + 1).coerceAtLeast(1)
                return (start..maxItems).toList()
            }
        }

        val found = linkedSetOf<Int>()
        for ((word, idx) in ORDINAL_WORDS) {
            if (Regex("""(?i)(?<!\w)${Regex.escape(word)}(?!\w)""").containsMatchIn(lower)) {
                found.add(idx)
            }
        }
        val bareDigits = Regex("""\b([1-9]|10)\b""").findAll(lower)
        for (m in bareDigits) {
            m.groupValues[1].toIntOrNull()?.takeIf { it in 1..10 }?.let { found.add(it) }
        }
        return found.toList()
    }
}
