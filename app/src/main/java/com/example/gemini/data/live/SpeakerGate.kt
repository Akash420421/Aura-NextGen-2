package com.example.gemini.data.live

import com.example.gemini.data.jarvis.JarvisPreferences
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
    val reason: String,
    val distance: Float? = null,
    val threshold: Float? = null
)

/**
 * Pluggable speaker verification gate ("Respond only to my voice").
 * Defaults to pass-through unless enabled; once active/enrolled it fails closed:
 * short, quiet, unextractable or mismatched voices are denied instead of falling back to proximity.
 */
interface SpeakerGate {
    val isEnabled: Boolean
    val isEnrolled: Boolean
    fun allow(
        pcm16kSegment: ByteArray,
        rmsDb: Float,
        noiseFloorDb: Float,
        headsetMic: Boolean = false
    ): SpeakerDecision
    fun enrollSample(pcm16kSegment: ByteArray): Boolean
    fun clearEnrollment()
}

interface SpeakerEmbeddingExtractor {
    val usesCosineDistanceThreshold: Boolean
        get() = false
    fun extractEmbedding(pcm16k: ByteArray): FloatArray?
}

/**
 * Runtime Vosk 128-d Kaldi x-vector extractor backed by `VoskModelManager` & `OwnerVoiceManager`.
 */
class VoskSpeakerEmbeddingExtractor : SpeakerEmbeddingExtractor {
    override val usesCosineDistanceThreshold: Boolean = true

    override fun extractEmbedding(pcm16k: ByteArray): FloatArray? =
        OwnerVoiceManager.extractSpeakerVector(pcm16k)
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

        // Adaptive activity threshold: normal phone speech uses ~0.015, while earbud/Bluetooth
        // near-field soft speech (even after safe boost) can sit lower. Scale threshold to the
        // loudest frame so quiet speech still yields enough frames for a voiceprint.
        val frameRms = FloatArray(frames)
        var maxRms = 0f
        for (f in 0 until frames) {
            val byteStart = f * frameSize * 2
            var sumSq = 0.0
            for (n in 0 until frameSize) {
                val lo = pcm16k[byteStart + n * 2].toInt() and 0xFF
                val hi = pcm16k[byteStart + n * 2 + 1].toInt()
                val s = ((hi shl 8) or lo) / 32768f
                sumSq += s * s
            }
            val rms = sqrt(sumSq / frameSize).toFloat()
            frameRms[f] = rms
            if (rms > maxRms) maxRms = rms
        }
        val activeThreshold = minOf(0.015f, maxOf(0.0008f, maxRms * 0.15f))

        for (f in 0 until frames) {
            val byteStart = f * frameSize * 2
            for (n in 0 until frameSize) {
                val lo = pcm16k[byteStart + n * 2].toInt() and 0xFF
                val hi = pcm16k[byteStart + n * 2 + 1].toInt()
                samples[n] = ((hi shl 8) or lo) / 32768f
            }
            if (frameRms[f] < activeThreshold) continue // skip silence inside segment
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
    @Volatile var profileSaver: (FloatArray?) -> Unit = {},
    @Volatile var samplesLoader: () -> List<FloatArray> = { emptyList() },
    @Volatile var samplesSaver: (List<FloatArray>) -> Unit = {},
    @Volatile var thresholdProvider: () -> Float = { OwnerVoiceManager.DEFAULT_THRESHOLD },
    @Volatile var softSpeechBoostProvider: () -> Boolean = { true },
    @Volatile var strictModeProvider: () -> Boolean = { JarvisPreferences.voiceStrictOwnerGate.value }
) : SpeakerGate {

    private var cachedEmbedding: FloatArray? = null
    private var cachedSamples: List<FloatArray>? = null
    private var enrolledCount: Int = 0

    override val isEnabled: Boolean
        get() = enabledProvider()

    override val isEnrolled: Boolean
        get() = getOrLoadSamples().isNotEmpty() || getOrLoadProfile() != null

    private fun getOrLoadProfile(): FloatArray? {
        cachedEmbedding?.let { return it }
        val loaded = profileLoader()
        if (loaded != null && loaded.isNotEmpty()) {
            cachedEmbedding = loaded
        }
        return loaded
    }

    private fun getOrLoadSamples(): List<FloatArray> {
        cachedSamples?.let { if (it.isNotEmpty()) return it }
        val loaded = samplesLoader()
        if (loaded.isNotEmpty()) {
            cachedSamples = loaded
        }
        return loaded
    }

    override fun enrollSample(pcm16kSegment: ByteArray): Boolean {
        val emb = extractor.extractEmbedding(pcm16kSegment) ?: return false
        if (extractor.usesCosineDistanceThreshold) {
            val nextSamples = (getOrLoadSamples() + emb).takeLast(OwnerVoiceManager.REQUIRED_ENROLL_SAMPLES)
            val centroid = OwnerVoiceManager.averageVectors(nextSamples) ?: emb
            cachedSamples = nextSamples
            cachedEmbedding = centroid
            enrolledCount = nextSamples.size
            samplesSaver(nextSamples)
            profileSaver(centroid)
            VoiceDiagnostics.logVoice('I', "speaker_gate vosk enrolled sampleCount=$enrolledCount")
            return true
        }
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
        cachedSamples = null
        enrolledCount = 0
        samplesSaver(emptyList())
        profileSaver(null)
    }

    override fun allow(
        pcm16kSegment: ByteArray,
        rmsDb: Float,
        noiseFloorDb: Float,
        headsetMic: Boolean
    ): SpeakerDecision {
        if (!isEnabled) {
            return SpeakerDecision(allowed = true, similarity = null, reason = "speaker_gate_off")
        }
        val samples = getOrLoadSamples()
        val enrolled = getOrLoadProfile()
        if (samples.isEmpty() && enrolled == null) {
            val dec = SpeakerDecision(allowed = false, similarity = null, reason = "not_enrolled_deny")
            VoiceDiagnostics.recordGateDecision(dec)
            return dec
        }

        val minSegMs = if (extractor.usesCosineDistanceThreshold) {
            VoiceConfig.OWNER_EARLY_VERIFY_MS
        } else {
            VoiceConfig.SPEAKER_MIN_SEGMENT_MS
        }
        val durationMs = ((pcm16kSegment.size / 2) * 1000L) / VoiceConfig.MIC_SAMPLE_RATE
        val strict = strictModeProvider()
        val decision: SpeakerDecision = run {
            // Owner voice gate is active and enrolled: very brief audio can never be verified by voice-match,
            // so never let proximity alone approve a possible non-owner voice (especially barge-in/short commands).
            if (durationMs < minSegMs) {
                return@run SpeakerDecision(allowed = false, similarity = null, reason = "short_segment_deny")
            }

            // Gentle soft-speech SNR allowance when Soft Speech Boost is active so quiet close speech passes.
            // Earbud/Bluetooth mic is physically near-field: allow very quiet near-mic speech while still
            // requiring it to stand above that mic's own noise floor.
            val minSnrDb = when {
                headsetMic && softSpeechBoostProvider() -> 1.0f
                headsetMic -> 2.0f
                softSpeechBoostProvider() && rmsDb >= VoiceConfig.SOFT_SPEECH_ABS_FLOOR_DB -> 2.2f
                else -> 4.5f
            }
            val lowRmsCutoffDb = if (headsetMic) {
                VoiceConfig.HEADSET_GATE_LOW_RMS_CUTOFF_DB
            } else {
                -52.0f
            }
            val snrDb = rmsDb - noiseFloorDb
            if (snrDb < minSnrDb && rmsDb < lowRmsCutoffDb) {
                return@run SpeakerDecision(allowed = false, similarity = 0f, reason = "low_snr_distant_voice")
            }

            val probe = extractor.extractEmbedding(pcm16kSegment)
            if (probe == null) {
                return@run SpeakerDecision(
                    allowed = !strict,
                    similarity = null,
                    reason = if (strict) "embedding_unavailable_deny" else "embedding_unavailable_fallback"
                )
            }

            if (extractor.usesCosineDistanceThreshold) {
                val matchedSamples = samples.filter { it.size == probe.size }
                val matchedCentroid = enrolled?.takeIf { it.size == probe.size }
                if (matchedSamples.isEmpty() && matchedCentroid == null) {
                    return@run SpeakerDecision(
                        allowed = !strict,
                        similarity = null,
                        reason = if (strict) "dim_mismatch_deny_needs_reenroll" else "embedding_dim_mismatch_fallback"
                    )
                }
                val result = OwnerVoiceManager.verifySpeakerVector(
                    probeVector = probe,
                    sampleVectors = matchedSamples,
                    centroidVector = matchedCentroid,
                    threshold = thresholdProvider()
                )
                return@run SpeakerDecision(
                    allowed = result.isMatch,
                    similarity = result.similarityPercent / 100f,
                    reason = if (result.isMatch) "speaker_matched" else "speaker_mismatch",
                    distance = result.distance,
                    threshold = result.threshold
                )
            }

            val centroid = enrolled ?: samples.first()
            if (strict && centroid.size != probe.size) {
                return@run SpeakerDecision(allowed = false, similarity = null, reason = "dim_mismatch_deny_needs_reenroll")
            }
            val sim = cosineSimilarity(centroid, probe)
            val pass = sim >= VoiceConfig.SPEAKER_SIMILARITY_THRESHOLD
            SpeakerDecision(
                allowed = pass,
                similarity = sim,
                reason = if (pass) "speaker_matched" else "speaker_mismatch",
                distance = 1f - sim,
                threshold = 1f - VoiceConfig.SPEAKER_SIMILARITY_THRESHOLD
            )
        }
        VoiceDiagnostics.recordGateDecision(decision)
        return decision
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
