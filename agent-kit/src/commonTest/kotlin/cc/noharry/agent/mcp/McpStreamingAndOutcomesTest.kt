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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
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
        assertEquals(JsonPrimitive("st-1"), inputOutcome.requestState)
        assertEquals("st-1", inputOutcome.requestStateText)
        assertEquals(McpInputMode.URL, inputOutcome.prompt.mode)
        assertEquals("https://auth.test", inputOutcome.prompt.url)
        assertEquals(1, inputOutcome.inputRequests.size)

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
    fun mrtrInputRequiredResumesWithInteractionHandlerUsingCanonicalParams() = runTest {
        val transport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            val params = req.jsonBody()["params"]!!.jsonObject
            if (params["requestState"] == null) {
                jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"resultType":"input_required","requestState":"rs-9","message":"Need confirm"}}""")
            } else {
                assertEquals(JsonPrimitive("rs-9"), params["requestState"])
                val resp = params["inputResponses"]!!.jsonObject["elicitation"]!!.jsonObject
                assertEquals("accept", resp["action"]!!.jsonPrimitive.content)
                assertEquals("true", resp["content"]!!.jsonObject["ok"]!!.jsonPrimitive.content)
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
        assertTrue(transport.requests[0].rpcId() != transport.requests[1].rpcId())
    }

    @Test
    fun mrtrProviderPreservesObjectRequestStateAndMultipleKeyedInputRequestsEndToEnd() = runTest {
        val opaqueState = buildJsonObject {
            put("step", 2)
            put("tokens", buildJsonArray { add(JsonPrimitive("alpha")); add(JsonPrimitive(42)) })
        }
        val transport = RecordingStreamTransport { req ->
            val id = req.rpcId()!!
            val params = req.jsonBody()["params"]!!.jsonObject
            if (params["requestState"] == null) {
                jsonEvents(multiKeyInputRequiredEnvelope(id, opaqueState).toString())
            } else {
                assertEquals(opaqueState, params["requestState"])
                val responses = params["inputResponses"]!!.jsonObject
                assertEquals("ops@example.com", responses["owner"]!!.jsonObject["content"]!!.jsonObject["email"]!!.jsonPrimitive.content)
                assertEquals("true", responses["approval"]!!.jsonObject["content"]!!.jsonObject["approved"]!!.jsonPrimitive.content)
                jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"rolled-out"}]}}""")
            }
        }
        val handler = object : McpInteractionHandler {
            override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                if ("email" in request.message) {
                    McpInteractionResponse.accept(buildJsonObject { put("email", "ops@example.com") })
                } else {
                    McpInteractionResponse.accept(buildJsonObject { put("approved", true) })
                }
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026, interactionHandler = handler)
        val provider = McpToolProvider(client, serverId = "srv", interactionHandler = handler)

        val result = provider.callTool("rollout", """{"env":"prod"}""", ToolCallContext("s", "r", "q"))

        assertTrue(result.success)
        assertTrue(result.resultJson.contains("rolled-out"))
        assertEquals(2, transport.requests.size)
        assertTrue(transport.requests[0].rpcId() != transport.requests[1].rpcId())
    }

    private fun multiKeyInputRequiredEnvelope(id: Int, opaqueState: JsonObject): JsonObject {
        val inputRequests = buildJsonObject {
            put(
                "owner",
                buildJsonObject {
                    put("mode", "form")
                    put("message", "Enter owner email")
                    put(
                        "requestedSchema",
                        buildJsonObject {
                            put("type", "object")
                            put("required", buildJsonArray { add(JsonPrimitive("email")) })
                            put("properties", buildJsonObject { put("email", buildJsonObject { put("type", "string"); put("format", "email") }) })
                        },
                    )
                },
            )
            put(
                "approval",
                buildJsonObject {
                    put("mode", "form")
                    put("message", "Approve rollout")
                    put(
                        "requestedSchema",
                        buildJsonObject {
                            put("type", "object")
                            put("required", buildJsonArray { add(JsonPrimitive("approved")) })
                            put("properties", buildJsonObject { put("approved", buildJsonObject { put("type", "boolean") }) })
                        },
                    )
                },
            )
        }
        val resultObj = buildJsonObject {
            put("resultType", "input_required")
            put("requestState", opaqueState)
            put("inputRequests", inputRequests)
        }
        return buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", resultObj) }
    }

    @Test
    fun bufferedResponseIdMismatchAndMalformedEnvelopeAreRejected() = runTest {
        val mismatchedTransport = RecordingStreamTransport { req ->
            val wrongId = (req.rpcId() ?: 0) + 99
            jsonEvents("""{"jsonrpc":"2.0","id":$wrongId,"result":{"content":[{"type":"text","text":"wrong-call"}]}}""")
        }
        val client = McpClient.http("https://mcp.test/rpc", mismatchedTransport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)

        val writeOutcome = assertIs<McpCallOutcome.UnknownOutcome>(
            client.callTool("charge_card", buildJsonObject { put("cents", 500) }, idempotent = false),
        )
        assertTrue(writeOutcome.causeMessage!!.contains("id did not match"))
        assertEquals(1, mismatchedTransport.requests.size)

        val readOutcome = assertIs<McpCallOutcome.TransportFailure>(client.listTools())
        assertFalse(readOutcome.retryable)
        assertEquals(200, readOutcome.statusCode)
        assertTrue(readOutcome.message.contains("id did not match"))

        val bothResultAndErrorTransport = RecordingStreamTransport { req ->
            jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{},"error":{"code":-32000,"message":"bad"}}""")
        }
        val badClient = McpClient.http("https://mcp.test/rpc", bothResultAndErrorTransport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)
        assertIs<McpCallOutcome.UnknownOutcome>(badClient.callTool("mutate", JsonObject(emptyMap()), idempotent = false))
        assertIs<McpCallOutcome.TransportFailure>(badClient.listTools())
    }

    @Test
    fun emptyOrTruncatedStreamingExchangeNeverFallsBackToSecondPost() = runTest {
        val emptyStreamTransport = RecordingStreamTransport { flow {} }
        val client = McpClient.http("https://mcp.test/rpc", emptyStreamTransport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)

        val outcome = assertIs<McpCallOutcome.UnknownOutcome>(
            client.callTool("submit_order", JsonObject(emptyMap()), idempotent = false),
        )
        assertEquals(1, emptyStreamTransport.requests.size)
        assertFalse(emptyStreamTransport.requests.single().retryable)
        assertTrue(outcome.causeMessage!!.contains("without response"))

        val truncatedSseTransport = RecordingStreamTransport {
            sseChunkEvents(listOf("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\n\n".encodeToByteArray()))
        }
        val sseClient = McpClient.http("https://mcp.test/rpc", truncatedSseTransport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)
        assertIs<McpCallOutcome.UnknownOutcome>(sseClient.callTool("submit_order", JsonObject(emptyMap()), idempotent = false))
        assertEquals(1, truncatedSseTransport.requests.size)
    }

    @Test
    fun legacyNegotiationRejectsUnsupportedProtocolVersionAndFailedInitializedNotification() = runTest {
        val badVersionTransport = RecordingStreamTransport { req ->
            jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"protocolVersion":"2024-11-05"}}""")
        }
        val badVersionClient = McpClient.http("https://mcp.test/rpc", badVersionTransport, "app", "1.0", protocolMode = McpProtocolMode.LEGACY_2025)
        val badVersionRes = badVersionClient.connect()
        assertFalse(badVersionRes.ok)
        assertTrue(badVersionRes.errorMessage!!.contains("Unsupported legacy MCP protocolVersion"))
        assertEquals(1, badVersionTransport.requests.size)

        val failedNotifTransport = RecordingStreamTransport { req ->
            when (req.rpcMethod()) {
                "initialize" -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"protocolVersion":"2025-11-25"}}""", headers = mapOf("Mcp-Session-Id" to "s-bad"))
                "notifications/initialized" -> statusEvents(500, "Internal Error")
                else -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{}}""")
            }
        }
        val failedNotifClient = McpClient.http("https://mcp.test/rpc", failedNotifTransport, "app", "1.0", protocolMode = McpProtocolMode.LEGACY_2025)
        val failedNotifRes = failedNotifClient.connect()
        assertFalse(failedNotifRes.ok)
        assertEquals(null, failedNotifClient.negotiatedDialect)
    }

    @Test
    fun legacyNegotiationRejectsMissingProtocolVersionAndUnconfiguredSupportedVersion() = runTest {
        val missingVersionTransport = RecordingStreamTransport { req ->
            jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"capabilities":{}}}""", headers = mapOf("Mcp-Session-Id" to "s-missing"))
        }
        val missingClient = McpClient.http("https://mcp.test/rpc", missingVersionTransport, "app", "1.0", protocolMode = McpProtocolMode.LEGACY_2025)
        val missingRes = missingClient.connect()
        assertFalse(missingRes.ok)
        assertTrue(missingRes.errorMessage!!.contains("Missing legacy MCP protocolVersion"))
        assertEquals(null, missingClient.negotiatedDialect)
        assertEquals(1, missingVersionTransport.requests.size)

        val unconfiguredVersionTransport = RecordingStreamTransport { req ->
            when (req.rpcMethod()) {
                "initialize" -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"protocolVersion":"2025-03-26"}}""", headers = mapOf("Mcp-Session-Id" to "s-old"))
                "notifications/initialized" -> statusEvents(202)
                else -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{}}""")
            }
        }
        val pinnedClient = McpClient.http(
            url = "https://mcp.test/rpc",
            http = unconfiguredVersionTransport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.LEGACY_2025,
            supportedProtocolVersions = listOf(McpProtocolVersions.LEGACY_2025_06),
        )
        val unconfiguredRes = pinnedClient.connect()
        assertFalse(unconfiguredRes.ok)
        assertTrue(unconfiguredRes.errorMessage!!.contains("Unsupported legacy MCP protocolVersion '2025-03-26'"))
        assertEquals(null, pinnedClient.negotiatedDialect)
        assertEquals(1, unconfiguredVersionTransport.requests.size)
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

    @Test
    fun sharedDialectCacheFiltersIncompatibleCachedLegacyVersion() = runTest {
        val sharedCache = McpDialectCache()
        val seenInitVersions = mutableListOf<String>()
        val transport = RecordingStreamTransport { req ->
            when (req.rpcMethod()) {
                "server/discover" -> statusEvents(404)
                "initialize" -> {
                    val requested = req.jsonBody()["params"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content
                    seenInitVersions += requested
                    jsonEvents(
                        """{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"protocolVersion":"$requested"}}""",
                        headers = mapOf("Mcp-Session-Id" to "s-${seenInitVersions.size}"),
                    )
                }
                "notifications/initialized" -> statusEvents(202)
                else -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{}}""")
            }
        }
        val client1 = McpClient.http(
            url = "https://mcp.shared.test/rpc",
            http = transport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.AUTO,
            supportedProtocolVersions = listOf(McpProtocolVersions.LEGACY_2025_03),
            dialectCache = sharedCache,
        )
        assertTrue(client1.connect().ok)
        assertEquals(McpProtocolVersions.LEGACY_2025_03, seenInitVersions.last())

        val client2 = McpClient.http(
            url = "https://mcp.shared.test/rpc",
            http = transport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.AUTO,
            supportedProtocolVersions = listOf(McpProtocolVersions.LEGACY_2025_06),
            dialectCache = sharedCache,
        )
        assertEquals(null, client2.negotiatedDialect)
        assertTrue(client2.connect().ok)
        assertEquals(McpProtocolVersions.LEGACY_2025_06, seenInitVersions.last())
        assertEquals(McpDialectKind.Legacy2025(McpProtocolVersions.LEGACY_2025_06), client2.negotiatedDialect)
    }

    @Test
    fun autoModeWithModernOnlyVersionsIgnoresCachedLegacyAndNeverFallsBack() = runTest {
        val sharedCache = McpDialectCache()
        val methods = mutableListOf<String>()
        val transport = RecordingStreamTransport { req ->
            val method = req.rpcMethod()
            methods += method
            when (method) {
                "server/discover", "tools/list" -> statusEvents(404)
                "initialize" -> jsonEvents(
                    """{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"protocolVersion":"2025-06-18"}}""",
                    headers = mapOf("Mcp-Session-Id" to "s-legacy"),
                )
                "notifications/initialized" -> statusEvents(202)
                else -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{}}""")
            }
        }
        val legacyCapable = McpClient.http(
            url = "https://mcp.modernonly.test/rpc",
            http = transport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.AUTO,
            dialectCache = sharedCache,
        )
        assertTrue(legacyCapable.connect().ok)
        assertIs<McpDialectKind.Legacy2025>(legacyCapable.negotiatedDialect)
        methods.clear()

        val modernOnly = McpClient.http(
            url = "https://mcp.modernonly.test/rpc",
            http = transport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.AUTO,
            supportedProtocolVersions = listOf(McpProtocolVersions.MODERN_2026),
            dialectCache = sharedCache,
        )
        assertEquals(null, modernOnly.negotiatedDialect)
        assertFalse(modernOnly.connect().ok)
        assertEquals(listOf("server/discover"), methods)
        assertEquals(null, modernOnly.negotiatedDialect)

        val directList = assertIs<McpCallOutcome.TransportFailure>(modernOnly.listTools())
        assertEquals(404, directList.statusCode)
        assertEquals(listOf("server/discover", "tools/list"), methods)
        assertEquals(null, modernOnly.negotiatedDialect)
    }

    @Test
    fun autoModeWithLegacyOnlyVersionsIgnoresCachedModernDialect() = runTest {
        val sharedCache = McpDialectCache()
        val methods = mutableListOf<String>()
        val transport = RecordingStreamTransport { req ->
            val method = req.rpcMethod()
            methods += method
            when (method) {
                "server/discover" -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"protocolVersion":"2026-07-28"}}""")
                "initialize" -> jsonEvents(
                    """{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"protocolVersion":"2025-06-18"}}""",
                    headers = mapOf("Mcp-Session-Id" to "s-leg"),
                )
                "notifications/initialized" -> statusEvents(202)
                else -> jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"tools":[]}}""")
            }
        }
        val modernClient = McpClient.http(
            url = "https://mcp.legacyonly.test/rpc",
            http = transport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.AUTO,
            dialectCache = sharedCache,
        )
        assertTrue(modernClient.connect().ok)
        assertIs<McpDialectKind.Modern2026>(modernClient.negotiatedDialect)
        methods.clear()

        val legacyOnly = McpClient.http(
            url = "https://mcp.legacyonly.test/rpc",
            http = transport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.AUTO,
            supportedProtocolVersions = listOf(McpProtocolVersions.LEGACY_2025_06),
            dialectCache = sharedCache,
        )
        assertEquals(null, legacyOnly.negotiatedDialect)
        assertTrue(legacyOnly.connect().ok)
        assertEquals(McpDialectKind.Legacy2025("2025-06-18"), legacyOnly.negotiatedDialect)
        assertEquals(listOf("initialize", "notifications/initialized"), methods)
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
