package com.example.gemini.theme

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import java.io.File

/**
 * Lightweight SharedPreferences-backed visual customization state for AuraAI:
 * - Liquid Glass / frosted surface toggle & blur strength (0..100%)
 * - Custom imported font (.ttf / .otf) stored privately under filesDir/custom_fonts/
 * - Selected accent swatch preset
 *
 * Uses Compose snapshot state so Appearance previews and cards recompose instantaneously
 * without requiring Kotlin 2.5 / miuix RC dependencies.
 */
object AuraVisualPrefs {
    private const val PREFS_NAME = "aura_visual_prefs"
    private const val KEY_GLASS_ENABLED = "liquid_glass_enabled"
    private const val KEY_GLASS_BLUR = "liquid_glass_blur_percent"
    private const val KEY_FONT_PATH = "custom_font_path"
    private const val KEY_FONT_NAME = "custom_font_name"
    private const val KEY_ACCENT_ID = "accent_preset_id"

    private var prefs: SharedPreferences? = null

    var liquidGlassEnabled by mutableStateOf(false)
        private set

    var glassBlurPercent by mutableIntStateOf(45)
        private set

    var customFontPath by mutableStateOf<String?>(null)
        private set

    var customFontName by mutableStateOf<String?>(null)
        private set

    var customFontFamily by mutableStateOf<FontFamily?>(null)
        private set

    var accentPresetId by mutableStateOf("terracotta")
        private set

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val appCtx = context.applicationContext
        val p = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = p
        liquidGlassEnabled = p.getBoolean(KEY_GLASS_ENABLED, false)
        glassBlurPercent = p.getInt(KEY_GLASS_BLUR, 45).coerceIn(0, 100)
        accentPresetId = p.getString(KEY_ACCENT_ID, "terracotta") ?: "terracotta"
        val savedPath = p.getString(KEY_FONT_PATH, null)
        val savedName = p.getString(KEY_FONT_NAME, null)
        if (!savedPath.isNullOrBlank()) {
            val file = File(savedPath)
            if (file.isFile) {
                val loaded = runCatching { FontFamily(Typeface.createFromFile(file)) }.getOrNull()
                if (loaded != null) {
                    customFontPath = savedPath
                    customFontName = savedName ?: file.nameWithoutExtension
                    customFontFamily = loaded
                }
            }
        }
    }

    fun setLiquidGlass(context: Context, enabled: Boolean) {
        init(context)
        liquidGlassEnabled = enabled
        prefs?.edit()?.putBoolean(KEY_GLASS_ENABLED, enabled)?.apply()
    }

    fun setGlassBlur(context: Context, percent: Int) {
        init(context)
        val clamped = percent.coerceIn(0, 100)
        glassBlurPercent = clamped
        prefs?.edit()?.putInt(KEY_GLASS_BLUR, clamped)?.apply()
    }

    fun setAccentPreset(context: Context, presetId: String) {
        init(context)
        accentPresetId = presetId
        prefs?.edit()?.putString(KEY_ACCENT_ID, presetId)?.apply()
        ThemeManager.clearCache()
    }

    /** Resolves the selected accent swatch to an ARGB color (or null for theme default). */
    fun accentHex(): Long? = when (accentPresetId) {
        "terracotta" -> 0xFFD97757L
        "blue" -> 0xFF2563EBL
        "violet" -> 0xFF7C3AEDL
        "emerald" -> 0xFF059669L
        "slate" -> 0xFF3F3F46L
        else -> null
    }

    /** Translucent frosted surface alpha adjusted by user blur slider (0..100%), kept readable. */
    fun glassSurfaceAlpha(isDark: Boolean): Float {
        if (!liquidGlassEnabled) return 1f
        val base = if (isDark) 0.84f else 0.88f
        val strength = (glassBlurPercent / 100f) * 0.18f
        return (base - strength).coerceIn(0.62f, 0.90f)
    }

    /** Card / panel glass alpha: slightly denser than overlays for readable content contrast. */
    fun glassCardAlpha(isDark: Boolean): Float {
        if (!liquidGlassEnabled) return 1f
        return (glassSurfaceAlpha(isDark) + 0.06f).coerceIn(0.68f, 0.94f)
    }

    /**
     * Aura Frost tint: the glass layer leans warm in light mode and lifts dark surfaces slightly toward
     * neutral violet so they stay readable over pure black instead of disappearing into it.
     */
    fun glassTint(base: Color, isDark: Boolean, card: Boolean = true): Color {
        if (!liquidGlassEnabled) return base
        val alpha = if (card) glassCardAlpha(isDark) else glassSurfaceAlpha(isDark)
        val frosted = if (isDark) lerp(base, Color(0xFFB8B2C8), 0.09f)
        else lerp(base, Color.White, 0.18f)
        return frosted.copy(alpha = alpha)
    }

    /** Glass edge highlight: warm pearl on light, thin cool light on dark. */
    fun glassBorder(base: Color, isDark: Boolean): Color {
        if (!liquidGlassEnabled) return base
        return if (isDark) Color(0xFFE6E1F2).copy(alpha = 0.20f) else Color.White.copy(alpha = 0.78f)
    }

    /**
     * Copies a user-selected .ttf/.otf document into private storage and validates it with Typeface.
     * Returns the display font name on success, or null if the file could not be read/loaded.
     */
    fun importFont(context: Context, uri: Uri): String? {
        init(context)
        val appCtx = context.applicationContext
        val rawName = resolveDisplayName(appCtx, uri) ?: "custom_font.ttf"
        val ext = rawName.substringAfterLast('.', "ttf").lowercase().let {
            if (it == "otf" || it == "ttf") it else "ttf"
        }
        val cleanBase = rawName.substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .trim('_')
            .ifBlank { "custom_font" }
            .take(48)

        return runCatching {
            val dir = File(appCtx.filesDir, "custom_fonts").apply { mkdirs() }
            // Keep storage tidy: remove previous imported fonts
            dir.listFiles()?.forEach { old -> if (old.isFile) runCatching { old.delete() } }
            val dest = File(dir, "$cleanBase.$ext")
            appCtx.contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
            if (!dest.isFile || dest.length() < 1024L) {
                runCatching { dest.delete() }
                return null
            }
            val loaded = FontFamily(Typeface.createFromFile(dest))
            customFontPath = dest.absolutePath
            customFontName = cleanBase.replace('_', ' ')
            customFontFamily = loaded
            prefs?.edit()
                ?.putString(KEY_FONT_PATH, dest.absolutePath)
                ?.putString(KEY_FONT_NAME, customFontName)
                ?.apply()
            customFontName
        }.getOrNull()
    }

    fun clearCustomFont(context: Context) {
        init(context)
        customFontPath?.let { path ->
            runCatching { File(path).takeIf { it.isFile }?.delete() }
        }
        customFontPath = null
        customFontName = null
        customFontFamily = null
        prefs?.edit()?.remove(KEY_FONT_PATH)?.remove(KEY_FONT_NAME)?.apply()
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }
}
