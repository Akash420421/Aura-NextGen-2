package com.example.gemini.data.live

import com.example.gemini.data.prompt.AuraVoicePromptProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.sin
import kotlin.random.Random

class OwnerVoiceAndFilterTest {

    private fun pcmFromSamples(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            out[i * 2] = (s.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun softHarmonicSpeechFrame(amp: Float = 0.0020f, frameIdx: Int = 0): ByteArray {
        val sr = VoiceConfig.MIC_SAMPLE_RATE.toDouble()
        val samples = FloatArray(VoiceConfig.SAMPLES_PER_FRAME) { n ->
            val t = (frameIdx * VoiceConfig.SAMPLES_PER_FRAME + n) / sr
            val s = 0.50 * sin(2.0 * PI * 150.0 * t) +
                0.32 * sin(2.0 * PI * 480.0 * t) +
                0.18 * sin(2.0 * PI * 1150.0 * t)
            (s.toFloat() * amp)
        }
        return pcmFromSamples(samples)
    }

    private fun unvoicedCoughBurstFrame(amp: Float = 0.28f, seed: Int = 11): ByteArray {
        val rng = Random(seed)
        val samples = FloatArray(VoiceConfig.SAMPLES_PER_FRAME) { n ->
            val hiss = sin(2.0 * PI * 5200.0 * n / VoiceConfig.MIC_SAMPLE_RATE).toFloat() * 0.55f
            val white = (rng.nextFloat() * 2f - 1f) * 0.65f
            (hiss + white) * amp
        }
        return pcmFromSamples(samples)
    }

    private fun clippedScreamFrame(): ByteArray {
        val samples = FloatArray(VoiceConfig.SAMPLES_PER_FRAME) { n ->
            val raw = if (n % 6 < 3) 1.0f else -1.0f
            raw
        }
        return pcmFromSamples(samples)
    }

    @Test
    fun `owner x-vector preset thresholds strictly differentiate owner, borderline, and stranger`() {
        val ownerSample1 = OwnerVoiceManager.normalizeVector(FloatArray(128) { if (it == 0) 1f else 0f })
        val ownerSample2 = OwnerVoiceManager.normalizeVector(FloatArray(128) {
            when (it) {
                0 -> 0.96f
                1 -> 0.25f
                else -> 0f
            }
        })
        val centroid = OwnerVoiceManager.averageVectors(listOf(ownerSample1, ownerSample2))!!

        // Near owner distance (~0.10): passes Strict, Balanced, Relaxed
        val probeOwner = OwnerVoiceManager.normalizeVector(FloatArray(128) {
            when (it) {
                0 -> 0.92f
                1 -> 0.35f
                else -> 0f
            }
        })
        val strictOk = OwnerVoiceManager.verifySpeakerVector(probeOwner, listOf(ownerSample1, ownerSample2), centroid, OwnerVoiceManager.STRICT_THRESHOLD)
        assertTrue("True owner should pass strict preset (dist=${strictOk.distance})", strictOk.isMatch)

        // Borderline ~0.65: rejected on Strict (0.55), passes Balanced (0.68)
        // cosSim ~ 0.35 -> cosDist ~ 0.65
        val probeBorderline = OwnerVoiceManager.normalizeVector(FloatArray(128) {
            when (it) {
                0 -> 0.26f
                1 -> 0.36f
                2 -> 0.895f
                else -> 0f
            }
        })
        val strictReject = OwnerVoiceManager.verifySpeakerVector(probeBorderline, listOf(ownerSample1, ownerSample2), centroid, OwnerVoiceManager.STRICT_THRESHOLD)
        val balancedAccept = OwnerVoiceManager.verifySpeakerVector(probeBorderline, listOf(ownerSample1, ownerSample2), centroid, OwnerVoiceManager.DEFAULT_THRESHOLD)
        assertFalse("Borderline shifted sample (dist=${strictReject.distance}) should reject under Strict", strictReject.isMatch)
        assertTrue("Borderline sample (dist=${balancedAccept.distance}) should pass under Balanced", balancedAccept.isMatch)

        // Stranger (~0.98 distance): fails all presets
        val probeStranger = OwnerVoiceManager.normalizeVector(FloatArray(128) { if (it == 9) 1f else 0f })
        assertFalse(OwnerVoiceManager.verifySpeakerVector(probeStranger, listOf(ownerSample1, ownerSample2), centroid, OwnerVoiceManager.RELAXED_THRESHOLD).isMatch)

        assertEquals(OwnerVoiceManager.SensitivityPreset.STRICT, OwnerVoiceManager.SensitivityPreset.fromThreshold(OwnerVoiceManager.STRICT_THRESHOLD))
        assertEquals(OwnerVoiceManager.SensitivityPreset.BALANCED, OwnerVoiceManager.SensitivityPreset.fromThreshold(OwnerVoiceManager.DEFAULT_THRESHOLD))
        assertEquals(OwnerVoiceManager.SensitivityPreset.RELAXED, OwnerVoiceManager.SensitivityPreset.fromThreshold(OwnerVoiceManager.RELAXED_THRESHOLD))
    }

    @Test
    fun `owner sample serialization round-trips multi-sample vectors accurately`() {
        val v1 = OwnerVoiceManager.normalizeVector(FloatArray(16) { (it + 1).toFloat() })
        val v2 = OwnerVoiceManager.normalizeVector(FloatArray(16) { (16 - it).toFloat() })
        val json = OwnerVoiceManager.serializeSamples(listOf(v1, v2))
        val parsed = OwnerVoiceManager.deserializeSamples(json)
        assertEquals(2, parsed.size)
        assertEquals(16, parsed[0].size)
        assertEquals(0f, OwnerVoiceManager.cosineDistance(v1, parsed[0]), 0.001f)
        assertEquals(0f, OwnerVoiceManager.cosineDistance(v2, parsed[1]), 0.001f)
    }

    @Test
    fun `acoustic filter captures very soft speech with gain boost while dropping cough and scream clipping`() {
        val filter = NonSpeechAcousticFilter()

        // ~ -60 dB distant TV/background speech must be rejected below the -49dB near-field floor
        val distantTvFrame = softHarmonicSpeechFrame(amp = 0.0022f, frameIdx = 3)
        val distantTvRes = filter.analyzeFrame(distantTvFrame, softBoostEnabled = true)
        assertEquals(NonSpeechAcousticFilter.FrameVerdict.SILENCE_OR_AMBIENT, distantTvRes.verdict)

        // ~ -44 dB near-field soft close-mic harmonic speech must pass and receive non-clipping soft boost
        val softFrame = softHarmonicSpeechFrame(amp = 0.014f, frameIdx = 3)
        val softRes = filter.analyzeFrame(softFrame, softBoostEnabled = true)
        assertEquals(NonSpeechAcousticFilter.FrameVerdict.SPEECH_CANDIDATE, softRes.verdict)
        assertTrue("Soft speech rmsDb should pass above -49dB floor (was ${softRes.rmsDb})", softRes.rmsDb >= VoiceConfig.SOFT_SPEECH_ABS_FLOOR_DB)
        // Boosted buffer should have higher RMS than raw softFrame
        val rawRms = softRes.rms
        var boostedSumSq = 0.0
        for (i in 0 until softRes.processedPcm.size / 2) {
            val lo = softRes.processedPcm[i * 2].toInt() and 0xFF
            val hi = softRes.processedPcm[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort() / 32768f
            boostedSumSq += s * s
        }
        val boostedRms = sqrt(boostedSumSq / (softRes.processedPcm.size / 2)).toFloat()
        assertTrue("Expected boosted RMS > raw RMS ($boostedRms > $rawRms)", boostedRms > rawRms)

        // Unvoiced cough / high-freq impulse -> COUGH_OR_TRANSIENT
        val coughRes = filter.analyzeFrame(unvoicedCoughBurstFrame(), softBoostEnabled = true)
        assertEquals(NonSpeechAcousticFilter.FrameVerdict.COUGH_OR_TRANSIENT, coughRes.verdict)

        // Extreme clipped scream -> SHOUT_OR_CLIPPING
        val screamRes = filter.analyzeFrame(clippedScreamFrame(), softBoostEnabled = true)
        assertEquals(NonSpeechAcousticFilter.FrameVerdict.SHOUT_OR_CLIPPING, screamRes.verdict)
    }

    @Test
    fun `headset near-field soft speech passes acoustic filter and boosts while phone path still rejects it`() {
        // ~ -60 dBFS raw frame: far below the phone near-field floor (-49 dB), so the phone path
        // must keep rejecting it (protects against TV/background voices).
        val softFrame = softHarmonicSpeechFrame(amp = 0.0022f, frameIdx = 4)
        val phoneRes = NonSpeechAcousticFilter().analyzeFrame(
            softFrame,
            softBoostEnabled = true,
            headsetMic = false
        )
        assertEquals(NonSpeechAcousticFilter.FrameVerdict.SILENCE_OR_AMBIENT, phoneRes.verdict)

        val headsetRes = NonSpeechAcousticFilter().analyzeFrame(
            softFrame,
            softBoostEnabled = true,
            headsetMic = true
        )
        assertEquals(NonSpeechAcousticFilter.FrameVerdict.SPEECH_CANDIDATE, headsetRes.verdict)
        assertTrue(
            "Headset soft frame should be below -55dB raw (was ${headsetRes.rmsDb})",
            headsetRes.rmsDb < -55f
        )
        var boostedSumSq = 0.0
        for (i in 0 until headsetRes.processedPcm.size / 2) {
            val lo = headsetRes.processedPcm[i * 2].toInt() and 0xFF
            val hi = headsetRes.processedPcm[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort() / 32768f
            boostedSumSq += s * s
        }
        val boostedRms = sqrt(boostedSumSq / (headsetRes.processedPcm.size / 2)).toFloat()
        assertTrue(
            "Expected headset soft boost to raise RMS ($boostedRms > ${headsetRes.rms})",
            boostedRms > headsetRes.rms
        )

        // Truly inaudible/electronic-noise level below the headset floor is still rejected
        val tooQuiet = softHarmonicSpeechFrame(amp = 0.0011f, frameIdx = 4)
        val tooQuietRes = NonSpeechAcousticFilter().analyzeFrame(
            tooQuiet,
            softBoostEnabled = true,
            headsetMic = true
        )
        assertEquals(NonSpeechAcousticFilter.FrameVerdict.SILENCE_OR_AMBIENT, tooQuietRes.verdict)
    }

    @Test
    fun `headset mic soft speech passes speaker gate while phone path keeps distance rejection`() {
        val owner = OwnerVoiceManager.normalizeVector(FloatArray(128) { if (it == 0) 1f else 0f })
        val gate = DefaultSpeakerGate(
            extractor = object : SpeakerEmbeddingExtractor {
                override fun extractEmbedding(pcm16k: ByteArray): FloatArray = owner
            },
            enabledProvider = { true },
            profileLoader = { owner },
            samplesLoader = { listOf(owner) },
            thresholdProvider = { OwnerVoiceManager.DEFAULT_THRESHOLD },
            softSpeechBoostProvider = { true },
            strictModeProvider = { true }
        )
        val seg = ByteArray(VoiceConfig.FRAME_BYTES * 20) // 400ms segment

        val headsetDecision = gate.allow(seg, rmsDb = -60f, noiseFloorDb = -64f, headsetMic = true)
        assertTrue(
            "Headset soft speech above its own floor should pass (reason=${headsetDecision.reason})",
            headsetDecision.allowed
        )
        val phoneDecision = gate.allow(seg, rmsDb = -60f, noiseFloorDb = -64f, headsetMic = false)
        assertFalse(
            "Phone path must keep rejecting low-SNR distant voice (reason=${phoneDecision.reason})",
            phoneDecision.allowed
        )
    }

    @Test
    fun `lightweight voiceprint extractor accepts quiet near-field frames below old threshold`() {
        val frames = 20
        val pcm = ByteArray(frames * VoiceConfig.FRAME_BYTES)
        for (f in 0 until frames) {
            val frame = softHarmonicSpeechFrame(amp = 0.004f, frameIdx = f)
            System.arraycopy(frame, 0, pcm, f * VoiceConfig.FRAME_BYTES, frame.size)
        }
        val emb = LightweightVoiceprintExtractor().extractEmbedding(pcm)
        assertNotNull("Quiet near-field speech should still yield a voiceprint", emb)
    }

    @Test
    fun `continuous mode streams soft speech without manual lock, blocks coughs, and enforces 20s owner lease`() {
        VoiceDiagnostics.debugEnabled = false
        val ownerEmb = FloatArray(128) { if (it == 0) 1f else 0f }
        val strangerEmb = FloatArray(128) { if (it == 5) 1f else 0f }
        var currentIsOwner = false

        val voskLikeExtractor = object : SpeakerEmbeddingExtractor {
            override val usesCosineDistanceThreshold: Boolean = true
            override fun extractEmbedding(pcm16k: ByteArray): FloatArray =
                if (currentIsOwner) ownerEmb else strangerEmb
        }

        val gate = DefaultSpeakerGate(
            extractor = voskLikeExtractor,
            enabledProvider = { true },
            profileLoader = { ownerEmb },
            samplesLoader = { listOf(ownerEmb) },
            thresholdProvider = { OwnerVoiceManager.DEFAULT_THRESHOLD },
            softSpeechBoostProvider = { true }
        )

        var now = 10_000L
        val controller = VoiceSessionController(
            speakerGate = gate,
            clockMs = { now },
            softSpeechBoostProvider = { true }
        )

        val ws = object : VoiceAudioTransport {
            var starts = 0
            var ends = 0
            val chunks = mutableListOf<ByteArray>()
            override fun isSessionReady(): Boolean = true
            override fun isManualActivityControl(): Boolean = false
            override fun sendActivityStart() { starts++ }
            override fun sendActivityEnd() { ends++ }
            override fun sendAudioChunk(pcm16k: ByteArray) { chunks.add(pcm16k) }
            override fun sendExactDirective(prompt: String, turnComplete: Boolean) {}
        }
        controller.startSessionForTest(ws)

        // 1. Coughs & screams never stream anything
        repeat(10) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(unvoicedCoughBurstFrame(), 0.7f, AudioFrequencyData()))
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(clippedScreamFrame(), 0.9f, AudioFrequencyData()))
        }
        assertEquals(0, ws.chunks.size)

        // 2. Non-owner near-field speech (~500ms, ~ -43dB) -> rejected after 320ms early check, zero bytes streamed
        currentIsOwner = false
        repeat(25) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(softHarmonicSpeechFrame(amp = 0.016f, frameIdx = idx), 0.3f, AudioFrequencyData()))
        }
        assertEquals("Stranger voice must never stream to Gemini", 0, ws.chunks.size)
        assertTrue(controller.wasLastTurnRejectedBySpeakerGate())

        // Silence gap resets turn cleanly
        repeat(24) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }

        // 3. Near-field soft owner speech (~440ms, amp=0.014 -> ~ -44dB): verifies owner cleanly, flushes audio, NEVER calls manual activityStart/End
        currentIsOwner = true
        repeat(22) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(softHarmonicSpeechFrame(amp = 0.014f, frameIdx = idx), 0.25f, AudioFrequencyData()))
        }
        assertFalse(controller.wasLastTurnRejectedBySpeakerGate())
        assertTrue("Verified soft owner speech should stream frames", ws.chunks.isNotEmpty())
        assertEquals("Continuous server-VAD mode must not call manual activityStart", 0, ws.starts)
        assertEquals("Continuous server-VAD mode must not call manual activityEnd", 0, ws.ends)

        // 4. After silence gap closes utterance (45 frames = 900ms >= 800ms configurable end), non-owner speaking immediately must re-verify and be rejected
        repeat(45) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }
        val chunksBeforeSecondUtterance = ws.chunks.size
        currentIsOwner = false
        repeat(42) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(softHarmonicSpeechFrame(amp = 0.016f, frameIdx = 80 + idx), 0.25f, AudioFrequencyData()))
        }
        assertEquals("Per-utterance verification must reject non-owner on next utterance", chunksBeforeSecondUtterance, ws.chunks.size)
        assertTrue(controller.wasLastTurnRejectedBySpeakerGate())
    }

    @Test
    fun `vosk wake word engine enforces phrase confidence and owner x-vector lock`() {
        val owner = OwnerVoiceManager.normalizeVector(FloatArray(16) { if (it == 0) 1f else 0f })
        val stranger = OwnerVoiceManager.normalizeVector(FloatArray(16) { if (it == 4) 1f else 0f })
        val phrases = VoskWakeWordEngine.buildWakePhraseList("hey aura, hey jarvis")

        // Unknown / noise JSON ignored
        val unk = VoskWakeWordEngine.evaluateHypothesis("""{"text":"[unk]"}""", phrases, true, listOf(owner), owner)
        assertTrue(unk is VoskWakeWordEngine.WakeDecision.Ignored)

        // Low confidence ignored
        val lowConfJson = """{"text":"hey aura","result":[{"word":"hey","conf":0.40},{"word":"aura","conf":0.50}],"spk":[${owner.joinToString(",")}]}"""
        val lowConf = VoskWakeWordEngine.evaluateHypothesis(lowConfJson, phrases, true, listOf(owner), owner)
        assertTrue(lowConf is VoskWakeWordEngine.WakeDecision.Ignored)

        // Stranger saying "hey aura" loudly -> rejected by x-vector lock
        val strangerJson = """{"text":"hey aura","result":[{"word":"hey","conf":0.95},{"word":"aura","conf":0.92}],"spk":[${stranger.joinToString(",")}]}"""
        val strangerRes = VoskWakeWordEngine.evaluateHypothesis(strangerJson, phrases, true, listOf(owner), owner)
        assertTrue(strangerRes is VoskWakeWordEngine.WakeDecision.Ignored)

        // Owner saying "hey aura" -> triggered!
        val ownerJson = """{"text":"hey aura","result":[{"word":"hey","conf":0.95},{"word":"aura","conf":0.93}],"spk":[${owner.joinToString(",")}]}"""
        val ownerRes = VoskWakeWordEngine.evaluateHypothesis(ownerJson, phrases, true, listOf(owner), owner)
        assertTrue(ownerRes is VoskWakeWordEngine.WakeDecision.Triggered)
    }

    @Test
    fun `normalizer and prompt reject cough fillers and enforce non-conversational silence`() {
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("[cough]"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("[throat clearing]"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("<no speech detected>"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("umm"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("uhh"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("hey aura volume kam karo"))
        assertTrue(HindiAsrNormalizer.isAssistantNoiseLeakChunk("<no speech detected>"))
        assertTrue(HindiAsrNormalizer.isAssistantNoiseLeakChunk("silent"))
        assertFalse(HindiAsrNormalizer.isAssistantNoiseLeakChunk("Phone silent kar do"))

        val prompt = AuraVoicePromptProfile.compileRealtimePrompt(enforceMalePersona = true)
        assertNotNull(prompt)
        assertTrue(prompt.contains("coughing"))
        assertTrue(prompt.contains("<!-- SILENT -->"))
        assertTrue(prompt.contains("kar sakta hoon"))
        assertTrue(prompt.contains("MALE PERSONA LOCK"))

        // Internal control tags (<no speech>{pause}, <!-- SILENT -->) must be completely stripped
        assertEquals("", com.example.gemini.data.prompt.ThoughtLeakFilter.sanitizeVoiceTranscript("<no speech>{pause}"))
        assertEquals("", com.example.gemini.data.prompt.ThoughtLeakFilter.sanitizeVoiceTranscript("<!-- SILENT -->"))
        assertEquals(
            "Haan theek hai",
            com.example.gemini.data.prompt.ThoughtLeakFilter.sanitizeVoiceTranscript("<no speech>{pause} Haan <!-- SILENT --> theek hai {pause}")
        )
        assertTrue(com.example.gemini.data.prompt.ThoughtLeakFilter.isPureThoughtLeakChunk("<!-- SILENT -->"))
        assertTrue(com.example.gemini.data.prompt.ThoughtLeakFilter.isPureThoughtLeakChunk("<no speech>{pause}"))
        assertTrue(com.example.gemini.data.prompt.ThoughtLeakFilter.isPureThoughtLeakChunk("silent"))
        assertTrue(com.example.gemini.data.prompt.ThoughtLeakFilter.isPureThoughtLeakChunk("silent, no text"))
        assertEquals("", com.example.gemini.data.prompt.ThoughtLeakFilter.sanitizeVoiceTranscript("No text"))

        // Foreign hallucinations (German/Vietnamese/Portuguese/Spanish) rejected, Hinglish Reel fix applied, valid short speech kept
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("Hallo."))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("hồ"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("Abre Instagram."))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("leer el"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("Não."))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("Hello"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("Next"))
        assertEquals("save this reel", HindiAsrNormalizer.normalize("Cebit this reel"))
    }

    @Test
    fun `realtime prompt enforces male female neutral grammar and injects aboutUser`() {
        val malePrompt = AuraVoicePromptProfile.compileRealtimePrompt(
            personaMode = "male",
            aboutUserInstructions = "Always call me Akash and reply in Hinglish."
        )
        assertTrue(malePrompt.contains("MALE PERSONA LOCK"))
        assertTrue(malePrompt.contains("kar sakta hoon"))
        assertTrue(malePrompt.contains("Always call me Akash and reply in Hinglish."))

        val femalePrompt = AuraVoicePromptProfile.compileRealtimePrompt(
            enforceMalePersona = false,
            personaMode = "female"
        )
        assertTrue(femalePrompt.contains("FEMALE PERSONA LOCK"))
        assertTrue(femalePrompt.contains("kar sakti hoon"))

        val neutralPrompt = AuraVoicePromptProfile.compileRealtimePrompt(
            enforceMalePersona = false,
            personaMode = "neutral"
        )
        assertTrue(neutralPrompt.contains("NEUTRAL PERSONA"))
    }

    @Test
    fun `voice session controller preserves muted state across socket disconnects and recovers from focus loss`() {
        val controller = VoiceSessionController()
        var lastMutedUi = false
        var focusPaused = false
        val ws = object : VoiceAudioTransport {
            override fun isSessionReady(): Boolean = true
            override fun isManualActivityControl(): Boolean = false
            override fun sendActivityStart() {}
            override fun sendActivityEnd() {}
            override fun sendAudioChunk(pcm16k: ByteArray) {}
            override fun sendExactDirective(prompt: String, turnComplete: Boolean) {}
        }
        val callbacks = VoiceUiCallbacks(
            onStateVisualChanged = { _, muted, _ -> lastMutedUi = muted },
            onAmplitudeChanged = {},
            onSpokenSentenceUpdated = {},
            onUserTurnStarted = {},
            onBargeInConfirmed = {},
            onMicPermissionOrHardwareError = {},
            onFocusPausedChanged = { focusPaused = it }
        )
        controller.startSessionForTest(ws, callbacks)
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.SetMuted(true))
        assertTrue(controller.isMuted.value)
        assertTrue(lastMutedUi)

        // Non-fatal socket disconnect while muted must preserve mute state without dropping session
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.SocketDisconnected(isFatal = false))
        assertTrue(controller.isMuted.value)
        assertTrue(lastMutedUi)

        // Unmute + focus loss (e.g. Reels/media) keeps mic unpaused and focus gain keeps it active
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.SetMuted(false))
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.AudioFocusChanged(HeadsetAudioRouter.AudioFocusState.LOST))
        assertFalse(focusPaused)
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.AudioFocusChanged(HeadsetAudioRouter.AudioFocusState.GAINED))
        assertFalse(focusPaused)
    }

    @Test
    fun `voice diagnostics records gate attempts, rejects, p50 p95 distance and reject log format`() {
        val logs = mutableListOf<String>()
        val prevSink = VoiceDiagnostics.logSink
        VoiceDiagnostics.resetSessionCounters()
        VoiceDiagnostics.debugEnabled = true
        VoiceDiagnostics.logSink = { level, tag, msg -> logs.add("$level/$tag:$msg") }
        try {
            val owner = OwnerVoiceManager.normalizeVector(FloatArray(128) { if (it == 0) 1f else 0f })
            val stranger = OwnerVoiceManager.normalizeVector(FloatArray(128) { if (it == 8) 1f else 0f })
            var probeVec = owner

            val gate = DefaultSpeakerGate(
                extractor = object : SpeakerEmbeddingExtractor {
                    override val usesCosineDistanceThreshold: Boolean = true
                    override fun extractEmbedding(pcm16k: ByteArray): FloatArray = probeVec
                },
                enabledProvider = { true },
                profileLoader = { owner },
                samplesLoader = { listOf(owner) },
                thresholdProvider = { OwnerVoiceManager.DEFAULT_THRESHOLD },
                strictModeProvider = { true }
            )
            val seg = ByteArray(VoiceConfig.FRAME_BYTES * 20) { 10 }
            assertTrue(gate.allow(seg, rmsDb = -25f, noiseFloorDb = -55f, headsetMic = false).allowed)
            probeVec = stranger
            assertFalse(gate.allow(seg, rmsDb = -25f, noiseFloorDb = -55f, headsetMic = false).allowed)

            val snap = VoiceDiagnostics.snapshot.value
            assertEquals(2, snap.gateAttempts)
            assertEquals(1, snap.gateRejects)
            assertEquals(1, snap.gateReasonCounts["speaker_matched"])
            assertEquals(1, snap.gateReasonCounts["speaker_mismatch"])
            assertNotNull(snap.ownerDistanceP50)
            assertNotNull(snap.ownerDistanceP95)
            assertTrue(logs.any { it.startsWith("W/VoiceDbg:gate_reject reason=speaker_mismatch dist=") && it.contains(" thr=") })
        } finally {
            VoiceDiagnostics.logSink = prevSink
            VoiceDiagnostics.debugEnabled = false
            VoiceDiagnostics.resetSessionCounters()
        }
    }
}
