package com.example.gemini.data.automation

import com.example.gemini.data.live.HindiAsrNormalizer
import com.example.gemini.data.prompt.AuraVoicePromptProfile
import com.example.gemini.data.remote.MultiAgentSwarmRoles
import com.example.gemini.data.voice.AgyVoicePreferences
import com.example.gemini.data.website.WebsiteDiscoverySession
import com.example.gemini.ui.home.resolveChatWelcomeHeading
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedPhoneControlAndPromptTest {

    @After
    fun tearDown() {
        PhoneControlKernel.RiskPolicyGate.setQuizReadOnly(false)
        PhoneControlKernel.ActionHistoryTracker.clear()
        PhoneControlKernel.SnapshotGuard.resetForTests()
        PhoneControlKernel.AccessibilityHintStore.clearForTests()
        WebsiteDiscoverySession.clear()
    }

    @Test
    fun todayTrendQueryNeverForcesLast30Days() {
        assertFalse(BuiltInChromeEngine.shouldUseLast30Days("aaj ka latest trend kya hai", requestedFlag = true))
        assertFalse(BuiltInChromeEngine.shouldUseLast30Days("today's top AI news right now", requestedFlag = true))

        val (delegated, usedLast30) = BuiltInChromeEngine.formatDelegatedResearchPrompt(
            "aaj ka latest trend batao",
            requestedFlag = true
        )
        assertFalse(usedLast30)
        assertTrue(delegated.contains("TODAY"))
        assertFalse(delegated.startsWith("/last30days"))
    }

    @Test
    fun explicitLast30DaysQueryUsesSkill() {
        assertTrue(BuiltInChromeEngine.shouldUseLast30Days("last 30 days AI agent trends on Reddit", requestedFlag = false))
        val (delegated, usedLast30) = BuiltInChromeEngine.formatDelegatedResearchPrompt(
            "past 30 days GitHub trending frameworks",
            requestedFlag = false
        )
        assertTrue(usedLast30)
        assertTrue(delegated.startsWith("/last30days "))
    }

    @Test
    fun italianAndForeignHallucinationsAreFiltered() {
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("Mi scusi, non ho capito. Puoi ripetere?", "hi-IN"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("Mi scuzi non ho capito", "en-IN"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("Mi scusi, non ho capito.", "it-IT"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("Aaj ka weather kaisa hai?", "hi-IN"))
    }

    @Test
    fun voiceLanguageDirectiveBansItalianAndSpanish() {
        val hiDirective = AgyVoicePreferences.describeVoiceLanguageDirective("hi-IN")
        assertTrue(hiDirective.contains("Spanish"))
        assertTrue(hiDirective.contains("Italian"))
        val neDirective = AgyVoicePreferences.describeVoiceLanguageDirective("ne-NP")
        assertTrue(neDirective.contains("NEVER respond in Spanish"))
        assertTrue(neDirective.contains("Italian"))
    }

    @Test
    fun chatWelcomePersonalizesWithSavedName() {
        assertEquals("Hi Akash, what's on your mind?", resolveChatWelcomeHeading("Akash"))
        assertEquals("Hi Sir, what's on your mind?", resolveChatWelcomeHeading(null))
        assertEquals("Hi Sir, what's on your mind?", resolveChatWelcomeHeading("   "))
    }

    @Test
    fun websiteDiscoveryCleanTitleAndBuildConfirmationWork() {
        val clean = WebsiteDiscoverySession.extractCleanTitle(
            "[WEBSITE DISCOVERY MODE] The user wants to build a website. Initial request: \"Spotify Clone Music App\""
        )
        assertEquals("Spotify Clone Music App", clean)
        assertTrue(WebsiteDiscoverySession.matchesBuildConfirmation("haan build karo", summaryShown = true))
        assertTrue(WebsiteDiscoverySession.matchesBuildConfirmation("approved start building", summaryShown = true))
        assertFalse(WebsiteDiscoverySession.matchesBuildConfirmation("change the hero color to blue", summaryShown = true))
    }

    @Test
    fun domainNormalizerHandlesLocalhostShorthands() {
        assertEquals("http://localhost:3000", DomainNormalizer.normalizeToUrl("localhost:3000"))
        assertEquals("http://localhost:3000", DomainNormalizer.normalizeToUrl("local server"))
        assertEquals("http://localhost:8080/app", DomainNormalizer.normalizeToUrl("localhost 8080/app"))
        assertEquals("http://127.0.0.1:5173", DomainNormalizer.normalizeToUrl("127.0.0.1:5173"))
    }

    @Test
    fun quizReadOnlyLockBlocksClicksUntilUnlocked() {
        val lockNote = PhoneControlKernel.RiskPolicyGate.processUtteranceLock("click mat kar, sirf answer aur reason bata")
        assertNotNull(lockNote)
        assertTrue(PhoneControlKernel.RiskPolicyGate.isQuizReadOnly())

        val blocked = PhoneControlKernel.RiskPolicyGate.checkExecutionBlocked(
            toolName = "answer_quiz_question",
            targetName = "Option B",
            foregroundPkg = "com.android.chrome"
        )
        assertNotNull(blocked)
        assertTrue(blocked!!.contains("Quiz Read-Only Lock"))

        val blockedClick = PhoneControlKernel.RiskPolicyGate.checkExecutionBlocked(
            toolName = "click_ui_element",
            targetName = "Next",
            foregroundPkg = "com.android.chrome"
        )
        assertNotNull(blockedClick)

        // Explicit click command releases lock
        val unlockNote = PhoneControlKernel.RiskPolicyGate.processUtteranceLock("option B tick kar do aur click next")
        assertNotNull(unlockNote)
        assertFalse(PhoneControlKernel.RiskPolicyGate.isQuizReadOnly())
        assertNull(
            PhoneControlKernel.RiskPolicyGate.checkExecutionBlocked(
                toolName = "answer_quiz_question",
                targetName = "Option B",
                foregroundPkg = "com.android.chrome"
            )
        )
    }

    @Test
    fun actionHistoryBreakerAndSnapshotGuardWork() {
        val s1 = PhoneControlKernel.SnapshotGuard.recordTree("com.whatsapp", 14, 1001)
        val okErr = PhoneControlKernel.SnapshotGuard.validateForMutation(s1, "com.whatsapp")
        assertNull(okErr)

        val s2 = PhoneControlKernel.SnapshotGuard.recordTree("com.whatsapp", 16, 1002)
        val staleErr = PhoneControlKernel.SnapshotGuard.validateForMutation(s1, "com.whatsapp")
        assertNotNull(staleErr)

        val pkgMismatchErr = PhoneControlKernel.SnapshotGuard.validateForMutation(s2, "com.android.chrome")
        assertNotNull(pkgMismatchErr)

        PhoneControlKernel.ActionHistoryTracker.record("click", "Heart", "com.example", false, "miss")
        PhoneControlKernel.ActionHistoryTracker.record("click", "Heart", "com.example", false, "miss")
        assertTrue(PhoneControlKernel.ActionHistoryTracker.hasConsecutiveFailures(threshold = 2, sameAction = "click"))

        PhoneControlKernel.ActionHistoryTracker.record("click", "Track 1", "com.example", true)
        PhoneControlKernel.ActionHistoryTracker.record("click", "Track 1", "com.example", true)
        PhoneControlKernel.ActionHistoryTracker.record("click", "Track 1", "com.example", true)
        assertTrue(PhoneControlKernel.ActionHistoryTracker.detectRepeatedSameTargetToggle("click", "Track 1", 3))
    }

    @Test
    fun textEditModeParsesAppendAndClearProperly() {
        assertEquals(PhoneControlKernel.TextEditMode.APPEND, PhoneControlKernel.TextEditMode.fromArg("append", true))
        assertEquals(PhoneControlKernel.TextEditMode.APPEND, PhoneControlKernel.TextEditMode.fromArg("insert", true))
        assertEquals(PhoneControlKernel.TextEditMode.CLEAR, PhoneControlKernel.TextEditMode.fromArg("clear", true))
        assertEquals(PhoneControlKernel.TextEditMode.REPLACE, PhoneControlKernel.TextEditMode.fromArg("replace", false))
    }

    @Test
    fun whatsappMentionExtractionPreservesTargetAttribution() {
        val targets = WhatsAppAutoReplyHelper.extractMentionTargets("@~Roshan please call me urgently @Dev")
        assertEquals(listOf("Roshan", "Dev"), targets)
        assertTrue(WhatsAppAutoReplyHelper.extractMentionTargets("Good morning everyone").isEmpty())
    }

    @Test
    fun multiAgentSwarmMentionsExpandAndCollapseCleanly() {
        val revRoles = MultiAgentSwarmRoles.suggestions("reviewer")
        assertTrue(revRoles.any { it.handle == "reviewer" })
        val testerRoles = MultiAgentSwarmRoles.suggestions("tester")
        assertEquals(listOf("tester"), testerRoles.map { it.handle })

        val prompt = MultiAgentSwarmRoles.expandRoleMentions("@swarm Design a caching layer and audit @planner.kt")
        assertTrue(prompt.contains("[MULTI-AGENT SWARM ROOM]"))
        assertFalse(prompt.contains("[ROLE: @Planner")) // filename @planner.kt must NOT expand as agent role!
        assertEquals(
            "@swarm Design a caching layer and audit @planner.kt",
            MultiAgentSwarmRoles.collapseRoleMentions(prompt)
        )
    }

    @Test
    fun realtimePromptProfileCondensesAndModeratesUserName() {
        val compiled = AuraVoicePromptProfile.compileRealtimePrompt(
            enforceMalePersona = true,
            customUserPrompt = "Always confirm before deleting files.",
            savedUserName = "Akash",
            quizReadOnlyLocked = true
        )
        assertTrue(compiled.contains("NAME LOCK"))
        assertTrue(compiled.contains("NEVER start every reply with 'Akash'"))
        assertTrue(compiled.contains("ACTIVE EXAM / QUIZ READ-ONLY LOCK"))
        assertTrue(compiled.contains("Always confirm before deleting files."))
        assertTrue(compiled.contains("NEVER invoke `/last30days`"))
        assertTrue(compiled.contains("5-Level Spoken Length"))
        assertTrue(compiled.contains("Understand -> Observe -> Plan -> Act -> Verify"))
        assertTrue(compiled.contains("SILENCE ON NOISE"))
        assertTrue(compiled.contains("WhatsApp Draft & Caption Preview Safety"))
        assertTrue(AuraVoicePromptProfile.USER_FULL_VOICE_SPEC_TEMPLATE.contains("OBSERVE -> THINK -> PLAN -> ACT -> VERIFY"))
        assertTrue(AuraVoicePromptProfile.USER_FULL_VOICE_SPEC_TEMPLATE.contains("5-LEVEL SPOKEN LENGTH"))
    }

    @Test
    fun eccMistakeStoreLearnsAndFormatsAvoidanceRules() {
        com.example.gemini.data.agent.AgentHabitAndMistakeStore.clearAll()
        val rec = com.example.gemini.data.agent.AgentHabitAndMistakeStore.detectAndRecordUserCorrection(
            utterance = "bhejo mat abhi sirf likho",
            foregroundPackage = "com.whatsapp"
        )
        assertNotNull(rec)
        assertEquals("whatsapp", rec?.contextKey)
        val promptBlock = com.example.gemini.data.agent.AgentHabitAndMistakeStore.formatPromptBlock("com.whatsapp")
        assertTrue(promptBlock.contains("AVOID:"))
        assertTrue(promptBlock.contains("NEVER tap Send"))
    }

    @Test
    fun autonomousTaskLoopRetriesRecordsMistakesAndRespectsStopSignal() {
        com.example.gemini.data.agent.AgentHabitAndMistakeStore.clearAll()
        var attemptsStep1 = 0
        val res = kotlinx.coroutines.runBlocking {
            com.example.gemini.data.agent.AutonomousTaskLoop.run(
                goal = "Open WhatsApp search and send",
                steps = listOf(
                    com.example.gemini.data.agent.AutonomousTaskLoop.PlanStep("s1", "open_search", "Open Search", maxAttempts = 2, retryDelayMs = 1L),
                    com.example.gemini.data.agent.AutonomousTaskLoop.PlanStep("s2", "tap_row", "Tap verified row", maxAttempts = 1, retryDelayMs = 1L)
                ),
                executor = { step, attempt ->
                    if (step.id == "s1") {
                        attemptsStep1++
                        if (attempt == 1) {
                            com.example.gemini.data.agent.AutonomousTaskLoop.StepExecutionOutcome(
                                success = false, verified = false, summary = "Search input not yet open",
                                contextKey = "com.whatsapp", avoidHintOnFail = "Wait for editable Search bar before typing"
                            )
                        } else {
                            com.example.gemini.data.agent.AutonomousTaskLoop.StepExecutionOutcome(
                                success = true, verified = true, summary = "Search opened", contextKey = "com.whatsapp"
                            )
                        }
                    } else {
                        com.example.gemini.data.agent.AutonomousTaskLoop.StepExecutionOutcome(
                            success = true, verified = true, summary = "Row tapped", contextKey = "com.whatsapp"
                        )
                    }
                }
            )
        }
        assertTrue(res.completed)
        assertEquals(2, attemptsStep1)
        assertEquals(2, res.completedSteps)
        val rules = com.example.gemini.data.agent.AgentHabitAndMistakeStore.getRulesForContext("com.whatsapp")
        assertTrue(rules.any { it.avoidRule.contains("Search bar") })

        // Verify stop signal aborts cleanly before completing steps
        val stopped = kotlinx.coroutines.runBlocking {
            com.example.gemini.data.agent.AutonomousTaskLoop.run(
                goal = "Long workflow",
                steps = listOf(
                    com.example.gemini.data.agent.AutonomousTaskLoop.PlanStep("a", "stepA", "Step A", retryDelayMs = 1L),
                    com.example.gemini.data.agent.AutonomousTaskLoop.PlanStep("b", "stepB", "Step B", retryDelayMs = 1L)
                ),
                executor = { step, _ ->
                    if (step.id == "a") {
                        com.example.gemini.data.agent.AutonomousTaskLoop.requestStop("user_stop")
                    }
                    com.example.gemini.data.agent.AutonomousTaskLoop.StepExecutionOutcome(true, true, "done")
                }
            )
        }
        assertTrue(stopped.cancelled)
        assertFalse(stopped.completed)
        assertEquals(1, stopped.completedSteps)
    }

    @Test
    fun contentStudioGeneratesApprovalGatedShortsPlanAndRecipeSelection() {
        val pack = kotlinx.coroutines.runBlocking {
            com.example.gemini.data.content.ContentStudioEngine.buildContentPlanData(
                topicOrUrl = "Gemini Live Voice Automation",
                recipeRaw = "ai-tech-digest",
                language = "Hinglish",
                includeShorts = true
            )
        }
        assertEquals("pending_approval", pack.status)
        assertTrue(pack.requiresUserApproval)
        assertEquals("ai-tech-digest", pack.recipe)
        assertEquals(3, pack.shortsHooks.size)
        assertEquals(3, pack.scriptBeats.size)
    }
}
