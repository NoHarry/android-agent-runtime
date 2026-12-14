package cc.noharry.agent.mcp

import cc.noharry.agent.mcp.interaction.McpInputMode
import cc.noharry.agent.mcp.interaction.McpInputRequest
import cc.noharry.agent.mcp.interaction.McpInteractionHandler
import cc.noharry.agent.mcp.interaction.McpInteractionResponse
import cc.noharry.agent.mcp.tasks.McpTaskState
import cc.noharry.agent.mcp.tasks.McpTaskStatus
import cc.noharry.agent.mcp.tasks.McpTaskStore
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.transport.HttpEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.IOException

class McpStreamingAndOutcomesTest {
    @Test
    fun sseDecoderStreamsIncrementallyAcrossSplitUtf8AndReturnsBeforeStreamEnds() = runTest {
        val streamNeverCloses = CompletableDeferred<Unit>()
        val chinesePayload = "event: message\r\nid: 7\r\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"text\":\"晴天\"}}\r\n\r\n"
        val rawBytes = chinesePayload.encodeToByteArray()
        val tinyChunks = rawBytes.toList().chunked(2).map { it.toByteArray() }
        val transport = RecordingStreamTransport {
            flow {
                emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
                tinyChunks.forEach { emit(HttpEvent.Data(it)) }
                streamNeverCloses.await()
            }
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)

        val outcome = assertIs<McpCallOutcome.Complete>(client.listTools())
        assertEquals("晴天", outcome.result.jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun legacy2025StreamsGetWithLastEventIdResumeReverseElicitationAndCloseDelete() = runTest {
        val state = LegacySseHarnessState()
        val transport = legacySseHarnessTransport(state)
        val handler = object : McpInteractionHandler {
            override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                McpInteractionResponse.accept(buildJsonObject { put("token", "abc") })
        }
        val client = McpClient.http(
            url = "https://mcp.test/rpc",
            http = transport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.LEGACY_2025,
            interactionHandler = handler,
            baseReconnectDelayMillis = 1L,
            maxReconnectDelayMillis = 5L,
        )

        val events = client.openEventStream().take(2).toList()
        client.close()

        assertEquals(2, events.size)
        assertEquals(2, state.getAttempts)
        assertEquals("accept", state.reverseReply!!["result"]!!.jsonObject["action"]!!.jsonPrimitive.content)
        assertTrue(state.deleteSeen)
    }

    private class LegacySseHarnessState {
        var getAttempts = 0
        var reverseReply: JsonObject? = null
        var deleteSeen = false
    }

    private fun legacySseHarnessTransport(state: LegacySseHarnessState): RecordingStreamTransport =
        RecordingStreamTransport { req ->
            when (req.method) {
                "DELETE" -> {
                    state.deleteSeen = req.headers["Mcp-Session-Id"] == "s-leg"
                    statusEvents(204)
                }
                "GET" -> legacyGetSseEvents(req, state)
                else -> legacyPostEvents(req, state)
            }
        }

    private fun legacyGetSseEvents(req: cc.noharry.agent.transport.HttpRequest, state: LegacySseHarnessState) =
        if (++state.getAttempts == 1) {
            sseChunkEvents(
                listOf(
                    "id: ev-10\nretry: 1\ndata: {\"jsonrpc\":\"2.0\",\"id\":77,\"method\":\"elicitation/create\",\"params\":{\"message\":\"Enter token\"}}\n\n".encodeToByteArray(),
                ),
            )
        } else {
            assertEquals("ev-10", req.headers["Last-Event-ID"])
            sseChunkEvents(
                listOf("id: ev-11\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/prompts/list_changed\"}\n\n".encodeToByteArray()),
            )
        }

    private fun legacyPostEvents(req: cc.noharry.agent.transport.HttpRequest, state: LegacySseHarnessState) =
        when (req.jsonBody()["method"]?.jsonPrimitive?.content) {
            "initialize" -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"protocolVersion":"2025-11-25"}}""", headers = mapOf("Mcp-Session-Id" to "s-leg"))
            "notifications/initialized" -> statusEvents(202)
            null -> {
                state.reverseReply = req.jsonBody()
                statusEvents(202)
            }
            else -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{}}""")
        }

    @Test
    fun inputRequiredAndTaskAcceptedAreNeverTreatedAsCompleteSuccess() = runTest {
        val taskStore = FakeTaskStore()
        val transport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            val name = req.jsonBody()["params"]?.jsonObject?.get("name")?.jsonPrimitive?.content
            when (name) {
                "ask_user" -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"resultType":"input_required","requestState":"st-1","elicitation":{"mode":"url","message":"Sign in","url":"https://auth.test"}}}""",
                )
                "long_job" -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"task":{"taskId":"task-42","status":"working","pollInterval":1500}}}""",
                )
                else -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"content":[]}}""")
            }
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)

        val inputOutcome = assertIs<McpCallOutcome.InputRequired>(client.callTool("ask_user", JsonObject(emptyMap())))
        assertEquals("st-1", inputOutcome.requestState)
        assertEquals(McpInputMode.URL, inputOutcome.prompt.mode)
        assertEquals("https://auth.test", inputOutcome.prompt.url)

        val taskOutcome = assertIs<McpCallOutcome.TaskAccepted>(client.callTool("long_job", JsonObject(emptyMap())))
        assertEquals("task-42", taskOutcome.taskId)
        assertEquals("working", taskOutcome.status)
        assertEquals(1500L, taskOutcome.pollAfterMs)

        val provider = McpToolProvider(client, serverId = "srv", taskStore = taskStore)
        val ctx = ToolCallContext("s", "r", "q")
        val inputResult = provider.callTool("ask_user", "{}", ctx)
        assertFalse(inputResult.success)
        assertFalse(inputResult.retryable)
        assertTrue(inputResult.resultJson.contains("MCP_INPUT_REQUIRED"))

        val taskResult = provider.callTool("long_job", "{}", ctx)
        assertFalse(taskResult.success)
        assertFalse(taskResult.retryable)
        assertTrue(taskResult.resultJson.contains("MCP_TASK_ACCEPTED"))
        val saved = taskStore.get("srv", "task-42")
        assertIs<McpTaskState.Active>(saved)
        assertEquals(McpTaskStatus.WORKING, saved.descriptor.status)
    }

    @Test
    fun mrtrInputRequiredResumesWithInteractionHandler() = runTest {
        val transport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            val meta = req.jsonBody()["params"]!!.jsonObject["_meta"]!!.jsonObject
            if (meta[McpMethods.META_REQUEST_STATE] == null) {
                jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"resultType":"input_required","requestState":"rs-9","message":"Need confirm"}}""")
            } else {
                assertEquals("rs-9", meta[McpMethods.META_REQUEST_STATE]!!.jsonPrimitive.content)
                jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"confirmed"}]}}""")
            }
        }
        val handler = object : McpInteractionHandler {
            override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                McpInteractionResponse.accept(buildJsonObject { put("ok", true) })
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026, interactionHandler = handler)
        val provider = McpToolProvider(client, serverId = "srv", interactionHandler = handler)

        val result = provider.callTool("deploy", "{}", ToolCallContext("s", "r", "q"))

        assertTrue(result.success)
        assertTrue(result.resultJson.contains("confirmed"))
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun nonIdempotentWriteTransportLossReturnsUnknownOutcomeWithZeroRetries() = runTest {
        val transport = RecordingStreamTransport {
            flow { throw IOException("socket reset after write") }
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)

        val outcome = assertIs<McpCallOutcome.UnknownOutcome>(
            client.callTool("transfer_funds", buildJsonObject { put("amount", 100) }, idempotent = false),
        )
        assertTrue(outcome.causeMessage!!.contains("socket reset"))
        assertEquals(1, transport.requests.size)

        val provider = McpToolProvider(client, serverId = "bank")
        val toolResult = provider.callTool("transfer_funds", """{"amount":100}""", ToolCallContext("s", "r", "q"))
        assertFalse(toolResult.success)
        assertFalse(toolResult.retryable)
        assertTrue(toolResult.resultJson.contains("MCP_UNKNOWN_OUTCOME"))
        assertEquals(2, transport.requests.size)

        val readOutcome = assertIs<McpCallOutcome.TransportFailure>(client.listTools())
        assertTrue(readOutcome.retryable)
    }

    @Test
    fun legacyCloseDeleteIsBoundedWhenServerHangs() = runTest {
        val transport = RecordingStreamTransport { req ->
            when (req.method) {
                "DELETE" -> flow { awaitCancellation() }
                else -> when (req.rpcMethod()) {
                    "initialize" -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"protocolVersion":"2025-06-18"}}""", headers = mapOf("Mcp-Session-Id" to "s-hang"))
                    "notifications/initialized" -> statusEvents(202)
                    else -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{}}""")
                }
            }
        }
        val client = McpClient.http(
            url = "https://mcp.test/rpc",
            http = transport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.LEGACY_2025,
            closeDeleteTimeoutMillis = 50L,
        )
        assertTrue(client.connect().ok)
        client.close()
        assertTrue(transport.requests.any { it.method == "DELETE" })
    }
}

private class FakeTaskStore : McpTaskStore {
    private val map = mutableMapOf<Pair<String, String>, McpTaskState>()
    override suspend fun save(state: McpTaskState) { map[state.descriptor.serverId to state.descriptor.taskId] = state }
    override suspend fun get(serverId: String, taskId: String): McpTaskState? = map[serverId to taskId]
    override suspend fun list(serverId: String?): List<McpTaskState> =
        if (serverId == null) map.values.toList() else map.filterKeys { it.first == serverId }.values.toList()
    override suspend fun delete(serverId: String, taskId: String): Boolean = map.remove(serverId to taskId) != null
}
