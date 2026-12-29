package com.example.gemini.data.live

import java.util.Locale

/**
 * Pure target-aware node snapshot consumed by [CoordinateRiskPolicy] so unit tests
 * can verify all promotion rules without Android framework stubs.
 */
data class RiskTargetEvidence(
    val primaryLabel: String = "",
    val contentDescription: String = "",
    val viewId: String = "",
    val isCheckable: Boolean = false,
    val isChecked: Boolean = false,
    val isEditable: Boolean = false
) {
    val combinedText: String
        get() = "$primaryLabel $contentDescription ${viewId.substringAfterLast('/')}".trim()
}

/**
 * Target-aware risk policy for coordinate tools (`tap_at`, `swipe_at`, `long_press_at`) (PRD FR-4).
 *
 * Replaces name-based defaulting to MEDIUM so a coordinate tap on Send/Pay/Delete/Buy
 * is always promoted to HIGH and gated by readback confirmation.
 */
object CoordinateRiskPolicy {
    val SENSITIVE_TARGET_REGEX = Regex(
        """(?i)\b(send|pay|payment|buy|purchase|checkout|delete|remove|uninstall|install|call|dial|transfer|place order|confirm payment|factory reset|format|send money|transfer money)\b"""
    )

    val LOW_NAV_REGEX = Regex(
        """(?i)^(back|close|next|previous|see more|show more|expand|more)$"""
    )

    fun classify(
        tool: String,
        @Suppress("UNUSED_PARAMETER") fgPkg: String,
        expectedResult: String?,
        goal: String,
        lastUserUtterance: String,
        expectedLabel: String?,
        hit: RiskTargetEvidence?
    ): ActionRiskLevel {
        val toolL = tool.trim().lowercase(Locale.ROOT)
        val expectedRes = expectedResult.orEmpty().trim()
        val expLabel = expectedLabel.orEmpty().trim()

        // H1: Hit node label/desc/viewId matches sensitive external-effect terms
        if (hit != null && SENSITIVE_TARGET_REGEX.containsMatchIn(hit.combinedText)) {
            return ActionRiskLevel.HIGH
        }
        // H2: Model declared an external-effect expected_result
        if (expectedRes.isNotBlank() && SENSITIVE_TARGET_REGEX.containsMatchIn(expectedRes)) {
            return ActionRiskLevel.HIGH
        }
        // H3: User utterance or goal contains sensitive term AND expected_result is non-blank
        if (expectedRes.isNotBlank() &&
            (SENSITIVE_TARGET_REGEX.containsMatchIn(goal) || SENSITIVE_TARGET_REGEX.containsMatchIn(lastUserUtterance))
        ) {
            return ActionRiskLevel.HIGH
        }
        // H4: Toggling OFF an already-checked non-nav control when target/goal overlaps hit label
        if (hit != null && hit.isCheckable && hit.isChecked && !LOW_NAV_REGEX.matches(hit.primaryLabel.trim())) {
            val hitTokens = tokenize(hit.primaryLabel)
            val intentTokens = tokenize("$expLabel $goal")
            if (hitTokens.isNotEmpty() && hitTokens.any { it in intentTokens }) {
                return ActionRiskLevel.HIGH
            }
        }
        // H5: long_press_at is never LOW
        if (toolL == "long_press_at") {
            return ActionRiskLevel.MEDIUM
        }

        // LOW: swipe_at with no H-signal on expected_result
        if (toolL == "swipe_at") {
            return ActionRiskLevel.LOW
        }
        // LOW: pure navigation tap or blank-label non-checkable/non-editable hit without H-signal
        if (toolL == "tap_at" && hit != null) {
            val lbl = hit.primaryLabel.trim()
            if (lbl.isNotEmpty() && LOW_NAV_REGEX.matches(lbl)) {
                return ActionRiskLevel.LOW
            }
            if (lbl.isBlank() && hit.contentDescription.isBlank() && !hit.isCheckable && !hit.isEditable) {
                return ActionRiskLevel.LOW
            }
        }

        return ActionRiskLevel.MEDIUM
    }

    private val STOPWORDS_2 = setOf(
        "on", "of", "to", "in", "at", "no", "or", "is", "it", "by", "as", "an", "if", "do", "go", "up", "my", "me", "we", "be"
    )

    private fun tokenize(text: String): Set<String> =
        text.lowercase(Locale.ROOT)
            .replace(Regex("""([a-z0-9])-([a-z0-9])"""), "$1$2")
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 && it !in STOPWORDS_2 }
            .toSet()
}
