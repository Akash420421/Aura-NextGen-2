package com.example.gemini.data.voice

import android.util.Log
import com.example.gemini.data.live.DeviceControlHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Validates and converts Gemini JSON intent payloads or structured Live API tool calls
 * into sanitized [VoiceIntent] instances. Rejects malformed JSON without crashing.
 */
object IntentParser {
    private const val TAG = "IntentParser"

    fun parseJson(rawJson: String, rawUtterance: String = ""): VoiceIntent? {
        val cleaned = extractJsonObjectText(rawJson) ?: return null
        return runCatching {
            val obj = JSONObject(cleaned)
            val action = obj.optString("action", VoiceIntent.ACTION_OTHER)
                .trim()
                .lowercase(Locale.ROOT)
            if (action !in VoiceIntent.ALLOWED_ACTIONS) {
                Log.w(TAG, "Rejected non-whitelisted action from JSON: '$action'")
                return null
            }

            val paramsObj = obj.optJSONObject("parameters") ?: JSONObject()
            val indexes = mutableListOf<Int>()
            val idxArr: JSONArray? = paramsObj.optJSONArray("image_indexes")
            if (idxArr != null) {
                for (i in 0 until idxArr.length()) {
                    val v = idxArr.optInt(i, -1)
                    if (v in 1..10) indexes.add(v)
                }
            }

            val volPct = if (paramsObj.has("volume_percent") && !paramsObj.isNull("volume_percent")) {
                DeviceControlHelper.parsePercentageAny(paramsObj.opt("volume_percent"))
            } else null

            val muteVal = if (paramsObj.has("mute") && !paramsObj.isNull("mute")) {
                DeviceControlHelper.parseBooleanAny(paramsObj.opt("mute"))
            } else null

            val relVal = paramsObj.optString("relative", "").takeIf { it.isNotBlank() && it != "null" }
            val volAction = when {
                muteVal == true -> "mute"
                muteVal == false -> "unmute"
                volPct != null -> "set"
                relVal.equals("up", ignoreCase = true) -> "increase"
                relVal.equals("down", ignoreCase = true) -> "decrease"
                else -> null
            }

            VoiceIntent(
                action = action,
                parameters = VoiceIntentParams(
                    intensity = paramsObj.optString("intensity", "").takeIf { it.isNotBlank() && it != "null" },
                    repeatCount = paramsObj.optInt("repeat_count", 1),
                    imageIndexes = indexes,
                    contactName = paramsObj.optString("contact_name", "").takeIf { it.isNotBlank() && it != "null" },
                    volumePercent = volPct,
                    relative = relVal,
                    mute = muteVal,
                    volumeAction = volAction,
                    pagerBehavior = paramsObj.optBoolean("pager_behavior", false)
                ),
                confidence = obj.optDouble("confidence", 0.0).toFloat(),
                languageDetected = obj.optString("language_detected", "hinglish"),
                rawUtterance = rawUtterance,
                source = "gemini_json"
            ).sanitized()
        }.onFailure { err ->
            Log.w(TAG, "Malformed intent JSON ignored cleanly: ${err.message}")
        }.getOrNull()
    }

    private fun extractJsonObjectText(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return trimmed.substring(start, end + 1)
    }
}
