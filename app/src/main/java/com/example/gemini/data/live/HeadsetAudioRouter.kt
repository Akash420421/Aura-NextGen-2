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

    @Suppress("DEPRECATION")
    private fun routeToOptimalAudio() {
        try {
            var btName = ""
            var wiredName = ""
            var hasBtHeadset = false
            var hasWiredHeadset = false

            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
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
            if (devices.isEmpty()) {
                hasBtHeadset = runCatching { audioManager.isBluetoothA2dpOn || audioManager.isBluetoothScoOn }.getOrDefault(false)
                hasWiredHeadset = runCatching { audioManager.isWiredHeadsetOn }.getOrDefault(false)
            }

            cachedIsHeadsetConnected = hasBtHeadset || hasWiredHeadset
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }

            val newInfo = when {
                hasBtHeadset -> AudioRouteInfo(AudioRouteType.BLUETOOTH, true, btName.ifBlank { "Bluetooth" })
                hasWiredHeadset -> AudioRouteInfo(AudioRouteType.WIRED, true, wiredName.ifBlank { "Wired Headset" })
                else -> AudioRouteInfo(AudioRouteType.SPEAKER, false, "Loudspeaker")
            }

            val routeChanged = newInfo != cachedRouteInfo
            cachedRouteInfo = newInfo
            if (routeChanged) {
                Log.i(TAG, "Audio route updated -> ${newInfo.routeType.name} (${newInfo.deviceName})")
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
                isRegistered = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
            }
            focusPolicy.onSessionStop()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing HeadsetAudioRouter: ${e.message}")
        }
    }
}
