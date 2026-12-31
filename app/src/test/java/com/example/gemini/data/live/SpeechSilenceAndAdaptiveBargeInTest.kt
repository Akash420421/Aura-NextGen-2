package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SpeechSilenceAndAdaptiveBargeInTest {

    private class FakeVadEngine(var fixedProb: Float = 0.95f) : LocalVadEngine {
        override val name: String = "FakeVad"
        override fun probability(pcm16kFrame: ByteArray, length: Int): Float = fixedProb
    }

    private fun vocalPcmFrame(amp: Float = 0.25f, freqHz: Double = 220.0): ByteArray {
        val out = ByteArray(VoiceConfig.FRAME_BYTES)
        for (i in 0 until VoiceConfig.SAMPLES_PER_FRAME) {
            val s = (sin(2.0 * PI * freqHz * i / VoiceConfig.MIC_SAMPLE_RATE) * amp * 32767.0)
                .toInt().coerceIn(-32767, 32767).toShort()
            out[i * 2] = (s.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun `SpeechSilence matches Hindi Devanagari and English stop phrases without false positives`() {
        assertTrue(SpeechSilence.matches("chup ho jao"))
        assertTrue(SpeechSilence.matches("bolna band karo"))
        assertTrue(SpeechSilence.matches("stop speaking"))
        assertTrue(SpeechSilence.matches("Hey Aura, stop talking!"))
        assertTrue(SpeechSilence.matches("chup ho ja"))
        assertTrue(SpeechSilence.matches("बोलना बंद करो"))
        assertTrue(SpeechSilence.matches("रुको"))
        assertTrue(SpeechSilence.matches("quiet"))
        assertTrue(SpeechSilence.matches("shhh"))
        assertTrue(SpeechSilence.matches("bas karo"))

        assertFalse(SpeechSilence.matches("stop mat karo"))
        assertFalse(SpeechSilence.matches("gaana band karo"))
        assertFalse(SpeechSilence.matches("ruko battery check karo"))
        assertFalse(SpeechSilence.matches("a".repeat(120)))
        assertFalse(SpeechSilence.matches("   "))
    }

    @Test
    fun `SpeechEvidence accepts 4 of 5 voiced frames normally and requires 10 consecutive on launch guard`() {
        val normal = SpeechEvidence()
        assertFalse(normal.accept(true, protectedLaunch = false))
        assertFalse(normal.accept(true, protectedLaunch = false))
        assertFalse(normal.accept(false, protectedLaunch = false)) // 1 quiet consonant dip allowed
        assertFalse(normal.accept(true, protectedLaunch = false))
        assertTrue(normal.accept(true, protectedLaunch = false)) // 4 of last 5 voiced

        val guarded = SpeechEvidence()
        repeat(9) {
            assertFalse(guarded.accept(true, protectedLaunch = true))
        }
        assertTrue(guarded.accept(true, protectedLaunch = true))
    }

    @Test
    fun `LiveReplyGate discards stale server output until expiry or reset`() {
        val gate = LiveReplyGate()
        assertTrue(gate.acceptOutput(1000L))
        gate.interrupt(1000L)
        assertTrue(gate.discard(1500L))
        assertFalse(gate.acceptOutput(2799L))
        assertFalse(gate.discard(2800L))
        assertTrue(gate.acceptOutput(2800L))

        gate.interrupt(3000L)
        assertTrue(gate.discard(3100L))
        gate.reset()
        assertFalse(gate.discard(3100L))
        assertTrue(gate.acceptOutput(3100L))
    }

    @Test
    fun `LaunchAudioGuard suppresses startup echoes and clears on confirmed speech`() {
        val guard = LaunchAudioGuard()
        guard.arm(1000L)
        assertTrue(guard.suppress(1500L))
        assertFalse(guard.suppress(3200L))

        guard.confirmSpeech(1600L)
        assertFalse(guard.suppress(1600L))
        assertFalse(guard.suppress(2049L))
        assertTrue(guard.suppress(2050L)) // back inside remaining launch window after 450ms

        guard.reset()
        assertFalse(guard.suppress(2100L))
    }

    @Test
    fun `AdaptiveBargeIn rejects echo and out-of-band ZCR while passing loud vocal speech`() {
        // Speaker loud (4000), echo ratio 0.18, margin 2.05 -> threshold ~1476
        assertFalse(
            AdaptiveBargeIn.detectAdaptiveBargeIn(
                micRms = 1100.0,
                micZcr = 0.08f,
                speakerRms = 4000.0,
                echoCouplingRatio = 0.18,
                externalHeadsetActive = false
            )
        )
        // Real human louder than adaptive threshold and in vocal ZCR band
        assertTrue(
            AdaptiveBargeIn.detectAdaptiveBargeIn(
                micRms = 2400.0,
                micZcr = 0.08f,
                speakerRms = 4000.0,
                echoCouplingRatio = 0.18,
                externalHeadsetActive = false
            )
        )
        // High-frequency hiss/click outside vocal ZCR 0.015..0.44
        assertFalse(
            AdaptiveBargeIn.detectAdaptiveBargeIn(
                micRms = 5000.0,
                micZcr = 0.60f,
                speakerRms = 1000.0,
                echoCouplingRatio = 0.18,
                externalHeadsetActive = false
            )
        )
        // PCM16 helper returns sensible RMS and vocal ZCR for 220Hz tone
        val (rms, zcr) = AdaptiveBargeIn.computePcm16RmsAndZcr(vocalPcmFrame(amp = 0.2f, freqHz = 220.0))
        assertTrue("Expected RMS > 3000, got $rms", rms > 3000.0)
        assertTrue("Expected vocal ZCR in 0.015..0.44, got $zcr", zcr in 0.015f..0.44f)
    }

    @Test
    fun `BargeInPolicy learns loudspeaker echo and confirms adaptive human speech with 1 brief dip`() {
        VoiceDiagnostics.debugEnabled = false
        val vad = LocalVadGate(FakeVadEngine(0.94f), clockMs = { 1000L })
        val policy = BargeInPolicy()
        val startRatio = policy.currentEchoCouplingRatio()
        val frame = vocalPcmFrame(amp = 0.25f)

        // Pure loudspeaker echo below threshold must stay ignored and adapt echo ratio
        val echoFrame = AdaptiveEchoFrame(
            micRms = 500.0,
            micZcr = 0.08f,
            speakerRms = 4000.0,
            externalHeadset = false,
            protectedLaunch = false
        )
        repeat(6) {
            val dec = vad.processFrame(frame, isAssistantSpeaking = true)
            assertTrue(policy.evaluateFrameWhileSpeaking(false, frame, dec, 1000L + it * 20L, echoFrame) is BargeInAction.Ignore)
        }
        assertTrue(policy.currentEchoCouplingRatio() < startRatio)

        // Now strong human speech enters pending after 4 voiced frames
        val speechEcho = AdaptiveEchoFrame(
            micRms = 3200.0,
            micZcr = 0.09f,
            speakerRms = 3000.0,
            externalHeadset = false,
            protectedLaunch = false
        )
        var now = 2000L
        var enteredPending = false
        repeat(5) {
            now += 20L
            val dec = vad.processFrame(frame, isAssistantSpeaking = true)
            if (policy.evaluateFrameWhileSpeaking(false, frame, dec, now, speechEcho) is BargeInAction.EnterPendingAndDuck) {
                enteredPending = true
                return@repeat
            }
        }
        assertTrue(enteredPending)

        // Include 1 brief consonant dip inside pending; should still confirm at adaptive threshold (220ms)
        var confirmed: BargeInAction.ConfirmInterrupt? = null
        val dipEcho = speechEcho.copy(micRms = 200.0)
        repeat(9) { idx ->
            now += 20L
            val dec = vad.processFrame(frame, isAssistantSpeaking = true)
            val act = policy.evaluateFrameWhileSpeaking(true, frame, dec, now, if (idx == 0) dipEcho else speechEcho)
            if (act is BargeInAction.ConfirmInterrupt) {
                confirmed = act
                return@repeat
            }
        }
        assertTrue(confirmed != null)
    }

    @Test
    fun `legacyVoiceCallEnabled defaults to true so Live Calling Mode works out of the box`() {
        assertTrue(com.example.gemini.data.jarvis.JarvisPreferences.legacyVoiceCallEnabled.default)
    }

    @Test
    fun `HindiAsrNormalizer detects bare no speech and audio leak chunks`() {
        assertTrue(HindiAsrNormalizer.isAssistantNoiseLeakChunk("No speech."))
        assertTrue(HindiAsrNormalizer.isAssistantNoiseLeakChunk("no speech"))
        assertTrue(HindiAsrNormalizer.isAssistantNoiseLeakChunk("nospeech"))
        assertTrue(HindiAsrNormalizer.isAssistantNoiseLeakChunk("No audio."))
        assertTrue(HindiAsrNormalizer.isAssistantNoiseLeakChunk("blank audio"))
        assertTrue(HindiAsrNormalizer.isAssistantNoiseLeakChunk("Speech not detected"))
        assertTrue(HindiAsrNormalizer.isAssistantNoiseLeakChunk("nothing to say"))
        assertFalse(HindiAsrNormalizer.isAssistantNoiseLeakChunk("Ji Akash, main sun raha hoon."))
        assertFalse(HindiAsrNormalizer.isAssistantNoiseLeakChunk("YouTube khol diya hai."))
    }

    @Test
    fun `isPaymentOrBankingPackage flags UPI and banking apps without touching normal apps`() {
        assertTrue(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.google.android.apps.nbu.paisa.user"))
        assertTrue(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.phonepe.app"))
        assertTrue(AuraLiveVoiceManager.isPaymentOrBankingPackage("net.one97.paytm"))
        assertTrue(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.snapwork.hdfc"))
        assertFalse(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.whatsapp"))
        assertFalse(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.google.android.youtube"))
        assertFalse(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.android.chrome"))
    }

    @Test
    fun `DeterministicVoiceCommand maps Live Calling Mode phrase cleanly`() {
        assertEquals(
            VoiceCommandAction.ENABLE_SMART_ADVANCED_MODE,
            DeterministicVoiceCommand.classify("switch to live calling mode")
        )
        assertEquals(
            VoiceCommandAction.ENABLE_SMART_ADVANCED_MODE,
            DeterministicVoiceCommand.classify("live calling mode")
        )
        assertEquals(
            VoiceCommandAction.ENABLE_ADVANCED_MODE,
            DeterministicVoiceCommand.classify("switch to advanced voice mode")
        )
    }

    @Test
    fun `VoiceSessionController LocalStopSpeaking flushes playback and ignores stale audio`() {
        VoiceDiagnostics.debugEnabled = false
        var now = 5000L
        val ws = object : VoiceAudioTransport {
            override fun isSessionReady(): Boolean = true
            override fun isManualActivityControl(): Boolean = false
            override fun sendActivityStart() {}
            override fun sendActivityEnd() {}
            override fun sendAudioChunk(pcm16k: ByteArray) {}
            override fun sendExactDirective(prompt: String, turnComplete: Boolean) {}
        }
        val controller = VoiceSessionController(clockMs = { now })
        controller.startSessionForTest(ws, initialState = VoiceState.SPEAKING)
        assertTrue(controller.isAssistantSpeakingOrPlaying())

        controller.driveEventForTest(VoiceSessionController.VoiceEvent.LocalStopSpeaking("speech_silence"))
        assertEquals(VoiceState.LISTENING, controller.state.value)
        assertTrue(controller.isLiveReplyDiscardingForTest(now + 200L))
        assertFalse(controller.isLiveReplyDiscardingForTest(now + VoiceConfig.LIVE_REPLY_DISCARD_MS))

        // During armed launch guard, spurious ServerInterrupted is ignored
        val guarded = VoiceSessionController(clockMs = { now })
        guarded.startSessionForTest(ws, initialState = VoiceState.SPEAKING)
        guarded.armLaunchAudioGuardForTest(now)
        guarded.driveEventForTest(VoiceSessionController.VoiceEvent.ServerInterrupted)
        assertEquals(VoiceState.SPEAKING, guarded.state.value)
    }
}
