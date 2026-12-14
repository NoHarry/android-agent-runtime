package cc.noharry.agent.kernel.core.loop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CorePackageBoundaryTest {
    @Test
    fun coreProductionSourcesHaveZeroForbiddenImports() {
        val roots = prodRoots("src", "cc/noharry/agent/kernel/core")
        assertTrue("core production root must exist", roots.isNotEmpty())
        val forbidden = listOf(
            "okhttp3.",
            "android.",
            "androidx.",
        )
        val hits = roots.flatMap { root ->
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file -> matchingLines(file) { line -> forbidden.any { token -> line.contains(token) } } }
                .toList()
        }
        assertEquals(emptyList<String>(), hits)
        val commonAndJvm = listOf(File("src/commonMain/kotlin"), File("src/jvmMain/kotlin")).filter { it.isDirectory }
        val commonAndroidHits = commonAndJvm.flatMap { root ->
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file -> matchingLines(file) { line -> line.startsWith("import android.") || line.startsWith("import androidx.") } }
                .toList()
        }
        assertEquals(emptyList<String>(), commonAndroidHits)
    }

    @Test
    fun runtimeDependsOnlyOnAgentApiProject() {
        val buildFile = File("build.gradle.kts")
        assertTrue(buildFile.isFile)
        val text = buildFile.readText()
        val projects = Regex("""project\((\":[^\"]+\")\)""").findAll(text).map { it.groupValues[1] }.toList()
        assertEquals(listOf("\":agent-api\""), projects)
    }

    @Test
    fun loopImplementationIsInsideRuntime() {
        val coreRoots = prodRoots("src", "cc/noharry/agent/kernel/core")
        val runtimeRoots = prodRoots("../agent-runtime/src", "cc/noharry/agent/runtime")
        assertTrue(coreRoots.isNotEmpty())
        assertTrue(runtimeRoots.isNotEmpty())
        val movedFiles = listOf(
            "PluginRegistry.kt",
            "PluginInstaller.kt",
            "ProfileCompiler.kt",
            "RuntimeBlueprint.kt",
            "SessionRunScheduler.kt",
            "RunStateController.kt",
            "ReliabilityStorage.kt",
            "HistoryCompactor.kt",
            "ToolProviderRegistry.kt",
            "NativeLoopOutcome.kt",
            "McpCatalogModels.kt",
            "NativeToolLoop.kt",
            "NativeRoundRunner.kt",
            "NativeToolUseController.kt",
            "NativeToolLoopSupport.kt",
            "NativeReadOnlyToolBatch.kt",
            "MemoryCandidateExtractor.kt",
            "RuntimeMemoryHints.kt",
            "BootstrapPromptProvider.kt",
        )
        val coreFiles = coreRoots.flatMap { it.walkTopDown().filter(File::isFile).map(File::getName).toList() }.toSet()
        val missing = movedFiles.filter { it !in coreFiles }
        assertEquals(emptyList<String>(), missing)
        val leftover = movedFiles.filter { name -> runtimeRoots.any { File(it, name).exists() } }
        assertEquals(emptyList<String>(), leftover)
    }

    @Test
    fun runtimeProductionHasNoDuplicateMovedTypeDeclarations() {
        val runtimeRoots = prodRoots("../agent-runtime/src", "")
        val movedTypes = listOf(
            "class PluginRegistry",
            "class PluginInstaller",
            "class ProfileCompiler",
            "class RuntimeBlueprint",
            "class SessionRunScheduler",
            "class RunStateController",
            "interface ReliabilityStorage",
            "class HistoryCompactor",
            "class ToolProviderRegistry",
            "sealed interface NativeLoopOutcome",
            "data class McpCatalogSnapshot",
            "class NativeToolLoop",
            "class NativeRoundRunner",
            "class NativeToolUseController",
        )
        val hits = runtimeRoots.flatMap { runtimeRoot ->
            runtimeRoot.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { "/build/" !in it.path.replace('\\', '/') }
                .flatMap { file ->
                    matchingLines(file) { line ->
                        movedTypes.any { token ->
                            val trimmed = line.trim()
                            trimmed == token || trimmed.startsWith("$token ") || trimmed.startsWith("$token(")
                        }
                    }
                }
                .toList()
        }
        assertEquals(emptyList<String>(), hits)
    }
}

private fun prodRoots(srcDir: String, subPath: String): List<File> =
    listOf("commonMain", "jvmAndAndroidMain", "jvmMain", "androidMain", "iosMain", "main")
        .map { set -> if (subPath.isEmpty()) File(srcDir, "$set/kotlin") else File(srcDir, "$set/kotlin/$subPath") }
        .filter { it.isDirectory }

private fun matchingLines(file: File, predicate: (String) -> Boolean): List<String> {
    val relative = file.path.replace('\\', '/')
    return file.readLines().mapIndexedNotNull { index, raw ->
        if (predicate(raw)) "$relative:${index + 1}:$raw" else null
    }
}
