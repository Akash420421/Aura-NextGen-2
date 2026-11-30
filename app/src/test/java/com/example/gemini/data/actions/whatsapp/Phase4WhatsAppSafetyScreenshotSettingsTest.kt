package com.example.gemini.data.actions.whatsapp

import com.example.gemini.data.automation.DomainNormalizer
import com.example.gemini.data.automation.WhatsAppAutoReplyHelper
import com.example.gemini.data.live.ChatMatcher
import com.example.gemini.data.util.OrdinalParser
import com.example.gemini.data.voice.FastPathParser
import com.example.gemini.data.voice.VoiceIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase4WhatsAppSafetyScreenshotSettingsTest {

    @Test
    fun `fast path parses single and multi ordinal gallery images for WhatsApp`() {
        val firstOnly = FastPathParser.parse("pehli image bhej do")
        assertNotNull(firstOnly)
        assertEquals(VoiceIntent.ACTION_SEND_WHATSAPP_IMAGES, firstOnly?.action)
        assertEquals(listOf(1), firstOnly?.parameters?.imageIndexes)
        assertNull(firstOnly?.parameters?.contactName)

        val thirdToRahul = FastPathParser.parse("teesri photo Rahul ko bhej do")
        assertNotNull(thirdToRahul)
        assertEquals(VoiceIntent.ACTION_SEND_WHATSAPP_IMAGES, thirdToRahul?.action)
        assertEquals(listOf(3), thirdToRahul?.parameters?.imageIndexes)
        assertEquals("Rahul", thirdToRahul?.parameters?.contactName)

        val multi = FastPathParser.parse("2nd and 3rd image Rahul ko send karo")
        assertNotNull(multi)
        assertEquals(VoiceIntent.ACTION_SEND_WHATSAPP_IMAGES, multi?.action)
        assertEquals(listOf(2, 3), multi?.parameters?.imageIndexes)
        assertEquals("Rahul", multi?.parameters?.contactName)

        val firstThree = FastPathParser.parse("pehli teen photos share karo")
        assertNotNull(firstThree)
        assertEquals(VoiceIntent.ACTION_SEND_WHATSAPP_IMAGES, firstThree?.action)
        assertEquals(listOf(1, 2, 3), firstThree?.parameters?.imageIndexes)
    }

    @Test
    fun `fast path blocks negated or image generation prompts from WhatsApp image send`() {
        assertNull(FastPathParser.parse("pehli image mat bhejo"))
        assertNull(FastPathParser.parse("generate 1st sunset wallpaper image"))
        assertNull(FastPathParser.parse("create a photo of mountains"))
    }

    @Test
    fun `ordinal parser covers 1st to 10th Hindi and English tokens`() {
        assertEquals(listOf(1), OrdinalParser.extractIndexes("1st"))
        assertEquals(listOf(4, 10), OrdinalParser.extractIndexes("chauthi aur dasvi"))
        assertEquals(listOf(5, 6, 7), OrdinalParser.extractIndexes("5th 6th 7th"))
    }

    @Test
    fun `whatsapp notification group colon format and sensitive safety guard work`() {
        val groupColon = WhatsAppAutoReplyHelper.parseGroupMetadata(
            rawTitle = "Devs Group: Rahul",
            conversationTitle = null
        )
        assertTrue(groupColon.first)
        assertEquals("Devs Group", groupColon.second)
        assertEquals("Rahul", groupColon.third)

        val timeNotSplit = WhatsAppAutoReplyHelper.parseGroupMetadata(
            rawTitle = "Reminder 10:30: Amit",
            conversationTitle = null
        )
        assertFalse(timeNotSplit.first)

        val sensitiveMsg = WhatsAppAutoReplyHelper.IncomingWhatsAppMessage(
            id = "m1",
            notificationKey = "k1",
            packageName = WhatsAppAutoReplyHelper.WHATSAPP_PACKAGE,
            senderName = "Rahul",
            cleanSenderName = "Rahul",
            messageText = "Please share your UPI pin and 500 rupees urgently",
            isGroupChat = false,
            isSavedContact = true,
            contactDirectWhitelisted = true,
            hasRemoteInput = true
        )
        val decision = WhatsAppAutoReplyHelper.evaluateIncomingMessage(
            message = sensitiveMsg,
            config = WhatsAppAutoReplyHelper.AutoReplyPolicyConfig(
                enabled = true,
                directAutoReplyForSavedContacts = true
            )
        )
        assertEquals(WhatsAppAutoReplyHelper.ReplyAction.SMART_CONFIRM, decision.action)
        assertTrue(decision.isSensitive)
        assertNotEquals(WhatsAppAutoReplyHelper.ReplyAction.DIRECT_AUTO_REPLY, decision.action)
    }

    @Test
    fun `chat matcher resolves collapsed titles typos and latest chat requests`() {
        val candidates = listOf(
            ChatMatcher.ChatCandidate(id = "calc", title = "Calculator", updatedAt = 100L),
            ChatMatcher.ChatCandidate(id = "aura", title = "AuraNextGen", updatedAt = 200L),
            ChatMatcher.ChatCandidate(id = "shop", title = "Grocery Store", updatedAt = 350L),
            ChatMatcher.ChatCandidate(id = "old_arc", title = "Old Archive", updatedAt = 999L, isArchived = true)
        )

        val collapsedMatch = ChatMatcher.findBestMatch("aura next gen chat kholo", candidates)
        assertEquals("aura", collapsedMatch?.candidate?.id)
        assertEquals("collapsed_title", collapsedMatch?.reason)

        val typoMatch = ChatMatcher.findBestMatch("calculater kholo", candidates)
        assertEquals("calc", typoMatch?.candidate?.id)

        val latestMatch = ChatMatcher.findBestMatch("last chat kholo", candidates)
        assertEquals("shop", latestMatch?.candidate?.id)
        assertEquals("latest_recent", latestMatch?.reason)
    }

    @Test
    fun `domain normalizer converts 0_0_0_0 and preserves localhost preview URLs`() {
        assertEquals("http://127.0.0.1:3000", DomainNormalizer.normalizeToUrl("0.0.0.0:3000"))
        assertEquals("http://127.0.0.1:5173/app", DomainNormalizer.normalizeToUrl("http://0.0.0.0:5173/app"))
        assertEquals("http://localhost:3000", DomainNormalizer.normalizeToUrl("localhost:3000"))
        assertEquals("http://127.0.0.1:8080", DomainNormalizer.normalizeToUrl("127.0.0.1:8080"))
    }
}
