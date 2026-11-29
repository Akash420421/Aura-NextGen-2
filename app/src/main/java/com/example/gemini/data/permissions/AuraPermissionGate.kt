package com.example.gemini.data.permissions

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.gemini.data.automation.ActivityLauncherHelper
import com.example.gemini.data.automation.AndroidAutomation
import com.example.gemini.data.automation.AutomationAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Unified in-app permission popup gate. Instead of silently jumping to Android Settings
 * or falsely refusing tasks for "security reasons", missing permissions enqueue a visible
 * Material 3 dialog explaining why the permission is needed and auto-retrying once granted.
 */
object AuraPermissionGate {
    private const val TAG = "AuraPermissionGate"

    enum class PermissionType(val isRuntimePermission: Boolean = false, val manifestPermission: String? = null) {
        NOTIFICATION_POLICY,
        WRITE_SETTINGS,
        ACCESSIBILITY,
        OVERLAY,
        RECORD_AUDIO(isRuntimePermission = true, manifestPermission = Manifest.permission.RECORD_AUDIO),
        READ_CONTACTS(isRuntimePermission = true, manifestPermission = Manifest.permission.READ_CONTACTS),
        CALL_PHONE(isRuntimePermission = true, manifestPermission = Manifest.permission.CALL_PHONE),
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
        val allowLabel: String = "Allow Permission",
        val onRetry: (() -> Unit)? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _pendingRequest = MutableStateFlow<Request?>(null)
    val pendingRequest: StateFlow<Request?> = _pendingRequest.asStateFlow()

    @Volatile
    private var awaitedAfterSettings: Request? = null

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
                AutomationAccessibilityService.instance != null ||
                    AndroidAutomation.isServiceEnabledInSettings(app)
            }
            PermissionType.OVERLAY -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) true
                else runCatching { Settings.canDrawOverlays(app) }.getOrDefault(false)
            }
            PermissionType.RECORD_AUDIO, PermissionType.READ_CONTACTS, PermissionType.CALL_PHONE -> {
                val perm = type.manifestPermission ?: return true
                ContextCompat.checkSelfPermission(app, perm) == PackageManager.PERMISSION_GRANTED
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
        allowLabel: String = "Allow Permission",
        onRetry: (() -> Unit)? = null
    ) {
        if (isGranted(context, type)) {
            onRetry?.let { scope.launch { runCatching { it() } } }
            return
        }
        val req = Request(
            id = System.nanoTime(),
            type = type,
            title = title,
            message = message,
            allowLabel = allowLabel,
            onRetry = onRetry
        )
        _pendingRequest.value = req
        Log.i(TAG, "Queued in-app permission prompt: $type ($title)")
    }

    fun requestDndAccess(context: Context, actionDescription: String = "Do Not Disturb aur ringer/mute volume change", onRetry: (() -> Unit)? = null) {
        request(
            context = context,
            type = PermissionType.NOTIFICATION_POLICY,
            title = "Do Not Disturb Access Needed",
            message = "$actionDescription karne ke liye Do Not Disturb Access permission chahiye. Agar aap Allow karte hain to main ye kaam turant kar sakta hoon.",
            allowLabel = "Allow Permission",
            onRetry = onRetry
        )
    }

    fun requestWriteSettings(context: Context, actionDescription: String = "Brightness aur system settings change", onRetry: (() -> Unit)? = null) {
        request(
            context = context,
            type = PermissionType.WRITE_SETTINGS,
            title = "Modify System Settings Permission",
            message = "$actionDescription karne ke liye Modify System Settings permission chahiye. Agar aap Allow karte hain to main ye kaam turant kar sakta hoon.",
            allowLabel = "Allow Permission",
            onRetry = onRetry
        )
    }

    fun requestAccessibility(context: Context, actionDescription: String = "Screen & Chrome control", onRetry: (() -> Unit)? = null) {
        request(
            context = context,
            type = PermissionType.ACCESSIBILITY,
            title = "Accessibility Service Permission",
            message = "$actionDescription ke liye Aura Accessibility Service enable karni hogi. Agar aap Allow karte hain to main ye kaam turant kar sakta hoon.",
            allowLabel = "Open Accessibility Settings",
            onRetry = onRetry
        )
    }

    fun dismiss() {
        _pendingRequest.value = null
    }

    /** Called when user clicks "Allow" for non-runtime Settings permissions. */
    fun launchSettingsFor(context: Context, request: Request) {
        _pendingRequest.value = null
        awaitedAfterSettings = request
        val intent = when (request.type) {
            PermissionType.NOTIFICATION_POLICY -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            PermissionType.WRITE_SETTINGS -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
            PermissionType.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            PermissionType.OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        }.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        ActivityLauncherHelper.startActivitySafely(context, intent)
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
        val awaited = awaitedAfterSettings ?: return
        if (isGranted(context, awaited.type)) {
            awaitedAfterSettings = null
            awaited.onRetry?.let { retry -> scope.launch { runCatching { retry() } } }
        }
    }
}
