package com.example.gemini.data.live

import com.example.gemini.data.prompt.AuraVoicePromptProfile
import com.example.gemini.data.prompt.ThoughtLeakFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceJunkAndGuardTest {

    @Test
    fun `junk silence fillers and bare punctuation are filtered and never spoken`() {
        val junkReplies = listOf(
            "silencio",
            "Silencio.",
            "silenzio",
            "Sin texto",
            "no audio",
            "...",
            "\u2026",
            "---",
            "\u200Bsilencio\u200B",
            "  ... --- ...  "
        )
        for (junk in junkReplies) {
            assertTrue("Expected junk reply: '$junk'", ThoughtLeakFilter.isJunkSilenceReply(junk))
            assertEquals("Expected blank sanitized transcript: '$junk'", "", ThoughtLeakFilter.sanitizeVoiceTranscript(junk))
        }
        assertTrue(ThoughtLeakFilter.isPureThoughtLeakChunk("..."))
        assertTrue(ThoughtLeakFilter.isPureThoughtLeakChunk("---"))

        assertFalse(ThoughtLeakFilter.isJunkSilenceReply("Haan, boliye."))
        assertFalse(ThoughtLeakFilter.isJunkSilenceReply("Hello! Boliye."))
        assertEquals("Haan theek hai", ThoughtLeakFilter.sanitizeVoiceTranscript("--- Haan theek hai ..."))
        assertEquals("Haan theek hai", ThoughtLeakFilter.sanitizeVoiceTranscript("\u200BHaan theek hai"))
    }

    @Test
    fun `open_app requires a fresh matching user request`() {
        assertTrue(AuraLiveVoiceManager.isFreshAppOpenRequest("Open Instagram.", "Instagram", 1_000))
        assertTrue(AuraLiveVoiceManager.isFreshAppOpenRequest("Instagram khol do", "com.instagram.android", 2_000))
        assertTrue(AuraLiveVoiceManager.isFreshAppOpenRequest("इंस्टाग्राम खोलो", "Instagram", 2_000))
        assertTrue(AuraLiveVoiceManager.isFreshAppOpenRequest("Instagram", "instagram", 1_000))
        assertTrue(AuraLiveVoiceManager.isFreshAppOpenRequest("haan khol do", "Instagram", 2_000))

        assertFalse(AuraLiveVoiceManager.isFreshAppOpenRequest("", "Instagram", 1_000))
        assertFalse(AuraLiveVoiceManager.isFreshAppOpenRequest("haan theek hai", "Instagram", 1_000))
        assertFalse(AuraLiveVoiceManager.isFreshAppOpenRequest("Instagram band karo", "Instagram", 1_000))
        assertFalse(AuraLiveVoiceManager.isFreshAppOpenRequest("Open Instagram", "Instagram", 120_000))
        assertFalse(AuraLiveVoiceManager.isFreshAppOpenRequest("Open YouTube", "Instagram", 1_000))
        assertFalse(AuraLiveVoiceManager.isFreshAppOpenRequest("right side", "Instagram", 1_000))
    }

    @Test
    fun `foreign language drift replies are detected for suppression`() {
        assertTrue(AuraLiveVoiceManager.isForeignLanguageDriftReply("Aquí, lista para ayudarte."))
        assertTrue(AuraLiveVoiceManager.isForeignLanguageDriftReply("¡Claro que sí! Estoy aquí."))
        assertFalse(AuraLiveVoiceManager.isForeignLanguageDriftReply("Haan, boliye."))
        assertFalse(AuraLiveVoiceManager.isForeignLanguageDriftReply("Hello! Boliye."))
    }

    @Test
    fun `unsolicited notification readouts are gated while explicit notification requests pass`() {
        assertTrue(AuraLiveVoiceManager.isExplicitNotificationRequest("notification padho", 1_000))
        assertTrue(AuraLiveVoiceManager.isExplicitNotificationRequest("notifications sunao", 2_000))
        assertTrue(AuraLiveVoiceManager.isExplicitNotificationRequest("SMS check karo", 1_500))
        assertTrue(AuraLiveVoiceManager.isExplicitNotificationRequest("WhatsApp par kaun sa message aaya", 1_000))
        assertTrue(AuraLiveVoiceManager.isExplicitNotificationRequest("missed call aaya kya", 1_000))

        assertFalse(AuraLiveVoiceManager.isExplicitNotificationRequest("yaar abhi kya kar rahe ho", 1_000))
        assertFalse(AuraLiveVoiceManager.isExplicitNotificationRequest("haan theek hai", 1_000))
        assertFalse(AuraLiveVoiceManager.isExplicitNotificationRequest("Instagram kholo", 1_000))
        assertFalse(AuraLiveVoiceManager.isExplicitNotificationRequest("notification mat padho", 1_000))
        assertFalse(AuraLiveVoiceManager.isExplicitNotificationRequest("message bhejo", 1_000))
        assertFalse(AuraLiveVoiceManager.isExplicitNotificationRequest("notification padho", 45_000))
        assertFalse(AuraLiveVoiceManager.isExplicitNotificationRequest("", 1_000))
    }

    @Test
    fun `payment and banking packages are detected with local pause warning text`() {
        assertTrue(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.paytm.paisa"))
        assertTrue(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.phonepe.app"))
        assertTrue(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.google.android.apps.nbu.paisa.user"))
        assertTrue(AuraLiveVoiceManager.isPaymentOrBankingPackage("in.org.npci.upi"))
        assertTrue(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.sbi.SBIFreedomPlus"))
        assertFalse(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.instagram.android"))
        assertFalse(AuraLiveVoiceManager.isPaymentOrBankingPackage("com.whatsapp"))
        assertFalse(AuraLiveVoiceManager.isPaymentOrBankingPackage(""))
        assertFalse(AuraLiveVoiceManager.isPaymentOrBankingPackage(null))

        val warning = AuraLiveVoiceManager.PAYMENT_PAUSE_WARNING
        assertTrue(warning.contains("payment", ignoreCase = true))
        assertTrue(warning.contains("inactive", ignoreCase = true))
    }

    @Test
    fun `junk text chunk is dropped without arming stale audio cutoff`() {
        // Regression guard for v2.4.78 silence bug: junk output text alone must never arm the
        // stale-model-output gate that swallowed the next valid reply.
        val source = java.io.File(
            "src/main/java/com/example/gemini/data/live/AuraLiveVoiceManager.kt"
        )
        if (source.exists()) {
            val text = source.readText()
            val junkBlock = text.substringAfter("if (com.example.gemini.data.prompt.ThoughtLeakFilter.isJunkSilenceReply(textChunk))")
                .substringBefore("if (com.example.gemini.data.prompt.ThoughtLeakFilter.isPureThoughtLeakChunk")
            assertFalse(
                "Junk reply guard must not set dropStaleModelOutputUntilMs",
                junkBlock.contains("dropStaleModelOutputUntilMs = System.currentTimeMillis()")
            )
            assertFalse(
                "Junk reply guard must not stop current playback",
                junkBlock.contains("localStopSpeaking")
            )
            val foreignBlock = text.substringAfter("if (isForeignLanguageDriftReply(textChunk))")
                .substringBefore("if (com.example.gemini.data.prompt.ThoughtLeakFilter.isJunkSilenceReply")
            assertFalse(
                "Foreign drift guard must not set dropStaleModelOutputUntilMs",
                foreignBlock.contains("dropStaleModelOutputUntilMs = System.currentTimeMillis()")
            )
        }
    }

    @Test
    fun `voice prompt carries junk filter language lock capability and app reopen rules`() {
        val prompt = AuraVoicePromptProfile.compileRealtimePrompt(enforceMalePersona = true)
        assertTrue(prompt.contains("silencio"))
        assertTrue(prompt.contains("CAPABILITY HONESTY"))
        assertTrue(prompt.contains("NO SPONTANEOUS APP REOPEN"))
        assertTrue(prompt.contains("in-built browser", ignoreCase = true))
        assertTrue(prompt.contains("NEVER in Spanish"))
    }
}
