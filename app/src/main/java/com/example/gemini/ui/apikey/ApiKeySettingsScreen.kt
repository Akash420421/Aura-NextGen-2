package com.example.gemini.ui.apikey

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import com.example.gemini.R
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.apikey.ApiDialect
import com.example.gemini.data.agent.apikey.ApiProviderConfig
import com.example.gemini.data.agent.apikey.CatalogProviderEntry
import com.example.gemini.data.agent.apikey.DirectApiChatBackend
import com.example.gemini.data.agent.apikey.DirectApiPresets
import com.example.gemini.data.agent.apikey.ModelsDevCatalogParser
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.agents.AgentMark
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.claude.ControlChip
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.components.DirectApiAccent
import com.example.gemini.ui.icons.AuraIcons
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/** Navigation signals emitted from deep inside chat cards (e.g. "API Key Rejected"). */
object DirectApiUiEvents {
    private val _openSettings = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val openSettings: SharedFlow<Unit> = _openSettings

    fun requestSettings() {
        _openSettings.tryEmit(Unit)
    }

    const val ACTION_SETTINGS = "api_key_settings"
}

/** Compact chip strip above the composer when an `API Key` chat is active. */
@Composable
fun ApiKeyControlsStrip(
    backend: DirectApiChatBackend,
    onSelectModel: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val providers by backend.prefs.providers.collectAsState()
    val configuredIds by backend.prefs.configuredProviderIds.collectAsState()
    val selectedModelId by backend.selectedModelId.collectAsState()

    val parsed = DirectApiPresets.parseFullModelId(selectedModelId)
    val activeProviderName = parsed?.let { (pid, _) -> providers.find { it.id == pid }?.name }
    val activeRawModel = parsed?.second

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 2.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (configuredIds.isEmpty()) {
            ControlChip(
                text = "Add API Key",
                icon = Icons.Outlined.Key,
                color = DirectApiAccent,
                highlighted = true,
                onClick = onOpenSettings
            )
        } else {
            ControlChip(
                text = listOfNotNull(activeProviderName, activeRawModel).joinToString(" · ")
                    .ifBlank { "Pick model" },
                icon = Icons.Outlined.Key,
                color = DirectApiAccent,
                highlighted = false,
                onClick = onSelectModel
            )
            ControlChip(
                text = "Keys & Endpoints",
                icon = Icons.Outlined.Settings,
                color = DirectApiAccent,
                highlighted = false,
                onClick = onOpenSettings
            )
        }
    }
}

/** Full standalone settings screen for `AgentKind.API_KEY`: built-in presets, `models.dev` catalog, encrypted keys & custom endpoints. */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ApiKeySettingsScreen(
    backend: DirectApiChatBackend,
    onOpenClaudeCode: () -> Unit = {}
) {
    val prefs = backend.prefs
    val providers by prefs.providers.collectAsState()
    val configuredIds by prefs.configuredProviderIds.collectAsState()
    val models by prefs.availableModels.collectAsState()
    val cachedModels by prefs.cachedModelsByProvider.collectAsState()
    val selectedModelId by prefs.selectedModelId.collectAsState()
    val fetchingIds by backend.isFetchingModels.collectAsState()
    val testStatuses by prefs.testStatuses.collectAsState()
    val catalogProviders by prefs.catalogProviders.collectAsState()
    val catalogRefreshing by backend.isCatalogRefreshing.collectAsState()
    val catalogError by backend.catalogError.collectAsState()

    val scope = rememberCoroutineScope()
    var expandedProviderId by remember { mutableStateOf<String?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var prefillCustomProvider by remember { mutableStateOf<CatalogProviderEntry?>(null) }
    var showCatalogSheet by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        backend.ensureCatalogLoaded()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "Account",
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
            color = com.example.gemini.theme.AppColors.onBackground,
            modifier = Modifier.padding(start = 8.dp)
        )
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = com.example.gemini.theme.AppColors.card,
            shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.5.dp,
            border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(AuraIcons.Key, null, tint = AuraIcons.Ink, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("API Key Providers", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = AuraIcons.Ink)
                        Text(
                            if (configuredIds.isEmpty()) "No API keys configured yet"
                            else "${configuredIds.size} configured · ${models.size} active models",
                            fontSize = 12.5.sp,
                            color = AuraIcons.Muted
                        )
                    }
                }
                Text(
                    "Direct HTTPS streaming with Keystore-encrypted keys.",
                    fontSize = 12.5.sp,
                    lineHeight = 17.5.sp,
                    color = AuraIcons.Muted
                )
                val catalogCountLabel = if (catalogProviders.isNotEmpty()) "${catalogProviders.size}+" else "329+"
                Button(
                    onClick = { showCatalogSheet = true },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AuraIcons.Ink,
                        contentColor = com.example.gemini.theme.AppColors.background
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 11.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(AuraIcons.Search, null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Browse $catalogCountLabel providers", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = {
                        prefillCustomProvider = null
                        showAddDialog = true
                    },
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(0.9.dp, com.example.gemini.theme.AppColors.border),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(AuraIcons.Plus, null, modifier = Modifier.size(17.dp), tint = AuraIcons.Ink)
                    Spacer(Modifier.width(8.dp))
                    Text("Add custom endpoint", fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = AuraIcons.Ink)
                }
            }
        }

        Surface(
            onClick = onOpenClaudeCode,
            shape = RoundedCornerShape(20.dp),
            color = com.example.gemini.theme.AppColors.card,
            shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.5.dp,
            border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(AuraIcons.Code, null, tint = AuraIcons.Ink, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "Have a Claude Pro or Max subscription?",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.5.sp,
                        color = AuraIcons.Ink
                    )
                    Text(
                        "Use Claude Code OAuth instead of a paid API key.",
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = AuraIcons.Muted
                    )
                }
                Spacer(Modifier.width(6.dp))
                Icon(
                    AuraIcons.ChevronRight,
                    contentDescription = "Open Claude Code",
                    tint = AuraIcons.Muted,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Text(
            text = "Providers",
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
            color = Color(0xFF1A1C1F),
            modifier = Modifier.padding(start = 8.dp, top = 4.dp)
        )

        providers.forEach { provider ->
            val hasKey = provider.id in configuredIds
            val masked = prefs.maskedKey(provider.id)
            val expanded = expandedProviderId == provider.id
            val fetching = provider.id in fetchingIds
            val testStatus = testStatuses[provider.id]
            val providerModels = (cachedModels[provider.id].orEmpty() + provider.defaultModels).distinct()

            ApiKeyProviderCard(
                provider = provider,
                hasKey = hasKey,
                maskedKey = masked,
                providerModels = providerModels,
                selectedFullModelId = selectedModelId,
                expanded = expanded,
                fetching = fetching,
                testOk = testStatus?.ok,
                testMessage = testStatus?.message,
                onToggleExpand = {
                    expandedProviderId = if (expanded) null else provider.id
                },
                onSaveKey = { raw -> prefs.setApiKey(provider.id, raw) },
                onClearKey = { prefs.setApiKey(provider.id, "") },
                onUpdateUrl = { url -> prefs.updateProviderBaseUrl(provider.id, url) },
                onFetchModels = { backend.fetchModels(provider.id) },
                onTestConnection = { backend.testConnection(provider.id) },
                onAddModel = { modelId -> prefs.addCustomModel(provider.id, modelId) },
                onRemoveModel = { modelId -> prefs.removeCustomModel(provider.id, modelId) },
                onSelectModel = { modelId ->
                    backend.selectModel(DirectApiPresets.makeFullModelId(provider.id, modelId))
                },
                onDeleteProvider = if (!provider.isBuiltIn) {
                    {
                        prefs.deleteCustomProvider(provider.id)
                        if (expandedProviderId == provider.id) expandedProviderId = null
                    }
                } else null
            )
        }
    }

    if (showCatalogSheet) {
        ModelsDevCatalogSheet(
            catalog = catalogProviders,
            existingProviderIds = providers.map { it.id }.toSet(),
            configuredProviderIds = configuredIds,
            refreshing = catalogRefreshing,
            error = catalogError,
            onRefresh = { scope.launch { backend.refreshModelsDevCatalog() } },
            onSelectEntry = { entry ->
                showCatalogSheet = false
                val normalizedId = entry.id.trim().lowercase()
                    .replace(Regex("[^a-z0-9_-]"), "-")
                    .trim('-')
                val alreadyExists = providers.any { it.id == normalizedId }
                if (alreadyExists || entry.baseUrl.isNotBlank()) {
                    val addedId = prefs.addFromCatalog(entry)
                    expandedProviderId = addedId
                } else {
                    prefillCustomProvider = entry
                    showAddDialog = true
                }
            },
            onDismiss = { showCatalogSheet = false }
        )
    }

    if (showAddDialog) {
        AddCustomProviderDialog(
            prefill = prefillCustomProvider,
            onDismiss = {
                showAddDialog = false
                prefillCustomProvider = null
            },
            onSave = { config, key ->
                prefs.upsertCustomProvider(config, initialApiKey = key)
                expandedProviderId = config.id.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-").trim('-')
                showAddDialog = false
                prefillCustomProvider = null
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApiKeyProviderCard(
    provider: ApiProviderConfig,
    hasKey: Boolean,
    maskedKey: String,
    providerModels: List<String>,
    selectedFullModelId: String,
    expanded: Boolean,
    fetching: Boolean,
    testOk: Boolean?,
    testMessage: String?,
    onToggleExpand: () -> Unit,
    onSaveKey: (String) -> Unit,
    onClearKey: () -> Unit,
    onUpdateUrl: (String) -> Unit,
    onFetchModels: suspend () -> Result<List<String>>,
    onTestConnection: suspend () -> Result<String>,
    onAddModel: (String) -> Unit,
    onRemoveModel: (String) -> Unit,
    onSelectModel: (String) -> Unit,
    onDeleteProvider: (() -> Unit)?
) {
    val scope = rememberCoroutineScope()
    var keyDraft by remember(provider.id, maskedKey) { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var urlDraft by remember(provider.id, provider.baseUrl) { mutableStateOf(provider.baseUrl) }
    var newModelDraft by remember(provider.id) { mutableStateOf("") }
    var testing by remember(provider.id) { mutableStateOf(false) }
    var actionFeedback by remember(provider.id) { mutableStateOf<Pair<Boolean, String>?>(null) }

    ClaudeCard {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onToggleExpand() }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ProviderBrandBadge(id = provider.id, name = provider.name)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        provider.name,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        provider.baseUrl,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (hasKey && maskedKey.isNotEmpty()) {
                        Text(
                            "Key: $maskedKey · ${providerModels.size} models",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f)
                        )
                    } else if (provider.docsHint.isNotBlank()) {
                        Text(
                            "Key from ${provider.docsHint}",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = (if (hasKey) QuotaGreen else Color(0xFF9CA3AF)).copy(alpha = 0.14f)
                ) {
                    Text(
                        if (hasKey) "Key saved" else "Not set",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (hasKey) QuotaGreen else Color(0xFF6B7280),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            if (!testMessage.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (testOk == true) "✓ $testMessage" else "⚠ $testMessage",
                    fontSize = 11.5.sp,
                    color = if (testOk == true) QuotaGreen else MaterialTheme.colorScheme.error
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))

                    val keyPlaceholder = when (provider.id) {
                        "google" -> "AIza..."
                        "anthropic" -> "sk-ant-..."
                        "openrouter" -> "sk-or-..."
                        "xai" -> "xai-..."
                        else -> "sk-..."
                    }
                    OutlinedTextField(
                        value = keyDraft,
                        onValueChange = { keyDraft = it },
                        singleLine = true,
                        label = { Text(if (hasKey) "Replace API key" else "Paste API key") },
                        placeholder = { Text(if (hasKey) maskedKey else keyPlaceholder) },
                        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showKey = !showKey }) {
                                Icon(
                                    if (showKey) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    contentDescription = "Toggle key visibility"
                                )
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = {
                                if (keyDraft.isNotBlank()) {
                                    onSaveKey(keyDraft)
                                    keyDraft = ""
                                    actionFeedback = true to "API key saved securely."
                                }
                            },
                            enabled = keyDraft.isNotBlank(),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = DirectApiAccent, contentColor = Color.White),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) { Text("Save key", fontSize = 12.5.sp) }

                        if (hasKey) {
                            OutlinedButton(
                                onClick = {
                                    onClearKey()
                                    actionFeedback = true to "API key removed."
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                            ) { Text("Remove key", fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                        }
                    }

                    OutlinedTextField(
                        value = urlDraft,
                        onValueChange = { urlDraft = it },
                        singleLine = true,
                        label = { Text("Base URL") },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                        trailingIcon = {
                            if (DirectApiPresets.normalizeBaseUrl(urlDraft) != provider.baseUrl && urlDraft.isNotBlank()) {
                                TextButton(onClick = {
                                    onUpdateUrl(urlDraft)
                                    actionFeedback = true to "Base URL updated."
                                }) { Text("Save", fontSize = 12.sp) }
                            }
                        }
                    )

                    if (hasKey) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val res = onFetchModels()
                                        actionFeedback = res.fold(
                                            onSuccess = { list -> true to "Loaded ${list.size} models from endpoint." },
                                            onFailure = { err -> false to (err.message ?: "Failed to fetch /models") }
                                        )
                                    }
                                },
                                enabled = !fetching && !testing,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                if (fetching) {
                                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = DirectApiAccent)
                                } else {
                                    Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(15.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text("Fetch /models", fontSize = 12.sp)
                            }

                            OutlinedButton(
                                onClick = {
                                    testing = true
                                    scope.launch {
                                        val res = onTestConnection()
                                        testing = false
                                        actionFeedback = res.fold(
                                            onSuccess = { msg -> true to msg },
                                            onFailure = { err -> false to (err.message ?: "Connection check failed") }
                                        )
                                    }
                                },
                                enabled = !testing && !fetching,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                if (testing) {
                                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = DirectApiAccent)
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(if (testing) "Testing…" else "Test connection", fontSize = 12.sp)
                            }
                        }
                    }

                    actionFeedback?.let { (ok, msg) ->
                        Text(
                            msg,
                            fontSize = 11.5.sp,
                            color = if (ok) QuotaGreen else MaterialTheme.colorScheme.error
                        )
                    }

                    Text("Models (${providerModels.size})", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    if (providerModels.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            providerModels.forEach { m ->
                                val fullId = DirectApiPresets.makeFullModelId(provider.id, m)
                                val isSelected = selectedFullModelId == fullId
                                Surface(
                                    onClick = { if (hasKey) onSelectModel(m) },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (isSelected) DirectApiAccent.copy(alpha = 0.14f)
                                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
                                    border = if (isSelected) BorderStroke(1.dp, DirectApiAccent) else null
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (isSelected) {
                                            Icon(Icons.Outlined.Check, null, tint = DirectApiAccent, modifier = Modifier.size(13.dp))
                                            Spacer(Modifier.width(4.dp))
                                        }
                                        Text(m, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (m !in provider.defaultModels) {
                                            Spacer(Modifier.width(4.dp))
                                            Icon(
                                                Icons.Outlined.Close,
                                                contentDescription = "Remove model",
                                                modifier = Modifier
                                                    .size(13.dp)
                                                    .clickable { onRemoveModel(m) },
                                                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newModelDraft,
                            onValueChange = { newModelDraft = it },
                            singleLine = true,
                            placeholder = { Text("Add model ID (e.g. gpt-4.1)", fontSize = 12.sp) },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = {
                                if (newModelDraft.isNotBlank()) {
                                    onAddModel(newModelDraft)
                                    newModelDraft = ""
                                }
                            },
                            enabled = newModelDraft.isNotBlank(),
                            shape = RoundedCornerShape(10.dp)
                        ) { Text("Add") }
                    }

                    if (onDeleteProvider != null) {
                        TextButton(
                            onClick = onDeleteProvider,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                        ) {
                            Icon(Icons.Outlined.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Delete custom provider", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelsDevCatalogSheet(
    catalog: List<CatalogProviderEntry>,
    existingProviderIds: Set<String>,
    configuredProviderIds: Set<String>,
    refreshing: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onSelectEntry: (CatalogProviderEntry) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }
    val filtered = remember(catalog, query) { ModelsDevCatalogParser.filter(catalog, query) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = com.example.gemini.theme.AppColors.card,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "Provider Catalog (${catalog.size})",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = com.example.gemini.theme.AppColors.onBackground
                    )
                    Text(
                        text = "Locally cached for offline search",
                        fontSize = 11.5.sp,
                        color = com.example.gemini.theme.AppColors.textSecondary
                    )
                }
                IconButton(onClick = onRefresh, enabled = !refreshing) {
                    if (refreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = DirectApiAccent
                        )
                    } else {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh catalog", tint = DirectApiAccent)
                    }
                }
            }

            if (!error.isNullOrBlank()) {
                Text(
                    text = error,
                    fontSize = 11.5.sp,
                    color = com.example.gemini.theme.AppColors.danger,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = com.example.gemini.theme.AppColors.fill,
                border = BorderStroke(1.dp, com.example.gemini.theme.AppColors.border),
                modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.Search, null, tint = com.example.gemini.theme.AppColors.textSecondary, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(8.dp))
                    Box(modifier = Modifier.weight(1f).heightIn(min = 42.dp), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(
                                "Search ${catalog.size}+ providers or models",
                                fontSize = 13.sp,
                                color = com.example.gemini.theme.AppColors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            textStyle = TextStyle(fontSize = 13.sp, color = com.example.gemini.theme.AppColors.onBackground),
                            cursorBrush = SolidColor(DirectApiAccent),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Outlined.Close, contentDescription = "Clear", tint = com.example.gemini.theme.AppColors.textSecondary, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 200.dp, max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(filtered, key = { it.id }) { entry ->
                    val normalizedId = entry.id.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-").trim('-')
                    val isConfigured = normalizedId in configuredProviderIds || entry.id in configuredProviderIds
                    val isAdded = normalizedId in existingProviderIds || entry.id in existingProviderIds
                    Surface(
                        onClick = { onSelectEntry(entry) },
                        shape = RoundedCornerShape(14.dp),
                        color = if (isConfigured) DirectApiAccent.copy(alpha = 0.12f) else com.example.gemini.theme.AppColors.fill,
                        border = BorderStroke(1.dp, if (isConfigured) DirectApiAccent.copy(alpha = 0.4f) else com.example.gemini.theme.AppColors.border)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ProviderBrandBadge(id = entry.id, name = entry.name, sizeDp = 30)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = entry.name,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = com.example.gemini.theme.AppColors.onBackground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val subtitle = buildString {
                                    if (entry.models.isNotEmpty()) append("${entry.models.size} models")
                                    if (entry.baseUrl.isNotBlank()) {
                                        if (isNotEmpty()) append(" · ")
                                        append(entry.baseUrl.removePrefix("https://").removePrefix("http://"))
                                    } else if (entry.docsHint.isNotBlank()) {
                                        if (isNotEmpty()) append(" · ")
                                        append(entry.docsHint)
                                    }
                                }
                                if (subtitle.isNotBlank()) {
                                    Text(
                                        text = subtitle,
                                        fontSize = 11.sp,
                                        color = com.example.gemini.theme.AppColors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = when {
                                    isConfigured -> "Active"
                                    isAdded -> "Added"
                                    else -> "Add"
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isConfigured) QuotaGreen else DirectApiAccent
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddCustomProviderDialog(
    prefill: CatalogProviderEntry? = null,
    onDismiss: () -> Unit,
    onSave: (ApiProviderConfig, String) -> Unit
) {
    var name by remember(prefill) { mutableStateOf(prefill?.name.orEmpty()) }
    var baseUrl by remember(prefill) { mutableStateOf(prefill?.baseUrl.orEmpty()) }
    var dialect by remember(prefill) { mutableStateOf(prefill?.dialect ?: ApiDialect.OPENAI_COMPAT) }
    var apiKey by remember(prefill) { mutableStateOf("") }
    var modelsCsv by remember(prefill) {
        mutableStateOf(prefill?.prioritizedModels(12)?.joinToString(", ").orEmpty())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = com.example.gemini.theme.AppColors.card,
        titleContentColor = com.example.gemini.theme.AppColors.onBackground,
        textContentColor = com.example.gemini.theme.AppColors.onBackground,
        shape = RoundedCornerShape(22.dp),
        title = { Text("Add custom provider", fontWeight = FontWeight.Bold, fontSize = 17.sp) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text("Name") },
                    placeholder = { Text("e.g. DeepSeek, Together, Ollama") },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    singleLine = true,
                    label = { Text("Base URL") },
                    placeholder = { Text("https://api.deepseek.com/v1") },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        ApiDialect.OPENAI_COMPAT to "OpenAI-compat",
                        ApiDialect.ANTHROPIC to "Anthropic"
                    ).forEach { (d, label) ->
                        val selected = dialect == d
                        Surface(
                            onClick = { dialect = d },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) DirectApiAccent.copy(alpha = 0.14f) else Color(0xFFF3F4F6),
                            border = if (selected) BorderStroke(1.dp, DirectApiAccent) else null,
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    label,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) DirectApiAccent else Color(0xFF374151)
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    singleLine = true,
                    label = { Text("API Key (optional now)") },
                    visualTransformation = PasswordVisualTransformation(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = modelsCsv,
                    onValueChange = { modelsCsv = it },
                    label = { Text("Model IDs (comma separated)") },
                    placeholder = { Text("deepseek-chat, deepseek-reasoner") },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val models = modelsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    val id = name.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-").trim('-')
                        .ifBlank { "custom-${System.currentTimeMillis()}" }
                    onSave(
                        ApiProviderConfig(
                            id = id,
                            name = name.trim(),
                            baseUrl = baseUrl.trim(),
                            dialect = dialect,
                            defaultModels = models,
                            isBuiltIn = false
                        ),
                        apiKey.trim()
                    )
                },
                enabled = name.isNotBlank() && baseUrl.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = DirectApiAccent, contentColor = Color.White),
                shape = RoundedCornerShape(10.dp)
            ) { Text("Add") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun ProviderBrandBadge(id: String, name: String, sizeDp: Int = 36) {
    val key = "${id.lowercase()} ${name.lowercase()}"
    val drawableRes = when {
        "openai" in key || "gpt" in key || "codex" in key -> R.drawable.ic_brand_openai
        "xai" in key || "grok" in key -> R.drawable.ic_brand_xai
        "anthropic" in key -> R.drawable.ic_brand_anthropic
        "claude" in key -> R.drawable.ic_brand_claude
        "google" in key || "gemini" in key -> R.drawable.ic_brand_gemini
        "deepseek" in key -> R.drawable.ic_brand_deepseek
        "python" in key -> R.drawable.ic_brand_python
        "zcode" in key || "z.ai" in key || "bigmodel" in key || "glm" in key -> R.drawable.ic_brand_zcode
        else -> null
    }
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(RoundedCornerShape((sizeDp * 0.28f).dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
        contentAlignment = Alignment.Center
    ) {
        if (drawableRes != null) {
            Icon(
                painter = painterResource(drawableRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size((sizeDp * 0.56f).dp)
            )
        } else {
            Icon(
                imageVector = if ("openrouter" in key) Icons.Outlined.Hub else Icons.Outlined.Key,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                modifier = Modifier.size((sizeDp * 0.54f).dp)
            )
        }
    }
}
