package com.example.gemini.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Rule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.gemini.R
import com.example.gemini.data.jarvis.JarvisPreferences
import com.example.gemini.data.jarvis.ShakeWakeDetector
import com.example.gemini.data.memory.AgentMemory
import com.example.gemini.data.voice.AgyVoicePreferences
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.browser.mcp.LightpandaManager
import com.example.gemini.ui.components.bouncyVerticalScroll
import com.example.gemini.ui.icons.AuraIcons
import com.example.gemini.ui.settings.search.searchableSetting
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Category 1 -> Memory & Instructions:
 * Consolidates Agent Memory & History, Commands & Instructions (with per-agent custom prompts),
 * and Slash Commands in one clean screen.
 */
@Composable
fun MemoryAndInstructionsSubScreen(
    cardBg: Color,
    cardBorder: BorderStroke,
    onNavigate: (SettingsSection) -> Unit
) {
    val context = LocalContext.current
    LaunchedEffect(context) {
        com.example.gemini.data.agent.AgentSystemPrompts.init(context)
    }
    val memoryOn by AgentMemory.enabled.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        SettingsRowGroup(
            items = listOf(
                SettingsRowItem(
                    AuraIcons.Memory,
                    AuraIcons.Ink,
                    "Agent Memory & History",
                    if (memoryOn) "On" else "Off"
                ) { onNavigate(SettingsSection.AGENT_MEMORY) },
                SettingsRowItem(
                    Icons.Outlined.Rule,
                    AuraIcons.Ink,
                    "Commands & Instructions"
                ) { onNavigate(SettingsSection.GLOBAL_CONTEXT) },
                SettingsRowItem(
                    AuraIcons.SlashCommand,
                    AuraIcons.Ink,
                    "Slash Commands"
                ) { onNavigate(SettingsSection.SLASH_COMMANDS) }
            ),
            cardBg = com.example.gemini.theme.AppColors.card
        )
        Text(
            "Custom system prompt",
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
            color = com.example.gemini.theme.AppColors.onBackground,
            modifier = Modifier.padding(start = 8.dp)
        )
        com.example.gemini.ui.agents.AgentSystemPromptEditorCard()
    }
}

/**
 * Category 1 -> Capabilities & Plugins:
 * Core controls (memory across chats, Plan-First browser, Lightpanda) + Extensions
 * (Universal MCP Servers, Skills & Plugins, WebView Extensions / Custom Plugins).
 */
@Composable
fun CapabilitiesSubScreen(
    cardBg: Color,
    cardBorder: BorderStroke,
    onNavigate: (SettingsSection) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val installState by LightpandaManager.installState.collectAsState()
    val memoryOn by AgentMemory.enabled.collectAsState()
    val planFirstOn by JarvisPreferences.browserPlanFirst.state.collectAsState()

    LaunchedEffect(Unit) {
        LightpandaManager.refreshStatus(context)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            "Core Controls",
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
            color = com.example.gemini.theme.AppColors.onBackground,
            modifier = Modifier.padding(start = 8.dp)
        )
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = com.example.gemini.theme.AppColors.card,
            shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.5.dp,
            border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border)
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.searchableSetting(
                        SettingsSection.CAPABILITIES,
                        "Memory across chats",
                        hint = "Remember preferences, projects, and user details cleanly across conversations.",
                        keywords = "persistent memory context facts"
                    )
                ) {
                    CapabilityToggleRow(
                        icon = AuraIcons.Memory,
                        title = "Memory across chats",
                        subtitle = "Remember preferences, projects, and user details cleanly across conversations.",
                        checked = memoryOn,
                        onCheckedChange = { AgentMemory.setEnabled(it) }
                    )
                }
                HorizontalDivider(color = com.example.gemini.theme.AppColors.border, thickness = 0.6.dp)
                Box(
                    Modifier.searchableSetting(
                        SettingsSection.CAPABILITIES,
                        "Plan-First Browser Control",
                        hint = "Build a structured step-by-step browser plan and verify each step before acting.",
                        keywords = "browser automation web plan verify"
                    )
                ) {
                    CapabilityToggleRow(
                        icon = AuraIcons.Checkpoints,
                        title = "Plan-First Browser Control",
                        subtitle = "Build a structured step-by-step browser plan and verify each step before acting.",
                        checked = planFirstOn,
                        onCheckedChange = { JarvisPreferences.browserPlanFirst.set(it) }
                    )
                }
            }
        }

        // Lightpanda Optional Headless Browser Engine (on-demand download, zero APK bloat)
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = com.example.gemini.theme.AppColors.card,
            shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.5.dp,
            border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border),
            modifier = Modifier.searchableSetting(
                SettingsSection.CAPABILITIES,
                "Fast Headless Web Engine",
                keywords = "lightpanda browser headless search scrape mcp"
            )
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(AuraIcons.Globe, null, tint = AuraIcons.Ink, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Fast Headless Web Engine",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AuraIcons.Ink
                        )
                        val stText = when (val st = installState) {
                            is LightpandaManager.InstallState.Installed -> "Installed · Ready for MCP & scraping"
                            is LightpandaManager.InstallState.Installing -> st.status
                            is LightpandaManager.InstallState.Error -> "Error: ${st.message}"
                            LightpandaManager.InstallState.NotInstalled -> "Not installed · Optional on-demand download"
                        }
                        Text(stText, fontSize = 12.sp, color = AuraIcons.Muted)
                    }
                }
                Text(
                    "Optional headless web engine for fast search and DOM scraping via MCP.",
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = AuraIcons.Muted
                )
                when (val st = installState) {
                    is LightpandaManager.InstallState.Installing -> {
                        if (st.progressPct in 0..100) {
                            LinearProgressIndicator(
                                progress = { st.progressPct / 100f },
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                                color = AuraIcons.Ink
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                                color = AuraIcons.Ink
                            )
                        }
                    }
                    is LightpandaManager.InstallState.Installed -> {
                        OutlinedButton(
                            onClick = { scope.launch { LightpandaManager.uninstall(context) } },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Remove Binary", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    else -> {
                        Button(
                            onClick = { scope.launch { LightpandaManager.install(context) } },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AuraIcons.Ink,
                                contentColor = com.example.gemini.theme.AppColors.background
                            )
                        ) {
                            Icon(Icons.Outlined.Download, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Download & Enable (~28 MB)")
                        }
                    }
                }
            }
        }

        Text(
            "Extensions",
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
            color = com.example.gemini.theme.AppColors.onBackground,
            modifier = Modifier.padding(start = 8.dp)
        )
        SettingsRowGroup(
            items = listOf(
                SettingsRowItem(
                    AuraIcons.Tune,
                    AuraIcons.Ink,
                    "Skills & Plugins"
                ) { onNavigate(SettingsSection.SKILLS_PLUGINS) },
                SettingsRowItem(
                    AuraIcons.Plugin,
                    AuraIcons.Ink,
                    "WebView Extensions / Custom Plugins"
                ) { onNavigate(SettingsSection.WEBVIEW_EXTENSIONS) }
            ),
            cardBg = com.example.gemini.theme.AppColors.card
        )
    }
}

/**
 * Category 2 -> Notifications & Haptics:
 * Dedicated hub for completion vibration and chat notifications / alerts.
 */
@Composable
fun NotificationsSubScreen(
    cardBg: Color,
    cardBorder: BorderStroke
) {
    val vibrateOnDone by com.example.gemini.data.agent.ChatCompletionMonitor.vibrate.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = com.example.gemini.theme.AppColors.card,
            shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.5.dp,
            border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border),
            modifier = Modifier
                .fillMaxWidth()
                .searchableSetting(
                    SettingsSection.NOTIFICATIONS,
                    "Vibrate when a chat finishes",
                    hint = "One light buzz when a chat stops running.",
                    keywords = "vibrate haptics buzz alert done"
                )
        ) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(AuraIcons.Bell, null, tint = AuraIcons.Ink, modifier = Modifier.size(21.dp))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("Vibrate when a chat finishes", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = AuraIcons.Ink)
                    Text(
                        "One light buzz when a chat stops running (its dot in the chat list goes away).",
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = AuraIcons.Muted
                    )
                }
                Spacer(Modifier.width(10.dp))
                Switch(
                    checked = vibrateOnDone,
                    onCheckedChange = { com.example.gemini.data.agent.ChatCompletionMonitor.setVibrate(it) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = com.example.gemini.theme.AppColors.background,
                        checkedTrackColor = com.example.gemini.theme.AppColors.onBackground,
                        uncheckedThumbColor = if (com.example.gemini.theme.isAppInDarkTheme()) Color(0xFFD4D4D8) else Color.White,
                        uncheckedTrackColor = if (com.example.gemini.theme.isAppInDarkTheme()) Color(0xFF27272A) else Color(0xFFE4E4E7),
                        uncheckedBorderColor = Color.Transparent
                    )
                )
            }
        }
        com.example.gemini.ui.attention.ChatAlertsSettings()
    }
}

@Composable
private fun CapabilityToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = AuraIcons.Ink, modifier = Modifier.size(21.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.Medium, color = AuraIcons.Ink)
            Text(subtitle, fontSize = 12.sp, lineHeight = 16.sp, color = AuraIcons.Muted)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = com.example.gemini.theme.AppColors.background,
                checkedTrackColor = com.example.gemini.theme.AppColors.onBackground,
                uncheckedThumbColor = if (com.example.gemini.theme.isAppInDarkTheme()) Color(0xFFD4D4D8) else Color.White,
                uncheckedTrackColor = if (com.example.gemini.theme.isAppInDarkTheme()) Color(0xFF27272A) else Color(0xFFE4E4E7),
                uncheckedBorderColor = Color.Transparent
            )
        )
    }
}

/**
 * Category 4 -> Connectors & Permissions:
 * GitHub, Location & Calendar connectors + centralized System Authorizations.
 */
@Composable
fun ConnectorsSubScreen(
    cardBg: Color,
    cardBorder: BorderStroke,
    onNavigate: (SettingsSection) -> Unit
) {
    val context = LocalContext.current
    val locOn by JarvisPreferences.locationConnectorEnabled.state.collectAsState()
    val calOn by JarvisPreferences.calendarConnectorEnabled.state.collectAsState()
    var hasLocPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        )
    }
    var hasCalPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
        )
    }
    val locLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasLocPerm = granted
        if (granted) JarvisPreferences.locationConnectorEnabled.set(true)
    }
    val calLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        hasCalPerm = res.values.any { it }
        if (hasCalPerm) JarvisPreferences.calendarConnectorEnabled.set(true)
    }

    val isTermux = com.example.gemini.data.local.LocalEnvironmentManager.isTermuxPackage(context)
    val ghState by com.example.gemini.data.github.GitHubManager.state.collectAsState()
    LaunchedEffect(isTermux) {
        if (isTermux) {
            com.example.gemini.data.github.GitHubManager.init(context)
            com.example.gemini.data.github.GitHubManager.refreshIfStale()
        }
    }
    val ghVal = when {
        ghState.signedIn -> ghState.account?.login ?: "Signed in"
        ghState.ghInstalled == false -> "Not installed"
        ghState.ghInstalled == true -> "Signed out"
        else -> null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (isTermux) {
            Text("Integrations", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = com.example.gemini.theme.AppColors.onBackground, modifier = Modifier.padding(start = 8.dp))
            SettingsRowGroup(
                items = listOf(
                    SettingsRowItem(
                        Icons.Outlined.AccountTree,
                        AuraIcons.Ink,
                        "GitHub",
                        ghVal,
                        AuraIcons.Muted,
                        iconRes = R.drawable.ic_github_mark
                    ) { onNavigate(SettingsSection.GITHUB) }
                ),
                cardBg = com.example.gemini.theme.AppColors.card
            )
        }

        Text("Personal Context", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = com.example.gemini.theme.AppColors.onBackground, modifier = Modifier.padding(start = 8.dp))
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = com.example.gemini.theme.AppColors.card,
            shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.5.dp,
            border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border)
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.searchableSetting(
                        SettingsSection.CONNECTORS,
                        "Location Connector",
                        keywords = "gps location permission connector"
                    )
                ) {
                    CapabilityToggleRow(
                        icon = AuraIcons.Location,
                        title = "Location Connector",
                        subtitle = if (hasLocPerm) "Permission granted · Available to assistant" else "Tap to grant Android location permission",
                        checked = locOn && hasLocPerm,
                        onCheckedChange = { want ->
                            if (want && !hasLocPerm) locLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                            else JarvisPreferences.locationConnectorEnabled.set(want)
                        }
                    )
                }
                HorizontalDivider(color = com.example.gemini.theme.AppColors.border, thickness = 0.6.dp)
                Box(
                    Modifier.searchableSetting(
                        SettingsSection.CONNECTORS,
                        "Calendar Connector",
                        keywords = "calendar events schedule permission connector"
                    )
                ) {
                    CapabilityToggleRow(
                        icon = AuraIcons.Calendar,
                        title = "Calendar Connector",
                        subtitle = if (hasCalPerm) "Permission granted · Read/create events" else "Tap to grant Android calendar permission",
                        checked = calOn && hasCalPerm,
                        onCheckedChange = { want ->
                            if (want && !hasCalPerm) {
                                calLauncher.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
                            } else {
                                JarvisPreferences.calendarConnectorEnabled.set(want)
                            }
                        }
                    )
                }
            }
        }

        Text("Permissions", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = com.example.gemini.theme.AppColors.onBackground, modifier = Modifier.padding(start = 8.dp))
        SettingsRowGroup(
            items = listOf(
                SettingsRowItem(
                    AuraIcons.ShieldLock,
                    AuraIcons.Ink,
                    "System Authorizations"
                ) { onNavigate(SettingsSection.JARVIS_PERMISSIONS) }
            ),
            cardBg = com.example.gemini.theme.AppColors.card
        )
    }
}

/**
 * Category 4 -> Device Tools:
 * Clean 2-group layout separated out of Connectors.
 */
@Composable
fun DeviceToolsSubScreen(
    cardBg: Color,
    onNavigate: (SettingsSection) -> Unit
) {
    val context = LocalContext.current
    val isTermux = com.example.gemini.data.local.LocalEnvironmentManager.isTermuxPackage(context)
    var automationAllowed by remember { mutableStateOf(com.example.gemini.data.automation.AndroidAutomation.isServiceRunning()) }
    LaunchedEffect(Unit) {
        com.example.gemini.data.adb.AdbConnectManager.init(context)
        com.example.gemini.data.adb.DeviceAccess.init(context)
        com.example.gemini.data.adb.AdbConnectManager.refresh()
        com.example.gemini.data.adb.ShizukuShell.refresh()
        if (isTermux) {
            com.example.gemini.data.rea.ReaManager.init(context)
            com.example.gemini.data.rea.ReaManager.refresh()
            com.example.gemini.data.androiddev.AndroidDevManager.init(context)
            com.example.gemini.data.androiddev.AndroidDevManager.refresh()
        }
        while (true) {
            automationAllowed = com.example.gemini.data.automation.AndroidAutomation.isServiceRunning()
            delay(1000)
        }
    }
    val adb by com.example.gemini.data.adb.AdbConnectManager.state.collectAsState()
    val accessMode by com.example.gemini.data.adb.DeviceAccess.mode.collectAsState()
    val shizuku by com.example.gemini.data.adb.ShizukuShell.status.collectAsState()
    val root by com.example.gemini.data.adb.RootShell.state.collectAsState()
    val rea by com.example.gemini.data.rea.ReaManager.state.collectAsState()
    val dev by com.example.gemini.data.androiddev.AndroidDevManager.state.collectAsState()

    val adbVal = when (accessMode) {
        com.example.gemini.data.adb.DeviceAccess.Mode.ADB -> when {
            adb.connectedDevice != null -> "Connected"
            adb.adbInstalled == false -> "Not installed"
            else -> null
        }
        com.example.gemini.data.adb.DeviceAccess.Mode.SHIZUKU -> if (shizuku.ready) "Shizuku" else "Not ready"
        com.example.gemini.data.adb.DeviceAccess.Mode.ROOT ->
            if (root.check == com.example.gemini.data.adb.RootShell.Check.GRANTED) "Root" else "Not granted"
    }
    val reaVal = when {
        rea.busy -> "Installing…"
        rea.usable && rea.requiredDone -> rea.reaVersion?.let { "v$it" } ?: "Ready"
        rea.installed.isNotEmpty() -> "Partly set up"
        else -> null
    }
    val devVal = when {
        dev.busy -> "Working…"
        dev.anyReady -> "Ready"
        dev.installed.isNotEmpty() -> "Partly set up"
        else -> null
    }

    SettingsCategorizedList(
        cardBg = com.example.gemini.theme.AppColors.card,
        categories = listOfNotNull(
            SettingsCategoryGroup(
                title = "Use this phone",
                items = listOf(
                    SettingsRowItem(
                        AuraIcons.DeviceTools,
                        AuraIcons.Ink,
                        "ADB Wireless Connect",
                        adbVal,
                        if (adbVal == "Connected" || adbVal == "Shizuku" || adbVal == "Root") QuotaGreen else null
                    ) { onNavigate(SettingsSection.ADB_CONNECT) },
                    SettingsRowItem(
                        AuraIcons.TouchTap,
                        AuraIcons.Ink,
                        "Android & Device Automation",
                        if (automationAllowed) "Allowed" else "Off",
                        if (automationAllowed) QuotaGreen else null
                    ) { onNavigate(SettingsSection.ANDROID_AUTOMATION) }
                )
            ),
            if (isTermux) SettingsCategoryGroup(
                title = "Development",
                items = listOf(
                    SettingsRowItem(
                        AuraIcons.Bug,
                        AuraIcons.Ink,
                        "REA · Reverse Engineering",
                        reaVal,
                        if (rea.usable && rea.requiredDone) QuotaGreen else null
                    ) { onNavigate(SettingsSection.REA) },
                    SettingsRowItem(
                        Icons.Outlined.Android,
                        AuraIcons.Ink,
                        "Android App Builder",
                        devVal,
                        if (dev.anyReady) QuotaGreen else null
                    ) { onNavigate(SettingsSection.ANDROID_DEV) }
                )
            ) else null
        )
    )
}

/**
 * Category 4 -> Servers & Workspace:
 * Local Hub & Bridge URLs, Connect to PC pairing, and Project Checkpoints.
 */
@Composable
fun ServersAndWorkspaceSubScreen(
    cardBg: Color,
    isServerOnline: Boolean,
    isBridgeOnline: Boolean,
    onNavigate: (SettingsSection) -> Unit
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        com.example.gemini.data.pc.PcConnect.init(context)
        com.example.gemini.data.checkpoint.ProjectCheckpoints.refreshSettings()
    }
    val pcEnabled by com.example.gemini.data.pc.PcConnect.enabled.collectAsState()
    val pcList by com.example.gemini.data.pc.PcConnect.pcs.collectAsState()
    val pcActiveId by com.example.gemini.data.pc.PcConnect.activeId.collectAsState()
    val pcInUse = pcList.firstOrNull { it.id == pcActiveId }?.takeIf { pcEnabled }
    val checkpointSettings by com.example.gemini.data.checkpoint.ProjectCheckpoints.settings.collectAsState()

    val (serverValue, serverColor) = when {
        isServerOnline && isBridgeOnline -> "Online" to AuraIcons.Ink
        isServerOnline || isBridgeOnline -> "Partial" to com.example.gemini.theme.AppColors.warning
        else -> "Offline" to com.example.gemini.theme.AppColors.danger
    }
    val cpVal = when (checkpointSettings?.mode) {
        com.example.gemini.data.checkpoint.CheckpointSettings.MODE_SELECTED -> "Chosen projects"
        com.example.gemini.data.checkpoint.CheckpointSettings.MODE_ALL -> "All projects"
        null -> null
        else -> "Off"
    }

    SettingsRowList(
        cardBg = com.example.gemini.theme.AppColors.card,
        groups = listOf(
            listOf(
                SettingsRowItem(
                    AuraIcons.Servers,
                    AuraIcons.Ink,
                    "Servers & Connectivity",
                    serverValue,
                    serverColor
                ) { onNavigate(SettingsSection.SERVERS) },
                SettingsRowItem(
                    AuraIcons.ConnectPc,
                    AuraIcons.Ink,
                    "Connect to PC",
                    when {
                        !pcEnabled -> "Off"
                        pcInUse != null -> pcInUse.name
                        else -> "On"
                    },
                    if (pcInUse != null) QuotaGreen else null
                ) { onNavigate(SettingsSection.CONNECT_PC) },
                SettingsRowItem(
                    AuraIcons.Checkpoints,
                    AuraIcons.Ink,
                    "Project Checkpoints",
                    cpVal,
                    if (checkpointSettings?.isOn == true) QuotaGreen else null
                ) { onNavigate(SettingsSection.PROJECT_CHECKPOINTS) }
            )
        )
    )
}

/** Legacy route alias preserved for deep links. */
@Composable
fun VoiceAndDictationSubScreen(
    cardBg: Color,
    cardBorder: BorderStroke,
    onOpenFullVoiceSettings: () -> Unit
) {
    com.example.gemini.ui.jarvis.JarvisSettingsScreen(
        cardBg = cardBg,
        cardBorder = cardBorder,
        onOpen = { onOpenFullVoiceSettings() }
    )
}

@Composable
fun PrivacySubScreen(cardBg: Color, cardBorder: BorderStroke) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(shape = RoundedCornerShape(20.dp), color = com.example.gemini.theme.AppColors.card, border = BorderStroke(0.9.dp, com.example.gemini.theme.AppColors.border)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Outlined.Lock, null, tint = AuraIcons.Ink, modifier = Modifier.size(22.dp))
                    Text("Local-First Privacy", fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold, color = AuraIcons.Ink)
                }
                Text(
                    "Chats, memory, workspaces, and keys stay on your device unless sent to your chosen model.",
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = AuraIcons.Muted
                )
                HorizontalDivider(color = com.example.gemini.theme.AppColors.border, thickness = 0.6.dp)
                Text(
                    "• Analytics & crash telemetry: Off\n• Live screen frames: Active voice sessions only\n• Automation: On-device Accessibility only",
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = AuraIcons.Muted
                )
            }
        }
    }
}
