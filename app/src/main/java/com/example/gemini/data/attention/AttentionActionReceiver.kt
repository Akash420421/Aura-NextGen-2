package com.example.gemini.data.attention

import com.example.gemini.domain.model.AgentKind
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The buttons of [AgentNotifier]'s notifications: Approve / Deny, a question's option, and Reply. Not exported: only
 * the app's own notifications can send these.
 */
class AttentionActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_ANSWER = "com.example.gemini.attention.ANSWER"
        const val ACTION_REPLY = "com.example.gemini.attention.REPLY"
        /** A reply to a Teams chat (data/teams/attention/TeamNotifier): written in that chat as the user. */
        const val ACTION_TEAM_REPLY = "com.example.gemini.attention.TEAM_REPLY"
        const val EXTRA_CHAT = "chat"
        const val EXTRA_AGENT = "agent"
        const val EXTRA_ITEM = "item"
        const val EXTRA_DO = "do"
        const val EXTRA_ANSWER = "answer"
        const val KEY_REPLY = "reply"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_TEAM_REPLY) {
            val teamChat = intent.getStringExtra(EXTRA_CHAT) ?: return
            val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString()?.trim()
            if (!text.isNullOrEmpty() && com.example.gemini.data.teams.TeamCore.attached) {
                com.example.gemini.data.teams.chats.ChatEngine.postUser(teamChat, text)
                com.example.gemini.data.teams.attention.TeamNotifier.clear(teamChat)
            }
            return
        }
        val chatId = intent.getStringExtra(EXTRA_CHAT) ?: return
        val agent = intent.getStringExtra(EXTRA_AGENT)?.let { runCatching { AgentKind.valueOf(it) }.getOrNull() } ?: return
        val pending = goAsync()
        scope.launch {
            try {
                // a broadcast may take about 10 s: stay well inside it
                withTimeoutOrNull<Unit>(8_000) {
                    when (intent.action) {
                        ACTION_ANSWER -> {
                            val item = intent.getStringExtra(EXTRA_ITEM) ?: return@withTimeoutOrNull
                            val action = intent.getStringExtra(EXTRA_DO) ?: return@withTimeoutOrNull
                            AttentionHub.answer(chatId, item, action, intent.getStringExtra(EXTRA_ANSWER), agentHint = agent)
                                .onFailure { AgentNotifier.showReplyResult(chatId, agent, it.message ?: it.javaClass.simpleName) }
                        }
                        ACTION_REPLY -> {
                            val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString()?.trim()
                            if (text.isNullOrEmpty()) return@withTimeoutOrNull
                            val r = AttentionHub.reply(chatId, text)
                            AgentNotifier.showReplyResult(chatId, agent, r.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName })
                        }
                        else -> Unit
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
