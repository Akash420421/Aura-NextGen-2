package com.example.gemini.data.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrTextMatcherTest {

    private fun box(text: String, l: Int = 0, t: Int = 0, r: Int = 100, b: Int = 40) =
        OcrBox(text, l, t, r, b)

    @Test
    fun `exact match wins case-insensitively`() {
        val boxes = listOf(box("Settings"), box("search settings now"))
        val hit = OcrTextMatcher.bestMatch(boxes, "settings")
        assertEquals("Settings", hit?.text)
    }

    @Test
    fun `contains match beats word soup`() {
        val boxes = listOf(box("open the main menu"), box("Menu"))
        val hit = OcrTextMatcher.bestMatch(boxes, "menu")
        assertEquals("Menu", hit?.text)
    }

    @Test
    fun `all words present matches across word order`() {
        val boxes = listOf(box("songs Arijit latest"))
        val hit = OcrTextMatcher.bestMatch(boxes, "Arijit songs")
        assertTrue(hit != null)
    }

    @Test
    fun `no match returns null`() {
        val boxes = listOf(box("Volume"), box("Brightness 80%"))
        assertNull(OcrTextMatcher.bestMatch(boxes, "Subscribe"))
    }

    @Test
    fun `blank query and blank boxes never match`() {
        assertNull(OcrTextMatcher.bestMatch(listOf(box("Hi")), ""))
        assertNull(OcrTextMatcher.bestMatch(listOf(box("  ")), "hi"))
        assertNull(OcrTextMatcher.bestMatch(emptyList(), "hi"))
    }

    @Test
    fun `center is box midpoint`() {
        val b = box("Play", l = 100, t = 50, r = 300, b = 150)
        assertEquals(200f, b.centerX)
        assertEquals(100f, b.centerY)
    }
}
