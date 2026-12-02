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
