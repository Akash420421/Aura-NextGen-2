package com.example.gemini.data.remote.core

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * The proxy choice for the app's connections to the bridge, the AGY hub and other servers on this phone or the local
 * network: those always go direct; everything else follows the phone's proxy setting as before.
 */
object LocalDirectProxySelector : ProxySelector() {
    private val direct = listOf(Proxy.NO_PROXY)

    override fun select(uri: URI?): List<Proxy> {
        val host = uri?.host?.removePrefix("[")?.removeSuffix("]")
        if (host != null && isLocalAddress(host)) return direct
        val system = getDefault()
        if (system == null || system === this) return direct
        return system.select(uri)
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        val system = getDefault() ?: return
        if (system !== this && uri != null && sa != null && ioe != null) runCatching { system.connectFailed(uri, sa, ioe) }
    }

    /** True for loopback (127.0.0.1, ::1, localhost), private/link-local LAN ranges, or Tailscale 100.64.0.0/10. */
    fun isLocalAddress(host: String): Boolean {
        val h = host.trim().lowercase().removeSuffix(".")
        if (h == "localhost" || h.endsWith(".localhost") || h == "ip6-localhost") return true
        val literal = h.isNotEmpty() && (
            h.all { it.isDigit() || it == '.' } ||
                (':' in h && h.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' })
        )
        if (!literal) return false
        val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return false
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) {
            return true
        }
        val b = addr.address
        return when (b.size) {
            4 -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64 // 100.64.0.0/10
            16 -> (b[0].toInt() and 0xFE) == 0xFC // fc00::/7
            else -> false
        }
    }

    /** The proxy Android's default ProxySelector would use for [url] right now, or null if direct. */
    fun systemProxyFor(url: String): Proxy? = runCatching {
        val system = ProxySelector.getDefault() ?: return null
        system.select(URI(url)).firstOrNull { it.type() != Proxy.Type.DIRECT }
    }.getOrNull()
}
