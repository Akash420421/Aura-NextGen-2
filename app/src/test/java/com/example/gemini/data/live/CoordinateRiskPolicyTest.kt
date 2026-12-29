package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Test

class CoordinateRiskPolicyTest {

    @Test
    fun promotesSensitiveTargetsAndResultsToHigh() {
        assertEquals(
            ActionRiskLevel.HIGH,
            CoordinateRiskPolicy.classify(
                tool = "tap_at",
                fgPkg = "com.whatsapp",
                expectedResult = null,
                goal = "tap button",
                lastUserUtterance = "",
                expectedLabel = "Send",
                hit = RiskTargetEvidence(primaryLabel = "Send")
            )
        )
        assertEquals(
            ActionRiskLevel.HIGH,
            CoordinateRiskPolicy.classify(
                tool = "tap_at",
                fgPkg = "com.example.shop",
                expectedResult = "Payment confirmed",
                goal = "",
                lastUserUtterance = "",
                expectedLabel = null,
                hit = null
            )
        )
        assertEquals(
            ActionRiskLevel.HIGH,
            CoordinateRiskPolicy.classify(
                tool = "tap_at",
                fgPkg = "com.android.settings",
                expectedResult = null,
                goal = "turn off Wi-Fi",
                lastUserUtterance = "",
                expectedLabel = "Wi-Fi",
                hit = RiskTargetEvidence(primaryLabel = "Wi-Fi", isCheckable = true, isChecked = true)
            )
        )
    }

    @Test
    fun classifiesLowMediumAndLongPressCorrectly() {
        assertEquals(
            ActionRiskLevel.LOW,
            CoordinateRiskPolicy.classify(
                tool = "tap_at",
                fgPkg = "com.instagram.android",
                expectedResult = null,
                goal = "go back",
                lastUserUtterance = "",
                expectedLabel = "Back",
                hit = RiskTargetEvidence(primaryLabel = "Back")
            )
        )
        assertEquals(
            ActionRiskLevel.LOW,
            CoordinateRiskPolicy.classify(
                tool = "swipe_at",
                fgPkg = "com.instagram.android",
                expectedResult = "Next reel",
                goal = "scroll",
                lastUserUtterance = "",
                expectedLabel = null,
                hit = null
            )
        )
        // long_press_at is never LOW
        assertEquals(
            ActionRiskLevel.MEDIUM,
            CoordinateRiskPolicy.classify(
                tool = "long_press_at",
                fgPkg = "com.instagram.android",
                expectedResult = null,
                goal = "open menu",
                lastUserUtterance = "",
                expectedLabel = "More",
                hit = RiskTargetEvidence(primaryLabel = "More")
            )
        )
        // Generic visible reversible action defaults to MEDIUM
        assertEquals(
            ActionRiskLevel.MEDIUM,
            CoordinateRiskPolicy.classify(
                tool = "tap_at",
                fgPkg = "com.instagram.android",
                expectedResult = "Messages",
                goal = "open DM",
                lastUserUtterance = "check DM",
                expectedLabel = "Direct",
                hit = RiskTargetEvidence(primaryLabel = "Direct")
            )
        )
    }
}
