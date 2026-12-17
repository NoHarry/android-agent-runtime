@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.CompactionRequest
import cc.noharry.agent.session.CompactionResult
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.store.MemorySessionStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

class Wave6ARuntimeTest {
    @Test
    fun durableSessionOptionsPersistAndEnforceAcrossRestart() = runTest {
        val store = MemorySessionStore()
        val captured = mutableListOf<ModelRequest>()
        var mutatingExecuted = false
        val mutatingProvider = testProvider("fs", "write_file", readOnly = false) {
            mutatingExecuted = true
            ToolCallResult(true, """{"ok":true}""")
        }
        val model = recordingModel(captured) { req ->
            if (req.messages.none { it.role == "tool" }) {
                listOf(ModelEvent.ToolCall("c1", "write_file", """{"path":"a.txt"}"""), ModelEvent.Completed)
            } else {
                listOf(ModelEvent.TextDelta("blocked"), ModelEvent.Completed)
            }
        }
        val sessionModelRef = ModelRef("openai", "gpt-5.2", "high")
        val runtime1 = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model, toolProviders = listOf(mutatingProvider)))
        val created = runtime1.createSession(
            SessionOptions(
                sessionId = SessionId("s-durable"),
                approvalPolicy = ApprovalPolicy.DENY_ALL,
                instructions = "Always reply in strict JSON.",
                model = sessionModelRef,
            ),
        )
        assertEquals(ApprovalPolicy.DENY_ALL, created.snapshot().summary.approvalPolicy)
        assertEquals("Always reply in strict JSON.", created.snapshot().summary.instructions)
        assertEquals(sessionModelRef, created.snapshot().summary.model)
        runtime1.shutdown()

        val runtime2 = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model, toolProviders = listOf(mutatingProvider)))
        val reopened = runtime2.openSession(SessionId("s-durable"))
        val summary = reopened.snapshot().summary
        assertEquals(ApprovalPolicy.DENY_ALL, summary.approvalPolicy)
        assertEquals("Always reply in strict JSON.", summary.instructions)
        assertEquals(sessionModelRef, summary.model)

        // Attempt to widen approvalPolicy to APPROVE_ALL must NOT bypass durable DENY_ALL.
        val res = reopened.startTurn(
            TurnInput.text("write something"),
            options = TurnOptions(approvalPolicy = ApprovalPolicy.APPROVE_ALL),
            binding = TurnExecutionBinding(reasoningEffort = "max"),
        ).await()
        assertEquals(TurnStatus.COMPLETED, res.status)
        assertFalse(mutatingExecuted, "Durable DENY_ALL must block mutating tool even across restart")
        assertTrue(captured.first().messages.first().content.contains("Always reply in strict JSON."))
        assertEquals(sessionModelRef, captured.first().modelRef)
        assertEquals("max", captured.first().reasoningEffort)
        runtime2.shutdown()
    }

    @Test
    fun maxToolCallsPerTurnEnforcedForSameRoundAndConsecutiveRounds() = runTest {
        val store = MemorySessionStore()
        var executions = 0
        val reader = testProvider("ro", "ping", readOnly = true) {
            executions++
            ToolCallResult(true, """{"n":$executions}""")
        }
        val batchedModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.ToolCall("c1", "ping", "{}"))
                emit(ModelEvent.ToolCall("c2", "ping", "{}"))
                emit(ModelEvent.Completed)
            }
        }
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = batchedModel, toolProviders = listOf(reader)))
        val s1 = runtime.createSession()
        val sameRound = s1.startTurn(
            TurnInput.text("batch"),
            binding = TurnExecutionBinding(maxToolCallsPerTurn = 1),
        ).await()
        assertEquals(TurnStatus.FAILED, sameRound.status)
        assertEquals(RuntimeErrorCode.MODEL_LOOP_BUDGET_EXCEEDED.wireCode, sameRound.error?.code)
        assertEquals(1, executions, "Same-round batch with maxToolCallsPerTurn=1 must execute at most 1 call")

        executions = 0
        var round = 0
        val multiRoundModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                round++
                emit(ModelEvent.ToolCall("r$round", "ping", "{}"))
                emit(ModelEvent.Completed)
            }
        }
        val s2 = runtime.createSession()
        val consecutive = s2.startTurn(
            TurnInput.text("loop"),
            binding = TurnExecutionBinding(modelClient = multiRoundModel, maxToolCallsPerTurn = 1, maxRounds = 5),
        ).await()
        assertEquals(TurnStatus.FAILED, consecutive.status)
        assertEquals(RuntimeErrorCode.MODEL_LOOP_BUDGET_EXCEEDED.wireCode, consecutive.error?.code)
        assertEquals(1, executions, "Consecutive rounds with maxToolCallsPerTurn=1 must execute at most 1 call")
        runtime.shutdown()
    }

    @Test
    fun requiredProviderFailsClosedWhileOptionalProviderDegradesGracefully() = runTest {
        val store = MemorySessionStore()
        var modelCalls = 0
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                modelCalls++
                emit(ModelEvent.TextDelta("ok"))
                emit(ModelEvent.Completed)
            }
        }
        val brokenProvider = object : ToolProvider {
            override val providerId = "playwright"
            override suspend fun initialize(context: ToolInitializeContext) =
                ToolInitializeResult(ToolProviderStatus.FAILED, "connection refused")
            override suspend fun listTools() = emptyList<ToolDescriptor>()
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) =
                ToolCallResult(false, "{}")
        }
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model))
        val s1 = runtime.createSession()
        val failed = s1.startTurn(
            TurnInput.text("browse"),
            binding = TurnExecutionBinding(
                toolProviders = listOf(brokenProvider),
                requiredProviderIds = setOf("playwright"),
            ),
        ).await()
        assertEquals(TurnStatus.FAILED, failed.status)
        assertEquals("MCP_INIT_FAILED", failed.error?.code)
        assertEquals(0, modelCalls, "Model must not run when required provider fails to initialize")

        val ok = s1.startTurn(
            TurnInput.text("chat without optional mcp"),
            binding = TurnExecutionBinding(toolProviders = listOf(brokenProvider)),
        ).await()
        assertEquals(TurnStatus.COMPLETED, ok.status)
        assertEquals(1, modelCalls)
        runtime.shutdown()
    }

    @Test
    fun stickyCompactionWatermarkPreventsRepeatedRecompactionAcrossRounds() = runTest {
        val store = MemorySessionStore()
        var compactionInvocations = 0
        val strategy = CompactionStrategy { req: CompactionRequest ->
            compactionInvocations++
            val summary = ModelMessage(role = "user", content = "[SUMMARY#$compactionInvocations]")
            CompactionResult(messages = listOf(summary), compactedCount = req.messages.size, summaryText = "[SUMMARY#$compactionInvocations]")
        }
        val observedPrompts = mutableListOf<List<ModelMessage>>()
        var round = 0
        val tool = testProvider("ro", "big_read", readOnly = true) {
            val payload = if (round == 1) "X".repeat(300) else "ok-$round"
            ToolCallResult(true, """{"out":"$payload"}""")
        }
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                observedPrompts += request.messages
                round++
                if (round <= 4) {
                    emit(ModelEvent.ToolCall("c$round", "big_read", "{}"))
                } else {
                    emit(ModelEvent.TextDelta("done"))
                }
                emit(ModelEvent.Completed)
            }
        }
        val runtime = DefaultAgentRuntime(
            store,
            RuntimeConfig(
                modelClient = model,
                toolProviders = listOf(tool),
                compactionStrategy = strategy,
                maxHistoryChars = 250,
            ),
        )
        val session = runtime.createSession()
        val res = session.startTurn(TurnInput.text("start")).await()
        assertEquals(TurnStatus.COMPLETED, res.status)
        assertEquals(1, compactionInvocations, "History must compact ONCE and stay pinned across subsequent small rounds")
        // Rounds 2, 3, 4, 5 all start with byte-identical compacted prefix [SUMMARY#1]
        for (idx in 1 until observedPrompts.size) {
            assertEquals("[SUMMARY#1]", observedPrompts[idx].first().content, "Round ${idx + 1} must preserve byte-identical compacted prefix")
        }
        assertTrue(observedPrompts.last().size > observedPrompts[1].size, "Later rounds append new deltas after pinned prefix")
        runtime.shutdown()
    }

    @Test
    fun subagentHostSpawnAndAwaitReturnsChildOutput() = runTest {
        val store = MemorySessionStore()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                emit(ModelEvent.TextDelta("subagent-ok:${request.messages.last().content}"))
                emit(ModelEvent.Completed)
            }
        }
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model))
        val parent = runtime.createSession()
        val spawned = runtime.spawnSubagent(parent.id, callId = "call-1", prompt = "analyze", label = "worker")
        val waited = runtime.awaitSubagent(parent.id, spawned.childSessionId)
        assertNotNull(waited)
        assertEquals(TurnStatus.COMPLETED, waited.status)
        assertEquals("subagent-ok:analyze", waited.output)
        runtime.shutdown()
    }

    @Test
    fun redactTextMasksBothCredentialPatternsAndRegisteredSecrets() = runTest {
        val model = recordingModel(mutableListOf()) { listOf(ModelEvent.TextDelta("ok"), ModelEvent.Completed) }
        val runtime = DefaultAgentRuntime(MemorySessionStore(), RuntimeConfig(modelClient = model))
        val reg = runtime.registerSecrets(explicitShortLiterals = true) { listOf("my-custom-token-99") }
        try {
            val masked = runtime.redactText("Authorization: Bearer sk-synth-1234567890 and custom=my-custom-token-99")
            assertFalse("sk-synth-1234567890" in masked, "Bearer token pattern must be redacted: $masked")
            assertFalse("my-custom-token-99" in masked, "Registered literal secret must be redacted: $masked")
        } finally {
            reg.close()
            runtime.shutdown()
        }
    }

    @Test
    fun turnDeadlineBoundsSlowToolProviderInitialization() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val slowProvider = object : ToolProvider {
            override val providerId = "slow-sse"
            override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult {
                delay(5_000L)
                return ToolInitializeResult(ToolProviderStatus.CONNECTED)
            }
            override suspend fun listTools() = emptyList<ToolDescriptor>()
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = ToolCallResult(true, "{}")
        }
        val model = recordingModel(mutableListOf()) { listOf(ModelEvent.TextDelta("never"), ModelEvent.Completed) }
        val runtime = DefaultAgentRuntime(
            MemorySessionStore(),
            RuntimeConfig(modelClient = model, dispatcher = dispatcher, nowMillis = { testScheduler.currentTime }),
        )
        val session = runtime.createSession()
        val t0 = currentTime
        val res = session.startTurn(
            TurnInput.text("init timeout"),
            binding = TurnExecutionBinding(toolProviders = listOf(slowProvider), deadlineEpochMillis = t0 + 200L),
        ).await()
        val elapsed = currentTime - t0
        assertEquals(TurnStatus.FAILED, res.status)
        assertEquals(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, res.error?.code)
        assertTrue(elapsed < 1_000L, "200ms turn deadline must bound 5000ms provider init, elapsed=${elapsed}ms")
        runtime.shutdown()
    }

    @Test
    fun spawnSubagentInvokesBindingFactoryWithChildIdBeforeChildTurnRuns() = runTest {
        val timeline = mutableListOf<String>()
        val childModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                timeline += "child-model"
                emit(ModelEvent.TextDelta("child-ok"))
                emit(ModelEvent.Completed)
            }
        }
        val rootModel = recordingModel(mutableListOf()) { listOf(ModelEvent.TextDelta("root"), ModelEvent.Completed) }
        val runtime = DefaultAgentRuntime(MemorySessionStore(), RuntimeConfig(modelClient = rootModel))
        val parent = runtime.createSession()
        var captured: List<String>? = null
        val spawned = runtime.spawnSubagent(
            parentSessionId = parent.id,
            callId = "call-bind",
            prompt = "work",
            parentTurnId = cc.noharry.agent.session.TurnId("t-parent-1"),
            bindingFactory = { p, pTurn, c, cTurn ->
                captured = listOf(p.value, pTurn?.value.orEmpty(), c.value, cTurn.value)
                timeline += "binding:${c.value}:${cTurn.value}"
                TurnExecutionBinding(modelClient = childModel)
            },
        )
        val waited = runtime.awaitSubagent(parent.id, spawned.childSessionId)
        assertNotNull(waited)
        assertEquals(TurnStatus.COMPLETED, waited.status)
        assertEquals("child-ok", waited.output)
        val cap = assertNotNull(captured)
        assertEquals(parent.id.value, cap[0])
        assertEquals("t-parent-1", cap[1])
        assertEquals(spawned.childSessionId.value, cap[2])
        assertTrue(cap[3].startsWith("t-1-"))
        assertEquals(listOf("binding:${spawned.childSessionId.value}:${cap[3]}", "child-model"), timeline)
        runtime.shutdown()
    }

    private fun recordingModel(
        sink: MutableList<ModelRequest>,
        handler: (ModelRequest) -> List<ModelEvent>,
    ): ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            sink += request
            handler(request).forEach { emit(it) }
        }
    }

    private fun testProvider(
        id: String,
        toolName: String,
        readOnly: Boolean,
        handler: suspend (String) -> ToolCallResult,
    ): ToolProvider = object : ToolProvider {
        override val providerId = id
        override suspend fun initialize(context: ToolInitializeContext) = ToolInitializeResult(ToolProviderStatus.CONNECTED)
        override suspend fun listTools() = listOf(
            ToolDescriptor(
                name = toolName,
                description = "test",
                inputSchemaJson = """{"type":"object"}""",
                effectKind = if (readOnly) "READ_ONLY" else "MUTATING",
            ),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = handler(argumentsJson)
    }
}
