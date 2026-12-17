@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.SessionStatus
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.runtime.session.EventTypes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Focused regression tests for all 5 P1 invariants from audit #37 (F3, F6, F10, balanced pairs, approval closure). */
class TurnEngineBarriersTest {
    @Test
    fun startCommitFailureNeverEmitsTurnStarted() = runTest {
        val backing = MemorySessionStore()
        val failing = object : SessionStore by backing {
            override suspend fun commit(treeId: TreeId, change: SessionChange): CommitResult =
                if (change.events.any { it.type == EventTypes.TURN_STARTED }) CommitResult.StoreBusy
                else backing.commit(treeId, change)
        }
        val runtime = DefaultAgentRuntime(failing, RuntimeConfig(modelClient = scriptedModel(listOf(listOf(ModelEvent.Completed)))))
        val session = runtime.createSession()
        val handle = session.startTurn(TurnInput.text("hi"))
        val events = mutableListOf<TurnEvent>()
        val obs = launch { handle.events.collect { events += it } }
        val result = handle.await()
        obs.join()
        assertEquals(TurnStatus.FAILED, result.status)
        assertFalse(events.any { it is TurnEvent.TurnStarted })
        assertTrue(events.any { it is TurnEvent.TurnFailed })
        runtime.shutdown()
    }

    @Test
    fun expiredDeadlineBeforeToolDispatchCommitsZeroToolStartedAndItemCompletedFollowsCommit() = runTest {
        val store = MemorySessionStore()
        var now = 1_000L
        var toolCalls = 0
        val provider = carProvider { toolCalls++; ToolCallResult(true, """{"ok":true}""") }
        val model = scriptedModel(
            listOf(
                listOf(ModelEvent.ToolCall("c-exp", "set_ac", "{}"), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("c-ok", "set_ac", "{}"), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("Done"), ModelEvent.Completed),
            ),
            onCall = { idx -> if (idx == 0) now = 2_000L },
        )
        val runtime = DefaultAgentRuntime(
            store,
            RuntimeConfig(
                modelClient = model, toolProviders = listOf(provider),
                defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
                wallClockTimeoutMillis = 500L, nowMillis = { now },
            ),
        )
        val s1 = runtime.createSession()
        val expired = s1.startTurn(TurnInput.text("expire")).await()
        assertEquals(TurnStatus.FAILED, expired.status)
        assertEquals(0, toolCalls)
        val s1Events = store.loadEvents(TreeId(s1.id.value), StreamId.forSession(s1.id))
        assertFalse(s1Events.any { it.type == EventTypes.TOOL_STARTED })

        // Verify ItemCompleted is emitted strictly AFTER EventTypes.TOOL_RESULT is durably committed.
        now = 10_000L
        val s2 = runtime.createSession()
        val handle = s2.startTurn(TurnInput.text("run ok"))
        var toolResultCommittedBeforeItemCompleted = false
        val obs = launch {
            handle.events.collect { ev ->
                if (ev is TurnEvent.ItemCompleted && ev.item is SessionItem.ToolCall) {
                    val stored = store.loadEvents(TreeId(s2.id.value), StreamId.forSession(s2.id))
                    toolResultCommittedBeforeItemCompleted = stored.any { it.type == EventTypes.TOOL_RESULT }
                }
            }
        }
        val okRes = handle.await()
        obs.join()
        assertEquals(TurnStatus.COMPLETED, okRes.status)
        assertTrue(toolResultCommittedBeforeItemCompleted)
        runtime.shutdown()
    }

    @Test
    fun steerAckReturnsOnlyAfterDurableCommitAndRejectsFinishedTurn() = runTest {
        val store = MemorySessionStore()
        val gate = CompletableDeferred<Unit>()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            private var round = 0
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                if (round++ == 0) { emit(ModelEvent.TextDelta("first")); gate.await(); emit(ModelEvent.Completed) }
                else { emit(ModelEvent.TextDelta("steered")); emit(ModelEvent.Completed) }
            }
        }
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model))
        val session = runtime.createSession()
        val handle = session.startTurn(TurnInput.text("go"))
        val steerRes = handle.steer(TurnInput.text("change course"))
        assertEquals(SteerResult.ACCEPTED, steerRes)
        val storedAtAck = store.loadEvents(TreeId(session.id.value), StreamId.forSession(session.id))
        assertTrue(storedAtAck.any { it.type == EventTypes.STEER_RECEIVED })
        gate.complete(Unit)
        assertEquals(TurnStatus.COMPLETED, handle.await().status)
        assertEquals(SteerResult.NOT_RUNNING, handle.steer(TurnInput.text("too late")))
        runtime.shutdown()
    }

    @Test
    fun deniedAndRejectedToolsKeepBalancedToolPairsAndInterruptClosesApproval() = runTest {
        val store = MemorySessionStore()
        val provider = carProvider { ToolCallResult(true, """{"ok":true}""") }
        val model = scriptedModel(
            listOf(
                listOf(ModelEvent.ToolCall("c-unknown", "missing_tool", "{}"), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("c-deny", "set_ac", """{"temp":20}"""), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("Understood."), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("c-int", "set_ac", """{"temp":18}"""), ModelEvent.Completed),
            ),
        )
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model, toolProviders = listOf(provider), defaultApprovalPolicy = ApprovalPolicy.ASK))
        val session = runtime.createSession()
        val h1 = session.startTurn(TurnInput.text("try tools"))
        val obs1 = launch {
            h1.events.collect { ev ->
                if (ev is TurnEvent.ItemStarted && ev.item is SessionItem.Approval) {
                    (ev.item as SessionItem.Approval).deny("Not allowed")
                }
            }
        }
        val r1 = h1.await()
        obs1.join()
        assertEquals(TurnStatus.COMPLETED, r1.status)
        val proj1 = runtime.directory.project(session.id)
        assertTrue(PromptAssembler.hasBalancedToolPairs(proj1.modelHistory))
        assertEquals(2, proj1.items.filterIsInstance<SessionItem.ToolCall>().count { it.status == ItemStatus.FAILED })

        // Interrupt while awaiting approval must emit ApprovalDecided(SYSTEM) and leave session IDLE.
        val approvalSeen = CompletableDeferred<Unit>()
        val h2 = session.startTurn(TurnInput.text("interrupt approval"))
        val obs2 = launch {
            h2.events.collect { ev ->
                if (ev is TurnEvent.ItemStarted && ev.item is SessionItem.Approval) approvalSeen.complete(Unit)
            }
        }
        approvalSeen.await()
        h2.interrupt()
        assertEquals(TurnStatus.INTERRUPTED, h2.await().status)
        obs2.join()
        val snap2 = session.snapshot()
        assertEquals(SessionStatus.IDLE, snap2.summary.status)
        assertTrue(snap2.pendingRequests.isEmpty())
        runtime.shutdown()
    }

    private fun carProvider(onCall: suspend () -> ToolCallResult): ToolProvider = object : ToolProvider {
        override val providerId = "car"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(
            ToolDescriptor("set_ac", "Set AC", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = onCall()
    }

    private fun scriptedModel(rounds: List<List<ModelEvent>>, onCall: (Int) -> Unit = {}): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        private var idx = 0
        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            val cur = idx++
            onCall(cur)
            val events = rounds.getOrElse(cur) { listOf(ModelEvent.TextDelta("done"), ModelEvent.Completed) }
            return flow { events.forEach { emit(it) } }
        }
    }
}
