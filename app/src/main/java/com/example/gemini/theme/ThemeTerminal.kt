package com.example.gemini.theme

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

/**
 * The terminal's colors: with [useAppTheme] the theme's terminal colors apply to the terminal emulator; off (the default)
 * it keeps Termux's standard dark palette while still updating on reset. [version] increments on changes so views redraw.
 */
object ThemeTerminal {
    private const val KEY = "terminal_use_app_theme"

    @Volatile private var applied: ThemeColors? = null
    @Volatile private var appliedWithTheme = false
    private var sp: SharedPreferences? = null

    var version by mutableIntStateOf(0)
        private set

    var useAppTheme by mutableStateOf(false)
        private set

    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("anti_gem_sync_prefs", Context.MODE_PRIVATE)
        sp = p
        useAppTheme = p.getBoolean(KEY, false)
    }

    fun changeUseAppTheme(on: Boolean) {
        if (useAppTheme == on) return
        useAppTheme = on
        sp?.edit()?.putBoolean(KEY, on)?.apply()
        applied?.let { apply(it) }
    }

    val bg: Color get() = if (useAppTheme) AppColors.terminalBg else Color.Black

    val isLight: Boolean get() = useAppTheme && AppColors.terminalIsLight

    fun on(onDark: Color, lightAlpha: Float = 1f): Color =
        if (useAppTheme) AppColors.onTerminal(onDark, lightAlpha) else onDark

    private fun hex(c: Color) = "#%06X".format(c.toArgb() and 0xFFFFFF)

    fun apply(c: ThemeColors) {
        val withTheme = useAppTheme
        if (applied === c && appliedWithTheme == withTheme) return
        applied = c
        appliedWithTheme = withTheme
        runCatching {
            val p = java.util.Properties()
            if (withTheme) {
                p["foreground"] = hex(c.terminalFg)
                p["background"] = hex(c.terminalBg)
                p["cursor"] = hex(c.terminalCursor)
                c.ansi.forEachIndexed { i, v -> p["color$i"] = "#%06X".format(v and 0xFFFFFF) }
            }
            com.termux.terminal.TerminalColors.COLOR_SCHEME.updateWith(p)
            com.example.gemini.data.local.LocalTerminalManager.sessions.value.forEach { s ->
                runCatching { s.terminalSession.emulator?.mColors?.reset() }
            }
        }
        version++
    }
}
