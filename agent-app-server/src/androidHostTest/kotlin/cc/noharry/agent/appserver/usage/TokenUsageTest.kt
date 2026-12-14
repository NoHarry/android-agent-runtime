package cc.noharry.agent.appserver.usage
import cc.noharry.agent.appserver.protocol.TokenUsageState
import cc.noharry.agent.model.AnthropicModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenUsageTest {
    @Test
    fun parsesOpenAiCompatibleUsage() {
        val delta = parseTokenUsage(
            """
                {
                  "usage": {
                    "prompt_tokens": 120,
                    "completion_tokens": 30,
                    "total_tokens": 150,
                    "prompt_tokens_details": {"cached_tokens": 60}
                  }
                }
            """.trimIndent(),
        )

        assertNotNull(delta)
        val state = TokenUsageState().plus(delta!!)
        assertEquals(120, state.inputTokens)
        assertEquals(30, state.outputTokens)
        assertEquals(150, state.totalTokens)
        assertEquals(60, state.cachedInputTokens)
        assertEquals(50, state.cacheHitRate)
    }

    @Test
    fun parsesAServicesOwnCacheHitAndMissFields() {
        val delta = parseTokenUsage(
            """
                {"usage":{
                  "prompt_tokens":150,
                  "completion_tokens":20,
                  "total_tokens":170,
                  "cache_hit_tokens":100,
                  "cache_miss_tokens":50
                }}
            """.trimIndent(),
            listOf(cc.noharry.agent.appserver.model.UsageFields("cache_hit_tokens", "cache_miss_tokens")),
        )

        assertNotNull(delta)
        val state = TokenUsageState().plus(delta!!)
        assertEquals(100, state.cachedInputTokens)
        assertEquals(66, state.cacheHitRate)
    }

    @Test
    fun parsesAnthropicCompatibleSseUsage() {
        val delta = parseTokenUsage(
            """
                data: {"type":"message_delta","usage":{"output_tokens":1}}
                data: {"type":"message_stop","usage":{"input_tokens":10,"output_tokens":5,"cache_read_input_tokens":4,"cache_creation_input_tokens":6}}
                data: [DONE]
            """.trimIndent(),
        )

        assertNotNull(delta)
        val state = TokenUsageState().plus(delta!!)
        // Anthropic input_tokens excludes cache fields: 10 + 4 + 6 = 20
        assertEquals(20, state.inputTokens)
        assertEquals(5, state.outputTokens)
        assertEquals(25, state.totalTokens)
        assertEquals(4, state.cachedInputTokens)
        assertEquals(6, state.cacheWriteTokens)
        assertEquals(20, state.cacheHitRate)
    }

    @Test
    fun anthropicWarmCacheIsNotAlwaysOneHundredPercent() {
        // Common warm-cache shape: large read, zero creation, small uncached input.
        val delta = parseTokenUsage(
            """
                {"usage":{
                  "input_tokens":100,
                  "output_tokens":20,
                  "cache_read_input_tokens":1900,
                  "cache_creation_input_tokens":0
                }}
            """.trimIndent(),
        )

        assertNotNull(delta)
        val state = TokenUsageState().plus(delta!!)
        assertEquals(2000, state.inputTokens)
        assertEquals(1900, state.cachedInputTokens)
        assertEquals(0, state.cacheWriteTokens)
        assertEquals(95, state.cacheHitRate)
    }

    @Test
    fun mapsAgentEventTokenUsageWithoutDoubleCountingInclusiveInput() {
        val delta = cc.noharry.agent.Usage(
            inputTokens = 2000,
            outputTokens = 20,
            cacheReadTokens = 1900,
            cacheWriteTokens = 0,
        ).toUsageDelta()
        val state = TokenUsageState().plus(delta)
        assertEquals(2000, state.inputTokens)
        assertEquals(95, state.cacheHitRate)
    }

    @Test
    fun parsesAnthropicMessageStartNestedUsage() {
        val delta = parseTokenUsage(
            """
                data: {"type":"message_start","message":{"usage":{"input_tokens":12,"output_tokens":0,"cache_read_input_tokens":88,"cache_creation_input_tokens":0}}}
                data: [DONE]
            """.trimIndent(),
        )
        assertNotNull(delta)
        val state = TokenUsageState().plus(delta!!)
        assertEquals(100, state.inputTokens)
        assertEquals(88, state.cacheHitRate)
    }

    @Test
    fun parsesOpenAiResponsesNestedStreamingUsage() {
        val delta = parseTokenUsage(
            """
                data: {"type":"response.created","response":{"usage":null}}
                data: {"type":"response.completed","response":{"usage":{"input_tokens":100,"output_tokens":10,"total_tokens":110,"input_tokens_details":{"cached_tokens":40}}}}
                data: [DONE]
            """.trimIndent(),
        )

        assertNotNull(delta)
        val state = TokenUsageState().plus(delta!!)
        assertEquals(100, state.inputTokens)
        assertEquals(10, state.outputTokens)
        assertEquals(110, state.totalTokens)
        assertEquals(40, state.cachedInputTokens)
        assertEquals(40, state.cacheHitTokens)
        assertEquals(60, state.cacheMissTokens)
        assertEquals(40, state.cacheHitRate)
    }

    @Test
    fun ignoresResponsesWithoutUsage() {
        assertNull(parseTokenUsage("""{"choices":[]}"""))
    }

    @Test
    fun saturatesLargeCountersWithoutNegativeTotalsOrBrokenCacheAccounting() = runBlocking {
        val modelDeltaA = streamAnthropicUsage(
            """{"input_tokens":2147483647,"cache_read_input_tokens":500,"output_tokens":10}""",
        )
        val deltaA = modelDeltaA.toPublicUsage().toUsageDelta()
        assertEquals(Int.MAX_VALUE, deltaA.inputTokens)
        assertEquals(10, deltaA.outputTokens)
        assertEquals(Int.MAX_VALUE, deltaA.totalTokens)
        assertEquals(500, deltaA.cachedInputTokens)
        assertEquals(0, deltaA.cacheWriteTokens)
        assertEquals(Int.MAX_VALUE - 500, deltaA.cacheMissTokens)

        val modelDeltaB = streamAnthropicUsage(
            """{"input_tokens":2147483647,"cache_read_input_tokens":2147483647,"cache_creation_input_tokens":30,"output_tokens":12}""",
        )
        assertEquals(Int.MAX_VALUE, modelDeltaB.inputTokens)
        assertEquals(Int.MAX_VALUE, modelDeltaB.cacheReadTokens)
        assertEquals(0, modelDeltaB.cacheWriteTokens)
        val deltaB = modelDeltaB.toPublicUsage().toUsageDelta()
        assertEquals(Int.MAX_VALUE, deltaB.inputTokens)
        assertEquals(12, deltaB.outputTokens)
        assertEquals(Int.MAX_VALUE, deltaB.totalTokens)
        assertEquals(Int.MAX_VALUE, deltaB.cachedInputTokens)
        assertEquals(0, deltaB.cacheWriteTokens)
        assertEquals(0, deltaB.cacheMissTokens)
        assertEquals(
            deltaB,
            parseTokenUsage(
                """{"usage":{"input_tokens":2147483647,"cache_read_input_tokens":2147483647,"cache_creation_input_tokens":30,"output_tokens":12}}""",
            ),
        )
    }

    @Test
    fun accumulatesSaturatedUsageStatesWithoutWraparound() {
        val deltaA = cc.noharry.agent.Usage(
            inputTokens = Int.MAX_VALUE,
            outputTokens = 10,
            cacheReadTokens = 500,
            cacheWriteTokens = 0,
        ).toUsageDelta()
        val deltaB = cc.noharry.agent.Usage(
            inputTokens = Int.MAX_VALUE,
            outputTokens = 12,
            cacheReadTokens = Int.MAX_VALUE,
            cacheWriteTokens = 30,
        ).toUsageDelta()
        val accumulated = TokenUsageState().plus(deltaA).plus(deltaB)
        assertEquals(2, accumulated.requestCount)
        assertEquals(Int.MAX_VALUE, accumulated.inputTokens)
        assertEquals(22, accumulated.outputTokens)
        assertEquals(Int.MAX_VALUE, accumulated.totalTokens)
        assertEquals(Int.MAX_VALUE, accumulated.cachedInputTokens)
        assertEquals(0, accumulated.cacheWriteTokens)
        assertEquals(100, accumulated.cacheHitRate)

        val combined = accumulated + accumulated
        assertEquals(4, combined.requestCount)
        assertEquals(Int.MAX_VALUE, combined.inputTokens)
        assertEquals(44, combined.outputTokens)
        assertEquals(Int.MAX_VALUE, combined.totalTokens)
        assertTrue(combined.cachedInputTokens.toLong() + combined.cacheWriteTokens.toLong() <= combined.inputTokens.toLong())
        assertTrue(combined.cacheHitTokens.toLong() + combined.cacheMissTokens.toLong() <= combined.inputTokens.toLong())
    }

    private suspend fun streamAnthropicUsage(usageJson: String): ModelEvent.UsageDelta {
        val transport = object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
                emit(HttpEvent.Response(200))
                emit(HttpEvent.Data("data: {\"type\":\"message_start\",\"message\":{\"usage\":$usageJson}}\n\n".toByteArray()))
                emit(HttpEvent.Data("data: {\"type\":\"message_stop\"}\n\n".toByteArray()))
                emit(HttpEvent.Done)
            }
            override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
        }
        return AnthropicModelClient(
            { "unit-test-key" },
            model = "claude-sonnet",
            baseUrl = "https://provider.test",
            stream = true,
            transport = transport,
        ).complete(ModelRequest(messages = listOf(ModelMessage("user", "hi"))))
            .toList()
            .filterIsInstance<ModelEvent.UsageDelta>()
            .single()
    }

    private fun ModelEvent.UsageDelta.toPublicUsage(): cc.noharry.agent.Usage =
        cc.noharry.agent.Usage(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            reasoningTokens = reasoningTokens,
            cacheReadTokens = cacheReadTokens,
            cacheWriteTokens = cacheWriteTokens,
        )
}
