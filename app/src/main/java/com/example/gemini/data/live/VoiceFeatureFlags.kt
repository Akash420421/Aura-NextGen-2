package com.example.gemini.data.live

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Prefs-backed runtime feature flags for the Freefall-style voice advance (PRD FR-9).
 *
 * Mirrors the `JarvisPreferences.Pref<T>` pattern using its own SharedPreferences file
 * (`aura_voice_features`). Dispatch-time reads take effect immediately; tool-declaration
 * membership is frozen in `GeminiLiveWebSocket.cachedToolDeclarationsJson` until the next session.
 */
object VoiceFeatureFlags {
    private const val PREFS_NAME = "aura_voice_features"

    @Volatile
    private var sp: SharedPreferences? = null

    class Pref<T : Any>(val key: String, val default: T) {
        val flow = MutableStateFlow(default)
        val state: StateFlow<T> get() = flow
        val value: T get() = flow.value

        fun set(v: T) {
            flow.value = v
            val e = sp?.edit() ?: return
            when (v) {
                is Boolean -> e.putBoolean(key, v)
                is Int -> e.putInt(key, v)
                is Long -> e.putLong(key, v)
                is Float -> e.putFloat(key, v)
                is String -> e.putString(key, v)
                else -> Unit
            }
            e.apply()
        }

        @Suppress("UNCHECKED_CAST")
        internal fun load(p: SharedPreferences) {
            val d = default
            flow.value = when (d) {
                is Boolean -> p.getBoolean(key, d)
                is Int -> p.getInt(key, d)
                is Long -> p.getLong(key, d)
                is Float -> p.getFloat(key, d)
                is String -> p.getString(key, d) ?: d
                else -> d
            } as T
        }

        internal fun resetToDefault() {
            flow.value = default
        }
    }

    private val all = mutableListOf<Pref<*>>()
    private fun <T : Any> pref(key: String, default: T): Pref<T> =
        Pref(key, default).also { all += it }

    // Phase 1a core flags (enabled by default for new APK builds)
    val frameRegistry = pref("vf_frame_registry", true)
    val freshnessGate = pref("vf_freshness_gate", true)
    val coordTools = pref("vf_coord_tools", true)
    val targetRisk = pref("vf_target_risk", true)
    val taskAnchor = pref("vf_task_anchor", true)
    val dmShaping = pref("vf_dm_shaping", true)

    // Phase 1b flags
    val dmOcrFallback = pref("vf_dm_ocr_fallback", false) // opt-in fallback (ML Kit cost)
    val inkOverlay = pref("vf_ink_overlay", true)

    // Phase 1c flag
    val animatedInk = pref("vf_animated_ink", true)

    // Phase 2 flags
    val notifications2a = pref("vf_notifications_2a", true)
    val voiceCues = pref("vf_voice_cues", true)
    val petCompanion = pref("vf_pet_companion", false) // opt-in (preserves 2026-12-20 voice-orb spec)

    fun allPrefs(): List<Pref<*>> = all.toList()

    @Synchronized
    fun init(context: Context) {
        if (sp != null) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp = prefs
        all.forEach { it.load(prefs) }
    }

    @Synchronized
    internal fun bindForTests(prefs: SharedPreferences) {
        sp = prefs
        all.forEach { it.load(prefs) }
    }

    @Synchronized
    internal fun resetForTests() {
        sp = null
        all.forEach { it.resetToDefault() }
    }
}
