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
        liquidGlassEnabled = false
        glassBlurPercent = 0
        if (p.getBoolean(KEY_GLASS_ENABLED, false)) {
            p.edit().putBoolean(KEY_GLASS_ENABLED, false).putInt(KEY_GLASS_BLUR, 0).apply()
        }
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

    fun setLiquidGlass(context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        init(context)
        liquidGlassEnabled = false
        prefs?.edit()?.putBoolean(KEY_GLASS_ENABLED, false)?.apply()
    }

    fun setGlassBlur(context: Context, @Suppress("UNUSED_PARAMETER") percent: Int) {
        init(context)
        glassBlurPercent = 0
        prefs?.edit()?.putInt(KEY_GLASS_BLUR, 0)?.apply()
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

    /** Translucent frosted surface alpha — Liquid Glass is removed, so always solid (1f). */
    fun glassSurfaceAlpha(@Suppress("UNUSED_PARAMETER") isDark: Boolean): Float = 1f

    /** Card / panel glass alpha — Liquid Glass is removed, so always solid (1f). */
    fun glassCardAlpha(@Suppress("UNUSED_PARAMETER") isDark: Boolean): Float = 1f

    /** Liquid Glass is removed, so always returns the solid [base] color unchanged. */
    fun glassTint(base: Color, @Suppress("UNUSED_PARAMETER") isDark: Boolean, @Suppress("UNUSED_PARAMETER") card: Boolean = true): Color = base

    /** Liquid Glass is removed, so always returns [base] unchanged. */
    fun glassBorder(base: Color, @Suppress("UNUSED_PARAMETER") isDark: Boolean): Color = base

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
