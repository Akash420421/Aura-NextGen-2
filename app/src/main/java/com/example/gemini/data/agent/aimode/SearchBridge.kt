package com.example.gemini.data.agent.aimode

import android.util.Log
import com.example.gemini.data.live.ChatContextBridge
import com.example.gemini.ui.browser.BrowserIdentity
import com.example.gemini.ui.browser.BrowserSessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

enum class SearchStatus {
    IDLE,
    LOADING,
    NEEDS_SIGNIN,
    NEEDS_VERIFY,
    READY,
    ERROR
}

data class SearchBridgeState(
    val status: SearchStatus = SearchStatus.IDLE,
    val models: List<SearchModel> = SearchPageScript.staticModels,
    val error: String? = null,
    val currentUrl: String = SearchPreferences.DEFAULT_URL,
    val turnError: String? = null
)

/** Abstraction over the hidden WebView tab so `SearchBridge` stays decoupled and unit-testable. */
interface SearchPageDriver {
    fun openHiddenTab(url: String): String
    fun closeTab(tabId: String)
    fun getTabUrl(tabId: String): String?
    fun isTabLoading(tabId: String): Boolean
    fun getTabError(tabId: String): String?
    fun isGoogleSignInUrl(url: String?): Boolean
    fun navigateTab(tabId: String, url: String): Boolean
    fun presentTab(tabId: String): Boolean
    suspend fun evaluateJs(tabId: String, script: String): Result<String>
    fun clearSession() {}
}

/** Real hidden-tab driver backed by `BrowserSessionManager` with Google Sign-In & CAPTCHA JS guardrails. */
class BrowserTabSearchDriver(
    private val manager: BrowserSessionManager = BrowserSessionManager.instance
) : SearchPageDriver {

    override fun openHiddenTab(url: String): String =
        manager.addNewTab(
            url = url,
            title = "Search",
            activate = false,
            desktopMode = true
        ).id

    override fun closeTab(tabId: String) {
        manager.closeTab(tabId)
    }

    override fun getTabUrl(tabId: String): String? = manager.findTabExact(tabId)?.url

    override fun isTabLoading(tabId: String): Boolean = manager.findTabExact(tabId)?.isLoading ?: false

    override fun getTabError(tabId: String): String? =
        manager.findTabExact(tabId)?.lastError?.description?.takeIf { it.isNotBlank() }

    override fun isGoogleSignInUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return BrowserIdentity.isGoogleSignInUrl(url) ||
            url.contains("accounts.google.", ignoreCase = true)
    }

    override fun navigateTab(tabId: String, url: String): Boolean {
        val tab = manager.findTabExact(tabId) ?: return false
        manager.openUrl(url = url, tabId = tab.id, newTab = false, desktopMode = true)
        return true
    }

    override fun presentTab(tabId: String): Boolean {
        val ok = manager.switchTab(tabId)
        if (ok) {
            ChatContextBridge.requestViewMode("BROWSER")
        }
        return ok
    }

    override suspend fun evaluateJs(tabId: String, script: String): Result<String> {
        if (manager.findTabExact(tabId) == null) {
            return Result.failure(IllegalStateException("Search tab was closed"))
        }
        val currentUrl = getTabUrl(tabId)
        if (isGoogleSignInUrl(currentUrl)) {
            return Result.failure(IllegalStateException("Google sign-in required; JS injection blocked"))
        }
        if (SearchPageScript.isCaptchaOrSorryUrl(currentUrl)) {
            return Result.failure(IllegalStateException("Google verification (CAPTCHA) required; JS injection blocked"))
        }
        if (!SearchPageScript.isGoogleSearchHost(currentUrl)) {
            return Result.failure(IllegalStateException("Google Search AI Mode is not active; JS skipped"))
        }
        return manager.evaluateJs(tabId, script)
    }

    override fun clearSession() {
        val origins = linkedSetOf(
            "https://www.google.com",
            "https://google.com",
            "https://accounts.google.com",
            "https://www.google.co.in",
            "https://google.co.in",
            "https://www.google.co.uk",
            "https://google.co.uk",
            "https://www.google.com.au",
            "https://www.google.de",
            "https://www.google.fr",
            "https://www.google.ca",
            "https://www.google.co.jp"
        )
        runCatching {
            val cm = android.webkit.CookieManager.getInstance()
            val ws = runCatching { android.webkit.WebStorage.getInstance() }.getOrNull()
            for (origin in origins) {
                val raw = cm.getCookie(origin).orEmpty()
                val host = android.net.Uri.parse(origin).host.orEmpty()
                val rootHost = host.removePrefix("www.")
                raw.split(';').forEach { pair ->
                    val name = pair.substringBefore('=').trim()
                    if (name.isNotEmpty()) {
                        cm.setCookie(origin, "$name=; Max-Age=0; path=/; Secure")
                        cm.setCookie(origin, "$name=; Max-Age=0; path=/")
                        if (host.isNotEmpty()) {
                            cm.setCookie(origin, "$name=; Max-Age=0; domain=.$host; path=/; Secure")
                            cm.setCookie(origin, "$name=; Max-Age=0; domain=$host; path=/; Secure")
                        }
                        if (rootHost.isNotEmpty() && rootHost != host) {
                            cm.setCookie(origin, "$name=; Max-Age=0; domain=.$rootHost; path=/; Secure")
                        }
                    }
                }
                ws?.deleteOrigin(origin)
            }
            cm.flush()
        }
    }
}

interface SearchClient {
    val state: StateFlow<SearchBridgeState>
    val deltas: SharedFlow<SearchDelta>
    val thoughts: SharedFlow<SearchThoughtUpdate>
    val sources: SharedFlow<SearchSourcesEvent>
    val images: SharedFlow<SearchImagesEvent>
    val done: SharedFlow<Long>

    suspend fun ensurePage(url: String? = null): Boolean
    fun send(text: String, onTurnId: (Long) -> Unit = {}): Long
    suspend fun cancelActiveTurn()
    suspend fun newThread(): Boolean
    suspend fun refreshModels(): List<SearchModel>
    suspend fun setModel(modelId: String): Boolean
    suspend fun setTool(tool: SearchTool): Boolean
    fun openInBrowser(url: String? = null)
    fun signOut()
    fun clearTurnError()
    fun dispose()
}

class SearchBridge(
    private val scope: CoroutineScope,
    private val prefs: SearchSettingsStore,
    private val driver: SearchPageDriver = BrowserTabSearchDriver()
) : SearchClient {

    private val _state = MutableStateFlow(SearchBridgeState(currentUrl = prefs.pageUrl.value))
    override val state: StateFlow<SearchBridgeState> = _state.asStateFlow()

    private val _deltas = MutableSharedFlow<SearchDelta>(extraBufferCapacity = 128)
    override val deltas: SharedFlow<SearchDelta> = _deltas.asSharedFlow()

    private val _thoughts = MutableSharedFlow<SearchThoughtUpdate>(extraBufferCapacity = 32)
    override val thoughts: SharedFlow<SearchThoughtUpdate> = _thoughts.asSharedFlow()

    private val _sources = MutableSharedFlow<SearchSourcesEvent>(extraBufferCapacity = 16)
    override val sources: SharedFlow<SearchSourcesEvent> = _sources.asSharedFlow()

    private val _images = MutableSharedFlow<SearchImagesEvent>(extraBufferCapacity = 16)
    override val images: SharedFlow<SearchImagesEvent> = _images.asSharedFlow()

    private val _done = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    override val done: SharedFlow<Long> = _done.asSharedFlow()

    private val ensureMutex = Mutex()
    private val turnSeq = AtomicLong(0L)
    private var tabId: String? = null
    private var pollJob: Job? = null
    private var appliedModelId: String? = null
    private var attemptedModelId: String? = null

    override suspend fun ensurePage(url: String?): Boolean = ensureMutex.withLock {
        val candidate = url?.takeIf { it.isNotBlank() }?.let(SearchPreferences::normalizeUrl)
        val target = when {
            candidate != null && SearchPreferences.isValidGoogleSearchUrl(candidate) -> candidate
            SearchPreferences.isValidGoogleSearchUrl(prefs.pageUrl.value) -> prefs.pageUrl.value
            else -> SearchPreferences.DEFAULT_URL
        }
        updateStatus(SearchStatus.LOADING, error = null, url = target)

        val current = tabId
        val activeTab = if (current != null && driver.getTabUrl(current) != null) {
            if (url != null && driver.getTabUrl(current) != target) {
                appliedModelId = null
                attemptedModelId = null
                driver.navigateTab(current, target)
            }
            current
        } else {
            appliedModelId = null
            attemptedModelId = null
            driver.openHiddenTab(target).also { tabId = it }
        }

        // Wait up to 18s for initial load / redirect resolution
        repeat(36) {
            delay(500L)
            val tabUrl = driver.getTabUrl(activeTab)
            if (driver.isGoogleSignInUrl(tabUrl)) {
                updateStatus(SearchStatus.NEEDS_SIGNIN, "Sign in to Google to use Search AI Mode.", tabUrl.orEmpty())
                return@withLock false
            }
            if (SearchPageScript.isCaptchaOrSorryUrl(tabUrl)) {
                updateStatus(SearchStatus.NEEDS_VERIFY, "Google verification (CAPTCHA) required — tap Verify to complete in browser.", tabUrl.orEmpty())
                return@withLock false
            }
            val err = driver.getTabError(activeTab)
            if (!err.isNullOrBlank()) {
                updateStatus(SearchStatus.ERROR, err, tabUrl ?: target)
                return@withLock false
            }
            if (!driver.isTabLoading(activeTab) && SearchPageScript.isGoogleSearchHost(tabUrl)) {
                driver.evaluateJs(activeTab, SearchPageScript.bridgeInitScript())
                updateStatus(SearchStatus.READY, error = null, url = tabUrl.orEmpty())
                return@withLock true
            }
        }
        val finalUrl = driver.getTabUrl(activeTab).orEmpty()
        when {
            driver.isGoogleSignInUrl(finalUrl) -> {
                updateStatus(SearchStatus.NEEDS_SIGNIN, "Sign in to Google to use Search AI Mode.", finalUrl)
                false
            }
            SearchPageScript.isCaptchaOrSorryUrl(finalUrl) -> {
                updateStatus(SearchStatus.NEEDS_VERIFY, "Google verification (CAPTCHA) required — tap Verify to complete in browser.", finalUrl)
                false
            }
            SearchPageScript.isGoogleSearchHost(finalUrl) -> {
                driver.evaluateJs(activeTab, SearchPageScript.bridgeInitScript())
                updateStatus(SearchStatus.READY, error = null, url = finalUrl)
                true
            }
            else -> {
                updateStatus(SearchStatus.ERROR, "Timed out loading Google Search AI Mode.", finalUrl.ifBlank { target })
                false
            }
        }
    }

    override fun send(text: String, onTurnId: (Long) -> Unit): Long {
        val myTurn = turnSeq.incrementAndGet()
        onTurnId(myTurn)
        pollJob?.cancel()
        pollJob = scope.launch {
            try {
                _state.value = _state.value.copy(turnError = null)
                val ready = if (_state.value.status == SearchStatus.READY && tabId != null) true else ensurePage()
                if (myTurn != turnSeq.get()) return@launch
                if (!ready) {
                    _done.emit(myTurn)
                    return@launch
                }
                val activeTab = tabId ?: run {
                    failTurn("Search tab missing.", myTurn)
                    _done.emit(myTurn)
                    return@launch
                }

                driver.evaluateJs(activeTab, SearchPageScript.bridgeInitScript())

                val desiredModel = prefs.selectedModelId.value.trim().lowercase()
                val shouldApplyModel = desiredModel.isNotEmpty() &&
                    desiredModel != appliedModelId &&
                    desiredModel != attemptedModelId &&
                    (appliedModelId != null || desiredModel != SearchPreferences.DEFAULT_MODEL_ID)
                if (shouldApplyModel) {
                    driver.evaluateJs(activeTab, SearchPageScript.openToolsMenuScript())
                    delay(220L)
                    val mRes = SearchPageScript.parseScriptResult(
                        driver.evaluateJs(activeTab, SearchPageScript.setModelScript(desiredModel)).getOrNull().orEmpty()
                    )
                    delay(150L)
                    driver.evaluateJs(activeTab, SearchPageScript.closeMenuScript())
                    attemptedModelId = desiredModel
                    if (mRes.ok) appliedModelId = desiredModel
                }

                val tool = prefs.selectedTool.value
                if (tool != SearchTool.NONE) {
                    driver.evaluateJs(activeTab, SearchPageScript.openToolsMenuScript())
                    delay(200L)
                    driver.evaluateJs(activeTab, SearchPageScript.toggleToolScript(tool))
                    delay(180L)
                    driver.evaluateJs(activeTab, SearchPageScript.closeMenuScript())
                }

                if (myTurn != turnSeq.get()) return@launch
                // 1) Record baseline turn count & clear stale event queue BEFORE arming capture
                val rawSendRes = driver.evaluateJs(activeTab, SearchPageScript.sendScript(text)).getOrNull().orEmpty()
                val sendRes = SearchPageScript.parseScriptResult(rawSendRes)
                val (preTurns, preLastText) = SearchPageScript.parseSendBaseline(rawSendRes)
                if (!sendRes.ok) {
                    if (sendRes.captcha) {
                        updateStatus(SearchStatus.NEEDS_VERIFY, sendRes.error ?: "Google verification (CAPTCHA) required.")
                    } else {
                        failTurn(sendRes.error ?: "Could not fill Search composer.", myTurn)
                    }
                    _done.emit(myTurn)
                    return@launch
                }

                // 2) Start capture observer/timer strictly after baseline is recorded
                val capRes = driver.evaluateJs(activeTab, SearchPageScript.captureScript()).getOrNull().orEmpty().trim().trim('"')
                if (capRes != "ok") {
                    driver.evaluateJs(activeTab, SearchPageScript.disarmCaptureScript())
                    failTurn(capRes.ifBlank { "Could not attach Search capture bridge." }, myTurn)
                    _done.emit(myTurn)
                    return@launch
                }

                delay(120L)
                if (myTurn != turnSeq.get()) {
                    driver.evaluateJs(activeTab, SearchPageScript.disarmCaptureScript())
                    return@launch
                }
                // 3) Submit prompt
                val subRes = SearchPageScript.parseScriptResult(
                    driver.evaluateJs(activeTab, SearchPageScript.submitScript()).getOrNull().orEmpty()
                )
                if (!subRes.ok) {
                    driver.evaluateJs(activeTab, SearchPageScript.disarmCaptureScript())
                    if (subRes.captcha) {
                        updateStatus(SearchStatus.NEEDS_VERIFY, subRes.error ?: "Google verification (CAPTCHA) required.")
                    } else {
                        failTurn(subRes.error ?: "Could not submit prompt.", myTurn)
                    }
                    _done.emit(myTurn)
                    return@launch
                }

                pollForEvents(activeTab, myTurn, preTurns, preLastText)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (myTurn == turnSeq.get()) {
                    failTurn(t.message ?: "Search bridge error.", myTurn)
                    _done.emit(myTurn)
                }
            }
        }
        return myTurn
    }

    private suspend fun pollForEvents(activeTab: String, myTurn: Long, preTurns: Int = 0, preLastText: String = "") {
        var finished = false
        var deadTicks = 0
        var reinjectCount = 0
        repeat(300) {
            delay(500L)
            if (myTurn != turnSeq.get()) return
            val url = driver.getTabUrl(activeTab)
            if (driver.isGoogleSignInUrl(url)) {
                updateStatus(SearchStatus.NEEDS_SIGNIN, "Google sign-in required.", url.orEmpty())
                _done.emit(myTurn)
                return
            }
            if (SearchPageScript.isCaptchaOrSorryUrl(url)) {
                updateStatus(SearchStatus.NEEDS_VERIFY, "Google verification (CAPTCHA) required — tap Verify to complete in browser.", url.orEmpty())
                _done.emit(myTurn)
                return
            }
            val raw = driver.evaluateJs(activeTab, SearchPageScript.drainEventsScript()).getOrNull().orEmpty()
            val events = SearchPageScript.parseEventBatch(raw)
            if (myTurn != turnSeq.get()) return
            for (ev in events) {
                when (ev) {
                    is SearchBridgeEvent.Delta -> _deltas.emit(ev.delta.copy(turnId = myTurn))
                    is SearchBridgeEvent.Thought -> _thoughts.emit(ev.update.copy(turnId = myTurn))
                    is SearchBridgeEvent.Sources -> _sources.emit(SearchSourcesEvent(ev.items, myTurn))
                    is SearchBridgeEvent.Images -> _images.emit(SearchImagesEvent(ev.items, myTurn))
                    is SearchBridgeEvent.Error -> {
                        if (ev.captcha) {
                            updateStatus(SearchStatus.NEEDS_VERIFY, ev.message)
                        } else {
                            failTurn(ev.message, myTurn)
                        }
                    }
                    SearchBridgeEvent.Done -> finished = true
                }
            }
            if (finished) {
                _done.emit(myTurn)
                return
            }
            if (!driver.isTabLoading(activeTab)) {
                val alive = driver.evaluateJs(activeTab, SearchPageScript.captureAliveScript()).getOrNull()?.trim()
                if (alive == "1" || alive == "\"1\"") {
                    deadTicks = 0
                } else {
                    deadTicks++
                    if (deadTicks >= 2 && reinjectCount < 2 && SearchPageScript.isGoogleSearchHost(url)) {
                        reinjectCount++
                        deadTicks = 0
                        driver.evaluateJs(activeTab, SearchPageScript.bridgeInitScript())
                        driver.evaluateJs(activeTab, SearchPageScript.rearmCaptureScript(preTurns, preLastText))
                        driver.evaluateJs(activeTab, SearchPageScript.captureScript())
                    } else if (deadTicks >= 6) {
                        failTurn("Search page reloaded or stopped responding.", myTurn)
                        _done.emit(myTurn)
                        return
                    }
                }
            }
        }
        if (myTurn == turnSeq.get()) {
            failTurn("Timed out waiting for Google AI Mode reply.", myTurn)
            _done.emit(myTurn)
        }
    }

    override suspend fun cancelActiveTurn() {
        turnSeq.incrementAndGet()
        pollJob?.cancel()
        pollJob = null
        val activeTab = tabId ?: return
        runCatching {
            driver.evaluateJs(activeTab, SearchPageScript.stopScript())
            driver.evaluateJs(activeTab, SearchPageScript.disarmCaptureScript())
        }
    }

    override suspend fun newThread(): Boolean {
        val activeTab = tabId ?: return ensurePage(prefs.pageUrl.value)
        appliedModelId = null
        attemptedModelId = null
        val res = SearchPageScript.parseScriptResult(
            driver.evaluateJs(activeTab, SearchPageScript.newThreadScript()).getOrNull().orEmpty()
        )
        return if (res.ok) true else ensurePage(prefs.pageUrl.value)
    }

    override suspend fun refreshModels(): List<SearchModel> {
        val activeTab = tabId ?: return SearchPageScript.staticModels.also {
            _state.value = _state.value.copy(models = it)
        }
        if (_state.value.status != SearchStatus.READY) return _state.value.models
        driver.evaluateJs(activeTab, SearchPageScript.openToolsMenuScript())
        delay(220L)
        val raw = driver.evaluateJs(activeTab, SearchPageScript.modelsScript()).getOrNull().orEmpty()
        driver.evaluateJs(activeTab, SearchPageScript.closeMenuScript())
        val parsed = SearchPageScript.parseModelsJson(raw)
        val merged = if (parsed.isNotEmpty()) parsed else SearchPageScript.staticModels
        _state.value = _state.value.copy(models = merged)
        return merged
    }

    override suspend fun setModel(modelId: String): Boolean {
        val norm = modelId.trim().lowercase()
        prefs.setSelectedModelId(modelId)
        attemptedModelId = null
        appliedModelId = null
        val activeTab = tabId ?: return false
        if (_state.value.status != SearchStatus.READY) return false
        driver.evaluateJs(activeTab, SearchPageScript.openToolsMenuScript())
        delay(220L)
        val res = SearchPageScript.parseScriptResult(
            driver.evaluateJs(activeTab, SearchPageScript.setModelScript(modelId)).getOrNull().orEmpty()
        )
        delay(180L)
        driver.evaluateJs(activeTab, SearchPageScript.closeMenuScript())
        attemptedModelId = norm
        if (res.ok) appliedModelId = norm
        return res.ok
    }

    override suspend fun setTool(tool: SearchTool): Boolean {
        prefs.setSelectedTool(tool)
        val activeTab = tabId ?: return false
        if (_state.value.status != SearchStatus.READY) return false
        driver.evaluateJs(activeTab, SearchPageScript.openToolsMenuScript())
        delay(200L)
        val res = SearchPageScript.parseScriptResult(
            driver.evaluateJs(activeTab, SearchPageScript.toggleToolScript(tool)).getOrNull().orEmpty()
        )
        delay(150L)
        driver.evaluateJs(activeTab, SearchPageScript.closeMenuScript())
        return res.ok
    }

    override fun openInBrowser(url: String?) {
        val candidate = url?.takeIf { it.isNotBlank() }?.let(SearchPreferences::normalizeUrl)
        val safeUrl = candidate?.takeIf {
            SearchPreferences.isValidGoogleSearchUrl(it) ||
                driver.isGoogleSignInUrl(it) ||
                SearchPageScript.isCaptchaOrSorryUrl(it)
        }
        val activeTab = tabId
        if (activeTab != null && driver.getTabUrl(activeTab) != null) {
            if (safeUrl != null && driver.getTabUrl(activeTab) != safeUrl) {
                appliedModelId = null
                attemptedModelId = null
                driver.navigateTab(activeTab, safeUrl)
            }
            driver.presentTab(activeTab)
        } else {
            val target = safeUrl ?: prefs.pageUrl.value
            val newId = driver.openHiddenTab(target)
            tabId = newId
            appliedModelId = null
            attemptedModelId = null
            driver.presentTab(newId)
        }
    }

    override fun signOut() {
        turnSeq.incrementAndGet()
        pollJob?.cancel()
        pollJob = null
        appliedModelId = null
        attemptedModelId = null
        driver.clearSession()
        tabId?.let { driver.closeTab(it) }
        tabId = null
        updateStatus(SearchStatus.NEEDS_SIGNIN, "Signed out of Google Search AI Mode.")
    }

    override fun clearTurnError() {
        _state.value = _state.value.copy(turnError = null)
    }

    override fun dispose() {
        turnSeq.incrementAndGet()
        pollJob?.cancel()
        pollJob = null
        tabId?.let { driver.closeTab(it) }
        tabId = null
    }

    private fun failTurn(message: String, myTurn: Long) {
        if (myTurn == turnSeq.get()) {
            _state.value = _state.value.copy(turnError = message)
        }
    }

    private fun updateStatus(status: SearchStatus, error: String?, url: String = _state.value.currentUrl) {
        Log.d("SearchBridge", "status=$status url=$url err=${error.orEmpty()}")
        _state.value = _state.value.copy(status = status, error = error, currentUrl = url)
    }
}
