package com.example.gemini.data.teams.growth

import com.example.gemini.data.teams.Member
import com.example.gemini.data.teams.TeamCore
import com.example.gemini.data.teams.mcp.TeamTools
import org.json.JSONObject
import java.io.File

/**
 * `team_note` (docs/teams/10-storage-and-tools.md): a member's memory, lessons, notes about people and the user, and a
 * lead's team rule suggestions. Every write is journaled in `growth`, so the user can Undo it on the Growth tab.
 */
object MemberNotes {
    private const val NOTE_MAX = 600
    private val c get() = TeamCore

    /** (ok, what the tool tells the member). */
    fun call(me: Member, sessionId: String?, args: JSONObject): Pair<Boolean, String> {
        val action = args.optString("action").trim().lowercase().ifEmpty { "add" }
        val raw = args.optString("text").trim()
        if (action == "search") return true to search(me.id, raw)
        val text = TeamTools.redact(raw).replace(Regex("\\s+"), " ").take(NOTE_MAX)
        if (text.isEmpty()) return false to "text is empty."
        val about = args.optString("about").trim().ifEmpty { "me" }
        val target = targetOf(me, about) ?: return false to "about must be me, lesson, you, team, a colleague's name or a topic word."
        if (action == "forget") return forget(me, target, text)
        if (action != "add") return false to "action must be add, forget or search."
        val where = Growth.whereOf(sessionId)
        val day = Growth.day()
        return when (target.kind) {
            "lesson" -> Growth.saveLesson(me, sessionId, text)
            "team" -> Growth.suggestRule(me, sessionId, text)
            "memory" -> {
                val cur = c.files.readMemberFile(me.id, "MEMORY.md")
                if (GrowthText.lineCount(cur) >= Growth.MEMORY_MAX_LINES || cur.length > Growth.MEMORY_MAX_CHARS)
                    return false to "Your memory is full. Save it under a topic word instead, or forget an old line."
                add(me, "MEMORY.md", cur, "- $day · $text", where)
            }
            "you" -> add(me, "YOU.md", c.files.readYou(), "- $text (added by ${me.name}, $day)", where)
            "person" -> {
                val cur = c.files.readMemberFile(me.id, "PEOPLE.md")
                if (cur.length > Growth.PEOPLE_MAX_CHARS) return false to "Your notes about people are full. Forget an old one first."
                if (GrowthText.linesOf(cur, target.name).count { it.isNotBlank() } >= Growth.PERSON_MAX_LINES)
                    return false to "You have ${Growth.PERSON_MAX_LINES} notes about ${target.name}. Forget one first."
                val line = "- $day · $text"
                Growth.write(me.id, "PEOPLE.md", GrowthText.addUnder(cur, target.name, line))
                Growth.journal(me.id, "PEOPLE.md#${target.name}", "add", null, line, where)
                c.recordNote(me.id, target.name, text)
                true to "Saved."
            }
            else -> add(me, target.file, Growth.read(me.id, target.file).ifEmpty { "# ${target.name}\n" }, "- $day · $text", where)
        }
    }

    private fun add(me: Member, file: String, cur: String, line: String, where: String): Pair<Boolean, String> {
        Growth.write(me.id, file, GrowthText.appendLine(cur, line))
        Growth.journal(me.id, file, "add", null, line, where)
        c.recordNote(me.id, Growth.fileLabel(file), line.removePrefix("- "))
        return true to "Saved."
    }

    /** `action=forget`: removes the one line of the target that contains [words]. */
    private fun forget(me: Member, t: Target, words: String): Pair<Boolean, String> {
        if (t.kind == "team") return false to "Team rules are changed by the user on the team page."
        val section = if (t.kind == "person") t.name else null
        val cur = Growth.read(me.id, t.file)
        val hits = GrowthText.matching(cur, words, section)
            // YOU.md: only lines this member added
            .filter { t.kind != "you" || it.contains("(added by ${me.name},") }
        if (hits.isEmpty()) return false to "No line of yours there contains \"$words\"."
        if (hits.size > 1) return false to "${hits.size} lines match; give more words:\n" + hits.take(6).joinToString("\n")
        val next = GrowthText.removeLine(cur, hits[0], section) ?: return false to "That line is gone already."
        Growth.write(me.id, if (t.kind == "person") "PEOPLE.md" else t.file, next)
        Growth.journal(me.id, t.file, "forget", hits[0].trim(), null, "forgotten by ${me.name}")
        return true to "Forgotten."
    }

    private data class Target(val kind: String, val file: String, val name: String = "")

    private fun targetOf(me: Member, about: String): Target? {
        val a = about.trim()
        return when {
            a.equals("me", true) || a.equals("memory", true) -> Target("memory", "MEMORY.md")
            a.equals("lesson", true) || a.equals("self", true) || a.equals("lessons", true) -> Target("lesson", "SELF.md")
            a.equals("you", true) || a.equals("user", true) -> Target("you", "YOU.md")
            a.equals("team", true) -> Target("team", "TEAM.md")
            else -> {
                val who = c.members.value.firstOrNull { it.name.equals(a.removePrefix("@"), true) }
                when {
                    who != null && who.id == me.id -> Target("memory", "MEMORY.md")
                    who != null -> Target("person", "PEOPLE.md#${who.name}", who.name)
                    else -> {
                        val topic = a.lowercase().filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(40)
                        if (topic.isEmpty()) null else Target("topic", "notes/$topic.md", topic)
                    }
                }
            }
        }
    }

    private fun search(memberId: String, query: String): String {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.length > 1 }
        if (words.isEmpty()) return "Give some words to look for."
        val dir = c.files.memberDir(memberId)
        val sources = listOf(File(dir, "MEMORY.md"), File(dir, "SELF.md"), File(dir, "PEOPLE.md")) +
            (File(dir, "notes").listFiles()?.toList().orEmpty())
        val hits = sources.filter { it.isFile }.flatMap { f -> f.readLines().filter { l -> words.any { l.lowercase().contains(it) } }.map { "${f.name}: ${it.trim()}" } }
        return hits.take(20).joinToString("\n").ifBlank { "Nothing found." }
    }
}
