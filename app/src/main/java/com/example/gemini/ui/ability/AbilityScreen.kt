package com.example.gemini.ui.ability

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import com.example.gemini.data.agent.AgentSystemPrompts
import com.example.gemini.data.agent.agy.AgyCloud
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.McpServerState
import com.example.gemini.theme.AppColors
import com.example.gemini.theme.isAppInDarkTheme
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.accent
import com.example.gemini.ui.components.label
import kotlinx.coroutines.launch

private data class ConnectorEntry(
    val id: String,
    val name: String,
    val subtitle: String,
    val iconUrl: String,
    val fallbackIcon: ImageVector,
    val accent: Color
)

private val KNOWN_CONNECTORS = listOf(
    ConnectorEntry("gmail", "Gmail", "Read & send email via Google Workspace MCP", "https://api.iconify.design/logos/google-gmail.svg", Icons.Outlined.Email, Color(0xFFEA4335)),
    ConnectorEntry("github", "GitHub", "Repos, issues, PRs & code actions", "https://api.iconify.design/simple-icons/github.svg", Icons.Outlined.Code, Color(0xFF1F2937)),
    ConnectorEntry("drive", "Google Drive", "Files, Docs & Drive search", "https://api.iconify.design/logos/google-drive.svg", Icons.Outlined.CloudQueue, Color(0xFF0F9D58)),
    ConnectorEntry("calendar", "Calendar", "Events, scheduling & reminders", "https://api.iconify.design/logos/google-calendar.svg", Icons.Outlined.CalendarToday, Color(0xFF4285F4)),
    ConnectorEntry("browser", "Browser", "In-app live web control & automation", "https://api.iconify.design/lucide/globe.svg", Icons.Outlined.Language, Color(0xFF0284C7)),
    ConnectorEntry("android", "Android Device", "Tap, read screen, apps & notifications", "https://api.iconify.design/logos/android-icon.svg", Icons.Outlined.PhoneAndroid, Color(0xFF3DDC84))
)

/**
 * Unified Ability hub (AntiGem v3 clean grouped cards, Aura style):
 * Scoped strictly to currently enabled/active agents with 4 sections:
 * 1. Connectors (real icons, wired to MCP servers)
 * 2. MCP Servers (including custom user-added MCPs like `web2api`)
 * 3. Skills (opens the active agent's skills screen)
 * 4. Make Custom Agent (system prompt, instructions & rules per active agent)
 */
@Composable
fun AbilityScreen(
    enabledAgents: Set<AgentKind>,
    mcpServers: List<McpServerState>,
    onBack: () -> Unit,
    onOpenMcpSettings: (AgentKind) -> Unit,
    onOpenSkillsSettings: (AgentKind) -> Unit,
    onOpenConnectorsSettings: () -> Unit
) {
    BackHandler(onBack = onBack)
    val isDark = isAppInDarkTheme()
    val bgColor = if (isDark) Color(0xFF0E0E10) else Color(0xFFF5F5F7)
    val cardBg = if (isDark) Color(0xFF1C1C20) else Color.White
    val cardBorder = if (isDark) Color(0x1FFFFFFF) else Color(0x10000000)
    val dividerColor = if (isDark) Color(0x18FFFFFF) else Color(0x0E000000)
    val textPrimary = if (isDark) Color(0xFFEDEDED) else Color(0xFF141416)
    val textSecondary = if (isDark) Color(0xFFA1A1AA) else Color(0xFF6B7280)

    val activeAgents = remember(enabledAgents) {
        enabledAgents.filter { !it.isLegacy }.sortedBy { AgentKind.entries.indexOf(it) }
    }
    var selectedAgent by remember(activeAgents) {
        mutableStateOf(activeAgents.firstOrNull() ?: AgentKind.AGY)
    }

    val savedPrompts by AgentSystemPrompts.prompts.collectAsState()
    val currentPrompt = savedPrompts[selectedAgent].orEmpty()
    var draftPrompt by remember(selectedAgent, currentPrompt) { mutableStateOf(currentPrompt) }
    val isDirty = draftPrompt.trim() != currentPrompt.trim()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current

    // Real Antigravity Cloud Connectors (AgyCloud.plugins()) — live OAuth status, icons & connect/disconnect
    var cloudPlugins by remember { mutableStateOf<List<AgyCloud.CloudPlugin>>(emptyList()) }
    var cloudError by remember { mutableStateOf<String?>(null) }
    var cloudLoading by remember { mutableStateOf(false) }
    var cloudReload by remember { mutableIntStateOf(0) }
    var connectingInBrowser by remember { mutableStateOf(false) }
    var showAllConnectors by remember { mutableStateOf(false) }
    var disconnectingPlugin by remember { mutableStateOf<AgyCloud.CloudPlugin?>(null) }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, connectingInBrowser) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME && connectingInBrowser) {
                connectingInBrowser = false
                cloudReload++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(cloudReload) {
        cloudLoading = true
        AgyCloud.plugins()
            .onSuccess { cloudPlugins = it; cloudError = null }
            .onFailure { cloudError = it.message }
        cloudLoading = false
    }

    fun startCloudConnect(pluginId: String, name: String) {
        scope.launch {
            AgyCloud.connectUrl(pluginId)
                .onSuccess { url ->
                    runCatching { uriHandler.openUri(url) }
                        .onSuccess {
                            connectingInBrowser = true
                            AppToastHelper.showToast("Opening $name sign-in in browser…", ChatToastType.INFO)
                        }
                        .onFailure { AppToastHelper.showToast("Could not open browser for $name", ChatToastType.ERROR) }
                }
                .onFailure { AppToastHelper.showToast("Connect failed: ${it.message ?: "unknown"}", ChatToastType.ERROR) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Header
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                onClick = onBack,
                shape = CircleShape,
                color = cardBg,
                border = BorderStroke(0.8.dp, cardBorder),
                shadowElevation = if (isDark) 0.dp else 2.dp,
                modifier = Modifier
                    .size(42.dp)
                    .align(Alignment.CenterStart)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back",
                        tint = textPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Text(
                text = "Ability",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = textPrimary
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Active agent filter strip (only shows enabled agents)
            if (activeAgents.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    activeAgents.forEach { agent ->
                        val isSel = agent == selectedAgent
                        val acc = agent.accent()
                        Surface(
                            onClick = { selectedAgent = agent },
                            shape = RoundedCornerShape(50),
                            color = if (isSel) (if (isDark) Color(0xFF2D2D34) else Color.White) else Color.Transparent,
                            border = BorderStroke(
                                if (isSel) 1.dp else 0.7.dp,
                                if (isSel) acc.copy(alpha = 0.65f) else cardBorder
                            ),
                            shadowElevation = if (isSel && !isDark) 2.dp else 0.dp
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(acc)
                                )
                                Text(
                                    text = agent.label(),
                                    fontSize = 12.5.sp,
                                    fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (isSel) textPrimary else textSecondary,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            // 1. Connectors (real Antigravity OAuth connectors with live status, real icons & Connect/Disconnect)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    SectionLabel("Connectors", textSecondary)
                    if (cloudLoading) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.8.dp, color = textSecondary)
                    } else {
                        IconButton(onClick = { cloudReload++ }, modifier = Modifier.size(26.dp)) {
                            Icon(Icons.Outlined.Refresh, contentDescription = "Refresh connectors", tint = textSecondary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cardBg,
                    border = BorderStroke(0.8.dp, cardBorder),
                    shadowElevation = if (isDark) 0.dp else 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        KNOWN_CONNECTORS.forEachIndexed { idx, item ->
                            val cloudMatch = cloudPlugins.firstOrNull { p ->
                                p.id.equals(item.id, true) ||
                                    p.name.contains(item.id, ignoreCase = true) ||
                                    p.name.contains(item.name, ignoreCase = true)
                            }
                            val mcpConnected = (item.id == "browser" || item.id == "android") && mcpServers.any { srv ->
                                srv.isEnabled && (srv.name.contains(item.id, ignoreCase = true) || srv.name.contains(item.name, ignoreCase = true))
                            }
                            val isConnected = cloudMatch?.connected == true || mcpConnected
                            val isExpired = cloudMatch?.expired == true
                            val statusText = when {
                                cloudMatch?.connected == true -> "Connected" + (cloudMatch.account.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                                isExpired -> "Expired — tap to reconnect"
                                mcpConnected -> "Active"
                                cloudMatch != null -> "Not connected"
                                else -> item.subtitle
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        when {
                                            cloudMatch?.connected == true -> disconnectingPlugin = cloudMatch
                                            cloudMatch != null -> startCloudConnect(cloudMatch.id, cloudMatch.name)
                                            else -> onOpenConnectorsSettings()
                                        }
                                    }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(item.accent.copy(alpha = 0.10f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    val resolvedIconUrl = cloudMatch?.logoUrl?.takeIf { it.startsWith("http") } ?: item.iconUrl
                                    val iconReq = remember(resolvedIconUrl) {
                                        ImageRequest.Builder(context)
                                            .data(resolvedIconUrl)
                                            .decoderFactory(SvgDecoder.Factory())
                                            .crossfade(true)
                                            .build()
                                    }
                                    SubcomposeAsyncImage(
                                        model = iconReq,
                                        contentDescription = item.name,
                                        modifier = Modifier.size(20.dp),
                                        loading = {
                                            Icon(item.fallbackIcon, contentDescription = null, tint = item.accent, modifier = Modifier.size(18.dp))
                                        },
                                        error = {
                                            Icon(item.fallbackIcon, contentDescription = null, tint = item.accent, modifier = Modifier.size(18.dp))
                                        }
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.name,
                                        fontSize = 14.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = textPrimary,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = statusText,
                                        fontSize = 11.5.sp,
                                        color = when {
                                            isConnected -> AppColors.success
                                            isExpired -> AppColors.warning
                                            else -> textSecondary
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                if (cloudMatch != null && !cloudMatch.connected) {
                                    Text(
                                        text = if (isExpired) "Reconnect" else "Connect",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(if (isConnected) AppColors.success else textSecondary.copy(alpha = 0.30f))
                                    )
                                }
                            }
                            if (idx < KNOWN_CONNECTORS.lastIndex) {
                                HorizontalDivider(
                                    thickness = 0.6.dp,
                                    color = dividerColor,
                                    modifier = Modifier.padding(start = 60.dp, end = 14.dp)
                                )
                            }
                        }
                        if (!cloudError.isNullOrBlank() && cloudPlugins.isEmpty()) {
                            HorizontalDivider(thickness = 0.6.dp, color = dividerColor)
                            Text(
                                text = "Cloud connectors offline — sign in to Expert to sync live status.",
                                fontSize = 11.5.sp,
                                color = textSecondary,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                            )
                        }
                        HorizontalDivider(thickness = 0.6.dp, color = dividerColor)
                        Surface(
                            onClick = {
                                if (cloudPlugins.isNotEmpty()) showAllConnectors = true
                                else onOpenConnectorsSettings()
                            },
                            color = Color.Transparent,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (cloudPlugins.isNotEmpty()) "More Connectors (${cloudPlugins.size})" else "Manage Connectors",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textPrimary,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 2. MCP Servers (including custom user MCPs like web2api!)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("MCP Servers (${mcpServers.size})", textSecondary)
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cardBg,
                    border = BorderStroke(0.8.dp, cardBorder),
                    shadowElevation = if (isDark) 0.dp else 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (mcpServers.isEmpty()) {
                            Text(
                                text = "No MCP servers added yet. Tap below to add presets or custom MCPs like web2api.",
                                fontSize = 12.5.sp,
                                color = textSecondary,
                                modifier = Modifier.padding(14.dp)
                            )
                        } else {
                            // Show custom servers (like web2api) first, then built-in servers cleanly in 1 card
                            val sorted = remember(mcpServers) {
                                mcpServers.sortedByDescending { it.name.contains("web2api", ignoreCase = true) || !it.name.endsWith("_mcp") }
                            }
                            sorted.forEachIndexed { idx, srv ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(
                                                when {
                                                    !srv.isEnabled -> textSecondary.copy(alpha = 0.4f)
                                                    !srv.error.isNullOrBlank() -> Color(0xFFEF4444)
                                                    else -> AppColors.success
                                                }
                                            )
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = srv.name,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val endpoint = srv.spec?.serverUrl.orEmpty()
                                            .ifBlank { srv.spec?.command.orEmpty() }
                                        val detail = srv.error?.takeIf { it.isNotBlank() } ?: endpoint
                                        if (detail.isNotBlank()) {
                                            Text(
                                                text = detail,
                                                fontSize = 11.sp,
                                                color = if (!srv.error.isNullOrBlank()) Color(0xFFEF4444) else textSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    Text(
                                        text = when {
                                            !srv.isEnabled -> "Off"
                                            !srv.error.isNullOrBlank() -> "Error"
                                            else -> "On"
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = when {
                                            !srv.isEnabled -> textSecondary
                                            !srv.error.isNullOrBlank() -> Color(0xFFEF4444)
                                            else -> AppColors.success
                                        }
                                    )
                                }
                                if (idx < sorted.lastIndex) {
                                    HorizontalDivider(
                                        thickness = 0.6.dp,
                                        color = dividerColor,
                                        modifier = Modifier.padding(start = 34.dp, end = 14.dp)
                                    )
                                }
                            }
                        }
                        HorizontalDivider(thickness = 0.6.dp, color = dividerColor)
                        Surface(
                            onClick = { onOpenMcpSettings(selectedAgent) },
                            color = Color.Transparent,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Configure & Add MCP Servers",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = selectedAgent.accent(),
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = selectedAgent.accent(),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 3. Skills
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("Skills", textSecondary)
                Surface(
                    onClick = { onOpenSkillsSettings(selectedAgent) },
                    shape = RoundedCornerShape(18.dp),
                    color = cardBg,
                    border = BorderStroke(0.8.dp, cardBorder),
                    shadowElevation = if (isDark) 0.dp else 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(selectedAgent.accent().copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AutoAwesome,
                                contentDescription = null,
                                tint = selectedAgent.accent(),
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Skills & Plugins",
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = textPrimary
                            )
                            Text(
                                text = "Manage active skills for ${selectedAgent.label()}",
                                fontSize = 11.5.sp,
                                color = textSecondary
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = null,
                            tint = textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            // 4. Make Custom Agent (system prompt / instructions / rules per enabled agent)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("Make Custom Agent · ${selectedAgent.label()}", textSecondary)
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cardBg,
                    border = BorderStroke(0.8.dp, cardBorder),
                    shadowElevation = if (isDark) 0.dp else 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Add custom system prompt, instructions & rules for ${selectedAgent.label()}. Applied automatically to new chats.",
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = textSecondary
                        )
                        OutlinedTextField(
                            value = draftPrompt,
                            onValueChange = { draftPrompt = it },
                            placeholder = {
                                Text(
                                    text = "Example: Always reply concisely in Hinglish. Follow clean architecture...",
                                    fontSize = 12.5.sp
                                )
                            },
                            minLines = 3,
                            maxLines = 8,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (currentPrompt.isNotBlank()) {
                                TextButton(
                                    onClick = {
                                        AgentSystemPrompts.clear(selectedAgent)
                                        draftPrompt = ""
                                        AppToastHelper.showToast("Custom instructions cleared", ChatToastType.INFO)
                                    }
                                ) {
                                    Text("Clear", color = textSecondary)
                                }
                            }
                            Button(
                                onClick = {
                                    AgentSystemPrompts.set(selectedAgent, draftPrompt)
                                    AppToastHelper.showToast("Saved for ${selectedAgent.label()}", ChatToastType.SUCCESS)
                                },
                                enabled = isDirty,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("Save Agent Rules")
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    if (showAllConnectors) {
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { showAllConnectors = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = cardBg,
                modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.84f)
            ) {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "All Connectors (${cloudPlugins.size})",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { cloudReload++ }) {
                            Icon(Icons.Outlined.Refresh, contentDescription = "Refresh", tint = textPrimary)
                        }
                        IconButton(onClick = { showAllConnectors = false }) {
                            Icon(Icons.Outlined.Close, contentDescription = "Close", tint = textPrimary)
                        }
                    }
                    HorizontalDivider(color = dividerColor, modifier = Modifier.padding(vertical = 8.dp))
                    Column(
                        modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        cloudPlugins.forEach { p ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (isDark) Color(0xFF26262C) else Color(0xFFF6F7F9),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Box(
                                        modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(cardBg),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (p.logoUrl.startsWith("http")) {
                                            SubcomposeAsyncImage(
                                                model = ImageRequest.Builder(context).data(p.logoUrl).decoderFactory(SvgDecoder.Factory()).crossfade(true).build(),
                                                contentDescription = p.name,
                                                modifier = Modifier.size(20.dp),
                                                error = { Icon(Icons.Outlined.Extension, null, tint = textSecondary, modifier = Modifier.size(18.dp)) }
                                            )
                                        } else {
                                            Icon(Icons.Outlined.Extension, null, tint = textSecondary, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(p.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            when {
                                                p.connected -> "Connected" + (p.account.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                                                p.expired -> "Expired"
                                                else -> "Not connected"
                                            },
                                            fontSize = 11.5.sp,
                                            color = if (p.connected) AppColors.success else if (p.expired) AppColors.warning else textSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (p.connected) {
                                        TextButton(onClick = { disconnectingPlugin = p }) {
                                            Text("Disconnect", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                                        }
                                    } else {
                                        OutlinedButton(
                                            onClick = { startCloudConnect(p.id, p.name) },
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                        ) {
                                            Text(if (p.expired) "Reconnect" else "Connect", fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    disconnectingPlugin?.let { p ->
        AlertDialog(
            onDismissRequest = { disconnectingPlugin = null },
            title = { Text("Disconnect ${p.name}?") },
            text = { Text("Expert cloud agents can no longer use ${p.name} until you connect it again.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        AgyCloud.disconnectPlugin(p)
                            .onSuccess { AppToastHelper.showToast("Disconnected ${p.name}", ChatToastType.SUCCESS) }
                            .onFailure { AppToastHelper.showToast("Disconnect failed: ${it.message}", ChatToastType.ERROR) }
                        disconnectingPlugin = null
                        cloudReload++
                    }
                }) { Text("Disconnect", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { disconnectingPlugin = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun SectionLabel(text: String, color: Color) {
    Text(
        text = text.uppercase(),
        fontSize = 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.6.sp,
        color = color,
        modifier = Modifier.padding(horizontal = 4.dp)
    )
}
