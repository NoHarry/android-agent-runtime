package cc.noharry.agent.model

import cc.noharry.agent.kernel.core.KernelTraceRedactor
import cc.noharry.agent.kernel.core.loop.ModelCallUsage
import cc.noharry.agent.kernel.core.trace.NativePublicEventBuffer
import cc.noharry.agent.spi.AgentEvent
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private fun rawSse(vararg chunks: String) = object : HttpTransport {
        override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
            emit(HttpEvent.Response(200))
            chunks.forEach { emit(HttpEvent.Data(it.toByteArray())) }
            emit(HttpEvent.Done)
        }
        override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
    }

    private suspend fun collectAnthropicFailure(
        transport: HttpTransport,
        model: String = "claude-sonnet",
    ): Pair<ModelClientException, List<ModelEvent>> {
        val observed = mutableListOf<ModelEvent>()
        val error = try {
            AnthropicModelClient(
                { "unit-test-key" }, model = model, baseUrl = "https://provider.test", stream = true,
                transport = transport,
            ).complete(request).collect { observed += it }
            null
        } catch (failure: ModelClientException) {
            failure
        }
        return requireNotNull(error) to observed
    }

    @Test fun anthropicSseOverloadedErrorFailsWithoutUsageOrCompleted() = runBlocking {
        val (error, observed) = collectAnthropicFailure(
            rawSse(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":14313,\"output_tokens\":0}}}\n\n",
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"partial\"}}\n\n",
                "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded sk-secret12345\"}}\n\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_SERVER_ERROR, error.code)
        assertTrue(error.recoverable)
        assertTrue("Overloaded" in error.message)
        assertFalse("sk-secret12345" in error.message)
        assertEquals(listOf("partial"), eventSummary(observed))
        assertTrue(observed.filterIsInstance<ModelEvent.UsageDelta>().isEmpty())
        assertTrue(observed.none { it is ModelEvent.Completed })
    }

    @Test fun anthropicSseRateLimitErrorMapsToRateLimitedWithoutUsageOrCompleted() = runBlocking {
        val (error, observed) = collectAnthropicFailure(
            rawSse(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":500,\"output_tokens\":0}}}\n\n",
                "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"Rate limit exceeded\"}}\n\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_RATE_LIMITED, error.code)
        assertTrue(error.recoverable)
        assertTrue("Rate limit exceeded" in error.message)
        assertTrue(observed.isEmpty())
    }

    @Test fun anthropicErrorIdentifiedOnlyBySseEventNameRejectsStream() = runBlocking {
        val (overloaded, observedA) = collectAnthropicFailure(
            rawSse(
                "event: message_start\r\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":500,\"output_tokens\":0}}}\r\n\r\n",
                "event: error\r\ndata: {\"error\":{\"type\":\"overloaded_error\",\"message\":\"busy\"}}\r\n\r\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_SERVER_ERROR, overloaded.code)
        assertTrue(overloaded.recoverable)
        assertTrue("busy" in overloaded.message)
        assertTrue(observedA.isEmpty())

        val (authError, observedB) = collectAnthropicFailure(
            rawSse(
                "event: error\ndata: {\"error\":{\"status_code\":401,\"message\":\"bad key\"}}\n\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_AUTH_FAILED, authError.code)
        assertFalse(authError.recoverable)
        assertTrue("bad key" in authError.message)
        assertTrue(observedB.isEmpty())

        val (plainTextError, observedC) = collectAnthropicFailure(
            rawSse(
                "event: error\ndata: upstream overloaded\n\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_SERVER_ERROR, plainTextError.code)
        assertTrue(plainTextError.recoverable)
        assertTrue("upstream overloaded" in plainTextError.message)
        assertTrue(observedC.isEmpty())
    }

    @Test fun anthropicErrorAfterCompletedToolUseEmitsNeitherUsageNorCompletedNorPendingTool() = runBlocking {
        val (error, observed) = collectAnthropicFailure(
            rawSse(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1200,\"output_tokens\":0}}}\n\n",
                "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"first_tool\",\"input\":{}}}\n\n",
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"a\\\":1}\"}}\n\n",
                "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n",
                "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t2\",\"name\":\"pending_tool\",\"input\":{}}}\n\n",
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"b\\\":\"}}\n\n",
                "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_SERVER_ERROR, error.code)
        assertTrue(error.recoverable)
        assertEquals(listOf("first_tool"), eventSummary(observed))
        assertTrue(observed.filterIsInstance<ModelEvent.UsageDelta>().isEmpty())
        assertTrue(observed.none { it is ModelEvent.Completed })
    }

    @Test fun anthropicMessageStopFinalizesEvenWhenTransportResetsAfterward() = runBlocking {
        val resetAfterStop = object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
                emit(HttpEvent.Response(200))
                emit(HttpEvent.Data("data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":14313,\"output_tokens\":0}}}\n\n".toByteArray()))
                emit(HttpEvent.Data("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n".toByteArray()))
                emit(HttpEvent.Data("data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":419,\"cache_read_input_tokens\":1026,\"output_tokens\":32}}\n\n".toByteArray()))
                emit(HttpEvent.Data("data: {\"type\":\"message_stop\"}\n\n".toByteArray()))
                throw IOException("socket reset after message_stop")
            }
            override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
        }
        val events = AnthropicModelClient(
            { "unit-test-key" }, model = "claude-sonnet", baseUrl = "https://provider.test", stream = true,
            transport = resetAfterStop,
        ).complete(request).toList()
        assertEquals(listOf("ok", "usage", "Completed"), eventSummary(events))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 1445, outputTokens = 32, cacheReadTokens = 1026, cacheWriteTokens = 0),
            events.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )

        val resetOnTeardown = object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
                emit(HttpEvent.Response(200))
                try {
                    emit(HttpEvent.Data("data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":200,\"output_tokens\":15}}\n\n".toByteArray()))
                    emit(HttpEvent.Data("data: {\"type\":\"message_stop\"}\n\n".toByteArray()))
                } finally {
                    throw IOException("reset on close")
                }
            }
            override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
        }
        val teardownEvents = AnthropicModelClient(
            { "unit-test-key" }, model = "claude-sonnet", baseUrl = "https://provider.test", stream = true,
            transport = resetOnTeardown,
        ).complete(request).toList()
        assertEquals(listOf("usage", "Completed"), eventSummary(teardownEvents))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 200, outputTokens = 15),
            teardownEvents.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun anthropicMessageStopIgnoresTrailingUsageFrames() = runBlocking {
        val separateChunks = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":100,"cache_read_input_tokens":500,"output_tokens":0}}}""",
            """{"type":"message_delta","usage":{"output_tokens":32}}""",
            """{"type":"message_stop"}""",
            """{"type":"message_delta","usage":{"input_tokens":9999,"output_tokens":999}}""",
        )
        assertEquals(listOf("usage", "Completed"), eventSummary(separateChunks))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 600, outputTokens = 32, cacheReadTokens = 500, cacheWriteTokens = 0),
            separateChunks.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )

        val singleChunk = AnthropicModelClient(
            { "unit-test-key" }, model = "claude-sonnet", baseUrl = "https://provider.test", stream = true,
            transport = rawSse(
                "data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":100,\"output_tokens\":32}}\n\n" +
                    "data: {\"type\":\"message_stop\"}\n\n" +
                    "data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":9999,\"output_tokens\":999}}\n\n",
            ),
        ).complete(request).toList()
        assertEquals(listOf("usage", "Completed"), eventSummary(singleChunk))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 100, outputTokens = 32),
            singleChunk.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun anthropicTruncatedToolUseBlockAtCleanEofThrowsWithoutUsageOrCompleted() = runBlocking {
        val (toolError, toolObserved) = collectAnthropicFailure(
            rawSse(
                "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":14313,\"output_tokens\":0}}}\n\n",
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"demo_tool\",\"input\":{}}}\n\n",
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"q\\\":\"}}\n\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, toolError.code)
        assertTrue(toolError.recoverable)
        assertTrue(toolObserved.isEmpty())

        val (dsmlError, dsmlObserved) = collectAnthropicFailure(
            rawSse(
                "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":500,\"output_tokens\":0}}}\n\n",
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n",
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"partial dsml\"}}\n\n",
            ),
            model = "deepseek-v4-pro",
        )
        assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, dsmlError.code)
        assertTrue(dsmlError.recoverable)
        assertTrue(dsmlObserved.isEmpty())
    }

    @Test fun negativeUsageCountersNeverProduceNegativeDeltaOrUndercountCache() = runBlocking {
        val negativeInput = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":-10,"cache_read_input_tokens":500,"output_tokens":0}}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 500, outputTokens = 0, cacheReadTokens = 500, cacheWriteTokens = 0),
            negativeInput.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 500, outputTokens = 0, cacheReadTokens = 500, cacheWriteTokens = 0),
            parseObject("""{"input_tokens":-10,"cache_read_input_tokens":500}""").modelUsageDelta(),
        )

        val negativeOutput = anthropicStreamEvents(
            """{"type":"message_delta","usage":{"output_tokens":-3}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(listOf("Completed"), eventSummary(negativeOutput))
        assertNull(parseObject("""{"output_tokens":-3}""").modelUsageDelta())
    }

    @Test fun overflowingUsageCountersClampToIntMaxWithoutNegativeWrap() = runBlocking {
        val events = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":2147483647,"cache_read_input_tokens":500,"output_tokens":10}}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = Int.MAX_VALUE, outputTokens = 10, cacheReadTokens = 500, cacheWriteTokens = 0),
            events.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = Int.MAX_VALUE, outputTokens = 0, cacheReadTokens = 500, cacheWriteTokens = 0),
            parseObject("""{"input_tokens":2147483647,"cache_read_input_tokens":500}""").modelUsageDelta(),
        )
    }

    @Test fun malformedUsageCountersDoNotThrowAndPreservePriorValidValues() = runBlocking {
        assertNull(parseObject("""{"input_tokens":{}}""").int("input_tokens"))
        assertNull(parseObject("""{"input_tokens":[]}""").int("input_tokens"))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 0, outputTokens = 12),
            parseObject("""{"input_tokens":{},"output_tokens":12}""").modelUsageDelta(),
        )

        val objectInput = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":{},"output_tokens":12}}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 0, outputTokens = 12),
            objectInput.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )

        val badAfterValid = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":300,"cache_read_input_tokens":200,"output_tokens":5}}}""",
            """{"type":"message_delta","usage":{"input_tokens":"bad","cache_read_input_tokens":{},"output_tokens":20}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 500, outputTokens = 20, cacheReadTokens = 200, cacheWriteTokens = 0),
            badAfterValid.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun nestedTokenDetailObjectsMergeFieldByFieldAcrossStreamFrames() = runBlocking {
        val events = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":1000,"input_tokens_details":{"cached_tokens":500},"output_tokens":10,"output_tokens_details":{"reasoning_tokens":12}}}}""",
            """{"type":"message_delta","usage":{"input_tokens_details":{"cache_write_tokens":40,"cached_tokens":null},"output_tokens":45,"output_tokens_details":{"text_tokens":33,"reasoning_tokens":"bad"}}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(
            ModelEvent.UsageDelta(
                inputTokens = 1000,
                outputTokens = 45,
                reasoningTokens = 12,
                cacheReadTokens = 500,
                cacheWriteTokens = 40,
            ),
            events.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun asyncFlowOnProducerDeliversFinalizedUsageBeforePostStopIoException() = runBlocking {
        val transport = object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> = flow<Result<HttpEvent>> {
                emit(Result.success(HttpEvent.Response(200)))
                emit(Result.success(HttpEvent.Data("data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":14313,\"output_tokens\":0}}}\n\n".toByteArray())))
                emit(Result.success(HttpEvent.Data("data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":419,\"cache_read_input_tokens\":1026,\"output_tokens\":32}}\n\n".toByteArray())))
                emit(Result.success(HttpEvent.Data("data: {\"type\":\"message_stop\"}\n\n".toByteArray())))
                currentCoroutineContext().ensureActive()
                emit(Result.failure(IOException("async post-stop reset")))
            }.flowOn(Dispatchers.IO).transform { result -> emit(result.getOrThrow()) }
            override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
        }
        repeat(50) {
            val events = AnthropicModelClient(
                { "unit-test-key" }, model = "claude-sonnet", baseUrl = "https://provider.test", stream = true,
                transport = transport,
            ).complete(request).toList()
            assertEquals(
                ModelEvent.UsageDelta(inputTokens = 1445, outputTokens = 32, cacheReadTokens = 1026),
                events.filterIsInstance<ModelEvent.UsageDelta>().single(),
            )
            assertEquals(ModelEvent.Completed, events.last())
        }
    }

    @Test fun cancellationAfterMessageStopStillPropagates() = runBlocking {
        val cancelledAfterStop = object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
                emit(HttpEvent.Response(200))
                try {
                    emit(HttpEvent.Data("data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":100,\"output_tokens\":10}}\n\n".toByteArray()))
                    emit(HttpEvent.Data("data: {\"type\":\"message_stop\"}\n\n".toByteArray()))
                } finally {
                    throw CancellationException("caller cancelled")
                }
            }
            override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
        }
        val cancelled = try {
            AnthropicModelClient(
                { "unit-test-key" }, model = "claude-sonnet", baseUrl = "https://provider.test", stream = true,
                transport = cancelledAfterStop,
            ).complete(request).toList()
            null
        } catch (ce: CancellationException) {
            ce
        }
        assertEquals("caller cancelled", cancelled?.message)
    }

    @Test fun unfinishedTextAndThinkingBlocksFailAtEofAndMessageStopWithoutUsage() = runBlocking {
        val (textEof, textEofEvents) = collectAnthropicFailure(
            rawSse(
                "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":800,\"output_tokens\":0}}}\n\n",
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n",
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"partial\"}}\n\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, textEof.code)
        assertEquals(listOf("partial"), eventSummary(textEofEvents))
        assertTrue(textEofEvents.filterIsInstance<ModelEvent.UsageDelta>().isEmpty())
        assertTrue(textEofEvents.none { it is ModelEvent.Completed })

        val (thinkingEof, thinkingEofEvents) = collectAnthropicFailure(
            rawSse(
                "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":800,\"output_tokens\":0}}}\n\n",
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\n\n",
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"ponder\"}}\n\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, thinkingEof.code)
        assertEquals(listOf("ponder"), eventSummary(thinkingEofEvents))
        assertTrue(thinkingEofEvents.filterIsInstance<ModelEvent.UsageDelta>().isEmpty())
        assertTrue(thinkingEofEvents.none { it is ModelEvent.Completed })

        val (textStop, textStopEvents) = collectAnthropicFailure(
            rawSse(
                "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":800,\"output_tokens\":0}}}\n\n",
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n",
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"cut\"}}\n\n",
                "data: {\"type\":\"message_stop\"}\n\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, textStop.code)
        assertEquals(listOf("cut"), eventSummary(textStopEvents))
        assertTrue(textStopEvents.filterIsInstance<ModelEvent.UsageDelta>().isEmpty())
        assertTrue(textStopEvents.none { it is ModelEvent.Completed })
    }

    @Test fun standaloneContentBlockDeltaWithoutStartStillCompletesOnMessageStop() = runBlocking {
        val events = anthropicStreamEvents(
            """{"type":"message_start","message":{"usage":{"input_tokens":100,"output_tokens":0}}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hello"}}""",
            """{"type":"message_delta","usage":{"output_tokens":5}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(listOf("hello", "usage", "Completed"), eventSummary(events))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 100, outputTokens = 5),
            events.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun emptyDataNamedErrorStopAndPingEventsAreHandledInAnthropicStreams() = runBlocking {
        val (errorAfterTool, observedError) = collectAnthropicFailure(
            rawSse(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":900,\"output_tokens\":0}}}\n\n",
                "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"done_tool\",\"input\":{}}}\n\n",
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}}\n\n",
                "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n",
                "event: error\ndata:\n\n",
            ),
        )
        assertEquals(RuntimeErrorCode.PROVIDER_SERVER_ERROR, errorAfterTool.code)
        assertTrue(errorAfterTool.recoverable)
        assertEquals(listOf("done_tool"), eventSummary(observedError))
        assertTrue(observedError.filterIsInstance<ModelEvent.UsageDelta>().isEmpty())
        assertTrue(observedError.none { it is ModelEvent.Completed })

        val stopAndPing = AnthropicModelClient(
            { "unit-test-key" }, model = "claude-sonnet", baseUrl = "https://provider.test", stream = true,
            transport = rawSse(
                "event: ping\ndata:\n\n",
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100,\"cache_read_input_tokens\":400,\"output_tokens\":0}}}\n\n",
                "event: ping\ndata:\n\n",
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":14}}\n\n",
                "event: message_stop\ndata:\n\n",
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":9999,\"output_tokens\":999}}\n\n",
            ),
        ).complete(request).toList()
        assertEquals(listOf("usage", "Completed"), eventSummary(stopAndPing))
        assertEquals(
            ModelEvent.UsageDelta(inputTokens = 500, outputTokens = 14, cacheReadTokens = 400),
            stopAndPing.filterIsInstance<ModelEvent.UsageDelta>().single(),
        )
    }

    @Test fun openAiStreamsStillIgnoreBlankAndPingFrames() = runBlocking {
        val chatEvents = OpenAiModelClient(
            { "unit-test-key" }, model = "gpt-5", baseUrl = "https://provider.test/v1", stream = true,
            transport = rawSse(
                "event: ping\ndata:\n\n",
                "data:\n\n",
                "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n",
                "data: [DONE]\n\n",
            ),
        ).complete(request).toList()
        assertEquals(listOf("hi", "Completed"), eventSummary(chatEvents))

        val responseEvents = OpenAiModelClient(
            { "unit-test-key" }, model = "gpt-5", baseUrl = "https://provider.test/v1", stream = true, endpoint = "responses",
            transport = rawSse(
                "event: ping\ndata:\n\n",
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n",
                "data: [DONE]\n\n",
            ),
        ).complete(request).toList()
        assertEquals(listOf("ok", "Completed"), eventSummary(responseEvents))
    }

    @Test fun saturatedCacheCountersPreserveRepresentableBreakdownAndAvoidOverflow() = runBlocking {
        val maxReadAndWrite = parseObject(
            """{"input_tokens":2147483647,"cache_read_input_tokens":2147483647,"cache_creation_input_tokens":30,"output_tokens":12}""",
        ).modelUsageDelta()
        assertEquals(
            ModelEvent.UsageDelta(
                inputTokens = Int.MAX_VALUE,
                outputTokens = 12,
                cacheReadTokens = Int.MAX_VALUE,
                cacheWriteTokens = 0,
            ),
            maxReadAndWrite,
        )
        assertTrue(
            requireNotNull(maxReadAndWrite).cacheReadTokens.toLong() + maxReadAndWrite.cacheWriteTokens.toLong() <=
                maxReadAndWrite.inputTokens.toLong(),
        )

        val partialHeadroom = parseObject(
            """{"input_tokens":100,"cache_read_input_tokens":2147483637,"cache_creation_input_tokens":30,"output_tokens":5}""",
        ).modelUsageDelta()
        assertEquals(
            ModelEvent.UsageDelta(
                inputTokens = Int.MAX_VALUE,
                outputTokens = 5,
                cacheReadTokens = Int.MAX_VALUE - 10,
                cacheWriteTokens = 10,
            ),
            partialHeadroom,
        )

        val callUsage = ModelCallUsage()
        callUsage.add(ModelEvent.UsageDelta(inputTokens = Int.MAX_VALUE, outputTokens = 10, cacheReadTokens = Int.MAX_VALUE, cacheWriteTokens = 0))
        callUsage.add(ModelEvent.UsageDelta(inputTokens = 50, outputTokens = 20, cacheReadTokens = 10, cacheWriteTokens = 30))
        val emitted = mutableListOf<AgentEvent>()
        callUsage.publish(NativePublicEventBuffer(runId = "sat", redactor = KernelTraceRedactor { it }, emitEvent = { emitted += it }))
        val published = emitted.filterIsInstance<AgentEvent.TokenUsageDelta>().single()
        assertEquals(Int.MAX_VALUE, published.inputTokens)
        assertEquals(30, published.outputTokens)
        assertEquals(Int.MAX_VALUE, published.cacheReadTokens)
        assertEquals(0, published.cacheWriteTokens)
    }

    @Test fun modelCallUsageIsPermutationInvariantAcrossOrderingsAndOverflow() = runBlocking {
        suspend fun publish(vararg deltas: ModelEvent.UsageDelta): AgentEvent.TokenUsageDelta {
            val usage = ModelCallUsage()
            deltas.forEach(usage::add)
            val emitted = mutableListOf<AgentEvent>()
            usage.publish(NativePublicEventBuffer(runId = "perm", redactor = KernelTraceRedactor { it }, emitEvent = { emitted += it }))
            return emitted.filterIsInstance<AgentEvent.TokenUsageDelta>().single()
        }

        val cacheFirst = publish(ModelEvent.UsageDelta(cacheReadTokens = 100), ModelEvent.UsageDelta(inputTokens = 200))
        val inputFirst = publish(ModelEvent.UsageDelta(inputTokens = 200), ModelEvent.UsageDelta(cacheReadTokens = 100))
        assertEquals(200, cacheFirst.inputTokens)
        assertEquals(100, cacheFirst.cacheReadTokens)
        assertEquals(0, cacheFirst.cacheWriteTokens)
        assertEquals(inputFirst, cacheFirst)

        val parts = listOf(
            ModelEvent.UsageDelta(inputTokens = 120),
            ModelEvent.UsageDelta(cacheReadTokens = 100),
            ModelEvent.UsageDelta(cacheWriteTokens = 50, outputTokens = 7),
        )
        val permutations = listOf(
            listOf(0, 1, 2), listOf(0, 2, 1), listOf(1, 0, 2),
            listOf(1, 2, 0), listOf(2, 0, 1), listOf(2, 1, 0),
        )
        val expectedFloor = publish(*parts.toTypedArray())
        assertEquals(150, expectedFloor.inputTokens)
        assertEquals(7, expectedFloor.outputTokens)
        assertEquals(100, expectedFloor.cacheReadTokens)
        assertEquals(50, expectedFloor.cacheWriteTokens)
        permutations.forEach { order ->
            assertEquals(expectedFloor, publish(parts[order[0]], parts[order[1]], parts[order[2]]))
        }

        val overflowA = ModelEvent.UsageDelta(inputTokens = 100, cacheReadTokens = Int.MAX_VALUE - 10, reasoningTokens = Int.MAX_VALUE)
        val overflowB = ModelEvent.UsageDelta(inputTokens = 500, cacheWriteTokens = 30, outputTokens = Int.MAX_VALUE, reasoningTokens = 50)
        val overflowC = ModelEvent.UsageDelta(outputTokens = 10, inputTokens = -20)
        val saturatedForward = publish(overflowA, overflowB, overflowC)
        val saturatedReverse = publish(overflowC, overflowB, overflowA)
        assertEquals(saturatedForward, saturatedReverse)
        assertEquals(Int.MAX_VALUE, saturatedForward.inputTokens)
        assertEquals(Int.MAX_VALUE, saturatedForward.outputTokens)
        assertEquals(Int.MAX_VALUE, saturatedForward.reasoningTokens)
        assertEquals(Int.MAX_VALUE - 10, saturatedForward.cacheReadTokens)
        assertEquals(10, saturatedForward.cacheWriteTokens)
    }

    @Test fun cancelledProviderStreamAndExecutePropagateCancellationInsteadOfTransportFailure() = runBlocking {
        suspend fun assertCancelsCleanly(runCall: suspend (HttpTransport) -> Unit) {
            val started = CompletableDeferred<Unit>()
            val transport = object : HttpTransport {
                override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
                    emit(HttpEvent.Response(200))
                    started.complete(Unit)
                    try { awaitCancellation() } catch (_: CancellationException) { throw IOException("Canceled") }
                }
                override suspend fun execute(request: HttpRequest): HttpResponse {
                    started.complete(Unit)
                    try { awaitCancellation() } catch (_: CancellationException) { throw IOException("Canceled") }
                }
            }
            var failure: Throwable? = null
            val job = launch(Dispatchers.IO) {
                try { runCall(transport) } catch (t: Throwable) { failure = t; throw t }
            }
            started.await()
            job.cancel()
            job.join()
            assertTrue("expected CancellationException, got $failure", failure is CancellationException)
        }

        assertCancelsCleanly { transport ->
            AnthropicModelClient({ "k" }, model = "claude-sonnet", baseUrl = "https://provider.test", stream = true, transport = transport)
                .complete(request).toList()
        }
        assertCancelsCleanly { transport ->
            OpenAiModelClient({ "k" }, model = "gpt-5", baseUrl = "https://provider.test/v1", stream = true, endpoint = "responses", transport = transport)
                .complete(request).toList()
        }
        assertCancelsCleanly { transport ->
            OpenAiModelClient({ "k" }, model = "gpt-5", baseUrl = "https://provider.test/v1", stream = false, transport = transport)
                .complete(request).toList()
        }
    }
}
