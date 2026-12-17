package com.example.gemini.data.live

/**
 * Jiwa-style phone action batch — ported *pattern* from AryaBandhu/jiwa
 * (`app/commands.js` tool + `app/gemini.js` execute loop + `app/controls/cost.js` effects),
 * re-implemented for Android/Aura. The Electron/Windows code itself does not run here;
 * steps delegate to Aura's existing tools (click_ui_element, type_text, ...) in the manager.
 *
 * Jiwa discipline preserved:
 *  - one tool call carries 1..8 ordered steps, then the model waits for the result
 *    and a fresh screen (the manager sends a fresh frame after each batch),
 *  - every step declares its `effect`; risky effects need explicit user approval first,
 *  - an identical batch is never applied twice, and a turn stops after many rounds.
 *
 * This file is deliberately free of Android and org.json types so the guard logic is
 * plain-JVM unit-testable.
 */
data class PhoneStep(
    val action: String,
    val effect: String = "none",
    val text: String = "",
    val targetName: String = "",
    val x: Int? = null,
    val y: Int? = null,
    val direction: String = "",
    val appName: String = "",
    val key: String = "",
    val query: String = "",
    val waitMs: Long = 1000L,
    val submit: Boolean = false
) {
    fun canonicalKey(): String = listOf(
        action, effect, text.trim(), targetName.trim(), x?.toString() ?: "",
        y?.toString() ?: "", direction.trim(), appName.trim(), key.trim(),
        query.trim(), submit.toString()
    ).joinToString("|")

    companion object {
        fun batchKey(steps: List<PhoneStep>): String =
            steps.joinToString(";;") { it.canonicalKey() }
    }
}

object JiwaActionSpec {
    val ACTIONS = setOf(
        "tap", "type", "scroll", "swipe", "open_app",
        "press_key", "wait", "inspect", "search_and_play"
    )

    /** Mirrors Jiwa `controls/cost.js` effects. Anything not "none" is a real-world consequence. */
    val EFFECTS = setOf("none", "pay", "delete", "send", "move", "run", "agree")

    /** Effects that must never run silently in hands-free voice mode. */
    val RISKY_EFFECTS = setOf("pay", "delete", "send", "move", "run", "agree")

    const val MAX_STEPS = 8
    const val MAX_ROUNDS = 40
    internal const val DUPLICATE_STOP_STREAK = 2
    internal const val TURN_WINDOW_MS = 120_000L

    fun normalizeEffect(raw: String?): String {
        val e = raw?.trim()?.lowercase()?.replace(' ', '_') ?: "none"
        return if (e in EFFECTS) e else "none"
    }

    /** Returns a model-facing error message, or null when the batch is well-formed. */
    fun validate(steps: List<PhoneStep>): String? {
        if (steps.isEmpty()) return "No steps provided. Send 1-$MAX_STEPS steps."
        if (steps.size > MAX_STEPS) {
            return "Too many steps (${steps.size}). Send at most $MAX_STEPS predictable steps, then inspect the new screen."
        }
        for ((i, s) in steps.withIndex()) {
            val a = s.action.trim().lowercase()
            if (a !in ACTIONS) return "Step ${i + 1}: unsupported action '$a'."
            when (a) {
                "tap" -> if (s.targetName.isBlank() && s.x == null && s.y == null) {
                    return "Step ${i + 1}: tap needs target_name (visible text) or x/y coordinates."
                }
                "type" -> if (s.text.isBlank()) return "Step ${i + 1}: type needs text."
                "open_app" -> if (s.appName.isBlank() && s.text.isBlank()) {
                    return "Step ${i + 1}: open_app needs app_name."
                }
                "press_key" -> if (s.key.isBlank()) return "Step ${i + 1}: press_key needs key (back|home|recents)."
                "search_and_play" -> if (s.query.isBlank() && s.text.isBlank()) {
                    return "Step ${i + 1}: search_and_play needs query."
                }
            }
        }
        return null
    }

    fun riskyEffectsIn(steps: List<PhoneStep>): List<String> =
        steps.map { normalizeEffect(it.effect) }.filter { it in RISKY_EFFECTS }.distinct()
}

/**
 * Cross-call guard for phone_action batches (Jiwa `gemini.js` execute loop):
 * effect gate first, then identical-batch repeat suppression, then a rounds cap.
 * State lazily resets after a quiet window so a later turn starts fresh.
 */
class JiwaBatchGuard(private val nowMs: () -> Long = { System.currentTimeMillis() }) {

    enum class Verdict { PROCEED, BLOCKED_EFFECT, SKIPPED_DUPLICATE, STOP_ROUNDS }

    data class CheckResult(
        val verdict: Verdict,
        val message: String,
        val blockingEffects: List<String> = emptyList()
    )

    private var lastExecutedKey: String? = null
    private var duplicateStreak = 0
    private var rounds = 0
    private var lastBatchAtMs = 0L

    @Synchronized
    fun check(steps: List<PhoneStep>, approved: Boolean): CheckResult {
        val now = nowMs()
        if (lastBatchAtMs > 0L && now - lastBatchAtMs > JiwaActionSpec.TURN_WINDOW_MS) resetLocked()

        val risky = JiwaActionSpec.riskyEffectsIn(steps)
        if (risky.isNotEmpty() && !approved) {
            lastBatchAtMs = now
            return CheckResult(
                Verdict.BLOCKED_EFFECT,
                "Blocked: this batch has risky effect(s) $risky. First ask the user in one short sentence " +
                    "and only re-call phone_action with approved=true after the user clearly says yes.",
                risky
            )
        }

        val key = PhoneStep.batchKey(steps)
        if (key == lastExecutedKey) {
            duplicateStreak++
            lastBatchAtMs = now
            return if (duplicateStreak >= JiwaActionSpec.DUPLICATE_STOP_STREAK) {
                CheckResult(
                    Verdict.STOP_ROUNDS,
                    "Stopped: the same action batch was already executed twice. Pause and tell the user " +
                        "what is done and what remains; wait for a new instruction."
                )
            } else {
                CheckResult(
                    Verdict.SKIPPED_DUPLICATE,
                    "Skipped: this exact action batch already ran. Do not repeat it — look at the fresh " +
                        "screen and either continue differently or reply to the user."
                )
            }
        }

        rounds++
        lastBatchAtMs = now
        if (rounds > JiwaActionSpec.MAX_ROUNDS) {
            return CheckResult(
                Verdict.STOP_ROUNDS,
                "Stopped after many steps. Tell the user in one short sentence what is left and wait."
            )
        }
        return CheckResult(Verdict.PROCEED, "Proceed.")
    }

    @Synchronized
    fun recordExecuted(steps: List<PhoneStep>) {
        lastExecutedKey = PhoneStep.batchKey(steps)
        duplicateStreak = 0
        lastBatchAtMs = nowMs()
    }

    @Synchronized
    fun reset() = resetLocked()

    private fun resetLocked() {
        lastExecutedKey = null
        duplicateStreak = 0
        rounds = 0
        lastBatchAtMs = 0L
    }
}

data class StepOutcome(val ok: Boolean, val message: String, val state: String = "")

data class BatchOutcome(
    val status: String,
    val message: String,
    val completedSteps: Int,
    val totalSteps: Int,
    val results: List<StepOutcome>,
    val verified: Boolean
)

/**
 * Runs one validated batch through an injected step runner. Stops at the first
 * failed step (like Jiwa: never repeat a failing action blindly).
 */
class JiwaBatchExecutor(private val guard: JiwaBatchGuard) {

    suspend fun execute(
        steps: List<PhoneStep>,
        approved: Boolean,
        runner: suspend (PhoneStep, Int) -> StepOutcome
    ): BatchOutcome {
        JiwaActionSpec.validate(steps)?.let { err ->
            return BatchOutcome("error", err, 0, steps.size, emptyList(), verified = false)
        }
        val normalized = steps.map { it.copy(action = it.action.trim().lowercase(), effect = JiwaActionSpec.normalizeEffect(it.effect)) }

        when (val check = guard.check(normalized, approved)) {
            is JiwaBatchGuard.CheckResult -> when (check.verdict) {
                JiwaBatchGuard.Verdict.BLOCKED_EFFECT -> return BatchOutcome(
                    status = "needs_approval",
                    message = check.message,
                    completedSteps = 0,
                    totalSteps = normalized.size,
                    results = emptyList(),
                    verified = false
                )
                JiwaBatchGuard.Verdict.SKIPPED_DUPLICATE -> return BatchOutcome(
                    status = "skipped_duplicate",
                    message = check.message,
                    completedSteps = 0,
                    totalSteps = normalized.size,
                    results = emptyList(),
                    verified = false
                )
                JiwaBatchGuard.Verdict.STOP_ROUNDS -> return BatchOutcome(
                    status = "stopped",
                    message = check.message,
                    completedSteps = 0,
                    totalSteps = normalized.size,
                    results = emptyList(),
                    verified = false
                )
                JiwaBatchGuard.Verdict.PROCEED -> Unit
            }
        }

        val results = mutableListOf<StepOutcome>()
        for ((index, step) in normalized.withIndex()) {
            val outcome = runner(step, index)
            results += outcome
            if (!outcome.ok) {
                return BatchOutcome(
                    status = if (results.size > 1) "partial" else "error",
                    message = "Step ${index + 1} (${step.action}) failed: ${outcome.message} " +
                        "Stopped here — inspect the fresh screen before choosing another way.",
                    completedSteps = results.count { it.ok },
                    totalSteps = normalized.size,
                    results = results,
                    verified = false
                )
            }
        }
        guard.recordExecuted(normalized)
        return BatchOutcome(
            status = "success",
            message = "Executed ${normalized.size} step(s). A fresh screen frame was sent; " +
                "check the new screen before the next batch. Reply in one short sentence when done.",
            completedSteps = normalized.size,
            totalSteps = normalized.size,
            results = results,
            verified = true
        )
    }
}
