package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.mcp.interaction.McpInputMode
import cc.noharry.agent.mcp.interaction.McpInputRequest
import cc.noharry.agent.platform.DurableFileOps
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformStoreLocks
import cc.noharry.agent.platform.platformTempDirectoryPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okio.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class McpTaskStoreTest {
    @Test
    fun inMemoryStoreSupportsCrudMetadataPreservationPendingAndPruning() = runTest {
        val store = InMemoryMcpTaskStore()
        val working = descriptor("srv-a", "t-1", McpTaskStatus.WORKING, createdAt = 100L, updatedAt = 100L, ttl = 500L)
        val completedOld = descriptor("srv-a", "t-2", McpTaskStatus.COMPLETED, createdAt = 200L, updatedAt = 250L, ttl = 100L)
        val failedFresh = descriptor("srv-b", "t-3", McpTaskStatus.FAILED, createdAt = 300L, updatedAt = 900L, ttl = 10_000L)

        store.saveRecord(McpTaskRecord(McpTaskState.Active(working), McpTaskMetadata("build", "th-1", "call-1")))
        store.save(McpTaskState.Completed(completedOld, JsonPrimitive("ok")))
        store.save(McpTaskState.Failed(failedFresh, "boom", errorCode = -32000))

        // Updating state via save() must preserve existing McpTaskMetadata.
        val updatedWorking = working.copy(statusMessage = "step 2", lastUpdatedAtMillis = 150L)
        store.save(McpTaskState.Active(updatedWorking))
        val rec = assertNotNull(store.getRecord("srv-a", "t-1"))
        assertEquals("build", rec.metadata.toolName)
        assertEquals("th-1", rec.metadata.threadId)
        assertEquals("step 2", rec.state.descriptor.statusMessage)

        assertEquals(listOf("t-1"), store.listPending().map { it.descriptor.taskId })
        assertEquals(listOf("t-1", "t-2"), store.list("srv-a").map { it.descriptor.taskId })
        assertEquals(1, store.pruneTerminal(olderThanEpochMillis = 500L))
        assertNull(store.get("srv-a", "t-2"))
        assertNotNull(store.get("srv-b", "t-3"))
        assertEquals(1, store.pruneExpired(nowEpochMillis = 700L))
        assertNull(store.get("srv-a", "t-1"))
        assertTrue(store.delete("srv-b", "t-3"))
        assertFalse(store.delete("srv-b", "t-3"))
    }

    @Test
    fun fileStoreRoundTripsAllFiveStatesAndMetadataAcrossSimulatedRestart() = runTest {
        withTempDir("file-roundtrip") { dir ->
            val fixtures = allFiveStateFixtures()
            val store1 = FileMcpTaskStore(dir)
            store1.saveRecord(McpTaskRecord(fixtures.active, McpTaskMetadata("compile", "thread-a", "call-a")))
            store1.saveRecord(McpTaskRecord(fixtures.input, McpTaskMetadata("login", "thread-b", "call-b")))
            store1.save(fixtures.completed)
            store1.save(fixtures.failed)
            store1.save(fixtures.cancelled)

            // Fresh store instance simulates process restart reading `<dir>/mcp-tasks.json`.
            val store2 = FileMcpTaskStore(dir)
            assertTrue(DurableFileOps.exists("$dir/${FileMcpTaskStore.DEFAULT_FILE_NAME}"))
            assertEquals(fixtures.active, store2.get("srv-1", "t-1"))
            val rec1 = assertNotNull(store2.getRecord("srv-1", "t-1"))
            assertEquals(McpTaskMetadata("compile", "thread-a", "call-a"), rec1.metadata)
            assertEquals(fixtures.input, store2.get("srv-1", "t-2"))
            assertEquals(fixtures.completed, store2.get("srv-2", "t-3"))
            assertEquals(fixtures.failed, store2.get("srv-2", "t-4"))
            assertEquals(fixtures.cancelled, store2.get("srv-2", "t-5"))
            assertEquals(listOf("t-1", "t-2"), store2.listPending().map { it.descriptor.taskId })
        }
    }

    private data class FiveStateFixtures(
        val active: McpTaskState.Active,
        val input: McpTaskState.InputRequired,
        val completed: McpTaskState.Completed,
        val failed: McpTaskState.Failed,
        val cancelled: McpTaskState.Cancelled,
    )

    private fun allFiveStateFixtures(): FiveStateFixtures = FiveStateFixtures(
        active = McpTaskState.Active(
            descriptor("srv-1", "t-1", McpTaskStatus.WORKING, createdAt = 10L, updatedAt = 20L, ttl = 5_000L, poll = 400L),
        ),
        input = McpTaskState.InputRequired(
            descriptor = descriptor("srv-1", "t-2", McpTaskStatus.INPUT_REQUIRED, createdAt = 30L, updatedAt = 40L),
            prompt = McpInputRequest(
                mode = McpInputMode.URL,
                message = "Authorize",
                url = "https://example.test/auth",
                elicitationId = "el-1",
                requestState = "rs-1",
                raw = buildJsonObject { put("custom", "keep") },
            ),
        ),
        completed = McpTaskState.Completed(
            descriptor = descriptor("srv-2", "t-3", McpTaskStatus.COMPLETED, createdAt = 50L, updatedAt = 60L),
            result = JsonArray(listOf(JsonPrimitive("item-a"), buildJsonObject { put("n", 7) })),
        ),
        failed = McpTaskState.Failed(
            descriptor = descriptor("srv-2", "t-4", McpTaskStatus.FAILED, createdAt = 70L, updatedAt = 80L),
            errorMessage = "Disk full",
            errorCode = -32099,
        ),
        cancelled = McpTaskState.Cancelled(
            descriptor = descriptor("srv-2", "t-5", McpTaskStatus.CANCELLED, createdAt = 90L, updatedAt = 100L),
            reason = "User aborted",
        ),
    )

    @Test
    fun fileStoreCleansStaleTempFilesAndRecoversFromCorruptMainFileOrCorruptEntry() = runTest {
        withTempDir("file-corrupt") { dir ->
            DurableFileOps.writeAtomically(dir, ".mcp-tasks.json.12345.1.tmp", "partial-garbage".encodeToByteArray())
            DurableFileOps.writeAtomically(dir, "mcp-tasks.json.tmp", "partial-garbage-2".encodeToByteArray())
            DurableFileOps.writeAtomically(dir, FileMcpTaskStore.DEFAULT_FILE_NAME, "{{{corrupt json".encodeToByteArray())

            val errors = mutableListOf<Throwable>()
            val store = FileMcpTaskStore(dir, onCorruption = errors::add)
            assertTrue(store.list().isEmpty())
            assertEquals(1, errors.size)
            assertFalse(DurableFileOps.exists("$dir/.mcp-tasks.json.12345.1.tmp"))
            assertFalse(DurableFileOps.exists("$dir/mcp-tasks.json.tmp"))

            // Subsequent save repairs the file cleanly.
            val fresh = McpTaskState.Active(descriptor("srv", "t-good", McpTaskStatus.WORKING, createdAt = 100L, updatedAt = 100L))
            store.save(fresh)
            assertEquals(fresh, FileMcpTaskStore(dir).get("srv", "t-good"))

            // Partial entry corruption: keep valid entries and skip corrupt ones.
            val mixedJson = """
                {
                  "schemaVersion": 1,
                  "tasks": [
                    {"kind":"active","descriptor":{"taskId":"t-ok","serverId":"srv","status":"working","createdAtMillis":10}},
                    {"kind":"completed","descriptor":{"taskId":"t-broken","serverId":"srv","status":"completed","createdAtMillis":20}},
                    "not-an-object"
                  ]
                }
            """.trimIndent()
            DurableFileOps.writeAtomically(dir, FileMcpTaskStore.DEFAULT_FILE_NAME, mixedJson.encodeToByteArray())
            val entryErrors = mutableListOf<Throwable>()
            val partialStore = FileMcpTaskStore(dir, onCorruption = entryErrors::add)
            assertEquals(listOf("t-ok"), partialStore.list().map { it.descriptor.taskId })
            assertEquals(2, entryErrors.size)
        }
    }

    @Test
    fun fileStorePreservesUnknownRootEntryDescriptorMetadataAndFutureKindFields() = runTest {
        withTempDir("file-unknown") { dir ->
            val rawDoc = """
                {
                  "schemaVersion": 1,
                  "futureRootFlag": "keep-root",
                  "tasks": [
                    {
                      "kind": "active",
                      "futureEntryField": 99,
                      "descriptor": {
                        "taskId": "t-1",
                        "serverId": "srv",
                        "status": "working",
                        "createdAtMillis": 100,
                        "lastUpdatedAtMillis": 100,
                        "futureDescField": true,
                        "raw": {"serverExtra": "abc"}
                      },
                      "metadata": {
                        "toolName": "deploy",
                        "futureMetaKey": "keep-meta"
                      }
                    },
                    {
                      "kind": "future_suspended_v2",
                      "descriptor": {"taskId": "t-future", "serverId": "srv"}
                    }
                  ]
                }
            """.trimIndent()
            DurableFileOps.writeAtomically(dir, FileMcpTaskStore.DEFAULT_FILE_NAME, rawDoc.encodeToByteArray())

            val store = FileMcpTaskStore(dir)
            val loaded = assertIs<McpTaskState.Active>(store.get("srv", "t-1"))
            store.save(McpTaskState.Active(loaded.descriptor.copy(statusMessage = "updated", lastUpdatedAtMillis = 200L)))

            val rewrittenBytes = assertNotNull(DurableFileOps.readBytesOrNull("$dir/${FileMcpTaskStore.DEFAULT_FILE_NAME}"))
            val root = Json.parseToJsonElement(rewrittenBytes.decodeToString()).jsonObject
            assertEquals("keep-root", root["futureRootFlag"]!!.jsonPrimitive.content)
            val tasks = root["tasks"]!!.jsonArray
            assertEquals(2, tasks.size)
            val first = tasks[0].jsonObject
            assertEquals("99", first["futureEntryField"]!!.jsonPrimitive.content)
            assertEquals("true", first["descriptor"]!!.jsonObject["futureDescField"]!!.jsonPrimitive.content)
            assertEquals("keep-meta", first["metadata"]!!.jsonObject["futureMetaKey"]!!.jsonPrimitive.content)
            assertEquals("future_suspended_v2", tasks[1].jsonObject["kind"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun fileStorePruneTerminalAndPruneExpiredPersistAtomicallyToDisk() = runTest {
        withTempDir("file-prune") { dir ->
            val store = FileMcpTaskStore(dir)
            val oldDone = McpTaskState.Completed(
                descriptor("srv", "t-old-done", McpTaskStatus.COMPLETED, createdAt = 100L, updatedAt = 200L, ttl = 10_000L),
                JsonPrimitive(1),
            )
            val newDone = McpTaskState.Completed(
                descriptor("srv", "t-new-done", McpTaskStatus.COMPLETED, createdAt = 500L, updatedAt = 800L, ttl = 10_000L),
                JsonPrimitive(2),
            )
            val expiredPending = McpTaskState.Active(
                descriptor("srv", "t-exp", McpTaskStatus.WORKING, createdAt = 100L, updatedAt = 150L, ttl = 200L),
            )
            store.save(oldDone)
            store.save(newDone)
            store.save(expiredPending)

            assertEquals(1, store.pruneTerminal(olderThanEpochMillis = 500L))
            assertEquals(listOf("t-exp", "t-new-done"), FileMcpTaskStore(dir).list().map { it.descriptor.taskId })

            assertEquals(1, store.pruneExpired(nowEpochMillis = 400L))
            assertEquals(listOf("t-new-done"), FileMcpTaskStore(dir).list().map { it.descriptor.taskId })
        }
    }

    @Test
    fun twoFileStoreInstancesDoNotOverwriteEachOtherAndReadFailureNeverWipesDisk() = runTest {
        withTempDir("file-two-instances") { dir ->
            val storeA = FileMcpTaskStore(dir)
            val storeB = FileMcpTaskStore("$dir/")
            val taskA = McpTaskState.Active(descriptor("srv", "task-a", McpTaskStatus.WORKING, createdAt = 100L, updatedAt = 100L))
            val taskB = McpTaskState.Active(descriptor("srv", "task-b", McpTaskStatus.WORKING, createdAt = 200L, updatedAt = 200L))
            val taskC = McpTaskState.Active(descriptor("srv", "task-c", McpTaskStatus.WORKING, createdAt = 300L, updatedAt = 300L))

            // Both instances start initialized against the same directory, then save distinct tasks.
            assertTrue(storeA.list().isEmpty())
            assertTrue(storeB.list().isEmpty())
            storeA.save(taskA)
            storeB.save(taskB)

            assertEquals(setOf("task-a", "task-b"), storeA.list().map { it.descriptor.taskId }.toSet())
            assertEquals(setOf("task-a", "task-b"), storeB.list().map { it.descriptor.taskId }.toSet())
            assertEquals(setOf("task-a", "task-b"), FileMcpTaskStore(dir).list().map { it.descriptor.taskId }.toSet())

            // A genuine read I/O failure MUST propagate and NEVER wipe previously saved tasks on disk.
            storeA.readFileBytesForTest = { throw IOException("simulated EIO read failure") }
            assertFailsWith<IOException> { storeA.save(taskC) }
            storeA.readFileBytesForTest = null

            val surviving = FileMcpTaskStore(dir).list().map { it.descriptor.taskId }.toSet()
            assertEquals(setOf("task-a", "task-b"), surviving)
        }
    }

    @Test
    fun fileStoreCanonicalizesPathsAndWaitsOnCrossProcessLockFile() = runBlocking(Dispatchers.Default) {
        withTempDir("file-xproc-lock") { dir ->
            val storeA = FileMcpTaskStore(dir)
            val storeB = FileMcpTaskStore("$dir/./sub/..")
            assertEquals(storeA.canonicalPath, storeB.canonicalPath)
            assertEquals(storeA.lockFilePath, storeB.lockFilePath)

            val externalLock = assertNotNull(PlatformStoreLocks.tryAcquire(storeA.lockFilePath))
            val task = McpTaskState.Active(descriptor("srv", "t-locked", McpTaskStatus.WORKING, createdAt = 100L, updatedAt = 100L))
            val saveJob = async(Dispatchers.Default) { storeA.save(task) }
            try {
                delay(60L)
                assertFalse(saveJob.isCompleted, "Mutation must wait while external cross-process lock is held.")
            } finally {
                externalLock.close()
            }
            withTimeout(5_000L) { saveJob.await() }
            assertEquals(task, FileMcpTaskStore(dir).get("srv", "t-locked"))
        }
    }

    private fun descriptor(
        serverId: String,
        taskId: String,
        status: McpTaskStatus,
        createdAt: Long,
        updatedAt: Long,
        ttl: Long? = null,
        poll: Long? = null,
    ): McpTaskDescriptor = McpTaskDescriptor(
        taskId = taskId,
        serverId = serverId,
        status = status,
        createdAtMillis = createdAt,
        lastUpdatedAtMillis = updatedAt,
        ttlMillis = ttl,
        pollIntervalMillis = poll,
        raw = buildJsonObject { put("taskId", taskId) },
    )

    private suspend fun withTempDir(prefix: String, block: suspend (String) -> Unit) {
        val root = platformTempDirectoryPath().trimEnd('/')
        val dir = "$root/mcp-task-store-$prefix-${PlatformClock.currentTimeMillis()}-${PlatformClock.monotonicNanos()}"
        DurableFileOps.mkdirs(dir)
        try {
            block(dir)
        } finally {
            DurableFileOps.listFileNames(dir).forEach { name ->
                runCatching { DurableFileOps.deleteIfExists("$dir/$name") }
            }
            runCatching { DurableFileOps.deleteIfExists(dir) }
        }
    }
}
