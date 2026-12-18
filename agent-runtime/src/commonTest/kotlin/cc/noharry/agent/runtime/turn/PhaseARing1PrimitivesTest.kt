@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class PhaseARing1PrimitivesTest {
    @Test
    fun persistentChildSessionSupportsMultipleTurnsWithoutOneShotSettlement() = runTest {
        val store = MemorySessionStore()
        var turnNum = 0
        val runtime = DefaultAgentRuntime(
            store,
            RuntimeConfig(modelClient = simpleModel { listOf(ModelEvent.TextDelta("reply-${++turnNum}"), ModelEvent.Completed) }),
        )
        val parent = runtime.createSession(SessionOptions(sessionId = SessionId("root-p"), workspaceId = "ws-1"))
        val child = runtime.createChildSession(
            parent.id,
            label = "worker-a",
            options = SessionOptions(approvalPolicy = ApprovalPolicy.DENY_ALL, instructions = "Stay focused"),
        )
        assertTrue(child.id.value.startsWith("root-p:sub-1"))
        val listed = runtime.listSubagents(parent.id)
        assertEquals(1, listed.size)
        assertTrue(listed.single().persistent)
        assertFalse(listed.single().active)
        assertNull(runtime.awaitSubagent(parent.id, child.id))

        val r1 = child.startTurn(TurnInput.text("turn 1")).await()
        val r2 = child.startTurn(TurnInput.text("turn 2")).await()
        assertEquals(TurnStatus.COMPLETED, r1.status)
        assertEquals("reply-1", r1.finalResponse)
        assertEquals(TurnStatus.COMPLETED, r2.status)
        assertEquals("reply-2", r2.finalResponse)
        assertEquals(ApprovalPolicy.DENY_ALL, runtime.openSession(child.id).snapshot().summary.approvalPolicy)
        assertNull(runtime.awaitSubagent(parent.id, child.id))
        runtime.shutdown()
    }

    @Test
    fun newParentTurnDoesNotCancelOrSettleLiveRunningChild() = runTest {
        val store = MemorySessionStore()
        val oneShotStarted = CompletableDeferred<Unit>()
        val persistentStarted = CompletableDeferred<Unit>()
        val releaseChildren = CompletableDeferred<Unit>()
        val runtime = DefaultAgentRuntime(
            store,
            RuntimeConfig(
                modelClient = simpleModel { req ->
                    val user = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
                    when (user) {
                        "one-shot" -> { oneShotStarted.complete(Unit); releaseChildren.await(); listOf(ModelEvent.TextDelta("one-shot-ok"), ModelEvent.Completed) }
                        "persist-run" -> { persistentStarted.complete(Unit); releaseChildren.await(); listOf(ModelEvent.TextDelta("persist-ok"), ModelEvent.Completed) }
                        else -> listOf(ModelEvent.TextDelta("parent-ok"), ModelEvent.Completed)
                    }
                },
            ),
        )
        val parent = runtime.createSession(SessionOptions(sessionId = SessionId("parent-live")))
        val oneShot = runtime.spawnSubagent(parent.id, callId = "c1", prompt = "one-shot", label = "s1")
        val persistent = runtime.createChildSession(parent.id, label = "p1")
        val persistentHandle = persistent.startTurn(TurnInput.text("persist-run"))
        oneShotStarted.await()
        persistentStarted.await()

        val parentRes = parent.startTurn(TurnInput.text("new parent turn")).await()
        assertEquals(TurnStatus.COMPLETED, parentRes.status)
        assertTrue(runtime.subagents.isChildJobActive(oneShot.childSessionId))
        assertTrue(runtime.turnEngine.isSessionActive(persistent.id))
        assertFalse(runtime.subagents.isChildSettled(TreeId(parent.id.value), parent.id, oneShot.childSessionId))

        releaseChildren.complete(Unit)
        assertEquals("one-shot-ok", runtime.awaitSubagent(parent.id, oneShot.childSessionId)?.output)
        assertEquals("persist-ok", persistentHandle.await().finalResponse)
        runtime.shutdown()
    }

    @Test
    fun trustedStandaloneToolProposesCompletionAndStillRunsHooksAndSteers() = runTest {
        val store = MemorySessionStore()
        val parkTool = proposeToolProvider("park", "parked cleanly")
        var rounds = 0
        val runtime = DefaultAgentRuntime(
            store,
            RuntimeConfig(
                modelClient = simpleModel {
                    rounds++
                    if (rounds == 1) listOf(ModelEvent.ToolCall("tc-1", "park", "{}"), ModelEvent.Completed)
                    else listOf(ModelEvent.TextDelta("round-$rounds"), ModelEvent.Completed)
                },
                toolProviders = listOf(parkTool),
                defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
            ),
        )
        val session = runtime.createSession()
        val direct = session.startTurn(TurnInput.text("go")).await()
        assertEquals(TurnStatus.COMPLETED, direct.status)
        assertEquals("parked cleanly", direct.finalResponse)
        assertEquals(1, rounds)

        rounds = 0
        var challengedOnce = false
        val hook = CompletionHook {
            if (!challengedOnce) { challengedOnce = true; CompletionDecision.Challenge("verify", "run round 2") }
            else CompletionDecision.Allow
        }
        val challenged = session.startTurn(TurnInput.text("go2"), binding = TurnExecutionBinding(completionHookFactory = { listOf(hook) })).await()
        assertEquals(TurnStatus.COMPLETED, challenged.status)
        assertEquals("round-2", challenged.finalResponse)
        assertEquals(2, rounds)
        runtime.shutdown()
    }

    @Test
    fun pendingSteerOverridesStandaloneToolProposedCompletion() = runTest {
        val store = MemorySessionStore()
        val toolEntered = CompletableDeferred<Unit>()
        val allowToolReturn = CompletableDeferred<Unit>()
        var rounds = 0
        val slowPark = proposeToolProvider("park", "parked") { toolEntered.complete(Unit); allowToolReturn.await() }
        val runtime = DefaultAgentRuntime(
            store,
            RuntimeConfig(
                modelClient = simpleModel {
                    rounds++
                    if (rounds == 1) listOf(ModelEvent.ToolCall("tc-1", "park", "{}"), ModelEvent.Completed)
                    else listOf(ModelEvent.TextDelta("handled-steer"), ModelEvent.Completed)
                },
                toolProviders = listOf(slowPark),
                defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
                dispatcher = Dispatchers.Default,
            ),
        )
        val session = runtime.createSession()
        val handle = session.startTurn(TurnInput.text("start"))
        toolEntered.await()
        assertEquals(SteerResult.ACCEPTED, handle.steer(TurnInput.text("wait do more")))
        allowToolReturn.complete(Unit)
        val result = handle.await()
        assertEquals(TurnStatus.COMPLETED, result.status)
        assertEquals("handled-steer", result.finalResponse)
        assertEquals(2, rounds)
        runtime.shutdown()
    }

    @Test
    fun untrustedMcpAndMultiToolBatchIgnoreProposeTurnCompletion() = runTest {
        val store = MemorySessionStore()
        val parkTool = proposeToolProvider("park", "should-not-complete")
        var untrustedRounds = 0
        val runtime = DefaultAgentRuntime(
            store,
            RuntimeConfig(
                modelClient = simpleModel {
                    untrustedRounds++
                    if (untrustedRounds == 1) listOf(ModelEvent.ToolCall("u-1", "park", "{}"), ModelEvent.Completed)
                    else listOf(ModelEvent.TextDelta("after-untrusted"), ModelEvent.Completed)
                },
                defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
            ),
        )
        val session = runtime.createSession()
        val untrustedBinding = TurnExecutionBinding(
            toolProviders = listOf(parkTool),
            providerTrustLevels = mapOf(parkTool.providerId to ToolExecutionTrustLevel.UNTRUSTED_MCP),
        )
        val rUntrusted = session.startTurn(TurnInput.text("mcp"), binding = untrustedBinding).await()
        assertEquals("after-untrusted", rUntrusted.finalResponse)
        assertEquals(2, untrustedRounds)

        var batchRounds = 0
        val batchModel = simpleModel {
            batchRounds++
            if (batchRounds == 1) {
                listOf(ModelEvent.ToolCall("b-1", "park", "{}"), ModelEvent.ToolCall("b-2", "park", "{}"), ModelEvent.Completed)
            } else listOf(ModelEvent.TextDelta("after-batch"), ModelEvent.Completed)
        }
        val trustedBinding = TurnExecutionBinding(
            modelClient = batchModel,
            toolProviders = listOf(parkTool),
            providerTrustLevels = mapOf(parkTool.providerId to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY),
        )
        val rBatch = session.startTurn(TurnInput.text("batch"), binding = trustedBinding).await()
        assertEquals("after-batch", rBatch.finalResponse)
        assertEquals(2, batchRounds)
        runtime.shutdown()
    }

    @Test
    fun observeStreamReplaysAndPushesBoardEventsWithoutSessionCollision() = runTest {
        val store = MemorySessionStore()
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = simpleModel { listOf(ModelEvent.Completed) }))
        assertFailsWith<IllegalArgumentException> { runtime.createSession(SessionOptions(sessionId = SessionId("board"))) }
        assertFailsWith<IllegalArgumentException> { runtime.createSession(SessionOptions(alias = "board")) }

        val root = runtime.createSession(SessionOptions(sessionId = SessionId("s-board")))
        val treeId = TreeId(root.id.value)
        val boardStream = StreamId("board")
        assertIs<CommitResult.Committed>(
            runtime.contributeExtension(root.id, ExtensionContribution("op-1", "board", listOf(ExtensionEventRecord("board", "msg", """{"n":1}""")))),
        )
        val collected = CompletableDeferred<List<StoredEvent>>()
        val obsJob = launch { collected.complete(runtime.observeStream(treeId, boardStream, afterSeq = 0L).take(3).toList()) }
        val sessionEvents = mutableListOf<SessionEvent>()
        val sessJob = launch { root.events().collect { sessionEvents += it } }

        assertIs<CommitResult.Committed>(
            runtime.contributeExtension(root.id, ExtensionContribution("op-2", "board", listOf(ExtensionEventRecord("board", "msg", """{"n":2}""")))),
        )
        assertIs<CommitResult.Committed>(
            runtime.contributeExtension(root.id, ExtensionContribution("op-3", "board", listOf(ExtensionEventRecord("board", "msg", """{"n":3}""")))),
        )
        val observed = collected.await()
        assertEquals(listOf(1L, 2L, 3L), observed.map { it.seq })
        assertTrue(sessionEvents.none { it.sessionId.value == "board" })
        obsJob.cancel()
        sessJob.cancel()
        runtime.shutdown()
    }

    @Test
    fun subagentControlsSteerCloseListAndDepthGuardrails() = runTest {
        assertFailsWith<IllegalArgumentException> { RuntimeConfig(modelClient = simpleModel { emptyList() }, maxSubagentDepth = 3) }
        val store = MemorySessionStore()
        val childStarted = CompletableDeferred<Unit>()
        val releaseChild = CompletableDeferred<Unit>()
        val runtime = DefaultAgentRuntime(
            store,
            RuntimeConfig(
                modelClient = simpleModel { req ->
                    if (req.messages.none { it.content == "steer-msg" }) {
                        childStarted.complete(Unit); releaseChild.await()
                        listOf(ModelEvent.TextDelta("first-pass"), ModelEvent.Completed)
                    } else listOf(ModelEvent.TextDelta("steered-ok"), ModelEvent.Completed)
                },
                dispatcher = Dispatchers.Default,
            ),
        )
        val root = runtime.createSession(SessionOptions(sessionId = SessionId("r-ctrl")))
        val spawned = runtime.spawnSubagent(root.id, "c1", "work", label = "w1")
        childStarted.await()
        assertFailsWith<IllegalStateException> { runtime.spawnSubagent(spawned.childSessionId, "c2", "deep") }
        assertFailsWith<IllegalStateException> { runtime.createChildSession(spawned.childSessionId, "deep-p") }
        assertEquals(SteerResult.ACCEPTED, runtime.steerSubagent(root.id, spawned.childSessionId, "steer-msg"))
        assertEquals(SteerResult.NOT_RUNNING, runtime.steerSubagent(root.id, SessionId("unrelated"), "nope"))
        releaseChild.complete(Unit)
        assertEquals("steered-ok", runtime.awaitSubagent(root.id, spawned.childSessionId)?.output)

        val slowStarted = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val slow = runtime.spawnSubagent(
            root.id, "c3", "hang", label = "w2",
            binding = TurnExecutionBinding(modelClient = simpleModel { slowStarted.complete(Unit); never.await(); listOf(ModelEvent.Completed) }),
        )
        slowStarted.await()
        assertTrue(runtime.listSubagents(root.id).any { it.childSessionId == slow.childSessionId && it.active })
        assertTrue(runtime.closeSubagent(root.id, slow.childSessionId, "stopped"))
        assertEquals(TurnStatus.INTERRUPTED, runtime.awaitSubagent(root.id, slow.childSessionId)?.status)
        runtime.shutdown()
    }

    @Test
    fun parkedChildrenConsumeZeroSlotsAndDepthCapTwoAllowsGrandchildOnly() = runTest {
        val store = MemorySessionStore()
        val gates = List(6) { CompletableDeferred<Unit>() }
        val release = CompletableDeferred<Unit>()
        val runtime = DefaultAgentRuntime(
            store,
            RuntimeConfig(
                modelClient = simpleModel { req ->
                    val idx = req.messages.lastOrNull { it.role == "user" }?.content?.removePrefix("w-")?.toIntOrNull()
                    if (idx != null && idx in gates.indices) { gates[idx].complete(Unit); release.await() }
                    listOf(ModelEvent.TextDelta("done"), ModelEvent.Completed)
                },
                maxSubagentDepth = 2,
                maxConcurrentSubagents = 6,
                dispatcher = Dispatchers.Default,
            ),
        )
        val root = runtime.createSession(SessionOptions(sessionId = SessionId("r-cap")))
        val children = List(8) { i -> runtime.createChildSession(root.id, label = "p-$i") }
        val grand = runtime.createChildSession(children[0].id, label = "gc")
        assertFailsWith<IllegalStateException> { runtime.createChildSession(grand.id, label = "ggc") }

        val activeHandles = (0 until 6).map { i -> children[i].startTurn(TurnInput.text("w-$i")) }
        gates.forEach { it.await() }
        assertFailsWith<IllegalStateException> { children[6].startTurn(TurnInput.text("overflow")) }
        assertFailsWith<IllegalStateException> { runtime.spawnSubagent(root.id, "ov", "overflow") }

        release.complete(Unit)
        activeHandles.forEach { assertEquals(TurnStatus.COMPLETED, it.await().status) }
        assertEquals(TurnStatus.COMPLETED, children[6].startTurn(TurnInput.text("after-park")).await().status)
        runtime.shutdown()
    }

    private fun simpleModel(produce: suspend (ModelRequest) -> List<ModelEvent>): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(8)
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow { produce(request).forEach { emit(it) } }
    }

    private fun proposeToolProvider(
        name: String,
        completionText: String,
        onCall: (suspend () -> Unit)? = null,
    ): ToolProvider = object : ToolProvider {
        override val providerId: String = "trusted-ctl"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(8)
        override suspend fun listTools(): List<ToolDescriptor> =
            listOf(ToolDescriptor(name, "park", """{"type":"object","properties":{}}""", effectKind = "READ_ONLY"))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            onCall?.invoke()
            return ToolCallResult(true, """{"ok":true}""", proposeTurnCompletion = true, proposedCompletionText = completionText)
        }
    }
}
