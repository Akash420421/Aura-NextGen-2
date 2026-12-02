package com.example.gemini.data.automation

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Background Web Research engine for Aura Voice.
 * Tries Gemini Google Search Grounding first (when an API key is provided), then falls back
 * across DuckDuckGo HTML, DuckDuckGo Lite, Google Mobile HTML, and Wikipedia OpenSearch JSON API
 * so voice search never fails silently or claims an external platform API is required.
 */
object BuiltInChromeEngine {

    private const val TAG = "BuiltInChromeEngine"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(9, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val TODAY_INTENT_REGEX = Regex(
        """(?iu)\b(?:aaj|today|today'?s|abhi|right\s+now|latest|breaking|headlines?|current|live|24\s*hours?|is\s+waqt|taza|taaza)\b"""
    )
    private val LAST30_EXPLICIT_REGEX = Regex(
        """(?iu)(?:/last30days\b|\blast\s+30\s*days?\b|\bpast\s+30\s*days?\b|\b30\s*days?\b|\bpichhle\s+(?:30|tees)\s*din|\bek\s+mahine\b|\bpast\s+month\b|\bthis\s+month\b|\bmonthly\s+trend|\bcommunity\s+pulse\b)"""
    )

    internal fun currentIsoDate(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())

    /**
     * Resolves whether a voice/chat research query should use `/last30days` vs today's live web search.
     * Requests asking for "aaj" / "today" / "latest" NEVER get forced onto 30-day historical reports.
     */
    fun shouldUseLast30Days(query: String, requestedFlag: Boolean): Boolean {
        val q = query.trim()
        if (q.isBlank()) return false
        if (LAST30_EXPLICIT_REGEX.containsMatchIn(q)) return true
        if (TODAY_INTENT_REGEX.containsMatchIn(q)) return false
        return requestedFlag && !q.contains("news", ignoreCase = true)
    }

    fun formatDelegatedResearchPrompt(query: String, requestedFlag: Boolean): Pair<String, Boolean> {
        val clean = query.trim()
        val useLast30 = shouldUseLast30Days(clean, requestedFlag)
        return if (useLast30) {
            val prompt = if (clean.startsWith("/last30days", ignoreCase = true)) clean else "/last30days $clean"
            prompt to true
        } else {
            val withoutSlash = clean.replace(Regex("(?i)^/last30days\\s*"), "").trim()
            val today = currentIsoDate()
            val prompt = if (TODAY_INTENT_REGEX.containsMatchIn(withoutSlash)) {
                "Search live web for TODAY ($today) ONLY — give today's latest current updates and do NOT use 30-day history or /last30days: $withoutSlash"
            } else {
                withoutSlash
            }
            prompt to false
        }
    }

    suspend fun searchAndExtract(query: String, geminiApiKey: String = ""): String = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return@withContext "Empty search query provided."
        val todayDate = currentIsoDate()
        val isTodayQuery = TODAY_INTENT_REGEX.containsMatchIn(cleanQuery)
        val webSearchQuery = if (isTodayQuery && !cleanQuery.contains(todayDate)) {
            "$cleanQuery $todayDate"
        } else {
            cleanQuery
        }

        if (geminiApiKey.isNotBlank()) {
            searchViaGeminiGrounding(cleanQuery, geminiApiKey.trim(), todayDate, isTodayQuery)?.let { grounded ->
                return@withContext grounded
            }
        }

        val encodedQuery = runCatching { URLEncoder.encode(webSearchQuery, "UTF-8") }.getOrDefault(webSearchQuery)

        // 1. DuckDuckGo HTML
        fetchUrl("https://html.duckduckgo.com/html/?q=$encodedQuery")?.let { html ->
            val ddg = parseDuckDuckGoHtml(html)
            if (ddg.isNotEmpty()) {
                return@withContext "Search Results ($todayDate) for '$cleanQuery':\n\n${ddg.joinToString("\n\n")}"
            }
        }

        // 2. DuckDuckGo Lite (cleaner HTML with lower CAPTCHA risk on mobile networks)
        fetchUrl("https://lite.duckduckgo.com/lite/?q=$encodedQuery")?.let { liteHtml ->
            val lite = parseDuckDuckGoLite(liteHtml)
            if (lite.isNotEmpty()) {
                return@withContext "Search Results ($todayDate) for '$cleanQuery':\n\n${lite.joinToString("\n\n")}"
            }
        }

        // 3. Google Search HTML (multi-selector fallback)
        fetchUrl("https://www.google.com/search?q=$encodedQuery&hl=en")?.let { googleHtml ->
            val googleSnippets = parseGoogleHtml(googleHtml)
            if (googleSnippets.isNotEmpty()) {
                return@withContext "Search Results ($todayDate) for '$cleanQuery':\n\n${googleSnippets.joinToString("\n\n")}"
            }
        }

        // 4. Wikipedia OpenSearch JSON API fallback
        searchWikipediaOpenSearch(encodedQuery)?.let { wiki ->
            return@withContext "Reference Results for '$cleanQuery':\n\n$wiki"
        }

        return@withContext "Could not retrieve web snippets for '$cleanQuery'. You can delegate this query to chat with delegate_research_to_chat."
    }

    private fun searchViaGeminiGrounding(
        query: String,
        apiKey: String,
        todayDate: String,
        isTodayQuery: Boolean
    ): String? {
        return runCatching {
            val recencyNote = if (isTodayQuery) {
                "Today's date is $todayDate. Prioritize strictly TODAY'S ($todayDate) latest breaking updates/trends and explicitly mention today's date instead of old 30-day roundups."
            } else {
                "Today's date is $todayDate."
            }
            val bodyJson = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply {
                        put(
                            "text",
                            "$recencyNote Search the web and give a concise, accurate, up-to-date factual answer (3-5 crisp bullet points with key facts, dates, metrics, or current items) for: $query"
                        )
                    }))
                }))
                put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.2)
                    put("maxOutputTokens", 450)
                })
            }

            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
                .header("Content-Type", "application/json")
                .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Gemini grounded search HTTP ${resp.code}")
                    return null
                }
                val raw = resp.body?.string().orEmpty()
                if (raw.isBlank()) return null
                val json = JSONObject(raw)
                val cand = json.optJSONArray("candidates")?.optJSONObject(0) ?: return null
                val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: return null
                val text = buildString {
                    for (i in 0 until parts.length()) {
                        val t = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                        if (t.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append(t.trim())
                        }
                    }
                }.trim()
                if (text.isBlank()) return null

                val sources = mutableListOf<String>()
                val chunks = cand.optJSONObject("groundingMetadata")?.optJSONArray("groundingChunks")
                if (chunks != null) {
                    val seen = HashSet<String>()
                    for (i in 0 until chunks.length()) {
                        val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: continue
                        val title = web.optString("title", "").trim()
                        val rawUri = web.optString("uri", "").trim()
                        val resolvedUri = if (rawUri.contains("vertexaisearch.cloud.google.com") || rawUri.contains("grounding-api-redirect")) {
                            resolveRedirectTargetUrl(rawUri) ?: rawUri
                        } else rawUri
                        val realDomain = com.example.gemini.domain.chat.CitationDomainExtractor.extractRealDomain(resolvedUri, title)
                        val label = title.takeIf { it.isNotBlank() && !it.contains("vertexaisearch", ignoreCase = true) } ?: realDomain
                        val dedupKey = "${realDomain.lowercase()}|$resolvedUri"
                        if (seen.add(dedupKey)) {
                            sources.add(if (resolvedUri.isNotBlank()) "$label ($resolvedUri)" else label)
                            if (sources.size >= 4) break
                        }
                    }
                }

                buildString {
                    append("Live Google Search Results for '").append(query).append("':\n")
                    append(text)
                    if (sources.isNotEmpty()) {
                        append("\n\nSources: ").append(sources.joinToString(" | "))
                    }
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "Gemini grounded search fallback triggered: ${err.message}")
        }.getOrNull()
    }

    private fun resolveRedirectTargetUrl(url: String): String? {
        return runCatching {
            val noRedirectClient = httpClient.newBuilder()
                .followRedirects(false)
                .connectTimeout(1500, TimeUnit.MILLISECONDS)
                .readTimeout(1500, TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", USER_AGENT)
                .build()
            noRedirectClient.newCall(req).execute().use { resp ->
                val loc = resp.header("Location")?.trim()
                if (!loc.isNullOrBlank() &&
                    (loc.startsWith("http://") || loc.startsWith("https://")) &&
                    !com.example.gemini.domain.chat.CitationDomainExtractor.isRedirectProxyUrl(loc)
                ) {
                    loc
                } else null
            }
        }.getOrNull()
    }

    private fun fetchUrl(url: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9,hi;q=0.8")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            }
        }.onFailure { err ->
            Log.w(TAG, "HTTP fetch failed ($url): ${err.message}")
        }.getOrNull()
    }

    private fun parseDuckDuckGoHtml(html: String): List<String> {
        val results = mutableListOf<String>()
        runCatching {
            val resultPattern = Pattern.compile(
                "<(?:a|div)[^>]*class=\"[^\"]*result__snippet[^\"]*\"[^>]*>(.*?)</(?:a|div)>",
                Pattern.DOTALL or Pattern.CASE_INSENSITIVE
            )
            val matcher = resultPattern.matcher(html)
            while (matcher.find() && results.size < 5) {
                val cleanText = stripHtmlTags(matcher.group(1) ?: "").trim()
                if (cleanText.length > 20) {
                    results.add("${results.size + 1}. $cleanText")
                }
            }
        }
        return results
    }

    private fun parseDuckDuckGoLite(html: String): List<String> {
        val results = mutableListOf<String>()
        runCatching {
            val snippetPattern = Pattern.compile(
                "<td[^>]*class=[\"'][^\"']*result-snippet[^\"']*[\"'][^>]*>(.*?)</td>",
                Pattern.DOTALL or Pattern.CASE_INSENSITIVE
            )
            val matcher = snippetPattern.matcher(html)
            while (matcher.find() && results.size < 5) {
                val cleanText = stripHtmlTags(matcher.group(1) ?: "").trim()
                if (cleanText.length > 20) {
                    results.add("${results.size + 1}. $cleanText")
                }
            }
        }
        return results
    }

    private fun parseGoogleHtml(html: String): List<String> {
        val results = mutableListOf<String>()
        runCatching {
            val snippetPattern = Pattern.compile(
                "<(?:div|span)[^>]*class=\"[^\"]*(?:VwiC3b|BNeawe|s3v9rd)[^\"]*\"[^>]*>(.*?)</(?:div|span)>",
                Pattern.DOTALL or Pattern.CASE_INSENSITIVE
            )
            val matcher = snippetPattern.matcher(html)
            val seen = HashSet<String>()
            while (matcher.find() && results.size < 5) {
                val cleanText = stripHtmlTags(matcher.group(1) ?: "").trim()
                if (cleanText.length > 25 && seen.add(cleanText.lowercase())) {
                    results.add("${results.size + 1}. $cleanText")
                }
            }
        }
        return results
    }

    private fun searchWikipediaOpenSearch(encodedQuery: String): String? {
        return runCatching {
            val raw = fetchUrl(
                "https://en.wikipedia.org/w/api.php?action=opensearch&search=$encodedQuery&limit=4&namespace=0&format=json"
            ) ?: return null
            val arr = JSONArray(raw)
            val titles = arr.optJSONArray(1) ?: return null
            val descs = arr.optJSONArray(2)
            val urls = arr.optJSONArray(3)
            val lines = mutableListOf<String>()
            for (i in 0 until titles.length()) {
                val t = titles.optString(i, "").trim()
                val d = descs?.optString(i, "")?.trim().orEmpty()
                val u = urls?.optString(i, "")?.trim().orEmpty()
                if (t.isNotBlank()) {
                    val item = buildString {
                        append("${i + 1}. $t")
                        if (d.isNotBlank()) append(": $d")
                        if (u.isNotBlank()) append(" ($u)")
                    }
                    lines.add(item)
                }
            }
            lines.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
        }.getOrNull()
    }

    private fun stripHtmlTags(html: String): String {
        return html.replace(Regex("<[^>]*>"), " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("\\s+"), " ")
    }
}
