@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.HookChainPort
import cc.noharry.agent.kernel.core.loop.NativeToolLoop
import cc.noharry.agent.kernel.core.loop.PreToolUseOutcome
import cc.noharry.agent.kernel.core.loop.cancelledRunNotice
import cc.noharry.agent.kernel.core.loop.withheldFinishDeliveredNotice
import cc.noharry.agent.kernel.core.loop.failedRunNotice
import cc.noharry.agent.kernel.core.tools.TOOL_CALL_CANCELLED_CODE
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.runtime.LoopLimits
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.qualifiedMcpTool
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.ToolUseResult
import cc.noharry.agent.spi.mcp.McpClientProvider
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.spi.reliability.RuntimeResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The behaviour changes of `docs/design/log-as-source-detail.md` section 9 that the loop makes, each in the stores the loop
 * still reads and in the thread's log alike, so the next turn's request shows them and rebuilds byte-equal from the log
 * (2.3: "A round taken", "Runs 0.5 never recorded", "Settled calls").
 */
class RunHistoryEndsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @Test
    fun theCallsARoundRanBeforeTheBudgetStoppedItAreShownBeforeTheFailureNotice() = runBlocking {
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"cabin window seat"}"""), ModelEvent.Completed)
                1 -> emitAll(
                    call("c1", request.tool("open_window")), call("c2", request.tool("set_seat")), call("c3", request.tool("open_window")),
                    ModelEvent.Completed,
                )
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(Backend(listOf(WINDOW, SEAT))).limits(LoopLimits(maxToolCallsPerTurn = 3)) }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.FAILED, thread.run("open and set").status)
        thread.run("what happened?")
        val next = model.sent.last().messages
        assertEquals(listOf("c1", "c1", "c2", "c2"), next.mapNotNull { it.toolCallId }.filter { it.startsWith("c") })
        assertTrue(next.indexOfLast { it.toolCallId == "c2" } < next.indexOfFirst { it.content.startsWith(NOTICE) })
        scenario.check(thread.id)
    }

    @Test
    fun theCallsARoundRanBeforeAnUnresolvedObligationFailedItAreShown() = runBlocking {
        val failing = """{"ok":false,"code":"WRITE_FAILED"}"""
        val backend = Backend(listOf(REMEMBER), results = mutableListOf(failing, failing))
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"remember fact"}"""), ModelEvent.Completed)
                1 -> emitAll(call("t1", request.tool("remember_fact"), """{"value":"home"}"""), ModelEvent.Completed)
                2 -> emitAll(finish("Remembered."), ModelEvent.Completed)
                3 -> emitAll(call("t2", request.tool("remember_fact"), """{"value":"home"}"""), finish("Remembered now."), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(backend) }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.FAILED, thread.run("remember home").status)
        thread.run("did it work?")
        val next = model.sent.last().messages
        assertTrue(next.any { it.role == "tool" && it.toolCallId == "t2" && it.content.contains("WRITE_FAILED") })
        assertTrue(next.last { it.role == "user" && it.content.startsWith(NOTICE) }.content.contains("REQUIRED_ACTION_UNRESOLVED"))
        scenario.check(thread.id)
    }

    @Test
    fun aRunTheBudgetStopsBeforeARoundIsShownWithAFailureNotice() = runBlocking {
        val model = RecordingModel { index, _ ->
            when (index) {
                0, 1 -> emitAll(ModelEvent.ToolCall("s$index", "search_tools", """{"query":"window $index"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { limits(LoopLimits(maxModelRounds = 2)) }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.FAILED, thread.run("look twice").status)
        thread.run("and?")
        val next = model.sent.last().messages
        // 0.5 never recorded such a run: its next request did not show it.
        assertEquals("look twice", next.first().content)
        assertTrue(next.any { it.toolCallId == "s1" && it.role == "tool" })
        assertTrue(next.any { it.role == "user" && it.content.startsWith(NOTICE) && it.content.contains("ended without an answer") })
        scenario.check(thread.id)
    }

    @Test
    fun aRunThatFallsBackToItsWithheldFinishIsShownWithTheInputAfterIt() = runBlocking {
        val atFinish = CompletableDeferred<Unit>()
        val steered = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> {
                    atFinish.complete(Unit)
                    steered.await()
                    emitAll(finish("Opened."), ModelEvent.Completed)
                }
                // The continuation that reads the input cannot run: the run falls back to the finish it withheld.
                1 -> throw ModelClientException(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, recoverable = false, message = "Down.")
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model)
        val thread = scenario.runtime.startThread()
        val turn = async { thread.run("open the window") }
        atFinish.await()
        thread.steer("and the sunroof")
        steered.complete(Unit)
        assertEquals("Opened.", turn.await().finalResponse)
        thread.run("is it open?")
        val next = model.sent.last().messages
        assertTrue(next.any { it.role == "assistant" && it.content == "Opened." })
        val steering = next.indexOfFirst { it.role == "user" && it.content.contains("and the sunroof") }
        assertTrue(steering >= 0)
        // The note before the input said the answer was not delivered; the run's end says it was, and the input was not handled.
        val notice = withheldFinishDeliveredNotice(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED.wireCode).content
        assertEquals(notice, next.drop(steering + 1).single { it.role == "user" && it.content != "is it open?" }.content)
        scenario.check(thread.id)
    }

    @Test
    fun aRunCutBeforeItsFirstRoundIsShownWithACancelNotice() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ -> emitAll(finish("Done $index."), ModelEvent.Completed) }
        val scenario = RebuildScenario(model) { hook(HangsOnce(started)) }
        val thread = scenario.runtime.startThread()
        val cut = async { thread.runStreamed("open the window").toList() }
        started.await()
        thread.interrupt()
        cut.await()
        thread.run("and?")
        val next = model.sent.single().messages
        assertEquals("open the window", next.first().content)
        assertTrue(next.any { it.role == "user" && it.content == cancelledRunNotice().content })
        scenario.check(thread.id)
    }

    @Test
    fun aRunThatFailsOutsideItsRoundsIsShownWithAFailureNotice() = runBlocking {
        val model = object : RecordingModel({ index, _ -> emitAll(finish("Done $index."), ModelEvent.Completed) }) {
            private var prepared = 0

            override fun prepare(request: ModelRequest): ModelRequest {
                if (prepared++ == 0) throw IllegalArgumentException("The client could not prepare the request.")
                return request
            }
        }
        val scenario = RebuildScenario(model)
        val thread = scenario.runtime.startThread()
        val failed = thread.run("open the window")
        assertEquals(RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode, failed.error?.code)
        thread.run("and?")
        val next = model.sent.single().messages
        assertEquals("open the window", next.first().content)
        assertTrue(next.any { it.content == failedRunNotice(RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode).content })
        scenario.check(thread.id)
    }

    @Test
    fun aRoundWhoseStreamEndsOnACallWithoutCompletedIsClosedWhenCutWhileTheCallRuns() = runBlocking {
        val backend = Backend(listOf(WINDOW), hang = setOf("open_window"))
        val model = RecordingModel { index, request ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("s1", "search_tools", """{"query":"cabin window"}"""), ModelEvent.Completed)
                1 -> emitAll(ModelEvent.TextDelta("Opening."), call("c1", request.tool("open_window"))) // No Completed.
                else -> emitAll(finish("Done $index."), ModelEvent.Completed)
            }
        }
        val scenario = RebuildScenario(model) { tools(backend) }
        val thread = scenario.runtime.startThread()
        val cut = async { thread.runStreamed("open the window").toList() }
        backend.hanging.await()
        thread.interrupt()
        cut.await()
        thread.run("did it open?")
        val next = model.sent.last().messages
        assertTrue(next.any { it.role == "tool" && it.toolCallId == "c1" && it.content.contains(TOOL_CALL_CANCELLED_CODE) })
        val origins = scenario.log(thread.id).all().mapNotNull { (it.payload() as? MessageRecord)?.origin }
        assertEquals(2, origins.count { it == MessageOrigin.CLOSER })
        scenario.check(thread.id)
    }

    /**
     * A tool that returned before the cut, its result not yet taken by the loop (here the `ask` call, cut while a hook
     * hears its result), keeps that result in the history instead of `TOOL_CALL_CANCELLED`: the old stores and the log
     * agree on it.
     */
    @Test
    fun aCallWhoseToolReturnedBeforeTheCutKeepsItsResult() = runBlocking {
        val fixture = historyFixture()
        try {
            val log = fixture.historyLog().log
            val span = SpanRef("run-1", "turn-1")
            log.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK), span)
            val heard = CompletableDeferred<Unit>()
            val hooks = object : HookChainPort {
                override suspend fun preToolUseOutcome(call: ToolUse, context: HookContext) = PreToolUseOutcome.Allowed(call)
                override suspend fun postToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                    heard.complete(Unit)
                    awaitCancellation()
                }
                override suspend fun onRunStarted(context: HookContext) = Unit
                override suspend fun onRunFinished(result: RuntimeResult, context: HookContext) = Unit
            }
            val model = RecordingModel { _, _ -> emitAll(ModelEvent.ToolCall("q1", "ask", """{"question":"Which door?"}"""), ModelEvent.Completed) }
            val turnLog = TurnLog(log, span)
            val loop = NativeToolLoop(
                model, ToolProviderRegistry(), null, hookChain = hooks,
                sessionRecorder = LoggingSessionRecorder(LoopSessionRecorder.noop(), turnLog), turnLog = turnLog,
            )
            val run = launch { loop.run(AgentRequest("turn-1", SESSION, "open a door"), "run-1") }
            heard.await()
            run.cancel()
            run.join()
            val asked = """{"ok":true,"waitingForUser":true}"""
            val kept = log.read(HistoryProjection) { it.messages(log.blobSource) }
            assertEquals(listOf("user", "assistant", "tool", "user"), kept.map { it.role })
            assertEquals(asked, kept[2].content)
            assertEquals(cancelledRunNotice().content, kept[3].content)
        } finally {
            fixture.close()
        }
    }

    /** Hangs the first turn as it starts, until the turn is cut. */
    private class HangsOnce(private val started: CompletableDeferred<Unit>) : RuntimeHook {
        override suspend fun onTurnStarted(context: HookContext) {
            if (started.complete(Unit)) awaitCancellation()
        }
    }

    /** Backend tools: their calls answer with [results] in turn (`{"ok":true}` after); [hang] never answer. */
    private class Backend(
        private val tools: List<ToolDescriptor>,
        private val results: MutableList<String> = mutableListOf(),
        private val hang: Set<String> = emptySet(),
    ) : McpClientProvider {
        override val serverId: String = "default"
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()
        val hanging = CompletableDeferred<Unit>()

        override suspend fun listTools(): List<ToolDescriptor> = tools

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            if (toolName in hang) {
                hanging.complete(Unit)
                awaitCancellation()
            }
            val result = synchronized(results) { results.removeFirstOrNull() } ?: """{"ok":true}"""
            return ToolCallResult(success = !result.contains("\"ok\":false"), resultJson = result)
        }
    }

    private companion object {
        const val SESSION = "session-1"
        const val NOTICE = "From the app, not typed by the user:"
        const val OBJECT = """{"type":"object","properties":{"value":{"type":"string"}}}"""
        val WINDOW = ToolDescriptor("open_window", "cabin window", OBJECT, effectKind = RuntimeEffectKind.MUTATING.name)
        val SEAT = ToolDescriptor("set_seat", "cabin seat", OBJECT, effectKind = RuntimeEffectKind.MUTATING.name)
        val REMEMBER = ToolDescriptor(
            name = "remember_fact", description = "remember a fact",
            inputSchemaJson = """{"type":"object","required":["value"],"properties":{"value":{"type":"string"}}}""",
            effectKind = RuntimeEffectKind.MUTATING.name, completionImpact = CompletionImpact.REQUIRED_ON_CALL.name,
        )

        fun ModelRequest.tool(name: String): String = tools.firstOrNull { it.name.endsWith("__$name") }?.name ?: qualifiedMcpTool(name)

        fun call(id: String, name: String, arguments: String = """{"value":"1"}""") = ModelEvent.ToolCall(id, name, arguments)
    }
}
