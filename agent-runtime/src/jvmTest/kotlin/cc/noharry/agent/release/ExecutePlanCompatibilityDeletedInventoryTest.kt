package cc.noharry.agent.release

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ExecutePlanCompatibilityDeletedInventoryTest {
    @Test
    fun productionCatalogHasNoExecutePlanCompatibilityPath() {
        val kmpSets = listOf("commonMain", "jvmAndAndroidMain", "jvmMain", "androidMain", "iosMain", "main")
        val roots = kmpSets.map { File("../agent-api/src/$it") }.filter(File::isDirectory) +
            kmpSets.map { File("src/$it") }.filter(File::isDirectory) +
            listOf(File("../samples/minimal/src/main"))
        assertTrue("scan roots must not be empty", roots.size >= 3)
        roots.forEach { root ->
            assertTrue("scan root must exist: ${root.canonicalPath}", root.isDirectory)
        }
        val leftoverPackages = roots.flatMap { root ->
            listOf(
                File(root, "kotlin/cc/noharry/agent/plan"),
                File(root, "java/cc/noharry/agent/plan"),
            )
        }.filter { it.exists() }
            .map { "plan package remains: ${it.path.replace('\\', '/')}" }
        val hits = leftoverPackages + roots.flatMap { root ->
            root.walkTopDown()
                .filter { it.isFile && it.extension in SCANNED_EXTENSIONS }
                .flatMap { file -> forbiddenHits(file) }
        }
        assertEquals(emptyList<String>(), hits)
    }

    private fun forbiddenHits(file: File): List<String> {
        val relative = file.path.replace('\\', '/')
        return file.readLines().mapIndexedNotNull { index, raw ->
            val hit = FORBIDDEN_TOKENS.firstOrNull { token -> raw.contains(token) } ?: return@mapIndexedNotNull null
            "$relative:${index + 1}:$hit"
        }
    }
}

private val SCANNED_EXTENSIONS = setOf("kt", "java", "json", "md", "txt", "xml")

private val FORBIDDEN_TOKENS = listOf(
    "execute_plan",
    "COMPAT_PLAN",
    "PlanExecutor",
    "PendingPlan",
)
