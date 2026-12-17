package cc.noharry.agent.models

import cc.noharry.agent.models.wire.MistralModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AzureCodexMistralClientTest {
    private val request = ModelRequest(listOf(ModelMessage("user", "ping")))

    @Test
    fun azureV1ResponsesAndChatKeepV1AndUseApiKey() = runTest {
        val base = "https://resource.openai.azure.com/openai/v1"
        val paths = mapOf(ModelApi.AZURE_OPENAI_RESPONSES to "responses", ModelApi.OPENAI_COMPLETIONS to "chat/completions")
        for ((api, path) in paths) {
            val responses = api == ModelApi.AZURE_OPENAI_RESPONSES
            val http = ModelTestTransport((if (responses) RESPONSES_OK else CHAT_OK).encodeToByteArray(), false)
            val cfg = ModelClientConfig("azure", "test", api, base, azureDeployment = if (responses) null else " ", stream = false)
            val client = ModelClients.create(cfg, http, mapOf("AZURE_OPENAI_API_KEY" to "fixture")::get)
            val events = client.complete(request).toList()
            val req = http.captured.single()
            assertEquals("$base/$path", req.url)
            assertEquals("fixture", req.headers["api-key"])
            assertFalse(req.headers.keys.any { it.equals("Authorization", true) })
            val body = MODELS_JSON.parseToJsonElement(req.body!!.decodeToString()).jsonObject
            assertTrue((if (responses) "input" else "messages") in body)
            assertEquals("test", body.getValue("model").jsonPrimitive.content)
            assertEquals(ModelEvent.Completed, events.last())
        }
    }

    @Test
    fun azureChatOnlyRewritesExplicitDeploymentsAndKeepsEntraBearer() = runTest {
        val http = ModelTestTransport(CHAT_OK.encodeToByteArray(), false)
        val cfg = ModelClientConfig(
            "azure", "m", ModelApi.OPENAI_COMPLETIONS, "https://demo.openai.azure.com/openai/v1",
            auth = ModelAuth.Bearer("entra"), azureDeployment = "dep", azureApiVersion = "v", stream = false,
        )
        ModelClients.create(cfg, http).complete(request).toList()
        val req = http.captured.single()
        assertEquals("https://demo.openai.azure.com/openai/deployments/dep/chat/completions?api-version=v", req.url)
        assertEquals("Bearer entra", req.headers["Authorization"])
        assertFalse("api-key" in req.headers)
    }

    @Test
    fun localOllamaNeedsNoCredentialAndNeverTransmitsTheRuntimePlaceholder() = runTest {
        val base = "http://127.0.0.1:11434/v1"
        val cfg = ModelClientConfig("ollama", "llama", baseUrl = base, stream = false)
        for (env in listOf(emptyMap(), mapOf("OLLAMA_API_KEY" to "cloud"))) {
            val http = ModelTestTransport(CHAT_OK.encodeToByteArray(), false)
            val events = ModelClients.create(cfg, http, env::get).complete(request).toList()
            val req = http.captured.single()
            assertEquals("$base/chat/completions", req.url)
            assertFalse(req.headers.keys.any { it.equals("Authorization", true) || it.equals("x-api-key", true) })
            assertEquals("ok-chat", events.filterIsInstance<ModelEvent.TextDelta>().single().text)
            assertEquals(ModelEvent.Completed, events.last())
        }
    }

    @Test
    fun ollamaAliasesAlsoStripRuntimeAuthAndExplicitLocalKeyIsReadOnce() = runTest {
        val local = "http://[::1]:11434/v1"
        val messages = """{"content":[{"type":"text","text":"ok"}]}"""
        for ((alias, body) in mapOf("ollama_anthropic" to messages, "ollama_responses" to RESPONSES_OK)) {
            val http = ModelTestTransport(body.encodeToByteArray(), false)
            val cfg = ModelClientConfig(alias, "m", baseUrl = local, stream = false)
            ModelClients.create(cfg, http) { "cloud" }.complete(request).toList()
            assertFalse(http.captured.single().headers.keys.any { it.equals("Authorization", true) || it.equals("x-api-key", true) })
        }
        val http = ModelTestTransport(CHAT_OK.encodeToByteArray(), false)
        val cfg = ModelClientConfig("ollama", "m", baseUrl = local, apiKeyEnv = "LOCAL_KEY", stream = false)
        val names = mutableListOf<String>()
        val client = ModelClients.create(cfg, http) { names += it; "explicit" }
        repeat(2) { client.complete(request).toList() }
        assertEquals(listOf("LOCAL_KEY"), names)
        assertEquals(listOf("Bearer explicit", "Bearer explicit"), http.captured.map { it.headers["Authorization"] })
    }

    @Test
    fun azureOpenAiUsesApiKeyHeaderDeploymentAndApiVersion() = runTest {
        val transport = ModelTestTransport(RESPONSES_OK.encodeToByteArray(), false)
        val client = ModelClients.create(
            ModelClientConfig(
                providerId = "azure",
                model = "gpt-5.3",
                baseUrl = "https://demo-res.openai.azure.com/openai/v1",
                azureDeployment = "dep-prod",
                azureApiVersion = "2025-04-01-preview",
                stream = false,
            ),
            transport = transport,
            envLookup = mapOf("AZURE_OPENAI_API_KEY" to "az-key-789")::get,
        )
        val events = client.complete(ModelRequest(messages = listOf(ModelMessage("user", "ping")))).toList()
        val req = transport.captured.single()
        assertEquals("az-key-789", req.headers["api-key"])
        assertFalse(req.headers.containsKey("Authorization"))
        assertTrue(req.url.contains("/openai/deployments/dep-prod/responses"))
        assertTrue(req.url.contains("api-version=2025-04-01-preview"))
        assertTrue(events.any { it is ModelEvent.TextDelta && it.text == "ok-resp" })
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun openAiCodexExtractsJwtAccountIdAndRoutesToCodexResponses() = runTest {
        val header = Base64.UrlSafe.encode("""{"alg":"RS256"}""".encodeToByteArray()).trimEnd('=')
        val payload = Base64.UrlSafe.encode(
            """{"https://api.openai.com/auth":{"chatgpt_account_id":"acct_42"}}""".encodeToByteArray(),
        ).trimEnd('=')
        val jwt = "$header.$payload.sig"
        val transport = ModelTestTransport(RESPONSES_OK.encodeToByteArray(), false)
        val client = ModelClients.create(
            ModelClientConfig(
                providerId = ModelApi.OPENAI_CODEX_RESPONSES,
                model = "gpt-5.3-codex",
                stream = false,
            ),
            transport = transport,
            envLookup = mapOf("OPENAI_CODEX_ACCESS_TOKEN" to jwt)::get,
        )
        client.complete(ModelRequest(messages = listOf(ModelMessage("user", "hello")))).toList()
        val req = transport.captured.single()
        assertEquals("https://chatgpt.com/backend-api/codex/responses", req.url)
        assertEquals("Bearer $jwt", req.headers["Authorization"])
        assertEquals("acct_42", req.headers["chatgpt-account-id"])
        assertEquals("responses=experimental", req.headers["OpenAI-Beta"])
    }

    @Test
    fun mistralNormalizesToolCallIdsToNineAlphanumericCharsAndInjectsReasoningEffort() = runTest {
        assertEquals(ModelApi.OPENAI_COMPLETIONS, ModelClients.provider("mistral")!!.defaultApi)
        val transport = ModelTestTransport(CHAT_OK.encodeToByteArray(), false)
        val client = ModelClients.create(
            ModelClientConfig(
                providerId = "mistral",
                model = "mistral-large-latest",
                stream = false,
                reasoningEffort = "high",
            ),
            transport = transport,
            envLookup = mapOf("MISTRAL_API_KEY" to "mis-key-1")::get,
        )
        val rawCallId = "call_with_underscores_and_extra_length_999"
        val normalized = MistralModelClient.normalizeToolCallId(rawCallId)
        assertEquals(9, normalized.length)
        assertTrue(normalized.all { it.isLetterOrDigit() })
        assertEquals("abc123XYZ", MistralModelClient.normalizeToolCallId("abc123XYZ"))

        client.complete(
            ModelRequest(
                messages = listOf(
                    ModelMessage("user", "hi"),
                    ModelMessage("assistant", "", toolCallId = rawCallId, toolName = "calc", toolArgumentsJson = """{"n":1}"""),
                    ModelMessage("tool", "2", toolCallId = rawCallId, toolName = "calc"),
                ),
            ),
        ).toList()
        val req = transport.captured.single()
        assertEquals("POST", req.method)
        assertEquals("Bearer mis-key-1", req.headers["Authorization"])
        assertEquals("https://api.mistral.ai/v1/chat/completions", req.url)
        val bodyStr = req.body!!.decodeToString()
        val body = MODELS_JSON.parseToJsonElement(bodyStr).jsonObject
        val messages = body.getValue("messages").jsonArray
        val call = messages[1].jsonObject.getValue("tool_calls").jsonArray.single().jsonObject
        assertEquals(normalized, call.getValue("id").jsonPrimitive.content)
        assertEquals(normalized, messages[2].jsonObject.getValue("tool_call_id").jsonPrimitive.content)
        assertEquals("high", body.getValue("reasoning_effort").jsonPrimitive.content)
        assertFalse(bodyStr.contains(rawCallId))
    }

    @Test
    fun mistralCompatibilityIdUsesTheSameChatContract() = runTest {
        val http = ModelTestTransport(CHAT_OK.encodeToByteArray(), false)
        val cfg = ModelClientConfig(ModelApi.MISTRAL_CONVERSATIONS, "m", stream = false)
        val client = ModelClients.create(cfg, http, mapOf("MISTRAL_API_KEY" to "fixture")::get)
        val events = client.complete(request).toList()
        val req = http.captured.single()
        assertEquals("https://api.mistral.ai/v1/chat/completions", req.url)
        assertTrue("messages" in MODELS_JSON.parseToJsonElement(req.body!!.decodeToString()).jsonObject)
        assertEquals("ok-chat", events.filterIsInstance<ModelEvent.TextDelta>().single().text)
    }

    private companion object {
        const val RESPONSES_OK = """{"id":"resp_1","model":"gpt-5.3","output":[{"type":"message","content":[{"type":"output_text","text":"ok-resp"}]}],"usage":{"input_tokens":10,"output_tokens":3}}"""
        const val CHAT_OK = """{"id":"cmpl_1","model":"mistral-large-latest","choices":[{"message":{"role":"assistant","content":"ok-chat"}}],"usage":{"prompt_tokens":12,"completion_tokens":4}}"""
    }
}
