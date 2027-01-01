package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SpeakerGateStrictTest {

    private fun harmonicSpeechFrame(frameIdx: Int = 0, amp: Float = 0.08f): ByteArray {
        val sr = VoiceConfig.MIC_SAMPLE_RATE.toDouble()
        val out = ByteArray(VoiceConfig.FRAME_BYTES)
        for (n in 0 until VoiceConfig.SAMPLES_PER_FRAME) {
            val t = (frameIdx * VoiceConfig.SAMPLES_PER_FRAME + n) / sr
            val s = 0.50 * sin(2.0 * PI * 150.0 * t) +
                0.32 * sin(2.0 * PI * 480.0 * t) +
                0.18 * sin(2.0 * PI * 1150.0 * t)
            val pcm = (s.toFloat() * amp).coerceIn(-1f, 1f) * 32767f
            val v = pcm.toInt().toShort()
            out[n * 2] = (v.toInt() and 0xFF).toByte()
            out[n * 2 + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun pcmDuration(ms: Long): ByteArray {
        val frames = (ms / VoiceConfig.FRAME_DURATION_MS).toInt().coerceAtLeast(1)
        val out = ByteArray(frames * VoiceConfig.FRAME_BYTES)
        for (i in 0 until frames) {
            val frame = harmonicSpeechFrame(i)
            System.arraycopy(frame, 0, out, i * VoiceConfig.FRAME_BYTES, VoiceConfig.FRAME_BYTES)
        }
        return out
    }

    @Test
    fun `strict mode denies null embedding, dim mismatch, and short segments while passing not-enrolled`() {
        val owner128 = OwnerVoiceManager.normalizeVector(FloatArray(128) { if (it == 0) 1f else 0f })

        val nullExtractor = object : SpeakerEmbeddingExtractor {
            override val usesCosineDistanceThreshold: Boolean = true
            override fun extractEmbedding(pcm16k: ByteArray): FloatArray? = null
        }
        val strictNullGate = DefaultSpeakerGate(
            extractor = nullExtractor,
            enabledProvider = { true },
            profileLoader = { owner128 },
            samplesLoader = { listOf(owner128) },
            strictModeProvider = { true }
        )
        val nullDecision = strictNullGate.allow(pcmDuration(400L), rmsDb = -25f, noiseFloorDb = -55f, headsetMic = false)
        assertFalse(nullDecision.allowed)
        assertEquals("embedding_unavailable_deny", nullDecision.reason)

        // Short segment in strict mode denies
        val shortDecision = strictNullGate.allow(pcmDuration(180L), rmsDb = -20f, noiseFloorDb = -55f, headsetMic = false)
        assertFalse(shortDecision.allowed)
        assertEquals("short_segment_deny", shortDecision.reason)

        // Dim mismatch (12-d probe vs 128-d profile) denies in strict mode
        val mismatchExtractor = object : SpeakerEmbeddingExtractor {
            override val usesCosineDistanceThreshold: Boolean = true
            override fun extractEmbedding(pcm16k: ByteArray): FloatArray = FloatArray(12) { 1f }
        }
        val strictMismatchGate = DefaultSpeakerGate(
            extractor = mismatchExtractor,
            enabledProvider = { true },
            profileLoader = { owner128 },
            samplesLoader = { listOf(owner128) },
            strictModeProvider = { true }
        )
        val mismatchDecision = strictMismatchGate.allow(pcmDuration(400L), rmsDb = -25f, noiseFloorDb = -55f, headsetMic = false)
        assertFalse(mismatchDecision.allowed)
        assertEquals("dim_mismatch_deny_needs_reenroll", mismatchDecision.reason)

        // Enabled + not enrolled -> fails closed (requires enrollment before passing utterances/actions)
        val notEnrolledGate = DefaultSpeakerGate(
            extractor = nullExtractor,
            enabledProvider = { true },
            profileLoader = { null },
            samplesLoader = { emptyList() },
            strictModeProvider = { true }
        )
        val notEnrolledDecision = notEnrolledGate.allow(pcmDuration(400L), rmsDb = -25f, noiseFloorDb = -55f, headsetMic = false)
        assertFalse(notEnrolledDecision.allowed)
        assertEquals("not_enrolled_deny", notEnrolledDecision.reason)

        // Strict OFF -> fallback allows speech when embedding is unavailable (prevents Hindi/short-word lockouts)
        val nonStrictGate = DefaultSpeakerGate(
            extractor = nullExtractor,
            enabledProvider = { true },
            profileLoader = { owner128 },
            samplesLoader = { listOf(owner128) },
            strictModeProvider = { false }
        )
        val nonStrictDecision = nonStrictGate.allow(pcmDuration(400L), rmsDb = -25f, noiseFloorDb = -55f, headsetMic = false)
        assertTrue(nonStrictDecision.allowed)
        assertEquals("embedding_unavailable_fallback", nonStrictDecision.reason)

        // Manual-mode verify stage must wait until >= OWNER_EARLY_VERIFY_MS (320ms) so valid owner
        // speech is never prematurely discarded as short_segment_deny.
        assertTrue(VoiceConfig.OWNER_EARLY_VERIFY_MS >= VoiceConfig.SPEAKER_MIN_SEGMENT_MS)
        val ownerMatchingGate = DefaultSpeakerGate(
            extractor = object : SpeakerEmbeddingExtractor {
                override val usesCosineDistanceThreshold: Boolean = true
                override fun extractEmbedding(pcm16k: ByteArray): FloatArray? = owner128
            },
            enabledProvider = { true },
            profileLoader = { owner128 },
            samplesLoader = { listOf(owner128) },
            strictModeProvider = { false }
        )
        assertFalse(ownerMatchingGate.allow(pcmDuration(260L), rmsDb = -25f, noiseFloorDb = -55f, headsetMic = false).allowed)
        assertTrue(ownerMatchingGate.allow(pcmDuration(VoiceConfig.OWNER_EARLY_VERIFY_MS), rmsDb = -25f, noiseFloorDb = -55f, headsetMic = false).allowed)
    }

    @Test
    fun `strict mode uses 2-stage 320ms to 800ms verification window and skips rejected utterance cleanly`() {
        VoiceDiagnostics.debugEnabled = false
        val owner128 = OwnerVoiceManager.normalizeVector(FloatArray(128) { if (it == 0) 1f else 0f })
        val stranger128 = OwnerVoiceManager.normalizeVector(FloatArray(128) { if (it == 7) 1f else 0f })
        var extractResult: FloatArray? = null

        val gate = DefaultSpeakerGate(
            extractor = object : SpeakerEmbeddingExtractor {
                override val usesCosineDistanceThreshold: Boolean = true
                override fun extractEmbedding(pcm16k: ByteArray): FloatArray? = extractResult
            },
            enabledProvider = { true },
            profileLoader = { owner128 },
            samplesLoader = { listOf(owner128) },
            strictModeProvider = { true }
        )

        var now = 10_000L
        val rejectedHints = mutableListOf<String>()
        val controller = VoiceSessionController(
            speakerGate = gate,
            clockMs = { now },
            softSpeechBoostProvider = { true },
            strictOwnerGateProvider = { true }
        )
        val ws = object : VoiceAudioTransport {
            val chunks = mutableListOf<ByteArray>()
            override fun isSessionReady(): Boolean = true
            override fun isManualActivityControl(): Boolean = false
            override fun sendActivityStart() {}
            override fun sendActivityEnd() {}
            override fun sendAudioChunk(pcm16k: ByteArray) { chunks.add(pcm16k) }
            override fun sendExactDirective(prompt: String, turnComplete: Boolean) {}
        }
        val cb = VoiceUiCallbacks(
            onStateVisualChanged = { _, _, _ -> },
            onAmplitudeChanged = {},
            onSpokenSentenceUpdated = {},
            onUserTurnStarted = {},
            onBargeInConfirmed = {},
            onMicPermissionOrHardwareError = {},
            onOwnerVoiceRejected = { rejectedHints.add(it) }
        )
        controller.startSessionForTest(ws, cb)

        // Stage 1 (320ms) has null embedding, Stage 2 (800ms) has stranger -> rejects at 800ms with hint & 0 chunks
        extractResult = null
        repeat(16) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(harmonicSpeechFrame(idx), 0.3f, AudioFrequencyData()))
        }
        assertEquals("Should still be buffering at 320ms without rejecting or streaming", 0, ws.chunks.size)
        assertTrue(rejectedHints.isEmpty())

        extractResult = stranger128
        repeat(24) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(harmonicSpeechFrame(16 + idx), 0.3f, AudioFrequencyData()))
        }
        assertEquals(0, ws.chunks.size)
        assertTrue(controller.wasLastTurnRejectedBySpeakerGate())
        assertEquals(listOf(VoiceSessionController.OWNER_REJECTED_HINT), rejectedHints)

        // Reset via silence, then Stage 1 null -> Stage 2 owner passes at 800ms!
        repeat(22) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }
        extractResult = null
        repeat(16) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(harmonicSpeechFrame(idx), 0.3f, AudioFrequencyData()))
        }
        assertEquals(0, ws.chunks.size)
        extractResult = owner128
        repeat(24) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(harmonicSpeechFrame(16 + idx), 0.3f, AudioFrequencyData()))
        }
        assertTrue("Stage 2 owner match should flush buffered audio to server", ws.chunks.isNotEmpty())
        assertFalse(controller.wasLastTurnRejectedBySpeakerGate())
    }
}