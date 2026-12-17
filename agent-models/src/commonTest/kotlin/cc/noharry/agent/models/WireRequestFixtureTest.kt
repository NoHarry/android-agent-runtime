package cc.noharry.agent.models

import cc.noharry.agent.models.wire.AzureOpenAiModelClient
import cc.noharry.agent.models.wire.MistralModelClient
import cc.noharry.agent.models.wire.OpenAiCodexModelClient
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class WireRequestFixtureTest {
    private val request = ModelRequest(
        system = "Be brief.",
        messages = listOf(ModelMessage("user", "ping")),
        tools = listOf(ModelTool("status", """{"type":"object","properties":{}}""", description = "Check status")),
    )

    @Test
    fun codexUsesInstructionsAndResponsesToolsWithAccountHeader() = runTest {
        val http = ModelTestTransport("data: {\"type\":\"response.completed\",\"response\":{}}\n\n".encodeToByteArray())
        val auth = ModelAuth.OpenAiCodexOAuth("fixture", accountId = "acct_123")
        OpenAiCodexModelClient("codex-model", auth = auth, transport = http).complete(request).toList()
        val sent = http.captured.single()
        assertEquals("https://chatgpt.com/backend-api/codex/responses", sent.url)
        assertEquals("Bearer fixture", sent.headers["Authorization"])
        assertEquals("acct_123", sent.headers.entries.single { it.key.equals("ChatGPT-Account-Id", true) }.value)
        assertEquals("responses=experimental", sent.headers["OpenAI-Beta"])
        val body = """
            {
              "model":"codex-model", "instructions":"Be brief.", "store":false, "stream":true,
              "input":[{"role":"user","content":"ping"}],
              "tool_choice":"auto", "parallel_tool_calls":true,
              "tools":[{"type":"function","name":"status","description":"Check status",
                        "parameters":{"type":"object","properties":{}}}]
            }
        """
        assertEquals(MODELS_JSON.parseToJsonElement(body), MODELS_JSON.parseToJsonElement(sent.body!!.decodeToString()))
    }

    @Test
    fun mistralChatUsesOnlySupportedFieldsAndPreservesToolChoice() = runTest {
        val http = ModelTestTransport("data: [DONE]\n\n".encodeToByteArray())
        val client = MistralModelClient("fixture", "mistral-large", maxOutputTokens = 128, transport = http)
        for (choice in listOf(null, "required")) {
            client.complete(request.copy(toolChoice = choice)).toList()
            val sent = http.captured.last()
            assertEquals("https://api.mistral.ai/v1/chat/completions", sent.url)
            assertEquals("Bearer fixture", sent.headers["Authorization"])
            val body = """
                {
                  "model":"mistral-large", "stream":true, "max_tokens":128, "tool_choice":"${choice ?: "auto"}",
                  "messages":[{"role":"system","content":"Be brief."},{"role":"user","content":"ping"}],
                  "tools":[{"type":"function","function":{"name":"status","description":"Check status",
                           "parameters":{"type":"object","properties":{}}}}]
                }
            """
            assertEquals(MODELS_JSON.parseToJsonElement(body), MODELS_JSON.parseToJsonElement(sent.body!!.decodeToString()))
        }
    }

    @Test
    fun explicitOpenAiApisRetainAzureDeploymentRoutingAndAuthentication() = runTest {
        for (provider in listOf("azure", "azure-openai-responses")) {
            for (api in listOf(ModelApi.OPENAI_RESPONSES, ModelApi.OPENAI_COMPLETIONS)) {
                val http = ModelTestTransport("""{"id":"1","output":[],"choices":[]}""".encodeToByteArray(), false)
                val cfg = ModelClientConfig(
                    provider, "m", api, "https://demo.openai.azure.com/openai/v1", auth = ModelAuth.ApiKey("fixture"),
                    azureDeployment = "primary", azureApiVersion = "v1", stream = false,
                )
                val client = assertIs<AzureOpenAiModelClient>(ModelClients.create(cfg, http))
                client.complete(request).toList()
                val sent = http.captured.single()
                val path = if (api == ModelApi.OPENAI_RESPONSES) "responses" else "chat/completions"
                assertEquals("https://demo.openai.azure.com/openai/deployments/primary/$path?api-version=v1", sent.url)
                assertEquals("fixture", sent.headers["api-key"])
                assertFalse(sent.headers.keys.any { it.equals("Authorization", true) })
            }
        }
    }

    @Test
    fun incompatibleProviderApiIsRejectedBeforeCredentialsAreRead() {
        for ((provider, api) in listOf("google" to ModelApi.BEDROCK_CONVERSE_STREAM, "azure" to ModelApi.GOOGLE_VERTEX)) {
            val cfg = ModelClientConfig(provider, "m", api, "https://example.org")
            assertFailsWith<IllegalArgumentException> { ModelClients.resolve(cfg) { error("unexpected lookup") } }
        }
    }
}
