@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.file.engine.FlogSessionStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest

class JvmPhaseAFlogConcurrencyTest {
    @Test
    fun sixConcurrentDiskFlogChildrenInSingleTreeReleaseLeasesWhenParkedAndSurviveRestart() = runTest {
        val dir = Files.createTempDirectory("phase-a-flog-6-children").toFile()
        try {
            val entered = List(6) { CompletableDeferred<Unit>() }
            val release = CompletableDeferred<Unit>()
            val parkTool = buildParkTool(entered, release)
            val model = buildSlotModel()
            val store1 = FlogSessionStore(dir.absolutePath)
            val rt1 = DefaultAgentRuntime(
                store1,
                RuntimeConfig(model, listOf(parkTool), defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL, dispatcher = Dispatchers.Default),
            )
            val root = rt1.createSession(SessionOptions(sessionId = SessionId("flog-root")))
            val workers = List(7) { i -> rt1.createChildSession(root.id, label = "worker-$i") }

            val active = (0 until 6).map { i -> workers[i].startTurn(TurnInput.text("slot-$i")) }
            entered.forEach { it.await() }
            assertFailsWith<IllegalStateException> { workers[6].startTurn(TurnInput.text("slot-6")) }

            release.complete(Unit)
            active.forEachIndexed { idx, h ->
                val res = h.await()
                assertEquals(TurnStatus.COMPLETED, res.status)
                assertEquals("parked-$idx", res.finalResponse)
            }
            assertEquals(0, rt1.coordinator.activeTreeCount())
            assertTrue(rt1.listSubagents(root.id).none { it.active })
            rt1.shutdown()
            store1.close()

            verifySecondWakeAfterRestart(dir.absolutePath, model, parkTool, workers[0].id)
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun verifySecondWakeAfterRestart(
        storagePath: String,
        model: ModelClient,
        parkTool: ToolProvider,
        workerId: SessionId,
    ) {
        val store2 = FlogSessionStore(storagePath)
        val rt2 = DefaultAgentRuntime(store2, RuntimeConfig(model, listOf(parkTool), defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL))
        val secondTurn = rt2.openSession(workerId).startTurn(TurnInput.text("second-wake")).await()
        assertEquals(TurnStatus.COMPLETED, secondTurn.status)
        assertEquals("woke:second-wake", secondTurn.finalResponse)
        assertEquals(0, rt2.coordinator.activeTreeCount())
        rt2.shutdown()
        store2.close()
    }

    private fun buildParkTool(
        entered: List<CompletableDeferred<Unit>>,
        release: CompletableDeferred<Unit>,
    ): ToolProvider = object : ToolProvider {
        override val providerId: String = "swarm-ctl"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(8)
        override suspend fun listTools(): List<ToolDescriptor> =
            listOf(ToolDescriptor("park", "park worker", """{"type":"object","properties":{"id":{"type":"integer"}}}""", effectKind = "READ_ONLY"))
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            val idx = Regex("""\d+""").find(argumentsJson)?.value?.toIntOrNull()
            if (idx != null && idx in entered.indices) { entered[idx].complete(Unit); release.await() }
            return ToolCallResult(true, """{"parked":true}""", proposeTurnCompletion = true, proposedCompletionText = "parked-$idx")
        }
    }

    private fun buildSlotModel(): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(8)
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val lastUser = request.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            if (lastUser.startsWith("slot-")) {
                val idx = lastUser.removePrefix("slot-").toInt()
                emit(ModelEvent.ToolCall("call-$idx", "park", """{"id":$idx}"""))
            } else {
                emit(ModelEvent.TextDelta("woke:$lastUser"))
            }
            emit(ModelEvent.Completed)
        }
    }
}
