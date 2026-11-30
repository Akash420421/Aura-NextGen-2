package com.example.gemini.data.router

import java.util.concurrent.ConcurrentHashMap

/**
 * Whitelist-only registry mapping validated intent action names to deterministic Kotlin [VoiceAction] executors.
 */
class ActionRegistry {
    private val actions = ConcurrentHashMap<String, VoiceAction>()

    fun register(action: VoiceAction) {
        actions[action.actionName] = action
    }

    fun registerAlias(actionName: String, action: VoiceAction) {
        actions[actionName] = action
    }

    fun resolve(actionName: String): VoiceAction? = actions[actionName]

    fun registeredActions(): Set<String> = actions.keys.toSet()
}
