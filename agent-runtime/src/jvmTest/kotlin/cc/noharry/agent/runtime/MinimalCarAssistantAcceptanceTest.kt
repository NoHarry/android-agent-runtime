@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.RespondResult
import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.SessionStatus
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.runtime.session.SessionEventCodec
import cc.noharry.agent.runtime.session.SessionProjector
import cc.noharry.agent.runtime.session.TreeCommitRequest
import cc.noharry.agent.runtime.session.KernelEvent
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decisive Minimal Car Assistant Acceptance Test (`docs/design/kernel-v2.md` §4):
 * proves Ring-1 runs durable multi-turn voice/device sessions with ZERO MCP, VFS, Coding,
 * Board, or Memory dependencies identically on both [MemorySessionStore] and real disk [FlogSessionStore].
 */
class MinimalCarAssistantAcceptanceTest {
    @Test
    fun carAssistantEndToEndOnMemorySessionStore() = runBlocking {
        val store = MemorySessionStore()
        runCarScenario(storeFactory = { store }, reopenStore = { store }, closeFirstStore = false)
    }

    @Test
    fun carAssistantEndToEndOnRealDiskFlogSessionStore() = runBlocking {
        val dir = Files.createTempDirectory("v2-car-flog-").toFile()
        try {
            runCarScenario(
                storeFactory = { FlogSessionStore(dir.absolutePath) },
                reopenStore = { FlogSessionStore(dir.absolutePath) },
                closeFirstStore = true,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun runCarScenario(
        storeFactory: () -> SessionStore,
        reopenStore: () -> SessionStore,
        closeFirstStore: Boolean,
    ) {
        val carTools = CarDeviceToolProvider()
        val firstStore = storeFactory()
        val model = CarScriptedModel()
        val runtime = DefaultAgentRuntime(
            firstStore,
            RuntimeConfig(
                modelClient = model,
                toolProviders = listOf(carTools),
                systemInstructions = "You are an in-cabin car assistant.",
                defaultApprovalPolicy = ApprovalPolicy.ASK,
                dispatcher = Dispatchers.Default,
            ),
        )
        val sessionId = SessionId("car-trip-1")
        val session = runtime.createSession(SessionOptions(sessionId = sessionId, title = "Morning Commute"))
        assertEquals(1, runtime.listSessions().items.size)

        runApprovalAndStreamingTurn(runtime, session, model, carTools)
        runSteerAndInterruptTurns(session, model)

        simulateCutActingTool(runtime, sessionId, "c-nav")
        runtime.shutdown()
        if (closeFirstStore) firstStore.close()

        runCrashRecoveryAfterReopen(reopenStore(), sessionId, carTools)
    }

    private suspend fun runApprovalAndStreamingTurn(
        runtime: DefaultAgentRuntime,
        session: AgentSession,
        model: CarScriptedModel,
        carTools: CarDeviceToolProvider,
    ) = coroutineScope {
        model.enqueue(listOf(ModelEvent.TextDelta("Checking cabin... "), ModelEvent.ToolCall("c-temp", "get_cabin_temp", "{}"), ModelEvent.Completed))
        model.enqueue(listOf(ModelEvent.ToolCall("c-ac", "set_ac_temp", """{"celsius":21}"""), ModelEvent.Completed))
        model.enqueue(listOf(ModelEvent.TextDelta("Cabin AC set to 21C (auth Bearer sk-car-secret-123456789)."), ModelEvent.UsageDelta(120, 35), ModelEvent.Completed))

        val handle1 = session.startTurn(TurnInput.text("Cool the cabin to 21C"))
        assertTrue(handle1.events.take(1).toList().single() is TurnEvent.TurnStarted)

        val approved = CompletableDeferred<RespondResult>()
        val collected = mutableListOf<TurnEvent>()
        val obs = launch {
            handle1.events.collect { ev ->
                collected += ev
                if (ev is TurnEvent.ItemStarted && ev.item is SessionItem.Approval) {
                    val approval = ev.item as SessionItem.Approval
                    assertEquals("set_ac_temp", approval.tool)
                    approved.complete(approval.approve(SessionApprovalScope.ONCE))
                }
            }
        }
        val res1 = handle1.await()
        obs.join()
        assertEquals(RespondResult.ACCEPTED, approved.await())
        assertEquals(TurnStatus.COMPLETED, res1.status)
        assertEquals(21, carTools.acTemp)
        assertFalse("secret must be redacted from host view", res1.finalResponse.contains("sk-car-secret-123456789"))
        assertTrue(collected.first() is TurnEvent.TurnStarted)
        assertTrue(collected.last() is TurnEvent.TurnCompleted)
        assertEquals(0, runtime.coordinator.activeTreeCount())
    }

    private suspend fun runSteerAndInterruptTurns(
        session: AgentSession,
        model: CarScriptedModel,
    ) = coroutineScope {
        val steerGate = CompletableDeferred<Unit>()
        model.enqueueSuspended {
            emit(ModelEvent.TextDelta("Planning route..."))
            steerGate.await()
            emit(ModelEvent.Completed)
        }
        model.enqueue(listOf(ModelEvent.TextDelta("Avoiding highway tolls."), ModelEvent.Completed))
        val handle2 = session.startTurn(TurnInput.text("Navigate home"))
        assertEquals(SteerResult.ACCEPTED, handle2.steer(TurnInput.text("Avoid tolls")))
        steerGate.complete(Unit)
        val res2 = handle2.await()
        assertEquals(TurnStatus.COMPLETED, res2.status)
        assertEquals("Avoiding highway tolls.", res2.finalResponse)

        val interruptStarted = CompletableDeferred<Unit>()
        model.enqueueSuspended {
            emit(ModelEvent.TextDelta("Partial interrupted output"))
            interruptStarted.complete(Unit)
            awaitCancellation()
        }
        val handle3 = session.startTurn(TurnInput.text("Read news"))
        val events3 = mutableListOf<TurnEvent>()
        val obs3 = launch { handle3.events.collect { events3 += it } }
        interruptStarted.await()
        handle3.interrupt()
        val res3 = handle3.await()
        obs3.join()
        assertEquals(TurnStatus.INTERRUPTED, res3.status)
        assertTrue(events3.any { it is TurnEvent.OutputInvalidated })
    }

    private suspend fun runCrashRecoveryAfterReopen(
        reopenedStore: SessionStore,
        sessionId: SessionId,
        carTools: CarDeviceToolProvider,
    ) {
        val model2 = CarScriptedModel()
        model2.enqueue(listOf(ModelEvent.ToolCall("c-nav", "navigate", """{"dest":"Home"}"""), ModelEvent.Completed))
        model2.enqueue(listOf(ModelEvent.TextDelta("Navigation started to Home."), ModelEvent.Completed))
        val reopenedRuntime = DefaultAgentRuntime(
            reopenedStore,
            RuntimeConfig(modelClient = model2, toolProviders = listOf(carTools), defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL),
        )
        val reopenedSession = reopenedRuntime.openSession(sessionId)
        val res4 = reopenedSession.startTurn(TurnInput.text("Retry navigation home"), TurnOptions(turnId = "t-after-crash")).await()
        assertEquals(TurnStatus.COMPLETED, res4.status)
        assertEquals("Home", carTools.lastDestination)
        val snap = reopenedSession.snapshot()
        assertEquals(SessionStatus.IDLE, snap.summary.status)
        assertTrue(snap.pendingRequests.isEmpty())
        val history = reopenedRuntime.directory.project(sessionId).modelHistory
        assertTrue(history.any { it.role == "tool" && it.toolCallId == "c-nav" && it.content == SessionProjector.TOOL_OUTCOME_UNKNOWN })
        assertTrue(history.any { it.role == "tool" && it.toolCallId == "c-nav" && it.content.contains("Home") })
        assertEquals(0, reopenedRuntime.coordinator.activeTreeCount())
        reopenedRuntime.shutdown()
        reopenedStore.close()
    }

    private suspend fun simulateCutActingTool(runtime: DefaultAgentRuntime, sessionId: SessionId, callId: String) {
        val treeId = TreeId(sessionId.value)
        val stream = StreamId.forSession(sessionId)
        val cutTurn = TurnId("t-sigkill")
        runtime.coordinator.withTree(treeId) { pin ->
            val events = listOf(
                SessionEventCodec.encode(stream, KernelEvent.TurnStarted(cutTurn, "sp-kill", "Go home"), cutTurn, "sp-kill", 100L, runtime.redactor),
                SessionEventCodec.encode(stream, KernelEvent.ToolStarted(cutTurn, callId, "navigate", ToolSource.BACKEND, "car", """{"dest":"Home"}""", acting = true), cutTurn, "sp-kill", 101L, runtime.redactor),
            )
            runtime.coordinator.commit(treeId, TreeCommitRequest(OperationId("sim-sigkill"), durability = DurabilityMode.BARRIER_SYNC, events = events, epoch = pin.epoch))
        }
    }

    private class CarDeviceToolProvider : ToolProvider {
        override val providerId = "car"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        var acTemp: Int = 24
        var lastDestination: String? = null

        override suspend fun listTools(): List<ToolDescriptor> = listOf(
            ToolDescriptor("get_cabin_temp", "Read cabin temp", """{"type":"object"}""", effectKind = RuntimeEffectKind.READ_ONLY.name),
            ToolDescriptor("set_ac_temp", "Set AC temp", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
            ToolDescriptor("navigate", "Start navigation", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
        )

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult = when (toolName) {
            "get_cabin_temp" -> ToolCallResult(true, """{"celsius":$acTemp}""")
            "set_ac_temp" -> {
                acTemp = Regex("""(\d+)""").find(argumentsJson)?.groupValues?.get(1)?.toInt() ?: acTemp
                ToolCallResult(true, """{"ok":true,"celsius":$acTemp}""")
            }
            "navigate" -> {
                lastDestination = Regex(""""dest"\s*:\s*"([^"]+)"""").find(argumentsJson)?.groupValues?.get(1)
                ToolCallResult(true, """{"ok":true,"dest":"$lastDestination"}""")
            }
            else -> ToolCallResult(false, """{"ok":false}""")
        }
    }

    private class CarScriptedModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        private val queue = ArrayDeque<suspend kotlinx.coroutines.flow.FlowCollector<ModelEvent>.() -> Unit>()

        fun enqueue(events: List<ModelEvent>) {
            queue.addLast { events.forEach { emit(it) } }
        }

        fun enqueueSuspended(block: suspend kotlinx.coroutines.flow.FlowCollector<ModelEvent>.() -> Unit) {
            queue.addLast(block)
        }

        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            val next = queue.removeFirstOrNull() ?: { emit(ModelEvent.TextDelta("done")); emit(ModelEvent.Completed) }
            return flow { next() }
        }
    }
}
