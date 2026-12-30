package com.example.gemini.data.actions.whatsapp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppChatVerifierTest {

    @Test
    fun `self chat titles and rows are detected`() {
        assertTrue(WhatsAppChatVerifier.isSelfChatTitle("अंकित (You)"))
        assertTrue(WhatsAppChatVerifier.isSelfChatTitle("Ankit (You)"))
        assertTrue(WhatsAppChatVerifier.isSelfChatTitle("Message yourself"))
        assertTrue(WhatsAppChatVerifier.isSelfChatRowLabel("Ankit (You)"))
        assertFalse(WhatsAppChatVerifier.isSelfChatTitle("Akash"))
        assertFalse(WhatsAppChatVerifier.isSelfChatRowLabel("Akash"))
        assertFalse(WhatsAppChatVerifier.isSelfChatTitle("I Love You"))
        assertFalse(WhatsAppChatVerifier.isSelfChatRowLabel("I Love You"))
    }

    @Test
    fun `header matches intended recipient and rejects self chat Meta AI or unrelated chat`() {
        assertTrue(WhatsAppChatVerifier.headerMatchesTarget("Akash", "Akash"))
        assertTrue(WhatsAppChatVerifier.headerMatchesTarget("Akash Sharma", "Akash"))
        assertTrue(WhatsAppChatVerifier.headerMatchesTarget("Maa 💕", "Maa"))
        assertTrue(WhatsAppChatVerifier.headerMatchesTarget("+91 98765 43210", "9876543210"))
        assertFalse(WhatsAppChatVerifier.headerMatchesTarget("आकाश (You)", "Akash"))
        assertFalse(WhatsAppChatVerifier.headerMatchesTarget("Message yourself", "Akash"))
        assertFalse(WhatsAppChatVerifier.headerMatchesTarget("Meta AI", "Maa"))
        assertFalse(WhatsAppChatVerifier.headerMatchesTarget("Uber", "Akash"))
        assertFalse(WhatsAppChatVerifier.headerMatchesTarget("", "Akash"))
        assertTrue(WhatsAppChatVerifier.isMetaAiTitle("Meta AI"))
    }

    @Test
    fun `explicit self reference permits self chat only when requested`() {
        assertTrue(WhatsAppChatVerifier.isSelfReference("khud ko"))
        assertTrue(WhatsAppChatVerifier.isSelfReference("mujhe message karo"))
        assertTrue(WhatsAppChatVerifier.isSelfReference("myself"))
        assertFalse(WhatsAppChatVerifier.isSelfReference("Akash"))
        assertTrue(WhatsAppChatVerifier.headerMatchesTarget("Ankit (You)", "khud ko"))
    }

    @Test
    fun `draft normalizes case whitespace zero-width chars and trailing punctuation`() {
        assertTrue(WhatsAppChatVerifier.draftMatchesMessage("hello", "hello"))
        assertTrue(WhatsAppChatVerifier.draftMatchesMessage("Hello", "hello"))
        assertTrue(WhatsAppChatVerifier.draftMatchesMessage("  hello   bro ", "hello bro"))
        assertTrue(WhatsAppChatVerifier.draftMatchesMessage("Kab tak aa rahi hai? 1 baj gaya hai.", "kab tak aa rahi hai 1 baj gaya hai"))
        assertTrue(WhatsAppChatVerifier.draftMatchesMessage("hello\u00A0world\u200B", "hello world"))
        assertFalse(WhatsAppChatVerifier.draftMatchesMessage("", "hello"))
        assertFalse(WhatsAppChatVerifier.draftMatchesMessage("hello Akash", "hello"))
        assertFalse(WhatsAppChatVerifier.draftMatchesMessage("good night", "hello"))
    }
}
