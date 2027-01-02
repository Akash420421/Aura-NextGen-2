package com.example.gemini.data.live

/**
 * Single centralized configuration for Aura Live Voice Mode, local VAD,
 * barge-in policy, notification readout, and verified UI actions.
 * Tune thresholds and timings here without touching pipeline logic.
 */
object VoiceConfig {

    enum class NoiseFilterStrength(
        val id: String,
        val displayName: String,
        val idleProbBoost: Float,
        val speakingProbBoost: Float,
        val rmsMarginBonusDb: Float,
        val startHoldBonusMs: Long
    ) {
        NORMAL(
            id = "normal",
            displayName = "Normal",
            idleProbBoost = 0.0f,
            speakingProbBoost = 0.0f,
            rmsMarginBonusDb = 0.0f,
            startHoldBonusMs = 0L
        ),
        STRONG(
            id = "strong",
            displayName = "Strong",
            idleProbBoost = 0.08f,
            speakingProbBoost = 0.05f,
            rmsMarginBonusDb = 2.5f,
            startHoldBonusMs = 60L
        );

        companion object {
            fun fromId(raw: String?): NoiseFilterStrength =
                entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: NORMAL
        }
    }

    // --- Audio Capture & Playback Geometry ---
    const val MIC_SAMPLE_RATE = 16_000
    const val PLAYBACK_SAMPLE_RATE = 24_000
    /** Native 24 kHz media playback rate avoids triggering HAL voip_rx ducking on external apps like Reels. */
    const val PLAYBACK_OUTPUT_SAMPLE_RATE = 24_000
    const val FRAME_DURATION_MS = 20
    const val SAMPLES_PER_FRAME = 320 // 16kHz * 20ms
    const val FRAME_BYTES = 640 // 320 samples * 2 bytes (PCM16 mono)
    // 300ms pre-roll keeps clipped first syllables from being dropped (spec: 300-500ms).
    const val PRE_ROLL_MS = 300
    const val PRE_ROLL_FRAMES = PRE_ROLL_MS / FRAME_DURATION_MS // 15 frames
    const val CAPTURE_RING_CAPACITY_FRAMES = 100 // 2 seconds safety ring buffer

    // --- Local VAD & Ambient Noise Gating ---
    // Entry stays at the proven 0.60 bar so broadband bursts (cough/clatter, DSP prob ~0.1-0.55)
    // cannot accumulate onset frames into a false turn; the lower exit threshold only sustains a
    // turn that genuinely voiced speech (prob ~0.9) already opened. The effective entry is still
    // capped at 0.88 by the low-SNR penalty path, so quiet confident speech is unaffected.
    const val SPEECH_PROB_THRESHOLD_IDLE = 0.60f
    const val SPEECH_PROB_THRESHOLD_IDLE_EXIT = 0.36f
    const val SPEECH_PROB_THRESHOLD_WHILE_SPEAKING = 0.68f
    const val SPEECH_PROB_THRESHOLD_WHILE_SPEAKING_EXIT = 0.56f
    // Fast idle onset (~140ms = 7 frames) keeps short Hindi commands responsive while still
    // rejecting brief clicks/pops (< 140ms).
    const val MIN_SPEECH_MS_TO_START_TURN = 140L
    // Short verified words ("haan", "ruko", "chup") use a lighter speaker segment requirement.
    const val SHORT_COMMAND_MIN_SPEECH_MS = 140L
    const val SPEAKER_SHORT_WORD_MIN_SEGMENT_MS = 200L
    // Local fallback barge-in confirm (only gates streaming/interrupt after local + owner confirm).
    const val MIN_SPEECH_MS_TO_BARGE_IN = 260L
    // Sustained speech needed before interrupting; adaptive loudspeaker path uses 220ms
    // (11 frames total, 7 past entry) to eliminate self-stutter on loud phone speakers.
    const val BARGE_IN_CONFIRM_MS = 380L
    const val BARGE_IN_CONFIRM_ADAPTIVE_MS = 220L
    const val BARGE_IN_CONFIRM_SPEAKER_LOCK_MS = 440L
    // After an interrupt, ignore further barge-in evaluation briefly so the same noise burst
    // or echo cannot re-trigger a second cut-off.
    const val BARGE_IN_COOLDOWN_MS = 700L
    // After a rejected pending barge-in (e.g. loudspeaker echo), cool down briefly so
    // playback does not rapidly flicker ducked -> rejected -> ducked.
    const val BARGE_IN_REJECT_COOLDOWN_MS = 350L
    // While Aura's own audio is playing on loudspeaker (no headset), raise barge-in bar to
    // reject speaker echo / nearby TV bleed reliably.
    const val ASSISTANT_ECHO_GUARD_PROB_BONUS = 0.12f
    const val ASSISTANT_ECHO_GUARD_MARGIN_DB = 3.0f
    // Configurable ~800ms silence end-of-turn (see JarvisPreferences.voiceSilenceDurationMs).
    const val END_OF_SPEECH_SILENCE_MS = 800L
    const val MIN_END_OF_SPEECH_SILENCE_MS = 500L
    const val MAX_END_OF_SPEECH_SILENCE_MS = 1600L
    const val RMS_MARGIN_OVER_NOISE_FLOOR_DB = 7.0f
    const val INITIAL_NOISE_FLOOR_DB = -52.0f
    const val MIN_NOISE_FLOOR_DB = -72.0f
    const val MAX_NOISE_FLOOR_DB = -30.0f
    const val NOISE_FLOOR_EMA_ALPHA = 0.04f
    // Soft SNR cue: when SNR drops below the target margin, raise the required VAD probability
    // smoothly so steady misclassified ambient noise closes cleanly, while confident speech
    // (high VAD probability) still opens and sustains a turn even with a raised floor.
    const val VAD_LOW_SNR_PROB_PENALTY_MAX = 0.45f
    const val VAD_LOW_SNR_HYSTERESIS_MIN = 0.03f
    // Ambient-hold closure: sustained frames that are both low-confidence (prob below the
    // confident-speech bar) and near the adapted noise floor (SNR < 2 dB) cannot hold a turn
    // open forever. Per-frame RMS jitter around the floor otherwise keeps flipping the soft
    // SNR penalty and resetting the 800ms silence tail indefinitely. Confident voiced speech
    // (prob >= 0.90) never accumulates hold time, so quiet genuine speech is unaffected.
    const val VAD_AMBIENT_HOLD_SNR_DB = 2.0f
    const val VAD_AMBIENT_HOLD_CLOSE_MS = 500L
    // Ambient noise can be misclassified as speech by the lightweight DSP VAD. Freeze upward
    // adaptation during genuine/confident speech and brief candidate/active turns; only allow
    // misclassified upward tracking after sustained low-confidence frames (NOISE_FLOOR_MISCLASSIFIED_CONFIRM_MS).
    const val NOISE_FLOOR_CONFIDENT_SPEECH_PROB = 0.90f
    const val NOISE_FLOOR_MISCLASSIFIED_CONFIRM_MS = 200L
    const val NOISE_FLOOR_MISCLASSIFIED_UP_ALPHA = 0.06f
    const val NOISE_FLOOR_CONFIDENT_SPEECH_ALPHA = 0.0f
    const val NOISE_FLOOR_DOWN_ALPHA = 0.005f
    const val NOISE_FLOOR_FAST_DOWN_ALPHA = 0.12f
    const val NOISE_FLOOR_QUIET_RESET_MS = 300L
    const val NOISE_FLOOR_QUIET_DROP_DB = 3.0f
    // Last-resort closure so persistent misclassified noise can never hold a turn open until
    // the 25s state watchdog fires and drops the utterance.
    const val MAX_ACTIVE_TURN_DURATION_MS = 12_000L
    // Very low silence sanity floors so quiet speech (-45..-35 dBFS and softer) is never rejected
    // solely for RMS; VAD probability is the primary detector.
    const val MIN_ABSOLUTE_SPEECH_RMS_DB = -68.0f
    const val SOFT_SPEECH_ABS_FLOOR_DB = -49.0f
    // Earbud / Bluetooth-mic near-field path: the mic sits millimeters from the mouth, so very quiet
    // speech must pass without loosening the phone-mic (far-field TV/room rejection) thresholds above.
    const val HEADSET_SOFT_SPEECH_ABS_FLOOR_DB = -64.0f
    const val HEADSET_MIN_ABSOLUTE_SPEECH_RMS_DB = -74.0f
    const val HEADSET_RMS_MARGIN_OVER_NOISE_FLOOR_DB = 3.0f
    const val HEADSET_INITIAL_NOISE_FLOOR_DB = -66.0f
    const val HEADSET_SOFT_SPEECH_TRIGGER_DB = -64.0f
    const val HEADSET_SOFT_BOOST_TARGET_RMS = 0.075f
    const val HEADSET_SOFT_BOOST_MAX_GAIN = 3.2f
    const val HEADSET_SOFT_BOOST_MIN_RMS = 0.00042f
    const val HEADSET_GATE_LOW_RMS_CUTOFF_DB = -62.0f
    const val CLASS_A_BRIEF_SOUND_MAX_MS = 150L
    const val DIAGNOSTIC_VAD_LOG_INTERVAL_MS = 100L
    const val VAD_SAMPLE_LOG_INTERVAL_MS = 500L

    // --- Server Activity Detection Timing ---
    const val SERVER_VAD_PREFIX_PADDING_MS = 300
    const val SERVER_VAD_SILENCE_DURATION_MS = 550
    const val LOUDSPEAKER_AEDP_MS = 90L

    // --- Adaptive Echo-Aware Barge-In & Launch Guard (DeepX Jarvis parity) ---
    const val DEFAULT_BARGE_IN_RMS_THRESHOLD = 4800.0
    const val ADAPTIVE_BARGE_IN_FLOOR_RMS = 1400.0
    const val ADAPTIVE_ECHO_MARGIN = 2.45
    const val ADAPTIVE_LOUDSPEAKER_MAX_RMS = 5600.0
    const val ECHO_COUPLING_INITIAL = 0.26
    const val ECHO_COUPLING_MIN = 0.06
    const val ECHO_COUPLING_MAX = 0.55
    const val LAUNCH_AUDIO_GUARD_MS = 2200L
    const val LAUNCH_SPEECH_CONFIRM_CLEAR_MS = 450L
    const val LIVE_REPLY_DISCARD_MS = 1800L

    // --- Continuous Streaming Fast Pickup / Close ---
    const val CONTINUOUS_ONSET_FRAMES_NORMAL = 6
    const val CONTINUOUS_ONSET_FRAMES_STRONG = 9
    const val CONTINUOUS_SILENCE_CLOSE_FRAMES = 25 // 500ms at 20ms/frame

    // --- Optional Speaker Verification Gate (Per-Utterance Reset) ---
    const val SPEAKER_SIMILARITY_THRESHOLD = 0.65f
    const val SPEAKER_MIN_SEGMENT_MS = 260L
    const val OWNER_EARLY_VERIFY_MS = 320L // ~16 frames (EARLY_VERIFICATION_FRAMES parity)
    const val OWNER_VERIFY_WINDOW_MS = 800L // 2-stage: 320ms -> 800ms
    const val OWNER_SESSION_LEASE_MS = 0L // No cross-utterance lease reuse; verify every utterance
    const val SPEAKER_ENROLL_REQUIRED_PHRASES = 3
    const val SPEAKER_PROXIMITY_MARGIN_DB = 9.0f

    // --- Barge-In & Sentence Resume ---
    // Gentle candidate duck only (never the old 30% dip that pumped volume up/down).
    // Confirmed interruption stops playback outright via fade+flush.
    const val BARGE_IN_DUCK_GAIN = 0.68f
    const val FULL_PLAYBACK_GAIN = 1.0f
    const val BARGE_IN_PENDING_TIMEOUT_MS = 400L
    const val BARGE_IN_STOP_DEADLINE_MS = 250L
    const val PLAYBACK_FADE_OUT_MS = 30L
    const val PLAYBACK_DUCK_RAMP_MS = 40L
    const val PLAYBACK_RESTORE_RAMP_MS = 60L

    // --- Playback Level Normalizer (slow AGC + soft limiter, prevents level pumping) ---
    const val PLAYBACK_TARGET_RMS = 0.12f
    const val PLAYBACK_AGC_MIN_GAIN = 0.55f
    const val PLAYBACK_AGC_MAX_GAIN = 1.9f
    const val BACKCHANNEL_MAX_DURATION_MS = 1200L
    const val OFFER_RESUME_AFTER_INTERRUPT = true
    const val PLAYBACK_RESUME_TAIL_HOLD_MS = 180L

    val BACKCHANNEL_PHRASES = setOf(
        "hmm", "hm", "hmmm", "hmmmm", "mm", "mmm",
        "haan", "han", "ha", "haa", "haah",
        "ok", "okay", "k",
        "theek hai", "thik hai", "theek", "thik",
        "accha", "achha", "achchha", "acha",
        "ji", "uh huh", "uh-huh", "mm-hmm"
    )

    // --- Notification Pipeline ---
    const val NOTIF_BATCH_DEBOUNCE_MS = 1500L
    const val NOTIF_BATCH_MAX_WAIT_MS = 4000L
    const val NOTIF_SUMMARY_THRESHOLD = 2       // was 4
    const val NOTIF_MAX_CHARS = 600             // was 250
    const val NOTIF_INTER_ITEM_PAUSE_MS = 500L
    const val NOTIF_USER_QUIET_GAP_MS = 1200L
    const val NOTIF_MAX_QUEUE_SIZE = 32
    const val NOTIF_TTL_MS = 180_000L

    // --- Screen Verification & Action Execution ---
    const val SCREEN_STABILITY_QUIET_MS = 300L
    const val SCREEN_STABILITY_MAX_WAIT_MS = 2000L
    const val ACTION_POSTCHECK_WAIT_MS = 2000L
    const val ACTION_POSTCHECK_POLL_INTERVAL_MS = 120L
    const val ACTION_MAX_RETRIES = 2
    const val ACTION_MAX_VISIBLE_NODES = 300
    const val ACTION_CONFIRMATION_TIMEOUT_MS = 120_000L

    // --- State Machine Watchdog Timeouts (Fallback safely to LISTENING) ---
    const val STATE_TIMEOUT_USER_SPEAKING_MS = 25_000L
    const val STATE_TIMEOUT_PROCESSING_MS = 6_500L
    // While a tool/action is running, PROCESSING must not fall back to LISTENING mid-work.
    const val STATE_TIMEOUT_PROCESSING_ACTION_MS = 30_000L
    const val STATE_TIMEOUT_SPEAKING_MS = 120_000L
    const val STATE_TIMEOUT_BARGE_IN_PENDING_MS = 500L
    const val STATE_TIMEOUT_NOTIFICATION_READOUT_MS = 45_000L

    // --- WebSocket & Reconnect ---
    const val SESSION_RECONNECT_MAX_ATTEMPTS = 5
    const val SESSION_RECONNECT_BASE_DELAY_MS = 1000L

    // --- Music Ducking & Verified Assistant Turn Safeguard (Option B) ---
    const val SAFE_DUCK_DELAY_MS = 10_000L
    const val MUSIC_DUCK_TARGET_RATIO = 0.12f
    const val MUSIC_DUCK_RAMP_STEPS = 4
    const val MUSIC_DUCK_RAMP_STEP_MS = 25L
}
