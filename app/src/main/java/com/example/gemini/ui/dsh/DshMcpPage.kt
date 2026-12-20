package com.example.gemini.ui.dsh

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeveloperMode
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.dsh.DshMcpServer
import com.example.gemini.data.rea.ReaManager
import com.example.gemini.ui.settings.SettingsSection
import com.example.gemini.ui.settings.search.searchableSetting
import com.example.gemini.theme.AppColors
import com.example.gemini.theme.ClaudeTerracotta
import com.example.gemini.theme.GeminiBlue
import com.example.gemini.theme.GeminiPurple
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.DshAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription

/** dsh's transports (the bridge's McpServer.Transport). */
private const val DSH_MCP_STDIO = "stdio"
private const val DSH_MCP_HTTP = "streamable-http"

/** The bridge's server name rule (pkg/dsh/config.go mcpNameRe). */
private val DSH_MCP_NAME = Regex("^[A-Za-z0-9_-]{1,32}$")

/** A server being added or edited: remote (URL + headers) or local (a command dsh starts on the server). */
private data class DshMcpDraft(
    val name: String = "",
    val remote: Boolean = true,
    val url: String = "",
    val headers: String = "",
    val command: String = "",
    val env: String = "",
    val cwd: String = "",
    val disabled: Boolean = false,
    val isNew: Boolean = true
)

/** A quick preset: [draft] opens the server dialog; null opens the plugin picker, or REA's own dialog when [rea]. */
private class DshMcpPreset(
    val name: String,
    val subtitle: String,
    val icon: ImageVector,
    val accent: Color,
    val draft: DshMcpDraft?,
    val rea: Boolean = false
)

private fun dshHeaderLines(map: Map<String, String>) = map.entries.joinToString("\n") { "${it.key}: ${it.value}" }

private fun dshEnvLines(map: Map<String, String>) = map.entries.joinToString("\n") { "${it.key}=${it.value}" }

/** "Name: value" / "NAME=value" lines → map (blank lines and lines without [sep] skipped). */
private fun parseDshPairs(text: String, sep: Char): Map<String, String> =
    text.lines().map { it.trim() }.filter { it.isNotEmpty() && it.contains(sep) }
        .associate { it.substringBefore(sep).trim() to it.substringAfter(sep).trim() }

/** A command line → its words (quotes keep spaces together). */
private fun splitDshCommand(text: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    for (c in text.trim()) {
        when {
            quote != null && c == quote -> quote = null
            quote == null && (c == '"' || c == '\'') -> quote = c
            quote == null && c.isWhitespace() -> if (cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) }
            else -> cur.append(c)
        }
    }
    if (cur.isNotEmpty()) out.add(cur.toString())
    return out
}

/** Words → a command line [splitDshCommand] reads back the same. */
private fun joinDshCommand(words: List<String>): String = words.filter { it.isNotEmpty() }.joinToString(" ") { w ->
    when {
        w.contains('"') -> "'$w'"
        w.contains('\'') || w.any { it.isWhitespace() } -> "\"$w\""
        else -> w
    }
}

private fun DshMcpServer.toDraft(): DshMcpDraft =
    if (transport == DSH_MCP_STDIO) DshMcpDraft(
        name = name, remote = false,
        command = joinDshCommand(listOf(command) + args),
        env = dshEnvLines(env), cwd = cwd, disabled = disabled, isNew = false
    ) else DshMcpDraft(
        name = name, url = url, headers = dshHeaderLines(headers), disabled = disabled, isNew = false
    )

private fun DshMcpDraft.toServer(): DshMcpServer {
    val n = name.trim()
    if (remote) {
        return DshMcpServer(name = n, transport = DSH_MCP_HTTP, url = url.trim(), headers = parseDshPairs(headers, ':'), disabled = disabled)
    }
    val words = splitDshCommand(command)
    return DshMcpServer(
        name = n, transport = DSH_MCP_STDIO,
        command = words.firstOrNull().orEmpty(), args = words.drop(1),
        env = parseDshPairs(env, '='), cwd = cwd.trim(), disabled = disabled
    )
}

/** The bridge's checks (pkg/dsh/config.go validateMcp): the error it would give for [list], or null. */
private fun validateDshMcp(list: List<DshMcpServer>): String? {
    val seen = HashSet<String>()
    for (s in list) {
        if (!DSH_MCP_NAME.matches(s.name)) return "MCP server names may only use letters, digits, - and _ (up to 32): ${s.name}"
        if (!seen.add(s.name)) return "Two MCP servers are named ${s.name}"
        when (s.transport) {
            DSH_MCP_STDIO -> if (s.command.isBlank()) return "MCP server ${s.name} needs a command"
            DSH_MCP_HTTP -> if (!s.url.startsWith("http://") && !s.url.startsWith("https://")) return "MCP server ${s.name} needs an http(s) URL"
            else -> return "MCP server ${s.name}: transport must be stdio or streamable-http"
        }
    }
    return null
}

/**
 * Settings → DeepSeek Harness → MCP servers: the app's presets (its own MCP servers: browser, terminal, Android, notes,
 * Jarvis, REA…), the servers dsh mounts into every chat (on / off, edit, remove), and adding a remote or local server.
 * The bridge keeps the list (`/api/dsh/config`, saved whole); dsh reads it when it starts, so a change applies once dsh
 * restarts (by itself, on its next idle use). There is no live per-server state to show.
 */
@Composable
fun DshMcpPage(backend: com.example.gemini.data.agent.dsh.DshChatBackend, onOpenRea: () -> Unit = {}, onOpenReaGroups: () -> Unit = {}) {
    val settings = backend.settings
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val config by settings.config.collectAsState()
    val loadError by settings.error.collectAsState()
    val restartPending by settings.restartPending.collectAsState()
    val servers = config?.mcp.orEmpty()
    // never save before the list is known: a save replaces the whole list
    val loaded = config != null
    var loading by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) } // the server a save runs for
    var draft by remember { mutableStateOf<DshMcpDraft?>(null) }
    var choosePlugin by remember { mutableStateOf(false) }
    var showReaDialog by remember { mutableStateOf(false) }
    var toRemove by remember { mutableStateOf<DshMcpServer?>(null) }

    suspend fun reload() {
        loading = true
        withContext(Dispatchers.IO) { settings.load() }
        loading = false
    }
    LaunchedEffect(Unit) { reload() }

    /** Saves the whole [list]; [done] (main thread) gets the error, or null when saved. */
    fun saveList(list: List<DshMcpServer>, forName: String, done: (String?) -> Unit) {
        val invalid = validateDshMcp(list)
        if (invalid != null) {
            done(invalid)
            return
        }
        busy = forName
        // saveMcp turns the list into JSON before handing it on: keep that off the main thread
        scope.launch(Dispatchers.Default) {
            settings.saveMcp(list) { err ->
                busy = null
                done(err)
            }
        }
    }

    /** Adds [server], or puts it in the place of the server named [replaces]. */
    fun putServer(server: DshMcpServer, replaces: String?, done: (String?) -> Unit) {
        val current = settings.config.value?.mcp
        if (current == null) {
            done(settings.error.value ?: "The settings are not loaded yet. Refresh and try again.")
            return
        }
        val list = if (replaces != null && current.any { it.name == replaces }) current.map { if (it.name == replaces) server else it }
        else current + server
        saveList(list, server.name, done)
    }

    fun setEnabled(srv: DshMcpServer, on: Boolean) {
        val current = settings.config.value?.mcp ?: return
        saveList(current.map { if (it.name == srv.name) it.copy(disabled = !on) else it }, srv.name) { err ->
            if (err == null) AppToastHelper.showToast(if (on) "${srv.name} turned on" else "${srv.name} turned off", ChatToastType.SUCCESS)
            else AppToastHelper.showToast("Could not change ${srv.name}: $err", ChatToastType.ERROR)
        }
    }

    fun removeServer(srv: DshMcpServer) {
        val current = settings.config.value?.mcp ?: return
        saveList(current.filter { it.name != srv.name }, srv.name) { err ->
            if (err == null) AppToastHelper.showToast("${srv.name} removed", ChatToastType.SUCCESS)
            else AppToastHelper.showToast("Could not remove: $err", ChatToastType.ERROR)
        }
    }

    val deviceId = remember(context) { com.example.gemini.data.remote.LocalServerAuth.key(context) }
    val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
    val bridge = com.example.gemini.data.remote.AndroidLocalBridgeServer
    fun local(name: String, path: String) = DshMcpDraft(name = name, url = "http://127.0.0.1:${bridge.DEFAULT_PORT}$path", headers = dshHeaderLines(deviceHeaders))
    val presets = listOf(
        DshMcpPreset("Custom Plugin MCP", "Pick an installed plugin", Icons.Outlined.Extension, ClaudeTerracotta, null),
        DshMcpPreset("Plugin Developer", "Build & test custom plugins", Icons.Outlined.DeveloperMode, GeminiPurple, local(bridge.DEVELOPER_MCP_NAME, "/extension_developer")),
        DshMcpPreset("Browser", "Control the in-app browser", Icons.Outlined.Language, GeminiBlue, local("browser_mcp", "/browser")),
        DshMcpPreset("Lightpanda", "Fast headless web & Keenable search", Icons.Outlined.TravelExplore, AppColors.accentTeal, local(bridge.LIGHTPANDA_MCP_NAME, "/lightpanda")),
        DshMcpPreset("Terminal", "Run commands in the terminal", Icons.Outlined.Terminal, QuotaGreen, local("terminal_mcp", "/terminal")),
        DshMcpPreset("Android", "Tap, type & read this phone", Icons.Outlined.PhoneAndroid, AppColors.accentTeal, local(bridge.ANDROID_AUTOMATION_MCP_NAME, "/android")),
        DshMcpPreset("Notes & To-dos", "Read & edit your notes", Icons.Outlined.EditNote, AppColors.warning, local(bridge.NOTES_MCP_NAME, "/notes")),
        DshMcpPreset("Jarvis", "Voice control of this app", Icons.Outlined.RecordVoiceOver, AppColors.accentTeal, local(bridge.JARVIS_MCP_NAME, "/jarvis")),
        DshMcpPreset("Theme", "Create & switch app themes", Icons.Outlined.Palette, AppColors.accentAlt, local(bridge.THEME_MCP_NAME, "/theme")),
        DshMcpPreset("Live Data & APIs", "Weather, FX, Crypto, OSV, IFSC, Wiki", Icons.Outlined.Hub, GeminiBlue, local(bridge.LIVE_DATA_MCP_NAME, "/live_data")),
        DshMcpPreset("Aura Skills & Docs", "Skills, slash commands, context & Docs", Icons.Outlined.EditNote, ClaudeTerracotta, local(bridge.AURA_CONTROL_MCP_NAME, "/aura_control")),
        DshMcpPreset("Stitch", "Google Stitch UI design · API key", Icons.Outlined.Palette, AppColors.accentPink,
            DshMcpDraft(name = "stitch", url = "https://stitch.googleapis.com/mcp", headers = "X-Goog-Api-Key: ")),
        // REA runs in the terminal's proot-distro Ubuntu; its tile picks the tool groups
        DshMcpPreset("REA", "Reverse engineering · APK & native", Icons.Outlined.BugReport, AppColors.accentPink, null, rea = true),
        DshMcpPreset("Custom server", "Any remote (HTTP) or local (command) server", Icons.Outlined.Add, DshAccent, DshMcpDraft())
    )
    // REA servers: local servers running the rea-mcp launcher (name → env)
    val reaServers = remember(servers) {
        servers.filter { it.transport == DSH_MCP_STDIO && ReaManager.isReaCommand(it.command) }.associate { it.name to it.env }
    }
    if (showReaDialog) com.example.gemini.ui.settings.ReaServerDialog(
        agent = "Open Aura IDE",
        existing = reaServers,
        takenNames = servers.map { it.name }.toSet(),
        canReplace = true,
        onDismiss = { showReaDialog = false },
        onSave = { name, env ->
            showReaDialog = false
            val old = settings.config.value?.mcp?.find { it.name == name }
            val server = (old ?: DshMcpServer(name = name)).copy(
                transport = DSH_MCP_STDIO, command = ReaManager.LAUNCHER, args = emptyList(), env = env, url = "", headers = emptyMap()
            )
            putServer(server, old?.name) { err ->
                if (err == null) AppToastHelper.showToast("$name saved", ChatToastType.SUCCESS)
                else AppToastHelper.showToast("Could not save: $err", ChatToastType.ERROR)
            }
        },
        onOpenRea = { showReaDialog = false; onOpenRea() },
        onOpenGroups = { showReaDialog = false; onOpenReaGroups() }
    )
    if (choosePlugin) com.example.gemini.ui.settings.WebViewExtensionMcpPicker(onDismiss = { choosePlugin = false }) { extension ->
        val m = com.example.gemini.ui.browser.BrowserExtensionManager.instance
        draft = DshMcpDraft(name = m.mcpServerName(extension.id), url = m.mcpUrl(extension.id), headers = dshHeaderLines(deviceHeaders))
        choosePlugin = false
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Tools Open Aura IDE can call", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        "Servers added here are mounted into every Open Aura IDE chat. The model sees their tools as mcp__name__tool. Local commands run on the server.",
                        fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = DshAccent)
                else IconButton(onClick = { scope.launch { reload() } }) { Icon(Icons.Outlined.Refresh, "Refresh") }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "Quick presets", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                modifier = Modifier.searchableSetting(
                    SettingsSection.DSH_PAGE, "Quick presets", keywords = "add mcp server browser terminal", page = "MCP"
                )
            )
            Spacer(Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                presets.chunked(2).forEach { row ->
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { p ->
                            val d = p.draft
                            val name = d?.name.orEmpty()
                            val added = if (p.rea) reaServers.isNotEmpty()
                                else name.isNotBlank() && servers.any { it.name == name || (bridge.isDeveloperMcpName(name) && bridge.isDeveloperMcpName(it.name)) }
                            com.example.gemini.ui.settings.McpPresetTile(
                                name = p.name, subtitle = p.subtitle, icon = p.icon, accent = p.accent,
                                added = added, addedLabel = "Added",
                                // REA can be added more than once (different tool groups)
                                enabled = loaded && busy == null && (p.rea || !added),
                                modifier = Modifier.weight(1f).fillMaxHeight()
                            ) {
                                when {
                                    p.rea -> showReaDialog = true
                                    d == null -> choosePlugin = true
                                    else -> draft = d
                                }
                            }
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }

        ClaudeCard {
            Text("Servers (${servers.size})", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            if (restartPending) {
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Info, null, tint = AppColors.warning, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "Applies when Open Aura IDE restarts (it does by itself once no reply is running)",
                        fontSize = 11.5.sp, color = AppColors.warning
                    )
                }
            }
            loadError?.let { Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp)) }
            if (loaded && servers.isEmpty()) {
                Text("None yet. Add one from the presets above.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), modifier = Modifier.padding(top = 4.dp))
            }
            servers.forEachIndexed { i, srv ->
                if (i > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                val isLocal = srv.transport == DSH_MCP_STDIO
                val where = if (isLocal) (listOf(srv.command) + srv.args).joinToString(" ") else srv.url
                val offColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                val (srvIcon, srvAccent) = com.example.gemini.ui.opencode.openCodeMcpIconAndAccent(srv.name, DshAccent)
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(srvIcon, null, tint = if (srv.disabled) offColor else srvAccent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(srv.name, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (where.isNotBlank()) {
                            Text(where, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = offColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(
                            if (isLocal) "Local (command)" else "Remote (HTTP)",
                            fontSize = 11.sp, color = if (srv.disabled) offColor else DshAccent
                        )
                        if (srv.disabled) Text("Off: no chat gets its tools", fontSize = 10.5.sp, color = offColor)
                    }
                    // off: the bridge keeps it in the list but does not mount it (`disabled`)
                    if (busy == srv.name) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = DshAccent)
                    else Switch(
                        checked = !srv.disabled,
                        onCheckedChange = { on -> setEnabled(srv, on) },
                        enabled = busy == null,
                        colors = SwitchDefaults.colors(checkedTrackColor = DshAccent),
                        // TalkBack: which one this turns on or off
                        modifier = Modifier.semantics { contentDescription = srv.name }
                    )
                    TextButton(onClick = { draft = srv.toDraft() }, enabled = busy == null) { Text("Edit") }
                    IconButton(onClick = { toRemove = srv }, enabled = busy == null) {
                        Icon(Icons.Outlined.Delete, "Remove", tint = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    toRemove?.let { srv ->
        AlertDialog(
            onDismissRequest = { toRemove = null },
            title = { Text("Remove ${srv.name}?", fontWeight = FontWeight.Bold) },
            text = { Text("Open Aura IDE chats will no longer have its tools.") },
            confirmButton = {
                TextButton(onClick = { toRemove = null; removeServer(srv) }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { toRemove = null }) { Text("Cancel") } }
        )
    }

    draft?.let { d ->
        DshMcpServerDialog(d, takenNames = servers.map { it.name }.toSet(), onDismiss = { draft = null }) { saved, done ->
            val server = saved.toServer()
            putServer(server, if (saved.isNew) null else d.name) { err ->
                if (err == null) {
                    draft = null
                    AppToastHelper.showToast("${server.name} saved", ChatToastType.SUCCESS)
                }
                done(err)
            }
        }
    }
}

@Composable
private fun DshMcpServerDialog(
    initial: DshMcpDraft,
    takenNames: Set<String>,
    onDismiss: () -> Unit,
    onSave: (DshMcpDraft, (String?) -> Unit) -> Unit
) {
    var d by remember { mutableStateOf(initial) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val name = d.name.trim()
    val nameTaken = initial.isNew && name in takenNames
    val nameBad = name.isNotEmpty() && !DSH_MCP_NAME.matches(name)
    val url = d.url.trim()
    val urlOk = url.startsWith("http://") || url.startsWith("https://")
    val ok = name.isNotEmpty() && !nameTaken && !nameBad && if (d.remote) urlOk else splitDshCommand(d.command).isNotEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.isNew) "Add an MCP server" else "Edit ${initial.name}", fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    d.name, { d = d.copy(name = it) }, label = { Text("Name") }, singleLine = true, enabled = initial.isNew,
                    isError = nameTaken || nameBad, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(if (nameTaken) "Another server has this name" else "Letters, digits, - and _ (up to 32)") }
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = d.remote, onClick = { d = d.copy(remote = true) }, label = { Text("Remote (HTTP)") })
                    FilterChip(selected = !d.remote, onClick = { d = d.copy(remote = false) }, label = { Text("Local (command)") })
                }
                Spacer(Modifier.height(4.dp))
                if (d.remote) {
                    OutlinedTextField(
                        d.url, { d = d.copy(url = it) }, label = { Text("URL") }, singleLine = true,
                        isError = url.isNotEmpty() && !urlOk, modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("https://example.com/mcp") }
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        d.headers, { d = d.copy(headers = it) }, label = { Text("Headers (one per line, Name: value)") },
                        minLines = 2, modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    OutlinedTextField(
                        d.command, { d = d.copy(command = it) }, label = { Text("Command") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("npx -y @modelcontextprotocol/server-filesystem ~/projects") }
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        d.env, { d = d.copy(env = it) }, label = { Text("Environment (one per line, NAME=value)") },
                        minLines = 2, modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        d.cwd, { d = d.copy(cwd = it) }, label = { Text("Working folder (optional)") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "It runs on the server, where Open Aura IDE runs.",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                    )
                }
                saveError?.let {
                    Text("Could not save: $it", fontSize = 12.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    saving = true
                    saveError = null
                    onSave(d) { err ->
                        saving = false
                        saveError = err
                    }
                },
                enabled = ok && !saving
            ) { Text(if (saving) "Saving…" else "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
