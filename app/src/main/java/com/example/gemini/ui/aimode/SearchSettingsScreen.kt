package com.example.gemini.ui.aimode

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Draw
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Logout
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.aimode.SearchChatBackend
import com.example.gemini.data.agent.aimode.SearchPageScript
import com.example.gemini.data.agent.aimode.SearchPreferences
import com.example.gemini.data.agent.aimode.SearchStatus
import com.example.gemini.data.agent.aimode.SearchTool
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.agents.AgentMark
import com.example.gemini.ui.components.SearchAccent

fun openSearchSignIn(pageUrl: String, backend: SearchChatBackend) {
    backend.openInBrowser(pageUrl)
}

/** Floating controls strip shown above the chat composer when `AgentKind.SEARCH` is active. */
@Composable
fun SearchControlsStrip(
    backend: SearchChatBackend,
    onOpenModelSheet: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bridgeState by backend.bridgeState.collectAsState()
    val selectedModelId by backend.selectedModelId.collectAsState()
    val selectedTool by backend.selectedTool.collectAsState()
    val modelLabel = bridgeState.models.firstOrNull { it.id.equals(selectedModelId, ignoreCase = true) }?.label
        ?: SearchPageScript.staticModels.firstOrNull { it.id.equals(selectedModelId, ignoreCase = true) }?.label
        ?: "Hydrogen"

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        when (bridgeState.status) {
            SearchStatus.NEEDS_SIGNIN -> StripChip("Sign in", Icons.Outlined.Language, true) { backend.openInBrowser() }
            SearchStatus.NEEDS_VERIFY -> StripChip("Verify", Icons.Outlined.Language, true) { backend.openInBrowser() }
            SearchStatus.ERROR -> StripChip("Retry", Icons.Outlined.Refresh, true) { backend.retryConnections() }
            SearchStatus.LOADING -> StripChip("Loading…", Icons.Outlined.Refresh, false) {}
            else -> Unit
        }
        StripChip(modelLabel.substringBefore(" ("), Icons.Outlined.AutoAwesome, false, onOpenModelSheet)
        StripChip(
            "Create images",
            Icons.Outlined.Image,
            selectedTool == SearchTool.CREATE_IMAGES
        ) {
            backend.selectTool(if (selectedTool == SearchTool.CREATE_IMAGES) SearchTool.NONE else SearchTool.CREATE_IMAGES)
        }
        StripChip(
            "Canvas",
            Icons.Outlined.Draw,
            selectedTool == SearchTool.CANVAS
        ) {
            backend.selectTool(if (selectedTool == SearchTool.CANVAS) SearchTool.NONE else SearchTool.CANVAS)
        }
        StripChip(
            "Task Agent",
            Icons.Outlined.AutoAwesome,
            selectedTool == SearchTool.TASK_AGENT
        ) {
            backend.selectTool(if (selectedTool == SearchTool.TASK_AGENT) SearchTool.NONE else SearchTool.TASK_AGENT)
        }
        StripChip("New thread", Icons.Outlined.AddComment, false) { backend.startNewChat() }
        StripChip("Settings", Icons.Outlined.Settings, false, onOpenSettings)
    }
}

@Composable
private fun StripChip(
    label: String,
    icon: ImageVector,
    active: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (active) SearchAccent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        border = if (active) BorderStroke(1.dp, SearchAccent.copy(alpha = 0.4f)) else null
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, null, modifier = Modifier.size(14.dp), tint = if (active) SearchAccent else MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(5.dp))
            Text(
                label,
                fontSize = 11.5.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                color = if (active) SearchAccent else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

/** Settings screen for Google Search AI Mode (`AgentKind.SEARCH`). */
@Composable
fun SearchSettingsScreen(backend: SearchChatBackend) {
    val bridgeState by backend.bridgeState.collectAsState()
    val pageUrl by backend.pageUrl.collectAsState()
    val selectedModelId by backend.selectedModelId.collectAsState()
    val selectedTool by backend.selectedTool.collectAsState()
    val lang by backend.prefs.language.collectAsState()
    val region by backend.prefs.region.collectAsState()

    var urlDraft by remember(pageUrl) { mutableStateOf(pageUrl) }
    var urlError by remember(pageUrl) { mutableStateOf<String?>(null) }
    var langDraft by remember(lang) { mutableStateOf(lang) }
    var regionDraft by remember(region) { mutableStateOf(region) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AgentMark(AgentKind.SEARCH, size = 40.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Search (Google AI Mode)", fontWeight = FontWeight.Bold, fontSize = 15.5.sp)
                        Text(
                            text = when (bridgeState.status) {
                                SearchStatus.READY -> "Ready"
                                SearchStatus.LOADING -> "Loading Google AI Mode…"
                                SearchStatus.NEEDS_SIGNIN -> "Sign in required"
                                SearchStatus.NEEDS_VERIFY -> "Verification (CAPTCHA) required"
                                SearchStatus.ERROR -> "Error"
                                SearchStatus.IDLE -> "Idle"
                            },
                            fontSize = 12.sp,
                            color = if (bridgeState.status == SearchStatus.READY) Color(0xFF16A34A) else SearchAccent
                        )
                    }
                }
                bridgeState.error?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(err, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
                Text(
                    "Drives Google Search AI Mode (udm=50) via a hidden desktop WebView bridge using your Google browser session. Model availability (Helium/Neon/Carbon) depends on your Google account and region.",
                    fontSize = 12.sp,
                    lineHeight = 16.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { backend.openInBrowser() },
                        colors = ButtonDefaults.buttonColors(containerColor = SearchAccent, contentColor = Color.White),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Outlined.Language, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (bridgeState.status == SearchStatus.NEEDS_VERIFY) "Verify in browser" else "Open in browser", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = { backend.retryConnections() },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Reload", fontSize = 12.sp)
                    }
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Default model", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                val models = bridgeState.models.ifEmpty { SearchPageScript.staticModels }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    models.forEach { m ->
                        val active = m.id.equals(selectedModelId, ignoreCase = true)
                        StripChip(m.label.substringBefore(" ("), Icons.Outlined.AutoAwesome, active) {
                            backend.selectModel(m.id)
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("Default tool", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SearchTool.entries.forEach { t ->
                        StripChip(
                            t.label,
                            when (t) {
                                SearchTool.CREATE_IMAGES -> Icons.Outlined.Image
                                SearchTool.CANVAS -> Icons.Outlined.Draw
                                else -> Icons.Outlined.AutoAwesome
                            },
                            selectedTool == t
                        ) { backend.selectTool(t) }
                    }
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Search URL & region", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                OutlinedTextField(
                    value = urlDraft,
                    onValueChange = { urlDraft = it; urlError = null },
                    label = { Text("AI Mode URL") },
                    isError = urlError != null,
                    supportingText = urlError?.let { msg -> { Text(msg) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = langDraft,
                        onValueChange = { langDraft = it },
                        label = { Text("Lang (hl)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = regionDraft,
                        onValueChange = { regionDraft = it },
                        label = { Text("Region (gl)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            backend.prefs.setLanguage(langDraft)
                            backend.prefs.setRegion(regionDraft)
                            val built = SearchPreferences.buildSearchUrl(langDraft, regionDraft)
                            urlDraft = built
                            backend.setPageUrl(built)
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Apply hl/gl", fontSize = 12.sp)
                    }
                    Button(
                        onClick = {
                            val norm = SearchPreferences.normalizeUrl(urlDraft)
                            if (SearchPreferences.isValidGoogleSearchUrl(norm)) {
                                urlError = null
                                backend.setPageUrl(norm)
                            } else {
                                urlError = "Enter a valid Google Search URL."
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = SearchAccent, contentColor = Color.White),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Save URL", fontSize = 12.sp)
                    }
                }
            }
        }

        OutlinedButton(
            onClick = { backend.signOut() },
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Outlined.Logout, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
            Spacer(Modifier.width(6.dp))
            Text("Sign out of Google Search session", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error)
        }
    }
}
