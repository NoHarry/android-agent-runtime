package cc.noharry.agent.kit.skills

import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsMemorySource
import cc.noharry.agent.vfs.VfsMount
import cc.noharry.agent.vfs.VfsMountMode
import cc.noharry.agent.vfs.VfsPath
import cc.noharry.agent.vfs.VfsWorkspaceManifest
import cc.noharry.agent.vfs.VfsWriteMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalAgentRuntimeApi::class)
class SkillRegistryTest {
    private fun memoryVfs(files: Map<String, String>): VfsFileSystem {
        val source = VfsMemorySource(initialFiles = files)
        val manifest = VfsWorkspaceManifest(
            schemaVersion = 1,
            vfsContractVersion = "1.0",
            bundleVersion = null,
            workspaceRoot = VfsPath("/"),
            mounts = listOf(VfsMount("root", "mem://root", VfsPath("/"), VfsMountMode.READ_WRITE, 0)),
        )
        return VfsFileSystem(manifest) { source }
    }

    @Test
    fun mergesWorkspaceAndHostSkillsWithSceneFiltering() = runTest {
        val vfs = memoryVfs(
            mapOf(
                ".agents/skills/git-hygiene/SKILL.md" to """
                    ---
                    description: "Verify git status before committing"
                    scenes: [coding, review]
                    ---
                    Always inspect diff before commit.
                """.trimIndent(),
                ".agents/skills/always-on/SKILL.md" to "# No frontmatter\nGeneral guidance.",
            ),
        )
        val registry = SkillRegistry(
            hostSkills = listOf(
                HostSkill(name = "host-ops", description = "Host runbook", scenes = listOf("ops"), skillMd = "# Ops"),
                HostSkill(name = "git-hygiene", description = "Shadowed host skill", skillMd = "# Host"),
            ),
            workspace = vfs,
        )

        val coding = registry.catalog(scene = "coding").skills.map { it.name }
        assertEquals(listOf("always-on", "git-hygiene"), coding)
        val ops = registry.catalog(scene = "ops").skills.map { it.name }
        assertEquals(listOf("always-on", "host-ops"), ops)

        assertTrue(registry.skillContent("git-hygiene", scene = "coding").orEmpty().contains("Always inspect diff"))
        assertNull(registry.skillContent("git-hygiene", scene = "ops"))
        assertEquals("# Ops", registry.skillContent("host-ops", scene = "ops"))
    }

    @Test
    fun contextContributorRespectsMaxCharsAndCacheInvalidation() = runTest {
        val vfs = memoryVfs(
            mapOf(".agents/skills/first/SKILL.md" to "---\ndescription: First skill\n---\nBody"),
        )
        val registry = SkillRegistry(workspace = vfs)
        val contributor = registry.asContextContributor()
        val req = ContextContributionRequest(SessionId("s1"), TurnId("t1"), maxChars = 40)

        val contribution = contributor.contribute(req)
        assertNotNull(contribution)
        assertEquals("kit-skills", contribution.namespace)
        assertTrue(contribution.systemBlocks.single().length <= 40)

        vfs.write("/.agents/skills/second/SKILL.md", "---\ndescription: Second skill\n---\nBody", VfsWriteMode.OVERWRITE)
        assertEquals(1, registry.catalog().skills.size)
        registry.invalidateCache()
        assertEquals(2, registry.catalog().skills.size)
    }
}
