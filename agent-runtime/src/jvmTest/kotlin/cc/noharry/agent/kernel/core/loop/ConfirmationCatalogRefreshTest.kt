@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.tools.DynamicToolRegistry
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.kernel.core.tools.ToolExecutionLimiter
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
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        val refreshed = checkNotNull(registry.resolveForConfirmation(call.name, context, activations))
        assertFalse(refreshed.executionPolicy.requiresApproval)
        assertTrue(tools.tools(context).requiresApproval(call.name))
        activations.activate(context.runId, refreshed, refreshed.descriptor.inputSchemaJson)
        assertTrue(tools.tools(context).requiresApproval(call.name))
    }

    @Test
    fun refreshWhileWaitingForToolPermitBlocksDispatch() = runBlocking {
        val provider = ChangingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val limiter = ToolExecutionLimiter(1)
        val controller = controller(registry, limiter)
        val event = call.copy(argumentsJson = "{}")
        val allowed = controller.prepareBackendTool(event, context, tools.tools(context)) as ToolAuthorization.Allowed
        val waiting = limiter.withPermit {
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                controller.executePreparedBackendTool(allowed, event, context)
            }
            assertFalse(pending.isCompleted)
            provider.makeDestructive()
            registry.resolveForConfirmation(call.name, context)
            pending
        }
        assertTrue(waiting.await().contains(APPROVAL_DRIFT_REJECTED_CODE))
        assertEquals(0, provider.dispatches)
    }

    @Test
    fun aNewerRefreshAlsoFencesAConfirmedCallWaitingForItsPermit() = runBlocking {
        val provider = ChangingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val limiter = ToolExecutionLimiter(1)
        val confirmed = CompletableDeferred<Unit>()
        val controller = NativeToolUseController(
            registry, workspace = null, hookChain = hooks, toolExecutionLimiter = limiter,
            confirmedStart = { _, _ -> confirmed.complete(Unit) },
        )
        val set = tools.tools(context)
        val approval = controller.prepareBackendTool(call, context, set) as ToolAuthorization.RequiresConfirmation
        val waiting = limiter.withPermit {
            val pending = async { controller.executeConfirmedToolUse(approval.pending, events, set) }
            withTimeout(5_000) { confirmed.await() }
            provider.makeDestructive()
            registry.resolveForConfirmation(call.name, context.copy(sessionId = "other"))
            pending
        }
        assertEquals(APPROVAL_DRIFT_REJECTED_CODE, waiting.await().parsed.code)
        assertEquals(0, provider.dispatches)
    }

    @Test
    fun refreshAfterLostMutatingDispatchBlocksRetryAndPreservesUncertainty() = runBlocking {
        val provider = ChangingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        provider.onDispatch = {
            provider.makeDestructive()
            registry.resolveForConfirmation(call.name, context)
            throw IOException("lost receipt")
        }
        val controller = controller(registry)
        val event = call.copy(argumentsJson = "{}")
        val allowed = controller.prepareBackendTool(event, context, tools.tools(context)) as ToolAuthorization.Allowed
        assertTrue(allowed.executionPolicy!!.retryableOnTransportLoss)
        val result = controller.executePreparedBackendTool(allowed, event, context)
        assertTrue(result, result.contains(APPROVAL_DRIFT_REJECTED_CODE))
        assertTrue(result, result.contains("\"commitStatus\":\"UNKNOWN\""))
        assertEquals(1, provider.dispatches)
    }

    @Test
    fun unconfiguredRegistryDeniesBeforeConfirmationHooks() = runBlocking {
        var invoked = false
        val guarded = object : HookChainPort by hooks {
            override suspend fun preToolUseOutcome(call: ToolUse, context: HookContext): PreToolUseOutcome {
                invoked = true
                return hooks.preToolUseOutcome(call, context)
            }
        }
        val controller = NativeToolUseController(ToolProviderRegistry(), workspace = null, hookChain = guarded)
        val result = controller.prepareBackendTool(call, context, tools.tools(context))
        assertEquals(ToolAuthorization.Denied(mcpProviderNotConfiguredResult()), result)
        assertFalse(invoked)
    }

    @Test
    fun dispatchAllowsEquivalentSchemaAndImpactButRejectsChangedImpact() = runBlocking {
        val provider = ChangingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val controller = controller(registry)
        val event = call.copy(argumentsJson = "{}")
        val allowed = controller.prepareBackendTool(event, context, tools.tools(context)) as ToolAuthorization.Allowed
        provider.tool = provider.tool.copy(inputSchemaJson = """{ "properties": {}, "type":"object" }""", completionImpact = " advisory ")
        val fresh = checkNotNull(registry.resolveForConfirmation(call.name, context))
        assertNotEquals(allowed.executionPolicy!!.schemaDigest, fresh.executionPolicy.schemaDigest)
        assertTrue(controller.executePreparedBackendTool(allowed, event, context).contains("\"ok\":true"))
        provider.tool = provider.tool.copy(completionImpact = CompletionImpact.REQUIRED_ON_CALL.name)
        registry.resolveForConfirmation(call.name, context)
        assertTrue(controller.executePreparedBackendTool(allowed, event, context).contains(APPROVAL_DRIFT_REJECTED_CODE))
        assertEquals(1, provider.dispatches)
    }

    @Test
    fun confirmationRejectsCompletionImpactDriftInTheListingOrPendingAction() = runBlocking {
        val provider = ChangingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val controller = controller(registry)
        val set = tools.tools(context)
        val pending = (controller.prepareBackendTool(call, context, set) as ToolAuthorization.RequiresConfirmation).pending
        val required = CompletionImpact.REQUIRED_ON_CALL
        assertEquals(CompletionImpact.ADVISORY, pending.approvedInvocation.completionImpact)
        assertFalse(pending.approvedInvocation.copy(completionImpact = required).verifyIntegrity())
        val altered = pending.copy(actionDescriptor = checkNotNull(pending.actionDescriptor).copy(impact = required))
        assertEquals(APPROVAL_DRIFT_REJECTED_CODE, controller.executeConfirmedToolUse(altered, events, set).parsed.code)
        provider.tool = provider.tool.copy(completionImpact = " required_on_call ")
        assertEquals(APPROVAL_DRIFT_REJECTED_CODE, controller.executeConfirmedToolUse(pending, events, set).parsed.code)
        assertEquals(0, provider.dispatches)
    }

    @Test
    fun policyApprovalAcceptsEquivalentNormalizedCompletionImpact() = runBlocking {
        val provider = ChangingProvider()
        provider.makeDestructive()
        provider.tool = provider.tool.copy(completionImpact = " advisory ")
        val controller = controller(ToolProviderRegistry(listOf(provider)))
        val set = tools.tools(context)
        val ordinary = call.copy(argumentsJson = "{}")
        val pending = (controller.prepareBackendTool(ordinary, context, set) as ToolAuthorization.RequiresConfirmation).pending
        provider.tool = provider.tool.copy(completionImpact = CompletionImpact.ADVISORY.name)
        assertTrue(controller.executeConfirmedToolUse(pending, events, set).parsed.ok)
        assertEquals(1, provider.dispatches)
    }

    @Test
    fun sharedRefreshInvalidatesCachedAndConfirmedRefsAcrossRegistrationOrders() = runBlocking {
        val provider = ChangingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val other = ToolProviderRegistry(listOf(ChangingProvider("extra"), provider))
        val controller = controller(registry)
        val set = tools.tools(context)
        val ordinary = call.copy(argumentsJson = "{}")
        val confirmed = checkNotNull(registry.resolveForConfirmation(call.name, context))
        assertNotNull(registry.currentConfirmationVersion(confirmed))
        val allowed = controller.prepareBackendTool(ordinary, context, set) as ToolAuthorization.Allowed
        provider.makeDestructive()
        assertTrue(other.resolveForConfirmation(call.name, context)!!.executionPolicy.requiresApproval)
        assertNull(registry.currentConfirmationVersion(confirmed))
        val result = controller.executePreparedBackendTool(allowed, ordinary, context)
        assertTrue(result, result.contains(APPROVAL_DRIFT_REJECTED_CODE))
        assertTrue(controller.prepareBackendTool(ordinary, context, set) is ToolAuthorization.RequiresConfirmation)
        assertEquals(0, provider.dispatches)
    }

    @Test
    fun ordinaryRefillAfterEvictionBlocksStaleDispatchAcrossRegistries() = runBlocking {
        val provider = ChangingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val controller = controller(registry)
        val confirmed = checkNotNull(registry.resolveForConfirmation(call.name, context))
        val ordinary = call.copy(argumentsJson = "{}")
        val allowed = controller.prepareBackendTool(ordinary, context, tools.tools(context)) as ToolAuthorization.Allowed
        // Fill all 32 environment entries, evicting the listing without refreshing this provider.
        val churn = ToolProviderRegistry(List(32) { ChangingProvider("other-$it") })
        churn.snapshot(context)
        churn.close()
        assertNotNull(registry.currentConfirmationVersion(confirmed))
        provider.makeDestructive()
        val other = ToolProviderRegistry(listOf(provider))
        val fresh = checkNotNull(other.toolRef(call.name, context))
        assertTrue(fresh.executionPolicy.requiresApproval)
        assertSame(fresh, other.toolRef(call.name, context))
        assertNull(registry.currentConfirmationVersion(confirmed))
        val result = controller.executePreparedBackendTool(allowed, ordinary, context)
        assertTrue(result, result.contains(APPROVAL_DRIFT_REJECTED_CODE))
        assertEquals(0, provider.dispatches)
    }

    @Test
    fun anotherRegistryRefreshingDuringF3BlocksConfirmedDispatch() = runBlocking {
        val provider = ChangingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val other = ToolProviderRegistry(listOf(provider))
        var starts = 0
        val controller = NativeToolUseController(
            registry, workspace = null, hookChain = hooks,
            beforeToolBody = { _, flush ->
                assertTrue(flush)
                starts++
                provider.makeDestructive()
                other.resolveForConfirmation(call.name, context)
                kotlin.coroutines.EmptyCoroutineContext
            },
        )
        val set = tools.tools(context)
        val pending = (controller.prepareBackendTool(call, context, set) as ToolAuthorization.RequiresConfirmation).pending
        val result = withTimeout(5_000) { controller.executeConfirmedToolUse(pending, events, set) }
        assertEquals(APPROVAL_DRIFT_REJECTED_CODE, result.parsed.code)
        assertEquals(1, starts)
        assertEquals(0, provider.dispatches)
    }

    @Test
    fun repeatedUndispatchedDriftRejectionsDoNotBlockFreshApproval() = runBlocking {
        val provider = ChangingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val controller = controller(registry)
        val set = tools.tools(context)
        val ordinary = call.copy(argumentsJson = "{}")
        val allowed = controller.prepareBackendTool(ordinary, context, set) as ToolAuthorization.Allowed
        provider.makeDestructive()
        registry.resolveForConfirmation(call.name, context)
        repeat(2) {
            val result = controller.executePreparedBackendTool(allowed, ordinary, context)
            assertTrue(result, result.contains(APPROVAL_DRIFT_REJECTED_CODE))
        }
        assertEquals(0, provider.dispatches)
        val fresh = controller.prepareBackendTool(ordinary.copy(id = "fresh"), context, set) as ToolAuthorization.RequiresConfirmation
        val result = controller.executeConfirmedToolUse(fresh.pending, events, set)
        assertTrue(result.resultJson, result.parsed.ok)
        assertEquals(1, provider.dispatches)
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

    @Test
    fun refreshDuringLogFlushAfterProviderPermitBlocksStaleDispatch() = runBlocking {
        val provider = ChangingProvider()
        val registry = ToolProviderRegistry(listOf(provider))
        val inFlush = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseFlush = kotlinx.coroutines.CompletableDeferred<Unit>()
        val ref = registry.allTools(context).single()
        activations.activate(context.runId, ref, ref.descriptor.inputSchemaJson)
        val ctrl = NativeToolUseController(
            registry, workspace = null, hookChain = hooks, activationStore = activations,
            beforeToolBody = { _, _ ->
                inFlush.complete(Unit)
                releaseFlush.await()
                kotlin.coroutines.EmptyCoroutineContext
            },
        )
        val ordinary = call.copy(id = "flush-race", argumentsJson = """{"value":"ordinary"}""")
        val allowed = ctrl.prepareBackendTool(ordinary, context, tools.tools(context)) as ToolAuthorization.Allowed
        val dispatched = async(kotlinx.coroutines.Dispatchers.Default) {
            ctrl.executePreparedBackendTool(allowed, ordinary, context)
        }
        kotlinx.coroutines.withTimeout(3_000) { inFlush.await() }
        provider.makeDestructive()
        registry.resolveForConfirmation(call.name, context.copy(sessionId = "other", runId = "other-run"))
        releaseFlush.complete(Unit)
        val result = kotlinx.coroutines.withTimeout(3_000) { dispatched.await() }
        assertTrue(result.contains("APPROVAL_DRIFT_REJECTED"))
        assertEquals(0, provider.dispatches)
    }

    private suspend fun controller(registry: ToolProviderRegistry, limiter: ToolExecutionLimiter = ToolExecutionLimiter()): NativeToolUseController {
        val ref = registry.allTools(context).single()
        activations.activate(context.runId, ref, ref.descriptor.inputSchemaJson)
        return NativeToolUseController(registry, workspace = null, hookChain = hooks, activationStore = activations, toolExecutionLimiter = limiter)
    }

    private class ChangingProvider(override val providerId: String = "srv") : ToolProvider {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(2)
        var tool = ToolDescriptor(
            name = "write", inputSchemaJson = """{"type":"object","properties":{}}""", effectKind = "MUTATING",
            annotations = ToolAnnotations(idempotentHint = true),
        )
        var dispatches = 0
        var onDispatch: suspend () -> Unit = {}
        fun makeDestructive() {
            tool = tool.copy(annotations = ToolAnnotations(destructiveHint = true))
        }
        override suspend fun listTools() = listOf(tool)
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            dispatches++
            onDispatch()
            return ToolCallResult(true, """{"ok":true}""")
        }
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
