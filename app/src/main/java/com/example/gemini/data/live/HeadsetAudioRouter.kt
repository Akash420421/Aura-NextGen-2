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
    private val modeInCommValue: Int = AudioManager.MODE_IN_COMMUNICATION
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
        if (current == modeInCommValue) {
            setMode(modeNormalValue)
        }
    }

    fun beginAssistantPlayback(): Boolean {
        if (getMode() == modeInCommValue) {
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
        if (getMode() == modeInCommValue) {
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
        val deviceName: String = ""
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
         * When the Bluetooth communication route (SCO/BLE) is active, classic Bluetooth A2DP is
         * suspended by the platform, so SCO must be selected for output too (otherwise audio goes
         * into a suspended/dead A2DP pipe). When SCO is inactive, SCO is skipped entirely.
         */
        internal fun outputPriority(type: Int, scoActive: Boolean): Int? = when (type) {
            DEVICE_BLUETOOTH_SCO -> if (scoActive) 4 else null
            DEVICE_BLE_HEADSET -> if (scoActive) 6 else 12
            DEVICE_BLE_SPEAKER -> if (scoActive) 7 else 13
            DEVICE_HEARING_AID -> if (scoActive) 8 else 14
            DEVICE_BLUETOOTH_A2DP -> 10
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
         * headset or crisp built-in mic instead of hanging silently. When the Bluetooth
         * communication route is active (SCO/BLE), the headset mic is preferred over everything.
         */
        internal fun inputPriority(type: Int, scoActive: Boolean): Int? = when (type) {
            DEVICE_BLUETOOTH_SCO -> if (scoActive) 4 else null
            DEVICE_BLE_HEADSET -> if (scoActive) 6 else 16
            DEVICE_BLE_SPEAKER -> if (scoActive) 7 else 17
            DEVICE_HEARING_AID -> if (scoActive) 8 else 18
            DEVICE_WIRED_HEADSET -> 10
            DEVICE_USB_HEADSET -> 12
            DEVICE_USB_DEVICE -> 14
            DEVICE_BUILTIN_MIC -> 90
            else -> null
        }

        /** Device types that can carry a Bluetooth two-way voice/communication route. */
        internal fun isBluetoothCommunicationType(type: Int): Boolean = when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            DEVICE_BLE_HEADSET,
            DEVICE_BLE_SPEAKER,
            DEVICE_HEARING_AID -> true
            else -> false
        }

        /** Whether the router should activate the Bluetooth communication route for the active session. */
        internal fun shouldActivateBluetoothCommRoute(
            hasBtHeadset: Boolean,
            hasWiredHeadset: Boolean,
            inPhoneCall: Boolean
        ): Boolean = hasBtHeadset && !hasWiredHeadset && !inPhoneCall

        /** Whether Bluetooth communication audio (SCO or BLE) is currently active on the device. */
        internal fun isBluetoothCommRouteActive(scoOn: Boolean, commDeviceType: Int?): Boolean =
            scoOn || (commDeviceType != null && isBluetoothCommunicationType(commDeviceType))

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
        abandonTransientFocus = { abandonVoiceFocus() }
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
    private var lastScoActivationAttemptAtMs: Long = 0L
    @Volatile
    private var btScoRequested: Boolean = false
    @Volatile
    private var cachedBluetoothCommCaptureActive: Boolean = false
    @Volatile
    private var lastInPhoneCall: Boolean = false
    private var modeChangedListener: Any? = null

    private fun isRealPhoneCallActive(): Boolean {
        val mode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
    }

    /** Actual routable output selected for assistant playback (BT earbuds > wired/USB > speaker). */
    fun getPreferredOutputDevice(): AudioDeviceInfo? = preferredOutputDevice

    /** Actual routable input selected for mic capture (headset mic when present, else built-in mic). */
    fun getPreferredInputDevice(): AudioDeviceInfo? = preferredInputDevice

    /** True when the active route is a Bluetooth two-way communication route (SCO/BLE). */
    fun isBluetoothCommunicationCaptureActive(): Boolean = cachedBluetoothCommCaptureActive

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
                        // Allow the next routing pass to re-activate the Bluetooth communication route
                        // if the earbuds are still connected (throttled inside activateBluetoothCommunication).
                        lastCommunicationDeviceId = -1
                        btScoRequested = false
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
            focusPolicy.onSessionStart()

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

    /** Part 7 media coexistence: never snatch transient audio focus from Reels/YouTube unless explicitly enabled. */
    @Volatile
    var requestTransientFocusDuringPlayback: Boolean = false

    fun beginAssistantPlayback() {
        runCatching {
            routeToOptimalAudio()
            if (requestTransientFocusDuringPlayback) {
                focusPolicy.beginAssistantPlayback()
            }
        }
    }

    fun endAssistantPlayback() {
        if (requestTransientFocusDuringPlayback) {
            runCatching { focusPolicy.endAssistantPlayback() }
        }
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

    /**
     * Activates the Bluetooth two-way communication route so earbuds (AirPods etc.) capture
     * voice directly from the headset mic instead of the phone mic.
     * - API 31+: setCommunicationDevice(BT comm device) — only SCO/BLE/hearing aid types,
     *   never A2DP (which fails / causes silent routing).
     * - API <31: startBluetoothSco().
     */
    @Suppress("DEPRECATION")
    private fun activateBluetoothCommunication(
        outputDevices: Array<AudioDeviceInfo>,
        inputDevices: Array<AudioDeviceInfo>
    ): Boolean {
        if (isRealPhoneCallActive()) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val available = runCatching { audioManager.availableCommunicationDevices }
                    .getOrDefault(emptyList())
                val chosen = available.firstOrNull { isBluetoothCommunicationType(it.type) }
                    ?: inputDevices.firstOrNull { isBluetoothCommunicationType(it.type) }
                    ?: outputDevices.firstOrNull { isBluetoothCommunicationType(it.type) }
                if (chosen == null) return false
                val currentComm = runCatching { audioManager.communicationDevice }.getOrNull()
                if (currentComm != null && currentComm.id == chosen.id && isBluetoothCommunicationType(currentComm.type)) {
                    lastCommunicationDeviceId = chosen.id
                    return true
                }
                val now = System.currentTimeMillis()
                if (now - lastScoActivationAttemptAtMs < 1200L) return false
                lastScoActivationAttemptAtMs = now
                val ok = runCatching { audioManager.setCommunicationDevice(chosen) }.getOrDefault(false)
                if (ok) {
                    lastCommunicationDeviceId = chosen.id
                    Log.i(TAG, "Activated Bluetooth communication device type=${chosen.type} name=${chosen.productName}")
                } else {
                    Log.w(TAG, "setCommunicationDevice failed for type=${chosen.type} name=${chosen.productName}")
                }
                ok
            } else {
                if (runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false)) {
                    btScoRequested = true
                    return true
                }
                val now = System.currentTimeMillis()
                if (now - lastScoActivationAttemptAtMs < 1500L) return false
                lastScoActivationAttemptAtMs = now
                val ok = runCatching { audioManager.startBluetoothSco(); true }.getOrDefault(false)
                btScoRequested = ok
                Log.i(TAG, "startBluetoothSco requested=$ok")
                ok
            }
        } catch (e: Exception) {
            Log.w(TAG, "activateBluetoothCommunication failed: ${e.message}")
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun deactivateBluetoothCommunication() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val comm = runCatching { audioManager.communicationDevice }.getOrNull()
                if (lastCommunicationDeviceId != -1 || (comm != null && isBluetoothCommunicationType(comm.type))) {
                    runCatching { audioManager.clearCommunicationDevice() }
                }
            } else if (btScoRequested || runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false)) {
                runCatching { audioManager.stopBluetoothSco() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "deactivateBluetoothCommunication failed: ${e.message}")
        } finally {
            lastCommunicationDeviceId = -1
            lastScoActivationAttemptAtMs = 0L
            btScoRequested = false
        }
    }

    @Suppress("DEPRECATION")
    private fun routeToOptimalAudio() {
        try {
            val outputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val inputDevices = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS) }
                .getOrDefault(emptyArray())
            val headsetOutputs = outputDevices.filter { isHeadsetType(it.type) }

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

            // AirPods/BT earbuds: activate the two-way Bluetooth communication route (SCO on API<31,
            // setCommunicationDevice on API 31+) so the earbuds mic captures directly instead of the
            // phone mic. Never touch call audio during a real phone call, and prefer wired headsets.
            val shouldBtRoute = shouldActivateBluetoothCommRoute(hasBtHeadset, hasWiredHeadset, isRealPhoneCallActive())
            if (shouldBtRoute) {
                activateBluetoothCommunication(outputDevices, inputDevices)
            } else if (!isRealPhoneCallActive() &&
                (lastCommunicationDeviceId != -1 || btScoRequested) &&
                (hasWiredHeadset || !hasBtHeadset)
            ) {
                deactivateBluetoothCommunication()
            }

            val commDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { audioManager.communicationDevice }.getOrNull()
            } else {
                null
            }
            val commDeviceType = commDevice?.type
            val scoActive = isBluetoothCommRouteActive(
                scoOn = runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false),
                commDeviceType = commDeviceType
            )
            val btCommCaptureActive = hasBtHeadset && scoActive
            cachedBluetoothCommCaptureActive = btCommCaptureActive

            val bestHeadsetOutput = headsetOutputs
                .mapNotNull { dev -> outputPriority(dev.type, scoActive)?.let { dev to it } }
                .minByOrNull { it.second }?.first
            var bestOutput: AudioDeviceInfo? = bestHeadsetOutput
                ?: outputDevices.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    .mapNotNull { dev -> outputPriority(dev.type, scoActive)?.let { dev to it } }
                    .minByOrNull { it.second }?.first
                ?: outputDevices
                    .mapNotNull { dev -> outputPriority(dev.type, scoActive)?.let { dev to it } }
                    .minByOrNull { it.second }?.first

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
            var bestInput: AudioDeviceInfo? = compatibleInputs
                .mapNotNull { dev -> inputPriority(dev.type, scoActive)?.let { dev to it } }
                .minByOrNull { it.second }?.first
                ?: inputDevices.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                    .mapNotNull { dev -> inputPriority(dev.type, scoActive)?.let { dev to it } }
                    .minByOrNull { it.second }?.first
                ?: inputDevices
                    .mapNotNull { dev -> inputPriority(dev.type, scoActive)?.let { dev to it } }
                    .minByOrNull { it.second }?.first

            if (btCommCaptureActive) {
                // Use the actual active Bluetooth communication device. If Android does not list a
                // matching SCO/BLE device in getDevices(), leave the preferred device null so the
                // platform communication route (not A2DP/built-in mic) handles routing.
                val commOut = commDevice?.takeIf { isBluetoothCommunicationType(it.type) }
                bestOutput = commOut ?: headsetOutputs
                    .filter { isBluetoothCommunicationType(it.type) }
                    .mapNotNull { dev -> outputPriority(dev.type, true)?.let { dev to it } }
                    .minByOrNull { it.second }?.first
                bestInput = compatibleInputs
                    .filter { isBluetoothCommunicationType(it.type) }
                    .mapNotNull { dev -> inputPriority(dev.type, true)?.let { dev to it } }
                    .minByOrNull { it.second }?.first
            }

            preferredOutputDevice = bestOutput
            preferredInputDevice = bestInput

            cachedIsHeadsetConnected = headsetConnected
            if (isRealPhoneCallActive()) {
                if (!lastInPhoneCall) {
                    lastInPhoneCall = true
                    onPhoneCallStateChanged?.invoke(true)
                }
                return
            } else if (lastInPhoneCall) {
                lastInPhoneCall = false
                onPhoneCallStateChanged?.invoke(false)
            }
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }

            // Only a valid Bluetooth communication device (SCO/BLE/hearing aid) is ever passed to
            // setCommunicationDevice(); A2DP is never used. AudioManager stays in MODE_NORMAL and
            // AudioRecord/AudioTrack also receive explicit preferred devices.

            val newInfo = when {
                hasBtHeadset -> AudioRouteInfo(AudioRouteType.BLUETOOTH, true, btName.ifBlank { "Bluetooth" })
                hasWiredHeadset -> AudioRouteInfo(AudioRouteType.WIRED, true, wiredName.ifBlank { "Wired Headset" })
                else -> AudioRouteInfo(AudioRouteType.SPEAKER, false, "Loudspeaker")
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
            deactivateBluetoothCommunication()
            preferredOutputDevice = null
            preferredInputDevice = null
            focusPolicy.onSessionStop()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing HeadsetAudioRouter: ${e.message}")
        }
    }
}
