package cc.noharry.agent.model

import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class CommonModelClientsTest {
    @Test
    fun openAiChatStreamingAndNonStreamingWorkInCommonCode() = runTest {
        val nonStreamTransport = RecordingHttpTransport(
            executeBody = """{"choices":[{"message":{"reasoning_content":"step 1","content":"hello","tool_calls":[{"id":"c1","type":"function","function":{"name":"lookup","arguments":"{\"q\":\"weather\"}"}}]}}],"usage":{"prompt_tokens":10,"completion_tokens":4}}""",
        )
        val nonStream = OpenAiModelClient(
            apiKeyProvider = { "sk-common-test" },
            model = "gpt-5.2",
            baseUrl = "https://api.openai.com/v1",
            stream = false,
            transport = nonStreamTransport,
        ).complete(sampleRequest()).toList()

        assertTrue(nonStream.any { it is ModelEvent.ThinkingDelta && it.text == "step 1" })
        assertTrue(nonStream.any { it is ModelEvent.TextDelta && it.text == "hello" })
        assertEquals("lookup", nonStream.filterIsInstance<ModelEvent.ToolCall>().single().name)
        assertEquals(ModelEvent.Completed, nonStream.last())

        val streamTransport = RecordingHttpTransport(
            streamChunks = listOf(
                """data: {"choices":[{"delta":{"reasoning_content":"think"}}]}""",
                """data: {"choices":[{"delta":{"content":"hi"}}]}""",
                """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c2","function":{"name":"ping","arguments":"{\"a\":"}}]}}]}""",
                """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"1}"}}]}}]}""",
                "data: [DONE]",
            ),
        )
        val streamed = OpenAiModelClient(
            apiKeyProvider = { "sk-common-test" },
            model = "gpt-5.2",
            baseUrl = "https://api.openai.com/v1",
            stream = true,
            transport = streamTransport,
        ).complete(sampleRequest()).toList()

        assertEquals("think", streamed.filterIsInstance<ModelEvent.ThinkingDelta>().joinToString("") { it.text })
        assertEquals("hi", streamed.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
        val call = streamed.filterIsInstance<ModelEvent.ToolCall>().single()
        assertEquals("ping", call.name)
        assertEquals("""{"a":1}""", call.argumentsJson)
        assertEquals(ModelEvent.Completed, streamed.last())
    }

    @Test
    fun openAiResponsesStreamingAndNonStreamingWorkInCommonCode() = runTest {
        val nonStreamTransport = RecordingHttpTransport(
            executeBody = """{"output":[{"type":"message","content":[{"type":"output_text","text":"resp-ok"}]},{"type":"function_call","call_id":"rc1","name":"lookup","arguments":"{\"q\":\"news\"}"}],"usage":{"input_tokens":12,"output_tokens":5}}""",
        )
        val nonStream = OpenAiModelClient(
            apiKeyProvider = { "sk-common-test" },
            model = "gpt-5.2",
            baseUrl = "https://api.openai.com/v1",
            stream = false,
            endpoint = "responses",
            transport = nonStreamTransport,
        ).complete(sampleRequest()).toList()

        assertTrue(nonStreamTransport.executed.single().url.endsWith("/responses"))
        assertEquals("resp-ok", nonStream.filterIsInstance<ModelEvent.TextDelta>().single().text)
        assertEquals("lookup", nonStream.filterIsInstance<ModelEvent.ToolCall>().single().name)

        val streamTransport = RecordingHttpTransport(
            streamChunks = listOf(
                """data: {"type":"response.output_text.delta","delta":"part1-"}""",
                """data: {"type":"response.output_text.delta","delta":"part2"}""",
                """data: {"type":"response.output_item.done","item":{"type":"function_call","call_id":"rc2","name":"done_tool","arguments":"{}"}}""",
            ),
        )
        val streamed = OpenAiModelClient(
            apiKeyProvider = { "sk-common-test" },
            model = "gpt-5.2",
            baseUrl = "https://api.openai.com/v1",
            stream = true,
            endpoint = "responses",
            transport = streamTransport,
        ).complete(sampleRequest()).toList()

        assertEquals("part1-part2", streamed.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
        assertEquals("done_tool", streamed.filterIsInstance<ModelEvent.ToolCall>().single().name)
        assertEquals(ModelEvent.Completed, streamed.last())
    }

    @Test
    fun openAiLocalAndIpv6UrlsAndErrorHandlingWorkWithoutJvmUri() = runTest {
        val localTransport = RecordingHttpTransport(executeBody = """{"choices":[{"message":{"content":"local"}}]}""")
        OpenAiModelClient(
            apiKeyProvider = { "ollama" },
            model = "llama3",
            baseUrl = "http://[::1]:11434/v1",
            transport = localTransport,
        ).complete(sampleRequest()).toList()
        assertEquals("http://[::1]:11434/v1/chat/completions", localTransport.executed.single().url)

        val authFailureTransport = RecordingHttpTransport(executeStatus = 401, executeBody = """{"error":"bad key sk-secret-123456"}""")
        val error = assertFailsWith<ModelClientException> {
            OpenAiModelClient(
                apiKeyProvider = { "sk-secret-123456" },
                model = "gpt-5.2",
                baseUrl = "https://api.openai.com/v1",
                transport = authFailureTransport,
            ).complete(sampleRequest()).toList()
        }
        assertEquals(RuntimeErrorCode.PROVIDER_AUTH_FAILED, error.code)
        assertFalse(error.message.orEmpty().contains("sk-secret-123456"))
    }

    @Test
    fun anthropicNonStreamingWithThinkingAndImageWorksInCommonCode() = runTest {
        val nonStreamTransport = RecordingHttpTransport(
            executeBody = """{"model":"claude-sonnet-4-5","content":[{"type":"thinking","thinking":"plan","signature":"sig-1"},{"type":"text","text":"done"},{"type":"tool_use","id":"tu-1","name":"lookup","input":{"k":"v"}}],"usage":{"input_tokens":8,"output_tokens":3,"cache_read_input_tokens":2}}""",
        )
        val requestWithImage = sampleRequest().copy(
            messages = listOf(
                ModelMessage(
                    role = "user",
                    content = "inspect",
                    images = listOf(ModelImage(byteArrayOf(1, 2, 3, 4), "image/png", "/img.png")),
                ),
            ),
        )
        val nonStream = AnthropicModelClient(
            apiKeyProvider = { "ak-common-test" },
            model = "claude-sonnet-4-5",
            baseUrl = "https://api.anthropic.com",
            stream = false,
            transport = nonStreamTransport,
        ).complete(requestWithImage).toList()

        val bodyText = nonStreamTransport.executed.single().body?.decodeToString().orEmpty()
        assertTrue(bodyText.contains("AQIDBA=="))
        assertTrue(nonStream.any { it is ModelEvent.ThinkingDelta && it.signature == "sig-1" })
        assertEquals("done", nonStream.filterIsInstance<ModelEvent.TextDelta>().single().text)
        assertEquals("lookup", nonStream.filterIsInstance<ModelEvent.ToolCall>().single().name)
    }

    @Test
    fun anthropicStreamingWithThinkingSignatureWorksInCommonCode() = runTest {
        val streamTransport = RecordingHttpTransport(
            streamChunks = listOf(
                """event: content_block_start""",
                """data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"deep"}}""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-stream"}}""",
                """data: {"type":"content_block_stop","index":0}""",
                """data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
                """data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"answer"}}""",
                """data: {"type":"content_block_stop","index":1}""",
            ),
        )
        val streamed = AnthropicModelClient(
            apiKeyProvider = { "ak-common-test" },
            model = "claude-sonnet-4-5",
            baseUrl = "https://api.anthropic.com",
            stream = true,
            transport = streamTransport,
        ).complete(sampleRequest()).toList()

        assertEquals("deep", streamed.filterIsInstance<ModelEvent.ThinkingDelta>().joinToString("") { it.text })
        assertTrue(streamed.filterIsInstance<ModelEvent.ThinkingDelta>().any { it.signature == "sig-stream" })
        assertEquals("answer", streamed.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
        assertEquals(ModelEvent.Completed, streamed.last())
    }

    private fun sampleRequest(): ModelRequest = ModelRequest(
        messages = listOf(ModelMessage("user", "hello")),
        tools = listOf(ModelTool("lookup", """{"type":"object","properties":{"q":{"type":"string"}}}""")),
        system = "You are concise.",
    )
}

private class RecordingHttpTransport(
    private val executeStatus: Int = 200,
    private val executeBody: String = "{}",
    private val streamChunks: List<String> = emptyList(),
) : HttpTransport {
    val executed = mutableListOf<HttpRequest>()
    val streamed = mutableListOf<HttpRequest>()

    override suspend fun execute(request: HttpRequest): HttpResponse {
        executed += request
        return HttpResponse(statusCode = executeStatus, body = executeBody.encodeToByteArray())
    }

    override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
        streamed += request
        emit(HttpEvent.Response(200, mapOf("content-type" to listOf("text/event-stream"))))
        for (chunk in streamChunks) {
            emit(HttpEvent.Data("$chunk\n\n".encodeToByteArray()))
        }
        emit(HttpEvent.Done)
    }
}
