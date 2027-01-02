package com.example.gemini.data.payment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityToggleHelperTest {
    private val full = "com.aura.ai/com.example.gemini.data.automation.AutomationAccessibilityService"
    private val short = "com.aura.ai/.AutomationAccessibilityService"
    private val suffix = "/com.example.gemini.data.automation.AutomationAccessibilityService"
    private val other1 = "com.google.android.marvin.talkback/.TalkBackService"
    private val other2 = "com.example.other/.HelperService"

    @Test
    fun `remove strips full short and class-suffix Aura entries and dedupes while keeping others`() {
        val raw = "$other1:$full:$short:com.termux$suffix: :null:$other2"
        val removed = AccessibilityToggleHelper.removeAccessibilityService(raw, full, short, suffix)
        assertEquals("$other1:$other2", removed)
        assertTrue(AccessibilityToggleHelper.shouldAccessibilityBeEnabled(removed))
    }

    @Test
    fun `remove handles only Aura empty and null strings cleanly`() {
        assertEquals("", AccessibilityToggleHelper.removeAccessibilityService(full, full, short, suffix))
        assertEquals("", AccessibilityToggleHelper.removeAccessibilityService("null", full, short, suffix))
        assertEquals("", AccessibilityToggleHelper.removeAccessibilityService("  :  ", full, short, suffix))
        assertEquals("", AccessibilityToggleHelper.removeAccessibilityService(null, full, short, suffix))
        assertFalse(AccessibilityToggleHelper.shouldAccessibilityBeEnabled(""))
        assertFalse(AccessibilityToggleHelper.shouldAccessibilityBeEnabled("null"))
        assertFalse(AccessibilityToggleHelper.shouldAccessibilityBeEnabled(null))
    }

    @Test
    fun `add preserves other services and avoids duplicate Aura entries`() {
        assertEquals(full, AccessibilityToggleHelper.addAccessibilityService(null, full, short, suffix))
        assertEquals(full, AccessibilityToggleHelper.addAccessibilityService("null", full, short, suffix))
        assertEquals(
            "$other1:$full",
            AccessibilityToggleHelper.addAccessibilityService(other1, full, short, suffix)
        )
        assertEquals(
            "$other1:$other2:$full",
            AccessibilityToggleHelper.addAccessibilityService("$other1:$short:$full:$other2", full, short, suffix)
        )
    }

    @Test
    fun `hasAuraAccessibilityService matches full short and suffix`() {
        assertTrue(AccessibilityToggleHelper.hasAuraAccessibilityService("$other1:$full", full, short, suffix))
        assertTrue(AccessibilityToggleHelper.hasAuraAccessibilityService("$short:$other1", full, short, suffix))
        assertTrue(AccessibilityToggleHelper.hasAuraAccessibilityService("com.termux$suffix", full, short, suffix))
        assertFalse(AccessibilityToggleHelper.hasAuraAccessibilityService("$other1:$other2", full, short, suffix))
        assertFalse(AccessibilityToggleHelper.hasAuraAccessibilityService("null", full, short, suffix))
    }
}
