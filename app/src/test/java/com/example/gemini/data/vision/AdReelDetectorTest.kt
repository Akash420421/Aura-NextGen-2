package com.example.gemini.data.vision

import com.example.gemini.data.vision.AdReelDetector.ReelNodeText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdReelDetectorTest {

    @Test
    fun `detects Sponsored label even with trailing space or empty contentDescription`() {
        val node = ReelNodeText(text = "Sponsored ", contentDescription = "", viewId = "")
        assertTrue(AdReelDetector.isReelAdNode(node))
        assertTrue(AdReelDetector.isSponsoredOrAdReel(listOf(node)))
    }

    @Test
    fun `detects standalone Ad badge and YouTube Shorts ad markers without false positives`() {
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(text = "Ad", contentDescription = "")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(text = "", contentDescription = "Promoted")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(text = "Sponsored · Learn more")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(text = "Ad 1 of 2 · 0:04")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(viewId = "com.instagram.android:id/sponsored_label", text = "")))

        // Normal captions / words containing "ad" must NOT match!
        assertFalse(AdReelDetector.isReelAdNode(ReelNodeText(text = "Ready to learn Kotlin today!")))
        assertFalse(AdReelDetector.isReelAdNode(ReelNodeText(text = "Add sugar to taste", contentDescription = "Cooking reel")))
    }

    @Test
    fun `passive surface guard triggers only on Reels or Shorts surfaces and never on DMs or Home`() {
        val dmNodes = listOf(
            ReelNodeText(text = "Messages", viewId = "com.instagram.android:id/inbox_header"),
            ReelNodeText(text = "Ad", viewId = "com.instagram.android:id/message_text")
        )
        assertFalse(AdReelDetector.isPassiveReelsSurface("com.instagram.android", dmNodes))

        val reelsNodes = listOf(
            ReelNodeText(text = "Sponsored ", viewId = "com.instagram.android:id/clips_video_container"),
            ReelNodeText(text = "Follow", viewId = "com.instagram.android:id/clips_author_follow_button")
        )
        assertTrue(AdReelDetector.isPassiveReelsSurface("com.instagram.android", reelsNodes))

        val shortsNodes = listOf(
            ReelNodeText(text = "Sponsored", viewId = "com.google.android.youtube:id/reel_player_page_container")
        )
        assertTrue(AdReelDetector.isPassiveReelsSurface("com.google.android.youtube", shortsNodes))
    }

    @Test
    fun `detects Hindi localized ad badges and expanded Instagram view ids without caption false positives`() {
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(text = "प्रायोजित")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(text = "विज्ञापन")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(text = "प्रायोजित · और जानें")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(contentDescription = "प्रायोजित • सीखें")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(viewId = "com.instagram.android:id/clips_sponsored_label")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(viewId = "com.instagram.android:id/reels_ad_label")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(viewId = "com.instagram.android:id/sponsored_badge")))
        assertTrue(AdReelDetector.isReelAdNode(ReelNodeText(viewId = "com.instagram.android:id/ad_label")))

        // Substring occurrences inside normal Hindi/English captions must NOT match.
        assertFalse(AdReelDetector.isReelAdNode(ReelNodeText(text = "यह वीडियो प्रायोजित नहीं है")))
        assertFalse(AdReelDetector.isReelAdNode(ReelNodeText(text = "इस विज्ञापन के बारे में मेरी राय")))
        assertFalse(AdReelDetector.isReelAdNode(ReelNodeText(text = "Paid collaboration ideas for creators")))
    }

    @Test
    fun `instagram feed ad guard matches sponsored home feed posts and excludes reels dms comments and non-ig apps`() {
        val feedWithViewIds = listOf(
            ReelNodeText(viewId = "com.instagram.android:id/row_feed_profile_header", text = "Brand"),
            ReelNodeText(text = "Sponsored", viewId = "com.instagram.android:id/secondary_label"),
            ReelNodeText(text = "Home", contentDescription = "Home"),
            ReelNodeText(text = "Reels", contentDescription = "Reels"),
            ReelNodeText(text = "Profile", contentDescription = "Profile")
        )
        assertTrue(AdReelDetector.isPassiveInstagramFeedAdSurface("com.instagram.android", feedWithViewIds))

        // Bottom-nav cues alone + localized badge should still pass when not in Reels/DMs.
        val feedWithNavOnly = listOf(
            ReelNodeText(text = "प्रायोजित"),
            ReelNodeText(contentDescription = "Home"),
            ReelNodeText(contentDescription = "Search"),
            ReelNodeText(contentDescription = "Profile")
        )
        assertTrue(AdReelDetector.isPassiveInstagramFeedAdSurface("com.instagram.android", feedWithNavOnly))

        // Feed without any sponsored badge must NOT trigger.
        val cleanFeed = listOf(
            ReelNodeText(viewId = "com.instagram.android:id/row_feed_photo_imageview"),
            ReelNodeText(contentDescription = "Home"),
            ReelNodeText(contentDescription = "Profile")
        )
        assertFalse(AdReelDetector.isPassiveInstagramFeedAdSurface("com.instagram.android", cleanFeed))

        // Reels viewer must be excluded from feed guard.
        val reelsViewer = listOf(
            ReelNodeText(viewId = "com.instagram.android:id/clips_video_container"),
            ReelNodeText(text = "Sponsored"),
            ReelNodeText(contentDescription = "Home"),
            ReelNodeText(contentDescription = "Profile")
        )
        assertFalse(AdReelDetector.isPassiveInstagramFeedAdSurface("com.instagram.android", reelsViewer))

        // DM inbox and comment sheets must be excluded.
        val dmInbox = listOf(
            ReelNodeText(viewId = "com.instagram.android:id/inbox_header", text = "Messages"),
            ReelNodeText(text = "Sponsored"),
            ReelNodeText(contentDescription = "Home"),
            ReelNodeText(contentDescription = "Profile")
        )
        assertFalse(AdReelDetector.isPassiveInstagramFeedAdSurface("com.instagram.android", dmInbox))

        val commentSheet = listOf(
            ReelNodeText(viewId = "com.instagram.android:id/comment_composer_text_view"),
            ReelNodeText(text = "Sponsored"),
            ReelNodeText(viewId = "com.instagram.android:id/row_feed_profile_header")
        )
        assertFalse(AdReelDetector.isPassiveInstagramFeedAdSurface("com.instagram.android", commentSheet))

        val profilePage = listOf(
            ReelNodeText(viewId = "com.instagram.android:id/profile_header_container"),
            ReelNodeText(text = "Sponsored"),
            ReelNodeText(contentDescription = "Home"),
            ReelNodeText(contentDescription = "Profile")
        )
        assertFalse(AdReelDetector.isPassiveInstagramFeedAdSurface("com.instagram.android", profilePage))

        // Non-Instagram packages must never match.
        assertFalse(AdReelDetector.isPassiveInstagramFeedAdSurface("com.google.android.youtube", feedWithViewIds))
    }
}
