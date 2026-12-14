@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.appserver.console.fixtureProfile
import cc.noharry.agent.appserver.console.fixtureProviderConfig
import cc.noharry.agent.appserver.console.noopDiagnostics
import cc.noharry.agent.appserver.evidence.readLoggedRunEvidence
import cc.noharry.agent.appserver.mcp.McpHttpClients
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.appserver.trajectory.appSessionEventLogRoot
import cc.noharry.agent.mcp.McpHttpClient
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.runtime.AppServerTranscriptAccess
import cc.noharry.agent.runtime.ProtocolRules
import cc.noharry.agent.runtime.SubagentLauncher
import cc.noharry.agent.runtime.Subagents
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RuntimeBuilderLifecycleTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val createdServerIds = mutableListOf<String>()

    @After
    fun tearDown() {
        AppHost.install(runs = RunAddOns.NONE, builtIns = BuiltInFeatures.NONE, simulatedModel = null)
        createdServerIds.forEach { McpHttpClients.close(it) }
        createdServerIds.clear()
    }

    @Test
    fun buildRuntimeWithEnabledMcpServerPreservesDefaultThreadRuntimeIdentity() = runBlocking {
        val sessionId = "runtime-builder-identity"
        appSessionEventLogRoot(context, sessionId).deleteRecursively()
        val server = enabledMcpServer("lifecycle-mcp", "http://127.0.0.1:1/mcp")
        val client = McpHttpClients.get(context, server)
        assertEquals(0, listenerCount(client))
        AppHost.install(builtIns = BuiltInFeatures.NONE, simulatedModel = { finishModel("mcp-ok") })
        val children = testSubagents()
        val runtime = buildTestRuntime(sessionId, listOf(providerState(server)), children)
        try {
            assertEquals("DefaultThreadRuntime", runtime.javaClass.simpleName)
            assertEquals(1, listenerCount(client))
            assertEquals("plain", AppServerTranscriptAccess.view(runtime)("plain"))
            runtime.startThread(ThreadOptions(threadId = sessionId)).run("hello", TurnOptions(turnId = "turn-1"))
            val items = AppServerTranscriptAccess.items(runtime, sessionId, setOf("turn-1"))
            assertTrue(items.isNotEmpty())
            val evidence = readLoggedRunEvidence(runtime, sessionId, "turn-1")
            assertNotNull(evidence)
            assertEquals("mcp-ok", evidence!!.finalResponse)
            assertEquals("COMPLETED", evidence.finalStatus)
            val hidden = AppServerTranscriptAccess.resumeHiddenThread(runtime, "hidden-external")
            assertEquals("hidden-external", hidden.id)
        } finally {
            runtime.closeAndJoin()
            assertEquals(0, listenerCount(client))
            children.closeAndJoin()
            appSessionEventLogRoot(context, sessionId).deleteRecursively()
        }
    }

    @Test
    fun buildRuntimeReleasesCreatedMcpProvidersWhenToolWrappingThrows() = runBlocking {
        val sessionId = "runtime-builder-wrap-fail"
        appSessionEventLogRoot(context, sessionId).deleteRecursively()
        val first = enabledMcpServer("mcp-first", "http://127.0.0.1:2/mcp")
        val second = enabledMcpServer("mcp-second", "http://127.0.0.1:3/mcp")
        val firstClient = McpHttpClients.get(context, first)
        val secondClient = McpHttpClients.get(context, second)
        assertEquals(0, listenerCount(firstClient))
        assertEquals(0, listenerCount(secondClient))
        val seen = mutableListOf<String>()
        AppHost.install(
            builtIns = BuiltInFeatures.NONE,
            runs = object : RunAddOns {
                override fun toolWrapper(context: Context, sessionContext: String, simulated: Boolean): (ToolProvider) -> ToolProvider = { provider ->
                    if (provider is McpToolProvider) {
                        seen += provider.serverId
                        if (provider.serverId == first.id) assertEquals(1, listenerCount(firstClient))
                        if (provider.serverId == second.id) {
                            assertEquals(1, listenerCount(secondClient))
                            error("forced toolWrapper failure")
                        }
                    }
                    provider
                }
            },
        )
        val children = testSubagents()
        try {
            val failure = runCatching {
                buildTestRuntime(sessionId, listOf(providerState(first), providerState(second)), children)
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals("forced toolWrapper failure", failure?.message)
            assertEquals(listOf(first.id, second.id), seen)
            assertEquals(0, listenerCount(firstClient))
            assertEquals(0, listenerCount(secondClient))
        } finally {
            children.closeAndJoin()
            appSessionEventLogRoot(context, sessionId).deleteRecursively()
        }
    }

    @Test
    fun buildRuntimeReleasesCreatedMcpProvidersWhenPostProviderStageThrows() = runBlocking {
        val sessionId = "runtime-builder-post-fail"
        appSessionEventLogRoot(context, sessionId).deleteRecursively()
        val server = enabledMcpServer("mcp-post", "http://127.0.0.1:4/mcp")
        val client = McpHttpClients.get(context, server)
        assertEquals(0, listenerCount(client))
        AppHost.install(
            builtIns = BuiltInFeatures.NONE,
            runs = object : RunAddOns {
                override fun protocolRules(): ProtocolRules {
                    assertEquals(1, listenerCount(client))
                    error("forced protocolRules failure")
                }
            },
        )
        val children = testSubagents()
        try {
            val failure = runCatching {
                buildTestRuntime(sessionId, listOf(providerState(server)), children)
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals("forced protocolRules failure", failure?.message)
            assertEquals(0, listenerCount(client))
        } finally {
            children.closeAndJoin()
            appSessionEventLogRoot(context, sessionId).deleteRecursively()
        }
    }

    private fun buildTestRuntime(sessionId: String, mcpProviders: List<McpProviderState>, children: Subagents) = buildRuntime(
        context = context,
        config = fixtureProviderConfig(),
        requestedProfile = fixtureProfile(),
        streamEnabled = false,
        useSimulatedModel = true,
        workspaceRoot = appWorkspaceRoot(context),
        sessionEventLogRoot = appSessionEventLogRoot(context, sessionId),
        sessionContext = "",
        evidenceRecorder = null,
        diagnostics = noopDiagnostics(context),
        mcpProviders = mcpProviders,
        sessionId = sessionId,
        subagents = children,
        carried = emptySet(),
    )

    private fun enabledMcpServer(id: String, url: String): McpServer {
        createdServerIds += id
        McpHttpClients.close(id)
        return McpServer(id = id, label = id, kind = McpServerKind.HTTP, enabled = true, url = url)
    }

    private fun providerState(server: McpServer) = McpProviderState(
        id = server.id,
        label = server.label,
        enabled = true,
        server = server,
    )

    private fun testSubagents() = Subagents(launcher = SubagentLauncher { error("unused child runtime") })

    private fun finishModel(reply: String) = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        override fun complete(request: ModelRequest) = flowOf(
            ModelEvent.ToolCall("finish", "finish", """{"response":"$reply","outcome":"success"}"""),
            ModelEvent.Completed,
        )
    }

    private fun listenerCount(client: McpHttpClient): Int {
        val streamable = client.asMcpClient()
        val field = streamable.javaClass.getDeclaredField("listeners").apply { isAccessible = true }
        return (field.get(streamable) as List<*>).size
    }
}
