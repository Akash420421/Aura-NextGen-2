package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class LocalVadGateTest {

    private fun pcmFromSamples(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            out[i * 2] = (s.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun silenceFrame(): ByteArray = ByteArray(VoiceConfig.FRAME_BYTES)

    private fun steadyFanNoiseFrame(amp: Float = 0.04f, seed: Int = 42): ByteArray {
        val rng = Random(seed)
        val samples = FloatArray(VoiceConfig.SAMPLES_PER_FRAME) { n ->
            val rumble = 0.65f * sin(2.0 * PI * 95.0 * n / VoiceConfig.MIC_SAMPLE_RATE).toFloat()
            val hiss = 0.35f * (rng.nextFloat() * 2f - 1f)
            (rumble + hiss) * amp
        }
        return pcmFromSamples(samples)
    }

    private fun clickImpulseFrame(peakAmp: Float = 0.85f): ByteArray {
        val samples = FloatArray(VoiceConfig.SAMPLES_PER_FRAME)
        samples[10] = peakAmp
        samples[11] = -peakAmp * 0.9f
        samples[12] = peakAmp * 0.7f
        return pcmFromSamples(samples)
    }

    private fun unvoicedCoughBurstFrame(amp: Float = 0.14f, seed: Int = 7): ByteArray {
        val rng = Random(seed)
        val samples = FloatArray(VoiceConfig.SAMPLES_PER_FRAME) { n ->
            val white = rng.nextFloat() * 2f - 1f
            val highHiss = sin(2.0 * PI * 5400.0 * n / VoiceConfig.MIC_SAMPLE_RATE).toFloat() * 0.5f
            (white * 0.7f + highHiss) * amp
        }
        return pcmFromSamples(samples)
    }

    private fun speechFormantFrame(
        frameIdx: Int = 0,
        f0Hz: Double = 145.0,
        amp: Float = 0.25f
    ): ByteArray {
        val sr = VoiceConfig.MIC_SAMPLE_RATE.toDouble()
        val samples = FloatArray(VoiceConfig.SAMPLES_PER_FRAME) { n ->
            val t = (frameIdx * VoiceConfig.SAMPLES_PER_FRAME + n) / sr
            val s = 0.45 * sin(2.0 * PI * f0Hz * t) +
                0.35 * sin(2.0 * PI * 680.0 * t) +
                0.20 * sin(2.0 * PI * 1650.0 * t)
            (s.toFloat() * amp)
        }
        return pcmFromSamples(samples)
    }

    @Test
    fun `silence frames never trigger SpeechStarted`() {
        VoiceDiagnostics.debugEnabled = false
        val gate = LocalVadGate(clockMs = { 1000L })
        val started = mutableListOf<VadGateEvent>()
        repeat(50) {
            val dec = gate.processFrame(silenceFrame(), isAssistantSpeaking = false)
            started.addAll(dec.events.filterIsInstance<VadGateEvent.SpeechStarted>())
        }
        assertTrue(started.isEmpty())
    }

    @Test
    fun `steady fan noise raises floor and never emits SpeechStarted`() {
        VoiceDiagnostics.debugEnabled = false
        val gate = LocalVadGate(clockMs = { 1000L })
        val initialFloor = gate.noiseFloorDb
        val started = mutableListOf<VadGateEvent>()
        repeat(40) { idx ->
            val dec = gate.processFrame(steadyFanNoiseFrame(amp = 0.05f, seed = idx), isAssistantSpeaking = false)
            started.addAll(dec.events.filterIsInstance<VadGateEvent.SpeechStarted>())
        }
        assertTrue(started.isEmpty())
        assertTrue("Expected noise floor to rise above initial", gate.noiseFloorDb > initialFloor)
    }

    @Test
    fun `100ms sharp click is rejected without emitting SpeechStarted`() {
        VoiceDiagnostics.debugEnabled = false
        val gate = LocalVadGate(clockMs = { 1000L })
        val allEvents = mutableListOf<VadGateEvent>()
        repeat(5) { // 100ms
            allEvents.addAll(gate.processFrame(clickImpulseFrame(), isAssistantSpeaking = false).events)
        }
        repeat(10) {
            allEvents.addAll(gate.processFrame(silenceFrame(), isAssistantSpeaking = false).events)
        }
        assertTrue(allEvents.filterIsInstance<VadGateEvent.SpeechStarted>().isEmpty())
    }

    @Test
    fun `300ms unvoiced cough noise burst is rejected`() {
        VoiceDiagnostics.debugEnabled = false
        val gate = LocalVadGate(clockMs = { 1000L })
        val allEvents = mutableListOf<VadGateEvent>()
        repeat(15) { idx -> // 300ms broadband cough-like noise
            allEvents.addAll(
                gate.processFrame(unvoicedCoughBurstFrame(seed = idx), isAssistantSpeaking = false).events
            )
        }
        repeat(10) {
            allEvents.addAll(gate.processFrame(silenceFrame(), isAssistantSpeaking = false).events)
        }
        assertTrue(allEvents.filterIsInstance<VadGateEvent.SpeechStarted>().isEmpty())
    }

    @Test
    fun `1s speech triggers SpeechStarted with 320ms pre-roll and closes after 750ms silence`() {
        VoiceDiagnostics.debugEnabled = false
        var now = 10_000L
        val gate = LocalVadGate(clockMs = { now })

        // Feed 20 ambient pre-roll frames first
        repeat(20) {
            now += VoiceConfig.FRAME_DURATION_MS
            gate.processFrame(silenceFrame(), isAssistantSpeaking = false)
        }

        val events = mutableListOf<VadGateEvent>()
        // Feed 1000ms (50 frames) of speech
        repeat(50) { f ->
            now += VoiceConfig.FRAME_DURATION_MS
            events.addAll(gate.processFrame(speechFormantFrame(frameIdx = f), isAssistantSpeaking = false).events)
        }
        // Feed 780ms (39 frames >= 750ms) of silence hangover
        repeat(39) {
            now += VoiceConfig.FRAME_DURATION_MS
            events.addAll(gate.processFrame(silenceFrame(), isAssistantSpeaking = false).events)
        }

        val starts = events.filterIsInstance<VadGateEvent.SpeechStarted>()
        val ends = events.filterIsInstance<VadGateEvent.SpeechEnded>()
        assertEquals(1, starts.size)
        assertEquals(VoiceConfig.PRE_ROLL_FRAMES, starts.first().preRollFrames.size)
        assertEquals(1, ends.size)
        assertTrue(ends.first().totalSpeechMs >= VoiceConfig.MIN_SPEECH_MS_TO_START_TURN)
        assertTrue(ends.first().capturedPcm.size > VoiceConfig.FRAME_BYTES * 25)
    }

    @Test
    fun `strong noise filter requires longer speech hold than normal`() {
        VoiceDiagnostics.debugEnabled = false
        val normalGate = LocalVadGate(clockMs = { 1000L }).apply {
            noiseFilterStrength = VoiceConfig.NoiseFilterStrength.NORMAL
        }
        val strongGate = LocalVadGate(clockMs = { 1000L }).apply {
            noiseFilterStrength = VoiceConfig.NoiseFilterStrength.STRONG
        }

        // 7 frames = 140ms (>= 120ms NORMAL hold, < 180ms STRONG hold)
        var normalStarted = false
        var strongStarted = false
        repeat(7) { idx ->
            val f = speechFormantFrame(frameIdx = idx)
            if (normalGate.processFrame(f, isAssistantSpeaking = false).events.any { it is VadGateEvent.SpeechStarted }) {
                normalStarted = true
            }
            if (strongGate.processFrame(f, isAssistantSpeaking = false).events.any { it is VadGateEvent.SpeechStarted }) {
                strongStarted = true
            }
        }
        assertTrue(normalStarted)
        assertFalse(strongStarted)
    }

    @Test
    fun `soft speech with brief inter-syllable dip triggers SpeechStarted cleanly`() {
        VoiceDiagnostics.debugEnabled = false
        val gate = LocalVadGate(clockMs = { 1000L }).apply {
            noiseFilterStrength = VoiceConfig.NoiseFilterStrength.NORMAL
            sensitivityLevel = 0.72f
        }
        val started = mutableListOf<VadGateEvent.SpeechStarted>()
        // 3 speech frames -> 1 brief dip -> 4 speech frames (Hello / two-syllable word)
        repeat(3) { idx ->
            started.addAll(gate.processFrame(speechFormantFrame(frameIdx = idx, amp = 0.08f), isAssistantSpeaking = false).events.filterIsInstance<VadGateEvent.SpeechStarted>())
        }
        started.addAll(gate.processFrame(silenceFrame(), isAssistantSpeaking = false).events.filterIsInstance<VadGateEvent.SpeechStarted>())
        repeat(4) { idx ->
            started.addAll(gate.processFrame(speechFormantFrame(frameIdx = 4 + idx, amp = 0.08f), isAssistantSpeaking = false).events.filterIsInstance<VadGateEvent.SpeechStarted>())
        }
        assertEquals(1, started.size)
    }

    @Test
    fun `HindiAsrNormalizer strips nospeech XML tags completely`() {
        assertEquals("", HindiAsrNormalizer.stripSystemNoiseTags("<nospeech></nospeech>"))
        assertEquals("", HindiAsrNormalizer.stripSystemNoiseTags("  <nospeech> [music] </nospeech>  "))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("<nospeech></nospeech>"))
    }
}
