package com.example.gemini.data.preferences

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether a reply's stats pill also shows what the reply cost (Settings → Appearance, under "Show message stats"; off
 * by default). The reply's details sheet shows the cost either way. App level and read straight by the pill (nothing to
 * hand down through the chat screen), like [PinnedChats].
 */
object ReplyCostSetting {
    private const val KEY = "show_reply_cost"
    private var sp: SharedPreferences? = null
    private val _show = MutableStateFlow(false)
    val show: StateFlow<Boolean> = _show

    /** Loads the saved choice once (the app's start-up prefs file, already read by then); safe to call again. */
    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("anti_gem_sync_prefs", Context.MODE_PRIVATE)
        sp = p
        _show.value = p.getBoolean(KEY, false)
    }

    fun set(show: Boolean) {
        if (show == _show.value) return
        _show.value = show
        sp?.edit()?.putBoolean(KEY, show)?.apply()
    }
}
