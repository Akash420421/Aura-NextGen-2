package com.example.gemini.ui.dsh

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.dsh.DshChatBackend
import com.example.gemini.data.agent.dsh.DshState
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.components.DshAccent
import kotlinx.coroutines.launch
import com.example.gemini.ui.settings.SettingsSection
import com.example.gemini.ui.settings.search.searchableSetting
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import com.example.gemini.ui.components.mergedIntoRow
import com.example.gemini.ui.components.toggleRowSemantics
import androidx.compose.ui.semantics.Role

/** The pages of Settings → DeepSeek Harness (each opens from its row list). */
enum class DshSettingsPage(private val titleText: () -> String, private val subtitleText: () -> String) {
    SERVER({ "Install & server" }, { "Install, update or remove dsh; start, stop, logs" }),
    PROVIDERS({ "Providers & models" }, { "API keys, your own endpoints, the default model" }),
    MCP({ "MCP servers" }, { "Tools every DeepSeek Harness chat can call" }),
    PLUGINS({ "Plugins" }, { "dsh's own plugins from npm or GitHub" }),
    SKILLS({ "Skills" }, { "Add skills from GitHub, update or turn them off" }),
    BROWSER({ "Browser access" }, { "dsh's web page for the same chats" }),
    PERMISSIONS({ "Permissions" }, { "What dsh may do on this device" });
    val title: String get() = titleText()
    val subtitle: String get() = subtitleText()
}

/** Settings → DeepSeek Harness: one row per page, each with its current state. */
@Composable
fun DshSettingsGroup(backend: DshChatBackend, cardBg: Color, onOpen: (DshSettingsPage) -> Unit) {
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val config by backend.settings.config.collectAsState()
    val approvals by backend.approvals.collectAsState()
    LaunchedEffect(Unit) {
        backend.refreshStatus()
        backend.settings.load()
        backend.refreshApprovals()
    }
    fun row(page: DshSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, valueColor: Color? = null) =
        com.example.gemini.ui.settings.SettingsRowItem(icon, DshAccent, page.title, value, valueColor) { onOpen(page) }
    val c = config
    val keys = c?.let { cfg -> cfg.providers.count { cfg.hasKey(it.id) } + cfg.custom_providers.size } ?: 0
    com.example.gemini.ui.settings.SettingsRowList(
        cardBg = cardBg,
        groups = listOf(
            listOf(
                row(DshSettingsPage.SERVER, Icons.Outlined.Dns,
                    if (state == DshState.READY) listOfNotNull(status?.version?.ifBlank { null }, if (status?.running == true) "running" else null).joinToString(" · ").ifBlank { state.label }
                    else state.label,
                    if (state == DshState.READY) DshAccent else MaterialTheme.colorScheme.error),
                row(DshSettingsPage.PROVIDERS, Icons.Outlined.Cloud, if (keys > 0) "$keys set up" else "No key yet",
                    if (keys > 0) null else com.example.gemini.theme.AppColors.warning)
            ),
            listOf(
                row(DshSettingsPage.MCP, Icons.Outlined.Hub, c?.mcp?.count { !it.disabled }?.takeIf { it > 0 }?.let { "$it on" }),
                row(DshSettingsPage.PLUGINS, Icons.Outlined.Extension),
                row(DshSettingsPage.SKILLS, Icons.Outlined.Psychology),
                row(DshSettingsPage.BROWSER, Icons.Outlined.Language, if (c?.web == true) "On" else "Off"),
                row(DshSettingsPage.PERMISSIONS, Icons.Outlined.WarningAmber, com.example.gemini.ui.dsh.dshApprovalLabel(approvals.default),
                    if (approvals.default == com.example.gemini.data.agent.dsh.DshApprovals.FULL) com.example.gemini.theme.AppColors.warning else null)
            )
        )
    )
}

/** One page of Settings → DeepSeek Harness. */
@Composable
fun DshSettingsScreen(
    backend: DshChatBackend,
    page: DshSettingsPage = DshSettingsPage.SERVER,
    onOpenRea: () -> Unit = {},
    onOpenReaGroups: () -> Unit = {}
) {
    when (page) {
        DshSettingsPage.PROVIDERS -> DshProvidersPage(backend)
        DshSettingsPage.MCP -> DshMcpPage(backend, onOpenRea, onOpenReaGroups)
        DshSettingsPage.PLUGINS -> DshPluginsPage(backend)
        DshSettingsPage.SKILLS -> Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // ~/.dsh/skills, which dsh watches: a skill added or turned off applies without a restart
            com.example.gemini.ui.settings.AgentSkillsPanel(com.example.gemini.domain.model.AgentKind.DSH, DshAccent)
        }
        DshSettingsPage.SERVER -> DshServerPage(backend)
        DshSettingsPage.BROWSER -> DshBrowserPage(backend)
        DshSettingsPage.PERMISSIONS -> DshPermissionsPage(backend)
    }
}

private fun gb(bytes: Long): String = if (bytes <= 0) "?" else String.format(java.util.Locale.US, "%.1f GB", bytes / 1_000_000_000.0)

@Composable
private fun Muted(text: String, modifier: Modifier = Modifier) =
    Text(text, fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), modifier = modifier)

/** Install / update / remove, the running process, its log. */
@Composable
private fun DshServerPage(backend: DshChatBackend) {
    val scope = rememberCoroutineScope()
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val job by backend.cliJob.collectAsState()
    val config by backend.settings.config.collectAsState()
    val jobRunning = job?.running == true
    var loading by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var confirmInstall by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    var deleteSettings by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        backend.refreshStatus()
        backend.settings.load()
        loading = false
    }
    LaunchedEffect(Unit) {
        backend.refreshCliJob()
        reload()
    }
    LaunchedEffect(jobRunning) { if (!jobRunning && job != null) reload() }
    fun done(okText: String): (String?) -> Unit = { err ->
        busy = false
        com.example.gemini.ui.components.AppToastHelper.showToast(err ?: okText,
            if (err == null) com.example.gemini.ui.components.ChatToastType.SUCCESS else com.example.gemini.ui.components.ChatToastType.ERROR)
        scope.launch { reload() }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        val st = status
        ClaudeCard(Modifier.searchableSetting(
            SettingsSection.DSH_PAGE, "DeepSeek Harness", hint = "Restarting or stopping ends replies that are running.",
            keywords = "install update restart stop version", page = "SERVER"
        )) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                com.example.gemini.ui.agents.AgentMark(com.example.gemini.domain.model.AgentKind.DSH, size = 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("DeepSeek Harness", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text(
                        when {
                            st?.installed == true -> listOfNotNull(
                                st.version.ifBlank { null }?.let { "dsh $it" },
                                when {
                                    st.starting -> "starting…"
                                    st.running -> "running"
                                    else -> "starts when needed"
                                }
                            ).joinToString(" · ")
                            else -> state.label
                        },
                        fontSize = 12.sp, color = if (state == DshState.READY) DshAccent else MaterialTheme.colorScheme.error
                    )
                }
                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else IconButton(onClick = { scope.launch { reload() } }) { Icon(Icons.Outlined.Refresh, "Refresh") }
            }
            st?.custom_bin?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
                Muted("The server runs this dsh (--dsh-bin): install and update it yourself.")
            }
            if (st != null && st.installed && st.update_available) {
                Spacer(Modifier.height(6.dp))
                Text("The app's tested version is ${st.pinned_version}: update to use it.", fontSize = 12.5.sp, color = com.example.gemini.theme.AppColors.warning)
            }
            if (st != null && !st.installed) {
                Spacer(Modifier.height(8.dp))
                val pinned = st.pinned_version.ifBlank { "?" }
                val size = gb(st.install_size_bytes.takeIf { it > 0 } ?: 700_000_000L)
                Text(
                    "DeepSeek Harness is not installed. The server installs the version the app was tested with ($pinned): it takes a minute or two and $size of storage.",
                    fontSize = 12.5.sp, lineHeight = 17.sp
                )
                if (st.free_bytes > 0) Muted("Free on the server: ${gb(st.free_bytes)} (needs about ${gb(st.install_needed_bytes)} while installing).")
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val customBin = st?.custom_bin?.isNotBlank() == true
                if (st != null && !st.installed && !customBin) {
                    Button(
                        onClick = { confirmInstall = true },
                        enabled = !jobRunning,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = DshAccent, contentColor = Color.White)
                    ) { Text(if (jobRunning) "Installing…" else "Install") }
                } else if (st?.installed == true) {
                    if (!customBin) OutlinedButton(onClick = { backend.startCliJob("update") }, enabled = !jobRunning, shape = RoundedCornerShape(12.dp)) {
                        Text(if (jobRunning && job?.kind == "update") "Updating…" else if (st.update_available) "Update" else "Check / repair")
                    }
                    OutlinedButton(
                        onClick = { busy = true; backend.restartServer(done("DeepSeek Harness restarted")) },
                        enabled = !busy && !jobRunning, shape = RoundedCornerShape(12.dp)
                    ) { Text(if (st.running) "Restart" else "Start") }
                    if (st.running) OutlinedButton(
                        onClick = { busy = true; backend.stopServer(done("DeepSeek Harness stopped")) },
                        enabled = !busy && !jobRunning, shape = RoundedCornerShape(12.dp)
                    ) { Text("Stop") }
                }
                if (jobRunning || busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = DshAccent)
            }
            if (st?.installed == true) Muted("Restarting or stopping ends replies that are running.", Modifier.padding(top = 8.dp))
            st?.error?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, maxLines = 6, overflow = TextOverflow.Ellipsis)
            }
            job?.let { j ->
                Spacer(Modifier.height(10.dp))
                Text(
                    "${when (j.kind) { "update" -> "Update"; "remove" -> "Remove"; else -> "Install" }}: " + when {
                        j.running -> "running…"
                        j.exit_code == 0 -> "done"
                        else -> "failed"
                    },
                    fontSize = 12.sp,
                    color = if (!j.running && j.exit_code != 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                )
                Text(
                    j.log.trim().lines().takeLast(if (showLog) 200 else 14).joinToString("\n"),
                    fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)).padding(8.dp)
                )
                TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Show less" else "Show the whole log") }
            }
        }

        if (st != null && st.installed) ClaudeCard {
            Text("This device", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Spacer(Modifier.height(6.dp))
            Fact("Node.js", if (!st.node_ok) "${st.node_version.ifBlank { "—" }} (needs ${st.min_node_version})" else st.node_version, st.node_ok)
            st.ripgrep_ok?.let { Fact("ripgrep (search tools)", if (it) "OK" else "missing", it) }
            st.route?.takeIf { it.isNotBlank() }?.let { Fact("Default route", it, true) }
            Fact("Platform", st.platform, true)
            if (st.running) {
                Fact("Running jobs", st.running_jobs.toString(), true)
                st.uptime_seconds?.let { Fact("Up for", "${it / 60} min", true) }
            }
        }

        // ---- idle stop
        val cfg = config
        if (st != null && st.installed && cfg != null) ClaudeCard(Modifier.searchableSetting(
            SettingsSection.DSH_PAGE, "Stop when idle", hint = "DeepSeek Harness uses about 300 MB while it runs. It starts on its own when a chat needs it (10–15 s).",
            keywords = "idle memory ram minutes", page = "SERVER"
        )) {
            Text("Stop when idle", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Muted("DeepSeek Harness uses about 300 MB while it runs. It starts on its own when a chat needs it (10–15 s).")
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(10, 30, 120, 0).forEach { m ->
                    FilterChip(
                        selected = cfg.idle_stop_minutes == m,
                        onClick = { backend.settings.setIdleStopMinutes(m) { err -> err?.let { e -> com.example.gemini.ui.components.AppToastHelper.showToast(e, com.example.gemini.ui.components.ChatToastType.ERROR) } } },
                        label = { Text(if (m == 0) "Never" else if (m >= 60) "${m / 60} h" else "$m min", fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = DshAccent.copy(alpha = 0.18f), selectedLabelColor = DshAccent)
                    )
                }
            }
        }

        // ---- server log
        if (st != null && st.logs.isNotEmpty()) ClaudeCard {
            Text("Recent log", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(
                st.logs.takeLast(30).joinToString("\n"),
                fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)).padding(8.dp)
            )
        }

        if (st != null && st.installed && st.custom_bin.isBlank()) ClaudeCard(Modifier.searchableSetting(
            SettingsSection.DSH_PAGE, "Remove DeepSeek Harness", keywords = "uninstall delete free storage", page = "SERVER"
        )) {
            Text("Remove", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Muted("Frees about ${gb(st.install_size_bytes.takeIf { it > 0 } ?: 700_000_000L)}. Your chats stay unless you delete the settings too.")
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { confirmRemove = true }, enabled = !jobRunning, shape = RoundedCornerShape(12.dp)) {
                Text("Remove DeepSeek Harness", color = MaterialTheme.colorScheme.error)
            }
        }
    }

    if (confirmInstall) AlertDialog(
        onDismissRequest = { confirmInstall = false },
        title = { Text("Install DeepSeek Harness?", fontWeight = FontWeight.Bold) },
        text = { Text("The server downloads dsh and its packages: a minute or two and 0.7 GB. Keep the app open meanwhile; the log shows the progress.") },
        confirmButton = {
            Button(onClick = { confirmInstall = false; backend.startCliJob("install") },
                colors = ButtonDefaults.buttonColors(containerColor = DshAccent, contentColor = Color.White)) { Text("Install") }
        },
        dismissButton = { TextButton(onClick = { confirmInstall = false }) { Text("Cancel") } }
    )
    if (confirmRemove) AlertDialog(
        onDismissRequest = { confirmRemove = false },
        title = { Text("Remove DeepSeek Harness?", fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text("dsh is stopped and its packages deleted. Running replies end.")
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp).toggleRowSemantics(deleteSettings, { deleteSettings = it }, role = Role.Checkbox)) {
                    Checkbox(checked = deleteSettings, onCheckedChange = { deleteSettings = it }, modifier = Modifier.mergedIntoRow())
                    Text("Also delete its settings and keys", fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            Button(onClick = { confirmRemove = false; backend.startCliJob("remove", deleteSettings) },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = Color.White)) { Text("Remove") }
        },
        dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } }
    )
}

@Composable
private fun Fact(label: String, value: String, ok: Boolean) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
        Text(value, fontSize = 12.5.sp, color = if (ok) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f) else MaterialTheme.colorScheme.error,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Browser access on / off, and the link. */
@Composable
private fun DshBrowserPage(backend: DshChatBackend) {
    val config by backend.settings.config.collectAsState()
    val restartPending by backend.settings.restartPending.collectAsState()
    var saving by remember { mutableStateOf(false) }
    var showLink by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { backend.settings.load() }
    val on = config?.web == true
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Browser access", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Muted("dsh also serves its own web page on this device: the same chats, continued live in the app. Signing in needs the link the app gives.")
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = on, enabled = config != null && !saving,
                    onCheckedChange = { v ->
                        saving = true
                        backend.settings.setWeb(v) { err ->
                            saving = false
                            err?.let { com.example.gemini.ui.components.AppToastHelper.showToast(it, com.example.gemini.ui.components.ChatToastType.ERROR) }
                        }
                    },
                    colors = SwitchDefaults.colors(checkedTrackColor = DshAccent),
                    // TalkBack: which one this turns on or off
                    modifier = Modifier.semantics { contentDescription = "Browser access" }
                )
            }
            config?.web_port?.takeIf { on && it > 0 }?.let { Muted("Address: 127.0.0.1:$it (only this device)", Modifier.padding(top = 6.dp)) }
            if (restartPending) Muted("Applies when DeepSeek Harness restarts (it does by itself once no reply is running).", Modifier.padding(top = 6.dp))
            if (on) {
                Spacer(Modifier.height(10.dp))
                Button(onClick = { showLink = true }, shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = DshAccent, contentColor = Color.White)) { Text("Open in a browser") }
            }
        }
        ClaudeCard {
            Text("Good to know", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Muted("• The page belongs to dsh (it may look different from the app and change with dsh's versions).")
            Muted("• The login lasts 30 days in that browser. Don't share the link.")
            Muted("• With the server on another machine, the page is on that machine (127.0.0.1 there).")
        }
    }
    if (showLink) DshBrowserDialog(backend, null) { showLink = false }
}

/** What dsh chats may do before they ask: the mode new chats start with (each chat changes its own from its chip). */
@Composable
private fun DshPermissionsPage(backend: DshChatBackend) {
    val approvals by backend.approvals.collectAsState()
    LaunchedEffect(Unit) { backend.refreshApprovals() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "New chats start with", fontWeight = FontWeight.Bold, fontSize = 14.sp,
            modifier = Modifier.searchableSetting(
                SettingsSection.DSH_PAGE, "New chats start with", keywords = "approval mode ask auto permission", page = "PERMISSIONS"
            )
        )
        com.example.gemini.data.agent.dsh.DshApprovals.MODES.forEach { m ->
            com.example.gemini.ui.claude.PickerOption(
                title = com.example.gemini.ui.dsh.dshApprovalLabel(m),
                description = com.example.gemini.ui.dsh.dshApprovalDescription(m),
                color = com.example.gemini.ui.dsh.dshApprovalColor(m),
                selected = m == approvals.default,
                icon = com.example.gemini.ui.dsh.dshApprovalIcon(m),
                onClick = { backend.setDefaultApprovalMode(m) }
            )
        }
        Spacer(Modifier.height(4.dp))
        Muted("DeepSeek Harness has no sandbox on Android, so the app asks for it: with Ask first, the chat shows Allow / Deny before a command, a file change, web access or an MCP tool runs. Change it per chat with the chip above the input.")
        Muted("Allow always remembers a tool for that chat only. Subagents cannot ask: what needs your OK goes back to the main chat, which asks you.")
    }
}
