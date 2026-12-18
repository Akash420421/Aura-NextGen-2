package com.example.gemini.data.agent.agy

import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.SessionClassification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatClassificationAndAgyFixesTest {

    // ---- FIX 1: Voice vs Chat classification ----

    @Test
    fun `normal chat with voice in title stays CHAT and routes to AGY`() {
        val conv = Conversation(
            id = "agy-chat-1",
            title = "voice mode debugging and Voice Session notes",
            agent = AgentKind.AGY,
            sessionType = SessionClassification.SESSION_TYPE_CHAT
        )
        assertFalse(conv.isVoiceSession)
        assertFalse(
            SessionClassification.isVoiceConversation(
                conv = conv,
                knownVoiceSessionIds = setOf("voice-real-1"),
                activeVoiceConvId = "voice-real-1"
            )
        )
        val req = AgySlashCommandPolicy.buildRequest(
            currentConversation = conv,
            knownDaemonCascadeIds = setOf(conv.id),
            modelEnum = "MODEL_GEMINI_PRO",
            activeVoiceConvId = "voice-real-1",
            isKnownVoiceSession = false
        )
        assertNotNull(req)
        assertEquals("agy-chat-1", req?.cascadeId)
    }

    @Test
    fun `genuine voice session remains VOICE regardless of renamed title`() {
        val voiceConv = Conversation(
            id = "voice-real-1",
            title = "builder for coding",
            agent = AgentKind.AGY,
            sessionType = SessionClassification.SESSION_TYPE_VOICE
        )
        assertTrue(voiceConv.isVoiceSession)
        assertTrue(
            SessionClassification.isVoiceConversation(
                conv = voiceConv,
                knownVoiceSessionIds = setOf(voiceConv.id),
                activeVoiceConvId = null
            )
        )
    }

    @Test
    fun `legacy DB migration repairs non-voice rows to CHAT and keeps genuine voice rows`() {
        assertEquals(
            SessionClassification.SESSION_TYPE_CHAT,
            SessionClassification.resolveLegacySessionType(
                storedType = "VOICE",
                hasViaVoiceMessages = false,
                hasLegacyVoiceFile = false,
                title = "voice assistant UI"
            )
        )
        assertEquals(
            SessionClassification.SESSION_TYPE_VOICE,
            SessionClassification.resolveLegacySessionType(
                storedType = "VOICE",
                hasViaVoiceMessages = true,
                hasLegacyVoiceFile = false,
                title = "renamed chat"
            )
        )
        assertEquals(
            SessionClassification.SESSION_TYPE_VOICE,
            SessionClassification.resolveLegacySessionType(
                storedType = "CHAT",
                hasViaVoiceMessages = false,
                hasLegacyVoiceFile = true,
                title = "custom name"
            )
        )
        assertEquals(
            SessionClassification.SESSION_TYPE_VOICE,
            SessionClassification.resolveLegacySessionType(
                storedType = "VOICE",
                hasViaVoiceMessages = false,
                hasLegacyVoiceFile = false,
                title = "Voice Session • 10:30 AM"
            )
        )
        assertEquals(SessionClassification.SESSION_TYPE_CHAT, SessionClassification.normalizeSessionType(""))
    }

    // ---- FIX 2: Slash command voice / non-AGY / daemon guard ----

    @Test
    fun `slash command provider returns null for voice and non-AGY chats and checks daemon ids`() {
        val voiceConv = Conversation(
            id = "v-1",
            title = "Voice Session • 09:00 AM",
            agent = AgentKind.AGY,
            sessionType = SessionClassification.SESSION_TYPE_VOICE
        )
        assertNull(
            AgySlashCommandPolicy.buildRequest(
                currentConversation = voiceConv,
                knownDaemonCascadeIds = setOf("v-1"),
                modelEnum = "MODEL_GEMINI_PRO",
                isKnownVoiceSession = true
            )
        )

        val claudeConv = Conversation(id = "c-1", title = "Claude chat", agent = AgentKind.CLAUDE)
        assertNull(
            AgySlashCommandPolicy.buildRequest(
                currentConversation = claudeConv,
                knownDaemonCascadeIds = setOf("c-1"),
                modelEnum = "MODEL_GEMINI_PRO"
            )
        )

        val unsentAgy = Conversation(id = "new-agy", title = "New Chat", agent = AgentKind.AGY)
        val newReq = AgySlashCommandPolicy.buildRequest(
            currentConversation = unsentAgy,
            knownDaemonCascadeIds = emptySet(),
            modelEnum = "MODEL_GEMINI_PRO"
        )
        assertNotNull(newReq)
        assertEquals("", newReq?.cascadeId)

        val existingAgy = Conversation(id = "agy-42", title = "Existing AGY", agent = AgentKind.AGY)
        val knownReq = AgySlashCommandPolicy.buildRequest(
            currentConversation = existingAgy,
            knownDaemonCascadeIds = setOf("agy-42"),
            modelEnum = "MODEL_GEMINI_PRO"
        )
        assertEquals("agy-42", knownReq?.cascadeId)
    }

    // ---- FIX 3: Custom title protection & auto-title on brand-new chat ----

    @Test
    fun `renamed custom title survives empty message send summary sync and reload`() {
        val backing = InMemoryCustomTitleBacking()
        backing.setCustomTitle("conv-1", "builder for coding")

        // Sending when messages list is empty (slow/failed load) must NOT overwrite custom title
        assertFalse(
            AgyTitlePolicy.shouldAutoTitleOnSend(
                currentTitle = "builder for coding",
                isKnownDaemonCascade = true,
                existsInSavedConversations = true,
                knownStepCount = 0,
                hasCustomTitleMarker = backing.hasCustomTitle("conv-1"),
                conversationHasCustomFlag = true,
                hasLoadedMessages = false
            )
        )

        // Existing chat with non-custom hub title and empty messages must NOT auto-overwrite on send either
        assertFalse(
            AgyTitlePolicy.shouldAutoTitleOnSend(
                currentTitle = "Existing topic",
                isKnownDaemonCascade = true,
                existsInSavedConversations = true,
                knownStepCount = 0,
                hasCustomTitleMarker = false,
                conversationHasCustomFlag = false,
                hasLoadedMessages = false
            )
        )

        // Hub summary sync returning stale title must preserve durable custom title & trigger reconcile
        val decision = AgyTitlePolicy.resolveSyncedTitle(
            incomingHubTitle = "First prompt text",
            localTitle = "First prompt text",
            storedCustomTitle = backing.getCustomTitle("conv-1"),
            pendingRenameTitle = null
        )
        assertEquals("builder for coding", decision.title)
        assertTrue(decision.hasCustomTitle)
        assertTrue(decision.needsHubReconcile)

        // Simulated app reload preserves custom title across subsequent summary syncs
        val reloadedBacking = InMemoryCustomTitleBacking(backing.allCustomTitles())
        val afterReloadDecision = AgyTitlePolicy.resolveSyncedTitle(
            incomingHubTitle = "Stale hub summary",
            localTitle = "Antigravity Chat",
            storedCustomTitle = reloadedBacking.getCustomTitle("conv-1"),
            pendingRenameTitle = null
        )
        assertEquals("builder for coding", afterReloadDecision.title)
        assertTrue(afterReloadDecision.hasCustomTitle)

        // Pending rename wins over stale hub summary
        val pendingDecision = AgyTitlePolicy.resolveSyncedTitle(
            incomingHubTitle = "Old Title",
            localTitle = "Old Title",
            storedCustomTitle = backing.getCustomTitle("conv-1"),
            pendingRenameTitle = "builder for coding v2"
        )
        assertEquals("builder for coding v2", pendingDecision.title)
        assertTrue(pendingDecision.hasCustomTitle)
        assertFalse(pendingDecision.needsHubReconcile)
    }

    @Test
    fun `auto-title still works for genuinely brand-new unsaved chat`() {
        assertTrue(
            AgyTitlePolicy.shouldAutoTitleOnSend(
                currentTitle = "New Chat",
                isKnownDaemonCascade = false,
                existsInSavedConversations = false,
                knownStepCount = 0,
                hasCustomTitleMarker = false,
                conversationHasCustomFlag = false,
                hasLoadedMessages = false
            )
        )
    }

    // ---- FIX 4: Heavy trajectory paging & zero stepCount preservation ----

    @Test
    fun `trajectory planner builds bounded tail page for 756 steps and handles mismatch without full fallback`() {
        val page756 = AgyTrajectoryPagePlanner.planInitialPage(
            totalSteps = 756,
            tail = 120,
            minOlderSteps = 40,
            pageEndSlack = 100_000,
            isExistingChat = true
        )
        assertNotNull(page756)
        assertEquals(636, page756!!.startIndex)
        assertEquals(100_756, page756.endIndexExclusive)

        // Server total grows or page stops short of tail -> recompute bounded slice, never null/0
        assertTrue(AgyTrajectoryPagePlanner.isPageMissingTail(serverTotal = 810, lastReturnedIndex = 755))
        val corrected = AgyTrajectoryPagePlanner.recomputeOnMismatch(
            serverTotal = 810,
            tail = 120,
            pageEndSlack = 100_000
        )
        assertEquals(690, corrected.startIndex)
        assertEquals(100_810, corrected.endIndexExclusive)

        // Existing chat with unknown 0 total sends bounded probe, not unbounded request
        val unknownExisting = AgyTrajectoryPagePlanner.planInitialPage(
            totalSteps = 0,
            tail = 120,
            minOlderSteps = 40,
            pageEndSlack = 100_000,
            isExistingChat = true
        )
        assertNotNull(unknownExisting)
        assertEquals(0, unknownExisting!!.startIndex)
        assertEquals(120, unknownExisting.endIndexExclusive)

        // Only brand-new unsaved chat returns null
        val brandNew = AgyTrajectoryPagePlanner.planInitialPage(
            totalSteps = 0,
            tail = 120,
            minOlderSteps = 40,
            pageEndSlack = 100_000,
            isExistingChat = false
        )
        assertNull(brandNew)

        // Known nonzero stepCount is not cleared by 0 summary
        assertEquals(756, AgyTrajectoryPagePlanner.resolveStepCount(lastKnownNonZero = 756, incomingCount = 0))
        assertEquals(780, AgyTrajectoryPagePlanner.resolveStepCount(lastKnownNonZero = 756, incomingCount = 780))
    }
}
