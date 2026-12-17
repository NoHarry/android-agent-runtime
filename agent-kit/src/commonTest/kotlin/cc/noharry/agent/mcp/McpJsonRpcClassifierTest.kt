package cc.noharry.agent.mcp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

class McpJsonRpcClassifierTest {
    private fun envelope(result: String): JsonObject =
        Json.parseToJsonElement("""{"jsonrpc":"2.0","id":1,"result":$result}""").jsonObject

    private fun classify(result: String, ambiguous: Boolean = false): McpCallOutcome =
        McpJsonRpcClassifier.classifyResponse(
            envelope(result), JsonPrimitive(1), validateToolCallResult = true, ambiguousFailureIsUnknown = ambiguous,
        )

    @Test
    fun inputRequiredAndTaskAcceptanceTakePrecedenceOverContent() {
        assertIs<McpCallOutcome.InputRequired>(classify("""{"content":[],"resultType":"input_required"}"""))
        assertIs<McpCallOutcome.TaskAccepted>(classify("""{"content":[],"task":{"taskId":"t"}}"""))
        assertIs<McpCallOutcome.TaskAccepted>(classify("""{"content":[],"taskId":"t","status":"working"}"""))
        assertIs<McpCallOutcome.TaskAccepted>(classify("""{"resultType":"task_accepted","taskId":"t"}"""))
    }

    @Test
    fun malformedResultsAreNeverCompleteOrRetryable() {
        val invalid = listOf(
            """{"content":[],"isError":null}""", """{"content":[{"type":"text"}]}""",
            """{"content":[{"type":"text","text":false}]}""", """{"content":[{"type":"image","data":"data"}]}""",
            """{"content":[{"type":"audio","mimeType":"audio/wav","data":1}]}""",
            """{"content":[{"type":"resource","resource":{"uri":null}}]}""",
            """{"content":[{"type":"resource_link","uri":false}]}""",
            """{"content":[],"isError":1}""", """{"content":[false]}""",
            """{"content":[],"isError":"true"}""", """{"content":[{"type":"text"},{}]}""",
            """{"content":[{"type":" "}]}""", """{"content":[{"type":1}]}""",
            """{"content":null,"structuredContent":{}}""", """{"content":[],"structuredContent":1}""",
            """{"structuredContent":[]}""", """{"content":[],"task":{}}""",
            """{"structuredContent":null}""", """{"content":{}}""", """{"resultType":"task","content":[]}""",
            "false", "[]", "{}", "null",
        )
        for (result in invalid) {
            assertFalse(assertIs<McpCallOutcome.TransportFailure>(classify(result)).retryable)
            assertIs<McpCallOutcome.UnknownOutcome>(classify(result, ambiguous = true))
        }
    }

    @Test
    fun typedContentAndStructuredObjectsAreValid() {
        assertIs<McpCallOutcome.Complete>(classify("""{"content":[],"structuredContent":null}"""))
        assertIs<McpCallOutcome.Complete>(classify("""{"content":[{"type":"custom"}],"isError":true}"""))
        assertIs<McpCallOutcome.Complete>(classify("""{"structuredContent":{},"isError":false}"""))
        assertIs<McpCallOutcome.Complete>(McpJsonRpcClassifier.classifyResponse(envelope("[]")))
    }

    @Test
    fun strictWireClassificationRejectsMalformedResultsBeforeKeysAreLost() {
        for (result in badWireResults) {
            val raw = """{"jsonrpc":"2.0","id":1,"result":$result}"""
            fun outcome(ambiguous: Boolean) = McpJsonRpcClassifier.classifyRawResponse(
                raw, JsonPrimitive(1), validateToolCallResult = true, ambiguousFailureIsUnknown = ambiguous,
            )
            assertFalse(assertIs<McpCallOutcome.TransportFailure>(outcome(false)).retryable)
            assertIs<McpCallOutcome.UnknownOutcome>(outcome(true))
        }
        val valid = """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"ok"}]}}"""
        assertIs<McpCallOutcome.Complete>(McpJsonRpcClassifier.classifyRawResponse(valid, JsonPrimitive(1), validateToolCallResult = true))
        assertIs<McpCallOutcome.TransportFailure>(McpJsonRpcClassifier.classifyRawResponse(valid, JsonPrimitive(2)))
        val error = """{"jsonrpc":"2.0","id":null,"error":{"code":-32600,"message":"bad"}}"""
        assertIs<McpCallOutcome.RpcFailure>(McpJsonRpcClassifier.classifyRawResponse(error, allowNullIdOnError = true))
    }

    private val badWireResults = listOf(
        """{"content":[{"type":"text"}]}""",
        """{"content":[],"isError":null}""",
        """{"content":[],"isError":true,"isError":false}""",
        """{"content":[],"extra":tru}""",
        """{"content":[],"extra":[{"inner":FALSE}]}""",
        """{"content":[],"extra":[{"k":true,"\u006b":false}]}""",
    )

    @Test
    fun bufferedAndSseRepliesApplyTheSameStrictChecks() = runTest {
        for (result in badWireResults) for (sse in listOf(false, true)) {
            val http = RecordingStreamTransport { req ->
                val raw = """{"jsonrpc":"2.0","id":${req.rpcId()},"result":$result}"""
                if (sse) sseChunkEvents(listOf("data: $raw\n\n".encodeToByteArray())) else jsonEvents(raw)
            }
            val client = McpClient.http("https://mcp.test", http, "app", "1", protocolMode = McpProtocolMode.MODERN_2026)
            assertIs<McpCallOutcome.UnknownOutcome>(client.call(McpMethods.TOOLS_CALL))
            val read = client.call(McpMethods.TOOLS_CALL, options = McpCallOptions(idempotent = true))
            assertFalse(assertIs<McpCallOutcome.TransportFailure>(read).retryable)
            assertEquals(2, http.requests.size)
        }
    }

    @Test
    fun malformedEnvelopesRemainAmbiguousButValidRpcErrorsDoNot() {
        val classifier = McpJsonRpcClassifier
        val error = Json.parseToJsonElement("""{"jsonrpc":"2.0","id":null,"error":{"code":-32600,"message":"bad"}}""").jsonObject
        val id = JsonPrimitive(1)
        assertIs<McpCallOutcome.RpcFailure>(classifier.classifyResponse(error, id, allowNullIdOnError = true))
        assertIs<McpCallOutcome.UnknownOutcome>(classifier.classifyResponse(error, id, ambiguousFailureIsUnknown = true))
        val valid = envelope("""{"content":[]}""")
        for (bad in listOf(valid - "jsonrpc", valid - "result", valid + ("error" to error.getValue("error")), valid + ("id" to JsonPrimitive("1")))) {
            assertIs<McpCallOutcome.UnknownOutcome>(classifier.classifyResponse(JsonObject(bad), id, ambiguousFailureIsUnknown = true))
        }
    }

    @Test
    fun httpClientRejectsMalformedToolCallsWithoutReplayingWritesInEitherDialect() = runTest {
        for (mode in listOf(McpProtocolMode.MODERN_2026, McpProtocolMode.LEGACY_2025)) {
            val http = RecordingStreamTransport { req ->
                val id = req.rpcId()
                when (req.rpcMethod()) {
                    "initialize" -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-11-25"}}""")
                    "notifications/initialized" -> statusEvents(202)
                    else -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"content":[false]}}""")
                }
            }
            val client = McpHttpClient("https://mcp.test", { emptyMap() }, http, "app", "1", protocolMode = mode)
            assertIs<McpCallOutcome.UnknownOutcome>(client.call(McpMethods.TOOLS_CALL))
            assertEquals(1, http.requests.count { it.rpcMethod() == McpMethods.TOOLS_CALL })
            val read = client.call(McpMethods.TOOLS_CALL, options = McpCallOptions(idempotent = true))
            assertFalse(assertIs<McpCallOutcome.TransportFailure>(read).retryable)
            assertFalse(client.sendRequest(McpMethods.TOOLS_CALL, JsonObject(emptyMap())).ok)
        }
    }
}
