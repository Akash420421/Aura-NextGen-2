package com.example.gemini.data.skills

import android.content.Context
import com.example.gemini.data.context.GlobalContext
import com.example.gemini.data.daemon.IdeApiClient
import com.example.gemini.data.remote.CustomSlashCommand
import com.example.gemini.data.remote.CustomSlashCommands
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.browser.mcp.BrowserMcp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Shared skill, slash-command, global-context, and document-fetch orchestrator used by all
 * agents via `aura_control_mcp` (`/aura_control`) and `jarvis_mcp`.
 *
 * Every state-mutating action (saving skills, slash commands, or global context) requires explicit
 * 1-tap user confirmation via [pendingConfirmation] before persisting to disk/preferences.
 */
object AuraSkillInstaller {

    data class PendingConfirmation(
        val id: String,
        val kind: String,
        val title: String,
        val summary: String,
        val targetPaths: List<String>,
        val preview: String
    )

    data class NormalizedDocUrl(
        val originalUrl: String,
        val fetchUrl: String,
        val provider: String,
        val documentId: String? = null
    )

    data class HttpFetchResponse(
        val statusCode: Int,
        val finalUrl: String,
        val contentType: String,
        val body: String
    )

    data class DocFetchResult(
        val success: Boolean,
        val url: String,
        val fetchUrl: String,
        val provider: String,
        val requiresLogin: Boolean = false,
        val viaBrowserFallback: Boolean = false,
        val content: String = "",
        val error: String = ""
    )

    data class ActionResult(
        val success: Boolean,
        val cancelled: Boolean = false,
        val message: String,
        val writtenPaths: List<String> = emptyList(),
        val failedPaths: List<String> = emptyList()
    )

    private val SLUG_REGEX = Regex("[a-z0-9][a-z0-9_-]{0,47}")
    private val GDOC_ID_REGEX = Regex("""docs\.google\.com/document(?:/u/\d+)?/d/([a-zA-Z0-9_-]+)""")
    private val GSHEET_ID_REGEX = Regex("""docs\.google\.com/spreadsheets(?:/u/\d+)?/d/([a-zA-Z0-9_-]+)""")
    private val GSLIDE_ID_REGEX = Regex("""docs\.google\.com/presentation(?:/u/\d+)?/d/([a-zA-Z0-9_-]+)""")
    private val GDRIVE_FILE_REGEX = Regex("""drive\.google\.com/file/d/([a-zA-Z0-9_-]+)""")
    private val GITHUB_BLOB_REGEX = Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/([^/]+)/(.+)$""")

    private const val CONFIRM_TIMEOUT_MS = 90_000L
    private const val MAX_DOC_CHARS = 120_000

    private val confirmMutex = Mutex()
    private val _pendingConfirmation = MutableStateFlow<PendingConfirmation?>(null)
    val pendingConfirmation: StateFlow<PendingConfirmation?> = _pendingConfirmation.asStateFlow()
    @Volatile
    private var activeDeferred: CompletableDeferred<Boolean>? = null

    /** Optional hook for JVM unit tests; null in production UI mode. */
    @Volatile
    var testConfirmationHandler: ((PendingConfirmation) -> Boolean)? = null

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** Validates and canonicalizes a skill slug (`[a-z0-9][a-z0-9_-]{0,47}`). */
    fun validateSlug(raw: String): String {
        val cleaned = raw.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[\\s/]+"), "-")
            .replace(Regex("-{2,}"), "-")
            .trim('-', '_')
        require(SLUG_REGEX.matches(cleaned)) {
            "Invalid skill slug '$raw'. Use 1-48 lowercase letters, digits, hyphens, or underscores."
        }
        return cleaned
    }

    /**
     * Rewrites Google Docs / Sheets / Slides / Drive / GitHub blob URLs into raw export endpoints
     * while rejecting unsafe URL schemes (`file://`, `content://`, `javascript:`).
     */
    fun normalizeDocFetchUrl(rawUrl: String, format: String = "txt"): NormalizedDocUrl {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "Document URL cannot be empty." }
        val uri = URI(trimmed)
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        require(scheme == "http" || scheme == "https") {
            "Unsupported URL scheme '$scheme'. Only http:// and https:// URLs are allowed."
        }
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        require(host.isNotBlank() && host != "localhost" && host != "127.0.0.1" && host != "::1") {
            "Host is invalid or local loopback is blocked."
        }

        val cleanFmt = if (format.equals("md", ignoreCase = true) || format.equals("markdown", ignoreCase = true)) {
            "md"
        } else {
            "txt"
        }

        GDOC_ID_REGEX.find(trimmed)?.let { m ->
            val id = m.groupValues[1]
            return NormalizedDocUrl(
                originalUrl = trimmed,
                fetchUrl = "https://docs.google.com/document/d/$id/export?format=$cleanFmt",
                provider = "google_docs",
                documentId = id
            )
        }
        GSHEET_ID_REGEX.find(trimmed)?.let { m ->
            val id = m.groupValues[1]
            return NormalizedDocUrl(
                originalUrl = trimmed,
                fetchUrl = "https://docs.google.com/spreadsheets/d/$id/export?format=csv",
                provider = "google_sheets",
                documentId = id
            )
        }
        GSLIDE_ID_REGEX.find(trimmed)?.let { m ->
            val id = m.groupValues[1]
            return NormalizedDocUrl(
                originalUrl = trimmed,
                fetchUrl = "https://docs.google.com/presentation/d/$id/export/txt",
                provider = "google_slides",
                documentId = id
            )
        }
        GDRIVE_FILE_REGEX.find(trimmed)?.let { m ->
            val id = m.groupValues[1]
            return NormalizedDocUrl(
                originalUrl = trimmed,
                fetchUrl = "https://drive.google.com/uc?export=download&id=$id",
                provider = "google_drive",
                documentId = id
            )
        }
        GITHUB_BLOB_REGEX.find(trimmed)?.let { m ->
            val (owner, repo, branch, filePath) = m.destructured
            return NormalizedDocUrl(
                originalUrl = trimmed,
                fetchUrl = "https://raw.githubusercontent.com/$owner/$repo/$branch/$filePath",
                provider = "github_raw"
            )
        }
        return NormalizedDocUrl(originalUrl = trimmed, fetchUrl = trimmed, provider = "http")
    }

    /** Detects Google / generic HTTP sign-in or permission-denied walls in a fetched response. */
    fun detectLoginWall(statusCode: Int, finalUrl: String, body: String): Boolean {
        if (statusCode == 401 || statusCode == 403) return true
        val urlLower = finalUrl.lowercase(Locale.ROOT)
        if (urlLower.contains("accounts.google.com") || urlLower.contains("/servicelogin")) return true
        val sample = body.take(8_192).lowercase(Locale.ROOT)
        val looksHtml = sample.contains("<html") || sample.contains("<!doctype html")
        if (!looksHtml) return false
        return sample.contains("accounts.google.com/v3/signin") ||
            sample.contains("accounts.google.com/servicelogin") ||
            sample.contains("<title>sign in") ||
            sample.contains("you need access") ||
            sample.contains("request access")
    }

    /**
     * Resolves every SKILL directory to keep in sync: `~/.auraai/skills/<slug>` is always
     * canonical, plus agent-specific skill folders for `"all"` or a targeted agent.
     */
    fun skillDirsForScope(scope: String, slug: String): List<String> {
        val valid = validateSlug(slug)
        val normalized = scope.trim().lowercase(Locale.ROOT).ifBlank { "all" }
        val dirs = linkedSetOf("~/.auraai/skills/$valid")
        when (normalized) {
            "all", "agents" -> {
                dirs += "~/.claude/skills/$valid"
                dirs += "~/.gemini/antigravity/skills/$valid"
                dirs += "~/.config/opencode/skills/$valid"
                dirs += "~/.codex/skills/$valid"
            }
            "aura" -> Unit
            "claude" -> dirs += "~/.claude/skills/$valid"
            "agy", "antigravity" -> dirs += "~/.gemini/antigravity/skills/$valid"
            "opencode" -> dirs += "~/.config/opencode/skills/$valid"
            "codex" -> dirs += "~/.codex/skills/$valid"
            else -> throw IllegalArgumentException("Unknown skill scope '$scope'. Use all, aura, claude, agy, opencode, or codex.")
        }
        return dirs.toList()
    }

    /** Called by UI when user taps Approve / Cancel in the 1-tap confirmation dialog. */
    fun resolveConfirmation(id: String, approved: Boolean) {
        val pending = _pendingConfirmation.value
        if (pending != null && pending.id == id) {
            activeDeferred?.complete(approved)
        }
    }

    suspend fun requestUserConfirmation(
        kind: String,
        title: String,
        summary: String,
        targetPaths: List<String>,
        preview: String
    ): Boolean {
        val req = PendingConfirmation(
            id = UUID.randomUUID().toString(),
            kind = kind,
            title = title,
            summary = summary,
            targetPaths = targetPaths,
            preview = preview.take(450)
        )
        testConfirmationHandler?.let { handler -> return handler(req) }

        return confirmMutex.withLock {
            val deferred = CompletableDeferred<Boolean>()
            activeDeferred = deferred
            _pendingConfirmation.value = req
            try {
                withTimeoutOrNull(CONFIRM_TIMEOUT_MS) { deferred.await() } ?: false
            } finally {
                if (activeDeferred === deferred) activeDeferred = null
                if (_pendingConfirmation.value?.id == req.id) _pendingConfirmation.value = null
            }
        }
    }

    suspend fun fetchDoc(
        context: Context?,
        rawUrl: String,
        format: String = "txt",
        useBrowserFallback: Boolean = true,
        httpFetch: (suspend (String) -> HttpFetchResponse)? = null
    ): DocFetchResult = withContext(Dispatchers.IO) {
        val normalized = runCatching { normalizeDocFetchUrl(rawUrl, format) }.getOrElse { err ->
            return@withContext DocFetchResult(
                success = false,
                url = rawUrl,
                fetchUrl = rawUrl,
                provider = "invalid",
                error = err.message ?: "Invalid URL"
            )
        }

        val fetcher: suspend (String) -> HttpFetchResponse = httpFetch ?: { targetUrl -> defaultHttpGet(targetUrl) }
        val response = runCatching { fetcher(normalized.fetchUrl) }.getOrElse { err ->
            return@withContext DocFetchResult(
                success = false,
                url = normalized.originalUrl,
                fetchUrl = normalized.fetchUrl,
                provider = normalized.provider,
                error = "Fetch error: ${err.message ?: err.javaClass.simpleName}"
            )
        }

        val needsLogin = detectLoginWall(response.statusCode, response.finalUrl, response.body)
        if (!needsLogin && response.statusCode in 200..299 && response.body.isNotBlank()) {
            val cleaned = cleanDocBody(response.contentType, response.body)
            return@withContext DocFetchResult(
                success = true,
                url = normalized.originalUrl,
                fetchUrl = normalized.fetchUrl,
                provider = normalized.provider,
                content = cleaned.take(MAX_DOC_CHARS)
            )
        }

        if (needsLogin && useBrowserFallback && context != null) {
            val browserText = tryBrowserDocFallback(context, normalized.originalUrl)
            if (!browserText.isNullOrBlank()) {
                return@withContext DocFetchResult(
                    success = true,
                    url = normalized.originalUrl,
                    fetchUrl = normalized.fetchUrl,
                    provider = normalized.provider,
                    viaBrowserFallback = true,
                    content = browserText.take(MAX_DOC_CHARS)
                )
            }
            return@withContext DocFetchResult(
                success = false,
                url = normalized.originalUrl,
                fetchUrl = normalized.fetchUrl,
                provider = normalized.provider,
                requiresLogin = true,
                error = "This document requires sign-in or link sharing ('Anyone with the link can view'). Sign into Google Docs inside Aura AI's Browser and ask again."
            )
        }

        return@withContext DocFetchResult(
            success = false,
            url = normalized.originalUrl,
            fetchUrl = normalized.fetchUrl,
            provider = normalized.provider,
            requiresLogin = needsLogin,
            error = if (needsLogin) {
                "Authentication or public link sharing is required to access this document."
            } else {
                "HTTP ${response.statusCode} reading ${normalized.fetchUrl}"
            }
        )
    }

    suspend fun installSkill(
        slug: String,
        markdownContent: String,
        scope: String = "all",
        writer: (suspend (String, String) -> Boolean)? = null
    ): ActionResult {
        val validSlug = runCatching { validateSlug(slug) }.getOrElse {
            return ActionResult(false, message = it.message ?: "Invalid skill slug")
        }
        val body = markdownContent.trim()
        if (body.isBlank()) return ActionResult(false, message = "Skill content cannot be empty.")

        val targetDirs = runCatching { skillDirsForScope(scope, validSlug) }.getOrElse {
            return ActionResult(false, message = it.message ?: "Invalid scope")
        }
        val targetFiles = targetDirs.map { "$it/SKILL.md" }
        val confirmed = requestUserConfirmation(
            kind = "skill_install",
            title = "Install Skill '$validSlug'",
            summary = "Save SKILL.md to ~/.auraai/skills/$validSlug and ${targetFiles.size - 1} synced agent skill folder(s).",
            targetPaths = targetFiles,
            preview = body
        )
        if (!confirmed) {
            return ActionResult(false, cancelled = true, message = "User declined installing skill '$validSlug'.")
        }

        val saveFn: suspend (String, String) -> Boolean = writer ?: { path, content -> writeSkillFile(path, content) }
        val written = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (filePath in targetFiles) {
            val ok = runCatching { saveFn(filePath, "$body\n") }.getOrDefault(false)
            if (ok) written += filePath else failed += filePath
        }
        return if (written.isNotEmpty()) {
            ActionResult(
                success = true,
                message = "Installed skill '$validSlug' to ${written.size} location(s): ${written.joinToString(", ")}" +
                    if (failed.isNotEmpty()) " (failed: ${failed.joinToString(", ")})" else "",
                writtenPaths = written,
                failedPaths = failed
            )
        } else {
            ActionResult(
                success = false,
                message = "Could not write SKILL.md to any destination (${failed.joinToString(", ")}). Start the IDE bridge or check filesystem permissions.",
                failedPaths = failed
            )
        }
    }

    suspend fun saveSlashCommand(
        name: String,
        description: String,
        expansion: String,
        pluginId: String = "",
        skill: String = ""
    ): ActionResult {
        val cleanName = name.trim().removePrefix("/")
        val cleanDesc = description.trim()
        val cleanExp = expansion.trim()
        val cleanPlugin = pluginId.trim()
        val cleanSkill = skill.trim()

        if (!CustomSlashCommands.NAME.matches(cleanName)) {
            return ActionResult(false, message = "Invalid command name '/$cleanName'. Use 1-48 letters, numbers, hyphens, or underscores.")
        }
        if (cleanName.equals("plu", ignoreCase = true)) {
            return ActionResult(false, message = "/plu is reserved for custom Aura plugins.")
        }
        if (cleanExp.isBlank() && cleanPlugin.isBlank()) {
            return ActionResult(false, message = "Provide either command expansion text or plugin_id.")
        }

        val existing = CustomSlashCommands.find(cleanName)
        val verb = if (existing != null) "Update" else "Create"
        val confirmed = requestUserConfirmation(
            kind = "slash_save",
            title = "$verb Slash Command '/$cleanName'",
            summary = cleanDesc.ifBlank { "Custom slash command available across every chat via '/$cleanName'." },
            targetPaths = listOf("Settings → Slash Commands → /$cleanName"),
            preview = cleanExp.ifBlank { "Plugin: $cleanPlugin ${cleanSkill.takeIf { it.isNotBlank() }?.let { "($it)" }.orEmpty()}" }
        )
        if (!confirmed) {
            return ActionResult(false, cancelled = true, message = "User declined saving '/$cleanName'.")
        }

        val cmd = CustomSlashCommand(
            name = cleanName,
            description = cleanDesc,
            expansion = cleanExp,
            pluginId = cleanPlugin,
            skill = cleanSkill
        )
        return runCatching {
            withContext(Dispatchers.Main) {
                CustomSlashCommands.save(cmd, previousName = existing?.name)
            }
            ActionResult(true, message = "${verb}d slash command '/$cleanName'.")
        }.getOrElse { err ->
            ActionResult(false, message = err.message ?: "Failed saving '/$cleanName'")
        }
    }

    suspend fun deleteSlashCommand(name: String): ActionResult {
        val cleanName = name.trim().removePrefix("/")
        val existing = CustomSlashCommands.find(cleanName)
            ?: return ActionResult(false, message = "Slash command '/$cleanName' not found.")
        val confirmed = requestUserConfirmation(
            kind = "slash_delete",
            title = "Delete Slash Command '/${existing.name}'",
            summary = "Permanently remove '/${existing.name}' from Aura AI Slash Commands.",
            targetPaths = listOf("Settings → Slash Commands → /${existing.name}"),
            preview = existing.expansion.take(300)
        )
        if (!confirmed) {
            return ActionResult(false, cancelled = true, message = "User declined deleting '/${existing.name}'.")
        }
        withContext(Dispatchers.Main) {
            CustomSlashCommands.delete(existing.name)
        }
        return ActionResult(true, message = "Deleted slash command '/${existing.name}'.")
    }

    suspend fun upsertGlobalContext(
        title: String,
        text: String,
        everyMessage: Boolean = false,
        forJarvis: Boolean = false,
        id: String = ""
    ): ActionResult {
        val cleanTitle = title.trim()
        val cleanText = text.trim()
        if (cleanTitle.isBlank()) return ActionResult(false, message = "Global context title cannot be empty.")
        if (cleanText.isBlank()) return ActionResult(false, message = "Global context text cannot be empty.")

        val existing = id.trim().takeIf { it.isNotEmpty() }?.let { targetId ->
            GlobalContext.entries.value.firstOrNull { it.id == targetId }
        }
        val verb = if (existing != null) "Update" else "Add"
        val scopeSummary = buildString {
            append(if (everyMessage) "Every message" else "First message of new chats")
            if (forJarvis) append(" · Also sent to Jarvis")
        }
        val confirmed = requestUserConfirmation(
            kind = "context_save",
            title = "$verb Global Context '$cleanTitle'",
            summary = scopeSummary,
            targetPaths = listOf("Settings → Agents → Global context → $cleanTitle"),
            preview = cleanText
        )
        if (!confirmed) {
            return ActionResult(false, cancelled = true, message = "User declined updating Global Context '$cleanTitle'.")
        }

        val entry = GlobalContext.Entry(
            id = existing?.id ?: id.trim().ifBlank { UUID.randomUUID().toString() },
            title = cleanTitle,
            text = cleanText,
            enabled = true,
            everyMessage = everyMessage,
            forJarvis = forJarvis
        )
        withContext(Dispatchers.Main) {
            GlobalContext.upsert(entry)
        }
        return ActionResult(true, message = "${if (existing != null) "Updated" else "Added"} global context '${entry.title}' (id=${entry.id}).")
    }

    suspend fun deleteGlobalContext(id: String): ActionResult {
        val targetId = id.trim()
        val existing = GlobalContext.entries.value.firstOrNull { it.id == targetId || it.title.equals(targetId, ignoreCase = true) }
            ?: return ActionResult(false, message = "Global context entry '$id' not found.")
        val confirmed = requestUserConfirmation(
            kind = "context_delete",
            title = "Delete Global Context '${existing.title}'",
            summary = "Remove '${existing.title}' from Global Context.",
            targetPaths = listOf("Settings → Agents → Global context → ${existing.title}"),
            preview = existing.text.take(300)
        )
        if (!confirmed) {
            return ActionResult(false, cancelled = true, message = "User declined deleting '${existing.title}'.")
        }
        withContext(Dispatchers.Main) {
            GlobalContext.delete(existing.id)
        }
        return ActionResult(true, message = "Deleted global context '${existing.title}'.")
    }

    fun listInstalledSkills(): JSONObject {
        val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: ""
        val rootDirs = linkedMapOf(
            "aura" to "~/.auraai/skills",
            "claude" to "~/.claude/skills",
            "agy" to "~/.gemini/antigravity/skills",
            "opencode" to "~/.config/opencode/skills",
            "codex" to "~/.codex/skills"
        )
        val rootsJson = JSONObject()
        for ((agentKey, tildeDir) in rootDirs) {
            val resolved = resolveTildePath(tildeDir, home)
            val entries = if (resolved != null && resolved.isDirectory) {
                resolved.listFiles()
                    ?.filter { it.isDirectory && File(it, "SKILL.md").exists() }
                    ?.sortedBy { it.name }
                    ?.map { it.name }
                    .orEmpty()
            } else {
                emptyList()
            }
            rootsJson.put(agentKey, JSONArray(entries))
        }
        return JSONObject().put("skills_by_root", rootsJson)
    }

    private fun defaultHttpGet(targetUrl: String): HttpFetchResponse {
        val req = Request.Builder()
            .url(targetUrl)
            .header("User-Agent", "AuraAI/1.0")
            .get()
            .build()
        return httpClient.newCall(req).execute().use { resp ->
            HttpFetchResponse(
                statusCode = resp.code,
                finalUrl = resp.request.url.toString(),
                contentType = resp.header("Content-Type").orEmpty(),
                body = resp.body?.string().orEmpty()
            )
        }
    }

    private suspend fun tryBrowserDocFallback(context: Context, url: String): String? = runCatching {
        val openRes = BrowserMcp.call(context, "browser_open_url", JSONObject().put("url", url))
        if (openRes.optBoolean("isError", false)) return@runCatching null
        delay(2_200L)
        val textRes = BrowserMcp.call(context, "browser_get_page_text", JSONObject())
        if (textRes.optBoolean("isError", false)) return@runCatching null
        val extracted = textRes.optJSONArray("content")
            ?.optJSONObject(0)
            ?.optString("text")
            .orEmpty()
            .trim()
        if (extracted.isBlank()) return@runCatching null
        val lower = extracted.lowercase(Locale.ROOT)
        if (lower.contains("sign in - google accounts") ||
            (lower.contains("google docs") && lower.contains("sign in") && extracted.length < 600)
        ) {
            return@runCatching null
        }
        extracted
    }.getOrNull()

    private fun cleanDocBody(contentType: String, body: String): String {
        val lowerType = contentType.lowercase(Locale.ROOT)
        if (!lowerType.contains("html") && !body.trimStart().startsWith("<html", ignoreCase = true) && !body.trimStart().startsWith("<!doctype html", ignoreCase = true)) {
            return body.trim()
        }
        return body
            .replace(Regex("(?is)<(script|style|noscript)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("(?s)<[^>]+>"), " ")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    private suspend fun writeSkillFile(tildePath: String, content: String): Boolean {
        val dir = tildePath.substringBeforeLast('/')
        var walked = ""
        for (part in dir.split('/')) {
            walked = if (walked.isEmpty()) part else "$walked/$part"
            if (part == "~" || part.isEmpty()) continue
            runCatching { IdeApiClient.createDirectory(walked) }
        }
        if (runCatching { IdeApiClient.saveFile(tildePath, content, force = true) }.getOrDefault(false)) {
            return true
        }
        // Local fallback when IDE bridge is not running (e.g. standalone Termux home)
        val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return false
        val localFile = resolveTildePath(tildePath, home) ?: return false
        return runCatching {
            localFile.parentFile?.mkdirs()
            localFile.writeText(content)
            localFile.exists()
        }.getOrDefault(false)
    }

    private fun resolveTildePath(tildePath: String, home: String): File? {
        if (home.isBlank()) return null
        val rel = tildePath.removePrefix("~/").removePrefix("~")
        return if (tildePath == "~") File(home) else File(home, rel)
    }
}
