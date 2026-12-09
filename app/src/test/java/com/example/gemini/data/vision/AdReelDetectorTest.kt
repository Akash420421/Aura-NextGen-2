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
}
