@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kit.swarm

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kit.board.BoardService
import cc.noharry.agent.kit.subagent.AgentPreset
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking

class SwarmCoordinatorFlogAcceptanceTest {
    private data class DiskSwarmEnv(
        val store: FlogSessionStore, val runtime: DefaultAgentRuntime, val root: AgentSession,
        val treeId: TreeId, val board: BoardService, val coordinator: SwarmCoordinator, val tools: SwarmToolProvider,
    )

    @Test
    fun sixConcurrentWorkersEnforceCapParkZeroSlotsAndHoldZeroOsLocks() = runBlocking {
        val dir = Files.createTempDirectory("swarm-6w-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val runningCount = AtomicInteger(0); val release = CompletableDeferred<Unit>()
            val env = openDiskSwarm(dir, scope, AtomicLong(1_000L)) { req ->
                when (toolsInCurrentTurn(req)) {
                    0 -> { runningCount.incrementAndGet(); release.await(); listOf(ModelEvent.ToolCall("p1", "post_message", """{"text":"ready"}"""), ModelEvent.Completed) }
                    1 -> listOf(ModelEvent.ToolCall("w1", "swarm_wait", """{"mentions_only":true}"""), ModelEvent.Completed)
                    else -> listOf(ModelEvent.TextDelta("done"), ModelEvent.Completed)
                }
            }
            for (i in 1..6) env.coordinator.addMember(env.treeId, env.root.id, SwarmMemberSpec("w-$i", AgentPreset.WORKER, "task-$i"))
            awaitCondition(5_000L) { runningCount.get() == 6 }
            assertFailsWith<IllegalArgumentException> { env.coordinator.addMember(env.treeId, env.root.id, SwarmMemberSpec("w-7", AgentPreset.WORKER, "overflow")) }
            release.complete(Unit)
            awaitCondition(6_000L) { env.coordinator.status(env.treeId).let { it.parkedCount == 6 && it.activeRunningCount == 0 } }
            // Zero held OS locks WHILE all 6 are parked (before shutdown!).
            val probe = FlogSessionStore(dir.absolutePath)
            val probeLease = probe.acquire(env.treeId)
            assertTrue(probeLease is AcquireResult.Acquired, "Expected 0 held OS locks while all members parked, got $probeLease")
            probeLease.lease.release(); probe.close()
            // Parked members consume 0 slots -> 7th member now succeeds.
            env.coordinator.addMember(env.treeId, env.root.id, SwarmMemberSpec("w-7", AgentPreset.WORKER, "after-park"))
            awaitCondition(5_000L) { env.coordinator.status(env.treeId).parkedCount == 7 }
            val w1Session = env.board.snapshot(env.treeId).memberByName("w-1")!!.sessionId
            env.tools.callTool("post_message", """{"from":"coordinator","text":"no spoof"}""", ToolCallContext(w1Session, "r1", "t1"))
            assertEquals("w-1", env.board.snapshot(env.treeId).messages.last().fromName)
            env.coordinator.shutdown(); env.runtime.shutdown(); env.store.close()
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test
    fun parentNewTurnDoesNotCancelActivelyRunningWorker() = runBlocking {
        val dir = Files.createTempDirectory("swarm-liveparent-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val workerStarted = CompletableDeferred<Unit>(); val releaseWorker = CompletableDeferred<Unit>()
            val workerFinished = AtomicBoolean(false)
            val env = openDiskSwarm(dir, scope, AtomicLong(3_000L)) { req ->
                val user = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
                if (user == "parent-new-turn") return@openDiskSwarm listOf(ModelEvent.TextDelta("parent-ok"), ModelEvent.Completed)
                if (toolsInCurrentTurn(req) == 0) {
                    workerStarted.complete(Unit); releaseWorker.await()
                    workerFinished.set(true)
                    listOf(ModelEvent.ToolCall("w1", "swarm_wait", """{"mentions_only":true}"""), ModelEvent.Completed)
                } else listOf(ModelEvent.TextDelta("done"), ModelEvent.Completed)
            }
            env.coordinator.addMember(env.treeId, env.root.id, SwarmMemberSpec("w-live", AgentPreset.WORKER, "stay alive"))
            workerStarted.await()
            assertEquals(TurnStatus.COMPLETED, env.root.startTurn(TurnInput.text("parent-new-turn")).await().status)
            releaseWorker.complete(Unit)
            awaitCondition(4_000L) { workerFinished.get() && env.coordinator.status(env.treeId).parkedCount == 1 }
            assertTrue(workerFinished.get())
            env.coordinator.shutdown(); env.runtime.shutdown(); env.store.close()
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test
    fun repeatedWakeCyclesAndPureStatusVsStallDetectorWorkOnDiskFlog() = runBlocking {
        val dir = Files.createTempDirectory("swarm-cycles-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val now = AtomicLong(10_000L); val wakeTurns = AtomicInteger(0); val stallEvents = AtomicInteger(0)
            val listener = object : SwarmEventListener { override suspend fun onStallDetected(report: SwarmStallReport) { stallEvents.incrementAndGet() } }
            val env = openDiskSwarm(dir, scope, now, listener = listener) { req ->
                val user = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
                val toolsRan = toolsInCurrentTurn(req)
                if ("Swarm wakeup" in user && toolsRan == 0) wakeTurns.incrementAndGet()
                if (toolsRan == 0) listOf(ModelEvent.ToolCall("w-${wakeTurns.get()}", "swarm_wait", """{"mentions_only":true}"""), ModelEvent.Completed)
                else listOf(ModelEvent.TextDelta("parked"), ModelEvent.Completed)
            }
            env.coordinator.addMember(env.treeId, env.root.id, SwarmMemberSpec("verifier", AgentPreset.VERIFIER, "verify"))
            awaitCondition(4_000L) { env.coordinator.status(env.treeId).parkedCount == 1 }
            env.coordinator.postMessage(env.treeId, env.root.id, "@verifier cycle 1")
            awaitCondition(4_000L) { wakeTurns.get() >= 1 && env.coordinator.status(env.treeId).parkedCount == 1 }
            env.coordinator.postMessage(env.treeId, env.root.id, "@verifier cycle 2")
            awaitCondition(4_000L) { wakeTurns.get() >= 2 && env.coordinator.status(env.treeId).parkedCount == 1 }
            assertEquals(2, wakeTurns.get())
            env.board.createTask(env.treeId, "t-open", "Verify build", createdBy = "coordinator")
            now.addAndGet(1_000L)
            assertTrue(env.coordinator.status(env.treeId).stalled)
            assertEquals(0, stallEvents.get(), "status() must be pure and never emit onStallDetected")
            assertTrue("t-open" in assertNotNull(env.coordinator.detectStall(env.treeId)).openTaskIds)
            assertEquals(1, stallEvents.get())
            env.coordinator.shutdown(); env.runtime.shutdown(); env.store.close()
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test
    fun lostWakeupDuringParkingIsReconciledImmediatelyOnTurnCompletion() = runBlocking {
        val dir = Files.createTempDirectory("swarm-lostwake-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val enteredParking = CompletableDeferred<Unit>(); val releaseParking = CompletableDeferred<Unit>()
            val wakeTurns = AtomicInteger(0)
            val env = openDiskSwarm(dir, scope, AtomicLong(2_000L), hookFactory = {
                listOf(CompletionHook { if (!enteredParking.isCompleted) { enteredParking.complete(Unit); releaseParking.await() }; CompletionDecision.Allow })
            }) { req ->
                val user = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
                val toolsRan = toolsInCurrentTurn(req)
                if ("Swarm wakeup" in user && toolsRan == 0) wakeTurns.incrementAndGet()
                if (toolsRan == 0) listOf(ModelEvent.ToolCall("w-${wakeTurns.get()}", "swarm_wait", """{"mentions_only":true}"""), ModelEvent.Completed)
                else listOf(ModelEvent.TextDelta("parked"), ModelEvent.Completed)
            }
            env.coordinator.addMember(env.treeId, env.root.id, SwarmMemberSpec("w1", AgentPreset.WORKER, "brief"))
            enteredParking.await()
            env.coordinator.postMessage(env.treeId, env.root.id, "@w1 do not drop me")
            releaseParking.complete(Unit)
            awaitCondition(4_000L) { wakeTurns.get() >= 1 && env.coordinator.status(env.treeId).parkedCount == 1 }
            assertEquals(1, wakeTurns.get())
            env.coordinator.shutdown(); env.runtime.shutdown(); env.store.close()
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test
    fun crashRecoveryDoesNotReplayStartedWakeReservationBc2() = runBlocking {
        val dir = Files.createTempDirectory("swarm-bc2-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val now = AtomicLong(5_000L); val executions = AtomicInteger(0)
            val env1 = openDiskSwarm(dir, scope, now) { req ->
                if ("Swarm wakeup" in req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()) executions.incrementAndGet()
                listOf(ModelEvent.TextDelta("ack"), ModelEvent.Completed)
            }
            val m = env1.coordinator.addMember(env1.treeId, env1.root.id, SwarmMemberSpec("w1", AgentPreset.WORKER, "brief"))
            awaitCondition(4_000L) { env1.coordinator.status(env1.treeId).parkedCount == 1 }
            env1.coordinator.suspendAll()
            val rec = env1.board.snapshot(env1.treeId).members[m.memberId]!!
            env1.board.postMessage(env1.treeId, fromMemberId = "coordinator", body = "@w1 wake once")
            val after = env1.board.snapshot(env1.treeId)
            val wakeId = "wake:${rec.memberId}:${rec.generation}"
            env1.board.reserveWake(env1.treeId, wakeId, rec.memberId, rec.generation, rec.parkedSinceSeq ?: 0L, after.headSeq, listOf(after.messages.last().seq), after.headSeq)
            env1.runtime.openSession(SessionId(rec.sessionId)).startTurn(TurnInput.text("Swarm wakeup"), binding = TurnExecutionBinding(requestId = wakeId)).await()
            assertEquals(1, executions.get())
            env1.runtime.shutdown(); env1.store.close()

            val store2 = FlogSessionStore(dir.absolutePath)
            val rt2 = DefaultAgentRuntime(store2, RuntimeConfig(modelClient = swarmModel { listOf(ModelEvent.TextDelta("dup"), ModelEvent.Completed) }, defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL))
            val board2 = BoardService(store2, BoardService.contributionSubmitter { _, c -> rt2.contributeExtension(env1.root.id, c) }, clock = { now.get() })
            val coord2 = SwarmCoordinator(rt2, rt2, store2, board2, scope, clock = { now.get() })
            coord2.recoverTree(env1.treeId)
            assertEquals(1, executions.get(), "BC-2 crash recovery must NOT re-run an already-started wake turn")
            assertTrue(board2.snapshot(env1.treeId).pendingWakes().isEmpty())
            coord2.shutdown(); rt2.shutdown(); store2.close()
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    private suspend fun openDiskSwarm(
        dir: File, scope: CoroutineScope, now: AtomicLong,
        hookFactory: (() -> List<CompletionHook>)? = null, listener: SwarmEventListener? = null,
        handler: suspend (ModelRequest) -> List<ModelEvent>,
    ): DiskSwarmEnv {
        val store = FlogSessionStore(dir.absolutePath)
        val rt = DefaultAgentRuntime(store, RuntimeConfig(modelClient = swarmModel(handler), defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL, maxSubagentDepth = 2))
        val root = rt.createSession(SessionOptions(title = "root"))
        val treeId = store.getSummary(root.id)!!.treeId
        val board = BoardService(store, BoardService.contributionSubmitter { _, c -> rt.contributeExtension(root.id, c) }, clock = { now.get() })
        lateinit var tools: SwarmToolProvider
        val coord = SwarmCoordinator(
            rt, rt, store, board, scope, BoardStreamObserver(rt::observeStream),
            SwarmConfig(maxActiveMembers = 6, stallTimeoutMillis = 500L),
            wakeBindingFactory = {
                TurnExecutionBinding(
                    toolProviders = listOf(tools), providerTrustLevels = mapOf("swarm" to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY),
                    completionHookFactory = hookFactory,
                )
            },
            listener = listener, clock = { now.get() },
        )
        tools = SwarmToolProvider(coord, store)
        return DiskSwarmEnv(store, rt, root, treeId, board, coord, tools)
    }

    private fun toolsInCurrentTurn(req: ModelRequest): Int {
        val lastUserIdx = req.messages.indexOfLast { it.role == "user" }
        return if (lastUserIdx < 0) req.messages.count { it.role == "tool" } else req.messages.drop(lastUserIdx + 1).count { it.role == "tool" }
    }

    private fun swarmModel(handler: suspend (ModelRequest) -> List<ModelEvent>): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(16)
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow { handler(request).forEach { emit(it) } }
    }

    private suspend fun awaitCondition(timeoutMs: Long, predicate: suspend () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (predicate()) return; delay(25) }
        error("Condition not satisfied within ${timeoutMs}ms.")
    }
}
