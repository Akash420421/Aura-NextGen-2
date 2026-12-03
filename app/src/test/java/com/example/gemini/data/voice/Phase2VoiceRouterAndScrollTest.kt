package com.example.gemini.data.voice

import com.example.gemini.data.actions.volume.VolumeMapper
import com.example.gemini.data.live.DeviceControlHelper
import com.example.gemini.data.util.OrdinalParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase2VoiceRouterAndScrollTest {

    @Test
    fun `natural volume command handles previously missed Hinglish phrasing`() {
        val exact100 = DeviceControlHelper.parseNaturalVolumeCommand("Volume ko 100% par set kar")
        assertEquals("set", exact100?.action)
        assertEquals(100, exact100?.percentage)

        val percentPe = DeviceControlHelper.parseNaturalVolumeCommand("volume ko 80 percent pe set karo")
        assertEquals("set", percentPe?.action)
        assertEquals(80, percentPe?.percentage)

        val awazPar = DeviceControlHelper.parseNaturalVolumeCommand("awaz ko 60 par kar do")
        assertEquals("set", awazPar?.action)
        assertEquals(60, awazPar?.percentage)

        val fullVol = DeviceControlHelper.parseNaturalVolumeCommand("volume full kar de")
        assertEquals("set", fullVol?.action)
        assertEquals(100, fullVol?.percentage)

        val zeroVol = DeviceControlHelper.parseNaturalVolumeCommand("volume 0% kar do")
        assertEquals("set", zeroVol?.action)
        assertEquals(0, zeroVol?.percentage)
    }

    @Test
    fun `fast path parser matches scroll, reels, intensity, repeat count, and volume`() {
        val scrollDown = FastPathParser.parse("neeche scroll karo")
        assertEquals(VoiceIntent.ACTION_SCROLL_DOWN, scrollDown?.action)
        assertTrue((scrollDown?.confidence ?: 0f) > 0.75f)

        val scrollRepeat = FastPathParser.parse("3 baar scroll down karo")
        assertEquals(VoiceIntent.ACTION_SCROLL_DOWN, scrollRepeat?.action)
        assertEquals(3, scrollRepeat?.parameters?.repeatCount)

        val thodaUp = FastPathParser.parse("thoda scroll up karo")
        assertEquals(VoiceIntent.ACTION_SCROLL_UP, thodaUp?.action)
        assertEquals("low", thodaUp?.parameters?.intensity)

        val fastDown = FastPathParser.parse("zyada scroll down karo")
        assertEquals(VoiceIntent.ACTION_SCROLL_DOWN, fastDown?.action)
        assertEquals("high", fastDown?.parameters?.intensity)

        val nextReel = FastPathParser.parse("next reel")
        assertEquals(VoiceIntent.ACTION_SCROLL_DOWN, nextReel?.action)
        assertTrue(nextReel?.parameters?.pagerBehavior == true)

        val aglaVideo = FastPathParser.parse("do baar agla video")
        assertEquals(VoiceIntent.ACTION_SCROLL_DOWN, aglaVideo?.action)
        assertTrue(aglaVideo?.parameters?.pagerBehavior == true)
        assertEquals(2, aglaVideo?.parameters?.repeatCount)

        val prevShort = FastPathParser.parse("pichla short")
        assertEquals(VoiceIntent.ACTION_SCROLL_UP, prevShort?.action)
        assertTrue(prevShort?.parameters?.pagerBehavior == true)

        val mute = FastPathParser.parse("mute kar do")
        assertEquals(VoiceIntent.ACTION_SET_VOLUME, mute?.action)
        assertEquals(true, mute?.parameters?.mute)
    }

    @Test
    fun `fast path parser ignores conversational or negated utterances`() {
        assertNull(FastPathParser.parse("scroll mat karo"))
        assertNull(FastPathParser.parse("whatsapp kholo aur raju ko message karo"))
        assertNull(FastPathParser.parse("aaj mausam kaisa hai"))
    }

    @Test
    fun `confidence gate asks clarification for medium confidence and clamps values`() {
        val ambiguous = FastPathParser.parse("scroll karo")
        val decision = ConfidenceGate.evaluate(ambiguous!!)
        assertTrue(decision is ConfidenceGate.Decision.Clarify)

        val sanitized = VoiceIntent(
            action = "unknown_hack",
            parameters = VoiceIntentParams(volumePercent = 250, repeatCount = 99, imageIndexes = listOf(0, 1, 12)),
            confidence = 1.5f
        ).sanitized()
        assertEquals(VoiceIntent.ACTION_OTHER, sanitized.action)
        assertEquals(100, sanitized.parameters.volumePercent)
        assertEquals(10, sanitized.parameters.repeatCount)
        assertEquals(listOf(1), sanitized.parameters.imageIndexes)
        assertEquals(1.0f, sanitized.confidence)
    }

    @Test
    fun `ordinal parser and volume mapper handle Hinglish numbers and intensities`() {
        assertEquals(listOf(1, 2, 3), OrdinalParser.extractIndexes("pehli teen photos bhejo"))
        assertEquals(listOf(1, 3, 5), OrdinalParser.extractIndexes("pehli, teesri aur paanchvi image"))
        assertEquals(4, OrdinalParser.extractRepeatCount("chaar baar scroll karo"))

        val mapped = VolumeMapper.mapParams(VoiceIntentParams(intensity = "high", relative = "up"))
        assertEquals("increase", mapped.action)
        assertEquals(30, mapped.stepPercent)
    }

    @Test
    fun `fast path parser supports horizontal card swipes, Devanagari scroll-volume, and ASR swipe variants`() {
        val leftToRight = FastPathParser.parse("isko left to right swipe karo")
        assertEquals(VoiceIntent.ACTION_SCROLL_RIGHT, leftToRight?.action)
        assertTrue(leftToRight?.parameters?.pagerBehavior == false)

        val rightToLeft = FastPathParser.parse("right to left swipe karo")
        assertEquals(VoiceIntent.ACTION_SCROLL_LEFT, rightToLeft?.action)
        assertTrue(rightToLeft?.parameters?.pagerBehavior == false)

        val asrTuFive = FastPathParser.parse("left tu right five karo")
        assertEquals(VoiceIntent.ACTION_SCROLL_RIGHT, asrTuFive?.action)

        val swipeUp = FastPathParser.parse("swipe up karo")
        assertEquals(VoiceIntent.ACTION_SCROLL_DOWN, swipeUp?.action)

        val swipeDown = FastPathParser.parse("swipe down karo")
        assertEquals(VoiceIntent.ACTION_SCROLL_UP, swipeDown?.action)

        val hindiScroll = FastPathParser.parse("नीचे स्क्रॉल करो")
        assertEquals(VoiceIntent.ACTION_SCROLL_DOWN, hindiScroll?.action)

        val hindiVolUp = DeviceControlHelper.parseNaturalVolumeCommand("वॉल्यूम बढ़ाओ")
        assertEquals("increase", hindiVolUp?.action)

        val hindiVolSet = DeviceControlHelper.parseNaturalVolumeCommand("आवाज़ ५० परसेंट कर दो भाई")
        assertEquals("set", hindiVolSet?.action)
        assertEquals(50, hindiVolSet?.percentage)
    }
}
