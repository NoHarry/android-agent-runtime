@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.runtime.thread.MEMORY_THREADS
import cc.noharry.agent.spi.model.ModelEvent
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rootless runtimes keep sixteen idle conversations within their byte budget. Active writers, pending questions and
 * undelivered child families remain protected; storage-backed logs are never subject to memory retention.
 */
class MemoryRetentionTest {
    @Test
    fun idleConversationsAreBoundedAndAnEvictedHandleStartsWithEmptyHistory() = runBlocking {
        val model = RecordingModel { index, _ -> emitAll(finish("Noted $index."), ModelEvent.Completed) }
        val runtime = AgentRuntimeBuilder.create().inMemory().model(model).build()
        try {
            repeat(MEMORY_THREADS + 4) { n -> assertEquals(TurnStatus.COMPLETED, runtime.startThread(ThreadOptions(threadId = "t$n")).run("hello $n").status) }
            val kept = (runtime as DefaultThreadRuntime).logs.logs.threads().toSet()
            assertEquals(MEMORY_THREADS, kept.size)
            assertFalse("the oldest idle conversation is evicted", "t0" in kept)
            assertTrue("the newest stays", "t${MEMORY_THREADS + 3}" in kept)
            val previous = runtime.resumeThread("t0").items()
            assertTrue(previous.isEmpty())
            runtime.resumeThread("t0").run("again")
            assertFalse(model.sent.last().messages.any { it.content == "hello 0" })
        } finally {
            runtime.closeAndJoin()
        }
    }

    @Test
    fun aWaitingQuestionSurvivesOtherConversationPressure() = runBlocking {
        val model = RecordingModel { _, request ->
            if (request.messages.last().content == "question") emitAll(ModelEvent.ToolCall("ask", "ask", """{"question":"Which room?"}"""), ModelEvent.Completed)
            else emitAll(finish("Noted."), ModelEvent.Completed)
        }
        val runtime = AgentRuntimeBuilder.create().inMemory().model(model).build()
        try {
            val waiting = runtime.startThread(ThreadOptions(threadId = "waiting"))
            val first = waiting.run("question")
            assertEquals(TurnStatus.WAITING_FOR_ANSWER, first.status)
            val pending = waiting.pendingRequests().single()
            repeat(MEMORY_THREADS + 2) { n -> runtime.startThread(ThreadOptions(threadId = "busy$n")).run("hello") }
            assertEquals(cc.noharry.agent.ThreadStatus.WAITING_FOR_ANSWER, waiting.status())
            assertTrue(runtime.listThreads().any { it.id == waiting.id })
            val answer = waiting.run(cc.noharry.agent.TurnInput(listOf(cc.noharry.agent.InputPart.Text("Kitchen")), answering = pending.id))
            assertEquals(TurnStatus.COMPLETED, answer.status)
        } finally { runtime.closeAndJoin() }
    }

    @Test
    fun theAggregateByteBudgetAlsoEvictsWholeIdleLogs() = runBlocking {
        val model = RecordingModel { index, _ -> emitAll(finish("Noted $index."), ModelEvent.Completed) }
        // 16 times 2,000 bytes: a few threads of 4,000 characters each fill it.
        val runtime = AgentRuntimeBuilder.create().inMemory().model(model).historyLimit(2_000).build()
        try {
            repeat(6) { n -> runtime.startThread(ThreadOptions(threadId = "t$n")).run("x".repeat(4_000)) }
            val kept = (runtime as DefaultThreadRuntime).logs.logs.threads().toSet()
            assertTrue("the configured aggregate byte budget must apply", kept.size < 6)
            assertTrue("the newest stays", "t5" in kept)
        } finally {
            runtime.closeAndJoin()
        }
    }

    /**
     * A thread whose turn runs is kept however old its records; one that went is listed no more and reads as empty, and
     * a handle held on it goes on from an empty history (L10: the thread is its log).
     */
    @Test
    fun aRunningConversationSurvivesWhileOldIdleHistoryIsEvicted() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val model = RecordingModel { index, request ->
            if (request.messages.any { it.content == "hold" }) {
                started.complete(Unit)
                release.await()
            }
            emitAll(finish("Noted $index."), ModelEvent.Completed)
        }
        val runtime = AgentRuntimeBuilder.create().inMemory().model(model).build()
        try {
            val held = runtime.startThread(ThreadOptions(threadId = "held"))
            val old = runtime.startThread(ThreadOptions(threadId = "old"))
            assertEquals(TurnStatus.COMPLETED, old.run("first").status)
            val running = async { held.run("hold") }
            started.await()
            repeat(MEMORY_THREADS + 2) { n -> runtime.startThread(ThreadOptions(threadId = "t$n")).run("hello $n") }
            val kept = (runtime as DefaultThreadRuntime).logs.logs.threads().toSet()
            assertTrue("the running turn's thread stays", "held" in kept)
            assertEquals(MEMORY_THREADS, kept.size)
            assertFalse("the oldest idle one is evicted", "old" in kept)
            release.complete(Unit)
            assertEquals(TurnStatus.COMPLETED, running.await().status)
            assertFalse(runtime.listThreads().any { it.id == "old" })
            assertTrue(old.items().isEmpty())
            assertEquals(cc.noharry.agent.ThreadStatus.IDLE, old.status())
            assertEquals(TurnStatus.COMPLETED, old.run("again").status)
            assertFalse(model.sent.last().messages.any { it.content == "first" })
            assertTrue(runtime.listThreads().any { it.id == "old" })
        } finally {
            runtime.closeAndJoin()
        }
    }

    @Test fun emptyConversationsAlsoRespectTheCountLimit() = runBlocking {
        val runtime = AgentRuntimeBuilder.create().inMemory().buildStore()
        try {
            repeat(MEMORY_THREADS + 10) { runtime.startThread(ThreadOptions(threadId = "empty$it")) }
            val kept = runtime.listThreads().map { it.id }.toSet()
            assertEquals(MEMORY_THREADS, kept.size)
            assertFalse("empty0" in kept)
            assertTrue("empty${MEMORY_THREADS + 9}" in kept)
        } finally { runtime.closeAndJoin() }
    }

    @Test fun anIdleFactWriterIsPinnedWhileOtherThreadsAreEvicted() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val gate = object : Projection<Int> {
            override val id = "retention-probe"
            override val version = 1
            override fun initial() = 0
            override fun apply(state: Int, record: LogRecord, ctx: FoldContext): Int {
                if (record.type != RecordType.FACT.wireName) return state
                val kind = (record.data["kind"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                if (kind == "pause") {
                    entered.countDown()
                    check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                }
                return state + 1
            }
            override fun encode(state: Int): kotlinx.serialization.json.JsonElement = kotlinx.serialization.json.JsonPrimitive(state)
            override fun decode(json: kotlinx.serialization.json.JsonElement): Int = (json as kotlinx.serialization.json.JsonPrimitive).content.toInt()
        }
        val runtime = AgentRuntimeBuilder.create().inMemory().buildStore() as DefaultThreadRuntime
        val reg = runtime.logs.logs.register(gate, threads = true, hostStream = false)
        try {
            val writing = runtime.startThread(ThreadOptions(threadId = "writer"))
            val append = async(kotlinx.coroutines.Dispatchers.IO) {
                writing.appendFact(cc.noharry.agent.FactInput("fixture", "pause", cc.noharry.agent.spi.SessionJson.Object(emptyMap())))
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val pressure = async(kotlinx.coroutines.Dispatchers.IO) {
                repeat(MEMORY_THREADS + 4) { runtime.startThread(ThreadOptions(threadId = "pressure$it")) }
            }
            try {
                kotlinx.coroutines.withTimeout(5_000) { pressure.await() }
                assertTrue(runtime.listThreads().any { it.id == "writer" })
                assertEquals(MEMORY_THREADS, runtime.listThreads().size)
            } finally { release.countDown() }
            assertTrue(append.await() > 0)
            assertEquals(1, runtime.logs.logs.open("writer")!!.read(gate) { it })
        } finally { release.countDown(); reg.close(); runtime.closeAndJoin() }
    }

    @Test fun persistentConversationLogsAreNotEvictedByTheMemoryLimit() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("retention-store-").toFile()
        val runtime = AgentRuntimeBuilder.create().storage(root).buildStore()
        try {
            repeat(MEMORY_THREADS + 4) { runtime.startThread(ThreadOptions(threadId = "stored$it")) }
            assertEquals(MEMORY_THREADS + 4, runtime.listThreads().size)
            assertTrue(runtime.listThreads().any { it.id == "stored0" })
        } finally { runtime.closeAndJoin(); root.deleteRecursively() }
    }

    @Test fun concurrentCreationAndFirstReadsKeepTheirLogUntilTheHandleIsReady() = runBlocking {
        val runtime = AgentRuntimeBuilder.create().inMemory().buildStore()
        try {
            repeat(5) { round ->
                kotlinx.coroutines.coroutineScope {
                    repeat(40) { index ->
                        launch(kotlinx.coroutines.Dispatchers.IO) {
                            val handle = runtime.startThread(ThreadOptions(threadId = "new-$round-$index"))
                            assertEquals("new-$round-$index", handle.id)
                            handle.status()
                            handle.items()
                        }
                    }
                }
            }
            assertEquals(MEMORY_THREADS, runtime.listThreads().size)
        } finally { runtime.closeAndJoin() }
    }

    @Test fun undeliveredFinishedChildFamiliesAreEvictedWholeUnderPressure() = runBlocking {
        val subagents = cc.noharry.agent.runtime.Subagents(
            launcher = cc.noharry.agent.runtime.SubagentLauncher {
                kotlinx.coroutines.flow.flowOf(
                    cc.noharry.agent.ThreadEvent.TurnCompleted(
                        cc.noharry.agent.TurnResult("child", TurnStatus.COMPLETED, "child answer", emptyList()),
                    ),
                )
            },
        )
        val model = RecordingModel { _, request ->
            if (request.messages.last().content.startsWith("delegate") && request.messages.none { it.role == "tool" }) {
                emitAll(ModelEvent.ToolCall("spawn", "spawn_agent", """{"task":"child work"}"""), ModelEvent.Completed)
            } else {
                emitAll(finish("ok"), ModelEvent.Completed)
            }
        }
        val ws = java.nio.file.Files.createTempDirectory("retention-sub-ws-").toFile()
        val runtime = AgentRuntimeBuilder.create().inMemory().model(model).workspaceRoot(ws).subagents(subagents).build()
        try {
            repeat(20) { n -> runtime.startThread(ThreadOptions(threadId = "parent$n")).run("delegate $n") }
            val deadline = System.currentTimeMillis() + 10_000
            while (subagents.snapshot().count { it.status.state.finished } < 20 && System.currentTimeMillis() < deadline) kotlinx.coroutines.delay(20)
            repeat(MEMORY_THREADS + 4) { n -> runtime.startThread(ThreadOptions(threadId = "idle$n")).run("hi") }
            val kept = (runtime as DefaultThreadRuntime).logs.logs.threads().toSet()
            assertTrue("thread count must stay bounded: ${kept.size}", kept.size <= MEMORY_THREADS)
            assertTrue("recent idle conversations must not be starved: $kept", kept.count { it.startsWith("idle") } >= MEMORY_THREADS / 2)
            assertTrue("no orphaned child without its parent", kept.filter { "-sub-" in it }.all { it.substringBefore("-sub-") in kept })
        } finally { runtime.closeAndJoin(); subagents.closeAndJoin(); ws.deleteRecursively() }
    }

    @Test fun manyWaitingQuestionsStillRespectTheThreadLimit() = runBlocking {
        val model = RecordingModel { _, _ ->
            emitAll(ModelEvent.ToolCall("ask", "ask", """{"question":"Which option?"}"""), ModelEvent.Completed)
        }
        val runtime = AgentRuntimeBuilder.create().inMemory().model(model).build()
        try {
            repeat(MEMORY_THREADS + 4) { n ->
                assertEquals(TurnStatus.WAITING_FOR_ANSWER, runtime.startThread(ThreadOptions(threadId = "w$n")).run("q").status)
            }
            val kept = (runtime as DefaultThreadRuntime).logs.logs.threads().toSet()
            assertEquals(MEMORY_THREADS, kept.size)
            assertFalse("w0" in kept)
            assertTrue("w${MEMORY_THREADS + 3}" in kept)
        } finally { runtime.closeAndJoin() }
    }

    @Test fun runningChildProtectsItsParentFamilyUnderPressure() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val subagents = cc.noharry.agent.runtime.Subagents(
            launcher = cc.noharry.agent.runtime.SubagentLauncher {
                kotlinx.coroutines.flow.flow {
                    started.complete(Unit)
                    release.await()
                    emit(cc.noharry.agent.ThreadEvent.TurnCompleted(cc.noharry.agent.TurnResult("child", TurnStatus.COMPLETED, "done", emptyList())))
                }
            },
        )
        val model = RecordingModel { _, request ->
            if (request.messages.last().content == "delegate" && request.messages.none { it.role == "tool" }) {
                emitAll(ModelEvent.ToolCall("spawn", "spawn_agent", """{"task":"long work"}"""), ModelEvent.Completed)
            } else emitAll(finish("ok"), ModelEvent.Completed)
        }
        val ws = java.nio.file.Files.createTempDirectory("retention-runsub-ws-").toFile()
        val runtime = AgentRuntimeBuilder.create().inMemory().model(model).workspaceRoot(ws).subagents(subagents).build()
        try {
            runtime.startThread(ThreadOptions(threadId = "parent")).run("delegate")
            started.await()
            repeat(MEMORY_THREADS + 4) { n -> runtime.startThread(ThreadOptions(threadId = "idle$n")).run("hi") }
            val kept = (runtime as DefaultThreadRuntime).logs.logs.threads().toSet()
            assertTrue("running child must stay protected: $kept", "parent-sub-1" in kept)
            assertTrue("running child's parent must stay protected: $kept", "parent" in kept)
            assertEquals(MEMORY_THREADS, kept.size)
        } finally { release.complete(Unit); runtime.closeAndJoin(); subagents.closeAndJoin(); ws.deleteRecursively() }
    }
}
