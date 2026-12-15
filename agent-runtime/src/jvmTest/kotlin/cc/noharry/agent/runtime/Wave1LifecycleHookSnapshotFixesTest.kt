@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.InputPart
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.policy.PolicyAction
import cc.noharry.agent.policy.PolicyDecision
import cc.noharry.agent.runtime.log.RecordingModel
import cc.noharry.agent.runtime.run.HOOK_OBSERVATION_EVENT_NAME
import cc.noharry.agent.runtime.run.HookObservationStatus
import cc.noharry.agent.runtime.run.RuntimeHookChain
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.RuntimeHookRegistration
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolMatcher
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.ToolUseResult
import cc.noharry.agent.spi.mcp.McpClientProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave1LifecycleHookSnapshotFixesTest {
    @Test
    fun terminalDeliverySurvivesBlockedFinallyAndDiagnosticPersistence() = runBlocking {
        assertTerminalBeforeCleanup(blockSink = false)
        assertTerminalBeforeCleanup(blockSink = true)
    }

    private suspend fun assertTerminalBeforeCleanup(blockSink: Boolean) = kotlinx.coroutines.coroutineScope {
        val cleanup = CompletableDeferred<Unit>()
        val writing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val hook = object : RuntimeHook {
            override suspend fun onTurnFinished(result: TurnResult, context: HookContext) {
                try { awaitCancellation() } finally {
                    cleanup.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                }
            }
        }
        AgentRuntimeBuilder.create().inMemory().hook(hook, timeoutMillis = 100).model(simpleFinishModel()).build().use { runtime ->
            val engine = (runtime as cc.noharry.agent.runtime.thread.DefaultThreadRuntime).engine
            if (blockSink) engine.hookChainForTest().bindRuntimeObservationSink { record ->
                if (record.status == HookObservationStatus.TIMED_OUT) {
                    writing.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            try {
                val result = async(Dispatchers.Default) { runtime.startThread().runStreamed("hello").toList() }
                withTimeout(2_000) {
                    cleanup.await()
                    if (blockSink) writing.await()
                    assertTrue(result.await().last() is ThreadEvent.TurnCompleted)
                }
            } finally { release.countDown() }
        }
    }

    @Test
    fun blockedPolicyCannotAuthorizeMutationAfterPreToolDeadline() = runBlocking {
        val backend = LoopMcpProvider(exposedTools = listOf(mcpTool("write").copy(effectKind = "MUTATING")))
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val returned = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emit(ModelEvent.ToolCall("search", "search_tools", """{"query":"write"}"""))
                1 -> emit(ModelEvent.ToolCall("call", qualifiedMcpTool("write"), "{}"))
                else -> emit(ModelEvent.TextDelta("Stopped."))
            }
            emit(ModelEvent.Completed)
        }
        AgentRuntimeBuilder.create().inMemory().tools(backend).model(model).hookTimeoutMillis(100)
            .policyRule { action, _ ->
                if (action is PolicyAction.Call && action.toolName == qualifiedMcpTool("write")) {
                    entered.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                    returned.complete(Unit)
                }
                PolicyDecision.Allow
            }.build().use { runtime ->
                try {
                    val turn = async(Dispatchers.Default) { runtime.startThread().run("write") }
                    withTimeout(2_000) { entered.await(); turn.await() }
                    assertTrue(model.sent.last().messages.any { it.role == "tool" && "HOOK_FAILED" in it.content })
                } finally { release.countDown() }
                withTimeout(2_000) { returned.await() }
                assertTrue(backend.calledTools.isEmpty())
            }
    }

    @Test
    fun blockedCancellationIsQuarantinedAcrossTurnsAndShutdownStillCancels() = runBlocking {
        val cancelling = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val started = AtomicInteger()
        val hook = object : RuntimeHook {
            override suspend fun onTurnFinished(result: TurnResult, context: HookContext) {
                started.incrementAndGet()
                suspendCancellableCoroutine<Unit> { continuation ->
                    continuation.invokeOnCancellation {
                        cancelling.complete(Unit)
                        release.await(10, TimeUnit.SECONDS)
                    }
                }
            }
        }
        val chain = RuntimeHookChain(listOf(RuntimeHookRegistration(hook = hook, timeoutMillis = 100L)))
        try {
            withTimeout(3_000) {
                repeat(8) { index ->
                    val result = TurnResult("t$index", TurnStatus.COMPLETED, "done", emptyList())
                    chain.onTurnFinished(result, HookContext("session", "r$index", result.turnId))
                    cancelling.await()
                }
                assertEquals(1, started.get())
                chain.closeAndJoin(0)
                assertTrue(chain.isScopeCancelledForTest())
            }
        } finally {
            release.countDown()
            chain.closeAndJoin()
        }
    }

    @Test
    fun postToolDiagnosticsStayBoundedWhenDiagnosticWorkersAreBlocked() = runBlocking {
        val workersBusy = CountDownLatch(2)
        val release = CountDownLatch(1)
        val delivered = AtomicInteger()
        val failingHook = object : RuntimeHook {
            override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                throw IllegalStateException("post-tool fail")
            }
        }
        val allObserved = CompletableDeferred<Unit>()
        val attempts = 80
        var observed = 0
        // The observer and this waiter share the runBlocking event loop. Each observer tries to
        // acquire its diagnostic slot before it can suspend and let the waiter resume.
        val chain = RuntimeHookChain(
            listOf(RuntimeHookRegistration(hook = failingHook, timeoutMillis = 2_000L)),
            parentContext = coroutineContext,
            observationSink = { if (++observed == attempts) allObserved.complete(Unit) },
        )
        chain.bindRuntimeObservationSink {
            delivered.incrementAndGet()
            workersBusy.countDown()
            release.await()
        }
        try {
            val use = ToolUse("echo", "{}", ToolSource.BACKEND)
            val res = ToolUseResult(ok = true, resultJson = "{}")
            repeat(attempts) { i ->
                chain.postToolUse(use, res, HookContext("s", "r-$i", "req-$i"))
            }
            withTimeout(5_000L) { allObserved.await() }
            assertTrue(workersBusy.await(3, TimeUnit.SECONDS))
            release.countDown()
            chain.closeAndJoin(2_000L)
            assertTrue("Expected bounded post-tool diagnostic backlog (<=32), got ${delivered.get()}", delivered.get() in 2..32)
        } finally {
            release.countDown()
            chain.closeAndJoin(1_000L)
        }
    }

    @Test
    fun lifecycleTimeoutDeliversTerminalEventWhileBothCancellationHandlersBlock() = runBlocking {
        val cancelling = CountDownLatch(2)
        val release = CountDownLatch(1)
        val hook = object : RuntimeHook {
            override suspend fun onTurnStarted(context: HookContext) = blockOnCancel()
            override suspend fun onTurnFinished(result: TurnResult, context: HookContext) = blockOnCancel()

            private suspend fun blockOnCancel() = suspendCancellableCoroutine<Unit> { continuation ->
                continuation.invokeOnCancellation {
                    cancelling.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
        }
        AgentRuntimeBuilder.create().inMemory().hook(hook, timeoutMillis = 200L).model(simpleFinishModel()).build().use {
            try {
                val thread = it.startThread()
                val events = async(Dispatchers.Default) { thread.runStreamed("hello").toList() }
                assertTrue(cancelling.await(3, TimeUnit.SECONDS))
                val terminal = withTimeout(2_000L) { events.await().last() } as ThreadEvent.TurnCompleted
                assertEquals(TurnStatus.COMPLETED, terminal.result.status)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun postToolTimeoutReportsWhileItsCancellationHandlerBlocks() = runBlocking {
        val cancelling = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val observed = CompletableDeferred<HookObservationStatus>()
        val hook = object : RuntimeHook {
            override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    continuation.invokeOnCancellation {
                        cancelling.complete(Unit)
                        release.await(10, TimeUnit.SECONDS)
                    }
                }
            }
        }
        val chain = RuntimeHookChain(
            hooks = listOf(RuntimeHookRegistration(hook = hook, timeoutMillis = 200L)),
            observationSink = { observed.complete(it.status) },
        )
        try {
            chain.postToolUse(
                ToolUse("echo", "{}", ToolSource.BACKEND), ToolUseResult(ok = true, resultJson = "{}"),
                HookContext(sessionId = "s", runId = "r", requestId = "req"),
            )
            withTimeout(2_000L) {
                cancelling.await()
                assertEquals(HookObservationStatus.TIMED_OUT, observed.await())
            }
        } finally {
            release.countDown()
            chain.closeAndJoin()
        }
    }

    @Test
    fun shutdownCancellationStillRunsWhenDispatcherOnlyResumesAfterClose() = runBlocking {
        val queued = LinkedBlockingQueue<Runnable>()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val hook = object : RuntimeHook {
            override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    continuation.invokeOnCancellation { cancelled.complete(Unit) }
                    started.complete(Unit)
                }
            }
        }
        val chain = RuntimeHookChain(
            hooks = listOf(RuntimeHookRegistration(hook = hook, timeoutMillis = 30_000L)),
            cancellationDispatcher = java.util.concurrent.Executor { queued.add(it) }.asCoroutineDispatcher(),
        )
        chain.postToolUse(
            ToolUse("echo", "{}", ToolSource.BACKEND), ToolUseResult(ok = true, resultJson = "{}"),
            HookContext(sessionId = "s", runId = "r", requestId = "req"),
        )
        withTimeout(2_000L) {
            started.await()
            chain.closeAndJoin(0)
            chain.awaitClosed()
        }
        assertFalse(chain.isScopeCancelledForTest())
        assertEquals(2, queued.size)
        // First cancel the observation owner. Its finally must still schedule cancellation of the hook itself.
        queued.remove().run()
        val scopeCancellation = queued.remove()
        checkNotNull(queued.poll(2, TimeUnit.SECONDS)).run()
        withTimeout(2_000L) { cancelled.await() }
        scopeCancellation.run()
        assertTrue(chain.isScopeCancelledForTest())
    }

    @Test
    fun lifecycleHookLaunchingLongLivedChildCoroutineStillHitsTimeout() = runBlocking {
        val startChildCancelled = CompletableDeferred<Unit>()
        val finishChildCancelled = CompletableDeferred<Unit>()
        val childSpawningHook = object : RuntimeHook {
            override suspend fun onTurnStarted(context: HookContext) {
                CoroutineScope(currentCoroutineContext()).launch {
                    try { delay(30_000L) } finally { startChildCancelled.complete(Unit) }
                }
            }

            override suspend fun onTurnFinished(result: TurnResult, context: HookContext) {
                CoroutineScope(currentCoroutineContext()).launch {
                    try { delay(30_000L) } finally { finishChildCancelled.complete(Unit) }
                }
            }
        }
        val runtime = AgentRuntimeBuilder.create()
            .inMemory()
            .hook(childSpawningHook, timeoutMillis = 80L, id = "child-leak-hook")
            .model(simpleFinishModel())
            .build()
        runtime.use {
            val startedNanos = System.nanoTime()
            val result = it.startThread(ThreadOptions(threadId = "t-child")).run("hi", TurnOptions(turnId = "turn-child"))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertTrue("Leaked child coroutine must not bypass hook timeout (${elapsedMs}ms)", elapsedMs < 2_500L)
            withTimeout(2_000L) { startChildCancelled.await(); finishChildCancelled.await() }
            val events = it.diagnostics.getRuntimeTraceEvents("t-child", "turn-child")
                .filter { ev -> ev.eventName == HOOK_OBSERVATION_EVENT_NAME }
            assertEquals("TIMED_OUT", events.first { ev -> ev.details["phase"] == "turn_started" }.details["status"])
            assertEquals("TIMED_OUT", events.first { ev -> ev.details["phase"] == "turn_finished" }.details["status"])
        }
    }

    @Test
    fun closeAndJoinBoundsBlockingInvokeOnCancellationAndNeverDeadlocksAwaitClosed() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val releaseBlockingHandler = CountDownLatch(1)
        val chain = RuntimeHookChain(
            hooks = listOf(
                RuntimeHookRegistration(
                    hook = object : RuntimeHook {
                        override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                            suspendCancellableCoroutine<Unit> { cont ->
                                cont.invokeOnCancellation { releaseBlockingHandler.await(10, TimeUnit.SECONDS) }
                                started.complete(Unit)
                            }
                        }
                    },
                    timeoutMillis = 30_000L,
                    registrationId = "blocking-cancel-hook",
                ),
            ),
            drainTimeoutMillis = 20L,
        )
        try {
            chain.postToolUse(
                ToolUse("echo", "{}", ToolSource.BACKEND, toolCallId = "call-1"),
                ToolUseResult(ok = true, resultJson = "{}"),
                HookContext(sessionId = "s1", runId = "r1", requestId = "req1"),
            )
            withTimeout(2_000L) { started.await() }
            val startNanos = System.nanoTime()
            val leader = async(Dispatchers.Default) { chain.closeAndJoin(20L) }
            val follower = async(Dispatchers.Default) { chain.closeAndJoin(20L) }
            val waiter = async(Dispatchers.Default) { chain.awaitClosed() }
            withTimeout(2_000L) { leader.await(); follower.await(); waiter.await() }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue("closeAndJoin must stay bounded (${elapsedMs}ms)", elapsedMs < 1_500L)
            assertEquals(0, chain.activePostToolJobCountForTest())
        } finally {
            releaseBlockingHandler.countDown()
        }
    }

    @Test
    fun closeAndJoinCompletesCloseSignalWhenInvokeOnCancellationThrows() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val chain = RuntimeHookChain(
            hooks = listOf(
                RuntimeHookRegistration(
                    hook = object : RuntimeHook {
                        override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                            suspendCancellableCoroutine<Unit> { cont ->
                                cont.invokeOnCancellation { throw AssertionError("boom in cancellation handler") }
                                started.complete(Unit)
                            }
                        }
                    },
                    timeoutMillis = 30_000L,
                    registrationId = "throwing-cancel-hook",
                ),
            ),
            drainTimeoutMillis = 10L,
        )
        chain.postToolUse(
            ToolUse("echo", "{}", ToolSource.BACKEND, toolCallId = "call-err"),
            ToolUseResult(ok = true, resultJson = "{}"),
            HookContext(sessionId = "s-err", runId = "r-err", requestId = "req-err"),
        )
        withTimeout(2_000L) { started.await() }
        withTimeout(2_000L) {
            chain.closeAndJoin(10L)
            chain.awaitClosed()
        }
        assertEquals(0, chain.activePostToolJobCountForTest())
    }

    @Test
    fun onTurnFinishedHookFailureAndTimeoutTracesSurviveRestart() = runBlocking {
        val root = Files.createTempDirectory("late-finish-trace-").toFile()
        val storage = File(root, "store")
        val failingHook = object : RuntimeHook {
            override suspend fun onTurnFinished(result: TurnResult, context: HookContext) {
                throw IllegalStateException("secret=sk-finishsecret123")
            }
        }
        val slowHook = object : RuntimeHook {
            override suspend fun onTurnFinished(result: TurnResult, context: HookContext) {
                delay(5_000L)
            }
        }
        try {
            val runtime = AgentRuntimeBuilder.create()
                .storage(storage)
                .hook(failingHook, timeoutMillis = 500L, id = "finish-fail")
                .hook(slowHook, timeoutMillis = 60L, id = "finish-timeout")
                .model(simpleFinishModel())
                .build()
            try {
                val result = runtime.startThread(ThreadOptions(threadId = "t-late-fin"))
                    .run("hello", TurnOptions(turnId = "turn-late-fin"))
                assertEquals(TurnStatus.COMPLETED, result.status)
            } finally {
                runtime.closeAndJoin()
            }
            verifyLateFinishTracesAfterRestart(storage)
        } finally {
            root.deleteRecursively()
        }
    }

    private suspend fun verifyLateFinishTracesAfterRestart(storage: File) {
        AgentRuntimeBuilder.create().storage(storage).model(simpleFinishModel()).build().use { reopened ->
            assertLateEvents(reopened, "t-late-fin", "turn-late-fin", "turn_finished")
            val events = reopened.diagnostics.getRuntimeTraceEvents("t-late-fin", "turn-late-fin")
                .filter { it.eventName == HOOK_OBSERVATION_EVENT_NAME && it.details["phase"] == "turn_finished" }
            val failEv = events.firstOrNull { it.details["hookId"] == "finish-fail" }
            val timeoutEv = events.firstOrNull { it.details["hookId"] == "finish-timeout" }
            assertNotNull("Failed onTurnFinished trace must survive restart", failEv)
            assertNotNull("Timed-out onTurnFinished trace must survive restart", timeoutEv)
            assertEquals("FAILED", failEv!!.details["status"])
            assertEquals("IllegalStateException", failEv.details["errorType"])
            assertFalse(failEv.details.toString().contains("sk-finishsecret123"))
            assertEquals("TIMED_OUT", timeoutEv!!.details["status"])
            assertEquals("TimeoutCancellationException", timeoutEv.details["errorType"])
        }
    }

    @Test
    fun delayedPostToolHookFailureAfterTurnFinishedSurvivesRestart() = runBlocking {
        val root = Files.createTempDirectory("late-post-trace-").toFile()
        val workspace = File(root, "ws").apply { mkdirs() }
        val storage = File(root, "store")
        val firstEntered = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val allowFail = CompletableDeferred<Unit>()
        val delayedHook1 = delayedFailingPostHook(firstEntered, allowFail, 0L, IOException("post-turn failure 1"))
        val delayedHook2 = delayedFailingPostHook(secondEntered, allowFail, 40L, IllegalStateException("post-turn failure 2"))
        try {
            val runtime = AgentRuntimeBuilder.create()
                .storage(storage)
                .workspaceRoot(workspace)
                .toolProvider(simpleEchoProvider())
                .hookDrainTimeoutMillis(2_000L)
                .hook(delayedHook1, matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")), id = "late-post-1")
                .hook(delayedHook2, matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")), id = "late-post-2")
                .model(echoThenFinishModel(firstEntered, secondEntered))
                .build()
            try {
                val thread = runtime.startThread(ThreadOptions(threadId = "t-late-post"))
                val result = thread.run("echo", TurnOptions(turnId = "turn-late-post"))
                assertEquals(TurnStatus.COMPLETED, result.status)
                thread.record(RecordedTurn("later", "unrelated", "host", turnId = "another-turn"))
                allowFail.complete(Unit)
            } finally {
                runtime.closeAndJoin()
            }
            verifyLatePostTraceAfterRestart(storage, workspace)
        } finally {
            root.deleteRecursively()
        }
    }

    private suspend fun assertLateEvents(runtime: AgentRuntime, thread: String, turn: String, phase: String) {
        val diagnostics = runtime.diagnostics
        val all = diagnostics.querySessionEvents(SessionEventQuery(thread)).filter { it.turnId == turn }
        val end = all.single { it.type == SessionEventType.RUN_FINISHED }
        val late = all.filter { it.seq > end.seq && it.type == SessionEventType.DIAG }
        val phases = late.mapNotNull {
            val body = (it.payload as SessionEventPayload.Diagnostic).body as SessionJson.Object
            val details = body.values["details"] as? SessionJson.Object
            details?.values?.get("phase")
        }
        assertEquals(2, phases.count { it == SessionJson.Text(phase) })
        val span = checkNotNull(end.spanId)
        assertEquals(all, diagnostics.replaySessionEvents(thread, turn))
        for (query in listOf(
            SessionEventQuery(thread, turnId = turn),
            SessionEventQuery(thread, spanId = span),
            SessionEventQuery(thread, turnId = turn, spanId = span),
        )) {
            assertEquals(all, diagnostics.querySessionEvents(query))
            val page = query.copy(types = setOf(SessionEventType.DIAG), afterSeq = end.seq, limit = 1)
            assertEquals(late.take(1), diagnostics.querySessionEvents(page))
            assertEquals(late.drop(1).take(1), diagnostics.querySessionEvents(page.copy(afterSeq = late.first().seq)))
        }
    }

    private fun delayedFailingPostHook(
        entered: CompletableDeferred<Unit>,
        allowFail: CompletableDeferred<Unit>,
        extraDelayMs: Long,
        failure: Throwable,
    ): RuntimeHook = object : RuntimeHook {
        override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
            entered.complete(Unit)
            allowFail.await()
            if (extraDelayMs > 0L) delay(extraDelayMs)
            throw failure
        }
    }

    private suspend fun verifyLatePostTraceAfterRestart(storage: File, workspace: File) {
        AgentRuntimeBuilder.create().storage(storage).workspaceRoot(workspace).model(simpleFinishModel()).build().use { reopened ->
            assertLateEvents(reopened, "t-late-post", "turn-late-post", "post_tool_use")
            val events = reopened.diagnostics.getRuntimeTraceEvents("t-late-post", "turn-late-post")
                .filter { it.eventName == HOOK_OBSERVATION_EVENT_NAME && it.details["phase"] == "post_tool_use" }
            val ev1 = events.firstOrNull { it.details["hookId"] == "late-post-1" }
            val ev2 = events.firstOrNull { it.details["hookId"] == "late-post-2" }
            assertNotNull("First delayed post-tool failure trace must survive restart", ev1)
            assertNotNull("Second delayed post-tool failure trace during drain must survive restart", ev2)
            assertEquals("FAILED", ev1!!.details["status"])
            assertEquals("IOException", ev1.details["errorType"])
            assertEquals("FAILED", ev2!!.details["status"])
            assertEquals("IllegalStateException", ev2.details["errorType"])
        }
    }

    @Test
    fun runStreamedSnapshotsImageBytesSynchronouslyOnCollectWithoutSchedulingGap() = runBlocking {
        val turn1Entered = CompletableDeferred<Unit>()
        val releaseTurn1 = CompletableDeferred<Unit>()
        val captured = mutableListOf<ByteArray>()
        val model = gatedCaptureModel(turn1Entered, releaseTurn1, captured)
        val original = byteArrayOf(1, 2, 3, 4, 5, 6)
        val mutable = original.copyOf()
        threadBuilder(model).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "t-sync-snap"))
            val first = async { thread.run("first", TurnOptions(turnId = "t1")) }
            turn1Entered.await()

            val flow = thread.runStreamed(
                TurnInput.of(InputPart.Text("img"), InputPart.Image(mutable, "image/png")),
                TurnOptions(turnId = "t2"),
            )
            // Start collecting synchronously up to the first suspension point and immediately mutate with zero delay.
            val second = async(start = CoroutineStart.UNDISPATCHED) { flow.toList() }
            mutable.fill(42)
            assertTrue(runCatching { flow.toList() }.exceptionOrNull() is IllegalStateException)
            releaseTurn1.complete(Unit)

            assertEquals(TurnStatus.COMPLETED, first.await().status)
            val result2 = second.await().filterIsInstance<ThreadEvent.TurnCompleted>().single().result
            assertEquals(TurnStatus.COMPLETED, result2.status)
            assertArrayEquals(original, captured.single())
            val stored = result2.items.filterIsInstance<ThreadItem.UserMessage>().single()
                .input.filterIsInstance<InputPart.Image>().single()
            assertArrayEquals(original, stored.bytes)
        }
    }

    private fun simpleFinishModel(): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            emit(ModelEvent.ToolCall("f1", "finish", """{"response":"ok"}"""))
            emit(ModelEvent.Completed)
        }
    }

    private fun simpleEchoProvider(): McpClientProvider = object : McpClientProvider {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        override val serverId: String = "default"
        override suspend fun listTools(): List<ToolDescriptor> = listOf(
            ToolDescriptor("echo", "Echo", """{"type":"object","properties":{"v":{"type":"string"}}}"""),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
            ToolCallResult(success = true, resultJson = """{"ok":true}""")
    }

    private fun echoThenFinishModel(vararg hooksEntered: CompletableDeferred<Unit>): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        private val round = AtomicInteger(0)
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            when (round.getAndIncrement()) {
                0 -> emit(ModelEvent.ToolCall("s1", "read_file", """{"path":"/mcp/tools/${qualifiedMcpTool("echo")}/schema.json"}"""))
                1 -> emit(ModelEvent.ToolCall("c1", qualifiedMcpTool("echo"), """{"v":"x"}"""))
                else -> {
                    withTimeout(5_000L) { hooksEntered.forEach { it.await() } }
                    emit(ModelEvent.ToolCall("f1", "finish", """{"response":"done"}"""))
                }
            }
            emit(ModelEvent.Completed)
        }
    }

    private fun gatedCaptureModel(
        turn1Entered: CompletableDeferred<Unit>,
        releaseTurn1: CompletableDeferred<Unit>,
        captured: MutableList<ByteArray>,
    ): ModelClient = object : ModelClient {
        private val calls = AtomicInteger(0)
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun supportsImageInput(model: ModelRef?) = true
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            if (calls.incrementAndGet() == 1) {
                turn1Entered.complete(Unit)
                releaseTurn1.await()
                emit(ModelEvent.TextDelta("first"))
            } else {
                captured += request.messages.last { it.role == "user" }.images.single().bytes.copyOf()
                emit(ModelEvent.TextDelta("second"))
            }
            emit(ModelEvent.Completed)
        }
    }
}
