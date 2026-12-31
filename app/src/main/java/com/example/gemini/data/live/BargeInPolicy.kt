package com.example.gemini.data.live

import java.util.Locale
import kotlin.math.max

enum class BargeInClass {
    CLASS_A_NOISE,
    CLASS_B_POSSIBLE,
    CLASS_C_CONFIRMED,
    BACKCHANNEL
}

sealed class BargeInAction {
    data object Ignore : BargeInAction()
    data object EnterPendingAndDuck : BargeInAction()
    data class RejectPendingAndResume(val reason: String) : BargeInAction()
    data class ConfirmInterrupt(
        val classification: BargeInClass,
        val stopDeadlineMs: Long = VoiceConfig.BARGE_IN_STOP_DEADLINE_MS,
        val reason: String,
        val capturedFrames: List<ByteArray> = emptyList()
    ) : BargeInAction()
    data class PauseForBackchannel(val phrase: String) : BargeInAction()
}

/**
 * Tracks spoken sentences during an assistant/notification turn so interruptions
 * retain the unspoken remainder and can offer "Pichhli baat poori karun?" cleanly.
 */
class PendingSpeechTracker {
    private val accumulatedOutput = StringBuilder()
    private var totalEnqueuedAudioMs: Long = 0L
    @Volatile
    var pendingRemainder: String? = null
        private set
    @Volatile
    var lastTurnWasInformationalOrNotification: Boolean = false
        private set
    @Volatile
    var offeredResumeForCurrentRemainder: Boolean = false
        private set

    fun startNewTurn(isInformationalOrNotification: Boolean) {
        accumulatedOutput.clear()
        totalEnqueuedAudioMs = 0L
        lastTurnWasInformationalOrNotification = isInformationalOrNotification
    }

    fun appendModelTextChunk(chunk: String) {
        if (chunk.isBlank()) return
        accumulatedOutput.append(chunk)
    }

    fun recordEnqueuedAudioBytes(byteCount: Int) {
        if (byteCount > 0) {
            totalEnqueuedAudioMs += (byteCount / 48L) // 24kHz PCM16 mono = 48 bytes/ms
        }
    }

    fun markTurnFinishedWithoutInterrupt() {
        accumulatedOutput.clear()
        totalEnqueuedAudioMs = 0L
    }

    /**
     * Captures the unspoken sentences after an interruption based on playback progress
     * vs total buffered audio duration in this turn.
     */
    fun captureRemainderOnInterrupt(playedMs: Long): String? {
        val fullText = accumulatedOutput.toString().replace(Regex("\\s+"), " ").trim()
        accumulatedOutput.clear()
        if (fullText.length < 24) {
            totalEnqueuedAudioMs = 0L
            return null
        }

        val sentences = splitIntoSentences(fullText)
        if (sentences.isEmpty()) {
            totalEnqueuedAudioMs = 0L
            return null
        }

        val progressRatio = if (totalEnqueuedAudioMs > 200L) {
            (playedMs.toFloat() / totalEnqueuedAudioMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0.35f
        }
        totalEnqueuedAudioMs = 0L

        // Compute character index around which playback stopped
        val totalChars = sentences.sumOf { it.length }
        val cutoffChar = (totalChars * progressRatio).toInt()
        var seenChars = 0
        val remaining = mutableListOf<String>()
        for (s in sentences) {
            if (seenChars + (s.length / 2) >= cutoffChar) {
                remaining.add(s)
            }
            seenChars += s.length
        }

        val remainder = remaining.joinToString(" ").trim()
        if (remainder.length >= 16) {
            pendingRemainder = remainder
            offeredResumeForCurrentRemainder = false
            return remainder
        }
        return null
    }

    fun setExplicitRemainder(text: String?) {
        val clean = text?.trim()?.takeIf { it.length >= 12 }
        pendingRemainder = clean
        offeredResumeForCurrentRemainder = false
    }

    fun hasUnspokenRemainder(): Boolean = !pendingRemainder.isNullOrBlank()

    fun markResumeOffered() {
        offeredResumeForCurrentRemainder = true
    }

    fun consumeRemainder(): String? {
        val out = pendingRemainder
        pendingRemainder = null
        offeredResumeForCurrentRemainder = false
        return out
    }

    fun clearRemainder() {
        pendingRemainder = null
        offeredResumeForCurrentRemainder = false
    }

    companion object {
        private val SENTENCE_SPLIT_REGEX = Regex("""(?<=[.?!।])\s+|\n+""")

        fun splitIntoSentences(text: String): List<String> =
            SENTENCE_SPLIT_REGEX.split(text.trim())
                .map { it.trim() }
                .filter { it.isNotEmpty() }
    }
}

/**
 * Implements Section 6 Class A / Class B / Class C barge-in evaluation and
 * backchannel protection during SPEAKING / SPEAKING_BARGE_IN_PENDING / NOTIFICATION_READOUT.
 */
class BargeInPolicy(
    private val speakerGate: SpeakerGate = DefaultSpeakerGate()
) {
    private val bufferedBargeInFrames = mutableListOf<ByteArray>()
    private var pendingStartedAtMs: Long = 0L
    private var pendingEffectiveMs: Long = 0L
    private var pendingDipFrames: Int = 0
    private val bargeEvidence = SpeechEvidence()
    private var echoCouplingRatio: Double = VoiceConfig.ECHO_COUPLING_INITIAL

    fun reset() {
        bufferedBargeInFrames.clear()
        pendingStartedAtMs = 0L
        pendingEffectiveMs = 0L
        pendingDipFrames = 0
        bargeEvidence.clear()
    }

    fun resetEchoModel() {
        echoCouplingRatio = VoiceConfig.ECHO_COUPLING_INITIAL
        bargeEvidence.clear()
    }

    fun currentEchoCouplingRatio(): Double = echoCouplingRatio

    private fun learnEchoCoupling(micRms: Double, speakerRms: Double) {
        if (speakerRms > 900.0 && micRms < speakerRms * 0.85) {
            val observed = (micRms / speakerRms).coerceIn(VoiceConfig.ECHO_COUPLING_MIN, VoiceConfig.ECHO_COUPLING_MAX)
            echoCouplingRatio = echoCouplingRatio * 0.94 + observed * 0.06
        }
    }

    fun evaluateFrameWhileSpeaking(
        inPendingState: Boolean,
        frame: ByteArray,
        decision: VadFrameDecision,
        nowMs: Long,
        adaptiveEcho: AdaptiveEchoFrame? = null
    ): BargeInAction {
        val adaptive = adaptiveEcho?.takeIf { !it.externalHeadset && it.speakerRms > 0.0 }
        val adaptiveVoice = if (adaptive != null) {
            AdaptiveBargeIn.detectAdaptiveBargeIn(
                micRms = adaptive.micRms,
                micZcr = adaptive.micZcr,
                speakerRms = adaptive.speakerRms,
                echoCouplingRatio = echoCouplingRatio,
                externalHeadsetActive = false
            )
        } else true
        if (adaptive != null && !adaptiveVoice) {
            learnEchoCoupling(adaptive.micRms, adaptive.speakerRms)
        }
        val effectiveSpeech = if (adaptive != null) decision.isFrameSpeech && adaptiveVoice else decision.isFrameSpeech
        val evidenceAccepted = if (adaptive != null && !inPendingState) {
            bargeEvidence.accept(effectiveSpeech, adaptive.protectedLaunch)
        } else true

        val speakerLock = speakerGate.isEnabled && speakerGate.isEnrolled
        val confirmRequiredMs = when {
            speakerLock -> max(VoiceConfig.BARGE_IN_CONFIRM_SPEAKER_LOCK_MS, VoiceConfig.MIN_SPEECH_MS_TO_BARGE_IN)
            adaptive != null -> VoiceConfig.BARGE_IN_CONFIRM_ADAPTIVE_MS
            else -> max(VoiceConfig.BARGE_IN_CONFIRM_MS, VoiceConfig.MIN_SPEECH_MS_TO_BARGE_IN)
        }

        if (!inPendingState) {
            // Class A: non-speech or tiny transient impulse (< threshold) -> ignore cleanly
            if (!decision.isFrameSpeech && decision.consecutiveSpeechMs == 0L) {
                return BargeInAction.Ignore
            }
            // Brief impulse still below minimum threshold -> ignore (Class A)
            if (decision.consecutiveSpeechMs <= VoiceConfig.CLASS_A_BRIEF_SOUND_MAX_MS && !decision.isFrameSpeech) {
                return BargeInAction.Ignore
            }
            // Candidate speech detected while assistant talks -> enter Class B pending & gentle duck
            if (effectiveSpeech && evidenceAccepted && decision.consecutiveSpeechMs >= VoiceConfig.FRAME_DURATION_MS) {
                bufferedBargeInFrames.clear()
                bufferedBargeInFrames.add(frame.copyOf())
                pendingStartedAtMs = nowMs
                pendingDipFrames = 0
                pendingEffectiveMs = if (adaptive != null) {
                    val evidenceSeedMs = (if (adaptive.protectedLaunch) 10L else 4L) * VoiceConfig.FRAME_DURATION_MS
                    minOf(evidenceSeedMs, (confirmRequiredMs - VoiceConfig.FRAME_DURATION_MS).coerceAtLeast(VoiceConfig.FRAME_DURATION_MS.toLong()))
                } else {
                    0L
                }
                return BargeInAction.EnterPendingAndDuck
            }
            return BargeInAction.Ignore
        }

        // Currently in SPEAKING_BARGE_IN_PENDING (gently ducked)
        if (effectiveSpeech) {
            bufferedBargeInFrames.add(frame.copyOf())
            pendingDipFrames = 0
            pendingEffectiveMs += VoiceConfig.FRAME_DURATION_MS
        } else if (adaptive != null) {
            pendingDipFrames++
            // Allow at most 1 brief 20ms consonant dip inside pending without discarding progress
            if (pendingDipFrames > 1) {
                pendingEffectiveMs = 0L
            }
        }

        val elapsedPendingMs = nowMs - pendingStartedAtMs
        // With adaptive echo rejection, only frames that pass the adaptive human-voice detector
        // count toward confirmation (echo frames must not accumulate).
        val sustainedMs = if (adaptive != null) pendingEffectiveMs else decision.consecutiveSpeechMs
        val timeoutLimitMs = max(VoiceConfig.BARGE_IN_PENDING_TIMEOUT_MS, confirmRequiredMs + 250L)

        // Class C confirmation threshold reached (240 ms adaptive / 380 ms standard / >= 440 ms owner lock)
        if (sustainedMs >= confirmRequiredMs) {
            val captured = bufferedBargeInFrames.toList()
            val segmentPcm = concatBufferedFrames()
            val speakerDecision = speakerGate.allow(
                pcm16kSegment = segmentPcm,
                rmsDb = decision.rmsDb,
                noiseFloorDb = decision.noiseFloorDb
            )
            bufferedBargeInFrames.clear()
            pendingStartedAtMs = 0L
            pendingEffectiveMs = 0L
            pendingDipFrames = 0
            bargeEvidence.clear()

            return if (speakerDecision.allowed) {
                BargeInAction.ConfirmInterrupt(
                    classification = BargeInClass.CLASS_C_CONFIRMED,
                    stopDeadlineMs = VoiceConfig.BARGE_IN_STOP_DEADLINE_MS,
                    reason = "sustained_${sustainedMs}ms_${speakerDecision.reason}",
                    capturedFrames = captured
                )
            } else {
                BargeInAction.RejectPendingAndResume(
                    reason = "speaker_gate_rejected_${speakerDecision.reason}"
                )
            }
        }

        // Speech stopped or timed out before reaching confirm threshold -> abort -> resume 100%
        if (sustainedMs == 0L || elapsedPendingMs >= timeoutLimitMs) {
            bufferedBargeInFrames.clear()
            pendingStartedAtMs = 0L
            pendingEffectiveMs = 0L
            pendingDipFrames = 0
            bargeEvidence.clear()
            return BargeInAction.RejectPendingAndResume(
                reason = if (sustainedMs == 0L) "short_sound_stopped_early" else "pending_timeout_${elapsedPendingMs}ms"
            )
        }

        return BargeInAction.Ignore
    }

    /**
     * Checks whether a completed short overlapping utterance transcript is purely a
     * conversational backchannel ("hmm", "haan", "ok", "theek hai", "accha") under 1.2s.
     */
    fun classifyTranscriptOverlap(transcript: String, utteranceDurationMs: Long): BargeInClass {
        val cleaned = HindiAsrNormalizer.stripSystemNoiseTags(transcript)
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}\\s-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (cleaned.isEmpty()) return BargeInClass.CLASS_A_NOISE

        if (utteranceDurationMs <= VoiceConfig.BACKCHANNEL_MAX_DURATION_MS &&
            cleaned in VoiceConfig.BACKCHANNEL_PHRASES
        ) {
            return BargeInClass.BACKCHANNEL
        }
        return BargeInClass.CLASS_C_CONFIRMED
    }

    fun getBufferedFrames(): List<ByteArray> = bufferedBargeInFrames.toList()

    private fun concatBufferedFrames(): ByteArray {
        val total = bufferedBargeInFrames.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (f in bufferedBargeInFrames) {
            System.arraycopy(f, 0, out, pos, f.size)
            pos += f.size
        }
        return out
    }
}
