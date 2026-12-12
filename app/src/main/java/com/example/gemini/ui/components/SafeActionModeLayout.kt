package com.example.gemini.ui.components

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ActionMode
import android.view.Menu
import android.view.MenuInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.ui.platform.ComposeView

/**
 * Keeps a bug in Android's copy/paste bar (the floating text toolbar) from crashing the app.
 *
 * The bug: tapping the bar's ⋮ button and then its back arrow before the 250 ms animation ends
 * leaves an animation marked "running" forever (View.startAnimation replaces it without ending it).
 * When the bar is rebuilt after that, LocalFloatingToolbarPopup clears its saved panel size, then
 * reads it again because it thinks it is animating: NullPointerException in Size.getWidth().
 * Compose rebuilds the bar by calling ActionMode.invalidate() whenever the menu changes (for
 * example "Select all" comes back because the selected text grew).
 *
 * Compose starts the bar with view.startActionMode(), which passes through every parent view, so
 * this layout hands Compose a wrapper around the real bar. When a refresh throws, the broken bar
 * is closed on the next frame; the selection stays and a new long-press shows a working bar.
 * Only covers the window it is installed in (Compose dialogs have their own window).
 */
class SafeActionModeLayout(context: Context) : FrameLayout(context) {

    override fun startActionModeForChild(originalView: View?, callback: ActionMode.Callback?, type: Int): ActionMode? {
        val mode = super.startActionModeForChild(originalView, callback, type)
        return if (mode != null && type == ActionMode.TYPE_FLOATING) GuardedActionMode(mode) else mode
    }

    private class GuardedActionMode(private val real: ActionMode) : ActionMode() {
        private var broken = false
        private var finished = false

        override fun invalidate() {
            if (broken || finished) return
            try {
                real.invalidate()
            } catch (e: RuntimeException) {
                onRefreshFailed(e)
            }
        }

        override fun invalidateContentRect() {
            if (broken || finished) return
            try {
                real.invalidateContentRect()
            } catch (e: RuntimeException) {
                onRefreshFailed(e)
            }
        }

        // Closed on the next frame, not here: the refresh runs inside Compose's state-change callback.
        private fun onRefreshFailed(e: RuntimeException) {
            broken = true
            Log.w(TAG, "Android's text toolbar failed to refresh; closing it", e)
            Handler(Looper.getMainLooper()).post { finish() }
        }

        override fun finish() {
            if (finished) return
            finished = true
            try {
                real.finish()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Closing the text toolbar failed", e)
            }
        }

        override fun hide(duration: Long) {
            if (broken || finished) return
            real.hide(duration)
        }

        override fun getType(): Int = real.type
        override fun setTitle(title: CharSequence?) = real.setTitle(title)
        override fun setTitle(resId: Int) = real.setTitle(resId)
        override fun setSubtitle(subtitle: CharSequence?) = real.setSubtitle(subtitle)
        override fun setSubtitle(resId: Int) = real.setSubtitle(resId)
        override fun setCustomView(view: View?) = real.setCustomView(view)
        override fun getMenu(): Menu = real.menu
        override fun getTitle(): CharSequence? = real.title
        override fun getSubtitle(): CharSequence? = real.subtitle
        override fun getCustomView(): View? = real.customView
        override fun getMenuInflater(): MenuInflater = real.menuInflater
    }

    companion object {
        private const val TAG = "SafeActionMode"

        /**
         * Call right after setContent {}: moves the activity's ComposeView into a SafeActionModeLayout.
         * The window is not attached yet at that point, so the composition has not started.
         */
        fun wrapContent(activity: Activity) {
            val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
            val index = (0 until content.childCount).firstOrNull { content.getChildAt(it) is ComposeView } ?: return
            val composeView = content.getChildAt(index)
            val params = composeView.layoutParams
            content.removeViewAt(index)
            val guard = SafeActionModeLayout(activity)
            // The ComposeView keeps its own size rules (setContent uses wrap_content), now inside the guard.
            guard.addView(composeView, FrameLayout.LayoutParams(params ?: ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)))
            content.addView(guard, index, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }
}
