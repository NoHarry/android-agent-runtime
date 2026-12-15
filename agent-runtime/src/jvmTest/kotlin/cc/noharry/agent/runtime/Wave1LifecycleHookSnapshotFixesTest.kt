@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.InputPart
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.run.HOOK_OBSERVATION_EVENT_NAME
import cc.noharry.agent.runtime.run.RuntimeHookChain
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.RuntimeHookRegistration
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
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
                val result = runtime.startThread(ThreadOptions(threadId = "t-late-post"))
                    .run("echo", TurnOptions(turnId = "turn-late-post"))
                assertEquals(TurnStatus.COMPLETED, result.status)
                allowFail.complete(Unit)
            } finally {
                runtime.closeAndJoin()
            }
            verifyLatePostTraceAfterRestart(storage, workspace)
        } finally {
            root.deleteRecursively()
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
