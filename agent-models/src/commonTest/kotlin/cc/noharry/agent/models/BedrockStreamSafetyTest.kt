package cc.noharry.agent.models

import cc.noharry.agent.models.wire.BedrockConverseModelClient
import cc.noharry.agent.models.wire.BedrockEventStreamDecoder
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

class BedrockStreamSafetyTest {
    private val start = BedrockEventStreamDecoder.encodeTestFrame(
        "contentBlockStart", """{"contentBlockIndex":0,"start":{"toolUse":{"toolUseId":"id","name":"ping"}}}""",
    )
    private val input = BedrockEventStreamDecoder.encodeTestFrame(
        "contentBlockDelta", """{"contentBlockIndex":0,"delta":{"toolUse":{"input":"{}"}}}""",
    )
    private val blockStop = BedrockEventStreamDecoder.encodeTestFrame("contentBlockStop", """{"contentBlockIndex":0}""")
    private val messageStop = BedrockEventStreamDecoder.encodeTestFrame("messageStop", """{"stopReason":"tool_use"}""")
    private val request = ModelRequest(listOf(ModelMessage("user", "ping")))

    @Test
    fun ieeeCrcAndBothChecksumsAreVerifiedIndependently() {
        assertEquals(0xcbf43926.toInt(), BedrockEventStreamDecoder.crc32("123456789".encodeToByteArray(), 9))
        val prelude = start.copyOf()
        prelude[8] = prelude[8].inc()
        prelude.writeCrc(prelude.size - 4)
        assertMalformed(prelude)
        for (offset in listOf(start.lastIndex, start.size - 5)) {
            val damaged = start.copyOf()
            damaged[offset] = damaged[offset].inc()
            assertMalformed(damaged)
        }
    }

    @Test
    fun validChecksumsDoNotAllowHeadersToReadIntoPayload() {
        // All short headers are followed by enough payload to mask missing bounds checks.
        val headers = listOf(
            byteArrayOf(0, 1), byteArrayOf(-1), byteArrayOf(1, 65), byteArrayOf(1, 65, 99),
            byteArrayOf(1, 65, 7, 0), byteArrayOf(1, 65, 7, 0, 1), byteArrayOf(1, 65, 6, -1, -1),
        ) + listOf(2, 3, 4, 5, 8, 9).map { byteArrayOf(1, 65, it.toByte()) }
        for (header in headers) {
            val frame = ByteArray(64)
            frame[3] = frame.size.toByte()
            frame[7] = header.size.toByte()
            header.copyInto(frame, 12)
            frame.writeCrc(8)
            frame.writeCrc(frame.size - 4)
            assertMalformed(frame)
        }
        val overflow = start.copyOf()
        overflow[4] = 127
        overflow.fill(-1, 5, 8)
        overflow.writeCrc(8)
        overflow.writeCrc(overflow.size - 4)
        assertMalformed(overflow)
    }

    private fun ByteArray.writeCrc(end: Int) {
        val crc = BedrockEventStreamDecoder.crc32(this, end)
        for (i in 0..3) this[end + i] = (crc ushr (24 - 8 * i)).toByte()
    }

    private fun assertMalformed(frame: ByteArray) {
        val ex = assertFailsWith<ModelClientException> { BedrockEventStreamDecoder().feed(frame) }
        assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, ex.code)
        assertFalse(ex.recoverable)
    }

    @Test
    fun onlyAnEventCanFinishPendingToolCalls() = runTest {
        val tool = start + input + blockStop
        val invalid = RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED
        for (type in listOf("error", "unknown", "exception")) {
            val terminal = BedrockEventStreamDecoder.encodeTestFrame("messageStop", """{"stopReason":"tool_use"}""", type)
            val code = if (type == "exception") RuntimeErrorCode.PROVIDER_SERVER_ERROR else invalid
            assertRejected(tool + terminal, code)
        }
        val missing = messageStop.copyOf()
        missing[13] = 'x'.code.toByte() // Rename :message-type without invalidating header lengths.
        missing.writeCrc(missing.size - 4)
        assertRejected(tool + missing, invalid)
    }

    @Test
    fun duplicatePseudoHeadersCannotOverrideEarlierValues() = runTest {
        val headerLength = messageStop[7].toInt()
        val firstLength = 1 + ":message-type".length + 3 + "event".length
        val headers = messageStop.copyOfRange(12, 12 + headerLength)
        for (duplicate in listOf(headers.copyOf(firstLength), headers.copyOfRange(firstLength, headerLength))) {
            val frame = messageStop.copyOf(12) + duplicate + messageStop.copyOfRange(12, messageStop.size)
            frame[3] = frame.size.toByte()
            frame[7] = (headerLength + duplicate.size).toByte()
            frame.writeCrc(8)
            frame.writeCrc(frame.size - 4)
            assertMalformed(frame)
            assertRejected(start + input + blockStop + frame, RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED)
        }
    }

    @Test
    fun unfinishedToolsOrMissingMessageStopCannotProduceActionsOrCompletion() = runTest {
        for (bytes in listOf(start, start + input, start + input + messageStop, start + input + blockStop, byteArrayOf())) {
            assertRejected(bytes, RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED)
        }
    }

    @Test
    fun trailingBytesAndCorruptFramesAreTerminalEvenAfterBothStops() = runTest {
        val complete = start + input + blockStop + messageStop
        for (count in listOf(1, 11, 12, start.lastIndex)) {
            assertRejected(complete + start.copyOf(count), RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED)
        }
        val damaged = complete.copyOf()
        damaged[damaged.lastIndex] = damaged.last().inc()
        assertRejected(damaged, RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED)
        val events = client(ModelTestTransport(complete, false)).complete(request).toList()
        assertEquals(ModelEvent.ToolCall("id", "ping", "{}"), events.filterIsInstance<ModelEvent.ToolCall>().single())
        assertEquals(ModelEvent.Completed, events.last())
    }

    @Test
    fun malformedFramesAndInvalidToolInputsFailEvenWithValidChecksumsAndStops() = runTest {
        val invalid = RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED
        val limited = stop("max_tokens")
        val broken = BedrockEventStreamDecoder.encodeTestFrame("contentBlockDelta", """{"contentBlockIndex":0,"delta":""")
        assertRejected(start + broken + blockStop + limited, invalid)
        assertRejected(start + broken + blockStop + messageStop, invalid)
        val invalidObject = BedrockEventStreamDecoder.encodeTestFrame(
            "contentBlockDelta", """{"contentBlockIndex":0,"delta":{"toolUse":{"input":"{\"value\":tru}"}}}""",
        )
        assertRejected(start + invalidObject + blockStop + messageStop, invalid)
        for (fragment in listOf("{", "true", "[]", "null", "", " ")) {
            val delta = BedrockEventStreamDecoder.encodeTestFrame(
                "contentBlockDelta", """{"contentBlockIndex":0,"delta":{"toolUse":{"input":"$fragment"}}}""",
            )
            assertRejected(start + delta + blockStop + limited, invalid)
            assertRejected(start + delta + blockStop + messageStop, invalid)
        }
    }

    @Test
    fun fragmentedObjectPreservesNestedLiteralsAndNumberSyntax() = runTest {
        fun delta(input: String): ByteArray {
            val fragment = kotlinx.serialization.json.JsonPrimitive(input)
            return BedrockEventStreamDecoder.encodeTestFrame(
                "contentBlockDelta", """{"contentBlockIndex":0,"delta":{"toolUse":{"input":$fragment}}}""",
            )
        }
        val first = """{"x":[true,null,{"n":-2.5e"""
        val second = """+2}],"label":"a\\b"}"""
        val bytes = start + delta(first) + delta(second) + blockStop + messageStop
        val events = client(ModelTestTransport(bytes)).complete(request).toList()
        assertEquals(first + second, events.filterIsInstance<ModelEvent.ToolCall>().single().argumentsJson)
        assertEquals(ModelEvent.Completed, events.last())
    }

    @Test
    fun onlyValidStopReasonsReleaseCompletedCalls() = runTest {
        val tool = start + input + blockStop
        val invalid = RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED
        for (reason in listOf("max_tokens", "", "unknown", "guardrail_intervened", "content_filtered")) {
            assertRejected(tool + stop(reason), invalid)
        }
        assertRejected(tool + BedrockEventStreamDecoder.encodeTestFrame("messageStop", "{}"), invalid)
        assertRejected(tool + messageStop + tool, invalid)
        for (reason in listOf("tool_use", "end_turn", "stop_sequence")) {
            val bytes = start + blockStop + stop(reason)
            val events = client(ModelTestTransport(bytes)).complete(request).toList()
            assertEquals("{}", events.filterIsInstance<ModelEvent.ToolCall>().single().argumentsJson)
            assertEquals(ModelEvent.Completed, events.last())
        }
        val limited = client(ModelTestTransport(stop("max_tokens"))).complete(request).toList()
        assertEquals(ModelEvent.Completed, limited.last())
    }

    private fun stop(reason: String) =
        BedrockEventStreamDecoder.encodeTestFrame("messageStop", """{"stopReason":"$reason"}""")

    @Test
    fun nonStreamingRequiresMessageValidStopAndObjectInputsBeforeAnyToolIsReleased() = runTest {
        val tool = """{"toolUse":{"toolUseId":"1","name":"ping","input":{}}}"""
        val missing = """{"toolUse":{"toolUseId":"2","name":"ping"}}"""
        val bad = """{"toolUse":{"toolUseId":"2","name":"ping","input":true}}"""
        for (body in listOf(
            "{}", """{"stopReason":"end_turn"}""", """{"output":{"message":{"content":[]}}}""",
            """{"stopReason":"tool_use","output":{"message":{"content":[$tool,$bad]}}}""",
            """{"stopReason":"tool_use","output":{"message":{"content":[$missing]}}}""",
            """{"stopReason":"max_tokens","output":{"message":{"content":[$tool]}}}""",
            """{"stopReason":"guardrail_intervened","output":{"message":{"content":[$tool]}}}""",
        )) {
            val http = ModelTestTransport(body.encodeToByteArray(), false)
            val client = BedrockConverseModelClient("m", auth = ModelAuth.Bearer("fixture"), stream = false, transport = http)
            val events = mutableListOf<ModelEvent>()
            val failure = assertFailsWith<ModelClientException> { client.complete(request).toList(events) }
            assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, failure.code)
            assertTrue(events.none { it is ModelEvent.ToolCall || it == ModelEvent.Completed })
        }
    }

    private suspend fun assertRejected(bytes: ByteArray, expected: RuntimeErrorCode) {
        for (http in listOf(ModelTestTransport(bytes), ModelTestTransport(bytes, false), ModelTestTransport(bytes, done = false))) {
            val events = mutableListOf<ModelEvent>()
            val ex = assertFailsWith<ModelClientException> { client(http).complete(request).toList(events) }
            assertEquals(expected, ex.code)
            assertEquals(expected != RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, ex.recoverable)
            assertTrue(events.none { it is ModelEvent.ToolCall || it == ModelEvent.Completed })
        }
    }

    private fun client(http: ModelTestTransport) =
        BedrockConverseModelClient("model", auth = ModelAuth.Bearer("fixture"), transport = http)
}
