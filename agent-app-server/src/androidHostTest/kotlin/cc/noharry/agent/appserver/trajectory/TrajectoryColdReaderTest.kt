@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.builder
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TrajectoryColdReaderTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun defaultGatewayReadsTheClosedWritersAttemptAndLeavesItsFilesUnchanged() = runBlocking {
        val base = temporary.newFolder()
        val root = base
        val writer = AgentRuntime.builder().model(FinishModel()).storage(root).build()
        val written = try {
            val result = writer.startThread(ThreadOptions(threadId = SESSION)).run("hello", TurnOptions(turnId = TURN))
            assertEquals(TurnStatus.COMPLETED, result.status)
            writer.diagnostics.replaySessionEvents(SESSION, TURN)
        } finally {
            // Closed and its storage released: its files are final.
            writer.closeAndJoin()
        }
        assertTrue(written.isNotEmpty())
        val execution = written.first().runId
        assertNotEquals(TURN, execution)
        // The gateway uses the same long-lived store as the app server's other readers.
        val gateway = TrajectoryEventLogGateway({ base }, { File(base, it) })
        val replay = gateway.replay(SESSION, TURN)
        assertEquals(written.map { it.eventId }, replay.map { it.eventId })
        assertTrue(replay.all { it.runId == execution && it.turnId == TURN })
        assertEquals("COMPLETE", gateway.health(SESSION, TURN).healthName())
        val turn = SessionTurn(TURN, TURN, execution, SESSION, "app", "hello", 1, 2, "COMPLETED", "done", emptyList())
        val repository = DefaultTrajectoryRepository(gateway, readTurns = { listOf(turn) }, ioScope = this)
        repository.refreshSession(SESSION)
        val group = repository.snapshot(SESSION).runGroups.single()
        assertEquals(TURN, group.runId)
        assertEquals(replay.map { it.eventId }, group.records.map { it.eventId })
        assertFalse(group.loadFailed)
        assertEquals(written.map { it.eventId }, gateway.replay(SESSION, TURN).map { it.eventId })
        assertTrue(gateway.deleteAllRoots())
    }

    private fun files(root: File): Map<String, List<Byte>?> = root.walkTopDown().associate { file ->
        file.relativeTo(root).path to if (file.isFile) file.readBytes().toList() else null
    }
}

private class FinishModel : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
    override fun complete(request: ModelRequest) = flowOf(
        ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""), ModelEvent.Completed,
    )
}

private const val SESSION = "cold-session"
private const val TURN = "public-turn"
