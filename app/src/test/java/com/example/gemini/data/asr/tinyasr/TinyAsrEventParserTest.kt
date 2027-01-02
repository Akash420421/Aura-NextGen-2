package com.example.gemini.data.asr.tinyasr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TinyAsrEventParserTest {

    @Test
    fun `parses commit partial replace and eou events cleanly`() {
        val parser = TinyAsrEventParser()
        assertEquals(
            "नमस्ते",
            parser.applyEventsJson("""[{"type":"partial","open":[{"text":"नमस्ते"}],"tail":[]}]""")
        )
        assertEquals(
            "नमस्ते दोस्तों",
            parser.applyEventsJson("""[{"type":"partial","open":[{"text":"नमस्ते"}],"tail":[{"text":"दोस्तों"}]}]""")
        )
        assertEquals(
            "नमस्ते दोस्त",
            parser.applyEventsJson("""[{"type":"commit","words":[{"text":"नमस्ते","start":0.1,"end":0.5},{"text":"दोस्त","start":0.6,"end":0.9}]}]""")
        )
        assertEquals(
            "नमस्ते दोस्त कैसे",
            parser.applyEventsJson("""[{"type":"partial","open":[{"text":"कैसे"}],"tail":[]}]""")
        )
        parser.applyEventsJson("""[{"type":"eou","at":1.4,"p":0.92}]""")
        assertEquals(0.92f, parser.lastEouProbability!!, 0.001f)
        assertEquals(
            "नमस्ते दोस्त, कैसे हो?",
            parser.applyEventsJson("""[{"type":"replace","words":[{"text":"नमस्ते"},{"text":"दोस्त,"},{"text":"कैसे"},{"text":"हो?"}]}]""")
        )
    }

    @Test
    fun `pcm16LeToFloat converts little endian samples into normalized range`() {
        // 0, 32767, -32768
        val pcm = byteArrayOf(0x00, 0x00, 0xFF.toByte(), 0x7F, 0x00, 0x80.toByte())
        val floats = TinyAsrEventParser.pcm16LeToFloat(pcm)
        assertEquals(3, floats.size)
        assertEquals(0f, floats[0], 0.0001f)
        assertTrue(floats[1] > 0.99f && floats[1] <= 1.0f)
        assertEquals(-1.0f, floats[2], 0.0001f)
    }

    @Test
    fun `resolveModelUrls selects compatible hi and silero-vad entries`() {
        val manifest = """
            [
              {"languages":["silero-vad"],"model":"https://example.com/vad_v10.gz","version":10},
              {"languages":["silero-vad"],"model":"https://example.com/vad_v99.gz","version":99},
              {"languages":["hi","hi-Deva","mr","ur"],"model":"https://example.com/hi_v10.gz","version":10},
              {"languages":["hi"],"model":"https://example.com/hi_v99.gz","version":99}
            ]
        """.trimIndent()
        val resolved = TinyAsrEventParser.resolveModelUrls(manifest, "hi", maxVersion = 10)
        assertNotNull(resolved)
        assertEquals("https://example.com/hi_v10.gz", resolved!!.first)
        assertEquals("https://example.com/vad_v10.gz", resolved.second)
        assertNull(TinyAsrEventParser.resolveModelUrls(manifest, "zz", maxVersion = 10))
    }
}
