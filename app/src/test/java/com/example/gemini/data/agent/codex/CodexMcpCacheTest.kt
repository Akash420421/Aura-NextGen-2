package com.example.gemini.data.agent.codex

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexMcpCacheTest {

    @Test
    fun snapshotRoundTripPreservesConfigStatusErrorAndToolCount() {
        val servers = listOf(
            CodexMcpServer(
                name = "lightpanda",
                config = buildJsonObject { put("url", "http://127.0.0.1:49322/lightpanda") },
                status = "connected",
                error = null,
                toolCount = 9
            ),
            CodexMcpServer(
                name = "notes",
                config = buildJsonObject { put("command", "node") },
                status = "failed",
                error = "timeout",
                toolCount = 0
            )
        )

        val encoded = CodexMcpCache.encodeSnapshot(servers)
        val decoded = CodexMcpCache.decodeSnapshot(encoded)

        assertEquals(servers.size, decoded.size)
        assertEquals("lightpanda", decoded[0].name)
        assertEquals("connected", decoded[0].status)
        assertEquals(9, decoded[0].toolCount)
        assertEquals("timeout", decoded[1].error)
    }

    @Test
    fun decodeHandlesMalformedOrBlankGracefully() {
        assertTrue(CodexMcpCache.decodeSnapshot(null).isEmpty())
        assertTrue(CodexMcpCache.decodeSnapshot("").isEmpty())
        assertTrue(CodexMcpCache.decodeSnapshot("{not an array").isEmpty())
    }

    @Test
    fun mergeConfigWithPreviousRetainsCachedStatusWithoutResettingToZero() {
        val cached = listOf(
            CodexMcpServer("jarvis_mcp", JsonObject(emptyMap()), status = "connected", error = null, toolCount = 12),
            CodexMcpServer("lightpanda", JsonObject(emptyMap()), status = "connected", error = null, toolCount = 6)
        )
        val cfgObj = buildJsonObject {
            put("jarvis_mcp", buildJsonObject { put("url", "http://127.0.0.1:49321/mcp") })
            put("lightpanda", buildJsonObject { put("url", "http://127.0.0.1:49322/lightpanda") })
            put("github", buildJsonObject { put("url", "https://example.com") })
        }

        val immediate = CodexMcpCache.mergeConfigWithPrevious(cfgObj, cached)
        assertEquals(listOf("github", "jarvis_mcp", "lightpanda"), immediate.map { it.name })
        assertEquals("connected", immediate[1].status)
        assertEquals(12, immediate[1].toolCount)
        assertEquals(null, immediate[0].status)
    }

    @Test
    fun mergeLiveStatusUpdatesStatusAndToolCount() {
        val base = listOf(
            CodexMcpServer("github", JsonObject(emptyMap()), status = null, error = null, toolCount = 0)
        )
        val liveData = listOf(
            buildJsonObject {
                put("name", "github")
                put("runtimeStatus", "connected")
                put("tools", buildJsonObject {
                    put("search_code", JsonObject(emptyMap()))
                    put("get_issue", JsonObject(emptyMap()))
                })
            }
        )

        val merged = CodexMcpCache.mergeLiveStatus(base, liveData)
        assertEquals("connected", merged[0].status)
        assertEquals(2, merged[0].toolCount)
        assertEquals(null, merged[0].error)
    }
}
