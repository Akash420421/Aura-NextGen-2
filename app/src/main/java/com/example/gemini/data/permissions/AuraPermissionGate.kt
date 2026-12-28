package com.example.gemini.data.permissions

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.gemini.data.automation.ActivityLauncherHelper
import com.example.gemini.data.automation.AndroidAutomation
import com.example.gemini.data.automation.AutomationAccessibilityService
import com.example.gemini.data.live.ChatContextBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Unified in-app permission popup gate. Instead of silently jumping to Android Settings
 * or falsely refusing tasks for "security reasons", missing permissions enqueue a visible
 * Material 3 dialog (when Aura is in foreground) or a WindowManager overlay over the
 * active app (when Aura is in background), explaining why the permission is needed and
 * auto-retrying once granted.
 */
object AuraPermissionGate {
    private const val TAG = "AuraPermissionGate"
    private const val PREFS_NAME = "aura_permission_gate_prefs"
    private const val KEY_OVERLAY_BOOTSTRAP_NEEDED = "overlay_bootstrap_needed"
    private const val KEY_OVERLAY_BOOTSTRAP_PROMPTED = "overlay_bootstrap_prompted"

    enum class PermissionType(val isRuntimePermission: Boolean = false, val manifestPermission: String? = null) {
        NOTIFICATION_POLICY,
        WRITE_SETTINGS,
        ACCESSIBILITY,
        OVERLAY,
        BATTERY_OPTIMIZATION,
        RECORD_AUDIO(isRuntimePermission = true, manifestPermission = Manifest.permission.RECORD_AUDIO),
        CAMERA(isRuntimePermission = true, manifestPermission = Manifest.permission.CAMERA),
        READ_CONTACTS(isRuntimePermission = true, manifestPermission = Manifest.permission.READ_CONTACTS),
        CALL_PHONE(isRuntimePermission = true, manifestPermission = Manifest.permission.CALL_PHONE),
        READ_SMS(isRuntimePermission = true, manifestPermission = Manifest.permission.READ_SMS),
        READ_CALL_LOG(isRuntimePermission = true, manifestPermission = Manifest.permission.READ_CALL_LOG),
        READ_CALENDAR(isRuntimePermission = true, manifestPermission = Manifest.permission.READ_CALENDAR),
        READ_MEDIA_IMAGES(
            isRuntimePermission = true,
            manifestPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
        ),
        POST_NOTIFICATIONS(
            isRuntimePermission = true,
            manifestPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.POST_NOTIFICATIONS else null
        )
    }

    data class Request(
        val id: Long = System.currentTimeMillis(),
        val type: PermissionType,
        val title: String,
        val message: String,
        val allowLabel: String = "Allow",
        val onRetry: (() -> Unit)? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _pendingRequest = MutableStateFlow<Request?>(null)
    val pendingRequest: StateFlow<Request?> = _pendingRequest.asStateFlow()

    @Volatile
    private var awaitedAfterSettings: Request? = null

    @Volatile
    private var activeBackgroundRequest: Request? = null

    @Volatile
    private var lastSettingsLaunchAtMs: Long = 0L

    private val recentlyTriggeredAtMs = java.util.concurrent.ConcurrentHashMap<PermissionType, Long>()
    private const val OVERLAY_COOLDOWN_MS = 12_000L
    private const val SETTINGS_GRACE_MS = 15_000L
    const val ACCESSIBILITY_RETRY_TTL_MS = 60_000L

    internal class PendingAccessibilityQueue(
        private val ttlMs: Long = ACCESSIBILITY_RETRY_TTL_MS,
        private val clockMs: () -> Long = { System.currentTimeMillis() }
    ) {
        data class PendingAction(
            val description: String,
            val enqueuedAtMs: Long,
            val onRetry: () -> Unit
        )

        @Volatile
        private var pending: PendingAction? = null

        @Synchronized
        fun enqueue(description: String, onRetry: () -> Unit) {
            pending = PendingAction(
                description = description,
                enqueuedAtMs = clockMs(),
                onRetry = onRetry
            )
        }

        @Synchronized
        fun consumeIfValid(): PendingAction? {
            val cur = pending ?: return null
            pending = null
            return if ((clockMs() - cur.enqueuedAtMs) <= ttlMs) cur else null
        }

        @Synchronized
        fun clear() {
            pending = null
        }

        @Synchronized
        fun hasPending(): Boolean {
            val cur = pending ?: return false
            if ((clockMs() - cur.enqueuedAtMs) > ttlMs) {
                pending = null
                return false
            }
            return true
        }
    }

    private var onAccessibilityDismissedOrNotGranted: ((Context) -> Unit)? = null

    fun setAccessibilityNotGrantedHandler(handler: ((Context) -> Unit)?) {
        onAccessibilityDismissedOrNotGranted = handler
    }

    /**
     * Part 7 parity: Opening Accessibility Settings while Live Voice is active triggers vivo ECM
     * ("Unable to complete action during call") unless Voice Mode stops cleanly first.
     */
    fun buildAccessibilitySettingsIntents(context: Context): List<Intent> {
        val app = context.applicationContext
        val component = android.content.ComponentName(
            app,
            com.example.gemini.data.automation.AutomationAccessibilityService::class.java
        )
        val detailsIntent = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").apply {
            putExtra(Intent.EXTRA_COMPONENT_NAME, component.flattenToString())
            data = Uri.parse("package:${app.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val listIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return listOf(detailsIntent, listIntent)
    }

    fun openAccessibilitySettingsSafely(context: Context, preservePending: Boolean = true): Boolean {
        val app = context.applicationContext
        if (com.example.gemini.data.live.AuraLiveVoiceManager.isLive()) {
            Log.i(TAG, "Stopping active Live Voice before opening Accessibility Settings (preservePending=$preservePending)")
            com.example.gemini.data.live.AuraLiveVoiceManager.stopSession(preservePendingAccessibility = preservePending)
        }
        val pm = app.packageManager
        for (candidate in buildAccessibilitySettingsIntents(app)) {
            val canResolve = runCatching { candidate.resolveActivity(pm) != null }.getOrDefault(true)
            if (!canResolve) continue
            val started = runCatching {
                app.startActivity(candidate)
                true
            }.getOrDefault(false)
            if (started) return true
        }
        return false
    }

    fun isAccessibilityEnabledInSettingsOrConnected(context: Context): Boolean {
        val app = context.applicationContext
        return com.example.gemini.data.automation.AutomationAccessibilityService.instance != null ||
            com.example.gemini.data.automation.AndroidAutomation.isServiceEnabledInSettings(app)
    }

    internal val accessibilityRetryQueue = PendingAccessibilityQueue()

    fun clearPendingAccessibility() {
        accessibilityRetryQueue.clear()
        onAccessibilityDismissedOrNotGranted = null
        if (awaitedAfterSettings?.type == PermissionType.ACCESSIBILITY) {
            awaitedAfterSettings = null
        }
    }

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val app = context.applicationContext
        return runCatching {
            app.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(app.packageName) == true
        }.getOrDefault(false)
    }

    fun isGranted(context: Context, type: PermissionType): Boolean {
        val app = context.applicationContext
        return when (type) {
            PermissionType.NOTIFICATION_POLICY -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) true
                else runCatching {
                    app.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
                }.getOrDefault(false)
            }
            PermissionType.WRITE_SETTINGS -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) true
                else runCatching { Settings.System.canWrite(app) }.getOrDefault(false)
            }
            PermissionType.ACCESSIBILITY -> {
                AutomationAccessibilityService.instance != null
            }
            PermissionType.OVERLAY -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) true
                else runCatching { Settings.canDrawOverlays(app) }.getOrDefault(false)
            }
            PermissionType.BATTERY_OPTIMIZATION -> isBatteryOptimizationIgnored(app)
            PermissionType.RECORD_AUDIO, PermissionType.CAMERA, PermissionType.READ_CONTACTS, PermissionType.CALL_PHONE,
            PermissionType.READ_SMS, PermissionType.READ_CALL_LOG, PermissionType.READ_CALENDAR -> {
                val perm = type.manifestPermission ?: return true
                ContextCompat.checkSelfPermission(app, perm) == PackageManager.PERMISSION_GRANTED
            }
            PermissionType.READ_MEDIA_IMAGES -> {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                        ContextCompat.checkSelfPermission(app, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
                            ContextCompat.checkSelfPermission(app, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                        ContextCompat.checkSelfPermission(app, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                    }
                    else -> {
                        ContextCompat.checkSelfPermission(app, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                    }
                }
            }
            PermissionType.POST_NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) true
                else ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            }
        }
    }

    fun request(
        context: Context,
        type: PermissionType,
        title: String,
        message: String,
        allowLabel: String = "Allow",
        bypassCooldown: Boolean = false,
        onRetry: (() -> Unit)? = null
    ): Boolean {
        if (isGranted(context, type)) {
            onRetry?.let { scope.launch { runCatching { it() } } }
            return true
        }
        val now = System.currentTimeMillis()
        val lastAt = recentlyTriggeredAtMs[type] ?: 0L
        val activeOverlaySameType = activeBackgroundRequest?.type == type || _pendingRequest.value?.type == type
        if (!bypassCooldown && !ChatContextBridge.isMainActivityResumed && (activeOverlaySameType || (now - lastAt) < OVERLAY_COOLDOWN_MS)) {
            Log.i(TAG, "Suppressed duplicate permission overlay for $type (cooldown/active)")
            return false
        }
        val fgPkg = AutomationAccessibilityService.instance?.foregroundPackage.orEmpty().lowercase(Locale.ROOT)
        val recentlyLaunchedSettings = !ChatContextBridge.isMainActivityResumed &&
            lastSettingsLaunchAtMs > 0L && (now - lastSettingsLaunchAtMs) < SETTINGS_GRACE_MS
        if (!bypassCooldown && !ChatContextBridge.isMainActivityResumed &&
            (recentlyLaunchedSettings || fgPkg.contains("settings") || fgPkg.contains("permissioncontroller"))
        ) {
            // Do not overlay on top of Android Settings/PermissionController while user is actively granting permissions!
            Log.i(TAG, "User already in Settings/PermissionController (pkg=$fgPkg, recentLaunch=$recentlyLaunchedSettings); skipping overlay pop for $type")
            return false
        }
        recentlyTriggeredAtMs[type] = now
        val req = Request(
            id = System.nanoTime(),
            type = type,
            title = title,
            message = message,
            allowLabel = allowLabel,
            onRetry = onRetry
        )
        if (ChatContextBridge.isMainActivityResumed) {
            _pendingRequest.value = req
            Log.i(TAG, "Queued foreground permission prompt: $type ($title)")
        } else {
            activeBackgroundRequest = req
            if (!isGranted(context, PermissionType.OVERLAY) || type == PermissionType.ACCESSIBILITY) {
                _pendingRequest.value = req
            }
            PermissionOverlayService.show(context, req)
            Log.i(TAG, "Dispatched background overlay permission prompt: $type ($title)")
        }
        return true
    }

    fun requestDndAccess(context: Context, actionDescription: String = "ringtone and volume levels", onRetry: (() -> Unit)? = null) {
        request(
            context = context,
            type = PermissionType.NOTIFICATION_POLICY,
            title = "Do Not Disturb Access",
            message = "Allow Do Not Disturb access in Settings to change $actionDescription.",
            allowLabel = "Open Settings",
            onRetry = onRetry
        )
    }

    fun requestWriteSettings(context: Context, actionDescription: String = "brightness and device settings", onRetry: (() -> Unit)? = null) {
        request(
            context = context,
            type = PermissionType.WRITE_SETTINGS,
            title = "Modify System Settings",
            message = "Allow Modify System Settings to adjust $actionDescription.",
            allowLabel = "Open Settings",
            onRetry = onRetry
        )
    }

    fun requestAccessibility(
        context: Context,
        actionDescription: String = "screen inspection and control",
        titleOverride: String? = null,
        messageOverride: String? = null,
        allowLabelOverride: String? = null,
        onRetry: (() -> Unit)? = null
    ): Boolean {
        if (onRetry != null && !isGranted(context, PermissionType.ACCESSIBILITY)) {
            accessibilityRetryQueue.enqueue(actionDescription, onRetry)
        }
        return request(
            context = context,
            type = PermissionType.ACCESSIBILITY,
            title = titleOverride ?: "Accessibility Access",
            message = messageOverride
                ?: "Turn ON Aura AI Automation in Accessibility settings for $actionDescription.",
            allowLabel = allowLabelOverride ?: "Open Accessibility",
            bypassCooldown = titleOverride != null,
            onRetry = onRetry
        )
    }

    /**
     * Called by AutomationAccessibilityService.onServiceConnected(): clears pending prompts
     * and auto-retries the queued Accessibility action if it was requested within the 60s TTL.
     */
    fun onAccessibilityServiceConnected(context: Context) {
        if (_pendingRequest.value?.type == PermissionType.ACCESSIBILITY) {
            _pendingRequest.value = null
        }
        if (activeBackgroundRequest?.type == PermissionType.ACCESSIBILITY) {
            activeBackgroundRequest = null
        }
        if (awaitedAfterSettings?.type == PermissionType.ACCESSIBILITY) {
            awaitedAfterSettings = null
        }
        lastSettingsLaunchAtMs = 0L
        val pendingAction = accessibilityRetryQueue.consumeIfValid()
        if (pendingAction != null) {
            Log.i(TAG, "Accessibility connected; auto-retrying pending action: ${pendingAction.description}")
            scope.launch {
                runCatching { pendingAction.onRetry() }
                    .onFailure { Log.e(TAG, "Accessibility pending retry failed: ${it.message}", it) }
            }
        }
    }

    fun requestMediaImagesPermission(
        context: Context,
        actionDescription: String = "reading and sharing gallery photos",
        onRetry: (() -> Unit)? = null
    ) {
        request(
            context = context,
            type = PermissionType.READ_MEDIA_IMAGES,
            title = "Photos & Media",
            message = "Allow access to Photos & Media for $actionDescription.",
            allowLabel = "Allow",
            onRetry = onRetry
        )
    }

    fun requestBatteryOptimization(context: Context, onRetry: (() -> Unit)? = null) {
        request(
            context = context,
            type = PermissionType.BATTERY_OPTIMIZATION,
            title = "Battery Exemption",
            message = "Exempt Aura AI from battery optimization so background automation stays reliable.",
            allowLabel = "Open Settings",
            onRetry = onRetry
        )
    }

    fun isOemAutoStartDevice(): Boolean {
        val m = Build.MANUFACTURER.lowercase(Locale.ROOT)
        return m in setOf("vivo", "iqoo", "xiaomi", "redmi", "poco", "oppo", "realme", "oneplus", "huawei", "honor", "samsung")
    }

    fun buildOemAutoStartIntent(context: Context): Intent {
        val m = Build.MANUFACTURER.lowercase(Locale.ROOT)
        val candidates = when {
            m == "vivo" || m == "iqoo" -> listOf(
                ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
                ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.PurviewTabActivity")
            )
            m == "xiaomi" || m == "redmi" || m == "poco" -> listOf(
                ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
            )
            m == "oppo" || m == "realme" || m == "oneplus" -> listOf(
                ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
                ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity")
            )
            m == "huawei" || m == "honor" -> listOf(
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")
            )
            m == "samsung" -> listOf(
                ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                ComponentName("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity")
            )
            else -> emptyList()
        }

        val pm = context.packageManager
        for (cn in candidates) {
            val intent = Intent().apply {
                component = cn
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) }.getOrNull() != null) {
                return intent
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val batterySettings = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { pm.resolveActivity(batterySettings, PackageManager.MATCH_DEFAULT_ONLY) }.getOrNull() != null) {
                return batterySettings
            }
        }

        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun launchOemAutoStartSettings(context: Context): Boolean {
        return runCatching {
            val intent = buildOemAutoStartIntent(context)
            ActivityLauncherHelper.startActivitySafely(context, intent)
        }.getOrDefault(false)
    }

    fun markOverlayBootstrapNeeded(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_OVERLAY_BOOTSTRAP_NEEDED, true)
            .apply()
    }

    fun dismiss(requestId: Long? = null) {
        val hadA11yPending = _pendingRequest.value?.type == PermissionType.ACCESSIBILITY ||
            activeBackgroundRequest?.type == PermissionType.ACCESSIBILITY
        if (requestId == null || _pendingRequest.value?.id == requestId) {
            _pendingRequest.value = null
        }
        if (requestId == null || activeBackgroundRequest?.id == requestId) {
            activeBackgroundRequest = null
        }
        if (requestId == null || hadA11yPending) {
            val cb = onAccessibilityDismissedOrNotGranted
            clearPendingAccessibility()
            if (cb != null) {
                com.example.gemini.AntiGemApplication.appContext?.let { cb(it) }
            }
        }
    }

    fun takeAwaitingRuntimeRequest(requestId: Long, type: PermissionType): Request? {
        val awaiting = awaitedAfterSettings
        if (awaiting != null && (awaiting.id == requestId || awaiting.type == type)) {
            awaitedAfterSettings = null
            return awaiting
        }
        return _pendingRequest.value?.takeIf { it.type == type }
    }

    fun approveFromOverlay(context: Context, requestId: Long, fallbackRequest: Request?) {
        val req = activeBackgroundRequest?.takeIf { it.id == requestId }
            ?: _pendingRequest.value?.takeIf { it.id == requestId }
            ?: fallbackRequest
            ?: return
        activeBackgroundRequest = null
        _pendingRequest.value = null
        recentlyTriggeredAtMs[req.type] = System.currentTimeMillis()
        val manifestPerm = req.type.manifestPermission
        if (req.type.isRuntimePermission && !manifestPerm.isNullOrBlank()) {
            awaitedAfterSettings = req
            val permIntent = Intent(context, PermissionRequestActivity::class.java).apply {
                putExtra(PermissionRequestActivity.EXTRA_REQUEST_ID, req.id)
                putExtra(PermissionRequestActivity.EXTRA_TYPE, req.type.name)
                putExtra(PermissionRequestActivity.EXTRA_PERMISSION, manifestPerm)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            if (runCatching { ActivityLauncherHelper.startActivitySafely(context, permIntent) }.getOrDefault(false)) {
                return
            }
        }
        launchSettingsFor(context, req)
    }

    /** Called when user clicks "Allow" for non-runtime Settings permissions. */
    fun launchSettingsFor(context: Context, request: Request) {
        _pendingRequest.value = null
        activeBackgroundRequest = null
        awaitedAfterSettings = request
        lastSettingsLaunchAtMs = System.currentTimeMillis()
        if (request.type == PermissionType.ACCESSIBILITY) {
            openAccessibilitySettingsSafely(context, preservePending = true)
            return
        }
        val pm = context.packageManager
        val intent = when (request.type) {
            PermissionType.NOTIFICATION_POLICY -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            PermissionType.WRITE_SETTINGS -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
            PermissionType.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            PermissionType.OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            PermissionType.BATTERY_OPTIMIZATION -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                    if (runCatching { pm.resolveActivity(direct, PackageManager.MATCH_DEFAULT_ONLY) }.getOrNull() != null) {
                        direct
                    } else {
                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    }
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                }
            }
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        }.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

        val launched = runCatching { ActivityLauncherHelper.startActivitySafely(context, intent) }.getOrDefault(false)
        if (!launched && request.type == PermissionType.BATTERY_OPTIMIZATION && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                ActivityLauncherHelper.startActivitySafely(
                    context,
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    /** Called when runtime permission launcher completes inside an Activity/Composable. */
    fun onRuntimeResult(context: Context, request: Request, granted: Boolean) {
        _pendingRequest.value = null
        if (granted) {
            request.onRetry?.let { retry -> scope.launch { runCatching { retry() } } }
        }
    }

    /** Called on Activity ON_RESUME: retries any action that was waiting on a Settings toggle. */
    fun onActivityResumed(context: Context) {
        val pending = _pendingRequest.value
        if (pending != null && isGranted(context, pending.type)) {
            _pendingRequest.value = null
            pending.onRetry?.let { retry -> scope.launch { runCatching { retry() } } }
        }
        val awaited = awaitedAfterSettings
        if (awaited != null) {
            if (isGranted(context, awaited.type)) {
                awaitedAfterSettings = null
                onAccessibilityDismissedOrNotGranted = null
                if (awaited.type == PermissionType.ACCESSIBILITY) {
                    val queued = accessibilityRetryQueue.consumeIfValid()
                    if (queued != null) {
                        scope.launch { runCatching { queued.onRetry() } }
                    } else {
                        awaited.onRetry?.let { retry -> scope.launch { runCatching { retry() } } }
                    }
                } else {
                    awaited.onRetry?.let { retry -> scope.launch { runCatching { retry() } } }
                }
            } else if (awaited.type == PermissionType.ACCESSIBILITY) {
                awaitedAfterSettings = null
                val cb = onAccessibilityDismissedOrNotGranted
                accessibilityRetryQueue.clear()
                onAccessibilityDismissedOrNotGranted = null
                cb?.invoke(context.applicationContext)
            }
            return
        }
        if (isGranted(context, PermissionType.ACCESSIBILITY)) {
            accessibilityRetryQueue.consumeIfValid()?.let { queued ->
                scope.launch { runCatching { queued.onRetry() } }
            }
        }

        if (_pendingRequest.value == null && !isGranted(context, PermissionType.OVERLAY)) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val needed = prefs.getBoolean(KEY_OVERLAY_BOOTSTRAP_NEEDED, false)
            val prompted = prefs.getBoolean(KEY_OVERLAY_BOOTSTRAP_PROMPTED, false)
            if (needed && !prompted) {
                prefs.edit().putBoolean(KEY_OVERLAY_BOOTSTRAP_PROMPTED, true).apply()
                request(
                    context = context,
                    type = PermissionType.OVERLAY,
                    title = "Display Over Other Apps",
                    message = "Allow Aura AI to show permission prompts while you use other apps.",
                    allowLabel = "Open Settings"
                )
            }
        }
    }
}
