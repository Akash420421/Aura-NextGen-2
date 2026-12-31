package com.example.gemini.data.live

import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Local stop-speaking command matcher (ported from DeepX Jarvis SpeechSilence).
 * When the user says a short stop phrase while Aura is speaking ("chup ho jao",
 * "bolna band karo", "stop", "ruko", "bas"), playback stops instantly on-device
 * without waiting for a Gemini Live round-trip. It does not end the voice session.
 */
object SpeechSilence {
    private val SEPARATORS = Regex("""[\s,.!?;:।|"'“”‘’]+""")
    private val PREFIX = Regex("""^(?:(?:hey|ok|okay|aura|jarvis|please|now|ab|zara|just|bas)\s+)+""")
    private val EXTRA_COMMAND = Regex(
        """(?:(?:please|now|ab|zara)\s+)*""" +
            """(?:stop(?:\s+(?:speaking|talking|answering|it))?|be\s+(?:quiet|silent)|stay\s+(?:quiet|silent)|quiet|silence|silent|shh+|shut\s+up|""" +
            """bolna\s+band\s+(?:karo|kar\s+do|kar)|बोलना\s+बंद\s+(?:करो|कर\s+दो|कर)|""" +
            """(?:chup|चुप)(?:\s+(?:ho\s*jao|ho\s*ja|raho|rah|हो\s*जाओ|हो\s*जा|रहो|रह))?|""" +
            """(?:bas|बस)\s+(?:karo|kar\s+do|करो|कर\s+दो)|""" +
            """(?:ruko|ruk\s*jao|ruk\s*ja|roko|rok\s+do|रुको|रुक\s*जाओ|रुक\s*जा|रोको|रोक\s*दो)|""" +
            """(?:band|बंद)\s+(?:karo|kar\s+do|करो|कर\s+दो)|""" +
            """(?:साइलेंट|साइलेंट्|स्टॉप))(?:\s+(?:please|now))?"""
    )

    fun matches(raw: String): Boolean {
        if (raw.isBlank() || raw.length > 100) return false
        val clean = raw.lowercase(Locale.ROOT).replace(SEPARATORS, " ").trim()
        if (clean.isEmpty()) return false
        fun check(text: String): Boolean {
            if (text.isEmpty()) return false
            if (DeterministicVoiceCommand.classify(text) == VoiceCommandAction.STOP_PLAYBACK) return true
            return EXTRA_COMMAND.matches(text)
        }
        if (check(clean)) return true
        val stripped = clean.replace(PREFIX, "").trim()
        return stripped != clean && check(stripped)
    }
}

/** Allow one quiet phoneme in a short run of voiced 20 ms frames (DeepX SpeechEvidence). */
class SpeechEvidence {
    private var history = 0

    fun clear() {
        history = 0
    }

    fun accept(voiced: Boolean, protectedLaunch: Boolean): Boolean {
        history = ((history shl 1) or if (voiced) 1 else 0) and 1023
        if (!voiced) return false
        val detected = if (protectedLaunch) history == 1023 else Integer.bitCount(history and 31) >= 4
        if (detected) clear()
        return detected
    }
}

/** Ignore late server audio after a local interruption without losing the new input transcript. */
class LiveReplyGate {
    private var streaming = false
    private var discardUntil = 0L

    @Synchronized
    fun interrupt(now: Long) {
        discardUntil = now + VoiceConfig.LIVE_REPLY_DISCARD_MS
        streaming = false
    }

    @Synchronized
    fun reset() {
        streaming = false
        discardUntil = 0L
    }

    @Synchronized
    fun discard(now: Long): Boolean = now < discardUntil

    @Synchronized
    fun acceptOutput(now: Long): Boolean {
        if (discard(now)) return false
        streaming = true
        return true
    }
}

/** Startup echo burst guard (DeepX LaunchAudioProtection). */
class LaunchAudioGuard {
    private var untilMs = 0L
    private var speechUntilMs = 0L

    @Synchronized
    fun arm(nowMs: Long) {
        speechUntilMs = 0L
        untilMs = nowMs + VoiceConfig.LAUNCH_AUDIO_GUARD_MS
    }

    @Synchronized
    fun confirmSpeech(nowMs: Long) {
        speechUntilMs = nowMs + VoiceConfig.LAUNCH_SPEECH_CONFIRM_CLEAR_MS
    }

    @Synchronized
    fun suppress(nowMs: Long): Boolean = nowMs < untilMs && nowMs >= speechUntilMs

    @Synchronized
    fun reset() {
        untilMs = 0L
        speechUntilMs = 0L
    }
}

/** Per-frame echo context used by the adaptive barge-in detector. */
data class AdaptiveEchoFrame(
    val micRms: Double,
    val micZcr: Float,
    val speakerRms: Double,
    val externalHeadset: Boolean,
    val protectedLaunch: Boolean
)

/** Echo-aware barge-in helpers ported from DeepX Jarvis LoudAudioEngine. */
object AdaptiveBargeIn {
    fun detectAdaptiveBargeIn(
        micRms: Double,
        micZcr: Float,
        speakerRms: Double,
        echoCouplingRatio: Double,
        externalHeadsetActive: Boolean,
        headsetFloorRms: Double = VoiceConfig.ADAPTIVE_BARGE_IN_FLOOR_RMS
    ): Boolean {
        if (micZcr !in 0.015f..0.44f) return false
        val threshold = if (externalHeadsetActive) {
            minOf(VoiceConfig.DEFAULT_BARGE_IN_RMS_THRESHOLD, maxOf(headsetFloorRms, speakerRms * 0.08))
        } else {
            val safeRatio = echoCouplingRatio.coerceIn(VoiceConfig.ECHO_COUPLING_MIN, VoiceConfig.ECHO_COUPLING_MAX)
            minOf(
                VoiceConfig.ADAPTIVE_LOUDSPEAKER_MAX_RMS,
                maxOf(VoiceConfig.ADAPTIVE_BARGE_IN_FLOOR_RMS, speakerRms * safeRatio * VoiceConfig.ADAPTIVE_ECHO_MARGIN)
            )
        }
        return micRms >= threshold
    }

    fun computePcm16RmsAndZcr(bytes: ByteArray, length: Int = bytes.size): Pair<Double, Float> {
        val usable = minOf(length, bytes.size)
        val samples = usable / 2
        if (samples <= 0) return 0.0 to 0f
        var sumSq = 0.0
        var zeroCrossings = 0
        var prevSign = (((bytes[1].toInt() shl 8) or (bytes[0].toInt() and 0xFF)).toShort().toInt()) >= 0
        for (s in 0 until samples) {
            val i = s * 2
            val sample = ((bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xFF)).toShort().toInt()
            sumSq += sample.toDouble() * sample.toDouble()
            val curSign = sample >= 0
            if (curSign != prevSign && abs(sample) > 150) {
                zeroCrossings++
                prevSign = curSign
            }
        }
        return sqrt(sumSq / samples) to (zeroCrossings.toFloat() / samples.toFloat())
    }
}
