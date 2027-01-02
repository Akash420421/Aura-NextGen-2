package com.example.gemini.data.vision

import java.util.Locale

/**
 * Pure detector for Sponsored / Ad reels and active short-video surfaces.
 *
 * Kept framework-free so ad-matching rules can be tested cleanly in JVM unit tests.
 */
object AdReelDetector {

    data class ReelNodeText(
        val text: String = "",
        val contentDescription: String = "",
        val viewId: String = ""
    )

    private val EXACT_AD_BADGES = setOf(
        "sponsored",
        "sponsored ad",
        "ad",
        "promoted",
        "paid partnership",
        "advertisement",
        "प्रायोजित",
        "विज्ञापन"
    )

    private val AD_PREFIXES = listOf(
        "sponsored ·",
        "sponsored •",
        "sponsored by ",
        "sponsored reel",
        "sponsored post",
        "sponsored video",
        "ad ·",
        "ad •",
        "ad starts in",
        "promoted by ",
        "paid partnership with ",
        "प्रायोजित ·",
        "प्रायोजित •",
        "विज्ञापन ·",
        "विज्ञापन •"
    )

    private val AD_SUBSTRINGS = listOf(
        "skip ad",
        "skip ads"
    )

    private val AD_COUNTDOWN_REGEX = Regex("""\bad\s+[12]\s+of\s+[12]\b""")

    private val EXPLICIT_AD_VIEW_ID_TOKENS = listOf(
        "sponsored_label",
        "sponsored_badge",
        "sponsored_text",
        "ad_badge",
        "ad_label",
        "reels_ad_label",
        "clips_sponsored",
        "clips_ad_label"
    )

    private val REEL_VIEW_ID_HINTS = listOf(
        "clips_",
        "reel_",
        "reels_",
        "shorts_",
        "short_video"
    )

    private val IG_FEED_VIEW_ID_HINTS = listOf(
        "row_feed",
        "feed_",
        "main_feed",
        "media_group"
    )

    private val IG_REELS_VIEWER_EXCLUSION_HINTS = listOf(
        "clips_",
        "reel_viewer",
        "reel_player",
        "reels_viewer"
    )

    private val IG_NON_FEED_EXCLUSION_HINTS = listOf(
        "inbox_",
        "direct_",
        "message_text",
        "message_list",
        "message_composer",
        "comment_composer",
        "layout_comment_thread",
        "comment_thread",
        "comments_list"
    )

    private val IG_NON_FEED_HEADERS = setOf(
        "messages",
        "direct messages",
        "message requests",
        "comments"
    )

    private val IG_BOTTOM_NAV_LABELS = setOf(
        "home",
        "search",
        "explore",
        "reels",
        "profile"
    )

    private val SHORT_VIDEO_PACKAGES = listOf(
        "com.instagram.android",
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "com.facebook.katana",
        "com.snapchat.android"
    )

    fun isShortVideoPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (pkg.isEmpty()) return false
        return SHORT_VIDEO_PACKAGES.any { pkg == it }
    }

    /**
     * Checks whether an accessibility node carries an ad/sponsored marker for a reel/short.
     * Trims whitespace on each field individually so trailing spaces (`"sponsored "`) never miss.
     */
    fun isReelAdNode(node: ReelNodeText): Boolean {
        val fields = listOf(node.text, node.contentDescription)
            .map { it.replace('\u00A0', ' ').trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }

        for (candidate in fields) {
            if (candidate in EXACT_AD_BADGES) return true
            if (AD_PREFIXES.any { candidate.startsWith(it) }) return true
            if (AD_SUBSTRINGS.any { candidate.contains(it) }) return true
            if (AD_COUNTDOWN_REGEX.containsMatchIn(candidate)) return true
        }

        val combined = fields.joinToString(" ").trim()
        if (combined.isNotEmpty()) {
            if (combined in EXACT_AD_BADGES) return true
            if (AD_PREFIXES.any { combined.startsWith(it) }) return true
        }

        val vid = node.viewId.trim().lowercase(Locale.ROOT)
        if (vid.isNotEmpty() && EXPLICIT_AD_VIEW_ID_TOKENS.any { vid.contains(it) }) {
            // Confirm badge view has visible label or is an explicit sponsored/ad badge container.
            return fields.isNotEmpty() ||
                vid.contains("sponsored_label") ||
                vid.contains("sponsored_badge") ||
                vid.contains("clips_sponsored") ||
                vid.contains("clips_ad_label") ||
                vid.contains("reels_ad_label") ||
                vid.contains("ad_badge") ||
                vid.contains("ad_label")
        }
        return false
    }

    fun isSponsoredOrAdReel(nodes: List<ReelNodeText>): Boolean = nodes.any(::isReelAdNode)

    /**
     * Conservative Instagram Home Feed ad guard: returns true ONLY when foreground package is
     * `com.instagram.android`, a confident sponsored/ad badge is present, home/feed cues exist
     * (feed row view IDs or bottom-nav labels), and the screen is NOT a Reels viewer, DM inbox,
     * comment sheet, or profile view.
     */
    fun isPassiveInstagramFeedAdSurface(packageName: String?, nodes: List<ReelNodeText>): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (pkg != "com.instagram.android") return false
        if (nodes.isEmpty()) return false
        if (!isSponsoredOrAdReel(nodes)) return false

        var hasFeedViewId = false
        val matchedNavLabels = mutableSetOf<String>()
        for (node in nodes) {
            val vid = node.viewId.trim().lowercase(Locale.ROOT)
            if (vid.isNotEmpty()) {
                if (IG_REELS_VIEWER_EXCLUSION_HINTS.any { vid.contains(it) }) return false
                if (IG_NON_FEED_EXCLUSION_HINTS.any { vid.contains(it) }) return false
                // Exclude profile page headers while allowing feed post author headers (row_feed_profile_header).
                if (vid.contains("profile_header") && !vid.contains("row_feed") && !vid.contains("feed_")) return false
                if (IG_FEED_VIEW_ID_HINTS.any { vid.contains(it) }) hasFeedViewId = true
            }
            val t = node.text.replace('\u00A0', ' ').trim().lowercase(Locale.ROOT)
            val d = node.contentDescription.replace('\u00A0', ' ').trim().lowercase(Locale.ROOT)
            if (t in IG_NON_FEED_HEADERS || d in IG_NON_FEED_HEADERS) return false
            if (t in IG_BOTTOM_NAV_LABELS) matchedNavLabels.add(t)
            if (d in IG_BOTTOM_NAV_LABELS) matchedNavLabels.add(d)
        }
        return hasFeedViewId || matchedNavLabels.size >= 2
    }

    /**
     * Passive observer guard: returns true only when [packageName] is a short-video app and
     * view hierarchy cues confirm the user is inside a Reels / Shorts player rather than Home/DMs.
     */
    fun isPassiveReelsSurface(packageName: String?, nodes: List<ReelNodeText>): Boolean {
        if (!isShortVideoPackage(packageName)) return false
        if (nodes.isEmpty()) return false
        val pkg = packageName!!.trim().lowercase(Locale.ROOT)
        val hasReelViewId = nodes.any { n ->
            val vid = n.viewId.lowercase(Locale.ROOT)
            REEL_VIEW_ID_HINTS.any { vid.contains(it) }
        }
        if (hasReelViewId) return true

        // Fallback when resource IDs are obfuscated: look for explicit Reels/Shorts viewer Chrome cues.
        val hasLikesOrRemix = nodes.any { n ->
            val d = "${n.text} ${n.contentDescription}".trim().lowercase(Locale.ROOT)
            d == "remix" || d.contains("remix this short") || d == "reels" || d == "shorts"
        }
        return if (pkg.contains("youtube") || pkg.contains("instagram")) {
            hasLikesOrRemix && nodes.any { isReelAdNode(it) }
        } else {
            false
        }
    }
}
