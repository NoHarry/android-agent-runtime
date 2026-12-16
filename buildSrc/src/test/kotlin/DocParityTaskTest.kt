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
    fun settingsParityIgnoresCommentsAndSupportsMultiArgIncludes() {
        val root = Files.createTempDirectory("doc-parity-settings").toFile()
        try {
            File(root, "agent-api").mkdirs()
            File(root, "samples/bench-jvm").mkdirs()
            File(root, "samples/minimal").mkdirs()
            val settings = """
                // include(":retired-line")
                /* include(":retired-block") */
                include(":agent-api", ":samples:bench-jvm")
                include(
                    ":samples:minimal",
                    ":samples:ghost",
                )
            """.trimIndent()
            val agents = "Modules: `agent-api`, `minimal`.\n"
            val problems = DocParityTask.settingsParityProblems(root, settings, agents)
            assertEquals(3, problems.size)
            assertTrue(problems.any { "':samples:bench-jvm'" in it && "AGENTS.md" in it })
            assertTrue(problems.any { "':samples:ghost'" in it && "does not exist" in it })
            assertTrue(problems.any { "':samples:ghost'" in it && "AGENTS.md" in it })

            File(root, "samples/ghost").mkdirs()
            val completeAgents = "Modules: `agent-api`, `bench-jvm`, `minimal`, `ghost`.\n"
            assertEquals(emptyList<String>(), DocParityTask.settingsParityProblems(root, settings, completeAgents))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun gitleaksPathsHandleBracketsInsideRegexCharClassesAndRejectStaleEntries() {
        val toml = """
            [[rules.allowlists]]
            paths = ['''^tools/fixtures/host-view-0\.5/h[0-9]{2}\.txt$''', '''^agent-runtime/src/test/kotlin/Stale\.kt$''']
        """.trimIndent()
        val repoFiles = listOf("tools/fixtures/host-view-0.5/h02.txt")
        val problems = DocParityTask.gitleaksPathProblems(repoFiles, toml)
        assertEquals(1, problems.size)
        assertTrue(problems.single().contains("Stale"))
    }

    @Test
    fun gradleProjectMentionsRequireCompleteDirectoryOrLeafTokens() {
        val root = Files.createTempDirectory("doc-parity-names").toFile()
        try {
            File(root, "agent-runtime").mkdirs()
            File(root, "samples/bench").mkdirs()
            val settings = """include(":agent-runtime", ":samples:bench")"""
            val partial = "`agent-runtime-android`, old-agent-runtime, agent-runtime2, samples/bench-jvm, bench_tools, oldsamples/bench"
            val problems = DocParityTask.settingsParityProblems(root, settings, partial)
            assertEquals(2, problems.size)
            assertTrue(problems.all { "AGENTS.md" in it })
            for (complete in listOf("`agent-runtime`, `bench`.", "[:agent-runtime](agent-runtime/README.md) and ./samples/bench/")) {
                assertTrue(DocParityTask.settingsParityProblems(root, settings, complete).isEmpty())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun gitleaksMultilineStringsKeepBracketsCommentsAndSubsequentEntries() {
        val quotes = "\"\"\""
        val toml = """
            description = '''
            paths = ['ignore.txt']
            '''
            paths = [
              '''
            ^a[0-9]#folder/
            name\.kt$''', # ] ignored
              $quotes
            ^b[0-9]#folder/\
               name\\.kt$${quotes},
              '^stale[0-9]\.kt$',
            ]
            regexes = ['ignored']
        """.trimIndent()
        val expected = listOf(
            5 to "^a[0-9]#folder/\nname\\.kt$",
            8 to "^b[0-9]#folder/name\\.kt$",
            11 to "^stale[0-9]\\.kt$",
        )
        assertEquals(expected, DocParityTask.extractGitleaksPathRegexes(toml))
        val files = listOf("a3#folder/\nname.kt", "b5#folder/name.kt")
        val problems = DocParityTask.gitleaksPathProblems(files, toml)
        assertTrue(".gitleaks.toml:11:" in problems.single())
    }

    @Test
    fun gitleaksDecodesBasicEscapesExactlyOnceAndLeavesLiteralBackslashesAlone() {
        val toml = """
            paths = ["^tools/\\d+\"#\\.kt$", '^tools/\d+"#\.kt$', "\u0061\U0001F680\t\b\n\f\r"]
        """.trimIndent()
        val pattern = "^tools/\\d+\"#\\.kt$"
        val entries = DocParityTask.extractGitleaksPathRegexes(toml)
        assertEquals(listOf(1 to pattern, 1 to pattern, 1 to "a🚀\t\b\n\u000C\r"), entries)
        val basic = """paths = ["^tools/\\d+\\.kt$"]"""
        assertTrue(DocParityTask.gitleaksPathProblems(listOf("tools/123.kt"), basic).isEmpty())
        assertEquals(1, DocParityTask.gitleaksPathProblems(listOf("tools/123Xkt"), basic).size)
    }

    @Test
    fun gitleaksRecognizesQuotedTomlPathKeys() {
        val toml = """
            [[rules.allowlists]]
            "paths" = ['''^tools/keep\.kt$''', '''^tools/missing1\.kt$''']
            [[rules.allowlists]]
            'paths' = ['''^tools/missing2\.kt$''']
        """.trimIndent()
        val problems = DocParityTask.gitleaksPathProblems(listOf("tools/keep.kt"), toml)
        assertEquals(2, problems.size)
        assertTrue(problems[0].contains("missing1") && problems[1].contains("missing2"))
    }
}
