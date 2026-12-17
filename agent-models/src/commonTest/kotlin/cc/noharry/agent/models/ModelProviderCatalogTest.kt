package cc.noharry.agent.models

import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelProviderCatalogTest {
    @Test
    fun builtInCatalogCoversAllPiAiProvidersWithUniqueIdsAndValidUrls() {
        val providers = ModelProviderCatalog.builtIn
        val ids = providers.map { it.id }
        assertEquals(ids.size, ids.toSet().size, "Provider IDs must be unique")
        assertTrue(providers.size >= 38, "Expected full pi-ai provider catalog, got ${providers.size}")
        val mustHave = listOf(
            "openai", "anthropic", "google", "deepseek", "xai", "mistral", "groq", "cerebras",
            "huggingface", "together", "baseten", "nvidia", "meta", "fireworks", "openrouter",
            "moonshotai", "kimi-coding", "zai", "zai-coding-cn", "dashscope", "volcengine",
            "minimax", "minimax-cn", "siliconflow", "ant-ling", "xiaomi", "xiaomi-token-plan-cn",
            "qwen-token-plan", "azure", "amazon-bedrock", "google-vertex", "vercel-ai-gateway",
            "cloudflare-workers-ai", "cloudflare-ai-gateway", "opencode", "openai-codex",
            "github-copilot", "ollama",
        )
        mustHave.forEach { id -> assertNotNull(ModelProviderCatalog.find(id), "Missing provider '$id'") }
        providers.forEach { spec ->
            spec.endpoints.forEach { ep ->
                assertNotNull(extractValidatedHttpHost(ep.baseUrl), "Invalid endpoint URL: ${ep.baseUrl}")
                assertTrue(ep.api in ModelApi.KNOWN, "Unknown API '${ep.api}' on provider '${spec.id}'")
            }
        }
    }

    @Test
    fun isolatesImplicitProviderCredentialsStrictlyByHost() {
        val registry = ModelClientRegistry.default()
        val anthropicOnly = mapOf("ANTHROPIC_API_KEY" to "sk-ant-secret")

        val ant = registry.resolve(ModelClientConfig("anthropic", "claude-sonnet-5-5"), anthropicOnly::get)
        assertEquals("https://api.anthropic.com/v1", ant.baseUrl)
        assertEquals(ModelAuth.ApiKey("sk-ant-secret"), ant.auth)

        // Custom host MUST NEVER receive implicit ANTHROPIC_API_KEY.
        assertFailsWith<IllegalStateException> {
            registry.resolve(
                ModelClientConfig("anthropic", "m1", baseUrl = "https://untrusted.example/v1"),
                anthropicOnly::get,
            )
        }

        // ollama_anthropic MUST NEVER receive ANTHROPIC_API_KEY.
        val ol = registry.resolve(ModelClientConfig("ollama_anthropic", "deepseek-v4.1-flash:1214"), anthropicOnly::get)
        assertEquals(ModelApi.ANTHROPIC_MESSAGES, ol.api)
        assertEquals("https://ollama.com/v1", ol.baseUrl)
        assertEquals(ModelAuth.None, ol.auth)

        // Rejects malformed / credential-embedding URLs.
        assertNull(extractValidatedHttpHost("https://user:pass@api.openai.com/v1"))
        assertNull(extractValidatedHttpHost("file:///etc/passwd"))
    }

    @Test
    fun supportsAnthropicBearerAuthAndCustomProviderApiRegistration() {
        val registry = ModelClientRegistry.default()
        val oauthEnv = mapOf("ANTHROPIC_AUTH_TOKEN" to "tok-oauth-123")
        val resolved = registry.resolve(ModelClientConfig("anthropic", "claude-sonnet-5-5"), oauthEnv::get)
        assertEquals(ModelAuth.Bearer("tok-oauth-123"), resolved.auth)

        registry.registerApi("custom-rpc") { _, _, _ -> FakeCustomModelClient() }
        registry.registerProvider(
            ModelProviderSpec(
                id = "corp-gateway",
                displayName = "Corp Gateway",
                defaultApi = "custom-rpc",
                endpoints = listOf(ProviderEndpointSpec("custom-rpc", "https://llm.corp.internal/v1")),
                envVars = listOf("CORP_LLM_KEY"),
            ),
        )
        val client = registry.createClient(
            ModelClientConfig("corp-gateway", "internal-v1"),
            envLookup = mapOf("CORP_LLM_KEY" to "corp-secret")::get,
        )
        assertTrue(client is FakeCustomModelClient)
    }

    private class FakeCustomModelClient : ModelClient {
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(ModelEvent.Completed)
    }
}
