package com.example.gemini.data.automation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.os.UserHandle
import android.os.UserManager

/**
 * Lets Jarvis open any app installed on the device by spoken name,
 * e.g. "open YouTube", "open camera", "launch WhatsApp".
 *
 * Supports Dual Apps / Cloned Apps / Multi-user profiles by querying LauncherApps
 * across all active UserHandles.
 */
object AppLauncher {

    data class InstalledApp(
        val label: String,
        val packageName: String,
        val userHandle: UserHandle? = null,
        val componentName: ComponentName? = null,
        val isDualOrWorkProfile: Boolean = false
    )

    sealed class OpenAppResult {
        data class Success(val app: InstalledApp) : OpenAppResult()
        data class MultipleFound(val appName: String, val matches: List<InstalledApp>) : OpenAppResult()
        data class NotFound(val appName: String) : OpenAppResult()
        object Failure : OpenAppResult()
    }

    fun getLaunchableApps(context: Context): List<InstalledApp> {
        val apps = mutableListOf<InstalledApp>()
        val pm = context.packageManager

        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager

        if (launcherApps != null && userManager != null) {
            try {
                val profiles: List<UserHandle> = userManager.userProfiles ?: listOf(Process.myUserHandle())
                val myUser = Process.myUserHandle()
                for (profile in profiles) {
                    val isDualOrWork = profile != myUser
                    val activityList = launcherApps.getActivityList(null, profile)
                    for (item in activityList) {
                        val pkg = item.applicationInfo.packageName
                        val label = item.label.toString()
                        apps.add(
                            InstalledApp(
                                label = label,
                                packageName = pkg,
                                userHandle = profile,
                                componentName = item.componentName,
                                isDualOrWorkProfile = isDualOrWork
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("AppLauncher", "LauncherApps query failed", e)
            }
        }

        if (apps.isEmpty()) {
            val intent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolveInfos = try {
                pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            } catch (e: Exception) {
                emptyList()
            }
            for (ri in resolveInfos) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (!ri.activityInfo.enabled) continue
                if (pm.getLaunchIntentForPackage(pkg) == null) continue
                val label = ri.loadLabel(pm).toString()
                val component = ComponentName(pkg, ri.activityInfo.name)
                apps.add(
                    InstalledApp(
                        label = label,
                        packageName = pkg,
                        userHandle = null,
                        componentName = component,
                        isDualOrWorkProfile = false
                    )
                )
            }
        }

        return apps
            .distinctBy { Pair(it.packageName, it.userHandle) }
            .sortedWith(compareBy({ it.label.lowercase() }, { it.isDualOrWorkProfile }))
    }

    private val SPOKEN_ALIASES: Map<String, List<String>> = mapOf(
        "phone" to listOf("phone", "dialer", "calls", "google phone", "phone by google", "telephone"),
        "dialer" to listOf("phone", "dialer", "calls", "google phone", "phone by google"),
        "calling app" to listOf("phone", "dialer", "calls"),
        "phone dialer" to listOf("phone", "dialer", "calls"),
        "call app" to listOf("phone", "dialer", "calls"),
        "call" to listOf("phone", "dialer", "calls"),
        "camera" to listOf("camera", "google camera"),
        "calculator" to listOf("calculator", "calc"),
        "settings" to listOf("settings"),
        "gallery" to listOf("gallery", "photos", "google photos"),
        "google pay" to listOf("gpay", "google pay"),
        "gpay" to listOf("gpay", "google pay"),
        "phone pay" to listOf("phonepe"),
        "phonepay" to listOf("phonepe"),
        "pubg" to listOf("bgmi", "pubg mobile", "pubg"),
        "pubg mobile" to listOf("bgmi", "pubg mobile", "pubg"),
        "free fire" to listOf("free fire max", "free fire"),
        "ff" to listOf("free fire max", "free fire"),
        "insta" to listOf("instagram"),
        "whats app" to listOf("whatsapp"),
        "snap chat" to listOf("snapchat"),
        "snap" to listOf("snapchat"),
        "fb" to listOf("facebook"),
        "yt" to listOf("youtube"),
        "photos" to listOf("photos", "google photos"),
        "google photos" to listOf("photos", "google photos"),
        "google photo" to listOf("photos", "google photos"),
        "photo" to listOf("photos", "google photos"),
        "chatgpt" to listOf("chatgpt", "chat gpt"),
        "chat gpt" to listOf("chatgpt", "chat gpt"),
        "gemini" to listOf("gemini", "google gemini"),
        "google gemini" to listOf("gemini", "google gemini"),
        "bard" to listOf("gemini", "google gemini")
    )

    fun findMatchingApps(context: Context, spokenName: String): List<InstalledApp> {
        return resolveMatchingApps(getLaunchableApps(context), spokenName)
    }

    internal fun resolveMatchingApps(allApps: List<InstalledApp>, spokenName: String): List<InstalledApp> {
        val rawQuery = spokenName.trim().lowercase()
        if (rawQuery.isEmpty()) return emptyList()

        val cleanQuery = rawQuery
            .replace(Regex("\\b(1|2|first|second|1st|2nd|dual|clone)\\b"), "")
            .trim()
            .ifEmpty { rawQuery }

        val isPhoneQuery = cleanQuery in listOf("phone", "dialer", "calling app", "phone dialer", "call app", "call", "calling")

        val apps = if (isPhoneQuery) {
            // Strictly exclude PhonePe when the user specifically requests Phone / Calling / Dialer
            allApps.filter { !it.label.lowercase().startsWith("phonepe") && !it.packageName.lowercase().contains("phonepe") }
        } else {
            allApps
        }

        val exactMatches = apps.filter { it.label.lowercase() == cleanQuery }
        if (exactMatches.isNotEmpty()) return exactMatches

        SPOKEN_ALIASES[cleanQuery]?.let { candidates ->
            for (candidate in candidates) {
                val hit = apps.filter { it.label.lowercase() == candidate }
                if (hit.isNotEmpty()) return hit
            }
            for (candidate in candidates) {
                val hit = apps.filter { it.label.lowercase().contains(candidate) }
                if (hit.isNotEmpty()) return hit
            }
        }

        val startsWithMatches = apps.filter { it.label.lowercase().startsWith(cleanQuery) }
        if (startsWithMatches.isNotEmpty()) return startsWithMatches

        val containsMatches = apps.filter { it.label.lowercase().contains(cleanQuery) }
        if (containsMatches.isNotEmpty()) return containsMatches

        val pkgMatches = apps.filter { it.packageName.lowercase().contains(cleanQuery.replace(" ", "")) }
        if (pkgMatches.isNotEmpty()) return pkgMatches

        if (cleanQuery != rawQuery) {
            val rawExact = apps.filter { it.label.lowercase() == rawQuery }
            if (rawExact.isNotEmpty()) return rawExact

            val rawContains = apps.filter { it.label.lowercase().contains(rawQuery) }
            if (rawContains.isNotEmpty()) return rawContains
        }

        return emptyList()
    }

    internal sealed class LaunchDecision {
        data class Launch(val app: InstalledApp, val appNumber: Int) : LaunchDecision()
        data class Ambiguous(val candidates: List<InstalledApp>) : LaunchDecision()
        object Empty : LaunchDecision()
    }

    internal fun planOpenAppDecision(
        matches: List<InstalledApp>,
        spokenName: String,
        appNumber: Int? = null,
        isDualProfileOnFirst: Boolean = false
    ): LaunchDecision {
        if (matches.isEmpty()) return LaunchDecision.Empty

        var targetIndex: Int? = appNumber?.let { it - 1 }
        if (targetIndex == null) {
            val rawLower = spokenName.lowercase()
            if (rawLower.contains(Regex("\\b(2|2nd|second|dual)\\b"))) {
                targetIndex = 1
            } else if (rawLower.contains(Regex("\\b(1|1st|first)\\b"))) {
                targetIndex = 0
            }
        }

        val isDual = matches.size >= 2 || isDualProfileOnFirst
        if (!isDual) {
            return LaunchDecision.Launch(matches[0], 1)
        }

        if (targetIndex != null && targetIndex in matches.indices) {
            return LaunchDecision.Launch(matches[targetIndex], targetIndex + 1)
        }

        if (targetIndex != null && matches.size == 1) {
            return LaunchDecision.Launch(matches[0], targetIndex + 1)
        }

        val displayMatches = if (matches.size >= 2) matches else listOf(
            matches[0],
            matches[0].copy(label = "${matches[0].label} 2", isDualOrWorkProfile = true)
        )
        return LaunchDecision.Ambiguous(displayMatches)
    }

    fun isDualAppEnabled(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val pkgLower = packageName.lowercase()

        try {
            val cr = context.contentResolver
            val settingKeys = listOf(
                "double_app_start_list",
                "clone_app_list",
                "app_clone_list",
                "multi_app_installed_list",
                "dual_app_official_list",
                "clone_apps"
            )
            for (key in settingKeys) {
                val v1 = android.provider.Settings.Secure.getString(cr, key)
                if (!v1.isNullOrEmpty() && v1.lowercase().contains(pkgLower)) return true

                val v2 = android.provider.Settings.System.getString(cr, key)
                if (!v2.isNullOrEmpty() && v2.lowercase().contains(pkgLower)) return true

                val v3 = android.provider.Settings.Global.getString(cr, key)
                if (!v3.isNullOrEmpty() && v3.lowercase().contains(pkgLower)) return true
            }
        } catch (_: Exception) {}

        return false
    }

    fun openAppResult(context: Context, spokenName: String, appNumber: Int? = null): OpenAppResult {
        val pm = context.packageManager
        // #23: Recognize Aura / Aura Pro spoken aliases directly
        if (com.example.gemini.data.live.AuraBrandAliasNormalizer.isAuraAppAlias(spokenName)) {
            val ownIntent = pm.getLaunchIntentForPackage(context.packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            if (ownIntent != null && ActivityLauncherHelper.startActivitySafely(context, ownIntent)) {
                return OpenAppResult.Success(InstalledApp(label = "Aura AI", packageName = context.packageName))
            }
        }
        val matches = findMatchingApps(context, spokenName)
        if (matches.isEmpty()) {
            val lower = spokenName.lowercase().trim()

            // Check if spokenName is a direct package name
            if (spokenName.contains(".") && !spokenName.contains(" ")) {
                val directIntent = pm.getLaunchIntentForPackage(spokenName.trim())
                if (directIntent != null) {
                    directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val ok = ActivityLauncherHelper.startActivitySafely(context, directIntent)
                    if (ok) return OpenAppResult.Success(InstalledApp(label = spokenName, packageName = spokenName))
                }
            }

            // System intent fallbacks
            if (lower in listOf("phone", "dialer", "calling app", "phone dialer", "call app", "call", "com.android.dialer", "com.google.android.dialer")) {
                val dialIntent = Intent(Intent.ACTION_DIAL).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                val ok = ActivityLauncherHelper.startActivitySafely(context, dialIntent)
                if (ok) return OpenAppResult.Success(InstalledApp(label = "Phone", packageName = "com.android.dialer"))
            }

            if (lower in listOf("camera", "take photo", "camera app")) {
                val camIntent = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                val ok = ActivityLauncherHelper.startActivitySafely(context, camIntent)
                if (ok) return OpenAppResult.Success(InstalledApp(label = "Camera", packageName = "com.android.camera"))
            }

            if (lower in listOf("calculator", "calc")) {
                val calcIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_APP_CALCULATOR)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val ok = ActivityLauncherHelper.startActivitySafely(context, calcIntent)
                if (ok) return OpenAppResult.Success(InstalledApp(label = "Calculator", packageName = "com.android.calculator2"))
            }

            if (lower in listOf("youtube", "yt", "youtube app", "com.google.android.youtube")) {
                val ytLaunch = pm.getLaunchIntentForPackage("com.google.android.youtube")?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                }
                if (ytLaunch != null && ActivityLauncherHelper.startActivitySafely(context, ytLaunch)) {
                    return OpenAppResult.Success(InstalledApp(label = "YouTube", packageName = "com.google.android.youtube"))
                }
                val ytIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com")).apply {
                    setPackage("com.google.android.youtube")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val ok = ActivityLauncherHelper.startActivitySafely(context, ytIntent)
                if (ok) return OpenAppResult.Success(InstalledApp(label = "YouTube", packageName = "com.google.android.youtube"))
            }

            if (lower in listOf("instagram", "insta", "instagram app", "com.instagram.android")) {
                val instaIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://instagram.com")).apply {
                    setPackage("com.instagram.android")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val ok = ActivityLauncherHelper.startActivitySafely(context, instaIntent)
                if (ok) return OpenAppResult.Success(InstalledApp(label = "Instagram", packageName = "com.instagram.android"))
            }

            if (lower in listOf("pinterest", "pinterest app", "com.pinterest")) {
                val pinIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://pinterest.com")).apply {
                    setPackage("com.pinterest")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val ok = ActivityLauncherHelper.startActivitySafely(context, pinIntent)
                if (ok) return OpenAppResult.Success(InstalledApp(label = "Pinterest", packageName = "com.pinterest"))
            }

            return OpenAppResult.NotFound(spokenName)
        }

        return when (val decision = planOpenAppDecision(
            matches = matches,
            spokenName = spokenName,
            appNumber = appNumber,
            isDualProfileOnFirst = isDualAppEnabled(context, matches[0].packageName)
        )) {
            is LaunchDecision.Launch -> {
                val success = launchInstalledApp(context, decision.app, decision.appNumber)
                if (success) OpenAppResult.Success(decision.app) else OpenAppResult.Failure
            }
            is LaunchDecision.Ambiguous -> OpenAppResult.MultipleFound(spokenName, decision.candidates)
            LaunchDecision.Empty -> OpenAppResult.NotFound(spokenName)
        }
    }

    fun launchApp(context: Context, appName: String, appNumber: Int? = null): Boolean {
        return openAppResult(context, appName, appNumber) is OpenAppResult.Success
    }

    fun launchInstalledApp(context: Context, app: InstalledApp, appNumber: Int = 1): Boolean {
        return try {
            val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
            val profiles = try { userManager?.userProfiles ?: emptyList() } catch (_: Exception) { emptyList() }
            val secondaryProfile = profiles.firstOrNull { it != Process.myUserHandle() }

            if (appNumber == 2 && launcherApps != null && secondaryProfile != null && app.componentName != null) {
                launcherApps.startMainActivity(app.componentName, secondaryProfile, null, null)
                return true
            }

            val launchIntent = context.packageManager.getLaunchIntentForPackage(app.packageName)
                ?: return false

            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

            if (appNumber == 2) {
                launchIntent.putExtra("multi_user_id", 999)
                launchIntent.putExtra("userId", 999)
                launchIntent.putExtra("clone_id", 1)
                launchIntent.putExtra("is_clone_app", true)
                launchIntent.putExtra("is_clone", true)
                launchIntent.putExtra("clone_app", true)
                launchIntent.putExtra("vivo_clone_id", 1)
                launchIntent.putExtra("android.intent.extra.USER_HANDLE", 95)
            } else {
                launchIntent.putExtra("multi_user_id", 0)
                launchIntent.putExtra("userId", 0)
                launchIntent.putExtra("clone_id", 0)
                launchIntent.putExtra("is_clone_app", false)
                launchIntent.putExtra("is_clone", false)
                launchIntent.putExtra("clone_app", false)
                launchIntent.putExtra("vivo_clone_id", 0)
                launchIntent.putExtra("android.intent.extra.USER_HANDLE", 0)
            }

            val launched = ActivityLauncherHelper.startActivitySafely(context, launchIntent)
            if (launched) {
                return true
            }
            if (launcherApps != null && app.userHandle != null && app.componentName != null) {
                val targetUser = if (appNumber == 2 && secondaryProfile != null) secondaryProfile else app.userHandle
                try {
                    launcherApps.startMainActivity(app.componentName, targetUser, null, null)
                    true
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
        } catch (e: Exception) {
            android.util.Log.e("AppLauncher", "Failed to launch ${app.packageName} (${app.userHandle})", e)
            false
        }
    }

    fun isAppInstalled(context: Context, spokenName: String): Boolean {
        return findMatchingApps(context, spokenName).isNotEmpty()
    }
}
