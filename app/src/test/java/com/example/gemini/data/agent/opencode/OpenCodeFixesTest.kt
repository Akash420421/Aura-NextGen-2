package com.example.gemini.data.agent.opencode

import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ModelFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeFixesTest {

    private fun model(id: String): AiModel = AiModel(
        id = id,
        displayName = id.substringAfter('/'),
        family = ModelFamily.OTHER
    )

    @Test
    fun `isFreeZenProvider detects built-in free providers only`() {
        assertTrue(OpenCodeChatBackend.isFreeZenProvider("opencode"))
        assertTrue(OpenCodeChatBackend.isFreeZenProvider("OpenCode"))
        assertTrue(OpenCodeChatBackend.isFreeZenProvider("zen"))
        assertTrue(OpenCodeChatBackend.isFreeZenProvider("aura"))
        assertFalse(OpenCodeChatBackend.isFreeZenProvider("openrouter"))
        assertFalse(OpenCodeChatBackend.isFreeZenProvider("google"))
        assertFalse(OpenCodeChatBackend.isFreeZenProvider("anthropic"))
    }

    @Test
    fun `disconnecting providers with Free Zen off hides all free zen models`() {
        val noConnected = emptySet<String>()
        val noCustom = emptySet<String>()

        assertFalse(
            OpenCodeChatBackend.shouldIncludeCatalogModel(
                providerId = "opencode",
                isFreeModel = true,
                connectedIds = noConnected,
                customIds = noCustom,
                showBuiltinFreeZen = false
            )
        )
        assertTrue(
            OpenCodeChatBackend.shouldIncludeCatalogModel(
                providerId = "opencode",
                isFreeModel = true,
                connectedIds = noConnected,
                customIds = noCustom,
                showBuiltinFreeZen = true
            )
        )
        // Explicitly connected provider stays included even when built-in Free Zen toggle is false
        assertTrue(
            OpenCodeChatBackend.shouldIncludeCatalogModel(
                providerId = "openrouter",
                isFreeModel = false,
                connectedIds = setOf("openrouter"),
                customIds = noCustom,
                showBuiltinFreeZen = false
            )
        )
    }

    @Test
    fun `connecting a real provider auto-switches off exhausted Free Zen model`() {
        val catalog = listOf(
            model("opencode/glm-4.5-free"),
            model("google/gemini-2.5-flash"),
            model("google/gemini-2.5-pro")
        )
        val picked = OpenCodeChatBackend.pickModelAfterAccountChange(
            availableModels = catalog,
            currentSelectedId = "opencode/glm-4.5-free",
            preferredStoredModelId = "opencode/glm-4.5-free",
            activatedProviderId = "google",
            defaultModelId = "google/gemini-2.5-flash"
        )
        assertEquals("google/gemini-2.5-flash", picked)
    }

    @Test
    fun `empty catalog clears selected model and valid custom model is preserved`() {
        assertEquals(
            "",
            OpenCodeChatBackend.pickModelAfterAccountChange(
                availableModels = emptyList(),
                currentSelectedId = "opencode/glm-4.5-free",
                preferredStoredModelId = "opencode/glm-4.5-free",
                activatedProviderId = null,
                defaultModelId = null
            )
        )

        val catalog = listOf(
            model("openrouter/qwen-3"),
            model("google/gemini-2.5-flash")
        )
        val keepExisting = OpenCodeChatBackend.pickModelAfterAccountChange(
            availableModels = catalog,
            currentSelectedId = "openrouter/qwen-3",
            preferredStoredModelId = "openrouter/qwen-3",
            activatedProviderId = "google",
            defaultModelId = "google/gemini-2.5-flash"
        )
        assertNull(keepExisting)
    }

    @Test
    fun `humanizeProviderErrorMessage explains Free Zen IP pool quota clearly`() {
        val humanized = OpenCodeTranscript.humanizeProviderErrorMessage(
            "ProviderError: Free usage limit reached for opencode/minimax"
        )
        assertTrue(humanized.contains("IP/device pool"))
        assertTrue(humanized.contains("Connect your own provider"))
        assertEquals(
            "Connection timed out",
            OpenCodeTranscript.humanizeProviderErrorMessage("Connection timed out")
        )
    }
}
