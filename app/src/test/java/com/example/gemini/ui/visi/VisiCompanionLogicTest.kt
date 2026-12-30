package com.example.gemini.ui.visi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class VisiCompanionLogicTest {

    @Test
    fun catalog_matchesVisiBundleCountsAndAllPairsValid() {
        assertEquals(7, VisiCompanionLogic.FIGURES.size)
        assertEquals(8, VisiCompanionLogic.HEADS.size)
        assertEquals(7, VisiCompanionLogic.BODIES.size)
        assertEquals(56, VisiCompanionLogic.allPairCount())
        VisiCompanionLogic.FIGURES.forEach { fig ->
            assertEquals(fig.head, VisiCompanionLogic.normalizeHead(fig.head))
            assertEquals(fig.body, VisiCompanionLogic.normalizeBody(fig.body))
            assertNotNull(VisiCompanionLogic.figureFor(fig.head, fig.body))
        }
        assertEquals("loaf", VisiCompanionLogic.normalizeHead("LOAF"))
        assertEquals(VisiCompanionLogic.DEFAULT_HEAD, VisiCompanionLogic.normalizeHead("unknown"))
        assertEquals(VisiCompanionLogic.DEFAULT_BODY, VisiCompanionLogic.normalizeBody(null))
        assertEquals("Visitor", VisiCompanionLogic.resolveDisplayLabel("capsule", "slight"))
        assertEquals("Loaf · Shrug", VisiCompanionLogic.resolveDisplayLabel("loaf", "shrug"))
    }

    @Test
    fun decideSurface_showsOnlyOnChatOrBackgroundedAndNeverOverVoice() {
        // On Chat screen when app visible
        assertEquals(
            VisiCompanionLogic.SurfaceTarget.IN_APP_CHAT,
            VisiCompanionLogic.decideSurface(
                enabled = true, appVisible = true, onChatScreen = true,
                voiceTabActive = false, voiceLiveActive = false, voiceCallActive = false,
                drawerOpen = false, settingsOpen = false, canDrawOverlays = true
            )
        )
        // Hidden on Voice tab, IDE/Browser, drawer, settings, live voice, or call
        assertEquals(
            VisiCompanionLogic.SurfaceTarget.NONE,
            VisiCompanionLogic.decideSurface(
                enabled = true, appVisible = true, onChatScreen = true,
                voiceTabActive = true, voiceLiveActive = false, voiceCallActive = false,
                drawerOpen = false, settingsOpen = false, canDrawOverlays = true
            )
        )
        assertEquals(
            VisiCompanionLogic.SurfaceTarget.NONE,
            VisiCompanionLogic.decideSurface(
                enabled = true, appVisible = true, onChatScreen = false,
                voiceTabActive = false, voiceLiveActive = false, voiceCallActive = false,
                drawerOpen = false, settingsOpen = false, canDrawOverlays = true
            )
        )
        assertEquals(
            VisiCompanionLogic.SurfaceTarget.NONE,
            VisiCompanionLogic.decideSurface(
                enabled = true, appVisible = true, onChatScreen = true,
                voiceTabActive = false, voiceLiveActive = false, voiceCallActive = false,
                drawerOpen = true, settingsOpen = false, canDrawOverlays = true
            )
        )
        assertEquals(
            VisiCompanionLogic.SurfaceTarget.NONE,
            VisiCompanionLogic.decideSurface(
                enabled = true, appVisible = true, onChatScreen = true,
                voiceTabActive = false, voiceLiveActive = false, voiceCallActive = false,
                drawerOpen = false, settingsOpen = true, canDrawOverlays = true
            )
        )
        assertEquals(
            VisiCompanionLogic.SurfaceTarget.NONE,
            VisiCompanionLogic.decideSurface(
                enabled = true, appVisible = false, onChatScreen = false,
                voiceTabActive = false, voiceLiveActive = true, voiceCallActive = false,
                drawerOpen = false, settingsOpen = false, canDrawOverlays = true
            )
        )
        assertEquals(
            VisiCompanionLogic.SurfaceTarget.NONE,
            VisiCompanionLogic.decideSurface(
                enabled = true, appVisible = false, onChatScreen = false,
                voiceTabActive = false, voiceLiveActive = false, voiceCallActive = true,
                drawerOpen = false, settingsOpen = false, canDrawOverlays = true
            )
        )
        // Backgrounded with overlay permission -> BACKGROUND_OVERLAY; without -> NONE
        assertEquals(
            VisiCompanionLogic.SurfaceTarget.BACKGROUND_OVERLAY,
            VisiCompanionLogic.decideSurface(
                enabled = true, appVisible = false, onChatScreen = false,
                voiceTabActive = false, voiceLiveActive = false, voiceCallActive = false,
                drawerOpen = false, settingsOpen = false, canDrawOverlays = true
            )
        )
        assertEquals(
            VisiCompanionLogic.SurfaceTarget.NONE,
            VisiCompanionLogic.decideSurface(
                enabled = true, appVisible = false, onChatScreen = false,
                voiceTabActive = false, voiceLiveActive = false, voiceCallActive = false,
                drawerOpen = false, settingsOpen = false, canDrawOverlays = false
            )
        )
        // Disabled overrides everything
        assertEquals(
            VisiCompanionLogic.SurfaceTarget.NONE,
            VisiCompanionLogic.decideSurface(
                enabled = false, appVisible = true, onChatScreen = true,
                voiceTabActive = false, voiceLiveActive = false, voiceCallActive = false,
                drawerOpen = false, settingsOpen = false, canDrawOverlays = true
            )
        )
    }

    @Test
    fun classifyFeeling_handlesEnglishAndHinglishChatMoods() {
        assertEquals("delighted", VisiCompanionLogic.classifyFeeling("Zabardast, ban gaya!", false, false).name)
        assertEquals("deflated", VisiCompanionLogic.classifyFeeling("Build failed with error", false, false).name)
        assertEquals("curious", VisiCompanionLogic.classifyFeeling("Ye kaise kaam karta hai?", false, false).name)
        assertEquals("curious", VisiCompanionLogic.classifyFeeling("Checking files", true, true).name)
        assertEquals("calm", VisiCompanionLogic.classifyFeeling("Sure, ready hai.", false, false).name)
        assertEquals("warm", VisiCompanionLogic.classifyFeeling(null, false, false).name)
    }

    @Test
    fun roamPlanner_staysWithinBoundsAndMovesSmoothly() {
        val bounds = VisiCompanionLogic.RoamBounds(minX = 10f, maxX = 800f, minY = 50f, maxY = 1400f)
        val planner = VisiCompanionLogic.VisiRoamPlanner(Random(42))
        var firstX = -1f
        var firstY = -1f
        var moved = false
        repeat(400) {
            val f = planner.step(0.016f, bounds, roamEnabled = true)
            if (firstX < 0f) {
                firstX = f.x
                firstY = f.y
            }
            if (kotlin.math.abs(f.x - firstX) > 20f || kotlin.math.abs(f.y - firstY) > 20f) moved = true
            assertTrue("x out of bounds: ${f.x}", f.x in bounds.minX..bounds.maxX)
            assertTrue("y out of bounds: ${f.y}", f.y in bounds.minY..bounds.maxY)
            assertTrue("gazeX out of range: ${f.gazeX}", f.gazeX in -1f..1f)
            assertTrue("gazeY out of range: ${f.gazeY}", f.gazeY in -1f..1f)
        }
        assertTrue("Expected roaming planner to move after dwell pause", moved)

        // When dragged outside bounds, clamps safely
        planner.onUserDragged(-200f, 5000f, bounds)
        val clamped = planner.step(0.016f, bounds, roamEnabled = false)
        assertEquals(bounds.minX, clamped.x, 0.01f)
        assertTrue(clamped.y in bounds.minY..bounds.maxY)
    }
}
