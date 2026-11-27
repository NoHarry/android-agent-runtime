@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import java.io.File
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SubagentIdReservationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun deletingAChildKeepsItsNumberReservedAfterReopeningTheParent() = runBlocking {
        val root = temp.newFolder()
        withRuntime(root) { runtime, subagents ->
            runtime.startThread(ThreadOptions(threadId = "parent"))
            assertEquals("sub-1", spawn(subagents, "parent"))
            runtime.deleteThread("parent-sub-1")
            assertFalse(runtime.diagnostics.logStatus("parent-sub-1").exists)
        }
        withRuntime(root) { runtime, subagents ->
            assertEquals("sub-2", spawn(subagents, "parent"))
            assertTrue(runtime.diagnostics.logStatus("parent").writable)
            assertEquals(TurnStatus.COMPLETED, runtime.resumeThread("parent").record(RecordedTurn("hi", "hello", "fixture")).status)
        }
    }

    private suspend fun spawn(subagents: Subagents, parent: String): String {
        val result = subagents.execute("spawn_agent", """{"task":"child work"}""", SubagentCall(parent, "run", null))
        return Json.parseToJsonElement(result).jsonObject.getValue("id").jsonPrimitive.content
    }

    private suspend fun withRuntime(root: File, block: suspend (AgentRuntime, Subagents) -> Unit) {
        val subagents = Subagents(launcher = SubagentLauncher { emptyFlow() })
        val runtime = AgentRuntimeBuilder.create().storage(root).workspaceRoot(temp.newFolder())
            .storageDriver(JdbcLogStorage.Factory()).modelClient(GoldenScriptedModel(emptyList())).subagents(subagents).build()
        try {
            block(runtime, subagents)
        } finally {
            runtime.closeAndJoin()
            subagents.closeAndJoin()
        }
    }
}
