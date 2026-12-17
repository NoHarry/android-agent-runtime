package cc.noharry.agent.kit.coding

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.floor

/** Field-level recovery hint returned when tool arguments fail schema validation. */
@ExperimentalAgentRuntimeApi
data class SchemaFieldHint(
    val path: String,
    val expectedType: String,
    val actualSummary: String,
    val suggestion: String,
)

/** Result of validating and losslessly coercing tool call JSON arguments against a JSON Schema. */
@ExperimentalAgentRuntimeApi
sealed interface ToolSchemaCheckResult {
    @ExperimentalAgentRuntimeApi
    data class Valid(
        val coercedArgumentsJson: String,
        val coercionsApplied: List<String> = emptyList(),
    ) : ToolSchemaCheckResult

    @ExperimentalAgentRuntimeApi
    data class Invalid(
        val code: String = "SCHEMA_VALIDATION_FAILED",
        val hints: List<SchemaFieldHint>,
        val summary: String,
    ) : ToolSchemaCheckResult
}

/**
 * Pure-KMP tool argument schema validator with lossless primitive coercion (`"42"` -> `42`, `"true"` -> `true`,
 * exact whole-number double `42.0` -> `42`) and actionable field-level recovery hints.
 */
@ExperimentalAgentRuntimeApi
object ToolSchemaHints {
    fun validateAndCoerce(schemaJson: String, argumentsJson: String): ToolSchemaCheckResult {
        val schema = parseJsonObject(schemaJson)
            ?: return ToolSchemaCheckResult.Valid(argumentsJson)
        val argsElement = runCatching { Json.parseToJsonElement(argumentsJson) }.getOrNull()
            ?: return invalid(
                listOf(SchemaFieldHint("$", "object", "invalid JSON", "Provide a valid JSON object matching the tool schema.")),
            )
        if (argsElement !is JsonObject) {
            return invalid(
                listOf(SchemaFieldHint("$", "object", describeActual(argsElement), "Wrap tool arguments in a JSON object `{...}`.")),
            )
        }
        val hints = mutableListOf<SchemaFieldHint>()
        val coercions = mutableListOf<String>()
        val coerced = validateObject(schema, argsElement, "$", hints, coercions)
        return if (hints.isEmpty()) {
            ToolSchemaCheckResult.Valid(coerced.toString(), coercions)
        } else {
            invalid(hints)
        }
    }

    private fun validateObject(
        schema: JsonObject,
        obj: JsonObject,
        path: String,
        hints: MutableList<SchemaFieldHint>,
        coercions: MutableList<String>,
    ): JsonObject {
        val properties = schema["properties"] as? JsonObject
        val required = (schema["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        for (req in required) {
            if (req !in obj) {
                val propSchema = properties?.get(req) as? JsonObject
                val expected = expectedTypes(propSchema).joinToString("|").ifBlank { "value" }
                hints += SchemaFieldHint(
                    path = "$path.$req",
                    expectedType = expected,
                    actualSummary = "missing",
                    suggestion = "Include required field '$req' ($expected).",
                )
            }
        }
        val allowAdditional = (schema["additionalProperties"] as? JsonPrimitive)?.booleanOrNull != false
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, value) in obj) {
            val propSchema = properties?.get(key) as? JsonObject
            if (propSchema == null) {
                if (!allowAdditional && properties != null) {
                    val closest = findClosestKey(key, properties.keys)
                    val suggestion = if (closest != null) {
                        "Remove unknown field '$key'; did you mean '$closest'?"
                    } else {
                        "Remove unknown field '$key'. Allowed keys: ${properties.keys.sorted().joinToString(", ")}."
                    }
                    hints += SchemaFieldHint("$path.$key", "known property", "unknown key '$key'", suggestion)
                } else {
                    out[key] = value
                }
            } else {
                out[key] = validateValue(propSchema, value, "$path.$key", hints, coercions)
            }
        }
        return JsonObject(out)
    }

    private fun validateValue(
        schema: JsonObject,
        value: JsonElement,
        path: String,
        hints: MutableList<SchemaFieldHint>,
        coercions: MutableList<String>,
    ): JsonElement {
        val allowedTypes = expectedTypes(schema)
        if (value is JsonNull) {
            if ("null" !in allowedTypes && allowedTypes.isNotEmpty()) {
                hints += SchemaFieldHint(path, allowedTypes.joinToString("|"), "null", "Provide a non-null ${allowedTypes.joinToString("/")} value for $path.")
            }
            return value
        }
        val coerced = coerceIfLossless(allowedTypes, value, path, coercions)
        val matched = allowedTypes.isEmpty() || allowedTypes.any { matchesType(it, coerced) }
        if (!matched) {
            hints += SchemaFieldHint(
                path = path,
                expectedType = allowedTypes.joinToString("|"),
                actualSummary = describeActual(value),
                suggestion = typeHint(path, allowedTypes, value),
            )
            return value
        }
        checkEnum(schema, coerced, path, hints)
        return when {
            coerced is JsonObject && "object" in allowedTypes -> validateObject(schema, coerced, path, hints, coercions)
            coerced is JsonArray && "array" in allowedTypes -> validateArray(schema, coerced, path, hints, coercions)
            else -> coerced
        }
    }

    private fun validateArray(
        schema: JsonObject,
        arr: JsonArray,
        path: String,
        hints: MutableList<SchemaFieldHint>,
        coercions: MutableList<String>,
    ): JsonArray {
        val itemSchema = schema["items"] as? JsonObject ?: return arr
        return JsonArray(arr.mapIndexed { idx, el -> validateValue(itemSchema, el, "$path[$idx]", hints, coercions) })
    }

    private fun coerceIfLossless(
        allowedTypes: List<String>,
        value: JsonElement,
        path: String,
        coercions: MutableList<String>,
    ): JsonElement {
        if (value !is JsonPrimitive) return value
        if (allowedTypes.any { matchesType(it, value) }) return value
        if ("integer" in allowedTypes) {
            val coercedInt = coerceToInteger(value)
            if (coercedInt != null) {
                coercions += "$path: coerced ${describeActual(value)} -> $coercedInt"
                return JsonPrimitive(coercedInt)
            }
        }
        if ("number" in allowedTypes && value.isString) {
            val trimmed = value.content.trim()
            val d = trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }
            if (d != null && NUMBER_REGEX.matches(trimmed)) {
                coercions += "$path: coerced string '$trimmed' -> $d"
                return JsonPrimitive(d)
            }
        }
        if ("boolean" in allowedTypes && value.isString) {
            when (value.content.trim().lowercase()) {
                "true" -> { coercions += "$path: coerced string -> true"; return JsonPrimitive(true) }
                "false" -> { coercions += "$path: coerced string -> false"; return JsonPrimitive(false) }
            }
        }
        return value
    }

    private fun coerceToInteger(value: JsonPrimitive): Long? {
        if (value.isString) {
            val trimmed = value.content.trim()
            return if (INTEGER_REGEX.matches(trimmed)) trimmed.toLongOrNull() else null
        }
        val d = value.doubleOrNull ?: return null
        if (!d.isFinite() || floor(d) != d) return null
        if (d < -MAX_SAFE_DOUBLE_INTEGER || d > MAX_SAFE_DOUBLE_INTEGER) return null
        return d.toLong()
    }

    private fun checkEnum(schema: JsonObject, value: JsonElement, path: String, hints: MutableList<SchemaFieldHint>) {
        val enumArr = schema["enum"] as? JsonArray ?: return
        if (value !in enumArr) {
            val allowed = enumArr.joinToString(", ") { it.toString() }
            hints += SchemaFieldHint(path, "enum[$allowed]", value.toString(), "Use one of the allowed values for $path: $allowed.")
        }
    }

    private fun expectedTypes(schema: JsonObject?): List<String> {
        val raw = schema?.get("type") ?: return emptyList()
        return when (raw) {
            is JsonPrimitive -> listOfNotNull(raw.contentOrNull)
            is JsonArray -> raw.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> emptyList()
        }
    }

    private fun matchesType(type: String, value: JsonElement): Boolean = when (type) {
        "object" -> value is JsonObject
        "array" -> value is JsonArray
        "string" -> value is JsonPrimitive && value.isString
        "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
        "integer" -> value is JsonPrimitive && !value.isString && value.longOrNull != null
        "number" -> value is JsonPrimitive && !value.isString && value.doubleOrNull?.isFinite() == true
        "null" -> value is JsonNull
        else -> true
    }

    private fun describeActual(value: JsonElement): String = when {
        value is JsonNull -> "null"
        value is JsonObject -> "object"
        value is JsonArray -> "array(${value.size})"
        value is JsonPrimitive && value.isString -> "string(\"${value.content.take(24)}\")"
        value is JsonPrimitive && value.booleanOrNull != null -> "boolean(${value.booleanOrNull})"
        value is JsonPrimitive && value.longOrNull != null -> "integer(${value.longOrNull})"
        value is JsonPrimitive && value.doubleOrNull != null -> "number(${value.doubleOrNull})"
        else -> value.toString().take(24)
    }

    private fun typeHint(path: String, expected: List<String>, actual: JsonElement): String = when {
        "boolean" in expected -> "Pass a JSON boolean (`true` or `false`) for $path instead of ${describeActual(actual)}."
        "integer" in expected -> "Pass an exact integer (no decimals/units) for $path instead of ${describeActual(actual)}."
        "array" in expected -> "Pass a JSON array `[...]` for $path instead of ${describeActual(actual)}."
        else -> "Expected ${expected.joinToString("|")} for $path, got ${describeActual(actual)}."
    }

    private fun findClosestKey(target: String, candidates: Set<String>): String? {
        val low = target.lowercase().replace("_", "").replace("-", "")
        return candidates.firstOrNull { it.lowercase().replace("_", "").replace("-", "") == low }
            ?: candidates.minByOrNull { levenshtein(target.lowercase(), it.lowercase()) }
                ?.takeIf { levenshtein(target.lowercase(), it.lowercase()) <= 2 }
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
    }

    private fun invalid(hints: List<SchemaFieldHint>): ToolSchemaCheckResult.Invalid =
        ToolSchemaCheckResult.Invalid(
            hints = hints,
            summary = hints.joinToString(" | ") { "${it.path}: ${it.suggestion}" },
        )

    private fun parseJsonObject(raw: String): JsonObject? =
        runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private const val MAX_SAFE_DOUBLE_INTEGER: Double = 9_007_199_254_740_992.0
    private val INTEGER_REGEX = Regex("""^[+-]?\d+$""")
    private val NUMBER_REGEX = Regex("""^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$""")
}
