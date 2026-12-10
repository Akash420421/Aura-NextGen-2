package com.example.gemini.domain.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Normalizes verbose daemon/HTTP/JSON/MCP error payloads into short, readable user messages
 * while preserving raw traces strictly inside [technicalDetails] for optional opt-in expansion.
 */
object ErrorMessageHumanizer {

    data class HumanizedError(
        val title: String,
        val summary: String,
        val technicalDetails: String
    )

    private val RETRY_DELAY_REGEX = Regex(
        """(?i)(?:retry\s+(?:in|after)|quotaResetDelay|reset\s+in)["':\s=]*([0-9]+(?:\.[0-9]+)?\s*(?:s|sec|seconds|ms|m|min|minutes|h|hours)|[0-9]+[smhd])"""
    )
    private val STACK_MARKER_REGEX = Regex(
        """(?m)^\s*(?:at\s+[\w.$<>]+\(|Caused by:|Wraps:|Traceback \(most recent|Error:\s|npm ERR!|node:internal|file:///|stack trace:)"""
    )

    fun humanize(
        rawTitle: String = "",
        userMessage: String = "",
        shortError: String = "",
        fullError: String = "",
        errorCode: Int? = null,
        rawJson: String = ""
    ): HumanizedError {
        val combined = listOf(rawTitle, userMessage, shortError, fullError, rawJson)
            .filter { it.isNotBlank() }
            .joinToString("\n")
        val lower = combined.lowercase()

        val extractedJsonMessage = extractNestedJsonMessage(rawJson)
            ?: extractNestedJsonMessage(shortError)
            ?: extractNestedJsonMessage(userMessage)
            ?: extractNestedJsonMessage(fullError)

        val retryHint = RETRY_DELAY_REGEX.find(combined)?.groupValues?.getOrNull(1)?.trim()

        val isQuota = errorCode == 429 ||
            errorCode == 402 ||
            lower.contains("payment required") ||
            lower.contains("resource_exhausted") ||
            lower.contains("model_capacity_exhausted") ||
            lower.contains("too many requests") ||
            lower.contains("rate limit") ||
            lower.contains("quota") ||
            lower.contains("credit")

        val isMissingInstructionFile = lower.contains("gemini.md") && lower.contains("no such file") ||
            lower.contains("stat ") && lower.contains("no such file or directory")

        val isInvalidArgs = lower.contains("invalid_args") ||
            lower.contains("invalid arguments") ||
            lower.contains("schema validation failed")

        val isFileFetch = lower.contains("file://") &&
            (lower.contains("fetch") || lower.contains("failed") || lower.contains("enoent") || lower.contains("no such file"))

        val isMcpRuntime = lower.contains("npx") ||
            lower.contains("mcp") && (lower.contains("enoent") || lower.contains("command not found") || lower.contains("spawn") || lower.contains("exited") || lower.contains("closed"))

        val isInvalidCredentials = lower.contains("invalid credentials") ||
            lower.contains("invalid_api_key") ||
            lower.contains("invalid api key") ||
            lower.contains("incorrect api key")

        val isAuth = isInvalidCredentials ||
            errorCode == 401 || errorCode == 403 ||
            lower.contains("authentication") ||
            lower.contains("unauthorized") ||
            lower.contains("unauthenticated") ||
            lower.contains("not signed in") ||
            lower.contains("sign-in required")

        val isNetwork = lower.contains("econnrefused") ||
            lower.contains("connection refused") ||
            lower.contains("failed to connect") ||
            lower.contains("timed out") ||
            lower.contains("timeout") ||
            lower.contains("enotfound") ||
            lower.contains("network error") ||
            lower.contains("unreachable")

        val cleanTitle = when {
            isQuota -> "Usage Limit Reached"
            isInvalidCredentials -> "Provider Key Rejected"
            isAuth -> "Sign-in Required"
            isMcpRuntime -> "Plugin Connection Issue"
            isNetwork -> "Connection Issue"
            isMissingInstructionFile || isFileFetch -> "File Not Found"
            isInvalidArgs -> "Tool Input Issue"
            rawTitle.isBlank() || rawTitle.equals("Execution Notice", ignoreCase = true) || rawTitle.length > 52 -> "Something went wrong"
            else -> rawTitle.trim()
        }

        val cleanSummary = when {
            isQuota -> if (!retryHint.isNullOrBlank()) {
                "Rate or quota limit reached. Try again in $retryHint, or switch to another model."
            } else {
                "This model is temporarily busy or out of quota. Wait a moment or switch to another model."
            }
            isInvalidCredentials -> "Your API credentials were rejected. Check or update the key in Settings → API key (or Providers)."
            isAuth -> "Your session expired or needs sign-in. Reconnect your account in Settings."
            isMcpRuntime -> "Could not start this MCP tool server (missing runtime package or command). Check setup or disable it."
            isNetwork -> "Could not reach the server right now. Check your connection or retry in a moment."
            isMissingInstructionFile -> "An optional local instruction file was not found on disk."
            isFileFetch -> "The referenced local file could not be read or no longer exists."
            isInvalidArgs -> "A tool call received incomplete parameters and could not run."
            else -> sanitizeSummaryCandidate(extractedJsonMessage ?: userMessage.ifBlank { shortError }, cleanTitle)
        }

        val details = buildString {
            if (fullError.isNotBlank()) appendLine(fullError.trim())
            if (rawJson.isNotBlank() && rawJson != fullError) appendLine(rawJson.trim())
            if (shortError.isNotBlank() && isTechnicalBlob(shortError) && !fullError.contains(shortError)) {
                appendLine(shortError.trim())
            }
        }.trim()

        return HumanizedError(
            title = cleanTitle,
            summary = cleanSummary,
            technicalDetails = details
        )
    }

    fun humanizeMcpError(rawError: String?): Pair<String, Boolean> {
        val raw = rawError?.trim().orEmpty()
        if (raw.isBlank()) return "" to false
        val humanized = humanize(
            rawTitle = "Connection Issue",
            shortError = raw,
            fullError = raw
        )
        val hasVerboseTrace = raw.lines().size > 2 || raw.length > 140 || isTechnicalBlob(raw)
        return humanized.summary to hasVerboseTrace
    }

    private fun extractNestedJsonMessage(candidate: String): String? {
        val trimmed = candidate.trim()
        if (trimmed.isBlank()) return null
        val jsonStart = trimmed.indexOf('{')
        val jsonEnd = trimmed.lastIndexOf('}')
        if (jsonStart < 0 || jsonEnd <= jsonStart) return null
        return runCatching {
            val obj = Json.parseToJsonElement(trimmed.substring(jsonStart, jsonEnd + 1)).jsonObject
            val nested = obj["error"] as? JsonObject
            fun pick(o: JsonObject?, key: String): String? =
                runCatching { o?.get(key)?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } }.getOrNull()
            listOfNotNull(
                pick(nested, "message"),
                pick(obj, "userErrorMessage"),
                pick(obj, "userMessage"),
                pick(obj, "shortError"),
                pick(obj, "message")
            ).firstOrNull { !it.trimStart().startsWith("{") }
        }.getOrNull()
    }

    private fun isTechnicalBlob(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.startsWith("{") ||
            trimmed.startsWith("[") ||
            STACK_MARKER_REGEX.containsMatchIn(trimmed) ||
            trimmed.contains("node_modules", ignoreCase = true) ||
            trimmed.contains("Exception:", ignoreCase = false)
    }

    private fun sanitizeSummaryCandidate(raw: String, cleanTitle: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return cleanTitle
        val cleanedLines = trimmed.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .takeWhile { !STACK_MARKER_REGEX.containsMatchIn(it) && !it.startsWith("{") && !it.startsWith("at ") }
        val firstReadable = cleanedLines.joinToString(" ")
            .replace(Regex("""\s+"""), " ")
            .replace(Regex("""/data/(?:user/\d+|data)/[^\s:]+"""), "<local-path>")
            .trim()
        return when {
            firstReadable.isBlank() || firstReadable.startsWith("{") -> "The request could not be completed. Tap View Details if needed."
            firstReadable.length > 220 -> firstReadable.take(217).trimEnd() + "..."
            else -> firstReadable
        }
    }
}
