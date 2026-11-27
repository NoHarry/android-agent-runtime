@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.SteerResult
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.TurnResult
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.SubagentConfig
import cc.noharry.agent.runtime.SubagentLauncher
import cc.noharry.agent.runtime.Subagents
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.RoundOutcomeKind
import cc.noharry.agent.runtime.log.records.RoundOutcomeRecord
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ToolsActivationRecord
import cc.noharry.agent.runtime.log.records.RunStatus
import cc.noharry.agent.runtime.log.records.RunStatusRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.RuntimeContextContribution
import cc.noharry.agent.spi.RuntimeContextProvider
import cc.noharry.agent.spi.RuntimeContextRequest
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.mcp.McpClientProvider
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A turn's span of its thread's log as the loop writes it (`docs/design/log-as-source-detail.md` 1.7, 1.8): the records
 * in order, durable at F1, F2, F3, F4 and F10, and a turn whose log fails stops with its code before the next request.
 */
class TurnLogTest {
    private val root: File = Files.createTempDirectory("turn-log-").toFile()
    private val faults = MutableFaults()

    @Test
    fun aTurnsRecordsAreDurableAtEachFlushPoint() = runBlocking {
        val durableAt = HashMap<String, Pair<Long, Long>>()
        lateinit var log: () -> ThreadLog
        fun note(point: String, type: String) {
            val current = log()
            val last = current.all().last { it.type == type }.seq
            durableAt[point] = last to current.durableSeq
        }
        val tool = Acting { note("F3", RecordType.TOOL_STARTED.wireName) }
        val model = RecordingModel { index, request ->
            note("F2 $index", RecordType.MODEL_REQUEST.wireName)
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"open the door"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ToolCall("c1", request.tools.first { it.name.endsWith("open_door") }.name, "{}"), ModelEvent.Completed)
                else -> emitAll(finish("Open."), ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(JdbcLogStorage.Factory()).tools(tool).build()
        val thread = runtime.startThread()
        log = { checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(thread.id)) }
        assertEquals("F1 record 0 committed to database (D12)", 0L, log().committedSeq)
        val events = thread.runStreamed("open the door")
            .onEach { if (it is ThreadEvent.TurnStarted) { note("F1", RecordType.THREAD_CREATED.wireName); note("F10", RecordType.USER_MESSAGE.wireName) } }
            .toList().also { _ -> note("F4", RecordType.RUN_FINISHED.wireName) }
        assertTrue(events.last() is ThreadEvent.TurnCompleted)
        durableAt.forEach { (point, at) -> assertTrue("$point: ${at.first} durable by ${at.second}", at.second >= at.first) }
        assertEquals(setOf("F1", "F10", "F2 0", "F2 1", "F2 2", "F3", "F4"), durableAt.keys)

        val types = withoutDiagnostics(log().all())
        assertEquals(
            listOf("thread.created", "run.started", "user.message", "message", "run.status", "run.status", "request.header", "model.request"),
            types.take(8),
        )
        assertEquals("run.finished", types.last())
        val records = log().all().mapNotNull { it.payload() }
        assertEquals(listOf(RunStatus.QUEUED, RunStatus.RUNNING), records.filterIsInstance<RunStatusRecord>().map { it.status })
        assertEquals(listOf(false), records.filterIsInstance<ToolStartedRecord>().filter { it.name.endsWith("open_door") }.map { it.readOnly })
        assertEquals(
            listOf(MessageOrigin.INPUT, MessageOrigin.ROUND, MessageOrigin.ROUND, MessageOrigin.ROUND, MessageOrigin.ROUND, MessageOrigin.FINAL),
            records.filterIsInstance<MessageRecord>().map { it.origin },
        )
        val rounds = records.filterIsInstance<RoundOutcomeRecord>()
        assertEquals(listOf(RoundOutcomeKind.TOOL_RESULTS, RoundOutcomeKind.TOOL_RESULTS, RoundOutcomeKind.FINISHED), rounds.map { it.outcome })
        assertEquals(listOf(emptyList(), emptyList(), listOf("finish-${"Open.".hashCode()}")), rounds.map { it.dropped })
        assertEquals(records.filterIsInstance<ModelRequestRecord>().size, rounds.size)
        val finished = records.filterIsInstance<RunFinishedRecord>().single()
        assertEquals(TurnStatus.COMPLETED to 3, finished.status to finished.rounds)
        assertEquals(3, records.filterIsInstance<ModelRequestRecord>().size)
        runtime.closeAndJoin()
    }

    /** The records' types but `diag`: the run's diagnostics (workpad, evidence, trace; P7), ignorable, in its span. */
    private fun withoutDiagnostics(records: List<LogRecord>): List<String> {
        assertTrue(records.filter { it.type == "diag" }.all { it.ignorable && it.span != null })
        return records.map { it.type }.filter { it != "diag" }
    }

    @Test
    fun aLogThatCannotCommitBeforeARequestFailsTheTurnAndTheModelGetsNothing() = runBlocking {
        val model = RecordingModel { _, _ -> emitAll(finish("Done."), ModelEvent.Completed) }
        val failing = object : RuntimeContextProvider {
            override val id = "fails-the-log"

            override suspend fun provide(request: RuntimeContextRequest): RuntimeContextContribution {
                // After the turn's start is durable (F10), before its first request (F2).
                faults.hook = { _, _ -> throw java.io.IOException("disk full") }
                return RuntimeContextContribution.empty(id)
            }
        }
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(JdbcLogStorage.Factory(faults))
            .contextProvider(failing).build()
        val thread = runtime.startThread()

        val failed = thread.runStreamed("hello").toList().last()

        assertTrue(failed.toString(), failed is ThreadEvent.TurnFailed)
        assertEquals("STORAGE_FAILED", (failed as ThreadEvent.TurnFailed).error.code)
        assertTrue(failed.error.recoverable)
        assertEquals(0, model.sent.size)
        runtime.closeAndJoin()
    }

    @Test
    fun aTurnWhoseStartCannotCommitFailsBeforeItIsToldStartedAndTheNextTurnGoesOn() = runBlocking {
        val model = RecordingModel { index, _ -> emitAll(finish("Done $index."), ModelEvent.Completed) }
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(JdbcLogStorage.Factory(faults)).build()
        val thread = runtime.startThread()
        faults.hook = { _, _ -> throw java.io.IOException("disk full") }

        val failed = thread.runStreamed("hello").toList()

        assertEquals("STORAGE_FAILED", (failed.last() as ThreadEvent.TurnFailed).error.code)
        assertEquals(0, model.sent.size)
        faults.hook = { _, _ -> }
        assertEquals(TurnStatus.COMPLETED, thread.run("again").status)
        assertEquals(1, model.sent.size)
        runtime.closeAndJoin()
    }

    @Test
    fun aSpanLeftOpenByAFailedTurnIsClosedWhenTheNextOneStarts() = runBlocking {
        var fail = true
        val model = RecordingModel { index, _ -> emitAll(finish("Done $index."), ModelEvent.Completed) }
        val failing = object : RuntimeContextProvider {
            override val id = "fails-once"

            override suspend fun provide(request: RuntimeContextRequest): RuntimeContextContribution {
                if (fail) faults.hook = { _, _ -> throw java.io.IOException("disk full") }
                return RuntimeContextContribution.empty(id)
            }
        }
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(JdbcLogStorage.Factory(faults))
            .contextProvider(failing).build()
        val thread = runtime.startThread()
        assertTrue(thread.runStreamed("hello").toList().last() is ThreadEvent.TurnFailed)
        fail = false
        faults.hook = { _, _ -> }

        assertEquals(TurnStatus.COMPLETED, thread.run("again").status)

        val finished = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(thread.id)).all()
            .mapNotNull { it.payload() as? RunFinishedRecord }
        assertEquals(listOf(TurnStatus.INTERRUPTED to true, TurnStatus.COMPLETED to false), finished.map { it.status to it.recovered })
        runtime.closeAndJoin()
    }

    @Test
    fun anApprovalIsDurableWhenShownAndSteeringWhenAcceptedAndTheRunEndsWithItsResult() = runBlocking {
        val durableAt = HashMap<String, Pair<Long, Long>>()
        lateinit var log: () -> ThreadLog
        fun note(point: String, type: String) {
            val current = log()
            durableAt[point] = current.all().last { it.type == type }.seq to current.durableSeq
        }
        val streaming = CompletableDeferred<Unit>()
        val steered = CompletableDeferred<Unit>()
        val model = doorAfterSteering(streaming, steered)
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(JdbcLogStorage.Factory())
            .tools(Acting { }).hook(AskForTheDoor).build()
        val thread = runtime.startThread()
        log = { checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(thread.id)) }
        val turn = async {
            thread.runStreamed("open the door").onEach { event ->
                val item = (event as? ThreadEvent.ItemStarted)?.item
                if (item is Approval) {
                    note("F5", RecordType.APPROVAL_ASKED.wireName)
                    item.approve()
                }
            }.toList()
        }
        streaming.await()
        assertEquals(SteerResult.ACCEPTED, thread.steer("quietly"))
        note("F6", RecordType.INPUT_RECEIVED.wireName)
        steered.complete(Unit)
        assertTrue(turn.await().last() is ThreadEvent.TurnCompleted)
        durableAt.forEach { (point, at) -> assertTrue("$point: ${at.first} durable by ${at.second}", at.second >= at.first) }
        assertEquals(setOf("F5", "F6"), durableAt.keys)

        val records = log().all().mapNotNull { it.payload() }
        val started = records.filterIsInstance<RunStartedRecord>().single()
        assertTrue("the ledger's salt", !started.ledgerSalt.isNullOrBlank())
        assertEquals(ApprovalSource.USER, records.filterIsInstance<ToolStartedRecord>().single { it.callId == "c1" }.approvedBy)
        assertTrue(records.filterIsInstance<ToolsActivationRecord>().any { tools -> tools.activated.any { it.name.endsWith("open_door") } })
        val finished = records.filterIsInstance<RunFinishedRecord>().single()
        assertEquals(RuntimeCompletionOutcome.SUCCEEDED, finished.completion?.outcome)
        assertEquals("COMPLETED", (finished.result?.get("status") as? kotlinx.serialization.json.JsonPrimitive)?.content)
        // The run's budget as its loop counted it: three rounds; search_tools, the door and finish (only update_todo is free).
        assertEquals(3 to 3, finished.rounds to finished.toolCalls)
        runtime.closeAndJoin()
    }

    @Test
    fun aTurnCutWhileItsRequestWaitsForF2EndsThatRequestCancelledAndSendsNothing() = runBlocking {
        val model = RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) }
        val driver = SlowCommit(JdbcLogStorage.Factory())
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(driver).build()
        val thread = runtime.startThread()
        val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(thread.id))
        val turn = async(Dispatchers.IO) {
            driver.slow = true
            thread.run("hi")
        }
        // The request is appended; its commit, which F2 waits for, is slow: the turn is cut meanwhile.
        while (log.all().none { it.type == RecordType.MODEL_REQUEST.wireName }) delay(5)
        thread.interrupt()
        val result = turn.await()
        driver.slow = false

        assertEquals(TurnStatus.INTERRUPTED, result.status)
        assertEquals("nothing was sent", 0, model.sent.size)
        val records = log.all()
        val requests = records.filter { it.type == RecordType.MODEL_REQUEST.wireName }.map { it.seq }
        val responses = records.mapNotNull { it.payload() as? ModelResponseRecord }
        assertEquals(requests, responses.map { it.request })
        assertEquals(listOf(ResponseStatus.CANCELLED), responses.map { it.status })
        val finished = records.mapNotNull { it.payload() as? RunFinishedRecord }.single()
        assertEquals(TurnStatus.INTERRUPTED to false, finished.status to finished.recovered)
        runtime.closeAndJoin()
    }

    @Test
    fun aModelCallsTimeStartsOnceItsRequestIsDurable() = runBlocking {
        val model = RecordingModel { _, _ -> emitAll(finish("ok"), ModelEvent.Completed) }
        val driver = SlowCommit(JdbcLogStorage.Factory())
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(driver).build()
        val thread = runtime.startThread()
        driver.slow = true
        assertEquals(TurnStatus.COMPLETED, thread.run("hi").status)
        driver.slow = false

        val calls = runtime.diagnostics.querySessionEvents(SessionEventQuery(thread.id, types = setOf(SessionEventType.MODEL_RESPONSE)))
            .map { it.payload as SessionEventPayload.ModelResponse }
        assertEquals(1, calls.size)
        assertTrue("the call took ${calls.single().durationMs} ms, the wait for F2 (400 ms) left out", calls.single().durationMs < 400)
        runtime.closeAndJoin()
    }

    @Test
    fun aTurnCutWhileItsStartWaitsForF10ClosesItsOwnSpanAsCutNotAsRecovered() = runBlocking {
        val model = RecordingModel { index, _ -> emitAll(finish("Done $index."), ModelEvent.Completed) }
        val driver = SlowCommit(JdbcLogStorage.Factory())
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(driver).build()
        val thread = runtime.startThread()
        val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(thread.id))
        val turn = async(Dispatchers.IO) {
            driver.slow = true
            thread.run("hi")
        }
        while (log.all().none { it.type == RecordType.USER_MESSAGE.wireName }) delay(5)
        thread.interrupt()
        assertEquals(TurnStatus.INTERRUPTED, turn.await().status)
        driver.slow = false
        assertEquals(TurnStatus.COMPLETED, thread.run("again").status)

        val finished = log.all().mapNotNull { it.payload() as? RunFinishedRecord }
        assertEquals(listOf(TurnStatus.INTERRUPTED to false, TurnStatus.COMPLETED to false), finished.map { it.status to it.recovered })
        assertEquals(1, model.sent.size)
        runtime.closeAndJoin()
    }

    @Test
    fun aSpawnedChildStartsOnlyOnceItsParentsCallIsDurable() = runBlocking {
        lateinit var log: () -> ThreadLog
        var durableAtStart: Pair<Long, Long>? = null
        val subagents = Subagents(
            SubagentConfig(),
            SubagentLauncher { _ ->
                flow {
                    val current = log()
                    val spawn = current.all().last { it.type == RecordType.TOOL_STARTED.wireName }.seq
                    durableAtStart = spawn to current.durableSeq
                    emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "done", emptyList())))
                }
            },
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("a1", "spawn_agent", """{"task":"look it up","label":"look"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.ToolCall("w1", "wait_agent", """{"timeout_seconds":5}"""), ModelEvent.Completed)
                else -> emitAll(finish("Found."), ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).storageDriver(JdbcLogStorage.Factory())
            .workspaceRoot(Files.createTempDirectory("turn-log-workspace-").toFile()).subagents(subagents).build()
        val thread = runtime.startThread()
        log = { checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(thread.id)) }
        assertEquals(TurnStatus.COMPLETED, thread.run("find it").status)

        val (spawn, durable) = checkNotNull(durableAtStart) { "the child ran" }
        assertTrue("tool.started $spawn durable by $durable when the child starts", durable >= spawn)
        val started = log().all().mapNotNull { it.payload() as? ToolStartedRecord }.associate { it.name to it.readOnly }
        assertEquals(false to true, started["spawn_agent"] to started["wait_agent"])
        runtime.closeAndJoin()
    }

    /** A driver whose commits each take 400 ms while [slow], as a slow disk's would. */
    private class SlowCommit(private val inner: LogStorageFactory) : LogStorageFactory {
        @Volatile
        var slow = false
        override val name: String get() = inner.name

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = inner.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun commit(batch: CommitBatch) {
                    if (slow) Thread.sleep(400)
                    storage.commit(batch)
                }
            }
        }

        override fun syncDirectory(dir: File) = inner.syncDirectory(dir)
    }

    /**
     * Finds the door, then, once [streaming] is told the second request streams and [steered] says the person steered,
     * opens it, and finishes.
     */
    private fun doorAfterSteering(streaming: CompletableDeferred<Unit>, steered: CompletableDeferred<Unit>) = RecordingModel { index, request ->
        when (index) {
            0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"open the door"}"""), ModelEvent.Completed)
            1 -> {
                streaming.complete(Unit)
                steered.await()
                emitAll(ModelEvent.ToolCall("c1", request.tools.first { it.name.endsWith("open_door") }.name, "{}"), ModelEvent.Completed)
            }
            else -> emitAll(finish("Open."), ModelEvent.Completed)
        }
    }

    /** Asks before the door opens, unless the person approved it. */
    private object AskForTheDoor : RuntimeHook {
        override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision =
            if (context.approvedConfirmation || !call.toolName.endsWith("open_door")) HookDecision.Allow()
            else HookDecision.RequireConfirmation("door", "Open the door?")
    }

    /** One acting tool, `open_door`; [ran] is told when its body runs. */
    private class Acting(private val ran: () -> Unit) : McpClientProvider {
        override val serverId = "door"
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()

        override suspend fun listTools(): List<ToolDescriptor> =
            listOf(ToolDescriptor("open_door", "opens the door", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name))

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            ran()
            return ToolCallResult(success = true, resultJson = """{"ok":true}""")
        }
    }
}
