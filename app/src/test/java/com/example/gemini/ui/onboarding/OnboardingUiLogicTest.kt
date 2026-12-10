package com.example.gemini.ui.onboarding

import androidx.compose.ui.graphics.Color
import com.example.gemini.data.local.LocalInstallerState
import com.example.gemini.theme.OnboardingDarkColors
import com.example.gemini.theme.OnboardingLightColors
import com.example.gemini.theme.onboardingPalette
import com.example.gemini.ui.components.AuraBackdropSpec
import com.example.gemini.ui.settings.WorkspaceInstallerProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingUiLogicTest {

    @Test
    fun `aura backdrop slice fit preserves aspect and dash period is exact multiple of cycle`() {
        val slice = AuraBackdropSpec.computeSliceTransform(width = 1080f, height = 2400f)
        val expectedScale = kotlin.math.max(1080f / 380f, 2400f / 820f)
        assertEquals(expectedScale, slice.scale, 0.0001f)
        assertEquals((1080f - 380f * expectedScale) / 2f, slice.offsetX, 0.01f)
        assertEquals((2400f - 820f * expectedScale) / 2f, slice.offsetY, 0.01f)

        // 240dp / (3dp on + 9dp off) = 20 exact cycles for glitch-free loop
        assertEquals(0f, AuraBackdropSpec.DASH_FLOW_UNITS_DP % AuraBackdropSpec.DASH_CYCLE_DP, 0.0001f)
    }

    @Test
    fun `intro splash timing totals roughly 5_5 seconds`() {
        val line1Ms = "Welcome to".length * IntroSplashTiming.LINE1_CHAR_DELAY_MS
        val line2Ms = "Aura AI".length * IntroSplashTiming.LINE2_CHAR_DELAY_MS
        val totalMs = line1Ms +
            IntroSplashTiming.PAUSE_BETWEEN_LINES_MS +
            line2Ms +
            IntroSplashTiming.PAUSE_BEFORE_LOADER_MS +
            IntroSplashTiming.LOADER_FILL_DURATION_MS +
            IntroSplashTiming.POST_LOAD_HOLD_MS +
            IntroSplashTiming.EXIT_FADE_OUT_MS
        assertEquals(5640L, totalMs)
    }

    @Test
    fun `workspace installer progress maps monotonically across download extract configure verify success`() {
        val totalBytes = 350L * 1024L * 1024L

        val idle = WorkspaceInstallerProgress.mapState(LocalInstallerState.Idle, 0f, totalBytes, totalBytes)
        assertFalse(idle.isActive)
        assertFalse(idle.isReady)
        assertEquals(0, idle.percent)

        val dlHalf = WorkspaceInstallerProgress.mapState(
            LocalInstallerState.Downloading(
                bytesDownloaded = 210L * 1024L * 1024L,
                totalBytes = totalBytes,
                progressFraction = 0.60f,
                speedText = "4.0 MB/s",
                currentPackageName = "bootrapz.zip"
            ),
            previousMaxFraction = 0f,
            defaultTotalBytes = totalBytes,
            observedTotalBytes = totalBytes
        )
        assertTrue(dlHalf.isActive)
        assertFalse(dlHalf.isFileSetupPhase)
        assertEquals(60, dlHalf.percent)
        assertEquals("210/350 MB · 60%", WorkspaceInstallerProgress.formatActiveMetrics(dlHalf))

        val dlEnd = WorkspaceInstallerProgress.mapState(
            LocalInstallerState.Downloading(
                bytesDownloaded = 332L * 1024L * 1024L,
                totalBytes = totalBytes,
                progressFraction = 0.95f,
                speedText = "4.0 MB/s",
                currentPackageName = "bootrapz.zip"
            ),
            previousMaxFraction = dlHalf.fraction,
            defaultTotalBytes = totalBytes,
            observedTotalBytes = totalBytes
        )
        assertTrue(dlEnd.fraction >= dlHalf.fraction)
        assertFalse(dlEnd.isFileSetupPhase)
        assertEquals(95, dlEnd.percent)

        val extractStart = WorkspaceInstallerProgress.mapState(
            LocalInstallerState.Extracting(
                extractedFilesCount = 10,
                totalFilesEstimate = 1200,
                progressFraction = 0.05f,
                currentFileName = "usr/bin/bash"
            ),
            previousMaxFraction = dlEnd.fraction,
            defaultTotalBytes = totalBytes,
            observedTotalBytes = totalBytes
        )
        assertTrue(extractStart.isActive)
        assertTrue(extractStart.isFileSetupPhase)
        assertEquals(100, extractStart.percent)
        assertEquals("File setup…", WorkspaceInstallerProgress.formatActiveMetrics(extractStart))

        val configuring = WorkspaceInstallerProgress.mapState(
            LocalInstallerState.Configuring("Configuring shell", 0.90f),
            previousMaxFraction = extractStart.fraction,
            defaultTotalBytes = totalBytes,
            observedTotalBytes = totalBytes
        )
        assertTrue(configuring.isActive)
        assertTrue(configuring.isFileSetupPhase)
        assertEquals(100, configuring.percent)

        val verifying = WorkspaceInstallerProgress.mapState(
            LocalInstallerState.Verifying("echo ok"),
            previousMaxFraction = configuring.fraction,
            defaultTotalBytes = totalBytes,
            observedTotalBytes = totalBytes
        )
        assertTrue(verifying.isActive)
        assertTrue(verifying.isFileSetupPhase)
        assertEquals(100, verifying.percent)

        val success = WorkspaceInstallerProgress.mapState(
            LocalInstallerState.Success("OK", "/prefix", "350 MB"),
            previousMaxFraction = verifying.fraction,
            defaultTotalBytes = totalBytes,
            observedTotalBytes = totalBytes
        )
        assertFalse(success.isActive)
        assertTrue(success.isReady)
        assertEquals(100, success.percent)

        val err = WorkspaceInstallerProgress.mapState(
            LocalInstallerState.Error("Network error"),
            previousMaxFraction = verifying.fraction,
            defaultTotalBytes = totalBytes,
            observedTotalBytes = totalBytes
        )
        assertFalse(err.isActive)
        assertFalse(err.isReady)
        assertEquals(0, err.percent)
        assertEquals("350 MB", WorkspaceInstallerProgress.formatPackageSizeLabel(true))
    }

    @Test
    fun `onboarding color tokens match exact light and dark specs`() {
        assertEquals(Color(0xFFFFFFFF), OnboardingLightColors.surface)
        assertEquals(Color(0xFF1A1A1A), OnboardingLightColors.textPrimary)
        assertEquals(Color(0xFF666666), OnboardingLightColors.textSecondary)
        assertEquals(Color(0xFF191919), OnboardingLightColors.buttonFill)
        assertEquals(Color(0xFF3C3C3C), OnboardingLightColors.buttonProgressFill)
        assertEquals(Color(0xFF16A34A), OnboardingLightColors.success)

        assertEquals(Color(0xFF121212), OnboardingDarkColors.surface)
        assertEquals(Color(0xFFEDEDED), OnboardingDarkColors.textPrimary)
        assertEquals(Color(0xFFEFEFEF), OnboardingDarkColors.buttonFill)
        assertEquals(Color(0xFFD7D7D7), OnboardingDarkColors.buttonProgressFill)
        assertEquals(Color(0xFF4ADE80), OnboardingDarkColors.success)
        assertEquals(OnboardingLightColors, onboardingPalette(false))
        assertEquals(OnboardingDarkColors, onboardingPalette(true))
    }
}
