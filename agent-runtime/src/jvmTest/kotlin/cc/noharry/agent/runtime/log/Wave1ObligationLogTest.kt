@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.HookChainPort
import cc.noharry.agent.kernel.core.loop.ModelImageRequestView
import cc.noharry.agent.kernel.core.loop.NativeLoopLog
import cc.noharry.agent.kernel.core.loop.NativeToolUseController
import cc.noharry.agent.kernel.core.loop.ToolAuthorization
import cc.noharry.agent.kernel.core.tools.DynamicToolRegistry
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ObligationRecord
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeActionStatus
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave1ObligationLogTest {
    @Test
    fun cancellingTheNextRoundPreservesTheFailedActionsReceipt() = runBlocking {
        for (receipt in listOf(RuntimeCommitStatus.COMMITTED, RuntimeCommitStatus.NO_CHANGE_REQUIRED)) {
            val nextRound = CompletableDeferred<Unit>()
            val provider = Store(ToolCallResult(false, """{"ok":false,"code":"POST_NOTIFY_ERR"}""", commitStatus = receipt))
            val scenario = RebuildScenario(model(nextRound)) { tools(provider) }
            scenario.runtime.use { runtime ->
                val thread = runtime.startThread()
                val turn = async(Dispatchers.Default) { thread.run("Save the entry") }
                withTimeout(10_000) { nextRound.await() }
                thread.interrupt()
                assertEquals(TurnStatus.INTERRUPTED, turn.await().status)
                val changes = scenario.log(thread.id).obligations()
                assertEquals(receipt, changes.single { it.status == RuntimeActionStatus.FAILED }.commit)
                assertEquals(RuntimeActionStatus.CANCELLED, changes.last().status)
                assertEquals(receipt, changes.last().commit)
                assertFalse(changes.last().retryable)
            }
        }
    }

    @Test
    fun cancellationDuringF3RecordsNotCommittedInHistoryAndLedger() = runBlocking {
        val gate = StartCommitGate()
        val provider = Store(ToolCallResult(true, """{"ok":true,"committed":true}"""))
        val scenario = RebuildScenario(model()) { tools(provider).storageDriver(gate) }
        scenario.runtime.use { runtime ->
            val thread = runtime.startThread()
            val log = scenario.log(thread.id)
            val turn = async(Dispatchers.Default) { thread.run("Save the entry") }
            try {
                withTimeout(10_000) {
                    gate.waiting.await()
                    while (!log.hasFullWaiters) yield()
                }
                thread.interrupt()
            } finally {
                gate.release.countDown()
            }
            assertEquals(TurnStatus.INTERRUPTED, turn.await().status)
            assertEquals(0, provider.calls.get())
            val changes = log.obligations()
            assertTrue(changes.none { it.status == RuntimeActionStatus.STARTED })
            val cancelled = changes.last()
            assertEquals(RuntimeActionStatus.CANCELLED, cancelled.status)
            assertEquals(RuntimeCommitStatus.NOT_COMMITTED, cancelled.commit)
            val records = log.all()
            val result = records.mapNotNull { (it.payload(log.blobSource) as? MessageRecord)?.m }
                .single { it.toolCallId == "save" && it.role == "tool" }
                .resolve({ seq -> records.single { it.seq == seq } }, log.blobSource)
                .toModelMessage { error("Unexpected image") }
            val json = Json.parseToJsonElement(result.content).jsonObject
            assertEquals(JsonPrimitive("TOOL_CALL_CANCELLED"), json["code"])
            assertEquals(JsonPrimitive(cancelled.commit.name), json["commitStatus"])
            assertEquals(JsonPrimitive(false), json["retryable"])
        }
    }

    @Test
    fun cancellationAfterF3BeforeDispatchSettlesTheStartInHistoryAndLedger() = runBlocking {
        val context = MaterializerContext(sessionId = "session", runId = "post-f3")
        val span = spanFor(context.runId)
        val recorder = LoggingSessionRecorder(LoopSessionRecorder.noop(), span)
        val provider = Store(ToolCallResult(true, """{"ok":true}"""))
        val controller = NativeToolUseController(
            ToolProviderRegistry(listOf(provider)), workspace = null, hookChain = HookChainPort.empty(),
            sessionRecorder = recorder, obligationLedger = NativeLoopLog(span, ModelImageRequestView()).newObligationLedger(),
            beforeToolBody = { id, flush ->
                val body = span.beforeToolBody(id, flush)
                assertTrue(body.startedSeq in 1..span.log.durableSeq)
                // F3 returned successfully. The next cancellation check is inside the provider permit.
                currentCoroutineContext().cancel()
                body
            },
        )
        val event = ModelEvent.ToolCall("save", "mcp__store__save_entry", "{}")
        val call = span.append(ToolCallRecord(1, 0, event.id, name = event.name, arguments = event.argumentsJson))
        recorder.recordToolStarted(context, event, DynamicToolSource.BACKEND)
        val tools = DynamicToolRegistry(ToolActivationStore()).tools(context)
        val allowed = controller.prepareBackendTool(event, context, tools) as ToolAuthorization.Allowed
        val job = launch { controller.executePreparedBackendTool(allowed, event, context) }
        withTimeout(5_000) { job.join() }
        assertTrue(job.isCancelled)
        assertEquals(0, provider.calls.get())
        span.flush()
        val changes = span.log.obligations()
        assertTrue(changes.none { it.status == RuntimeActionStatus.STARTED })
        assertEquals(RuntimeActionStatus.CANCELLED, changes.last().status)
        assertEquals(RuntimeCommitStatus.NOT_COMMITTED, changes.last().commit)
        val records = span.log.all()
        assertEquals(1, records.count { it.recordType == RecordType.TOOL_RESULT })
        for (cancelled in listOf(true, false)) {
            val result = RoundSurface.result(call, records, cancelled, span.blobs)
                .resolve({ seq -> records.single { it.seq == seq } }, span.blobs).toModelMessage { error("Unexpected image") }
            val json = Json.parseToJsonElement(result.content).jsonObject
            assertEquals(JsonPrimitive("TOOL_CALL_CANCELLED"), json["code"])
            assertEquals(JsonPrimitive(changes.last().commit.name), json["commitStatus"])
        }
        endSpan(context.runId, span)
    }

    @Test
    fun registeredOpaqueErrorCodeIsRedactedBeforeBoundingAndPersistence() = runBlocking {
        val secret = "x7Db9qSa".repeat(8) + "Z"
        assertEquals(65, secret.length)
        val provider = Store(ToolCallResult(false, """{"ok":false,"code":"$secret"}"""))
        val scenario = RebuildScenario(model()) { tools(provider).redact { listOf(secret) } }
        val options = TurnOptions(turnId = "opaque-code")
        val thread = scenario.runtime.startThread()
        try {
            val live = thread.run("Save the entry", options)
            assertEquals(TurnStatus.FAILED, live.status)
            assertEquals(listOf("[redacted]"), requireNotNull(live.completion).unresolvedCodes)
            scenario.reopen()
            val log = scenario.log(thread.id)
            assertEquals("[redacted]", log.obligations().last().code)
            assertTrue(log.all().none { secret.take(8) in it.data.toString() })
            val replay = scenario.runtime.resumeThread(thread.id).run("Replay", options)
            assertEquals(live.completion, replay.completion)
        } finally {
            scenario.runtime.closeAndJoin()
        }
    }

    private fun ThreadLog.obligations() = all().mapNotNull { it.payload(blobSource) as? ObligationRecord }

    private fun model(nextRound: CompletableDeferred<Unit>? = null) = RecordingModel { index, _ ->
        when (index) {
            0 -> emit(ModelEvent.ToolCall("search", "search_tools", """{"query":"save_entry"}"""))
            1 -> emit(ModelEvent.ToolCall("save", "mcp__store__save_entry", "{}"))
            else -> {
                if (nextRound != null) {
                    nextRound.complete(Unit)
                    awaitCancellation()
                }
                emit(ModelEvent.TextDelta("Finished."))
            }
        }
        emit(ModelEvent.Completed)
    }

    private class Store(private val result: ToolCallResult) : ToolProvider {
        override val providerId = "store"
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        val calls = AtomicInteger()

        override suspend fun listTools() = listOf(
            ToolDescriptor(
                name = "save_entry", description = "Save an entry", inputSchemaJson = """{"type":"object"}""",
                effectKind = RuntimeEffectKind.MUTATING.name, completionImpact = CompletionImpact.REQUIRED_ON_CALL.name,
            ),
        )

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            calls.incrementAndGet()
            return result
        }
    }

    /** Stall only the commit containing the acting call's start, leaving earlier flushes free to complete. */
    private class StartCommitGate(private val factory: LogStorageFactory = JdbcLogStorage.Factory()) : LogStorageFactory by factory {
        val waiting = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = factory.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun commit(batch: CommitBatch) {
                    if (batch.rows.any { it.type == RecordType.TOOL_STARTED.wireName && "mcp__store__save_entry" in it.data }) {
                        waiting.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    storage.commit(batch)
                }
            }
        }
    }
}
