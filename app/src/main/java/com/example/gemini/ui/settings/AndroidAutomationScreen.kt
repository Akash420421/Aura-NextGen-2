package com.example.gemini.ui.settings

import com.example.gemini.ui.components.bouncyVerticalScroll
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.adb.AdbConnectManager
import com.example.gemini.data.adb.DeviceAccess
import com.example.gemini.data.adb.RootShell
import com.example.gemini.data.adb.ShizukuShell
import com.example.gemini.data.automation.AndroidAutomation
import com.example.gemini.data.automation.AutomationAccessibilityService
import com.example.gemini.theme.QuotaGreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Android Automation has no on/off switch: it is "on" once the user grants the Accessibility service here,
 * and the android_automation_mcp server refuses to connect until then.
 */
@Composable
fun AndroidAutomationScreen(cardBg: Color, cardBorder: BorderStroke, onOpenAdbConnect: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { AdbConnectManager.init(context); DeviceAccess.init(context); AdbConnectManager.refresh() }
    val adb by AdbConnectManager.state.collectAsState()
    val accessMode by DeviceAccess.mode.collectAsState()
    val shizuku by ShizukuShell.status.collectAsState()
    val root by RootShell.state.collectAsState()

    val serviceConnected by AutomationAccessibilityService.isConnected.collectAsState()
    val activePkg by AutomationAccessibilityService.activePackage.collectAsState()
    val running = serviceConnected || AndroidAutomation.isServiceRunning()
    var enabledInSettings by remember { mutableStateOf(AndroidAutomation.isServiceEnabledInSettings(context)) }
    var hasSecureSettings by remember { mutableStateOf(com.example.gemini.data.payment.AccessibilityToggleHelper.hasWriteSecureSettings(context)) }
    var hasUsageStats by remember { mutableStateOf(com.example.gemini.data.payment.AccessibilityToggleHelper.hasUsageStatsAccess(context)) }
    val paymentGuardActive by com.example.gemini.data.payment.PaymentAppGuard.isGuardActive.collectAsState()
    val paymentGuardPkg by com.example.gemini.data.payment.PaymentAppGuard.activePaymentPackage.collectAsState()
    var grantingPaymentSetup by remember { mutableStateOf(false) }
    var paymentSetupError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(running) {
        com.example.gemini.data.payment.PaymentAppGuard.init(context)
        while (true) {
            enabledInSettings = AndroidAutomation.isServiceEnabledInSettings(context)
            hasSecureSettings = com.example.gemini.data.payment.AccessibilityToggleHelper.hasWriteSecureSettings(context)
            hasUsageStats = com.example.gemini.data.payment.AccessibilityToggleHelper.hasUsageStatsAccess(context)
            delay(1500)
        }
    }
    var enablingViaAdb by remember { mutableStateOf(false) }
    var adbError by remember { mutableStateOf<String?>(null) }
    var screenPreview by remember { mutableStateOf<String?>(null) }
    val adbDevice = adb.connectedDevice
    LaunchedEffect(Unit) {
        while (true) {
            ShizukuShell.refresh()
            delay(2000)
        }
    }
    val accessReady = when (accessMode) {
        DeviceAccess.Mode.ADB -> adbDevice != null
        DeviceAccess.Mode.SHIZUKU -> shizuku.ready
        DeviceAccess.Mode.ROOT -> root.check == RootShell.Check.GRANTED
    }
    val accessDetail = when (accessMode) {
        DeviceAccess.Mode.ADB -> adbDevice?.serial
        DeviceAccess.Mode.SHIZUKU -> if (shizuku.ready) "as ${shizuku.userLabel}" else null
        DeviceAccess.Mode.ROOT -> if (accessReady) "su" else null
    }

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Status
        val (tint, title, subtitle) = when {
            running -> Triple(QuotaGreen, "Allowed", "Agents with the Android Automation MCP can control this phone")
            enabledInSettings -> Triple(Amber, "Not running", "The service is on but Android hasn't started it. Turn it off and on again.")
            else -> Triple(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), "Not allowed", "Grant the permissions below to use it")
        }
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = com.example.gemini.theme.AppColors.card,
            shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.5.dp,
            border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border)
        ) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                    Icon(com.example.gemini.ui.icons.AuraIcons.TouchTap, null, tint = com.example.gemini.ui.icons.AuraIcons.Ink, modifier = Modifier.size(24.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 15.5.sp, fontWeight = FontWeight.Bold, color = com.example.gemini.theme.AppColors.onBackground)
                    Text(subtitle, fontSize = 12.sp, color = com.example.gemini.theme.AppColors.textSecondary)
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = com.example.gemini.theme.AppColors.fill,
            border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border)
        ) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.WarningAmber, null, tint = com.example.gemini.theme.AppColors.onBackground, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    "Grants screen read, tap, type, and app control to connected AI agents.",
                    fontSize = 12.sp,
                    color = com.example.gemini.theme.AppColors.textSecondary
                )
            }
        }

        // 1. Accessibility service (required)
        val hasDuplicates = remember(running) { AndroidAutomation.hasDuplicateEntries(context) }
        StepCard(1, "Accessibility service", if (running) "Allowed" else "Required", cardBg, cardBorder, badgeColor = if (running) QuotaGreen else Amber) {
            Hint("Reads the screen, taps, swipes, pinches, drags, types, observes notifications and takes screenshots. In Accessibility settings, open \"Aura AI Automation\" (it may be under Installed apps or Downloaded apps) and turn it on.")
            CheckRow("Aura AI Automation", running)
            if (hasDuplicates) {
                Surface(shape = RoundedCornerShape(10.dp), color = Amber.copy(alpha = 0.14f)) {
                    Text(
                        "Duplicate Accessibility entries detected. Toggle all \"Aura AI Automation\" entries OFF and then back ON once to clean up stale entries.",
                        fontSize = 12.sp,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
            if (!running) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { AndroidAutomation.openAccessibilitySettings(context) }) { Text("Open Accessibility") }
                    if (accessReady) OutlinedButton(
                        enabled = !enablingViaAdb,
                        onClick = {
                            enablingViaAdb = true; adbError = null
                            scope.launch {
                                AndroidAutomation.enableViaShell(context).onFailure { adbError = it.message }
                                enablingViaAdb = false
                            }
                        }
                    ) { Text(if (enablingViaAdb) "Turning on…" else "Turn on with ${accessMode.label}") }
                }
                adbError?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                Surface(shape = RoundedCornerShape(10.dp), color = Amber.copy(alpha = 0.1f)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Switch greyed out, or \"Restricted setting\"?", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Android 13+ blocks this for apps installed from a file. Open App info, tap ⋮ (top right) → Allow restricted settings, " +
                                "then turn the service on. Or connect ADB and use Turn on with ADB.",
                            fontSize = 12.sp
                        )
                        TextButton(contentPadding = PaddingValues(0.dp), onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }) { Text("Open App info") }
                    }
                }
            } else {
                activePkg?.let { pkg ->
                    Text(
                        "Active window: $pkg",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                    )
                }
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = { AndroidAutomation.openAccessibilitySettings(context) }) {
                        Text("Turn off in Accessibility", maxLines = 1, softWrap = false)
                    }
                    FilledTonalButton(onClick = {
                        val snap = AutomationAccessibilityService.instance?.readScreenContent(includeAllWindows = true, maxBlocks = 30)
                        screenPreview = snap?.toFormattedString() ?: "Accessibility service returned no active window."
                    }) {
                        Text("Test screen read", maxLines = 1, softWrap = false)
                    }
                }
                screenPreview?.let { preview ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("Live Screen Read Preview", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                TextButton(contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp), onClick = { screenPreview = null }) {
                                    Text("Hide", fontSize = 11.5.sp)
                                }
                            }
                            Text(
                                preview.take(900),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                lineHeight = 14.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                            )
                        }
                    }
                }
            }
        }

        // Payment App Protection (auto-pause Accessibility during UPI/banking apps & auto-restore)
        val paymentSetupComplete = hasSecureSettings && hasUsageStats
        val pkgName = context.packageName
        Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = cardBg), border = cardBorder) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Payment App Protection", fontSize = 14.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = (if (paymentSetupComplete) QuotaGreen else Amber).copy(alpha = 0.14f)
                    ) {
                        Text(
                            if (paymentSetupComplete) "Ready" else "Setup",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (paymentSetupComplete) QuotaGreen else Amber,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
                Hint(
                    "Paytm, PhonePe, GPay and banking apps block payments when Accessibility is ON. " +
                        "Aura automatically turns its Accessibility OFF while a payment/banking app is open and turns it back ON automatically after you leave, so all Aura features keep working normally."
                )
                CheckRow("WRITE_SECURE_SETTINGS", hasSecureSettings)
                CheckRow("Usage Access (foreground detect)", hasUsageStats)
                if (paymentGuardActive) {
                    Text(
                        "Payment mode active — Aura paused for ${paymentGuardPkg ?: "payment app"}.",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Amber
                    )
                } else if (paymentSetupComplete) {
                    Text(
                        "Ready — automatic payment protection on (Accessibility: ${if (running) "active" else "not running"}).",
                        fontSize = 12.sp,
                        color = QuotaGreen
                    )
                } else {
                    Text("One-time setup needed for automatic restore:", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (accessReady) {
                            Button(
                                enabled = !grantingPaymentSetup,
                                onClick = {
                                    grantingPaymentSetup = true
                                    paymentSetupError = null
                                    scope.launch {
                                        com.example.gemini.data.payment.PaymentAppGuard.grantSetupViaShell(context)
                                            .onSuccess {
                                                hasSecureSettings = com.example.gemini.data.payment.AccessibilityToggleHelper.hasWriteSecureSettings(context)
                                                hasUsageStats = com.example.gemini.data.payment.AccessibilityToggleHelper.hasUsageStatsAccess(context)
                                            }
                                            .onFailure { paymentSetupError = it.message }
                                        grantingPaymentSetup = false
                                    }
                                }
                            ) { Text(if (grantingPaymentSetup) "Granting…" else "Grant via ${accessMode.label}") }
                        }
                        OutlinedButton(onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }) { Text("Open Usage Access Settings") }
                    }
                    paymentSetupError?.let {
                        Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Manual ADB commands:", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                "pm grant $pkgName android.permission.WRITE_SECURE_SETTINGS\nappops set $pkgName GET_USAGE_STATS allow",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                lineHeight = 14.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                            )
                        }
                    }
                    Hint("Even without setup, opening a payment app still disables Aura accessibility immediately so payment is never blocked; automatic re-enable needs this one-time setup (without it, tap the notification to restore Aura).")
                }
            }
        }

        // Auto-Skip Ads (YouTube & Instagram)
        val autoSkipYt by com.example.gemini.data.jarvis.JarvisPreferences.autoSkipYouTubeAds.state.collectAsState()
        val autoSkipIg by com.example.gemini.data.jarvis.JarvisPreferences.autoSkipAdReels.state.collectAsState()
        Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = cardBg), border = cardBorder) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Auto-Skip Ads (YouTube & Instagram)", fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("YouTube ads", fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "Automatically taps Skip Ad on YouTube in the app and in Aura's in-app browser; skips sponsored YouTube Shorts.",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                    }
                    Switch(
                        checked = autoSkipYt,
                        onCheckedChange = { com.example.gemini.data.jarvis.JarvisPreferences.autoSkipYouTubeAds.set(it) }
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Instagram & Reels ads", fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "Automatically swipes past Sponsored/Ad Reels and feed ads in Instagram (also YouTube Shorts/Facebook/Snapchat reels) and skips sponsored posts/reels on instagram.com inside Aura's in-app browser.",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                    }
                    Switch(
                        checked = autoSkipIg,
                        onCheckedChange = { com.example.gemini.data.jarvis.JarvisPreferences.autoSkipAdReels.set(it) }
                    )
                }
                Hint(
                    "Native app auto-skip requires the Accessibility service above (" +
                        (if (running) "currently active" else "currently not running") +
                        "). In-app browser auto-skip works automatically whenever Aura's browser is used."
                )
            }
        }

        // 2. Screenshots come with the service on Android 11+
        val screenshots = AndroidAutomation.canTakeScreenshots()
        StepCard(2, "Screenshots", if (screenshots && running) "Allowed" else null, cardBg, cardBorder) {
            Hint(
                if (screenshots) "Included with the accessibility service. Apps that block screenshots (banking, DRM video) show up black."
                else "Android 10 and older can't take screenshots through accessibility; connect ADB below to allow them."
            )
        }

        // 3. Shell access (optional): ADB, Shizuku or root, picked in ADB Connect
        StepCard(3, "Shell access (optional)", if (accessReady) "Ready" else "Optional", cardBg, cardBorder,
            badgeColor = if (accessReady) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)) {
            Hint("Adds what accessibility can't do: pressing any key, installing, uninstalling and force-stopping apps, and running shell commands. Uses whichever mode is picked in ADB Connect (ADB, Shizuku or Root).")
            CheckRow("${accessMode.label} ready", accessReady)
            accessDetail?.let { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
            if (!accessReady) OutlinedButton(onClick = onOpenAdbConnect) { Text("Open ADB Connect") }
        }

        // 4. Virtual screen (Android 11+): apps the AI opens run on a hidden second screen
        if (com.example.gemini.data.vscreen.VScreen.isSupported()) {
            com.example.gemini.ui.vscreen.VScreenSettingsCard(cardBg, cardBorder, accessReady)
        }

        // Next step
        Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = cardBg), border = cardBorder) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Then add the MCP", fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                Hint("In Settings → MCP Servers (Expert) or Claude Code → MCP servers, tap the \"Android\" preset. " +
                    "Until the accessibility service is allowed here, the server refuses to connect and the agent is told what's missing.")
                Text(AndroidAutomation.tools(context).let { t -> (0 until t.length()).joinToString(" · ") { t.getJSONObject(it).getString("name").removePrefix("android_") } },
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
            }
        }
    }
}
