package com.example.gemini

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.example.gemini.theme.GeminiTheme
import com.example.gemini.ui.chat.ChatScreen
import com.example.gemini.ui.browser.BrowserScreen
import com.example.gemini.ui.chat.ChatViewModel
import com.example.gemini.ui.chat.ChatViewModelHolder
import com.example.gemini.ui.components.hiddenWhileOffscreen
import com.example.gemini.ui.ide.IdeScreen

enum class AppViewMode {
    CHAT,
    IDE,
    TERMINAL,
    BROWSER,
    NOTES,
    FILES,
    RUN,
    TEAMS
}

private enum class OnboardingStep {
    INTRO,
    PERMISSIONS,
    SETUP,
    AGENTS
}

class MainActivity : SafeComponentActivity() {

    companion object {
        private var instanceRef: java.lang.ref.WeakReference<MainActivity>? = null

        val currentInstance: MainActivity?
            get() = instanceRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

        fun showToast(message: String) {
            com.example.gemini.ui.components.AppToastHelper.showToast(message)
        }
    }

    private val chatViewModel: ChatViewModel by lazy { ChatViewModelHolder.get(application) }

    /** The app text size this activity started with (Settings → Appearance → App text size), and the saved one then. */
    private var appFontScale = 1f
    private var appFontScaleSaved = 1f

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        appFontScaleSaved = com.example.gemini.theme.AppFontScale.read(newBase)
        appFontScale = com.example.gemini.theme.AppFontScale.applyTo(this, newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        instanceRef = java.lang.ref.WeakReference(this)
        runCatching { com.example.gemini.data.jarvis.JarvisPreferences.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "JarvisPreferences.init", it) }
        runCatching { com.example.gemini.data.jarvis.ShakeWakeDetector.sync(this) }
        runCatching { com.example.gemini.data.context.GlobalContext.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "GlobalContext.init", it) }
        com.example.gemini.data.remote.inspector.NetworkInspectorManager.isEnabled =
            chatViewModel.authPreferences.getNetworkInspectorEnabledSync()
        com.example.gemini.data.remote.inspector.NetworkInspectorManager.isFloatingBubbleEnabled =
            chatViewModel.authPreferences.getFloatingNetworkInspectorEnabledSync()

        try {
            android.webkit.WebView.enableSlowWholeDocumentDraw()
        } catch (_: Exception) {
        }
        // web data in a spare folder because an old Aura process is stuck closing: says so once
        runCatching { com.example.gemini.ui.browser.WebViewDataDir.noticeIfSpare(this) }

        if (com.example.gemini.ui.components.PermissionUtils.hasNotificationPermission(this)) {
            runCatching { com.example.gemini.data.service.TermuxService.start(this) }
                .onFailure { CrashLogger.recordNonFatal(this, "TermuxService.start", it) }
        }
        // Start the local bridge as soon as the app's foreground process is available. Notification access controls
        // the persistent wake-lock service, but should not block the initial server launch.
        runCatching { com.example.gemini.data.local.LocalServerManager.autoStartOnAppLaunch(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "LocalServerManager.autoStartOnAppLaunch", it) }
        runCatching { com.example.gemini.data.daemon.TermuxDaemonManager.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "TermuxDaemonManager.init", it) }
        runCatching { com.example.gemini.ui.browser.BrowserSessionManager.instance.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "BrowserSessionManager.init", it) }
        runCatching { com.example.gemini.data.local.LocalTerminalBridge.instance.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "LocalTerminalBridge.init", it) }
        runCatching { com.example.gemini.data.notes.NotesRepository.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "NotesRepository.init", it) }
        runCatching { com.example.gemini.data.files.ExplorerPrefs.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "ExplorerPrefs.init", it) }
        // temporary video / attachment / share copies left from earlier runs
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.example.gemini.data.files.CacheJanitor.trimAll(applicationContext, force = true) }
            runCatching {
                com.example.gemini.data.local.TermuxPrefixRepair.repairTermuxPrefixIfNeeded(
                    context = applicationContext,
                    force = false,
                    allowPackageReinstall = true
                )
            }.onFailure { CrashLogger.recordNonFatal(applicationContext, "TermuxPrefixRepair.startup", it) }
        }
        runCatching { com.example.gemini.data.remote.AndroidLocalBridgeServer.instance.start(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "AndroidLocalBridgeServer.start", it) }
        runCatching { com.example.gemini.data.jarvis.JarvisController.attach(application, chatViewModel) }
            .onFailure { CrashLogger.recordNonFatal(this, "JarvisController.attach", it) }
        runCatching { com.example.gemini.data.teams.TeamCore.attach(application, chatViewModel) }
            .onFailure { CrashLogger.recordNonFatal(this, "TeamCore.attach", it) }
        runCatching { com.example.gemini.data.live.AuraLiveVoiceManager.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "AuraLiveVoiceManager.init", it) }
        runCatching { com.example.gemini.data.live.ChatContextBridge.attach(chatViewModel) }
            .onFailure { CrashLogger.recordNonFatal(this, "ChatContextBridge.attach", it) }
        runCatching { com.example.gemini.data.agent.ChatCompletionMonitor.start(application, chatViewModel) }
            .onFailure { CrashLogger.recordNonFatal(this, "ChatCompletionMonitor.start", it) }
        runCatching { com.example.gemini.data.attention.AgentNotifier.start(application, chatViewModel) }
            .onFailure { CrashLogger.recordNonFatal(this, "AgentNotifier.start", it) }
        runCatching { com.example.gemini.data.memory.MemorySync.start(chatViewModel) }
            .onFailure { CrashLogger.recordNonFatal(this, "MemorySync.start", it) }
        handleIncomingFileIntent(intent)
        handleJarvisIntent(intent)
        handleVoiceCallIntent(intent)
        com.example.gemini.data.media.YouTubeMediaSessionManager.handleNotificationIntent(intent)
        if (savedInstanceState == null) {
            runCatching { com.example.gemini.data.homescreen.HomeRouter.handle(this, chatViewModel, intent) }
                .onFailure { CrashLogger.recordNonFatal(this, "HomeRouter.handle", it) }
        }
        runCatching { com.example.gemini.data.homescreen.HomeSnapshot.start(application, chatViewModel) }
            .onFailure { CrashLogger.recordNonFatal(this, "HomeSnapshot.start", it) }
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.example.gemini.data.homescreen.HomeLinks.resignOnce(applicationContext) }
        }
        runCatching { com.example.gemini.ui.homescreen.HomeWidgets.publishPreviews(this) }
        runCatching { com.example.gemini.ui.homescreen.HomeWidgets.redrawOncePerVersion(this) }
        lifecycle.addObserver(androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> {
                    com.example.gemini.data.voice.VoiceCallLauncher.setAppVisible(true)
                    com.example.gemini.data.attention.AttentionHub.setAppVisible(true)
                }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    com.example.gemini.data.voice.VoiceCallLauncher.setAppVisible(false)
                    com.example.gemini.data.attention.AttentionHub.setAppVisible(false)
                }
                else -> Unit
            }
        })
        runCatching { com.example.gemini.data.voice.AgyVoicePreferences.init(this) }
        runCatching { com.example.gemini.data.voice.VoiceCallLauncher.publishShortcut(this) }
        runCatching { com.example.gemini.ui.visi.VisiCompanionPrefs.init(this) }
        runCatching { com.example.gemini.ui.visi.VisiCompanionOverlay.attach(this) }
        // Smart Advanced calling runs inside Live Voice Mode; never mount a separate call bubble while it is active.
        if (!com.example.gemini.data.live.AuraLiveVoiceManager.isLive()) {
            runCatching { com.example.gemini.ui.voice.AgyVoiceBubble.attach(this) }
        }

        setContent {
            val useDarkTheme = com.example.gemini.theme.resolveAppDarkTheme()

            val requestedMode by chatViewModel.requestedViewMode.collectAsState()
            val initialViewMode = remember {
                when (chatViewModel.requestedViewMode.value) {
                    "IDE" -> AppViewMode.IDE
                    "TERMINAL" -> AppViewMode.TERMINAL
                    "BROWSER" -> AppViewMode.BROWSER
                    "NOTES" -> AppViewMode.NOTES
                    "FILES" -> AppViewMode.FILES
                    "RUN" -> AppViewMode.RUN
                    "TEAMS" -> AppViewMode.TEAMS
                    else -> AppViewMode.CHAT
                }
            }
            var currentViewMode by remember { mutableStateOf(initialViewMode) }
            var previousViewMode by remember { mutableStateOf(AppViewMode.CHAT) }

            LaunchedEffect(currentViewMode) {
                if (currentViewMode == AppViewMode.BROWSER) {
                    com.example.gemini.ui.browser.FloatingBrowserState.onEnteredFullScreenBrowser()
                }
            }

            LaunchedEffect(requestedMode) {
                requestedMode?.let { mode ->
                    when (mode) {
                        "IDE" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.IDE
                        }

                        "CHAT" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.CHAT
                        }

                        "TERMINAL" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.TERMINAL
                        }

                        "BROWSER" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.BROWSER
                        }

                        "NOTES" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.NOTES
                        }

                        "FILES" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.FILES
                        }

                        "RUN" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.RUN
                        }

                        "TEAMS" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.TEAMS
                        }
                    }
                    chatViewModel.consumeRequestedViewMode()
                }
            }

            val floatingSwitcherOrientation by chatViewModel.floatingSwitcherOrientation.collectAsState()
            val floatingSwitcherItems by chatViewModel.floatingSwitcherItems.collectAsState()
            val floatingSwitcherAutoCollapseSec by chatViewModel.floatingSwitcherAutoCollapseSec.collectAsState()
            val floatingSwitcherPosX by chatViewModel.floatingSwitcherPosX.collectAsState()
            val floatingSwitcherPosY by chatViewModel.floatingSwitcherPosY.collectAsState()
            val isFloatingDiagnosticsEnabled by chatViewModel.isFloatingDiagnosticsEnabled.collectAsState()
            val isNetworkInspectorEnabled by chatViewModel.isNetworkInspectorEnabled.collectAsState()
            val isFloatingNetworkInspectorEnabled by chatViewModel.isFloatingNetworkInspectorEnabled.collectAsState()
            var showNetworkInspectorDialog by remember { mutableStateOf(false) }

            var pendingUpdateInfo by remember { mutableStateOf<com.example.gemini.data.updater.AppUpdateInfo?>(null) }
            val updateManager = remember { com.example.gemini.data.updater.AppUpdateManager(this@MainActivity) }
            val settingsResetNotice by com.example.gemini.data.preferences.AuthPreferences.settingsResetNotice.collectAsState()
            val prefsForNotice = remember { com.example.gemini.data.preferences.AuthPreferences(applicationContext) }

            LaunchedEffect(Unit) {
                updateManager.checkForUpdates().onSuccess { info ->
                    pendingUpdateInfo = info
                }
            }

            LaunchedEffect(isFloatingDiagnosticsEnabled) {
                if (isFloatingDiagnosticsEnabled) {
                    com.example.gemini.data.remote.core.AntiGemLiveDiagnostics.start()
                } else {
                    com.example.gemini.data.remote.core.AntiGemLiveDiagnostics.stop()
                }
            }

            // Jarvis (voice mode) needs to know which screen the user is on
            LaunchedEffect(currentViewMode) {
                com.example.gemini.data.jarvis.JarvisController.screen.value = currentViewMode.name.lowercase()
            }

            val context = androidx.compose.ui.platform.LocalContext.current
            val view = androidx.compose.ui.platform.LocalView.current
            DisposableEffect(currentViewMode, useDarkTheme) {
                val window = (context as? android.app.Activity)?.window
                if (window != null && !view.isInEditMode) {
                    val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, view)
                    if (currentViewMode == AppViewMode.TERMINAL) {
                        window.statusBarColor = android.graphics.Color.TRANSPARENT
                        window.navigationBarColor = android.graphics.Color.TRANSPARENT
                        insetsController.isAppearanceLightStatusBars = false
                        insetsController.isAppearanceLightNavigationBars = false
                    } else {
                        // GeminiTheme owns the animated navigation-bar colour and window background.
                        // Only the icon polarity stays here so Terminal can override it and restore after.
                        window.statusBarColor = android.graphics.Color.TRANSPARENT
                        insetsController.isAppearanceLightStatusBars = !useDarkTheme
                        insetsController.isAppearanceLightNavigationBars = !useDarkTheme
                    }
                }
                onDispose {}
            }

            var showIntroScreen by androidx.compose.runtime.saveable.rememberSaveable {
                mutableStateOf(!chatViewModel.authPreferences.getIntroSeenSync())
            }
            var showPermissionsDialog by androidx.compose.runtime.saveable.rememberSaveable {
                mutableStateOf(!com.example.gemini.ui.components.PermissionUtils.hasNotificationPermission(context))
            }

            var isInstalledState by remember {
                mutableStateOf(
                    com.example.gemini.data.local.LocalEnvironmentManager.isInstalled(
                        context
                    )
                )
            }
            var hasSkippedInstaller by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

            // Remote mode runs everything on the server: nothing to install on the phone
            val showFullScreenInstaller = !isInstalledState && !hasSkippedInstaller &&
                !com.example.gemini.data.preferences.AuthPreferences.currentRemoteMode

            val hasChosenAgents by chatViewModel.hasChosenAgents.collectAsState()
            val onboardingStep: OnboardingStep? = when {
                showIntroScreen -> OnboardingStep.INTRO
                showPermissionsDialog -> OnboardingStep.PERMISSIONS
                showFullScreenInstaller -> OnboardingStep.SETUP
                !hasChosenAgents -> OnboardingStep.AGENTS
                else -> null
            }

            val talkBackOnRoot = com.example.gemini.ui.components.rememberTalkBackOn()
            CompositionLocalProvider(
                com.example.gemini.theme.LocalAppFontScale provides appFontScale,
                com.example.gemini.ui.components.LocalTalkBackOn provides talkBackOnRoot
            ) {
            GeminiTheme(darkTheme = useDarkTheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (onboardingStep != null) {
                        val isAgentsStep = onboardingStep == OnboardingStep.AGENTS
                        val onboardingColors = com.example.gemini.theme.onboardingPalette(if (isAgentsStep) false else useDarkTheme)
                        val containerBg = if (isAgentsStep) com.example.gemini.ui.agents.PickAgentsSpec.ScreenColor else onboardingColors.surface
                        // Keep status & navigation bars transparent with dark icons throughout onboarding
                        SideEffect {
                            val window = (context as? android.app.Activity)?.window
                            if (window != null && !view.isInEditMode) {
                                window.statusBarColor = android.graphics.Color.TRANSPARENT
                                window.navigationBarColor = android.graphics.Color.TRANSPARENT
                                val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, view)
                                insetsController.isAppearanceLightStatusBars = if (isAgentsStep) true else !useDarkTheme
                                insetsController.isAppearanceLightNavigationBars = if (isAgentsStep) true else !useDarkTheme
                            }
                        }

                        // Hoist backdrop state outside AnimatedContent so circles and dotted curves never jump on crossfade
                        val backdropState = com.example.gemini.ui.components.rememberAuraBackdropState()

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(containerBg)
                        ) {
                            com.example.gemini.ui.components.AuraBackdrop(
                                state = backdropState,
                                isDark = if (isAgentsStep) false else useDarkTheme,
                                colorful = isAgentsStep
                            )

                            AnimatedContent(
                                targetState = onboardingStep,
                                transitionSpec = {
                                    fadeIn(tween(durationMillis = 300)) togetherWith fadeOut(tween(durationMillis = 300))
                                },
                                label = "onboardingStepTransition"
                            ) { step ->
                                when (step) {
                                    OnboardingStep.INTRO -> {
                                        com.example.gemini.ui.onboarding.IntroSplashScreen(
                                            showBackdrop = false,
                                            isDark = useDarkTheme,
                                            onFinished = {
                                                chatViewModel.authPreferences.setIntroSeenSync(true)
                                                showIntroScreen = false
                                                showPermissionsDialog = true
                                            }
                                        )
                                    }

                                    OnboardingStep.PERMISSIONS -> {
                                        com.example.gemini.ui.components.AppPermissionsDialog(
                                            showBackdrop = false,
                                            isDark = useDarkTheme,
                                            onDismissOrCompleted = {
                                                showPermissionsDialog = false
                                                com.example.gemini.data.service.TermuxService.start(context)
                                                com.example.gemini.data.local.LocalServerManager.autoStartOnAppLaunch(context)
                                            }
                                        )
                                    }

                                    OnboardingStep.SETUP -> {
                                        BackHandler {
                                            hasSkippedInstaller = true
                                        }
                                        com.example.gemini.ui.settings.FullScreenLocalToolsInstaller(
                                            authPreferences = chatViewModel.authPreferences,
                                            showBackdrop = false,
                                            isDark = useDarkTheme,
                                            onSkip = { hasSkippedInstaller = true },
                                            onComplete = {
                                                isInstalledState = true
                                                hasSkippedInstaller = true
                                                // before the first agent choice the server waits (the choice screen starts it)
                                                if (com.example.gemini.data.local.LocalServerManager.hasServerScript(context)) {
                                                    com.example.gemini.data.local.LocalServerManager.startServer(
                                                        context,
                                                        forceRestart = false
                                                    )
                                                }
                                            }
                                        )
                                    }

                                    OnboardingStep.AGENTS -> {
                                        com.example.gemini.ui.agents.PickAgentsScreen(
                                            initialSelection = remember { chatViewModel.readSavedAgentSelectionOrEmpty() },
                                            showBackdrop = false,
                                            onContinue = { picked ->
                                                chatViewModel.applyAgents(picked, preserveLegacyClaudeIfSaved = true)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        var lastBackPressTime by remember { mutableStateOf(0L) }
                        BackHandler(enabled = currentViewMode == AppViewMode.CHAT) {
                            val currentTime = System.currentTimeMillis()
                            if (currentTime - lastBackPressTime < 2000L) {
                                (context as? android.app.Activity)?.finish()
                            } else {
                                lastBackPressTime = currentTime
                                android.widget.Toast.makeText(
                                    context,
                                    "Press back again to exit",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }
                        }

                        BackHandler(enabled = currentViewMode != AppViewMode.CHAT && currentViewMode != AppViewMode.BROWSER) {
                            currentViewMode =
                                if (previousViewMode != currentViewMode && previousViewMode != AppViewMode.BROWSER) previousViewMode else AppViewMode.CHAT
                        }

                        val terminalSessions by com.example.gemini.data.local.LocalTerminalManager.sessions.collectAsState()
                        var hasEverOpenedTerminal by remember { mutableStateOf(false) }
                        if (currentViewMode == AppViewMode.TERMINAL) {
                            hasEverOpenedTerminal = true
                        }

                        val focusCoordinator = remember { com.example.gemini.ui.components.AppFocusCoordinator() }
                        val density = androidx.compose.ui.platform.LocalDensity.current
                        val imeInsets = androidx.compose.foundation.layout.WindowInsets.ime

                        var previousModeForFocus by remember { mutableStateOf(currentViewMode) }

                        LaunchedEffect(currentViewMode) {
                            com.example.gemini.data.live.ChatContextBridge.syncViewModeFromUi(currentViewMode.name)
                            if (previousModeForFocus != currentViewMode) {
                                if (previousModeForFocus == AppViewMode.BROWSER) {
                                    // WebView can keep the IME open even after Compose leaves Browser view
                                    runCatching {
                                        com.example.gemini.ui.browser.BrowserSessionManager.instance.getActiveTab()?.webView?.clearFocus()
                                        val act = context as? android.app.Activity
                                        val decor = act?.window?.decorView
                                        if (act != null && decor != null) {
                                            androidx.core.view.WindowInsetsControllerCompat(act.window, decor)
                                                .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
                                            val imm = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                                            imm?.hideSoftInputFromWindow(decor.windowToken, 0)
                                        }
                                    }
                                }
                                val isKeyboardOpen = imeInsets.getBottom(density) > 0
                                focusCoordinator.onScreenLeaving(previousModeForFocus, isKeyboardOpen)
                                focusCoordinator.onScreenEntering(currentViewMode, isKeyboardOpen)
                                previousModeForFocus = currentViewMode
                            }
                        }

                        CompositionLocalProvider(
                            com.example.gemini.ui.components.LocalAppFocusCoordinator provides focusCoordinator
                        ) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                // Persistent Chat Screen (Never destroyed on toggle)
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.CHAT
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else -20000f
                                        }
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.CHAT)
                                ) {
                                    ChatScreen(
                                        viewModel = chatViewModel,
                                        isScreenVisible = currentViewMode == AppViewMode.CHAT,
                                        onNavigateToIde = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.IDE
                                        },
                                        onNavigateToTerminal = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TERMINAL
                                        },
                                        onNavigateToBrowser = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.BROWSER
                                        },
                                        onNavigateToNotes = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.NOTES
                                        },
                                        onNavigateToFiles = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.FILES
                                        }
                                    )
                                }

                                // Persistent IDE Screen (Retains open tabs, daemon connection & state)
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.IDE
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.IDE)
                                ) {
                                    IdeScreen(
                                        viewModel = chatViewModel,
                                        isVisible = currentViewMode == AppViewMode.IDE,
                                        onNavigateToChat = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.CHAT
                                        },
                                        onExecuteRunCommand = { cmd ->
                                            // Connect with terminal / chat execution
                                        },
                                        onNavigateToTerminal = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TERMINAL
                                        },
                                        onNavigateToBrowser = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.BROWSER
                                        }
                                    )
                                }

                                // Persistent Terminal Screen (Retains terminal tmux sessions & state)
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.TERMINAL
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.TERMINAL)
                                ) {
                                    if (currentViewMode == AppViewMode.TERMINAL || (hasEverOpenedTerminal && terminalSessions.isNotEmpty())) {
                                        com.example.gemini.ui.components.LocalTerminalContent(
                                            onClose = {
                                                currentViewMode =
                                                    if (previousViewMode == AppViewMode.TERMINAL) AppViewMode.CHAT else previousViewMode
                                            }
                                        )
                                    }
                                }

                                // Persistent Web Preview Browser Screen (Retains open tabs, WebViews, state & navigation)
                                val openBrowserReq by com.example.gemini.data.media.YouTubeMediaSessionManager.openBrowserRequest.collectAsState()
                                LaunchedEffect(openBrowserReq) {
                                    if (openBrowserReq > 0L && currentViewMode != AppViewMode.BROWSER) {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.BROWSER
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.BROWSER
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.BROWSER)
                                ) {
                                    BrowserScreen(
                                        isVisible = currentViewMode == AppViewMode.BROWSER,
                                        onClose = {
                                            currentViewMode =
                                                if (previousViewMode == AppViewMode.BROWSER) AppViewMode.CHAT else previousViewMode
                                        }
                                    )
                                }

                                // Persistent Notes Screen (Notes & to-do lists; open note and scroll survive switching away)
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.NOTES
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.NOTES)
                                ) {
                                    com.example.gemini.ui.notes.NotesScreen(
                                        isVisible = currentViewMode == AppViewMode.NOTES,
                                        onClose = {
                                            currentViewMode =
                                                if (previousViewMode == AppViewMode.NOTES) AppViewMode.CHAT else previousViewMode
                                        }
                                    )
                                }

                                // Persistent Files Screen (file explorer: folder, history and clipboard survive switching away)
                                var hasEverOpenedFiles by remember { mutableStateOf(false) }
                                if (currentViewMode == AppViewMode.FILES) hasEverOpenedFiles = true
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.FILES
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.FILES)
                                ) {
                                    if (hasEverOpenedFiles) {
                                        com.example.gemini.ui.files.FileExplorer(
                                            stateKey = "screen",
                                            isVisible = currentViewMode == AppViewMode.FILES,
                                            onClose = {
                                                currentViewMode =
                                                    if (previousViewMode == AppViewMode.FILES) AppViewMode.CHAT else previousViewMode
                                            },
                                            onOpenedInIde = {
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.IDE
                                            },
                                            onOpenFolderInIde = { folder ->
                                                com.example.gemini.data.files.IdeFileLauncher.openFolderAsProject(folder)
                                                chatViewModel.onProjectChanged(folder)
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.IDE
                                            },
                                            onProjectCreated = { proj ->
                                                com.example.gemini.data.daemon.TermuxDaemonManager.setActiveProject(proj)
                                                chatViewModel.onProjectChanged(proj.path)
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.IDE
                                            }
                                        )
                                    }
                                }

                                // Persistent Run Screen (a folder's commands and their live output; runs keep going on other screens)
                                var hasEverOpenedRun by remember { mutableStateOf(false) }
                                if (currentViewMode == AppViewMode.RUN) hasEverOpenedRun = true
                                LaunchedEffect(currentViewMode) {
                                    com.example.gemini.data.run.RunPanel.setVisible(currentViewMode == AppViewMode.RUN)
                                }
                                LaunchedEffect(Unit) {
                                    com.example.gemini.data.run.RunPanel.openRequests.collect {
                                        if (currentViewMode != AppViewMode.RUN) {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.RUN
                                        }
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.RUN
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.RUN)
                                ) {
                                    if (hasEverOpenedRun) {
                                        com.example.gemini.ui.run.RunScreen(
                                            isVisible = currentViewMode == AppViewMode.RUN,
                                            onClose = {
                                                currentViewMode =
                                                    if (previousViewMode == AppViewMode.RUN) AppViewMode.CHAT else previousViewMode
                                            },
                                            onSendToChat = {
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.CHAT
                                            }
                                        )
                                    }
                                }

                                // Persistent Teams Screen
                                var hasEverOpenedTeams by remember { mutableStateOf(false) }
                                if (currentViewMode == AppViewMode.TEAMS) hasEverOpenedTeams = true
                                val teamsWanted by com.example.gemini.ui.teams.TeamsNav.pageWanted.collectAsState()
                                LaunchedEffect(teamsWanted) {
                                    if (teamsWanted) {
                                        if (currentViewMode != AppViewMode.TEAMS) {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TEAMS
                                        }
                                        com.example.gemini.ui.teams.TeamsNav.pageShown()
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.TEAMS
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.TEAMS)
                                ) {
                                    if (hasEverOpenedTeams) {
                                        com.example.gemini.ui.teams.TeamsScreen(
                                            vm = chatViewModel,
                                            isVisible = currentViewMode == AppViewMode.TEAMS,
                                            onClose = {
                                                currentViewMode =
                                                    if (previousViewMode == AppViewMode.TEAMS) AppViewMode.CHAT else previousViewMode
                                            },
                                            onShowChat = {
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.CHAT
                                            }
                                        )
                                    }
                                }

                                // Floating App Switcher Across Whole App (always on; renders on top of Chat, IDE, Terminal, Browser)
                                // Its Terminal needs a shell: SSH, server mode, or the local Linux tools (turned on here when
                                // installed but off); without any, it offers to install the Linux tools instead.
                                val switcherUseSsh by chatViewModel.useSshTerminal.collectAsState(initial = false)
                                val switcherToolsInstalled by chatViewModel.isLocalToolsInstalled.collectAsState(initial = false)
                                val switcherToolsEnabled by chatViewModel.isLocalToolsEnabled.collectAsState(initial = false)
                                var showSwitcherToolsInstall by remember { mutableStateOf(false) }
                                val openTerminalFromSwitcher: () -> Unit = {
                                    val ready = switcherUseSsh ||
                                        com.example.gemini.data.preferences.AuthPreferences.currentRemoteMode ||
                                        (switcherToolsInstalled && switcherToolsEnabled)
                                    when {
                                        ready -> {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TERMINAL
                                        }
                                        switcherToolsInstalled -> {
                                            chatViewModel.setLocalToolsEnabled(true)
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TERMINAL
                                        }
                                        else -> showSwitcherToolsInstall = true
                                    }
                                }
                                // Double-tap "back" target: the screen shown just before the current one, however we
                                // got here (switcher, close buttons, other in-app navigation). Tracked separately from
                                // previousViewMode because the close handlers don't update that.
                                var switcherBackTarget by remember { mutableStateOf<AppViewMode?>(null) }
                                var switcherLastSeenMode by remember { mutableStateOf(currentViewMode) }
                                LaunchedEffect(currentViewMode) {
                                    if (currentViewMode != switcherLastSeenMode) {
                                        switcherBackTarget = switcherLastSeenMode
                                        switcherLastSeenMode = currentViewMode
                                    }
                                }
                                if (showSwitcherToolsInstall) {
                                    com.example.gemini.ui.settings.LocalToolsInstallDialog(
                                        authPreferences = chatViewModel.authPreferences,
                                        onOpenTerminal = {
                                            showSwitcherToolsInstall = false
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TERMINAL
                                        },
                                        onDismiss = { showSwitcherToolsInstall = false }
                                    )
                                }

                                // Commands running bubble host (tap -> Run screen)
                                com.example.gemini.ui.run.RunBubbleHost(isRunScreen = currentViewMode == AppViewMode.RUN)

                                // the built-in video player, full screen (from chat videos, tapped paths and Files)
                                com.example.gemini.ui.components.FullscreenVideoHost()

                                // Files shared or opened from other apps: ask what to do (open in the editor, save to a folder)
                                val incomingFiles by com.example.gemini.data.files.IncomingShare.pending.collectAsState()
                                val shareScope = rememberCoroutineScope()
                                incomingFiles?.let { items ->
                                    com.example.gemini.ui.files.IncomingShareDialog(
                                        items = items,
                                        onOpenInEditor = { item -> openIncomingInEditor(item) },
                                        onPreviewMarkdown = { item -> item.uri?.let { chatViewModel.loadMarkdownFromUri(context, it) } },
                                        onOpenSavedInIde = { path, name, size ->
                                            shareScope.launch {
                                                when (val r = com.example.gemini.data.files.IdeFileLauncher.open(path, name, size)) {
                                                    is com.example.gemini.data.files.IdeFileLauncher.Outcome.Opened -> {
                                                        previousViewMode = currentViewMode
                                                        currentViewMode = AppViewMode.IDE
                                                    }
                                                    is com.example.gemini.data.files.IdeFileLauncher.Outcome.Failed ->
                                                        com.example.gemini.ui.components.AppToastHelper.showToast(r.message, com.example.gemini.ui.components.ChatToastType.ERROR)
                                                    is com.example.gemini.data.files.IdeFileLauncher.Outcome.NeedsConfirm -> {
                                                        com.example.gemini.data.files.ExplorerNav.open("screen", path.substringBeforeLast('/'))
                                                        previousViewMode = currentViewMode
                                                        currentViewMode = AppViewMode.FILES
                                                    }
                                                }
                                            }
                                        },
                                        onShowInFiles = { folder ->
                                            com.example.gemini.data.files.ExplorerNav.open("screen", folder)
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.FILES
                                        },
                                        onDismiss = { com.example.gemini.data.files.IncomingShare.clear() }
                                    )
                                }

                                // Floating Video Player Overlay for active background/in-app playback controls
                                com.example.gemini.ui.components.FloatingVideoPlayerOverlay()

                                // Clean Floating "Small Window" Browser Overlay across Chat/Voice/other screens
                                com.example.gemini.ui.browser.FloatingBrowserOverlay(
                                    isFullBrowserVisible = currentViewMode == AppViewMode.BROWSER,
                                    onExpandFullScreen = {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.BROWSER
                                    }
                                )

                                // Jarvis: voice orb (only when Jarvis is turned on in Settings)
                                com.example.gemini.ui.jarvis.JarvisOverlay()

                                // User-only confirmation prompts & home-screen shortcut icon dialog
                                com.example.gemini.ui.components.UserConfirmHost()
                                com.example.gemini.ui.homescreen.ShortcutIconHost(fallback = true)

                                // Developer options -> CPU & processes (nothing at all while it is off)
                                if (com.example.gemini.data.debug.PerfMeter.enabled) {
                                    com.example.gemini.ui.components.PerfMeterOverlay()
                                }

                                // Real-time floating live diagnostics overlay (JVM Threads, OkHttp queues, connections, lag)
                                if (isFloatingDiagnosticsEnabled) {
                                    com.example.gemini.ui.components.FloatingDiagnosticsOverlay(
                                        onDismiss = {
                                            chatViewModel.setFloatingDiagnosticsEnabled(false)
                                        }
                                    )
                                }

                                // Floating Network Inspector Bubble (In-app draggable bubble across all screens)
                                if (isNetworkInspectorEnabled && isFloatingNetworkInspectorEnabled) {
                                    com.example.gemini.ui.components.FloatingNetworkInspectorBubble(
                                        onClick = { showNetworkInspectorDialog = true }
                                    )
                                }

                                // Global Network Inspector Dialog
                                if (showNetworkInspectorDialog) {
                                    com.example.gemini.ui.components.NetworkInspectorDialog(
                                        onDismiss = { showNetworkInspectorDialog = false }
                                    )
                                }

                                // Centralized In-App Update Dialog
                                pendingUpdateInfo?.let { updateInfo ->
                                    com.example.gemini.ui.updater.AppUpdateDialog(
                                        updateInfo = updateInfo,
                                        onDismiss = { pendingUpdateInfo = null }
                                    )
                                }

                                if (settingsResetNotice && pendingUpdateInfo == null && !showNetworkInspectorDialog) {
                                    com.example.gemini.ui.components.SettingsResetNoticeDialog(
                                        onDismiss = { prefsForNotice.dismissSettingsResetNotice() }
                                    )
                                }

                                // Visi full-body roaming companion (Chat page only in-app; background overlay handles other apps)
                                val visiIsStreaming by chatViewModel.isStreaming.collectAsState()
                                val visiIsWorking by chatViewModel.isCurrentChatActivelyRunning.collectAsState()
                                val visiMessages by chatViewModel.messages.collectAsState()
                                val visiLatestAssistantText = remember(visiMessages) {
                                    visiMessages.lastOrNull { it.role == com.example.gemini.domain.model.MessageRole.ASSISTANT && it.content.isNotBlank() }?.content
                                }
                                com.example.gemini.ui.visi.VisiChatCompanionLayer(
                                    isOnChatViewMode = currentViewMode == AppViewMode.CHAT,
                                    isStreaming = visiIsStreaming,
                                    isWorking = visiIsWorking && !visiIsStreaming,
                                    latestAssistantText = visiLatestAssistantText
                                )

                                // Another chat needs you or has finished: a small banner at the top
                                com.example.gemini.ui.attention.AttentionBanner()
                            }
                        }
                    }
                }
            }
            }
        }
        // Guards Android's copy/paste bar bug (crash in LocalFloatingToolbarPopup)
        com.example.gemini.ui.components.SafeActionModeLayout.wrapContent(this)
    }


    override fun onResume() {
        super.onResume()
        instanceRef = java.lang.ref.WeakReference(this)
        if (com.example.gemini.theme.AppFontScale.read(this) != appFontScaleSaved) {
            recreate()
            return
        }
        com.example.gemini.data.live.ChatContextBridge.isMainActivityResumed = true
        runCatching { com.example.gemini.data.live.AuraLiveVoiceManager.onAppForegrounded(this) }
        if (com.example.gemini.ui.components.PermissionUtils.hasNotificationPermission(this)) {
            com.example.gemini.data.service.TermuxService.start(this)
        }
        com.example.gemini.data.local.LocalServerManager.autoStartOnAppLaunch(this)
    }

    override fun onPause() {
        com.example.gemini.data.live.ChatContextBridge.isMainActivityResumed = false
        runCatching { android.webkit.CookieManager.getInstance().flush() }
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingFileIntent(intent)
        handleJarvisIntent(intent)
        handleVoiceCallIntent(intent)
        com.example.gemini.data.media.YouTubeMediaSessionManager.handleNotificationIntent(intent)
        com.example.gemini.data.homescreen.HomeRouter.handle(this, chatViewModel, intent)
    }

    /** The Jarvis Quick Settings tile opened the app: start listening once the window is in front. */
    private fun handleJarvisIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(com.example.gemini.data.jarvis.JarvisTileService.EXTRA_TALK, false) != true) return
        intent.removeExtra(com.example.gemini.data.jarvis.JarvisTileService.EXTRA_TALK)
        if (!com.example.gemini.data.security.AppIntentKey.isTrusted(this, intent, com.example.gemini.data.security.AppIntentKey.JARVIS_TALK)) return
        window.decorView.postDelayed({
            // Wake the real Aura Live Voice Mode instead of the hidden Jarvis assistant.
            com.example.gemini.data.live.AuraLiveVoiceManager.wakeFromPhrase(this)
        }, 700)
    }

    /** The Voice call tile or shortcut opened the app: the chat screen starts the call once the server is up (signed only). */
    private fun handleVoiceCallIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(com.example.gemini.data.voice.VoiceCallLauncher.EXTRA_START_CALL, false) != true) return
        intent.removeExtra(com.example.gemini.data.voice.VoiceCallLauncher.EXTRA_START_CALL)
        if (!com.example.gemini.data.security.AppIntentKey.isTrusted(this, intent, com.example.gemini.data.security.AppIntentKey.VOICE_CALL)) return
        com.example.gemini.data.voice.VoiceCallLauncher.requestStart()
    }

    /**
     * Files opened with or shared to Aura AI. Shared conversations (.antigem) import directly; everything else (one file,
     * many files, or plain text / code) asks first: open in the code editor, preview, or save to a folder.
     */
    private fun handleIncomingFileIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val share = com.example.gemini.data.files.IncomingShare
        // links (OAuth callbacks, web pages) are not files
        val fileUris = share.urisOf(intent).filter { it.scheme == "content" || it.scheme == "file" }
        // another app can't make Aura AI open its own private files (logins, keys, settings) for it
        val uris = fileUris.filter { com.example.gemini.data.files.IncomingUriGuard.allowed(this, intent, it) }
        if (uris.size < fileUris.size) com.example.gemini.data.files.IncomingUriGuard.toastRefused(this)
        if (fileUris.isNotEmpty() && uris.isEmpty()) return
        if (uris.isEmpty()) {
            if (action == Intent.ACTION_SEND) {
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                if (!text.isNullOrBlank()) share.offer(listOf(share.textItem(text, intent.getStringExtra(Intent.EXTRA_SUBJECT))))
            }
            return
        }
        val items = uris.map { share.describe(this, it, intent.type) }
        if (items.size == 1) {
            val item = items.first()
            val lower = item.name.lowercase()
            if (lower.endsWith(".antigem")) {
                chatViewModel.loadSharedConversationFromUri(this, item.uri!!, item.name)
                return
            }
            // exported trajectories can arrive without the .antigem name: peek at the header
            val kind = item.kind
            if (kind == com.example.gemini.data.files.FileKind.DATA || kind == com.example.gemini.data.files.FileKind.TEXT ||
                kind == com.example.gemini.data.files.FileKind.BINARY
            ) {
                val header = try {
                    contentResolver.openInputStream(item.uri!!)?.bufferedReader(Charsets.UTF_8)?.use {
                        val chars = CharArray(150)
                        val read = it.read(chars, 0, 150)
                        if (read > 0) String(chars, 0, read) else ""
                    } ?: ""
                } catch (_: Exception) {
                    ""
                }
                if (header.contains("\"antigem_trajectory\"")) {
                    chatViewModel.loadSharedConversationFromUri(this, item.uri!!, item.name)
                    return
                }
            }
        }
        share.offer(items)
    }

    /** "Open in code editor" from the share dialog. */
    private fun openIncomingInEditor(item: com.example.gemini.data.files.IncomingItem) {
        val uri = item.uri
        when {
            item.text != null -> {
                com.example.gemini.data.daemon.TermuxDaemonManager.openOrSelectTab(
                    path = "shared-text:${System.currentTimeMillis()}/${item.name}",
                    name = item.name,
                    content = item.text,
                    isExternal = true
                )
                chatViewModel.requestViewMode("IDE")
            }
            // the IDE's image viewer reads a file path: keep a private copy for it
            item.kind == com.example.gemini.data.files.FileKind.IMAGE && uri != null -> lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val dir = java.io.File(cacheDir, "shared_open").apply { mkdirs() }
                    val dest = java.io.File(dir, item.name)
                    contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        com.example.gemini.data.daemon.TermuxDaemonManager.openOrSelectTab(dest.absolutePath, item.name, "")
                        chatViewModel.requestViewMode("IDE")
                    }
                } catch (e: Exception) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        com.example.gemini.ui.components.AppToastHelper.showToast("Could not open ${item.name}", com.example.gemini.ui.components.ChatToastType.ERROR)
                    }
                }
            }
            uri != null -> chatViewModel.openFileInIdeDirectly(this, uri)
        }
    }
}
