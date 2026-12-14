package cc.noharry.agent.mcp.interaction

import cc.noharry.agent.mcp.McpMethods
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class McpMrtrElicitationCoordinatorTest {
    @Test
    fun multiRoundMrtrPreservesOpaqueRequestStateUsesFreshIdsAndCompletes() = runTest {
        val state1 = buildJsonObject {
            put("opaqueToken", "r1-xyz")
            put("nested", buildJsonArray { add(JsonPrimitive(1)); add(JsonPrimitive(true)) })
        }
        val state2 = buildJsonArray { add(JsonPrimitive("stage-2")); add(JsonPrimitive(99)) }
        val sent = mutableListOf<JsonObject>()
        var nextId = 10
        val coordinator = McpMrtrElicitationCoordinator(interactionHandler = multiModeAcceptHandler())

        val result = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = buildJsonObject { put("name", "provision"); put("arguments", buildJsonObject { put("env", "prod") }) },
            nextRequestId = { JsonPrimitive(nextId++) },
        ) { req ->
            sent += req
            when (sent.size) {
                1 -> mrtrInputRequiredEnvelope(req["id"]!!, state1, buildJsonObject { put("contact", emailFormPrompt()) })
                2 -> mrtrInputRequiredEnvelope(req["id"]!!, state2, buildJsonObject { put("sso", ssoUrlPrompt()) })
                else -> completedEnvelope(req["id"]!!, "provisioned")
            }
        }

        assertEquals(McpMrtrTerminalState.COMPLETED, result.state)
        assertEquals(2, result.rounds)
        assertEquals(listOf(JsonPrimitive(10), JsonPrimitive(11), JsonPrimitive(12)), result.usedRequestIds)
        assertMultiRoundResubmits(sent, state1, state2)
    }

    @Test
    fun handlesMultiKeyInputRequestsAndBuildsMatchingKeyedInputResponses() = runTest {
        val sent = mutableListOf<JsonObject>()
        var idSeq = 1
        val handler = object : McpInteractionHandler {
            override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                if (request.message.contains("email")) {
                    McpInteractionResponse.accept(buildJsonObject { put("email", "team@example.com") })
                } else {
                    McpInteractionResponse.accept(buildJsonObject { put("approved", true) })
                }
        }
        val coordinator = McpMrtrElicitationCoordinator(interactionHandler = handler)
        val result = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = buildJsonObject { put("name", "release") },
            nextRequestId = { JsonPrimitive(idSeq++) },
        ) { req ->
            sent += req
            if (sent.size == 1) {
                val requests = buildJsonObject {
                    put("owner", emailFormPrompt())
                    put("confirm", confirmFormPrompt())
                }
                mrtrInputRequiredEnvelope(req["id"]!!, JsonPrimitive("multi-1"), requests)
            } else {
                completedEnvelope(req["id"]!!, "released")
            }
        }

        assertEquals(McpMrtrTerminalState.COMPLETED, result.state)
        val responses = sent[1]["params"]!!.jsonObject["inputResponses"]!!.jsonObject
        assertEquals("team@example.com", responses["owner"]!!.jsonObject["content"]!!.jsonObject["email"]!!.jsonPrimitive.content)
        assertEquals("true", responses["confirm"]!!.jsonObject["content"]!!.jsonObject["approved"]!!.jsonPrimitive.content)
    }

    @Test
    fun enforcesMaxRoundsBoundAndStopsWithoutExtraPromptOrTransmit() = runTest {
        var promptCalls = 0
        val sent = mutableListOf<JsonObject>()
        var idSeq = 1
        val handler = object : McpInteractionHandler {
            override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse {
                promptCalls++
                return McpInteractionResponse.accept(buildJsonObject { put("email", "a@example.com") })
            }
        }
        val coordinator = McpMrtrElicitationCoordinator(interactionHandler = handler, maxRounds = 2)

        val result = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = buildJsonObject { put("name", "looping_tool") },
            nextRequestId = { JsonPrimitive("req-${idSeq++}") },
        ) { req ->
            sent += req
            mrtrInputRequiredEnvelope(
                id = req["id"]!!,
                requestState = JsonPrimitive("state-${sent.size}"),
                inputRequests = buildJsonObject { put("step", emailFormPrompt()) },
            )
        }

        assertEquals(McpMrtrTerminalState.MAX_ROUNDS_EXCEEDED, result.state)
        assertEquals(2, result.rounds)
        assertEquals(2, promptCalls)
        assertEquals(3, sent.size)
    }

    @Test
    fun handlesDeclineWithCanonicalPayloadAndTerminalDeclinedState() = runTest {
        val sent = mutableListOf<JsonObject>()
        var idSeq = 1
        val coordinator = McpMrtrElicitationCoordinator(
            interactionHandler = object : McpInteractionHandler {
                override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                    McpInteractionResponse(McpInteractionAction.DECLINE, content = buildJsonObject { put("ignored", true) })
            },
        )
        val result = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = buildJsonObject { put("name", "delete_db") },
            nextRequestId = { JsonPrimitive(idSeq++) },
        ) { req ->
            sent += req
            if (sent.size == 1) {
                mrtrInputRequiredEnvelope(req["id"]!!, JsonPrimitive("st-decline"), buildJsonObject { put("confirm", emailFormPrompt()) })
            } else {
                completedEnvelope(req["id"]!!, "aborted")
            }
        }

        assertEquals(McpMrtrTerminalState.DECLINED, result.state)
        assertEquals(2, sent.size)
        val entry = sent[1]["params"]!!.jsonObject["inputResponses"]!!.jsonObject["confirm"]!!.jsonObject
        assertEquals("decline", entry["action"]!!.jsonPrimitive.content)
        assertFalse(entry.containsKey("content"))
        assertEquals(JsonPrimitive("st-decline"), sent[1]["params"]!!.jsonObject["requestState"])
    }

    @Test
    fun handlesCancelWithCanonicalPayloadAndTerminalCancelledState() = runTest {
        val sent = mutableListOf<JsonObject>()
        var idSeq = 100
        val coordinator = McpMrtrElicitationCoordinator(
            interactionHandler = object : McpInteractionHandler {
                override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                    McpInteractionResponse.cancel()
            },
        )
        val result = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = buildJsonObject { put("name", "delete_db") },
            nextRequestId = { JsonPrimitive(idSeq++) },
        ) { req ->
            sent += req
            if (sent.size == 1) {
                mrtrInputRequiredEnvelope(req["id"]!!, JsonPrimitive("st-cancel"), buildJsonObject { put("confirm", emailFormPrompt()) })
            } else {
                completedEnvelope(req["id"]!!, "cancelled")
            }
        }

        assertEquals(McpMrtrTerminalState.CANCELLED, result.state)
        val entry = sent[1]["params"]!!.jsonObject["inputResponses"]!!.jsonObject["confirm"]!!.jsonObject
        assertEquals("cancel", entry["action"]!!.jsonPrimitive.content)
        assertFalse(entry.containsKey("content"))
    }

    @Test
    fun rejectsDuplicateRequestIdAndResponseIdMismatchLocally() = runTest {
        val sent = mutableListOf<JsonObject>()
        val coordinator = McpMrtrElicitationCoordinator(
            interactionHandler = object : McpInteractionHandler {
                override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                    McpInteractionResponse.accept(buildJsonObject { put("email", "ok@example.com") })
            },
        )

        val dupIdResult = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = buildJsonObject { put("name", "t") },
            nextRequestId = { JsonPrimitive(7) },
        ) { req ->
            sent += req
            mrtrInputRequiredEnvelope(req["id"]!!, JsonPrimitive("s1"), buildJsonObject { put("f", emailFormPrompt()) })
        }
        assertEquals(McpMrtrTerminalState.FAILED, dupIdResult.state)
        assertEquals(1, sent.size)
        assertTrue(dupIdResult.errorMessage!!.contains("Duplicate"))

        val mismatchResult = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = buildJsonObject { put("name", "t") },
            nextRequestId = { JsonPrimitive(1) },
        ) {
            buildJsonObject { put("jsonrpc", "2.0"); put("id", 999); put("result", JsonObject(emptyMap())) }
        }
        assertEquals(McpMrtrTerminalState.FAILED, mismatchResult.state)
        assertTrue(mismatchResult.errorMessage!!.contains("did not match"))
    }

    @Test
    fun failsFastLocallyOnInvalidFormInputBeforeTransmitting() = runTest {
        var sentCount = 0
        var idSeq = 1
        val coordinator = McpMrtrElicitationCoordinator(
            interactionHandler = object : McpInteractionHandler {
                override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
                    McpInteractionResponse.accept(buildJsonObject { put("email", "not-an-email") })
            },
            maxReprompts = 0,
        )
        val failRes = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = buildJsonObject { put("name", "signup") },
            nextRequestId = { JsonPrimitive(idSeq++) },
        ) { req ->
            sentCount++
            mrtrInputRequiredEnvelope(req["id"]!!, JsonPrimitive("st-1"), buildJsonObject { put("f", emailFormPrompt()) })
        }

        assertEquals(McpMrtrTerminalState.FAILED, failRes.state)
        assertEquals(1, sentCount)
        assertEquals(McpValidationErrorCodes.INVALID_FORMAT, failRes.validationErrors.single().code)
    }

    @Test
    fun recoversFromInvalidFormInputViaRepromptAndCompletes() = runTest {
        var repromptAttempts = 0
        var idSeq = 1
        var retryCalls = 0
        val coordinator = McpMrtrElicitationCoordinator(
            interactionHandler = object : McpInteractionHandler {
                override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse {
                    repromptAttempts++
                    return if (repromptAttempts == 1) {
                        McpInteractionResponse.accept(buildJsonObject { put("email", "bad") })
                    } else {
                        assertNotNull(request.raw[ValidatingMcpInteractionHandler.RAW_VALIDATION_ERRORS_KEY])
                        McpInteractionResponse.accept(buildJsonObject { put("email", "good@example.com") })
                    }
                }
            },
            maxReprompts = 1,
        )
        val okRes = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = buildJsonObject { put("name", "signup") },
            nextRequestId = { JsonPrimitive(idSeq++) },
        ) { req ->
            retryCalls++
            if (retryCalls == 1) {
                mrtrInputRequiredEnvelope(req["id"]!!, JsonPrimitive("st-2"), buildJsonObject { put("f", emailFormPrompt()) })
            } else {
                completedEnvelope(req["id"]!!, "ok")
            }
        }

        assertEquals(McpMrtrTerminalState.COMPLETED, okRes.state)
        assertEquals(2, repromptAttempts)
        assertEquals(2, retryCalls)
    }

    @Test
    fun blocksUnsafeUrlAndTracksSessionLifecycleDirectly() = runTest {
        var handlerInvoked = false
        val coordinator = McpMrtrElicitationCoordinator(
            interactionHandler = object : McpInteractionHandler {
                override val supportsUrlElicitation: Boolean = true
                override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse {
                    handlerInvoked = true
                    return McpInteractionResponse(McpInteractionAction.ACCEPT)
                }
            },
        )
        val unsafeRes = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = buildJsonObject { put("name", "oauth_tool") },
            nextRequestId = { JsonPrimitive(1) },
        ) { req ->
            mrtrInputRequiredEnvelope(
                id = req["id"]!!,
                requestState = JsonPrimitive("st-bad-url"),
                inputRequests = buildJsonObject {
                    put("auth", buildJsonObject { put("mode", "url"); put("message", "Click"); put("url", "javascript:alert(1)") })
                },
            )
        }
        assertEquals(McpMrtrTerminalState.FAILED, unsafeRes.state)
        assertFalse(handlerInvoked)
        assertEquals(McpValidationErrorCodes.DISALLOWED_URL_SCHEME, unsafeRes.validationErrors.single().code)

        val session = coordinator.newSession(McpMethods.TOOLS_CALL, buildJsonObject { put("name", "t") })
        assertEquals(McpMrtrSessionPhase.IDLE, session.phase)
        session.start(JsonPrimitive(1))
        assertEquals(McpMrtrSessionPhase.AWAITING_SERVER, session.phase)
        val step = assertIs<McpMrtrStepOutcome.NeedsInput>(
            session.onServerResponse(
                mrtrInputRequiredEnvelope(JsonPrimitive(1), JsonPrimitive("s1"), buildJsonObject { put("f", emailFormPrompt()) }),
            ),
        )
        assertEquals(McpMrtrSessionPhase.AWAITING_INPUT, session.phase)
        assertNull(session.resultOrNull())
        assertEquals(1, step.round.round)
    }

    private fun multiModeAcceptHandler(): McpInteractionHandler = object : McpInteractionHandler {
        override val supportsUrlElicitation: Boolean = true
        override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse =
            when (request.mode) {
                McpInputMode.FORM -> McpInteractionResponse.accept(buildJsonObject { put("email", "ops@example.com") })
                McpInputMode.URL -> McpInteractionResponse(McpInteractionAction.ACCEPT, content = buildJsonObject { put("leaked", "strip-me") })
            }
    }

    private fun assertMultiRoundResubmits(sent: List<JsonObject>, state1: JsonElement, state2: JsonElement) {
        assertEquals(3, sent.size)
        val resubmit1Params = sent[1]["params"]!!.jsonObject
        assertEquals(state1, resubmit1Params["requestState"])
        assertEquals("provision", resubmit1Params["name"]!!.jsonPrimitive.content)
        val contactResp = resubmit1Params["inputResponses"]!!.jsonObject["contact"]!!.jsonObject
        assertEquals("accept", contactResp["action"]!!.jsonPrimitive.content)
        assertEquals("ops@example.com", contactResp["content"]!!.jsonObject["email"]!!.jsonPrimitive.content)

        val resubmit2Params = sent[2]["params"]!!.jsonObject
        assertEquals(state2, resubmit2Params["requestState"])
        val ssoResp = resubmit2Params["inputResponses"]!!.jsonObject["sso"]!!.jsonObject
        assertEquals("accept", ssoResp["action"]!!.jsonPrimitive.content)
        assertFalse(ssoResp.containsKey("content"))
    }

    private fun emailFormPrompt(): JsonObject = buildJsonObject {
        put("mode", "form")
        put("message", "Enter email")
        put(
            "requestedSchema",
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("required", buildJsonArray { add(JsonPrimitive("email")) })
                put("properties", buildJsonObject { put("email", buildJsonObject { put("type", "string"); put("format", "email") }) })
            },
        )
    }

    private fun confirmFormPrompt(): JsonObject = buildJsonObject {
        put("mode", "form")
        put("message", "Approve release")
        put(
            "requestedSchema",
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("required", buildJsonArray { add(JsonPrimitive("approved")) })
                put("properties", buildJsonObject { put("approved", buildJsonObject { put("type", "boolean") }) })
            },
        )
    }

    private fun ssoUrlPrompt(): JsonObject = buildJsonObject {
        put("mode", "url")
        put("message", "Sign in")
        put("url", "https://sso.example.com/start")
    }

    private fun mrtrInputRequiredEnvelope(
        id: JsonElement,
        requestState: JsonElement,
        inputRequests: JsonObject,
    ): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put(
            "result",
            buildJsonObject {
                put("resultType", "input_required")
                put("requestState", requestState)
                put("inputRequests", inputRequests)
            },
        )
    }

    private fun completedEnvelope(id: JsonElement, text: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", buildJsonObject { put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) }) })
    }
}
