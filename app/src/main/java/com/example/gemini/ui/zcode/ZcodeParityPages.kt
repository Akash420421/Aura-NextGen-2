package com.example.gemini.ui.zcode

import android.content.Intent
import android.net.Uri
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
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
import com.example.gemini.data.remote.AndroidLocalBridgeServer
import com.example.gemini.theme.AppColors
import com.example.gemini.theme.ClaudeTerracotta
import com.example.gemini.theme.GeminiBlue
import com.example.gemini.theme.GeminiPurple
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.ZcodeAccent
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URLEncoder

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

private data class ZcodeMcpPreset(
    val id: String,
    val label: String,
    val path: String,
    val icon: ImageVector,
    val accent: Color
)

@Composable
fun ZcodeMcpPage(backend: ZcodeChatBackend) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bridge = AndroidLocalBridgeServer.instance
    val localBase = "http://127.0.0.1:${bridge.boundPort}"
    val deviceId = remember(context) { runCatching { bridge.bridgeDeviceId(context) }.getOrDefault("") }

    val presets = remember {
        listOf(
            ZcodeMcpPreset("browser_mcp", "Browser", "/browser", Icons.Outlined.Language, GeminiBlue),
            ZcodeMcpPreset(AndroidLocalBridgeServer.LIGHTPANDA_MCP_NAME, "Lightpanda", "/lightpanda", Icons.Outlined.TravelExplore, AppColors.accentTeal),
            ZcodeMcpPreset("terminal_mcp", "Terminal", "/terminal", Icons.Outlined.Terminal, QuotaGreen),
            ZcodeMcpPreset(AndroidLocalBridgeServer.ANDROID_AUTOMATION_MCP_NAME, "Android", "/android", Icons.Outlined.PhoneAndroid, AppColors.accentTeal),
            ZcodeMcpPreset(AndroidLocalBridgeServer.NOTES_MCP_NAME, "Notes", "/notes", Icons.Outlined.EditNote, AppColors.warning),
            ZcodeMcpPreset(AndroidLocalBridgeServer.JARVIS_MCP_NAME, "Jarvis", "/jarvis", Icons.Outlined.RecordVoiceOver, AppColors.accentTeal),
            ZcodeMcpPreset(AndroidLocalBridgeServer.THEME_MCP_NAME, "Theme", "/theme", Icons.Outlined.Palette, AppColors.accentAlt),
            ZcodeMcpPreset(AndroidLocalBridgeServer.LIVE_DATA_MCP_NAME, "Live Data", "/live_data", Icons.Outlined.Hub, GeminiBlue),
            ZcodeMcpPreset(AndroidLocalBridgeServer.AURA_CONTROL_MCP_NAME, "Aura Skills", "/aura_control", Icons.Outlined.Tune, ClaudeTerracotta),
            ZcodeMcpPreset(AndroidLocalBridgeServer.DEVELOPER_MCP_NAME, "Plugin Dev", "/extension_developer", Icons.Outlined.DeveloperMode, GeminiPurple)
        )
    }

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

    fun addPreset(p: ZcodeMcpPreset) {
        saving = true
        scope.launch {
            runCatching {
                backend.apiClient().postJsonObj("/mcp", buildJsonObject {
                    put("name", p.id)
                    put("type", "http")
                    put("url", localBase + p.path)
                    put("enabled", true)
                    if (deviceId.isNotBlank()) {
                        put("headers", buildJsonObject { put("X-Device-Id", deviceId) })
                    }
                })
            }.onSuccess {
                AppToastHelper.showToast("${p.label} MCP added", ChatToastType.SUCCESS)
                reload()
            }.onFailure {
                AppToastHelper.showToast(it.message ?: "Failed adding ${p.label}", ChatToastType.ERROR)
            }
            saving = false
        }
    }

    LaunchedEffect(Unit) { reload() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ClaudeCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Quick presets", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                    if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = ZcodeAccent)
                    else IconButton(onClick = { reload() }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Outlined.Refresh, "Refresh", modifier = Modifier.size(18.dp))
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                presets.chunked(2).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { p ->
                            val added = servers.any { it.str("name").equals(p.id, ignoreCase = true) }
                            val shape = RoundedCornerShape(12.dp)
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(shape)
                                    .background(if (added) ZcodeAccent.copy(alpha = 0.08f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.03f))
                                    .border(BorderStroke(1.dp, if (added) ZcodeAccent.copy(alpha = 0.35f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)), shape)
                                    .clickable(enabled = !added && !saving) { addPreset(p) }
                                    .padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(p.icon, null, tint = p.accent, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(p.label, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(if (added) "Added" else "Tap to add", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }

        ClaudeCard {
            Text("Add Custom MCP", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            ZcodeSlimInput(name, { name = it }, "Server name (e.g. my_mcp)", monospace = true)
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
                                put("type", "http")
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
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
                modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
            ) { Text(if (saving) "Saving…" else "Add Remote MCP") }
            error?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
        }

        ClaudeCard {
            Text("Configured (${servers.size})", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            if (servers.isEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text("No MCP servers added yet. Tap a preset above.", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            servers.forEachIndexed { idx, srv ->
                if (idx > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                val sName = srv.str("name").orEmpty()
                val enabled = srv.bool("enabled") != false
                val target = srv.str("url") ?: srv.str("command").orEmpty()
                val matched = presets.firstOrNull { it.id.equals(sName, ignoreCase = true) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(matched?.icon ?: Icons.Outlined.Hub, null, tint = matched?.accent ?: ZcodeAccent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(matched?.label ?: sName, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    var marketplaces by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var spec by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun reload() {
        scope.launch {
            loading = true
            runCatching { backend.apiClient().getJsonObj("/plugins?available=1") }
                .onSuccess { res ->
                    pluginsEnabled = res.bool("plugins_enabled") != false
                    installed = res.a("installed").orEmpty().mapNotNull { it.obj() }
                    marketplaces = res.a("marketplaces").orEmpty().mapNotNull { it.obj() }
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
                Text("Plugins", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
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
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
                    modifier = Modifier.heightIn(min = 42.dp)
                ) { Text("Install", fontSize = 13.sp) }
            }
            error?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
        }
        ClaudeCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Installed (${installed.size})", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                    if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = ZcodeAccent)
                    else IconButton(onClick = { reload() }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Outlined.Refresh, "Refresh", modifier = Modifier.size(18.dp))
                    }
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
        ClaudeCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Marketplaces (${marketplaces.size})", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                TextButton(
                    enabled = !syncing,
                    onClick = {
                        syncing = true
                        scope.launch {
                            runCatching { backend.apiClient().postJsonObj("/plugins/marketplace/update", buildJsonObject {}, timeoutSec = 120) }
                                .onSuccess { AppToastHelper.showToast("Catalog synced", ChatToastType.SUCCESS); reload() }
                                .onFailure { AppToastHelper.showToast(it.message ?: "Sync failed", ChatToastType.ERROR) }
                            syncing = false
                        }
                    }
                ) {
                    Text(if (syncing) "Syncing…" else "Sync Catalog", fontSize = 12.sp, color = ZcodeAccent)
                }
            }
            if (marketplaces.isEmpty()) {
                Text("No marketplaces loaded.", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            marketplaces.forEachIndexed { idx, mp ->
                if (idx > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                val mName = mp.str("name") ?: mp.str("id").orEmpty()
                val mDesc = mp.str("description").orEmpty()
                val count = mp["pluginCount"]?.toString()?.toIntOrNull() ?: 0
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Storefront, null, tint = ZcodeAccent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(mName, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (mDesc.isNotBlank()) {
                            Text(mDesc, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (count > 0) {
                        Text("$count", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 6.dp))
                    }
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
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        ClaudeCard {
            Text("Permission Mode", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            ZcodePreferences.MODES.forEachIndexed { idx, m ->
                if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 38.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !saving) { save(nextMode = m) }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = m == mode,
                        onClick = { if (!saving) save(nextMode = m) },
                        colors = RadioButtonDefaults.colors(selectedColor = ZcodeAccent),
                        modifier = Modifier.size(32.dp)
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
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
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
    var showPicker by remember { mutableStateOf(false) }

    fun reload() {
        scope.launch {
            runCatching { backend.apiClient().getJsonObj("/workspace") }.onSuccess { res ->
                dir = res.str("workspace_dir").orEmpty()
                recents = res.a("recent_workspaces").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
            }
        }
    }

    fun saveDir(next: String) {
        saving = true
        scope.launch {
            runCatching {
                backend.apiClient().postJsonObj("/workspace", buildJsonObject {
                    put("workspace_dir", next.trim())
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
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { showPicker = true },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                ) {
                    Icon(Icons.Outlined.FolderOpen, null, modifier = Modifier.size(16.dp), tint = ZcodeAccent)
                    Spacer(Modifier.width(6.dp))
                    Text("Browse", color = ZcodeAccent, fontSize = 13.sp)
                }
                Button(
                    onClick = { saveDir(dir) },
                    enabled = !saving && dir.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
                    modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                ) { Text(if (saving) "Saving…" else "Save", fontSize = 13.sp) }
            }
        }
        if (recents.isNotEmpty()) {
            ClaudeCard {
                Text("Recent", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                recents.forEach { p ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { dir = p }.padding(vertical = 7.dp),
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

    if (showPicker) {
        ZcodeFolderPickerDialog(
            backend = backend,
            initialPath = dir,
            onDismiss = { showPicker = false },
            onSelect = { chosen ->
                showPicker = false
                dir = chosen
                saveDir(chosen)
            }
        )
    }
}

@Composable
private fun ZcodeFolderPickerDialog(
    backend: ZcodeChatBackend,
    initialPath: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var curPath by remember { mutableStateOf(initialPath) }
    var parentPath by remember { mutableStateOf("") }
    var dirs by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var showHidden by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var showNewFolder by remember { mutableStateOf(false) }

    fun browse(target: String) {
        scope.launch {
            loading = true
            val enc = URLEncoder.encode(target, "UTF-8")
            val q = "/workspace/dirs?path=$enc" + if (showHidden) "&hidden=1" else ""
            runCatching { backend.apiClient().getJsonObj(q) }.onSuccess { res ->
                curPath = res.str("path").orEmpty()
                parentPath = res.str("parent").orEmpty()
                dirs = res.a("dirs").orEmpty().mapNotNull { el ->
                    val o = el.obj() ?: return@mapNotNull null
                    val n = o.str("name") ?: return@mapNotNull null
                    val p = o.str("path") ?: return@mapNotNull null
                    n to p
                }
            }
            loading = false
        }
    }
    LaunchedEffect(showHidden) { browse(curPath) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("Select Workspace Directory", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text(curPath.substringAfterLast('/').ifBlank { curPath }, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    if (parentPath.isNotBlank()) {
                        TextButton(onClick = { browse(parentPath) }) {
                            Icon(Icons.Outlined.ArrowUpward, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Up", fontSize = 12.sp)
                        }
                    } else Spacer(Modifier.width(1.dp))
                    TextButton(onClick = { showHidden = !showHidden }) {
                        Text(if (showHidden) "Hide dotfiles" else "Show hidden", fontSize = 11.5.sp)
                    }
                }
                if (loading) {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = ZcodeAccent)
                    }
                } else if (dirs.isEmpty()) {
                    Text("No subfolders here.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(12.dp))
                } else {
                    dirs.forEach { (n, p) ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { browse(p) }.padding(horizontal = 8.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Outlined.Folder, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(n, fontSize = 13.5.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f), modifier = Modifier.size(18.dp))
                        }
                    }
                }
                if (showNewFolder) {
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ZcodeSlimInput(newFolderName, { newFolderName = it }, "Folder name", modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            val fn = newFolderName.trim()
                            if (fn.isNotBlank()) {
                                val next = "$curPath/$fn"
                                scope.launch {
                                    runCatching {
                                        backend.apiClient().postJsonObj("/workspace", buildJsonObject {
                                            put("workspace_dir", next)
                                            put("create", true)
                                        })
                                    }.onSuccess {
                                        newFolderName = ""; showNewFolder = false
                                        browse(curPath)
                                    }
                                }
                            }
                        }) { Text("Create") }
                    }
                }
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { showNewFolder = !showNewFolder }) { Text("+ New folder") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSelect(curPath) },
                colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
                shape = RoundedCornerShape(10.dp)
            ) { Text("Open") }
        }
    )
}

@Composable
fun ZcodeBrowserPage(backend: ZcodeChatBackend) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var available by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var localUrl by remember { mutableStateOf("http://127.0.0.1:3030/") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        scope.launch {
            runCatching { backend.apiClient().getJsonObj("/web") }.onSuccess { res ->
                available = res.bool("available") == true
                running = res.bool("running") == true
                res.str("local_url")?.takeIf { it.isNotBlank() }?.let { localUrl = it }
                error = res.str("error")?.takeIf { it.isNotBlank() }
            }.onFailure { error = it.message }
        }
    }
    LaunchedEffect(Unit) { refresh() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Browser access", fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                    Text(
                        if (available) "Run the local web IDE on this device."
                        else "Standalone web IDE bundle is not installed on this device.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = running,
                    enabled = available && !busy,
                    onCheckedChange = { on ->
                        busy = true
                        scope.launch {
                            val path = if (on) "/web/start" else "/web/stop"
                            runCatching { backend.apiClient().postJsonObj(path, buildJsonObject {}, timeoutSec = 20) }
                                .onSuccess { res ->
                                    running = res.bool("running") == true
                                    error = res.str("error")?.takeIf { it.isNotBlank() }
                                }
                                .onFailure { error = it.message }
                            busy = false
                        }
                    },
                    colors = SwitchDefaults.colors(checkedTrackColor = ZcodeAccent)
                )
            }
            if (running) {
                Spacer(Modifier.height(6.dp))
                Text("Address: $localUrl", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(localUrl)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            )
                        }.onFailure {
                            AppToastHelper.showToast("Unable to open browser", ChatToastType.ERROR)
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White)
                ) {
                    Icon(Icons.Outlined.OpenInBrowser, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Open in a browser")
                }
            }
            if (busy) {
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = ZcodeAccent)
                    Spacer(Modifier.width(6.dp))
                    Text("Starting local IDE server…", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            error?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
