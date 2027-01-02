package com.example.gemini.data.payment

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentAppPolicyTest {

    @Test
    fun `detects all legacy and common Indian payment and banking packages`() {
        val protected = listOf(
            // Existing test cases
            "com.google.android.apps.nbu.paisa.user",
            "com.phonepe.app",
            "net.one97.paytm",
            "com.paytm.paisa",
            "com.snapwork.hdfc",
            "in.org.npci.upi",
            "com.sbi.SBIFreedomPlus",
            // Additional common payment/banking apps
            "com.phonepe.app.preinstalled",
            "com.google.android.apps.walletnfcrel",
            "in.org.npci.upiapp",
            "com.npci.upi",
            "com.cred",
            "com.dreamplug.androidapp",
            "com.mobikwik_new",
            "com.freecharge.android",
            "com.amazon.pay.mobile",
            "com.slice.pay",
            "com.jupiter.money",
            "com.fi.money",
            "com.paypal.android.p2pmobile",
            "com.razorpay.payments",
            "com.bharatpe.app",
            "com.sbi.lotusintouch",
            "com.csam.icici.bank.imobile",
            "com.axis.mobile",
            "com.kotak.bank",
            "com.pnb.one",
            "com.bobworld.app",
            "com.canarabank.mobility",
            "com.indusind.mobile",
            "com.unionbank.vyom",
            "com.idfcfirstbank.optimus"
        )
        for (pkg in protected) {
            assertTrue("Expected protected payment package: $pkg", PaymentAppPolicy.isProtectedPaymentPackage(pkg))
        }
    }

    @Test
    fun `excludes normal apps generic shopping own packages and system packages`() {
        val normal = listOf(
            "com.whatsapp",
            "com.google.android.youtube",
            "com.android.chrome",
            "com.instagram.android",
            "in.amazon.mShop.android.shopping",
            "com.flipkart.android",
            "com.aura.ai",
            "com.termux",
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "",
            "   ",
            null
        )
        for (pkg in normal) {
            assertFalse("Expected non-payment package: $pkg", PaymentAppPolicy.isProtectedPaymentPackage(pkg))
        }
        // Custom flavor/own package exclusion
        assertFalse(PaymentAppPolicy.isProtectedPaymentPackage("com.custom.paytm.clone", ownPackageName = "com.custom.paytm.clone"))
    }

    @Test
    fun `classifies transient system packages without matching launchers or normal apps`() {
        assertTrue(PaymentAppPolicy.isTransientSystemPackage("android"))
        assertTrue(PaymentAppPolicy.isTransientSystemPackage("com.android.systemui"))
        assertTrue(PaymentAppPolicy.isTransientSystemPackage("com.android.permissioncontroller"))
        assertTrue(PaymentAppPolicy.isTransientSystemPackage("com.google.android.permissioncontroller"))
        assertTrue(PaymentAppPolicy.isTransientSystemPackage("com.android.packageinstaller"))
        assertTrue(PaymentAppPolicy.isTransientSystemPackage("com.google.android.packageinstaller"))
        assertTrue(PaymentAppPolicy.isTransientSystemPackage("com.google.android.gms"))

        assertFalse(PaymentAppPolicy.isTransientSystemPackage("com.google.android.apps.nexuslauncher"))
        assertFalse(PaymentAppPolicy.isTransientSystemPackage("com.aura.ai"))
        assertFalse(PaymentAppPolicy.isTransientSystemPackage("com.whatsapp"))
        assertFalse(PaymentAppPolicy.isTransientSystemPackage("net.one97.paytm"))
        assertFalse(PaymentAppPolicy.isTransientSystemPackage(""))
        assertFalse(PaymentAppPolicy.isTransientSystemPackage(null))
    }
}
