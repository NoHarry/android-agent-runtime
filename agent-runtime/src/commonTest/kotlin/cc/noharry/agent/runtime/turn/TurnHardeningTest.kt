@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.CompactionResult
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.ToolOutcomeEvent
import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.session.ToolPolicyEvaluator
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnLifecycleHook
import cc.noharry.agent.session.TurnLifecycleOutcome
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.SessionRunConflictPolicy
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.TreeLease
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.runtime.session.SessionDirectory
import cc.noharry.agent.runtime.session.SessionEventCodec
import cc.noharry.agent.runtime.session.TreeCommitRequest
import cc.noharry.agent.runtime.session.TreePinResult
import cc.noharry.agent.runtime.session.EventTypes
import cc.noharry.agent.runtime.session.KernelEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TurnHardeningTest {
    @Test
    fun turnExecutionBindingEnforcesPolicyDynamicToolsAndGuaranteedLifecycleHook() = runTest {
        val store = MemorySessionStore()
        var defaultModelCalls = 0
        val defaultModel = simpleModel { defaultModelCalls++; listOf(ModelEvent.TextDelta("default"), ModelEvent.Completed) }
        val seenRefs = mutableListOf<ModelRef?>()
        val seenSystems = mutableListOf<String>()
        val bindingModel = twoRoundToolModel("dyn_read", """{"k":"v"}""", "bound-ok", seenRefs, seenSystems)
        var dynToolExecuted = 0
        val dynProvider = singleToolProvider("dyn", "dyn_read", RuntimeEffectKind.READ_ONLY) { dynToolExecuted++; ToolCallResult(true, """{"ok":true}""") }
        val lifecycleEvents = mutableListOf<String>()
        val hook = recordingLifecycleHook(lifecycleEvents)
        val outcomes = mutableListOf<ToolOutcomeEvent>()
        val evaluatedTrusts = mutableListOf<ToolExecutionTrustLevel>()
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = defaultModel, defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL, turnLifecycleHook = hook))
        val session = runtime.createSession()
        val binding = TurnExecutionBinding(
            modelClient = bindingModel, modelRef = ModelRef("anthropic", "claude-4"), providerConcurrency = 1,
            toolProviders = listOf(dynProvider),
            toolPolicyEvaluator = ToolPolicyEvaluator { toolName, _, trust, _, providerId ->
                assertEquals("dyn", providerId)
                evaluatedTrusts += trust; ToolPolicyDecision.Deny("blocked $toolName", code = "SHELL_DISABLED")
            },
            contextContributors = listOf(ContextContributor { ContextContribution("ctx", listOf("BINDING_CTX")) }),
            completionHookFactory = { listOf(CompletionHook { CompletionDecision.Allow }) },
            toolOutcomeListener = { outcomes += it },
        )
        val res = session.startTurn(TurnInput.text("run"), TurnOptions(userReachable = false), binding).await()
        assertEquals(TurnStatus.COMPLETED, res.status)
        assertEquals("bound-ok", res.finalResponse)
        assertEquals(0, defaultModelCalls); assertEquals(0, dynToolExecuted)
        assertEquals(listOf(ToolExecutionTrustLevel.UNTRUSTED_MCP), evaluatedTrusts)
        assertEquals("SHELL_DISABLED", outcomes.single().errorCode)
        assertEquals(ModelRef("anthropic", "claude-4"), seenRefs.first())
        assertTrue(seenSystems.first().contains("BINDING_CTX"))
        assertEquals(listOf("before:${res.turnId.value}:false", "after:${res.turnId.value}:COMPLETED"), lifecycleEvents)
        assertTrue(runtime.deleteSession(session.id))
        assertEquals("delete:${session.id.value}", lifecycleEvents.last())
        runtime.shutdown()
    }

    @Test
    fun sessionDirectoryReservesHostTreeAndHostRootFailClosed() = runTest {
        val store = MemorySessionStore()
        store.createTree(CreateTreeRequest(TreeId.HOST, SessionId(SessionDirectory.HOST_ROOT_SESSION_ID), title = "Host Internal", createdAtEpochMillis = 1L))
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = simpleModel { listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed) }))

        assertFailsWith<IllegalArgumentException> { runtime.createSession(SessionOptions(sessionId = SessionId(TreeId.HOST.value))) }
        assertFailsWith<IllegalArgumentException> { runtime.createSession(SessionOptions(sessionId = SessionId(SessionDirectory.HOST_ROOT_SESSION_ID))) }
        assertFailsWith<IllegalArgumentException> { runtime.openSession(SessionId(TreeId.HOST.value)) }
        assertFailsWith<IllegalArgumentException> { runtime.openSession(SessionId(SessionDirectory.HOST_ROOT_SESSION_ID)) }
        assertFailsWith<IllegalArgumentException> { runtime.directory.updateMetadata(SessionId(TreeId.HOST.value), title = "hack") }
        assertFailsWith<IllegalArgumentException> { runtime.deleteSession(SessionId(TreeId.HOST.value)) }
        assertFailsWith<IllegalArgumentException> { runtime.deleteSession(SessionId(SessionDirectory.HOST_ROOT_SESSION_ID)) }
        assertTrue(runtime.listSessions().items.isEmpty())
        runtime.shutdown()
    }

    @Test
    fun atomicAdmissionFifoQueuePersistentIdsAndDeterministicIdempotency() = runTest {
        val store = MemorySessionStore()
        var modelRuns = 0
        val gate1 = CompletableDeferred<Unit>()
        val model = gatedCounterModel(gate1) { ++modelRuns }
        val runtime1 = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model))
        val s1 = runtime1.createSession(SessionOptions(sessionId = SessionId("s-admit")))
        val externalLease = assertIs<AcquireResult.Acquired>(store.acquire(TreeId("s-admit"), "other-proc")).lease
        assertFailsWith<IllegalStateException> { s1.startTurn(TurnInput.text("blocked")) }
        externalLease.release()

        val h1 = s1.startTurn(TurnInput.text("first"))
        assertFailsWith<IllegalStateException> { s1.startTurn(TurnInput.text("busy"), TurnOptions(onConflict = SessionRunConflictPolicy.RESUME_CURRENT)) }
        val h2 = s1.startTurn(TurnInput.text("second"), TurnOptions(onConflict = SessionRunConflictPolicy.QUEUE_NEW))
        gate1.complete(Unit)
        val r1 = h1.await(); val r2 = h2.await()
        assertEquals("reply-1", r1.finalResponse); assertEquals("reply-2", r2.finalResponse)
        assertTrue(r1.turnId.value.startsWith("t-1-")); assertTrue(r2.turnId.value.startsWith("t-2-"))

        val rIdem = s1.startTurn(TurnInput.text("stable-input"), binding = TurnExecutionBinding(requestId = "req-42")).await()
        assertEquals("reply-3", rIdem.finalResponse)
        runtime1.shutdown()
        verifyIdempotencyAndMonotonicIdsAcrossRestart(store, model, r1.turnId, rIdem.turnId) { modelRuns }
    }

    private suspend fun verifyIdempotencyAndMonotonicIdsAcrossRestart(
        store: MemorySessionStore,
        model: ModelClient,
        firstTurnId: TurnId,
        idemTurnId: TurnId,
        runs: () -> Int,
    ) {
        val runtime2 = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model))
        val s2 = runtime2.openSession(SessionId("s-admit"))
        val replay = s2.startTurn(TurnInput.text("stable-input"), binding = TurnExecutionBinding(requestId = "req-42")).await()
        assertEquals(idemTurnId, replay.turnId)
        assertEquals("reply-3", replay.finalResponse)
        assertEquals(3, runs())
        assertFailsWith<IllegalStateException> { s2.startTurn(TurnInput.text("different-input"), binding = TurnExecutionBinding(requestId = "req-42")) }
        val rAfterRestart = s2.startTurn(TurnInput.text("post-restart")).await()
        assertTrue(rAfterRestart.turnId.value.startsWith("t-4-"), "Got ${rAfterRestart.turnId.value}")
        assertNotEquals(firstTurnId, rAfterRestart.turnId)
        runtime2.shutdown()
    }

    @Test
    fun cancellationSafeTreeCleanupAlwaysReleasesLease() = runTest {
        val backing = MemorySessionStore()
        var gateEnabled = false
        var acquireCount = 0
        var releaseCount = 0
        val enteredAcquire = CompletableDeferred<Unit>()
        val proceedAcquire = CompletableDeferred<Unit>()
        val trackedStore = object : SessionStore by backing {
            override suspend fun acquire(treeId: TreeId, holderHint: String?): AcquireResult {
                if (gateEnabled && acquireCount == 0) {
                    enteredAcquire.complete(Unit)
                    proceedAcquire.await()
                }
                acquireCount++
                val res = backing.acquire(treeId, holderHint)
                if (res !is AcquireResult.Acquired) return res
                val raw = res.lease
                return AcquireResult.Acquired(
                    object : TreeLease by raw {
                        override suspend fun release() {
                            releaseCount++
                            raw.release()
                        }
                    },
                )
            }
        }
        val runtime = DefaultAgentRuntime(trackedStore, RuntimeConfig(modelClient = simpleModel { listOf(ModelEvent.Completed) }))
        val session = runtime.createSession(SessionOptions(sessionId = SessionId("s-cancel")))
        val treeId = TreeId(session.id.value)
        acquireCount = 0
        releaseCount = 0
        gateEnabled = true

        val job = launch {
            runtime.coordinator.withTree(treeId) { awaitCancellation() }
        }
        enteredAcquire.await()
        job.cancel()
        proceedAcquire.complete(Unit)
        job.join()

        assertEquals(0, runtime.coordinator.activeTreeCount())
        assertEquals(acquireCount, releaseCount)
        assertIs<TreePinResult.Acquired>(runtime.coordinator.acquirePin(treeId)).pin.release()
        runtime.shutdown()
    }

    @Test
    fun truncatedModelStreamFailsExplicitlyAndInvalidatesProvisionalOutput() = runTest {
        val store = MemorySessionStore()
        val truncatedModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.TextDelta("incomplete answer"))
                // Deliberately omit ModelEvent.Completed!
            }
        }
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = truncatedModel))
        val session = runtime.createSession()
        val handle = session.startTurn(TurnInput.text("hello"))
        val events = mutableListOf<TurnEvent>()
        val collector = launch { handle.events.collect { events += it } }
        val result = handle.await()
        collector.join()

        assertEquals(TurnStatus.FAILED, result.status)
        assertEquals(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED.wireCode, result.error?.code)
        assertTrue(events.any { it is TurnEvent.OutputInvalidated })
        assertFalse(events.any { it is TurnEvent.ItemCompleted })
        runtime.shutdown()
    }

    @Test
    fun streamingSplitSecretRedactionMasksSecretsAndBearerAcrossChunks() = runTest {
        val store = MemorySessionStore()
        val secret = "sk-live-secret-987654321"
        val splitModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.TextDelta("Key is sk-li"))
                emit(ModelEvent.TextDelta("ve-secret-9876"))
                emit(ModelEvent.TextDelta("54321 and Bear"))
                emit(ModelEvent.TextDelta("er super_sec"))
                emit(ModelEvent.TextDelta("ret_tok done."))
                emit(ModelEvent.Completed)
            }
        }
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = splitModel))
        val reg = runtime.registerSecrets { listOf(secret) }
        try {
            val session = runtime.createSession()
            val handle = session.startTurn(TurnInput.text("stream"))
            val events = mutableListOf<TurnEvent>()
            val collector = launch { handle.events.collect { events += it } }
            val result = handle.await()
            collector.join()

            assertEquals(TurnStatus.COMPLETED, result.status)
            val deltasJoined = events.filterIsInstance<TurnEvent.ItemDelta>().joinToString("") { it.text }
            assertFalse(deltasJoined.contains("sk-live"), "Delta leaked registered secret prefix: $deltasJoined")
            assertFalse(deltasJoined.contains("987654321"), "Delta leaked registered secret suffix: $deltasJoined")
            assertFalse(deltasJoined.contains("super_secret_tok"), "Delta leaked split Bearer token: $deltasJoined")
            assertFalse(deltasJoined.contains("ret_tok"), "Delta leaked split Bearer tail: $deltasJoined")
            assertTrue(deltasJoined.contains("[redacted]"))
            assertFalse(result.finalResponse.contains("sk-live"))
            assertFalse(result.finalResponse.contains("super_secret_tok"))
        } finally {
            reg.close()
            runtime.shutdown()
        }
    }

    @Test
    fun compactionHardBudgetEnforcesLimitEvenWhenStrategyReturnsOversizedPrompt() = runTest {
        val oversizedStrategy = CompactionStrategy { req ->
            CompactionResult(messages = req.messages, compactedCount = 0)
        }
        val assembler = PromptAssembler(maxHistoryChars = 60)
        val history = listOf(
            ModelMessage(role = "user", content = "initial objective"),
            ModelMessage(role = "assistant", content = "", toolCallId = "c1", toolName = "read", toolArgumentsJson = """{"p":"${"a".repeat(80)}"}"""),
            ModelMessage(role = "tool", content = "x".repeat(120), toolCallId = "c1", toolName = "read"),
            ModelMessage(role = "assistant", content = "y".repeat(120)),
        )
        val compacted = assembler.compactIfNeeded(SessionId("s"), TurnId("t"), history, compactionOverride = oversizedStrategy)
        assertTrue(PromptAssembler.estimateChars(compacted) <= 60, "Expected <= 60 chars, got ${PromptAssembler.estimateChars(compacted)}")
        assertTrue(PromptAssembler.hasBalancedToolPairs(compacted))
        for (msg in compacted) {
            msg.toolArgumentsJson?.let { args -> Json.parseToJsonElement(args) }
        }
    }

    @Test
    fun durableEventsFlowIsLosslessUnder120EventBurst() = runTest {
        val store = MemorySessionStore()
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = simpleModel { listOf(ModelEvent.Completed) }))
        val session = runtime.createSession()
        val received = mutableListOf<SessionEvent.Extension>()
        val collector = launch {
            session.events().take(120).collect { ev ->
                if (ev is SessionEvent.Extension) received += ev
            }
        }
        delay(20L)
        for (i in 1..120) {
            val contrib = ExtensionContribution(
                operationId = "burst-$i",
                streamId = session.id.value,
                events = listOf(ExtensionEventRecord("burst", "tick", """{"idx":$i}""")),
            )
            assertIs<CommitResult.Committed>(runtime.contributeExtension(session.id, contrib))
        }
        collector.join()
        assertEquals(120, received.size)
        assertEquals((1..120).map { """{"idx":$it}""" }, received.map { it.payloadJson })
        runtime.shutdown()
    }

    @Test
    fun longJwtBearerTokenStreamedIn15CharChunksNeverLeaksPlaintext() = runTest {
        val store = MemorySessionStore()
        val jwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9." + "aB3dE5fG7hI9jK1".repeat(8) + ".SigPart9876543210XYZ"
        val fullMessage = "Header Bearer $jwt tail ok."
        val chunks = fullMessage.chunked(15)
        val model = simpleModel { chunks.map(ModelEvent::TextDelta) + ModelEvent.Completed }
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model))
        val session = runtime.createSession()
        val handle = session.startTurn(TurnInput.text("emit jwt"))
        val events = mutableListOf<TurnEvent>()
        val collector = launch { handle.events.collect { events += it } }
        val result = handle.await()
        collector.join()

        assertEquals(TurnStatus.COMPLETED, result.status)
        val deltasJoined = events.filterIsInstance<TurnEvent.ItemDelta>().joinToString("") { it.text }
        assertFalse(deltasJoined.contains("eyJhbGci"), "JWT header leaked in deltas: $deltasJoined")
        assertFalse(deltasJoined.contains("aB3dE5fG7hI9jK1"), "JWT payload leaked in deltas: $deltasJoined")
        assertFalse(deltasJoined.contains("SigPart9876543210XYZ"), "JWT signature leaked in deltas: $deltasJoined")
        assertTrue(deltasJoined.contains("Bearer [redacted]"))
        assertFalse(result.finalResponse.contains("SigPart9876543210XYZ"))
        runtime.shutdown()
    }

    @Test
    fun crashedIdempotentTurnReplayRepairsOnceWithoutDoubleExecution() = runTest {
        val store = MemorySessionStore()
        var modelCalls = 0
        val model = simpleModel { modelCalls++; listOf(ModelEvent.TextDelta("should-not-run"), ModelEvent.Completed) }
        val runtime1 = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model))
        val session = runtime1.createSession(SessionOptions(sessionId = SessionId("s-crash-idem")))
        val treeId = TreeId(session.id.value)
        val stream = StreamId.forSession(session.id)
        val crashedTurnId = TurnId("req-crash-1")
        // Simulate process crash after TurnStarted committed, before TurnFinished.
        runtime1.coordinator.withTree(treeId) { pin ->
            val started = SessionEventCodec.encode(
                stream, KernelEvent.TurnStarted(crashedTurnId, "span-req-crash-1-a1", "do work"),
                crashedTurnId, "span-req-crash-1-a1", 100L, runtime1.redactor,
            )
            runtime1.coordinator.commit(
                treeId, TreeCommitRequest(OperationId("turn-start:s-crash-idem:req-crash-1"), durability = DurabilityMode.BARRIER_SYNC, events = listOf(started), epoch = pin.epoch),
            )
        }
        runtime1.shutdown()

        val runtime2 = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model))
        val reopened = runtime2.openSession(session.id)
        val replay = reopened.startTurn(TurnInput.text("do work"), TurnOptions(turnId = "req-crash-1")).await()
        assertEquals(0, modelCalls)
        assertEquals(TurnStatus.INTERRUPTED, replay.status)
        assertEquals(TurnRepair.REASON_PROCESS_ENDED, replay.error?.code)
        val finishedCount = store.loadEvents(treeId, stream).count { it.type == EventTypes.TURN_FINISHED }
        assertEquals(1, finishedCount)
        runtime2.shutdown()
    }

    @Test
    fun deadlineExpiresAcrossApprovalWaitAndSubagentRepairCancelsAndJoinsChild() = runTest {
        val store = MemorySessionStore()
        val blockingModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.ToolCall("c1", "mut_tool", "{}"))
                emit(ModelEvent.Completed)
            }
        }
        val mutProvider = singleToolProvider("p", "mut_tool", RuntimeEffectKind.MUTATING) {
            ToolCallResult(true, """{"ok":true}""")
        }
        val runtime = DefaultAgentRuntime(
            store,
            RuntimeConfig(modelClient = blockingModel, toolProviders = listOf(mutProvider), defaultApprovalPolicy = ApprovalPolicy.ASK),
        )
        val s1 = runtime.createSession()
        val approvalTimeoutRes = s1.startTurn(
            TurnInput.text("need approval"),
            binding = TurnExecutionBinding(deadlineMillis = 60L),
        ).await()
        assertEquals(TurnStatus.FAILED, approvalTimeoutRes.status)
        assertEquals(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, approvalTimeoutRes.error?.code)

        // Subagent spawn + TurnRepair cancels & joins active child BEFORE settling.
        val childStarted = CompletableDeferred<Unit>()
        val slowChildModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                childStarted.complete(Unit)
                delay(60_000L)
                emit(ModelEvent.Completed)
            }
        }
        val parent = runtime.createSession(SessionOptions(sessionId = SessionId("parent-sub")))
        val launched = runtime.spawnSubagentRun(
            parentSessionId = parent.id, callId = "call-sub-1", prompt = "do child work",
            binding = TurnExecutionBinding(modelClient = slowChildModel),
        )
        childStarted.await()
        assertTrue(runtime.subagents.isChildJobActive(launched.spawn.childSessionId))

        val repair = runtime.repairSession(parent.id)
        assertTrue(launched.spawn.childSessionId in repair.reconciledChildren)
        assertFalse(runtime.subagents.isChildJobActive(launched.spawn.childSessionId))
        assertTrue(runtime.subagents.isChildSettled(TreeId(parent.id.value), parent.id, launched.spawn.childSessionId))
        runtime.shutdown()
    }

    @Test
    fun treeCoordinatorPreservesExpectedHeadSeqCasFencingForExtensions() = runTest {
        val store = MemorySessionStore()
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = simpleModel { listOf(ModelEvent.Completed) }))
        val session = runtime.createSession()
        val c1 = ExtensionContribution(
            operationId = "ext-op-1",
            streamId = "board",
            events = listOf(ExtensionEventRecord("board", "task_created", """{"taskId":"t1"}""")),
            expectedHeadSeq = 0L,
        )
        assertIs<CommitResult.Committed>(runtime.contributeExtension(session.id, c1))

        val stale = ExtensionContribution(
            operationId = "ext-op-2",
            streamId = "board",
            events = listOf(ExtensionEventRecord("board", "task_claimed", """{"taskId":"t1"}""")),
            expectedHeadSeq = 0L,
        )
        assertIs<CommitResult.Conflict>(runtime.contributeExtension(session.id, stale))
        runtime.shutdown()
    }

    @Test
    fun deadlineCoversContendedModelPermit() = runTest {
        val store = MemorySessionStore()
        val releaseFirst = CompletableDeferred<Unit>()
        val firstEntered = CompletableDeferred<Unit>()
        val sharedModel = serializedBlockingModel(firstEntered, releaseFirst)
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = sharedModel))
        val s1 = runtime.createSession()
        val s2 = runtime.createSession()
        val h1 = s1.startTurn(TurnInput.text("hold permit"))
        firstEntered.await()

        val permitTimeout = s2.startTurn(
            TurnInput.text("blocked on permit"),
            binding = TurnExecutionBinding(modelClient = sharedModel, providerConcurrency = 1, deadlineMillis = 60L),
        ).await()
        assertEquals(TurnStatus.FAILED, permitTimeout.status)
        assertEquals(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, permitTimeout.error?.code)

        releaseFirst.complete(Unit)
        assertEquals(TurnStatus.COMPLETED, h1.await().status)
        runtime.shutdown()
    }

    @Test
    fun realSubagentAwaitWaitsForLiveChildCompletion() = runTest {
        val store = MemorySessionStore()
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = simpleModel { listOf(ModelEvent.Completed) }))
        val parent = runtime.createSession()
        val childGate = CompletableDeferred<Unit>()
        val childModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                childGate.await()
                emit(ModelEvent.TextDelta("child-answer"))
                emit(ModelEvent.Completed)
            }
        }
        val spawned = runtime.spawnSubagentRun(
            parentSessionId = parent.id, callId = "call-wait", prompt = "compute",
            binding = TurnExecutionBinding(modelClient = childModel),
        )
        var settledBeforeRelease = false
        val waiter = launch {
            val report = runtime.subagents.awaitChild(TreeId(parent.id.value), parent.id, spawned.spawn.childSessionId)
            settledBeforeRelease = report != null
        }
        delay(30L)
        assertFalse(settledBeforeRelease, "awaitChild must wait for active child, not return immediately")
        childGate.complete(Unit)
        waiter.join()
        assertTrue(settledBeforeRelease)
        assertEquals("child-answer", spawned.awaitReport().modelPayload)
        runtime.shutdown()
    }

    private fun twoRoundToolModel(
        toolName: String,
        args: String,
        finalReply: String,
        seenRefs: MutableList<ModelRef?>,
        seenSystems: MutableList<String>,
    ): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        private var round = 0
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            seenRefs += request.modelRef
            seenSystems += request.messages.firstOrNull { it.role == "system" }?.content.orEmpty()
            if (round++ == 0) emit(ModelEvent.ToolCall("c1", toolName, args)) else emit(ModelEvent.TextDelta(finalReply))
            emit(ModelEvent.Completed)
        }
    }

    private fun recordingLifecycleHook(events: MutableList<String>): TurnLifecycleHook = object : TurnLifecycleHook {
        override suspend fun beforeTurn(sessionId: SessionId, turnId: TurnId, interactive: Boolean) { events += "before:${turnId.value}:$interactive" }
        override suspend fun afterTurn(sessionId: SessionId, turnId: TurnId, outcome: TurnLifecycleOutcome) { events += "after:${turnId.value}:${outcome.status}" }
        override suspend fun beforeDeleteSession(sessionId: SessionId) { events += "delete:${sessionId.value}" }
    }

    private fun gatedCounterModel(gate1: CompletableDeferred<Unit>, nextCount: () -> Int): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val n = nextCount()
            if (n == 1) gate1.await()
            emit(ModelEvent.TextDelta("reply-$n"))
            emit(ModelEvent.Completed)
        }
    }

    private fun serializedBlockingModel(entered: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        private var n = 0
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val cur = ++n
            if (cur == 1) { entered.complete(Unit); release.await() }
            emit(ModelEvent.TextDelta("done-$cur"))
            emit(ModelEvent.Completed)
        }
    }

    private fun simpleModel(produce: () -> List<ModelEvent>): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow { produce().forEach { emit(it) } }
    }

    private fun singleToolProvider(
        id: String,
        name: String,
        effect: RuntimeEffectKind,
        onCall: suspend () -> ToolCallResult,
    ): ToolProvider = object : ToolProvider {
        override val providerId: String = id
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(ToolDescriptor(name, name, """{"type":"object"}""", effectKind = effect.name))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = onCall()
    }
}
