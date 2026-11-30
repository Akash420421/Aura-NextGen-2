package com.example.gemini.domain.chat

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Extracts clean website source domains from web search outputs & Gemini grounding citations,
 * ensuring redirect wrappers like `vertexaisearch.cloud.google.com` never appear as site names.
 */
object CitationDomainExtractor {

    data class WebSource(
        val host: String,
        val url: String
    )

    private val DOMAIN_TOKEN_REGEX = Regex("""\b([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9-]{2,})+)\b""", RegexOption.IGNORE_CASE)
    private val BULLET_DOC_REGEX = Regex("""(?:^|\n)\s*•\s*([^\n(]+?)\s*\((https?://[^)\s]+)\)""")
    private val MARKDOWN_LINK_REGEX = Regex("""\[([^\]\n]+)\]\((https?://[^)\s]+)\)""")
    private val PAREN_SOURCE_REGEX = Regex("""([A-Za-z0-9._\-\s]{2,60}?)\s*\((https?://[^)\s]+)\)""")
    private val BARE_URL_REGEX = Regex("""https?://[^\s)\]>"]+""", RegexOption.IGNORE_CASE)

    fun isRedirectProxyUrl(url: String): Boolean {
        val host = rawHost(url)
        return isRedirectProxyHost(host) ||
            url.contains("grounding-api-redirect", ignoreCase = true) ||
            url.contains("vertexaisearch.cloud.google.com", ignoreCase = true)
    }

    fun isRedirectProxyHost(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT).removePrefix("www.")
        return h == "vertexaisearch.cloud.google.com" ||
            h.endsWith(".vertexaisearch.cloud.google.com") ||
            h == "google.com" && false
    }

    fun rawHost(url: String): String =
        runCatching { URI(url.trim()).host?.removePrefix("www.")?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")

    fun extractRealDomain(url: String, titleOrHint: String = ""): String {
        val cleanUrl = url.trim()
        val unwrapped = unwrapRedirectQueryParam(cleanUrl) ?: cleanUrl
        val host = rawHost(unwrapped)
        if (host.isNotBlank() && !isRedirectProxyHost(host) && !unwrapped.contains("grounding-api-redirect", ignoreCase = true)) {
            return host
        }

        val cleanHint = titleOrHint.trim()
        if (cleanHint.isNotBlank() && !cleanHint.contains("vertexaisearch", ignoreCase = true)) {
            val domainMatch = DOMAIN_TOKEN_REGEX.findAll(cleanHint)
                .map { it.groupValues[1].lowercase(Locale.ROOT).removePrefix("www.") }
                .firstOrNull { cand ->
                    val tld = cand.substringAfterLast('.')
                    tld.length in 2..12 && tld.all { it.isLetter() } && !isRedirectProxyHost(cand)
                }
            if (!domainMatch.isNullOrBlank()) return domainMatch

            val label = cleanHint
                .replace(Regex("""https?://\S+"""), "")
                .trim(' ', '-', '|', ':', '(', ')')
            if (label.isNotBlank() && !label.contains("grounding-api-redirect", ignoreCase = true)) {
                return label.take(36)
            }
        }

        return "Web source"
    }

    fun extractSourcesFromToolOutput(
        output: String,
        commandUrl: String = "",
        isReader: Boolean = false
    ): List<WebSource> {
        val seenKeys = LinkedHashSet<String>()
        val results = mutableListOf<WebSource>()

        fun addSource(rawUrl: String, labelHint: String) {
            val u = rawUrl.trim().trimEnd('.', ',', ';', ')', ']')
            if (!u.startsWith("http://") && !u.startsWith("https://")) return
            val label = extractRealDomain(u, labelHint).ifBlank { return }
            val dedupeKey = if (isRedirectProxyUrl(u)) {
                "${label.lowercase(Locale.ROOT)}|${u.takeLast(24)}"
            } else {
                label.lowercase(Locale.ROOT)
            }
            if (seenKeys.add(dedupeKey)) {
                results += WebSource(host = label, url = u)
            }
        }

        if (isReader && commandUrl.isNotBlank()) {
            addSource(commandUrl, "")
        }

        BULLET_DOC_REGEX.findAll(output).forEach { m ->
            addSource(m.groupValues[2], m.groupValues[1])
        }
        MARKDOWN_LINK_REGEX.findAll(output).forEach { m ->
            addSource(m.groupValues[2], m.groupValues[1])
        }
        PAREN_SOURCE_REGEX.findAll(output).forEach { m ->
            addSource(m.groupValues[2], m.groupValues[1])
        }
        BARE_URL_REGEX.findAll(output).forEach { m ->
            addSource(m.value, "")
        }

        return results
    }

    private fun unwrapRedirectQueryParam(url: String): String? {
        return runCatching {
            val query = URI(url).rawQuery ?: return@runCatching null
            for (pair in query.split('&')) {
                val k = pair.substringBefore('=').lowercase(Locale.ROOT)
                if (k == "url" || k == "q" || k == "u" || k == "target" || k == "dest") {
                    val v = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8").trim()
                    if (v.startsWith("http://") || v.startsWith("https://")) return@runCatching v
                }
            }
            null
        }.getOrNull()
    }
}
