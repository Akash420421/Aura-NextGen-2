package com.example.gemini.ui.voice

import java.util.Locale

/**
 * Pure Kotlin (JVM-testable) models and parser for Aura's Visual Explainer.
 * Supports 6 interactive modes (Concept Cards, Animated Step Flow, Compare Table,
 * Key Facts, Live Screen Tour synced to AuraInkOverlay, and Quiz Check).
 */
object VisualExplainerModels {

    enum class Mode(val key: String, val label: String) {
        CONCEPT_CARDS("concept_cards", "Concept"),
        STEP_FLOW("step_flow", "Flow"),
        COMPARE_TABLE("compare_table", "Compare"),
        KEY_FACTS("key_facts", "Key Facts"),
        SCREEN_TOUR("screen_tour", "Screen Tour"),
        QUIZ_CHECK("quiz_check", "Quiz");

        companion object {
            fun fromRaw(raw: String?): Mode {
                val c = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
                return when {
                    c.contains("flow") || c.contains("step") || c.contains("diagram") -> STEP_FLOW
                    c.contains("compare") || c.contains("table") || c.contains("diff") -> COMPARE_TABLE
                    c.contains("fact") || c.contains("stat") || c.contains("metric") -> KEY_FACTS
                    c.contains("tour") || c.contains("screen") || c.contains("spotlight") -> SCREEN_TOUR
                    c.contains("quiz") || c.contains("check") || c.contains("qa") -> QUIZ_CHECK
                    else -> CONCEPT_CARDS
                }
            }
        }
    }

    data class StepItem(
        val badge: String,
        val title: String,
        val detail: String,
        val highlight: String = "",
        val example: String = "",
        val compareLeft: String = "",
        val compareRight: String = "",
        val quizAnswer: String = "",
        val colorName: String = "cyan",
        /** Normalized `[x1, y1, x2, y2]` in 0..1000 matching `AuraInkOverlay.drawBox`. */
        val boxNorm: List<Int>? = null,
        /** Normalized `(x, y)` arrow tail in 0..1000 matching `AuraInkOverlay.drawArrow`. */
        val arrowFromNorm: Pair<Int, Int>? = null
    )

    data class Deck(
        val id: Long,
        val title: String,
        val subtitle: String,
        val mode: Mode,
        val steps: List<StepItem>,
        val activeIndex: Int = 0,
        val answerRevealed: Boolean = false,
        val passThrough: Boolean = false,
        val leftHeader: String = "Option A",
        val rightHeader: String = "Option B"
    ) {
        val activeStep: StepItem?
            get() = steps.getOrNull(activeIndex.coerceIn(0, (steps.size - 1).coerceAtLeast(0)))

        fun counterLabel(): String = if (steps.isEmpty()) "0 / 0" else "${activeIndex + 1} / ${steps.size}"
    }

    fun parseDeckFromMaps(
        id: Long,
        title: String,
        subtitle: String,
        modeRaw: String?,
        rawSteps: List<Map<String, Any?>>,
        leftHeader: String = "Option A",
        rightHeader: String = "Option B"
    ): Deck? {
        val items = rawSteps.mapIndexedNotNull { idx, m ->
            val stTitle = (m["title"] as? String)?.trim().orEmpty()
            val detail = (m["detail"] ?: m["subtitle"] ?: m["body"] ?: m["explanation"])?.toString()?.trim().orEmpty()
            if (stTitle.isEmpty() && detail.isEmpty()) return@mapIndexedNotNull null
            val badge = (m["badge"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "${idx + 1}"
            val box = parseIntList(m["box_norm"] ?: m["box"])
                ?.takeIf { it.size == 4 }
                ?.map { it.coerceIn(0, 1000) }
            val arrowPair = parseIntList(m["arrow_from"])
                ?.takeIf { it.size == 2 }
                ?.let { it[0].coerceIn(0, 1000) to it[1].coerceIn(0, 1000) }
            StepItem(
                badge = badge.take(12),
                title = stTitle.ifEmpty { "Step ${idx + 1}" }.take(80),
                detail = detail.take(280),
                highlight = (m["highlight"] ?: m["takeaway"] ?: m["formula"])?.toString()?.trim().orEmpty().take(120),
                example = (m["example"] as? String)?.trim().orEmpty().take(180),
                compareLeft = (m["left"] ?: m["compare_left"])?.toString()?.trim().orEmpty().take(120),
                compareRight = (m["right"] ?: m["compare_right"])?.toString()?.trim().orEmpty().take(120),
                quizAnswer = (m["answer"] ?: m["quiz_answer"])?.toString()?.trim().orEmpty().take(220),
                colorName = (m["color"] as? String)?.trim().orEmpty().ifBlank { "cyan" },
                boxNorm = box,
                arrowFromNorm = arrowPair
            )
        }.take(10)

        if (items.isEmpty()) return null
        return Deck(
            id = id,
            title = title.trim().ifEmpty { "Visual Guide" }.take(64),
            subtitle = subtitle.trim().take(100),
            mode = Mode.fromRaw(modeRaw),
            steps = items,
            activeIndex = 0,
            leftHeader = leftHeader.trim().ifEmpty { "Option A" }.take(28),
            rightHeader = rightHeader.trim().ifEmpty { "Option B" }.take(28)
        )
    }

    private fun parseIntList(raw: Any?): List<Int>? = when (raw) {
        is List<*> -> raw.mapNotNull {
            when (it) {
                is Number -> it.toInt()
                is String -> it.trim().toIntOrNull()
                else -> null
            }
        }
        else -> null
    }
}
