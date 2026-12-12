package com.example.gemini.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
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
import com.example.gemini.data.jarvis.JarvisPreferences
import com.example.gemini.data.jarvis.JarvisVoice
import com.example.gemini.data.jarvis.ShakeWakeDetector
import com.example.gemini.data.memory.AgentMemory
import com.example.gemini.data.voice.AgyVoicePreferences
import com.example.gemini.ui.browser.mcp.LightpandaManager
import com.example.gemini.ui.components.bouncyVerticalScroll
import com.example.gemini.ui.settings.search.searchableSetting
import kotlinx.coroutines.launch

/**
 * Settings -> Account -> Capabilities:
 * Manages persistent memory, Lightpanda headless fast browser binary, Plan-First browser mode,
 * and execution capabilities.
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
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = cardBg,
            border = cardBorder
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
                        icon = Icons.Outlined.Psychology,
                        title = "Memory across chats",
                        subtitle = "Remember preferences, projects, and user details cleanly across conversations.",
                        checked = memoryOn,
                        onCheckedChange = { AgentMemory.setEnabled(it) }
                    )
                }
                HorizontalDivider(color = Color(0xFFE6E5E1), thickness = 0.6.dp)
                Box(
                    Modifier.searchableSetting(
                        SettingsSection.CAPABILITIES,
                        "Plan-First Browser Control",
                        hint = "Build a structured step-by-step browser plan and verify each step before acting.",
                        keywords = "browser automation web plan verify"
                    )
                ) {
                    CapabilityToggleRow(
                        icon = Icons.Outlined.Route,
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
            shape = RoundedCornerShape(18.dp),
            color = cardBg,
            border = cardBorder,
            modifier = Modifier.searchableSetting(
                SettingsSection.CAPABILITIES,
                "Fast Headless Web Engine",
                keywords = "lightpanda browser headless search scrape mcp"
            )
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFFF3F3F1)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Outlined.TravelExplore, null, tint = Color(0xFF171717), modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Fast Headless Web Engine",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF171717)
                        )
                        val stText = when (val st = installState) {
                            is LightpandaManager.InstallState.Installed -> "Installed · Ready for MCP & scraping"
                            is LightpandaManager.InstallState.Installing -> st.status
                            is LightpandaManager.InstallState.Error -> "Error: ${st.message}"
                            LightpandaManager.InstallState.NotInstalled -> "Not installed · Optional on-demand download"
                        }
                        Text(stText, fontSize = 12.sp, color = Color(0xFF737373))
                    }
                }
                Text(
                    "Adds ultra-fast headless web reading, DOM extraction, zero-API-key web search, and multi-page research scripts via MCP without disturbing your visible browser.",
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = Color(0xFF525252)
                )
                when (val st = installState) {
                    is LightpandaManager.InstallState.Installing -> {
                        if (st.progressPct in 0..100) {
                            LinearProgressIndicator(
                                progress = { st.progressPct / 100f },
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                                color = Color(0xFF171717)
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                                color = Color(0xFF171717)
                            )
                        }
                    }
                    is LightpandaManager.InstallState.Installed -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { scope.launch { LightpandaManager.uninstall(context) } },
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("Remove Binary", color = Color(0xFFDC2626))
                            }
                        }
                    }
                    else -> {
                        Button(
                            onClick = { scope.launch { LightpandaManager.install(context) } },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF171717))
                        ) {
                            Icon(Icons.Outlined.Download, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Download & Enable (~28 MB)")
                        }
                    }
                }
            }
        }

        // Universal MCP, Skills & Plugins shared across agents
        Text(
            "Universal MCP, Skills & Plugins",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color(0xFF737373),
            modifier = Modifier.padding(start = 6.dp)
        )
        SettingsRowGroup(
            items = listOf(
                SettingsRowItem(
                    Icons.Outlined.Hub,
                    com.example.gemini.theme.AppColors.info,
                    "Universal MCP Servers",
                    "Browser, Notes, Device & custom MCP tools"
                ) { onNavigate(SettingsSection.MCP) },
                SettingsRowItem(
                    Icons.Outlined.AutoAwesome,
                    com.example.gemini.theme.AppColors.accentAlt,
                    "Skills & Plugins",
                    "Shared agent skills, workflows & marketplace plugins"
                ) { onNavigate(SettingsSection.SKILLS_PLUGINS) },
                SettingsRowItem(
                    Icons.Outlined.Extension,
                    com.example.gemini.theme.AppColors.accentTeal,
                    "Custom Plugins (Extensions)",
                    "Install JS & WebView tool plugins"
                ) { onNavigate(SettingsSection.WEBVIEW_EXTENSIONS) }
            ),
            cardBg = cardBg
        )

        // Direct per-tier capability shortcuts
        Text(
            "Agent Capabilities",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color(0xFF737373),
            modifier = Modifier.padding(start = 6.dp)
        )
        SettingsRowGroup(
            items = listOf(
                SettingsRowItem(
                    Icons.Outlined.RocketLaunch,
                    com.example.gemini.theme.AppColors.accentIndigo,
                    "Expert",
                    "Tools, skills, plugins & command permissions"
                ) { onNavigate(SettingsSection.ANTIGRAVITY) },
                SettingsRowItem(
                    Icons.Outlined.Psychology,
                    com.example.gemini.theme.AppColors.accentTeal,
                    "Intelligent",
                    "Account, MCP servers, skills & sandbox policy"
                ) { onNavigate(SettingsSection.CODEX) },
                SettingsRowItem(
                    Icons.Outlined.Code,
                    com.example.gemini.theme.AppColors.accentAlt,
                    "Aura Free",
                    "Free models, providers & MCP tools"
                ) { onNavigate(SettingsSection.OPENCODE) },
                SettingsRowItem(
                    Icons.Outlined.Key,
                    com.example.gemini.theme.AppColors.accentPink,
                    "API key",
                    "Manage direct provider keys & custom endpoints"
                ) { onNavigate(SettingsSection.API_KEY) }
            ),
            cardBg = cardBg
        )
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
        Icon(icon, null, tint = Color(0xFF171717), modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF171717))
            Text(subtitle, fontSize = 12.sp, lineHeight = 16.sp, color = Color(0xFF737373))
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * Settings -> App -> Connectors:
 * Unified hub for Browser MCP, Fast Headless Engine, GitHub, REA Reverse Engineering,
 * Android Automation, Android Dev, Location & Calendar connectors.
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
    val c = com.example.gemini.theme.AppColors
    val connectorRows = listOfNotNull(
        SettingsRowItem(Icons.Outlined.Hub, c.info, "MCP Servers", "Browser, Notes, Tools & custom") { onNavigate(SettingsSection.MCP) },
        SettingsRowItem(Icons.Outlined.AutoAwesome, c.accentAlt, "Skills & Plugins") { onNavigate(SettingsSection.SKILLS_PLUGINS) },
        SettingsRowItem(Icons.Outlined.PhoneAndroid, c.accentTeal, "Device Automation", "Tap, read & control apps") { onNavigate(SettingsSection.ANDROID_AUTOMATION) },
        if (isTermux) SettingsRowItem(Icons.Outlined.Code, c.accentIndigo, "GitHub", "Repos & git credentials") { onNavigate(SettingsSection.GITHUB) } else null,
        if (isTermux) SettingsRowItem(Icons.Outlined.BugReport, c.accentPink, "REA · Reverse Engineering", "APK, Flutter & native inspection") { onNavigate(SettingsSection.REA) } else null,
        if (isTermux) SettingsRowItem(Icons.Outlined.DeveloperMode, c.accentAlt, "Android App Builder", "Kotlin, Flutter & React Native") { onNavigate(SettingsSection.ANDROID_DEV) } else null,
        SettingsRowItem(Icons.Outlined.PhonelinkSetup, c.accentTeal, "ADB Wireless Connect") { onNavigate(SettingsSection.ADB_CONNECT) }
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Apps & Tools", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF737373), modifier = Modifier.padding(start = 6.dp))
        SettingsRowGroup(connectorRows, cardBg)

        OutlinedButton(
            onClick = { onNavigate(SettingsSection.MCP) },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Outlined.Add, null, modifier = Modifier.size(16.dp), tint = Color(0xFF171717))
            Spacer(Modifier.width(8.dp))
            Text("Add custom connector (MCP URL)", color = Color(0xFF171717), fontWeight = FontWeight.SemiBold)
        }

        Text("Personal Context", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF737373), modifier = Modifier.padding(start = 6.dp))
        Surface(shape = RoundedCornerShape(18.dp), color = cardBg, border = cardBorder) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.searchableSetting(
                        SettingsSection.CONNECTORS,
                        "Location Connector",
                        keywords = "gps location permission connector"
                    )
                ) {
                    CapabilityToggleRow(
                        icon = Icons.Outlined.LocationOn,
                        title = "Location Connector",
                        subtitle = if (hasLocPerm) "Permission granted · Available to assistant" else "Tap to grant Android location permission",
                        checked = locOn && hasLocPerm,
                        onCheckedChange = { want ->
                            if (want && !hasLocPerm) locLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                            else JarvisPreferences.locationConnectorEnabled.set(want)
                        }
                    )
                }
                HorizontalDivider(color = Color(0xFFE6E5E1), thickness = 0.6.dp)
                Box(
                    Modifier.searchableSetting(
                        SettingsSection.CONNECTORS,
                        "Calendar Connector",
                        keywords = "calendar events schedule permission connector"
                    )
                ) {
                    CapabilityToggleRow(
                        icon = Icons.Outlined.CalendarMonth,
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
    }
}

/**
 * Settings -> App -> Speech & Dictation:
 * Concise voice output picker with Play sample buttons, speed/pitch, spoken language,
 * and Background Firm-Shake Wake toggle.
 */
@Composable
fun VoiceAndDictationSubScreen(
    cardBg: Color,
    cardBorder: BorderStroke,
    onOpenFullVoiceSettings: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val liveVoice by JarvisPreferences.liveVoice.state.collectAsState()
    val ttsRate by JarvisPreferences.ttsRate.state.collectAsState()
    val shakeToWake by JarvisPreferences.shakeToWake.state.collectAsState()
    val lang by AgyVoicePreferences.language.collectAsState()

    val voices = listOf(
        "Charon" to "Deep, clear grounded male",
        "Orus" to "Steady, articulate baritone",
        "Fenrir" to "Warm, natural conversational",
        "Puck" to "Crisp, upbeat clarity",
        "Aoede" to "Warm, smooth balanced"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Surface(shape = RoundedCornerShape(18.dp), color = cardBg, border = cardBorder) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Voice Preview", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF171717))
                voices.forEach { (voiceName, desc) ->
                    val selected = liveVoice.equals(voiceName, ignoreCase = true)
                    Surface(
                        onClick = {
                            JarvisPreferences.liveVoice.set(voiceName)
                            JarvisPreferences.ttsVoice.set(voiceName)
                        },
                        shape = RoundedCornerShape(14.dp),
                        color = if (selected) Color(0xFFF3F3F1) else Color.White,
                        border = BorderStroke(1.dp, if (selected) Color(0xFF171717) else Color(0xFFE6E5E1))
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = {
                                    JarvisPreferences.liveVoice.set(voiceName)
                                    JarvisPreferences.ttsVoice.set(voiceName)
                                }
                            )
                            Column(Modifier.weight(1f)) {
                                Text(voiceName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF171717))
                                Text(desc, fontSize = 11.5.sp, color = Color(0xFF737373))
                            }
                            IconButton(onClick = {
                                JarvisPreferences.liveVoice.set(voiceName)
                                JarvisPreferences.ttsVoice.set(voiceName)
                                scope.launch {
                                    JarvisVoice.speak("Hello, I'm $voiceName on Aura AI. Ready when you are.", wait = false)
                                }
                            }) {
                                Icon(Icons.Outlined.PlayCircle, "Play voice preview", tint = Color(0xFF171717))
                            }
                        }
                    }
                }
            }
        }

        Surface(shape = RoundedCornerShape(18.dp), color = cardBg, border = cardBorder) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.searchableSetting(
                        SettingsSection.VOICE_DICTATION,
                        "Shake to Wake Aura Voice",
                        hint = "Two deliberate shakes wake Aura Voice anytime, even in background.",
                        keywords = "shake wake voice gesture"
                    )
                ) {
                    CapabilityToggleRow(
                        icon = Icons.Outlined.Vibration,
                        title = "Shake to Wake Aura Voice",
                        subtitle = "Two deliberate shakes wake Aura Voice anytime, even in background.",
                        checked = shakeToWake,
                        onCheckedChange = { on ->
                            JarvisPreferences.shakeToWake.set(on)
                            ShakeWakeDetector.sync(context)
                            if (on) {
                                runCatching { com.example.gemini.data.jarvis.JarvisService.start(context) }
                            }
                        }
                    )
                }
                HorizontalDivider(color = Color(0xFFE6E5E1), thickness = 0.6.dp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Speech Speed (${String.format("%.1f", ttsRate)}x)",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF171717),
                        modifier = Modifier.searchableSetting(
                            SettingsSection.VOICE_DICTATION,
                            "Speech Speed",
                            keywords = "tts rate voice speed",
                            jarvis = "jarvis_voice_speed"
                        )
                    )
                }
                Slider(
                    value = ttsRate,
                    onValueChange = { JarvisPreferences.ttsRate.set((Math.round(it * 10) / 10f)) },
                    valueRange = 0.7f..1.6f
                )
                HorizontalDivider(color = Color(0xFFE6E5E1), thickness = 0.6.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .searchableSetting(
                            SettingsSection.VOICE_DICTATION,
                            "Advanced Voice & Live Settings",
                            keywords = "jarvis gemini live voice language"
                        )
                        .clickable { onOpenFullVoiceSettings() }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.Tune, null, tint = Color(0xFF171717), modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Advanced Voice & Live Settings", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF171717))
                        Text("Spoken language: ${lang.ifBlank { "Auto" }}", fontSize = 11.5.sp, color = Color(0xFF737373))
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Color(0xFF737373))
                }
            }
        }
    }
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
        Surface(shape = RoundedCornerShape(18.dp), color = cardBg, border = cardBorder) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Local-First Privacy", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF171717))
                Text(
                    "Your chats, custom plugins, persistent memory, workspaces, and API keys stay directly on your device unless you explicitly send a prompt to your chosen AI model.",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = Color(0xFF525252)
                )
                HorizontalDivider(color = Color(0xFFE6E5E1), thickness = 0.6.dp)
                Text(
                    "• Third-party analytics & Crashlytics telemetry: Disabled\n• Screen frames during speech start: Sent only during active Live Voice sessions\n• Device Automation: Strict on-device Accessibility under your control",
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = Color(0xFF525252)
                )
            }
        }
    }
}
