package com.example.gemini

import android.app.Activity
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity

/**
 * Base [ComponentActivity] that drops unreadable saved view hierarchy state on recreate
 * (e.g. a system/ROM view leaving a Parcelable whose CREATOR cannot be read back).
 * Compose `rememberSaveable` state is restored separately via SavedStateRegistry.
 */
open class SafeComponentActivity : ComponentActivity() {
    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        try {
            super.onRestoreInstanceState(savedInstanceState)
        } catch (e: RuntimeException) {
            Log.w(javaClass.simpleName, "Skipped restoring view state", e)
        }
    }
}

/**
 * Base [Activity] with the same [onRestoreInstanceState] guard as [SafeComponentActivity].
 */
open class SafeActivity : Activity() {
    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        try {
            super.onRestoreInstanceState(savedInstanceState)
        } catch (e: RuntimeException) {
            Log.w(javaClass.simpleName, "Skipped restoring view state", e)
        }
    }
}
