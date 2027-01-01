package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhaseBVoiceAndGuardTest {

    private class FakeVad(var prob: Float = 0.95f) : LocalVadEngine {
        override val name: String = "FakeVad"
        override fun probability(pcm16kFrame: ByteArray, length: Int): Float = prob
    }

    private class FakeTransport : VoiceAudioTransport {
        var activityStarts = 0
        var activityEnds = 0
        val chunks = mutableListOf<ByteArray>()
        override fun isSessionReady(): Boolean = true
        override fun isManualActivityControl(): Boolean = true
        override fun sendActivityStart() { activityStarts++ }
        override fun sendActivityEnd() { activityEnds++ }
        override fun sendAudioChunk(pcm16k: ByteArray) { chunks.add(pcm16k) }
        override fun sendExactDirective(prompt: String, turnComplete: Boolean) {}
    }

    private fun pcmFrame(sampleVal: Short = 5000): ByteArray {
        val out = ByteArray(VoiceConfig.FRAME_BYTES)
        for (i in 0 until VoiceConfig.SAMPLES_PER_FRAME) {
            val s = if (i % 2 == 0) sampleVal.toInt() else (-sampleVal.toInt())
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun pcmDuration(ms: Long, sampleVal: Short = 5000): ByteArray {
        val frameCount = (ms / VoiceConfig.FRAME_DURATION_MS).toInt().coerceAtLeast(1)
        val single = pcmFrame(sampleVal)
        val out = ByteArray(frameCount * single.size)
        for (f in 0 until frameCount) {
            System.arraycopy(single, 0, out, f * single.size, single.size)
        }
        return out
    }

    @Test
    fun `speaker gate verifies 400ms barge-in segments using voiceprint rather than bypassing`() {
        assertEquals(VoiceConfig.MIN_SPEECH_MS_TO_BARGE_IN, VoiceConfig.SPEAKER_MIN_SEGMENT_MS)

        val ownerEmb = floatArrayOf(1f, 0f, 0f)
        val strangerEmb = floatArrayOf(0f, 1f, 0f)
        var returnOwner = false
        val extractor = object : SpeakerEmbeddingExtractor {
            override fun extractEmbedding(pcm16k: ByteArray): FloatArray =
                if (returnOwner) ownerEmb else strangerEmb
        }
        val gate = DefaultSpeakerGate(
            extractor = extractor,
            enabledProvider = { true },
            profileLoader = { ownerEmb }
        )

        val seg400ms = pcmDuration(400L)
        returnOwner = false
        val reject = gate.allow(seg400ms, rmsDb = -20f, noiseFloorDb = -55f, headsetMic = false)
        assertFalse("400ms stranger speech must be rejected by voiceprint", reject.allowed)
        assertEquals("speaker_mismatch", reject.reason)

        returnOwner = true
        val allow = gate.allow(seg400ms, rmsDb = -20f, noiseFloorDb = -55f, headsetMic = false)
        assertTrue(allow.allowed)
        assertEquals("speaker_matched", allow.reason)
    }

    @Test
    fun `pre-stream speaker lock never opens Gemini turn or streams audio for non-owner voice`() {
        VoiceDiagnostics.debugEnabled = false
        val ownerEmb = floatArrayOf(1f, 0f, 0f)
        val strangerEmb = floatArrayOf(0f, 1f, 0f)
        var isOwnerSpeaking = false

        val gate = DefaultSpeakerGate(
            extractor = object : SpeakerEmbeddingExtractor {
                override fun extractEmbedding(pcm16k: ByteArray): FloatArray =
                    if (isOwnerSpeaking) ownerEmb else strangerEmb
            },
            enabledProvider = { true },
            profileLoader = { ownerEmb }
        )
        val vad = FakeVad(0.95f)
        var now = 1000L
        val controller = VoiceSessionController(
            localVadGate = LocalVadGate(vad, clockMs = { now }),
            speakerGate = gate,
            clockMs = { now }
        )
        val ws = FakeTransport()
        controller.startSessionForTest(ws)

        // Stranger speaks for 700ms (35 frames) then pauses for 1000ms to end turn
        isOwnerSpeaking = false
        repeat(35) {
            now += VoiceConfig.FRAME_DURATION_MS
            controller.driveEventForTest(
                VoiceSessionController.VoiceEvent.MicFrameCaptured(pcmFrame(), 0.7f, AudioFrequencyData())
            )
        }
        vad.prob = 0.02f
        repeat(50) {
            now += VoiceConfig.FRAME_DURATION_MS
            controller.driveEventForTest(
                VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0.01f, AudioFrequencyData())
            )
        }

        assertEquals("Non-owner audio must not send activityStart", 0, ws.activityStarts)
        assertEquals("Non-owner audio must not stream any chunks", 0, ws.chunks.size)
        assertEquals("Non-owner audio must not send activityEnd", 0, ws.activityEnds)
        assertEquals(VoiceState.LISTENING, controller.state.value)

        // Owner now speaks for 600ms then stops -> should verify once and flush full turn
        isOwnerSpeaking = true
        vad.prob = 0.95f
        repeat(30) {
            now += VoiceConfig.FRAME_DURATION_MS
            controller.driveEventForTest(
                VoiceSessionController.VoiceEvent.MicFrameCaptured(pcmFrame(), 0.8f, AudioFrequencyData())
            )
        }
        vad.prob = 0.02f
        repeat(50) {
            now += VoiceConfig.FRAME_DURATION_MS
            controller.driveEventForTest(
                VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0.01f, AudioFrequencyData())
            )
        }

        assertEquals("Owner utterance should open exactly 1 activity turn", 1, ws.activityStarts)
        assertTrue("Owner chunks should stream once verified", ws.chunks.isNotEmpty())
        assertEquals("Owner utterance should close activity cleanly", 1, ws.activityEnds)
    }

    @Test
    fun `whatsApp cross-app guard blocks social interactions unless WhatsApp is explicitly named`() {
        assertTrue(
            WhatsAppCrossAppGuard.shouldBlockCrossAppSend(
                foregroundPackage = "com.instagram.android",
                lastUserUtterance = "nice reel comment bhej do",
                openOnly = false,
                draftOnly = false,
                argConfirmed = true
            )
        )
        assertTrue(
            WhatsAppCrossAppGuard.shouldBlockCrossAppSend(
                foregroundPackage = "com.google.android.youtube",
                lastUserUtterance = "bhai ko message kar",
                openOnly = false,
                draftOnly = false,
                argConfirmed = false
            )
        )
        assertFalse(
            WhatsAppCrossAppGuard.shouldBlockCrossAppSend(
                foregroundPackage = "com.instagram.android",
                lastUserUtterance = "WhatsApp par Raj ko hello bhej do",
                openOnly = false,
                draftOnly = false,
                argConfirmed = false
            )
        )
        assertFalse(
            WhatsAppCrossAppGuard.shouldBlockCrossAppSend(
                foregroundPackage = "com.whatsapp",
                lastUserUtterance = "hello bhej",
                openOnly = false,
                draftOnly = false,
                argConfirmed = false
            )
        )
    }
}
