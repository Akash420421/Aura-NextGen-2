package com.example.gemini.data.payment

import android.Manifest
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.gemini.data.adb.DeviceAccess
import com.example.gemini.data.automation.AutomationAccessibilityService

/**
 * Pure list manipulation + Android Settings.Secure wrappers for temporarily removing and
 * restoring ONLY Aura's own AccessibilityService entry while preserving every other service.
 */
object AccessibilityToggleHelper {
    private const val TAG = "AccessibilityToggle"

    private fun isAuraEntry(
        entry: String,
        componentFull: String,
        componentShort: String,
        serviceClassSuffix: String
    ): Boolean {
        val clean = entry.trim()
        if (clean.isEmpty()) return false
        val normalizedSuffix = if (serviceClassSuffix.startsWith("/")) {
            serviceClassSuffix
        } else {
            "/$serviceClassSuffix"
        }
        return clean.equals(componentFull, ignoreCase = true) ||
            clean.equals(componentShort, ignoreCase = true) ||
            clean.endsWith(normalizedSuffix, ignoreCase = true)
    }

    /**
     * Removes all Aura entries (full, short, or class-suffix match) from a colon-delimited
     * `enabled_accessibility_services` string while keeping every other entry intact.
     */
    fun removeAccessibilityService(
        list: String?,
        componentFull: String,
        componentShort: String,
        serviceClassSuffix: String
    ): String {
        if (list.isNullOrBlank()) return ""
        return list.split(':')
            .map { it.trim() }
            .filter { entry ->
                entry.isNotEmpty() &&
                    !entry.equals("null", ignoreCase = true) &&
                    !isAuraEntry(entry, componentFull, componentShort, serviceClassSuffix)
            }
            .joinToString(":")
    }

    /**
     * Adds Aura's component once if missing while preserving all existing non-Aura entries and
     * eliminating duplicate Aura entries.
     */
    fun addAccessibilityService(
        list: String?,
        componentFull: String,
        componentShort: String,
        serviceClassSuffix: String
    ): String {
        val cleaned = if (list.isNullOrBlank()) {
            mutableListOf()
        } else {
            list.split(':')
                .map { it.trim() }
                .filter { entry ->
                    entry.isNotEmpty() &&
                        !entry.equals("null", ignoreCase = true) &&
                        !isAuraEntry(entry, componentFull, componentShort, serviceClassSuffix)
                }
                .toMutableList()
        }
        cleaned.add(componentFull)
        return cleaned.joinToString(":")
    }

    fun shouldAccessibilityBeEnabled(list: String?): Boolean {
        if (list.isNullOrBlank()) return false
        return list.split(':').any { entry ->
            val clean = entry.trim()
            clean.isNotEmpty() && !clean.equals("null", ignoreCase = true)
        }
    }

    fun hasAuraAccessibilityService(
        list: String?,
        componentFull: String,
        componentShort: String,
        serviceClassSuffix: String
    ): Boolean {
        if (list.isNullOrBlank()) return false
        return list.split(':').any { entry ->
            isAuraEntry(entry, componentFull, componentShort, serviceClassSuffix)
        }
    }

    private fun auraComponent(context: Context): ComponentName =
        ComponentName(context, AutomationAccessibilityService::class.java)

    private fun serviceSuffix(): String = "/${AutomationAccessibilityService::class.java.name}"

    fun hasWriteSecureSettings(context: Context): Boolean = runCatching {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun hasUsageStatsAccess(context: Context): Boolean = runCatching {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun disableAuraAccessibilityInSettings(context: Context): Boolean {
        if (!hasWriteSecureSettings(context)) return false
        return try {
            val cr = context.contentResolver
            val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            val comp = auraComponent(context)
            val updated = removeAccessibilityService(
                list = current,
                componentFull = comp.flattenToString(),
                componentShort = comp.flattenToShortString(),
                serviceClassSuffix = serviceSuffix()
            )
            val keepEnabled = if (shouldAccessibilityBeEnabled(updated)) 1 else 0
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, keepEnabled)
            Log.i(TAG, "Disabled Aura accessibility in Settings.Secure (remainingEnabled=$keepEnabled)")
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "WRITE_SECURE_SETTINGS rejected while disabling accessibility: ${e.message}")
            false
        } catch (e: Exception) {
            Log.w(TAG, "Failed to disable Aura accessibility in Settings.Secure: ${e.message}")
            false
        }
    }

    fun restoreAuraAccessibilityInSettings(context: Context): Boolean {
        if (!hasWriteSecureSettings(context)) return false
        return try {
            val cr = context.contentResolver
            val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            val comp = auraComponent(context)
            val updated = addAccessibilityService(
                list = current,
                componentFull = comp.flattenToString(),
                componentShort = comp.flattenToShortString(),
                serviceClassSuffix = serviceSuffix()
            )
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            Log.i(TAG, "Restored Aura accessibility in Settings.Secure")
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "WRITE_SECURE_SETTINGS rejected while restoring accessibility: ${e.message}")
            false
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore Aura accessibility in Settings.Secure: ${e.message}")
            false
        }
    }

    /**
     * One-time setup via picked shell access (ADB / Shizuku / Root):
     * grants `WRITE_SECURE_SETTINGS` and `GET_USAGE_STATS` for the dynamic app package name.
     */
    suspend fun grantPaymentProtectionSetupViaShell(context: Context): Result<Unit> {
        DeviceAccess.notReadyMessage()?.let { return Result.failure(IllegalStateException(it)) }
        val pkg = context.packageName
        if (!hasWriteSecureSettings(context)) {
            val res = DeviceAccess.shell("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS")
            if (res.exitCode != 0 && !hasWriteSecureSettings(context)) {
                return Result.failure(
                    IllegalStateException(
                        res.output.ifBlank { "Failed to grant WRITE_SECURE_SETTINGS (exit ${res.exitCode})" }
                    )
                )
            }
        }
        if (!hasUsageStatsAccess(context)) {
            var res = DeviceAccess.shell("cmd appops set $pkg GET_USAGE_STATS allow")
            if (res.exitCode != 0 && !hasUsageStatsAccess(context)) {
                res = DeviceAccess.shell("appops set $pkg GET_USAGE_STATS allow")
            }
            if (res.exitCode != 0 && !hasUsageStatsAccess(context)) {
                return Result.failure(
                    IllegalStateException(
                        res.output.ifBlank { "Failed to grant GET_USAGE_STATS (exit ${res.exitCode})" }
                    )
                )
            }
        }
        val secureOk = hasWriteSecureSettings(context)
        val usageOk = hasUsageStatsAccess(context)
        return if (secureOk && usageOk) {
            Result.success(Unit)
        } else {
            val missing = buildList {
                if (!secureOk) add("WRITE_SECURE_SETTINGS")
                if (!usageOk) add("GET_USAGE_STATS")
            }.joinToString(", ")
            Result.failure(IllegalStateException("Still missing permission(s): $missing"))
        }
    }

    /**
     * Secondary restore path via shell (ADB / Shizuku / Root) if direct Settings.Secure write
     * fails or permission is unavailable.
     */
    suspend fun restoreAuraAccessibilityViaShell(context: Context): Boolean {
        if (DeviceAccess.notReadyMessage() != null) return false
        return runCatching {
            val read = DeviceAccess.shell("settings get secure enabled_accessibility_services")
            if (read.exitCode != 0) return false
            val comp = auraComponent(context)
            val updated = addAccessibilityService(
                list = read.output.trim(),
                componentFull = comp.flattenToString(),
                componentShort = comp.flattenToShortString(),
                serviceClassSuffix = serviceSuffix()
            )
            val writeList = DeviceAccess.shell(
                "settings put secure enabled_accessibility_services ${DeviceAccess.quote(updated)}"
            )
            val writeFlag = DeviceAccess.shell("settings put secure accessibility_enabled 1")
            val ok = writeList.exitCode == 0 && writeFlag.exitCode == 0
            Log.i(TAG, "Restored Aura accessibility via shell (ok=$ok)")
            ok
        }.getOrDefault(false)
    }
}
