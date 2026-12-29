package com.example.gemini.data.live

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.gemini.MainActivity
import com.example.gemini.R
import com.example.gemini.data.vision.ScreenCaptureManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * AuraLiveVoiceService: Keeps the Gemini Live duplex audio session, microphone,
 * and WebSocket alive when Aura AI is minimized or when Jarvis is controlling
 * other apps (WhatsApp, Chrome, YouTube, etc.) on the user's phone.
 */
class AuraLiveVoiceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var statusJob: Job? = null
    private var petAmpJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    data class VoiceNotificationSpec(
        val channelId: String,
        val channelName: String,
        val channelImportance: Int,
        val category: String,
        val title: String,
        val text: String,
        val actionLabel: String,
        val ongoing: Boolean,
        val lockscreenVisibility: Int
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = this
        ensureChannel()

        if (intent?.action == ACTION_STOP) {
            AuraLiveVoiceManager.stopSession()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_INTERRUPT) {
            AuraLiveVoiceManager.interruptSpeech()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_MUTE_TOGGLE) {
            AuraLiveVoiceManager.toggleMute()
            return START_NOT_STICKY
        }

        val started = ensureForegroundService("Voice Mode active")

        if (!started) {
            android.util.Log.w(TAG, "Live Voice Service could not go foreground")
            stopSelf()
            return START_NOT_STICKY
        }

        if (wakeLock == null) {
            runCatching {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aura:live-voice-session").apply {
                    setReferenceCounted(false)
                    acquire(WAKELOCK_TIMEOUT_MS)
                }
            }
        }

        // Screen-off Wi-Fi power save can stall the Gemini Live WebSocket. A high-perf /
        // low-latency Wi-Fi lock keeps duplex audio flowing while the phone is locked.
        if (wifiLock == null) {
            runCatching {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "aura:live-voice-wifi")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }

        statusJob?.cancel()
        var previousPhase = AuraLiveVoiceManager.phase.value
        statusJob = scope.launch {
            AuraLiveVoiceManager.phase.collectLatest { phase ->
                if (VoiceFeatureFlags.voiceCues.value) {
                    if ((previousPhase == AuraLiveVoiceManager.Phase.CONNECTING || previousPhase == AuraLiveVoiceManager.Phase.IDLE) &&
                        (phase == AuraLiveVoiceManager.Phase.IDLE_READY || phase == AuraLiveVoiceManager.Phase.LISTENING)
                    ) {
                        VoiceCues.playReadyChime(applicationContext)
                    } else if (previousPhase != AuraLiveVoiceManager.Phase.IDLE && phase == AuraLiveVoiceManager.Phase.IDLE) {
                        VoiceCues.playEndChime(applicationContext)
                    }
                }
                previousPhase = phase

                if (phase == AuraLiveVoiceManager.Phase.IDLE && !AuraLiveVoiceManager.isSessionRequestedActive()) {
                    com.example.gemini.ui.voice.PetCompanionOverlay.hideAndDestroy()
                    stopSelf()
                    return@collectLatest
                }
                val fgPkgNow = com.example.gemini.data.automation.AutomationAccessibilityService.instance?.foregroundPackage.orEmpty()
                val auraFg = fgPkgNow.isNotBlank() && fgPkgNow.equals(packageName, ignoreCase = true)
                com.example.gemini.ui.voice.PetCompanionOverlay.syncVisibility(
                    context = applicationContext,
                    sharingActive = ScreenCaptureManager.getInstance().isSharing.value,
                    sessionLive = AuraLiveVoiceManager.isLive(),
                    highRiskConfirmActive = AuraLiveVoiceManager.hasPendingHighRiskConfirm(),
                    auraChatForeground = auraFg
                )
                com.example.gemini.ui.voice.PetCompanionOverlay.syncPhase(phase)

                // Re-acquire after the wakelock timeout on long calls so the CPU never
                // sleeps mid-conversation while the screen is off.
                runCatching {
                    if (wakeLock?.isHeld != true) wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
                }

                val liveStatus = AuraLiveVoiceManager.statusText.value
                val status = when (phase) {
                    AuraLiveVoiceManager.Phase.CONNECTING -> when {
                        liveStatus.contains("Reconnect", ignoreCase = true) -> liveStatus
                        liveStatus.contains("COOLDOWN", ignoreCase = true) -> liveStatus
                        else -> "Connecting to Gemini Live..."
                    }
                    AuraLiveVoiceManager.Phase.IDLE_READY -> "Voice Mode active"
                    AuraLiveVoiceManager.Phase.LISTENING -> "Listening..."
                    AuraLiveVoiceManager.Phase.THINKING -> "Thinking..."
                    AuraLiveVoiceManager.Phase.WORKING -> "Working..."
                    AuraLiveVoiceManager.Phase.SPEAKING -> "Speaking..."
                    AuraLiveVoiceManager.Phase.MUTED -> "Muted"
                    AuraLiveVoiceManager.Phase.IDLE -> "Idle"
                }

                runCatching {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIF_ID, buildNotification(status, isMuted = (phase == AuraLiveVoiceManager.Phase.MUTED)))
                }
            }
        }

        petAmpJob?.cancel()
        petAmpJob = scope.launch {
            AuraLiveVoiceManager.amplitude.collectLatest { amp ->
                if (VoiceFeatureFlags.petCompanion.value) {
                    com.example.gemini.ui.voice.PetCompanionOverlay.syncVoiceLevel(amp, AuraLiveVoiceManager.phase.value)
                }
            }
        }

        return START_NOT_STICKY
    }

    private fun computeForegroundServiceTypes(includeMediaProjection: Boolean): Int {
        var types = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (includeMediaProjection || ScreenCaptureManager.getInstance().isSharing.value) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (includeMediaProjection || ScreenCaptureManager.getInstance().isSharing.value) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
        }
        return types
    }

    private fun ensureForegroundService(status: String, includeMediaProjection: Boolean = false): Boolean {
        ensureChannel()
        val combinedTypes = computeForegroundServiceTypes(includeMediaProjection = includeMediaProjection)
        val n = buildNotification(status)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, combinedTypes)
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID, n)
            }
            true
        } catch (e: Exception) {
            android.util.Log.w(TAG, "startForeground(types=$combinedTypes) failed: ${e.message}")
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } else {
                    @Suppress("DEPRECATION")
                    startForeground(NOTIF_ID, n)
                }
                true
            } catch (fallbackEx: Exception) {
                android.util.Log.w(TAG, "startForeground MICROPHONE fallback failed: ${fallbackEx.message}")
                runCatching {
                    @Suppress("DEPRECATION")
                    startForeground(NOTIF_ID, n)
                }.isSuccess
            }
        }
    }

    fun elevateToMediaProjection(): Boolean {
        return try {
            val status = if (AuraLiveVoiceManager.phase.value == AuraLiveVoiceManager.Phase.SPEAKING) {
                "Voice Mode · Screen sharing"
            } else {
                "Voice Mode active · Screen sharing"
            }
            val ok = ensureForegroundService(status, includeMediaProjection = true)
            if (ok) {
                android.util.Log.i(TAG, "Foreground service elevated to include MEDIA_PROJECTION")
            }
            ok
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Failed to elevate to MEDIA_PROJECTION: ${e.message}")
            false
        }
    }

    fun demoteFromMediaProjection() {
        com.example.gemini.ui.voice.AuraInkOverlay.clearInk("share_stopped")
        com.example.gemini.ui.voice.PetCompanionOverlay.hideAndDestroy()
        try {
            ensureForegroundService("Voice Mode active", includeMediaProjection = false)
            android.util.Log.i(TAG, "Foreground service demoted from MEDIA_PROJECTION")
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Failed to demote from MEDIA_PROJECTION: ${e.message}")
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Active while Aura Voice Mode is listening"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    setShowBadge(false)
                }
            )
        }
    }

    private fun buildNotification(
        statusText: String,
        isMuted: Boolean = (AuraLiveVoiceManager.phase.value == AuraLiveVoiceManager.Phase.MUTED)
    ): Notification {
        val spec = buildNotificationSpec(statusText)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, AuraLiveVoiceService::class.java).setAction(ACTION_STOP),
            flags
        )

        val builder = NotificationCompat.Builder(this, spec.channelId)
            .setSmallIcon(R.drawable.ic_aura_notification)
            .setContentTitle(spec.title)
            .setContentText(spec.text)
            .setOngoing(spec.ongoing)
            .setOnlyAlertOnce(true)
            .setCategory(spec.category)
            .setVisibility(spec.lockscreenVisibility)
            .setContentIntent(openIntent)

        if (VoiceFeatureFlags.notifications2a.value) {
            val interruptIntent = PendingIntent.getService(
                this, 2,
                Intent(this, AuraLiveVoiceService::class.java).setAction(ACTION_INTERRUPT),
                flags
            )
            val muteIntent = PendingIntent.getService(
                this, 3,
                Intent(this, AuraLiveVoiceService::class.java).setAction(ACTION_MUTE_TOGGLE),
                flags
            )
            builder.addAction(0, "Interrupt", interruptIntent)
            builder.addAction(0, if (isMuted) "Unmute" else "Mute", muteIntent)
            builder.addAction(0, "End", stopIntent)
        } else {
            builder.addAction(0, spec.actionLabel, stopIntent)
        }
        return builder.build()
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        statusJob?.cancel()
        petAmpJob?.cancel()
        com.example.gemini.ui.voice.PetCompanionOverlay.hideAndDestroy()
        scope.cancel()
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AuraLiveVoiceService"
        const val CHANNEL_ID = "aura_voice_mode"
        const val CHANNEL_NAME = "Voice Mode"
        private const val NOTIF_ID = 8842
        private const val WAKELOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L // 6 hours; re-acquired per phase
        const val ACTION_STOP = "com.example.gemini.live.STOP"
        const val ACTION_INTERRUPT = "com.example.gemini.live.INTERRUPT"
        const val ACTION_MUTE_TOGGLE = "com.example.gemini.live.MUTE_TOGGLE"

        @Volatile
        private var activeInstance: AuraLiveVoiceService? = null

        internal fun buildNotificationSpec(statusText: String = "Voice Mode active"): VoiceNotificationSpec =
            VoiceNotificationSpec(
                channelId = CHANNEL_ID,
                channelName = CHANNEL_NAME,
                channelImportance = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) NotificationManager.IMPORTANCE_LOW else 2,
                category = NotificationCompat.CATEGORY_SERVICE,
                title = "Aura AI",
                text = statusText.ifBlank { "Voice Mode active" },
                actionLabel = "Stop",
                ongoing = true,
                lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
            )

        fun isRunning(): Boolean = activeInstance != null

        fun elevateToMediaProjection(): Boolean = activeInstance?.elevateToMediaProjection() == true

        fun demoteFromMediaProjection() {
            activeInstance?.demoteFromMediaProjection()
        }

        fun start(context: Context) {
            val granted = ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, AuraLiveVoiceService::class.java))
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Failed to start AuraLiveVoiceService: ${e.message}", e)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, AuraLiveVoiceService::class.java))
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Error stopping AuraLiveVoiceService: ${e.message}")
            }
        }
    }
}
