package com.example.gemini.ui.aistudio

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.aistudio.AiStudioChatBackend
import com.example.gemini.data.agent.aistudio.AiStudioPreferences
import com.example.gemini.data.agent.aistudio.Status
import com.example.gemini.data.live.ChatContextBridge
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.agents.AgentMark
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
    val pageUrl by backend.prefs.pageUrl.collectAsState()

    val modelLabel = models.find { it.id == selectedModelId }?.displayName
        ?: models.firstOrNull()?.displayName
        ?: "Pick model"

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ControlChip(
                text = "Open AI Studio",
                icon = Icons.AutoMirrored.Outlined.OpenInNew,
                color = AiStudioAccent,
                highlighted = false,
                onClick = { backend.openInBrowser() }
            )
            ControlChip(
                text = "Import GitHub",
                icon = Icons.Outlined.Code,
                color = AiStudioAccent,
                highlighted = false,
                onClick = { backend.openImportInBrowser() }
            )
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
                    text = "Loading AI Studio…",
                    icon = Icons.Outlined.Refresh,
                    color = AiStudioAccent,
                    highlighted = false,
                    onClick = null
                )
                else -> Unit
            }
            ControlChip(
                text = modelLabel,
                icon = Icons.Outlined.Tune,
                color = AiStudioAccent,
                highlighted = false,
                onClick = onSelectModel
            )
            ControlChip(
                text = "Settings",
                icon = Icons.Outlined.Settings,
                color = AiStudioAccent,
                highlighted = false,
                onClick = onOpenSettings
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = AiStudioWarnAmber,
                modifier = Modifier.size(12.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                "Website projects only — Android app projects load very slowly or not at all in AI Studio",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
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

    var urlDraft by remember(pageUrl) { mutableStateOf(pageUrl) }
    var showModelSheet by remember { mutableStateOf(false) }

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
                "Runs Google AI Studio Build in a hidden in-app tab and streams replies natively inside Aura. No browser window is shown after your one-time Google sign-in.",
                fontSize = 12.sp,
                lineHeight = 16.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { openAiStudioSignIn(urlDraft, backend) },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AiStudioAccent, contentColor = Color.White),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.AutoMirrored.Outlined.Login, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Sign in", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                OutlinedButton(
                    onClick = { backend.openInBrowser() },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, modifier = Modifier.size(16.dp), tint = AiStudioAccent)
                    Spacer(Modifier.width(6.dp))
                    Text("Open AI Studio", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { backend.openImportInBrowser() },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Outlined.Code, null, modifier = Modifier.size(16.dp), tint = AiStudioAccent)
                    Spacer(Modifier.width(6.dp))
                    Text("Import from GitHub", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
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

        // Build Page URL Card
        ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Language, null, tint = AiStudioAccent, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("Build Page URL", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = urlDraft,
                onValueChange = { urlDraft = it },
                singleLine = true,
                placeholder = { Text(AiStudioPreferences.DEFAULT_URL, fontSize = 12.sp) },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { backend.setPageUrl(urlDraft) },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AiStudioAccent, contentColor = Color.White),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text("Save & Reload", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = {
                        urlDraft = AiStudioPreferences.DEFAULT_URL
                        backend.setPageUrl(AiStudioPreferences.DEFAULT_URL)
                    },
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text("Reset default", fontSize = 12.sp)
                }
            }
        }

        // Plan & Account Info Row
        ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.AccountCircle, null, tint = AiStudioAccent, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Plan & Account", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                    Text(
                        bridgeState.plan?.takeIf { it.isNotBlank() } ?: "Not detected yet (sign in and reload)",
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
    }

    if (showModelSheet) {
        AiStudioModelSheet(
            backend = backend,
            onOpenSettings = { showModelSheet = false },
            onDismiss = { showModelSheet = false }
        )
    }
}
