package com.example.gemini.data.payment

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.gemini.MainActivity
import com.example.gemini.R
import com.example.gemini.data.adb.DeviceAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Low-importance foreground service that watches foreground app transitions while a protected
 * payment/banking app is open so Aura automatically restores Accessibility once the user leaves.
 */
class PaymentGuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        val started = goForeground()
        if (!started) {
            Log.w(TAG, "PaymentGuardService could not enter foreground; falling back to notification")
            showRestoreNeededNotification(this)
            stopSelf()
            return START_NOT_STICKY
        }

        if (monitorJob?.isActive != true) {
            monitorJob = scope.launch {
                try {
                    runMonitorLoop(applicationContext, isServiceBacked = true)
                } finally {
                    if (!PaymentAppGuard.isActive()) {
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground(): Boolean {
        val notification = buildGuardNotification(this)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed for specialUse (${e.message}); trying untyped fallback")
            try {
                startForeground(NOTIF_ID, notification)
                true
            } catch (e2: Exception) {
                Log.w(TAG, "Untyped startForeground failed: ${e2.message}")
                false
            }
        }
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        monitorJob = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PaymentGuardService"
        const val CHANNEL_ID = "aura_payment_guard"
        const val NOTIF_ID = 8921
        const val RESTORE_NOTIF_ID = 8922
        const val ACTION_START_GUARD = "com.example.gemini.action.START_PAYMENT_GUARD"
        const val EXTRA_PAYMENT_PACKAGE = "payment_package"

        private val DUMPSYS_PKG_REGEX = Regex("""([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)/""")

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Payment safety mode",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active while Aura temporarily pauses Accessibility for payment/banking safety"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            nm.createNotificationChannel(channel)
        }

        private fun pendingFlags(): Int =
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)

        private fun buildRestorePendingIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                1,
                Intent(context, PaymentRestoreReceiver::class.java).setAction(PaymentRestoreReceiver.ACTION_RESTORE_PAYMENT_GUARD),
                pendingFlags()
            )

        private fun buildOpenAppPendingIntent(context: Context): PendingIntent =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
                pendingFlags()
            )

        private fun buildGuardNotification(context: Context): Notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_aura_notification)
                .setContentTitle("Payment mode active")
                .setContentText("Aura accessibility paused for payment safety. Auto-resume after leaving the payment app.")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(buildOpenAppPendingIntent(context))
                .build()

        fun showManualPauseNotification(context: Context) {
            ensureChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_aura_notification)
                .setContentTitle("Payment mode active — after finishing payment, tap Restore Aura")
                .setContentText("Aura accessibility is paused for payment safety. Tap Restore Aura only after finishing your payment.")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(buildOpenAppPendingIntent(context))
                .addAction(0, "Restore Aura", buildRestorePendingIntent(context))
                .build()
            nm.notify(RESTORE_NOTIF_ID, n)
        }

        fun showRestoreNeededNotification(context: Context) {
            ensureChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_aura_notification)
                .setContentTitle("Payment complete — tap to restore Aura accessibility")
                .setContentText("Tap to re-enable Aura AI Automation and resume normal features.")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setContentIntent(buildRestorePendingIntent(context))
                .addAction(0, "Restore Aura", buildRestorePendingIntent(context))
                .build()
            nm.notify(RESTORE_NOTIF_ID, n)
        }

        fun cancelRestoreNotification(context: Context) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(RESTORE_NOTIF_ID)
            }
        }

        internal suspend fun runMonitorLoop(context: Context, isServiceBacked: Boolean) {
            val app = context.applicationContext
            val ownPkg = app.packageName
            val sm = PaymentGuardStateMachine(exitDebounceMs = 800L)
            sm.onForeground(
                pkg = PaymentAppGuard.currentPackage(),
                isProtected = true,
                isTransient = false
            )

            val hasUsage = AccessibilityToggleHelper.hasUsageStatsAccess(app)
            val shellReady = !hasUsage && (DeviceAccess.notReadyMessage() == null)
            if (!hasUsage && !shellReady) {
                Log.w(TAG, "No UsageStats or shell access; showing manual Restore Aura notification")
                showManualPauseNotification(app)
                return
            }

            val resumedActivities = linkedMapOf<String, String>() // classKey -> packageName
            PaymentAppGuard.currentPackage()?.let { resumedActivities["$it#initial"] = it }
            var lastEventQueryMs = System.currentTimeMillis() - 6_000L
            val usageManager = if (hasUsage) {
                app.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            } else null

            while (PaymentAppGuard.isActive() && kotlinx.coroutines.currentCoroutineContext().isActive) {
                val now = System.currentTimeMillis()
                val transition = if (usageManager != null) {
                    val events = runCatching { usageManager.queryEvents(lastEventQueryMs, now) }.getOrNull()
                    if (events != null) {
                        val ev = UsageEvents.Event()
                        var latestPkg: String? = null
                        while (events.hasNextEvent()) {
                            events.getNextEvent(ev)
                            val pkg = ev.packageName ?: continue
                            val classKey = "$pkg/${ev.className.orEmpty()}"
                            when (ev.eventType) {
                                UsageEvents.Event.ACTIVITY_RESUMED -> {
                                    // Clear initial sentinel once real events arrive for that package.
                                    resumedActivities.remove("$pkg#initial")
                                    resumedActivities[classKey] = pkg
                                    latestPkg = pkg
                                }
                                UsageEvents.Event.ACTIVITY_PAUSED,
                                UsageEvents.Event.ACTIVITY_STOPPED -> {
                                    resumedActivities.remove("$pkg#initial")
                                    resumedActivities.remove(classKey)
                                }
                            }
                        }
                        // Advance cursor strictly to `now` so no events between polls are skipped.
                        lastEventQueryMs = now
                        val anyProtectedResumed = resumedActivities.values.any {
                            PaymentAppPolicy.isProtectedPaymentPackage(it, ownPkg)
                        }
                        val latestIsTransient = latestPkg != null && PaymentAppPolicy.isTransientSystemPackage(latestPkg)
                        if (anyProtectedResumed || latestIsTransient) {
                            sm.tick(nowMs = now, anyProtectedForeground = true)
                        } else if (latestPkg != null) {
                            sm.onForeground(
                                pkg = latestPkg,
                                isProtected = PaymentAppPolicy.isProtectedPaymentPackage(latestPkg, ownPkg),
                                isTransient = PaymentAppPolicy.isTransientSystemPackage(latestPkg)
                            )
                        } else {
                            sm.tick(nowMs = now, anyProtectedForeground = false)
                        }
                    } else {
                        PaymentGuardStateMachine.Transition.NONE
                    }
                } else {
                    // Shell fallback via dumpsys when UsageStats permission is not granted
                    val fgPkg = queryForegroundPackageViaShell()
                    if (fgPkg != null) {
                        sm.onForeground(
                            pkg = fgPkg,
                            isProtected = PaymentAppPolicy.isProtectedPaymentPackage(fgPkg, ownPkg),
                            isTransient = PaymentAppPolicy.isTransientSystemPackage(fgPkg)
                        )
                    } else {
                        PaymentGuardStateMachine.Transition.NONE
                    }
                }

                if (transition == PaymentGuardStateMachine.Transition.EXITED) {
                    val exited = PaymentAppGuard.exitPaymentGuard(
                        app,
                        reason = if (isServiceBacked) "fgs_left_payment_app" else "fallback_left_payment_app"
                    )
                    if (!exited && PaymentAppGuard.isActive()) {
                        // User re-entered a payment app during exit/reconnect window: keep monitoring.
                        val currentPkg = PaymentAppGuard.currentPackage()
                        sm.reset()
                        sm.onForeground(pkg = currentPkg, isProtected = true, isTransient = false)
                        resumedActivities.clear()
                        currentPkg?.let { resumedActivities["$it#initial"] = it }
                        lastEventQueryMs = System.currentTimeMillis() - 1_000L
                        delay(if (usageManager != null) 500L else 900L)
                        continue
                    }
                    return
                }
                delay(if (usageManager != null) 500L else 900L)
            }
        }

        private suspend fun queryForegroundPackageViaShell(): String? = runCatching {
            val res = DeviceAccess.shell("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity|ResumedActivity' | head -n 3", seconds = 5)
            if (res.exitCode != 0) return null
            DUMPSYS_PKG_REGEX.find(res.output)?.groupValues?.getOrNull(1)
        }.getOrNull()
    }
}
