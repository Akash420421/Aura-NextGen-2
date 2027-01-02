package com.example.gemini.data.live

import android.content.Context
import android.media.AudioManager
import kotlin.math.roundToInt

/**
 * Pure-Kotlin state machine for ducking external `STREAM_MUSIC` volume while Aura speaks.
 * - Touches volume ONLY when external music/media is actively playing.
 * - Remembers the original volume and restores it on stop.
 * - Detects if the user manually changed volume while ducked and refuses to overwrite it.
 */
internal class MusicDuckStateMachine(
    private val targetRatio: Float = VoiceConfig.MUSIC_DUCK_TARGET_RATIO
) {
    var isDucked: Boolean = false
        private set

    var originalVolume: Int? = null
        private set

    var appliedDuckVolume: Int? = null
        private set

    var userAdjustedDuringDuck: Boolean = false
        private set

    fun computeDuckTargetVolume(originalVol: Int, maxVol: Int): Int {
        if (originalVol <= 0 || maxVol <= 0) return 0
        val scaled = (originalVol * targetRatio.coerceIn(0.05f, 0.50f)).roundToInt().coerceAtLeast(1)
        return scaled.coerceIn(1, originalVol)
    }

    /**
     * Returns target duck volume to apply, or `null` if no ducking should occur.
     */
    fun onBeginDuck(musicPlaying: Boolean, currentVol: Int, maxVol: Int): Int? {
        if (isDucked) return null
        if (!musicPlaying || currentVol <= 0 || maxVol <= 0) return null
        val target = computeDuckTargetVolume(currentVol, maxVol)
        if (target >= currentVol) return null
        originalVolume = currentVol
        appliedDuckVolume = target
        userAdjustedDuringDuck = false
        isDucked = true
        return target
    }

    /**
     * Call whenever a non-ramp volume read is observed during ducking.
     */
    fun onVolumeObservedDuringDuck(currentVol: Int) {
        if (!isDucked) return
        val expected = appliedDuckVolume ?: return
        if (currentVol != expected) {
            userAdjustedDuringDuck = true
        }
    }

    /**
     * Returns original volume to restore, or `null` if not ducked or the user changed volume.
     */
    fun onRestore(currentVol: Int): Int? {
        if (!isDucked) return null
        val expected = appliedDuckVolume
        val changedByUser = userAdjustedDuringDuck || (expected != null && currentVol != expected)
        val saved = originalVolume
        reset()
        return if (changedByUser) null else saved
    }

    fun reset() {
        isDucked = false
        originalVolume = null
        appliedDuckVolume = null
        userAdjustedDuringDuck = false
    }
}

/**
 * Pure-Kotlin assistant turn authorization gate (Option B safeguard):
 * - [TurnAuthState.UNVERIFIED]: model emitted audio with no fresh user speech since last assistant
 *   turn -> suppress/drop audio & text, do NOT duck.
 * - [TurnAuthState.UNCERTAIN]: fresh user speech accepted locally, but transcript not yet arrived
 *   or empty -> allow audio without ducking for [safeDuckDelayMs] (default 10s); if continuous
 *   AI speech reaches 10s, promote to ducking.
 * - [TurnAuthState.VERIFIED]: fresh user speech AND fresh non-empty transcript (or explicit
 *   system-dispatched turn like notification readout) -> allow audio & duck immediately.
 */
internal class AssistantTurnGate(
    private val safeDuckDelayMs: Long = VoiceConfig.SAFE_DUCK_DELAY_MS
) {
    enum class TurnAuthState {
        UNVERIFIED,
        UNCERTAIN,
        VERIFIED
    }

    enum class TurnAudioDecision {
        SUPPRESS,
        ALLOW_NO_DUCK,
        ALLOW_AND_DUCK
    }

    var authState: TurnAuthState = TurnAuthState.UNVERIFIED
        private set

    var hasFreshUserSpeech: Boolean = false
        private set

    var hasFreshNonEmptyTranscript: Boolean = false
        private set

    var speechStartedAtMs: Long? = null
        private set

    var duckTriggeredForTurn: Boolean = false
        private set

    fun onUserSpeechAccepted() {
        hasFreshUserSpeech = true
        authState = if (hasFreshNonEmptyTranscript) {
            TurnAuthState.VERIFIED
        } else {
            TurnAuthState.UNCERTAIN
        }
    }

    fun onUserTranscript(rawText: String?) {
        if (rawText.isNullOrBlank()) return
        hasFreshNonEmptyTranscript = true
        hasFreshUserSpeech = true
        authState = TurnAuthState.VERIFIED
    }

    fun onExplicitAuthorizedTurn() {
        hasFreshUserSpeech = true
        hasFreshNonEmptyTranscript = true
        authState = TurnAuthState.VERIFIED
    }

    fun evaluateAudioChunk(nowMs: Long): TurnAudioDecision {
        return when (authState) {
            TurnAuthState.UNVERIFIED -> TurnAudioDecision.SUPPRESS
            TurnAuthState.VERIFIED -> {
                if (speechStartedAtMs == null) speechStartedAtMs = nowMs
                duckTriggeredForTurn = true
                TurnAudioDecision.ALLOW_AND_DUCK
            }
            TurnAuthState.UNCERTAIN -> {
                val start = speechStartedAtMs ?: nowMs.also { speechStartedAtMs = it }
                val elapsed = (nowMs - start).coerceAtLeast(0L)
                if (elapsed >= safeDuckDelayMs) {
                    duckTriggeredForTurn = true
                    TurnAudioDecision.ALLOW_AND_DUCK
                } else {
                    TurnAudioDecision.ALLOW_NO_DUCK
                }
            }
        }
    }

    fun shouldAcceptText(): Boolean = authState != TurnAuthState.UNVERIFIED

    fun shouldDuckNow(nowMs: Long): Boolean {
        return when (authState) {
            TurnAuthState.UNVERIFIED -> false
            TurnAuthState.VERIFIED -> true
            TurnAuthState.UNCERTAIN -> {
                val start = speechStartedAtMs ?: return false
                (nowMs - start).coerceAtLeast(0L) >= safeDuckDelayMs
            }
        }
    }

    fun onAssistantTurnEnded() {
        reset()
    }

    fun reset() {
        authState = TurnAuthState.UNVERIFIED
        hasFreshUserSpeech = false
        hasFreshNonEmptyTranscript = false
        speechStartedAtMs = null
        duckTriggeredForTurn = false
    }
}

/**
 * Ducking controller used by [HeadsetAudioRouter] while Aura speaks.
 * Ducks in-built browser media (`video`/`audio`) via JS volume ratio instead of lowering global
 * `STREAM_MUSIC`, so Aura's own AI voice (`USAGE_MEDIA`) stays loud while the song is lowered.
 * External native apps continue to duck via transient audio focus in [HeadsetAudioRouter].
 */
object MusicDuckController {
    private val lock = Any()
    private val stateMachine = MusicDuckStateMachine()
    @Volatile
    private var lastAppliedRatio: Float = 1f

    fun isExternalMusicPlaying(context: Context): Boolean {
        val amActive = runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.isMusicActive == true
        }.getOrDefault(false)
        if (amActive) return true

        val mediaSessionPlaying = runCatching {
            com.example.gemini.data.media.YouTubeMediaSessionManager.playbackState.value?.isPlaying == true
        }.getOrDefault(false)
        if (mediaSessionPlaying) return true

        val inBuiltMediaActive = runCatching {
            com.example.gemini.data.live.ChatContextBridge.isInBuiltBrowserActive() &&
                com.example.gemini.data.media.YouTubeMediaSessionManager.playbackState.value?.isPlaying == true
        }.getOrDefault(false)
        return inBuiltMediaActive
    }

    fun isDucked(): Boolean = synchronized(lock) { stateMachine.isDucked }

    fun duckIfMusicPlaying(context: Context, reason: String = "assistant_speaking"): Boolean {
        val app = context.applicationContext
        val playing = isExternalMusicPlaying(app)
        val targetPercent = synchronized(lock) {
            stateMachine.onBeginDuck(musicPlaying = playing, currentVol = 100, maxVol = 100)
                ?: return false
        }
        val ratio = (targetPercent / 100f).coerceIn(0f, 1f)
        lastAppliedRatio = ratio
        runCatching {
            com.example.gemini.ui.browser.BrowserSessionManager.instance.setPlaybackDuckRatio(ratio)
        }
        VoiceDiagnostics.logVoice('I', "music_duck start browserRatio=$ratio reason=$reason")
        VoiceSessionLog.record("DUCK", "duck_start browserRatio=$ratio reason=$reason")
        return true
    }

    fun restoreIfDucked(context: Context, reason: String = "assistant_stopped") {
        val wasDucked = synchronized(lock) {
            val ducked = stateMachine.isDucked
            stateMachine.reset()
            ducked
        }
        val hadRatio = lastAppliedRatio < 0.999f
        lastAppliedRatio = 1f
        if (!wasDucked && !hadRatio) return
        runCatching {
            com.example.gemini.ui.browser.BrowserSessionManager.instance.setPlaybackDuckRatio(1f)
        }
        VoiceDiagnostics.logVoice('I', "music_duck restored browserRatio=1.0 reason=$reason")
        VoiceSessionLog.record("DUCK", "restored browserRatio=1.0 reason=$reason")
    }

    fun reset() {
        lastAppliedRatio = 1f
        synchronized(lock) { stateMachine.reset() }
        runCatching {
            com.example.gemini.ui.browser.BrowserSessionManager.instance.setPlaybackDuckRatio(1f)
        }
    }
}
