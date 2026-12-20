package com.example.gemini.data.live

import java.util.Locale

/**
 * Pure-Kotlin conversation lookup and ranking engine for voice chat switching.
 * Prioritizes pinned conversations, strips Hindi/Hinglish/English command fillers,
 * and scores exact, prefix, substring, and token matches across title, project, and summary.
 */
object ChatMatcher {

    data class ChatCandidate(
        val id: String,
        val title: String,
        val projectName: String = "",
        val workspaceUri: String = "",
        val summary: String = "",
        val digest: String = "",
        val hasGeneratedImage: Boolean = false,
        val updatedAt: Long = 0L,
        val isPinned: Boolean = false,
        val isArchived: Boolean = false,
        val isActiveSession: Boolean = false,
        val agentName: String = "AGY",
        val matchHits: Int = 0
    )

    data class TimeWindowHint(
        val targetAgeMs: Long,
        val toleranceMs: Long,
        val label: String
    )

    data class MatchResult(
        val candidate: ChatCandidate,
        val score: Int,
        val reason: String
    )

    private val FILLER_TOKENS = setOf(
        "chat", "chats", "session", "conversation", "thread",
        "kholo", "khol", "kholdo", "kholne", "kholna", "open", "show", "dikhao", "dikha",
        "jao", "chalo", "switch", "turn", "bhej", "me", "mein", "par", "pe", "ko", "ka", "ki", "ke",
        "wala", "wali", "wale", "wo", "woh", "ye", "yeh", "jo", "hai", "tha", "thi", "the", "jisme", "jisko", "jahan",
        "please", "pls", "the", "that", "this", "named", "naam", "jiska", "usko", "use",
        "mere", "meri", "mera", "maine", "hum", "ham", "humne", "hamari", "apne", "aap",
        "app", "website", "project", "karo", "kardo", "karni", "baat", "rahe", "raha", "rahi", "tha", "hote"
    )

    private val TIME_FILLER_TOKENS = setOf(
        "min", "mins", "minute", "minutes", "mnt", "minut", "ghanta", "ghante", "ghanto",
        "hour", "hours", "hr", "hrs", "din", "day", "days", "pehle", "pahle", "pichhle", "pichle",
        "ago", "back", "before", "time", "der", "thodi", "thoda", "abhi", "subah", "kal", "aaj", "parso",
        "morning", "evening", "shaam", "raat", "night", "today", "yesterday", "ek", "do", "teen", "das"
    )

    private val MEDIA_IMAGE_TOKENS = setOf(
        "image", "images", "photo", "photos", "pic", "pics", "picture", "pictures", "tasveer", "drawing", "generated", "banaya", "banayi"
    )

    private val PIN_TOKENS = setOf(
        "pin", "pinned", "upar", "top", "sabse"
    )

    private val LATEST_TOKENS = setOf(
        "latest", "last", "recent", "newest", "naya", "nayi", "pichla", "pichli"
    )

    private val AGENT_ALIAS_MAP = mapOf(
        "antigravity" to "AGY",
        "agy" to "AGY",
        "expert" to "AGY",
        "codex" to "CODEX",
        "intelligent" to "CODEX",
        "opencode" to "OPENCODE",
        "claude" to "CLAUDE",
        "zcode" to "ZCODE",
        "dsh" to "DSH",
        "apikey" to "API_KEY",
        "api_key" to "API_KEY"
    )

    fun normalizeAgentAlias(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.ROOT)?.replace(Regex("[\\s-]+"), "") ?: return null
        if (clean.isBlank()) return null
        return AGENT_ALIAS_MAP[clean] ?: when {
            clean == "apikey" || clean == "api" -> "API_KEY"
            clean == "opencode" -> "OPENCODE"
            clean == "zcode" -> "ZCODE"
            clean == "antigravity" || clean == "agy" -> "AGY"
            clean == "codex" -> "CODEX"
            clean == "claude" -> "CLAUDE"
            clean == "dsh" -> "DSH"
            else -> null
        }
    }

    private fun extractInlineAgentHint(normalizedQuery: String): String? {
        val tokens = normalizedQuery.split(" ").filter { it.isNotBlank() }
        if (tokens.contains("open") && tokens.contains("code")) return "OPENCODE"
        if (tokens.contains("z") && tokens.contains("code")) return "ZCODE"
        if (tokens.contains("api") && tokens.contains("key")) return "API_KEY"
        for (tok in tokens) {
            AGENT_ALIAS_MAP[tok]?.let { return it }
        }
        return null
    }

    private val NON_ALNUM_UNICODE = Regex("[^\\p{L}\\p{M}\\p{N}]+")

    fun normalizeText(raw: String): String =
        HindiAsrNormalizer.normalize(raw)
            .lowercase(Locale.ROOT)
            .replace(NON_ALNUM_UNICODE, " ")
            .trim()

    fun tokenizeContent(raw: String): List<String> =
        normalizeText(raw)
            .split(" ")
            .map { it.trim() }
            .filter { it.length >= 2 && it !in FILLER_TOKENS }

    private fun parseHindiOrNumericValue(token: String): Double? = token.toDoubleOrNull() ?: when (token) {
        "aadha", "half" -> 0.5
        "ek", "one", "a", "an" -> 1.0
        "dedh" -> 1.5
        "do", "two" -> 2.0
        "teen", "three" -> 3.0
        "char", "four" -> 4.0
        "paanch", "panch", "five" -> 5.0
        "chhe", "six" -> 6.0
        "saat", "seven" -> 7.0
        "aath", "eight" -> 8.0
        "nau", "nine" -> 9.0
        "das", "ten" -> 10.0
        "pandrah", "fifteen" -> 15.0
        "bees", "twenty" -> 20.0
        "tees", "thirty" -> 30.0
        "pachas", "fifty" -> 50.0
        else -> null
    }

    /**
     * Extracts relative temporal hints from Hindi/Hinglish/English phrasing such as
     * "10 minute pehle", "2 ghante pehle", "thodi der pehle", "kal", "aaj subah".
     */
    fun parseTimeWindowHint(rawQuery: String): TimeWindowHint? {
        val norm = normalizeText(rawQuery)
        if (norm.isBlank()) return null

        val unitRegex = Regex(
            """\b(\d+(?:\.\d+)?|aadha|half|ek|one|dedh|do|two|teen|three|char|four|paanch|panch|five|chhe|six|saat|seven|aath|eight|nau|nine|das|ten|pandrah|fifteen|bees|twenty|tees|thirty|pachas|fifty)\s*(min|mins|minute|minutes|mnt|minut|ghanta|ghante|ghanto|hour|hours|hr|hrs|din|day|days)\b"""
        )
        unitRegex.find(norm)?.let { m ->
            val count = parseHindiOrNumericValue(m.groupValues[1]) ?: return@let
            val unit = m.groupValues[2]
            return when {
                unit.startsWith("min") || unit.startsWith("mnt") -> {
                    val target = (count * 60_000L).toLong()
                    val tol = maxOf(10 * 60_000L, target * 2)
                    TimeWindowHint(target, tol, "${count.toInt()}m_ago")
                }
                unit.startsWith("ghant") || unit.startsWith("hour") || unit.startsWith("hr") -> {
                    val target = (count * 3_600_000L).toLong()
                    val tol = maxOf(45 * 60_000L, target)
                    TimeWindowHint(target, tol, "${count.toInt()}h_ago")
                }
                else -> {
                    val target = (count * 86_400_000L).toLong()
                    val tol = maxOf(12 * 3_600_000L, target / 2)
                    TimeWindowHint(target, tol, "${count.toInt()}d_ago")
                }
            }
        }

        return when {
            norm.contains("thodi der") || norm.contains("abhi") || norm.contains("just now") || norm.contains("hal hi") ->
                TimeWindowHint(5 * 60_000L, 45 * 60_000L, "just_now")
            norm.contains("parso") || norm.contains("day before yesterday") ->
                TimeWindowHint(48 * 3_600_000L, 24 * 3_600_000L, "two_days_ago")
            norm.contains("kal") || norm.contains("yesterday") ->
                TimeWindowHint(24 * 3_600_000L, 18 * 3_600_000L, "yesterday")
            norm.contains("subah") || norm.contains("morning") ->
                TimeWindowHint(6 * 3_600_000L, 8 * 3_600_000L, "morning")
            norm.contains("aaj") || norm.contains("today") ->
                TimeWindowHint(2 * 3_600_000L, 16 * 3_600_000L, "today")
            else -> null
        }
    }

    /** Extracts pure topical keywords (excluding time/filler words) for DB & digest lookups. */
    fun extractTopicTokens(rawQuery: String): List<String> {
        val norm = normalizeText(rawQuery)
        val tokens = tokenizeContent(rawQuery)
            .filterNot { it in PIN_TOKENS || it in LATEST_TOKENS || it in TIME_FILLER_TOKENS || it.all(Char::isDigit) }
        val expanded = mutableListOf<String>()
        for (t in tokens) {
            expanded += t
            if (t == "billi") expanded += "cat"
            if (t == "tasveer") expanded += "image"
        }
        if (norm.contains("cat ") || norm.endsWith(" cat") || norm.contains("billi")) {
            expanded += "cat"
        }
        return expanded.distinct()
    }

    fun findBestMatch(
        rawQuery: String,
        candidates: List<ChatCandidate>,
        nowMs: Long = System.currentTimeMillis(),
        agentFilter: String? = null
    ): MatchResult? {
        if (candidates.isEmpty()) return null
        val normalizedQuery = normalizeText(rawQuery)
        if (normalizedQuery.isBlank()) return null

        val explicitAgent = normalizeAgentAlias(agentFilter)
        val pool = if (explicitAgent != null) {
            val filtered = candidates.filter {
                (normalizeAgentAlias(it.agentName) ?: it.agentName.uppercase(Locale.ROOT)) == explicitAgent
            }
            if (filtered.isEmpty()) return null
            filtered
        } else {
            candidates
        }
        val inlineAgentHint = explicitAgent ?: extractInlineAgentHint(normalizedQuery)

        val timeHint = parseTimeWindowHint(rawQuery)
        val rawTokens = tokenizeContent(rawQuery)
        val hasPinIntent = rawTokens.any { it in PIN_TOKENS } ||
            normalizedQuery.contains("pin kiya") ||
            normalizedQuery.contains("sabse upar")
        val hasLatestIntent = rawTokens.any { it in LATEST_TOKENS }
        val wantsArchived = normalizedQuery.contains("archiv")
        val wantsImage = rawTokens.any { it in MEDIA_IMAGE_TOKENS }

        val contentTokens = rawTokens
            .filterNot { it in PIN_TOKENS || it in LATEST_TOKENS }
            .filterNot { inlineAgentHint != null && it in AGENT_ALIAS_MAP.keys }
            .let { list ->
                if (timeHint != null) {
                    list.filterNot { it in TIME_FILLER_TOKENS || it.all(Char::isDigit) }
                } else {
                    list
                }
            }
        val expandedTopicTokens = extractTopicTokens(rawQuery)
            .filterNot { inlineAgentHint != null && it in AGENT_ALIAS_MAP.keys }
            .ifEmpty { contentTokens }
        val cleanQueryPhrase = contentTokens.joinToString(" ").trim()
        val collapsedQueryPhrase = cleanQueryPhrase.replace(" ", "")

        // Pure pinned request ("pinned chat kholo", "jo chat pin hai usko kholo", "top chat kholo")
        if (hasPinIntent && contentTokens.isEmpty()) {
            val topPinned = pool
                .filter { it.isPinned && (!it.isArchived || wantsArchived) }
                .maxByOrNull { it.updatedAt }
                ?: pool.filter { it.isPinned }.maxByOrNull { it.updatedAt }
            if (topPinned != null) {
                return MatchResult(topPinned, 900, "top_pinned")
            }
        }

        // Pure time-relative request ("10 minute pehle wali chat", "kal wali chat", "thodi der pehle jo baat ki thi")
        if (timeHint != null && contentTokens.isEmpty()) {
            val nonCurrent = pool.filter { !it.isActiveSession && (!it.isArchived || wantsArchived) }
                .ifEmpty { pool.filter { !it.isArchived || wantsArchived } }
                .ifEmpty { pool }
            val targetTimeMs = nowMs - timeHint.targetAgeMs
            val timeScored = nonCurrent
                .map { cand ->
                    val diff = kotlin.math.abs(cand.updatedAt - targetTimeMs)
                    val ageMs = (nowMs - cand.updatedAt).coerceAtLeast(0L)
                    // Exclude brand-new < 90s sessions when asking for >5m old chats if older ones exist
                    val tooFreshPenalty = if (timeHint.targetAgeMs >= 5 * 60_000L && ageMs < 90_000L) 2_000_000_000L else 0L
                    cand to (diff + tooFreshPenalty)
                }
                .minByOrNull { it.second }
            if (timeScored != null && kotlin.math.abs(timeScored.first.updatedAt - targetTimeMs) <= maxOf(timeHint.toleranceMs * 2, 2 * 3_600_000L)) {
                return MatchResult(timeScored.first, 860, "time_hint:${timeHint.label}")
            }
        }

        // Pure latest/recent request ("last chat kholo", "sabse naya chat kholo", "latest zcode chat")
        if (hasLatestIntent && contentTokens.isEmpty()) {
            val agentScoped = if (inlineAgentHint != null) {
                pool.filter { (normalizeAgentAlias(it.agentName) ?: it.agentName.uppercase(Locale.ROOT)) == inlineAgentHint }
                    .ifEmpty { pool }
            } else {
                pool
            }
            val latest = agentScoped
                .filter { !it.isActiveSession && (!it.isArchived || wantsArchived) }
                .maxByOrNull { it.updatedAt }
                ?: agentScoped.filter { !it.isArchived || wantsArchived }.maxByOrNull { it.updatedAt }
                ?: agentScoped.maxByOrNull { it.updatedAt }
            if (latest != null) {
                return MatchResult(latest, 850, "latest_recent")
            }
        }

        // Exact ID prefix fallback if query looks like an ID
        val trimmedRaw = rawQuery.trim()
        if (trimmedRaw.length >= 6 && !trimmedRaw.contains(" ")) {
            pool.firstOrNull { it.id == trimmedRaw || it.id.startsWith(trimmedRaw) }?.let {
                return MatchResult(it, 1100, "exact_id")
            }
        }

        var best: MatchResult? = null
        for (cand in pool) {
            val normTitle = normalizeText(cand.title)
            val normProject = normalizeText(
                cand.projectName.ifBlank {
                    cand.workspaceUri.removePrefix("file://").trimEnd('/').substringAfterLast('/')
                }
            )
            val normSummary = normalizeText(cand.summary)
            val normDigest = normalizeText(cand.digest)
            val titleTokens = normTitle.split(" ").filter { it.length >= 2 }.toSet()
            val projectTokens = normProject.split(" ").filter { it.length >= 2 }.toSet()
            val digestTokens = normDigest.split(" ").filter { it.length >= 2 }.toSet()

            var baseScore = 0
            var reason = ""

            if (cleanQueryPhrase.isNotBlank()) {
                val collapsedTitle = normTitle.replace(" ", "")
                when {
                    normTitle == cleanQueryPhrase || normTitle == normalizedQuery -> {
                        baseScore = 1000
                        reason = "exact_title"
                    }
                    collapsedQueryPhrase.length >= 4 && collapsedTitle == collapsedQueryPhrase -> {
                        baseScore = 920
                        reason = "collapsed_title"
                    }
                    normTitle.length >= 4 && (
                        normTitle.startsWith(cleanQueryPhrase) ||
                            cleanQueryPhrase.startsWith(normTitle)
                        ) -> {
                        baseScore = 820
                        reason = "prefix_title"
                    }
                    cleanQueryPhrase.length >= 3 && (
                        normTitle.contains(cleanQueryPhrase) ||
                            (normTitle.length >= 4 && cleanQueryPhrase.contains(normTitle))
                        ) -> {
                        baseScore = 680
                        reason = "substring_title"
                    }
                }
            }

            if (baseScore == 0 && expandedTopicTokens.isNotEmpty()) {
                val matchedTitleTokens = expandedTopicTokens.count { qt ->
                    titleTokens.any { tt ->
                        tt == qt ||
                            (qt.length >= 3 && (tt.contains(qt) || qt.contains(tt) || similarity(qt, tt) >= 0.74f))
                    }
                }
                val matchedProjTokens = expandedTopicTokens.count { qt ->
                    projectTokens.any { pt ->
                        pt == qt ||
                            (qt.length >= 3 && (pt.contains(qt) || qt.contains(pt) || similarity(qt, pt) >= 0.74f))
                    }
                }
                val matchedSummaryTokens = expandedTopicTokens.count { qt ->
                    qt.length >= 3 && normSummary.contains(qt)
                }
                val nonImageContentTokens = expandedTopicTokens.filterNot { it in MEDIA_IMAGE_TOKENS }
                val matchedDigestTokens = expandedTopicTokens.count { qt ->
                    qt.length >= 3 && (
                        digestTokens.any { dt -> dt == qt || (dt.length >= 3 && (dt.contains(qt) || qt.contains(dt))) } ||
                            normDigest.contains(qt)
                        )
                }
                val coreDigestHit = nonImageContentTokens.count { qt ->
                    qt.length >= 3 && (
                        digestTokens.any { dt -> dt == qt || (dt.length >= 3 && (dt.contains(qt) || qt.contains(dt))) } ||
                            normDigest.contains(qt)
                        )
                }

                if (matchedTitleTokens > 0 || matchedProjTokens > 0 || matchedSummaryTokens > 0 || matchedDigestTokens > 0 || cand.matchHits > 0) {
                    val ratio = ((matchedTitleTokens + matchedProjTokens + matchedDigestTokens).toFloat() / expandedTopicTokens.size.coerceAtLeast(1).toFloat())
                    val imageBoost = if (wantsImage && cand.hasGeneratedImage) 150 else 0
                    val coreBonus = coreDigestHit * 110
                    val hitBonus = cand.matchHits.coerceIn(0, 12) * 55
                    baseScore = matchedTitleTokens * 145 + matchedProjTokens * 90 + matchedSummaryTokens * 70 + matchedDigestTokens * 95 + coreBonus + imageBoost + hitBonus + (ratio * 120).toInt()
                    reason = if (matchedDigestTokens > 0 || cand.matchHits > 0 || (wantsImage && cand.hasGeneratedImage)) "memory_content_match" else "token_overlap"
                } else if (cleanQueryPhrase.length >= 4 && normTitle.length >= 4) {
                    val sim = similarity(cleanQueryPhrase, normTitle)
                    if (sim >= 0.70f) {
                        baseScore = (420 + (sim - 0.70f) * 600f).toInt()
                        reason = "fuzzy_title"
                    }
                }
            } else if (baseScore == 0 && wantsImage && cand.hasGeneratedImage) {
                baseScore = 460
                reason = "generated_image_match"
            }

            if (baseScore == 0 && inlineAgentHint != null && contentTokens.isEmpty()) {
                val candAgent = normalizeAgentAlias(cand.agentName) ?: cand.agentName.uppercase(Locale.ROOT)
                if (candAgent == inlineAgentHint) {
                    baseScore = 620
                    reason = "agent_filter_match"
                }
            }

            if (baseScore > 0) {
                var finalScore = baseScore
                if (inlineAgentHint != null && explicitAgent == null) {
                    val candAgent = normalizeAgentAlias(cand.agentName) ?: cand.agentName.uppercase(Locale.ROOT)
                    finalScore += if (candAgent == inlineAgentHint) 280 else -220
                }
                if (cand.matchHits > 0 && reason != "memory_content_match") {
                    finalScore += cand.matchHits.coerceIn(0, 12) * 45
                }
                if (timeHint != null) {
                    val diff = kotlin.math.abs(cand.updatedAt - (nowMs - timeHint.targetAgeMs))
                    if (diff <= timeHint.toleranceMs) finalScore += 140
                    else if (diff <= timeHint.toleranceMs * 2) finalScore += 60
                }
                if (cand.isActiveSession && (timeHint != null || normDigest.isNotBlank())) {
                    // Prefer prior discussions rather than the brand-new active voice turn unless it's the only strong match
                    finalScore -= 120
                }
                if (cand.isPinned) {
                    finalScore += if (hasPinIntent) 180 else 70
                }
                if (cand.isArchived && !wantsArchived) {
                    finalScore -= 40
                }
                if (finalScore > 0 && (best == null || finalScore > best.score || (finalScore == best.score && cand.updatedAt > best.candidate.updatedAt))) {
                    best = MatchResult(cand, finalScore, reason)
                }
            }
        }

        return best
    }

    private fun similarity(a: String, b: String): Float {
        if (a == b) return 1f
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1f
        val dist = levenshtein(a, b)
        return (1f - dist.toFloat() / maxLen.toFloat()).coerceIn(0f, 1f)
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m
        val prev = IntArray(n + 1) { it }
        val curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost
                )
            }
            System.arraycopy(curr, 0, prev, 0, n + 1)
        }
        return prev[n]
    }

    /**
     * Detects phrases meant to switch chats (used as safety net if Voice calls click_ui_element on Aura).
     */
    fun isLikelyChatOpenPhrase(targetName: String): Boolean {
        val lower = targetName.trim().lowercase(Locale.ROOT)
        return lower.contains("wala chat") ||
            lower.contains("wali chat") ||
            lower.contains("wale chat") ||
            lower.contains("pinned chat") ||
            lower.contains("pin chat") ||
            lower.endsWith(" chat") ||
            lower.contains("chat kholo") ||
            lower.contains("chat khol") ||
            lower.contains("chat open") ||
            (lower.contains("chat") && (lower.contains("jisme") || lower.contains("jisko") || lower.contains("pehle")))
    }
}
