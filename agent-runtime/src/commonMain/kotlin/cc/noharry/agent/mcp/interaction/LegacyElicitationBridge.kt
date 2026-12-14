package cc.noharry.agent.mcp.interaction

import cc.noharry.agent.mcp.McpMethods
import cc.noharry.agent.mcp.McpRpcErrorCodes
import cc.noharry.agent.mcp.McpServerNotification
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Result of parsing Legacy `2025` `elicitation/create` JSON-RPC params. */
sealed interface LegacyElicitationParamsResult {
    data class Valid(val request: McpInputRequest) : LegacyElicitationParamsResult

    data class Invalid(
        val message: String,
        val errors: List<McpFieldValidationError> = emptyList(),
    ) : LegacyElicitationParamsResult
}

/**
 * Adapter for Legacy `2025` server-initiated reverse-RPC `elicitation/create` requests and
 * `notifications/elicitation/complete` async URL-mode correlation.
 *
 * Parses incoming `elicitation/create` params (`mode` defaulting to `form`), validates schemas and
 * URLs strictly, dispatches through [ValidatingMcpInteractionHandler], encodes canonical JSON-RPC 2.0
 * responses (omitting `content` on `decline`, `cancel`, or `url` mode) or `-32602` errors on malformed
 * server requests, and tracks async URL completions via [completionTracker].
 */
class LegacyElicitationBridge(
    interactionHandler: McpInteractionHandler,
    private val schemaValidator: McpElicitationSchemaValidator = McpElicitationSchemaValidator(),
    private val urlPolicy: McpElicitationUrlPolicy = McpElicitationUrlPolicy(),
    val completionTracker: McpElicitationCompletionTracker = McpElicitationCompletionTracker(),
    maxReprompts: Int = 0,
    private val requireElicitationIdForUrlMode: Boolean = false,
) {
    private val validatingHandler: ValidatingMcpInteractionHandler =
        interactionHandler as? ValidatingMcpInteractionHandler ?: ValidatingMcpInteractionHandler(
            delegate = interactionHandler,
            schemaValidator = schemaValidator,
            urlPolicy = urlPolicy,
            maxReprompts = maxReprompts,
            requireFormSchema = true,
            failureBehavior = McpValidationFailureBehavior.THROW,
        )

    /** Parses and validates incoming `elicitation/create` `params` into an [McpInputRequest]. */
    fun parseCreateParams(params: JsonElement?): LegacyElicitationParamsResult {
        val obj = params as? JsonObject ?: return LegacyElicitationParamsResult.Invalid(
            "elicitation/create params must be a JSON object.",
        )
        val mode = parseMode(obj) ?: return LegacyElicitationParamsResult.Invalid(
            "Unsupported or non-string elicitation mode.",
        )
        val message = obj.strictString("message")?.takeIf(String::isNotBlank)
            ?: return LegacyElicitationParamsResult.Invalid("elicitation/create requires a non-blank string message.")
        val elicitationId = parseOptionalElicitationId(obj)
            ?: return LegacyElicitationParamsResult.Invalid("elicitationId must be a non-blank string when present.")
        return when (mode) {
            McpInputMode.FORM -> parseFormParams(obj, message, elicitationId.value)
            McpInputMode.URL -> parseUrlParams(obj, message, elicitationId.value)
        }
    }

    /**
     * Handles a full incoming JSON-RPC 2.0 `elicitation/create` request [envelope] and returns the
     * canonical JSON-RPC 2.0 response envelope (result or `-32601` / `-32602` error).
     */
    suspend fun handleCreateRequest(envelope: JsonObject): JsonObject {
        val requestId = envelope["id"]?.takeUnless { it is JsonNull }
            ?: return encodeErrorResponse(JsonNull, JSON_RPC_INVALID_PARAMS, "Missing JSON-RPC request id.")
        val method = envelope.strictString("method")
        if (method != McpMethods.ELICITATION_CREATE) {
            return encodeErrorResponse(
                requestId = requestId,
                code = McpRpcErrorCodes.METHOD_NOT_FOUND,
                message = "Unsupported reverse-RPC method: ${method ?: "<missing>"}",
            )
        }
        return handleCreateParams(requestId, envelope["params"])
    }

    /** Handles incoming `elicitation/create` [params] for [requestId] and returns a JSON-RPC 2.0 response envelope. */
    suspend fun handleCreateParams(requestId: JsonElement, params: JsonElement?): JsonObject {
        val request = when (val parsed = parseCreateParams(params)) {
            is LegacyElicitationParamsResult.Invalid -> {
                val data = parsed.errors.takeIf { it.isNotEmpty() }?.let { McpValidationResult.Invalid(it).toJsonArray() }
                return encodeErrorResponse(requestId, JSON_RPC_INVALID_PARAMS, parsed.message, data)
            }
            is LegacyElicitationParamsResult.Valid -> parsed.request
        }
        checkHandlerSupport(requestId, request)?.let { return it }
        val registeredId = registerUrlCompletionIfNeeded(request) ?: return encodeErrorResponse(
            requestId = requestId,
            code = JSON_RPC_INVALID_PARAMS,
            message = "Duplicate active elicitationId '${request.elicitationId}'.",
        )
        return dispatchAndEncode(requestId, request, registeredId.value)
    }

    /** Correlates server notifications (specifically `notifications/elicitation/complete`) with pending URL elicitations. */
    fun onNotification(notification: McpServerNotification): Boolean =
        completionTracker.onNotification(notification)

    /** Correlates a raw `notifications/elicitation/complete` `params` object with pending URL elicitations. */
    fun onCompleteNotification(params: JsonObject): Boolean =
        completionTracker.onCompleteNotification(params)

    private fun parseFormParams(
        obj: JsonObject,
        message: String,
        elicitationId: String?,
    ): LegacyElicitationParamsResult {
        val schema = obj["requestedSchema"] as? JsonObject
            ?: return LegacyElicitationParamsResult.Invalid("Form-mode elicitation/create requires a requestedSchema object.")
        val schemaValidation = schemaValidator.validateSchema(schema)
        if (schemaValidation is McpValidationResult.Invalid) {
            return LegacyElicitationParamsResult.Invalid(
                message = buildValidationMessage(McpValidationPhase.REQUEST, schemaValidation.errors),
                errors = schemaValidation.errors,
            )
        }
        return LegacyElicitationParamsResult.Valid(
            McpInputRequest(
                mode = McpInputMode.FORM,
                message = message,
                requestedSchema = schema,
                elicitationId = elicitationId,
                raw = obj,
            ),
        )
    }

    private fun parseUrlParams(
        obj: JsonObject,
        message: String,
        elicitationId: String?,
    ): LegacyElicitationParamsResult {
        if (requireElicitationIdForUrlMode && elicitationId == null) {
            return LegacyElicitationParamsResult.Invalid("URL-mode elicitation/create requires a non-blank elicitationId.")
        }
        val url = obj.strictString("url")?.takeIf(String::isNotBlank)
            ?: return LegacyElicitationParamsResult.Invalid("URL-mode elicitation/create requires a non-blank string url.")
        val urlValidation = urlPolicy.validate(url, elicitationId)
        if (urlValidation is McpValidationResult.Invalid) {
            return LegacyElicitationParamsResult.Invalid(
                message = buildValidationMessage(McpValidationPhase.REQUEST, urlValidation.errors),
                errors = urlValidation.errors,
            )
        }
        return LegacyElicitationParamsResult.Valid(
            McpInputRequest(
                mode = McpInputMode.URL,
                message = message,
                url = url,
                elicitationId = elicitationId,
                raw = obj,
            ),
        )
    }

    private fun checkHandlerSupport(requestId: JsonElement, request: McpInputRequest): JsonObject? {
        if (request.mode == McpInputMode.FORM && !validatingHandler.supportsFormElicitation) {
            return encodeErrorResponse(requestId, JSON_RPC_INVALID_PARAMS, "Client does not support form-mode elicitation.")
        }
        if (request.mode == McpInputMode.URL && !validatingHandler.supportsUrlElicitation) {
            return encodeErrorResponse(requestId, JSON_RPC_INVALID_PARAMS, "Client does not support URL-mode elicitation.")
        }
        return null
    }

    private fun registerUrlCompletionIfNeeded(
        request: McpInputRequest,
    ): OptionalString? {
        val elicitationId = request.elicitationId
        if (request.mode != McpInputMode.URL || elicitationId == null) return OptionalString(null)
        return try {
            completionTracker.register(elicitationId, request)
            OptionalString(elicitationId)
        } catch (_: IllegalStateException) {
            null
        }
    }

    private suspend fun dispatchAndEncode(
        requestId: JsonElement,
        request: McpInputRequest,
        trackedElicitationId: String?,
    ): JsonObject = try {
        val response = validatingHandler.handleInputRequired(request)
        if (response.action != McpInteractionAction.ACCEPT && trackedElicitationId != null) {
            completionTracker.cancel(trackedElicitationId, "User chose ${response.action.wireValue}.")
        }
        encodeSuccessResponse(requestId, request.mode, response)
    } catch (validation: McpElicitationValidationException) {
        trackedElicitationId?.let { completionTracker.cancel(it, validation.message) }
        encodeErrorResponse(
            requestId = requestId,
            code = JSON_RPC_INVALID_PARAMS,
            message = validation.message ?: "Elicitation validation failed.",
            data = McpValidationResult.Invalid(validation.errors).toJsonArray(),
        )
    } catch (cancelled: CancellationException) {
        trackedElicitationId?.let { completionTracker.cancel(it, "Elicitation coroutine cancelled.") }
        throw cancelled
    }

    companion object {
        const val JSON_RPC_INVALID_PARAMS = -32602

        /** Encodes a canonical Legacy `elicitation/create` JSON-RPC 2.0 success envelope. */
        fun encodeSuccessResponse(
            requestId: JsonElement,
            mode: McpInputMode,
            response: McpInteractionResponse,
        ): JsonObject = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            put("result", McpMrtrElicitationSession.buildCanonicalInputResponse(mode, response))
        }

        /** Encodes a JSON-RPC 2.0 error envelope (for example `-32602` on malformed server params). */
        fun encodeErrorResponse(
            requestId: JsonElement,
            code: Int,
            message: String,
            data: JsonElement? = null,
        ): JsonObject = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            put(
                "error",
                buildJsonObject {
                    put("code", code)
                    put("message", message)
                    data?.let { put("data", it) }
                },
            )
        }
    }
}

private data class OptionalString(val value: String?)

private fun parseMode(obj: JsonObject): McpInputMode? {
    val raw = obj["mode"] ?: return McpInputMode.FORM
    if (raw is JsonNull) return McpInputMode.FORM
    val str = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return when (str.lowercase()) {
        "form" -> McpInputMode.FORM
        "url" -> McpInputMode.URL
        else -> null
    }
}

private fun parseOptionalElicitationId(obj: JsonObject): OptionalString? {
    val raw = obj["elicitationId"] ?: return OptionalString(null)
    if (raw is JsonNull) return OptionalString(null)
    val str = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank) ?: return null
    return OptionalString(str)
}
