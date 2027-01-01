package com.example.gemini.data.prompt

/**
 * Strips internal reasoning/meta-instruction monologues (e.g., "Let me keep it brief...",
 * "I should wait for confirmation...") so prompt internals never appear in voice or chat bubbles.
 */
object ThoughtLeakFilter {

    private val CLOSED_THOUGHT_TAG_REGEX = Regex(
        """<(?:!--\s*)?thought(?:\s+[^>]*)?>[\s\S]*?</(?:!--\s*)?/thought(?:\s*--)?>""",
        RegexOption.IGNORE_CASE
    )
    private val UNCLOSED_THOUGHT_TAG_REGEX = Regex(
        """<(?:!--\s*)?thought(?:\s+[^>]*)?>[\s\S]*$""",
        RegexOption.IGNORE_CASE
    )
    private val BOLD_THINKING_HEADER_REGEX = Regex(
        """(?m)^\s*\*\*(?:Thinking|Assessing|Formulating|Crafting|Planning|Analyzing|Responding|Reviewing|Checking|Clarifying|Confirming)[^*\n]{0,80}\*\*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val HTML_SILENT_COMMENT_REGEX = Regex(
        """<!--[\s\S]*?(?:SILENT|PAUSE|NO[\s_-]*SPEECH|INTERNAL|SUPPRESS)[\s\S]*?-->|<!--\s*-->""",
        RegexOption.IGNORE_CASE
    )
    private val BRACE_CONTROL_TAG_REGEX = Regex(
        """\{\s*(?:pause|silence|silent|wait|break|breath|sigh|cough|no[\s_-]*speech|no[\s_-]*text)[^}]{0,32}\}""",
        RegexOption.IGNORE_CASE
    )
    private val BARE_SILENCE_LEAK_REGEX = Regex(
        """(?i)^[\s.,!?;:\-*`()\[\]{}<>"'~_…–—]*((?:silent|silence|silencio|silêncio|silenzio|stille|stumm|ruhig|sin\s+texto|no\s+texto|sem\s+texto|sin\s+voz|no\s+voz|shh+|shush|no\s+text|no\s+speech|blank\s+audio|no\s+audio|empty\s+response|nothing\s+to\s+say)[\s.,!?;:/\-*`()\[\]{}<>"'~_…–—]*)+"""
    )

    private val INVISIBLE_CONTROL_CHARS_REGEX = Regex(
        """[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F-\u009F\u00AD\u200B-\u200F\u202A-\u202E\u2060-\u206F\uFEFF]"""
    )

    private val BARE_JUNK_ONLY_REGEX = Regex(
        """^[\s.,!?;:\-–—_~*•·…/\\|<>()\[\]{}"'`^+=→←↔⇒⇐➡⬅➜➔›»«]+$"""
    )

    private val EDGE_JUNK_REGEX = Regex(
        """(?:^\s*(?:\.{2,}|-{2,}|_{2,}|…|→|->|=>|<-|<=|—)+\s*)+|(?:\s*(?:\.{2,}|-{2,}|_{2,}|…|→|->|=>|<-|<=|—)+\s*)+$"""
    )

    private val META_SENTENCE_REGEXES = listOf(
        Regex("""(?i)^let\s+me\s+keep\s+(?:it|this|my\s+(?:response|reply|answer))\s+brief(?:\s+and\s+natural|\s+in\s+\d+\s+sentences?)?[^.!?\n]*[.!?]?\s*"""),
        Regex("""(?i)^i\s+(?:should|need\s+to|must|will)\s+(?:keep\s+(?:it|this|my\s+response)\s+(?:brief|concise|short)|wait\s+for\s+(?:the\s+user(?:'s)?\s+)?confirmation|follow\s+the\s+system\s+(?:prompt|instructions)|not\s+expose\s+(?:internal|system)|respond\s+in\s+(?:hindi|hinglish|nepali|bhojpuri|english))[^.!?\n]*[.!?]?\s*"""),
        Regex("""(?i)^(?:the\s+user\s+(?:is\s+asking|wants\s+me\s+to|just\s+said)|as\s+instructed\s+in\s+(?:the|my)\s+(?:prompt|guidelines|rules)|per\s+my\s+instructions|remember(?:ing)?\s+to\s+use\s+(?:male|masculine)\s+(?:gender|grammar|forms))[^.!?\n]*[.!?]?\s*""")
    )

    private val INLINE_META_LEAK_REGEX = Regex(
        """(?i)(?:^|\n|\s)(?:let\s+me\s+keep\s+(?:it|this|my\s+(?:response|reply))\s+brief[^.!?\n]*[.!?]?|i\s+should\s+wait\s+for\s+(?:the\s+user(?:'s)?\s+)?confirmation[^.!?\n]*[.!?]?|as\s+instructed,\s+i\s+(?:will|should)\s+keep\s+(?:this|it)\s+short[^.!?\n]*[.!?]?)"""
    )

    fun isPureThoughtLeakChunk(chunk: String): Boolean {
        val trimmed = chunk.replace(INVISIBLE_CONTROL_CHARS_REGEX, "").trim()
        if (trimmed.isBlank()) return false
        if (BOLD_THINKING_HEADER_REGEX.matches(trimmed)) return true
        if (BARE_SILENCE_LEAK_REGEX.matches(trimmed)) return true
        if (BARE_JUNK_ONLY_REGEX.matches(trimmed)) return true
        return sanitizeVoiceTranscript(trimmed).isBlank()
    }

    /** True when a model chunk is only non-speech junk/silence filler ("...", "---", "silencio"). */
    fun isJunkSilenceReply(chunk: String): Boolean {
        val cleaned = chunk.replace(INVISIBLE_CONTROL_CHARS_REGEX, "").trim()
        if (cleaned.isEmpty()) return false
        val stripped = com.example.gemini.data.live.HindiAsrNormalizer.stripSystemNoiseTags(cleaned)
            .replace(HTML_SILENT_COMMENT_REGEX, " ")
            .replace(BRACE_CONTROL_TAG_REGEX, " ")
            .replace(CLOSED_THOUGHT_TAG_REGEX, " ")
            .replace(UNCLOSED_THOUGHT_TAG_REGEX, " ")
            .replace(BOLD_THINKING_HEADER_REGEX, "\n")
            .trim()
        if (stripped.isEmpty()) return false
        return BARE_JUNK_ONLY_REGEX.matches(stripped) || BARE_SILENCE_LEAK_REGEX.matches(stripped)
    }

    fun sanitizeVoiceTranscript(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw.replace(INVISIBLE_CONTROL_CHARS_REGEX, "")
        if (text.isBlank()) return ""
        text = com.example.gemini.data.live.HindiAsrNormalizer.stripSystemNoiseTags(text)
            .replace(HTML_SILENT_COMMENT_REGEX, " ")
            .replace(BRACE_CONTROL_TAG_REGEX, " ")
            .replace(CLOSED_THOUGHT_TAG_REGEX, " ")
            .replace(UNCLOSED_THOUGHT_TAG_REGEX, " ")
            .replace(BOLD_THINKING_HEADER_REGEX, "\n")

        var changed = true
        while (changed) {
            changed = false
            val trimmedStart = text.trimStart()
            for (rx in META_SENTENCE_REGEXES) {
                val stripped = rx.replaceFirst(trimmedStart, "")
                if (stripped != trimmedStart) {
                    text = stripped
                    changed = true
                }
            }
        }

        text = INLINE_META_LEAK_REGEX.replace(text, " ")
        text = EDGE_JUNK_REGEX.replace(text, " ")
        val cleaned = text
            .replace(Regex("""[ \t]{2,}"""), " ")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
        return if (cleaned.isBlank() || BARE_JUNK_ONLY_REGEX.matches(cleaned) ||
            BARE_SILENCE_LEAK_REGEX.matches(cleaned)
        ) "" else cleaned
    }
}
