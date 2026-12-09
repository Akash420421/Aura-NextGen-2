package com.example.gemini.data.agent.opencode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeFormParsingTest {

    @Test
    fun stringFieldWithOptionsAndCustomFalsePreservesOptionsAndRejectsFreeText() {
        val choiceField = buildJsonObject {
            put("key", "choice")
            put("title", "Pick a deployment target")
            put("type", "string")
            put("custom", false)
            put("options", buildJsonArray {
                add(buildJsonObject {
                    put("value", "staging")
                    put("label", "Staging Env")
                })
                add(buildJsonObject {
                    put("value", "prod")
                    put("label", "Production")
                })
            })
        }

        val t = OpenCodeTranscript("s1")
        t.addLocalPrompt("u1", "deploy", emptyList())
        val applied = t.apply("form.created", buildJsonObject {
            put("form", buildJsonObject {
                put("id", "f1")
                put("sessionID", "s1")
                put("title", "Confirm")
                put("fields", buildJsonArray { add(choiceField) })
            })
        })
        assertTrue(applied)

        val msgs = t.toChatMessages("conv1")
        val formTool = msgs.flatMap { it.toolCalls }.firstOrNull { it.questionnaire != null }
        assertNotNull("Expected questionnaire card for string+options form field", formTool)
        val q = formTool!!.questionnaire!!.questions.single()
        assertEquals("choice", q.id)
        assertEquals(2, q.options.size)
        assertEquals("staging", q.options[0].id)
        assertEquals("Staging Env", q.options[0].label)
        assertFalse(q.allowCustomAnswer)

        // Picking by display label resolves back to canonical value ("staging")
        val resolvedByLabel = OpenCodeTranscript.resolveFormReplyValue(choiceField, listOf("Staging Env"), "")
        assertEquals(JsonPrimitive("staging"), resolvedByLabel)

        // Custom free text when custom=false is rejected locally before 400 Invalid option
        val invalidCustom = OpenCodeTranscript.resolveFormReplyValue(choiceField, emptyList(), "hacked")
        assertNull(invalidCustom)
    }

    @Test
    fun multiselectCustomFlagRespectsActualSchemaBoolean() {
        val strictMulti = buildJsonObject {
            put("key", "features")
            put("type", "multiselect")
            put("custom", false)
            put("options", buildJsonArray {
                add(buildJsonObject { put("value", "auth"); put("label", "Auth") })
                add(buildJsonObject { put("value", "db"); put("label", "Database") })
            })
        }
        val customMulti = buildJsonObject {
            put("key", "extras")
            put("type", "multiselect")
            put("custom", true)
            put("options", buildJsonArray {
                add(JsonPrimitive("logs"))
                add(JsonPrimitive("metrics"))
            })
        }

        val t = OpenCodeTranscript("s2")
        t.addLocalPrompt("u2", "setup", emptyList())
        t.apply("form.created", buildJsonObject {
            put("form", buildJsonObject {
                put("id", "f2")
                put("sessionID", "s2")
                put("title", "Features")
                put("fields", buildJsonArray {
                    add(strictMulti)
                    add(customMulti)
                })
            })
        })
        val qs = t.toChatMessages("conv2").flatMap { it.toolCalls }.first().questionnaire!!.questions
        assertFalse("multiselect with custom=false must not allow custom answer", qs[0].allowCustomAnswer)
        assertTrue("multiselect with custom=true must allow custom answer", qs[1].allowCustomAnswer)

        val resolvedStrict = OpenCodeTranscript.resolveFormReplyValue(strictMulti, listOf("Auth"), "unwanted")
        assertEquals(JsonArray(listOf(JsonPrimitive("auth"))), resolvedStrict)

        val resolvedCustom = OpenCodeTranscript.resolveFormReplyValue(customMulti, listOf("logs"), "tracing")
        assertEquals(JsonArray(listOf(JsonPrimitive("logs"), JsonPrimitive("tracing"))), resolvedCustom)
    }

    @Test
    fun primitiveEnumAndNumericBooleanFieldsResolveCleanly() {
        val enumField = buildJsonObject {
            put("key", "mode")
            put("type", "select")
            put("custom", true)
            put("enum", buildJsonArray {
                add(JsonPrimitive("fast"))
                add(JsonPrimitive("deep"))
            })
        }
        assertEquals(JsonPrimitive("my-custom"), OpenCodeTranscript.resolveFormReplyValue(enumField, emptyList(), "my-custom"))

        val boolField = buildJsonObject { put("key", "ok"); put("type", "boolean") }
        assertEquals(JsonPrimitive(true), OpenCodeTranscript.resolveFormReplyValue(boolField, listOf("Yes"), ""))
        assertEquals(JsonPrimitive(false), OpenCodeTranscript.resolveFormReplyValue(boolField, listOf("false"), ""))

        val intField = buildJsonObject { put("key", "count"); put("type", "integer") }
        assertEquals(JsonPrimitive(42L), OpenCodeTranscript.resolveFormReplyValue(intField, emptyList(), "42"))
    }
}
