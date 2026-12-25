package com.example.gemini.theme

import android.app.Activity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography as M3Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.core.view.WindowCompat

val LocalIsDarkTheme = staticCompositionLocalOf { false }

@Composable
fun isAppInDarkTheme(): Boolean = LocalIsDarkTheme.current

@Composable
fun isSystemInDarkThemeRobust(): Boolean = isSystemInDarkTheme()

/** One resolver for the Activity chrome and settings previews, matching [GeminiTheme]. */
@Composable
fun resolveAppDarkTheme(): Boolean {
    val mode = ThemeManager.modeState
    val systemDark = isSystemInDarkTheme()
    return when (mode.uppercase()) {
        "DARK" -> true
        "LIGHT" -> false
        else -> systemDark
    }
}

private fun typographyWithFamily(base: M3Typography, family: FontFamily): M3Typography = base.copy(
    displayLarge = base.displayLarge.copy(fontFamily = family),
    displayMedium = base.displayMedium.copy(fontFamily = family),
    displaySmall = base.displaySmall.copy(fontFamily = family),
    headlineLarge = base.headlineLarge.copy(fontFamily = family),
    headlineMedium = base.headlineMedium.copy(fontFamily = family),
    headlineSmall = base.headlineSmall.copy(fontFamily = family),
    titleLarge = base.titleLarge.copy(fontFamily = family),
    titleMedium = base.titleMedium.copy(fontFamily = family),
    titleSmall = base.titleSmall.copy(fontFamily = family),
    bodyLarge = base.bodyLarge.copy(fontFamily = family),
    bodyMedium = base.bodyMedium.copy(fontFamily = family),
    bodySmall = base.bodySmall.copy(fontFamily = family),
    labelLarge = base.labelLarge.copy(fontFamily = family),
    labelMedium = base.labelMedium.copy(fontFamily = family),
    labelSmall = base.labelSmall.copy(fontFamily = family)
)

@Composable
fun GeminiTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val mode = ThemeManager.modeState
    val systemDark = isSystemInDarkTheme()
    val effectiveDark = when (mode.uppercase()) {
        "DARK" -> true
        "LIGHT" -> false
        else -> darkTheme || systemDark
    }

    val accentHex = AuraVisualPrefs.accentHex()
    val pureBlack = ThemeManager.pureBlackDark
    val glassEnabled = AuraVisualPrefs.liquidGlassEnabled
    val glassBlur = AuraVisualPrefs.glassBlurPercent
    val baseScheme = remember(
        effectiveDark,
        ThemeManager.lightId,
        ThemeManager.darkId,
        ThemeManager.customThemes,
        accentHex,
        pureBlack,
        glassEnabled,
        glassBlur
    ) {
        val raw = ThemeManager.schemeOf(ThemeManager.themeFor(effectiveDark))
        val surfaced = if (!effectiveDark) {
            raw.copy(
                background = Color(0xFFFFFFFF),
                surface = Color(0xFFFFFFFF),
                surfaceContainerLowest = Color(0xFFFFFFFF),
                surfaceContainerLow = Color(0xFFF8F9FB),
                surfaceContainer = Color(0xFFF2F3F6),
                surfaceContainerHigh = Color(0xFFECEEF2),
                surfaceContainerHighest = Color(0xFFE4E7EC)
            )
        } else raw

        val glassed = if (glassEnabled) {
            val aCard = AuraVisualPrefs.glassCardAlpha(effectiveDark)
            val aOverlay = AuraVisualPrefs.glassSurfaceAlpha(effectiveDark)
            surfaced.copy(
                surface = surfaced.surface.copy(alpha = aCard),
                surfaceContainerLowest = surfaced.surfaceContainerLowest.copy(alpha = aOverlay),
                surfaceContainerLow = surfaced.surfaceContainerLow.copy(alpha = aOverlay),
                surfaceContainer = surfaced.surfaceContainer.copy(alpha = aCard),
                surfaceContainerHigh = surfaced.surfaceContainerHigh.copy(alpha = aCard),
                surfaceContainerHighest = surfaced.surfaceContainerHighest.copy(alpha = aOverlay)
            )
        } else surfaced

        val accent = accentHex?.let { Color(it.toInt()) }
        if (accent != null) {
            val onAccent = if (ThemeTokens.contrast(accent, Color.White) >= 3.0f) Color.White else Color(0xFF0F172A)
            glassed.copy(
                primary = accent,
                onPrimary = onAccent,
                inversePrimary = accent
            )
        } else {
            glassed
        }
    }

    val customFont = AuraVisualPrefs.customFontFamily
    val resolvedTypography = remember(customFont) {
        if (customFont == null) Typography else typographyWithFamily(Typography, customFont)
    }

    // Smooth chrome + a one-shot veil in the outgoing background colour. The veil starts fully opaque in
    // the same frame the new colours appear and fades out, so white <-> black never hard-cuts.
    val navBarBg by animateColorAsState(
        targetValue = baseScheme.background,
        animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
        label = "themeNavBarBg"
    )
    val transitionToken = ThemeManager.themeTransitionToken
    val transitionColor = ThemeManager.themeTransitionFrom ?: Color.Transparent
    // A fresh composition (rotation / new Activity) must not replay an old switch, so remember which
    // token it started with; only a token published while composed starts a veil at full opacity.
    var handledTransitionToken by remember { mutableIntStateOf(transitionToken) }
    val transitionVeil = remember(transitionToken) {
        Animatable(if (transitionToken != handledTransitionToken) 1f else 0f)
    }
    LaunchedEffect(transitionToken) {
        if (transitionToken != handledTransitionToken) {
            handledTransitionToken = transitionToken
            transitionVeil.animateTo(
                0f,
                animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing)
            )
        }
    }

    SideEffect {
        ThemeManager.setEffectiveDark(effectiveDark)
        ThemeTerminal.apply(ThemeManager.colors)
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        val activity = view.context as? Activity
        if (activity != null && activity !is com.example.gemini.ui.bubble.FloatingChatActivity) {
            SideEffect {
                val window = activity.window
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = navBarBg.toArgb()
                window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(navBarBg.toArgb()))
                val insetsController = WindowCompat.getInsetsController(window, view)
                insetsController.isAppearanceLightStatusBars = !effectiveDark
                insetsController.isAppearanceLightNavigationBars = !effectiveDark
            }
        }
    }

    val platformClipboard = androidx.compose.ui.platform.LocalClipboard.current
    val safeClipboard = remember(context, platformClipboard) {
        if (platformClipboard is com.example.gemini.data.clipboard.SafeComposeClipboard) platformClipboard
        else com.example.gemini.data.clipboard.SafeComposeClipboard(context, platformClipboard)
    }

    CompositionLocalProvider(
        LocalIsDarkTheme provides effectiveDark,
        androidx.compose.ui.platform.LocalClipboard provides safeClipboard
    ) {
        MaterialTheme(
            colorScheme = baseScheme,
            typography = resolvedTypography,
            content = {
                Box(modifier = Modifier.fillMaxSize()) {
                    content()
                    // Draw-only alpha read: the fade never recomposes the app tree.
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = transitionVeil.value }
                            .background(transitionColor)
                    )
                }
            }
        )
    }
}
