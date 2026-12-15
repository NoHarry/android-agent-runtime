@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import org.junit.Assert.*
import org.junit.Test

class ThreadPreemptionAndHandlesTest {
    @Test fun cancelAndReplaceWhenPerThreadQueueFullDoesNotKillActiveTurn() = runBlocking {
        val model = GatedThreadModel()
        limitedThreadBuilder(model, perThread = 1, total = 3).build().use { runtime ->
            val thread = runtime.startThread()
            val first = async { thread.run("first") }
            model.entered.receive()
            val queued = async { thread.run("queued") }
            runtime.awaitQueued(1)
            val rejected = withTimeout(2_000) {
                thread.run("overflow", TurnOptions(onConflict = SessionRunConflictPolicy.CANCEL_AND_REPLACE))
            }
            assertEquals(TurnErrorCodes.SESSION_QUEUE_FULL, rejected.error?.code)
            assertTrue(rejected.error?.recoverable == true)
            assertEquals(ThreadStatus.RUNNING, thread.status())
            assertFalse(first.isCompleted)
            model.release.send(Unit)
            assertEquals(TurnStatus.COMPLETED, first.await().status)
            model.entered.receive()
            model.release.send(Unit)
            assertEquals(TurnStatus.COMPLETED, queued.await().status)
        }
    }

    @Test fun cancelAndReplaceWhenGlobalQueueFullDoesNotKillActiveTurn() = runBlocking {
        val model = GatedThreadModel()
        limitedThreadBuilder(model, perThread = 2, total = 1).build().use { runtime ->
            val a = runtime.startThread()
            val b = runtime.startThread()
            val first = async { a.run("first") }
            model.entered.receive()
            val otherQueued = async { b.run("other") }
            runtime.awaitQueued(1)
            val rejected = withTimeout(2_000) {
                a.run("overflow", TurnOptions(onConflict = SessionRunConflictPolicy.CANCEL_AND_REPLACE))
            }
            assertEquals(TurnErrorCodes.RUNTIME_BUSY, rejected.error?.code)
            assertFalse(first.isCompleted)
            model.release.send(Unit)
            assertEquals(TurnStatus.COMPLETED, first.await().status)
            model.entered.receive()
            model.release.send(Unit)
            assertEquals(TurnStatus.COMPLETED, otherQueued.await().status)
        }
    }

    @Test fun replaceLatestSupersedesQueuedTurnsAndInterruptsActiveTurn() = runBlocking {
        val model = GatedThreadModel()
        limitedThreadBuilder(model, perThread = 2, total = 3).build().use { runtime ->
            val thread = runtime.startThread()
            val a = async { thread.run("turn-a", TurnOptions(turnId = "turn-a")) }
            model.entered.receive()
            val b1 = async { thread.run("turn-b1", TurnOptions(turnId = "turn-b1")) }
            runtime.awaitQueued(1)
            val b2 = async { thread.run("turn-b2", TurnOptions(turnId = "turn-b2")) }
            runtime.awaitQueued(2)
            val c = async {
                thread.run("turn-c", TurnOptions(turnId = "turn-c", onConflict = SessionRunConflictPolicy.REPLACE_LATEST))
            }
            val b1Result = withTimeout(2_000) { b1.await() }
            val b2Result = withTimeout(2_000) { b2.await() }
            assertEquals(TurnStatus.FAILED, b1Result.status)
            assertEquals(TurnErrorCodes.TURN_SUPERSEDED, b1Result.error?.code)
            assertFalse(b1Result.error?.recoverable ?: true)
            assertEquals(TurnStatus.FAILED, b2Result.status)
            assertEquals(TurnErrorCodes.TURN_SUPERSEDED, b2Result.error?.code)
            assertFalse(b2Result.error?.recoverable ?: true)
            assertEquals(TurnStatus.INTERRUPTED, withTimeout(2_000) { a.await() }.status)
            model.entered.receive()
            model.release.send(Unit)
            assertEquals(TurnStatus.COMPLETED, withTimeout(2_000) { c.await() }.status)
            assertEquals(listOf("turn-a", "turn-c"), model.requests.map { it.messages.last { m -> m.role == "user" }.content })
        }
    }

    @Test fun replaceLatestWhenGlobalQueueFullOnOtherThreadsDoesNotKillActive() = runBlocking {
        val model = GatedThreadModel()
        limitedThreadBuilder(model, perThread = 2, total = 2).build().use { runtime ->
            val t1 = runtime.startThread()
            val t2 = runtime.startThread()
            val t3 = runtime.startThread()
            val a = async { t1.run("a") }
            model.entered.receive()
            val q2 = async { t2.run("q2") }
            val q3 = async { t3.run("q3") }
            runtime.awaitQueued(2)
            val rejected = withTimeout(2_000) {
                t1.run("c", TurnOptions(onConflict = SessionRunConflictPolicy.REPLACE_LATEST))
            }
            assertEquals(TurnErrorCodes.RUNTIME_BUSY, rejected.error?.code)
            assertFalse(a.isCompleted)
            assertFalse(q2.isCompleted)
            assertFalse(q3.isCompleted)
            model.release.send(Unit)
            assertEquals(TurnStatus.COMPLETED, a.await().status)
            repeat(2) { model.entered.receive(); model.release.send(Unit) }
            assertEquals(TurnStatus.COMPLETED, q2.await().status)
            assertEquals(TurnStatus.COMPLETED, q3.await().status)
        }
    }

    @Test fun replaceLatestWhenGlobalQueueRemainsFullAfterEvictableDoesNotEvictOrKill() = runBlocking {
        val root = threadRoot()
        val model = GatedThreadModel()
        limitedThreadBuilder(model, root, perThread = 2, total = 3).build().use { r1 ->
            val t1 = r1.startThread(ThreadOptions(threadId = "shared-t1"))
            val t2 = r1.startThread()
            val t3 = r1.startThread()
            val a = async { t1.run("a") }
            model.entered.receive()
            val b = async { t1.run("b") }
            val x1 = async { t2.run("x1") }
            val x2 = async { t3.run("x2") }
            r1.awaitQueued(3)
            val r2 = limitedThreadBuilder(model, root, perThread = 2, total = 2).build()
            try {
                val rejected = withTimeout(2_000) {
                    r2.resumeThread("shared-t1").run("c", TurnOptions(onConflict = SessionRunConflictPolicy.REPLACE_LATEST))
                }
                assertEquals(TurnErrorCodes.RUNTIME_BUSY, rejected.error?.code)
                assertFalse(a.isCompleted)
                assertFalse(b.isCompleted)
                model.release.send(Unit)
                assertEquals(TurnStatus.COMPLETED, a.await().status)
                repeat(3) { model.entered.receive(); model.release.send(Unit) }
                assertEquals(TurnStatus.COMPLETED, b.await().status)
                assertEquals(TurnStatus.COMPLETED, x1.await().status)
                assertEquals(TurnStatus.COMPLETED, x2.await().status)
            } finally { r2.close() }
        }
    }

    @Test fun turnHandleOnTurnStartedAndTargetedInterruptIgnoreStaleHandles() = runBlocking {
        val model = GatedThreadModel()
        limitedThreadBuilder(model).build().use { runtime ->
            val thread = runtime.startThread()
            assertNull(thread.activeTurnHandle())
            val firstHandle = CompletableDeferred<TurnHandle>()
            val first = async {
                thread.runStreamed("first", TurnOptions(turnId = "t1")).collect { event ->
                    if (event is ThreadEvent.TurnStarted) firstHandle.complete(checkNotNull(event.handle))
                }
            }
            model.entered.receive()
            val h1 = withTimeout(2_000) { firstHandle.await() }
            assertEquals(h1, thread.activeTurnHandle())
            assertEquals(thread.id, h1.threadId)
            assertEquals("t1", h1.turnId)
            assertEquals(thread.generation, h1.generation)
            assertFalse(thread.interrupt(h1.copy(turnId = "wrong")))
            assertFalse(thread.interrupt(h1.copy(executionId = "wrong")))
            assertFalse(thread.interrupt(h1.copy(generation = h1.generation + 1)))
            assertTrue(thread.interrupt(h1))
            withTimeout(2_000) { first.await() }
            assertNull(thread.activeTurnHandle())

            val second = async { thread.run("second", TurnOptions(turnId = "t2")) }
            model.entered.receive()
            val h2 = checkNotNull(thread.activeTurnHandle())
            assertNotEquals(h1.executionId, h2.executionId)
            assertFalse(thread.interrupt(h1))
            assertFalse(second.isCompleted)
            model.release.send(Unit)
            assertEquals(TurnStatus.COMPLETED, second.await().status)
        }
    }

    @Test fun cancelAndJoinAwaitsFinalizationAndAllowsImmediateFollowUp() = runBlocking {
        val model = GatedThreadModel()
        limitedThreadBuilder(model).build().use { runtime ->
            val thread = runtime.startThread()
            assertFalse(thread.cancelAndJoin())
            val running = async { thread.run("long-running", TurnOptions(turnId = "t-cancel")) }
            model.entered.receive()
            val handle = checkNotNull(thread.activeTurnHandle())
            assertFalse(thread.cancelAndJoin(handle.copy(executionId = "stale")))
            assertFalse(running.isCompleted)
            assertTrue(withTimeout(5_000) { thread.cancelAndJoin(handle) })
            assertEquals(ThreadStatus.IDLE, thread.status())
            assertNull(thread.activeTurnHandle())
            assertEquals(TurnStatus.INTERRUPTED, running.await().status)

            val next = async { thread.run("next", TurnOptions(onConflict = SessionRunConflictPolicy.RESUME_CURRENT)) }
            model.entered.receive()
            assertTrue(withTimeout(5_000) { thread.cancelAndJoin() })
            assertEquals(TurnStatus.INTERRUPTED, next.await().status)
        }
    }

    @Test fun cancelAndJoinFromInsideOwnTurnFailsCleanlyWithoutDeadlock() = runBlocking {
        lateinit var thread: AgentThread
        val hookFailure = CompletableDeferred<String>()
        val toolFailure = CompletableDeferred<String>()
        val hook = object : RuntimeHook {
            override suspend fun onTurnStarted(context: HookContext) {
                hookFailure.complete(runCatching { thread.cancelAndJoin() }.exceptionOrNull()?.message.orEmpty())
            }
        }
        val tool = callbackTool("self_cancel") {
            toolFailure.complete(runCatching { thread.cancelAndJoin() }.exceptionOrNull()?.message.orEmpty())
            """{"ok":true}"""
        }
        val model = ThreadScriptModel(
            listOf(
                listOf(ModelEvent.ToolCall("c1", "mcp__test__self_cancel", "{}"), ModelEvent.Completed),
                finishEvents("completed cleanly"),
            ),
        )
        threadBuilder(model).hook(hook).tools(tool).build().use { runtime ->
            thread = runtime.startThread()
            val result = withTimeout(5_000) { thread.run("trigger") }
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertTrue(withTimeout(5_000) { hookFailure.await() }.startsWith(TurnErrorCodes.THREAD_BUSY))
            assertTrue(withTimeout(5_000) { toolFailure.await() }.startsWith(TurnErrorCodes.THREAD_BUSY))
        }
    }

    @Test fun steerChecksExpectedTurnIdAndExpectedHandleUnderLock() = runBlocking {
        val round1Entered = Channel<Unit>(Channel.UNLIMITED)
        val releaseRound1 = Channel<Unit>(Channel.UNLIMITED)
        val seenRequests = CopyOnWriteArrayList<ModelRequest>()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                val index = seenRequests.size
                seenRequests += request.copy(messages = request.messages.toList())
                if (index == 0) {
                    round1Entered.send(Unit)
                    releaseRound1.receive()
                    emit(ModelEvent.ToolCall("c1", qualifiedMcpTool("ping"), "{}"))
                    emit(ModelEvent.Completed)
                } else {
                    finishEvents("done").forEach { emit(it) }
                }
            }
        }
        val tools = LoopMcpProvider(exposedTools = listOf(mcpTool("ping")))
        threadBuilder(model).tools(tools).build().use { runtime ->
            val thread = runtime.startThread()
            assertEquals(SteerResult.NOT_RUNNING, thread.steer("idle", SteerOptions(expectedTurnId = "t1")))
            val running = async { thread.run("start", TurnOptions(turnId = "t1")) }
            round1Entered.receive()
            val handle = checkNotNull(thread.activeTurnHandle())
            assertEquals(SteerResult.TURN_MISMATCH, thread.steer("wrong-id", SteerOptions(expectedTurnId = "t2")))
            assertEquals(SteerResult.TURN_MISMATCH, thread.steer("wrong-exec", SteerOptions(expectedHandle = handle.copy(executionId = "other"))))
            assertEquals(SteerResult.ACCEPTED, thread.steer("match-id", SteerOptions(expectedTurnId = "t1")))
            assertEquals(SteerResult.ACCEPTED, thread.steer("match-handle", SteerOptions(expectedHandle = handle)))
            releaseRound1.send(Unit)
            assertEquals(TurnStatus.COMPLETED, running.await().status)
            val secondRoundTexts = seenRequests.last().messages.filter { it.role == "user" }.map { it.content }
            assertTrue(secondRoundTexts.any { "match-id" in it })
            assertTrue(secondRoundTexts.any { "match-handle" in it })
            assertFalse(secondRoundTexts.any { "wrong-id" in it || "wrong-exec" in it })
        }
    }

    private fun callbackTool(name: String, block: suspend () -> String): ToolProvider =
        object : ToolProvider, ToolPrefetchProvider {
            override val providerId: String = "test"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools(): List<ToolDescriptor> =
                listOf(ToolDescriptor(name, name, """{"type":"object"}"""))
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
                ToolCallResult(success = true, resultJson = block())
            override fun localToolNames(request: ToolPrefetchRequest) = request.tools.map { it.name }
            override val remotePrefetchEnabled = false
            override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace) = emptyList<String>()
        }
}
