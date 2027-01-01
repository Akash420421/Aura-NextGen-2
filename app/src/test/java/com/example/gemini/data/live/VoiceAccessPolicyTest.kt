package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAccessPolicyTest {

    @Test
    fun `sleep phrases are detected in Hindi Hinglish and English`() {
        assertTrue(VoiceAccessPolicy.isSleepCommand("chup ho jao"))
        assertTrue(VoiceAccessPolicy.isSleepCommand("Chup ho ja!"))
        assertTrue(VoiceAccessPolicy.isSleepCommand("abhi mat bolo"))
        assertTrue(VoiceAccessPolicy.isSleepCommand("चुप हो जाओ"))
        assertTrue(VoiceAccessPolicy.isSleepCommand("go to sleep"))
        assertTrue(VoiceAccessPolicy.isSleepCommand("chup ho jao please"))

        assertFalse(VoiceAccessPolicy.isSleepCommand("aaj mausam kaisa hai"))
        assertFalse(VoiceAccessPolicy.isSleepCommand("chup kar"))
        assertFalse(VoiceAccessPolicy.isSleepCommand(""))
    }

    @Test
    fun `resume and focus clear commands are detected`() {
        assertTrue(VoiceAccessPolicy.isResumeCommand("aage bolo"))
        assertTrue(VoiceAccessPolicy.isResumeCommand("aage bolo na"))
        assertTrue(VoiceAccessPolicy.isResumeCommand("Please aage bolo"))
        assertTrue(VoiceAccessPolicy.isResumeCommand("continue karo"))
        assertFalse(VoiceAccessPolicy.isResumeCommand("aage bolo kya"))
        assertFalse(VoiceAccessPolicy.isResumeCommand("chup ho jao"))

        assertTrue(VoiceAccessPolicy.isFocusClearCommand("focus clear"))
        assertTrue(VoiceAccessPolicy.isFocusClearCommand("focus clear karo"))
        assertTrue(VoiceAccessPolicy.isFocusClearCommand("focus band karo"))
        assertFalse(VoiceAccessPolicy.isFocusClearCommand("focus rakho"))
    }

    @Test
    fun `wake phrases include configured phrase and built in defaults`() {
        val phrases = VoiceAccessPolicy.buildWakePhrases("Jago Jarvis, Sun Lo Yaar")
        assertTrue(phrases.contains("jago jarvis"))
        assertTrue(phrases.contains("sun lo yaar"))
        assertTrue(phrases.contains("hey jarvis"))
        assertEquals(phrases.size, phrases.distinct().size)

        val defaults = VoiceAccessPolicy.buildWakePhrases("")
        assertTrue(defaults.contains("jago jarvis"))
        assertTrue(defaults.contains("jago aura"))
    }

    @Test
    fun `detectWakeWord returns trailing question from same breath`() {
        val match = VoiceAccessPolicy.detectWakeWord("Jago Jarvis, aaj mausam kaisa hai?", "Jago Jarvis")
        assertNotNull(match)
        assertEquals("jago jarvis", match!!.matchedPhrase)
        assertEquals("aaj mausam kaisa hai", match.trailingText)

        val onlyWake = VoiceAccessPolicy.detectWakeWord("Jago Jarvis", "Jago Jarvis")
        assertNotNull(onlyWake)
        assertEquals("", onlyWake!!.trailingText)

        val custom = VoiceAccessPolicy.detectWakeWord("Sun lo yaar kya haal hai", "sun lo yaar")
        assertNotNull(custom)
        assertEquals("sun lo yaar", custom!!.matchedPhrase)
        assertEquals("kya haal hai", custom.trailingText)

        assertNull(VoiceAccessPolicy.detectWakeWord("hello world", "Jago Jarvis"))
        assertNull(VoiceAccessPolicy.detectWakeWord("", "Jago Jarvis"))
    }

    @Test
    fun `focus gate allows only target or rule relevant turns and keeps control phrases`() {
        val focus = VoiceFocus(
            target = "Rahul",
            rule = "sirf cricket ke baare me jawab do",
            createdAtMs = 1L
        )

        assertTrue(VoiceAccessPolicy.isAddressedToFocus("Rahul batao match kab hai", focus))
        assertTrue(VoiceAccessPolicy.isAddressedToFocus("cricket ka score kya hai", focus))
        assertFalse(VoiceAccessPolicy.isAddressedToFocus("TV band karo", focus))
        // Sleep/resume commands must always pass even with active focus.
        assertTrue(VoiceAccessPolicy.isAddressedToFocus("aage bolo", focus))
        assertTrue(VoiceAccessPolicy.isAddressedToFocus("chup ho jao", focus))

        // Inactive focus allows everything.
        val inactive = VoiceFocus("", "", 0L)
        assertTrue(VoiceAccessPolicy.isAddressedToFocus("anything", inactive))
    }

    @Test
    fun `shouldIgnoreForFocus suppresses unrelated turns but never sleep or resume`() {
        val focus = VoiceFocus(target = "Rahul", rule = "cricket")

        assertFalse(VoiceAccessPolicy.shouldIgnoreForFocus("Rahul batao", focus))
        assertTrue(VoiceAccessPolicy.shouldIgnoreForFocus("background me TV chal raha hai", focus))
        assertFalse(VoiceAccessPolicy.shouldIgnoreForFocus("chup ho jao", focus))
        assertFalse(VoiceAccessPolicy.shouldIgnoreForFocus("aage bolo", focus))
        assertFalse(VoiceAccessPolicy.shouldIgnoreForFocus("koi bhi baat", null))
    }

    @Test
    fun `focus directive and VAD fallback hint are user clear`() {
        assertEquals("", VoiceAccessPolicy.buildFocusDirective(null))
        assertEquals("", VoiceAccessPolicy.buildFocusDirective(VoiceFocus("", "")))

        val directive = VoiceAccessPolicy.buildFocusDirective(
            VoiceFocus("Rahul", "only cricket", 10L)
        )
        assertTrue(directive.contains("[FOCUS_MODE_ACTIVE]"))
        assertTrue(directive.contains("Rahul"))
        assertTrue(directive.contains("only cricket"))

        assertTrue(VoiceAccessPolicy.VAD_ONLY_FALLBACK_HINT.contains("enroll"))
        assertTrue(VoiceAccessPolicy.VAD_ONLY_FALLBACK_HINT.isNotBlank())
    }
}
