package com.example.gemini.data.skills

import android.content.Context
import com.example.gemini.data.context.GlobalContext
import com.example.gemini.data.remote.CustomSlashCommands
import org.json.JSONArray
import org.json.JSONObject

/**
 * aura_control_mcp: Shared MCP endpoint (`/aura_control`) exposing Skill management (`~/.auraai/skills` +
 * synced agent roots), Custom Slash Commands, Global Context entries, and Document Fetching (Google Docs
 * export + Browser fallback) to EVERY connected coding agent cleanly.
 *
 * All write/delete actions gate on [AuraSkillInstaller.requestUserConfirmation] so nothing saves silently.
 */
object AuraControlMcp {

    const val INSTRUCTIONS = "Controls Aura AI's shared skills (~/.auraai/skills + active agent skill folders), " +
        "custom slash commands, global context instructions, and document fetching (including Google Docs). " +
        "Before installing a skill, saving a slash command, or editing global context, call aura_fetch_doc when " +
        "given a URL; every save/delete tool prompts the user with a 1-tap confirmation dialog."

    private fun prop(type: String, description: String, enum: List<String>? = null) = JSONObject().apply {
        put("type", type)
        put("description", description)
        enum?.let { put("enum", JSONArray(it)) }
    }

    private fun tool(
        name: String,
        description: String,
        required: List<String> = emptyList(),
        vararg props: Pair<String, JSONObject>
    ) = JSONObject().apply {
        put("name", name)
        put("description", description)
        put("inputSchema", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply { props.forEach { (k, v) -> put(k, v) } })
            if (required.isNotEmpty()) put("required", JSONArray(required))
        })
    }

    fun tools(): JSONArray = JSONArray().apply {
        put(tool(
            "aura_fetch_doc",
            "Fetch text/Markdown from a URL (automatically rewrites Google Docs/Sheets/Slides/Drive and GitHub blob links to clean export URLs, with in-app Browser fallback if sign-in is needed).",
            listOf("url"),
            "url" to prop("string", "HTTP(S) URL or Google Docs link"),
            "format" to prop("string", "Export format for Google Docs: txt (default) or md", listOf("txt", "md")),
            "use_browser_fallback" to prop("boolean", "Retry via in-app Browser if sign-in is required (default true)")
        ))
        put(tool("aura_skill_list", "List installed SKILL.md folders in ~/.auraai/skills and agent skill directories."))
        put(tool(
            "aura_skill_install",
            "Install or update a skill markdown file (`SKILL.md`) into ~/.auraai/skills/<slug> and synced agent folders after 1-tap user confirmation.",
            listOf("slug", "content"),
            "slug" to prop("string", "Lowercase skill slug (e.g. 'my-skill')"),
            "content" to prop("string", "Full SKILL.md markdown content (including YAML frontmatter if applicable)"),
            "scope" to prop("string", "Target scope: all (default), aura, claude, agy, opencode, or codex",
                listOf("all", "aura", "claude", "agy", "opencode", "codex"))
        ))
        put(tool("aura_slash_list", "List all custom slash commands configured in Aura AI."))
        put(tool(
            "aura_slash_save",
            "Create or update a `/name` slash command (prompts the user for 1-tap confirmation first).",
            listOf("name", "expansion"),
            "name" to prop("string", "Command name without leading '/' (e.g. 'review')"),
            "description" to prop("string", "Short description shown in the '/' popup"),
            "expansion" to prop("string", "Prompt template text; use \$ARGUMENTS where arguments should be substituted"),
            "plugin_id" to prop("string", "Optional custom plugin ID to attach"),
            "skill" to prop("string", "Optional plugin skill name")
        ))
        put(tool(
            "aura_slash_delete",
            "Delete a custom slash command by name (prompts the user for 1-tap confirmation first).",
            listOf("name"),
            "name" to prop("string", "Slash command name to delete")
        ))
        put(tool("aura_context_list", "List all Global Context instructions stored in Settings → Agents → Global context."))
        put(tool(
            "aura_context_save",
            "Create or update a Global Context instruction entry (prompts the user for 1-tap confirmation first).",
            listOf("title", "text"),
            "title" to prop("string", "Short entry title"),
            "text" to prop("string", "Instruction text to inject into chats"),
            "every_message" to prop("boolean", "Inject with every message instead of only the first turn (default false)"),
            "for_jarvis" to prop("boolean", "Also include in Jarvis voice/command chats (default false)"),
            "id" to prop("string", "Existing entry ID when updating")
        ))
        put(tool(
            "aura_context_delete",
            "Delete a Global Context entry by ID or exact title (prompts the user for 1-tap confirmation first).",
            listOf("id"),
            "id" to prop("string", "Entry ID or exact title to delete")
        ))
    }

    private fun text(msg: String) = JSONObject().put(
        "content",
        JSONArray().put(JSONObject().put("type", "text").put("text", msg))
    )

    private fun json(o: JSONObject) = text(o.toString(2))
    private fun error(msg: String) = text(msg).put("isError", true)

    suspend fun call(context: Context?, name: String, args: JSONObject): JSONObject = when (name) {
        "aura_fetch_doc" -> {
            val res = AuraSkillInstaller.fetchDoc(
                context = context,
                rawUrl = args.optString("url"),
                format = args.optString("format", "txt"),
                useBrowserFallback = args.optBoolean("use_browser_fallback", true)
            )
            if (!res.success) {
                error(res.error)
            } else {
                json(JSONObject().apply {
                    put("url", res.url)
                    put("fetch_url", res.fetchUrl)
                    put("provider", res.provider)
                    put("via_browser_fallback", res.viaBrowserFallback)
                    put("content", res.content)
                })
            }
        }
        "aura_skill_list" -> json(AuraSkillInstaller.listInstalledSkills())
        "aura_skill_install" -> {
            val res = AuraSkillInstaller.installSkill(
                slug = args.optString("slug"),
                markdownContent = args.optString("content"),
                scope = args.optString("scope", "all")
            )
            if (res.success) text(res.message) else error(res.message)
        }
        "aura_slash_list" -> {
            val arr = JSONArray()
            CustomSlashCommands.commands.forEach { cmd ->
                arr.put(JSONObject().apply {
                    put("name", cmd.name)
                    put("description", cmd.description)
                    put("expansion", cmd.expansion)
                    if (cmd.pluginId.isNotBlank()) put("plugin_id", cmd.pluginId)
                    if (cmd.skill.isNotBlank()) put("skill", cmd.skill)
                })
            }
            json(JSONObject().put("commands", arr))
        }
        "aura_slash_save" -> {
            val res = AuraSkillInstaller.saveSlashCommand(
                name = args.optString("name"),
                description = args.optString("description"),
                expansion = args.optString("expansion"),
                pluginId = args.optString("plugin_id"),
                skill = args.optString("skill")
            )
            if (res.success) text(res.message) else error(res.message)
        }
        "aura_slash_delete" -> {
            val res = AuraSkillInstaller.deleteSlashCommand(args.optString("name"))
            if (res.success) text(res.message) else error(res.message)
        }
        "aura_context_list" -> {
            val arr = JSONArray()
            GlobalContext.entries.value.forEach { e ->
                arr.put(JSONObject().apply {
                    put("id", e.id)
                    put("title", e.title)
                    put("text", e.text)
                    put("enabled", e.enabled)
                    put("every_message", e.everyMessage)
                    put("for_jarvis", e.forJarvis)
                })
            }
            json(JSONObject().put("built_in_enabled", GlobalContext.builtInEnabled.value).put("entries", arr))
        }
        "aura_context_save" -> {
            val res = AuraSkillInstaller.upsertGlobalContext(
                title = args.optString("title"),
                text = args.optString("text"),
                everyMessage = args.optBoolean("every_message", false),
                forJarvis = args.optBoolean("for_jarvis", false),
                id = args.optString("id")
            )
            if (res.success) text(res.message) else error(res.message)
        }
        "aura_context_delete" -> {
            val res = AuraSkillInstaller.deleteGlobalContext(args.optString("id"))
            if (res.success) text(res.message) else error(res.message)
        }
        else -> error("Unknown tool: $name")
    }
}
