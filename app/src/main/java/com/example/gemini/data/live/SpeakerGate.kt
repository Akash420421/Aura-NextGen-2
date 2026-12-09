package com.example.gemini.data.live

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class SpeakerDecision(
    val allowed: Boolean,
    val similarity: Float? = null,
    val reason: String
)

/**
 * Pluggable speaker verification gate ("Respond only to my voice").
 * Defaults to pass-through unless enabled AND enrolled; short segments (< 400ms) safely
 * fall back to VAD + proximity RMS so quick commands never falsely lock out.
 */
interface SpeakerGate {
    val isEnabled: Boolean
    val isEnrolled: Boolean
    fun allow(pcm16kSegment: ByteArray, rmsDb: Float, noiseFloorDb: Float): SpeakerDecision
    fun enrollSample(pcm16kSegment: ByteArray): Boolean
    fun clearEnrollment()
}

interface SpeakerEmbeddingExtractor {
    fun extractEmbedding(pcm16k: ByteArray): FloatArray?
}

/**
 * Zero-dependency acoustic voiceprint extractor computing a 12-dimension normalized
 * spectral-formant + pitch-band distribution vector from 16kHz PCM16 speech.
 * Swap with an ONNX ECAPA/TitaNet extractor behind SpeakerEmbeddingExtractor anytime.
 */
class LightweightVoiceprintExtractor : SpeakerEmbeddingExtractor {
    companion object {
        private val FORMANT_BANDS_HZ = floatArrayOf(
            120f, 200f, 320f, 480f, 700f, 1000f, 1400f, 1900f, 2500f, 3200f, 4200f, 5600f
        )
    }

    override fun extractEmbedding(pcm16k: ByteArray): FloatArray? {
        val totalSamples = pcm16k.size / 2
        if (totalSamples < VoiceConfig.SAMPLES_PER_FRAME * 8) return null

        val bandAccum = DoubleArray(FORMANT_BANDS_HZ.size)
        val frameSize = VoiceConfig.SAMPLES_PER_FRAME
        val frames = totalSamples / frameSize
        var activeFrames = 0
        val samples = FloatArray(frameSize)

        for (f in 0 until frames) {
            val byteStart = f * frameSize * 2
            var sumSq = 0.0
            for (n in 0 until frameSize) {
                val lo = pcm16k[byteStart + n * 2].toInt() and 0xFF
                val hi = pcm16k[byteStart + n * 2 + 1].toInt()
                val s = ((hi shl 8) or lo) / 32768f
                samples[n] = s
                sumSq += s * s
            }
            val rms = sqrt(sumSq / frameSize)
            if (rms < 0.015) continue // skip silence inside segment
            activeFrames++

            for (b in FORMANT_BANDS_HZ.indices) {
                val omega = (2.0 * PI * FORMANT_BANDS_HZ[b]) / VoiceConfig.MIC_SAMPLE_RATE
                val coeff = (2.0 * cos(omega)).toFloat()
                var s1 = 0f
                var s2 = 0f
                for (n in 0 until frameSize) {
                    val s0 = samples[n] + coeff * s1 - s2
                    s2 = s1
                    s1 = s0
                }
                val p = max(1e-8f, s1 * s1 + s2 * s2 - coeff * s1 * s2)
                bandAccum[b] += ln(p.toDouble())
            }
        }

        if (activeFrames < 4) return null

        // Mean-normalize across log-bands (cepstral mean subtraction reduces mic gain sensitivity)
        var mean = 0.0
        for (b in bandAccum.indices) {
            bandAccum[b] /= activeFrames
            mean += bandAccum[b]
        }
        mean /= bandAccum.size

        val out = FloatArray(bandAccum.size)
        var normSq = 0.0
        for (b in bandAccum.indices) {
            val centered = bandAccum[b] - mean
            out[b] = centered.toFloat()
            normSq += centered * centered
        }
        val norm = sqrt(normSq).toFloat()
        if (norm < 1e-5f) return null
        for (b in out.indices) out[b] /= norm
        return out
    }
}

class DefaultSpeakerGate(
    private val extractor: SpeakerEmbeddingExtractor = LightweightVoiceprintExtractor(),
    @Volatile var enabledProvider: () -> Boolean = { false },
    @Volatile var profileLoader: () -> FloatArray? = { null },
    @Volatile var profileSaver: (FloatArray?) -> Unit = {}
) : SpeakerGate {

    private var cachedEmbedding: FloatArray? = null
    private var enrolledCount: Int = 0

    override val isEnabled: Boolean
        get() = enabledProvider()

    override val isEnrolled: Boolean
        get() = getOrLoadProfile() != null

    private fun getOrLoadProfile(): FloatArray? {
        cachedEmbedding?.let { return it }
        val loaded = profileLoader()
        if (loaded != null && loaded.isNotEmpty()) {
            cachedEmbedding = loaded
        }
        return loaded
    }

    override fun enrollSample(pcm16kSegment: ByteArray): Boolean {
        val emb = extractor.extractEmbedding(pcm16kSegment) ?: return false
        val current = getOrLoadProfile()
        val updated = if (current == null || current.size != emb.size) {
            emb
        } else {
            val blended = FloatArray(emb.size)
            var normSq = 0.0
            for (i in emb.indices) {
                val v = current[i] * 0.7f + emb[i] * 0.3f
                blended[i] = v
                normSq += v * v
            }
            val norm = sqrt(normSq).toFloat().coerceAtLeast(1e-6f)
            for (i in blended.indices) blended[i] /= norm
            blended
        }
        cachedEmbedding = updated
        enrolledCount++
        profileSaver(updated)
        VoiceDiagnostics.logVoice('I', "speaker_gate enrolled sampleCount=$enrolledCount")
        return true
    }

    override fun clearEnrollment() {
        cachedEmbedding = null
        enrolledCount = 0
        profileSaver(null)
    }

    override fun allow(pcm16kSegment: ByteArray, rmsDb: Float, noiseFloorDb: Float): SpeakerDecision {
        if (!isEnabled) {
            return SpeakerDecision(allowed = true, similarity = null, reason = "speaker_gate_off")
        }
        val enrolled = getOrLoadProfile()
        if (enrolled == null) {
            return SpeakerDecision(allowed = true, similarity = null, reason = "not_enrolled_passthrough")
        }

        val durationMs = ((pcm16kSegment.size / 2) * 1000L) / VoiceConfig.MIC_SAMPLE_RATE
        // Short utterances (< 400ms) fall back to VAD + proximity RMS so quick commands aren't dropped
        if (durationMs < VoiceConfig.SPEAKER_MIN_SEGMENT_MS) {
            val proximityOk = rmsDb >= noiseFloorDb + VoiceConfig.SPEAKER_PROXIMITY_MARGIN_DB
            return SpeakerDecision(
                allowed = proximityOk,
                similarity = null,
                reason = if (proximityOk) "short_segment_proximity_pass" else "short_segment_too_quiet"
            )
        }

        // Low-SNR safety fallback so whispering close isn't arbitrarily corrupted by noisy background
        val snrDb = rmsDb - noiseFloorDb
        if (snrDb < 4.5f) {
            return SpeakerDecision(allowed = false, similarity = 0f, reason = "low_snr_distant_voice")
        }

        val probe = extractor.extractEmbedding(pcm16kSegment)
            ?: return SpeakerDecision(allowed = true, similarity = null, reason = "embedding_unavailable_fallback")

        val sim = cosineSimilarity(enrolled, probe)
        val pass = sim >= VoiceConfig.SPEAKER_SIMILARITY_THRESHOLD
        return SpeakerDecision(
            allowed = pass,
            similarity = sim,
            reason = if (pass) "speaker_matched" else "speaker_mismatch"
        )
    }

    companion object {
        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            val len = min(a.size, b.size)
            if (len == 0) return 0f
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in 0 until len) {
                dot += a[i] * b[i]
                na += a[i] * a[i]
                nb += b[i] * b[i]
            }
            val denom = sqrt(na) * sqrt(nb)
            if (denom < 1e-6) return 0f
            return (dot / denom).toFloat().coerceIn(-1f, 1f)
        }

        fun serializeEmbedding(arr: FloatArray): String =
            arr.joinToString(",") { "%.5f".format(java.util.Locale.US, it) }

        fun deserializeEmbedding(raw: String): FloatArray? {
            if (raw.isBlank()) return null
            val parts = raw.split(',').mapNotNull { it.trim().toFloatOrNull() }
            if (parts.isEmpty()) return null
            val arr = parts.toFloatArray()
            val norm = sqrt(arr.sumOf { (it * it).toDouble() }).toFloat()
            if (norm < 1e-5f || abs(norm - 0f) < 1e-6f) return null
            for (i in arr.indices) arr[i] /= norm
            return arr
        }
    }
}
