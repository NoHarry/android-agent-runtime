@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.models

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.*
import cc.noharry.agent.appserver.model.*
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.runtime.*
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.LoopLimits
import cc.noharry.agent.runtime.log.RequestRebuild
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Production provider configuration and app note adapter, across every service and each wire it offers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppRequestRebuildTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun everyAdaptersPreparedRequestsRebuildToTheBytesSentBeforeAndAfterAStoreRestart() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            ServiceCatalog.services.forEach { service ->
                service.endpoints.distinctBy { it.endpoint }.forEach { endpoint -> checkProfile(server, service, endpoint) }
            }
        } finally { server.shutdown(); AppServerTesting.reset() }
    }

    private suspend fun checkProfile(server: MockWebServer, original: ModelService, endpoint: ServiceEndpoint) {
        val root = temporary.newFolder()
        val base = server.url(java.net.URI(endpoint.baseUrl).rawPath.trimEnd('/') + "/").toString().trimEnd('/')
        val service = ModelService(original.id, original.label, listOf(ServiceEndpoint(endpoint.endpoint, base)),
            models = original.models, defaultModel = original.defaultModel)
        val production = ModelsPlugin.adapters()
        assertTrue("production DeepSeekAdapter must be registered", production.any { it === cc.noharry.agent.appserver.models.deepseek.DeepSeekAdapter })
        AppServerTesting.running(PluginAdditions(providerAdapters = listOf(ServiceAdapter(service)) + production))
        AppServerTesting.install(AppServerConfig("request-rebuild", runs = object : RunAddOns {
            override fun toolNote() = ToolNote("note", "Words for the person") { it == "mcp__fixture__read" }
        }))
        val profile = ProviderProfile(original.id, original.label, endpoint.endpoint.provider, "fixture-key",
            original.defaultModel ?: original.models.firstOrNull()?.id ?: "fixture-model", base, endpoint.endpoint,
            serverSideSearch = false)
        val config = ProviderConfig.load(app)
        val wire = CapturingWire(config.client(profile, stream = false))
        val appModel = AppModelClient(wire)
        val tools = FixtureTool()
        val runtime = AgentRuntimeBuilder.create().storage(root).workspaceRoot(File(root, "workspace"))
            .model(appModel).toolArguments(appModel).tools(tools).limits(LoopLimits(modelRetryAttempts = 2,
                retryInitialBackoffMillis = 1, retryMaxBackoffMillis = 1,
                fallbackModels = listOf(ModelRef(profile.provider.wireName, profile.model + "-fallback")))).build()
        val what = "${original.id}/${endpoint.endpoint}"
        try {
            repeat(2) { server.enqueue(MockResponse().setResponseCode(500).setHeader("Content-Type", "application/json")
                .setBody("""{"error":{"message":"temporary fixture failure"}}""")) }
            enqueue(server, endpoint.endpoint, tool = true)
            enqueue(server, endpoint.endpoint, tool = false)
            enqueue(server, endpoint.endpoint, tool = false)
            val thread = runtime.startThread(ThreadOptions(threadId = "thread", model = config.modelRef(profile)))
            assertEquals(what, TurnStatus.COMPLETED, thread.run("read the fixture").status)
            thread.record(RecordedTurn("recorded words", "recorded answer", "voice", forModel = "quoted recorded exchange"))
            assertEquals(what, TurnStatus.COMPLETED, thread.run("continue").status)
            assertEquals(what, listOf("{}"), tools.arguments)
            assertEquals(what, 5, wire.sent.size)
            assertTrue(what, wire.sent.first().tools.single { it.name == "mcp__fixture__read" }.schemaJson.contains("note"))
            assertTrue(what, wire.sent[3].messages.any { it.toolArgumentsJson?.contains("fixture-note") == true })
            assertEquals(what, profile.model + "-fallback", wire.sent[2].modelRef?.modelId)
            assertEquals(what, 2, runtime.diagnostics.querySessionEvents(SessionEventQuery("thread", types = setOf(SessionEventType.MODEL_RETRY))).size)
            val bodies = wire.sent.map { checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).body.readByteArray() }
            runtime.closeAndJoin()
            compareReopened(root, config, profile, wire.sent, bodies, server, what)
        } finally { runtime.closeAndJoin() }
    }

    private suspend fun compareReopened(root: File, config: ProviderConfig, profile: ProviderProfile, sent: List<ModelRequest>,
        bodies: List<ByteArray>, server: MockWebServer, what: String,
    ) {
        val reopened = AgentRuntimeBuilder.create().storage(root).buildStore() as DefaultThreadRuntime
        try {
            val log = checkNotNull(reopened.logs.logs.open("thread"))
            val records = log.records().toList()
            assertEquals(what, emptyList<Long>(), RequestRebuild.mismatches(records, log.blobSource))
            val rebuilt = RequestRebuild.rebuildAll(records, log.blobSource).map { it.second }
            assertEquals(what, sent.size, rebuilt.size)
            rebuilt.forEachIndexed { index, request ->
                assertArrayEquals("$what canonical $index", ModelRequestCodec.canonical(sent[index]), ModelRequestCodec.canonical(request))
                enqueue(server, profile.endpoint, tool = false)
                config.client(profile, stream = false).complete(request).toList()
                assertArrayEquals("$what wire $index", bodies[index], checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).body.readByteArray())
            }
        } finally { reopened.closeAndJoin() }
    }

    private fun enqueue(server: MockWebServer, endpoint: ProviderEndpoint, tool: Boolean) {
        val name = if (tool) "mcp__fixture__read" else "finish"
        val id = if (tool) "read-call" else "finish-call"
        val args = if (tool) """{"note":"fixture-note"}""" else """{"response":"done","outcome":"success"}"""
        val quoted = JsonPrimitive(args).toString()
        val body = when (endpoint) {
            ProviderEndpoint.MESSAGES -> """{"id":"reply","type":"message","role":"assistant","content":[{"type":"tool_use","id":"$id","name":"$name","input":$args}],"stop_reason":"tool_use","usage":{"input_tokens":10,"output_tokens":2}}"""
            ProviderEndpoint.RESPONSES -> """{"id":"reply","status":"completed","output":[{"type":"function_call","id":"fc","call_id":"$id","name":"$name","arguments":$quoted}],"usage":{"input_tokens":10,"output_tokens":2}}"""
            else -> """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"$id","type":"function","function":{"name":"$name","arguments":$quoted}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":2}}"""
        }
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(body))
    }
}

private class CapturingWire(private val delegate: ModelClient) : ModelClient by delegate {
    val sent = mutableListOf<ModelRequest>()
    override fun complete(request: ModelRequest): Flow<ModelEvent> { sent += request; return delegate.complete(request) }
}

private class FixtureTool : ToolProvider, ToolPrefetchProvider {
    override val providerId = "fixture"
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
    val arguments = mutableListOf<String>()
    override suspend fun listTools() = listOf(ToolDescriptor("read", "Read the fixture", """{"type":"object","properties":{}}""", effectKind = "READ_ONLY"))
    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        arguments += argumentsJson
        return ToolCallResult(true, """{"ok":true}""")
    }
    override fun localToolNames(request: ToolPrefetchRequest) = request.tools.map { it.name }
    override val remotePrefetchEnabled = false
    override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace) = emptyList<String>()
}
