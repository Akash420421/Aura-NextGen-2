package com.example.gemini.data.teams.run

import com.example.gemini.data.jarvis.JarvisText
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.MessageRole

/**
 * What a member "said" in a turn (docs/teams/02-runtime.md § What crosses between members): the words after its last
 * tool call, without thinking, tool placeholders, error cards or hidden blocks.
 */
object FinalText {
    private val toolMarker = Regex("<!--\\s*tool_call[\\s\\S]*?-->")

    data class Result(val text: String, val error: String?)

    /** The final words of the newest assistant reply after the message count [sentAt] (the user message index). */
    fun of(messages: List<ChatMessage>, sentAt: Int = 0): Result {
        val replies = messages.drop(sentAt.coerceAtMost(messages.size)).filter { it.role == MessageRole.ASSISTANT }
        val last = replies.lastOrNull { it.content.isNotBlank() } ?: return Result("", null)
        return ofRaw(last.content)
    }

    fun ofRaw(raw: String): Result {
        val markers = toolMarker.findAll(raw).toList()
        val tail = markers.lastOrNull()?.let { raw.substring(it.range.last + 1) }
        val all = JarvisText.reply(raw)
        val after = tail?.let { JarvisText.reply(it) }
        // the words after the last tool call; when there are none, the whole reply's words
        val text = after?.text?.takeIf { it.isNotBlank() } ?: all.text
        return Result(text, after?.error ?: all.error)
    }
}
