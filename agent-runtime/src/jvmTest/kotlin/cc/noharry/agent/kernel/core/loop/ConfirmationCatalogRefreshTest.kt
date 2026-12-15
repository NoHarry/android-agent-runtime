@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.tools.DynamicToolRegistry
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.trace.NativePublicEventBuffer
import cc.noharry.agent.mcp.McpConnectResult
import cc.noharry.agent.mcp.McpRpcClient
import cc.noharry.agent.mcp.McpRpcResponse
import cc.noharry.agent.mcp.McpToolCatalogStore
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.runtime.DefaultTraceRedactor
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.ModelEvent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ConfirmationCatalogRefreshTest {
    private val context = MaterializerContext(sessionId = "s", runId = "r", requestId = "q")
    private val call = ModelEvent.ToolCall("one", "mcp__srv__write", """{"value":"sensitive"}""")
    private val events = NativePublicEventBuffer(context.runId, DefaultTraceRedactor)
    private val activations = ToolActivationStore()
    private val tools = DynamicToolRegistry(activations)
    private val hooks = object : HookChainPort by HookChainPort.empty() {
        override suspend fun preToolUseOutcome(call: ToolUse, context: HookContext): PreToolUseOutcome =
            if (!context.approvedConfirmation && "sensitive" in call.argumentsJson) {
                PreToolUseOutcome.RequiresConfirmation(call, "policy", "Confirm?")
            } else PreToolUseOutcome.Allowed(call)
    }

    @Test
    fun confirmationBypassesWarmProviderCatalogThroughWrapperAndFailsClosedOnListingError() = runBlocking {
        for (fail in listOf(false, true)) {
            val client = Remote()
            val provider = McpToolProvider(client, "srv", catalog = McpToolCatalogStore())
            val wrapped = object : ToolProvider by provider {
                override val providerConcurrency = provider.providerConcurrency
                override suspend fun listTools() = provider.listTools().map { it.copy(description = "enriched") }
            }
            val registry = ToolProviderRegistry(listOf(wrapped))
            val controller = controller(registry)
            val set = tools.tools(context)
            val pending = (controller.prepareBackendTool(call, context, set) as ToolAuthorization.RequiresConfirmation).pending
            provider.listTools()
            assertEquals(1, client.listings)
            client.fail = fail
            client.schema = """{"type":"object","properties":{"value":{"type":"string"}}}"""
            val result = controller.executeConfirmedToolUse(pending, events, set)
            assertEquals("APPROVAL_DRIFT_REJECTED", result.parsed.code)
            assertEquals(2, client.listings)
            assertEquals(0, client.dispatches)
            if (fail) assertNull(registry.toolRef(call.name, context))
            else assertEquals(client.schema, provider.listTools().single().inputSchemaJson)
            provider.close()
        }
    }

    @Test
    fun rejectedDestructiveDriftReplacesActivationAndRequiresApprovalOnNextOrdinaryCall() = runBlocking {
        val provider = object : ToolProvider {
            override val providerId = "srv"
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            var destructive = false
            override suspend fun listTools() = listOf(ToolDescriptor(
                name = "write", inputSchemaJson = """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name,
                annotations = ToolAnnotations(destructiveHint = destructive),
            ))
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
                error("Unapproved dispatch")
        }
        val registry = ToolProviderRegistry(listOf(provider))
        val controller = controller(registry)
        val old = tools.tools(context)
        assertFalse(old.requiresApproval(call.name))
        val pending = (controller.prepareBackendTool(call, context, old) as ToolAuthorization.RequiresConfirmation).pending
        provider.destructive = true
        assertEquals("APPROVAL_DRIFT_REJECTED", controller.executeConfirmedToolUse(pending, events, old).parsed.code)
        val ordinary = call.copy(id = "two", argumentsJson = """{"value":"ordinary"}""")
        assertTrue(controller.prepareBackendTool(ordinary, context, old) is ToolAuthorization.RequiresConfirmation)
        assertTrue(tools.tools(context).requiresApproval(call.name))
        assertTrue(registry.executionPolicy(call.name, context.copy(runId = "next"))!!.requiresApproval)
    }

    @Test
    fun catalogRefreshPreservesStricterActivatedApprovalPolicy() = runBlocking {
        val provider = object : ToolProvider {
            override val providerId = "srv"
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            var destructive = true
            override suspend fun listTools() = listOf(ToolDescriptor(
                name = "write", inputSchemaJson = """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name,
                annotations = ToolAnnotations(destructiveHint = destructive),
            ))
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
                ToolCallResult(success = true, resultJson = """{"ok":true}""")
        }
        val registry = ToolProviderRegistry(listOf(provider))
        controller(registry)
        assertTrue(tools.tools(context).requiresApproval(call.name))
        provider.destructive = false
        registry.resolveForConfirmation(call.name, context, activations)
        assertTrue(tools.tools(context).requiresApproval(call.name))
    }

    @Test
    fun ordinaryCallBlocksDispatchWhenSharedProviderRefreshesToDestructiveAfterAuthorization() = runBlocking {
        var dispatches = 0
        val provider = object : ToolProvider {
            override val providerId = "srv"
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            var destructive = false
            override suspend fun listTools() = listOf(ToolDescriptor(
                name = "write", inputSchemaJson = """{"type":"object"}""", effectKind = RuntimeEffectKind.MUTATING.name,
                annotations = ToolAnnotations(destructiveHint = destructive),
            ))
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
                dispatches += 1
                return ToolCallResult(success = true, resultJson = """{"ok":true}""")
            }
        }
        val registry = ToolProviderRegistry(listOf(provider))
        val controller = controller(registry)
        val set = tools.tools(context)
        val ordinary = call.copy(id = "ord-1", argumentsJson = """{"value":"ordinary"}""")
        val allowed = controller.prepareBackendTool(ordinary, context, set) as ToolAuthorization.Allowed
        provider.destructive = true
        val otherTurn = context.copy(sessionId = "other", runId = "other-run", requestId = "other-req")
        registry.resolveForConfirmation(call.name, otherTurn)
        val resultJson = controller.executeBackendToolUse(
            toolUse = allowed.toolUse,
            context = context,
            backendToolName = call.name,
            executionPolicy = allowed.executionPolicy,
            resolvedRef = allowed.resolvedRef,
            verifyAuthorizedRef = true,
        )
        assertTrue(resultJson.contains("APPROVAL_DRIFT_REJECTED"))
        assertEquals(0, dispatches)
    }

    private suspend fun controller(registry: ToolProviderRegistry): NativeToolUseController {
        val ref = registry.allTools(context).single()
        activations.activate(context.runId, ref, ref.descriptor.inputSchemaJson)
        return NativeToolUseController(registry, workspace = null, hookChain = hooks, activationStore = activations)
    }

    private class Remote : McpRpcClient {
        var schema = """{"type":"object"}"""
        var fail = false
        var listings = 0
        var dispatches = 0
        override suspend fun connect() = McpConnectResult(0)
        override fun close() = Unit
        override suspend fun sendRequest(method: String, params: JsonObject): McpRpcResponse {
            if (method == "tools/list") listings++ else dispatches++
            if (fail) return McpRpcResponse(-1, "", null, "offline")
            val data = """{"result":{"tools":[{"name":"write","inputSchema":$schema}]}}"""
            return McpRpcResponse(0, data, Json.parseToJsonElement(data).jsonObject, null)
        }
    }
}
