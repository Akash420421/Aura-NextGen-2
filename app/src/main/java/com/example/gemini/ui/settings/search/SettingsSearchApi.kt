package com.example.gemini.ui.settings.search

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import com.example.gemini.theme.ClaudeTerracotta
import com.example.gemini.ui.settings.SettingsSection
import kotlinx.coroutines.delay

/*
 * Settings search, the part the pages use.
 *
 * A row is found by search when it has `Modifier.searchableSetting(...)` or sits in `SearchableSetting(...) { ... }`.
 * The generateSettingsIndex build task scans these calls from the sources and writes GeneratedSettingsIndex, so the
 * arguments must be plain: `SettingsSection.X` and plain double-quoted string literals (no `$` interpolation).
 */

/** The row a search result opened: [title] on [section] scrolls into view and flashes once shown. */
internal class SearchTarget(val section: SettingsSection, val title: String, val token: Long)

internal object SettingsSearchNav {
    /** Snapshot state: rows read it while composing, and only the matching one reacts. */
    var target by mutableStateOf<SearchTarget?>(null)

    fun consume(token: Long) {
        if (target?.token == token) target = null
    }

    /** Set when Back on a result's page returns to the results; read once by SettingsSearchScreen. */
    var backToResults = false

    fun takeBackToResults(): Boolean = backToResults.also { backToResults = false }
}

/** Marks this row for the build-time search index and scrolls/flashes it when opened from search. */
@Suppress("UNUSED_PARAMETER")
fun Modifier.searchableSetting(
    section: SettingsSection,
    title: String,
    hint: String? = null,
    keywords: String? = null,
    page: String? = null,
    jarvis: String? = null,
): Modifier = searchTarget(section, title)

/** Wraps a composable without a Modifier parameter for the search index and scroll/flash highlight. */
@Suppress("UNUSED_PARAMETER")
@Composable
fun SearchableSetting(
    section: SettingsSection,
    title: String,
    hint: String? = null,
    keywords: String? = null,
    page: String? = null,
    jarvis: String? = null,
    content: @Composable () -> Unit,
) {
    Box(Modifier.searchTarget(section, title)) { content() }
}

/** Scrolls to this row and flashes it when a search result points at [title] on [section]. */
fun Modifier.searchTarget(section: SettingsSection, title: String): Modifier {
    val t = SettingsSearchNav.target ?: return this
    if (t.section != section || t.title != title) return this
    return this.composed {
        val requester = remember { BringIntoViewRequester() }
        val flash = remember { Animatable(0f) }
        val height = remember { floatArrayOf(0f) }
        LaunchedEffect(t.token) {
            delay(320)
            val h = height[0]
            runCatching { requester.bringIntoView(Rect(0f, -h * 1.5f, 1f, h * 2.5f)) }
            repeat(2) {
                flash.animateTo(1f, tween(220))
                flash.animateTo(0f, tween(380))
            }
            SettingsSearchNav.consume(t.token)
        }
        this
            .bringIntoViewRequester(requester)
            .drawWithContent {
                height[0] = size.height
                drawContent()
                if (flash.value > 0f) {
                    drawRoundRect(
                        ClaudeTerracotta.copy(alpha = 0.22f * flash.value),
                        cornerRadius = CornerRadius(14.dp.toPx())
                    )
                }
            }
    }
}
