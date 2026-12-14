package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.protocol.BalanceAmountView
import cc.noharry.agent.appserver.protocol.BalanceView
import cc.noharry.agent.appserver.protocol.CalendarDate
import cc.noharry.agent.appserver.protocol.ClientCapabilities
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ModelFacts
import cc.noharry.agent.appserver.protocol.ModelPrice
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderConnection
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceBalanceParams
import cc.noharry.agent.appserver.protocol.ServiceCheckParams
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerPlatform
import cc.noharry.agent.appserver.server.CoreAppServerConfig
import cc.noharry.agent.appserver.server.PluginRegistry
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/**
 * Multiplatform integration test proving [CoreModelsPlugin] registers cleanly with `AppServer.start(...)` via
 * `PluginRegistry` and [CoreModelsPlugin.SERVICE_KEY] across JVM, Android Host, and iOS Simulator Arm64.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoreModelsPluginCommonTest {
    @Test
    fun coreModelsPluginPublishesRegistryAndServiceListOverAppServer() = runTest {
        val server = startServer(UnconfinedTestDispatcher(testScheduler))
        try {
            val registry = assertNotNull(server.service(CoreModelsPlugin.SERVICE_KEY))
            assertEquals(14, registry.services.size)
            assertEquals(1_048_576L, registry.facts("relay/deepseek-flash", "https://relay.example.com/v1").contextWindow)
            val overrideFacts = registry.facts("deepseek-flash", "https://api.deepseek.com", mapOf("deepseek-flash" to ModelFacts(contextWindow = 500_000L)))
            assertEquals(500_000L, overrideFacts.contextWindow)
            assertEquals("deepseek-flash", registry.price("relay/deepseek-v4.2-flash", day = CalendarDate(2026, 11, 11))?.pricedAs)

            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            val init = client.connect()
            assertTrue(CoreModelsPlugin.FEATURE_ID in init.serverInfo.features)

            val listed = client.request(ServiceRequests.LIST, Empty).services
            assertEquals(CoreServiceCatalog.services.map { it.id }, listed.map { it.id })
            assertEquals(listOf("zhipu", "dashscope"), listed.filterNot { it.listsModels }.map { it.id })
            assertEquals(mapOf("" to "https://platform.deepseek.com/api_keys"), listed.first { it.id == "deepseek" }.keyPages)
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun coreModelsPluginHandlesBalanceRelayCheckAndToggleLifecycle() = runTest {
        val server = startServer(UnconfinedTestDispatcher(testScheduler))
        try {
            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            client.connect()

            val balance = client.request(ServiceRequests.BALANCE, ServiceBalanceParams("deepseek", apiKey = "sk-test"))
            assertEquals(BalanceView(true, listOf(BalanceAmountView("CNY", "88.00", "80.00", "8.00"))), balance.balance)

            val conn = ProviderConnection("relay-1", "Relay", ModelProvider.ANTHROPIC, ProviderEndpoint.MESSAGES, "sk-relay", "deepseek-flash", "https://relay.example.com/v1")
            val checked = client.request(ServiceRequests.CHECK, ServiceCheckParams("deepseek", conn))
            assertTrue(checked.checked && checked.current && checked.balance?.passed == true && checked.lookup?.passed == true && checked.nativeUpdates?.passed == true)
            assertTrue(client.request(ServiceRequests.CHECKED, ServiceCheckParams("deepseek", conn)).current)
            assertFalse(client.request(ServiceRequests.CHECKED, ServiceCheckParams("deepseek", conn.copy(apiKey = "sk-other"))).current)

            server.plugins.setEnabled(CoreModelsPlugin.PLUGIN_ID, false)
            assertNull(server.service(CoreModelsPlugin.SERVICE_KEY))
            server.plugins.setEnabled(CoreModelsPlugin.PLUGIN_ID, true)
            assertNotNull(server.service(CoreModelsPlugin.SERVICE_KEY))
            assertFalse(client.request(ServiceRequests.CHECKED, ServiceCheckParams("deepseek", conn)).checked)
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun coreModelsPluginInvalidatesCachedRelayCheckWhenModelChanges() = runTest {
        val server = startServer(UnconfinedTestDispatcher(testScheduler))
        try {
            val client = server.connect(capabilities = ClientCapabilities(state = true), clientScope = backgroundScope)
            client.connect()

            val conn = ProviderConnection("relay-model", "Relay", ModelProvider.ANTHROPIC, ProviderEndpoint.MESSAGES, "sk-relay", "deepseek-flash", "https://relay.example.com/v1")
            val checked = client.request(ServiceRequests.CHECK, ServiceCheckParams("deepseek", conn))
            assertTrue(checked.checked && checked.current && checked.nativeUpdates?.passed == true)

            val trimmed = client.request(ServiceRequests.CHECKED, ServiceCheckParams("deepseek", conn.copy(model = " deepseek-flash ")))
            assertTrue(trimmed.checked && trimmed.current && trimmed.nativeUpdates?.passed == true)

            val changedModel = client.request(ServiceRequests.CHECKED, ServiceCheckParams("deepseek", conn.copy(model = "deepseek-pro")))
            assertTrue(changedModel.checked && changedModel.hasKey)
            assertFalse(changedModel.current)
            assertNull(changedModel.balance)
            assertNull(changedModel.lookup)
            assertNull(changedModel.nativeUpdates)

            val blankModel = client.request(ServiceRequests.CHECKED, ServiceCheckParams("deepseek", conn.copy(model = "")))
            assertTrue(blankModel.checked && blankModel.hasKey)
            assertFalse(blankModel.current)

            val rechecked = client.request(ServiceRequests.CHECK, ServiceCheckParams("deepseek", conn.copy(model = "deepseek-pro")))
            assertTrue(rechecked.checked && rechecked.current && rechecked.nativeUpdates?.passed == true)
            assertTrue(client.request(ServiceRequests.CHECKED, ServiceCheckParams("deepseek", conn.copy(model = "deepseek-pro"))).current)
            assertFalse(client.request(ServiceRequests.CHECKED, ServiceCheckParams("deepseek", conn)).current)
            client.close()
        } finally {
            server.close()
        }
    }

    private fun startServer(dispatcher: CoroutineDispatcher) = AppServer.start(
        platform = testPlatform(dispatcher),
        config = CoreAppServerConfig(
            name = "kmp-models-test",
            pluginRegistry = PluginRegistry.of(CoreModelsPlugin(transport = fakeRelayTransport())),
        ),
    )

    @Test
    fun coreModelsPluginSupportsCustomExtraAdapters() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val customService = ModelServiceDescriptor(
            id = "acme-ai",
            label = "Acme AI",
            endpoints = listOf(ModelServiceEndpoint(ProviderEndpoint.CHAT_COMPLETIONS, "https://api.acme.example/v1")),
            models = listOf(
                ModelServiceEntry(
                    id = "acme-chat",
                    facts = ModelFacts(contextWindow = 256_000L, imageInput = true, toolCalls = true),
                    price = ModelPrice(input = 0.5, output = 2.0, source = "acme-ai", asOf = "2026-11-11"),
                ),
            ),
            errors = listOf(ModelErrorRule(ModelServiceFailureKind.QUOTA, status = 403, pattern = "credit_exhausted")),
        )
        val server = AppServer.start(
            platform = testPlatform(dispatcher),
            config = CoreAppServerConfig(
                name = "kmp-custom-models",
                plugins = listOf(CoreModelsPlugin(extraAdapters = listOf(DefaultModelServiceAdapter(customService)))),
            ),
        )
        try {
            val registry = assertNotNull(server.service(CoreModelsPlugin.SERVICE_KEY))
            assertEquals(256_000L, registry.facts("acme-chat", "https://api.acme.example/v1").contextWindow)
            assertEquals(0.5, registry.price("acme-chat", day = CalendarDate(2026, 11, 11))?.input)
            val failure = ModelServiceFailure(403, """{"error":"credit_exhausted"}""", RuntimeErrorCode.PROVIDER_AUTH_FAILED)
            assertEquals(ModelServiceFailureKind.QUOTA, registry.classify("https://api.acme.example/v1", failure))
            val ids = server.request(ServiceRequests.LIST, Empty).services.map { it.id }
            assertEquals("acme-ai", ids.first())
            assertTrue("deepseek" in ids && "openai" in ids && "anthropic" in ids && "ollama" in ids)
        } finally {
            server.close()
        }
    }

    private fun fakeRelayTransport(): HttpTransport = object : HttpTransport {
        override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
            val response = execute(request)
            emit(HttpEvent.Response(response.statusCode, response.headers))
            if (response.body.isNotEmpty()) emit(HttpEvent.Data(response.body))
            emit(HttpEvent.Done)
        }

        override suspend fun execute(request: HttpRequest): HttpResponse {
            val body = request.body?.decodeToString().orEmpty()
            return when {
                request.url.endsWith("/user/balance") -> HttpResponse(
                    200,
                    body = """{"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"88.00","granted_balance":"8.00","topped_up_balance":"80.00"}]}""".encodeToByteArray(),
                )
                request.url.endsWith("/tools/search") -> HttpResponse(200, body = """{"results":[{"title":"R","url":"https://example.com"}]}""".encodeToByteArray())
                request.url.endsWith("/messages") && body.contains("tool_addition") ->
                    HttpResponse(400, body = """{"error":{"message":"tool_addition references unknown tool 'connection_check_undeclared'"}}""".encodeToByteArray())
                request.url.endsWith("/messages") ->
                    HttpResponse(400, body = """{"error":{"message":"All tools cannot be deferred."}}""".encodeToByteArray())
                else -> HttpResponse(404)
            }
        }
    }

    private fun testPlatform(dispatcher: CoroutineDispatcher): AppServerPlatform = object : AppServerPlatform {
        override val storageRootPath: String = "/tmp/kmp-models-storage"
        override val workspaceRootPath: String = "/tmp/kmp-models-storage/ws"
        override val mainDispatcher: CoroutineDispatcher = dispatcher
        override val ioDispatcher: CoroutineDispatcher = dispatcher
    }
}
