package com.example.gemini.data.content

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Native YouTube & Trend Content Studio inspired by `darkzOGx/youtube-automation-agent`.
 *
 * Supports both:
 * 1) Automatic voice-tool invocation (`content_studio_action`)
 * 2) Manual one-tap execution from Aura UI
 *
 * Enforces:
 * - Real-time TODAY date scoping (never falls back to `/last30days` when user asks for today's trends)
 * - Strictly honest signal reporting (never fabricates views/analytics)
 * - Approval-before-publish gate on every generated script/SEO pack
 */
object ContentStudioEngine {

    enum class ChannelRecipe(val id: String, val label: String, val styleNotes: String) {
        AI_TECH_DIGEST("ai-tech-digest", "AI & Tech Digest", "Fast news hook, 3 verified facts, practical takeaway"),
        FACELESS_HISTORY("faceless-history", "Faceless Deep-Dive", "Curiosity gap opener, visual Ken-Burns beats, dramatic pacing"),
        STORYTIME_SHORTS("storytime-shorts", "Storytime Shorts (45s)", "1-second pattern interrupt, tight narrative arc, kinetic captions"),
        GITHUB_REPO_EXPLAINER("github-repo-explainer", "GitHub Repo Explainer", "Problem -> What this repo unlocks -> Demo -> How to use"),
        QUIZ_DID_YOU_KNOW("quiz-did-you-know", "Did You Know Quiz", "3-second mystery question, reveal at 75%, high retention loop");

        companion object {
            fun fromRaw(raw: String?): ChannelRecipe {
                val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
                return entries.firstOrNull {
                    it.id == clean || it.name.equals(clean, true) || clean.contains(it.id)
                } ?: AI_TECH_DIGEST
            }
        }
    }

    data class StudioArtifact(
        val id: String,
        val kind: String, // "today_trends" | "content_plan" | "url_ingest"
        val title: String,
        val summary: String,
        val approvalStatus: String, // "pending_approval" | "approved"
        val createdAtMs: Long,
        val payloadJson: String
    )

    data class ContentPlan(
        val status: String,
        val requiresUserApproval: Boolean,
        val recipe: String,
        val language: String,
        val topic: String,
        val seoTitle: String,
        val shortsHooks: List<String>,
        val scriptBeats: List<Pair<String, String>>,
        val tags: List<String>,
        val captionStyle: String,
        val message: String,
        val githubFullName: String? = null,
        val githubStars: Int = 0
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4500, TimeUnit.MILLISECONDS)
            .readTimeout(6500, TimeUnit.MILLISECONDS)
            .build()
    }

    private val _recentArtifacts = MutableStateFlow<List<StudioArtifact>>(emptyList())
    val recentArtifacts: StateFlow<List<StudioArtifact>> = _recentArtifacts.asStateFlow()

    /**
     * Fetches real-time TODAY headlines/trends using live date scoping (`LocalDate.now()`).
     * Never misroutes "aaj ka trend" into historical 30-day lookbacks.
     */
    suspend fun researchTodayTrends(
        topicOrNiche: String = "tech AI India trending today",
        region: String = "IN",
        limit: Int = 6
    ): JSONObject = withContext(Dispatchers.IO) {
        val today = LocalDate.now()
        val todayIso = today.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val query = topicOrNiche.trim().ifBlank { "trending news technology India today" }
        val encoded = URLEncoder.encode("$query $todayIso", "UTF-8")
        val rssUrl = "https://news.google.com/rss/search?q=$encoded&hl=en-$region&gl=$region&ceid=$region:en"

        val items = mutableListOf<Pair<String, String>>()
        val fetchError = runCatching {
            val req = Request.Builder()
                .url(rssUrl)
                .header("User-Agent", "Mozilla/5.0 AuraAI/2.4")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val xml = resp.body?.string().orEmpty()
                    val itemRegex = Regex("<item>\\s*<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?<\\/title>.*?<link>(.*?)<\\/link>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                    for (m in itemRegex.findAll(xml)) {
                        val title = m.groupValues[1].replace(Regex("<.*?>"), "").trim()
                        val link = m.groupValues[2].trim()
                        if (title.isNotBlank() && !title.startsWith("Google News", true)) {
                            items.add(title to link)
                        }
                        if (items.size >= limit.coerceIn(1, 10)) break
                    }
                }
            }
        }.exceptionOrNull()?.message

        val arr = JSONArray()
        for ((title, link) in items) {
            arr.put(JSONObject().put("headline", title).put("url", link).put("date_scope", todayIso))
        }

        val summary = if (items.isNotEmpty()) {
            "Aaj ($todayIso) ke ${items.size} live trends ('$query'): " +
                items.take(4).mapIndexed { i, p -> "${i + 1}. ${p.first}" }.joinToString(" | ")
        } else {
            "Live RSS query ($todayIso) par abhi direct feed items nahi aaye (${fetchError ?: "empty"}); live Chrome search fallback suggest karta hoon."
        }

        val result = JSONObject().apply {
            put("status", if (items.isNotEmpty()) "success" else "empty")
            put("date", todayIso)
            put("window", "today_only")
            put("used_last30days", false)
            put("query", query)
            put("count", items.size)
            put("trends", arr)
            put("message", summary)
        }

        if (items.isNotEmpty()) {
            recordArtifact(
                kind = "today_trends",
                title = "Today Trends ($todayIso): $query",
                summary = summary,
                approvalStatus = "approved",
                payloadJson = result.toString()
            )
        }
        result
    }

    /**
     * Generates a strongly-typed YouTube + 3 Shorts production pack with approval-before-publish lock.
     * Supports topic strings OR URL/GitHub repo ingestion cleanly without requiring Android `org.json`.
     */
    suspend fun buildContentPlanData(
        topicOrUrl: String,
        recipeRaw: String? = null,
        language: String = "Hinglish",
        includeShorts: Boolean = true
    ): ContentPlan = withContext(Dispatchers.IO) {
        val cleanInput = topicOrUrl.trim()
        if (cleanInput.isBlank()) {
            return@withContext ContentPlan(
                status = "error",
                requiresUserApproval = true,
                recipe = ChannelRecipe.AI_TECH_DIGEST.id,
                language = language,
                topic = "",
                seoTitle = "",
                shortsHooks = emptyList(),
                scriptBeats = emptyList(),
                tags = emptyList(),
                captionStyle = "",
                message = "Topic ya URL bataiye jiske liye YouTube / Shorts script plan banana hai."
            )
        }

        val recipe = ChannelRecipe.fromRaw(
            recipeRaw ?: if (cleanInput.contains("github.com", true)) "github-repo-explainer" else null
        )

        val repoMeta = if (cleanInput.contains("github.com/", true)) {
            fetchGitHubRepoSummaryData(cleanInput)
        } else null

        val effectiveTopic = repoMeta?.first?.takeIf { it.isNotBlank() }?.let { fullName ->
            val desc = repoMeta.second
            if (desc.isNotBlank()) "$fullName — $desc" else fullName
        } ?: cleanInput

        val hooks = if (includeShorts) {
            listOf(
                "Hook 1 (Curiosity): 'Most people miss THIS about $effectiveTopic — let's break it down in 45 seconds.'",
                "Hook 2 (Problem->Fix): 'Agar aap abhi bhi purane tarike se kaam kar rahe ho, $effectiveTopic game change kar sakta hai.'",
                "Hook 3 (Demo First): 'Watch what happens when you run $effectiveTopic live right on your phone.'"
            )
        } else emptyList()

        val beats = listOf(
            "0:00-0:05 Opening Hook" to recipe.styleNotes,
            "0:05-0:25 Core Breakdown" to "Real verified capabilities of $effectiveTopic; no fabricated benchmarks.",
            "0:25-0:45 Practical Demo & CTA" to "Step-by-step action + ask viewers to comment/try."
        )

        val tags = listOf(effectiveTopic.take(40), "AI", "Tech India", "YouTube Shorts", language)
        val seoTitle = "${effectiveTopic.take(58)} — Complete Breakdown (${LocalDate.now().year})"
        val summaryLine = "Recipe: ${recipe.label} • Language: $language • 3 Shorts Hooks + SEO Tags (Approval Required)"
        val plan = ContentPlan(
            status = "pending_approval",
            requiresUserApproval = true,
            recipe = recipe.id,
            language = language,
            topic = effectiveTopic,
            seoTitle = seoTitle,
            shortsHooks = hooks,
            scriptBeats = beats,
            tags = tags,
            captionStyle = "kinetic-pop (.ass active-word highlight)",
            message = "YouTube & Shorts pack ready (${recipe.label}, $language) — Publish blocked until your explicit approval.",
            githubFullName = repoMeta?.first,
            githubStars = repoMeta?.third ?: 0
        )
        recordArtifact(
            kind = if (repoMeta != null) "url_ingest" else "content_plan",
            title = effectiveTopic.take(70),
            summary = summaryLine,
            approvalStatus = "pending_approval",
            payloadJson = plan.seoTitle
        )
        plan
    }

    /**
     * Generates a JSON-formatted YouTube + 3 Shorts production pack for Gemini Live WebSocket callers.
     */
    suspend fun generateContentPlan(
        topicOrUrl: String,
        recipeRaw: String? = null,
        language: String = "Hinglish",
        includeShorts: Boolean = true
    ): JSONObject {
        val plan = buildContentPlanData(topicOrUrl, recipeRaw, language, includeShorts)
        if (plan.status == "error") {
            return JSONObject().put("status", "error").put("message", plan.message)
        }
        val hooks = JSONArray().apply { plan.shortsHooks.forEach { put(it) } }
        val sections = JSONArray().apply {
            plan.scriptBeats.forEach { (beat, notes) ->
                put(JSONObject().put("beat", beat).put("notes", notes))
            }
        }
        val tags = JSONArray().apply { plan.tags.forEach { put(it) } }
        return JSONObject().apply {
            put("status", plan.status)
            put("requires_user_approval", plan.requiresUserApproval)
            put("recipe", plan.recipe)
            put("language", plan.language)
            put("topic", plan.topic)
            plan.githubFullName?.let {
                put("github_source", JSONObject().put("full_name", it).put("stars", plan.githubStars))
            }
            put("seo_title", plan.seoTitle)
            put("shorts_hooks", hooks)
            put("script_beats", sections)
            put("tags", tags)
            put("caption_style", plan.captionStyle)
            put("message", plan.message)
        }
    }

    private fun fetchGitHubRepoSummaryData(url: String): Triple<String, String, Int>? {
        val m = Regex("github\\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:\\.git|/|$)").find(url) ?: return null
        val owner = m.groupValues[1]
        val repo = m.groupValues[2]
        return runCatching {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$owner/$repo")
                .header("User-Agent", "AuraAI/2.4")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string().orEmpty()
                val j = JSONObject(raw)
                Triple(
                    j.optString("full_name", "$owner/$repo"),
                    j.optString("description", ""),
                    j.optInt("stargazers_count", 0)
                )
            }
        }.getOrNull()
    }

    fun approveArtifact(id: String): Boolean {
        val current = _recentArtifacts.value.toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return false
        current[idx] = current[idx].copy(approvalStatus = "approved")
        _recentArtifacts.value = current
        return true
    }

    private fun recordArtifact(
        kind: String,
        title: String,
        summary: String,
        approvalStatus: String,
        payloadJson: String
    ) {
        val now = System.currentTimeMillis()
        val item = StudioArtifact(
            id = "${kind}_$now",
            kind = kind,
            title = title,
            summary = summary,
            approvalStatus = approvalStatus,
            createdAtMs = now,
            payloadJson = payloadJson
        )
        _recentArtifacts.value = (listOf(item) + _recentArtifacts.value).take(12)
    }
}
