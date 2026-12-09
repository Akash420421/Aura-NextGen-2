package com.example.gemini.data.remote

/**
 * Built-in Multi-Agent Group Chat / Swarm role mentions (`@swarm`, `@planner`, `@coder`, `@reviewer`,
 * `@researcher`, `@tester`) so users can collaborate with multiple specialist perspectives inside
 * a single Chat thread using ordinary `@role` mentions without complex terminal setup.
 */
object MultiAgentSwarmRoles {

    data class AgentRoleSpec(
        val handle: String,
        val title: String,
        val subtitle: String,
        val directive: String
    )

    val roles: List<AgentRoleSpec> = listOf(
        AgentRoleSpec(
            handle = "swarm",
            title = "Multi-Agent Swarm Room",
            subtitle = "Planner + Researcher + Coder + Reviewer collaborate in one thread",
            directive = "[MULTI-AGENT SWARM ROOM]\n" +
                "Run a structured 4-specialist collaboration in this thread (spawn/coordinate subagents if available, or execute each role cleanly in sequence before concluding):\n" +
                "1. **@Planner (Architect)**: Decompose the goal, files/components involved, edge cases, and acceptance criteria.\n" +
                "2. **@Researcher (Verifier)**: Verify exact existing APIs, schemas, files, or web docs so nothing is guessed.\n" +
                "3. **@Coder (Builder)**: Implement clean, minimal, non-duplicated code or solution reusing repo patterns.\n" +
                "4. **@Reviewer (Adversarial QA)**: Audit bugs, failure modes, missing guards, and propose final verified sign-off."
        ),
        AgentRoleSpec(
            handle = "team",
            title = "Agent Team Huddle",
            subtitle = "Coordinate multiple roles with shared consensus",
            directive = "[MULTI-AGENT TEAM HUDDLE]\n" +
                "Act as a coordinated engineering team (@Planner -> @Builder -> @Reviewer) addressing the user's request step by step with explicit role headings and verification."
        ),
        AgentRoleSpec(
            handle = "planner",
            title = "Lead Architect & Planner",
            subtitle = "Break task into steps, edge cases, and file map before coding",
            directive = "[ROLE: @Planner — Lead Architect]\n" +
                "Focus on architecture, trade-offs, exact files/interfaces affected, sequencing, risks, and test plan before making edits."
        ),
        AgentRoleSpec(
            handle = "researcher",
            title = "Deep Investigator",
            subtitle = "Inspect repo symbols, docs, and facts before deciding",
            directive = "[ROLE: @Researcher — Code & Fact Investigator]\n" +
                "Verify every file path, function signature, library version, and runtime constraint with evidence before recommending or editing."
        ),
        AgentRoleSpec(
            handle = "coder",
            title = "Clean Implementation Engineer",
            subtitle = "Write modular, minimal, production-safe code",
            directive = "[ROLE: @Coder — Implementation Specialist]\n" +
                "Deliver clean, idiomatic code with shared helpers, shallow nesting, early returns, and zero unrequested edits."
        ),
        AgentRoleSpec(
            handle = "reviewer",
            title = "Adversarial Senior Reviewer",
            subtitle = "Audit bugs, race conditions, security, and edge cases",
            directive = "[ROLE: @Reviewer — Adversarial Audit]\n" +
                "Critically examine the approach/code for hidden failure modes, race conditions, null/empty states, permission checks, and regressions."
        ),
        AgentRoleSpec(
            handle = "tester",
            title = "QA & Verification Engineer",
            subtitle = "Design runnable tests and edge-case assertions",
            directive = "[ROLE: @Tester — Verification & QA]\n" +
                "Produce focused test cases covering happy paths, invalid inputs, boundary values, and error recovery, then run and report actual pass/fail results."
        )
    )

    private val roleByHandle: Map<String, AgentRoleSpec> = roles.associateBy { it.handle.lowercase() }
    private val MENTION_REGEX = Regex("(?<=^|\\s)@(swarm|team|planner|researcher|coder|reviewer|tester)(?=\\s|$|[,!?:;](?:\\s|$))", RegexOption.IGNORE_CASE)
    private val EXPANSION_BLOCK = Regex("<(?:aura-expansion|antigem-expansion) command=\"[^\"]*\">[\\s\\S]*?</(?:aura-expansion|antigem-expansion)>")

    fun suggestions(query: String): List<AgentRoleSpec> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return roles
        return roles.filter { role ->
            role.handle.contains(q) ||
                role.title.lowercase().contains(q) ||
                role.subtitle.lowercase().contains(q)
        }
    }

    fun findRole(handle: String): AgentRoleSpec? = roleByHandle[handle.trim().removePrefix("@").lowercase()]

    private val EXPANSION_COMMAND_BLOCK = Regex("<(?:aura-expansion|antigem-expansion) command=\"([^\"]*)\">[\\s\\S]*?</(?:aura-expansion|antigem-expansion)>")

    fun collapseRoleMentions(text: String): String =
        if (!text.contains("<aura-expansion ") && !text.contains("<antigem-expansion ")) text
        else EXPANSION_COMMAND_BLOCK.replace(text) { it.groupValues[1] }

    /**
     * Expands `@swarm` / `@planner` / `@coder` / `@reviewer` / `@researcher` / `@tester` mentions
     * into collapsible `<aura-expansion command="@handle">...</aura-expansion>` directives,
     * leaving any text already inside an expansion block untouched.
     */
    fun expandRoleMentions(text: String): String {
        if (!text.contains('@')) return text
        val protectedRanges = EXPANSION_BLOCK.findAll(text).map { it.range }.toList()
        val matches = MENTION_REGEX.findAll(text).filter { m ->
            protectedRanges.none { r -> m.range.first in r }
        }.toList()
        if (matches.isEmpty()) return text

        val out = StringBuilder(text.length + 256)
        var last = 0
        for (m in matches) {
            val handle = m.groupValues[1].lowercase()
            val spec = roleByHandle[handle] ?: continue
            out.append(text, last, m.range.first)
            out.append("<${PromptExpansionCodec.TAG} command=\"@${spec.handle}\">\n")
            out.append(spec.directive)
            out.append("\n</${PromptExpansionCodec.TAG}>")
            last = m.range.last + 1
        }
        if (last == 0) return text
        out.append(text, last, text.length)
        return out.toString()
    }
}
