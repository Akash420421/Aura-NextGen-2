package com.example.gemini.data.voice

import com.example.gemini.data.live.PhoneStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JiwaHinglishFastPathTest {

    private fun actions(plan: List<PhoneStep>?): List<String> = plan!!.map { it.action }

    @Test
    fun `youtube kholo aur songs chalao becomes open wait search_and_play inspect`() {
        val plan = JiwaHinglishFastPath.parse("YouTube kholo aur Arijit Singh ke songs chalao")
        assertEquals(listOf("open_app", "wait", "search_and_play", "inspect"), actions(plan))
        assertEquals("youtube", plan!![0].appName)
        assertTrue(plan[2].query.contains("arijit"))
    }

    @Test
    fun `app kholo aur likho preserves typed casing`() {
        val plan = JiwaHinglishFastPath.parse("notepad kholo aur likho: Kal meeting 10 baje hai")
        assertEquals(listOf("open_app", "wait", "type", "inspect"), actions(plan))
        assertEquals("Kal meeting 10 baje hai", plan!![2].text)
        assertTrue(!plan[2].submit)
    }

    @Test
    fun `generic app search becomes open then submitting type`() {
        val plan = JiwaHinglishFastPath.parse("Chrome kholo aur weather search karo")
        assertEquals(listOf("open_app", "wait", "type", "inspect"), actions(plan))
        assertEquals("weather", plan!![2].text)
        assertTrue(plan[2].submit)
    }

    @Test
    fun `open only`() {
        val plan = JiwaHinglishFastPath.parse("youtube kholo")
        assertEquals(listOf("open_app", "wait", "inspect"), actions(plan))
        assertEquals("youtube", plan!![0].appName)
    }

    @Test
    fun `back and home keys`() {
        val back = JiwaHinglishFastPath.parse("back jao")
        assertEquals("press_key", back!!.single().action)
        assertEquals("back", back[0].key)

        val home = JiwaHinglishFastPath.parse("home screen kholo")
        assertEquals("home", home!!.single().key)
    }

    @Test
    fun `negation defers to Gemini`() {
        assertNull(JiwaHinglishFastPath.parse("youtube mat kholo"))
        assertNull(JiwaHinglishFastPath.parse("back mat jao"))
    }

    @Test
    fun `questions and conversation defer to Gemini`() {
        assertNull(JiwaHinglishFastPath.parse("youtube kaise khole"))
        assertNull(JiwaHinglishFastPath.parse("tum kaise ho"))
        assertNull(JiwaHinglishFastPath.parse("kal meeting mein kya hoga batao"))
    }

    @Test
    fun `wake prefix is stripped`() {
        val plan = JiwaHinglishFastPath.parse("Hey Aura, youtube kholo")
        assertEquals("youtube", plan!![0].appName)
    }
}
