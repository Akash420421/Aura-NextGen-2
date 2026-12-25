package com.example.gemini.ui.settings.search

import com.example.gemini.theme.ThemeManager
import com.example.gemini.ui.claude.ClaudeSettingsPage
import com.example.gemini.ui.codex.CodexSettingsPage
import com.example.gemini.ui.dsh.DshSettingsPage
import com.example.gemini.ui.zcode.ZcodeSettingsPage
import com.example.gemini.ui.opencode.OpenCodeSettingsPage
import com.example.gemini.ui.settings.SettingsSection
import com.example.gemini.ui.settings.search.SettingsIndexEntry.Kind

/** Builds the Settings search index from pages, build-time rows, themes, and active MCP servers. */
internal object SettingsSearchData {
    private val NOT_PAGES = setOf(
        SettingsSection.MAIN,
        // Legacy alias: THEMES routes to the consolidated Appearance screen, so don't list a second page.
        SettingsSection.THEMES,
        SettingsSection.CLAUDE_PAGE,
        SettingsSection.OPENCODE_PAGE,
        SettingsSection.CODEX_PAGE,
        SettingsSection.DSH_PAGE,
        SettingsSection.ZCODE_PAGE,
        SettingsSection.JARVIS_SETUP,
    )

    private fun subPages(section: SettingsSection): List<Triple<String, String, String>> = when (section) {
        SettingsSection.CLAUDE_PAGE -> ClaudeSettingsPage.entries.map { Triple(it.name, it.title, it.subtitle) }
        SettingsSection.OPENCODE_PAGE -> OpenCodeSettingsPage.entries.map { Triple(it.name, it.title, it.subtitle) }
        SettingsSection.CODEX_PAGE -> CodexSettingsPage.entries.map { Triple(it.name, it.title, it.subtitle) }
        SettingsSection.DSH_PAGE -> DshSettingsPage.entries.filter { it != DshSettingsPage.BROWSER }.map { Triple(it.name, it.title, it.subtitle) }
        SettingsSection.ZCODE_PAGE -> ZcodeSettingsPage.entries.map { Triple(it.name, it.title, it.subtitle) }
        else -> emptyList()
    }

    fun pageTitle(section: SettingsSection, page: String?): String? {
        if (page == null) return null
        return subPages(section).firstOrNull { it.first == page }?.second
    }

    fun chain(section: SettingsSection): List<SettingsSection> {
        val out = ArrayList<SettingsSection>()
        var s = section
        var guard = 0
        while (s != SettingsSection.MAIN && guard++ < 8) {
            out.add(0, s)
            s = s.parent
        }
        return out
    }

    fun path(section: SettingsSection, page: String?, includeSelf: Boolean = true): String {
        val c = chain(section).let { if (includeSelf) it else it.dropLast(1) }
        return c.mapIndexed { i, s -> if (i == c.lastIndex && s == section) pageTitle(s, page) ?: s.title else s.title }
            .joinToString(" › ")
    }

    fun top(section: SettingsSection): SettingsSection = chain(section).firstOrNull() ?: section

    fun build(available: (SettingsSection) -> Boolean, dynamic: List<SettingsIndexEntry>): SettingsSearchIndex {
        val out = ArrayList<SettingsIndexEntry>(GeneratedSettingsIndex.COUNT + 100 + dynamic.size)
        for (s in SettingsSection.entries) {
            if (s in NOT_PAGES || !available(s)) continue
            out += SettingsIndexEntry("page:${s.name}", s, null, s.title, s.subtitle, "", null, Kind.PAGE, path(s, null, includeSelf = false))
        }
        for (s in listOf(SettingsSection.CLAUDE_PAGE, SettingsSection.OPENCODE_PAGE, SettingsSection.CODEX_PAGE, SettingsSection.DSH_PAGE, SettingsSection.ZCODE_PAGE)) {
            if (!available(s)) continue
            for ((name, title, subtitle) in subPages(s)) {
                out += SettingsIndexEntry("page:${s.name}:$name", s, name, title, subtitle, "", null, Kind.PAGE, path(s, null, includeSelf = false))
            }
        }
        val lines = GeneratedSettingsIndex.DATA.split('\n')
        for (i in 0 until GeneratedSettingsIndex.COUNT) {
            val f = lines.getOrNull(i)?.split('\t') ?: continue
            val section = GeneratedSettingsIndex.section(i)
            if (!available(section)) continue
            val page = f.getOrNull(1)?.takeIf { it.isNotEmpty() }
            out += SettingsIndexEntry(
                id = f[0],
                section = section,
                page = page,
                title = GeneratedSettingsIndex.title(i),
                hint = GeneratedSettingsIndex.hint(i),
                keywords = f.getOrNull(2).orEmpty(),
                jarvis = f.getOrNull(3)?.takeIf { it.isNotEmpty() },
                kind = Kind.SETTING,
                path = path(section, page)
            )
        }
        out += dynamic.filter { available(it.section) }
        return SettingsSearchIndex(out)
    }

    fun dynamic(mcpNames: List<String>): List<SettingsIndexEntry> {
        val out = ArrayList<SettingsIndexEntry>()
        runCatching {
            for (t in ThemeManager.all()) {
                out += SettingsIndexEntry(
                    "theme:${t.id}", SettingsSection.APPEARANCE, null, t.name, t.about.ifBlank { null },
                    "theme", null, Kind.ITEM, path(SettingsSection.APPEARANCE, null)
                )
            }
        }
        for (name in mcpNames.distinct()) {
            out += SettingsIndexEntry(
                "mcp:$name", SettingsSection.MCP, null, name, null,
                "mcp server", null, Kind.ITEM, path(SettingsSection.MCP, null)
            )
        }
        return out
    }
}
