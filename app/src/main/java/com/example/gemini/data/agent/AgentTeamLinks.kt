package com.example.gemini.data.agent

import com.example.gemini.data.agent.claude.CrewSpawnFrame
import com.example.gemini.data.agent.codex.CodexChatBackend

/**
 * A Teams member's setup for a chat shown on screen (docs/teams/PROGRESS.md § Phase 1 design notes). The screen's own
 * backends ask here by chat id, so a member's DM opened in the normal chat screen keeps its persona and tools. Set by the
 * Team core; null / null answers = not a member's chat.
 */
object AgentTeamLinks {
    @Volatile
    var claude: ((chatId: String) -> CrewSpawnFrame?)? = null

    @Volatile
    var codex: ((threadId: String) -> CodexChatBackend.TeamThreadSetup?)? = null
}
