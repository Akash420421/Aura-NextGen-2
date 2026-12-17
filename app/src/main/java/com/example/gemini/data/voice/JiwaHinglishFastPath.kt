package com.example.gemini.data.voice

import com.example.gemini.data.live.HindiAsrNormalizer
import com.example.gemini.data.live.PhoneStep
import java.util.Locale

/**
 * Jiwa-style local Hinglish fast-path (`jiwa/app/commands.js` + `languages.js` quickCommand):
 * deterministic commands like "YouTube kholo aur lofi search karo" run on-device with
 * zero AI latency. Anything conversational, negated, or a question returns null and
 * falls through to Gemini Live untouched.
 *
 * Only executed by the Live manager on the FINAL transcript (never interim), like the
 * existing volume fast-path guard. Scroll/volume stay with [FastPathParser] — this
 * parser runs only when that one returns null.
 */
object JiwaHinglishFastPath {

    private val WAKE_PREFIX = Regex(
        """(?i)^(?:hey\s+aura|ok\s+aura|hi\s+aura|aura|hey\s+jarvis|ok\s+jarvis|jarvis)[,\s]+"""
    )
    private val PUNCT_TRIM = Regex("""[.,!?;:"']+$""")
    private val NEGATION = Regex("""\b(mat|nahi|nahin|don't|dont|do\s+not|never|ruk|ruko|stop)\b""")
    private val QUESTION = Regex("""\b(how\s+to|kaise|kyu|kyun|kya\s+hai|explain|matlab|meaning|batao|samjhao)\b""")
    private val OPEN_VERB = """(?:kholo|open\s*karo|open\s*kar\s*do|open)"""

    private val BACK_REGEX = Regex(
        """^(?:back|peeche|wapas|pichli\s+screen)(?:\s+(?:jao|aao|karo|ho\s*jao))?$|^screen\s+par\s+wapas\s+(?:jao|aao)$"""
    )
    private val HOME_REGEX = Regex("""^home(?:\s+screen)?\s+(?:par\s+)?(?:jao|kholo|aao)$""")
    private val CHAIN_REGEX = Regex("""^(.+?)\s+$OPEN_VERB\s*(?:aur|and|,)\s*(.+)$""")
    private val OPEN_ONLY_REGEX = Regex("""^(.+?)\s+$OPEN_VERB$""")
    private val SEARCH_TAIL = Regex("""\s*(?:search\s*karo|search|chalao|play\s*karo|lagao|bajao|play)\s*$""")
    private val SEARCH_HEAD = Regex("""^(?:search|dhundo|khojo)\s+(?:karo\s+)?""")
    private val TYPE_TAIL = Regex("""^(?:likho|type\s*karo|type|note\s*karo)\s*:?\s*(.+)$""")

    fun parse(utterance: String): List<PhoneStep>? {
        if (utterance.isBlank()) return null
        if (HindiAsrNormalizer.isNoiseOrForeignHallucination(utterance)) return null

        val clean = HindiAsrNormalizer.normalize(utterance)
            .replace(WAKE_PREFIX, "")
            .replace(PUNCT_TRIM, "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .lowercase(Locale.ROOT)

        if (clean.length < 3 || clean.split(' ').size > 14) return null
        if (NEGATION.containsMatchIn(clean)) return null
        if (QUESTION.containsMatchIn(clean)) return null

        // Back / Home — single deterministic keys.
        if (BACK_REGEX.matches(clean)) {
            return listOf(PhoneStep(action = "press_key", key = "back"))
        }
        if (HOME_REGEX.matches(clean)) {
            return listOf(PhoneStep(action = "press_key", key = "home"))
        }

        // Chained: "<app> kholo aur <do search / chalao / likho: ...>"
        CHAIN_REGEX.matchEntire(clean)?.let { chain ->
            val app = cleanAppName(chain.groupValues[1]) ?: return null
            val rest = chain.groupValues[2].trim()
            val steps = mutableListOf(
                PhoneStep(action = "open_app", appName = app),
                PhoneStep(action = "wait", waitMs = 1200L)
            )
            val typeMatch = TYPE_TAIL.matchEntire(rest)
            when {
                typeMatch != null -> {
                    // Preserve the user's original casing for typed text when possible.
                    val typed = extractTypedOriginal(utterance) ?: typeMatch.groupValues[1].trim()
                    if (typed.isBlank()) return null
                    steps += PhoneStep(action = "type", text = typed, submit = false)
                }
                isSearchRest(rest) -> {
                    val query = (rest.replace(SEARCH_HEAD, "").replace(SEARCH_TAIL, "")).trim()
                    if (query.isBlank()) return null
                    steps += if (app.contains("youtube") || app == "yt") {
                        PhoneStep(action = "search_and_play", query = query)
                    } else {
                        PhoneStep(action = "type", text = query, submit = true)
                    }
                }
                else -> return null // unknown chained intent -> let Gemini Live handle it
            }
            steps += PhoneStep(action = "inspect")
            return steps
        }

        // Open only: "<app> kholo"
        OPEN_ONLY_REGEX.matchEntire(clean)?.let { m ->
            val app = cleanAppName(m.groupValues[1]) ?: return null
            return listOf(
                PhoneStep(action = "open_app", appName = app),
                PhoneStep(action = "wait", waitMs = 1200L),
                PhoneStep(action = "inspect")
            )
        }

        return null
    }

    private fun isSearchRest(rest: String): Boolean =
        SEARCH_HEAD.containsMatchIn(rest) || SEARCH_TAIL.containsMatchIn(rest)

    private fun cleanAppName(raw: String): String? {
        var app = raw.trim()
            .replace(Regex("^(please|zara|thoda)\\s+"), "")
            .replace(Regex("\\s+app$"), "")
            .trim()
        if (app.length !in 2..30) return null
        if (app.split(' ').size > 3) return null
        if (app.all { it.isDigit() }) return null
        if (QUESTION.containsMatchIn(app) || NEGATION.containsMatchIn(app)) return null
        return app
    }

    /**
     * For "likho: <text>" keep the user's spoken casing/punctuation from the original
     * transcript instead of the lowercased normalized form.
     */
    private fun extractTypedOriginal(original: String): String? {
        val lower = original.lowercase(Locale.ROOT)
        for (kw in listOf("likho", "type karo", "note karo")) {
            val idx = lower.indexOf(kw)
            if (idx >= 0) {
                val after = original.substring(idx + kw.length).trim().trimStart(':', '-', ',').trim()
                if (after.isNotBlank()) return after
            }
        }
        return null
    }
}
