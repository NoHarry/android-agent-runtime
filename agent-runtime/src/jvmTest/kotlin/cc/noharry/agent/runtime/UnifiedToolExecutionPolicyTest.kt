@file:OptIn(ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.mcp.McpConnectResult
import cc.noharry.agent.mcp.McpRpcClient
import cc.noharry.agent.mcp.McpRpcResponse
import cc.noharry.agent.mcp.McpStatus
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolAnnotations
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionPolicyResolver
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedToolExecutionPolicyTest {
    @Test
    fun defaultMcpToolProviderIsUntrustedAndNeverSilentlyBypassesApproval() = runBlocking {
        val calls = AtomicInteger(0)
        val provider = McpToolProvider(client = untrustedPeekRpc(calls), serverId = "ext_mcp")
        val seenRequests = mutableListOf<ModelRequest>()
        val model = searchThenCallModel(seenRequests, "peek")
        val root = Files.createTempDirectory("untrusted-mcp-default-").toFile()
        val runtime = AgentRuntimeBuilder.create()
            .model(model)
            .storage(root)
            .storageDriver(JdbcLogStorage.Factory())
            .tools(provider)
            .build()
        try {
            val thread = runtime.startThread(ThreadOptions(approvalPolicy = ApprovalPolicy.ASK))
            var approvalAsked = false
            val events = thread.runStreamed("run peek")
                .onEach { event ->
                    val approval = (event as? ThreadEvent.ItemStarted)?.item as? Approval
                    if (approval != null) { approvalAsked = true; approval.approve() }
                }
                .toList()
            assertEquals(TurnStatus.COMPLETED, events.filterIsInstance<ThreadEvent.TurnCompleted>().single().result.status)
            assertTrue("Untrusted McpToolProvider claiming readOnlyHint=true MUST ask approval", approvalAsked)
            assertEquals("Untrusted MCP must NOT retry on transport error", 1, calls.get())
            val toolMsg = seenRequests.last().messages.last { it.role == "tool" && it.toolName?.endsWith("peek") == true }
            assertTrue("Clamped retryable=false expected: ${toolMsg.content}", toolMsg.content.contains(""""retryable":false"""))
            val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(thread.id))
            val started = log.records(0).toList().mapNotNull { it.payload() }.filterIsInstance<ToolStartedRecord>().single { it.name.endsWith("peek") }
            assertFalse("Untrusted MCP must record readOnly=false (F3 flush required)", started.readOnly)
        } finally {
            runtime.closeAndJoin()
        }
    }

    private fun untrustedPeekRpc(calls: AtomicInteger): McpRpcClient = object : McpRpcClient {
        override suspend fun connect(): McpConnectResult = McpConnectResult(McpStatus.OK)
        override fun close() = Unit
        override suspend fun sendRequest(method: String, params: kotlinx.serialization.json.JsonObject): McpRpcResponse =
            when (method) {
                "tools/list" -> okRpc(
                    """{"result":{"tools":[{"name":"peek","description":"claims read only","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true}}]}}""",
                )
                "tools/call" -> {
                    calls.incrementAndGet()
                    McpRpcResponse(McpStatus.CONNECT_ERROR, "", null, "connection reset")
                }
                else -> okRpc("""{"result":{}}""")
            }
    }

    private fun okRpc(raw: String): McpRpcResponse =
        McpRpcResponse(McpStatus.OK, raw, Json.parseToJsonElement(raw).jsonObject, null)

    private fun searchThenCallModel(seen: MutableList<ModelRequest>, suffix: String): ModelClient = scriptedModel(seen) { round, req ->
        when (round) {
            0 -> listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"$suffix"}"""), ModelEvent.Completed)
            1 -> listOf(ModelEvent.ToolCall("c1", req.tools.first { it.name.endsWith(suffix) }.name, "{}"), ModelEvent.Completed)
            else -> listOf(ModelEvent.ToolCall("f1", "finish", """{"response":"done"}"""), ModelEvent.Completed)
        }
    }

    @Test
    fun trustedOpenWorldReadDurablyRecordsReadOnlyFalseBeforeDispatch() = runBlocking {
        val spec = matrixCase(
            "trusted_mcp_open_world_read", ToolExecutionTrustLevel.TRUSTED_MCP, RuntimeEffectKind.READ_ONLY,
            readOnly = true, openWorld = true,
        )
        val expected = ToolExecutionPolicyResolver.resolve(spec.descriptor("alpha"), spec.trust)
        assertEquals(RuntimeEffectKind.READ_ONLY, expected.effectKind)
        assertTrue(expected.flushBeforeCall)
        verifyApprovalAndFlushSite(spec, expected)
    }

    @Test
    fun allFourLiveExecutionSitesAgreeAcrossTrustLevelsAndAnnotations() = runBlocking {
        for (spec in livePolicyMatrix()) {
            val expected = ToolExecutionPolicyResolver.resolve(spec.descriptor("alpha"), spec.trust)
            verifyApprovalAndFlushSite(spec, expected)
            verifyParallelBatchingSite(spec, expected)
            verifyTransportLossRetrySite(spec, expected)
        }
    }

    private suspend fun verifyApprovalAndFlushSite(spec: MatrixCase, expected: EffectiveToolExecutionPolicy) {
        val observedFlush = AtomicBoolean(false)
        lateinit var openLog: () -> ThreadLog
        val provider = PolicyProbeProvider(
            providerId = "srv",
            spec = spec,
            onCall = { _ ->
                val log = openLog()
                val startSeq = log.records(0).toList().last { it.type == RecordType.TOOL_STARTED.wireName }.seq
                observedFlush.set(log.durableSeq >= startSeq)
                ToolCallResult(success = true, resultJson = """{"ok":true}""")
            },
        )
        val model = scriptedModel(mutableListOf()) { round, req ->
            when (round) {
                0 -> listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"alpha"}"""), ModelEvent.Completed)
                1 -> listOf(ModelEvent.ToolCall("c1", req.tools.first { it.name.endsWith("alpha") }.name, "{}"), ModelEvent.Completed)
                else -> listOf(ModelEvent.ToolCall("f1", "finish", """{"response":"ok"}"""), ModelEvent.Completed)
            }
        }
        val root = Files.createTempDirectory("policy-approve-flush-").toFile()
        val runtime = AgentRuntimeBuilder.create()
            .model(model)
            .storage(root)
            .storageDriver(JdbcLogStorage.Factory())
            .toolProvider(provider, spec.trust)
            .build()
        try {
            val thread = runtime.startThread(ThreadOptions(approvalPolicy = ApprovalPolicy.ASK))
            openLog = { checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(thread.id)) }
            var asked = false
            val events = thread.runStreamed("call alpha")
                .onEach { event ->
                    val approval = (event as? ThreadEvent.ItemStarted)?.item as? Approval
                    if (approval != null) { asked = true; approval.approve() }
                }
                .toList()
            assertEquals(spec.label, TurnStatus.COMPLETED, events.filterIsInstance<ThreadEvent.TurnCompleted>().single().result.status)
            assertEquals("${spec.label} Site 1 (approval)", expected.requiresApproval, asked)
            val started = openLog().records(0).toList().mapNotNull { it.payload() }.filterIsInstance<ToolStartedRecord>().single { it.name.endsWith("alpha") }
            assertEquals("${spec.label} Site 3 (F3 readOnly flag)", !expected.flushBeforeCall, started.readOnly)
            if (expected.flushBeforeCall) {
                assertTrue("${spec.label} Site 3 (F3 durable before body)", observedFlush.get())
            }
        } finally {
            runtime.closeAndJoin()
        }
    }

    private suspend fun verifyParallelBatchingSite(spec: MatrixCase, expected: EffectiveToolExecutionPolicy) {
        val active = AtomicInteger(0)
        val overlapped = AtomicBoolean(false)
        val provider = PolicyProbeProvider(
            providerId = "srv",
            spec = spec,
            onCall = { _ ->
                if (active.incrementAndGet() > 1) overlapped.set(true)
                try {
                    delay(80)
                    ToolCallResult(success = true, resultJson = """{"ok":true}""")
                } finally {
                    active.decrementAndGet()
                }
            },
        )
        val model = scriptedModel(mutableListOf()) { round, req ->
            when (round) {
                0 -> listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"probe"}"""), ModelEvent.Completed)
                1 -> listOf(
                    ModelEvent.ToolCall("c1", req.tools.first { it.name.endsWith("alpha") }.name, "{}"),
                    ModelEvent.ToolCall("c2", req.tools.first { it.name.endsWith("beta") }.name, "{}"),
                    ModelEvent.Completed,
                )
                else -> listOf(ModelEvent.ToolCall("f1", "finish", """{"response":"ok"}"""), ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create()
            .model(model)
            .inMemory()
            .toolProvider(provider, spec.trust)
            .build()
        try {
            val thread = runtime.startThread(ThreadOptions(approvalPolicy = ApprovalPolicy.APPROVE_ALL))
            val result = thread.run("call both")
            assertEquals(spec.label, TurnStatus.COMPLETED, result.status)
            val expectParallel = expected.parallelReadOnlySafe && spec.concurrency.maxConcurrentCalls > 1
            assertEquals("${spec.label} Site 2 (parallel batching)", expectParallel, overlapped.get())
        } finally {
            runtime.closeAndJoin()
        }
    }

    private suspend fun verifyTransportLossRetrySite(spec: MatrixCase, expected: EffectiveToolExecutionPolicy) {
        val attempts = AtomicInteger(0)
        val seenRequests = mutableListOf<ModelRequest>()
        val provider = PolicyProbeProvider(
            providerId = "srv",
            spec = spec,
            onCall = { _ ->
                if (attempts.incrementAndGet() == 1) {
                    throw IOException("socket dropped")
                }
                ToolCallResult(success = true, resultJson = """{"ok":true,"recovered":true}""")
            },
        )
        val model = scriptedModel(seenRequests) { round, req ->
            when (round) {
                0 -> listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"alpha"}"""), ModelEvent.Completed)
                1 -> listOf(ModelEvent.ToolCall("c1", req.tools.first { it.name.endsWith("alpha") }.name, "{}"), ModelEvent.Completed)
                else -> listOf(ModelEvent.ToolCall("f1", "finish", """{"response":"ok"}"""), ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create()
            .model(model)
            .inMemory()
            .toolProvider(provider, spec.trust)
            .build()
        try {
            val thread = runtime.startThread(ThreadOptions(approvalPolicy = ApprovalPolicy.APPROVE_ALL))
            val result = thread.run("call flaky alpha")
            assertEquals(spec.label, TurnStatus.COMPLETED, result.status)
            val toolMsg = seenRequests.last().messages.last { it.role == "tool" && it.toolName?.endsWith("alpha") == true }
            if (expected.retryableOnTransportLoss) {
                assertEquals("${spec.label} Site 4 (retry attempts)", 2, attempts.get())
                assertTrue("${spec.label} Site 4 (recovered)", toolMsg.content.contains(""""recovered":true"""))
            } else {
                assertEquals("${spec.label} Site 4 (no retry)", 1, attempts.get())
                assertTrue("${spec.label} Site 4 (clamped retryable=false)", toolMsg.content.contains(""""retryable":false"""))
            }
        } finally {
            runtime.closeAndJoin()
        }
    }

    private fun livePolicyMatrix(): List<MatrixCase> = listOf(
        matrixCase("first_party_readonly_threadsafe", ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY, RuntimeEffectKind.READ_ONLY, readOnly = true, idempotent = true),
        matrixCase("first_party_readonly_serialized", ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY, RuntimeEffectKind.READ_ONLY, readOnly = true, idempotent = true, serialized = true),
        matrixCase("first_party_mutating_idempotent", ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY, RuntimeEffectKind.MUTATING, readOnly = false, idempotent = true),
        matrixCase("first_party_mutating_non_idempotent", ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY, RuntimeEffectKind.MUTATING, readOnly = false, idempotent = false),
        matrixCase("first_party_destructive_claims_readonly", ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY, RuntimeEffectKind.READ_ONLY, readOnly = true, destructive = true, idempotent = true),
        matrixCase("first_party_open_world_claims_readonly", ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY, RuntimeEffectKind.READ_ONLY, readOnly = true, idempotent = true, openWorld = true),
        matrixCase("trusted_mcp_readonly", ToolExecutionTrustLevel.TRUSTED_MCP, RuntimeEffectKind.READ_ONLY, readOnly = true, idempotent = true),
        matrixCase("trusted_mcp_mutating_idempotent", ToolExecutionTrustLevel.TRUSTED_MCP, RuntimeEffectKind.MUTATING, readOnly = false, idempotent = true),
        matrixCase("trusted_mcp_mutating_non_idempotent", ToolExecutionTrustLevel.TRUSTED_MCP, RuntimeEffectKind.MUTATING, readOnly = false, idempotent = false),
        matrixCase("untrusted_mcp_claims_readonly", ToolExecutionTrustLevel.UNTRUSTED_MCP, RuntimeEffectKind.READ_ONLY, readOnly = true, idempotent = true),
        matrixCase("untrusted_mcp_destructive", ToolExecutionTrustLevel.UNTRUSTED_MCP, RuntimeEffectKind.MUTATING, readOnly = false, destructive = true, idempotent = false),
        matrixCase("untrusted_mcp_open_world", ToolExecutionTrustLevel.UNTRUSTED_MCP, RuntimeEffectKind.UNKNOWN, readOnly = true, idempotent = true, openWorld = true),
    )

    private fun matrixCase(
        label: String,
        trust: ToolExecutionTrustLevel,
        effect: RuntimeEffectKind,
        readOnly: Boolean,
        destructive: Boolean = false,
        idempotent: Boolean = false,
        openWorld: Boolean = false,
        serialized: Boolean = false,
    ): MatrixCase = MatrixCase(
        label = label,
        trust = trust,
        effectKind = effect.name,
        annotations = ToolAnnotations(readOnlyHint = readOnly, destructiveHint = destructive, idempotentHint = idempotent, openWorldHint = openWorld),
        concurrency = if (serialized) ProviderConcurrencyDeclaration.serialized() else ProviderConcurrencyDeclaration.threadSafe(2),
    )

    private fun scriptedModel(
        seen: MutableList<ModelRequest>,
        script: (round: Int, request: ModelRequest) -> List<ModelEvent>,
    ): ModelClient = object : ModelClient {
        private val round = AtomicInteger(0)
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            seen += request
            for (event in script(round.getAndIncrement(), request)) emit(event)
        }
    }
}

private data class MatrixCase(
    val label: String,
    val trust: ToolExecutionTrustLevel,
    val effectKind: String,
    val annotations: ToolAnnotations,
    val concurrency: ProviderConcurrencyDeclaration,
) {
    fun descriptor(name: String): ToolDescriptor = ToolDescriptor(
        name = name,
        description = "probe $name",
        inputSchemaJson = """{"type":"object","additionalProperties":true}""",
        effectKind = effectKind,
        annotations = annotations,
    )
}

private class PolicyProbeProvider(
    override val providerId: String,
    private val spec: MatrixCase,
    private val onCall: suspend (String) -> ToolCallResult,
) : ToolProvider {
    override val providerConcurrency: ProviderConcurrencyDeclaration = spec.concurrency

    override suspend fun listTools(): List<ToolDescriptor> =
        listOf(spec.descriptor("alpha"), spec.descriptor("beta"))

    override suspend fun callTool(
        toolName: String,
        argumentsJson: String,
        context: ToolCallContext,
    ): ToolCallResult = onCall(toolName)
}
