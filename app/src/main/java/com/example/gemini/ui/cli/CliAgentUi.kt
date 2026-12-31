package com.example.gemini.ui.cli

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.gemini.data.agent.cli.CliAgentChatBackend
import com.example.gemini.data.agent.cli.CliAgentState
import com.example.gemini.theme.AppColors
import com.example.gemini.ui.agents.AgentSheetHeader
import com.example.gemini.ui.claude.ControlChip
import com.example.gemini.ui.components.accent

@Composable
fun CliAgentControlsStrip(
    backend: CliAgentChatBackend,
    onSelectModel: () -> Unit = {}
) {
    val accent = backend.kind.accent()
    val modes by backend.availableModes.collectAsState()
    val selectedMode by backend.selectedModeId.collectAsState()
    val selectedModel by backend.selectedModelId.collectAsState()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (modes.size > 1) {
            val label = modes.firstOrNull { it.id == selectedMode }?.name ?: selectedMode.ifBlank { "Mode" }
            ControlChip(
                text = "Mode: $label",
                icon = Icons.Outlined.Tune,
                color = accent,
                highlighted = false,
                onClick = {
                    val idx = modes.indexOfFirst { it.id == selectedMode }
                    backend.selectMode(modes[(idx + 1).mod(modes.size)].id)
                }
            )
        }
        if (selectedModel.isNotBlank()) {
            ControlChip(
                text = selectedModel.substringAfterLast('/'),
                icon = Icons.Outlined.AutoAwesome,
                color = accent,
                highlighted = false,
                onClick = onSelectModel
            )
        }
    }
}

@Composable
fun CliAgentApprovalPanel(backend: CliAgentChatBackend) {
    val pending by backend.pendingApprovals.collectAsState()
    val req = pending.firstOrNull() ?: return
    val accent = backend.kind.accent()

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        color = AppColors.card,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Outlined.Shield, null, tint = accent, modifier = Modifier.size(18.dp))
                Text(
                    text = "${backend.displayName}: allow ${req.toolName}?",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            if (req.reason.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(req.reason, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { backend.denyRequest(req) }, modifier = Modifier.weight(1f)) {
                    Text("Deny", color = MaterialTheme.colorScheme.error)
                }
                OutlinedButton(onClick = { backend.approveRequest(req, allowAlways = true) }, modifier = Modifier.weight(1f)) {
                    Text("Always")
                }
                Button(
                    onClick = { backend.approveRequest(req, allowAlways = false) },
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Allow")
                }
            }
        }
    }
}

@Composable
fun CliAgentStatusBanner(
    backend: CliAgentChatBackend,
    onOpenLogin: () -> Unit
) {
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    if (state == CliAgentState.READY || state == CliAgentState.CHECKING) return
    val accent = backend.kind.accent()

    val (msg, btn) = when (state) {
        CliAgentState.SIGNED_OUT -> {
            val s = status
            val hint = s?.auth_detail?.ifBlank { s.login_hint }?.ifBlank { null }
            (hint ?: "Connect ${backend.displayName} to start chatting.") to "Sign in / Setup"
        }
        CliAgentState.NOT_INSTALLED -> (status?.error?.ifBlank { null } ?: "${backend.displayName} binary not found.") to "Check"
        else -> "${backend.displayName}: ${state.label}" to "Retry"
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = accent.copy(alpha = 0.1f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(Icons.Outlined.Info, null, tint = accent, modifier = Modifier.size(18.dp))
            Text(msg, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            TextButton(onClick = { if (state == CliAgentState.SIGNED_OUT) onOpenLogin() else backend.retryConnections() }) {
                Text(btn, color = accent, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CliAgentModelSheet(
    backend: CliAgentChatBackend,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val models by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val accent = backend.kind.accent()
    var query by remember { mutableStateOf("") }
    val filtered = remember(models, query) {
        if (query.isBlank()) models
        else models.filter {
            it.displayName.contains(query, ignoreCase = true) ||
                it.id.contains(query, ignoreCase = true) ||
                it.description.contains(query, ignoreCase = true)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 16.dp)
                .navigationBarsPadding()
        ) {
            AgentSheetHeader(
                backend.kind,
                title = "${backend.displayName} models",
                detail = if (models.isNotEmpty()) "${models.size} models" else "No models loaded"
            )
            Spacer(Modifier.height(8.dp))
            if (models.size > 5) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    placeholder = { Text("Search models") },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                items(filtered, key = { it.id }) { m ->
                    val isOn = m.id == selected
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (isOn) accent.copy(alpha = 0.1f) else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, if (isOn) accent.copy(alpha = 0.6f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .selectable(selected = isOn, role = Role.RadioButton) {
                                backend.selectModel(m.id)
                                onDismiss()
                            }
                    ) {
                        Row(
                            Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(m.displayName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (m.description.isNotBlank()) {
                                    Text(m.description, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (isOn) Icon(Icons.Outlined.Check, null, tint = accent, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = { onDismiss(); onOpenSettings() }) {
                Icon(Icons.Outlined.Settings, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("${backend.displayName} account & setup")
            }
        }
    }
}

@Composable
fun CliAgentLoginDialog(
    backend: CliAgentChatBackend,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = {
            backend.dismissLoginFlow()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = true)
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = AppColors.card,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${backend.displayName} Setup & Login",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { backend.dismissLoginFlow(); onDismiss() }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Outlined.Close, "Close")
                    }
                }
                CliAgentAuthSection(backend)
            }
        }
    }
}

@Composable
fun CliAgentSettingsScreen(backend: CliAgentChatBackend) {
    LaunchedEffect(backend) { backend.refreshStatus(showProgress = false) }
    val status by backend.status.collectAsState()
    val state by backend.state.collectAsState()
    val accent = backend.kind.accent()

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = AppColors.card,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${backend.displayName} Status", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text("State: ${state.label}", fontSize = 13.sp, color = accent, fontWeight = FontWeight.Medium)
                if (!status?.version.isNullOrBlank()) {
                    Text("Version: ${status?.version}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!status?.binary.isNullOrBlank()) {
                    Text("Binary: ${status?.binary}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val mcpCount = status?.mcp_count ?: 0
                if (mcpCount > 0) {
                    Text("Aura MCP servers: $mcpCount synced", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!status?.error.isNullOrBlank()) {
                    Text(status!!.error, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { backend.refreshStatus(showProgress = true) }, modifier = Modifier.weight(1f)) {
                        Text("Refresh")
                    }
                    OutlinedButton(onClick = { backend.restartServer() }, modifier = Modifier.weight(1f)) {
                        Text("Restart")
                    }
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = AppColors.card,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CliAgentAuthSection(backend)
            }
        }
    }
}

@Composable
private fun CliAgentAuthSection(backend: CliAgentChatBackend) {
    val context = LocalContext.current
    val status by backend.status.collectAsState()
    val auth by backend.authState.collectAsState()
    val loginFlow by backend.loginFlow.collectAsState()
    val isBusy by backend.isWorkingAuth.collectAsState()
    val accent = backend.kind.accent()

    if (auth.signed_in) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = accent.copy(alpha = 0.1f),
            border = BorderStroke(1.dp, accent.copy(alpha = 0.3f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("Connected", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = accent)
                val detail = listOf(auth.detail, auth.user).filter { it.isNotBlank() }.joinToString(" · ")
                if (detail.isNotBlank()) Text(detail, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        OutlinedButton(onClick = { backend.logout() }, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
            Text("Sign out / Reset", color = MaterialTheme.colorScheme.error)
        }
    }

    if (status?.supports_oauth == true && !auth.signed_in) {
        Text(
            status?.login_hint.orEmpty().ifBlank { "Sign in in your browser." },
            fontSize = 12.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(
            onClick = { backend.startOAuthLogin() },
            enabled = !isBusy,
            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White),
            modifier = Modifier.fillMaxWidth()
        ) {
            if (isBusy) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                Spacer(Modifier.width(8.dp))
            }
            Text("Start ${backend.displayName} Login")
        }
    }

    loginFlow?.let { lf ->
        // Automatically copy device code (when present) and launch external browser once per login URL (like Antigravity sign-in).
        var lastOpenedUrl by remember { mutableStateOf("") }
        var lastCopiedCode by remember { mutableStateOf("") }
        LaunchedEffect(lf.url, lf.code) {
            if (lf.status == "pending" && lf.code.isNotBlank() && lf.code != lastCopiedCode) {
                lastCopiedCode = lf.code
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Login code", lf.code))
                Toast.makeText(context, "Code ${lf.code} copied — paste in browser", Toast.LENGTH_LONG).show()
            }
            if (lf.status == "pending" && lf.url.isNotBlank() && lf.url != lastOpenedUrl) {
                lastOpenedUrl = lf.url
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(lf.url))) }
            }
        }
        when (lf.status) {
            "pending" -> {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = accent.copy(alpha = 0.08f),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.25f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
                            Text("Waiting for sign-in in browser…", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        }
                        if (lf.code.isNotBlank()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    "Code: ${lf.code}",
                                    fontSize = 15.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("Login code", lf.code))
                                        Toast.makeText(context, "Code copied", Toast.LENGTH_SHORT).show()
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text("Copy", fontSize = 11.5.sp)
                                }
                            }
                        }
                        if (lf.url.isNotBlank()) {
                            Button(
                                onClick = {
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(lf.url))) }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Outlined.OpenInBrowser, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Open browser again")
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("Login URL", lf.url))
                                        Toast.makeText(context, "Link copied", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Copy link", fontSize = 12.sp)
                                }
                                OutlinedButton(
                                    onClick = { backend.checkLoginNow() },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Check", fontSize = 12.sp)
                                }
                            }
                            Text(lf.url, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            "error" -> if (lf.error.isNotBlank()) {
                Text(lf.error, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
        }
    }

    val presets = status?.provider_presets.orEmpty()
    if (presets.isNotEmpty()) {
        val isGoose = backend.kind == com.example.gemini.domain.model.AgentKind.GOOSE
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        Text(
            if (isGoose) "ChatGPT / Codex Login (Free)" else "Connect Free Provider / API Key",
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
        var selectedPreset by remember(presets) { mutableStateOf(presets.first()) }
        var modelText by remember(selectedPreset) { mutableStateOf(selectedPreset.default_model) }
        var baseUrlText by remember(selectedPreset) { mutableStateOf(selectedPreset.base_url) }
        var apiKeyText by remember(selectedPreset) { mutableStateOf("") }

        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            presets.forEach { p ->
                FilterChip(
                    selected = p.id == selectedPreset.id,
                    onClick = { selectedPreset = p },
                    label = { Text(p.name, fontSize = 11.5.sp) }
                )
            }
        }
        if (selectedPreset.free_note.isNotBlank()) {
            Text(selectedPreset.free_note, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selectedPreset.docs_url.isNotBlank()) {
            TextButton(onClick = {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(selectedPreset.docs_url))) }
            }, contentPadding = PaddingValues(0.dp)) {
                Icon(Icons.Outlined.OpenInBrowser, null, Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text("Get key (${selectedPreset.docs_url.substringAfter("://")})", fontSize = 12.sp)
            }
        }
        OutlinedTextField(
            value = modelText,
            onValueChange = { modelText = it },
            label = { Text("Model ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (selectedPreset.id == "openai" || selectedPreset.id == "ollama" || baseUrlText.isNotBlank()) {
            OutlinedTextField(
                value = baseUrlText,
                onValueChange = { baseUrlText = it },
                label = { Text("Base URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (selectedPreset.needs_key || selectedPreset.id == "kilo") {
            OutlinedTextField(
                value = apiKeyText,
                onValueChange = { apiKeyText = it },
                label = { Text(if (selectedPreset.needs_key) "API Key" else "API Key (optional)") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
        Button(
            onClick = {
                backend.saveProviderConfig(
                    provider = selectedPreset.id,
                    model = modelText.trim(),
                    apiKey = apiKeyText.trim(),
                    baseUrl = baseUrlText.trim()
                )
            },
            enabled = !isBusy && modelText.isNotBlank() && (!selectedPreset.needs_key || apiKeyText.isNotBlank()),
            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (isGoose) "Save Model & Sync Codex Login" else "Save & Connect")
        }
    }
}
