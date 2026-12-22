package com.example.gemini.data.agent.aistudio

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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

enum class Status {
    IDLE,
    LOADING,
    NEEDS_SIGNIN,
    READY,
    ERROR
}

data class AiStudioBridgeState(
    val status: Status = Status.IDLE,
    val models: List<AiStudioModel> = AiStudioPageScript.staticModels,
    val plan: String? = null,
    val error: String? = null,
    val currentUrl: String = AiStudioPreferences.DEFAULT_URL,
    /** Non-null when the page is fine but the latest send/reply failed (shown inline in chat). */
    val turnError: String? = null,
    /** True when an AI Studio project with Code/Export ZIP controls is currently open. */
    val hasExportableProject: Boolean = false
)

/** Abstraction over the hidden WebView tab so `AiStudioBridge` stays decoupled and testable. */
interface AiStudioPageDriver {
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

/** Real hidden-tab driver backed by `BrowserSessionManager` with Google sign-in JS guardrails. */
class BrowserTabAiStudioDriver(
    private val manager: BrowserSessionManager = BrowserSessionManager.instance
) : AiStudioPageDriver {

    override fun openHiddenTab(url: String): String {
        return manager.addNewTab(
            url = url,
            title = "AI Studio",
            activate = false,
            desktopMode = true
        ).id
    }

    override fun closeTab(tabId: String) {
        manager.closeTab(tabId)
    }

    override fun getTabUrl(tabId: String): String? {
        return manager.findTabExact(tabId)?.url
    }

    override fun isTabLoading(tabId: String): Boolean {
        return manager.findTabExact(tabId)?.isLoading ?: false
    }

    override fun getTabError(tabId: String): String? {
        return manager.findTabExact(tabId)?.lastError?.description?.takeIf { it.isNotBlank() }
    }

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
            return Result.failure(IllegalStateException("AI Studio tab was closed"))
        }
        val currentUrl = getTabUrl(tabId)
        if (isGoogleSignInUrl(currentUrl)) {
            return Result.failure(IllegalStateException("Google sign-in required; JS injection blocked"))
        }
        if (currentUrl.isNullOrBlank() || !currentUrl.contains("aistudio.google.com", ignoreCase = true)) {
            return Result.failure(IllegalStateException("AI Studio page is not active; JS injection skipped"))
        }
        return manager.evaluateJs(tabId, script)
    }

    override fun clearSession() {
        val origins = listOf(
            "https://aistudio.google.com",
            "https://accounts.google.com",
            "https://google.com"
        )
        runCatching {
            val cm = android.webkit.CookieManager.getInstance()
            for (origin in origins) {
                val raw = cm.getCookie(origin).orEmpty()
                val host = android.net.Uri.parse(origin).host.orEmpty()
                raw.split(';').forEach { pair ->
                    val name = pair.substringBefore('=').trim()
                    if (name.isNotEmpty()) {
                        cm.setCookie(origin, "$name=; Max-Age=0; path=/; Secure")
                        cm.setCookie(origin, "$name=; Max-Age=0; path=/")
                        if (host.isNotEmpty()) {
                            cm.setCookie(origin, "$name=; Max-Age=0; domain=.$host; path=/; Secure")
                            cm.setCookie(origin, "$name=; Max-Age=0; domain=$host; path=/; Secure")
                        }
                    }
                }
            }
            cm.flush()
        }
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching {
                    android.webkit.WebStorage.getInstance().deleteOrigin("https://aistudio.google.com")
                }
            }
        }
    }
}

private val emptyThoughtFlow = MutableSharedFlow<AiStudioThoughtUpdate>()

/** Bridge contract consumed by `AiStudioChatBackend` (implemented by `AiStudioBridge` and test fakes). */
interface AiStudioClient {
    val state: StateFlow<AiStudioBridgeState>
    val deltas: SharedFlow<String>
    val thoughts: SharedFlow<AiStudioThoughtUpdate>
        get() = emptyThoughtFlow
    val done: SharedFlow<Unit>
    suspend fun ensurePage(url: String = AiStudioPreferences.DEFAULT_URL): Boolean
    suspend fun navigateTo(url: String): Boolean
    fun openInBrowser()
    fun openImportInBrowser() { openInBrowser() }
    fun returnToLanding() {}
    fun send(text: String)
    fun cancelActiveTurn()
    suspend fun refreshModels(): List<AiStudioModel>
    fun setModel(id: String)
    fun setMode(mode: AiStudioMode) {}
    suspend fun refreshPlan(): String?
    suspend fun signOut() {}
    suspend fun attachFiles(files: List<AiStudioFilePayload>): Result<Int> = Result.success(0)
    suspend fun loadGitHubRepos(query: String = ""): Result<Pair<Boolean, List<AiStudioGitHubRepo>>> =
        Result.success(false to emptyList())
    suspend fun importGitHubRepo(repo: AiStudioGitHubRepo): Result<Unit> = Result.success(Unit)
    fun openGitHubOAuthInBrowser() { openImportInBrowser() }
    suspend fun loadVersions(): Result<List<AiStudioVersionItem>> = Result.success(emptyList())
    suspend fun restoreVersion(index: Int): Result<Unit> = Result.success(Unit)
    suspend fun loadInstructions(): Result<String> = Result.success("")
    suspend fun saveInstructions(text: String): Result<Unit> = Result.success(Unit)
    suspend fun loadIntegrations(): Result<List<AiStudioIntegrationItem>> = Result.success(emptyList())
    suspend fun toggleIntegration(index: Int): Result<Unit> = Result.success(Unit)
    suspend fun exportProjectZip(targetDir: java.io.File): Result<java.io.File> =
        Result.failure(IllegalStateException("ZIP export is unavailable"))
    fun closeOverlays() {}
    fun dispose()
}

/**
 * Drives the Google AI Studio Build page inside a single hidden WebView tab.
 *
 * Uses `AiStudioPageScript`'s in-page event queue (`window.__auraAiStudioEvents`) plus
 * `evaluateJs` polling so no `addJavascriptInterface` change is required on `BrowserSessionManager`.
 * Never injects JS on Google sign-in pages (`BrowserIdentity.isGoogleSignInUrl`).
 */
class AiStudioBridge(
    private val scope: CoroutineScope,
    private val prefs: AiStudioSettingsStore,
    private val driver: AiStudioPageDriver = BrowserTabAiStudioDriver()
) : AiStudioClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val pageMutex = Mutex()
    private val modelMutex = Mutex()

    private val _state = MutableStateFlow(
        AiStudioBridgeState(
            currentUrl = prefs.pageUrl.value,
            plan = AiStudioPageScript.sanitizePlan(prefs.cachedPlan.value)
        )
    )
    override val state: StateFlow<AiStudioBridgeState> = _state.asStateFlow()

    private val _deltas = MutableSharedFlow<String>(extraBufferCapacity = 64)
    override val deltas: SharedFlow<String> = _deltas.asSharedFlow()

    private val _thoughts = MutableSharedFlow<AiStudioThoughtUpdate>(extraBufferCapacity = 64)
    override val thoughts: SharedFlow<AiStudioThoughtUpdate> = _thoughts.asSharedFlow()

    private val _done = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    override val done: SharedFlow<Unit> = _done.asSharedFlow()

    @Volatile
    private var tabId: String? = null

    @Volatile
    private var loadedUrl: String? = null

    @Volatile
    private var appliedModelId: String? = null

    @Volatile
    private var appliedMode: AiStudioMode? = null

    @Volatile
    private var activePollJob: Job? = null

    @Volatile
    private var disarmJob: Job? = null

    init {
        scope.launch {
            prefs.pageUrl.drop(1).collect { nextUrl ->
                val normalized = AiStudioPreferences.normalizeUrl(nextUrl)
                // Only reload eagerly if a hidden tab is already alive; never spawn WebView at cold start.
                if (tabId != null && normalized != loadedUrl) {
                    ensurePage(normalized)
                } else {
                    _state.value = _state.value.copy(currentUrl = normalized)
                }
            }
        }
        scope.launch {
            prefs.cachedPlan.collect { cached ->
                val sanitized = AiStudioPageScript.sanitizePlan(cached)
                if (sanitized != null && _state.value.plan.isNullOrBlank()) {
                    _state.value = _state.value.copy(plan = sanitized)
                }
            }
        }
    }

    override suspend fun ensurePage(url: String): Boolean = pageMutex.withLock {
        ensurePageLocked(url)
    }

    private suspend fun ensurePageLocked(url: String): Boolean {
        val targetUrl = AiStudioPreferences.normalizeUrl(url)
        val existingId = tabId
        val existingUrl = if (existingId != null) driver.getTabUrl(existingId) else null

        if (existingId != null && loadedUrl != targetUrl) {
            runCatching { driver.closeTab(existingId) }
            tabId = null
            loadedUrl = null
        } else if (existingId != null && existingUrl != null) {
            if (driver.isGoogleSignInUrl(existingUrl)) {
                // The user may have finished signing in through another tab; retry the target URL here.
                updateStatus(Status.LOADING, error = null, url = targetUrl)
                if (!driver.navigateTab(existingId, targetUrl)) {
                    updateStatus(Status.ERROR, error = "Hidden AI Studio tab was closed", url = targetUrl)
                    return false
                }
                return waitAndInit(existingId, targetUrl, newlyOpened = false)
            }
            if (!isAiStudioHost(existingUrl)) {
                // The shared tab was navigated elsewhere (e.g. GitHub); bring it back to AI Studio.
                updateStatus(Status.LOADING, error = null, url = targetUrl)
                if (!driver.navigateTab(existingId, targetUrl)) {
                    updateStatus(Status.ERROR, error = "Hidden AI Studio tab was closed", url = targetUrl)
                    return false
                }
                return waitAndInit(existingId, targetUrl, newlyOpened = false)
            }
            val tabErr = driver.getTabError(existingId)
            if (tabErr != null && !driver.isTabLoading(existingId)) {
                updateStatus(Status.LOADING, error = null, url = targetUrl)
                driver.navigateTab(existingId, targetUrl)
                return waitAndInit(existingId, targetUrl, newlyOpened = false)
            }
            if (!driver.isTabLoading(existingId) && installBridgeScripts(existingId)) {
                updateStatus(Status.READY, error = null, url = targetUrl)
                return true
            }
            if (driver.isTabLoading(existingId)) {
                return waitAndInit(existingId, targetUrl, newlyOpened = false)
            }
            updateStatus(Status.LOADING, error = null, url = targetUrl)
            driver.navigateTab(existingId, targetUrl)
            return waitAndInit(existingId, targetUrl, newlyOpened = false)
        }

        if (tabId != null && existingUrl == null) {
            runCatching { driver.closeTab(tabId!!) }
            tabId = null
            loadedUrl = null
        }

        updateStatus(Status.LOADING, error = null, url = targetUrl)
        val newTabId = try {
            driver.openHiddenTab(targetUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            updateStatus(Status.ERROR, error = e.message ?: "Failed to open hidden AI Studio tab", url = targetUrl)
            return false
        }

        tabId = newTabId
        loadedUrl = targetUrl
        appliedModelId = null
        return waitAndInit(newTabId, targetUrl, newlyOpened = true)
    }

    private suspend fun waitAndInit(activeTab: String, targetUrl: String, newlyOpened: Boolean): Boolean {
        // Wait up to 25s for page navigation to settle or redirect to Google sign-in.
        var settled = false
        for (tick in 0 until 100) {
            delay(250L)
            val currentUrl = driver.getTabUrl(activeTab)
            if (currentUrl == null) {
                if (tabId == activeTab) {
                    tabId = null
                    loadedUrl = null
                }
                updateStatus(Status.ERROR, error = "Hidden AI Studio tab was closed", url = targetUrl)
                return false
            }
            if (driver.isGoogleSignInUrl(currentUrl)) {
                updateStatus(Status.NEEDS_SIGNIN, error = "Sign in to Google AI Studio to continue.", url = targetUrl)
                return false
            }
            val tabErr = driver.getTabError(activeTab)
            if (tabErr != null && !driver.isTabLoading(activeTab)) {
                updateStatus(Status.ERROR, error = tabErr, url = targetUrl)
                return false
            }
            if (!driver.isTabLoading(activeTab) && tick >= 2) {
                settled = true
                break
            }
        }

        val finalUrl = driver.getTabUrl(activeTab)
        if (finalUrl == null) {
            if (tabId == activeTab) {
                tabId = null
                loadedUrl = null
            }
            updateStatus(Status.ERROR, error = "Hidden AI Studio tab was closed", url = targetUrl)
            return false
        }
        if (driver.isGoogleSignInUrl(finalUrl)) {
            updateStatus(Status.NEEDS_SIGNIN, error = "Sign in to Google AI Studio to continue.", url = targetUrl)
            return false
        }
        val finalError = driver.getTabError(activeTab)
        if (finalError != null) {
            updateStatus(Status.ERROR, error = finalError, url = targetUrl)
            return false
        }
        if (!settled) {
            if (driver.isTabLoading(activeTab)) {
                updateStatus(Status.ERROR, error = "AI Studio page timed out while loading", url = targetUrl)
                return false
            }
            // Page stopped loading but the loop didn't break (e.g. toggled late); proceed if URL is AI Studio.
        }

        if (!isAiStudioHost(finalUrl)) {
            updateStatus(Status.ERROR, error = "AI Studio page did not open correctly", url = targetUrl)
            return false
        }

        if (!installBridgeScripts(activeTab)) {
            val statusAfterFail = if (driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) {
                Status.NEEDS_SIGNIN
            } else {
                Status.ERROR
            }
            updateStatus(
                statusAfterFail,
                error = if (statusAfterFail == Status.NEEDS_SIGNIN) {
                    "Sign in to Google AI Studio to continue."
                } else {
                    "Failed to initialize AI Studio page bridge"
                },
                url = targetUrl
            )
            return false
        }

        updateStatus(Status.READY, error = null, url = targetUrl)
        appliedModelId = null
        refreshModelsInternal(activeTab)
        refreshPlanInternal(activeTab)
        return true
    }

    override suspend fun navigateTo(url: String): Boolean = pageMutex.withLock {
        val targetUrl = AiStudioPreferences.normalizeUrl(url)
        val existingId = tabId
        if (existingId == null || driver.getTabUrl(existingId) == null) {
            loadedUrl = null
            return@withLock ensurePageLocked(targetUrl)
        }
        appliedModelId = null
        loadedUrl = targetUrl
        updateStatus(Status.LOADING, error = null, url = targetUrl)
        if (!driver.navigateTab(existingId, targetUrl)) {
            updateStatus(Status.ERROR, error = "Hidden AI Studio tab was closed", url = targetUrl)
            return@withLock false
        }
        return@withLock waitAndInit(existingId, targetUrl, newlyOpened = false)
    }

    override fun openInBrowser() {
        val existing = tabId
        if (existing != null && driver.getTabUrl(existing) != null) {
            driver.presentTab(existing)
            return
        }
        scope.launch {
            try {
                ensurePage(prefs.pageUrl.value)
                tabId?.let { driver.presentTab(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                updateStatus(Status.ERROR, error = e.message ?: "Failed to open AI Studio page")
            }
        }
    }

    override fun openImportInBrowser() {
        scope.launch {
            try {
                val target = AiStudioPreferences.DEFAULT_URL
                val existing = tabId
                val existingUrl = existing?.let { driver.getTabUrl(it) }
                val ready = when {
                    existing != null && existingUrl != null -> {
                        val current = existingUrl.substringBefore('?').trimEnd('/')
                        if (current == target.substringBefore('?').trimEnd('/')) {
                            if (_state.value.status == Status.READY) true else ensurePage(target)
                        } else {
                            navigateTo(target)
                        }
                    }
                    else -> ensurePage(target)
                }
                val id = tabId
                if (id != null) driver.presentTab(id)
                if (!ready || id == null) return@launch
                var menuOpened = false
                for (i in 0 until 12) {
                    val eval = driver.evaluateJs(id, AiStudioPageScript.openImportMenuScript())
                    if (eval.isSuccess) {
                        val res = AiStudioPageScript.parseScriptResult(eval.getOrNull().orEmpty())
                        if (res.ok) {
                            menuOpened = true
                            break
                        }
                    }
                    delay(250L)
                }
                if (!menuOpened) return@launch
                for (i in 0 until 12) {
                    delay(250L)
                    val eval = driver.evaluateJs(id, AiStudioPageScript.clickImportFromGitHubScript())
                    if (eval.isFailure) break
                    val res = AiStudioPageScript.parseScriptResult(eval.getOrNull().orEmpty())
                    if (res.ok) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                updateStatus(Status.ERROR, error = e.message ?: "Failed to open GitHub import")
            }
        }
    }

    override fun returnToLanding() {
        val id = tabId ?: return
        val url = driver.getTabUrl(id) ?: return
        if (driver.isGoogleSignInUrl(url)) return
        val current = url.substringBefore('?').trimEnd('/')
        val landing = AiStudioPreferences.LANDING_URL.trimEnd('/')
        if (current == landing) return
        scope.launch {
            try {
                navigateTo(AiStudioPreferences.LANDING_URL)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    override fun send(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        activePollJob?.cancel()
        activePollJob = null
        _state.value = _state.value.copy(turnError = null)

        activePollJob = scope.launch {
            try {
                disarmJob?.join()
                val ready = if (_state.value.status == Status.READY && tabId != null) {
                    val curUrl = driver.getTabUrl(tabId!!)
                    when {
                        driver.isGoogleSignInUrl(curUrl) -> {
                            updateStatus(Status.NEEDS_SIGNIN, error = "Sign in to Google AI Studio to continue.")
                            false
                        }
                        curUrl == null -> {
                            updateStatus(Status.ERROR, error = "Hidden AI Studio tab was closed")
                            false
                        }
                        !isAiStudioHost(curUrl) -> {
                            // The shared tab was navigated elsewhere (e.g. GitHub import); bring it back.
                            ensurePage(prefs.pageUrl.value)
                        }
                        else -> true
                    }
                } else {
                    ensurePage(prefs.pageUrl.value)
                }

                val activeTab = tabId
                if (!ready || activeTab == null) {
                    _done.emit(Unit)
                    return@launch
                }

                if (!installBridgeScripts(activeTab)) {
                    val needsAuth = driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))
                    updateStatus(
                        if (needsAuth) Status.NEEDS_SIGNIN else Status.ERROR,
                        error = if (needsAuth) "Sign in to Google AI Studio to continue." else "Failed to attach capture script"
                    )
                    _done.emit(Unit)
                    return@launch
                }

                // Apply the selected model/mode before sending when changed since the last successful apply.
                val selectedModel = prefs.selectedModelId.value
                if (selectedModel.isNotBlank() && appliedModelId != selectedModel) {
                    applyModelIfNeeded(activeTab, selectedModel)
                }
                val selectedMode = prefs.selectedMode.value
                if (appliedMode != selectedMode) {
                    applyModeBestEffort(activeTab, selectedMode)
                }

                // Step 1: type into the Build composer and arm reply capture.
                val sendEval = driver.evaluateJs(activeTab, AiStudioPageScript.sendScript(clean))
                val sendRaw = sendEval.getOrNull()
                val sendRes = if (sendEval.isFailure) {
                    AiStudioScriptResult(ok = false, error = sendEval.exceptionOrNull()?.message ?: "Failed to inject prompt")
                } else {
                    AiStudioPageScript.parseScriptResult(sendRaw.orEmpty())
                }
                if (!sendRes.ok) {
                    failTurn(sendRes.error ?: "Failed to submit prompt on AI Studio")
                    _done.emit(Unit)
                    return@launch
                }

                // Step 2: wait for Angular to enable Send, then click it.
                var submitted = false
                var lastSubmitError: String? = null
                for (attempt in 0 until 8) {
                    delay(220L)
                    val curUrl = driver.getTabUrl(activeTab)
                    if (curUrl == null) {
                        updateStatus(Status.ERROR, error = "Hidden AI Studio tab was closed")
                        break
                    }
                    if (driver.isGoogleSignInUrl(curUrl)) {
                        updateStatus(Status.NEEDS_SIGNIN, error = "Sign in to Google AI Studio to continue.")
                        break
                    }
                    if (isAiStudioHost(curUrl) && curUrl != loadedUrl) {
                        loadedUrl = curUrl
                        val exportable = driver.evaluateJs(activeTab, AiStudioPageScript.hasExportableProjectScript())
                            .getOrNull()?.trim() == "true"
                        _state.value = _state.value.copy(currentUrl = curUrl, hasExportableProject = exportable)
                    }
                    val subRaw = driver.evaluateJs(activeTab, AiStudioPageScript.submitScript()).getOrNull().orEmpty()
                    val subRes = AiStudioPageScript.parseScriptResult(subRaw)
                    if (subRes.ok) {
                        submitted = true
                        break
                    }
                    lastSubmitError = subRes.error
                    if (subRes.busy || !subRes.pending) break
                }
                if (!submitted) {
                    if (_state.value.status == Status.READY) {
                        failTurn(lastSubmitError ?: "Failed to press Send on AI Studio page")
                    }
                    _done.emit(Unit)
                    return@launch
                }

                // Poll buffered MutationObserver events from window.__auraAiStudioEvents.
                val maxTicks = 1680 // 420s max turn wait (AI Studio builds can take a few minutes)
                val noOutputLimit = 600 // 150s max wait for the first reply token
                var sawAnyDelta = false
                var noOutputTicks = 0
                var finished = false
                for (tick in 0 until maxTicks) {
                    delay(250L)
                    val curUrl = driver.getTabUrl(activeTab)
                    if (curUrl == null) {
                        updateStatus(Status.ERROR, error = "Hidden AI Studio tab was closed")
                        break
                    }
                    if (driver.isGoogleSignInUrl(curUrl)) {
                        updateStatus(Status.NEEDS_SIGNIN, error = "Sign in to Google AI Studio to continue.")
                        break
                    }
                    if (isAiStudioHost(curUrl) && curUrl != loadedUrl) {
                        loadedUrl = curUrl
                        val exportable = driver.evaluateJs(activeTab, AiStudioPageScript.hasExportableProjectScript())
                            .getOrNull()?.trim() == "true"
                        _state.value = _state.value.copy(currentUrl = curUrl, hasExportableProject = exportable)
                    }

                    // Landing -> /app/apps/<id> navigations destroy the old document; re-inject capture.
                    val alive = driver.evaluateJs(activeTab, AiStudioPageScript.captureAliveScript())
                        .getOrNull()?.trim() == "true"
                    if (!alive) {
                        installBridgeScripts(activeTab)
                    }

                    val batchRaw = driver.evaluateJs(activeTab, AiStudioPageScript.drainEventsScript())
                        .getOrNull().orEmpty()
                    val events = AiStudioPageScript.parseEventBatch(batchRaw)
                    for (ev in events) {
                        if (ev.thought != null || ev.thoughtDone) {
                            if (!ev.thought.isNullOrBlank()) {
                                sawAnyDelta = true
                                noOutputTicks = 0
                            }
                            _thoughts.emit(AiStudioThoughtUpdate(text = ev.thought.orEmpty(), done = ev.thoughtDone))
                        }
                        if (!ev.error.isNullOrBlank()) {
                            failTurn(ev.error.trim())
                            finished = true
                        } else if (ev.text.isNotEmpty()) {
                            sawAnyDelta = true
                            noOutputTicks = 0
                            _deltas.emit(ev.text)
                        }
                        if (ev.done) {
                            finished = true
                        }
                    }
                    if (finished) break

                    if (!sawAnyDelta) {
                        noOutputTicks++
                        if (noOutputTicks >= noOutputLimit) {
                            failTurn("No response received from AI Studio page")
                            break
                        }
                    }
                }
                if (!finished) {
                    if (_state.value.status == Status.READY && _state.value.turnError == null) {
                        failTurn(if (sawAnyDelta) "AI Studio stopped before finishing the reply." else "AI Studio did not reply in time")
                    }
                }
                runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.disarmCaptureScript()) }
                val exportableAfterTurn = driver.evaluateJs(activeTab, AiStudioPageScript.hasExportableProjectScript())
                    .getOrNull()?.trim() == "true"
                _state.value = _state.value.copy(hasExportableProject = exportableAfterTurn)
                _done.emit(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failTurn(e.message ?: "AI Studio bridge error")
                _done.emit(Unit)
            }
        }
    }

    override fun cancelActiveTurn() {
        activePollJob?.cancel()
        activePollJob = null
        val activeTab = tabId ?: return
        val url = driver.getTabUrl(activeTab) ?: return
        if (driver.isGoogleSignInUrl(url)) return
        disarmJob = scope.launch {
            runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.disarmCaptureScript()) }
        }
    }

    override suspend fun refreshModels(): List<AiStudioModel> {
        val activeTab = tabId
        if (activeTab == null || driver.getTabUrl(activeTab) == null || driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) {
            val fallback = AiStudioPageScript.staticModels
            _state.value = _state.value.copy(models = fallback)
            return fallback
        }
        // First try any already-open selector, then open the panel and read the live list.
        var live = readModelsFromPage(activeTab)
        if (live.isEmpty() && _state.value.status == Status.READY) {
            if (openModelPanelAndWait(activeTab)) {
                if (openModelSelectAndWait(activeTab)) {
                    live = readModelsFromPage(activeTab)
                }
                closeModelPanel(activeTab)
            }
        }
        val resolved = live.ifEmpty { AiStudioPageScript.staticModels }
        _state.value = _state.value.copy(models = resolved)
        return resolved
    }

    override fun setModel(id: String) {
        val clean = id.trim()
        if (clean.isEmpty()) return
        prefs.setSelectedModelId(clean)
        val activeTab = tabId ?: return
        if (_state.value.status != Status.READY) return
        if (driver.getTabUrl(activeTab) == null || driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) return
        scope.launch {
            applyModelIfNeeded(activeTab, clean)
        }
    }

    override fun setMode(mode: AiStudioMode) {
        prefs.setSelectedMode(mode)
        val activeTab = tabId ?: return
        if (_state.value.status != Status.READY) return
        if (driver.getTabUrl(activeTab) == null || driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) return
        scope.launch {
            applyModeBestEffort(activeTab, mode)
        }
    }

    private suspend fun applyModeBestEffort(activeTab: String, mode: AiStudioMode): Boolean {
        for (attempt in 0 until 4) {
            val raw = driver.evaluateJs(activeTab, AiStudioPageScript.setModeScript(mode.id)).getOrNull().orEmpty()
            val res = AiStudioPageScript.parseScriptResult(raw)
            if (res.ok) {
                appliedMode = mode
                return true
            }
            if (!res.pending) break
            delay(250L)
        }
        return false
    }

    override suspend fun signOut() {
        cancelActiveTurn()
        disarmJob?.cancel()
        disarmJob = null
        val oldTab = tabId
        tabId = null
        loadedUrl = null
        appliedModelId = null
        appliedMode = null
        if (oldTab != null) {
            runCatching { driver.closeTab(oldTab) }
        }
        prefs.setCachedPlan("")
        runCatching { driver.clearSession() }
        _state.value = _state.value.copy(
            status = Status.NEEDS_SIGNIN,
            plan = null,
            error = "Signed out of Google AI Studio. Sign in to continue.",
            turnError = null,
            hasExportableProject = false
        )
    }

    // ------------------------------------------------------------------ Phase 3: Zero Browser Leak (In-App Sheets & File Upload)

    override suspend fun attachFiles(files: List<AiStudioFilePayload>): Result<Int> {
        if (files.isEmpty()) return Result.success(0)
        val activeTab = ensureReadyTabForAction() ?: return Result.failure(
            IllegalStateException(_state.value.error ?: "AI Studio page is not ready")
        )
        var attached = 0
        var lastError: String? = null
        for (file in files) {
            val eval = driver.evaluateJs(
                activeTab,
                AiStudioPageScript.attachFileScript(file.name, file.mimeType, file.base64)
            )
            if (eval.isFailure) {
                lastError = eval.exceptionOrNull()?.message ?: "Failed to attach ${file.name}"
                continue
            }
            val res = AiStudioPageScript.parseScriptResult(eval.getOrNull().orEmpty())
            if (res.ok) attached++ else lastError = res.error ?: "Failed to attach ${file.name}"
        }
        return if (attached > 0 || lastError == null) {
            Result.success(attached)
        } else {
            Result.failure(IllegalStateException(lastError))
        }
    }

    override suspend fun loadGitHubRepos(query: String): Result<Pair<Boolean, List<AiStudioGitHubRepo>>> =
        pageMutex.withLock {
            var activeTab = ensureReadyTabForActionLocked()
                ?: return@withLock Result.failure(IllegalStateException(_state.value.error ?: "Sign in to AI Studio first"))
            // Prefer the active tab so we don't discard an open project; fall back to the landing URL if needed.
            var menuOpened = false
            for (i in 0 until 4) {
                val res = AiStudioPageScript.parseScriptResult(
                    driver.evaluateJs(activeTab, AiStudioPageScript.openImportMenuScript()).getOrNull().orEmpty()
                )
                if (res.ok) { menuOpened = true; break }
                delay(200L)
            }
            if (!menuOpened) {
                val curUrl = driver.getTabUrl(activeTab).orEmpty()
                val landing = AiStudioPreferences.DEFAULT_URL
                if (curUrl.substringBefore('?').trimEnd('/') != landing.substringBefore('?').trimEnd('/')) {
                    loadedUrl = landing
                    updateStatus(Status.LOADING, error = null, url = landing)
                    if (driver.navigateTab(activeTab, landing) && waitAndInit(activeTab, landing, newlyOpened = false)) {
                        for (i in 0 until 8) {
                            val res = AiStudioPageScript.parseScriptResult(
                                driver.evaluateJs(activeTab, AiStudioPageScript.openImportMenuScript()).getOrNull().orEmpty()
                            )
                            if (res.ok) { menuOpened = true; break }
                            delay(220L)
                        }
                    } else {
                        return@withLock Result.failure(IllegalStateException(_state.value.error ?: "Could not open AI Studio import page"))
                    }
                }
            }
            if (!menuOpened) {
                return@withLock Result.failure(IllegalStateException("Could not open AI Studio import menu"))
            }
            var dialogOpened = false
            for (i in 0 until 8) {
                val res = AiStudioPageScript.parseScriptResult(
                    driver.evaluateJs(activeTab, AiStudioPageScript.clickImportFromGitHubScript()).getOrNull().orEmpty()
                )
                if (res.ok) { dialogOpened = true; break }
                delay(220L)
            }
            if (!dialogOpened) {
                return@withLock Result.failure(IllegalStateException("Import from GitHub option was not found"))
            }
            // Wait briefly for repos list to populate inside the hidden dialog.
            var lastParsed: Pair<Boolean, List<AiStudioGitHubRepo>> = false to emptyList()
            for (attempt in 0 until 10) {
                delay(if (attempt == 0) 350L else 250L)
                val raw = driver.evaluateJs(activeTab, AiStudioPageScript.readGitHubReposScript(query)).getOrNull().orEmpty()
                val parsed = AiStudioPageScript.parseGitHubReposJson(raw)
                lastParsed = parsed
                if (parsed.first || parsed.second.isNotEmpty()) break
            }
            Result.success(lastParsed)
        }

    override suspend fun importGitHubRepo(repo: AiStudioGitHubRepo): Result<Unit> = pageMutex.withLock {
        val activeTab = tabId ?: return@withLock Result.failure(IllegalStateException("GitHub import dialog is not open"))
        if (driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) {
            return@withLock Result.failure(IllegalStateException("Sign in to Google AI Studio first"))
        }
        val res = AiStudioPageScript.parseScriptResult(
            driver.evaluateJs(activeTab, AiStudioPageScript.clickGitHubRepoImportScript(repo.name, repo.index)).getOrNull().orEmpty()
        )
        if (!res.ok) {
            return@withLock Result.failure(IllegalStateException(res.error ?: "Failed to import ${repo.name}"))
        }
        delay(800L)
        driver.getTabUrl(activeTab)?.takeIf { isAiStudioHost(it) }?.let { updatedUrl ->
            loadedUrl = updatedUrl
            val exportable = driver.evaluateJs(activeTab, AiStudioPageScript.hasExportableProjectScript())
                .getOrNull()?.trim() == "true"
            _state.value = _state.value.copy(
                currentUrl = updatedUrl,
                status = Status.READY,
                error = null,
                hasExportableProject = exportable
            )
        }
        Result.success(Unit)
    }

    override fun openGitHubOAuthInBrowser() {
        openImportInBrowser()
    }

    override fun closeOverlays() {
        val activeTab = tabId ?: return
        val url = driver.getTabUrl(activeTab) ?: return
        if (driver.isGoogleSignInUrl(url) || !isAiStudioHost(url)) return
        scope.launch {
            runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
        }
    }

    private suspend fun openSettingsSectionLocked(activeTab: String, section: String): Boolean {
        for (attempt in 0 until 8) {
            val raw = driver.evaluateJs(activeTab, AiStudioPageScript.openSettingsPanelScript(section)).getOrNull().orEmpty()
            val res = AiStudioPageScript.parseScriptResult(raw)
            if (res.ok) return true
            if (!res.pending) return false
            delay(280L)
        }
        return false
    }

    override suspend fun loadVersions(): Result<List<AiStudioVersionItem>> = pageMutex.withLock {
        val activeTab = ensureReadyTabForActionLocked()
            ?: return@withLock Result.failure(IllegalStateException(_state.value.error ?: "Open a project in AI Studio first"))
        runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
        delay(150L)
        if (!openSettingsSectionLocked(activeTab, "versions")) {
            return@withLock Result.failure(IllegalStateException("Open a built website project first to view Versions."))
        }
        for (tick in 0 until 16) {
            val loading = driver.evaluateJs(activeTab, AiStudioPageScript.versionsLoadingScript()).getOrNull()?.trim() == "true"
            if (!loading) break
            delay(250L)
        }
        val raw = driver.evaluateJs(activeTab, AiStudioPageScript.readVersionsScript()).getOrNull().orEmpty()
        runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
        Result.success(AiStudioPageScript.parseVersionsJson(raw))
    }

    override suspend fun restoreVersion(index: Int): Result<Unit> = pageMutex.withLock {
        val activeTab = tabId ?: return@withLock Result.failure(IllegalStateException("AI Studio tab not ready"))
        openSettingsSectionLocked(activeTab, "versions")
        delay(350L)
        val res = AiStudioPageScript.parseScriptResult(
            driver.evaluateJs(activeTab, AiStudioPageScript.restoreVersionScript(index)).getOrNull().orEmpty()
        )
        runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
        if (res.ok) Result.success(Unit)
        else Result.failure(IllegalStateException(res.error ?: "Failed to restore version"))
    }

    override suspend fun loadInstructions(): Result<String> = pageMutex.withLock {
        val activeTab = ensureReadyTabForActionLocked()
            ?: return@withLock Result.failure(IllegalStateException(_state.value.error ?: "AI Studio tab not ready"))
        runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
        delay(150L)
        if (!openSettingsSectionLocked(activeTab, "instructions")) {
            return@withLock Result.success(prefs.customInstructions.value)
        }
        delay(250L)
        val raw = driver.evaluateJs(activeTab, AiStudioPageScript.readInstructionsScript()).getOrNull().orEmpty()
        val parsed = AiStudioPageScript.parseInstructionsJson(raw)
        runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
        if (parsed != null) {
            prefs.setCustomInstructions(parsed)
            Result.success(parsed)
        } else {
            Result.success(prefs.customInstructions.value)
        }
    }

    override suspend fun saveInstructions(text: String): Result<Unit> = pageMutex.withLock {
        prefs.setCustomInstructions(text)
        val activeTab = ensureReadyTabForActionLocked()
            ?: return@withLock Result.success(Unit) // Stored locally even before tab connects.
        runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
        delay(150L)
        if (!openSettingsSectionLocked(activeTab, "instructions")) {
            return@withLock Result.failure(IllegalStateException("Saved locally; open a project to sync instructions to AI Studio."))
        }
        delay(250L)
        val res = AiStudioPageScript.parseScriptResult(
            driver.evaluateJs(activeTab, AiStudioPageScript.saveInstructionsScript(text)).getOrNull().orEmpty()
        )
        runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
        if (res.ok) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException(res.error ?: "Saved locally; page instructions field was not found"))
        }
    }

    override suspend fun loadIntegrations(): Result<List<AiStudioIntegrationItem>> = pageMutex.withLock {
        val activeTab = ensureReadyTabForActionLocked()
            ?: return@withLock Result.failure(IllegalStateException(_state.value.error ?: "AI Studio tab not ready"))
        runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
        delay(150L)
        if (!openSettingsSectionLocked(activeTab, "integrations")) {
            return@withLock Result.failure(IllegalStateException("Open a built website project first to view Integrations."))
        }
        delay(350L)
        val raw = driver.evaluateJs(activeTab, AiStudioPageScript.readIntegrationsScript()).getOrNull().orEmpty()
        runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
        Result.success(AiStudioPageScript.parseIntegrationsJson(raw))
    }

    override suspend fun toggleIntegration(index: Int): Result<Unit> = pageMutex.withLock {
        val activeTab = tabId ?: return@withLock Result.failure(IllegalStateException("AI Studio tab not ready"))
        openSettingsSectionLocked(activeTab, "integrations")
        delay(300L)
        val res = AiStudioPageScript.parseScriptResult(
            driver.evaluateJs(activeTab, AiStudioPageScript.toggleIntegrationScript(index)).getOrNull().orEmpty()
        )
        if (!res.ok) {
            return@withLock Result.failure(IllegalStateException(res.error ?: "Could not toggle integration"))
        }
        delay(450L)
        val afterUrl = driver.getTabUrl(activeTab)
        if (driver.isGoogleSignInUrl(afterUrl) || (!afterUrl.isNullOrBlank() && !isAiStudioHost(afterUrl))) {
            runCatching { driver.presentTab(activeTab) }
            return@withLock Result.failure(
                IllegalStateException("Finish connecting this integration in the OAuth sign-in tab, then refresh.")
            )
        }
        Result.success(Unit)
    }

    // ------------------------------------------------------------------ Phase 4: Project ZIP Export (supports blob: URLs)

    override suspend fun exportProjectZip(targetDir: java.io.File): Result<java.io.File> = pageMutex.withLock {
        val activeTab = ensureReadyTabForActionLocked()
            ?: return@withLock Result.failure(IllegalStateException(_state.value.error ?: "AI Studio tab is not ready"))
        try {
            runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
            delay(150L)
            driver.evaluateJs(activeTab, AiStudioPageScript.openProjectTabScript("code"))
            delay(650L)
            driver.evaluateJs(activeTab, AiStudioPageScript.armZipExportScript())

            var clickRaw = driver.evaluateJs(activeTab, AiStudioPageScript.clickExportZipScript()).getOrNull().orEmpty()
            var clickRes = AiStudioPageScript.parseScriptResult(clickRaw)
            if (!clickRes.ok) {
                delay(500L)
                clickRaw = driver.evaluateJs(activeTab, AiStudioPageScript.clickExportZipScript()).getOrNull().orEmpty()
                clickRes = AiStudioPageScript.parseScriptResult(clickRaw)
            }
            if (!clickRes.ok) {
                return@withLock Result.failure(IllegalStateException(clickRes.error ?: "Export / Download ZIP button not found"))
            }
            // Wait for the Export dropdown overlay and click "Download as .zip file".
            if (clickRaw.contains("\"openedMenu\":true")) {
                var clickedItem = false
                for (attempt in 0 until 6) {
                    delay(220L)
                    val itemRaw = driver.evaluateJs(activeTab, AiStudioPageScript.clickExportZipScript()).getOrNull().orEmpty()
                    val itemRes = AiStudioPageScript.parseScriptResult(itemRaw)
                    if (itemRes.ok && !itemRaw.contains("\"openedMenu\":true")) {
                        clickedItem = true
                        break
                    }
                }
                if (!clickedItem) {
                    return@withLock Result.failure(IllegalStateException("Could not find 'Download as .zip file' option in Export menu"))
                }
            }

            var meta = AiStudioZipMeta(status = "idle")
            for (tick in 0 until 120) {
                delay(250L)
                val raw = driver.evaluateJs(activeTab, AiStudioPageScript.zipExportMetaScript()).getOrNull().orEmpty()
                meta = AiStudioPageScript.parseZipMetaJson(raw)
                if (meta.status == "ready" || meta.status == "url" || meta.status == "error") break
            }

            if (meta.status == "error") {
                return@withLock Result.failure(IllegalStateException(meta.error ?: "ZIP export failed"))
            }
            targetDir.mkdirs()
            val safeName = meta.fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "ai-studio-project.zip" }
                .let { if (it.endsWith(".zip", ignoreCase = true)) it else "$it.zip" }
            val outFile = java.io.File(targetDir, safeName)

            when (meta.status) {
                "ready" -> {
                    val totalLen = meta.size
                    if (totalLen <= 0) {
                        return@withLock Result.failure(IllegalStateException("Exported ZIP was empty"))
                    }
                    val chunkSize = 262_144
                    val b64Builder = StringBuilder(totalLen + 16)
                    var offset = 0
                    while (offset < totalLen) {
                        val chunkRaw = driver.evaluateJs(
                            activeTab,
                            AiStudioPageScript.zipExportChunkScript(offset, chunkSize)
                        ).getOrNull().orEmpty().trim().removeSurrounding("\"")
                        if (chunkRaw.isEmpty() || chunkRaw == "null") break
                        b64Builder.append(chunkRaw)
                        offset += chunkSize
                    }
                    val bytes = android.util.Base64.decode(b64Builder.toString(), android.util.Base64.DEFAULT)
                    outFile.writeBytes(bytes)
                    Result.success(outFile)
                }
                "url" -> {
                    if (!meta.url.startsWith("https://", ignoreCase = true) && !meta.url.startsWith("http://", ignoreCase = true)) {
                        return@withLock Result.failure(IllegalStateException("Invalid ZIP download URL"))
                    }
                    val downloadErr = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val conn = (java.net.URL(meta.url).openConnection() as java.net.HttpURLConnection).apply {
                            connectTimeout = 15_000
                            readTimeout = 30_000
                            instanceFollowRedirects = true
                            val cookie = runCatching { android.webkit.CookieManager.getInstance().getCookie(meta.url) }.getOrNull()
                            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                        }
                        try {
                            val code = conn.responseCode
                            if (code !in 200..299) {
                                return@withContext "ZIP download returned HTTP $code"
                            }
                            val ctype = conn.contentType.orEmpty().lowercase()
                            if (ctype.contains("text/html")) {
                                return@withContext "ZIP download returned an HTML page instead of an archive (sign in again and retry)"
                            }
                            conn.inputStream.use { inp ->
                                outFile.outputStream().use { out -> inp.copyTo(out) }
                            }
                            null
                        } finally {
                            conn.disconnect()
                        }
                    }
                    if (downloadErr != null) {
                        runCatching { outFile.delete() }
                        return@withLock Result.failure(IllegalStateException(downloadErr))
                    }
                    Result.success(outFile)
                }
                else -> Result.failure(IllegalStateException("Timed out waiting for AI Studio ZIP download"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.clearZipExportScript()) }
            runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.closeOverlayDialogScript()) }
            runCatching { driver.evaluateJs(activeTab, AiStudioPageScript.openProjectTabScript("preview")) }
        }
    }

    private suspend fun ensureReadyTabForAction(): String? = pageMutex.withLock {
        ensureReadyTabForActionLocked()
    }

    private suspend fun ensureReadyTabForActionLocked(): String? {
        val existing = tabId
        val existingUrl = existing?.let { driver.getTabUrl(it) }
        if (existing != null && existingUrl != null && isAiStudioHost(existingUrl) && !driver.isGoogleSignInUrl(existingUrl)) {
            if (_state.value.status == Status.READY) return existing
            return if (ensurePageLocked(existingUrl)) tabId else null
        }
        return ensureReadyTabLocked(prefs.pageUrl.value)
    }

    private suspend fun ensureReadyTabLocked(url: String): String? {
        return if (ensurePageLocked(url)) tabId else null
    }

    private suspend fun applyModelIfNeeded(activeTab: String, modelId: String): Boolean = modelMutex.withLock {
        if (appliedModelId == modelId) return@withLock true
        if (applyModelToPage(activeTab, modelId)) {
            appliedModelId = modelId
            true
        } else {
            false
        }
    }

    override suspend fun refreshPlan(): String? {
        val activeTab = tabId ?: return null
        if (driver.getTabUrl(activeTab) == null || driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) return null
        return refreshPlanInternal(activeTab)
    }

    override fun dispose() {
        cancelActiveTurn()
        disarmJob?.cancel()
        disarmJob = null
        val id = tabId
        tabId = null
        loadedUrl = null
        appliedModelId = null
        appliedMode = null
        if (id != null) {
            runCatching { driver.closeTab(id) }
        }
        _state.value = _state.value.copy(status = Status.IDLE, error = null, turnError = null)
    }

    private suspend fun installBridgeScripts(activeTab: String): Boolean {
        if (driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) return false
        val initRes = driver.evaluateJs(activeTab, AiStudioPageScript.bridgeInitScript())
        if (initRes.isFailure) return false
        val capRes = driver.evaluateJs(activeTab, AiStudioPageScript.captureScript())
        return capRes.isSuccess
    }

    private suspend fun readModelsFromPage(activeTab: String): List<AiStudioModel> {
        val raw = driver.evaluateJs(activeTab, AiStudioPageScript.modelsScript()).getOrNull().orEmpty()
        return AiStudioPageScript.parseModelsJson(raw)
    }

    private suspend fun refreshModelsInternal(activeTab: String): List<AiStudioModel> {
        val parsed = readModelsFromPage(activeTab)
        val resolved = parsed.ifEmpty { AiStudioPageScript.staticModels }
        _state.value = _state.value.copy(models = resolved)
        return resolved
    }

    private suspend fun refreshPlanInternal(activeTab: String): String? {
        val raw = driver.evaluateJs(activeTab, AiStudioPageScript.readPlanScript()).getOrNull().orEmpty()
        val fresh = AiStudioPageScript.parsePlanJson(raw)
        val cached = AiStudioPageScript.sanitizePlan(prefs.cachedPlan.value)
        // Don't overwrite a richer cached "email · Pro Trial" label with a bare project-page "PRO TRIAL".
        val resolved = when {
            fresh != null && fresh.contains("@") -> fresh
            cached != null && cached.contains("@") -> cached
            else -> fresh ?: cached ?: _state.value.plan
        }
        if (fresh != null && fresh.contains("@")) {
            prefs.setCachedPlan(fresh)
        } else if (cached == null && fresh != null) {
            prefs.setCachedPlan(fresh)
        }
        val exportable = driver.evaluateJs(activeTab, AiStudioPageScript.hasExportableProjectScript())
            .getOrNull()?.trim() == "true"
        _state.value = _state.value.copy(plan = resolved, hasExportableProject = exportable)
        return resolved
    }

    private suspend fun openModelPanelAndWait(activeTab: String): Boolean {
        val openRes = AiStudioPageScript.parseScriptResult(
            driver.evaluateJs(activeTab, AiStudioPageScript.openModelPanelScript()).getOrNull().orEmpty()
        )
        if (!openRes.ok) return false
        for (i in 0 until 12) {
            delay(180L)
            val stateRaw = driver.evaluateJs(activeTab, AiStudioPageScript.modelPanelStateScript()).getOrNull().orEmpty()
            if (parsePanelState(stateRaw).first) return true
        }
        return false
    }

    private suspend fun openModelSelectAndWait(activeTab: String): Boolean {
        val openRes = AiStudioPageScript.parseScriptResult(
            driver.evaluateJs(activeTab, AiStudioPageScript.openModelSelectScript()).getOrNull().orEmpty()
        )
        if (!openRes.ok) return false
        for (i in 0 until 12) {
            delay(180L)
            val stateRaw = driver.evaluateJs(activeTab, AiStudioPageScript.modelPanelStateScript()).getOrNull().orEmpty()
            if (parsePanelState(stateRaw).second > 0) return true
        }
        return false
    }

    private suspend fun closeModelPanel(activeTab: String) {
        runCatching {
            driver.evaluateJs(activeTab, AiStudioPageScript.closeModelPanelScript())
            delay(200L)
        }
    }

    private suspend fun applyModelToPage(activeTab: String, modelId: String): Boolean {
        if (!openModelPanelAndWait(activeTab)) {
            closeModelPanel(activeTab)
            return false
        }
        if (!openModelSelectAndWait(activeTab)) {
            closeModelPanel(activeTab)
            return false
        }
        val setRes = AiStudioPageScript.parseScriptResult(
            driver.evaluateJs(activeTab, AiStudioPageScript.setModelScript(modelId)).getOrNull().orEmpty()
        )
        delay(250L)
        closeModelPanel(activeTab)
        return setRes.ok
    }

    private fun parsePanelState(raw: String): Pair<Boolean, Int> {
        val trimmed = raw.trim().removeSurrounding("\"")
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return@runCatching false to 0
            val panel = obj["panel"]?.jsonPrimitive?.booleanOrNull ?: false
            val options = obj["options"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            panel to options
        }.getOrDefault(false to 0)
    }

    private fun failTurn(message: String) {
        val id = tabId
        val needsAuth = id != null && driver.isGoogleSignInUrl(driver.getTabUrl(id))
        if (needsAuth) {
            updateStatus(Status.NEEDS_SIGNIN, error = message)
        } else {
            _state.value = _state.value.copy(turnError = message)
        }
    }

    private fun isAiStudioHost(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.contains("aistudio.google.com", ignoreCase = true)
    }

    private fun updateStatus(status: Status, error: String?, url: String = _state.value.currentUrl) {
        val prev = _state.value.status
        _state.value = _state.value.copy(
            status = status,
            error = error,
            currentUrl = url,
            turnError = if (status == Status.READY) null else _state.value.turnError
        )
        if (prev != status) {
            Log.d(TAG, "status $prev -> $status url=$url error=${error.orEmpty()}")
        }
    }

    companion object {
        private const val TAG = "AiStudioBridge"
    }
}
