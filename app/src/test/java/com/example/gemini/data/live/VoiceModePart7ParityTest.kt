package com.example.gemini.data.live

import android.app.Notification
import androidx.core.app.NotificationCompat
import com.example.gemini.data.automation.AppLauncher
import com.example.gemini.data.prompt.AuraVoicePromptProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceModePart7ParityTest {

    @Test
    fun `AuraLiveVoiceService notification uses CATEGORY_SERVICE without CATEGORY_CALL or End Voice Call`() {
        val spec = AuraLiveVoiceService.buildNotificationSpec("Listening...")
        assertEquals(NotificationCompat.CATEGORY_SERVICE, spec.category)
        assertNotEquals(NotificationCompat.CATEGORY_CALL, spec.category)
        assertEquals("aura_voice_mode", spec.channelId)
        assertEquals("Voice Mode", spec.channelName)
        assertEquals("Stop", spec.actionLabel)
        assertFalse(spec.actionLabel.contains("Call", ignoreCase = true))
        assertNotEquals(Notification.VISIBILITY_PUBLIC, spec.lockscreenVisibility)
        assertTrue(spec.ongoing)
    }

    @Test
    fun `Voice start gate enforces mic notification and connected accessibility before starting`() {
        assertEquals(
            AuraLiveVoiceManager.VoiceStartBlocker.MISSING_MIC,
            AuraLiveVoiceManager.evaluateStartGate(
                hasMic = false,
                hasNotification = false,
                notificationRequired = true,
                hasAccessibilityConnected = false
            )
        )
        assertEquals(
            AuraLiveVoiceManager.VoiceStartBlocker.MISSING_NOTIFICATION,
            AuraLiveVoiceManager.evaluateStartGate(
                hasMic = true,
                hasNotification = false,
                notificationRequired = true,
                hasAccessibilityConnected = false
            )
        )
        assertEquals(
            AuraLiveVoiceManager.VoiceStartBlocker.MISSING_ACCESSIBILITY,
            AuraLiveVoiceManager.evaluateStartGate(
                hasMic = true,
                hasNotification = true,
                notificationRequired = true,
                hasAccessibilityConnected = false
            )
        )
        assertNull(
            AuraLiveVoiceManager.evaluateStartGate(
                hasMic = true,
                hasNotification = true,
                notificationRequired = true,
                hasAccessibilityConnected = true
            )
        )
    }

    @Test
    fun `DeterministicVoiceCommand classifies mute stop and hangup commands cleanly`() {
        assertEquals(VoiceCommandAction.MUTE_MIC, DeterministicVoiceCommand.classify("mute हो जा"))
        assertEquals(VoiceCommandAction.MUTE_MIC, DeterministicVoiceCommand.classify("Hey Aura, mute mic"))
        assertEquals(VoiceCommandAction.MUTE_MIC, DeterministicVoiceCommand.classify("mute"))

        assertEquals(VoiceCommandAction.END_VOICE_SESSION, DeterministicVoiceCommand.classify("कट करके"))
        assertEquals(VoiceCommandAction.END_VOICE_SESSION, DeterministicVoiceCommand.classify("cut kar de"))
        assertEquals(VoiceCommandAction.END_VOICE_SESSION, DeterministicVoiceCommand.classify("end call"))
        assertEquals(VoiceCommandAction.END_VOICE_SESSION, DeterministicVoiceCommand.classify("voice mode band karo"))

        assertEquals(VoiceCommandAction.STOP_PLAYBACK, DeterministicVoiceCommand.classify("stop"))
        assertEquals(VoiceCommandAction.STOP_PLAYBACK, DeterministicVoiceCommand.classify("ruko"))
        assertEquals(VoiceCommandAction.STOP_PLAYBACK, DeterministicVoiceCommand.classify("बोलना बंद करो"))

        assertNull(DeterministicVoiceCommand.classify("mute mat karo"))
        assertNull(DeterministicVoiceCommand.classify("media volume mute karo"))
        assertNull(DeterministicVoiceCommand.classify("जो अभी reel चल रही है उस पर कमेंट करो"))
    }

    @Test
    fun `HindiAsrNormalizer preserves Devanagari syllables inside words while keeping standalone commands`() {
        assertEquals("नाम", HindiAsrNormalizer.normalize("नाम"))
        assertEquals("इतना", HindiAsrNormalizer.normalize("इतना"))
        assertEquals("करना", HindiAsrNormalizer.normalize("करना"))
        assertEquals("बनाओ", HindiAsrNormalizer.normalize("बनाओ"))
        assertEquals("इस reel को सेव भी कर लो", HindiAsrNormalizer.normalize("इस reel को सेव भी कर लो"))
        assertEquals("जब वॉइस मोड है", HindiAsrNormalizer.normalize("जब वॉइस मोड है"))

        val reelComment = HindiAsrNormalizer.normalize("जो अभी reel चल रही है कमेंट करो")
        assertTrue("Expected अभी/चल/रही/कमेंट preserved, got: $reelComment",
            reelComment.contains("जो अभी reel चल रही है कमेंट")
        )

        assertEquals("nahi", HindiAsrNormalizer.normalize("ना"))
        assertEquals("volume kam karo", HindiAsrNormalizer.normalize("वॉल्यूम कम करो"))
    }

    @Test
    fun `AppLauncher prefers exact match over partial match and returns ambiguous list instead of wrong app`() {
        val storeExact = AppLauncher.InstalledApp("Store", "com.example.store")
        val playStore = AppLauncher.InstalledApp("Google Play Store", "com.android.vending")
        val vivoStore = AppLauncher.InstalledApp("V-Appstore", "com.vivo.appstore")

        // When exact "Store" exists, it wins uniquely instead of opening Play Store
        val exactHits = AppLauncher.resolveMatchingApps(listOf(playStore, storeExact, vivoStore), "Store")
        assertEquals(listOf(storeExact), exactHits)
        val exactDecision = AppLauncher.planOpenAppDecision(exactHits, "Store")
        assertEquals(AppLauncher.LaunchDecision.Launch(storeExact, 1), exactDecision)

        // When no exact "Store" exists and multiple stores match, return Ambiguous instead of picking arbitrarily
        val multiHits = AppLauncher.resolveMatchingApps(listOf(playStore, vivoStore), "Store")
        assertEquals(2, multiHits.size)
        val ambiguousDecision = AppLauncher.planOpenAppDecision(multiHits, "Store")
        assertTrue(ambiguousDecision is AppLauncher.LaunchDecision.Ambiguous)
        assertEquals(2, (ambiguousDecision as AppLauncher.LaunchDecision.Ambiguous).candidates.size)
    }

    @Test
    fun `inspectScreen reports error when unavailable and detects generic Settings dashboard mismatch`() {
        val unavailable = AuraLiveVoiceManager.evaluateInspectScreenOutcome(
            pkg = "unknown",
            inspection = "Screen context unavailable: Accessibility service is not enabled/unavailable.",
            isShortFeed = false,
            screenSharingActive = false,
            a11yConnected = false
        )
        assertEquals("error", unavailable.status)
        assertFalse(unavailable.verified)
        assertTrue(unavailable.reason.orEmpty().contains("Accessibility service is not enabled"))

        val available = AuraLiveVoiceManager.evaluateInspectScreenOutcome(
            pkg = "com.instagram.android",
            inspection = "[LIVE SCREEN SNAPSHOT] ...",
            isShortFeed = true,
            screenSharingActive = true,
            a11yConnected = true
        )
        assertEquals("success", available.status)
        assertTrue(available.verified)
        assertTrue(available.screenSummary.orEmpty().contains("SHORT VIDEO FEED"))

        val genericSettings = DeviceControlHelper.isGenericSettingsDashboardText(
            pkgName = "com.android.settings",
            visibleTexts = listOf(
                "Settings",
                "Search settings",
                "Network & internet",
                "Connected devices",
                "Apps",
                "Battery"
            ),
            targetCanonical = "accessibility"
        )
        assertTrue(genericSettings)

        val a11yDetails = DeviceControlHelper.isGenericSettingsDashboardText(
            pkgName = "com.android.settings",
            visibleTexts = listOf("Aura AI Automation", "Use Aura AI Automation"),
            targetCanonical = "accessibility"
        )
        assertFalse(a11yDetails)
    }

    @Test
    fun `prompt profile forbids fixed persona deflection and requires verified tool honesty`() {
        val prompt = AuraVoicePromptProfile.compileRealtimePrompt(enforceMalePersona = true)
        assertTrue(prompt.contains("fixed persona"))
        assertTrue(prompt.contains("switch_voice"))
        assertTrue(prompt.contains("verified=true"))
    }
}
