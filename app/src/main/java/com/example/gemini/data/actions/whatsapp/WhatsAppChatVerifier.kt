package com.example.gemini.data.actions.whatsapp

import java.util.Locale

/**
 * Pure, testable safety checks for WhatsApp automation:
 * - never treat a self-chat ("<Name> (You)" / "Message yourself") as another contact
 * - verify the opened chat header actually matches the intended recipient
 * - verify the composer draft exactly matches what we intended to send
 */
object WhatsAppChatVerifier {

    private val SELF_REFERENCE_PHRASES = setOf(
        "me", "myself", "self", "my number", "mera number", "khud", "khud ko",
        "apne ko", "mujhe", "mujhko", "main", "mai", "you", "message yourself"
    )

    private val CONFIRM_PUNCTUATION = Regex("""[\"'.,!?;:()\[\]{}]+""")
    private val NON_WORD = Regex("""[^\p{L}\p{M}\p{N}]+""")
    private val SPACES = Regex("""\s+""")

    fun isSelfReference(raw: String?): Boolean {
        val clean = raw.orEmpty()
            .lowercase(Locale.ROOT)
            .replace(CONFIRM_PUNCTUATION, " ")
            .replace(SPACES, " ")
            .trim()
        if (clean.isEmpty()) return false
        if (clean in SELF_REFERENCE_PHRASES) return true
        val selfPrefixes = listOf("khud ", "apne ", "mere ko ", "mujhe ", "mujhko ")
        if (selfPrefixes.any { clean.startsWith(it) }) return true
        return clean == "mere ko" ||
            clean.endsWith(" ko message yourself") ||
            clean.contains("message yourself")
    }

    fun isSelfChatTitle(title: String?): Boolean {
        val raw = title.orEmpty().trim().lowercase(Locale.ROOT)
        if (raw.isEmpty()) return false
        val normalized = raw.replace(NON_WORD, " ").replace(SPACES, " ").trim()
        return raw.contains("(you)") ||
            raw.contains("(you ") ||
            raw.contains("message yourself") ||
            normalized == "you" ||
            normalized.contains("message yourself")
    }

    /** True when a WhatsApp search/chat row is the user's own "Message yourself" chat. */
    fun isSelfChatRowLabel(label: String?): Boolean {
        val raw = label.orEmpty().trim().lowercase(Locale.ROOT)
        if (raw.isEmpty()) return false
        return isSelfChatTitle(label) ||
            raw == "message yourself" ||
            raw.contains("message yourself") ||
            raw == "you"
    }

    /** True when a WhatsApp chat header is Meta AI (never treat as a human contact unless explicitly asked). */
    fun isMetaAiTitle(title: String?): Boolean {
        val norm = normalizeText(title.orEmpty())
        return norm == "meta ai" || norm.startsWith("meta ai ")
    }

    fun headerMatchesTarget(
        header: String?,
        recipientName: String?,
        phoneDigits: String? = null
    ): Boolean {
        if (header.isNullOrBlank()) return false
        val target = recipientName.orEmpty().trim()
        val targetNorm = normalizeText(target)
        if (isMetaAiTitle(header) && targetNorm != "meta ai") return false
        val selfReference = isSelfReference(target)
        if (!selfReference && isSelfChatTitle(header)) return false
        if (selfReference) {
            return isSelfChatTitle(header) || headerMatchesDigits(header, phoneDigits ?: target) ||
                headerTextMatchesName(header, target)
        }
        if (headerMatchesDigits(header, phoneDigits ?: target)) return true
        return headerTextMatchesName(header, target)
    }

    fun draftMatchesMessage(draft: String?, expectedMessage: String?): Boolean {
        if (expectedMessage.isNullOrBlank()) return true
        if (draft.isNullOrBlank()) return false
        val d = normalizeMessage(draft)
        val e = normalizeMessage(expectedMessage)
        if (d == e) return true
        // Tolerate case, curly quotes, NBSP, zero-width chars and trailing punctuation
        // (e.g. "Hello" vs "hello", "1 baj gaya hai." vs "1 baj gaya hai") while still
        // rejecting any genuinely different leftover draft.
        val dw = normalizeMessageWords(draft)
        val ew = normalizeMessageWords(expectedMessage)
        return dw.isNotEmpty() && dw == ew
    }

    fun messageSnippet(message: String): String =
        message.trim().lowercase(Locale.ROOT).take(24)

    private fun headerTextMatchesName(header: String, targetName: String): Boolean {
        val target = normalizeText(targetName)
        if (target.isEmpty()) return false
        if (isRawPhoneLike(targetName)) return false
        val normalizedHeader = normalizeText(header)
        if (normalizedHeader.isEmpty()) return false
        if (normalizedHeader == target || normalizedHeader.contains(target)) return true
        val tokens = target.split(" ").filter { it.length >= 2 }
        if (tokens.isEmpty()) return false
        return tokens.all { normalizedHeader.contains(it) }
    }

    private fun headerMatchesDigits(header: String, rawPhone: String?): Boolean {
        val expected = digitsTail(rawPhone)
        if (expected.length < 7) return false
        val headerDigits = header.filter { it.isDigit() }
        if (headerDigits.length < 7) return false
        return headerDigits.endsWith(expected) || headerDigits.contains(expected)
    }

    private fun isRawPhoneLike(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        val digits = trimmed.filter { it.isDigit() }
        return digits.length >= 7 && trimmed.all { it.isDigit() || it == '+' || it == ' ' || it == '-' || it == '(' || it == ')' }
    }

    private fun digitsTail(raw: String?): String {
        val digits = raw.orEmpty().filter { it.isDigit() }
        return if (digits.length > 10) digits.takeLast(10) else digits
    }

    private fun normalizeText(raw: String): String =
        raw.lowercase(Locale.ROOT)
            .replace(NON_WORD, " ")
            .replace(SPACES, " ")
            .trim()

    private fun normalizeMessage(raw: String): String =
        raw.replace('\u00A0', ' ')
            .replace("\u200B", "")
            .replace("\u200C", "")
            .replace("\u200D", "")
            .replace('\uFEFF', ' ')
            .replace('\u2019', '\'')
            .replace('\u2018', '\'')
            .trim()
            .replace(SPACES, " ")
            .lowercase(Locale.ROOT)

    private fun normalizeMessageWords(raw: String): String =
        normalizeMessage(raw)
            .replace(NON_WORD, " ")
            .replace(SPACES, " ")
            .trim()
}
