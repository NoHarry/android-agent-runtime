@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** A store runtime needs no model; ordinary runtime construction and model turns remain fail-closed. */
abstract class StoreRuntimeTest {
    abstract val stored: Boolean
    private val root = Files.createTempDirectory("store-runtime-").toFile()
    private val opened = mutableListOf<AgentRuntime>()

    class OnMemory : StoreRuntimeTest() { override val stored = false }
    class OnJdbc : StoreRuntimeTest() { override val stored = true }

    @After fun close() = runBlocking {
        opened.forEach { it.closeAndJoin() }
        root.deleteRecursively()
        Unit
    }

    private fun store(): AgentRuntime = AgentRuntimeBuilder.create().inMemory().apply {
        if (stored) storage(root).storageDriver(JdbcLogStorage.Factory())
    }.buildStore().also { opened += it }

    @Test fun recordsFactsUsageAndHistoryAreAvailableWithoutAModel() = runBlocking {
        val runtime = store()
        val thread = runtime.startThread(ThreadOptions(threadId = "conversation"))
        val turn = thread.record(RecordedTurn("hello", "recorded reply", "external", forModel = "external exchange", turnId = "recorded"))
        assertEquals(TurnStatus.COMPLETED, turn.status)
        thread.appendFact(FactInput("test", "ready", SessionJson.Object(emptyMap())))
        runtime.hostLog.appendFact(FactInput("test", "boot", SessionJson.Object(emptyMap())))
        thread.recordUsage(SideUsage("external", "test-model", Usage(3, 2)), turn.turnId)
        assertEquals(3, runtime.usage().sumOf { it.usage.inputTokens })
        assertTrue(thread.items().filterIsInstance<ThreadItem.AgentMessage>().any { it.text == "recorded reply" })
        assertEquals("conversation", runtime.listThreads().single().id)
        val all = runtime.diagnostics.querySessionEvents(SessionEventQuery(thread.id))
        assertTrue(all.any { it.payload is SessionEventPayload.Fact })
        assertTrue(runtime.hostLog.events().any { it.type == SessionEventType.FACT })
        if (stored) {
            runtime.closeAndJoin()
            val reopened = store()
            assertEquals(all, reopened.diagnostics.querySessionEvents(SessionEventQuery(thread.id)))
            assertEquals(3, reopened.usage().sumOf { it.usage.inputTokens })
        }
    }

    @Test fun aModelTurnOnAStoreRuntimeFailsWithoutExecutingTools() = runBlocking {
        val runtime = store()
        val thread = runtime.startThread()
        val result = thread.run("run a model")
        assertEquals(TurnStatus.FAILED, result.status)
        assertEquals(RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode, result.error?.code)
        assertTrue(result.items.none { it is ThreadItem.ToolCall })
        assertTrue(runtime.diagnostics.querySessionEvents(SessionEventQuery(thread.id)).none { it.type == SessionEventType.MODEL_REQUEST })
    }

    @Test fun ordinaryConstructionStillRequiresAModel() {
        assertThrows(IllegalArgumentException::class.java) { AgentRuntimeBuilder.create().build() }
    }
}
