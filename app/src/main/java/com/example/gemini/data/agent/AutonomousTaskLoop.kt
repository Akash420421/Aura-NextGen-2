package com.example.gemini.data.agent

import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Autonomous Plan -> Execute -> Verify -> Recover/Retry Agent Loop.
 *
 * Ensures every multi-step phone/app action:
 * 1) Builds an explicit micro-plan
 * 2) Executes one step at a time
 * 3) Runs post-action verification before considering a step complete
 * 4) On failure, records the mistake in [AgentHabitAndMistakeStore] and attempts recovery
 * 5) Continues until verified done or explicitly stopped via [requestStop].
 */
object AutonomousTaskLoop {

    data class PlanStep(
        val id: String,
        val action: String,
        val description: String,
        val maxAttempts: Int = 2,
        val retryDelayMs: Long = 350L
    )

    data class StepExecutionOutcome(
        val success: Boolean,
        val verified: Boolean,
        val summary: String,
        val recoverable: Boolean = true,
        val contextKey: String = "global",
        val avoidHintOnFail: String? = null
    )

    data class StepTrace(
        val stepId: String,
        val action: String,
        val attempt: Int,
        val success: Boolean,
        val verified: Boolean,
        val summary: String
    )

    data class LoopResult(
        val goal: String,
        val completed: Boolean,
        val cancelled: Boolean,
        val completedSteps: Int,
        val totalSteps: Int,
        val traces: List<StepTrace>,
        val finalMessage: String
    )

    private val stopRequested = AtomicBoolean(false)
    private val activeGoal = AtomicReference<String?>(null)

    fun requestStop(reason: String = "user_requested") {
        stopRequested.set(true)
    }

    fun isRunning(): Boolean = activeGoal.get() != null

    fun currentGoal(): String? = activeGoal.get()

    fun resetStopSignal() {
        stopRequested.set(false)
    }

    suspend fun run(
        goal: String,
        steps: List<PlanStep>,
        executor: suspend (step: PlanStep, attempt: Int) -> StepExecutionOutcome,
        verifier: suspend (step: PlanStep, outcome: StepExecutionOutcome) -> StepExecutionOutcome = { _, out -> out },
        recoverer: suspend (step: PlanStep, failedOutcome: StepExecutionOutcome, attempt: Int) -> Unit = { _, _, _ -> }
    ): LoopResult {
        if (steps.isEmpty()) {
            return LoopResult(
                goal = goal,
                completed = false,
                cancelled = false,
                completedSteps = 0,
                totalSteps = 0,
                traces = emptyList(),
                finalMessage = "No steps supplied for goal '$goal'."
            )
        }

        stopRequested.set(false)
        activeGoal.set(goal)
        val traces = mutableListOf<StepTrace>()
        var completedSteps = 0

        try {
            for (step in steps) {
                if (stopRequested.get()) {
                    return LoopResult(
                        goal = goal,
                        completed = false,
                        cancelled = true,
                        completedSteps = completedSteps,
                        totalSteps = steps.size,
                        traces = traces,
                        finalMessage = "Stopped '$goal' cleanly after step $completedSteps/${steps.size} as requested."
                    )
                }

                var stepDone = false
                var lastOutcome = StepExecutionOutcome(false, false, "Not started")
                val attempts = step.maxAttempts.coerceIn(1, 3)

                for (attempt in 1..attempts) {
                    if (stopRequested.get()) {
                        return LoopResult(
                            goal = goal,
                            completed = false,
                            cancelled = true,
                            completedSteps = completedSteps,
                            totalSteps = steps.size,
                            traces = traces,
                            finalMessage = "Stopped '$goal' cleanly during '${step.action}'."
                        )
                    }

                    val executed = executor(step, attempt)
                    val verifiedOutcome = verifier(step, executed)
                    lastOutcome = verifiedOutcome

                    traces.add(
                        StepTrace(
                            stepId = step.id,
                            action = step.action,
                            attempt = attempt,
                            success = verifiedOutcome.success,
                            verified = verifiedOutcome.verified,
                            summary = verifiedOutcome.summary
                        )
                    )

                    if (verifiedOutcome.success && verifiedOutcome.verified) {
                        stepDone = true
                        completedSteps++
                        break
                    }

                    // Persist mistake instinct so repeated attempts & future runs avoid the same trap
                    val avoidRule = verifiedOutcome.avoidHintOnFail
                        ?: "Step '${step.action}' failed verification (${verifiedOutcome.summary.take(100)}); inspect fresh state before retrying."
                    AgentHabitAndMistakeStore.recordMistake(
                        context = verifiedOutcome.contextKey,
                        mistakePattern = "${step.action}: ${verifiedOutcome.summary}",
                        avoidRule = avoidRule,
                        source = "execution_failure"
                    )

                    if (!verifiedOutcome.recoverable || attempt >= attempts) {
                        break
                    }

                    recoverer(step, verifiedOutcome, attempt)
                    if (step.retryDelayMs > 0L) {
                        delay(step.retryDelayMs)
                    }
                }

                if (!stepDone) {
                    return LoopResult(
                        goal = goal,
                        completed = false,
                        cancelled = false,
                        completedSteps = completedSteps,
                        totalSteps = steps.size,
                        traces = traces,
                        finalMessage = "Stopped at step ${completedSteps + 1}/${steps.size} ('${step.action}'): ${lastOutcome.summary}"
                    )
                }
            }

            return LoopResult(
                goal = goal,
                completed = true,
                cancelled = false,
                completedSteps = completedSteps,
                totalSteps = steps.size,
                traces = traces,
                finalMessage = "Verified completion of all $completedSteps/${steps.size} steps for '$goal'."
            )
        } finally {
            activeGoal.compareAndSet(goal, null)
        }
    }
}
