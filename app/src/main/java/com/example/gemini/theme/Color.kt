package com.example.gemini.theme

import androidx.compose.ui.graphics.Color

// The app's palette names, from before themes existed. They are now live views of the theme on screen
// (ThemeManager / AppColors), so every place that uses them follows a theme change. The "Light"/"Dark" pairs were
// always picked by the current mode (`if (isDark) …Dark else …Light`): both names of a pair give the theme's color.
// New code should use AppColors or MaterialTheme.colorScheme directly.

/** Main accent (the theme's primary). */
val ClaudeTerracotta: Color get() = AppColors.primary
val ClaudeTerracottaDark: Color get() = AppColors.secondary
val ClaudeCream: Color get() = AppColors.background
val ClaudeWarmSurface: Color get() = AppColors.background
val ClaudeUserBubbleLight: Color get() = AppColors.userBubble
val ClaudeThinkingLight: Color get() = AppColors.thinkingBg

val ClaudeDarkBg: Color get() = AppColors.background
/** Cards and panels. */
val ClaudeDarkSurface: Color get() = AppColors.card
val ClaudeUserBubbleDark: Color get() = AppColors.userBubble
val ClaudeThinkingDark: Color get() = AppColors.thinkingBg

/** Background of code blocks in chats. */
val CodeBlockBgDark: Color get() = AppColors.codeBg
val TextPrimaryLight: Color get() = AppColors.onBackground
val TextSecondaryLight: Color get() = AppColors.textSecondary
val TextPrimaryDark: Color get() = AppColors.onBackground
val TextSecondaryDark: Color get() = AppColors.textSecondary

/** Status colors (named after the quota pill where they started). */
val QuotaGreen: Color get() = AppColors.success
val QuotaAmber: Color get() = AppColors.warning
val QuotaRed: Color get() = AppColors.danger

val GeminiBlue: Color get() = AppColors.info
val GeminiPurple: Color get() = AppColors.accentAlt

/** Shared onboarding palette tokens for Intro, Permissions, and Workspace Setup screens. */
data class OnboardingPalette(
    val surface: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val borderStrong: Color,
    val borderStronger: Color,
    val divider: Color,
    val neutralFill: Color,
    val secondaryButtonFill: Color,
    val buttonFill: Color,
    val buttonProgressFill: Color,
    val onButton: Color,
    val success: Color,
    val onSuccess: Color,
    val ringOuter: Color
)

val OnboardingLightColors = OnboardingPalette(
    surface = Color(0xFFFFFFFF),
    textPrimary = Color(0xFF1A1A1A),
    textSecondary = Color(0xFF666666),
    textMuted = Color(0xFF8A8A8A),
    borderStrong = Color(0xFF000000).copy(alpha = 0.15f),
    borderStronger = Color(0xFF000000).copy(alpha = 0.40f),
    divider = Color(0xFF000000).copy(alpha = 0.08f),
    neutralFill = Color(0xFF000000).copy(alpha = 0.05f),
    secondaryButtonFill = Color(0xFF000000).copy(alpha = 0.05f),
    buttonFill = Color(0xFF191919),
    buttonProgressFill = Color(0xFF3C3C3C),
    onButton = Color(0xFFFFFFFF),
    success = Color(0xFF16A34A),
    onSuccess = Color(0xFFFFFFFF),
    ringOuter = Color(0xFF1A1A1A).copy(alpha = 0.08f)
)

val OnboardingDarkColors = OnboardingPalette(
    surface = Color(0xFF121212),
    textPrimary = Color(0xFFEDEDED),
    textSecondary = Color(0xFFFFFFFF).copy(alpha = 0.57f),
    textMuted = Color(0xFFFFFFFF).copy(alpha = 0.40f),
    borderStrong = Color(0xFFFFFFFF).copy(alpha = 0.15f),
    borderStronger = Color(0xFFFFFFFF).copy(alpha = 0.40f),
    divider = Color(0xFFFFFFFF).copy(alpha = 0.08f),
    neutralFill = Color(0xFFFFFFFF).copy(alpha = 0.08f),
    secondaryButtonFill = Color(0xFFFFFFFF).copy(alpha = 0.15f),
    buttonFill = Color(0xFFEFEFEF),
    buttonProgressFill = Color(0xFFD7D7D7),
    onButton = Color(0xFF191919),
    success = Color(0xFF4ADE80),
    onSuccess = Color(0xFF0B0B0B),
    ringOuter = Color(0xFFEDEDED).copy(alpha = 0.08f)
)

fun onboardingPalette(isDark: Boolean): OnboardingPalette =
    if (isDark) OnboardingDarkColors else OnboardingLightColors
