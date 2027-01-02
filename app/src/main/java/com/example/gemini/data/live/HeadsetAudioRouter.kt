package com.example.gemini.data.live

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * Pure focus/mode lifecycle coordinator for [HeadsetAudioRouter], testable on pure JVM.
 * Never holds global `MODE_IN_COMMUNICATION` or persistent `AUDIOFOCUS_GAIN` across the session;
 * acquires transient ducking focus ONLY while assistant audio is actively playing.
 */
internal class AssistantAudioFocusPolicy(
    private val getMode: () -> Int,
    private val setMode: (Int) -> Unit,
    private val requestTransientDuckFocus: () -> Boolean,
    private val abandonTransientFocus: () -> Unit,
    private val modeNormalValue: Int = AudioManager.MODE_NORMAL,
    private val modeInCommValue: Int = AudioManager.MODE_IN_COMMUNICATION,
    private val preserveModeInComm: Boolean = false
) {
    var savedPreviousMode: Int? = null
        private set
    var isPlaybackFocusHeld: Boolean = false
        private set

    fun onSessionStart() {
        val current = getMode()
        if (savedPreviousMode == null) {
            savedPreviousMode = current
        }
        if (!preserveModeInComm && current == modeInCommValue) {
            setMode(modeNormalValue)
        }
    }

    fun beginAssistantPlayback(): Boolean {
        if (!preserveModeInComm && getMode() == modeInCommValue) {
            setMode(modeNormalValue)
        }
        if (!isPlaybackFocusHeld) {
            isPlaybackFocusHeld = requestTransientDuckFocus()
        }
        return isPlaybackFocusHeld
    }

    fun endAssistantPlayback() {
        if (isPlaybackFocusHeld) {
            abandonTransientFocus()
            isPlaybackFocusHeld = false
        }
        if (!preserveModeInComm && getMode() == modeInCommValue) {
            setMode(modeNormalValue)
        }
    }

    fun onFocusLostPermanently() {
        isPlaybackFocusHeld = false
    }

    fun onSessionStop() {
        endAssistantPlayback()
        val targetMode = savedPreviousMode?.takeIf { it != modeInCommValue } ?: modeNormalValue
        if (getMode() != targetMode) {
            setMode(targetMode)
        }
        savedPreviousMode = null
    }
}

/**
 * HeadsetAudioRouter: Manages assistant playback transient AudioFocus & route detection across:
 * 1. Bluetooth headsets / BLE / A2DP earbuds
 * 2. Wired / USB headsets
 * 3. Device loudspeaker (TYPE_BUILTIN_SPEAKER)
 * Keeps global audio mode out of MODE_IN_COMMUNICATION so Reels/media audio never mutes.
 */
class HeadsetAudioRouter(
    private val context: Context,
    private val onAudioFocusChange: ((AudioFocusState) -> Unit)? = null,
    private val onRouteChanged: ((AudioRouteInfo) -> Unit)? = null,
    private val onPhoneCallStateChanged: ((inPhoneCall: Boolean) -> Unit)? = null
) {

    enum class AudioFocusState {
        GAINED,
        LOST_TRANSIENT,
        LOST_TRANSIENT_CAN_DUCK,
        LOST
    }

    enum class AudioRouteType {
        BLUETOOTH,
        WIRED,
        SPEAKER
    }

    data class AudioRouteInfo(
        val routeType: AudioRouteType,
        val isHeadsetConnected: Boolean,
        val deviceName: String = "",
        val usingPhoneMicFallback: Boolean = false
    )

    companion object {
        private const val TAG = "HeadsetAudioRouter"

        internal const val DEVICE_BUILTIN_SPEAKER = 2
        internal const val DEVICE_WIRED_HEADSET = 3
        internal const val DEVICE_WIRED_HEADPHONES = 4
        internal const val DEVICE_BLUETOOTH_SCO = 7
        internal const val DEVICE_BLUETOOTH_A2DP = 8
        internal const val DEVICE_USB_DEVICE = 11
        internal const val DEVICE_BUILTIN_MIC = 15
        internal const val DEVICE_USB_HEADSET = 22
        internal const val DEVICE_HEARING_AID = 23
        internal const val DEVICE_BLE_HEADSET = 26
        internal const val DEVICE_BLE_SPEAKER = 27

        /**
         * Pure-Kotlin output priority helper (JVM testable).
         * In MODE_NORMAL + USAGE_MEDIA, Aura never starts SCO; selecting TYPE_BLUETOOTH_SCO
         * when SCO is inactive routes audio into a dead silent pipe on AirPods/BT earbuds.
         */
        internal fun outputPriority(type: Int, scoActive: Boolean): Int? = when (type) {
            DEVICE_BLUETOOTH_A2DP -> 10
            DEVICE_BLE_HEADSET -> 12
            DEVICE_BLE_SPEAKER -> 13
            DEVICE_HEARING_AID -> 14
            DEVICE_BLUETOOTH_SCO -> if (scoActive) 15 else null
            DEVICE_WIRED_HEADSET -> 20
            DEVICE_WIRED_HEADPHONES -> 22
            DEVICE_USB_HEADSET -> 24
            DEVICE_USB_DEVICE -> 26
            DEVICE_BUILTIN_SPEAKER -> 90
            else -> null
        }

        /**
         * Pure-Kotlin input priority helper (JVM testable).
         * Excludes unstarted TYPE_BLUETOOTH_SCO so AudioRecord falls back to wired/USB/BLE
         * headset or crisp built-in mic instead of hanging silently.
         */
        internal fun inputPriority(type: Int, scoActive: Boolean): Int? = when (type) {
            DEVICE_WIRED_HEADSET -> 10
            DEVICE_USB_HEADSET -> 12
            DEVICE_USB_DEVICE -> 14
            DEVICE_BLE_HEADSET -> 16
            DEVICE_BLUETOOTH_SCO -> if (scoActive) 18 else null
            DEVICE_BUILTIN_MIC -> 90
            else -> null
        }

        internal fun selectPreferredOutputType(types: List<Int>, scoActive: Boolean): Int? =
            types.mapNotNull { t -> outputPriority(t, scoActive)?.let { t to it } }
                .minByOrNull { it.second }?.first

        internal fun selectPreferredInputType(types: List<Int>, scoActive: Boolean): Int? =
            types.mapNotNull { t -> inputPriority(t, scoActive)?.let { t to it } }
                .minByOrNull { it.second }?.first

        /** Human-readable summary of currently connected output/input devices for status replies. */
        fun describeBestRouteSummary(context: Context): String {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return "speaker"
            val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrDefault(emptyArray())
            val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrDefault(emptyArray())
            fun isBt(type: Int): Boolean = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                type == AudioDeviceInfo.TYPE_HEARING_AID
            fun isWired(type: Int): Boolean = type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_DEVICE
            val btOut = outputs.firstOrNull { isBt(it.type) }
            val wiredOut = outputs.firstOrNull { isWired(it.type) }
            val speakerOut = outputs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            val headsetMic = inputs.any { isBt(it.type) || isWired(it.type) }
            val parts = mutableListOf<String>()
            when {
                btOut != null -> parts += "Bluetooth output (${btOut.productName?.toString().orEmpty().ifBlank { "earbuds" }})"
                wiredOut != null -> parts += "Wired/USB output"
                else -> parts += if (speakerOut) "Speaker" else "Default output"
            }
            parts += if (headsetMic) "headset mic preferred" else "built-in mic"
            return parts.joinToString(", ")
        }
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var isRegistered = false
    private var hasFocus = false
    private var audioFocusRequest: AudioFocusRequest? = null
    private val focusPolicy = AssistantAudioFocusPolicy(
        getMode = { runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL) },
        setMode = { m -> runCatching { audioManager.mode = m } },
        requestTransientDuckFocus = { requestTransientAssistantFocus() },
        abandonTransientFocus = { abandonVoiceFocus() },
        preserveModeInComm = true
    )

    @Volatile
    private var cachedIsHeadsetConnected = false
    @Volatile
    private var cachedRouteInfo = AudioRouteInfo(AudioRouteType.SPEAKER, false, "Speaker")
    @Volatile
    private var preferredOutputDevice: AudioDeviceInfo? = null
    @Volatile
    private var preferredInputDevice: AudioDeviceInfo? = null
    @Volatile
    private var lastCommunicationDeviceId: Int = -1
    @Volatile
    private var activeCommunicationDevice: AudioDeviceInfo? = null
    @Volatile
    private var lastInPhoneCall: Boolean = false
    private var modeChangedListener: Any? = null
    @Volatile
    private var isSessionActive: Boolean = false
    @Volatile
    private var savedModeBeforeSession: Int? = null
    @Volatile
    private var bluetoothScoStartedBySession: Boolean = false

    private fun isRealPhoneCallActive(): Boolean {
        val mode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
    }

    /** Actual routable output selected for assistant playback (BT earbuds > wired/USB > speaker). */
    fun getPreferredOutputDevice(): AudioDeviceInfo? = preferredOutputDevice

    /** Actual routable input selected for mic capture (headset mic when present, else built-in mic). */
    fun getPreferredInputDevice(): AudioDeviceInfo? = preferredInputDevice

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                VoiceDiagnostics.logVoice('I', "audio_focus GAIN")
                routeToOptimalAudio()
                onAudioFocusChange?.invoke(AudioFocusState.GAINED)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                VoiceDiagnostics.logVoice('I', "audio_focus LOSS_TRANSIENT")
                onAudioFocusChange?.invoke(AudioFocusState.LOST_TRANSIENT)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                VoiceDiagnostics.logVoice('I', "audio_focus LOSS_TRANSIENT_CAN_DUCK")
                onAudioFocusChange?.invoke(AudioFocusState.LOST_TRANSIENT_CAN_DUCK)
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                focusPolicy.onFocusLostPermanently()
                VoiceDiagnostics.logVoice('W', "audio_focus LOSS")
                onAudioFocusChange?.invoke(AudioFocusState.LOST)
            }
        }
    }

    private val headsetReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            Log.d(TAG, "Audio broadcast received: $action")
            when (action) {
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    val state = intent.getIntExtra(
                        AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_ERROR
                    )
                    if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
                        Log.i(TAG, "Bluetooth SCO disconnected.")
                        routeToOptimalAudio()
                    }
                }
                Intent.ACTION_HEADSET_PLUG -> {
                    val state = intent.getIntExtra("state", -1)
                    Log.i(TAG, "Wired headset plug state changed: state=$state")
                    routeToOptimalAudio()
                }
                else -> routeToOptimalAudio()
            }
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            Log.d(TAG, "Audio device added, re-routing audio...")
            routeToOptimalAudio()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            Log.d(TAG, "Audio device removed, re-routing audio...")
            routeToOptimalAudio()
        }
    }

    fun start(): Boolean {
        return try {
            isSessionActive = true
            if (savedModeBeforeSession == null) {
                savedModeBeforeSession = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            }
            // Spec: voice conversation runs in MODE_IN_COMMUNICATION for AEC/NS/AGC call audio.
            if (!isRealPhoneCallActive()) {
                runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
            }

            if (!isRegistered) {
                val filter = IntentFilter().apply {
                    addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                    addAction(Intent.ACTION_HEADSET_PLUG)
                    addAction("android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED")
                    addAction("android.bluetooth.adapter.action.STATE_CHANGED")
                }
                context.registerReceiver(headsetReceiver, filter)
                audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val listener = AudioManager.OnModeChangedListener { mode ->
                        val inCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
                        if (inCall != lastInPhoneCall) {
                            lastInPhoneCall = inCall
                            VoiceDiagnostics.logVoice('I', "phone_call_mode changed mode=$mode inCall=$inCall")
                            onPhoneCallStateChanged?.invoke(inCall)
                        }
                    }
                    modeChangedListener = listener
                    runCatching {
                        audioManager.addOnModeChangedListener(context.mainExecutor, listener)
                    }.onFailure { Log.w(TAG, "addOnModeChangedListener failed: ${it.message}") }
                }
                lastInPhoneCall = isRealPhoneCallActive()
                if (lastInPhoneCall) {
                    onPhoneCallStateChanged?.invoke(true)
                }
                isRegistered = true
            }

            routeToOptimalAudio()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error starting HeadsetAudioRouter: ${e.message}", e)
            false
        }
    }

    fun isHeadsetConnected(): Boolean = cachedIsHeadsetConnected

    fun currentRouteInfo(): AudioRouteInfo = cachedRouteInfo

    /** Acquires transient duck focus and ducks STREAM_MUSIC while Aura actively speaks. */
    @Volatile
    var requestTransientFocusDuringPlayback: Boolean = true

    fun beginAssistantPlayback(duckMusic: Boolean = true) {
        runCatching {
            if (isSessionActive) ensureCommunicationModeAndDevice()
            routeToOptimalAudio()
            if (duckMusic) {
                if (requestTransientFocusDuringPlayback) {
                    focusPolicy.beginAssistantPlayback()
                }
                MusicDuckController.duckIfMusicPlaying(context, "assistant_speaking")
            }
        }.onFailure { Log.w(TAG, "beginAssistantPlayback error: ${it.message}") }
    }

    fun endAssistantPlayback() {
        // Keep MODE_IN_COMMUNICATION while the call session is alive; restored on release().
        runCatching {
            focusPolicy.endAssistantPlayback()
            MusicDuckController.restoreIfDucked(context, "assistant_stopped")
        }.onFailure { Log.w(TAG, "endAssistantPlayback error: ${it.message}") }
    }

    @Suppress("DEPRECATION")
    private fun requestTransientAssistantFocus(): Boolean {
        if (hasFocus) return true
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
                .also { audioFocusRequest = it }
            audioManager.requestAudioFocus(req)
        } else {
            audioManager.requestAudioFocus(
                focusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }
        hasFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        VoiceDiagnostics.logVoice('I', "audio_focus_transient_duck granted=$hasFocus code=$result")
        return hasFocus
    }

    /**
     * Refreshes detected audio route without forcing global call mode or grabbing persistent focus.
     */
    fun reassert(reason: String, forceFocus: Boolean = false) {
        VoiceDiagnostics.logVoice('I', "audio_route_refresh reason=$reason hasFocus=$hasFocus")
        runCatching { routeToOptimalAudio() }
    }

    fun hasAudioFocus(): Boolean = hasFocus

    @Suppress("DEPRECATION")
    private fun abandonVoiceFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                audioManager.abandonAudioFocus(focusChangeListener)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error abandoning audio focus: ${e.message}")
        } finally {
            hasFocus = false
        }
    }

    private fun isBluetoothDeviceType(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        DEVICE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HEARING_AID -> true
        else -> false
    }

    private fun isWiredDeviceType(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET -> true
        else -> false
    }

    private fun isHeadsetType(type: Int): Boolean = isBluetoothDeviceType(type) || isWiredDeviceType(type)

    /** Devices that can carry two-way call audio as an Android communication device. */
    private fun isCommunicationHeadsetType(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_HEARING_AID -> true
        else -> false
    }

    /**
     * Spec call-mode commit: MODE_IN_COMMUNICATION + Android 12+ setCommunicationDevice()
     * (Bluetooth/BLE/wired headset mic preferred, built-in speaker otherwise) or pre-12
     * startBluetoothSco() for Bluetooth headset mic. Always restored in release().
     */
    @Suppress("DEPRECATION")
    private fun ensureCommunicationModeAndDevice() {
        if (!isSessionActive || isRealPhoneCallActive()) return
        if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
            runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
        }
        val outputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrDefault(emptyArray())
        val inputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS) }
            .getOrDefault(emptyArray())
        val hasBtHeadset = outputs.any { isBluetoothDeviceType(it.type) } ||
            inputs.any { isBluetoothDeviceType(it.type) }
        val hasHeadset = hasBtHeadset || outputs.any { isWiredDeviceType(it.type) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commDevices: List<AudioDeviceInfo> = runCatching {
                audioManager.availableCommunicationDevices.toList()
            }.getOrDefault(emptyList())
            val chosen: AudioDeviceInfo? = if (hasHeadset) {
                commDevices.filter { isCommunicationHeadsetType(it.type) }
                    .mapNotNull { dev -> inputPriority(dev.type, scoActive = true)?.let { dev to it } }
                    .minByOrNull { it.second }?.first
            } else {
                commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            }
            if (chosen != null && chosen.id != lastCommunicationDeviceId) {
                val ok = runCatching { audioManager.setCommunicationDevice(chosen) }.getOrDefault(false)
                if (ok) {
                    lastCommunicationDeviceId = chosen.id
                    activeCommunicationDevice = chosen
                    VoiceDiagnostics.logVoice('I', "comm_device_set type=${chosen.type} name=${chosen.productName}")
                } else {
                    activeCommunicationDevice = null
                    VoiceDiagnostics.logVoice('W', "comm_device_set_failed type=${chosen.type}")
                }
            } else if (chosen != null) {
                activeCommunicationDevice = chosen
            } else if (chosen == null && lastCommunicationDeviceId != -1) {
                runCatching { audioManager.clearCommunicationDevice() }
                lastCommunicationDeviceId = -1
                activeCommunicationDevice = null
            } else {
                activeCommunicationDevice = null
            }
        } else if (hasBtHeadset) {
            activeCommunicationDevice = null
            if (!runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false)) {
                runCatching { audioManager.startBluetoothSco() }
                bluetoothScoStartedBySession = true
            }
            runCatching { audioManager.isBluetoothScoOn = true }
        } else if (bluetoothScoStartedBySession) {
            runCatching { audioManager.stopBluetoothSco() }
            runCatching { audioManager.isBluetoothScoOn = false }
            bluetoothScoStartedBySession = false
        }
    }

    @Suppress("DEPRECATION")
    private fun routeToOptimalAudio() {
        try {
            val outputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val inputDevices = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS) }
                .getOrDefault(emptyArray())
            val scoActive = runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false)

            val headsetOutputs = outputDevices.filter { isHeadsetType(it.type) }
            val bestHeadsetOutput = headsetOutputs
                .mapNotNull { dev -> outputPriority(dev.type, scoActive)?.let { dev to it } }
                .minByOrNull { it.second }?.first
            val bestOutput = bestHeadsetOutput
                ?: outputDevices.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    .mapNotNull { dev -> outputPriority(dev.type, scoActive)?.let { dev to it } }
                    .minByOrNull { it.second }?.first
                ?: outputDevices
                    .mapNotNull { dev -> outputPriority(dev.type, scoActive)?.let { dev to it } }
                    .minByOrNull { it.second }?.first

            var hasBtHeadset = false
            var hasWiredHeadset = false
            var btName = ""
            var wiredName = ""
            for (dev in headsetOutputs) {
                if (isBluetoothDeviceType(dev.type)) {
                    hasBtHeadset = true
                    if (btName.isBlank()) btName = dev.productName?.toString().orEmpty()
                } else if (isWiredDeviceType(dev.type)) {
                    hasWiredHeadset = true
                    if (wiredName.isBlank()) wiredName = dev.productName?.toString().orEmpty()
                }
            }
            if (headsetOutputs.isEmpty() && outputDevices.isEmpty()) {
                hasBtHeadset = runCatching { audioManager.isBluetoothA2dpOn || audioManager.isBluetoothScoOn }.getOrDefault(false)
                hasWiredHeadset = runCatching { audioManager.isWiredHeadsetOn }.getOrDefault(false)
            }

            val headsetConnected = hasBtHeadset || hasWiredHeadset
            val wantBluetoothInput = hasBtHeadset && !hasWiredHeadset ||
                (hasBtHeadset && bestOutput?.type?.let { isBluetoothDeviceType(it) } == true)
            val compatibleInputs = if (headsetConnected) {
                inputDevices.filter { dev ->
                    val type = dev.type
                    when {
                        wantBluetoothInput && isBluetoothDeviceType(type) -> true
                        isWiredDeviceType(type) -> true
                        type == AudioDeviceInfo.TYPE_USB_HEADSET || type == AudioDeviceInfo.TYPE_USB_DEVICE -> true
                        else -> false
                    }
                }
            } else {
                emptyList()
            }
            val bestInput = compatibleInputs
                .mapNotNull { dev -> inputPriority(dev.type, scoActive)?.let { dev to it } }
                .minByOrNull { it.second }?.first
                ?: inputDevices.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                    .mapNotNull { dev -> inputPriority(dev.type, scoActive)?.let { dev to it } }
                    .minByOrNull { it.second }?.first
                ?: inputDevices
                    .mapNotNull { dev -> inputPriority(dev.type, scoActive)?.let { dev to it } }
                    .minByOrNull { it.second }?.first

            cachedIsHeadsetConnected = headsetConnected
            if (isRealPhoneCallActive()) {
                preferredOutputDevice = bestOutput
                preferredInputDevice = bestInput
                if (!lastInPhoneCall) {
                    lastInPhoneCall = true
                    onPhoneCallStateChanged?.invoke(true)
                }
                return
            } else if (lastInPhoneCall) {
                lastInPhoneCall = false
                onPhoneCallStateChanged?.invoke(false)
            }
            ensureCommunicationModeAndDevice()

            // On Android 12+ honor the exact communication device selected for the call session
            // for both AudioTrack and AudioRecord so earbud mic + earbud playback stay aligned.
            val commDevice = activeCommunicationDevice
            val commHeadset = commDevice?.takeIf { isCommunicationHeadsetType(it.type) }
            preferredOutputDevice = commHeadset ?: bestOutput
            preferredInputDevice = commHeadset ?: bestInput

            val usingPhoneMicFallback = headsetConnected &&
                preferredInputDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
            if (usingPhoneMicFallback) {
                VoiceDiagnostics.logVoice('I', "headset_connected_phone_mic_fallback route=$bestOutput")
            }

            val newInfo = when {
                hasBtHeadset -> AudioRouteInfo(AudioRouteType.BLUETOOTH, true, btName.ifBlank { "Bluetooth" }, usingPhoneMicFallback)
                hasWiredHeadset -> AudioRouteInfo(AudioRouteType.WIRED, true, wiredName.ifBlank { "Wired Headset" }, usingPhoneMicFallback)
                else -> AudioRouteInfo(AudioRouteType.SPEAKER, false, "Loudspeaker", usingPhoneMicFallback)
            }

            val routeChanged = newInfo != cachedRouteInfo
            cachedRouteInfo = newInfo
            if (routeChanged) {
                Log.i(TAG, "Audio route updated -> ${newInfo.routeType.name} (${newInfo.deviceName}) out=${bestOutput?.type}/${bestOutput?.productName} in=${bestInput?.type}/${bestInput?.productName}")
                VoiceDiagnostics.updateRouteAndEffects(
                    aecStatus = VoiceDiagnostics.snapshot.value.aecStatus,
                    routeLabel = "${newInfo.routeType.name}(${newInfo.deviceName})"
                )
            }
            onRouteChanged?.invoke(newInfo)
        } catch (e: Exception) {
            Log.e(TAG, "Error configuring audio routing: ${e.message}", e)
        }
    }

    @Suppress("DEPRECATION")
    fun release() {
        try {
            endAssistantPlayback()
            if (isRegistered) {
                try { context.unregisterReceiver(headsetReceiver) } catch (_: Exception) {}
                try { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) } catch (_: Exception) {}
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (modeChangedListener as? AudioManager.OnModeChangedListener)?.let { listener ->
                        runCatching { audioManager.removeOnModeChangedListener(listener) }
                    }
                    modeChangedListener = null
                }
                isRegistered = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lastCommunicationDeviceId != -1) {
                try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
            }
            if (bluetoothScoStartedBySession) {
                runCatching { audioManager.stopBluetoothSco() }
                runCatching { audioManager.isBluetoothScoOn = false }
                bluetoothScoStartedBySession = false
            }
            // Restore the exact audio mode that existed before the voice session so media apps
            // (Reels/YouTube) keep playing untouched after the session ends.
            val targetMode = savedModeBeforeSession?.takeIf { it != AudioManager.MODE_IN_COMMUNICATION }
                ?: AudioManager.MODE_NORMAL
            runCatching {
                if (audioManager.mode != AudioManager.MODE_IN_CALL && audioManager.mode != AudioManager.MODE_RINGTONE) {
                    audioManager.mode = targetMode
                }
            }
            savedModeBeforeSession = null
            isSessionActive = false
            preferredOutputDevice = null
            preferredInputDevice = null
            activeCommunicationDevice = null
            lastCommunicationDeviceId = -1
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing HeadsetAudioRouter: ${e.message}")
        }
    }
}
