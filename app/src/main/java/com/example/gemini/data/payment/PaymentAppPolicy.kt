package com.example.gemini.data.payment

import java.util.Locale

/**
 * Pure, framework-free policy identifying protected payment/banking apps and transient
 * system overlays that should not count as leaving a payment flow.
 */
object PaymentAppPolicy {

    private val KNOWN_PAYMENT_PACKAGES = setOf(
        // Paytm
        "net.one97.paytm",
        "com.paytm.paisa",
        // PhonePe
        "com.phonepe.app",
        "com.phonepe.app.preinstalled",
        // Google Pay / Tez / Wallet
        "com.google.android.apps.nbu.paisa.user",
        "com.google.android.apps.walletnfcrel",
        // BHIM / NPCI UPI
        "in.org.npci.upiapp",
        "in.org.npci.upi",
        "com.npci.upi",
        // CRED
        "com.cred",
        "com.dreamplug.androidapp",
        // Wallets & fintech
        "com.mobikwik_new",
        "com.freecharge.android",
        "indwin.c3.shareapp",
        "money.jupiter",
        // Major Indian banks
        "com.snapwork.hdfc",
        "com.sbi.SBIFreedomPlus",
        "com.sbi.lotusintouch",
        "com.csam.icici.bank.imobile",
        "com.axis.mobile",
        "com.msf.kbank.mobile",
        "com.Version1",
        "com.bankofbaroda.mconnect",
        "com.canarabank.mobility",
        "com.fss.indus",
        "com.infrasoft.uboi",
        "com.idfcfirstbank.optimus"
    )

    private val PAYMENT_PACKAGE_PREFIXES = listOf(
        "net.one97.paytm",
        "com.paytm.",
        "com.phonepe.",
        "com.mobikwik",
        "com.freecharge",
        "com.amazon.pay",
        "com.slice",
        "com.jupiter",
        "com.fi.money",
        "com.paypal",
        "com.razorpay",
        "com.bharatpe",
        "com.sbi.",
        "com.csam.icici",
        "com.icicibank",
        "com.hdfcbank",
        "com.axis.",
        "com.kotak",
        "com.pnb",
        "com.bobworld",
        "com.canara",
        "com.indusind",
        "com.unionbank",
        "com.idfc"
    )

    // Retained from AuraLiveVoiceManager so all legacy keyword matches continue to work.
    private val PAYMENT_APP_KEYWORDS = listOf(
        "paisa", "paytm", "phonepe", "nbu.paisa", "tez", "bhim", "cred", "mobikwik",
        "freecharge", "amazonpay", "slice", "jupiter", "fi.money", "yono", "hdfc",
        "icici", "csam.icici", "sbi", "axis", "kotak", "pnb", "bobworld", "canara",
        "indusind", "unionbank", "idfc", "gpay", "paypal", "razorpay", "bharatpe", "upi"
    )

    // Generic commerce / own / core system apps that must NEVER be treated as payment apps.
    private val EXPLICITLY_NON_PAYMENT_PACKAGES = setOf(
        "com.aura.ai",
        "com.termux",
        "in.amazon.mshop.android.shopping",
        "com.flipkart.android",
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller"
    )

    private val TRANSIENT_SYSTEM_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.internal.app",
        "com.google.android.gms"
    )

    fun isProtectedPaymentPackage(pkg: String?, ownPackageName: String? = null): Boolean {
        val clean = pkg?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (clean.isEmpty()) return false
        val own = ownPackageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (own.isNotEmpty() && clean == own) return false
        if (clean in EXPLICITLY_NON_PAYMENT_PACKAGES) return false
        if (clean.startsWith("android.")) return false

        if (KNOWN_PAYMENT_PACKAGES.any { it.equals(clean, ignoreCase = true) }) return true
        if (PAYMENT_PACKAGE_PREFIXES.any { clean.startsWith(it) }) return true
        return PAYMENT_APP_KEYWORDS.any { clean.contains(it) }
    }

    /**
     * Returns true for system dialogs/overlays that can briefly appear inside a payment flow
     * (permissions, GMS autofill/auth, system UI) without meaning the user left the payment app.
     */
    fun isTransientSystemPackage(pkg: String?): Boolean {
        val clean = pkg?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (clean.isEmpty()) return false
        return clean in TRANSIENT_SYSTEM_PACKAGES
    }
}
