package com.example.gemini.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.SettingsAccessibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.gemini.data.automation.AndroidAutomation
import com.example.gemini.theme.AppColors
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.theme.isAppInDarkTheme

/**
 * Pure-Kotlin summary of first-run setup progress for [GuidedSetupSheet].
 */
data class GuidedSetupProgress(
    val coreReady: Boolean,
    val anyAgentReady: Boolean,
    val voiceReady: Boolean
) {
    val completedSteps: Int
        get() = listOf(coreReady, anyAgentReady, voiceReady).count { it }
    val totalSteps: Int = 3
    val badgeLabel: String
        get() = "$completedSteps / $totalSteps ready"
}

/**
 * Guided step-by-step setup sheet in Aura AI's own monochrome surface style (crisp in both
 * Pure White and OLED Pure Black). Gives fresh users one clear checklist for Core Engine,
 * agents (API Key / Expert / Intelligent / Aura Free / Goose), and optional Voice permissions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GuidedSetupSheet(
    isLocalToolsInstalled: Boolean,
    apiKeyConfigured: Boolean,
    expertReady: Boolean,
    intelligentReady: Boolean,
    auraFreeReady: Boolean,
    gooseReady: Boolean,
    voiceKeySet: Boolean,
    onInstallCoreTools: () -> Unit,
    onOpenApiKeySettings: () -> Unit,
    onOpenAgentsSettings: () -> Unit,
    onOpenVoiceSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var hasMic by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var a11yRunning by remember { mutableStateOf(AndroidAutomation.isServiceRunning()) }
    var a11yEnabledInSettings by remember {
        mutableStateOf(runCatching { AndroidAutomation.isServiceEnabledInSettings(context) }.getOrDefault(false))
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                a11yRunning = AndroidAutomation.isServiceRunning()
                a11yEnabledInSettings =
                    runCatching { AndroidAutomation.isServiceEnabledInSettings(context) }.getOrDefault(false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasMic = granted
    }

    val anyAgentReady = apiKeyConfigured || expertReady || intelligentReady || auraFreeReady || gooseReady
    val voiceReady = voiceKeySet && hasMic
    val progress = GuidedSetupProgress(
        coreReady = isLocalToolsInstalled,
        anyAgentReady = anyAgentReady,
        voiceReady = voiceReady
    )
    val amber = AppColors.warning

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = AppColors.card,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Quick Setup",
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = AppColors.onBackground
                    )
                    Text(
                        text = "Everything your agents and voice mode need in one place.",
                        fontSize = 12.5.sp,
                        color = AppColors.textSecondary
                    )
                }
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (progress.completedSteps == progress.totalSteps) {
                        QuotaGreen.copy(alpha = 0.14f)
                    } else {
                        AppColors.fill
                    },
                    border = BorderStroke(
                        0.8.dp,
                        if (progress.completedSteps == progress.totalSteps) QuotaGreen.copy(alpha = 0.4f) else AppColors.border
                    )
                ) {
                    Text(
                        text = progress.badgeLabel,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (progress.completedSteps == progress.totalSteps) QuotaGreen else AppColors.onBackground,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            // Step 1: Core Engine
            SetupSectionCard(title = "Step 1 · Core Engine", isDark = isDark) {
                SetupChecklistRow(
                    title = "Local Tools & Runtime",
                    subtitle = if (isLocalToolsInstalled) {
                        "Installed · Required for Expert, Intelligent, Aura Free & Goose"
                    } else {
                        "Needed once for Expert, Intelligent, Aura Free & Goose"
                    },
                    dotColor = if (isLocalToolsInstalled) QuotaGreen else amber,
                    actionLabel = if (isLocalToolsInstalled) "Ready" else "Install",
                    actionEnabled = !isLocalToolsInstalled,
                    primary = !isLocalToolsInstalled,
                    onClick = {
                        onDismiss()
                        onInstallCoreTools()
                    }
                )
            }

            // Step 2: Agents
            SetupSectionCard(title = "Step 2 · Pick an Agent", isDark = isDark) {
                SetupChecklistRow(
                    title = "API Key",
                    subtitle = if (apiKeyConfigured) "Key saved · No install needed" else "Works instantly — no install needed",
                    dotColor = if (apiKeyConfigured) QuotaGreen else amber,
                    actionLabel = if (apiKeyConfigured) "Manage" else "Add key",
                    actionEnabled = true,
                    primary = !apiKeyConfigured && !isLocalToolsInstalled,
                    onClick = {
                        onDismiss()
                        onOpenApiKeySettings()
                    }
                )
                HorizontalDivider(color = AppColors.border, thickness = 0.6.dp)
                SetupChecklistRow(
                    title = "Expert",
                    subtitle = when {
                        expertReady -> "Ready"
                        !isLocalToolsInstalled -> "Install Core Engine first"
                        else -> "Tap to sign in or check status"
                    },
                    dotColor = if (expertReady) QuotaGreen else amber,
                    actionLabel = when {
                        expertReady -> "Ready"
                        !isLocalToolsInstalled -> "Install"
                        else -> "Setup"
                    },
                    actionEnabled = !expertReady,
                    primary = false,
                    onClick = {
                        onDismiss()
                        if (!isLocalToolsInstalled) onInstallCoreTools() else onOpenAgentsSettings()
                    }
                )
                HorizontalDivider(color = AppColors.border, thickness = 0.6.dp)
                SetupChecklistRow(
                    title = "Intelligent",
                    subtitle = when {
                        intelligentReady -> "Ready"
                        !isLocalToolsInstalled -> "Install Core Engine first"
                        else -> "Sign in with ChatGPT account"
                    },
                    dotColor = if (intelligentReady) QuotaGreen else amber,
                    actionLabel = when {
                        intelligentReady -> "Ready"
                        !isLocalToolsInstalled -> "Install"
                        else -> "Sign in"
                    },
                    actionEnabled = !intelligentReady,
                    primary = false,
                    onClick = {
                        onDismiss()
                        if (!isLocalToolsInstalled) onInstallCoreTools() else onOpenAgentsSettings()
                    }
                )
                HorizontalDivider(color = AppColors.border, thickness = 0.6.dp)
                SetupChecklistRow(
                    title = "Aura Free",
                    subtitle = when {
                        auraFreeReady -> "Ready · Free models available"
                        !isLocalToolsInstalled -> "Install Core Engine first"
                        else -> "Connect or start free models"
                    },
                    dotColor = if (auraFreeReady) QuotaGreen else amber,
                    actionLabel = when {
                        auraFreeReady -> "Ready"
                        !isLocalToolsInstalled -> "Install"
                        else -> "Setup"
                    },
                    actionEnabled = !auraFreeReady,
                    primary = false,
                    onClick = {
                        onDismiss()
                        if (!isLocalToolsInstalled) onInstallCoreTools() else onOpenAgentsSettings()
                    }
                )
                HorizontalDivider(color = AppColors.border, thickness = 0.6.dp)
                SetupChecklistRow(
                    title = "Goose",
                    subtitle = when {
                        gooseReady -> "Ready · Uses free Codex login"
                        !isLocalToolsInstalled -> "Install Core Engine first"
                        else -> "Reuses your Intelligent (Codex) login"
                    },
                    dotColor = if (gooseReady) QuotaGreen else amber,
                    actionLabel = when {
                        gooseReady -> "Ready"
                        !isLocalToolsInstalled -> "Install"
                        else -> "Setup"
                    },
                    actionEnabled = !gooseReady,
                    primary = false,
                    onClick = {
                        onDismiss()
                        if (!isLocalToolsInstalled) onInstallCoreTools() else onOpenAgentsSettings()
                    }
                )
            }

            // Step 3: Voice Mode (optional)
            SetupSectionCard(title = "Step 3 · Voice Mode (Optional)", isDark = isDark) {
                SetupChecklistRow(
                    title = "Microphone",
                    subtitle = if (hasMic) "Allowed" else "Required for Live Voice Mode",
                    dotColor = if (hasMic) QuotaGreen else amber,
                    actionLabel = if (hasMic) "Done" else "Allow",
                    actionEnabled = !hasMic,
                    primary = false,
                    onClick = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                )
                HorizontalDivider(color = AppColors.border, thickness = 0.6.dp)
                SetupChecklistRow(
                    title = "Accessibility",
                    subtitle = when {
                        a11yRunning -> "Active · Phone actions ready"
                        a11yEnabledInSettings -> "Turned ON in Settings (restarting)"
                        else -> "Needed for taps, scrolling & WhatsApp"
                    },
                    dotColor = when {
                        a11yRunning -> QuotaGreen
                        a11yEnabledInSettings -> QuotaGreen
                        else -> amber
                    },
                    actionLabel = if (a11yRunning || a11yEnabledInSettings) "Done" else "Enable",
                    actionEnabled = !(a11yRunning || a11yEnabledInSettings),
                    primary = false,
                    onClick = { AndroidAutomation.openAccessibilitySettings(context) }
                )
                HorizontalDivider(color = AppColors.border, thickness = 0.6.dp)
                SetupChecklistRow(
                    title = "Gemini Live API Key",
                    subtitle = if (voiceKeySet) "Key set" else "Add free Gemini key for Voice Mode",
                    dotColor = if (voiceKeySet) QuotaGreen else amber,
                    actionLabel = if (voiceKeySet) "Manage" else "Add key",
                    actionEnabled = true,
                    primary = false,
                    onClick = {
                        onDismiss()
                        onOpenVoiceSettings()
                    }
                )
            }

            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AppColors.onBackground,
                    contentColor = AppColors.background
                ),
                modifier = Modifier.fillMaxWidth().height(46.dp)
            ) {
                Text("Done", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun SetupSectionCard(
    title: String,
    isDark: Boolean,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
            color = AppColors.textSecondary,
            modifier = Modifier.padding(start = 4.dp)
        )
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = AppColors.fill,
            border = BorderStroke(if (isDark) 0.8.dp else 0.6.dp, AppColors.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                content()
            }
        }
    }
}

@Composable
private fun SetupChecklistRow(
    title: String,
    subtitle: String,
    dotColor: Color,
    actionLabel: String,
    actionEnabled: Boolean,
    primary: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = AppColors.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                color = AppColors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(8.dp))
        if (!actionEnabled) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = QuotaGreen,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = actionLabel,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = QuotaGreen
                )
            }
        } else if (primary) {
            Button(
                onClick = onClick,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AppColors.onBackground,
                    contentColor = AppColors.background
                ),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier.height(32.dp)
            ) {
                Text(actionLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        } else {
            OutlinedButton(
                onClick = onClick,
                shape = RoundedCornerShape(50),
                border = BorderStroke(0.9.dp, AppColors.border),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = AppColors.onBackground),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.height(32.dp)
            ) {
                Text(actionLabel, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            }
        }
    }
}
