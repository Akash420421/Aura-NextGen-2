package com.example.gemini.data.jarvis

import android.content.Context
import android.content.SharedPreferences
import com.example.gemini.data.live.VoiceConfig
import com.example.gemini.domain.model.AgentKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Settings and bookkeeping of Jarvis (the hands-free voice mode). Everything is off until the user turns Jarvis on in
 * Settings → Jarvis. Values are read from any thread; every one is a StateFlow so the settings screen stays live.
 */
object JarvisPreferences {
    private var sp: SharedPreferences? = null

    /** One persisted value with a live flow. */
    class Pref<T : Any>(val key: String, val default: T) {
        val flow = MutableStateFlow(default)
        val state: StateFlow<T> get() = flow
        val value: T get() = flow.value

        fun set(v: T) {
            flow.value = v
            val e = sp?.edit() ?: return
            when (v) {
                is Boolean -> e.putBoolean(key, v)
                is Int -> e.putInt(key, v)
                is Long -> e.putLong(key, v)
                is Float -> e.putFloat(key, v)
                is String -> e.putString(key, v)
                else -> {}
            }
            e.apply()
        }

        @Suppress("UNCHECKED_CAST")
        internal fun load(p: SharedPreferences) {
            val d = default
            flow.value = when (d) {
                is Boolean -> p.getBoolean(key, d)
                is Int -> p.getInt(key, d)
                is Long -> p.getLong(key, d)
                is Float -> p.getFloat(key, d)
                is String -> p.getString(key, d) ?: d
                else -> d
            } as T
        }
    }

    private val all = mutableListOf<Pref<*>>()
    private fun <T : Any> pref(key: String, default: T): Pref<T> = Pref(key, default).also { all += it }

    // ---- master switch and agent
    /** Jarvis is available (the Jarvis chip, the MCP server and the voice controls are active). */
    val enabled = pref("enabled", false)
    /**
     * Reversible kill-switch for the Antigravity/Codex Voice Call stack (AgyVoiceCall).
     * Enabled by default so Live Calling Mode works seamlessly; set false only to pause it.
     */
    val legacyVoiceCallEnabled = pref("legacy_voice_call_enabled", true)
    /**
     * The voice side of Jarvis: the floating button, the microphone, the wake phrase and replies read out loud. Off =
     * "chat only": Jarvis works only in the Jarvis chats the user opens from the chat list, silently.
     */
    val voiceAssistant = pref("voice_assistant", true)
    /** "CLAUDE", "AGY", "OPENCODE" or "CODEX": which agent runs the hidden Jarvis chat; blank until the user picks one. */
    val agent = pref("agent", "")
    /** Model of the Jarvis chat; blank = the agent's default. */
    val modelId = pref("model_id", "")

    // ---- chat rotation (all manual-first: 0 / off means never)
    /** Start a fresh Jarvis chat after this many idle minutes (0 = never). */
    val rotateIdleMinutes = pref("rotate_idle_min", 0)
    /** Start a fresh Jarvis chat after this many messages (0 = never). */
    val rotateMaxMessages = pref("rotate_max_msgs", 0)
    /** A new Jarvis chat starts with the Jarvis memory note and a short recap. */
    val carryOver = pref("carry_over", true)
    /** The note Jarvis keeps across chats (jarvis_memory_write). */
    val memory = pref("memory", "")

    // ---- Gemini Live Voice Engine (Next-Gen duplex real-time mode)
    val liveApiKey = pref("live_api_key", "")
    val liveModel = pref("live_model", "models/gemini-3.8-live")
    val liveVoice = pref("live_voice", "Charon")
    /** Optional Google Maps Places/Directions REST API key for Voice Mode navigation. */
    val mapsApiKey = pref("maps_api_key", "")
    val permanentMaleVoice = pref("permanent_male_voice", false)
    /** Dynamic auto-sensitivity adjusts voice pickup threshold from room ambient noise floor. */
    val micDynamicSensitivity = pref("mic_dynamic_sensitivity", true)
    /** User-adjustable mic sensitivity scale: 0f = strict (noisy crowd), 0.72f = Part 7 responsive default, 1f = max sensitive. */
    val micSensitivityLevel = pref("mic_sensitivity_level", 0.72f)
    /** Custom user-editable Voice Agent system prompt merged cleanly into AuraVoicePromptProfile. */
    val customVoicePrompt = pref("custom_voice_prompt", "")
    /** Runtime Chrome Exam / Quiz Read-Only Lock ('click mat kar'): blocks all option/Next clicks while true. */
    val quizReadOnlyMode = pref("quiz_read_only_mode", false)
    /** Local VAD noise gating preset: "normal" (Part 7 responsive default) or "strong". */
    val noiseFilterStrength = pref("noise_filter_strength", "normal")
    /** Speaker verification gate (disabled by default for frictionless natural voice pickup). */
    val respondOnlyToMyVoice = pref("respond_only_to_my_voice", false)
    /** Serialized normalized voiceprint embedding vector enrolled by user. */
    val enrolledVoiceEmbedding = pref("enrolled_voice_embedding", "")
    /** Lock-screen notification privacy toggle (default OFF: hides sensitive body/OTP while locked). */
    val readPrivateNotifications = pref("read_private_notifications", false)
    /** Offer "Pichhli baat poori karun?" after interrupting an informational/notification turn. */
    val offerResumeAfterInterrupt = pref("offer_resume_after_interrupt", false)
    /** Comma-separated package names excluded from notification readout. */
    val excludedNotificationApps = pref("excluded_notification_apps", "")
    /** Optional Instagram/Facebook/Snapchat sponsored reels + Instagram feed/browser auto-skip. */
    val autoSkipAdReels = pref("auto_skip_ad_reels", true)
    /** YouTube native app, Chrome YouTube, in-app browser Skip Ad & YouTube Shorts ad auto-skip. */
    val autoSkipYouTubeAds = pref("auto_skip_youtube_ads", true)
    /** Optional offline Hindi/Hinglish TinyASR local transcript truth aid (default ON when model ready). */
    val tinyAsrOfflineEnabled = pref("tiny_asr_offline_enabled", true)
    /** Debug-build only live VAD/state pill visibility toggle (default OFF). */
    val showVoiceDebugOverlay = pref("show_voice_debug_overlay", false)

    // ---- voice output
    /** "gemini" (Gemini Live voice — the same human voice as the Voice tab), "deepgram" (Deepgram Aura TTS), "android" (device TTS), "google_cloud" or "openai". */
    val ttsEngine = pref("tts_engine", "gemini")
    /** One-time migration: old installs stored "deepgram" as the default; they move to the Gemini voice unless they set their own Deepgram key. */
    val ttsEngineDefaultMigrated = pref("tts_engine_default_migrated_v1", false)
    val ttsVoice = pref("tts_voice", "Charon")
    val ttsLanguage = pref("tts_language", "")
    val ttsRate = pref("tts_rate", 1.0f)
    val ttsPitch = pref("tts_pitch", 1.0f)
    val ttsApiKey = pref("tts_api_key", "")
    /** Dedicated Deepgram API key so it never gets overwritten when switching engines. */
    val deepgramApiKey = pref("deepgram_api_key", "bffb3813de6410a2f0970e12b42a6dc5c221026b")
    val ttsBaseUrl = pref("tts_base_url", "")
    val ttsModel = pref("tts_model", "models/gemini-3.8-live")
    /** Floating draggable orb overlay inside the app (hidden by default to keep Chat & Voice screens clean). */
    val floatingOrbEnabled = pref("floating_orb_enabled", false)
    /** One-time migration: force-hides the small floating Jarvis orb for installs that had previously turned it on. */
    val floatingOrbHiddenMigrated = pref("floating_orb_hidden_migrated_v1", false)
    /** Jarvis says short progress updates while it works. */
    val speakProgress = pref("speak_progress", false)
    /** Background firm double-shake gesture to wake Aura Voice even in background. */
    val shakeToWake = pref("shake_to_wake", false)
    /** Plan-First Browser control: generate ordered step plan before browser execution. */
    val browserPlanFirst = pref("browser_plan_first", true)
    /** Connectors toggles for device location and calendar access. */
    val locationConnectorEnabled = pref("location_connector_enabled", true)
    val calendarConnectorEnabled = pref("calendar_connector_enabled", true)
    /** Quiet mode: Jarvis shows its answers on the card instead of saying them (meetings, night). */
    val quietMode = pref("quiet_mode", false)

    // ---- personality and the user's own notes (sent with the first message of every Jarvis chat)
    /**
     * Whom Aura/Jarvis speaks as: "male" (default), "female", or "neutral".
     * Decides masculine Hindi/Bhojpuri/Nepali grammar ("kar raha hoon" vs "kar rahi hoon").
     */
    val persona = pref("persona", "male")
    /** What the user wants Jarvis to know: what to call them, language, context, standing instructions. */
    val aboutUser = pref("about_user", "")
    /** "<chat id>|<hash>": the chat that already knows the current persona and notes. */
    val profileSentFor = pref("profile_sent_for", "")

    // ---- voice input
    /** "auto" (the Jarvis agent's own dictation), "claude", "agy" or "android". */
    val sttEngine = pref("stt_engine", "auto")
    val sttLanguage = pref("stt_language", "en")
    /** How long a pause ends your sentence. */
    val silenceMs = pref("silence_ms", 1500)
    /** "push" (button only) or "phrase" (say the wake phrase while hands-free is on). */
    val hotword = pref("hotword", "push")
    /** One or more wake phrases, separated by commas ("Jago Jarvis, ok jarvis"). */
    val wakePhrase = pref("wake_phrase", "Jago Jarvis")
    /** "phrase" (the whole phrase must be heard) or "name" (the name alone, e.g. "Jarvis, …", wakes it). */
    val wakeMatch = pref("wake_match", "phrase")
    /** Old on/off switch of follow-up listening; replaced by [listenAfter], kept so old settings still load. */
    val conversationMode = pref("conversation_mode", true)
    /**
     * Opening the microphone after Jarvis spoke: "auto" (when Jarvis expects an answer: the model decides with
     * jarvis_speak listen_after, and a question always counts), "always" (after every answer while you are talking to
     * it) or "never" (only jarvis_ask still listens).
     */
    val listenAfter = pref("listen_after", "always")
    /** How long the microphone waits for a reply after Jarvis spoke; no word at all in this time closes it (seconds). */
    val followUpSeconds = pref("follow_up_s", 8)
    /**
     * Send by itself when you pause.
     */
    val autoSend = pref("auto_send", true)
    /** How the pause is judged when [autoSend] is on: "smart" (longer when the sentence sounds unfinished) or "pause" (fixed). */
    val sendMode = pref("send_mode", "smart")
    /**
     * Answers to Jarvis' own questions: "same" (sent like everything else, by the send mode) or "auto" (sent after a pause
     * even when the send mode is manual). Decided once when the microphone opens: it never changes while you talk.
     */
    val answerSend = pref("answer_send", "same")
    /** Saying one of [sendPhrases] at the end sends at once (the phrase itself is not sent). */
    val sendPhrasesOn = pref("send_phrases_on", true)
    /** One phrase per line, the user's own (empty until they add some); see [JarvisPhrases] for when a phrase counts. */
    val sendPhrases = pref("send_phrases", "")
    /** Saying one of [cancelPhrases] at the end throws the capture away. */
    val cancelPhrasesOn = pref("cancel_phrases_on", true)
    val cancelPhrases = pref("cancel_phrases", "")

    // ---- voice shortcuts: said on their own (optionally with "Jarvis"), they act at once without a model turn.
    // All empty until the user adds phrases, so nothing fires by surprise.
    val cmdStop = pref("cmd_stop", "")
    val cmdBye = pref("cmd_bye", "")
    val cmdRepeat = pref("cmd_repeat", "")
    val cmdSlower = pref("cmd_slower", "")
    val cmdFaster = pref("cmd_faster", "")
    val cmdQuietOn = pref("cmd_quiet_on", "")
    val cmdQuietOff = pref("cmd_quiet_off", "")
    val cmdNewSession = pref("cmd_new_session", "")
    /** Busy behavior "smart": a message that starts with one of these interrupts Jarvis' running turn (empty: it waits). */
    val interruptPhrases = pref("interrupt_phrases", "")
    /** Longest single capture (seconds); what was heard is sent then. */
    val maxListenSeconds = pref("max_listen_s", 90)
    /**
     * Talking to other people near the phone: "off" (everything is for Jarvis), "smart" (the model ignores follow-ups that
     * were clearly said to someone else), "strict" (follow-ups must name Jarvis unless it just asked you something).
     */
    val sideTalk = pref("side_talk", "smart")
    /** Short tones when the microphone opens and closes. */
    val earcons = pref("earcons", true)
    /** You speak while Jarvis is still working: "queue" (wait), "interrupt" (stop it and send), "smart" (your interrupt phrases interrupt). */
    val busyBehavior = pref("busy_behavior", "smart")
    /** The headset / Bluetooth button talks (one press) and stops (two presses) while hands-free is on. */
    val headsetButton = pref("headset_button", true)
    /** Live context (screen, project, chats, tasks) goes with every message so Jarvis rarely has to look it up. */
    val contextInPrompt = pref("context_in_prompt", true)

    // ---- permissions
    /** "ask_each", "auto_readonly", "auto_except_risky" or "auto_all". */
    val permissionPolicy = pref("permission_policy", "ask_each")
    /** Jarvis may change app settings (jarvis_set_setting). Off keeps it read-only. */
    val allowSettingChanges = pref("allow_setting_changes", false)

    // ---- announcements (all off until the user asks)
    /** Say "<chat> is done, please check it" when any chat finishes working. */
    val announceDone = pref("announce_done", false)
    /** Skip the announcement for the chat the user is looking at. */
    val announceOffscreenOnly = pref("announce_offscreen_only", true)
    /** Also read the first sentence of the chat's last reply. */
    val announceSummary = pref("announce_summary", false)
    /** Warn once per window when the 5-hour usage is nearly used up. */
    val announceUsageLow = pref("announce_usage_low", false)

    // ---- manager (tasks Jarvis runs in their own chats)
    /** Task news (done, failed, stuck, questions): "model" (Jarvis reads it and decides what to say or do) or "speak" (just announce). */
    val eventRouting = pref("event_routing", "model")
    /** Approvals inside tasks: "policy" (the approval rules below, asking you by voice) or "jarvis" (Jarvis decides from the task's goal; risky ones still ask you). */
    val taskApprovals = pref("task_approvals", "jarvis")
    /** Tell Jarvis when a running task shows no progress for this many minutes (0 = never). */
    val stallMinutes = pref("stall_minutes", 5)

    // ---- command center (Jarvis text chats, missions, teams)
    /** New Jarvis text chats read their replies out loud. */
    val managerSpeakDefault = pref("manager_speak_default", false)
    /**
     * A Jarvis chat that sleeps or polls while it waits for its tasks: "interrupt" (stop that turn and hand it the news),
     * "remind" (only a stern reminder in the next message) or "off".
     */
    val waitGuard = pref("wait_guard", "interrupt")
    /** Autopilot: how often an unfinished mission is nudged without progress before autopilot pauses itself. */
    val autopilotMaxNudges = pref("autopilot_max_nudges", 8)
    /** News that comes in within this time is sent to Jarvis together, in one message (milliseconds). */
    val eventBatchMs = pref("event_batch_ms", 2000)
    /** The agent of the last Jarvis text chat the user opened (the next one starts with it); blank: Jarvis' agent. */
    val textChatAgent = pref("text_chat_agent", "")
    /** Jarvis chats in the chat list's other tabs too: "none" (hidden from main tabs), "text" (user Jarvis text chats) or "all". */
    val jarvisInAll = pref("jarvis_in_all", "none")
    /** Quick switches shown in the Jarvis panel, in order (ids of [com.example.gemini.ui.jarvis.QuickSwitch]). */
    val quickPins = pref("quick_pins", "handsfree,voice,send,pause,answers,screen")

    // ---- look
    /** "floating" orb or "fullscreen" overlay. */
    val orbStyle = pref("orb_style", "floating")
    /** Size of the orb while Jarvis is idle: "tiny", "small", "normal" or "hidden" (only shown while active). */
    val orbSize = pref("orb_size", "small")
    /** Edge the orb rests on ("left" / "right") and its height (0 = top, 1 = bottom). */
    val orbSide = pref("orb_side", "right")
    val orbY = pref("orb_y", 0.78f)
    /** Keep the screen on: "off", "active" (while Jarvis listens, works, speaks or a task runs) or "always" (while Jarvis is on). */
    val keepScreenOn = pref("keep_screen_on", "always")
    val haptics = pref("haptics", true)
    /** The user's own picture instead of the robot face ([JarvisAvatar]); off = the robot. The pictures stay when off. */
    val avatarEnabled = pref("avatar_enabled", false)
    val showTranscript = pref("show_transcript", true)
    /** A small card shows what Jarvis is doing while it works. */
    val showActivity = pref("show_activity", true)

    // ---- Part 7 Vosk 128-d Owner Voice Match & soft-speech controls
    /** Serialized JSON array of 128-d x-vector float arrays (up to 3 enrollment samples). */
    val ownerVoiceSamplesJson = pref("owner_voice_samples_json", "")
    /** Cosine distance threshold: Strict = 0.55, Balanced = 0.68, Relaxed = 0.80. */
    val ownerVoiceThreshold = pref("owner_voice_threshold", 0.68f)
    /** Preset id: "strict", "balanced", "relaxed". */
    val ownerVoiceSensitivityPreset = pref("owner_voice_sensitivity_preset", "balanced")
    /** Boosts soft / whisper-quiet close-mic speech while keeping non-speech noise suppressed. */
    val softSpeechBoostEnabled = pref("soft_speech_boost_enabled", true)
    /** Uses offline Vosk SpeechService + SpeakerModel for wake phrase standby when enabled. */
    val voskWakeWordEnabled = pref("vosk_wake_word_enabled", true)
    /** Configurable end-of-turn silence duration for live VAD (500..1600ms, default 800ms). */
    val voiceSilenceDurationMs = pref("voice_silence_duration_ms", 800)
    /** Current focused conversation target/rule (empty = answer everyone). */
    val voiceFocusTarget = pref("voice_focus_target", "")
    val voiceFocusRule = pref("voice_focus_rule", "")
    /** Optional backend endpoint that issues short-lived Gemini Live ephemeral tokens (never embed key in APK). */
    val liveTokenEndpoint = pref("live_token_endpoint", "")
    /** Strict owner voice gate flag (default OFF to avoid false owner rejections on soft/short utterances). */
    val voiceStrictOwnerGate = pref("voice_strict_owner_gate_v2", false)
    /** Enables gate/barge-in/notification/latency counters in VoiceDiagnostics. */
    val voiceDebugMetrics = pref("voice_debug_metrics", false)

    const val KEY_VOICE_DEFAULTS_MIGRATION_VERSION = "voice_defaults_migration_version"
    const val VOICE_DEFAULTS_MIGRATION_VERSION = 3
    const val KEY_AUTO_SKIP_DEFAULTS_MIGRATION_VERSION = "auto_skip_defaults_migration_version"
    const val AUTO_SKIP_DEFAULTS_MIGRATION_VERSION = 1

    // ---- state kept between launches
    /** Hands-free mode (microphone service) was switched on. */
    val handsFree = pref("hands_free", false)
    val currentChatId = pref("chat_id", "")
    val currentChatAgent = pref("chat_agent", AgentKind.CLAUDE.name)
    val currentChatMessages = pref("chat_msgs", 0)
    val lastActivityAt = pref("last_activity", 0L)
    val setupSkillInstalled = pref("skill_installed", "")
    /** "<chat id>|<guide version>": the chat that already got the full Jarvis guide (boot message). */
    val bootSentFor = pref("boot_sent_for", "")

    // ---- #18 WhatsApp Notification Auto-Reply (Smart Confirm Mode default)
    /** Master switch for listening to incoming WhatsApp notifications. */
    val waAutoReplyEnabled = pref("wa_auto_reply_enabled", true)
    /** When false (default), Aura enters Smart Confirm Mode and asks/confirms before replying. When true, verified saved contacts in 1:1 chats get Direct Auto-Reply. */
    val waDirectSavedContacts = pref("wa_direct_saved_contacts", false)
    /** Use Gemini quick draft when possible; falls back to contextual Hinglish template offline. */
    val waAutoReplyAiDraft = pref("wa_auto_reply_ai_draft", true)
    /** Default fallback reply template used when offline or API key is missing. */
    val waAutoReplyTemplate = pref("wa_auto_reply_template", "Abhi busy hoon, thodi der mein baat karta hoon.")
    /** When true, Aura only handles WhatsApp messages whose sender or group matches [waAllowedContacts]. */
    val waOnlyAllowedContacts = pref("wa_only_allowed_contacts", false)
    /** Newline- or comma-separated allowlist of contact names, phone numbers, or group names. */
    val waAllowedContacts = pref("wa_allowed_contacts", "")

    private val _chatIds = MutableStateFlow<Set<String>>(emptySet())
    /** Ids of every chat Jarvis ever opened (they are listed under the Jarvis filter, not in the normal lists). */
    val chatIds: StateFlow<Set<String>> get() = _chatIds

    @Synchronized
    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
        sp = p
        all.forEach { it.load(p) }
        applyVoiceDefaultsMigrationIfNeeded(p, context.applicationContext)
        applyAutoSkipDefaultsMigrationIfNeeded(p)
        _chatIds.value = p.getStringSet("chat_ids", emptySet())?.toSet().orEmpty()
        // Automatic migration & cleanup for active reliable models and valid keys
        if (deepgramApiKey.value.startsWith("AIzaSy") || deepgramApiKey.value.isBlank()) {
            deepgramApiKey.set("bffb3813de6410a2f0970e12b42a6dc5c221026b")
        }
        if (ttsModel.value.contains("1.5") || ttsModel.value.isBlank()) {
            ttsModel.set("models/gemini-3.8-live")
        }
        if (liveModel.value.contains("1.5") || liveModel.value.isBlank()) {
            liveModel.set("models/gemini-3.8-live")
        }
        // One-time migration: move legacy default "deepgram" installs to Gemini Live human voice
        // (unless the user saved their own custom Deepgram key).
        if (!ttsEngineDefaultMigrated.value) {
            val savedDgKey = deepgramApiKey.value.trim()
            val isLegacyBundledDgKey = savedDgKey.isBlank() ||
                savedDgKey.startsWith("AIzaSy") ||
                savedDgKey == deepgramApiKey.default
            if (ttsEngine.value == "deepgram" && isLegacyBundledDgKey) {
                ttsEngine.set("gemini")
            }
            ttsEngineDefaultMigrated.set(true)
        }
        // One-time migration: hide the small floating Jarvis orb so Chat & Voice screens stay clean.
        if (!floatingOrbHiddenMigrated.value) {
            floatingOrbEnabled.set(false)
            floatingOrbHiddenMigrated.set(true)
        }
        if (permanentMaleVoice.value) {
            if (persona.value.equals("female", ignoreCase = true) || persona.value.equals("neutral", ignoreCase = true)) {
                permanentMaleVoice.set(false)
            } else {
                val resolvedMale = com.example.gemini.data.live.GeminiConstants.resolveLiveVoice(liveVoice.value, enforcePermanentMale = true)
                if (liveVoice.value != resolvedMale) {
                    liveVoice.set(resolvedMale)
                }
                if (ttsVoice.value == "aura-asteria-en" || ttsVoice.value == "Puck" ||
                    ttsVoice.value in com.example.gemini.data.live.GeminiConstants.FEMALE_VOICES
                ) {
                    ttsVoice.set(resolvedMale)
                }
                if (persona.value != "male") {
                    persona.set("male")
                }
            }
        }
        // #24 Lock optimal Jarvis Manager defaults cleanly since Tasks UI is hidden
        if (eventRouting.value != "model") eventRouting.set("model")
        if (taskApprovals.value != "jarvis") taskApprovals.set("jarvis")
        if (stallMinutes.value == 0 || stallMinutes.value > 5) stallMinutes.set(5)
        if (waitGuard.value != "interrupt") waitGuard.set("interrupt")
        if (autopilotMaxNudges.value < 8) autopilotMaxNudges.set(8)
        if (!carryOver.value) carryOver.set(true)
        if (!contextInPrompt.value) contextInPrompt.set(true)
        JarvisAvatar.init(context)
    }

    internal fun initForTest(p: SharedPreferences) {
        sp = p
        all.forEach { it.load(p) }
        applyVoiceDefaultsMigrationIfNeeded(p, context = null)
        applyAutoSkipDefaultsMigrationIfNeeded(p)
    }

    internal fun resetForTest() {
        sp = null
    }

    /**
     * One-time defaults migration for existing installs without overriding future manual user edits.
     */
    internal fun applyVoiceDefaultsMigrationIfNeeded(
        p: SharedPreferences,
        context: Context? = null
    ): Boolean {
        val currentVersion = p.getInt(KEY_VOICE_DEFAULTS_MIGRATION_VERSION, 0)
        if (currentVersion >= VOICE_DEFAULTS_MIGRATION_VERSION) return false

        liveModel.set("models/gemini-3.8-live")
        if (liveVoice.value.isBlank()) {
            liveVoice.set("Charon")
        }
        permanentMaleVoice.set(false)
        respondOnlyToMyVoice.set(false)
        voiceStrictOwnerGate.set(false)
        ownerVoiceThreshold.set(0.68f)
        ownerVoiceSensitivityPreset.set("balanced")
        micDynamicSensitivity.set(true)
        micSensitivityLevel.set(0.72f)
        noiseFilterStrength.set("normal")
        softSpeechBoostEnabled.set(true)
        voskWakeWordEnabled.set(true)
        if (wakePhrase.value.isBlank() || wakePhrase.value.equals("hey jarvis", ignoreCase = true) ||
            wakePhrase.value.equals("hey aura", ignoreCase = true)
        ) {
            wakePhrase.set("Jago Jarvis")
        }
        voiceSilenceDurationMs.set(
            voiceSilenceDurationMs.value.coerceIn(
                VoiceConfig.MIN_END_OF_SPEECH_SILENCE_MS.toInt(),
                VoiceConfig.MAX_END_OF_SPEECH_SILENCE_MS.toInt()
            )
        )
        offerResumeAfterInterrupt.set(false)
        showVoiceDebugOverlay.set(false)
        voiceDebugMetrics.set(false)
        autoSkipAdReels.set(true)
        autoSkipYouTubeAds.set(true)
        readPrivateNotifications.set(false)
        excludedNotificationApps.set("")

        if (context != null) {
            runCatching {
                com.example.gemini.data.voice.AgyVoicePreferences.init(context)
                val voiceSp = context.applicationContext.getSharedPreferences("agy_voice_call", Context.MODE_PRIVATE)
                val savedLang = voiceSp.getString("language", null)
                if (savedLang.isNullOrBlank() || savedLang == "hi-IN") {
                    com.example.gemini.data.voice.AgyVoicePreferences.setLanguage(
                        com.example.gemini.data.voice.AgyVoicePreferences.DEFAULT_LANGUAGE
                    )
                }
            }
        }

        p.edit().putInt(KEY_VOICE_DEFAULTS_MIGRATION_VERSION, VOICE_DEFAULTS_MIGRATION_VERSION).apply()
        return true
    }

    /**
     * One-time migration enabling YouTube & Instagram/Reels auto-skip once for existing installs
     * where the old removed toggle had left `auto_skip_ad_reels` saved as false. Subsequent user
     * changes always persist and are never overwritten.
     */
    internal fun applyAutoSkipDefaultsMigrationIfNeeded(p: SharedPreferences): Boolean {
        val currentVersion = p.getInt(KEY_AUTO_SKIP_DEFAULTS_MIGRATION_VERSION, 0)
        if (currentVersion >= AUTO_SKIP_DEFAULTS_MIGRATION_VERSION) return false
        autoSkipAdReels.set(true)
        autoSkipYouTubeAds.set(true)
        p.edit().putInt(KEY_AUTO_SKIP_DEFAULTS_MIGRATION_VERSION, AUTO_SKIP_DEFAULTS_MIGRATION_VERSION).apply()
        return true
    }

    @Synchronized
    fun addChatId(id: String) {
        if (id.isBlank() || id in _chatIds.value) return
        val next = _chatIds.value + id
        _chatIds.value = next
        sp?.edit()?.putStringSet("chat_ids", next)?.apply()
    }

    @Synchronized
    fun removeChatId(id: String) {
        val next = _chatIds.value - id
        _chatIds.value = next
        sp?.edit()?.putStringSet("chat_ids", next)?.apply()
    }

    /** The agent the user picked for Jarvis, or null when none was picked yet. */
    val agentKind: AgentKind?
        get() = AgentKind.fromStoredName(agent.value)

    fun isJarvisChat(id: String?): Boolean = id != null && id in _chatIds.value
}
