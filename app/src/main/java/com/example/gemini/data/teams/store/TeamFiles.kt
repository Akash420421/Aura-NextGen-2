package com.example.gemini.data.teams.store

import com.example.gemini.data.teams.CompanySettings
import com.example.gemini.data.teams.Member
import com.example.gemini.data.teams.Team
import com.example.gemini.data.teams.TeamJson
import java.io.File

/**
 * The Markdown and JSON files of Teams under `~/.antigem/teams/` (docs/teams/10-storage-and-tools.md § Files). Everything
 * a person may read or edit is a plain file; every write goes through a temp file + rename, so a killed app never leaves
 * half a file.
 */
class TeamFiles(val root: File) {

    val membersDir: File get() = File(root, "members")
    val teamsDir: File get() = File(root, "teams")
    val companyFile: File get() = File(root, "company.json")
    val youFile: File get() = File(root, "YOU.md")
    val dbFile: File get() = File(root, "teams.db")

    fun memberDir(id: String) = File(membersDir, safeId(id))
    fun teamDir(id: String) = File(teamsDir, safeId(id))

    // ------------------------------------------------------------------ company

    fun readCompany(): CompanySettings = readJson(companyFile) { TeamJson.decodeFromString(CompanySettings.serializer(), it) } ?: CompanySettings()

    fun writeCompany(c: CompanySettings) = writeText(companyFile, TeamJson.encodeToString(CompanySettings.serializer(), c))

    fun readYou(): String = readText(youFile)

    // ------------------------------------------------------------------ members

    fun listMembers(): List<Member> = membersDir.listFiles()?.filter { it.isDirectory }?.mapNotNull { readMember(it.name) }
        ?.sortedBy { it.createdAt }.orEmpty()

    fun readMember(id: String): Member? =
        readJson(File(memberDir(id), "member.json")) { TeamJson.decodeFromString(Member.serializer(), it) }

    fun writeMember(m: Member) {
        val dir = memberDir(m.id)
        dir.mkdirs()
        writeText(File(dir, "member.json"), TeamJson.encodeToString(Member.serializer(), m))
    }

    /** SOUL.md, SELF.md, PEOPLE.md, MEMORY.md of a member ("" when missing). */
    fun readMemberFile(id: String, name: String): String = readText(File(memberDir(id), name))

    fun writeMemberFile(id: String, name: String, text: String) {
        val dir = memberDir(id)
        dir.mkdirs()
        writeText(File(dir, name), text)
    }

    fun deleteMember(id: String) {
        memberDir(id).deleteRecursively()
    }

    // ------------------------------------------------------------------ teams

    fun listTeams(): List<Team> = teamsDir.listFiles()?.filter { it.isDirectory }?.mapNotNull { readTeam(it.name) }
        ?.sortedBy { it.createdAt }.orEmpty()

    fun readTeam(id: String): Team? = readJson(File(teamDir(id), "team.json")) { TeamJson.decodeFromString(Team.serializer(), it) }

    fun writeTeam(t: Team) {
        val dir = teamDir(t.id)
        dir.mkdirs()
        writeText(File(dir, "team.json"), TeamJson.encodeToString(Team.serializer(), t))
    }

    fun readTeamNotes(id: String): String = readText(File(teamDir(id), "TEAM.md"))

    fun deleteTeam(id: String) {
        teamDir(id).deleteRecursively()
    }

    // ------------------------------------------------------------------ helpers

    private fun <T> readJson(f: File, parse: (String) -> T): T? =
        if (!f.isFile) null else runCatching { parse(f.readText()) }.getOrNull()

    private fun readText(f: File): String = if (f.isFile) runCatching { f.readText() }.getOrDefault("") else ""

    companion object {
        /** Folder for `~/.antigem/teams` under the app's home ([home] = LocalEnvironmentManager.getHomeDir). */
        fun under(home: File) = TeamFiles(File(home, ".antigem/teams"))

        /** Ids become folder names: letters, digits, '-' and '_' only. */
        fun safeId(id: String): String = id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64).ifEmpty { "_" }

        fun writeText(f: File, text: String) {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, ".${f.name}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) {
                    f.writeText(text)
                    tmp.delete()
                }
            }
        }
    }
}
