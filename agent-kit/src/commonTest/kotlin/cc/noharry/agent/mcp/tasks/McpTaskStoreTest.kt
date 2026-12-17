package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.mcp.interaction.McpInputMode
import cc.noharry.agent.mcp.interaction.McpInputRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.IOException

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
        val port = InMemoryMcpTaskPersistencePort()
        val fixtures = allFiveStateFixtures()
        val store1 = FileMcpTaskStore(persistence = port)
        store1.saveRecord(McpTaskRecord(fixtures.active, McpTaskMetadata("compile", "thread-a", "call-a")))
        store1.saveRecord(McpTaskRecord(fixtures.input, McpTaskMetadata("login", "thread-b", "call-b")))
        store1.save(fixtures.completed)
        store1.save(fixtures.failed)
        store1.save(fixtures.cancelled)

        val store2 = FileMcpTaskStore(persistence = port)
        assertNotNull(port.readBytes())
        assertEquals(fixtures.active, store2.get("srv-1", "t-1"))
        val rec1 = assertNotNull(store2.getRecord("srv-1", "t-1"))
        assertEquals(McpTaskMetadata("compile", "thread-a", "call-a"), rec1.metadata)
        assertEquals(fixtures.input, store2.get("srv-1", "t-2"))
        assertEquals(fixtures.completed, store2.get("srv-2", "t-3"))
        assertEquals(fixtures.failed, store2.get("srv-2", "t-4"))
        assertEquals(fixtures.cancelled, store2.get("srv-2", "t-5"))
        assertEquals(listOf("t-1", "t-2"), store2.listPending().map { it.descriptor.taskId })
    }

    @Test
    fun fileStoreCleansStaleTempFilesAndRecoversFromCorruptMainFileOrCorruptEntry() = runTest {
        var cleanedTemp = 0
        val backing = InMemoryMcpTaskPersistencePort("{{{corrupt json".encodeToByteArray())
        val port = object : McpTaskPersistencePort {
            override suspend fun readBytes(): ByteArray? = backing.readBytes()
            override suspend fun writeBytesAtomically(bytes: ByteArray) = backing.writeBytesAtomically(bytes)
            override suspend fun cleanupStaleTempFiles() { cleanedTemp++ }
        }
        val errors = mutableListOf<Throwable>()
        val store = FileMcpTaskStore(persistence = port, onCorruption = errors::add)
        assertTrue(store.list().isEmpty())
        assertEquals(1, errors.size)
        assertEquals(1, cleanedTemp)

        val fresh = McpTaskState.Active(descriptor("srv", "t-good", McpTaskStatus.WORKING, createdAt = 100L, updatedAt = 100L))
        store.save(fresh)
        assertEquals(fresh, FileMcpTaskStore(persistence = port).get("srv", "t-good"))

        val mixedJson = """
            {"schemaVersion":1,"tasks":[
              {"kind":"active","descriptor":{"taskId":"t-ok","serverId":"srv","status":"working","createdAtMillis":10}},
              {"kind":"completed","descriptor":{"taskId":"t-broken","serverId":"srv","status":"completed","createdAtMillis":20}},
              "not-an-object"
            ]}
        """.trimIndent()
        backing.writeBytesAtomically(mixedJson.encodeToByteArray())
        val entryErrors = mutableListOf<Throwable>()
        val partialStore = FileMcpTaskStore(persistence = port, onCorruption = entryErrors::add)
        assertEquals(listOf("t-ok"), partialStore.list().map { it.descriptor.taskId })
        assertEquals(2, entryErrors.size)
    }

    @Test
    fun fileStorePreservesUnknownRootEntryDescriptorMetadataAndFutureKindFields() = runTest {
        val rawDoc = """
            {
              "schemaVersion": 1,
              "futureRootFlag": "keep-root",
              "tasks": [
                {
                  "kind": "active",
                  "futureEntryField": 99,
                  "descriptor": {
                    "taskId": "t-1", "serverId": "srv", "status": "working",
                    "createdAtMillis": 100, "lastUpdatedAtMillis": 100,
                    "futureDescField": true, "raw": {"serverExtra": "abc"}
                  },
                  "metadata": {"toolName": "deploy", "futureMetaKey": "keep-meta"}
                },
                {"kind": "future_suspended_v2", "descriptor": {"taskId": "t-future", "serverId": "srv"}}
              ]
            }
        """.trimIndent()
        val port = InMemoryMcpTaskPersistencePort(rawDoc.encodeToByteArray())
        val store = FileMcpTaskStore(persistence = port)
        val loaded = assertIs<McpTaskState.Active>(store.get("srv", "t-1"))
        store.save(McpTaskState.Active(loaded.descriptor.copy(statusMessage = "updated", lastUpdatedAtMillis = 200L)))

        val root = Json.parseToJsonElement(assertNotNull(port.readBytes()).decodeToString()).jsonObject
        assertEquals("keep-root", root["futureRootFlag"]!!.jsonPrimitive.content)
        val tasks = root["tasks"]!!.jsonArray
        assertEquals(2, tasks.size)
        assertEquals("99", tasks[0].jsonObject["futureEntryField"]!!.jsonPrimitive.content)
        assertEquals("true", tasks[0].jsonObject["descriptor"]!!.jsonObject["futureDescField"]!!.jsonPrimitive.content)
        assertEquals("keep-meta", tasks[0].jsonObject["metadata"]!!.jsonObject["futureMetaKey"]!!.jsonPrimitive.content)
        assertEquals("future_suspended_v2", tasks[1].jsonObject["kind"]!!.jsonPrimitive.content)
    }

    @Test
    fun fileStorePruneTerminalAndPruneExpiredPersistAtomically() = runTest {
        val port = InMemoryMcpTaskPersistencePort()
        val store = FileMcpTaskStore(persistence = port)
        store.save(McpTaskState.Completed(descriptor("srv", "t-old-done", McpTaskStatus.COMPLETED, 100L, 200L, 10_000L), JsonPrimitive(1)))
        store.save(McpTaskState.Completed(descriptor("srv", "t-new-done", McpTaskStatus.COMPLETED, 500L, 800L, 10_000L), JsonPrimitive(2)))
        store.save(McpTaskState.Active(descriptor("srv", "t-exp", McpTaskStatus.WORKING, 100L, 150L, 200L)))

        assertEquals(1, store.pruneTerminal(olderThanEpochMillis = 500L))
        assertEquals(listOf("t-exp", "t-new-done"), FileMcpTaskStore(persistence = port).list().map { it.descriptor.taskId })
        assertEquals(1, store.pruneExpired(nowEpochMillis = 400L))
        assertEquals(listOf("t-new-done"), FileMcpTaskStore(persistence = port).list().map { it.descriptor.taskId })
    }

    @Test
    fun twoFileStoreInstancesSharePortSafelyAndReadFailureNeverWipesState() = runTest {
        val backing = InMemoryMcpTaskPersistencePort()
        var failRead = false
        val port = object : McpTaskPersistencePort {
            override suspend fun readBytes(): ByteArray? =
                if (failRead) throw IOException("simulated EIO") else backing.readBytes()
            override suspend fun writeBytesAtomically(bytes: ByteArray) = backing.writeBytesAtomically(bytes)
        }
        val storeA = FileMcpTaskStore(persistence = backing)
        val storeB = FileMcpTaskStore(persistence = backing)
        val taskA = McpTaskState.Active(descriptor("srv", "task-a", McpTaskStatus.WORKING, 100L, 100L))
        val taskB = McpTaskState.Active(descriptor("srv", "task-b", McpTaskStatus.WORKING, 200L, 200L))
        val taskC = McpTaskState.Active(descriptor("srv", "task-c", McpTaskStatus.WORKING, 300L, 300L))

        assertTrue(storeA.list().isEmpty())
        assertTrue(storeB.list().isEmpty())
        storeA.save(taskA)
        storeB.save(taskB)
        assertEquals(setOf("task-a", "task-b"), FileMcpTaskStore(persistence = backing).list().map { it.descriptor.taskId }.toSet())

        val failingStore = FileMcpTaskStore(persistence = port)
        failRead = true
        assertFailsWith<IOException> { failingStore.save(taskC) }
        failRead = false
        assertEquals(setOf("task-a", "task-b"), FileMcpTaskStore(persistence = backing).list().map { it.descriptor.taskId }.toSet())
    }

    private data class FiveStateFixtures(
        val active: McpTaskState.Active,
        val input: McpTaskState.InputRequired,
        val completed: McpTaskState.Completed,
        val failed: McpTaskState.Failed,
        val cancelled: McpTaskState.Cancelled,
    )

    private fun allFiveStateFixtures(): FiveStateFixtures = FiveStateFixtures(
        active = McpTaskState.Active(descriptor("srv-1", "t-1", McpTaskStatus.WORKING, 10L, 20L, 5_000L, 400L)),
        input = McpTaskState.InputRequired(
            descriptor = descriptor("srv-1", "t-2", McpTaskStatus.INPUT_REQUIRED, 30L, 40L),
            prompt = McpInputRequest(McpInputMode.URL, "Authorize", url = "https://example.test/auth", elicitationId = "el-1", requestState = "rs-1", raw = buildJsonObject { put("custom", "keep") }),
        ),
        completed = McpTaskState.Completed(
            descriptor = descriptor("srv-2", "t-3", McpTaskStatus.COMPLETED, 50L, 60L),
            result = JsonArray(listOf(JsonPrimitive("item-a"), buildJsonObject { put("n", 7) })),
        ),
        failed = McpTaskState.Failed(descriptor("srv-2", "t-4", McpTaskStatus.FAILED, 70L, 80L), "Disk full", errorCode = -32099),
        cancelled = McpTaskState.Cancelled(descriptor("srv-2", "t-5", McpTaskStatus.CANCELLED, 90L, 100L), "User aborted"),
    )

    private fun descriptor(
        serverId: String, taskId: String, status: McpTaskStatus, createdAt: Long, updatedAt: Long,
        ttl: Long? = null, poll: Long? = null,
    ): McpTaskDescriptor = McpTaskDescriptor(
        taskId = taskId, serverId = serverId, status = status, createdAtMillis = createdAt,
        lastUpdatedAtMillis = updatedAt, ttlMillis = ttl, pollIntervalMillis = poll,
        raw = buildJsonObject { put("taskId", taskId) },
    )
}
