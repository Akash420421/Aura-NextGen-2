package com.example.gemini.data.live

import com.example.gemini.data.live.AssistantTurnGate.TurnAudioDecision
import com.example.gemini.data.live.AssistantTurnGate.TurnAuthState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicDuckControllerTest {

    @Test
    fun `music duck does nothing when no music is playing`() {
        val sm = MusicDuckStateMachine(targetRatio = 0.12f)
        assertNull(sm.onBeginDuck(musicPlaying = false, currentVol = 12, maxVol = 15))
        assertFalse(sm.isDucked)
        assertNull(sm.onRestore(currentVol = 12))
    }

    @Test
    fun `music duck lowers to roughly 10-15 percent and restores exact original volume on stop`() {
        val sm = MusicDuckStateMachine(targetRatio = 0.12f)
        val target = sm.onBeginDuck(musicPlaying = true, currentVol = 12, maxVol = 15)
        assertEquals(1, target)
        assertTrue(sm.isDucked)
        // Idempotent while already ducked
        assertNull(sm.onBeginDuck(musicPlaying = true, currentVol = 1, maxVol = 15))

        val restored = sm.onRestore(currentVol = 1)
        assertEquals(12, restored)
        assertFalse(sm.isDucked)
        assertNull(sm.onRestore(currentVol = 12))
    }

    @Test
    fun `music duck does not overwrite volume if user adjusted it during duck`() {
        val sm = MusicDuckStateMachine(targetRatio = 0.12f)
        assertEquals(2, sm.onBeginDuck(musicPlaying = true, currentVol = 15, maxVol = 15))
        // User turns volume up to 8 while Aura is speaking
        sm.onVolumeObservedDuringDuck(currentVol = 8)
        assertNull(sm.onRestore(currentVol = 8))
        assertFalse(sm.isDucked)

        // Also catches adjustment observed only at restore time
        assertEquals(2, sm.onBeginDuck(musicPlaying = true, currentVol = 15, maxVol = 15))
        assertNull(sm.onRestore(currentVol = 5))
        assertFalse(sm.isDucked)
    }

    @Test
    fun `turn gate suppresses unverified audio and text without ducking`() {
        val gate = AssistantTurnGate(safeDuckDelayMs = 10_000L)
        assertEquals(TurnAuthState.UNVERIFIED, gate.authState)
        assertFalse(gate.shouldAcceptText())
        assertEquals(TurnAudioDecision.SUPPRESS, gate.evaluateAudioChunk(nowMs = 1_000L))
        assertFalse(gate.shouldDuckNow(nowMs = 15_000L))
    }

    @Test
    fun `uncertain turn allows audio without ducking until 10s threshold then ducks`() {
        val gate = AssistantTurnGate(safeDuckDelayMs = 10_000L)
        gate.onUserSpeechAccepted()
        assertEquals(TurnAuthState.UNCERTAIN, gate.authState)
        assertTrue(gate.shouldAcceptText())

        assertEquals(TurnAudioDecision.ALLOW_NO_DUCK, gate.evaluateAudioChunk(nowMs = 2_000L))
        assertEquals(TurnAudioDecision.ALLOW_NO_DUCK, gate.evaluateAudioChunk(nowMs = 11_999L))
        assertFalse(gate.shouldDuckNow(nowMs = 11_999L))

        assertEquals(TurnAudioDecision.ALLOW_AND_DUCK, gate.evaluateAudioChunk(nowMs = 12_000L))
        assertTrue(gate.shouldDuckNow(nowMs = 12_000L))

        // Stopping resets cleanly back to UNVERIFIED
        gate.onAssistantTurnEnded()
        assertEquals(TurnAuthState.UNVERIFIED, gate.authState)
        assertEquals(TurnAudioDecision.SUPPRESS, gate.evaluateAudioChunk(nowMs = 13_000L))
    }

    @Test
    fun `uncertain turn stopping before 10s never ducks`() {
        val gate = AssistantTurnGate(safeDuckDelayMs = 10_000L)
        gate.onUserSpeechAccepted()
        assertEquals(TurnAudioDecision.ALLOW_NO_DUCK, gate.evaluateAudioChunk(nowMs = 500L))
        assertEquals(TurnAudioDecision.ALLOW_NO_DUCK, gate.evaluateAudioChunk(nowMs = 5_000L))
        assertFalse(gate.duckTriggeredForTurn)
        gate.onAssistantTurnEnded()
        assertFalse(gate.duckTriggeredForTurn)
        assertNull(gate.speechStartedAtMs)
    }

    @Test
    fun `fresh non-empty transcript promotes uncertain turn to verified and ducks immediately`() {
        val gate = AssistantTurnGate(safeDuckDelayMs = 10_000L)
        gate.onUserSpeechAccepted()
        assertEquals(TurnAudioDecision.ALLOW_NO_DUCK, gate.evaluateAudioChunk(nowMs = 1_000L))
        gate.onUserTranscript("   ")
        assertEquals(TurnAuthState.UNCERTAIN, gate.authState)

        gate.onUserTranscript("aaj ka mausam kaisa hai")
        assertEquals(TurnAuthState.VERIFIED, gate.authState)
        assertEquals(TurnAudioDecision.ALLOW_AND_DUCK, gate.evaluateAudioChunk(nowMs = 1_200L))
    }

    @Test
    fun `explicit authorized turn ducks immediately`() {
        val gate = AssistantTurnGate(safeDuckDelayMs = 10_000L)
        gate.onExplicitAuthorizedTurn()
        assertEquals(TurnAuthState.VERIFIED, gate.authState)
        assertEquals(TurnAudioDecision.ALLOW_AND_DUCK, gate.evaluateAudioChunk(nowMs = 500L))
    }

    @Test
    fun `non-blank transcript promotes directly from UNVERIFIED to VERIFIED while blank is ignored`() {
        val gate = AssistantTurnGate(safeDuckDelayMs = 10_000L)
        assertEquals(TurnAuthState.UNVERIFIED, gate.authState)
        gate.onUserTranscript("   ")
        assertEquals(TurnAuthState.UNVERIFIED, gate.authState)
        assertEquals(TurnAudioDecision.SUPPRESS, gate.evaluateAudioChunk(nowMs = 1_000L))

        gate.onUserTranscript("hey aura time kya hua")
        assertEquals(TurnAuthState.VERIFIED, gate.authState)
        assertTrue(gate.hasFreshUserSpeech)
        assertTrue(gate.hasFreshNonEmptyTranscript)
        assertEquals(TurnAudioDecision.ALLOW_AND_DUCK, gate.evaluateAudioChunk(nowMs = 1_100L))
    }
}
