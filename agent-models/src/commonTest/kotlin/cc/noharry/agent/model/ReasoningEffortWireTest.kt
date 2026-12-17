@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.model

import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ReasoningEffortWireTest {
    private val factory = DefaultWireModelClientFactory()

    @Test
    fun openAiChatAndResponsesEmitExplicitReasoningEffortFromSpecAndRequest() = runTest {
        val captured = mutableListOf<HttpRequest>()
        val transport = recordingTransport(captured, """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}""")
        val chatClient = factory.create(
            WireModelClientSpec(
                providerWireName = "openai",
                apiKeyProvider = { "sk-test" },
                model = "gpt-5.2",
                baseUrl = "https://api.openai.com/v1",
                stream = false,
                endpointWireName = "chat_completions",
                transport = transport,
                reasoningEffort = "medium",
            ),
        )
        chatClient.complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")))).toList()
        val firstBody = Json.parseToJsonElement(captured.last().body!!.decodeToString()).jsonObject
        assertEquals("medium", firstBody["reasoning_effort"]?.jsonPrimitive?.content)

        // Per-request reasoningEffort overrides client spec default.
        chatClient.complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")), reasoningEffort = "high")).toList()
        val secondBody = Json.parseToJsonElement(captured.last().body!!.decodeToString()).jsonObject
        assertEquals("high", secondBody["reasoning_effort"]?.jsonPrimitive?.content)

        val respTransport = recordingTransport(captured, """{"output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}""")
        val respClient = factory.create(
            WireModelClientSpec(
                providerWireName = "openai",
                apiKeyProvider = { "sk-test" },
                model = "gpt-5.2",
                baseUrl = "https://api.openai.com/v1",
                stream = false,
                endpointWireName = "responses",
                transport = respTransport,
                reasoningEffort = "high",
            ),
        )
        respClient.complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")))).toList()
        val respBody = Json.parseToJsonElement(captured.last().body!!.decodeToString()).jsonObject
        assertEquals("high", respBody["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
    }

    @Test
    fun anthropicDeepSeekAndGoogleEmitReasoningEffortOnWire() = runTest {
        val captured = mutableListOf<HttpRequest>()
        val anthTransport = recordingTransport(captured, """{"content":[{"type":"text","text":"ok"}]}""")
        val deepSeekAnthropic = factory.create(
            WireModelClientSpec(
                providerWireName = "ollama_anthropic",
                apiKeyProvider = { "sk-ollama" },
                model = "deepseek-v4.1-flash:1214",
                baseUrl = "https://ollama.com",
                stream = false,
                endpointWireName = "anthropic-messages",
                transport = anthTransport,
                reasoningEffort = "high",
            ),
        )
        deepSeekAnthropic.complete(
            ModelRequest(
                messages = listOf(ModelMessage("user", "solve")),
                modelRef = ModelRef("ollama_anthropic", "deepseek-v4.1-flash:1214"),
            ),
        ).toList()
        val dsBody = Json.parseToJsonElement(captured.last().body!!.decodeToString()).jsonObject
        assertEquals("enabled", dsBody["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals("high", dsBody["output_config"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)

        val googleTransport = recordingTransport(
            captured,
            """{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""",
        )
        val googleClient = factory.create(
            WireModelClientSpec(
                providerWireName = "google-generative-ai",
                apiKeyProvider = { "gk-test" },
                model = "gemini-2.5-pro",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                stream = false,
                endpointWireName = "google-generative-ai",
                transport = googleTransport,
                reasoningEffort = "high",
            ),
        )
        googleClient.complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")))).toList()
        val gBody = Json.parseToJsonElement(captured.last().body!!.decodeToString()).jsonObject
        assertEquals(8192, gBody["generationConfig"]?.jsonObject?.get("thinkingConfig")?.jsonObject?.get("thinkingBudget")?.jsonPrimitive?.int)
    }

    private fun recordingTransport(sink: MutableList<HttpRequest>, responseBody: String): HttpTransport =
        object : HttpTransport {
            override suspend fun execute(request: HttpRequest): HttpResponse {
                sink += request
                return HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), responseBody.encodeToByteArray())
            }

            override fun stream(request: HttpRequest) = kotlinx.coroutines.flow.emptyFlow<cc.noharry.agent.transport.HttpEvent>()
        }
}
