package com.example.gemini.data.live

import kotlin.math.sqrt

data class AudioFrequencyData(
    val amplitude: Float = 0f,
    val pitchHz: Float = 0f,
    val bass: Float = 0f,
    val mid: Float = 0f,
    val high: Float = 0f
)

object AudioUtils {

    /**
     * Calculates normalized RMS (0.0 to 1.0) from 16-bit Mono PCM bytes.
     */
    fun calculateRmsNormalized(bytes: ByteArray, length: Int): Float {
        if (length <= 0) return 0f
        var sumSquares = 0.0
        val sampleCount = length / 2
        if (sampleCount == 0) return 0f

        var i = 0
        while (i < length - 1) {
            val low = bytes[i].toInt() and 0xFF
            val high = bytes[i + 1].toInt()
            val sample = (high shl 8) or low
            sumSquares += (sample * sample).toDouble()
            i += 2
        }

        val rms = sqrt(sumSquares / sampleCount)
        val normalized = (rms / 3500.0).toFloat()
        return normalized.coerceIn(0f, 1f)
    }

    /**
     * Lightweight real-time frequency analysis on 16-bit Mono PCM audio.
     */
    fun analyzeFrequency(bytes: ByteArray, length: Int, sampleRate: Int = 16000): AudioFrequencyData {
        if (length <= 0) return AudioFrequencyData()
        val sampleCount = length / 2
        if (sampleCount < 4) return AudioFrequencyData()

        var sumSquares = 0.0
        var zeroCrossings = 0
        var lastSample = 0
        var diffSumSquares = 0.0
        var lowPassSumSquares = 0.0
        var lowPassFilterState = 0.0

        val alpha = 0.17

        var i = 0
        var idx = 0
        while (i < length - 1) {
            val low = bytes[i].toInt() and 0xFF
            val high = bytes[i + 1].toInt()
            val sample = (high shl 8) or low
            sumSquares += (sample * sample).toDouble()

            if (idx > 0) {
                if ((sample >= 0 && lastSample < 0) || (sample < 0 && lastSample >= 0)) {
                    zeroCrossings++
                }
                val diff = sample - lastSample
                diffSumSquares += (diff * diff).toDouble()
            }

            lowPassFilterState += alpha * (sample - lowPassFilterState)
            lowPassSumSquares += (lowPassFilterState * lowPassFilterState)

            lastSample = sample
            idx++
            i += 2
        }

        val rms = sqrt(sumSquares / sampleCount)
        val amp = (rms / 3500.0).toFloat().coerceIn(0f, 1f)
        if (amp < 0.015f) {
            return AudioFrequencyData(amplitude = amp)
        }

        val zcr = zeroCrossings.toFloat() / (sampleCount - 1).coerceAtLeast(1)
        val pitchHz = (zcr * (sampleRate / 2.0f)).coerceIn(80f, 3500f)

        val bassRms = sqrt(lowPassSumSquares / sampleCount)
        val bass = ((bassRms / 2500.0).toFloat() * 1.2f).coerceIn(0f, 1f)

        val highRms = sqrt(diffSumSquares / (sampleCount - 1).coerceAtLeast(1))
        val high = ((highRms / 3000.0).toFloat() * 1.1f).coerceIn(0f, 1f)

        val mid = (amp * 1.4f - (bass * 0.4f + high * 0.4f)).coerceIn(0f, 1f)

        return AudioFrequencyData(
            amplitude = amp,
            pitchHz = pitchHz,
            bass = bass,
            mid = mid,
            high = high
        )
    }

    /**
     * 2x linear-upsamples 24 kHz 16-bit mono PCM to 48 kHz for Qualcomm/OEM HAL voip_rx AEC compatibility.
     * Returns the upsampled PCM buffer paired with the last input sample for smooth inter-chunk interpolation.
     */
    fun upsample24kTo48k(pcm24k: ByteArray, lastSample: Int = 0): Pair<ByteArray, Int> {
        val samples = pcm24k.size / 2
        if (samples <= 0) return ByteArray(0) to lastSample
        val out = ByteArray(samples * 4)
        var prev = lastSample
        for (i in 0 until samples) {
            val s = ((pcm24k[2 * i + 1].toInt() shl 8) or (pcm24k[2 * i].toInt() and 0xFF)).toShort().toInt()
            val mid = (prev + s) shr 1
            val o = i * 4
            out[o] = (mid and 0xFF).toByte()
            out[o + 1] = ((mid shr 8) and 0xFF).toByte()
            out[o + 2] = (s and 0xFF).toByte()
            out[o + 3] = ((s shr 8) and 0xFF).toByte()
            prev = s
        }
        return out to prev
    }
}
