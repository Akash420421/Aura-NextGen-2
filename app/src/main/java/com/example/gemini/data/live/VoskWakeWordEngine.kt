package com.example.gemini.data.live

import android.content.Context
import android.util.Log
import com.example.gemini.data.jarvis.JarvisPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.util.Locale

/**
 * Offline Vosk SpeechService standby listener with grammar restriction and attached
 * Kaldi 128-d x-vector SpeakerModel check (ported from Playlist/Part 7).
 *
 * Ensures wake phrases only activate Aura when:
 * 1) The final hypothesis contains an expected wake phrase with high confidence (>= 0.68), AND
 * 2) When Owner Voice Lock is active and enrolled, the spoken x-vector matches the owner.
 */
object VoskWakeWordEngine {
    private const val TAG = "VoskWakeWordEngine"
    const val MIN_WAKE_WORD_CONFIDENCE = 0.68f

    sealed class WakeDecision {
        data class Triggered(
            val matchedPhrase: String,
            val confidence: Float,
            val speakerSimilarityPct: Int?,
            val trailingText: String = ""
        ) : WakeDecision()
        data class Ignored(val reason: String) : WakeDecision()
    }

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    @Volatile
    private var speechService: SpeechService? = null
    @Volatile
    private var onWakeCallback: ((String, String) -> Unit)? = null
    @Volatile
    private var onStatusError: ((String) -> Unit)? = null
    @Volatile
    private var desiredActive: Boolean = false
    @Volatile
    private var pausedForLiveSession: Boolean = false
    @Volatile
    private var restartJob: Job? = null
    private var lastAppContext: Context? = null
    private var lastScope: CoroutineScope? = null

    fun start(
        context: Context,
        scope: CoroutineScope,
        onWake: (String, String) -> Unit,
        onError: ((String) -> Unit)? = null
    ): Boolean {
        lastAppContext = context.applicationContext
        lastScope = scope
        onWakeCallback = onWake
        onStatusError = onError
        desiredActive = true
        if (pausedForLiveSession) return true
        return startInternal(context.applicationContext, scope)
    }

    /**
     * Starts wake-word listening even while a Live Voice session is active (used for SLEEPING mode).
     * The live controller stops its own AudioRecorder first so Vosk owns the microphone.
     */
    fun startForSleepWake(
        context: Context,
        scope: CoroutineScope,
        onWake: (String, String) -> Unit,
        onError: ((String) -> Unit)? = null
    ): Boolean {
        lastAppContext = context.applicationContext
        lastScope = scope
        onWakeCallback = onWake
        onStatusError = onError
        desiredActive = true
        pausedForLiveSession = false
        restartJob?.cancel()
        stopServiceOnly()
        return startInternal(context.applicationContext, scope)
    }

    fun stop() {
        desiredActive = false
        restartJob?.cancel()
        stopServiceOnly()
    }

    fun pauseForLiveSession() {
        pausedForLiveSession = true
        restartJob?.cancel()
        stopServiceOnly()
    }

    fun resumeAfterLiveSession() {
        pausedForLiveSession = false
        val ctx = lastAppContext ?: return
        val sc = lastScope ?: return
        if (desiredActive) {
            sc.launch(Dispatchers.Main) {
                delay(450L)
                if (desiredActive && !pausedForLiveSession && speechService == null) {
                    startInternal(ctx, sc)
                }
            }
        }
    }

    private fun stopServiceOnly() {
        runCatching { speechService?.stop() }
        speechService = null
        _isListening.value = false
    }

    private fun startInternal(context: Context, scope: CoroutineScope): Boolean {
        if (speechService != null) return true
        val model = VoskModelManager.model
        if (model == null) {
            VoskModelManager.init(context, scope)
            return false
        }
        return try {
            val phrases = buildWakePhraseList(JarvisPreferences.wakePhrase.value)
            // Open-vocabulary recognizer so a same-breath trailing question
            // ("Jago Jarvis aaj mausam kaisa hai") is captured after the wake phrase.
            val rec = Recognizer(model, VoiceConfig.MIC_SAMPLE_RATE.toFloat())
            rec.setWords(true)
            VoskModelManager.speakerModel?.let { spkModel ->
                rec.setSpeakerModel(spkModel)
            }
            val service = SpeechService(rec, VoiceConfig.MIC_SAMPLE_RATE.toFloat())
            service.startListening(voskListener)
            speechService = service
            _isListening.value = true
            Log.i(TAG, "Vosk wake standby started for phrases=$phrases")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start Vosk wake standby: ${t.message}", t)
            stopServiceOnly()
            onStatusError?.invoke(t.message ?: "Vosk wake error")
            false
        }
    }

    private val voskListener = object : RecognitionListener {
        override fun onPartialResult(hypothesis: String?) {
            // Do not trigger on unstable partials; prevents ambient TV/noise wakes.
        }

        override fun onResult(hypothesis: String?) {
            handleHypothesisJson(hypothesis)
        }

        override fun onFinalResult(hypothesis: String?) {
            handleHypothesisJson(hypothesis)
        }

        override fun onError(exception: Exception?) {
            Log.w(TAG, "Vosk standby error: ${exception?.message}")
            stopServiceOnly()
            scheduleRestartIfWanted(1500L)
        }

        override fun onTimeout() {
            stopServiceOnly()
            scheduleRestartIfWanted(250L)
        }
    }

    private fun scheduleRestartIfWanted(delayMs: Long) {
        val ctx = lastAppContext ?: return
        val sc = lastScope ?: return
        if (!desiredActive || pausedForLiveSession) return
        restartJob?.cancel()
        restartJob = sc.launch(Dispatchers.Main) {
            delay(delayMs)
            if (desiredActive && !pausedForLiveSession && speechService == null) {
                startInternal(ctx, sc)
            }
        }
    }

    private fun handleHypothesisJson(jsonStr: String?) {
        if (!desiredActive || pausedForLiveSession) return
        val phrases = buildWakePhraseList(JarvisPreferences.wakePhrase.value)
        val requireOwner = JarvisPreferences.respondOnlyToMyVoice.value && OwnerVoiceManager.hasEnrolledProfile()
        val decision = evaluateHypothesis(
            jsonStr = jsonStr,
            allowedPhrases = phrases,
            requireOwnerVerification = requireOwner,
            ownerSamples = OwnerVoiceManager.loadSampleVectors(),
            ownerCentroid = OwnerVoiceManager.loadCentroidVector(),
            ownerThreshold = OwnerVoiceManager.currentThreshold()
        )
        when (decision) {
            is WakeDecision.Triggered -> {
                Log.i(TAG, "Vosk wake triggered: '${decision.matchedPhrase}' trailing='${decision.trailingText.take(60)}' (conf=${decision.confidence}, ownerMatch=${decision.speakerSimilarityPct}%)")
                VoiceSessionLog.record("Wake", "triggered phrase='${decision.matchedPhrase}' trailing='${decision.trailingText.take(60)}' conf=${decision.confidence} owner=${decision.speakerSimilarityPct}")
                pausedForLiveSession = true
                stopServiceOnly()
                onWakeCallback?.invoke(decision.matchedPhrase, decision.trailingText)
            }
            is WakeDecision.Ignored -> {
                if (!decision.reason.startsWith("empty") && !decision.reason.startsWith("unk")) {
                    Log.d(TAG, "Vosk wake ignored: ${decision.reason}")
                }
            }
        }
    }

    /**
     * Pure-JVM testable wake verification combining phrase match, word confidence, and x-vector owner lock.
     */
    fun evaluateHypothesis(
        jsonStr: String?,
        allowedPhrases: Set<String>,
        requireOwnerVerification: Boolean,
        ownerSamples: List<FloatArray>,
        ownerCentroid: FloatArray?,
        ownerThreshold: Float = OwnerVoiceManager.DEFAULT_THRESHOLD
    ): WakeDecision {
        if (jsonStr.isNullOrBlank()) return WakeDecision.Ignored("empty_json")
        val json = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return WakeDecision.Ignored("invalid_json")
        val text = json.optString("text", "")
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isBlank()) return WakeDecision.Ignored("empty_text")
        if (text == "[unk]" || text.contains("[unk]")) return WakeDecision.Ignored("unk_speech")

        val matched = allowedPhrases
            .sortedByDescending { it.length }
            .firstOrNull { phrase ->
                phrase.isNotBlank() && (text == phrase || text.contains(phrase))
            } ?: return WakeDecision.Ignored("phrase_mismatch:$text")
        val matchIdx = text.indexOf(matched)
        val trailing = if (matchIdx >= 0) text.substring(matchIdx + matched.length).trim() else ""

        // Check word-level confidence over the matched wake phrase only (trailing question words
        // in open-vocabulary mode must not lower wake confidence).
        var minWordConf = 1.0f
        val resultArr = json.optJSONArray("result")
        if (resultArr != null && resultArr.length() > 0) {
            val phraseWords = matched.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            val phraseStart = text.substringBefore(matched).trim()
                .takeIf { it.isNotEmpty() }
                ?.split(Regex("\\s+"))
                ?.count { it.isNotBlank() } ?: 0
            val endIdx = (phraseStart + phraseWords.size).coerceAtMost(resultArr.length())
            var sum = 0.0
            var count = 0
            for (i in phraseStart until endIdx) {
                val item = resultArr.optJSONObject(i) ?: continue
                val c = item.optDouble("conf", 1.0).toFloat()
                if (c < minWordConf) minWordConf = c
                sum += c
                count++
            }
            if (count > 0) {
                val avgConf = (sum / count).toFloat()
                if (avgConf < MIN_WAKE_WORD_CONFIDENCE) {
                    return WakeDecision.Ignored("low_confidence:$avgConf")
                }
            }
        }

        var similarityPct: Int? = null
        if (requireOwnerVerification && (ownerSamples.isNotEmpty() || ownerCentroid != null)) {
            val spkVec = OwnerVoiceManager.parseSpeakerVectorFromVoskJson(jsonStr)
                ?: return WakeDecision.Ignored("missing_owner_xvector")
            val matchRes = OwnerVoiceManager.verifySpeakerVector(
                probeVector = spkVec,
                sampleVectors = ownerSamples,
                centroidVector = ownerCentroid,
                threshold = ownerThreshold
            )
            similarityPct = matchRes.similarityPercent
            if (!matchRes.isMatch) {
                return WakeDecision.Ignored("non_owner_wake:dist=${matchRes.distance}")
            }
        }

        return WakeDecision.Triggered(matched, minWordConf, similarityPct, trailing)
    }

    fun buildWakePhraseList(configuredRaw: String): Set<String> {
        return VoiceAccessPolicy.buildWakePhrases(configuredRaw).toSet()
    }

    fun buildVoskGrammarJson(phrases: Set<String>): String {
        val arr = JSONArray()
        for (p in phrases.sorted()) arr.put(p)
        arr.put("[unk]")
        return arr.toString()
    }
}
