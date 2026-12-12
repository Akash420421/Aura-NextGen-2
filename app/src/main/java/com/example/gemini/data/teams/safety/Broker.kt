package com.example.gemini.data.teams.safety

import android.util.Log
import com.example.gemini.data.agent.HiddenChats
import com.example.gemini.data.attention.AttentionHub
import com.example.gemini.data.teams.Access
import com.example.gemini.data.teams.Place
import com.example.gemini.data.teams.TeamCore
import com.example.gemini.data.teams.tasks.TaskEngine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The approval broker (docs/teams/09-safety.md): every approval or question raised in a member's own chats (group seats,
 * side chats, tasks — not the DMs the user opened, those use the chat's own panel) is decided here. Within the member's
 * level it is answered at once; risky and outward ones become Needs-you items; a member below its level is refused.
 */
object Broker {
    private const val TAG = "TeamBroker"
    private val c get() = TeamCore
    /** chat\u0000item → handled (answered or turned into a need). */
    private val seen = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        c.scope.launch {
            AttentionHub.chats.collect { chats -> runCatching { onChats(chats) }.onFailure { Log.w(TAG, "broker: ${it.message}") } }
        }
    }

    /** The member's level now: its own, raised for the whole company for a while, never above its ceiling. */
    fun effectiveAccess(memberId: String): String {
        val m = c.member(memberId) ?: return Access.TALK
        val raise = c.company.value.raiseTo ?: return m.access
        val wanted = if (Access.rank(raise) > Access.rank(m.access)) raise else m.access
        return if (Access.rank(wanted) > Access.rank(m.accessCeiling)) m.accessCeiling else wanted
    }

    private fun onChats(chats: Map<String, AttentionHub.ChatState>) {
        if (!c.attached) return
        val live = HashSet<String>()
        for (ch in chats.values) {
            if (!HiddenChats.isQuiet(ch.id)) continue
            for (item in ch.waiting) {
                val key = ch.id + "\u0000" + item.id
                live += key
                if (!seen.add(key)) continue
                val row = c.db.sessionByNative(ch.id) ?: continue
                val m = c.member(row.memberId) ?: continue
                val why = whyOf(row)
                // the whole command, not the clipped line the pet and notifications show
                val decision = Policy.decide(effectiveAccess(m.id), item.kind, item.tool, item.whole, c.db.allowKeys(m.id))
                c.db.addActivity("access", "${m.name} wants ${item.tool} ${item.text.take(80)} → ${decision.name.lowercase()}", memberId = m.id, taskId = row.taskId)
                when (decision) {
                    Policy.Decision.ALLOW -> c.scope.launch { AttentionHub.answer(ch.id, item.id, "approve") }
                    Policy.Decision.DENY -> c.scope.launch {
                        AttentionHub.answer(ch.id, item.id, "deny", message = "Not allowed at your access level (${effectiveAccess(m.id)}). Do without it, or ask your requester.")
                    }
                    Policy.Decision.ASK -> TeamNeeds.add(id = "n_" + key.hashCode().toUInt().toString(36), kind = if (item.kind == "approval") "approval" else "question",
                        memberId = m.id, taskId = row.taskId, chatId = ch.id, itemId = item.id, text = item.whole.take(4_000), tool = item.tool, why = why,
                        options = item.options)
                }
            }
        }
        // requests that went away (answered elsewhere, the turn ended): their needs go too
        seen.retainAll(live)
        TeamNeeds.items.value.filter { it.chatId != null && (it.kind == "approval" || it.kind == "question") }
            .filter { (it.chatId + "\u0000" + it.itemId) !in live }.forEach { TeamNeeds.drop(it.id) }
    }

    private fun whyOf(row: com.example.gemini.data.teams.TeamSession): String = when (row.place) {
        Place.TASK -> row.taskId?.let { c.db.task(it) }?.let { "for task #${it.num} \"${it.title}\", asked by ${TaskEngine.nameOf(it.requester)}" } ?: "for a task"
        Place.CHAT, Place.SIDE -> row.chatId?.let { c.db.chat(it) }?.let { "in ${it.title}" } ?: "in a chat"
        else -> "in its chat"
    }
}

/** The daily turn budget (docs/teams/09-safety.md § Budgets): member-started work stops when it is used; the user's own goes on. */
object Budget {
    fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun startOfDay(): Long {
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0); cal.set(java.util.Calendar.MINUTE, 0); cal.set(java.util.Calendar.SECOND, 0); cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** (all member turns today, member-started ones). */
    fun usedToday(): Pair<Int, Int> = TeamCore.db.turnsSince(startOfDay())

    /** Member-started work may not start now. */
    fun exhausted(): Boolean {
        val co = TeamCore.company.value
        if (co.dayTurnCap <= 0 || co.capRaisedOn == today()) return false
        return usedToday().second >= co.dayTurnCap
    }
}
