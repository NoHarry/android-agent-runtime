package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.mcp.McpServerNotification
import cc.noharry.agent.platform.DurableFileOps
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.platformTempDirectoryPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class McpTaskManagerTest {
    @Test
    fun trackAcceptedPersistsBeforePollingAndAwaitCompletionClampsPollIntervals() = runTest {
        withTempDir("mgr-poll") { dir ->
            val store = FileMcpTaskStore(dir)
            val manager = McpTaskManager(store, wallClockMillis = { 1_000L }, monotonicMillis = { currentTime })
            val initial = McpTaskDescriptor("t-1", "srv", McpTaskStatus.WORKING, createdAtMillis = 1_000L, pollIntervalMillis = 5L)
            manager.trackAccepted("srv", "export_data", initial, threadId = "th-9", callId = "c-9")

            // Verify persisted on disk BEFORE any polling occurs.
            val diskRecord = assertNotNull(FileMcpTaskStore(dir).getRecord("srv", "t-1"))
            assertEquals("export_data", diskRecord.metadata.toolName)
            assertEquals("th-9", diskRecord.metadata.threadId)
            assertEquals("c-9", diskRecord.metadata.callId)

            val pollTimes = mutableListOf<Long>()
            val rpc = McpTaskRpcTransport { method, _ ->
                when (method) {
                    McpTaskExtension.METHOD_TASKS_GET -> {
                        pollTimes += currentTime
                        when (pollTimes.size) {
                            1 -> jsonObj("""{"taskId":"t-1","status":"working","pollInterval":5}""")
                            2 -> jsonObj("""{"taskId":"t-1","status":"working","pollInterval":999999}""")
                            else -> jsonObj("""{"taskId":"t-1","status":"completed","statusMessage":"Finished"}""")
                        }
                    }
                    McpTaskExtension.METHOD_TASKS_RESULT -> jsonObj("""{"content":[{"type":"text","text":"exported"}]}""")
                    else -> error("unexpected $method")
                }
            }
            val updates = mutableListOf<McpTaskState>()
            val policy = McpTaskPollPolicy(minPollMillis = 100L, maxPollMillis = 500L, maxWaitMillis = 10_000L)
            val outcome = assertIs<McpTaskOutcome.Completed>(
                manager.awaitCompletion("srv", "t-1", rpc, policy, onUpdate = { updates += it }),
            )
            // Poll 1 at t=0 -> clamped min 100ms -> poll 2 at t=100 -> clamped max 500ms -> poll 3 at t=600.
            assertEquals(listOf(0L, 100L, 600L), pollTimes)
            assertEquals(3, updates.size)
            assertEquals("exported", outcome.toolCallOutput!!.content.first().let { (it as cc.noharry.agent.mcp.McpContentBlock.Text).text })
            assertIs<McpTaskState.Completed>(FileMcpTaskStore(dir).get("srv", "t-1"))
        }
    }

    @Test
    fun statusNotificationWakesPollingImmediatelyWithoutWaitingFullInterval() = runTest {
        val store = InMemoryMcpTaskStore()
        val manager = McpTaskManager(store, wallClockMillis = { 1_000L }, monotonicMillis = { currentTime })
        var getCalls = 0
        val rpc = McpTaskRpcTransport { method, _ ->
            when (method) {
                McpTaskExtension.METHOD_TASKS_GET -> {
                    getCalls++
                    jsonObj("""{"taskId":"t-push","status":"working","pollInterval":30000}""")
                }
                McpTaskExtension.METHOD_TASKS_RESULT -> jsonObj("""{"content":[{"type":"text","text":"pushed-result"}]}""")
                else -> error("unexpected $method")
            }
        }
        val policy = McpTaskPollPolicy(minPollMillis = 100L, maxPollMillis = 60_000L, maxWaitMillis = 120_000L)
        val deferred = async { manager.awaitCompletion("srv", "t-push", rpc, policy) }
        runCurrent()
        assertEquals(1, getCalls)

        advanceTimeBy(50L)
        val push = McpServerNotification.Custom(
            method = McpTaskExtension.NOTIFICATION_TASKS_STATUS,
            params = jsonObj("""{"taskId":"t-push","status":"completed","statusMessage":"Ready"}"""),
        )
        assertNotNull(manager.onServerNotification("srv", push))

        val outcome = assertIs<McpTaskOutcome.Completed>(deferred.await())
        assertEquals(1, getCalls)
        assertEquals(50L, currentTime)
        assertTrue(outcome.resultPayload.toString().contains("pushed-result"))
    }

    @Test
    fun inputRequiredSurfacesPauseWithoutCallbackAndResumesWithCallback() = runTest {
        val store = InMemoryMcpTaskStore()
        val manager = McpTaskManager(store, wallClockMillis = { 2_000L }, monotonicMillis = { currentTime })
        var phase = 0
        val rpc = McpTaskRpcTransport { method, _ ->
            when (method) {
                McpTaskExtension.METHOD_TASKS_GET -> when (++phase) {
                    1, 2 -> jsonObj("""{"taskId":"t-in","status":"input_required","statusMessage":"Approve deploy","elicitation":{"mode":"form","message":"Approve?"}}""")
                    else -> jsonObj("""{"taskId":"t-in","status":"completed"}""")
                }
                McpTaskExtension.METHOD_TASKS_RESULT -> jsonObj("""{"content":[{"type":"text","text":"deployed"}]}""")
                else -> error("unexpected $method")
            }
        }
        val paused = assertIs<McpTaskOutcome.InputRequired>(
            manager.awaitCompletion("srv", "t-in", rpc, McpTaskPollPolicy(minPollMillis = 10L, maxWaitMillis = 5_000L)),
        )
        assertEquals("Approve?", paused.state.prompt?.message)
        assertIs<McpTaskState.InputRequired>(store.get("srv", "t-in"))

        var promptCount = 0
        val completed = assertIs<McpTaskOutcome.Completed>(
            manager.awaitCompletion(
                serverId = "srv",
                taskId = "t-in",
                rpc = rpc,
                pollPolicy = McpTaskPollPolicy(minPollMillis = 10L, maxWaitMillis = 5_000L),
                onInputRequired = {
                    promptCount++
                    McpTaskInputAction.Resume
                },
            ),
        )
        assertEquals(1, promptCount)
        assertTrue(completed.resultPayload.toString().contains("deployed"))
    }

    @Test
    fun inputRequiredCancelPreAwaitBufferedPushAndResultRpcFailurePersistTerminalState() = runTest {
        val store = InMemoryMcpTaskStore()
        val manager = McpTaskManager(store, wallClockMillis = { 3_000L }, monotonicMillis = { currentTime })
        var cancelCalled = false
        val cancelRpc = McpTaskRpcTransport { method, _ ->
            when (method) {
                McpTaskExtension.METHOD_TASKS_GET -> jsonObj("""{"taskId":"t-c","status":"input_required"}""")
                McpTaskExtension.METHOD_TASKS_CANCEL -> {
                    cancelCalled = true
                    jsonObj("""{"taskId":"t-c","status":"cancelled","statusMessage":"Declined"}""")
                }
                else -> error("unexpected $method")
            }
        }
        val cancelled = assertIs<McpTaskOutcome.Cancelled>(
            manager.awaitCompletion("srv", "t-c", cancelRpc, onInputRequired = { McpTaskInputAction.Cancel("User declined") }),
        )
        assertTrue(cancelCalled)
        assertEquals("User declined", cancelled.reason)
        assertIs<McpTaskState.Cancelled>(store.get("srv", "t-c"))

        // Pre-await buffered push completes immediately without any tasks/get poll, and tasks/result RPC failure persists Failed.
        var getCalls = 0
        val failingResultRpc = McpTaskRpcTransport { method, _ ->
            when (method) {
                McpTaskExtension.METHOD_TASKS_GET -> {
                    getCalls++
                    jsonObj("""{"taskId":"t-buf","status":"working"}""")
                }
                McpTaskExtension.METHOD_TASKS_RESULT -> throw McpTaskRpcException(
                    code = -32050,
                    message = "Execution threw error",
                    data = jsonObj("""{"retryable":false}"""),
                )
                else -> error("unexpected $method")
            }
        }
        manager.onStatusNotification("srv", McpTaskDescriptor("t-buf", "srv", McpTaskStatus.COMPLETED, createdAtMillis = 3_000L))
        val failed = assertIs<McpTaskOutcome.Failed>(manager.awaitCompletion("srv", "t-buf", failingResultRpc))
        assertEquals(0, getCalls)
        assertEquals(-32050, failed.errorCode)
        assertIs<McpTaskState.Failed>(store.get("srv", "t-buf"))
    }

    @Test
    fun awaitCompletionRespectsMaxWaitTimeoutCoroutineCancellationAndRetryableTransportErrors() = runTest {
        val store = InMemoryMcpTaskStore()
        val manager = McpTaskManager(store, wallClockMillis = { 1_000L }, monotonicMillis = { currentTime })
        val slowRpc = McpTaskRpcTransport { _, params ->
            val id = params["taskId"]!!.jsonPrimitive.content
            jsonObj("""{"taskId":"$id","status":"working","pollInterval":500}""")
        }
        val timedOut = assertIs<McpTaskOutcome.TimedOut>(
            manager.awaitCompletion(
                "srv",
                "t-slow",
                slowRpc,
                McpTaskPollPolicy(minPollMillis = 100L, maxPollMillis = 500L, maxWaitMillis = 1_200L),
            ),
        )
        assertIs<McpTaskState.Active>(timedOut.state)
        assertTrue(timedOut.elapsedMillis >= 1_200L)

        // Cancellation propagates promptly.
        val job = async {
            manager.awaitCompletion("srv", "t-cancel-job", slowRpc, McpTaskPollPolicy(maxWaitMillis = 60_000L))
        }
        runCurrent()
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }

        // Transient retryable transport error recovers within maxConsecutiveTransportErrors.
        var attempts = 0
        val flakyRpc = McpTaskRpcTransport { method, _ ->
            when (method) {
                McpTaskExtension.METHOD_TASKS_GET -> {
                    if (++attempts <= 2) throw McpTaskTransportException("temporary 503", statusCode = 503, retryable = true)
                    jsonObj("""{"taskId":"t-flaky","status":"completed"}""")
                }
                McpTaskExtension.METHOD_TASKS_RESULT -> jsonObj("""{"content":[{"type":"text","text":"recovered"}]}""")
                else -> error("unexpected $method")
            }
        }
        val ok = assertIs<McpTaskOutcome.Completed>(
            manager.awaitCompletion(
                "srv",
                "t-flaky",
                flakyRpc,
                McpTaskPollPolicy(defaultPollMillis = 50L, minPollMillis = 10L, maxWaitMillis = 5_000L, maxConsecutiveTransportErrors = 2),
            ),
        )
        assertEquals(3, attempts)
        assertTrue(ok.resultPayload.toString().contains("recovered"))
    }

    @Test
    fun recoverPendingTasksReconcilesAllOutcomesAcrossSimulatedProcessRestart() = runTest {
        withTempDir("mgr-restart") { dir ->
            seedInFlightTasksBeforeCrash(dir)

            // Simulated Process 2: brand new FileMcpTaskStore + brand new McpTaskManager on the same directory.
            val restartedStore = FileMcpTaskStore(dir)
            val restartedManager = McpTaskManager(restartedStore, wallClockMillis = { 50_000L }, monotonicMillis = { currentTime })
            val recovered = restartedManager.recoverPendingTasks("srv", restartRecoveryRpc())
            val byId = recovered.associateBy(McpTaskRecoveredTask::taskId)

            assertEquals(setOf("t-done", "t-fail", "t-cancelled", "t-expired", "t-still", "t-input", "t-offline"), byId.keys)
            val doneEntry = byId.getValue("t-done")
            assertEquals("generate_report", doneEntry.toolName)
            assertEquals("thread-1", doneEntry.threadId)
            val doneOutcome = assertIs<McpTaskOutcome.Completed>(assertIs<McpTaskRecoveryStatus.Finalized>(doneEntry.status).outcome)
            assertTrue(doneOutcome.resultPayload.toString().contains("offline-report"))

            val failOutcome = assertIs<McpTaskOutcome.Failed>(assertIs<McpTaskRecoveryStatus.Finalized>(byId.getValue("t-fail").status).outcome)
            assertEquals("OOM on worker", failOutcome.errorMessage)

            assertIs<McpTaskOutcome.Cancelled>(assertIs<McpTaskRecoveryStatus.Finalized>(byId.getValue("t-cancelled").status).outcome)
            val expiredOutcome = assertIs<McpTaskOutcome.Failed>(assertIs<McpTaskRecoveryStatus.Finalized>(byId.getValue("t-expired").status).outcome)
            assertEquals(McpTaskRpcException.CODE_TASK_NOT_FOUND, expiredOutcome.errorCode)

            assertIs<McpTaskRecoveryStatus.StillActive>(byId.getValue("t-still").status)
            assertIs<McpTaskRecoveryStatus.InputRequired>(byId.getValue("t-input").status)
            assertIs<McpTaskRecoveryStatus.Unreachable>(byId.getValue("t-offline").status)

            // Simulated Process 3 verifies only non-finalized tasks remain pending on disk.
            val verifyStore = FileMcpTaskStore(dir)
            assertEquals(setOf("t-still", "t-input", "t-offline"), verifyStore.listPending("srv").map { it.descriptor.taskId }.toSet())
            assertIs<McpTaskState.Completed>(verifyStore.get("srv", "t-done"))
            assertIs<McpTaskState.Failed>(verifyStore.get("srv", "t-expired"))
        }
    }

    @Test
    fun trackAcceptedOverloadAndHttp404RecoveryWorkEndToEnd() = runTest {
        withTempDir("mgr-accepted") { dir ->
            val store = FileMcpTaskStore(dir)
            val manager = McpTaskManager(store, wallClockMillis = { 5_000L }, monotonicMillis = { currentTime })
            val accepted = cc.noharry.agent.mcp.McpCallOutcome.TaskAccepted(
                taskId = "t-404",
                status = "working",
                pollAfterMs = 200L,
                raw = jsonObj("""{"task":{"taskId":"t-404","status":"working","pollInterval":200,"ttl":60000}}"""),
            )
            val state = manager.trackAccepted("srv", "long_tool", accepted, threadId = "th-4", callId = "c-4")
            assertIs<McpTaskState.Active>(state)
            assertEquals(60_000L, state.descriptor.ttlMillis)

            // Fresh manager simulates restart when server returns HTTP 404 for expired task.
            val restarted = McpTaskManager(FileMcpTaskStore(dir), wallClockMillis = { 90_000L })
            val rpc404 = McpTaskRpcTransport { _, _ ->
                throw McpTaskTransportException("Not found", statusCode = 404, retryable = false)
            }
            val recovered = restarted.recoverPendingTasks("srv", rpc404)
            assertEquals(1, recovered.size)
            val outcome = assertIs<McpTaskOutcome.Failed>(assertIs<McpTaskRecoveryStatus.Finalized>(recovered.first().status).outcome)
            assertEquals(404, outcome.errorCode)
            assertTrue(FileMcpTaskStore(dir).listPending("srv").isEmpty())
        }
    }

    @Test
    fun recoverPendingTasksPreservesPendingRecordOnTransientInternalRpcErrorAndRecoversLater() = runTest {
        withTempDir("mgr-transient-rpc") { dir ->
            val store = FileMcpTaskStore(dir)
            val manager = McpTaskManager(store, wallClockMillis = { 10_000L }, monotonicMillis = { currentTime })
            val desc = McpTaskDescriptor("t-32603", "srv", McpTaskStatus.WORKING, createdAtMillis = 10_000L)
            manager.trackAccepted("srv", "build_index", desc, threadId = "th-1", callId = "c-1")

            var attempt = 0
            val rpc = McpTaskRpcTransport { method, _ ->
                when (method) {
                    McpTaskExtension.METHOD_TASKS_GET -> when (++attempt) {
                        1 -> throw McpTaskRpcException(McpTaskRpcException.CODE_INTERNAL_ERROR, "Database temporarily overloaded")
                        else -> jsonObj("""{"taskId":"t-32603","status":"completed"}""")
                    }
                    McpTaskExtension.METHOD_TASKS_RESULT -> if (attempt == 2) {
                        throw McpTaskRpcException(McpTaskRpcException.CODE_INTERNAL_ERROR, "Result store busy")
                    } else {
                        jsonObj("""{"content":[{"type":"text","text":"index-ready"}]}""")
                    }
                    else -> error("unexpected $method")
                }
            }

            // Attempt 1: tasks/get returns -32603 -> NOT finalized, stays in listPendingRecords().
            val first = manager.recoverPendingTasks("srv", rpc).single()
            val firstStatus = assertIs<McpTaskRecoveryStatus.Unreachable>(first.status)
            assertTrue(firstStatus.retryable)
            assertEquals(listOf("t-32603"), store.listPendingRecords("srv").map { it.state.descriptor.taskId })

            // Attempt 2: tasks/get says completed, tasks/result returns -32603 -> STILL pending!
            val second = manager.recoverPendingTasks("srv", rpc).single()
            assertTrue(assertIs<McpTaskRecoveryStatus.Unreachable>(second.status).retryable)
            assertEquals(listOf("t-32603"), store.listPendingRecords("srv").map { it.state.descriptor.taskId })

            // Attempt 3: succeeds cleanly and finalizes to Completed.
            val third = manager.recoverPendingTasks("srv", rpc).single()
            val done = assertIs<McpTaskOutcome.Completed>(assertIs<McpTaskRecoveryStatus.Finalized>(third.status).outcome)
            assertTrue(done.resultPayload.toString().contains("index-ready"))
            assertTrue(store.listPendingRecords("srv").isEmpty())
        }
    }

    @Test
    fun recoverPendingTasksDoesNotFinalizeOnInternalErrorContainingExpiredMessage() = runTest {
        withTempDir("mgr-transient-expired") { dir ->
            val store = FileMcpTaskStore(dir)
            val manager = McpTaskManager(store, wallClockMillis = { 10_000L }, monotonicMillis = { currentTime })
            val desc = McpTaskDescriptor("t-db-exp", "srv", McpTaskStatus.WORKING, createdAtMillis = 10_000L)
            manager.trackAccepted("srv", "sync_data", desc, threadId = "th-2", callId = "c-2")

            var attempt = 0
            val rpc = McpTaskRpcTransport { method, _ ->
                when (method) {
                    McpTaskExtension.METHOD_TASKS_GET -> when (++attempt) {
                        1 -> throw McpTaskRpcException(McpTaskRpcException.CODE_INTERNAL_ERROR, "Database connection expired")
                        2 -> throw McpTaskRpcException(-32000, "Backend pool lease expired")
                        3 -> throw McpTaskRpcException(McpTaskRpcException.CODE_INVALID_PARAMS, "Invalid cursor header")
                        else -> jsonObj("""{"taskId":"t-db-exp","status":"completed"}""")
                    }
                    McpTaskExtension.METHOD_TASKS_RESULT -> jsonObj("""{"content":[{"type":"text","text":"synced-ok"}]}""")
                    else -> error("unexpected $method")
                }
            }

            repeat(3) {
                val recovered = manager.recoverPendingTasks("srv", rpc).single()
                assertIs<McpTaskRecoveryStatus.Unreachable>(recovered.status)
                assertEquals(listOf("t-db-exp"), store.listPendingRecords("srv").map { it.state.descriptor.taskId })
            }

            val finalRecovered = manager.recoverPendingTasks("srv", rpc).single()
            val completed = assertIs<McpTaskOutcome.Completed>(assertIs<McpTaskRecoveryStatus.Finalized>(finalRecovered.status).outcome)
            assertTrue(completed.resultPayload.toString().contains("synced-ok"))
            assertTrue(store.listPendingRecords("srv").isEmpty())
        }
    }

    @Test
    fun rpcExceptionClassificationSeparatesTransientErrorsFromDefinitiveTaskNotFound() {
        val dbExpired = McpTaskRpcException(McpTaskRpcException.CODE_INTERNAL_ERROR, "Database connection expired")
        assertTrue(dbExpired.isTransientServerError)
        assertTrue(!dbExpired.isTaskNotFound)
        assertTrue(!dbExpired.isTaskCancelled)

        val serverExpired = McpTaskRpcException(-32000, "Upstream session expired")
        assertTrue(serverExpired.isTransientServerError)
        assertTrue(!serverExpired.isTaskNotFound)

        val invalidNonTask = McpTaskRpcException(McpTaskRpcException.CODE_INVALID_PARAMS, "Invalid page limit")
        assertTrue(!invalidNonTask.isTransientServerError)
        assertTrue(!invalidNonTask.isTaskNotFound)

        val invalidTask = McpTaskRpcException(McpTaskRpcException.CODE_INVALID_PARAMS, "Unknown task t-9")
        assertTrue(!invalidTask.isTransientServerError)
        assertTrue(invalidTask.isTaskNotFound)

        val structuredNotFound = McpTaskRpcException(-32000, "Gone", data = jsonObj("""{"reason":"task_expired"}"""))
        assertTrue(!structuredNotFound.isTransientServerError)
        assertTrue(structuredNotFound.isTaskNotFound)
    }

    private suspend fun seedInFlightTasksBeforeCrash(dir: String) {
        val process1Store = FileMcpTaskStore(dir)
        val process1Manager = McpTaskManager(process1Store, wallClockMillis = { 10_000L })
        val ids = listOf("t-done", "t-fail", "t-cancelled", "t-expired", "t-still", "t-input", "t-offline")
        ids.forEachIndexed { index, id ->
            val desc = McpTaskDescriptor(id, "srv", McpTaskStatus.WORKING, createdAtMillis = 10_000L + index, ttlMillis = 30_000L)
            process1Manager.trackAccepted("srv", "generate_report", desc, threadId = "thread-1", callId = "call-$id")
        }
    }

    @Test
    fun recoverPendingTasksPreservesPendingTaskOnTransientTasksResultServerError() = runTest {
        val store = InMemoryMcpTaskStore()
        val manager = McpTaskManager(store, wallClockMillis = { 10_000L })
        val desc = McpTaskDescriptor("t-res-transient", "srv", McpTaskStatus.WORKING, createdAtMillis = 9_000L)
        manager.trackAccepted("srv", "report", desc)

        var resultAttempt = 0
        val rpc = McpTaskRpcTransport { method, _ ->
            when (method) {
                McpTaskExtension.METHOD_TASKS_GET -> jsonObj("""{"taskId":"t-res-transient","status":"completed"}""")
                McpTaskExtension.METHOD_TASKS_RESULT -> {
                    resultAttempt++
                    if (resultAttempt == 1) {
                        throw McpTaskRpcException(-32000, "Backend pool lease expired")
                    }
                    jsonObj("""{"content":[{"type":"text","text":"recovered-result"}]}""")
                }
                else -> error("unexpected $method")
            }
        }
        val first = manager.recoverPendingTasks("srv", rpc).single()
        assertIs<McpTaskRecoveryStatus.Unreachable>(first.status)
        assertEquals(listOf("t-res-transient"), store.listPendingRecords("srv").map { it.state.descriptor.taskId })

        val second = manager.recoverPendingTasks("srv", rpc).single()
        val done = assertIs<McpTaskOutcome.Completed>(assertIs<McpTaskRecoveryStatus.Finalized>(second.status).outcome)
        assertTrue(done.resultPayload.toString().contains("recovered-result"))
        assertEquals(emptyList(), store.listPendingRecords("srv"))
    }

    private fun restartRecoveryRpc(): McpTaskRpcTransport = McpTaskRpcTransport { method, params ->
        val id = params["taskId"]!!.jsonPrimitive.content
        if (method == McpTaskExtension.METHOD_TASKS_RESULT) {
            return@McpTaskRpcTransport jsonObj("""{"content":[{"type":"text","text":"offline-report"}]}""")
        }
        when (id) {
            "t-done" -> jsonObj("""{"taskId":"t-done","status":"completed"}""")
            "t-fail" -> jsonObj("""{"taskId":"t-fail","status":"failed","statusMessage":"OOM on worker"}""")
            "t-cancelled" -> jsonObj("""{"taskId":"t-cancelled","status":"cancelled","statusMessage":"Admin cancelled"}""")
            "t-expired" -> throw McpTaskRpcException(McpTaskRpcException.CODE_TASK_NOT_FOUND, "Task expired or not found")
            "t-still" -> jsonObj("""{"taskId":"t-still","status":"working","statusMessage":"70%"}""")
            "t-input" -> jsonObj("""{"taskId":"t-input","status":"input_required","statusMessage":"Provide API key"}""")
            "t-offline" -> throw McpTaskTransportException("Connection refused", retryable = true)
            else -> error("unexpected task $id")
        }
    }

    private fun jsonObj(raw: String): JsonObject =
        Json.parseToJsonElement(raw).jsonObject

    private suspend fun withTempDir(prefix: String, block: suspend (String) -> Unit) {
        val root = platformTempDirectoryPath().trimEnd('/')
        val dir = "$root/mcp-task-mgr-$prefix-${PlatformClock.currentTimeMillis()}-${PlatformClock.monotonicNanos()}"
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
