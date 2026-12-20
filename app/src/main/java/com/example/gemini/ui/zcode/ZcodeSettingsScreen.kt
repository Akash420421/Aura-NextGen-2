package com.example.gemini.ui.zcode

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.zcode.ZcodeBuiltinTemplate
import com.example.gemini.data.agent.zcode.ZcodeChatBackend
import com.example.gemini.data.agent.zcode.ZcodeState
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.theme.AppColors
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.components.ZcodeAccent
import kotlinx.coroutines.launch

enum class ZcodeSettingsPage(val title: String, val subtitle: String) {
    ACCOUNT("Account & Sign-in", "Z.ai & BigModel OAuth sign-in or status"),
    PROVIDERS("Providers & API keys", "Z.ai, BigModel, OpenRouter, DeepSeek & custom keys"),
    PERMISSIONS("Permissions", "Tool approval policy and risk controls"),
    MCP("MCP servers", "ZCode native MCP servers (~/.zcode/cli/config.json)"),
    PLUGINS("Plugins", "ZCode plugins & marketplace installs"),
    SKILLS("Skills", "Custom agent skills in ~/.zcode/skills"),
    WORKSPACE("Workspace", "Default workspace directory for ZCode sessions"),
    RUNTIME("Runtime & Install", "Node 24+, ZCode CLI bundle, update & remove")
}

@Composable
fun ZcodeSettingsGroup(
    backend: ZcodeChatBackend,
    cardBg: Color,
    onOpen: (ZcodeSettingsPage) -> Unit
) {
    val state by backend.chatState.collectAsState()
    val status by backend.status.collectAsState()
    val provs by backend.providersResp.collectAsState()
    LaunchedEffect(Unit) { backend.refreshStatus() }

    fun row(page: ZcodeSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String?, valueColor: Color? = null) =
        com.example.gemini.ui.settings.SettingsRowItem(icon, ZcodeAccent, page.title, value, valueColor) { onOpen(page) }

    val authDetail = if (status?.signed_in == true) {
        status?.user?.email ?: status?.user?.name ?: status?.active_provider ?: "Signed in"
    } else "Not signed in"

    com.example.gemini.ui.settings.SettingsRowList(
        cardBg = cardBg,
        groups = listOf(
            listOf(
                row(
                    ZcodeSettingsPage.ACCOUNT,
                    Icons.Outlined.Person,
                    authDetail,
                    if (status?.signed_in == true) ZcodeAccent else AppColors.warning
                ),
                row(
                    ZcodeSettingsPage.PROVIDERS,
                    Icons.Outlined.Key,
                    if (provs.providers.isNotEmpty()) "${provs.providers.size} configured" else "Add API key"
                )
            ),
            listOf(
                row(ZcodeSettingsPage.PERMISSIONS, Icons.Outlined.Tune, null),
                row(ZcodeSettingsPage.MCP, Icons.Outlined.Hub, null),
                row(ZcodeSettingsPage.PLUGINS, Icons.Outlined.Extension, null),
                row(ZcodeSettingsPage.SKILLS, Icons.Outlined.Psychology, null),
                row(ZcodeSettingsPage.WORKSPACE, Icons.Outlined.Folder, status?.workspace_dir?.substringAfterLast('/'))
            ),
            listOf(
                row(
                    ZcodeSettingsPage.RUNTIME,
                    Icons.Outlined.Dns,
                    listOfNotNull(status?.version?.ifBlank { null }, state.label).joinToString(" · "),
                    if (state == ZcodeState.READY) ZcodeAccent else MaterialTheme.colorScheme.error
                )
            )
        )
    )
}

@Composable
fun ZcodeSettingsScreen(
    backend: ZcodeChatBackend,
    page: ZcodeSettingsPage = ZcodeSettingsPage.ACCOUNT
) {
    LaunchedEffect(Unit) { backend.refreshStatus() }
    when (page) {
        ZcodeSettingsPage.ACCOUNT -> ZcodeAccountPage(backend)
        ZcodeSettingsPage.PROVIDERS -> ZcodeProvidersPage(backend)
        ZcodeSettingsPage.PERMISSIONS -> ZcodePermissionsPage(backend)
        ZcodeSettingsPage.MCP -> ZcodeMcpPage(backend)
        ZcodeSettingsPage.PLUGINS -> ZcodePluginsPage(backend)
        ZcodeSettingsPage.WORKSPACE -> ZcodeWorkspacePage(backend)
        ZcodeSettingsPage.RUNTIME -> ZcodeRuntimePage(backend)
        ZcodeSettingsPage.SKILLS -> Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            com.example.gemini.ui.settings.AgentSkillsPanel(AgentKind.ZCODE, ZcodeAccent)
        }
    }
}

@Composable
private fun ZcodeAccountPage(backend: ZcodeChatBackend) {
    val context = LocalContext.current
    val status by backend.status.collectAsState()
    val authState by backend.authState.collectAsState()
    val loginFlow by backend.loginFlow.collectAsState()
    val isSigningOut by backend.isSigningOut.collectAsState()
    val isRefreshingAuth by backend.isRefreshingAuth.collectAsState()
    LaunchedEffect(Unit) { backend.refreshAccountStatus() }

    val refreshRotation = if (isRefreshingAuth) {
        rememberInfiniteTransition(label = "zcode_refresh").animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(animation = tween(durationMillis = 850, easing = LinearEasing)),
            label = "zcode_refresh_angle"
        ).value
    } else 0f

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ClaudeCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "Z.ai / BigModel OAuth",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = { backend.refreshAccountStatus() },
                    enabled = !isRefreshingAuth && !isSigningOut
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "Refresh account status",
                        tint = ZcodeAccent,
                        modifier = Modifier
                            .size(20.dp)
                            .rotate(if (isRefreshingAuth) refreshRotation else 0f)
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                "Sign in with your Z.ai or BigModel account via browser OAuth, or configure an API key under Providers. Free Start Plan is prioritized automatically ahead of paid Coding Plan.",
                fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))

            val hasCreds = !isSigningOut && (status?.signed_in == true || authState.signed_in || authState.status == "ready")
            val loginFailed = loginFlow?.status == "error" && !loginFlow?.error.isNullOrBlank()
            val isSignedIn = hasCreds && (authState.verified || !loginFailed)
            if (isSignedIn) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = ZcodeAccent.copy(alpha = 0.1f),
                    border = BorderStroke(1.dp, ZcodeAccent.copy(alpha = 0.3f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = if (authState.verified) "Connected (${status?.active_provider ?: authState.provider})"
                            else "Saved CLI credentials (${status?.active_provider ?: authState.provider})",
                            fontWeight = FontWeight.SemiBold,
                            color = ZcodeAccent,
                            fontSize = 13.5.sp
                        )
                        val label = listOfNotNull(
                            status?.user?.name ?: authState.user?.name,
                            status?.user?.email ?: authState.user?.email
                        ).joinToString(" · ")
                        if (label.isNotBlank()) {
                            Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else if (!authState.verified) {
                            Text(
                                "Sign in again if models do not load.",
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val planBadge = when {
                            authState.start_plan_active -> authState.active_plan?.takeIf { it.isNotBlank() }?.let {
                                "Active plan: $it (Start Plan priority active)"
                            } ?: "Start Plan priority active"
                            !authState.active_plan.isNullOrBlank() -> "Active plan: ${authState.active_plan}"
                            authState.verified -> "No free Start Plan claimed yet"
                            else -> null
                        }
                        if (planBadge != null) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (authState.start_plan_active) ZcodeAccent.copy(alpha = 0.14f) else AppColors.fill
                            ) {
                                Text(
                                    text = planBadge,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (authState.start_plan_active) ZcodeAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        val portalUrl = status?.web_url?.takeIf { it.isNotBlank() }
                            ?: status?.console_url?.takeIf { it.isNotBlank() }
                            ?: "https://zcode.z.ai"
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(portalUrl)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            )
                        }.onFailure {
                            Toast.makeText(context, "Unable to open browser", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.OpenInBrowser, null, modifier = Modifier.size(16.dp), tint = ZcodeAccent)
                    Spacer(Modifier.width(6.dp))
                    Text("Open in Browser", color = ZcodeAccent)
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { backend.logout() },
                    enabled = !isSigningOut,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (isSigningOut) "Signing out…" else "Sign out",
                        color = if (isSigningOut) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { backend.startOAuthLogin("zai") },
                        enabled = !isSigningOut,
                        colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Sign in Z.ai")
                    }
                    OutlinedButton(
                        onClick = { backend.startOAuthLogin("bigmodel") },
                        enabled = !isSigningOut,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Sign in BigModel")
                    }
                }
            }

            loginFlow?.let { flow ->
                if (flow.status == "pending" && !flow.url.isNullOrBlank()) {
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = AppColors.fill,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Waiting for browser authorization...", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text(
                                flow.url,
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Intent.ACTION_VIEW, Uri.parse(flow.url)).apply {
                                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                }
                                            )
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White)
                                ) {
                                    Text("Open Browser")
                                }
                                TextButton(onClick = { backend.dismissLoginFlow() }) { Text("Cancel") }
                            }
                        }
                    }
                } else if (loginFailed && !(isSignedIn && authState.verified)) {
                    Spacer(Modifier.height(8.dp))
                    Text("Login error: ${flow.error}", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun ZcodeProvidersPage(backend: ZcodeChatBackend) {
    val context = LocalContext.current
    val provs by backend.providersResp.collectAsState()
    var showAddDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Button(
            onClick = { showAddDialog = true },
            colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Outlined.Add, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Add API Key Provider")
        }

        if (provs.providers.isEmpty()) {
            ClaudeCard {
                Text("No custom API key providers configured yet.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            provs.providers.forEach { p ->
                ClaudeCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(p.name.ifBlank { p.provider_id }, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(p.base_url, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "Key: ${p.api_key_hint.ifBlank { "none" }} · ${p.models.joinToString(", ")}",
                                fontSize = 11.5.sp,
                                color = ZcodeAccent,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = {
                            backend.deleteProvider(p.provider_id) { res ->
                                if (res.isFailure) {
                                    Toast.makeText(context, res.exceptionOrNull()?.message ?: "Failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }) {
                            Icon(Icons.Outlined.Delete, "Remove provider", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        ZcodeAddProviderDialog(
            templates = provs.templates,
            backend = backend,
            onDismiss = { showAddDialog = false }
        )
    }
}

@Composable
private fun ZcodeAddProviderDialog(
    templates: List<ZcodeBuiltinTemplate>,
    backend: ZcodeChatBackend,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val presets = remember(templates) {
        if (templates.isNotEmpty()) templates else listOf(
            ZcodeBuiltinTemplate("zai-api", "Z.ai Coding Plan", "anthropic-messages", "zhipu-coding-plan-api-key", "https://api.z.ai/api/anthropic", listOf("GLM-5.4", "GLM-5.3", "GLM-5.3-Flash")),
            ZcodeBuiltinTemplate("zai-standard-api", "Z.ai API", "openai-chat-completions", "api-key", "https://api.z.ai/api/paas/v4", listOf("GLM-5.4", "GLM-5.3")),
            ZcodeBuiltinTemplate("bigmodel-api", "BigModel Coding Plan", "anthropic-messages", "zhipu-coding-plan-api-key", "https://open.bigmodel.cn/api/anthropic", listOf("GLM-5.4", "GLM-5.3")),
            ZcodeBuiltinTemplate("openrouter", "OpenRouter", "anthropic-messages", "api-key", "https://openrouter.ai/api", listOf("z-ai/glm-5.3", "deepseek/deepseek-v4.1-flash"))
        )
    }
    var selectedTpl by remember { mutableStateOf(presets.first()) }
    var name by remember { mutableStateOf(presets.first().name) }
    var baseUrl by remember { mutableStateOf(presets.first().base_url) }
    var apiType by remember { mutableStateOf(presets.first().api_type) }
    var accessType by remember { mutableStateOf(presets.first().access_type.ifBlank { "api-key" }) }
    var modelsCsv by remember { mutableStateOf(presets.first().models.take(4).joinToString(", ")) }
    var apiKey by remember { mutableStateOf("") }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add ZCode Provider", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    presets.take(8).forEach { tpl ->
                        FilterChip(
                            selected = selectedTpl.template_id == tpl.template_id,
                            onClick = {
                                selectedTpl = tpl
                                name = tpl.name
                                baseUrl = tpl.base_url
                                apiType = tpl.api_type
                                accessType = tpl.access_type.ifBlank { "api-key" }
                                modelsCsv = tpl.models.take(4).joinToString(", ")
                            },
                            label = { Text(tpl.name, fontSize = 11.5.sp) }
                        )
                    }
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Provider name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = modelsCsv,
                    onValueChange = { modelsCsv = it },
                    label = { Text("Models (comma-separated)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                testStatus?.let {
                    Text(it, fontSize = 12.sp, color = ZcodeAccent)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                val firstModel = modelsCsv.split(",").map { it.trim() }.firstOrNull { it.isNotBlank() } ?: "GLM-5.4"
                testStatus = "Testing..."
                backend.testProvider("", baseUrl, apiType, apiKey, firstModel) { r ->
                    testStatus = if (r.ok) "Connected (${r.status}, ${r.latency_ms} ms)"
                    else "Failed (${r.status}): ${r.error.ifBlank { "check URL/key" }}"
                }
            }) { Text("Test") }
        },
        confirmButton = {
            Button(
                enabled = !saving && apiKey.isNotBlank() && baseUrl.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
                onClick = {
                    saving = true
                    val models = modelsCsv.split(",").map { it.trim() }.filter { it.isNotBlank() }
                    backend.saveProvider(
                        providerId = "",
                        templateId = selectedTpl.template_id,
                        name = name,
                        baseUrl = baseUrl,
                        apiType = apiType,
                        accessType = accessType,
                        apiKey = apiKey,
                        models = models,
                        setDefault = true
                    ) { res ->
                        saving = false
                        if (res.isSuccess) {
                            onDismiss()
                        } else {
                            Toast.makeText(context, res.exceptionOrNull()?.message ?: "Save failed", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            ) { Text("Save") }
        }
    )
}

@Composable
private fun ZcodeRuntimePage(backend: ZcodeChatBackend) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by backend.chatState.collectAsState()
    val status by backend.status.collectAsState()
    val job by backend.installJob.collectAsState()
    var confirmRemove by remember { mutableStateOf(false) }
    var busyAction by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ClaudeCard {
            Text("ZCode Runtime", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text("Status: ${state.label}", fontSize = 13.sp, color = ZcodeAccent, fontWeight = FontWeight.Medium)
            status?.version?.takeIf { it.isNotBlank() }?.let {
                Text("ZCode CLI: $it", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            status?.node_version?.takeIf { it.isNotBlank() }?.let {
                Text("Node.js: $it (${status?.node_binary.orEmpty()})", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            status?.error?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { backend.installOrRepairRuntime() },
                    enabled = job?.running != true && !busyAction,
                    colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (job?.running == true) "Working…" else "Install / Repair")
                }
                OutlinedButton(
                    onClick = { backend.refreshStatus(showProgress = true) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Refresh")
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        busyAction = true
                        scope.launch {
                            runCatching { backend.apiClient().startCliUpdate() }
                                .onSuccess {
                                    Toast.makeText(context, "ZCode update started", Toast.LENGTH_SHORT).show()
                                    backend.refreshStatus(showProgress = false)
                                }
                                .onFailure { Toast.makeText(context, it.message ?: "Update failed", Toast.LENGTH_SHORT).show() }
                            busyAction = false
                        }
                    },
                    enabled = job?.running != true && !busyAction,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Outlined.SystemUpdateAlt, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Update CLI")
                }
                OutlinedButton(
                    onClick = { confirmRemove = true },
                    enabled = job?.running != true && !busyAction && status?.installed == true,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Outlined.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            }

            if (confirmRemove) {
                AlertDialog(
                    onDismissRequest = { confirmRemove = false },
                    title = { Text("Remove ZCode CLI?") },
                    text = { Text("Removes the bundled ZCode CLI binary. Your chats and sign-in stay saved unless deleted separately.") },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmRemove = false
                            busyAction = true
                            scope.launch {
                                runCatching { backend.apiClient().startCliRemove(deleteSettings = false) }
                                    .onSuccess {
                                        Toast.makeText(context, "ZCode removal started", Toast.LENGTH_SHORT).show()
                                        backend.refreshStatus(showProgress = false)
                                    }
                                    .onFailure { Toast.makeText(context, it.message ?: "Remove failed", Toast.LENGTH_SHORT).show() }
                                busyAction = false
                            }
                        }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmRemove = false }) { Text("Cancel") }
                    }
                )
            }

            job?.log?.takeIf { it.isNotBlank() }?.let { logText ->
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = AppColors.fill,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = logText.takeLast(1800),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }
        }
    }
}
