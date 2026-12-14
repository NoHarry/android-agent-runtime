package cc.noharry.agent.runtime

import cc.noharry.agent.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ThreadStorageCorruptionTest {
    @Test fun listingSkipsInvalidAndUnsupportedMetadata() = runBlocking {
        val root = threadRoot()
        threadBuilder(ThreadScriptModel(emptyList()), root).build().use { runtime ->
            runtime.startThread(ThreadOptions(threadId = "valid"))
            File(root, "storage/broken.thread.json").writeText("{invalid")
            File(root, "storage/future.thread.json").writeText("""{"version":999}""")
            assertEquals(listOf("valid"), runtime.listThreads().map { it.id })
        }
    }

    @Test fun startupCleanupRemovesDamagedPreZeroPointSixFilesWithoutAffectingNewThreads() = runBlocking {
        val root = threadRoot()
        val storage = File(root, "storage").apply { mkdirs() }
        val sha256Hex = "deadbeef".repeat(8)
        val history = File(storage, "$sha256Hex.history.json").apply { writeText("{invalid") }
        val corrupt = File(storage, "$sha256Hex.history.json.corrupt").apply { writeText("{invalid") }
        threadBuilder(ThreadScriptModel(listOf(finishEvents("fresh answer"))), root).build().use { runtime ->
            assertFalse(history.exists())
            assertFalse(corrupt.exists())
            assertTrue(runtime.listThreads().isEmpty())
            val thread = runtime.startThread(ThreadOptions(threadId = "fresh"))
            assertEquals(TurnStatus.COMPLETED, thread.run("hello").status)
            runtime.deleteThread("fresh")
            assertTrue(runtime.listThreads().isEmpty())
        }
    }
}
