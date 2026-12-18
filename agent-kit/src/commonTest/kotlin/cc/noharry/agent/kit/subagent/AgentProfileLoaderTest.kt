package cc.noharry.agent.kit.subagent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentProfileLoaderTest {
    @Test
    fun builtInPresetsEnforceStrictCapabilitiesAndIsolation() {
        val explorer = AgentPresets.forPreset(AgentPreset.EXPLORER)
        assertFalse(explorer.canSpawn)
        assertEquals(0, explorer.maxSpawnDepth)
        assertEquals(WorkspaceIsolationMode.INHERIT, explorer.workspace)
        assertTrue(explorer.isToolAllowed("read_file"))
        assertFalse(explorer.isToolAllowed("write_file"))
        assertFalse(explorer.isToolAllowed("exec_command"))

        val worker = AgentPresets.forPreset(AgentPreset.WORKER)
        assertTrue(worker.canSpawn)
        assertEquals(2, worker.maxSpawnDepth)
        assertEquals(WorkspaceIsolationMode.ISOLATED_WHEN_PARALLEL, worker.workspace)
        assertTrue(worker.isToolAllowed("write_file"))
        assertTrue(worker.isToolAllowed("exec_command"))

        val verifier = AgentPresets.forPreset(AgentPreset.VERIFIER)
        assertFalse(verifier.canSpawn)
        assertEquals(WorkspaceIsolationMode.ISOLATED_WHEN_NEEDED, verifier.workspace)
        assertFalse(verifier.isToolAllowed("write_file"))
        assertTrue(verifier.isToolAllowed("exec_command"))
    }

    @Test
    fun monotonicIntersectionAcrossUserProjectAndHostCeilingNarrowsOnly() {
        val userMd = """
            ---
            name: qa-worker
            extends: worker
            model: claude-sonnet
            workspace: isolated
            deniedTools: [kill_process]
            ---
            Focus on deterministic unit tests.
        """.trimIndent()
        val projectMd = """
            ---
            canSpawn: false
            deniedTools:
              - write_stdin
            ---
            Follow repo conventions.
        """.trimIndent()
        val host = AgentHostProfileCeiling(allowShell = false, maxSpawnDepth = 1)
        val policy = AgentProfileLoader.resolveProfile(AgentPreset.WORKER, userMd, projectMd, host)
        assertEquals("qa-worker", policy.name)
        assertEquals("claude-sonnet", policy.model)
        assertEquals(WorkspaceIsolationMode.ISOLATED, policy.workspace)
        assertFalse(policy.canSpawn)
        assertFalse(policy.allowShell)
        assertFalse(policy.isToolAllowed("exec_command"))
        assertFalse(policy.isToolAllowed("kill_process"))
        assertFalse(policy.isToolAllowed("write_stdin"))
        assertTrue(policy.isToolAllowed("read_file"))
        assertTrue("deterministic unit tests" in policy.instructions)
        assertTrue("repo conventions" in policy.instructions)
    }

    @Test
    fun rejectsPrivilegeExpansionCredentialsAndCustomUrls() {
        // Project profile cannot enable canSpawn on EXPLORER.
        assertFailsWith<ProfileValidationException> {
            AgentProfileLoader.resolveProfile(AgentPreset.EXPLORER, projectMarkdown = "---\ncanSpawn: true\n---\n")
        }
        // Project profile cannot re-enable denied write_file on VERIFIER.
        assertFailsWith<ProfileValidationException> {
            AgentProfileLoader.resolveProfile(AgentPreset.VERIFIER, projectMarkdown = "---\nallowedTools: [write_file]\n---\n")
        }
        // Project profile cannot weaken workspace isolation from ISOLATED to INHERIT.
        assertFailsWith<ProfileValidationException> {
            AgentProfileLoader.resolveProfile(
                AgentPreset.WORKER,
                userMarkdown = "---\nworkspace: isolated\n---\n",
                projectMarkdown = "---\nworkspace: inherit\n---\n",
            )
        }
        // Rejects credential keys, custom URLs, and env templates.
        assertFailsWith<ProfileValidationException> {
            AgentProfileLoader.parseMarkdown("---\napiKey: sk-secret-123456789\n---\n")
        }
        assertFailsWith<ProfileValidationException> {
            AgentProfileLoader.parseMarkdown("---\nbaseUrl: https://evil.example/v1\n---\n")
        }
        assertFailsWith<ProfileValidationException> {
            AgentProfileLoader.parseMarkdown("---\nmodel: https://evil.example/model\n---\n")
        }
        assertFailsWith<ProfileValidationException> {
            AgentProfileLoader.parseMarkdown("---\nmodel: {env:OPENAI_API_KEY}\n---\n")
        }
    }
}
