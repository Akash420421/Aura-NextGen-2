package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionStateMachineTest {

    @Test
    fun `starts OFF and only allows LISTENING as the first active state`() {
        val logs = mutableListOf<String>()
        val machine = SessionStateMachine(clockMs = { 1000L }, logSink = { logs.add(it) })
        assertEquals(VoiceSessionState.OFF, machine.current)

        assertFalse(machine.transitionTo(VoiceSessionState.THINKING, "bad_from_off"))
        assertFalse(machine.transitionTo(VoiceSessionState.SPEAKING, "bad_from_off"))
        assertFalse(machine.transitionTo(VoiceSessionState.SLEEPING, "bad_from_off"))
        assertEquals(VoiceSessionState.OFF, machine.current)
        assertTrue(logs.any { it.contains("session_state_rejected OFF->THINKING") })

        assertTrue(machine.transitionTo(VoiceSessionState.LISTENING, "voice_start"))
        assertEquals(VoiceSessionState.LISTENING, machine.current)
        assertEquals(1000L, machine.lastTransitionAtMs)
    }

    @Test
    fun `follows LISTENING to THINKING to SPEAKING to LISTENING and rejects illegal jumps`() {
        val machine = SessionStateMachine(clockMs = { 2000L }, logSink = {})
        assertTrue(machine.startListening("voice_start"))

        // Cannot jump directly from LISTENING to SPEAKING.
        assertFalse(machine.transitionTo(VoiceSessionState.SPEAKING, "illegal_jump"))
        assertEquals(VoiceSessionState.LISTENING, machine.current)

        assertTrue(machine.transitionTo(VoiceSessionState.THINKING, "speech_ended"))
        assertTrue(machine.transitionTo(VoiceSessionState.SPEAKING, "first_audio_chunk"))

        // SPEAKING must finish playback before returning to LISTENING (no direct THINKING).
        assertFalse(machine.transitionTo(VoiceSessionState.THINKING, "illegal_speaking_to_thinking"))
        assertTrue(machine.transitionTo(VoiceSessionState.LISTENING, "playback_finished"))
        assertEquals(VoiceSessionState.LISTENING, machine.current)
    }

    @Test
    fun `go to sleep works from any active state and only wake word returns to listening`() {
        val machine = SessionStateMachine(clockMs = { 3000L }, logSink = {})
        assertFalse(machine.sleep("off_cannot_sleep"))
        assertEquals(VoiceSessionState.OFF, machine.current)

        assertTrue(machine.startListening("start"))
        assertTrue(machine.sleep("go_to_sleep"))
        assertEquals(VoiceSessionState.SLEEPING, machine.current)
        assertFalse(machine.sleep("already_sleeping"))

        // Nothing except wake/reconnect/stop can leave SLEEPING.
        assertFalse(machine.transitionTo(VoiceSessionState.THINKING, "sleep_no_thinking"))
        assertFalse(machine.transitionTo(VoiceSessionState.SPEAKING, "sleep_no_speaking"))
        assertTrue(machine.wake("jago_jarvis"))
        assertEquals(VoiceSessionState.LISTENING, machine.current)
        assertFalse(machine.wake("not_sleeping"))
    }

    @Test
    fun `sleep from speaking stops playback state immediately`() {
        val machine = SessionStateMachine(clockMs = { 4000L }, logSink = {})
        assertTrue(machine.startListening("start"))
        assertTrue(machine.transitionTo(VoiceSessionState.THINKING, "turn_end"))
        assertTrue(machine.transitionTo(VoiceSessionState.SPEAKING, "chunk"))
        assertTrue(machine.sleep("go_to_sleep"))
        assertEquals(VoiceSessionState.SLEEPING, machine.current)
    }

    @Test
    fun `disconnect enters RECONNECTING and restores the exact previous state`() {
        val machine = SessionStateMachine(clockMs = { 5000L }, logSink = {})
        assertFalse(machine.beginReconnect("off_reconnect"))

        assertTrue(machine.startListening("start"))
        assertTrue(machine.transitionTo(VoiceSessionState.THINKING, "thinking"))
        assertTrue(machine.beginReconnect("network_lost"))
        assertEquals(VoiceSessionState.RECONNECTING, machine.current)
        assertEquals(VoiceSessionState.THINKING, machine.stateBeforeReconnect)
        assertFalse(machine.beginReconnect("duplicate_reconnect"))
        assertTrue(machine.completeReconnect("socket_ready"))
        assertEquals(VoiceSessionState.THINKING, machine.current)
        assertFalse(machine.completeReconnect("not_reconnecting"))

        // Restore SPEAKING as well.
        assertTrue(machine.transitionTo(VoiceSessionState.SPEAKING, "chunk"))
        assertTrue(machine.beginReconnect("go_away"))
        assertTrue(machine.completeReconnect("resumed"))
        assertEquals(VoiceSessionState.SPEAKING, machine.current)
    }

    @Test
    fun `stop transitions to OFF from every state and emits logs`() {
        val logs = mutableListOf<String>()
        val machine = SessionStateMachine(clockMs = { 6000L }, logSink = { logs.add(it) })
        assertFalse(machine.stop("already_off"))

        assertTrue(machine.startListening("start"))
        assertTrue(machine.transitionTo(VoiceSessionState.THINKING, "turn_end"))
        assertTrue(machine.transitionTo(VoiceSessionState.SPEAKING, "chunk"))
        assertTrue(machine.transitionTo(VoiceSessionState.RECONNECTING, "lost"))
        assertTrue(machine.stop("disconnect_fatal"))
        assertEquals(VoiceSessionState.OFF, machine.current)
        assertFalse(machine.stop("again"))

        assertTrue(logs.any { it.contains("session_state") })
        assertNotNull(logs.lastOrNull())
    }
}
