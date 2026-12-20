package com.example.gemini.ui.zcode

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.opencode.a
import com.example.gemini.data.agent.opencode.bool
import com.example.gemini.data.agent.opencode.o
import com.example.gemini.data.agent.opencode.obj
import com.example.gemini.data.agent.opencode.str
import com.example.gemini.data.agent.zcode.ZcodeChatBackend
import com.example.gemini.data.agent.zcode.ZcodePreferences
import com.example.gemini.theme.AppColors
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.ZcodeAccent
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Composable
internal fun ZcodeSlimInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    monospace: Boolean = false
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .clip(shape)
            .background(onSurface.copy(alpha = 0.045f))
            .border(BorderStroke(1.dp, onSurface.copy(alpha = 0.14f)), shape)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                Text(
                    placeholder,
                    fontSize = 13.sp,
                    color = onSurface.copy(alpha = 0.42f),
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                cursorBrush = SolidColor(ZcodeAccent),
                textStyle = TextStyle(
                    fontSize = 13.sp,
                    color = onSurface,
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default
                ),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (value.isNotEmpty()) {
            Icon(
                Icons.Outlined.Close,
                contentDescription = "Clear",
                tint = onSurface.copy(alpha = 0.55f),
                modifier = Modifier.size(16.dp).clickable { onValueChange("") }
            )
        }
    }
}

@Composable
fun ZcodeMcpPage(backend: ZcodeChatBackend) {
    val scope = rememberCoroutineScope()
    var servers by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }

    fun reload() {
        scope.launch {
            loading = true
            runCatching { backend.apiClient().getJsonObj("/mcp") }
                .onSuccess { res ->
                    servers = res.a("servers").orEmpty().mapNotNull { it.obj() }
                    error = null
                }
                .onFailure { error = it.message }
            loading = false
        }
    }
    LaunchedEffect(Unit) { reload() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ClaudeCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("ZCode MCP Servers", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = { reload() }, modifier = Modifier.size(32.dp)) {
                    if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = ZcodeAccent)
                    else Icon(Icons.Outlined.Refresh, "Refresh", modifier = Modifier.size(18.dp))
                }
            }
            Spacer(Modifier.height(6.dp))
            ZcodeSlimInput(name, { name = it }, "Server name (e.g. browser_mcp)", monospace = true)
            Spacer(Modifier.height(6.dp))
            ZcodeSlimInput(url, { url = it }, "http://127.0.0.1:8769/browser", monospace = true)
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    val n = name.trim()
                    val u = url.trim()
                    if (n.isBlank() || u.isBlank()) return@Button
                    saving = true
                    scope.launch {
                        runCatching {
                            backend.apiClient().postJsonObj("/mcp", buildJsonObject {
                                put("name", n)
                                put("transport", "http")
                                put("url", u)
                                put("enabled", true)
                            })
                        }.onSuccess {
                            name = ""; url = ""
                            AppToastHelper.showToast("MCP server saved", ChatToastType.SUCCESS)
                            reload()
                        }.onFailure {
                            AppToastHelper.showToast(it.message ?: "Failed saving MCP", ChatToastType.ERROR)
                        }
                        saving = false
                    }
                },
                enabled = !saving && name.isNotBlank() && url.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (saving) "Saving…" else "Add Remote MCP") }
            error?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
        }

        ClaudeCard {
            Text("Configured (${servers.size})", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            if (servers.isEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text("No ZCode MCP servers yet.", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            servers.forEachIndexed { idx, srv ->
                if (idx > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                val sName = srv.str("name").orEmpty()
                val enabled = srv.bool("enabled") != false
                val target = srv.str("url") ?: srv.str("command").orEmpty()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Hub, null, tint = ZcodeAccent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(sName, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (target.isNotBlank()) {
                            Text(target, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { on ->
                            scope.launch {
                                runCatching {
                                    backend.apiClient().postJsonObj("/mcp/$sName/toggle", buildJsonObject { put("enabled", on) })
                                }.onSuccess { reload() }
                                    .onFailure { AppToastHelper.showToast(it.message ?: "Toggle failed", ChatToastType.ERROR) }
                            }
                        },
                        colors = SwitchDefaults.colors(checkedTrackColor = ZcodeAccent)
                    )
                    IconButton(onClick = {
                        scope.launch {
                            runCatching { backend.apiClient().deleteJsonObj("/mcp/$sName") }
                                .onSuccess { reload() }
                                .onFailure { AppToastHelper.showToast(it.message ?: "Remove failed", ChatToastType.ERROR) }
                        }
                    }) { Icon(Icons.Outlined.Delete, "Remove", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp)) }
                }
            }
        }
    }
}

@Composable
fun ZcodePluginsPage(backend: ZcodeChatBackend) {
    val scope = rememberCoroutineScope()
    var pluginsEnabled by remember { mutableStateOf(true) }
    var installed by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var spec by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun reload() {
        scope.launch {
            loading = true
            runCatching { backend.apiClient().getJsonObj("/plugins?available=1") }
                .onSuccess { res ->
                    pluginsEnabled = res.bool("plugins_enabled") != false
                    installed = res.a("installed").orEmpty().mapNotNull { it.obj() }
                    error = res.str("cli_error")
                }
                .onFailure { error = it.message }
            loading = false
        }
    }
    LaunchedEffect(Unit) { reload() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ClaudeCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("ZCode Plugins", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Switch(
                    checked = pluginsEnabled,
                    onCheckedChange = { on ->
                        scope.launch {
                            runCatching { backend.apiClient().postJsonObj("/plugins/global", buildJsonObject { put("enabled", on) }) }
                                .onSuccess { pluginsEnabled = on }
                                .onFailure { AppToastHelper.showToast(it.message ?: "Failed", ChatToastType.ERROR) }
                        }
                    },
                    colors = SwitchDefaults.colors(checkedTrackColor = ZcodeAccent)
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ZcodeSlimInput(spec, { spec = it }, "Plugin name or repo", modifier = Modifier.weight(1f))
                Button(
                    onClick = {
                        val s = spec.trim()
                        if (s.isBlank()) return@Button
                        scope.launch {
                            loading = true
                            runCatching { backend.apiClient().postJsonObj("/plugins/install", buildJsonObject { put("spec", s) }, timeoutSec = 180) }
                                .onSuccess { spec = ""; AppToastHelper.showToast("Plugin installed", ChatToastType.SUCCESS); reload() }
                                .onFailure { AppToastHelper.showToast(it.message ?: "Install failed", ChatToastType.ERROR); loading = false }
                        }
                    },
                    enabled = !loading && spec.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White)
                ) { Text("Install") }
            }
            error?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
        }
        ClaudeCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Installed (${installed.size})", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = { reload() }, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Outlined.Refresh, "Refresh", modifier = Modifier.size(18.dp))
                }
            }
            if (installed.isEmpty()) {
                Text("No plugins installed yet.", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            installed.forEachIndexed { i, p ->
                if (i > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                val id = p.str("id") ?: p.str("name").orEmpty()
                val title = p.str("name") ?: id
                val enabled = p.bool("enabled") != false
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Extension, null, tint = ZcodeAccent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        p.str("description")?.takeIf { it.isNotBlank() }?.let {
                            Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { on ->
                            scope.launch {
                                runCatching {
                                    backend.apiClient().postJsonObj("/plugins/toggle", buildJsonObject {
                                        put("id", id)
                                        put("enabled", on)
                                    })
                                }.onSuccess { reload() }
                                    .onFailure { AppToastHelper.showToast(it.message ?: "Toggle failed", ChatToastType.ERROR) }
                            }
                        },
                        colors = SwitchDefaults.colors(checkedTrackColor = ZcodeAccent)
                    )
                }
            }
        }
    }
}

@Composable
fun ZcodePermissionsPage(backend: ZcodeChatBackend) {
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(ZcodePreferences.MODE_EDIT) }
    var autoHigh by remember { mutableStateOf(false) }
    var allowMed by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        runCatching { backend.apiClient().getJsonObj("/permissions") }.onSuccess { res ->
            val p = res.o("permissions") ?: return@onSuccess
            p.str("mode")?.takeIf { it.isNotBlank() }?.let { mode = it }
            autoHigh = p.bool("auto_approve_high_risk") == true
            allowMed = p.bool("allow_medium_risk_in_auto") != false
        }
    }

    fun save(nextMode: String = mode, nextHigh: Boolean = autoHigh, nextMed: Boolean = allowMed) {
        saving = true
        scope.launch {
            runCatching {
                backend.apiClient().postJsonObj("/permissions", buildJsonObject {
                    put("mode", nextMode)
                    put("auto_approve_high_risk", nextHigh)
                    put("allow_medium_risk_in_auto", nextMed)
                })
            }.onSuccess {
                mode = nextMode; autoHigh = nextHigh; allowMed = nextMed
                backend.selectPermissionMode(nextMode)
                AppToastHelper.showToast("Permissions saved", ChatToastType.SUCCESS)
            }.onFailure {
                AppToastHelper.showToast(it.message ?: "Save failed", ChatToastType.ERROR)
            }
            saving = false
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ClaudeCard {
            Text("Permission Mode", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            ZcodePreferences.MODES.forEach { m ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !saving) { save(nextMode = m) }
                        .padding(vertical = 8.dp, horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = m == mode,
                        onClick = { if (!saving) save(nextMode = m) },
                        colors = RadioButtonDefaults.colors(selectedColor = ZcodeAccent)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(ZcodePreferences.modeLabel(m), fontSize = 13.5.sp, fontWeight = if (m == mode) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
        ClaudeCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Auto-approve medium risk", fontSize = 13.5.sp, modifier = Modifier.weight(1f))
                Switch(checked = allowMed, onCheckedChange = { save(nextMed = it) }, colors = SwitchDefaults.colors(checkedTrackColor = ZcodeAccent))
            }
            HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Auto-approve high risk", fontSize = 13.5.sp, modifier = Modifier.weight(1f))
                Switch(checked = autoHigh, onCheckedChange = { save(nextHigh = it) }, colors = SwitchDefaults.colors(checkedTrackColor = ZcodeAccent))
            }
        }
    }
}

@Composable
fun ZcodeWorkspacePage(backend: ZcodeChatBackend) {
    val scope = rememberCoroutineScope()
    var dir by remember { mutableStateOf("") }
    var recents by remember { mutableStateOf<List<String>>(emptyList()) }
    var saving by remember { mutableStateOf(false) }

    fun reload() {
        scope.launch {
            runCatching { backend.apiClient().getJsonObj("/workspace") }.onSuccess { res ->
                dir = res.str("workspace_dir").orEmpty()
                recents = res.a("recent_workspaces").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
            }
        }
    }
    LaunchedEffect(Unit) { reload() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ClaudeCard {
            Text("Default Workspace", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            ZcodeSlimInput(dir, { dir = it }, "/data/user/0/.../projects", monospace = true)
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    saving = true
                    scope.launch {
                        runCatching {
                            backend.apiClient().postJsonObj("/workspace", buildJsonObject {
                                put("workspace_dir", dir.trim())
                                put("create", true)
                            })
                        }.onSuccess {
                            AppToastHelper.showToast("Workspace updated", ChatToastType.SUCCESS)
                            reload()
                        }.onFailure {
                            AppToastHelper.showToast(it.message ?: "Failed", ChatToastType.ERROR)
                        }
                        saving = false
                    }
                },
                enabled = !saving && dir.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (saving) "Saving…" else "Save Workspace") }
        }
        if (recents.isNotEmpty()) {
            ClaudeCard {
                Text("Recent", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                recents.forEach { p ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { dir = p }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Outlined.Folder, null, tint = ZcodeAccent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(p, fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
