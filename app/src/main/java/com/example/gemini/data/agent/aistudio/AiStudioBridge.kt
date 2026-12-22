package com.example.gemini.data.agent.aistudio

import android.util.Log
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
    val currentUrl: String = AiStudioPreferences.DEFAULT_URL
)

/** Abstraction over the hidden WebView tab so `AiStudioBridge` stays decoupled and testable. */
interface AiStudioPageDriver {
    fun openHiddenTab(url: String): String
    fun closeTab(tabId: String)
    fun getTabUrl(tabId: String): String?
    fun isTabLoading(tabId: String): Boolean
    fun getTabError(tabId: String): String?
    fun isGoogleSignInUrl(url: String?): Boolean
    suspend fun evaluateJs(tabId: String, script: String): Result<String>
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
        return manager.getTab(tabId)?.url
    }

    override fun isTabLoading(tabId: String): Boolean {
        return manager.getTab(tabId)?.isLoading ?: false
    }

    override fun getTabError(tabId: String): String? {
        return manager.getTab(tabId)?.lastError?.description?.takeIf { it.isNotBlank() }
    }

    override fun isGoogleSignInUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return BrowserIdentity.isGoogleSignInUrl(url) ||
            url.contains("accounts.google.", ignoreCase = true)
    }

    override suspend fun evaluateJs(tabId: String, script: String): Result<String> {
        val currentUrl = getTabUrl(tabId)
        if (isGoogleSignInUrl(currentUrl)) {
            return Result.failure(IllegalStateException("Google sign-in required; JS injection blocked"))
        }
        return manager.evaluateJs(tabId, script)
    }
}

/** Bridge contract consumed by `AiStudioChatBackend` (implemented by `AiStudioBridge` and test fakes). */
interface AiStudioClient {
    val state: StateFlow<AiStudioBridgeState>
    val deltas: SharedFlow<String>
    val done: SharedFlow<Unit>
    suspend fun ensurePage(url: String = AiStudioPreferences.DEFAULT_URL): Boolean
    fun send(text: String)
    fun cancelActiveTurn()
    suspend fun refreshModels(): List<AiStudioModel>
    fun setModel(id: String)
    suspend fun refreshPlan(): String?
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

    private val _state = MutableStateFlow(
        AiStudioBridgeState(currentUrl = prefs.pageUrl.value)
    )
    override val state: StateFlow<AiStudioBridgeState> = _state.asStateFlow()

    private val _deltas = MutableSharedFlow<String>(extraBufferCapacity = 64)
    override val deltas: SharedFlow<String> = _deltas.asSharedFlow()

    private val _done = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    override val done: SharedFlow<Unit> = _done.asSharedFlow()

    @Volatile
    private var tabId: String? = null

    @Volatile
    private var loadedUrl: String? = null

    @Volatile
    private var activePollJob: Job? = null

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
    }

    override suspend fun ensurePage(url: String): Boolean = pageMutex.withLock {
        val targetUrl = AiStudioPreferences.normalizeUrl(url)
        val existingId = tabId
        val existingUrl = if (existingId != null) driver.getTabUrl(existingId) else null

        if (existingId != null && loadedUrl != targetUrl) {
            runCatching { driver.closeTab(existingId) }
            tabId = null
            loadedUrl = null
        } else if (existingId != null && existingUrl != null) {
            if (driver.isGoogleSignInUrl(existingUrl)) {
                updateStatus(Status.NEEDS_SIGNIN, error = "Sign in to Google AI Studio to continue.", url = targetUrl)
                return@withLock false
            }
            val tabErr = driver.getTabError(existingId)
            if (tabErr != null) {
                updateStatus(Status.ERROR, error = tabErr, url = targetUrl)
                return@withLock false
            }
            if (!driver.isTabLoading(existingId) && installBridgeScripts(existingId)) {
                updateStatus(Status.READY, error = null, url = targetUrl)
                return@withLock true
            }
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
            return@withLock false
        }

        tabId = newTabId
        loadedUrl = targetUrl

        // Wait up to 25s for initial page navigation to settle or redirect to Google sign-in.
        var settled = false
        for (tick in 0 until 100) {
            delay(250L)
            val currentUrl = driver.getTabUrl(newTabId)
            if (currentUrl == null) {
                tabId = null
                loadedUrl = null
                updateStatus(Status.ERROR, error = "Hidden AI Studio tab was closed", url = targetUrl)
                return@withLock false
            }
            if (driver.isGoogleSignInUrl(currentUrl)) {
                updateStatus(Status.NEEDS_SIGNIN, error = "Sign in to Google AI Studio to continue.", url = targetUrl)
                return@withLock false
            }
            val tabErr = driver.getTabError(newTabId)
            if (tabErr != null && !driver.isTabLoading(newTabId)) {
                updateStatus(Status.ERROR, error = tabErr, url = targetUrl)
                return@withLock false
            }
            if (!driver.isTabLoading(newTabId) && tick >= 2) {
                settled = true
                break
            }
        }

        val finalUrl = driver.getTabUrl(newTabId)
        if (driver.isGoogleSignInUrl(finalUrl)) {
            updateStatus(Status.NEEDS_SIGNIN, error = "Sign in to Google AI Studio to continue.", url = targetUrl)
            return@withLock false
        }
        val finalError = driver.getTabError(newTabId)
        if (finalError != null) {
            updateStatus(Status.ERROR, error = finalError, url = targetUrl)
            return@withLock false
        }
        if (!settled) {
            updateStatus(Status.ERROR, error = "AI Studio page timed out while loading", url = targetUrl)
            return@withLock false
        }

        if (!installBridgeScripts(newTabId)) {
            val statusAfterFail = if (driver.isGoogleSignInUrl(driver.getTabUrl(newTabId))) {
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
            return@withLock false
        }

        updateStatus(Status.READY, error = null, url = targetUrl)
        refreshModelsInternal(newTabId)
        refreshPlanInternal(newTabId)
        true
    }

    override fun send(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        cancelActiveTurn()

        activePollJob = scope.launch {
            try {
                val ready = if (_state.value.status == Status.READY && tabId != null) {
                    val curUrl = driver.getTabUrl(tabId!!)
                    if (driver.isGoogleSignInUrl(curUrl)) {
                        updateStatus(Status.NEEDS_SIGNIN, error = "Sign in to Google AI Studio to continue.")
                        false
                    } else {
                        true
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

                val sendResult = driver.evaluateJs(activeTab, AiStudioPageScript.sendScript(clean))
                val sendRaw = sendResult.getOrNull()
                val sendFailure = when {
                    sendResult.isFailure -> sendResult.exceptionOrNull()?.message ?: "Failed to inject prompt"
                    sendRaw != null && !parseOkFlag(sendRaw) -> parseErrorMessage(sendRaw) ?: "Failed to submit prompt on AI Studio"
                    else -> null
                }
                if (sendFailure != null) {
                    val needsAuth = driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))
                    updateStatus(if (needsAuth) Status.NEEDS_SIGNIN else Status.ERROR, error = sendFailure)
                    _done.emit(Unit)
                    return@launch
                }

                // Poll buffered MutationObserver events from window.__auraAiStudioEvents.
                val maxTicks = 720 // 720 * 250ms = 180s max turn wait
                var idleTicks = 0
                var sawAnyDelta = false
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

                    val batchRaw = driver.evaluateJs(activeTab, AiStudioPageScript.drainEventsScript()).getOrNull().orEmpty()
                    val events = AiStudioPageScript.parseEventBatch(batchRaw)
                    var finished = false
                    for (ev in events) {
                        if (ev.text.isNotEmpty()) {
                            sawAnyDelta = true
                            idleTicks = 0
                            _deltas.emit(ev.text)
                        }
                        if (ev.done) {
                            finished = true
                        }
                    }
                    if (finished) break

                    idleTicks++
                    // Avoid hanging forever if the page changed selectors and produced zero output.
                    if (!sawAnyDelta && idleTicks >= 120) {
                        updateStatus(Status.ERROR, error = "No response received from AI Studio page")
                        break
                    }
                    if (sawAnyDelta && idleTicks >= 120) {
                        break
                    }
                }
                _done.emit(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                updateStatus(Status.ERROR, error = e.message ?: "AI Studio bridge error")
                _done.emit(Unit)
            }
        }
    }

    override fun cancelActiveTurn() {
        activePollJob?.cancel()
        activePollJob = null
    }

    override suspend fun refreshModels(): List<AiStudioModel> {
        val activeTab = tabId
        if (activeTab == null || driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) {
            val fallback = AiStudioPageScript.staticModels
            _state.value = _state.value.copy(models = fallback)
            return fallback
        }
        return refreshModelsInternal(activeTab)
    }

    override fun setModel(id: String) {
        val clean = id.trim()
        if (clean.isEmpty()) return
        prefs.setSelectedModelId(clean)
        val activeTab = tabId ?: return
        if (_state.value.status != Status.READY) return
        if (driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) return
        scope.launch {
            driver.evaluateJs(activeTab, AiStudioPageScript.setModelScript(clean))
        }
    }

    override suspend fun refreshPlan(): String? {
        val activeTab = tabId ?: return null
        if (driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) return null
        return refreshPlanInternal(activeTab)
    }

    override fun dispose() {
        cancelActiveTurn()
        val id = tabId
        tabId = null
        loadedUrl = null
        if (id != null) {
            runCatching { driver.closeTab(id) }
        }
        updateStatus(Status.IDLE, error = null)
    }

    private suspend fun installBridgeScripts(activeTab: String): Boolean {
        if (driver.isGoogleSignInUrl(driver.getTabUrl(activeTab))) return false
        val initRes = driver.evaluateJs(activeTab, AiStudioPageScript.bridgeInitScript())
        if (initRes.isFailure) return false
        val capRes = driver.evaluateJs(activeTab, AiStudioPageScript.captureScript())
        return capRes.isSuccess
    }

    private suspend fun refreshModelsInternal(activeTab: String): List<AiStudioModel> {
        val raw = driver.evaluateJs(activeTab, AiStudioPageScript.modelsScript()).getOrNull().orEmpty()
        val parsed = AiStudioPageScript.parseModelsJson(raw)
        val resolved = parsed.ifEmpty { AiStudioPageScript.staticModels }
        _state.value = _state.value.copy(models = resolved)
        return resolved
    }

    private suspend fun refreshPlanInternal(activeTab: String): String? {
        val raw = driver.evaluateJs(activeTab, AiStudioPageScript.readPlanScript()).getOrNull().orEmpty()
        val plan = AiStudioPageScript.parsePlanJson(raw)
        _state.value = _state.value.copy(plan = plan)
        return plan
    }

    private fun parseOkFlag(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return true
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return true
            obj["ok"]?.jsonPrimitive?.booleanOrNull ?: true
        }.getOrDefault(true)
    }

    private fun parseErrorMessage(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val obj = json.parseToJsonElement(trimmed) as? JsonObject ?: return null
            obj["error"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun updateStatus(status: Status, error: String?, url: String = _state.value.currentUrl) {
        val prev = _state.value.status
        _state.value = _state.value.copy(
            status = status,
            error = error,
            currentUrl = url
        )
        if (prev != status) {
            Log.d(TAG, "status $prev -> $status url=$url error=${error.orEmpty()}")
        }
    }

    companion object {
        private const val TAG = "AiStudioBridge"
    }
}
