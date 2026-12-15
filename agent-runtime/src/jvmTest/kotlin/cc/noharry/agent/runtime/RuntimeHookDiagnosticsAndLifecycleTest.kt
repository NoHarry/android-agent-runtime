@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.run.HOOK_OBSERVATION_EVENT_NAME
import cc.noharry.agent.runtime.run.HookObservationPhase
import cc.noharry.agent.runtime.run.HookObservationRecord
import cc.noharry.agent.runtime.run.HookObservationStatus
import cc.noharry.agent.runtime.run.RuntimeHookChain
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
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
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeTraceEvent
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeHookDiagnosticsAndLifecycleTest {
    @Test
    fun postToolHookExceptionDoesNotFailTurnAndPersistsRedactedDiagnostic() = runBlocking {
        val root = Files.createTempDirectory("hook-diag-err-").toFile()
        val workspace = File(root, "ws").apply { mkdirs() }
        val storage = File(root, "store")
        val hookEntered = CompletableDeferred<Unit>()
        lateinit var runtime: AgentRuntime
        val hook = object : RuntimeHook {
            override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                hookEntered.complete(Unit)
                throw IllegalStateException("secret=sk-posthook123 rawArg=sensitive-payload")
            }
        }
        try {
            runtime = AgentRuntimeBuilder.create()
                .storage(storage)
                .workspaceRoot(workspace)
                .toolProvider(secretEchoProvider())
                .hook(hook, matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")), id = "audit-post-hook")
                .model(
                    gatedEchoThenFinishModel(hookEntered, "call-post-err") {
                        awaitHookTrace(runtime, "t-err", "turn-err") { ev ->
                            ev.details["hookId"] == "audit-post-hook" && ev.details["status"] == "FAILED"
                        }
                    },
                )
                .build()
            runtime.use {
                val result = it.startThread(ThreadOptions(threadId = "t-err"))
                    .run("echo", TurnOptions(turnId = "turn-err"))
                assertEquals(TurnStatus.COMPLETED, result.status)
                val event = awaitHookTrace(it, "t-err", "turn-err") { ev ->
                    ev.details["hookId"] == "audit-post-hook" && ev.details["phase"] == "post_tool_use"
                }
                assertRedactedFailureDetails(event, "audit-post-hook", "call-post-err", "IllegalStateException")
            }
            verifyPersistedFailureTrace(storage, workspace)
        } finally {
            root.deleteRecursively()
        }
    }

    private suspend fun verifyPersistedFailureTrace(storage: File, workspace: File) {
        val reopened = AgentRuntimeBuilder.create()
            .storage(storage)
            .workspaceRoot(workspace)
            .model(finishOnlyModel())
            .build()
        reopened.use {
            val persisted = it.diagnostics.getRuntimeTraceEvents("t-err", "turn-err")
                .firstOrNull { ev -> ev.eventName == HOOK_OBSERVATION_EVENT_NAME }
            assertNotNull("Hook trace diagnostic must persist via DiagKind.TRACE", persisted)
            assertRedactedFailureDetails(persisted!!, "audit-post-hook", "call-post-err", "IllegalStateException")
        }
    }

    @Test
    fun defaultHookIdsAreDeterministicAndSecretsInHookIdsAreRedacted() = runBlocking {
        val workspace = Files.createTempDirectory("hook-diag-ids-").toFile()
        val firstFailed = CompletableDeferred<Unit>()
        val secondFailed = CompletableDeferred<Unit>()
        val noopHook = object : RuntimeHook {}
        val defaultIdThrowing = throwingPostHook(firstFailed, IllegalArgumentException("bad"))
        val secretIdThrowing = throwingPostHook(secondFailed, IOException("io"))
        try {
            val runtime = AgentRuntimeBuilder.create()
                .inMemory()
                .workspaceRoot(workspace)
                .toolProvider(secretEchoProvider())
                .nowEpochMillis { 42_000L }
                .hook(noopHook, matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")))
                .hook(defaultIdThrowing, matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")))
                .hook(
                    secretIdThrowing,
                    matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")),
                    id = "obs token=sk-idtest1234",
                )
                .model(gatedEchoThenFinishModel(secondFailed, "call-multi"))
                .build()
            runtime.use {
                val result = it.startThread(ThreadOptions(threadId = "t-ids"))
                    .run("echo", TurnOptions(turnId = "turn-ids"))
                assertEquals(TurnStatus.COMPLETED, result.status)
                withTimeout(5_000L) { firstFailed.await(); secondFailed.await() }
                val defaultEv = awaitHookTrace(it, "t-ids", "turn-ids") { ev -> ev.details["hookId"] == "hook-1" }
                val redactedEv = awaitHookTrace(it, "t-ids", "turn-ids") { ev ->
                    ev.details["errorType"] == "IOException"
                }
                assertEquals("FAILED", defaultEv.details["status"])
                assertEquals("IllegalArgumentException", defaultEv.details["errorType"])
                assertFalse(redactedEv.details["hookId"].orEmpty().contains("sk-idtest1234"))
                assertTrue(redactedEv.details["hookId"].orEmpty().contains("[REDACTED_SECRET]"))
            }
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun postToolHookTimeoutIsBoundedDoesNotFailTurnAndRecordsTraceDiagnostic() = runBlocking {
        val workspace = Files.createTempDirectory("hook-diag-timeout-").toFile()
        val started = CompletableDeferred<Unit>()
        val slowHook = object : RuntimeHook {
            override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                started.complete(Unit)
                delay(10_000L)
            }
        }
        try {
            val runtime = AgentRuntimeBuilder.create()
                .inMemory()
                .workspaceRoot(workspace)
                .toolProvider(secretEchoProvider())
                .hook(
                    slowHook,
                    matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")),
                    timeoutMillis = 80L,
                    id = "slow-post-hook",
                )
                .model(gatedEchoThenFinishModel(started, "call-post-timeout"))
                .build()
            runtime.use {
                val startedNanos = System.nanoTime()
                val result = it.startThread(ThreadOptions(threadId = "t-timeout"))
                    .run("echo", TurnOptions(turnId = "turn-timeout"))
                val turnMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
                assertEquals(TurnStatus.COMPLETED, result.status)
                assertTrue("Slow post-tool hook must not block turn ($turnMs ms)", turnMs < 2_500L)
                val event = awaitHookTrace(it, "t-timeout", "turn-timeout") { ev ->
                    ev.details["hookId"] == "slow-post-hook" && ev.details["status"] == "TIMED_OUT"
                }
                assertEquals("post_tool_use", event.details["phase"])
                assertEquals("call-post-timeout", event.details["toolCallId"])
                assertEquals("TimeoutCancellationException", event.details["errorType"])
                assertTrue((event.details["durationMs"]?.toLongOrNull() ?: -1L) >= 40L)
            }
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun turnLifecycleHookFailureAndTimeoutRecordStructuredDiagnostics() = runBlocking {
        val lifecycleHook = object : RuntimeHook {
            override suspend fun onTurnStarted(context: HookContext) {
                throw IOException("token=sk-starttest12")
            }

            override suspend fun onTurnFinished(result: TurnResult, context: HookContext) {
                delay(5_000L)
            }
        }
        val runtime = AgentRuntimeBuilder.create()
            .inMemory()
            .hook(lifecycleHook, timeoutMillis = 60L, id = "lifecycle-hook")
            .model(finishOnlyModel())
            .build()
        runtime.use {
            val result = it.startThread(ThreadOptions(threadId = "t-life"))
                .run("hello", TurnOptions(turnId = "turn-life"))
            assertEquals(TurnStatus.COMPLETED, result.status)
            val events = it.diagnostics.getRuntimeTraceEvents("t-life", "turn-life")
                .filter { ev -> ev.eventName == HOOK_OBSERVATION_EVENT_NAME }
            val startEvent = events.first { ev -> ev.details["phase"] == "turn_started" }
            val finishEvent = events.first { ev -> ev.details["phase"] == "turn_finished" }
            assertEquals("lifecycle-hook", startEvent.details["hookId"])
            assertEquals("FAILED", startEvent.details["status"])
            assertEquals("IOException", startEvent.details["errorType"])
            assertFalse(startEvent.details.toString().contains("sk-starttest12"))
            assertEquals("lifecycle-hook", finishEvent.details["hookId"])
            assertEquals("TIMED_OUT", finishEvent.details["status"])
            assertEquals("TimeoutCancellationException", finishEvent.details["errorType"])
        }
    }

    @Test
    fun runtimeCloseDrainsFastInFlightPostToolHookToCompletion() = runBlocking {
        val workspace = Files.createTempDirectory("hook-drain-fast-").toFile()
        val started = CompletableDeferred<Unit>()
        val completed = AtomicBoolean(false)
        val fastHook = object : RuntimeHook {
            override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                started.complete(Unit)
                delay(120L)
                completed.set(true)
            }
        }
        try {
            val runtime = AgentRuntimeBuilder.create()
                .inMemory()
                .workspaceRoot(workspace)
                .toolProvider(secretEchoProvider())
                .hookDrainTimeoutMillis(1_500L)
                .hook(
                    fastHook,
                    matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")),
                    timeoutMillis = 2_000L,
                    id = "fast-drain-hook",
                )
                .model(gatedEchoThenFinishModel(started, "call-fast-drain"))
                .build() as DefaultThreadRuntime
            val result = runtime.startThread(ThreadOptions(threadId = "t-drain"))
                .run("echo", TurnOptions(turnId = "turn-drain"))
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertFalse("Hook should still be in-flight before close", completed.get())
            runtime.close()
            assertTrue("runtime.close() must drain fast in-flight post-tool hooks", completed.get())
            assertEquals(0, runtime.engine.hookChainForTest().activePostToolJobCountForTest())
            assertTrue(runtime.engine.hookChainForTest().isScopeCancelledForTest())
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun runtimeCloseAndCloseAndJoinCancelStuckPostToolHookWithinBound() = runBlocking {
        for (useSuspendClose in listOf(false, true)) {
            val workspace = Files.createTempDirectory("hook-drain-stuck-").toFile()
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val stuckGate = CompletableDeferred<Unit>()
            val stuckHook = object : RuntimeHook {
                override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                    started.complete(Unit)
                    try {
                        stuckGate.await()
                    } catch (ex: CancellationException) {
                        cancelled.complete(Unit)
                        throw ex
                    }
                }
            }
            try {
                val runtime = AgentRuntimeBuilder.create()
                    .inMemory()
                    .workspaceRoot(workspace)
                    .toolProvider(secretEchoProvider())
                    .hookDrainTimeoutMillis(150L)
                    .hook(
                        stuckHook,
                        matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")),
                        timeoutMillis = 30_000L,
                        id = "stuck-hook",
                    )
                    .model(gatedEchoThenFinishModel(started, "call-stuck"))
                    .build() as DefaultThreadRuntime
                val result = runtime.startThread(ThreadOptions(threadId = "t-stuck"))
                    .run("echo", TurnOptions(turnId = "turn-stuck"))
                assertEquals(TurnStatus.COMPLETED, result.status)
                val closeStart = System.nanoTime()
                if (useSuspendClose) runtime.closeAndJoin() else runtime.close()
                val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart)
                assertTrue("close must stay bounded (took ${closeMs}ms)", closeMs < 1_500L)
                withTimeout(1_000L) { cancelled.await() }
                assertEquals(0, runtime.engine.hookChainForTest().activePostToolJobCountForTest())
                assertTrue(runtime.engine.hookChainForTest().isScopeCancelledForTest())
            } finally {
                stuckGate.complete(Unit)
                workspace.deleteRecursively()
            }
        }
    }

    @Test
    fun postClosePostToolHooksDoNotRunAndRecordSkippedStale() = runBlocking {
        val invocations = AtomicInteger(0)
        val observations = CopyOnWriteArrayList<HookObservationRecord>()
        val chain = RuntimeHookChain(
            hooks = listOf(
                RuntimeHookRegistration(
                    hook = object : RuntimeHook {
                        override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                            invocations.incrementAndGet()
                        }
                    },
                    registrationId = "post-close-hook",
                ),
            ),
            observationSink = { observations += it },
        )
        chain.closeAndJoin()
        chain.postToolUse(
            call = ToolUse("echo", "{}", ToolSource.BACKEND, toolCallId = "call-after-close"),
            result = ToolUseResult(ok = true, resultJson = "{}"),
            context = HookContext(sessionId = "s-1", runId = "r-1", requestId = "req-1"),
        )
        assertEquals(0, invocations.get())
        assertEquals(1, observations.size)
        val skipped = observations.single()
        assertEquals(HookObservationStatus.SKIPPED_STALE, skipped.status)
        assertEquals(HookObservationPhase.POST_TOOL_USE, skipped.phase)
        assertEquals("post-close-hook", skipped.hookId)
        assertEquals("echo", skipped.toolName)
        assertEquals("call-after-close", skipped.toolCallId)
    }

    @Test
    fun staleThreadGenerationSkipsQueuedPostToolHookAndDeletionCancelsInFlight() = runBlocking {
        val dispatcher = ManualQueueDispatcher()
        val generation = AtomicLong(1L)
        val invocations = AtomicInteger(0)
        val observations = CopyOnWriteArrayList<HookObservationRecord>()
        val chain = RuntimeHookChain(
            hooks = listOf(
                RuntimeHookRegistration(
                    hook = object : RuntimeHook {
                        override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                            invocations.incrementAndGet()
                        }
                    },
                    registrationId = "gen-guard-hook",
                ),
            ),
            parentContext = dispatcher,
            observationSink = { observations += it },
            threadGenerationProvider = { generation.get() },
        )
        chain.postToolUse(
            call = ToolUse("echo", "{}", ToolSource.BACKEND, toolCallId = "call-stale-gen"),
            result = ToolUseResult(ok = true, resultJson = "{}"),
            context = HookContext(sessionId = "thread-1", runId = "run-1", requestId = "turn-1"),
        )
        generation.incrementAndGet()
        dispatcher.drainAll()
        assertEquals(0, invocations.get())
        assertEquals(1, observations.size)
        assertEquals(HookObservationStatus.SKIPPED_STALE, observations.single().status)
        assertEquals("call-stale-gen", observations.single().toolCallId)
        chain.closeAndJoin()
    }

    @Test
    fun deleteThreadCancelsInFlightPostToolHookForDeletedSession() = runBlocking {
        val workspace = Files.createTempDirectory("hook-delete-thread-").toFile()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val hook = object : RuntimeHook {
            override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                started.complete(Unit)
                try {
                    gate.await()
                } catch (ex: CancellationException) {
                    cancelled.complete(Unit)
                    throw ex
                }
            }
        }
        try {
            val runtime = AgentRuntimeBuilder.create()
                .inMemory()
                .workspaceRoot(workspace)
                .toolProvider(secretEchoProvider())
                .hook(
                    hook,
                    matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")),
                    timeoutMillis = 30_000L,
                    id = "delete-cancel-hook",
                )
                .model(gatedEchoThenFinishModel(started, "call-delete"))
                .build()
            runtime.use {
                val thread = it.startThread(ThreadOptions(threadId = "t-delete"))
                assertEquals(TurnStatus.COMPLETED, thread.run("echo", TurnOptions(turnId = "turn-del")).status)
                withTimeout(2_000L) { it.deleteThread("t-delete") }
                withTimeout(1_000L) { cancelled.await() }
            }
        } finally {
            gate.complete(Unit)
            workspace.deleteRecursively()
        }
    }

    @Test
    fun postToolHookCallingRuntimeCloseDoesNotDeadlock() = runBlocking {
        val workspace = Files.createTempDirectory("hook-self-close-").toFile()
        val closedFromHook = CompletableDeferred<Unit>()
        lateinit var runtime: AgentRuntime
        val selfClosingHook = object : RuntimeHook {
            override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                runtime.close()
                closedFromHook.complete(Unit)
            }
        }
        try {
            runtime = AgentRuntimeBuilder.create()
                .inMemory()
                .workspaceRoot(workspace)
                .toolProvider(secretEchoProvider())
                .hookDrainTimeoutMillis(5_000L)
                .hook(
                    selfClosingHook,
                    matcher = ToolMatcher.toolName(qualifiedMcpTool("echo")),
                    id = "self-close-hook",
                )
                .model(gatedEchoThenFinishModel(closedFromHook, "call-self-close"))
                .build()
            withTimeout(2_000L) {
                runtime.startThread(ThreadOptions(threadId = "t-self")).run("echo")
                closedFromHook.await()
            }
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun blankHookIdIsRejectedByBuilder() {
        val failure = runCatching {
            AgentRuntimeBuilder.create().hook(object : RuntimeHook {}, id = "   ")
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun completedPostToolHookReportsObservationWithoutSpammingRuntimeTrace() = runBlocking {
        val observations = CopyOnWriteArrayList<HookObservationRecord>()
        val completed = CompletableDeferred<Unit>()
        val chain = RuntimeHookChain(
            hooks = listOf(
                RuntimeHookRegistration(
                    hook = object : RuntimeHook {
                        override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                            completed.complete(Unit)
                        }
                    },
                    registrationId = "healthy-hook",
                ),
            ),
            observationSink = { observations += it },
        )
        chain.postToolUse(
            call = ToolUse("echo", "{}", ToolSource.BACKEND, toolCallId = "call-ok"),
            result = ToolUseResult(ok = true, resultJson = "{}"),
            context = HookContext(sessionId = "s-ok", runId = "r-ok", requestId = "req-ok"),
        )
        withTimeout(2_000L) { completed.await() }
        chain.closeAndJoin()
        val record = observations.single()
        assertEquals(HookObservationStatus.COMPLETED, record.status)
        assertEquals("healthy-hook", record.hookId)
        assertFalse(record.shouldRecordTrace())
        assertTrue(record.durationMs >= 0L)
    }

    private fun assertRedactedFailureDetails(
        event: RuntimeTraceEvent,
        expectedHookId: String,
        expectedToolCallId: String,
        expectedErrorType: String,
    ) {
        assertEquals(HOOK_OBSERVATION_EVENT_NAME, event.eventName)
        assertEquals(expectedHookId, event.details["hookId"])
        assertEquals("post_tool_use", event.details["phase"])
        assertEquals(qualifiedMcpTool("echo"), event.details["toolName"])
        assertEquals(expectedToolCallId, event.details["toolCallId"])
        assertEquals("FAILED", event.details["status"])
        assertEquals(expectedErrorType, event.details["errorType"])
        assertTrue((event.details["durationMs"]?.toLongOrNull() ?: -1L) >= 0L)
        val joined = event.details.entries.joinToString(" ") { "${it.key}=${it.value}" }
        listOf(
            "sk-posthook123",
            "sensitive-payload",
            "raw-arg-secret",
            "sk-argtest1234",
            "raw-output-secret",
            "sk-outtest1234",
        ).forEach { secret ->
            assertFalse("Hook trace leaked sensitive token $secret in $joined", joined.contains(secret))
        }
    }
}

private suspend fun awaitHookTrace(
    runtime: AgentRuntime,
    threadId: String,
    turnId: String,
    predicate: (RuntimeTraceEvent) -> Boolean,
): RuntimeTraceEvent = withTimeout(5_000L) {
    while (true) {
        val found = runtime.diagnostics.getRuntimeTraceEvents(threadId, turnId)
            .firstOrNull { it.eventName == HOOK_OBSERVATION_EVENT_NAME && predicate(it) }
        if (found != null) return@withTimeout found
        delay(15L)
    }
    error("Unreachable")
}

private fun throwingPostHook(signal: CompletableDeferred<Unit>, failure: Throwable): RuntimeHook =
    object : RuntimeHook {
        override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
            signal.complete(Unit)
            throw failure
        }
    }

private fun secretEchoProvider(): McpClientProvider = object : McpClientProvider {
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()
    override val serverId: String = "default"
    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = "echo",
            description = "Echo test tool",
            inputSchemaJson = """{"type":"object","properties":{"note":{"type":"string"}}}""",
        ),
    )

    override suspend fun callTool(
        toolName: String,
        argumentsJson: String,
        context: ToolCallContext,
    ): ToolCallResult = ToolCallResult(
        success = true,
        resultJson = """{"ok":true,"secret":"raw-output-secret-token=sk-outtest1234"}""",
    )
}

private fun gatedEchoThenFinishModel(
    waitBeforeFinish: CompletableDeferred<Unit>,
    callId: String,
    beforeFinish: (suspend () -> Unit)? = null,
): ModelClient = object : ModelClient {
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()
    private val round = AtomicInteger(0)

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        when (round.getAndIncrement()) {
            0 -> {
                emit(
                    ModelEvent.ToolCall(
                        "schema-echo",
                        "read_file",
                        """{"path":"/mcp/tools/${qualifiedMcpTool("echo")}/schema.json"}""",
                    ),
                )
                emit(ModelEvent.Completed)
            }
            1 -> {
                emit(
                    ModelEvent.ToolCall(
                        callId,
                        qualifiedMcpTool("echo"),
                        """{"note":"raw-arg-secret-token=sk-argtest1234"}""",
                    ),
                )
                emit(ModelEvent.Completed)
            }
            else -> {
                withTimeout(5_000L) { waitBeforeFinish.await() }
                beforeFinish?.invoke()
                emit(ModelEvent.ToolCall("finish-1", "finish", """{"response":"done"}"""))
                emit(ModelEvent.Completed)
            }
        }
    }
}

private class ManualQueueDispatcher : CoroutineDispatcher() {
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks.add(block)
    }

    fun drainAll() {
        while (true) {
            val next = tasks.poll() ?: break
            next.run()
        }
    }
}
