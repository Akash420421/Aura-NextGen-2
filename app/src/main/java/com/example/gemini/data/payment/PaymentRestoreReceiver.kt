package com.example.gemini.data.payment

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.example.gemini.data.automation.AndroidAutomation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles the "Restore Aura" action button on the Payment Guard notification.
 */
class PaymentRestoreReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_RESTORE_PAYMENT_GUARD) return
        val app = context.applicationContext
        val pending = goAsync()
        receiverScope.launch {
            try {
                val restored = PaymentAppGuard.attemptPendingRestore(app)
                if (!restored) {
                    launch(Dispatchers.Main) {
                        runCatching {
                            Toast.makeText(
                                app,
                                "Turn \"Aura AI Automation\" back on in Accessibility settings.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    AndroidAutomation.openAccessibilitySettings(app)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_RESTORE_PAYMENT_GUARD = "com.example.gemini.action.RESTORE_PAYMENT_GUARD"
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
