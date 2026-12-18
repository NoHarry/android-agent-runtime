@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kit.swarm

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnInput
import cc.noharry.agent.kit.board.*
import cc.noharry.agent.kit.subagent.*
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.*
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import cc.noharry.agent.store.*
import cc.noharry.agent.store.file.engine.FlogSessionStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

class Wave6ESwarmBoardRegressionTest {
    private data class Env(
        val store: FlogSessionStore, val rt: DefaultAgentRuntime, val root: AgentSession,
        val treeId: TreeId, val board: BoardService, val coord: SwarmCoordinator,
        val tools: SwarmToolProvider, val treeRoots: ConcurrentHashMap<TreeId, SessionId>,
    )

    @Test
    fun p0_1_crossTreeIdenticalMemberNameCloseDoesNotCancelOtherTree() = withDiskScope("w6e-p01-") { dir, scope ->
        val startedB = CompletableDeferred<Unit>(); val releaseB = CompletableDeferred<Unit>(); val wakesB = AtomicInteger(0)
        val env = openEnv(dir, scope) { req ->
            val user = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            if ("tree-b-brief" in user) { startedB.complete(Unit); releaseB.await() }
            if ("wake-tree-b" in user) wakesB.incrementAndGet()
            listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed)
        }
        val rootB = env.rt.createSession(SessionOptions(title = "root-b")); val treeB = env.store.getSummary(rootB.id)!!.treeId
        env.treeRoots[treeB] = rootB.id
        val mA = env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("alice", AgentPreset.WORKER, "tree-a-brief"))
        val mB = env.coord.addMember(treeB, rootB.id, SwarmMemberSpec("alice", AgentPreset.WORKER, "tree-b-brief"))
        assertEquals(mA.memberId, mB.memberId)
        startedB.await(); assertTrue(env.coord.closeMember(env.treeId, "alice", "done-a"))
        assertEquals(BoardMemberState.CLOSED, env.coord.status(env.treeId).members.first().state)
        assertFalse(env.coord.status(treeB).members.first().state == BoardMemberState.CLOSED)
        releaseB.complete(Unit); awaitCondition(4_000L) { env.coord.status(treeB).parkedCount == 1 }
        env.coord.postMessage(treeB, rootB.id, "@alice wake-tree-b")
        awaitCondition(4_000L) { wakesB.get() == 1 }
        env.coord.shutdown(); env.rt.shutdown(); env.store.close()
    }

    @Test
    fun p0_2_swarmToolProviderPropagatesExactCallerTurnIdAndResolvedPolicy() = withDiskScope("w6e-p02-") { dir, scope ->
        var captured: SwarmAuthorizationRequest? = null
        val env = openEnv(dir, scope, authProvider = { req ->
            captured = req; """{"turn":"${req.callerTurnId?.value}","denied":${req.resolvedPolicy.deniedTools.size}}"""
        }) { listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed) }
        val args = """{"name":"strict","preset":"WORKER","brief":"work","user_profile":"---\nextends: worker\ndeniedTools: [read_file]\ncanSpawn: false\n---"}"""
        val res = env.tools.callTool("swarm_add", args, ToolCallContext(env.root.id.value, "call-1", "req-fallback", origin = null, turnId = TurnId("turn-exact-42")))
        assertTrue(res.success, res.resultJson)
        val req = assertNotNull(captured)
        assertEquals(env.treeId, req.treeId); assertEquals(env.root.id, req.callerSessionId); assertEquals(TurnId("turn-exact-42"), req.callerTurnId)
        assertTrue("read_file" in req.resolvedPolicy.deniedTools); assertFalse(req.resolvedPolicy.canSpawn)
        assertTrue(env.board.snapshot(env.treeId).memberByName("strict")!!.authorizationJson.orEmpty().contains("turn-exact-42"))
        env.coord.shutdown(); env.rt.shutdown(); env.store.close()
    }

    @Test
    fun p0_3_persistedEffectivePolicySurvivesCoordinatorRestart() = withDiskScope("w6e-p03-") { dir, scope ->
        val env1 = openEnv(dir, scope) { listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed) }
        val profile = "---\nextends: worker\ndeniedTools: [read_file, exec_command]\ncanSpawn: false\n---\nRestricted worker."
        env1.coord.addMember(env1.treeId, env1.root.id, SwarmMemberSpec("w-policy", AgentPreset.WORKER, "init", userProfileMarkdown = profile))
        awaitCondition(4_000L) { env1.coord.status(env1.treeId).parkedCount == 1 }
        env1.coord.shutdown(); env1.rt.shutdown(); env1.store.close()
        val wakePolicies = CopyOnWriteArrayList<AgentProfilePolicy>()
        val store2 = FlogSessionStore(dir.absolutePath)
        val rt2 = DefaultAgentRuntime(store2, RuntimeConfig(modelClient = model { listOf(ModelEvent.TextDelta("woke"), ModelEvent.Completed) }, defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL))
        val board2 = BoardService(store2, BoardService.contributionSubmitter { _, c -> rt2.contributeExtension(env1.root.id, c) })
        val coord2 = SwarmCoordinator(rt2, rt2, store2, board2, scope, config = SwarmConfig(hostProfileCeiling = AgentHostProfileCeiling(deniedTools = setOf("write_file"))), wakeBindingFactory = { ctx -> wakePolicies += ctx.policy; TurnExecutionBinding() })
        coord2.postMessage(env1.treeId, env1.root.id, "@w-policy wake after restart")
        awaitCondition(4_000L) { wakePolicies.isNotEmpty() && coord2.status(env1.treeId).parkedCount == 1 }
        val wokePolicy = wakePolicies.single()
        assertFalse(wokePolicy.isToolAllowed("read_file")); assertFalse(wokePolicy.isToolAllowed("exec_command"))
        assertTrue("Restricted worker." in wokePolicy.instructions); assertFalse(wokePolicy.isToolAllowed("write_file"))
        coord2.shutdown(); rt2.shutdown(); store2.close()
    }

    @Test
    fun p1_6a_midTurnMentionIsNotSkippedByNormalFinishOrSwarmWaitWithoutSinceSeq() = withDiskScope("w6e-p16a-") { dir, scope ->
        val s1 = CompletableDeferred<Unit>(); val s2 = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val received = CopyOnWriteArrayList<String>()
        val env = openEnv(dir, scope) { req ->
            val user = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            if ("mid-turn-ping" in user) { received += user; return@openEnv listOf(ModelEvent.TextDelta("got"), ModelEvent.Completed) }
            if ("worker-wait" in user && toolsInTurn(req) == 0) { s1.complete(Unit); release.await(); return@openEnv listOf(ModelEvent.ToolCall("w1", "swarm_wait", """{"mentions_only":true}"""), ModelEvent.Completed) }
            if ("worker-plain" in user) { s2.complete(Unit); release.await() }
            listOf(ModelEvent.TextDelta("done"), ModelEvent.Completed)
        }
        env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("w-wait", AgentPreset.WORKER, "worker-wait"))
        env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("w-plain", AgentPreset.WORKER, "worker-plain"))
        s1.await(); s2.await(); env.coord.postMessage(env.treeId, env.root.id, "@w-wait @w-plain mid-turn-ping"); release.complete(Unit)
        awaitCondition(5_000L) { received.size == 2 && env.coord.status(env.treeId).parkedCount == 2 }
        assertEquals(2, received.size); env.coord.shutdown(); env.rt.shutdown(); env.store.close()
    }

    @Test
    fun p1_6b_boundedWakeBatchDeliversAllPendingMessagesAcrossMultipleWakes() = withDiskScope("w6e-p16b-") { dir, scope ->
        val batches = CopyOnWriteArrayList<String>()
        val env = openEnv(dir, scope, config = SwarmConfig(maxWakeBatchSize = 1)) { req ->
            val user = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            if ("Swarm wakeup" in user) batches += user
            listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed)
        }
        env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("w1", AgentPreset.WORKER, "init"))
        awaitCondition(4_000L) { env.coord.status(env.treeId).parkedCount == 1 }
        env.coord.suspendAll()
        env.board.postMessage(env.treeId, "coordinator", "@w1 batch-msg-1")
        env.board.postMessage(env.treeId, "coordinator", "@w1 batch-msg-2")
        env.coord.resumeAll(listOf(env.treeId))
        awaitCondition(5_000L) { batches.size == 2 && env.coord.status(env.treeId).parkedCount == 1 }
        assertTrue("batch-msg-1" in batches[0] && "batch-msg-2" !in batches[0]); assertTrue("batch-msg-2" in batches[1])
        env.coord.shutdown(); env.rt.shutdown(); env.store.close()
    }

    @Test
    fun p1_7_typedRecoverySettlesCompletedAndFailedWakesAndAcceptsNextMention() = runBlocking {
        val dir = Files.createTempDirectory("w6e-p17-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val env1 = openEnv(dir, scope) { listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed) }
            val mOk = env1.coord.addMember(env1.treeId, env1.root.id, SwarmMemberSpec("w-ok", AgentPreset.WORKER, "init"))
            val mFail = env1.coord.addMember(env1.treeId, env1.root.id, SwarmMemberSpec("w-fail", AgentPreset.WORKER, "init"))
            awaitCondition(4_000L) { env1.coord.status(env1.treeId).parkedCount == 2 }
            env1.coord.suspendAll()
            val recOk = env1.board.snapshot(env1.treeId).members[mOk.memberId]!!
            val recFail = env1.board.snapshot(env1.treeId).members[mFail.memberId]!!
            env1.board.postMessage(env1.treeId, "coordinator", "@w-ok @w-fail pre-crash")
            val head = env1.board.snapshot(env1.treeId)
            val wakeOk = "wake:${recOk.memberId}:${recOk.generation}"
            val wakeFail = "wake:${recFail.memberId}:${recFail.generation}"
            env1.board.reserveWake(env1.treeId, wakeOk, recOk.memberId, recOk.generation, 0L, head.headSeq, listOf(head.messages.last().seq), head.headSeq)
            val head2 = env1.board.snapshot(env1.treeId)
            env1.board.reserveWake(env1.treeId, wakeFail, recFail.memberId, recFail.generation, 0L, head.headSeq, listOf(head.messages.last().seq), head2.headSeq)
            val fake = listOf(StoredEvent(StreamId("session:x"), 1L, 1L, TurnId("other"), null, "v2.text", 1L, """{"note":"${SwarmCoordinator.deterministicWakeTurnId(wakeOk)}"}"""))
            assertEquals(PersistedTurnOutcome.NOT_STARTED, SwarmRecovery.inspectPersistedTurn(fake, SwarmCoordinator.deterministicWakeTurnId(wakeOk)))
            env1.rt.openSession(SessionId(recOk.sessionId)).startTurn(TurnInput.text("pre"), binding = TurnExecutionBinding(requestId = wakeOk)).await()
            val failTurnId = SwarmCoordinator.deterministicWakeTurnId(wakeFail)
            val lease = env1.store.acquire(env1.treeId) as AcquireResult.Acquired
            env1.store.commit(env1.treeId, SessionChange(OperationId("seed-fail"), "seed-fail", WriteAuthority.TreeOwner(env1.treeId, lease.lease.epoch), DurabilityMode.BARRIER_SYNC, events = listOf(PendingEvent(StreamId.forSession(SessionId(recFail.sessionId)), "v2.turn.finished", """{"turnId":"$failTurnId","status":"FAILED"}""", TurnId(failTurnId), null, 10L))))
            lease.lease.release(); env1.rt.shutdown(); env1.store.close()

            val postRecoveryWakes = AtomicInteger(0)
            val store2 = FlogSessionStore(dir.absolutePath)
            val rt2 = DefaultAgentRuntime(store2, RuntimeConfig(modelClient = model { req -> if ("after-recovery" in req.messages.last().content) postRecoveryWakes.incrementAndGet(); listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed) }, defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL))
            val board2 = BoardService(store2, BoardService.contributionSubmitter { _, c -> rt2.contributeExtension(env1.root.id, c) })
            val coord2 = SwarmCoordinator(rt2, rt2, store2, board2, scope)
            coord2.recoverTree(env1.treeId)
            assertEquals(BoardMemberState.PARKED, board2.snapshot(env1.treeId).memberByName("w-ok")!!.state)
            assertEquals(BoardMemberState.FAILED, board2.snapshot(env1.treeId).memberByName("w-fail")!!.state)
            coord2.postMessage(env1.treeId, env1.root.id, "@w-ok after-recovery")
            awaitCondition(4_000L) { postRecoveryWakes.get() == 1 }
            coord2.shutdown(); rt2.shutdown(); store2.close()
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test
    fun p1_8_atomicCloseWhileBuildWakeBindingSuspendedProducesZeroPostCloseCalls() = withDiskScope("w6e-p18-") { dir, scope ->
        val bindingEntered = CompletableDeferred<Unit>(); val releaseBinding = CompletableDeferred<Unit>(); val wakeModelCalls = AtomicInteger(0)
        val env = openEnv(dir, scope, bindingHook = { ctx -> if (ctx.reservation != null) { bindingEntered.complete(Unit); releaseBinding.await() }; TurnExecutionBinding() }) { req ->
            if ("Swarm wakeup" in req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()) wakeModelCalls.incrementAndGet()
            listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed)
        }
        env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("w1", AgentPreset.WORKER, "init"))
        awaitCondition(4_000L) { env.coord.status(env.treeId).parkedCount == 1 }
        val postJob = scope.launch { env.coord.postMessage(env.treeId, env.root.id, "@w1 race-close") }
        bindingEntered.await(); assertTrue(env.coord.closeMember(env.treeId, "w1", "closed-during-binding"))
        releaseBinding.complete(Unit); postJob.join(); delay(200)
        assertEquals(0, wakeModelCalls.get()); assertEquals(BoardMemberState.CLOSED, env.coord.status(env.treeId).members.single().state)
        assertEquals(0, env.board.snapshot(env.treeId).pendingWakes().size); assertEquals(0, env.coord.status(env.treeId).pendingWakeCount)
        env.coord.shutdown(); env.rt.shutdown(); env.store.close()
    }

    @Test
    fun p1_9_concurrentPausedPostsReturnExactAssignedSeqFromCommitReceipt() = runBlocking {
        val store = MemorySessionStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val treeId = TreeId("tree-seq")
        store.createTree(CreateTreeRequest(treeId = treeId, rootSessionId = SessionId("root-seq"))) as CreateTreeResult.Created
        val lease = store.acquire(treeId) as AcquireResult.Acquired
        val base = BoardService.directStoreSubmitter(store, { WriteAuthority.TreeOwner(it, lease.lease.epoch) })
        val postACommitted = CompletableDeferred<Unit>(); val postBCommitted = CompletableDeferred<Unit>()
        val submitter = ExtensionContributionSubmitter { tid, contrib, expected ->
            val res = base.submit(tid, contrib, expected)
            if (contrib.events.any { "post-a" in it.payloadJson }) { postACommitted.complete(Unit); postBCommitted.await() }
            if (contrib.events.any { "post-b" in it.payloadJson }) { postBCommitted.complete(Unit) }
            res
        }
        val board = BoardService(store, submitter)
        val aDeferred = async(Dispatchers.Default) { board.postMessage(treeId, "coordinator", "post-a") }
        postACommitted.await()
        val bRes = board.postMessage(treeId, "coordinator", "post-b") as BoardMutationResult.Applied
        val aRes = aDeferred.await() as BoardMutationResult.Applied
        assertEquals(1L, aRes.assignedSeq); assertEquals(2L, bRes.assignedSeq); assertEquals(2L, aRes.headSeq)
        val rt = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model { emptyList() }, defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL))
        val coord = SwarmCoordinator(rt, rt, store, board, scope); val tools = SwarmToolProvider(coord, store)
        val toolRes = tools.callTool("post_message", """{"text":"post-c"}""", ToolCallContext("root-seq", "c1", "r1"))
        assertEquals(3L, ((Json.parseToJsonElement(toolRes.resultJson) as JsonObject)["seq"] as JsonPrimitive).long)
        coord.shutdown(); rt.shutdown(); scope.cancel(); lease.lease.release(); store.close()
    }

    @Test
    fun wave6f_p1_3_suspendDuringInitialBindingRecoversOnResumeAndDiskReopen() = runBlocking {
        val dir = Files.createTempDirectory("w6f-p13-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val entered1 = CompletableDeferred<Unit>(); val release1 = CompletableDeferred<Unit>()
            val entered2 = CompletableDeferred<Unit>(); val release2 = CompletableDeferred<Unit>()
            val gate1 = AtomicBoolean(true); val gate2 = AtomicBoolean(true)
            val runs1 = AtomicInteger(0); val runs2 = AtomicInteger(0); val legacyWakes = AtomicInteger(0)
            val env = openEnv(dir, scope, bindingHook = { ctx ->
                if (ctx.member.name == "w-resume" && gate1.compareAndSet(true, false)) { entered1.complete(Unit); release1.await() }
                if (ctx.member.name == "w-disk" && gate2.compareAndSet(true, false)) { entered2.complete(Unit); release2.await() }
                TurnExecutionBinding()
            }) { req ->
                val u = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
                if ("resume-brief" in u) runs1.incrementAndGet()
                listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed)
            }
            val add1 = scope.launch { env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("w-resume", AgentPreset.WORKER, "resume-brief")) }
            entered1.await(); env.coord.suspendAll(); release1.complete(Unit); add1.join()
            assertEquals(BoardMemberState.REGISTERED, env.board.snapshot(env.treeId).memberByName("w-resume")!!.state)
            assertEquals(0, runs1.get())
            env.coord.resumeAll(listOf(env.treeId))
            awaitCondition(4_000L) { runs1.get() == 1 && env.coord.status(env.treeId).members.first { it.name == "w-resume" }.state == BoardMemberState.PARKED }
            val add2 = scope.launch { env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("w-disk", AgentPreset.WORKER, "disk-brief")) }
            entered2.await(); env.coord.suspendAll(); release2.complete(Unit); add2.join()
            val legChild = env.rt.createChildSession(env.root.id, "w-legacy", SessionOptions(title = "w-legacy"))
            env.board.registerMember(env.treeId, BoardMemberRecord("member:w-legacy:leg", "w-legacy", "WORKER", legChild.id.value, state = BoardMemberState.REGISTERED))
            env.board.postMessage(env.treeId, "coordinator", "@w-legacy wake-abandoned")
            env.rt.shutdown(); env.store.close()
            val store2 = FlogSessionStore(dir.absolutePath)
            val rt2 = DefaultAgentRuntime(store2, RuntimeConfig(modelClient = model { req ->
                val u = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
                if ("disk-brief" in u) runs2.incrementAndGet(); if ("wake-abandoned" in u) legacyWakes.incrementAndGet()
                listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed)
            }, defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL))
            val board2 = BoardService(store2, BoardService.contributionSubmitter { _, c -> rt2.contributeExtension(env.root.id, c) })
            val coord2 = SwarmCoordinator(rt2, rt2, store2, board2, scope)
            coord2.recoverTree(env.treeId)
            awaitCondition(5_000L) { runs2.get() == 1 && legacyWakes.get() == 1 && coord2.status(env.treeId).parkedCount == 3 }
            coord2.shutdown(); rt2.shutdown(); store2.close()
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test
    fun wave6f_p1_4_replacementMemberWithReusedNameReceivesMentions() = withDiskScope("w6f-p14-") { dir, scope ->
        val wakes = CopyOnWriteArrayList<String>()
        val env = openEnv(dir, scope) { req ->
            val u = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            if ("hello-bob-2" in u) wakes += u; listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed)
        }
        val bob1 = env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("bob", AgentPreset.WORKER, "v1"))
        awaitCondition(4_000L) { env.coord.status(env.treeId).parkedCount == 1 }
        assertTrue(env.coord.closeMember(env.treeId, "bob", "retired"))
        val bob2 = env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("bob", AgentPreset.WORKER, "v2"))
        assertNotEquals(bob1.memberId, bob2.memberId)
        awaitCondition(4_000L) { env.coord.status(env.treeId).members.first { it.memberId == bob2.memberId }.state == BoardMemberState.PARKED }
        env.coord.postMessage(env.treeId, env.root.id, "@bob hello-bob-2"); awaitCondition(4_000L) { wakes.size == 1 }
        assertEquals(listOf(bob2.memberId), env.board.snapshot(env.treeId).messages.last().mentions)
        assertEquals(BoardMemberState.CLOSED, env.board.snapshot(env.treeId).members[bob1.memberId]!!.state)
        assertTrue(env.coord.closeMember(env.treeId, "bob", "done-2"))
        assertEquals(BoardMemberState.CLOSED, env.board.snapshot(env.treeId).members[bob2.memberId]!!.state)
        env.coord.shutdown(); env.rt.shutdown(); env.store.close()
    }

    @Test
    fun wave6f_p2_5_oversizedSingleWakeMessageStrictlyCappedAtMaxWakeBatchChars() = withDiskScope("w6f-p25-") { dir, scope ->
        val prompts = CopyOnWriteArrayList<String>()
        val env = openEnv(dir, scope, config = SwarmConfig(maxWakeBatchChars = 16_000)) { req ->
            val u = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            if ("Swarm wakeup" in u) prompts += u; listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed)
        }
        env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("w-cap", AgentPreset.WORKER, "init"))
        awaitCondition(4_000L) { env.coord.status(env.treeId).parkedCount == 1 }
        env.coord.postMessage(env.treeId, env.root.id, "@w-cap " + "\uD83D\uDE00".repeat(10_000))
        awaitCondition(4_000L) { prompts.size == 1 }
        val p = prompts.single()
        assertTrue(p.length <= 16_000 && "[truncated]" in p)
        assertTrue(p.indices.none { i -> p[i].isHighSurrogate() && (i + 1 >= p.length || !p[i + 1].isLowSurrogate()) })
        env.coord.shutdown(); env.rt.shutdown(); env.store.close()
    }

    @Test
    fun wave6g_singlePassWakePlanDeliversAllThreeMentionsAt16kAnd256WithoutDrops() = runBlocking {
        verifyThreeMentionsDeliveredWithoutDrop(16_000, "FIRST " + "a".repeat(8_000), "SECOND " + "b".repeat(7_750), "THIRD " + "c".repeat(400), expectedMinWakes = 2)
        verifyThreeMentionsDeliveredWithoutDrop(256, "FIRST alpha-one", "SECOND beta-two", "THIRD gamma-three", expectedMinWakes = 2)
    }

    @Test
    fun wave6g_notStartedRecoveryAt256RendersAllReservedMessagesWithoutDrop() = withDiskScope("w6g-rec256-") { dir, scope ->
        val prompts = CopyOnWriteArrayList<String>()
        val env = openEnv(dir, scope, config = SwarmConfig(maxWakeBatchChars = 256)) { req ->
            val u = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            if ("Swarm wakeup" in u) prompts += u; listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed)
        }
        env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("w1", AgentPreset.WORKER, "init"))
        awaitCondition(4_000L) { env.coord.status(env.treeId).parkedCount == 1 }
        env.coord.suspendAll()
        env.board.postMessage(env.treeId, "coordinator", "@w1 M1 " + "a".repeat(32))
        env.board.postMessage(env.treeId, "coordinator", "@w1 M2 " + "b".repeat(40))
        env.board.postMessage(env.treeId, "coordinator", "@w1 M3 " + "c".repeat(40))
        val snap = env.board.snapshot(env.treeId); val m = snap.memberByName("w1")!!
        val plan = SwarmPromptFormatter.planWakeBatch(m, snap.unreadWakeMessagesFor(m), 20, 256)
        assertEquals(2, plan.messages.size, "Expected [M1, M2] reserved at maxWakeBatchChars=256")
        listOf(0, 1, 1000).forEach { rem ->
            val r = SwarmPromptFormatter.formatReservedWake(m, plan.messages, 256, rem)
            assertTrue(r.length <= 256 && "M1" in r && "M2" in r, "formatReservedWake(rem=$rem) must fit <=256 with M1+M2")
        }
        env.board.reserveWake(env.treeId, "wake:${m.memberId}:${m.generation}", m.memberId, m.generation, m.parkedSinceSeq ?: 0L, plan.messages.last().seq, plan.messages.map { it.seq }, snap.headSeq)
        env.coord.resumeAll(listOf(env.treeId))
        awaitCondition(6_000L) { val s = env.board.snapshot(env.treeId); val cur = s.memberByName("w1")!!; cur.state == BoardMemberState.PARKED && s.unreadWakeMessagesFor(cur).isEmpty() }
        assertTrue(prompts.size == 2 && prompts.all { it.length <= 256 })
        assertTrue("M1" in prompts[0] && "M2" in prompts[0] && "M3" in prompts[1], "Recovered wake 1 must carry BOTH M1 & M2, wake 2 M3")
        env.coord.shutdown(); env.rt.shutdown(); env.store.close()
    }

    private suspend fun verifyThreeMentionsDeliveredWithoutDrop(
        maxChars: Int, firstBody: String, secondBody: String, thirdBody: String, expectedMinWakes: Int,
    ) = withDiskScope("w6g-$maxChars-") { dir, scope ->
        val prompts = CopyOnWriteArrayList<String>()
        val env = openEnv(dir, scope, config = SwarmConfig(maxWakeBatchChars = maxChars)) { req ->
            val u = req.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            if ("Swarm wakeup" in u) prompts += u
            listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed)
        }
        env.coord.addMember(env.treeId, env.root.id, SwarmMemberSpec("w1", AgentPreset.WORKER, "init"))
        awaitCondition(4_000L) { env.coord.status(env.treeId).parkedCount == 1 }
        env.coord.suspendAll()
        env.board.postMessage(env.treeId, "coordinator", "@w1 $firstBody")
        env.board.postMessage(env.treeId, "coordinator", "@w1 $secondBody")
        env.board.postMessage(env.treeId, "coordinator", "@w1 $thirdBody")
        val snapBefore = env.board.snapshot(env.treeId)
        val plan1 = SwarmPromptFormatter.planWakeBatch(snapBefore.memberByName("w1")!!, snapBefore.unreadWakeMessagesFor(snapBefore.memberByName("w1")!!), 20, maxChars)
        assertTrue(plan1.messages.size < 3 && plan1.prompt.length <= maxChars, "First wake plan must split across multiple wakes")
        assertTrue(snapBefore.unreadWakeMessagesFor(snapBefore.memberByName("w1")!!.copy(parkedSinceSeq = plan1.messages.last().seq)).isNotEmpty(), "Unread must remain > 0 after partial wake")
        env.coord.resumeAll(listOf(env.treeId))
        awaitCondition(6_000L) {
            val s = env.board.snapshot(env.treeId); val m = s.memberByName("w1")!!
            m.state == BoardMemberState.PARKED && s.unreadWakeMessagesFor(m).isEmpty()
        }
        assertTrue(prompts.size >= expectedMinWakes, "Expected >= $expectedMinWakes wakes for maxChars=$maxChars, got ${prompts.size}")
        prompts.forEach { p -> assertTrue(p.length <= maxChars, "Wake prompt (${p.length}) exceeded maxWakeBatchChars=$maxChars") }
        val combined = prompts.joinToString("\n")
        assertTrue("FIRST" in combined && "SECOND" in combined && "THIRD" in combined, "All 3 mentions must be physically delivered (maxChars=$maxChars)")
        env.coord.shutdown(); env.rt.shutdown(); env.store.close()
    }

    private fun withDiskScope(prefix: String, block: suspend (File, CoroutineScope) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory(prefix).toFile(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try { block(dir, scope) } finally { scope.cancel(); dir.deleteRecursively() }
    }

    private suspend fun openEnv(
        dir: File, scope: CoroutineScope, config: SwarmConfig = SwarmConfig(maxActiveMembers = 6),
        authProvider: (suspend (SwarmAuthorizationRequest) -> String?)? = null,
        bindingHook: (suspend (SwarmWakeContext) -> TurnExecutionBinding)? = null,
        handler: suspend (ModelRequest) -> List<ModelEvent>,
    ): Env {
        val store = FlogSessionStore(dir.absolutePath)
        val rt = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model(handler), defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL, maxSubagentDepth = 2))
        val root = rt.createSession(SessionOptions(title = "root")); val treeId = store.getSummary(root.id)!!.treeId
        val treeRoots = ConcurrentHashMap<TreeId, SessionId>().apply { put(treeId, root.id) }
        val board = BoardService(store, BoardService.contributionSubmitter { tid, c -> rt.contributeExtension(treeRoots[tid] ?: root.id, c) })
        lateinit var tools: SwarmToolProvider
        val coord = SwarmCoordinator(
            rt, rt, store, board, scope, BoardStreamObserver(rt::observeStream), config,
            wakeBindingFactory = { ctx -> (bindingHook?.invoke(ctx) ?: TurnExecutionBinding()).copy(toolProviders = listOf(tools), providerTrustLevels = mapOf("swarm" to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY)) },
        )
        tools = SwarmToolProvider(coord, store, authorizationProvider = authProvider)
        return Env(store, rt, root, treeId, board, coord, tools, treeRoots)
    }

    private fun toolsInTurn(req: ModelRequest): Int = req.messages.indexOfLast { it.role == "user" }.let { i -> if (i < 0) req.messages.count { it.role == "tool" } else req.messages.drop(i + 1).count { it.role == "tool" } }
    private fun model(handler: suspend (ModelRequest) -> List<ModelEvent>): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(16)
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow { handler(request).forEach { emit(it) } }
    }
    private suspend fun awaitCondition(timeoutMs: Long, predicate: suspend () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (predicate()) return; delay(25) }
        error("Condition not met within ${timeoutMs}ms.")
    }
}
