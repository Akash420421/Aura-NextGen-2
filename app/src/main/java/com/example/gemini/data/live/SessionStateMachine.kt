package com.example.gemini.data.live

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The six authoritative voice session states shared by UI, notification and audio engine.
 */
enum class VoiceSessionState {
    OFF,
    SLEEPING,
    LISTENING,
    THINKING,
    SPEAKING,
    RECONNECTING;

    val shortLabel: String
        get() = when (this) {
            OFF -> "Off"
            SLEEPING -> "Sleeping"
            LISTENING -> "Listening"
            THINKING -> "Thinking"
            SPEAKING -> "Speaking"
            RECONNECTING -> "Reconnecting"
        }

    val notificationText: String
        get() = when (this) {
            OFF -> "Voice Mode off"
            SLEEPING -> "Sleeping — say wake word"
            LISTENING -> "Listening…"
            THINKING -> "Thinking…"
            SPEAKING -> "Speaking…"
            RECONNECTING -> "Reconnecting…"
        }
}

/**
 * Pure-Kotlin validated state machine for the live voice session.
 *
 * Transition rules:
 * - OFF -> LISTENING on voice start (only)
 * - LISTENING -> THINKING after a verified speech turn ends
 * - THINKING -> SPEAKING on first audio chunk
 * - SPEAKING -> LISTENING only when playback actually finishes (or barge-in verified)
 * - any active -> SLEEPING on go_to_sleep
 * - SLEEPING -> LISTENING only on wake word
 * - disconnect -> RECONNECTING -> restores the exact previous state
 */
class SessionStateMachine(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val logSink: (String) -> Unit = { msg -> VoiceDiagnostics.logVoice('I', msg) }
) {
    private val _state = MutableStateFlow(VoiceSessionState.OFF)
    val state: StateFlow<VoiceSessionState> = _state.asStateFlow()

    @Volatile
    var stateBeforeReconnect: VoiceSessionState = VoiceSessionState.LISTENING
        private set

    @Volatile
    var lastTransitionAtMs: Long = 0L
        private set

    val current: VoiceSessionState get() = _state.value

    fun reset() {
        stateBeforeReconnect = VoiceSessionState.LISTENING
        _state.value = VoiceSessionState.OFF
        lastTransitionAtMs = clockMs()
    }

    fun isAllowedTransition(from: VoiceSessionState, to: VoiceSessionState): Boolean {
        if (from == to) return true
        return when (from) {
            VoiceSessionState.OFF ->
                to == VoiceSessionState.LISTENING
            VoiceSessionState.LISTENING ->
                to == VoiceSessionState.THINKING ||
                    to == VoiceSessionState.SLEEPING ||
                    to == VoiceSessionState.RECONNECTING ||
                    to == VoiceSessionState.LISTENING
            VoiceSessionState.THINKING ->
                to == VoiceSessionState.SPEAKING ||
                    to == VoiceSessionState.LISTENING ||
                    to == VoiceSessionState.SLEEPING ||
                    to == VoiceSessionState.RECONNECTING
            VoiceSessionState.SPEAKING ->
                to == VoiceSessionState.LISTENING ||
                    to == VoiceSessionState.SLEEPING ||
                    to == VoiceSessionState.RECONNECTING
            VoiceSessionState.SLEEPING ->
                to == VoiceSessionState.LISTENING ||
                    to == VoiceSessionState.RECONNECTING
            VoiceSessionState.RECONNECTING ->
                to == stateBeforeReconnect ||
                    to == VoiceSessionState.LISTENING ||
                    to == VoiceSessionState.SLEEPING
        }
    }

    /**
     * Attempts a validated transition. Returns false when the transition is illegal and
     * [force] is false (the illegal attempt is still logged for diagnostics).
     */
    @Synchronized
    fun transitionTo(next: VoiceSessionState, reason: String, force: Boolean = false): Boolean {
        val prev = _state.value
        if (prev == next) return false
        if (next == VoiceSessionState.OFF) {
            // Stopping the session is always allowed from every state.
            return apply(prev, next, reason)
        }
        if (!isAllowedTransition(prev, next)) {
            if (!force) {
                val msg = "session_state_rejected ${prev.name}->${next.name} reason=$reason ts=${clockMs()}"
                logSink(msg)
                VoiceSessionLog.record("State", msg)
                return false
            }
        }
        if (next == VoiceSessionState.RECONNECTING && prev != VoiceSessionState.RECONNECTING) {
            stateBeforeReconnect = prev
        }
        return apply(prev, next, reason)
    }

    private fun apply(prev: VoiceSessionState, next: VoiceSessionState, reason: String): Boolean {
        _state.value = next
        lastTransitionAtMs = clockMs()
        val msg = "session_state ${prev.name}->${next.name} reason=$reason ts=$lastTransitionAtMs"
        logSink(msg)
        VoiceSessionLog.record("State", msg)
        return true
    }

    fun startListening(reason: String): Boolean {
        val cur = current
        if (cur == VoiceSessionState.OFF) return transitionTo(VoiceSessionState.LISTENING, reason)
        return transitionTo(VoiceSessionState.LISTENING, reason, force = cur == VoiceSessionState.SLEEPING)
    }

    fun sleep(reason: String): Boolean {
        if (current == VoiceSessionState.OFF || current == VoiceSessionState.SLEEPING) return false
        return transitionTo(VoiceSessionState.SLEEPING, reason, force = true)
    }

    fun wake(reason: String): Boolean {
        if (current != VoiceSessionState.SLEEPING) return false
        return transitionTo(VoiceSessionState.LISTENING, reason)
    }

    fun beginReconnect(reason: String): Boolean {
        val cur = current
        if (cur == VoiceSessionState.OFF) return false
        if (cur == VoiceSessionState.RECONNECTING) return false
        return transitionTo(VoiceSessionState.RECONNECTING, reason)
    }

    fun completeReconnect(reason: String): Boolean {
        if (current != VoiceSessionState.RECONNECTING) return false
        val target = when (stateBeforeReconnect) {
            VoiceSessionState.RECONNECTING,
            VoiceSessionState.OFF -> VoiceSessionState.LISTENING
            else -> stateBeforeReconnect
        }
        return transitionTo(target, reason, force = true)
    }

    fun stop(reason: String): Boolean {
        if (current == VoiceSessionState.OFF) return false
        return transitionTo(VoiceSessionState.OFF, reason, force = true)
    }
}
