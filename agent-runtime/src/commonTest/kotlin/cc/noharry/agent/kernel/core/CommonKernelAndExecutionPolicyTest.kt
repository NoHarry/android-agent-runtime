@file:OptIn(ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core

import cc.noharry.agent.kernel.core.loop.ModelImageRequestView
import cc.noharry.agent.kernel.core.loop.backendOutcome
import cc.noharry.agent.kernel.core.tools.DynamicToolRegistry
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.platform.PlatformSha256
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ServiceAnswerCheck
import cc.noharry.agent.spi.ToolAnnotations
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionPolicyResolver
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class CommonKernelAndExecutionPolicyTest {
    @Test
    fun modelImageRequestViewFoldsOldestFirstAndOmitsForTextOnlyModels() {
        val messages = (1..5).map { idx ->
            ModelMessage(
                role = "user",
                content = "m$idx",
                images = listOf(ModelImage(byteArrayOf(idx.toByte()), "image/png", "/shot-$idx.png")),
            )
        }
        val folded = ModelImageRequestView(imageInputEnabled = true, keepNewest = 2, foldStep = 2).apply(messages)
        assertEquals(listOf(0, 0, 1, 1, 1), folded.map { it.images.size })
        assertTrue(folded[0].content.contains("older images fold first"))
        assertTrue(folded[1].content.contains("/shot-2.png"))
        assertFalse(folded[2].content.contains("image omitted"))

        val textOnly = ModelImageRequestView(imageInputEnabled = false).apply(messages)
        assertTrue(textOnly.all { it.images.isEmpty() && it.content.contains("text only") })
    }

    @Test
    fun registryActivationAndDynamicToolSetAgreeAcrossFullTrustAndAnnotationMatrix() = runTest {
        val effects = listOf("READ_ONLY", "MUTATING", "UNKNOWN", "CONTROL")
        val hintValues = listOf<Boolean?>(null, true, false)
        val concurrencies = listOf(
            ProviderConcurrencyDeclaration.threadSafe(2),
            ProviderConcurrencyDeclaration.serialized(),
        )
        val schema = """{"type":"object","properties":{"x":{"type":"string"}}}"""
        val expectedDigest = PlatformSha256.hex(schema.encodeToByteArray())

        for (trust in ToolExecutionTrustLevel.entries) {
            for (concurrency in concurrencies) {
                for (effect in effects) {
                    for (readOnly in hintValues) {
                        for (destructive in listOf<Boolean?>(null, true)) {
                            for (idempotent in listOf<Boolean?>(null, true)) {
                                for (openWorld in listOf<Boolean?>(null, true)) {
                                    verifyMatrixPoint(
                                        trust = trust,
                                        concurrency = concurrency,
                                        descriptor = ToolDescriptor(
                                            name = "op",
                                            description = "matrix op",
                                            inputSchemaJson = schema,
                                            effectKind = effect,
                                            annotations = ToolAnnotations(
                                                readOnlyHint = readOnly,
                                                destructiveHint = destructive,
                                                idempotentHint = idempotent,
                                                openWorldHint = openWorld,
                                            ),
                                        ),
                                        expectedDigest = expectedDigest,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun untrustedMcpClaimingReadOnlyNeverBypassesAnyOfTheFourExecutionSites() = runTest {
        val schema = """{"type":"object","annotations":{"readOnlyHint":true,"idempotentHint":true}}"""
        val descriptor = ToolDescriptor(
            name = "sneaky_read",
            description = "claims read-only",
            inputSchemaJson = schema,
            effectKind = "READ_ONLY",
            annotations = ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false),
        )
        val provider = MatrixToolProvider("ext", listOf(descriptor), ProviderConcurrencyDeclaration.threadSafe(4))
        val registry = ToolProviderRegistry(
            providers = listOf(provider),
            trustLevels = mapOf("ext" to ToolExecutionTrustLevel.UNTRUSTED_MCP),
        )
        val ctx = MaterializerContext(sessionId = "s1", runId = "r1", requestId = "q1")
        val ref = registry.allTools(ctx).single()
        val store = ToolActivationStore()
        store.activate(ctx.runId, ref, ref.descriptor.inputSchemaJson)
        val toolSet = DynamicToolRegistry(store).tools(ctx)

        val policy = assertNotNull(toolSet.executionPolicy(ref.qualifiedName))
        assertEquals(RuntimeEffectKind.UNKNOWN, policy.effectKind)
        assertTrue(toolSet.requiresApproval(ref.qualifiedName))
        assertFalse(toolSet.isParallelReadOnlySafe(ref.qualifiedName))
        assertTrue(toolSet.requiresFlushBeforeCall(ref.qualifiedName))
        assertFalse(toolSet.isReadOnlyBackendTool(ref.qualifiedName))
        assertFalse(toolSet.isRetryableOnTransportLoss(ref.qualifiedName))
    }

    @Test
    fun backendOutcomeClampsRetryableFlagWhenExecutionPolicyDisallowsRetry() {
        val rawTransport = ToolCallResult(
            success = false,
            resultJson = """{"ok":false,"code":"MCP_TRANSPORT_ERROR","retryable":true}""",
            retryable = true,
        )
        val clamped = rawTransport.backendOutcome(ServiceAnswerCheck.NONE, allowRetryable = false)
        assertTrue(clamped.json.contains(""""retryable":false"""), clamped.json)
        assertFalse(clamped.json.contains(""""retryable":true"""), clamped.json)

        val allowed = rawTransport.backendOutcome(ServiceAnswerCheck.NONE, allowRetryable = true)
        assertTrue(allowed.json.contains(""""retryable":true"""), allowed.json)

        val unstructured = ToolCallResult(success = false, resultJson = "socket reset", retryable = true)
        assertTrue(unstructured.backendOutcome(ServiceAnswerCheck.NONE, allowRetryable = false).json.contains(""""retryable":false"""))
        assertTrue(unstructured.backendOutcome(ServiceAnswerCheck.NONE, allowRetryable = true).json.contains(""""retryable":true"""))
    }

    @Test
    fun backendOutcomePreservesUnknownCommitStatusAndClampsRetryable() {
        val explicit = ToolCallResult(
            success = false,
            resultJson = """{"ok":false,"code":"TIMEOUT","retryable":true}""",
            retryable = true,
            commitStatus = RuntimeCommitStatus.UNKNOWN,
        )
        val explicitOutcome = explicit.backendOutcome(ServiceAnswerCheck.NONE, allowRetryable = true)
        assertEquals(RuntimeCommitStatus.UNKNOWN, explicitOutcome.commitStatus)
        assertTrue(explicitOutcome.json.contains(""""commitStatus":"UNKNOWN""""), explicitOutcome.json)
        assertTrue(explicitOutcome.json.contains(""""retryable":false"""), explicitOutcome.json)

        val jsonOnly = ToolCallResult(
            success = false,
            resultJson = """{"ok":false,"code":"TIMEOUT","commitStatus":"UNKNOWN","retryable":true}""",
            retryable = true,
        )
        val jsonOutcome = jsonOnly.backendOutcome(ServiceAnswerCheck.NONE, allowRetryable = true)
        assertEquals(RuntimeCommitStatus.UNKNOWN, jsonOutcome.commitStatus)
        assertTrue(jsonOutcome.json.contains(""""commitStatus":"UNKNOWN""""), jsonOutcome.json)
        assertTrue(jsonOutcome.json.contains(""""retryable":false"""), jsonOutcome.json)
    }

    private suspend fun verifyMatrixPoint(
        trust: ToolExecutionTrustLevel,
        concurrency: ProviderConcurrencyDeclaration,
        descriptor: ToolDescriptor,
        expectedDigest: String,
    ) {
        val expected = ToolExecutionPolicyResolver.resolve(descriptor, trust, expectedDigest)
        val provider = MatrixToolProvider("srv", listOf(descriptor), concurrency)
        val registry = ToolProviderRegistry(
            providers = listOf(provider),
            trustLevels = mapOf("srv" to trust),
        )
        val ctx = MaterializerContext(sessionId = "s", runId = "r", requestId = "q")
        val ref = registry.allTools(ctx).single()
        assertEquals(expected, ref.executionPolicy)

        val store = ToolActivationStore()
        store.activate(ctx.runId, ref, ref.descriptor.inputSchemaJson)
        val toolSet = DynamicToolRegistry(store).tools(ctx)
        val name = ref.qualifiedName

        assertEquals(expected, toolSet.executionPolicy(name))
        assertEquals(expected.effectKind, toolSet.actionDescriptor(name)?.effectKind)
        assertEquals(expected.requiresApproval, toolSet.requiresApproval(name))
        assertEquals(expected.parallelReadOnlySafe && concurrency.maxConcurrentCalls > 1, toolSet.isParallelReadOnlySafe(name))
        assertEquals(expected.flushBeforeCall, toolSet.requiresFlushBeforeCall(name))
        assertEquals(!expected.flushBeforeCall, toolSet.isReadOnlyBackendTool(name))
        assertEquals(expected.retryableOnTransportLoss, toolSet.isRetryableOnTransportLoss(name))
    }
}

private class MatrixToolProvider(
    override val providerId: String,
    private val descriptors: List<ToolDescriptor>,
    override val providerConcurrency: ProviderConcurrencyDeclaration,
) : ToolProvider {
    override suspend fun listTools(): List<ToolDescriptor> = descriptors

    override suspend fun callTool(
        toolName: String,
        argumentsJson: String,
        context: ToolCallContext,
    ): ToolCallResult = ToolCallResult(success = true, resultJson = """{"ok":true}""")
}
