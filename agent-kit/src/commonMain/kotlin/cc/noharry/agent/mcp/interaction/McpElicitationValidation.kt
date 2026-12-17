package cc.noharry.agent.mcp.interaction

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Machine-readable validation error codes for MCP elicitation schemas, form values, and URLs. */
object McpValidationErrorCodes {
    const val INVALID_SCHEMA = "invalid_schema"
    const val SCHEMA_DEPTH_EXCEEDED = "schema_depth_exceeded"
    const val SCHEMA_SIZE_EXCEEDED = "schema_size_exceeded"
    const val UNSUPPORTED_SCHEMA_KEYWORD = "unsupported_schema_keyword"
    const val UNSUPPORTED_PROPERTY_TYPE = "unsupported_property_type"
    const val REQUIRED_FIELD_MISSING = "required_field_missing"
    const val NULL_VALUE_NOT_ALLOWED = "null_value_not_allowed"
    const val ADDITIONAL_PROPERTY_NOT_ALLOWED = "additional_property_not_allowed"
    const val TYPE_MISMATCH = "type_mismatch"
    const val MIN_LENGTH_VIOLATION = "min_length_violation"
    const val MAX_LENGTH_VIOLATION = "max_length_violation"
    const val ENUM_MISMATCH = "enum_mismatch"
    const val ONE_OF_MISMATCH = "one_of_mismatch"
    const val INVALID_FORMAT = "invalid_format"
    const val NON_INTEGER_NUMBER = "non_integer_number"
    const val NON_FINITE_NUMBER = "non_finite_number"
    const val MINIMUM_VIOLATION = "minimum_violation"
    const val MAXIMUM_VIOLATION = "maximum_violation"
    const val MIN_ITEMS_VIOLATION = "min_items_violation"
    const val MAX_ITEMS_VIOLATION = "max_items_violation"
    const val DUPLICATE_ITEMS = "duplicate_items"
    const val REQUIRED_CONTENT_MISSING = "required_content_missing"
    const val INVALID_URL = "invalid_url"
    const val DISALLOWED_URL_SCHEME = "disallowed_url_scheme"
    const val URL_USERINFO_NOT_ALLOWED = "url_userinfo_not_allowed"
    const val DISALLOWED_URL_HOST = "disallowed_url_host"
    const val URL_CALLBACK_MISMATCH = "url_callback_mismatch"
}

/** Single structured validation failure with exact JSON path and machine-readable [code]. */
data class McpFieldValidationError(
    val path: String,
    val code: String,
    val message: String,
) {
    /** Encodes this error as a JSON object suitable for diagnostics or re-prompt metadata. */
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("path", path)
        put("code", code)
        put("message", message)
    }
}

/** Result of validating an MCP elicitation schema, form content, or out-of-band URL. */
sealed interface McpValidationResult {
    val isValid: Boolean

    data object Valid : McpValidationResult {
        override val isValid: Boolean = true
    }

    data class Invalid(
        val errors: List<McpFieldValidationError>,
    ) : McpValidationResult {
        init {
            require(errors.isNotEmpty()) { "Invalid validation result must contain at least one error." }
        }

        override val isValid: Boolean = false

        fun toJsonArray(): JsonArray = buildJsonArray {
            errors.forEach { add(it.toJsonObject()) }
        }
    }

    companion object {
        fun fromErrors(errors: List<McpFieldValidationError>): McpValidationResult =
            if (errors.isEmpty()) Valid else Invalid(errors.toList())
    }
}

/** Phase at which elicitation validation failed. */
enum class McpValidationPhase {
    REQUEST,
    RESPONSE,
}

/**
 * Thrown by [ValidatingMcpInteractionHandler] when strict fail-fast validation rejects an incoming
 * server elicitation request or a host/user form response.
 */
class McpElicitationValidationException(
    val errors: List<McpFieldValidationError>,
    val phase: McpValidationPhase,
    message: String = buildValidationMessage(phase, errors),
) : IllegalArgumentException(message)

internal fun buildValidationMessage(phase: McpValidationPhase, errors: List<McpFieldValidationError>): String {
    val summary = errors.joinToString("; ") { "${it.path} [${it.code}]: ${it.message}" }
    return "MCP elicitation ${phase.name.lowercase()} validation failed: $summary"
}

internal fun fieldPath(parent: String, propertyName: String): String =
    if (isSimplePropertyName(propertyName)) {
        "$parent.$propertyName"
    } else {
        "$parent['${propertyName.replace("'", "\\'")}']"
    }

internal fun indexPath(parent: String, index: Int): String = "$parent[$index]"

private fun isSimplePropertyName(name: String): Boolean {
    if (name.isEmpty()) return false
    for (i in name.indices) {
        val ch = name[i]
        val ok = ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch == '$' || (i > 0 && (ch in '0'..'9' || ch == '-'))
        if (!ok) return false
    }
    return true
}
