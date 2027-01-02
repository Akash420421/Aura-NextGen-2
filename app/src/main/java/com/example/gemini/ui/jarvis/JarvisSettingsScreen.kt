package com.example.gemini.ui.jarvis

import com.example.gemini.ui.components.bouncyVerticalScroll
import android.Manifest
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.gemini.data.automation.WhatsAppAutoReplyHelper
import com.example.gemini.data.automation.WhatsAppAutoReplyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.example.gemini.ui.components.label
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.claude.ClaudeMcpAddRequest
import com.example.gemini.data.jarvis.JarvisController
import com.example.gemini.data.jarvis.JarvisPreferences
import com.example.gemini.data.jarvis.JarvisService
import com.example.gemini.data.jarvis.JarvisSkill
import com.example.gemini.data.jarvis.JarvisVoice
import com.example.gemini.data.jarvis.ShakeWakeDetector
import com.example.gemini.data.remote.AndroidLocalBridgeServer
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.McpServerSpec
import com.example.gemini.ui.icons.AuraIcons
import com.example.gemini.ui.settings.SettingsSection
import com.example.gemini.ui.settings.search.searchableSetting
import kotlinx.coroutines.launch

private val JarvisCyan = Color(0xFF111111)

/** The sections of Settings → Jarvis: each opens on its own page (Settings → Jarvis → section). */
enum class JarvisSettingsPage { AGENT, PERSONALITY, SETUP, WAKE, LISTEN, VOICE, TASKS, APPROVALS, SCREEN, CHAT, LIVE_API, MEMORY, AUTHORIZATIONS, CONTACTS, WHATSAPP_AUTO_REPLY }

/**
 * Settings → Jarvis: one row per section ([JarvisSettingsPage]); a section opens on its own
 * page ([JarvisSettingsSectionPage]), so this page stays light and opens at once.
 */
@Composable
fun JarvisSettingsScreen(cardBg: Color, cardBorder: BorderStroke, onOpen: (JarvisSettingsPage) -> Unit) {
    val context = LocalContext.current
    val P = JarvisPreferences
    val enabled by P.enabled.state.collectAsState()
    val voiceAssistant by P.voiceAssistant.state.collectAsState()
    val voiceMasterOn = enabled && voiceAssistant
    val shakeToWake by P.shakeToWake.state.collectAsState()
    val hotword by P.hotword.state.collectAsState()
    val wakePhrase by P.wakePhrase.state.collectAsState()
    val handsFree by P.handsFree.state.collectAsState()
    val headsetButton by P.headsetButton.state.collectAsState()
    val voskReady by com.example.gemini.data.live.VoskModelManager.isModelReady.collectAsState()
    val voskStatus by com.example.gemini.data.live.VoskModelManager.statusMessage.collectAsState()
    val voskListening by com.example.gemini.data.live.VoskWakeWordEngine.isListening.collectAsState()
    var hasMic by remember { mutableStateOf(JarvisController.hasMic()) }
    val wakeLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(wakeLifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasMic = JarvisController.hasMic()
            }
        }
        wakeLifecycleOwner.lifecycle.addObserver(obs)
        onDispose { wakeLifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val wakeMicLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasMic = granted
        if (granted) {
            if (!P.voiceAssistant.value) JarvisController.setVoiceAssistant(true)
            if (!P.enabled.value) JarvisController.setEnabled(true)
            P.hotword.set("phrase")
            P.voskWakeWordEnabled.set(true)
            JarvisController.setHandsFree(true)
        } else {
            Toast.makeText(context, "Microphone permission is required for wake word mode.", Toast.LENGTH_SHORT).show()
        }
    }
    val whiteBorder = BorderStroke(0.9.dp, Color(0xFFE8E8E6))
    fun row(page: JarvisSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, value: String? = null) =
        com.example.gemini.ui.settings.SettingsRowItem(icon, AuraIcons.Ink, title, value) { onOpen(page) }

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // Master Toggle Card (standalone monochrome icon — zero tinted backdrop)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = com.example.gemini.theme.AppColors.card,
            shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.5.dp,
            border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (voiceMasterOn) Icons.Outlined.Mic else Icons.Outlined.MicOff,
                        contentDescription = null,
                        tint = if (voiceMasterOn) AuraIcons.Ink else AuraIcons.Muted,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("Aura Voice", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = AuraIcons.Ink)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = when {
                            voiceMasterOn -> "On • Voice controls & hands-free ready"
                            enabled && !voiceAssistant -> "Chat only • Voice assistant turned off"
                            else -> "Off • Tap to turn on Aura Voice"
                        },
                        fontSize = 12.5.sp,
                        color = AuraIcons.Muted
                    )
                }
                Spacer(Modifier.width(10.dp))
                Switch(
                    checked = voiceMasterOn,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = com.example.gemini.theme.AppColors.background,
                        checkedTrackColor = com.example.gemini.theme.AppColors.onBackground,
                        uncheckedThumbColor = if (com.example.gemini.theme.isAppInDarkTheme()) Color(0xFFD4D4D8) else Color.White,
                        uncheckedTrackColor = if (com.example.gemini.theme.isAppInDarkTheme()) Color(0xFF27272A) else Color(0xFFE4E4E7),
                        uncheckedBorderColor = Color.Transparent
                    ),
                    onCheckedChange = { turnOn ->
                        if (turnOn) {
                            if (JarvisController.isAttached) {
                                JarvisController.setVoiceAssistant(true)
                                JarvisController.setEnabled(true)
                            } else {
                                P.voiceAssistant.set(true)
                                P.enabled.set(true)
                            }
                        } else {
                            if (JarvisController.isAttached) {
                                JarvisController.setHandsFree(false)
                                JarvisController.setEnabled(false)
                            } else {
                                P.handsFree.set(false)
                                P.enabled.set(false)
                            }
                        }
                    }
                )
            }
        }

        // Merged Speech & Dictation section
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Speech & Dictation",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = com.example.gemini.theme.AppColors.onBackground,
                modifier = Modifier.padding(start = 8.dp)
            )
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = com.example.gemini.theme.AppColors.card,
                shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.5.dp,
                border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .searchableSetting(
                                SettingsSection.JARVIS,
                                "Shake to Wake Aura Voice",
                                hint = "Two deliberate shakes wake Aura Voice anytime, even in background.",
                                keywords = "shake wake voice gesture speech dictation"
                            ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Outlined.Vibration, null, tint = AuraIcons.Ink, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Shake to Wake Aura Voice", fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold, color = AuraIcons.Ink)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Two deliberate shakes wake Aura Voice anytime, even in background.",
                                fontSize = 12.5.sp,
                                lineHeight = 17.sp,
                                color = AuraIcons.Muted
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Switch(
                            checked = shakeToWake,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = com.example.gemini.theme.AppColors.background,
                                checkedTrackColor = com.example.gemini.theme.AppColors.onBackground,
                                uncheckedThumbColor = if (com.example.gemini.theme.isAppInDarkTheme()) Color(0xFFD4D4D8) else Color.White,
                                uncheckedTrackColor = if (com.example.gemini.theme.isAppInDarkTheme()) Color(0xFF27272A) else Color(0xFFE4E4E7),
                                uncheckedBorderColor = Color.Transparent
                            ),
                            onCheckedChange = { on ->
                                P.shakeToWake.set(on)
                                ShakeWakeDetector.sync(context)
                                if (on) {
                                    runCatching { JarvisService.start(context) }
                                }
                            }
                        )
                    }
                    HorizontalDivider(color = com.example.gemini.theme.AppColors.border, thickness = 0.7.dp)
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.searchableSetting(
                            SettingsSection.JARVIS,
                            "Wake Word Trigger",
                            hint = "Hands-free custom wake phrase like Jago Jarvis to activate Aura Voice even when locked.",
                            keywords = "wake word phrase jago jarvis voice trigger hands-free"
                        )
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Outlined.Hearing, null, tint = AuraIcons.Ink, modifier = Modifier.size(22.dp))
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Wake Word Trigger",
                                    fontSize = 15.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AuraIcons.Ink
                                )
                                Text(
                                    when {
                                        handsFree && voskListening -> "Listening · Say “${wakePhrase.ifBlank { "Jago Jarvis" }}”"
                                        handsFree && !voskReady -> "Loading offline model · $voskStatus"
                                        handsFree -> "Hands-free active · Starting listener"
                                        else -> "Say a custom phrase to wake Aura hands-free"
                                    },
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    color = AuraIcons.Muted
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Switch(
                                checked = handsFree && hotword == "phrase",
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = com.example.gemini.theme.AppColors.background,
                                    checkedTrackColor = com.example.gemini.theme.AppColors.onBackground,
                                    uncheckedThumbColor = if (com.example.gemini.theme.isAppInDarkTheme()) Color(0xFFD4D4D8) else Color.White,
                                    uncheckedTrackColor = if (com.example.gemini.theme.isAppInDarkTheme()) Color(0xFF27272A) else Color(0xFFE4E4E7),
                                    uncheckedBorderColor = Color.Transparent
                                ),
                                onCheckedChange = { turnOn ->
                                    if (turnOn) {
                                        if (!JarvisController.hasMic()) {
                                            hasMic = false
                                            wakeMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                        } else {
                                            hasMic = true
                                            P.hotword.set("phrase")
                                            P.voskWakeWordEnabled.set(true)
                                            if (P.wakePhrase.value.isBlank()) P.wakePhrase.set("Jago Jarvis")
                                            if (!P.voiceAssistant.value) JarvisController.setVoiceAssistant(true)
                                            if (!P.enabled.value) JarvisController.setEnabled(true)
                                            JarvisController.setHandsFree(true)
                                            runCatching { JarvisService.start(context) }
                                        }
                                    } else {
                                        P.voskWakeWordEnabled.set(false)
                                        JarvisController.setHandsFree(false)
                                    }
                                }
                            )
                        }
                        JField("Custom wake phrase(s), comma separated", wakePhrase) {
                            P.wakePhrase.set(it.lowercase())
                        }
                        JSwitch(
                            "Headset button",
                            "One press talks (or sends), two presses stop.",
                            headsetButton
                        ) { P.headsetButton.set(it) }
                    }
                }
            }
        }

        // Voice Modules (System Authorizations centralized in Connectors & Permissions)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Voice Modules",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF1A1C1F),
                modifier = Modifier.padding(start = 8.dp)
            )
            com.example.gemini.ui.settings.SettingsRowGroup(
                listOf(
                    row(JarvisSettingsPage.LIVE_API, Icons.Outlined.Key, "Gemini Live API"),
                    row(JarvisSettingsPage.PERSONALITY, Icons.Outlined.Tune, "Personality & you"),
                    row(JarvisSettingsPage.MEMORY, Icons.Outlined.BookmarkBorder, "Memory, Rules & Content Studio"),
                    row(JarvisSettingsPage.CONTACTS, Icons.Outlined.Contacts, "Contacts & Quick Dial"),
                    row(JarvisSettingsPage.WHATSAPP_AUTO_REPLY, Icons.Outlined.MarkChatUnread, "WhatsApp Auto-Reply")
                ),
                Color.White
            )
        }
    }
}

/** One section of Settings → Jarvis on its own page (the page title is in the settings top bar). */
@Composable
fun JarvisSettingsSectionPage(page: JarvisSettingsPage, cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val P = JarvisPreferences
    val enabled by P.enabled.state.collectAsState()
    val agentName by P.agent.state.collectAsState()
    // null until the user picks the agent Jarvis talks to
    val agent: AgentKind? = AgentKind.fromStoredName(agentName)
    val agentTitle = when (agent) {
        AgentKind.CLAUDE -> "Claude Code"
        AgentKind.AGY -> "Antigravity"
        AgentKind.OPENCODE -> "OpenCode"
        AgentKind.CODEX -> "Codex"
        AgentKind.DSH -> "API IDE"
        AgentKind.ZCODE -> "Open Aura IDE"
        AgentKind.FREEBUFF -> "Freebuff"
        AgentKind.KILO -> "Kilo"
        AgentKind.GOOSE -> "Goose"
        AgentKind.API_KEY -> "API Key"
        null -> "the agent"
    }

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (page == JarvisSettingsPage.WHATSAPP_AUTO_REPLY) {
            WhatsAppAutoReplySettingsContent(cardBg = cardBg, cardBorder = cardBorder)
            Spacer(Modifier.height(24.dp))
            return@Column
        }
        if (!JarvisController.isAttached) {
            Text("Aura is starting…", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            return@Column
        }
        val vm = JarvisController.vm
        when (page) {
            JarvisSettingsPage.AGENT -> {
                JCard(cardBg, cardBorder, "") {
                    val enabledAgents by vm.enabledAgents.collectAsState()
                    JChips(
                        listOf(
                            AgentKind.CLAUDE.name to "Claude Code",
                            AgentKind.AGY.name to "Antigravity",
                            AgentKind.OPENCODE.name to "OpenCode",
                            AgentKind.CODEX.name to "Codex",
                            AgentKind.DSH.name to "API IDE",
                            AgentKind.ZCODE.name to "Open Aura IDE",
                            AgentKind.API_KEY.name to "API Key"
                        ),
                        agentName
                    ) { P.agent.set(it); P.modelId.set("") }
                    if (agent == null) {
                        Text("Pick the agent Aura talks to. Nothing is selected yet, so Aura can't answer.", fontSize = 12.5.sp, color = Color(0xFFF59E0B))
                    } else if (agent !in enabledAgents) {
                        Text("$agentTitle is turned off in Settings → Agents: turn it on, or pick another agent here.", fontSize = 12.5.sp, color = Color(0xFFF59E0B))
                    }
                    val models by (when (agent) {
                        AgentKind.CLAUDE -> vm.claudeBackend.availableModels
                        AgentKind.OPENCODE -> vm.openCodeBackend.availableModels
                        AgentKind.CODEX -> vm.codexBackend.availableModels
                        AgentKind.DSH -> vm.dshBackend.availableModels
                        AgentKind.ZCODE -> vm.zcodeBackend.availableModels
                        AgentKind.FREEBUFF, AgentKind.KILO, AgentKind.GOOSE -> vm.cliBackendOf(agent)!!.availableModels
                        AgentKind.API_KEY -> vm.directApiBackend.availableModels
                        else -> vm.agyBackend.enabledModels
                    }).collectAsState()
                    val modelId by P.modelId.state.collectAsState()
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        OutlinedButton(onClick = { menu = true }) {
                            val label = models.firstOrNull { it.id == modelId }?.let { it.displayName.ifBlank { it.id } } ?: "Default model"
                            Text("Model: $label")
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Default model") }, onClick = { P.modelId.set(""); menu = false })
                            models.forEach { m ->
                                DropdownMenuItem(text = { Text(m.displayName.ifBlank { m.id }) }, onClick = { P.modelId.set(m.id); menu = false })
                            }
                        }
                    }
                    JHint("Aura uses the selected agent when handling background tasks. A fast model feels best for voice; " +
                        "big jobs run as tasks in their own chats.")
                }
            }
            JarvisSettingsPage.PERSONALITY -> {
                JCard(cardBg, cardBorder, "") {
                    val persona by P.persona.state.collectAsState()
                    Text("Aura speaks as", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(listOf("" to "Not set", "female" to "Female", "male" to "Male", "neutral" to "Neutral"), persona) { chosen ->
                        P.persona.set(chosen)
                        P.permanentMaleVoice.set(false)
                        when (chosen) {
                            "male" -> {
                                val current = P.liveVoice.value
                                if (current.isBlank() || current in com.example.gemini.data.live.GeminiConstants.FEMALE_VOICES) {
                                    P.liveVoice.set(com.example.gemini.data.live.GeminiConstants.DEFAULT_VOICE)
                                    P.ttsVoice.set(com.example.gemini.data.live.GeminiConstants.DEFAULT_VOICE)
                                }
                            }
                            "female" -> {
                                val current = P.liveVoice.value
                                if (current.isBlank() || current !in com.example.gemini.data.live.GeminiConstants.FEMALE_VOICES) {
                                    P.liveVoice.set("Aoede")
                                    P.ttsVoice.set("Aoede")
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    val about by P.aboutUser.state.collectAsState()
                    OutlinedTextField(
                        value = about, onValueChange = { P.aboutUser.set(it.take(2000)) },
                        label = { Text("About you and extra instructions") },
                        placeholder = { Text("e.g. Call me Santosh. Reply in Hinglish. I mostly work on the Aura AI project.", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8
                    )
                    Spacer(Modifier.height(10.dp))
                    val customVoicePrompt by P.customVoicePrompt.state.collectAsState()
                    OutlinedTextField(
                        value = customVoicePrompt,
                        onValueChange = { P.customVoicePrompt.set(it.take(6000)) },
                        label = { Text("Voice Agent Custom System Prompt (optional)") },
                        placeholder = { Text("Paste custom Android operator & conversation rules here — condensed cleanly for live audio.", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 4,
                        maxLines = 10
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            P.customVoicePrompt.set(com.example.gemini.data.prompt.AuraVoicePromptProfile.USER_FULL_VOICE_SPEC_TEMPLATE)
                        }) { Text("Load Full Operator Spec", fontSize = 12.sp) }
                        if (customVoicePrompt.isNotBlank()) {
                            TextButton(onClick = { P.customVoicePrompt.set("") }) { Text("Reset Built-in", fontSize = 12.sp) }
                        }
                    }
                    JHint("Automatically merged into real-time Voice sessions along with IntentRegistry, learned app hints, and Risk-Policy safety gates.")
                }
            }
            JarvisSettingsPage.SETUP -> {
                if (!enabled) {
                    JHint("Turn on Jarvis first (Settings → Jarvis).")
                } else {
                    if (agent == null) {
                        JHint("Pick the agent Jarvis talks to first (Settings → Jarvis → Agent).")
                    } else JCard(cardBg, cardBorder, "Setup for Aura Voice") {
                        val deviceId = remember(context) {
                            runCatching { android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "" }.getOrDefault("")
                        }
                        val headers = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
                        val url = "http://127.0.0.1:${AndroidLocalBridgeServer.DEFAULT_PORT}/jarvis"
                        val name = AndroidLocalBridgeServer.JARVIS_MCP_NAME
                        val mcpProblem by JarvisController.mcpProblem.collectAsState()
                        if (mcpProblem) {
                            Text(
                                "Jarvis reported that its app tools are missing in $agentTitle. Add the Jarvis MCP server below (then start a fresh Jarvis chat).",
                                fontSize = 12.5.sp, color = Color(0xFFF59E0B)
                            )
                        }

                        // 1. the MCP server (API Key mode runs in-app without external MCP servers)
                        if (agent == AgentKind.API_KEY) {
                            JStep(
                                "1. Built-in tool bridge",
                                "API Key chats run directly against your LLM provider with built-in local tool routing.",
                                true,
                                "Ready"
                            ) {
                                Toast.makeText(context, "API Key mode uses built-in Aura tools automatically.", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            val claudeServers by vm.claudeConfig.mcpServers.collectAsState()
                            val agyServers by vm.mcpServers.collectAsState()
                            // OpenCode keeps the servers the app adds in the bridge's OpenCode config
                            var openCodeServers by remember { mutableStateOf<Set<String>>(emptySet()) }
                            val reloadOpenCodeMcp: () -> Unit = { scope.launch { vm.openCodeBackend.client.mcpServers().onSuccess { openCodeServers = it } } }
                            // Codex keeps them in its own config.toml
                            var codexServers by remember { mutableStateOf<Set<String>>(emptySet()) }
                            val reloadCodexMcp: () -> Unit = { scope.launch { vm.codexBackend.mcpServerNames().onSuccess { codexServers = it } } }
                            val dshConfig by vm.dshBackend.settings.config.collectAsState()
                            LaunchedEffect(agent) {
                                when (agent) {
                                    AgentKind.CLAUDE -> vm.claudeConfig.loadMcp(null)
                                    AgentKind.OPENCODE -> reloadOpenCodeMcp()
                                    AgentKind.CODEX -> reloadCodexMcp()
                                    AgentKind.DSH -> vm.dshBackend.settings.refresh()
                                    AgentKind.AGY -> vm.loadMcpServers()
                                    AgentKind.ZCODE, AgentKind.API_KEY,
                                    AgentKind.FREEBUFF, AgentKind.KILO, AgentKind.GOOSE -> Unit
                                }
                            }
                            val mcpState = when (agent) {
                                AgentKind.CLAUDE -> claudeServers.firstOrNull { it.name == name }?.status
                                AgentKind.AGY -> agyServers.firstOrNull { it.name == name }?.status
                                AgentKind.OPENCODE, AgentKind.CODEX, AgentKind.DSH, AgentKind.ZCODE, AgentKind.API_KEY,
                                AgentKind.FREEBUFF, AgentKind.KILO, AgentKind.GOOSE -> null
                            }
                            val mcpAdded = when (agent) {
                                AgentKind.CLAUDE -> claudeServers.any { it.name == name }
                                AgentKind.OPENCODE -> name in openCodeServers
                                AgentKind.CODEX -> name in codexServers
                                AgentKind.DSH -> dshConfig?.mcp?.any { it.name == name && !it.disabled } == true
                                AgentKind.ZCODE -> true
                                AgentKind.FREEBUFF, AgentKind.KILO, AgentKind.GOOSE -> true
                                AgentKind.AGY -> agyServers.any { it.name == name }
                                AgentKind.API_KEY -> true
                            }
                            JStep(
                                "1. Add the Jarvis MCP server",
                                if (mcpAdded) "Added" + (mcpState?.let { " · $it" } ?: "") else "Required: these are the tools Jarvis controls the app with.",
                                mcpAdded, if (mcpAdded) "Refresh" else "Add"
                            ) {
                                when (agent) {
                                    AgentKind.DSH -> {
                                        val cfg = dshConfig
                                        if (mcpAdded || cfg == null) vm.dshBackend.settings.refresh()
                                        else {
                                            val server = com.example.gemini.data.agent.dsh.DshMcpServer(name = name, transport = "streamable-http", url = url, headers = headers)
                                            vm.dshBackend.settings.saveMcp(cfg.mcp.filter { it.name != name } + server) { err ->
                                                Toast.makeText(context, err ?: "Added to Open Aura IDE", if (err == null) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                    AgentKind.CODEX -> {
                                        if (mcpAdded) reloadCodexMcp()
                                        else scope.launch {
                                            vm.codexBackend.addRemoteMcp(name, url, headers)
                                                .onSuccess { reloadCodexMcp(); Toast.makeText(context, "Added to Codex", Toast.LENGTH_SHORT).show() }
                                                .onFailure { Toast.makeText(context, it.message ?: "Could not add it", Toast.LENGTH_LONG).show() }
                                        }
                                    }
                                    AgentKind.OPENCODE -> {
                                        if (mcpAdded) reloadOpenCodeMcp()
                                        else scope.launch {
                                            vm.openCodeBackend.client.addRemoteMcp(name, url, headers)
                                                .onSuccess { reloadOpenCodeMcp(); Toast.makeText(context, "Added to OpenCode", Toast.LENGTH_SHORT).show() }
                                                .onFailure { Toast.makeText(context, it.message ?: "Could not add it", Toast.LENGTH_LONG).show() }
                                        }
                                    }
                                    AgentKind.CLAUDE -> {
                                        if (mcpAdded) vm.claudeConfig.loadMcp(null)
                                        else vm.claudeConfig.addMcp(ClaudeMcpAddRequest(name = name, transport = "http", url = url, headers = headers), null)
                                    }
                                    AgentKind.AGY -> {
                                        if (mcpAdded) vm.loadMcpServers()
                                        else vm.saveMcpServer(McpServerSpec(serverName = name, serverUrl = url, headers = headers))
                                    }
                                    AgentKind.ZCODE, AgentKind.API_KEY,
                                    AgentKind.FREEBUFF, AgentKind.KILO, AgentKind.GOOSE -> Unit
                                }
                            }
                        }

                        // 2. never ask about Jarvis' own tools (Claude)
                        if (agent == AgentKind.CLAUDE) {
                            val settings by vm.claudeConfig.settings.collectAsState()
                            LaunchedEffect(Unit) { vm.claudeConfig.loadSettings() }
                            val allowed = settings != null && vm.claudeConfig.rules("allow").contains("mcp__$name")
                            JStep(
                                "2. Let Jarvis' tools run without asking",
                                if (allowed) "Allowed" else "Otherwise every spoken answer would need an approval.",
                                allowed, "Allow"
                            ) { vm.claudeConfig.addRule("allow", "mcp__$name") }
                        }

                        // 3. the microphone
                        var hasMic by remember { mutableStateOf(JarvisController.hasMic()) }
                        val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasMic = it }
                        JStep(
                            "${if (agent == AgentKind.CLAUDE) "3" else "2"}. Allow the microphone",
                            if (hasMic) "Allowed" else "Needed to hear you.",
                            hasMic, "Allow"
                        ) { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }

                        // 4. the optional skill (for CLI agents with filesystem skill directories)
                        if (agent != AgentKind.API_KEY) {
                            var skillInstalled by remember(agent) { mutableStateOf<Boolean?>(null) }
                            LaunchedEffect(agent) { skillInstalled = runCatching { JarvisSkill.isInstalled(agent) }.getOrDefault(false) }
                            JStep(
                                "Optional: install the Jarvis skill",
                                when (skillInstalled) { true -> "Installed"; false -> "Not needed: the guide goes with the first message."; null -> "Checking…" },
                                skillInstalled == true, if (skillInstalled == true) "Reinstall" else "Install"
                            ) {
                                scope.launch {
                                    JarvisSkill.install(agent)
                                        .onSuccess { skillInstalled = true; Toast.makeText(context, "Installed $it", Toast.LENGTH_SHORT).show() }
                                        .onFailure { Toast.makeText(context, it.message ?: "Install failed", Toast.LENGTH_LONG).show() }
                                }
                            }
                        }
                        JHint("The first message of every Jarvis chat carries the whole guide and the list of its tools with their parameters, so the " +
                            "model acts at once instead of searching. If the Jarvis MCP server is missing, Jarvis says so and this card shows a warning.")
                    }
                }
            }
            JarvisSettingsPage.WAKE -> {
                JCard(cardBg, cardBorder, "") {
                    val hotword by P.hotword.state.collectAsState()
                    Text("Trigger", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(listOf("push" to "Button / tile / headset", "phrase" to "Wake phrase too"), hotword) { P.hotword.set(it) }
                    if (hotword == "phrase") {
                        val phrase by P.wakePhrase.state.collectAsState()
                        JField("Wake phrase(s), comma separated", phrase) { P.wakePhrase.set(it.lowercase()) }
                        val match by P.wakeMatch.state.collectAsState()
                        JChips(listOf("phrase" to "Whole phrase", "name" to "The name alone"), match) { P.wakeMatch.set(it) }
                        JHint("“Jago Jarvis, open my project” starts right away; the trailing question is kept.")
                    }
                    val voiceAssistant by P.voiceAssistant.state.collectAsState()
                    val hands by P.handsFree.state.collectAsState()
                    var hasMic by remember { mutableStateOf(JarvisController.hasMic()) }
                    val wakeLifecycleOwner = LocalLifecycleOwner.current
                    DisposableEffect(wakeLifecycleOwner) {
                        val obs = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) {
                                hasMic = JarvisController.hasMic()
                            }
                        }
                        wakeLifecycleOwner.lifecycle.addObserver(obs)
                        onDispose { wakeLifecycleOwner.lifecycle.removeObserver(obs) }
                    }
                    val wakeMicLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                        hasMic = granted
                        if (granted) {
                            if (!P.voiceAssistant.value) JarvisController.setVoiceAssistant(true)
                            if (!P.enabled.value) JarvisController.setEnabled(true)
                            JarvisController.setHandsFree(true)
                        } else {
                            Toast.makeText(context, "Microphone permission is required for hands-free mode.", Toast.LENGTH_SHORT).show()
                        }
                    }
                    JSwitch(
                        "Hands-free mode",
                        "Keeps Aura's microphone service running so the wake phrase and the headset button work with the screen off or another app open. " +
                            "A notification shows its state with Talk / Send / Stop.",
                        hands
                    ) { turnOn ->
                        if (turnOn) {
                            if (!JarvisController.hasMic()) {
                                hasMic = false
                                Toast.makeText(context, "Allow microphone access to enable hands-free mode.", Toast.LENGTH_SHORT).show()
                                wakeMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                hasMic = true
                                if (!P.voiceAssistant.value) JarvisController.setVoiceAssistant(true)
                                if (!P.enabled.value) JarvisController.setEnabled(true)
                                JarvisController.setHandsFree(true)
                            }
                        } else {
                            JarvisController.setHandsFree(false)
                        }
                    }
                    val handsStatusColor = when {
                        hands -> Color(0xFF22C55E)
                        !hasMic -> Color(0xFFF59E0B)
                        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    }
                    Text(
                        text = when {
                            hands -> "Status: Active • Microphone service running"
                            !hasMic -> "Status: Off • Microphone permission required"
                            !enabled || !voiceAssistant -> "Status: Off • Turning on will also enable Aura Voice"
                            else -> "Status: Off • Ready to enable"
                        },
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = handsStatusColor
                    )
                    val headset by P.headsetButton.state.collectAsState()
                    JSwitch("Headset button", "With hands-free on: one press talks (or sends), two presses stop. Works while no music app holds the button.", headset) { P.headsetButton.set(it) }
                    JHint("Quick Settings tile: pull down the notification shade, edit the tiles and add “Aura” to talk from anywhere with one tap.")
                }
            }
            JarvisSettingsPage.LISTEN -> {
                JCard(cardBg, cardBorder, "") {
                    JHint("You can always send with the Send button on the card, the headset button or the notification's Send.")
                    val auto by P.autoSend.state.collectAsState()
                    JSwitch(
                        "Send automatically when I pause",
                        "Off: nothing is sent while you take a break to think. Say a send phrase or tap Send when you're done.",
                        auto
                    ) { P.autoSend.set(it) }
                    if (auto) {
                        val mode by P.sendMode.state.collectAsState()
                        JChips(listOf("smart" to "Smart pause", "pause" to "Fixed pause"), if (mode == "pause") "pause" else "smart") { P.sendMode.set(it) }
                        JHint(if (mode == "pause") "Sent after a fixed pause. A bar on the card fills while it counts down; tap Wait to keep talking."
                        else "Jarvis waits longer when you sound unfinished (“…and”, “…the”) and less for short answers. Tap Wait to keep talking.")
                    }
                    val silence by P.silenceMs.state.collectAsState()
                    JSlider("Pause before sending", silence.toFloat(), 600f..4000f, "%.1f s".format(silence / 1000f)) { P.silenceMs.set(it.toInt()) }
                    val answers by P.answerSend.state.collectAsState()
                    Text("Answers to Jarvis' questions", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(listOf("same" to "Like everything else", "auto" to "Send on pause"), answers) { P.answerSend.set(it) }
                    JHint(if (answers == "auto") "When Jarvis just asked you something, your answer is sent after the pause above, even with auto send off."
                    else "Answers are sent exactly like everything else. The send mode is fixed when the microphone opens and never changes while you talk.")

                    // send phrases
                    val sendOn by P.sendPhrasesOn.state.collectAsState()
                    val sendRaw by P.sendPhrases.state.collectAsState()
                    val cancelOn by P.cancelPhrasesOn.state.collectAsState()
                    val cancelRaw by P.cancelPhrases.state.collectAsState()
                    val sendList = remember(sendRaw) { com.example.gemini.data.jarvis.JarvisPhrases.parse(sendRaw) }
                    val cancelList = remember(cancelRaw) { com.example.gemini.data.jarvis.JarvisPhrases.parse(cancelRaw) }
                    JSwitch("Send with a phrase", "End with one of these and it is sent at once (the phrase itself is not sent).", sendOn) { P.sendPhrasesOn.set(it) }
                    if (sendOn) {
                        FoldedPhrases("Send phrases", sendList.size) {
                            PhraseEditor(sendList, cancelList, "cancel", com.example.gemini.data.jarvis.JarvisPhrases.SUGGESTED_SEND) {
                                P.sendPhrases.set(com.example.gemini.data.jarvis.JarvisPhrases.format(it))
                            }
                        }
                    }
                    JSwitch("Cancel with a phrase", "End with one of these and nothing is sent.", cancelOn) { P.cancelPhrasesOn.set(it) }
                    if (cancelOn) {
                        FoldedPhrases("Cancel phrases", cancelList.size) {
                            PhraseEditor(cancelList, sendList, "send", com.example.gemini.data.jarvis.JarvisPhrases.SUGGESTED_CANCEL) {
                                P.cancelPhrases.set(com.example.gemini.data.jarvis.JarvisPhrases.format(it))
                            }
                        }
                    }
                    if (sendOn || cancelOn) {
                        JHint("A phrase only counts at the very end. “…and send it”, “…to send it”, “can you do it” and “don't send it” stay part of your " +
                            "message. Short or everyday phrases (“send”, “over”, “do it”) only count when you say them on their own after a short pause. " +
                            "When a phrase keeps firing by mistake, remove it or add a longer sentence instead (e.g. “jarvis send it now”).")
                    }
                    val listenAfter by P.listenAfter.state.collectAsState()
                    Text("After Aura speaks, listen for your reply", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(listOf("auto" to "When it expects an answer", "always" to "Always", "never" to "Never"), listenAfter) { P.listenAfter.set(it) }
                    JHint(when (listenAfter) {
                        "always" -> "The microphone opens after every answer while you are talking to Aura."
                        "never" -> "The microphone only opens when you tap or wake Aura (and when it asks you something it needs right away)."
                        else -> "Aura decides: after “Done, want me to run it?” the microphone opens; after “Saved the file.” it does not. Questions always open it."
                    })
                    if (listenAfter != "never") {
                        val follow by P.followUpSeconds.state.collectAsState()
                        JSlider("Wait for a reply", follow.toFloat(), 3f..20f, "$follow s") { P.followUpSeconds.set(it.toInt()) }
                        JHint("If you say nothing at all in this time, the microphone closes with a soft tone.")
                    }
                    val maxListen by P.maxListenSeconds.state.collectAsState()
                    JSlider("Longest single message", maxListen.toFloat(), 20f..240f, "$maxListen s") { P.maxListenSeconds.set(it.toInt()) }
                    val side by P.sideTalk.state.collectAsState()
                    Text("Talking to other people nearby", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(listOf("off" to "Off", "smart" to "Smart", "strict" to "Strict"), side) { P.sideTalk.set(it) }
                    JHint(when (side) {
                        "off" -> "Everything heard is for Aura."
                        "strict" -> "During follow-up listening Aura only reacts when you say its name (or answer its question)."
                        else -> "During follow-up listening Aura ignores what was clearly said to someone else, and filler like “um”."
                    })
                    val busyB by P.busyBehavior.state.collectAsState()
                    Text("Speaking while Aura is still working", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(listOf("queue" to "Wait for it", "interrupt" to "Always interrupt", "smart" to "My interrupt phrases"), busyB) { P.busyBehavior.set(it) }
                    if (busyB == "smart") JHint("Only a message that starts with one of your interrupt phrases (Voice shortcuts below) stops Aura's work; anything else waits.")
                    val earcons by P.earcons.state.collectAsState()
                    JSwitch("Tones when the microphone opens and closes", null, earcons) { P.earcons.set(it) }
                    val stt by P.sttEngine.state.collectAsState()
                    Text("Speech recognition", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(listOf("auto" to "Same as agent", "claude" to "Claude", "agy" to "Antigravity", "android" to "This device"), stt) { P.sttEngine.set(it) }
                    JHint("“This device” uses Android's recognizer and needs no sign-in. If the agent's dictation fails, Aura switches to the device for the rest of the session.")
                    val lang by P.sttLanguage.state.collectAsState()
                    JField("Language (e.g. en, hi, es)", lang) { P.sttLanguage.set(it) }
                }
                JCard(cardBg, cardBorder, "Microphone Sensitivity") {
                    com.example.gemini.ui.components.MicSensitivityControls()
                }
                JCard(cardBg, cardBorder, "Voice shortcuts") {
                    JHint("Your own phrases that act at once, without asking the model, when you say them on their own (optionally with “Aura” or “please”). " +
                        "There are none until you add them, so a plain “okay” or “stop” in a conversation always goes to Aura like anything else.")
                    val J = com.example.gemini.data.jarvis.JarvisPhrases
                    listOf(
                        Triple("Stop everything", P.cmdStop, "stop"),
                        Triple("End the conversation", P.cmdBye, "bye"),
                        Triple("Repeat the last answer", P.cmdRepeat, "repeat"),
                        Triple("Speak slower", P.cmdSlower, "slower"),
                        Triple("Speak faster", P.cmdFaster, "faster"),
                        Triple("Quiet mode on", P.cmdQuietOn, "quiet_on"),
                        Triple("Quiet mode off", P.cmdQuietOff, "quiet_off"),
                        Triple("Start a new session", P.cmdNewSession, "new_session"),
                        Triple("Interrupt Aura's work (starts a message)", P.interruptPhrases, "interrupt")
                    ).forEach { (title, pref, id) ->
                        val raw by pref.state.collectAsState()
                        val list = remember(raw) { J.parse(raw) }
                        FoldedPhrases(title, list.size) {
                            PhraseEditor(list, emptyList(), "other", J.SUGGESTED_SHORTCUTS[id].orEmpty()) { pref.set(J.format(it)) }
                        }
                    }
                }
            }
            JarvisSettingsPage.VOICE -> {
                JCard(cardBg, cardBorder, "") {
                    val quiet by P.quietMode.state.collectAsState()
                    JSwitch("Quiet mode", "Aura shows its answers on the card instead of saying them (meetings, night). Also in quick settings (tune icon).", quiet) { P.quietMode.set(it) }
                    val engine by P.ttsEngine.state.collectAsState()
                    JChips(
                        listOf(
                            "gemini" to "Google Gemini",
                            "deepgram" to "Deepgram Aura",
                            "android" to "This device",
                            "google_cloud" to "Google Cloud",
                            "openai" to "OpenAI-compatible"
                        ),
                        engine
                    ) { P.ttsEngine.set(it) }
                    val voice by P.ttsVoice.state.collectAsState()
                    val language by P.ttsLanguage.state.collectAsState()
                    if (engine == "android") {
                        var voices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
                        var menu by remember { mutableStateOf(false) }
                        LaunchedEffect(Unit) { voices = runCatching { JarvisVoice.deviceVoices() }.getOrDefault(emptyList()) }
                        Box {
                            OutlinedButton(onClick = { menu = true }) { Text("Voice: " + (voices.firstOrNull { it.first == voice }?.second ?: "System default")) }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text("System default") }, onClick = { P.ttsVoice.set(""); menu = false })
                                voices.take(80).forEach { (id, label) ->
                                    DropdownMenuItem(text = { Text(label, fontSize = 13.sp) }, onClick = { P.ttsVoice.set(id); menu = false })
                                }
                            }
                        }
                        JField("Language (optional, e.g. en-US)", language) { P.ttsLanguage.set(it) }
                    } else if (engine == "deepgram") {
                        val dgKey by P.deepgramApiKey.state.collectAsState()
                        JField("Deepgram API key", dgKey, secret = true) { P.deepgramApiKey.set(it) }
                        JHint("Ultra-fast human studio voice powered by Deepgram Aura (\$200 free trial active).")
                        Text("Voice", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        JChips(
                            listOf(
                                "aura-asteria-en" to "Asteria (Warm Female)",
                                "aura-luna-en" to "Luna (Bright Female)",
                                "aura-orion-en" to "Orion (Approachable Male)",
                                "aura-arcas-en" to "Arcas (Deep Male)",
                                "aura-athena-en" to "Athena (Calm Female)",
                                "aura-helios-en" to "Helios (Warm Male)"
                            ),
                            voice.ifBlank { "aura-asteria-en" }
                        ) { P.ttsVoice.set(it) }
                    } else if (engine == "gemini") {
                        val key by P.ttsApiKey.state.collectAsState()
                        val liveKey by P.liveApiKey.state.collectAsState()
                        val effectiveKey = key.ifBlank { liveKey }
                        JField("Gemini API key (AI Studio)", effectiveKey, secret = true) {
                            P.ttsApiKey.set(it)
                            P.liveApiKey.set(it)
                        }
                        JHint("Uses Google AI Studio Gemini Live API (gemini-3.8-live / 3.1-flash) with your free key (AIzaSy...).")

                        Spacer(Modifier.height(6.dp))
                        Text("Live / Voice Model", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        val selectedModel by P.liveModel.state.collectAsState()

                        var detectedModels by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
                        var isDetecting by remember { mutableStateOf(false) }
                        var detectStatus by remember { mutableStateOf<String?>(null) }

                        val baseModels = listOf(
                            "models/gemini-3.8-live" to "Gemini 3.8 Live",
                            "models/gemini-3.1-flash-live-preview" to "Gemini 3.1 Flash",
                            "models/gemini-3.1-flash-agent" to "Gemini 3.1 Flash Agent"
                        )
                        val availableModels = (baseModels + detectedModels).distinctBy { it.first }

                        JChips(
                            availableModels,
                            selectedModel.ifBlank { "models/gemini-3.8-live" }
                        ) {
                            P.liveModel.set(it)
                            P.ttsModel.set(it)
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 4.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val k = effectiveKey.trim()
                                    if (k.isBlank()) {
                                        detectStatus = "Enter an API key first"
                                        return@OutlinedButton
                                    }
                                    isDetecting = true
                                    detectStatus = "Querying API..."
                                    scope.launch {
                                        val list = JarvisVoice.detectGeminiModels(k)
                                        if (list.isNotEmpty()) {
                                            detectedModels = list
                                            detectStatus = "Found ${list.size} active models"
                                        } else {
                                            detectStatus = "Check key or network"
                                        }
                                        isDetecting = false
                                    }
                                },
                                enabled = !isDetecting
                            ) {
                                Text(if (isDetecting) "Detecting..." else "Auto-Detect Models", fontSize = 12.sp)
                            }
                            detectStatus?.let {
                                Text(
                                    it,
                                    fontSize = 11.sp,
                                    color = if (it.startsWith("Found")) Color(0xFF22C55E) else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        Text("Voice", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        JChips(
                            listOf(
                                "Charon" to "Charon (Male)",
                                "Orus" to "Orus (Male)",
                                "Fenrir" to "Fenrir (Male)",
                                "Puck" to "Puck",
                                "Aoede" to "Aoede (Female)",
                                "Kore" to "Kore (Female)",
                                "Leda" to "Leda (Female)",
                                "Zephyr" to "Zephyr (Female)"
                            ),
                            voice.ifBlank { "Charon" }
                        ) { chosen ->
                            P.permanentMaleVoice.set(false)
                            P.persona.set(if (chosen in com.example.gemini.data.live.GeminiConstants.FEMALE_VOICES) "female" else "male")
                            P.ttsVoice.set(chosen)
                            P.liveVoice.set(chosen)
                        }
                    } else {
                        val key by P.ttsApiKey.state.collectAsState()
                        JField("API key", key, secret = true) { P.ttsApiKey.set(it) }
                        if (engine == "google_cloud") {
                            JField("Voice name (e.g. en-US-Neural2-F)", voice) { P.ttsVoice.set(it) }
                            JField("Language code (e.g. en-US)", language) { P.ttsLanguage.set(it) }
                            JHint("Note: If using a Google AI Studio key (AIzaSy...), Aura AI automatically routes to Gemini Speech to prevent HTTP 401 errors.")
                        } else {
                            val base by P.ttsBaseUrl.state.collectAsState()
                            val model by P.ttsModel.state.collectAsState()
                            JField("Base URL (default https://api.openai.com/v1)", base) { P.ttsBaseUrl.set(it) }
                            JField("Model (default tts-1)", model) { P.ttsModel.set(it) }
                            JField("Voice (default alloy)", voice) { P.ttsVoice.set(it) }
                        }
                        JHint("If the online voice fails, Aura falls back to this device's voice.")
                    }
                    val rate by P.ttsRate.state.collectAsState()
                    JSlider("Speed", rate, 0.5f..2f, "%.1fx".format(rate)) { P.ttsRate.set(it) }
                    val pitch by P.ttsPitch.state.collectAsState()
                    JSlider("Pitch", pitch, 0.5f..2f, "%.1f".format(pitch)) { P.ttsPitch.set(it) }
                    val err by JarvisVoice.lastError.collectAsState()
                    err?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                    OutlinedButton(onClick = { scope.launch { JarvisVoice.speak("Hello, I'm Aura. This is how I sound.", wait = false) } }) { Text("Test voice") }
                    val progress by P.speakProgress.state.collectAsState()
                    JSwitch("Speak progress updates", "Aura says a short line while a long step runs.", progress) { P.speakProgress.set(it) }
                    JHint("You can also say “speak slower”, “faster” or “repeat that”: Aura handles those at once, without asking the model.")
                }
            }
            JarvisSettingsPage.TASKS -> {
                AuraManagerTasksCleanPanel(cardBg = cardBg, cardBorder = cardBorder)
            }
            JarvisSettingsPage.APPROVALS -> {
                JCard(cardBg, cardBorder, "") {
                    val policy by P.permissionPolicy.state.collectAsState()
                    var confirmAll by remember { mutableStateOf(false) }
                    JChips(
                        listOf("ask_each" to "Ask me each time", "auto_readonly" to "Auto: read-only", "auto_except_risky" to "Auto: except risky", "auto_all" to "Auto: everything"),
                        policy
                    ) { if (it == "auto_all") confirmAll = true else P.permissionPolicy.set(it) }
                    JHint(
                        when (policy) {
                            "auto_readonly" -> "Reading files and searching is approved; anything else is read out and needs a yes."
                            "auto_except_risky" -> "Everything is approved except risky actions (deleting, pushing, installing from the web), which are read out first."
                            "auto_all" -> "Nothing is asked. Use only if you fully trust what the agents do."
                            else -> "Aura reads each request out (“It wants to run the command…”) and waits for your yes or no."
                        } + " Aura's own tools never need approval. The chat on screen is only handled while hands-free mode is on (tasks always are)."
                    )
                    if (confirmAll) {
                        AlertDialog(
                            onDismissRequest = { confirmAll = false },
                            title = { Text("Approve everything automatically?") },
                            text = { Text("Agents will run commands, edit files and delete things without asking, including by mistake. Only choose this if you accept that.") },
                            confirmButton = { TextButton(onClick = { P.permissionPolicy.set("auto_all"); confirmAll = false }) { Text("Yes, approve everything") } },
                            dismissButton = { TextButton(onClick = { confirmAll = false }) { Text("Cancel") } }
                        )
                    }
                    val allow by P.allowSettingChanges.state.collectAsState()
                    JSwitch(
                        "Let Aura change app settings",
                        "Theme, chat font size, floating bubble and switcher, new-chat agent. Aura's own voice and listening options can always be changed by voice; " +
                            "approval and security settings never.",
                        allow
                    ) { P.allowSettingChanges.set(it) }
                }
            }
            JarvisSettingsPage.SCREEN -> {
                JCard(cardBg, cardBorder, "") {
                    val screenOn by P.keepScreenOn.state.collectAsState()
                    Text("Keep the screen on", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(listOf("always" to "While Aura is on", "active" to "While it's active", "off" to "Never"), screenOn) { P.keepScreenOn.set(it) }
                    JHint("“While it's active”: while Aura listens, works or speaks, or a task runs. Running chats of both agents keep the screen on anyway.")
                    val floatingEnabled by P.floatingOrbEnabled.state.collectAsState()
                    JSwitch("Show floating draggable bubble", "Display the draggable bubble overlay across the screen. Turn off to keep the UI clean and use the in-app Voice screen instead.", floatingEnabled) { P.floatingOrbEnabled.set(it) }
                    if (floatingEnabled) {
                        val size by P.orbSize.state.collectAsState()
                        Text("Orb while idle", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        JChips(listOf("tiny" to "Tiny", "small" to "Small", "normal" to "Normal", "hidden" to "Hidden"), size) { P.orbSize.set(it) }
                        JHint("Drag the orb anywhere: it rests on the nearest edge. “Hidden” shows it only while Aura is active (use the tile, headset or wake phrase).")
                        val style by P.orbStyle.state.collectAsState()
                        JChips(listOf("floating" to "Floating card", "fullscreen" to "Full screen"), style) { P.orbStyle.set(it) }
                    }
                    val haptics by P.haptics.state.collectAsState()
                    JSwitch("Vibrate when listening starts", null, haptics) { P.haptics.set(it) }
                    val activity by P.showActivity.state.collectAsState()
                    JSwitch("Show what Aura is doing", "A slim status line (“Checking the build…”) while it works.", activity) { P.showActivity.set(it) }
                    val transcript by P.showTranscript.state.collectAsState()
                    JSwitch("Show what Aura heard and said", null, transcript) { P.showTranscript.set(it) }
                }
            }
            JarvisSettingsPage.CHAT -> {
                JCard(cardBg, cardBorder, "") {
                    val ctx by P.contextInPrompt.state.collectAsState()
                    JSwitch("Send live context with every message", "Screen, project, chat on screen, tasks, approvals and timers, so Aura rarely has to look them up.", ctx) { P.contextInPrompt.set(it) }
                    val idle by P.rotateIdleMinutes.state.collectAsState()
                    Text("Start a fresh chat after idle time", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(listOf("0" to "Never", "5" to "5 min", "15" to "15 min", "30" to "30 min", "60" to "1 h", "180" to "3 h"), idle.toString()) { P.rotateIdleMinutes.set(it.toInt()) }
                    val maxMsgs by P.rotateMaxMessages.state.collectAsState()
                    Text("Start a fresh chat after this many messages", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(listOf("0" to "Never", "10" to "10", "20" to "20", "40" to "40", "80" to "80"), maxMsgs.toString()) { P.rotateMaxMessages.set(it.toInt()) }
                    JHint("Both are off by default so Aura never forgets mid-task. A chat is only replaced when you speak the next message, never while it is working. " +
                        "You can always say “start again” or “new session”.")
                    val carry by P.carryOver.state.collectAsState()
                    JSwitch("Carry the conversation over", "A new chat starts with Aura's memory note and the last lines of the old conversation.", carry) { P.carryOver.set(it) }
                    val count by P.currentChatMessages.state.collectAsState()
                    Text("Current chat: $count message${if (count == 1) "" else "s"}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    OutlinedButton(onClick = { JarvisController.newSession(carry = carry); Toast.makeText(context, "The next message starts a new Aura chat", Toast.LENGTH_SHORT).show() }) {
                        Text("Start a fresh chat now")
                    }
                    val memory by P.memory.state.collectAsState()
                    OutlinedTextField(
                        value = memory, onValueChange = { P.memory.set(it.take(4000)) },
                        label = { Text("Aura Voice note (editable)") },
                        modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8
                    )
                }
            }
            JarvisSettingsPage.LIVE_API -> {
                JCard(cardBg, cardBorder, "Google Gemini Live API") {
                    val apiKey by P.liveApiKey.state.collectAsState()
                    val model by P.liveModel.state.collectAsState()
                    val voice by P.liveVoice.state.collectAsState()

                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (apiKey.isNotBlank()) Color(0xFF111111) else Color(0xFF9E9E9E))
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (apiKey.isNotBlank()) "API key configured" else "No API key added",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (apiKey.isNotBlank()) Color(0xFF111111) else Color(0xFF71717A)
                        )
                    }

                    JField("Gemini API Key", apiKey, secret = true) { P.liveApiKey.set(it.trim()) }
                    JHint("Key from aistudio.google.com")

                    Spacer(Modifier.height(8.dp))
                    Text("Live Model", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(
                        listOf(
                            "models/gemini-3.8-live" to "Gemini 3.8 Live",
                            "models/gemini-3.1-flash-live-preview" to "Gemini 3.1 Flash"
                        ),
                        model
                    ) { P.liveModel.set(it) }

                    Spacer(Modifier.height(8.dp))
                    Text("Voice (can also switch live by voice command)", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(
                        listOf(
                            "Charon" to "Charon (Male)",
                            "Orus" to "Orus (Male)",
                            "Fenrir" to "Fenrir (Male)",
                            "Puck" to "Puck",
                            "Aoede" to "Aoede (Female)",
                            "Kore" to "Kore (Female)",
                            "Leda" to "Leda (Female)",
                            "Zephyr" to "Zephyr (Female)"
                        ),
                        voice.ifBlank { "Charon" }
                    ) { chosen ->
                        P.permanentMaleVoice.set(false)
                        P.persona.set(if (chosen in com.example.gemini.data.live.GeminiConstants.FEMALE_VOICES) "female" else "male")
                        P.liveVoice.set(chosen)
                        P.ttsVoice.set(chosen)
                    }
                    JHint("Tip: Say 'female voice mein baat karo' or 'male voice lagao' anytime in Voice Mode to switch live without restarting.")
                    HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    com.example.gemini.ui.components.MicSensitivityControls()
                    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    val autoSkipYt by P.autoSkipYouTubeAds.state.collectAsState()
                    val autoSkipReels by P.autoSkipAdReels.state.collectAsState()
                    JSwitch(
                        "Auto-skip YouTube Ads",
                        "Taps Skip Ad in YouTube app/browser and skips sponsored Shorts.",
                        autoSkipYt
                    ) { P.autoSkipYouTubeAds.set(it) }
                    JSwitch(
                        "Auto-skip Sponsored Reels",
                        "Skips Sponsored/Ad Reels & Instagram feed ads in app and instagram.com in browser.",
                        autoSkipReels
                    ) { P.autoSkipAdReels.set(it) }
                    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    val tinyAsrEnabled by P.tinyAsrOfflineEnabled.state.collectAsState()
                    val tinyAsrStatus by com.example.gemini.data.asr.tinyasr.TinyAsrModelManager.status.collectAsState()
                    val tinyScope = rememberCoroutineScope()
                    val appScope = remember(context) {
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
                    }
                    var tinyTestRunning by remember { mutableStateOf(false) }
                    var tinyTestResult by remember { mutableStateOf<String?>(null) }
                    var activeTestJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
                    val tinyMicPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                        if (!granted) tinyTestResult = "Microphone permission required for Test mic."
                    }
                    DisposableEffect(Unit) {
                        onDispose {
                            activeTestJob?.cancel()
                            appScope.cancel()
                        }
                    }
                    Text("Offline Hindi ASR (TinyASR)", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JSwitch(
                        "Use offline Hindi ASR as local truth aid",
                        "Verifies local speech transcripts without sending audio to cloud.",
                        tinyAsrEnabled
                    ) { P.tinyAsrOfflineEnabled.set(it) }
                    val statusLine = when (val st = tinyAsrStatus) {
                        is com.example.gemini.data.asr.tinyasr.TinyAsrModelStatus.NotDownloaded -> "Status: Not downloaded"
                        is com.example.gemini.data.asr.tinyasr.TinyAsrModelStatus.Downloading -> "Status: ${st.label} (${(st.progress * 100).toInt()}%)"
                        is com.example.gemini.data.asr.tinyasr.TinyAsrModelStatus.Ready -> "Status: Ready (hi-mr-ur + silero-vad)"
                        is com.example.gemini.data.asr.tinyasr.TinyAsrModelStatus.Error -> "Status: Error — ${st.message}"
                    }
                    JHint(statusLine)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        when (tinyAsrStatus) {
                            is com.example.gemini.data.asr.tinyasr.TinyAsrModelStatus.Ready -> {
                                OutlinedButton(onClick = {
                                    tinyScope.launch { com.example.gemini.data.asr.tinyasr.TinyAsrModelManager.deleteModels() }
                                }) { Text("Delete model", fontSize = 12.sp) }
                                FilledTonalButton(
                                    enabled = !tinyTestRunning,
                                    onClick = {
                                        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                                            context, Manifest.permission.RECORD_AUDIO
                                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                        if (!granted) {
                                            tinyMicPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                            return@FilledTonalButton
                                        }
                                        tinyTestRunning = true
                                        tinyTestResult = "Listening for 4 seconds…"
                                        activeTestJob = tinyScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                            var recorder: android.media.AudioRecord? = null
                                            val engine = com.example.gemini.data.asr.tinyasr.TinyAsrEngine()
                                            try {
                                                val paths = com.example.gemini.data.asr.tinyasr.TinyAsrModelManager.modelPaths()
                                                if (paths == null) {
                                                    withContext(Dispatchers.Main) { tinyTestResult = "Model files not ready." }
                                                    return@launch
                                                }
                                                if (!engine.loadModels(paths.first, paths.second, threads = 2)) {
                                                    val err = engine.lastError ?: "unknown error"
                                                    withContext(Dispatchers.Main) { tinyTestResult = "Load failed: $err" }
                                                    return@launch
                                                }
                                                val sampleRate = 16_000
                                                val minBuf = android.media.AudioRecord.getMinBufferSize(
                                                    sampleRate,
                                                    android.media.AudioFormat.CHANNEL_IN_MONO,
                                                    android.media.AudioFormat.ENCODING_PCM_16BIT
                                                )
                                                if (minBuf <= 0) {
                                                    withContext(Dispatchers.Main) { tinyTestResult = "AudioRecord unavailable on this device." }
                                                    return@launch
                                                }
                                                @Suppress("MissingPermission")
                                                val localRecorder = android.media.AudioRecord(
                                                    android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
                                                    sampleRate,
                                                    android.media.AudioFormat.CHANNEL_IN_MONO,
                                                    android.media.AudioFormat.ENCODING_PCM_16BIT,
                                                    maxOf(minBuf * 2, 16_000)
                                                )
                                                recorder = localRecorder
                                                if (recorder.state != android.media.AudioRecord.STATE_INITIALIZED) {
                                                    withContext(Dispatchers.Main) { tinyTestResult = "Could not initialize microphone." }
                                                    return@launch
                                                }
                                                val out = java.io.ByteArrayOutputStream()
                                                val buf = ByteArray(3_200)
                                                recorder.startRecording()
                                                val targetBytes = sampleRate * 2 * 4 // 4s PCM16 mono
                                                val deadline = System.currentTimeMillis() + 4_500L
                                                while (out.size() < targetBytes && System.currentTimeMillis() < deadline) {
                                                    val n = recorder.read(buf, 0, buf.size)
                                                    if (n > 0) out.write(buf, 0, n)
                                                }
                                                withContext(Dispatchers.Main) { tinyTestResult = "Transcribing…" }
                                                val text = engine.transcribePcm16k(out.toByteArray(), lang = "hi")
                                                withContext(Dispatchers.Main) {
                                                    tinyTestResult = if (text.isNotBlank()) "Transcript: $text" else "No speech recognized."
                                                }
                                            } catch (e: Exception) {
                                                val msg = e.message ?: e.javaClass.simpleName
                                                withContext(Dispatchers.Main) { tinyTestResult = "Test failed: $msg" }
                                            } finally {
                                                runCatching { recorder?.stop() }
                                                runCatching { recorder?.release() }
                                                runCatching { engine.close() }
                                                withContext(Dispatchers.Main) { tinyTestRunning = false }
                                            }
                                        }
                                    }
                                ) { Text(if (tinyTestRunning) "Testing…" else "Test mic", fontSize = 12.sp) }
                            }
                            is com.example.gemini.data.asr.tinyasr.TinyAsrModelStatus.Downloading -> {
                                OutlinedButton(enabled = false, onClick = {}) { Text("Downloading…", fontSize = 12.sp) }
                            }
                            else -> {
                                Button(onClick = {
                                    com.example.gemini.data.asr.tinyasr.TinyAsrModelManager.init(context)
                                    com.example.gemini.data.asr.tinyasr.TinyAsrModelManager.downloadHindiModel(appScope)
                                }) { Text("Download model (≈34 MB)", fontSize = 12.sp) }
                            }
                        }
                    }
                    tinyTestResult?.let { JHint(it) }
                }

                JCard(cardBg, cardBorder, "Voice Session · Sleep, Wake, Focus & Owner Voice") {
                    val silenceMs by P.voiceSilenceDurationMs.state.collectAsState()
                    val ownerThreshold by P.ownerVoiceThreshold.state.collectAsState()
                    val focusTarget by P.voiceFocusTarget.state.collectAsState()
                    val focusRule by P.voiceFocusRule.state.collectAsState()
                    val liveTokenUrl by P.liveTokenEndpoint.state.collectAsState()
                    val wakeWord by P.wakePhrase.state.collectAsState()
                    var logLines by remember { mutableStateOf(com.example.gemini.data.live.VoiceSessionLog.snapshot().takeLast(200)) }
                    val sessionLabel by com.example.gemini.data.live.AuraLiveVoiceManager.sessionState.collectAsState()
                    Text(
                        "Current state: ${if (sessionLabel == com.example.gemini.data.live.VoiceSessionState.SLEEPING) "Sleeping — say \"${wakeWord.ifBlank { "Jago Jarvis" }}\" to wake" else sessionLabel.notificationText}",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                    JField("Wake word", wakeWord) { P.wakePhrase.set(it.lowercase()) }
                    JSlider(
                        label = "End-of-speech silence",
                        value = silenceMs.toFloat(),
                        range = 500f..1600f,
                        shown = "${silenceMs} ms"
                    ) { v ->
                        P.voiceSilenceDurationMs.set(v.toInt().coerceIn(500, 1600))
                        com.example.gemini.data.live.AuraLiveVoiceManager.refreshVadSettings()
                    }
                    JHint("Pre-roll 300 ms, ignore speech under ${com.example.gemini.data.live.VoiceConfig.MIN_SPEECH_MS_TO_START_TURN} ms. Screen-off mic needs battery optimization off (Battery guidance already prompted at start).")
                    JSlider(
                        label = "Owner speaker threshold",
                        value = ownerThreshold,
                        range = 0.50f..0.90f,
                        shown = String.format(java.util.Locale.US, "%.2f", ownerThreshold)
                    ) { v ->
                        P.ownerVoiceThreshold.set(v.coerceIn(0.50f, 0.90f))
                    }
                    val enrolled = com.example.gemini.data.live.AuraLiveVoiceManager.isVoiceEnrolled()
                    JHint(
                        if (enrolled) "Voiceprint enrolled — non-owner speech is rejected before Gemini."
                        else "Voiceprint not enrolled — VAD-only fallback active. Enroll 3–5 noisy+quiet samples from Voice Mode."
                    )
                    JField("Focus target (person/app/topic)", focusTarget) { v ->
                        P.voiceFocusTarget.set(v)
                        com.example.gemini.data.live.AuraLiveVoiceManager.setFocusFromSettings(v, P.voiceFocusRule.value)
                    }
                    JField("Focus rule (optional)", focusRule) { v ->
                        P.voiceFocusRule.set(v)
                        com.example.gemini.data.live.AuraLiveVoiceManager.setFocusFromSettings(P.voiceFocusTarget.value, v)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            com.example.gemini.data.live.AuraLiveVoiceManager.clearFocusFromSettings()
                        }) { Text("Clear focus", fontSize = 12.sp) }
                        OutlinedButton(onClick = {
                            com.example.gemini.data.live.AuraLiveVoiceManager.clearVoiceEnrollment()
                        }) { Text("Delete voiceprint", fontSize = 12.sp) }
                    }
                    JField("Ephemeral token endpoint (optional backend URL)", liveTokenUrl) { P.liveTokenEndpoint.set(it.trim()) }
                    JHint("Security: without a token backend the Gemini API key is stored/used on-device. For production, point this to your backend that returns short-lived ephemeral tokens; the key is never hardcoded in the APK.")
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(onClick = {
                            logLines = com.example.gemini.data.live.VoiceSessionLog.snapshot().takeLast(200)
                        }) { Text("Refresh voice logs", fontSize = 12.sp) }
                        OutlinedButton(onClick = {
                            val fullLog = com.example.gemini.data.live.VoiceSessionLog.snapshot().joinToString("\n")
                            if (fullLog.isBlank()) {
                                Toast.makeText(context, "No voice logs to share yet.", Toast.LENGTH_SHORT).show()
                            } else {
                                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, "Aura Voice Session Log")
                                    putExtra(Intent.EXTRA_TEXT, fullLog)
                                }
                                runCatching {
                                    context.startActivity(Intent.createChooser(shareIntent, "Share voice log"))
                                }.onFailure {
                                    Toast.makeText(context, "Unable to share log: ${it.message}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }) { Text("Share full log", fontSize = 12.sp) }
                        OutlinedButton(onClick = {
                            com.example.gemini.data.live.VoiceSessionLog.clear()
                            logLines = emptyList()
                        }) { Text("Clear logs", fontSize = 12.sp) }
                    }
                    if (logLines.isEmpty()) {
                        JHint("No voice events yet. State/VAD/speaker/tool/reconnect logs show here (no raw audio saved).")
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            logLines.forEach { line ->
                                Text(line, fontSize = 10.sp, lineHeight = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                            }
                        }
                    }
                }

                JCard(cardBg, cardBorder, "Voice Mode Calling & Turn-by-Turn Maps") {
                    val mapsKey by P.mapsApiKey.state.collectAsState()
                    val agyPrefs = com.example.gemini.data.voice.AgyVoicePreferences
                    val callSpeed by agyPrefs.speed.collectAsState()
                    val callCaptions by agyPrefs.captions.collectAsState()
                    val callSpeaker by agyPrefs.speaker.collectAsState()

                    Text(
                        "Calling runs inside Voice Mode (no separate call screen or bubble). Only 2 modes exist: Normal and Live Calling. AEC, headset routing, captions and call preferences share this same live session.",
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f)
                    )
                    Spacer(Modifier.height(6.dp))

                    JField("Google Maps API Key (Places + Directions)", mapsKey, secret = true) { P.mapsApiKey.set(it.trim()) }
                    JHint("Optional separate Google Cloud key with Places API and Directions API enabled. Used for 'petrol pump kahan hai', route display in Aura's in-app browser, and voice turn-by-turn guidance.")

                    Spacer(Modifier.height(8.dp))
                    JSwitch(
                        title = "Live captions",
                        subtitle = "Show captions/transcript preference for Voice Mode calls.",
                        checked = callCaptions
                    ) { agyPrefs.setCaptions(it) }

                    JSwitch(
                        title = "Loudspeaker output",
                        subtitle = "Prefer speaker; Bluetooth/wired headset is still auto-preferred when connected.",
                        checked = callSpeaker
                    ) { agyPrefs.setSpeaker(it) }

                    Spacer(Modifier.height(8.dp))
                    Text("Call pacing preference", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    JChips(
                        listOf("0.75" to "0.75x", "1.0" to "1.0x", "1.25" to "1.25x", "1.5" to "1.5x", "1.75" to "1.75x", "2.0" to "2.0x"),
                        callSpeed.toString()
                    ) { chosen ->
                        chosen.toDoubleOrNull()?.let { agyPrefs.setSpeed(it) }
                    }
                }
                JCard(cardBg, cardBorder, "Freefall advance (beta)") {
                    val vf = com.example.gemini.data.live.VoiceFeatureFlags
                    val frameReg by vf.frameRegistry.state.collectAsState()
                    val freshness by vf.freshnessGate.state.collectAsState()
                    val coordTools by vf.coordTools.state.collectAsState()
                    val targetRisk by vf.targetRisk.state.collectAsState()
                    val taskAnchor by vf.taskAnchor.state.collectAsState()
                    val dmShaping by vf.dmShaping.state.collectAsState()
                    val dmOcr by vf.dmOcrFallback.state.collectAsState()
                    val ink by vf.inkOverlay.state.collectAsState()
                    val animInk by vf.animatedInk.state.collectAsState()
                    val notif2a by vf.notifications2a.state.collectAsState()
                    val cues by vf.voiceCues.state.collectAsState()

                    JHint("Core Freefall-style features default ON; DM OCR fallback is opt-in (default OFF). Tool-declaration toggles (coordinate tools, ink overlay, animated ink) apply on the next voice session; dispatch gates apply immediately.")
                    JSwitch("Frame identity registry", "Tracks sent frames for freshness gating.", frameReg) { vf.frameRegistry.set(it) }
                    JSwitch("Freshness gate", "Blocks stale coordinate taps without false-refusing clock ticks.", freshness) { vf.freshnessGate.set(it) }
                    JSwitch("Coordinate tools (next session)", "Enables tap_at, swipe_at and long_press_at in 0-1000 frame space.", coordTools) { vf.coordTools.set(it) }
                    JSwitch("Target-aware risk policy", "Promotes Send/Pay/Delete coordinate taps to readback confirmation.", targetRisk) { vf.targetRisk.set(it) }
                    JSwitch("Task anchor & anti-drift", "Re-injects spoken goal after 3 observe/scroll calls without acting.", taskAnchor) { vf.taskAnchor.set(it) }
                    JSwitch("DM / inbox structured read", "Adds [CHAT_LIST] rows to inspect_screen results.", dmShaping) { vf.dmShaping.set(it) }
                    JSwitch("DM OCR fallback", "Adds [OCR_FALLBACK] text when inbox preview/unread is missing.", dmOcr) { vf.dmOcrFallback.set(it) }
                    JSwitch("Ink overlay (next session)", "Non-touchable draw_text/draw_box/draw_highlight/clear_ink overlay.", ink) { vf.inkOverlay.set(it) }
                    JSwitch("Animated ink & arrow (next session)", "Path stroke animations, typewriter reveal, and draw_arrow.", animInk) { vf.animatedInk.set(it) }
                    JSwitch("Notification actions (2A)", "Adds Interrupt, Mute/Unmute and End buttons to the voice notification.", notif2a) { vf.notifications2a.set(it) }
                    JSwitch("Ready & end chimes (2B)", "Plays short tones respecting silent/vibrate mode.", cues) { vf.voiceCues.set(it) }
                }
            }
            JarvisSettingsPage.MEMORY -> {
                JCard(cardBg, cardBorder, "Persistent Memory") {
                    val memoryList by com.example.gemini.data.memory.AuraMemoryV2.memories.collectAsState()
                    val memoryEnabled by com.example.gemini.data.memory.AuraMemoryV2.enabled.collectAsState()
                    var newFact by remember { mutableStateOf("") }

                    Text(
                        "Aura automatically remembers your preferences, project stack, routines, and personal facts across all chats and app restarts.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Automatic memory", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text(
                                if (memoryEnabled) "Learning from voice and text chats" else "Paused — no new facts are saved or injected",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                            )
                        }
                        Switch(
                            checked = memoryEnabled,
                            onCheckedChange = { com.example.gemini.data.memory.AuraMemoryV2.setEnabled(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.White,
                                checkedTrackColor = Color(0xFF111111),
                                uncheckedThumbColor = Color.White,
                                uncheckedTrackColor = Color(0xFFE4E4E7),
                                uncheckedBorderColor = Color.Transparent
                            )
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = newFact,
                            onValueChange = { newFact = it },
                            label = { Text("Add custom fact or preference", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = {
                                if (newFact.isNotBlank()) {
                                    com.example.gemini.data.memory.AuraMemoryV2.rememberFact(newFact)
                                    newFact = ""
                                }
                            },
                            enabled = newFact.isNotBlank()
                        ) {
                            Text("Add")
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Remembered Facts (${memoryList.size})", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        if (memoryList.isNotEmpty()) {
                            TextButton(onClick = { com.example.gemini.data.memory.AuraMemoryV2.clearAll() }) {
                                Text("Clear All", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }

                    if (memoryList.isEmpty()) {
                        Text(
                            "No memories stored yet. Tell Aura 'Remember that I like...' or add one above.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                        )
                    } else {
                        memoryList.forEach { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        item.category,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF71717A)
                                    )
                                    Text(item.text, fontSize = 13.sp, color = Color(0xFF111111))
                                }
                                IconButton(
                                    onClick = { com.example.gemini.data.memory.AuraMemoryV2.deleteMemory(item.id) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        Icons.Outlined.Delete,
                                        contentDescription = "Delete",
                                        tint = Color(0xFF52525B),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // ECC-powered Learned Mistakes & Instincts (auto-populated from failures & user corrections)
                JCard(cardBg, cardBorder, "Learned Rules & Mistake Guard (ECC)") {
                    com.example.gemini.data.agent.AgentHabitAndMistakeStore.init(context.applicationContext)
                    val mistakeRules by com.example.gemini.data.agent.AgentHabitAndMistakeStore.rules.collectAsState()
                    var customRuleText by remember { mutableStateOf("") }

                    Text(
                        "Aura automatically notes past failures & corrections ('bhejo mat', 'screen dekho pehle') so mistakes are never repeated.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = customRuleText,
                            onValueChange = { customRuleText = it },
                            label = { Text("Add avoid rule manually", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = {
                                if (customRuleText.isNotBlank()) {
                                    com.example.gemini.data.agent.AgentHabitAndMistakeStore.recordMistake(
                                        context = "global",
                                        mistakePattern = "Manual rule",
                                        avoidRule = customRuleText.trim(),
                                        source = "manual"
                                    )
                                    customRuleText = ""
                                }
                            },
                            enabled = customRuleText.isNotBlank()
                        ) { Text("Save") }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Active Guard Rules (${mistakeRules.size})", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        if (mistakeRules.isNotEmpty()) {
                            TextButton(onClick = { com.example.gemini.data.agent.AgentHabitAndMistakeStore.clearAll() }) {
                                Text("Clear", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    if (mistakeRules.isEmpty()) {
                        JHint("No mistake guards saved yet.")
                    } else {
                        mistakeRules.take(10).forEach { r ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f), RoundedCornerShape(8.dp))
                                    .padding(8.dp)
                            ) {
                                Text("[${r.contextKey}] • ${r.source} (${r.hits}x)", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, color = JarvisCyan)
                                Text(r.avoidRule, fontSize = 12.sp)
                            }
                        }
                    }
                }

                // YouTube Automation Agent Manual & Voice-Shared Studio
                JCard(cardBg, cardBorder, "Content & Today Trend Studio") {
                    val studioArtifacts by com.example.gemini.data.content.ContentStudioEngine.recentArtifacts.collectAsState()
                    var studioInput by remember { mutableStateOf("") }
                    var busy by remember { mutableStateOf(false) }

                    JHint("Manual or Voice-triggered: scan real-time TODAY trends (no stale 30-day fallback) or generate approval-gated YouTube + 3 Shorts packs from any topic/URL.")
                    OutlinedTextField(
                        value = studioInput,
                        onValueChange = { studioInput = it },
                        label = { Text("Topic, niche, or GitHub/web URL", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                busy = true
                                scope.launch {
                                    val res = com.example.gemini.data.content.ContentStudioEngine.researchTodayTrends(
                                        topicOrNiche = studioInput.ifBlank { "tech AI India trending today" }
                                    )
                                    busy = false
                                    Toast.makeText(context, res.optString("message", "Done").take(140), Toast.LENGTH_SHORT).show()
                                }
                            },
                            enabled = !busy,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF111111), contentColor = Color.White),
                            shape = RoundedCornerShape(12.dp)
                        ) { Text("Today Trends", fontSize = 12.sp) }

                        OutlinedButton(
                            onClick = {
                                if (studioInput.isBlank()) {
                                    Toast.makeText(context, "Enter topic or URL first", Toast.LENGTH_SHORT).show()
                                } else {
                                    busy = true
                                    scope.launch {
                                        val res = com.example.gemini.data.content.ContentStudioEngine.generateContentPlan(
                                            topicOrUrl = studioInput.trim()
                                        )
                                        busy = false
                                        Toast.makeText(context, res.optString("message", "Generated").take(140), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            enabled = !busy
                        ) { Text("Shorts Script Pack", fontSize = 12.sp) }
                    }
                    studioArtifacts.take(6).forEach { art ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f), RoundedCornerShape(8.dp))
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text("${art.kind} • ${art.approvalStatus}", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, color = JarvisCyan)
                            Text(art.title, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            Text(art.summary, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                            if (art.approvalStatus == "pending_approval") {
                                TextButton(onClick = { com.example.gemini.data.content.ContentStudioEngine.approveArtifact(art.id) }) {
                                    Text("Approve Pack", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
            JarvisSettingsPage.AUTHORIZATIONS -> {
                com.example.gemini.ui.permissions.SystemAuthorizationsScreen(onBack = {})
            }
            JarvisSettingsPage.CONTACTS -> {
                com.example.gemini.ui.contacts.ContactsScreen(onBack = {})
            }
            JarvisSettingsPage.WHATSAPP_AUTO_REPLY -> {
                WhatsAppAutoReplySettingsContent(cardBg = cardBg, cardBorder = cardBorder)
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WhatsAppAutoReplySettingsContent(cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val P = JarvisPreferences
    val enabled by P.waAutoReplyEnabled.state.collectAsState()
    val directSaved by P.waDirectSavedContacts.state.collectAsState()
    val onlyAllowed by P.waOnlyAllowedContacts.state.collectAsState()
    val allowedRaw by P.waAllowedContacts.state.collectAsState()
    val allowedEntries = remember(allowedRaw) { WhatsAppAutoReplyHelper.parseAllowedContacts(allowedRaw) }
    var allowInput by remember { mutableStateOf("") }
    var allowNote by remember { mutableStateOf<String?>(null) }
    val aiDraft by P.waAutoReplyAiDraft.state.collectAsState()
    val template by P.waAutoReplyTemplate.state.collectAsState()
    val pending by WhatsAppAutoReplyManager.pendingReplies.collectAsState()
    val logs by WhatsAppAutoReplyManager.replyLogs.collectAsState()
    val listenerConnected by WhatsAppAutoReplyManager.listenerConnected.collectAsState()

    var hasNotifAccess by remember { mutableStateOf(WhatsAppAutoReplyManager.isNotificationListenerEnabled(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotifAccess = WhatsAppAutoReplyManager.isNotificationListenerEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    JCard(cardBg, cardBorder, "Notification Access") {
        val dotColor = if (hasNotifAccess) Color(0xFF111111) else Color(0xFF9E9E9E)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(dotColor)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = when {
                    hasNotifAccess && listenerConnected -> "Active · Connected"
                    hasNotifAccess -> "Allowed · Binding"
                    else -> "Permission required"
                },
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = if (hasNotifAccess) Color(0xFF111111) else Color(0xFF71717A)
            )
        }
        JHint("Reads incoming WhatsApp notifications and replies in background.")
        OutlinedButton(
            onClick = {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure {
                    Toast.makeText(context, "Open Settings -> Notification access -> Enable Aura", Toast.LENGTH_LONG).show()
                }
            }
        ) {
            Text(if (hasNotifAccess) "Notification Access Settings" else "Grant Notification Access", fontSize = 12.sp)
        }
    }

    JCard(cardBg, cardBorder, "Auto-Reply Mode & Safety") {
        JSwitch(
            title = "Enable WhatsApp Auto-Reply",
            subtitle = "Monitors WhatsApp & WhatsApp Business notifications cleanly in background.",
            checked = enabled
        ) { P.waAutoReplyEnabled.set(it) }

        JSwitch(
            title = "Direct Auto-Reply for Saved Contacts",
            subtitle = "OFF (Default): Smart Confirm Mode asks before sending. ON: Replies immediately to verified saved 1:1 contacts with 120s cooldown. Groups & OTP/payment messages ALWAYS confirm first.",
            checked = directSaved,
            enabledSwitch = enabled
        ) { P.waDirectSavedContacts.set(it) }

        JSwitch(
            title = "Only reply to added contacts",
            subtitle = "ON: Only contacts, numbers, or groups in the allowlist below trigger Smart Confirm or auto-reply. Empty list ignores all messages.",
            checked = onlyAllowed,
            enabledSwitch = enabled
        ) { P.waOnlyAllowedContacts.set(it) }

        if (onlyAllowed || allowedEntries.isNotEmpty()) {
            fun addAllowedEntry() {
                val parsed = WhatsAppAutoReplyHelper.parseAllowedContacts(allowInput)
                if (parsed.isEmpty()) {
                    allowNote = "Enter a contact name, phone number, or group name."
                    return
                }
                val existingKeys = allowedEntries.map { entry ->
                    WhatsAppAutoReplyHelper.normalizeSenderKey(entry).ifBlank { entry.lowercase(java.util.Locale.ROOT) }
                }.toSet()
                val additions = parsed.filter { entry ->
                    val key = WhatsAppAutoReplyHelper.normalizeSenderKey(entry).ifBlank { entry.lowercase(java.util.Locale.ROOT) }
                    key !in existingKeys
                }
                if (additions.isEmpty()) {
                    allowNote = "Already in the allowlist."
                } else {
                    P.waAllowedContacts.set((allowedEntries + additions).joinToString("\n"))
                    allowInput = ""
                    allowNote = null
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = allowInput,
                    onValueChange = { allowInput = it; allowNote = null },
                    label = { Text("Add contact, phone, or group", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { addAllowedEntry() })
                )
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = { addAllowedEntry() },
                    enabled = allowInput.isNotBlank()
                ) { Text("Add", fontSize = 12.sp) }
            }
            allowNote?.let { Text(it, fontSize = 12.sp, color = Color(0xFFF59E0B)) }

            if (allowedEntries.isEmpty()) {
                Text(
                    "No contacts added yet — all incoming messages are currently ignored while allowlist mode is on.",
                    fontSize = 11.5.sp,
                    color = Color(0xFFF59E0B)
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val chipShape = RoundedCornerShape(8.dp)
                    val chipBorder = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                    val xColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    allowedEntries.forEach { entry ->
                        Row(
                            Modifier
                                .heightIn(min = 32.dp)
                                .clip(chipShape)
                                .border(1.dp, chipBorder, chipShape)
                                .clickable {
                                    val next = allowedEntries.filterNot { it == entry }
                                    P.waAllowedContacts.set(next.joinToString("\n"))
                                }
                                .padding(start = 12.dp, end = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(entry, fontSize = 12.sp)
                            Spacer(Modifier.width(6.dp))
                            Text("×", fontSize = 14.sp, color = xColor)
                        }
                    }
                }
            }
        }

        JSwitch(
            title = "AI Contextual Reply Drafts",
            subtitle = "Generates short, natural Hinglish/English replies via Gemini Flash (offline template fallback if unavailable).",
            checked = aiDraft,
            enabledSwitch = enabled
        ) { P.waAutoReplyAiDraft.set(it) }

        JField("Default Fallback Reply Template", template) {
            P.waAutoReplyTemplate.set(it.take(220))
        }
        JHint("VIP Per-Contact Control: You can also allow individual saved contacts inside Settings -> Contacts & Quick Dial.")
    }

    JCard(cardBg, cardBorder, "Smart Confirm Queue (${pending.size})") {
        if (pending.isEmpty()) {
            JHint("No pending WhatsApp messages awaiting confirmation right now.")
        } else {
            pending.forEach { item ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val header = if (item.message.isGroupChat && !item.message.groupName.isNullOrBlank()) {
                            "${item.message.cleanSenderName} (${item.message.groupName})"
                        } else {
                            item.message.cleanSenderName
                        }
                        Text(header, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (item.isSensitive) {
                            Text("SENSITIVE", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFFF59E0B))
                        }
                    }
                    Text("Incoming: ${item.message.messageText}", fontSize = 12.5.sp)
                    Text(
                        "Suggested: ${item.suggestedDraft}",
                        fontSize = 12.sp,
                        color = JarvisCyan
                    )
                    JHint(item.decisionReason)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        WhatsAppAutoReplyManager.confirmAndSendReply(
                                            context = context,
                                            senderOrId = item.message.id,
                                            customMessage = item.suggestedDraft
                                        )
                                    }
                                    val msg = if (res.success) "Sent via ${res.method}" else (res.errorMessage ?: "Send failed")
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("Send Suggested", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                WhatsAppAutoReplyManager.dismissPending(context, item.message.id)
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("Dismiss", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }

    JCard(cardBg, cardBorder, "Recent Reply Log (${logs.size})") {
        if (logs.isEmpty()) {
            JHint("No automated WhatsApp replies sent yet in this session.")
        } else {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { WhatsAppAutoReplyManager.clearLogs() }) {
                    Text("Clear Log", fontSize = 12.sp)
                }
            }
            logs.take(15).forEach { entry ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.18f), RoundedCornerShape(8.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text("${entry.senderName} • ${entry.mode} • ${entry.status}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text("In: ${entry.incomingText}", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                    Text("Reply: ${entry.replyText}", fontSize = 11.5.sp, color = JarvisCyan)
                }
            }
        }
    }
}

/**
 * A phrase list folded to one line ("Send phrases · 19   Edit"): its chips and field only exist while it is open, so
 * the listening page opens at once.
 */
@Composable
private fun FoldedPhrases(title: String, count: Int, editor: @Composable () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { open = !open }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("$title · $count", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f), modifier = Modifier.weight(1f))
        Text(if (open) "Done" else "Edit", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
    }
    if (open) editor()
}


// ---------------------------------------------------------------------------- small building blocks

/**
 * Editable list of phrases (one chip each, tap × to remove), a box to add a word or a whole sentence, and reset.
 * [other] is the opposite list (send ↔ cancel): the same phrase cannot be in both.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PhraseEditor(phrases: List<String>, other: List<String>, otherName: String, defaults: List<String>, onChange: (List<String>) -> Unit) {
    val J = com.example.gemini.data.jarvis.JarvisPhrases
    var input by remember { mutableStateOf("") }
    var note by remember { mutableStateOf<String?>(null) }
    fun add() {
        val p = J.normalize(input)
        if (p.isBlank()) return
        note = when {
            p in phrases -> "“$p” is already in the list."
            p in other -> "“$p” is already a $otherName phrase. Remove it there first."
            else -> {
                onChange(phrases + p)
                input = ""
                if (J.isRisky(p)) "Added. “$p” is short or common, so it only counts when said on its own after a short pause." else null
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // light chips (a rounded outline with the phrase and ×; tap removes it): the lists hold ~20 phrases each, and
        // as Material InputChips they made opening Jarvis' settings stall for about half a second
        val chipShape = RoundedCornerShape(8.dp)
        val chipBorder = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
        val xColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
        phrases.forEach { p ->
            Row(
                Modifier
                    .heightIn(min = 32.dp)
                    .clip(chipShape)
                    .border(1.dp, chipBorder, chipShape)
                    .clickable { onChange(phrases - p) }
                    .padding(start = 12.dp, end = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(p, fontSize = 12.sp)
                Spacer(Modifier.width(6.dp))
                Text("×", fontSize = 14.sp, color = xColor)
            }
        }
        if (phrases.isEmpty()) Text("No phrases yet.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = input, onValueChange = { input = it; note = null },
            label = { Text("Add a word or a whole sentence", fontSize = 12.sp) }, singleLine = true,
            modifier = Modifier.weight(1f),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { add() })
        )
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = { add() }, enabled = input.isNotBlank()) { Text("Add", fontSize = 12.sp) }
    }
    note?.let { Text(it, fontSize = 12.sp, color = Color(0xFFF59E0B)) }
    // nothing is active until added: suggestions are offered, never applied by themselves
    val missing = defaults.map { J.normalize(it) }.filter { it !in phrases && it !in other }
    Row {
        if (missing.isNotEmpty()) TextButton(onClick = { onChange(phrases + missing); note = null }) { Text("Add suggestions (${missing.size})", fontSize = 12.sp) }
        if (phrases.isNotEmpty()) TextButton(onClick = { onChange(emptyList()); note = null }) { Text("Remove all", fontSize = 12.sp) }
    }
}

@Composable
private fun JCard(bg: Color, border: BorderStroke, title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = com.example.gemini.theme.AppColors.card,
        shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.5.dp,
        border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title.isNotBlank()) Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = com.example.gemini.theme.AppColors.onBackground)
            content()
        }
    }
}

@Composable
private fun JSwitch(title: String, subtitle: String?, checked: Boolean, enabledSwitch: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.Medium, color = com.example.gemini.theme.AppColors.onBackground)
            if (subtitle != null) Text(subtitle, fontSize = 12.sp, lineHeight = 16.sp, color = com.example.gemini.theme.AppColors.textSecondary)
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabledSwitch,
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

@Composable
private fun JChips(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            val isSel = selected == value
            Surface(
                onClick = { onSelect(value) },
                shape = RoundedCornerShape(12.dp),
                color = if (isSel) com.example.gemini.theme.AppColors.onBackground else com.example.gemini.theme.AppColors.fill,
                border = BorderStroke(0.8.dp, if (isSel) com.example.gemini.theme.AppColors.onBackground else com.example.gemini.theme.AppColors.border)
            ) {
                Text(
                    label,
                    fontSize = 12.sp,
                    fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSel) com.example.gemini.theme.AppColors.background else com.example.gemini.theme.AppColors.onBackground,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                )
            }
        }
    }
}

@Composable
private fun JField(label: String, value: String, secret: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, fontSize = 12.sp) },
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = com.example.gemini.theme.AppColors.onBackground,
            unfocusedBorderColor = com.example.gemini.theme.AppColors.border,
            focusedLabelColor = com.example.gemini.theme.AppColors.onBackground,
            cursorColor = com.example.gemini.theme.AppColors.onBackground
        ),
        modifier = Modifier.fillMaxWidth(),
        visualTransformation = if (secret) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None
    )
}

@Composable
private fun JSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String, onChange: (Float) -> Unit) {
    Column {
        Row {
            Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(shown, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
        }
        Slider(value = value.coerceIn(range), onValueChange = onChange, valueRange = range)
    }
}

@Composable
private fun JHint(text: String) {
    Text(text, fontSize = 11.5.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
}

@Composable
private fun JStep(title: String, subtitle: String, done: Boolean, button: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, fontSize = 12.sp, color = if (done) Color(0xFF22C55E) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
        }
        Spacer(Modifier.width(8.dp))
        if (done && button == "Allow") Text("✓", color = Color(0xFF22C55E), fontSize = 18.sp)
        else OutlinedButton(onClick = onClick) { Text(button, fontSize = 12.sp) }
    }
}

private data class SavedManagerTask(
    val id: String,
    val title: String,
    val agentName: String,
    val prompt: String,
    val scheduleText: String
)

private object AuraManagerTaskStore {
    private const val PREF = "aura_manager_tasks_v1"
    private const val KEY = "items"

    fun load(context: android.content.Context): List<SavedManagerTask> {
        val raw = context.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE).getString(KEY, "[]").orEmpty()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                SavedManagerTask(
                    id = o.optString("id"),
                    title = o.optString("title"),
                    agentName = o.optString("agentName"),
                    prompt = o.optString("prompt"),
                    scheduleText = o.optString("scheduleText")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun save(context: android.content.Context, list: List<SavedManagerTask>) {
        val arr = org.json.JSONArray()
        list.forEach { t ->
            arr.put(
                org.json.JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("agentName", t.agentName)
                    .put("prompt", t.prompt)
                    .put("scheduleText", t.scheduleText)
            )
        }
        context.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }
}

@Composable
private fun AuraManagerTasksCleanPanel(cardBg: Color, cardBorder: BorderStroke) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val availableAgents = remember {
        com.example.gemini.domain.model.AgentKind.entries.filter {
            !it.isLegacy && it != com.example.gemini.domain.model.AgentKind.ZCODE
        }
    }
    var tasks by remember { mutableStateOf(AuraManagerTaskStore.load(context)) }
    var selectedAgent by remember { mutableStateOf<com.example.gemini.domain.model.AgentKind?>(null) }
    var showAgentPicker by remember { mutableStateOf(false) }
    var editingTaskId by remember { mutableStateOf<String?>(null) }
    var promptDraft by remember { mutableStateOf("") }
    var scheduleDraft by remember { mutableStateOf("") }

    fun persist(next: List<SavedManagerTask>) {
        tasks = next
        AuraManagerTaskStore.save(context, next)
    }

    JCard(cardBg, cardBorder, "") {
        Text(
            "Pick your agent for task",
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(6.dp))
        Surface(
            onClick = { showAgentPicker = true },
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                selectedAgent?.let {
                    com.example.gemini.ui.agents.AgentMark(it, size = 26.dp)
                }
                Text(
                    text = selectedAgent?.label() ?: "Select an agent…",
                    fontSize = 14.sp,
                    fontWeight = if (selectedAgent != null) FontWeight.Medium else FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.Outlined.KeyboardArrowDown,
                    contentDescription = "Pick agent",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (selectedAgent != null) {
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = promptDraft,
                onValueChange = { promptDraft = it },
                placeholder = { Text("Describe your task and schedule time", fontSize = 13.sp) },
                minLines = 3,
                maxLines = 6,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = scheduleDraft,
                onValueChange = { scheduleDraft = it },
                placeholder = { Text("Schedule time (e.g. Daily 9:00 AM)", fontSize = 13.sp) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        selectedAgent = null
                        editingTaskId = null
                        promptDraft = ""
                        scheduleDraft = ""
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Cancel") }
                Button(
                    enabled = promptDraft.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF111111), contentColor = Color.White),
                    onClick = {
                        val ag = selectedAgent ?: return@Button
                        val cleanPrompt = promptDraft.trim()
                        val title = cleanPrompt.lineSequence().first().take(42).ifBlank { "Scheduled task" }
                        val item = SavedManagerTask(
                            id = editingTaskId ?: java.util.UUID.randomUUID().toString(),
                            title = title,
                            agentName = ag.name,
                            prompt = cleanPrompt,
                            scheduleText = scheduleDraft.trim().ifBlank { "Manual / On demand" }
                        )
                        val next = if (editingTaskId != null) {
                            tasks.map { if (it.id == editingTaskId) item else it }
                        } else {
                            listOf(item) + tasks
                        }
                        persist(next)
                        selectedAgent = null
                        editingTaskId = null
                        promptDraft = ""
                        scheduleDraft = ""
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(if (editingTaskId != null) "Update Task" else "Save Task") }
            }
        }
    }

    JCard(cardBg, cardBorder, "Active Tasks") {
        if (tasks.isEmpty()) {
            JHint("No active scheduled tasks yet. Pick an agent above to create one.")
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                tasks.forEach { task ->
                    val agent = com.example.gemini.domain.model.AgentKind.entries.firstOrNull { it.name == task.agentName }
                        ?: com.example.gemini.domain.model.AgentKind.AGY
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            com.example.gemini.ui.agents.AgentMark(agent, size = 30.dp)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(task.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${agent.label()} · ${task.scheduleText}",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(
                                onClick = {
                                    selectedAgent = agent
                                    editingTaskId = task.id
                                    promptDraft = task.prompt
                                    scheduleDraft = if (task.scheduleText == "Manual / On demand") "" else task.scheduleText
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(Icons.Outlined.Edit, contentDescription = "Edit task", modifier = Modifier.size(18.dp))
                            }
                            IconButton(
                                onClick = { persist(tasks.filterNot { it.id == task.id }) },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(Icons.Outlined.Delete, contentDescription = "Delete task", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAgentPicker) {
        AlertDialog(
            onDismissRequest = { showAgentPicker = false },
            title = { Text("Pick an agent", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    availableAgents.forEach { ag ->
                        Surface(
                            onClick = {
                                selectedAgent = ag
                                showAgentPicker = false
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                com.example.gemini.ui.agents.AgentMark(ag, size = 28.dp)
                                Text(ag.label(), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAgentPicker = false }) { Text("Cancel") } }
        )
    }
}
