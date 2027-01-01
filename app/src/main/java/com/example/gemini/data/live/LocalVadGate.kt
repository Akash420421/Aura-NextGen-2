package com.example.gemini.data.live

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pluggable local Voice Activity Detection engine interface.
 * Can be backed by the zero-dependency DSP WebRtcStyleVadEngine or a neural Silero ONNX engine.
 */
interface LocalVadEngine {
    val name: String
    fun probability(pcm16kFrame: ByteArray, length: Int = pcm16kFrame.size): Float
    fun reset() {}
}

/**
 * Pure-Kotlin WebRTC-style 8-band spectral + harmonic pitch + ZCR + crest-factor VAD
 * operating on 20 ms 16 kHz mono PCM16 frames without external native dependencies.
 */
class WebRtcStyleVadEngine : LocalVadEngine {
    override val name: String = "WebRtcStyleDspVad"

    companion object {
        private const val SAMPLE_RATE = VoiceConfig.MIC_SAMPLE_RATE
        private const val EXPECTED_SAMPLES = VoiceConfig.SAMPLES_PER_FRAME
        private val GOERTZEL_FREQS = floatArrayOf(
            100f,  // fan / mains / low rumble
            350f,  // fundamental / F1 lower
            650f,  // F1 vowel core
            1100f, // F1/F2 bridge
            1800f, // F2 formant
            2700f, // F3 presence
            4800f, // fricative / hiss
            6500f  // clicks / sharp transient hiss
        )
        private val GOERTZEL_COEFFS = FloatArray(GOERTZEL_FREQS.size) { idx ->
            val omega = (2.0 * PI * GOERTZEL_FREQS[idx]) / SAMPLE_RATE.toDouble()
            (2.0 * cos(omega)).toFloat()
        }
        private val HANN_WINDOW = FloatArray(EXPECTED_SAMPLES) { i ->
            (0.54 - 0.46 * cos((2.0 * PI * i) / (EXPECTED_SAMPLES - 1))).toFloat()
        }
    }

    private val scratchSamples = FloatArray(EXPECTED_SAMPLES)

    override fun probability(pcm16kFrame: ByteArray, length: Int): Float {
        val usableLen = min(length, pcm16kFrame.size)
        val sampleCount = min(usableLen / 2, EXPECTED_SAMPLES)
        if (sampleCount < 32) return 0f

        var mean = 0.0
        var i = 0
        var idx = 0
        while (idx < sampleCount && i + 1 < usableLen) {
            val lo = pcm16kFrame[i].toInt() and 0xFF
            val hi = pcm16kFrame[i + 1].toInt()
            val v = ((hi shl 8) or lo).toFloat()
            scratchSamples[idx] = v
            mean += v
            idx++
            i += 2
        }
        val dc = (mean / sampleCount).toFloat()

        var sumSq = 0.0
        var peakAbs = 0f
        var zeroCrossings = 0
        var prev = 0f
        for (n in 0 until sampleCount) {
            val centered = scratchSamples[n] - dc
            scratchSamples[n] = centered
            val a = abs(centered)
            if (a > peakAbs) peakAbs = a
            sumSq += centered * centered
            if (n > 0 && ((centered >= 0f && prev < 0f) || (centered < 0f && prev >= 0f))) {
                zeroCrossings++
            }
            prev = centered
        }

        val rms = sqrt(sumSq / sampleCount).toFloat()
        val rmsNorm = rms / 32768f
        // Below ~ -70 dBFS is true digital/electronic silence. Earbud/Bluetooth near-field speech
        // can sit around -63 dBFS, so keep spectral/pitch analysis alive down to that level.
        if (rmsNorm < 0.0003f) return 0.01f

        val crestFactor = peakAbs / max(rms, 1f)
        val zcr = zeroCrossings.toFloat() / max(sampleCount - 1, 1)

        // Subband Goertzel energies across speech formants vs low rumble & high-freq clicks
        val bandPowers = FloatArray(GOERTZEL_FREQS.size)
        var totalPower = 1e-6f
        for (b in GOERTZEL_COEFFS.indices) {
            val coeff = GOERTZEL_COEFFS[b]
            var s1 = 0f
            var s2 = 0f
            for (n in 0 until sampleCount) {
                val w = if (sampleCount == EXPECTED_SAMPLES) HANN_WINDOW[n] else 1f
                val x = (scratchSamples[n] * w) / 32768f
                val s0 = x + coeff * s1 - s2
                s2 = s1
                s1 = s0
            }
            val p = max(0f, s1 * s1 + s2 * s2 - coeff * s1 * s2)
            bandPowers[b] = p
            totalPower += p
        }

        val rumbleRatio = bandPowers[0] / totalPower
        val speechPower = bandPowers[1] + bandPowers[2] + bandPowers[3] + bandPowers[4] + bandPowers[5]
        val speechRatio = speechPower / totalPower
        val highRatio = (bandPowers[6] + bandPowers[7]) / totalPower

        // Spectral flatness across the 5 speech bands (0 = strong formants, 1 = flat fan/white noise)
        var logSum = 0.0
        var arithSum = 0.0
        for (b in 1..5) {
            val valSafe = max(bandPowers[b], 1e-7f).toDouble()
            logSum += ln(valSafe)
            arithSum += valSafe
        }
        val geomMean = kotlin.math.exp(logSum / 5.0)
        val arithMean = arithSum / 5.0
        val speechFlatness = (geomMean / max(arithMean, 1e-9)).toFloat().coerceIn(0f, 1f)

        // Normalized autocorrelation pitch score across F0 = 80 Hz .. 400 Hz (lags 40..200)
        var maxPitchCorr = 0f
        val maxLag = min(200, sampleCount / 2)
        if (maxLag > 44) {
            val window = sampleCount - maxLag
            var energy0 = 1e-6
            for (n in 0 until window) {
                val v = scratchSamples[n].toDouble()
                energy0 += v * v
            }
            var lag = 40
            while (lag <= maxLag) {
                var dot = 0.0
                var energyLag = 1e-6
                for (n in 0 until window) {
                    val v1 = scratchSamples[n].toDouble()
                    val v2 = scratchSamples[n + lag].toDouble()
                    dot += v1 * v2
                    energyLag += v2 * v2
                }
                val corr = (dot / sqrt(energy0 * energyLag)).toFloat()
                if (corr > maxPitchCorr) maxPitchCorr = corr
                lag += 2
            }
        }

        // Log-odds fusion tuned to discriminate speech formants/harmonics from noise/clicks/rumble
        val score =
            3.2f * (maxPitchCorr - 0.34f) +
                2.6f * (speechRatio - 0.42f) -
                2.2f * max(0f, 0.28f - maxPitchCorr) -
                3.2f * max(0f, speechFlatness - 0.48f) -
                2.8f * max(0f, rumbleRatio - 0.40f) -
                3.2f * max(0f, highRatio - 0.30f) -
                2.2f * max(0f, zcr - 0.28f) -
                1.5f * max(0f, crestFactor - 5.2f) +
                0.15f

        val prob = (1.0f / (1.0f + kotlin.math.exp(-score.toDouble()).toFloat()))
        return prob.coerceIn(0f, 1f)
    }
}

sealed class VadGateEvent {
    data class SpeechStarted(
        val preRollFrames: List<ByteArray>,
        val onsetFrames: List<ByteArray>,
        val rmsDb: Float,
        val avgProb: Float
    ) : VadGateEvent()

    data class SpeechFrame(
        val pcm16kFrame: ByteArray,
        val rmsDb: Float,
        val vadProb: Float
    ) : VadGateEvent()

    data class SpeechEnded(
        val totalSpeechMs: Long,
        val capturedPcm: ByteArray,
        val avgRmsDb: Float
    ) : VadGateEvent()
}

data class VadFrameDecision(
    val vadProb: Float,
    val rmsDb: Float,
    val noiseFloorDb: Float,
    val isFrameSpeech: Boolean,
    val inActiveSpeechTurn: Boolean,
    val consecutiveSpeechMs: Long,
    val silenceTailMs: Long,
    val events: List<VadGateEvent>
)

/**
 * Stateful 20ms frame gate performing:
 * - Adaptive ambient noise floor tracking (dBFS)
 * - Noise filter strength presets (Normal / Strong)
 * - 300ms circular pre-roll buffer (no clipped first syllables)
 * - Minimum speech hold (250ms idle start / 400ms barge-in)
 * - Configurable end-of-speech hangover (default 800ms silence -> SpeechEnded)
 * Zero ambient/idle audio leaves the device until SpeechStarted triggers.
 */
class LocalVadGate(
    private val engine: LocalVadEngine = WebRtcStyleVadEngine(),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    @Volatile
    var noiseFilterStrength: VoiceConfig.NoiseFilterStrength = VoiceConfig.NoiseFilterStrength.NORMAL

    @Volatile
    var sensitivityLevel: Float = 0.72f

    /** Configurable end-of-turn silence (spec: ~800ms). Clamped to 500..1600ms. */
    @Volatile
    var endOfSpeechSilenceMs: Long = VoiceConfig.END_OF_SPEECH_SILENCE_MS
        set(value) {
            field = value.coerceIn(
                VoiceConfig.MIN_END_OF_SPEECH_SILENCE_MS,
                VoiceConfig.MAX_END_OF_SPEECH_SILENCE_MS
            )
        }

    var noiseFloorDb: Float = VoiceConfig.INITIAL_NOISE_FLOOR_DB
        private set

    // Earbud/Bluetooth-mic path uses its own noise floor so lowering it for quiet near-field speech
    // never loosens the phone-mic far-field rejection path.
    private var headsetNoiseFloorDb: Float = VoiceConfig.HEADSET_INITIAL_NOISE_FLOOR_DB

    fun effectiveNoiseFloorDb(headsetMic: Boolean): Float =
        if (headsetMic) headsetNoiseFloorDb else noiseFloorDb

    private val preRollRing = ArrayDeque<ByteArray>(VoiceConfig.PRE_ROLL_FRAMES + 2)
    private val onsetFrames = mutableListOf<ByteArray>()
    private val utteranceStream = mutableListOf<ByteArray>()

    private var inActiveTurn = false
    private var activeTurnDurationMs = 0L
    private var speechActiveDurationMs = 0L
    private var totalUtteranceSpeechMs = 0L
    private var silenceTailMs = 0L
    private var utteranceRmsSumDb = 0.0
    private var utteranceFrameCount = 0
    private var onsetDipFrames = 0
    private var quietBelowFloorMs = 0L

    // Separate sustained-speech duration tracker for speaking/barge-in evaluation
    private var speakingCandidateMs = 0L
    private var speakingCandidateDipFrames = 0

    fun reset() {
        engine.reset()
        noiseFloorDb = VoiceConfig.INITIAL_NOISE_FLOOR_DB
        headsetNoiseFloorDb = VoiceConfig.HEADSET_INITIAL_NOISE_FLOOR_DB
        preRollRing.clear()
        onsetFrames.clear()
        utteranceStream.clear()
        inActiveTurn = false
        activeTurnDurationMs = 0L
        speechActiveDurationMs = 0L
        totalUtteranceSpeechMs = 0L
        silenceTailMs = 0L
        utteranceRmsSumDb = 0.0
        utteranceFrameCount = 0
        onsetDipFrames = 0
        quietBelowFloorMs = 0L
        speakingCandidateMs = 0L
        speakingCandidateDipFrames = 0
    }

    fun getCurrentSpeakingCandidateMs(): Long = speakingCandidateMs

    fun resetSpeakingCandidate() {
        speakingCandidateMs = 0L
        speakingCandidateDipFrames = 0
    }

    fun processFrame(
        pcm16kFrame: ByteArray,
        length: Int = pcm16kFrame.size,
        isAssistantSpeaking: Boolean,
        stateLabel: String = if (isAssistantSpeaking) "SPEAKING" else "LISTENING",
        extraStrictEcho: Boolean = false,
        headsetMic: Boolean = false
    ): VadFrameDecision {
        val frameCopy = if (length == pcm16kFrame.size) pcm16kFrame.copyOf() else pcm16kFrame.copyOf(length)
        val rmsDb = computeRmsDb(frameCopy)
        val prob = engine.probability(frameCopy, frameCopy.size)
        val strength = noiseFilterStrength

        // Mild user slider adjustment around Part 7 responsive baseline (0.72f):
        // 1.0 gives -0.05 prob ease, 0.72 gives 0.0 offset, 0.0 adds +0.14 strictness.
        val sliderOffset = ((0.72f - sensitivityLevel.coerceIn(0f, 1f)) * 0.20f).coerceIn(-0.05f, 0.14f)

        val echoProbBonus = if (extraStrictEcho) VoiceConfig.ASSISTANT_ECHO_GUARD_PROB_BONUS else 0f
        val echoMarginBonus = if (extraStrictEcho) VoiceConfig.ASSISTANT_ECHO_GUARD_MARGIN_DB else 0f
        val probThreshold = if (isAssistantSpeaking) {
            (VoiceConfig.SPEECH_PROB_THRESHOLD_WHILE_SPEAKING + strength.speakingProbBoost + sliderOffset + echoProbBonus)
                .coerceIn(0.65f, 0.96f)
        } else {
            (VoiceConfig.SPEECH_PROB_THRESHOLD_IDLE + strength.idleProbBoost + sliderOffset)
                .coerceIn(0.42f, 0.90f)
        }

        val baseMarginDb = if (headsetMic) {
            VoiceConfig.HEADSET_RMS_MARGIN_OVER_NOISE_FLOOR_DB
        } else {
            VoiceConfig.RMS_MARGIN_OVER_NOISE_FLOOR_DB
        }
        val requiredMarginDb = baseMarginDb + strength.rmsMarginBonusDb + echoMarginBonus
        val minAbsoluteSpeechDb = if (headsetMic) {
            VoiceConfig.HEADSET_MIN_ABSOLUTE_SPEECH_RMS_DB
        } else {
            VoiceConfig.MIN_ABSOLUTE_SPEECH_RMS_DB
        }
        val activeNoiseFloorDb = effectiveNoiseFloorDb(headsetMic)
        val energyThresholdDb = max(minAbsoluteSpeechDb, activeNoiseFloorDb + requiredMarginDb)
        val isFrameSpeech = prob >= probThreshold && rmsDb >= energyThresholdDb

        val events = mutableListOf<VadGateEvent>()

        // Track ambient noise even when the DSP VAD mistakenly labels steady room noise as
        // speech. Previously that froze the floor forever, so noise never crossed the energy
        // threshold and an active turn had no 750ms silence tail to emit SpeechEnded.
        if (!isAssistantSpeaking) {
            updateNoiseFloor(rmsDb, prob, isFrameSpeech, headsetMic)
        }

        if (isAssistantSpeaking) {
            // While Aura speaks, evaluate strict barge-in candidate duration without triggering idle turn yet
            inActiveTurn = false
            onsetFrames.clear()
            if (isFrameSpeech) {
                speakingCandidateMs += VoiceConfig.FRAME_DURATION_MS
                speakingCandidateDipFrames = 0
                pushPreRoll(frameCopy)
            } else if (speakingCandidateMs > 0L) {
                speakingCandidateDipFrames++
                // Allow at most 1 brief 20ms consonant dip inside a continuous speech burst
                if (speakingCandidateDipFrames > 1) {
                    speakingCandidateMs = 0L
                    speakingCandidateDipFrames = 0
                } else {
                    speakingCandidateMs += VoiceConfig.FRAME_DURATION_MS
                    pushPreRoll(frameCopy)
                }
            } else {
                pushPreRoll(frameCopy)
            }
        } else {
            resetSpeakingCandidate()
            if (!inActiveTurn) {
                if (isFrameSpeech) {
                    onsetFrames.add(frameCopy)
                    speechActiveDurationMs += VoiceConfig.FRAME_DURATION_MS
                    utteranceRmsSumDb += rmsDb
                    utteranceFrameCount++
                    onsetDipFrames = 0

                    val startRequiredMs = VoiceConfig.MIN_SPEECH_MS_TO_START_TURN + strength.startHoldBonusMs
                    if (speechActiveDurationMs >= startRequiredMs) {
                        inActiveTurn = true
                        activeTurnDurationMs = 0L
                        silenceTailMs = 0L
                        totalUtteranceSpeechMs = speechActiveDurationMs

                        val preRollCopy = preRollRing.toList()
                        preRollRing.clear()
                        val onsetCopy = onsetFrames.toList()
                        onsetFrames.clear()

                        utteranceStream.clear()
                        utteranceStream.addAll(preRollCopy)
                        utteranceStream.addAll(onsetCopy)

                        VoiceSessionLog.record("VAD", "speech_start ms=$speechActiveDurationMs prob=$prob rms=${(utteranceRmsSumDb / max(utteranceFrameCount, 1)).toFloat()}")
                        events.add(
                            VadGateEvent.SpeechStarted(
                                preRollFrames = preRollCopy,
                                onsetFrames = onsetCopy,
                                rmsDb = (utteranceRmsSumDb / max(utteranceFrameCount, 1)).toFloat(),
                                avgProb = prob
                            )
                        )
                    }
                } else if (speechActiveDurationMs > 0L && onsetDipFrames < 2) {
                    // Part-7 gradual consonant dip tolerance so brief pauses inside words ("Hel-lo") don't wipe onset
                    onsetDipFrames++
                    onsetFrames.add(frameCopy)
                    if (onsetDipFrames >= 2) {
                        speechActiveDurationMs = (speechActiveDurationMs - VoiceConfig.FRAME_DURATION_MS).coerceAtLeast(0L)
                    }
                } else {
                    // Discard transient (< 250ms) noises/clicks completely and roll pre-roll ring
                    if (onsetFrames.isNotEmpty()) {
                        for (dropped in onsetFrames) pushPreRoll(dropped)
                        onsetFrames.clear()
                    }
                    speechActiveDurationMs = 0L
                    utteranceRmsSumDb = 0.0
                    utteranceFrameCount = 0
                    onsetDipFrames = 0
                    pushPreRoll(frameCopy)
                }
            } else {
                // Active user speech turn -> forward all frames cleanly until silence tail expires
                utteranceStream.add(frameCopy)
                events.add(VadGateEvent.SpeechFrame(frameCopy, rmsDb, prob))
                if (isFrameSpeech) {
                    silenceTailMs = 0L
                    totalUtteranceSpeechMs += VoiceConfig.FRAME_DURATION_MS
                    utteranceRmsSumDb += rmsDb
                    utteranceFrameCount++
                } else {
                    silenceTailMs += VoiceConfig.FRAME_DURATION_MS
                }
                activeTurnDurationMs += VoiceConfig.FRAME_DURATION_MS
                if (silenceTailMs >= endOfSpeechSilenceMs ||
                    activeTurnDurationMs >= VoiceConfig.MAX_ACTIVE_TURN_DURATION_MS
                ) {
                    val combinedPcm = flattenFrames(utteranceStream)
                    val avgDb = (utteranceRmsSumDb / max(utteranceFrameCount, 1)).toFloat()
                    VoiceSessionLog.record("VAD", "speech_end ms=$totalUtteranceSpeechMs silenceMs=$silenceTailMs rms=$avgDb")
                    events.add(
                        VadGateEvent.SpeechEnded(
                            totalSpeechMs = totalUtteranceSpeechMs,
                            capturedPcm = combinedPcm,
                            avgRmsDb = avgDb
                        )
                    )
                    inActiveTurn = false
                    activeTurnDurationMs = 0L
                    speechActiveDurationMs = 0L
                    totalUtteranceSpeechMs = 0L
                    silenceTailMs = 0L
                    utteranceRmsSumDb = 0.0
                    utteranceFrameCount = 0
                    utteranceStream.clear()
                }
            }
        }

        VoiceDiagnostics.logVadSample100ms(
            state = stateLabel,
            vadProb = prob,
            rmsDb = rmsDb,
            noiseFloorDb = activeNoiseFloorDb,
            isSpeech = isFrameSpeech,
            nowMs = clockMs()
        )

        return VadFrameDecision(
            vadProb = prob,
            rmsDb = rmsDb,
            noiseFloorDb = activeNoiseFloorDb,
            isFrameSpeech = isFrameSpeech,
            inActiveSpeechTurn = inActiveTurn,
            consecutiveSpeechMs = if (isAssistantSpeaking) speakingCandidateMs else speechActiveDurationMs,
            silenceTailMs = silenceTailMs,
            events = events
        )
    }

    /**
     * Promotes a confirmed Class C barge-in directly into an active user turn using the
     * already buffered pre-roll/candidate audio so the interrupting words are never lost.
     */
    fun promoteBargeInToActiveTurn(seedFrames: List<ByteArray>): List<ByteArray> {
        val preRollCopy = preRollRing.toList()
        preRollRing.clear()
        val combinedSeed = ArrayList<ByteArray>(preRollCopy.size + seedFrames.size)
        combinedSeed.addAll(preRollCopy)
        combinedSeed.addAll(seedFrames)

        inActiveTurn = true
        activeTurnDurationMs = 0L
        silenceTailMs = 0L
        speechActiveDurationMs = (seedFrames.size * VoiceConfig.FRAME_DURATION_MS).toLong()
        totalUtteranceSpeechMs = max(speechActiveDurationMs, VoiceConfig.MIN_SPEECH_MS_TO_BARGE_IN)
        utteranceStream.clear()
        utteranceStream.addAll(combinedSeed)
        resetSpeakingCandidate()
        return combinedSeed
    }

    /**
     * Forces an open speech turn to close cleanly (e.g. session stop / timeout / manual mute).
     */
    fun forceCloseOpenTurn(): VadGateEvent.SpeechEnded? {
        if (!inActiveTurn) {
            onsetFrames.clear()
            speechActiveDurationMs = 0L
            activeTurnDurationMs = 0L
            return null
        }
        val combined = flattenFrames(utteranceStream)
        val event = VadGateEvent.SpeechEnded(
            totalSpeechMs = totalUtteranceSpeechMs,
            capturedPcm = combined,
            avgRmsDb = if (utteranceFrameCount > 0) (utteranceRmsSumDb / utteranceFrameCount).toFloat() else noiseFloorDb
        )
        inActiveTurn = false
        activeTurnDurationMs = 0L
        speechActiveDurationMs = 0L
        totalUtteranceSpeechMs = 0L
        silenceTailMs = 0L
        utteranceStream.clear()
        utteranceRmsSumDb = 0.0
        utteranceFrameCount = 0
        return event
    }

    private fun pushPreRoll(frame: ByteArray) {
        if (preRollRing.size >= VoiceConfig.PRE_ROLL_FRAMES) {
            preRollRing.removeFirst()
        }
        preRollRing.addLast(frame)
    }

    private fun updateNoiseFloor(sampleDb: Float, vadProb: Float, isFrameSpeech: Boolean, headsetMic: Boolean) {
        val boundedSample = sampleDb.coerceIn(VoiceConfig.MIN_NOISE_FLOOR_DB, VoiceConfig.MAX_NOISE_FLOOR_DB)
        val currentFloor = if (headsetMic) headsetNoiseFloorDb else noiseFloorDb
        val updated: Float
        if (boundedSample < currentFloor) {
            val dropDb = currentFloor - boundedSample
            if (dropDb >= VoiceConfig.NOISE_FLOOR_QUIET_DROP_DB) {
                quietBelowFloorMs += VoiceConfig.FRAME_DURATION_MS
            } else {
                quietBelowFloorMs = 0L
            }
            // Stay slow through brief gaps between ambient bursts so the floor does not
            // repeatedly collapse back down; only sustained quiet resets it quickly.
            val alpha = if (quietBelowFloorMs >= VoiceConfig.NOISE_FLOOR_QUIET_RESET_MS) {
                VoiceConfig.NOISE_FLOOR_FAST_DOWN_ALPHA
            } else {
                VoiceConfig.NOISE_FLOOR_DOWN_ALPHA
            }
            updated = (currentFloor * (1f - alpha) + boundedSample * alpha)
                .coerceIn(VoiceConfig.MIN_NOISE_FLOOR_DB, VoiceConfig.MAX_NOISE_FLOOR_DB)
        } else {
            quietBelowFloorMs = 0L
            val alpha = when {
                !isFrameSpeech -> VoiceConfig.NOISE_FLOOR_EMA_ALPHA
                // Ambient noise misclassified as speech still raises the floor, but confident
                // speech only nudges it so genuine speech cannot self-raise the floor and cut out.
                vadProb < VoiceConfig.NOISE_FLOOR_CONFIDENT_SPEECH_PROB ->
                    VoiceConfig.NOISE_FLOOR_MISCLASSIFIED_UP_ALPHA
                else -> VoiceConfig.NOISE_FLOOR_CONFIDENT_SPEECH_ALPHA
            }
            updated = (currentFloor * (1f - alpha) + boundedSample * alpha)
                .coerceIn(VoiceConfig.MIN_NOISE_FLOOR_DB, VoiceConfig.MAX_NOISE_FLOOR_DB)
        }
        if (headsetMic) {
            headsetNoiseFloorDb = updated
        } else {
            noiseFloorDb = updated
        }
    }

    private fun computeRmsDb(pcm: ByteArray): Float {
        val sampleCount = pcm.size / 2
        if (sampleCount <= 0) return VoiceConfig.MIN_NOISE_FLOOR_DB
        var sumSq = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            sumSq += sample * sample.toDouble()
            i += 2
        }
        val rmsNorm = sqrt(sumSq / sampleCount) / 32768.0
        return (20.0 * log10(max(rmsNorm, 1e-6))).toFloat()
            .coerceIn(VoiceConfig.MIN_NOISE_FLOOR_DB, 0f)
    }

    private fun flattenFrames(frames: List<ByteArray>): ByteArray {
        val total = frames.sumOf { it.size }
        val out = ByteArray(total)
        var offset = 0
        for (f in frames) {
            System.arraycopy(f, 0, out, offset, f.size)
            offset += f.size
        }
        return out
    }
}
