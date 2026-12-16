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
 * HeadsetAudioRouter: Manages voice-communication audio routing & AudioFocus across:
 * 1. Bluetooth headsets / BLE / SCO earbuds
 * 2. Wired / USB headsets
 * 3. Device loudspeaker (TYPE_BUILTIN_SPEAKER) while keeping MODE_IN_COMMUNICATION active
 *    so hardware AEC receives the clean reference signal even without headphones.
 */
class HeadsetAudioRouter(
    private val context: Context,
    private val onAudioFocusChange: ((AudioFocusState) -> Unit)? = null,
    private val onRouteChanged: ((AudioRouteInfo) -> Unit)? = null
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
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var isRegistered = false
    private var isScoStarted = false
    private var hasFocus = false
    private var savedPreviousMode: Int? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    @Volatile
    private var cachedIsHeadsetConnected = false
    @Volatile
    private var cachedRouteInfo = AudioRouteInfo(AudioRouteType.SPEAKER, false, "Speaker")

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
                    if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                        Log.i(TAG, "Bluetooth SCO connected: microphone active on Bluetooth headset.")
                    } else if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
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
            if (savedPreviousMode == null) {
                savedPreviousMode = audioManager.mode
            }
            requestVoiceFocus()

            if (!isRegistered) {
                val filter = IntentFilter().apply {
                    addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                    addAction(Intent.ACTION_HEADSET_PLUG)
                    addAction("android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED")
                    addAction("android.bluetooth.adapter.action.STATE_CHANGED")
                }
                context.registerReceiver(headsetReceiver, filter)
                audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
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

    @Suppress("DEPRECATION")
    private fun requestVoiceFocus(force: Boolean = false) {
        if (hasFocus && !force) return
        // A live voice conversation is an ongoing call, not a one-shot command:
        // AUDIOFOCUS_GAIN is the correct long-lived focus. TRANSIENT_EXCLUSIVE can be
        // silently dropped when the screen locks on some OEMs, leaving the mic muted.
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
                .also { audioFocusRequest = it }
            audioManager.requestAudioFocus(req)
        } else {
            audioManager.requestAudioFocus(
                focusChangeListener,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
        hasFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        VoiceDiagnostics.logVoice('I', "audio_focus_request force=$force granted=$hasFocus code=$result")
    }

    /**
     * Re-asserts communication focus and the speaker/headset route after the screen
     * turns off/on, app switches back from another media app, or keyguard unlocks.
     */
    fun reassert(reason: String, forceFocus: Boolean = false) {
        VoiceDiagnostics.logVoice('I', "audio_route_reassert reason=$reason forceFocus=$forceFocus hasFocus=$hasFocus")
        runCatching { requestVoiceFocus(force = forceFocus) }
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

    @Suppress("DEPRECATION")
    private fun routeToOptimalAudio() {
        try {
            var btName = ""
            var wiredName = ""
            var hasBtHeadset = false
            var hasWiredHeadset = false

            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_ALL)
            for (dev in devices) {
                when (dev.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_HEARING_AID -> {
                        hasBtHeadset = true
                        if (btName.isBlank()) btName = dev.productName?.toString().orEmpty()
                    }
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET -> {
                        hasWiredHeadset = true
                        if (wiredName.isBlank()) wiredName = dev.productName?.toString().orEmpty()
                    }
                }
            }

            cachedIsHeadsetConnected = hasBtHeadset || hasWiredHeadset
            // Keep MODE_IN_COMMUNICATION active across all routes so AEC stays active even on loudspeaker.
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            val newInfo = when {
                hasBtHeadset -> {
                    Log.i(TAG, "Bluetooth headset detected ($btName). Routing communication audio...")
                    var setViaModernApi = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val btComm = audioManager.availableCommunicationDevices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                it.type == AudioDeviceInfo.TYPE_HEARING_AID
                        }
                        if (btComm != null) {
                            setViaModernApi = runCatching { audioManager.setCommunicationDevice(btComm) }
                                .getOrDefault(false)
                        }
                    }
                    if (!setViaModernApi && !isScoStarted) {
                        runCatching {
                            audioManager.startBluetoothSco()
                            audioManager.isBluetoothScoOn = true
                            isScoStarted = true
                        }
                    }
                    audioManager.isSpeakerphoneOn = false
                    AudioRouteInfo(AudioRouteType.BLUETOOTH, true, btName.ifBlank { "Bluetooth" })
                }
                hasWiredHeadset -> {
                    Log.i(TAG, "Wired/USB headset detected ($wiredName). Routing communication audio...")
                    stopBluetoothScoIfActive()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val wiredComm = audioManager.availableCommunicationDevices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                        }
                        if (wiredComm != null) {
                            runCatching { audioManager.setCommunicationDevice(wiredComm) }
                        }
                    }
                    audioManager.isSpeakerphoneOn = false
                    AudioRouteInfo(AudioRouteType.WIRED, true, wiredName.ifBlank { "Wired Headset" })
                }
                else -> {
                    Log.i(TAG, "No headset connected. Routing loudspeaker with MODE_IN_COMMUNICATION for AEC.")
                    stopBluetoothScoIfActive()
                    var speakerSetViaModernApi = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val speakerDev = audioManager.availableCommunicationDevices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        }
                        if (speakerDev != null) {
                            speakerSetViaModernApi = runCatching {
                                audioManager.setCommunicationDevice(speakerDev)
                            }.getOrDefault(false)
                        }
                    }
                    if (!speakerSetViaModernApi) {
                        audioManager.isSpeakerphoneOn = true
                    }
                    AudioRouteInfo(AudioRouteType.SPEAKER, false, "Loudspeaker")
                }
            }

            cachedRouteInfo = newInfo
            VoiceDiagnostics.updateRouteAndEffects(
                aecStatus = VoiceDiagnostics.snapshot.value.aecStatus,
                routeLabel = "${newInfo.routeType.name}(${newInfo.deviceName})"
            )
            onRouteChanged?.invoke(newInfo)
        } catch (e: Exception) {
            Log.e(TAG, "Error configuring audio routing: ${e.message}", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun stopBluetoothScoIfActive() {
        if (isScoStarted) {
            try {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping Bluetooth SCO: ${e.message}")
            }
            isScoStarted = false
        }
    }

    @Suppress("DEPRECATION")
    fun release() {
        try {
            stopBluetoothScoIfActive()
            if (isRegistered) {
                try { context.unregisterReceiver(headsetReceiver) } catch (_: Exception) {}
                try { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) } catch (_: Exception) {}
                isRegistered = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
            }
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = savedPreviousMode ?: AudioManager.MODE_NORMAL
            savedPreviousMode = null
            abandonVoiceFocus()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing HeadsetAudioRouter: ${e.message}")
        }
    }
}
