package cc.noharry.agent.model

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalAgentRuntimeApi::class)
class DefaultWireModelClientFactoryTest {
    @Test
    fun serviceLoaderDiscoversBuiltInFactoryForOpenAiAndAnthropic() {
        val factories = ServiceLoader.load(WireModelClientFactory::class.java).toList()
        assertTrue(factories.any { it is DefaultWireModelClientFactory })

        val factory = factories.first()
        val openAi = factory.create(
            WireModelClientSpec(
                providerWireName = "openai",
                apiKeyProvider = { "sk-test" },
                model = "gpt-5",
                baseUrl = "https://api.openai.com/v1",
                stream = false,
                endpointWireName = "responses",
            ),
        )
        assertIs<OpenAiModelClient>(openAi)

        val anthropic = factory.create(
            WireModelClientSpec(
                providerWireName = "anthropic",
                apiKeyProvider = { "sk-test" },
                model = "claude-sonnet-4-5",
                baseUrl = "https://api.anthropic.com",
                stream = true,
                endpointWireName = "messages",
            ),
        )
        assertIs<AnthropicModelClient>(anthropic)
    }

    @Test
    fun resolvesExplicitOpenAiCompletionsResponsesAndAnthropicWithCustomHeaders() = runTest {
        val factory = DefaultWireModelClientFactory()
        val seen = mutableListOf<HttpRequest>()
        val req = ModelRequest(messages = listOf(ModelMessage(role = "user", content = "hi")))

        val completions = factory.create(
            WireModelClientSpec(
                "openai-completions", { "ds-key" }, "deepseek-chat", "https://api.deepseek.com", false,
                "openai-completions", transport = capturingTransport(OPENAI_JSON, seen), headers = mapOf("X-Org" to "ds-team"),
            ),
        )
        assertIs<OpenAiModelClient>(completions)
        completions.complete(req).toList()
        assertEquals("ds-team", seen.last().headers["X-Org"])
        assertTrue(seen.last().url.endsWith("/chat/completions"))

        val responses = factory.create(
            WireModelClientSpec(
                "openai-responses", { "oa-key" }, "gpt-5", "https://api.openai.com/v1", false,
                "openai-responses", transport = capturingTransport(RESPONSES_JSON, seen), headers = mapOf("X-Trace" to "trace-1"),
            ),
        )
        assertIs<OpenAiModelClient>(responses)
        responses.complete(req).toList()
        assertEquals("trace-1", seen.last().headers["X-Trace"])
        assertTrue(seen.last().url.endsWith("/responses"))

        val anthropic = factory.create(
            WireModelClientSpec(
                "anthropic-messages", { "ant-key" }, "claude-sonnet-4-5", "https://api.anthropic.com/v1", false,
                "anthropic-messages", transport = capturingTransport(ANTHROPIC_JSON, seen), headers = mapOf("X-Tenant" to "t-1"),
            ),
        )
        assertIs<AnthropicModelClient>(anthropic)
        anthropic.complete(req).toList()
        assertEquals("t-1", seen.last().headers["X-Tenant"])
        assertTrue(seen.last().url.endsWith("/messages"))
    }

    @Test
    fun resolvesDeepSeekAndLocalOllamaWithBlankKeyStrippingAuthAndSendingHeaders() = runTest {
        val factory = DefaultWireModelClientFactory()
        val seen = mutableListOf<HttpRequest>()
        val req = ModelRequest(messages = listOf(ModelMessage(role = "user", content = "hi")))

        assertIs<OpenAiModelClient>(
            factory.create(
                WireModelClientSpec("deepseek", { "ds-key" }, "deepseek-chat", "https://api.deepseek.com", false, "chat_completions"),
            ),
        )
        assertIs<AnthropicModelClient>(
            factory.create(
                WireModelClientSpec("deepseek", { "ds-key" }, "deepseek-chat", "https://api.deepseek.com/anthropic", false, "anthropic-messages"),
            ),
        )
        val ollama = factory.create(
            WireModelClientSpec(
                "ollama", { "" }, "llama3.2", "http://127.0.0.1:11434/v1", false,
                "chat_completions", transport = capturingTransport(OPENAI_JSON, seen), headers = mapOf("X-Local" to "yes"),
            ),
        )
        assertIs<OpenAiModelClient>(ollama)
        ollama.complete(req).toList()
        assertEquals("yes", seen.last().headers["X-Local"])
        assertFalse(seen.last().headers.keys.any { it.equals("Authorization", ignoreCase = true) })
    }

    private fun capturingTransport(body: String, sink: MutableList<HttpRequest>): HttpTransport = object : HttpTransport {
        override fun stream(request: HttpRequest): Flow<HttpEvent> = emptyFlow()
        override suspend fun execute(request: HttpRequest): HttpResponse {
            sink += request
            return HttpResponse(200, emptyMap(), body.encodeToByteArray())
        }
    }

    private companion object {
        const val OPENAI_JSON = """{"id":"c1","choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
        const val RESPONSES_JSON = """{"id":"r1","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}"""
        const val ANTHROPIC_JSON = """{"id":"m1","type":"message","role":"assistant","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}"""
    }

    @Test
    fun unknownProviderFailsFast() {
        val factory = DefaultWireModelClientFactory()
        assertFailsWith<IllegalArgumentException> {
            factory.create(
                WireModelClientSpec(
                    providerWireName = "unknown-wire",
                    apiKeyProvider = { "sk-test" },
                    model = "m",
                    baseUrl = "https://example.test",
                    stream = false,
                    endpointWireName = "chat_completions",
                ),
            )
        }
    }
}
