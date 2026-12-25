package com.example.gemini.data.media

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat

/**
 * Lightweight mediaPlayback foreground service that keeps browser & YouTube WebView audio alive
 * when Aura AI is minimized or the screen is turned off/locked.
 * Holds a partial WakeLock + WifiLock only while media is actively playing (or during a brief
 * transition/resume grace period) and releases them immediately while paused to save battery.
 */
class MediaPlaybackService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var isForeground = false
    private var pendingWakeRelease: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = intent?.let {
            IntentCompat.getParcelableExtra(it, EXTRA_NOTIFICATION, Notification::class.java)
        } ?: YouTubeMediaSessionManager.buildCurrentNotification(this)

        if (!isForeground) {
            val entered = notification != null && runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        YouTubeMediaSessionManager.NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(YouTubeMediaSessionManager.NOTIFICATION_ID, notification)
                }
            }.onFailure {
                Log.w(TAG, "Could not start media foreground service: ${it.message}")
            }.isSuccess

            if (!entered) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            isForeground = true
        } else if (notification != null) {
            runCatching {
                getSystemService(NotificationManager::class.java)
                    ?.notify(YouTubeMediaSessionManager.NOTIFICATION_ID, notification)
            }
        }

        instance = this

        if (intent?.action == ACTION_STOP || !YouTubeMediaSessionManager.hasActiveSession()) {
            stopAndCleanup()
            return START_NOT_STICKY
        }

        val keepAwake = intent?.getBooleanExtra(EXTRA_KEEP_AWAKE, YouTubeMediaSessionManager.isCurrentlyPlaying())
            ?: YouTubeMediaSessionManager.isCurrentlyPlaying()
        val graceMs = intent?.getLongExtra(EXTRA_GRACE_MS, 0L) ?: 0L
        syncLocks(keepAwake, graceMs)

        return START_NOT_STICKY
    }

    private fun syncLocks(keepAwake: Boolean, graceMs: Long = 0L) {
        pendingWakeRelease?.let { mainHandler.removeCallbacks(it) }
        pendingWakeRelease = null

        if (keepAwake) {
            acquireLocks(4 * 60 * 60 * 1000L)
        } else if (graceMs > 0L) {
            acquireLocks(graceMs)
            val r = Runnable {
                pendingWakeRelease = null
                if (!YouTubeMediaSessionManager.isCurrentlyPlaying()) {
                    releaseLocks()
                }
            }
            pendingWakeRelease = r
            mainHandler.postDelayed(r, graceMs)
        } else {
            releaseLocks()
        }
    }

    private fun acquireLocks(timeoutMs: Long) {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (wakeLock == null && pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AuraAI:browser-media").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.let { wl ->
                if (!wl.isHeld) wl.acquire(timeoutMs)
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiLock == null && wm != null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "AuraAI:browser-media-wifi").apply {
                    setReferenceCounted(false)
                }
            }
            wifiLock?.let { wl ->
                if (!wl.isHeld) wl.acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    private fun stopAndCleanup() {
        pendingWakeRelease?.let { mainHandler.removeCallbacks(it) }
        pendingWakeRelease = null
        releaseLocks()
        if (instance === this) instance = null
        if (isForeground) {
            isForeground = false
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            }
        }
        stopSelf()
    }

    override fun onDestroy() {
        pendingWakeRelease?.let { mainHandler.removeCallbacks(it) }
        pendingWakeRelease = null
        releaseLocks()
        if (instance === this) instance = null
        isForeground = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MediaPlaybackService"
        private const val EXTRA_NOTIFICATION = "notification"
        private const val EXTRA_KEEP_AWAKE = "keep_awake"
        private const val EXTRA_GRACE_MS = "grace_ms"
        private const val ACTION_STOP = "com.aura.ai.media.ACTION_STOP"

        @Volatile
        private var instance: MediaPlaybackService? = null

        fun startOrUpdate(
            context: Context,
            notification: Notification,
            keepAwake: Boolean,
            graceMs: Long = 0L
        ) {
            val running = instance
            if (running != null && running.isForeground) {
                running.mainHandler.post {
                    running.syncLocks(keepAwake, graceMs)
                }
                runCatching {
                    context.applicationContext
                        .getSystemService(NotificationManager::class.java)
                        ?.notify(YouTubeMediaSessionManager.NOTIFICATION_ID, notification)
                }
                return
            }

            val appCtx = context.applicationContext
            val intent = Intent(appCtx, MediaPlaybackService::class.java).apply {
                putExtra(EXTRA_NOTIFICATION, notification)
                putExtra(EXTRA_KEEP_AWAKE, keepAwake)
                putExtra(EXTRA_GRACE_MS, graceMs)
            }

            val started = runCatching {
                try {
                    appCtx.startService(intent)
                } catch (_: IllegalStateException) {
                    ContextCompat.startForegroundService(appCtx, intent)
                }
            }.onFailure {
                Log.w(TAG, "Falling back to direct notification: ${it.message}")
            }.isSuccess

            if (!started) {
                runCatching {
                    appCtx.getSystemService(NotificationManager::class.java)
                        ?.notify(YouTubeMediaSessionManager.NOTIFICATION_ID, notification)
                }
            }
        }

        fun pulseWakeLock(context: Context, durationMs: Long = 15_000L) {
            val running = instance
            if (running != null) {
                running.mainHandler.post {
                    running.syncLocks(keepAwake = false, graceMs = durationMs)
                }
                return
            }
            runCatching {
                val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AuraAI:browser-media-pulse")
                wl?.setReferenceCounted(false)
                wl?.acquire(durationMs)
            }
        }

        fun stop(context: Context) {
            val running = instance
            if (running != null) {
                running.mainHandler.post { running.stopAndCleanup() }
            }
            runCatching {
                context.applicationContext
                    .getSystemService(NotificationManager::class.java)
                    ?.cancel(YouTubeMediaSessionManager.NOTIFICATION_ID)
            }
        }
    }
}
