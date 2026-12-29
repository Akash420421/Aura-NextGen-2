package com.example.gemini.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.domain.model.AiModel
import com.example.gemini.ui.icons.AuraIcons

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AttachmentSelectorBottomSheet(
    selectedModelId: String = "",
    availableModels: List<AiModel> = emptyList(),
    onSelectModel: (String) -> Unit = {},
    thinkingPreference: com.example.gemini.domain.model.ThinkingPreference = com.example.gemini.domain.model.ThinkingPreference(),
    onPreferenceSelected: ((com.example.gemini.domain.model.ThinkingPreference) -> Unit)? = null,
    onPickCamera: () -> Unit = {},
    onPickImage: () -> Unit,
    onPickFile: () -> Unit,
    onPickFromFiles: () -> Unit,
    onDismiss: () -> Unit,
    agentKind: com.example.gemini.domain.model.AgentKind = com.example.gemini.domain.model.AgentKind.AGY,
    enabledAgents: Set<com.example.gemini.domain.model.AgentKind> = emptySet(),
    showLegacyAgents: Boolean = com.example.gemini.ui.agents.PickAgentsSpec.SHOW_LEGACY_AGENTS,
    onSelectAgentTier: ((com.example.gemini.domain.model.AgentKind) -> Unit)? = null,
    onOpenFullModelPicker: (() -> Unit)? = null,
    isRefreshingModels: Boolean = false,
    onRefreshModels: (() -> Unit)? = null
) {
    val haptic = LocalHapticFeedback.current
    val scrollState = rememberScrollState()
    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    val cleanCardColor = if (isDark) MaterialTheme.colorScheme.surfaceContainerHigh else Color.White
    val cleanCardBorder = BorderStroke(1.dp, if (isDark) Color.White.copy(alpha = 0.12f) else Color(0xFFE6E5E1))

    LaunchedEffect(agentKind, availableModels.size) {
        if (agentKind == com.example.gemini.domain.model.AgentKind.OPENCODE && availableModels.isEmpty()) {
            onRefreshModels?.invoke()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        scrimColor = Color.Black.copy(alpha = 0.32f),
        tonalElevation = 0.dp,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 4.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
            )
        },
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 12.dp)
        ) {
            // Header row (52dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(
                        imageVector = AuraIcons.Close,
                        contentDescription = "Close",
                        tint = AuraIcons.Ink,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Text(
                    text = "Add to chat",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f)
                )

                // Balanced spacing on the right
                Spacer(modifier = Modifier.size(44.dp))
            }

            // Scrollable Content
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
            ) {
                // Claude-style clean 3-card row: Camera | Gallery | File
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    AttachmentCard(
                        icon = AuraIcons.Camera,
                        label = "Camera",
                        modifier = Modifier.weight(1f),
                        onClick = {
                            onDismiss()
                            onPickCamera()
                        }
                    )

                    AttachmentCard(
                        icon = AuraIcons.Gallery,
                        label = "Gallery",
                        modifier = Modifier.weight(1f),
                        onClick = {
                            onDismiss()
                            onPickImage()
                        }
                    )

                    AttachmentCard(
                        icon = AuraIcons.FileDoc,
                        label = "File",
                        modifier = Modifier.weight(1f),
                        onClick = {
                            onDismiss()
                            onPickFile()
                        }
                    )
                }

                // Dynamic Agent Preference Selector Row: "Switch" cycles directly through enabled agents (no dropdown popup)
                val tierTitle = agentKind.tierTitle
                val tierSubtitle = agentKind.tierSubtitle
                val enabledSwitchList = remember(agentKind, showLegacyAgents, enabledAgents) {
                    com.example.gemini.domain.model.AgentKind.switcherOptions(
                        current = agentKind,
                        showLegacy = showLegacyAgents,
                        enabled = enabledAgents
                    )
                }
                val canSwitchAgent = enabledSwitchList.size > 1 && onSelectAgentTier != null
                var switchRotationTarget by remember { mutableFloatStateOf(0f) }
                val switchIconRotation by animateFloatAsState(
                    targetValue = switchRotationTarget,
                    animationSpec = tween(durationMillis = 320),
                    label = "switch_agent_spin"
                )
                val cycleAgent: () -> Unit = {
                    if (canSwitchAgent) {
                        val idx = enabledSwitchList.indexOf(agentKind)
                        val next = enabledSwitchList[(idx + 1) % enabledSwitchList.size]
                        switchRotationTarget += 180f
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectAgentTier?.invoke(next)
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    shape = RoundedCornerShape(18.dp),
                    color = cleanCardColor,
                    border = cleanCardBorder
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = canSwitchAgent, onClick = cycleAgent)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(if (isDark) Color.White else Color(0xFF111111)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = agentTierIcon(agentKind),
                                contentDescription = null,
                                tint = if (isDark) Color(0xFF111111) else Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = tierTitle,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = tierSubtitle,
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (canSwitchAgent) {
                            Surface(
                                onClick = cycleAgent,
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(
                                        imageVector = AuraIcons.Swap,
                                        contentDescription = null,
                                        tint = AuraIcons.Ink,
                                        modifier = Modifier
                                            .size(16.dp)
                                            .graphicsLayer { rotationZ = switchIconRotation }
                                    )
                                    Text(
                                        text = "Switch",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }

                // Only filter for Gemini when the active agent is AGY; Intelligent/Fast show their own live models.
                val geminiModels = remember(availableModels, agentKind) {
                    if (agentKind != com.example.gemini.domain.model.AgentKind.AGY) {
                        availableModels
                    } else {
                        val filtered = availableModels.filter {
                            it.family == com.example.gemini.domain.model.ModelFamily.GEMINI ||
                                it.id.contains("gemini", ignoreCase = true) ||
                                it.displayName.contains("gemini", ignoreCase = true)
                        }
                        if (filtered.isNotEmpty()) filtered else availableModels
                    }
                }

                val showModelCard = geminiModels.isNotEmpty() || agentKind == com.example.gemini.domain.model.AgentKind.OPENCODE
                if (showModelCard) {
                    var isModelExpanded by remember(agentKind) { mutableStateOf(false) }
                    val currentModel = geminiModels.find { it.id == selectedModelId }
                        ?: geminiModels.firstOrNull()
                        ?: if (agentKind == com.example.gemini.domain.model.AgentKind.OPENCODE) {
                            AiModel(
                                id = selectedModelId.ifBlank { "default" },
                                displayName = when {
                                    isRefreshingModels -> "Loading models…"
                                    selectedModelId.isNotBlank() -> selectedModelId.substringAfter('/')
                                    else -> "Choose model"
                                },
                                description = if (isRefreshingModels) "Fetching Aura Free models" else "Tap to load or pick a model",
                                family = com.example.gemini.domain.model.ModelFamily.OTHER
                            )
                        } else null

                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Model",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (geminiModels.size > 1 || onOpenFullModelPicker != null || onRefreshModels != null) {
                            Text(
                                text = if (geminiModels.size > 1 && isModelExpanded) "Collapse" else "Change",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFF2F6FED),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        when {
                                            geminiModels.size > 1 -> isModelExpanded = !isModelExpanded
                                            onOpenFullModelPicker != null -> onOpenFullModelPicker()
                                            else -> onRefreshModels?.invoke()
                                        }
                                    }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        shape = RoundedCornerShape(18.dp),
                        color = cleanCardColor,
                        shadowElevation = if (isDark) 0.dp else 2.dp,
                        border = cleanCardBorder
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            // Active Model Row (Always visible, checkmark removed)
                            if (currentModel != null) {
                                val displayName = currentModel.displayName.ifBlank { currentModel.id }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 52.dp)
                                        .clip(
                                            if (isModelExpanded && geminiModels.size > 1) {
                                                RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
                                            } else {
                                                RoundedCornerShape(18.dp)
                                            }
                                        )
                                        .clickable {
                                            when {
                                                geminiModels.size > 1 -> {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    isModelExpanded = !isModelExpanded
                                                }
                                                geminiModels.isEmpty() && onRefreshModels != null -> {
                                                    onRefreshModels()
                                                    onOpenFullModelPicker?.invoke()
                                                }
                                                else -> onOpenFullModelPicker?.invoke()
                                            }
                                        }
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = displayName,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        val tierOrDesc = currentModel.tier?.let { "$it effort" }
                                            ?: currentModel.description.takeIf { it.isNotBlank() }
                                        if (!tierOrDesc.isNullOrBlank()) {
                                            Text(
                                                text = tierOrDesc,
                                                fontSize = 12.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.width(8.dp))
                                    Icon(
                                        imageVector = if (isModelExpanded) AuraIcons.ChevronUp else AuraIcons.ChevronDown,
                                        contentDescription = if (isModelExpanded) "Collapse" else "Expand",
                                        tint = AuraIcons.Muted,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }

                            // Expanded list of other available models (Scrollable ~140dp max height)
                            AnimatedVisibility(
                                visible = isModelExpanded && geminiModels.size > 1,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut()
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 140.dp)
                                        .verticalScroll(rememberScrollState())
                                ) {
                                    val otherModels = geminiModels.filter { it.id != currentModel?.id }
                                    otherModels.forEachIndexed { index, model ->
                                        HorizontalDivider(
                                            thickness = 0.5.dp,
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f),
                                            modifier = Modifier.padding(horizontal = 16.dp)
                                        )

                                        val displayName = model.displayName.ifBlank { model.id }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .defaultMinSize(minHeight = 50.dp)
                                                .clip(
                                                    if (index == otherModels.lastIndex) {
                                                        RoundedCornerShape(bottomStart = 18.dp, bottomEnd = 18.dp)
                                                    } else {
                                                        RoundedCornerShape(0.dp)
                                                    }
                                                )
                                                .clickable {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    onSelectModel(model.id)
                                                    isModelExpanded = false
                                                }
                                                .padding(horizontal = 16.dp, vertical = 9.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = displayName,
                                                    fontSize = 15.sp,
                                                    fontWeight = FontWeight.Normal,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                val tierOrDesc = model.tier?.let { "$it effort" }
                                                    ?: model.description.takeIf { it.isNotBlank() }
                                                if (!tierOrDesc.isNullOrBlank()) {
                                                    Text(
                                                        text = tierOrDesc,
                                                        fontSize = 12.sp,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Generous bottom spacing for navigation bar and shadows
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun AttachmentCard(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    Surface(
        modifier = modifier
            .height(92.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = if (isDark) MaterialTheme.colorScheme.surfaceContainerHigh else Color.White,
        border = BorderStroke(1.dp, if (isDark) Color.White.copy(alpha = 0.12f) else Color(0xFFE6E5E1))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(vertical = 8.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(24.dp)
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = label,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun agentTierIcon(kind: com.example.gemini.domain.model.AgentKind): ImageVector = when (kind) {
    com.example.gemini.domain.model.AgentKind.AGY -> AuraIcons.Agents
    com.example.gemini.domain.model.AgentKind.CLAUDE -> AuraIcons.Code
    com.example.gemini.domain.model.AgentKind.OPENCODE -> AuraIcons.Cloud
    com.example.gemini.domain.model.AgentKind.CODEX -> Icons.Outlined.Psychology
    com.example.gemini.domain.model.AgentKind.DSH -> AuraIcons.Commands
    com.example.gemini.domain.model.AgentKind.ZCODE -> AuraIcons.Bolt
    com.example.gemini.domain.model.AgentKind.FREEBUFF -> AuraIcons.Bolt
    com.example.gemini.domain.model.AgentKind.QWEN -> AuraIcons.Cloud
    com.example.gemini.domain.model.AgentKind.KILO -> AuraIcons.Code
    com.example.gemini.domain.model.AgentKind.GOOSE -> AuraIcons.Commands
    com.example.gemini.domain.model.AgentKind.API_KEY -> AuraIcons.Key
}
