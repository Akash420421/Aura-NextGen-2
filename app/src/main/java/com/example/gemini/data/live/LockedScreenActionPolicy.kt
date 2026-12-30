package com.example.gemini.data.live

import java.util.Locale

/**
 * Pure Kotlin (JVM-testable) classifier separating actions that safely execute while
 * the phone is locked (network/MCP/media/calls/reminders/touch_protection) from UI actions
 * that Android OS requires an unlocked screen to perform (never bypasses OS lockscreen).
 */
object LockedScreenActionPolicy {
    enum class Access { LOCK_SAFE, REQUIRES_UNLOCK }

    private val UI_ONLY_TOOLS = setOf(
        "tap_at", "swipe_at", "long_press_at", "click_ui_element", "type_text",
        "scroll_screen", "swipe_reel", "start_continuous_scroll", "answer_quiz_question",
        "press_key", "press_back", "press_home", "open_app", "close_current_app",
        "close_specific_app", "clear_all_recent_apps", "inspect_screen", "read_screen",
        "take_screenshot", "draw_text", "draw_box", "draw_highlight", "draw_arrow"
    )

    fun classify(toolName: String): Access {
        val clean = toolName.trim().lowercase(Locale.ROOT)
        return if (clean in UI_ONLY_TOOLS) Access.REQUIRES_UNLOCK else Access.LOCK_SAFE
    }

    fun lockedRefusalMessage(toolName: String): String =
        "Phone abhi locked hai, isliye '$toolName' jaisa screen action bina unlock kiye nahi chal sakta. " +
            "Screen unlock kar dijiye — baaki background kaam (calls, media, browser, notifications, timers, API/MCP) main abhi bhi kar sakta hoon."
}
