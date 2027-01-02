package com.example.gemini.data.live

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.gemini.data.jarvis.JarvisPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

enum class VoiceState {
    IDLE,
    LISTENING,
    USER_SPEAKING,
    PROCESSING,
    SPEAKING,
    SPEAKING_BARGE_IN_PENDING,
    NOTIFICATION_READOUT
}

interface VoiceAudioTransport {
    fun isSessionReady(): Boolean
    fun isManualActivityControl(): Boolean
    fun sendActivityStart()
    fun sendActivityEnd()
    fun sendAudioChunk(pcm16k: ByteArray)
    fun sendExactDirective(prompt: String, turnComplete: Boolean = true)
}

data class VoiceNotificationSpeechTask(
    val id: String,
    val summaryLabel: String,
    val promptForModel: String,
    val isSummaryPrompt: Boolean = false,
    val enqueuedAtMs: Long = 0L,
    val enqueuedAtEpoch: Long = -1L
)

data class VoiceUiCallbacks(
    val onStateVisualChanged: (state: VoiceState, isMuted: Boolean, isConnecting: Boolean) -> Unit,
    val onAmplitudeChanged: (Float) -> Unit,
    val onSpokenSentenceUpdated: (String) -> Unit,
    val onUserTurnStarted: () -> Unit,
    val onBargeInConfirmed: () -> Unit,
    val onMicPermissionOrHardwareError: (String) -> Unit,
    val isKeyboardVisible: () -> Boolean = { false },
    val onOwnerVoiceRejected: (String) -> Unit = {},
    val onFocusPausedChanged: (Boolean) -> Unit = {},
    val onPhoneCallEnded: () -> Unit = {}
)

/**
 * Single owner of the Aura Live audio session (Mic capture, Playback, Routing, AudioFocus,
 * Local VAD gating, Class A/B/C barge-in, timeouts, and FIFO notification readout).
 * All state transitions and audio mutations execute strictly sequentially on one dedicated thread.
 */
class VoiceSessionController(
    private val localVadGate: LocalVadGate = LocalVadGate(),
    private val speakerGate: SpeakerGate = DefaultSpeakerGate(),
    private val bargeInPolicy: BargeInPolicy = BargeInPolicy(speakerGate),
    private val pendingSpeechTracker: PendingSpeechTracker = PendingSpeechTracker(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val offerResumeProvider: () -> Boolean = { VoiceConfig.OFFER_RESUME_AFTER_INTERRUPT },
    private val softSpeechBoostProvider: () -> Boolean = { true },
    private val vadSettingsProvider: () -> Pair<Float, VoiceConfig.NoiseFilterStrength> = {
        0.72f to VoiceConfig.NoiseFilterStrength.NORMAL
    },
    private val strictOwnerGateProvider: () -> Boolean = { JarvisPreferences.voiceStrictOwnerGate.value }
) {
    sealed class VoiceEvent {
        data class StartSession(
            val context: Context,
            val transport: VoiceAudioTransport,
            val callbacks: VoiceUiCallbacks
        ) : VoiceEvent()

        data class StopSession(val reason: String) : VoiceEvent()
        data object SocketConnecting : VoiceEvent()
        data object SocketReady : VoiceEvent()
        data class SocketDisconnected(val isFatal: Boolean) : VoiceEvent()
        data class SetMuted(val muted: Boolean) : VoiceEvent()
        data class SetSilentStandby(val enabled: Boolean) : VoiceEvent()
        data class MicFrameCaptured(
            val pcm16k: ByteArray,
            val amplitude: Float,
            val freq: AudioFrequencyData
        ) : VoiceEvent()

        data class ModelAudioChunk(val pcm24k: ByteArray) : VoiceEvent()
        data class ModelTextChunk(val text: String) : VoiceEvent()
        data object ModelTurnComplete : VoiceEvent()
        data object ServerInterrupted : VoiceEvent()
        data class PlaybackStateChanged(val isPlaying: Boolean) : VoiceEvent()
        data object PlaybackCompleted : VoiceEvent()
        data class UserTranscript(val normalizedText: String, val rawText: String) : VoiceEvent()
        data class AudioFocusChanged(val focusState: HeadsetAudioRouter.AudioFocusState) : VoiceEvent()
        data class AudioRouteChanged(val routeInfo: HeadsetAudioRouter.AudioRouteInfo) : VoiceEvent()
        data class AudioEffectsChanged(val report: AudioEffectsReport) : VoiceEvent()
        data class ActionExecutionStateChanged(val running: Boolean, val actionName: String) : VoiceEvent()
        data class FlushPlaybackForAction(val reason: String) : VoiceEvent()
        data class LocalStopSpeaking(val reason: String) : VoiceEvent()
        data class EnqueueNotificationTask(val task: VoiceNotificationSpeechTask) : VoiceEvent()
        data class EnqueueSerializedDirective(
            val prompt: String,
            val turnComplete: Boolean,
            val isInformational: Boolean,
            val epoch: Long = -1L
        ) : VoiceEvent()

        /** Flush/cancel the current turn, playback, queued announcements and VAD state (deterministic commands). */
        data class CancelTurn(val reason: String) : VoiceEvent()

        data object PumpNotificationQueue : VoiceEvent()
        data class StateTimeout(val expectedState: VoiceState, val generation: Long) : VoiceEvent()
        /** Screen off / lock / unlock: re-assert call audio focus and the speaker route. */
        data class ReassertAudio(val reason: String) : VoiceEvent()
        /** Real cellular/SIM phone call started or ended: pause mic/playback cleanly and auto-resume. */
        data class PhoneCallStateChanged(val inPhoneCall: Boolean) : VoiceEvent()
        /** Model asked to skip this turn; if interrupted=true, finish the interrupted answer. */
        data class IgnoreInput(val reason: String, val interrupted: Boolean) : VoiceEvent()
        /** User said "aage bolo"/"continue": resume the interrupted answer from same point, else treat as normal transcript. */
        data class ResumeInterrupted(val normalizedText: String, val rawText: String) : VoiceEvent()
        /** Optional offline TinyASR transcript for the latest accepted user utterance. */
        data class LocalAsrTranscript(val text: String, val utteranceEpoch: Long) : VoiceEvent()
    }

    private val _state = MutableStateFlow(VoiceState.IDLE)
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private val sessionStateMachine = SessionStateMachine(clockMs = clockMs)
    /** Canonical 6-state source of truth shared with UI, notification and audio engine. */
    val sessionState: StateFlow<VoiceSessionState> = sessionStateMachine.state

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _aecUnavailableBanner = MutableStateFlow(false)
    val aecUnavailableBanner: StateFlow<Boolean> = _aecUnavailableBanner.asStateFlow()

    private var actorDispatcher: ExecutorCoroutineDispatcher? = null
    private var actorScope: CoroutineScope? = null
    private var eventChannel: Channel<VoiceEvent>? = null
    private var watchdogJob: Job? = null
    private var notifPumpJob: Job? = null
    private var focusRetryJob: Job? = null
    private var screenStateReceiver: BroadcastReceiver? = null
    private var sessionContext: Context? = null

    private val stateGeneration = AtomicLong(0L)

    private enum class SpeakerPreStreamState {
        IDLE,
        VERIFYING,
        ALLOWED,
        REJECTED
    }

    private val acousticFilter = NonSpeechAcousticFilter()
    private val launchAudioGuard = LaunchAudioGuard()
    private val liveReplyGate = LiveReplyGate()
    private val assistantTurnGate = AssistantTurnGate(safeDuckDelayMs = VoiceConfig.SAFE_DUCK_DELAY_MS)
    private var duckRequestedForCurrentTurn: Boolean = false
    private val localTinyAsrEngine = com.example.gemini.data.asr.tinyasr.TinyAsrEngine()
    private var localAsrScope: CoroutineScope? = null
    @Volatile
    private var localAsrJob: Job? = null
    private var lastAcceptedUtteranceEpoch: Long = 0L
    @Volatile
    private var lastPlaybackAmplitude: Float = 0f

    // Continuous streaming & 20s single-turn owner lease state (owned exclusively by actor thread):
    private var currentState: VoiceState = VoiceState.IDLE
    private var prePendingState: VoiceState = VoiceState.SPEAKING
    private var isConnecting: Boolean = false
    private var mutedByUser: Boolean = false
    private var silentStandby: Boolean = false
    private var pausedByFocusLoss: Boolean = false
    private var pausedByPhoneCall: Boolean = false
    private var phoneCallResumeJob: Job? = null
    private var isActionRunning: Boolean = false
    private var speakerPreStreamState: SpeakerPreStreamState = SpeakerPreStreamState.IDLE
    private var pendingSpeakerPreRoll: List<ByteArray> = emptyList()
    private val pendingSpeakerFrames = mutableListOf<ByteArray>()
    private var pendingSpeakerRmsSumDb: Double = 0.0
    private var pendingSpeakerFrameCount: Int = 0
    private var ownerStage1Tried: Boolean = false
    private var ownerVerifiedLeaseExpiresAtMs: Long = 0L
    private var continuousTurnRejected: Boolean = false
    private var continuousTurnVerified: Boolean = false
    private var continuousStreamedAnySpeech: Boolean = false
    private var continuousSilenceRunFrames: Int = 0
    private var continuousSpeechOnsetFrames: Int = 0
    private var continuousSpeechDipFrames: Int = 0
    private val continuousPreRollRing = ArrayDeque<ByteArray>(VoiceConfig.PRE_ROLL_FRAMES + 2)
    private var lastModelAudioEnqueueMs: Long = 0L
    private var lastModelAudioBurstStartMs: Long = 0L
    private var lastVadSummaryLogAtMs: Long = 0L
    // True once barge-in candidate frames were already streamed live during SPEAKING
    // (auto mode), so a later local confirm must not re-send them (duplicate onset).
    private var streamedFramesDuringAssistantTurn: Boolean = false

    private var transport: VoiceAudioTransport? = null
    private var uiCallbacks: VoiceUiCallbacks? = null
    private var audioRecorder: AudioRecorder? = null
    private var audioPlayer: AudioPlayer? = null
    private var headsetRouter: HeadsetAudioRouter? = null
    private var lastEffectsReport: AudioEffectsReport? = null
    private var lastRouteInfo: HeadsetAudioRouter.AudioRouteInfo? = null

    private var currentTurnIsNotificationReadout: Boolean = false
    private var bargeInTurnAwaitingTranscript: Boolean = false
    private var bargeInInterruptTimeMs: Long = 0L
    private var bargeInCapturedSpeechMs: Long = 0L
    private var bargeInCooldownUntilMs: Long = 0L
    private var speakerTurnRejected: Boolean = false
    private var pendingResumeAfterBackchannel: Boolean = false
    private var lastTurnEndedAtMs: Long = 0L
    private var lastUserSpeechEndedAtMs: Long = 0L
    private var awaitingFirstAudioAfterSpeech: Boolean = false
    private var sessionActive: Boolean = false
    private var userInteractionEpoch: Long = 0L

    private val spokenSentenceBuf = StringBuilder()
    private val notificationQueue = ArrayDeque<VoiceNotificationSpeechTask>()
    private val directiveQueue = ArrayDeque<VoiceEvent.EnqueueSerializedDirective>()

    fun ensureActorStarted() {
        if (actorScope != null && eventChannel != null) return
        val dispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "VoiceSessionControllerActor").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val channel = Channel<VoiceEvent>(Channel.UNLIMITED)
        actorDispatcher = dispatcher
        actorScope = scope
        eventChannel = channel

        scope.launch {
            for (event in channel) {
                if (!isActive) break
                runCatching {
                    handleEventOnActor(event)
                }.onFailure { err ->
                    VoiceDiagnostics.logVoice('E', "actor_event_error ${event::class.simpleName}: ${err.message}")
                    if (sessionActive && currentState != VoiceState.LISTENING) {
                        fallbackToListening("actor_exception_recovery")
                    }
                }
            }
        }
    }

    fun dispatch(event: VoiceEvent) {
        ensureActorStarted()
        eventChannel?.trySend(event)
    }

    fun startSession(
        context: Context,
        transport: VoiceAudioTransport,
        callbacks: VoiceUiCallbacks
    ) {
        VoiceDiagnostics.resetSessionCounters()
        syncPreferencesIntoGate()
        ensureActorStarted()
        dispatch(VoiceEvent.StartSession(context.applicationContext, transport, callbacks))
    }

    fun stopSession(reason: String = "user_requested") {
        dispatch(VoiceEvent.StopSession(reason))
    }

    fun notifyAppForegrounded() {
        dispatch(VoiceEvent.ReassertAudio("app_foregrounded"))
    }

    fun setMuted(muted: Boolean) {
        dispatch(VoiceEvent.SetMuted(muted))
    }

    fun setSilentStandby(enabled: Boolean) {
        dispatch(VoiceEvent.SetSilentStandby(enabled))
    }

    fun isPlaybackActive(): Boolean = audioPlayer?.isPlaying() == true
    fun isSilentStandby(): Boolean = silentStandby

    fun syncPreferencesIntoGate() {
        runCatching {
            val (sensitivity, strength) = vadSettingsProvider()
            localVadGate.sensitivityLevel = sensitivity
            localVadGate.noiseFilterStrength = strength
            localVadGate.endOfSpeechSilenceMs = JarvisPreferences.voiceSilenceDurationMs.value.toLong()
        }
    }

    fun wasLastTurnRejectedBySpeakerGate(): Boolean = speakerTurnRejected
    fun isOwnerVerificationPending(): Boolean =
        speakerGate.isEnabled &&
            speakerPreStreamState == SpeakerPreStreamState.VERIFYING

    fun clearQueuedNotifications() {
        notificationQueue.clear()
        VoiceDiagnostics.updateNotificationQueueSize(0)
    }

    fun flushPlaybackForAction(reason: String) {
        dispatch(VoiceEvent.FlushPlaybackForAction(reason))
    }

    /** Authorizes the next model turn triggered directly via WebSocket directives/user text sends. */
    fun authorizeNextAssistantTurn() {
        assistantTurnGate.onExplicitAuthorizedTurn()
    }

    /** Instantly stops Aura's current speech locally without ending the session or cancelling a task. */
    fun localStopSpeaking(reason: String = "voice_stop_phrase") {
        dispatch(VoiceEvent.LocalStopSpeaking(reason))
    }

    /** True while Aura is speaking/playing so local stop phrases execute without a server round-trip. */
    fun isAssistantSpeakingOrPlaying(): Boolean {
        val s = _state.value
        return s == VoiceState.SPEAKING ||
            s == VoiceState.SPEAKING_BARGE_IN_PENDING ||
            s == VoiceState.NOTIFICATION_READOUT ||
            audioPlayer?.isPlaying() == true
    }

    internal fun armLaunchAudioGuardForTest(nowMs: Long = clockMs()) {
        launchAudioGuard.arm(nowMs)
    }

    internal fun isLiveReplyDiscardingForTest(nowMs: Long = clockMs()): Boolean =
        liveReplyGate.discard(nowMs)

    internal fun startSessionForTest(
        transport: VoiceAudioTransport,
        callbacks: VoiceUiCallbacks? = null,
        initialState: VoiceState = VoiceState.LISTENING
    ) {
        sessionActive = true
        isConnecting = false
        mutedByUser = false
        silentStandby = false
        pausedByFocusLoss = false
        pausedByPhoneCall = false
        phoneCallResumeJob?.cancel()
        phoneCallResumeJob = null
        speakerTurnRejected = false
        resetSpeakerPreStream()
        this.transport = transport
        this.uiCallbacks = callbacks
        currentState = initialState
        _state.value = initialState
        sessionStateMachine.reset()
        if (initialState != VoiceState.IDLE) {
            sessionStateMachine.transitionTo(VoiceSessionState.LISTENING, "test_session_start", force = true)
        }
    }

    internal fun driveEventForTest(event: VoiceEvent) {
        handleEventOnActor(event)
    }

    private fun resetSpeakerPreStream() {
        speakerPreStreamState = SpeakerPreStreamState.IDLE
        pendingSpeakerPreRoll = emptyList()
        pendingSpeakerFrames.clear()
        pendingSpeakerRmsSumDb = 0.0
        pendingSpeakerFrameCount = 0
        ownerStage1Tried = false
        continuousTurnRejected = false
        continuousTurnVerified = false
        continuousStreamedAnySpeech = false
        continuousSilenceRunFrames = 0
        continuousSpeechOnsetFrames = 0
        continuousSpeechDipFrames = 0
        continuousPreRollRing.clear()
    }

    private fun concatByteChunks(chunks: List<ByteArray>): ByteArray {
        val total = chunks.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }

    private fun handleEventOnActor(event: VoiceEvent) {
        when (event) {
            is VoiceEvent.StartSession -> handleStartSession(event)
            is VoiceEvent.StopSession -> handleStopSession(event.reason)
            is VoiceEvent.SocketConnecting -> handleSocketConnecting()
            is VoiceEvent.SocketReady -> handleSocketReady()
            is VoiceEvent.SocketDisconnected -> handleSocketDisconnected(event.isFatal)
            is VoiceEvent.SetMuted -> handleSetMuted(event.muted)
            is VoiceEvent.SetSilentStandby -> handleSetSilentStandby(event.enabled)
            is VoiceEvent.MicFrameCaptured -> handleMicFrame(event)
            is VoiceEvent.ModelAudioChunk -> handleModelAudio(event.pcm24k)
            is VoiceEvent.ModelTextChunk -> handleModelText(event.text)
            is VoiceEvent.ModelTurnComplete -> handleModelTurnComplete()
            is VoiceEvent.ServerInterrupted -> handleServerInterrupted()
            is VoiceEvent.PlaybackStateChanged -> handlePlaybackStateChanged(event.isPlaying)
            is VoiceEvent.PlaybackCompleted -> handlePlaybackCompleted()
            is VoiceEvent.UserTranscript -> handleUserTranscript(event.normalizedText, event.rawText)
            is VoiceEvent.AudioFocusChanged -> handleAudioFocusChanged(event.focusState)
            is VoiceEvent.AudioRouteChanged -> {
                lastRouteInfo = event.routeInfo
                applyPreferredAudioDevices()
                val isHeadset = event.routeInfo.isHeadsetConnected == true
                // AEC is needed on loudspeaker to prevent self-echo, but can be relaxed on a headset.
                audioRecorder?.setEchoCancellationRequired(!isHeadset)
                // Near-field headset mics disable platform NS/AGC so soft speech is not crushed.
                audioRecorder?.setPlatformNsAgcEnabled(!isHeadset)
                VoiceSessionLog.record(
                    "ROUTE",
                    "type=${event.routeInfo.routeType.name} name=${event.routeInfo.deviceName} headset=$isHeadset aecReq=${!isHeadset} nsAgc=${!isHeadset}"
                )
                evaluateAecBanner()
            }
            is VoiceEvent.AudioEffectsChanged -> {
                lastEffectsReport = event.report
                evaluateAecBanner()
            }
            is VoiceEvent.ActionExecutionStateChanged -> {
                isActionRunning = event.running
                if (event.running) {
                    // Tool work can legitimately exceed the 6.5s PROCESSING watchdog:
                    // extend it so status stays truthful (Working…) instead of flipping
                    // back to listening while the action is still running.
                    refreshProcessingWatchdog(VoiceConfig.STATE_TIMEOUT_PROCESSING_ACTION_MS)
                } else {
                    if (currentState == VoiceState.PROCESSING) {
                        // Fresh window for the model to reply after tool results are sent.
                        refreshProcessingWatchdog(VoiceConfig.STATE_TIMEOUT_PROCESSING_MS)
                    }
                    scheduleNotificationPump()
                }
            }
            is VoiceEvent.FlushPlaybackForAction -> {
                if (sessionActive) {
                    lastPlaybackAmplitude = 0f
                    audioPlayer?.flush()
                    headsetRouter?.endAssistantPlayback()
                    bargeInPolicy.reset()
                    localVadGate.resetSpeakingCandidate()
                    streamedFramesDuringAssistantTurn = false
                    currentTurnIsNotificationReadout = false
                    pendingSpeechTracker.clearRemainder()
                    uiCallbacks?.onAmplitudeChanged(0f)
                    if (currentState == VoiceState.SPEAKING ||
                        currentState == VoiceState.SPEAKING_BARGE_IN_PENDING ||
                        currentState == VoiceState.NOTIFICATION_READOUT
                    ) {
                        transitionTo(VoiceState.LISTENING, "flushed_for_${event.reason}")
                    }
                }
            }
            is VoiceEvent.LocalStopSpeaking -> handleLocalStopSpeaking(event.reason)
            is VoiceEvent.EnqueueNotificationTask -> handleEnqueueNotification(event.task)
            is VoiceEvent.EnqueueSerializedDirective -> handleEnqueueDirective(event)
            is VoiceEvent.CancelTurn -> handleCancelTurn(event.reason)
            is VoiceEvent.PumpNotificationQueue -> {
                notifPumpJob = null
                tryDispatchNextQueuedOutput()
            }
            is VoiceEvent.StateTimeout -> handleStateTimeout(event.expectedState, event.generation)
            is VoiceEvent.ReassertAudio -> {
                if (sessionActive) {
                    handleReassertAudio(event.reason)
                }
            }
            is VoiceEvent.PhoneCallStateChanged -> handlePhoneCallStateChanged(event.inPhoneCall)
            is VoiceEvent.IgnoreInput -> handleIgnoreInput(event.reason, event.interrupted)
            is VoiceEvent.ResumeInterrupted -> handleResumeInterrupted(event.normalizedText, event.rawText)
            is VoiceEvent.LocalAsrTranscript -> handleLocalAsrTranscript(event.text, event.utteranceEpoch)
        }
    }

    private fun handleStartSession(event: VoiceEvent.StartSession) {
        if (sessionActive) return
        sessionActive = true
        isConnecting = true
        userInteractionEpoch = 0L
        mutedByUser = false
        silentStandby = false
        pausedByFocusLoss = false
        pausedByPhoneCall = false
        phoneCallResumeJob?.cancel()
        phoneCallResumeJob = null
        isActionRunning = false
        _isMuted.value = false
        _aecUnavailableBanner.value = false
        currentTurnIsNotificationReadout = false
        bargeInTurnAwaitingTranscript = false
        speakerTurnRejected = false
        resetSpeakerPreStream()
        pendingResumeAfterBackchannel = false
        spokenSentenceBuf.clear()
        notificationQueue.clear()
        directiveQueue.clear()
        localVadGate.reset()
        acousticFilter.reset()
        ownerVerifiedLeaseExpiresAtMs = 0L
        lastModelAudioEnqueueMs = 0L
        lastModelAudioBurstStartMs = 0L
        lastVadSummaryLogAtMs = 0L
        bargeInCapturedSpeechMs = 0L
        bargeInCooldownUntilMs = 0L
        lastUserSpeechEndedAtMs = 0L
        awaitingFirstAudioAfterSpeech = false
        lastPlaybackAmplitude = 0f
        launchAudioGuard.arm(clockMs())
        liveReplyGate.reset()
        assistantTurnGate.reset()
        duckRequestedForCurrentTurn = false
        bargeInPolicy.reset()
        bargeInPolicy.resetEchoModel()
        pendingSpeechTracker.clearRemainder()
        pendingSpeechTracker.markTurnFinishedWithoutInterrupt()

        transport = event.transport
        uiCallbacks = event.callbacks

        headsetRouter = HeadsetAudioRouter(
            context = event.context,
            onAudioFocusChange = { focus -> dispatch(VoiceEvent.AudioFocusChanged(focus)) },
            onRouteChanged = { info -> dispatch(VoiceEvent.AudioRouteChanged(info)) },
            onPhoneCallStateChanged = { inCall -> dispatch(VoiceEvent.PhoneCallStateChanged(inCall)) }
        ).apply { start() }

        audioPlayer = AudioPlayer(
            onPlaybackStateChanged = { playing -> dispatch(VoiceEvent.PlaybackStateChanged(playing)) },
            onPlaybackAmplitude = { amp ->
                lastPlaybackAmplitude = amp.coerceIn(0f, 1f)
                if (currentState == VoiceState.SPEAKING ||
                    currentState == VoiceState.NOTIFICATION_READOUT ||
                    currentState == VoiceState.SPEAKING_BARGE_IN_PENDING
                ) {
                    uiCallbacks?.onAmplitudeChanged(amp)
                }
            },
            onTurnPlaybackCompleted = { dispatch(VoiceEvent.PlaybackCompleted) }
        ).apply { start() }

        audioRecorder = AudioRecorder(
            onAudioChunk = { chunk, amp, freq ->
                if (chunk.isNotEmpty()) {
                    dispatch(VoiceEvent.MicFrameCaptured(chunk, amp, freq))
                }
            },
            onEffectsReported = { report ->
                dispatch(VoiceEvent.AudioEffectsChanged(report))
            },
            shouldYieldToExternalMic = { uiCallbacks?.isKeyboardVisible() == true }
        )

        VoiceDiagnostics.updateNotificationQueueSize(0)
        transitionTo(VoiceState.IDLE, "session_starting")
    }

    private fun handleStopSession(reason: String) {
        if (!sessionActive && currentState == VoiceState.IDLE) return
        sessionActive = false
        isConnecting = false
        mutedByUser = false
        silentStandby = false
        pausedByFocusLoss = false
        pausedByPhoneCall = false
        phoneCallResumeJob?.cancel()
        phoneCallResumeJob = null
        _isMuted.value = false
        _aecUnavailableBanner.value = false
        watchdogJob?.cancel()
        watchdogJob = null
        notifPumpJob?.cancel()
        notifPumpJob = null
        focusRetryJob?.cancel()
        focusRetryJob = null
        unregisterScreenStateReceiver()

        localVadGate.forceCloseOpenTurn()
        localVadGate.reset()
        acousticFilter.reset()
        ownerVerifiedLeaseExpiresAtMs = 0L
        lastModelAudioEnqueueMs = 0L
        lastModelAudioBurstStartMs = 0L
        lastVadSummaryLogAtMs = 0L
        bargeInCapturedSpeechMs = 0L
        bargeInCooldownUntilMs = 0L
        lastUserSpeechEndedAtMs = 0L
        awaitingFirstAudioAfterSpeech = false
        lastPlaybackAmplitude = 0f
        localAsrJob?.cancel()
        localAsrJob = null
        localAsrScope?.cancel()
        localAsrScope = null
        runCatching {
            val eng = localTinyAsrEngine
            CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { runCatching { eng.close() } }
        }
        launchAudioGuard.reset()
        liveReplyGate.reset()
        assistantTurnGate.reset()
        duckRequestedForCurrentTurn = false
        headsetRouter?.endAssistantPlayback()
        bargeInPolicy.reset()
        bargeInPolicy.resetEchoModel()
        resetSpeakerPreStream()
        pendingSpeechTracker.clearRemainder()
        spokenSentenceBuf.clear()
        notificationQueue.clear()
        directiveQueue.clear()
        VoiceDiagnostics.updateNotificationQueueSize(0)

        runCatching { audioRecorder?.stop() }
        audioRecorder = null
        runCatching { audioPlayer?.release() }
        audioPlayer = null
        runCatching { headsetRouter?.release() }
        headsetRouter = null

        transport = null
        transitionTo(VoiceState.IDLE, reason)
        uiCallbacks?.onAmplitudeChanged(0f)
        uiCallbacks?.onSpokenSentenceUpdated("")
        uiCallbacks = null
    }

    private fun applyPreferredAudioDevices() {
        val router = headsetRouter ?: return
        audioPlayer?.setPreferredDevice(router.getPreferredOutputDevice())
        audioRecorder?.setPreferredDevice(router.getPreferredInputDevice())
    }

    private fun handleSocketConnecting() {
        if (!sessionActive) return
        isConnecting = true
        val staleTurnInProgress = currentState != VoiceState.IDLE && currentState != VoiceState.LISTENING
        if (staleTurnInProgress) {
            // Reconnect while a turn was active: flush stale playback/VAD so the session
            // never resumes a half-open turn after reconnecting.
            audioPlayer?.flush()
            headsetRouter?.endAssistantPlayback()
            localVadGate.forceCloseOpenTurn()
            localVadGate.reset()
            acousticFilter.reset()
            bargeInPolicy.reset()
            resetSpeakerPreStream()
            spokenSentenceBuf.clear()
            uiCallbacks?.onSpokenSentenceUpdated("")
            currentTurnIsNotificationReadout = false
            bargeInTurnAwaitingTranscript = false
            awaitingFirstAudioAfterSpeech = false
            uiCallbacks?.onAmplitudeChanged(0f)
            transitionTo(VoiceState.LISTENING, "socket_connecting_reset")
        } else {
            notifyUi()
        }
    }

    private fun handleCancelTurn(reason: String) {
        if (!sessionActive) return
        val wasUserSpeaking = currentState == VoiceState.USER_SPEAKING
        lastPlaybackAmplitude = 0f
        liveReplyGate.reset()
        assistantTurnGate.onAssistantTurnEnded()
        duckRequestedForCurrentTurn = false
        audioPlayer?.flush()
        headsetRouter?.endAssistantPlayback()
        localVadGate.forceCloseOpenTurn()
        localVadGate.reset()
        acousticFilter.reset()
        bargeInPolicy.reset()
        resetSpeakerPreStream()
        if (wasUserSpeaking && transport?.isManualActivityControl() == true) {
            VoiceSessionLog.record("ACT", "activityEnd reason=cancel_turn_$reason")
            transport?.sendActivityEnd()
        }
        pendingSpeechTracker.clearRemainder()
        pendingSpeechTracker.markTurnFinishedWithoutInterrupt()
        spokenSentenceBuf.clear()
        uiCallbacks?.onSpokenSentenceUpdated("")
        streamedFramesDuringAssistantTurn = false
        currentTurnIsNotificationReadout = false
        bargeInTurnAwaitingTranscript = false
        awaitingFirstAudioAfterSpeech = false
        lastUserSpeechEndedAtMs = 0L
        ownerVerifiedLeaseExpiresAtMs = 0L
        notificationQueue.clear()
        directiveQueue.clear()
        VoiceDiagnostics.updateNotificationQueueSize(0)
        uiCallbacks?.onAmplitudeChanged(0f)
        if (isConnecting) {
            notifyUi()
        } else {
            transitionTo(VoiceState.LISTENING, "cancel_turn_$reason")
        }
    }

    private fun handleSocketReady() {
        if (!sessionActive) return
        isConnecting = false
        localVadGate.reset()
        acousticFilter.reset()
        if (pausedByPhoneCall) {
            // Keep socket ready quietly while a real phone call owns the microphone.
            uiCallbacks?.onFocusPausedChanged(true)
            notifyUi()
            return
        }
        applyPreferredAudioDevices()
        val isHeadsetOnReady = isHeadsetRoute()
        audioRecorder?.setEchoCancellationRequired(!isHeadsetOnReady)
        audioRecorder?.setPlatformNsAgcEnabled(!isHeadsetOnReady)
        val started = actorScope?.let {
            val rec = audioRecorder ?: return@let false
            rec.ensureCapturing(it) || rec.start(it)
        } ?: false
        if (!started) {
            VoiceDiagnostics.logVoice('E', "AudioRecorder failed to start (permission or mic locked)")
            uiCallbacks?.onMicPermissionOrHardwareError("Microphone permission required or mic is busy.")
            handleStopSession("mic_start_failed")
            return
        }
        headsetRouter?.reassert("socket_ready", forceFocus = false)
        applyPreferredAudioDevices()
        pausedByFocusLoss = false
        uiCallbacks?.onFocusPausedChanged(false)
        audioRecorder?.setMuted(mutedByUser)
        resetSpeakerPreStream()
        ownerVerifiedLeaseExpiresAtMs = 0L
        launchAudioGuard.arm(clockMs())
        liveReplyGate.reset()
        transitionTo(VoiceState.LISTENING, "websocket_live_ready")
        scheduleNotificationPump()
    }

    private fun handleReassertAudio(reason: String) {
        if (!sessionActive) return
        if (pausedByPhoneCall) return
        headsetRouter?.reassert(reason, forceFocus = false)
        applyPreferredAudioDevices()
        if (!mutedByUser) {
            val restarted = actorScope?.let { audioRecorder?.ensureCapturing(it) } ?: true
            if (!restarted) {
                VoiceDiagnostics.logVoice('W', "AudioRecorder restart failed during reassert ($reason)")
            }
        }
        audioRecorder?.setMuted(mutedByUser)
        notifyUi()
    }

    private fun handlePhoneCallStateChanged(inPhoneCall: Boolean) {
        if (!sessionActive) return
        if (inPhoneCall) {
            if (pausedByPhoneCall) return
            phoneCallResumeJob?.cancel()
            phoneCallResumeJob = null
            pausedByPhoneCall = true
            pausedByFocusLoss = true
            VoiceDiagnostics.logVoice('I', "phone_call_active -> pausing Voice Mode mic/playback cleanly")
            if (currentState == VoiceState.USER_SPEAKING) {
                localVadGate.forceCloseOpenTurn()
                if (transport?.isManualActivityControl() == true) {
                    VoiceSessionLog.record("ACT", "activityEnd reason=phone_call_active")
                }
                transport?.sendActivityEnd()
            }
            assistantTurnGate.onAssistantTurnEnded()
            duckRequestedForCurrentTurn = false
            audioPlayer?.flush()
            headsetRouter?.endAssistantPlayback()
            audioRecorder?.stop()
            bargeInPolicy.reset()
            localVadGate.reset()
            resetSpeakerPreStream()
            uiCallbacks?.onAmplitudeChanged(0f)
            uiCallbacks?.onFocusPausedChanged(true)
            transitionTo(VoiceState.LISTENING, "paused_for_phone_call")
        } else {
            if (!pausedByPhoneCall) return
            phoneCallResumeJob?.cancel()
            phoneCallResumeJob = actorScope?.launch {
                // Let Telecom finish releasing the mic/audio route before re-opening capture.
                delay(550L)
                if (!sessionActive || !pausedByPhoneCall) return@launch
                pausedByPhoneCall = false
                pausedByFocusLoss = false
                VoiceDiagnostics.logVoice('I', "phone_call_ended -> resuming Voice Mode cleanly")
                headsetRouter?.reassert("phone_call_ended", forceFocus = false)
                applyPreferredAudioDevices()
                if (!mutedByUser && !silentStandby) {
                    val ok = audioRecorder?.ensureCapturing(this) == true || audioRecorder?.start(this) == true
                    if (!ok) {
                        VoiceDiagnostics.logVoice('W', "AudioRecorder restart failed after phone call")
                    }
                    audioRecorder?.setMuted(mutedByUser)
                }
                uiCallbacks?.onFocusPausedChanged(false)
                uiCallbacks?.onPhoneCallEnded()
                localVadGate.reset()
                resetSpeakerPreStream()
                transitionTo(VoiceState.LISTENING, "resumed_after_phone_call")
                scheduleNotificationPump()
            }
        }
    }

    private fun handleSocketDisconnected(isFatal: Boolean) {
        if (!sessionActive) return
        audioPlayer?.flush()
        headsetRouter?.endAssistantPlayback()
        localVadGate.forceCloseOpenTurn()
        bargeInPolicy.reset()
        resetSpeakerPreStream()
        ownerVerifiedLeaseExpiresAtMs = 0L
        currentTurnIsNotificationReadout = false
        spokenSentenceBuf.clear()
        if (isFatal) {
            handleStopSession("fatal_socket_disconnect")
        } else {
            isConnecting = true
            localVadGate.reset()
            acousticFilter.reset()
            transitionTo(VoiceState.LISTENING, "socket_reconnecting_reset")
        }
    }

    private fun handleSetMuted(muted: Boolean) {
        if (!sessionActive) return
        mutedByUser = muted
        _isMuted.value = muted
        if (!muted) {
            headsetRouter?.reassert("user_unmuted", forceFocus = false)
            applyPreferredAudioDevices()
            pausedByFocusLoss = false
            uiCallbacks?.onFocusPausedChanged(false)
            actorScope?.let { audioRecorder?.ensureCapturing(it) }
        }
        audioRecorder?.setMuted(muted)
        if (muted) {
            if (currentState == VoiceState.USER_SPEAKING) {
                localVadGate.forceCloseOpenTurn()
                if (transport?.isManualActivityControl() == true) {
                    VoiceSessionLog.record("ACT", "activityEnd reason=muted_by_user")
                }
                transport?.sendActivityEnd()
            }
            assistantTurnGate.onAssistantTurnEnded()
            duckRequestedForCurrentTurn = false
            audioPlayer?.flush()
            headsetRouter?.endAssistantPlayback()
            bargeInPolicy.reset()
            localVadGate.resetSpeakingCandidate()
            resetSpeakerPreStream()
            ownerVerifiedLeaseExpiresAtMs = 0L
            uiCallbacks?.onAmplitudeChanged(0f)
            if (currentState != VoiceState.LISTENING) {
                transitionTo(VoiceState.LISTENING, "muted_by_user")
            } else {
                notifyUi()
            }
        } else {
            notifyUi()
            scheduleNotificationPump()
        }
    }

    private fun handleSetSilentStandby(enabled: Boolean) {
        if (!sessionActive) return
        if (silentStandby == enabled) return
        silentStandby = enabled
        if (enabled) {
            assistantTurnGate.onAssistantTurnEnded()
            duckRequestedForCurrentTurn = false
            audioPlayer?.flush()
            headsetRouter?.endAssistantPlayback()
            bargeInPolicy.reset()
            localVadGate.resetSpeakingCandidate()
            resetSpeakerPreStream()
            streamedFramesDuringAssistantTurn = false
            currentTurnIsNotificationReadout = false
            notificationQueue.clear()
            directiveQueue.clear()
            VoiceDiagnostics.updateNotificationQueueSize(0)
            uiCallbacks?.onAmplitudeChanged(0f)
            uiCallbacks?.onFocusPausedChanged(false)
            // Stop capture completely (releases AudioRecord) so no audio is captured or uploaded
            // while SLEEPING and so the wake-word engine can own the microphone.
            runCatching { audioRecorder?.stop() }
            if (currentState != VoiceState.LISTENING && currentState != VoiceState.IDLE) {
                transitionTo(VoiceState.LISTENING, "silent_standby_on")
            } else {
                syncCanonicalSessionState(currentState, "silent_standby_on")
                notifyUi()
            }
        } else {
            headsetRouter?.reassert("silent_standby_off", forceFocus = false)
            applyPreferredAudioDevices()
            pausedByFocusLoss = false
            uiCallbacks?.onFocusPausedChanged(false)
            actorScope?.let { audioRecorder?.ensureCapturing(it) }
            audioRecorder?.setMuted(mutedByUser)
            localVadGate.reset()
            resetSpeakerPreStream()
            if (currentState != VoiceState.LISTENING) {
                transitionTo(VoiceState.LISTENING, "silent_standby_off")
            } else {
                syncCanonicalSessionState(currentState, "silent_standby_off")
                notifyUi()
            }
            scheduleNotificationPump()
        }
    }

    private fun handleAudioFocusChanged(focusState: HeadsetAudioRouter.AudioFocusState) {
        if (!sessionActive) return
        when (focusState) {
            HeadsetAudioRouter.AudioFocusState.LOST_TRANSIENT -> {
                // Coexist with Instagram Reels / YouTube / Google Mic: NEVER freeze Aura's mic on focus loss
                pausedByFocusLoss = false
                uiCallbacks?.onFocusPausedChanged(false)
                if (audioPlayer?.isPlaying() == true) {
                    audioPlayer?.duckForPossibleBargeIn()
                }
            }
            HeadsetAudioRouter.AudioFocusState.LOST_TRANSIENT_CAN_DUCK -> {
                if (audioPlayer?.isPlaying() == true) {
                    audioPlayer?.duckForPossibleBargeIn()
                }
            }
            HeadsetAudioRouter.AudioFocusState.LOST -> {
                // Never disable mic listening when external media (Reels/YouTube/Spotify) takes focus
                pausedByFocusLoss = false
                uiCallbacks?.onFocusPausedChanged(false)
                if (audioPlayer?.isPlaying() == true) {
                    audioPlayer?.duckForPossibleBargeIn()
                }
            }
            HeadsetAudioRouter.AudioFocusState.GAINED -> {
                if (!pausedByPhoneCall) {
                    pausedByFocusLoss = false
                    uiCallbacks?.onFocusPausedChanged(false)
                    audioPlayer?.restoreFullVolume()
                    scheduleNotificationPump()
                }
            }
        }
    }

    private fun registerScreenStateReceiver(context: Context) {
        sessionContext = context.applicationContext
        if (screenStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val reason = when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> "screen_off"
                    Intent.ACTION_SCREEN_ON -> "screen_on"
                    Intent.ACTION_USER_PRESENT -> "user_present"
                    else -> "screen_event"
                }
                dispatch(VoiceEvent.ReassertAudio(reason))
            }
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenStateReceiver = receiver
        }.onFailure {
            VoiceDiagnostics.logVoice('W', "screen_state_receiver_register_failed: ${it.message}")
        }
    }

    private fun unregisterScreenStateReceiver() {
        val receiver = screenStateReceiver
        screenStateReceiver = null
        if (receiver != null) {
            runCatching { sessionContext?.unregisterReceiver(receiver) }
        }
        sessionContext = null
    }

    private fun isHeadsetRoute(): Boolean = lastRouteInfo?.isHeadsetConnected == true

    private fun handleMicFrame(event: VoiceEvent.MicFrameCaptured) {
        if (!sessionActive || mutedByUser || pausedByFocusLoss || isConnecting || silentStandby || pausedByPhoneCall) return
        if (currentState == VoiceState.IDLE) return
        // Transport not ready: never open local speech turns on frames that cannot be sent
        // (that used to leave the UI stuck in "Hearing you..." / "Processing...").
        if (transport?.isSessionReady() != true) {
            uiCallbacks?.onAmplitudeChanged(0f)
            return
        }

        val assistantTalking = (currentState == VoiceState.SPEAKING ||
            currentState == VoiceState.NOTIFICATION_READOUT ||
            currentState == VoiceState.SPEAKING_BARGE_IN_PENDING)

        val softBoost = softSpeechBoostProvider()
        val manualControl = (transport?.isManualActivityControl() == true)
        val isHeadset = isHeadsetRoute()
        // Run the acoustic pre-filter in BOTH manual and non-manual paths so quiet speech gets
        // soft gain boost and coughs/transients are identified consistently. Treat SILENCE_OR_AMBIENT
        // as a gain/transient helper only, never as a hard gate blocking VAD-confirmed speech.
        val acoustic = acousticFilter.analyzeFrame(
            event.pcm16k,
            softBoostEnabled = softBoost,
            headsetMic = isHeadset
        )
        val isCough = acoustic.verdict == NonSpeechAcousticFilter.FrameVerdict.COUGH_OR_TRANSIENT
        val frameForVad = acoustic.processedPcm

        // Only stream barge-in audio AFTER local speech confirmation AND owner verification.
        // Streaming raw room/speakerphone audio during assistant playback causes echo self-interrupts.
        val speakerLockActiveEarly = speakerGate.isEnabled

        // Echo guard for LOCAL barge-in evaluation: only cover onset burst (90ms) after playback starts
        // so sustained mid-turn human speech on loudspeaker is never blocked continuously.
        val nowMs = clockMs()
        val speakerRms = if (assistantTalking && !manualControl && !isHeadset) {
            (lastPlaybackAmplitude * 32768.0).coerceAtMost(VoiceConfig.ADAPTIVE_LOUDSPEAKER_MAX_RMS)
        } else 0.0
        var suppressLocalBargeEval = false
        if (assistantTalking && !manualControl) {
            val withinAedp = !isHeadset && (nowMs - lastModelAudioBurstStartMs) < VoiceConfig.LOUDSPEAKER_AEDP_MS
            suppressLocalBargeEval = withinAedp &&
                currentState != VoiceState.SPEAKING_BARGE_IN_PENDING &&
                acoustic.harmonicVoicingRatio < 0.36f
        }

        val vadDecision = localVadGate.processFrame(
            pcm16kFrame = frameForVad,
            length = frameForVad.size,
            isAssistantSpeaking = assistantTalking,
            stateLabel = currentState.name,
            extraStrictEcho = assistantTalking && !isHeadset,
            headsetMic = isHeadset
        )

        if (nowMs - lastVadSummaryLogAtMs >= VoiceConfig.VAD_SAMPLE_LOG_INTERVAL_MS) {
            lastVadSummaryLogAtMs = nowMs
            val rmsStr = String.format(Locale.US, "%.1f", vadDecision.rmsDb)
            val probStr = String.format(Locale.US, "%.2f", vadDecision.vadProb)
            val thrStr = String.format(Locale.US, "%.2f", vadDecision.probThreshold)
            val floorStr = String.format(Locale.US, "%.1f", vadDecision.noiseFloorDb)
            val boosted = frameForVad !== event.pcm16k
            VoiceSessionLog.record(
                "VAD_SAMPLE",
                "state=${currentState.name} rms=${rmsStr}dB prob=$probStr thr=$thrStr floor=${floorStr}dB speech=${vadDecision.isFrameSpeech} turn=${vadDecision.inActiveSpeechTurn} verdict=${acoustic.verdict.name} boost=$boosted headset=$isHeadset manual=$manualControl"
            )
        }

        if (assistantTalking) {
            if (nowMs < bargeInCooldownUntilMs) {
                localVadGate.resetSpeakingCandidate()
                return
            }
            if (isCough || suppressLocalBargeEval) {
                return
            }
            val adaptiveEchoFrame = if (speakerRms > 0.0) {
                val (micRms, micZcr) = AdaptiveBargeIn.computePcm16RmsAndZcr(frameForVad, frameForVad.size)
                AdaptiveEchoFrame(
                    micRms = micRms,
                    micZcr = micZcr,
                    speakerRms = speakerRms,
                    externalHeadset = false,
                    protectedLaunch = launchAudioGuard.suppress(nowMs)
                )
            } else null
            val action = bargeInPolicy.evaluateFrameWhileSpeaking(
                inPendingState = (currentState == VoiceState.SPEAKING_BARGE_IN_PENDING),
                frame = frameForVad,
                decision = vadDecision,
                nowMs = nowMs,
                adaptiveEcho = adaptiveEchoFrame
            )
            when (action) {
                is BargeInAction.Ignore -> Unit
                is BargeInAction.EnterPendingAndDuck -> {
                    prePendingState = currentState
                    audioPlayer?.duckForPossibleBargeIn()
                    VoiceDiagnostics.logBargeIn("pending", "CLASS_B", "candidate_speech_gentle_duck")
                    transitionTo(VoiceState.SPEAKING_BARGE_IN_PENDING, "barge_in_class_b_pending")
                }
                is BargeInAction.RejectPendingAndResume -> {
                    VoiceDiagnostics.logBargeIn("rejected", "CLASS_B", action.reason)
                    localVadGate.resetSpeakingCandidate()
                    bargeInCooldownUntilMs = maxOf(
                        bargeInCooldownUntilMs,
                        nowMs + VoiceConfig.BARGE_IN_REJECT_COOLDOWN_MS
                    )
                    audioPlayer?.restoreFullVolume()
                    streamedFramesDuringAssistantTurn = false
                    val resumeState = if (audioPlayer?.isPlaying() == true) prePendingState else VoiceState.LISTENING
                    transitionTo(resumeState, "barge_in_rejected_${action.reason}")
                }
                is BargeInAction.ConfirmInterrupt -> {
                    confirmClassCBargeIn(action)
                }
                is BargeInAction.PauseForBackchannel -> {
                    audioPlayer?.restoreFullVolume()
                    transitionTo(prePendingState, "backchannel_pause_resume")
                }
            }
            return
        }

        // Cough/transient while not in an active speech turn: never stream unconfirmed noise or open a turn.
        if (isCough && !vadDecision.inActiveSpeechTurn && vadDecision.events.none { it is VadGateEvent.SpeechEnded }) {
            if (speakerPreStreamState == SpeakerPreStreamState.VERIFYING) {
                pendingSpeakerFrames.clear()
                pendingSpeakerFrameCount = 0
                pendingSpeakerRmsSumDb = 0.0
                ownerStage1Tried = false
                speakerPreStreamState = SpeakerPreStreamState.IDLE
            }
            uiCallbacks?.onAmplitudeChanged(0f)
            return
        }

        // Not assistant speaking: LISTENING / USER_SPEAKING / PROCESSING
        if (bargeInTurnAwaitingTranscript && vadDecision.isFrameSpeech) {
            bargeInCapturedSpeechMs += VoiceConfig.FRAME_DURATION_MS
        }
        val ws = transport ?: return
        val speakerLockActive = speakerLockActiveEarly
        if (!ws.isManualActivityControl()) {
            handleContinuousMicFrame(
                ws = ws,
                rawFrame = event.pcm16k,
                amplitude = event.amplitude,
                acoustic = acoustic,
                vadDecision = vadDecision,
                speakerLockActive = speakerLockActive,
                effectiveRmsDb = vadDecision.rmsDb,
                headsetMic = isHeadset
            )
            return
        }
        for (vadEvent in vadDecision.events) {
            when (vadEvent) {
                is VadGateEvent.SpeechStarted -> {
                    bargeInTurnAwaitingTranscript = false
                    speakerTurnRejected = false
                    spokenSentenceBuf.clear()
                    uiCallbacks?.onSpokenSentenceUpdated("")
                    if (!speakerLockActive) {
                        assistantTurnGate.onUserSpeechAccepted()
                        resetSpeakerPreStream()
                        speakerPreStreamState = SpeakerPreStreamState.ALLOWED
                        uiCallbacks?.onUserTurnStarted()
                        transitionTo(VoiceState.USER_SPEAKING, "local_vad_speech_started")
                        VoiceSessionLog.record("ACT", "activityStart preRoll=${vadEvent.preRollFrames.size} onset=${vadEvent.onsetFrames.size} rms=${String.format(Locale.US, "%.1f", vadEvent.rmsDb)}dB prob=${String.format(Locale.US, "%.2f", vadEvent.avgProb)}")
                        ws.sendActivityStart()
                        for (pre in vadEvent.preRollFrames) ws.sendAudioChunk(pre)
                        for (on in vadEvent.onsetFrames) ws.sendAudioChunk(on)
                    } else {
                        // Buffer onset frames until verification window before opening remote turn
                        resetSpeakerPreStream()
                        speakerPreStreamState = SpeakerPreStreamState.VERIFYING
                        pendingSpeakerPreRoll = vadEvent.preRollFrames.map { it.copyOf() }
                        for (on in vadEvent.onsetFrames) pendingSpeakerFrames.add(on.copyOf())
                        pendingSpeakerRmsSumDb += vadEvent.rmsDb.toDouble()
                        pendingSpeakerFrameCount = 1
                        evaluateManualVerifyStage(ws, event.amplitude)
                    }
                }
                is VadGateEvent.SpeechFrame -> {
                    when {
                        speakerPreStreamState == SpeakerPreStreamState.REJECTED -> {
                            uiCallbacks?.onAmplitudeChanged(0f)
                        }
                        !speakerLockActive || speakerPreStreamState == SpeakerPreStreamState.ALLOWED -> {
                            uiCallbacks?.onAmplitudeChanged(event.amplitude)
                            ws.sendAudioChunk(vadEvent.pcm16kFrame)
                        }
                        else -> {
                            pendingSpeakerFrames.add(vadEvent.pcm16kFrame.copyOf())
                            pendingSpeakerRmsSumDb += vadEvent.rmsDb.toDouble()
                            pendingSpeakerFrameCount++
                            uiCallbacks?.onAmplitudeChanged(event.amplitude * 0.45f)
                            evaluateManualVerifyStage(ws, event.amplitude)
                        }
                    }
                }
                is VadGateEvent.SpeechEnded -> {
                    when (speakerPreStreamState) {
                        SpeakerPreStreamState.REJECTED -> {
                            resetSpeakerPreStream()
                            uiCallbacks?.onAmplitudeChanged(0f)
                            transitionTo(VoiceState.LISTENING, "speaker_gate_rejected")
                        }
                        SpeakerPreStreamState.VERIFYING -> {
                            val spDecision = speakerGate.allow(
                                pcm16kSegment = vadEvent.capturedPcm,
                                rmsDb = vadEvent.avgRmsDb,
                                noiseFloorDb = localVadGate.effectiveNoiseFloorDb(isHeadsetRoute()),
                                headsetMic = isHeadsetRoute()
                            )
                            val preRollCopy = pendingSpeakerPreRoll
                            val bufferedCopy = pendingSpeakerFrames.toList()
                            resetSpeakerPreStream()
                            if (!spDecision.allowed) {
                                speakerTurnRejected = true
                                VoiceDiagnostics.logBargeIn("rejected", "SPEAKER_GATE_PRE_STREAM", spDecision.reason)
                                uiCallbacks?.onAmplitudeChanged(0f)
                                if (strictOwnerGateProvider() || spDecision.reason == "not_enrolled_deny") {
                                    uiCallbacks?.onOwnerVoiceRejected(
                                        if (spDecision.reason == "not_enrolled_deny") NOT_ENROLLED_HINT else OWNER_REJECTED_HINT
                                    )
                                }
                                transitionTo(VoiceState.LISTENING, "speaker_gate_rejected")
                            } else {
                                speakerTurnRejected = false
                                assistantTurnGate.onUserSpeechAccepted()
                                uiCallbacks?.onUserTurnStarted()
                                VoiceSessionLog.record("ACT", "activityStart speaker_verified_end preRoll=${preRollCopy.size} buffered=${bufferedCopy.size}")
                                ws.sendActivityStart()
                                for (pre in preRollCopy) ws.sendAudioChunk(pre)
                                if (bufferedCopy.isNotEmpty()) {
                                    for (buf in bufferedCopy) ws.sendAudioChunk(buf)
                                } else {
                                    ws.sendAudioChunk(vadEvent.capturedPcm)
                                }
                                if (ws.isManualActivityControl()) {
                                    VoiceSessionLog.record("ACT", "activityEnd speechMs=${vadEvent.totalSpeechMs} bytes=${vadEvent.capturedPcm.size}")
                                    ws.sendActivityEnd()
                                } else {
                                    ws.sendAudioChunk(ByteArray(VoiceConfig.FRAME_BYTES * 8))
                                }
                                uiCallbacks?.onAmplitudeChanged(0f)
                                lastUserSpeechEndedAtMs = clockMs()
                                awaitingFirstAudioAfterSpeech = true
                                scheduleLocalTinyAsrVerify(vadEvent.capturedPcm)
                                transitionTo(VoiceState.PROCESSING, "local_vad_speech_ended")
                            }
                        }
                        else -> {
                            resetSpeakerPreStream()
                            if (ws.isManualActivityControl()) {
                                VoiceSessionLog.record("ACT", "activityEnd speechMs=${vadEvent.totalSpeechMs} bytes=${vadEvent.capturedPcm.size}")
                                ws.sendActivityEnd()
                            } else {
                                // Server fallback VAD needs short silence pad to close utterance promptly
                                val pad = ByteArray(VoiceConfig.FRAME_BYTES * 8)
                                ws.sendAudioChunk(pad)
                            }
                            speakerTurnRejected = false
                            uiCallbacks?.onAmplitudeChanged(0f)
                            lastUserSpeechEndedAtMs = clockMs()
                            awaitingFirstAudioAfterSpeech = true
                            scheduleLocalTinyAsrVerify(vadEvent.capturedPcm)
                            transitionTo(VoiceState.PROCESSING, "local_vad_speech_ended")
                        }
                    }
                }
            }
        }
    }

    private fun confirmClassCBargeIn(action: BargeInAction.ConfirmInterrupt) {
        val now = clockMs()
        val playedMs = audioPlayer?.getTurnPlaybackDurationMs() ?: 0L
        liveReplyGate.interrupt(now)
        launchAudioGuard.confirmSpeech(now)
        assistantTurnGate.onAssistantTurnEnded()
        assistantTurnGate.onUserSpeechAccepted()
        duckRequestedForCurrentTurn = false
        lastPlaybackAmplitude = 0f
        audioPlayer?.flush()
        headsetRouter?.endAssistantPlayback()
        pendingSpeechTracker.captureRemainderOnInterrupt(playedMs)
        currentTurnIsNotificationReadout = false
        bargeInTurnAwaitingTranscript = true
        bargeInInterruptTimeMs = now
        bargeInCooldownUntilMs = bargeInInterruptTimeMs + VoiceConfig.BARGE_IN_COOLDOWN_MS
        bargeInCapturedSpeechMs = (action.capturedFrames.size * VoiceConfig.FRAME_DURATION_MS).toLong()
        ownerVerifiedLeaseExpiresAtMs = 0L
        streamedFramesDuringAssistantTurn = false

        VoiceDiagnostics.logBargeIn("confirmed", "CLASS_C", action.reason)
        spokenSentenceBuf.clear()
        uiCallbacks?.onSpokenSentenceUpdated("")
        uiCallbacks?.onBargeInConfirmed()
        uiCallbacks?.onUserTurnStarted()

        val seedFrames = localVadGate.promoteBargeInToActiveTurn(action.capturedFrames)
        continuousPreRollRing.clear()
        continuousStreamedAnySpeech = true
        continuousTurnVerified = true
        continuousSilenceRunFrames = 0
        transitionTo(VoiceState.USER_SPEAKING, "class_c_barge_in_${action.reason}")
        transport?.let { ws ->
            if (ws.isManualActivityControl()) {
                VoiceSessionLog.record("ACT", "activityStart reason=class_c_barge_in seedFrames=${seedFrames.size}")
                ws.sendActivityStart()
            }
            for (frame in seedFrames) {
                ws.sendAudioChunk(frame)
            }
        }
    }

    private fun handleLocalStopSpeaking(reason: String) {
        if (!sessionActive) return
        val now = clockMs()
        val wasTalking = currentState == VoiceState.SPEAKING ||
            currentState == VoiceState.SPEAKING_BARGE_IN_PENDING ||
            currentState == VoiceState.NOTIFICATION_READOUT ||
            audioPlayer?.isPlaying() == true
        if (!wasTalking) return
        liveReplyGate.interrupt(now)
        assistantTurnGate.onAssistantTurnEnded()
        duckRequestedForCurrentTurn = false
        lastPlaybackAmplitude = 0f
        audioPlayer?.flush()
        headsetRouter?.endAssistantPlayback()
        pendingSpeechTracker.markTurnFinishedWithoutInterrupt()
        bargeInPolicy.reset()
        localVadGate.resetSpeakingCandidate()
        resetSpeakerPreStream()
        ownerVerifiedLeaseExpiresAtMs = 0L
        streamedFramesDuringAssistantTurn = false
        bargeInTurnAwaitingTranscript = false
        bargeInInterruptTimeMs = 0L
        bargeInCapturedSpeechMs = 0L
        pendingResumeAfterBackchannel = false
        currentTurnIsNotificationReadout = false
        spokenSentenceBuf.clear()
        uiCallbacks?.onSpokenSentenceUpdated("")
        uiCallbacks?.onAmplitudeChanged(0f)
        lastTurnEndedAtMs = now
        VoiceDiagnostics.logBargeIn("local_stop", "SPEECH_SILENCE", reason)
        if (currentState == VoiceState.SPEAKING ||
            currentState == VoiceState.SPEAKING_BARGE_IN_PENDING ||
            currentState == VoiceState.NOTIFICATION_READOUT
        ) {
            transitionTo(VoiceState.LISTENING, "local_stop_$reason")
        }
    }

    private fun handleServerInterrupted() {
        val now = clockMs()
        if (launchAudioGuard.suppress(now)) {
            VoiceDiagnostics.logBargeIn("ignored", "LAUNCH_GUARD", "server_interrupted")
            return
        }
        val wasAssistantTalking = currentState == VoiceState.SPEAKING ||
            currentState == VoiceState.SPEAKING_BARGE_IN_PENDING ||
            currentState == VoiceState.NOTIFICATION_READOUT
        val locallyInterrupted = liveReplyGate.discard(now)
        if (wasAssistantTalking || !locallyInterrupted || bargeInInterruptTimeMs > 0L) {
            liveReplyGate.reset()
        }
        val playedMs = audioPlayer?.getTurnPlaybackDurationMs() ?: 0L
        assistantTurnGate.onAssistantTurnEnded()
        duckRequestedForCurrentTurn = false
        lastPlaybackAmplitude = 0f
        audioPlayer?.flush()
        headsetRouter?.endAssistantPlayback()
        pendingSpeechTracker.captureRemainderOnInterrupt(playedMs)
        bargeInPolicy.reset()
        localVadGate.resetSpeakingCandidate()
        resetSpeakerPreStream()
        ownerVerifiedLeaseExpiresAtMs = 0L
        streamedFramesDuringAssistantTurn = false
        spokenSentenceBuf.clear()
        uiCallbacks?.onSpokenSentenceUpdated("")
        if (wasAssistantTalking && !locallyInterrupted) {
            bargeInTurnAwaitingTranscript = true
            bargeInInterruptTimeMs = now
            bargeInCooldownUntilMs = bargeInInterruptTimeMs + VoiceConfig.BARGE_IN_COOLDOWN_MS
            bargeInCapturedSpeechMs = 0L
            VoiceDiagnostics.logBargeIn("confirmed", "SERVER_VAD", "server_interrupted_honored")
        }
        if (currentState != VoiceState.IDLE && currentState != VoiceState.USER_SPEAKING) {
            transitionTo(VoiceState.LISTENING, "server_interrupted")
        }
    }

    private fun handleModelAudio(pcm24k: ByteArray) {
        if (!sessionActive || mutedByUser || pausedByFocusLoss || silentStandby) return
        if (speakerTurnRejected) return

        val player = audioPlayer ?: return
        val nowAudioMs = clockMs()
        // If user completed a new barge-in utterance after the interrupt, allow a fast genuine reply through.
        if (liveReplyGate.discard(nowAudioMs) &&
            awaitingFirstAudioAfterSpeech &&
            bargeInInterruptTimeMs > 0L &&
            lastUserSpeechEndedAtMs > bargeInInterruptTimeMs
        ) {
            liveReplyGate.reset()
        }
        if (!liveReplyGate.acceptOutput(nowAudioMs)) {
            VoiceDiagnostics.logPlayback("stale_discarded", "reason=live_reply_gate")
            return
        }
        val turnDecision = assistantTurnGate.evaluateAudioChunk(nowAudioMs)
        if (turnDecision == AssistantTurnGate.TurnAudioDecision.SUPPRESS) {
            duckRequestedForCurrentTurn = false
            VoiceDiagnostics.logPlayback("suppressed_unverified", "reason=no_fresh_user_speech")
            VoiceSessionLog.record("DUCK", "suppress_audio unverified_turn")
            headsetRouter?.endAssistantPlayback()
            return
        }
        val gapSinceLastAudioMs = if (lastModelAudioEnqueueMs > 0L) nowAudioMs - lastModelAudioEnqueueMs else Long.MAX_VALUE
        lastModelAudioEnqueueMs = nowAudioMs
        if (gapSinceLastAudioMs > 250L || (
                currentState != VoiceState.SPEAKING &&
                currentState != VoiceState.NOTIFICATION_READOUT &&
                currentState != VoiceState.SPEAKING_BARGE_IN_PENDING
            )
        ) {
            lastModelAudioBurstStartMs = nowAudioMs
        }
        if (awaitingFirstAudioAfterSpeech) {
            awaitingFirstAudioAfterSpeech = false
            if (lastUserSpeechEndedAtMs > 0L) {
                VoiceDiagnostics.recordFirstAudioLatency(lastModelAudioEnqueueMs - lastUserSpeechEndedAtMs)
            }
        }
        val shouldDuckNow = (turnDecision == AssistantTurnGate.TurnAudioDecision.ALLOW_AND_DUCK)
        if (currentState != VoiceState.SPEAKING &&
            currentState != VoiceState.NOTIFICATION_READOUT &&
            currentState != VoiceState.SPEAKING_BARGE_IN_PENDING
        ) {
            streamedFramesDuringAssistantTurn = false
            continuousPreRollRing.clear()
            continuousSilenceRunFrames = 0
            player.resetTurnProgress()
            duckRequestedForCurrentTurn = shouldDuckNow
            headsetRouter?.beginAssistantPlayback(duckMusic = shouldDuckNow)
            VoiceSessionLog.record("DUCK", "turn_audio_start auth=${assistantTurnGate.authState.name} duck=$shouldDuckNow")
            val isNotif = currentTurnIsNotificationReadout
            pendingSpeechTracker.startNewTurn(isInformationalOrNotification = true)
            transitionTo(
                if (isNotif) VoiceState.NOTIFICATION_READOUT else VoiceState.SPEAKING,
                "model_audio_started"
            )
        } else if (shouldDuckNow && !duckRequestedForCurrentTurn) {
            duckRequestedForCurrentTurn = true
            headsetRouter?.beginAssistantPlayback(duckMusic = true)
            VoiceDiagnostics.logVoice('I', "music_duck_triggered auth=${assistantTurnGate.authState.name}")
            VoiceSessionLog.record("DUCK", "duck_promoted auth=${assistantTurnGate.authState.name}")
        }
        pendingSpeechTracker.recordEnqueuedAudioBytes(pcm24k.size)
        player.enqueueAudio(pcm24k)
    }

    private fun handleModelText(textChunk: String) {
        if (!sessionActive || speakerTurnRejected) return
        if (!liveReplyGate.acceptOutput(clockMs())) return
        if (!assistantTurnGate.shouldAcceptText()) {
            VoiceSessionLog.record("DUCK", "suppress_text unverified_turn")
            return
        }
        pendingSpeechTracker.appendModelTextChunk(textChunk)
        spokenSentenceBuf.append(textChunk)
        uiCallbacks?.onSpokenSentenceUpdated(spokenSentenceBuf.toString())
    }

    private fun handleModelTurnComplete() {
        if (!sessionActive || silentStandby) return
        if (liveReplyGate.discard(clockMs())) {
            liveReplyGate.reset()
            return
        }
        resetSpeakerPreStream()
        ownerVerifiedLeaseExpiresAtMs = 0L
        audioPlayer?.notifyTurnComplete()
        if (audioPlayer?.isPlaying() != true &&
            (currentState == VoiceState.PROCESSING || currentState == VoiceState.IDLE)
        ) {
            finalizeCompletedAssistantTurn()
        }
    }

    private fun handlePlaybackStateChanged(isPlaying: Boolean) {
        if (!sessionActive || silentStandby) return
        if (isPlaying) {
            headsetRouter?.beginAssistantPlayback(duckMusic = duckRequestedForCurrentTurn)
        }
        if (isPlaying && currentState != VoiceState.SPEAKING &&
            currentState != VoiceState.NOTIFICATION_READOUT &&
            currentState != VoiceState.SPEAKING_BARGE_IN_PENDING
        ) {
            transitionTo(
                if (currentTurnIsNotificationReadout) VoiceState.NOTIFICATION_READOUT else VoiceState.SPEAKING,
                "playback_started"
            )
        } else if (!isPlaying &&
            (currentState == VoiceState.SPEAKING || currentState == VoiceState.NOTIFICATION_READOUT)
        ) {
            duckRequestedForCurrentTurn = false
            headsetRouter?.endAssistantPlayback()
            uiCallbacks?.onAmplitudeChanged(0f)
        }
    }

    private fun handlePlaybackCompleted() {
        if (!sessionActive || silentStandby) return
        lastPlaybackAmplitude = 0f
        duckRequestedForCurrentTurn = false
        headsetRouter?.endAssistantPlayback()
        finalizeCompletedAssistantTurn()
    }

    private fun finalizeCompletedAssistantTurn() {
        if (currentState == VoiceState.SPEAKING_BARGE_IN_PENDING) {
            bargeInPolicy.reset()
            audioPlayer?.restoreFullVolume()
        }
        assistantTurnGate.onAssistantTurnEnded()
        duckRequestedForCurrentTurn = false
        headsetRouter?.endAssistantPlayback()
        lastTurnEndedAtMs = clockMs()
        ownerVerifiedLeaseExpiresAtMs = 0L
        resetSpeakerPreStream()
        uiCallbacks?.onAmplitudeChanged(0f)

        val finishedNotification = currentTurnIsNotificationReadout
        currentTurnIsNotificationReadout = false

        // Only a pure backchannel ("hmm", "haan", "ok") resumes the interrupted answer.
        // Real questions/corrections never trigger the old "Pichhli baat poori karun?" prompt —
        // Gemini already heard the user's full utterance and must answer that instead.
        if (!finishedNotification &&
            offerResumeProvider() &&
            pendingResumeAfterBackchannel &&
            pendingSpeechTracker.hasUnspokenRemainder() &&
            !pendingSpeechTracker.offeredResumeForCurrentRemainder &&
            pendingSpeechTracker.lastTurnWasInformationalOrNotification
        ) {
            pendingResumeAfterBackchannel = false
            val rem = pendingSpeechTracker.consumeRemainder()
            if (!rem.isNullOrBlank()) {
                assistantTurnGate.onExplicitAuthorizedTurn()
                transitionTo(VoiceState.PROCESSING, "auto_resume_after_backchannel")
                transport?.sendExactDirective(
                    "[RESUME_INTERRUPTED_SPEECH] Continue naturally from where you paused: $rem",
                    turnComplete = true
                )
                return
            }
        }

        pendingSpeechTracker.markTurnFinishedWithoutInterrupt()
        transitionTo(VoiceState.LISTENING, "turn_playback_completed")
        scheduleNotificationPump()
    }

    private fun handleUserTranscript(normalizedText: String, rawText: String) {
        if (!sessionActive || silentStandby) return
        userInteractionEpoch++
        purgeStaleQueuedOutput()
        VoiceDiagnostics.logTranscript("IN", normalizedText)
        val prevAuth = assistantTurnGate.authState
        val freshTranscript = rawText.ifBlank { normalizedText }
        assistantTurnGate.onUserTranscript(freshTranscript)
        if (prevAuth != AssistantTurnGate.TurnAuthState.VERIFIED &&
            assistantTurnGate.authState == AssistantTurnGate.TurnAuthState.VERIFIED &&
            !duckRequestedForCurrentTurn &&
            (currentState == VoiceState.SPEAKING || currentState == VoiceState.NOTIFICATION_READOUT)
        ) {
            duckRequestedForCurrentTurn = true
            headsetRouter?.beginAssistantPlayback(duckMusic = true)
            VoiceDiagnostics.logVoice('I', "music_duck_promoted_on_transcript")
            VoiceSessionLog.record("DUCK", "duck_promoted_verified_transcript")
        }
        val lower = normalizedText.lowercase(Locale.ROOT).trim()

        if (bargeInTurnAwaitingTranscript) {
            bargeInTurnAwaitingTranscript = false
            val wallElapsed = (clockMs() - bargeInInterruptTimeMs).coerceAtLeast(0L)
            // Use actual captured speech duration instead of WebSocket transcript arrival latency
            // so a quick "hmm"/"haan" that arrives after 1.3s network jitter stays classified as BACKCHANNEL.
            val speechDurationMs = if (bargeInCapturedSpeechMs > 0L) {
                bargeInCapturedSpeechMs
            } else {
                minOf(wallElapsed, VoiceConfig.BACKCHANNEL_MAX_DURATION_MS)
            }
            bargeInCapturedSpeechMs = 0L
            val cls = bargeInPolicy.classifyTranscriptOverlap(rawText, speechDurationMs)
            if (cls == BargeInClass.BACKCHANNEL && pendingSpeechTracker.hasUnspokenRemainder()) {
                pendingResumeAfterBackchannel = true
                VoiceDiagnostics.logBargeIn("rejected", "BACKCHANNEL", "phrase=$lower speechMs=$speechDurationMs")
            }
        }
    }

    private fun scheduleLocalTinyAsrVerify(capturedPcm: ByteArray) {
        if (!sessionActive || capturedPcm.isEmpty()) return
        val enabled = runCatching { JarvisPreferences.tinyAsrOfflineEnabled.value }.getOrDefault(false)
        if (!enabled) return
        if (!com.example.gemini.data.asr.tinyasr.TinyAsrNative.isAvailable) return
        val paths = com.example.gemini.data.asr.tinyasr.TinyAsrModelManager.modelPaths() ?: return
        val epoch = ++lastAcceptedUtteranceEpoch
        val pcmCopy = capturedPcm.copyOf()
        val scope = localAsrScope ?: CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).also {
            localAsrScope = it
        }
        localAsrJob?.cancel()
        localAsrJob = scope.launch {
            runCatching {
                if (!localTinyAsrEngine.isLoaded) {
                    val loaded = localTinyAsrEngine.loadModels(paths.first, paths.second, threads = 2)
                    if (!loaded) return@runCatching
                }
                val text = localTinyAsrEngine.transcribePcm16k(pcmCopy, lang = "hi").trim()
                if (text.isNotBlank()) {
                    dispatch(VoiceEvent.LocalAsrTranscript(text, epoch))
                }
            }
        }
    }

    private fun handleLocalAsrTranscript(localText: String, utteranceEpoch: Long) {
        if (!sessionActive || silentStandby || localText.isBlank()) return
        if (utteranceEpoch != lastAcceptedUtteranceEpoch) return
        VoiceSessionLog.record("TINYASR_IN", localText.take(220))
        VoiceDiagnostics.logVoice('I', "tinyasr_in text=\"${localText.take(120)}\"")
        // Only act as a truth aid when the current turn still lacks a fresh transcript;
        // never override an already-rejected background turn.
        if (speakerTurnRejected) return
        if (assistantTurnGate.authState == AssistantTurnGate.TurnAuthState.UNCERTAIN ||
            assistantTurnGate.authState == AssistantTurnGate.TurnAuthState.UNVERIFIED
        ) {
            assistantTurnGate.onUserTranscript(localText)
            if (assistantTurnGate.authState == AssistantTurnGate.TurnAuthState.VERIFIED &&
                !duckRequestedForCurrentTurn &&
                (currentState == VoiceState.SPEAKING || currentState == VoiceState.NOTIFICATION_READOUT)
            ) {
                duckRequestedForCurrentTurn = true
                headsetRouter?.beginAssistantPlayback(duckMusic = true)
                VoiceSessionLog.record("DUCK", "duck_promoted_tinyasr_transcript")
            }
        }
    }

    private fun pruneExpiredNotifications(nowMs: Long) {
        while (notificationQueue.isNotEmpty()) {
            val head = notificationQueue.first()
            if (head.enqueuedAtMs > 0L && (nowMs - head.enqueuedAtMs) > VoiceConfig.NOTIF_TTL_MS) {
                notificationQueue.removeFirst()
                VoiceDiagnostics.logNotificationEvent("expired", "id=${head.id} ageMs=${nowMs - head.enqueuedAtMs}")
            } else {
                break
            }
        }
        VoiceDiagnostics.updateNotificationQueueSize(notificationQueue.size)
    }

    private fun handleResumeInterrupted(normalizedText: String, rawText: String) {
        if (!sessionActive || silentStandby) return
        if (pendingSpeechTracker.hasUnspokenRemainder()) {
            val rem = pendingSpeechTracker.consumeRemainder()
            if (!rem.isNullOrBlank()) {
                Log.i(TAG, "aage_bolo -> resuming interrupted answer from same point")
                VoiceDiagnostics.logActionEvent("resume_interrupted", "resume", "remainder=${rem.length}")
                assistantTurnGate.onExplicitAuthorizedTurn()
                transitionTo(VoiceState.PROCESSING, "resume_interrupted_aage_bolo")
                transport?.sendExactDirective(
                    "[RESUME_INTERRUPTED_SPEECH] User said continue/aage bolo. Continue naturally from exactly where you stopped: $rem",
                    turnComplete = true
                )
                return
            }
        }
        handleUserTranscript(normalizedText, rawText)
    }

    private fun handleIgnoreInput(reason: String, interrupted: Boolean) {
        if (!sessionActive) return
        if (interrupted) {
            val rem = if (pendingSpeechTracker.hasUnspokenRemainder()) {
                pendingSpeechTracker.consumeRemainder().orEmpty()
            } else ""
            Log.i(TAG, "ignore_input interrupted=true reason=$reason -> resume interrupted answer (remainder=${rem.length})")
            VoiceDiagnostics.logActionEvent("ignore_input", "resume_interrupted", "reason=$reason remainder=${rem.length}")
            assistantTurnGate.onExplicitAuthorizedTurn()
            transitionTo(VoiceState.PROCESSING, "ignore_input_resume")
            val directive = if (rem.isNotBlank()) {
                "[IGNORE_INPUT] reason=$reason. Ignore that background turn completely and continue finishing your interrupted answer naturally from here: $rem"
            } else {
                "[IGNORE_INPUT] reason=$reason. Ignore that background turn completely and finish your interrupted answer from where you stopped."
            }
            transport?.sendExactDirective(directive, turnComplete = true)
            return
        }
        Log.i(TAG, "ignore_input reason=$reason interrupted=false -> dropping turn silently")
        VoiceDiagnostics.logActionEvent("ignore_input", "drop", "reason=$reason interrupted=false")
        handleCancelTurn("ignore_input_$reason")
    }

    private fun handleEnqueueNotification(task: VoiceNotificationSpeechTask) {
        if (!sessionActive) return
        val now = clockMs()
        pruneExpiredNotifications(now)
        // Maintain FIFO bounded capacity
        while (notificationQueue.size >= VoiceConfig.NOTIF_MAX_QUEUE_SIZE) {
            notificationQueue.removeFirst()
        }
        val stampedEpoch = if (task.enqueuedAtEpoch >= 0L) task.enqueuedAtEpoch else userInteractionEpoch
        val queuedTask = task.copy(
            enqueuedAtMs = if (task.enqueuedAtMs > 0L) task.enqueuedAtMs else now,
            enqueuedAtEpoch = stampedEpoch
        )
        notificationQueue.addLast(queuedTask)
        VoiceDiagnostics.recordNotificationQueued()
        VoiceDiagnostics.updateNotificationQueueSize(notificationQueue.size)
        VoiceDiagnostics.logNotificationEvent("queued", "id=${queuedTask.id} queueSize=${notificationQueue.size}")
        scheduleNotificationPump()
    }

    private fun handleEnqueueDirective(ev: VoiceEvent.EnqueueSerializedDirective) {
        if (!sessionActive) return
        val stamped = if (ev.epoch >= 0L) ev else ev.copy(epoch = userInteractionEpoch)
        directiveQueue.addLast(stamped)
        scheduleNotificationPump()
    }

    private fun purgeStaleQueuedOutput() {
        val droppedNotifications = notificationQueue.count {
            it.enqueuedAtEpoch >= 0L && it.enqueuedAtEpoch < userInteractionEpoch
        }
        if (droppedNotifications > 0) {
            notificationQueue.removeAll { it.enqueuedAtEpoch >= 0L && it.enqueuedAtEpoch < userInteractionEpoch }
            VoiceDiagnostics.updateNotificationQueueSize(notificationQueue.size)
            VoiceDiagnostics.logNotificationEvent("stale_dropped", "count=$droppedNotifications newEpoch=$userInteractionEpoch")
        }
        val droppedDirectives = directiveQueue.count { it.epoch >= 0L && it.epoch < userInteractionEpoch }
        if (droppedDirectives > 0) {
            directiveQueue.removeAll { it.epoch >= 0L && it.epoch < userInteractionEpoch }
            VoiceDiagnostics.logVoice('I', "stale_directives_dropped count=$droppedDirectives newEpoch=$userInteractionEpoch")
        }
    }

    internal fun notificationQueueSizeForTest(): Int = notificationQueue.size
    internal fun isNotifPumpScheduledForTest(): Boolean = notifPumpJob?.isActive == true

    private fun scheduleNotificationPump(delayMs: Long = VoiceConfig.NOTIF_INTER_ITEM_PAUSE_MS) {
        if (!sessionActive) return
        if (notifPumpJob?.isActive == true) return
        notifPumpJob = actorScope?.launch {
            delay(delayMs)
            eventChannel?.trySend(VoiceEvent.PumpNotificationQueue)
        }
    }

    private fun tryDispatchNextQueuedOutput() {
        if (!sessionActive || mutedByUser || pausedByFocusLoss || isConnecting || silentStandby) return
        if (currentState != VoiceState.LISTENING) return
        if (speakerPreStreamState == SpeakerPreStreamState.VERIFYING || continuousSpeechOnsetFrames > 0) return
        val now = clockMs()
        if (lastTurnEndedAtMs > 0L && (now - lastTurnEndedAtMs) < VoiceConfig.NOTIF_USER_QUIET_GAP_MS) {
            if (directiveQueue.isNotEmpty() || notificationQueue.isNotEmpty()) {
                val remainingMs = (VoiceConfig.NOTIF_USER_QUIET_GAP_MS - (now - lastTurnEndedAtMs)).coerceAtLeast(50L)
                scheduleNotificationPump(delayMs = remainingMs)
            }
            return
        }
        if (isActionRunning) return
        if (uiCallbacks?.isKeyboardVisible() == true) return
        if (audioPlayer?.isPlaying() == true) return
        val ws = transport ?: return
        if (!ws.isSessionReady()) return
        purgeStaleQueuedOutput()

        // Prioritize explicit system/CA directives first, then FIFO notifications one-by-one
        if (directiveQueue.isNotEmpty()) {
            val nextDir = directiveQueue.removeFirst()
            currentTurnIsNotificationReadout = false
            pendingSpeechTracker.startNewTurn(isInformationalOrNotification = nextDir.isInformational)
            assistantTurnGate.onExplicitAuthorizedTurn()
            transitionTo(VoiceState.PROCESSING, "dispatch_serialized_directive")
            ws.sendExactDirective(nextDir.prompt, turnComplete = nextDir.turnComplete)
            return
        }

        if (notificationQueue.isNotEmpty()) {
            pruneExpiredNotifications(now)
        }
        if (notificationQueue.isNotEmpty()) {
            val nextNotif = notificationQueue.removeFirst()
            val starvation = if (nextNotif.enqueuedAtMs > 0L) (now - nextNotif.enqueuedAtMs).coerceAtLeast(0L) else 0L
            VoiceDiagnostics.recordNotificationDispatched(starvation)
            VoiceDiagnostics.updateNotificationQueueSize(notificationQueue.size)
            VoiceDiagnostics.logNotificationEvent("spoken", "id=${nextNotif.id} label=${nextNotif.summaryLabel}")
            currentTurnIsNotificationReadout = true
            pendingSpeechTracker.startNewTurn(isInformationalOrNotification = true)
            assistantTurnGate.onExplicitAuthorizedTurn()
            transitionTo(VoiceState.NOTIFICATION_READOUT, "dispatch_notification_${nextNotif.id}")
            ws.sendExactDirective(nextNotif.promptForModel, turnComplete = true)
        }
    }

    /**
     * Local-confirmed continuous uplink loop (fallback when manual activity signals are disabled):
     * - Never emits raw idle silence/noise frames to the server.
     * - Buffers rolling pre-roll (~200ms) and opens an utterance after fast local speech onset (80ms normal / 120ms strong).
     * - Verifies owner per utterance (no cross-utterance lease reuse) and stops uplink after 560ms hangover.
     */
    private fun handleContinuousMicFrame(
        ws: VoiceAudioTransport,
        rawFrame: ByteArray,
        amplitude: Float,
        acoustic: NonSpeechAcousticFilter.FrameAnalysis,
        vadDecision: VadFrameDecision,
        speakerLockActive: Boolean,
        effectiveRmsDb: Float = acoustic.rmsDb,
        headsetMic: Boolean = false
    ) {
        if (continuousPreRollRing.size >= VoiceConfig.PRE_ROLL_FRAMES) {
            continuousPreRollRing.removeFirst()
        }
        // If the spectral VAD confirms speech but the acoustic prefilter was overly
        // conservative (raised ambient floor), keep the frame as speech-like instead of
        // dropping the utterance silently.
        val minAcceptedRmsDb = if (headsetMic) {
            VoiceConfig.HEADSET_MIN_ABSOLUTE_SPEECH_RMS_DB
        } else {
            VoiceConfig.MIN_ABSOLUTE_SPEECH_RMS_DB
        }
        val vadSpeechLike = acoustic.verdict == NonSpeechAcousticFilter.FrameVerdict.SILENCE_OR_AMBIENT &&
            vadDecision.isFrameSpeech &&
            vadDecision.rmsDb >= minAcceptedRmsDb
        val effectivePcm = if (acoustic.verdict == NonSpeechAcousticFilter.FrameVerdict.SILENCE_OR_AMBIENT) {
            rawFrame
        } else {
            acoustic.processedPcm
        }
        continuousPreRollRing.addLast(effectivePcm.copyOf())

        if (acoustic.verdict == NonSpeechAcousticFilter.FrameVerdict.SILENCE_OR_AMBIENT && !vadSpeechLike) {
            continuousSilenceRunFrames++
            if (continuousSpeechOnsetFrames > 0) {
                continuousSpeechDipFrames++
                if (continuousSpeechDipFrames > 2) {
                    continuousSpeechOnsetFrames = (continuousSpeechOnsetFrames - 1).coerceAtLeast(0)
                    if (continuousSpeechOnsetFrames == 0) continuousSpeechDipFrames = 0
                }
            }
            uiCallbacks?.onAmplitudeChanged(0f)

            // Forward brief digital silence ONLY to close an already-open verified speech turn (560ms hangover).
            // Never stream raw idle noise/silence when no speech turn is active.
            val closeFrames = VoiceConfig.CONTINUOUS_SILENCE_CLOSE_FRAMES
            if (continuousStreamedAnySpeech && !continuousTurnRejected && continuousSilenceRunFrames <= closeFrames) {
                ws.sendAudioChunk(ByteArray(VoiceConfig.FRAME_BYTES))
                if (continuousSilenceRunFrames == closeFrames && currentState == VoiceState.USER_SPEAKING) {
                    lastUserSpeechEndedAtMs = clockMs()
                    awaitingFirstAudioAfterSpeech = true
                    transitionTo(VoiceState.PROCESSING, "continuous_turn_pause")
                }
            } else if (continuousSilenceRunFrames > closeFrames && continuousStreamedAnySpeech) {
                continuousStreamedAnySpeech = false
                continuousTurnVerified = false
                continuousTurnRejected = false
                ownerVerifiedLeaseExpiresAtMs = 0L
                speakerPreStreamState = SpeakerPreStreamState.IDLE
                ownerStage1Tried = false
                if (currentState == VoiceState.USER_SPEAKING) {
                    transitionTo(VoiceState.LISTENING, "continuous_idle_silence")
                }
            } else if (strictOwnerGateProvider() &&
                speakerPreStreamState == SpeakerPreStreamState.VERIFYING &&
                continuousSilenceRunFrames == 10
            ) {
                val bufferedMs = bufferedSpeakerDurationMs()
                if (bufferedMs >= VoiceConfig.OWNER_EARLY_VERIFY_MS) {
                    val avgDb = (pendingSpeakerRmsSumDb / pendingSpeakerFrameCount.coerceAtLeast(1)).toFloat()
                    val dec = speakerGate.allow(
                        pcm16kSegment = concatByteChunks(pendingSpeakerFrames),
                        rmsDb = avgDb,
                        noiseFloorDb = localVadGate.effectiveNoiseFloorDb(isHeadsetRoute()),
                        headsetMic = isHeadsetRoute()
                    )
                    if (dec.allowed) {
                        acceptContinuousOwnerTurn(ws, clockMs(), amplitude = 0.2f)
                        ws.sendAudioChunk(ByteArray(VoiceConfig.FRAME_BYTES * 8))
                        continuousStreamedAnySpeech = true
                        lastUserSpeechEndedAtMs = clockMs()
                        awaitingFirstAudioAfterSpeech = true
                    } else {
                        rejectContinuousOwnerTurn(dec.reason, notifyHint = true)
                    }
                }
            } else if (continuousSilenceRunFrames >= 20) {
                if (speakerPreStreamState != SpeakerPreStreamState.IDLE) {
                    pendingSpeakerFrames.clear()
                    pendingSpeakerFrameCount = 0
                    pendingSpeakerRmsSumDb = 0.0
                    ownerStage1Tried = false
                    speakerPreStreamState = SpeakerPreStreamState.IDLE
                }
                continuousTurnRejected = false
            }
            return
        }

        // Speech candidate detected
        continuousSilenceRunFrames = 0
        continuousSpeechDipFrames = 0
        if (continuousTurnRejected) {
            uiCallbacks?.onAmplitudeChanged(0f)
            return
        }

        if (!speakerLockActive || continuousTurnVerified) {
            val requiredOnsetFrames = if (localVadGate.noiseFilterStrength == VoiceConfig.NoiseFilterStrength.STRONG) {
                VoiceConfig.CONTINUOUS_ONSET_FRAMES_STRONG
            } else {
                VoiceConfig.CONTINUOUS_ONSET_FRAMES_NORMAL
            }
            if (!continuousStreamedAnySpeech && !speakerLockActive) {
                continuousSpeechOnsetFrames++
                if (continuousSpeechOnsetFrames < requiredOnsetFrames) return
            }
            continuousSpeechOnsetFrames = 0
            if (!continuousStreamedAnySpeech) {
                speakerTurnRejected = false
                bargeInTurnAwaitingTranscript = false
                assistantTurnGate.onUserSpeechAccepted()
                spokenSentenceBuf.clear()
                uiCallbacks?.onSpokenSentenceUpdated("")
                uiCallbacks?.onUserTurnStarted()
                if (currentState != VoiceState.USER_SPEAKING) {
                    transitionTo(VoiceState.USER_SPEAKING, "continuous_speech_started")
                }
                for (pre in continuousPreRollRing) {
                    ws.sendAudioChunk(pre)
                }
                continuousPreRollRing.clear()
            } else {
                ws.sendAudioChunk(effectivePcm)
            }
            continuousStreamedAnySpeech = true
            uiCallbacks?.onAmplitudeChanged(amplitude.coerceAtLeast(0.18f))
            return
        }

        // Owner lock enabled: buffer frames cleanly across 2-stage per-utterance verification (no cross-utterance lease)
        if (speakerPreStreamState != SpeakerPreStreamState.VERIFYING) {
            speakerPreStreamState = SpeakerPreStreamState.VERIFYING
            pendingSpeakerPreRoll = continuousPreRollRing.toList()
            pendingSpeakerFrames.clear()
            pendingSpeakerRmsSumDb = 0.0
            pendingSpeakerFrameCount = 0
            ownerStage1Tried = false
        }
        pendingSpeakerFrames.add(effectivePcm.copyOf())
        pendingSpeakerRmsSumDb += maxOf(acoustic.rmsDb, effectiveRmsDb).toDouble()
        pendingSpeakerFrameCount++
        uiCallbacks?.onAmplitudeChanged(amplitude * 0.45f)

        val now = clockMs()
        val strict = strictOwnerGateProvider()
        val bufferedMs = bufferedSpeakerDurationMs()
        if (!ownerStage1Tried && bufferedMs >= VoiceConfig.OWNER_EARLY_VERIFY_MS) {
            val avgDb = (pendingSpeakerRmsSumDb / pendingSpeakerFrameCount.coerceAtLeast(1)).toFloat()
            val dec = speakerGate.allow(
                pcm16kSegment = concatByteChunks(pendingSpeakerFrames),
                rmsDb = avgDb,
                noiseFloorDb = localVadGate.effectiveNoiseFloorDb(isHeadsetRoute()),
                headsetMic = isHeadsetRoute()
            )
            if (dec.allowed) {
                acceptContinuousOwnerTurn(ws, now, amplitude)
            } else if (dec.reason == "short_segment_deny") {
                // Keep buffering until SpeakerGate has enough speech duration to verify.
            } else if (dec.reason == "not_enrolled_deny") {
                rejectContinuousOwnerTurn(dec.reason, notifyHint = true)
            } else if (strict) {
                ownerStage1Tried = true
            } else {
                rejectContinuousOwnerTurn(dec.reason, notifyHint = false)
            }
        } else if (strict && ownerStage1Tried && bufferedMs >= VoiceConfig.OWNER_VERIFY_WINDOW_MS) {
            val avgDb = (pendingSpeakerRmsSumDb / pendingSpeakerFrameCount.coerceAtLeast(1)).toFloat()
            val dec = speakerGate.allow(
                pcm16kSegment = concatByteChunks(pendingSpeakerFrames),
                rmsDb = avgDb,
                noiseFloorDb = localVadGate.effectiveNoiseFloorDb(isHeadsetRoute()),
                headsetMic = isHeadsetRoute()
            )
            if (dec.allowed) {
                acceptContinuousOwnerTurn(ws, now, amplitude)
            } else {
                rejectContinuousOwnerTurn(dec.reason, notifyHint = true)
            }
        }
    }

    private fun bufferedSpeakerDurationMs(): Long =
        ((pendingSpeakerFrames.sumOf { it.size } / 2) * 1000L) / VoiceConfig.MIC_SAMPLE_RATE

    private fun evaluateManualVerifyStage(ws: VoiceAudioTransport, amplitude: Float) {
        val strict = strictOwnerGateProvider()
        val bufferedMs = bufferedSpeakerDurationMs()
        val minMs = maxOf(VoiceConfig.SPEAKER_MIN_SEGMENT_MS, VoiceConfig.OWNER_EARLY_VERIFY_MS)
        if (!ownerStage1Tried && bufferedMs >= minMs) {
            val avgDb = (pendingSpeakerRmsSumDb / pendingSpeakerFrameCount.coerceAtLeast(1)).toFloat()
            val dec = speakerGate.allow(
                pcm16kSegment = concatByteChunks(pendingSpeakerFrames),
                rmsDb = avgDb,
                noiseFloorDb = localVadGate.effectiveNoiseFloorDb(isHeadsetRoute()),
                headsetMic = isHeadsetRoute()
            )
            if (dec.allowed) {
                speakerPreStreamState = SpeakerPreStreamState.ALLOWED
                assistantTurnGate.onUserSpeechAccepted()
                uiCallbacks?.onUserTurnStarted()
                transitionTo(VoiceState.USER_SPEAKING, "local_vad_speaker_verified")
                uiCallbacks?.onAmplitudeChanged(amplitude)
                VoiceSessionLog.record("ACT", "activityStart reason=speaker_verified_stage1 preRoll=${pendingSpeakerPreRoll.size} buffered=${pendingSpeakerFrames.size}")
                ws.sendActivityStart()
                for (pre in pendingSpeakerPreRoll) ws.sendAudioChunk(pre)
                for (buf in pendingSpeakerFrames) ws.sendAudioChunk(buf)
                pendingSpeakerPreRoll = emptyList()
                pendingSpeakerFrames.clear()
                ownerStage1Tried = false
            } else if (dec.reason == "short_segment_deny") {
                // Never permanently reject an active utterance just because SpeakerGate needs more frames.
                return
            } else if (dec.reason == "not_enrolled_deny") {
                speakerPreStreamState = SpeakerPreStreamState.REJECTED
                speakerTurnRejected = true
                pendingSpeakerPreRoll = emptyList()
                pendingSpeakerFrames.clear()
                ownerStage1Tried = false
                VoiceDiagnostics.logBargeIn("rejected", "SPEAKER_GATE_PRE_STREAM", dec.reason)
                uiCallbacks?.onAmplitudeChanged(0f)
                uiCallbacks?.onOwnerVoiceRejected(NOT_ENROLLED_HINT)
                if (currentState != VoiceState.LISTENING) {
                    transitionTo(VoiceState.LISTENING, "speaker_gate_not_enrolled")
                }
            } else if (strict) {
                ownerStage1Tried = true
            } else {
                speakerPreStreamState = SpeakerPreStreamState.REJECTED
                speakerTurnRejected = true
                pendingSpeakerPreRoll = emptyList()
                pendingSpeakerFrames.clear()
                ownerStage1Tried = false
                VoiceDiagnostics.logBargeIn("rejected", "SPEAKER_GATE_PRE_STREAM", dec.reason)
                uiCallbacks?.onAmplitudeChanged(0f)
                if (currentState != VoiceState.LISTENING) {
                    transitionTo(VoiceState.LISTENING, "speaker_gate_pre_stream_rejected")
                }
            }
        } else if (strict && ownerStage1Tried && bufferedMs >= VoiceConfig.OWNER_VERIFY_WINDOW_MS) {
            val avgDb = (pendingSpeakerRmsSumDb / pendingSpeakerFrameCount.coerceAtLeast(1)).toFloat()
            val dec = speakerGate.allow(
                pcm16kSegment = concatByteChunks(pendingSpeakerFrames),
                rmsDb = avgDb,
                noiseFloorDb = localVadGate.effectiveNoiseFloorDb(isHeadsetRoute()),
                headsetMic = isHeadsetRoute()
            )
            if (dec.allowed) {
                speakerPreStreamState = SpeakerPreStreamState.ALLOWED
                assistantTurnGate.onUserSpeechAccepted()
                uiCallbacks?.onUserTurnStarted()
                transitionTo(VoiceState.USER_SPEAKING, "local_vad_speaker_verified_stage2")
                uiCallbacks?.onAmplitudeChanged(amplitude)
                VoiceSessionLog.record("ACT", "activityStart reason=speaker_verified_stage2 preRoll=${pendingSpeakerPreRoll.size} buffered=${pendingSpeakerFrames.size}")
                ws.sendActivityStart()
                for (pre in pendingSpeakerPreRoll) ws.sendAudioChunk(pre)
                for (buf in pendingSpeakerFrames) ws.sendAudioChunk(buf)
                pendingSpeakerPreRoll = emptyList()
                pendingSpeakerFrames.clear()
                ownerStage1Tried = false
            } else {
                speakerPreStreamState = SpeakerPreStreamState.REJECTED
                speakerTurnRejected = true
                pendingSpeakerPreRoll = emptyList()
                pendingSpeakerFrames.clear()
                ownerStage1Tried = false
                VoiceDiagnostics.logBargeIn("rejected", "SPEAKER_GATE_PRE_STREAM", dec.reason)
                uiCallbacks?.onAmplitudeChanged(0f)
                uiCallbacks?.onOwnerVoiceRejected(OWNER_REJECTED_HINT)
                if (currentState != VoiceState.LISTENING) {
                    transitionTo(VoiceState.LISTENING, "speaker_gate_pre_stream_rejected")
                }
            }
        }
    }

    private fun acceptContinuousOwnerTurn(ws: VoiceAudioTransport, now: Long, amplitude: Float) {
        // Per-utterance verification: never carry over a stale multi-turn lease.
        ownerVerifiedLeaseExpiresAtMs = 0L
        continuousTurnVerified = true
        continuousTurnRejected = false
        speakerTurnRejected = false
        speakerPreStreamState = SpeakerPreStreamState.ALLOWED
        assistantTurnGate.onUserSpeechAccepted()
        ownerStage1Tried = false
        spokenSentenceBuf.clear()
        uiCallbacks?.onSpokenSentenceUpdated("")
        uiCallbacks?.onUserTurnStarted()
        transitionTo(VoiceState.USER_SPEAKING, "continuous_owner_verified")
        for (pre in pendingSpeakerPreRoll) ws.sendAudioChunk(pre)
        for (buf in pendingSpeakerFrames) ws.sendAudioChunk(buf)
        pendingSpeakerPreRoll = emptyList()
        pendingSpeakerFrames.clear()
        continuousStreamedAnySpeech = true
        uiCallbacks?.onAmplitudeChanged(amplitude.coerceAtLeast(0.20f))
    }

    private fun rejectContinuousOwnerTurn(reason: String, notifyHint: Boolean) {
        continuousTurnRejected = true
        speakerTurnRejected = true
        ownerVerifiedLeaseExpiresAtMs = 0L
        speakerPreStreamState = SpeakerPreStreamState.REJECTED
        ownerStage1Tried = false
        pendingSpeakerPreRoll = emptyList()
        pendingSpeakerFrames.clear()
        localVadGate.reset()
        VoiceDiagnostics.logBargeIn("rejected", "SPEAKER_GATE_CONTINUOUS", reason)
        uiCallbacks?.onAmplitudeChanged(0f)
        if (notifyHint) {
            uiCallbacks?.onOwnerVoiceRejected(
                if (reason == "not_enrolled_deny") NOT_ENROLLED_HINT else OWNER_REJECTED_HINT
            )
        }
        if (currentState != VoiceState.LISTENING) {
            transitionTo(VoiceState.LISTENING, "continuous_non_owner_rejected")
        }
    }

    companion object {
        private const val TAG = "VoiceSessionController"
        const val OWNER_REJECTED_HINT = "Awaaz pehchani nahi gayi — dobara boliye"
        const val NOT_ENROLLED_HINT = "Voice Match setup karein (3 phrases) ya Settings me 'Respond only to my voice' band karein"
    }

    private fun handleStateTimeout(expectedState: VoiceState, generation: Long) {
        if (!sessionActive || generation != stateGeneration.get() || currentState != expectedState) return
        when (expectedState) {
            VoiceState.SPEAKING_BARGE_IN_PENDING -> {
                VoiceDiagnostics.logBargeIn("rejected", "CLASS_B", "watchdog_timeout_500ms")
                bargeInPolicy.reset()
                localVadGate.resetSpeakingCandidate()
                audioPlayer?.restoreFullVolume()
                val target = if (audioPlayer?.isPlaying() == true) prePendingState else VoiceState.LISTENING
                transitionTo(target, "barge_in_pending_timeout")
            }
            VoiceState.USER_SPEAKING -> {
                localVadGate.forceCloseOpenTurn()
                if (transport?.isManualActivityControl() == true) {
                    VoiceSessionLog.record("ACT", "activityEnd reason=user_speaking_timeout")
                }
                transport?.sendActivityEnd()
                transitionTo(VoiceState.PROCESSING, "user_speaking_timeout")
            }
            VoiceState.PROCESSING,
            VoiceState.SPEAKING,
            VoiceState.NOTIFICATION_READOUT -> {
                audioPlayer?.flush()
                currentTurnIsNotificationReadout = false
                bargeInPolicy.reset()
                fallbackToListening("${expectedState.name}_timeout")
            }
            else -> Unit
        }
    }

    private fun fallbackToListening(reason: String) {
        ownerVerifiedLeaseExpiresAtMs = 0L
        if (!sessionActive) {
            transitionTo(VoiceState.IDLE, reason)
            return
        }
        transitionTo(VoiceState.LISTENING, reason)
        scheduleNotificationPump()
    }

    private fun transitionTo(nextState: VoiceState, reason: String) {
        val prev = currentState
        currentState = nextState
        _state.value = nextState
        val gen = stateGeneration.incrementAndGet()
        if (prev != nextState) {
            VoiceDiagnostics.logStateChange(prev.name, nextState.name, reason)
        }
        syncCanonicalSessionState(nextState, reason)

        watchdogJob?.cancel()
        watchdogJob = when (nextState) {
            VoiceState.SPEAKING_BARGE_IN_PENDING -> launchWatchdog(
                VoiceConfig.STATE_TIMEOUT_BARGE_IN_PENDING_MS,
                nextState,
                gen
            )
            VoiceState.USER_SPEAKING -> launchWatchdog(
                VoiceConfig.STATE_TIMEOUT_USER_SPEAKING_MS,
                nextState,
                gen
            )
            VoiceState.PROCESSING -> launchWatchdog(
                if (isActionRunning) {
                    VoiceConfig.STATE_TIMEOUT_PROCESSING_ACTION_MS
                } else {
                    VoiceConfig.STATE_TIMEOUT_PROCESSING_MS
                },
                nextState,
                gen
            )
            VoiceState.SPEAKING -> launchWatchdog(
                VoiceConfig.STATE_TIMEOUT_SPEAKING_MS,
                nextState,
                gen
            )
            VoiceState.NOTIFICATION_READOUT -> launchWatchdog(
                VoiceConfig.STATE_TIMEOUT_NOTIFICATION_READOUT_MS,
                nextState,
                gen
            )
            VoiceState.IDLE,
            VoiceState.LISTENING -> null
        }

        notifyUi()
    }

    private fun syncCanonicalSessionState(legacy: VoiceState, reason: String) {
        when {
            !sessionActive -> sessionStateMachine.stop(reason)
            legacy == VoiceState.IDLE -> sessionStateMachine.stop(reason)
            isConnecting && legacy == VoiceState.LISTENING -> sessionStateMachine.beginReconnect(reason)
            silentStandby -> sessionStateMachine.sleep(reason)
            legacy == VoiceState.LISTENING ||
                legacy == VoiceState.USER_SPEAKING -> {
                if (sessionStateMachine.current == VoiceSessionState.RECONNECTING) {
                    sessionStateMachine.completeReconnect(reason)
                    val restored = sessionStateMachine.current
                    if (restored == VoiceSessionState.THINKING || restored == VoiceSessionState.SPEAKING) {
                        // Playback/thinking was flushed on disconnect; controller is listening again.
                        sessionStateMachine.transitionTo(VoiceSessionState.LISTENING, reason, force = true)
                    }
                } else if (sessionStateMachine.current == VoiceSessionState.SLEEPING) {
                    sessionStateMachine.wake(reason)
                } else {
                    sessionStateMachine.startListening(reason)
                }
            }
            legacy == VoiceState.PROCESSING -> {
                val cur = sessionStateMachine.current
                if (cur != VoiceSessionState.OFF && cur != VoiceSessionState.SLEEPING) {
                    sessionStateMachine.transitionTo(VoiceSessionState.THINKING, reason, force = true)
                }
            }
            legacy == VoiceState.SPEAKING ||
                legacy == VoiceState.SPEAKING_BARGE_IN_PENDING ||
                legacy == VoiceState.NOTIFICATION_READOUT -> {
                val cur = sessionStateMachine.current
                if (cur != VoiceSessionState.OFF && cur != VoiceSessionState.SLEEPING) {
                    sessionStateMachine.transitionTo(VoiceSessionState.SPEAKING, reason, force = true)
                }
            }
        }
    }

    private fun launchWatchdog(timeoutMs: Long, expectedState: VoiceState, generation: Long): Job? =
        actorScope?.launch {
            delay(timeoutMs)
            eventChannel?.trySend(VoiceEvent.StateTimeout(expectedState, generation))
        }

    private fun refreshProcessingWatchdog(timeoutMs: Long) {
        if (currentState != VoiceState.PROCESSING) return
        watchdogJob?.cancel()
        watchdogJob = launchWatchdog(timeoutMs, VoiceState.PROCESSING, stateGeneration.get())
    }

    private fun evaluateAecBanner() {
        val effects = lastEffectsReport
        val route = lastRouteInfo
        val aecStr = effects?.summaryString() ?: "uninitialized"
        val routeStr = route?.let { "${it.routeType.name}(${it.deviceName})" } ?: "unknown"
        VoiceDiagnostics.updateRouteAndEffects(aecStr, routeStr)
        val headset = route?.isHeadsetConnected == true
        val showHint = sessionActive && !headset && effects != null && (!effects.aecAvailable || !effects.aecEnabled)
        _aecUnavailableBanner.value = showHint
    }

    private fun notifyUi() {
        val connectingNow = isConnecting || (sessionActive && transport?.isSessionReady() != true)
        uiCallbacks?.onStateVisualChanged(currentState, mutedByUser, connectingNow)
    }
}
