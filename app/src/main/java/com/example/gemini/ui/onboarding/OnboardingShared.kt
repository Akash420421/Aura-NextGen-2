package com.example.gemini.ui.onboarding

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Single-line heading text that deterministically shrinks between [maxFontSize] and [minFontSize]
 * via synchronous [TextMeasurer] layout before first draw, preventing wrapping or multi-frame jump
 * up to 1.3x system font scaling.
 */
@Composable
internal fun AutoShrinkSingleLineText(
    text: String,
    color: Color,
    maxFontSize: TextUnit,
    minFontSize: TextUnit,
    fontWeight: FontWeight = FontWeight.Medium,
    lineHeightMultiplier: Float = 1.15f,
    explicitLineHeight: TextUnit = TextUnit.Unspecified,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textAlign: TextAlign = TextAlign.Start,
    modifier: Modifier = Modifier,
    textModifier: Modifier = Modifier,
    measureText: String = text,
    onTextLayout: (TextLayoutResult) -> Unit = {}
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = if (textAlign == TextAlign.Center) androidx.compose.ui.Alignment.Center else androidx.compose.ui.Alignment.TopStart
    ) {
        val maxWidthPx = constraints.maxWidth
        val fittedSp = remember(measureText, maxWidthPx, density.fontScale, maxFontSize, minFontSize) {
            if (maxWidthPx == Constraints.Infinity || maxWidthPx <= 0 || measureText.isEmpty()) {
                maxFontSize.value
            } else {
                var candidate = maxFontSize.value
                val minVal = minFontSize.value
                while (candidate > minVal) {
                    val result = textMeasurer.measure(
                        text = measureText,
                        style = TextStyle(
                            fontSize = candidate.sp,
                            fontWeight = fontWeight,
                            letterSpacing = letterSpacing
                        ),
                        maxLines = 1,
                        softWrap = false
                    )
                    if (result.size.width <= maxWidthPx) break
                    candidate = (candidate - 0.5f).coerceAtLeast(minVal)
                }
                (candidate * 2f).roundToInt() / 2f
            }
        }

        val resolvedFontSize = fittedSp.sp
        val resolvedLineHeight = if (explicitLineHeight != TextUnit.Unspecified) {
            explicitLineHeight
        } else {
            (fittedSp * lineHeightMultiplier).sp
        }

        Text(
            text = text,
            modifier = textModifier,
            color = color,
            fontSize = resolvedFontSize,
            fontWeight = fontWeight,
            lineHeight = resolvedLineHeight,
            letterSpacing = letterSpacing,
            textAlign = textAlign,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            onTextLayout = onTextLayout
        )
    }
}
