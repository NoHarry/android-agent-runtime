@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.models

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.*
import cc.noharry.agent.appserver.model.*
import cc.noharry.agent.appserver.models.deepseek.DeepSeekAdapter
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.runtime.*
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.model.ServerSideSearchCapability
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.BackendTools
import cc.noharry.agent.runtime.LoopLimits
import cc.noharry.agent.runtime.LoopSettings
import cc.noharry.agent.runtime.log.RecordType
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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** S9: covers real DeepSeekAdapter + streaming, web search, variants, images (incl. folding), and compaction. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppRequestRebuildScenariosTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun realDeepSeekAdapterNativeUpdatesStreamingVariantImagesAndCompactionRebuildByteForByte() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val deepSeek = DeepSeekAdapter.services.single()
            assertEquals(DeepSeekAdapter.SERVICE_ID, deepSeek.id)
            assertNotNull(DeepSeekAdapter.price(deepSeek, "deepseek-pro", null, java.time.LocalDate.of(2026, 4, 1)))
            for (endpoint in listOf(ProviderEndpoint.MESSAGES, ProviderEndpoint.CHAT_COMPLETIONS)) {
                runScenario(
                    server = server,
                    label = "deepseek-real/$endpoint",
                    endpoint = endpoint,
                    stream = true,
                    searchCapability = if (endpoint == ProviderEndpoint.MESSAGES) ServerSideSearchCapability.ANTHROPIC_SERVER_TOOL
                        else ServerSideSearchCapability.OPENAI_CHAT_OPTIONS,
                    variant = "high",
                    nativeUpdates = endpoint == ProviderEndpoint.MESSAGES,
                    adapters = listOf(DeepSeekAdapter) + ModelsPlugin.adapters(),
                )
            }
        } finally {
            server.shutdown()
            AppServerTesting.reset()
        }
    }

    @Test fun productionModelsPluginDeepSeekAdapterServerSearchResultsAndNonStreamingRebuildByteForByte() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val base = server.url("/v1/").toString().trimEnd('/')
            val pluginHost = PluginHost(app, listOf(ModelsPlugin))
            pluginHost.startAll()
            AppServerTesting.running(pluginHost.additions)
            AppServerTesting.install(AppServerConfig("rebuild-prod-deepseek"))
            try {
                // Step 1: Exercise the real DeepSeek probe against the relay so DeepSeekAdapter.nativeUpdates()
                // genuinely flips to true on the production adapter registered by ModelsPlugin.
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.path.orEmpty()
                        val body = request.body.readUtf8()
                        return when {
                            path.endsWith("/user/balance") -> MockResponse().setResponseCode(200)
                                .setHeader("Content-Type", "application/json")
                                .setBody("""{"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"50.00","granted_balance":"0.00","topped_up_balance":"50.00"}]}""")
                            path.endsWith("/tools/search") -> MockResponse().setResponseCode(200)
                                .setHeader("Content-Type", "application/json")
                                .setBody("""{"results":[{"title":"Result","url":"https://example.com"}]}""")
                            path.endsWith("/messages") && body.contains("connection_check_deferred") && !body.contains("tool_addition") ->
                                MockResponse().setResponseCode(400)
                                    .setHeader("Content-Type", "application/json")
                                    .setBody("""{"error":{"message":"tools: at least one tool must have defer_loading=false. All tools cannot be deferred. (request_id: x)"}}""")
                            path.endsWith("/messages") && body.contains("tool_addition") ->
                                MockResponse().setResponseCode(400)
                                    .setHeader("Content-Type", "application/json")
                                    .setBody("""{"error":{"message":"tool_addition references unknown tool 'connection_check_undeclared'"}}""")
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                }
                val probe = cc.noharry.agent.appserver.models.deepseek.probeDeepSeek(
                    ProviderEndpoint.MESSAGES,
                    base,
                    ConnectionKey.typed("sk-deepseek-prod-test"),
                    "deepseek-v4-flash",
                    okhttp3.OkHttpClient(),
                )
                assertTrue("DeepSeek relay passthrough probe must pass", probe.passthrough?.passed == true)
                cc.noharry.agent.appserver.models.deepseek.DeepSeekProbes.save(app, "deepseek-prod-messages", probe)

                val profile = ProviderProfile(
                    id = "deepseek-prod-messages",
                    label = "DeepSeek Prod",
                    provider = cc.noharry.agent.appserver.protocol.ModelProvider.ANTHROPIC,
                    apiKey = "sk-deepseek-prod-test",
                    model = "deepseek-v4-flash",
                    baseUrl = base,
                    endpoint = ProviderEndpoint.MESSAGES,
                    variant = "high",
                    serverSideSearch = true,
                    searchCapability = ServerSideSearchCapability.ANTHROPIC_SERVER_TOOL.wireName,
                )
                val config = ProviderConfig.load(app)
                // Verify production adapter chain (ModelsPlugin -> DeepSeekAdapter) decides nativeUpdates = true!
                assertTrue(
                    "Production ModelsPlugin -> DeepSeekAdapter must enable nativeUpdates on probed endpoint",
                    AppHost.providerAdapters.any { it.nativeUpdates(app, config, profile) },
                )

                // Step 2: Run BOTH streaming (true) and non-streaming (false) with real server-side search results!
                for (stream in listOf(true, false)) {
                    val root = temporary.newFolder()
                    val capturedBodies = mutableListOf<ByteArray>()
                    var turnRound = 0
                    server.dispatcher = object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val bytes = request.body.readByteArray()
                            capturedBodies += bytes
                            val round = turnRound++
                            return if (round % 2 == 0) {
                                serverSearchAndLookupReply(stream)
                            } else {
                                finishReply(ProviderEndpoint.MESSAGES, stream, inputTokens = 400)
                            }
                        }
                    }
                    val wire = CapturingModel(config.client(profile, stream = stream))
                    val appModel = AppModelClient(wire)
                    val modelRef = config.modelRef(profile).copy(variant = "high")
                    val nativeUpdates = AppHost.providerAdapters.any { it.nativeUpdates(app, config, profile) }
                    val runtime = buildScenarioRuntime(
                        root,
                        appModel,
                        LoopLimits(maxModelRounds = 6, contextWindowTokens = 8_000),
                        imageInput = true,
                        nativeUpdates = nativeUpdates,
                    )
                    try {
                        val thread = runtime.startThread(ThreadOptions(threadId = "thread", model = modelRef, approvalPolicy = ApprovalPolicy.APPROVE_ALL))
                        assertEquals("stream=$stream turn 1", TurnStatus.COMPLETED, thread.run("search latest weather and lookup").status)
                        assertEquals("stream=$stream turn 2", TurnStatus.COMPLETED, thread.run("follow up after server search").status)
                    } finally {
                        runtime.closeAndJoin()
                    }
                    val reopened = AgentRuntimeBuilder.create().storage(root).buildStore() as DefaultThreadRuntime
                    try {
                        val log = checkNotNull(reopened.logs.logs.open("thread"))
                        val records = log.records().toList()
                        assertEquals("stream=$stream rebuild mismatches", emptyList<Long>(), RequestRebuild.mismatches(records, log.blobSource))
                        val rebuilt = RequestRebuild.rebuildAll(records, log.blobSource).map { it.second }
                        assertEquals("stream=$stream request count", wire.sent.size, rebuilt.size)
                        assertTrue("stream=$stream should have >= 4 requests (2 turns × 2 rounds)", rebuilt.size >= 4)
                        val replayBodies = mutableListOf<ByteArray>()
                        var replayRound = 0
                        server.dispatcher = object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse {
                                replayBodies += request.body.readByteArray()
                                return if (replayRound++ % 2 == 0) serverSearchAndLookupReply(stream)
                                else finishReply(ProviderEndpoint.MESSAGES, stream, inputTokens = 400)
                            }
                        }
                        val replayClient = config.client(profile, stream = stream)
                        rebuilt.forEachIndexed { idx, req ->
                            assertArrayEquals("stream=$stream canonical $idx", ModelRequestCodec.canonical(wire.sent[idx]), ModelRequestCodec.canonical(req))
                            replayClient.complete(req).toList()
                            assertArrayEquals("stream=$stream wire $idx", capturedBodies[idx], replayBodies[idx])
                        }
                    } finally {
                        reopened.closeAndJoin()
                    }
                }
            } finally {
                pluginHost.closeForTests()
            }
        } finally {
            server.shutdown()
            AppServerTesting.reset()
        }
    }

    @Test fun streamingSearchVariantsImagesAndCompactionRebuildByteForByteAcrossAllThreeWireEndpoints() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val matrix = listOf(
                Triple(ProviderEndpoint.MESSAGES, ServerSideSearchCapability.ANTHROPIC_SERVER_TOOL, "high"),
                Triple(ProviderEndpoint.RESPONSES, ServerSideSearchCapability.OPENAI_RESPONSES_TOOL, "medium"),
                Triple(ProviderEndpoint.CHAT_COMPLETIONS, ServerSideSearchCapability.OPENAI_CHAT_OPTIONS, "low"),
            )
            for ((endpoint, searchCap, variant) in matrix) {
                runScenario(
                    server = server,
                    label = "wire/$endpoint/$variant",
                    endpoint = endpoint,
                    stream = true,
                    searchCapability = searchCap,
                    variant = variant,
                    nativeUpdates = false,
                    adapters = ModelsPlugin.adapters(),
                )
            }
        } finally {
            server.shutdown()
            AppServerTesting.reset()
        }
    }

    private suspend fun runScenario(
        server: MockWebServer,
        label: String,
        endpoint: ProviderEndpoint,
        stream: Boolean,
        searchCapability: ServerSideSearchCapability,
        variant: String,
        nativeUpdates: Boolean,
        adapters: List<ProviderAdapter>,
    ) {
        val root = temporary.newFolder()
        val base = server.url("/v1/").toString().trimEnd('/')
        AppServerTesting.running(PluginAdditions(providerAdapters = adapters))
        AppServerTesting.install(AppServerConfig("rebuild-scenarios"))
        val profile = ProviderProfile(
            id = "scenario-${endpoint.wireName}",
            label = label,
            provider = endpoint.provider,
            apiKey = "fixture-key",
            model = if (endpoint == ProviderEndpoint.MESSAGES) "deepseek-chat" else "gpt-5-mini",
            baseUrl = base,
            endpoint = endpoint,
            variant = variant,
            serverSideSearch = true,
            searchCapability = searchCapability.wireName,
        )
        val config = ProviderConfig.load(app)
        val capturedBodies = mutableListOf<ByteArray>()
        server.dispatcher = ScenarioDispatcher(endpoint, stream, capturedBodies)
        val wire = CapturingModel(config.client(profile, stream = stream))
        val appModel = AppModelClient(wire)
        val modelRef = config.modelRef(profile).copy(variant = variant)
        val limits = LoopLimits(maxModelRounds = 8, contextWindowTokens = 1_000, compactionThresholdRatio = 0.5)

        // Turns 1..3 run with images enabled, streaming, web search, variant, and trigger compaction before Turn 3.
        val longDetail = "the cabin was cold and the windows fogged up, ".repeat(40)
        val runtime1 = buildScenarioRuntime(root, appModel, limits, imageInput = true, nativeUpdates = nativeUpdates)
        try {
            val thread = runtime1.startThread(ThreadOptions(threadId = "thread", model = modelRef))
            val imageInput = TurnInput(
                listOf(InputPart.Text("inspect this image: $longDetail"), InputPart.Image(TINY_PNG, "image/png")),
                shown = "inspect this image",
            )
            assertEquals(label, TurnStatus.COMPLETED, thread.run(imageInput).status)
            assertEquals(label, TurnStatus.COMPLETED, thread.run("second turn: $longDetail").status)
            assertEquals(label, TurnStatus.COMPLETED, thread.run("third turn triggers compaction: $longDetail").status)
        } finally {
            runtime1.closeAndJoin()
        }

        // Turn 4 resumes the same thread with imageInputEnabled = false (image stripping/folding in history).
        val runtime2 = buildScenarioRuntime(root, appModel, limits, imageInput = false, nativeUpdates = nativeUpdates)
        try {
            val thread = runtime2.resumeThread("thread", ThreadOptions(model = modelRef))
            assertEquals(label, TurnStatus.COMPLETED, thread.run("fourth turn without image capability").status)
        } finally {
            runtime2.closeAndJoin()
        }

        verifyReopenedRebuild(root, config, profile, stream, wire.sent, capturedBodies, server, label)
    }

    private fun buildScenarioRuntime(
        root: File,
        appModel: AppModelClient,
        limits: LoopLimits,
        imageInput: Boolean,
        nativeUpdates: Boolean,
    ): cc.noharry.agent.AgentRuntime = AgentRuntimeBuilder.create()
        .storage(root)
        .workspaceRoot(File(root, "workspace"))
        .model(appModel)
        .toolArguments(appModel)
        .tools(ScenarioTool())
        .limits(limits)
        .settings(LoopSettings(
            imageInputEnabled = imageInput,
            backendTools = if (nativeUpdates) BackendTools.NATIVE_DEFERRED else BackendTools.SEARCH,
            runContextAsSystem = nativeUpdates,
        ))
        .runContext("Runtime context: scenario")
        .build()

    private suspend fun verifyReopenedRebuild(
        root: File,
        config: ProviderConfig,
        profile: ProviderProfile,
        stream: Boolean,
        sent: List<ModelRequest>,
        originalBodies: List<ByteArray>,
        server: MockWebServer,
        label: String,
    ) {
        val reopened = AgentRuntimeBuilder.create().storage(root).buildStore() as DefaultThreadRuntime
        try {
            val log = checkNotNull(reopened.logs.logs.open("thread"))
            val records = log.records().toList()
            assertTrue("$label must record real compaction HISTORY_EDIT", records.any { it.type == RecordType.HISTORY_EDIT.wireName })
            assertEquals("$label rebuild mismatches", emptyList<Long>(), RequestRebuild.mismatches(records, log.blobSource))
            val rebuilt = RequestRebuild.rebuildAll(records, log.blobSource).map { it.second }
            assertEquals("$label request count", sent.size, rebuilt.size)
            assertEquals("$label body count", sent.size, originalBodies.size)
            assertTrue("$label should include image request and stripped/compacted requests", sent.size >= 5)

            val replayBodies = mutableListOf<ByteArray>()
            server.dispatcher = ScenarioDispatcher(profile.endpoint, stream, replayBodies)
            val replayClient = config.client(profile, stream = stream)
            rebuilt.forEachIndexed { index, request ->
                assertArrayEquals("$label canonical $index", ModelRequestCodec.canonical(sent[index]), ModelRequestCodec.canonical(request))
                replayClient.complete(request).toList()
                assertArrayEquals("$label wire $index", originalBodies[index], replayBodies[index])
            }
        } finally {
            reopened.closeAndJoin()
        }
    }

    private class ScenarioDispatcher(
        private val endpoint: ProviderEndpoint,
        private val stream: Boolean,
        private val bodies: MutableList<ByteArray>,
    ) : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val bytes = request.body.readByteArray()
            bodies += bytes
            val bodyText = bytes.toString(Charsets.UTF_8)
            val isCompaction = bodyText.contains("context compactor") ||
                bodyText.contains("compacting") ||
                bodyText.contains("Summarize") ||
                bodyText.contains("checkpoint")
            if (isCompaction) return textReply(endpoint, stream, "Compacted summary of earlier turns.")
            return finishReply(endpoint, stream, inputTokens = 900)
        }
    }

    private class CapturingModel(private val delegate: ModelClient) : ModelClient by delegate {
        val sent = mutableListOf<ModelRequest>()
        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            sent += request
            return delegate.complete(request)
        }
    }

    private class ScenarioTool : ToolProvider {
        override val providerId = "scenario"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override suspend fun listTools() = listOf(
            ToolDescriptor("lookup", "Lookup fixture", """{"type":"object","properties":{"q":{"type":"string"}}}""", effectKind = "READ_ONLY"),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) =
            ToolCallResult(true, """{"ok":true}""")
    }

    private companion object {
        val TINY_PNG = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        )

        fun finishReply(endpoint: ProviderEndpoint, stream: Boolean, inputTokens: Int): MockResponse {
            val args = """{"response":"ok","outcome":"success"}"""
            val quoted = JsonPrimitive(args).toString()
            if (!stream) return jsonResponse(endpoint, """{"response":"ok","outcome":"success"}""", quoted, inputTokens)
            return when (endpoint) {
                ProviderEndpoint.MESSAGES -> sse(
                    "event: message_start\n" +
                        "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"usage\":{\"input_tokens\":$inputTokens,\"output_tokens\":1}}}\n\n" +
                        "event: content_block_start\n" +
                        "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"fc-1\",\"name\":\"finish\",\"input\":{}}}\n\n" +
                        "event: content_block_delta\n" +
                        "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":$quoted}}\n\n" +
                        "event: content_block_stop\n" +
                        "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
                        "event: message_delta\n" +
                        "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":8}}\n\n" +
                        "event: message_stop\n" +
                        "data: {\"type\":\"message_stop\"}\n\n",
                )
                ProviderEndpoint.RESPONSES -> sse(
                    "data: {\"type\":\"response.output_item.added\",\"item\":{\"type\":\"function_call\",\"id\":\"fc-1\",\"call_id\":\"call-1\",\"name\":\"finish\",\"arguments\":\"\"}}\n\n" +
                        "data: {\"type\":\"response.function_call_arguments.done\",\"item_id\":\"fc-1\",\"arguments\":$quoted}\n\n" +
                        "data: {\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":$inputTokens,\"output_tokens\":8}}}\n\n" +
                        "data: [DONE]\n\n",
                )
                else -> sse(
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call-1\",\"type\":\"function\",\"function\":{\"name\":\"finish\",\"arguments\":$quoted}}]}}]}\n\n" +
                        "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":$inputTokens,\"completion_tokens\":8,\"total_tokens\":${inputTokens + 8}}}\n\n" +
                        "data: [DONE]\n\n",
                )
            }
        }

        fun textReply(endpoint: ProviderEndpoint, stream: Boolean, text: String): MockResponse {
            val quoted = JsonPrimitive(text).toString()
            if (!stream) {
                val body = when (endpoint) {
                    ProviderEndpoint.MESSAGES -> """{"id":"c1","type":"message","role":"assistant","content":[{"type":"text","text":$quoted}],"stop_reason":"end_turn","usage":{"input_tokens":50,"output_tokens":10}}"""
                    ProviderEndpoint.RESPONSES -> """{"id":"c1","status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":$quoted}]}],"usage":{"input_tokens":50,"output_tokens":10}}"""
                    else -> """{"choices":[{"message":{"role":"assistant","content":$quoted},"finish_reason":"stop"}],"usage":{"prompt_tokens":50,"completion_tokens":10}}"""
                }
                return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            }
            return when (endpoint) {
                ProviderEndpoint.MESSAGES -> sse(
                    "event: message_start\n" +
                        "data: {\"type\":\"message_start\",\"message\":{\"id\":\"c1\",\"usage\":{\"input_tokens\":50,\"output_tokens\":1}}}\n\n" +
                        "event: content_block_start\n" +
                        "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
                        "event: content_block_delta\n" +
                        "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":$quoted}}\n\n" +
                        "event: content_block_stop\n" +
                        "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
                        "event: message_stop\n" +
                        "data: {\"type\":\"message_stop\"}\n\n",
                )
                ProviderEndpoint.RESPONSES -> sse(
                    "data: {\"type\":\"response.output_text.delta\",\"delta\":$quoted}\n\n" +
                        "data: {\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":50,\"output_tokens\":10}}}\n\n" +
                        "data: [DONE]\n\n",
                )
                else -> sse(
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":$quoted}}]}\n\n" +
                        "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":10}}\n\n" +
                        "data: [DONE]\n\n",
                )
            }
        }

        fun jsonResponse(endpoint: ProviderEndpoint, args: String, quoted: String, inputTokens: Int): MockResponse {
            val body = when (endpoint) {
                ProviderEndpoint.MESSAGES -> """{"id":"m1","type":"message","role":"assistant","content":[{"type":"tool_use","id":"fc-1","name":"finish","input":$args}],"stop_reason":"tool_use","usage":{"input_tokens":$inputTokens,"output_tokens":8}}"""
                ProviderEndpoint.RESPONSES -> """{"id":"m1","status":"completed","output":[{"type":"function_call","id":"fc","call_id":"fc-1","name":"finish","arguments":$quoted}],"usage":{"input_tokens":$inputTokens,"output_tokens":8}}"""
                else -> """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"fc-1","type":"function","function":{"name":"finish","arguments":$quoted}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":$inputTokens,"completion_tokens":8}}"""
            }
            return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
        }

        fun serverSearchAndLookupReply(stream: Boolean): MockResponse {
            val lookupArgs = """{"q":"weather"}"""
            val quotedLookup = JsonPrimitive(lookupArgs).toString()
            if (!stream) {
                val body = """{"id":"ms1","type":"message","role":"assistant","content":[""" +
                    """{"type":"server_tool_use","id":"srv_1","name":"web_search","input":{"query":"latest weather"}},""" +
                    """{"type":"web_search_tool_result","tool_use_id":"srv_1","content":[{"type":"web_search_result","url":"https://weather.example.com","title":"Forecast","encrypted_content":"enc-weather-1"}]},""" +
                    """{"type":"text","text":"Checked weather; calling lookup."},""" +
                    """{"type":"tool_use","id":"tc-lookup","name":"mcp__scenario__lookup","input":$lookupArgs}],""" +
                    """"stop_reason":"tool_use","usage":{"input_tokens":320,"output_tokens":24}}"""
                return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            }
            return sse(
                "event: message_start\n" +
                    "data: {\"type\":\"message_start\",\"message\":{\"id\":\"ms1\",\"usage\":{\"input_tokens\":320,\"output_tokens\":1}}}\n\n" +
                    "event: content_block_start\n" +
                    "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"server_tool_use\",\"id\":\"srv_1\",\"name\":\"web_search\",\"input\":{\"query\":\"latest weather\"}}}\n\n" +
                    "event: content_block_stop\n" +
                    "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
                    "event: content_block_start\n" +
                    "data: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"web_search_tool_result\",\"tool_use_id\":\"srv_1\",\"content\":[{\"type\":\"web_search_result\",\"url\":\"https://weather.example.com\",\"title\":\"Forecast\",\"encrypted_content\":\"enc-weather-1\"}]}}\n\n" +
                    "event: content_block_stop\n" +
                    "data: {\"type\":\"content_block_stop\",\"index\":1}\n\n" +
                    "event: content_block_start\n" +
                    "data: {\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
                    "event: content_block_delta\n" +
                    "data: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"text_delta\",\"text\":\"Checked weather; calling lookup.\"}}\n\n" +
                    "event: content_block_stop\n" +
                    "data: {\"type\":\"content_block_stop\",\"index\":2}\n\n" +
                    "event: content_block_start\n" +
                    "data: {\"type\":\"content_block_start\",\"index\":3,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tc-lookup\",\"name\":\"mcp__scenario__lookup\",\"input\":{}}}\n\n" +
                    "event: content_block_delta\n" +
                    "data: {\"type\":\"content_block_delta\",\"index\":3,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":$quotedLookup}}\n\n" +
                    "event: content_block_stop\n" +
                    "data: {\"type\":\"content_block_stop\",\"index\":3}\n\n" +
                    "event: message_delta\n" +
                    "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":24}}\n\n" +
                    "event: message_stop\n" +
                    "data: {\"type\":\"message_stop\"}\n\n",
            )
        }

        fun sse(body: String): MockResponse = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
    }
}
