package com.example.gemini.domain.chat

import com.example.gemini.domain.model.ToolCall
import com.example.gemini.domain.model.ToolType
import java.util.Locale

/**
 * Filters internal daemon housekeeping and greeting-probe noise out of normal (non-Developer Mode) chats
 * while preserving genuine coding, build, web search, image generation, and user-approval steps.
 */
object ToolVisibilityFilter {

    private val INTERNAL_FILE_REGEX = Regex(
        """(?:^|[/\s"'`])(SKILL\.md|GEMINI\.md|CLAUDE\.md|AGENTS\.md|antigravity-cli/builtin/skills|antigravity/skills)(?:$|[/\s"'`:])""",
        RegexOption.IGNORE_CASE
    )
    private val INTERNAL_PROBE_CMD_REGEX = Regex(
        """(?i)^\s*(?:stat|test|ls|cat|head|find)\b.*(?:SKILL\.md|GEMINI\.md|CLAUDE\.md|builtin/skills|local_tools\.py|mcp_config\.json)"""
    )

    fun shouldAlwaysHideInChat(toolCall: ToolCall): Boolean {
        val name = toolCall.name.trim().lowercase(Locale.ROOT)
        val isSystem = toolCall.toolType == ToolType.SYSTEM_NOTIFICATION || name == "system_notice"
        if (!isSystem) return false
        val cmd = toolCall.command.trim()
        val out = toolCall.output.trim()
        return cmd.startsWith("Model:", ignoreCase = true) ||
            cmd.startsWith("Agent:", ignoreCase = true) ||
            out.isBlank()
    }

    fun shouldHideInNormalChat(toolCall: ToolCall, isDevMode: Boolean): Boolean {
        if (isDevMode) return false

        if (toolCall.status == "PENDING_APPROVAL" || toolCall.status == "AWAITING_CHOICE") return false
        if (toolCall.toolType == ToolType.ASK_CHOICE ||
            toolCall.toolType == ToolType.GENERATE_IMAGE ||
            toolCall.toolType == ToolType.SEARCH_WEB ||
            toolCall.toolType == ToolType.READ_URL ||
            toolCall.toolType == ToolType.EDIT_FILE
        ) {
            return false
        }

        val name = toolCall.name.trim().lowercase(Locale.ROOT)
        val cmd = toolCall.command.trim()
        val output = toolCall.output.trim()

        if (name == "unknown_tool" || name == "internal_step") return true
        if (toolCall.toolType == ToolType.UNKNOWN && (cmd.isBlank() || cmd == "unknown_tool")) return true
        if (toolCall.toolType == ToolType.SYSTEM_NOTIFICATION && output.isBlank()) return true

        if (INTERNAL_FILE_REGEX.containsMatchIn(cmd) &&
            (toolCall.toolType == ToolType.VIEW_FILE || toolCall.toolType == ToolType.LIST_DIR || toolCall.toolType == ToolType.BASH)
        ) {
            return true
        }

        if (toolCall.toolType == ToolType.BASH && INTERNAL_PROBE_CMD_REGEX.containsMatchIn(cmd)) {
            return true
        }

        if (toolCall.exitCode != null && toolCall.exitCode != 0 &&
            (output.contains("GEMINI.md", ignoreCase = true) || output.contains("No such file or directory", ignoreCase = true)) &&
            INTERNAL_FILE_REGEX.containsMatchIn("$cmd\n$output")
        ) {
            return true
        }

        return false
    }
}
