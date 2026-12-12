package com.example.gemini.data.teams.growth

import com.example.gemini.data.memory.MemoryBridgeClient
import com.example.gemini.data.teams.ChatLine
import com.example.gemini.data.teams.Member
import com.example.gemini.data.teams.Place
import com.example.gemini.data.teams.TeamChat
import com.example.gemini.data.teams.TeamCore
import com.example.gemini.data.teams.TeamTask
import com.example.gemini.data.teams.mcp.TeamTools
import com.example.gemini.data.teams.safety.TeamNeeds
import com.example.gemini.data.teams.store.TeamFiles
import com.example.gemini.data.teams.store.TeamsDb
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Growth on the phone (docs/teams/05-growth.md): feedback recorded by code (reactions, corrections, praise, reviews,
 * answers to suggestions) reaches the member's next normal turn with a nudge to save a lasting lesson; every change a
 * member makes to its files is journaled with Undo; leads suggest team rules the user accepts. No nightly run.
 */
object Growth {
    const val UP = "up"
    const val DOWN = "down"
    const val CORRECTION = "correction"
    const val PRAISE = "praise"
    const val REVIEW_PASS = "review_pass"
    const val REVIEW_ISSUES = "review_issues"
    const val RULE_YES = "rule_yes"
    const val RULE_NO = "rule_no"
    const val LESSON_YES = "lesson_yes"
    const val LESSON_NO = "lesson_no"
    val FEEDBACK = setOf(UP, DOWN, CORRECTION, PRAISE, REVIEW_PASS, REVIEW_ISSUES, RULE_YES, RULE_NO, LESSON_YES, LESSON_NO)

    const val SELF_MAX_LINES = 40
    const val SELF_MAX_CHARS = 3_000
    const val PERSON_MAX_LINES = 12
    const val PEOPLE_MAX_CHARS = 6_000
    const val MEMORY_MAX_LINES = 120
    const val MEMORY_MAX_CHARS = 8_000
    /** At most this many feedback items in one turn (the newest). */
    private const val FEEDBACK_MAX = 8

    private val c get() = TeamCore

    // ------------------------------------------------------------------ recording feedback

    /** The user's 👍 / 👎 on a member's line (null = take it back). Nothing runs; the member reads it next turn. */
    fun react(seq: Long, value: String?) {
        val line = c.db.line(seq) ?: return
        val m = c.member(line.speaker) ?: return
        c.db.setReaction(seq, value)
        c.db.deleteLineSignals(seq, listOf(UP, DOWN))
        if (value == UP || value == DOWN) {
            c.db.addSignal(value, m.id, lineSeq = seq, data = data(where = chatWhere(line.chatId), ref = line.text))
        }
        c.bump()
    }

    /** Long-press → "Tell Raj what was wrong": a correction for the member's next turn. */
    fun tellWrong(seq: Long, text: String) {
        val line = c.db.line(seq) ?: return
        val m = c.member(line.speaker) ?: return
        val t = text.trim().ifEmpty { return }
        c.db.addSignal(CORRECTION, m.id, lineSeq = seq, data = data(text = t, where = chatWhere(line.chatId), ref = line.text))
        c.db.addActivity("growth", "You told ${m.name} what was wrong: ${GrowthText.clip(t, 100)}", memberId = m.id, chatId = line.chatId)
        c.bump()
    }

    /** A DM message to [m] that starts like a correction: handed over in the same turn (with the nudge). */
    fun onDmMessage(m: Member, text: String) {
        if (!GrowthText.isCorrection(text)) return
        c.db.addSignal(CORRECTION, m.id, data = data(text = text, where = "in your DM"))
    }

    /** The user replied to a member's line in a chat, starting like a correction. */
    fun onChatReply(chat: TeamChat, replied: ChatLine, text: String) {
        val m = c.member(replied.speaker) ?: return
        if (!GrowthText.isCorrection(text)) return
        c.db.addSignal(CORRECTION, m.id, lineSeq = replied.seq, data = data(text = text, where = "in \"${chat.title}\"", ref = replied.text))
    }

    /** Member page ⋮ → Praise. */
    fun praise(memberId: String) {
        val m = c.member(memberId) ?: return
        val last = c.db.lifeSince(m.id, 0, 1).lastOrNull()
        c.db.addSignal(PRAISE, m.id, data = data(ref = last?.let { "${it.place} · ${it.text}" }))
        c.db.addActivity("growth", "You praised ${m.name}", memberId = m.id)
        c.bump()
    }

    /** A reviewer answered on [t] (owner and reviewer both kept: the stats line counts them). */
    fun onReview(t: TeamTask, reviewer: String, pass: Boolean, text: String) {
        c.db.addSignal(if (pass) REVIEW_PASS else REVIEW_ISSUES, t.owner, otherId = reviewer, taskId = t.id,
            data = data(text = if (pass) null else text.trim().removePrefix("ISSUES:").trim(), task = "#${t.num} \"${GrowthText.clip(t.title, 50)}\""))
    }

    // ------------------------------------------------------------------ feedback in the next turn

    /** The hidden "Feedback since your last turn" block for [m]'s turn (each signal once), or null. */
    @Synchronized
    fun feedbackFor(m: Member): String? {
        if (!c.attached) return null
        val key = "fb:${m.id}"
        val list = c.db.signalsOf(m.id, c.db.seen(key)).filter { it.kind in FEEDBACK }
        if (list.isEmpty()) return null
        c.db.setSeen(key, list.maxOf { it.id })
        // learning off: feedback is dropped, not saved up for later
        if (!m.growth) return null
        return GrowthText.feedbackBlock(list.takeLast(FEEDBACK_MAX).mapNotNull { describe(it) })
    }

    /** Feedback that waits for [memberId]'s next turn. */
    fun pendingFeedback(memberId: String): List<String> =
        if (!c.attached) emptyList() else c.db.signalsOf(memberId, c.db.seen("fb:$memberId")).filter { it.kind in FEEDBACK }.mapNotNull { describe(it) }

    private fun describe(s: TeamsDb.Signal): String? {
        val d = runCatching { JSONObject(s.data ?: "{}") }.getOrDefault(JSONObject())
        val text = GrowthText.clip(d.optString("text"), 300)
        val where = d.optString("where")
        val ref = GrowthText.clip(d.optString("ref"), 160)
        return when (s.kind) {
            UP -> "The user reacted 👍 to your line $where: \"$ref\""
            DOWN -> "The user reacted 👎 to your line $where: \"$ref\""
            CORRECTION -> "The user said you were wrong $where: \"$text\"" + if (ref.isNotBlank()) " (about your line: \"$ref\")" else ""
            PRAISE -> "The user praised your work" + if (ref.isNotBlank()) " (your latest: $ref)" else "."
            REVIEW_ISSUES -> "${name(s.otherId)}'s review of ${d.optString("task")} found issues: \"$text\""
            REVIEW_PASS -> "${name(s.otherId)}'s review of ${d.optString("task")} passed."
            RULE_YES -> "The user accepted your team rule for ${d.optString("team")}: \"$text\""
            RULE_NO -> "The user said no to your team rule suggestion for ${d.optString("team")}: \"$text\""
            LESSON_YES -> "The user kept your lesson: \"$text\""
            LESSON_NO -> "The user did not keep your lesson: \"$text\""
            else -> null
        }
    }

    // ------------------------------------------------------------------ journal and Undo

    fun journal(memberId: String, file: String, op: String, before: String?, after: String?, because: String?): Long {
        val id = c.db.addGrowth(memberId, file, op, before, after, because)
        c.bump()
        return id
    }

    fun history(memberId: String) = c.db.growthOf(memberId)

    /** Undo one change: an added line goes, a forgotten line comes back, a reset file is restored (keeping newer lines). */
    fun undo(id: Long): Result<Unit> = runCatching {
        val g = c.db.growthRow(id) ?: error("That change is gone")
        check(g.undoneAt == null) { "Already undone" }
        val cur = read(g.memberId, g.file)
        val section = sectionOf(g.file)
        val next = when (g.op) {
            "add" -> GrowthText.removeLine(cur, g.after.orEmpty(), section) ?: error("That line is not there any more")
            "forget" -> if (section != null) GrowthText.addUnder(cur, section, g.before.orEmpty()) else GrowthText.appendLine(cur, g.before.orEmpty())
            "reset" -> GrowthText.mergeBack(g.before.orEmpty(), cur)
            else -> error("This change can't be undone")
        }
        write(g.memberId, g.file, next)
        c.db.markUndone(id)
        c.db.addActivity("growth", "Undone: ${fileLabel(g.file)} · ${GrowthText.clip(g.after ?: g.before ?: "", 80)}",
            memberId = g.memberId.takeIf { it != "you" })
        c.bump()
    }

    /** Member ⋮ → Reset growth: Self and People emptied (Memory kept), journaled so Undo brings them back. */
    fun resetGrowth(memberId: String) {
        val m = c.member(memberId) ?: return
        for (f in listOf("SELF.md", "PEOPLE.md")) {
            val cur = c.files.readMemberFile(m.id, f)
            if (cur.isBlank()) continue
            c.files.writeMemberFile(m.id, f, "")
            journal(m.id, f, "reset", cur, null, "Reset growth (by you)")
        }
        c.db.addActivity("growth", "${m.name}'s growth was reset", memberId = m.id)
        c.bump()
    }

    /** "Raj learned something" since the user last opened his Growth tab. */
    fun grew(memberId: String): Boolean = c.attached && c.db.lastGrewId(memberId) > c.db.seen("grew:$memberId")

    fun markGrowthSeen(memberId: String) {
        val last = c.db.lastGrewId(memberId)
        if (last > c.db.seen("grew:$memberId")) { c.db.setSeen("grew:$memberId", last); c.bump() }
    }

    /** SELF.md, PEOPLE.md#Name, MEMORY.md, notes/x.md, YOU.md, TEAM.md#teamId. */
    internal fun read(memberId: String, file: String): String = when {
        file == "YOU.md" -> c.files.readYou()
        file.startsWith("TEAM.md#") -> c.files.readTeamNotes(file.substringAfter('#'))
        file.startsWith("PEOPLE.md") -> c.files.readMemberFile(memberId, "PEOPLE.md")
        file.startsWith("notes/") -> File(c.files.memberDir(memberId), file).let { if (it.isFile) it.readText() else "" }
        else -> c.files.readMemberFile(memberId, file)
    }

    internal fun write(memberId: String, file: String, text: String) {
        when {
            file == "YOU.md" -> TeamFiles.writeText(c.files.youFile, text)
            file.startsWith("TEAM.md#") -> c.writeTeamNotes(file.substringAfter('#'), text)
            file.startsWith("PEOPLE.md") -> c.files.writeMemberFile(memberId, "PEOPLE.md", text)
            file.startsWith("notes/") -> TeamFiles.writeText(File(c.files.memberDir(memberId), file), text)
            else -> c.files.writeMemberFile(memberId, file, text)
        }
        c.bump()
    }

    private fun sectionOf(file: String) = if (file.startsWith("PEOPLE.md#")) file.substringAfter('#') else null

    /** The file part of a history row, in words (data, English like the life log). */
    fun fileLabel(file: String): String = when {
        file == "SELF.md" -> "lesson"
        file == "PEOPLE.md" -> "notes about people"
        file.startsWith("PEOPLE.md#") -> "note about ${file.substringAfter('#')}"
        file == "MEMORY.md" -> "memory"
        file == "YOU.md" -> "about you"
        file.startsWith("TEAM.md#") -> "team rule (${c.teams.value.firstOrNull { it.id == file.substringAfter('#') }?.name ?: "a team"})"
        file.startsWith("notes/") -> "topic ${file.removePrefix("notes/").removeSuffix(".md")}"
        else -> file
    }

    // ------------------------------------------------------------------ lessons and team rules

    /** `team_note about="lesson"`: a line in SELF.md (or a quiet Needs-you item when the user asked to see lessons first). */
    fun saveLesson(m: Member, sessionId: String?, text: String): Pair<Boolean, String> {
        val cur = c.files.readMemberFile(m.id, "SELF.md")
        val line = "- $text"
        if (cur.lines().any { it.trim().equals(line, true) }) return true to "You already have that lesson."
        if (GrowthText.lineCount(cur) >= SELF_MAX_LINES || cur.length + line.length > SELF_MAX_CHARS)
            return false to "Your lessons are full ($SELF_MAX_LINES lines). Forget one first: team_note action=forget about=lesson text=<words of it>."
        val soul = c.files.readMemberFile(m.id, "SOUL.md").lowercase()
        if (text.length > 20 && soul.contains(text.lowercase().trimEnd('.'))) return true to "That is already in your soul."
        val where = whereOf(sessionId)
        if (m.askBeforeSelf) {
            TeamNeeds.add(id = "lesson-" + UUID.randomUUID().toString().take(10), kind = "lesson", memberId = m.id, taskId = null, chatId = null,
                itemId = m.id, text = text, tool = "lesson", why = where, quiet = true)
            return true to "Saved for the user to approve (they see your lessons first)."
        }
        writeLesson(m, text, where)
        return true to "Saved."
    }

    private fun writeLesson(m: Member, text: String, because: String) {
        val line = "- $text"
        c.files.writeMemberFile(m.id, "SELF.md", GrowthText.appendLine(c.files.readMemberFile(m.id, "SELF.md"), line))
        journal(m.id, "SELF.md", "add", null, line, because)
        c.db.addActivity("growth", "${m.name} learned: ${GrowthText.clip(text, 100)}", memberId = m.id)
    }

    /** The user's answer to a lesson waiting in Needs you. */
    fun answerLesson(item: TeamNeeds.Item, keep: Boolean, text: String?) {
        val m = c.member(item.memberId) ?: return
        val t = GrowthText.clip(TeamTools.redact(text ?: item.text), 300)
        if (keep) writeLesson(m, t, item.why + " · kept by you")
        c.db.addSignal(if (keep) LESSON_YES else LESSON_NO, m.id, data = data(text = t))
    }

    /** `team_note about="team"`: a lead suggests a rule for its team (a quiet Needs-you item; TEAM.md on Accept). */
    fun suggestRule(m: Member, sessionId: String?, text: String): Pair<Boolean, String> {
        val led = c.teams.value.filter { it.lead == m.id }
        if (led.isEmpty()) {
            val lead = m.teams.firstNotNullOfOrNull { tid -> c.teams.value.firstOrNull { it.id == tid }?.lead?.let { c.member(it) } }
            return false to "Only a team's lead can suggest team rules." + (lead?.let { " Suggest it to ${it.name} with team_message." } ?: "")
        }
        val here = sessionId?.let { c.db.session(it) }?.chatId?.let { c.db.chat(it)?.teamId }
        val team = led.firstOrNull { it.id == here } ?: led.first()
        if (TeamNeeds.items.value.any { it.kind == "rule" && it.itemId == team.id })
            return false to "Your earlier suggestion for ${team.name} still waits for the user."
        TeamNeeds.add(id = "rule-" + UUID.randomUUID().toString().take(10), kind = "rule", memberId = m.id, taskId = null, chatId = null,
            itemId = team.id, text = text, tool = "rule", why = "for team ${team.name}", quiet = true)
        c.db.addActivity("growth", "${m.name} suggested a rule for ${team.name}: ${GrowthText.clip(text, 100)}", memberId = m.id, teamId = team.id)
        return true to "Suggested to the user. It goes into ${team.name}'s team notes if they accept."
    }

    /** The user's answer to a rule suggestion: Accept (maybe edited) → TEAM.md, journaled under the lead. */
    fun answerRule(item: TeamNeeds.Item, accept: Boolean, text: String?) {
        val team = c.teams.value.firstOrNull { it.id == item.itemId } ?: return
        val lead = item.memberId ?: return
        val rule = GrowthText.clip(TeamTools.redact(text ?: item.text), 300)
        if (accept) {
            val line = "- $rule (suggested by ${name(lead)}, ${day()})"
            c.writeTeamNotes(team.id, GrowthText.appendLine(c.files.readTeamNotes(team.id), line))
            journal(lead, "TEAM.md#${team.id}", "add", null, line, "your suggestion, accepted by the user")
            c.db.addActivity("growth", "New team rule for ${team.name}: ${GrowthText.clip(rule, 100)}", memberId = lead, teamId = team.id)
        }
        c.db.addSignal(if (accept) RULE_YES else RULE_NO, lead, data = data(text = rule, team = team.name))
        c.bump()
    }

    // ------------------------------------------------------------------ YOU.md, Agent Memory

    fun youLines(): List<String> = if (!c.attached) emptyList() else c.files.readYou().lines().filter { it.isNotBlank() }

    fun removeYouLine(line: String) {
        val cur = c.files.readYou()
        GrowthText.removeLine(cur, line)?.let {
            TeamFiles.writeText(c.files.youFile, it)
            c.db.addGrowth("you", "YOU.md", "forget", line, null, "removed by you")
            c.bump()
        }
    }

    /** Settings → Teams → Import from Agent Memory: the user's global memories into YOU.md, once each. Returns how many. */
    suspend fun importAgentMemory(): Result<Int> = runCatching {
        val (_, list) = MemoryBridgeClient.list().getOrThrow()
        var cur = c.files.readYou()
        var n = 0
        for (mem in list.filter { !it.isProject }) {
            val mark = "(from Agent Memory: ${mem.name})"
            if (cur.contains(mark)) continue
            val body = mem.description.ifBlank { mem.text.lines().firstOrNull { it.isNotBlank() }.orEmpty() }.trim()
            if (body.isEmpty()) continue
            val line = "- ${GrowthText.clip(TeamTools.redact(body), 240)} $mark"
            cur = GrowthText.appendLine(cur, line)
            c.db.addGrowth("you", "YOU.md", "add", null, line, "imported from Agent Memory")
            n++
        }
        if (n > 0) {
            TeamFiles.writeText(c.files.youFile, cur)
            c.db.addActivity("growth", "Imported $n notes from Agent Memory into what members know about you")
        }
        c.bump()
        n
    }

    // ------------------------------------------------------------------ the stats line (by code, docs/teams/05-growth.md)

    private class Facts(val trees: List<Pair<Set<String>, Long>>, val reviews: List<TeamsDb.Signal>, val at: Long)

    @Volatile
    private var facts: Facts? = null

    private fun facts(): Facts {
        val now = System.currentTimeMillis()
        facts?.let { if (now - it.at < 20_000) return it }
        val trees = c.db.tasks(limit = 3_000).groupBy { it.rootId }.map { (_, ts) ->
            ts.flatMap { listOfNotNull(it.owner, it.reviewer, it.requester.takeIf { r -> r != "user" }) }.toSet() to ts.maxOf { it.updatedAt }
        }.filter { it.first.size >= 2 }
        return Facts(trees, c.db.signalsOfKinds(listOf(REVIEW_PASS, REVIEW_ISSUES)), now).also { facts = it }
    }

    /** "worked together 7× · last 3 Dec · your reviews of them: 5 pass, 1 issues" between [me] and [other]. */
    fun statsLine(me: String, other: String): String? {
        if (!c.attached) return null
        val f = facts()
        val both = f.trees.filter { me in it.first && other in it.first }
        val mine = f.reviews.filter { it.otherId == me && it.memberId == other }
        val theirs = f.reviews.filter { it.memberId == me && it.otherId == other }
        return GrowthText.statsLine(both.size, both.maxOfOrNull { it.second },
            mine.count { it.kind == REVIEW_PASS }, mine.count { it.kind == REVIEW_ISSUES },
            theirs.count { it.kind == REVIEW_PASS }, theirs.count { it.kind == REVIEW_ISSUES })
    }

    // ------------------------------------------------------------------ helpers

    /** Where a session works, in words ("in \"Core\"", "on task #4 …", "in a DM with the user"). */
    fun whereOf(sessionId: String?): String {
        val s = sessionId?.let { c.db.session(it) } ?: return "in a chat"
        return when (s.place) {
            Place.DM -> "in a DM with the user"
            Place.TASK -> s.taskId?.let { c.db.task(it) }?.let { "on task #${it.num} \"${GrowthText.clip(it.title, 40)}\"" } ?: "on a task"
            else -> s.chatId?.let { c.db.chat(it) }?.let { "in \"${it.title}\"" } ?: "in a chat"
        }
    }

    private fun chatWhere(chatId: String) = c.db.chat(chatId)?.let { "in \"${it.title}\"" } ?: "in a chat"

    private fun name(id: String?) = c.member(id)?.name ?: "A former member"

    fun day(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun data(text: String? = null, where: String? = null, ref: String? = null, task: String? = null, team: String? = null): String =
        JSONObject().apply {
            text?.let { put("text", GrowthText.clip(it, 600)) }
            where?.let { put("where", it) }
            ref?.let { put("ref", GrowthText.clip(it, 300)) }
            task?.let { put("task", it) }
            team?.let { put("team", it) }
        }.toString()
}
