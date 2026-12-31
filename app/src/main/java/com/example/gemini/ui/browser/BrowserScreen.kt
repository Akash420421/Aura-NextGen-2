package com.example.gemini.ui.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.util.Log
import android.view.ViewGroup
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.animation.*
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb

import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.gemini.theme.ClaudeTerracotta
import java.net.URLEncoder
import kotlinx.coroutines.launch

/**
 * Tab model representing a live web session with its own state and WebView.
 */
typealias BrowserTab = BrowserTabSession

private fun formatBrowserUrl(input: String): String = BrowserSessionManager.formatUrl(input)

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun BrowserScreen(
    isVisible: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sessionManager = BrowserSessionManager.instance
    val tabs = sessionManager.tabs
    val isDarkTheme = com.example.gemini.theme.isAppInDarkTheme()
    var activeTabId by remember { mutableStateOf(sessionManager.activeTabId) }
    
    // Use TextFieldValue to support select-all on click / focus
    var textFieldValue by remember { mutableStateOf(TextFieldValue("")) }
    var isAddressFocused by remember { mutableStateOf(false) }
    var shouldSelectAllOnNextValueChange by remember { mutableStateOf(false) }
    var showTabOverview by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var showCdpEndpoint by remember { mutableStateOf(false) }
    var showClearDataConfirm by remember { mutableStateOf(false) }
    var showBookmarksSheet by remember { mutableStateOf(false) }
    var showHistorySheet by remember { mutableStateOf(false) }
    var showDownloadsSheet by remember { mutableStateOf(false) }
    var showVpnSheet by remember { mutableStateOf(false) }
    var longPressTarget by remember { mutableStateOf<Pair<Int, String>?>(null) }
    var isControlsVisible by remember { mutableStateOf(true) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    var footerHeightPx by remember { mutableFloatStateOf(0f) }
    // The bottom bar is fixed like the top bar: the page area always ends right above it, so it never covers the page
    val navBarBottomPx = WindowInsets.navigationBars.getBottom(density)
    val footerOverlapDp = with(density) { (footerHeightPx - navBarBottomPx).coerceAtLeast(0f).toDp() }

    val context = LocalContext.current
    var pendingPermissionCallback by remember { mutableStateOf<((Map<String, Boolean>) -> Unit)?>(null) }
    val webPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val cb = pendingPermissionCallback
        pendingPermissionCallback = null
        cb?.invoke(result)
    }
    var pendingFileChooserCallback by remember {
        mutableStateOf<android.webkit.ValueCallback<Array<android.net.Uri>>?>(null)
    }
    val singleFileChooserLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        val cb = pendingFileChooserCallback
        pendingFileChooserCallback = null
        runCatching { cb?.onReceiveValue(if (uri != null) arrayOf(uri) else null) }
    }
    val multiFileChooserLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val cb = pendingFileChooserCallback
        pendingFileChooserCallback = null
        runCatching { cb?.onReceiveValue(uris.takeIf { it.isNotEmpty() }?.toTypedArray()) }
    }
    DisposableEffect(sessionManager) {
        sessionManager.runtimePermissionRequester = { perms, callback ->
            pendingPermissionCallback = callback
            webPermissionLauncher.launch(perms)
        }
        sessionManager.userFileChooserRequester = { params, callback ->
            pendingFileChooserCallback?.let { prev ->
                runCatching { prev.onReceiveValue(null) }
            }
            pendingFileChooserCallback = callback
            val acceptTypes = resolveAcceptMimeTypes(params)
            val isMultiple = params?.mode == android.webkit.WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
            try {
                if (isMultiple) {
                    multiFileChooserLauncher.launch(acceptTypes)
                } else {
                    singleFileChooserLauncher.launch(acceptTypes)
                }
                true
            } catch (_: Throwable) {
                pendingFileChooserCallback = null
                false
            }
        }
        sessionManager.onWebViewLongPressLink = { tab, hitType, url ->
            if (tab.id == activeTabId) {
                longPressTarget = hitType to url
            }
        }
        onDispose {
            sessionManager.runtimePermissionRequester = null
            sessionManager.userFileChooserRequester = null
            sessionManager.onWebViewLongPressLink = null
            pendingFileChooserCallback?.let { prev ->
                runCatching { prev.onReceiveValue(null) }
            }
            pendingFileChooserCallback = null
        }
    }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    // Initialize speed dial shortcuts, bookmarks, and typed/visited history from storage
    LaunchedEffect(Unit) {
        sessionManager.loadShortcutsIfNeeded(context)
        sessionManager.loadHistoryIfNeeded(context)
        sessionManager.loadBookmarksIfNeeded(context)
        sessionManager.loadVisitedHistoryIfNeeded(context)
        BrowserVpnManager.refresh(context)
    }

    // Ensure at least one tab exists when opening browser
    LaunchedEffect(isVisible) {
        if (isVisible && sessionManager.tabs.isEmpty()) {
            val newTab = sessionManager.addNewTab(url = "", title = "New Tab", activate = true)
            activeTabId = newTab.id
        }
    }

    LaunchedEffect(sessionManager.activeTabId) {
        if (sessionManager.activeTabId != null) {
            activeTabId = sessionManager.activeTabId
        }
    }

    val activeTab = tabs.find { it.id == activeTabId } ?: tabs.firstOrNull()
    val isHomePage = activeTab == null || activeTab.url.isBlank() || activeTab.url == "about:blank"

    // When on home page or tab overview or address focused, always show controls
    LaunchedEffect(isHomePage, showTabOverview, isAddressFocused) {
        if (isHomePage || showTabOverview || isAddressFocused) {
            isControlsVisible = true
        }
    }

    // Sync status bar color with header
    val view = LocalView.current
    val barBackgroundColor = MaterialTheme.colorScheme.background
    if (!view.isInEditMode) {
        val activity = view.context as? Activity
        if (activity != null && activity !is com.example.gemini.ui.bubble.FloatingChatActivity && isVisible) {
            DisposableEffect(isDarkTheme, isVisible, barBackgroundColor) {
                val window = activity.window
                val insetsController = WindowCompat.getInsetsController(window, view)
                val originalStatusBarColor = window.statusBarColor
                val originalIsLightStatusBars = insetsController.isAppearanceLightStatusBars

                window.statusBarColor = barBackgroundColor.toArgb()
                insetsController.isAppearanceLightStatusBars = !isDarkTheme

                onDispose {
                    window.statusBarColor = originalStatusBarColor
                    insetsController.isAppearanceLightStatusBars = originalIsLightStatusBars
                }
            }
        }
    }

    // Sync address input when active tab changes and address bar is not focused
    LaunchedEffect(activeTab?.url, isAddressFocused) {
        if (!isAddressFocused && activeTab != null) {
            val displayUrl = if (activeTab.url == "about:blank") "" else activeTab.url
            textFieldValue = TextFieldValue(text = displayUrl)
        }
    }

    // Manage WebViews pause/resume
    LaunchedEffect(isVisible, activeTabId, tabs.size) {
        tabs.forEach { tab ->
            val wv = tab.webView ?: return@forEach
            wv.onResume()
        }
        val anyWebView = tabs.firstNotNullOfOrNull { it.webView }
        anyWebView?.resumeTimers()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, isVisible, activeTabId) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    tabs.forEach { tab ->
                        tab.webView?.onResume()
                    }
                    tabs.firstNotNullOfOrNull { it.webView }?.resumeTimers()
                }
                Lifecycle.Event.ON_STOP -> {
                    // A temporary unlock of an AI-locked tab ends when the app goes to the background
                    tabs.forEach { it.userUnlocked = false }
                    sessionManager.flushCookies()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Back button behavior:
    // If full-screen video is active -> exit full-screen.
    // If address bar is focused -> clear focus.
    // If tab overview is shown -> dismiss overview.
    // If active tab WebView has history -> navigate back in history.
    BackHandler(enabled = isVisible) {
        if (sessionManager.customView != null) {
            sessionManager.hideCustomView()
        } else if (isAddressFocused) {
            isAddressFocused = false
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        } else if (showTabOverview) {
            showTabOverview = false
        } else if (activeTab?.webView?.canGoBack() == true) {
            activeTab.webView?.goBack()
        } else {
            activeTab?.webView?.clearFocus()
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            runCatching {
                val act = context as? Activity
                val decor = act?.window?.decorView
                if (act != null && decor != null) {
                    androidx.core.view.WindowInsetsControllerCompat(act.window, decor)
                        .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
                    val imm = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                    imm?.hideSoftInputFromWindow(decor.windowToken, 0)
                }
            }
            onClose()
        }
    }

    fun navigateToUrl(rawUrl: String) {
        val targetUrl = formatBrowserUrl(rawUrl)
        if (targetUrl.isBlank()) return
        // Save to typed history only on normal (non-incognito) tabs
        if (activeTab?.isIncognito != true) {
            sessionManager.addHistory(context, rawUrl, targetUrl)
        }
        textFieldValue = TextFieldValue(text = targetUrl)
        isAddressFocused = false
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        isControlsVisible = true
        sessionManager.openUrl(targetUrl, tabId = activeTabId, newTab = false)
    }

    fun addNewTab(url: String = "", title: String = "New Tab") {
        activeTab?.capturePreview()
        val newTab = sessionManager.addNewTab(url = url, title = title, activate = true)
        activeTabId = newTab.id
        textFieldValue = TextFieldValue(text = url)
        showTabOverview = false
        isControlsVisible = true
    }

    fun closeTab(tabId: String) {
        sessionManager.closeTab(tabId)
        activeTabId = sessionManager.activeTabId
        if (sessionManager.tabs.isEmpty()) {
            showTabOverview = false
            onClose()
        }
    }



    if (showTabOverview) {
        // Tab Overview Grid Screen (Screenshot 2)
        TabOverviewScreen(
            tabs = tabs,
            activeTabId = activeTabId,
            isDarkTheme = isDarkTheme,
            onSelectTab = { tabId ->
                activeTabId = tabId
                sessionManager.activeTabId = tabId
                showTabOverview = false
            },
            onCloseTab = { tabId ->
                closeTab(tabId)
            },
            onNewTab = {
                addNewTab()
            },
            onDeleteAllTabs = {
                sessionManager.closeAllTabs()
                showTabOverview = false
                onClose()
            },
            onCloseOverview = {
                showTabOverview = false
            }
        )
        return
    }

    val hasActivePage = activeTab != null && activeTab.url.isNotBlank() && activeTab.url != "about:blank"
    val subtleDivider = com.example.gemini.theme.AppColors.border.copy(alpha = if (isDarkTheme) 0.35f else 0.7f)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = barBackgroundColor,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = barBackgroundColor
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                ) {
                    val isWideScreen = LocalConfiguration.current.screenWidthDp >= 600
                    if (isWideScreen) {
                        BrowserDesktopTabStrip(
                            tabs = tabs,
                            activeTabId = activeTabId,
                            onSelectTab = { tabId ->
                                activeTabId = tabId
                                sessionManager.switchTab(tabId)
                                isAddressFocused = false
                                focusManager.clearFocus()
                            },
                            onCloseTab = { tabId -> closeTab(tabId) },
                            onNewTab = { addNewTab() }
                        )
                    }

                    val isHttps = activeTab?.url?.startsWith("https://", ignoreCase = true) == true
                    val isLocal = activeTab?.url?.contains("localhost") == true || activeTab?.url?.contains("127.0.0.1") == true
                    val pillBorderColor by animateColorAsState(
                        targetValue = if (isAddressFocused) ClaudeTerracotta.copy(alpha = 0.85f) else Color.Transparent,
                        label = "pillBorder"
                    )
                    val showHostOnly = !isAddressFocused && hasActivePage

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Close Browser Button (X)
                        IconButton(
                            onClick = onClose,
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Close Browser",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(22.dp)
                            )
                        }

                        // Address pill: security badge, host (full URL while editing), reload / clear
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                                .padding(horizontal = 4.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    if (!isAddressFocused) {
                                        shouldSelectAllOnNextValueChange = true
                                        focusRequester.requestFocus()
                                    }
                                },
                            shape = RoundedCornerShape(22.dp),
                            color = com.example.gemini.theme.AppColors.fill,
                            border = BorderStroke(1.5.dp, pillBorderColor)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(start = 6.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val badgeTint = when {
                                    activeTab?.isIncognito == true -> Color(0xFF111111)
                                    isAddressFocused || !hasActivePage -> MaterialTheme.colorScheme.onSurfaceVariant
                                    isHttps -> com.example.gemini.theme.AppColors.success
                                    isLocal -> ClaudeTerracotta
                                    else -> com.example.gemini.theme.AppColors.warning
                                }
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                activeTab?.isIncognito == true -> Color(0xFF111111).copy(alpha = 0.12f)
                                                isAddressFocused || !hasActivePage -> Color.Transparent
                                                else -> badgeTint.copy(alpha = 0.13f)
                                            }
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = when {
                                            activeTab?.isIncognito == true -> Icons.Outlined.VisibilityOff
                                            isAddressFocused || !hasActivePage -> Icons.Rounded.Search
                                            isHttps -> Icons.Rounded.Lock
                                            isLocal -> Icons.Rounded.Computer
                                            else -> Icons.Rounded.Language
                                        },
                                        contentDescription = when {
                                            activeTab?.isIncognito == true -> "Incognito tab"
                                            !hasActivePage -> null
                                            isHttps -> "Secure connection"
                                            isLocal -> "Local server"
                                            else -> "Not secure"
                                        },
                                        modifier = Modifier.size(if (isAddressFocused || !hasActivePage) 19.dp else 15.dp),
                                        tint = badgeTint
                                    )
                                }

                                Spacer(modifier = Modifier.width(6.dp))

                                BasicTextField(
                                    value = textFieldValue,
                                    onValueChange = { newVal ->
                                        if (shouldSelectAllOnNextValueChange) {
                                            shouldSelectAllOnNextValueChange = false
                                            if (newVal.text == textFieldValue.text && newVal.text.isNotEmpty()) {
                                                textFieldValue = newVal.copy(selection = TextRange(0, newVal.text.length))
                                            } else {
                                                textFieldValue = newVal
                                            }
                                        } else {
                                            textFieldValue = newVal
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .focusRequester(focusRequester)
                                        .onFocusChanged { focusState ->
                                            val wasFocused = isAddressFocused
                                            isAddressFocused = focusState.isFocused
                                            if (focusState.isFocused && !wasFocused) {
                                                shouldSelectAllOnNextValueChange = true
                                                if (textFieldValue.text.isNotEmpty()) {
                                                    textFieldValue = textFieldValue.copy(
                                                        selection = TextRange(0, textFieldValue.text.length)
                                                    )
                                                }
                                            } else if (!focusState.isFocused) {
                                                shouldSelectAllOnNextValueChange = false
                                            }
                                        },
                                    textStyle = TextStyle(
                                        color = MaterialTheme.colorScheme.onSurface,
                                        fontSize = 14.5.sp,
                                        fontWeight = FontWeight.Normal
                                    ),
                                    singleLine = true,
                                    cursorBrush = SolidColor(ClaudeTerracotta),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Uri,
                                        imeAction = ImeAction.Go
                                    ),
                                    keyboardActions = KeyboardActions(
                                        onGo = { navigateToUrl(textFieldValue.text) }
                                    ),
                                    decorationBox = { innerTextField ->
                                        Box(
                                            modifier = Modifier.fillMaxWidth(),
                                            contentAlignment = Alignment.CenterStart
                                        ) {
                                            if (textFieldValue.text.isEmpty() && !isAddressFocused) {
                                                Text(
                                                    text = "Search or type URL",
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                                    fontSize = 14.5.sp,
                                                    maxLines = 1
                                                )
                                            }
                                            if (showHostOnly) {
                                                // Resting state shows just the site, like a modern browser; the full URL appears on tap
                                                Text(
                                                    text = browserDisplayHost(activeTab?.url.orEmpty()),
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    fontSize = 14.5.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Box(modifier = Modifier.graphicsLayer { alpha = if (showHostOnly) 0f else 1f }) {
                                                innerTextField()
                                            }
                                        }
                                    }
                                )

                                if (isAddressFocused) {
                                    if (textFieldValue.text.isNotEmpty()) {
                                        BrowserBarIconButton(
                                            icon = Icons.Rounded.Cancel,
                                            contentDescription = "Clear",
                                            onClick = {
                                                textFieldValue = TextFieldValue("")
                                                focusRequester.requestFocus()
                                            },
                                            size = 36.dp,
                                            iconSize = 18.dp,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                        )
                                    }
                                } else if (hasActivePage) {
                                    val loading = activeTab?.isLoading == true
                                    BrowserBarIconButton(
                                        icon = if (loading) Icons.Rounded.Close else Icons.Rounded.Refresh,
                                        contentDescription = if (loading) "Stop" else "Reload",
                                        onClick = {
                                            if (activeTab?.isLoading == true) {
                                                activeTab.stopLoading(sessionManager.getMainHandler())
                                            } else if (activeTab != null) {
                                                sessionManager.reloadTab(activeTab.id)
                                            }
                                        },
                                        size = 36.dp,
                                        iconSize = 20.dp,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        // Small / Floating Window button (replaces Open in Chrome)
                        IconButton(
                            onClick = {
                                sessionManager.markMediaPlayingBeforeReparent(activeTab)
                                FloatingBrowserState.openFloating(tabId = activeTab?.id)
                                onClose()
                            },
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PictureInPictureAlt,
                                contentDescription = "Open in floating window",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                    }

                    AnimatedVisibility(visible = activeTab != null && activeTab.findBarVisible) {
                        activeTab?.let { tab ->
                            BrowserFindInPageBar(
                                query = tab.findQuery,
                                activeIndex = tab.findActiveIndex,
                                matchCount = tab.findMatchCount,
                                onQueryChange = { sessionManager.findInPage(tab, it) },
                                onPrev = { sessionManager.findNextMatch(tab, forward = false) },
                                onNext = { sessionManager.findNextMatch(tab, forward = true) },
                                onClose = { sessionManager.clearFindInPage(tab) }
                            )
                        }
                    }

                    // Linear loading progress bar pinned right below toolbar
                    val animatedProgress by animateFloatAsState(
                        targetValue = if (activeTab?.isLoading == true) (activeTab.progress / 100f).coerceIn(0.06f, 1f) else 0f,
                        label = "progress"
                    )
                    if (activeTab?.isLoading == true && animatedProgress > 0f) {
                        LinearProgressIndicator(
                            progress = { animatedProgress },
                            modifier = Modifier.fillMaxWidth().height(2.5.dp),
                            color = ClaudeTerracotta,
                            trackColor = Color.Transparent
                        )
                    } else {
                        Spacer(modifier = Modifier.height(2.5.dp))
                    }

                    HorizontalDivider(thickness = 0.5.dp, color = subtleDivider)
                }
            }
        },
        bottomBar = {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned { coords ->
                        if (coords.size.height > 0) {
                            footerHeightPx = coords.size.height.toFloat()
                        }
                    },
                color = barBackgroundColor
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(thickness = 0.5.dp, color = subtleDivider)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .height(56.dp)
                            .padding(horizontal = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val isIncognitoActive = activeTab?.isIncognito == true

                        // 1. Incognito Mode (far left)
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable {
                                    val existingIncognito = tabs.firstOrNull { it.isIncognito }
                                    if (isIncognitoActive) {
                                        val normal = tabs.firstOrNull { !it.isIncognito }
                                        if (normal != null) {
                                            activeTabId = normal.id
                                            sessionManager.switchTab(normal.id)
                                        } else {
                                            val fresh = sessionManager.addNewTab(url = "", title = "New Tab", activate = true, incognito = false)
                                            activeTabId = fresh.id
                                        }
                                    } else if (existingIncognito != null) {
                                        activeTabId = existingIncognito.id
                                        sessionManager.switchTab(existingIncognito.id)
                                    } else {
                                        activeTab?.capturePreview()
                                        val inc = sessionManager.addNewTab(url = "", title = "Incognito Tab", activate = true, incognito = true)
                                        activeTabId = inc.id
                                        textFieldValue = TextFieldValue("")
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(if (isIncognitoActive) com.example.gemini.theme.AppColors.onBackground else Color.Transparent),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VisibilityOff,
                            contentDescription = if (isIncognitoActive) "Exit Incognito" else "Incognito Mode",
                            tint = if (isIncognitoActive) com.example.gemini.theme.AppColors.background else com.example.gemini.theme.AppColors.onBackground,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                        }

                        // 2. Bookmarks (left of Home)
                        BrowserBarIconButton(
                            icon = Icons.Outlined.Bookmarks,
                            contentDescription = "Bookmarks",
                            iconSize = 22.dp,
                            tint = com.example.gemini.theme.AppColors.onBackground,
                            onClick = { showBookmarksSheet = true }
                        )

                        // 3. Home (exact center)
                        BrowserBarIconButton(
                            icon = if (isHomePage) Icons.Rounded.Home else Icons.Outlined.Home,
                            contentDescription = "Home",
                            iconSize = 24.dp,
                            tint = com.example.gemini.theme.AppColors.onBackground,
                            onClick = {
                                sessionManager.openUrl("about:blank", tabId = activeTabId, newTab = false)
                                textFieldValue = TextFieldValue("")
                            }
                        )

                        // 4. Tabs switcher ([N])
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable {
                                    activeTab?.capturePreview()
                                    showTabOverview = true
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            val tabCount = tabs.size.coerceAtLeast(1)
                            Box(
                                modifier = Modifier
                                    .size(23.dp)
                                    .border(
                                        BorderStroke(1.8.dp, com.example.gemini.theme.AppColors.onBackground),
                                        RoundedCornerShape(7.dp)
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (tabCount > 99) ":)" else "$tabCount",
                                    fontSize = if (tabCount > 9) 10.sp else 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = com.example.gemini.theme.AppColors.onBackground
                                )
                            }
                        }

                        // 5. More Menu (vertical 3 dots ⋮)
                        BrowserBarIconButton(
                            icon = Icons.Rounded.MoreVert,
                            contentDescription = "More options",
                            iconSize = 23.dp,
                            tint = com.example.gemini.theme.AppColors.onBackground,
                            onClick = { showMoreMenu = true }
                        )
                    }
                }
            }
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = paddingValues.calculateTopPadding())
                .navigationBarsPadding()
                .imePadding()
        ) {
            // Full-screen custom view for video playback (e.g. YouTube full-screen)
            val customView = sessionManager.customView
            if (customView != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                        .zIndex(9999f)
                ) {
                    AndroidView(
                        factory = {
                            (customView.parent as? ViewGroup)?.removeView(customView)
                            customView
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            // Persistent WebViews in fixed full-screen overlay architecture
            val floatingBrowserState by FloatingBrowserState.state.collectAsState()
            tabs.forEach { tab ->
                key(tab.id) {
                    val isActive = tab.id == activeTabId
                    val hostedInFloating = FloatingBrowserState.isShowingTabInFloatingWindow(tab.id, activeTabId) &&
                        floatingBrowserState.mode == FloatingBrowserState.Mode.FLOATING_EXPANDED
                    val tabOnScreen = (isActive && isVisible && !isHomePage) || hostedInFloating
                    SideEffect {
                        tab.isOnScreen = tabOnScreen
                    }
                    // A temporary unlock ends when the user switches to another tab or leaves the browser screen
                    LaunchedEffect(isActive, isVisible, hostedInFloating) {
                        if (!isVisible || (!isActive && !hostedInFloating)) tab.userUnlocked = false
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(bottom = footerOverlapDp)
                            .graphicsLayer {
                                alpha = if (isActive && !isHomePage && !hostedInFloating) 1f else 0f
                                translationX = if (isActive && !isHomePage && !hostedInFloating) 0f else -20000f
                            }
                    ) {
                        if (!hostedInFloating) {
                            AndroidView(
                                factory = { ctx ->
                                    val wv = sessionManager.ensureWebViewAttached(ctx, tab, isDarkTheme)
                                    (wv.parent as? ViewGroup)?.removeView(wv)
                                    wv.layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    // a plain container (no swipe-to-refresh) the tab's WebView is moved into
                                    android.widget.FrameLayout(ctx).apply {
                                        layoutParams = ViewGroup.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.MATCH_PARENT
                                        )
                                        addView(wv)
                                    }
                                },
                                update = { container ->
                                    val wv = sessionManager.ensureWebViewAttached(container.context, tab, isDarkTheme)
                                    if (wv.parent != container) {
                                        (wv.parent as? ViewGroup)?.removeView(wv)
                                        container.removeAllViews()
                                        container.addView(wv)
                                    }
                                    tab.webView = wv
                                    wv.setBackgroundColor(android.graphics.Color.WHITE)
                                    @Suppress("DEPRECATION")
                                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                                        wv.settings.isAlgorithmicDarkeningAllowed = false
                                    } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                                        wv.settings.forceDark = WebSettings.FORCE_DARK_OFF
                                    }

                                    wv.setOnScrollChangeListener { _, _, scrollY, _, _ ->
                                        tab.scrollY = scrollY
                                    }

                                    val floatingActiveForTab = FloatingBrowserState.state.value.mode != FloatingBrowserState.Mode.HIDDEN &&
                                        (FloatingBrowserState.state.value.tabId ?: activeTabId) == tab.id
                                    val trackedMedia = com.example.gemini.data.media.YouTubeMediaSessionManager.isTrackedBrowserWebView(wv)
                                    if (isActive && isVisible && !isHomePage) {
                                        wv.onResume()
                                    } else if (floatingActiveForTab || trackedMedia || tab.mediaWasPlayingBeforeReparent || tab.isBackgroundActive) {
                                        wv.onResume()
                                    } else {
                                        wv.onPause()
                                    }
                                },
                                onRelease = { container ->
                                    container.removeAllViews()
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }

                        // Browser MCP agent: cursor, clicks and a glowing frame drawn over the page
                        com.example.gemini.ui.browser.mcp.BrowserAgentOverlay(tab.id, topInset = if (tab.agentLocked) 62.dp else 10.dp)

                        if (tab.blocksUserInput) {
                            BrowserAiLockOverlay(
                                busy = tab.aiBusy,
                                onUnlock = { tab.userUnlocked = true }
                            )
                        }

                        // Browser MCP explicit lock (browser_lock): touches blocked, draggable Unlock pill
                        if (tab.agentLocked) {
                            com.example.gemini.ui.browser.mcp.BrowserAgentLockOverlay(
                                onUnlock = { com.example.gemini.ui.browser.mcp.BrowserAgentLock.unlockByUser(tab) }
                            )
                        }
                        // A page alert/confirm/prompt the tab is waiting on
                        com.example.gemini.ui.browser.mcp.BrowserJsDialogCard(tab)
                    }
                }
            }

            // Live in-browser notification pill for WhatsApp / Instagram / DM alerts
            val browserAlert by com.example.gemini.data.automation.AuraNotificationListenerService.latestBrowserAlert.collectAsState()
            val activeAlert = browserAlert?.takeIf { isVisible && System.currentTimeMillis() - it.timestampMs < 10_000L }
            LaunchedEffect(activeAlert?.key, activeAlert?.timestampMs) {
                if (activeAlert != null) {
                    kotlinx.coroutines.delay(8_000L)
                    if (com.example.gemini.data.automation.AuraNotificationListenerService.latestBrowserAlert.value?.key == activeAlert.key) {
                        com.example.gemini.data.automation.AuraNotificationListenerService.clearBrowserAlert()
                    }
                }
            }
            AnimatedVisibility(
                visible = activeAlert != null,
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .zIndex(200f)
            ) {
                activeAlert?.let { alert ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = com.example.gemini.theme.AppColors.card,
                        shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 6.dp,
                        border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Outlined.Notifications,
                                contentDescription = null,
                                tint = com.example.gemini.theme.AppColors.onBackground,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = "${alert.appName} · ${alert.sender}",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = com.example.gemini.theme.AppColors.onBackground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (alert.text.isNotBlank()) {
                                    Text(
                                        text = alert.text,
                                        fontSize = 11.5.sp,
                                        color = com.example.gemini.theme.AppColors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            IconButton(
                                onClick = { com.example.gemini.data.automation.AuraNotificationListenerService.clearBrowserAlert() },
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Dismiss notification",
                                    tint = com.example.gemini.theme.AppColors.textSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Progress Bar (Pinned right below header)
            val animatedProgress by animateFloatAsState(
                targetValue = if (activeTab?.isLoading == true) (activeTab.progress / 100f).coerceIn(0.06f, 1f) else 0f,
                label = "progress"
            )

            if (activeTab?.isLoading == true && animatedProgress > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .height(2.5.dp)
                ) {
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier.fillMaxSize(),
                        color = ClaudeTerracotta,
                        trackColor = Color.Transparent
                    )
                }
            }

            // Speed Dial Home View
            if (isHomePage) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = paddingValues.calculateBottomPadding())
                ) {
                    SpeedDialHomeView(
                        shortcuts = sessionManager.shortcuts,
                        isDark = isDarkTheme,
                        onOpenShortcut = { shortcut ->
                            navigateToUrl(shortcut.url)
                        },
                        onAddShortcut = { title, url ->
                            sessionManager.addShortcut(context, title, url)
                        },
                        onRemoveShortcut = { id ->
                            sessionManager.removeShortcut(context, id)
                        }
                    )
                }
            }

            // Search & Typed History Dropdown Overlay (Shown on search bar focus)
            if (isAddressFocused) {
                SearchHistoryOverlay(
                    currentInput = textFieldValue.text,
                    historyItems = sessionManager.typedHistory,
                    isDark = isDarkTheme,
                    onSelectHistory = { targetUrl ->
                        navigateToUrl(targetUrl)
                    },
                    onInsertHistory = { queryOrUrl ->
                        textFieldValue = TextFieldValue(
                            text = queryOrUrl,
                            selection = TextRange(queryOrUrl.length)
                        )
                    },
                    onRemoveHistory = { id ->
                        sessionManager.removeHistory(context, id)
                    },
                    onClearAllHistory = {
                        sessionManager.clearHistory(context)
                    },
                    onDismiss = {
                        isAddressFocused = false
                        focusManager.clearFocus(force = true)
                        keyboardController?.hide()
                    }
                )
            }
        }
    }

    if (showMoreMenu) {
        val currentBookmarked = sessionManager.isBookmarked(activeTab?.url)
        BrowserMenuSheet(
            activeTab = activeTab,
            hasActivePage = hasActivePage,
            isBookmarked = currentBookmarked,
            downloadsCount = sessionManager.downloads.size,
            onDismiss = { showMoreMenu = false },
            onNewTab = { addNewTab() },
            onReload = {
                if (activeTab != null && hasActivePage) sessionManager.reloadTab(activeTab.id)
            },
            onToggleDesktop = { sessionManager.toggleDesktopMode(activeTab, context) },
            onToggleDevTools = {
                if (activeTab != null) {
                    val wv = activeTab.webView ?: sessionManager.ensureWebViewAttached(context, activeTab, isDarkTheme)
                    if (activeTab.isDevToolsEnabled) {
                        ErudaHelper.toggle(wv)
                    } else {
                        activeTab.isDevToolsEnabled = true
                        ErudaHelper.inject(wv, showImmediately = true)
                    }
                }
            },
            onToggleBookmark = {
                val url = activeTab?.url.orEmpty()
                if (hasActivePage && BrowserFeatureHelpers.shouldRecordVisitedUrl(url)) {
                    val added = sessionManager.toggleBookmark(url, activeTab?.title.orEmpty(), context)
                    android.widget.Toast.makeText(
                        context,
                        if (added) "Bookmarked" else "Bookmark removed",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onFindInPage = {
                if (activeTab != null && hasActivePage) {
                    activeTab.findBarVisible = true
                }
            },
            onOpenBookmarks = { showBookmarksSheet = true },
            onOpenHistory = { showHistorySheet = true },
            onOpenDownloads = { showDownloadsSheet = true },
            onOpenVpn = {
                BrowserVpnManager.refresh(context)
                showVpnSheet = true
            },
            onOpenExternalBrowser = {
                val currentUrl = activeTab?.url
                if (!currentUrl.isNullOrBlank() && currentUrl != "about:blank") {
                    runCatching {
                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(currentUrl)).apply {
                            setPackage("com.android.chrome")
                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    }.onFailure {
                        runCatching {
                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(currentUrl)).apply {
                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            })
                        }
                    }
                }
            },
            onGoBack = { if (activeTab?.webView?.canGoBack() == true) activeTab.webView?.goBack() },
            onGoForward = { if (activeTab?.webView?.canGoForward() == true) activeTab.webView?.goForward() },
            onSwitchToWindow = {
                FloatingBrowserState.openFloating(tabId = activeTab?.id)
                onClose()
            },
            onClearTabCache = {
                activeTab?.webView?.clearCache(true)
                android.widget.Toast.makeText(context, "Tab cache cleared", android.widget.Toast.LENGTH_SHORT).show()
            },
            onAutomationEndpoint = { showCdpEndpoint = true },
            onClearBrowsingData = { showClearDataConfirm = true },
            onCloseBrowser = { onClose() }
        )
    }

    if (showBookmarksSheet) {
        val currentUrl = activeTab?.url.orEmpty()
        BrowserBookmarksSheet(
            bookmarks = sessionManager.bookmarks.toList(),
            currentUrl = currentUrl,
            currentTitle = activeTab?.title.orEmpty(),
            isCurrentBookmarked = sessionManager.isBookmarked(currentUrl),
            hasActivePage = hasActivePage,
            onToggleCurrentBookmark = {
                if (hasActivePage && BrowserFeatureHelpers.shouldRecordVisitedUrl(currentUrl)) {
                    sessionManager.toggleBookmark(currentUrl, activeTab?.title.orEmpty(), context)
                }
            },
            onOpenUrl = { url, newTab ->
                if (newTab) {
                    val t = sessionManager.openUrl(url, newTab = true)
                    activeTabId = t.id
                } else {
                    sessionManager.openUrl(url, tabId = activeTabId, newTab = false)
                }
            },
            onRemoveBookmark = { sessionManager.removeBookmark(it, context) },
            onDismiss = { showBookmarksSheet = false }
        )
    }

    if (showHistorySheet) {
        BrowserHistorySheet(
            history = sessionManager.visitedHistory.toList(),
            onOpenUrl = { url, newTab ->
                if (newTab) {
                    val t = sessionManager.openUrl(url, newTab = true)
                    activeTabId = t.id
                } else {
                    sessionManager.openUrl(url, tabId = activeTabId, newTab = false)
                }
            },
            onRemoveItem = { sessionManager.removeVisitedHistoryItem(it, context) },
            onClearAll = { sessionManager.clearVisitedHistory(context) },
            onDismiss = { showHistorySheet = false }
        )
    }

    if (showDownloadsSheet) {
        BrowserDownloadsSheet(
            downloads = sessionManager.downloads.toList(),
            onRefresh = { sessionManager.refreshDownloadStatuses(context) },
            onOpenSystemDownloads = { openSystemDownloadsApp(context) },
            onDismiss = { showDownloadsSheet = false }
        )
    }

    longPressTarget?.let { (hitType, targetUrl) ->
        BrowserLinkContextDialog(
            url = targetUrl,
            hitTestType = hitType,
            onOpenInNewTab = {
                val t = sessionManager.openUrl(targetUrl, newTab = true)
                activeTabId = t.id
            },
            onOpenInCurrentTab = {
                sessionManager.openUrl(targetUrl, tabId = activeTabId, newTab = false)
            },
            onCopyLink = { copyTextToClipboard(context, targetUrl, "Link") },
            onDownloadLink = { sessionManager.startDownload(context, targetUrl) },
            onBookmarkLink = {
                val added = sessionManager.toggleBookmark(targetUrl, BrowserFeatureHelpers.deriveReadableTitle(targetUrl), context)
                android.widget.Toast.makeText(
                    context,
                    if (added) "Bookmarked" else "Bookmark removed",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            },
            onDismiss = { longPressTarget = null }
        )
    }

    if (showCdpEndpoint) {
        com.example.gemini.ui.browser.mcp.CdpEndpointSheet(onDismiss = { showCdpEndpoint = false })
    }

    if (showVpnSheet) {
        BrowserVpnDialog(onDismiss = { showVpnSheet = false })
    }

    if (showClearDataConfirm) {
        AlertDialog(
            onDismissRequest = { showClearDataConfirm = false },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.background,
            icon = {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteForever,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(24.dp)
                    )
                }
            },
            title = { Text("Clear browsing data?", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "This deletes all cookies, site data (local storage, IndexedDB, service workers), cache, " +
                        "saved site logins, site permissions, history and closes every tab. " +
                        "You will be signed out of all websites, including Google accounts. " +
                        "Speed dial shortcuts are kept. This cannot be undone.",
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearDataConfirm = false
                        sessionManager.clearAllBrowsingData(context) {
                            activeTabId = sessionManager.activeTabId
                            textFieldValue = TextFieldValue("")
                            android.widget.Toast.makeText(context, "Browsing data cleared", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Clear all")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDataConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

/** Host shown in the resting address pill ("github.com", "localhost:8080"); falls back to the raw URL. */
private fun browserDisplayHost(url: String): String {
    val uri = try { android.net.Uri.parse(url) } catch (_: Exception) { null }
    val host = uri?.host
    if (host.isNullOrBlank()) return url
    val port = uri.port
    return host.removePrefix("www.") + if (port > 0) ":$port" else ""
}

@Composable
private fun BrowserBarIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    enabled: Boolean = true,
    size: androidx.compose.ui.unit.Dp = 48.dp,
    iconSize: androidx.compose.ui.unit.Dp = 24.dp,
    tint: Color? = null
) {
    val baseTint = tint ?: MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) baseTint else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f),
            modifier = Modifier.size(iconSize)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowserMenuSheet(
    activeTab: BrowserTab?,
    hasActivePage: Boolean,
    isBookmarked: Boolean,
    downloadsCount: Int,
    onDismiss: () -> Unit,
    onNewTab: () -> Unit,
    onReload: () -> Unit,
    onToggleDesktop: () -> Unit,
    onToggleDevTools: () -> Unit,
    onToggleBookmark: () -> Unit,
    onFindInPage: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenVpn: () -> Unit,
    onOpenExternalBrowser: () -> Unit,
    onGoBack: () -> Unit,
    onGoForward: () -> Unit,
    onSwitchToWindow: () -> Unit,
    onClearTabCache: () -> Unit,
    onAutomationEndpoint: () -> Unit,
    onClearBrowsingData: () -> Unit,
    onCloseBrowser: () -> Unit
) {
    val menuContext = LocalContext.current
    LaunchedEffect(Unit) {
        com.example.gemini.ui.browser.mcp.CdpEndpoint.load(menuContext)
        BrowserVpnManager.refresh(menuContext)
    }
    val cdpEndpoint by com.example.gemini.ui.browser.mcp.CdpEndpoint.state.collectAsState()
    val vpnState by BrowserVpnManager.state.collectAsState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    // Slide the sheet away first, then run the action
    fun closeThen(action: () -> Unit) {
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            onDismiss()
            action()
        }
    }

    val groupColor = com.example.gemini.theme.AppColors.fill
    val dividerColor = com.example.gemini.theme.AppColors.border.copy(alpha = 0.5f)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f))
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp)
        ) {
            // Current page header
            val url = activeTab?.url.orEmpty()
            val isHttps = url.startsWith("https://", ignoreCase = true)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(ClaudeTerracotta.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            !hasActivePage -> Icons.Rounded.Home
                            isHttps -> Icons.Rounded.Lock
                            else -> Icons.Rounded.Language
                        },
                        contentDescription = null,
                        tint = ClaudeTerracotta,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (hasActivePage) activeTab?.title?.takeIf { it.isNotBlank() } ?: browserDisplayHost(url) else "New Tab",
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (hasActivePage) browserDisplayHost(url) else "Start page",
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                val canBack = activeTab?.canGoBack == true || activeTab?.webView?.canGoBack() == true
                val canFwd = activeTab?.canGoForward == true || activeTab?.webView?.canGoForward() == true
                IconButton(onClick = { closeThen(onGoBack) }, enabled = canBack, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.ChevronLeft, "Back", tint = if (canBack) com.example.gemini.theme.AppColors.onBackground else com.example.gemini.theme.AppColors.textSecondary.copy(alpha = 0.45f))
                }
                IconButton(onClick = { closeThen(onGoForward) }, enabled = canFwd, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.ChevronRight, "Forward", tint = if (canFwd) com.example.gemini.theme.AppColors.onBackground else com.example.gemini.theme.AppColors.textSecondary.copy(alpha = 0.45f))
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Quick action tiles
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                BrowserMenuTile(
                    icon = Icons.Rounded.Add,
                    label = "New tab",
                    modifier = Modifier.weight(1f),
                    onClick = { closeThen(onNewTab) }
                )
                BrowserMenuTile(
                    icon = Icons.Rounded.Refresh,
                    label = "Reload",
                    enabled = hasActivePage,
                    modifier = Modifier.weight(1f),
                    onClick = { closeThen(onReload) }
                )
                BrowserMenuTile(
                    icon = Icons.Rounded.DesktopWindows,
                    label = "Desktop",
                    active = activeTab?.isDesktopMode == true,
                    modifier = Modifier.weight(1f),
                    onClick = { closeThen(onToggleDesktop) }
                )
                BrowserMenuTile(
                    icon = Icons.Rounded.Code,
                    label = "DevTools",
                    active = activeTab?.isDevToolsEnabled == true,
                    modifier = Modifier.weight(1f),
                    onClick = { closeThen(onToggleDevTools) }
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                BrowserMenuTile(
                    icon = if (isBookmarked) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                    label = if (isBookmarked) "Saved" else "Bookmark",
                    active = isBookmarked,
                    enabled = hasActivePage,
                    modifier = Modifier.weight(1f),
                    onClick = { closeThen(onToggleBookmark) }
                )
                BrowserMenuTile(
                    icon = Icons.Rounded.FindInPage,
                    label = "Find",
                    active = activeTab?.findBarVisible == true,
                    enabled = hasActivePage,
                    modifier = Modifier.weight(1f),
                    onClick = { closeThen(onFindInPage) }
                )
                BrowserMenuTile(
                    icon = Icons.Rounded.Bookmarks,
                    label = "Bookmarks",
                    modifier = Modifier.weight(1f),
                    onClick = { closeThen(onOpenBookmarks) }
                )
                BrowserMenuTile(
                    icon = Icons.Outlined.History,
                    label = "History",
                    modifier = Modifier.weight(1f),
                    onClick = { closeThen(onOpenHistory) }
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = groupColor,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    BrowserMenuRow(
                        icon = Icons.Outlined.VpnLock,
                        title = "VPN",
                        subtitle = vpnState.statusLabel,
                        tint = if (vpnState.isProtected) Color(0xFF16A34A) else null,
                        onClick = { closeThen(onOpenVpn) }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 60.dp),
                        thickness = 0.5.dp,
                        color = dividerColor
                    )
                    BrowserMenuRow(
                        icon = Icons.Rounded.PictureInPictureAlt,
                        title = "Switch to Window",
                        subtitle = "Open this tab in a resizable floating window",
                        onClick = { closeThen(onSwitchToWindow) }
                    )
                    if (hasActivePage) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 60.dp),
                            thickness = 0.5.dp,
                            color = dividerColor
                        )
                        BrowserMenuRow(
                            icon = Icons.Outlined.OpenInNew,
                            title = "Open in external browser",
                            subtitle = "Launch this page in Chrome or default browser",
                            onClick = { closeThen(onOpenExternalBrowser) }
                        )
                    }
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 60.dp),
                        thickness = 0.5.dp,
                        color = dividerColor
                    )
                    BrowserMenuRow(
                        icon = Icons.Outlined.Download,
                        title = "Downloads",
                        subtitle = if (downloadsCount > 0) "$downloadsCount file(s) in this session"
                        else "View and track downloaded files",
                        onClick = { closeThen(onOpenDownloads) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = groupColor,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    BrowserMenuRow(
                        icon = Icons.Rounded.Hub,
                        title = "Automation endpoint",
                        subtitle = if (cdpEndpoint.enabled) "On: Playwright, Puppeteer and other DevTools scripts can connect"
                            else "Let Playwright, Puppeteer and other DevTools scripts drive these tabs",
                        onClick = { closeThen(onAutomationEndpoint) }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 60.dp),
                        thickness = 0.5.dp,
                        color = dividerColor
                    )
                    BrowserMenuRow(
                        icon = Icons.Rounded.CleaningServices,
                        title = "Clear tab cache",
                        subtitle = "Reload this site's files fresh",
                        onClick = { closeThen(onClearTabCache) }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 60.dp),
                        thickness = 0.5.dp,
                        color = dividerColor
                    )
                    BrowserMenuRow(
                        icon = Icons.Rounded.DeleteForever,
                        title = "Clear browsing data",
                        subtitle = "Cookies, logins, history and all tabs",
                        tint = MaterialTheme.colorScheme.error,
                        onClick = { closeThen(onClearBrowsingData) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = groupColor,
                modifier = Modifier.fillMaxWidth()
            ) {
                BrowserMenuRow(
                    icon = Icons.Rounded.PowerSettingsNew,
                    title = "Close browser",
                    tint = MaterialTheme.colorScheme.error,
                    onClick = { closeThen(onCloseBrowser) }
                )
            }
        }
    }
}

@Composable
private fun BrowserMenuTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    active: Boolean = false
) {
    val container by animateColorAsState(
        targetValue = if (active) ClaudeTerracotta.copy(alpha = 0.14f) else com.example.gemini.theme.AppColors.fill,
        label = "tileBg"
    )
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
        active -> ClaudeTerracotta
        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(container)
            .border(
                BorderStroke(1.dp, if (active) ClaudeTerracotta.copy(alpha = 0.35f) else Color.Transparent),
                RoundedCornerShape(18.dp)
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            color = contentColor,
            maxLines = 1
        )
    }
}

@Composable
private fun BrowserMenuRow(
    icon: ImageVector,
    title: String,
    onClick: () -> Unit,
    subtitle: String? = null,
    tint: Color? = null
) {
    val color = tint ?: MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (tint != null) color else color.copy(alpha = 0.8f),
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(22.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = color
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SearchHistoryOverlay(
    currentInput: String,
    historyItems: List<BrowserSessionManager.TypedHistoryItem>,
    isDark: Boolean,
    onSelectHistory: (String) -> Unit,
    onInsertHistory: (String) -> Unit,
    onRemoveHistory: (String) -> Unit,
    onClearAllHistory: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val trimmed = currentInput.trim()
    val filteredHistory = remember(trimmed, historyItems.size) {
        if (trimmed.isBlank()) {
            historyItems.take(15)
        } else {
            historyItems.filter {
                it.query.contains(trimmed, ignoreCase = true) || it.url.contains(trimmed, ignoreCase = true)
            }.take(15)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.5f))
            .clickable { onDismiss() }
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {}, // consume clicks inside card to prevent dismiss
            shape = RoundedCornerShape(16.dp),
            color = com.example.gemini.theme.AppColors.card,
            shadowElevation = 8.dp,
            border = BorderStroke(1.dp, com.example.gemini.theme.AppColors.border)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
            ) {
                // Header if typing something
                if (trimmed.isNotBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectHistory(trimmed) }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = ClaudeTerracotta,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Search Google for \"$trimmed\"",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "Go",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier
                                .size(16.dp)
                                .graphicsLayer { rotationZ = 135f } // North-East Arrow
                        )
                    }
                    HorizontalDivider(color = com.example.gemini.theme.AppColors.border)
                }

                if (filteredHistory.isEmpty()) {
                    if (trimmed.isBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "No recent search history",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (trimmed.isBlank()) "Recent Searches" else "History Suggestions",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                        )
                        if (trimmed.isBlank() && historyItems.isNotEmpty()) {
                            Text(
                                text = "Clear All",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable { onClearAllHistory() }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 280.dp)
                    ) {
                        items(filteredHistory, key = { it.id }) { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectHistory(item.url) }
                                    .padding(horizontal = 14.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.History,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    modifier = Modifier.size(18.dp)
                                )

                                Spacer(modifier = Modifier.width(12.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.query,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (item.url != item.query) {
                                        Text(
                                            text = item.url,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                // Copy into input button
                                IconButton(
                                    onClick = { onInsertHistory(item.query) },
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                        contentDescription = "Insert",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                        modifier = Modifier
                                            .size(14.dp)
                                            .graphicsLayer { rotationZ = 45f } // North-West Arrow
                                    )
                                }

                                Spacer(modifier = Modifier.width(4.dp))

                                // Remove individual item
                                IconButton(
                                    onClick = { onRemoveHistory(item.id) },
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Delete",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                        modifier = Modifier.size(14.dp)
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

/**
 * Speed Dial Home View (Clean circular layout matching home page design)
 * 5-column circular shortcut items with padding, clean iconography, and add shortcut button.
 */
@Composable
private fun SpeedDialHomeView(
    shortcuts: List<BrowserSessionManager.SpeedDialShortcut>,
    isDark: Boolean,
    onOpenShortcut: (BrowserSessionManager.SpeedDialShortcut) -> Unit,
    onAddShortcut: (String, String) -> Unit,
    onRemoveShortcut: (String) -> Unit
) {
    var showAddDialog by remember { mutableStateOf(false) }
    var shortcutToDelete by remember { mutableStateOf<BrowserSessionManager.SpeedDialShortcut?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        val itemsList = shortcuts
        val totalCount = itemsList.size + 1 // shortcuts + 1 add button
        val columns = 5
        val rows = (totalCount + columns - 1) / columns

        for (rowIndex in 0 until rows) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                for (colIndex in 0 until columns) {
                    val itemIndex = rowIndex * columns + colIndex
                    if (itemIndex < itemsList.size) {
                        val shortcut = itemsList[itemIndex]
                        ShortcutItemView(
                            shortcut = shortcut,
                            isDark = isDark,
                            onClick = { onOpenShortcut(shortcut) },
                            onLongClick = { shortcutToDelete = shortcut }
                        )
                    } else if (itemIndex == itemsList.size) {
                        AddShortcutItemView(
                            isDark = isDark,
                            onClick = { showAddDialog = true }
                        )
                    } else {
                        Spacer(modifier = Modifier.width(62.dp))
                    }
                }
            }
        }
    }

    // Add Shortcut Dialog
    if (showAddDialog) {
        var newTitle by remember { mutableStateOf("") }
        var newUrl by remember { mutableStateOf("") }
        DisposableEffect(Unit) {
            com.example.gemini.data.live.ChatContextBridge.setModalDialogActive(true)
            onDispose { com.example.gemini.data.live.ChatContextBridge.setModalDialogActive(false) }
        }

        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Add Shortcut", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = newTitle,
                        onValueChange = { newTitle = it },
                        label = { Text("Name") },
                        placeholder = { Text("e.g. GitHub") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = newUrl,
                        onValueChange = { newUrl = it },
                        label = { Text("URL") },
                        placeholder = { Text("https://github.com") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (newTitle.isNotBlank() && newUrl.isNotBlank()) {
                            onAddShortcut(newTitle.trim(), newUrl.trim())
                            showAddDialog = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta)
                ) {
                    Text("Add")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    // Delete Shortcut Confirmation Dialog
    shortcutToDelete?.let { sc ->
        DisposableEffect(sc.id) {
            com.example.gemini.data.live.ChatContextBridge.setModalDialogActive(true)
            onDispose { com.example.gemini.data.live.ChatContextBridge.setModalDialogActive(false) }
        }
        AlertDialog(
            onDismissRequest = { shortcutToDelete = null },
            title = { Text("Remove Shortcut") },
            text = { Text("Remove '${sc.title}' from your home shortcuts?") },
            confirmButton = {
                Button(
                    onClick = {
                        onRemoveShortcut(sc.id)
                        shortcutToDelete = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Remove")
                }
            },
            dismissButton = {
                TextButton(onClick = { shortcutToDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

/**
 * Individual Speed Dial Circular Shortcut Item (with padded circle and clean typography)
 */
@Composable
private fun ShortcutItemView(
    shortcut: BrowserSessionManager.SpeedDialShortcut,
    isDark: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val circleBg = com.example.gemini.theme.AppColors.fill
    val circleBorder = com.example.gemini.theme.AppColors.border

    val isGoogle = shortcut.title.equals("google", ignoreCase = true)
    val isYouTube = shortcut.title.equals("youtube", ignoreCase = true)

    Column(
        modifier = Modifier
            .width(62.dp)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onClick() },
                    onLongPress = { onLongClick() }
                )
            },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(circleBg)
                .border(BorderStroke(1.dp, circleBorder), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            val localFaviconBitmap = remember(shortcut.faviconPath) {
                BrowserFaviconCache.loadBitmap(shortcut.faviconPath)?.asImageBitmap()
            }
            when {
                isGoogle -> {
                    // Authentic 4-color Google G mark
                    androidx.compose.foundation.Canvas(modifier = Modifier.size(26.dp)) {
                        val sw = size.minDimension * 0.21f
                        val pad = sw / 2f
                        val arcSize = androidx.compose.ui.geometry.Size(size.width - sw, size.height - sw)
                        val tl = androidx.compose.ui.geometry.Offset(pad, pad)
                        drawArc(Color(0xFFEA4335), startAngle = 215f, sweepAngle = 110f, useCenter = false, topLeft = tl, size = arcSize, style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
                        drawArc(Color(0xFFFBBC05), startAngle = 145f, sweepAngle = 72f, useCenter = false, topLeft = tl, size = arcSize, style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
                        drawArc(Color(0xFF34A853), startAngle = 42f, sweepAngle = 105f, useCenter = false, topLeft = tl, size = arcSize, style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
                        drawArc(Color(0xFF4285F4), startAngle = -15f, sweepAngle = 59f, useCenter = false, topLeft = tl, size = arcSize, style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
                        drawLine(
                            Color(0xFF4285F4),
                            start = androidx.compose.ui.geometry.Offset(size.width * 0.50f, size.height * 0.50f),
                            end = androidx.compose.ui.geometry.Offset(size.width - pad * 0.4f, size.height * 0.50f),
                            strokeWidth = sw * 0.92f
                        )
                    }
                }
                isYouTube -> {
                    // Authentic red YouTube play mark
                    androidx.compose.foundation.Canvas(modifier = Modifier.size(width = 30.dp, height = 21.dp)) {
                        drawRoundRect(
                            color = Color(0xFFFF0000),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height * 0.28f, size.height * 0.28f)
                        )
                        val tri = androidx.compose.ui.graphics.Path().apply {
                            moveTo(size.width * 0.40f, size.height * 0.27f)
                            lineTo(size.width * 0.40f, size.height * 0.73f)
                            lineTo(size.width * 0.68f, size.height * 0.50f)
                            close()
                        }
                        drawPath(tri, Color.White)
                    }
                }
                localFaviconBitmap != null -> {
                    androidx.compose.foundation.Image(
                        bitmap = localFaviconBitmap,
                        contentDescription = shortcut.title,
                        modifier = Modifier.size(28.dp).clip(RoundedCornerShape(6.dp))
                    )
                }
                else -> {
                    Text(
                        text = shortcut.title.take(1).uppercase(),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(5.dp))

        Text(
            text = shortcut.title,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Normal,
            fontSize = 11.5.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

/**
 * "+" Button for Adding Speed Dial Shortcut
 */
@Composable
private fun AddShortcutItemView(
    isDark: Boolean,
    onClick: () -> Unit
) {
    val circleBg = com.example.gemini.theme.AppColors.fill
    val circleBorder = com.example.gemini.theme.AppColors.border

    Column(
        modifier = Modifier
            .width(62.dp)
            .clickable { onClick() },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(circleBg)
                .border(BorderStroke(1.dp, circleBorder), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = "Add shortcut",
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                modifier = Modifier.size(22.dp)
            )
        }

        Spacer(modifier = Modifier.height(5.dp))

        Text(
            text = "Add",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Normal,
            fontSize = 11.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            maxLines = 1,
            textAlign = TextAlign.Center
        )
    }
}

/**
 * Tab Overview Screen (Matches Screenshot 2)
 * Features a 2-column card grid with preview thumbnails, active outline, and bottom "Delete all" / "New tab".
 */
@Composable
private fun TabOverviewScreen(
    tabs: List<BrowserTabSession>,
    activeTabId: String?,
    isDarkTheme: Boolean,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onDeleteAllTabs: () -> Unit,
    onCloseOverview: () -> Unit
) {
    var showDeleteAllConfirm by remember { mutableStateOf(false) }
    var recentlyClosedTab by remember { mutableStateOf<BrowserTabSession?>(null) }
    var showUndoSnackbar by remember { mutableStateOf(false) }

    fun handleCloseTab(tabId: String) {
        val tab = tabs.find { it.id == tabId }
        if (tab != null) {
            recentlyClosedTab = tab
            showUndoSnackbar = true
        }
        onCloseTab(tabId)
    }

    LaunchedEffect(showUndoSnackbar) {
        if (showUndoSnackbar) {
            kotlinx.coroutines.delay(4000)
            showUndoSnackbar = false
            recentlyClosedTab = null
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = com.example.gemini.theme.AppColors.background,
        topBar = {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = com.example.gemini.theme.AppColors.card,
                shadowElevation = 2.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .height(56.dp)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(onClick = onCloseOverview) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            modifier = Modifier.size(26.dp),
                            shape = RoundedCornerShape(6.dp),
                            color = Color.Transparent,
                            border = BorderStroke(1.8.dp, MaterialTheme.colorScheme.onSurface)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "${tabs.size}",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }

                        Text(
                            text = "Tabs (${tabs.size})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    TextButton(onClick = onCloseOverview) {
                        Text("Done", fontWeight = FontWeight.Bold, color = ClaudeTerracotta)
                    }
                }
            }
        },
        bottomBar = {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = com.example.gemini.theme.AppColors.card,
                shadowElevation = 8.dp,
                border = if (!isDarkTheme) BorderStroke(0.5.dp, com.example.gemini.theme.AppColors.border) else null
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .height(54.dp)
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // "Delete all" on bottom left
                    TextButton(
                        onClick = { showDeleteAllConfirm = true },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Delete all", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }

                    // "+" New Tab on bottom right
                    Button(
                        onClick = onNewTab,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ClaudeTerracotta,
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(20.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("New tab", fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.BottomCenter
        ) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom)
            ) {
                items(tabs, key = { it.id }) { tab ->
                    val isSelected = tab.id == activeTabId
                    TabCardView(
                        tab = tab,
                        isSelected = isSelected,
                        isDark = isDarkTheme,
                        onClick = { onSelectTab(tab.id) },
                        onClose = { handleCloseTab(tab.id) }
                    )
                }
            }

            // Floating Undo Banner for closed tab
            AnimatedVisibility(
                visible = showUndoSnackbar && recentlyClosedTab != null,
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = com.example.gemini.theme.AppColors.inverseSurface,
                    shadowElevation = 8.dp,
                    border = BorderStroke(1.dp, com.example.gemini.theme.AppColors.border)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(
                            text = "Tab closed",
                            color = Color.White,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "Undo",
                            color = ClaudeTerracotta,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable {
                                    val toRestore = recentlyClosedTab
                                    if (toRestore != null) {
                                        BrowserSessionManager.instance.addNewTab(
                                            url = toRestore.url,
                                            title = toRestore.title,
                                            activate = true,
                                            desktopMode = toRestore.isDesktopMode
                                        )
                                    }
                                    showUndoSnackbar = false
                                    recentlyClosedTab = null
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }
    }

    if (showDeleteAllConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteAllConfirm = false },
            title = { Text("Close All Tabs") },
            text = { Text("Are you sure you want to close all open tabs and return to chat?") },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteAllConfirm = false
                        onDeleteAllTabs()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Close All")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteAllConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

/**
 * Individual Tab Card in 2-Column Overview Grid (Screenshot 2)
 */
@Composable
private fun TabCardView(
    tab: BrowserTabSession,
    isSelected: Boolean,
    isDark: Boolean,
    onClick: () -> Unit,
    onClose: () -> Unit
) {
    var offsetX by remember { mutableStateOf(0f) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(260.dp)
            .graphicsLayer {
                translationX = offsetX
                alpha = (1f - (kotlin.math.abs(offsetX) / 280f)).coerceIn(0f, 1f)
            }
            .pointerInput(tab.id) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        if (kotlin.math.abs(offsetX) > 90f) {
                            onClose()
                        } else {
                            offsetX = 0f
                        }
                    },
                    onDragCancel = {
                        offsetX = 0f
                    },
                    onHorizontalDrag = { _, dragAmount ->
                        offsetX += dragAmount
                    }
                )
            }
            .clickable { onClick() },
        shape = RoundedCornerShape(14.dp),
        color = com.example.gemini.theme.AppColors.card,
        border = BorderStroke(
            if (isSelected) 2.dp else 1.dp,
            if (isSelected) ClaudeTerracotta else com.example.gemini.theme.AppColors.border
        ),
        shadowElevation = if (isSelected) 4.dp else 1.dp
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Card Header: Favicon/Icon + Title + Close Button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .background(com.example.gemini.theme.AppColors.fill)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (tab.url.startsWith("https://")) Icons.Default.Lock else Icons.Outlined.Language,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (tab.url.startsWith("https://")) com.example.gemini.theme.AppColors.success else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = tab.title.ifBlank { if (tab.url.isBlank()) "Home" else tab.url },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // The browser MCP agent holds this tab (browser_lock); unlock it from the pill inside the tab
                if (tab.agentLocked) {
                    Row(
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .background(ClaudeTerracotta.copy(alpha = 0.16f), RoundedCornerShape(50))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.SmartToy,
                            contentDescription = "Locked by AI",
                            tint = ClaudeTerracotta,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(3.dp))
                        Text("AI", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = ClaudeTerracotta)
                    }
                }

                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close tab",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            // Card Body: Live Preview Screenshot or Placeholder
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(com.example.gemini.theme.AppColors.background),
                contentAlignment = Alignment.TopCenter
            ) {
                val preview = tab.previewBitmap
                if (preview != null && !preview.isRecycled) {
                    Image(
                        bitmap = preview.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        alignment = Alignment.TopCenter,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(8.dp)
                    ) {
                        Icon(
                            imageVector = if (tab.url.isBlank() || tab.url == "about:blank") Icons.Outlined.Home else Icons.Outlined.Language,
                            contentDescription = null,
                            tint = ClaudeTerracotta.copy(alpha = 0.5f),
                            modifier = Modifier.size(36.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = if (tab.url.isBlank() || tab.url == "about:blank") "Home" else tab.url.substringAfter("://").substringBefore("/"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * Diagnostic Error & Stall Overlay shown when a web page fails to load or hangs.
 */
@Composable
fun BrowserDiagnosticOverlay(
    tab: BrowserTabSession,
    isDark: Boolean,
    onReload: () -> Unit,
    onSearchGoogle: () -> Unit,
    onDismiss: () -> Unit
) {
    var showDetails by remember { mutableStateOf(false) }
    val lastErr = tab.lastError
    val isStalled = tab.isStalled
    val targetUrl = lastErr?.url ?: tab.url

    val title = when {
        isStalled -> "Page Loading Stalled"
        lastErr?.description?.contains("SSL", ignoreCase = true) == true -> "SSL Security Warning"
        lastErr?.errorCode == -1 -> "Renderer Process Crashed"
        else -> "Unable to Load Page"
    }

    val description = when {
        isStalled -> "The page is taking unusually long to respond (timeout > 15s). The local server or remote site might be unresponsive."
        !lastErr?.description.isNullOrBlank() -> lastErr?.description ?: "An unexpected network or connection error occurred."
        else -> "Could not connect to the server or display the requested URL."
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                if (isDark) com.example.gemini.theme.AppColors.background.copy(alpha = 0.94f)
                else com.example.gemini.theme.AppColors.background.copy(alpha = 0.96f)
            )
            .padding(20.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = com.example.gemini.theme.AppColors.card
            ),
            border = BorderStroke(1.dp, com.example.gemini.theme.AppColors.border),
            elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 480.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Header Icon
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(ClaudeTerracotta.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isStalled) Icons.Outlined.HourglassEmpty else Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = ClaudeTerracotta,
                        modifier = Modifier.size(28.dp)
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = com.example.gemini.theme.AppColors.onBackground,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(8.dp))

                // Failing URL Pill
                if (targetUrl.isNotBlank() && targetUrl != "about:blank") {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = com.example.gemini.theme.AppColors.fill,
                        border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = targetUrl,
                            style = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                color = com.example.gemini.theme.AppColors.onBackground
                            ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            textAlign = TextAlign.Center
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }

                // Error Description
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = com.example.gemini.theme.AppColors.textSecondary,
                    textAlign = TextAlign.Center,
                    lineHeight = 20.sp
                )

                Spacer(modifier = Modifier.height(18.dp))

                // Expandable Telemetry / Console Logs
                val logCount = tab.consoleLogs.size
                val netCount = tab.networkErrors.size
                val recentLogs = remember(logCount, netCount) {
                    tab.consoleLogs.toList().takeLast(5)
                }
                if (recentLogs.isNotEmpty()) {
                    Surface(
                        onClick = { showDetails = !showDetails },
                        shape = RoundedCornerShape(8.dp),
                        color = Color.Transparent,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = if (showDetails) "Hide Diagnostic Logs" else "Show Diagnostic Logs (${recentLogs.size})",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = ClaudeTerracotta
                            )
                            Icon(
                                imageVector = if (showDetails) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = ClaudeTerracotta,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }

                    AnimatedVisibility(visible = showDetails) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = com.example.gemini.theme.AppColors.fill,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                for (log in recentLogs) {
                                    val errColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    Text(
                                        text = "[${log.level}] ${log.message}",
                                        style = TextStyle(
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            color = if (log.level == "ERROR") com.example.gemini.theme.AppColors.danger else errColor
                                        ),
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                }

                // Action Buttons Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onReload,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ClaudeTerracotta,
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f).height(42.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Reload", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }

                    OutlinedButton(
                        onClick = onSearchGoogle,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f).height(42.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Search", fontSize = 13.sp)
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Dismiss", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * Covers an AI-controlled Flow tab with an invisible touch blocker and a small see-through status pill near the
 * top, so the user can still watch the page. While the AI is working it only shows that; when the tab is locked
 * it offers a temporary unlock.
 */
@Composable
private fun BrowserAiLockOverlay(busy: Boolean, onUnlock: () -> Unit) {
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    androidx.compose.runtime.LaunchedEffect(Unit) {
        keyboardController?.hide()
        focusManager.clearFocus(force = true)
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
            },
        contentAlignment = Alignment.TopCenter
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = Color.Black.copy(alpha = 0.40f),
            modifier = Modifier.padding(top = 10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 12.dp, end = if (busy) 14.dp else 4.dp, top = 6.dp, bottom = 6.dp)
            ) {
                if (!busy) {
                    Icon(
                        imageVector = Icons.Outlined.Lock,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text(
                    text = if (busy) "AI is working…" else "Controlled by AI",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White
                )
                if (!busy) {
                    Spacer(modifier = Modifier.width(4.dp))
                    TextButton(
                        onClick = onUnlock,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("Unlock", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = com.example.gemini.theme.AppColors.warning)
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserVpnDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { BrowserVpnManager.refresh(context) }
    val vpn by BrowserVpnManager.state.collectAsState()
    var enabled by remember(vpn.proxyEnabled) { mutableStateOf(vpn.proxyEnabled) }
    var scheme by remember(vpn.proxyScheme) { mutableStateOf(vpn.proxyScheme) }
    var host by remember(vpn.proxyHost) { mutableStateOf(vpn.proxyHost) }
    var port by remember(vpn.proxyPort) { mutableStateOf(vpn.proxyPort) }
    var bypassLocal by remember(vpn.bypassLocal) { mutableStateOf(vpn.bypassLocal) }
    var feedback by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = com.example.gemini.theme.AppColors.card,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(
                    imageVector = Icons.Outlined.VpnLock,
                    contentDescription = null,
                    tint = if (vpn.isProtected) Color(0xFF16A34A) else com.example.gemini.theme.AppColors.onBackground,
                    modifier = Modifier.size(22.dp)
                )
                Text("Browser VPN & Proxy", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = com.example.gemini.theme.AppColors.onBackground)
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = com.example.gemini.theme.AppColors.fill,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (vpn.isProtected) Color(0xFF16A34A) else Color(0xFF9E9E9E))
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = vpn.statusLabel,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = com.example.gemini.theme.AppColors.onBackground,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                OutlinedButton(
                    onClick = { BrowserVpnManager.openSystemVpnSettings(context) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.Settings, null, modifier = Modifier.size(16.dp), tint = com.example.gemini.theme.AppColors.onBackground)
                    Spacer(Modifier.width(8.dp))
                    Text("Open Android VPN settings", color = com.example.gemini.theme.AppColors.onBackground, fontSize = 13.sp)
                }

                HorizontalDivider(thickness = 0.6.dp, color = com.example.gemini.theme.AppColors.border)

                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("Custom Browser Proxy", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = com.example.gemini.theme.AppColors.onBackground)
                        Text("Route in-app browser traffic through HTTP or SOCKS5", fontSize = 11.5.sp, color = com.example.gemini.theme.AppColors.textSecondary)
                    }
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }

                if (enabled || host.isNotBlank()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("http" to "HTTP", "socks5" to "SOCKS5").forEach { (id, label) ->
                            FilterChip(
                                selected = scheme == id,
                                onClick = { scheme = id },
                                label = { Text(label, fontSize = 12.sp) }
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it },
                            label = { Text("Host / IP") },
                            placeholder = { Text("127.0.0.1") },
                            singleLine = true,
                            modifier = Modifier.weight(1.7f)
                        )
                        OutlinedTextField(
                            value = port,
                            onValueChange = { port = it.filter { ch -> ch.isDigit() } },
                            label = { Text("Port") },
                            placeholder = { Text("1080") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("Bypass local addresses (localhost / LAN)", fontSize = 12.sp, color = com.example.gemini.theme.AppColors.textSecondary, modifier = Modifier.weight(1f))
                        Checkbox(checked = bypassLocal, onCheckedChange = { bypassLocal = it })
                    }
                }

                if (!vpn.proxySupported) {
                    Text(
                        "Device WebView does not support ProxyController override. Use Android VPN settings above.",
                        fontSize = 11.5.sp,
                        color = Color(0xFFB45309)
                    )
                }
                (feedback ?: vpn.lastError)?.let { err ->
                    Text(err, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val res = BrowserVpnManager.saveAndApply(context, enabled, scheme, host, port, bypassLocal)
                    if (res.isSuccess) {
                        onDismiss()
                    } else {
                        feedback = res.exceptionOrNull()?.message
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = com.example.gemini.theme.AppColors.onBackground,
                    contentColor = com.example.gemini.theme.AppColors.background
                ),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = com.example.gemini.theme.AppColors.textSecondary)
            }
        }
    )
}
