package com.example.gemini.data.voice

/**
 * Gates deterministic command execution on intent confidence:
 * - confidence > 0.75 -> Execute immediately
 * - 0.50 <= confidence <= 0.75 -> Ask concise Hinglish clarification
 * - confidence < 0.50 -> Ignore silently
 */
object ConfidenceGate {

    const val EXECUTE_THRESHOLD = 0.75f
    const val CLARIFY_THRESHOLD = 0.50f

    sealed class Decision {
        data class Execute(val intent: VoiceIntent) : Decision()
        data class Clarify(val question: String, val intent: VoiceIntent) : Decision()
        data class Ignore(val reason: String) : Decision()
    }

    fun evaluate(rawIntent: VoiceIntent): Decision {
        val intent = rawIntent.sanitized()
        if (intent.action == VoiceIntent.ACTION_OTHER) {
            return Decision.Ignore("Action is 'other'")
        }
        return when {
            intent.confidence > EXECUTE_THRESHOLD -> Decision.Execute(intent)
            intent.confidence >= CLARIFY_THRESHOLD -> Decision.Clarify(
                question = buildClarificationQuestion(intent),
                intent = intent
            )
            else -> Decision.Ignore("Confidence ${intent.confidence} below $CLARIFY_THRESHOLD")
        }
    }

    fun buildClarificationQuestion(intent: VoiceIntent): String {
        return when (intent.action) {
            VoiceIntent.ACTION_SCROLL_UP -> if (intent.parameters.pagerBehavior) {
                "Kya aap pichli reel/video par jaana chah rahe the?"
            } else {
                "Kya aap scroll up bolna chah rahe the?"
            }
            VoiceIntent.ACTION_SCROLL_DOWN -> if (intent.parameters.pagerBehavior) {
                "Kya aap agli reel/video par jaana chah rahe the?"
            } else {
                "Kya aap scroll down bolna chah rahe the?"
            }
            VoiceIntent.ACTION_SET_VOLUME -> {
                val p = intent.parameters
                when {
                    p.mute == true || p.volumeAction == "mute" -> "Kya aap volume mute karna chahte hain?"
                    p.volumePercent != null -> "Kya aap volume ${p.volumePercent}% par set karna chahte hain?"
                    p.relative == "up" -> "Kya aap volume badhana chahte hain?"
                    p.relative == "down" -> "Kya aap volume kam karna chahte hain?"
                    else -> "Kya aap volume change karna chahte hain — badhaoon ya kam karoon?"
                }
            }
            VoiceIntent.ACTION_SEND_WHATSAPP_IMAGES -> "Kya aap WhatsApp par photos bhejna chahte hain?"
            else -> "Kya aap ye command dubara clear bol sakte hain?"
        }
    }
}
