package com.example.gemini.data.live

/**
 * Pure session task-anchor and anti-drift watchdog policy (PRD FR-6).
 *
 * Retains the user's latest spoken goal and triggers a silent context re-injection
 * after [OBSERVE_STREAK_LIMIT] consecutive observe/scroll calls without progress.
 */
class TaskAnchorPolicy(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val OBSERVE_STREAK_LIMIT = 3
        const val WATCHDOG_COOLDOWN_OBSERVES = 2
        const val ANCHOR_MAX_CHARS = 300
        const val DIRECTIVE_ANCHOR_MAX_CHARS = 220
        const val SPEECH_START_ANCHOR_MAX_AGE_MS = 5L * 60L * 1000L

        val CORRECTION_REGEX = Regex(
            """(?i)\b(nahi|nahin|not that|this one|ye wala|wo wala|that one|instead|mujhe ye|galat)\b"""
        )

        val OBSERVE_TOOLS = setOf(
            "inspect_screen",
            "read_screen",
            "scroll_screen",
            "swipe_at",
            "swipe_reel",
            "start_continuous_scroll"
        )

        val PROGRESS_TOOLS = setOf(
            "tap_at",
            "click_ui_element",
            "long_press_at",
            "type_text",
            "open_app",
            "press_key"
        )
    }

    data class AnchorUpdate(
        val anchor: String,
        val isCorrection: Boolean
    )

    data class ObserveResult(
        val shouldInject: Boolean,
        val streakBeforeReset: Int,
        val directive: String?
    )

    @Volatile
    var anchorText: String = ""
        private set

    @Volatile
    var anchorSetAtMs: Long = 0L
        private set

    @Volatile
    private var observeStreak: Int = 0

    @Volatile
    private var cooldownLeft: Int = 0

    fun isCorrectionUtterance(text: String): Boolean =
        CORRECTION_REGEX.containsMatchIn(text)

    @Synchronized
    fun onUserTurn(text: String): AnchorUpdate {
        val clean = text.trim().take(ANCHOR_MAX_CHARS)
        val isCorrection = anchorText.isNotBlank() && isCorrectionUtterance(clean)
        anchorText = clean
        anchorSetAtMs = clockMs()
        observeStreak = 0
        cooldownLeft = 0
        return AnchorUpdate(anchor = clean, isCorrection = isCorrection)
    }

    @Synchronized
    fun onObserveTool(): ObserveResult {
        if (anchorText.isBlank()) return ObserveResult(false, 0, null)
        if (cooldownLeft > 0) {
            cooldownLeft--
            return ObserveResult(false, observeStreak, null)
        }
        observeStreak++
        if (observeStreak >= OBSERVE_STREAK_LIMIT) {
            val firedStreak = observeStreak
            observeStreak = 0
            cooldownLeft = WATCHDOG_COOLDOWN_OBSERVES
            return ObserveResult(
                shouldInject = true,
                streakBeforeReset = firedStreak,
                directive = buildWatchdogDirective(firedStreak, anchorText)
            )
        }
        return ObserveResult(false, observeStreak, null)
    }

    @Synchronized
    fun onProgressTool() {
        observeStreak = 0
        cooldownLeft = 0
    }

    @Synchronized
    fun reset() {
        anchorText = ""
        anchorSetAtMs = 0L
        observeStreak = 0
        cooldownLeft = 0
    }

    fun freshAnchorForSpeechStart(nowMs: Long = clockMs()): String? {
        val text = anchorText
        if (text.isBlank()) return null
        val age = nowMs - anchorSetAtMs
        return if (age in 0L..SPEECH_START_ANCHOR_MAX_AGE_MS) text.take(DIRECTIVE_ANCHOR_MAX_CHARS) else null
    }

    fun buildCorrectionDirective(anchor: String): String =
        "[SYSTEM] User corrected the request. Current goal is now: \"${anchor.take(DIRECTIVE_ANCHOR_MAX_CHARS)}\". Act on this, not the earlier request."

    fun buildWatchdogDirective(streak: Int, anchor: String): String =
        "[SYSTEM] Anti-drift: you have only observed/scrolled $streak times since the user's current request: \"${anchor.take(DIRECTIVE_ANCHOR_MAX_CHARS)}\". Either act on it now (tap/type/open) or ask ONE clarifying question. Do not inspect/scroll again without acting."
}
