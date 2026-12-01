package com.example.gemini.data.remote

import com.example.gemini.data.preferences.AuthPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Antigravity account switcher (Accounts dialog & Settings > Antigravity > CLI).
 * The bridge keeps copies of agy's login file in ~/.gemini/antigem-accounts and swaps them in
 * (see agy_accounts.go). Only emails and dates are exposed; tokens stay on the bridge.
 * After a switch, [AgyBridgeService.agyAccountEvents] triggers a fresh login/quota/chat reset.
 */
object AgyAccounts {

    data class Account(
        val name: String,
        val email: String,
        val authMethod: String,
        val savedAt: Long,
        val usedAt: Long,
        val active: Boolean
    )

    data class Current(
        val signedIn: Boolean,
        val email: String,
        val saved: Boolean,
        val error: String?
    )

    data class State(
        val supported: Boolean,
        val current: Current,
        val accounts: List<Account>
    )

    /** The signed-in login has no saved copy: caller asks to save it first or continue without saving. */
    class NotSavedException(val email: String) : Exception("$email is not saved")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jsonType = "application/json".toMediaType()

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Set by [com.example.gemini.data.agent.agy.AgyChatBackend] while active: whether a reply is running. */
    @Volatile
    var replyRunning: () -> Boolean = { false }

    /** After "Add account" cleared the login: the next account that signs in is saved automatically once. */
    @Volatile
    var saveNextSignIn = false

    /** Email active before "Add account" cleared the login, so stale auth state never re-triggers save on the cleared token. */
    @Volatile
    var saveNextSignInPreviousEmail: String = ""

    /** Signed-in email from AgyHub auth info, used when older CLI login files (e.g. 1.2.16) omit id_token_email. */
    @Volatile
    var fallbackEmail: String = ""

    /** Email of whichever saved account currently owns the live token on disk, or current.email if unsaved. */
    fun activeEmail(): String? {
        val st = _state.value ?: return null
        return st.accounts.firstOrNull { it.active }?.email?.takeIf { it.isNotBlank() }
            ?: st.current.takeIf { it.signedIn }?.email?.takeIf { it.isNotBlank() }
    }

    @Volatile
    private var watcherStarted = false

    fun ensureAutoRefresh() {
        if (watcherStarted) return
        watcherStarted = true
        scope.launch {
            var wasOnline = AgyBridgeService.instance.systemConnectionState.value.isBridgeOnline
            AgyBridgeService.instance.systemConnectionState.collect { st ->
                val nowOnline = st.isBridgeOnline
                if (nowOnline && !wasOnline) {
                    runCatching { call(null) }
                        .onSuccess { _state.value = it; _error.value = null }
                }
                wasOnline = nowOnline
            }
        }
    }

    private fun base() = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')

    private fun parse(o: JSONObject): State {
        val cur = o.optJSONObject("current") ?: JSONObject()
        val arr = o.optJSONArray("accounts")
        val list = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val a = arr.optJSONObject(i) ?: continue
                    add(
                        Account(
                            name = a.optString("name"),
                            email = a.optString("email"),
                            authMethod = a.optString("authMethod"),
                            savedAt = a.optLong("savedAt"),
                            usedAt = a.optLong("usedAt"),
                            active = a.optBoolean("active")
                        )
                    )
                }
            }
        }
        return State(
            supported = o.optBoolean("supported", true),
            current = Current(
                signedIn = cur.optBoolean("signedIn"),
                email = cur.optString("email"),
                saved = cur.optBoolean("saved"),
                error = cur.optString("error").takeIf { it.isNotBlank() }
            ),
            accounts = list
        )
    }

    private fun call(action: String?, body: JSONObject? = null): State {
        val fb = fallbackEmail.trim()
        val url = if (action == null) {
            val baseUrl = "${base()}/api/agy/accounts"
            if (fb.isNotBlank()) "$baseUrl?email=${java.net.URLEncoder.encode(fb, "UTF-8")}" else baseUrl
        } else {
            "${base()}/api/agy/accounts/$action"
        }
        val req = Request.Builder().url(url).apply {
            if (body != null) post(body.toString().toRequestBody(jsonType)) else get()
        }.build()
        AgyBridgeService.instance.client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (r.code == 404 && action == null) {
                error("The bridge is older than the app (no account switching). Rebuild/update the bridge.")
            }
            val o = runCatching { JSONObject(text) }.getOrElse { error("The bridge answered HTTP ${r.code}") }
            if (r.code == 409 && o.optString("error") == "current_not_saved") {
                val reported = o.optString("email").ifBlank { fb }
                throw NotSavedException(reported)
            }
            if (!r.isSuccessful || !o.optBoolean("success")) {
                error(o.optString("error").ifBlank { "The bridge answered HTTP ${r.code}" })
            }
            return parse(o)
        }
    }

    internal fun formatFriendlyError(err: Throwable): String? {
        val raw = err.message ?: err.javaClass.simpleName
        val lower = raw.lowercase()
        return when {
            err is java.net.ConnectException || lower.contains("failed to connect") || lower.contains("econnrefused") || lower.contains("connection refused") ->
                "Connecting to local bridge… Please try again in a second."
            lower.contains("agy is not signed in") ->
                "No signed-in Google account on device yet. Sign in first."
            else -> raw
        }
    }

    private fun isTransientBridgeError(err: Throwable): Boolean {
        val lower = (err.message ?: err.javaClass.simpleName).lowercase()
        return err is java.net.ConnectException ||
            lower.contains("failed to connect") ||
            lower.contains("econnrefused") ||
            lower.contains("connection refused")
    }

    fun refresh() {
        ensureAutoRefresh()
        scope.launch {
            if (!AgyBridgeService.instance.systemConnectionState.value.isBridgeOnline) {
                AgyBridgeService.instance.awaitBridgeReady(timeoutMs = 5_000L)
            }
            var res = runCatching { call(null) }
            if (res.isFailure && isTransientBridgeError(res.exceptionOrNull()!!)) {
                kotlinx.coroutines.delay(500L)
                res = runCatching { call(null) }
            }
            res.onSuccess { _state.value = it; _error.value = null }
                .onFailure { err ->
                    // Do not flash transient 127.0.0.1:1244 errors if bridge is simply warming up / reconnecting
                    if (isTransientBridgeError(err) && _state.value != null) {
                        _error.value = null
                    } else {
                        _error.value = formatFriendlyError(err)
                    }
                }
        }
    }

    suspend fun fetchFreshState(): State? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (!AgyBridgeService.instance.systemConnectionState.value.isBridgeOnline) {
            AgyBridgeService.instance.awaitBridgeReady(timeoutMs = 4_000L)
        }
        runCatching { call(null) }.onSuccess {
            _state.value = it
            _error.value = null
        }.getOrNull()
    }

    private fun perform(action: String, body: JSONObject, accountChanged: Boolean, onDone: (Throwable?) -> Unit) {
        if (_busy.value) return
        ensureAutoRefresh()
        _busy.value = true
        scope.launch {
            if (!AgyBridgeService.instance.systemConnectionState.value.isBridgeOnline) {
                AgyBridgeService.instance.awaitBridgeReady(timeoutMs = 5_000L)
            }
            val res = runCatching { call(action, body) }
            res.onSuccess { _state.value = it; _error.value = null }
            if (res.isSuccess && accountChanged) {
                AgyBridgeService.instance.notifyAgyAccountChanged(fromInAppSwitch = true)
            }
            _busy.value = false
            val err = res.exceptionOrNull()
            if (err is NotSavedException) {
                _error.value = null
            } else if (err != null) {
                _error.value = formatFriendlyError(err)
            }
            val reportedErr = if (err != null && err !is NotSavedException) {
                Exception(formatFriendlyError(err) ?: err.message, err)
            } else err
            kotlinx.coroutines.withContext(Dispatchers.Main) { onDone(reportedErr) }
        }
    }

    fun saveCurrent(onDone: (Throwable?) -> Unit = {}) = perform(
        "save",
        JSONObject().apply {
            val fb = fallbackEmail.trim()
            if (fb.isNotBlank()) put("email", fb)
        },
        accountChanged = false,
        onDone
    )

    fun switchTo(
        email: String,
        saveCurrent: Boolean = false,
        force: Boolean = false,
        onDone: (Throwable?) -> Unit = {}
    ) {
        saveNextSignIn = false
        saveNextSignInPreviousEmail = ""
        perform(
            "switch",
            JSONObject().apply {
                put("email", email)
                put("saveCurrent", saveCurrent)
                put("force", force)
                val fb = fallbackEmail.trim()
                if (fb.isNotBlank()) put("currentEmail", fb)
            },
            accountChanged = true,
            onDone
        )
    }

    /** Add account: signs out locally without revoking saved tokens so user can sign in with another account. */
    fun clearForNewSignIn(
        saveCurrent: Boolean = false,
        force: Boolean = false,
        onDone: (Throwable?) -> Unit = {}
    ) {
        val prevEmail = activeEmail().orEmpty().ifBlank { fallbackEmail.trim() }
        perform(
            "clear",
            JSONObject().apply {
                put("saveCurrent", saveCurrent)
                put("force", force)
                val fb = fallbackEmail.trim()
                if (fb.isNotBlank()) put("email", fb)
            },
            accountChanged = true
        ) { err ->
            if (err == null) {
                saveNextSignInPreviousEmail = prevEmail
                saveNextSignIn = true
            }
            onDone(err)
        }
    }

    fun delete(email: String, onDone: (Throwable?) -> Unit = {}) =
        perform("delete", JSONObject().put("email", email), accountChanged = false, onDone)
}
