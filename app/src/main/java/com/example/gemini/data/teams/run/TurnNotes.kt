package com.example.gemini.data.teams.run

import com.example.gemini.data.teams.CompanySettings
import com.example.gemini.data.teams.FreshCard
import com.example.gemini.data.teams.Member
import com.example.gemini.data.teams.Place
import com.example.gemini.data.teams.store.TeamsDb
import com.example.gemini.domain.model.ChatMessage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The changing part of a member's turn (docs/teams/02-runtime.md § What a member gets in a turn). */
object TurnNotes {

    /**
     * "Since you were last here": the member's life lines written elsewhere since this session's last turn, newest last,
     * at most [maxLines] / [maxChars]; older ones folded into "…and N earlier things". Null when there are none.
     */
    fun sinceLastHere(lines: List<TeamsDb.LifeLine>, now: Long = System.currentTimeMillis(), maxLines: Int = 8, maxChars: Int = 1_500): String? {
        if (lines.isEmpty()) return null
        val shown = ArrayList<String>()
        var chars = 0
        for (l in lines.asReversed()) {
            val line = "${when0(l.at, now)} ${l.place} · ${l.text}"
            if (shown.size >= maxLines || chars + line.length > maxChars) break
            shown += line
            chars += line.length + 1
        }
        val earlier = lines.size - shown.size
        return buildString {
            appendLine("Since you were last in this chat, elsewhere you:")
            if (earlier > 0) appendLine("…and $earlier earlier things")
            shown.asReversed().forEach { appendLine("- $it") }
        }.trim()
    }

    private fun when0(at: Long, now: Long): String {
        val sameDay = SimpleDateFormat("yyyyMMdd", Locale.US).let { it.format(Date(at)) == it.format(Date(now)) }
        return SimpleDateFormat(if (sameDay) "HH:mm" else "EEE HH:mm", Locale.US).format(Date(at))
    }
}

/** Fresh chats after a long idle (docs/teams/02-runtime.md § Fresh chats): which card applies, and whether to start fresh. */
object FreshChats {

    /** The member's own card, else a card for its model, else its agent's card, else the defaults. */
    fun cardFor(company: CompanySettings, member: Member, model: String): FreshCard =
        member.fresh ?: company.fresh["${member.agent}:$model"] ?: company.fresh[member.agent] ?: FreshCard()

    fun appliesTo(card: FreshCard, place: String) = when (place) {
        Place.DM -> card.dms
        Place.CHAT -> card.chats
        Place.SIDE -> card.side
        Place.TASK -> card.tasks
        else -> false
    }

    /** Start fresh before this turn? [idleMs] since the session's last turn, [tokens] its last known size. */
    fun shouldStartFresh(card: FreshCard, place: String, idleMs: Long, tokens: Long): Boolean {
        if (!appliesTo(card, place) || card.mode == "continue") return false
        val first = card.rules.firstOrNull() ?: return false
        if (card.mode == "fresh") return idleMs >= first.idleMinutes * 60_000L
        if (card.hardLimitTokens > 0 && tokens >= card.hardLimitTokens) return true
        if (tokens < card.neverBelowTokens) return false
        return card.rules.any { idleMs >= it.idleMinutes * 60_000L && tokens >= it.minTokens }
    }

    /** A session's size when the agent reports none: about 4 characters a token over everything in its messages. */
    fun estimateTokens(messages: List<ChatMessage>, persona: Int = 0): Long {
        var chars = persona.toLong()
        for (m in messages) {
            chars += m.content.length
            chars += m.thoughtText?.length ?: 0
            for (t in m.toolCalls) chars += t.command.length + t.output.length
        }
        return chars / 4
    }

    /** What the helper is asked to write from the old chat. */
    fun summaryPrompt(memberName: String, transcript: String, summaryTokens: Int) =
        "Summarize this chat between the user and $memberName so $memberName can continue it in a new chat. Keep decisions, " +
            "open questions, file names, numbers and what was promised. About ${summaryTokens * 3 / 4} words at most. Write only the " +
            "summary.\n\n$transcript"

    /** The old chat as plain lines for the summary (final words only, newest kept when too long). */
    fun transcriptOf(messages: List<ChatMessage>, maxChars: Int = 60_000): String {
        val lines = messages.mapNotNull { m ->
            val who = when (m.role) {
                com.example.gemini.domain.model.MessageRole.USER -> "User"
                com.example.gemini.domain.model.MessageRole.ASSISTANT -> "Member"
                else -> null
            } ?: return@mapNotNull null
            val text = if (m.role == com.example.gemini.domain.model.MessageRole.ASSISTANT) FinalText.ofRaw(m.content).text
                else com.example.gemini.data.remote.PromptExpansion.collapse(m.content).trim()
            text.takeIf { it.isNotBlank() }?.let { "$who: $it" }
        }
        val all = lines.joinToString("\n\n")
        return if (all.length <= maxChars) all else "…" + all.takeLast(maxChars)
    }

    /** The newest [n] lines of the old chat, word for word. */
    fun lastLines(messages: List<ChatMessage>, n: Int): String =
        if (n <= 0) "" else transcriptOf(messages).split("\n\n").takeLast(n).joinToString("\n\n")
}
