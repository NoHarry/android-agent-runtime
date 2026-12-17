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

    @Test
    fun measuresExpressionBodiesThroughTheLastCallWithoutAbsorbingTheNextDeclaration() {
        val path = "agent-runtime/src/jvmTest/kotlin/Expressions.kt"
        val code = buildString {
            appendLine("package cc.noharry.agent.demo")
            appendLine("fun tiny() = \"text\"")
            appendLine("fun exact() = runBlocking {")
            repeat(48) { appendLine("    work()") }
            appendLine("}")
            appendLine("fun oversized() = runBlocking {")
            repeat(49) { appendLine("    work()") }
            appendLine("}")
            appendLine("fun chained() =")
            appendLine("    listOf(")
            repeat(46) { appendLine("        $it,") }
            appendLine("    )")
            appendLine("    .map { it }")
            appendLine("    .single()")
            appendLine("fun branch() = if (ready())")
            appendLine("    runBlocking {")
            repeat(48) { appendLine("        work()") }
            appendLine("    } else Unit")
        }
        val problems = SourceRulesTask.checkSource(path, code)
        assertEquals(3, problems.size)
        assertTrue("oversized spans 51 lines" in problems[0])
        assertTrue("chained spans 51 lines" in problems[1])
        assertTrue("branch spans 51 lines" in problems[2])
    }

    @Test
    fun packagePrivateJavaMethodsStillCountFromTheAnnotatedDeclaration() {
        val path = "agent-runtime/src/main/java/Worker.java"
        val code = buildString {
            appendLine("package cc.noharry.agent.demo;")
            appendLine("class Worker {")
            appendLine("    @Deprecated void oversized() {")
            repeat(49) { appendLine("        work();") }
            appendLine("    }")
            appendLine("}")
        }
        val problems = SourceRulesTask.checkSource(path, code)
        assertTrue("$path:3: function oversized spans 51 lines" in problems.single())
    }

    @Test
    fun legacyLengthLimitBelongsToOneSignatureAndEnclosingTypeOnly() {
        val path = "agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/SampleLongTest.kt"
        val ratchets = mapOf("$path::SampleLongTest::h14_cancel()" to 56)
        fun function(params: String, lines: Int) = buildString {
            appendLine("    @Test fun h14_cancel($params) {")
            repeat(lines - 2) { appendLine("        work()") }
            appendLine("    }")
        }
        fun source(owner: String, functions: String) =
            "package cc.noharry.agent.runtime\nclass $owner {\n$functions}\n"
        val original = function("", 56)
        val overloaded = source("SampleLongTest", original + function("value: String", 51))
        val cleanOverloaded = SourceSanitizer.withoutAnnotations(SourceSanitizer.sanitize(overloaded + "class Other {\n$original}\n", isKotlin = true))
        val problems = FunctionLengthChecker.problems(path, cleanOverloaded, isKotlin = true, ratchets = ratchets)
        assertEquals(2, problems.size)
        assertTrue(problems.all { "above 50" in it })
        val grown = source("SampleLongTest", function("", 57))
        val cleanGrown = SourceSanitizer.withoutAnnotations(SourceSanitizer.sanitize(grown, isKotlin = true))
        assertTrue("ratchet 56" in FunctionLengthChecker.problems(path, cleanGrown, isKotlin = true, ratchets = ratchets).single())
    }

    @Test
    fun existingExpressionRatchetDistinguishesSameArityParameterTypesAndReceivers() {
        val path = "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/runtime/SampleExpr.kt"
        val ratchets = mapOf("$path::<top>::encodeRunMetaJson(RunMeta)" to 58)
        val code = buildString {
            appendLine("package cc.noharry.agent.runtime")
            for (decl in listOf("encodeRunMetaJson(meta: RunMeta)", "encodeRunMetaJson(meta: Int)", "T.encodeRunMetaJson(meta: RunMeta)")) {
                appendLine("internal fun $decl: String = buildJsonObject {")
                repeat(56) { appendLine("    work()") }
                appendLine("}")
            }
        }
        val clean = SourceSanitizer.withoutAnnotations(SourceSanitizer.sanitize(code, isKotlin = true))
        val problems = FunctionLengthChecker.problems(path, clean, isKotlin = true, ratchets = ratchets)
        assertEquals(2, problems.size)
        assertTrue(problems.all { "encodeRunMetaJson spans 58 lines" in it })
    }

    @Test
    fun javaStaticInstanceImportResolvesOnlyTheImportedOwner() {
        val path = "agent-app-models/src/main/java/Leak.java"
        val owner = "cc.noharry.agent.appserver.server.PluginDiscovery"
        val symbols = SourceRulesTask.parseTestLevelApiSymbols("$owner.find | test | android | fun find()")
        val code = """
            package cc.noharry.agent.demo;
            import static $owner.INSTANCE;
            class Leak {
                void use() {
                    INSTANCE.find();
                    INSTANCE.other();
                    Other.INSTANCE.find();
                }
            }
        """.trimIndent()
        for (symbol in listOf("INSTANCE", "*")) {
            val problems = SourceRulesTask.checkSource(path, code.replace("INSTANCE;", "$symbol;"), symbols)
            assertTrue("$path:5:" in problems.single() && "PluginDiscovery.find" in problems.single())
        }
        assertTrue(SourceRulesTask.checkSource(path, code.replace(owner, "another.PluginDiscovery"), symbols).isEmpty())
    }

    @Test
    fun androidReleaseAndDebugUseAllProductionChecks() {
        val code = """
            package cc.noharry.agent.demo
            @InternalAppServerApi class Worker : ToolProvider {
                fun work() = println(Regex("}"))
            }
        """.trimIndent()
        for (variant in listOf("release", "debug")) {
            val path = "agent-runtime/src/$variant/kotlin/Worker.kt"
            val problems = SourceRulesTask.checkSource(path, code)
            assertEquals(4, problems.size)
            for (rule in listOf("Android ICU", "stdout", "providerConcurrency", "@InternalAppServerApi")) {
                assertTrue(problems.any { rule in it })
            }
            assertTrue(SourceRulesTask.isMainSource("agent-runtime/src/$variant/java/Worker.java"))
        }
        for (variant in listOf("testDebug", "testRelease", "androidTest", "androidHostTest")) {
            assertTrue(SourceRulesTask.checkSource("agent-runtime/src/$variant/kotlin/Worker.kt", code).isEmpty())
        }
    }

    @Test
    fun providerHeadersSkipBalancedAnnotationArgumentsAndAcceptSplitDelegation() {
        val code = """
            package cc.noharry.agent.demo
            @Deprecated("old", ReplaceWith("New()")) class Worker : ToolProvider
            @Deprecated(
                "(", ReplaceWith(")"),
            ) internal class Manager : ExecEngine
            class Wrapper(delegate: ToolProvider) : ToolProvider
                by
                delegate
            class Tabbed(delegate: ToolProvider) : ToolProvider
                by${'\t'}delegate
            class Mixed(delegate: ToolProvider) : ToolProvider
                by /* delegates only this interface */
                delegate, ModelClient
        """.trimIndent()
        val problems = SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Worker.kt", code)
        assertEquals(3, problems.size)
        assertTrue("Worker implementing ToolProvider" in problems[0])
        assertTrue("Manager implementing ExecEngine" in problems[1])
        assertTrue("Mixed implementing ModelClient" in problems[2])
    }

    @Test
    fun strictStdoutResolvesKotlinAliasesAndCallableReferencesButAllowsBoundWriters() {
        val code = """
            package cc.noharry.agent.demo
            import kotlin.io.println as say
            import kotlin.io.print as writeOut
            import other.print as log
            fun output(writer: PrintWriter) {
                list.forEach(::println)
                list.forEach(::print)
                say("bad")
                writeOut("bad")
                list.forEach(::say)
                list.forEach(::writeOut)
                list.forEach(System.out::println)
                list.forEach(writer::println)
                list.forEach(writer ::println)
                list.forEach(getWriter()::println)
                list.forEach(writer::print)
                list.forEach(::log)
                writer.say("ok")
                log("ok")
            }
        """.trimIndent()
        val problems = SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Output.kt", code)
        assertEquals((6..12).toList(), problems.map { it.split(':')[1].toInt() })
        assertTrue(SourceRulesTask.checkSource("samples/demo/src/main/kotlin/Output.kt", code).isEmpty())
    }

    @Test
    fun regexScanRecursesIntoTemplatesOnceAndPreservesSourceLines() {
        val quote = "\"\"\""
        val code = """
            val outer = "${'$'}{Regex("}").matches(text)}"
            val nested = $quote${'$'}{run {
                /* } */ "${'$'}{java.util.regex.Pattern.compile("}")}"
            }}$quote
            val argument = Regex("safe${'$'}{("}" + "x").toRegex()}")
            val escaped = "\${'$'}{Regex(\"}\")}"
            val safe = "${'$'}{Regex("a{2}").matches("}")}"
            val ignored = "${'$'}{Regex("}", RegexOption.LITERAL)}"
            val two = "${'$'}{Regex("}")} ${'$'}{"}".toRegex()}"
        """.trimIndent()
        val problems = SourceRulesTask.regexBraceProblems("agent-runtime/src/commonMain/kotlin/Templates.kt", code)
        assertEquals(listOf(1, 3, 5, 9, 9), problems.map { it.split(':')[1].toInt() })
    }

    @Test
    fun toRegexUsesOneReceiverUnlessConcatenationIsParenthesized() {
        val code = """
            val a = "}" + "good".toRegex()
            val b = "\\" + "}".toRegex()
            val c = ("}" + "good").toRegex()
            val d = ("\\" + "}").toRegex()
            val e = ("}") + ("good").toRegex()
            val f = "prefix" + ("}" + "x").toRegex()
            val g = Regex("\\" + "}")
            val h = "}" + "}".toRegex(RegexOption.LITERAL)
        """.trimIndent()
        val problems = SourceRulesTask.regexBraceProblems("agent-runtime/src/commonMain/kotlin/Receivers.kt", code)
        assertEquals(listOf(2, 3, 6), problems.map { it.split(':')[1].toInt() })
    }

    @Test
    fun regexScanFindsNamedPatternAndMarginPrefixAndHonorsLiteralInEitherOrder() {
        val code = """
            val a = Regex(option = RegexOption.IGNORE_CASE, pattern = "}")
            val b = Regex(options = setOf(RegexOption.LITERAL, RegexOption.IGNORE_CASE), pattern = "}")
            val c = Regex(pattern = "}", option = RegexOption.LITERAL)
            val d = Regex(options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
                /* LITERAL */ pattern /* comment */ = "x" + "}")
            val e = Regex("#}".trimMargin(marginPrefix = "#"))
            val f = "#}".trimMargin(marginPrefix = "#").toRegex()
            val g = Regex("}x".trimMargin(marginPrefix = "}"))
            val h = Regex("#a{2}".trimMargin(marginPrefix = "#"))
        """.trimIndent()
        val problems = SourceRulesTask.regexBraceProblems("agent-runtime/src/commonMain/kotlin/NamedArgs.kt", code)
        assertEquals(listOf(1, 5, 6, 7), problems.map { it.split(':')[1].toInt() })
    }

    @Test
    fun regexScanDistinguishesCallArgsNegatedLiteralAndJavaTextBlocks() {
        val kt = """
            package cc.noharry.agent.demo
            val safeEscape = Regex.escape("}").toRegex()
            val badSubtracted = Regex("}", setOf(RegexOption.IGNORE_CASE) - RegexOption.LITERAL)
            val badMinus = Regex("}", opts.minus(RegexOption.LITERAL))
            val badParens = ("}").toRegex()
            val badReturn = run { return@run ("}").toRegex() }
        """.trimIndent()
        val ktProblems = SourceRulesTask.regexBraceProblems("agent-runtime/src/commonMain/kotlin/Edge.kt", kt)
        assertEquals(listOf(3, 4, 5, 6), ktProblems.map { it.split(':')[1].toInt() })

        val q = "\"\"\""
        val java = """
            package cc.noharry.agent.demo;
            import java.util.regex.Pattern;
            class Patterns {
                Pattern bad = Pattern.compile($q
                    foo}
                    $q);
                Pattern good = Pattern.compile($q
                    foo\\}
                    $q);
                Pattern maskedOut = Pattern.compile("bar}", flags & ~Pattern.LITERAL);
            }
        """.trimIndent()
        val javaProblems = SourceRulesTask.regexBraceProblems("agent-runtime/src/main/java/Patterns.java", java)
        assertEquals(listOf(4, 10), javaProblems.map { it.split(':')[1].toInt() })
    }

    @Test
    fun functionLengthHandlesJavaRecordsThrowsGenericsStarReceiversAndElvis() {
        val java = buildString {
            appendLine("package cc.noharry.agent.demo;")
            appendLine("public record LongRecord(String name) {")
            repeat(55) { appendLine("    static final int V$it = $it;") }
            appendLine("}")
            appendLine("class Loader {")
            appendLine("    void load()")
            appendLine("        throws java.io.IOException {")
            repeat(49) { appendLine("        step($it);") }
            appendLine("    }")
            appendLine("}")
        }
        val javaProblems = SourceRulesTask.checkSource("agent-runtime/src/main/java/Loader.java", java)
        assertEquals(1, javaProblems.size)
        assertTrue("function load spans 52 lines" in javaProblems.single())

        val kt = buildString {
            appendLine("package cc.noharry.agent.demo")
            appendLine("fun <T : Comparable<T>> genericLong(x: T) {")
            repeat(49) { appendLine("    work(x, $it)") }
            appendLine("}")
            appendLine("fun Class<*>.starReceiverLong() {")
            repeat(49) { appendLine("    work($it)") }
            appendLine("}")
            appendLine("fun elvisLong(v: Int?): Int = v ?:")
            appendLine("    run {")
            repeat(48) { appendLine("        work($it)") }
            appendLine("        0")
            appendLine("    }")
        }
        val ktProblems = SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/Complex.kt", kt)
        assertEquals(3, ktProblems.size)
        assertTrue("genericLong" in ktProblems[0] && "starReceiverLong" in ktProblems[1] && "elvisLong" in ktProblems[2])
    }

    @Test
    fun catchesJavaStaticSystemOutMethodRefsAndMultilineConstructorProviders() {
        val owner = "cc.noharry.agent.appserver.server.PluginDiscovery"
        val symbols = SourceRulesTask.parseTestLevelApiSymbols("$owner.find | test | android | fun find()")
        val java = """
            package cc.noharry.agent.demo;
            import static java.lang.System.out;
            import static $owner.INSTANCE;
            class EdgeJava {
                void run() {
                    out.println("leak");
                    java.util.function.Supplier<?> r1 = PluginDiscovery.INSTANCE::find;
                    java.util.function.Supplier<?> r2 = INSTANCE::find;
                }
            }
        """.trimIndent()
        val javaProblems = SourceRulesTask.checkSource("agent-app-models/src/main/java/EdgeJava.java", java, symbols)
        assertEquals(3, javaProblems.size)
        assertTrue(javaProblems.any { ":6:" in it && "stdout" in it })
        assertTrue(javaProblems.any { ":7:" in it && "PluginDiscovery.find" in it })
        assertTrue(javaProblems.any { ":8:" in it && "PluginDiscovery.find" in it })

        val kt = """
            package cc.noharry.agent.demo
            class SplitCtorProvider
                private constructor(private val id: String) : ToolProvider {
                override val providerId = id
            }
        """.trimIndent()
        val ktProblems = SourceRulesTask.checkSource("agent-runtime/src/commonMain/kotlin/SplitCtor.kt", kt)
        assertEquals(1, ktProblems.size)
        assertTrue("SplitCtorProvider implementing ToolProvider" in ktProblems.single())
    }

    @Test
    fun javaMethodNamedPrintDoesNotTriggerKotlinStdoutRule() {
        val java = """
            package cc.noharry.agent.demo;
            class Printer {
                void print(String s) {}
            }
        """.trimIndent()
        assertEquals(emptyList<String>(), SourceRulesTask.checkSource("agent-runtime/src/jvmMain/java/Printer.java", java))
    }
}
