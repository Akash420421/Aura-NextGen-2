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
    fun `headset mic accepts boosted very soft speech without polluting phone noise floor`() {
        VoiceDiagnostics.debugEnabled = false
        val gate = LocalVadGate(clockMs = { 1000L })
        val filter = NonSpeechAcousticFilter()
        val phoneFloorBefore = gate.noiseFloorDb
        val started = mutableListOf<VadGateEvent.SpeechStarted>()

        // ~ -62 dBFS raw near-field speech (below phone floor -49 dB, above headset floor -64 dB)
        repeat(18) { idx ->
            val raw = speechFormantFrame(frameIdx = idx, amp = 0.0018f)
            val phoneAcoustic = NonSpeechAcousticFilter().analyzeFrame(
                raw,
                softBoostEnabled = true,
                headsetMic = false
            )
            assertEquals(
                NonSpeechAcousticFilter.FrameVerdict.SILENCE_OR_AMBIENT,
                phoneAcoustic.verdict
            )
            val acoustic = filter.analyzeFrame(raw, softBoostEnabled = true, headsetMic = true)
            assertEquals(
                NonSpeechAcousticFilter.FrameVerdict.SPEECH_CANDIDATE,
                acoustic.verdict
            )
            val dec = gate.processFrame(
                acoustic.processedPcm,
                isAssistantSpeaking = false,
                headsetMic = true
            )
            started.addAll(dec.events.filterIsInstance<VadGateEvent.SpeechStarted>())
        }
        assertTrue("Headset soft speech should trigger SpeechStarted", started.isNotEmpty())
        assertEquals(
            "Headset frames must not pollute phone noise floor",
            phoneFloorBefore,
            gate.noiseFloorDb,
            0.001f
        )
        assertTrue(
            "Headset noise floor should stay near-field aware",
            gate.effectiveNoiseFloorDb(headsetMic = true) < -60f
        )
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
    fun `1s speech triggers SpeechStarted with 300ms pre-roll and closes after 800ms silence`() {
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
        // Feed 900ms (45 frames >= 800ms configurable silence end) of silence hangover
        repeat(45) {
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

        // 8 frames = 160ms (>= 140ms NORMAL hold, < 200ms STRONG hold)
        var normalStarted = false
        var strongStarted = false
        repeat(8) { idx ->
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
        // 4 speech frames -> 1 brief dip -> 4 speech frames (160ms >= 140ms MIN_SPEECH_MS_TO_START_TURN)
        repeat(4) { idx ->
            started.addAll(gate.processFrame(speechFormantFrame(frameIdx = idx, amp = 0.08f), isAssistantSpeaking = false).events.filterIsInstance<VadGateEvent.SpeechStarted>())
        }
        started.addAll(gate.processFrame(silenceFrame(), isAssistantSpeaking = false).events.filterIsInstance<VadGateEvent.SpeechStarted>())
        repeat(4) { idx ->
            started.addAll(gate.processFrame(speechFormantFrame(frameIdx = 5 + idx, amp = 0.08f), isAssistantSpeaking = false).events.filterIsInstance<VadGateEvent.SpeechStarted>())
        }
        assertEquals(1, started.size)
    }

    @Test
    fun `background noise misclassified as speech cannot freeze floor or hold turn open`() {
        VoiceDiagnostics.debugEnabled = false
        var fixedProb = 0.82f // DSP VAD mistakenly confident on steady room noise
        val fakeEngine = object : LocalVadEngine {
            override val name: String = "FixedProbAmbientVad"
            override fun probability(pcm16kFrame: ByteArray, length: Int): Float = fixedProb
        }
        val gate = LocalVadGate(fakeEngine, clockMs = { 1000L })
        val initialFloor = gate.noiseFloorDb

        // Ambient noise frames are above the initial floor and get called "speech".
        var lastDecision: VadFrameDecision? = null
        repeat(100) { idx ->
            lastDecision = gate.processFrame(steadyFanNoiseFrame(amp = 0.04f, seed = idx), isAssistantSpeaking = false)
        }
        assertTrue("Expected misclassified ambient noise to still raise floor", gate.noiseFloorDb > initialFloor + 6f)
        assertFalse("Any transient ambient turn should already have closed", lastDecision?.inActiveSpeechTurn == true)

        // Now a genuine voiced utterance opens a turn.
        fixedProb = 0.97f
        val events = mutableListOf<VadGateEvent>()
        repeat(20) { idx ->
            events.addAll(gate.processFrame(speechFormantFrame(frameIdx = idx), isAssistantSpeaking = false).events)
        }
        assertTrue(events.any { it is VadGateEvent.SpeechStarted })

        // Room noise returns (still misclassified by probability, but now above the adapted floor).
        fixedProb = 0.82f
        repeat(60) { idx ->
            events.addAll(gate.processFrame(steadyFanNoiseFrame(amp = 0.04f, seed = 100 + idx), isAssistantSpeaking = false).events)
        }
        assertTrue(
            "Expected turn to close after ~800ms of ambient noise once noise floor adapted",
            events.any { it is VadGateEvent.SpeechEnded }
        )
    }

    @Test
    fun `confident continuous speech does not self-close from floor adaptation`() {
        VoiceDiagnostics.debugEnabled = false
        val fakeEngine = object : LocalVadEngine {
            override val name: String = "FixedProbSpeechVad"
            override fun probability(pcm16kFrame: ByteArray, length: Int): Float = 0.97f
        }
        val gate = LocalVadGate(fakeEngine, clockMs = { 1000L })
        val events = mutableListOf<VadGateEvent>()
        repeat(150) { idx -> // 3s continuous confident speech
            events.addAll(gate.processFrame(speechFormantFrame(frameIdx = idx), isAssistantSpeaking = false).events)
        }
        assertTrue(events.any { it is VadGateEvent.SpeechStarted })
        assertTrue("Confident speech must not be cut off while speaking", events.none { it is VadGateEvent.SpeechEnded })
    }

    @Test
    fun `confident speech only nudges noise floor very slowly`() {
        VoiceDiagnostics.debugEnabled = false
        val fakeEngine = object : LocalVadEngine {
            override val name: String = "FixedProbSpeechVad"
            override fun probability(pcm16kFrame: ByteArray, length: Int): Float = 0.97f
        }
        val gate = LocalVadGate(fakeEngine, clockMs = { 1000L })
        val initialFloor = gate.noiseFloorDb
        repeat(50) { idx ->
            gate.processFrame(speechFormantFrame(frameIdx = idx), isAssistantSpeaking = false)
        }
        assertTrue("Confident speech must not drag floor up aggressively", gate.noiseFloorDb < initialFloor + 2f)
    }

    @Test
    fun `persistent confident noise is force-closed at max active turn duration`() {
        VoiceDiagnostics.debugEnabled = false
        val fakeEngine = object : LocalVadEngine {
            override val name: String = "FixedProbAmbientVad"
            override fun probability(pcm16kFrame: ByteArray, length: Int): Float = 0.97f
        }
        val gate = LocalVadGate(fakeEngine, clockMs = { 1000L })
        val events = mutableListOf<VadGateEvent>()
        var lastDecision: VadFrameDecision? = null
        val onsetFrames = ((VoiceConfig.MIN_SPEECH_MS_TO_START_TURN + VoiceConfig.FRAME_DURATION_MS - 1) / VoiceConfig.FRAME_DURATION_MS).toInt()
        val framesToReachMaxTurn = (VoiceConfig.MAX_ACTIVE_TURN_DURATION_MS / VoiceConfig.FRAME_DURATION_MS).toInt() + onsetFrames
        repeat(framesToReachMaxTurn) { idx ->
            lastDecision = gate.processFrame(steadyFanNoiseFrame(amp = 0.04f, seed = idx), isAssistantSpeaking = false)
            events.addAll(lastDecision!!.events)
        }
        assertTrue(events.any { it is VadGateEvent.SpeechStarted })
        assertTrue(
            "Persistent misclassified noise must emit SpeechEnded at max turn duration",
            events.any { it is VadGateEvent.SpeechEnded }
        )
        assertFalse("Turn should already be closed on the max-duration frame", lastDecision?.inActiveSpeechTurn == true)
    }

    @Test
    fun `quiet speech around -40 to -30 dBFS opens and closes turn cleanly even with raised noise floor`() {
        VoiceDiagnostics.debugEnabled = false
        var now = 20_000L
        val gate = LocalVadGate(clockMs = { now })

        // Raise ambient floor using steady loud fan noise (~ -34 dBFS)
        repeat(60) { idx ->
            now += VoiceConfig.FRAME_DURATION_MS
            gate.processFrame(steadyFanNoiseFrame(amp = 0.04f, seed = idx), isAssistantSpeaking = false)
        }
        val raisedFloor = gate.noiseFloorDb
        assertTrue("Expected raised floor > -45 dB, was $raisedFloor", raisedFloor > -45f)

        // Quiet speech at ~ -39 dBFS (amp = 0.025f) must still open a turn and not raise the floor
        val events = mutableListOf<VadGateEvent>()
        repeat(20) { idx ->
            now += VoiceConfig.FRAME_DURATION_MS
            events.addAll(
                gate.processFrame(
                    speechFormantFrame(frameIdx = idx, amp = 0.025f),
                    isAssistantSpeaking = false
                ).events
            )
        }
        val floorAfterSpeech = gate.noiseFloorDb
        assertTrue("Quiet speech ~ -39 dBFS should open turn despite raised floor ($raisedFloor dB)", events.any { it is VadGateEvent.SpeechStarted })
        assertTrue("Genuine speech must not raise noise floor (before=$raisedFloor after=$floorAfterSpeech)", floorAfterSpeech <= raisedFloor + 0.01f)

        // Trailing silence closes turn cleanly and includes pre-roll + onset + speech
        repeat(45) {
            now += VoiceConfig.FRAME_DURATION_MS
            events.addAll(gate.processFrame(silenceFrame(), isAssistantSpeaking = false).events)
        }
        val ended = events.filterIsInstance<VadGateEvent.SpeechEnded>().singleOrNull()
        assertTrue("Expected SpeechEnded after silence tail", ended != null)
        assertTrue("Captured PCM must include pre-roll + speech", ended!!.capturedPcm.size > VoiceConfig.FRAME_BYTES * VoiceConfig.PRE_ROLL_FRAMES)
    }

    @Test
    fun `HindiAsrNormalizer strips nospeech XML tags completely`() {
        assertEquals("", HindiAsrNormalizer.stripSystemNoiseTags("<nospeech></nospeech>"))
        assertEquals("", HindiAsrNormalizer.stripSystemNoiseTags("  <nospeech> [music] </nospeech>  "))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("<nospeech></nospeech>"))
    }
}
