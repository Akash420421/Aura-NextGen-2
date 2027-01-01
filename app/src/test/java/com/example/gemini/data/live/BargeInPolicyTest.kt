package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BargeInPolicyTest {

    private class FakeVadEngine(var fixedProb: Float = 0.0f) : LocalVadEngine {
        override val name: String = "FakeVad"
        override fun probability(pcm16kFrame: ByteArray, length: Int): Float = fixedProb
    }

    private fun loudFrame(sampleValue: Short = 6000): ByteArray {
        val out = ByteArray(VoiceConfig.FRAME_BYTES)
        for (i in 0 until VoiceConfig.SAMPLES_PER_FRAME) {
            val s = if (i % 2 == 0) sampleValue.toInt() else (-sampleValue.toInt())
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun `class A non-speech while speaking is ignored completely without ducking`() {
        VoiceDiagnostics.debugEnabled = false
        val fakeEngine = FakeVadEngine(0.15f)
        val vad = LocalVadGate(fakeEngine, clockMs = { 1000L })
        val policy = BargeInPolicy()

        val dec = vad.processFrame(loudFrame(1200), isAssistantSpeaking = true)
        val action = policy.evaluateFrameWhileSpeaking(false, loudFrame(1200), dec, nowMs = 1000L)
        assertTrue(action is BargeInAction.Ignore)
    }

    @Test
    fun `class B short 200ms speech enters pending and resumes when stopped before 400ms`() {
        VoiceDiagnostics.debugEnabled = false
        val fakeEngine = FakeVadEngine(0.92f)
        var now = 5000L
        val vad = LocalVadGate(fakeEngine, clockMs = { now })
        val policy = BargeInPolicy()

        val firstDec = vad.processFrame(loudFrame(), isAssistantSpeaking = true)
        val firstAction = policy.evaluateFrameWhileSpeaking(false, loudFrame(), firstDec, now)
        assertTrue(firstAction is BargeInAction.EnterPendingAndDuck)

        // Continue for 180ms more (200ms total < 400ms)
        repeat(9) {
            now += VoiceConfig.FRAME_DURATION_MS
            val d = vad.processFrame(loudFrame(), isAssistantSpeaking = true)
            val a = policy.evaluateFrameWhileSpeaking(true, loudFrame(), d, now)
            assertTrue(a is BargeInAction.Ignore)
        }

        // Now drop back to silence twice to clear single-frame dip allowance -> must reject & resume
        fakeEngine.fixedProb = 0.05f
        repeat(2) {
            now += VoiceConfig.FRAME_DURATION_MS
            vad.processFrame(ByteArray(VoiceConfig.FRAME_BYTES), isAssistantSpeaking = true)
        }
        val silenceDec = vad.processFrame(ByteArray(VoiceConfig.FRAME_BYTES), isAssistantSpeaking = true)
        val rejectAction = policy.evaluateFrameWhileSpeaking(true, ByteArray(VoiceConfig.FRAME_BYTES), silenceDec, now)
        assertTrue(rejectAction is BargeInAction.RejectPendingAndResume)
    }

    @Test
    fun `class C sustained 240ms speech confirms interrupt with buffered frames`() {
        VoiceDiagnostics.debugEnabled = false
        val fakeEngine = FakeVadEngine(0.94f)
        var now = 2000L
        val vad = LocalVadGate(fakeEngine, clockMs = { now })
        val policy = BargeInPolicy()

        val d0 = vad.processFrame(loudFrame(), isAssistantSpeaking = true)
        assertTrue(policy.evaluateFrameWhileSpeaking(false, loudFrame(), d0, now) is BargeInAction.EnterPendingAndDuck)

        var confirmed: BargeInAction.ConfirmInterrupt? = null
        repeat(22) { // up to 440ms
            now += VoiceConfig.FRAME_DURATION_MS
            val d = vad.processFrame(loudFrame(), isAssistantSpeaking = true)
            val act = policy.evaluateFrameWhileSpeaking(true, loudFrame(), d, now)
            if (act is BargeInAction.ConfirmInterrupt) {
                confirmed = act
                return@repeat
            }
        }
        val confirmedAction = requireNotNull(confirmed)
        assertEquals(BargeInClass.CLASS_C_CONFIRMED, confirmedAction.classification)
        assertTrue(confirmedAction.capturedFrames.isNotEmpty())
        assertTrue(confirmedAction.stopDeadlineMs <= VoiceConfig.BARGE_IN_STOP_DEADLINE_MS)
    }

    @Test
    fun `speaker gate rejection blocks unauthorized voice during Class B pending`() {
        VoiceDiagnostics.debugEnabled = false
        val fakeEngine = FakeVadEngine(0.94f)
        var now = 1000L
        val vad = LocalVadGate(fakeEngine, clockMs = { now })
        val rejectingGate = object : SpeakerGate {
            override val isEnabled = true
            override val isEnrolled = true
            override fun allow(
                pcm16kSegment: ByteArray,
                rmsDb: Float,
                noiseFloorDb: Float,
                headsetMic: Boolean
            ) = SpeakerDecision(allowed = false, similarity = 0.21f, reason = "other_speaker")
            override fun enrollSample(pcm16kSegment: ByteArray) = true
            override fun clearEnrollment() {}
        }
        val policy = BargeInPolicy(speakerGate = rejectingGate)

        val d0 = vad.processFrame(loudFrame(), isAssistantSpeaking = true)
        assertTrue(policy.evaluateFrameWhileSpeaking(false, loudFrame(), d0, now) is BargeInAction.EnterPendingAndDuck)

        var finalAct: BargeInAction? = null
        repeat(25) {
            now += VoiceConfig.FRAME_DURATION_MS
            val d = vad.processFrame(loudFrame(), isAssistantSpeaking = true)
            val act = policy.evaluateFrameWhileSpeaking(true, loudFrame(), d, now)
            if (act is BargeInAction.RejectPendingAndResume || act is BargeInAction.ConfirmInterrupt) {
                finalAct = act
                return@repeat
            }
        }
        assertTrue(finalAct is BargeInAction.RejectPendingAndResume)
    }

    @Test
    fun `backchannel phrases under 1_2s classify as BACKCHANNEL`() {
        val policy = BargeInPolicy()
        assertEquals(BargeInClass.BACKCHANNEL, policy.classifyTranscriptOverlap("hmm", 350L))
        assertEquals(BargeInClass.BACKCHANNEL, policy.classifyTranscriptOverlap("Haan", 500L))
        assertEquals(BargeInClass.BACKCHANNEL, policy.classifyTranscriptOverlap("theek hai.", 900L))
        assertEquals(BargeInClass.BACKCHANNEL, policy.classifyTranscriptOverlap("accha", 600L))
        assertEquals(BargeInClass.CLASS_C_CONFIRMED, policy.classifyTranscriptOverlap("ruko battery check karo", 900L))
        assertEquals(BargeInClass.CLASS_C_CONFIRMED, policy.classifyTranscriptOverlap("hmm", 1800L))
    }

    @Test
    fun `PendingSpeechTracker retains unspoken remainder after interrupt`() {
        val tracker = PendingSpeechTracker()
        tracker.startNewTurn(isInformationalOrNotification = true)
        tracker.appendModelTextChunk("Aaj mausam 28 degree hai. ")
        tracker.appendModelTextChunk("Shaam ko halki baarish ho sakti hai. ")
        tracker.appendModelTextChunk("Kal subah dhoop niklegi.")
        tracker.recordEnqueuedAudioBytes(48 * 6000) // 6s buffered

        val rem = tracker.captureRemainderOnInterrupt(playedMs = 1500L) // ~25% played
        assertNotNull(rem)
        assertTrue(rem!!.contains("baarish") || rem.contains("dhoop"))
        assertTrue(tracker.hasUnspokenRemainder())

        val consumed = tracker.consumeRemainder()
        assertEquals(rem, consumed)
        assertFalse(tracker.hasUnspokenRemainder())
    }

    @Test
    fun `aedp is 90ms and controller honors ServerInterrupted during pending and USER_SPEAKING`() {
        VoiceDiagnostics.debugEnabled = false
        assertEquals(90L, VoiceConfig.LOUDSPEAKER_AEDP_MS)

        val ws = object : VoiceAudioTransport {
            override fun isSessionReady(): Boolean = true
            override fun isManualActivityControl(): Boolean = false
            override fun sendActivityStart() {}
            override fun sendActivityEnd() {}
            override fun sendAudioChunk(pcm16k: ByteArray) {}
            override fun sendExactDirective(prompt: String, turnComplete: Boolean) {}
        }

        // Server VAD is source of truth: even unconfirmed SPEAKING_BARGE_IN_PENDING honors
        // ServerInterrupted immediately (mic already streamed, audio already heard by server)
        val pendingController = VoiceSessionController()
        pendingController.startSessionForTest(ws, initialState = VoiceState.SPEAKING_BARGE_IN_PENDING)
        pendingController.driveEventForTest(VoiceSessionController.VoiceEvent.ServerInterrupted)
        assertEquals(VoiceState.LISTENING, pendingController.state.value)

        // USER_SPEAKING honors ServerInterrupted cleanly without losing user turn state
        val tracker = PendingSpeechTracker()
        tracker.startNewTurn(isInformationalOrNotification = true)
        tracker.appendModelTextChunk("First part. Second part.")
        tracker.recordEnqueuedAudioBytes(48 * 2000)
        val userController = VoiceSessionController(pendingSpeechTracker = tracker)
        userController.startSessionForTest(ws, initialState = VoiceState.USER_SPEAKING)
        userController.driveEventForTest(VoiceSessionController.VoiceEvent.ServerInterrupted)
        assertEquals(VoiceState.USER_SPEAKING, userController.state.value)
        assertTrue(tracker.hasUnspokenRemainder())
    }
}
