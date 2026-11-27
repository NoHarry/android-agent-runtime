@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime
import cc.noharry.agent.runtime.log.modelHistory
import cc.noharry.agent.spi.AgentEvent
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.AgentRuntime
import cc.noharry.agent.spi.SessionRunConflictPolicy
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeEvidenceType
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.agent.kernel.core.context.RUN_CONTEXT_HEADER
import cc.noharry.agent.kernel.core.state.encodeFileName
import cc.noharry.agent.vfs.VfsFileSystem
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRuntimeBuilderTest {
    @Test
    fun buildReturnsRuntime() {
        val runtime: AgentRuntime = AgentRuntimeBuilder.create().buildEngine()

        assertNotNull(runtime)
    }

    @Test
    fun sessionConcurrencyRejectsNonPositiveCaps() {
        assertThrows(IllegalArgumentException::class.java) {
            AgentRuntimeBuilder.create().sessionConcurrency(maxActiveSessions = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentRuntimeBuilder.create().sessionConcurrency(maxActiveSessions = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentRuntimeBuilder.create().sessionConcurrency(maxQueuedRunsPerSession = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentRuntimeBuilder.create().sessionConcurrency(maxQueuedRunsPerSession = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentRuntimeBuilder.create().sessionConcurrency(maxQueuedRunsGlobal = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentRuntimeBuilder.create().sessionConcurrency(maxQueuedRunsGlobal = -1)
        }
    }

    @Test
    fun sessionConcurrencyAcceptsRollbackMaxActiveSessionsOne() {
        val runtime = AgentRuntimeBuilder.create()
            .sessionConcurrency(maxActiveSessions = 1)
            .buildEngine()

        assertNotNull(runtime)
    }

    @Test
    fun agentRequestSessionRunConflictPolicyDefaultsToNullAndKeepsPositionalCtor() {
        val request = AgentRequest("request-1", "session-1", "hello")

        assertNull(request.sessionRunConflictPolicy)
        assertEquals(
            SessionRunConflictPolicy.QUEUE_NEW,
            request.copy(sessionRunConflictPolicy = SessionRunConflictPolicy.QUEUE_NEW)
                .sessionRunConflictPolicy,
        )
    }

    @Test
    fun runContextFollowsTheInputAndStaysOutOfTheSystemPrompt() = runBlocking {
        val seen = mutableListOf<ModelRequest>()
        val finish = listOf(ModelEvent.ToolCall("tool-1", "finish", """{"response":"ok"}"""), ModelEvent.Completed)
        val runtime = AgentRuntimeBuilder.create()
            .modelClient(FakeModelClient(listOf(finish), seen))
            .systemPrompt("Host rules.")
            .runContext("Recent turn: drove to the tower.")
            .buildEngine()

        runtime.run(agentRequest()).toList()

        val request = seen.first()
        assertEquals(listOf("run request", "$RUN_CONTEXT_HEADER\nRecent turn: drove to the tower."), request.messages.map { it.content })
        assertEquals(listOf("user", "user"), request.messages.map { it.role })
        assertTrue(request.system.orEmpty().contains("Host rules."))
        assertFalse(request.system.orEmpty().contains("drove to the tower"))
        assertThrows(IllegalArgumentException::class.java) { AgentRuntimeBuilder.create().runContext("a".repeat(16 * 1024 + 1)) }
        Unit
    }

    @Test
    fun aThreadsNextRuntimeOnItsStorageStartsWithItsEarlierRunsUnchanged() = runBlocking {
        val root = Files.createTempDirectory("builder-history-").toFile()
        val seen = mutableListOf<ModelRequest>()
        fun runtime(answer: String) = AgentRuntimeBuilder.create()
            .modelClient(
                FakeModelClient(
                    listOf(listOf(ModelEvent.ToolCall("finish-1", "finish", """{"response":"$answer"}"""), ModelEvent.Completed)),
                    seen,
                ),
            )
            .storage(root)
            .build()

        runtime("已调到22度").let { it.resumeThread("session-1").run("空调调到22度"); it.closeAndJoin() }
        runtime("已调到23度").let { it.resumeThread("session-1").run("再高一点"); it.closeAndJoin() }
        runtime("好的").let { it.resumeThread("session-2").run("你好"); it.closeAndJoin() }

        val second = seen[1].messages.map { it.role to it.content }
        assertEquals(listOf("user" to "空调调到22度", "assistant" to "已调到22度", "user" to "再高一点"), second)
        assertEquals(listOf("user" to "你好"), seen[2].messages.map { it.role to it.content })
        runtime("").let { runtime ->
            assertEquals(4, modelHistory(runtime, "session-1").size)
            runtime.deleteThread("session-1")
            runtime.resumeThread("session-1")
            assertTrue(modelHistory(runtime, "session-1").isEmpty())
            runtime.closeAndJoin()
        }
    }

    private fun agentRequest(): AgentRequest = AgentRequest(
        requestId = "request-1",
        sessionId = "session-1",
        input = "run request",
    )

}

/** A made-up key the redaction must catch; built at run time so the source never holds a key-shaped literal. */
private val FAKE_SECRET_KEY = "sk-" + "protocolsecret123"
