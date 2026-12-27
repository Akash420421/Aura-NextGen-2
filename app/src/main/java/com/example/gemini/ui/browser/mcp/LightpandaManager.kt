package com.example.gemini.ui.browser.mcp

import android.content.Context
import android.system.Os
import android.util.Log
import com.example.gemini.data.local.LocalEnvironmentManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages the optional external Lightpanda headless browser binary (`lightpanda-aarch64-linux`)
 * and bridges JSON-RPC 2.0 MCP calls over `lightpanda mcp` (stdio by default).
 *
 * Downloaded on-demand into Aura's Linux runtime so zero GPL/AGPL native code ships in the APK.
 */
object LightpandaManager {

    private const val TAG = "LightpandaManager"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/lightpanda-io/browser/releases/latest"
    private const val FALLBACK_DOWNLOAD_URL = "https://github.com/lightpanda-io/browser/releases/latest/download/lightpanda-aarch64-linux"

    const val INSTRUCTIONS =
        "Lightpanda is an ultra-fast headless browser MCP server (`lightpanda_mcp`) with zero-API-key Keenable web search (`search`), " +
        "fast DOM inspection (`goto`, `tree`, `interactiveElements`, `markdown`, `html`, `links`, `evaluate`), interaction (`click`, `fill`, `selectOption`, `press`), " +
        "and PandaScript (`save`, `run`). Use Lightpanda for fast multi-page web research & extraction; use `browser_mcp` when the user needs the visible in-app WebView or logged-in media."

    sealed class InstallState {
        data object NotInstalled : InstallState()
        data class Installing(val status: String, val progressPct: Int = -1) : InstallState()
        data class Installed(val version: String, val path: String) : InstallState()
        data class Error(val message: String) : InstallState()
    }

    private val _installState = MutableStateFlow<InstallState>(InstallState.NotInstalled)
    val installState: StateFlow<InstallState> = _installState.asStateFlow()

    private val processMutex = Mutex()
    private val rpcMutex = Mutex()
    private val reqSeq = AtomicInteger(1)

    @Volatile
    private var mcpProcess: Process? = null
    private var mcpWriter: BufferedWriter? = null
    private var mcpReader: BufferedReader? = null
    private var cachedTools: JSONArray? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun binaryFile(context: Context): File {
        val homeDir = LocalEnvironmentManager.getHomeDir(context)
        return if (!LocalEnvironmentManager.isTermuxPackage(context) && LocalEnvironmentManager.isUbuntuInstalled(context)) {
            File(LocalEnvironmentManager.getUbuntuRootDir(context), "root/.local/bin/lightpanda")
        } else {
            File(homeDir, ".local/bin/lightpanda")
        }
    }

    fun isInstalled(context: Context): Boolean {
        val f = binaryFile(context)
        return f.exists() && f.isFile && f.length() > 1_000_000L
    }

    fun refreshStatus(context: Context): InstallState {
        val f = binaryFile(context)
        val state = if (isInstalled(context)) {
            InstallState.Installed(version = "latest", path = f.absolutePath)
        } else {
            InstallState.NotInstalled
        }
        if (_installState.value !is InstallState.Installing) {
            _installState.value = state
        }
        return state
    }

    /** Downloads `lightpanda-aarch64-linux` on-demand from Lightpanda's official GitHub Releases. */
    suspend fun install(context: Context): Result<String> = withContext(Dispatchers.IO) {
        if (_installState.value is InstallState.Installing) {
            return@withContext Result.failure(IllegalStateException("Lightpanda installation is already in progress"))
        }
        runCatching {
            _installState.value = InstallState.Installing("Checking latest Lightpanda release…", -1)
            val (dlUrl, versionLabel) = resolveDownloadUrl()

            val target = binaryFile(context)
            target.parentFile?.mkdirs()
            val tmpFile = File(target.parentFile, "lightpanda.part")
            tmpFile.delete()

            _installState.value = InstallState.Installing("Downloading Lightpanda ($versionLabel)…", 0)
            val req = Request.Builder()
                .url(dlUrl)
                .header("User-Agent", "AuraAI/1.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("Download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: error("Empty download response")
                val total = body.contentLength()
                var readTotal = 0L
                val buf = ByteArray(64 * 1024)
                body.byteStream().use { input ->
                    tmpFile.outputStream().use { out ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            readTotal += n
                            if (total > 0) {
                                val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 99)
                                _installState.value = InstallState.Installing(
                                    "Downloading Lightpanda (${readTotal / (1024 * 1024)} MB)…",
                                    pct
                                )
                            }
                        }
                    }
                }
            }

            if (tmpFile.length() < 1_000_000L) {
                tmpFile.delete()
                error("Downloaded binary appears incomplete")
            }
            if (target.exists()) target.delete()
            if (!tmpFile.renameTo(target)) {
                tmpFile.copyTo(target, overwrite = true)
                tmpFile.delete()
            }
            target.setExecutable(true, false)
            runCatching { Os.chmod(target.absolutePath, 493) }

            stopProcessLocked()
            cachedTools = null
            _installState.value = InstallState.Installed(versionLabel, target.absolutePath)
            "Lightpanda ($versionLabel) installed at ${target.absolutePath}"
        }.onFailure { err ->
            _installState.value = InstallState.Error(err.message ?: "Installation failed")
        }
    }

    suspend fun uninstall(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            processMutex.withLock { stopProcessLocked() }
            cachedTools = null
            binaryFile(context).delete()
            _installState.value = InstallState.NotInstalled
        }
    }

    private fun resolveDownloadUrl(): Pair<String, String> {
        val archAsset = when (System.getProperty("os.arch")?.lowercase().orEmpty()) {
            "x86_64", "amd64" -> "lightpanda-x86_64-linux"
            else -> "lightpanda-aarch64-linux"
        }
        return runCatching {
            val req = Request.Builder()
                .url(LATEST_RELEASE_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "AuraAI/1.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val json = JSONObject(resp.body?.string().orEmpty())
                val tag = json.optString("tag_name", "latest").ifBlank { "latest" }
                val assets = json.optJSONArray("assets") ?: JSONArray()
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name") == archAsset) {
                        val url = a.optString("browser_download_url")
                        if (url.isNotBlank()) return@use url to tag
                    }
                }
                FALLBACK_DOWNLOAD_URL to tag
            }
        }.getOrElse { FALLBACK_DOWNLOAD_URL to "latest" }
    }

    /** Returns Lightpanda MCP tools from the running process, or fallback schemas so agents discover it cleanly. */
    suspend fun tools(context: Context): JSONArray {
        cachedTools?.let { return it }
        if (isInstalled(context)) {
            val live = runCatching { listToolsLive(context) }.getOrNull()
            if (live != null && live.length() > 0) {
                cachedTools = live
                return live
            }
        }
        return defaultToolSchemas()
    }

    suspend fun call(context: Context, toolName: String, args: JSONObject): JSONObject {
        val normalized = toolName.removePrefix("lightpanda_")
        if (!isInstalled(context)) {
            return mcpTextError(
                "Lightpanda headless browser is not installed yet. Install it in Settings → Capabilities → Lightpanda Headless Browser, or use browser_mcp for the visible in-app browser."
            )
        }
        return withContext(Dispatchers.IO) {
            rpcMutex.withLock {
                runCatching {
                    ensureProcessStarted(context)
                    val id = reqSeq.getAndIncrement()
                    val req = JSONObject().apply {
                        put("jsonrpc", "2.0")
                        put("id", id)
                        put("method", "tools/call")
                        put("params", JSONObject().apply {
                            put("name", normalized)
                            put("arguments", args)
                        })
                    }
                    val resp = sendRpcLocked(req)
                    if (resp.has("error")) {
                        mcpTextError(resp.optJSONObject("error")?.optString("message") ?: "Lightpanda tool error")
                    } else {
                        resp.optJSONObject("result") ?: mcpTextResult(resp.toString())
                    }
                }.getOrElse { err ->
                    Log.w(TAG, "Lightpanda MCP call '$normalized' failed: ${err.message}")
                    processMutex.withLock { stopProcessLocked() }
                    mcpTextError("Lightpanda error (${normalized}): ${err.message ?: "process unavailable"}")
                }
            }
        }
    }

    private suspend fun listToolsLive(context: Context): JSONArray = withContext(Dispatchers.IO) {
        rpcMutex.withLock {
            ensureProcessStarted(context)
            val id = reqSeq.getAndIncrement()
            val req = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", "tools/list")
                put("params", JSONObject())
            }
            val resp = sendRpcLocked(req)
            resp.optJSONObject("result")?.optJSONArray("tools") ?: JSONArray()
        }
    }

    private suspend fun ensureProcessStarted(context: Context) = processMutex.withLock {
        val proc = mcpProcess
        if (proc != null && runCatching { proc.exitValue(); false }.getOrDefault(true)) {
            return@withLock
        }
        stopProcessLocked()

        val cmd = buildMcpCommand(context)
        val pb = ProcessBuilder(cmd)
        configureProcessEnv(context, pb.environment())
        val started = pb.start()
        mcpProcess = started
        mcpWriter = BufferedWriter(OutputStreamWriter(started.outputStream, Charsets.UTF_8))
        mcpReader = BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8))

        // MCP initialize handshake
        val initId = reqSeq.getAndIncrement()
        val initReq = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", initId)
            put("method", "initialize")
            put("params", JSONObject().apply {
                put("protocolVersion", "2024-11-05")
                put("capabilities", JSONObject())
                put("clientInfo", JSONObject().apply {
                    put("name", "aura-ai")
                    put("version", "1.0.0")
                })
            })
        }
        sendRpcLocked(initReq)
        val notif = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("method", "notifications/initialized")
        }
        mcpWriter?.apply {
            write(notif.toString())
            newLine()
            flush()
        }
    }

    private fun buildMcpCommand(context: Context): List<String> {
        val bin = binaryFile(context)
        if (!LocalEnvironmentManager.isTermuxPackage(context) && LocalEnvironmentManager.isUbuntuInstalled(context)) {
            val prootBin = LocalEnvironmentManager.getProotBinaryPath(context)
            val ubuntuDir = LocalEnvironmentManager.getUbuntuRootDir(context)
            val prootTmpDir = File(context.filesDir, "tmp").apply { mkdirs() }
            val shmDir = File(context.filesDir, "shm").apply { mkdirs() }
            val sysdata = LocalEnvironmentManager.setupFakeSysdata(context)
            val args = mutableListOf(
                prootBin, "--kill-on-exit", "--link2symlink", "--sysvipc",
                "--kernel-release=\\Linux\\localhost\\6.1.0\\2026.08\\aarch64\\localdomain\\-1\\",
                "-L", "--change-id=0:0",
                "--rootfs=${ubuntuDir.absolutePath}",
                "--cwd=/root",
                "--bind=/dev", "--bind=/proc", "--bind=/sys",
                "--bind=/dev/urandom:/dev/random",
                "--bind=${shmDir.absolutePath}:/dev/shm",
                "--bind=${prootTmpDir.absolutePath}:/tmp"
            )
            for ((fake, guest) in sysdata) {
                args.add("--bind=${fake.absolutePath}:$guest")
            }
            // `lightpanda mcp` defaults to stdio; there is no --transport flag (passing one is a fatal
            // "unknown argument" error and the process closes stdout before answering anything).
            args.addAll(listOf("-w", "/root", "/root/.local/bin/lightpanda", "mcp"))
            // No system trust store is reachable from the guest / on Android, so point at the Ubuntu
            // rootfs CA bundle or every HTTPS page fails with PeerFailedVerification.
            if (File(ubuntuDir, "etc/ssl/certs/ca-certificates.crt").exists()) {
                args.addAll(listOf("--ca-cert", "/etc/ssl/certs/ca-certificates.crt"))
            }
            return args
        }
        // Native Termux: run through bundled glibc dynamic linker if available
        val prefix = LocalEnvironmentManager.getPrefixDir(context)
        val ldLinux = File(prefix, "glibc/lib/ld-linux-aarch64.so.1")
        val glibcLib = File(prefix, "glibc/lib")
        // Same two fixes as the proot branch: stdio is the default (no --transport), and Android has no
        // /etc/ssl/certs for the binary to load, so hand it the Termux CA bundle explicitly.
        val caCert = File(prefix, "etc/ssl/certs/ca-certificates.crt")
        val mcpArgs = mutableListOf(bin.absolutePath, "mcp")
        if (caCert.exists()) mcpArgs.addAll(listOf("--ca-cert", caCert.absolutePath))
        return if (ldLinux.exists()) {
            listOf(ldLinux.absolutePath, "--library-path", glibcLib.absolutePath) + mcpArgs
        } else {
            mcpArgs
        }
    }

    private fun configureProcessEnv(context: Context, env: MutableMap<String, String>) {
        if (!LocalEnvironmentManager.isTermuxPackage(context) && LocalEnvironmentManager.isUbuntuInstalled(context)) {
            env["HOME"] = "/root"
            env["USER"] = "root"
            env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/root/.local/bin"
            env["TMPDIR"] = "/tmp"
            env["PROOT_LOADER"] = LocalEnvironmentManager.getProotLoaderPath(context)
            env["PROOT_TMP_DIR"] = File(context.filesDir, "tmp").apply { mkdirs() }.absolutePath
            env["LD_LIBRARY_PATH"] = "${context.filesDir.absolutePath}/lib:${context.filesDir.absolutePath}/bin"
        } else {
            LocalEnvironmentManager.ensureGlibcEnvironment(context)
            env["HOME"] = LocalEnvironmentManager.getHomeDir(context).absolutePath
            env["TMPDIR"] = LocalEnvironmentManager.getTmpDir(context).absolutePath
            env.remove("LD_PRELOAD")
        }
    }

    private fun sendRpcLocked(req: JSONObject): JSONObject {
        val w = mcpWriter ?: error("Lightpanda MCP writer closed")
        val r = mcpReader ?: error("Lightpanda MCP reader closed")
        w.write(req.toString())
        w.newLine()
        w.flush()
        val expectedId = req.opt("id")
        while (true) {
            val line = r.readLine() ?: error("Lightpanda MCP process closed stdout")
            val trimmed = line.trim()
            if (!trimmed.startsWith("{")) continue
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
            if (expectedId == null || obj.opt("id") == expectedId) {
                return obj
            }
        }
    }

    private fun stopProcessLocked() {
        runCatching { mcpWriter?.close() }
        runCatching { mcpReader?.close() }
        runCatching { mcpProcess?.destroyForcibly() }
        mcpWriter = null
        mcpReader = null
        mcpProcess = null
    }

    private fun defaultToolSchemas(): JSONArray = JSONArray().apply {
        fun schema(name: String, desc: String, vararg props: Pair<String, String>, required: List<String> = emptyList()) = JSONObject().apply {
            put("name", name)
            put("description", desc)
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    props.forEach { (k, d) ->
                        put(k, JSONObject().apply {
                            put("type", "string")
                            put("description", d)
                        })
                    }
                })
                if (required.isNotEmpty()) put("required", JSONArray(required))
            })
        }
        put(schema("search", "Fast web search without API key via Lightpanda + Keenable.", "query" to "Search query", required = listOf("query")))
        put(schema("goto", "Navigate Lightpanda headless session to URL.", "url" to "Target URL", required = listOf("url")))
        put(schema("markdown", "Get clean Markdown/text content of current headless page (or of `url` in one call).", "url" to "URL to open and read", "selector" to "CSS selector to scope to"))
        put(schema("tree", "Semantic tree of the current page (roles, names, backendNodeIds)."))
        put(schema("interactiveElements", "List interactive DOM elements and refs on current headless page."))
        put(schema("links", "Extract all links on current headless page."))
        put(schema("click", "Click an element matching selector/ref on current headless page.", "selector" to "CSS selector or ref", required = listOf("selector")))
        put(schema("fill", "Type value into an input element on current headless page.", "selector" to "CSS selector", "value" to "Text value", required = listOf("value")))
        put(schema("evaluate", "Evaluate JavaScript expression inside Lightpanda headless page.", "expression" to "JavaScript expression", required = listOf("expression")))
        put(schema("run", "Run a saved PandaScript automation script.", "name" to "Script name", required = listOf("name")))
    }

    private fun mcpTextResult(text: String) = JSONObject().apply {
        put("content", JSONArray().apply {
            put(JSONObject().apply {
                put("type", "text")
                put("text", text)
            })
        })
    }

    private fun mcpTextError(message: String) = JSONObject().apply {
        put("isError", true)
        put("content", JSONArray().apply {
            put(JSONObject().apply {
                put("type", "text")
                put("text", message)
            })
        })
    }
}
