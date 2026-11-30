package com.example.gemini.data.live

import com.example.gemini.data.voice.AgyVoicePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3VoiceLanguageNameLockTest {

    @Test
    fun `permanent male voice lock coerces female or youthful defaults to Charon`() {
        assertEquals("Charon", GeminiConstants.DEFAULT_VOICE)
        assertEquals("Charon", GeminiConstants.resolveLiveVoice("Aoede", enforcePermanentMale = true))
        assertEquals("Charon", GeminiConstants.resolveLiveVoice("Kore", enforcePermanentMale = true))
        assertEquals("Charon", GeminiConstants.resolveLiveVoice("Puck", enforcePermanentMale = true))
        assertEquals("Charon", GeminiConstants.resolveLiveVoice("aura-asteria-en", enforcePermanentMale = true))

        assertEquals("Fenrir", GeminiConstants.resolveLiveVoice("Fenrir", enforcePermanentMale = true))
        assertEquals("Orus", GeminiConstants.resolveLiveVoice("Orus", enforcePermanentMale = true))
        assertEquals("Aoede", GeminiConstants.resolveLiveVoice("Aoede", enforcePermanentMale = false))
    }

    @Test
    fun `language list includes Bhojpuri and Nepali lock forbids Spanish drift`() {
        assertTrue(AgyVoicePreferences.languages.any { it.first == "bho-IN" && it.third == "Bhojpuri" })
        assertTrue(AgyVoicePreferences.languages.any { it.first == "ne-NP" && it.third == "Nepali" })

        val nepaliDirective = AgyVoicePreferences.describeVoiceLanguageDirective("ne-NP")
        assertTrue(nepaliDirective.contains("Nepali"))
        assertTrue(nepaliDirective.contains("NEVER respond in Spanish"))

        val bhojpuriDirective = AgyVoicePreferences.describeVoiceLanguageDirective("bho-IN")
        assertTrue(bhojpuriDirective.contains("Bhojpuri"))
    }

    @Test
    fun `asr hallucination filter catches Spanish and whisper fillers unless Spanish active`() {
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("Gracias por ver el video", "ne-NP"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("Muchas gracias!", "hi-IN"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("[music]", "auto"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("Thank you for watching", "bho-IN"))

        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("neeche scroll karo", "auto"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("म सँगै काम गर्छु", "ne-NP"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("का हाल बा भाई", "bho-IN"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("Muchas gracias amigo", "es-ES"))
    }

    @Test
    fun `aura name lock repairs aurora or laura in wake phrases without corrupting science terms`() {
        assertEquals("Hey Aura kaise ho", AuraBrandAliasNormalizer.normalize("hey aurora kaise ho"))
        assertEquals("Ok Aura scroll karo", AuraBrandAliasNormalizer.normalize("ok laura scroll karo"))
        assertEquals("Aura AI kholo", AuraBrandAliasNormalizer.normalize("aurora ai kholo"))
        assertEquals("aurora borealis dikhao", AuraBrandAliasNormalizer.normalize("aurora borealis dikhao"))
    }
}
