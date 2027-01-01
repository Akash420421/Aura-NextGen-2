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
    fun `voice prompt carries junk filter language lock capability and app reopen rules`() {
        val prompt = AuraVoicePromptProfile.compileRealtimePrompt(enforceMalePersona = true)
        assertTrue(prompt.contains("silencio"))
        assertTrue(prompt.contains("CAPABILITY HONESTY"))
        assertTrue(prompt.contains("NO SPONTANEOUS APP REOPEN"))
        assertTrue(prompt.contains("in-built browser", ignoreCase = true))
        assertTrue(prompt.contains("NEVER in Spanish"))
    }
}
