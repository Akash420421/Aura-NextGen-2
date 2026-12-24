package com.example.gemini.ui.components

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import java.util.WeakHashMap

private class ScreenRequests(val previous: Boolean, var count: Int = 0)
private val requests = WeakHashMap<View, ScreenRequests>()

/** Each Compose host (including a floating window or dialog) owns its own display requests.
 * Only the last caller restores the original flag. This never wakes a locked display. */
@Composable
internal fun KeepScreenOn(enabled: Boolean) {
    if (!enabled) return
    val view = LocalView.current
    DisposableEffect(view) {
        val owners = requests.getOrPut(view) { ScreenRequests(view.keepScreenOn) }
        owners.count++
        view.keepScreenOn = true
        onDispose {
            owners.count--
            if (owners.count == 0) {
                requests.remove(view)
                view.keepScreenOn = owners.previous
            }
        }
    }
}
