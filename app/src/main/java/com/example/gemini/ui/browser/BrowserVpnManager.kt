package com.example.gemini.ui.browser

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor

/**
 * Manages VPN status detection and per-app WebView proxy routing (HTTP / SOCKS5)
 * via [ProxyController] so browser traffic routes cleanly through the configured VPN/proxy
 * or detects an active device-wide Android VPN.
 */
object BrowserVpnManager {
    private const val TAG = "BrowserVpnManager"
    private const val PREFS = "aura_browser_vpn"
    private const val KEY_ENABLED = "proxy_enabled"
    private const val KEY_SCHEME = "proxy_scheme"
    private const val KEY_HOST = "proxy_host"
    private const val KEY_PORT = "proxy_port"
    private const val KEY_BYPASS = "proxy_bypass"

    data class VpnState(
        val systemVpnActive: Boolean = false,
        val proxyEnabled: Boolean = false,
        val proxyScheme: String = "http",
        val proxyHost: String = "",
        val proxyPort: String = "",
        val bypassLocal: Boolean = true,
        val proxySupported: Boolean = false,
        val lastError: String? = null
    ) {
        val isProtected: Boolean get() = systemVpnActive || (proxyEnabled && proxyHost.isNotBlank() && proxyPort.isNotBlank())
        val statusLabel: String
            get() = when {
                proxyEnabled && proxyHost.isNotBlank() && proxyPort.isNotBlank() ->
                    "Proxy · ${proxyScheme.uppercase()} $proxyHost:$proxyPort"
                systemVpnActive -> "Connected · Device VPN"
                else -> "Disconnected"
            }
    }

    private val _state = MutableStateFlow(VpnState())
    val state: StateFlow<VpnState> = _state.asStateFlow()

    private var loaded = false

    fun refresh(context: Context) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val systemVpn = isSystemVpnActive(appCtx)
        val supported = runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)
        val enabled = prefs.getBoolean(KEY_ENABLED, false)
        val scheme = prefs.getString(KEY_SCHEME, "http") ?: "http"
        val host = prefs.getString(KEY_HOST, "") ?: ""
        val port = prefs.getString(KEY_PORT, "") ?: ""
        val bypass = prefs.getBoolean(KEY_BYPASS, true)
        _state.value = _state.value.copy(
            systemVpnActive = systemVpn,
            proxyEnabled = enabled,
            proxyScheme = scheme,
            proxyHost = host,
            proxyPort = port,
            bypassLocal = bypass,
            proxySupported = supported
        )
        if (!loaded) {
            loaded = true
            if (enabled && supported && host.isNotBlank() && port.isNotBlank()) {
                applyProxyInternal(scheme, host, port, bypass)
            }
        }
    }

    fun isSystemVpnActive(context: Context): Boolean = runCatching {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching false
        val active = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }.getOrDefault(false)

    fun saveAndApply(
        context: Context,
        enabled: Boolean,
        scheme: String,
        host: String,
        port: String,
        bypassLocal: Boolean
    ): Result<Unit> {
        val cleanScheme = if (scheme.equals("socks5", ignoreCase = true)) "socks5" else "http"
        val cleanHost = host.trim()
        val cleanPort = port.trim()

        if (enabled) {
            if (cleanHost.isBlank()) {
                val err = "Enter a valid proxy host or IP address"
                _state.value = _state.value.copy(lastError = err)
                return Result.failure(IllegalArgumentException(err))
            }
            val portInt = cleanPort.toIntOrNull()
            if (portInt == null || portInt !in 1..65535) {
                val err = "Enter a valid port (1–65535)"
                _state.value = _state.value.copy(lastError = err)
                return Result.failure(IllegalArgumentException(err))
            }
        }

        val appCtx = context.applicationContext
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_SCHEME, cleanScheme)
            .putString(KEY_HOST, cleanHost)
            .putString(KEY_PORT, cleanPort)
            .putBoolean(KEY_BYPASS, bypassLocal)
            .commit()

        val supported = runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)
        val systemVpn = isSystemVpnActive(appCtx)

        val applyErr = if (!supported) {
            if (enabled) "WebView proxy override is not supported by this device's WebView" else null
        } else if (enabled) {
            applyProxyInternal(cleanScheme, cleanHost, cleanPort, bypassLocal)
        } else {
            clearProxyInternal()
        }

        _state.value = VpnState(
            systemVpnActive = systemVpn,
            proxyEnabled = enabled && applyErr == null,
            proxyScheme = cleanScheme,
            proxyHost = cleanHost,
            proxyPort = cleanPort,
            bypassLocal = bypassLocal,
            proxySupported = supported,
            lastError = applyErr
        )
        return if (applyErr == null) Result.success(Unit) else Result.failure(IllegalStateException(applyErr))
    }

    private fun applyProxyInternal(scheme: String, host: String, port: String, bypassLocal: Boolean): String? =
        runCatching {
            val proxyUrl = "$scheme://$host:$port"
            val builder = ProxyConfig.Builder().addProxyRule(proxyUrl)
            if (bypassLocal) {
                builder.addBypassRule("127.0.0.1")
                builder.addBypassRule("localhost")
                builder.addBypassRule("10.*")
                builder.addBypassRule("192.168.*")
            }
            val exec = Executor { cmd -> cmd.run() }
            ProxyController.getInstance().setProxyOverride(builder.build(), exec) {}
            null
        }.getOrElse { e ->
            Log.w(TAG, "Failed to apply proxy: ${e.message}")
            e.message ?: "Failed to apply proxy"
        }

    private fun clearProxyInternal(): String? =
        runCatching {
            val exec = Executor { cmd -> cmd.run() }
            ProxyController.getInstance().clearProxyOverride(exec) {}
            null
        }.getOrElse { e ->
            Log.w(TAG, "Failed to clear proxy: ${e.message}")
            e.message ?: "Failed to clear proxy"
        }

    fun openSystemVpnSettings(context: Context) {
        val opened = runCatching {
            context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }.isSuccess
        if (!opened) {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }
    }
}
