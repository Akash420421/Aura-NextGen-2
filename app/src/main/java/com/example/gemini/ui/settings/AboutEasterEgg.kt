package com.example.gemini.ui.settings

import com.example.gemini.theme.AppColors
import com.example.gemini.theme.ClaudeTerracotta
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.random.Random

/** How long the gems fall, and how long the message stays after they land. */
private const val RAIN_MS = 3200L
private const val MESSAGE_MS = 2600L

private class Gem(val x: Float, val delay: Float, val speed: Float, val size: Float, val spin: Float, val color: Color)

/** Animations are off in the phone's settings (Developer options → Animator duration scale 0): no rain, only the message. */
private fun animationsOff(context: android.content.Context): Boolean = runCatching {
    android.provider.Settings.Global.getFloat(context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}.getOrDefault(false)

/**
 * The easter egg (About: tap the big icon 5 times): gems rain over the page, then a hidden message. Exists only while
 * it plays; it never takes touches except the message. [onDone] closes the overlay once the message finishes or is tapped.
 */
@Composable
internal fun GemRainEasterEgg(onDone: () -> Unit) {
    val context = LocalContext.current
    val noAnimations = remember { animationsOff(context) }
    val palette = listOf(ClaudeTerracotta, AppColors.accentPink, AppColors.accentTeal, AppColors.accentIndigo, AppColors.success, AppColors.info)
    val gems = remember {
        val r = Random(System.nanoTime())
        List(if (noAnimations) 0 else 38) {
            Gem(
                x = r.nextFloat(),
                delay = r.nextFloat() * 0.45f,
                speed = 0.75f + r.nextFloat() * 0.6f,
                size = 10f + r.nextFloat() * 14f,
                spin = (r.nextFloat() - 0.5f) * 720f,
                color = palette[r.nextInt(palette.size)]
            )
        }
    }
    // 0 → 1 over the rain
    var progress by remember { mutableFloatStateOf(0f) }
    var showMessage by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!noAnimations) {
            val start = withFrameNanos { it }
            while (progress < 1f) {
                withFrameNanos { now -> progress = ((now - start) / 1_000_000f / RAIN_MS).coerceAtMost(1f) }
                if (progress > 0.35f) showMessage = true
            }
        }
        showMessage = true
        delay(MESSAGE_MS)
        onDone()
    }

    Box(Modifier.fillMaxSize()) {
        if (gems.isNotEmpty() && progress < 1f) {
            Canvas(Modifier.fillMaxSize()) {
                val density = this.density
                gems.forEach { g ->
                    val t = ((progress - g.delay) / (1f - g.delay)).coerceIn(0f, 1f) * g.speed
                    if (t <= 0f || t > 1.1f) return@forEach
                    val s = g.size * density
                    val center = Offset(g.x * size.width, -s + t * (size.height + 2 * s))
                    // fades out at the very end
                    val alpha = (1f - ((progress - 0.85f) / 0.15f).coerceIn(0f, 1f)) * 0.9f
                    rotate(g.spin * t, center) {
                        val path = gemPath(center, s)
                        drawPath(path, g.color.copy(alpha = alpha))
                        drawPath(path, Color.White.copy(alpha = alpha * 0.45f), style = Stroke(width = 1.2f * density))
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = showMessage,
            enter = fadeIn(tween(350)) + scaleIn(tween(350), initialScale = 0.9f),
            exit = fadeOut(tween(200)),
            modifier = Modifier.align(Alignment.Center)
        ) {
            val shape = RoundedCornerShape(18.dp)
            Text(
                "You found the gem stash 💎 Thanks for building with Aura AI.",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(32.dp)
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.96f), shape)
                    .border(1.dp, ClaudeTerracotta.copy(alpha = 0.5f), shape)
                    .clickable { onDone() }
                    .padding(horizontal = 22.dp, vertical = 18.dp)
            )
        }
    }
}

/** A cut gem: a flat top, a crown and a point at the bottom, [s] wide around [c]. */
internal fun gemPath(c: Offset, s: Float): Path = Path().apply {
    val h = s * 0.5f
    moveTo(c.x - h * 0.55f, c.y - h * 0.7f)
    lineTo(c.x + h * 0.55f, c.y - h * 0.7f)
    lineTo(c.x + h, c.y - h * 0.15f)
    lineTo(c.x, c.y + h)
    lineTo(c.x - h, c.y - h * 0.15f)
    close()
}
