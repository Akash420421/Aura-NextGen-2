package com.example.gemini.data.voice

import com.example.gemini.data.live.DeviceControlHelper
import com.example.gemini.data.live.HindiAsrNormalizer
import com.example.gemini.data.util.OrdinalParser
import java.util.Locale

/**
 * Ultra-low-latency (< 1ms) local Hinglish/Hindi/English parser for deterministic voice commands
 * (scroll up/down, reels/shorts, volume 0-100% / relative / mute).
 * Defers conversational or non-matching utterances cleanly to Gemini Live (`null`).
 */
object FastPathParser {

    private val WAKE_PREFIX = Regex(
        """(?i)^(?:hey\s+aura|ok\s+aura|hi\s+aura|aura|hey\s+jarvis|ok\s+jarvis|jarvis)[,\s]+"""
    )
    private val PUNCT_TRIM = Regex("""[.,!?;:"']+$""")
    private val NEGATION_WORDS = Regex("""\b(mat|nahi|nahin|na|don't|dont|do\s+not|never|ruk|ruko|stop)\b""")
    private val QUESTION_OR_CODE = Regex("""\b(how\s+to|kaise|kya\s+hai|code|script|kotlin|explain|matlab|meaning)\b""")
    private val NON_SCROLL_VERBS = Regex(
        """\b(open|kholo|search|khojo|dhundo|click|tap|dabao|type|likho|whatsapp|call|banao|website|download|install)\b"""
    )
    private val WA_IMAGE_NOUN_REGEX = Regex(
        """\b(image|images|photo|photos|pic|pics|picture|pictures|tasveer|tasveeren|foto|fotos)\b"""
    )
    private val WA_SEND_VERB_REGEX = Regex(
        """\b(bhej|bhejo|bhejdo|bhej\s+do|send|share|forward)\b"""
    )
    private val IMAGE_GEN_BLOCK_REGEX = Regex(
        """\b(generate|create|draw|design|make|banao|bana|wallpaper|sketch)\b"""
    )

    private val PAGER_NEXT_REGEX = Regex(
        """\b(?:(?:next|agla|agli|dusra|dusri|aage|nayi|naya)\s+(?:reel|reels|short|shorts|video|videos)|(?:reel|short)\s+(?:next|aage|badlo|change))\b"""
    )
    private val PAGER_PREV_REGEX = Regex(
        """\b(?:(?:prev|previous|pichla|pichli|piche|peeche|back)\s+(?:reel|reels|short|shorts|video|videos)|(?:reel|short)\s+(?:prev|previous|pichla|piche|peeche|back))\b"""
    )
    private val SCROLL_UP_REGEX = Regex(
        """\b(?:scroll\s+up|up\s+scroll|swipe\s+down|down\s+swipe|(?:upar|oopar)\s+(?:ki\s+taraf\s+)?(?:scroll|jao|karo|aao|le\s+jao|khiskao|move)|(?:neeche|niche)\s+swipe(?:\s+karo)?|scroll\s+(?:upar|oopar)|page\s+up|top\s+par\s+scroll)\b"""
    )
    private val SCROLL_DOWN_REGEX = Regex(
        """\b(?:scroll\s+down|down\s+scroll|swipe\s+up|up\s+swipe|(?:neeche|niche|neche|nichhe)\s+(?:ki\s+taraf\s+)?(?:scroll|jao|karo|aao|le\s+jao|khiskao|move)|(?:upar|oopar)\s+swipe(?:\s+karo)?|scroll\s+(?:neeche|niche|neche|nichhe)|page\s+down|aage\s+scroll\s+karo)\b"""
    )
    // "right to left" moves finger RIGHT -> LEFT (ACTION_SCROLL_LEFT);
    // "left to right" moves finger LEFT -> RIGHT (ACTION_SCROLL_RIGHT).
    private val SWIPE_LEFT_REGEX = Regex(
        """\b(?:right\s+(?:to|se)\s+left(?:\s+(?:swipe|scroll|karo|move))?|swipe\s+left|left\s+(?:swipe|scroll|khiskao)|scroll\s+left|baayein\s+(?:swipe|scroll|karo))\b"""
    )
    private val SWIPE_RIGHT_REGEX = Regex(
        """\b(?:left\s+(?:to|se)\s+right(?:\s+(?:swipe|scroll|karo|move))?|swipe\s+right|right\s+(?:swipe|scroll|khiskao)|scroll\s+right|daayein\s+(?:swipe|scroll|karo))\b"""
    )
    private val AMBIGUOUS_SCROLL_ONLY_REGEX = Regex(
        """^(?:please\s+|zara\s+|thoda\s+|halka\s+|fast\s+|zyada\s+)?scroll(?:\s+(?:karo|kar\s+do|kardo|kar\s+de))?$"""
    )
    private val AMBIGUOUS_DIRECTION_ONLY_REGEX = Regex(
        """^(?:thoda\s+|zyada\s+)?(neeche|niche|neche|upar|oopar)$"""
    )

    fun parse(utterance: String): VoiceIntent? {
        if (utterance.isBlank()) return null
        if (HindiAsrNormalizer.isNoiseOrForeignHallucination(utterance)) return null

        val normalized = HindiAsrNormalizer.normalize(utterance)
            .replace(WAKE_PREFIX, "")
            .replace(PUNCT_TRIM, "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .lowercase(Locale.ROOT)

        if (normalized.length < 2) return null
        if (QUESTION_OR_CODE.containsMatchIn(normalized)) return null

        val words = normalized.split(' ').filter { it.isNotBlank() }
        if (words.size > 10) return null

        val lang = detectLanguage(normalized)

        // 1. Volume fast-path (skip bare 'get' so Gemini answers naturally when queried verbally)
        val parsedVol = DeviceControlHelper.parseNaturalVolumeCommand(normalized)
        if (parsedVol != null && parsedVol.action != "get") {
            val muteFlag = when (parsedVol.action) {
                "mute" -> true
                "unmute" -> false
                else -> null
            }
            val relFlag = when (parsedVol.action) {
                "increase" -> "up"
                "decrease" -> "down"
                else -> null
            }
            val intensity = when {
                parsedVol.stepPercent <= 10 -> "low"
                parsedVol.stepPercent >= 25 -> "high"
                else -> "normal"
            }
            return VoiceIntent(
                action = VoiceIntent.ACTION_SET_VOLUME,
                parameters = VoiceIntentParams(
                    intensity = intensity,
                    volumePercent = parsedVol.percentage,
                    relative = relFlag,
                    mute = muteFlag,
                    volumeAction = parsedVol.action,
                    stream = parsedVol.stream,
                    stepPercent = parsedVol.stepPercent
                ),
                confidence = 0.94f,
                languageDetected = lang,
                rawUtterance = utterance,
                source = "fast_path"
            ).sanitized()
        }

        // Check negations before WhatsApp image / scroll parsing
        if (NEGATION_WORDS.containsMatchIn(normalized)) return null

        // 2. WhatsApp gallery image sending ("pehli image bhej do", "teesri photo Rahul ko bhejo", "2nd and 3rd image send karo")
        if (WA_IMAGE_NOUN_REGEX.containsMatchIn(normalized) &&
            WA_SEND_VERB_REGEX.containsMatchIn(normalized) &&
            !IMAGE_GEN_BLOCK_REGEX.containsMatchIn(normalized)
        ) {
            val indexes = OrdinalParser.extractIndexes(normalized)
            if (indexes.isNotEmpty()) {
                val contact = extractWhatsAppImageContact(normalized)
                return VoiceIntent(
                    action = VoiceIntent.ACTION_SEND_WHATSAPP_IMAGES,
                    parameters = VoiceIntentParams(
                        imageIndexes = indexes,
                        contactName = contact
                    ),
                    confidence = 0.93f,
                    languageDetected = lang,
                    rawUtterance = utterance,
                    source = "fast_path"
                ).sanitized()
            }
        }

        val cleanScroll = normalized
            .replace(Regex("\\b(?:kar\\s*do|kar\\s*de|kardo|karde|kijiye|kar)\\b"), "karo")
            .replace(Regex("\\b(?:oopar)\\b"), "upar")
            .replace(Regex("\\b(?:niche|neche|nichhe)\\b"), "neeche")

        if (NON_SCROLL_VERBS.containsMatchIn(cleanScroll) && !cleanScroll.contains("scroll") && !cleanScroll.contains("swipe")) {
            return null
        }

        val intensity = extractIntensity(cleanScroll)
        val repeatCount = OrdinalParser.extractRepeatCount(cleanScroll)

        // 2. Explicit Horizontal Card / Page Swipe ("left to right swipe karo", "right to left swipe karo")
        if (SWIPE_RIGHT_REGEX.containsMatchIn(cleanScroll)) {
            return VoiceIntent(
                action = VoiceIntent.ACTION_SCROLL_RIGHT,
                parameters = VoiceIntentParams(
                    intensity = intensity,
                    repeatCount = repeatCount,
                    pagerBehavior = false
                ),
                confidence = 0.94f,
                languageDetected = lang,
                rawUtterance = utterance,
                source = "fast_path"
            ).sanitized()
        }
        if (SWIPE_LEFT_REGEX.containsMatchIn(cleanScroll)) {
            return VoiceIntent(
                action = VoiceIntent.ACTION_SCROLL_LEFT,
                parameters = VoiceIntentParams(
                    intensity = intensity,
                    repeatCount = repeatCount,
                    pagerBehavior = false
                ),
                confidence = 0.94f,
                languageDetected = lang,
                rawUtterance = utterance,
                source = "fast_path"
            ).sanitized()
        }

        // 3. Pager Reels / Shorts next & previous
        if (PAGER_NEXT_REGEX.containsMatchIn(cleanScroll)) {
            return VoiceIntent(
                action = VoiceIntent.ACTION_SCROLL_DOWN,
                parameters = VoiceIntentParams(
                    intensity = intensity,
                    repeatCount = repeatCount,
                    pagerBehavior = true
                ),
                confidence = 0.94f,
                languageDetected = lang,
                rawUtterance = utterance,
                source = "fast_path"
            ).sanitized()
        }
        if (PAGER_PREV_REGEX.containsMatchIn(cleanScroll)) {
            return VoiceIntent(
                action = VoiceIntent.ACTION_SCROLL_UP,
                parameters = VoiceIntentParams(
                    intensity = intensity,
                    repeatCount = repeatCount,
                    pagerBehavior = true
                ),
                confidence = 0.94f,
                languageDetected = lang,
                rawUtterance = utterance,
                source = "fast_path"
            ).sanitized()
        }

        // 3. Explicit Scroll Up / Down
        if (SCROLL_UP_REGEX.containsMatchIn(cleanScroll)) {
            return VoiceIntent(
                action = VoiceIntent.ACTION_SCROLL_UP,
                parameters = VoiceIntentParams(
                    intensity = intensity,
                    repeatCount = repeatCount
                ),
                confidence = 0.93f,
                languageDetected = lang,
                rawUtterance = utterance,
                source = "fast_path"
            ).sanitized()
        }
        if (SCROLL_DOWN_REGEX.containsMatchIn(cleanScroll)) {
            return VoiceIntent(
                action = VoiceIntent.ACTION_SCROLL_DOWN,
                parameters = VoiceIntentParams(
                    intensity = intensity,
                    repeatCount = repeatCount
                ),
                confidence = 0.93f,
                languageDetected = lang,
                rawUtterance = utterance,
                source = "fast_path"
            ).sanitized()
        }

        // 4. Short ambiguous fragments -> medium confidence for ConfidenceGate clarification (0.50..0.75)
        if (AMBIGUOUS_SCROLL_ONLY_REGEX.matches(cleanScroll)) {
            return VoiceIntent(
                action = VoiceIntent.ACTION_SCROLL_DOWN,
                parameters = VoiceIntentParams(intensity = intensity, repeatCount = repeatCount),
                confidence = 0.65f,
                languageDetected = lang,
                rawUtterance = utterance,
                source = "fast_path"
            ).sanitized()
        }
        val dirOnly = AMBIGUOUS_DIRECTION_ONLY_REGEX.matchEntire(cleanScroll)
        if (dirOnly != null) {
            val act = if (dirOnly.groupValues[1] == "upar") {
                VoiceIntent.ACTION_SCROLL_UP
            } else {
                VoiceIntent.ACTION_SCROLL_DOWN
            }
            return VoiceIntent(
                action = act,
                parameters = VoiceIntentParams(intensity = intensity, repeatCount = 1),
                confidence = 0.62f,
                languageDetected = lang,
                rawUtterance = utterance,
                source = "fast_path"
            ).sanitized()
        }

        return null
    }

    private fun extractWhatsAppImageContact(clean: String): String? {
        val stopWords = setOf(
            "whatsapp", "whatsap", "watsapp", "image", "images", "photo", "photos",
            "pic", "pics", "picture", "pictures", "tasveer", "tasveeren", "foto",
            "send", "bhej", "bhejo", "bhejdo", "share", "karo", "kardo", "par", "pe",
            "gallery", "recent", "chat", "please", "zara", "bhai"
        )
        val patterns = listOf(
            Regex("""\b([a-z\u0900-\u097f]{2,20}(?:\s+[a-z\u0900-\u097f]{2,20})?)\s+ko\s+(?:pehli|dusri|teesri|chauthi|paanchvi|chhathi|saatvi|aathvi|nauvi|dasvi|first|second|third|\d)"""),
            Regex("""\b(?:to|ko)\s+([a-z\u0900-\u097f]{2,20}(?:\s+[a-z\u0900-\u097f]{2,20})?)(?=\s+(?:on\s+whatsapp|whatsapp|par|pe|bhej|bhejo|send|karo|$))"""),
            Regex("""\b([a-z\u0900-\u097f]{2,20}(?:\s+[a-z\u0900-\u097f]{2,20})?)\s+ko(?:\s+(?:bhej|send))?""")
        )
        for (rx in patterns) {
            val raw = rx.find(clean)?.groupValues?.getOrNull(1)?.trim() ?: continue
            val words = raw.split(Regex("\\s+")).filter { it.length >= 2 && it !in stopWords }
            if (words.isNotEmpty()) {
                return words.joinToString(" ") { w ->
                    w.replaceFirstChar { ch -> ch.uppercase(Locale.ROOT) }
                }
            }
        }
        return null
    }

    private fun extractIntensity(clean: String): String = when {
        Regex("""\b(thoda|thoda\s+sa|halka|slightly|little|small|slow|slowly|kam)\b""").containsMatchIn(clean) -> "low"
        Regex("""\b(zyada|jyada|fast|bahut|full|tez|jaldi|large|long)\b""").containsMatchIn(clean) -> "high"
        else -> "normal"
    }

    private fun detectLanguage(clean: String): String {
        val hasDevanagari = clean.any { it in '\u0900'..'\u097F' }
        val hasHindiWords = Regex("""\b(karo|neeche|upar|awaz|badhao|kam|thoda|zyada|baar|agla|pichla)\b""").containsMatchIn(clean)
        val hasEnglishWords = Regex("""\b(scroll|volume|mute|unmute|next|previous|up|down|fast|percent|set)\b""").containsMatchIn(clean)
        return when {
            hasDevanagari && !hasEnglishWords -> "hi"
            hasHindiWords -> "hinglish"
            else -> "en"
        }
    }
}
