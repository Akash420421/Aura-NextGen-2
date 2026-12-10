package com.example.gemini.data.live

import android.util.Log
import com.example.gemini.data.jarvis.JarvisPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Recognizer
import java.util.Locale
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Offline Kaldi 128-d x-vector Owner Biometric Verification & Sensitivity engine
 * ported from Playlist/Part 7 and extended with pure-JVM math helpers for testing.
 */
object OwnerVoiceManager {
    private const val TAG = "OwnerVoiceManager"

    // NOTE: cosine distance — LOWER = stricter (0.0 = identical voice)
    const val STRICT_THRESHOLD = 0.55f   // strictest: sirf aapki awaaz
    const val DEFAULT_THRESHOLD = 0.68f  // balanced (default)
    const val RELAXED_THRESHOLD = 0.80f  // noisy room / tired voice
    const val REQUIRED_ENROLL_SAMPLES = 3

    enum class SensitivityPreset(
        val id: String,
        val label: String,
        val threshold: Float,
        val subtitle: String
    ) {
        STRICT(
            id = "strict",
            label = "Strict",
            threshold = STRICT_THRESHOLD,
            subtitle = "Only your exact voice (sabse kathin)"
        ),
        BALANCED(
            id = "balanced",
            label = "Balanced",
            threshold = DEFAULT_THRESHOLD,
            subtitle = "Best daily accuracy & soft-voice pickup"
        ),
        RELAXED(
            id = "relaxed",
            label = "Relaxed",
            threshold = RELAXED_THRESHOLD,
            subtitle = "Noisy room me bhi chalta hai (sabse aasan)"
        );

        companion object {
            fun fromId(raw: String?): SensitivityPreset =
                entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: BALANCED

            fun fromThreshold(value: Float): SensitivityPreset = when {
                value <= 0.58f -> STRICT
                value >= 0.74f -> RELAXED
                else -> BALANCED
            }
        }
    }

    data class VerificationResult(
        val isMatch: Boolean,
        val distance: Float,
        val threshold: Float,
        val similarityPercent: Int,
        val sampleVector: FloatArray? = null
    )

    val ENROLLMENT_PROMPTS: List<String> = listOf(
        "Hey Aura, what is the weather looking like today?",
        "Aura, open my browser and check the latest updates.",
        "Listen carefully Aura, this is my natural speaking voice."
    )

    /**
     * Cosine distance = 1 - cosSim (0.0 = identical, ~0.2-0.55 = same speaker, >0.70 = other speaker).
     */
    fun cosineDistance(a: FloatArray, b: FloatArray): Float {
        val len = min(a.size, b.size)
        if (len == 0) return 2.0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in 0 until len) {
            val va = a[i].toDouble()
            val vb = b[i].toDouble()
            dot += va * vb
            normA += va * va
            normB += vb * vb
        }
        val denom = sqrt(normA) * sqrt(normB)
        if (denom < 1e-8) return 2.0f
        val sim = (dot / denom).coerceIn(-1.0, 1.0)
        return (1.0 - sim).toFloat()
    }

    fun normalizeVector(vec: FloatArray): FloatArray {
        var normSq = 0.0
        for (v in vec) normSq += v.toDouble() * v.toDouble()
        val norm = sqrt(normSq).toFloat()
        if (norm < 1e-6f) return vec.copyOf()
        return FloatArray(vec.size) { i -> vec[i] / norm }
    }

    fun averageVectors(vectors: List<FloatArray>): FloatArray? {
        if (vectors.isEmpty()) return null
        val dim = vectors.first().size
        if (dim == 0) return null
        val sum = DoubleArray(dim)
        var validCount = 0
        for (v in vectors) {
            if (v.size != dim) continue
            for (i in 0 until dim) sum[i] += v[i].toDouble()
            validCount++
        }
        if (validCount == 0) return null
        val avg = FloatArray(dim) { i -> (sum[i] / validCount).toFloat() }
        return normalizeVector(avg)
    }

    fun distanceToPercent(distance: Float, threshold: Float = DEFAULT_THRESHOLD): Int {
        if (distance >= 1.99f) return 0
        // Maps distance [0..threshold] -> [100%..65%] and higher distances gently toward 0%
        val scaled = if (distance <= threshold) {
            1.0f - (distance / threshold.coerceAtLeast(0.1f)) * 0.35f
        } else {
            val extra = (distance - threshold) / (1.35f - threshold).coerceAtLeast(0.15f)
            0.65f * (1.0f - extra).coerceIn(0f, 1f)
        }
        return (scaled * 100f).toInt().coerceIn(0, 100)
    }

    /**
     * Pure-JVM verification against both enrolled individual sample vectors and averaged centroid.
     */
    fun verifySpeakerVector(
        probeVector: FloatArray,
        sampleVectors: List<FloatArray>,
        centroidVector: FloatArray?,
        threshold: Float
    ): VerificationResult {
        var minDist = 2.0f
        for (s in sampleVectors) {
            val d = cosineDistance(probeVector, s)
            if (d < minDist) minDist = d
        }
        if (centroidVector != null && centroidVector.isNotEmpty()) {
            val d = cosineDistance(probeVector, centroidVector)
            if (d < minDist) minDist = d
        }
        if (sampleVectors.isEmpty() && (centroidVector == null || centroidVector.isEmpty())) {
            return VerificationResult(
                isMatch = true,
                distance = 0f,
                threshold = threshold,
                similarityPercent = 100,
                sampleVector = probeVector
            )
        }
        val matched = minDist <= threshold
        return VerificationResult(
            isMatch = matched,
            distance = minDist,
            threshold = threshold,
            similarityPercent = distanceToPercent(minDist, threshold),
            sampleVector = probeVector
        )
    }

    /**
     * Extracts a normalized 128-d x-vector from 16kHz PCM16 audio via Vosk SpeakerModel.
     * Appends 400ms silence padding so short 0.4s-1.2s commands finalize cleanly in Kaldi.
     */
    fun extractSpeakerVector(pcmAudio: ByteArray): FloatArray? {
        val model = VoskModelManager.model ?: return null
        val spkModel = VoskModelManager.speakerModel ?: return null
        if (pcmAudio.size < VoiceConfig.MIC_SAMPLE_RATE * 2 * 3 / 10) return null // <300ms too short

        var recognizer: Recognizer? = null
        return try {
            recognizer = Recognizer(model, VoiceConfig.MIC_SAMPLE_RATE.toFloat(), spkModel)
            val chunkSize = 4096
            var offset = 0
            while (offset < pcmAudio.size) {
                val len = min(chunkSize, pcmAudio.size - offset)
                recognizer.acceptWaveForm(pcmAudio.copyOfRange(offset, offset + len), len)
                offset += len
            }
            // Append 400ms trailing silence (16000 * 2 * 0.4 = 12800 bytes) to trigger x-vector flush
            val tailSilence = ByteArray(12800)
            recognizer.acceptWaveForm(tailSilence, tailSilence.size)

            val jsonStr = recognizer.finalResult
            parseSpeakerVectorFromVoskJson(jsonStr)
        } catch (e: Throwable) {
            Log.e(TAG, "x-vector extraction error: ${e.message}", e)
            null
        } finally {
            runCatching { recognizer?.close() }
        }
    }

    fun parseSpeakerVectorFromVoskJson(jsonStr: String?): FloatArray? {
        if (jsonStr.isNullOrBlank()) return null
        return runCatching {
            val json = JSONObject(jsonStr)
            val spkArray = json.optJSONArray("spk") ?: return@runCatching null
            if (spkArray.length() < 8) return@runCatching null
            val raw = FloatArray(spkArray.length()) { i -> spkArray.optDouble(i, 0.0).toFloat() }
            normalizeVector(raw)
        }.getOrNull()
    }

    fun verifySpeakerAudio(pcmAudio: ByteArray): VerificationResult {
        val threshold = currentThreshold()
        val samples = loadSampleVectors()
        val centroid = loadCentroidVector()
        val probe = extractSpeakerVector(pcmAudio)
            ?: return VerificationResult(
                isMatch = false,
                distance = 2.0f,
                threshold = threshold,
                similarityPercent = 0,
                sampleVector = null
            )
        return verifySpeakerVector(probe, samples, centroid, threshold)
    }

    fun currentThreshold(): Float =
        JarvisPreferences.ownerVoiceThreshold.value.coerceIn(0.50f, 0.90f)

    fun saveEnrolledSamples(samples: List<FloatArray>) {
        if (samples.isEmpty()) {
            clearProfile()
            return
        }
        val centroid = averageVectors(samples)
        JarvisPreferences.ownerVoiceSamplesJson.set(serializeSamples(samples))
        JarvisPreferences.enrolledVoiceEmbedding.set(centroid?.let { serializeVector(it) }.orEmpty())
    }

    fun clearProfile() {
        JarvisPreferences.ownerVoiceSamplesJson.set("")
        JarvisPreferences.enrolledVoiceEmbedding.set("")
        JarvisPreferences.respondOnlyToMyVoice.set(false)
    }

    fun loadSampleVectors(): List<FloatArray> = deserializeSamples(JarvisPreferences.ownerVoiceSamplesJson.value)

    fun loadCentroidVector(): FloatArray? = deserializeVector(JarvisPreferences.enrolledVoiceEmbedding.value)

    fun enrolledSampleCount(): Int = loadSampleVectors().size.let { count ->
        if (count > 0) count else if (loadCentroidVector() != null) 1 else 0
    }

    fun hasEnrolledProfile(): Boolean = loadSampleVectors().isNotEmpty() || loadCentroidVector() != null

    fun serializeVector(arr: FloatArray): String =
        arr.joinToString(",") { String.format(Locale.US, "%.6f", it) }

    fun deserializeVector(raw: String): FloatArray? {
        if (raw.isBlank()) return null
        val parts = raw.split(',').mapNotNull { it.trim().toFloatOrNull() }
        if (parts.isEmpty()) return null
        return normalizeVector(parts.toFloatArray())
    }

    fun serializeSamples(samples: List<FloatArray>): String {
        val outer = JSONArray()
        for (vec in samples) {
            val inner = JSONArray()
            for (v in vec) inner.put(v.toDouble())
            outer.put(inner)
        }
        return outer.toString()
    }

    fun deserializeSamples(raw: String): List<FloatArray> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val outer = JSONArray(raw)
            val out = mutableListOf<FloatArray>()
            for (i in 0 until outer.length()) {
                val inner = outer.optJSONArray(i) ?: continue
                if (inner.length() == 0) continue
                val vec = FloatArray(inner.length()) { j -> inner.optDouble(j, 0.0).toFloat() }
                out.add(normalizeVector(vec))
            }
            out
        }.getOrDefault(emptyList())
    }
}
