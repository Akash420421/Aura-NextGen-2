package com.example.gemini.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Functions
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.gemini.data.remote.HubMediaResolver
import com.example.gemini.data.remote.dto.AskQuestionResponseItemDto
import com.example.gemini.domain.model.ToolCall
import com.example.gemini.domain.model.ToolType
import com.example.gemini.theme.*

private val IMAGE_FILE_REGEX = Regex(".*\\.(png|jpe?g|webp|gif)(\\?.*)?$", RegexOption.IGNORE_CASE)

/**
 * Clean, professional inline tool call component matching Cursor & Claude developer UI.
 * Rendered without heavy bordered boxes — features an animated frontend chevron (->), status icon,
 * concise action description, and smoothly expandable terminal stdout output.
 */
@Composable
fun AgentToolCallCard(
    toolCall: ToolCall,
    modifier: Modifier = Modifier,
    onApprove: ((ToolCall) -> Unit)? = null,
    onReject: ((ToolCall) -> Unit)? = null,
    onTerminate: ((ToolCall) -> Unit)? = null,
    onSubmitChoices: ((ToolCall, List<AskQuestionResponseItemDto>, String) -> Unit)? = null,
    onSkipChoices: ((ToolCall, List<AskQuestionResponseItemDto>) -> Unit)? = null
) {
    val isChoice = toolCall.toolType == ToolType.ASK_CHOICE
    if (isChoice) {
        ChoiceQuestionnaireCard(
            toolCall = toolCall,
            onSubmit = { responses, summary -> onSubmitChoices?.invoke(toolCall, responses, summary) },
            onSkip = { responses -> onSkipChoices?.invoke(toolCall, responses) },
            onCancel = { onReject?.invoke(toolCall) },
            modifier = modifier
        )
        return
    }

    val context = LocalContext.current
    val isExpanded = ToolCallExpansionCache.isExpanded(toolCall, default = false)

    val isSearch = toolCall.toolType == ToolType.SEARCH_WEB
    val isReader = toolCall.toolType == ToolType.READ_URL
    val isMath = toolCall.toolType == ToolType.MATH
    val isViewFile = toolCall.toolType == ToolType.VIEW_FILE
    val isEditFile = toolCall.toolType == ToolType.EDIT_FILE
    val isListDir = toolCall.toolType == ToolType.LIST_DIR
    val isFind = toolCall.toolType == ToolType.FIND
    val isGrep = toolCall.toolType == ToolType.GREP_SEARCH
    val isGenImg = toolCall.toolType == ToolType.GENERATE_IMAGE ||
        toolCall.name.equals("generate_image", ignoreCase = true) ||
        toolCall.name.equals("image_generation", ignoreCase = true) ||
        toolCall.name.equals("image_gen", ignoreCase = true)
    val isMcp = toolCall.toolType == ToolType.MCP
    val isBash = toolCall.toolType == ToolType.BASH
    val isSystemNotice = toolCall.toolType == ToolType.SYSTEM_NOTIFICATION || toolCall.name == "system_notice"

    val isPendingApproval = toolCall.status == "PENDING_APPROVAL"
    val isRunning = toolCall.status == "RUNNING"
    val isTerminated = toolCall.status == "TERMINATED"
    val isRejected = toolCall.status == "REJECTED"
    val isSuccess = toolCall.status == "SUCCESS" || (toolCall.status != "FAILED" && !isTerminated && !isRejected && !isPendingApproval && toolCall.exitCode == 0)
    val isFailed = toolCall.status == "FAILED" || (toolCall.exitCode != null && toolCall.exitCode != 0 && !isTerminated && !isRejected)

    val hasValidImagePayload = remember(toolCall.output) {
        HubMediaResolver.isRenderableImageSource(toolCall.output)
    }
    val isImageOutput = remember(isGenImg, isRunning, hasValidImagePayload) {
        (isGenImg && isRunning) || hasValidImagePayload
    }

    var resolvedImageUri by remember(toolCall.output) {
        mutableStateOf(
            if (hasValidImagePayload) HubMediaResolver.getResolvedUriSync(context, toolCall.output) else ""
        )
    }
    var isResolvingImage by remember(toolCall.output) {
        mutableStateOf(
            hasValidImagePayload && HubMediaResolver.needsAsyncResolution(context, toolCall.output)
        )
    }
    var showFullScreenViewer by remember { mutableStateOf(false) }

    LaunchedEffect(toolCall.output, hasValidImagePayload) {
        if (hasValidImagePayload) {
            if (HubMediaResolver.needsAsyncResolution(context, toolCall.output)) {
                isResolvingImage = true
                try {
                    val res = HubMediaResolver.resolveMediaUri(context, toolCall.output)
                    if (res.isNotBlank()) resolvedImageUri = res
                } finally {
                    isResolvingImage = false
                }
            } else {
                resolvedImageUri = HubMediaResolver.getResolvedUriSync(context, toolCall.output)
                isResolvingImage = false
            }
        } else {
            isResolvingImage = false
        }
    }

    val authPrefs = remember(context) { com.example.gemini.data.preferences.AuthPreferences(context) }
    val isDevMode by authPrefs.isDevModeEnabled.collectAsState(initial = false)

    if (com.example.gemini.domain.chat.ToolVisibilityFilter.shouldHideInNormalChat(toolCall, isDevMode)) {
        return
    }

    // In normal user view, show creation skeleton while image generation is actively running;
    // finished images render via stable MarkdownImageView blocks.
    if (!isDevMode && isImageOutput) {
        if (isGenImg && isRunning) {
            ImageGeneratingSkeletonCard(
                label = "Creating your image",
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
            )
        }
        return
    }

    val actionPrefix = when {
        isPendingApproval && isMcp -> "Approve MCP:"
        isPendingApproval -> "Approve Command:"
        isRunning && isSearch -> "Searching web..."
        isRunning && isReader -> "Fetching page..."
        isRunning && isMath -> "Evaluating math..."
        isRunning && isViewFile -> "Reading file..."
        isRunning && isEditFile -> "Editing file..."
        isRunning && isListDir -> "Listing directory..."
        isRunning && (isFind || isGrep) -> "Searching code..."
        isRunning && isGenImg -> "Generating image..."
        isRunning && isMcp -> "Executing MCP tool..."
        isRunning && isSystemNotice -> "System event..."
        isRunning -> "Executing in Termux..."

        isSuccess && isSystemNotice -> "System:"
        isSuccess && isSearch -> "Web search"
        isSuccess && isReader -> "Read page"
        isSuccess && isMath -> "Math evaluated"
        isSuccess && isViewFile -> "Read file"
        isSuccess && isEditFile -> "Edited file"
        isSuccess && isListDir -> "Listed directory"
        isSuccess && (isFind || isGrep) -> "Searched code"
        isSuccess && isGenImg -> "Generated image"
        isSuccess && isMcp -> "MCP tool"
        isSuccess -> "Ran bash"

        isTerminated -> "Stopped:"
        isRejected -> "Rejected:"
        isFailed -> "Failed:"
        else -> "Tool:"
    }

    val actionColor = when {
        isPendingApproval -> com.example.gemini.theme.AppColors.warning
        isRunning -> ClaudeTerracotta
        isSuccess -> MaterialTheme.colorScheme.onSurface
        isTerminated || isFailed -> com.example.gemini.theme.AppColors.danger
        isRejected -> Color.Gray
        else -> MaterialTheme.colorScheme.onSurface
    }

    val rotation by animateFloatAsState(
        targetValue = if (isExpanded) 90f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "tool_chevron_rotation"
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        // Grok/Gemini-style Web Search pill & clickable domain source chips
        if (isSearch || isReader) {
            val webSources = remember(toolCall.output, toolCall.command, isSearch, isReader) {
                extractWebSourcesForTool(toolCall, isReader)
            }
            Surface(
                onClick = { ToolCallExpansionCache.setExpanded(toolCall, !isExpanded) },
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (isReader) Icons.Outlined.Language else Icons.Outlined.Search,
                            contentDescription = null,
                            tint = if (isRunning) ClaudeTerracotta else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        val labelText = when {
                            isRunning && isSearch -> "Searching \"${toolCall.command}\"..."
                            isRunning && isReader -> "Reading ${hostOfUrl(toolCall.command).ifBlank { toolCall.command }}..."
                            isSearch -> "Searched \"${toolCall.command}\""
                            else -> "Read ${hostOfUrl(toolCall.command).ifBlank { toolCall.command }}"
                        }
                        Text(
                            text = labelText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (isRunning) ClaudeTerracotta else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (toolCall.durationMs != null && toolCall.durationMs > 0) {
                            Text(
                                text = formatDuration(toolCall.durationMs),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(horizontal = 6.dp)
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = if (isExpanded) "Collapse" else "Expand",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier
                                .size(17.dp)
                                .rotate(rotation)
                        )
                    }
                    if (!isRunning && webSources.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(7.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            webSources.take(8).forEach { src ->
                                Surface(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Intent.ACTION_VIEW, Uri.parse(src.url))
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    },
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Language,
                                            contentDescription = null,
                                            tint = GeminiBlue,
                                            modifier = Modifier.size(12.dp)
                                        )
                                        Spacer(modifier = Modifier.width(5.dp))
                                        Text(
                                            text = src.host,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // Flat, borderless single-line Header Row (no colored indicator dots, no right exit-code badge clutter)
            val hasExpandableDetails = toolCall.output.isNotBlank() || isRunning || isPendingApproval
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = hasExpandableDetails) { ToolCallExpansionCache.setExpanded(toolCall, !isExpanded) }
                    .padding(horizontal = 4.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (hasExpandableDetails) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = if (isExpanded) "Collapse" else "Expand",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier
                            .size(16.dp)
                            .rotate(rotation)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                } else {
                    Spacer(modifier = Modifier.width(4.dp))
                }

                // Only show status icon for Pending Approval / Failures (omit green/blue dots on normal rows)
                if (isPendingApproval) {
                    Icon(
                        imageVector = Icons.Default.HourglassEmpty,
                        contentDescription = "Pending Approval",
                        tint = com.example.gemini.theme.AppColors.warning,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                } else if (isTerminated || isFailed) {
                    Icon(
                        imageVector = if (isTerminated) Icons.Default.Cancel else Icons.Default.Warning,
                        contentDescription = if (isTerminated) "Stopped" else "Failed",
                        tint = com.example.gemini.theme.AppColors.danger,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }

                // Action Verb
                Text(
                    text = actionPrefix,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = actionColor
                )

                Spacer(modifier = Modifier.width(6.dp))

                // Command / Target argument
                Text(
                    text = toolCall.command,
                    fontFamily = if (isBash || isMcp || isViewFile || isEditFile) FontFamily.Monospace else FontFamily.Default,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                // Pristine Circular Terminate (Stop) Button while Running
                if (isRunning && onTerminate != null && isBash) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(com.example.gemini.theme.AppColors.danger.copy(alpha = 0.18f))
                            .clickable(
                                role = androidx.compose.ui.semantics.Role.Button,
                                onClick = { onTerminate(toolCall) }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = "Stop command",
                            tint = com.example.gemini.theme.AppColors.danger,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                }

                // Duration
                if (toolCall.durationMs != null && toolCall.durationMs > 0) {
                    Text(
                        text = formatDuration(toolCall.durationMs),
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            }
        }

        // Always-visible Image Preview in Dev Mode for image outputs
        if (hasValidImagePayload && !isRunning) {
            val displayUri = resolvedImageUri.ifBlank { toolCall.output }
            val coilData: Any? = remember(displayUri, resolvedImageUri) {
                    val memKey = HubMediaResolver.normalizeKey(toolCall.output)
                    val cachedBytes = HubMediaResolver.getImageBytes(memKey)
                    when {
                        cachedBytes != null -> cachedBytes
                        displayUri.startsWith("data:image/") -> {
                            try {
                                val b64 = displayUri.substringAfter("base64,")
                                if (b64.isNotBlank()) {
                                    android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                                } else null
                            } catch (_: Exception) { displayUri }
                        }
                        displayUri.startsWith("file://") -> {
                            val f = java.io.File(displayUri.removePrefix("file://"))
                            if (f.exists() && f.canRead()) f else displayUri
                        }
                        displayUri.isNotBlank() -> {
                            val f = java.io.File(displayUri)
                            if (f.exists() && f.canRead()) f else displayUri
                        }
                        else -> null
                    }
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = com.example.gemini.theme.AppColors.terminalBg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, top = 4.dp, bottom = 4.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(200.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(com.example.gemini.theme.AppColors.editorBg)
                                .clickable {
                                    if (displayUri.isNotBlank()) showFullScreenViewer = true
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            if (isResolvingImage) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(shimmerBrush()),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Image,
                                        contentDescription = "Loading image",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                        modifier = Modifier.size(32.dp)
                                    )
                                }
                            } else {
                                AsyncImage(
                                    model = ImageRequest.Builder(context)
                                        .data(coilData)
                                        .crossfade(true)
                                        .build(),
                                    contentDescription = toolCall.command,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Tap image to enlarge • Double-tap zoom",
                                fontSize = 11.sp,
                                color = Color.Gray,
                                modifier = Modifier.weight(1f)
                            )

                            IconButton(
                                onClick = { showFullScreenViewer = true },
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Fullscreen,
                                    contentDescription = "Full view",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }

                            val snackbarHostState = LocalSnackbarHostState.current
                            val coroutineScope = rememberCoroutineScope()
                            IconButton(
                                onClick = {
                                    ImageDownloadHelper.downloadImage(
                                        context = context,
                                        imageSource = displayUri,
                                        title = toolCall.command,
                                        coroutineScope = coroutineScope,
                                        snackbarHostState = snackbarHostState
                                    )
                                },
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = "Download Image",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

        // Expanded Terminal / Tool Output (Web Search, Read Page & non-bash tools use a clean surface card instead of dark terminal)
        AnimatedVisibility(
            visible = isExpanded && (isSearch || isReader || toolCall.output.isNotBlank() || isRunning || isPendingApproval),
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            val isWebCard = isSearch || isReader
            val useDarkTerminal = isBash && toolCall.output.isNotBlank()
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (useDarkTerminal) com.example.gemini.theme.AppColors.terminalBg else MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (useDarkTerminal) 0.2f else 0.35f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = if (isWebCard) 0.dp else 12.dp, top = 4.dp, bottom = 4.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                ) {
                    // Command Bar with copy
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val commandPrefix = when {
                            isSystemNotice -> "Notification: ${toolCall.command}"
                            isSearch -> "Web results"
                            isReader -> hostOfUrl(toolCall.command).ifBlank { toolCall.command }
                            isMath -> "CAS Expr: ${toolCall.command}"
                            isViewFile -> "File: ${toolCall.command}"
                            isEditFile -> "File: ${toolCall.command}"
                            isListDir -> "Directory: ${toolCall.command}"
                            isGrep -> "Grep: ${toolCall.command}"
                            isFind -> "Find: ${toolCall.command}"
                            isGenImg -> "Prompt: ${toolCall.command}"
                            isMcp -> "MCP: ${toolCall.command}"
                            else -> if (isBash) "$ ${toolCall.command}" else toolCall.command
                        }
                        Text(
                            text = commandPrefix,
                            fontFamily = if (useDarkTerminal || isMcp) FontFamily.Monospace else FontFamily.Default,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = if (isWebCard || !useDarkTerminal) 12.sp else 11.5.sp,
                            color = if (useDarkTerminal) ClaudeTerracotta else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                            modifier = Modifier.weight(1f)
                        )

                        if (toolCall.durationMs != null && toolCall.durationMs > 0) {
                            Text(
                                text = formatDuration(toolCall.durationMs),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(horizontal = 6.dp)
                            )
                        }

                        IconButton(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = ClipData.newPlainText("Tool Output", toolCall.output)
                                clipboard.setPrimaryClip(clip)
                                Toast.makeText(context, "Output copied", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.size(24.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ContentCopy,
                                contentDescription = "Copy Output",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    if (toolCall.output.isEmpty()) {
                        val emptyMessage = when {
                            isRunning && isViewFile -> "Reading file contents..."
                            isRunning && isEditFile -> "Applying file modifications..."
                            isRunning && isListDir -> "Scanning directory..."
                            isRunning && (isFind || isGrep || isSearch) -> "Searching..."
                            isRunning && isGenImg -> "Generating image..."
                            isRunning && isMcp -> "Executing MCP tool..."
                            isRunning && isBash -> "Running in Termux..."
                            isRunning -> "Processing..."
                            isPendingApproval -> "(Waiting for approval)"
                            else -> ""
                        }
                        if (emptyMessage.isNotEmpty()) {
                            Text(
                                text = emptyMessage,
                                fontFamily = FontFamily.Default,
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else if (isWebCard) {
                        val readable = remember(toolCall.output) { formatWebOutputSnippet(toolCall.output) }
                        Text(
                            text = readable,
                            fontFamily = FontFamily.Default,
                            fontSize = 12.sp,
                            lineHeight = 17.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else if (useDarkTerminal) {
                        Text(
                            text = toolCall.output,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = com.example.gemini.theme.AppColors.editorText,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                        )
                    } else {
                        Text(
                            text = toolCall.output,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                        )
                    }
                }
            }
        }
    }

    if (showFullScreenViewer) {
        val displayUri = resolvedImageUri.ifBlank { toolCall.output }
        FullScreenImageDialog(
            imageUrl = displayUri,
            title = toolCall.command,
            onDismiss = { showFullScreenViewer = false }
        )
    }
}

private data class WebSourceChip(val host: String, val url: String)

private fun hostOfUrl(url: String): String =
    com.example.gemini.domain.chat.CitationDomainExtractor.extractRealDomain(url).let {
        if (it == "Web source") com.example.gemini.domain.chat.CitationDomainExtractor.rawHost(url) else it
    }

private fun extractWebSourcesForTool(toolCall: ToolCall, isReader: Boolean): List<WebSourceChip> =
    com.example.gemini.domain.chat.CitationDomainExtractor
        .extractSourcesFromToolOutput(toolCall.output, toolCall.command, isReader)
        .map { WebSourceChip(host = it.host, url = it.url) }

private fun formatWebOutputSnippet(raw: String): String {
    return raw
        .replace(Regex("""\[([^\]\n]+)\]\((https?://[^)\s]+)\)"""), "$1")
        .replace(Regex("""(?m)^\s*#{1,6}\s+"""), "")
        .replace("**", "")
        .replace(Regex("""\n{3,}"""), "\n\n")
        .trim()
        .take(1800)
}
