package com.example.gemini.ui.home

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.text.style.TextOverflow
import com.example.gemini.BuildConfig
import com.example.gemini.R
import com.example.gemini.data.jarvis.JarvisPreferences
import com.example.gemini.data.live.VoiceDiagnostics
import java.util.Locale
import androidx.compose.ui.res.stringResource
import com.example.gemini.ui.icons.AuraIcons
import kotlinx.coroutines.delay
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.ui.window.Dialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private val AuraInk = Color(0xFF151B2A)
private val AuraMuted = Color(0xFF8B8D98)
private val AuraBlue = Color(0xFF3478D4)

@Composable
fun AuraChatWelcome(
    onPromptSelected: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    agentHeader: (@Composable () -> Unit)? = null
) {
    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    val memories by com.example.gemini.data.memory.AuraMemoryV2.memories.collectAsState()
    val savedName = remember(memories) { com.example.gemini.data.memory.AuraMemoryV2.getRememberedUserName() }
    val heading = remember(savedName) { resolveChatWelcomeHeading(savedName) }

    val density = androidx.compose.ui.platform.LocalDensity.current
    val imeOpen = WindowInsets.ime.getBottom(density) > 0

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(top = 56.dp, bottom = if (imeOpen) 84.dp else 96.dp),
        contentAlignment = Alignment.Center
    ) {
        val showSuggestions = !imeOpen && maxHeight >= 220.dp

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (agentHeader != null) {
                agentHeader()
                Spacer(Modifier.height(14.dp))
            }
            Text(
                heading,
                color = if (isDark) Color(0xFFEDEDED) else Color(0xFF171717),
                fontSize = 28.sp,
                lineHeight = 36.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )

            if (showSuggestions) {
                Spacer(Modifier.height(24.dp))
                val suggestions = listOf(
                    "Create a mobile web app",
                    "Analyze code and fix bugs",
                    "Design a landing page"
                )
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    suggestions.forEach { prompt ->
                        AuraSuggestionPillChip(
                            text = prompt,
                            isDark = isDark,
                            onClick = { onPromptSelected(prompt) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun AuraSuggestionPillChip(
    text: String,
    isDark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.98f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "chip_scale"
    )

    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(22.dp),
        color = if (isDark) MaterialTheme.colorScheme.surfaceContainerHigh else Color.White,
        border = BorderStroke(1.dp, if (isDark) Color.White.copy(alpha = 0.12f) else Color(0xFFE6E5E1)),
        shadowElevation = 0.dp,
        modifier = modifier
            .wrapContentWidth()
            .height(44.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 20.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = text,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun AutoFitVoiceLineText(
    text: String,
    color: Color,
    maxFontSizeSp: Float,
    minFontSizeSp: Float,
    fontWeight: FontWeight = FontWeight.Bold,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val baseStyle = LocalTextStyle.current
    val density = LocalDensity.current
    var availableWidthPx by remember { mutableIntStateOf(0) }

    val (fittedSizeSp, fitsOnSingleLine) = remember(
        text,
        availableWidthPx,
        maxFontSizeSp,
        minFontSizeSp,
        fontWeight,
        baseStyle.fontFamily,
        density.density,
        density.fontScale
    ) {
        if (availableWidthPx <= 0) {
            maxFontSizeSp to true
        } else {
            var low = minFontSizeSp
            var high = maxFontSizeSp

            fun fits(sizeSp: Float): Boolean {
                val result = textMeasurer.measure(
                    text = text,
                    style = baseStyle.copy(
                        fontSize = sizeSp.sp,
                        fontWeight = fontWeight
                    ),
                    maxLines = 1,
                    softWrap = false
                )
                return result.size.width <= availableWidthPx && !result.hasVisualOverflow
            }

            if (fits(high)) {
                high to true
            } else if (!fits(low)) {
                low to false
            } else {
                repeat(10) {
                    val mid = (low + high) / 2f
                    if (fits(mid)) low = mid else high = mid
                }
                low to true
            }
        }
    }

    Text(
        text = text,
        style = baseStyle.copy(
            color = color,
            fontSize = fittedSizeSp.sp,
            lineHeight = (fittedSizeSp * 1.18f).sp,
            fontWeight = fontWeight,
            textAlign = TextAlign.Center
        ),
        maxLines = if (fitsOnSingleLine) 1 else Int.MAX_VALUE,
        softWrap = !fitsOnSingleLine,
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { availableWidthPx = it.width }
    )
}

@Composable
private fun AutoFitVoicePillText(
    text: String,
    color: Color,
    maxTextWidth: Dp,
    maxFontSizeSp: Float,
    minFontSizeSp: Float,
    fontWeight: FontWeight = FontWeight.SemiBold,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val baseStyle = LocalTextStyle.current
    val density = LocalDensity.current
    val availableWidthPx = with(density) { maxTextWidth.roundToPx() }.coerceAtLeast(1)

    val fittedSizeSp = remember(
        text,
        availableWidthPx,
        maxFontSizeSp,
        minFontSizeSp,
        fontWeight,
        baseStyle.fontFamily,
        density.density,
        density.fontScale
    ) {
        var low = minFontSizeSp
        var high = maxFontSizeSp

        fun fits(sizeSp: Float): Boolean {
            val result = textMeasurer.measure(
                text = text,
                style = baseStyle.copy(
                    fontSize = sizeSp.sp,
                    fontWeight = fontWeight
                ),
                maxLines = 1,
                softWrap = false
            )
            return result.size.width <= availableWidthPx && !result.hasVisualOverflow
        }

        if (fits(high)) {
            high
        } else if (!fits(low)) {
            low
        } else {
            repeat(10) {
                val mid = (low + high) / 2f
                if (fits(mid)) low = mid else high = mid
            }
            low
        }
    }

    Text(
        text = text,
        style = baseStyle.copy(
            color = color,
            fontSize = fittedSizeSp.sp,
            lineHeight = (fittedSizeSp * 1.15f).sp,
            fontWeight = fontWeight
        ),
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.widthIn(max = maxTextWidth)
    )
}

@Composable
fun AuraVoiceWelcome(
    userName: String? = null,
    isPaused: Boolean = false,
    onActionTap: () -> Unit,
    onActionDoubleTap: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    val livePhase by com.example.gemini.data.live.AuraLiveVoiceManager.phase.collectAsState()
    val aecUnavailableBanner by com.example.gemini.data.live.AuraLiveVoiceManager.aecUnavailableBanner.collectAsState()
    val voiceBridgeMode by com.example.gemini.data.live.AuraLiveVoiceManager.voiceBridgeMode.collectAsState()

    val greetingName = resolveVoiceDisplayName(userName)
    val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
    val timeGreeting = resolveVoiceTimeGreeting(hour)
    val headingColor = if (isDark) Color(0xFFEDEDED) else AuraInk

    val legacyPhase = when (livePhase) {
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.LISTENING -> com.example.gemini.data.jarvis.JarvisController.Phase.LISTENING
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.THINKING,
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.WORKING -> com.example.gemini.data.jarvis.JarvisController.Phase.THINKING
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.SPEAKING -> com.example.gemini.data.jarvis.JarvisController.Phase.SPEAKING
        else -> com.example.gemini.data.jarvis.JarvisController.Phase.IDLE
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp)
    ) {
        val orbSize = if (maxHeight < 430.dp) {
            (maxHeight - 168.dp).coerceIn(150.dp, 260.dp)
        } else {
            264.dp
        }
        val topOffset = if (maxHeight < 430.dp) 14.dp else 44.dp

        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(topOffset))

            // Top: 2-line Greeting + Full Name only (dynamic status lives in the center action button)
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                AutoFitVoiceLineText(
                    text = timeGreeting,
                    color = headingColor,
                    maxFontSizeSp = 28f,
                    minFontSizeSp = 20f,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(4.dp))
                AutoFitVoiceLineText(
                    text = greetingName,
                    color = headingColor,
                    maxFontSizeSp = 28f,
                    minFontSizeSp = 12f,
                    fontWeight = FontWeight.Bold
                )
                if (voiceBridgeMode != com.example.gemini.data.live.VoiceBridgeMode.NORMAL) {
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF16A34A))
                            .clickable {
                                com.example.gemini.data.live.AuraLiveVoiceManager.setVoiceBridgeMode(
                                    mode = com.example.gemini.data.live.VoiceBridgeMode.NORMAL,
                                    announceToSocket = true,
                                    source = "voice_tab_dot"
                                )
                            }
                    )
                }
                if (aecUnavailableBanner) {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = com.example.gemini.theme.AppColors.warningContainer,
                        border = BorderStroke(1.dp, com.example.gemini.theme.AppColors.warning.copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = stringResource(R.string.voice_aec_headphones_hint),
                            fontSize = 11.5.sp,
                            color = if (isDark) com.example.gemini.theme.AppColors.warning else Color(0xFF7A4100),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            // Center: Voice Orb cleanly centered in remaining viewport weight(1f)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(orbSize)
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { onActionTap() },
                                onDoubleTap = { onActionDoubleTap() }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    com.example.gemini.ui.components.AuraOrbView(
                        modifier = Modifier.fillMaxSize(),
                        phase = legacyPhase,
                        livePhase = livePhase,
                        isPaused = isPaused,
                        onOrbTapped = onActionTap
                    )
                }
            }
        }
    }
}

@Composable
fun AuraHomeModeSwitcher(isVoice: Boolean, onSelect: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    com.example.gemini.ui.components.AuraModeToggle(
        currentMode = if (isVoice) "voice" else "chat",
        onModeSelected = { onSelect(it == "voice") },
        modifier = modifier
    )
}

@Composable
fun AuraVoiceActions(
    autoSend: Boolean,
    onActionTap: () -> Unit,
    onActionDoubleTap: () -> Unit = {},
    onScreen: () -> Unit,
    onToggleAuto: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    val livePhase by com.example.gemini.data.live.AuraLiveVoiceManager.phase.collectAsState()
    val liveStatus by com.example.gemini.data.live.AuraLiveVoiceManager.statusText.collectAsState()
    val isSharing by com.example.gemini.data.vision.ScreenCaptureManager.getInstance().isSharing.collectAsState()
    val currentLang by com.example.gemini.data.voice.AgyVoicePreferences.language.collectAsState()
    var showLanguageDialog by remember { mutableStateOf(false) }

    val isLiveActive = com.example.gemini.data.live.AuraLiveVoiceManager.isLive()
    val (fallbackStatusLabel, accentColor, iconVector) = when (livePhase) {
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.CONNECTING ->
            Triple("Connecting…", Color(0xFFD97706), Icons.Default.HourglassEmpty)
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.IDLE_READY ->
            Triple("Speak to ask", Color(0xFF475569), Icons.Rounded.Mic)
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.LISTENING ->
            Triple("Listening…", Color(0xFF16A34A), Icons.Rounded.Mic)
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.THINKING ->
            Triple("Thinking…", Color(0xFF8B5CF6), Icons.Default.HourglassEmpty)
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.WORKING ->
            Triple("Working…", Color(0xFFD97706), Icons.Default.HourglassEmpty)
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.SPEAKING ->
            Triple("Speaking…", Color(0xFF2563EB), Icons.Filled.VolumeUp)
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.MUTED ->
            Triple("Muted", Color(0xFFDC2626), Icons.Filled.MicOff)
        com.example.gemini.data.live.AuraLiveVoiceManager.Phase.IDLE ->
            if (isLiveActive) Triple("Speak to ask", Color(0xFF475569), Icons.Rounded.Mic)
            else Triple("Start", AuraBlue, Icons.Rounded.Mic)
    }
    // Use the manager's single source of truth for live statuses so stuck/hearing/standby
    // states are visible instead of always collapsing to a static "Listening…".
    val statusLabel = if (livePhase != com.example.gemini.data.live.AuraLiveVoiceManager.Phase.IDLE &&
        liveStatus.isNotBlank()
    ) {
        liveStatus
    } else {
        fallbackStatusLabel
    }

    val languageLabel = remember(currentLang) {
        if (currentLang == com.example.gemini.data.voice.AgyVoicePreferences.LANGUAGE_AUTO) "Auto"
        else com.example.gemini.data.voice.AgyVoicePreferences.languages.firstOrNull { it.first == currentLang }?.second ?: "Language"
    }

    val centerButtonShape = RoundedCornerShape(28.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 0.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier.width(68.dp),
            contentAlignment = Alignment.Center
        ) {
            VoiceSideAction(
                icon = Icons.Outlined.DesktopWindows,
                label = if (isSharing) "Sharing" else "Screen",
                iconTint = if (isSharing) Color(0xFF16A34A) else AuraIcons.Ink,
                onClick = onScreen
            )
        }

        // Offset center pill down slightly so side circular actions sit naturally elevated (~14dp higher).
        // Constrain it strictly to the remaining weighted slot so long statuses never squeeze side buttons.
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .padding(top = 14.dp),
            contentAlignment = Alignment.Center
        ) {
            val budgets = computeVoiceActionBarWidths(middleAvailableWidthDp = maxWidth.value)
            val maxPillWidth = budgets.pillMaxWidthDp.dp
            val minPillWidth = budgets.pillMinWidthDp.dp
            val maxLabelWidth = budgets.pillMaxTextWidthDp.dp

            Surface(
                shape = centerButtonShape,
                color = if (isDark) MaterialTheme.colorScheme.surfaceContainer else Color.White,
                border = if (isDark) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
                shadowElevation = if (isDark) 0.dp else 3.dp,
                modifier = Modifier
                    .widthIn(min = minPillWidth, max = maxPillWidth)
                    .height(56.dp)
                    .clip(centerButtonShape)
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { onActionTap() },
                            onDoubleTap = { onActionDoubleTap() }
                        )
                    }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = iconVector,
                        contentDescription = statusLabel,
                        tint = accentColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    AutoFitVoicePillText(
                        text = statusLabel,
                        color = accentColor,
                        maxTextWidth = maxLabelWidth,
                        maxFontSizeSp = 15f,
                        minFontSizeSp = 11.5f,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        Box(
            modifier = Modifier.width(68.dp),
            contentAlignment = Alignment.Center
        ) {
            VoiceSideAction(
                icon = AuraIcons.Globe,
                label = languageLabel,
                iconTint = if (currentLang != com.example.gemini.data.voice.AgyVoicePreferences.LANGUAGE_AUTO) Color(0xFF2F6FED) else AuraIcons.Ink,
                onClick = { showLanguageDialog = true }
            )
        }
    }

    if (showLanguageDialog) {
        VoiceLanguagePickerModal(
            currentLang = currentLang,
            onSelect = { tag ->
                com.example.gemini.data.voice.AgyVoicePreferences.setLanguage(tag)
                com.example.gemini.data.live.AuraLiveVoiceManager.onSpokenLanguageChanged(tag)
                showLanguageDialog = false
            },
            onDismiss = { showLanguageDialog = false }
        )
    }
}

@Composable
fun VoiceLanguagePickerModal(
    currentLang: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = com.example.gemini.theme.AppColors.card,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)),
            shadowElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Spoken Language",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = AuraIcons.Close,
                            contentDescription = "Close",
                            tint = AuraIcons.Ink,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                val options = listOf(
                    Triple(com.example.gemini.data.voice.AgyVoicePreferences.LANGUAGE_AUTO, "Auto Detect", "Phone system language")
                ) + com.example.gemini.data.voice.AgyVoicePreferences.languages

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    options.forEach { (tag, label, desc) ->
                        val isSelected = currentLang == tag
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = if (isSelected) BorderStroke(1.dp, Color(0xFF2F6FED).copy(alpha = 0.4f)) else null,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onSelect(tag) }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = label,
                                        fontSize = 15.sp,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = desc,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (isSelected) {
                                    Icon(
                                        imageVector = AuraIcons.Check,
                                        contentDescription = "Selected",
                                        tint = Color(0xFF2F6FED),
                                        modifier = Modifier.size(18.dp)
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

@Composable
private fun VoiceSideAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    iconTint: Color = AuraIcons.Ink,
    onClick: () -> Unit
) {
    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth()
    ) {
        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = if (isDark) MaterialTheme.colorScheme.surfaceContainer else Color.White,
            border = if (isDark) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
            shadowElevation = if (isDark) 0.dp else 3.dp,
            modifier = Modifier.size(56.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = iconTint,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}
