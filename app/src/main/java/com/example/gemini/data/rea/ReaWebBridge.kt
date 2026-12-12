package com.example.gemini.data.rea

import android.content.Context
import android.graphics.Bitmap
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Base64
import android.util.Log
import com.example.gemini.data.security.LocalPorts
import com.example.gemini.ui.browser.BrowserIdentity
import com.example.gemini.ui.browser.BrowserSessionManager
import com.example.gemini.ui.browser.BrowserTabSession
import com.example.gemini.ui.browser.WebDebug
import com.example.gemini.ui.browser.mcp.BrowserCdp
import com.example.gemini.ui.browser.mcp.CdpBrowserMux
import com.example.gemini.ui.browser.mcp.CdpEndpoint
import com.example.gemini.ui.browser.mcp.CdpSession
import com.example.gemini.ui.browser.mcp.CdpTabs
import com.example.gemini.ui.browser.mcp.Ws
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The loopback DevTools server of Aura AI's browser (127.0.0.1:[DEFAULT_PORT]), with two users that switch it on, and a
 * token for each (any app on the phone can reach a loopback port, so nothing is served without one):
 * - REA ([REA], Settings → REA → Websites): REA's website tools analyze the browser's tabs. Agents get its endpoint
 *   from the browser tool browser_rea_connect.
 * - The Automation endpoint for Playwright, Puppeteer and other CDP clients ([CdpEndpoint], browser ⋮ menu): the
 *   endpoint's token as a path prefix /<token>/, ?token= or Authorization: Bearer.
 * Both get the browser socket of [CdpBrowserMux], which shows only the browser's tabs (never Google sign-in pages).
 */
object ReaWebBridge {
    private const val TAG = "ReaWebBridge"
    const val DEFAULT_PORT = 9222
    private const val SCREENSHOT_WAIT_MS = 5000L
    private const val INSPECT_LIMIT = 1 shl 20

    /** The holder REA's switch uses ([start]/[stop]). */
    const val REA = "rea"

    data class State(
        val running: Boolean = false,
        val port: Int = DEFAULT_PORT,
        val error: String? = null,
        val connections: Int = 0,
        val requests: Int = 0,
        val lastActivity: String? = null,
        val reaOn: Boolean = false,
        val cdpOn: Boolean = false,
        val cdpClients: Int = 0,
        val reaEndpoint: String? = null
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val IDLE_STOP_MS = 10 * 60_000L
    @Volatile private var lastUse = 0L
    private var idleWatch: kotlinx.coroutines.Job? = null
    private var server: ServerSocket? = null
    private val open = Collections.newSetFromMap(ConcurrentHashMap<java.io.Closeable, Boolean>())
    private val tokenOpen = Collections.newSetFromMap(ConcurrentHashMap<java.io.Closeable, Boolean>())
    private val reaOpen = Collections.newSetFromMap(ConcurrentHashMap<java.io.Closeable, Boolean>())
    private val tabSockets = ConcurrentHashMap<String, MutableSet<java.io.Closeable>>()
    private val holders = ConcurrentHashMap.newKeySet<String>()
    private val tokenUsers = AtomicInteger()
    private lateinit var appContext: Context

    @Synchronized
    fun start(context: Context, port: Int = DEFAULT_PORT) {
        open(context, REA, port)
    }

    @Synchronized
    fun stop() = close(REA)

    fun isHeldBy(holder: String) = holder in holders

    @Synchronized
    fun open(context: Context, holder: String, port: Int = DEFAULT_PORT): Boolean {
        appContext = context.applicationContext
        if (server == null) {
            val socket = try {
                ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
            } catch (e: IOException) {
                _state.update { State(running = false, port = port, error = "Could not listen on 127.0.0.1:$port: ${e.message}. Another program may use this port.") }
                return false
            }
            server = socket
            LocalPorts.add(socket.localPort)
            _state.update { State(running = true, port = port) }
            Log.i(TAG, "listening on 127.0.0.1:$port")
            thread(name = "rea-web-bridge", isDaemon = true) {
                while (!socket.isClosed) {
                    val client = try { socket.accept() } catch (_: IOException) { break }
                    thread(name = "rea-web-client", isDaemon = true) { handle(client) }
                }
            }
        }
        if (holders.add(holder) && holder == REA) {
            reaToken = newReaToken()
            WebDebug.hold("rea")
            lastUse = android.os.SystemClock.elapsedRealtime()
            idleWatch?.cancel()
            idleWatch = scope.launch {
                while (REA in holders) {
                    kotlinx.coroutines.delay(60_000)
                    val idle = android.os.SystemClock.elapsedRealtime() - lastUse
                    if (REA in holders && _state.value.connections == 0 && idle >= IDLE_STOP_MS) {
                        stop()
                        _state.update {
                            it.copy(
                                error = "Stopped after ${IDLE_STOP_MS / 60_000} minutes without use, so other apps on the phone can't use the browser's DevTools. Switch it on again when an agent needs REA's website tools."
                            )
                        }
                        break
                    }
                }
            }
        }
        _state.update { it.copy(running = true, error = null, reaOn = REA in holders, cdpOn = CdpEndpoint.HOLDER in holders, reaEndpoint = reaUrl(port)) }
        return true
    }

    @Synchronized
    fun close(holder: String) {
        if (!holders.remove(holder)) return
        if (holder == REA) {
            WebDebug.drop("rea")
            idleWatch?.cancel()
            idleWatch = null
            reaToken = null
            reaOpen.toList().forEach { runCatching { it.close() } }
            reaOpen.clear()
        } else {
            closeTokenClients()
        }
        val socket = server
        if (holders.isEmpty() && socket != null) {
            server = null
            runCatching { socket.close() }
            open.toList().forEach { runCatching { it.close() } }
            open.clear()
            tokenOpen.clear()
            reaOpen.clear()
            _state.update { it.copy(running = false, connections = 0, cdpClients = 0, error = null, reaOn = false, cdpOn = false, reaEndpoint = null) }
            Log.i(TAG, "stopped")
        } else {
            _state.update { it.copy(reaOn = REA in holders, cdpOn = CdpEndpoint.HOLDER in holders, reaEndpoint = reaUrl(it.port)) }
        }
    }

    private fun reaUrl(port: Int): String? = reaToken?.takeIf { REA in holders }?.let { "ws://127.0.0.1:$port/devtools/browser/$it" }

    fun closeTokenClients() {
        tokenOpen.toList().forEach { runCatching { it.close() } }
        tokenOpen.clear()
    }

    val isRunning: Boolean get() = server != null

    fun hasDevTools(tabId: String): Boolean = tabSockets[tabId]?.isNotEmpty() == true || CdpBrowserMux.isAttached(tabId)

    fun releaseTab(tabId: String) {
        tabSockets.remove(tabId)?.toList()?.forEach { runCatching { it.close() } }
        CdpBrowserMux.releaseTab(tabId)
    }

    private fun activity(text: String) = _state.update { it.copy(requests = it.requests + 1, lastActivity = text) }

    // ---------------- HTTP ----------------

    private class Request(val method: String, val path: String, val headers: Map<String, String>, val head: String)

    private fun handle(client: Socket) {
        open.add(client)
        try {
            client.soTimeout = 15_000
            val input = client.getInputStream()
            val out = client.getOutputStream()
            val request = readRequest(input) ?: return
            val host = request.headers["host"].orEmpty()
            if (request.headers.containsKey("origin") || !isLoopbackHost(host)) {
                respond(out, 403, JSONObject().put("error", "Only local DevTools clients (REA, Playwright, Puppeteer) may use this endpoint."))
                return
            }
            var path = request.path.substringBefore('?')
            val query = request.path.substringAfter('?', "")
            var token: String? = null
            TOKEN_PATH.matchEntire(path)?.let { token = it.groupValues[1]; path = it.groupValues[2].ifEmpty { "/" } }
            if (token == null) REA_PATH.matchEntire(path)?.let { token = it.groupValues[1]; path = "/devtools/browser" }
            if (token == null) token = query.split('&').firstOrNull { it.startsWith("token=") }?.substringAfter('=')
            if (token == null) token = request.headers["authorization"]?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
            val given = token
            val kind = when {
                given == null -> {
                    respond(out, 401, JSONObject().put("error", "This endpoint needs a token. Playwright, Puppeteer: copy the endpoint URL from " +
                        "Aura AI's browser ⋮ menu → Automation endpoint. REA: agents get its endpoint from the browser tool browser_rea_connect."))
                    return
                }
                CdpEndpoint.tokenMatches(given) -> CdpEndpoint.HOLDER
                reaTokenMatches(given) -> REA
                else -> {
                    respond(out, 401, JSONObject().put("error", "Wrong or old token. Playwright, Puppeteer: copy the endpoint again (browser ⋮ menu → " +
                        "Automation endpoint). REA: call browser_rea_connect again, its endpoint changes each time it is switched on."))
                    return
                }
            }
            val owned = if (kind == REA) reaOpen else tokenOpen
            owned.add(client)
            if (kind == REA) {
                lastUse = android.os.SystemClock.elapsedRealtime()
                _state.update { it.copy(connections = it.connections + 1) }
            }
            try {
                handleToken(client, request, path, query, host, out, given, owned)
            } finally {
                owned.remove(client)
                if (kind == REA) {
                    lastUse = android.os.SystemClock.elapsedRealtime()
                    _state.update { it.copy(connections = (it.connections - 1).coerceAtLeast(0)) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "request failed: ${e.message}")
        } finally {
            open.remove(client)
            runCatching { client.close() }
        }
    }

    private val TOKEN_PATH = Regex("^/([0-9a-f]{32})(/.*)?$")
    private val REA_PATH = Regex("^/devtools/browser/([0-9a-f]{32})$")

    @Volatile private var reaToken: String? = null

    private fun reaTokenMatches(candidate: String): Boolean {
        val current = reaToken ?: return false
        return REA in holders && MessageDigest.isEqual(candidate.toByteArray(Charsets.UTF_8), current.toByteArray(Charsets.UTF_8))
    }

    private fun newReaToken(): String {
        val bytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private inline fun <T> tokenUse(block: () -> T): T {
        if (tokenUsers.incrementAndGet() == 1) WebDebug.hold("cdp-endpoint")
        _state.update { it.copy(cdpClients = tokenUsers.get()) }
        try {
            return block()
        } finally {
            if (tokenUsers.decrementAndGet() == 0) WebDebug.drop("cdp-endpoint")
            _state.update { it.copy(cdpClients = tokenUsers.get().coerceAtLeast(0)) }
        }
    }

    private fun ensureDevTools(): Boolean {
        for (attempt in 0 until 40) {
            val ok = runCatching { connectDevTools().close() }.isSuccess
            if (ok) return true
            if (attempt == 5) runCatching {
                runBlocking {
                    withContext(Dispatchers.Main) {
                        val manager = BrowserSessionManager.instance
                        if (manager.tabs.none { it.webView != null }) {
                            val tab = manager.getActiveTab() ?: manager.addNewTab(activate = false)
                            manager.ensureWebViewAttached(appContext, tab, isDark = true)
                        }
                    }
                }
            }
            Thread.sleep(100)
        }
        return false
    }

    private fun handleToken(
        client: Socket, request: Request, path: String, query: String, host: String, out: OutputStream, token: String,
        owned: MutableSet<java.io.Closeable>
    ) = tokenUse {
        val upgrade = request.headers["upgrade"]?.equals("websocket", ignoreCase = true) == true
        val prefix = "/$token"
        if (!ensureDevTools()) {
            respond(out, 503, JSONObject().put("error", "Aura AI's browser DevTools did not start. Open the browser once and try again."))
            return@tokenUse
        }
        when {
            upgrade && (path == "/devtools/browser" || path.startsWith("/devtools/browser/")) -> {
                val key = request.headers["sec-websocket-key"]
                if (key.isNullOrBlank()) {
                    respond(out, 400, JSONObject().put("error", "Not a WebSocket request"))
                    return@tokenUse
                }
                client.soTimeout = 0
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: ${Ws.acceptKey(key)}\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                out.flush()
                activity("A DevTools script connected")
                CdpBrowserMux(appContext, client, client.getInputStream(), out,
                    { JSONObject(String(upstreamGet("/json/version", host), Charsets.UTF_8)) }, ::activity).run()
            }
            upgrade && path.startsWith("/devtools/page/") -> pipePage(client, request, path.removePrefix("/devtools/page/"), owned)
            request.method != "GET" && request.method != "PUT" -> respond(out, 405, JSONObject().put("error", "Method not allowed"))
            path == "/json/version" || path == "/json/version/" -> {
                val version = JSONObject(String(upstreamGet("/json/version", host), Charsets.UTF_8))
                version.put("webSocketDebuggerUrl", "ws://$host$prefix/devtools/browser")
                respond(out, 200, version)
            }
            path == "/json" || path == "/json/" || path == "/json/list" || path == "/json/list/" -> respond(out, 200, tokenTargets(host, prefix))
            path == "/json/protocol" || path == "/json/protocol/" -> respondRaw(out, upstreamGet("/json/protocol", host))
            path == "/json/new" || path == "/json/new/" -> {
                val url = java.net.URLDecoder.decode(query, "UTF-8").ifBlank { "about:blank" }
                activity("New tab: $url")
                val target = runBlocking {
                    val tab = CdpTabs.create(appContext, activate = true)
                    val id = withTimeoutOrNull(10_000) { CdpTabs.targetId(tab, emptySet()) }
                    if (id != null && url != "about:blank") CdpTabs.navigate(appContext, tab, url)
                    id
                }
                val entry = target?.let { id -> tokenTargets(host, prefix).let { list -> (0 until list.length()).map { list.getJSONObject(it) } }.firstOrNull { it.optString("id") == id } }
                if (entry != null) respond(out, 200, entry) else respond(out, 500, JSONObject().put("error", "The new tab did not show up in DevTools"))
            }
            path.startsWith("/json/close/") || path.startsWith("/json/activate/") -> {
                val id = path.substringAfterLast('/')
                val tab = runBlocking { browserTargets() }[id]
                if (tab == null) {
                    respond(out, 404, JSONObject().put("error", "No such target id: $id"))
                } else if (path.startsWith("/json/close/")) {
                    runBlocking { CdpTabs.close(tab) }
                    respondText(out, "Target is closing")
                } else {
                    runBlocking { CdpTabs.activate(tab) }
                    respondText(out, "Target activated")
                }
            }
            else -> respond(out, 404, JSONObject().put("error", "Not available on Aura AI's DevTools endpoint: $path"))
        }
    }

    private fun tokenTargets(host: String, prefix: String): JSONArray {
        val all = JSONArray(String(upstreamGet("/json/list", host), Charsets.UTF_8))
        val allowed = runBlocking { browserTargets() }.keys
        val list = JSONArray()
        for (i in 0 until all.length()) {
            val t = all.optJSONObject(i) ?: continue
            if (t.optString("id") !in allowed) continue
            t.remove("devtoolsFrontendUrl")
            t.put("webSocketDebuggerUrl", "ws://$host$prefix/devtools/page/${t.optString("id")}")
            list.put(t)
        }
        return list
    }

    private fun isLoopbackHost(host: String): Boolean {
        val name = if (host.startsWith("[")) host.substringBefore(']') + "]" else host.substringBefore(':')
        return name == "127.0.0.1" || name == "localhost" || name == "[::1]"
    }

    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else throw EOFException("connection closed in the request head")
            buf.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) return buf.toString("ISO-8859-1")
            if (buf.size() > 32 * 1024) throw IOException("request head too large")
        }
    }

    private fun readRequest(input: InputStream): Request? {
        val head = readHead(input) ?: return null
        val lines = head.split("\r\n")
        val parts = lines.first().split(' ')
        if (parts.size < 2) return null
        val headers = lines.drop(1).mapNotNull { line ->
            line.indexOf(':').takeIf { it > 0 }?.let { line.substring(0, it).trim().lowercase() to line.substring(it + 1).trim() }
        }.toMap()
        return Request(parts[0], parts[1], headers, head)
    }

    private fun respondRaw(out: OutputStream, bytes: ByteArray, type: String = "application/json; charset=UTF-8") {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    private fun respondText(out: OutputStream, text: String) = respondRaw(out, text.toByteArray(Charsets.UTF_8), "text/plain; charset=UTF-8")

    private fun respond(out: OutputStream, status: Int, body: Any) {
        val bytes = (if (body is JSONObject) body.toString(1) else (body as JSONArray).toString(1)).toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"
            503 -> "Service Unavailable"; else -> "Error"
        }
        out.write(
            ("HTTP/1.1 $status $reason\r\nContent-Type: application/json; charset=UTF-8\r\nContent-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
        )
        out.write(bytes)
        out.flush()
    }

    private fun connectDevTools(): LocalSocket = LocalSocket().apply {
        connect(LocalSocketAddress(CdpSession.socketName(), LocalSocketAddress.Namespace.ABSTRACT))
    }

    private fun upstreamGet(path: String, host: String): ByteArray {
        val socket = connectDevTools()
        try {
            socket.soTimeout = 10_000
            socket.outputStream.write("GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            socket.outputStream.flush()
            val input = socket.inputStream
            val head = readHead(input) ?: throw EOFException("DevTools closed the connection")
            if (!head.startsWith("HTTP/1.1 200")) throw IOException("DevTools answered ${head.lineSequence().first()}")
            val length = head.lineSequence().firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toIntOrNull()
            return if (length != null) readExactly(input, length) else input.readBytes()
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readExactly(input: InputStream, size: Int): ByteArray {
        val out = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(out, read, size - read)
            if (n < 0) throw EOFException("connection closed")
            read += n
        }
        return out
    }

    private suspend fun browserTargets(): Map<String, BrowserTabSession> {
        val manager = BrowserSessionManager.instance
        val tabs = withContext(Dispatchers.Main) {
            val active = manager.getActiveTab()?.id
            manager.tabs.filter { it.webView != null }.sortedBy { if (it.id == active) 0 else 1 }
        }
        val result = LinkedHashMap<String, BrowserTabSession>()
        for (tab in tabs) {
            if (BrowserIdentity.isGoogleSignInUrl(tab.url)) continue
            val session = withTimeoutOrNull(15_000) { BrowserCdp.session(tab) } ?: continue
            result[session.targetId] = tab
        }
        return result
    }

    private class Frame(val fin: Boolean, val opcode: Int, val masked: Boolean, val length: Long, val mask: ByteArray?, val raw: ByteArray)

    private fun readFrame(input: InputStream): Frame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) throw EOFException("connection closed in a frame header")
        val raw = ByteArrayOutputStream()
        raw.write(b0); raw.write(b1)
        var length = (b1 and 0x7f).toLong()
        if (length == 126L) {
            val ext = readExactly(input, 2); raw.write(ext)
            length = ((ext[0].toInt() and 0xff) shl 8 or (ext[1].toInt() and 0xff)).toLong()
        } else if (length == 127L) {
            val ext = readExactly(input, 8); raw.write(ext)
            length = 0
            for (b in ext) length = (length shl 8) or (b.toLong() and 0xff)
        }
        val masked = b1 and 0x80 != 0
        val mask = if (masked) readExactly(input, 4).also { raw.write(it) } else null
        return Frame(b0 and 0x80 != 0, b0 and 0x0f, masked, length, mask, raw.toByteArray())
    }

    private fun copy(input: InputStream, out: OutputStream, count: Long) {
        val buf = ByteArray(64 * 1024)
        var left = count
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw EOFException("connection closed in a frame")
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun skip(input: InputStream, count: Long) {
        val buf = ByteArray(64 * 1024)
        var left = count
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw EOFException("connection closed in a frame")
            left -= n
        }
    }

    private fun textFrame(text: String): ByteArray {
        val payload = text.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(payload.size + 10)
        out.write(0x81)
        when {
            payload.size < 126 -> out.write(payload.size)
            payload.size <= 0xffff -> { out.write(126); out.write(payload.size shr 8); out.write(payload.size and 0xff) }
            else -> { out.write(127); for (i in 7 downTo 0) out.write(((payload.size.toLong() shr (8 * i)) and 0xff).toInt()) }
        }
        out.write(payload)
        return out.toByteArray()
    }

    private class Pending(val state: AtomicInteger = AtomicInteger(0))

    private fun pipePage(client: Socket, request: Request, targetId: String, owned: MutableSet<java.io.Closeable>) {
        val tab = runBlocking { browserTargets() }[targetId]
        val out = client.getOutputStream()
        if (tab == null) {
            respond(out, 403, JSONObject().put("error", "Not a browser tab: only Aura AI's browser tabs are shown."))
            return
        }
        val lines = request.head.split("\r\n")
        val head = (listOf("GET /devtools/page/$targetId HTTP/1.1") + lines.drop(1).filterNot {
            it.startsWith("Sec-WebSocket-Extensions:", ignoreCase = true) || it.startsWith("Authorization:", ignoreCase = true)
        }).joinToString("\r\n")
        val upstream = connectDevTools()
        open.add(upstream)
        owned.add(upstream)
        tabSockets.getOrPut(tab.id) { Collections.newSetFromMap(ConcurrentHashMap()) }.add(upstream)
        activity("Script attached to ${tab.url.ifBlank { tab.title }}")
        try {
            client.soTimeout = 0
            val upIn = upstream.inputStream
            val upOut = upstream.outputStream
            upOut.write(head.toByteArray(Charsets.ISO_8859_1)); upOut.flush()
            val reply = readHead(upIn) ?: throw EOFException("DevTools closed the connection")
            out.write(reply.toByteArray(Charsets.ISO_8859_1)); out.flush()
            if (!reply.startsWith("HTTP/1.1 101")) return

            val clientIn = client.getInputStream()
            val clientLock = Any()
            val pending = ConcurrentHashMap<Int, Pending>()
            fun send(bytes: ByteArray) = synchronized(clientLock) { out.write(bytes); out.flush() }

            fun answerWithDrawing(id: Int) = scope.launch {
                val response = runCatching { JSONObject().put("id", id).put("result", JSONObject().put("data", drawTab(tab))) }
                    .getOrElse { JSONObject().put("id", id).put("error", JSONObject().put("code", -32000).put("message", "Could not draw the tab: ${it.message}")) }
                runCatching { send(textFrame(response.toString())) }
            }

            val down = thread(name = "rea-web-down", isDaemon = true) {
                try {
                    while (true) {
                        val f = readFrame(upIn) ?: break
                        if (f.opcode == 1 && pending.isNotEmpty() && f.length > 0) {
                            val prefix = readExactly(upIn, minOf(f.length, 48L).toInt())
                            val id = Regex("^\\{\"id\":(\\d+)").find(String(prefix, Charsets.ISO_8859_1))?.groupValues?.get(1)?.toIntOrNull()
                            val wait = id?.let { pending[it] }
                            if (wait != null && !wait.state.compareAndSet(0, 1)) {
                                pending.remove(id)
                                skip(upIn, f.length - prefix.size)
                                continue
                            }
                            if (wait != null) pending.remove(id)
                            synchronized(clientLock) { out.write(f.raw); out.write(prefix); copy(upIn, out, f.length - prefix.size); out.flush() }
                        } else {
                            synchronized(clientLock) { out.write(f.raw); copy(upIn, out, f.length); out.flush() }
                        }
                        if (f.opcode == 8) break
                    }
                } catch (_: IOException) {
                } finally {
                    runCatching { client.shutdownInput() }
                    runCatching { client.close() }
                }
            }

            try {
                while (true) {
                    val f = readFrame(clientIn) ?: break
                    if (BrowserIdentity.isGoogleSignInUrl(tab.url)) break
                    if (f.opcode == 1 && f.fin && f.length <= INSPECT_LIMIT) {
                        val payload = readExactly(clientIn, f.length.toInt())
                        val text = ByteArray(payload.size) { i -> if (f.mask != null) (payload[i].toInt() xor f.mask[i % 4].toInt()).toByte() else payload[i] }
                        val message = runCatching { JSONObject(String(text, Charsets.UTF_8)) }.getOrNull()
                        if (message?.optString("method") == "Page.captureScreenshot" && message.has("id")) {
                            val id = message.getInt("id")
                            activity("Screenshot of ${tab.url.ifBlank { tab.title }}")
                            if (!tab.isOnScreen) {
                                answerWithDrawing(id)
                                continue
                            }
                            val wait = Pending()
                            pending[id] = wait
                            scope.launch {
                                kotlinx.coroutines.delay(SCREENSHOT_WAIT_MS)
                                if (wait.state.compareAndSet(0, 2)) answerWithDrawing(id)
                            }
                        }
                        upOut.write(f.raw); upOut.write(payload); upOut.flush()
                    } else {
                        upOut.write(f.raw); copy(clientIn, upOut, f.length); upOut.flush()
                    }
                    if (f.opcode == 8) break
                }
            } catch (_: IOException) {
            }
            runCatching { upstream.shutdownOutput() }
            down.join(5000)
        } catch (e: Exception) {
            Log.w(TAG, "page connection failed: ${e.message}")
        } finally {
            open.remove(upstream)
            owned.remove(upstream)
            tabSockets[tab.id]?.remove(upstream)
            runCatching { upstream.close() }
            scope.launch {
                runCatching {
                    BrowserCdp.session(tab)?.send("Emulation.setFocusEmulationEnabled", JSONObject().put("enabled", true), 5000)
                }
            }
        }
    }

    private suspend fun drawTab(tab: BrowserTabSession): String {
        val bitmap = BrowserSessionManager.instance.captureScreenshot(tab.id, false, 100).getOrThrow()
        return withContext(Dispatchers.Default) {
            try {
                val png = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)
                Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP)
            } finally {
                bitmap.recycle()
            }
        }
    }
}
