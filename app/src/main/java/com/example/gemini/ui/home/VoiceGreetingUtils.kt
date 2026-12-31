package com.example.gemini.ui.home

internal fun resolveChatWelcomeHeading(userName: String?): String {
    val display = resolveVoiceDisplayName(userName)
    return "Hi $display, what's on your mind?"
}

internal fun resolveVoiceTimeGreeting(hourOfDay: Int): String = when (hourOfDay) {
    in 4..11 -> "Good morning"
    in 12..16 -> "Good afternoon"
    in 17..21 -> "Good evening"
    else -> "How are you"
}

internal fun resolveVoiceDisplayName(userName: String?): String {
    val normalized = userName
        ?.trim()
        ?.replace(Regex("\\s+"), " ")
        .orEmpty()
    return normalized.ifBlank { "Sir" }
}

/**
 * Maps internal Voice/Chrome/Browser tool names to short human-readable labels for the center
 * Voice action pill so raw tool names (e.g. `builtin_chrome_search`) never overflow or distort
 * the flanking outer buttons.
 */
internal fun resolveVoiceToolStatus(
    toolName: String,
    stepIndex: Int = 0,
    totalSteps: Int = 1
): String {
    val label = when (toolName.trim().lowercase()) {
        "builtin_chrome_search", "quick_web_research" -> "Searching web"
        "search_in_chrome" -> "Opening Chrome"
        "open_in_app_browser", "open_inbuilt_browser", "open_url", "open_website", "browse" -> "Opening browser"
        "close_in_app_browser" -> "Closing browser"
        "browser_media_control" -> "Updating media"
        "browser_read_page", "browser_find", "browser_click", "browser_type",
        "browser_scroll", "browser_navigate", "browser_tabs", "browser_eval_js" -> "Using browser"
        "delegate_browser_task_to_chat" -> "Browser task"
        "delegate_research_to_chat" -> "Researching"
        "search_and_play_youtube" -> "Opening YouTube"
        "open_app" -> "Opening app"
        "inspect_screen", "read_screen" -> "Reading screen"
        "generate_image" -> "Creating image"
        "send_whatsapp_message", "read_whatsapp_messages", "send_whatsapp" -> "WhatsApp"
        "send_telegram_message", "open_telegram_chat" -> "Telegram"
        else -> "Working"
    }
    return if (totalSteps > 1) "${stepIndex + 1}/$totalSteps · $label…" else "$label…"
}

internal data class VoiceActionBarWidths(
    val sideSlotWidthDp: Float,
    val pillMaxWidthDp: Float,
    val pillMinWidthDp: Float,
    val pillMaxTextWidthDp: Float
)

/**
 * Computes safe dp width budgets for the Voice tab's center status pill inside its weighted slot
 * so the two outer circular buttons keep fixed space and never shift, shrink, or overlap.
 */
internal fun computeVoiceActionBarWidths(
    middleAvailableWidthDp: Float,
    sideSlotWidthDp: Float = 68f,
    maxPillCapDp: Float = 220f,
    minPillTargetDp: Float = 112f,
    pillChromeWidthDp: Float = 52f // 14dp*2 horizontal padding + 18dp icon + 6dp spacer
): VoiceActionBarWidths {
    val safeMiddle = middleAvailableWidthDp.coerceAtLeast(0f)
    val pillMax = safeMiddle.coerceAtMost(maxPillCapDp)
    val pillMin = pillMax.coerceAtMost(minPillTargetDp)
    val textMax = (pillMax - pillChromeWidthDp).coerceAtLeast(24f)
    return VoiceActionBarWidths(
        sideSlotWidthDp = sideSlotWidthDp,
        pillMaxWidthDp = pillMax,
        pillMinWidthDp = pillMin,
        pillMaxTextWidthDp = textMax
    )
}
