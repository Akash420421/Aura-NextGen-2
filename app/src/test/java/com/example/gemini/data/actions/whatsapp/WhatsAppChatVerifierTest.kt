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
    fun `header matches intended recipient and rejects self chat or unrelated chat`() {
        assertTrue(WhatsAppChatVerifier.headerMatchesTarget("Akash", "Akash"))
        assertTrue(WhatsAppChatVerifier.headerMatchesTarget("Akash Sharma", "Akash"))
        assertTrue(WhatsAppChatVerifier.headerMatchesTarget("+91 98765 43210", "9876543210"))
        assertFalse(WhatsAppChatVerifier.headerMatchesTarget("अंकित (You)", "Akash"))
        assertFalse(WhatsAppChatVerifier.headerMatchesTarget("Message yourself", "Akash"))
        assertFalse(WhatsAppChatVerifier.headerMatchesTarget("Uber", "Akash"))
        assertFalse(WhatsAppChatVerifier.headerMatchesTarget("", "Akash"))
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
    fun `draft must exactly match intended message after whitespace normalization`() {
        assertTrue(WhatsAppChatVerifier.draftMatchesMessage("hello", "hello"))
        assertTrue(WhatsAppChatVerifier.draftMatchesMessage("  hello   bro ", "hello bro"))
        assertFalse(WhatsAppChatVerifier.draftMatchesMessage("", "hello"))
        assertFalse(WhatsAppChatVerifier.draftMatchesMessage("hello Akash", "hello"))
        assertFalse(WhatsAppChatVerifier.draftMatchesMessage("Hello", "hello"))
    }
}
