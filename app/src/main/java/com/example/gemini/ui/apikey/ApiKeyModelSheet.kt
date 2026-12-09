package com.example.gemini.ui.apikey

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.apikey.DirectApiChatBackend
import com.example.gemini.data.agent.apikey.DirectApiPresets
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.agents.AgentSheetHeader
import com.example.gemini.ui.agents.SheetSectionLabel
import com.example.gemini.ui.components.DirectApiAccent
import kotlinx.coroutines.launch

/** Model picker sheet for the standalone `API Key` tier: groups configured providers, supports `/models` sync & manual model entry. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApiKeyModelSheet(
    backend: DirectApiChatBackend,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val prefs = backend.prefs
    val providers by prefs.providers.collectAsState()
    val configuredIds by prefs.configuredProviderIds.collectAsState()
    val models by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val fetchingIds by backend.isFetchingModels.collectAsState()
    val scope = rememberCoroutineScope()

    var query by remember { mutableStateOf("") }
    var customModelDraft by remember { mutableStateOf("") }

    val configuredProviders = providers.filter { it.id in configuredIds }
    val filteredModels = remember(models, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) models
        else models.filter {
            it.displayName.lowercase().contains(q) ||
                it.id.lowercase().contains(q) ||
                (it.tier?.lowercase()?.contains(q) == true)
        }
    }
    val grouped = remember(filteredModels, configuredProviders) {
        configuredProviders.mapNotNull { provider ->
            val list = filteredModels.filter { DirectApiPresets.parseFullModelId(it.id)?.first == provider.id }
            if (list.isEmpty() && query.isNotBlank()) null else provider to list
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
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 16.dp)
                .navigationBarsPadding()
        ) {
            AgentSheetHeader(
                agent = AgentKind.API_KEY,
                title = "Select API model",
                detail = if (models.isNotEmpty()) "${models.size} models" else "No keys set",
                refreshing = fetchingIds.isNotEmpty(),
                onRefresh = if (configuredProviders.isNotEmpty()) {
                    {
                        scope.launch {
                            configuredProviders.forEach { p -> backend.fetchModels(p.id) }
                        }
                    }
                } else null
            )

            Spacer(Modifier.height(10.dp))

            if (configuredIds.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("No API keys configured yet", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Add your OpenAI, SuperGrok (xAI), Anthropic, OpenRouter, Google Gemini, or any custom endpoint key.",
                            fontSize = 12.5.sp,
                            lineHeight = 17.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                        Button(
                            onClick = { onDismiss(); onOpenSettings() },
                            colors = ButtonDefaults.buttonColors(containerColor = DirectApiAccent, contentColor = Color.White),
                            shape = RoundedCornerShape(10.dp)
                        ) { Text("Open API Key Settings") }
                    }
                }
                return@Column
            }

            if (models.size > 6) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    placeholder = { Text("Search models or providers") },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                grouped.forEach { (provider, providerModels) ->
                    item(key = "header_${provider.id}") {
                        SheetSectionLabel(
                            text = provider.name,
                            trailing = if (provider.id in fetchingIds) "Syncing…" else "${providerModels.size} models"
                        )
                    }
                    items(providerModels, key = { it.id }) { m ->
                        val isSelected = m.id == selected
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isSelected) DirectApiAccent.copy(alpha = 0.10f) else MaterialTheme.colorScheme.surface,
                            border = BorderStroke(
                                if (isSelected) 1.5.dp else 1.dp,
                                if (isSelected) DirectApiAccent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    backend.selectModel(m.id)
                                    onDismiss()
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        m.displayName,
                                        fontSize = 13.5.sp,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        m.description,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (isSelected) {
                                    Icon(Icons.Outlined.Check, null, tint = DirectApiAccent, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            val activeProviderId = DirectApiPresets.parseFullModelId(selected)?.first
                ?: configuredProviders.firstOrNull()?.id
            if (activeProviderId != null) {
                val activeProviderName = configuredProviders.find { it.id == activeProviderId }?.name ?: activeProviderId
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = customModelDraft,
                        onValueChange = { customModelDraft = it },
                        singleLine = true,
                        placeholder = { Text("Custom model for $activeProviderName", fontSize = 12.sp) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            if (customModelDraft.isNotBlank()) {
                                val raw = customModelDraft.trim()
                                prefs.addCustomModel(activeProviderId, raw)
                                backend.selectModel(DirectApiPresets.makeFullModelId(activeProviderId, raw))
                                customModelDraft = ""
                                onDismiss()
                            }
                        },
                        enabled = customModelDraft.isNotBlank(),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                    ) { Text("Use") }
                }
            }

            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = { onDismiss(); onOpenSettings() },
                modifier = Modifier.align(Alignment.End)
            ) {
                Icon(Icons.Outlined.Settings, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Manage Keys & Endpoints")
            }
        }
    }
}
