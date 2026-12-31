package com.example.gemini.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AuraVoiceGreetingTest {

    @Test
    fun `resolveVoiceTimeGreeting returns expected greetings for every hour and never Good night`() {
        for (hour in 0..23) {
            val greeting = resolveVoiceTimeGreeting(hour)
            assertNotEquals("Good night", greeting)
            when (hour) {
                in 4..11 -> assertEquals("Good morning", greeting)
                in 12..16 -> assertEquals("Good afternoon", greeting)
                in 17..21 -> assertEquals("Good evening", greeting)
                else -> assertEquals("How are you", greeting)
            }
        }
    }

    @Test
    fun `resolveVoiceDisplayName preserves full name regardless of length`() {
        assertEquals("Arrr", resolveVoiceDisplayName("Arrr"))
        assertEquals("Rahul Sharma", resolveVoiceDisplayName("Rahul Sharma"))
        assertEquals(
            "Mohammad Abdul Rahman Siddiqui",
            resolveVoiceDisplayName("  Mohammad   Abdul Rahman\nSiddiqui  ")
        )
        assertEquals("Sir", resolveVoiceDisplayName(null))
        assertEquals("Sir", resolveVoiceDisplayName("   "))
    }

    @Test
    fun `resolveVoiceToolStatus formats Chrome and browser actions into compact labels`() {
        assertEquals("Searching web…", resolveVoiceToolStatus("builtin_chrome_search"))
        assertEquals("Opening Chrome…", resolveVoiceToolStatus("search_in_chrome"))
        assertEquals("Opening browser…", resolveVoiceToolStatus("open_in_app_browser"))
        assertEquals("Using browser…", resolveVoiceToolStatus("browser_click"))
        assertEquals("Browser task…", resolveVoiceToolStatus("delegate_browser_task_to_chat"))
        assertEquals("2/4 · Opening Chrome…", resolveVoiceToolStatus("search_in_chrome", stepIndex = 1, totalSteps = 4))
        assertEquals("Working…", resolveVoiceToolStatus("some_very_long_internal_snake_case_tool_name"))
    }

    @Test
    fun `computeVoiceActionBarWidths clamps pill strictly within middle slot`() {
        // vivo V2534 (357dp): 357 - 32 padding - 16 gaps - 136 side slots = 173dp
        val phone = computeVoiceActionBarWidths(middleAvailableWidthDp = 173f)
        assertEquals(68f, phone.sideSlotWidthDp, 0.01f)
        assertEquals(173f, phone.pillMaxWidthDp, 0.01f)
        assertEquals(112f, phone.pillMinWidthDp, 0.01f)
        assertEquals(121f, phone.pillMaxTextWidthDp, 0.01f)

        val tablet = computeVoiceActionBarWidths(middleAvailableWidthDp = 360f)
        assertEquals(220f, tablet.pillMaxWidthDp, 0.01f)
        assertEquals(112f, tablet.pillMinWidthDp, 0.01f)
        assertEquals(168f, tablet.pillMaxTextWidthDp, 0.01f)

        val narrow = computeVoiceActionBarWidths(middleAvailableWidthDp = 90f)
        assertEquals(90f, narrow.pillMaxWidthDp, 0.01f)
        assertEquals(90f, narrow.pillMinWidthDp, 0.01f)
        assertEquals(38f, narrow.pillMaxTextWidthDp, 0.01f)

        val zero = computeVoiceActionBarWidths(middleAvailableWidthDp = 0f)
        assertEquals(0f, zero.pillMaxWidthDp, 0.01f)
        assertEquals(0f, zero.pillMinWidthDp, 0.01f)
        assertEquals(24f, zero.pillMaxTextWidthDp, 0.01f)
    }
}
