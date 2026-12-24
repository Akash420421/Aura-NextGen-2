package com.example.gemini.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography as M3Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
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
    val baseScheme = remember(
        effectiveDark,
        ThemeManager.lightId,
        ThemeManager.darkId,
        ThemeManager.customThemes,
        accentHex,
        pureBlack
    ) {
        val raw = ThemeManager.schemeOf(ThemeManager.themeFor(effectiveDark))
        val surfaced = if (effectiveDark && pureBlack) {
            raw.copy(
                background = Color.Black,
                surface = Color.Black,
                surfaceContainerLowest = Color.Black,
                surfaceContainerLow = Color(0xFF0E0E10),
                surfaceContainer = Color(0xFF1B1B1B),
                surfaceContainerHigh = Color(0xFF232326),
                surfaceContainerHighest = Color(0xFF2C2C30)
            )
        } else if (!effectiveDark) {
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

        val accent = accentHex?.let { Color(it.toInt()) }
        if (accent != null) {
            val onAccent = if (ThemeTokens.contrast(accent, Color.White) >= 3.0f) Color.White else Color(0xFF0F172A)
            surfaced.copy(
                primary = accent,
                onPrimary = onAccent,
                inversePrimary = accent
            )
        } else {
            surfaced
        }
    }

    val customFont = AuraVisualPrefs.customFontFamily
    val resolvedTypography = remember(customFont) {
        if (customFont == null) Typography else typographyWithFamily(Typography, customFont)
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
                window.navigationBarColor = baseScheme.background.toArgb()
                window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(baseScheme.background.toArgb()))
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
            content = content
        )
    }
}
