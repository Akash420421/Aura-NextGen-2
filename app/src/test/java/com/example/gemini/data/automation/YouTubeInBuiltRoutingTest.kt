package com.example.gemini.data.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeInBuiltRoutingTest {

    @Test
    fun `wantsNativeYouTubeApp returns true only for explicit native or external app wording`() {
        assertTrue(YouTubeController.wantsNativeYouTubeApp("YouTube app kholo"))
        assertTrue(YouTubeController.wantsNativeYouTubeApp("open external youtube"))
        assertTrue(YouTubeController.wantsNativeYouTubeApp("native youtube me Kesariya chalao"))
        assertTrue(YouTubeController.wantsNativeYouTubeApp("physical youtube app me bajao"))
        assertTrue(YouTubeController.wantsNativeYouTubeApp("यूट्यूब ऐप में गाना चलाओ"))

        assertFalse(YouTubeController.wantsNativeYouTubeApp("Kesariya bajao"))
        assertFalse(YouTubeController.wantsNativeYouTubeApp("in built browser me gana bajao"))
        assertFalse(YouTubeController.wantsNativeYouTubeApp("YouTube par Arijit Singh chalao"))
        assertFalse(YouTubeController.wantsNativeYouTubeApp("open youtube"))
    }

    @Test
    fun `cleanQuery strips browser and routing noise without hurting real song titles`() {
        assertEquals("", YouTubeSearchHelper.cleanQuery("in built browser me gana bajao"))
        assertEquals("Kesariya", YouTubeSearchHelper.cleanQuery("in built browser me Kesariya bajao"))
        assertEquals("Apna Bana Le", YouTubeSearchHelper.cleanQuery("browser me Apna Bana Le chalao"))
        assertEquals("Let Me Love You", YouTubeSearchHelper.cleanQuery("Let Me Love You bajao"))
        assertEquals("Arijit Singh", YouTubeSearchHelper.cleanQuery("youtube par Arijit Singh song play karo"))
    }
}
