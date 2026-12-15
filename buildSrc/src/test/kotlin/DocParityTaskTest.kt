import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DocParityTaskTest {
    @Test
    fun markdownLinksResolveExistingAndFlagBrokenTargets() {
        val root = Files.createTempDirectory("doc-parity-links").toFile()
        try {
            File(root, "tools/a2a").mkdirs()
            File(root, "tools/a2a/README.md").writeText("# A2A\n")
            File(root, "LICENSE").writeText("MIT\n")
            val doc = """
                See [A2A](a2a/README.md#section) and [License](../LICENSE) and [Web](https://example.com).
                Ignored in code: `[broken](missing/code.md)`
                ```md
                [ignored](missing/fenced.md)
                ```
                Real broken link: [Legacy](fixtures/legacy-0.5/README.md)
            """.trimIndent()
            val problems = DocParityTask.markdownLinkProblems(root, "tools/README.md", doc)
            assertEquals(1, problems.size)
            assertTrue(problems.single().contains("tools/README.md:6:"))
            assertTrue(problems.single().contains("fixtures/legacy-0.5/README.md"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun retiredPathsRejectUnmarkedReferencesAndAllowHistoricalNotes() {
        val doc = """
            Use `:agent-runtime-android:connectedDebugAndroidTest`.
            `agent-runtime` absorbed `agent-runtime-android` in 1.0.0.
            Retired `agent-runtime-android` is kept for historical context.
            See `fixtures/legacy-0.5` for old data.
        """.trimIndent()
        val problems = DocParityTask.retiredPathProblems("CONTRIBUTING.md", doc)
        assertEquals(2, problems.size)
        assertTrue(problems[0].contains("CONTRIBUTING.md:1:") && problems[0].contains("agent-runtime-android"))
        assertTrue(problems[1].contains("CONTRIBUTING.md:4:") && problems[1].contains("fixtures/legacy-0.5"))
    }

    @Test
    fun settingsParityDetectsMissingModulesFromAgentsAndMissingDirs() {
        val root = Files.createTempDirectory("doc-parity-settings").toFile()
        try {
            File(root, "agent-api").mkdirs()
            File(root, "samples/bench-jvm").mkdirs()
            val settings = """
                include(":agent-api")
                include(":samples:bench-jvm")
                include(":samples:ghost")
            """.trimIndent()
            val agents = "Modules: `agent-api`.\n"
            val problems = DocParityTask.settingsParityProblems(root, settings, agents)
            assertEquals(3, problems.size)
            assertTrue(problems.any { "':samples:bench-jvm'" in it && "AGENTS.md" in it })
            assertTrue(problems.any { "':samples:ghost'" in it && "does not exist" in it })
            assertTrue(problems.any { "':samples:ghost'" in it && "AGENTS.md" in it })

            File(root, "samples/ghost").mkdirs()
            val completeAgents = "Modules: `agent-api`, `bench-jvm`, `ghost`.\n"
            assertEquals(emptyList<String>(), DocParityTask.settingsParityProblems(root, settings, completeAgents))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun gitleaksPathsRejectStaleRegexesAndAcceptMatchingFiles() {
        val toml = """
            [[rules.allowlists]]
            paths = [
              '''^agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/HostViewGoldenOracle\.kt$''',
              '''^agent-runtime/src/test/kotlin/cc/noharry/agent/runtime/StaleTest\.kt$''',
            ]
        """.trimIndent()
        val repoFiles = listOf(
            "agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/HostViewGoldenOracle.kt",
        )
        val problems = DocParityTask.gitleaksPathProblems(repoFiles, toml)
        assertEquals(1, problems.size)
        assertTrue(problems.single().contains(".gitleaks.toml:4:"))
        assertTrue(problems.single().contains("StaleTest"))
    }
}
