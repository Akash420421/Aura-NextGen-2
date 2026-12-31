package com.example.gemini.ui.codex

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.codex.CodexChatBackend
import com.example.gemini.data.agent.codex.CodexLimitWindow
import com.example.gemini.data.agent.codex.CodexPreferences
import com.example.gemini.data.agent.codex.CodexState
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.components.CodexAccent
import com.example.gemini.ui.components.label
import kotlinx.coroutines.launch

/** The pages of Settings → Codex (each opens from the Codex row list). */
enum class CodexSettingsPage(val title: String, val subtitle: String) {
    ACCOUNT("Account", "Sign in with ChatGPT, or sign out"),
    USAGE("Usage limits", "How much of your plan's limits is used, and when they reset"),
    PROVIDERS("Custom providers", "Other OpenAI-compatible APIs (Sail, OpenRouter, local servers) for Intelligent chats"),
    PERMISSIONS("Permissions", "What Intelligent mode asks before acting in new chats"),
    MCP("MCP servers", "Tools Intelligent mode can call: presets and your own servers"),
    PLUGINS("Plugins", "Install plugins from Codex' catalog or any GitHub marketplace"),
    SKILLS("Skills", "Add skills from GitHub, update or remove them"),
    SERVER("Check updates", "Version, updates and restart")
}

/** Settings → Codex: one row per page, each with its current state. */
@Composable
fun CodexSettingsGroup(backend: CodexChatBackend, cardBg: Color, onOpen: (CodexSettingsPage) -> Unit) {
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val account by backend.account.collectAsState()
    val limits by backend.rateLimits.collectAsState()
    val mode by backend.prefs.permissionMode.collectAsState()
    val providers by backend.providers.collectAsState()
    val cachedMcp by backend.mcpServers.collectAsState()
    var mcp by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) {
        backend.refreshStatus()
        backend.mcpServerNames().onSuccess { mcp = it.size }
    }
    val mcpCount = mcp ?: cachedMcp.size.takeIf { it > 0 }
    fun row(page: CodexSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, valueColor: Color? = null) =
        com.example.gemini.ui.settings.SettingsRowItem(icon, com.example.gemini.ui.icons.AuraIcons.Ink, page.title, value, valueColor) { onOpen(page) }
    val ready = state == CodexState.READY
    com.example.gemini.ui.settings.SettingsCategorizedList(
        cardBg = com.example.gemini.theme.AppColors.card,
        categories = listOf(
            com.example.gemini.ui.settings.SettingsCategoryGroup(
                title = "Account",
                items = listOf(
                    row(CodexSettingsPage.SERVER, com.example.gemini.ui.icons.AuraIcons.Servers,
                        if (state == CodexState.NOT_INSTALLED) state.label else status?.version ?: state.label,
                        if (state == CodexState.NOT_INSTALLED || state == CodexState.ERROR || state == CodexState.OFFLINE) MaterialTheme.colorScheme.error else CodexAccent),
                    row(CodexSettingsPage.ACCOUNT, com.example.gemini.ui.icons.AuraIcons.User,
                        if (account != null) account?.plan?.replaceFirstChar { it.uppercase() }?.let { "$it plan" } ?: "Signed in" else state.label,
                        if (ready) CodexAccent else MaterialTheme.colorScheme.error),
                    row(CodexSettingsPage.USAGE, com.example.gemini.ui.icons.AuraIcons.BarChart, limits?.primary?.let { "${it.usedPercent.toInt()}% used" }),
                    row(CodexSettingsPage.PROVIDERS, com.example.gemini.ui.icons.AuraIcons.Cloud,
                        providers.size.takeIf { it > 0 }?.let { if (it == 1) "1 provider" else "$it providers" })
                )
            ),
            com.example.gemini.ui.settings.SettingsCategoryGroup(
                title = "Workspace & tools",
                items = listOf(
                    row(CodexSettingsPage.PERMISSIONS, com.example.gemini.ui.icons.AuraIcons.Tune, codexModeLabel(mode)),
                    row(CodexSettingsPage.SKILLS, Icons.Outlined.Psychology),
                    row(CodexSettingsPage.PLUGINS, com.example.gemini.ui.icons.AuraIcons.Plugin),
                    row(CodexSettingsPage.MCP, com.example.gemini.ui.icons.AuraIcons.Connectors, mcpCount?.takeIf { it > 0 }?.let { "$it servers" })
                )
            )
        )
    )
}

/** One page of Settings → Codex. */
@Composable
fun CodexSettingsScreen(
    backend: CodexChatBackend,
    page: CodexSettingsPage = CodexSettingsPage.ACCOUNT,
    onOpenRea: () -> Unit = {},
    onOpenReaGroups: () -> Unit = {}
) {
    if (page == CodexSettingsPage.MCP) {
        CodexMcpPage(backend, onOpenRea, onOpenReaGroups)
        return
    }
    if (page == CodexSettingsPage.PLUGINS) {
        CodexPluginsPage(backend)
        return
    }
    if (page == CodexSettingsPage.PROVIDERS) {
        CodexProvidersPage(backend)
        return
    }
    if (page == CodexSettingsPage.SKILLS) {
        CodexSkillsPage(backend)
        return
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val account by backend.account.collectAsState()
    val limits by backend.rateLimits.collectAsState()
    val login by backend.login.collectAsState()
    val mode by backend.prefs.permissionMode.collectAsState()
    val job by backend.cliJob.collectAsState()
    val jobRunning = job?.running == true
    var loading by remember { mutableStateOf(false) }
    var restarting by remember { mutableStateOf(false) }
    val remote = com.example.gemini.data.preferences.AuthPreferences.currentRemoteMode

    suspend fun reload() {
        loading = true
        backend.refreshStatus()
        loading = false
    }
    LaunchedEffect(Unit) {
        backend.refreshCliJob()
        reload()
    }
    LaunchedEffect(jobRunning) { if (!jobRunning && job != null) reload() }

    fun open(url: String) = runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // ---- account
        if (page == CodexSettingsPage.ACCOUNT) ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                com.example.gemini.ui.agents.AgentMark(AgentKind.CODEX, size = 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Codex", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text(
                        when {
                            account != null -> listOfNotNull(account?.email, account?.plan?.replaceFirstChar { it.uppercase() }?.let { "$it plan" }).joinToString(" · ").ifBlank { "Signed in" }
                            else -> state.label
                        },
                        fontSize = 12.sp,
                        color = if (state == CodexState.READY) CodexAccent else MaterialTheme.colorScheme.error
                    )
                }
                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else IconButton(onClick = { scope.launch { reload() } }) { Icon(Icons.Outlined.Refresh, "Refresh") }
            }
            val l = login
            when {
                l != null -> {
                    Spacer(Modifier.height(10.dp))
                    if (l.code != null) {
                        Text("Open the link, sign in with your ChatGPT account and enter this code:", fontSize = 12.5.sp, lineHeight = 17.sp)
                        SelectionContainer {
                            Text(l.code, fontSize = 26.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = CodexAccent,
                                modifier = Modifier.padding(vertical = 8.dp))
                        }
                    } else {
                        Text("Sign in with your ChatGPT account. Aura Browser finishes login and returns you automatically.", fontSize = 12.5.sp, lineHeight = 17.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            if (l.code != null) {
                                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("Code", l.code))
                            }
                            com.example.gemini.data.live.ChatContextBridge.openOAuthUrlInApp(l.url) {
                                scope.launch { backend.refreshAccount() }
                                backend.refreshModels()
                                com.example.gemini.ui.components.AppToastHelper.showToast("Signed in to ChatGPT", com.example.gemini.ui.components.ChatToastType.SUCCESS)
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = CodexAccent, contentColor = Color.White),
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text(if (l.code != null) "Copy code & sign in inside Aura" else "Sign in with ChatGPT (In-App)") }
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { open(l.url) }, shape = RoundedCornerShape(12.dp)) { Text("Open external browser") }
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { backend.cancelLogin() }) { Text("Cancel") }
                    }
                    Text(l.url, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                }
                state == CodexState.NOT_INSTALLED || state == CodexState.ERROR || state == CodexState.OFFLINE -> {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (state == CodexState.NOT_INSTALLED)
                            "Intelligent CLI is not installed yet. Tap below to download OpenAI's official Linux build directly into your local workspace, then sign in with your ChatGPT account."
                        else status?.error ?: "Intelligent server is not ready yet.",
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = {
                                if (state == CodexState.NOT_INSTALLED) backend.startCliJob("install")
                                else scope.launch { reload() }
                            },
                            enabled = !jobRunning,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = CodexAccent, contentColor = Color.White)
                        ) {
                            Text(
                                when {
                                    jobRunning -> "Installing Codex…"
                                    state == CodexState.NOT_INSTALLED -> "Install Codex"
                                    else -> "Retry Connection"
                                }
                            )
                        }
                        if (jobRunning) {
                            Spacer(Modifier.width(10.dp))
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = CodexAccent)
                        }
                    }
                    job?.let { j ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            j.log.trim().lines().takeLast(8).joinToString("\n"),
                            fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp,
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)).padding(8.dp)
                        )
                    }
                }
                state == CodexState.SIGNED_OUT -> {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Sign in with your ChatGPT account (Free, Plus, Pro, Business) to unlock GPT / Codex models directly here.",
                        fontSize = 12.5.sp, lineHeight = 17.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { backend.startLogin(deviceCode = remote) },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = CodexAccent, contentColor = Color.White),
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text("Sign in with ChatGPT") }
                    if (!remote) {
                        TextButton(onClick = { backend.startLogin(deviceCode = true) }, modifier = Modifier.padding(top = 2.dp)) {
                            Text("Or sign in with one-time Device Code")
                        }
                    }
                    Text(
                        if (remote) "The server is remote: you get a code to enter on the sign-in page."
                        else "Use Device Code if browser loopback redirects don't return on your device.",
                        fontSize = 11.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                account != null -> {
                    Spacer(Modifier.height(8.dp))
                    var confirmSignOut by remember { mutableStateOf(false) }
                    OutlinedButton(onClick = { confirmSignOut = true }, shape = RoundedCornerShape(12.dp)) { Text("Sign out") }
                    if (confirmSignOut) {
                        com.example.gemini.ui.agents.ConfirmSignOutDialog(
                            AgentKind.CODEX.label(), account?.email,
                            onConfirm = { backend.logout() }, onDismiss = { confirmSignOut = false }
                        )
                    }
                }
            }
        }

        // ---- usage
        if (page == CodexSettingsPage.USAGE) {
            LaunchedEffect(Unit) { backend.refreshRateLimits() }
            ClaudeCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Usage limits", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        (limits?.plan ?: account?.plan)?.let {
                            Text("${it.replaceFirstChar { c -> c.uppercase() }} plan · every Codex model counts toward the same limits",
                                fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        }
                    }
                    IconButton(onClick = { scope.launch { backend.refreshRateLimits() } }) { Icon(Icons.Outlined.Refresh, "Refresh") }
                }
                Spacer(Modifier.height(8.dp))
                val lim = limits
                when {
                    lim == null -> Text(
                        if (state == CodexState.READY) "No usage information yet." else "Sign in to Codex to see your limits.",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                    lim.primary == null && lim.secondary == null -> Text("No limits reported for this account.", fontSize = 12.sp)
                    else -> {
                        lim.primary?.let { LimitRow(it) }
                        lim.secondary?.let { Spacer(Modifier.height(10.dp)); LimitRow(it) }
                    }
                }
            }
        }

        // ---- approvals for new chats
        if (page == CodexSettingsPage.PERMISSIONS) ClaudeCard {
            Text("Approvals", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text("What Codex asks before acting. Each chat can change it from the chip above the message box.",
                fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            Spacer(Modifier.height(8.dp))
            CodexPreferences.MODES.forEach { m ->
                com.example.gemini.ui.claude.PickerOption(
                    title = codexModeLabel(m),
                    description = codexModeDescription(m),
                    color = codexModeColor(m),
                    selected = m == mode,
                    icon = codexModeIcon(m),
                    onClick = { backend.setPermissionMode(m) }
                )
                Spacer(Modifier.height(6.dp))
            }
        }

        // ---- server
        if (page == CodexSettingsPage.SERVER) ClaudeCard {
            Text("Server & install", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(
                listOfNotNull(status?.version?.let { "Codex $it" }, if (status?.running == true) "running" else if (status?.installed == true) "starts when needed" else null)
                    .joinToString(" · ").ifBlank { state.label },
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
            status?.binary?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
            }
            if (state == CodexState.NOT_INSTALLED) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Engine is not installed yet. Tap below to download and configure automatically.",
                    fontSize = 12.5.sp, lineHeight = 17.sp
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state == CodexState.NOT_INSTALLED) {
                    Button(
                        onClick = { backend.startCliJob("install") },
                        enabled = !jobRunning,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = CodexAccent, contentColor = Color.White)
                    ) { Text(if (jobRunning) "Installing…" else "Install Codex") }
                } else {
                    OutlinedButton(onClick = { backend.startCliJob("update") }, enabled = !jobRunning, shape = RoundedCornerShape(12.dp)) {
                        Text(if (jobRunning) "Checking…" else "Check for updates")
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            restarting = true
                            backend.restartServer { err ->
                                restarting = false
                                com.example.gemini.ui.components.AppToastHelper.showToast(
                                    err?.let { "Restart failed: $it" } ?: "Intelligent engine restarted",
                                    if (err == null) com.example.gemini.ui.components.ChatToastType.SUCCESS else com.example.gemini.ui.components.ChatToastType.ERROR
                                )
                            }
                        },
                        enabled = !restarting && !jobRunning,
                        shape = RoundedCornerShape(12.dp)
                    ) { Text(if (restarting) "Restarting…" else "Restart") }
                }
                if (jobRunning || restarting) {
                    Spacer(Modifier.width(10.dp))
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = CodexAccent)
                }
            }
            job?.let { j ->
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
                Text(
                    j.log.trim().lines().takeLast(14).joinToString("\n"),
                    fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)).padding(8.dp)
                )
                if (!j.running && j.exit_code != 0) {
                    val manualCmd = "mkdir -p ~/.local/bin && curl -L -o /tmp/codex.tgz https://github.com/openai/codex/releases/download/rust-v0.174.0/codex-aarch64-unknown-linux-musl.tar.gz && tar -xzf /tmp/codex.tgz -C ~/.local/bin && mv ~/.local/bin/codex-aarch64-unknown-linux-musl ~/.local/bin/codex && chmod +x ~/.local/bin/codex"
                    TextButton(
                        onClick = {
                            val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("Codex install command", manualCmd))
                            com.example.gemini.ui.components.AppToastHelper.showToast("Manual install command copied", com.example.gemini.ui.components.ChatToastType.INFO)
                        },
                        modifier = Modifier.padding(top = 2.dp)
                    ) {
                        Text("Copy manual install command", fontSize = 12.sp)
                    }
                }
            }
            Text(
                "Restarting ends replies currently running; chat history and sign-in stay saved.",
                fontSize = 11.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.padding(top = 8.dp)
            )
            (status?.code_mode_host_error ?: status?.warning)
                ?.takeIf { status?.installed == true && status?.code_mode_host_ready == false }
                ?.let { hostErr ->
                    Spacer(Modifier.height(6.dp))
                    Text(hostErr, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
            status?.error?.takeIf { state != CodexState.READY }?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, maxLines = 5, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun LimitRow(w: CodexLimitWindow) {
    val used = (w.usedPercent / 100.0).coerceIn(0.0, 1.0).toFloat()
    val window = w.windowMinutes?.let { m ->
        when {
            m >= 60 * 24 * 7 && m % (60 * 24) == 0L -> "${m / (60 * 24)}-day limit"
            m >= 60 * 24 -> "${m / (60 * 24)}-day limit"
            m >= 60 -> "${m / 60}-hour limit"
            else -> "$m-minute limit"
        }
    } ?: "Limit"
    val resets = w.resetsAt?.let { s ->
        val left = s * 1000 - System.currentTimeMillis()
        if (left <= 0) "resets now" else {
            val h = left / 3_600_000
            if (h >= 48) "resets in ${h / 24} days" else if (h >= 1) "resets in $h h" else "resets in ${left / 60_000} min"
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(window, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Text("${w.usedPercent.toInt()}% used", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
    }
    Spacer(Modifier.height(4.dp))
    LinearProgressIndicator(
        progress = { used },
        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
        color = if (used >= 0.9f) MaterialTheme.colorScheme.error else CodexAccent,
        trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    )
    resets?.let { Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f), modifier = Modifier.padding(top = 3.dp)) }
}
