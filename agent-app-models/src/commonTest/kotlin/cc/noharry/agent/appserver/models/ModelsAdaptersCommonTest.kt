package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.models.deepseek.CoreDeepSeekAdapter
import cc.noharry.agent.appserver.models.deepseek.DeepSeekFindingException
import cc.noharry.agent.appserver.models.deepseek.DeepSeekToolsClient
import cc.noharry.agent.appserver.models.deepseek.decodeDeepSeekProbe
import cc.noharry.agent.appserver.models.deepseek.deepSeekProbeFingerprint
import cc.noharry.agent.appserver.models.deepseek.describe
import cc.noharry.agent.appserver.models.deepseek.encodeDeepSeekProbe
import cc.noharry.agent.appserver.models.deepseek.fetchDeepSeekBalance
import cc.noharry.agent.appserver.models.deepseek.probeDeepSeek
import cc.noharry.agent.appserver.models.deepseek.view
import cc.noharry.agent.appserver.protocol.BalanceAmountView
import cc.noharry.agent.appserver.protocol.BalanceView
import cc.noharry.agent.appserver.protocol.CalendarDate
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

/**
 * Multiplatform tests for wire adapters, KMP [HttpTransport]-backed client creation, failure classification, model
 * listing, and DeepSeek extras running natively on JVM, Android Host, and iOS Simulator Arm64.
 */
class ModelsAdaptersCommonTest {
    @Test
    fun defaultsAndKeySharingResolveAcrossProviders() {
        val openAi = ModelClientFactory.resolveDefaults(ModelConnectionConfig(profileId = "openai", provider = ModelProvider.OPENAI))
        assertEquals(ProviderEndpoint.RESPONSES, openAi.endpoint)
        assertEquals("https://api.openai.com/v1", openAi.baseUrl)
        assertEquals("gpt-6.1-sol", openAi.model)

        val openAiChat = ModelClientFactory.resolveDefaults(
            ModelConnectionConfig(profileId = "openai", provider = ModelProvider.OPENAI, endpoint = ProviderEndpoint.CHAT_COMPLETIONS, endpointGiven = true),
        )
        assertEquals(ProviderEndpoint.CHAT_COMPLETIONS, openAiChat.endpoint)
        assertEquals("", openAiChat.model)

        val anthropic = ModelClientFactory.resolveDefaults(ModelConnectionConfig(profileId = "anthropic", provider = ModelProvider.ANTHROPIC))
        assertEquals("https://api.anthropic.com/v1", anthropic.baseUrl)
        assertEquals("claude-sonnet-5-5", anthropic.model)

        val registry = ModelServicesRegistry.default()
        val shared = registry.shareKeys(
            listOf(
                ModelConnectionConfig(profileId = "ds-api", provider = ModelProvider.OPENAI, baseUrl = "https://api.deepseek.com/v1", apiKey = "sk-ds"),
                ModelConnectionConfig(profileId = "ds-msg", provider = ModelProvider.ANTHROPIC, baseUrl = "https://api.deepseek.com/anthropic", apiKey = ""),
                ModelConnectionConfig(profileId = "ds-http", provider = ModelProvider.OPENAI, baseUrl = "http://api.deepseek.com/v1", apiKey = ""),
            ),
        ).associateBy { it.profileId }
        assertEquals("sk-ds", shared.getValue("ds-msg").apiKey)
        assertEquals("", shared.getValue("ds-http").apiKey)
    }

    @Test
    fun kmpModelClientsExecuteAndReclassifyServiceFailuresOverHttpTransport() = runTest {
        val seen = mutableListOf<HttpRequest>()
        val transport = fakeTransport { req ->
            seen += req
            when {
                req.url.endsWith("/responses") -> HttpResponse(
                    200,
                    body = """{"id":"resp_1","output":[{"type":"message","content":[{"type":"output_text","text":"pong"}]}]}""".encodeToByteArray(),
                )
                req.url.contains("api.deepseek.com") -> HttpResponse(
                    402,
                    body = """{"error":{"message":"Insufficient Balance"}}""".encodeToByteArray(),
                )
                req.url.contains("api.anthropic.com") -> HttpResponse(
                    529,
                    body = """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""".encodeToByteArray(),
                )
                else -> HttpResponse(400, body = """{"base_resp":{"status_code":1008,"status_msg":"insufficient balance"}}""".encodeToByteArray())
            }
        }
        val registry = ModelServicesRegistry.default(transport)
        val okClient = registry.createClient(ModelConnectionConfig(profileId = "openai", provider = ModelProvider.OPENAI, apiKey = "sk-oai", stream = false))
        val events = okClient.complete(ModelRequest(messages = listOf(ModelMessage("user", "ping")))).toList()
        assertEquals("pong", events.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
        assertTrue(seen.single().url.endsWith("/responses"))

        val dsClient = registry.createClient(ModelConnectionConfig(profileId = "deepseek", provider = ModelProvider.OPENAI, apiKey = "sk-ds", stream = false))
        val dsError = assertFailsWith<ModelClientException> { dsClient.complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")))).toList() }
        assertEquals(RuntimeErrorCode.PROVIDER_QUOTA_EXCEEDED, dsError.code)

        val claudeClient = registry.createClient(ModelConnectionConfig(profileId = "anthropic", provider = ModelProvider.ANTHROPIC, apiKey = "sk-ant", stream = false))
        val claudeError = assertFailsWith<ModelClientException> { claudeClient.complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")))).toList() }
        assertEquals(RuntimeErrorCode.PROVIDER_SERVER_ERROR, claudeError.code)

        val miniMax = registry.createClient(
            ModelConnectionConfig(provider = ModelProvider.OPENAI, baseUrl = "https://api.minimax.io/v1", model = "MiniMax-M2.7", apiKey = "sk-mm", stream = false),
        )
        val mmError = assertFailsWith<ModelClientException> { miniMax.complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")))).toList() }
        assertEquals(RuntimeErrorCode.PROVIDER_QUOTA_EXCEEDED, mmError.code)
    }

    @Test
    fun modelListingHonorsCatalogListsModelsPrefixAndAuthHeaders() = runTest {
        val requests = mutableListOf<HttpRequest>()
        val transport = fakeTransport { req ->
            requests += req
            val body = if (req.url.contains("googleapis")) {
                """{"data":[{"id":"models/zeta"},{"id":"models/alpha"}]}"""
            } else {
                """{"data":[{"id":"claude-b"},{"id":"claude-a"}]}"""
            }
            HttpResponse(200, body = body.encodeToByteArray())
        }
        val registry = ModelServicesRegistry.default(transport)
        val zhipuModels = registry.listModels(ModelConnectionConfig(profileId = "zhipu", provider = ModelProvider.OPENAI, apiKey = "sk-z"))
        assertEquals(CoreServiceCatalog.service("zhipu").models.map { it.id }, zhipuModels)
        assertTrue(requests.isEmpty())

        val geminiModels = registry.listModels(ModelConnectionConfig(profileId = "gemini", provider = ModelProvider.OPENAI, apiKey = "sk-g"))
        assertEquals(listOf("alpha", "zeta"), geminiModels)
        assertEquals("Bearer sk-g", requests.last().headers["Authorization"])

        val anthropicModels = registry.listModels(ModelConnectionConfig(profileId = "anthropic", provider = ModelProvider.ANTHROPIC, apiKey = "sk-a"))
        assertEquals(listOf("claude-a", "claude-b"), anthropicModels)
        assertEquals("sk-a", requests.last().headers["x-api-key"])
        assertEquals("2023-06-01", requests.last().headers["anthropic-version"])
    }

    @Test
    fun deepSeekExtrasPricingAndNativeUpdatesRunNativelyAcrossTargets() {
        val deepSeek = CoreServiceCatalog.service("deepseek")
        val day = CalendarDate(2026, 11, 11)
        val flash = assertNotNull(CoreDeepSeekAdapter.price(deepSeek, "deepseek-flash", "", day))
        assertEquals(flash.copy(pricedAs = "deepseek-flash"), CoreDeepSeekAdapter.price(deepSeek, "deepseek-v4.2-flash", "", day))
        assertEquals("deepseek-v4-pro", CoreDeepSeekAdapter.price(deepSeek, "deepseek-v4.2-pro", "", day)?.pricedAs)
        assertNull(CoreDeepSeekAdapter.price(deepSeek, "deepseek-chat", "", day))
        assertNull(CoreDeepSeekAdapter.price(deepSeek, "other/deepseek-flash", "", day))
        assertTrue(CoreDeepSeekAdapter.supportsNativeUpdates(ProviderEndpoint.MESSAGES, "https://api.deepseek.com/anthropic"))
        assertFalse(CoreDeepSeekAdapter.supportsNativeUpdates(ProviderEndpoint.MESSAGES, "https://relay.example.com/anthropic"))
    }

    @Test
    fun deepSeekBalanceSearchAndProbeRunNativelyOverHttpTransport() = runTest {
        var searchAttempts = 0
        val transport = deepSeekMockTransport { searchAttempts++ }

        val balance = fetchDeepSeekBalance(" sk-ok ", transport).getOrThrow()
        assertEquals(BalanceView(true, listOf(BalanceAmountView("CNY", "110.00", "100.00", "10.00"))), balance.view())
        val rejected = fetchDeepSeekBalance("sk-bad", transport).exceptionOrNull() as DeepSeekFindingException
        assertEquals(finding(FindingCode.MODEL_BALANCE_KEY_REJECTED), rejected.finding)
        assertFalse(rejected.message.orEmpty().contains("sk-bad"))

        val tools = DeepSeekToolsClient(apiKey = { "sk-ok" }, transport = transport)
        val hits = tools.search("kmp", 3)
        assertEquals(2, searchAttempts)
        assertEquals("https://example.com", hits.single().url)
        assertNull(tools.fetch("https://gone.example.com"))
        assertEquals("# Hello", tools.fetch("https://ok.example.com")?.markdown)

        val probe = probeDeepSeek(ProviderEndpoint.MESSAGES, "https://relay.example.com/v1", "sk-relay", "deepseek-flash", transport)
        assertTrue(probe.balance.passed && probe.tools.passed && probe.passthrough?.passed == true)
        assertEquals(deepSeekProbeFingerprint(ProviderEndpoint.MESSAGES, "https://relay.example.com/v1/", "sk-relay", " deepseek-flash "), probe.fingerprint)
        assertNotEquals(probe.fingerprint, deepSeekProbeFingerprint(ProviderEndpoint.MESSAGES, "https://relay.example.com/v1", "sk-other", "deepseek-flash"))
        assertNotEquals(probe.fingerprint, deepSeekProbeFingerprint(ProviderEndpoint.MESSAGES, "https://relay.example.com/v1", "sk-relay", "deepseek-pro"))
        val encoded = encodeDeepSeekProbe(probe)
        assertFalse(encoded.contains("sk-relay"))
        assertEquals(probe, decodeDeepSeekProbe(encoded))
        assertTrue(probe.describe().contains("passthrough ✓"))
    }

    private fun deepSeekMockTransport(nextSearchAttempt: () -> Int): HttpTransport = fakeTransport { req ->
        val body = req.body?.decodeToString().orEmpty()
        when {
            req.url.endsWith("/user/balance") && req.headers["Authorization"] == "Bearer sk-bad" ->
                HttpResponse(401, body = """{"error":{"message":"invalid key sk-bad"}}""".encodeToByteArray())
            req.url.endsWith("/user/balance") ->
                HttpResponse(200, body = BALANCE_JSON.encodeToByteArray())
            req.url.endsWith("/v1/tools/search") && req.url.startsWith("https://api.deepseek.com") && nextSearchAttempt() == 0 ->
                HttpResponse(429, body = """{"error":{"message":"QPS limit"}}""".encodeToByteArray())
            req.url.endsWith("/tools/search") ->
                HttpResponse(200, body = """{"results":[{"title":"Hit","url":"https://example.com","snippet":"snip","site_name":"example.com"}]}""".encodeToByteArray())
            req.url.endsWith("/tools/fetch") && body.contains("gone") ->
                HttpResponse(404, body = """{"error":{"message":"missing"}}""".encodeToByteArray())
            req.url.endsWith("/tools/fetch") ->
                HttpResponse(200, body = """{"title":"Doc","content":"# Hello"}""".encodeToByteArray())
            req.url.endsWith("/messages") && body.contains("tool_addition") ->
                HttpResponse(400, body = """{"error":{"message":"tool_addition references unknown tool 'connection_check_undeclared'"}}""".encodeToByteArray())
            req.url.endsWith("/messages") ->
                HttpResponse(400, body = """{"error":{"message":"All tools cannot be deferred."}}""".encodeToByteArray())
            else -> HttpResponse(404)
        }
    }

    private fun fakeTransport(handler: (HttpRequest) -> HttpResponse): HttpTransport = object : HttpTransport {
        override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
            val response = handler(request)
            emit(HttpEvent.Response(response.statusCode, response.headers))
            if (response.body.isNotEmpty()) emit(HttpEvent.Data(response.body))
            emit(HttpEvent.Done)
        }

        override suspend fun execute(request: HttpRequest): HttpResponse = handler(request)
    }

    private companion object {
        const val BALANCE_JSON =
            """{"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"110.00","granted_balance":"10.00","topped_up_balance":"100.00"}]}"""
    }
}
