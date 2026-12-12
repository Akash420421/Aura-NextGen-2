package com.example.gemini.data.preferences

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class JumpButtonPosition { LEFT, CENTER, RIGHT }

@Immutable
data class JumpButtonConfig(
    val position: JumpButtonPosition = JumpButtonPosition.RIGHT,
    val defaultOpacity: Float = 0.8f,
    val idleOpacity: Float = 0.65f,
    val idleDelayMs: Long = 1_000L,
    val bottomOffsetDp: Int = 12,
    val sideOffsetDp: Int = 16
)

/**
 * Appearance and placement of the floating jump-to-bottom button in chat (Settings → Appearance).
 * Read straight by `ChatJumpButton` so changing it never recomposes the rest of `ChatScreen`.
 */
object JumpButtonSetting {
    private const val KEY_POSITION = "jump_btn_position"
    private const val KEY_DEFAULT_OPACITY = "jump_btn_default_opacity"
    private const val KEY_IDLE_OPACITY = "jump_btn_idle_opacity"
    private const val KEY_IDLE_DELAY_MS = "jump_btn_idle_delay_ms"
    private const val KEY_BOTTOM_OFFSET_DP = "jump_btn_bottom_offset_dp"
    private const val KEY_SIDE_OFFSET_DP = "jump_btn_side_offset_dp"

    private var sp: SharedPreferences? = null
    private val _config = MutableStateFlow(JumpButtonConfig())
    val config: StateFlow<JumpButtonConfig> = _config

    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("anti_gem_sync_prefs", Context.MODE_PRIVATE)
        sp = p
        val pos = runCatching {
            JumpButtonPosition.valueOf(p.getString(KEY_POSITION, JumpButtonPosition.RIGHT.name) ?: JumpButtonPosition.RIGHT.name)
        }.getOrDefault(JumpButtonPosition.RIGHT)
        _config.value = sanitize(
            JumpButtonConfig(
                position = pos,
                defaultOpacity = p.getFloat(KEY_DEFAULT_OPACITY, 0.8f),
                idleOpacity = p.getFloat(KEY_IDLE_OPACITY, 0.65f),
                idleDelayMs = p.getLong(KEY_IDLE_DELAY_MS, 1_000L),
                bottomOffsetDp = p.getInt(KEY_BOTTOM_OFFSET_DP, 12),
                sideOffsetDp = p.getInt(KEY_SIDE_OFFSET_DP, 16)
            )
        )
    }

    fun update(newConfig: JumpButtonConfig) {
        val clean = sanitize(newConfig)
        if (clean == _config.value) return
        _config.value = clean
        sp?.edit()
            ?.putString(KEY_POSITION, clean.position.name)
            ?.putFloat(KEY_DEFAULT_OPACITY, clean.defaultOpacity)
            ?.putFloat(KEY_IDLE_OPACITY, clean.idleOpacity)
            ?.putLong(KEY_IDLE_DELAY_MS, clean.idleDelayMs)
            ?.putInt(KEY_BOTTOM_OFFSET_DP, clean.bottomOffsetDp)
            ?.putInt(KEY_SIDE_OFFSET_DP, clean.sideOffsetDp)
            ?.apply()
    }

    fun reset() = update(JumpButtonConfig())

    private fun sanitize(c: JumpButtonConfig): JumpButtonConfig {
        val delay = if (c.idleDelayMs <= 0L) 0L else c.idleDelayMs.coerceIn(500L, 10_000L)
        return c.copy(
            defaultOpacity = c.defaultOpacity.coerceIn(0.5f, 1f),
            idleOpacity = c.idleOpacity.coerceIn(0.25f, 1f),
            idleDelayMs = delay,
            bottomOffsetDp = c.bottomOffsetDp.coerceIn(0, 48),
            sideOffsetDp = c.sideOffsetDp.coerceIn(0, 48)
        )
    }
}
