package com.example.gemini.ui.settings

import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.example.gemini.data.remote.dto.BuildWithGooglePluginItemDto
import com.example.gemini.data.remote.dto.InstalledPluginDto
import com.example.gemini.data.remote.dto.SkillDefinitionDto
import com.example.gemini.data.skills.AgentSkillDto
import com.example.gemini.data.skills.AgentSkillsClient
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.theme.*
import com.example.gemini.ui.components.AgyAccent
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.LocalTalkBackOn
import com.example.gemini.ui.components.MarkdownContent
import com.example.gemini.ui.components.a11yMinTouchTarget
import com.example.gemini.ui.settings.search.SearchableSetting
import com.example.gemini.ui.settings.search.searchableSetting
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillsAndPluginsSubScreen(
    skills: List<SkillDefinitionDto>,
    isSkillsLoading: Boolean,
    skillsFilterScope: String,
    onSetSkillsFilterScope: (String) -> Unit,
    onRefreshSkills: () -> Unit,
    installedPlugins: List<InstalledPluginDto>,
    isInstalledPluginsLoading: Boolean,
    onRefreshInstalledPlugins: () -> Unit,
    googlePlugins: List<BuildWithGooglePluginItemDto>,
    isGooglePluginsLoading: Boolean,
    installingGooglePluginId: String?,
    deletingPluginId: String? = null,
    onRefreshGooglePlugins: () -> Unit,
    onInstallGooglePlugin: (String, String) -> Unit,
    onDeletePlugin: (String, String) -> Unit = { _, _ -> },
    statusMessage: String?,
    errorMessage: String?,
    onClearStatus: () -> Unit,
    cardBg: Color,
    cardBorder: BorderStroke
) {
    var selectedTab by remember { mutableIntStateOf(0) } // 0: Skills, 1: Installed Plugins, 2: Google Marketplace
    var selectedSkillForDetail by remember { mutableStateOf<SkillDefinitionDto?>(null) }
    var showSkillsFromGitHub by remember { mutableStateOf(false) }
    var showPluginFromGitHub by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        onRefreshSkills()
        onRefreshInstalledPlugins()
        onRefreshGooglePlugins()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Status/Error Banners
            if (!errorMessage.isNullOrBlank()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.12f)),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                        Text(text = errorMessage, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
                        IconButton(onClick = onClearStatus, modifier = Modifier.a11yMinTouchTarget(LocalTalkBackOn.current).size(24.dp)) {
                            Icon(Icons.Default.Close, contentDescription = "Dismiss", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            if (!statusMessage.isNullOrBlank()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = QuotaGreen.copy(alpha = 0.12f)),
                    border = BorderStroke(1.dp, QuotaGreen.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.CheckCircle, contentDescription = null, tint = QuotaGreen, modifier = Modifier.size(18.dp))
                        Text(text = statusMessage, fontSize = 12.5.sp, color = QuotaGreen, modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
                        IconButton(onClick = onClearStatus, modifier = Modifier.a11yMinTouchTarget(LocalTalkBackOn.current).size(24.dp)) {
                            Icon(Icons.Default.Close, contentDescription = "Dismiss", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            // Top Navigation Tabs
            TabRow(
                selectedTabIndex = selectedTab,
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurface,
                indicator = { tabPositions ->
                    if (selectedTab in tabPositions.indices) {
                        TabRowDefaults.SecondaryIndicator(
                            modifier = with(TabRowDefaults) { Modifier.tabIndicatorOffset(tabPositions[selectedTab]) },
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                },
                divider = { HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)) }
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Outlined.Psychology, contentDescription = null, modifier = Modifier.size(15.dp))
                            Text(
                                "Skills (${skills.size})",
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = if (selectedTab == 0) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Outlined.Extension, contentDescription = null, modifier = Modifier.size(15.dp))
                            Text(
                                "Plugins (${installedPlugins.size})",
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = if (selectedTab == 1) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    modifier = Modifier.searchableSetting(SettingsSection.SKILLS_PLUGINS, "Store", keywords = "google official plugins catalog marketplace"),
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Outlined.Storefront, contentDescription = null, modifier = Modifier.size(15.dp))
                            Text(
                                "Store",
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = if (selectedTab == 2) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                )
            }

            // Tab Content
            when (selectedTab) {
                0 -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SearchableSetting(SettingsSection.SKILLS_PLUGINS, "Add skills from GitHub", hint = "Pick skills from any repository; update or remove the ones you added", keywords = "repository install skill") {
                        GitHubActionRow(
                            "Add skills from GitHub", "Pick skills from any repository; update or remove the ones you added",
                            "From GitHub", AgyAccent
                        ) { showSkillsFromGitHub = true }
                    }
                    SkillsTabView(
                        skills = skills,
                        isLoading = isSkillsLoading,
                        filterScope = skillsFilterScope,
                        onSetScope = onSetSkillsFilterScope,
                        onRefresh = onRefreshSkills,
                        onSkillClick = { selectedSkillForDetail = it }
                    )
                }
                1 -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SearchableSetting(SettingsSection.SKILLS_PLUGINS, "Install a plugin from GitHub", hint = "Expert or Claude Code plugins, with agy's own installer", keywords = "repository plugin add") {
                        GitHubActionRow(
                            "Install a plugin from GitHub", "Expert or Claude Code plugins, with agy's own installer",
                            "From GitHub", AgyAccent
                        ) { showPluginFromGitHub = true }
                    }
                    InstalledPluginsTabView(
                        plugins = installedPlugins,
                        isLoading = isInstalledPluginsLoading,
                        deletingPluginId = deletingPluginId,
                        onRefresh = onRefreshInstalledPlugins,
                        onDeletePlugin = onDeletePlugin,
                        onSkillClick = { skillName ->
                            val matching = skills.find { it.name.equals(skillName, ignoreCase = true) }
                            if (matching != null) {
                                selectedSkillForDetail = matching
                            }
                        }
                    )
                }
                2 -> GooglePluginsStoreTabView(
                    catalog = googlePlugins,
                    isLoading = isGooglePluginsLoading,
                    installedPlugins = installedPlugins,
                    installingPluginId = installingGooglePluginId,
                    onRefresh = onRefreshGooglePlugins,
                    onInstall = onInstallGooglePlugin
                )
            }
        }
    }

    if (showSkillsFromGitHub) {
        AgentSkillsDialog(AgentKind.AGY, AgyAccent, "Expert skills") {
            showSkillsFromGitHub = false
            onRefreshSkills()
        }
    }
    if (showPluginFromGitHub) {
        AgyGitHubPluginDialog(
            accent = AgyAccent,
            onInstalled = { onRefreshInstalledPlugins(); onRefreshSkills() },
            onDismiss = { showPluginFromGitHub = false }
        )
    }

    // Detail Dialog for Skill Markdown
    selectedSkillForDetail?.let { skill ->
        SkillDetailMarkdownDialog(
            skill = skill,
            onDismiss = { selectedSkillForDetail = null }
        )
    }
}

// ==================== TAB 1: SKILLS LIST & SCOPE ====================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SkillsTabView(
    skills: List<SkillDefinitionDto>,
    isLoading: Boolean,
    filterScope: String,
    onSetScope: (String) -> Unit,
    onRefresh: () -> Unit,
    onSkillClick: (SkillDefinitionDto) -> Unit
) {
    val scope = rememberCoroutineScope()
    var userDir by remember { mutableStateOf("") }
    var userSkills by remember { mutableStateOf<List<AgentSkillDto>>(emptyList()) }
    var toggling by remember { mutableStateOf<String?>(null) }
    suspend fun loadUserSkills() {
        AgentSkillsClient.list(AgentKind.AGY).onSuccess { userDir = it.dir; userSkills = it.skills }
    }
    LaunchedEffect(skills) { loadUserSkills() }
    val prefix = userDir.trimEnd('/').let { if (it.isBlank()) "" else "$it/" }
    fun idOf(path: String): String? {
        val p = path.removePrefix("file://")
        return if (prefix.isNotEmpty() && p.startsWith(prefix)) p.removePrefix(prefix).substringBefore('/').takeIf { it.isNotBlank() } else null
    }
    val userIds = userSkills.map { it.id }.toSet()
    val offIds = userSkills.filter { !it.enabled }.map { it.id }.toSet()
    val shown = skills.filter { s -> idOf(s.path)?.let { it !in offIds } ?: true }
    val offSkills = if (filterScope == "WORKSPACE") emptyList() else userSkills.filter { !it.enabled }
    fun toggle(id: String, name: String, on: Boolean) {
        toggling = id
        scope.launch {
            AgentSkillsClient.setEnabled(AgentKind.AGY, id, on)
                .onSuccess {
                    AppToastHelper.showToast(if (on) "$name turned on: start a new chat to use it" else "$name turned off: new chats won't load it", ChatToastType.SUCCESS)
                }
                .onFailure { AppToastHelper.showToast("Could not change $name: ${it.message.orEmpty()}", ChatToastType.ERROR) }
            loadUserSkills()
            toggling = null
            onRefresh()
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Scope Filter Row (single-line horizontal scroll so chips never wrap on compact phones)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val chipColors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.onSurface,
                    selectedLabelColor = MaterialTheme.colorScheme.surface,
                    selectedLeadingIconColor = MaterialTheme.colorScheme.surface
                )
                FilterChip(
                    selected = filterScope == "GLOBAL",
                    onClick = { onSetScope("GLOBAL") },
                    label = { Text("Global", fontSize = 11.5.sp, maxLines = 1, softWrap = false) },
                    leadingIcon = if (filterScope == "GLOBAL") {
                        { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(13.dp)) }
                    } else null,
                    colors = chipColors,
                    shape = RoundedCornerShape(8.dp)
                )
                FilterChip(
                    selected = filterScope == "WORKSPACE",
                    onClick = { onSetScope("WORKSPACE") },
                    label = { Text("Project", fontSize = 11.5.sp, maxLines = 1, softWrap = false) },
                    leadingIcon = if (filterScope == "WORKSPACE") {
                        { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(13.dp)) }
                    } else null,
                    colors = chipColors,
                    shape = RoundedCornerShape(8.dp)
                )
                FilterChip(
                    selected = filterScope == "ALL",
                    onClick = { onSetScope("ALL") },
                    label = { Text("All", fontSize = 11.5.sp, maxLines = 1, softWrap = false) },
                    colors = chipColors,
                    shape = RoundedCornerShape(8.dp)
                )
            }

            IconButton(onClick = onRefresh, modifier = Modifier.a11yMinTouchTarget(LocalTalkBackOn.current).size(32.dp)) {
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp).semantics { contentDescription = "Loading…" }, strokeWidth = 2.dp, color = GeminiBlue)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", modifier = Modifier.size(18.dp))
                }
            }
        }

        if (isLoading && skills.isEmpty() && offSkills.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.semantics { contentDescription = "Loading…" }, color = GeminiBlue)
            }
        } else if (shown.isEmpty() && offSkills.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    text = if (filterScope == "WORKSPACE") "No workspace-scoped skills (.agents/skills/) found for active project." else "No skills discovered.",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
        } else {
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            val bounce = com.example.gemini.ui.components.rememberBouncyLazyScroll(listState)
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().then(bounce.modifier),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                userScrollEnabled = bounce.userScrollEnabled,
                overscrollEffect = bounce.overscrollEffect
            ) {
                items(shown.distinctBy { it.path.ifBlank { it.name } }, key = { it.path.ifBlank { it.name } }) { skill ->
                    val id = idOf(skill.path)?.takeIf { it in userIds }
                    SkillItemCard(
                        skill = skill, onClick = { onSkillClick(skill) },
                        enabled = if (id != null) true else null, busy = id != null && toggling == id,
                        onToggle = id?.let { i -> { on: Boolean -> toggle(i, skill.name, on) } }
                    )
                }
                items(offSkills, key = { "off_" + it.id }) { s ->
                    SkillItemCard(
                        skill = SkillDefinitionDto(path = s.path + "/SKILL.md", name = s.id, displayName = s.name, description = s.description),
                        onClick = {}, enabled = false, busy = toggling == s.id,
                        onToggle = { on -> toggle(s.id, s.name, on) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SkillItemCard(
    skill: SkillDefinitionDto,
    onClick: () -> Unit,
    enabled: Boolean? = null,
    busy: Boolean = false,
    onToggle: ((Boolean) -> Unit)? = null
) {
    val categoryColor = when (skill.discoveryCategory) {
        "DISCOVERY_CATEGORY_BUILTIN" -> ClaudeTerracotta
        "DISCOVERY_CATEGORY_INSTALLED" -> GeminiBlue
        "DISCOVERY_CATEGORY_WORKSPACE" -> QuotaGreen
        else -> com.example.gemini.theme.AppColors.accentAlt
    }

    val categoryBadgeText = when (skill.discoveryCategory) {
        "DISCOVERY_CATEGORY_BUILTIN" -> "Built-in"
        "DISCOVERY_CATEGORY_INSTALLED" -> "Installed Plugin"
        "DISCOVERY_CATEGORY_WORKSPACE" -> "Workspace"
        else -> "Global"
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    if (!skill.logo.isNullOrBlank()) {
                        AsyncImage(
                            model = skill.logo,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp)
                        )
                    }

                    Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "/${skill.name}",
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (!skill.displayName.isNullOrBlank() && skill.displayName != skill.name) {
                                Text(
                                    text = "(${skill.displayName})",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (!skill.pluginName.isNullOrBlank()) {
                            Text(
                                text = "from ${skill.pluginName}",
                                fontSize = 11.sp,
                                color = GeminiBlue,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = categoryColor.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, categoryColor.copy(alpha = 0.3f))
                ) {
                    Text(
                        text = categoryBadgeText,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = categoryColor,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                if (onToggle != null && enabled != null) {
                    Spacer(Modifier.width(6.dp))
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp).semantics { contentDescription = "Working…" }, strokeWidth = 2.dp, color = AgyAccent)
                    else Switch(
                        checked = enabled, onCheckedChange = onToggle, colors = SwitchDefaults.colors(checkedTrackColor = AgyAccent),
                        modifier = Modifier.semantics { contentDescription = "/${skill.name}" }
                    )
                }
            }

            if (enabled == false) Text(
                "Off: kept aside, Expert doesn't load it",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
            )

            Text(
                text = skill.description.ifBlank { "Agent capability instructions and workflows" },
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = skill.path.ifBlank { skill.discoveredIn },
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (enabled != false) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("View SKILL.md", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
                    Icon(Icons.Default.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

// ==================== TAB 2: INSTALLED PLUGINS ====================

@Composable
private fun InstalledPluginsTabView(
    plugins: List<InstalledPluginDto>,
    isLoading: Boolean,
    deletingPluginId: String?,
    onRefresh: () -> Unit,
    onDeletePlugin: (String, String) -> Unit,
    onSkillClick: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var states by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var toggling by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(plugins) { AgentSkillsClient.agyPluginStates().onSuccess { states = it } }
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Installed Bundles & Extensions",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                modifier = Modifier.semantics { heading() }
            )
            IconButton(onClick = onRefresh, modifier = Modifier.a11yMinTouchTarget(LocalTalkBackOn.current).size(32.dp)) {
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp).semantics { contentDescription = "Loading…" }, strokeWidth = 2.dp, color = GeminiBlue)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", modifier = Modifier.size(18.dp))
                }
            }
        }

        if (isLoading && plugins.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.semantics { contentDescription = "Loading…" }, color = GeminiBlue)
            }
        } else if (plugins.isEmpty()) {
            Box(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.TopStart) {
                Text("No plugin bundles installed in ~/.gemini/config/plugins/.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }
        } else {
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            val bounce = com.example.gemini.ui.components.rememberBouncyLazyScroll(listState)
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().then(bounce.modifier),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                userScrollEnabled = bounce.userScrollEnabled,
                overscrollEffect = bounce.overscrollEffect
            ) {
                items(plugins.distinctBy { it.name }, key = { it.name }) { plugin ->
                    val title = plugin.displayName.ifBlank { plugin.name }
                    InstalledPluginCard(
                        plugin = plugin,
                        isDeleting = deletingPluginId == plugin.name,
                        onDelete = { onDeletePlugin(plugin.name, title) },
                        onSkillClick = onSkillClick,
                        enabled = states[plugin.name] != false,
                        toggling = toggling == plugin.name,
                        onToggle = { on ->
                            toggling = plugin.name
                            scope.launch {
                                AgentSkillsClient.setAgyPluginEnabled(plugin.name, on)
                                    .onSuccess {
                                        AppToastHelper.showToast(if (on) "$title turned on: start a new chat to use it" else "$title turned off: new chats won't load it", ChatToastType.SUCCESS)
                                    }
                                    .onFailure { AppToastHelper.showToast("Could not change $title: ${it.message.orEmpty()}", ChatToastType.ERROR) }
                                AgentSkillsClient.agyPluginStates().onSuccess { states = it }
                                toggling = null
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun InstalledPluginCard(
    plugin: InstalledPluginDto,
    isDeleting: Boolean,
    onDelete: () -> Unit,
    onSkillClick: (String) -> Unit,
    enabled: Boolean = true,
    toggling: Boolean = false,
    onToggle: ((Boolean) -> Unit)? = null
) {
    var showDeleteConfirmDialog by remember { mutableStateOf(false) }

    if (showDeleteConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirmDialog = false },
            title = { Text("Delete Plugin?") },
            text = {
                Text("Are you sure you want to delete '${plugin.displayName.ifBlank { plugin.name }}' (${plugin.name})? This will remove its bundled skills from ~/.gemini/config/plugins/.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirmDialog = false
                        onDelete()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirmDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (plugin.logo.isNotBlank()) {
                    AsyncImage(
                        model = plugin.logo,
                        contentDescription = null,
                        modifier = Modifier.size(36.dp)
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(GeminiBlue.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Outlined.Extension, contentDescription = null, tint = GeminiBlue, modifier = Modifier.size(20.dp))
                    }
                }

                Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = plugin.displayName.ifBlank { plugin.name },
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (plugin.version.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                            ) {
                                Text(
                                    text = "v${plugin.version}",
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = plugin.name,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (plugin.isGlobal) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = GeminiBlue.copy(alpha = 0.12f)
                    ) {
                        Text(
                            text = "Global",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = GeminiBlue,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                if (onToggle != null) {
                    if (toggling) CircularProgressIndicator(Modifier.size(18.dp).semantics { contentDescription = "Working…" }, strokeWidth = 2.dp, color = AgyAccent)
                    else Switch(
                        checked = enabled, onCheckedChange = onToggle, enabled = !isDeleting, colors = SwitchDefaults.colors(checkedTrackColor = AgyAccent),
                        modifier = Modifier.semantics { contentDescription = plugin.displayName.ifBlank { plugin.name } }
                    )
                }

                IconButton(
                    onClick = { showDeleteConfirmDialog = true },
                    enabled = !isDeleting,
                    modifier = Modifier.a11yMinTouchTarget(LocalTalkBackOn.current).size(32.dp)
                ) {
                    if (isDeleting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp).semantics { contentDescription = "Removing…" },
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else {
                        Icon(
                            Icons.Outlined.Delete,
                            contentDescription = "Delete Plugin",
                            tint = MaterialTheme.colorScheme.error.copy(alpha = 0.8f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Text(
                text = plugin.description,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
            )

            // Exposed Skills
            if (plugin.skills.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Bundled Skills (${plugin.skills.size}):",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(plugin.skills) { s ->
                            AssistChip(
                                onClick = { onSkillClick(s.name) },
                                label = { Text("/${s.name}", fontSize = 11.sp, fontFamily = FontFamily.Monospace) },
                                leadingIcon = { Icon(Icons.Outlined.Extension, contentDescription = null, modifier = Modifier.size(12.dp)) },
                                shape = RoundedCornerShape(6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

// ==================== TAB 3: GOOGLE PLUGINS STORE ====================

@Composable
private fun GooglePluginsStoreTabView(
    catalog: List<BuildWithGooglePluginItemDto>,
    isLoading: Boolean,
    installedPlugins: List<InstalledPluginDto>,
    installingPluginId: String?,
    onRefresh: () -> Unit,
    onInstall: (String, String) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Official 'Build with Google' Plugins",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                modifier = Modifier.semantics { heading() }
            )
            IconButton(onClick = onRefresh, modifier = Modifier.a11yMinTouchTarget(LocalTalkBackOn.current).size(32.dp)) {
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp).semantics { contentDescription = "Loading…" }, strokeWidth = 2.dp, color = GeminiBlue)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", modifier = Modifier.size(18.dp))
                }
            }
        }

        if (isLoading && catalog.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = GeminiBlue)
            }
        } else if (catalog.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("No official Google plugins catalog available.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }
        } else {
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            val bounce = com.example.gemini.ui.components.rememberBouncyLazyScroll(listState)
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().then(bounce.modifier),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                userScrollEnabled = bounce.userScrollEnabled,
                overscrollEffect = bounce.overscrollEffect
            ) {
                items(catalog.distinctBy { it.plugin?.uid ?: "" }, key = { it.plugin?.uid ?: "" }) { item ->
                    val p = item.plugin ?: return@items
                    val isInstalled = installedPlugins.any { it.name.equals(p.uid, ignoreCase = true) }
                    val isInstalling = installingPluginId == p.uid

                    GoogleCatalogPluginCard(
                        item = item,
                        isInstalled = isInstalled,
                        isInstalling = isInstalling,
                        onInstall = { onInstall(p.uid, p.name) }
                    )
                }
            }
        }
    }
}

@Composable
private fun GoogleCatalogPluginCard(
    item: BuildWithGooglePluginItemDto,
    isInstalled: Boolean,
    isInstalling: Boolean,
    onInstall: () -> Unit
) {
    val p = item.plugin ?: return

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = p.name,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                    Text(
                        text = p.uid,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (isInstalled) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f), modifier = Modifier.size(14.dp))
                            Text("Installed", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
                        }
                    }
                } else {
                    Button(
                        onClick = onInstall,
                        enabled = !isInstalling,
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = GeminiBlue,
                            disabledContainerColor = GeminiBlue.copy(alpha = 0.65f),
                            disabledContentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.a11yMinTouchTarget(LocalTalkBackOn.current).height(32.dp)
                    ) {
                        if (isInstalling) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(13.dp).semantics { contentDescription = "Installing…" },
                                    strokeWidth = 2.dp,
                                    color = Color.White
                                )
                                Text("Installing", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                            }
                        } else {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Install", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            Text(
                text = p.description,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
            )

            // Available versions or tool bindings
            if (item.versionShas.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Versions:",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                    Text(
                        text = item.versionShas.keys.take(3).joinToString(", ") + if (item.versionShas.size > 3) "..." else "",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                }
            }
        }
    }
}

// ==================== SKILL DETAIL MARKDOWN DIALOG ====================

@Composable
fun SkillDetailMarkdownDialog(
    skill: SkillDefinitionDto,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.85f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "/${skill.name}",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (!skill.displayName.isNullOrBlank()) {
                                Text(
                                    text = "• ${skill.displayName}",
                                    fontSize = 14.sp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                )
                            }
                        }
                        Text(
                            text = skill.path.ifBlank { skill.discoveredIn },
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close")
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

                // Markdown Renderer
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    if (skill.content.isNotBlank()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                        ) {
                            MarkdownContent(content = skill.content)
                        }
                    } else {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("No markdown content found in SKILL.md", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                        }
                    }
                }
            }
        }
    }
}
