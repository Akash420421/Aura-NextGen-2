package com.example.gemini.ui.browser

import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebSettings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import com.example.gemini.theme.AppColors
import com.example.gemini.theme.ClaudeTerracotta
import com.example.gemini.theme.isAppInDarkTheme
import com.example.gemini.ui.browser.mcp.BrowserAgentIndicator
import com.example.gemini.ui.browser.mcp.BrowserAgentLock
import com.example.gemini.ui.browser.mcp.BrowserAgentLockOverlay
import com.example.gemini.ui.browser.mcp.BrowserAgentOverlay
import com.example.gemini.ui.browser.mcp.BrowserJsDialogCard
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Clean Floating "Small Window" browser overlay shown over Chat/Voice/other Aura screens.
 *
 * Intentionally hides the browser URL bar and bottom navigation bar so the webpage gets max
 * clarity, providing only a slim draggable header (Minimize / Fullscreen / Close), live agent
 * cursor overlay, and bottom corner resize grips.
 */
@Composable
fun FloatingBrowserOverlay(
    isFullBrowserVisible: Boolean,
    onExpandFullScreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (isFullBrowserVisible) return
    val floating by FloatingBrowserState.state.collectAsState()
    if (floating.mode == FloatingBrowserState.Mode.HIDDEN) return

    val sessionManager = BrowserSessionManager.instance
    val tab = floating.tabId?.let { sessionManager.getTab(it) } ?: sessionManager.getActiveTab() ?: return
    val isDarkTheme = isAppInDarkTheme()
    val density = LocalDensity.current
    val agentState = BrowserAgentIndicator.state(tab.id)
    var agentTick by remember(tab.id) { mutableStateOf(0L) }
    LaunchedEffect(tab.id, agentState?.activeUntil) {
        val until = agentState?.activeUntil ?: 0L
        val left = until - android.os.SystemClock.uptimeMillis()
        if (left > 0L) {
            delay(left + 20L)
            agentTick = android.os.SystemClock.uptimeMillis()
        }
    }
    val activeAgentLabel = remember(agentState?.label, agentState?.activeUntil, agentTick) {
        agentState?.takeIf { it.activeUntil > android.os.SystemClock.uptimeMillis() }
            ?.label?.takeIf { it.isNotBlank() }
    }
    var liveUrl by remember(tab.id) { mutableStateOf(tab.webView?.url ?: tab.url) }
    var canGoBack by remember(tab.id) { mutableStateOf(tab.webView?.canGoBack() == true) }
    LaunchedEffect(tab.id, tab.url, tab.progress, tab.isLoading) {
        liveUrl = tab.webView?.url?.takeIf { it.isNotBlank() } ?: tab.url
        canGoBack = tab.webView?.canGoBack() == true
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.systemBars)
            .imePadding()
            .zIndex(118f)
    ) {
        val containerW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val containerH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val marginPx = with(density) { 8.dp.toPx() }

        if (floating.mode == FloatingBrowserState.Mode.FLOATING_MINIMIZED) {
            val bubbleSizeDp = 50.dp
            val bubblePx = with(density) { bubbleSizeDp.toPx() }
            val bubbleWFrac = (bubblePx + marginPx) / containerW
            val bubbleHFrac = (bubblePx + marginPx) / containerH
            val bx = (floating.bubbleXFraction * containerW).coerceIn(marginPx, (containerW - bubblePx - marginPx).coerceAtLeast(marginPx))
            val by = (floating.bubbleYFraction * containerH).coerceIn(marginPx, (containerH - bubblePx - marginPx).coerceAtLeast(marginPx))

            Surface(
                shape = CircleShape,
                color = AppColors.card,
                border = BorderStroke(
                    1.5.dp,
                    if (activeAgentLabel != null) ClaudeTerracotta else AppColors.border
                ),
                shadowElevation = 10.dp,
                modifier = Modifier
                    .offset { IntOffset(bx.roundToInt(), by.roundToInt()) }
                    .size(bubbleSizeDp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape)
                        .pointerInput(containerW, containerH) {
                            detectDragGestures { change, drag ->
                                change.consume()
                                val cur = FloatingBrowserState.state.value
                                val nextX = cur.bubbleXFraction + (drag.x / containerW)
                                val nextY = cur.bubbleYFraction + (drag.y / containerH)
                                FloatingBrowserState.updateBubbleOffset(nextX, nextY, bubbleWFrac, bubbleHFrac)
                            }
                        }
                        .clickable { FloatingBrowserState.restoreFromMinimized() }
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Public,
                        contentDescription = "Open floating browser",
                        tint = if (activeAgentLabel != null) ClaudeTerracotta else AppColors.onBackground,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            return@BoxWithConstraints
        }

        val winW = (floating.widthFraction * containerW).coerceIn(
            with(density) { 210.dp.toPx() },
            (containerW - marginPx * 2f).coerceAtLeast(with(density) { 210.dp.toPx() })
        )
        val winH = (floating.heightFraction * containerH).coerceIn(
            with(density) { 230.dp.toPx() },
            (containerH - marginPx * 2f).coerceAtLeast(with(density) { 230.dp.toPx() })
        )
        val winWdp = with(density) { winW.toDp() }
        val winHdp = with(density) { winH.toDp() }
        val posX = (floating.xFraction * containerW).coerceIn(marginPx, (containerW - winW - marginPx).coerceAtLeast(marginPx))
        val posY = (floating.yFraction * containerH).coerceIn(marginPx, (containerH - winH - marginPx).coerceAtLeast(marginPx))

        val hostLabel = rememberDomainLabel(liveUrl.ifBlank { tab.url }, tab.title)

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = if (isDarkTheme) Color(0xFF161618) else Color.White,
            border = BorderStroke(
                width = if (activeAgentLabel != null) 1.5.dp else 1.dp,
                color = if (activeAgentLabel != null) ClaudeTerracotta.copy(alpha = 0.8f) else AppColors.border
            ),
            shadowElevation = 16.dp,
            modifier = Modifier
                .offset { IntOffset(posX.roundToInt(), posY.roundToInt()) }
                .size(width = winWdp, height = winHdp)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Slim draggable window handle with only Minimize, Fullscreen, and Close controls
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(32.dp)
                            .background(if (isDarkTheme) Color(0xFF1E1F23) else Color(0xFFF6F6F7))
                            .pointerInput(containerW, containerH) {
                                detectDragGestures { change, drag ->
                                    change.consume()
                                    val cur = FloatingBrowserState.state.value
                                    FloatingBrowserState.updateNormalizedOffset(
                                        xFraction = cur.xFraction + (drag.x / containerW),
                                        yFraction = cur.yFraction + (drag.y / containerH)
                                    )
                                }
                            }
                            .padding(horizontal = 8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        activeAgentLabel != null -> ClaudeTerracotta
                                        tab.isLoading -> Color(0xFF3B82F6)
                                        else -> Color(0xFF22C55E)
                                    }
                                )
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = activeAgentLabel ?: hostLabel,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = AppColors.onBackground.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(4.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            WindowControlCircle(
                                icon = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = "Go back",
                                isDarkTheme = isDarkTheme,
                                enabled = canGoBack,
                                onClick = { tab.webView?.takeIf { it.canGoBack() }?.goBack() }
                            )
                            WindowControlCircle(
                                icon = Icons.Outlined.Remove,
                                contentDescription = "Minimize browser window",
                                isDarkTheme = isDarkTheme,
                                onClick = { FloatingBrowserState.minimize() }
                            )
                            WindowControlCircle(
                                icon = Icons.Outlined.OpenInFull,
                                contentDescription = "Expand browser fullscreen",
                                isDarkTheme = isDarkTheme,
                                onClick = {
                                    sessionManager.markMediaPlayingBeforeReparent(tab)
                                    FloatingBrowserState.onEnteredFullScreenBrowser()
                                    sessionManager.switchTab(tab.id)
                                    onExpandFullScreen()
                                }
                            )
                            WindowControlCircle(
                                icon = Icons.Outlined.Close,
                                contentDescription = "Close floating window",
                                isDarkTheme = isDarkTheme,
                                onClick = { FloatingBrowserState.close() }
                            )
                        }
                    }

                    if (tab.isLoading) {
                        LinearProgressIndicator(
                            progress = { (tab.progress / 100f).coerceIn(0.08f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.dp),
                            color = ClaudeTerracotta,
                            trackColor = Color.Transparent
                        )
                    }

                    // Clean WebView viewport (no URL bar, no bottom nav toolbar)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        key(tab.id) {
                            SideEffect {
                                tab.isOnScreen = true
                            }
                            AndroidView(
                                factory = { ctx ->
                                    sessionManager.markMediaPlayingBeforeReparent(tab)
                                    val wv = sessionManager.ensureWebViewAttached(ctx, tab, isDarkTheme)
                                    (wv.parent as? ViewGroup)?.removeView(wv)
                                    wv.layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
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
                                    val reparented = wv.parent != container
                                    if (reparented) {
                                        sessionManager.markMediaPlayingBeforeReparent(tab)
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
                                    wv.onResume()
                                    if (reparented && tab.mediaWasPlayingBeforeReparent) {
                                        sessionManager.resumeMediaAfterReparent(tab, wv)
                                    }
                                },
                                onRelease = { container ->
                                    container.removeAllViews()
                                },
                                modifier = Modifier.fillMaxSize()
                            )

                            BrowserAgentOverlay(tab.id, topInset = 6.dp)
                            if (tab.agentLocked) {
                                BrowserAgentLockOverlay(
                                    onUnlock = { BrowserAgentLock.unlockByUser(tab) }
                                )
                            }
                            BrowserJsDialogCard(tab)
                        }
                    }
                }

                // Subtle Bottom-Right Corner Resize Handle
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(26.dp)
                        .pointerInput(containerW, containerH) {
                            detectDragGestures { change, drag ->
                                change.consume()
                                val cur = FloatingBrowserState.state.value
                                FloatingBrowserState.updateNormalizedSize(
                                    widthFraction = cur.widthFraction + (drag.x / containerW),
                                    heightFraction = cur.heightFraction + (drag.y / containerH)
                                )
                            }
                        }
                        .padding(5.dp),
                    contentAlignment = Alignment.BottomEnd
                ) {
                    ResizeCornerGrip(color = AppColors.onBackground.copy(alpha = 0.45f))
                }

                // Subtle Bottom-Left Corner Resize Handle
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .size(26.dp)
                        .pointerInput(containerW, containerH) {
                            detectDragGestures { change, drag ->
                                change.consume()
                                val cur = FloatingBrowserState.state.value
                                val dw = -(drag.x / containerW)
                                val dh = drag.y / containerH
                                val nextW = (cur.widthFraction + dw).coerceIn(
                                    FloatingBrowserState.MIN_WIDTH_FRACTION,
                                    FloatingBrowserState.MAX_WIDTH_FRACTION
                                )
                                val appliedDw = nextW - cur.widthFraction
                                FloatingBrowserState.updateNormalizedSize(
                                    widthFraction = nextW,
                                    heightFraction = cur.heightFraction + dh
                                )
                                FloatingBrowserState.updateNormalizedOffset(
                                    xFraction = cur.xFraction - appliedDw,
                                    yFraction = cur.yFraction
                                )
                            }
                        }
                        .padding(5.dp),
                    contentAlignment = Alignment.BottomStart
                ) {
                    ResizeCornerGrip(color = AppColors.onBackground.copy(alpha = 0.35f), mirrored = true)
                }
            }
        }
    }
}

@Composable
private fun WindowControlCircle(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    isDarkTheme: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = if (isDarkTheme) Color(0xFF2B2D33) else Color(0xFFE7E8EC),
        modifier = Modifier.size(20.dp)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = AppColors.onBackground.copy(alpha = if (enabled) 0.85f else 0.30f),
                modifier = Modifier.size(13.dp)
            )
        }
    }
}

@Composable
private fun ResizeCornerGrip(color: Color, mirrored: Boolean = false) {
    Canvas(modifier = Modifier.size(12.dp)) {
        val stroke = 1.6.dp.toPx()
        val w = size.width
        val h = size.height
        if (!mirrored) {
            drawLine(color, Offset(w * 0.3f, h), Offset(w, h * 0.3f), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(color, Offset(w * 0.65f, h), Offset(w, h * 0.65f), strokeWidth = stroke, cap = StrokeCap.Round)
        } else {
            drawLine(color, Offset(0f, h * 0.3f), Offset(w * 0.7f, h), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(color, Offset(0f, h * 0.65f), Offset(w * 0.35f, h), strokeWidth = stroke, cap = StrokeCap.Round)
        }
    }
}

private fun rememberDomainLabel(url: String, title: String): String {
    val host = runCatching { Uri.parse(url).host?.removePrefix("www.") }.getOrNull().orEmpty()
    if (host.isNotBlank()) return host
    return title.trim().ifBlank { "Browser" }
}
