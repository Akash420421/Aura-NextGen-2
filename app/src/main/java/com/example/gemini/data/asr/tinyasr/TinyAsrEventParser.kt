package com.example.gemini.data.asr.tinyasr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Lenient JSON tree parser shared by the streaming event accumulator and the model manifest
 * resolver. Kept on kotlinx.serialization (pure JVM) instead of `org.json` so the logic is
 * unit-testable on a plain JVM where Android's org.json is stubbed out.
 */
private val TinyJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

/**
 * Pure-Kotlin, JVM-testable accumulator & event parser for TinyASR JSON event arrays:
 * - `commit`: appends final `words`
 * - `partial`: replaces transient `open` + `tail` words
 * - `replace`: replaces all committed words with full-context text
 * - `eou`: records latest end-of-utterance probability (`p`)
 */
class TinyAsrEventParser {
    private val committedWords = mutableListOf<String>()
    private var partialWords = emptyList<String>()

    var lastEouProbability: Float? = null
        private set

    fun reset() {
        committedWords.clear()
        partialWords = emptyList()
        lastEouProbability = null
    }

    /**
     * Parses a JSON array string returned by `tinyasr_session_push` or `tinyasr_session_finish`
     * and returns the current combined transcript.
     */
    fun applyEventsJson(json: String?): String {
        val clean = json?.trim().orEmpty()
        if (clean.isEmpty() || clean == "[]") return fullText()
        runCatching {
            val arr = TinyJson.parseToJsonElement(clean) as? JsonArray ?: return@runCatching
            for (element in arr) {
                val obj = element as? JsonObject ?: continue
                applyEvent(obj)
            }
        }
        return fullText()
    }

    private fun applyEvent(obj: JsonObject) {
        when (obj.string("type", "").lowercase()) {
            "commit" -> {
                val words = extractWordTexts(obj["words"] as? JsonArray)
                if (words.isNotEmpty()) {
                    committedWords.addAll(words)
                }
                partialWords = emptyList()
            }
            "partial" -> {
                val open = extractWordTexts(obj["open"] as? JsonArray)
                val tail = extractWordTexts(obj["tail"] as? JsonArray)
                partialWords = open + tail
            }
            "replace" -> {
                val words = extractWordTexts(obj["words"] as? JsonArray)
                committedWords.clear()
                committedWords.addAll(words)
                partialWords = emptyList()
            }
            "eou" -> {
                val p = (obj["p"] as? JsonPrimitive)?.doubleOrNull
                if (p != null) {
                    lastEouProbability = p.toFloat()
                }
            }
        }
    }

    private fun extractWordTexts(arr: JsonArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.size)
        for (item in arr) {
            val txt = when (item) {
                is JsonObject -> item.string("text", "")
                is JsonPrimitive -> item.contentOrNull.orEmpty()
                else -> ""
            }.trim()
            if (txt.isNotEmpty()) out.add(txt)
        }
        return out
    }

    private fun JsonObject.string(key: String, default: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull ?: default

    fun fullText(): String =
        (committedWords + partialWords).joinToString(" ").replace(Regex("\\s+"), " ").trim()

    companion object {
        /**
         * Converts little-endian PCM16 mono bytes into normalized float samples in `[-1f, 1f]`.
         */
        fun pcm16LeToFloat(pcm: ByteArray, offset: Int = 0, byteCount: Int = pcm.size - offset): FloatArray {
            val safeOffset = offset.coerceAtLeast(0)
            val safeBytes = byteCount.coerceIn(0, (pcm.size - safeOffset).coerceAtLeast(0))
            val sampleCount = safeBytes / 2
            val out = FloatArray(sampleCount)
            for (i in 0 until sampleCount) {
                val idx = safeOffset + i * 2
                val lo = pcm[idx].toInt() and 0xFF
                val hi = pcm[idx + 1].toInt()
                val s = ((hi shl 8) or lo).toShort()
                out[i] = (s / 32768.0f).coerceIn(-1.0f, 1.0f)
            }
            return out
        }

        /**
         * Resolves matching model download URLs from TelegramMessenger/TinyASR `models.json`
         * for `languageCode` (e.g. `"hi"`) and `"silero-vad"` with `version <= maxVersion`.
         */
        fun resolveModelUrls(
            modelsJson: String,
            languageCode: String,
            maxVersion: Int
        ): Pair<String, String>? {
            val arr = runCatching {
                TinyJson.parseToJsonElement(modelsJson) as? JsonArray
            }.getOrNull() ?: return null
            var bestAsrUrl: String? = null
            var bestAsrVer = -1
            var bestVadUrl: String? = null
            var bestVadVer = -1
            val targetLang = languageCode.trim().lowercase()

            for (element in arr) {
                val obj = element as? JsonObject ?: continue
                val version = (obj["version"] as? JsonPrimitive)?.intOrNull ?: Int.MAX_VALUE
                if (maxVersion > 0 && version > maxVersion) continue
                val url = (obj["model"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (url.isEmpty()) continue
                val langsArr = obj["languages"] as? JsonArray ?: continue
                val langs = mutableSetOf<String>()
                for (langEl in langsArr) {
                    val lang = (langEl as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                    if (!lang.isNullOrEmpty()) langs.add(lang)
                }
                if (targetLang in langs && version >= bestAsrVer) {
                    bestAsrVer = version
                    bestAsrUrl = url
                }
                if ("silero-vad" in langs && version >= bestVadVer) {
                    bestVadVer = version
                    bestVadUrl = url
                }
            }
            return if (!bestAsrUrl.isNullOrBlank() && !bestVadUrl.isNullOrBlank()) {
                bestAsrUrl to bestVadUrl
            } else {
                null
            }
        }
    }
}
