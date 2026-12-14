@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.LoopMcpProvider
import cc.noharry.agent.runtime.ThreadScriptModel
import cc.noharry.agent.runtime.finishEvents
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.mcpTool
import cc.noharry.agent.runtime.qualifiedMcpTool
import cc.noharry.agent.runtime.schemaRead
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `RuntimeDiagnostics` reads a thread's log as [SessionEvent]s (`docs/design/log-as-source-detail.md` 1.12, 4.4,
 * section 9): queries, a turn's replay and the thread-wide subscription give the same events, on a live thread, after
 * the runtime is built again, and where another process writes the root.
 */
class SessionEventDiagnosticsTest {
    private val roots = ArrayList<File>()

    @After
    fun clean() {
        roots.forEach { it.deleteRecursively() }
    }

    @Test
    fun aThreadsRecordsReadTheSameLiveSubscribedAndAfterTheRuntimeIsBuiltAgain() = runBlocking {
        val root = root()
        val subscribed = CopyOnWriteArrayList<SessionEvent>()
        val (all, replay) = runtime(root).let { runtime ->
            // Subscribed before the thread's log exists: its record 0 comes too.
            val subscription = runtime.diagnostics.subscribeSessionEvents("t1") { subscribed += it }
            val thread = runtime.startThread(ThreadOptions(threadId = "t1"))
            assertEquals(TurnStatus.COMPLETED, thread.run("cool it", TurnOptions(turnId = "turn-1")).status)
            (runtime as DefaultThreadRuntime).logs.logs.delivery.awaitIdle()
            subscription.close()
            val all = runtime.diagnostics.querySessionEvents(SessionEventQuery("t1"))
            val replay = runtime.diagnostics.replaySessionEvents("t1", "turn-1")
            assertTurn(runtime, all, replay)
            assertEquals("the subscription saw every record", all, subscribed.toList())
            runtime.closeAndJoin()
            all to replay
        }
        runtime(root).let { reopened ->
            assertEquals(all, reopened.diagnostics.querySessionEvents(SessionEventQuery("t1")))
            assertEquals(replay, reopened.diagnostics.replaySessionEvents("t1", "turn-1"))
            val status = reopened.diagnostics.logStatus("t1")
            assertEquals(listOf(true, true, true, all.last().seq, all.last().seq, null),
                listOf(status.exists, status.durable, status.writable, status.lastSeq, status.durableSeq, status.code))
            assertTrue(reopened.diagnostics.querySessionEvents(SessionEventQuery("unknown")).isEmpty())
            assertFalse(reopened.diagnostics.logStatus("unknown").exists)
            reopened.closeAndJoin()
        }
    }

    @Test
    fun whereAnotherProcessWritesTheRootTheEventsReadAsBeforeAndTheLogIsNotWritable() = runBlocking {
        val root = root()
        val all = runtime(root).let { runtime ->
            runtime.startThread(ThreadOptions(threadId = "t1")).run("cool it", TurnOptions(turnId = "turn-1"))
            runtime.diagnostics.querySessionEvents(SessionEventQuery("t1")).also { runtime.closeAndJoin() }
        }
        ThreadLogs(File(root, "storage").canonicalFile, JdbcLogStorage.Factory()).use { writer ->
            writer.host()
            val reader = runtime(root)
            assertEquals(all, reader.diagnostics.querySessionEvents(SessionEventQuery("t1")))
            assertEquals(all.filter { it.turnId == "turn-1" }, reader.diagnostics.replaySessionEvents("t1", "turn-1"))
            val status = reader.diagnostics.logStatus("t1")
            assertEquals(listOf(true, false, LogErrorCodes.LOG_LOCKED), listOf(status.exists, status.writable, status.code))
            reader.closeAndJoin()
        }
    }

    @Test
    fun aRuntimeWithoutStorageKeepsALogThatIsNotDurable() = runBlocking {
        val runtime = AgentRuntimeBuilder.create().inMemory().model(ThreadScriptModel(listOf(finishEvents("done")))).build()
        val thread = runtime.startThread()
        thread.run("hi", TurnOptions(turnId = "turn-1"))
        val status = runtime.diagnostics.logStatus(thread.id)
        assertEquals(listOf(true, false, true), listOf(status.exists, status.durable, status.writable))
        assertEquals(SessionEventType.RUN_FINISHED, runtime.diagnostics.replaySessionEvents(thread.id, "turn-1").last().type)
        runtime.closeAndJoin()
    }

    private fun assertTurn(runtime: AgentRuntime, all: List<SessionEvent>, replay: List<SessionEvent>) = runBlocking {
        assertEquals((0L..all.last().seq).toList(), all.map { it.seq })
        assertEquals(SessionEventType.THREAD_CREATED, all.first().type)
        assertTrue(all.all { it.threadId == "t1" && it.schemaVersion == cc.noharry.agent.spi.SessionEvent.SCHEMA_VERSION })
        val execution = checkNotNull(runtime.diagnostics.getRunState("t1", "turn-1")).runId
        assertEquals(all.filter { it.turnId == "turn-1" }, replay)
        assertTrue(replay.all { it.spanId == execution })
        assertEquals(SessionEventType.RUN_STARTED, replay.first().type)
        assertEquals(SessionEventType.RUN_FINISHED, replay.last().type)
        assertEquals(replay, runtime.diagnostics.querySessionEvents(SessionEventQuery("t1", spanId = execution)))
        assertTrue(runtime.diagnostics.querySessionEvents(SessionEventQuery("t1", afterSeq = Long.MAX_VALUE)).isEmpty())
        assertTrue(runtime.diagnostics.querySessionEvents(SessionEventQuery("t1", turnId = "turn-1", afterSeq = Long.MAX_VALUE)).isEmpty())
        // Types, a seq to start after and a limit.
        val results = runtime.diagnostics.querySessionEvents(SessionEventQuery("t1", types = setOf(SessionEventType.TOOL_RESULT)))
        assertEquals(listOf("read_file", qualifiedMcpTool("set_temperature"), "finish"), results.map { (it.payload as SessionEventPayload.ToolResult).name })
        assertEquals(listOf(3L, 4L, 5L), runtime.diagnostics.querySessionEvents(SessionEventQuery("t1", afterSeq = 2, limit = 3)).map { it.seq })
        assertEquals(results, runtime.diagnostics.querySessionEvents(SessionEventQuery("t1", turnId = "turn-1", types = setOf(SessionEventType.TOOL_RESULT))))
        // A history message naming the input or a tool's result reads as what it names.
        val named = all.associate { event ->
            event.seq to when (val payload = event.payload) {
                is SessionEventPayload.ToolResult -> payload.content
                is SessionEventPayload.UserMessage -> payload.text
                else -> null
            }
        }
        val referring = all.mapNotNull { (it.payload as? SessionEventPayload.Message)?.m?.content }.filter { it.ref != null }
        assertTrue(referring.any { named[it.ref] == byResultContent(results) })
        referring.forEach { assertEquals(named[checkNotNull(it.ref)], it.value) }
    }

    private fun byResultContent(results: List<SessionEvent>): String =
        (results.single { (it.payload as SessionEventPayload.ToolResult).name == qualifiedMcpTool("set_temperature") }.payload as SessionEventPayload.ToolResult).content

    private fun runtime(root: File): AgentRuntime = AgentRuntimeBuilder.create()
        .model(ThreadScriptModel(script())).storage(File(root, "storage")).storageDriver(JdbcLogStorage.Factory())
        .tools(LoopMcpProvider(exposedTools = listOf(mcpTool("set_temperature")))).build()

    private fun script(): List<List<ModelEvent>> = listOf(
        listOf(schemaRead("set_temperature"), ModelEvent.Completed),
        listOf(ModelEvent.ToolCall("c1", qualifiedMcpTool("set_temperature"), """{"value":22}"""), ModelEvent.Completed),
        finishEvents("done"),
    )

    private fun root(): File = Files.createTempDirectory("session-events-").toFile().also { roots += it }
}
