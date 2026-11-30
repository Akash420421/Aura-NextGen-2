package com.example.gemini.data.router

import android.content.Context
import com.example.gemini.data.voice.VoiceIntentParams

/**
 * Common contract implemented by every deterministic action executor (scroll, volume, WhatsApp images, etc.).
 */
interface VoiceAction {
    val actionName: String
    suspend fun execute(context: Context, params: VoiceIntentParams): ActionResult
}
