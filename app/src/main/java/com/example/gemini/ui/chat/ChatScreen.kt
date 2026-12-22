package com.example.gemini.ui.chat

import com.example.gemini.ui.components.ChatToast
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.AppToastHelper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.example.gemini.data.preferences.AuthPreferences
import com.example.gemini.data.remote.AntigravityBridgeUiState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.AnnotatedString
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import com.example.gemini.data.daemon.FileNode
import com.example.gemini.data.daemon.IdeApiClient
import com.example.gemini.data.daemon.ProjectItem
import com.example.gemini.data.daemon.TermuxDaemonManager
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ToolType
import com.example.gemini.theme.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.example.gemini.ui.components.ActiveContextSummaryCard
import com.example.gemini.ui.components.AttachmentSelectorBottomSheet
import com.example.gemini.ui.components.ChatInputBar
import com.example.gemini.ui.components.hiddenWhileOffscreen
import com.example.gemini.ui.components.ChatTelemetryDialog
import com.example.gemini.ui.components.LiveSummarizingCard
import com.example.gemini.ui.components.MessageBubble
import com.example.gemini.ui.components.RawPayloadDialog
import com.example.gemini.ui.components.TerminalInspectorDialog
import com.example.gemini.ui.components.LocalTerminalDialog
import com.example.gemini.ui.components.LocalTerminalContent
import com.example.gemini.ui.settings.LocalToolsInstallDialog
import com.example.gemini.data.local.LocalEnvironmentManager
import com.example.gemini.ui.drawer.ChatHistoryDrawer
import com.example.gemini.ui.models.ModelSelectorBottomSheet
import com.example.gemini.ui.models.ThinkingSelectorBottomSheet
import com.example.gemini.ui.settings.SettingsDialog
import com.example.gemini.ui.components.MarkdownBlock
import com.example.gemini.ui.components.MarkdownBlockView
import com.example.gemini.ui.components.parseMarkdownBlocks
import com.example.gemini.ui.components.UserMessageBubble
import com.example.gemini.ui.components.AssistantMessageFooter
import com.example.gemini.ui.components.ThinkingAccordion
import com.example.gemini.ui.components.ConnectionStatusBadge
import com.example.gemini.ui.components.FileLinkHandler
import com.example.gemini.ui.components.LocalFileLinkHandler
import com.example.gemini.ui.components.FileDetailsDialog
import com.example.gemini.ui.components.MarkdownDocViewerModal
import com.example.gemini.ui.components.SharedChatViewerModal
import com.example.gemini.ui.components.SharedChatLoadingDialog
import com.example.gemini.ui.components.ProjectPickerDialog
import com.example.gemini.ui.components.ToolCallExpansionCache
import com.example.gemini.ui.components.CodeBlockExpansionCache
import com.example.gemini.ui.bubble.FloatingChatActivity
import android.app.Activity
import kotlinx.coroutines.flow.distinctUntilChanged
import com.example.gemini.ui.drawer.ArtifactsDrawerContent
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.interaction.MutableInteractionSource
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import com.example.gemini.ui.cloud.cloudProjectsSection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.example.gemini.ui.components.LocalTalkBackOn
import com.example.gemini.ui.components.a11yMinTouchTarget
import com.example.gemini.ui.components.feedselect.FeedSelectionLayer
import com.example.gemini.ui.components.feedselect.LocalFeedIsland
import com.example.gemini.ui.components.feedselect.LocalFeedItem
import com.example.gemini.ui.components.feedselect.rememberFeedSelectionState
import com.example.gemini.ui.components.feedPlainText
import com.example.gemini.ui.components.isFeedText
import com.example.gemini.ui.components.rememberTalkBackOn

enum class ScrollDirection { UP, DOWN }



@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel = viewModel(),
    isInFloatingWindow: Boolean = false,
    onOpenFullScreen: () -> Unit = {},
    onMinimizeWindow: () -> Unit = {},
    onNavigateToIde: () -> Unit = {},
    onNavigateToTerminal: () -> Unit = {},
    onNavigateToBrowser: () -> Unit = {},
    // null where that screen doesn't exist (the floating chat window): its header icon is then hidden
    onNavigateToNotes: (() -> Unit)? = null,
    onNavigateToFiles: (() -> Unit)? = null,
    isScreenVisible: Boolean = true
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val overlay = rememberChatScreenOverlayState()

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.onAppForegrounded()
                    com.example.gemini.data.permissions.AuraPermissionGate.onActivityResumed(context)
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> viewModel.onAppBackgrounded()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val conversations by viewModel.conversations.collectAsState()
    val jarvisConversations by viewModel.jarvisConversations.collectAsState()
    val jarvisEnabled by com.example.gemini.data.jarvis.JarvisPreferences.enabled.state.collectAsState()
    val currentConv by viewModel.currentConversation.collectAsState()
    // a Claude Code subagent's transcript: it can only be read
    val isReadOnlyChat = currentConv?.readOnly == true
    // subagents of the chat on screen (and theirs), newest first: the agents chip of the Claude strip
    val chatSubagents = remember(conversations, currentConv?.id) {
        val root = currentConv?.id
        if (root == null) emptyList() else {
            val byParent = conversations.filter { it.parentConversationId != null }.groupBy { it.parentConversationId }
            val seen = HashSet<String>()
            val out = ArrayList<com.example.gemini.domain.model.Conversation>()
            fun collect(id: String) {
                byParent[id].orEmpty().forEach { c -> if (seen.add(c.id)) { out.add(c); collect(c.id) } }
            }
            collect(root)
            out.sortedByDescending { it.createdAt }
        }
    }
    val newChatAgent by viewModel.newChatAgent.collectAsState()
    val isClaudeChat = currentConv?.agent == com.example.gemini.domain.model.AgentKind.CLAUDE
    val isOpenCodeChat = currentConv?.agent == com.example.gemini.domain.model.AgentKind.OPENCODE
    val isCodexChat = currentConv?.agent == com.example.gemini.domain.model.AgentKind.CODEX
    val isApiKeyChat = currentConv?.agent == com.example.gemini.domain.model.AgentKind.API_KEY
    val isDshChat = currentConv?.agent == com.example.gemini.domain.model.AgentKind.DSH
    val isZcodeChat = currentConv?.agent == com.example.gemini.domain.model.AgentKind.ZCODE
    val isAiStudioChat = currentConv?.agent == com.example.gemini.domain.model.AgentKind.AI_STUDIO
    /** The chat on screen is Antigravity's (its hub, bridge banners and sign-in apply). */
    val isAgyChat = !isClaudeChat && !isOpenCodeChat && !isCodexChat && !isApiKeyChat && !isDshChat && !isZcodeChat && !isAiStudioChat
    val openCodeBackend = viewModel.openCodeBackend
    val openCodePending by openCodeBackend.pendingPermissions.collectAsState()
    val openCodeState by openCodeBackend.state.collectAsState()
    val openCodeStatus by openCodeBackend.status.collectAsState()
    val openCodeModelsError by openCodeBackend.modelsError.collectAsState()
    LaunchedEffect(Unit) {
        openCodeBackend.toasts.collect {
            com.example.gemini.ui.components.AppToastHelper.showToast(it, com.example.gemini.ui.components.ChatToastType.INFO)
        }
    }
    val codexBackend = viewModel.codexBackend
    val codexPending by codexBackend.pendingApprovals.collectAsState()
    val codexState by codexBackend.chatState.collectAsState()
    val codexStatus by codexBackend.status.collectAsState()
    val codexAccount by codexBackend.account.collectAsState()
    val codexModelsError by codexBackend.modelsError.collectAsState()
    val directApiBackend = viewModel.directApiBackend
    val directApiConfigured by directApiBackend.prefs.configuredProviderIds.collectAsState()
    val directApiModelCount = directApiBackend.availableModels.collectAsState().value.size
    val dshBackend = viewModel.dshBackend
    val dshPending by dshBackend.pendingApprovals.collectAsState()
    val dshState by dshBackend.state.collectAsState()
    val dshStatus by dshBackend.status.collectAsState()
    val zcodeBackend = viewModel.zcodeBackend
    val zcodePending by zcodeBackend.pendingApprovals.collectAsState()
    val zcodeState by zcodeBackend.chatState.collectAsState()
    val zcodeStatus by zcodeBackend.status.collectAsState()
    val aiStudioBackend = viewModel.aiStudioBackend
    val aiStudioState by aiStudioBackend.bridgeState.collectAsState()
    val aiStudioPageUrl by aiStudioBackend.prefs.pageUrl.collectAsState()
    LaunchedEffect(Unit) {
        codexBackend.toasts.collect {
            com.example.gemini.ui.components.AppToastHelper.showToast(it, com.example.gemini.ui.components.ChatToastType.INFO)
        }
    }
    LaunchedEffect(Unit) {
        dshBackend.toasts.collect {
            com.example.gemini.ui.components.AppToastHelper.showToast(it, com.example.gemini.ui.components.ChatToastType.INFO)
        }
    }
    // a fresh Jarvis text chat has the agent picker too; switching starts it again with that agent, still a Jarvis chat
    val jarvisManagers by com.example.gemini.data.jarvis.JarvisManagers.managers.collectAsState()
    val isJarvisTextChat = currentConv?.id?.let { it in jarvisManagers.keys } == true
    val isFreshNewChat = currentConv == null || currentConv?.title == "New Chat"
    val pickAgent: (com.example.gemini.domain.model.AgentKind) -> Unit = { agent ->
        val id = currentConv?.id
        if (isJarvisTextChat && id != null) com.example.gemini.data.jarvis.JarvisController.switchTextChatAgent(id, agent)
        else viewModel.setNewChatAgent(agent)
    }
    val claudeBackend = viewModel.claudeBackend
    val claudePending by claudeBackend.pendingPermissions.collectAsState()
    val claudeStatus by viewModel.claudeAccount.status.collectAsState()
    val claudeSlashCommands by claudeBackend.slashCommands.collectAsState()
    LaunchedEffect(Unit) {
        viewModel.claudeAccount.messages.collect {
            com.example.gemini.ui.components.AppToastHelper.showToast(it, com.example.gemini.ui.components.ChatToastType.INFO)
        }
    }
    val readingOlder = remember { mutableStateOf(false) }
    val feedSource = viewModel.screenFeed
    val screenFeedState = remember(feedSource) { pacedMessages(feedSource) { readingOlder.value } }
        .collectAsState(initial = feedSource.value)
    val messages by remember(screenFeedState) { derivedStateOf(referentialEqualityPolicy()) { screenFeedState.value.messages } }
    val isLoadingConversation by remember(screenFeedState) { derivedStateOf { screenFeedState.value.loading } }
    val artifacts by viewModel.artifacts.collectAsState()
    val selectedModelId by viewModel.selectedModelId.collectAsState()
    val availableModels by viewModel.availableModels.collectAsState()
    val enabledModels by viewModel.enabledModels.collectAsState()
    val isRefreshingModels by viewModel.isRefreshingModels.collectAsState()
    val quotas by viewModel.quotas.collectAsState()
    val summarizingModelName by viewModel.summarizingModelName.collectAsState()
    val pendingQueuedUserMessage by viewModel.pendingQueuedUserMessage.collectAsState()

    val isDevModeEnabled by viewModel.isDevModeEnabled.collectAsState()
    val chatFontScale by viewModel.chatFontScale.collectAsState(initial = 1.0f)
    val claudeCompacting by claudeBackend.isCompacting.collectAsState()
    // Antigravity: a /compact the user sent is running; the chat's context window reading (/context, its chip)
    val agyCompacting by viewModel.agyBackend.isCompacting.collectAsState()
    val bridgeStatusMessage by viewModel.bridgeStatusMessage.collectAsState()
    val isReconnecting by viewModel.isReconnecting.collectAsState()
    val isBridgeOnline by viewModel.isBridgeOnline.collectAsState()
    val bridgeUiState by viewModel.bridgeUiState.collectAsState()
    val connectionState by viewModel.connectionState.collectAsState()
    val conversationError by viewModel.conversationError.collectAsState()
    val activeInstances by viewModel.activeInstances.collectAsState()
    val isActivelyRunning by viewModel.isCurrentChatActivelyRunning.collectAsState()
    val isBackgroundActive by viewModel.isCurrentChatBackgroundActive.collectAsState()
    val queuedMessages by viewModel.queuedMessages.collectAsState()
    val preferredModelName by viewModel.preferredModelName.collectAsState()
    val isLocalToolsEnabled by viewModel.isLocalToolsEnabled.collectAsState(initial = false)
    val isLocalToolsInstalled by viewModel.isLocalToolsInstalled.collectAsState(initial = false)
    val useSshTerminal by viewModel.useSshTerminal.collectAsState(initial = false)
    val agyHubUrl by viewModel.agyHubUrl.collectAsState(initial = AuthPreferences.currentHubUrl)
    val groupChatsByWorkspace by viewModel.groupChatsByWorkspace.collectAsState()
    val groupAgentSteps by viewModel.groupAgentSteps.collectAsState()
    val groupStepsMin by viewModel.groupStepsMin.collectAsState()
    val showMessageStats by viewModel.showMessageStats.collectAsState()
    val showArchivedChats by viewModel.showArchivedChats.collectAsState()
    LaunchedEffect(Unit) { com.example.gemini.data.pc.PcConnect.init(context) }
    val talkBackOn = rememberTalkBackOn()
    val chatHeaderItems by viewModel.chatHeaderItems.collectAsState()
    val isTranscribingAudio by viewModel.isTranscribingAudio.collectAsState()
    val pendingLoginUrl by viewModel.pendingLoginUrl.collectAsState()
    val agyLoginIssue by viewModel.agyLoginIssue.collectAsState()
    val hubStatus by viewModel.hubStatus.collectAsState()
    val systemConnectionState by viewModel.systemConnectionState.collectAsState()
    var auraHomeVoice by rememberSaveable { mutableStateOf(false) }
    var isBridgeBannerDismissed by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(bridgeUiState) {
        if (bridgeUiState is AntigravityBridgeUiState.Connected) {
            isBridgeBannerDismissed = false
        }
    }

    val requestCloseDrawer by com.example.gemini.data.live.ChatContextBridge.requestCloseDrawer.collectAsState()
    LaunchedEffect(requestCloseDrawer) {
        if (requestCloseDrawer) {
            if (drawerState.isOpen || drawerState.targetValue == DrawerValue.Open) {
                drawerState.close()
            }
            com.example.gemini.data.live.ChatContextBridge.requestCloseDrawer.value = false
        }
    }
    // The clean Aura UI is permanent across all conversations.
    val isAuraHome = !isInFloatingWindow
    val auraAutoSend by com.example.gemini.data.jarvis.JarvisPreferences.autoSend.state.collectAsState()
    val isNetworkConnected by viewModel.isNetworkConnectedState.collectAsState()
    val isAnyGenerationOrTaskActive by viewModel.isAnyGenerationOrTaskActive.collectAsState()
    val screenAwakeReasons by viewModel.screenAwakeReasons.collectAsState()
    var screenAwakeInfoOpen by remember { mutableStateOf(false) }

    val isAppDark = com.example.gemini.theme.isAppInDarkTheme()
    val view = androidx.compose.ui.platform.LocalView.current
    val isDrawerOpen = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open

    DisposableEffect(isAuraHome, isAppDark, overlay.showCustomizeScreen, overlay.showImagesGalleryScreen) {
        val window = (context as? Activity)?.window
        if (window != null && !view.isInEditMode) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                window.isNavigationBarContrastEnforced = false
            }
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = true
            insetsController.isAppearanceLightNavigationBars = true
        }
        onDispose {}
    }

    DisposableEffect(isAnyGenerationOrTaskActive) {
        val window = (context as? Activity)?.window
        if (isAnyGenerationOrTaskActive) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) {
            viewModel.onDrawerOpened()
        }
    }

    val serverStatus by com.example.gemini.data.local.LocalServerManager.status.collectAsState()
    val isLocalRunning = serverStatus is com.example.gemini.data.local.LocalServerStatus.Running
    val isLocalStarting = serverStatus is com.example.gemini.data.local.LocalServerStatus.Starting
    val isLocalStopped = serverStatus is com.example.gemini.data.local.LocalServerStatus.Stopped
    val isLocalError = serverStatus is com.example.gemini.data.local.LocalServerStatus.Error
    // an error card's "Reconnect in Settings" (an OpenCode account the provider rejected)
    LaunchedEffect(Unit) {
        com.example.gemini.ui.opencode.OpenCodeUiEvents.openProviders.collect {
            overlay.openCodeSettingsPage = com.example.gemini.ui.opencode.OpenCodeSettingsPage.PROVIDERS
            overlay.showSettingsDialog = true
        }
    }
    LaunchedEffect(Unit) {
        com.example.gemini.ui.apikey.DirectApiUiEvents.openSettings.collect {
            overlay.openApiKeySettings = true
            overlay.showSettingsDialog = true
        }
    }
    var isInitialGracePeriod by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        val startedAt = System.currentTimeMillis()
        while (isInitialGracePeriod) {
            val elapsed = System.currentTimeMillis() - startedAt
            val serverBusy = com.example.gemini.data.local.LocalServerManager.status.value is com.example.gemini.data.local.LocalServerStatus.Starting ||
                com.example.gemini.data.local.LocalServerManager.status.value is com.example.gemini.data.local.LocalServerStatus.Stopping
            if (elapsed >= 12_000L || (!serverBusy && elapsed >= 6_000L && systemConnectionState.status != com.example.gemini.data.remote.SystemStatus.OFFLINE)) {
                isInitialGracePeriod = false
                break
            }
            kotlinx.coroutines.delay(400L)
        }
    }

    LaunchedEffect(overlay.showSettingsDialog) {
        if (overlay.showSettingsDialog) {
            viewModel.loadSecurityAndProjectSettings()
        }
    }

    // Jarvis (voice or its panel) asked to show a settings page
    val jarvisSettingsRequest by com.example.gemini.data.jarvis.JarvisController.settingsRequest.collectAsState()
    LaunchedEffect(jarvisSettingsRequest) {
        val name = jarvisSettingsRequest ?: return@LaunchedEffect
        overlay.requestedSettingsSection = runCatching { com.example.gemini.ui.settings.SettingsSection.valueOf(name) }.getOrNull()
        overlay.showSettingsDialog = true
        com.example.gemini.data.jarvis.JarvisController.consumeSettingsRequest()
    }
    val screenSettingsRequest by viewModel.requestedSettingsSection.collectAsState()
    LaunchedEffect(screenSettingsRequest) {
        val name = screenSettingsRequest ?: return@LaunchedEffect
        overlay.requestedSettingsSection = runCatching { com.example.gemini.ui.settings.SettingsSection.valueOf(name) }.getOrNull()
        overlay.showSettingsDialog = true
        viewModel.consumeRequestedSettingsSection()
    }

    // Antigravity cloud agents (Remote Agents): cloud projects, through the hub
    LaunchedEffect(Unit) { com.example.gemini.data.agent.agy.AgyCloud.init(context) }
    val cloudProjects by com.example.gemini.data.agent.agy.AgyCloud.projects.collectAsState()
    // off by default (Settings → Antigravity → Cloud agents): then nothing cloud is asked for or shown
    val cloudEnabled by com.example.gemini.data.agent.agy.AgyCloud.enabled.collectAsState()
    LaunchedEffect(systemConnectionState.canSend, cloudEnabled) {
        if (systemConnectionState.canSend && cloudEnabled) com.example.gemini.data.agent.agy.AgyCloud.refreshProjects()
    }

    // Antigravity voice call (a live spoken call with the agent about the chat on screen)
    val voiceCall by com.example.gemini.data.voice.AgyVoiceCall.state.collectAsState()
    val agyPickedModel by viewModel.agyBackend.selectedModelId.collectAsState()
    val beginVoiceCall: () -> Unit = {
        val title = currentConv?.title?.takeIf { it.isNotBlank() && it != "New Chat" } ?: "Voice chat"
        com.example.gemini.data.voice.AgyVoiceCall.start(context, title) { viewModel.agyBackend.prepareVoiceCall() }
    }
    val voiceCallPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) beginVoiceCall()
        else com.example.gemini.ui.components.AppToastHelper.showToast(
            "Voice calls need microphone access.", com.example.gemini.ui.components.ChatToastType.ERROR
        )
    }
    val callWithMicPermission: () -> Unit = {
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) beginVoiceCall()
        else voiceCallPermission.launch(android.Manifest.permission.RECORD_AUDIO)
    }

    // before the first call: pick a voice (swipe through them and hear each one)
    var showVoicePicker by remember { mutableStateOf(false) }
    val onStartVoiceCall: () -> Unit = {
        com.example.gemini.data.voice.AgyVoicePreferences.init(context)
        when {
            voiceCall.active -> com.example.gemini.data.voice.AgyVoiceCall.setMinimized(false)
            !systemConnectionState.canSend -> com.example.gemini.ui.components.AppToastHelper.showToast(
                "Start the server to call Antigravity.", com.example.gemini.ui.components.ChatToastType.ERROR
            )
            // agy refuses voice calls for cloud chats (its /voice/ws answers 404 for them)
            currentConv?.cloudProjectId != null -> com.example.gemini.ui.components.AppToastHelper.showToast(
                com.example.gemini.data.voice.AgyVoiceCall.CLOUD_CHAT_NO_VOICE, com.example.gemini.ui.components.ChatToastType.INFO
            )
            !com.example.gemini.data.voice.AgyVoicePreferences.picked.value -> showVoicePicker = true
            else -> callWithMicPermission()
        }
    }
    if (showVoicePicker) {
        com.example.gemini.ui.voice.AgyVoicePickerDialog(
            initialVoice = com.example.gemini.data.voice.AgyVoicePreferences.voice.value,
            actionLabel = { "Call with $it" },
            onChoose = { name ->
                com.example.gemini.data.voice.AgyVoicePreferences.setVoice(name)
                com.example.gemini.data.voice.AgyVoicePreferences.setPicked()
                showVoicePicker = false
                callWithMicPermission()
            },
            onDismiss = { showVoicePicker = false }
        )
    }
    // the voice agent moved the call to another chat (it started a new one): show that chat
    LaunchedEffect(Unit) {
        com.example.gemini.data.voice.AgyVoiceCall.conversationMoved.collect { id -> viewModel.selectConversation(id) }
    }
    val startVoiceCallNow by rememberUpdatedState(onStartVoiceCall)
    LaunchedEffect(Unit) {
        com.example.gemini.data.voice.VoiceCallLauncher.pending.collect { at ->
            if (at == 0L) return@collect
            val serverUp = kotlinx.coroutines.withTimeoutOrNull(90_000) {
                viewModel.systemConnectionState.firstOrNull { it.canSend }
            } != null
            if (!com.example.gemini.data.voice.VoiceCallLauncher.consumePending()) return@collect
            when {
                com.example.gemini.data.voice.AgyVoiceCall.state.value.active -> com.example.gemini.data.voice.AgyVoiceCall.setMinimized(false)
                !serverUp -> com.example.gemini.ui.components.AppToastHelper.showToast(
                    "Start the server to call Antigravity.", com.example.gemini.ui.components.ChatToastType.ERROR
                )
                else -> {
                    viewModel.openLastCallChat()
                    startVoiceCallNow()
                }
            }
        }
    }
    // the model picked for the chat changed during the call: the agent plans with it from now on
    LaunchedEffect(agyPickedModel, voiceCall.inCall) {
        if (voiceCall.inCall) com.example.gemini.data.voice.AgyVoiceCall.setPlanModel(viewModel.agyBackend.planModelNumber())
    }

    val auraJarvisMicPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            com.example.gemini.data.live.AuraLiveVoiceManager.handleActionTap(context)
        } else {
            com.example.gemini.ui.components.AppToastHelper.showToast(
                "Aura voice needs microphone access.", com.example.gemini.ui.components.ChatToastType.ERROR
            )
        }
    }
    val onActionTapAuraJarvis: () -> Unit = {
        val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            auraJarvisMicPermission.launch(android.Manifest.permission.RECORD_AUDIO)
        } else {
            com.example.gemini.data.live.AuraLiveVoiceManager.handleActionTap(context)
        }
    }
    val onActionDoubleTapAuraJarvis: () -> Unit = {
        com.example.gemini.data.live.AuraLiveVoiceManager.handleActionDoubleTap(context)
    }
    val startAuraJarvis = onActionTapAuraJarvis

    val screenCaptureLauncher = rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK && result.data != null) {
            val projectionManager = context.getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE) as? android.media.projection.MediaProjectionManager
            if (projectionManager != null) {
                val resultData = result.data!!
                scope.launch {
                    try {
                        if (!com.example.gemini.data.live.AuraLiveVoiceManager.isLive()) {
                            com.example.gemini.data.live.AuraLiveVoiceManager.startSession(context)
                            if (!com.example.gemini.data.live.AuraLiveVoiceManager.isLive()) {
                                Toast.makeText(context, "Enable Accessibility & permissions to start Voice Mode before screen sharing.", Toast.LENGTH_SHORT).show()
                                return@launch
                            }
                        }
                        repeat(12) {
                            if (com.example.gemini.data.live.AuraLiveVoiceService.isRunning()) return@repeat
                            delay(50L)
                        }
                        com.example.gemini.data.live.AuraLiveVoiceService.elevateToMediaProjection()
                        val projection = projectionManager.getMediaProjection(result.resultCode, resultData)
                        if (projection != null) {
                            val metrics = context.resources.displayMetrics
                            val captureMgr = com.example.gemini.data.vision.ScreenCaptureManager.getInstance()
                            captureMgr.onStoppedListener = {
                                com.example.gemini.data.live.AuraLiveVoiceService.demoteFromMediaProjection()
                            }
                            val started = captureMgr.startCapture(projection, metrics) { jpeg ->
                                com.example.gemini.data.live.AuraLiveVoiceManager.sendScreenFrame(jpeg)
                            }
                            if (started) {
                                Toast.makeText(context, "Screen sharing live. Aura is viewing your screen.", Toast.LENGTH_SHORT).show()
                            } else {
                                com.example.gemini.data.live.AuraLiveVoiceService.demoteFromMediaProjection()
                                Toast.makeText(context, "Could not start screen sharing", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            com.example.gemini.data.live.AuraLiveVoiceService.demoteFromMediaProjection()
                            Toast.makeText(context, "Could not obtain screen projection", Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Exception) {
                        com.example.gemini.data.live.AuraLiveVoiceService.demoteFromMediaProjection()
                        Toast.makeText(context, "Screen share error: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    DisposableEffect(viewModel) {
        com.example.gemini.data.live.ChatContextBridge.attach(viewModel)
        com.example.gemini.data.live.AuraLiveVoiceManager.requestScreenShareCallback = {
            val pm = context.getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE) as? android.media.projection.MediaProjectionManager
            pm?.let { screenCaptureLauncher.launch(it.createScreenCaptureIntent()) }
        }
        onDispose {
            com.example.gemini.data.live.AuraLiveVoiceManager.requestScreenShareCallback = null
        }
    }
    val pendingApprovals by viewModel.pendingApprovals.collectAsState()

    LaunchedEffect(overlay.currentToast) {
        if (overlay.currentToast != null) {
            delay(3500)
            overlay.currentToast = null
        }
    }

    val agyAuthInfo by viewModel.agyAuthInfo.collectAsState()
    val isAuthBusy by viewModel.isAuthBusy.collectAsState()
    val auraMemories by com.example.gemini.data.memory.AuraMemoryV2.memories.collectAsState()
    val voiceGreetingName = remember(auraMemories) {
        com.example.gemini.data.memory.AuraMemoryV2.getRememberedUserName()
    }
    LaunchedEffect(isBridgeOnline) {
        if (isBridgeOnline == true) {
            com.example.gemini.data.memory.AuraMemoryV2.syncNameFromBridgeAsync()
        }
    }

    // Per-agent health for the status dot, accounts, new-chat picker and empty chat (only enabled agents)
    val enabledAgents by viewModel.enabledAgents.collectAsState()
    val hasChosenAgents by viewModel.hasChosenAgents.collectAsState()
    val claudeStartup by claudeBackend.startupStatus.collectAsState()
    val claudeModelList by claudeBackend.availableModels.collectAsState()
    val claudeModelsError by claudeBackend.modelsError.collectAsState()
    val claudeModelsRefreshing by claudeBackend.isRefreshingModels.collectAsState()
    val claudeState by viewModel.claudeAccount.state.collectAsState()
    // a chat on a custom provider's model needs no Claude login: it can send (and shows no sign-in prompt) signed out
    val claudeChatState = if (
        com.example.gemini.data.agent.claude.ClaudeChatBackend.providerOf(selectedModelId).isNotEmpty() &&
        (claudeState == com.example.gemini.data.agent.claude.ClaudeStatus.SIGNED_OUT || claudeState == com.example.gemini.data.agent.claude.ClaudeStatus.SIGNING_IN)
    ) com.example.gemini.data.agent.claude.ClaudeStatus.READY else claudeState
    val claudeStatusError by viewModel.claudeAccount.statusError.collectAsState()
    val serverRestarting = serverStatus is com.example.gemini.data.local.LocalServerStatus.Starting ||
        serverStatus is com.example.gemini.data.local.LocalServerStatus.Stopping
    val restartLocalServer = {
        com.example.gemini.ui.components.AppToastHelper.showToast(if (AuthPreferences.currentRemoteMode) "Restarting the server over SSH…" else "Restarting the local server…", com.example.gemini.ui.components.ChatToastType.INFO)
        com.example.gemini.data.local.LocalServerManager.restartServer(context)
    }
    val recheckClaude = {
        com.example.gemini.ui.components.AppToastHelper.showToast("Checking Claude Code…", com.example.gemini.ui.components.ChatToastType.INFO)
        viewModel.claudeAccount.refreshStatus()
    }
    val isSwitchingAgyAccount by com.example.gemini.data.remote.AgyBridgeService.instance.isSwitchingAccount.collectAsState()
    val agyEntry = if (com.example.gemini.domain.model.AgentKind.AGY in enabledAgents) {
        com.example.gemini.ui.agents.agyStatusEntry(
            state = systemConnectionState,
            authInfo = agyAuthInfo,
            isAuthBusy = isAuthBusy,
            inStartupGrace = isInitialGracePeriod,
            serverRestarting = serverRestarting,
            onSignIn = { viewModel.loginToAgyHub(force = true) },
            onCheckAuth = { viewModel.checkAgyAuthStatus(userInitiated = true) },
            onRetry = {
                com.example.gemini.ui.components.AppToastHelper.showToast("Reconnecting to Antigravity…", com.example.gemini.ui.components.ChatToastType.INFO)
                viewModel.retryConnections()
            },
            onRestartServer = restartLocalServer,
            isSwitchingAccount = isSwitchingAgyAccount
        )
    } else null
    val claudeEntry = if (com.example.gemini.domain.model.AgentKind.CLAUDE in enabledAgents) {
        com.example.gemini.ui.agents.claudeStatusEntry(
            state = claudeState,
            status = claudeStatus,
            error = claudeStatusError,
            serverRestarting = serverRestarting,
            inStartupGrace = isInitialGracePeriod,
            onSignIn = { overlay.showClaudeLogin = true },
            onSetup = { overlay.openClaudeSetup() },
            onRestartServer = restartLocalServer,
            onRetry = recheckClaude
        )
    } else null
    val openCodeEntry = if (com.example.gemini.domain.model.AgentKind.OPENCODE in enabledAgents) {
        com.example.gemini.ui.agents.openCodeStatusEntry(
            state = openCodeState,
            status = openCodeStatus,
            serverRestarting = serverRestarting,
            inStartupGrace = isInitialGracePeriod,
            // installs right away; Settings → Aura Free shows the progress
            onSetup = {
                viewModel.openCodeBackend.startCliJob("install")
                overlay.openCodeSettingsPage = com.example.gemini.ui.opencode.OpenCodeSettingsPage.SERVER
                overlay.showSettingsDialog = true
            },
            onRestartServer = restartLocalServer,
            onRetry = { viewModel.openCodeBackend.retryConnections() }
        )
    } else null
    val codexEntry = if (com.example.gemini.domain.model.AgentKind.CODEX in enabledAgents) {
        com.example.gemini.ui.agents.codexStatusEntry(
            state = codexState,
            status = codexStatus,
            account = codexAccount,
            serverRestarting = serverRestarting,
            inStartupGrace = isInitialGracePeriod,
            // installs right away; Settings → Codex shows the progress
            onSetup = {
                codexBackend.startCliJob("install")
                overlay.codexSettingsPage = com.example.gemini.ui.codex.CodexSettingsPage.SERVER
                overlay.showSettingsDialog = true
            },
            // starts the sign-in; Settings → Codex shows the code or the browser link
            onSignIn = {
                codexBackend.startLogin(deviceCode = com.example.gemini.data.preferences.AuthPreferences.currentRemoteMode)
                overlay.codexSettingsPage = com.example.gemini.ui.codex.CodexSettingsPage.ACCOUNT
                overlay.showSettingsDialog = true
            },
            onRestartServer = restartLocalServer,
            onRetry = { codexBackend.retryConnections() }
        )
    } else null
    val apiKeyEntry = if (com.example.gemini.domain.model.AgentKind.API_KEY in enabledAgents) {
        com.example.gemini.ui.agents.apiKeyStatusEntry(
            configuredCount = directApiConfigured.size,
            modelCount = directApiModelCount,
            onConfigure = {
                overlay.openApiKeySettings = true
                overlay.showSettingsDialog = true
            }
        )
    } else null
    val dshEntry = if (com.example.gemini.domain.model.AgentKind.DSH in enabledAgents) {
        com.example.gemini.ui.agents.dshStatusEntry(
            state = dshState,
            status = dshStatus,
            serverRestarting = serverRestarting,
            inStartupGrace = isInitialGracePeriod,
            onSetup = { com.example.gemini.ui.dsh.openDshSettings(com.example.gemini.ui.dsh.DshSettingsPage.SERVER) },
            onRestartServer = restartLocalServer,
            onRetry = { viewModel.dshBackend.retryConnections() }
        )
    } else null
    val zcodeEntry = if (com.example.gemini.domain.model.AgentKind.ZCODE in enabledAgents) {
        com.example.gemini.ui.agents.zcodeStatusEntry(
            state = zcodeState,
            status = zcodeStatus,
            serverRestarting = serverRestarting,
            inStartupGrace = isInitialGracePeriod,
            onSetup = {
                overlay.zcodeSettingsPage = when (zcodeState) {
                    com.example.gemini.data.agent.zcode.ZcodeState.NOT_INSTALLED,
                    com.example.gemini.data.agent.zcode.ZcodeState.NODE_MISSING -> com.example.gemini.ui.zcode.ZcodeSettingsPage.RUNTIME
                    else -> com.example.gemini.ui.zcode.ZcodeSettingsPage.ACCOUNT
                }
                overlay.showSettingsDialog = true
            },
            onRestartServer = restartLocalServer,
            onRetry = { zcodeBackend.retryConnections() }
        )
    } else null
    val aiStudioEntry = if (com.example.gemini.domain.model.AgentKind.AI_STUDIO in enabledAgents) {
        com.example.gemini.ui.agents.aiStudioStatusEntry(
            state = aiStudioState,
            onConfigure = {
                overlay.openAiStudioSettings = true
                overlay.showSettingsDialog = true
            },
            onSignIn = {
                com.example.gemini.ui.aistudio.openAiStudioSignIn(aiStudioPageUrl, aiStudioBackend)
            },
            onRetry = { aiStudioBackend.retryConnections() }
        )
    } else null
    val agentEntries = listOfNotNull(agyEntry, claudeEntry, openCodeEntry, codexEntry, dshEntry, zcodeEntry, apiKeyEntry, aiStudioEntry)

    // Codex's "/" commands that open a screen of the app instead of going to Codex
    val handleCodexCommand: (com.example.gemini.data.agent.codex.CodexChatBackend.AppCommand) -> Unit = { cmd ->
        when (cmd) {
            com.example.gemini.data.agent.codex.CodexChatBackend.AppCommand.MODEL_PICKER -> overlay.showModelSelector = true
            com.example.gemini.data.agent.codex.CodexChatBackend.AppCommand.SETTINGS -> { overlay.openCodexSettings = true; overlay.showSettingsDialog = true }
            com.example.gemini.data.agent.codex.CodexChatBackend.AppCommand.MCP -> {
                overlay.codexSettingsPage = com.example.gemini.ui.codex.CodexSettingsPage.MCP
                overlay.showSettingsDialog = true
            }
            com.example.gemini.data.agent.codex.CodexChatBackend.AppCommand.NEW_CHAT -> viewModel.startNewChat(com.example.gemini.domain.model.AgentKind.CODEX)
        }
    }

    // Slash commands Claude's CLI only shows in a terminal: the app opens its own screen instead
    val handleClaudeCommand: (com.example.gemini.data.agent.claude.ClaudeAppCommand) -> Unit = { cmd ->
        when (cmd) {
            com.example.gemini.data.agent.claude.ClaudeAppCommand.Usage -> overlay.showClaudeUsage = true
            com.example.gemini.data.agent.claude.ClaudeAppCommand.Context -> overlay.showClaudeContext = true
            com.example.gemini.data.agent.claude.ClaudeAppCommand.ModelPicker -> overlay.showModelSelector = true
            com.example.gemini.data.agent.claude.ClaudeAppCommand.Mcp -> {
                overlay.claudeSettingsPage = com.example.gemini.ui.claude.ClaudeSettingsPage.MCP
                overlay.showSettingsDialog = true
            }
            com.example.gemini.data.agent.claude.ClaudeAppCommand.Settings -> {
                overlay.claudeSettingsPage = com.example.gemini.ui.claude.ClaudeSettingsPage.DEFAULTS
                overlay.showSettingsDialog = true
            }
            com.example.gemini.data.agent.claude.ClaudeAppCommand.NewChat -> viewModel.startNewChat(com.example.gemini.domain.model.AgentKind.CLAUDE)
            is com.example.gemini.data.agent.claude.ClaudeAppCommand.Done ->
                com.example.gemini.ui.components.AppToastHelper.showToast(cmd.message, com.example.gemini.ui.components.ChatToastType.SUCCESS)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.authFeedbackMessage.collect { msg ->
            val lower = msg.lowercase(java.util.Locale.ROOT)
            val toastType = when {
                lower.contains("not signed in") || lower.contains("error") || lower.contains("failed") ||
                    lower.contains("cannot") || lower.contains("unable") ->
                    com.example.gemini.ui.components.ChatToastType.ERROR
                lower.contains("signed in") || lower.contains("success") || lower.contains("logged out") ->
                    com.example.gemini.ui.components.ChatToastType.SUCCESS
                else -> com.example.gemini.ui.components.ChatToastType.INFO
            }
            overlay.showToast(msg, toastType)
        }
    }

    LaunchedEffect(Unit) {
        com.example.gemini.ui.components.AppToastHelper.toastFlow.collect { toast ->
            overlay.currentToast = toast
        }
    }

    val attachments by viewModel.attachments.collectAsState()
    val isUploadingAttachment by viewModel.isUploadingAttachment.collectAsState()
    val attachmentProgress by viewModel.attachmentProgress.collectAsState()
    var activeConversationKey by remember { mutableStateOf(currentConv?.id ?: "new") }
    // The keyboard edits this buffer directly (like a native EditText). Holding the text as a TextFieldValue here made
    // every key press round-trip through this screen; with long text that lagged and some keyboards (e.g. Samsung)
    // lost track of the word being typed, merging words ("I a" -> "Ia").
    val inputState = remember {
        viewModel.getDraft(currentConv?.id ?: "new").let { TextFieldState(it.text, it.selection) }
    }

    LaunchedEffect(currentConv?.id) {
        val newKey = currentConv?.id ?: "new"
        if (newKey != activeConversationKey) {
            viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection))
            activeConversationKey = newKey
            val draft = viewModel.getDraft(newKey)
            inputState.edit {
                replace(0, length, draft.text)
                selection = draft.selection
            }
            ToolCallExpansionCache.setChat(newKey)
            CodeBlockExpansionCache.setChat(newKey)
        }
    }
    // Keep the open chat's draft in step with the input, after each frame rather than inside the key press
    LaunchedEffect(inputState) {
        snapshotFlow { activeConversationKey to TextFieldValue(inputState.text.toString(), inputState.selection) }
            .collect { (key, value) ->
                viewModel.setDraft(key, value)
                if (value.text.isNotEmpty()) viewModel.onUserStartedTyping()
            }
    }
    val chatInputFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    if (!isInFloatingWindow) {
        val runHandoff by com.example.gemini.data.run.RunPanel.chatHandoff.collectAsState()
        LaunchedEffect(runHandoff) {
            val handed = runHandoff ?: return@LaunchedEffect
            com.example.gemini.data.run.RunPanel.chatHandoff.value = null
            val cur = inputState.text.toString()
            inputState.setTextAndPlaceCursorAtEnd(if (cur.isBlank()) handed else "$cur\n\n$handed")
            runCatching { chatInputFocusRequester.requestFocus() }
        }
    }
    // The `/` and `@` popups depend only on the command / mention being typed, so ordinary typing doesn't redraw this screen
    val slashTrigger by remember {
        derivedStateOf {
            val text = inputState.text
            val index = text.lastIndexOf('/')
            val isCommand = index == 0 || (index > 0 && text[index - 1].isWhitespace())
            if (isCommand && !text.subSequence(index, text.length).contains(' ')) {
                SlashTrigger(index, text.subSequence(index + 1, text.length).toString(), text.subSequence(0, index).isBlank())
            } else null
        }
    }
    val mentionTrigger by remember {
        derivedStateOf {
            val text = inputState.text
            val index = text.lastIndexOf('@')
            if (index >= 0 && !text.subSequence(index + 1, text.length).contains(' ')) {
                MentionTrigger(index, text.subSequence(index + 1, text.length).toString())
            } else null
        }
    }
    // Project checkpoints: the open chat's restore points, the "go back" sheet, and the one-time "track this project?"
    val messageCheckpoints by viewModel.messageCheckpoints.collectAsState()
    val checkpointSettings by com.example.gemini.data.checkpoint.ProjectCheckpoints.settings.collectAsState()
    val askedTrackProjects = remember { mutableSetOf<String>() }
    val newChatProjectPath = com.example.gemini.data.checkpoint.ProjectCheckpoints.pathOf(currentConv?.workspaceUri)
    val newChatEmpty = messages.isEmpty()
    LaunchedEffect(newChatProjectPath, newChatEmpty, checkpointSettings?.mode, currentConv?.isCloud) {
        val path = newChatProjectPath ?: return@LaunchedEffect
        if (!newChatEmpty || currentConv?.isCloud == true) return@LaunchedEffect
        if (checkpointSettings?.mode != com.example.gemini.data.checkpoint.CheckpointSettings.MODE_SELECTED) return@LaunchedEffect
        if (path in askedTrackProjects) return@LaunchedEffect
        delay(400)
        val st = com.example.gemini.data.checkpoint.ProjectCheckpoints.projectState(path).getOrNull() ?: return@LaunchedEffect
        if (st.shouldAsk) {
            askedTrackProjects.add(path)
            overlay.trackProjectAsk = st
        }
    }
    val thinkingPref by viewModel.thinkingPreference.collectAsState()
    val isConversationsLoading by viewModel.isConversationsLoading.collectAsState()
    val hasReceivedInitialSync by viewModel.hasReceivedInitialSync.collectAsState()

    val allSlashCommands by com.example.gemini.data.remote.SlashCommandsCache.commands.collectAsState()
    val codexSlashCommands by codexBackend.slashCommands.collectAsState()
    val dshSlashCommands by dshBackend.slashCommands.collectAsState()
    val zcodeSlashCommands by zcodeBackend.slashCommands.collectAsState()
    val effectiveSlashCommands = if (isClaudeChat) claudeSlashCommands else if (isCodexChat) codexSlashCommands else if (isDshChat) dshSlashCommands else if (isZcodeChat) zcodeSlashCommands else if (isOpenCodeChat || isApiKeyChat || isAiStudioChat) emptyList() else allSlashCommands

    val isVoiceChat = com.example.gemini.domain.model.SessionClassification.isVoiceConversation(
        conv = currentConv,
        knownVoiceSessionIds = com.example.gemini.data.live.VoiceSessionStore.sessionIds(),
        activeVoiceConvId = com.example.gemini.data.live.ChatContextBridge.activeVoiceConvId
    )
    LaunchedEffect(currentConv?.id, selectedModelId, agyHubUrl, systemConnectionState.isHubOnline, isAgyChat, isVoiceChat) {
        if (isAgyChat && !isVoiceChat && systemConnectionState.isHubOnline) {
            com.example.gemini.data.remote.SlashCommandsCache.getCommands(agyHubUrl)
        }
    }

    LaunchedEffect(currentConv?.id, agyHubUrl, systemConnectionState, isAgyChat, isVoiceChat) {
        if (isAgyChat && !isVoiceChat && systemConnectionState.isHubOnline) {
            val curId = currentConv?.id
            val isExisting = currentConv != null && currentConv?.title != "New Chat" && conversations.any { it.id == currentConv?.id }
            if (!curId.isNullOrBlank() && curId != "new" && isExisting && messages.isEmpty()) {
                viewModel.startPersistentStream(curId)
            }
        }
    }

    // Granular block-level feed item expansion from pre-warmed background cache (0ms UI thread work)
    // model ids → display names for the "Switched to …" dividers (Claude: resolved ids; Antigravity: enum names)
    val claudeModelInfos by claudeBackend.modelInfos.collectAsState()
    val modelNameOf: (String) -> String = remember(isClaudeChat, claudeModelInfos, availableModels) {
        { id ->
            if (isClaudeChat) {
                (claudeModelInfos.firstOrNull { it.resolvedModel == id && it.value != "default" } ?: claudeModelInfos.firstOrNull { it.value == id })
                    ?.displayName?.takeIf { it.isNotBlank() } ?: id.removePrefix("claude-")
            } else {
                availableModels.firstOrNull { it.id == id || it.key == id }?.displayName ?: id
            }
        }
    }
    val agyVoiceChats by com.example.gemini.data.voice.AgyVoiceChats.chats.collectAsState()
    LaunchedEffect(currentConv?.id, isAgyChat) {
        if (isAgyChat) currentConv?.id?.let { com.example.gemini.data.voice.AgyVoiceChats.refresh(it) }
    }
    val voiceCallItems = remember(agyVoiceChats, currentConv?.id, isAgyChat, voiceCall.active, voiceCall.conversationId, voiceCall.startedAtWall) {
        val id = currentConv?.id
        if (!isAgyChat || id == null) emptyList() else {
            val live = voiceCall.active && voiceCall.conversationId == id && voiceCall.startedAtWall > 0
            buildList {
                agyVoiceChats[id].orEmpty().forEach { r ->
                    val start = r.startedAtMs ?: return@forEach
                    // the call going on now is shown live, not from an unfinished saved copy
                    if (live && r.stoppedAtMs == null) return@forEach
                    add(ChatFeedItem.VoiceCall("${id}_$start", start, r.durationMs, live = false, record = r))
                }
                if (live) add(ChatFeedItem.VoiceCall("${id}_live", voiceCall.startedAtWall, null, live = true, record = null))
            }.sortedBy { it.startedAt }
        }
    }
    var openVoiceTranscript by remember { mutableStateOf<com.example.gemini.data.voice.VoiceChatRecord?>(null) }
    openVoiceTranscript?.let { rec ->
        com.example.gemini.ui.voice.AgyVoiceTranscriptSheet(rec) { openVoiceTranscript = null }
    }
    val closeChatOverlays: () -> Unit = { overlay.closeAll() }
    LaunchedEffect(auraHomeVoice) {
        com.example.gemini.data.live.ChatContextBridge.isVoiceLandingVisible = auraHomeVoice
    }
    val requestSwitchToChat by com.example.gemini.data.live.ChatContextBridge.requestSwitchToChatTab.collectAsState()
    LaunchedEffect(requestSwitchToChat) {
        if (requestSwitchToChat) {
            closeChatOverlays()
            auraHomeVoice = false
            val bridge = com.example.gemini.data.live.ChatContextBridge
            bridge.isVoiceLandingVisible = false
            val explicitId = bridge.explicitlySelectedChatId
            if (!bridge.isNewChatDraft && explicitId == null && currentConv?.title != "New Chat") {
                val activeId = bridge.activeVoiceConvId
                if (activeId != null && currentConv?.id != activeId) {
                    viewModel.selectConversation(activeId)
                }
            }
            bridge.requestSwitchToChatTab.value = false
        }
    }
    val internalNavCmd by com.example.gemini.data.live.ChatContextBridge.internalNavCommand.collectAsState()
    LaunchedEffect(internalNavCmd) {
        val cmd = internalNavCmd ?: return@LaunchedEffect
        val bridge = com.example.gemini.data.live.ChatContextBridge
        when (val target = cmd.target) {
            is com.example.gemini.data.live.AppNavigationRouter.NavTarget.Drawer -> {
                closeChatOverlays()
                auraHomeVoice = false
                if (target.open) {
                    if (target.tabFilter != null) {
                        bridge.requestedDrawerTab.value = target.tabFilter
                    }
                    drawerState.open()
                } else {
                    drawerState.close()
                }
            }
            is com.example.gemini.data.live.AppNavigationRouter.NavTarget.Settings -> {
                closeChatOverlays()
                auraHomeVoice = false
                if (drawerState.isOpen || drawerState.targetValue == DrawerValue.Open) {
                    drawerState.close()
                }
                val sec = runCatching {
                    com.example.gemini.ui.settings.SettingsSection.valueOf(target.sectionName)
                }.getOrNull() ?: com.example.gemini.ui.settings.SettingsSection.MAIN
                kotlinx.coroutines.yield()
                overlay.requestedSettingsSection = sec
                overlay.showSettingsDialog = true
            }
            is com.example.gemini.data.live.AppNavigationRouter.NavTarget.Modal -> {
                closeChatOverlays()
                if (drawerState.isOpen || drawerState.targetValue == DrawerValue.Open) {
                    drawerState.close()
                }
                when (target.modalKey) {
                    "IMAGES_GALLERY" -> {
                        auraHomeVoice = false
                        overlay.showImagesGalleryScreen = true
                    }
                    "CUSTOMIZE" -> {
                        auraHomeVoice = false
                        overlay.showCustomizeScreen = true
                    }
                    "PROJECT_PICKER" -> {
                        auraHomeVoice = false
                        overlay.showProjectPickerDialog = true
                    }
                    "THEMES_PANEL" -> {
                        // Permanent Light Porcelain theme is locked; theme switcher panel disabled
                        auraHomeVoice = false
                    }
                    "ACCOUNTS" -> {
                        auraHomeVoice = false
                        overlay.showAccountsDialog = true
                    }
                    "MODEL_SELECTOR" -> {
                        auraHomeVoice = false
                        overlay.showModelSelector = true
                    }
                    "CLOSE_OVERLAYS" -> {
                        auraHomeVoice = false
                    }
                }
            }
            is com.example.gemini.data.live.AppNavigationRouter.NavTarget.ViewMode -> {
                closeChatOverlays()
                auraHomeVoice = false
                bridge.requestViewMode(target.mode)
            }
        }
        bridge.acknowledgeNavCommand(cmd.id)
    }
    val convKeyForSteps = currentConv?.id ?: "empty"
    var expandedStepGroups by remember(convKeyForSteps) { mutableStateOf(emptySet<String>()) }
    val convKey = currentConv?.id ?: "empty"

    val feedWindow = remember(convKey) { FeedWindow.stateFor(convKey) }
    SideEffect { FeedWindow.current = feedWindow }
    val rowTopId = feedWindow.topFor(messages)
    val olderOnServer = messages.isNotEmpty() && viewModel.hasOlderToLoad(convKey)
    val feedInput = remember(convKey, messages, selectedModelId, modelNameOf, voiceCallItems, rowTopId, olderOnServer) {
        FeedInput(convKey, messages, selectedModelId, modelNameOf, voiceCallItems, rowTopId, olderOnServer)
    }
    val isDarkTheme = com.example.gemini.theme.isAppInDarkTheme()
    val latestIsDarkTheme by rememberUpdatedState(isDarkTheme)
    val latestFeedInput by rememberUpdatedState(feedInput)
    var builtFeed by remember { mutableStateOf<FeedSnapshot?>(null) }
    LaunchedEffect(Unit) {
        snapshotFlow { latestFeedInput }
            .conflate()
            .collect { input ->
                val built = withContext(Dispatchers.Default) {
                    try {
                        FeedSnapshot.build(input).also { snap ->
                            ChatFeedCache.prewarm(snap.messages, isDark = latestIsDarkTheme, fromId = input.rowTopId)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("ChatScreen", "Could not build the chat's rows", e)
                        null
                    }
                }
                if (built != null) builtFeed = built
            }
    }
    val builtForThisChat = builtFeed?.takeIf { it.convKey == convKey && (it.messages.isNotEmpty() || messages.isEmpty()) }
    val instantFeed = remember(feedInput, builtForThisChat == null) {
        if (builtForThisChat == null && (messages.isEmpty() || messages.last().conversationId == convKey) &&
            ChatFeedCache.allParsed(messages, rowTopId)) FeedSnapshot.build(feedInput) else null
    }
    val lastFeed = remember(convKey) { arrayOfNulls<FeedSnapshot>(1) }
    val freshFeed = builtForThisChat ?: instantFeed
    if (freshFeed != null && freshFeed.messages.isNotEmpty()) lastFeed[0] = freshFeed
    val feedSnapshot = freshFeed ?: lastFeed[0]?.takeIf { messages.isNotEmpty() }
    val rowMessages = feedSnapshot?.messages ?: emptyList()
    val feedNotReady = feedSnapshot == null && messages.isNotEmpty()
    val feedItems = remember(feedSnapshot, groupAgentSteps, groupStepsMin, expandedStepGroups) {
        StepGroups.apply(feedSnapshot?.rows ?: emptyList(), groupAgentSteps, groupStepsMin, expandedKeys = expandedStepGroups, messages = rowMessages)
    }
    if (ChatPerf.on && feedItems.isNotEmpty()) SideEffect { ChatPerf.frame(convKey, feedItems.size) }

    val hasFeedItems = feedItems.isNotEmpty()
    val listState = remember(convKey, hasFeedItems) {
        LazyListState(firstVisibleItemIndex = if (feedItems.isNotEmpty()) feedItems.size else 0)
    }

    feedWindow.anchorFor(feedItems)?.let { (index, offset) -> SideEffect { listState.requestScrollToItem(index, offset) } }
    val windowMessages by rememberUpdatedState(messages)
    LaunchedEffect(listState, feedWindow) {
        val chatId = convKey
        var askedAtTotal = -1
        var askedAt = 0L
        snapshotFlow {
            val total = listState.layoutInfo.totalItemsCount
            val first = listState.firstVisibleItemIndex
            when {
                total == 0 || first > FeedWindow.PREFETCH_ROWS -> -1 to total
                else -> 1 to total
            }
        }
            .distinctUntilChanged()
            .collect { (zone, total) ->
                if (zone < 0) {
                    askedAtTotal = -1
                    if (listState.firstVisibleItemIndex > FeedWindow.PREFETCH_ROWS * 3) feedWindow.dropAnchor()
                    return@collect
                }
                val now = android.os.SystemClock.uptimeMillis()
                if (total == askedAtTotal && now - askedAt < FeedWindow.ASK_AGAIN_MS) {
                    return@collect
                }
                askedAtTotal = total
                askedAt = now
                if (feedWindow.hasAbove) {
                    feedWindow.olderStopped = false
                    feedWindow.loadEarlier(windowMessages, listState)
                } else if (viewModel.hasOlderToLoad(chatId)) {
                    feedWindow.olderStopped = FeedWindow.tooMuchLoaded(windowMessages)
                    if (!feedWindow.olderStopped) {
                        feedWindow.keepInPlace(listState)
                        viewModel.loadOlderMessages(chatId)
                    }
                }
            }
    }

    // Determine whether user is scrolled to the true bottom end (including tall last items)
    val isAtBottomState = remember(listState) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val totalItems = layoutInfo.totalItemsCount
            if (totalItems == 0) true
            else {
                val lastVisibleItem = layoutInfo.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf false
                val lastIndex = totalItems - 1
                if (lastVisibleItem.index < lastIndex) false
                else {
                    val viewportBottom = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding
                    val itemBottom = lastVisibleItem.offset + lastVisibleItem.size
                    itemBottom <= viewportBottom + 48
                }
            }
        }
    }
    val isAtBottom by isAtBottomState

    val newestMessageFirstRow = remember(feedItems) { firstRowOfNewestMessage(feedItems) }
    LaunchedEffect(listState, newestMessageFirstRow) {
        snapshotFlow {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: Int.MAX_VALUE
            lastVisible < newestMessageFirstRow
        }.collect { readingOlder.value = it }
    }

    val isAtTop by remember(listState) {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }
    }

    var scrollDirection by remember { mutableStateOf(ScrollDirection.DOWN) }
    var showScrollButton by remember { mutableStateOf(false) }
    var shouldAutoScroll by remember(convKey) { mutableStateOf(true) }
    var isUserDragging by remember { mutableStateOf(false) }

    val density = LocalDensity.current
    val imeInsets = WindowInsets.imeAnimationTarget
    var isKeyboardAnimating by remember { mutableStateOf(false) }
    var composerOverlayHeightPx by remember { mutableIntStateOf(0) }

    val focusCoordinator = com.example.gemini.ui.components.LocalAppFocusCoordinator.current

    DisposableEffect(focusCoordinator) {
        focusCoordinator.registerScreen(
            mode = com.example.gemini.AppViewMode.CHAT,
            onRequestFocus = {
                try {
                    chatInputFocusRequester.requestFocus()
                } catch (_: Exception) {}
            },
            onClearFocus = {
                focusManager.clearFocus(force = true)
            }
        )
        onDispose {
            focusCoordinator.unregisterScreen(com.example.gemini.AppViewMode.CHAT)
        }
    }

    val emptyScrollState = rememberScrollState()

    // Track user drag interactions so programmatic scrolling never turns off shouldAutoScroll
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    isUserDragging = true
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    isUserDragging = false
                }
            }
        }
    }

    // Synchronized Chat & Keyboard movement:
    // When keyboard rises, scroll list / empty state up in lockstep with the rising input bar so messages and recent workspaces stay visible.
    // When keyboard hides, Compose & Android handle layout expansion natively.
    LaunchedEffect(imeInsets, density, listState, emptyScrollState) {
        var previousIme = imeInsets.getBottom(density)

        snapshotFlow { imeInsets.getBottom(density) }
            .collect { currentIme ->
                val delta = currentIme - previousIme
                if (delta > 0) {
                    isKeyboardAnimating = true
                    if (feedItems.isNotEmpty()) {
                        // Messages list: scroll up
                        listState.scrollBy(delta.toFloat())
                    } else {
                        // Empty state in new chat: scroll up so recent workspaces remain visible
                        emptyScrollState.scrollBy(delta.toFloat())
                    }
                }
                if (currentIme == 0) {
                    isKeyboardAnimating = false
                    if (feedItems.isEmpty()) {
                        emptyScrollState.scrollTo(0)
                    }
                }
                previousIme = currentIme
            }
    }

    // Keep last assistant message lines & Copy row visible when multi-line composer expands vertically
    LaunchedEffect(listState, density, hasFeedItems) {
        var previousComposerPx = composerOverlayHeightPx
        snapshotFlow { composerOverlayHeightPx }
            .collect { currentHeightPx ->
                val delta = currentHeightPx - previousComposerPx
                if (delta > 0 && previousComposerPx > 0 && hasFeedItems && isAtBottom) {
                    listState.scrollBy(delta.toFloat())
                }
                previousComposerPx = currentHeightPx
            }
    }

    // Decoupled asynchronous scroll observer - only user drags can change autoscroll state
    LaunchedEffect(listState) {
        var prevIdx = listState.firstVisibleItemIndex
        var prevOff = listState.firstVisibleItemScrollOffset

        snapshotFlow {
            Triple(listState.isScrollInProgress, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        }.collect { (isScrolling, currentIndex, currentOffset) ->
            if (isScrolling && !isKeyboardAnimating) {
                showScrollButton = true
                val newDir = if (currentIndex < prevIdx || (currentIndex == prevIdx && currentOffset < prevOff)) {
                    ScrollDirection.UP
                } else if (currentIndex > prevIdx || (currentIndex == prevIdx && currentOffset > prevOff)) {
                    ScrollDirection.DOWN
                } else null

                if (newDir != null && newDir != scrollDirection) {
                    scrollDirection = newDir
                }
                // ONLY disable auto-scroll if the USER is actively dragging/swiping upwards
                if (isUserDragging && newDir == ScrollDirection.UP) {
                    shouldAutoScroll = false
                }
                prevIdx = currentIndex
                prevOff = currentOffset
            }
        }
    }

    // Re-enable auto-scroll whenever the user scrolls back to the bottom
    LaunchedEffect(isAtBottom) {
        if (isAtBottom) {
            shouldAutoScroll = true
        }
    }

    // Hide scroll button after scroll stops
    LaunchedEffect(listState.isScrollInProgress) {
        if (!listState.isScrollInProgress && showScrollButton) {
            delay(4000)
            showScrollButton = false
        }
    }

    // Antigravity: "Compact now" (context dialog) sends /compact, when the hub has it and the chat is free
    val agyCompact: (() -> Unit)? = if (isAgyChat && !isActivelyRunning && attachments.isEmpty() &&
        allSlashCommands.any { it.type == "command" && it.name.equals(com.example.gemini.data.remote.SlashCommandsCache.COMPACT, ignoreCase = true) }
    ) ({
        viewModel.sendMessage("/${com.example.gemini.data.remote.SlashCommandsCache.COMPACT}")
        overlay.userSentMessageTrigger++
    }) else null

    // isDarkTheme defined above for background prewarming
    // Background prewarm to ensure zero UI-thread lag during scroll (recent window of 12 messages)
    LaunchedEffect(messages.size, isDarkTheme) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            ChatFeedCache.prewarm(messages, windowSize = 12, isDark = isDarkTheme)
        }
    }


    // Scroll to bottom when user explicitly sends a message (instant), and once more when the rows hold the prompt just sent
    var promptsAtSend by remember(convKey) { mutableStateOf(-1) }
    LaunchedEffect(overlay.userSentMessageTrigger) {
        if (overlay.userSentMessageTrigger > 0) {
            shouldAutoScroll = true
            promptsAtSend = rowMessages.count { it.role == MessageRole.USER }
            if (feedItems.isNotEmpty()) listState.scrollToItem(feedItems.size)
            delay(3_000)
            promptsAtSend = -1
        }
    }
    LaunchedEffect(feedSnapshot) {
        val before = promptsAtSend
        if (before >= 0 && feedItems.isNotEmpty() &&
            rowMessages.count { it.role == MessageRole.USER } > before) {
            promptsAtSend = -1
            listState.scrollToItem(feedItems.size)
        }
    }

    // Smart auto-scroll during streaming & tool execution: follows live stream and tool calls smoothly without getting stuck
    val lastMsg = rowMessages.lastOrNull()
    val lastToolCalls = lastMsg?.toolCalls.orEmpty()
    val hasActiveImageGen by remember(rowMessages) {
        derivedStateOf {
            rowMessages.any { msg ->
                msg.toolCalls.any { tc ->
                    (tc.toolType == ToolType.GENERATE_IMAGE || tc.name.contains("image", ignoreCase = true)) &&
                        tc.status == "RUNNING"
                }
            }
        }
    }
    val isRunningOrStreaming = isActivelyRunning || (lastMsg?.isStreaming == true) || hasActiveImageGen

    // Memory stays bounded when an idle chat stays at its end
    val trimIdle by rememberUpdatedState(!isRunningOrStreaming)
    LaunchedEffect(listState, feedWindow) {
        val chatId = convKey
        snapshotFlow { isAtBottomState.value && trimIdle }.collectLatest { idleAtEnd ->
            if (!idleAtEnd) return@collectLatest
            delay(FeedWindow.TRIM_AFTER_MS)
            feedWindow.shrink(windowMessages)
            viewModel.trimOpenChat(chatId)
        }
    }

    // The end of a turn is one step: the working row stays until the reply's footer (tokens, actions) exists, then
    // the two cross-fade in place while the end of the chat stays pinned (no animated scroll afterwards)
    val lastIsAssistantWithText = lastMsg?.role == com.example.gemini.domain.model.MessageRole.ASSISTANT && lastMsg.content.isNotEmpty()
    val footerShown = feedItems.lastOrNull() is ChatFeedItem.AssistantFooter
    var tailFinishing by remember(convKey) { mutableStateOf(false) }
    var wasRunning by remember(convKey) { mutableStateOf(isRunningOrStreaming) }
    LaunchedEffect(convKey, isRunningOrStreaming) {
        val finished = wasRunning && !isRunningOrStreaming
        wasRunning = isRunningOrStreaming
        if (!finished) {
            tailFinishing = false
            return@LaunchedEffect
        }
        tailFinishing = true
        delay(1_000) // safety: never hold the end longer than this
        tailFinishing = false
    }
    LaunchedEffect(tailFinishing, footerShown, lastIsAssistantWithText) {
        if (tailFinishing && (footerShown || !lastIsAssistantWithText)) {
            // keep pinning for the frames in which the footer is laid out and fades in
            delay(300)
            tailFinishing = false
        }
    }
    val holdingTail = tailFinishing && lastIsAssistantWithText && !footerShown
    var tailCatchUp by remember(convKey) { mutableStateOf(false) }
    LaunchedEffect(convKey) {
        snapshotFlow { ChatTails.handOvers.intValue }.drop(1).collectLatest {
            tailCatchUp = true
            delay(2_000)
            tailCatchUp = false
        }
    }

    FollowTail(
        listState = listState,
        rows = feedItems,
        working = isRunningOrStreaming || tailFinishing || tailCatchUp,
        shouldAutoScroll = { shouldAutoScroll },
        isUserDragging = { isUserDragging }
    )

    // One unified loading indicator: suppress the bottom Thinking... row when a live streaming Thought row
    // or non-dev image-generation skeleton is already rendering in the feed.
    val waitingForUser = (isClaudeChat && claudePending.isNotEmpty()) || (isOpenCodeChat && openCodePending.isNotEmpty()) || (isCodexChat && codexPending.isNotEmpty()) ||
        (isDshChat && dshPending.isNotEmpty()) ||
        (isZcodeChat && zcodePending.isNotEmpty()) ||
        lastToolCalls.any { it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE" }
    val hasActiveStreamingThought = feedItems.any { item ->
        item is ChatFeedItem.AssistantBlock &&
            item.block is MarkdownBlock.AgentThought &&
            item.block.isStreaming
    }
    val hasActiveImageSkeleton = !isDevModeEnabled && hasActiveImageGen
    val showWorkingRow = (isRunningOrStreaming || holdingTail) &&
        !waitingForUser &&
        !footerShown &&
        !hasActiveStreamingThought &&
        !hasActiveImageSkeleton

    val currentModel = if (isClaudeChat) {
        claudeModelList.find { it.id == selectedModelId } ?: AiModel(
            id = selectedModelId.ifBlank { "default" },
            displayName = when {
                claudeModelsRefreshing -> "Loading models…"
                claudeModelsError != null -> "Models unavailable"
                else -> "Choose model"
            },
            family = com.example.gemini.domain.model.ModelFamily.CLAUDE
        )
    } else if (isOpenCodeChat) {
        enabledModels.find { it.id == selectedModelId } ?: AiModel(
            id = selectedModelId.ifBlank { "default" },
            displayName = when {
                isRefreshingModels -> "Loading models…"
                openCodeModelsError != null -> "No models"
                selectedModelId.isNotBlank() -> selectedModelId.substringAfter('/')
                else -> "Choose model"
            }
        )
    } else if (isCodexChat) {
        enabledModels.find { it.id == selectedModelId } ?: AiModel(
            id = selectedModelId.ifBlank { "default" },
            displayName = when {
                isRefreshingModels -> "Loading models…"
                codexModelsError != null -> "No models"
                selectedModelId.isNotBlank() -> selectedModelId
                else -> "Choose model"
            },
            family = com.example.gemini.domain.model.ModelFamily.OTHER
        )
    } else if (isDshChat) {
        enabledModels.find { it.id == selectedModelId } ?: AiModel(
            id = selectedModelId.ifBlank { "default" },
            displayName = if (selectedModelId.isNotBlank()) selectedModelId else "Choose model",
            family = com.example.gemini.domain.model.ModelFamily.OTHER
        )
    } else if (isZcodeChat) {
        enabledModels.find { it.id == selectedModelId } ?: AiModel(
            id = selectedModelId.ifBlank { "default" },
            displayName = if (selectedModelId.isNotBlank()) selectedModelId.substringAfter('/') else "Choose model",
            family = com.example.gemini.domain.model.ModelFamily.OTHER
        )
    } else if (isAiStudioChat) {
        val aiStudioModels = aiStudioState.models.ifEmpty { com.example.gemini.data.agent.aistudio.AiStudioPageScript.staticModels }
        val matched = aiStudioModels.firstOrNull {
            it.id.equals(selectedModelId, ignoreCase = true) || it.label.equals(selectedModelId, ignoreCase = true)
        } ?: aiStudioModels.firstOrNull { it.label.contains("default", ignoreCase = true) || it.id.contains("helium", ignoreCase = true) }
            ?: aiStudioModels.firstOrNull()
        AiModel(
            id = matched?.id ?: selectedModelId.ifBlank { com.example.gemini.data.agent.aistudio.AiStudioPreferences.DEFAULT_MODEL_ID },
            displayName = matched?.label ?: selectedModelId.ifBlank { "Gemini Helium (default)" },
            family = com.example.gemini.domain.model.ModelFamily.GEMINI
        )
    } else AiModel.findInList(enabledModels, selectedModelId, preferredModelName)
    val currentQuota = quotas.find { it.modelId == selectedModelId }

    val activeChatProject by TermuxDaemonManager.activeProject.collectAsState()
    var showProjectDropdown by remember { mutableStateOf(false) }
    var chatProjectFiles by remember { mutableStateOf<List<com.example.gemini.data.daemon.FileNode>>(emptyList()) }

    LaunchedEffect(Unit) {
        TermuxDaemonManager.loadProjects(conversations)
    }

    LaunchedEffect(Unit) {
        TermuxDaemonManager.serverReconnectedEvent.collect {
            TermuxDaemonManager.loadProjects(conversations)
        }
    }

    LaunchedEffect(activeChatProject) {
        if (activeChatProject != null) {
            scope.launch {
                val tree = IdeApiClient.getFileTree(activeChatProject?.path)
                chatProjectFiles = flattenFileNodes(tree)
            }
        }
    }

    val conversationBackStack = rememberSaveable(
        saver = androidx.compose.runtime.saveable.listSaver(
            save = { it.toList() },
            restore = { mutableStateListOf<String>().apply { addAll(it) } }
        )
    ) {
        mutableStateListOf<String>()
    }

    /** Opens a chat Jarvis points at (a task of its team) and keeps the way back to the Jarvis chat. */
    val openJarvisLinkedChat: (String) -> Unit = { targetId ->
        val currentId = currentConv?.id
        if (!currentId.isNullOrBlank() && !currentId.equals(targetId, ignoreCase = true)) {
            conversationBackStack.add(currentId)
        }
        viewModel.selectConversation(targetId)
    }
    val navigateBackConversation: () -> Unit = {
        while (conversationBackStack.isNotEmpty()) {
            val prevId = conversationBackStack.removeAt(conversationBackStack.lastIndex)
            // Jarvis chats are not in `conversations` (listed apart, under Jarvis) but are valid places to go back to
            if (conversations.isEmpty() || conversations.any { it.id.equals(prevId, ignoreCase = true) } ||
                jarvisConversations.any { it.id.equals(prevId, ignoreCase = true) } || prevId in jarvisManagers.keys) {
                viewModel.selectConversation(prevId)
                break
            }
        }
    }

    BackHandler(enabled = overlay.showArtifactsDrawer) {
        overlay.showArtifactsDrawer = false
    }

    BackHandler(enabled = conversationBackStack.isNotEmpty() && !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open && !overlay.showArtifactsDrawer) {
        navigateBackConversation()
    }

    val currentUriHandler = androidx.compose.ui.platform.LocalUriHandler.current

    // tapped paths that are not Markdown: text opens in the IDE, anything else (video, PDF, archive…) asks which app
    val fileLinkOpener = com.example.gemini.ui.files.rememberFileLinkOpener(
        onOpenedInIde = onNavigateToIde,
        onPreviewMarkdown = { mdPath ->
            scope.launch {
                val content = try {
                    val f = File(mdPath)
                    if (f.exists()) f.readText() else (IdeApiClient.readFile(mdPath) ?: "")
                } catch (e: Exception) {
                    IdeApiClient.readFile(mdPath) ?: ""
                }
                overlay.activeMarkdownDoc = mdPath to content
            }
        },
        onShowFolder = onNavigateToFiles?.let { showFiles ->
            { folder: String ->
                com.example.gemini.data.files.ExplorerNav.open("screen", folder)
                showFiles()
            }
        }
    )

    val latestConversations by rememberUpdatedState(conversations)
    val latestWorkspaceUri by rememberUpdatedState(currentConv?.workspaceUri)
    val fileLinkHandler = remember(scope, currentConv?.id) {
        FileLinkHandler(
            onOpenFile = { rawUrl ->
                try {
                    val decoded = try { java.net.URLDecoder.decode(rawUrl, "UTF-8") } catch (_: Exception) { rawUrl }
                    val rawPath = decoded.removePrefix("file://").substringBefore("#").trim()
                    val cleanPath = if (!rawPath.startsWith("/") && !rawPath.startsWith("~")) {
                        val projectRoot = latestWorkspaceUri?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }
                            ?: com.example.gemini.data.daemon.TermuxDaemonManager.activeProject.value?.path?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }
                        val rel = rawPath.removePrefix("./")
                        val candidate = projectRoot?.let { "$it/$rel" }
                        if (candidate != null && File(candidate).exists()) candidate else (candidate ?: rel)
                    } else rawPath
                    val isMd = cleanPath.endsWith(".md", ignoreCase = true) || cleanPath.endsWith(".markdown", ignoreCase = true)
                    if (isMd) {
                        scope.launch {
                            val content = try {
                                val f = File(cleanPath)
                                if (f.exists()) f.readText() else (IdeApiClient.readFile(cleanPath) ?: "")
                            } catch (e: Exception) {
                                IdeApiClient.readFile(cleanPath) ?: ""
                            }
                            overlay.activeMarkdownDoc = cleanPath to content
                        }
                    } else {
                        fileLinkOpener.open(cleanPath)
                    }
                } catch (e: Exception) {
                    Log.e("ChatScreen", "Error opening file link $rawUrl", e)
                }
            },
            onShowDetails = { rawUrl ->
                val decoded = try { java.net.URLDecoder.decode(rawUrl, "UTF-8") } catch (_: Exception) { rawUrl }
                val cleanPath = resolveChatFileLink(decoded.removePrefix("file://").substringBefore("#"), latestWorkspaceUri)
                overlay.activeFileDetailsPath = cleanPath
            },
            onOpenConversation = { convId ->
                val cleanId = convId.trim()
                val target = latestConversations.find { it.id.equals(cleanId, ignoreCase = true) }
                if (target != null) {
                    val currentId = currentConv?.id
                    if (!currentId.isNullOrBlank() && !currentId.equals(target.id, ignoreCase = true)) {
                        conversationBackStack.add(currentId)
                        com.example.gemini.ui.components.ChatViewStash.save(currentId, expandedStepGroups)
                    }
                    viewModel.selectConversation(target.id)
                    if (drawerState.isOpen) {
                        scope.launch { drawerState.close() }
                    }
                } else {
                    android.widget.Toast.makeText(context, "This conversation doesn't exist", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    LaunchedEffect(fileLinkHandler) {
        com.example.gemini.ui.components.ActiveFileLinkHandlerHolder.current = fileLinkHandler
    }

    val safeUriHandler = remember(currentUriHandler, fileLinkHandler) {
        object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) {
                if (uri.startsWith("file://", ignoreCase = true) || uri.startsWith("/")) {
                    fileLinkHandler.onOpenFile(uri)
                } else if (uri.startsWith("conversation://", ignoreCase = true)) {
                    val convId = uri.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
                    fileLinkHandler.onOpenConversation(convId)
                } else {
                    try {
                        currentUriHandler.openUri(uri)
                    } catch (e: Exception) {
                        Log.e("ChatScreen", "Failed to open external URI: $uri", e)
                    }
                }
            }
        }
    }

    val overlayCtx = ChatOverlayContext(
        messages = messages,
        availableModels = availableModels,
        enabledModels = enabledModels,
        quotas = quotas,
        isRefreshingModels = isRefreshingModels,
        currentModel = currentModel,
        agyCompact = agyCompact,
        fileLinkOpener = fileLinkOpener,
        agyEntry = agyEntry,
        claudeEntry = claudeEntry,
        openCodeEntry = openCodeEntry,
        codexEntry = codexEntry,
        apiKeyEntry = apiKeyEntry,
        dshEntry = dshEntry,
        zcodeEntry = zcodeEntry,
        aiStudioEntry = aiStudioEntry,
        openCodeStatus = openCodeStatus,
        codexStatus = codexStatus,
        dshStatus = dshStatus,
        zcodeStatus = zcodeStatus,
        isAgyChat = isAgyChat,
        isClaudeChat = isClaudeChat,
        isCodexChat = isCodexChat,
        isOpenCodeChat = isOpenCodeChat,
        isApiKeyChat = isApiKeyChat,
        isZcodeChat = isZcodeChat,
        isAiStudioChat = isAiStudioChat,
        isReadOnlyChat = isReadOnlyChat,
        isActivelyRunning = isActivelyRunning,
        isDevModeEnabled = isDevModeEnabled,
        isBridgeOnline = isBridgeOnline,
        isInFloatingWindow = isInFloatingWindow,
        onNavigateToIde = onNavigateToIde,
        onNavigateToTerminal = onNavigateToTerminal
    )

    CompositionLocalProvider(
        LocalFileLinkHandler provides fileLinkHandler,
        com.example.gemini.ui.components.LocalChatWorkspace provides currentConv?.workspaceUri?.takeIf { it.isNotBlank() }?.let { com.example.gemini.data.remote.HostFileUri.toPath(it) },
        androidx.compose.ui.platform.LocalUriHandler provides safeUriHandler,
        com.example.gemini.ui.components.LocalSnackbarHostState provides overlay.snackbarHostState
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            ModalNavigationDrawer(
                drawerState = drawerState,
                scrimColor = Color(0x181C1917),
        drawerContent = {
            ChatHistoryDrawer(
                conversations = conversations,
                jarvisEnabled = jarvisEnabled,
                jarvisConversations = jarvisConversations,
                onNewJarvisChat = { agent ->
                    conversationBackStack.clear()
                    val problem = com.example.gemini.data.jarvis.JarvisController.startTextChat(agent)
                    if (problem != null) android.widget.Toast.makeText(context, problem, android.widget.Toast.LENGTH_LONG).show()
                    else scope.launch { drawerState.close() }
                },
                enabledAgents = enabledAgents,
                currentConversationId = currentConv?.id,
                activeInstances = activeInstances,
                isLoading = isConversationsLoading,
                hasReceivedInitialSync = hasReceivedInitialSync,
                systemConnectionState = systemConnectionState,
                errorMessage = conversationError,
                isStreaming = isActivelyRunning,
                groupByWorkspace = groupChatsByWorkspace,
                showArchived = showArchivedChats,
                onToggleShowArchived = { viewModel.setShowArchivedChats(it) },
                onOpenTeams = if (!isInFloatingWindow) {
                    {
                        scope.launch { drawerState.close() }
                        com.example.gemini.ui.teams.TeamsNav.open()
                    }
                } else null,
                onOpenRun = if (!isInFloatingWindow) {
                    {
                        scope.launch { drawerState.close() }
                        com.example.gemini.data.run.RunPanel.show()
                    }
                } else null,
                onToggleGroupByWorkspace = { viewModel.setGroupChatsByWorkspace(it) },
                onRetry = { viewModel.retryConnections() },
                isOpen = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open,
                onSelectConversation = { id ->
                    Log.d("CHAT_OPEN_DEBUG", "🎯 [ChatScreen] User selected conversation: id=$id")
                    keyboardController?.hide()
                    com.example.gemini.ui.browser.mcp.BrowserAgentIndicator.clearAll()
                    com.example.gemini.data.live.ChatContextBridge.isNewChatDraft = false
                    com.example.gemini.data.live.ChatContextBridge.explicitlySelectedChatId = null
                    focusManager.clearFocus(force = true)
                    conversationBackStack.clear()
                    auraHomeVoice = false
                    viewModel.selectConversation(id)
                    scope.launch { drawerState.close() }
                },
                onNewChat = {
                    com.example.gemini.ui.browser.mcp.BrowserAgentIndicator.clearAll()
                    com.example.gemini.data.live.ChatContextBridge.isNewChatDraft = true
                    com.example.gemini.data.live.ChatContextBridge.explicitlySelectedChatId = null
                    keyboardController?.hide()
                    focusManager.clearFocus(force = true)
                    conversationBackStack.clear()
                    auraHomeVoice = false
                    viewModel.startNewChat()
                    scope.launch { drawerState.close() }
                },
                onDeleteConversation = { id ->
                    conversationBackStack.removeAll { it.equals(id, ignoreCase = true) }
                    viewModel.deleteConversation(id)
                },
                onForkConversation = { id ->
                    conversationBackStack.clear()
                    viewModel.forkConversation(id)
                    scope.launch { drawerState.close() }
                },
                onTerminateInstance = { id ->
                    viewModel.terminateInstance(id)
                },
                onSearchQueryChange = { query ->
                    viewModel.searchConversations(query)
                },
                authInfo = agyAuthInfo,
                isAuthBusy = isAuthBusy,
                onLogin = {
                    viewModel.loginToAgyHub(force = true)
                },
                onLogout = {
                    viewModel.logoutFromAgyHub()
                },
                onCheckAuth = {
                    viewModel.checkAgyAuthStatus(userInitiated = true)
                },
                onCancelLogin = {
                    viewModel.cancelAgyLogin()
                },
                onOpenSettings = {
                    overlay.showSettingsDialog = true
                    scope.launch { drawerState.close() }
                },
                onOpenImages = {
                    scope.launch { drawerState.close() }
                    overlay.showImagesGalleryScreen = true
                },
                onOpenCustomize = {
                    scope.launch { drawerState.close() }
                    overlay.showCustomizeScreen = true
                },
                onOpenProjects = {
                    scope.launch { drawerState.close() }
                    overlay.showProjectPickerDialog = true
                },
                onOpenTasks = {
                    scope.launch { drawerState.close() }
                    overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.JARVIS_TASKS
                    overlay.showSettingsDialog = true
                },
                onOpenPlugins = {
                    scope.launch { drawerState.close() }
                    overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.MCP
                    overlay.showSettingsDialog = true
                },
                onOpenVoiceSettings = {
                    scope.launch { drawerState.close() }
                    overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.JARVIS
                    overlay.showSettingsDialog = true
                },
                onOpenThemes = null,
                agyEnabled =com.example.gemini.domain.model.AgentKind.AGY in enabledAgents,
                onOpenAccounts = { overlay.showAccountsDialog = true },
                accountsButton = {
                    com.example.gemini.ui.agents.AccountsButton(
                        agy = agyEntry,
                        claude = claudeEntry,
                        agyAuth = agyAuthInfo,
                        claudeStatus = claudeStatus,
                        onClick = { overlay.showAccountsDialog = true },
                        openCode = openCodeEntry,
                        codex = codexEntry,
                        codexEmail = codexAccount?.email,
                        dsh = dshEntry,
                        zcode = zcodeEntry,
                        directApi = apiKeyEntry,
                        aiStudio = aiStudioEntry
                    )
                },
                claudeActions = remember(viewModel) {
                    com.example.gemini.ui.drawer.ClaudeDrawerActions(
                        loadMessages = { id ->
                            if (viewModel.openCodeBackend.conversations.value.any { it.id == id }) viewModel.loadOpenCodeMessages(id)
                            else if (viewModel.codexBackend.conversations.value.any { it.id == id }) viewModel.loadCodexMessages(id)
                            else if (viewModel.dshBackend.conversations.value.any { it.id == id }) viewModel.loadDshMessages(id)
                            else if (viewModel.zcodeBackend.conversations.value.any { it.id == id }) viewModel.loadZcodeMessages(id)
                            else if (viewModel.directApiBackend.conversations.value.any { it.id == id }) viewModel.loadDirectApiMessages(id)
                            else if (viewModel.aiStudioBackend.conversations.value.any { it.id == id }) viewModel.loadAiStudioMessages(id)
                            else viewModel.loadClaudeMessages(id)
                        },
                        rename = { id, title -> viewModel.renameConversation(id, title) },
                        archive = { id, archived -> viewModel.setConversationArchived(id, archived) },
                        restart = { id, onDone -> viewModel.claudeBackend.restartChat(id, onDone) }
                    )
                }
            )
        }
    ) {
        com.example.gemini.ui.agents.BridgeVersionDialog()
        if (pendingLoginUrl != null) {
            val targetUrl = pendingLoginUrl!!
            val remoteSignIn = AuthPreferences.currentRemoteMode
            var pastedCallback by remember(targetUrl) { mutableStateOf("") }
            var callbackStatus by remember(targetUrl) { mutableStateOf<String?>(null) }
            var callbackBusy by remember(targetUrl) { mutableStateOf(false) }
            LaunchedEffect(targetUrl) {
                if (!remoteSignIn) {
                    com.example.gemini.data.live.ChatContextBridge.openUrlInExternalChrome(context, targetUrl)
                }
            }
            AlertDialog(
                onDismissRequest = { viewModel.clearPendingLoginUrl() },
                title = {
                    Text(
                        text = "Sign In with Chrome",
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                },
                text = {
                    Column {
                        Text(
                            text = "Antigravity requires Google authentication to access Gemini models.",
                            fontSize = 13.5.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        if (!remoteSignIn) {
                            Text(
                                text = "Do you want to open your browser to log in now?",
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        } else {
                            Text(
                                text = "1. Open the browser and sign in.\n" +
                                    "2. Your browser then shows an error page for localhost. That is expected: the sign-in " +
                                    "finishes on the server, not on this phone.\n" +
                                    "3. Copy that page's address from the address bar and paste it below.",
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedTextField(
                                value = pastedCallback,
                                onValueChange = { pastedCallback = it; callbackStatus = null },
                                label = { Text("Address starting with http://localhost") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            callbackStatus?.let {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = it,
                                    fontSize = 12.sp,
                                    color = if (it.startsWith("✓")) com.example.gemini.theme.AppColors.success else Color.Red
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (remoteSignIn) {
                            Button(
                                onClick = {
                                    callbackBusy = true
                                    callbackStatus = "Sending to the server…"
                                    viewModel.forwardLoginCallback(pastedCallback) { result ->
                                        callbackBusy = false
                                        result.fold(
                                            {
                                                callbackStatus = "✓ Sent. Finishing sign-in…"
                                                viewModel.clearPendingLoginUrl()
                                            },
                                            { callbackStatus = "✗ ${it.message}" }
                                        )
                                    }
                                },
                                enabled = pastedCallback.isNotBlank() && !callbackBusy,
                                colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta)
                            ) {
                                Text("Finish", fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Button(
                            onClick = {
                                com.example.gemini.data.live.ChatContextBridge.openUrlInExternalChrome(context, targetUrl)
                                // a remote sign-in stays open for the paste step
                                if (!remoteSignIn) viewModel.clearPendingLoginUrl()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta)
                        ) {
                            Text("Open Chrome", fontWeight = FontWeight.SemiBold)
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.clearPendingLoginUrl() }) {
                        Text("Cancel")
                    }
                }
            )
        }
        agyLoginIssue?.let { issue ->
            val verifyUrl = issue.verificationUrl
            AlertDialog(
                onDismissRequest = { viewModel.clearAgyLoginIssue() },
                title = {
                    Text(
                        text = if (verifyUrl != null) "Account Verification Required" else "Can't Sign In to Antigravity",
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                },
                text = {
                    Text(
                        text = issue.message,
                        fontSize = 13.5.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                },
                confirmButton = {
                    if (verifyUrl != null) {
                        Button(
                            onClick = {
                                try {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(verifyUrl)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (e: Exception) {
                                    android.util.Log.e("ChatScreen", "Failed to open browser: ${e.message}")
                                }
                                viewModel.clearAgyLoginIssue()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta)
                        ) {
                            Text("Verify Account", fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        Button(
                            onClick = { viewModel.clearAgyLoginIssue() },
                            colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta)
                        ) {
                            Text("OK", fontWeight = FontWeight.SemiBold)
                        }
                    }
                },
                dismissButton = if (verifyUrl != null) {
                    {
                        TextButton(onClick = { viewModel.clearAgyLoginIssue() }) {
                            Text("Cancel")
                        }
                    }
                } else null
            )
        }
        MaterialTheme(
            colorScheme = if (isAuraHome) androidx.compose.material3.lightColorScheme(
                primary = Color(0xFF151B2A),
                onPrimary = Color.White,
                secondary = Color(0xFF3478D4),
                background = Color(0xFFF8F8FA),
                onBackground = Color(0xFF171717),
                surface = Color.White,
                onSurface = Color(0xFF171B28),
                outline = Color(0xFFE1E1E5)
            ) else MaterialTheme.colorScheme,
            typography = MaterialTheme.typography,
            shapes = MaterialTheme.shapes
        ) {
        Scaffold(
            snackbarHost = {},
            topBar = {
                if (!isAuraHome) {
                    // The chat's title on the left, the agents' status dot with the project on the right. A thin line shows
                    // under the bar only once messages scroll beneath it.
                    val scrolledUnder by remember(listState) { derivedStateOf { listState.canScrollBackward } }
                    val topBarLineAlpha by androidx.compose.animation.core.animateFloatAsState(
                        targetValue = if (scrolledUnder && messages.isNotEmpty()) 1f else 0f,
                        animationSpec = tween(180),
                        label = "top_bar_line"
                    )
                    val topBarLineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                    TopAppBar(
                    // shorter than Material's 64dp: one line of title and the small project pill need less
                    expandedHeight = 52.dp,
                    modifier = Modifier.drawWithContent {
                        drawContent()
                        if (topBarLineAlpha > 0f) {
                            drawLine(
                                color = topBarLineColor.copy(alpha = topBarLineColor.alpha * topBarLineAlpha),
                                start = androidx.compose.ui.geometry.Offset(0f, size.height - 0.5f),
                                end = androidx.compose.ui.geometry.Offset(size.width, size.height - 0.5f),
                                strokeWidth = 1f
                            )
                        }
                    },
                    title = {
                        if (isAuraHome) {
                            Box(Modifier.fillMaxWidth().height(52.dp), contentAlignment = Alignment.Center) {
                                com.example.gemini.ui.components.AuraModeToggle(
                                    currentMode = if (auraHomeVoice) "voice" else "chat",
                                    onModeSelected = { mode ->
                                        if (mode == "voice") {
                                            keyboardController?.hide()
                                            focusManager.clearFocus(force = true)
                                        } else {
                                            val bridge = com.example.gemini.data.live.ChatContextBridge
                                            if (!bridge.isNewChatDraft && bridge.explicitlySelectedChatId == null && currentConv?.title != "New Chat") {
                                                val activeId = bridge.activeVoiceConvId
                                                if (activeId != null && currentConv?.id != activeId) {
                                                    viewModel.selectConversation(activeId)
                                                }
                                            }
                                        }
                                        auraHomeVoice = (mode == "voice")
                                    }
                                )
                            }
                        } else {
                        val displayedChatTitle = remember(currentConv?.title, conversations, currentConv?.id) {
                            val fromList = conversations.firstOrNull { it.id == currentConv?.id }
                            val listTitle = fromList?.title?.takeIf {
                                it.isNotBlank() && it != "New Chat" && it != "Conversation"
                            }
                            val activeTitle = currentConv?.title?.takeIf {
                                it.isNotBlank() && it != "New Chat" && it != "Conversation"
                            }
                            listTitle ?: activeTitle ?: currentConv?.title?.takeIf { it.isNotBlank() } ?: "New Chat"
                        }

                        val isChatStarted = messages.isNotEmpty()
                        val displayedProjectName = remember(currentConv?.workspaceUri, isChatStarted, currentConv?.cloudProjectId, cloudProjects) {
                            val convUri = currentConv?.workspaceUri
                            if (currentConv?.isCloud == true) {
                                // an Antigravity cloud chat: its cloud project
                                "☁ " + (com.example.gemini.data.agent.agy.AgyCloud.projectName(currentConv?.cloudProjectId) ?: "Cloud")
                            } else if (!convUri.isNullOrBlank()) {
                                val clean = convUri.removePrefix("file://").trimEnd('/')
                                File(clean).name.ifBlank { "Workspace" }
                            } else {
                                if (isChatStarted) "Outside" else "Select Project"
                            }
                        }
                        val showStatusDot = isLocalToolsInstalled || AuthPreferences.currentRemoteMode ||
                            com.example.gemini.data.local.LocalEnvironmentManager.isInstalled(context) ||
                            systemConnectionState.status != com.example.gemini.data.remote.SystemStatus.OFFLINE
                        var statusMenuOpen by remember { mutableStateOf(false) }

                        // title on the left; "◐ project" and the new-chat button on the right. Title and project shorten
                        // with "…" and keep a gap between them and from the screen edge, so nothing runs into anything.
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(end = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // the real title fades in when the chat gets one (instead of jumping from "New Chat")
                            Crossfade(
                                targetState = displayedChatTitle,
                                animationSpec = tween(250),
                                label = "chat_title",
                                modifier = Modifier.weight(1f)
                            ) { chatTitle ->
                                Text(
                                    text = chatTitle,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Box {
                                // before the chat starts a tap picks the project; after, it shows the agents' status
                                Row(
                                    modifier = Modifier
                                        .widthIn(max = 150.dp)
                                        .clip(RoundedCornerShape(50))
                                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                                        .clickable {
                                            if (!isChatStarted) overlay.showProjectPickerDialog = true
                                            else if (showStatusDot) statusMenuOpen = true
                                        }
                                        .padding(start = if (showStatusDot) 4.dp else 10.dp, end = if (isChatStarted) 10.dp else 4.dp, top = 3.dp, bottom = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (showStatusDot) {
                                        // upper half Antigravity, lower half Claude Code (one solid dot when they agree);
                                        // the dot itself always opens the agents' status, also before the chat starts
                                        // one slice per enabled agent (Antigravity, Claude Code, OpenCode)
                                        Box(
                                            modifier = Modifier
                                                .size(20.dp)
                                                .clip(CircleShape)
                                                .clickable { statusMenuOpen = true },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            com.example.gemini.ui.agents.AgentStatusDot(
                                                colors = agentEntries.map { it.color },
                                                size = if (agentEntries.size > 2) 10.dp else 8.dp,
                                                pulsing = agentEntries.any { it.pending }
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(2.dp))
                                    }
                                    if (isAnyGenerationOrTaskActive) {
                                        // the screen is kept on (work is running): a sun, tap it to see why
                                        Box(
                                            modifier = Modifier
                                                .size(20.dp)
                                                .clip(CircleShape)
                                                .clickable { screenAwakeInfoOpen = true },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.LightMode,
                                                contentDescription = "Screen stays on",
                                                tint = com.example.gemini.theme.AppColors.warning,
                                                modifier = Modifier.size(13.dp)
                                            )
                                            DropdownMenu(
                                                expanded = screenAwakeInfoOpen,
                                                onDismissRequest = { screenAwakeInfoOpen = false }
                                            ) {
                                                Column(
                                                    modifier = Modifier
                                                        .widthIn(min = 220.dp, max = 300.dp)
                                                        .padding(horizontal = 14.dp, vertical = 8.dp)
                                                ) {
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.LightMode,
                                                            contentDescription = null,
                                                            tint = com.example.gemini.theme.AppColors.warning,
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                        Spacer(modifier = Modifier.width(6.dp))
                                                        Text(
                                                            text = "Screen stays on",
                                                            fontSize = 14.sp,
                                                            fontWeight = FontWeight.SemiBold,
                                                            color = MaterialTheme.colorScheme.onSurface
                                                        )
                                                    }
                                                    Spacer(modifier = Modifier.height(6.dp))
                                                    Text(
                                                        text = "The screen won't turn off by itself while:",
                                                        fontSize = 12.5.sp,
                                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                                    )
                                                    screenAwakeReasons.forEach { reason ->
                                                        Text(
                                                            text = "• $reason",
                                                            fontSize = 12.5.sp,
                                                            color = MaterialTheme.colorScheme.onSurface,
                                                            modifier = Modifier.padding(top = 4.dp)
                                                        )
                                                    }
                                                    Spacer(modifier = Modifier.height(6.dp))
                                                    Text(
                                                        text = "It turns off normally again once this is done.",
                                                        fontSize = 12.sp,
                                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                                                    )
                                                }
                                            }
                                        }
                                        Spacer(modifier = Modifier.width(2.dp))
                                    }
                                    Text(
                                        text = displayedProjectName,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isChatStarted) 0.65f else 0.8f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (!isChatStarted) {
                                        Icon(
                                            imageVector = Icons.Default.ArrowDropDown,
                                            contentDescription = "Choose project",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                        )
                                    }
                                }
                                com.example.gemini.ui.agents.AgentStatusMenu(
                                    entries = agentEntries,
                                    expanded = statusMenuOpen,
                                    onDismiss = { statusMenuOpen = false },
                                    onOpenServerLogs = { overlay.showLocalServerOutputDialog = true },
                                    onRestartServer = { com.example.gemini.data.local.LocalServerManager.restartServer(context) }
                                )
                            }
                            // shortcut icons chosen in Settings > Appearance > Chat Header Icons (default: just New chat)
                            val headerShortcuts = chatHeaderItems.filter { id ->
                                when (id) {
                                    "newchat", "ide", "terminal", "browser" -> true
                                    "notes" -> onNavigateToNotes != null
                                    "files" -> onNavigateToFiles != null
                                    else -> false
                                }
                            }
                            if (headerShortcuts.isNotEmpty()) Spacer(modifier = Modifier.width(4.dp))
                            headerShortcuts.forEach { id ->
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .clickable {
                                            when (id) {
                                                "newchat" -> {
                                                    // same as the sidebar's New chat
                                                    conversationBackStack.clear()
                                                    viewModel.startNewChat()
                                                }
                                                "ide" -> onNavigateToIde()
                                                "browser" -> onNavigateToBrowser()
                                                "notes" -> onNavigateToNotes?.invoke()
                                                "files" -> onNavigateToFiles?.invoke()
                                                "terminal" -> {
                                                    // like the floating switcher: needs SSH, server mode or the local Linux tools
                                                    val ready = useSshTerminal || AuthPreferences.currentRemoteMode ||
                                                        (isLocalToolsInstalled && isLocalToolsEnabled)
                                                    when {
                                                        ready -> onNavigateToTerminal()
                                                        isLocalToolsInstalled -> {
                                                            viewModel.setLocalToolsEnabled(true)
                                                            onNavigateToTerminal()
                                                        }
                                                        else -> overlay.showLocalToolsInstallDialog = true
                                                    }
                                                }
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = when (id) {
                                            "ide" -> Icons.Outlined.Code
                                            "terminal" -> Icons.Outlined.Terminal
                                            "browser" -> Icons.Outlined.Language
                                            "notes" -> Icons.Outlined.EditNote
                                            "files" -> Icons.Outlined.FolderOpen
                                            else -> Icons.Outlined.AddComment
                                        },
                                        contentDescription = when (id) {
                                            "ide" -> "Open IDE"
                                            "terminal" -> "Open Terminal"
                                            "browser" -> "Open Browser"
                                            "notes" -> "Open Notes"
                                            "files" -> "Open Files"
                                            else -> "New chat"
                                        },
                                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }
                        }
                        }
                    },
                    navigationIcon = {
                        if (isAuraHome) {
                            IconButton(
                                onClick = {
                                    keyboardController?.hide()
                                    focusManager.clearFocus(force = true)
                                    scope.launch { drawerState.open() }
                                },
                                modifier = Modifier.size(48.dp)
                            ) {
                                com.example.gemini.ui.components.StaggeredMenuIcon(tint = MaterialTheme.colorScheme.onSurface)
                            }
                        } else if (conversationBackStack.isNotEmpty()) {
                            IconButton(onClick = navigateBackConversation) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Back",
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        } else {
                            IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                Icon(
                                    imageVector = Icons.Default.Menu,
                                    contentDescription = "Open Drawer",
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    },
                    actions = {
                        if (isAuraHome) {
                            IconButton(
                                onClick = {
                                    com.example.gemini.data.live.ChatContextBridge.isNewChatDraft = true
                                    keyboardController?.hide()
                                    focusManager.clearFocus(force = true)
                                    conversationBackStack.clear()
                                    viewModel.startNewChat()
                                    auraHomeVoice = false
                                },
                                modifier = Modifier.size(48.dp)
                            ) {
                                com.example.gemini.ui.components.NewChatIcon(tint = MaterialTheme.colorScheme.onSurface)
                            }
                        }
                        // Browser, Terminal and the IDE are in the floating switcher (always on)
                        if (isInFloatingWindow) {
                            IconButton(onClick = onMinimizeWindow) {
                                Icon(
                                    imageVector = Icons.Default.Remove,
                                    contentDescription = "Minimize to Bubble",
                                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                                )
                            }
                            IconButton(onClick = onOpenFullScreen) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                                    contentDescription = "Open Full Screen",
                                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                                )
                            }
                        }
                        if (isDevModeEnabled && !isAuraHome) {
                            IconButton(onClick = { overlay.showChatTelemetryDialog = true }) {
                                Icon(
                                    imageVector = Icons.Outlined.Analytics,
                                    contentDescription = "Chat Telemetry & Tokens",
                                    tint = ClaudeTerracotta
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background
                    )
                )
                }
            },
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = if (isAuraHome) WindowInsets(0, 0, 0, 0) else WindowInsets.statusBars
        ) { paddingValues ->
            val pendingQuestion = remember(messages, isClaudeChat, isOpenCodeChat, isCodexChat) {
                com.example.gemini.ui.agents.findPendingQuestion(
                    currentConv?.agent ?: com.example.gemini.domain.model.AgentKind.AGY,
                    messages
                )
            }
            val chatFeedContent = @Composable { contentModifier: Modifier ->
                Box(
                    modifier = contentModifier
                ) {
                    val sysStatus = systemConnectionState.status
                    val isServerInitializing = sysStatus == com.example.gemini.data.remote.SystemStatus.STARTING || sysStatus == com.example.gemini.data.remote.SystemStatus.ACQUIRING_CSRF || (sysStatus == com.example.gemini.data.remote.SystemStatus.OFFLINE && isInitialGracePeriod)
                    val isServerStopped = sysStatus == com.example.gemini.data.remote.SystemStatus.OFFLINE && !isInitialGracePeriod
                    // Jarvis' chats are not in `conversations` (they are hidden and listed apart, under Jarvis), but they are
                    // existing chats too: while one loads, show the loading skeleton like for any other chat
                    val visibleMessages = remember(messages) {
                        messages.filter { it.content.isNotBlank() && it.role != MessageRole.SYSTEM }
                    }
                    val isExistingConversation = currentConv != null && currentConv?.title != "New Chat" &&
                        (conversations.any { it.id == currentConv?.id } || jarvisConversations.any { it.id == currentConv?.id })
                    val isExistingChat = (visibleMessages.isEmpty() && isExistingConversation && isLoadingConversation) || feedNotReady
                    LaunchedEffect(currentConv?.id, isLoadingConversation, isExistingChat, visibleMessages.size, conversationError) {
                        Log.d("CHAT_OPEN_DEBUG", "🖥️ [ChatScreen Render] convId=${currentConv?.id}, title='${currentConv?.title}', isLoading=$isLoadingConversation, isExisting=$isExistingChat, msgCount=${messages.size}, visibleCount=${visibleMessages.size}, error=$conversationError, isServerStopped=$isServerStopped")
                    }

                    val isVoiceActive = isAuraHome && auraHomeVoice && isScreenVisible
                    val isVoicePaused = !isVoiceActive || drawerState.isOpen

                    if (isAuraHome) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    val isVisible = auraHomeVoice
                                    alpha = if (isVisible) 1f else 0f
                                    translationX = if (isVisible) 0f else 20000f
                                }
                                .hiddenWhileOffscreen(auraHomeVoice)
                        ) {
                            com.example.gemini.ui.home.AuraVoiceWelcome(
                                userName = voiceGreetingName,
                                isPaused = isVoicePaused,
                                onActionTap = onActionTapAuraJarvis,
                                onActionDoubleTap = onActionDoubleTapAuraJarvis,
                                modifier = Modifier
                                    .statusBarsPadding()
                                    .navigationBarsPadding()
                                    .padding(top = 64.dp, bottom = 114.dp)
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(
                                if (isAuraHome) {
                                    Modifier.graphicsLayer {
                                        val isVisible = !auraHomeVoice
                                        alpha = if (isVisible) 1f else 0f
                                        translationX = if (isVisible) 0f else -20000f
                                    }.hiddenWhileOffscreen(!auraHomeVoice)
                                } else Modifier
                            )
                    ) {
                        if (!isAuraHome && auraHomeVoice) {
                            com.example.gemini.ui.home.AuraVoiceWelcome(
                                userName = voiceGreetingName,
                                isPaused = isVoicePaused,
                                onActionTap = onActionTapAuraJarvis,
                                onActionDoubleTap = onActionDoubleTapAuraJarvis
                            )
                        } else if (isExistingChat) {
                            com.example.gemini.ui.components.ConversationLoadingSkeleton(appearAfterMs = 150)
                        } else if (!conversationError.isNullOrBlank() && visibleMessages.isEmpty() && (isExistingConversation || currentConv != null)) {
                            val isOfflineNotice = !isNetworkConnected || conversationError == "Connection lost" ||
                                com.example.gemini.domain.chat.NetworkErrorPolicy.isTransientNetworkError(message = conversationError.orEmpty(), currentlyOnline = isNetworkConnected)
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CloudOff,
                                    contentDescription = null,
                                    tint = if (isOfflineNotice) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(if (isOfflineNotice) 36.dp else 48.dp)
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = if (isOfflineNotice) "Connection lost" else "Unable to Load Chat",
                                    fontSize = if (isOfflineNotice) 15.sp else 18.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                if (!isOfflineNotice) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    SelectionContainer {
                                        Text(
                                            text = conversationError ?: "Failed to load conversation messages.",
                                            fontSize = 13.sp,
                                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.9f),
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(horizontal = 16.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Button(
                                        onClick = {
                                            val convId = currentConv?.id
                                            if (!convId.isNullOrBlank()) {
                                                viewModel.selectConversation(convId)
                                            } else {
                                                viewModel.retryConnections()
                                            }
                                        },
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Refresh,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Retry", fontSize = 13.5.sp)
                                    }
                                }
                            }
                        } else if (isAgyChat && isServerStopped && visibleMessages.isEmpty()) {
                            BoxWithConstraints(
                                modifier = Modifier.fillMaxSize()
                            ) {
                                val minHeight = maxHeight
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .verticalScroll(emptyScrollState)
                                        .heightIn(min = minHeight)
                                        .statusBarsPadding()
                                        .imePadding()
                                        .navigationBarsPadding()
                                        .padding(horizontal = 24.dp)
                                        .padding(top = 56.dp, bottom = 92.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    if (isFreshNewChat) {
                                        com.example.gemini.ui.components.AgentPicker(
                                            selected = currentConv?.agent ?: newChatAgent,
                                            onSelect = pickAgent,
                                            modifier = Modifier.padding(bottom = 20.dp),
                                            agents = enabledAgents,
                                            statusColors = agentEntries.associate { it.agent to it.color }
                                        )
                                    }
                                    com.example.gemini.ui.components.ServerStoppedPromptCard()
                                }
                            }
                        } else if (isAgyChat && isServerInitializing && visibleMessages.isEmpty()) {
                            if (isFreshNewChat && enabledAgents.size > 1) {
                                // a new chat keeps its agent picker while Antigravity starts (Claude can be picked and used
                                // meanwhile); before, the whole view was replaced and the picker vanished until the hub was up
                                BoxWithConstraints(
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    val minHeight = maxHeight
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .verticalScroll(emptyScrollState)
                                            .heightIn(min = minHeight)
                                            .padding(horizontal = 24.dp, vertical = 24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center
                                    ) {
                                        com.example.gemini.ui.components.AgentPicker(
                                            selected = currentConv?.agent ?: newChatAgent,
                                            onSelect = pickAgent,
                                            modifier = Modifier.padding(bottom = 20.dp),
                                            agents = enabledAgents,
                                            statusColors = agentEntries.associate { it.agent to it.color }
                                        )
                                        val activeWarmAgent = when (currentConv?.agent ?: newChatAgent) {
                                            com.example.gemini.domain.model.AgentKind.AGY -> "Expert"
                                            com.example.gemini.domain.model.AgentKind.CODEX -> "Intelligent"
                                            com.example.gemini.domain.model.AgentKind.OPENCODE -> "Aura Free"
                                            com.example.gemini.domain.model.AgentKind.DSH -> "DeepSeek"
                                            com.example.gemini.domain.model.AgentKind.ZCODE -> "ZCode"
                                            com.example.gemini.domain.model.AgentKind.API_KEY -> "API key"
                                            com.example.gemini.domain.model.AgentKind.CLAUDE -> "Claude"
                                            com.example.gemini.domain.model.AgentKind.AI_STUDIO -> "AI Studio"
                                        }
                                        com.example.gemini.ui.components.EngineWarmingUpView(agentName = activeWarmAgent)
                                    }
                                }
                            } else {
                                com.example.gemini.ui.components.EngineWarmingUpView(agentName = "Expert")
                            }
                        } else if (visibleMessages.isEmpty()) {
                            val needsAgentSetup = (isClaudeChat && claudeChatState != com.example.gemini.data.agent.claude.ClaudeStatus.READY) ||
                                (isOpenCodeChat && openCodeState != com.example.gemini.data.agent.opencode.OpenCodeState.READY) ||
                                (isCodexChat && codexState != com.example.gemini.data.agent.codex.CodexState.READY) ||
                                (isZcodeChat && zcodeState != com.example.gemini.data.agent.zcode.ZcodeState.READY) ||
                                (isApiKeyChat && directApiConfigured.isEmpty()) ||
                                (isAiStudioChat && aiStudioState.status != com.example.gemini.data.agent.aistudio.Status.READY)
                            if (isAuraHome && !needsAgentSetup) {
                                com.example.gemini.ui.home.AuraChatWelcome(
                                    onPromptSelected = { prompt ->
                                        inputState.setTextAndPlaceCursorAtEnd(prompt)
                                    },
                                    agentHeader = null
                                )
                            } else {
                                BoxWithConstraints(
                                    modifier = Modifier.fillMaxSize()
                                ) {
                            val minHeight = maxHeight
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(emptyScrollState)
                                    .heightIn(min = minHeight)
                                    .statusBarsPadding()
                                    .imePadding()
                                    .navigationBarsPadding()
                                    .padding(horizontal = 24.dp)
                                    .padding(top = 56.dp, bottom = 92.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                if (isFreshNewChat) {
                                    com.example.gemini.ui.components.AgentPicker(
                                        selected = currentConv?.agent ?: newChatAgent,
                                        onSelect = pickAgent,
                                        modifier = Modifier.padding(bottom = 12.dp),
                                        agents = enabledAgents,
                                        statusColors = agentEntries.associate { it.agent to it.color }
                                    )
                                    if (!isInFloatingWindow) {
                                        com.example.gemini.ui.teams.TeamMemberPickerRow(viewModel, Modifier.padding(bottom = 12.dp))
                                    }
                                }

                                if (!isNetworkConnected) {
                                    com.example.gemini.ui.components.NewChatOfflinePromptCard(
                                        modifier = Modifier.padding(bottom = 20.dp)
                                    )
                                }

                                if (isClaudeChat && claudeChatState != com.example.gemini.data.agent.claude.ClaudeStatus.READY) {
                                    com.example.gemini.ui.claude.ClaudeStatusPrompt(
                                        state = claudeChatState,
                                        error = claudeStatusError,
                                        onSignIn = { overlay.showClaudeLogin = true },
                                        onSetup = { overlay.openClaudeSetup() },
                                        onRestartServer = { com.example.gemini.data.local.LocalServerManager.restartServer(context) },
                                        onRetry = { viewModel.claudeAccount.refreshStatus() },
                                        onServerLogs = { overlay.showLocalServerOutputDialog = true },
                                        serverStarting = serverRestarting
                                    )
                                } else if (isOpenCodeChat && openCodeState != com.example.gemini.data.agent.opencode.OpenCodeState.READY) {
                                    com.example.gemini.ui.agents.AgentSetupPrompt(
                                        agent = com.example.gemini.domain.model.AgentKind.OPENCODE,
                                        title = when (openCodeState) {
                                            com.example.gemini.data.agent.opencode.OpenCodeState.CHECKING -> "Starting OpenCode…"
                                            com.example.gemini.data.agent.opencode.OpenCodeState.NOT_INSTALLED -> "OpenCode is not installed"
                                            else -> "OpenCode is unavailable"
                                        },
                                        message = if (openCodeState == com.example.gemini.data.agent.opencode.OpenCodeState.CHECKING)
                                            "Waiting for the server to come up. This takes a few seconds after the app opens."
                                        else openCodeEntry?.detail ?: openCodeState.label,
                                        statusColor = openCodeEntry?.color,
                                        actionLabel = openCodeEntry?.action?.label,
                                        onAction = { openCodeEntry?.action?.onClick?.invoke() },
                                        secondaryLabel = if (openCodeState == com.example.gemini.data.agent.opencode.OpenCodeState.CHECKING) null else "Server logs",
                                        onSecondary = { overlay.showLocalServerOutputDialog = true }
                                    )
                                } else if (isCodexChat && codexState != com.example.gemini.data.agent.codex.CodexState.READY) {
                                    com.example.gemini.ui.agents.AgentSetupPrompt(
                                        agent = com.example.gemini.domain.model.AgentKind.CODEX,
                                        title = when (codexState) {
                                            com.example.gemini.data.agent.codex.CodexState.CHECKING -> "Starting Codex…"
                                            com.example.gemini.data.agent.codex.CodexState.NOT_INSTALLED -> "Codex is not installed"
                                            com.example.gemini.data.agent.codex.CodexState.SIGNED_OUT -> "Sign in to Codex"
                                            else -> "Codex is unavailable"
                                        },
                                        message = if (codexState == com.example.gemini.data.agent.codex.CodexState.CHECKING)
                                            "Waiting for the server to come up. This takes a few seconds after the app opens."
                                        else codexEntry?.detail ?: codexState.label,
                                        statusColor = codexEntry?.color,
                                        actionLabel = codexEntry?.action?.label,
                                        onAction = { codexEntry?.action?.onClick?.invoke() },
                                        secondaryLabel = if (codexState == com.example.gemini.data.agent.codex.CodexState.CHECKING) null else "Server logs",
                                        onSecondary = { overlay.showLocalServerOutputDialog = true }
                                    )
                                } else if (isApiKeyChat && directApiConfigured.isEmpty()) {
                                    com.example.gemini.ui.agents.AgentSetupPrompt(
                                        agent = com.example.gemini.domain.model.AgentKind.API_KEY,
                                        title = "Add an API key",
                                        message = "Connect directly using your own OpenAI, SuperGrok (xAI), Anthropic, OpenRouter, Google Gemini, or custom API key.",
                                        statusColor = apiKeyEntry?.color,
                                        actionLabel = "Open API Key Settings",
                                        onAction = {
                                            overlay.openApiKeySettings = true
                                            overlay.showSettingsDialog = true
                                        }
                                    )
                                } else if (isZcodeChat && zcodeState != com.example.gemini.data.agent.zcode.ZcodeState.READY) {
                                    com.example.gemini.ui.agents.AgentSetupPrompt(
                                        agent = com.example.gemini.domain.model.AgentKind.ZCODE,
                                        title = when (zcodeState) {
                                            com.example.gemini.data.agent.zcode.ZcodeState.CHECKING -> "Starting ZCode…"
                                            com.example.gemini.data.agent.zcode.ZcodeState.NOT_INSTALLED -> "ZCode runtime needs setup"
                                            com.example.gemini.data.agent.zcode.ZcodeState.NODE_MISSING -> "Node.js 24+ required"
                                            com.example.gemini.data.agent.zcode.ZcodeState.SIGNED_OUT -> "Sign in to ZCode"
                                            else -> "ZCode is unavailable"
                                        },
                                        message = if (zcodeState == com.example.gemini.data.agent.zcode.ZcodeState.CHECKING)
                                            "Waiting for the local bridge to report ZCode status."
                                        else zcodeEntry?.detail ?: zcodeState.label,
                                        statusColor = zcodeEntry?.color,
                                        actionLabel = zcodeEntry?.action?.label ?: "Open ZCode Settings",
                                        onAction = {
                                            if (zcodeEntry?.action != null) zcodeEntry.action.onClick()
                                            else {
                                                overlay.zcodeSettingsPage = com.example.gemini.ui.zcode.ZcodeSettingsPage.ACCOUNT
                                                overlay.showSettingsDialog = true
                                            }
                                        },
                                        secondaryLabel = if (zcodeState == com.example.gemini.data.agent.zcode.ZcodeState.CHECKING) null else "Server logs",
                                        onSecondary = { overlay.showLocalServerOutputDialog = true }
                                    )
                                } else if (isAiStudioChat && aiStudioState.status != com.example.gemini.data.agent.aistudio.Status.READY) {
                                    com.example.gemini.ui.agents.AgentSetupPrompt(
                                        agent = com.example.gemini.domain.model.AgentKind.AI_STUDIO,
                                        title = when (aiStudioState.status) {
                                            com.example.gemini.data.agent.aistudio.Status.LOADING -> "Loading AI Studio…"
                                            com.example.gemini.data.agent.aistudio.Status.NEEDS_SIGNIN -> "Sign in to Google AI Studio"
                                            com.example.gemini.data.agent.aistudio.Status.ERROR -> "AI Studio page error"
                                            else -> "Connect AI Studio"
                                        },
                                        message = (aiStudioEntry?.detail ?: "Sign in once in the embedded browser. After sign-in, AI Studio runs silently in the background.") +
                                            "\n\nWebsite projects only: AI Studio Build is for websites and web apps. Android app projects (Kotlin/Gradle/APK) load very slowly or not at all — use Expert or Claude for Android apps.",
                                        statusColor = aiStudioEntry?.color,
                                        actionLabel = when (aiStudioState.status) {
                                            com.example.gemini.data.agent.aistudio.Status.NEEDS_SIGNIN -> "Sign in"
                                            com.example.gemini.data.agent.aistudio.Status.ERROR -> "Retry"
                                            com.example.gemini.data.agent.aistudio.Status.IDLE -> "Connect"
                                            else -> null
                                        },
                                        onAction = {
                                            when (aiStudioState.status) {
                                                com.example.gemini.data.agent.aistudio.Status.NEEDS_SIGNIN ->
                                                    com.example.gemini.ui.aistudio.openAiStudioSignIn(aiStudioPageUrl, aiStudioBackend)
                                                else -> aiStudioBackend.retryConnections()
                                            }
                                        },
                                        secondaryLabel = "AI Studio Settings",
                                        onSecondary = {
                                            overlay.openAiStudioSettings = true
                                            overlay.showSettingsDialog = true
                                        }
                                    )
                                } else if (com.example.gemini.ui.dsh.isDshChatOnScreen() && com.example.gemini.ui.dsh.dshStateOnScreen() != com.example.gemini.data.agent.dsh.DshState.READY) {
                                    com.example.gemini.ui.dsh.DshSetupPromptOnScreen(
                                        entry = agentEntries.firstOrNull { it.agent == com.example.gemini.domain.model.AgentKind.DSH },
                                        onServerLogs = { overlay.showLocalServerOutputDialog = true }
                                    )
                                } else when (if (isClaudeChat || isOpenCodeChat || isCodexChat || isApiKeyChat || isZcodeChat || isAiStudioChat || com.example.gemini.ui.dsh.isDshChatOnScreen()) null else systemConnectionState.status) {
                                    com.example.gemini.data.remote.SystemStatus.CHECKING_AUTH -> {
                                        com.example.gemini.ui.components.NewChatCheckingAuthPromptCard()
                                    }
                                    com.example.gemini.data.remote.SystemStatus.UNAUTHENTICATED -> {
                                        if (isNetworkConnected) {
                                            com.example.gemini.ui.components.NewChatSignInPromptCard(
                                                onSignInClick = { viewModel.loginToAgyHub(force = true) },
                                                onTryOpenCodeFree = { viewModel.activateOpenCodeFreeQuickStart() }
                                            )
                                        }
                                    }
                                    else -> if (isJarvisTextChat) {
                                        com.example.gemini.ui.jarvis.JarvisChatWelcome { example ->
                                            inputState.setTextAndPlaceCursorAtEnd(example)
                                        }
                                    } else if (isAiStudioChat) {
                                        Icon(
                                            imageVector = Icons.Outlined.Language,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(40.dp)
                                        )
                                        Spacer(modifier = Modifier.height(12.dp))
                                        Text(
                                            text = "Start a website project",
                                            fontSize = 20.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            textAlign = TextAlign.Center
                                        )
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = "Describe the website or web app you want to build and keep editing it with chat, or import an existing website repo from GitHub. AI Studio here is for website projects only — Android app projects (Kotlin/Gradle/APK) load very slowly or not at all, so use Expert or Claude for Android apps.",
                                            fontSize = 13.sp,
                                            lineHeight = 18.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(horizontal = 16.dp)
                                        )
                                        Spacer(modifier = Modifier.height(12.dp))
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            OutlinedButton(
                                                onClick = { aiStudioBackend.openInBrowser() },
                                                shape = RoundedCornerShape(10.dp),
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                                            ) {
                                                Text("Open AI Studio", fontSize = 12.sp)
                                            }
                                            OutlinedButton(
                                                onClick = { aiStudioBackend.openImportInBrowser() },
                                                shape = RoundedCornerShape(10.dp),
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                                            ) {
                                                Text("Import from GitHub", fontSize = 12.sp)
                                            }
                                        }
                                    } else if (com.example.gemini.domain.model.SessionClassification.isVoiceConversation(
                                            conv = currentConv,
                                            knownVoiceSessionIds = com.example.gemini.data.live.VoiceSessionStore.sessionIds(),
                                            activeVoiceConvId = com.example.gemini.data.live.ChatContextBridge.activeVoiceConvId
                                        )) {
                                        Icon(
                                            imageVector = Icons.Outlined.Mic,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(44.dp)
                                        )
                                        Spacer(modifier = Modifier.height(14.dp))
                                        Text(
                                            text = currentConv?.title ?: "Voice Session",
                                            fontSize = 20.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            textAlign = TextAlign.Center
                                        )
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            text = if (currentConv?.id == com.example.gemini.data.live.ChatContextBridge.activeVoiceConvId)
                                                "Voice session active — speak anytime, your conversation will appear here live."
                                            else
                                                "Voice session saved. Everything spoken in this session is preserved.",
                                            fontSize = 14.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                            textAlign = TextAlign.Center
                                        )
                                    } else {
                                        Text(
                                            text = "How can I help you today?",
                                            fontSize = 22.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            textAlign = TextAlign.Center
                                        )
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            text = "Ask a question, brainstorm ideas, or start coding",
                                            fontSize = 14.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                            }
                        }
                    }
                    } else {
                        val currentDensity = androidx.compose.ui.platform.LocalDensity.current
                        val appFontScale = com.example.gemini.theme.LocalAppFontScale.current
                        val customDensity = remember(currentDensity, chatFontScale, appFontScale) {
                            androidx.compose.ui.unit.Density(
                                density = currentDensity.density,
                                fontScale = currentDensity.fontScale / appFontScale * chatFontScale
                            )
                        }
                        val chatWebViewCache = remember(convKey) { com.example.gemini.ui.components.ChatWebViewCache(context) }
                        DisposableEffect(chatWebViewCache) { onDispose { chatWebViewCache.close() } }
                        val feedIndex = remember { FeedIndex() }
                        val feedIsDark = isAppInDarkTheme()
                        val feedLinkHandler = LocalFileLinkHandler.current
                        val feedSelection = rememberFeedSelectionState(
                            indexOf = { key -> feedIndex.indexOf(feedItems, key) },
                            keyAt = { i -> feedItems.getOrNull(i)?.key },
                            itemText = { key ->
                                feedItems.getOrNull(feedIndex.indexOf(feedItems, key))?.let { item ->
                                    feedItemPlainText(item) { md ->
                                        com.example.gemini.ui.components.MarkdownTextCache
                                            .getOrCompute(md, false, feedIsDark, customDensity, feedLinkHandler).annotatedString.text
                                    }
                                }
                            },
                            replyOf = { key -> feedReplyBounds(feedItems, feedIndex.indexOf(feedItems, key), key) }
                        )
                        SideEffect { feedSelection.validate() }
                        LaunchedEffect(currentConv?.id) { feedSelection.clear() }

                        val navBottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                        val imeBottomPadding = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
                        val dynamicComposerBottom = if (composerOverlayHeightPx > 0) {
                            with(currentDensity) { composerOverlayHeightPx.toDp() } + 12.dp
                        } else {
                            navBottomPadding + 132.dp
                        }

                        CompositionLocalProvider(
                            androidx.compose.ui.platform.LocalDensity provides customDensity,
                            com.example.gemini.ui.components.LocalQuestionPanelActive provides true,
                            com.example.gemini.ui.components.LocalChatWebViewCache provides chatWebViewCache
                        ) {
                                val chatBounce = com.example.gemini.ui.components.rememberBouncyLazyScroll(listState)
                                FeedSelectionLayer(
                                    state = feedSelection,
                                    listState = listState,
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier.fillMaxSize().then(chatBounce.modifier),
                                    userScrollEnabled = chatBounce.userScrollEnabled,
                                    overscrollEffect = chatBounce.overscrollEffect,
                                    verticalArrangement = Arrangement.spacedBy(0.dp),
                                    contentPadding = if (isAuraHome) {
                                        PaddingValues(
                                            top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 58.dp,
                                            bottom = maxOf(navBottomPadding + 132.dp, dynamicComposerBottom) + imeBottomPadding
                                        )
                                    } else {
                                        PaddingValues(top = 12.dp, bottom = 56.dp)
                                    }
                                ) {
                                    items(
                                        items = feedItems,
                                        key = { it.key },
                                        contentType = { it.contentType }
                                    ) { feedItem ->
                                        when (feedItem) {
                                        is ChatFeedItem.Summary -> {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                            ) {
                                                if (feedItem.message.isStreaming) {
                                                    LiveSummarizingCard(
                                                        modelName = summarizingModelName,
                                                        pendingQueuedMessage = pendingQueuedUserMessage
                                                    )
                                                } else {
                                                    // an Antigravity checkpoint is the hub's own summary: read only, with its caption
                                                    val agyCheckpoint = isAgyChat && feedItem.message.id.startsWith("checkpoint_")
                                                    val appOwned = isAgyChat && !agyCheckpoint
                                                    ActiveContextSummaryCard(
                                                        summaryText = feedItem.message.content,
                                                        onEditSummary = if (!appOwned) null else ({ viewModel.updateSummaryMessage(feedItem.message.id, it) }),
                                                        onDeleteSummary = if (!appOwned) null else ({ viewModel.deleteSummaryMessage(feedItem.message.id) }),
                                                        caption = if (agyCheckpoint) feedItem.message.rawContent else null,
                                                        markdown = !appOwned
                                                    )
                                                }
                                            }
                                        }
                                        is ChatFeedItem.OlderLoader -> FeedOlderLoaderRow(stopped = feedWindow.olderStopped)
                                        is ChatFeedItem.Divider -> Unit
                                        is ChatFeedItem.VoiceCall -> com.example.gemini.ui.voice.VoiceCallMarker(feedItem) {
                                            if (feedItem.live) com.example.gemini.data.voice.AgyVoiceCall.setMinimized(false)
                                            else openVoiceTranscript = feedItem.record
                                        }
                                        is ChatFeedItem.JarvisEvent -> com.example.gemini.ui.jarvis.JarvisEventCard(
                                            raw = feedItem.message.content,
                                            onOpenChat = openJarvisLinkedChat
                                        )
                                        is ChatFeedItem.StepGroup -> {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp)
                                            ) {
                                                StepGroupPill(
                                                    group = feedItem,
                                                    onToggle = {
                                                        val k = "steps_${feedItem.id}"
                                                        expandedStepGroups = if (k in expandedStepGroups) expandedStepGroups - k else expandedStepGroups + k
                                                    },
                                                    onToggleThought = {
                                                        val k = "thought_${feedItem.id}"
                                                        expandedStepGroups = if (k in expandedStepGroups) expandedStepGroups - k else expandedStepGroups + k
                                                    }
                                                )
                                            }
                                        }
                                        is ChatFeedItem.User -> {
                                            val willDeleteOutput = rowMessages.lastOrNull()?.id != feedItem.message.id
                                            CompositionLocalProvider(LocalFeedItem provides feedItem.key) {
                                                UserMessageBubble(
                                                    message = feedItem.message,
                                                    isLastUserMessage = true,
                                                    isDevModeEnabled = isDevModeEnabled,
                                                    canEdit = !isReadOnlyChat && !com.example.gemini.ui.dsh.dshChatOnScreenNow(),
                                                    onEdit = { targetMsg ->
                                                        if (willDeleteOutput) {
                                                            overlay.pendingMessageAction = PendingMessageAction(MessageActionType.EDIT, targetMsg)
                                                        } else {
                                                            viewModel.revertAndEditLastUserMessage(targetMsg) { restoredText ->
                                                                inputState.setTextAndPlaceCursorAtEnd(restoredText)
                                                            }
                                                        }
                                                    },
                                                    onViewRawPayload = { payloadJson ->
                                                        overlay.showRawPayloadDialog = payloadJson
                                                    },
                                                    checkpoint = messageCheckpoints[feedItem.message.id],
                                                    onRestoreCheckpoint = { msg ->
                                                        messageCheckpoints[msg.id]?.let { overlay.restoreSheetFor = msg to it }
                                                    }
                                                )
                                            }
                                        }
                                        is ChatFeedItem.AssistantThinking -> {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 2.dp)
                                            ) {
                                                ThinkingAccordion(
                                                    thoughtText = feedItem.thoughtText,
                                                    durationMs = feedItem.durationMs,
                                                    isStreaming = feedItem.isStreaming
                                                )
                                            }
                                        }
                                        is ChatFeedItem.AssistantBlock -> {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp)
                                            ) {
                                                val isTool = feedItem.block is MarkdownBlock.AgentTool
                                                val island = feedItem.block is MarkdownBlock.AgentTool
                                                CompositionLocalProvider(
                                                    com.example.gemini.ui.components.LocalWebViewSlot provides feedItem.key,
                                                    LocalFeedItem provides if (island || feedItem.block.isFeedText) feedItem.key else null,
                                                    LocalFeedIsland provides if (island) feedItem.key else null
                                                ) {
                                                    MarkdownBlockView(
                                                        block = feedItem.block,
                                                        onApproveTool = if (isTool) { { toolCall -> viewModel.approveAndExecuteTerminalTool(toolCall, feedItem.messageId) } } else null,
                                                        onRejectTool = if (isTool) { { toolCall -> if (toolCall.toolType == ToolType.ASK_CHOICE) viewModel.cancelUserChoices(toolCall, feedItem.messageId) else viewModel.rejectTerminalTool(toolCall, feedItem.messageId) } } else null,
                                                        onTerminateTool = if (isTool) { { toolCall -> viewModel.terminateRunningTerminalTool(toolCall, feedItem.messageId) } } else null,
                                                        onSubmitChoices = if (isTool) { { toolCall, responses, summaryPayload -> viewModel.submitUserChoices(toolCall, feedItem.messageId, responses, summaryPayload) } } else null,
                                                        onSkipChoices = if (isTool) { { toolCall, responses -> viewModel.skipUserChoices(toolCall, feedItem.messageId, responses) } } else null
                                                    )
                                                }
                                            }
                                        }
                                        // with the working animation on, the working row below replaces these dots
                                        is ChatFeedItem.AssistantTyping -> Unit
                                        is ChatFeedItem.AssistantFooter -> {
                                            AssistantMessageFooter(
                                                message = feedItem.message,
                                                showStats = showMessageStats,
                                                canRetry = !isReadOnlyChat,
                                                modifier = Modifier.animateItem(fadeInSpec = tween(220), placementSpec = null, fadeOutSpec = null),
                                                isDevModeEnabled = isDevModeEnabled,
                                                onRetry = { targetMsg ->
                                                    viewModel.retryMessage(targetMsg.id)
                                                    overlay.userSentMessageTrigger++
                                                },
                                                onViewRawPayload = { payloadJson ->
                                                    overlay.showRawPayloadDialog = payloadJson
                                                }
                                            )
                                        }
                                        is ChatFeedItem.StreamingMessage -> {
                                            CompositionLocalProvider(LocalFeedItem provides feedItem.key) {
                                                MessageBubble(
                                                    message = feedItem.message,
                                                    modelId = selectedModelId,
                                                    showStats = showMessageStats,
                                                    isDevModeEnabled = isDevModeEnabled,
                                                    onApproveTool = { toolCall, msgId ->
                                                        viewModel.approveAndExecuteTerminalTool(toolCall, msgId)
                                                    },
                                                    onRejectTool = { toolCall, msgId ->
                                                        if (toolCall.toolType == ToolType.ASK_CHOICE) {
                                                            viewModel.cancelUserChoices(toolCall, msgId)
                                                        } else {
                                                            viewModel.rejectTerminalTool(toolCall, msgId)
                                                        }
                                                    },
                                                    onTerminateTool = { toolCall, msgId ->
                                                        viewModel.terminateRunningTerminalTool(toolCall, msgId)
                                                    },
                                                    onSubmitChoices = { toolCall, msgId, responses, summaryPayload ->
                                                        viewModel.submitUserChoices(toolCall, msgId, responses, summaryPayload)
                                                    },
                                                    onSkipChoices = { toolCall, msgId, responses ->
                                                        viewModel.skipUserChoices(toolCall, msgId, responses)
                                                    },
                                                    summarizingModelName = summarizingModelName,
                                                    pendingQueuedUserMessage = pendingQueuedUserMessage,
                                                    onShowArtifacts = { overlay.showArtifactsDrawer = true },
                                                    artifactsCount = artifacts.size
                                                )
                                            }
                                        }
                                        }
                                    }

                                    if (showWorkingRow) {
                                        item(key = "working_spinner", contentType = "working_spinner") {
                                            com.example.gemini.ui.components.AgentWorkingSpinner(
                                                color = if (isClaudeChat) com.example.gemini.ui.components.ClaudeAccent else if (isOpenCodeChat) com.example.gemini.ui.components.OpenCodeAccent else if (isCodexChat) com.example.gemini.ui.components.CodexAccent else if (isZcodeChat) com.example.gemini.ui.components.ZcodeAccent else if (isAiStudioChat) com.example.gemini.ui.components.AiStudioAccent else if (com.example.gemini.ui.dsh.isDshChatOnScreen()) com.example.gemini.ui.components.DshAccent else com.example.gemini.ui.components.AgyAccent,
                                                compacting = (isClaudeChat && claudeCompacting) || (isAgyChat && agyCompacting),
                                                // leaves in the frame the reply's footer arrives, which fades in in its place
                                                modifier = Modifier.animateItem(fadeInSpec = tween(180), placementSpec = null, fadeOutSpec = null)
                                            )
                                        }
                                    }
                                }
                                }
                        }
                    }
                }

                // Floating "Scroll to latest message" button scoped strictly inside active Chat LazyColumn
                val showScrollToBottom by remember(
                    listState,
                    isScreenVisible,
                    auraHomeVoice,
                    visibleMessages.size,
                    feedItems.size,
                    isDrawerOpen,
                    overlay.showCustomizeScreen,
                    overlay.showImagesGalleryScreen,
                    pendingQuestion
                ) {
                    derivedStateOf {
                        isScreenVisible &&
                            !auraHomeVoice &&
                            visibleMessages.isNotEmpty() &&
                            feedItems.isNotEmpty() &&
                            listState.canScrollForward &&
                            !isAtBottom &&
                            !isDrawerOpen &&
                            !overlay.showCustomizeScreen &&
                            !overlay.showImagesGalleryScreen &&
                            pendingQuestion == null
                    }
                }

                val jumpCfg by com.example.gemini.data.preferences.JumpButtonSetting.config.collectAsState()
                var jumpBtnIdle by remember { mutableStateOf(false) }
                LaunchedEffect(showScrollToBottom, listState.isScrollInProgress, jumpCfg.idleDelayMs) {
                    jumpBtnIdle = false
                    if (showScrollToBottom && !listState.isScrollInProgress && jumpCfg.idleDelayMs > 0L) {
                        delay(jumpCfg.idleDelayMs)
                        jumpBtnIdle = true
                    }
                }
                val jumpAlpha by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (jumpBtnIdle) jumpCfg.idleOpacity else jumpCfg.defaultOpacity,
                    animationSpec = tween(220),
                    label = "jump_btn_alpha"
                )
                val jumpAlignment = when (jumpCfg.position) {
                    com.example.gemini.data.preferences.JumpButtonPosition.LEFT -> Alignment.BottomStart
                    com.example.gemini.data.preferences.JumpButtonPosition.CENTER -> Alignment.BottomCenter
                    com.example.gemini.data.preferences.JumpButtonPosition.RIGHT -> Alignment.BottomEnd
                }
                val jumpBottomBase = if (isAuraHome) {
                    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 80.dp
                } else {
                    0.dp
                }
                AnimatedVisibility(
                    visible = showScrollToBottom,
                    enter = fadeIn(animationSpec = tween(150)) + scaleIn(initialScale = 0.8f, animationSpec = tween(150)),
                    exit = fadeOut(animationSpec = tween(150)) + scaleOut(targetScale = 0.8f, animationSpec = tween(150)),
                    modifier = Modifier
                        .align(jumpAlignment)
                        .padding(
                            start = if (jumpCfg.position == com.example.gemini.data.preferences.JumpButtonPosition.LEFT) jumpCfg.sideOffsetDp.dp else 0.dp,
                            end = if (jumpCfg.position == com.example.gemini.data.preferences.JumpButtonPosition.RIGHT) jumpCfg.sideOffsetDp.dp else 0.dp,
                            bottom = jumpBottomBase + jumpCfg.bottomOffsetDp.dp
                        )
                        .graphicsLayer { alpha = jumpAlpha }
                ) {
                    val isDark = isAppInDarkTheme()
                    Surface(
                        onClick = {
                            scope.launch {
                                try {
                                    shouldAutoScroll = true
                                    if (feedItems.isNotEmpty()) {
                                        // Multi-pass jump so tall/unmeasured markdown & code items always settle at the true bottom
                                        repeat(4) { pass ->
                                            val info = listState.layoutInfo
                                            val targetIdx = maxOf(0, info.totalItemsCount - 1)
                                            if (pass == 0) {
                                                listState.scrollToItem(targetIdx)
                                            }
                                            androidx.compose.runtime.withFrameNanos { }
                                            val updatedInfo = listState.layoutInfo
                                            val lastIdx = maxOf(0, updatedInfo.totalItemsCount - 1)
                                            val lastVisible = updatedInfo.visibleItemsInfo.lastOrNull { it.index == lastIdx }
                                            if (lastVisible == null) {
                                                listState.scrollToItem(lastIdx)
                                                androidx.compose.runtime.withFrameNanos { }
                                            } else {
                                                val viewportBottom = updatedInfo.viewportEndOffset - updatedInfo.afterContentPadding
                                                val remaining = (lastVisible.offset + lastVisible.size - viewportBottom).toFloat()
                                                if (remaining > 1f) {
                                                    listState.scrollBy(remaining)
                                                } else {
                                                    return@launch
                                                }
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    Log.w("ChatScreen", "Scroll to bottom failed: ${e.message}")
                                }
                            }
                        },
                        shape = CircleShape,
                        color = if (isDark) Color(0xFF2A2A2C) else Color.White,
                        shadowElevation = 4.dp,
                        border = BorderStroke(1.dp, if (isDark) Color(0xFF3A3A3C) else Color(0xFFE5E7EB)),
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.fillMaxSize()
                        ) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = "Scroll to latest message",
                                tint = if (isDark) Color(0xFFD1D1D6) else Color(0xFF4A4A4E),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                // The user's prompts: the list and the previous / next arrows, opened by the Prompts chip in the agent's chip row
                PromptNavigator(
                    listState = listState,
                    rows = feedItems,
                    arrowsModifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(
                            bottom = if (isAuraHome) {
                                WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 92.dp
                            } else {
                                12.dp
                            }
                        )
                )
            }
        }

            val slashMentionOverlays = @Composable {
                Box(modifier = Modifier.fillMaxWidth()) {
                    // Floating Slash Commands & Skills Autocomplete Suggestions
                    val slash = slashTrigger
                    val slashIndex = slash?.index ?: -1
                    val isSlashActive = slash != null
                    val slashQuery = slash?.query ?: ""

                    // opening the "/" menu reads the agent's skills again (at most every 10 s), so ones added meanwhile show
                    var lastSlashRefresh by remember { mutableStateOf(0L) }
                    LaunchedEffect(isSlashActive) {
                        if (!isSlashActive) return@LaunchedEffect
                        val now = System.currentTimeMillis()
                        if (now - lastSlashRefresh < 10_000) return@LaunchedEffect
                        lastSlashRefresh = now
                        when {
                            isCodexChat -> codexBackend.refreshSkills()
                            isZcodeChat -> zcodeBackend.refreshSkills()
                            com.example.gemini.ui.dsh.dshChatOnScreenNow() -> viewModel.dshBackend.refreshSkills()
                            isAgyChat && !com.example.gemini.domain.model.SessionClassification.isVoiceConversation(
                                conv = currentConv,
                                knownVoiceSessionIds = com.example.gemini.data.live.VoiceSessionStore.sessionIds(),
                                activeVoiceConvId = com.example.gemini.data.live.ChatContextBridge.activeVoiceConvId
                            ) && systemConnectionState.isHubOnline -> com.example.gemini.data.remote.SlashCommandsCache.refresh(agyHubUrl)
                        }
                    }

                    // `/plu:` browses custom Aura AI plugins and their skills; custom commands join the normal list
                    val customCommands by remember(isSlashActive) {
                        derivedStateOf {
                            if (isSlashActive) com.example.gemini.data.remote.CustomSlashCommands.commands.toList() else emptyList()
                        }
                    }
                    val installedPlugins by remember(isSlashActive) {
                        derivedStateOf {
                            if (isSlashActive) com.example.gemini.ui.browser.BrowserExtensionManager.instance.extensions.toList() else emptyList()
                        }
                    }
                    val slashSuggestions = remember(slashQuery, effectiveSlashCommands, isSlashActive, customCommands, installedPlugins) {
                        if (!isSlashActive) emptyList()
                        else if (slashQuery.startsWith("plu:", ignoreCase = true)) com.example.gemini.data.remote.PromptExpansion.pluginSuggestions(slashQuery.substring(4))
                        else {
                            (com.example.gemini.data.remote.PromptExpansion.baseSlashItems() + effectiveSlashCommands).filter { item ->
                                slashQuery.isBlank() ||
                                    item.name.contains(slashQuery, ignoreCase = true) ||
                                    item.command.removePrefix("/").contains(slashQuery, ignoreCase = true) ||
                                    item.description.contains(slashQuery, ignoreCase = true)
                            }
                        }
                    }

                    // a Claude command that needs no argument runs on tap (when nothing else is typed and no turn runs);
                    // Antigravity's /compact too (its other commands list no arguments, yet most take a task)
                    val slashRunsOnTap = remember(
                        isClaudeChat,
                        isCodexChat,
                        isDshChat,
                        isAgyChat,
                        slash?.nothingBefore,
                        isActivelyRunning,
                        attachments.isEmpty()
                    ) {
                        { item: com.example.gemini.data.remote.SlashCommandItem ->
                            (isClaudeChat || ((isCodexChat || com.example.gemini.ui.dsh.dshChatOnScreenNow()) && item.type == "command") ||
                                (isAgyChat && item.type == "command" && item.name.equals(com.example.gemini.data.remote.SlashCommandsCache.COMPACT, ignoreCase = true))) &&
                                item.type != "app" &&
                                item.type != "plugin" &&
                                item.type != "custom" &&
                                item.argumentHint.isBlank() &&
                                (slash == null || slash.nothingBefore) &&
                                !isActivelyRunning &&
                                attachments.isEmpty()
                        }
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = slashSuggestions.isNotEmpty(),
                        enter = fadeIn() + expandVertically(expandFrom = Alignment.Bottom),
                        exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Bottom),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        SlashCommandOverlay(
                            items = slashSuggestions,
                            query = slashQuery,
                            runsOnTap = slashRunsOnTap,
                            onPick = { item ->
                                val before = inputState.text.substring(0, slashIndex)
                                val appCmd = if (isClaudeChat && item.type == "app") claudeBackend.appCommand(item.command) else null
                                val codexCmd = if (isCodexChat && item.type == "app") codexBackend.appCommand(item.command) else null
                                val agyContext = isAgyChat && item.type == "app" && item.name == com.example.gemini.data.remote.SlashCommandsCache.APP_CONTEXT
                                when {
                                    item.type == "app" && com.example.gemini.ui.dsh.dshChatOnScreenNow() -> {
                                        inputState.setTextAndPlaceCursorAtEnd(before)
                                        focusManager.clearFocus(force = true)
                                        keyboardController?.hide()
                                        com.example.gemini.ui.dsh.runDshAppCommand(item.command) { overlay.showModelSelector = true }
                                    }
                                    agyContext -> {
                                        inputState.setTextAndPlaceCursorAtEnd(before)
                                        focusManager.clearFocus(force = true)
                                        keyboardController?.hide()
                                        overlay.showAgyContext = true
                                    }
                                    codexCmd != null -> {
                                        inputState.setTextAndPlaceCursorAtEnd(before)
                                        focusManager.clearFocus(force = true)
                                        keyboardController?.hide()
                                        handleCodexCommand(codexCmd)
                                    }
                                    appCmd != null -> {
                                        inputState.setTextAndPlaceCursorAtEnd(before)
                                        focusManager.clearFocus(force = true)
                                        keyboardController?.hide()
                                        handleClaudeCommand(appCmd)
                                    }
                                    slashRunsOnTap(item) -> {
                                        // e.g. /compact: Claude Code runs a command sent as a message
                                        viewModel.sendMessage(item.command)
                                        overlay.userSentMessageTrigger++
                                        viewModel.clearDraft(activeConversationKey)
                                        inputState.clearText()
                                        focusManager.clearFocus(force = true)
                                        keyboardController?.hide()
                                    }
                                    else -> {
                                        // "/plu:" and "/plu:<plugin>:" keep the picker open for the next level
                                        val newText = if (item.command.endsWith(":")) "$before${item.command}" else "$before${item.command} "
                                        inputState.setTextAndPlaceCursorAtEnd(newText)
                                    }
                                }
                            }
                        )
                    }

                    // Floating File Autocomplete Suggestions when user types @
                    val mention = mentionTrigger
                    val atIndex = mention?.index ?: -1
                    val isAtMentioning = mention != null
                    val atQuery = mention?.query ?: ""

                    val roleSuggestions = remember(atQuery, isAtMentioning) {
                        if (!isAtMentioning) emptyList()
                        else com.example.gemini.data.remote.MultiAgentSwarmRoles.suggestions(atQuery)
                    }

                    val fileSuggestions = remember(atQuery, chatProjectFiles, isAtMentioning) {
                        if (!isAtMentioning || chatProjectFiles.isEmpty()) emptyList()
                        else {
                            chatProjectFiles.filter { file ->
                                !file.isDir && (atQuery.isBlank() || file.name.contains(atQuery, ignoreCase = true) || file.path.contains(atQuery, ignoreCase = true))
                            }
                        }
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = roleSuggestions.isNotEmpty() || fileSuggestions.isNotEmpty(),
                        enter = fadeIn() + expandVertically(expandFrom = Alignment.Bottom),
                        exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Bottom),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                            shadowElevation = 8.dp,
                            tonalElevation = 6.dp
                        ) {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 240.dp)
                                    .padding(vertical = 4.dp)
                            ) {
                                items(roleSuggestions, key = { role -> "role_${role.handle}" }) { role ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                val newText = inputState.text.substring(0, atIndex) + "@${role.handle} "
                                                inputState.setTextAndPlaceCursorAtEnd(newText)
                                            }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = if (role.handle == "swarm" || role.handle == "team") Icons.Outlined.Groups else Icons.Outlined.SmartToy,
                                            contentDescription = null,
                                            tint = com.example.gemini.ui.components.OpenCodeAccent,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "@${role.handle}",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = "${role.title} — ${role.subtitle}",
                                            fontSize = 11.sp,
                                            color = Color.Gray,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                items(fileSuggestions, key = { file -> file.path }) { file ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                val newText = inputState.text.substring(0, atIndex) + "@${file.path} "
                                                inputState.setTextAndPlaceCursorAtEnd(newText)
                                            }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Description,
                                            contentDescription = null,
                                            tint = ClaudeTerracotta,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = file.name,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = file.path,
                                            fontSize = 11.sp,
                                            color = Color.Gray,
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

            val chatBottomSection = @Composable {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // AI Studio inline error / guard feedback when chat already has messages
                    AnimatedVisibility(
                        visible = isAiStudioChat && !auraHomeVoice && !conversationError.isNullOrBlank() && messages.isNotEmpty(),
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        val aiStudioError = conversationError.orEmpty()
                        val needsAiStudioSignIn = aiStudioError.contains("sign in", ignoreCase = true)
                        val isAiStudioPolicyNote = aiStudioError.contains("website projects only", ignoreCase = true)
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 3.dp),
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.88f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.25f))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.ErrorOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = aiStudioError,
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                TextButton(
                                    onClick = {
                                        when {
                                            needsAiStudioSignIn ->
                                                com.example.gemini.ui.aistudio.openAiStudioSignIn(aiStudioPageUrl, aiStudioBackend)
                                            isAiStudioPolicyNote -> aiStudioBackend.dismissError()
                                            else -> aiStudioBackend.retryConnections()
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = when {
                                            needsAiStudioSignIn -> "Sign in"
                                            isAiStudioPolicyNote -> "Dismiss"
                                            else -> "Retry"
                                        },
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }

                    // Dynamic Bridge / Project / Model Initialization Banner
                    AnimatedVisibility(
                    visible = isAgyChat && !bridgeStatusMessage.isNullOrBlank(),
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 3.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
                        border = BorderStroke(1.dp, ClaudeTerracotta.copy(alpha = 0.35f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(13.dp),
                                strokeWidth = 2.dp,
                                color = ClaudeTerracotta
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = bridgeStatusMessage ?: "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }

                // Disconnection / Reconnecting Inline Banner (Compact, non-intrusive with Reconnect & Dismiss actions)
                val currentBridgeError = bridgeUiState as? AntigravityBridgeUiState.Error
                val isTransientBridgeError = currentBridgeError != null && (
                    !isNetworkConnected || com.example.gemini.domain.chat.NetworkErrorPolicy.isTransientNetworkError(
                        message = currentBridgeError.reason,
                        currentlyOnline = isNetworkConnected
                    )
                )
                val shouldShowBanner = isAgyChat && !auraHomeVoice && !isBridgeBannerDismissed &&
                    ((currentBridgeError != null && !(isTransientBridgeError && isNetworkConnected)) || isReconnecting)

                AnimatedVisibility(
                    visible = shouldShowBanner,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    val currentError = currentBridgeError
                    val mutedConnectionLost = !isReconnecting && isTransientBridgeError
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 3.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = if (isReconnecting || mutedConnectionLost) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.95f) else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.88f),
                        border = BorderStroke(1.dp, if (isReconnecting || mutedConnectionLost) MaterialTheme.colorScheme.outline.copy(alpha = 0.2f) else MaterialTheme.colorScheme.error.copy(alpha = 0.25f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f, fill = false)
                            ) {
                                if (isReconnecting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(12.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .background(if (mutedConnectionLost) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error, CircleShape)
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = when {
                                        isReconnecting -> "Connecting to Antigravity..."
                                        mutedConnectionLost -> "Connection lost"
                                        else -> currentError?.reason ?: "Antigravity Disconnected"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = if (isReconnecting || mutedConnectionLost) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onErrorContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (!isReconnecting && !mutedConnectionLost) {
                                    TextButton(
                                        onClick = {
                                            isBridgeBannerDismissed = false
                                            viewModel.retryConnections()
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Refresh,
                                            contentDescription = null,
                                            modifier = Modifier.size(13.dp),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = "Reconnect",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                                if (currentError?.canDismiss != false) {
                                    IconButton(
                                        onClick = { isBridgeBannerDismissed = true },
                                        modifier = Modifier.size(24.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "Dismiss",
                                            modifier = Modifier.size(14.dp),
                                            tint = if (isReconnecting) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f) else MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.7f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Agent prompts docked above the input (both agents): permission requests, then questions
                val dshOnScreen = com.example.gemini.ui.dsh.isDshChatOnScreen()
                val approvalItems = remember(pendingApprovals, claudePending, openCodePending, codexPending, dshPending, isClaudeChat, isOpenCodeChat, isCodexChat, dshOnScreen) {
                    if (dshOnScreen) {
                        com.example.gemini.ui.dsh.dshApprovalItems(dshPending, dshBackend, messages)
                    } else if (isCodexChat) {
                        com.example.gemini.ui.codex.codexApprovalItems(codexPending, codexBackend, messages)
                    } else if (isOpenCodeChat) {
                        com.example.gemini.ui.opencode.openCodeApprovalItems(openCodePending, openCodeBackend)
                    } else if (isClaudeChat) {
                        com.example.gemini.ui.claude.claudeApprovalItems(claudePending, claudeBackend)
                    } else {
                        com.example.gemini.ui.agents.agyApprovalItems(
                            pendingApprovals,
                            onApprove = { toolCall, msgId, scope -> viewModel.approveAndExecuteTerminalTool(toolCall, msgId, scope) },
                            onReject = { toolCall, msgId, reason -> viewModel.rejectTerminalTool(toolCall, msgId, reason) }
                        )
                    }
                }
                // keep the last requests on screen while the panel animates away
                val lastApprovalItems = remember { arrayOf(emptyList<com.example.gemini.ui.agents.ApprovalItem>()) }
                SideEffect { if (approvalItems.isNotEmpty()) lastApprovalItems[0] = approvalItems }
                AnimatedVisibility(
                    visible = approvalItems.isNotEmpty(),
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    com.example.gemini.ui.agents.AgentApprovalPanel(
                        items = approvalItems.ifEmpty { lastApprovalItems[0] },
                        onAllowAll = if (dshOnScreen) {
                            { dshPending.forEach { dshBackend.approve(it.key) } }
                        } else if (isCodexChat) {
                            { codexPending.forEach { codexBackend.approve(it.key) } }
                        } else if (isOpenCodeChat) {
                            { openCodePending.forEach { openCodeBackend.replyPermission(it.id, "once") } }
                        } else if (isClaudeChat) {
                            { claudePending.filter { it.toolName != "ExitPlanMode" }.forEach { claudeBackend.approveToolAlways(it.toolUseId, -1) } }
                        } else {
                            { viewModel.approveAllPendingTools(pendingApprovals) }
                        },
                        onDenyAll = if (dshOnScreen) {
                            { dshPending.forEach { dshBackend.deny(it.key) } }
                        } else if (isCodexChat) {
                            { codexPending.forEach { codexBackend.deny(it.key) } }
                        } else if (isOpenCodeChat) {
                            { openCodePending.forEach { openCodeBackend.replyPermission(it.id, "reject") } }
                        } else if (isClaudeChat) {
                            { claudePending.forEach { claudeBackend.rejectToolById(it.toolUseId, null) } }
                        } else {
                            { viewModel.rejectAllPendingTools(pendingApprovals) }
                        }
                    )
                }

                // Question panel is anchored cleanly at Alignment.BottomCenter of the screen container below.

                // Claude Code chat: status notice (the empty chat shows the full prompt instead) and chat controls
                if (isClaudeChat && !auraHomeVoice) {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = claudeStartup != null,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        com.example.gemini.ui.claude.ClaudeStartupNotice(claudeStartup ?: "")
                    }
                    if (messages.isNotEmpty() && !serverRestarting) {
                        com.example.gemini.ui.claude.ClaudeStatusBanner(
                            state = claudeChatState,
                            onSignIn = { overlay.showClaudeLogin = true },
                            onSetup = { overlay.openClaudeSetup() },
                            onRestartServer = { com.example.gemini.data.local.LocalServerManager.restartServer(context) },
                            onRetry = { viewModel.claudeAccount.refreshStatus() }
                        )
                    }
                    if (!isReadOnlyChat) com.example.gemini.ui.claude.ClaudeControlsStrip(
                        claudeBackend,
                        viewModel.claudePrefs,
                        subagents = chatSubagents,
                        onOpenSubagent = { id -> fileLinkHandler.onOpenConversation(id) }
                    )
                }
                if (isOpenCodeChat && !auraHomeVoice) {
                    com.example.gemini.ui.opencode.OpenCodeControlsStrip(
                        backend = openCodeBackend,
                        onSelectModel = { overlay.showModelSelector = true },
                        onOpenProviders = {
                            overlay.openCodeSettingsPage = com.example.gemini.ui.opencode.OpenCodeSettingsPage.PROVIDERS
                            overlay.showSettingsDialog = true
                        }
                    )
                }
                if (isCodexChat && !auraHomeVoice) {
                    com.example.gemini.ui.codex.CodexControlsStrip(
                        backend = codexBackend,
                        onSelectModel = { overlay.showModelSelector = true }
                    )
                }
                if (isApiKeyChat && !auraHomeVoice) {
                    com.example.gemini.ui.apikey.ApiKeyControlsStrip(
                        backend = directApiBackend,
                        onSelectModel = { overlay.showModelSelector = true },
                        onOpenSettings = {
                            overlay.openApiKeySettings = true
                            overlay.showSettingsDialog = true
                        }
                    )
                }
                if (isAiStudioChat && !auraHomeVoice) {
                    com.example.gemini.ui.aistudio.AiStudioControlsStrip(
                        backend = aiStudioBackend,
                        onSelectModel = { overlay.showModelSelector = true },
                        onOpenSettings = {
                            overlay.openAiStudioSettings = true
                            overlay.showSettingsDialog = true
                        }
                    )
                }
                if (isZcodeChat && !auraHomeVoice) {
                    com.example.gemini.ui.zcode.ZcodeApprovalPanel(backend = zcodeBackend)
                    if (messages.isNotEmpty() && !serverRestarting) {
                        com.example.gemini.ui.zcode.ZcodeStatusBanner(
                            backend = zcodeBackend,
                            onOpenSettings = { page ->
                                overlay.zcodeSettingsPage = page
                                overlay.showSettingsDialog = true
                            }
                        )
                    }
                    com.example.gemini.ui.zcode.ZcodeControlsStrip(
                        backend = zcodeBackend,
                        onSelectModel = { overlay.showModelSelector = true }
                    )
                }
                if (com.example.gemini.ui.dsh.isDshChatOnScreen() && !auraHomeVoice) {
                    com.example.gemini.ui.dsh.DshControlsStripOnScreen()
                }
                // Expert (Antigravity) chat: permission preset, thinking level, context window
                if (isAgyChat && !auraHomeVoice) {
                    AgyControlsStrip(
                        viewModel = viewModel,
                        isCloud = currentConv?.isCloud == true,
                        hubOnline = systemConnectionState.isHubOnline,
                        onOpenPermissionSettings = {
                            overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.COMMANDS
                            overlay.showSettingsDialog = true
                        },
                        onCompact = agyCompact
                    )
                }
                if (!isInFloatingWindow && !auraHomeVoice) {
                    com.example.gemini.ui.teams.TeamMemberStrip(vm = viewModel, chatId = currentConv?.id)
                    com.example.gemini.ui.teams.TeamChatMenuDialogs(viewModel)
                }

                // Floating robot badge intentionally hidden from ChatScreen to remove the duplicate orb
                // and eliminate the 46dp layout gap above the composer bar.



                // an Antigravity cloud chat: its project, web preview, run a command, the chat on the web
                if (isAgyChat && !auraHomeVoice && currentConv?.isCloud == true) {
                    com.example.gemini.ui.cloud.CloudChatStrip(
                        projectName = cloudProjects.firstOrNull { it.id == currentConv?.cloudProjectId }?.name,
                        onProject = { overlay.showCloudProjects = true },
                        onPreview = {
                            if (messages.isEmpty()) com.example.gemini.ui.components.AppToastHelper.showToast(
                                "Send the cloud agent a message first: its VM starts with the chat.", com.example.gemini.ui.components.ChatToastType.INFO
                            ) else overlay.showCloudPreview = true
                        },
                        onRunCommand = { overlay.showCloudRunCommand = true }
                    )
                }


                // a minimized Antigravity voice call
                com.example.gemini.ui.voice.AgyVoiceCallPill(
                    agentWorking = isActivelyRunning && currentConv?.id == voiceCall.conversationId
                )

                val chatInputBarComposable = @Composable {
                    if (isReadOnlyChat) {
                        com.example.gemini.ui.claude.ReadOnlySubagentNote(currentConv?.subagentTypeName)
                    } else ChatInputBar(
                        isOnline = if (com.example.gemini.ui.dsh.isDshChatOnScreen()) !com.example.gemini.ui.dsh.dshStateOnScreen().isBlocking
                            else if (isZcodeChat) !zcodeState.isBlocking
                            else if (isCodexChat) codexState != com.example.gemini.data.agent.codex.CodexState.OFFLINE && codexState != com.example.gemini.data.agent.codex.CodexState.NOT_INSTALLED && codexState != com.example.gemini.data.agent.codex.CodexState.DISABLED && codexState != com.example.gemini.data.agent.codex.CodexState.OUTDATED
                            else if (isOpenCodeChat) !openCodeState.isBlocking
                            else if (isClaudeChat) !claudeState.isBlocking
                            else if (isApiKeyChat) directApiConfigured.isNotEmpty()
                            else if (isAiStudioChat) aiStudioState.status != com.example.gemini.data.agent.aistudio.Status.ERROR
                            else systemConnectionState.canSend,
                        isAuth = if (com.example.gemini.ui.dsh.isDshChatOnScreen()) true else if (isZcodeChat) zcodeState != com.example.gemini.data.agent.zcode.ZcodeState.SIGNED_OUT else if (isCodexChat) codexState != com.example.gemini.data.agent.codex.CodexState.SIGNED_OUT else if (isAiStudioChat) aiStudioState.status != com.example.gemini.data.agent.aistudio.Status.NEEDS_SIGNIN else if (isOpenCodeChat || isApiKeyChat) true else if (isClaudeChat) claudeChatState != com.example.gemini.data.agent.claude.ClaudeStatus.SIGNED_OUT && claudeChatState != com.example.gemini.data.agent.claude.ClaudeStatus.SIGNING_IN else systemConnectionState.isAuth,
                        offlineMessage = if (com.example.gemini.ui.dsh.isDshChatOnScreen()) when (com.example.gemini.ui.dsh.dshStateOnScreen()) {
                            com.example.gemini.data.agent.dsh.DshState.NOT_INSTALLED -> "Open Aura IDE is not installed yet. See Settings → Open Aura IDE."
                            com.example.gemini.data.agent.dsh.DshState.DISABLED, com.example.gemini.data.agent.dsh.DshState.OUTDATED -> "Restart the server to use Open Aura IDE."
                            else -> "The server is offline. Start it to send messages."
                        } else if (isZcodeChat) when (zcodeState) {
                            com.example.gemini.data.agent.zcode.ZcodeState.NOT_INSTALLED, com.example.gemini.data.agent.zcode.ZcodeState.NODE_MISSING -> "ZCode needs runtime setup. See Settings → ZCode."
                            com.example.gemini.data.agent.zcode.ZcodeState.DISABLED, com.example.gemini.data.agent.zcode.ZcodeState.OUTDATED -> "Restart the server to use ZCode."
                            else -> "The server is offline. Start it to send messages."
                        } else if (isCodexChat) when (codexState) {
                            com.example.gemini.data.agent.codex.CodexState.NOT_INSTALLED -> "Intelligent CLI is not installed yet. See Settings → Intelligent."
                            com.example.gemini.data.agent.codex.CodexState.DISABLED, com.example.gemini.data.agent.codex.CodexState.OUTDATED -> "Restart the server to use Intelligent."
                            else -> "The server is offline. Start it to send messages."
                        } else if (isOpenCodeChat) when (openCodeState) {
                            com.example.gemini.data.agent.opencode.OpenCodeState.NOT_INSTALLED -> "Aura Free is not installed yet. See Settings → Aura Free."
                            com.example.gemini.data.agent.opencode.OpenCodeState.DISABLED, com.example.gemini.data.agent.opencode.OpenCodeState.OUTDATED -> "Restart the server to use Aura Free."
                            else -> "The server is offline. Start it to send messages."
                        } else if (isClaudeChat) when (claudeState) {
                            com.example.gemini.data.agent.claude.ClaudeStatus.NOT_INSTALLED -> "Claude Code is not installed. Set it up in Settings."
                            com.example.gemini.data.agent.claude.ClaudeStatus.BRIDGE_OUTDATED -> "Restart the local server to use Claude Code."
                            else -> "The local server is offline. Start it to send messages."
                        } else if (isApiKeyChat) "Add an API key in Keys & Endpoints to send messages."
                        else if (isAiStudioChat) (aiStudioState.error ?: "AI Studio page failed to load. Open AI Studio Settings to reload.")
                        else "Server is offline. Start the server to send messages.",
                        selectedModel = currentModel,
                        quota = currentQuota,
                        thinkingPreference = thinkingPref,
                        textFieldState = inputState,
                        onOpenModelSelector = {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            overlay.showModelSelector = true
                        },
                        onOpenThinkingSelector = {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            overlay.showThinkingSelector = true
                        },
                        isStreaming = isActivelyRunning || hasActiveImageGen,
                        isBackgroundActive = isBackgroundActive,
                        onSendMessage = { text ->
                            if (com.example.gemini.ui.dsh.runDshAppCommand(text) { overlay.showModelSelector = true }) {
                                viewModel.clearDraft(activeConversationKey)
                                inputState.clearText()
                                return@ChatInputBar
                            }
                            if (isZcodeChat && attachments.isEmpty() && text.trim().equals("/model", ignoreCase = true)) {
                                overlay.showModelSelector = true
                                viewModel.clearDraft(activeConversationKey)
                                inputState.clearText()
                                return@ChatInputBar
                            }
                            val appCmd = if (isClaudeChat && attachments.isEmpty()) claudeBackend.appCommand(text) else null
                            val codexCmd = if (isCodexChat && attachments.isEmpty()) codexBackend.appCommand(text) else null
                            if (codexCmd != null) {
                                handleCodexCommand(codexCmd)
                                viewModel.clearDraft(activeConversationKey)
                                inputState.clearText()
                                return@ChatInputBar
                            }
                            // Antigravity's /context is the app's dialog (the hub has no such command)
                            if (isAgyChat && attachments.isEmpty() && text.trim().equals("/${com.example.gemini.data.remote.SlashCommandsCache.APP_CONTEXT}", ignoreCase = true) &&
                                !com.example.gemini.data.remote.SlashCommandsCache.isHubCommand(com.example.gemini.data.remote.SlashCommandsCache.APP_CONTEXT)) {
                                overlay.showAgyContext = true
                                viewModel.clearDraft(activeConversationKey)
                                inputState.clearText()
                                return@ChatInputBar
                            }
                            val unreadable = if (isClaudeChat) attachments.filter { a ->
                                a.isAudio || a.mimeType?.startsWith("audio/") == true || a.mimeType?.startsWith("video/") == true
                            } else emptyList()
                            if (unreadable.isNotEmpty()) {
                                // Claude models cannot read audio or video: say so instead of sending a file it would reject
                                com.example.gemini.ui.components.AppToastHelper.showToast(
                                    "Claude can't read audio or video files. Remove them, or tap the mic to dictate instead.",
                                    com.example.gemini.ui.components.ChatToastType.ERROR
                                )
                                return@ChatInputBar
                            }
                            if (appCmd != null) {
                                handleClaudeCommand(appCmd)
                            } else {
                                com.example.gemini.data.live.ChatContextBridge.isNewChatDraft = false
                                viewModel.sendMessage(text)
                                overlay.userSentMessageTrigger++
                            }
                            viewModel.clearDraft(activeConversationKey)
                            inputState.clearText()
                        },
                        onStopStreaming = {
                            if (isAuraHome) {
                                viewModel.stopStreaming()
                            } else {
                                overlay.showStopConfirmDialog = true
                            }
                        },
                        attachments = attachments,
                        isUploadingAttachment = isUploadingAttachment,
                        attachmentProgress = attachmentProgress,
                        onRemoveAttachment = { viewModel.removeAttachment(it) },
                        onAddAttachment = { viewModel.addAttachment(it) },
                        onAttachClick = { overlay.showAttachmentSelector = true },
                        onTranscribeAudioFile = { file, onDone, onError ->
                            viewModel.transcribeAudioFile(file, onDone, onError)
                        },
                        isTranscribingAudio = isTranscribingAudio,
                        speechManager = if (isClaudeChat) viewModel.claudeVoice else if (isCodexChat || isOpenCodeChat || isZcodeChat || com.example.gemini.ui.dsh.isDshChatOnScreen()) viewModel.codexVoice else viewModel.speechManager,
                        // Claude, Codex, ZCode and DeepSeek Harness take text: a voice note becomes text
                        voiceNotesAsText = isClaudeChat || isCodexChat || isZcodeChat || com.example.gemini.ui.dsh.isDshChatOnScreen(),
                        voiceEnabled = !isOpenCodeChat,
                        cascadeId = activeConversationKey,
                        focusRequester = chatInputFocusRequester,
                        queuedMessages = queuedMessages,
                        onSendQueuedNow = { viewModel.sendQueuedNow(it) },
                        onDeleteQueued = { viewModel.deleteQueued(it) },
                        onStartVoiceCall = null,
                        onStartVoiceMode = {
                            keyboardController?.hide()
                            focusManager.clearFocus(force = true)
                            auraHomeVoice = true
                        },
                        voiceCallActive = voiceCall.active,
                        auraHomeStyle = isAuraHome
                    )
                }

                val showQuestionSheet = pendingQuestion != null && !auraHomeVoice
                if (isAuraHome) {
                    if (auraHomeVoice) {
                        com.example.gemini.ui.home.AuraVoiceActions(
                            autoSend = auraAutoSend,
                            onActionTap = onActionTapAuraJarvis,
                            onActionDoubleTap = onActionDoubleTapAuraJarvis,
                            onScreen = {
                                val scm = com.example.gemini.data.vision.ScreenCaptureManager.getInstance()
                                if (scm.isSharing.value) {
                                    scm.stopCapture()
                                    com.example.gemini.data.live.AuraLiveVoiceService.demoteFromMediaProjection()
                                    Toast.makeText(context, "Screen sharing stopped", Toast.LENGTH_SHORT).show()
                                } else {
                                    val projectionManager = context.getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE) as? android.media.projection.MediaProjectionManager
                                    if (projectionManager != null) {
                                        screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
                                    } else {
                                        Toast.makeText(context, "Screen sharing not supported on this device", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            onToggleAuto = { com.example.gemini.data.jarvis.JarvisPreferences.autoSend.set(!auraAutoSend) }
                        )
                    } else if (!showQuestionSheet) {
                        chatInputBarComposable()
                    }
                } else if (!showQuestionSheet) {
                    chatInputBarComposable()
                }
            }
            }

            if (isAuraHome) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    // LAYER 1: Full-Screen Scrollable Chat Feed
                    chatFeedContent(Modifier.fillMaxSize())

                    // LAYER 2: Floating Top Header Overlay
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        MaterialTheme.colorScheme.background,
                                        MaterialTheme.colorScheme.background.copy(alpha = 0.95f),
                                        MaterialTheme.colorScheme.background.copy(alpha = 0.70f),
                                        Color.Transparent
                                    )
                                )
                            )
                            .statusBarsPadding()
                            .padding(bottom = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = {
                                    keyboardController?.hide()
                                    focusManager.clearFocus(force = true)
                                    scope.launch { drawerState.open() }
                                },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Menu,
                                    contentDescription = "Open Drawer",
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }

                            Spacer(modifier = Modifier.weight(1f))

                            com.example.gemini.ui.components.AuraModeToggle(
                                currentMode = if (auraHomeVoice) "voice" else "chat",
                                onModeSelected = { mode ->
                                    if (mode == "voice") {
                                        keyboardController?.hide()
                                        focusManager.clearFocus(force = true)
                                    } else {
                                        val bridge = com.example.gemini.data.live.ChatContextBridge
                                        if (!bridge.isNewChatDraft && bridge.explicitlySelectedChatId == null && currentConv?.title != "New Chat") {
                                    val activeId = bridge.activeVoiceConvId
                                    if (activeId != null && currentConv?.id != activeId) {
                                        viewModel.selectConversation(activeId)
                                    }
                                }
                            }
                            auraHomeVoice = (mode == "voice")
                        }
                    )

                    Spacer(modifier = Modifier.weight(1f))

                    IconButton(
                        onClick = {
                            com.example.gemini.data.live.ChatContextBridge.isNewChatDraft = true
                            keyboardController?.hide()
                            focusManager.clearFocus(force = true)
                            conversationBackStack.clear()
                            viewModel.startNewChat()
                            auraHomeVoice = false
                        },
                        modifier = Modifier.size(48.dp)
                    ) {
                        com.example.gemini.ui.components.NewChatIcon(tint = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }

                    // LAYER 3: Floating Bottom Input / Voice Control Overlay (+ `/` and `@` overlays above composer)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .then(
                                if (auraHomeVoice) Modifier else Modifier.windowInsetsPadding(WindowInsets.imeAnimationTarget)
                            )
                    ) {
                        if (!auraHomeVoice) {
                            slashMentionOverlays()
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .onSizeChanged { size ->
                                    if (!auraHomeVoice) composerOverlayHeightPx = size.height
                                }
                        ) {
                            // Soft, semi-transparent gradient extending all the way to the bottom edge behind navigation bar
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .matchParentSize()
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(
                                                Color.Transparent,
                                                MaterialTheme.colorScheme.background.copy(alpha = if (isAppDark) 0.35f else 0.40f),
                                                MaterialTheme.colorScheme.background.copy(alpha = if (isAppDark) 0.70f else 0.75f)
                                            )
                                        )
                                    )
                            )

                            // Floating bottom composer and buttons padded once above system navigation bar
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .navigationBarsPadding()
                                    .padding(bottom = if (auraHomeVoice) 0.dp else 6.dp)
                            ) {
                                chatBottomSection()
                            }
                        }
                    }

                    // LAYER 4: Bottom-Docked Question Sheet (keyboard-aware & scrollable, never floating mid-screen)
                    AnimatedVisibility(
                        visible = pendingQuestion != null && !auraHomeVoice,
                        enter = slideInVertically { it } + fadeIn(),
                        exit = slideOutVertically { it } + fadeOut(),
                        modifier = Modifier.align(Alignment.BottomCenter)
                    ) {
                        pendingQuestion?.let { q ->
                            com.example.gemini.ui.agents.AgentQuestionPanel(
                                question = q,
                                onSubmit = { responses, summary -> viewModel.submitUserChoices(q.toolCall, q.messageId, responses, summary) },
                                onSkip = { responses -> viewModel.skipUserChoices(q.toolCall, q.messageId, responses) },
                                onCancel = { viewModel.cancelUserChoices(q.toolCall, q.messageId) }
                            )
                        }
                    }
                }
            } else {
                Box(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues)
                            .navigationBarsPadding()
                            .windowInsetsPadding(WindowInsets.imeAnimationTarget)
                    ) {
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            chatFeedContent(Modifier.fillMaxSize())
                            if (!auraHomeVoice) {
                                Box(modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                                    slashMentionOverlays()
                                }
                            }
                        }
                        chatBottomSection()
                    }
                    AnimatedVisibility(
                        visible = pendingQuestion != null && !auraHomeVoice,
                        enter = slideInVertically { it } + fadeIn(),
                        exit = slideOutVertically { it } + fadeOut(),
                        modifier = Modifier.align(Alignment.BottomCenter)
                    ) {
                        pendingQuestion?.let { q ->
                            com.example.gemini.ui.agents.AgentQuestionPanel(
                                question = q,
                                onSubmit = { responses, summary -> viewModel.submitUserChoices(q.toolCall, q.messageId, responses, summary) },
                                onSkip = { responses -> viewModel.skipUserChoices(q.toolCall, q.messageId, responses) },
                                onCancel = { viewModel.cancelUserChoices(q.toolCall, q.messageId) }
                            )
                        }
                    }
                }
            }
        }
    }
    }

    ChatScreenOverlays(
        viewModel = viewModel,
        overlay = overlay,
        ctx = overlayCtx,
        drawerState = drawerState,
        inputState = inputState
    )
    } // End of Box
    } // End of CompositionLocalProvider
} // End of fun ChatScreen

@Composable
fun ChatToastBanner(
    toast: ChatToast,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor = when (toast.type) {
        ChatToastType.SUCCESS -> com.example.gemini.theme.AppColors.successContainer
        ChatToastType.ERROR -> com.example.gemini.theme.AppColors.dangerContainer
        ChatToastType.INFO -> com.example.gemini.theme.AppColors.card
    }
    val borderColor = when (toast.type) {
        ChatToastType.SUCCESS -> com.example.gemini.theme.AppColors.success.copy(alpha = 0.7f)
        ChatToastType.ERROR -> com.example.gemini.theme.AppColors.danger.copy(alpha = 0.7f)
        ChatToastType.INFO -> ClaudeTerracotta.copy(alpha = 0.7f)
    }
    val iconColor = when (toast.type) {
        ChatToastType.SUCCESS -> com.example.gemini.theme.AppColors.success
        ChatToastType.ERROR -> com.example.gemini.theme.AppColors.danger
        ChatToastType.INFO -> ClaudeTerracotta
    }
    val icon = when (toast.type) {
        ChatToastType.SUCCESS -> Icons.Outlined.CheckCircle
        ChatToastType.ERROR -> Icons.Outlined.ErrorOutline
        ChatToastType.INFO -> Icons.Outlined.Info
    }
    val textColor = com.example.gemini.theme.AppColors.onBackground

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .shadow(elevation = 12.dp, shape = RoundedCornerShape(14.dp)),
        shape = RoundedCornerShape(14.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = toast.message,
                color = textColor,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = 18.sp,
                modifier = Modifier.weight(1f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(24.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Dismiss",
                    tint = textColor.copy(alpha = 0.6f),
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

enum class MessageActionType { EDIT, RETRY }
data class PendingMessageAction(val type: MessageActionType, val message: ChatMessage)

/** A `/command` being typed (no space after it yet): where its `/` is, the text after it, and whether only blanks precede it. */
private data class SlashTrigger(val index: Int, val query: String, val nothingBefore: Boolean)

/** An `@file` mention being typed (no space after it yet): where its `@` is and the text after it. */
private data class MentionTrigger(val index: Int, val query: String)

private fun flattenFileNodes(nodes: List<com.example.gemini.data.daemon.FileNode>): List<com.example.gemini.data.daemon.FileNode> {
    val result = mutableListOf<com.example.gemini.data.daemon.FileNode>()
    for (node in nodes) {
        if (!node.isDir) {
            result.add(node)
        }
        if (node.children.isNotEmpty()) {
            result.addAll(flattenFileNodes(node.children))
        }
    }
    return result
}

@Composable
private fun FollowTail(
    listState: LazyListState,
    rows: List<ChatFeedItem>,
    working: Boolean,
    shouldAutoScroll: () -> Boolean,
    isUserDragging: () -> Boolean
) {
    // a jump to a prompt (prompt list / arrows) pauses following until the list is back at its end
    if (rows.isNotEmpty() && working && shouldAutoScroll() && !isUserDragging() && !PromptJumpHold.holds(listState)) {
        SideEffect { listState.requestScrollToItem(rows.size) }
    }
}

private const val MESSAGE_PACE_MS = 250L

private fun pacedMessages(
    source: kotlinx.coroutines.flow.StateFlow<ChatViewModel.ScreenFeed>,
    slow: () -> Boolean
): kotlinx.coroutines.flow.Flow<ChatViewModel.ScreenFeed> = kotlinx.coroutines.flow.channelFlow {
    var sent: ChatViewModel.ScreenFeed? = null
    var sentAt = 0L
    var timer: kotlinx.coroutines.Job? = null
    suspend fun pass(list: ChatViewModel.ScreenFeed) {
        sent = list
        sentAt = android.os.SystemClock.uptimeMillis()
        send(list)
    }
    launch {
        snapshotFlow { slow() }.collect { isSlow ->
            if (!isSlow) {
                timer?.cancel()
                timer = null
                val newest = source.value
                if (newest !== sent) pass(newest)
            }
        }
    }
    source.collect { feed ->
        val last = sent
        val list = feed.messages
        val lastList = last?.messages
        val urgent = last == null || lastList == null || !slow() || feed.loading != last.loading || list.isEmpty() ||
            lastList.isEmpty() || list.size < lastList.size || list.first().conversationId != lastList.first().conversationId
        val wait = MESSAGE_PACE_MS - (android.os.SystemClock.uptimeMillis() - sentAt)
        if (urgent || wait <= 0) {
            timer?.cancel()
            timer = null
            pass(feed)
        } else if (timer == null) {
            timer = launch {
                delay(wait)
                timer = null
                pass(source.value)
            }
        }
    }
}

private fun firstRowOfNewestMessage(rows: List<ChatFeedItem>): Int {
    var newest: String? = null
    var first = rows.size
    for (i in rows.indices.reversed()) {
        val id = rows[i].messageIdOrNull() ?: continue
        if (newest == null) newest = id else if (id != newest) break
        first = i
    }
    return first
}

private fun ChatFeedItem.messageIdOrNull(): String? = when (this) {
    is ChatFeedItem.AssistantBlock -> messageId
    is ChatFeedItem.AssistantThinking -> messageId
    is ChatFeedItem.AssistantTyping -> messageId
    is ChatFeedItem.AssistantFooter -> message.id
    is ChatFeedItem.StreamingMessage -> message.id
    is ChatFeedItem.User -> message.id
    is ChatFeedItem.Summary -> message.id
    is ChatFeedItem.JarvisEvent -> message.id
    is ChatFeedItem.StepGroup -> steps.firstOrNull()?.messageId
    else -> null
}

internal fun resolveChatFileLink(path: String, workspaceUri: String?): String {
    if (com.example.gemini.data.remote.HostFileUri.isWindowsPath(path)) return com.example.gemini.data.remote.HostFileUri.toPath(path)
    if (path.startsWith("/") || path.isBlank()) return path
    val base = workspaceUri?.let { com.example.gemini.data.remote.HostFileUri.toPath(it) }?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return path
    val drive = base.takeIf { com.example.gemini.data.remote.HostFileUri.isWindowsPath(it) }?.substringBefore('/')
    val parts = ArrayDeque((if (drive != null) base.removePrefix(drive) else base).split('/').filter { it.isNotEmpty() })
    for (seg in if (drive != null) path.split('/', '\\') else path.split('/')) {
        when (seg) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty()) parts.removeLast()
            else -> parts.addLast(seg)
        }
    }
    return (drive ?: "") + "/" + parts.joinToString("/")
}

private class FeedIndex {
    private var list: List<ChatFeedItem>? = null
    private var map: HashMap<String, Int> = HashMap()

    fun indexOf(items: List<ChatFeedItem>, key: String): Int {
        if (items !== list) {
            map = HashMap<String, Int>(items.size * 2).apply { items.forEachIndexed { i, item -> put(item.key, i) } }
            list = items
        }
        return map[key] ?: -1
    }
}

private fun feedItemPlainText(item: ChatFeedItem, format: (String) -> String): String? = when (item) {
    is ChatFeedItem.User -> item.message.content.trim().takeIf { it.isNotEmpty() }
    is ChatFeedItem.StreamingMessage -> com.example.gemini.ui.components.MemoryBlocks.strip(item.message.content).takeIf { it.isNotEmpty() }
    is ChatFeedItem.AssistantBlock -> item.block.feedPlainText(format)
    else -> null
}

private fun feedReplyBounds(feedItems: List<ChatFeedItem>, index: Int, key: String): Pair<String, String>? {
    val item = feedItems.getOrNull(index) ?: return null
    return when (item) {
        is ChatFeedItem.User, is ChatFeedItem.StreamingMessage -> key to key
        is ChatFeedItem.AssistantBlock -> {
            val msgId = item.messageId
            fun sameReply(i: Int) = when (val f = feedItems.getOrNull(i)) {
                is ChatFeedItem.AssistantBlock -> f.messageId == msgId
                is ChatFeedItem.AssistantThinking -> f.messageId == msgId
                is ChatFeedItem.StepGroup -> f.steps.firstOrNull()?.messageId == msgId
                else -> false
            }
            var a = index
            while (sameReply(a - 1)) a--
            var b = index
            while (sameReply(b + 1)) b++
            val texts = (a..b).mapNotNull { i -> (feedItems[i] as? ChatFeedItem.AssistantBlock)?.takeIf { it.block.isFeedText } }
            if (texts.isEmpty()) key to key else texts.first().key to texts.last().key
        }
        else -> null
    }
}

