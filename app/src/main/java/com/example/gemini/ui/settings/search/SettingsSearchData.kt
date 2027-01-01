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
        // Legacy aliases: route to consolidated hubs so search doesn't list duplicate pages.
        SettingsSection.THEMES,
        SettingsSection.VOICE_DICTATION,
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
        val hiddenTitles = setOf(
            "Group Chats by Workspace",
            "Group Agent Steps",
            "Fold after steps in a row",
            "Show Message Stats",
            "Show reply cost",
            "Chat Header Icons",
            "Floating App Switcher",
            "Speech Speed",
            "Universal MCP Servers",
            "Waking Aura"
        )
        val lines = GeneratedSettingsIndex.DATA.split('\n')
        for (i in 0 until GeneratedSettingsIndex.COUNT) {
            val f = lines.getOrNull(i)?.split('\t') ?: continue
            val section = GeneratedSettingsIndex.section(i)
            if (!available(section)) continue
            val title = GeneratedSettingsIndex.title(i)
            if (title in hiddenTitles) continue
            val page = f.getOrNull(1)?.takeIf { it.isNotEmpty() }
            out += SettingsIndexEntry(
                id = f[0],
                section = section,
                page = page,
                title = title,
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
        // Keep renamed / relocated settings searchable by both old and new names
        listOf(
            SettingsIndexEntry("alias:speech_dictation", SettingsSection.JARVIS, null, "Speech & Dictation", "Shake to wake & wake word trigger", "speech dictation wake word shake voice", null, Kind.ITEM, path(SettingsSection.JARVIS, null)),
            SettingsIndexEntry("alias:wake_word", SettingsSection.JARVIS, null, "Wake Word Trigger", "Hands-free custom phrase like Jago Jarvis", "wake phrase jago jarvis trigger voice hands-free", null, Kind.ITEM, path(SettingsSection.JARVIS, null)),
            SettingsIndexEntry("alias:shake_wake", SettingsSection.JARVIS, null, "Shake to Wake Aura Voice", "Two deliberate shakes wake Aura Voice", "shake wake gesture dictation", null, Kind.ITEM, path(SettingsSection.JARVIS, null)),
            SettingsIndexEntry("alias:vibrate_done", SettingsSection.NOTIFICATIONS, null, "Vibrate when a chat finishes", "Haptic buzz when a reply completes", "vibrate haptic notification alert", null, Kind.ITEM, path(SettingsSection.NOTIFICATIONS, null)),
            SettingsIndexEntry("alias:chat_alerts", SettingsSection.NOTIFICATIONS, null, "Chat notifications & alerts", "Background reply and approval notifications", "alerts push sound notifications", null, Kind.ITEM, path(SettingsSection.NOTIFICATIONS, null)),
            SettingsIndexEntry("alias:custom_prompt", SettingsSection.MEMORY_INSTRUCTIONS, null, "Custom system prompt", "Per-agent instructions for new chats", "system prompt instructions custom", null, Kind.ITEM, path(SettingsSection.MEMORY_INSTRUCTIONS, null)),
            SettingsIndexEntry("alias:custom_plugins", SettingsSection.WEBVIEW_EXTENSIONS, null, "WebView Extensions / Custom Plugins", "Install, enable and reload JS plugins", "custom plugins webview extensions", null, Kind.ITEM, path(SettingsSection.CAPABILITIES, null)),
            SettingsIndexEntry("alias:adb", SettingsSection.ADB_CONNECT, null, "ADB Wireless Connect", "Pair and connect adb over Wi-Fi", "adb wireless debugging device tools", null, Kind.ITEM, path(SettingsSection.DEVICE_TOOLS, null)),
            SettingsIndexEntry("alias:project_checkpoints", SettingsSection.PROJECT_CHECKPOINTS, null, "Project Checkpoints", "Git rollback checkpoints before edits", "checkpoints git rollback workspace", null, Kind.ITEM, path(SettingsSection.SERVERS_WORKSPACE, null)),
            SettingsIndexEntry("alias:slash_commands", SettingsSection.SLASH_COMMANDS, null, "Slash Commands", "Create and manage custom / commands", "slash commands shortcuts memory instructions", null, Kind.ITEM, path(SettingsSection.MEMORY_INSTRUCTIONS, null)),
            SettingsIndexEntry("alias:system_auth", SettingsSection.JARVIS_PERMISSIONS, null, "System Authorizations", "Android permissions & privacy controls", "permissions privacy authorizations connectors", null, Kind.ITEM, path(SettingsSection.CONNECTORS, null))
        ).forEach { out += it }
        for (name in mcpNames.distinct()) {
            out += SettingsIndexEntry(
                "mcp:$name", SettingsSection.MCP, null, name, null,
                "mcp server", null, Kind.ITEM, path(SettingsSection.MCP, null)
            )
        }
        return out
    }
}
