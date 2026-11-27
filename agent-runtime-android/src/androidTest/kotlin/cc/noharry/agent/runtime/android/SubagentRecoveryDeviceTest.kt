@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.android

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.SubagentReport
import cc.noharry.agent.runtime.Subagents
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SubagentRecoveryDeviceTest {
    @Test
    fun reopeningAfterDeletingAChildKeepsTheParentWritableAndItsIdsUnique(): Unit = runBlocking {
        withFixture { root ->
            val firstChild = withRuntime(root) { runtime ->
                val parent = runtime.startThread(ThreadOptions(threadId = PARENT))
                assertEquals(TurnStatus.COMPLETED, parent.run("Delegate the first task.").status)
                val id = spawnedIds(runtime).single()
                assertEquals("$PARENT-sub-1", id)
                runtime.deleteThread(id)
                assertFalse(runtime.diagnostics.logStatus(id).exists)
                id
            }
            withRuntime(root) { runtime ->
                val parent = runtime.resumeThread(PARENT)
                assertEquals(listOf(firstChild), spawnedIds(runtime))
                assertEquals(TurnStatus.COMPLETED, parent.run("Delegate another task.").status)
                assertEquals(listOf(firstChild, "$PARENT-sub-2"), spawnedIds(runtime))
                assertTrue(runtime.diagnostics.logStatus(PARENT).writable)
            }
        }
    }

    @Test
    fun reopeningKeepsStartedReportMembersSeparateFromUndeliveredResults(): Unit = runBlocking {
        withFixture { root ->
            val offered = Channel<SubagentReport>(Channel.UNLIMITED)
            val firstAgents = agents(offered)
            val firstTurn = withRuntime(root, firstAgents) { runtime ->
                val parent = runtime.startThread(ThreadOptions(threadId = PARENT))
                assertEquals(TurnStatus.COMPLETED, parent.run("Delegate the first task.").status)
                val first = receive(offered, "$PARENT-sub-1")
                assertEquals(TurnStatus.COMPLETED, parent.run("Delegate another task.").status)
                receive(offered, "$PARENT-sub-2")
                val turnId = firstAgents.reportTurnId(first)
                assertEquals(TurnStatus.COMPLETED, parent.run("First report.", TurnOptions(turnId = turnId)).status)
                turnId
            }
            val recovered = Channel<SubagentReport>(Channel.UNLIMITED)
            val secondAgents = agents(recovered)
            withRuntime(root, secondAgents) { runtime ->
                val first = receive(recovered, "$PARENT-sub-1")
                val second = receive(recovered, "$PARENT-sub-2")
                assertEquals(firstTurn, secondAgents.reportTurnId(first))
                secondAgents.reportDelivered(first, firstTurn)
                val secondTurn = secondAgents.reportTurnId(second)
                val parent = runtime.resumeThread(PARENT)
                assertEquals(TurnStatus.COMPLETED, parent.run("Second report.", TurnOptions(turnId = secondTurn)).status)
                secondAgents.reportDelivered(second, secondTurn)
                assertReportReceipts(runtime, firstTurn, secondTurn)
            }
        }
    }

    private suspend fun receive(channel: Channel<SubagentReport>, child: String): SubagentReport =
        withTimeout(15_000) { channel.receive() }.also { report -> assertEquals(child, report.statuses.single().sessionId) }

    private suspend fun assertReportReceipts(runtime: AgentRuntime, firstTurn: String, secondTurn: String) {
        val events = runtime.diagnostics.querySessionEvents(SessionEventQuery(PARENT, types = setOf(SessionEventType.SUBAGENT_DELIVERED)))
        val receipts = events.map { it.payload as SessionEventPayload.SubagentDelivered }
        assertEquals(listOf(firstTurn, secondTurn), receipts.map { it.turn })
        assertEquals(listOf(listOf("$PARENT-sub-1"), listOf("$PARENT-sub-2")), receipts.map { it.children })
    }

    private suspend fun withFixture(block: suspend (File) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "subagent-recovery-").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }

    private fun agents(channel: Channel<SubagentReport>? = null): Subagents = Subagents(launcher = {
        flowOf(ThreadEvent.TurnCompleted(TurnResult("child", TurnStatus.COMPLETED, "done", emptyList())))
    }).also { agents -> if (channel != null) agents.onReport { check(channel.trySend(it).isSuccess) } }

    private suspend fun <T> withRuntime(root: File, agents: Subagents = agents(), block: suspend (AgentRuntime) -> T): T {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            val runtime = AndroidAgentRuntime.builder(context)
                .model(SpawnDeviceModel).workspaceRoot(File(root, "workspace")).storage(File(root, "storage"))
                .subagents(agents).buildAsync()
            try {
                return block(runtime)
            } finally {
                runtime.closeAndJoin()
            }
        } finally {
            agents.closeAndJoin()
        }
    }

    private suspend fun spawnedIds(runtime: AgentRuntime): List<String> = runtime.diagnostics.querySessionEvents(
        SessionEventQuery(PARENT, types = setOf(SessionEventType.SUBAGENT_SPAWNED)),
    ).map { (it.payload as SessionEventPayload.SubagentSpawned).child }

    private object SpawnDeviceModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()

        override fun complete(request: ModelRequest) = flowOf(
            if (request.messages.lastOrNull()?.let { it.role == "user" && it.content.startsWith("Delegate") } == true) {
                ModelEvent.ToolCall("spawn", "spawn_agent", """{"task":"Return a short test result"}""")
            } else {
                ModelEvent.ToolCall("finish", "finish", """{"response":"delegated","outcome":"success"}""")
            },
            ModelEvent.Completed,
        )
    }

    private companion object {
        const val PARENT = "device-parent"
    }
}
