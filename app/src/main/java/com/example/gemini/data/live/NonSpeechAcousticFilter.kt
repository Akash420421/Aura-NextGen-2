package com.example.gemini.data.live

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin 20ms frame acoustic pre-filter that:
 * 1) Preserves near-field soft human speech down to [VoiceConfig.SOFT_SPEECH_ABS_FLOOR_DB] (-49 dB)
 *    with safe soft AGC gain when [softBoostEnabled] is true, while rejecting distant TV/room voices.
 * 2) Suppresses non-conversational acoustic bursts: coughing, throat-clearing, desk knocks,
 *    high-frequency hiss, and clipped/harsh non-speech screaming or shouting.
 */
class NonSpeechAcousticFilter {

    enum class FrameVerdict {
        SPEECH_CANDIDATE,
        SILENCE_OR_AMBIENT,
        COUGH_OR_TRANSIENT,
        SHOUT_OR_CLIPPING
    }

    data class FrameAnalysis(
        val verdict: FrameVerdict,
        val rms: Float,
        val rmsDb: Float,
        val zcr: Float,
        val harmonicVoicingRatio: Float,
        val clipRatio: Float,
        val processedPcm: ByteArray
    )

    private var ambientFloorRms: Float = 0.002f
    private var consecutiveTransientFrames: Int = 0

    fun reset() {
        ambientFloorRms = 0.002f
        consecutiveTransientFrames = 0
    }

    fun analyzeFrame(
        pcm16k: ByteArray,
        softBoostEnabled: Boolean = true,
        headsetMic: Boolean = false
    ): FrameAnalysis {
        val speechFloorDb = if (headsetMic) {
            VoiceConfig.HEADSET_SOFT_SPEECH_ABS_FLOOR_DB
        } else {
            VoiceConfig.SOFT_SPEECH_ABS_FLOOR_DB
        }
        val sampleCount = pcm16k.size / 2
        if (sampleCount < 16) {
            return FrameAnalysis(
                verdict = FrameVerdict.SILENCE_OR_AMBIENT,
                rms = 0f,
                rmsDb = -90f,
                zcr = 0f,
                harmonicVoicingRatio = 0f,
                clipRatio = 0f,
                processedPcm = pcm16k
            )
        }

        val samples = FloatArray(sampleCount)
        var sumSq = 0.0
        var zeroCrossings = 0
        var prevSign = 0
        var clippedCount = 0
        var peakAbs = 0f

        for (i in 0 until sampleCount) {
            val lo = pcm16k[i * 2].toInt() and 0xFF
            val hi = pcm16k[i * 2 + 1].toInt()
            val norm = ((hi shl 8) or lo) / 32768f
            samples[i] = norm
            val a = abs(norm)
            if (a > peakAbs) peakAbs = a
            if (a >= 0.88f) clippedCount++
            sumSq += norm * norm

            val sign = when {
                norm > 0.004f -> 1
                norm < -0.004f -> -1
                else -> 0
            }
            if (sign != 0) {
                if (prevSign != 0 && sign != prevSign) zeroCrossings++
                prevSign = sign
            }
        }

        val rms = sqrt(sumSq / sampleCount).toFloat()
        val rmsDb = if (rms > 1e-6f) (20.0 * log10(rms.toDouble())).toFloat() else -96f
        val zcr = zeroCrossings.toFloat() / sampleCount.toFloat()
        val clipRatio = clippedCount.toFloat() / sampleCount.toFloat()

        // Low-level / dead silence / distant TV rejection against near-field speech floor
        // (phone mic -49 dB; earbud/Bluetooth mic -64 dB because it is physically near the mouth)
        if (rmsDb < speechFloorDb) {
            ambientFloorRms = ambientFloorRms * 0.96f + rms * 0.04f
            consecutiveTransientFrames = 0
            return FrameAnalysis(
                verdict = FrameVerdict.SILENCE_OR_AMBIENT,
                rms = rms,
                rmsDb = rmsDb,
                zcr = zcr,
                harmonicVoicingRatio = 0f,
                clipRatio = clipRatio,
                processedPcm = pcm16k
            )
        }

        // Goertzel band energy ratios: human speech formants vs unvoiced cough/hiss noise
        val lowEnergy = bandEnergy(samples, LOW_FORMANT_FREQS)
        val midEnergy = bandEnergy(samples, MID_FORMANT_FREQS)
        val highNoiseEnergy = bandEnergy(samples, HIGH_NOISE_FREQS)
        val total = (lowEnergy + midEnergy + highNoiseEnergy + 1e-8)
        val harmonicVoicingRatio = ((lowEnergy + midEnergy * 0.8) / total).toFloat().coerceIn(0f, 1f)

        // 1. Clipped extreme shout / scream check
        val isSevereShoutOrScream =
            clipRatio >= 0.07f ||
                (peakAbs >= 0.95f && rms > 0.42f && harmonicVoicingRatio < 0.45f) ||
                (rms > 0.48f && zcr > 0.24f)

        if (isSevereShoutOrScream) {
            consecutiveTransientFrames++
            return FrameAnalysis(
                verdict = FrameVerdict.SHOUT_OR_CLIPPING,
                rms = rms,
                rmsDb = rmsDb,
                zcr = zcr,
                harmonicVoicingRatio = harmonicVoicingRatio,
                clipRatio = clipRatio,
                processedPcm = pcm16k
            )
        }

        // 2. Unvoiced cough / throat-clear / knock / broadband hiss burst check
        val isBroadbandUnvoicedNoise =
            (zcr > 0.42f) ||
                (zcr > 0.34f && harmonicVoicingRatio < 0.38f) ||
                (highNoiseEnergy > (lowEnergy + midEnergy) * 1.45 && harmonicVoicingRatio < 0.40f) ||
                (peakAbs > 0.45f && harmonicVoicingRatio < 0.24f && zcr > 0.22f)

        if (isBroadbandUnvoicedNoise) {
            consecutiveTransientFrames++
            return FrameAnalysis(
                verdict = FrameVerdict.COUGH_OR_TRANSIENT,
                rms = rms,
                rmsDb = rmsDb,
                zcr = zcr,
                harmonicVoicingRatio = harmonicVoicingRatio,
                clipRatio = clipRatio,
                processedPcm = pcm16k
            )
        }

        consecutiveTransientFrames = 0

        // Voiced speech-like frames (clear harmonic formants above the near-field floor) must NOT be
        // swallowed by the ambient floor even when an earlier noise burst raised the floor.
        val voicedSpeechLike = harmonicVoicingRatio >= 0.48f && rmsDb >= speechFloorDb

        // Stationary unvoiced / low-voicing ambient noise adapts the floor cleanly (up & down)
        // on EVERY frame (including speech turns), so steady TV/room/fan hum raises the floor and
        // never keeps triggering empty "Thinking..." loops, while voiced speech passes.
        if (harmonicVoicingRatio < 0.52f && !voicedSpeechLike) {
            ambientFloorRms = ambientFloorRms * 0.96f + rms * 0.04f
        }
        if (!voicedSpeechLike && rms < ambientFloorRms * 1.55f && harmonicVoicingRatio < 0.58f) {
            ambientFloorRms = ambientFloorRms * 0.94f + rms * 0.06f
            return FrameAnalysis(
                verdict = FrameVerdict.SILENCE_OR_AMBIENT,
                rms = rms,
                rmsDb = rmsDb,
                zcr = zcr,
                harmonicVoicingRatio = harmonicVoicingRatio,
                clipRatio = clipRatio,
                processedPcm = pcm16k
            )
        }

        // Only genuine near-field voiced speech gets the quiet-speech boost; steady low-voicing or
        // distant background (TV/music/room hum) stays unamplified so VAD never picks it up.
        val boostTriggerDb = if (headsetMic) {
            VoiceConfig.HEADSET_SOFT_SPEECH_TRIGGER_DB
        } else {
            -48.0f
        }
        val outputPcm = if (softBoostEnabled && harmonicVoicingRatio >= 0.50f && rmsDb >= boostTriggerDb) {
            applySafeSoftSpeechBoost(pcm16k, rms, peakAbs, headsetMic = headsetMic)
        } else {
            pcm16k
        }
        return FrameAnalysis(
            verdict = FrameVerdict.SPEECH_CANDIDATE,
            rms = rms,
            rmsDb = rmsDb,
            zcr = zcr,
            harmonicVoicingRatio = harmonicVoicingRatio,
            clipRatio = clipRatio,
            processedPcm = outputPcm
        )
    }

    /**
     * Safely boosts quiet/soft close speech without clipping while leaving normal/loud speech
     * untouched. Phone mic keeps the conservative 1.8x cap; earbud/Bluetooth mic (near-field)
     * uses a stronger 3.2x cap and lower RMS gate so whisper-quiet speech reaches the model.
     */
    fun applySafeSoftSpeechBoost(
        pcm16k: ByteArray,
        rms: Float,
        peakAbs: Float,
        headsetMic: Boolean = false
    ): ByteArray {
        val minRms = if (headsetMic) VoiceConfig.HEADSET_SOFT_BOOST_MIN_RMS else 0.0008f
        val targetRms = if (headsetMic) VoiceConfig.HEADSET_SOFT_BOOST_TARGET_RMS else 0.060f
        val maxGain = if (headsetMic) VoiceConfig.HEADSET_SOFT_BOOST_MAX_GAIN else 1.8f
        if (rms < minRms || rms >= 0.048f) return pcm16k
        val desiredGain = (targetRms / rms).coerceIn(1.0f, maxGain)
        val safePeakGain = if (peakAbs > 1e-4f) (0.85f / peakAbs).coerceAtMost(desiredGain) else desiredGain
        val gain = max(1.0f, min(desiredGain, safePeakGain))
        if (gain <= 1.05f) return pcm16k

        val out = ByteArray(pcm16k.size)
        val samples = pcm16k.size / 2
        for (i in 0 until samples) {
            val lo = pcm16k[i * 2].toInt() and 0xFF
            val hi = pcm16k[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toFloat() * gain
            val clamped = s.toInt().coerceIn(-32767, 32767)
            out[i * 2] = (clamped and 0xFF).toByte()
            out[i * 2 + 1] = ((clamped shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun bandEnergy(samples: FloatArray, freqs: FloatArray): Double {
        var total = 0.0
        val sr = VoiceConfig.MIC_SAMPLE_RATE.toDouble()
        for (f in freqs) {
            val omega = (2.0 * PI * f) / sr
            val coeff = 2.0 * cos(omega)
            var s1 = 0.0
            var s2 = 0.0
            for (s in samples) {
                val s0 = s + coeff * s1 - s2
                s2 = s1
                s1 = s0
            }
            val p = max(0.0, s1 * s1 + s2 * s2 - coeff * s1 * s2)
            total += p
        }
        return total / freqs.size
    }

    companion object {
        private val LOW_FORMANT_FREQS = floatArrayOf(135f, 230f, 360f, 560f)
        private val MID_FORMANT_FREQS = floatArrayOf(850f, 1350f, 1950f)
        private val HIGH_NOISE_FREQS = floatArrayOf(3400f, 4900f, 6400f)
    }
}
