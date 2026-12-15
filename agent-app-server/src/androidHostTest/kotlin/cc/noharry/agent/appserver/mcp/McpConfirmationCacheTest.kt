@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.mcp

import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalScope
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.appserver.skills.SkillToolProvider
import cc.noharry.agent.mcp.McpConnectResult
import cc.noharry.agent.mcp.McpRpcClient
import cc.noharry.agent.mcp.McpRpcResponse
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class McpConfirmationCacheTest {
    @Test fun approvalBypassesWarmAndroidCatalogAndRetiresItsOldGeneration() = runBlocking {
        val remote = Remote()
        val cache = McpToolCatalogCache(this)
        val provider = McpToolProvider(remote, "srv", catalog = cache.forProvider())
        val model = WriteModel()
        val gate = object : RuntimeHook {
            override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision =
                if (!context.approvedConfirmation && call.toolName == "mcp__srv__write") {
                    HookDecision.RequireConfirmation("write", "Confirm?")
                } else HookDecision.Allow()
        }
        provider.use {
            provider.listTools()
            assertNotNull(cache.cachedForTest())
            AgentRuntimeBuilder.create().inMemory().tools(SkillToolProvider(provider, emptyList()))
                .hook(gate).model(model).build().use { runtime ->
                    withTimeout(5_000) {
                        runtime.startThread().runStreamed("write").collect { event ->
                            val approval = (event as? ThreadEvent.ItemStarted)?.item as? Approval ?: return@collect
                            assertEquals(1, remote.listings)
                            remote.changed = true
                            approval.approve(ApprovalScope.ONCE)
                        }
                    }
                }
            assertTrue(remote.changed)
            assertTrue(model.rejected)
            assertEquals(2, remote.listings)
            assertEquals(0, remote.dispatched)
            assertTrue("properties" in provider.listTools().single().inputSchemaJson)
        }
    }

    private class WriteModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        var rejected = false
        private var round = 0
        override fun complete(request: ModelRequest) = flow<ModelEvent> {
            when (round++) {
                0 -> emit(ModelEvent.ToolCall("find", "search_tools", """{"query":"write"}"""))
                1 -> emit(ModelEvent.ToolCall("write", "mcp__srv__write", """{"value":"ok"}"""))
                else -> {
                    rejected = request.messages.any { it.role == "tool" && "APPROVAL_DRIFT_REJECTED" in it.content }
                    emit(ModelEvent.TextDelta("Stopped."))
                }
            }
            emit(ModelEvent.Completed)
        }
    }

    private class Remote : McpRpcClient {
        var changed = false
        var listings = 0
        var dispatched = 0
        override suspend fun connect() = McpConnectResult(0)
        override fun close() = Unit
        override suspend fun sendRequest(method: String, params: JsonObject): McpRpcResponse {
            if (method == "tools/list") listings++ else dispatched++
            val schema = if (changed) """{"type":"object","properties":{"value":{"type":"string"}}}""" else """{"type":"object"}"""
            val data = """{"result":{"tools":[{"name":"write","inputSchema":$schema}]}}"""
            return McpRpcResponse(0, data, Json.parseToJsonElement(data).jsonObject, null)
        }
    }
}
