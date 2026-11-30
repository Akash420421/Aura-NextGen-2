package com.example.gemini.data.router

/**
 * Deterministic outcome returned by every [VoiceAction].
 */
sealed class ActionResult {
    data class Success(
        val message: String,
        val verified: Boolean = true,
        val permissionRequired: Boolean = false,
        val data: Map<String, Any?> = emptyMap()
    ) : ActionResult()

    data class NeedsPermission(
        val permissionName: String,
        val message: String
    ) : ActionResult()

    data class NeedClarification(
        val prompt: String
    ) : ActionResult()

    data class Failure(
        val reason: String,
        val retryable: Boolean = false
    ) : ActionResult()
}
