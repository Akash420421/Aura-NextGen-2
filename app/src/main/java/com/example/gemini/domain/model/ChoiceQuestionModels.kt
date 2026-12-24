package com.example.gemini.domain.model

import exa.language_server_pb.AskQuestionEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.UUID

@Serializable
data class ChoiceOption(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val description: String? = null,
    val icon: String? = null,
    val isCustomInput: Boolean = false,
    val nestedQuestions: List<ChoiceQuestion> = emptyList()
)

@Serializable
data class ChoiceQuestion(
    val id: String = UUID.randomUUID().toString(),
    val prompt: String,
    val description: String? = null,
    val isMultiSelect: Boolean = false,
    val options: List<ChoiceOption> = emptyList(),
    val allowCustomAnswer: Boolean = true
)

@Serializable
data class ChoiceQuestionnaire(
    val title: String = "Clarification & Options",
    val description: String? = null,
    val questions: List<ChoiceQuestion> = emptyList(),
    val allowCustomNote: Boolean = true
) {
    companion object {
        private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * Constructs a ChoiceQuestionnaire directly from typed Wire Protobuf AskQuestionEntry objects.
         */
        fun fromProto(title: String, questions: List<AskQuestionEntry>, description: String? = null): ChoiceQuestionnaire {
            return ChoiceQuestionnaire(
                title = title.ifBlank { "Clarification & Options" },
                description = description,
                questions = questions.mapIndexed { idx, q ->
                    ChoiceQuestion(
                        id = (idx + 1).toString(),
                        prompt = q.question,
                        isMultiSelect = q.is_multi_select,
                        options = q.options.mapIndexed { optIdx, opt ->
                            ChoiceOption(
                                id = opt.id.ifBlank { (optIdx + 1).toString() },
                                label = opt.text
                            )
                        }
                    )
                }
            )
        }

        /**
         * Fallback parser when an `ask_question` step carries JSON arguments instead of typed proto entries.
         */
        fun fromJson(title: String, rawJson: String, description: String? = null): ChoiceQuestionnaire? {
            val trimmed = rawJson.trim()
            if (trimmed.isBlank()) return null
            return runCatching {
                val root = lenientJson.parseToJsonElement(trimmed)
                val questionsArr: JsonArray = when {
                    root is JsonArray -> root
                    root is JsonObject -> root["questions"]?.jsonArray
                        ?: root["ask_question"]?.jsonObject?.get("questions")?.jsonArray
                        ?: return null
                    else -> return null
                }
                val parsedQuestions = questionsArr.mapIndexedNotNull { idx, elem ->
                    val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
                    val prompt = (obj["question"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["prompt"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["text"] as? JsonPrimitive)?.contentOrNull
                        ?: return@mapIndexedNotNull null
                    if (prompt.isBlank()) return@mapIndexedNotNull null
                    val isMulti = (obj["is_multi_select"] as? JsonPrimitive)?.booleanOrNull
                        ?: (obj["isMultiSelect"] as? JsonPrimitive)?.booleanOrNull
                        ?: (obj["multiSelect"] as? JsonPrimitive)?.booleanOrNull
                        ?: false
                    val allowCustom = (obj["allow_custom_answer"] as? JsonPrimitive)?.booleanOrNull
                        ?: (obj["allowCustomAnswer"] as? JsonPrimitive)?.booleanOrNull
                        ?: true
                    val qDesc = (obj["description"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["header"] as? JsonPrimitive)?.contentOrNull
                    val rawOptions = obj["options"] as? JsonArray ?: JsonArray(emptyList())
                    val options = rawOptions.mapIndexedNotNull { optIdx, optElem ->
                        when (optElem) {
                            is JsonPrimitive -> optElem.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                                ChoiceOption(id = (optIdx + 1).toString(), label = it)
                            }
                            is JsonObject -> {
                                val label = (optElem["text"] as? JsonPrimitive)?.contentOrNull
                                    ?: (optElem["label"] as? JsonPrimitive)?.contentOrNull
                                    ?: return@mapIndexedNotNull null
                                if (label.isBlank()) return@mapIndexedNotNull null
                                ChoiceOption(
                                    id = (optElem["id"] as? JsonPrimitive)?.contentOrNull?.ifBlank { (optIdx + 1).toString() }
                                        ?: (optIdx + 1).toString(),
                                    label = label,
                                    description = (optElem["description"] as? JsonPrimitive)?.contentOrNull
                                )
                            }
                            else -> null
                        }
                    }
                    ChoiceQuestion(
                        id = (idx + 1).toString(),
                        prompt = prompt,
                        description = qDesc,
                        isMultiSelect = isMulti,
                        options = options,
                        allowCustomAnswer = allowCustom
                    )
                }
                if (parsedQuestions.isEmpty()) null
                else ChoiceQuestionnaire(
                    title = title.ifBlank { "Clarification & Options" },
                    description = description,
                    questions = parsedQuestions
                )
            }.getOrNull()
        }
    }
}
