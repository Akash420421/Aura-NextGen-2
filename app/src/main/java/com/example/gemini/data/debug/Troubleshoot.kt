package com.example.gemini.data.debug

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import com.example.gemini.BuildConfig
import com.example.gemini.data.agent.AgentPreferences
import com.example.gemini.data.local.LocalEnvironmentManager
import com.example.gemini.data.local.LocalServerManager
import com.example.gemini.data.local.LocalServerStatus
import com.example.gemini.data.preferences.AuthPreferences
import com.example.gemini.data.remote.AgyBridgeService
import com.example.gemini.data.remote.SystemStatus
import com.example.gemini.data.remote.core.AgyCsrfManager
import com.example.gemini.data.remote.core.LocalDirectProxySelector
import com.example.gemini.domain.model.AgentKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Settings -> Troubleshoot: checks the bridge, the AGY hub, the enabled agents, the network and the logs,
 * explains what is wrong in plain English, and builds a shareable report with secrets scrubbed.
 */
object Troubleshoot {
    enum class Level { OK, INFO, WARN, BAD }
    enum class Action { RESTART_SERVER, STOP_AGY_PROCESSES, OPEN_SERVERS, OPEN_AGY_CLI, OPEN_AGENTS }
    enum class Kind { SETUP, NETWORK, BRIDGE, AGY, CLAUDE, OPENCODE, CODEX, DSH, INTERNET, PROCESSES }

    data class Finding(
        val level: Level,
        val title: String,
        val detail: String = "",
        val fix: String = "",
        val action: Action? = null,
        val pids: List<Int> = emptyList()
    )

    data class Row(val label: String, val value: String, val level: Level? = null)
    data class Lines(val title: String, val lines: List<String>)

    data class Section(val kind: Kind, val title: String, val rows: List<Row>, val lines: List<Lines> = emptyList()) {
        val level: Level? get() = rows.mapNotNull { it.level }.maxByOrNull { it.ordinal }
    }

    data class Log(val id: String, val title: String, val lines: List<String>)

    data class Result(
        val startedMs: Long,
        val tookMs: Long,
        val findings: List<Finding>,
        val sections: List<Section>,
        val logs: List<Log>,
        val bridgeJson: String?
    )

    private const val LOG_LINES = 400
    private val ansi = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]|\u001B\][^\u0007]*\u0007""")
    private val tokenArg = Regex("""(--token|-t)(\s+|=)\S+""")
    private val urlSecret = Regex("""([#?&](?:t|token|key|auth|access_token|code)=)[^&\s#"']+""")

    /** Hides this app's token, its framed header name, the hub's CSRF value and the proxy key in any text. */
    fun mask(text: String): String {
        var out = ansi.replace(text, "")
        out = tokenArg.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}<token>" }
        out = urlSecret.replace(out) { "${it.groupValues[1]}<hidden>" }
        val token = AuthPreferences.currentSecurityToken
        if (token.length >= 6) {
            out = out.replace(AuthPreferences.buildFramedHeader(token), "<framed-header>", ignoreCase = true)
            out = out.replace(token, "<token>")
        }
        AgyCsrfManager.instance.token.takeIf { it.length >= 6 }?.let { out = out.replace(it, "<csrf>") }
        AuthPreferences.currentEdgeHeaderValue.takeIf { it.length >= 6 }?.let { out = out.replace(it, "<proxy-key>") }
        return out
    }

    private fun maskLines(lines: List<String>, keep: Int = LOG_LINES): List<String> =
        lines.takeLast(keep).map { mask(it).take(2000) }

    /** The Server Runner terminal's text, last [maxLines] lines. Main thread. */
    fun serverRunnerLog(maxLines: Int = LOG_LINES): List<String> {
        val text = runCatching {
            LocalServerManager.serverSession.value?.terminalSession?.emulator?.screen?.transcriptText
        }.getOrNull() ?: return emptyList()
        return maskLines(text.trimEnd().lines(), maxLines)
    }

    private class Facts {
        var localPhone = false
        var remote = false
        var bridgeUrl = ""
        var hubUrl = ""
        var bridgeLoopback = true
        var envInstalled = true
        var bridgeBinary: File? = null
        var bridgeBinaryExists = true
        var bridgeProcs = listOf<ProcInfo>()
        var localProcs = listOf<ProcInfo>()
        var serverState = ""
        var tcpOk: Boolean? = null
        var tcpError = ""
        var healthDirect: Probe? = null
        var healthProxy: Probe? = null
        var systemProxy: Proxy? = null
        var statusCode = 0
        var statusJson: JSONObject? = null
        var wsError: String? = null
        var appConnected = true
        var report: JSONObject? = null
        var reportUnsupported = false
        var agentsOn = setOf<AgentKind>()
        val agents = mutableMapOf<AgentKind, JSONObject?>()
        var dataSaver = false
        var batteryRestricted = false
    }

    class Probe(val ok: Boolean, val code: Int, val ms: Long, val error: String)
    class ProcInfo(val pid: Int, val ppid: Int, val args: String, val argv: List<String>)

    suspend fun run(context: Context, onStep: (String) -> Unit): Result = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val started = System.currentTimeMillis()
        val f = Facts()
        val sections = mutableListOf<Section>()
        val logs = mutableListOf<Log>()

        waitForServerStart { onStep("Waiting for the server to start…") }

        onStep("Checking this phone & app…")
        sections += setupSection(app, f)

        onStep("Checking network…")
        sections += networkSection(app, f)

        if (AgentKind.AGY in runCatching { AgentPreferences.enabledSync(app) }.getOrDefault(emptySet()) &&
            AgyBridgeService.instance.systemConnectionState.value.isBridgeOnline
        ) {
            waitForHubStart { onStep("Waiting for Expert hub to start…") }
        }

        onStep("Checking IDE bridge…")
        sections += bridgeSection(app, f)

        if (f.healthDirect?.ok == true || f.tcpOk == true) {
            onStep("Collecting bridge report…")
            f.report = fetchReport(f)
        }
        f.report?.let { rep ->
            val i = sections.indexOfFirst { it.kind == Kind.BRIDGE }
            if (i >= 0) {
                val (rows, lines) = bridgeReportDetails(rep)
                sections[i] = sections[i].copy(rows = sections[i].rows + rows, lines = sections[i].lines + lines)
            }
            if (AgentKind.AGY in f.agentsOn) sections += agySection(rep)
            sections += internetSection(rep)
        }

        onStep("Checking enabled agents…")
        sections += agentSections(f)

        onStep("Collecting logs…")
        sections += processSection(f)
        val runner = withContext(Dispatchers.Main) { serverRunnerLog() }
        logs += collectLogs(app, f, runner)

        val findings = findings(f).sortedByDescending { it.level.ordinal }
        Result(started, System.currentTimeMillis() - started, findings, sections, logs, f.report?.toString(1))
    }

    private suspend fun waitForServerStart(onWait: () -> Unit) {
        val bridge = AgyBridgeService.instance
        if (bridge.systemConnectionState.value.isBridgeOnline) return
        val st = LocalServerManager.status.value
        val recent = st is LocalServerStatus.Running && System.currentTimeMillis() - st.startTimeMs < 15_000
        val limit = when {
            st is LocalServerStatus.Starting || recent -> 15_000L
            st is LocalServerStatus.Idle && !AuthPreferences.currentRemoteMode -> 6_000L
            else -> return
        }
        onWait()
        withTimeoutOrNull(limit) {
            while (!bridge.systemConnectionState.value.isBridgeOnline) {
                val now = LocalServerManager.status.value
                if (now is LocalServerStatus.Stopped || now is LocalServerStatus.Error) break
                delay(400)
            }
        }
    }

    private suspend fun waitForHubStart(onWait: () -> Unit) {
        val hub = AgyBridgeService.instance.hubStatus
        if (hub.value.status != "starting" && hub.value.status != "idle") return
        onWait()
        withTimeoutOrNull(12_000) {
            while (hub.value.status == "starting" || hub.value.status == "idle") delay(400)
        }
    }

    private fun setupSection(context: Context, f: Facts): Section {
        f.remote = AuthPreferences.currentRemoteMode
        f.localPhone = !f.remote
        f.bridgeUrl = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        f.hubUrl = AuthPreferences.currentHubUrl.trimEnd('/')
        f.bridgeLoopback = AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(f.bridgeUrl))
        f.agentsOn = runCatching { AgentPreferences.enabledSync(context) }.getOrDefault(emptySet())

        val mode = when {
            f.remote -> if (AuthPreferences.currentRemoteTunnel) "Remote server (SSH tunnel)" else "Remote server"
            else -> "This phone"
        }
        val rows = mutableListOf(
            Row("App version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})" + if (BuildConfig.DEBUG) " debug" else ""),
            Row("Package", context.packageName),
            Row("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"),
            Row("Device", "${Build.MANUFACTURER} ${Build.MODEL}"),
            Row("CPU ABIs", Build.SUPPORTED_ABIS.joinToString()),
            Row("Kernel", System.getProperty("os.version").orEmpty()),
            Row("Where agents run", mode),
            Row("Bridge address", f.bridgeUrl, if (f.localPhone && !f.bridgeLoopback) Level.WARN else null),
            Row("Hub address", f.hubUrl)
        )
        val token = AuthPreferences.currentSecurityToken
        rows += Row(
            "Security token",
            if (token.length == AuthPreferences.TOKEN_LENGTH) "Set" else "Missing",
            if (token.length == AuthPreferences.TOKEN_LENGTH) Level.OK else Level.BAD
        )
        rows += Row("Enabled agents", f.agentsOn.joinToString { agentName(it) }.ifBlank { "None" })
        if (f.localPhone) {
            f.envInstalled = runCatching { LocalEnvironmentManager.isInstalled(context) }.getOrDefault(true)
            rows += Row(
                "Linux environment",
                if (f.envInstalled) "Installed" else "Not installed",
                if (f.envInstalled) Level.OK else Level.BAD
            )
        }
        runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            f.batteryRestricted = pm != null && !pm.isIgnoringBatteryOptimizations(context.packageName)
            rows += Row(
                "Battery optimization",
                if (f.batteryRestricted) "Optimized (background may sleep)" else "Unrestricted",
                if (f.batteryRestricted) Level.INFO else Level.OK
            )
        }
        return Section(Kind.SETUP, "Phone & App", rows)
    }

    fun agentName(kind: AgentKind): String = when (kind) {
        AgentKind.AGY -> "Expert"
        AgentKind.CLAUDE -> "Legacy Agent"
        AgentKind.OPENCODE -> "Aura Free"
        AgentKind.CODEX -> "Intelligent"
        AgentKind.DSH -> "Open Aura IDE"
        AgentKind.ZCODE -> "ZCode"
        AgentKind.FREEBUFF -> "Freebuff"
        AgentKind.QWEN -> "Qwen Code"
        AgentKind.KILO -> "Kilo"
        AgentKind.GOOSE -> "Goose"
        AgentKind.API_KEY -> "API key"
    }

    private fun networkSection(context: Context, f: Facts): Section {
        val rows = mutableListOf<Row>()
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching
            val net = cm.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            val lp = net?.let { cm.getLinkProperties(it) }
            val kinds = buildList {
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("Wi-Fi")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("Mobile data")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("Ethernet")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
            }
            rows += Row("Active network", kinds.joinToString(" + ").ifBlank { "Offline" }, if (kinds.isEmpty()) Level.WARN else null)
            if (caps != null) {
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                rows += Row("Internet", if (validated) "Validated" else "Not confirmed", if (validated) Level.OK else Level.WARN)
                rows += Row("Metered", if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) "No" else "Yes")
            }
            val netProxy = lp?.httpProxy
            rows += Row(
                "Network proxy",
                netProxy?.let { p ->
                    if (p.pacFileUrl != null && p.pacFileUrl.toString().isNotBlank() && p.pacFileUrl.toString() != "null") {
                        "PAC ${p.pacFileUrl}"
                    } else {
                        "${p.host}:${p.port}"
                    }
                } ?: "None"
            )
            cm.defaultProxy?.let { rows += Row("Global proxy", "${it.host}:${it.port}") }
            if (Build.VERSION.SDK_INT >= 28 && lp != null) {
                rows += Row("Private DNS", if (lp.isPrivateDnsActive) (lp.privateDnsServerName ?: "Automatic") else "Off")
            }
            val saver = cm.restrictBackgroundStatus
            f.dataSaver = saver == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
            rows += Row(
                "Data Saver",
                when (saver) {
                    ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> "On (limits background)"
                    ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> "Allowed"
                    else -> "Off"
                },
                if (f.dataSaver) Level.INFO else null
            )
        }
        System.getProperty("http.proxyHost")?.takeIf { it.isNotBlank() }?.let {
            rows += Row(
                "Java proxy",
                "$it:${System.getProperty("http.proxyPort").orEmpty()}" +
                    (System.getProperty("http.nonProxyHosts")?.takeIf { e -> e.isNotBlank() }?.let { e -> " (except $e)" } ?: "")
            )
        }
        f.systemProxy = LocalDirectProxySelector.systemProxyFor(f.bridgeUrl)
        rows += Row(
            "Proxy for bridge",
            f.systemProxy?.let { proxyText(it) } ?: "None",
            if (f.systemProxy != null) Level.INFO else null
        )
        return Section(Kind.NETWORK, "Network", rows)
    }

    private suspend fun bridgeSection(context: Context, f: Facts): Section {
        val rows = mutableListOf<Row>()
        val lines = mutableListOf<Lines>()

        if (f.localPhone) {
            val prefs = AuthPreferences(context)
            val configured = prefs.getAgyBridgeBinaryPathSync().trim().ifBlank { AuthPreferences.DEFAULT_BRIDGE_BINARY_PATH }
            val file = expandHome(context, configured)
            f.bridgeBinary = file
            f.bridgeBinaryExists = file.isFile
            rows += Row(
                "Bridge binary",
                if (file.isFile) "${file.path} (${file.length() shr 20} MB, ${time(file.lastModified())})" else "Missing: ${file.path}",
                if (file.isFile) Level.OK else Level.BAD
            )
            runCatching { LocalServerManager.resolveServerCommand(context) }.getOrNull()?.let {
                lines += Lines("Start command", listOf(mask(it)))
            }
        }

        f.serverState = when (val s = LocalServerManager.status.value) {
            is LocalServerStatus.Running -> "Running since ${time(s.startTimeMs)}"
            is LocalServerStatus.Starting -> "Starting"
            is LocalServerStatus.Stopping -> "Stopping"
            is LocalServerStatus.Stopped -> "Stopped (exit ${s.exitCode?.toString() ?: "-"})"
            is LocalServerStatus.Error -> "Error: ${s.message}"
            else -> "Idle"
        }
        rows += Row(
            "Server manager",
            f.serverState,
            when (LocalServerManager.status.value) {
                is LocalServerStatus.Error -> Level.BAD
                is LocalServerStatus.Stopped -> if (f.localPhone) Level.WARN else null
                else -> null
            }
        )
        if (f.localPhone) {
            val session = LocalServerManager.serverSession.value
            rows += Row(
                "Server terminal",
                when {
                    session == null -> "None"
                    session.isExited.value -> "Exited (${runCatching { session.terminalSession.exitStatus }.getOrDefault(-1)})"
                    else -> "Open"
                }
            )
            f.localProcs = readLocalProcesses()
            f.bridgeProcs = f.localProcs.filter { p -> p.argv.firstOrNull()?.substringAfterLast('/')?.startsWith("agy_ide_bridge") == true }
            rows += Row(
                "Bridge process",
                if (f.bridgeProcs.isEmpty()) "Not running" else f.bridgeProcs.joinToString { "pid ${it.pid}" },
                if (f.bridgeProcs.isEmpty()) Level.BAD else if (f.bridgeProcs.size > 1) Level.WARN else Level.OK
            )
        }

        val uri = runCatching { URI(f.bridgeUrl) }.getOrNull()
        val host = uri?.host.orEmpty().removePrefix("[").removeSuffix("]")
        val port = uri?.port?.takeIf { it > 0 } ?: if (f.bridgeUrl.startsWith("https")) 443 else 80
        val t0 = System.currentTimeMillis()
        val tcpError = runCatching { Socket().use { it.connect(InetSocketAddress(host, port), 2500) } }.exceptionOrNull()
        f.tcpOk = tcpError == null
        f.tcpError = tcpError?.let { it.message ?: it.javaClass.simpleName }.orEmpty()
        rows += Row(
            "TCP port $port",
            if (tcpError == null) "Open in ${ms(System.currentTimeMillis() - t0)}" else "Failed: ${f.tcpError}",
            if (tcpError == null) Level.OK else Level.BAD
        )

        val client = AgyBridgeService.instance.client.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build()
        f.healthDirect = probe(client, "${f.bridgeUrl}/api/health")
        rows += Row("Health check", probeText(f.healthDirect!!), if (f.healthDirect!!.ok) Level.OK else Level.BAD)
        f.systemProxy?.let { proxy ->
            val viaProxy = OkHttpClient.Builder().proxy(proxy)
                .connectTimeout(5, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build()
            f.healthProxy = probe(viaProxy, "${f.bridgeUrl}/api/health")
            rows += Row("Via system proxy", probeText(f.healthProxy!!), if (f.healthProxy!!.ok) Level.OK else Level.WARN)
        }

        if (f.healthDirect?.ok == true) {
            val times = (1..5).mapNotNull { probe(client, "${f.bridgeUrl}/api/health").takeIf { it.ok }?.ms }
            if (times.isNotEmpty()) {
                rows += Row("Latency", "min ${times.min()} · avg ${times.average().toLong()} · max ${times.max()} ms")
            }

            val (code, body) = get(client, "${f.bridgeUrl}/api/status")
            f.statusCode = code
            f.statusJson = runCatching { JSONObject(body) }.getOrNull()
            rows += Row(
                "Auth check",
                when (code) {
                    200 -> "Token accepted"
                    401 -> "Token rejected (401)"
                    else -> "HTTP $code"
                },
                if (code == 200) Level.OK else Level.BAD
            )
            f.statusJson?.let { st ->
                val bv = st.str("version")
                rows += Row(
                    "Bridge version",
                    bv.ifBlank { "?" },
                    if (bv.isNotBlank() && bv != BuildConfig.VERSION_NAME) Level.WARN else null
                )
                rows += Row("Bridge uptime", duration(st.optDouble("uptime", 0.0).toLong()))
            }
            f.wsError = wsCheck()
            rows += Row(
                "WebSocket /ws",
                f.wsError?.let { "Failed: $it" } ?: "Connected",
                if (f.wsError == null) Level.OK else Level.WARN
            )
        }

        val state = AgyBridgeService.instance.systemConnectionState.value
        f.appConnected = state.isBridgeOnline
        rows += Row("App connected", if (f.appConnected) "Yes" else "No", if (f.appConnected) Level.OK else Level.WARN)
        if (AgentKind.AGY in f.agentsOn) {
            rows += Row(
                "Expert hub state",
                state.label,
                when (state.status) {
                    SystemStatus.READY -> Level.OK
                    SystemStatus.ERROR -> Level.WARN
                    else -> null
                }
            )
            rows += Row("Hub CSRF in app", if (AgyCsrfManager.instance.token.isNotBlank()) "Present" else "Missing")
        }
        return Section(Kind.BRIDGE, "IDE Bridge", rows, lines)
    }

    private fun probe(client: OkHttpClient, url: String): Probe {
        val t0 = System.currentTimeMillis()
        return try {
            client.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
                Probe(r.isSuccessful, r.code, System.currentTimeMillis() - t0, if (r.isSuccessful) "" else "HTTP ${r.code}")
            }
        } catch (e: Exception) {
            Probe(false, 0, System.currentTimeMillis() - t0, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun probeText(p: Probe): String =
        if (p.ok) "OK in ${ms(p.ms)}" else "Failed: ${p.error}"

    private fun get(client: OkHttpClient, url: String): Pair<Int, String> = try {
        client.newCall(Request.Builder().url(url).get().build()).execute().use { r: Response -> r.code to (r.body?.string() ?: "") }
    } catch (e: Exception) {
        0 to (e.message ?: e.javaClass.simpleName)
    }

    private suspend fun wsCheck(): String? {
        val done = CompletableDeferred<String>()
        val base = AuthPreferences.currentBridgeWsUrl.trimEnd('/')
        val wsUrl = if (base.endsWith("/ws")) base else "$base/ws"
        val ws = AgyBridgeService.instance.wsClient.newWebSocket(
            Request.Builder().url(wsUrl).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    done.complete("")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    done.complete(response?.let { "HTTP ${it.code}" } ?: t.message ?: t.javaClass.simpleName)
                }
            }
        )
        val result = withTimeoutOrNull(5_000) { done.await() } ?: "Timed out"
        runCatching { ws.close(1000, null) }
        runCatching { ws.cancel() }
        return result.ifEmpty { null }
    }

    private fun fetchReport(f: Facts): JSONObject? {
        val client = AgyBridgeService.instance.client.newBuilder()
            .readTimeout(80, TimeUnit.SECONDS).callTimeout(90, TimeUnit.SECONDS).build()
        val agy = if (AgentKind.AGY in f.agentsOn) 1 else 0
        val (code, body) = get(client, "${f.bridgeUrl}/api/debug/report?agy=$agy&net=1&log=$LOG_LINES")
        val json = if (code == 200) runCatching { JSONObject(body) }.getOrNull() else null
        if (json == null || !json.has("report_version")) {
            f.reportUnsupported = code != 401 && code != 0
            return null
        }
        return json
    }

    private fun bridgeReportDetails(rep: JSONObject): Pair<List<Row>, List<Lines>> {
        val rows = mutableListOf<Row>()
        val lines = mutableListOf<Lines>()
        val bridge = rep.optJSONObject("bridge")
        val sys = rep.optJSONObject("system")
        bridge?.let { b ->
            rows += Row("Bridge process view", "pid ${b.optInt("pid")} (ppid ${b.optInt("ppid")}), ${b.str("os")}/${b.str("arch")}")
            rows += Row("Listens on", "${b.str("bind")}:${b.str("port")}")
            b.optJSONArray("agents_off")?.strings()?.takeIf { it.isNotEmpty() }?.let {
                rows += Row("Agents disabled", it.joinToString())
            }
            b.optJSONObject("env")?.let { env ->
                env.keys().asSequence().filter { it.contains("proxy", true) }.forEach { k ->
                    rows += Row(k, env.str(k), Level.INFO)
                }
            }
            b.optJSONArray("args")?.strings()?.let {
                lines += Lines("Bridge args", listOf(mask(it.joinToString(" "))))
            }
        }
        sys?.let { s ->
            if (s.has("home_disk_free_mb")) {
                rows += Row(
                    "Free storage",
                    "${s.optLong("home_disk_free_mb")} MB / ${s.optLong("home_disk_total_mb")} MB",
                    if (s.optLong("home_disk_free_mb") in 0..499) Level.WARN else null
                )
            }
            if (s.has("memavailable_mb")) {
                rows += Row(
                    "Free memory",
                    "${s.optLong("memavailable_mb")} MB / ${s.optLong("memtotal_mb")} MB",
                    if (s.optLong("memavailable_mb") in 0..299) Level.INFO else null
                )
            }
        }
        return rows to lines
    }

    private fun agySection(rep: JSONObject): Section {
        val rows = mutableListOf<Row>()
        val lines = mutableListOf<Lines>()
        val hub = rep.optJSONObject("hub")
        val agy = rep.optJSONObject("agy")
        rep.optJSONObject("ports")?.optJSONObject("hub")?.let { p ->
            rows += Row(
                "Hub port ${p.str("port")}",
                if (p.optBoolean("open")) "Open" else "Closed",
                if (p.optBoolean("open")) Level.OK else if (hub?.optBoolean("disabled") == true) null else Level.BAD
            )
        }
        hub?.let { h ->
            if (h.optBoolean("disabled")) {
                rows += Row("Hub status", "Turned off")
            } else {
                val status = h.str("status")
                rows += Row(
                    "Hub status",
                    status + (h.str("last_error").takeIf { it.isNotBlank() }?.let { " — $it" } ?: ""),
                    when (status) {
                        "online" -> Level.OK
                        "error" -> Level.BAD
                        "starting" -> null
                        else -> Level.WARN
                    }
                )
                rows += Row(
                    "Started by",
                    when {
                        h.optInt("own_pid") > 0 -> "This bridge (pid ${h.optInt("own_pid")})"
                        h.optBoolean("external") -> "External process"
                        else -> "-"
                    },
                    if (h.optBoolean("external")) Level.WARN else null
                )
                rows += Row(
                    "CSRF held by bridge",
                    if (h.optBoolean("csrf_present")) "Yes" else "No",
                    if (h.optBoolean("csrf_present") || status == "starting") null else Level.WARN
                )
                if (h.optLong("last_exit_at_ms") > 0) {
                    rows += Row("Last exit", "${time(h.optLong("last_exit_at_ms"))}: ${h.str("last_exit_error")}")
                }
                h.optJSONArray("crash_lines")?.strings()?.takeIf { it.isNotEmpty() }?.let {
                    lines += Lines("Hub crash lines", maskLines(it))
                }
                h.optJSONArray("recent_output")?.strings()?.takeIf { it.isNotEmpty() }?.let {
                    lines += Lines("Recent hub output", maskLines(it))
                }
            }
        }
        agy?.let { a ->
            a.optJSONObject("file")?.let { file ->
                val target = file.str("target")
                rows += Row(
                    "AGY binary",
                    if (file.optBoolean("exists")) "$target (${file.optLong("size") shr 20} MB, ${time(file.optLong("modified_ms"))})"
                    else "Missing: ${target.ifBlank { file.str("configured") }}",
                    if (file.optBoolean("exists")) null else Level.BAD
                )
                file.str("symlink_to").takeIf { it.isNotBlank() }?.let { rows += Row("Symlink target", it) }
                file.optJSONObject("headers")?.let { hd -> rows += headerRow("Binary headers", hd) }
                file.optJSONArray("in_use_by")?.ints()?.takeIf { it.isNotEmpty() }?.let {
                    rows += Row("Binary locked by", it.joinToString { pid -> "pid $pid" })
                }
                file.optJSONArray("siblings")?.strings()?.takeIf { it.size > 1 }?.let {
                    lines += Lines("AGY sibling binaries", it)
                }
            }
            a.optJSONArray("hub_processes")?.objects()?.forEach { p ->
                val label = "Hub pid ${p.optInt("pid")} (:${p.str("port")})"
                val facts = buildList {
                    add(if (p.optBoolean("own_child")) "bridge child" else "external")
                    if (p.optBoolean("same_as_file")) add("matches binary")
                    if (p.optBoolean("replaced_since_start")) add("binary replaced")
                    add("age ${duration(p.optLong("age_s"))}")
                }
                rows += Row(
                    label,
                    facts.joinToString(" · "),
                    if (p.optBoolean("on_our_port") && !p.optBoolean("own_child")) Level.WARN else null
                )
                p.optJSONObject("headers")?.let { hd -> rows += headerRow("Process headers", hd) }
            }
            a.optJSONArray("other_agy_processes")?.objects()?.takeIf { it.isNotEmpty() }?.let { list ->
                lines += Lines("Other AGY processes", list.map { "pid ${it.optInt("pid")}: ${mask(it.str("args"))}" })
            }
            a.optJSONArray("other_bridges")?.objects()?.takeIf { it.isNotEmpty() }?.let { list ->
                rows += Row("Other bridges", list.joinToString { "pid ${it.optInt("pid")}" }, Level.WARN)
                lines += Lines("Other bridge processes", list.map { "pid ${it.optInt("pid")}: ${mask(it.str("args"))}" })
            }
            a.optJSONObject("discovery")?.let { d ->
                if (d.has("pid")) {
                    rows += Row(
                        "Discovery file",
                        "pid ${d.str("pid")}" +
                            (if (d.optBoolean("pid_alive")) "" else " (not running)") +
                            (d.str("lsVersion").takeIf { it.isNotBlank() }?.let { ", LS $it" } ?: "")
                    )
                }
            }
            a.optJSONObject("probe")?.let { pr ->
                rows += Row("Hub CSRF probe", verdictText(pr.str("verdict")), verdictLevel(pr.str("verdict")))
            }
        }
        return Section(Kind.AGY, "Expert (AGY Hub)", rows, lines)
    }

    private fun headerRow(label: String, hd: JSONObject): Row {
        if (hd.str("error").isNotBlank()) return Row(label, "Failed: ${hd.str("error")}", Level.WARN)
        val ours = hd.optInt("ours")
        val def = hd.optInt("default")
        val other = hd.optJSONArray("other")?.objects().orEmpty()
        val text = buildList {
            if (ours > 0) add("ours ($ours)")
            if (def > 0) add("standard ($def)")
            other.forEach { add("other ${it.str("token")} (${it.optInt("count")})") }
            if (isEmpty()) add("none found")
        }.joinToString(" · ") + " (${hd.optLong("ms")} ms)"
        val level = when {
            ours > 0 -> Level.OK
            def > 0 || other.isNotEmpty() -> Level.INFO
            else -> Level.BAD
        }
        return Row(label, text, level)
    }

    private fun verdictText(v: String): String = when (v) {
        "ok" -> "OK (our security header accepted)"
        "ok_standard" -> "OK (standard header accepted)"
        "unpatched" -> "Unpatched binary running on hub port"
        "other_token" -> "Hub uses another bridge's token"
        "stale_csrf" -> "Hub rejected stale CSRF token"
        "unreachable" -> "Hub port unreachable"
        "hub_off" -> "Turned off"
        else -> v
    }

    private fun verdictLevel(v: String): Level? = when (v) {
        "ok", "ok_standard" -> Level.OK
        "unpatched", "other_token", "unreachable" -> Level.BAD
        "stale_csrf" -> Level.WARN
        else -> null
    }

    private fun internetSection(rep: JSONObject): Section {
        val rows = rep.optJSONArray("net")?.objects().orEmpty().map { n ->
            val ok = n.optBoolean("ok")
            Row(
                n.str("name"),
                if (ok) "HTTP ${n.optInt("status")} (DNS ${n.optLong("dns_ms")} ms, HTTP ${n.optLong("http_ms")} ms)"
                else "Failed: ${n.str("error")}",
                if (ok) Level.OK else Level.WARN
            )
        }
        return Section(Kind.INTERNET, "Bridge Internet Reachability", rows)
    }

    private suspend fun agentSections(f: Facts): List<Section> = coroutineScope {
        val reachable = f.healthDirect?.ok == true && f.statusCode == 200
        val client = AgyBridgeService.instance.client.newBuilder()
            .readTimeout(30, TimeUnit.SECONDS).callTimeout(35, TimeUnit.SECONDS).build()
        val kinds = listOf(
            AgentKind.AGY to "/api/agy/cli",
            AgentKind.CLAUDE to "/api/claude/status",
            AgentKind.OPENCODE to "/api/opencode/status",
            AgentKind.CODEX to "/api/codex/status",
            AgentKind.DSH to "/api/dsh/status",
            AgentKind.ZCODE to "/api/zcode/status",
            AgentKind.FREEBUFF to "/api/freebuff/status",
            AgentKind.QWEN to "/api/qwen/status",
            AgentKind.KILO to "/api/kilo/status",
            AgentKind.GOOSE to "/api/goose/status"
        )
        kinds.filter { it.first in f.agentsOn }.map { (kind, path) ->
            async {
                val json = if (reachable) {
                    get(client, f.bridgeUrl + path).let { (code, body) ->
                        if (code == 200) runCatching { JSONObject(body) }.getOrNull()
                        else JSONObject().put("error", if (code == 0) body else "HTTP $code")
                    }
                } else null
                kind to json
            }
        }.awaitAll().onEach { (kind, json) -> f.agents[kind] = json }.map { (kind, json) ->
            val rows = mutableListOf<Row>()
            if (json == null) {
                rows += Row("State", "Bridge not reachable", Level.WARN)
            } else {
                val installed = json.optBoolean("installed", json.has("version"))
                rows += Row("Installed", if (installed) "Yes" else "No", if (installed) Level.OK else Level.WARN)
                json.str("version").takeIf { it.isNotBlank() }?.let { rows += Row("Version", it) }
                (json.str("bin_path").ifBlank { json.str("binary") }.ifBlank { json.str("path") })
                    .takeIf { it.isNotBlank() }?.let { rows += Row("Binary", it) }
                if (json.has("running")) {
                    rows += Row(
                        "Server running",
                        when {
                            json.optBoolean("starting") -> "Starting"
                            json.optBoolean("running") -> "Yes" + (json.optLong("uptime_seconds").takeIf { it > 0 }?.let { " (${duration(it)})" } ?: "")
                            else -> "No"
                        }
                    )
                }
                json.optJSONObject("auth")?.let { auth ->
                    val loggedIn = auth.optBoolean("loggedIn", auth.optBoolean("logged_in", false))
                    rows += Row("Signed in", if (loggedIn) "Yes" else "No", if (loggedIn) Level.OK else Level.WARN)
                }
                json.str("error").takeIf { it.isNotBlank() }?.let { rows += Row("Error", mask(it), Level.WARN) }
            }
            val logLines = json?.optJSONArray("logs")?.strings().orEmpty()
            val kindOf = when (kind) {
                AgentKind.AGY -> Kind.AGY
                AgentKind.CLAUDE -> Kind.CLAUDE
                AgentKind.OPENCODE -> Kind.OPENCODE
                AgentKind.CODEX -> Kind.CODEX
                AgentKind.DSH -> Kind.DSH
                AgentKind.ZCODE -> Kind.AGY
                AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> Kind.AGY
                AgentKind.API_KEY -> Kind.AGY
            }
            Section(
                kindOf,
                agentName(kind),
                rows,
                if (logLines.isNotEmpty()) listOf(Lines("Recent output", maskLines(logLines, 60))) else emptyList()
            )
        }
    }

    private fun processSection(f: Facts): Section {
        val fromBridge = f.report?.optJSONArray("processes")?.objects()
        val lines = fromBridge?.map { p ->
            "pid ${p.optInt("pid")}  ppid ${p.optInt("ppid")}  ${duration(p.optLong("age_s"))}  ${p.optLong("rss_mb")} MB  ${mask(p.str("args"))}"
        } ?: f.localProcs.map { "pid ${it.pid}  ppid ${it.ppid}  ${mask(it.args)}" }
        val rows = listOf(Row("Source", if (fromBridge != null) "IDE Bridge" else "App (/proc)"))
        return Section(
            Kind.PROCESSES,
            "Running Processes",
            rows,
            if (lines.isNotEmpty()) listOf(Lines("Processes", lines.map { it.take(400) })) else emptyList()
        )
    }

    private fun collectLogs(context: Context, f: Facts, runner: List<String>): List<Log> {
        val out = mutableListOf<Log>()
        if (runner.isNotEmpty() || f.localPhone) out += Log("runner", "Server Runner terminal", runner)
        val log = f.report?.optJSONObject("log")
        if (log != null) {
            log.optJSONArray("lines")?.strings()?.takeIf { it.isNotEmpty() }?.let {
                out += Log("bridge", "Bridge log (${log.str("file").substringAfterLast('/')})", maskLines(it))
            }
            log.optJSONArray("previous_lines")?.strings()?.takeIf { it.isNotEmpty() }?.let {
                out += Log("previous", "Previous bridge log (${log.str("previous_file")})", maskLines(it))
            }
            if (AgentKind.AGY in f.agentsOn) {
                log.optJSONArray("hub_lines")?.strings()?.takeIf { it.isNotEmpty() }?.let {
                    out += Log("hub", "Hub log (${log.str("hub_file")})", maskLines(it))
                }
            }
        } else if (f.localPhone) {
            val dir = File(LocalEnvironmentManager.getHomeDir(context), "logs")
            dir.listFiles { file -> file.name.startsWith("agy-ide-bridge_") && file.name.endsWith(".log") }
                ?.maxByOrNull { it.name }?.let { newest ->
                    val lines = runCatching { tail(newest, LOG_LINES) }.getOrDefault(emptyList())
                    if (lines.isNotEmpty()) out += Log("bridge", "Bridge log (${newest.name})", maskLines(lines))
                }
        }
        appLogcat().takeIf { it.isNotEmpty() }?.let { out += Log("app", "App logcat", it) }
        return out
    }

    private fun appLogcat(): List<String> = runCatching {
        val p = ProcessBuilder("logcat", "-d", "-t", "300", "--pid", android.os.Process.myPid().toString())
            .redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().use { it.readText() }
        runCatching { p.waitFor() }
        maskLines(text.trimEnd().lines(), 300)
    }.getOrDefault(emptyList())

    private fun tail(file: File, n: Int): List<String> {
        val max = 1L shl 20
        java.io.RandomAccessFile(file, "r").use { raf ->
            val start = (raf.length() - max).coerceAtLeast(0)
            raf.seek(start)
            val bytes = ByteArray((raf.length() - start).toInt())
            raf.readFully(bytes)
            var text = String(bytes)
            if (start > 0) text = text.substringAfter('\n')
            return text.trimEnd().lines().takeLast(n)
        }
    }

    private fun readLocalProcesses(): List<ProcInfo> {
        val dirs = File("/proc").listFiles { file -> file.name.all { it.isDigit() } } ?: return emptyList()
        val myPid = android.os.Process.myPid()
        return dirs.mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            if (pid == myPid) return@mapNotNull null
            val raw = runCatching { File(dir, "cmdline").readBytes() }.getOrNull() ?: return@mapNotNull null
            if (raw.isEmpty()) return@mapNotNull null
            val argv = String(raw).trimEnd('\u0000').split('\u0000')
            val ppid = runCatching {
                val stat = File(dir, "stat").readText()
                stat.substringAfterLast(')').trim().split(' ').getOrNull(1)?.toIntOrNull()
            }.getOrNull() ?: 0
            ProcInfo(pid, ppid, argv.joinToString(" "), argv)
        }.sortedBy { it.pid }
    }

    private fun findings(f: Facts): List<Finding> {
        val out = mutableListOf<Finding>()
        val rep = f.report
        val hub = rep?.optJSONObject("hub")
        val agy = rep?.optJSONObject("agy")

        if (f.localPhone && !f.bridgeLoopback) {
            out += Finding(
                Level.WARN,
                "Bridge address is not local",
                "App runs locally on this phone, but bridge URL is ${f.bridgeUrl}.",
                "Open Servers & Connectivity and reset the local URL.",
                Action.OPEN_SERVERS
            )
        }
        if (f.localPhone && !f.envInstalled) {
            out += Finding(
                Level.BAD,
                "Linux environment is not installed",
                "Local agents require the built-in Linux rootfs.",
                "Complete the local setup from onboarding or Settings."
            )
        }
        if (f.localPhone && !f.bridgeBinaryExists) {
            out += Finding(
                Level.BAD,
                "IDE bridge binary is missing",
                "Expected at ${f.bridgeBinary?.path.orEmpty()}",
                "Restart the local server so the app extracts the bundled bridge binary."
            )
        }

        val reachable = f.healthDirect?.ok == true
        if (!reachable) {
            when {
                f.remote -> out += Finding(
                    Level.BAD,
                    "Remote bridge is unreachable",
                    "${f.bridgeUrl}: ${f.healthDirect?.error ?: f.tcpError}",
                    "Check your remote host, port, and SSH tunnel settings.",
                    Action.OPEN_SERVERS
                )
                f.localPhone && f.bridgeProcs.isEmpty() -> out += Finding(
                    Level.BAD,
                    "IDE bridge is not running",
                    "Server manager state: ${f.serverState}",
                    "Tap Restart server below.",
                    Action.RESTART_SERVER
                )
                else -> out += Finding(
                    Level.BAD,
                    "Cannot reach IDE bridge",
                    "${f.bridgeUrl}: ${f.healthDirect?.error ?: f.tcpError}",
                    "Restart the IDE server and wait a few seconds.",
                    Action.RESTART_SERVER
                )
            }
        }
        f.systemProxy?.let { proxy ->
            val proxyBroke = f.healthProxy?.ok == false
            if (proxyBroke && reachable) {
                out += Finding(
                    Level.INFO,
                    "System proxy blocks localhost",
                    "Proxy ${proxyText(proxy)} failed (${f.healthProxy?.error.orEmpty()}) while direct connection worked.",
                    "If remote traffic fails, check your VPN/APN proxy."
                )
            } else {
                out += Finding(
                    Level.INFO,
                    "Active proxy: ${proxyText(proxy)}",
                    "A system or VPN HTTP proxy is configured on this network."
                )
            }
        }
        if (reachable && f.statusCode == 401) {
            out += Finding(
                Level.BAD,
                "Bridge rejected app security token",
                "The running bridge uses a different token than this app session.",
                "Restart the bridge so it picks up the current token.",
                Action.RESTART_SERVER
            )
        }
        val bridgeVersion = rep?.optJSONObject("bridge")?.str("version") ?: f.statusJson?.str("version").orEmpty()
        if (bridgeVersion.isNotBlank() && bridgeVersion != BuildConfig.VERSION_NAME && !f.remote) {
            out += Finding(
                Level.WARN,
                "Bridge version mismatch",
                "Running bridge is v$bridgeVersion, app is v${BuildConfig.VERSION_NAME}.",
                "Restart the server to update the bridge binary.",
                Action.RESTART_SERVER
            )
        }
        if (reachable && f.statusCode == 200 && f.wsError != null) {
            out += Finding(Level.WARN, "Live WebSocket check failed", f.wsError.orEmpty(), "Restart the IDE server.", Action.RESTART_SERVER)
        }
        if (reachable && f.statusCode == 200 && !f.appConnected) {
            out += Finding(Level.WARN, "App is not connected to bridge", "Health check succeeded, but live monitor is offline.", "Restart the IDE server.", Action.RESTART_SERVER)
        }
        if (reachable && f.statusCode == 200 && rep == null && f.reportUnsupported) {
            out += Finding(Level.INFO, "Older bridge does not expose /api/debug/report", "", "Restart the server to run the updated bridge.", Action.RESTART_SERVER)
        }
        if (f.localPhone && f.bridgeProcs.size > 1) {
            out += Finding(Level.WARN, "Multiple bridge processes running", f.bridgeProcs.joinToString { "pid ${it.pid}" }, "Restart server to clean up duplicates.", Action.RESTART_SERVER)
        }
        agy?.optJSONArray("other_bridges")?.objects()?.takeIf { it.isNotEmpty() && !(f.localPhone && f.bridgeProcs.size > 1) }?.let { list ->
            out += Finding(Level.WARN, "Other bridge processes found", list.joinToString { "pid ${it.optInt("pid")}" }, "Restart server to clean up duplicates.", Action.RESTART_SERVER)
        }

        if (hub != null && !hub.optBoolean("disabled")) {
            val status = hub.str("status")
            val err = hub.str("last_error")
            val file = agy?.optJSONObject("file")
            val targetPath = file?.str("target").orEmpty()
            val ownPid = hub.optInt("own_pid")
            val hubProcs = agy?.optJSONArray("hub_processes")?.objects().orEmpty()
            val strayHubs = hubProcs.filter { it.optBoolean("on_our_port") && !it.optBoolean("own_child") }.map { it.optInt("pid") }
            val busyPids = file?.optJSONArray("in_use_by")?.ints().orEmpty().filter { it != ownPid }
            if (status == "error") {
                when {
                    err.contains("text file busy", true) && busyPids.isEmpty() ->
                        out += Finding(Level.BAD, "Expert hub failed to start", "Another process held the binary briefly while patching.", "Restart the IDE server.", Action.RESTART_SERVER)
                    err.contains("text file busy", true) -> out += Finding(
                        Level.BAD,
                        "Expert binary locked by running processes",
                        "Processes holding $targetPath: ${busyPids.joinToString()}",
                        "Stop those processes and restart the server.",
                        if (canStop(busyPids)) Action.STOP_AGY_PROCESSES else Action.RESTART_SERVER,
                        busyPids
                    )
                    err.contains("cannot locate CSRF header anchor", true) -> out += Finding(
                        Level.BAD,
                        "Expert binary header anchor missing",
                        "Could not locate CSRF header slot in $targetPath.",
                        "Reinstall or update the Expert CLI binary.",
                        Action.OPEN_AGY_CLI
                    )
                    err.contains("not installed", true) -> out += Finding(
                        Level.BAD,
                        "Expert CLI is not installed",
                        mask(err),
                        "Open Expert -> Accounts list to install it.",
                        Action.OPEN_AGY_CLI
                    )
                    else -> out += Finding(Level.BAD, "Expert hub error", mask(err), "Restart the IDE server.", Action.RESTART_SERVER)
                }
            } else if (status == "stopped" || status == "idle") {
                out += Finding(Level.WARN, "Expert hub is stopped", mask(err), "Restart the IDE server.", Action.RESTART_SERVER)
            }
            val verdict = agy?.optJSONObject("probe")?.str("verdict").orEmpty()
            val port = hub.str("port")
            val stopAction = if (strayHubs.isNotEmpty() && canStop(strayHubs)) Action.STOP_AGY_PROCESSES else Action.RESTART_SERVER
            when (verdict) {
                "ok" -> out += Finding(Level.OK, "Expert hub is healthy")
                "unpatched" -> out += Finding(Level.BAD, "Unpatched hub running on port $port", "An external agy process is listening without Aura AI's header.", "Stop it and restart the server.", stopAction, strayHubs)
                "other_token" -> out += Finding(Level.BAD, "Hub on port $port uses a different token", "Another app or older bridge started it.", "Stop it and restart the server.", stopAction, strayHubs)
                "stale_csrf" -> out += Finding(Level.WARN, "Expert hub rejected CSRF token", "Bridge holds a stale token.", "Restart the IDE server.", Action.RESTART_SERVER)
                "unreachable" -> if (status != "error" && status != "starting") {
                    out += Finding(Level.BAD, "Expert hub port $port is unreachable", "", "Restart the IDE server.", Action.RESTART_SERVER)
                }
            }
            if (hub.optBoolean("external") && verdict == "ok") {
                out += Finding(Level.INFO, "Using existing hub on port $port", "Bridge attached to an already-running hub.")
            }
            file?.optJSONObject("headers")?.let { hd ->
                if (hd.str("error").isBlank() && hd.optInt("ours") == 0 && hd.optInt("default") == 0 && (hd.optJSONArray("other")?.length() ?: 0) == 0) {
                    out += Finding(Level.BAD, "No CSRF header found in AGY binary", targetPath, "Reinstall Expert CLI.", Action.OPEN_AGY_CLI)
                }
            }
            if (status != "error" && busyPids.isNotEmpty() && hubProcs.none { it.optInt("pid") in busyPids }) {
                out += Finding(
                    Level.INFO,
                    "Other AGY process holds binary",
                    "pids ${busyPids.joinToString()} are using $targetPath",
                    "Stop them if updates fail.",
                    if (canStop(busyPids)) Action.STOP_AGY_PROCESSES else null,
                    busyPids
                )
            }
            if (hubProcs.any { it.optBoolean("on_our_port") && it.optBoolean("replaced_since_start") }) {
                out += Finding(Level.INFO, "AGY binary was updated while hub ran", "Restart server so the new binary runs.", "Restart the IDE server.", Action.RESTART_SERVER)
            }
        }

        rep?.optJSONObject("system")?.let { s ->
            if (s.has("home_disk_free_mb") && s.optLong("home_disk_free_mb") < 500) {
                out += Finding(Level.WARN, "Low storage (${s.optLong("home_disk_free_mb")} MB free)", "Free up space so agents can install tools and save sessions.")
            }
            if (s.has("memavailable_mb") && s.optLong("memavailable_mb") < 300) {
                out += Finding(Level.INFO, "Low memory (${s.optLong("memavailable_mb")} MB free)", "Close unused apps if local agents get killed.")
            }
        }
        rep?.optJSONArray("net")?.objects()?.filter { !it.optBoolean("ok") }?.forEach { n ->
            out += Finding(Level.WARN, "Bridge cannot reach ${n.str("name")}", n.str("error"), "Check Wi-Fi/mobile data, VPN, or Private DNS.")
        }
        for (kind in listOf(AgentKind.CLAUDE, AgentKind.OPENCODE, AgentKind.CODEX, AgentKind.AGY)) {
            if (kind !in f.agentsOn) continue
            val json = f.agents[kind] ?: continue
            val installed = json.optBoolean("installed", json.has("version"))
            if (!installed) {
                out += Finding(Level.WARN, "${agentName(kind)} CLI is not installed", json.str("error").let(::mask), "Open Settings -> Agents to install or disable it.", Action.OPEN_AGENTS)
            } else {
                json.str("error").takeIf { it.isNotBlank() }?.let {
                    out += Finding(Level.WARN, "${agentName(kind)}: ${mask(it).take(200)}")
                }
            }
        }
        if (f.dataSaver) out += Finding(Level.INFO, "Data Saver is enabled", "Background connections may be throttled on mobile data.")
        if (f.batteryRestricted && f.localPhone) out += Finding(Level.INFO, "Battery optimization enabled", "Android may pause local agent servers in the background.")
        if (out.none { it.level == Level.BAD || it.level == Level.WARN }) {
            out.add(0, Finding(Level.OK, "No problems found", "Bridge, network, and enabled agents responded normally."))
        }
        return out
    }

    fun canStop(pids: List<Int>): Boolean = pids.isNotEmpty() && pids.all { isOwnAgy(it) }

    private fun isOwnAgy(pid: Int): Boolean = runCatching {
        val status = File("/proc/$pid/status").readText()
        val uid = status.lineSequence().firstOrNull { it.startsWith("Uid:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
        val cmd = String(File("/proc/$pid/cmdline").readBytes()).replace('\u0000', ' ')
        uid == android.os.Process.myUid() && Regex("""(^|/)agy(\.va39)?\s""").containsMatchIn("$cmd ") && !cmd.contains("agy_ide_bridge")
    }.getOrDefault(false)

    suspend fun stopAgyProcessesAndRestart(context: Context, pids: List<Int>): Int = withContext(Dispatchers.IO) {
        val targets = pids.filter { isOwnAgy(it) }
        targets.forEach { runCatching { android.os.Process.sendSignal(it, 15) } }
        delay(1500)
        targets.filter { File("/proc/$it").exists() && isOwnAgy(it) }
            .forEach { runCatching { android.os.Process.sendSignal(it, android.os.Process.SIGNAL_KILL) } }
        withContext(Dispatchers.Main) { LocalServerManager.restartServer(context.applicationContext) }
        targets.size
    }

    private fun levelMark(level: Level?): String = when (level) {
        Level.OK -> "✅"
        Level.INFO -> "ℹ️"
        Level.WARN -> "⚠️"
        Level.BAD -> "❌"
        null -> ""
    }

    fun reportMarkdown(context: Context, r: Result): String {
        val sc = { text: String -> scrubForShare(context, text) }
        val inline = { text: String -> sc(text).replace("<", "‹").replace(">", "›").replace("\n", "  \n  ") }
        val cell = { text: String -> inline(text).replace("|", "\\|").replace("  \n  ", "<br>") }
        fun fenced(sb: StringBuilder, lang: String, text: String) {
            val body = sc(text).ifBlank { "(empty)" }
            val fence = if ("```" in body) "````" else "```"
            sb.append(fence).append(lang).append('\n').append(body.trimEnd()).append('\n').append(fence).append("\n\n")
        }

        val sb = StringBuilder()
        sb.append("# Aura AI troubleshoot report\n\n")
        val bad = r.findings.count { it.level == Level.BAD }
        val warn = r.findings.count { it.level == Level.WARN }
        val summary = if (bad == 0 && warn == 0) "✅ No problems found" else "${if (bad > 0) "❌" else "⚠️"} $bad errors · $warn warnings"
        sb.append("**").append(inline(summary)).append("**  \n")
        sb.append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(r.startedMs)))
            .append(" · ${r.tookMs} ms · Aura AI ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            .append(if (BuildConfig.DEBUG) " debug" else "").append("\n\n")

        sb.append("## Findings\n\n")
        r.findings.forEach { f ->
            sb.append("- ").append(levelMark(f.level)).append(" **").append(inline(f.title)).append("**")
            if (f.detail.isNotBlank()) sb.append("  \n  ").append(inline(f.detail))
            if (f.fix.isNotBlank()) sb.append("  \n  What to do: ").append(inline(f.fix))
            sb.append('\n')
        }
        sb.append('\n')

        r.sections.forEach { s ->
            sb.append("## ").append(levelMark(s.level).let { if (it.isEmpty()) "" else "$it " }).append(inline(s.title)).append("\n\n")
            if (s.rows.isNotEmpty()) {
                sb.append("| | |\n|---|---|\n")
                s.rows.forEach { row ->
                    sb.append("| ").append(cell(row.label)).append(" | ")
                        .append(levelMark(row.level).let { if (it.isEmpty()) "" else "$it " }).append(cell(row.value)).append(" |\n")
                }
                sb.append('\n')
            }
            s.lines.forEach { l ->
                sb.append("**").append(inline(l.title)).append("**\n\n")
                fenced(sb, "text", l.lines.joinToString("\n"))
            }
        }

        if (r.logs.isNotEmpty()) {
            sb.append("## Logs\n\n")
            r.logs.forEach { log ->
                sb.append("<details>\n<summary>").append(inline(log.title)).append(" — ")
                    .append("${log.lines.size} lines</summary>\n\n")
                fenced(sb, "text", log.lines.joinToString("\n"))
                sb.append("</details>\n\n")
            }
        }
        r.bridgeJson?.let { json ->
            sb.append("<details>\n<summary>Bridge report (JSON)</summary>\n\n")
            fenced(sb, "json", json)
            sb.append("</details>\n")
        }
        return sb.toString()
    }

    private val email = Regex("""\b[\w.+-]+@[\w-]+(?:\.[\w-]+)+\b""")
    private val ipv4 = Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b""")
    private val keyValue = Regex("""(?i)\b(access_token|refresh_token|api_key|apikey|secret|password|passwd|authorization|cookie)(\s*[=:]\s*)("?)[^\s&,;"']+""")
    private val bearer = Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val googleToken = Regex("""\bya29\.[A-Za-z0-9._-]+|\b1//[A-Za-z0-9._-]{20,}|\bsk-[A-Za-z0-9_-]{16,}""")

    fun scrubForShare(context: Context, text: String): String {
        var s = mask(text)
        val pkg = Regex.escape(context.packageName)
        s = s.replace(Regex("""/data/(?:data|user/\d+)/$pkg/files/home"""), "~")
        s = s.replace(Regex("""/data/(?:data|user/\d+|user_de/\d+)/$pkg"""), "<app>")
        s = s.replace(email, "<user@host>")
        s = s.replace(bearer) { "${it.groupValues[1]} <hidden>" }
        s = s.replace(keyValue) { "${it.groupValues[1]}${it.groupValues[2]}${it.groupValues[3]}<hidden>" }
        s = s.replace(googleToken, "<hidden>")
        s = s.replace(ipv4) { m ->
            val host = m.value
            if (LocalDirectProxySelector.isLocalAddress(host) || host.startsWith("0.")) host else "<ip>"
        }
        return s
    }

    fun share(context: Context, r: Result) {
        val dir = File(context.cacheDir, "troubleshoot").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val name = "aura-debug-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(r.startedMs))}.md"
        val file = File(dir, name)
        file.writeText(reportMarkdown(context, r))
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val summary = r.findings.joinToString("\n") { "${levelMark(it.level)} ${it.title}" }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Aura AI troubleshoot report")
            putExtra(Intent.EXTRA_TEXT, scrubForShare(context, summary).take(3000))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Share troubleshoot report").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun expandHome(context: Context, path: String): File {
        val home = LocalEnvironmentManager.getHomeDir(context)
        val f = when {
            path == "~" -> home
            path.startsWith("~/") -> File(home, path.removePrefix("~/"))
            else -> File(path)
        }
        return runCatching { f.canonicalFile }.getOrDefault(f)
    }

    private fun proxyText(p: Proxy): String =
        (p.address() as? InetSocketAddress)?.let { "${it.hostString}:${it.port}" } ?: p.address().toString()

    private fun time(ms: Long): String = if (ms <= 0) "-" else SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault()).format(Date(ms))
    private fun ms(v: Long) = "$v ms"
    fun duration(seconds: Long): String = when {
        seconds < 60 -> "${seconds}s"
        seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
        seconds < 86400 -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
        else -> "${seconds / 86400}d ${(seconds % 86400) / 3600}h"
    }

    private fun JSONObject.str(key: String): String = if (has(key) && !isNull(key)) optString(key) else ""
    private fun JSONArray.strings(): List<String> = (0 until length()).mapNotNull { i -> if (isNull(i)) null else optString(i) }
    private fun JSONArray.ints(): List<Int> = (0 until length()).map { optInt(it) }
    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
}
