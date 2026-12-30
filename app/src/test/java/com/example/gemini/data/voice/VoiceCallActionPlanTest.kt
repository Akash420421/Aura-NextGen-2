package com.example.gemini.data.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallActionPlanTest {

    @Test
    fun parseSteps_handlesStructuredObjectsStringsAndMultilineText() {
        // Note: Android local JVM unit tests stub org.json with default values, so test the shared
        // pure-Kotlin List/Map/String path directly (JSONArray delegates into the same parser).
        val items = listOf(
            mapOf(
                "step" to 1,
                "action" to "Open app",
                "target" to "YouTube",
                "verify" to "YouTube home screen visible"
            ),
            mapOf(
                "instruction" to "Search",
                "element" to "lofi music",
                "check" to "Search results shown"
            ),
            "3. Play first video"
        )
        val parsed = VoiceCallActionPlan.parseSteps(items)
        assertEquals(3, parsed.size)
        assertEquals("Open app", parsed[0].action)
        assertEquals("YouTube", parsed[0].target)
        assertEquals("YouTube home screen visible", parsed[0].verify)
        assertEquals("Search", parsed[1].action)
        assertEquals("lofi music", parsed[1].target)
        assertEquals("Search results shown", parsed[1].verify)
        assertEquals("Play first video", parsed[2].action)

        val textSteps = VoiceCallActionPlan.parseSteps("1. Open Settings\n- Tap Wi-Fi\n* Verify ON")
        assertEquals(listOf("Open Settings", "Tap Wi-Fi", "Verify ON"), textSteps.map { it.action })
    }

    @Test
    fun formatStructuredPlan_includesGoalTargetStepsVerifyAndApprovalFlag() {
        val plan = VoiceCallActionPlan.Plan(
            goal = "Turn on Wi-Fi and verify connected",
            targetApp = "Settings",
            steps = listOf(
                VoiceCallActionPlan.Step(1, "Open Settings", "Settings", "Settings screen visible"),
                VoiceCallActionPlan.Step(2, "Toggle Wi-Fi ON", "Wi-Fi", "Wi-Fi switch reads ON")
            ),
            finalVerify = "Wi-Fi is ON and network name is visible",
            onFailure = "Stop and report exact screen state",
            approved = false
        )
        val prompt = VoiceCallActionPlan.formatStructuredPlan(plan)
        assertTrue(prompt.contains("[VOICE_CALL_ACTION_PLAN]"))
        assertTrue(prompt.contains("GOAL: Turn on Wi-Fi and verify connected"))
        assertTrue(prompt.contains("TARGET_APP: Settings"))
        assertTrue(prompt.contains("USER_APPROVED_HIGH_RISK: false"))
        assertTrue(prompt.contains("1. ACTION: Open Settings | TARGET: Settings | VERIFY: Settings screen visible"))
        assertTrue(prompt.contains("FINAL_VERIFY: Wi-Fi is ON and network name is visible"))
        assertTrue(prompt.contains("ON_FAILURE: Stop and report exact screen state"))
    }

    @Test
    fun isBlockedTool_blocksDelegationAndCallMicControls() {
        assertTrue(VoiceCallActionPlan.isBlockedTool("forward_to_advanced_agent"))
        assertTrue(VoiceCallActionPlan.isBlockedTool("start_new_chat_task"))
        assertTrue(VoiceCallActionPlan.isBlockedTool("MUTE_MIC"))
        assertTrue(VoiceCallActionPlan.isBlockedTool("end_voice_session"))
        assertFalse(VoiceCallActionPlan.isBlockedTool("open_app"))
        assertFalse(VoiceCallActionPlan.isBlockedTool("tap_at"))
        assertFalse(VoiceCallActionPlan.isBlockedTool("read_screen"))
    }

    @Test
    fun parseOutcome_respectsStructuredStatusVerificationAndConfirmation() {
        val done = VoiceCallActionPlan.parseOutcome(
            reply = "STATUS: DONE\nSTEPS: 1. Opened YouTube\nVERIFIED: Home feed visible\nNEXT: none",
            anyToolExecuted = true,
            hadToolError = false,
            needsConfirmation = false
        )
        assertEquals("DONE", done.status)
        assertTrue(done.verified)
        assertFalse(done.needsConfirmation)

        val confirm = VoiceCallActionPlan.parseOutcome(
            reply = "STATUS: DONE\nVERIFIED: message queued",
            anyToolExecuted = true,
            hadToolError = false,
            needsConfirmation = true
        )
        assertEquals("NEEDS_CONFIRMATION", confirm.status)
        assertFalse(confirm.verified)
        assertTrue(confirm.needsConfirmation)

        val failed = VoiceCallActionPlan.parseOutcome(
            reply = "STATUS: FAILED\nVERIFIED: none\nNEXT: Button not found",
            anyToolExecuted = false,
            hadToolError = true,
            needsConfirmation = false
        )
        assertEquals("FAILED", failed.status)
        assertFalse(failed.verified)

        val unverifiedDone = VoiceCallActionPlan.parseOutcome(
            reply = "STATUS: DONE\nVERIFIED: none\nNEXT: none",
            anyToolExecuted = true,
            hadToolError = false,
            needsConfirmation = false
        )
        assertEquals("DONE", unverifiedDone.status)
        assertFalse(unverifiedDone.verified)
    }

    @Test
    fun formatPrompts_markFreshTaskToAvoidStaleScreenState() {
        val plan = VoiceCallActionPlan.Plan(
            goal = "Open Settings",
            steps = listOf(VoiceCallActionPlan.Step(1, "Open Settings"))
        )
        assertTrue(VoiceCallActionPlan.formatStructuredPlan(plan).contains("[FRESH_TASK]"))
        assertTrue(VoiceCallActionPlan.formatDirectUserCommand("Open Chrome").contains("[FRESH_TASK]"))
    }

    @Test
    fun requiresUnderlyingScreen_flagsScreenToolsOnly() {
        assertTrue(VoiceCallActionPlan.requiresUnderlyingScreen("read_screen"))
        assertTrue(VoiceCallActionPlan.requiresUnderlyingScreen("CLICK_UI_ELEMENT"))
        assertTrue(VoiceCallActionPlan.requiresUnderlyingScreen("tap_at"))
        assertFalse(VoiceCallActionPlan.requiresUnderlyingScreen("open_app"))
        assertFalse(VoiceCallActionPlan.requiresUnderlyingScreen("set_flashlight"))
    }

    @Test
    fun confirmationParsing_handlesHinglishHindiAndRejections() {
        assertTrue(VoiceCallActionPlan.isConfirmationReply("haan"))
        assertTrue(VoiceCallActionPlan.isConfirmationReply("haan bhej do"))
        assertTrue(VoiceCallActionPlan.isConfirmationReply("हाँ भेज दो"))
        assertTrue(VoiceCallActionPlan.isConfirmationReply("yes send it"))
        assertFalse(VoiceCallActionPlan.isConfirmationReply("nahi mat bhejo"))
        assertFalse(VoiceCallActionPlan.isConfirmationReply("cancel"))
        assertTrue(VoiceCallActionPlan.isRejectionReply("nahi"))
        assertTrue(VoiceCallActionPlan.isRejectionReply("cancel"))
        assertTrue(VoiceCallActionPlan.isRejectionReply("मत भेजो"))
        assertFalse(VoiceCallActionPlan.isRejectionReply("haan bhej do"))
        assertFalse(VoiceCallActionPlan.isConfirmationReply("open whatsapp"))
        assertFalse(VoiceCallActionPlan.isConfirmationReply("whatsapp pe akash ko hello bhej do"))
        assertTrue(VoiceCallActionPlan.isConfirmationReply("theek hai bhej do"))
        assertTrue(VoiceCallActionPlan.isRejectionReply("please mat bhejo"))
    }

    @Test
    fun isMultiStepActionUtterance_routesChainedAndVerifiedCommandsOnly() {
        assertTrue(VoiceCallActionPlan.isMultiStepActionUtterance("youtube khol ke lofi music search karo aur pehla video play karo"))
        assertTrue(VoiceCallActionPlan.isMultiStepActionUtterance("settings kholo aur wifi on karke verify karo"))
        assertTrue(VoiceCallActionPlan.isMultiStepActionUtterance("whatsapp pe message check karke batao"))
        assertFalse(VoiceCallActionPlan.isMultiStepActionUtterance("flashlight on karo"))
        assertFalse(VoiceCallActionPlan.isMultiStepActionUtterance("brightness 50 percent"))
        assertFalse(VoiceCallActionPlan.isMultiStepActionUtterance("youtube par lofi song play karo"))
        assertFalse(VoiceCallActionPlan.isMultiStepActionUtterance("whatsapp pe rahul ko hello bhejo"))
    }

    @Test
    fun shouldPreferBrowserInCallingMode_routesWebAndWhatsAppTasksFirst() {
        assertTrue(VoiceCallActionPlan.shouldPreferBrowserInCallingMode("WhatsApp par Akash ko hello bhejo"))
        assertTrue(VoiceCallActionPlan.shouldPreferBrowserInCallingMode("YouTube par song play karo"))
        assertTrue(VoiceCallActionPlan.shouldPreferBrowserInCallingMode("Gmail inbox check karo"))
        assertTrue(VoiceCallActionPlan.shouldPreferBrowserInCallingMode("Google search latest news"))
        assertFalse(VoiceCallActionPlan.shouldPreferBrowserInCallingMode("flashlight on karo"))
        assertFalse(VoiceCallActionPlan.shouldPreferBrowserInCallingMode("volume 50 percent"))
    }
}
