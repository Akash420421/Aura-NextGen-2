package com.example.gemini.ui.aistudio

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.aistudio.AiStudioChatBackend
import com.example.gemini.data.agent.aistudio.AiStudioMode
import com.example.gemini.data.agent.aistudio.AiStudioPageScript
import com.example.gemini.data.agent.aistudio.AiStudioPreferences
import com.example.gemini.data.agent.aistudio.Status
import com.example.gemini.data.live.ChatContextBridge
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.agents.AgentMark
import com.example.gemini.ui.agents.ConfirmSignOutDialog
import com.example.gemini.ui.browser.BrowserSessionManager
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.claude.ControlChip
import com.example.gemini.ui.components.AiStudioAccent

private val AiStudioWarnAmber = Color(0xFFD97706)

/** Compact chip strip shown above the chat composer when `AgentKind.AI_STUDIO` is active. */
@Composable
fun AiStudioControlsStrip(
    backend: AiStudioChatBackend,
    onSelectModel: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val bridgeState by backend.bridgeState.collectAsState()
    val models by backend.availableModels.collectAsState()
    val selectedModelId by backend.selectedModelId.collectAsState()
    val selectedMode by backend.selectedMode.collectAsState()
    val pageUrl by backend.prefs.pageUrl.collectAsState()

    var modeMenuOpen by remember { mutableStateOf(false) }

    val activeIdx = models.indexOfFirst { it.id == selectedModelId }.takeIf { it >= 0 } ?: 0
    val modelLabel = models.getOrNull(activeIdx)?.displayName ?: "Pick model"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        when (bridgeState.status) {
            Status.NEEDS_SIGNIN -> ControlChip(
                text = "Sign in",
                icon = Icons.AutoMirrored.Outlined.Login,
                color = AiStudioWarnAmber,
                highlighted = true,
                onClick = { openAiStudioSignIn(pageUrl, backend) }
            )
            Status.ERROR -> ControlChip(
                text = "Reload page",
                icon = Icons.Outlined.Refresh,
                color = MaterialTheme.colorScheme.error,
                highlighted = true,
                onClick = { backend.retryConnections() }
            )
            Status.LOADING -> ControlChip(
                text = "Loading…",
                icon = Icons.Outlined.Refresh,
                color = AiStudioAccent,
                highlighted = false,
                onClick = null
            )
            else -> Unit
        }

        // Inline tap cycles to the next AI Studio model; long-press opens the full picker sheet.
        ControlChip(
            text = modelLabel,
            icon = Icons.Outlined.Tune,
            color = AiStudioAccent,
            highlighted = false,
            onLongClick = onSelectModel,
            onLongClickLabel = "Browse all AI Studio models",
            onClick = {
                if (models.size > 1) {
                    val next = models[(activeIdx + 1) % models.size]
                    backend.selectModel(next.id)
                } else {
                    onSelectModel()
                }
            }
        )

        // Execution mode popover mirroring AI Studio's Default / Plan / Max (locked) selector.
        Box {
            ControlChip(
                text = "Mode: ${selectedMode.label}",
                icon = Icons.Outlined.Tune,
                color = AiStudioAccent,
                highlighted = selectedMode != AiStudioMode.DEFAULT,
                onClick = { modeMenuOpen = true }
            )
            DropdownMenu(
                expanded = modeMenuOpen,
                onDismissRequest = { modeMenuOpen = false }
            ) {
                AiStudioMode.entries.forEach { mode ->
                    val isCurrent = mode == selectedMode
                    DropdownMenuItem(
                        enabled = !mode.locked,
                        text = {
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = mode.label,
                                        fontSize = 13.5.sp,
                                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium
                                    )
                                    if (mode.locked) {
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = "Locked",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = AiStudioWarnAmber
                                        )
                                    }
                                }
                                Text(
                                    text = mode.subtitle,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                )
                            }
                        },
                        leadingIcon = {
                            when {
                                mode.locked -> Icon(Icons.Outlined.Lock, null, modifier = Modifier.size(16.dp))
                                isCurrent -> Icon(Icons.Outlined.Check, null, tint = AiStudioAccent, modifier = Modifier.size(16.dp))
                                else -> Spacer(Modifier.size(16.dp))
                            }
                        },
                        onClick = {
                            modeMenuOpen = false
                            if (!mode.locked) {
                                backend.selectMode(mode)
                            }
                        }
                    )
                }
            }
        }

        ControlChip(
            text = "Settings",
            icon = Icons.Outlined.Settings,
            color = AiStudioAccent,
            highlighted = false,
            onClick = onOpenSettings
        )
    }
}

/**
 * Opens Google AI Studio sign-in directly inside the embedded WebView browser tab so session
 * cookies persist for the hidden bridge page. Never uses `ChatContextBridge.openOAuthUrlInApp`,
 * because that helper routes Google URLs to external Chrome.
 */
fun openAiStudioSignIn(pageUrl: String, backend: AiStudioChatBackend) {
    val target = AiStudioPreferences.normalizeUrl(pageUrl)
    BrowserSessionManager.instance.openOAuthTab(target) {
        backend.retryConnections()
    }
    ChatContextBridge.requestViewMode("BROWSER")
}

/** Full settings screen for `AgentKind.AI_STUDIO` following Aura's `ClaudeCard` / `ApiKeySettingsScreen` style. */
@Composable
fun AiStudioSettingsScreen(
    backend: AiStudioChatBackend
) {
    val bridgeState by backend.bridgeState.collectAsState()
    val pageUrl by backend.prefs.pageUrl.collectAsState()
    val models by backend.availableModels.collectAsState()
    val selectedModelId by backend.selectedModelId.collectAsState()
    val selectedMode by backend.selectedMode.collectAsState()
    val cachedPlan by backend.cachedPlan.collectAsState()
    val messages by backend.messages.collectAsState()

    var showModelSheet by remember { mutableStateOf(false) }
    var showGitHubSheet by remember { mutableStateOf(false) }
    var showVersionsSheet by remember { mutableStateOf(false) }
    var showInstructionsSheet by remember { mutableStateOf(false) }
    var showIntegrationsSheet by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (bridgeState.status == Status.IDLE) {
            backend.retryConnections()
        }
    }

    val statusColor = when (bridgeState.status) {
        Status.READY -> QuotaGreen
        Status.NEEDS_SIGNIN -> AiStudioWarnAmber
        Status.ERROR -> MaterialTheme.colorScheme.error
        Status.LOADING -> AiStudioAccent
        Status.IDLE -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    }
    val statusLabel = bridgeState.status.name.replace('_', ' ')
    val activeModelLabel = models.find { it.id == selectedModelId }?.displayName
        ?: models.firstOrNull()?.displayName
        ?: selectedModelId.ifBlank { "Choose Gemini model" }

    val resolvedPlan = remember(bridgeState.plan, cachedPlan) {
        AiStudioPageScript.sanitizePlan(bridgeState.plan)
            ?: AiStudioPageScript.sanitizePlan(cachedPlan)
    }
    val isSignedIn = bridgeState.status == Status.READY ||
        (bridgeState.status != Status.NEEDS_SIGNIN && !resolvedPlan.isNullOrBlank())

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Overview & Status Card
        ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AgentMark(AgentKind.AI_STUDIO, size = 40.dp, statusColor = statusColor)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("AI Studio", fontWeight = FontWeight.Bold, fontSize = 15.5.sp)
                    Text(
                        when (bridgeState.status) {
                            Status.READY -> "Hidden bridge connected"
                            Status.LOADING -> "Loading Build page…"
                            Status.NEEDS_SIGNIN -> "Google sign-in required"
                            Status.ERROR -> bridgeState.error ?: "Page failed to load"
                            Status.IDLE -> "Idle — opens on demand"
                        },
                        fontSize = 12.sp,
                        color = statusColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = statusColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.35f))
                ) {
                    Text(
                        statusLabel,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = statusColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "Runs Google AI Studio Build in a hidden in-app tab and streams replies and thinking steps natively inside Aura.",
                fontSize = 12.sp,
                lineHeight = 16.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isSignedIn) {
                    OutlinedButton(
                        onClick = { confirmSignOut = true },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            Icons.AutoMirrored.Outlined.Logout,
                            null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Sign out",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1
                        )
                    }
                } else {
                    Button(
                        onClick = { openAiStudioSignIn(pageUrl, backend) },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AiStudioAccent, contentColor = Color.White),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.Login, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Sign in", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
                OutlinedButton(
                    onClick = { backend.retryConnections() },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(16.dp), tint = AiStudioAccent)
                    Spacer(Modifier.width(6.dp))
                    Text("Reload", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { showGitHubSheet = true },
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Outlined.Code, null, modifier = Modifier.size(16.dp), tint = AiStudioAccent)
                Spacer(Modifier.width(8.dp))
                Text(
                    "Import from GitHub",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Website-only guidance
        ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.WarningAmber, null, tint = AiStudioWarnAmber, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("Website projects only", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, color = AiStudioWarnAmber)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "AI Studio Build is for websites and web apps: start a new site, keep editing it with chat, or import an existing website repo from GitHub. Android app projects (Kotlin/Gradle/APK) load very slowly or not at all in AI Studio — use Expert (Antigravity) or Claude for Android apps.",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
            )
        }

        // Model Picker Row
        ClaudeCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showModelSheet = true },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.Tune, null, tint = AiStudioAccent, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Model", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                    Text(
                        activeModelLabel.ifBlank { "Choose Gemini model" },
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = AiStudioAccent.copy(alpha = 0.12f)
                ) {
                    Text(
                        "Change",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AiStudioAccent,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }

        // Build Mode Card (Default / Plan / Max locked)
        ClaudeCard {
            Text("Build mode", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
            Spacer(Modifier.height(2.dp))
            Text(
                "Synced with AI Studio's composer mode when available.",
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AiStudioMode.entries.forEach { mode ->
                    val active = mode == selectedMode
                    val borderColor = when {
                        active -> AiStudioAccent
                        mode.locked -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = when {
                            active -> AiStudioAccent.copy(alpha = 0.12f)
                            mode.locked -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f)
                            else -> Color.Transparent
                        },
                        border = BorderStroke(if (active) 1.5.dp else 1.dp, borderColor),
                        modifier = Modifier
                            .weight(1f)
                            .clickable(enabled = !mode.locked) { backend.selectMode(mode) }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (mode.locked) {
                                Icon(
                                    Icons.Outlined.Lock,
                                    null,
                                    modifier = Modifier.size(12.dp),
                                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            Text(
                                mode.label,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                color = when {
                                    active -> AiStudioAccent
                                    mode.locked -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // Plan & Account Info Row (cached to prevent blank/flicker states)
        ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.AccountCircle, null, tint = AiStudioAccent, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Plan & Account", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                    Text(
                        resolvedPlan ?: when (bridgeState.status) {
                            Status.READY -> "Signed in — account details pending"
                            Status.NEEDS_SIGNIN -> "Not signed in"
                            Status.LOADING -> "Checking account…"
                            else -> "Not detected yet (sign in and reload)"
                        },
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = { backend.refreshPlan() }) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Refresh plan", tint = AiStudioAccent, modifier = Modifier.size(18.dp))
                }
            }
        }

        // AI Studio Sections Card (mirrors web Build tabs inside Aura Settings)
        ClaudeCard {
            Text("Project sections", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
            Spacer(Modifier.height(6.dp))
            AiStudioSectionRow(
                icon = Icons.Outlined.ChatBubbleOutline,
                title = "Chat",
                subtitle = if (messages.isEmpty()) "No saved messages yet" else "${messages.size} saved message${if (messages.size == 1) "" else "s"} in Aura",
                actionLabel = "New chat",
                onAction = { backend.startNewChat() }
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            AiStudioSectionRow(
                icon = Icons.Outlined.Code,
                title = "GitHub",
                subtitle = "Browse and import website repos right inside Aura",
                actionLabel = "Import",
                onAction = { showGitHubSheet = true }
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            AiStudioSectionRow(
                icon = Icons.Outlined.History,
                title = "Versions",
                subtitle = "View and restore AI Studio project snapshots in-app",
                actionLabel = "Open",
                onAction = { showVersionsSheet = true }
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            AiStudioSectionRow(
                icon = Icons.Outlined.Description,
                title = "Instructions",
                subtitle = "Edit custom project instructions synced with AI Studio",
                actionLabel = "Edit",
                onAction = { showInstructionsSheet = true }
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            AiStudioSectionRow(
                icon = Icons.Outlined.Extension,
                title = "Integrations",
                subtitle = "Manage Google Drive, Sheets & extensions inside Aura",
                actionLabel = "Manage",
                onAction = { showIntegrationsSheet = true }
            )
        }

        // Open AI Studio moved lower per layout spec
        ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, tint = AiStudioAccent, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Open AI Studio", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                    Text(
                        "Inspect the underlying Build page tab inside the app browser.",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                    )
                }
                OutlinedButton(
                    onClick = { backend.openInBrowser() },
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("Open", fontSize = 12.sp, color = AiStudioAccent, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    if (showModelSheet) {
        AiStudioModelSheet(
            backend = backend,
            onOpenSettings = { showModelSheet = false },
            onDismiss = { showModelSheet = false }
        )
    }

    if (showGitHubSheet) {
        AiStudioGitHubImportSheet(
            backend = backend,
            onDismiss = { showGitHubSheet = false }
        )
    }

    if (showVersionsSheet) {
        AiStudioVersionsSheet(
            backend = backend,
            onDismiss = { showVersionsSheet = false }
        )
    }

    if (showInstructionsSheet) {
        AiStudioInstructionsSheet(
            backend = backend,
            onDismiss = { showInstructionsSheet = false }
        )
    }

    if (showIntegrationsSheet) {
        AiStudioIntegrationsSheet(
            backend = backend,
            onDismiss = { showIntegrationsSheet = false }
        )
    }

    if (confirmSignOut) {
        ConfirmSignOutDialog(
            agentName = "AI Studio",
            account = resolvedPlan,
            onConfirm = { backend.signOut() },
            onDismiss = { confirmSignOut = false }
        )
    }
}

@Composable
private fun AiStudioSectionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    actionLabel: String?,
    onAction: (() -> Unit)?
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = AiStudioAccent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, fontSize = 13.sp)
            Text(
                subtitle,
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.width(8.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = AiStudioAccent.copy(alpha = 0.12f),
                modifier = Modifier.clickable(onClick = onAction)
            ) {
                Text(
                    actionLabel,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AiStudioAccent,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    maxLines = 1
                )
            }
        }
    }
}
