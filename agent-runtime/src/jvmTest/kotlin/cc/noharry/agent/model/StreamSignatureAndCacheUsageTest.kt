package cc.noharry.agent.model

import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A streamed thinking block's signature reaches the loop, and the Responses API's cached tokens are counted. */
class StreamSignatureAndCacheUsageTest {
    private fun sse(vararg payloads: String) = object : HttpTransport {
        override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
            emit(HttpEvent.Response(200))
            payloads.forEach { emit(HttpEvent.Data("data: $it\n\n".toByteArray())) }
            emit(HttpEvent.Done)
        }
        override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
    }

    private val request = ModelRequest(messages = listOf(ModelMessage("user", "我有点冷")))

    @Test fun anAnthropicThinkingBlocksSignatureIsEmittedWhenItArrives() = runBlocking {
        val events = AnthropicModelClient(
            { "unit-test-key" }, model = "claude-sonnet", baseUrl = "https://provider.test", stream = true,
            transport = sse(
                """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"先看温度。"}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"EqQBsig"}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"message_stop"}""",
            ),
        ).complete(request).toList()
        val thinking = events.filterIsInstance<ModelEvent.ThinkingDelta>()
        assertEquals("先看温度。", thinking.joinToString("") { it.text })
        assertEquals("EqQBsig", thinking.last().signature)
    }

    @Test fun theResponsesApisCachedInputTokensAreCounted() = runBlocking {
        val events = OpenAiModelClient(
            { "unit-test-key" }, model = "gpt-5", baseUrl = "https://provider.test/v1", stream = true, endpoint = "responses",
            transport = sse(
                """{"type":"response.output_text.delta","delta":"好"}""",
                """{"type":"response.completed","response":{"usage":{"input_tokens":1200,"input_tokens_details":{"cached_tokens":1024},"output_tokens":30}}}""",
            ),
        ).complete(request).toList()
        assertEquals(1024, events.filterIsInstance<ModelEvent.UsageDelta>().sumOf { it.cacheReadTokens })
    }

    @Test fun responseCacheWritesAreCountedOnceInBothModes() = runBlocking {
        val body = """{"status":"completed","usage":{"input_tokens":1200,"input_tokens_details":{"cached_tokens":1024,"cache_write_tokens":128}}}"""
        val transport = FakeHttpTransport(
            executeResponse = providerResponse(body),
            streamText = """data: {"type":"response.completed","response":$body}""",
        )
        for (stream in listOf(false, true)) {
            val client = OpenAiModelClient({ "key" }, "gpt-6.3-astra", stream = stream, endpoint = "responses", transport = transport)
            val usage = client.complete(request).toList().filterIsInstance<ModelEvent.UsageDelta>().single()
            assertEquals(128, usage.cacheWriteTokens)
            assertEquals(1024, usage.cacheReadTokens)
            assertEquals(1200, usage.inputTokens)
        }
        val usage = parseObject("""{"input_tokens":256,"prompt_cache_miss_tokens":0,"input_tokens_details":{"cache_write_tokens":128}}""")
        assertEquals(0, usage.modelUsageDelta()?.cacheWriteTokens)
        val creation = parseObject("""{"cache_creation_input_tokens":64,"input_tokens_details":{"cache_write_tokens":128}}""")
        assertEquals(64, creation.modelUsageDelta()?.cacheWriteTokens)
    }

    private suspend fun anthropicStreamEvents(vararg payloads: String): List<ModelEvent> =
        AnthropicModelClient(
            { "unit-test-key" },
            model = "claude-sonnet",
            baseUrl = "https://provider.test",
            stream = true,
            transport = sse(*payloads),
        ).complete(request).toList()

    @Test fun ollamaCloudDownwardUsageCorrectionOverridesMessageStartEstimate() = runBlocking {
        val events = anthropicStreamEvents(
            """{"type":"message_start","message":{"model":"qwen3.5","usage":{"input_tokens":14313,"output_tokens":0}}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"tap"}}""",
            """{"type":"message_delta","usage":{"input_tokens":419,"cache_read_input_tokens":1026,"output_tokens":32}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(listOf("metadata", "tap", "usage", "Completed"), eventSummary(events))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 1445, outputTokens = 32, cacheReadTokens = 1026, cacheWriteTokens = 0),
            events.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )

        val fullCacheHit = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":14313,"output_tokens":0}}}""",
            """{"type":"message_delta","usage":{"input_tokens":0,"cache_read_input_tokens":1445,"output_tokens":32}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 1445, outputTokens = 32, cacheReadTokens = 1445, cacheWriteTokens = 0),
            fullCacheHit.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun standardAnthropicMergesMessageStartCacheWithMessageDeltaOutput() = runBlocking {
        val events = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":100,"cache_read_input_tokens":500,"cache_creation_input_tokens":50,"output_tokens":1}}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
            """{"type":"message_delta","usage":{"output_tokens":42}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(listOf("ok", "usage", "Completed"), eventSummary(events))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 650, outputTokens = 42, cacheReadTokens = 500, cacheWriteTokens = 50),
            events.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun multipleMessageDeltasApplyLatestInputAndOutputCounts() = runBlocking {
        val events = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":14000,"output_tokens":0}}}""",
            """{"type":"message_delta","usage":{"input_tokens":500,"cache_read_input_tokens":1000,"output_tokens":12}}""",
            """{"type":"message_delta","usage":{"input_tokens":450,"output_tokens":40}}""",
        )
        assertEquals(listOf("usage", "Completed"), eventSummary(events))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 1450, outputTokens = 40, cacheReadTokens = 1000, cacheWriteTokens = 0),
            events.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun messageDeltaWithoutCacheReadPreservesMessageStartCacheRead() = runBlocking {
        val omitted = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":100,"cache_read_input_tokens":500,"output_tokens":1}}}""",
            """{"type":"message_delta","usage":{"input_tokens":120,"output_tokens":20}}""",
        )
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 620, outputTokens = 20, cacheReadTokens = 500, cacheWriteTokens = 0),
            omitted.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )

        val explicitNulls = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":100,"cache_read_input_tokens":500,"cache_creation_input_tokens":50,"output_tokens":1}}}""",
            """{"type":"message_delta","usage":{"input_tokens":null,"cache_read_input_tokens":null,"cache_creation_input_tokens":null,"output_tokens":20}}""",
        )
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 650, outputTokens = 20, cacheReadTokens = 500, cacheWriteTokens = 50),
            explicitNulls.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun cleanStreamWithOnlyMessageStartStillEmitsUsageBeforeCompleted() = runBlocking {
        val events = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":200,"cache_read_input_tokens":300,"output_tokens":5}}}""",
        )
        assertEquals(listOf("usage", "Completed"), eventSummary(events))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 500, outputTokens = 5, cacheReadTokens = 300, cacheWriteTokens = 0),
            events.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun streamFailureAfterMessageStartDoesNotEmitPlaceholderUsage() = runBlocking {
        val failingTransport = object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
                emit(HttpEvent.Response(200))
                emit(HttpEvent.Data("data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":14313,\"output_tokens\":0}}}\n\n".toByteArray()))
                emit(HttpEvent.Data("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"partial\"}}\n\n".toByteArray()))
                throw IOException("stream reset")
            }
            override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
        }
        val observed = mutableListOf<ModelEvent>()
        val error = try {
            AnthropicModelClient(
                { "unit-test-key" }, model = "claude-sonnet", baseUrl = "https://provider.test", stream = true,
                transport = failingTransport,
            ).complete(request).collect { observed += it }
            null
        } catch (failure: ModelClientException) {
            failure
        }
        assertEquals(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, requireNotNull(error).code)
        assertEquals(listOf("partial"), eventSummary(observed))
        assertTrue(observed.filterIsInstance<ModelEvent.UsageDelta>().isEmpty())
    }
}
