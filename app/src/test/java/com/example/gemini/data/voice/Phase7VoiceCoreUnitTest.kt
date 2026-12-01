package com.example.gemini.data.voice

import com.example.gemini.data.actions.volume.VolumeMapper
import com.example.gemini.data.util.OrdinalParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 7 edge-case unit test suite for [OrdinalParser], [FastPathParser],
 * [VolumeMapper], and [ConfidenceGate].
 */
class Phase7VoiceCoreUnitTest {

    @Test
    fun `ordinal parser handles multipliers, last N, comma lists, and clamping`() {
        assertEquals(2, OrdinalParser.extractRepeatCount("scroll down twice"))
        assertEquals(3, OrdinalParser.extractRepeatCount("scroll up thrice"))
        assertEquals(2, OrdinalParser.extractRepeatCount("dobara scroll down karo"))
        assertEquals(10, OrdinalParser.extractRepeatCount("25 baar scroll karo"))
        assertEquals(1, OrdinalParser.extractRepeatCount("scroll down karo"))

        assertEquals(listOf(4, 5), OrdinalParser.extractIndexes("last two", totalAvailable = 5))
        assertEquals(listOf(1, 3, 5), OrdinalParser.extractIndexes("1, 3, 5"))
        assertEquals(listOf(1, 2, 3, 4), OrdinalParser.extractIndexes("first four"))
        assertEquals(emptyList<Int>(), OrdinalParser.extractIndexes("   "))
    }

    @Test
    fun `fast path parser strips wake prefix, ignores noise or long chatter, and flags ambiguous scroll`() {
        val wakeVol = FastPathParser.parse("Hey Aura, volume 0% kar do")
        assertEquals(VoiceIntent.ACTION_SET_VOLUME, wakeVol?.action)
        assertEquals("set", wakeVol?.parameters?.volumeAction)
        assertEquals(0, wakeVol?.parameters?.volumePercent)

        val wakeMute = FastPathParser.parse("Ok Aura, mute kar do")
        assertEquals(VoiceIntent.ACTION_SET_VOLUME, wakeMute?.action)
        assertTrue(wakeMute?.parameters?.mute == true)

        assertNull(FastPathParser.parse("gracias por ver"))
        assertNull(FastPathParser.parse("one two three four five six seven eight nine ten eleven"))

        val dirOnly = FastPathParser.parse("thoda neeche")
        assertEquals(VoiceIntent.ACTION_SCROLL_DOWN, dirOnly?.action)
        assertTrue((dirOnly?.confidence ?: 0f) in 0.50f..0.75f)
        assertTrue(ConfidenceGate.evaluate(dirOnly!!) is ConfidenceGate.Decision.Clarify)
    }

    @Test
    fun `volume mapper handles mute, unmute, get, defaults, and bounds clamping`() {
        val mute = VolumeMapper.mapParams(VoiceIntentParams(mute = true, stream = "ring"))
        assertEquals("mute", mute.action)
        assertEquals("ring", mute.stream)

        val unmute = VolumeMapper.mapParams(VoiceIntentParams(mute = false, stepPercent = 99))
        assertEquals("unmute", unmute.action)
        assertEquals(50, unmute.stepPercent)

        val getSpec = VolumeMapper.mapParams(VoiceIntentParams())
        assertEquals("get", getSpec.action)
        assertEquals("music", getSpec.stream)

        val lowStep = VolumeMapper.mapParams(VoiceIntentParams(intensity = "low", relative = "down"))
        assertEquals("decrease", lowStep.action)
        assertEquals(8, lowStep.stepPercent)
        assertEquals(1, lowStep.steps)
    }

    @Test
    fun `confidence gate handles Ignore, Clarify variants, Execute, and unknown action rejection`() {
        val unknown = ConfidenceGate.evaluate(VoiceIntent(action = "unknown_action", confidence = 0.99f))
        assertTrue(unknown is ConfidenceGate.Decision.Ignore)

        val lowConf = ConfidenceGate.evaluate(VoiceIntent(action = VoiceIntent.ACTION_SCROLL_DOWN, confidence = 0.30f))
        assertTrue(lowConf is ConfidenceGate.Decision.Ignore)

        val midVol = ConfidenceGate.evaluate(
            VoiceIntent(
                action = VoiceIntent.ACTION_SET_VOLUME,
                parameters = VoiceIntentParams(volumePercent = 80),
                confidence = 0.65f
            )
        )
        assertTrue(midVol is ConfidenceGate.Decision.Clarify)
        assertTrue((midVol as ConfidenceGate.Decision.Clarify).question.contains("80%"))

        val highExec = ConfidenceGate.evaluate(
            VoiceIntent(
                action = VoiceIntent.ACTION_SCROLL_UP,
                parameters = VoiceIntentParams(repeatCount = 2),
                confidence = 0.91f
            )
        )
        assertTrue(highExec is ConfidenceGate.Decision.Execute)
    }
}
