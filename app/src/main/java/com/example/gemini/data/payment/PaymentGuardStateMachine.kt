package com.example.gemini.data.payment

/**
 * Pure, clock-injectable state machine governing entry, transient system dialogs,
 * cross-payment-app transitions (e.g. Paytm -> PhonePe), and exit debounce.
 */
class PaymentGuardStateMachine(
    private val exitDebounceMs: Long = 800L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    enum class Transition {
        NONE,
        ENTERED,
        UPDATED_PAYMENT_APP,
        EXIT_PENDING,
        EXIT_CANCELLED,
        EXITED
    }

    var isActive: Boolean = false
        private set

    var currentPaymentPackage: String? = null
        private set

    var exitDeadlineMs: Long? = null
        private set

    fun onForeground(pkg: String?, isProtected: Boolean, isTransient: Boolean): Transition {
        val now = clockMs()
        if (isProtected) {
            val cancelledExit = exitDeadlineMs != null
            exitDeadlineMs = null
            if (!isActive) {
                isActive = true
                currentPaymentPackage = pkg
                return Transition.ENTERED
            }
            if (cancelledExit) {
                currentPaymentPackage = pkg
                return Transition.EXIT_CANCELLED
            }
            if (pkg != null && pkg != currentPaymentPackage) {
                currentPaymentPackage = pkg
                return Transition.UPDATED_PAYMENT_APP
            }
            return Transition.NONE
        }
        if (isTransient) {
            return Transition.NONE
        }
        if (!isActive) return Transition.NONE
        val deadline = exitDeadlineMs
        if (deadline == null) {
            exitDeadlineMs = now + exitDebounceMs
            return Transition.EXIT_PENDING
        }
        if (now >= deadline) {
            isActive = false
            currentPaymentPackage = null
            exitDeadlineMs = null
            return Transition.EXITED
        }
        return Transition.NONE
    }

    fun tick(nowMs: Long = clockMs(), anyProtectedForeground: Boolean): Transition {
        if (!isActive) return Transition.NONE
        if (anyProtectedForeground) {
            return if (exitDeadlineMs != null) {
                exitDeadlineMs = null
                Transition.EXIT_CANCELLED
            } else {
                Transition.NONE
            }
        }
        val deadline = exitDeadlineMs
        if (deadline == null) {
            exitDeadlineMs = nowMs + exitDebounceMs
            return Transition.EXIT_PENDING
        }
        if (nowMs >= deadline) {
            isActive = false
            currentPaymentPackage = null
            exitDeadlineMs = null
            return Transition.EXITED
        }
        return Transition.NONE
    }

    fun reset() {
        isActive = false
        currentPaymentPackage = null
        exitDeadlineMs = null
    }
}
