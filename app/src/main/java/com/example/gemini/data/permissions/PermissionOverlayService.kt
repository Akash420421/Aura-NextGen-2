package com.example.gemini.data.permissions

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.gemini.R

/**
 * Lightweight foreground service that displays a permission prompt over active apps
 * (such as YouTube or Instagram) via WindowManager when Aura is in the background.
 * Falls back to a high-priority notification with action buttons if overlay permission
 * is not yet granted.
 */
class PermissionOverlayService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var currentRequestId: Long = -1L

    private val autoDismissRunnable = Runnable {
        Log.i(TAG, "Auto-dismissing permission overlay after timeout (id=$currentRequestId)")
        AuraPermissionGate.dismiss(currentRequestId)
        teardownAndStop()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel(this)
        startForegroundSafely(createForegroundNotification("Permission required"))

        when (intent?.action) {
            ACTION_ALLOW -> {
                val reqId = intent.getLongExtra(EXTRA_REQUEST_ID, -1L)
                val req = extractRequestFromIntent(intent)
                cancelFallbackNotification()
                AuraPermissionGate.approveFromOverlay(applicationContext, reqId, req)
                teardownAndStop()
                return START_NOT_STICKY
            }
            ACTION_DISMISS -> {
                val reqId = intent.getLongExtra(EXTRA_REQUEST_ID, -1L)
                cancelFallbackNotification()
                AuraPermissionGate.dismiss(reqId)
                teardownAndStop()
                return START_NOT_STICKY
            }
            else -> {
                val req = extractRequestFromIntent(intent)
                if (req == null) {
                    teardownAndStop()
                    return START_NOT_STICKY
                }
                currentRequestId = req.id
                if (AuraPermissionGate.isGranted(this, AuraPermissionGate.PermissionType.OVERLAY)) {
                    showOverlayCard(req)
                } else {
                    Log.w(TAG, "Overlay permission missing; posting high-priority fallback notification")
                    AuraPermissionGate.markOverlayBootstrapNeeded(applicationContext)
                    postFallbackNotification(this, req)
                    teardownAndStop(keepOverlay = false)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoDismissRunnable)
        removeOverlayView()
        super.onDestroy()
    }

    private fun extractRequestFromIntent(intent: Intent?): AuraPermissionGate.Request? {
        intent ?: return null
        val reqId = intent.getLongExtra(EXTRA_REQUEST_ID, System.nanoTime())
        val typeName = intent.getStringExtra(EXTRA_TYPE) ?: return null
        val type = runCatching { AuraPermissionGate.PermissionType.valueOf(typeName) }.getOrNull() ?: return null
        val title = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "Permission Required"
        val message = intent.getStringExtra(EXTRA_MESSAGE)?.takeIf { it.isNotBlank() } ?: "Aura needs this permission to continue."
        val allowLabel = intent.getStringExtra(EXTRA_ALLOW_LABEL)?.takeIf { it.isNotBlank() } ?: "Allow Permission"
        return AuraPermissionGate.Request(
            id = reqId,
            type = type,
            title = title,
            message = message,
            allowLabel = allowLabel,
            onRetry = null
        )
    }

    private fun showOverlayCard(req: AuraPermissionGate.Request) {
        mainHandler.removeCallbacks(autoDismissRunnable)
        removeOverlayView()

        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            postFallbackNotification(this, req)
            teardownAndStop()
            return
        }
        windowManager = wm

        val view = buildOverlayView(req)
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        val added = runCatching {
            wm.addView(view, params)
            overlayView = view
        }.onFailure { err ->
            Log.e(TAG, "Failed to add permission overlay window; falling back to notification", err)
        }.isSuccess

        if (!added) {
            postFallbackNotification(this, req)
            teardownAndStop()
            return
        }

        mainHandler.postDelayed(autoDismissRunnable, AUTO_DISMISS_TIMEOUT_MS)
    }

    private fun buildOverlayView(req: AuraPermissionGate.Request): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(128, 15, 23, 42))
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setOnClickListener {
                AuraPermissionGate.dismiss(req.id)
                teardownAndStop()
            }
        }

        val cardBackground = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), Color.argb(24, 15, 23, 42))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground
            elevation = dp(12).toFloat()
            setPadding(dp(20), dp(20), dp(20), dp(18))
            isClickable = true // Prevent clicks inside the card from triggering scrim dismiss
        }

        val badgeView = TextView(this).apply {
            text = "Aura AI"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#4F46E5"))
        }

        val titleView = TextView(this).apply {
            text = req.title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#111827"))
            setPadding(0, dp(4), 0, 0)
        }

        val messageView = TextView(this).apply {
            text = req.message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(Color.parseColor("#374151"))
            setPadding(0, dp(8), 0, 0)
        }

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(18), 0, 0)
        }

        val dismissBtn = TextView(this).apply {
            text = "Not Now"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#6B7280"))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener {
                AuraPermissionGate.dismiss(req.id)
                teardownAndStop()
            }
        }

        val allowBg = GradientDrawable().apply {
            setColor(Color.parseColor("#4F46E5"))
            cornerRadius = dp(12).toFloat()
        }

        val allowBtn = TextView(this).apply {
            text = req.allowLabel
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = allowBg
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                AuraPermissionGate.approveFromOverlay(applicationContext, req.id, req)
                teardownAndStop()
            }
        }

        val allowParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(8)
        }

        buttonRow.addView(dismissBtn)
        buttonRow.addView(allowBtn, allowParams)

        card.addView(badgeView)
        card.addView(titleView)
        card.addView(messageView)
        card.addView(buttonRow)

        val cardParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        )
        scrim.addView(card, cardParams)
        return scrim
    }

    private fun removeOverlayView() {
        val view = overlayView ?: return
        overlayView = null
        runCatching { windowManager?.removeViewImmediate(view) }
            .onFailure { runCatching { windowManager?.removeView(view) } }
    }

    private fun teardownAndStop(keepOverlay: Boolean = false) {
        mainHandler.removeCallbacks(autoDismissRunnable)
        if (!keepOverlay) {
            removeOverlayView()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun startForegroundSafely(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(FOREGROUND_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(FOREGROUND_NOTIF_ID, notification)
        }
    }

    private fun createForegroundNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_aura_notification)
            .setContentTitle("Aura AI")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun cancelFallbackNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(FALLBACK_NOTIF_ID)
        }
    }

    companion object {
        private const val TAG = "PermissionOverlaySvc"
        private const val CHANNEL_ID = "aura_permission_overlay"
        private const val FOREGROUND_NOTIF_ID = 8901
        private const val FALLBACK_NOTIF_ID = 8902
        private const val AUTO_DISMISS_TIMEOUT_MS = 30_000L

        private const val ACTION_SHOW = "com.example.gemini.permissions.ACTION_SHOW_OVERLAY"
        private const val ACTION_ALLOW = "com.example.gemini.permissions.ACTION_ALLOW_OVERLAY"
        private const val ACTION_DISMISS = "com.example.gemini.permissions.ACTION_DISMISS_OVERLAY"

        private const val EXTRA_REQUEST_ID = "extra_request_id"
        private const val EXTRA_TYPE = "extra_type"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_MESSAGE = "extra_message"
        private const val EXTRA_ALLOW_LABEL = "extra_allow_label"

        private fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Aura Permission Prompts",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Shows requested permission dialogs when Aura acts in the background"
                    }
                )
            }
        }

        private fun buildActionPendingIntent(
            context: Context,
            action: String,
            req: AuraPermissionGate.Request,
            requestCode: Int
        ): PendingIntent {
            val app = context.applicationContext
            val actionIntent = Intent(app, PermissionOverlayService::class.java).apply {
                this.action = action
                putExtra(EXTRA_REQUEST_ID, req.id)
                putExtra(EXTRA_TYPE, req.type.name)
                putExtra(EXTRA_TITLE, req.title)
                putExtra(EXTRA_MESSAGE, req.message)
                putExtra(EXTRA_ALLOW_LABEL, req.allowLabel)
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(app, requestCode, actionIntent, piFlags)
            } else {
                PendingIntent.getService(app, requestCode, actionIntent, piFlags)
            }
        }

        private fun postFallbackNotification(context: Context, req: AuraPermissionGate.Request) {
            val app = context.applicationContext
            ensureNotificationChannel(app)
            val nm = app.getSystemService(NotificationManager::class.java) ?: return
            val allowPi = buildActionPendingIntent(app, ACTION_ALLOW, req, requestCode = 9101)
            val dismissPi = buildActionPendingIntent(app, ACTION_DISMISS, req, requestCode = 9102)

            val notif = NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_aura_notification)
                .setContentTitle(req.title)
                .setContentText(req.message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(req.message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(allowPi)
                .addAction(0, req.allowLabel, allowPi)
                .addAction(0, "Not Now", dismissPi)
                .build()

            runCatching { nm.notify(FALLBACK_NOTIF_ID, notif) }
                .onFailure { Log.w(TAG, "Failed to post fallback permission notification", it) }
        }

        fun show(context: Context, req: AuraPermissionGate.Request) {
            val app = context.applicationContext
            if (!AuraPermissionGate.isGranted(app, AuraPermissionGate.PermissionType.OVERLAY)) {
                AuraPermissionGate.markOverlayBootstrapNeeded(app)
                postFallbackNotification(app, req)
                return
            }
            val intent = Intent(app, PermissionOverlayService::class.java).apply {
                action = ACTION_SHOW
                putExtra(EXTRA_REQUEST_ID, req.id)
                putExtra(EXTRA_TYPE, req.type.name)
                putExtra(EXTRA_TITLE, req.title)
                putExtra(EXTRA_MESSAGE, req.message)
                putExtra(EXTRA_ALLOW_LABEL, req.allowLabel)
            }
            runCatching {
                ContextCompat.startForegroundService(app, intent)
            }.onFailure { err ->
                Log.e(TAG, "Failed to start PermissionOverlayService; posting fallback notification", err)
                postFallbackNotification(app, req)
            }
        }
    }
}
