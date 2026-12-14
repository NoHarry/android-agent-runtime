package cc.noharry.agent.mcp.interaction

import cc.noharry.agent.mcp.McpMethods
import cc.noharry.agent.mcp.auth.AuthRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Terminal outcome of a multi-round MRTR (`2026-07-28`) elicitation exchange. */
enum class McpMrtrTerminalState {
    COMPLETED,
    DECLINED,
    CANCELLED,
    FAILED,
    MAX_ROUNDS_EXCEEDED,
}

/** Live lifecycle phase of an [McpMrtrElicitationSession]. */
enum class McpMrtrSessionPhase {
    IDLE,
    AWAITING_SERVER,
    AWAITING_INPUT,
    TERMINATED,
}

/** One MRTR `resultType: "input_required"` round with opaque [requestState] and keyed [requests]. */
data class McpMrtrInputRound(
    val round: Int,
    val requestState: JsonElement,
    val requests: Map<String, McpInputRequest>,
    val raw: JsonObject,
)

/** Final summary produced once an MRTR elicitation flow reaches a terminal state. */
data class McpMrtrExecutionResult(
    val state: McpMrtrTerminalState,
    val rounds: Int,
    val finalResult: JsonElement? = null,
    val lastRequestState: JsonElement? = null,
    val usedRequestIds: List<JsonPrimitive> = emptyList(),
    val validationErrors: List<McpFieldValidationError> = emptyList(),
    val rpcErrorCode: Int? = null,
    val errorMessage: String? = null,
)

/** Outcome of feeding a server JSON-RPC response envelope into [McpMrtrElicitationSession.onServerResponse]. */
sealed interface McpMrtrStepOutcome {
    data class NeedsInput(val round: McpMrtrInputRound) : McpMrtrStepOutcome

    data class Terminal(val result: McpMrtrExecutionResult) : McpMrtrStepOutcome
}

/** Outcome of preparing a canonical MRTR resubmit envelope with a fresh JSON-RPC request ID. */
sealed interface McpMrtrResubmitOutcome {
    data class Ready(
        val rpcRequest: JsonObject,
        val resubmitParams: JsonObject,
        val pendingTerminalState: McpMrtrTerminalState? = null,
    ) : McpMrtrResubmitOutcome

    data class Rejected(val result: McpMrtrExecutionResult) : McpMrtrResubmitOutcome
}

/**
 * Stateful MRTR (`2026-07-28`) elicitation state machine for a single MCP method invocation.
 *
 * Preserves server `requestState: JsonElement` opaquely without mutating or inspecting internal fields,
 * enforces [maxRounds], deduplicates/validates every JSON-RPC `id` transition, validates `ACCEPT`
 * responses locally before transmission, and builds canonical `inputResponses` resubmit payloads.
 */
class McpMrtrElicitationSession(
    val method: String,
    private val initialParams: JsonObject,
    private val schemaValidator: McpElicitationSchemaValidator = McpElicitationSchemaValidator(),
    private val urlPolicy: McpElicitationUrlPolicy = McpElicitationUrlPolicy(),
    val maxRounds: Int = DEFAULT_MAX_ROUNDS,
    private val terminateOnDecline: Boolean = true,
) {
    init {
        require(method.isNotBlank()) { "MCP method must not be blank." }
        require(maxRounds >= 0) { "maxRounds must be non-negative: $maxRounds" }
    }

    var phase: McpMrtrSessionPhase = McpMrtrSessionPhase.IDLE
        private set

    var terminalState: McpMrtrTerminalState? = null
        private set

    var roundsCompleted: Int = 0
        private set

    var currentRequestState: JsonElement? = null
        private set

    var activeRequestId: JsonPrimitive? = null
        private set

    var pendingRound: McpMrtrInputRound? = null
        private set

    private val seenRequestIds = linkedSetOf<JsonPrimitive>()
    private var pendingTerminalAfterAck: McpMrtrTerminalState? = null
    private var terminalResult: McpMrtrExecutionResult? = null

    val usedRequestIds: List<JsonPrimitive>
        get() = seenRequestIds.toList()

    /** Starts the session with [initialRequestId] and returns the initial JSON-RPC 2.0 request envelope. */
    fun start(initialRequestId: JsonPrimitive): JsonObject {
        check(phase == McpMrtrSessionPhase.IDLE) { "MRTR session already started (phase=$phase)." }
        validateFreshRequestId(initialRequestId)?.let { reason ->
            fail(reason)
            throw IllegalArgumentException(reason)
        }
        seenRequestIds += initialRequestId
        activeRequestId = initialRequestId
        phase = McpMrtrSessionPhase.AWAITING_SERVER
        return buildRpcEnvelope(initialRequestId, method, initialParams)
    }

    /** Processes a server JSON-RPC response [envelope] for the currently active request ID. */
    fun onServerResponse(envelope: JsonObject): McpMrtrStepOutcome {
        if (phase != McpMrtrSessionPhase.AWAITING_SERVER) {
            return McpMrtrStepOutcome.Terminal(
                terminalResult ?: fail("Unexpected server response while session phase is $phase."),
            )
        }
        checkResponseIdMatch(envelope)?.let { return McpMrtrStepOutcome.Terminal(it) }
        val errorObj = envelope["error"] as? JsonObject
        if (errorObj != null) {
            return McpMrtrStepOutcome.Terminal(handleRpcError(errorObj))
        }
        val result = envelope["result"]
            ?: return McpMrtrStepOutcome.Terminal(fail("JSON-RPC response missing both result and error."))
        pendingTerminalAfterAck?.let { terminal ->
            return McpMrtrStepOutcome.Terminal(terminate(terminal, finalResult = result))
        }
        val resultObj = result as? JsonObject
        if (resultObj == null || resultObj.strictString("resultType")?.lowercase() != INPUT_REQUIRED_TYPE) {
            return McpMrtrStepOutcome.Terminal(terminate(McpMrtrTerminalState.COMPLETED, finalResult = result))
        }
        return handleInputRequiredResult(resultObj)
    }

    /**
     * Validates [responses] locally, validates & records [freshRequestId], and builds the canonical
     * MRTR resubmit JSON-RPC envelope carrying `inputResponses` and unmodified opaque `requestState`.
     */
    fun prepareResubmit(
        freshRequestId: JsonPrimitive,
        responses: Map<String, McpInteractionResponse>,
    ): McpMrtrResubmitOutcome {
        val round = pendingRound
        if (phase != McpMrtrSessionPhase.AWAITING_INPUT || round == null) {
            val res = terminalResult ?: fail("Cannot resubmit when session phase is $phase.")
            return McpMrtrResubmitOutcome.Rejected(res)
        }
        validateFreshRequestId(freshRequestId)?.let { reason ->
            return McpMrtrResubmitOutcome.Rejected(fail(reason))
        }
        val validationErrors = validateRoundResponses(round, responses)
        if (validationErrors.isNotEmpty()) {
            return McpMrtrResubmitOutcome.Rejected(
                fail(buildValidationMessage(McpValidationPhase.RESPONSE, validationErrors), validationErrors),
            )
        }
        val encodedResponses = encodeInputResponses(round, responses)
        val resubmitParams = buildResubmitParams(initialParams, round.requestState, encodedResponses)
        val rpcRequest = buildRpcEnvelope(freshRequestId, method, resubmitParams)
        val nextTerminal = determinePendingTerminal(round, responses)
        seenRequestIds += freshRequestId
        activeRequestId = freshRequestId
        roundsCompleted++
        pendingRound = null
        pendingTerminalAfterAck = nextTerminal
        phase = McpMrtrSessionPhase.AWAITING_SERVER
        return McpMrtrResubmitOutcome.Ready(rpcRequest, resubmitParams, nextTerminal)
    }

    /** Transitions the session into terminal [McpMrtrTerminalState.FAILED] state. */
    fun fail(
        message: String,
        validationErrors: List<McpFieldValidationError> = emptyList(),
        rpcErrorCode: Int? = null,
    ): McpMrtrExecutionResult = terminate(
        state = McpMrtrTerminalState.FAILED,
        validationErrors = validationErrors,
        rpcErrorCode = rpcErrorCode,
        errorMessage = message,
    )

    /** Returns the terminal result once terminated, or null if still in progress. */
    fun resultOrNull(): McpMrtrExecutionResult? = terminalResult

    private fun checkResponseIdMatch(envelope: JsonObject): McpMrtrExecutionResult? {
        val responseId = envelope["id"]?.takeUnless { it is JsonNull } ?: return null
        val expected = activeRequestId ?: return null
        if (responseId != expected) {
            return fail("JSON-RPC response id $responseId did not match active request id $expected.")
        }
        return null
    }

    private fun handleRpcError(errorObj: JsonObject): McpMrtrExecutionResult {
        val code = (errorObj["code"] as? JsonPrimitive)?.intOrNull
        val msg = errorObj.strictString("message") ?: errorObj.toString()
        val ackTerminal = pendingTerminalAfterAck
        if (ackTerminal != null) {
            return terminate(ackTerminal, rpcErrorCode = code, errorMessage = msg)
        }
        return fail(message = msg, rpcErrorCode = code)
    }

    private fun handleInputRequiredResult(resultObj: JsonObject): McpMrtrStepOutcome {
        if (roundsCompleted >= maxRounds) {
            return McpMrtrStepOutcome.Terminal(
                terminate(
                    state = McpMrtrTerminalState.MAX_ROUNDS_EXCEEDED,
                    errorMessage = "MRTR elicitation exceeded maxRounds limit of $maxRounds.",
                ),
            )
        }
        val parsed = parseMrtrInputRound(resultObj, roundNumber = roundsCompleted + 1)
            ?: return McpMrtrStepOutcome.Terminal(
                fail("Malformed MRTR input_required payload: missing opaque requestState or valid inputRequests."),
            )
        val requestErrors = validateIncomingRound(parsed)
        if (requestErrors.isNotEmpty()) {
            currentRequestState = parsed.requestState
            return McpMrtrStepOutcome.Terminal(
                fail(buildValidationMessage(McpValidationPhase.REQUEST, requestErrors), requestErrors),
            )
        }
        currentRequestState = parsed.requestState
        pendingRound = parsed
        phase = McpMrtrSessionPhase.AWAITING_INPUT
        return McpMrtrStepOutcome.NeedsInput(parsed)
    }

    private fun validateIncomingRound(round: McpMrtrInputRound): List<McpFieldValidationError> {
        val errors = mutableListOf<McpFieldValidationError>()
        for ((key, req) in round.requests) {
            val res = when (req.mode) {
                McpInputMode.URL -> urlPolicy.validateRequest(req)
                McpInputMode.FORM -> req.requestedSchema?.let(schemaValidator::validateSchema) ?: McpValidationResult.Valid
            }
            if (res is McpValidationResult.Invalid) errors += prefixErrors(key, res.errors)
        }
        return errors
    }

    private fun validateFreshRequestId(id: JsonPrimitive): String? {
        if (id is JsonNull) return "JSON-RPC request id must not be null."
        if (!id.isString) {
            if (id.strictBooleanOrNull() != null) return "JSON-RPC request id must be a string or number, not boolean."
            val parsed = parseJsonNumber(id)
            if (parsed == null || !parsed.isFinite) return "JSON-RPC request id must be a valid finite number or string."
        } else if (id.content.isBlank()) {
            return "JSON-RPC string request id must not be blank."
        }
        if (id in seenRequestIds) {
            return "Duplicate JSON-RPC request id $id: every MRTR round must use a fresh request id."
        }
        return null
    }

    private fun validateRoundResponses(
        round: McpMrtrInputRound,
        responses: Map<String, McpInteractionResponse>,
    ): List<McpFieldValidationError> {
        val errors = mutableListOf<McpFieldValidationError>()
        for ((key, req) in round.requests) {
            val response = responses[key]
            if (response == null) {
                errors += McpFieldValidationError(fieldPath("$", key), McpValidationErrorCodes.REQUIRED_FIELD_MISSING, "Missing interaction response for '$key'.")
                continue
            }
            if (response.action != McpInteractionAction.ACCEPT) continue
            validateAcceptedResponse(key, req, response, errors)
        }
        return errors
    }

    private fun validateAcceptedResponse(
        key: String,
        request: McpInputRequest,
        response: McpInteractionResponse,
        errors: MutableList<McpFieldValidationError>,
    ) {
        when (request.mode) {
            McpInputMode.URL -> {
                val urlRes = urlPolicy.validateRequest(request)
                if (urlRes is McpValidationResult.Invalid) errors += prefixErrors(key, urlRes.errors)
            }
            McpInputMode.FORM -> {
                val schema = request.requestedSchema ?: return
                val content = response.content
                if (content == null) {
                    errors += McpFieldValidationError(
                        fieldPath("$", key),
                        McpValidationErrorCodes.REQUIRED_CONTENT_MISSING,
                        "Accepted form response for '$key' must include content.",
                    )
                    return
                }
                val contentRes = schemaValidator.validateContent(content, schema)
                if (contentRes is McpValidationResult.Invalid) errors += prefixErrors(key, contentRes.errors)
            }
        }
    }

    private fun encodeInputResponses(
        round: McpMrtrInputRound,
        responses: Map<String, McpInteractionResponse>,
    ): Map<String, JsonObject> = buildMap {
        round.requests.forEach { (key, req) ->
            val resp = responses.getValue(key)
            put(key, buildCanonicalInputResponse(req.mode, resp))
        }
    }

    private fun determinePendingTerminal(
        round: McpMrtrInputRound,
        responses: Map<String, McpInteractionResponse>,
    ): McpMrtrTerminalState? {
        val actions = round.requests.keys.map { responses.getValue(it).action }
        if (McpInteractionAction.CANCEL in actions) return McpMrtrTerminalState.CANCELLED
        if (terminateOnDecline && McpInteractionAction.DECLINE in actions) return McpMrtrTerminalState.DECLINED
        return null
    }

    private fun terminate(
        state: McpMrtrTerminalState,
        finalResult: JsonElement? = null,
        validationErrors: List<McpFieldValidationError> = emptyList(),
        rpcErrorCode: Int? = null,
        errorMessage: String? = null,
    ): McpMrtrExecutionResult {
        phase = McpMrtrSessionPhase.TERMINATED
        terminalState = state
        pendingRound = null
        pendingTerminalAfterAck = null
        val snapshot = McpMrtrExecutionResult(
            state = state,
            rounds = roundsCompleted,
            finalResult = finalResult,
            lastRequestState = currentRequestState,
            usedRequestIds = seenRequestIds.toList(),
            validationErrors = validationErrors,
            rpcErrorCode = rpcErrorCode,
            errorMessage = errorMessage,
        )
        terminalResult = snapshot
        return snapshot
    }

    companion object {
        const val DEFAULT_MAX_ROUNDS = 5
        const val DEFAULT_INPUT_KEY = "elicitation"
        private const val INPUT_REQUIRED_TYPE = "input_required"

        /** Encodes one interaction response in canonical MCP wire shape (omitting `content` on decline/cancel/URL). */
        fun buildCanonicalInputResponse(
            mode: McpInputMode,
            response: McpInteractionResponse,
        ): JsonObject = buildJsonObject {
            put("action", response.action.wireValue)
            if (response.action == McpInteractionAction.ACCEPT && mode == McpInputMode.FORM && response.content != null) {
                put("content", response.content)
            }
            response.meta?.let { put("_meta", it) }
        }

        /** Builds canonical MRTR resubmit `params` preserving [originalParams] and exact opaque [requestState]. */
        fun buildResubmitParams(
            originalParams: JsonObject,
            requestState: JsonElement,
            inputResponses: Map<String, JsonObject>,
        ): JsonObject = buildJsonObject {
            originalParams.forEach { (k, v) ->
                if (k != "requestState" && k != "inputResponses") put(k, v)
            }
            put("requestState", requestState)
            put("inputResponses", JsonObject(inputResponses))
        }
    }
}

/**
 * High-level coordinator driving multi-round MCP `2026-07-28` MRTR elicitation exchanges end to end.
 *
 * Wraps [interactionHandler] in [ValidatingMcpInteractionHandler] so incoming schemas and URLs as well
 * as outgoing form content are strictly validated (with optional re-prompts) before transmission.
 */
class McpMrtrElicitationCoordinator(
    interactionHandler: McpInteractionHandler,
    private val schemaValidator: McpElicitationSchemaValidator = McpElicitationSchemaValidator(),
    private val urlPolicy: McpElicitationUrlPolicy = McpElicitationUrlPolicy(),
    private val maxRounds: Int = McpMrtrElicitationSession.DEFAULT_MAX_ROUNDS,
    maxReprompts: Int = 0,
    private val terminateOnDecline: Boolean = true,
) {
    private val validatingHandler: ValidatingMcpInteractionHandler =
        interactionHandler as? ValidatingMcpInteractionHandler ?: ValidatingMcpInteractionHandler(
            delegate = interactionHandler,
            schemaValidator = schemaValidator,
            urlPolicy = urlPolicy,
            maxReprompts = maxReprompts,
            failureBehavior = McpValidationFailureBehavior.THROW,
        )

    /** Creates an explicit step-by-step [McpMrtrElicitationSession]. */
    fun newSession(method: String, initialParams: JsonObject = JsonObject(emptyMap())): McpMrtrElicitationSession =
        McpMrtrElicitationSession(
            method = method,
            initialParams = initialParams,
            schemaValidator = schemaValidator,
            urlPolicy = urlPolicy,
            maxRounds = maxRounds,
            terminateOnDecline = terminateOnDecline,
        )

    /**
     * Executes [method] with [initialParams], handling up to [maxRounds] MRTR `input_required` rounds.
     *
     * Every initial call and resubmit obtains a fresh JSON-RPC ID from [nextRequestId] and transmits
     * the built JSON-RPC envelope via [sendRequest].
     */
    suspend fun execute(
        method: String,
        initialParams: JsonObject = JsonObject(emptyMap()),
        nextRequestId: () -> JsonPrimitive,
        sendRequest: suspend (JsonObject) -> JsonObject,
    ): McpMrtrExecutionResult {
        val session = newSession(method, initialParams)
        var outbound = try {
            session.start(nextRequestId())
        } catch (error: IllegalArgumentException) {
            return session.resultOrNull() ?: session.fail(error.message ?: "Invalid initial request id.")
        }
        while (true) {
            val responseEnvelope = try {
                sendRequest(outbound)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: AuthRequiredException) {
                throw auth
            } catch (error: Exception) {
                return session.fail(error.message ?: error::class.simpleName ?: "MRTR transport error.")
            }
            when (val step = session.onServerResponse(responseEnvelope)) {
                is McpMrtrStepOutcome.Terminal -> return step.result
                is McpMrtrStepOutcome.NeedsInput -> {
                    val collected = collectRoundResponses(session, step.round) ?: return session.resultOrNull()!!
                    when (val resubmit = session.prepareResubmit(nextRequestId(), collected)) {
                        is McpMrtrResubmitOutcome.Rejected -> return resubmit.result
                        is McpMrtrResubmitOutcome.Ready -> outbound = resubmit.rpcRequest
                    }
                }
            }
        }
    }

    private suspend fun collectRoundResponses(
        session: McpMrtrElicitationSession,
        round: McpMrtrInputRound,
    ): Map<String, McpInteractionResponse>? {
        val collected = linkedMapOf<String, McpInteractionResponse>()
        var abortAction: McpInteractionAction? = null
        for ((key, req) in round.requests) {
            if (abortAction != null) {
                collected[key] = McpInteractionResponse(abortAction)
                continue
            }
            val response = try {
                validatingHandler.handleInputRequired(req)
            } catch (validation: McpElicitationValidationException) {
                session.fail(validation.message ?: "Elicitation validation failed.", validation.errors)
                return null
            }
            collected[key] = response
            if (response.action == McpInteractionAction.CANCEL) {
                abortAction = McpInteractionAction.CANCEL
            } else if (terminateOnDecline && response.action == McpInteractionAction.DECLINE) {
                abortAction = McpInteractionAction.DECLINE
            }
        }
        return collected
    }

    companion object {
        /** Builds canonical MRTR resubmit `params` preserving [originalParams] and exact opaque [requestState]. */
        fun encodeResubmitParams(
            originalParams: JsonObject,
            requestState: JsonElement,
            inputResponses: Map<String, JsonObject>,
        ): JsonObject = McpMrtrElicitationSession.buildResubmitParams(originalParams, requestState, inputResponses)
    }
}

internal fun parseMrtrInputRound(resultObj: JsonObject, roundNumber: Int): McpMrtrInputRound? {
    val requestState = extractOpaqueRequestState(resultObj) ?: return null
    val requests = extractMrtrInputRequests(resultObj, requestState) ?: return null
    if (requests.isEmpty()) return null
    return McpMrtrInputRound(
        round = roundNumber,
        requestState = requestState,
        requests = requests,
        raw = resultObj,
    )
}

internal fun extractOpaqueRequestState(resultObj: JsonObject): JsonElement? {
    val direct = resultObj["requestState"]?.takeUnless { it is JsonNull }
    if (direct != null) return direct
    val state = resultObj["state"]?.takeUnless { it is JsonNull }
    if (state != null) return state
    val elicitation = (resultObj["elicitation"] as? JsonObject) ?: (resultObj["prompt"] as? JsonObject)
    val nested = elicitation?.get("requestState")?.takeUnless { it is JsonNull }
    if (nested != null) return nested
    val meta = resultObj["_meta"] as? JsonObject
    return meta?.get(McpMethods.META_REQUEST_STATE)?.takeUnless { it is JsonNull }
}

internal fun extractMrtrInputRequests(
    resultObj: JsonObject,
    requestState: JsonElement?,
): Map<String, McpInputRequest>? {
    val inputRequests = resultObj["inputRequests"] as? JsonObject
    if (inputRequests != null) {
        if (inputRequests.isEmpty()) return null
        if (looksLikeDirectInputObject(inputRequests)) {
            val req = parseSingleMrtrInput(inputRequests, requestState) ?: return null
            return mapOf(McpMrtrElicitationSession.DEFAULT_INPUT_KEY to req)
        }
        val mapped = linkedMapOf<String, McpInputRequest>()
        for ((key, value) in inputRequests) {
            val obj = value as? JsonObject ?: return null
            val parsed = parseSingleMrtrInput(obj, requestState) ?: return null
            mapped[key] = parsed
        }
        return mapped
    }
    val singleObj = (resultObj["elicitation"] as? JsonObject)
        ?: (resultObj["prompt"] as? JsonObject)
        ?: resultObj
    val single = parseSingleMrtrInput(singleObj, requestState) ?: return null
    return mapOf(McpMrtrElicitationSession.DEFAULT_INPUT_KEY to single)
}

private fun looksLikeDirectInputObject(obj: JsonObject): Boolean {
    val hasDirectKeys = obj.containsKey("message") || obj.containsKey("requestedSchema") ||
        obj.containsKey("url") || obj.containsKey("mode")
    if (!hasDirectKeys) return false
    return obj.values.none { value ->
        value is JsonObject && (value.containsKey("message") || value.containsKey("requestedSchema") || value.containsKey("url"))
    }
}

private fun parseSingleMrtrInput(source: JsonObject, requestState: JsonElement?): McpInputRequest? {
    val rawMode = source["mode"]?.takeUnless { it is JsonNull }
    val url = source.strictString("url")
    val mode = when {
        rawMode == null -> if (!url.isNullOrBlank()) McpInputMode.URL else McpInputMode.FORM
        rawMode is JsonPrimitive && rawMode.isString -> when (rawMode.content.lowercase()) {
            "form" -> McpInputMode.FORM
            "url" -> McpInputMode.URL
            else -> return null
        }
        else -> return null
    }
    val schemaEl = source["requestedSchema"]?.takeUnless { it is JsonNull }
    if (schemaEl != null && schemaEl !is JsonObject) return null
    val stateString = when (requestState) {
        null, JsonNull -> null
        is JsonPrimitive -> if (requestState.isString) requestState.content else requestState.toString()
        else -> requestState.toString()
    }
    return McpInputRequest(
        mode = mode,
        message = source.strictString("message").orEmpty(),
        requestedSchema = schemaEl,
        url = url,
        elicitationId = source.strictString("elicitationId"),
        requestState = stateString,
        raw = source,
    )
}

private fun buildRpcEnvelope(id: JsonPrimitive, method: String, params: JsonObject): JsonObject =
    buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        put("params", params)
    }

private fun prefixErrors(key: String, errors: List<McpFieldValidationError>): List<McpFieldValidationError> =
    errors.map { err ->
        val prefixed = if (err.path == "$") fieldPath("$", key) else err.path.replaceFirst("$", fieldPath("$", key))
        err.copy(path = prefixed)
    }
