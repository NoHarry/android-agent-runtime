package cc.noharry.agent.kit.trajectory

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kit.board.BoardMutationResult
import cc.noharry.agent.kit.board.BoardService
import cc.noharry.agent.kit.coding.CodingVerificationHook
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class RuntimeTrajectoryFlogTest {
    private class TwoRoundModelClient : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        private var calls = 0
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val round = calls++
            if (round == 0) {
                emit(ModelEvent.ToolCall(id = "call-1", name = "ping", argumentsJson = """{"msg":"hi"}"""))
                emit(ModelEvent.UsageDelta(inputTokens = 40, outputTokens = 10))
                emit(ModelEvent.Completed)
            } else {
                emit(ModelEvent.TextDelta("Pong complete."))
                emit(ModelEvent.UsageDelta(inputTokens = 60, outputTokens = 20))
                emit(ModelEvent.Completed)
            }
        }
    }

    private class PingToolProvider : ToolProvider {
        override val providerId: String = "demo"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools(): List<ToolDescriptor> = listOf(
            ToolDescriptor(
                name = "ping",
                description = "Ping tool",
                inputSchemaJson = """{"type":"object","properties":{"msg":{"type":"string"}}}""",
                effectKind = RuntimeEffectKind.READ_ONLY.name,
            ),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
            ToolCallResult(true, """{"ok":true,"echo":$argumentsJson}""")
    }

    @Test
    fun realRuntimeTurnOnDiskFlogProjectsExactModelRoundsAndMetrics() = runTest {
        val dir = Files.createTempDirectory("agent-kit-traj-").toFile()
        try {
            val store1 = FlogSessionStore(dir.absolutePath)
            val runtime = DefaultAgentRuntime(
                store = store1,
                config = RuntimeConfig(
                    modelClient = TwoRoundModelClient(),
                    toolProviders = listOf(PingToolProvider()),
                    defaultApprovalPolicy = ApprovalPolicy.ASK,
                ),
            )
            val session = runtime.createSession(SessionOptions(title = "Real Turn", workspaceId = "ws-1"))
            val result = session.startTurn(TurnInput.text("Run ping")).await()
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertEquals("Pong complete.", result.finalResponse)
            runtime.shutdown()
            store1.close()

            val store2 = FlogSessionStore(dir.absolutePath)
            val treeId = TreeId(session.id.value)
            val view = TrajectoryProjector().projectSession(store2, treeId, session.id)
            assertEquals("Real Turn", view.title)
            val turn = view.turns.single()
            assertEquals(2, turn.modelRounds)
            assertEquals(1, turn.toolCalls.size)
            assertEquals("COMPLETED", turn.toolCalls.single().status)
            assertTrue(turn.usage.inputTokens >= 100)

            val json = Json.parseToJsonElement(MetricsExportV1.exportSessionJson(store2, treeId, session.id)).jsonObject
            val totals = json["totals"]!!.jsonObject
            assertEquals("metrics-export.v1", json["schemaVersion"]!!.jsonPrimitive.content)
            assertEquals(2, totals["modelRounds"]!!.jsonPrimitive.int)
            assertEquals(1, totals["toolCallCount"]!!.jsonPrimitive.int)
            assertEquals(0, totals["failedToolCallCount"]!!.jsonPrimitive.int)
            assertEquals(130, totals["totalTokens"]!!.jsonPrimitive.int)
            assertEquals(2, (json["rounds"]!! as JsonArray).size)
            assertTrue(json["latency"]!!.jsonObject["modelDurationMsTotal"]!!.jsonPrimitive.content.toLong() >= 0L)
            store2.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun realDiskFlogIntegratesCodingHookFactoryAndBoardCasAcrossReopen() = runTest {
        val dir = Files.createTempDirectory("agent-kit-hardening-").toFile()
        try {
            var rounds = 0
            val codingModel = fourRoundCodingModel { rounds++ }
            val store1 = FlogSessionStore(dir.absolutePath)
            val runtime1 = DefaultAgentRuntime(store1, RuntimeConfig(modelClient = codingModel, defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL))
            val session = runtime1.createSession(SessionOptions(title = "Coding Flog"))
            val binding = TurnExecutionBinding(
                toolProviders = listOf(codingToolProvider()),
                completionHookFactory = CodingVerificationHook.factory(),
                requestId = "flog-req-1",
            )
            val res1 = session.startTurn(TurnInput.text("Fix Main.kt"), binding = binding).await()
            assertEquals(TurnStatus.COMPLETED, res1.status)
            assertEquals("Verified and done.", res1.finalResponse)
            assertEquals(4, rounds)

            val board = BoardService(store1, BoardService.contributionSubmitter { _, c -> runtime1.contributeExtension(session.id, c) }, clock = { 500L })
            assertTrue(board.createTask(TreeId(session.id.value), "b-1", "Verify", createdBy = "agent") is BoardMutationResult.Applied)
            runtime1.shutdown()
            store1.close()

            val store2 = FlogSessionStore(dir.absolutePath)
            val runtime2 = DefaultAgentRuntime(store2, RuntimeConfig(modelClient = codingModel))
            val replay = runtime2.openSession(session.id).startTurn(TurnInput.text("Fix Main.kt"), binding = TurnExecutionBinding(requestId = "flog-req-1")).await()
            assertEquals(res1.turnId, replay.turnId)
            assertEquals("Verified and done.", replay.finalResponse)
            assertEquals(4, rounds)
            runtime2.shutdown()
            store2.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun fourRoundCodingModel(nextRound: () -> Int): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            when (nextRound()) {
                0 -> emit(ModelEvent.ToolCall("c-edit", "edit_file", """{"path":"src/Main.kt"}"""))
                1 -> emit(ModelEvent.TextDelta("Edited file."))
                2 -> emit(ModelEvent.ToolCall("c-test", "exec_command", """{"command":"pytest"}"""))
                else -> emit(ModelEvent.TextDelta("Verified and done."))
            }
            emit(ModelEvent.Completed)
        }
    }

    private fun codingToolProvider(): ToolProvider = object : ToolProvider {
        override val providerId = "workspace"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(
            ToolDescriptor("edit_file", "Edit file", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
            ToolDescriptor("exec_command", "Run command", """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) =
            ToolCallResult(true, """{"ok":true,"exit_code":0}""")
    }
}
