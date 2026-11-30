package com.example.gemini.domain.chat

import com.example.gemini.data.context.GlobalContext
import com.example.gemini.data.prompt.ThoughtLeakFilter
import com.example.gemini.domain.model.ToolCall
import com.example.gemini.domain.model.ToolType
import com.example.gemini.ui.gallery.ImageGalleryDeduplicator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase5ChatUiErrorCitationGalleryTest {

    @Test
    fun `error humanizer cleans quota 429 json and mcp stack traces`() {
        val raw429 = """
            {"error":{"code":429,"message":"Resource exhausted","status":"RESOURCE_EXHAUSTED","details":[{"retryDelay":"24s"}]}}
        """.trimIndent()
        val quota = ErrorMessageHumanizer.humanize(
            rawTitle = "Execution Notice",
            userMessage = raw429,
            shortError = raw429,
            errorCode = 429,
            rawJson = raw429
        )
        assertEquals("Usage Limit Reached", quota.title)
        assertFalse(quota.summary.contains("{"))
        assertTrue(quota.summary.contains("24s"))
        assertTrue(quota.technicalDetails.contains("RESOURCE_EXHAUSTED"))

        val statErr = ErrorMessageHumanizer.humanize(
            rawTitle = "Agent Execution Error",
            shortError = "stat /data/user/0/ai.antigem/files/home/GEMINI.md: no such file or directory"
        )
        assertEquals("File Not Found", statErr.title)
        assertFalse(statErr.summary.contains("/data/user/0"))

        val mcpErr = """
            npx -y @modelcontextprotocol/server-filesystem failed with ENOENT
            at Process.ChildProcess._handle.onexit (node:internal/child_process:285:12)
            Node.js v20.11.0
        """.trimIndent()
        val (mcpSummary, hasTrace) = ErrorMessageHumanizer.humanizeMcpError(mcpErr)
        assertTrue(hasTrace)
        assertFalse(mcpSummary.contains("node:internal"))
        assertFalse(mcpSummary.contains("at Process"))
    }

    @Test
    fun `thought leak filter removes meta monologue while keeping real reply`() {
        val leaked = "**Assessing the Request**\nLet me keep it brief. I should wait for confirmation before continuing. Haan, main aapke liye check kar sakta hoon."
        val sanitized = ThoughtLeakFilter.sanitizeVoiceTranscript(leaked)
        assertEquals("Haan, main aapke liye check kar sakta hoon.", sanitized)

        assertTrue(ThoughtLeakFilter.isPureThoughtLeakChunk("**Formulating Response**"))
        assertTrue(ThoughtLeakFilter.isPureThoughtLeakChunk("Let me keep it brief."))
        assertFalse(ThoughtLeakFilter.isPureThoughtLeakChunk("Nifty aaj 24,100 par trade kar raha hai."))
    }

    @Test
    fun `normal chat tool filter hides greeting noise and keeps real tasks`() {
        val unknown = ToolCall(name = "unknown_tool", toolType = ToolType.UNKNOWN, command = "")
        val skillRead = ToolCall(name = "view_file", toolType = ToolType.VIEW_FILE, command = "~/.gemini/antigravity/skills/gravitas/SKILL.md")
        val statProbe = ToolCall(name = "run_command", toolType = ToolType.BASH, command = "stat /sdcard/GEMINI.md", exitCode = 1, output = "No such file or directory")
        val webSearch = ToolCall(name = "web_search", toolType = ToolType.SEARCH_WEB, command = "ai news")
        val imageGen = ToolCall(name = "generate_image", toolType = ToolType.GENERATE_IMAGE, command = "sunrise")

        assertTrue(ToolVisibilityFilter.shouldHideInNormalChat(unknown, isDevMode = false))
        assertTrue(ToolVisibilityFilter.shouldHideInNormalChat(skillRead, isDevMode = false))
        assertTrue(ToolVisibilityFilter.shouldHideInNormalChat(statProbe, isDevMode = false))

        assertFalse(ToolVisibilityFilter.shouldHideInNormalChat(webSearch, isDevMode = false))
        assertFalse(ToolVisibilityFilter.shouldHideInNormalChat(imageGen, isDevMode = false))
        assertFalse(ToolVisibilityFilter.shouldHideInNormalChat(skillRead, isDevMode = true))

        assertTrue(GlobalContext.isCasualNonProjectText("hi"))
        assertTrue(GlobalContext.isCasualNonProjectText("namaste!"))
        assertFalse(GlobalContext.isCasualNonProjectText("build a portfolio website"))
    }

    @Test
    fun `citation extractor never shows vertexaisearch domain and preserves distinct real hosts`() {
        val proxy1 = "https://vertexaisearch.cloud.google.com/grounding-api-redirect/AUZIYQE_FIRST"
        val proxy2 = "https://vertexaisearch.cloud.google.com/grounding-api-redirect/AUZIYQE_SECOND"

        assertTrue(CitationDomainExtractor.isRedirectProxyUrl(proxy1))
        assertEquals("indiatoday.in", CitationDomainExtractor.extractRealDomain(proxy1, "indiatoday.in"))
        assertEquals("bbc.com", CitationDomainExtractor.extractRealDomain(proxy2, "BBC News (bbc.com)"))
        assertNotEquals("vertexaisearch.cloud.google.com", CitationDomainExtractor.extractRealDomain(proxy1, ""))

        val output = """
            • indiatoday.in ($proxy1)
            • bbc.com ($proxy2)
        """.trimIndent()
        val chips = CitationDomainExtractor.extractSourcesFromToolOutput(output)
        assertEquals(2, chips.size)
        assertEquals(listOf("indiatoday.in", "bbc.com"), chips.map { it.host })
    }

    @Test
    fun `image gallery deduplicator normalizes file paths excludes uploads and cleans titles`() {
        val rawPath = "/sdcard/Pictures/AURA_Vision/aura_sunset_1760000000000.png"
        val fileUri = "file:///sdcard/Pictures/AURA_Vision/aura_sunset_1760000000000.png?t=123"
        assertEquals(
            ImageGalleryDeduplicator.dedupeKey(rawPath, 4096L),
            ImageGalleryDeduplicator.dedupeKey(fileUri, 4096L)
        )

        assertTrue(ImageGalleryDeduplicator.isExcludedSource("/data/user/0/ai.antigem/.user_uploaded/photo.jpg"))
        assertTrue(ImageGalleryDeduplicator.isExcludedSource("file:///sdcard/DCIM/camera_12345.jpg"))
        assertFalse(ImageGalleryDeduplicator.isExcludedSource(fileUri))

        assertEquals("Sunset", ImageGalleryDeduplicator.cleanTitle(rawPath, fileUri))
    }
}
