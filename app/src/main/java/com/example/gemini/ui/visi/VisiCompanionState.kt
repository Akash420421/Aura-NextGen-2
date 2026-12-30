package com.example.gemini.ui.visi

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared in-memory UI state connecting ChatScreen, MainActivity, and the background Visi overlay.
 */
object VisiCompanionState {
    private val _onChatScreen = MutableStateFlow(false)
    val onChatScreen: StateFlow<Boolean> = _onChatScreen.asStateFlow()

    private val _voiceTabActive = MutableStateFlow(false)
    val voiceTabActive: StateFlow<Boolean> = _voiceTabActive.asStateFlow()

    private val _drawerOpen = MutableStateFlow(false)
    val drawerOpen: StateFlow<Boolean> = _drawerOpen.asStateFlow()

    private val _settingsOpen = MutableStateFlow(false)
    val settingsOpen: StateFlow<Boolean> = _settingsOpen.asStateFlow()

    private val _pickerVisible = MutableStateFlow(false)
    val pickerVisible: StateFlow<Boolean> = _pickerVisible.asStateFlow()

    private val _activity = MutableStateFlow("idle")
    val activity: StateFlow<String> = _activity.asStateFlow()

    private val _feeling = MutableStateFlow(
        VisiCompanionLogic.classifyFeeling(text = null, isStreaming = false, isWorking = false)
    )
    val feeling: StateFlow<VisiCompanionLogic.FeelingResult> = _feeling.asStateFlow()

    private val _accentSeq = MutableStateFlow(0L to "")
    val accentSeq: StateFlow<Pair<Long, String>> = _accentSeq.asStateFlow()

    private var lastSeq = 0L

    fun setChatUi(onChatScreen: Boolean, voiceTabActive: Boolean, drawerOpen: Boolean, settingsOpen: Boolean) {
        _onChatScreen.value = onChatScreen
        _voiceTabActive.value = voiceTabActive
        _drawerOpen.value = drawerOpen
        _settingsOpen.value = settingsOpen
    }

    fun updateMood(activity: String, feeling: VisiCompanionLogic.FeelingResult) {
        if (_activity.value != activity) _activity.value = activity
        if (_feeling.value != feeling) _feeling.value = feeling
    }

    fun triggerAccent(kind: String) {
        if (kind.isBlank()) return
        lastSeq += 1L
        _accentSeq.value = lastSeq to kind
    }

    fun showPicker() {
        _pickerVisible.value = true
    }

    fun hidePicker() {
        _pickerVisible.value = false
    }
}
