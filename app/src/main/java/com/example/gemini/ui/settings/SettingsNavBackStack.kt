package com.example.gemini.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Pure explicit backstack for [SettingsDialog] so navigating to shared sub-screens
 * (like Global Context, Agent Memory, Commands, Plugins, or Claude Code) always
 * pops back to the exact screen the user came from instead of a hardcoded `parent`.
 */
internal class SettingsNavBackStack(initialSection: SettingsSection) {
    private var stack: List<SettingsSection> = seedStack(initialSection)

    var current: SettingsSection by mutableStateOf(stack.last())
        private set

    var isForward: Boolean by mutableStateOf(true)
        private set

    val depth: Int get() = stack.size

    fun push(target: SettingsSection) {
        if (target == current) return
        if (target == SettingsSection.MAIN) {
            isForward = false
            stack = listOf(SettingsSection.MAIN)
            current = SettingsSection.MAIN
            return
        }
        val previous = stack.getOrNull(stack.lastIndex - 1)
        if (previous == target) {
            pop()
            return
        }
        isForward = true
        stack = stack + target
        current = target
    }

    fun pop(): Boolean {
        if (stack.size <= 1) return false
        isForward = false
        stack = stack.dropLast(1)
        current = stack.last()
        return true
    }

    fun popOrDismiss(onDismiss: () -> Unit) {
        if (!pop()) onDismiss()
    }

    fun snapshot(): List<SettingsSection> = stack

    companion object {
        fun seedStack(initial: SettingsSection): List<SettingsSection> = when (initial) {
            SettingsSection.MAIN -> listOf(SettingsSection.MAIN)
            SettingsSection.AGENT_SETTINGS -> listOf(SettingsSection.MAIN, SettingsSection.AGENTS, SettingsSection.AGENT_SETTINGS)
            SettingsSection.GLOBAL_CONTEXT, SettingsSection.AGENT_MEMORY, SettingsSection.SLASH_COMMANDS ->
                listOf(SettingsSection.MAIN, SettingsSection.MEMORY_INSTRUCTIONS, initial)
            SettingsSection.WEBVIEW_EXTENSIONS -> listOf(SettingsSection.MAIN, SettingsSection.CAPABILITIES, initial)
            SettingsSection.GITHUB, SettingsSection.JARVIS_PERMISSIONS -> listOf(SettingsSection.MAIN, SettingsSection.CONNECTORS, initial)
            SettingsSection.ADB_CONNECT, SettingsSection.ANDROID_AUTOMATION, SettingsSection.REA, SettingsSection.ANDROID_DEV ->
                listOf(SettingsSection.MAIN, SettingsSection.DEVICE_TOOLS, initial)
            SettingsSection.SERVERS, SettingsSection.CONNECT_PC, SettingsSection.PROJECT_CHECKPOINTS ->
                listOf(SettingsSection.MAIN, SettingsSection.SERVERS_WORKSPACE, initial)
            SettingsSection.CLAUDE_PAGE -> listOf(SettingsSection.MAIN, SettingsSection.CLAUDE, SettingsSection.CLAUDE_PAGE)
            SettingsSection.OPENCODE_PAGE -> listOf(SettingsSection.MAIN, SettingsSection.OPENCODE, SettingsSection.OPENCODE_PAGE)
            SettingsSection.CODEX_PAGE -> listOf(SettingsSection.MAIN, SettingsSection.CODEX, SettingsSection.CODEX_PAGE)
            else -> listOf(SettingsSection.MAIN, initial)
        }
    }
}
