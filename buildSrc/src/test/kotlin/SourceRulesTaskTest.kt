import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceRulesTaskTest {
    @Test
    fun recognizesAnnotatedAndMultilineFunctionsAndRejectsOversizedOnes() {
        val annotated = buildString {
            appendLine("package cc.noharry.agent.demo")
            appendLine("@Test fun oversizedAnnotated() {")
            repeat(50) { appendLine("    val x$it = $it") }
            appendLine("}")
        }
        val annotatedProblems = SourceRulesTask.checkSource("agent-runtime/src/jvmTest/kotlin/A.kt", annotated)
        assertEquals(1, annotatedProblems.size)
        assertTrue(annotatedProblems.single().contains("oversizedAnnotated"))

        val multiline = buildString {
            appendLine("package cc.noharry.agent.demo")
            appendLine("internal suspend fun oversizedMultiline(")
            appendLine("    a: Int,")
            appendLine("): Unit {")
            repeat(49) { appendLine("    val y$it = a + $it") }
            appendLine("}")
        }
        val multilineProblems = SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/B.kt", multiline)
        assertEquals(1, multilineProblems.size)
        assertTrue(multilineProblems.single().contains("oversizedMultiline"))
    }

    @Test
    fun doesNotMistakeClassDeclarationOrInterfaceMethodForOversizedFunction() {
        val longPrivateClass = buildString {
            appendLine("package cc.noharry.agent.demo")
            appendLine("private class Example(private val id: String) {")
            repeat(60) { appendLine("    val v$it = $it") }
            appendLine("}")
        }
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Example.kt", longPrivateClass))

        val iface = buildString {
            appendLine("package cc.noharry.agent.demo")
            appendLine("interface Service {")
            appendLine("    fun abstractOp(x: Int)")
            appendLine("    fun small(): Int {")
            repeat(10) { appendLine("        val v$it = $it") }
            appendLine("        return 0")
            appendLine("    }")
            appendLine("}")
        }
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Iface.kt", iface))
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
    fun regexBraceRejectsBareClosingBraceAcrossCallFormsTrimIndentParensAndComments() {
        val kt = """
            package cc.noharry.agent.sample
            val a = Regex("foo}")
            val b = Regex(${"\"\"\""}bar}${"\"\"\""}.trimIndent())
            val c = ("x" + "}").toRegex()
            val d = Regex("x}", /* LITERAL */ RegexOption.IGNORE_CASE)
            val e = Regex("\\\\}")
            val f = java.util.regex.Pattern.compile("qux}")
            val g = Regex("[a[b]]}")
        """.trimIndent()
        val problems = SourceRulesTask.regexBraceProblems("agent-runtime/src/commonMain/kotlin/A.kt", kt)
        assertEquals(7, problems.size)
        assertTrue(problems.all { "unescaped '}'" in it && "Android ICU" in it })
    }

    @Test
    fun regexBraceAllowsValidQuantifiersNestedCharClassesEscapesAndLiteralOption() {
        val kt = """
            package cc.noharry.agent.sample
            val key = "id"
            val q1 = Regex("[0-9a-f]{64}")
            val q2 = Regex(${"\"\"\""}\d{1,3}\.\d{2,4}${"\"\"\""})
            val q3 = Regex(${"\"\"\""}\n{3,}${"\"\"\""})
            val esc = Regex(${"\"\"\""}\$\{([A-Za-z]{1,8})\}${"\"\"\""})
            val cls = Regex(${"\"\"\"\""}${"$"}key"\s*:\s*([^,}\]]+)${"\"\"\""})
            val nested = Regex("[a[b]}]")
            val interp = Regex(${"\"\"\""}(?i)\b(Basic)\s+(${"$"}{key.length})${"\"\"\""})
            val unicode = Regex(${"\"\"\""}\p{L}+${"\"\"\""})
            val quoted = Regex(${"\"\"\""}\Qa}b\E${"\"\"\""})
            val lit = Regex("a}b", RegexOption.LITERAL)
        """.trimIndent()
        assertEquals(emptyList<String>(), SourceRulesTask.regexBraceProblems("agent-runtime/src/commonMain/kotlin/Good.kt", kt))
    }

    @Test
    fun providerConcurrencyHandlesAnnotationsMultilineByAndNestedBlockComments() {
        val bad = """
            package cc.noharry.agent.demo
            @Suppress("unused")
            class AnnotatedMissing : ToolProvider {
                /* outer /* inner */ override val providerConcurrency = ProviderConcurrencyDeclaration.serialized() */
                override val providerId = "x"
            }
            @Suppress("unused") class SameLineAnnotatedMissing : ModelClient {
                override suspend fun generate() = Unit
            }
        """.trimIndent()
        val problems = SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Bad.kt", bad)
        assertEquals(2, problems.size)
        assertTrue(problems[0].contains("AnnotatedMissing"))
        assertTrue(problems[1].contains("SameLineAnnotatedMissing"))

        val good = """
            package cc.noharry.agent.demo
            internal class MultilineDelegate(
                private val delegate: ToolProvider,
            ) : ToolProvider
                by delegate {
                override val providerId = "renamed"
            }
            class CtorProvider(
                override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized(),
            ) : ExecEngine
        """.trimIndent()
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Good.kt", good))
    }

    @Test
    fun packagePrefixValidatesCompleteSegmentsBackticksAndVendoredAllowlist() {
        assertEquals(1, SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/A.kt", "package cc.noharry.agent\$rogue\nclass A\n").size)
        assertEquals(1, SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/B.kt", "package `com.bad`.demo\nclass B\n").size)
        assertEquals(
            emptyList<String>(),
            SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/C.kt", "package cc.noharry.agent.`in`.demo\nclass C\n"),
        )
        assertEquals(
            emptyList<String>(),
            SourceRulesTask.checkSource(
                "agent-a2a/src/main/java/org/a2aproject/sdk/util/Assert.java",
                "package org.a2aproject.sdk.util;\npublic class Assert {}\n",
            ),
        )
    }

    @Test
    fun strictStdoutCatchesAllFormsInterpolationsAndMultilineWhileRespectingWriters() {
        val bad = """
            package cc.noharry.agent.demo
            fun noisy() {
                print("a")
                println("b")
                kotlin.io.print("c")
                kotlin.io.println("d")
                System.out.printf("%s", "e")
                System.out
                    .println("f")
                val s = "${"$"}{println("g")}"
            }
        """.trimIndent()
        val problems = SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Noisy.kt", bad)
        assertEquals(7, problems.size)

        val good = """
            package cc.noharry.agent.demo
            fun quiet(writer: java.io.PrintWriter) {
                writer.print("ok")
                writer.println("ok")
                val escaped = "\${"$"}{println(1)}"
                val plain = "println(1)"
            }
        """.trimIndent()
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Quiet.kt", good))
    }

    @Test
    fun internalAppServerApiRejectsMarkerAndJavaTestLevelSymbolRefsOutsideServer() {
        val levels = """
            cc.noharry.agent.appserver.server.AppServerTesting | test | android | object AppServerTesting
            cc.noharry.agent.appserver.server.AppServerTesting.reset | test | android | fun reset()
            cc.noharry.agent.appserver.server.PluginDiscovery | host | android | object PluginDiscovery
            cc.noharry.agent.appserver.server.PluginDiscovery.find | test | android | fun find()
        """.trimIndent()
        val symbols = SourceRulesTask.parseTestLevelApiSymbols(levels)

        val javaLeak = """
            package cc.noharry.agent.other;
            class JavaLeak {
                void leak() {
                    cc.noharry.agent.appserver.server.AppServerTesting.INSTANCE.reset();
                    cc.noharry.agent.appserver.server.PluginDiscovery.INSTANCE.find();
                }
            }
        """.trimIndent()
        val problems = SourceRulesTask.checkSource("agent-app-models/src/androidMain/java/JavaLeak.java", javaLeak, symbols)
        assertEquals(2, problems.size)
        assertTrue(problems[0].contains("AppServerTesting"))
        assertTrue(problems[1].contains("PluginDiscovery.find"))

        assertEquals(
            emptyList<String>(),
            SourceRulesTask.checkSource("agent-app-models/src/jvmTest/java/JavaLeakTest.java", javaLeak, symbols),
        )
        assertEquals(
            emptyList<String>(),
            SourceRulesTask.checkSource("agent-app-server/src/androidMain/java/ServerUse.java", javaLeak, symbols),
        )
    }
}
