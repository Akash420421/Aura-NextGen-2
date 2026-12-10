package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class OwnerLeaseTest {

    private fun speechFrame(frameIdx: Int = 0, amp: Float = 0.08f): ByteArray {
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

    @Test
    fun `lease expires after 20s and also clears on ModelTurnComplete forcing re-verification`() {
        VoiceDiagnostics.debugEnabled = false
        assertEquals(20_000L, VoiceConfig.OWNER_SESSION_LEASE_MS)

        val owner = OwnerVoiceManager.normalizeVector(FloatArray(128) { if (it == 0) 1f else 0f })
        val stranger = OwnerVoiceManager.normalizeVector(FloatArray(128) { if (it == 6) 1f else 0f })
        var extractCalls = 0
        var activeSpeaker = owner

        val gate = DefaultSpeakerGate(
            extractor = object : SpeakerEmbeddingExtractor {
                override val usesCosineDistanceThreshold: Boolean = true
                override fun extractEmbedding(pcm16k: ByteArray): FloatArray {
                    extractCalls++
                    return activeSpeaker
                }
            },
            enabledProvider = { true },
            profileLoader = { owner },
            samplesLoader = { listOf(owner) },
            strictModeProvider = { false }
        )

        var now = 5_000L
        val controller = VoiceSessionController(
            speakerGate = gate,
            clockMs = { now },
            softSpeechBoostProvider = { true },
            strictOwnerGateProvider = { false }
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
        controller.startSessionForTest(ws)

        // 1. First owner utterance verifies once and streams
        repeat(20) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(speechFrame(idx), 0.5f, AudioFrequencyData()))
        }
        assertEquals(1, extractCalls)
        assertTrue(ws.chunks.isNotEmpty())

        // Silence gap > 920ms resets utterance
        repeat(50) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }

        // 2. Advance past 20s lease -> stranger speaking MUST trigger re-verification and get rejected
        now += 21_000L
        activeSpeaker = stranger
        val chunksBeforeExpiredStranger = ws.chunks.size
        repeat(20) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(speechFrame(idx), 0.5f, AudioFrequencyData()))
        }
        assertEquals("Re-verification must run once 20s lease expires", 2, extractCalls)
        assertEquals("Stranger after 20s must stream 0 bytes", chunksBeforeExpiredStranger, ws.chunks.size)
        assertTrue(controller.wasLastTurnRejectedBySpeakerGate())

        // Silence reset, then owner verifies again and completes assistant turn
        repeat(25) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }
        activeSpeaker = owner
        repeat(20) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(speechFrame(idx), 0.5f, AudioFrequencyData()))
        }
        assertEquals(3, extractCalls)

        // 3. Complete turn clears lease immediately even 1s later -> stranger must be rejected
        repeat(50) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.ModelTurnComplete)
        now += 1_000L
        activeSpeaker = stranger
        val chunksAfterTurnComplete = ws.chunks.size
        repeat(20) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(speechFrame(idx), 0.5f, AudioFrequencyData()))
        }
        assertEquals("Turn complete must invalidate lease and re-verify on next turn", 4, extractCalls)
        assertEquals(chunksAfterTurnComplete, ws.chunks.size)
    }
}