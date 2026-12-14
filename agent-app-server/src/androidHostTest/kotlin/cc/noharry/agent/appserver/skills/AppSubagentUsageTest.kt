@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.skills

import cc.noharry.agent.*
import cc.noharry.agent.appserver.protocol.TokenUsageState
import cc.noharry.agent.appserver.usage.toUsageDelta
import cc.noharry.agent.appserver.usage.plus
import cc.noharry.agent.runtime.SubagentSpec
import cc.noharry.agent.runtime.SubagentReport
import cc.noharry.agent.runtime.SubagentState
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppSubagentUsageTest {
    private val parents = CopyOnWriteArrayList<Pair<String, AgentRuntime>>()
    private val workspaces = CopyOnWriteArrayList<File>()

    @Before fun reset() = runBlocking { AppSubagents.forgetAndJoin() }

    @After fun clear() = runBlocking {
        AppSubagents.forgetAndJoin()
        parents.forEach { it.second.closeAndJoin() }
        workspaces.forEach { it.deleteRecursively() }
        Unit
    }

    @Test fun successfulAndFailedChildrenKeepTheLatestSnapshotOnce() = runBlocking {
        for (failed in listOf(false, true)) {
            val parent = UUID.randomUUID().toString()
            val last = Usage(inputTokens = 25, outputTokens = 4, reasoningTokens = 2, cacheReadTokens = 5)
            val terminal = if (failed) ThreadEvent.TurnFailed("run", TurnError("TEST_FAILED", "failed")) else
                ThreadEvent.TurnCompleted(TurnResult("run", TurnStatus.COMPLETED, "done", emptyList(), last))
            AppSubagents.rememberChildRuntime(parent) {
                runtime(flowOf(ThreadEvent.UsageUpdated("run", Usage(inputTokens = 10)), ThreadEvent.UsageUpdated("run", last), terminal))
            }
            launchTracked(spec(parent, "child"))
            val result = AppSubagents.usage(parent)
            assertEquals(25, result.inputTokens)
            assertEquals(31, result.totalTokens)
            assertEquals(5, result.cachedInputTokens)
            assertEquals(2, result.requestCount)
        }
    }

    @Test fun cancellationKeepsUsageAlreadyObservedAndClosesTheRuntime() = runBlocking {
        val parent = UUID.randomUUID().toString()
        val observed = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        AppSubagents.rememberChildRuntime(parent) {
            runtime(flow {
                emit(ThreadEvent.UsageUpdated("run", Usage(inputTokens = 10)))
                emit(ThreadEvent.UsageUpdated("run", Usage(inputTokens = 25)))
                observed.complete(Unit)
                awaitCancellation()
            }, closed)
        }
        val child = launch(Dispatchers.Default) { launchTracked(spec(parent, "child")) }
        withTimeout(TIMEOUT_MS) { observed.await() }
        child.cancelAndJoin()
        withTimeout(TIMEOUT_MS) { closed.await() }
        assertEquals(25, AppSubagents.usage(parent).inputTokens)
        assertEquals(2, AppSubagents.usage(parent).requestCount)
    }

    @Test fun concurrentChildrenAggregateOnlyIntoTheirOwnParent() = runBlocking {
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val ready = Channel<Unit>(3)
        val release = CompletableDeferred<Unit>()
        for (parent in listOf(first, second)) AppSubagents.rememberChildRuntime(parent) { child ->
            runtime(flow {
                emit(ThreadEvent.UsageUpdated("run", Usage(inputTokens = child.task.toInt())))
                ready.send(Unit)
                release.await()
            })
        }
        val children = listOf(spec(first, "a", "25"), spec(first, "b", "8"), spec(second, "c", "9")).map { child ->
            async(Dispatchers.Default) { launchTracked(child) }
        }
        withTimeout(TIMEOUT_MS) { repeat(3) { ready.receive() } }
        release.complete(Unit)
        children.awaitAll()
        assertEquals(33, AppSubagents.usage(first).inputTokens)
        assertEquals(2, AppSubagents.usage(first).requestCount)
        assertEquals(9, AppSubagents.usage(second).inputTokens)
    }

    @Test fun lateFinalizationDoesNotRecreateOrChangeAForgottenParent() = runBlocking {
        val parent = UUID.randomUUID().toString()
        val observed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        AppSubagents.rememberChildRuntime(parent) {
            runtime(flow {
                emit(ThreadEvent.UsageUpdated("run", Usage(inputTokens = 25)))
                observed.complete(Unit)
                release.await()
            })
        }
        val old = async(Dispatchers.Default) { launchTracked(spec(parent, "old")) }
        withTimeout(TIMEOUT_MS) { observed.await() }
        deleteParent(parent)
        assertEquals(TokenUsageState(), AppSubagents.usage(parent))
        AppSubagents.rememberChildRuntime(parent) { runtime(flowOf(ThreadEvent.UsageUpdated("run", Usage(inputTokens = 9)))) }
        launchTracked(spec(parent, "new"))
        release.complete(Unit)
        old.await()
        assertEquals(9, AppSubagents.usage(parent).inputTokens)
    }

    @Test fun terminalUsageFillsUnreportedTokensWithoutInventingAnotherUpdate() = runBlocking {
        for (initial in listOf(null, Usage(inputTokens = 8))) {
            val parent = UUID.randomUUID().toString()
            AppSubagents.rememberChildRuntime(parent) {
                runtime(flow {
                    initial?.let { emit(ThreadEvent.UsageUpdated("run", it)) }
                    emit(ThreadEvent.TurnCompleted(TurnResult("run", TurnStatus.COMPLETED, "done", emptyList(), Usage(inputTokens = 12))))
                })
            }
            launchTracked(spec(parent, "child"))
            assertEquals(12, AppSubagents.usage(parent).inputTokens)
            assertEquals(1, AppSubagents.usage(parent).requestCount)
        }
    }

    @Test fun forgettingWhileAChildBuildsDoesNotAttachItToTheNewSession() = runBlocking {
        val parent = UUID.randomUUID().toString()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        AppSubagents.rememberChildRuntime(parent) {
            entered.countDown()
            check(release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            runtime(flowOf(ThreadEvent.UsageUpdated("run", Usage(inputTokens = 25))))
        }
        val old = async(Dispatchers.Default) { launchTracked(spec(parent, "old")) }
        try {
            assertTrue(entered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            AppSubagents.forget(parent)
            AppSubagents.rememberChildRuntime(parent) { runtime(flowOf(ThreadEvent.UsageUpdated("run", Usage(inputTokens = 9)))) }
            launchTracked(spec(parent, "new"))
        } finally { release.countDown() }
        old.await()
        assertEquals(9, AppSubagents.usage(parent).inputTokens)
    }

    @Test fun aQueuedReportCollectedByWaitAgentIsDroppedBeforeDelivery() = runBlocking {
        val parent = UUID.randomUUID().toString()
        AppSubagents.rememberChildRuntime(parent) {
            runtime(flowOf(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "done", emptyList()))))
        }
        launchTracked(spec(parent, "child"))
        val report = SubagentReport(parent, AppSubagents.instance.snapshot(parent).map { it.status })
        assertNotNull(AppSubagents.pendingReport(report))
        val calls = AtomicInteger()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest) = flow {
                if (calls.getAndIncrement() == 0) emit(ModelEvent.ToolCall("wait", "wait_agent", """{"timeout_seconds":0}"""))
                else emit(ModelEvent.ToolCall("finish", "finish", """{"response":"collected","outcome":"success"}"""))
                emit(ModelEvent.Completed)
            }
        }
        assertEquals(TurnStatus.COMPLETED, parentRuntime(parent, model).resumeThread(parent).run("collect").status)
        assertNull(AppSubagents.pendingReport(report))
        assertFalse(AppSubagents.hasUnfinished(parent))
    }

    @Test fun aReportIsAcknowledgedOnlyAfterItsStableTurnStarts() = runBlocking {
        val parent = UUID.randomUUID().toString()
        AppSubagents.rememberChildRuntime(parent) {
            runtime(flowOf(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "done", emptyList()))))
        }
        launchTracked(spec(parent, "child"))
        val report = SubagentReport(parent, AppSubagents.instance.snapshot(parent).map { it.status })
        assertNotNull(AppSubagents.pendingReport(report))
        val turnId = AppSubagents.instance.reportTurnId(report)
        assertTrue(runCatching { AppSubagents.reportTurnStarted(turnId) }.exceptionOrNull() is IllegalStateException)
        assertTrue(AppSubagents.hasUnfinished(parent))
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest) = flow {
                emit(ModelEvent.ToolCall("finish", "finish", """{"response":"reported","outcome":"success"}"""))
                emit(ModelEvent.Completed)
            }
        }
        parentRuntime(parent, model).resumeThread(parent).run("report", TurnOptions(turnId = turnId))
        AppSubagents.reportTurnStarted(turnId)
        AppSubagents.reportTurnStarted(turnId)
        assertFalse(AppSubagents.hasUnfinished(parent))
        assertNull(AppSubagents.pendingReport(report))
    }

    @Test fun reportHeadlinesUseTheCredentialViewWhileModelInputKeepsTheOriginalLabel() = runBlocking {
        val parent = UUID.randomUUID().toString()
        val label = """{"password":{"value":"headline-demo"}}"""
        AppSubagents.rememberChildRuntime(parent) {
            runtime(flowOf(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "done", emptyList()))))
        }
        launchTracked(spec(parent, label))
        val host = AppSubagents.instance.snapshot(parent).single().status
        val report = SubagentReport(parent, listOf(host.copy(label = label)))
        val turn = AppSubagents.reportTurn(report)
        assertFalse(turn.display, turn.display.contains("headline-demo"))
        assertTrue(turn.model, turn.model.contains("headline-demo"))
    }

    @Test fun cancellingAParentDiscardsAnAlreadyQueuedStallReport() = runBlocking {
        val parent = UUID.randomUUID().toString()
        val observed = CompletableDeferred<Unit>()
        AppSubagents.rememberChildRuntime(parent) {
            runtime(flow {
                emit(ThreadEvent.UsageUpdated("child", Usage(inputTokens = 3)))
                observed.complete(Unit)
                awaitCancellation()
            })
        }
        val running = async(Dispatchers.Default) { launchTracked(spec(parent, "child")) }
        withTimeout(TIMEOUT_MS) { observed.await() }
        val status = AppSubagents.instance.snapshot(parent).single().status.copy(state = SubagentState.STALLED)
        val queued = SubagentReport(parent, listOf(status))
        assertNotNull(AppSubagents.pendingReport(queued))
        AppSubagents.instance.cancelSession(parent)
        withTimeout(TIMEOUT_MS) { running.await() }
        assertNull(AppSubagents.pendingReport(queued))
        assertFalse(AppSubagents.hasUnfinished(parent))
    }

    @Test fun deliveredChildrenRestoreTheirBoardUsageAndDeliveryTimeWithoutANewTurn() = runBlocking(Dispatchers.IO) {
        val parentId = "restored-parent"
        val storage = Files.createTempDirectory("app-subagent-cold-").toFile().also { workspaces += it }
        val source = cc.noharry.agent.runtime.Subagents(launcher = { flow {
            emit(ThreadEvent.UsageUpdated("child", Usage(17, 4)))
            emit(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "child answer", emptyList())))
        } })
        val calls = AtomicInteger()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest) = flow {
                if (calls.getAndIncrement() == 0) emit(ModelEvent.ToolCall("spawn", "spawn_agent", """{"task":"work"}"""))
                else emit(ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""))
                emit(ModelEvent.Completed)
            }
        }
        val original = AgentRuntimeBuilder.create().workspaceRoot(File(storage, "workspace")).model(model).storage(storage).subagents(source).build()
        try {
            val parent = original.startThread(ThreadOptions(threadId = parentId))
            val outcome = parent.run("delegate")
            assertEquals(outcome.toString(), TurnStatus.COMPLETED, outcome.status)
            assertFalse(outcome.toString(), source.snapshot(parentId).isEmpty())
            withTimeout(TIMEOUT_MS) { while (!source.snapshot(parentId).single().status.state.finished) delay(10) }
            val report = SubagentReport(parentId, source.snapshot(parentId).map { it.status })
            val turn = source.reportTurnId(report)
            assertEquals(TurnStatus.COMPLETED, parent.run("report", TurnOptions(turnId = turn)).status)
            source.reportDelivered(report, turn)
        } finally { source.closeAndJoin(); original.closeAndJoin() }
        val reopened = AgentRuntimeBuilder.create().workspaceRoot(File(storage, "workspace")).model(model).storage(storage).subagents(AppSubagents.instance).build()
        try {
            AppSubagents.attachAndRefresh(reopened)
            assertEquals(SubagentState.COMPLETED, AppSubagents.board.value[parentId]!!.single().state)
            assertEquals(17, AppSubagents.usage(parentId).inputTokens)
            assertEquals(4, AppSubagents.usage(parentId).outputTokens)
            assertEquals(1, AppSubagents.usage(parentId).requestCount)
            assertFalse(AppSubagents.hasUnfinished(parentId))
            assertTrue(AppSubagents.deliveries.value.values.single() > 0)
        } finally { reopened.closeAndJoin() }
    }

    private fun spec(parent: String, id: String, task: String = "task") =
        SubagentSpec(id, "$parent-$id", parent, "parent-run", id, task, 1, null, false)

    /** Use the real spawn boundary so P9 and the child's log, rather than an event accumulator, own the usage. */
    private suspend fun launchTracked(spec: SubagentSpec) {
        val source = AppSubagents.instance
        val calls = AtomicInteger()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest) = flow {
                if (calls.getAndIncrement() == 0) {
                    val arguments = buildJsonObject { put("task", spec.task); put("label", spec.label) }.toString()
                    emit(ModelEvent.ToolCall("spawn", "spawn_agent", arguments))
                } else emit(ModelEvent.ToolCall("finish", "finish", """{"response":"dispatched","outcome":"success"}"""))
                emit(ModelEvent.Completed)
            }
        }
        val runtime = parentRuntime(spec.parentSessionId, model)
        try {
            val result = runtime.resumeThread(spec.parentSessionId).run("delegate", TurnOptions(turnId = UUID.randomUUID().toString()))
            if (result.status != TurnStatus.COMPLETED) {
                // The generation test may delete this real parent while its child is already emitting.
                assertEquals("THREAD_DELETED", result.error?.code)
                return
            }
            withTimeout(TIMEOUT_MS) {
                while (true) {
                    val child = source.snapshot(spec.parentSessionId).firstOrNull { it.status.label == spec.label }
                    if (child == null || child.status.state.finished) break
                    delay(10)
                }
            }
        } finally {
            if (!currentCoroutineContext().isActive) source.cancelSession(spec.parentSessionId)
        }
        if (source === AppSubagents.instance) AppSubagents.refresh(spec.parentSessionId)
    }

    private fun parentRuntime(parent: String, model: ModelClient): AgentRuntime {
        val workspace = Files.createTempDirectory("app-subagent-usage-").toFile().also { workspaces += it }
        return AgentRuntimeBuilder.create().inMemory().workspaceRoot(workspace).model(model).subagents(AppSubagents.instance).build()
            .also { parents += parent to it }
    }

    private suspend fun deleteParent(parent: String) {
        parents.first { it.first == parent }.second.deleteThread(parent)
        AppSubagents.forget(parent)
    }

    private fun runtime(events: Flow<ThreadEvent>, closed: CompletableDeferred<Unit>? = null): AgentRuntime {
        val delegate = AgentRuntime.builder().inMemory().model(UnusedModel()).build()
        return object : AgentRuntime by delegate {
            override fun resumeThread(threadId: String, options: ThreadOptions): AgentThread {
                val thread = delegate.resumeThread(threadId, options)
                return object : AgentThread by thread {
                    override fun runStreamed(input: TurnInput, options: TurnOptions): Flow<ThreadEvent> = events
                    override fun runStreamed(text: String, options: TurnOptions): Flow<ThreadEvent> = events
                }
            }
            override fun close() { delegate.close(); closed?.complete(Unit) }
            override suspend fun closeAndJoin() = withContext(NonCancellable) {
                close()
                delegate.closeAndJoin()
            }
        }
    }
}

private class UnusedModel : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
    override fun complete(request: ModelRequest): Nothing = error("The child test supplies its event stream.")
}

private const val TIMEOUT_MS = 5_000L

/** P9's independent snapshot oracle; the production conversation board reads P6. */
private fun AppSubagents.usage(parent: String): TokenUsageState = instance.snapshot(parent).fold(TokenUsageState()) { sum, child ->
    val delta = child.usage.toUsageDelta()
    sum.plus(delta).copy(requestCount = sum.requestCount + child.requests)
}
