package com.example.gemini.ui.agents

import com.example.gemini.data.remote.AgyAccounts
import com.example.gemini.data.remote.AgyHubClient
import com.example.gemini.theme.BuiltInThemes
import com.example.gemini.theme.ThemeManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase6ThemeDeclutterAccountSyncTest {

    @Test
    fun `resolveEffectiveAgyIdentity prioritizes switched active disk account over stale hub auth`() {
        val staleHubAuth = AgyHubClient.AgyAuthInfo(
            status = AgyHubClient.AgyAuthStatus.AUTHENTICATED,
            isLoggedIn = true,
            fullName = "Games no. 420",
            email = "g0ur999038@gmail.com",
            profilePictureUrl = "https://example.com/old-avatar.png"
        )
        val switchedDiskState = AgyAccounts.State(
            supported = true,
            current = AgyAccounts.Current(
                signedIn = true,
                email = "akashgaur@gmail.com",
                saved = true,
                error = null
            ),
            accounts = listOf(
                AgyAccounts.Account("g0ur999038", "g0ur999038@gmail.com", "oauth", 1L, 1L, active = false),
                AgyAccounts.Account("akashgaur", "akashgaur@gmail.com", "oauth", 2L, 2L, active = true)
            )
        )

        val resolved = resolveEffectiveAgyIdentity(staleHubAuth, switchedDiskState)
        assertEquals("akashgaur", resolved.displayName)
        assertEquals("akashgaur@gmail.com", resolved.email)
        assertNull(resolved.profilePictureUrl)
    }

    @Test
    fun `resolveEffectiveAgyIdentity keeps full hub metadata once hub matches active disk account`() {
        val syncedHubAuth = AgyHubClient.AgyAuthInfo(
            status = AgyHubClient.AgyAuthStatus.AUTHENTICATED,
            isLoggedIn = true,
            fullName = "Akash Gaur",
            email = "akashgaur@gmail.com",
            profilePictureUrl = "https://example.com/akash.png"
        )
        val diskState = AgyAccounts.State(
            supported = true,
            current = AgyAccounts.Current(signedIn = true, email = "akashgaur@gmail.com", saved = true, error = null),
            accounts = listOf(
                AgyAccounts.Account("akashgaur", "akashgaur@gmail.com", "oauth", 2L, 2L, active = true)
            )
        )

        val resolved = resolveEffectiveAgyIdentity(syncedHubAuth, diskState)
        assertEquals("Akash Gaur", resolved.displayName)
        assertEquals("akashgaur@gmail.com", resolved.email)
        assertEquals("https://example.com/akash.png", resolved.profilePictureUrl)
    }

    @Test
    fun `formatFriendlyError suppresses raw localhost 1244 and agy signed out errors`() {
        val connMsg = AgyAccounts.formatFriendlyError(
            java.net.ConnectException("Failed to connect to /127.0.0.1:1244")
        ).orEmpty()
        assertFalse(connMsg.contains("1244"))
        assertTrue(connMsg.contains("bridge", ignoreCase = true))

        val signedOutMsg = AgyAccounts.formatFriendlyError(
            IllegalStateException("agy is not signed in")
        ).orEmpty()
        assertFalse(signedOutMsg.equals("agy is not signed in", ignoreCase = true))
        assertTrue(signedOutMsg.contains("Sign in", ignoreCase = true))
    }

    @Test
    fun `theme manager switches between light dark and pure black cleanly`() {
        val darkTheme = BuiltInThemes.default(dark = true)
        ThemeManager.setEffectiveDark(true)
        assertTrue(ThemeManager.isDark)
        ThemeManager.select(darkTheme, switchMode = true)
        assertEquals(BuiltInThemes.DARK_DEFAULT, ThemeManager.darkId)
        assertEquals("DARK", ThemeManager.mode())
        ThemeManager.updatePureBlackDark(true)
        assertTrue(ThemeManager.pureBlackDark)
        ThemeManager.setMode("LIGHT")
        assertFalse(ThemeManager.isDark)
        assertEquals("LIGHT", ThemeManager.mode())
    }
}
