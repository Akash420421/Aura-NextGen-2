package com.example.gemini.data.payment

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.gemini.data.adb.DeviceAccess
import com.example.gemini.data.automation.AndroidAutomation
import com.example.gemini.data.automation.AutomationAccessibilityService
import com.example.gemini.data.live.AuraLiveVoiceManager
import com.example.gemini.data.vision.ScreenCaptureManager
import com.example.gemini.ui.voice.AuraInkOverlay
import com.example.gemini.ui.voice.TouchProtectionOverlay
import com.example.gemini.ui.voice.VisualExplainerOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Central coordinator that temporarily pauses Aura's AccessibilityService and overlays while a
 * protected payment/banking app is foreground, then automatically restores Aura after exit.
 */
object PaymentAppGuard {
    private const val TAG = "PaymentAppGuard"
    private const val PREFS_NAME = "payment_guard_prefs"
    private const val KEY_ACTIVE = "guard_active"
    private const val KEY_PACKAGE = "guard_package"
    private const val KEY_PENDING_RESTORE = "pending_restore"
    private const val KEY_LAST_ACTIVE_MS = "last_active_ms"

    private val guardScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var initialized = false
    @Volatile private var active = false
    @Volatile private var pendingRestore = false
    @Volatile private var currentPaymentPackage: String? = null
    @Volatile private var appContext: Context? = null

    private val _isGuardActive = MutableStateFlow(false)
    val isGuardActive: StateFlow<Boolean> = _isGuardActive.asStateFlow()

    private val _activePaymentPackage = MutableStateFlow<String?>(null)
    val activePaymentPackage: StateFlow<String?> = _activePaymentPackage.asStateFlow()

    private val _hasPendingRestoreState = MutableStateFlow(false)
    val hasPendingRestoreState: StateFlow<Boolean> = _hasPendingRestoreState.asStateFlow()

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            active = sp.getBoolean(KEY_ACTIVE, false)
            pendingRestore = sp.getBoolean(KEY_PENDING_RESTORE, false)
            currentPaymentPackage = sp.getString(KEY_PACKAGE, null)
            _isGuardActive.value = active
            _activePaymentPackage.value = currentPaymentPackage
            _hasPendingRestoreState.value = pendingRestore
            initialized = true
        }
    }

    fun isActive(): Boolean = active

    fun currentPackage(): String? = currentPaymentPackage

    fun hasPendingRestore(context: Context): Boolean {
        init(context)
        return pendingRestore || context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PENDING_RESTORE, false)
    }

    private fun persistState(context: Context, isActive: Boolean, pkg: String?, needsRestore: Boolean) {
        active = isActive
        currentPaymentPackage = pkg
        pendingRestore = needsRestore
        _isGuardActive.value = isActive
        _activePaymentPackage.value = pkg
        _hasPendingRestoreState.value = needsRestore
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ACTIVE, isActive)
            .putString(KEY_PACKAGE, pkg)
            .putBoolean(KEY_PENDING_RESTORE, needsRestore)
            .apply {
                if (isActive) putLong(KEY_LAST_ACTIVE_MS, System.currentTimeMillis())
            }
            .apply()
    }

    fun onPaymentAppDetected(context: Context, pkg: String) {
        val app = context.applicationContext
        init(app)
        if (active) {
            if (PaymentAppPolicy.isProtectedPaymentPackage(pkg, app.packageName) && pkg != currentPaymentPackage) {
                persistState(app, isActive = true, pkg = pkg, needsRestore = true)
            }
            // Ensure any stray Accessibility binding that reconnected while guard is active is disabled.
            val straySvc = AutomationAccessibilityService.instance
            if (straySvc != null) {
                runCatching { straySvc.disableSelf() }
                    .onFailure { Log.w(TAG, "disableSelf (active guard) failed: ${it.message}") }
            }
            startGuardServiceSafely(app, currentPaymentPackage ?: pkg)
            return
        }

        Log.i(TAG, "Entering payment guard for $pkg — pausing Aura accessibility & overlays temporarily")
        // Persist BEFORE disabling Accessibility so lifecycle callbacks know this pause is intentional.
        persistState(app, isActive = true, pkg = pkg, needsRestore = true)

        startGuardServiceSafely(app, pkg)

        // Immediately cancel active actions, stop overlays/screen capture, and enter voice payment standby.
        runCatching { AuraLiveVoiceManager.onPaymentGuardEntered(app, pkg) }
        runCatching { AutomationAccessibilityService.instance?.stopContinuousScroll("payment_guard") }
        runCatching { TouchProtectionOverlay.disable() }
        runCatching { VisualExplainerOverlay.hideAndClear() }
        runCatching { AuraInkOverlay.clearInk("payment_guard") }
        runCatching { AuraInkOverlay.removeOverlay() }
        runCatching {
            val capture = ScreenCaptureManager.getInstance()
            if (capture.isSharing.value) capture.stopCapture()
        }

        // Disable Aura's Accessibility entry in Settings.Secure (if permitted) AND call disableSelf()
        // so ROMs with lagging Settings observers immediately drop Accessibility on Paytm.
        val disabledInSettings = AccessibilityToggleHelper.disableAuraAccessibilityInSettings(app)
        val svc = AutomationAccessibilityService.instance
        if (svc != null) {
            runCatching { svc.disableSelf() }
                .onFailure { Log.w(TAG, "disableSelf failed: ${it.message}") }
        }
        Log.i(TAG, "Payment guard disabled Aura accessibility (settingsWrite=$disabledInSettings, hadInstance=${svc != null})")
    }

    private fun startGuardServiceSafely(app: Context, pkg: String) {
        val intent = Intent(app, PaymentGuardService::class.java).apply {
            action = PaymentGuardService.ACTION_START_GUARD
            putExtra(PaymentGuardService.EXTRA_PAYMENT_PACKAGE, pkg)
        }
        runCatching {
            ContextCompat.startForegroundService(app, intent)
        }.onFailure { err ->
            Log.w(TAG, "PaymentGuardService FGS start failed (${err.message}); using in-process fallback monitor")
            startFallbackMonitor(app)
        }
    }

    @Volatile private var fallbackJobActive = false

    private fun startFallbackMonitor(app: Context) {
        if (fallbackJobActive) return
        fallbackJobActive = true
        guardScope.launch {
            try {
                PaymentGuardService.runMonitorLoop(app, isServiceBacked = false)
            } finally {
                fallbackJobActive = false
            }
        }
    }

    suspend fun exitPaymentGuard(context: Context, reason: String = "left_payment_app"): Boolean {
        val app = context.applicationContext
        init(app)
        Log.i(TAG, "Exiting payment guard (reason=$reason) — attempting automatic restore")

        var restored = AccessibilityToggleHelper.restoreAuraAccessibilityInSettings(app)
        if (!restored && DeviceAccess.notReadyMessage() == null) {
            restored = AccessibilityToggleHelper.restoreAuraAccessibilityViaShell(app)
        }

        if (!restored) {
            if (active) {
                // Concurrent re-entry occurred while attempting restore; keep active guard intact.
                Log.w(TAG, "Payment guard became active again during failed restore; keeping active=true pendingRestore=true")
                persistState(app, isActive = true, pkg = currentPaymentPackage, needsRestore = true)
                return false
            }
            Log.w(TAG, "Could not auto-restore Aura accessibility (missing setup permissions); keeping pendingRestore=true")
            persistState(app, isActive = false, pkg = null, needsRestore = true)
            PaymentGuardService.showRestoreNeededNotification(app)
            stopGuardServiceSafely(app)
            return false
        }

        if (active) {
            // Wait briefly for Android to rebind only if guard stayed exited; re-entry keeps guard active.
            persistState(app, isActive = true, pkg = currentPaymentPackage, needsRestore = true)
            return false
        }
        persistState(app, isActive = false, pkg = null, needsRestore = false)
        PaymentGuardService.cancelRestoreNotification(app)

        // Wait briefly for Android to rebind AutomationAccessibilityService before resuming voice.
        var reconnected = AutomationAccessibilityService.instance != null
        var tries = 0
        while (!reconnected && tries < 20) {
            if (active) {
                // User re-entered a payment app during reconnect window; keep pendingRestore=true.
                persistState(app, isActive = true, pkg = currentPaymentPackage, needsRestore = true)
                return false
            }
            delay(150L)
            reconnected = AutomationAccessibilityService.instance != null
            tries++
        }

        if (!active) {
            runCatching { AuraLiveVoiceManager.onPaymentGuardExited() }
        }
        stopGuardServiceSafely(app)
        Log.i(TAG, "Payment guard exited cleanly (restored=true, reconnected=$reconnected)")
        return true
    }

    suspend fun attemptPendingRestore(context: Context): Boolean {
        val app = context.applicationContext
        init(app)
        if (!hasPendingRestore(app) && !active) return false
        if (AndroidAutomation.isServiceEnabledInSettings(app) && AndroidAutomation.isServiceRunning()) {
            persistState(app, isActive = false, pkg = null, needsRestore = false)
            PaymentGuardService.cancelRestoreNotification(app)
            runCatching { AuraLiveVoiceManager.onPaymentGuardExited() }
            stopGuardServiceSafely(app)
            return true
        }
        return exitPaymentGuard(app, reason = "pending_restore")
    }

    suspend fun grantSetupViaShell(context: Context): Result<Unit> =
        AccessibilityToggleHelper.grantPaymentProtectionSetupViaShell(context.applicationContext)

    private fun stopGuardServiceSafely(app: Context) {
        runCatching {
            app.stopService(Intent(app, PaymentGuardService::class.java))
        }
    }
}
