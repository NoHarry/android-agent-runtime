package cc.noharry.agent.mcp.interaction

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Action taken by [ValidatingMcpInteractionHandler] when validation fails and retries are exhausted. */
enum class McpValidationFailureBehavior {
    /** Throw [McpElicitationValidationException] immediately without transmitting invalid data. */
    THROW,

    /** Return [McpInteractionResponse.cancel] so the caller cancels the elicitation safely. */
    CANCEL,

    /** Return [McpInteractionResponse.decline] so the caller declines the elicitation safely. */
    DECLINE,
}

/**
 * Validating decorator around any host [McpInteractionHandler].
 *
 * Automatically enforces:
 * - Incoming `requestedSchema` safety validation (`FORM` mode) before presenting the form to the user
 * - Incoming target `url` safety validation (`URL` mode) via [urlPolicy] before presenting or opening URLs
 * - Outgoing form `content` validation against `requestedSchema` on [McpInteractionAction.ACCEPT]
 * - Optional bounded re-prompting ([maxReprompts]) when the user submits invalid form input
 * - Wire sanitization stripping `content` on `DECLINE`, `CANCEL`, and `URL`-mode `ACCEPT` responses
 */
class ValidatingMcpInteractionHandler(
    private val delegate: McpInteractionHandler,
    private val schemaValidator: McpElicitationSchemaValidator = McpElicitationSchemaValidator(),
    private val urlPolicy: McpElicitationUrlPolicy = McpElicitationUrlPolicy(),
    private val maxReprompts: Int = 0,
    private val requireFormSchema: Boolean = false,
    private val failureBehavior: McpValidationFailureBehavior = McpValidationFailureBehavior.THROW,
    private val onValidationFailed: (suspend (McpInputRequest, List<McpFieldValidationError>, Int) -> Unit)? = null,
    private val repromptBuilder: (McpInputRequest, List<McpFieldValidationError>, Int) -> McpInputRequest = ::defaultRepromptRequest,
) : McpInteractionHandler {
    init {
        require(maxReprompts >= 0) { "maxReprompts must be non-negative: $maxReprompts" }
    }

    override val supportsFormElicitation: Boolean
        get() = delegate.supportsFormElicitation

    override val supportsUrlElicitation: Boolean
        get() = delegate.supportsUrlElicitation

    override suspend fun handleInputRequired(request: McpInputRequest): McpInteractionResponse {
        val requestValidation = validateIncomingRequest(request)
        if (requestValidation is McpValidationResult.Invalid) {
            onValidationFailed?.invoke(request, requestValidation.errors, 0)
            return onValidationFailure(McpValidationPhase.REQUEST, requestValidation.errors)
        }
        var currentRequest = request
        var attempt = 0
        while (true) {
            val response = delegate.handleInputRequired(currentRequest)
            val sanitized = sanitizeResponse(request.mode, response)
            val responseValidation = validateOutgoingResponse(request, sanitized)
            if (responseValidation is McpValidationResult.Valid) return sanitized
            val errors = (responseValidation as McpValidationResult.Invalid).errors
            onValidationFailed?.invoke(currentRequest, errors, attempt)
            if (attempt >= maxReprompts) {
                return onValidationFailure(McpValidationPhase.RESPONSE, errors)
            }
            attempt++
            currentRequest = repromptBuilder(request, errors, attempt)
        }
    }

    /** Validates an incoming [McpInputRequest] before it is presented to the host/user. */
    fun validateIncomingRequest(request: McpInputRequest): McpValidationResult = when (request.mode) {
        McpInputMode.URL -> urlPolicy.validateRequest(request)
        McpInputMode.FORM -> {
            val schema = request.requestedSchema
            when {
                schema != null -> schemaValidator.validateSchema(schema)
                requireFormSchema -> McpValidationResult.Invalid(
                    listOf(
                        McpFieldValidationError(
                            path = "$.requestedSchema",
                            code = McpValidationErrorCodes.INVALID_SCHEMA,
                            message = "Form-mode elicitation request is missing requestedSchema.",
                        ),
                    ),
                )
                else -> McpValidationResult.Valid
            }
        }
    }

    /** Validates a host/user [response] for [request] before transmission. */
    fun validateOutgoingResponse(
        request: McpInputRequest,
        response: McpInteractionResponse,
    ): McpValidationResult {
        if (response.action != McpInteractionAction.ACCEPT) return McpValidationResult.Valid
        if (request.mode == McpInputMode.URL) return urlPolicy.validateRequest(request)
        val schema = request.requestedSchema ?: return McpValidationResult.Valid
        val content = response.content ?: return McpValidationResult.Invalid(
            listOf(
                McpFieldValidationError(
                    path = "$",
                    code = McpValidationErrorCodes.REQUIRED_CONTENT_MISSING,
                    message = "Accepted form-mode elicitation response must include a content object.",
                ),
            ),
        )
        return schemaValidator.validateContent(content, schema)
    }

    private fun sanitizeResponse(mode: McpInputMode, response: McpInteractionResponse): McpInteractionResponse =
        if (response.action != McpInteractionAction.ACCEPT || mode == McpInputMode.URL) {
            if (response.content != null) response.copy(content = null) else response
        } else {
            response
        }

    private fun onValidationFailure(
        phase: McpValidationPhase,
        errors: List<McpFieldValidationError>,
    ): McpInteractionResponse = when (failureBehavior) {
        McpValidationFailureBehavior.THROW -> throw McpElicitationValidationException(errors, phase)
        McpValidationFailureBehavior.CANCEL -> McpInteractionResponse.cancel()
        McpValidationFailureBehavior.DECLINE -> McpInteractionResponse.decline()
    }

    companion object {
        const val RAW_VALIDATION_ERRORS_KEY = "_validationErrors"
        const val RAW_VALIDATION_ATTEMPT_KEY = "_validationAttempt"
    }
}

private fun defaultRepromptRequest(
    original: McpInputRequest,
    errors: List<McpFieldValidationError>,
    attempt: Int,
): McpInputRequest {
    val enrichedRaw = buildJsonObject {
        original.raw.forEach { (k, v) -> put(k, v) }
        put(ValidatingMcpInteractionHandler.RAW_VALIDATION_ERRORS_KEY, McpValidationResult.Invalid(errors).toJsonArray())
        put(ValidatingMcpInteractionHandler.RAW_VALIDATION_ATTEMPT_KEY, attempt)
    }
    return original.copy(raw = enrichedRaw)
}
