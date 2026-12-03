package com.example.gemini.data.router

import android.content.Context
import android.util.Log
import com.example.gemini.data.voice.ConfidenceGate
import com.example.gemini.data.voice.VoiceIntent
import java.util.Locale

/**
 * Central deterministic command router with whitelist enforcement, confidence gating,
 * and cross-path deduplication so neither FastPath nor Gemini Live double-executes the same turn.
 */
class CommandRouter(
    private val registry: ActionRegistry,
    private val dedupWindowMs: Long = 3_500L
) {
    private data class ExecutionRecord(
        val family: String,
        val turnId: Long,
        val source: String,
        val timestampMs: Long,
        val summary: String
    )

    private val dedupLock = Any()
    @Volatile
    private var lastExecution: ExecutionRecord? = null

    fun familyForAction(action: String): String = when (action.lowercase(Locale.ROOT)) {
        VoiceIntent.ACTION_SCROLL_UP,
        VoiceIntent.ACTION_SCROLL_DOWN,
        VoiceIntent.ACTION_SCROLL_LEFT,
        VoiceIntent.ACTION_SCROLL_RIGHT,
        "scroll_screen",
        "swipe_reel" -> "scroll"
        VoiceIntent.ACTION_SET_VOLUME, "set_volume" -> "volume"
        VoiceIntent.ACTION_SEND_WHATSAPP_IMAGES -> "whatsapp_images"
        else -> action.lowercase(Locale.ROOT)
    }

    /**
     * Checks if an action in the same command family was already executed by `fast_path`
     * for the same voice turn within the deduplication window, preventing double execution.
     */
    fun getRecentFastPathDuplicateSummary(actionOrToolName: String, turnId: Long): String? {
        val family = familyForAction(actionOrToolName)
        val now = System.currentTimeMillis()
        synchronized(dedupLock) {
            val rec = lastExecution ?: return null
            if (rec.source == "fast_path" &&
                rec.family == family &&
                rec.turnId == turnId &&
                (now - rec.timestampMs) in 0..dedupWindowMs
            ) {
                return rec.summary
            }
            return null
        }
    }

    fun markExternalExecution(actionOrToolName: String, turnId: Long, source: String, summary: String) {
        val family = familyForAction(actionOrToolName)
        synchronized(dedupLock) {
            lastExecution = ExecutionRecord(
                family = family,
                turnId = turnId,
                source = source,
                timestampMs = System.currentTimeMillis(),
                summary = summary
            )
        }
    }

    fun clearDedupWindow() {
        synchronized(dedupLock) {
            lastExecution = null
        }
    }

    suspend fun route(context: Context, rawIntent: VoiceIntent, turnId: Long = 0L): ActionResult {
        val intent = rawIntent.sanitized()
        if (intent.action == VoiceIntent.ACTION_OTHER || intent.action !in VoiceIntent.ALLOWED_ACTIONS) {
            Log.w(TAG, "Rejected non-whitelisted or 'other' intent: action='${rawIntent.action}' raw='${rawIntent.rawUtterance}'")
            return ActionResult.Failure("Rejected non-whitelisted action '${rawIntent.action}'")
        }

        when (val decision = ConfidenceGate.evaluate(intent)) {
            is ConfidenceGate.Decision.Ignore -> {
                Log.d(TAG, "ConfidenceGate ignored intent (${intent.action}): ${decision.reason}")
                return ActionResult.Failure(decision.reason)
            }
            is ConfidenceGate.Decision.Clarify -> {
                Log.i(TAG, "ConfidenceGate requested clarification (${intent.confidence}): ${decision.question}")
                return ActionResult.NeedClarification(decision.question)
            }
            is ConfidenceGate.Decision.Execute -> {
                val validated = decision.intent
                val family = familyForAction(validated.action)
                val now = System.currentTimeMillis()
                synchronized(dedupLock) {
                    val prev = lastExecution
                    if (prev != null &&
                        prev.family == family &&
                        prev.turnId == turnId &&
                        (now - prev.timestampMs) in 0..dedupWindowMs
                    ) {
                        Log.i(TAG, "Dedup skipped duplicate ${validated.source} -> ${validated.action} (turn=$turnId already ran via ${prev.source} ${now - prev.timestampMs}ms ago)")
                        return ActionResult.Success(message = prev.summary, verified = true, data = mapOf("deduped" to true))
                    }
                    lastExecution = ExecutionRecord(
                        family = family,
                        turnId = turnId,
                        source = validated.source,
                        timestampMs = now,
                        summary = "Executing ${validated.action}"
                    )
                }

                val executor = registry.resolve(validated.action)
                if (executor == null) {
                    Log.w(TAG, "No registered executor for whitelisted action '${validated.action}'")
                    return ActionResult.Failure("Action '${validated.action}' is not registered yet")
                }

                Log.i(TAG, "Routing [${validated.source}] turn=$turnId -> ${validated.action} (conf=${validated.confidence}, params=${validated.parameters})")
                val res = executor.execute(context, validated.parameters)
                val msg = when (res) {
                    is ActionResult.Success -> res.message
                    is ActionResult.NeedsPermission -> res.message
                    is ActionResult.NeedClarification -> res.prompt
                    is ActionResult.Failure -> res.reason
                }
                synchronized(dedupLock) {
                    lastExecution = ExecutionRecord(
                        family = family,
                        turnId = turnId,
                        source = validated.source,
                        timestampMs = System.currentTimeMillis(),
                        summary = msg
                    )
                }
                return res
            }
        }
    }

    companion object {
        private const val TAG = "CommandRouter"
    }
}
