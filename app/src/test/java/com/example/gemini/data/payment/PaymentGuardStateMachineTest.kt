package com.example.gemini.data.payment

import com.example.gemini.data.payment.PaymentGuardStateMachine.Transition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentGuardStateMachineTest {

    @Test
    fun `enters on protected app and ignores transient system packages`() {
        var now = 1_000L
        val sm = PaymentGuardStateMachine(exitDebounceMs = 800L, clockMs = { now })

        assertEquals(Transition.ENTERED, sm.onForeground("net.one97.paytm", isProtected = true, isTransient = false))
        assertTrue(sm.isActive)
        assertEquals("net.one97.paytm", sm.currentPaymentPackage)

        // System UI / permission / GMS dialog must NOT start exit timer
        now += 500L
        assertEquals(Transition.NONE, sm.onForeground("com.android.systemui", isProtected = false, isTransient = true))
        assertEquals(Transition.NONE, sm.onForeground("com.google.android.permissioncontroller", isProtected = false, isTransient = true))
        assertEquals(Transition.NONE, sm.onForeground("com.google.android.gms", isProtected = false, isTransient = true))
        assertTrue(sm.isActive)
        assertNull(sm.exitDeadlineMs)
    }

    @Test
    fun `exits only after debounce expires and cancels when payment app returns`() {
        var now = 2_000L
        val sm = PaymentGuardStateMachine(exitDebounceMs = 800L, clockMs = { now })

        assertEquals(Transition.ENTERED, sm.onForeground("net.one97.paytm", isProtected = true, isTransient = false))

        // Switch to launcher starts debounce
        now += 100L
        assertEquals(Transition.EXIT_PENDING, sm.onForeground("com.launcher", isProtected = false, isTransient = false))
        assertTrue(sm.isActive)

        // Before 800ms elapses, still active
        now += 500L
        assertEquals(Transition.NONE, sm.tick(now, anyProtectedForeground = false))
        assertTrue(sm.isActive)

        // Protected app returns -> cancel debounce
        now += 100L
        assertEquals(Transition.EXIT_CANCELLED, sm.onForeground("net.one97.paytm", isProtected = true, isTransient = false))
        assertNull(sm.exitDeadlineMs)
        assertTrue(sm.isActive)

        // Leave again and stay gone past 800ms -> exits cleanly
        now += 100L
        assertEquals(Transition.EXIT_PENDING, sm.onForeground("com.aura.ai", isProtected = false, isTransient = false))
        now += 799L
        assertEquals(Transition.NONE, sm.tick(now, anyProtectedForeground = false))
        assertTrue(sm.isActive)
        now += 1L
        assertEquals(Transition.EXITED, sm.tick(now, anyProtectedForeground = false))
        assertFalse(sm.isActive)
        assertNull(sm.currentPaymentPackage)
    }

    @Test
    fun `switching directly from Paytm to PhonePe stays guarded without exiting`() {
        var now = 5_000L
        val sm = PaymentGuardStateMachine(exitDebounceMs = 800L, clockMs = { now })

        assertEquals(Transition.ENTERED, sm.onForeground("net.one97.paytm", isProtected = true, isTransient = false))
        now += 300L
        assertEquals(Transition.UPDATED_PAYMENT_APP, sm.onForeground("com.phonepe.app", isProtected = true, isTransient = false))
        assertTrue(sm.isActive)
        assertEquals("com.phonepe.app", sm.currentPaymentPackage)
        assertNull(sm.exitDeadlineMs)
    }
}
