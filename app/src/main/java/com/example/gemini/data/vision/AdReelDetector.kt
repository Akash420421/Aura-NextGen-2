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
        "advertisement"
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
        "paid partnership with "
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
        "clips_sponsored"
    )

    private val REEL_VIEW_ID_HINTS = listOf(
        "clips_",
        "reel_",
        "reels_",
        "shorts_",
        "short_video"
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
            return fields.isNotEmpty() || vid.contains("sponsored_label") || vid.contains("ad_badge")
        }
        return false
    }

    fun isSponsoredOrAdReel(nodes: List<ReelNodeText>): Boolean = nodes.any(::isReelAdNode)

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
