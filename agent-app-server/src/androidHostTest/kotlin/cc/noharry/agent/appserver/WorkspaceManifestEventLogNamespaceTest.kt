package cc.noharry.agent.appserver
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceManifestEventLogNamespaceTest {
    @Test
    fun sessionFilesAreOnlyMountedAsReadOnlyLogProjections() {
        val mounts = parseMounts(readWorkspaceManifest())
        val sessionIndexMount = mounts.single { it.source == DEBUG_SESSION_INDEX_SOURCE }
        assertEquals(DEBUG_SESSION_INDEX_TARGET, sessionIndexMount.target)
        val sessions = mounts.single { it.target == "/sessions" }
        assertEquals("conversations://session-projections", sessions.source)
        assertEquals("readOnly", sessions.mode)
        assertFalse(mounts.any { it.target.startsWith("/sessions/") })
    }

    @Test
    fun missingEventLogEvidenceCannotBeTreatedAsComplete() {
        assertEquals(
            "UNKNOWN",
            classifyOfflineEventLogHealth(
                streamExists = false,
                sidecarExists = false,
                eventsEmpty = true,
                health = null,
            ),
        )
        assertEquals(
            "UNKNOWN",
            classifyOfflineEventLogHealth(
                streamExists = true,
                sidecarExists = true,
                eventsEmpty = true,
                health = "COMPLETE",
            ),
        )
        assertEquals(
            "UNKNOWN",
            classifyOfflineEventLogHealth(
                streamExists = true,
                sidecarExists = null,
                eventsEmpty = false,
                health = "COMPLETE",
            ),
        )
        assertTrue(
            classifyOfflineEventLogHealth(
                streamExists = false,
                sidecarExists = false,
                eventsEmpty = true,
                health = null,
            )
                != "COMPLETE",
        )
    }

    private fun readWorkspaceManifest(): String {
        val candidates = listOf(
            File("src/androidMain/assets/runtime-workspace/workspace.json"),
            File("src/commonMain/assets/runtime-workspace/workspace.json"),
            File("src/main/assets/runtime-workspace/workspace.json"),
            File("workspace/apps/android/agent-app-server/src/main/assets/runtime-workspace/workspace.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
        requireNotNull(file) { "workspace.json not found from ${candidates.map { it.path }}" }
        return file.readText()
    }

    private fun parseMounts(manifest: String): List<Mount> {
        val block = Regex(""""mounts"\s*:\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL)
            .find(manifest)
            ?.groupValues
            ?.get(1)
            .orEmpty()
        return Regex("""\{(.*?)}""", RegexOption.DOT_MATCHES_ALL)
            .findAll(block)
            .map { match ->
                Mount(
                    source = stringField(match.groupValues[1], "source"),
                    target = stringField(match.groupValues[1], "target"),
                    mode = stringField(match.groupValues[1], "mode"),
                )
            }
            .filter { it.source.isNotEmpty() && it.target.isNotEmpty() }
            .toList()
    }

    private fun stringField(body: String, name: String): String {
        return Regex(""""$name"\s*:\s*"([^"]+)"""")
            .find(body)
            ?.groupValues
            ?.get(1)
            .orEmpty()
    }

    private fun classifyOfflineEventLogHealth(
        streamExists: Boolean?,
        sidecarExists: Boolean?,
        eventsEmpty: Boolean,
        health: String?,
    ): String {
        if (streamExists != true || sidecarExists != true || eventsEmpty || health.isNullOrBlank() || health == "UNKNOWN") {
            return "UNKNOWN"
        }
        return health
    }

    private data class Mount(val source: String, val target: String, val mode: String)

    private companion object {
        const val DEBUG_SESSION_INDEX_SOURCE = "database://debug-session-index"
        const val DEBUG_SESSION_INDEX_TARGET = "/context/debug-session-index"
    }
}
