package com.example.gemini.ui.vscreen

import android.os.Bundle
import com.example.gemini.SafeComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.example.gemini.data.preferences.AuthPreferences
import com.example.gemini.data.vscreen.VScreen
import com.example.gemini.theme.GeminiTheme
import com.example.gemini.theme.isSystemInDarkThemeRobust

/**
 * The virtual screen's live preview in a window of its own (docs/vscreen/04-preview-ui.md): opened from Settings →
 * Android Automation, the notification's Watch and the Watch link on android tool cards. Its own activity, so the
 * chat screen gets no new state.
 */
class VScreenActivity : SafeComponentActivity() {

    private val authPreferences: AuthPreferences by lazy { AuthPreferences(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VScreen.init(this)
        enableEdgeToEdge()
        setContent {
            val initialThemeMode = remember { authPreferences.getThemeModeSync() }
            val themeMode by authPreferences.themeMode.collectAsState(initial = initialThemeMode)
            val isSystemDark = isSystemInDarkThemeRobust()
            val dark = when (themeMode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> isSystemDark
            }
            GeminiTheme(darkTheme = dark) {
                VScreenScreen(onClose = { finish() }, onLeave = { moveTaskToBack(true) })
            }
        }
    }

    override fun onResume() {
        super.onResume()
        VScreen.setPreviewVisible(true)
    }

    override fun onPause() {
        VScreen.setPreviewVisible(false)
        super.onPause()
    }
}
