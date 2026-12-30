package com.example.gemini.ui.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared live state for Aura's Visual Explainer overlay.
 * Controlled by Voice tool `visual_explain` and by direct touch gestures on the glass card.
 */
object VisualExplainerState {
    private val nextId = AtomicLong(0L)
    private val _deck = MutableStateFlow<VisualExplainerModels.Deck?>(null)
    val deck: StateFlow<VisualExplainerModels.Deck?> = _deck.asStateFlow()

    fun show(
        title: String,
        subtitle: String,
        modeRaw: String?,
        steps: List<Map<String, Any?>>,
        leftHeader: String = "Option A",
        rightHeader: String = "Option B"
    ): VisualExplainerModels.Deck? {
        val parsed = VisualExplainerModels.parseDeckFromMaps(
            id = nextId.incrementAndGet(),
            title = title,
            subtitle = subtitle,
            modeRaw = modeRaw,
            rawSteps = steps,
            leftHeader = leftHeader,
            rightHeader = rightHeader
        ) ?: return null
        _deck.value = parsed
        return parsed
    }

    fun step(delta: Int): VisualExplainerModels.Deck? {
        val cur = _deck.value ?: return null
        if (cur.steps.isEmpty()) return cur
        val idx = (cur.activeIndex + delta).coerceIn(0, cur.steps.lastIndex)
        return cur.copy(activeIndex = idx, answerRevealed = false).also { _deck.value = it }
    }

    fun jumpTo(indexZeroBased: Int): VisualExplainerModels.Deck? {
        val cur = _deck.value ?: return null
        if (cur.steps.isEmpty()) return cur
        val idx = indexZeroBased.coerceIn(0, cur.steps.lastIndex)
        return cur.copy(activeIndex = idx, answerRevealed = false).also { _deck.value = it }
    }

    fun toggleAnswer(): VisualExplainerModels.Deck? {
        val cur = _deck.value ?: return null
        return cur.copy(answerRevealed = !cur.answerRevealed).also { _deck.value = it }
    }

    fun setPassThrough(passThrough: Boolean): VisualExplainerModels.Deck? {
        val cur = _deck.value ?: return null
        return cur.copy(passThrough = passThrough).also { _deck.value = it }
    }

    fun dismiss() {
        _deck.value = null
    }
}
