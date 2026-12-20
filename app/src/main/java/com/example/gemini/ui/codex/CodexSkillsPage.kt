package com.example.gemini.ui.codex

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.codex.CodexChatBackend
import com.example.gemini.data.agent.codex.CodexSkillInfo
import com.example.gemini.data.skills.AgentSkillDto
import com.example.gemini.data.skills.AgentSkillsClient
import com.example.gemini.data.skills.RepoSkillsInspectResponse
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.theme.QuotaAmber
import com.example.gemini.theme.QuotaRed
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.CodexAccent
import com.example.gemini.ui.components.mergedIntoRow
import com.example.gemini.ui.components.toggleRowSemantics
import com.example.gemini.ui.settings.SetupWithAiDialog
import com.example.gemini.ui.settings.SetupWithAiLink
import kotlinx.coroutines.launch

private data class SuggestedSkillSource(
    val title: String,
    val subtitle: String,
    val source: String,
    val icon: ImageVector
)

private val SUGGESTED_CODEX_SKILL_SOURCES = listOf(
    SuggestedSkillSource(
        title = "OpenAI Official Plugins & Skills",
        subtitle = "openai/plugins · Figma, Notion, Expo, iOS & web workflows",
        source = "openai/plugins",
        icon = Icons.Outlined.Extension
    ),
    SuggestedSkillSource(
        title = "OpenAI Curated Skills (Legacy)",
        subtitle = "openai/skills · skills/.curated (e.g. gh-address-comments)",
        source = "https://github.com/openai/skills/tree/main/skills/.curated",
        icon = Icons.Outlined.Code
    )
)

private fun skillIcon(name: String, scope: String, pluginId: String?): ImageVector = when {
    !pluginId.isNullOrBlank() -> Icons.Outlined.Extension
    name.contains("review", true) || name.contains("test", true) -> Icons.Outlined.Build
    name.contains("doc", true) || name.contains("note", true) -> Icons.Outlined.Description
    name.contains("cli", true) || name.contains("statusline", true) || name.contains("shell", true) -> Icons.Outlined.Terminal
    scope == "repo" -> Icons.Outlined.FolderOpen
    else -> Icons.Outlined.Code
}

private fun skillToast(msg: String, ok: Boolean = true) =
    AppToastHelper.showToast(msg, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)

/**
 * Settings → Codex → Skills: manages live Codex skills (`skills/list`, `skills/config/write`) alongside GitHub
 * skill installs/updates/removals via [AgentSkillsClient] and curated suggested sources.
 */
@Composable
fun CodexSkillsPage(backend: CodexChatBackend) {
    val scope = rememberCoroutineScope()
    val codexSkills by backend.skillsList.collectAsState()
    val codexLoading by backend.skillsLoading.collectAsState()
    val codexError by backend.skillsError.collectAsState()

    var folderSkills by remember { mutableStateOf<List<AgentSkillDto>>(emptyList()) }
    var skillsDir by remember { mutableStateOf("") }
    var folderError by remember { mutableStateOf<String?>(null) }
    var folderLoading by remember { mutableStateOf(false) }

    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var showSystem by remember { mutableStateOf(false) }
    val busy = remember { mutableStateMapOf<String, String>() }
    var confirmRemove by remember { mutableStateOf<AgentSkillDto?>(null) }

    var source by remember { mutableStateOf("") }
    var inspecting by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<RepoSkillsInspectResponse?>(null) }
    var findError by remember { mutableStateOf<String?>(null) }
    val picked = remember { mutableStateMapOf<String, Boolean>() }
    var installing by remember { mutableStateOf(false) }
    var aiSetup by remember { mutableStateOf<Pair<String, String?>?>(null) }

    suspend fun reloadFolder() {
        folderLoading = true
        AgentSkillsClient.list(AgentKind.CODEX)
            .onSuccess { folderSkills = it.skills; skillsDir = it.dir; folderError = null }
            .onFailure { folderError = it.message ?: "Could not read skills folder" }
        folderLoading = false
    }

    fun reloadAll(force: Boolean = true) {
        backend.refreshSkills(force = force)
        scope.launch { reloadFolder() }
    }

    LaunchedEffect(Unit) { reloadAll(force = true) }

    fun inspectSource(raw: String) {
        val text = raw.trim()
        if (text.isBlank() || inspecting) return
        source = text
        inspecting = true
        found = null
        findError = null
        scope.launch {
            AgentSkillsClient.inspect(AgentKind.CODEX, text)
                .onSuccess { res ->
                    found = res
                    picked.clear()
                    res.skills.forEach { picked[it.path] = true }
                    if (res.skills.isEmpty() && res.pluginKinds.isEmpty()) {
                        aiSetup = text to "no skills found (no folder with SKILL.md)"
                    }
                }
                .onFailure {
                    val why = it.message ?: "Could not read repository"
                    findError = why
                    if (!why.startsWith("Use owner/repo") && !why.startsWith("Invalid")) aiSetup = text to why
                }
            inspecting = false
        }
    }

    val folderByName = remember(folderSkills) {
        folderSkills.associateBy { it.name.lowercase() }
    }
    val q = query.trim().lowercase()

    // Merge live Codex inventory with folder metadata; also include folder skills not yet reported by Codex.
    val mergedNonSystem = remember(codexSkills, folderSkills, q) {
        val live = codexSkills.filter { it.scope != "system" }
        val seenNames = live.map { it.name.lowercase() }.toSet()
        val extra = folderSkills.filter { it.name.lowercase() !in seenNames }.map { dto ->
            CodexSkillInfo(
                name = dto.name,
                description = dto.description,
                path = dto.path,
                scope = "user",
                enabled = dto.enabled,
                pluginId = if (dto.kind == "plugin") "plugin" else null
            )
        }
        (live + extra).filter {
            q.isEmpty() || "${it.name}\n${it.description}\n${it.scope}\n${it.pluginId.orEmpty()}".lowercase().contains(q)
        }
    }
    val systemSkills = remember(codexSkills, q) {
        codexSkills.filter { it.scope == "system" }.filter {
            q.isEmpty() || "${it.name}\n${it.description}".lowercase().contains(q)
        }
    }
    val loadingAny = codexLoading || folderLoading

    Column(Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = tab, containerColor = Color.Transparent) {
            listOf("Installed", "Discover").forEachIndexed { i, title ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title, fontSize = 13.sp) })
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when (tab) {
                0 -> {
                    item(key = "toolbar") {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CodexCompactInput(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = "Search skills",
                                leadingIcon = Icons.Outlined.Search,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { reloadAll(force = true) }, enabled = !loadingAny, modifier = Modifier.size(40.dp)) {
                                if (loadingAny) CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp, color = CodexAccent)
                                else Icon(Icons.Outlined.Refresh, "Refresh", tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
                            }
                        }
                    }
                    if (!codexError.isNullOrBlank()) item(key = "cxErr") {
                        SkillErrorBanner("Codex skills: $codexError") { reloadAll(force = true) }
                    }
                    if (!folderError.isNullOrBlank()) item(key = "fErr") {
                        SkillErrorBanner("Folder sync: $folderError") { scope.launch { reloadFolder() } }
                    }
                    if (mergedNonSystem.isEmpty() && !loadingAny) item(key = "empty") {
                        ClaudeCard {
                            Text("No custom skills yet", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Open Discover to browse official Codex skills or add one from GitHub.",
                                fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }
                    if (mergedNonSystem.isNotEmpty()) item(key = "userCard") {
                        ClaudeCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Your skills (${mergedNonSystem.size})", fontWeight = FontWeight.Bold, fontSize = 13.5.sp, modifier = Modifier.weight(1f))
                                if (skillsDir.isNotBlank()) Text(
                                    skillsDir.substringAfterLast('/'),
                                    fontSize = 10.5.sp, fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                            }
                            mergedNonSystem.forEachIndexed { idx, sk ->
                                if (idx > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                val dto = folderByName[sk.name.lowercase()]
                                val key = sk.path.ifBlank { sk.name }
                                SkillRow(
                                    skill = sk,
                                    dto = dto,
                                    op = busy[key],
                                    onToggle = { on ->
                                        busy[key] = "toggle"
                                        scope.launch {
                                            val result = if (sk.path.isNotBlank()) {
                                                backend.setCodexSkillEnabled(name = sk.name, path = sk.path, enabled = on)
                                            } else if (dto != null) {
                                                AgentSkillsClient.setEnabled(AgentKind.CODEX, dto.id, on)
                                            } else {
                                                backend.setCodexSkillEnabled(name = sk.name, enabled = on)
                                            }
                                            result
                                                .onSuccess {
                                                    skillToast("${sk.name} turned ${if (on) "on" else "off"}")
                                                    reloadAll(force = true)
                                                }
                                                .onFailure { skillToast(it.message ?: "Could not update ${sk.name}", ok = false) }
                                            busy.remove(key)
                                        }
                                    },
                                    onUpdate = if (dto?.source != null) ({
                                        busy[key] = "update"
                                        scope.launch {
                                            AgentSkillsClient.update(AgentKind.CODEX, dto.id)
                                                .onSuccess { skillToast("${sk.name} updated"); reloadAll(force = true) }
                                                .onFailure { skillToast(it.message ?: "Could not update ${sk.name}", ok = false) }
                                            busy.remove(key)
                                        }
                                    }) else null,
                                    onRemove = if (dto != null) ({ confirmRemove = dto }) else null
                                )
                            }
                        }
                    }
                    if (systemSkills.isNotEmpty()) item(key = "sysCard") {
                        ClaudeCard {
                            Row(
                                Modifier.fillMaxWidth().clickable { showSystem = !showSystem },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Built-in skills (${systemSkills.size})", fontWeight = FontWeight.Bold, fontSize = 13.5.sp, modifier = Modifier.weight(1f))
                                Icon(
                                    if (showSystem) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                    if (showSystem) "Hide" else "Show",
                                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                                )
                            }
                            if (showSystem || q.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                systemSkills.forEachIndexed { idx, sk ->
                                    if (idx > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                    val key = sk.path.ifBlank { sk.name }
                                    SkillRow(
                                        skill = sk,
                                        dto = null,
                                        op = busy[key],
                                        onToggle = { on ->
                                            busy[key] = "toggle"
                                            scope.launch {
                                                backend.setCodexSkillEnabled(name = sk.name, path = sk.path, enabled = on)
                                                    .onSuccess { skillToast("${sk.name} turned ${if (on) "on" else "off"}") }
                                                    .onFailure { skillToast(it.message ?: "Could not update ${sk.name}", ok = false) }
                                                busy.remove(key)
                                            }
                                        },
                                        onUpdate = null,
                                        onRemove = null
                                    )
                                }
                            }
                        }
                    }
                    item(key = "foot") {
                        Text(
                            "Start a new chat to apply skill changes.",
                            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                        )
                    }
                }
                else -> {
                    item(key = "githubAdd") {
                        ClaudeCard {
                            Text("Add from GitHub", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text(
                                "Enter owner/repo or a GitHub folder URL containing SKILL.md.",
                                fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CodexCompactInput(
                                    value = source,
                                    onValueChange = { source = it; findError = null },
                                    placeholder = "owner/repo or github.com link",
                                    leadingIcon = Icons.Outlined.Link,
                                    enabled = !installing,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = { inspectSource(source) }),
                                    modifier = Modifier.weight(1f)
                                )
                                Button(
                                    onClick = { inspectSource(source) },
                                    enabled = source.isNotBlank() && !inspecting && !installing,
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = CodexAccent, contentColor = Color.White),
                                    modifier = Modifier.heightIn(min = 42.dp)
                                ) {
                                    if (inspecting) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                                    else Text("Find", fontSize = 13.sp)
                                }
                            }
                            findError?.let { err ->
                                Text(err, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp))
                                SetupWithAiLink(CodexAccent) { aiSetup = source.trim() to err }
                            }
                            found?.let { res ->
                                Spacer(Modifier.height(10.dp))
                                if (res.skills.isEmpty()) {
                                    Text(
                                        if ("codex-plugin" in res.pluginKinds || "claude-marketplace" in res.pluginKinds)
                                            "This repository is a plugin marketplace. Add it in Codex → Plugins → Marketplaces."
                                        else "No skills with SKILL.md found in ${res.repo}.",
                                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
                                    )
                                    if (res.pluginKinds.isEmpty()) {
                                        SetupWithAiLink(CodexAccent) { aiSetup = source.trim() to "no SKILL.md folders found" }
                                    }
                                } else {
                                    val count = picked.values.count { it }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("${res.skills.size} skill(s) in ${res.repo}", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                        if (res.skills.size > 1) TextButton(onClick = {
                                            val all = count < res.skills.size
                                            res.skills.forEach { picked[it.path] = all }
                                        }, enabled = !installing) {
                                            Text(if (count < res.skills.size) "Select all" else "None", fontSize = 12.sp)
                                        }
                                    }
                                    res.skills.forEach { s ->
                                        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                                        Row(
                                            verticalAlignment = Alignment.Top,
                                            modifier = Modifier.toggleRowSemantics(picked[s.path] == true, { picked[s.path] = it }, role = Role.Checkbox, enabled = !installing)
                                        ) {
                                            Checkbox(
                                                checked = picked[s.path] == true,
                                                onCheckedChange = { picked[s.path] = it },
                                                enabled = !installing,
                                                colors = CheckboxDefaults.colors(checkedColor = CodexAccent),
                                                modifier = Modifier.mergedIntoRow()
                                            )
                                            Column(Modifier.weight(1f).padding(top = 10.dp)) {
                                                Text(s.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                                if (s.description.isNotBlank()) Text(
                                                    s.description, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                                                )
                                                when {
                                                    s.sameSource -> Text("Already added · updates it", fontSize = 10.5.sp, color = CodexAccent)
                                                    s.exists -> Text("Replaces existing ${s.id}", fontSize = 10.5.sp, color = QuotaAmber)
                                                }
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = {
                                                val paths = res.skills.filter { picked[it.path] == true }.map { it.path }
                                                installing = true
                                                scope.launch {
                                                    AgentSkillsClient.install(AgentKind.CODEX, source.trim(), paths, replace = true)
                                                        .onSuccess { r ->
                                                            skillToast("Added ${r.installed.size} skill(s)")
                                                            found = null
                                                            source = ""
                                                            reloadAll(force = true)
                                                            tab = 0
                                                        }
                                                        .onFailure { e ->
                                                            skillToast(e.message ?: "Could not add skills", ok = false)
                                                            aiSetup = source.trim() to (e.message ?: "install failed")
                                                        }
                                                    installing = false
                                                }
                                            },
                                            enabled = count > 0 && !installing,
                                            shape = RoundedCornerShape(12.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = CodexAccent, contentColor = Color.White)
                                        ) {
                                            if (installing) {
                                                CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp, color = Color.White)
                                                Spacer(Modifier.width(6.dp))
                                                Text("Adding…", fontSize = 12.5.sp)
                                            } else Text("Add $count", fontSize = 12.5.sp)
                                        }
                                        TextButton(onClick = { found = null }, enabled = !installing) { Text("Cancel") }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "suggested") {
                        Text(
                            "Suggested sources",
                            fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    SUGGESTED_CODEX_SKILL_SOURCES.forEach { item ->
                        item(key = "sug_${item.source}") {
                            ClaudeCard {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CodexIconBadge(item.icon, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f))
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(item.title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(item.subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    OutlinedButton(
                                        onClick = { inspectSource(item.source) },
                                        enabled = !inspecting && !installing,
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                        modifier = Modifier.heightIn(min = 34.dp)
                                    ) {
                                        Icon(Icons.Outlined.Download, null, Modifier.size(14.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Browse", fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    aiSetup?.let { (src, why) -> SetupWithAiDialog(src, AgentKind.CODEX, why) { aiSetup = null } }

    confirmRemove?.let { s ->
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            title = { Text("Remove ${s.name}?") },
            text = { Text("Deletes ${s.path}.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = null
                    val key = s.path.ifBlank { s.name }
                    busy[key] = "remove"
                    scope.launch {
                        AgentSkillsClient.remove(AgentKind.CODEX, s.id)
                            .onSuccess { skillToast("${s.name} removed"); reloadAll(force = true) }
                            .onFailure { skillToast(it.message ?: "Could not remove ${s.name}", ok = false) }
                        busy.remove(key)
                    }
                }) { Text("Remove", color = QuotaRed) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun SkillErrorBanner(message: String, onRetry: () -> Unit) {
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.error.copy(alpha = 0.08f), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(message, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Retry", fontSize = 12.sp) }
        }
    }
}

@Composable
private fun SkillRow(
    skill: CodexSkillInfo,
    dto: AgentSkillDto?,
    op: String?,
    onToggle: (Boolean) -> Unit,
    onUpdate: (() -> Unit)?,
    onRemove: (() -> Unit)?
) {
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    Row(verticalAlignment = Alignment.CenterVertically) {
        CodexIconBadge(
            icon = skillIcon(skill.name, skill.scope, skill.pluginId),
            tint = if (skill.enabled) CodexAccent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            size = 30.dp,
            iconSize = 16.dp
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f).alpha(if (skill.enabled) 1f else 0.55f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(skill.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                val badge = when {
                    !skill.pluginId.isNullOrBlank() -> "Plugin"
                    skill.scope == "repo" -> "Project"
                    skill.scope == "system" -> "Built-in"
                    else -> null
                }
                badge?.let {
                    Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)) {
                        Text(it, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, color = muted, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
                    }
                }
            }
            if (skill.description.isNotBlank()) {
                Text(skill.description, fontSize = 11.sp, color = muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            dto?.source?.let { src ->
                Text(
                    "github.com/${src.repo}" + (if (src.path.isNotBlank()) " · ${src.path}" else ""),
                    fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.42f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (op != null) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = CodexAccent)
        } else {
            if (onUpdate != null) IconButton(onClick = onUpdate, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Outlined.Refresh, "Update from GitHub", tint = CodexAccent, modifier = Modifier.size(17.dp))
            }
            if (onRemove != null) IconButton(onClick = onRemove, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Outlined.Delete, "Remove", tint = QuotaRed.copy(alpha = 0.85f), modifier = Modifier.size(17.dp))
            }
            Switch(
                checked = skill.enabled,
                onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(checkedTrackColor = CodexAccent),
                modifier = Modifier.semantics { contentDescription = skill.name }
            )
        }
    }
}
