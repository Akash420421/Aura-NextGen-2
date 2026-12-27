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
        assertNull(DeterministicVoiceCommand.classify("stop mat karo"))
        assertNull(DeterministicVoiceCommand.classify("media volume mute karo"))
        assertNull(DeterministicVoiceCommand.classify("जो अभी reel चल रही है उस पर कमेंट करो"))

        // Mode switching & Hinglish/Devanagari variants
        assertEquals(VoiceCommandAction.DISABLE_ADVANCED_MODE, DeterministicVoiceCommand.classify("normal mode me aaja"))
        assertEquals(VoiceCommandAction.DISABLE_ADVANCED_MODE, DeterministicVoiceCommand.classify("normal mode mein aa jao"))
        assertEquals(VoiceCommandAction.DISABLE_ADVANCED_MODE, DeterministicVoiceCommand.classify("नॉर्मल मोड में आ जाओ"))
        assertEquals(VoiceCommandAction.DISABLE_ADVANCED_MODE, DeterministicVoiceCommand.classify("नॉर्मल मोड पर आ जाओ"))
        assertEquals(VoiceCommandAction.ENABLE_SMART_ADVANCED_MODE, DeterministicVoiceCommand.classify("smart advanced mode me aaja"))
        assertEquals(VoiceCommandAction.ENABLE_ADVANCED_MODE, DeterministicVoiceCommand.classify("advanced mode me aaja"))

        // Silent standby phrases that contain negation words ("mat"/"nahi"/"na")
        assertEquals(VoiceCommandAction.STOP_PLAYBACK, DeterministicVoiceCommand.classify("mat bolo"))
        assertEquals(VoiceCommandAction.STOP_PLAYBACK, DeterministicVoiceCommand.classify("मत बोलो"))
        assertEquals(VoiceCommandAction.STOP_PLAYBACK, DeterministicVoiceCommand.classify("जब तक तेरा नाम नहीं लूं"))
        assertEquals(VoiceCommandAction.STOP_PLAYBACK, DeterministicVoiceCommand.classify("जब तक मैं तेरा नाम नहीं लूं"))
        assertEquals(VoiceCommandAction.STOP_PLAYBACK, DeterministicVoiceCommand.classify("जब तक तेरा नाम न लूं तब तक कुछ मत बोलो"))
        assertEquals(VoiceCommandAction.STOP_PLAYBACK, DeterministicVoiceCommand.classify("jab tak tera naam na lun"))

        // Deterministic media transport commands
        assertEquals(VoiceCommandAction.PAUSE_MEDIA, DeterministicVoiceCommand.classify("gaana band karo"))
        assertEquals(VoiceCommandAction.PAUSE_MEDIA, DeterministicVoiceCommand.classify("गाना बंद करो"))
        assertEquals(VoiceCommandAction.PAUSE_MEDIA, DeterministicVoiceCommand.classify("गाने बंद करो"))
        assertEquals(VoiceCommandAction.RESUME_MEDIA, DeterministicVoiceCommand.classify("gaana chalao"))
        assertEquals(VoiceCommandAction.NEXT_MEDIA, DeterministicVoiceCommand.classify("gaana badal do"))
        assertEquals(VoiceCommandAction.NEXT_MEDIA, DeterministicVoiceCommand.classify("अगला गाना"))
        assertEquals(VoiceCommandAction.PREVIOUS_MEDIA, DeterministicVoiceCommand.classify("पिछला गाना"))
    }

    @Test
    fun `auto live language resolves to concrete hi-IN code and forbids Spanish greeting drift`() {
        assertEquals(
            "hi-IN",
            com.example.gemini.data.voice.AgyVoicePreferences.resolveLiveLanguageCode("auto")
        )
        assertEquals(
            "hi-IN",
            com.example.gemini.data.voice.AgyVoicePreferences.resolveLiveLanguageCode("")
        )
        assertEquals(
            "en-US",
            com.example.gemini.data.voice.AgyVoicePreferences.resolveLiveLanguageCode("en-US")
        )
        val directive = com.example.gemini.data.voice.AgyVoicePreferences.describeVoiceLanguageDirective("auto")
        assertTrue(directive.contains("Hola"))
        assertTrue(directive.contains("Hindi/Hinglish"))
    }

    @Test
    fun `hasExplicitYouTubePlayIntent accepts Hinglish media requests and matching short titles`() {
        assertTrue(AuraLiveVoiceManager.hasExplicitYouTubePlayIntent("गाने लगा।लगा दो भाई।", "popular hindi songs"))
        assertTrue(AuraLiveVoiceManager.hasExplicitYouTubePlayIntent("Panchayat", "Panchayat songs"))
        assertTrue(AuraLiveVoiceManager.hasExplicitYouTubePlayIntent("Baghban", "Baghban movie songs"))
        assertTrue(AuraLiveVoiceManager.hasExplicitYouTubePlayIntent("DJ", "DJ songs"))
        assertFalse(AuraLiveVoiceManager.hasExplicitYouTubePlayIntent("dekh raha hoon", "popular hindi songs"))
        assertFalse(AuraLiveVoiceManager.hasExplicitYouTubePlayIntent("haan theek hai", "Kishore Kumar"))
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
        assertEquals("volume kam", HindiAsrNormalizer.normalize("वॉल्यूम कम करो"))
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
