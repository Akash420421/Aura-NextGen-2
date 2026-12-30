package com.example.gemini.ui.visi

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persisted preferences for the Visi Companion (on Chat page + floating over other apps when backgrounded).
 * Separate from Voice mode's `vf_pet_companion` so Voice orb remains untouched.
 */
object VisiCompanionPrefs {
    private const val PREFS_NAME = "visi_companion_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ROAM = "roam_enabled"
    private const val KEY_HEAD = "head"
    private const val KEY_BODY = "body"
    private const val KEY_SIZE_DP = "size_dp"

    private var prefs: SharedPreferences? = null

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _roamEnabled = MutableStateFlow(true)
    val roamEnabled: StateFlow<Boolean> = _roamEnabled.asStateFlow()

    private val _head = MutableStateFlow(VisiCompanionLogic.DEFAULT_HEAD)
    val head: StateFlow<String> = _head.asStateFlow()

    private val _body = MutableStateFlow(VisiCompanionLogic.DEFAULT_BODY)
    val body: StateFlow<String> = _body.asStateFlow()

    private val _sizeDp = MutableStateFlow(VisiCompanionLogic.DEFAULT_SIZE_DP)
    val sizeDp: StateFlow<Int> = _sizeDp.asStateFlow()

    fun init(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        _enabled.value = sp.getBoolean(KEY_ENABLED, true)
        _roamEnabled.value = sp.getBoolean(KEY_ROAM, true)
        _head.value = VisiCompanionLogic.normalizeHead(sp.getString(KEY_HEAD, VisiCompanionLogic.DEFAULT_HEAD))
        _body.value = VisiCompanionLogic.normalizeBody(sp.getString(KEY_BODY, VisiCompanionLogic.DEFAULT_BODY))
        _sizeDp.value = sp.getInt(KEY_SIZE_DP, VisiCompanionLogic.DEFAULT_SIZE_DP).coerceIn(72, 148)
    }

    fun setEnabled(value: Boolean) {
        _enabled.value = value
        prefs?.edit()?.putBoolean(KEY_ENABLED, value)?.apply()
    }

    fun setRoamEnabled(value: Boolean) {
        _roamEnabled.value = value
        prefs?.edit()?.putBoolean(KEY_ROAM, value)?.apply()
    }

    fun setCharacter(head: String, body: String) {
        val h = VisiCompanionLogic.normalizeHead(head)
        val b = VisiCompanionLogic.normalizeBody(body)
        _head.value = h
        _body.value = b
        prefs?.edit()?.putString(KEY_HEAD, h)?.putString(KEY_BODY, b)?.apply()
    }

    fun setFigure(figure: VisiCompanionLogic.VisiFigure) {
        setCharacter(figure.head, figure.body)
    }

    fun setSizeDp(dp: Int) {
        val clamped = dp.coerceIn(72, 148)
        _sizeDp.value = clamped
        prefs?.edit()?.putInt(KEY_SIZE_DP, clamped)?.apply()
    }
}
