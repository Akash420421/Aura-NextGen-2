package com.example.gemini.ui.chat

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.DoNotDisturbOn
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.MarkChatUnread
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DrawerState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import com.example.gemini.data.agent.codex.CodexStatus
import com.example.gemini.data.agent.dsh.DshStatus
import com.example.gemini.data.agent.opencode.OpenCodeStatus
import com.example.gemini.data.daemon.IdeApiClient
import com.example.gemini.data.daemon.ProjectItem
import com.example.gemini.data.daemon.TermuxDaemonManager
import com.example.gemini.data.local.LocalEnvironmentManager
import com.example.gemini.data.preferences.AuthPreferences
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.ModelQuota
import com.example.gemini.theme.ClaudeTerracotta
import com.example.gemini.ui.agents.AgentStatusEntry
import com.example.gemini.ui.cloud.cloudProjectsSection
import com.example.gemini.ui.components.AttachmentSelectorBottomSheet
import com.example.gemini.ui.components.ChatTelemetryDialog
import com.example.gemini.ui.components.ChatToast
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.FileDetailsDialog
import com.example.gemini.ui.components.LocalTalkBackOn
import com.example.gemini.ui.components.LocalTerminalContent
import com.example.gemini.ui.components.LocalTerminalDialog
import com.example.gemini.ui.components.MarkdownDocViewerModal
import com.example.gemini.ui.components.ProjectPickerDialog
import com.example.gemini.ui.components.RawPayloadDialog
import com.example.gemini.ui.components.SharedChatLoadingDialog
import com.example.gemini.ui.components.SharedChatViewerModal
import com.example.gemini.ui.components.TerminalInspectorDialog
import com.example.gemini.ui.components.a11yMinTouchTarget
import com.example.gemini.ui.drawer.ArtifactsDrawerContent
import com.example.gemini.ui.files.FileLinkOpener
import com.example.gemini.ui.models.ModelSelectorBottomSheet
import com.example.gemini.ui.models.ThinkingSelectorBottomSheet
import com.example.gemini.ui.settings.LocalToolsInstallDialog
import com.example.gemini.ui.settings.SettingsDialog
import kotlinx.coroutines.launch
import java.io.File

/**
 * Shared dialog, sheet, and overlay visibility state for [ChatScreen] and [ChatScreenOverlays].
 * Grouping these flags into one stable state holder avoids capturing dozens of separate locals in
 * ChatScreen's root Compose lambdas (which previously exceeded Android DEX's 255-register limit).
 */
@Stable
class ChatScreenOverlayState(
    showArtifactsDrawerState: MutableState<Boolean>,
    showLocalTerminalDialogState: MutableState<Boolean>,
    showCustomizeScreenState: MutableState<Boolean>,
    showImagesGalleryScreenState: MutableState<Boolean>,
    showAbilityScreenState: MutableState<Boolean>,
    val snackbarHostState: SnackbarHostState,
    userSentMessageTriggerState: MutableIntState
) {
    var showArtifactsDrawer by showArtifactsDrawerState
    var showLocalTerminalDialog by showLocalTerminalDialogState
    var showCustomizeScreen by showCustomizeScreenState
    var showImagesGalleryScreen by showImagesGalleryScreenState
    var showAbilityScreen by showAbilityScreenState
    var returnToAbility by mutableStateOf(false)
    var userSentMessageTrigger by userSentMessageTriggerState

    var showSettingsDialog by mutableStateOf(false)
    var requestedSettingsSection by mutableStateOf<com.example.gemini.ui.settings.SettingsSection?>(null)
    var showAccountsDialog by mutableStateOf(false)
    var showModelSelector by mutableStateOf(false)
    var showThinkingSelector by mutableStateOf(false)
    var showProjectPickerDialog by mutableStateOf(false)
    var showGitCloneDialog by mutableStateOf(false)
    var showWorkspaceFolderBrowserDialog by mutableStateOf(false)
    var showAttachmentSelector by mutableStateOf(false)
    var showAttachFromFiles by mutableStateOf(false)
    var showStopConfirmDialog by mutableStateOf(false)
    var showTerminalInspector by mutableStateOf(false)
    var showLocalServerOutputDialog by mutableStateOf(false)
    var showLocalToolsInstallDialog by mutableStateOf(false)
    var showGuidedSetupSheet by mutableStateOf(false)
    var showNetworkInspectorDialog by mutableStateOf(false)
    var showChatTelemetryDialog by mutableStateOf(false)
    var showRawPayloadDialog by mutableStateOf<String?>(null)

    var showCloudProjects by mutableStateOf(false)
    var showCloudCreate by mutableStateOf(false)
    var showCloudPreview by mutableStateOf(false)
    var cloudPreviewInApp by mutableStateOf<Pair<String, Int>?>(null)
    var showCloudRunCommand by mutableStateOf(false)

    var showAgyContext by mutableStateOf(false)
    var showClaudeLogin by mutableStateOf(false)
    var showClaudeUsage by mutableStateOf(false)
    var showClaudeContext by mutableStateOf(false)
    var claudeSettingsPage by mutableStateOf<com.example.gemini.ui.claude.ClaudeSettingsPage?>(null)
    var openOpenCodeSettings by mutableStateOf(false)
    var openCodeSettingsPage by mutableStateOf<com.example.gemini.ui.opencode.OpenCodeSettingsPage?>(null)
    var openCodexSettings by mutableStateOf(false)
    var codexSettingsPage by mutableStateOf<com.example.gemini.ui.codex.CodexSettingsPage?>(null)
    var openZcodeSettings by mutableStateOf(false)
    var zcodeSettingsPage by mutableStateOf<com.example.gemini.ui.zcode.ZcodeSettingsPage?>(null)
    var openCliAgentKind by mutableStateOf<com.example.gemini.domain.model.AgentKind?>(null)
    var showCliAgentLogin by mutableStateOf<com.example.gemini.domain.model.AgentKind?>(null)
    var openApiKeySettings by mutableStateOf(false)

    var pendingMessageAction by mutableStateOf<PendingMessageAction?>(null)
    var restoreSheetFor by mutableStateOf<Pair<ChatMessage, com.example.gemini.data.checkpoint.CheckpointSummary>?>(null)
    var trackProjectAsk by mutableStateOf<com.example.gemini.data.checkpoint.CheckpointProjectState?>(null)
    var activeMarkdownDoc by mutableStateOf<Pair<String, String>?>(null)
    var activeFileDetailsPath by mutableStateOf<String?>(null)
    var currentToast by mutableStateOf<ChatToast?>(null)

    fun openClaudeSetup() {
        claudeSettingsPage = com.example.gemini.ui.claude.ClaudeSettingsPage.ACCOUNT
        showSettingsDialog = true
    }

    fun closeAll() {
        showSettingsDialog = false
        requestedSettingsSection = null
        showCustomizeScreen = false
        showImagesGalleryScreen = false
        showAbilityScreen = false
        showProjectPickerDialog = false
        showAccountsDialog = false
        showModelSelector = false
        showThinkingSelector = false
        showArtifactsDrawer = false
        openOpenCodeSettings = false
        openCodexSettings = false
        openZcodeSettings = false
        openCliAgentKind = null
        showCliAgentLogin = null
        openApiKeySettings = false
        claudeSettingsPage = null
        zcodeSettingsPage = null
        showNetworkInspectorDialog = false
    }

    fun showToast(message: String, type: ChatToastType? = null) {
        val trimmed = message.trim()
        if (trimmed.isBlank()) return
        val resolvedType = type ?: run {
            val lower = trimmed.lowercase()
            when {
                lower.contains("success") || lower.contains("signed in") || lower.contains("logged in") ||
                    lower.contains("saved") || lower.contains("switched") || lower.contains("copied") ||
                    lower.contains("connected") || lower.contains("ready") -> ChatToastType.SUCCESS
                lower.contains("error") || lower.contains("fail") || lower.contains("cannot") ||
                    lower.contains("can't") || lower.contains("invalid") || lower.contains("refused") ||
                    lower.contains("timeout") || lower.contains("exception") || lower.contains("denied") -> ChatToastType.ERROR
                else -> ChatToastType.INFO
            }
        }
        currentToast = ChatToast(message = trimmed, type = resolvedType)
    }
}

@Composable
fun rememberChatScreenOverlayState(): ChatScreenOverlayState {
    val showArtifactsDrawerState = rememberSaveable { mutableStateOf(false) }
    val showLocalTerminalDialogState = rememberSaveable { mutableStateOf(false) }
    val showCustomizeScreenState = rememberSaveable { mutableStateOf(false) }
    val showImagesGalleryScreenState = rememberSaveable { mutableStateOf(false) }
    val showAbilityScreenState = rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val userSentMessageTriggerState = remember { mutableIntStateOf(0) }
    return remember {
        ChatScreenOverlayState(
            showArtifactsDrawerState = showArtifactsDrawerState,
            showLocalTerminalDialogState = showLocalTerminalDialogState,
            showCustomizeScreenState = showCustomizeScreenState,
            showImagesGalleryScreenState = showImagesGalleryScreenState,
            showAbilityScreenState = showAbilityScreenState,
            snackbarHostState = snackbarHostState,
            userSentMessageTriggerState = userSentMessageTriggerState
        )
    }
}

@Stable
class ChatOverlayContext(
    val messages: List<ChatMessage>,
    val availableModels: List<AiModel>,
    val enabledModels: List<AiModel>,
    val quotas: List<ModelQuota>,
    val isRefreshingModels: Boolean,
    val currentModel: AiModel,
    val agyCompact: (() -> Unit)?,
    val fileLinkOpener: FileLinkOpener,
    val agyEntry: AgentStatusEntry?,
    val claudeEntry: AgentStatusEntry?,
    val openCodeEntry: AgentStatusEntry?,
    val codexEntry: AgentStatusEntry?,
    val apiKeyEntry: AgentStatusEntry?,
    val dshEntry: AgentStatusEntry?,
    val zcodeEntry: AgentStatusEntry? = null,
    val openCodeStatus: OpenCodeStatus?,
    val codexStatus: CodexStatus?,
    val dshStatus: DshStatus?,
    val zcodeStatus: com.example.gemini.data.agent.zcode.ZcodeStatus? = null,
    val isAgyChat: Boolean,
    val isClaudeChat: Boolean,
    val isCodexChat: Boolean,
    val isOpenCodeChat: Boolean,
    val isApiKeyChat: Boolean,
    val isZcodeChat: Boolean = false,
    val activeCliAgentKind: com.example.gemini.domain.model.AgentKind? = null,
    val isReadOnlyChat: Boolean,
    val isActivelyRunning: Boolean,
    val isDevModeEnabled: Boolean,
    val isBridgeOnline: Boolean?,
    val isInFloatingWindow: Boolean,
    val onNavigateToIde: () -> Unit,
    val onNavigateToTerminal: () -> Unit
)

@Composable
fun BoxScope.ChatScreenOverlays(
    viewModel: ChatViewModel,
    overlay: ChatScreenOverlayState,
    ctx: ChatOverlayContext,
    drawerState: DrawerState,
    inputState: TextFieldState
) {
    val currentConv by viewModel.currentConversation.collectAsState()

    CloudDialogsOverlay(viewModel, overlay, ctx, currentConv)

    val voiceCall by com.example.gemini.data.voice.AgyVoiceCall.state.collectAsState()
    // the Antigravity voice call screen (Back minimizes it to the pill above the message box)
    // Smart Advanced calling runs inside Live Voice Mode's existing UI, so suppress any separate call screen while live.
    if (!com.example.gemini.data.live.AuraLiveVoiceManager.isLive()) {
        com.example.gemini.ui.voice.AgyVoiceCallScreen(
            agentWorking = ctx.isActivelyRunning && currentConv?.id == voiceCall.conversationId,
            onOpenAgySettings = {
                overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.AGY_CLI
                overlay.showSettingsDialog = true
            }
        )
    }

    ModelAndThinkingSheetsOverlay(viewModel, overlay, ctx)
    SettingsDialogOverlay(viewModel, overlay, ctx)
    AccountsDialogOverlay(viewModel, overlay, ctx, drawerState)
    AgentDialogsOverlay(viewModel, overlay, ctx, currentConv, inputState)
    ToolsAndAttachmentsOverlay(viewModel, overlay, ctx, currentConv)
    DocumentsAndProjectsOverlay(viewModel, overlay, ctx, currentConv)
    FloatingOverlaysAndScreens(viewModel, overlay, ctx)
}

@Composable
private fun CloudDialogsOverlay(
    viewModel: ChatViewModel,
    overlay: ChatScreenOverlayState,
    ctx: ChatOverlayContext,
    currentConv: com.example.gemini.domain.model.Conversation?
) {
    val context = LocalContext.current

    // Antigravity cloud agents: projects and connections, preview, run a command
    if (overlay.showCloudProjects || overlay.showCloudCreate) {
        com.example.gemini.ui.cloud.CloudProjectsDialog(
            startWithCreate = overlay.showCloudCreate,
            onStartChatIn = { projectId ->
                overlay.showCloudProjects = false
                overlay.showCloudCreate = false
                com.example.gemini.data.agent.agy.AgyCloud.select(projectId)
                viewModel.startNewChat(com.example.gemini.domain.model.AgentKind.AGY)
                viewModel.agyBackend.setNewChatCloudProject(projectId)
            },
            onDismiss = {
                overlay.showCloudProjects = false
                overlay.showCloudCreate = false
            }
        )
    }
    if (overlay.showCloudPreview && currentConv?.isCloud == true) {
        val previewConvId = currentConv.id
        val previewPorts = remember(ctx.messages) { com.example.gemini.ui.cloud.cloudPreviewPorts(ctx.messages) }
        // first: which port, and in the app or in the system browser
        com.example.gemini.ui.cloud.CloudPreviewChooser(
            suggestedPorts = previewPorts,
            onOpenInApp = { port ->
                overlay.showCloudPreview = false
                overlay.cloudPreviewInApp = previewConvId to port
            },
            onOpenInBrowser = { port ->
                overlay.showCloudPreview = false
                runCatching {
                    // served on this phone through the hub, so the system browser can show the VM's page
                    val url = com.example.gemini.data.agent.agy.CloudPreviewServer.urlFor(previewConvId, port)
                    context.startActivity(
                        android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url))
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure {
                    com.example.gemini.ui.components.AppToastHelper.showToast(
                        "Couldn't open the browser: ${it.message}",
                        ChatToastType.ERROR
                    )
                }
            },
            onDismiss = { overlay.showCloudPreview = false }
        )
    }
    overlay.cloudPreviewInApp?.let { (convId, port) ->
        val previewPorts = remember(ctx.messages) { com.example.gemini.ui.cloud.cloudPreviewPorts(ctx.messages) }
        com.example.gemini.ui.cloud.CloudPreviewDialog(
            conversationId = convId,
            suggestedPorts = previewPorts,
            initialPort = port,
            onDismiss = { overlay.cloudPreviewInApp = null }
        )
    }
    if (overlay.showCloudRunCommand) {
        com.example.gemini.ui.cloud.CloudRunCommandDialog(
            onRun = { cmd ->
                viewModel.sendMessage(com.example.gemini.ui.cloud.cloudRunCommandPrompt(cmd))
                overlay.userSentMessageTrigger++
            },
            onDismiss = { overlay.showCloudRunCommand = false }
        )
    }
}

@Composable
private fun ModelAndThinkingSheetsOverlay(
    viewModel: ChatViewModel,
    overlay: ChatScreenOverlayState,
    ctx: ChatOverlayContext
) {
    val selectedModelId by viewModel.selectedModelId.collectAsState()
    val quotaSummary by viewModel.quotaSummary.collectAsState()
    val thinkingPref by viewModel.thinkingPreference.collectAsState()

    // Model Selector Bottom Sheet (Active Model at Top & Expandable Categories)
    if (ctx.isClaudeChat) com.example.gemini.ui.claude.ClaudeProviderSwitchDialog(viewModel.claudeBackend)
    if (overlay.showModelSelector && ctx.isClaudeChat) {
        com.example.gemini.ui.claude.ClaudeModelSheet(viewModel.claudeBackend, viewModel.claudeAccount) {
            overlay.showModelSelector = false
        }
    } else if (overlay.showModelSelector && ctx.isCodexChat) {
        com.example.gemini.ui.codex.CodexModelSheet(
            viewModel.codexBackend,
            onOpenSettings = {
                overlay.openCodexSettings = true
                overlay.showSettingsDialog = true
            }
        ) { overlay.showModelSelector = false }
    } else if (overlay.showModelSelector && ctx.isOpenCodeChat) {
        com.example.gemini.ui.opencode.OpenCodeModelSheet(
            viewModel.openCodeBackend,
            onOpenSettings = {
                overlay.openCodeSettingsPage = com.example.gemini.ui.opencode.OpenCodeSettingsPage.PROVIDERS
                overlay.showSettingsDialog = true
            }
        ) { overlay.showModelSelector = false }
    } else if (overlay.showModelSelector && com.example.gemini.ui.dsh.isDshChatOnScreen()) {
        com.example.gemini.ui.dsh.DshModelSheetOnScreen { overlay.showModelSelector = false }
    } else if (overlay.showModelSelector && ctx.isApiKeyChat) {
        com.example.gemini.ui.apikey.ApiKeyModelSheet(
            viewModel.directApiBackend,
            onOpenSettings = {
                overlay.openApiKeySettings = true
                overlay.showSettingsDialog = true
            }
        ) { overlay.showModelSelector = false }
    } else if (overlay.showModelSelector && ctx.isZcodeChat) {
        com.example.gemini.ui.zcode.ZcodeModelSheet(
            viewModel.zcodeBackend,
            onOpenSettings = {
                overlay.openZcodeSettings = true
                overlay.zcodeSettingsPage = com.example.gemini.ui.zcode.ZcodeSettingsPage.PROVIDERS
                overlay.showSettingsDialog = true
            }
        ) { overlay.showModelSelector = false }
    } else if (overlay.showModelSelector && ctx.activeCliAgentKind != null) {
        val cliBackend = viewModel.cliBackendOf(ctx.activeCliAgentKind)
        if (cliBackend != null) {
            com.example.gemini.ui.cli.CliAgentModelSheet(
                cliBackend,
                onOpenSettings = {
                    overlay.openCliAgentKind = ctx.activeCliAgentKind
                    overlay.showSettingsDialog = true
                }
            ) { overlay.showModelSelector = false }
        }
    } else if (overlay.showModelSelector) {
        ModelSelectorBottomSheet(
            selectedModelId = selectedModelId,
            availableModels = ctx.enabledModels,
            quotas = ctx.quotas,
            quotaSummary = quotaSummary,
            isRefreshing = ctx.isRefreshingModels,
            onRefresh = { viewModel.refreshQuotas(force = true, showToastFeedback = true) },
            onSelectModel = { modelId -> viewModel.selectModel(modelId) },
            onDismiss = { overlay.showModelSelector = false }
        )
    }

    // Thinking Selector Bottom Sheet
    if (overlay.showThinkingSelector) {
        ThinkingSelectorBottomSheet(
            currentPreference = thinkingPref,
            onPreferenceSelected = { pref -> viewModel.setThinkingPreference(pref) },
            onDismiss = { overlay.showThinkingSelector = false }
        )
    }
}

@Composable
private fun SettingsDialogOverlay(
    viewModel: ChatViewModel,
    overlay: ChatScreenOverlayState,
    ctx: ChatOverlayContext
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val userEmail by viewModel.userEmail.collectAsState()
    val projectId by viewModel.projectId.collectAsState()
    val tier by viewModel.tier.collectAsState()
    val enabledModelIds by viewModel.enabledModelIds.collectAsState()
    val contextWindowLimit by viewModel.contextWindowLimit.collectAsState()
    val summaryModelIdPref by viewModel.summaryModelIdPref.collectAsState()
    val chatFontScale by viewModel.chatFontScale.collectAsState(initial = 1.0f)
    val themeMode by viewModel.themeMode.collectAsState(initial = viewModel.authPreferences.getThemeModeSync())
    val agyHubUrl by viewModel.agyHubUrl.collectAsState(initial = AuthPreferences.currentHubUrl)
    val agyBridgeHttpUrl by viewModel.agyBridgeHttpUrl.collectAsState(initial = AuthPreferences.currentBridgeHttpUrl)
    val isServerOnline by viewModel.isServerOnline.collectAsState()
    val useSshTerminal by viewModel.useSshTerminal.collectAsState(initial = false)
    val sshHost by viewModel.termuxSshHost.collectAsState(initial = "127.0.0.1")
    val sshPort by viewModel.termuxSshPort.collectAsState(initial = 8022)
    val sshUser by viewModel.termuxSshUser.collectAsState(initial = "root")
    val sshPass by viewModel.termuxSshPass.collectAsState(initial = "root")
    val terminalFontSize by viewModel.terminalFontSize.collectAsState(initial = 14)
    val terminalCursorStyle by viewModel.terminalCursorStyle.collectAsState(initial = "BAR")
    val terminalBufferSize by viewModel.terminalBufferSize.collectAsState(initial = 20000)
    val terminalTheme by viewModel.terminalTheme.collectAsState(initial = "DEFAULT")
    val isLocalToolsEnabled by viewModel.isLocalToolsEnabled.collectAsState(initial = false)
    val isLocalToolsInstalled by viewModel.isLocalToolsInstalled.collectAsState(initial = false)

    val mcpServers by viewModel.mcpServers.collectAsState()
    val isMcpLoading by viewModel.isMcpLoading.collectAsState()
    val isMcpRefreshing by viewModel.isMcpRefreshing.collectAsState()
    val refreshingMcpServer by viewModel.refreshingMcpServer.collectAsState()
    val mcpErrorMessage by viewModel.mcpErrorMessage.collectAsState()
    val mcpStatusMessage by viewModel.mcpStatusMessage.collectAsState()
    val availableCascadePlugins by viewModel.availableCascadePlugins.collectAsState()
    val isCascadePluginsLoading by viewModel.isCascadePluginsLoading.collectAsState()
    val installingCascadePluginId by viewModel.installingCascadePluginId.collectAsState()
    val allSkills by viewModel.allSkills.collectAsState()
    val isSkillsLoading by viewModel.isSkillsLoading.collectAsState()
    val skillsFilterScope by viewModel.skillsFilterScope.collectAsState()
    val installedPlugins by viewModel.installedPlugins.collectAsState()
    val isInstalledPluginsLoading by viewModel.isInstalledPluginsLoading.collectAsState()
    val googlePluginsCatalog by viewModel.googlePluginsCatalog.collectAsState()
    val isGooglePluginsLoading by viewModel.isGooglePluginsLoading.collectAsState()
    val installingGooglePluginId by viewModel.installingGooglePluginId.collectAsState()
    val deletingPluginId by viewModel.deletingPluginId.collectAsState()
    val pluginActionStatusMessage by viewModel.pluginActionStatusMessage.collectAsState()
    val pluginActionErrorMessage by viewModel.pluginActionErrorMessage.collectAsState()

    val floatingSwitcherOrientation by viewModel.floatingSwitcherOrientation.collectAsState()
    val floatingSwitcherItems by viewModel.floatingSwitcherItems.collectAsState()
    val floatingSwitcherAutoCollapseSec by viewModel.floatingSwitcherAutoCollapseSec.collectAsState()
    val chatHeaderItems by viewModel.chatHeaderItems.collectAsState()
    val commandAutoExecutionPolicy by viewModel.commandAutoExecutionPolicy.collectAsState(initial = "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER")
    val commandSandboxEnabled by viewModel.commandSandboxEnabled.collectAsState(initial = false)
    val requireApprovalForFileEdits by viewModel.requireApprovalForFileEdits.collectAsState(initial = false)
    val defaultApprovalScope by viewModel.defaultApprovalScope.collectAsState(initial = "PERMISSION_SCOPE_ONCE")
    val globalSecuritySettings by viewModel.globalSecuritySettings.collectAsState()
    val globalSettingsError by viewModel.globalSettingsError.collectAsState()
    val isGlobalSettingsLoading by viewModel.isGlobalSettingsLoading.collectAsState()
    val projectsList by viewModel.projectsList.collectAsState()
    val isProjectsLoading by viewModel.isProjectsLoading.collectAsState()
    val groupChatsByWorkspace by viewModel.groupChatsByWorkspace.collectAsState()
    val groupAgentSteps by viewModel.groupAgentSteps.collectAsState()
    val groupStepsMin by viewModel.groupStepsMin.collectAsState()
    val showMessageStats by viewModel.showMessageStats.collectAsState()
    val isFloatingDiagnosticsEnabled by viewModel.isFloatingDiagnosticsEnabled.collectAsState()
    val isNetworkInspectorEnabled by viewModel.isNetworkInspectorEnabled.collectAsState()
    val isFloatingNetworkInspectorEnabled by viewModel.isFloatingNetworkInspectorEnabled.collectAsState()

    val enabledAgents by viewModel.enabledAgents.collectAsState()
    val isApplyingAgents by viewModel.isApplyingAgents.collectAsState()
    val agyAuthInfo by viewModel.agyAuthInfo.collectAsState()
    val claudeSettingsDeps = remember(viewModel) {
        com.example.gemini.ui.claude.ClaudeSettingsDeps(
            viewModel.claudeAccount,
            viewModel.claudeConfig,
            viewModel.claudeBackend,
            viewModel.claudePrefs
        )
    }

    overlay.showCliAgentLogin?.let { cliKind ->
        viewModel.cliBackendOf(cliKind)?.let { cliBackend ->
            com.example.gemini.ui.cli.CliAgentLoginDialog(cliBackend) {
                overlay.showCliAgentLogin = null
            }
        }
    }

    // Settings Full-Screen Animated Overlay
    AnimatedVisibility(
        visible = overlay.showSettingsDialog,
        enter = slideInHorizontally(
            initialOffsetX = { it },
            animationSpec = tween(320, easing = FastOutSlowInEasing)
        ) + fadeIn(animationSpec = tween(250)),
        exit = slideOutHorizontally(
            targetOffsetX = { it },
            animationSpec = tween(280, easing = FastOutLinearInEasing)
        ) + fadeOut(animationSpec = tween(200)),
        modifier = Modifier.fillMaxSize()
    ) {
        SettingsDialog(
            userEmail = userEmail,
            projectId = projectId,
            tier = tier,
            availableModels = ctx.availableModels,
            enabledModelIds = enabledModelIds,
            quotas = ctx.quotas,
            contextWindowLimit = contextWindowLimit,
            summaryModelId = summaryModelIdPref,
            isDevModeEnabled = ctx.isDevModeEnabled,
            chatFontScale = chatFontScale,
            themeMode = themeMode,
            agyHubUrl = agyHubUrl,
            agyBridgeHttpUrl = agyBridgeHttpUrl,
            isServerOnline = isServerOnline == true,
            isBridgeOnline = ctx.isBridgeOnline == true,
            useSshTerminal = useSshTerminal,
            sshHost = sshHost,
            sshPort = sshPort,
            sshUser = sshUser,
            sshPass = sshPass,
            terminalFontSize = terminalFontSize,
            terminalCursorStyle = terminalCursorStyle,
            terminalBufferSize = terminalBufferSize,
            terminalTheme = terminalTheme,
            isLocalToolsEnabled = isLocalToolsEnabled,
            isLocalToolsInstalled = isLocalToolsInstalled,
            onLogout = { viewModel.logout() },
            onToggleModelEnabled = { modelId, isEnabled -> viewModel.setModelEnabled(modelId, isEnabled) },
            onEnableAllModels = { viewModel.enableAllModels() },
            onRefreshQuotas = { viewModel.refreshQuotas(force = true, showToastFeedback = true) },
            onSetContextWindowLimit = { viewModel.setContextWindowLimit(it) },
            onSetSummaryModelId = { viewModel.setSummaryModelId(it) },
            onSetChatFontScale = { viewModel.setChatFontScale(it) },
            onApplyAppFontScale = { scale ->
                viewModel.setAppFontScale(scale)
                com.example.gemini.theme.AppFontScale.restart(context)
            },
            onSetThemeMode = { viewModel.setThemeMode(it) },
            onSaveServerUrls = { hub, bridge -> viewModel.saveServerUrls(hub, bridge) },
            onSaveTerminalPreferences = { size, cursor, buf, thm -> viewModel.saveTerminalPreferences(size, cursor, buf, thm) },
            onToggleDevMode = { viewModel.setDevModeEnabled(it) },
            onToggleUseSshTerminal = { viewModel.setUseSshTerminal(it) },
            onSaveSshSettings = { h, p, u, pass -> viewModel.saveSshSettings(h, p, u, pass) },
            onToggleLocalTools = { viewModel.setLocalToolsEnabled(it) },
            onInstallLocalTools = { overlay.showLocalToolsInstallDialog = true },
            onOpenLocalTerminal = ctx.onNavigateToTerminal,
            onResetLocalTools = {
                LocalEnvironmentManager.launchReset(context) {
                    viewModel.setLocalToolsEnabled(false)
                    scope.launch { viewModel.authPreferences.setLocalToolsInstalled(false) }
                }
            },
            mcpServers = mcpServers,
            isMcpLoading = isMcpLoading,
            isMcpRefreshing = isMcpRefreshing,
            refreshingMcpServer = refreshingMcpServer,
            mcpErrorMessage = mcpErrorMessage,
            mcpStatusMessage = mcpStatusMessage,
            onClearMcpStatus = { viewModel.clearMcpStatus() },
            onRefreshMcpServers = { viewModel.refreshMcpServers() },
            onRefreshMcpServer = { name -> viewModel.refreshMcpServers(name) },
            onToggleMcpServer = { name, enabled -> viewModel.toggleMcpServer(name, enabled) },
            onSaveMcpServer = { spec, rawJson -> viewModel.saveMcpServer(spec, rawJson) },
            onDeleteMcpServer = { name -> viewModel.deleteMcpServer(name) },
            availableCascadePlugins = availableCascadePlugins,
            isCascadePluginsLoading = isCascadePluginsLoading,
            installingCascadePluginId = installingCascadePluginId,
            onSearchCascadePlugins = { q -> viewModel.loadAvailableCascadePlugins(q) },
            onInstallCascadePlugin = { p -> viewModel.installCascadeMcpPlugin(p) },
            allSkills = allSkills,
            isSkillsLoading = isSkillsLoading,
            skillsFilterScope = skillsFilterScope,
            onSetSkillsFilterScope = { s -> viewModel.setSkillsFilterScope(s) },
            onRefreshSkills = { viewModel.loadAllSkills() },
            installedPlugins = installedPlugins,
            isInstalledPluginsLoading = isInstalledPluginsLoading,
            onRefreshInstalledPlugins = { viewModel.loadAllInstalledPlugins() },
            googlePluginsCatalog = googlePluginsCatalog,
            isGooglePluginsLoading = isGooglePluginsLoading,
            installingGooglePluginId = installingGooglePluginId,
            deletingPluginId = deletingPluginId,
            onRefreshGooglePlugins = { viewModel.loadGooglePluginsCatalog() },
            onInstallGooglePlugin = { id, name -> viewModel.installGooglePlugin(id, name) },
            onDeletePlugin = { id, name -> viewModel.deleteInstalledPlugin(id, name) },
            pluginActionStatusMessage = pluginActionStatusMessage,
            pluginActionErrorMessage = pluginActionErrorMessage,
            onClearPluginStatus = { viewModel.clearPluginActionStatus() },
            floatingSwitcherOrientation = floatingSwitcherOrientation,
            floatingSwitcherItems = floatingSwitcherItems,
            floatingSwitcherAutoCollapseSec = floatingSwitcherAutoCollapseSec,
            onSetFloatingSwitcherOrientation = { viewModel.setFloatingSwitcherOrientation(it) },
            onSetFloatingSwitcherItems = { viewModel.setFloatingSwitcherItems(it) },
            onSetFloatingSwitcherAutoCollapseSec = { viewModel.setFloatingSwitcherAutoCollapseSec(it) },
            onResetFloatingSwitcherPosition = { viewModel.resetFloatingSwitcherPosition() },
            chatHeaderItems = chatHeaderItems,
            onSetChatHeaderItems = { viewModel.setChatHeaderItems(it) },
            commandAutoExecutionPolicy = commandAutoExecutionPolicy,
            commandSandboxEnabled = commandSandboxEnabled,
            requireApprovalForFileEdits = requireApprovalForFileEdits,
            defaultApprovalScope = defaultApprovalScope,
            globalSecuritySettings = globalSecuritySettings,
            globalSettingsError = globalSettingsError,
            isGlobalSettingsLoading = isGlobalSettingsLoading,
            projectsList = projectsList,
            isProjectsLoading = isProjectsLoading,
            onSetGlobalArtifactReviewMode = { viewModel.updateGlobalArtifactReviewMode(it) },
            onSetGlobalSecurityPreset = { autoExec, fileAccess -> viewModel.updateGlobalSecurityPreset(autoExec, fileAccess) },
            onSetGlobalCustomTerminalPolicy = { viewModel.updateGlobalCustomTerminalPolicy(it) },
            onSetGlobalCustomFileAccessPolicy = { viewModel.updateGlobalCustomFileAccessPolicy(it) },
            onSetGlobalTerminalSandbox = { viewModel.updateGlobalTerminalSandbox(it) },
            onSetProjectInheritGlobal = { viewModel.setProjectInheritGlobal(it) },
            onSetProjectPreset = { proj, autoExec, fileAccess -> viewModel.updateProjectPreset(proj, autoExec, fileAccess) },
            onRefreshSecurityAndProjects = { viewModel.loadSecurityAndProjectSettings() },
            onSetCommandAutoExecutionPolicy = { viewModel.setCommandAutoExecutionPolicy(it) },
            onSetCommandSandboxEnabled = { viewModel.setCommandSandboxEnabled(it) },
            onSetRequireApprovalForFileEdits = { viewModel.setRequireApprovalForFileEdits(it) },
            onSetDefaultApprovalScope = { viewModel.setDefaultApprovalScope(it) },
            onAddPermissionRule = { action, pattern, decision -> viewModel.addGlobalPermissionGrant(action, pattern, decision) },
            onRemovePermissionRule = { rawRule -> viewModel.removeGlobalPermissionGrant(rawRule) },
            onChangePermissionRuleDecision = { rawRule, newDecision -> viewModel.changeGlobalPermissionGrantDecision(rawRule, newDecision) },
            groupChatsByWorkspace = groupChatsByWorkspace,
            onToggleGroupChatsByWorkspace = { viewModel.setGroupChatsByWorkspace(it) },
            groupAgentSteps = groupAgentSteps,
            onToggleGroupAgentSteps = { viewModel.setGroupAgentSteps(it) },
            groupStepsMin = groupStepsMin,
            onSetGroupStepsMin = { viewModel.setGroupStepsMin(it) },
            showMessageStats = showMessageStats,
            onToggleShowMessageStats = { viewModel.setShowMessageStats(it) },
            isFloatingDiagnosticsEnabled = isFloatingDiagnosticsEnabled,
            onToggleFloatingDiagnostics = { viewModel.setFloatingDiagnosticsEnabled(it) },
            isNetworkInspectorEnabled = isNetworkInspectorEnabled,
            onToggleNetworkInspector = { viewModel.setNetworkInspectorEnabled(it) },
            isFloatingNetworkInspectorEnabled = isFloatingNetworkInspectorEnabled,
            onToggleFloatingNetworkInspector = { viewModel.setFloatingNetworkInspectorEnabled(it) },
            onOpenNetworkInspector = { overlay.showNetworkInspectorDialog = true },
            claude = claudeSettingsDeps,
            initialClaudePage = overlay.claudeSettingsPage,
            openCode = viewModel.openCodeBackend,
            initialOpenCodePage = overlay.openCodeSettingsPage,
            codex = viewModel.codexBackend,
            initialCodexPage = overlay.codexSettingsPage,
            directApi = viewModel.directApiBackend,
            dsh = viewModel.dshBackend,
            initialDshPage = com.example.gemini.ui.dsh.DshScreen.settingsPage,
            zcode = viewModel.zcodeBackend,
            initialZcodePage = overlay.zcodeSettingsPage,
            cliBackends = viewModel.cliBackends,
            initialCliAgent = overlay.openCliAgentKind,
            initialSection = overlay.requestedSettingsSection
                ?: if (overlay.openOpenCodeSettings) com.example.gemini.ui.settings.SettingsSection.OPENCODE
                else if (overlay.openCodexSettings) com.example.gemini.ui.settings.SettingsSection.CODEX
                else if (overlay.openZcodeSettings) com.example.gemini.ui.settings.SettingsSection.ZCODE
                else if (overlay.openCliAgentKind != null) com.example.gemini.ui.settings.SettingsSection.CLI_AGENT
                else if (overlay.openApiKeySettings) com.example.gemini.ui.settings.SettingsSection.API_KEY
                else null,
            enabledAgents = enabledAgents,
            isApplyingAgents = isApplyingAgents,
            onApplyAgents = { viewModel.applyAgents(it) },
            onOpenProject = { project ->
                TermuxDaemonManager.setActiveProject(project)
                viewModel.onProjectChanged(project.path)
            },
            agyStatus = ctx.agyEntry,
            agyAuth = agyAuthInfo,
            onDismiss = {
                overlay.showSettingsDialog = false
                if (overlay.returnToAbility) {
                    overlay.returnToAbility = false
                    overlay.showAbilityScreen = true
                }
                overlay.claudeSettingsPage = null
                overlay.requestedSettingsSection = null
                overlay.openOpenCodeSettings = false
                overlay.openCodeSettingsPage = null
                overlay.openCodexSettings = false
                overlay.codexSettingsPage = null
                overlay.openZcodeSettings = false
                overlay.zcodeSettingsPage = null
                overlay.openCliAgentKind = null
                overlay.openApiKeySettings = false
                com.example.gemini.ui.dsh.DshScreen.settingsPage = null
            }
        )
    }
}

@Composable
private fun AccountsDialogOverlay(
    viewModel: ChatViewModel,
    overlay: ChatScreenOverlayState,
    ctx: ChatOverlayContext,
    drawerState: DrawerState
) {
    if (!overlay.showAccountsDialog) return

    val scope = rememberCoroutineScope()
    val agyAuthInfo by viewModel.agyAuthInfo.collectAsState()
    val claudeStatus by viewModel.claudeAccount.status.collectAsState()
    val openCodeConnected by viewModel.openCodeBackend.connectedProviders.collectAsState()
    val openCodeModelCount = viewModel.openCodeBackend.availableModels.collectAsState().value.size
    val codexAccount by viewModel.codexBackend.account.collectAsState()
    val codexLimits by viewModel.codexBackend.rateLimits.collectAsState()
    val directApiConfigured by viewModel.directApiBackend.prefs.configuredProviderIds.collectAsState()
    val directApiProviders by viewModel.directApiBackend.prefs.providers.collectAsState()
    val directApiModelCount = viewModel.directApiBackend.availableModels.collectAsState().value.size

    com.example.gemini.ui.agents.AccountsDialog(
        agy = ctx.agyEntry,
        claude = ctx.claudeEntry,
        agyAuth = agyAuthInfo,
        claudeStatus = claudeStatus,
        onAgySignOut = { viewModel.logoutFromAgyHub() },
        onAgyCancelSignIn = { viewModel.cancelAgyLogin() },
        onAgySignIn = { viewModel.loginToAgyHub(force = true) },
        onClaudeSignOut = { viewModel.claudeAccount.logout() },
        onClaudeSettings = {
            scope.launch { drawerState.close() }
            overlay.openClaudeSetup()
        },
        onDismiss = { overlay.showAccountsDialog = false },
        openCode = ctx.openCodeEntry,
        openCodeFacts = listOfNotNull(
            ctx.openCodeStatus?.version?.let { "Aura Free $it" },
            openCodeConnected.takeIf { it.isNotEmpty() }?.let { if (it.size <= 2) it.joinToString(", ") else "${it.size} providers" },
            openCodeModelCount.takeIf { it > 0 }?.let { "$it models" }
        ),
        onOpenCodeSettings = {
            scope.launch { drawerState.close() }
            overlay.openOpenCodeSettings = true
            overlay.showSettingsDialog = true
        },
        onOpenCodeProviders = {
            scope.launch { drawerState.close() }
            overlay.openCodeSettingsPage = com.example.gemini.ui.opencode.OpenCodeSettingsPage.PROVIDERS
            overlay.showSettingsDialog = true
        },
        codex = ctx.codexEntry,
        codexEmail = codexAccount?.email,
        codexFacts = listOfNotNull(
            codexAccount?.plan?.replaceFirstChar { it.uppercase() }?.let { "$it plan" },
            ctx.codexStatus?.version?.let { "Codex $it" },
            codexLimits?.primary?.let { "${it.usedPercent.toInt()}% of limit used" }
        ),
        onCodexSignOut = { viewModel.codexBackend.logout() },
        onCodexSettings = {
            scope.launch { drawerState.close() }
            overlay.openCodexSettings = true
            overlay.showSettingsDialog = true
        },
        directApi = ctx.apiKeyEntry,
        directApiFacts = listOfNotNull(
            directApiProviders.filter { it.id in directApiConfigured }.takeIf { it.isNotEmpty() }?.let { list ->
                if (list.size <= 2) list.joinToString(", ") { it.name } else "${list.size} providers"
            },
            directApiModelCount.takeIf { it > 0 }?.let { "$it models" }
        ),
        onDirectApiSettings = {
            scope.launch { drawerState.close() }
            overlay.openApiKeySettings = true
            overlay.showSettingsDialog = true
        },
        dsh = ctx.dshEntry,
        dshFacts = listOfNotNull(
            ctx.dshStatus?.version?.takeIf { it.isNotBlank() }?.let { "dsh $it" },
            ctx.dshStatus?.route?.takeIf { it.isNotBlank() }
        ),
        onDshSettings = {
            scope.launch { drawerState.close() }
            com.example.gemini.ui.dsh.openDshSettings()
        },
        zcode = ctx.zcodeEntry,
        zcodeFacts = listOfNotNull(
            ctx.zcodeStatus?.active_provider?.takeIf { it.isNotBlank() },
            ctx.zcodeStatus?.version?.takeIf { it.isNotBlank() }?.let { "ZCode $it" }
        ),
        onZcodeSettings = {
            scope.launch { drawerState.close() }
            overlay.openZcodeSettings = true
            overlay.showSettingsDialog = true
        }
    )
}

@Composable
private fun AgentDialogsOverlay(
    viewModel: ChatViewModel,
    overlay: ChatScreenOverlayState,
    ctx: ChatOverlayContext,
    currentConv: com.example.gemini.domain.model.Conversation?,
    inputState: TextFieldState
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val agyContextUsage by viewModel.agyBackend.contextUsage.collectAsState()
    val isApplyingAgents by viewModel.isApplyingAgents.collectAsState()
    val messageCheckpoints by viewModel.messageCheckpoints.collectAsState()
    val terminatedToolDialogState by viewModel.terminatedToolDialog.collectAsState()
    var restoreCodeOnEdit by remember { mutableStateOf(false) }

    if (overlay.showClaudeLogin) {
        com.example.gemini.ui.claude.ClaudeLoginDialog(viewModel.claudeAccount) { overlay.showClaudeLogin = false }
    }
    if (isApplyingAgents) {
        com.example.gemini.ui.agents.AgentsApplyingDialog()
    }
    if (overlay.showClaudeUsage) {
        com.example.gemini.ui.claude.ClaudeUsageDialog(viewModel.claudeAccount, viewModel.claudeBackend) {
            overlay.showClaudeUsage = false
        }
    }
    if (overlay.showAgyContext) {
        AgyContextDialog(agyContextUsage?.usage, ctx.currentModel.contextLimit, ctx.agyCompact) {
            overlay.showAgyContext = false
        }
    }
    if (overlay.showClaudeContext) {
        com.example.gemini.ui.claude.ClaudeContextDialog(viewModel.claudeBackend) { overlay.showClaudeContext = false }
    }

    val pendingPermissionRequest by com.example.gemini.data.permissions.AuraPermissionGate.pendingRequest.collectAsState()
    val runtimeGateLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingPermissionRequest?.let { req ->
            com.example.gemini.data.permissions.AuraPermissionGate.onRuntimeResult(context, req, granted)
        }
    }
    pendingPermissionRequest?.let { req ->
        AuraPermissionGateDialog(
            req = req,
            onAllow = {
                val perm = req.type.manifestPermission
                if (req.type.isRuntimePermission && perm != null) {
                    runtimeGateLauncher.launch(perm)
                } else {
                    com.example.gemini.data.permissions.AuraPermissionGate.launchSettingsFor(context, req)
                }
            },
            onDismiss = { com.example.gemini.data.permissions.AuraPermissionGate.dismiss() }
        )
    }

    val showVoiceEnrollmentPrompt by com.example.gemini.data.live.AuraLiveVoiceManager.showEnrollmentRequiredDialog.collectAsState()
    if (showVoiceEnrollmentPrompt) {
        com.example.gemini.ui.components.VoiceEnrollmentDialog(
            onDismiss = {
                val enrolledNow = com.example.gemini.data.live.AuraLiveVoiceManager.isVoiceEnrolled()
                com.example.gemini.data.live.AuraLiveVoiceManager.onEnrollmentDialogClosed(context, enrolledNow)
            }
        )
    }

    // Project checkpoints: go back to before a message (files, chat, or both), with a preview
    overlay.restoreSheetFor?.let { (msg, cp) ->
        val path = com.example.gemini.data.checkpoint.ProjectCheckpoints.pathOf(currentConv?.workspaceUri)
        if (path == null) {
            overlay.restoreSheetFor = null
        } else {
            com.example.gemini.ui.checkpoint.CheckpointRestoreSheet(
                projectPath = path,
                checkpoint = cp,
                onDismiss = { overlay.restoreSheetFor = null },
                onRestoreChat = if (ctx.isReadOnlyChat) null else {
                    {
                        viewModel.revertAndEditLastUserMessage(msg) { restoredText ->
                            inputState.setTextAndPlaceCursorAtEnd(restoredText)
                        }
                    }
                },
                agentBusy = ctx.isActivelyRunning,
                otherRunningChats = remember(path) { viewModel.runningChatsInProject(path) }
            )
        }
    }
    overlay.trackProjectAsk?.let { st ->
        com.example.gemini.ui.checkpoint.TrackProjectDialog(st) { answer ->
            overlay.trackProjectAsk = null
            if (answer != null) {
                scope.launch { com.example.gemini.data.checkpoint.ProjectCheckpoints.setDecision(st.path, answer) }
            }
        }
    }

    // Confirmation Dialog for Edit / Retry when deleting subsequent output
    overlay.pendingMessageAction?.let { action ->
        AlertDialog(
            onDismissRequest = { overlay.pendingMessageAction = null },
            shape = RoundedCornerShape(16.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = if (action.type == MessageActionType.EDIT) "Edit Message?" else "Regenerate Response?",
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
            },
            text = {
                Column {
                    Text(
                        text = when {
                            com.example.gemini.ui.dsh.dshChatOnScreenNow() && action.type != MessageActionType.EDIT ->
                                "The same question is sent again and the current reply stays above it."
                            ctx.isCodexChat && action.type == MessageActionType.EDIT ->
                                "This chat goes back to right before this message, so you can change it and send again. Everything after it is removed from the chat. Files Codex changed stay as they are."
                            (ctx.isClaudeChat || ctx.isOpenCodeChat) && action.type == MessageActionType.EDIT ->
                                "This chat goes back to right before this message, so you can change it and send again. Everything after it is removed from the chat."
                            ctx.isClaudeChat || ctx.isOpenCodeChat || ctx.isCodexChat ->
                                "This chat goes back to right before this reply and ${if (ctx.isOpenCodeChat) "OpenCode" else if (ctx.isCodexChat) "Codex" else "Claude"} answers the same message again. The current reply is removed from the chat."
                            action.type == MessageActionType.EDIT ->
                                "Editing this message will delete the subsequent response so you can edit and send a fresh query. Do you want to continue?"
                            else ->
                                "Retrying will delete the current response and regenerate a fresh answer. Do you want to continue?"
                        },
                        fontSize = 14.5.sp,
                        lineHeight = 21.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                    )
                    val cp = messageCheckpoints[action.message.id]
                    if (action.type == MessageActionType.EDIT && cp != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .padding(top = 12.dp)
                                .a11yMinTouchTarget(LocalTalkBackOn.current)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(role = Role.Button) {
                                    overlay.restoreSheetFor = action.message to cp
                                    overlay.pendingMessageAction = null
                                }
                                .padding(horizontal = 6.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Outlined.History, null, tint = com.example.gemini.theme.AppColors.info, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Put files back too? Use this prompt's restore point", fontSize = 13.5.sp, color = com.example.gemini.theme.AppColors.info)
                        }
                    }
                    if ((ctx.isClaudeChat || ctx.isOpenCodeChat) && action.type == MessageActionType.EDIT) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .padding(top = 10.dp)
                                .clickable { restoreCodeOnEdit = !restoreCodeOnEdit }
                        ) {
                            Checkbox(checked = restoreCodeOnEdit, onCheckedChange = { restoreCodeOnEdit = it })
                            Text("Also restore files ${if (ctx.isOpenCodeChat) "OpenCode" else "Claude"} changed after this message", fontSize = 13.5.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = action.message
                        if ((ctx.isClaudeChat || ctx.isOpenCodeChat || ctx.isCodexChat) && action.type == MessageActionType.EDIT) {
                            viewModel.editClaudeMessage(target, restoreCodeOnEdit) { restoredText ->
                                inputState.setTextAndPlaceCursorAtEnd(restoredText)
                            }
                            restoreCodeOnEdit = false
                        } else if (action.type == MessageActionType.EDIT) {
                            viewModel.revertAndEditLastUserMessage(target) { restoredText ->
                                inputState.setTextAndPlaceCursorAtEnd(restoredText)
                            }
                        } else {
                            viewModel.retryMessage(target.id)
                            overlay.userSentMessageTrigger++
                        }
                        overlay.pendingMessageAction = null
                    }
                ) {
                    Text(
                        text = when {
                            (ctx.isClaudeChat || ctx.isOpenCodeChat || ctx.isCodexChat) && action.type == MessageActionType.EDIT -> "Edit"
                            action.type == MessageActionType.EDIT -> "Edit & Delete"
                            else -> "Regenerate"
                        },
                        color = ClaudeTerracotta,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { overlay.pendingMessageAction = null }) {
                    Text(text = "Cancel", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
            }
        )
    }

    // Confirmation Dialog before stopping active model generation
    if (overlay.showStopConfirmDialog) {
        AlertDialog(
            onDismissRequest = { overlay.showStopConfirmDialog = false },
            shape = RoundedCornerShape(16.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Cancel,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Stop Generation?",
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.5.sp
                    )
                }
            },
            text = {
                Text(
                    text = "Do you want to stop the model from outputting? The current generation will be stopped immediately.",
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        overlay.showStopConfirmDialog = false
                        viewModel.stopStreaming()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = "Stop Output",
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onError
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { overlay.showStopConfirmDialog = false }) {
                    Text(text = "Cancel", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
            }
        )
    }

    // Command Terminated Action Dialog (When user clicks Stop during command execution)
    terminatedToolDialogState?.let { (toolCall, msgId) ->
        var userFeedback by remember(toolCall.id) { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { viewModel.dismissTerminatedToolDialog() },
            shape = RoundedCornerShape(16.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Cancel,
                        contentDescription = null,
                        tint = com.example.gemini.theme.AppColors.danger,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Command Terminated",
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                }
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "You stopped the running command:",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = com.example.gemini.theme.AppColors.terminalBg,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "$ ${toolCall.command}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ClaudeTerracotta,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Explain why or give new instructions to AI (optional):",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = userFeedback,
                        onValueChange = { userFeedback = it },
                        placeholder = { Text("e.g. It was taking too long, please use grep or find a faster way...", fontSize = 12.5.sp) },
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp),
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                        shape = RoundedCornerShape(8.dp)
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.proceedAfterTermination(toolCall, msgId, userFeedback) },
                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(text = "Send to AI & Proceed", fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissTerminatedToolDialog() }) {
                    Text(text = "Stop Turn Here", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f), fontSize = 12.5.sp)
                }
            }
        )
    }
}

@Composable
private fun ToolsAndAttachmentsOverlay(
    viewModel: ChatViewModel,
    overlay: ChatScreenOverlayState,
    ctx: ChatOverlayContext,
    currentConv: com.example.gemini.domain.model.Conversation?
) {
    val context = LocalContext.current
    val selectedModelId by viewModel.selectedModelId.collectAsState()
    val thinkingPref by viewModel.thinkingPreference.collectAsState()
    val newChatAgent by viewModel.newChatAgent.collectAsState()
    val enabledAgents by viewModel.enabledAgents.collectAsState()

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.addAttachmentsFromUris(uris, context)
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.addAttachmentsFromUris(uris, context)
        }
    }

    var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        if (success) {
            pendingCameraUri?.let { uri ->
                viewModel.addAttachmentsFromUris(listOf(uri), context)
            }
        }
    }

    val launchCamera: () -> Unit = {
        try {
            val photoFile = File.createTempFile("camera_", ".jpg", context.cacheDir)
            val photoUri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                photoFile
            )
            pendingCameraUri = photoUri
            cameraLauncher.launch(photoUri)
        } catch (e: Exception) {
            android.util.Log.e("ChatScreen", "Failed to launch camera", e)
            Toast.makeText(context, "Could not open camera: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCamera()
        } else {
            Toast.makeText(context, "Camera permission is required to take photos", Toast.LENGTH_SHORT).show()
        }
    }

    // Termux Terminal Inspector Dialog
    if (overlay.showTerminalInspector) {
        TerminalInspectorDialog(
            authPreferences = viewModel.authPreferences,
            onDismiss = { overlay.showTerminalInspector = false }
        )
    }

    // Fully Working Local Terminal (Termux Shell with close button above)
    if (overlay.showLocalTerminalDialog) {
        if (ctx.isInFloatingWindow) {
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(100f),
                color = MaterialTheme.colorScheme.background
            ) {
                LocalTerminalContent(
                    onClose = { overlay.showLocalTerminalDialog = false }
                )
            }
        } else {
            LocalTerminalDialog(
                onDismiss = { overlay.showLocalTerminalDialog = false }
            )
        }
    }

    // Local Server Output & Logs Dialog
    if (overlay.showLocalServerOutputDialog) {
        com.example.gemini.ui.components.LocalServerOutputDialog(
            onDismiss = { overlay.showLocalServerOutputDialog = false }
        )
    }

    // Local Tools Setup & Progress Dialog
    if (overlay.showLocalToolsInstallDialog) {
        LocalToolsInstallDialog(
            authPreferences = viewModel.authPreferences,
            onOpenTerminal = ctx.onNavigateToTerminal,
            onDismiss = { overlay.showLocalToolsInstallDialog = false }
        )
    }

    // Guided New-User Setup Checklist Sheet
    if (overlay.showGuidedSetupSheet) {
        val setupToolsInstalled by viewModel.isLocalToolsInstalled.collectAsState(initial = false)
        val setupOpenCodeState by viewModel.openCodeBackend.state.collectAsState()
        val setupCodexState by viewModel.codexBackend.chatState.collectAsState()
        val setupGooseState by viewModel.gooseBackend.state.collectAsState()
        val setupApiKeyIds by viewModel.directApiBackend.prefs.configuredProviderIds.collectAsState()
        val setupAgyAuth by viewModel.agyAuthInfo.collectAsState()
        val setupVoiceKey by com.example.gemini.data.jarvis.JarvisPreferences.liveApiKey.state.collectAsState()
        com.example.gemini.ui.settings.GuidedSetupSheet(
            isLocalToolsInstalled = setupToolsInstalled,
            apiKeyConfigured = setupApiKeyIds.isNotEmpty(),
            expertReady = setupToolsInstalled && setupAgyAuth.isLoggedIn,
            intelligentReady = setupCodexState == com.example.gemini.data.agent.codex.CodexState.READY,
            auraFreeReady = setupOpenCodeState == com.example.gemini.data.agent.opencode.OpenCodeState.READY,
            gooseReady = setupGooseState == com.example.gemini.data.agent.cli.CliAgentState.READY,
            voiceKeySet = setupVoiceKey.isNotBlank(),
            onInstallCoreTools = { overlay.showLocalToolsInstallDialog = true },
            onOpenApiKeySettings = {
                overlay.openApiKeySettings = true
                overlay.showSettingsDialog = true
            },
            onOpenAgentsSettings = {
                overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.AGENTS
                overlay.showSettingsDialog = true
            },
            onOpenVoiceSettings = {
                overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.JARVIS
                overlay.showSettingsDialog = true
            },
            onDismiss = { overlay.showGuidedSetupSheet = false }
        )
    }

    // Raw Request Payload Inspector Dialog (Developer Mode)
    if (overlay.showRawPayloadDialog != null) {
        RawPayloadDialog(
            payloadJson = overlay.showRawPayloadDialog!!,
            onDismiss = { overlay.showRawPayloadDialog = null }
        )
    }

    val pendingAuraAction by com.example.gemini.data.skills.AuraSkillInstaller.pendingConfirmation.collectAsState()
    pendingAuraAction?.let { req ->
        AlertDialog(
            onDismissRequest = {
                com.example.gemini.data.skills.AuraSkillInstaller.resolveConfirmation(req.id, false)
            },
            title = {
                Text(req.title, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(req.summary, fontSize = 13.5.sp)
                    if (req.targetPaths.isNotEmpty()) {
                        Text(
                            req.targetPaths.joinToString("\n"),
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (req.preview.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        ) {
                            Text(
                                req.preview,
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 7,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth().padding(10.dp)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        com.example.gemini.data.skills.AuraSkillInstaller.resolveConfirmation(req.id, true)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta)
                ) {
                    Text("Approve & Save")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        com.example.gemini.data.skills.AuraSkillInstaller.resolveConfirmation(req.id, false)
                    }
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    // Attachment Selector Bottom Sheet
    if (overlay.showAttachmentSelector) {
        AttachmentSelectorBottomSheet(
            selectedModelId = selectedModelId,
            availableModels = ctx.enabledModels,
            onSelectModel = { modelId -> viewModel.selectModel(modelId) },
            thinkingPreference = thinkingPref,
            onPreferenceSelected = { pref -> viewModel.setThinkingPreference(pref) },
            onPickCamera = {
                if (androidx.core.content.ContextCompat.checkSelfPermission(
                        context,
                        android.Manifest.permission.CAMERA
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    launchCamera()
                } else {
                    cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
                }
            },
            onPickImage = { photoPickerLauncher.launch("image/*") },
            onPickFile = { filePickerLauncher.launch("*/*") },
            onPickFromFiles = { overlay.showAttachFromFiles = true },
            onDismiss = { overlay.showAttachmentSelector = false },
            agentKind = currentConv?.agent ?: newChatAgent,
            enabledAgents = enabledAgents,
            onSelectAgentTier = { targetAgent -> viewModel.switchAgentPreference(targetAgent) },
            onOpenFullModelPicker = if (ctx.isZcodeChat || ctx.isOpenCodeChat) {
                {
                    overlay.showAttachmentSelector = false
                    overlay.showModelSelector = true
                }
            } else null,
            isRefreshingModels = ctx.isRefreshingModels,
            onRefreshModels = {
                if (ctx.isOpenCodeChat) viewModel.openCodeBackend.refreshModels()
            }
        )
    }

    // Files on the agent's machine, attached by path (nothing is copied)
    if (overlay.showAttachFromFiles) {
        com.example.gemini.ui.files.FileExplorerDialog(
            stateKey = "chat_attach",
            title = "Attach files",
            onPickFiles = { picked ->
                overlay.showAttachFromFiles = false
                viewModel.addExplorerFiles(picked)
            },
            pickFilesLabel = "Attach",
            showClipboard = false,
            onDismiss = { overlay.showAttachFromFiles = false }
        )
    }

    // Chat Telemetry & Tokens Dialog (Developer Mode)
    if (overlay.showChatTelemetryDialog) {
        ChatTelemetryDialog(
            conversation = currentConv,
            messages = ctx.messages,
            onDismiss = { overlay.showChatTelemetryDialog = false }
        )
    }
}

@Composable
private fun DocumentsAndProjectsOverlay(
    viewModel: ChatViewModel,
    overlay: ChatScreenOverlayState,
    ctx: ChatOverlayContext,
    currentConv: com.example.gemini.domain.model.Conversation?
) {
    val scope = rememberCoroutineScope()
    val sharedConversationPreview by viewModel.sharedConversationPreview.collectAsState()
    val isSharedConversationLoading by viewModel.isSharedConversationLoading.collectAsState()
    val incomingMarkdownPreview by viewModel.incomingMarkdownPreview.collectAsState()
    val conversations by viewModel.conversations.collectAsState()
    val usedProjects by TermuxDaemonManager.projects.collectAsState()
    val cloudProjects by com.example.gemini.data.agent.agy.AgyCloud.projects.collectAsState()
    val cloudEnabled by com.example.gemini.data.agent.agy.AgyCloud.enabled.collectAsState()

    // Markdown Document Fullscreen Viewer Modal (.md files)
    overlay.activeMarkdownDoc?.let { (docPath, docContent) ->
        MarkdownDocViewerModal(
            filePath = docPath,
            content = docContent,
            onDismiss = { overlay.activeMarkdownDoc = null },
            onOpenInIde = { path ->
                overlay.activeMarkdownDoc = null
                scope.launch {
                    val content = try { File(path).readText() } catch (e: Exception) { docContent }
                    TermuxDaemonManager.openOrSelectTab(path, File(path).name, content)
                    ctx.onNavigateToIde()
                }
            }
        )
    }

    // External / Shared Incoming Markdown Document Viewer
    incomingMarkdownPreview?.let { (docPath, docContent) ->
        MarkdownDocViewerModal(
            filePath = docPath,
            content = docContent,
            onDismiss = { viewModel.dismissIncomingMarkdownPreview() },
            onOpenInIde = { path ->
                viewModel.dismissIncomingMarkdownPreview()
                scope.launch {
                    val content = try { File(path).readText() } catch (e: Exception) { docContent }
                    TermuxDaemonManager.openOrSelectTab(path, File(path).name, content)
                    ctx.onNavigateToIde()
                }
            }
        )
    }

    // Shared Conversation Viewer Modal (.antigem / .jsonl shared chats)
    sharedConversationPreview?.let { previewData ->
        SharedChatViewerModal(
            data = previewData,
            onDismiss = { viewModel.dismissSharedConversation() }
        )
    }

    if (isSharedConversationLoading) {
        SharedChatLoadingDialog(
            onCancel = { viewModel.cancelSharedConversationLoading() }
        )
    }

    // "Open with" sheet, archive contents and progress for tapped file paths
    com.example.gemini.ui.files.FileLinkOpenerHost(ctx.fileLinkOpener)

    // File Details & Quick Action Dialog (Long press / metadata)
    overlay.activeFileDetailsPath?.let { path ->
        FileDetailsDialog(
            filePath = path,
            onDismiss = { overlay.activeFileDetailsPath = null },
            onOpenInIde = { filePath ->
                overlay.activeFileDetailsPath = null
                ctx.fileLinkOpener.open(filePath)
            },
            onOpenWith = { filePath ->
                overlay.activeFileDetailsPath = null
                ctx.fileLinkOpener.openWith(filePath)
            },
            onOpenMarkdownViewer = { filePath ->
                overlay.activeFileDetailsPath = null
                scope.launch {
                    val content = try { File(filePath).readText() } catch (e: Exception) { IdeApiClient.readFile(filePath) ?: "" }
                    overlay.activeMarkdownDoc = filePath to content
                }
            }
        )
    }

    if (overlay.showProjectPickerDialog) {
        val currentConvPath = currentConv?.workspaceUri?.let { com.example.gemini.data.remote.HostFileUri.toPath(it).trimEnd('/') } ?: ""
        val activeProj = if (currentConvPath.isNotBlank()) {
            usedProjects.find { it.path == currentConvPath }
                ?: ProjectItem(com.example.gemini.data.remote.HostFileUri.name(currentConvPath).ifBlank { File(currentConvPath).name }, currentConvPath)
        } else null

        val cloudSelectedId by com.example.gemini.data.agent.agy.AgyCloud.selectedProjectId.collectAsState()
        val cloudError by com.example.gemini.data.agent.agy.AgyCloud.error.collectAsState()
        val chatCloudId = if (ctx.isAgyChat) currentConv?.cloudProjectId ?: cloudSelectedId else null
        val cloudPickerSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = if (!ctx.isAgyChat || !cloudEnabled) null else fun androidx.compose.foundation.lazy.LazyListScope.() {
            cloudProjectsSection(
                projects = cloudProjects,
                selectedId = chatCloudId,
                error = cloudError,
                onSelect = { id ->
                    viewModel.agyBackend.setNewChatCloudProject(id)
                    overlay.showProjectPickerDialog = false
                },
                onCreate = {
                    overlay.showProjectPickerDialog = false
                    overlay.showCloudCreate = true
                },
                onManage = {
                    overlay.showProjectPickerDialog = false
                    overlay.showCloudProjects = true
                }
            )
        }
        ProjectPickerDialog(
            projects = usedProjects,
            activeProject = if (chatCloudId != null) null else activeProj,
            onSelectProject = { proj ->
                if (ctx.isAgyChat) viewModel.agyBackend.setNewChatCloudProject(null)
                TermuxDaemonManager.setActiveProject(proj)
                viewModel.onProjectChanged(proj?.path ?: "")
                overlay.showProjectPickerDialog = false
            },
            // Antigravity chats can also run in Google's cloud (Remote Agents) with a cloud project's repos
            cloudSection = cloudPickerSection,
            cloudSelected = chatCloudId != null,
            onBrowseFolder = {
                overlay.showProjectPickerDialog = false
                overlay.showWorkspaceFolderBrowserDialog = true
            },
            onCloneRepo = {
                overlay.showProjectPickerDialog = false
                overlay.showGitCloneDialog = true
            },
            onRefresh = {
                scope.launch {
                    TermuxDaemonManager.loadProjects(conversations)
                }
            },
            onDismiss = { overlay.showProjectPickerDialog = false }
        )
    }

    if (overlay.showGitCloneDialog) {
        com.example.gemini.ui.components.GitCloneDialog(
            onCloned = { clonedProj ->
                overlay.showGitCloneDialog = false
                TermuxDaemonManager.setActiveProject(clonedProj)
                viewModel.onProjectChanged(clonedProj.path)
            },
            onDismiss = { overlay.showGitCloneDialog = false }
        )
    }

    if (overlay.showWorkspaceFolderBrowserDialog) {
        com.example.gemini.ui.files.FileExplorerDialog(
            stateKey = "chat_workspace",
            title = "Choose the chat's project folder",
            confirmLabel = "Use this folder",
            onConfirmFolder = { folder ->
                overlay.showWorkspaceFolderBrowserDialog = false
                val selectedProj = ProjectItem(File(folder).name.ifBlank { folder }, folder)
                TermuxDaemonManager.setActiveProject(selectedProj)
                viewModel.onProjectChanged(selectedProj.path)
            },
            onOpenedInIde = {
                overlay.showWorkspaceFolderBrowserDialog = false
                ctx.onNavigateToIde()
            },
            onProjectCreated = { created ->
                overlay.showWorkspaceFolderBrowserDialog = false
                TermuxDaemonManager.setActiveProject(created)
                viewModel.onProjectChanged(created.path)
            },
            onDismiss = { overlay.showWorkspaceFolderBrowserDialog = false }
        )
    }
}

@Composable
private fun BoxScope.FloatingOverlaysAndScreens(
    viewModel: ChatViewModel,
    overlay: ChatScreenOverlayState,
    ctx: ChatOverlayContext
) {
    val artifacts by viewModel.artifacts.collectAsState()
    val pcConnectEnabled by com.example.gemini.data.pc.PcConnect.enabled.collectAsState()

    // Right-side Artifacts Drawer Modal Overlay (Opened via topbar/message button, 0 gesture conflicts, standard LTR)
    AnimatedVisibility(
        visible = overlay.showArtifactsDrawer,
        enter = fadeIn(animationSpec = tween(220)),
        exit = fadeOut(animationSpec = tween(200)),
        modifier = Modifier
            .fillMaxSize()
            .zIndex(90000f)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { overlay.showArtifactsDrawer = false }
        ) {
            AnimatedVisibility(
                visible = overlay.showArtifactsDrawer,
                enter = slideInHorizontally(
                    initialOffsetX = { it },
                    animationSpec = tween(260, easing = FastOutSlowInEasing)
                ),
                exit = slideOutHorizontally(
                    targetOffsetX = { it },
                    animationSpec = tween(220, easing = FastOutSlowInEasing)
                ),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .fillMaxWidth(0.85f)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { /* Absorb clicks */ }
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 16.dp
                ) {
                    ArtifactsDrawerContent(
                        artifacts = artifacts,
                        onClose = { overlay.showArtifactsDrawer = false }
                    )
                }
            }
        }
    }

    // Bottom-Level Floating Toast Banner (Renders above all drawers, sidebar, dialogs, and scaffolds)
    AnimatedVisibility(
        visible = overlay.currentToast != null,
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .zIndex(99999f)
    ) {
        overlay.currentToast?.let { toast ->
            ChatToastBanner(
                toast = toast,
                onDismiss = { overlay.currentToast = null },
                modifier = Modifier
                    .navigationBarsPadding()
                    .windowInsetsPadding(WindowInsets.imeAnimationTarget)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            )
        }
    }

    // Bottom-Level SnackbarHost (Renders above all drawers, sidebar, dialogs, and scaffolds with Open button)
    SnackbarHost(
        hostState = overlay.snackbarHostState,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .windowInsetsPadding(WindowInsets.imeAnimationTarget)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .zIndex(99999f)
    ) { data ->
        Snackbar(
            snackbarData = data,
            shape = RoundedCornerShape(12.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
            actionColor = ClaudeTerracotta,
            actionContentColor = ClaudeTerracotta,
            dismissActionContentColor = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    // Network Inspector Dialog (DevTools from Settings)
    if (overlay.showNetworkInspectorDialog) {
        com.example.gemini.ui.components.NetworkInspectorDialog(
            onDismiss = { overlay.showNetworkInspectorDialog = false }
        )
    }

    // Floating theme picker is hidden (permanent Light Porcelain theme locked)

    if (overlay.showCustomizeScreen) {
        com.example.gemini.ui.customize.CustomizeScreen(
            onBack = { overlay.showCustomizeScreen = false },
            onOpenPersonality = {
                overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.JARVIS_PERSONALITY
                overlay.showSettingsDialog = true
            },
            onOpenMemory = {
                overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.JARVIS_CHAT
                overlay.claudeSettingsPage = com.example.gemini.ui.claude.ClaudeSettingsPage.MEMORY
                overlay.showSettingsDialog = true
            },
            onOpenPlugins = {
                overlay.showCustomizeScreen = false
                overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.MCP
                overlay.showSettingsDialog = true
            }
        )
    }

    if (overlay.showImagesGalleryScreen) {
        com.example.gemini.ui.gallery.ImagesGalleryScreen(
            messages = ctx.messages,
            onBack = { overlay.showImagesGalleryScreen = false }
        )
    }

    if (overlay.showAbilityScreen) {
        val enabledAgents by viewModel.enabledAgents.collectAsState()
        val mcpServers by viewModel.mcpServers.collectAsState()
        com.example.gemini.ui.ability.AbilityScreen(
            enabledAgents = enabledAgents,
            mcpServers = mcpServers,
            onBack = { overlay.showAbilityScreen = false },
            onOpenMcpSettings = { agent ->
                overlay.returnToAbility = true
                overlay.showAbilityScreen = false
                when (agent) {
                    com.example.gemini.domain.model.AgentKind.CLAUDE -> {
                        overlay.claudeSettingsPage = com.example.gemini.ui.claude.ClaudeSettingsPage.MCP
                        overlay.showSettingsDialog = true
                    }
                    com.example.gemini.domain.model.AgentKind.OPENCODE -> {
                        overlay.openCodeSettingsPage = com.example.gemini.ui.opencode.OpenCodeSettingsPage.MCP
                        overlay.showSettingsDialog = true
                    }
                    com.example.gemini.domain.model.AgentKind.CODEX -> {
                        overlay.codexSettingsPage = com.example.gemini.ui.codex.CodexSettingsPage.MCP
                        overlay.showSettingsDialog = true
                    }
                    com.example.gemini.domain.model.AgentKind.ZCODE -> {
                        overlay.zcodeSettingsPage = com.example.gemini.ui.zcode.ZcodeSettingsPage.MCP
                        overlay.showSettingsDialog = true
                    }
                    com.example.gemini.domain.model.AgentKind.DSH -> {
                        com.example.gemini.ui.dsh.openDshSettings(com.example.gemini.ui.dsh.DshSettingsPage.MCP)
                    }
                    else -> {
                        overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.MCP
                        overlay.showSettingsDialog = true
                    }
                }
            },
            onOpenSkillsSettings = { agent ->
                overlay.returnToAbility = true
                overlay.showAbilityScreen = false
                when (agent) {
                    com.example.gemini.domain.model.AgentKind.CLAUDE -> {
                        overlay.claudeSettingsPage = com.example.gemini.ui.claude.ClaudeSettingsPage.SKILLS
                        overlay.showSettingsDialog = true
                    }
                    com.example.gemini.domain.model.AgentKind.OPENCODE -> {
                        overlay.openCodeSettingsPage = com.example.gemini.ui.opencode.OpenCodeSettingsPage.SKILLS
                        overlay.showSettingsDialog = true
                    }
                    com.example.gemini.domain.model.AgentKind.CODEX -> {
                        overlay.codexSettingsPage = com.example.gemini.ui.codex.CodexSettingsPage.SKILLS
                        overlay.showSettingsDialog = true
                    }
                    com.example.gemini.domain.model.AgentKind.ZCODE -> {
                        overlay.zcodeSettingsPage = com.example.gemini.ui.zcode.ZcodeSettingsPage.SKILLS
                        overlay.showSettingsDialog = true
                    }
                    com.example.gemini.domain.model.AgentKind.DSH -> {
                        com.example.gemini.ui.dsh.openDshSettings(com.example.gemini.ui.dsh.DshSettingsPage.SKILLS)
                    }
                    else -> {
                        overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.SKILLS_PLUGINS
                        overlay.showSettingsDialog = true
                    }
                }
            },
            onOpenConnectorsSettings = {
                overlay.returnToAbility = true
                overlay.showAbilityScreen = false
                overlay.requestedSettingsSection = com.example.gemini.ui.settings.SettingsSection.CONNECTORS
                overlay.showSettingsDialog = true
            }
        )
    }
    if (pcConnectEnabled) com.example.gemini.ui.pc.PcUnreachablePrompt()
}

@Composable
private fun AuraPermissionGateDialog(
    req: com.example.gemini.data.permissions.AuraPermissionGate.Request,
    onAllow: () -> Unit,
    onDismiss: () -> Unit
) {
    val icon = when (req.type) {
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.ACCESSIBILITY -> Icons.Outlined.AccessibilityNew
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.NOTIFICATION_POLICY -> Icons.Outlined.DoNotDisturbOn
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.WRITE_SETTINGS -> Icons.Outlined.Tune
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.OVERLAY -> Icons.Outlined.Layers
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.BATTERY_OPTIMIZATION -> Icons.Outlined.BatterySaver
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.RECORD_AUDIO -> Icons.Outlined.Mic
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.CAMERA -> Icons.Outlined.CameraAlt
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.READ_CONTACTS -> Icons.Outlined.Contacts
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.CALL_PHONE,
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.READ_CALL_LOG -> Icons.Outlined.Phone
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.READ_SMS -> Icons.Outlined.MarkChatUnread
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.READ_CALENDAR -> Icons.Outlined.CalendarToday
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.READ_MEDIA_IMAGES -> Icons.Outlined.PhotoLibrary
        com.example.gemini.data.permissions.AuraPermissionGate.PermissionType.POST_NOTIFICATIONS -> Icons.Outlined.Notifications
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .widthIn(max = 336.dp),
            shape = RoundedCornerShape(22.dp),
            color = com.example.gemini.theme.AppColors.card,
            border = BorderStroke(1.dp, com.example.gemini.theme.AppColors.border),
            shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 12.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        modifier = Modifier.size(38.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = com.example.gemini.theme.AppColors.info.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, com.example.gemini.theme.AppColors.info.copy(alpha = 0.3f))
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = com.example.gemini.theme.AppColors.info,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = req.title,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = com.example.gemini.theme.AppColors.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Aura AI · Permission",
                            fontSize = 11.5.sp,
                            color = com.example.gemini.theme.AppColors.textSecondary,
                            maxLines = 1
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = req.message,
                    fontSize = 13.5.sp,
                    lineHeight = 19.sp,
                    color = com.example.gemini.theme.AppColors.textSecondary
                )
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = com.example.gemini.theme.AppColors.border)
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(100.dp),
                        color = com.example.gemini.theme.AppColors.fill
                    ) {
                        Text(
                            text = "Not now",
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = com.example.gemini.theme.AppColors.onBackground,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp)
                        )
                    }
                    Surface(
                        onClick = onAllow,
                        shape = RoundedCornerShape(100.dp),
                        color = Color(0xFF2563EB)
                    ) {
                        Text(
                            text = req.allowLabel,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 9.dp)
                        )
                    }
                }
            }
        }
    }
}
