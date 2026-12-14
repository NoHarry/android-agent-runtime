package cc.noharry.agent.release

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExperimentalAgentRuntimeApiInventoryTest {
    @Test
    fun experimentalAnnotationRequiresExplicitOptInAtErrorLevel() {
        val source = apiSource("ExperimentalAgentRuntimeApi.kt").readText()
        assertTrue(source.contains("@RequiresOptIn("))
        assertTrue(source.contains("level = RequiresOptIn.Level.ERROR"))
    }

    @Test
    fun stableExtensionContractsDoNotRequireExperimentalOptIn() {
        val contracts = listOf("RuntimeHooks.kt", "RuntimeExec.kt", "ToolProvider.kt", "model/ModelClient.kt")
        contracts.forEach { name ->
            val lines = apiSource(name).readLines()
            lines.forEachIndexed { index, line ->
                if (line.trim() != "@ExperimentalAgentRuntimeApi") return@forEachIndexed
                val declaration = lines.drop(index + 1).first { it.isNotBlank() && !it.trim().startsWith("@") }.trim()
                // An experimental member of a stable contract has a default, so implementing the contract needs no opt-in.
                assertTrue(
                    "$name: only members with a default may be experimental: $declaration",
                    (declaration.startsWith("fun ") || declaration.startsWith("val ")) && " = " in declaration,
                )
            }
        }
    }

    @Test
    fun pluginCompositionAndOldRunContractsAreInternal() {
        val names = listOf("AgentCapabilities", "AgentPlugin", "AgentPluginDescriptor", "AgentProfile", "AgentRuntime")
        names.forEach { name ->
            assertFalse("$name must not be in the contracts module", findApiSource("spi/$name.kt") != null)
            val source = findRuntimeSource("spi/$name.kt").readText()
            assertTrue("$name must be internal", Regex("internal (?:class|interface|object) $name\\b").containsMatchIn(source))
        }
    }

    @Test
    fun diagnosticsRemainExperimental() {
        val diagnostics = requireNotNull(findApiSource("RuntimeDiagnostics.kt")).readText()
        assertTrue(diagnostics.contains("@ExperimentalAgentRuntimeApi"))
        assertTrue(apiSource("RuntimeContextSpi.kt").readText().contains("@ExperimentalAgentRuntimeApi"))
    }
}

private val KMP_SETS = listOf("commonMain", "jvmAndAndroidMain", "jvmMain", "androidMain", "iosMain", "main")

private fun findApiSource(rel: String): File? =
    KMP_SETS.map { File("../agent-api/src/$it/kotlin/cc/noharry/agent/$rel") }.firstOrNull { it.isFile }

private fun findRuntimeSource(rel: String): File =
    KMP_SETS.map { File("src/$it/kotlin/cc/noharry/agent/$rel") }.first { it.isFile }

private fun apiSource(name: String): File = requireNotNull(findApiSource("spi/$name")) { "Missing agent-api spi/$name" }
