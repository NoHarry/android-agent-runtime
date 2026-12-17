package cc.noharry.agent.models

import cc.noharry.agent.models.wire.GoogleGenerativeAiModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class GoogleStreamSafetyTest {
    private val request = ModelRequest(listOf(ModelMessage("user", "hi")))
    private val stop = """data: {"candidates":[{"finishReason":"STOP"}]}"""

    private fun client(http: ModelTestTransport, stream: Boolean = true) =
        GoogleGenerativeAiModelClient("m", auth = ModelAuth.ApiKey("fixture"), stream = stream, transport = http)

    @Test
    fun singleByteChunksPreserveTwoThreeAndFourByteCharactersAndCrLf() = runTest {
        val bytes = ("\uFEFF: hello\r\n" +
            "data: {\"candidates\":[\r\n" +
            """data: {"content":{"parts":[{"text":"A雪B"},{"text":"é🌙"}]}}]}""" +
            "\r\n\r\n$stop\r\n\r\n").encodeToByteArray()
        val events = client(ModelTestTransport(bytes, chunkSize = 1)).complete(request).toList()
        assertEquals(listOf("A雪B", "é🌙"), events.filterIsInstance<ModelEvent.TextDelta>().map { it.text })
        assertEquals(ModelEvent.Completed, events.last())
    }

    @Test
    fun malformedJsonAndInvalidUtf8FailInBothModes() = runTest {
        val broken = listOf(
            "{".encodeToByteArray(),
            "[]".encodeToByteArray(),
            """{"candidates":42}""".encodeToByteArray(),
            """{"candidates":[{"finishReason":"STOP","content":{"parts":[0]}}]}""".encodeToByteArray(),
            """{"x":"""".encodeToByteArray() + byteArrayOf(-23) + "\"}".encodeToByteArray(),
        )
        for (bytes in broken) {
            val malformed = RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED
            assertFailure(ModelTestTransport(bytes, false), malformed, stream = false)
            val sse = "data: ".encodeToByteArray() + bytes + "\n\n$stop\n\n".encodeToByteArray()
            assertFailure(ModelTestTransport(sse), malformed)
            assertFailure(ModelTestTransport(sse, false), malformed)
        }
    }

    @Test
    fun missingTerminalCandidateIsRecoverableWithOrWithoutDoneEvent() = runTest {
        val text = """data: {"candidates":[{"content":{"parts":[{"text":"partial"}]}}]}"""
        for (reason in listOf("", "FINISH_REASON_UNSPECIFIED")) {
            val tail = """data: {"candidates":[{"finishReason":"$reason"}]}"""
            val bytes = "$text\n\n$tail\n\ndata: [DONE]\n\n".encodeToByteArray()
            for (http in listOf(ModelTestTransport(bytes), ModelTestTransport(bytes, false), ModelTestTransport(bytes, done = false))) {
                assertFailure(http, RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, recoverable = true)
            }
        }
    }

    @Test
    fun inBandErrorsOverrideSuccessfulHttpStatusAndTerminalCandidate() = runTest {
        val auth = """{"error":{"code":403,"message":"permission denied"}}"""
        val rate = """{"error":{"status":"RESOURCE_EXHAUSTED","message":"try later"}}"""
        val unavailable = """{"error":{"code":503}}"""
        assertFailure(ModelTestTransport(auth.encodeToByteArray(), false), RuntimeErrorCode.PROVIDER_AUTH_FAILED, stream = false)
        assertFailure(ModelTestTransport(auth.encodeToByteArray()), RuntimeErrorCode.PROVIDER_AUTH_FAILED)
        val sse = "$stop\n\ndata: $rate\n\n".encodeToByteArray()
        assertFailure(ModelTestTransport(sse), RuntimeErrorCode.PROVIDER_RATE_LIMITED, recoverable = true)
        assertFailure(ModelTestTransport("data: $unavailable".encodeToByteArray(), false), RuntimeErrorCode.PROVIDER_SERVER_ERROR, true)
    }

    @Test
    fun redirectsAreHttpErrorsEvenWhenTheBodyLooksComplete() = runTest {
        for (streaming in listOf(false, true)) {
            val http = ModelTestTransport(stop.encodeToByteArray(), streaming, status = 307)
            assertFailure(http, RuntimeErrorCode.PROVIDER_HTTP_ERROR)
            assertEquals(1, http.captured.size)
        }
    }

    @Test
    fun eventLimitCoversLongLinesAndAccumulatedMultilineData() = runTest {
        val long = "data: " + "x".repeat(4 * 1024 * 1024)
        val many = ("data: " + "y".repeat(1024) + "\n").repeat(4096)
        for (payload in listOf(long, many)) {
            for (streaming in listOf(true, false)) {
                val http = ModelTestTransport(payload.encodeToByteArray(), streaming, chunkSize = 8192)
                assertFailure(http, RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED)
            }
        }
    }

    @Test
    fun cumulativeUsageEmitsOnlyNewTokensAcrossRepeatsOmissionsAndRegressions() = runTest {
        val initial = """data: {"usageMetadata":{"promptTokenCount":20,"candidatesTokenCount":1,"thoughtsTokenCount":2,"cachedContentTokenCount":8}}"""
        val partial = """data: {"usageMetadata":{"promptTokenCount":15,"candidatesTokenCount":3}}"""
        val final = """data: {"usageMetadata":{"promptTokenCount":25,"candidatesTokenCount":7,"thoughtsTokenCount":4,"cachedContentTokenCount":9}}"""
        val bytes = listOf(initial, initial, partial, stop, final, final).joinToString("\n\n").encodeToByteArray()
        val flow = client(ModelTestTransport(bytes)).complete(request)
        repeat(2) {
            val events = flow.toList()
            val deltas = events.filterIsInstance<ModelEvent.UsageDelta>()
            assertEquals(
                listOf(ModelEvent.UsageDelta(20, 1, 2, 8), ModelEvent.UsageDelta(outputTokens = 2), ModelEvent.UsageDelta(5, 4, 2, 1)),
                deltas,
            )
            assertEquals(25, deltas.sumOf { it.inputTokens })
            assertEquals(7, deltas.sumOf { it.outputTokens })
            assertEquals(4, deltas.sumOf { it.reasoningTokens })
            assertEquals(9, deltas.sumOf { it.cacheReadTokens })
            assertEquals(ModelEvent.Completed, events.last())
        }
    }

    @Test
    fun malformedFunctionAndNonObjectArgsNeverBecomeExecutable() = runTest {
        for (args in listOf("true", "[]", "null", "\"\"", """{"n":NaN}""", """{"n":1,"n":2}""")) {
            val part = """{"functionCall":{"name":"ping","args":$args}}"""
            for (reason in listOf("MALFORMED_FUNCTION_CALL", "STOP")) {
                val payload = """{"candidates":[{"content":{"parts":[$part]},"finishReason":"$reason"}]}"""
                assertMalformedInBothModes(payload)
            }
        }
    }

    @Test
    fun toolCallsRequireOneConsistentIntegerCandidateIndex() = runTest {
        fun frames(first: String, last: String): ByteArray {
            val part = """{"functionCall":{"name":"ping","args":{}}}"""
            val prefix = """data: {"candidates":[{$first"content":{"parts":[$part]}}]}"""
            val terminal = """data: {"candidates":[{$last"finishReason":"STOP"}]}"""
            return "$prefix\n\n$terminal\n\n".encodeToByteArray()
        }
        fun index(raw: String) = "\"index\":$raw,"
        for (bad in listOf("1", "-1", "0.0", "0e0", "\"0\"", "null", "false", "2147483648")) {
            val bytes = frames(index("0"), index(bad))
            for (streaming in listOf(true, false)) {
                assertFailure(ModelTestTransport(bytes, streaming), RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED)
            }
        }
        assertFailure(ModelTestTransport(frames(index("1"), "")), RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED)
        for (bytes in listOf(frames(index("2"), index("2")), frames("", index("0")))) {
            val events = client(ModelTestTransport(bytes)).complete(request).toList()
            assertEquals(1, events.filterIsInstance<ModelEvent.ToolCall>().size)
            assertEquals(ModelEvent.Completed, events.last())
        }
    }

    @Test
    fun provisionalCallsWaitForAnUnambiguousTerminalReason() = runTest {
        val part = """{"functionCall":{"name":"ping","args":{}}}"""
        val prefix = """data: {"candidates":[{"content":{"parts":[$part]}}]}"""
        val reasons = listOf(
            "MALFORMED_FUNCTION_CALL", "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII",
            "OTHER", "UNKNOWN_REASON", "MAX_TOKENS", "FINISH_REASON_UNSPECIFIED",
        )
        for (reason in reasons) {
            val terminal = """data: {"candidates":[{"finishReason":"$reason"}]}"""
            val http = ModelTestTransport("$prefix\n\n$terminal\n\n".encodeToByteArray())
            val incomplete = reason == "FINISH_REASON_UNSPECIFIED"
            val code = if (incomplete) RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED else RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED
            assertFailure(http, code, recoverable = incomplete)
            val body = """{"candidates":[{"content":{"parts":[$part]},"finishReason":"$reason"}]}"""
            assertFailure(ModelTestTransport(body.encodeToByteArray()), RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, stream = false)
        }
        val lateError = "$prefix\n\n$stop\n\ndata: {\n\n"
        assertFailure(ModelTestTransport(lateError.encodeToByteArray()), RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED)
        assertFailure(ModelTestTransport(prefix.encodeToByteArray()), RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, true)
    }

    @Test
    fun nonStreamingRequiresContentPartsAndATerminalReason() = runTest {
        for (body in listOf(
            "{}", """{"candidates":[]}""", """{"candidates":[{"finishReason":"STOP"}]}""",
            """{"candidates":[{"content":{"parts":[]},"finishReason":"STOP"}]}""",
            """{"candidates":[{"content":{"parts":[{}]},"finishReason":"STOP"}]}""",
            """{"candidates":[{"content":{"parts":[{"text":"hi"}]}}]}""",
        )) {
            assertFailure(ModelTestTransport(body.encodeToByteArray()), RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, stream = false)
        }
        val limited = """{"candidates":[{"content":{"parts":[{"text":"hi"}]},"finishReason":"MAX_TOKENS"}]}"""
        val events = client(ModelTestTransport(limited.encodeToByteArray()), stream = false).complete(request).toList()
        assertEquals(ModelEvent.Completed, events.last())
    }

    private suspend fun assertMalformedInBothModes(body: String) {
        val invalid = RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED
        assertFailure(ModelTestTransport(body.encodeToByteArray()), invalid, stream = false)
        assertFailure(ModelTestTransport("data: $body\n\n".encodeToByteArray()), invalid)
    }

    private suspend fun assertFailure(
        http: ModelTestTransport,
        expected: RuntimeErrorCode,
        recoverable: Boolean = false,
        stream: Boolean = true,
    ) {
        val events = mutableListOf<ModelEvent>()
        val ex = assertFailsWith<ModelClientException> { client(http, stream).complete(request).toList(events) }
        assertEquals(expected, ex.code)
        assertEquals(recoverable, ex.recoverable)
        assertFalse(ModelEvent.Completed in events)
        assertTrue(events.none { it is ModelEvent.ToolCall })
        assertTrue(http.captured.isNotEmpty())
    }
}
