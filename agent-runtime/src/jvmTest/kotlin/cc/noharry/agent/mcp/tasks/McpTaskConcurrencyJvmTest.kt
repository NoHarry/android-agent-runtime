package cc.noharry.agent.mcp.tasks

import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpTaskConcurrencyJvmTest {
    @Test
    fun concurrentSavesToFileMcpTaskStoreRemainConsistentAndSurviveReload() = runBlocking {
        val dir = Files.createTempDirectory("mcp-tasks-concurrent")
        try {
            val store = FileMcpTaskStore(dir.toString())
            val jobs = (1..24).map { idx ->
                async(Dispatchers.IO) {
                    val desc = McpTaskDescriptor(
                        taskId = "task-$idx",
                        serverId = "srv-${idx % 3}",
                        status = if (idx % 2 == 0) McpTaskStatus.COMPLETED else McpTaskStatus.WORKING,
                        createdAtMillis = 1_000L + idx,
                        lastUpdatedAtMillis = 2_000L + idx,
                    )
                    val state = if (idx % 2 == 0) {
                        McpTaskState.Completed(desc, JsonPrimitive("res-$idx"))
                    } else {
                        McpTaskState.Active(desc)
                    }
                    store.saveRecord(McpTaskRecord(state, McpTaskMetadata(toolName = "tool-$idx")))
                }
            }
            jobs.awaitAll()

            val reloaded = FileMcpTaskStore(dir.toString())
            assertEquals(24, reloaded.list().size)
            assertEquals(12, reloaded.listPending().size)
            assertEquals(12, reloaded.pruneTerminal(olderThanEpochMillis = 10_000L))
            val afterPrune = FileMcpTaskStore(dir.toString())
            assertEquals(12, afterPrune.list().size)
            assertTrue(afterPrune.list().all { !it.isTerminal })
        } finally {
            Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun concurrentMultipleFileMcpTaskStoreInstancesOnSameDirectoryNeverLoseTasks() = runBlocking {
        val dir = Files.createTempDirectory("mcp-tasks-multi-instance")
        try {
            val jobs = (1..16).map { idx ->
                async(Dispatchers.IO) {
                    val path = if (idx % 2 == 0) "${dir}/" else dir.toString()
                    val instance = FileMcpTaskStore(path)
                    val desc = McpTaskDescriptor(
                        taskId = "multi-$idx",
                        serverId = "srv",
                        status = McpTaskStatus.WORKING,
                        createdAtMillis = 1_000L + idx,
                        lastUpdatedAtMillis = 1_000L + idx,
                    )
                    instance.saveRecord(McpTaskRecord(McpTaskState.Active(desc), McpTaskMetadata(toolName = "tool-$idx")))
                }
            }
            jobs.awaitAll()

            val reloaded = FileMcpTaskStore(dir.toString())
            assertEquals(16, reloaded.list().size)
            assertEquals((1..16).map { "multi-$it" }.toSet(), reloaded.list().map { it.descriptor.taskId }.toSet())
        } finally {
            Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
