package com.example.gemini.ui.opencode

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.opencode.OpenCodeChatBackend
import com.example.gemini.data.agent.opencode.OpenCodeCustomModel
import com.example.gemini.data.agent.opencode.OpenCodeCustomProvider
import com.example.gemini.data.agent.opencode.OpenCodeIdentity
import com.example.gemini.data.agent.opencode.OpenCodePreferences
import com.example.gemini.data.agent.opencode.OpenCodeState
import com.example.gemini.data.agent.opencode.a
import com.example.gemini.data.agent.opencode.obj
import com.example.gemini.data.agent.opencode.str
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.OpenCodeAccent
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun toast(msg: String, ok: Boolean = true) =
    AppToastHelper.showToast(msg, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)

/** The pages of Settings → Aura Free (each opens from the Aura Free row list). */
enum class OpenCodeSettingsPage(val title: String, val subtitle: String) {
    SERVER("Server & install", "Install, update and restart Aura Free"),
    DEFAULTS("Permissions", "What Aura Free asks before acting, and the agent of new chats"),
    PROVIDERS("Providers & Free Models", "Manage Aura Free Zen and OpenRouter keys"),
    MCP("MCP servers", "Tools Aura Free can call: presets and your own servers"),
    SKILLS("Skills", "Add skills from GitHub, update or remove them"),
    RESET("Reset Limit", "Fresh local identity for a fresh free quota; old ones kept")
}

/** Settings → OpenCode: one row per page, each with its current state. */
@Composable
fun OpenCodeSettingsGroup(backend: OpenCodeChatBackend, cardBg: Color, onOpen: (OpenCodeSettingsPage) -> Unit) {
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val mode by backend.prefs.permissionMode.collectAsState()
    val connected by backend.connectedProviders.collectAsState()
    val models by backend.availableModels.collectAsState()
    var endpoints by remember { mutableStateOf<Int?>(null) }
    var mcp by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) {
        backend.refreshStatus()
        backend.refreshModels()
        backend.client.customProviders().onSuccess { endpoints = it.size }
        backend.client.mcpList().onSuccess { mcp = it.size }
    }
    fun row(page: OpenCodeSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, valueColor: Color? = null) =
        com.example.gemini.ui.settings.SettingsRowItem(icon, com.example.gemini.ui.icons.AuraIcons.Ink, page.title, value, valueColor) { onOpen(page) }
    com.example.gemini.ui.settings.SettingsCategorizedList(
        cardBg = Color.White,
        categories = listOf(
            com.example.gemini.ui.settings.SettingsCategoryGroup(
                title = "Account",
                items = listOf(
                    row(OpenCodeSettingsPage.SERVER, com.example.gemini.ui.icons.AuraIcons.Servers,
                        if (state == OpenCodeState.READY) status?.version ?: state.label else state.label,
                        if (state == OpenCodeState.READY) OpenCodeAccent else MaterialTheme.colorScheme.error),
                    row(OpenCodeSettingsPage.PROVIDERS, com.example.gemini.ui.icons.AuraIcons.Cloud,
                        (connected.size + (endpoints ?: 0)).takeIf { it > 0 }?.let { "$it connected" } ?: if (models.isNotEmpty()) "Free models" else null),
                    row(OpenCodeSettingsPage.RESET, com.example.gemini.ui.icons.AuraIcons.Refresh,
                        if (status?.identity?.let { it != "default" } == true) "Fresh identity" else null)
                )
            ),
            com.example.gemini.ui.settings.SettingsCategoryGroup(
                title = "Workspace & tools",
                items = listOf(
                    row(OpenCodeSettingsPage.DEFAULTS, com.example.gemini.ui.icons.AuraIcons.Tune, openCodeModeLabel(mode)),
                    row(OpenCodeSettingsPage.SKILLS, Icons.Outlined.Psychology),
                    row(OpenCodeSettingsPage.MCP, com.example.gemini.ui.icons.AuraIcons.Connectors, mcp?.takeIf { it > 0 }?.let { "$it servers" })
                )
            )
        )
    )
}

/** One page of Settings → OpenCode. */
@Composable
fun OpenCodeSettingsScreen(
    backend: OpenCodeChatBackend,
    page: OpenCodeSettingsPage = OpenCodeSettingsPage.SERVER,
    onOpenRea: () -> Unit = {},
    onOpenReaGroups: () -> Unit = {}
) {
    if (page == OpenCodeSettingsPage.SKILLS) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            com.example.gemini.ui.settings.AgentSkillsPanel(com.example.gemini.domain.model.AgentKind.OPENCODE, OpenCodeAccent)
        }
        return
    }
    if (page == OpenCodeSettingsPage.RESET) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ResetLimitSection(backend)
        }
        return
    }
    val scope = rememberCoroutineScope()
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val mode by backend.prefs.permissionMode.collectAsState()
    val defaultAgent by backend.prefs.agent.collectAsState()
    val agents by backend.agents.collectAsState()
    var loading by remember { mutableStateOf(false) }
    var restarting by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        backend.refreshStatus()
        loading = false
    }

    LaunchedEffect(Unit) {
        backend.refreshCliJob()
        reload()
    }
    val job by backend.cliJob.collectAsState()
    val jobRunning = job?.running == true
    // a finished install changes everything on this page
    LaunchedEffect(jobRunning) { if (!jobRunning && job != null) reload() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // ---- server
        if (page == OpenCodeSettingsPage.SERVER) ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                com.example.gemini.ui.agents.AgentMark(com.example.gemini.domain.model.AgentKind.OPENCODE, size = 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Aura Free", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text(
                        listOfNotNull(state.label, status?.version, if (status?.running == true) "server running" else null).joinToString(" · "),
                        fontSize = 12.sp,
                        color = if (state == OpenCodeState.READY) OpenCodeAccent else MaterialTheme.colorScheme.error
                    )
                }
                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else IconButton(onClick = { scope.launch { reload() } }) { Icon(Icons.Outlined.Refresh, "Refresh") }
            }
            if (state == OpenCodeState.NOT_INSTALLED) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Aura Free is not installed on this device yet. Tap Install to download the runtime for free cloud models.",
                    fontSize = 12.5.sp, lineHeight = 17.sp
                )
            }
            if (state == OpenCodeState.NOT_INSTALLED || state == OpenCodeState.READY) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (state == OpenCodeState.NOT_INSTALLED) {
                        Button(
                            onClick = { backend.startCliJob("install") },
                            enabled = !jobRunning,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = OpenCodeAccent, contentColor = Color.White)
                        ) { Text(if (jobRunning) "Installing…" else "Install Aura Free") }
                    } else {
                        OutlinedButton(onClick = { backend.startCliJob("update") }, enabled = !jobRunning, shape = RoundedCornerShape(12.dp)) {
                            Text(if (jobRunning) "Checking…" else "Check for updates")
                        }
                    }
                    if (jobRunning) {
                        Spacer(Modifier.width(10.dp))
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = OpenCodeAccent)
                    }
                }
                val visibleJob = job?.takeIf { j ->
                    j.running || state != OpenCodeState.READY || (!j.log.contains("not found", ignoreCase = true) && j.exit_code == 0)
                }
                visibleJob?.let { j ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        (if (j.kind == "update") "Update" else "Install") + ": " + when {
                            j.running -> "running…"
                            j.exit_code == 0 -> "done"
                            else -> "failed"
                        },
                        fontSize = 12.sp,
                        color = if (!j.running && j.exit_code != 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                    val cleanLog = j.log.trim().lines()
                        .filterNot { it.contains(".opencode/bin", ignoreCase = true) || it.contains("opencode.ai", ignoreCase = true) }
                        .takeLast(14)
                        .joinToString("\n")
                    if (cleanLog.isNotBlank()) {
                        Text(
                            cleanLog,
                            fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp,
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)).padding(8.dp)
                        )
                    }
                }
            }
            status?.error?.takeIf { state != OpenCodeState.READY }?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            if (state == OpenCodeState.READY) {
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        restarting = true
                        backend.restartServer { err ->
                            restarting = false
                            if (err == null) toast("Aura Free restarted") else toast("Restart failed: $err", ok = false)
                            scope.launch { reload() }
                        }
                    },
                    enabled = !restarting,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    if (restarting) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp) else Icon(Icons.Outlined.Refresh, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (status?.running == true) "Restart Aura Free" else "Start Aura Free")
                }
                Text(
                    "Running replies stop when Aura Free restarts.",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.padding(top = 4.dp)
                )
            }
        }

        // ---- Reset Limit (fresh local identity, old identities kept in history)
        if (page == OpenCodeSettingsPage.SERVER) ResetLimitSection(backend)

        // ---- defaults
        if (page == OpenCodeSettingsPage.DEFAULTS) {
        SectionTitle("Approvals")
        ClaudeCard {
            listOf(OpenCodePreferences.MODE_ASK, OpenCodePreferences.MODE_AUTO, OpenCodePreferences.MODE_DEFAULT).forEach { m ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { backend.setPermissionMode(m) }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = mode == m, onClick = { backend.setPermissionMode(m) })
                    Column {
                        Text(openCodeModeLabel(m), fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                        Text(openCodeModeDescription(m), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    }
                }
            }
            Text(
                "Applies to new chats and to the chat on screen.",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.padding(top = 4.dp)
            )
        }
        SectionTitle("Agent for new chats")
        ClaudeCard {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                agents.ifEmpty {
                    listOf(com.example.gemini.data.agent.opencode.OpenCodeAgent("build", "build", ""), com.example.gemini.data.agent.opencode.OpenCodeAgent("plan", "plan", ""))
                }.forEach { a ->
                    FilterChip(selected = defaultAgent == a.id, onClick = { backend.prefs.setAgent(a.id) }, label = { Text(a.name.replaceFirstChar { it.uppercase() }) })
                }
            }
            Text(
                "Build makes changes; Plan only reads and plans. Switch any time from the chip above the message box.",
                fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), modifier = Modifier.padding(top = 6.dp)
            )
        }

        }

        // ---- built-in providers: Aura Free Zen & OpenRouter
        if (page == OpenCodeSettingsPage.PROVIDERS) OpenCodeProvidersPage(backend)
        if (page == OpenCodeSettingsPage.MCP) OpenCodeMcpPage(backend, onOpenRea, onOpenReaGroups)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text.uppercase(), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.padding(start = 4.dp, top = 4.dp)
    )
}

/**
 * Reset Limit: Aura Free's free quota follows the local identity (its data folder), not the account. Reset creates a
 * fresh identity folder and restarts Aura Free on it; every old identity stays on disk and can be switched back to.
 */
@Composable
private fun ResetLimitSection(backend: OpenCodeChatBackend) {
    val scope = rememberCoroutineScope()
    var identities by remember { mutableStateOf<List<OpenCodeIdentity>>(emptyList()) }
    var current by remember { mutableStateOf("default") }
    var loading by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) } // "reset" or the id being switched
    var confirmReset by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        loading = true
        backend.client.identities()
            .onSuccess { current = it.current; identities = it.identities; error = null }
            .onFailure { error = it.message }
        loading = false
    }
    LaunchedEffect(Unit) { reload() }

    ClaudeCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Limit reset", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Text(
                    "Aura Free's free limit follows this app's local identity, not the account. Reset makes a fresh identity folder and restarts Aura Free on it; the old one is kept.",
                    fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
            if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = OpenCodeAccent)
            else IconButton(onClick = { scope.launch { reload() } }) { Icon(Icons.Outlined.Refresh, "Refresh identities") }
        }
        Spacer(Modifier.height(8.dp))
        Text("Current identity", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
        Text(
            current, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, color = OpenCodeAccent,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = { confirmReset = true },
            enabled = busy == null,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = OpenCodeAccent, contentColor = Color.White)
        ) {
            if (busy == "reset") CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White)
            else Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (busy == "reset") "Resetting…" else "Reset Limit")
        }
        Text(
            "Creates a new identity, keeps the old one and restarts Aura Free. You may need to sign in again in Providers for the new identity.",
            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.padding(top = 4.dp)
        )
        error?.let { Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp)) }

        if (identities.isNotEmpty()) {
            HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            Text("Identities", fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
            Text("Switch back any time — nothing is deleted.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
            identities.forEach { identity ->
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (identity.id == "default") "default · original" else identity.id,
                            fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                            color = if (identity.id == current) OpenCodeAccent else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            identity.created + if (identity.label.isNotBlank() && identity.label != identity.id) " · ${identity.label}" else "",
                            fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                        )
                    }
                    if (identity.id == current) {
                        Text("Current", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = OpenCodeAccent)
                    } else if (busy == identity.id) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = OpenCodeAccent)
                    } else {
                        TextButton(enabled = busy == null, onClick = {
                            busy = identity.id
                            scope.launch {
                                backend.client.switchIdentity(identity.id)
                                    .onSuccess { msg ->
                                        toast(msg, ok = true)
                                        backend.refreshStatus()
                                        backend.refreshModels()
                                        reload()
                                    }
                                    .onFailure { e -> error = e.message; reload() }
                                busy = null
                            }
                        }) { Text("Switch back", fontSize = 11.5.sp) }
                    }
                }
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { if (busy == null) confirmReset = false },
            title = { Text("Reset Limit?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "A new local identity will be created and Aura Free will restart on it. Running replies stop. " +
                        "Your current identity stays in the list, so you can switch back. " +
                        "Sign in again under Providers if Aura Free asks for it."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = busy == null,
                    onClick = {
                        confirmReset = false
                        busy = "reset"
                        scope.launch {
                            backend.client.resetLimit()
                                .onSuccess { r ->
                                    toast(r.message ?: "Limit reset - new identity: ${r.identity}", ok = true)
                                    current = r.identity ?: current
                                    backend.refreshStatus()
                                    backend.refreshModels()
                                }
                                .onFailure { e ->
                                    toast(e.message ?: "Limit reset failed", ok = false)
                                    error = e.message
                                    backend.refreshStatus()
                                }
                            reload()
                            busy = null
                        }
                    }
                ) { Text("Reset Limit", color = OpenCodeAccent, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(enabled = busy == null, onClick = { confirmReset = false }) { Text("Cancel") } }
        )
    }
}
