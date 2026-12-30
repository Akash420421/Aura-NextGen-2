package com.example.gemini.ui.voice

import com.example.gemini.data.live.LockedScreenActionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualExplainerAndPocketTest {

    @Test
    fun visualExplainerParser_buildsAllModesAndClampsCoordinates() {
        val deck = VisualExplainerModels.parseDeckFromMaps(
            id = 1L,
            title = "How DNS Works",
            subtitle = "Quick tour",
            modeRaw = "screen_tour",
            rawSteps = listOf(
                mapOf(
                    "badge" to "1",
                    "title" to "Lookup",
                    "detail" to "Checks local cache first",
                    "highlight" to "Fast path ~1ms",
                    "box_norm" to listOf(-10, 200, 1200, 800),
                    "arrow_from" to listOf(100, 900)
                ),
                mapOf(
                    "title" to "Resolve",
                    "detail" to "Queries resolver",
                    "left" to "UDP 53",
                    "right" to "DoH 443",
                    "answer" to "443"
                )
            )
        )
        assertNotNull(deck)
        assertEquals(VisualExplainerModels.Mode.SCREEN_TOUR, deck!!.mode)
        assertEquals(2, deck.steps.size)
        assertEquals("1 / 2", deck.counterLabel())
        assertEquals(listOf(0, 200, 1000, 800), deck.steps[0].boxNorm)
        assertEquals(100 to 900, deck.steps[0].arrowFromNorm)

        assertNull(VisualExplainerModels.parseDeckFromMaps(2L, "Empty", "", "concept", emptyList()))
        assertEquals(VisualExplainerModels.Mode.COMPARE_TABLE, VisualExplainerModels.Mode.fromRaw("compare"))
        assertEquals(VisualExplainerModels.Mode.QUIZ_CHECK, VisualExplainerModels.Mode.fromRaw("quiz"))
        assertEquals(VisualExplainerModels.Mode.STEP_FLOW, VisualExplainerModels.Mode.fromRaw("step_flow"))
    }

    @Test
    fun touchProtectionPolicy_parsesCommandsSuggestionsAndUnlockThreshold() {
        assertTrue(TouchProtectionPolicy.isEnableCommand("touch protection on karo"))
        assertTrue(TouchProtectionPolicy.isEnableCommand("pocket mode lagao"))
        assertTrue(TouchProtectionPolicy.isEnableCommand("टच प्रोटेक्शन चालू करो"))
        assertFalse(TouchProtectionPolicy.isEnableCommand("touch protection off karo"))
        assertTrue(TouchProtectionPolicy.isDisableCommand("disable touch protection"))
        assertTrue(TouchProtectionPolicy.isDisableCommand("pocket mode off"))
        assertTrue(TouchProtectionPolicy.shouldSuggestForPocketContext("phone jeb mein rakh raha hoon"))
        assertTrue(TouchProtectionPolicy.shouldSuggestForPocketContext("bike chala raha hoon"))
        assertFalse(TouchProtectionPolicy.shouldSuggestForPocketContext("touch protection lagao"))
        assertFalse(TouchProtectionPolicy.shouldUnlockFromSlide(0.50f))
        assertTrue(TouchProtectionPolicy.shouldUnlockFromSlide(0.90f))
    }

    @Test
    fun lockedScreenActionPolicy_allowsBackgroundAndGuardsScreenTaps() {
        assertEquals(LockedScreenActionPolicy.Access.LOCK_SAFE, LockedScreenActionPolicy.classify("media_playback_control"))
        assertEquals(LockedScreenActionPolicy.Access.LOCK_SAFE, LockedScreenActionPolicy.classify("touch_protection"))
        assertEquals(LockedScreenActionPolicy.Access.LOCK_SAFE, LockedScreenActionPolicy.classify("visual_explain"))
        assertEquals(LockedScreenActionPolicy.Access.LOCK_SAFE, LockedScreenActionPolicy.classify("voice_timer"))
        assertEquals(LockedScreenActionPolicy.Access.REQUIRES_UNLOCK, LockedScreenActionPolicy.classify("tap_at"))
        assertEquals(LockedScreenActionPolicy.Access.REQUIRES_UNLOCK, LockedScreenActionPolicy.classify("click_ui_element"))
        assertTrue(LockedScreenActionPolicy.lockedRefusalMessage("tap_at").contains("unlock", ignoreCase = true))
    }
}
