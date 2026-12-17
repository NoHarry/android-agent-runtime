package cc.noharry.agent.appserver.protocol

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [AppServerMethods] lists every canonical method defined in `agent-app-protocol`, each once, with zero `thread/` methods. */
class AppServerMethodsTest {
    @Test
    fun registryListsEveryMethodTheProtocolDefines() {
        val roots = listOf("commonMain", "jvmAndAndroidMain", "jvmMain", "androidMain", "iosMain", "main")
            .map { File("src/$it/kotlin") }
            .filter { it.isDirectory }
        val allFiles = roots.flatMap { root -> root.walkTopDown().filter { it.extension == "kt" }.toList() }

        val defined = allFiles.flatMap { file -> METHOD.findAll(file.readText()).map { it.groupValues[1] }.toList() }.toSortedSet()
        val registered = AppServerMethods.all.map { it.name }
        assertTrue("Zero legacy thread/ methods allowed", defined.none { it.startsWith("thread/") })
        assertEquals("Each method appears once in AppServerMethods", registered.size, registered.toSet().size)
        assertEquals("AppServerMethods lists every RequestMethod and NotificationMethod", defined.toList(), registered.sorted())
    }

    private companion object {
        val METHOD = Regex("""(?:Request|Notification)Method\(\s*"([^"]+)"""")
    }
}
