package com.example.gemini.ui.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.webkit.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.gemini.data.media.YouTubeMediaSessionManager
import com.example.gemini.ui.browser.mcp.BrowserAgentIndicator
import com.example.gemini.ui.browser.mcp.BrowserAgentLock
import com.example.gemini.ui.browser.mcp.BrowserCdp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import kotlin.coroutines.resume

/**
 * Diagnostic Console Log entry captured from a live WebView tab.
 */
data class BrowserConsoleMessage(
    val timestamp: Long = System.currentTimeMillis(),
    val level: String, // "DEBUG", "LOG", "INFO", "WARN", "ERROR"
    val message: String,
    val sourceId: String = "",
    val lineNumber: Int = 0
) {
    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("timestamp", timestamp)
        put("level", level)
        put("message", message)
        put("sourceId", sourceId)
        put("lineNumber", lineNumber)
    }
}

/**
 * Diagnostic Network/Navigation Error entry captured from WebViewClient.
 */
data class BrowserNetworkError(
    val timestamp: Long = System.currentTimeMillis(),
    val url: String,
    val errorCode: Int = 0,
    val description: String,
    val isMainFrame: Boolean = true
) {
    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("timestamp", timestamp)
        put("url", url)
        put("errorCode", errorCode)
        put("description", description)
        put("isMainFrame", isMainFrame)
    }
}

/**
 * A JavaScript alert, confirm, prompt or "leave page?" the page is waiting on. The page (and, since tabs share one
 * renderer, every page) is paused until it is answered, by the user's card or browser_handle_dialog.
 */
class BrowserJsDialog(
    val type: String,
    val message: String,
    val defaultText: String,
    val url: String,
    private val result: android.webkit.JsResult
) {
    @Volatile private var answered = false

    /** Answers on the main thread; [text] is the prompt's reply. */
    fun answer(accept: Boolean, text: String? = null) {
        if (answered) return
        answered = true
        when {
            accept && result is android.webkit.JsPromptResult -> result.confirm(text ?: defaultText)
            accept -> result.confirm()
            else -> result.cancel()
        }
    }
}

/**
 * Model representing a persistent browser tab.
 */
class BrowserTabSession(
    val id: String = java.util.UUID.randomUUID().toString(),
    initialUrl: String = "",
    initialTitle: String = "New Tab"
) {
    var url by mutableStateOf(initialUrl)
    var title by mutableStateOf(initialTitle)
    var isLoading by mutableStateOf(false)
    var progress by mutableStateOf(0)
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    var scrollY by mutableStateOf(0)
    var webView: WebView? = null
    var isBackgroundActive by mutableStateOf(true)
    var lastError by mutableStateOf<BrowserNetworkError?>(null)
    var isStalled by mutableStateOf(false)
    var isDevToolsEnabled by mutableStateOf(false)
    var isDesktopMode by mutableStateOf(false)
    var isIncognito by mutableStateOf(false)
    var previewBitmap by mutableStateOf<Bitmap?>(null)

    // AI automation (Flow): lock requested by the model, AI currently working, temporary user unlock,
    // and whether the tab is what the user is looking at right now
    var aiLocked by mutableStateOf(false)
    var aiBusy by mutableStateOf(false)
    var userUnlocked by mutableStateOf(false)
    // Preserves playing media across BrowserScreen <-> FloatingBrowserOverlay WebView reparenting
    @Volatile var mediaWasPlayingBeforeReparent: Boolean = false
    @Volatile var reparentResumeUntilMs: Long = 0L

    var isOnScreen by mutableStateOf(false)

    // Browser MCP: keyboard/zoom lock while an agent acts (short, automatic), the agent's explicit lock (browser_lock,
    // until unlocked), and a page dialog waiting for an answer
    var agentInputLock by mutableStateOf(false)
    var agentLocked by mutableStateOf(false)
    /** The agent lock pinned the page zoom (only while agent-locked). */
    var agentZoomPinned = false
    var pendingDialog by mutableStateOf<BrowserJsDialog?>(null)
    var textZoomPercent by mutableStateOf(BrowserFeatureHelpers.DEFAULT_TEXT_ZOOM)
    var findQuery by mutableStateOf("")
    var findMatchCount by mutableStateOf(0)
    var findActiveIndex by mutableStateOf(0)
    var findBarVisible by mutableStateOf(false)

    /** What the agent asked this tab not to load ([ResourceBlocker] bitmask). Zero means everything loads. */
    @Volatile var blockMask: Int = 0
    val blockedCount = java.util.concurrent.atomic.AtomicInteger()

    /** The tab whose page opened this one (window.open / target=_blank), for DevTools clients' popup events. */
    @Volatile var openerTabId: String? = null

    /** True while the user must not interact with the page (overlay shown, keyboard kept away). */
    val blocksUserInput: Boolean
        get() = aiBusy || (aiLocked && !userUnlocked)

    // Circular buffers for real-time telemetry (capped to 300 entries each)
    val consoleLogs = ConcurrentLinkedDeque<BrowserConsoleMessage>()
    val networkErrors = ConcurrentLinkedDeque<BrowserNetworkError>()

    private var stallWatchdogRunnable: Runnable? = null

    fun capturePreview() {
        val wv = webView ?: return
        try {
            val w = wv.width
            val h = wv.height
            if (w > 0 && h > 0) {
                val scale = 0.4f
                val scaledW = (w * scale).toInt().coerceAtLeast(1)
                val scaledH = (h * scale).toInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(scaledW, scaledH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.scale(scale, scale)
                wv.draw(canvas)
                previewBitmap = bitmap
            }
        } catch (e: Throwable) {
            Log.d("BrowserTabSession", "capturePreview skipped: ${e.message}")
        }
    }

    fun startLoadingWatchdog(handler: Handler, timeoutMs: Long = 15000L) {
        cancelLoadingWatchdog(handler)
        isStalled = false
        val r = Runnable {
            if (isLoading) {
                isStalled = true
                if (lastError == null) {
                    lastError = BrowserNetworkError(
                        url = url,
                        errorCode = -1001,
                        description = "Page load timed out (took longer than ${timeoutMs / 1000}s). The web server or host might be unreachable or stalled."
                    )
                }
            }
        }
        stallWatchdogRunnable = r
        handler.postDelayed(r, timeoutMs)
    }

    fun cancelLoadingWatchdog(handler: Handler) {
        stallWatchdogRunnable?.let { handler.removeCallbacks(it) }
        stallWatchdogRunnable = null
    }

    fun clearError() {
        lastError = null
        isStalled = false
    }

    fun stopLoading(handler: Handler? = null) {
        try {
            webView?.stopLoading()
        } catch (_: Throwable) {}
        isLoading = false
        if (handler != null) {
            cancelLoadingWatchdog(handler)
        }
    }

    fun addConsoleLog(msg: BrowserConsoleMessage) {
        if (consoleLogs.size >= 300) consoleLogs.pollFirst()
        consoleLogs.addLast(msg)
    }

    fun addNetworkError(err: BrowserNetworkError) {
        if (networkErrors.size >= 200) networkErrors.pollFirst()
        networkErrors.addLast(err)
    }

    fun clearLogs() {
        consoleLogs.clear()
        networkErrors.clear()
    }

    fun toSummaryJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("url", url)
        put("title", title)
        put("isDesktopMode", isDesktopMode)
        put("viewMode", if (isDesktopMode) "desktop" else "mobile")
        put("isLoading", isLoading)
        put("progress", progress)
        put("canGoBack", canGoBack)
        put("canGoForward", canGoForward)
        put("hasActiveWebView", webView != null)
        put("consoleErrorCount", consoleLogs.count { it.level == "ERROR" })
        put("networkErrorCount", networkErrors.size)
        if (agentLocked) put("lockedByAgent", true)
        if (blockMask != 0) put("blocking", ResourceBlocker.describe(blockMask)).put("blockedRequests", blockedCount.get())
        pendingDialog?.let { put("dialog", JSONObject().put("type", it.type).put("message", it.message.take(300))) }
    }
}

/** Largest total size uploadFiles builds inside the page when no file chooser opens. */
private const val MAX_IN_PAGE_UPLOAD_BYTES = 25L * 1024 * 1024

/**
 * Singleton BrowserSessionManager that maintains persistent browser sessions,
 * offscreen headless rendering for AI inspection, screenshot capture, DOM tree querying,
 * interaction dispatching, and console log aggregation.
 */
class BrowserSessionManager private constructor() {

    companion object {
        private const val TAG = "BrowserSessionManager"
        val instance: BrowserSessionManager by lazy { BrowserSessionManager() }

        private const val MAX_LOGS_PER_QUERY = 150
        private const val DEFAULT_TIMEOUT_MS = 15000L

        /**
         * Injects script to spoof Desktop screen width/height, platform, client hints, and desktop viewport meta tag.
         * This prevents responsive sites (like YouTube, Google, Facebook, Twitter, Reddit) from falling back to mobile.
         * Google sign-in pages are left untouched: their bot checks flag overridden navigator properties.
         */
        fun injectDesktopSpoofing(view: WebView?, url: String? = view?.url) {
            if (BrowserIdentity.isGoogleSignInUrl(url)) return
            val host = runCatching { Uri.parse(url.orEmpty()).host?.lowercase().orEmpty() }.getOrNull().orEmpty()
            // On YouTube, BrowserIdentity already applies real native desktop User-Agent + Sec-CH-UA hints.
            // Monkey-patching navigator.platform / window.screen / userAgentData breaks YouTube's desktop
            // player integrity/MSE checks after ~30-90s with "Something went wrong". Only enforce viewport.
            val isYouTubeHost = host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")
            if (isYouTubeHost) {
                val ytViewportJs = """
                (function(){
                  try {
                    function applyDesktopViewport() {
                      try {
                        if (window.__antigemInputLock) { window.__antigemInputLock.applyViewport(); return; }
                        var meta = document.querySelector('meta[name="viewport"]');
                        if (!meta) {
                          meta = document.createElement('meta');
                          meta.name = 'viewport';
                          (document.head || document.documentElement).appendChild(meta);
                        }
                        meta.setAttribute('content', 'width=1280, minimum-scale=0.1, maximum-scale=5.0, user-scalable=yes');
                      } catch(e) {}
                    }
                    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', applyDesktopViewport);
                    applyDesktopViewport();
                  } catch(e) {}
                })();
                """.trimIndent()
                runCatching { view?.evaluateJavascript(ytViewportJs, null) }
                return
            }
            val fullVersion = BrowserIdentity.chromeFullVersion(WebSettings.getDefaultUserAgent(view?.context ?: return))
            val majorVersion = fullVersion.substringBefore('.')
            // With native client hints, navigator.userAgentData is already the desktop Chrome one
            val spoofUserAgentData = !BrowserIdentity.canSetClientHints()
            val js = """
            (function() {
                try {
                    // 1. Override screen dimensions to full desktop resolution
                    var screenProps = {
                        width: 1920,
                        height: 1080,
                        availWidth: 1920,
                        availHeight: 1040,
                        colorDepth: 24,
                        pixelDepth: 24
                    };
                    for (var p in screenProps) {
                        try {
                            Object.defineProperty(window.screen, p, {
                                get: (function(val) { return function() { return val; }; })(screenProps[p]),
                                configurable: true
                            });
                        } catch(e) {}
                    }

                    // 2. Override navigator platform and touch points
                    try {
                        Object.defineProperty(navigator, 'platform', { get: function() { return 'Linux x86_64'; }, configurable: true });
                    } catch(e) {}
                    try {
                        Object.defineProperty(navigator, 'maxTouchPoints', { get: function() { return 1; }, configurable: true });
                    } catch(e) {}

                    // 3. Override navigator.userAgentData (Chromium Client Hints)
                    try {
                        if ($spoofUserAgentData && navigator.userAgentData) {
                            Object.defineProperty(navigator, 'userAgentData', {
                                get: function() {
                                    return {
                                        mobile: false,
                                        platform: 'Linux',
                                        brands: [
                                            { brand: 'Chromium', version: '$majorVersion' },
                                            { brand: 'Google Chrome', version: '$majorVersion' },
                                            { brand: 'Not;A=Brand', version: '24' }
                                        ],
                                        getHighEntropyValues: function() {
                                            return Promise.resolve({
                                                architecture: 'x86',
                                                bitness: '64',
                                                mobile: false,
                                                model: '',
                                                platform: 'Linux',
                                                platformVersion: '6.8.0',
                                                uaFullVersion: '$fullVersion',
                                                fullVersionList: [
                                                    { brand: 'Chromium', version: '$fullVersion' },
                                                    { brand: 'Google Chrome', version: '$fullVersion' },
                                                    { brand: 'Not;A=Brand', version: '24.0.0.0' }
                                                ]
                                            });
                                        }
                                    };
                                },
                                configurable: true
                            });
                        }
                    } catch(e) {}

                    // 4. Force 1280px desktop viewport width with pinch zoom-in and zoom-out fully enabled
                    function applyDesktopViewport() {
                        try {
                            if (window.__antigemInputLock) {
                                window.__antigemInputLock.applyViewport();
                                return;
                            }
                            var meta = document.querySelector('meta[name="viewport"]');
                            if (!meta) {
                                meta = document.createElement('meta');
                                meta.name = 'viewport';
                                (document.head || document.documentElement).appendChild(meta);
                            }
                            meta.setAttribute('content', 'width=1280, minimum-scale=0.1, maximum-scale=5.0, user-scalable=yes');
                        } catch(e) {}
                    }

                    if (document.readyState === 'loading') {
                        document.addEventListener('DOMContentLoaded', applyDesktopViewport);
                    }
                    applyDesktopViewport();
                } catch(e) {}
            })();
            """.trimIndent()
            try {
                view?.evaluateJavascript(js, null)
            } catch (_: Exception) {}
        }

        /**
         * Formats raw user/agent input into a valid HTTP/HTTPS/File URL or search query.
         * Normalizes YouTube shortcuts to https://m.youtube.com and bare domains to https://
         */
        fun formatUrl(input: String): String {
            val trimmed = input.trim()
            if (trimmed.isBlank()) return ""

            val lower = trimmed.lowercase()
            if (lower == "youtube" || lower == "youtube.com" || lower == "www.youtube.com" || lower == "m.youtube.com" || lower == "yt") {
                return "https://m.youtube.com"
            }
            if (lower.startsWith("youtube.com/") || lower.startsWith("www.youtube.com/") || lower.startsWith("m.youtube.com/")) {
                return "https://$trimmed"
            }
            return com.example.gemini.data.automation.DomainNormalizer.normalizeToUrl(trimmed)
        }
    }

    data class SpeedDialShortcut(
        val id: String = java.util.UUID.randomUUID().toString(),
        val title: String,
        val url: String,
        val iconUrl: String? = null,
        val faviconPath: String? = null
    )

    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    data class TypedHistoryItem(
        val id: String = java.util.UUID.randomUUID().toString(),
        val query: String,
        val url: String,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val defaultShortcuts = listOf(
        SpeedDialShortcut(id = "google", title = "Google", url = "https://www.google.com"),
        SpeedDialShortcut(id = "youtube", title = "YouTube", url = "https://www.youtube.com")
    )

    val shortcuts = mutableStateListOf<SpeedDialShortcut>().apply {
        addAll(defaultShortcuts)
    }

    val typedHistory = mutableStateListOf<TypedHistoryItem>()

    private var shortcutsLoaded = false
    private var historyLoaded = false

    fun loadShortcutsIfNeeded(context: Context) {
        if (shortcutsLoaded) return
        shortcutsLoaded = true
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("antigem_browser_shortcuts", Context.MODE_PRIVATE)
        val json = prefs.getString("shortcuts_json", null) ?: return
        try {
            val arr = JSONArray(json)
            val list = mutableListOf<SpeedDialShortcut>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val u = obj.getString("url")
                val savedPath = obj.optString("faviconPath", "").takeIf { it.isNotBlank() }
                    ?: BrowserFaviconCache.existingLocalPath(appCtx, u)
                list.add(
                    SpeedDialShortcut(
                        id = obj.optString("id", java.util.UUID.randomUUID().toString()),
                        title = obj.getString("title"),
                        url = u,
                        iconUrl = obj.optString("iconUrl", "").takeIf { it.isNotBlank() },
                        faviconPath = savedPath
                    )
                )
            }
            if (list.isNotEmpty()) {
                shortcuts.clear()
                shortcuts.addAll(list)
                list.forEach { sc ->
                    if (sc.faviconPath == null &&
                        !sc.title.equals("google", ignoreCase = true) &&
                        !sc.title.equals("youtube", ignoreCase = true)
                    ) {
                        fetchShortcutFaviconAsync(appCtx, sc.id, sc.url)
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun fetchShortcutFaviconAsync(context: Context, shortcutId: String, url: String) {
        val appCtx = context.applicationContext
        ioScope.launch {
            val cached = BrowserFaviconCache.fetchAndCache(appCtx, url) ?: return@launch
            mainHandler.post {
                val idx = shortcuts.indexOfFirst { it.id == shortcutId }
                if (idx >= 0) {
                    shortcuts[idx] = shortcuts[idx].copy(faviconPath = cached)
                    saveShortcuts(appCtx)
                }
            }
        }
    }

    fun loadHistoryIfNeeded(context: Context) {
        if (historyLoaded) return
        historyLoaded = true
        val prefs = context.applicationContext.getSharedPreferences("antigem_browser_history", Context.MODE_PRIVATE)
        val json = prefs.getString("typed_history_json", null) ?: return
        try {
            val arr = JSONArray(json)
            val list = mutableListOf<TypedHistoryItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    TypedHistoryItem(
                        id = obj.optString("id", java.util.UUID.randomUUID().toString()),
                        query = obj.getString("query"),
                        url = obj.getString("url"),
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis())
                    )
                )
            }
            if (list.isNotEmpty()) {
                typedHistory.clear()
                typedHistory.addAll(list)
            }
        } catch (_: Exception) {}
    }

    fun addHistory(context: Context, query: String, finalUrl: String) {
        val trimmedQuery = query.trim()
        val trimmedUrl = finalUrl.trim()
        if (trimmedQuery.isBlank() || trimmedUrl.isBlank() || trimmedUrl == "about:blank") return

        loadHistoryIfNeeded(context)
        // Remove duplicate if already exists
        typedHistory.removeAll { it.url.equals(trimmedUrl, ignoreCase = true) || it.query.equals(trimmedQuery, ignoreCase = true) }
        typedHistory.add(0, TypedHistoryItem(query = trimmedQuery, url = trimmedUrl))
        // Cap history to 50 most recent items
        while (typedHistory.size > 50) {
            typedHistory.removeAt(typedHistory.lastIndex)
        }
        saveHistory(context)
    }

    fun removeHistory(context: Context, id: String) {
        typedHistory.removeAll { it.id == id }
        saveHistory(context)
    }

    fun clearHistory(context: Context) {
        typedHistory.clear()
        saveHistory(context)
    }

    private fun saveHistory(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences("antigem_browser_history", Context.MODE_PRIVATE)
        try {
            val arr = JSONArray()
            typedHistory.forEach { item ->
                arr.put(JSONObject().apply {
                    put("id", item.id)
                    put("query", item.query)
                    put("url", item.url)
                    put("timestamp", item.timestamp)
                })
            }
            prefs.edit().putString("typed_history_json", arr.toString()).apply()
        } catch (_: Exception) {}
    }

    fun addShortcut(context: Context, title: String, url: String) {
        val appCtx = context.applicationContext
        val formatted = formatUrl(url)
        val localFav = BrowserFaviconCache.existingLocalPath(appCtx, formatted)
        val sc = SpeedDialShortcut(title = title, url = formatted, faviconPath = localFav)
        shortcuts.add(sc)
        saveShortcuts(appCtx)
        if (localFav == null &&
            !title.equals("google", ignoreCase = true) &&
            !title.equals("youtube", ignoreCase = true)
        ) {
            fetchShortcutFaviconAsync(appCtx, sc.id, formatted)
        }
    }

    fun removeShortcut(context: Context, id: String) {
        shortcuts.removeAll { it.id == id }
        saveShortcuts(context)
    }

    private fun saveShortcuts(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences("antigem_browser_shortcuts", Context.MODE_PRIVATE)
        try {
            val arr = JSONArray()
            shortcuts.forEach { sc ->
                arr.put(JSONObject().apply {
                    put("id", sc.id)
                    put("title", sc.title)
                    put("url", sc.url)
                    sc.iconUrl?.let { put("iconUrl", it) }
                    sc.faviconPath?.let { put("faviconPath", it) }
                })
            }
            prefs.edit().putString("shortcuts_json", arr.toString()).commit()
        } catch (_: Exception) {}
    }

    fun markMediaPlayingBeforeReparent(tab: BrowserTabSession?) {
        val t = tab ?: return
        val wv = t.webView ?: return
        if (YouTubeMediaSessionManager.isTrackedBrowserWebView(wv) &&
            YouTubeMediaSessionManager.isCurrentlyPlaying()
        ) {
            t.mediaWasPlayingBeforeReparent = true
            t.reparentResumeUntilMs = System.currentTimeMillis() + 3000L
        }
    }

    fun resumeMediaAfterReparent(tab: BrowserTabSession, wv: WebView) {
        val js = "(function(){try{var v=document.querySelector('#movie_player video,video,audio');if(v&&v.paused&&!v.ended){var p=v.play();if(p&&p.catch)p.catch(function(){});}}catch(e){}})();"
        for (delayMs in longArrayOf(80L, 260L, 600L)) {
            mainHandler.postDelayed({
                if (tab.webView === wv && wv.isAttachedToWindow) {
                    runCatching { wv.onResume() }
                    runCatching { wv.evaluateJavascript(js, null) }
                }
            }, delayMs)
        }
        mainHandler.postDelayed({
            if (System.currentTimeMillis() >= tab.reparentResumeUntilMs) {
                tab.mediaWasPlayingBeforeReparent = false
            }
        }, 3100L)
    }

    fun flushCookies() {
        runCatching { CookieManager.getInstance().flush() }
    }

    fun isMediaKeepAliveUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        return listOf(
            "youtube.com", "youtu.be", "spotify.com", "soundcloud.com", "twitch.tv",
            "vimeo.com", "deezer.com", "music.apple.com", "mixcloud.com", "bandcamp.com",
            "pandora.com", "jiosaavn.com", "gaana.com"
        ).any { host == it || host.endsWith(".$it") }
    }

    class BrowserMediaJsInterface(
        private val tab: BrowserTabSession,
        private val getWebView: () -> WebView?
    ) {
        @JavascriptInterface
        fun onMediaState(
            state: Int,
            title: String?,
            artist: String?,
            artworkUrl: String?,
            url: String?,
            currentTimeMs: Long,
            durationMs: Long
        ) {
            val wv = getWebView() ?: return
            val ctx = wv.context ?: return
            YouTubeMediaSessionManager.onBrowserMediaState(
                context = ctx,
                webView = wv,
                state = state,
                title = title.orEmpty(),
                url = url.orEmpty(),
                currentTimeMs = currentTimeMs,
                durationMs = durationMs,
                tabId = tab.id,
                artist = artist.orEmpty(),
                artworkUrl = artworkUrl.orEmpty()
            )
        }

        @JavascriptInterface
        fun onTimeUpdate(
            currentTimeMs: Long,
            durationMs: Long,
            title: String?,
            artist: String?,
            artworkUrl: String?,
            url: String?
        ) {
            val wv = getWebView() ?: return
            YouTubeMediaSessionManager.onBrowserTimeUpdate(
                currentTimeMs = currentTimeMs,
                durationMs = durationMs,
                webView = wv,
                title = title.orEmpty(),
                artist = artist.orEmpty(),
                artworkUrl = artworkUrl.orEmpty(),
                url = url.orEmpty()
            )
        }
    }

    @Volatile
    private var desiredPlaybackDuckRatio: Float = 1f

    private fun buildDuckApplyJs(ratio: Float): String {
        val r = ratio.coerceIn(0f, 1f)
        return """
            (function(){
              try {
                if (typeof window.__auraApplyDuck !== 'function') {
                  window.__auraDuckState = { ratio: 1, orig: new WeakMap(), timer: null };
                  window.__auraApplyDuck = function(nextRatio){
                    try {
                      var st = window.__auraDuckState || (window.__auraDuckState = { ratio: 1, orig: new WeakMap(), timer: null });
                      var r = Math.max(0, Math.min(1, Number(nextRatio)));
                      if (!isFinite(r)) r = 1;
                      st.ratio = r;
                      function applyAll(){
                        try {
                          var els = document.querySelectorAll('video,audio');
                          for (var i = 0; i < els.length; i++) {
                            var el = els[i];
                            if (!el) continue;
                            if (!st.orig.has(el)) {
                              var cur = Number(el.volume);
                              st.orig.set(el, isFinite(cur) ? cur : 1);
                            }
                            var base = st.orig.get(el);
                            var target = Math.max(0, Math.min(1, base * st.ratio));
                            if (Math.abs(el.volume - target) > 0.005) {
                              el.volume = target;
                            }
                          }
                        } catch(e) {}
                      }
                      applyAll();
                      if (r < 0.999) {
                        if (!st.timer) {
                          st.timer = setInterval(applyAll, 400);
                        }
                      } else {
                        if (st.timer) {
                          clearInterval(st.timer);
                          st.timer = null;
                        }
                        st.orig = new WeakMap();
                      }
                    } catch(e) {}
                  };
                }
                window.__auraApplyDuck($r);
              } catch(e) {}
            })();
        """.trimIndent()
    }

    /**
     * Ducks/restores all in-built browser HTML5 `video,audio` elements without lowering global
     * `STREAM_MUSIC`, keeping Aura's AI voice loud while browser music plays quietly underneath.
     */
    fun setPlaybackDuckRatio(ratio: Float) {
        val clamped = ratio.coerceIn(0f, 1f)
        desiredPlaybackDuckRatio = clamped
        val js = buildDuckApplyJs(clamped)
        mainHandler.post {
            runCatching {
                tabs.toList().mapNotNull { it.webView }.forEach { wv ->
                    runCatching { wv.evaluateJavascript(js, null) }
                }
            }
        }
    }

    private fun injectBackgroundMediaBridge(view: WebView?, url: String?) {
        if (view == null || url.isNullOrBlank() || BrowserIdentity.isGoogleSignInUrl(url)) return
        val js = """
            (function(){
              if(window.__auraMediaHooked)return;
              window.__auraMediaHooked=true;
              try{
                Object.defineProperty(document,'hidden',{get:function(){return false;},configurable:true});
                Object.defineProperty(document,'visibilityState',{get:function(){return 'visible';},configurable:true});
                Object.defineProperty(document,'webkitHidden',{get:function(){return false;},configurable:true});
                document.addEventListener('visibilitychange',function(e){if(document.hidden!==false){e.stopImmediatePropagation();}},true);
              }catch(e){}
              function meta(){
                var t=document.title||'';
                var a='';
                var art='';
                try{
                  var ms=navigator.mediaSession&&navigator.mediaSession.metadata;
                  if(ms){
                    if(ms.title)t=ms.title;
                    if(ms.artist)a=ms.artist;
                    if(ms.artwork&&ms.artwork.length)art=ms.artwork[ms.artwork.length-1].src||'';
                  }
                }catch(e){}
                if(!art){
                  var og=document.querySelector('meta[property="og:image"]');
                  if(og&&og.content)art=og.content;
                }
                return {t:t,a:a,art:art,u:location.href};
              }
              function getEl(){return document.querySelector('#movie_player video,video,audio');}
              function sendState(el,st){
                try{
                  if(!window.AntiGemMedia)return;
                  var m=meta();
                  var cur=el&&isFinite(el.currentTime)?Math.floor(el.currentTime*1000):0;
                  var dur=el&&isFinite(el.duration)&&el.duration>0?Math.floor(el.duration*1000):0;
                  window.AntiGemMedia.onMediaState(st,m.t,m.a,m.art,m.u,cur,dur);
                }catch(e){}
              }
              function hook(el){
                if(!el||el.__auraHooked)return;
                el.__auraHooked=true;
                el.addEventListener('play',function(){sendState(el,1);});
                el.addEventListener('playing',function(){sendState(el,1);});
                el.addEventListener('pause',function(){sendState(el,el.ended?0:2);});
                el.addEventListener('ended',function(){sendState(el,0);});
                el.addEventListener('waiting',function(){sendState(el,3);});
                el.addEventListener('timeupdate',function(){
                  try{
                    if(!window.AntiGemMedia||el.paused)return;
                    var m=meta();
                    var cur=isFinite(el.currentTime)?Math.floor(el.currentTime*1000):0;
                    var dur=isFinite(el.duration)&&el.duration>0?Math.floor(el.duration*1000):0;
                    window.AntiGemMedia.onTimeUpdate(cur,dur,m.t,m.a,m.art,m.u);
                  }catch(e){}
                });
              }
              function scan(){document.querySelectorAll('video,audio').forEach(hook);}
              window.__auraScanMedia=scan;
              scan();
              setInterval(scan,2500);
              function currentVid(){
                try{return new URL(location.href).searchParams.get('v')||'';}catch(e){return '';}
              }
              function clickWatchLink(excludeId){
                var sels=[
                  'ytm-compact-video-renderer a[href*="/watch?v="]',
                  'ytm-video-with-context-renderer a[href*="/watch?v="]',
                  'ytd-compact-video-renderer a[href*="/watch?v="]',
                  'ytm-playlist-panel-video-renderer a[href*="/watch?v="]',
                  'a.media-item-thumbnail-container[href*="/watch?v="]',
                  'a[href*="/watch?v="]'
                ];
                for(var s=0;s<sels.length;s++){
                  var links=document.querySelectorAll(sels[s]);
                  for(var i=0;i<links.length;i++){
                    var a=links[i];
                    var href=a.getAttribute('href')||'';
                    var m=href.match(/[?&]v=([a-zA-Z0-9_-]{11})/);
                    if(!m)continue;
                    if(excludeId&&m[1]===excludeId)continue;
                    try{a.click();}catch(e){location.href=a.href;}
                    return 'ok:up_next:'+m[1];
                  }
                }
                return null;
              }
              window.__auraMediaControl=function(act,arg){
                scan();
                var el=getEl();
                var mp=document.getElementById('movie_player');
                if(act==='play'){
                  if(el&&el.ended)el.currentTime=0;
                  if(mp&&typeof mp.playVideo==='function'){mp.playVideo();return 'ok:play_video';}
                  if(el){el.muted=false;var p=el.play();if(p&&p.catch)p.catch(function(){});return 'ok:play_el';}
                  return 'none';
                }else if(act==='pause'){
                  if(mp&&typeof mp.pauseVideo==='function')mp.pauseVideo();
                  document.querySelectorAll('video,audio').forEach(function(m){try{m.pause();}catch(e){}});
                  return 'ok:pause';
                }else if(act==='next'){
                  var prevId=currentVid();
                  if(location.pathname.indexOf('/shorts')===0){
                    var sn=document.querySelector('button[aria-label*="Next video" i],#navigation-button-down button');
                    if(sn){sn.click();return 'ok:next_short';}
                    window.scrollBy(0,window.innerHeight);return 'ok:scroll_short';
                  }
                  if(mp&&typeof mp.nextVideo==='function'){
                    try{mp.nextVideo();return 'ok:next_video';}catch(e){}
                  }
                  var b=document.querySelector('.ytp-next-button,.next-button,ytmusic-player-bar .next-button,button[aria-label*="Next video" i],button[aria-label*="Next track" i],button[aria-label*="Next" i],a[aria-label*="Next" i]');
                  if(b&&!b.disabled){b.click();return 'ok:clicked_next';}
                  var up=clickWatchLink(prevId);
                  if(up)return up;
                  return 'none';
                }else if(act==='previous'){
                  if(location.pathname.indexOf('/shorts')===0){
                    var sp=document.querySelector('button[aria-label*="Previous video" i],#navigation-button-up button');
                    if(sp){sp.click();return 'ok:prev_short';}
                  }
                  if(mp&&typeof mp.previousVideo==='function'){
                    try{mp.previousVideo();return 'ok:prev_video';}catch(e){}
                  }
                  var pb=document.querySelector('.ytp-prev-button,.previous-button,ytmusic-player-bar .previous-button,button[aria-label*="Previous video" i],button[aria-label*="Previous track" i],button[aria-label*="Previous" i],a[aria-label*="Previous" i]');
                  if(pb&&!pb.disabled){pb.click();return 'ok:clicked_prev';}
                  if(history.length>1&&document.referrer&&document.referrer.indexOf('/watch')!==-1){
                    history.back();return 'ok:history_back';
                  }
                  if(el){el.currentTime=0;return 'ok:restarted';}
                  return 'none';
                }else if(act==='seek'){
                  var sec=Number(arg);
                  if(isFinite(sec)&&sec>=0){
                    if(mp&&typeof mp.seekTo==='function'){mp.seekTo(sec,true);return 'ok:seek_mp';}
                    if(el){el.currentTime=sec;return 'ok:seek_el';}
                  }
                  return 'none';
                }
                return 'none';
              };
            })();
        """.trimIndent()
        runCatching { view.evaluateJavascript(js, null) }
        runCatching { view.evaluateJavascript(buildDuckApplyJs(desiredPlaybackDuckRatio), null) }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private data class AutomationInputState(
        val view: WebView,
        val focusable: Boolean,
        val focusableInTouchMode: Boolean,
        val supportZoom: Boolean,
        val builtInZoomControls: Boolean,
        val windowKey: Int?,
        val windowRef: java.lang.ref.WeakReference<android.view.Window>?
    )

    private val automationInputStates = mutableMapOf<String, AutomationInputState>()
    private val sharedWindowLockTracker = SharedWindowLockTracker()

    val bookmarks = mutableStateListOf<BrowserBookmark>()
    private var bookmarksLoaded = false

    val visitedHistory = mutableStateListOf<BrowserVisitedHistoryItem>()
    private var visitedHistoryLoaded = false

    val downloads = mutableStateListOf<BrowserDownloadItem>()

    @Volatile
    var userFileChooserRequester: ((WebChromeClient.FileChooserParams?, ValueCallback<Array<Uri>>) -> Boolean)? = null

    @Volatile
    var onWebViewLongPressLink: ((tab: BrowserTabSession, hitTestType: Int, url: String) -> Unit)? = null

    val tabs = mutableStateListOf<BrowserTabSession>().apply {
        add(BrowserTabSession(initialUrl = "", initialTitle = "New Tab"))
    }

    var activeTabId by mutableStateOf<String?>(tabs.firstOrNull()?.id)

    var customView by mutableStateOf<View?>(null)
        private set
    var customViewCallback: WebChromeClient.CustomViewCallback? = null
        private set

    fun hideCustomView() {
        try {
            customViewCallback?.onCustomViewHidden()
        } catch (_: Exception) {}
        customView = null
        customViewCallback = null
    }

    /**
     * Headless offscreen container to keep WebViews measured and layout-computed
     * even when the browser UI screen is hidden (e.g., user is chatting).
     */
    private var offscreenContainer: ViewGroup? = null
    private var appContext: Context? = null

    /** An automated file pick: the next file chooser [webView] opens receives [files] instead of showing a picker. */
    private class PendingChooser(val webView: WebView, val files: List<Uri>, val result: CompletableDeferred<JSONObject>)

    @Volatile
    private var pendingChooser: PendingChooser? = null

    @Volatile
    private var oAuthTabId: String? = null
    @Volatile
    private var pendingOAuthCallback: ((String) -> Unit)? = null

    /** Optional ActivityResult hook registered by BrowserScreen for camera/mic web permissions. */
    @Volatile
    var runtimePermissionRequester: ((Array<String>, (Map<String, Boolean>) -> Unit) -> Unit)? = null

    fun openOAuthTab(url: String, onCallbackDetected: (String) -> Unit): BrowserTabSession {
        val prevId = oAuthTabId
        if (prevId != null) closeTab(prevId)
        val tab = openUrl(url, newTab = true, desktopMode = false)
        oAuthTabId = tab.id
        pendingOAuthCallback = onCallbackDetected
        return tab
    }

    private fun handleLoopbackOAuthIfNeeded(tab: BrowserTabSession, rawUrl: String?): Boolean {
        val cb = pendingOAuthCallback ?: return false
        if (tab.id != oAuthTabId || rawUrl.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (host != "127.0.0.1" && host != "localhost" && host != "[::1]") return false
        val path = uri.path?.lowercase().orEmpty()
        val isCallback = path.contains("callback") || path.contains("success") ||
            uri.queryParameterNames.any { it == "code" || it == "id_token" }
        if (!isCallback) return false
        pendingOAuthCallback = null
        oAuthTabId = null
        mainHandler.post {
            runCatching { cb(rawUrl) }
            closeTab(tab.id)
        }
        return true
    }

    fun loadBookmarksIfNeeded(context: Context) {
        if (bookmarksLoaded) return
        bookmarksLoaded = true
        val prefs = context.applicationContext.getSharedPreferences("antigem_browser_bookmarks", Context.MODE_PRIVATE)
        val raw = prefs.getString("bookmarks_json", null) ?: return
        try {
            val arr = JSONArray(raw)
            val loaded = mutableListOf<BrowserBookmark>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url")
                if (url.isNotBlank()) {
                    loaded.add(
                        BrowserBookmark(
                            url = url,
                            title = o.optString("title").ifBlank { BrowserFeatureHelpers.deriveReadableTitle(url) },
                            createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis())
                        )
                    )
                }
            }
            bookmarks.clear()
            bookmarks.addAll(loaded)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load bookmarks: ${e.message}")
        }
    }

    private fun saveBookmarks(context: Context? = appContext) {
        val ctx = context?.applicationContext ?: return
        val prefs = ctx.getSharedPreferences("antigem_browser_bookmarks", Context.MODE_PRIVATE)
        val arr = JSONArray()
        bookmarks.forEach { b ->
            arr.put(
                JSONObject()
                    .put("url", b.url)
                    .put("title", b.title)
                    .put("createdAtMs", b.createdAtMs)
            )
        }
        prefs.edit().putString("bookmarks_json", arr.toString()).apply()
    }

    fun isBookmarked(url: String?): Boolean = BrowserFeatureHelpers.isUrlBookmarked(bookmarks, url)

    fun toggleBookmark(url: String, title: String, context: Context? = appContext): Boolean {
        val (updated, added) = BrowserFeatureHelpers.toggleBookmarkInList(bookmarks, url, title)
        bookmarks.clear()
        bookmarks.addAll(updated)
        saveBookmarks(context)
        return added
    }

    fun removeBookmark(url: String, context: Context? = appContext) {
        val target = BrowserFeatureHelpers.normalizeBookmarkUrl(url)
        bookmarks.removeAll { BrowserFeatureHelpers.normalizeBookmarkUrl(it.url).equals(target, ignoreCase = true) }
        saveBookmarks(context)
    }

    fun loadVisitedHistoryIfNeeded(context: Context) {
        if (visitedHistoryLoaded) return
        visitedHistoryLoaded = true
        val prefs = context.applicationContext.getSharedPreferences("antigem_browser_history", Context.MODE_PRIVATE)
        val raw = prefs.getString("history_json", null) ?: return
        try {
            val arr = JSONArray(raw)
            val loaded = mutableListOf<BrowserVisitedHistoryItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url")
                if (BrowserFeatureHelpers.shouldRecordVisitedUrl(url)) {
                    loaded.add(
                        BrowserVisitedHistoryItem(
                            url = url,
                            title = o.optString("title").ifBlank { BrowserFeatureHelpers.deriveReadableTitle(url) },
                            visitedAtMs = o.optLong("visitedAtMs", System.currentTimeMillis())
                        )
                    )
                }
            }
            visitedHistory.clear()
            visitedHistory.addAll(loaded.take(BrowserFeatureHelpers.MAX_VISITED_HISTORY))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load visited history: ${e.message}")
        }
    }

    private fun saveVisitedHistory(context: Context? = appContext) {
        val ctx = context?.applicationContext ?: return
        val prefs = ctx.getSharedPreferences("antigem_browser_history", Context.MODE_PRIVATE)
        val arr = JSONArray()
        visitedHistory.take(BrowserFeatureHelpers.MAX_VISITED_HISTORY).forEach { h ->
            arr.put(
                JSONObject()
                    .put("url", h.url)
                    .put("title", h.title)
                    .put("visitedAtMs", h.visitedAtMs)
            )
        }
        prefs.edit().putString("history_json", arr.toString()).apply()
    }

    fun recordVisitedHistory(url: String?, title: String?, context: Context? = appContext) {
        val clean = url ?: return
        if (!BrowserFeatureHelpers.shouldRecordVisitedUrl(clean)) return
        val updated = BrowserFeatureHelpers.upsertVisitedHistory(visitedHistory, clean, title)
        visitedHistory.clear()
        visitedHistory.addAll(updated)
        saveVisitedHistory(context)
    }

    fun removeVisitedHistoryItem(url: String, context: Context? = appContext) {
        visitedHistory.removeAll { it.url.equals(url.trim(), ignoreCase = true) }
        saveVisitedHistory(context)
    }

    fun clearVisitedHistory(context: Context? = appContext) {
        visitedHistory.clear()
        saveVisitedHistory(context)
    }

    fun setTextZoom(tab: BrowserTabSession, percent: Int) {
        val clamped = BrowserFeatureHelpers.clampTextZoom(percent)
        tab.textZoomPercent = clamped
        mainHandler.post {
            runCatching { tab.webView?.settings?.textZoom = clamped }
        }
    }

    fun findInPage(tab: BrowserTabSession, query: String) {
        tab.findQuery = query
        mainHandler.post {
            val wv = tab.webView ?: return@post
            if (query.isBlank()) {
                wv.clearMatches()
                tab.findMatchCount = 0
                tab.findActiveIndex = 0
            } else {
                wv.findAllAsync(query)
            }
        }
    }

    fun findNextMatch(tab: BrowserTabSession, forward: Boolean) {
        mainHandler.post {
            if (tab.findQuery.isNotBlank()) {
                tab.webView?.findNext(forward)
            }
        }
    }

    fun clearFindInPage(tab: BrowserTabSession) {
        tab.findBarVisible = false
        tab.findQuery = ""
        tab.findMatchCount = 0
        tab.findActiveIndex = 0
        mainHandler.post {
            runCatching { tab.webView?.clearMatches() }
        }
    }

    fun startDownload(
        context: Context,
        url: String,
        userAgent: String? = null,
        contentDisposition: String? = null,
        mimetype: String? = null,
        @Suppress("UNUSED_PARAMETER") contentLength: Long = -1L
    ) {
        val appCtx = context.applicationContext
        val uri = runCatching { Uri.parse(url) }.getOrNull()
        val scheme = uri?.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") {
            android.widget.Toast.makeText(
                appCtx,
                "Cannot download ${scheme.ifBlank { "this" }} link directly",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        val guessedName = runCatching {
            android.webkit.URLUtil.guessFileName(url, contentDisposition, mimetype)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "download"
        val cleanMime = mimetype?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        try {
            val dm = appCtx.getSystemService(Context.DOWNLOAD_SERVICE) as? android.app.DownloadManager
                ?: throw IllegalStateException("DownloadManager unavailable")
            val req = android.app.DownloadManager.Request(uri).apply {
                setTitle(guessedName)
                setDescription(url)
                setMimeType(cleanMime)
                setNotificationVisibility(
                    android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                val hasPublicWrite = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q ||
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        appCtx,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (hasPublicWrite) {
                    setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, guessedName)
                } else {
                    setDestinationInExternalFilesDir(appCtx, android.os.Environment.DIRECTORY_DOWNLOADS, guessedName)
                }
                val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                if (!cookie.isNullOrBlank()) addRequestHeader("Cookie", cookie)
                if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
            }
            val dlId = dm.enqueue(req)
            val entry = BrowserDownloadItem(
                id = "${dlId}_${System.currentTimeMillis()}",
                systemDownloadId = dlId,
                fileName = guessedName,
                url = url,
                mimeType = cleanMime,
                status = "Downloading"
            )
            downloads.add(0, entry)
            while (downloads.size > BrowserFeatureHelpers.MAX_DOWNLOADS) {
                downloads.removeAt(downloads.lastIndex)
            }
            android.widget.Toast.makeText(appCtx, "Downloading $guessedName", android.widget.Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.w(TAG, "Download enqueue failed: ${e.message}")
            downloads.add(
                0,
                BrowserDownloadItem(
                    id = "err_${System.currentTimeMillis()}",
                    systemDownloadId = -1L,
                    fileName = guessedName,
                    url = url,
                    mimeType = cleanMime,
                    status = "Failed"
                )
            )
            android.widget.Toast.makeText(appCtx, "Download failed: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    fun refreshDownloadStatuses(context: Context? = appContext) {
        val ctx = context?.applicationContext ?: return
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? android.app.DownloadManager ?: return
        for (i in downloads.indices) {
            val item = downloads[i]
            if (item.systemDownloadId < 0L) continue
            runCatching {
                val query = android.app.DownloadManager.Query().setFilterById(item.systemDownloadId)
                dm.query(query)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val statusCol = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_STATUS)
                        if (statusCol >= 0) {
                            val label = when (cursor.getInt(statusCol)) {
                                android.app.DownloadManager.STATUS_SUCCESSFUL -> "Completed"
                                android.app.DownloadManager.STATUS_FAILED -> "Failed"
                                android.app.DownloadManager.STATUS_PAUSED -> "Paused"
                                android.app.DownloadManager.STATUS_PENDING -> "Pending"
                                android.app.DownloadManager.STATUS_RUNNING -> "Downloading"
                                else -> item.status
                            }
                            if (label != item.status) {
                                downloads[i] = item.copy(status = label)
                            }
                        }
                    }
                }
            }
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        // Only hold DevTools enabled while plugins, browser_mcp, or REA use it; debug builds keep it on
        if (com.example.gemini.BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        loadShortcutsIfNeeded(context)
        loadBookmarksIfNeeded(context)
        loadVisitedHistoryIfNeeded(context)
        BrowserVpnManager.refresh(context)
        com.example.gemini.ui.browser.mcp.CdpEndpoint.restore(context)
    }

    fun getActiveTab(): BrowserTabSession? {
        return tabs.find { it.id == activeTabId } ?: tabs.firstOrNull()
    }

    fun getTab(tabId: String?): BrowserTabSession? {
        if (tabId.isNullOrBlank()) return getActiveTab()
        return tabs.find { it.id == tabId } ?: getActiveTab()
    }

    fun listTabsJson(): JSONArray {
        val array = JSONArray()
        tabs.forEach { tab ->
            val json = tab.toSummaryJson()
            json.put("isActive", tab.id == activeTabId)
            array.put(json)
        }
        return array
    }

    private val tabHistory = ArrayDeque<String>()

    fun findTabExact(tabId: String?): BrowserTabSession? {
        if (tabId.isNullOrBlank()) return null
        return tabs.firstOrNull { it.id == tabId }
    }

    fun getMainHandler(): Handler = mainHandler

    private fun requiresDesktopUserAgent(url: String): Boolean {
        val lower = url.trim().lowercase()
        return lower.contains("web.whatsapp.com")
    }

    fun addNewTab(url: String = "", title: String = "New Tab", activate: Boolean = true, desktopMode: Boolean? = null, incognito: Boolean = false): BrowserTabSession {
        val formatted = if (url.isNotBlank()) formatUrl(url) else ""
        val effectiveDesktop = desktopMode ?: if (requiresDesktopUserAgent(formatted)) true else null
        val newTab = BrowserTabSession(
            initialUrl = formatted,
            initialTitle = if (formatted.isNotBlank()) formatted else if (incognito) "Incognito Tab" else title
        ).apply {
            isIncognito = incognito
        }
        if (effectiveDesktop != null) {
            newTab.isDesktopMode = effectiveDesktop
        }
        tabs.add(newTab)
        if (activate || activeTabId == null) {
            activeTabId?.let { prevId ->
                tabHistory.remove(prevId)
                tabHistory.addLast(prevId)
            }
            activeTabId = newTab.id
        }
        if (formatted.isNotBlank()) {
            loadUrlInTab(newTab, formatted)
        }
        return newTab
    }

    fun switchTab(tabId: String): Boolean {
        val tab = tabs.find { it.id == tabId } ?: return false
        if (activeTabId != null && activeTabId != tabId) {
            tabHistory.remove(activeTabId)
            tabHistory.addLast(activeTabId!!)
        }
        activeTabId = tab.id
        return true
    }

    fun closeAllTabs() {
        tabHistory.clear()
        mainHandler.post {
            tabs.forEach { tabToRemove ->
                try {
                    setAutomationInput(tabToRemove, false)
                    tabToRemove.webView?.let { wv ->
                        YouTubeMediaSessionManager.onBrowserWebViewClosed(wv)
                        wv.onPause()
                        (wv.parent as? ViewGroup)?.removeView(wv)
                        wv.destroy()
                    }
                    tabToRemove.webView = null
                } catch (e: Exception) {
                    Log.w(TAG, "Error destroying WebView", e)
                }
            }
            flushCookies()
        }
        tabs.clear()
        activeTabId = null
    }

    fun closeTab(tabId: String): Boolean {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index == -1) return false
        val tabToRemove = tabs[index]
        tabHistory.remove(tabId)
        setAutomationInput(tabToRemove, false)
        tabToRemove.pendingDialog?.answer(false)
        tabToRemove.pendingDialog = null
        BrowserCdp.forget(tabId)
        BrowserAgentIndicator.clear(tabId)
        BrowserAgentLock.forget(tabId)
        mainHandler.post {
            try {
                tabToRemove.webView?.let { wv ->
                    YouTubeMediaSessionManager.onBrowserWebViewClosed(wv)
                    if (tabToRemove.isIncognito) {
                        runCatching { wv.clearCache(true); wv.clearHistory(); wv.clearFormData() }
                    }
                    wv.onPause()
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.destroy()
                }
                tabToRemove.webView = null
                if (!tabToRemove.isIncognito) flushCookies()
            } catch (e: Exception) {
                Log.w(TAG, "Error destroying WebView for tab $tabId", e)
            }
        }
        tabs.removeAt(index)

        if (tabs.isEmpty()) {
            activeTabId = null
        } else if (activeTabId == tabId) {
            val prevFromHistory = tabHistory.lastOrNull { prevId -> tabs.any { it.id == prevId } }
            activeTabId = prevFromHistory ?: tabs[(index - 1).coerceAtLeast(0)].id
        }
        return true
    }

    /**
     * Cleanly closes/dismisses the active In-Built Browser view:
     * pauses any playing HTML5 audio/video elements, stops page loading, cancels pending dialogs,
     * exits fullscreen custom views, and pauses WebView timers without closing Aura itself.
     */
    fun closeActiveAndStopMedia() {
        flushCookies()
        mainHandler.post {
            try {
                hideCustomView()
                tabs.forEach { tab ->
                    tab.pendingDialog?.answer(false)
                    tab.pendingDialog = null
                    tab.stopLoading(mainHandler)
                    tab.isOnScreen = false
                    tab.webView?.let { wv ->
                        YouTubeMediaSessionManager.onBrowserWebViewClosed(wv)
                        runCatching {
                            wv.evaluateJavascript(
                                "(function(){try{document.querySelectorAll('video,audio').forEach(function(m){m.pause();});}catch(e){}})();",
                                null
                            )
                        }
                        runCatching { wv.stopLoading() }
                        runCatching { wv.onPause() }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "closeActiveAndStopMedia encountered error: ${e.message}")
            }
        }
    }

    /**
     * Wipes everything a site could use to recognise this browser again: cookies, local/session
     * storage, IndexedDB, service workers, HTTP cache, saved HTTP auth, site permissions, tabs and
     * typed history. Speed-dial shortcuts are kept. Ends with one fresh, empty tab.
     */
    fun clearAllBrowsingData(context: Context, onDone: () -> Unit = {}) {
        mainHandler.post {
            val ctx = context.applicationContext
            tabs.forEach { setAutomationInput(it, false) }
            // HTTP cache is shared by all WebViews, but clearing it needs an instance
            val tabView = tabs.firstNotNullOfOrNull { it.webView }
            val cacheView = tabView ?: WebView(ctx)
            cacheView.clearCache(true)
            if (tabView == null) runCatching { cacheView.destroy() }
            tabs.forEach { tab ->
                tab.webView?.let { wv ->
                    runCatching {
                        wv.stopLoading()
                        wv.clearHistory()
                        wv.clearFormData()
                        wv.clearSslPreferences()
                        (wv.parent as? ViewGroup)?.removeView(wv)
                        wv.destroy()
                    }
                }
                tab.webView = null
            }
            tabs.clear()
            WebStorage.getInstance().deleteAllData()
            GeolocationPermissions.getInstance().clearAll()
            WebViewDatabase.getInstance(ctx).clearHttpAuthUsernamePassword()
            clearHistory(ctx)
            clearVisitedHistory(ctx)
            downloads.clear()
            val cookies = CookieManager.getInstance()
            cookies.removeAllCookies {
                cookies.flush()
                val fresh = BrowserTabSession(initialUrl = "", initialTitle = "New Tab")
                tabs.add(fresh)
                activeTabId = fresh.id
                onDone()
            }
        }
    }

    /**
     * Opens a URL in an existing tab or creates a new tab.
     */
    fun openUrl(url: String, tabId: String? = null, newTab: Boolean = false, desktopMode: Boolean? = null): BrowserTabSession {
        val formatted = formatUrl(url)
        val effectiveDesktop = desktopMode ?: if (requiresDesktopUserAgent(formatted)) true else null
        val targetTab = if (newTab || tabs.isEmpty()) {
            addNewTab(formatted, formatted, activate = true, desktopMode = effectiveDesktop)
        } else {
            val t = getTab(tabId) ?: addNewTab(formatted, formatted, activate = true, desktopMode = effectiveDesktop)
            if (effectiveDesktop != null && t.isDesktopMode != effectiveDesktop) {
                setDesktopMode(t, effectiveDesktop)
            }
            t.url = formatted
            t.title = formatted
            loadUrlInTab(t, formatted)
            t
        }
        return targetTab
    }

    fun reloadTab(tabId: String? = null) {
        val tab = getTab(tabId) ?: return
        mainHandler.post {
            try {
                tab.clearError()
                tab.isLoading = true
                tab.startLoadingWatchdog(mainHandler)
                tab.webView?.reload() ?: run {
                    if (tab.url.isNotBlank()) loadUrlInTab(tab, tab.url)
                }
            } catch (e: Throwable) {
                if (tab.url.isNotBlank()) loadUrlInTab(tab, tab.url)
            }
        }
    }

    fun goBackTab(tabId: String? = null): Boolean {
        val tab = getTab(tabId) ?: return false
        val wv = tab.webView ?: return false
        if (wv.canGoBack()) {
            mainHandler.post { wv.goBack() }
            return true
        }
        return false
    }

    fun goForwardTab(tabId: String? = null): Boolean {
        val tab = getTab(tabId) ?: return false
        val wv = tab.webView ?: return false
        if (wv.canGoForward()) {
            mainHandler.post { wv.goForward() }
            return true
        }
        return false
    }

    fun loadUrlInTab(tab: BrowserTabSession, url: String, context: Context? = null) {
        val ctx = context ?: appContext
        var effectiveUrl = url
        val autoDesktop = requiresDesktopUserAgent(effectiveUrl)
        if (autoDesktop && !tab.isDesktopMode) {
            tab.isDesktopMode = true
        }
        val desktopNow = tab.isDesktopMode
        if (desktopNow) {
            if (effectiveUrl.contains("://m.youtube.com")) {
                effectiveUrl = effectiveUrl.replace("://m.youtube.com", "://www.youtube.com")
                if (!effectiveUrl.contains("app=desktop")) {
                    effectiveUrl += if (effectiveUrl.contains("?")) "&app=desktop" else "?app=desktop"
                }
            } else if (effectiveUrl.contains("://m.facebook.com")) {
                effectiveUrl = effectiveUrl.replace("://m.facebook.com", "://www.facebook.com")
            } else if (effectiveUrl.contains("://mobile.twitter.com")) {
                effectiveUrl = effectiveUrl.replace("://mobile.twitter.com", "://twitter.com")
            } else if (effectiveUrl.contains("://m.wikipedia.org")) {
                effectiveUrl = effectiveUrl.replace("://m.wikipedia.org", "://en.wikipedia.org")
            }
        }
        tab.clearError()
        tab.url = effectiveUrl
        tab.isLoading = true
        tab.startLoadingWatchdog(mainHandler)

        val load: () -> Unit = load@{
            try {
                val effectiveCtx = ctx ?: tab.webView?.context ?: return@load
                var wv = tab.webView
                if (wv == null) {
                    // Create WebView without loading tab.url first to avoid a duplicate loadUrl() cancellation race
                    wv = ensureWebViewAttached(effectiveCtx, tab, isDark = true, loadInitialUrl = false)
                }
                if (desktopNow) {
                    BrowserIdentity.applyTo(wv.settings, wv.context, true)
                    wv.settings.useWideViewPort = true
                    wv.settings.loadWithOverviewMode = true
                    wv.settings.setSupportZoom(true)
                    wv.settings.builtInZoomControls = true
                    wv.settings.displayZoomControls = false
                }

                try {
                    BrowserExtensionManager.instance.loadWithExtensions(tab, wv, effectiveUrl)
                } catch (e: Throwable) {
                    Log.w(TAG, "WebView loadUrl failed on existing instance, recreating WebView...", e)
                    wv = createWebView(effectiveCtx, tab, isDark = true, loadInitialUrl = false)
                    BrowserExtensionManager.instance.loadWithExtensions(tab, wv, effectiveUrl)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Fatal error loading URL: $effectiveUrl", e)
                tab.cancelLoadingWatchdog(mainHandler)
                tab.isLoading = false
                tab.lastError = BrowserNetworkError(
                    url = effectiveUrl,
                    errorCode = -999,
                    description = "Failed to load page: ${e.message ?: "Unknown WebView Error"}"
                )
            }
        }
        if (BrowserIdentity.isGoogleSignInUrl(effectiveUrl) && hasDevTools(tab)) {
            releaseDevTools(tab) { load() }
        } else {
            mainHandler.post { load() }
        }
    }

    /** Whether a DevTools session (the extension host's, browser MCP's, or REA's) may be attached to [tab]. */
    private fun hasDevTools(tab: BrowserTabSession) =
        BrowserExtensionManager.instance.isHostRunning() || BrowserCdp.isAttached(tab.id) ||
            com.example.gemini.data.rea.ReaWebBridge.hasDevTools(tab.id)

    /** Detaches every DevTools session from [tab] (Google sign-in must load without one), then runs [then] on the main thread. */
    private fun releaseDevTools(tab: BrowserTabSession, then: () -> Unit) {
        com.example.gemini.data.rea.ReaWebBridge.releaseTab(tab.id)
        BrowserCdp.releaseThen(tab.id) {
            if (BrowserExtensionManager.instance.isHostRunning()) BrowserExtensionManager.instance.releaseTab(tab, then) else then()
        }
    }

    /** Sets what [tab] does not load ([ResourceBlocker] flags). Main thread; images switch at once, the rest from the next request. */
    fun setResourceBlocking(tab: BrowserTabSession, mask: Int) {
        if (tab.blockMask != mask) tab.blockedCount.set(0)
        tab.blockMask = mask
        tab.webView?.settings?.blockNetworkImage = mask and ResourceBlocker.IMAGES != 0
    }

    fun toggleDesktopMode(tab: BrowserTabSession?, context: Context? = null) {
        val t = tab ?: getActiveTab() ?: return
        setDesktopMode(t, !t.isDesktopMode, context)
    }

    fun setDesktopMode(tab: BrowserTabSession, enable: Boolean, context: Context? = null) {
        tab.isDesktopMode = enable
        mainHandler.post {
            val effectiveCtx = context ?: appContext
            val wv = tab.webView ?: run {
                if (effectiveCtx != null) ensureWebViewAttached(effectiveCtx, tab, isDark = true) else null
            } ?: return@post

            BrowserIdentity.applyTo(wv.settings, wv.context, enable)

            if (enable) {
                wv.settings.useWideViewPort = true
                wv.settings.loadWithOverviewMode = true
                wv.settings.setSupportZoom(true)
                wv.settings.builtInZoomControls = true
                wv.settings.displayZoomControls = false
            } else {
                wv.settings.useWideViewPort = true
                wv.settings.loadWithOverviewMode = true
            }

            val currentUrl = tab.url
            if (currentUrl.isNotBlank() && currentUrl != "about:blank") {
                if (enable) {
                    var targetUrl = currentUrl
                    if (targetUrl.contains("://m.youtube.com")) {
                        targetUrl = targetUrl.replace("://m.youtube.com", "://www.youtube.com")
                        if (!targetUrl.contains("app=desktop")) {
                            targetUrl += if (targetUrl.contains("?")) "&app=desktop" else "?app=desktop"
                        }
                    } else if (targetUrl.contains("://m.facebook.com")) {
                        targetUrl = targetUrl.replace("://m.facebook.com", "://www.facebook.com")
                    } else if (targetUrl.contains("://mobile.twitter.com")) {
                        targetUrl = targetUrl.replace("://mobile.twitter.com", "://twitter.com")
                    } else if (targetUrl.contains("://m.wikipedia.org")) {
                        targetUrl = targetUrl.replace("://m.wikipedia.org", "://en.wikipedia.org")
                    }

                    if (targetUrl != currentUrl) {
                        tab.url = targetUrl
                        wv.loadUrl(targetUrl)
                        return@post
                    }
                } else {
                    if (currentUrl.contains("app=desktop")) {
                        val cleanedUrl = currentUrl
                            .replace("?app=desktop&", "?")
                            .replace("?app=desktop", "")
                            .replace("&app=desktop", "")
                        if (cleanedUrl != currentUrl) {
                            tab.url = cleanedUrl
                            wv.loadUrl(cleanedUrl)
                            return@post
                        }
                    }
                }
                wv.reload()
            }
        }
    }

    /**
     * Ensures the WebView instance is created, configured, and offscreen-measured if headless.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun ensureWebViewAttached(
        context: Context,
        tab: BrowserTabSession,
        isDark: Boolean,
        loadInitialUrl: Boolean = true
    ): WebView {
        tab.webView?.let { return it }
        return createWebView(context, tab, isDark, loadInitialUrl = loadInitialUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun createWebView(context: Context, tab: BrowserTabSession, isDark: Boolean, loadInitialUrl: Boolean = true): WebView {
        try {
            tab.webView?.let { old ->
                (old.parent as? ViewGroup)?.removeView(old)
                old.destroy()
            }
        } catch (_: Exception) {}
        tab.webView = null

        val wv = object : WebView(context) {
            private fun blocksFlowInput() = tab.blocksUserInput || tab.agentInputLock

            private fun shouldKeepMediaAlive(): Boolean {
                // Keep window visibility reported as VISIBLE across BrowserScreen <-> FloatingBrowserOverlay
                // reparenting too (when isAttachedToWindow briefly flips false during removeView -> addView).
                if (tab.mediaWasPlayingBeforeReparent || System.currentTimeMillis() < tab.reparentResumeUntilMs) {
                    return true
                }
                return runCatching {
                    YouTubeMediaSessionManager.isTrackedBrowserWebView(this) ||
                        FloatingBrowserState.state.value.mode != FloatingBrowserState.Mode.HIDDEN ||
                        isMediaKeepAliveUrl(tab.url)
                }.getOrDefault(false)
            }

            override fun onDetachedFromWindow() {
                if (YouTubeMediaSessionManager.isTrackedBrowserWebView(this) &&
                    YouTubeMediaSessionManager.isCurrentlyPlaying()
                ) {
                    tab.mediaWasPlayingBeforeReparent = true
                    tab.reparentResumeUntilMs = System.currentTimeMillis() + 3000L
                }
                super.onDetachedFromWindow()
            }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                if (tab.mediaWasPlayingBeforeReparent || System.currentTimeMillis() < tab.reparentResumeUntilMs) {
                    resumeMediaAfterReparent(tab, this)
                }
            }

            override fun onWindowVisibilityChanged(visibility: Int) {
                super.onWindowVisibilityChanged(
                    if (visibility != View.VISIBLE && shouldKeepMediaAlive()) View.VISIBLE else visibility
                )
            }

            override fun dispatchWindowVisibilityChanged(visibility: Int) {
                super.dispatchWindowVisibilityChanged(
                    if (visibility != View.VISIBLE && shouldKeepMediaAlive()) View.VISIBLE else visibility
                )
            }

            override fun onVisibilityChanged(changedView: View, visibility: Int) {
                super.onVisibilityChanged(
                    changedView,
                    if (visibility != View.VISIBLE && shouldKeepMediaAlive()) View.VISIBLE else visibility
                )
            }

            // While AI automation drives this tab, page input focus must never bring up the soft keyboard
            override fun onCheckIsTextEditor(): Boolean = if (blocksFlowInput()) false else super.onCheckIsTextEditor()

            override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? =
                if (blocksFlowInput()) null else super.onCreateInputConnection(outAttrs)

            // Never take focus or show keyboard while AI is busy
            override fun requestFocus(direction: Int, previouslyFocusedRect: Rect?): Boolean =
                if (blocksFlowInput()) false else super.requestFocus(direction, previouslyFocusedRect)

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus && tab.aiBusy) {
                    setAutomationInput(tab, true)
                }
            }
        }.apply {
            setBackgroundColor(Color.WHITE)
            layoutParams = ViewGroup.LayoutParams(1080, 1920)
            if (tab.isIncognito) {
                runCatching {
                    if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
                        val profile = androidx.webkit.ProfileStore.getInstance().getOrCreateProfile("aura_incognito")
                        androidx.webkit.WebViewCompat.setProfile(this, profile.name)
                        profile.cookieManager.setAcceptCookie(true)
                        profile.cookieManager.setAcceptThirdPartyCookies(this, false)
                    }
                }
            }
            addJavascriptInterface(BrowserMediaJsInterface(tab) { tab.webView }, "AntiGemMedia")

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                allowFileAccess = true
                allowContentAccess = true
                useWideViewPort = true
                loadWithOverviewMode = true
                cacheMode = if (tab.isIncognito) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
                @Suppress("DEPRECATION")
                saveFormData = !tab.isIncognito
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                mediaPlaybackRequiresUserGesture = false
                // Popup sign-in flows ("Sign in with Google" on other sites) need window.open + window.opener
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true

                BrowserIdentity.applyTo(this, context, tab.isDesktopMode)
                blockNetworkImage = tab.blockMask and ResourceBlocker.IMAGES != 0

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    isAlgorithmicDarkeningAllowed = false
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    forceDark = WebSettings.FORCE_DARK_OFF
                }
            }

            CookieManager.getInstance().setAcceptCookie(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    view?.let { YouTubeMediaSessionManager.onBrowserPageNavigatedAway(it, url) }
                    tab.clearError()
                    tab.isLoading = true
                    tab.startLoadingWatchdog(mainHandler)
                    if (url.isNullOrBlank() || url == "about:blank") {
                        tab.url = ""
                        tab.title = "New Tab"
                    } else if (!url.startsWith("data:")) {
                        tab.url = url
                    }
                    tab.canGoBack = view?.canGoBack() == true
                    tab.canGoForward = view?.canGoForward() == true
                    if (tab.isDesktopMode) {
                        injectDesktopSpoofing(view, url)
                    }
                    injectBackgroundMediaBridge(view, url)
                    syncBrowserAutoSkipScripts(view, url)
                    setAutomationInput(tab, tab.aiBusy)
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    if (!url.isNullOrBlank() && !url.startsWith("data:") && url != "about:blank") {
                        tab.url = url
                    }
                    injectBackgroundMediaBridge(view, url)
                    view?.evaluateJavascript("if(window.__auraScanMedia)window.__auraScanMedia();", null)
                    syncBrowserAutoSkipScripts(view, url)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (handleLoopbackOAuthIfNeeded(tab, url)) return
                    tab.isLoading = false
                    tab.cancelLoadingWatchdog(mainHandler)
                    if (url.isNullOrBlank() || url == "about:blank") {
                        tab.url = ""
                        tab.title = "New Tab"
                    } else if (!url.startsWith("data:")) {
                        tab.url = url
                    }
                    view?.title?.let {
                        if (it.isNotBlank() && tab.url.isNotBlank() && it != "about:blank") {
                            tab.title = it
                        }
                    }
                    view?.settings?.let { s ->
                        if (s.textZoom != tab.textZoomPercent) {
                            s.textZoom = tab.textZoomPercent
                        }
                    }
                    if (!tab.isIncognito) {
                        recordVisitedHistory(tab.url, tab.title)
                        flushCookies()
                    }
                    tab.canGoBack = view?.canGoBack() == true
                    tab.canGoForward = view?.canGoForward() == true
                    if (tab.isDesktopMode) {
                        injectDesktopSpoofing(view, url)
                    }
                    injectBackgroundMediaBridge(view, url)
                    if (tab.isDevToolsEnabled && view != null && !BrowserIdentity.isGoogleSignInUrl(url)) {
                        ErudaHelper.inject(view, showImmediately = false)
                    }
                    if (tab.isDesktopMode && tab.aiBusy) {
                        view?.postDelayed({ zoomOutFully(tab) }, 800)
                    }
                    setAutomationInput(tab, tab.aiBusy)
                    if (tab.agentInputLock) view?.evaluateJavascript(BrowserAutomationScripts.agentInputLock(true, tab.agentZoomPinned), null)
                    syncBrowserAutoSkipScripts(view, url)
                    view?.postDelayed({
                        tab.capturePreview()
                    }, 400)
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    if (tab.isDesktopMode) {
                        injectDesktopSpoofing(view, url)
                    }
                    setAutomationInput(tab, tab.aiBusy)
                    if (tab.agentInputLock) view?.evaluateJavascript(BrowserAutomationScripts.agentInputLock(true, tab.agentZoomPinned), null)
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    super.onReceivedError(view, request, error)
                    val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val descriptionStr = error?.description?.toString() ?: ""
                        if (descriptionStr.isNotBlank()) descriptionStr else "Network Error (${error?.errorCode})"
                    } else "Network Connection Failure"
                    val reqUrl = request?.url?.toString() ?: tab.url
                    val isMain = request?.isForMainFrame ?: true

                    val err = BrowserNetworkError(
                        url = reqUrl,
                        errorCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) error?.errorCode ?: 0 else 0,
                        description = desc,
                        isMainFrame = isMain
                    )
                    tab.addNetworkError(err)
                    if (isMain) {
                        if (handleLoopbackOAuthIfNeeded(tab, reqUrl)) return
                        tab.cancelLoadingWatchdog(mainHandler)
                        tab.lastError = err
                        tab.isLoading = false
                    }
                }

                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    val reqUrl = request?.url?.toString() ?: tab.url
                    val status = errorResponse?.statusCode ?: 0
                    val reason = errorResponse?.reasonPhrase ?: "HTTP Error"
                    val isMain = request?.isForMainFrame ?: false

                    val err = BrowserNetworkError(
                        url = reqUrl,
                        errorCode = status,
                        description = "HTTP $status: $reason",
                        isMainFrame = isMain
                    )
                    tab.addNetworkError(err)
                    if (isMain && status >= 400) {
                        tab.cancelLoadingWatchdog(mainHandler)
                        tab.lastError = err
                        tab.isLoading = false
                    }
                }

                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: android.net.http.SslError?) {
                    val reqUrl = error?.url ?: tab.url
                    val isLocal = reqUrl.contains("localhost") || reqUrl.contains("127.0.0.1") || reqUrl.contains("192.168.") || reqUrl.contains("10.0.")
                    
                    // For local development on localhost/127.0.0.1, automatically bypass self-signed SSL errors so dev servers load seamlessly
                    if (isLocal) {
                        handler?.proceed()
                        return
                    }

                    val primaryMsg = when (error?.primaryError) {
                        android.net.http.SslError.SSL_UNTRUSTED -> "Untrusted Certificate Authority (Self-signed or invalid CA)"
                        android.net.http.SslError.SSL_EXPIRED -> "SSL Certificate Expired"
                        android.net.http.SslError.SSL_IDMISMATCH -> "Hostname Mismatch"
                        android.net.http.SslError.SSL_NOTYETVALID -> "Certificate Not Yet Valid"
                        else -> "SSL Handshake / Security Failure"
                    }
                    val err = BrowserNetworkError(
                        url = reqUrl,
                        errorCode = error?.primaryError ?: 0,
                        description = "SSL Certificate Warning: $primaryMsg",
                        isMainFrame = true
                    )
                    tab.addNetworkError(err)
                    tab.cancelLoadingWatchdog(mainHandler)
                    tab.lastError = err
                    tab.isLoading = false
                    super.onReceivedSslError(view, handler, error)
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    val didCrash = detail?.didCrash() == true
                    val msg = if (didCrash) "WebView render process crashed unexpectedly." else "WebView render process was terminated by OS (Memory Pressure)."
                    val err = BrowserNetworkError(
                        url = tab.url,
                        errorCode = -1,
                        description = msg,
                        isMainFrame = true
                    )
                    tab.addNetworkError(err)
                    tab.cancelLoadingWatchdog(mainHandler)
                    tab.lastError = err
                    tab.isLoading = false
                    return super.onRenderProcessGone(view, detail)
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val mask = tab.blockMask
                    if (mask != 0 && request != null) {
                        ResourceBlocker.check(mask, request)?.let {
                            tab.blockedCount.incrementAndGet()
                            return it
                        }
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: return false
                    if (scheme == "http" || scheme == "https" || scheme == "file" || scheme == "about" || scheme == "data") {
                        // Detach DevTools sessions (extension host, browser MCP) before Google sign-in loads,
                        // so its bot checks never see an attached debugger. GET only: a POST cannot be replayed.
                        val target = uri.toString()
                        if (request.isForMainFrame && request.method.equals("GET", ignoreCase = true) &&
                            BrowserIdentity.isGoogleSignInUrl(target) && !BrowserIdentity.isGoogleSignInUrl(tab.url) &&
                            hasDevTools(tab)
                        ) {
                            val referer = Uri.parse(tab.url).takeIf { it.scheme == "https" && !it.host.isNullOrBlank() }
                                ?.let { "https://${it.host}/" }
                            tab.url = target
                            releaseDevTools(tab) {
                                if (referer != null) view?.loadUrl(target, mapOf("Referer" to referer)) else view?.loadUrl(target)
                            }
                            return true
                        }
                        if (tab.isDesktopMode) {
                            val host = uri.host?.lowercase() ?: ""
                            if (host == "m.youtube.com") {
                                var desktopUrl = uri.toString().replace("://m.youtube.com", "://www.youtube.com")
                                if (!desktopUrl.contains("app=desktop")) {
                                    desktopUrl += if (desktopUrl.contains("?")) "&app=desktop" else "?app=desktop"
                                }
                                tab.url = desktopUrl
                                view?.loadUrl(desktopUrl)
                                return true
                            } else if (host == "m.facebook.com") {
                                val desktopUrl = uri.toString().replace("://m.facebook.com", "://www.facebook.com")
                                tab.url = desktopUrl
                                view?.loadUrl(desktopUrl)
                                return true
                            } else if (host == "mobile.twitter.com") {
                                val desktopUrl = uri.toString().replace("://mobile.twitter.com", "://twitter.com")
                                tab.url = desktopUrl
                                view?.loadUrl(desktopUrl)
                                return true
                            } else if (host == "m.wikipedia.org") {
                                val desktopUrl = uri.toString().replace("://m.wikipedia.org", "://en.wikipedia.org")
                                tab.url = desktopUrl
                                view?.loadUrl(desktopUrl)
                                return true
                            }
                        }
                        return false
                    }
                    // Intercept intent:// or vnd.youtube: deep links so YouTube or websites stay inside Aura
                    val uriString = uri.toString()
                    if (scheme == "intent" || scheme == "vnd.youtube" || uriString.startsWith("intent:", ignoreCase = true)) {
                        try {
                            val parsedIntent = android.content.Intent.parseUri(uriString, android.content.Intent.URI_INTENT_SCHEME)
                            val fallbackUrl = parsedIntent.getStringExtra("browser_fallback_url")
                            if (!fallbackUrl.isNullOrBlank()) {
                                val decodedFallback = if (fallbackUrl.startsWith("http://") || fallbackUrl.startsWith("https://")) {
                                    fallbackUrl
                                } else {
                                    Uri.decode(fallbackUrl)
                                }
                                tab.url = decodedFallback
                                view?.loadUrl(decodedFallback)
                                return true
                            }
                        } catch (_: Exception) {}
                        if (scheme == "vnd.youtube" || uriString.contains("com.google.android.youtube")) {
                            val path = uri.path ?: ""
                            val query = uri.query?.let { "?$it" } ?: ""
                            val ytUrl = "https://m.youtube.com/$path$query".replace("//", "/")
                            tab.url = ytUrl
                            view?.loadUrl(ytUrl)
                            return true
                        }
                        // Prevent opening external apps/Chrome
                        return true
                    }

                    val allowExplicitScheme = scheme == "tel" || scheme == "mailto" || scheme == "upi"
                    val isBlockedAdScheme = scheme == "amzn" || scheme == "amazon" || scheme == "flipkart" || scheme == "market" || scheme == "myntra"
                    if (!allowExplicitScheme && (isBlockedAdScheme || tab.aiBusy || BrowserAgentLock.isAgentActive(tab))) {
                        Log.i(TAG, "Blocked unintended external app launch from In-Built Browser: $uriString")
                        return true
                    }

                    return try {
                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
            }

            settings.textZoom = tab.textZoomPercent
            setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                tab.findMatchCount = numberOfMatches
                tab.findActiveIndex = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0
            }
            setDownloadListener { dlUrl, dlUserAgent, contentDisposition, mimetype, contentLength ->
                mainHandler.post {
                    startDownload(context, dlUrl, dlUserAgent, contentDisposition, mimetype, contentLength)
                }
            }
            setOnLongClickListener { view ->
                val wv = view as? WebView ?: return@setOnLongClickListener false
                if (tab.blocksUserInput || tab.agentLocked || tab.agentInputLock) return@setOnLongClickListener false
                val result = wv.hitTestResult
                val type = result.type
                val isLinkOrImage = type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                    type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE ||
                    type == WebView.HitTestResult.IMAGE_TYPE
                if (!isLinkOrImage) return@setOnLongClickListener false
                val extra = result.extra?.takeIf { it.isNotBlank() } ?: return@setOnLongClickListener false
                onWebViewLongPressLink?.invoke(tab, type, extra)
                true
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) return
                    customViewCallback?.onCustomViewHidden()
                    customView = view
                    customViewCallback = callback
                }

                override fun onHideCustomView() {
                    hideCustomView()
                }

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    tab.progress = newProgress
                    tab.isLoading = newProgress < 100
                    tab.canGoBack = view?.canGoBack() == true
                    tab.canGoForward = view?.canGoForward() == true
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    if (!title.isNullOrBlank()) tab.title = title
                }

                // window.open / target=_blank: open a real tab that keeps window.opener, like Chrome.
                // Popups without a user gesture are blocked, as Chrome does.
                override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    if (!isUserGesture) return false
                    val popupTab = BrowserTabSession(initialUrl = "", initialTitle = "New Tab").also {
                        it.isDesktopMode = tab.isDesktopMode
                        it.blockMask = tab.blockMask
                        it.openerTabId = tab.id
                    }
                    transport.webView = createWebView(context, popupTab, isDark, loadInitialUrl = false)
                    // A tab the browser MCP opens from a locked tab is locked too
                    BrowserAgentLock.inherit(popupTab, tab)
                    tabs.add(popupTab)
                    // Leave AI-driven tabs in front so automation keeps the tab it is working on
                    if (!tab.aiBusy) activeTabId = popupTab.id
                    resultMsg.sendToTarget()
                    return true
                }

                // While an agent drives this tab, or the tab is not on screen, keep page dialogs in the tab: the page waits
                // until the agent (browser_handle_dialog) or the user (the card over the page) answers. Otherwise the
                // WebView shows its own dialog as usual.
                private fun keepDialog(type: String, url: String?, message: String?, defaultText: String?, result: android.webkit.JsResult?): Boolean {
                    if (result == null || !(BrowserAgentLock.isAgentActive(tab) || !tab.isOnScreen)) return false
                    tab.pendingDialog?.answer(false)
                    tab.pendingDialog = BrowserJsDialog(type, message.orEmpty(), defaultText.orEmpty(), url.orEmpty(), result)
                    return true
                }

                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean =
                    keepDialog("alert", url, message, null, result) || super.onJsAlert(view, url, message, result)

                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean =
                    keepDialog("confirm", url, message, null, result) || super.onJsConfirm(view, url, message, result)

                override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: android.webkit.JsPromptResult?): Boolean =
                    keepDialog("prompt", url, message, defaultValue, result) || super.onJsPrompt(view, url, message, defaultValue, result)

                override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean =
                    keepDialog("beforeunload", url, message, null, result) || super.onJsBeforeUnload(view, url, message, result)

                override fun onCloseWindow(window: WebView?) {
                    tabs.firstOrNull { it.webView === window }?.let { closeTab(it.id) }
                }

                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage != null) {
                        val level = when (consoleMessage.messageLevel()) {
                            ConsoleMessage.MessageLevel.ERROR -> "ERROR"
                            ConsoleMessage.MessageLevel.WARNING -> "WARN"
                            ConsoleMessage.MessageLevel.LOG -> "LOG"
                            ConsoleMessage.MessageLevel.TIP -> "INFO"
                            ConsoleMessage.MessageLevel.DEBUG -> "DEBUG"
                            else -> "LOG"
                        }
                        tab.addConsoleLog(
                            BrowserConsoleMessage(
                                level = level,
                                message = consoleMessage.message() ?: "",
                                sourceId = consoleMessage.sourceId() ?: "",
                                lineNumber = consoleMessage.lineNumber()
                            )
                        )
                    }
                    return super.onConsoleMessage(consoleMessage)
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null) return
                    val requested = request.resources.orEmpty()
                    val grantable = mutableListOf<String>()
                    val androidPermsNeeded = mutableListOf<String>()
                    for (res in requested) {
                        when (res) {
                            PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> grantable.add(res)
                            PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                                grantable.add(res)
                                val hasCam = androidx.core.content.ContextCompat.checkSelfPermission(
                                    context, android.Manifest.permission.CAMERA
                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                if (!hasCam) androidPermsNeeded.add(android.Manifest.permission.CAMERA)
                            }
                            PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                                grantable.add(res)
                                val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
                                    context, android.Manifest.permission.RECORD_AUDIO
                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                if (!hasMic) androidPermsNeeded.add(android.Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    }
                    if (grantable.isEmpty()) {
                        request.deny()
                        return
                    }
                    if (androidPermsNeeded.isEmpty()) {
                        mainHandler.post { runCatching { request.grant(grantable.toTypedArray()) } }
                        return
                    }
                    val requester = runtimePermissionRequester
                    if (requester == null) {
                        // Still grant protected media DRM even if OS camera/mic isn't available without UI
                        val nonCapture = grantable.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
                        mainHandler.post {
                            runCatching {
                                if (nonCapture.isNotEmpty()) request.grant(nonCapture.toTypedArray()) else request.deny()
                            }
                        }
                        return
                    }
                    mainHandler.post {
                        requester(androidPermsNeeded.distinct().toTypedArray()) { results ->
                            val approved = requested.filter { res ->
                                when (res) {
                                    PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> true
                                    PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                                        results[android.Manifest.permission.CAMERA] == true ||
                                            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                    PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                                        results[android.Manifest.permission.RECORD_AUDIO] == true ||
                                            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                    else -> false
                                }
                            }
                            runCatching {
                                if (approved.isNotEmpty()) request.grant(approved.toTypedArray()) else request.deny()
                            }
                        }
                    }
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    // Answer an automated upload for this tab without a picker; otherwise open the user's file picker
                    val pending = pendingChooser?.takeIf { it.webView === webView }
                    if (pending == null) {
                        val cb = filePathCallback ?: return false
                        val handled = try {
                            userFileChooserRequester?.invoke(fileChooserParams, cb) == true
                        } catch (_: Throwable) {
                            false
                        }
                        if (!handled) {
                            runCatching { cb.onReceiveValue(null) }
                        }
                        return handled
                    }
                    pendingChooser = null
                    val multiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    val given = if (multiple) pending.files else pending.files.take(1)
                    filePathCallback?.onReceiveValue(given.toTypedArray())
                    pending.result.complete(JSONObject().put("multiple", multiple).put("given", given.size)
                        .put("accept", JSONArray(fileChooserParams?.acceptTypes.orEmpty().filter { it.isNotBlank() })))
                    return true
                }
            }
        }

        tab.webView = wv
        // Measure and layout offscreen so dimensions are valid even without UI attachment
        wv.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        )
        wv.layout(0, 0, 1080, 1920)

        // A popup WebView must stay unused until WebViewTransport hands it to the opener
        if (!loadInitialUrl) return wv
        if (tab.url.isNotBlank() && tab.url != "about:blank") {
            BrowserExtensionManager.instance.loadWithExtensions(tab, wv, tab.url)
        } else {
            wv.loadUrl("about:blank")
        }
        return wv
    }

    /**
     * Waits until the page finishes loading or timeout occurs.
     */
    suspend fun waitForPageLoad(tabId: String? = null, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        val tab = getTab(tabId) ?: return false
        if (!tab.isLoading && tab.progress >= 100) return true

        return withTimeoutOrNull(timeoutMs) {
            while (tab.isLoading || tab.progress < 100) {
                kotlinx.coroutines.delay(100)
            }
            true
        } ?: false
    }

    /**
     * Executes arbitrary JavaScript on the target tab's WebView and returns the raw string result.
     */
    suspend fun evaluateJs(tabId: String?, script: String): Result<String> = withContext(Dispatchers.Main) {
        val tab = getTab(tabId) ?: return@withContext Result.failure(Exception("Tab not found"))
        val wv = tab.webView ?: return@withContext Result.failure(Exception("WebView not initialized for tab"))

        try {
            suspendCancellableCoroutine { continuation ->
                wv.evaluateJavascript(script) { result ->
                    val cleanResult = if (result != null && result.startsWith("\"") && result.endsWith("\"") && result.length >= 2) {
                        // Unescape JSON string if returned as JSON string
                        try {
                            org.json.JSONTokener(result).nextValue().toString()
                        } catch (_: Exception) {
                            result
                        }
                    } else {
                        result ?: "null"
                    }
                    if (continuation.isActive) {
                        continuation.resume(Result.success(cleanResult))
                    }
                }
            }
            } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun isYouTubeHost(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val host = runCatching { android.net.Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
        return host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be" || host.endsWith(".youtu.be")
    }

    private fun isInstagramHost(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val host = runCatching { android.net.Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
        return host == "instagram.com" || host.endsWith(".instagram.com")
    }

    private fun syncBrowserAutoSkipScripts(view: WebView?, url: String?) {
        if (view == null) return
        if (isYouTubeHost(url)) {
            val ytEnabled = com.example.gemini.data.jarvis.JarvisPreferences.autoSkipYouTubeAds.value
            if (ytEnabled) {
                injectYouTubeAutoAdSkip(view)
            } else {
                view.evaluateJavascript("window.__auraYtAdSkipEnabled = false;", null)
            }
        }
        if (isInstagramHost(url)) {
            val igEnabled = com.example.gemini.data.jarvis.JarvisPreferences.autoSkipAdReels.value
            if (igEnabled) {
                injectInstagramAutoSkip(view)
            } else {
                view.evaluateJavascript("window.__auraIgAdSkipEnabled = false;", null)
            }
        }
    }

    private fun injectYouTubeAutoAdSkip(view: WebView?) {
        val script = """
            (function(){
              window.__auraYtAdSkipEnabled = true;
              if (window.__auraYtAdSkipInstalled) return;
              window.__auraYtAdSkipInstalled = true;
              window.__auraYtAdSkipCount = window.__auraYtAdSkipCount || 0;
              var clickedButtons = (typeof WeakSet !== 'undefined') ? new WeakSet() : null;
              var lastClickAt = 0;

              function isVisibleAndEnabled(el){
                if (!el) return false;
                try {
                  if (el.disabled) return false;
                  var ariaDis = (el.getAttribute && el.getAttribute('aria-disabled') || '').toLowerCase();
                  if (ariaDis === 'true') return false;
                  var r = el.getBoundingClientRect();
                  var st = window.getComputedStyle(el);
                  return r.width > 0 && r.height > 0 && st.visibility !== 'hidden' && st.display !== 'none' && parseFloat(st.opacity || '1') > 0.05;
                } catch(e) { return el.offsetParent !== null; }
              }

              function findSkipBtn(scope){
                var sel = '.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-ad-skip-button-container button, .ytm-ad-skip-button, [aria-label*="Skip ad" i], [aria-label*="Skip ads" i]';
                var candidates = scope.querySelectorAll(sel);
                for (var j = 0; j < candidates.length; j++) {
                  var c = candidates[j];
                  if (isVisibleAndEnabled(c)) return c;
                }
                var btns = scope.querySelectorAll('button');
                for (var i = 0; i < btns.length; i++) {
                  var b = btns[i];
                  if (!isVisibleAndEnabled(b)) continue;
                  var txt = (b.innerText || b.textContent || '').trim().toLowerCase();
                  if (txt === 'skip' || txt === 'skip ad' || txt === 'skip ads') return b;
                }
                return null;
              }

              function isAdShowing(){
                try {
                  var player = document.querySelector('#movie_player, .html5-video-player, ytm-player');
                  return !!(player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting')));
                } catch(e) { return false; }
              }

              function trySkip(){
                try {
                  if (!window.__auraYtAdSkipEnabled) return;
                  var now = Date.now();
                  if (now - lastClickAt < 700) return;
                  var player = document.querySelector('#movie_player, .html5-video-player, ytm-player');
                  var btn = (player ? findSkipBtn(player) : null) || findSkipBtn(document);
                  if (!btn) return;
                  if (clickedButtons && clickedButtons.has(btn)) return;
                  // Only click YouTube's real Skip Ad button; NEVER force-seek or change playbackRate.
                  if (clickedButtons) clickedButtons.add(btn);
                  lastClickAt = now;
                  btn.click();
                  setTimeout(function(){
                    try {
                      var stillBtn = (player ? findSkipBtn(player) : null) || findSkipBtn(document);
                      if (!stillBtn || !isAdShowing()) {
                        window.__auraYtAdSkipCount = (window.__auraYtAdSkipCount || 0) + 1;
                      }
                    } catch(e) {}
                  }, 700);
                } catch(e) {}
              }

              try {
                var target = document.querySelector('#movie_player, .html5-video-player, ytm-player') || document.body || document.documentElement;
                if (target && typeof MutationObserver !== 'undefined') {
                  var mo = new MutationObserver(function(){ trySkip(); });
                  mo.observe(target, { childList: true, subtree: true, attributes: true, attributeFilter: ['class', 'style', 'disabled', 'aria-disabled'] });
                }
              } catch(e) {}
              setInterval(trySkip, 550);
              trySkip();
            })();
        """.trimIndent()
        view?.evaluateJavascript(script, null)
    }

    private fun injectInstagramAutoSkip(view: WebView?) {
        val script = """
            (function(){
              window.__auraIgAdSkipEnabled = true;
              if (window.__auraIgAdSkipInstalled) return;
              window.__auraIgAdSkipInstalled = true;
              window.__auraIgAdSkipCount = window.__auraIgAdSkipCount || 0;
              var lastSkipAt = 0;
              var lastReelKey = '';

              var EXACT_BADGES = {
                'sponsored': true,
                'sponsored ad': true,
                'paid partnership': true,
                'ad': true,
                '\u092a\u094d\u0930\u093e\u092f\u094b\u091c\u093f\u0924': true,
                '\u0935\u093f\u091c\u094d\u091e\u093e\u092a\u0928': true
              };

              function isVisible(el){
                if (!el) return false;
                try {
                  var r = el.getBoundingClientRect();
                  var st = window.getComputedStyle(el);
                  return r.width > 0 && r.height > 0 && st.visibility !== 'hidden' && st.display !== 'none' && parseFloat(st.opacity || '1') > 0.05;
                } catch(e) { return false; }
              }

              function normalizeBadge(raw){
                return (raw || '').replace(/\u00a0/g, ' ').replace(/\s+/g, ' ').trim().toLowerCase();
              }

              function isExcludedContext(el){
                try {
                  if (el.closest('form, textarea, [contenteditable="true"], [role="textbox"], [data-testid*="comment" i]')) return true;
                } catch(e) {}
                return false;
              }

              function findSponsoredBadge(root){
                var els = root.querySelectorAll('span, div, a, header span, header div');
                for (var i = 0; i < els.length; i++) {
                  var el = els[i];
                  if (el.children && el.children.length > 2) continue;
                  if (!isVisible(el) || isExcludedContext(el)) continue;
                  var r = el.getBoundingClientRect();
                  if (r.top < -20 || r.top > window.innerHeight + 40) continue;
                  var txt = normalizeBadge(el.innerText || el.textContent);
                  var lbl = normalizeBadge(el.getAttribute && el.getAttribute('aria-label'));
                  if ((txt && txt.length <= 28 && EXACT_BADGES[txt]) || (lbl && lbl.length <= 28 && EXACT_BADGES[lbl])) {
                    return el;
                  }
                }
                return null;
              }

              function getActiveVideoSignature(){
                try {
                  var vids = document.querySelectorAll('video');
                  for (var i = 0; i < vids.length; i++) {
                    var v = vids[i];
                    var r = v.getBoundingClientRect();
                    if (r.width > 120 && r.height > 120 && r.bottom > 100 && r.top < window.innerHeight - 100) {
                      return (v.currentSrc || v.src || '') + '|' + location.href;
                    }
                  }
                } catch(e) {}
                return location.href;
              }

              function trySkip(){
                try {
                  if (!window.__auraIgAdSkipEnabled) return;
                  var now = Date.now();
                  var path = (location.pathname || '').toLowerCase();
                  var isReels = path.indexOf('/reels') === 0 || path.indexOf('/reel/') === 0;

                  if (isReels) {
                    if (now - lastSkipAt < 1000) return;
                    var badge = findSponsoredBadge(document);
                    if (!badge) return;
                    var key = getActiveVideoSignature();
                    if (key && key === lastReelKey) return;
                    lastReelKey = key;
                    lastSkipAt = now;
                    var nextBtn = document.querySelector('button[aria-label*="Next" i], [aria-label*="Next reel" i]');
                    if (nextBtn && isVisible(nextBtn) && !nextBtn.disabled) {
                      nextBtn.click();
                    } else {
                      var opts = { key: 'ArrowDown', code: 'ArrowDown', keyCode: 40, which: 40, bubbles: true, cancelable: true };
                      document.dispatchEvent(new KeyboardEvent('keydown', opts));
                      document.dispatchEvent(new KeyboardEvent('keyup', opts));
                      window.dispatchEvent(new KeyboardEvent('keydown', opts));
                      window.dispatchEvent(new KeyboardEvent('keyup', opts));
                    }
                    setTimeout(function(){
                      try {
                        var afterKey = getActiveVideoSignature();
                        if (afterKey !== key) {
                          window.__auraIgAdSkipCount = (window.__auraIgAdSkipCount || 0) + 1;
                        }
                      } catch(e) {}
                    }, 650);
                    return;
                  }

                  // Feed posts
                  if (now - lastSkipAt < 900) return;
                  var articles = document.querySelectorAll('article');
                  for (var a = 0; a < articles.length; a++) {
                    var art = articles[a];
                    if (art.dataset && art.dataset.auraIgSkipped === '1') continue;
                    var rect = art.getBoundingClientRect();
                    if (rect.height < 200 || rect.bottom <= 80 || rect.top >= window.innerHeight * 0.85) continue;
                    var fBadge = findSponsoredBadge(art);
                    if (!fBadge) continue;
                    if (art.dataset) art.dataset.auraIgSkipped = '1';
                    var prevTop = rect.top;
                    lastSkipAt = now;
                    window.scrollBy({ top: Math.max(rect.height + 24, 300), behavior: 'auto' });
                    setTimeout((function(node, beforeTop){
                      return function(){
                        try {
                          var afterRect = node.getBoundingClientRect();
                          if (afterRect.top < beforeTop - 80) {
                            window.__auraIgAdSkipCount = (window.__auraIgAdSkipCount || 0) + 1;
                          }
                        } catch(e) {}
                      };
                    })(art, prevTop), 350);
                    return;
                  }
                } catch(e) {}
              }

              try {
                var target = document.body || document.documentElement;
                if (target && typeof MutationObserver !== 'undefined') {
                  var mo = new MutationObserver(function(){ trySkip(); });
                  mo.observe(target, { childList: true, subtree: true });
                }
              } catch(e) {}
              setInterval(trySkip, 800);
              trySkip();
            })();
        """.trimIndent()
        view?.evaluateJavascript(script, null)
    }

    private val adInspectJs = """
        (function(){
          try {
            var player = document.querySelector('#movie_player, .html5-video-player, ytm-player');
            var hasAdClass = !!(player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting')));
            var overlay = document.querySelector('.ytp-ad-player-overlay, .ytp-ad-player-overlay-layout, .ytm-ad-overlay, .ytp-ad-preview-container, .ytp-ad-text');
            var hasOverlay = false;
            if (overlay) {
              var ro = overlay.getBoundingClientRect();
              hasOverlay = ro.width > 0 && ro.height > 0;
            }
            var scope = player || document;
            var btn = scope.querySelector('.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-ad-skip-button-container button, [aria-label*="Skip ad" i], [aria-label*="Skip ads" i], .ytm-ad-skip-button');
            if (!btn) {
              var bs = scope.querySelectorAll('button');
              for (var i = 0; i < bs.length; i++) {
                var t = (bs[i].innerText || bs[i].textContent || '').trim().toLowerCase();
                if (t === 'skip' || t === 'skip ad' || t === 'skip ads') { btn = bs[i]; break; }
              }
            }
            var hasSkipBtn = false;
            if (btn) {
              var rb = btn.getBoundingClientRect();
              hasSkipBtn = rb.width > 0 && rb.height > 0;
            }
            var adShowing = hasAdClass || hasOverlay || hasSkipBtn;
            return (adShowing ? 'AD' : 'NO_AD') + '|' + (hasSkipBtn ? 'SKIP' : 'NO_SKIP') + '|' + (hasAdClass ? 'CLASS' : 'NO_CLASS');
          } catch(e) { return 'ERR|' + (e.message || ''); }
        })()
    """.trimIndent()

    private val adSkipActionJs = """
        (function(){
          var player = document.querySelector('#movie_player, .html5-video-player, ytm-player');
          var scope = player || document;
          var btn = scope.querySelector('.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-ad-skip-button-container button, [aria-label*="Skip ad" i], [aria-label*="Skip ads" i], .ytm-ad-skip-button');
          if (!btn) {
            var bs = scope.querySelectorAll('button');
            for (var i = 0; i < bs.length; i++) {
              var t = (bs[i].innerText || bs[i].textContent || '').trim().toLowerCase();
              if (t === 'skip' || t === 'skip ad' || t === 'skip ads') { btn = bs[i]; break; }
            }
          }
          if (btn) {
            var r = btn.getBoundingClientRect();
            var disabled = btn.disabled || btn.getAttribute('aria-disabled') === 'true';
            if (r.width > 0 && r.height > 0 && !disabled) { btn.click(); return 'CLICKED_SKIP'; }
          }
          return 'NO_ACTION';
        })()
    """.trimIndent()

    /**
     * Controls HTML5 audio/video playback or YouTube player actions (play, pause, play_pause,
     * mute, unmute, seek, fullscreen, skip_ad, next) directly inside the active WebView tab.
     */
    suspend fun controlWebVideo(
        action: String,
        seekSeconds: Double? = null,
        tabId: String? = null
    ): String {
        val norm = action.trim().lowercase(java.util.Locale.ROOT)
        val delta = seekSeconds ?: 10.0
        if (norm in setOf("skip_ad", "skip", "skip_ads", "ad_skip")) {
            // Strict 3-step Inspect -> Skip -> Verify flow (never claims skipped unless DOM confirms ad ended)
            val before = evaluateJs(tabId, adInspectJs).getOrElse { return "Failed to inspect browser for ads: ${it.message}" }
            val hadAd = before.startsWith("AD|")
            if (!hadAd) {
                return "No ad is currently playing in the browser. (Main video is playing normally.)"
            }
            // Wait/poll for the real Skip button to become clickable (countdown can take up to ~5s).
            // NEVER force-seek ad videos: seeking causes YouTube "Something went wrong" errors and
            // false-positive skip claims.
            var lastAct = "NO_ACTION"
            var attemptedClicks = 0
            for (attempt in 0 until 12) {
                val act = evaluateJs(tabId, adSkipActionJs).getOrNull().orEmpty()
                lastAct = act
                if (act == "CLICKED_SKIP") {
                    attemptedClicks++
                    kotlinx.coroutines.delay(550L)
                    val after = evaluateJs(tabId, adInspectJs).getOrNull().orEmpty()
                    if (after.startsWith("NO_AD|")) {
                        return if (attemptedClicks > 1) {
                            "Verified: Ad(s) skipped and main video resumed."
                        } else {
                            "Verified: Ad skipped and main video resumed."
                        }
                    }
                    // If a second ad started or the same ad is still counted down, keep polling.
                } else if (attempt == 0) {
                    // First look: ad detected, skip button still in countdown. Poll for it.
                }
                kotlinx.coroutines.delay(500L)
                val state = evaluateJs(tabId, adInspectJs).getOrNull().orEmpty()
                if (state.startsWith("NO_AD|")) {
                    return "Verified: Ad skipped and main video resumed."
                }
            }
            return if (lastAct == "NO_ACTION") {
                "Ad is detected on screen, but Skip button is still in countdown (not clickable yet). Wait a few seconds and try again."
            } else {
                "Ad skip was clicked, but an ad is still showing on screen after waiting (countdown or second ad). Try again once Skip appears."
            }
        }
        val js = when (norm) {
            "play" -> "(function(){var v=document.querySelector('video,audio');if(!v)return 'No media element found on page';v.muted=false;var p=v.play();if(p&&p.catch)p.catch(function(){});return 'Playing media at '+Math.round(v.currentTime)+'s';})()"
            "pause", "stop" -> "(function(){var v=document.querySelectorAll('video,audio');if(!v.length)return 'No media element found on page';v.forEach(function(m){m.pause();});return 'Paused media';})()"
            "play_pause", "toggle" -> "(function(){var v=document.querySelector('video,audio');if(!v)return 'No media element found on page';if(v.paused){v.play();return 'Resumed media';}else{v.pause();return 'Paused media';}})()"
            "mute" -> "(function(){var v=document.querySelectorAll('video,audio');if(!v.length)return 'No media element found on page';v.forEach(function(m){m.muted=true;});return 'Muted web media';})()"
            "unmute" -> "(function(){var v=document.querySelectorAll('video,audio');if(!v.length)return 'No media element found on page';v.forEach(function(m){m.muted=false;});return 'Unmuted web media';})()"
            "forward", "seek_forward" -> "(function(){var v=document.querySelector('video,audio');if(!v)return 'No media element found on page';v.currentTime=Math.min((v.duration||1e9),v.currentTime+$delta);return 'Seeked forward to '+Math.round(v.currentTime)+'s';})()"
            "rewind", "seek_back", "backward" -> "(function(){var v=document.querySelector('video,audio');if(!v)return 'No media element found on page';v.currentTime=Math.max(0,v.currentTime-$delta);return 'Rewound to '+Math.round(v.currentTime)+'s';})()"
            "like" -> "(function(){var sels=['ytm-segmented-like-dislike-button-renderer like-button-view-model button','like-button-view-model button','button[aria-label*=\"like this video\" i]','button[aria-label*=\"Like\" i]:not([aria-label*=\"dislike\" i])'];for(var i=0;i<sels.length;i++){var b=document.querySelector(sels[i]);if(b&&b.offsetParent!==null){if(b.getAttribute('aria-pressed')==='true')return 'Video is already liked';b.click();return 'Liked the video in browser';}}return 'No Like button found on page';})()"
            "subscribe" -> "(function(){var bs=document.querySelectorAll('button,yt-button-shape button');for(var i=0;i<bs.length;i++){var t=(bs[i].innerText||bs[i].getAttribute('aria-label')||'').trim().toLowerCase();if(t==='subscribe'||t.indexOf('subscribe to ')===0){bs[i].click();return 'Clicked Subscribe in browser';}}return 'No Subscribe button found';})()"
            "next" -> "(function(){if(window.__auraMediaControl){var r=window.__auraMediaControl('next');if(r&&r!=='none')return 'Triggered next ('+r+')';}if(location.pathname.indexOf('/shorts')===0){var nb=document.querySelector('button[aria-label*=\"Next video\" i],#navigation-button-down button');if(nb){nb.click();return 'Swiped to next Short in browser';}window.scrollBy(0,window.innerHeight);return 'Scrolled to next Short';}var b=document.querySelector('.ytp-next-button,.next-button,a[aria-label*=\"Next\" i],button[aria-label*=\"Next\" i]');if(b){b.click();return 'Triggered next video';}return 'No next button found on page';})()"
            "previous", "prev" -> "(function(){if(window.__auraMediaControl){var r=window.__auraMediaControl('previous');if(r&&r!=='none')return 'Triggered previous ('+r+')';}if(location.pathname.indexOf('/shorts')===0){var pb=document.querySelector('button[aria-label*=\"Previous video\" i],#navigation-button-up button');if(pb){pb.click();return 'Moved to previous Short in browser';}}var b=document.querySelector('.ytp-prev-button,.previous-button,a[aria-label*=\"Previous\" i],button[aria-label*=\"Previous\" i]');if(b){b.click();return 'Triggered previous video';}var v=document.querySelector('video');if(v){v.currentTime=0;return 'Restarted video';}return 'No previous button found';})()"
            "fullscreen" -> "(function(){var b=document.querySelector('.ytp-fullscreen-button,.fullscreen-icon,button[aria-label*=\"full screen\" i]');if(b){b.click();return 'Toggled fullscreen';}var v=document.querySelector('video');if(v&&v.requestFullscreen){v.requestFullscreen();return 'Requested fullscreen';}return 'No fullscreen control found';})()"
            else -> return "Failed: Unknown web media action '$action'."
        }
        return evaluateJs(tabId, js).getOrElse { "Failed: ${it.message ?: "JS error"}" }
    }

    /**
     * Captures a screenshot of the viewport or entire scrollable page.
     */
    suspend fun captureScreenshot(
        tabId: String? = null,
        fullPage: Boolean = false,
        quality: Int = 80
    ): Result<Bitmap> = withContext(Dispatchers.Main) {
        val tab = getTab(tabId) ?: return@withContext Result.failure(Exception("Tab not found"))
        val wv = tab.webView ?: return@withContext Result.failure(Exception("WebView not initialized"))

        try {
            runCatching {
                wv.onResume()
                wv.resumeTimers()
            }
            val width = if (wv.width > 0) wv.width else 1080
            val height = if (wv.height > 0) wv.height else 1920

            if (wv.width == 0 || wv.height == 0) {
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                )
                wv.layout(0, 0, width, height)
            }

            // Wait up to two animation frames so Chromium flushes DOM paints before drawing
            withTimeoutOrNull(500L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    wv.evaluateJavascript("(function(){try{requestAnimationFrame(function(){requestAnimationFrame(function(){})});}catch(e){}return '1';})()") {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }

            if (!fullPage) {
                BrowserCdp.session(tab)?.let { cdp ->
                    val cdpBmp = runCatching {
                        val r = cdp.send(
                            "Page.captureScreenshot",
                            JSONObject().put("format", "png").put("fromSurface", true),
                            4_000
                        )
                        val bytes = Base64.decode(r.getString("data"), Base64.DEFAULT)
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }.getOrNull()
                    if (cdpBmp != null && !isUniformBlankBitmap(cdpBmp)) {
                        return@withContext Result.success(cdpBmp)
                    }
                    cdpBmp?.recycle()
                }
            }

            fun renderSoftwareBitmap(): Bitmap {
                val targetHeight = if (fullPage) {
                    val scale = wv.scale.coerceAtLeast(1f)
                    (wv.contentHeight * scale).toInt().coerceIn(height, 8000)
                } else height
                val bmp = Bitmap.createBitmap(width, targetHeight, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                wv.draw(canvas)
                return bmp
            }

            var bitmap = renderSoftwareBitmap()
            if (isUniformBlankBitmap(bitmap)) {
                bitmap.recycle()
                val prevLayer = wv.layerType
                runCatching {
                    if (prevLayer != View.LAYER_TYPE_SOFTWARE) wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    wv.invalidate()
                }
                kotlinx.coroutines.delay(350L)
                bitmap = renderSoftwareBitmap()
                runCatching {
                    if (prevLayer != View.LAYER_TYPE_SOFTWARE) wv.setLayerType(prevLayer, null)
                }
            }

            Result.success(bitmap)
        } catch (e: Exception) {
            Log.e(TAG, "Screenshot capture failed", e)
            Result.failure(e)
        }
    }

    private fun isUniformBlankBitmap(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return true
        val sampleCols = 8
        val sampleRows = 8
        val first = bmp.getPixel(w / 2, h / 2)
        for (ix in 0 until sampleCols) {
            val x = ((ix + 0.5f) * w / sampleCols).toInt().coerceIn(0, w - 1)
            for (iy in 0 until sampleRows) {
                val y = ((iy + 0.5f) * h / sampleRows).toInt().coerceIn(0, h - 1)
                val px = bmp.getPixel(x, y)
                if (kotlin.math.abs(Color.red(px) - Color.red(first)) > 4 ||
                    kotlin.math.abs(Color.green(px) - Color.green(first)) > 4 ||
                    kotlin.math.abs(Color.blue(px) - Color.blue(first)) > 4
                ) {
                    return false
                }
            }
        }
        return true
    }

    /**
     * Captures a screenshot and returns Base64 data URI (image/jpeg).
     */
    suspend fun captureScreenshotBase64(
        tabId: String? = null,
        fullPage: Boolean = false,
        quality: Int = 80
    ): Result<String> = withContext(Dispatchers.IO) {
        val bmpResult = captureScreenshot(tabId, fullPage, quality)
        if (bmpResult.isFailure) return@withContext Result.failure(bmpResult.exceptionOrNull()!!)

        val bmp = bmpResult.getOrNull()!!
        try {
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), baos)
            val bytes = baos.toByteArray()
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            Result.success("data:image/jpeg;base64,$base64")
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Captures a screenshot and saves it to a file.
     */
    suspend fun captureScreenshotToFile(
        tabId: String? = null,
        outputFile: File,
        fullPage: Boolean = false,
        quality: Int = 80
    ): Result<File> = withContext(Dispatchers.IO) {
        val bmpResult = captureScreenshot(tabId, fullPage, quality)
        if (bmpResult.isFailure) return@withContext Result.failure(bmpResult.exceptionOrNull()!!)

        val bmp = bmpResult.getOrNull()!!
        try {
            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), fos)
                fos.flush()
            }
            Result.success(outputFile)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Injected JavaScript that parses interactive elements, layout tree, and text content
     * formatted specifically for LLM consumption.
     */
    private val domInspectorScript = """
        (function() {
            try {
                const doc = document;
                const win = window;
                const vw = win.innerWidth || doc.documentElement.clientWidth;
                const vh = win.innerHeight || doc.documentElement.clientHeight;
                const scrollX = win.scrollX || win.pageXOffset || 0;
                const scrollY = win.scrollY || win.pageYOffset || 0;
                const pageW = Math.max(doc.body.scrollWidth, doc.documentElement.scrollWidth);
                const pageH = Math.max(doc.body.scrollHeight, doc.documentElement.scrollHeight);

                function isVisible(el) {
                    if (!el) return false;
                    const style = win.getComputedStyle(el);
                    if (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity) === 0) return false;
                    const rect = el.getBoundingClientRect();
                    return rect.width > 0 && rect.height > 0;
                }

                function getSelector(el) {
                    if (el.id) return '#' + el.id;
                    if (el.name) return el.tagName.toLowerCase() + '[name="' + el.name + '"]';
                    let path = [];
                    while (el && el.nodeType === Node.ELEMENT_NODE) {
                        let selector = el.tagName.toLowerCase();
                        if (el.id) {
                            path.unshift('#' + el.id);
                            break;
                        } else {
                            let sibling = el;
                            let nth = 1;
                            while (sibling = sibling.previousElementSibling) {
                                if (sibling.tagName === el.tagName) nth++;
                            }
                            if (nth > 1) selector += ':nth-of-type(' + nth + ')';
                        }
                        path.unshift(selector);
                        el = el.parentElement;
                        if (path.length > 4) break;
                    }
                    return path.join(' > ');
                }

                const interactiveSelectors = [
                    'button', 'a[href]', 'input', 'textarea', 'select',
                    '[role="button"]', '[role="link"]', '[role="tab"]', '[role="checkbox"]',
                    '[onclick]', '[contenteditable="true"]', 'details', 'summary'
                ];

                const allElements = doc.querySelectorAll(interactiveSelectors.join(','));
                const interactiveItems = [];

                allElements.forEach((el, index) => {
                    if (!isVisible(el)) return;
                    const rect = el.getBoundingClientRect();
                    const text = (el.innerText || el.textContent || el.value || el.placeholder || el.getAttribute('aria-label') || '').trim().substring(0, 100);
                    
                    interactiveItems.push({
                        idx: index,
                        tag: el.tagName.toLowerCase(),
                        id: el.id || undefined,
                        name: el.name || undefined,
                        type: el.type || undefined,
                        role: el.getAttribute('role') || undefined,
                        text: text || undefined,
                        href: el.getAttribute('href') || undefined,
                        placeholder: el.placeholder || undefined,
                        value: (el.tagName.toLowerCase() === 'input' || el.tagName.toLowerCase() === 'textarea') ? el.value : undefined,
                        checked: el.checked || undefined,
                        disabled: el.disabled || undefined,
                        selector: getSelector(el),
                        rect: {
                            top: Math.round(rect.top),
                            left: Math.round(rect.left),
                            width: Math.round(rect.width),
                            height: Math.round(rect.height),
                            inViewport: (rect.top >= 0 && rect.top <= vh && rect.left >= 0 && rect.left <= vw)
                        }
                    });
                });

                // Headings for structure
                const headings = [];
                doc.querySelectorAll('h1, h2, h3, h4').forEach(h => {
                    if (isVisible(h)) {
                        headings.push({
                            level: h.tagName.toLowerCase(),
                            text: (h.innerText || h.textContent || '').trim().substring(0, 80)
                        });
                    }
                });

                return JSON.stringify({
                    url: win.location.href,
                    title: doc.title,
                    viewport: { width: vw, height: vh, scrollX: Math.round(scrollX), scrollY: Math.round(scrollY) },
                    pageSize: { width: pageW, height: pageH },
                    headings: headings.slice(0, 15),
                    interactiveElements: interactiveItems.slice(0, 80)
                });
            } catch (err) {
                return JSON.stringify({ error: err.toString() });
            }
        })();
    """.trimIndent()

    /**
     * Inspects DOM layout and returns structured interactive elements.
     */
    suspend fun inspectDom(tabId: String? = null): Result<JSONObject> {
        val res = evaluateJs(tabId, domInspectorScript)
        if (res.isFailure) return Result.failure(res.exceptionOrNull()!!)

        return try {
            val jsonStr = res.getOrNull() ?: "{}"
            Result.success(JSONObject(jsonStr))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Clicks an element by CSS selector or by (X, Y) coordinates.
     */
    suspend fun clickElement(
        tabId: String? = null,
        selector: String? = null,
        x: Float? = null,
        y: Float? = null
    ): Result<Boolean> {
        val script = if (!selector.isNullOrBlank()) {
            val escaped = JSONObject.quote(selector)
            """
            (function() {
                try {
                    const el = document.querySelector($escaped);
                    if (!el) return { success: false, error: "Element not found for selector: " + $escaped };
                    el.scrollIntoView({ behavior: 'instant', block: 'center' });
                    el.focus && el.focus();
                    ['mousedown', 'mouseup', 'click'].forEach(evtType => {
                        el.dispatchEvent(new MouseEvent(evtType, { bubbles: true, cancelable: true, view: window }));
                    });
                    if (el.tagName.toLowerCase() === 'a' && el.href) {
                        el.click();
                    }
                    return { success: true };
                } catch(e) {
                    return { success: false, error: e.toString() };
                }
            })();
            """.trimIndent()
        } else if (x != null && y != null) {
            """
            (function() {
                try {
                    const el = document.elementFromPoint($x, $y);
                    if (!el) return { success: false, error: "No element at point ($x, $y)" };
                    el.focus && el.focus();
                    ['mousedown', 'mouseup', 'click'].forEach(evtType => {
                        el.dispatchEvent(new MouseEvent(evtType, { bubbles: true, cancelable: true, view: window, clientX: $x, clientY: $y }));
                    });
                    return { success: true, clickedTag: el.tagName };
                } catch(e) {
                    return { success: false, error: e.toString() };
                }
            })();
            """.trimIndent()
        } else {
            return Result.failure(Exception("Either selector or (x, y) coordinates must be provided"))
        }

        val res = evaluateJs(tabId, script)
        if (res.isFailure) return Result.failure(res.exceptionOrNull()!!)

        return try {
            val json = JSONObject(res.getOrNull() ?: "{}")
            if (json.optBoolean("success", false)) {
                Result.success(true)
            } else {
                Result.failure(Exception(json.optString("error", "Click failed")))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Types text into an input or textarea element by selector.
     */
    suspend fun typeText(
        tabId: String? = null,
        selector: String,
        text: String,
        clearFirst: Boolean = false
    ): Result<Boolean> {
        val escapedSel = JSONObject.quote(selector)
        val escapedVal = JSONObject.quote(text)

        val script = """
            (function() {
                try {
                    const el = document.querySelector($escapedSel);
                    if (!el) return { success: false, error: "Input element not found: " + $escapedSel };
                    el.scrollIntoView({ behavior: 'instant', block: 'center' });
                    el.focus();
                    if ($clearFirst) {
                        el.value = '';
                    }
                    el.value = ($clearFirst ? '' : el.value) + $escapedVal;
                    el.dispatchEvent(new Event('input', { bubbles: true }));
                    el.dispatchEvent(new Event('change', { bubbles: true }));
                    return { success: true, currentValue: el.value };
                } catch(e) {
                    return { success: false, error: e.toString() };
                }
            })();
        """.trimIndent()

        val res = evaluateJs(tabId, script)
        if (res.isFailure) return Result.failure(res.exceptionOrNull()!!)

        return try {
            val json = JSONObject(res.getOrNull() ?: "{}")
            if (json.optBoolean("success", false)) {
                Result.success(true)
            } else {
                Result.failure(Exception(json.optString("error", "Typing failed")))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Scrolls the window or scrolls an element into view.
     */
    suspend fun scrollPage(
        tabId: String? = null,
        dx: Int = 0,
        dy: Int = 0,
        selector: String? = null
    ): Result<Boolean> {
        val script = if (!selector.isNullOrBlank()) {
            val escaped = JSONObject.quote(selector)
            """
            (function() {
                try {
                    const el = document.querySelector($escaped);
                    if (!el) return { success: false, error: "Element not found: " + $escaped };
                    el.scrollIntoView({ behavior: 'smooth', block: 'center' });
                    return { success: true };
                } catch(e) {
                    return { success: false, error: e.toString() };
                }
            })();
            """.trimIndent()
        } else {
            """
            (function() {
                try {
                    window.scrollBy({ left: $dx, top: $dy, behavior: 'instant' });
                    return { success: true, scrollX: window.scrollX, scrollY: window.scrollY };
                } catch(e) {
                    return { success: false, error: e.toString() };
                }
            })();
            """.trimIndent()
        }

        val res = evaluateJs(tabId, script)
        if (res.isFailure) return Result.failure(res.exceptionOrNull()!!)

        return try {
            val json = JSONObject(res.getOrNull() ?: "{}")
            if (json.optBoolean("success", false)) {
                Result.success(true)
            } else {
                Result.failure(Exception(json.optString("error", "Scroll failed")))
            }
            } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Zooms the tab out as far as the page allows, so a desktop-width page fits the screen width.
     */
    fun zoomOutFully(tab: BrowserTabSession) {
        mainHandler.post {
            val wv = tab.webView ?: return@post
            repeat(15) { if (!wv.zoomOut()) return@post }
        }
    }

    private fun activityOf(view: WebView): Activity? {
        var context = view.context
        while (context is ContextWrapper && context !is Activity) context = context.baseContext
        if (context is Activity) return context
        context = view.rootView.context
        while (context is ContextWrapper && context !is Activity) context = context.baseContext
        return context as? Activity
    }

    /** Native input/gesture lock for Flow automation; JavaScript focus and trusted touch still work. */
    fun setAutomationInput(tab: BrowserTabSession, enabled: Boolean) {
        mainHandler.post {
            if (!enabled || !tab.aiBusy) {
                restoreAutomationInput(tab.id)
                return@post
            }
            val view = tab.webView ?: return@post
            val window = activityOf(view)?.window
            val windowKey = window?.let { System.identityHashCode(it) }
            val previous = automationInputStates[tab.id]
            val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            if (previous?.view !== view) {
                if (window != null && windowKey != null) {
                    val attrs = window.attributes
                    sharedWindowLockTracker.acquire(
                        windowKey = windowKey,
                        tabId = tab.id,
                        currentSoftInputMode = attrs?.softInputMode,
                        currentAltFocusableIm = attrs?.flags?.let {
                            it and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM != 0
                        }
                    )
                }
                automationInputStates[tab.id] = AutomationInputState(
                    view = view,
                    focusable = view.isFocusable,
                    focusableInTouchMode = view.isFocusableInTouchMode,
                    supportZoom = view.settings.supportZoom(),
                    builtInZoomControls = view.settings.builtInZoomControls,
                    windowKey = windowKey,
                    windowRef = window?.let { java.lang.ref.WeakReference(it) }
                )
                imm?.hideSoftInputFromWindow(view.windowToken, 0)
                view.clearFocus()
                view.isFocusableInTouchMode = false
                view.isFocusable = false
                // Discard a connection opened before aiBusy changed; returning null only affects new ones.
                imm?.restartInput(view)
            }
            view.settings.setSupportZoom(false)
            view.settings.builtInZoomControls = false
            // Block IME interaction at the window too: newly mounted picker inputs can focus
            // before the page's inputmode observer runs.
            window?.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            )
            view.evaluateJavascript(BrowserAutomationScripts.inputLock(true), null)
        }
    }

    private fun restoreAutomationInput(tabId: String): Boolean {
        val state = automationInputStates.remove(tabId) ?: return false
        val view = state.view
        view.evaluateJavascript(BrowserAutomationScripts.inputLock(false), null)
        // Retry DOM unlock once cleanly in case page script/navigation overlapped the first call
        mainHandler.postDelayed({
            if (view.isAttachedToWindow) {
                runCatching { view.evaluateJavascript(BrowserAutomationScripts.inputLock(false), null) }
            }
        }, 250L)
        view.clearFocus()
        view.settings.setSupportZoom(state.supportZoom)
        view.settings.builtInZoomControls = state.builtInZoomControls
        view.isFocusableInTouchMode = state.focusableInTouchMode
        view.isFocusable = state.focusable

        val window = state.windowRef?.get() ?: activityOf(view)?.window
        val baselinesToRestore = if (state.windowKey != null) {
            listOfNotNull(sharedWindowLockTracker.release(state.windowKey, tabId))
        } else {
            sharedWindowLockTracker.releaseTabEverywhere(tabId).values.toList()
        }
        if (window != null) {
            baselinesToRestore.firstOrNull()?.let { baseline ->
                baseline.softInputMode?.let { window.setSoftInputMode(it) }
                baseline.altFocusableIm?.let { enabled ->
                    val flag = WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                    window.setFlags(if (enabled) flag else 0, flag)
                }
            }
        }
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
        imm?.restartInput(view)
        return true
    }

    /**
     * Hides the soft keyboard if it is showing for this tab's WebView and locks the window against resizing/zooming.
     */
    fun hideKeyboard(tab: BrowserTabSession) {
        fun doHide(wv: android.webkit.WebView) {
            val imm = wv.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(wv.windowToken, 0)
            wv.clearFocus()
            var ctx = wv.context
            while (ctx is ContextWrapper && ctx !is Activity) {
                ctx = ctx.baseContext
            }
            (ctx as? Activity)?.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            )
        }
        mainHandler.post {
            val wv = tab.webView ?: return@post
            doHide(wv)
            mainHandler.postDelayed({ if (tab.aiBusy) tab.webView?.let { doHide(it) } }, 50)
            mainHandler.postDelayed({ if (tab.aiBusy) tab.webView?.let { doHide(it) } }, 200)
        }
    }

    /**
     * After AI automation: closes the keyboard and drops the WebView's focus, so unblocking input doesn't
     * bring the keyboard back for a field the AI focused.
     */
    fun releaseFocus(tab: BrowserTabSession) {
        mainHandler.post {
            if (restoreAutomationInput(tab.id)) return@post
            val wv = tab.webView ?: return@post
            val imm = wv.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(wv.windowToken, 0)
            if (wv.hasFocus()) wv.clearFocus()
            var ctx = wv.context
            while (ctx is ContextWrapper && ctx !is Activity) {
                ctx = ctx.baseContext
            }
            (ctx as? Activity)?.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
        }
    }

    /**
     * Sends a real (trusted) touch tap to the WebView. [fx]/[fy] are fractions (0..1)
     * of the page's visual viewport, so the result is independent of zoom and density.
     */
    suspend fun dispatchTap(tabId: String?, fx: Float, fy: Float): Result<Boolean> = withContext(Dispatchers.Main) {
        val tab = (if (tabId.isNullOrBlank()) getActiveTab() else tabs.find { it.id == tabId })
            ?: return@withContext Result.failure(Exception("Tab not found"))
        val wv = tab.webView ?: return@withContext Result.failure(Exception("WebView not initialized for tab"))
        if (wv.width <= 0 || wv.height <= 0) return@withContext Result.failure(Exception("WebView has no size yet"))
        if (fx !in 0f..1f || fy !in 0f..1f) return@withContext Result.failure(Exception("Tap point is outside the visible page"))

        val x = fx * wv.width
        val y = fy * wv.height
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        wv.dispatchTouchEvent(down)
        down.recycle()
        kotlinx.coroutines.delay(70)
        val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        wv.dispatchTouchEvent(up)
        up.recycle()
        Result.success(true)
    }

    private val uploadMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Uploads local files to a page the way a person picking them would: finds the upload element ([selector], a CSS
     * point [x]/[y], a viewport fraction [fx]/[fy], or the page's only file input), arms this tab's file chooser and
     * real-taps the element, so the site's own chooser receives the files without a picker. A hidden file input is
     * shown on top just for the tap. [method] "auto" falls back to building the files inside the page (assigning a
     * file input, or a drop event on a drag-and-drop area) when no chooser opens; "chooser"/"drop" force one way.
     */
    suspend fun uploadFiles(
        tabId: String?, paths: List<String>, selector: String? = null, x: Float? = null, y: Float? = null,
        fx: Float? = null, fy: Float? = null, method: String = "auto", timeoutMs: Long = 10_000
    ): Result<JSONObject> = runCatching {
        require(method in setOf("auto", "chooser", "drop")) { "method must be auto, chooser or drop" }
        val files = resolveUploadFiles(paths)
        uploadMutex.withLock {
            val tab = withContext(Dispatchers.Main) { if (tabId.isNullOrBlank()) getActiveTab() else tabs.find { it.id == tabId } }
                ?: error("Tab not found")
            val wv = tab.webView ?: error("WebView not initialized for tab")
            val located = JSONObject(evaluateJs(tab.id, uploadLocateScript(selector, x, y, fx, fy)).getOrThrow())
            require(located.optBoolean("ok")) { located.optString("error").ifBlank { "Could not find the upload element" } }
            val result = JSONObject().put("files", JSONArray(files.map { it.name })).put("target", located.optString("tag"))
                .put("file_input", located.optBoolean("file_input"))
            try {
                if (method != "drop" && located.optBoolean("tappable", true)) {
                    val picked = CompletableDeferred<JSONObject>()
                    pendingChooser = PendingChooser(wv, files.map { Uri.fromFile(it) }, picked)
                    try {
                        dispatchTap(tab.id, located.getDouble("fx").toFloat(), located.getDouble("fy").toFloat()).getOrThrow()
                        val info = withTimeoutOrNull(timeoutMs) { picked.await() }
                        if (info != null) {
                            result.put("method", "chooser").put("given", info.getInt("given")).put("multiple", info.getBoolean("multiple"))
                                .put("accept", info.getJSONArray("accept"))
                            if (info.getInt("given") < files.size) result.put("note", "The page takes one file at a time; only the first was given")
                            return@withLock result
                        }
                    } finally {
                        if (pendingChooser?.result === picked) pendingChooser = null
                    }
                    require(method == "auto") {
                        "The page did not open a file chooser within ${timeoutMs / 1000} s. Point at the element that opens it (its upload button or <input type=file>), or use method \"drop\" for a drag-and-drop area."
                    }
                }
                require(files.sumOf { it.length() } <= MAX_IN_PAGE_UPLOAD_BYTES) {
                    "No file chooser opened, and the files are too large to build inside the page (25 MiB). Point at the element that opens the file chooser."
                }
                val payload = JSONArray(files.map { file ->
                    JSONObject().put("name", file.name)
                        .put("type", android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream")
                        .put("data", android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP))
                })
                val done = JSONObject(evaluateJs(tab.id, uploadInPageScript(payload)).getOrThrow())
                require(done.optBoolean("ok")) { done.optString("error").ifBlank { "In-page upload failed" } }
                result.put("method", done.getString("method")).put("given", done.getInt("given"))
                    .put("note", "No file chooser opened; the files were built inside the page. Some sites ignore that, so check the page shows them.")
            } finally {
                evaluateJs(tab.id, "window.__agUploadRestore&&window.__agUploadRestore();delete window.__agUploadTarget;true")
            }
        }
    }

    private fun resolveUploadFiles(paths: List<String>): List<File> {
        require(paths.size in 1..20) { "Pass 1–20 file paths" }
        val context = appContext ?: error("Browser is not initialized")
        val home = com.example.gemini.data.local.LocalEnvironmentManager.getHomeDir(context).canonicalFile
        val roots = listOf(home, File("/sdcard").canonicalFile, File("/storage/emulated/0").canonicalFile)
        return paths.map { path ->
            val raw = when {
                path == "~" || path.startsWith("~/") -> File(home, path.removePrefix("~").removePrefix("/"))
                File(path).isAbsolute -> File(path)
                else -> File(home, path)
            }
            val file = raw.canonicalFile
            require(roots.any { file.path.startsWith(it.path + File.separator) }) { "File must be inside the terminal home or shared storage: $path" }
            require(file.isFile) { "File not found: $path" }
            file
        }
    }

    /** Finds the upload element, makes it tappable and returns its centre as viewport fractions (see dispatchTap). */
    private fun uploadLocateScript(selector: String?, x: Float?, y: Float?, fx: Float?, fy: Float?): String {
        fun num(v: Float?) = v?.toString() ?: "null"
        return """
        (function(sel, px, py, ffx, ffy) {
          const shown = el => { const r = el.getBoundingClientRect(), s = getComputedStyle(el);
            return r.width >= 4 && r.height >= 4 && s.visibility !== 'hidden' && s.display !== 'none' && parseFloat(s.opacity || '1') > 0.05; };
          const name = el => el.id ? '#' + el.id : el.name ? el.tagName.toLowerCase() + '[name="' + el.name + '"]' : el.tagName.toLowerCase();
          const v = window.visualViewport;
          let el = null;
          if (sel) { el = document.querySelector(sel); if (!el) return {ok:false, error:'No element matches ' + sel}; }
          else if (px != null) el = document.elementFromPoint(px, py);
          else if (ffx != null) el = document.elementFromPoint((v ? v.offsetLeft : 0) + ffx * (v ? v.width : innerWidth), (v ? v.offsetTop : 0) + ffy * (v ? v.height : innerHeight));
          else {
            const inputs = [...document.querySelectorAll('input[type=file]')].filter(i => !i.disabled);
            if (!inputs.length) return {ok:false, error:'No file input on this page. Pass the selector (or x/y) of its upload button.'};
            if (inputs.length > 1) return {ok:false, error:'Several file inputs on this page; pass a selector, e.g. ' + inputs.slice(0, 8).map(name).join(', ')};
            el = inputs[0];
          }
          if (!el) return {ok:false, error:'No element at that point'};
          const input = el.matches('input[type=file]') ? el : (el.control && el.control.matches && el.control.matches('input[type=file]') ? el.control : null);
          window.__agUploadTarget = el;
          const base = {ok:true, tag:el.tagName.toLowerCase(), file_input:!!input, multiple:!!(input && input.multiple), accept:input ? input.accept : ''};
          let overlaid = false;
          if (input && !shown(el)) {
            // A hidden file input: lay it over the page just for the tap, restored afterwards
            const saved = input.getAttribute('style');
            window.__agUploadRestore = () => { if (saved === null) input.removeAttribute('style'); else input.setAttribute('style', saved); delete window.__agUploadRestore; };
            input.setAttribute('style', (saved || '') + ';position:fixed!important;left:0!important;top:0!important;width:100vw!important;height:100vh!important;' +
              'opacity:0.01!important;z-index:2147483647!important;display:block!important;visibility:visible!important;pointer-events:auto!important');
            el = input; overlaid = true; window.__agUploadTarget = input;
            if (!shown(input)) { window.__agUploadRestore(); return Object.assign(base, {tappable:false}); }
          } else el.scrollIntoView({block:'center', inline:'center', behavior:'instant'});
          const r = el.getBoundingClientRect();
          const cx = (r.left + r.width / 2 - (v ? v.offsetLeft : 0)) / (v ? v.width : innerWidth);
          const cy = (r.top + r.height / 2 - (v ? v.offsetTop : 0)) / (v ? v.height : innerHeight);
          if (!(cx >= 0 && cx <= 1 && cy >= 0 && cy <= 1)) return Object.assign(base, {tappable:false});
          return Object.assign(base, {tappable:true, overlaid, fx:cx, fy:cy});
        })(${selector?.let { JSONObject.quote(it) } ?: "null"}, ${num(x)}, ${num(y)}, ${num(fx)}, ${num(fy)})
        """.trimIndent()
    }

    /** Fallback without a chooser: assigns the files to the file input, or drops them on a drag-and-drop area. */
    private fun uploadInPageScript(files: JSONArray) = """
        (function(files) {
          const el = window.__agUploadTarget;
          if (!el || !el.isConnected) return {ok:false, error:'The upload element is gone'};
          const input = el.matches('input[type=file]') ? el : (el.control && el.control.matches && el.control.matches('input[type=file]') ? el.control : null);
          const dt = new DataTransfer();
          for (const f of (input && !input.multiple) ? files.slice(0, 1) : files) {
            const bin = atob(f.data), bytes = new Uint8Array(bin.length);
            for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
            dt.items.add(new File([bytes], f.name, {type:f.type, lastModified:Date.now()}));
          }
          if (input) {
            input.files = dt.files;
            input.dispatchEvent(new Event('input', {bubbles:true}));
            input.dispatchEvent(new Event('change', {bubbles:true}));
            return {ok:true, method:'assign', given:dt.files.length};
          }
          for (const type of ['dragenter', 'dragover', 'drop']) el.dispatchEvent(new DragEvent(type, {bubbles:true, cancelable:true, dataTransfer:dt}));
          return {ok:true, method:'drop', given:dt.files.length};
        })($files)
    """.trimIndent()

    /**
     * Sends a real key press (e.g. KeyEvent.KEYCODE_ESCAPE) to the WebView.
     */
    suspend fun dispatchKey(tabId: String?, keyCode: Int): Result<Boolean> = withContext(Dispatchers.Main) {
        val tab = (if (tabId.isNullOrBlank()) getActiveTab() else tabs.find { it.id == tabId })
            ?: return@withContext Result.failure(Exception("Tab not found"))
        val wv = tab.webView ?: return@withContext Result.failure(Exception("WebView not initialized for tab"))
        val now = SystemClock.uptimeMillis()
        wv.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        wv.dispatchKeyEvent(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0))
        Result.success(true)
    }

    /**
     * Retrieves captured console logs for a tab.
     */
    fun getConsoleLogs(
        tabId: String? = null,
        levelFilter: String? = null,
        limit: Int = MAX_LOGS_PER_QUERY
    ): List<BrowserConsoleMessage> {
        val tab = getTab(tabId) ?: return emptyList()
        val all = tab.consoleLogs.toList()
        val filtered = if (!levelFilter.isNullOrBlank() && levelFilter != "ALL") {
            all.filter { it.level.equals(levelFilter, ignoreCase = true) }
        } else {
            all
        }
        return filtered.takeLast(limit.coerceIn(1, 300))
    }

    /**
     * Retrieves captured network and HTTP errors for a tab.
     */
    fun getNetworkErrors(
        tabId: String? = null,
        limit: Int = MAX_LOGS_PER_QUERY
    ): List<BrowserNetworkError> {
        val tab = getTab(tabId) ?: return emptyList()
        return tab.networkErrors.toList().takeLast(limit.coerceIn(1, 200))
    }
}
