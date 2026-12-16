package com.example.gemini.domain.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Classifies transient transport / connectivity drops (such as switching between Wi-Fi and Mobile Data)
 * separately from real API/auth errors so chat UIs can show a simple "Connection lost" status and
 * automatically clear it once internet connectivity returns.
 */
object NetworkErrorPolicy {
    private val _onlineFlow = MutableStateFlow(true)
    val onlineFlow: StateFlow<Boolean> = _onlineFlow.asStateFlow()

    @Volatile
    var isOnline: Boolean = true
        private set

    fun setOnline(online: Boolean) {
        isOnline = online
        _onlineFlow.value = online
    }

    private val NON_TRANSIENT_MARKERS = listOf(
        "invalid api key",
        "incorrect api key",
        "invalid_api_key",
        "invalid credentials",
        "authentication",
        "unauthorized",
        "not signed in",
        "insufficient quota",
        "insufficient_quota",
        "credit balance",
        "billing",
        "rate limit",
        "model not found",
        "model_not_found"
    )

    private val TRANSIENT_NETWORK_MARKERS = listOf(
        "unable to resolve host",
        "unknownhost",
        "failed to connect",
        "connection refused",
        "connection reset",
        "connection abort",
        "software caused connection abort",
        "broken pipe",
        "unexpected end of stream",
        "network is unreachable",
        "network unreachable",
        "no address associated",
        "name or service not known",
        "connection lost",
        "cannot reach",
        "cannot connect",
        "stream closed",
        "stream terminated",
        "transport error",
        "fetch failed",
        "econn",
        "enotfound",
        "enetunreach",
        "ehostunreach",
        "eai_again",
        "timed out",
        "timeout",
        "socket",
        "reset by peer"
    )

    fun isTransientNetworkError(
        title: String = "",
        message: String = "",
        errorCode: Int? = null,
        currentlyOnline: Boolean = isOnline
    ): Boolean {
        if (errorCode != null && errorCode in listOf(400, 401, 402, 403, 404, 429)) {
            return false
        }
        val combined = "$title\n$message".lowercase()
        if (combined.isBlank()) return !currentlyOnline
        if (NON_TRANSIENT_MARKERS.any { combined.contains(it) }) return false
        if (TRANSIENT_NETWORK_MARKERS.any { combined.contains(it) }) return true
        if (!currentlyOnline && (
                title.contains("provider error", ignoreCase = true) ||
                    title.contains("request failed", ignoreCase = true) ||
                    title.contains("connection", ignoreCase = true) ||
                    title.contains("offline", ignoreCase = true) ||
                    title.contains("error", ignoreCase = true)
                )
        ) {
            return true
        }
        if (title.equals("Provider error", ignoreCase = true) && (
                combined.contains("network") ||
                    combined.contains("offline") ||
                    combined.contains("terminated") ||
                    combined.contains("eof")
                )
        ) {
            return true
        }
        return false
    }
}
