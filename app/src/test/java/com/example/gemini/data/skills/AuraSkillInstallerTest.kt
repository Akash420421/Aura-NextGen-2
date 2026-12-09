package com.example.gemini.data.skills

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuraSkillInstallerTest {

    @After
    fun tearDown() {
        AuraSkillInstaller.testConfirmationHandler = null
    }

    @Test
    fun `normalizes Google Docs Sheets Slides Drive and GitHub URLs safely`() {
        val gdoc = AuraSkillInstaller.normalizeDocFetchUrl(
            "https://docs.google.com/document/d/1AbCDef_9876/edit?usp=sharing",
            format = "txt"
        )
        assertEquals("google_docs", gdoc.provider)
        assertEquals("https://docs.google.com/document/d/1AbCDef_9876/export?format=txt", gdoc.fetchUrl)

        val gdocMd = AuraSkillInstaller.normalizeDocFetchUrl(
            "https://docs.google.com/document/u/1/d/1AbCDef_9876/view",
            format = "md"
        )
        assertEquals("https://docs.google.com/document/d/1AbCDef_9876/export?format=md", gdocMd.fetchUrl)

        val gh = AuraSkillInstaller.normalizeDocFetchUrl(
            "https://github.com/octocat/Spoon-Knife/blob/main/README.md"
        )
        assertEquals("https://raw.githubusercontent.com/octocat/Spoon-Knife/main/README.md", gh.fetchUrl)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects non-http file schemes`() {
        AuraSkillInstaller.normalizeDocFetchUrl("file:///etc/passwd")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects localhost urls`() {
        AuraSkillInstaller.normalizeDocFetchUrl("http://127.0.0.1:8080/secret")
    }

    @Test
    fun `detects Google sign-in wall and permission denial accurately`() {
        assertTrue(AuraSkillInstaller.detectLoginWall(401, "https://docs.google.com/doc", ""))
        assertTrue(
            AuraSkillInstaller.detectLoginWall(
                200,
                "https://accounts.google.com/v3/signin/identifier",
                "<html><title>Sign in</title></html>"
            )
        )
        assertFalse(
            AuraSkillInstaller.detectLoginWall(
                200,
                "https://docs.google.com/document/d/123/export?format=txt",
                "# My Skill\n\nInstructions here."
            )
        )
    }

    @Test
    fun `installSkill requires 1-tap confirmation and cancels writes when declined`() = runBlocking {
        val written = mutableListOf<String>()
        AuraSkillInstaller.testConfirmationHandler = { false }

        val declined = AuraSkillInstaller.installSkill(
            slug = "my-custom-skill",
            markdownContent = "---\nname: my-custom-skill\n---\n\nFollow steps.",
            scope = "all",
            writer = { path, _ -> written += path; true }
        )
        assertFalse(declined.success)
        assertTrue(declined.cancelled)
        assertTrue(written.isEmpty())

        AuraSkillInstaller.testConfirmationHandler = { req ->
            req.targetPaths.contains("~/.auraai/skills/my-custom-skill/SKILL.md") &&
                req.targetPaths.contains("~/.claude/skills/my-custom-skill/SKILL.md")
        }
        val approved = AuraSkillInstaller.installSkill(
            slug = "My Custom Skill",
            markdownContent = "---\nname: my-custom-skill\n---\n\nFollow steps.",
            scope = "all",
            writer = { path, _ -> written += path; true }
        )
        assertTrue(approved.success)
        assertFalse(approved.cancelled)
        assertEquals(5, written.size)
        assertTrue("~/.auraai/skills/my-custom-skill/SKILL.md" in written)
        assertTrue("~/.claude/skills/my-custom-skill/SKILL.md" in written)
        assertTrue("~/.gemini/antigravity/skills/my-custom-skill/SKILL.md" in written)
        assertTrue("~/.config/opencode/skills/my-custom-skill/SKILL.md" in written)
        assertTrue("~/.codex/skills/my-custom-skill/SKILL.md" in written)
    }

    @Test
    fun `fetchDoc returns clean content and surfaces login requirement without context`() = runBlocking {
        val okRes = AuraSkillInstaller.fetchDoc(
            context = null,
            rawUrl = "https://docs.google.com/document/d/abc123/edit",
            httpFetch = { url ->
                assertEquals("https://docs.google.com/document/d/abc123/export?format=txt", url)
                AuraSkillInstaller.HttpFetchResponse(200, url, "text/plain; charset=utf-8", "Skill body")
            }
        )
        assertTrue(okRes.success)
        assertEquals("Skill body", okRes.content)

        val authRes = AuraSkillInstaller.fetchDoc(
            context = null,
            rawUrl = "https://docs.google.com/document/d/privateDoc/edit",
            httpFetch = {
                AuraSkillInstaller.HttpFetchResponse(
                    200,
                    "https://accounts.google.com/v3/signin",
                    "text/html",
                    "<html><title>Sign in</title></html>"
                )
            }
        )
        assertFalse(authRes.success)
        assertTrue(authRes.requiresLogin)
    }
}
