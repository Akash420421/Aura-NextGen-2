package com.example.gemini.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptExpansionDepthTest {

    @Test
    fun nestedHiddenHandoverAndSlashCommandCollapsesWithoutLeakingEndTag() {
        val innerCommand = PromptExpansionCodec.block("review", "Inspect changes cleanly")
        val handover = PromptExpansionCodec.hidden(
            "[Seamless Agent Tier Handover from 'Fast' to 'Intelligent']\nUser summary\n$innerCommand"
        )
        val full = handover + PromptExpansionCodec.block("explain", "Expanded body") + "hi"

        val collapsed = PromptExpansionCodec.collapse(full)
        assertFalse("Collapsed output must not leak </antigem-expansion>: $collapsed", collapsed.contains("</antigem-expansion>"))
        assertFalse("Collapsed output must not leak handover body: $collapsed", collapsed.contains("Seamless Agent Tier Handover"))
        assertEquals("explain\nhi".replace("\n", ""), collapsed.trim())
    }

    @Test
    fun literalHiddenHandoverHiCollapsesToHiOnly() {
        val wrapped = PromptExpansionCodec.hidden("[Seamless Agent Tier Handover from 'Expert']: previous context") + "hi"
        assertEquals("hi", PromptExpansionCodec.collapse(wrapped).trim())
    }

    @Test
    fun turn1Exact228CharTruncatedOrphanArtifactStripsCleanly() {
        val sample = "[Seamless Agent Tier Handover from 'Expert']: User previously asked about Gradle.\n</antigem-expansion>hi"
        val cleaned = PromptExpansionCodec.collapse(sample)
        assertFalse(cleaned.contains("</antigem-expansion>"))
        assertFalse(cleaned.contains("Seamless Agent Tier Handover"))
        assertTrue(cleaned.trim().endsWith("hi"))
    }

    @Test
    fun stripForSummaryRemovesAttachedFilesAndNestedWrappers() {
        val raw = PromptExpansionCodec.hidden("boot pack") +
            PromptExpansionCodec.labeled("summary tag", "inner") +
            "check this file\n<attached-files>\n/tmp/a.kt\n</attached-files>"
        val summary = PromptExpansionCodec.stripForSummary(raw)
        assertFalse(summary.contains("<attached-files>"))
        assertFalse(summary.contains("</antigem-expansion>"))
        assertTrue(summary.contains("check this file"))
    }

    @Test
    fun cleanTitleHandlesCutOffOpeningTag() {
        val cutOff = PromptExpansionCodec.hidden("very long system note").take(35)
        assertEquals("", PromptExpansionCodec.cleanTitle(cutOff))
        assertEquals("Fix bug", PromptExpansionCodec.cleanTitle(PromptExpansionCodec.hidden("secret") + "Fix bug"))
    }
}
