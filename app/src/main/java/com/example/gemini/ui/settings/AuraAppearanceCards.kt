package com.example.gemini.ui.settings

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.FontDownload
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.BuildConfig
import com.example.gemini.theme.AppFontScale
import com.example.gemini.theme.AuraVisualPrefs
import com.example.gemini.theme.LocalAppFontScale
import com.example.gemini.theme.ThemeManager
import com.example.gemini.theme.isAppInDarkTheme
import com.example.gemini.ui.components.AppIconImage
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.ClaudeAccent
import kotlin.math.roundToInt

private data class AccentSwatch(val id: String, val label: String, val color: Color)

private val AURA_ACCENT_SWATCHES = listOf(
    AccentSwatch("terracotta", "Coral", Color(0xFFD97757)),
    AccentSwatch("blue", "Ocean", Color(0xFF2563EB)),
    AccentSwatch("violet", "Iris", Color(0xFF7C3AED)),
    AccentSwatch("emerald", "Mint", Color(0xFF059669)),
    AccentSwatch("slate", "Mono", Color(0xFF18181B))
)

/**
 * Compact styled "AuraAI" branding header card at the top of Settings.
 * Subtle soft glass border & 3D shadow elevation; opens the About screen on tap.
 */
@Composable
internal fun AuraBrandHeaderCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = isAppInDarkTheme()
    val glassOn = AuraVisualPrefs.liquidGlassEnabled
    val cardColor = com.example.gemini.theme.AppColors.card
    val borderColor = if (glassOn) {
        AuraVisualPrefs.glassBorder(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f), isDark)
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.12f else 0.08f)
    }
    val shadowSpot = if (glassOn) Color.Transparent else if (isDark) Color(0x55000000) else Color(0x1E0F172A)
    val sheenEnd = if (glassOn) cardColor.copy(alpha = 0.72f) else cardColor

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = cardColor,
        border = BorderStroke(0.9.dp, borderColor),
        modifier = modifier
            .fillMaxWidth()
            .shadow(elevation = if (glassOn) 0.dp else 6.dp, shape = RoundedCornerShape(18.dp), spotColor = shadowSpot)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.linearGradient(listOf(cardColor, sheenEnd)))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .shadow(elevation = 4.dp, shape = RoundedCornerShape(13.dp), spotColor = shadowSpot)
                    .clip(RoundedCornerShape(13.dp))
                    .background(Color.White)
            ) {
                AppIconImage(
                    contentDescription = "AuraAI",
                    modifier = Modifier.fillMaxSize()
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "AuraAI",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = ClaudeAccent.copy(alpha = 0.12f)
                    ) {
                        Text(
                            text = "v${BuildConfig.VERSION_NAME}",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ClaudeAccent,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "About, updates & what's new",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f),
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

/**
 * Aura theme card: live System / Pure White / Pure Black switcher, OLED pure-black toggle and accent swatches.
 */
@Composable
internal fun AuraThemePaletteCard(
    cardBg: Color,
    cardBorder: BorderStroke
) {
    val context = LocalContext.current
    LaunchedEffect(context) { AuraVisualPrefs.init(context) }
    val selectedAccent = AuraVisualPrefs.accentPresetId
    val mode = ThemeManager.modeState
    val pureBlack = ThemeManager.pureBlackDark
    val activeAccent = AURA_ACCENT_SWATCHES.firstOrNull { it.id == selectedAccent }?.color ?: ClaudeAccent

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = cardBg,
        border = cardBorder,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Outlined.Palette, contentDescription = null, tint = activeAccent, modifier = Modifier.size(18.dp))
                Text(
                    text = "Theme & Colors",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    Triple("LIGHT", "Pure White", Color(0xFFFFFFFF) to Color(0xFF0F172A)),
                    Triple("DARK", if (pureBlack) "Pure Black" else "Dark", (if (pureBlack) Color(0xFF000000) else Color(0xFF141622)) to Color(0xFFF4F4F5)),
                    Triple("SYSTEM", "System", Color(0xFF8E9AAF) to Color(0xFFFFFFFF))
                ).forEach { (id, label, colors) ->
                    val isSelected = mode.equals(id, ignoreCase = true)
                    val borderCol by animateColorAsState(
                        if (isSelected) activeAccent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
                        tween(180),
                        label = "theme_tile_border"
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .border(if (isSelected) 2.dp else 1.dp, borderCol, RoundedCornerShape(14.dp))
                            .clickable { ThemeManager.setMode(id) }
                            .padding(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (id == "SYSTEM") Brush.linearGradient(listOf(Color(0xFFFFFFFF), Color(0xFF0A0A0D)))
                                    else Brush.linearGradient(listOf(colors.first, colors.first))
                                )
                                .border(0.6.dp, Color(0x28000000), RoundedCornerShape(10.dp))
                        ) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterStart)
                                    .padding(start = 8.dp)
                                    .size(width = 26.dp, height = 7.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(colors.second.copy(alpha = 0.85f))
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(6.dp)
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(activeAccent)
                            )
                        }
                        Text(
                            text = label,
                            fontSize = 11.5.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                            maxLines = 1
                        )
                    }
                }
            }

            if (mode.equals("DARK", ignoreCase = true) || mode.equals("SYSTEM", ignoreCase = true)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Pure Black (OLED)",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "True #000000 background with soft dark cards",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f)
                        )
                    }
                    Switch(
                        checked = pureBlack,
                        onCheckedChange = { ThemeManager.updatePureBlackDark(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = activeAccent,
                            checkedTrackColor = activeAccent.copy(alpha = 0.35f)
                        )
                    )
                }
            }

            HorizontalDivider(thickness = 0.6.dp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Accent",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AURA_ACCENT_SWATCHES.forEach { swatch ->
                        val active = swatch.id == selectedAccent
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(swatch.color)
                                .border(
                                    width = if (active) 2.5.dp else 1.dp,
                                    color = if (active) MaterialTheme.colorScheme.onSurface else Color(0x22000000),
                                    shape = CircleShape
                                )
                                .clickable {
                                    AuraVisualPrefs.setAccentPreset(context, swatch.id)
                                    AppToastHelper.showToast("${swatch.label} accent applied", ChatToastType.SUCCESS)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            if (active) {
                                Icon(
                                    Icons.Rounded.Check,
                                    contentDescription = swatch.label,
                                    tint = Color.White,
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

/**
 * Aura text size card with App | Chat sliding tabs, live preview, slider, Reset & Apply.
 */
@Composable
internal fun AuraTextSizeCard(
    chatFontScale: Float,
    cardBg: Color,
    cardBorder: BorderStroke,
    onSetChatFontScale: (Float) -> Unit,
    onApplyAppFontScale: (Float) -> Unit
) {
    val appliedApp = LocalAppFontScale.current
    var pendingApp by remember(appliedApp) { mutableFloatStateOf(appliedApp) }
    var pendingChat by remember(chatFontScale) { mutableFloatStateOf(chatFontScale) }
    var showChatTab by rememberSaveable { mutableStateOf(false) }

    val activeScale = if (showChatTab) pendingChat else pendingApp
    val customFont = AuraVisualPrefs.customFontFamily

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = cardBg,
        border = cardBorder,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Text Size (${(activeScale * 100).roundToInt()}%)",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                // Sliding App | Chat segmented pill
                val isDark = isAppInDarkTheme()
                BoxWithConstraints(
                    modifier = Modifier
                        .width(136.dp)
                        .height(32.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (isDark) Color(0xFF26262A) else Color(0xFFECEEF2))
                        .padding(3.dp)
                ) {
                    val tabWidth = maxWidth / 2
                    val tabWidthPx = with(LocalDensity.current) { tabWidth.toPx() }
                    val fraction by animateFloatAsState(
                        targetValue = if (showChatTab) 1f else 0f,
                        animationSpec = spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow),
                        label = "text_size_tab"
                    )
                    Box(
                        modifier = Modifier
                            .graphicsLayer { translationX = fraction * tabWidthPx }
                            .width(tabWidth)
                            .fillMaxHeight()
                            .shadow(if (isDark) 0.dp else 2.dp, RoundedCornerShape(50), spotColor = Color(0x22000000))
                            .clip(RoundedCornerShape(50))
                            .background(if (isDark) Color(0xFF3A3A40) else Color.White)
                    )
                    Row(modifier = Modifier.fillMaxSize()) {
                        listOf(false to "App", true to "Chat").forEach { (isChat, label) ->
                            val selected = showChatTab == isChat
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(50))
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null
                                    ) { showChatTab = isChat },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) (if (isDark) Color.White else Color(0xFF0F172A)) else (if (isDark) Color(0xFFA1A1AA) else Color(0xFF64748B))
                                )
                            }
                        }
                    }
                }
            }

            // Live preview box
            val baseDensity = LocalDensity.current
            val previewFontScale = if (showChatTab) {
                (baseDensity.fontScale / appliedApp.coerceAtLeast(0.5f)) * pendingChat
            } else {
                baseDensity.fontScale * (pendingApp / appliedApp.coerceAtLeast(0.5f))
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                    .padding(12.dp)
            ) {
                CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, previewFontScale)) {
                    if (!showChatTab) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Appearance & Layout",
                                fontFamily = customFont,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Menus, cards, settings and lists use this size across AuraAI.",
                                fontFamily = customFont,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.End)
                                    .clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp))
                                    .background(if (isAppInDarkTheme()) Color(0xFF2D2D34) else Color(0xFFECEEF2))
                                    .padding(horizontal = 12.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = "How clean is this preview?",
                                    fontFamily = customFont,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Text(
                                text = "Smooth, crisp, and tailored to your reading comfort.",
                                fontFamily = customFont,
                                fontSize = 13.5.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surface)
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = "val app = \"AuraAI\"",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                                )
                            }
                        }
                    }
                }
            }

            // Slider
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("A", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                Spacer(Modifier.width(10.dp))
                Slider(
                    value = activeScale,
                    onValueChange = { raw ->
                        val snapped = (raw * 20).roundToInt() / 20f
                        if (showChatTab) pendingChat = snapped else pendingApp = snapped
                    },
                    valueRange = AppFontScale.MIN..AppFontScale.MAX,
                    steps = 10,
                    modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(
                        thumbColor = ClaudeAccent,
                        activeTrackColor = ClaudeAccent
                    )
                )
                Spacer(Modifier.width(10.dp))
                Text("A", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
            }

            // Reset / Apply
            val canReset = if (showChatTab) pendingChat != 1f else pendingApp != 1f
            val canApply = if (showChatTab) pendingChat != chatFontScale else pendingApp != appliedApp
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        if (showChatTab) pendingChat = 1f else pendingApp = 1f
                    },
                    enabled = canReset
                ) {
                    Text(
                        "Reset",
                        color = if (canReset) ClaudeAccent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
                    )
                }
                Button(
                    onClick = {
                        if (showChatTab) {
                            onSetChatFontScale(pendingChat)
                            AppToastHelper.showToast("Chat text size updated", ChatToastType.SUCCESS)
                        } else {
                            onApplyAppFontScale(pendingApp)
                        }
                    },
                    enabled = canApply,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeAccent, contentColor = Color.White)
                ) {
                    Text("Apply")
                }
            }
        }
    }
}

/**
 * Custom Fonts card: import any .ttf / .otf font from device storage with live preview & reset.
 */
@Composable
internal fun AuraCustomFontCard(
    cardBg: Color,
    cardBorder: BorderStroke
) {
    val context = LocalContext.current
    LaunchedEffect(context) { AuraVisualPrefs.init(context) }
    val fontName = AuraVisualPrefs.customFontName
    val fontFamily = AuraVisualPrefs.customFontFamily

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val imported = AuraVisualPrefs.importFont(context, uri)
            if (imported != null) {
                AppToastHelper.showToast("Imported font: $imported", ChatToastType.SUCCESS)
            } else {
                AppToastHelper.showToast("Could not load font file (.ttf / .otf)", ChatToastType.ERROR)
            }
        }
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = cardBg,
        border = cardBorder,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Outlined.FontDownload, contentDescription = null, tint = ClaudeAccent, modifier = Modifier.size(18.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Custom Fonts",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = fontName ?: "System default",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Text(
                    text = "AuraAI · Aa Bb Cc 123 — Smooth mobile typography",
                    fontFamily = fontFamily ?: FontFamily.Default,
                    fontSize = 13.5.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                if (fontName != null) {
                    TextButton(onClick = {
                        AuraVisualPrefs.clearCustomFont(context)
                        AppToastHelper.showToast("Reset to default font", ChatToastType.INFO)
                    }) {
                        Text("Reset", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                    }
                }
                OutlinedButton(
                    onClick = { picker.launch(arrayOf("font/*", "application/octet-stream", "*/*")) },
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, ClaudeAccent.copy(alpha = 0.5f))
                ) {
                    Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp), tint = ClaudeAccent)
                    Spacer(Modifier.width(6.dp))
                    Text("Import .ttf / .otf", color = ClaudeAccent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

/**
 * Aura Frost glass card: toggle, frost strength slider and an Aura-native warm ceramic preview.
 * API 31+ renders the preview backdrop through Android's RenderEffect blur; older devices keep
 * a readable translucent veil without pulling in extra dependencies.
 */
@Composable
internal fun AuraLiquidGlassCard(
    cardBg: Color,
    cardBorder: BorderStroke
) {
    val context = LocalContext.current
    LaunchedEffect(context) { AuraVisualPrefs.init(context) }
    val enabled = AuraVisualPrefs.liquidGlassEnabled
    val blurPercent = AuraVisualPrefs.glassBlurPercent
    val isDark = isAppInDarkTheme()
    var draftBlur by remember(blurPercent) { mutableIntStateOf(blurPercent) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = cardBg,
        border = cardBorder,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.BlurOn, contentDescription = null, tint = ClaudeAccent, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Liquid Glass",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                            "Aura Frost with GPU-blurred preview"
                        else
                            "Aura Frost translucent fallback",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = { AuraVisualPrefs.setLiquidGlass(context, it) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = ClaudeAccent,
                        checkedTrackColor = ClaudeAccent.copy(alpha = 0.35f)
                    )
                )
            }

            // Aura-native ceramic/sage backdrop + frost pill preview
            val blurRadiusPx = if (enabled) (draftBlur * 0.45f).coerceAtLeast(1f) else 0f
            val glassAlpha = if (enabled) (0.72f - (draftBlur / 100f) * 0.34f).coerceIn(0.28f, 0.72f) else 1f
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(104.dp)
                    .clip(RoundedCornerShape(14.dp))
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurRadiusPx > 1f) {
                                renderEffect = RenderEffect
                                    .createBlurEffect(blurRadiusPx, blurRadiusPx, Shader.TileMode.CLAMP)
                                    .asComposeRenderEffect()
                            }
                        }
                ) {
                    val w = size.width
                    val h = size.height
                    // Aura-native warm ceramic and sage backdrop (no sunset/landscape copy).
                    drawRect(
                        brush = Brush.linearGradient(
                            listOf(
                                Color(0xFFF8F0E6),
                                Color(0xFFE9C8B2),
                                Color(0xFFC98263),
                                Color(0xFF596A63)
                            )
                        )
                    )
                    // Tall clay arch
                    drawRoundRect(
                        color = Color(0xFFD77857).copy(alpha = 0.90f),
                        topLeft = Offset(w * 0.07f, h * 0.10f),
                        size = Size(w * 0.40f, h * 0.82f),
                        cornerRadius = CornerRadius(w * 0.20f, w * 0.20f)
                    )
                    // Sage tile tucked behind it
                    drawRoundRect(
                        color = Color(0xFF6D8177).copy(alpha = 0.92f),
                        topLeft = Offset(w * 0.55f, -h * 0.16f),
                        size = Size(w * 0.30f, h * 0.74f),
                        cornerRadius = CornerRadius(w * 0.09f, w * 0.09f)
                    )
                    // Warm cream disc + thin ink ring + small ink dots
                    drawCircle(Color(0xFFF4D9BC), h * 0.20f, Offset(w * 0.80f, h * 0.68f))
                    drawCircle(
                        color = Color(0xFF342B27).copy(alpha = 0.42f),
                        radius = w * 0.14f,
                        center = Offset(w * 0.27f, h * 0.62f),
                        style = Stroke(h * 0.018f)
                    )
                    drawCircle(Color(0xFF2E2927).copy(alpha = 0.58f), h * 0.024f, Offset(w * 0.58f, h * 0.80f))
                    drawCircle(Color(0xFFF8F0E6).copy(alpha = 0.80f), h * 0.032f, Offset(w * 0.68f, h * 0.26f))
                }

                val sampleContainer =
                    if (isDark) Color(0xFF1B1A1F).copy(alpha = glassAlpha)
                    else Color.White.copy(alpha = glassAlpha)
                val sampleContent =
                    if (isDark) Color(0xFFF4F1F7) else Color(0xFF2B211D)
                val sampleRim =
                    if (isDark) Color(0xFFE6E1F2).copy(alpha = if (enabled) 0.30f else 0.14f)
                    else Color.White.copy(alpha = if (enabled) 0.82f else 0.92f)

                // Floating Aura Frost sample bar
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = sampleContainer,
                    border = BorderStroke(1.dp, sampleRim),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 20.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Outlined.AutoAwesome, contentDescription = null, tint = sampleContent, modifier = Modifier.size(16.dp))
                        Text(
                            text = if (enabled) "Aura Frost · $draftBlur%" else "Solid Surface",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = sampleContent
                        )
                    }
                }
            }

            if (enabled) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Frost strength",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                        )
                        Text(
                            text = "$draftBlur%",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ClaudeAccent
                        )
                    }
                    Slider(
                        value = draftBlur.toFloat(),
                        onValueChange = { draftBlur = it.roundToInt() },
                        onValueChangeFinished = { AuraVisualPrefs.setGlassBlur(context, draftBlur) },
                        valueRange = 0f..100f,
                        colors = SliderDefaults.colors(
                            thumbColor = ClaudeAccent,
                            activeTrackColor = ClaudeAccent
                        )
                    )
                }
            }
        }
    }
}
