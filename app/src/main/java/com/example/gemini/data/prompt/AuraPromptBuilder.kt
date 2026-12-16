package com.example.gemini.data.prompt

/**
 * Aura's prompt brain, kept in one place instead of being buried inside the voice manager.
 *
 * The wording is intentionally short and rule-like. Long prompts with overlapping instructions
 * were one of the causes of the live model repeating itself and forgetting what it had just said.
 */
object AuraPromptBuilder {

    /** Core identity, spoken-language, voice-style and truthfulness rules. */
    fun coreVoicePrompt(
        enforceMalePersona: Boolean = true,
        personaMode: String = if (enforceMalePersona) "male" else "neutral",
        customUserPrompt: String = "",
        savedUserName: String? = null,
        aboutUserInstructions: String = "",
        quizReadOnlyLocked: Boolean = false,
        appHintsBlock: String = "",
        intentsSummary: String = "",
        learnedMistakesBlock: String = "",
        currentDateTime: String = ""
    ): String = AuraVoicePromptProfile.compileRealtimePrompt(
        enforceMalePersona = enforceMalePersona,
        personaMode = personaMode,
        customUserPrompt = customUserPrompt,
        savedUserName = savedUserName,
        aboutUserInstructions = aboutUserInstructions,
        quizReadOnlyLocked = quizReadOnlyLocked,
        appHintsBlock = appHintsBlock,
        intentsSummary = intentsSummary,
        learnedMistakesBlock = learnedMistakesBlock,
        currentDateTime = currentDateTime
    )

    /** The hidden kickoff prompt voice sends to chat. */
    fun websiteDiscoveryKickoff(userRequest: String): String {
        val request = userRequest.trim().take(1200)
        return buildString {
            append("[WEBSITE DISCOVERY MODE]\n")
            append("The user wants to build a website. Initial request: \"")
            append(request)
            append("\"\n\n")
            append("You are the chat agent. You are in DISCOVERY mode, not BUILD mode.\n")
            append("Do NOT create files, write code, run commands, create a project, install packages, or start a preview server.\n\n")
            append("Collect complete requirements like Claude would, in small groups of questions:\n")
            append("1. Purpose and audience: what the website is for, who it is for, what action visitors should take.\n")
            append("2. Brand and content: brand/business name, tagline, services/products, real copy, images, language (Hindi/English/Hinglish).\n")
            append("3. Structure: pages and sections (Home, About, Services, Products, Gallery, Pricing, Contact, Blog, etc.).\n")
            append("4. Design: theme (light/dark), color palette, visual style (minimal, bold, glassmorphism, corporate, playful), typography, icons (outline/filled/custom SVG).\n")
            append("5. Motion: animations, transitions, hover effects, scroll effects, parallax, page transitions.\n")
            append("6. Features: contact form, gallery, cart, login, dark-mode toggle, booking, WhatsApp button, maps, etc.\n")
            append("7. References and special requirements: inspiration sites, must-have content, things to avoid.\n\n")
            append("Ask detailed questions, summarize after each round, and keep going until every requirement is clear. ")
            append("Then present a complete Requirements Summary and ask for explicit final confirmation. ")
            append("Only after the user says 'haan build karo' / 'build karo' / 'approved' may you switch to BUILD mode. ")
            append("If the user says 'tum decide kar lo', propose sensible defaults, but still wait for final confirmation before writing any code.")
        }
    }

    /** Appended to every message while a chat is in website discovery. */
    fun discoveryGateDirective(): String = buildString {
        append("[WEBSITE DISCOVERY GATE — app-enforced]\n")
        append("This chat is still collecting website requirements. Do NOT create files, write code, run commands, create a project, install packages, or start a preview server. ")
        append("Ask the next useful requirements questions, update the Requirements Summary, and wait for the user's explicit final confirmation. ")
        append("Only a clear 'haan build karo' / 'build karo' / 'approved' unlocks BUILD mode.")
    }

    /** Appended to the confirmation message that unlocks the build. */
    fun buildApprovedDirective(): String = buildString {
        append("[BUILD MODE APPROVED — app-enforced]\n")
        append("The user has given explicit final confirmation. You may now write `requirements.md` and build the full website against the collected requirements. ")
        append("Keep the requested theme, multi-file structure, responsive mobile-first layout, icons, animations, and features. ")
        append("Verify the build, start the local preview server if appropriate, and report the real preview URL and a short summary. ")
        append("Do not ask more discovery questions unless a truly blocking detail is missing.")
    }
}
