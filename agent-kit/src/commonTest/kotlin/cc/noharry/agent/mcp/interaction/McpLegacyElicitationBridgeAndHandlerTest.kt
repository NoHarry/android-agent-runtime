package cc.noharry.agent.mcp.interaction

import cc.noharry.agent.mcp.McpClient
import cc.noharry.agent.mcp.McpMethods
import cc.noharry.agent.mcp.McpProtocolMode
import cc.noharry.agent.mcp.McpRpcErrorCodes
import cc.noharry.agent.mcp.McpServerNotification
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.mcp.RecordingStreamTransport
import cc.noharry.agent.mcp.jsonBody
import cc.noharry.agent.mcp.jsonEvents
import cc.noharry.agent.mcp.rpcId
import cc.noharry.agent.spi.ToolCallContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class McpLegacyElicitationBridgeAndHandlerTest {
    @Test
    fun legacyBridgeHandlesDefaultFormModeDeclineCancelAndCanonicalEncoding() = runTest {
        var nextAction = McpInteractionAction.ACCEPT
        val handler = object : McpInteractionHandler {
            override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                when (nextAction) {
                    McpInteractionAction.ACCEPT -> McpInteractionResponse.accept(buildJsonObject { put("username", "alice") })
                    McpInteractionAction.DECLINE -> McpInteractionResponse(McpInteractionAction.DECLINE, content = buildJsonObject { put("extra", "strip") })
                    McpInteractionAction.CANCEL -> McpInteractionResponse(McpInteractionAction.CANCEL, content = buildJsonObject { put("extra", "strip") })
                }
        }
        val bridge = LegacyElicitationBridge(interactionHandler = handler)
        val createEnvelope = createEnvelope(
            42,
            buildJsonObject {
                put("message", "Enter username")
                put("requestedSchema", usernameSchema())
            },
        )

        val acceptReply = bridge.handleCreateRequest(createEnvelope)
        assertEquals(42, acceptReply["id"]!!.jsonPrimitive.int)
        val acceptResult = acceptReply["result"]!!.jsonObject
        assertEquals("accept", acceptResult["action"]!!.jsonPrimitive.content)
        assertEquals("alice", acceptResult["content"]!!.jsonObject["username"]!!.jsonPrimitive.content)

        nextAction = McpInteractionAction.DECLINE
        val declineResult = bridge.handleCreateRequest(createEnvelope)["result"]!!.jsonObject
        assertEquals("decline", declineResult["action"]!!.jsonPrimitive.content)
        assertFalse(declineResult.containsKey("content"))

        nextAction = McpInteractionAction.CANCEL
        val cancelResult = bridge.handleCreateRequest(createEnvelope)["result"]!!.jsonObject
        assertEquals("cancel", cancelResult["action"]!!.jsonPrimitive.content)
        assertFalse(cancelResult.containsKey("content"))
    }

    @Test
    fun legacyBridgeHandlesUrlModeOmitsContentAndTracksCompleteNotification() = runTest {
        val tracker = McpElicitationCompletionTracker()
        val handler = object : McpInteractionHandler {
            override val supportsUrlElicitation: Boolean = true
            override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse {
                assertEquals(McpInputMode.URL, request.mode)
                assertEquals("el-url-1", request.elicitationId)
                assertTrue(tracker.isPending("el-url-1"))
                return McpInteractionResponse(McpInteractionAction.ACCEPT, content = buildJsonObject { put("shouldOmit", true) })
            }
        }
        val bridge = LegacyElicitationBridge(interactionHandler = handler, completionTracker = tracker)
        val envelope = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", "srv-req-1")
            put("method", McpMethods.ELICITATION_CREATE)
            put(
                "params",
                buildJsonObject {
                    put("mode", "url")
                    put("message", "Complete OAuth sign-in")
                    put("url", "https://idp.example.com/connect?flow=1")
                    put("elicitationId", "el-url-1")
                },
            )
        }

        val reply = bridge.handleCreateRequest(envelope)
        val result = reply["result"]!!.jsonObject
        assertEquals("accept", result["action"]!!.jsonPrimitive.content)
        assertFalse(result.containsKey("content"))

        val completionDeferred = async { tracker.awaitCompletion("el-url-1", timeoutMillis = 5_000L) }
        val matched = bridge.onNotification(
            McpServerNotification.Custom(
                method = McpElicitationCompletionTracker.NOTIFICATIONS_ELICITATION_COMPLETE,
                params = buildJsonObject { put("elicitationId", "el-url-1") },
            ),
        )
        assertTrue(matched)
        val event = assertNotNull(completionDeferred.await())
        assertEquals("el-url-1", event.elicitationId)
    }

    @Test
    fun legacyBridgeReturnsInvalidParams32602OnMalformedServerRequestsAndCancelsTrackerOnDecline() = runTest {
        val tracker = McpElicitationCompletionTracker()
        val decliningHandler = object : McpInteractionHandler {
            override val supportsUrlElicitation: Boolean = true
            override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                McpInteractionResponse.decline()
        }
        val bridge = LegacyElicitationBridge(interactionHandler = decliningHandler, completionTracker = tracker)

        val missingMessage = createEnvelope(1, buildJsonObject { put("requestedSchema", usernameSchema()) })
        assertEquals(-32602, bridge.handleCreateRequest(missingMessage)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

        val badMode = createEnvelope(2, buildJsonObject { put("mode", "popup"); put("message", "Hi") })
        assertEquals(-32602, bridge.handleCreateRequest(badMode)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

        val nestedSchema = createEnvelope(
            3,
            buildJsonObject {
                put("message", "Fill")
                put(
                    "requestedSchema",
                    buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject { put("obj", buildJsonObject { put("type", "object"); put("properties", JsonObject(emptyMap())) }) })
                    },
                )
            },
        )
        assertEquals(-32602, bridge.handleCreateRequest(nestedSchema)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

        val unsafeUrl = createEnvelope(
            4,
            buildJsonObject { put("mode", "url"); put("message", "Open"); put("url", "javascript:alert(1)"); put("elicitationId", "e-bad") },
        )
        assertEquals(-32602, bridge.handleCreateRequest(unsafeUrl)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

        val wrongMethod = buildJsonObject { put("jsonrpc", "2.0"); put("id", 5); put("method", "unknown/method"); put("params", JsonObject(emptyMap())) }
        assertEquals(McpRpcErrorCodes.METHOD_NOT_FOUND, bridge.handleCreateRequest(wrongMethod)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

        val urlDeclined = createEnvelope(
            6,
            buildJsonObject { put("mode", "url"); put("message", "Sign in"); put("url", "https://auth.example.com"); put("elicitationId", "e-decline") },
        )
        val declineResp = bridge.handleCreateRequest(urlDeclined)
        assertEquals("decline", declineResp["result"]!!.jsonObject["action"]!!.jsonPrimitive.content)
        assertFalse(tracker.isPending("e-decline"))
    }

    @Test
    fun validatingHandlerRepromptsOnInvalidInputAndSucceedsOnRetry() = runTest {
        val observedFailures = mutableListOf<Pair<Int, List<McpFieldValidationError>>>()
        var attempts = 0
        val delegate = object : McpInteractionHandler {
            override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse {
                attempts++
                return if (attempts == 1) {
                    McpInteractionResponse.accept(buildJsonObject { put("username", "") })
                } else {
                    val rawErrors = request.raw[ValidatingMcpInteractionHandler.RAW_VALIDATION_ERRORS_KEY]!!.jsonArray
                    assertTrue(rawErrors.isNotEmpty())
                    McpInteractionResponse.accept(buildJsonObject { put("username", "bob") })
                }
            }
        }
        val validating = ValidatingMcpInteractionHandler(
            delegate = delegate,
            maxReprompts = 2,
            onValidationFailed = { _, errors, attempt -> observedFailures += attempt to errors },
        )
        val request = McpInputRequest(mode = McpInputMode.FORM, message = "Enter name", requestedSchema = usernameSchema())
        val ok = validating.handleInputRequired(request)

        assertEquals(McpInteractionAction.ACCEPT, ok.action)
        assertEquals("bob", ok.content!!["username"]!!.jsonPrimitive.content)
        assertEquals(2, attempts)
        assertEquals(1, observedFailures.size)
    }

    @Test
    fun validatingHandlerBlocksUnsafeRequestsAndAppliesFailureBehaviors() = runTest {
        var neverCalled = false
        val throwingHandler = ValidatingMcpInteractionHandler(
            delegate = object : McpInteractionHandler {
                override val supportsUrlElicitation: Boolean = true
                override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse {
                    neverCalled = true
                    return McpInteractionResponse.accept(buildJsonObject { put("username", "") })
                }
            },
            maxReprompts = 0,
            failureBehavior = McpValidationFailureBehavior.THROW,
        )
        val badUrlErr = assertFailsWith<McpElicitationValidationException> {
            throwingHandler.handleInputRequired(McpInputRequest(mode = McpInputMode.URL, message = "Open", url = "file:///etc/passwd"))
        }
        assertEquals(McpValidationPhase.REQUEST, badUrlErr.phase)
        assertFalse(neverCalled)

        val request = McpInputRequest(mode = McpInputMode.FORM, message = "Enter name", requestedSchema = usernameSchema())
        val invalidDelegate = object : McpInteractionHandler {
            override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                McpInteractionResponse.accept(buildJsonObject { put("username", "") })
        }
        val cancelled = ValidatingMcpInteractionHandler(invalidDelegate, failureBehavior = McpValidationFailureBehavior.CANCEL)
            .handleInputRequired(request)
        assertEquals(McpInteractionAction.CANCEL, cancelled.action)

        val declined = ValidatingMcpInteractionHandler(invalidDelegate, failureBehavior = McpValidationFailureBehavior.DECLINE)
            .handleInputRequired(request)
        assertEquals(McpInteractionAction.DECLINE, declined.action)
    }

    @Test
    fun validatingHandlerIntegratesDirectlyWithMcpClientAndMcpToolProvider() = runTest {
        var userCalls = 0
        val validating = ValidatingMcpInteractionHandler(
            delegate = object : McpInteractionHandler {
                override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse {
                    userCalls++
                    val name = if (userCalls == 1) "" else "carol"
                    return McpInteractionResponse.accept(buildJsonObject { put("username", name) })
                }
            },
            maxReprompts = 1,
        )
        val transport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            val params = req.jsonBody()["params"]!!.jsonObject
            if (params["requestState"] == null) {
                jsonEvents(providerInputRequiredJson(id))
            } else {
                assertEquals(JsonPrimitive("rs-validating"), params["requestState"])
                val resp = params["inputResponses"]!!.jsonObject[McpMrtrElicitationSession.DEFAULT_INPUT_KEY]!!.jsonObject
                assertEquals("carol", resp["content"]!!.jsonObject["username"]!!.jsonPrimitive.content)
                jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"welcome carol"}]}}""")
            }
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026, interactionHandler = validating)
        val provider = McpToolProvider(client, serverId = "srv", interactionHandler = validating)

        val result = provider.callTool("greet", "{}", ToolCallContext("s", "r", "q"))
        assertTrue(result.success)
        assertTrue(result.resultJson.contains("welcome carol"))
        assertEquals(2, userCalls)
        assertEquals(2, transport.requests.size)
    }

    private fun providerInputRequiredJson(id: Int?): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put(
            "result",
            buildJsonObject {
                put("resultType", "input_required")
                put("requestState", "rs-validating")
                put("message", "Enter username")
                put("requestedSchema", usernameSchema())
            },
        )
    }.toString()

    private fun usernameSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        put("required", buildJsonArray { add(JsonPrimitive("username")) })
        put(
            "properties",
            buildJsonObject {
                put("username", buildJsonObject { put("type", "string"); put("minLength", 2); put("maxLength", 20) })
            },
        )
    }

    private fun createEnvelope(id: Int, params: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", McpMethods.ELICITATION_CREATE)
        put("params", params)
    }
}
