import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceRulesTaskTest {
    private val patterns = listOf(
        Regex(
            """^\s*(?:public|private|protected|internal|open|abstract|final|sealed|companion|expect|actual|suspend|inline|noinline|crossinline|operator|infix|tailrec|override|external|\s)*""" +
                """fun\s+(?:<[^>{]+>\s+)?(?:[A-Za-z_][A-Za-z0-9_<>,?.\s]*\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""",
        ),
    )

    private fun matchName(line: String): String? = patterns.firstNotNullOfOrNull { it.find(line)?.groupValues?.get(1) }

    @Test
    fun recognizesKmpExpectActualSuspendAndExtensionFunctions() {
        assertTrue(matchName("actual suspend fun openStore(path: String): Unit {") == "openStore")
        assertTrue(matchName("internal expect fun syncDirectory(path: String) {") == "syncDirectory")
        assertTrue(matchName("private inline fun <T> List<T>.foldSafe(block: (T) -> Unit) {") == "foldSafe")
        assertTrue(matchName("override suspend fun close() {") == "close")
    }

    @Test
    fun doesNotMistakeClassDeclarationForFunction() {
        assertFalse(matchName("class Example(private val id: String) {") != null)
        val longPrivateClass = buildString {
            appendLine("package cc.noharry.agent.demo")
            appendLine("private class Example(private val id: String) {")
            repeat(60) { appendLine("    val v$it = $it") }
            appendLine("}")
        }
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Example.kt", longPrivateClass))
    }

    @Test
    fun trailingNewlineDoesNotCountAsExtraLine() {
        val exactLimit = buildString {
            appendLine("package cc.noharry.agent.demo")
            repeat(SourceRulesTask.MAX_FILE_LINES - 1) { appendLine("// line $it") }
        }
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Limit.kt", exactLimit))
    }

    @Test
    fun regexBraceRejectsBareClosingBraceAcrossCallForms() {
        val kt = """
            package cc.noharry.agent.sample
            val a = Regex("foo}")
            val b = Regex(${"\"\"\""}bar}${"\"\"\""})
            val c = "baz}".toRegex()
            val d = Regex(${"\"\"\""}\\{foo}${"\"\"\""})
            val e = Regex("\\\\}")
            val f = java.util.regex.Pattern.compile("qux}")
        """.trimIndent()
        val problems = SourceRulesTask.regexBraceProblems("agent-runtime/src/commonMain/kotlin/A.kt", kt)
        assertEquals(6, problems.size)
        assertTrue(problems.all { "unescaped '}'" in it && "Android ICU" in it })
        assertTrue(problems[0].contains(":2:"))
        assertTrue(problems[5].contains(":7:"))
    }

    @Test
    fun regexBraceAllowsValidQuantifiersEscapesCharClassesAndInterpolations() {
        val kt = """
            package cc.noharry.agent.sample
            val key = "id"
            val q1 = Regex("[0-9a-f]{64}")
            val q2 = Regex(${"\"\"\""}\d{1,3}\.\d{2,4}${"\"\"\""})
            val q3 = Regex(${"\"\"\""}\n{3,}${"\"\"\""})
            val esc1 = Regex("\\}")
            val esc2 = Regex(${"\"\"\""}\$\{([A-Za-z]{1,8})\}${"\"\"\""})
            val cls = Regex(${"\"\"\"\""}${"$"}key"\s*:\s*([^,}\]]+)${"\"\"\""})
            val interp = Regex(${"\"\"\""}(?i)\b(Basic)\s+(${"$"}{key.length})${"\"\"\""})
            val unicode = Regex(${"\"\"\""}\p{L}+${"\"\"\""})
            val quoted = Regex(${"\"\"\""}\Qa}b\E${"\"\"\""})
            val lit = Regex("a}b", RegexOption.LITERAL)
        """.trimIndent()
        assertEquals(emptyList<String>(), SourceRulesTask.regexBraceProblems("agent-runtime/src/commonMain/kotlin/Good.kt", kt))
        val testOnly = """
            package cc.noharry.agent.sample
            val okInTests = Regex("a}b")
        """.trimIndent()
        assertEquals(emptyList<String>(), SourceRulesTask.regexBraceProblems("agent-runtime/src/jvmTest/kotlin/GoodTest.kt", testOnly))
    }

    @Test
    fun providerConcurrencyRejectsMissingOverrideAndAcceptsExplicitOrDelegated() {
        val bad = """
            package cc.noharry.agent.demo
            class MissingProvider : ToolProvider {
                override val providerId = "x"
            }
            object MissingModel : ModelClient {
                override suspend fun generate() = Unit
            }
        """.trimIndent()
        val problems = SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Bad.kt", bad)
        assertEquals(2, problems.size)
        assertTrue(problems[0].contains("MissingProvider") && problems[0].contains("ToolProvider"))
        assertTrue(problems[1].contains("MissingModel") && problems[1].contains("ModelClient"))

        val good = """
            package cc.noharry.agent.demo
            abstract class BaseProvider : ToolProvider
            class BodyProvider : McpClientProvider {
                override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            }
            class CtorProvider(
                override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized(),
            ) : ExecEngine
            class DelegatingProvider(private val d: ToolProvider) : ToolProvider by d
        """.trimIndent()
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Good.kt", good))
    }

    @Test
    fun packagePrefixEnforcesNamespaceWithA2aVendoredAllowlist() {
        val bad = "package com.example.rogue\nclass Rogue\n"
        val badProblems = SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Rogue.kt", bad)
        assertEquals(1, badProblems.size)
        assertTrue(badProblems.single().contains("cc.noharry.agent.*"))

        val missing = "class NoPackage\n"
        assertEquals(1, SourceRulesTask.checkSource("samples/minimal/src/main/kotlin/NoPackage.kt", missing).size)

        val goodRoot = "package cc.noharry.agent\nclass RootType\n"
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-api/src/commonMain/kotlin/RootType.kt", goodRoot))

        val vendored = "package org.a2aproject.sdk.util;\npublic class Assert {}\n"
        assertEquals(
            emptyList<String>(),
            SourceRulesTask.checkSource("agent-a2a/src/main/java/org/a2aproject/sdk/util/Assert.java", vendored),
        )
        assertEquals(
            1,
            SourceRulesTask.checkSource("agent-a2a/src/main/java/cc/noharry/Other.java", vendored).size,
        )
    }

    @Test
    fun strictStdoutRejectsMainPrintsWhileRespectingMethodCallsAndSamples() {
        val bad = """
            package cc.noharry.agent.demo
            fun noisy() {
                println("hello")
                System.out.print("world")
                System.out.println("again")
            }
        """.trimIndent()
        val problems = SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Noisy.kt", bad)
        assertEquals(3, problems.size)

        val good = """
            package cc.noharry.agent.demo
            fun quiet(writer: java.io.PrintWriter) {
                writer.println("to writer")
                // println("in comment")
                val doc = "println(\"in string\")"
            }
        """.trimIndent()
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Quiet.kt", good))

        val sample = """
            package cc.noharry.agent.sample
            fun main() {
                println("sample output")
            }
        """.trimIndent()
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("samples/minimal/src/main/kotlin/Main.kt", sample))
    }

    @Test
    fun internalAppServerApiRejectedInMainSourcesOutsideAppServer() {
        val bad = """
            package cc.noharry.agent.other
            import cc.noharry.agent.appserver.InternalAppServerApi
            @OptIn(InternalAppServerApi::class)
            fun leak() = Unit
        """.trimIndent()
        val problems = SourceRulesTask.checkSource("agent-app-models/src/commonMain/kotlin/Leak.kt", bad)
        assertEquals(2, problems.size)
        assertTrue(problems.all { "@InternalAppServerApi is for other modules' tests only" in it })

        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-app-models/src/jvmTest/kotlin/OkTest.kt", bad))
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-app-server/src/commonMain/kotlin/Internal.kt", bad))
    }
}
