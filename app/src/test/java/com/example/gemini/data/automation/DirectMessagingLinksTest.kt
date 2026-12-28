package com.example.gemini.data.automation

import com.example.gemini.data.agent.AgentHabitAndMistakeStore
import com.example.gemini.data.live.AppNavigationRouter
import com.example.gemini.data.live.DeterministicVoiceCommand
import com.example.gemini.data.live.HindiAsrNormalizer
import com.example.gemini.data.live.VoiceCommandAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectMessagingLinksTest {

    @Test
    fun normalizesIndianAndInternationalNumbers() {
        assertEquals("917827261460", AuraContactsManager.normalizePhoneDigitsForDeepLink("7827261460"))
        assertEquals("917982845642", AuraContactsManager.normalizePhoneDigitsForDeepLink("+91 79828 45642"))
        assertEquals("917982845642", AuraContactsManager.normalizePhoneDigitsForDeepLink("07982845642"))
        assertEquals("14155550199", AuraContactsManager.normalizePhoneDigitsForDeepLink("+1 (415) 555-0199"))
        assertEquals("", AuraContactsManager.normalizePhoneDigitsForDeepLink("12345"))
    }

    @Test
    fun buildsDirectWhatsAppAndTelegramUrls() {
        assertEquals(
            "https://wa.me/917982845642",
            AuraContactsManager.buildWhatsAppDirectUrl("+91 79828 45642")
        )
        assertEquals(
            "https://wa.me/917982845642?text=hello",
            AuraContactsManager.buildWhatsAppDirectUrl("7982845642", "hello")
        )
        assertEquals(
            "tg://resolve?phone=917982845642",
            AuraContactsManager.buildTelegramDirectUrl("+91 79828 45642", preferHttps = false)
        )
        assertEquals(
            "https://t.me/+917982845642",
            AuraContactsManager.buildTelegramDirectUrl("7982845642", preferHttps = true)
        )
        assertNull(AuraContactsManager.buildWhatsAppDirectUrl("99"))
        assertNull(AuraContactsManager.buildTelegramDirectUrl("99"))
    }

    @Test
    fun customContactMatchPrioritizesExactAndAvoidsShortAliasCollisions() {
        AuraContactsManager.contacts.value.forEach { AuraContactsManager.deleteContact(it.id) }
        AuraContactsManager.addContact(
            name = "Akash",
            number = "+91 9654407795",
            aliases = listOf("you"),
            isWhatsApp = true,
            isPhone = true,
            autoReplyEnabled = false,
            isTelegram = true
        )
        AuraContactsManager.addContact(
            name = "Abhishek",
            number = "+91 79828 45642",
            aliases = emptyList(),
            isWhatsApp = true,
            isPhone = true,
            autoReplyEnabled = false,
            isTelegram = true
        )

        assertEquals("Akash", AuraContactsManager.findCustomMatch("you")?.name)
        assertNull("Short alias 'you' must not match 'youtube'", AuraContactsManager.findCustomMatch("youtube"))
        assertEquals("Abhishek", AuraContactsManager.findCustomMatch("7982845642")?.name)
        assertEquals("Abhishek", AuraContactsManager.findCustomMatch("abhishek")?.name)
        assertTrue(AuraContactsManager.findCustomMatch("abhishek")?.isTelegram == true)
    }

    @Test
    fun galatChatRulePrefersDirectPhoneDeepLinkOverSearch() {
        AgentHabitAndMistakeStore.clearAll()
        val rec = AgentHabitAndMistakeStore.detectAndRecordUserCorrection(
            utterance = "galat chat khul gayi bhai",
            foregroundPackage = "com.whatsapp"
        )
        assertNotNull(rec)
        assertTrue(rec!!.avoidRule.contains("wa.me"))
        assertFalse(rec.avoidRule.startsWith("Search exact sender/group name in WhatsApp Search"))
    }

    @Test
    fun mixedHangulLatinAndMultiSentenceStandbyAndContactsNavWork() {
        assertTrue(
            HindiAsrNormalizer.isNoiseOrForeignHallucination("수박에서 KHUSHB OO", activeLanguageTag = "hi-IN")
        )
        assertTrue(
            HindiAsrNormalizer.isNoiseOrForeignHallucination("verde", activeLanguageTag = "auto")
        )
        assertEquals(
            VoiceCommandAction.STOP_PLAYBACK,
            DeterministicVoiceCommand.classify("Chup ho ja abhi jab main tera naam lunga jabhi boliyo")
        )
        assertEquals(
            VoiceCommandAction.STOP_PLAYBACK,
            DeterministicVoiceCommand.classify("main tujhse nahi bol raha chup rahiyo")
        )
        assertEquals(
            VoiceCommandAction.STOP_PLAYBACK,
            DeterministicVoiceCommand.classify("chup reh")
        )
        val nav = AppNavigationRouter.resolve("Contacts")
        assertTrue(nav is AppNavigationRouter.NavTarget.Settings)
        assertEquals("JARVIS_CONTACTS", (nav as AppNavigationRouter.NavTarget.Settings).sectionName)
    }
}
