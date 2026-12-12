package com.example.gemini.data.remote.core

import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

/**
 * Helpers for checking local/LAN/Tailscale literal addresses and inspecting the phone's current proxy for a URL.
 */
object LocalDirectProxySelector {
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
