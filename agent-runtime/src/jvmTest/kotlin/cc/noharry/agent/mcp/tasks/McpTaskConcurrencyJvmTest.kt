package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.platform.PlatformStoreLocks
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test
    fun relativeAbsoluteAndSymlinkPathsShareCanonicalLockAndNeverLoseTasks() = runBlocking {
        val parent = Files.createTempDirectory("mcp-tasks-canonical")
        val realDir = Files.createDirectory(parent.resolve("real-store"))
        val symlinkDir = Files.createSymbolicLink(parent.resolve("link-store"), realDir)
        val relativeDir = Path.of("").toAbsolutePath().relativize(realDir)
        try {
            val realStore = FileMcpTaskStore(realDir.toString())
            val symlinkStore = FileMcpTaskStore(symlinkDir.toString())
            val relativeStore = FileMcpTaskStore(relativeDir.toString())
            assertEquals(realStore.canonicalPath, symlinkStore.canonicalPath)
            assertEquals(realStore.canonicalPath, relativeStore.canonicalPath)

            val paths = listOf(realDir.toString(), symlinkDir.toString(), relativeDir.toString(), "$symlinkDir/./")
            coroutineScope {
                (1..20).map { idx ->
                    async(Dispatchers.IO) {
                        val instance = FileMcpTaskStore(paths[idx % paths.size])
                        val desc = McpTaskDescriptor(
                            taskId = "alias-$idx",
                            serverId = "srv",
                            status = McpTaskStatus.WORKING,
                            createdAtMillis = 1_000L + idx,
                            lastUpdatedAtMillis = 1_000L + idx,
                        )
                        instance.saveRecord(McpTaskRecord(McpTaskState.Active(desc), McpTaskMetadata(toolName = "tool-$idx")))
                    }
                }.awaitAll()
            }

            val reloaded = FileMcpTaskStore(realDir.toString())
            assertEquals((1..20).map { "alias-$it" }.toSet(), reloaded.list().map { it.descriptor.taskId }.toSet())
        } finally {
            Files.deleteIfExists(symlinkDir)
            Files.walk(parent).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun fileLevelSymlinkReadsLocksAndWritesSameCanonicalTarget() = runBlocking {
        val parent = Files.createTempDirectory("mcp-tasks-file-symlink")
        val targetFile = parent.resolve("actual-tasks.json")
        Files.writeString(targetFile, """{"schemaVersion":1,"tasks":[]}""")
        val linkFile = Files.createSymbolicLink(parent.resolve("mcp-tasks.json"), targetFile)
        try {
            val viaLink = FileMcpTaskStore(parent.toString(), fileName = "mcp-tasks.json")
            val direct = FileMcpTaskStore(parent.toString(), fileName = "actual-tasks.json")
            assertEquals(direct.canonicalPath, viaLink.canonicalPath)
            val d1 = McpTaskDescriptor("sym-1", "srv", McpTaskStatus.WORKING, createdAtMillis = 1_000L)
            val d2 = McpTaskDescriptor("sym-2", "srv", McpTaskStatus.WORKING, createdAtMillis = 2_000L)
            viaLink.save(McpTaskState.Active(d1))
            direct.save(McpTaskState.Active(d2))
            assertTrue("Symlink must not be replaced by a regular file", Files.isSymbolicLink(linkFile))
            assertEquals(setOf("sym-1", "sym-2"), viaLink.list().map { it.descriptor.taskId }.toSet())
            assertEquals(setOf("sym-1", "sym-2"), direct.list().map { it.descriptor.taskId }.toSet())
        } finally {
            Files.deleteIfExists(linkFile)
            Files.walk(parent).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun crossProcessLockContentionSerializesMutationUntilReleased() = runBlocking {
        val dir = Files.createTempDirectory("mcp-tasks-xproc")
        try {
            val store = FileMcpTaskStore(dir.toString())
            val held = PlatformStoreLocks.tryAcquire(store.lockFilePath)
            assertNotNull("Expected to acquire external advisory lock", held)
            val desc = McpTaskDescriptor("t-xproc", "srv", McpTaskStatus.WORKING, createdAtMillis = 1_000L, lastUpdatedAtMillis = 1_000L)
            val saveJob = async(Dispatchers.IO) { store.save(McpTaskState.Active(desc)) }
            try {
                delay(80L)
                assertFalse("Store mutation must block while external lock file is held", saveJob.isCompleted)
            } finally {
                held!!.close()
            }
            withTimeout(5_000L) { saveJob.await() }
            assertEquals(listOf("t-xproc"), FileMcpTaskStore(dir.toString()).list().map { it.descriptor.taskId })
        } finally {
            Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
