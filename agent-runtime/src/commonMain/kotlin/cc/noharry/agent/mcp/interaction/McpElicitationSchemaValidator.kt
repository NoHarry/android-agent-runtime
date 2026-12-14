package cc.noharry.agent.mcp.interaction

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Safety bounds and defaults for [McpElicitationSchemaValidator]. */
data class McpElicitationSchemaConfig(
    val maxSchemaDepth: Int = DEFAULT_MAX_SCHEMA_DEPTH,
    val maxSchemaNodes: Int = DEFAULT_MAX_SCHEMA_NODES,
    val maxProperties: Int = DEFAULT_MAX_PROPERTIES,
    val rejectUnknownPropertiesByDefault: Boolean = false,
) {
    init {
        require(maxSchemaDepth >= 3) { "maxSchemaDepth must be at least 3: $maxSchemaDepth" }
        require(maxSchemaNodes >= 16) { "maxSchemaNodes must be at least 16: $maxSchemaNodes" }
        require(maxProperties >= 1) { "maxProperties must be positive: $maxProperties" }
    }

    companion object {
        const val DEFAULT_MAX_SCHEMA_DEPTH = 6
        const val DEFAULT_MAX_SCHEMA_NODES = 1024
        const val DEFAULT_MAX_PROPERTIES = 128
    }
}

/**
 * Strict pure-Kotlin validator for MCP elicitation JSON schemas and form response content.
 *
 * Enforces MCP's flat/shallow elicitation schema subset before presenting prompts to users and
 * validates form response values before transmitting them over the wire.
 */
class McpElicitationSchemaValidator(
    private val config: McpElicitationSchemaConfig = McpElicitationSchemaConfig(),
) {
    /** Validates that [requestedSchema] conforms to MCP's safe flat elicitation JSON Schema subset. */
    fun validateSchema(requestedSchema: JsonObject): McpValidationResult {
        val errors = mutableListOf<McpFieldValidationError>()
        checkSchemaBounds(requestedSchema, errors)
        if (errors.isNotEmpty()) return McpValidationResult.Invalid(errors)
        checkUnsupportedKeywords("$", requestedSchema, UNSUPPORTED_ROOT_KEYWORDS, errors)
        validateRootType(requestedSchema, errors)
        validateRootAdditionalProperties(requestedSchema, errors)
        validateRootRequired(requestedSchema, errors)
        validateRootProperties(requestedSchema, errors)
        return McpValidationResult.fromErrors(errors)
    }

    /**
     * Validates form [content] against [requestedSchema].
     * First validates [requestedSchema] itself so unsafe or malformed schemas fail cleanly.
     */
    fun validateContent(content: JsonObject, requestedSchema: JsonObject): McpValidationResult {
        val schemaCheck = validateSchema(requestedSchema)
        if (schemaCheck is McpValidationResult.Invalid) return schemaCheck
        val errors = mutableListOf<McpFieldValidationError>()
        val properties = requestedSchema["properties"] as JsonObject
        val requiredKeys = extractRequiredKeys(requestedSchema)
        checkRequiredFields(content, requiredKeys, errors)
        checkAdditionalProperties(content, properties, requestedSchema, errors)
        for ((key, value) in content) {
            val propSchema = properties[key] as? JsonObject ?: continue
            val path = fieldPath("$", key)
            if (value is JsonNull) {
                if (key !in requiredKeys) {
                    errors += McpFieldValidationError(path, McpValidationErrorCodes.NULL_VALUE_NOT_ALLOWED, "Field '$key' must not be null.")
                }
                continue
            }
            validateValue(path, value, propSchema, errors)
        }
        return McpValidationResult.fromErrors(errors)
    }

    private fun checkSchemaBounds(root: JsonObject, errors: MutableList<McpFieldValidationError>) {
        val stack = ArrayDeque<Triple<String, JsonElement, Int>>()
        stack.addLast(Triple("$", root, 0))
        var visited = 0
        while (stack.isNotEmpty()) {
            val (path, element, depth) = stack.removeLast()
            visited++
            if (visited > config.maxSchemaNodes) {
                errors += McpFieldValidationError(path, McpValidationErrorCodes.SCHEMA_SIZE_EXCEEDED, "Schema exceeds maximum node count of ${config.maxSchemaNodes}.")
                return
            }
            if (depth > config.maxSchemaDepth) {
                errors += McpFieldValidationError(path, McpValidationErrorCodes.SCHEMA_DEPTH_EXCEEDED, "Schema nesting depth exceeds limit of ${config.maxSchemaDepth}.")
                return
            }
            when (element) {
                is JsonObject -> element.entries.forEach { (k, v) -> stack.addLast(Triple(fieldPath(path, k), v, depth + 1)) }
                is JsonArray -> element.forEachIndexed { i, v -> stack.addLast(Triple(indexPath(path, i), v, depth + 1)) }
                else -> Unit
            }
        }
    }

    private fun validateRootType(schema: JsonObject, errors: MutableList<McpFieldValidationError>) {
        val typeValue = schema.strictString("type")
        if (typeValue != "object") {
            errors += McpFieldValidationError("$.type", McpValidationErrorCodes.INVALID_SCHEMA, "Top-level elicitation schema must have type=\"object\".")
        }
    }

    private fun validateRootAdditionalProperties(schema: JsonObject, errors: MutableList<McpFieldValidationError>) {
        val raw = schema["additionalProperties"] ?: return
        if (raw !is JsonPrimitive || raw.strictBooleanOrNull() == null) {
            errors += McpFieldValidationError(
                "$.additionalProperties",
                McpValidationErrorCodes.INVALID_SCHEMA,
                "additionalProperties must be a boolean in MCP elicitation schemas.",
            )
        }
    }

    private fun validateRootRequired(schema: JsonObject, errors: MutableList<McpFieldValidationError>) {
        val raw = schema["required"] ?: return
        val array = raw as? JsonArray
        if (array == null) {
            errors += McpFieldValidationError("$.required", McpValidationErrorCodes.INVALID_SCHEMA, "required must be an array of field names.")
            return
        }
        array.forEachIndexed { index, item ->
            val name = (item as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (name.isNullOrBlank()) {
                errors += McpFieldValidationError(
                    indexPath("$.required", index),
                    McpValidationErrorCodes.INVALID_SCHEMA,
                    "required entries must be non-blank strings.",
                )
            }
        }
    }

    private fun validateRootProperties(schema: JsonObject, errors: MutableList<McpFieldValidationError>) {
        val raw = schema["properties"]
        val properties = raw as? JsonObject
        if (properties == null) {
            errors += McpFieldValidationError("$.properties", McpValidationErrorCodes.INVALID_SCHEMA, "Top-level elicitation schema must declare a properties object.")
            return
        }
        if (properties.size > config.maxProperties) {
            errors += McpFieldValidationError(
                "$.properties",
                McpValidationErrorCodes.SCHEMA_SIZE_EXCEEDED,
                "Schema declares ${properties.size} properties, exceeding limit of ${config.maxProperties}.",
            )
            return
        }
        for ((name, propElement) in properties) {
            validatePropertySchema(fieldPath("$.properties", name), propElement, errors)
        }
    }

    private fun validatePropertySchema(path: String, element: JsonElement, errors: MutableList<McpFieldValidationError>) {
        val prop = element as? JsonObject
        if (prop == null) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.INVALID_SCHEMA, "Property schema must be a JSON object.")
            return
        }
        checkUnsupportedKeywords(path, prop, UNSUPPORTED_PROPERTY_KEYWORDS, errors)
        val type = prop.strictString("type")
        if (type == null) {
            errors += McpFieldValidationError(fieldPath(path, "type"), McpValidationErrorCodes.INVALID_SCHEMA, "Property schema must specify a string type.")
            return
        }
        when (type) {
            "string" -> validateStringSchema(path, prop, errors)
            "integer", "number" -> validateNumericSchema(path, prop, errors)
            "boolean" -> validateBooleanSchema(path, prop, errors)
            "array" -> validateArraySchema(path, prop, errors)
            else -> errors += McpFieldValidationError(
                fieldPath(path, "type"),
                McpValidationErrorCodes.UNSUPPORTED_PROPERTY_TYPE,
                "Unsupported elicitation property type '$type'.",
            )
        }
    }

    private fun validateStringSchema(path: String, prop: JsonObject, errors: MutableList<McpFieldValidationError>) {
        checkUnsupportedKeywords(path, prop, setOf("items", "anyOf", "minimum", "maximum"), errors)
        val minLen = validateNonNegativeIntConstraint(path, prop, "minLength", errors)
        val maxLen = validateNonNegativeIntConstraint(path, prop, "maxLength", errors)
        if (minLen != null && maxLen != null && minLen > maxLen) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.INVALID_SCHEMA, "minLength ($minLen) must not exceed maxLength ($maxLen).")
        }
        prop["enum"]?.let { validateStringEnumList(fieldPath(path, "enum"), it, errors) }
        prop["oneOf"]?.let { validateConstTitleOptions(fieldPath(path, "oneOf"), it, errors) }
        prop["format"]?.let { formatEl ->
            if ((formatEl as? JsonPrimitive)?.isString != true || formatEl.content.isBlank()) {
                errors += McpFieldValidationError(fieldPath(path, "format"), McpValidationErrorCodes.INVALID_SCHEMA, "format must be a non-blank string.")
            }
        }
    }

    private fun validateNumericSchema(path: String, prop: JsonObject, errors: MutableList<McpFieldValidationError>) {
        checkUnsupportedKeywords(path, prop, setOf("items", "oneOf", "anyOf", "minLength", "maxLength"), errors)
        val min = validateFiniteNumberConstraint(path, prop, "minimum", errors)
        val max = validateFiniteNumberConstraint(path, prop, "maximum", errors)
        if (min != null && max != null && compareNumberToBound(min, max) > 0) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.INVALID_SCHEMA, "minimum must not exceed maximum.")
        }
    }

    private fun validateBooleanSchema(path: String, prop: JsonObject, errors: MutableList<McpFieldValidationError>) {
        checkUnsupportedKeywords(path, prop, setOf("items", "oneOf", "anyOf", "enum", "minimum", "maximum", "minLength", "maxLength"), errors)
    }

    private fun validateArraySchema(path: String, prop: JsonObject, errors: MutableList<McpFieldValidationError>) {
        checkUnsupportedKeywords(path, prop, setOf("oneOf", "anyOf", "minimum", "maximum", "minLength", "maxLength"), errors)
        val minItems = validateNonNegativeIntConstraint(path, prop, "minItems", errors)
        val maxItems = validateNonNegativeIntConstraint(path, prop, "maxItems", errors)
        if (minItems != null && maxItems != null && minItems > maxItems) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.INVALID_SCHEMA, "minItems ($minItems) must not exceed maxItems ($maxItems).")
        }
        prop["uniqueItems"]?.let { uniqueEl ->
            if (uniqueEl !is JsonPrimitive || uniqueEl.strictBooleanOrNull() == null) {
                errors += McpFieldValidationError(fieldPath(path, "uniqueItems"), McpValidationErrorCodes.INVALID_SCHEMA, "uniqueItems must be a boolean.")
            }
        }
        val items = prop["items"] as? JsonObject
        if (items == null) {
            errors += McpFieldValidationError(fieldPath(path, "items"), McpValidationErrorCodes.INVALID_SCHEMA, "Array property must define an items schema object.")
            return
        }
        validateArrayItemsSchema(fieldPath(path, "items"), items, errors)
    }

    private fun validateArrayItemsSchema(path: String, items: JsonObject, errors: MutableList<McpFieldValidationError>) {
        checkUnsupportedKeywords(path, items, UNSUPPORTED_PROPERTY_KEYWORDS + "items", errors)
        val hasChoice = items.containsKey("anyOf") || items.containsKey("oneOf") || items.containsKey("enum")
        val type = items.strictString("type")
        if (type != null && type != "string") {
            errors += McpFieldValidationError(
                fieldPath(path, "type"),
                McpValidationErrorCodes.UNSUPPORTED_PROPERTY_TYPE,
                "Array items in MCP elicitation must be string or const-option enums, not '$type'.",
            )
            return
        }
        if (type == null && !hasChoice) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.INVALID_SCHEMA, "Array items must specify type=\"string\" or enum/oneOf/anyOf options.")
            return
        }
        items["enum"]?.let { validateStringEnumList(fieldPath(path, "enum"), it, errors) }
        items["oneOf"]?.let { validateConstTitleOptions(fieldPath(path, "oneOf"), it, errors) }
        items["anyOf"]?.let { validateConstTitleOptions(fieldPath(path, "anyOf"), it, errors) }
        items["format"]?.let { formatEl ->
            if ((formatEl as? JsonPrimitive)?.isString != true || formatEl.content.isBlank()) {
                errors += McpFieldValidationError(fieldPath(path, "format"), McpValidationErrorCodes.INVALID_SCHEMA, "items format must be a non-blank string.")
            }
        }
        val minLen = validateNonNegativeIntConstraint(path, items, "minLength", errors)
        val maxLen = validateNonNegativeIntConstraint(path, items, "maxLength", errors)
        if (minLen != null && maxLen != null && minLen > maxLen) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.INVALID_SCHEMA, "items minLength ($minLen) must not exceed maxLength ($maxLen).")
        }
    }

    private fun validateStringEnumList(path: String, element: JsonElement, errors: MutableList<McpFieldValidationError>) {
        val array = element as? JsonArray
        if (array == null || array.isEmpty()) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.INVALID_SCHEMA, "enum must be a non-empty array of strings.")
            return
        }
        array.forEachIndexed { idx, item ->
            if ((item as? JsonPrimitive)?.isString != true) {
                errors += McpFieldValidationError(indexPath(path, idx), McpValidationErrorCodes.INVALID_SCHEMA, "enum items must be strings.")
            }
        }
    }

    private fun validateConstTitleOptions(path: String, element: JsonElement, errors: MutableList<McpFieldValidationError>) {
        val array = element as? JsonArray
        if (array == null || array.isEmpty()) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.INVALID_SCHEMA, "Choice options must be a non-empty array.")
            return
        }
        array.forEachIndexed { idx, item ->
            val optPath = indexPath(path, idx)
            val obj = item as? JsonObject
            if (obj == null) {
                errors += McpFieldValidationError(optPath, McpValidationErrorCodes.INVALID_SCHEMA, "Choice option must be an object with string const.")
                return@forEachIndexed
            }
            checkUnsupportedKeywords(optPath, obj, UNSUPPORTED_PROPERTY_KEYWORDS + setOf("oneOf", "anyOf", "items"), errors)
            if (obj.strictString("const") == null) {
                errors += McpFieldValidationError(fieldPath(optPath, "const"), McpValidationErrorCodes.INVALID_SCHEMA, "Choice option must declare a string const value.")
            }
            obj["title"]?.let { titleEl ->
                if ((titleEl as? JsonPrimitive)?.isString != true) {
                    errors += McpFieldValidationError(fieldPath(optPath, "title"), McpValidationErrorCodes.INVALID_SCHEMA, "Choice option title must be a string.")
                }
            }
        }
    }

    private fun checkRequiredFields(
        content: JsonObject,
        requiredKeys: Set<String>,
        errors: MutableList<McpFieldValidationError>,
    ) {
        for (key in requiredKeys) {
            val path = fieldPath("$", key)
            val value = content[key]
            when {
                value == null -> errors += McpFieldValidationError(path, McpValidationErrorCodes.REQUIRED_FIELD_MISSING, "Required field '$key' is missing.")
                value is JsonNull -> errors += McpFieldValidationError(path, McpValidationErrorCodes.NULL_VALUE_NOT_ALLOWED, "Required field '$key' must not be null.")
            }
        }
    }

    private fun checkAdditionalProperties(
        content: JsonObject,
        properties: JsonObject,
        schema: JsonObject,
        errors: MutableList<McpFieldValidationError>,
    ) {
        val allowAdditional = schema.strictBoolean("additionalProperties") ?: !config.rejectUnknownPropertiesByDefault
        if (allowAdditional) return
        for (key in content.keys) {
            if (key !in properties) {
                errors += McpFieldValidationError(
                    fieldPath("$", key),
                    McpValidationErrorCodes.ADDITIONAL_PROPERTY_NOT_ALLOWED,
                    "Additional property '$key' is not allowed.",
                )
            }
        }
    }

    private fun validateValue(
        path: String,
        value: JsonElement,
        propSchema: JsonObject,
        errors: MutableList<McpFieldValidationError>,
    ) {
        when (propSchema.strictString("type")) {
            "string" -> validateStringValue(path, value, propSchema, errors)
            "integer" -> validateIntegerValue(path, value, propSchema, errors)
            "number" -> validateNumberValue(path, value, propSchema, errors)
            "boolean" -> validateBooleanValue(path, value, errors)
            "array" -> validateArrayValue(path, value, propSchema, errors)
        }
    }

    private fun validateStringValue(
        path: String,
        value: JsonElement,
        schema: JsonObject,
        errors: MutableList<McpFieldValidationError>,
    ) {
        val primitive = value as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.TYPE_MISMATCH, "Expected a string value.")
            return
        }
        val text = primitive.content
        val length = unicodeCodePointCount(text)
        schema.nonNegativeInt("minLength")?.let { min ->
            if (length < min) errors += McpFieldValidationError(path, McpValidationErrorCodes.MIN_LENGTH_VIOLATION, "String length $length is less than minLength $min.")
        }
        schema.nonNegativeInt("maxLength")?.let { max ->
            if (length > max) errors += McpFieldValidationError(path, McpValidationErrorCodes.MAX_LENGTH_VIOLATION, "String length $length exceeds maxLength $max.")
        }
        validateStringChoices(path, text, schema, errors)
        schema.strictString("format")?.let { fmt ->
            if (!isValidStringFormat(fmt, text)) {
                errors += McpFieldValidationError(path, McpValidationErrorCodes.INVALID_FORMAT, "Value does not match required format '$fmt'.")
            }
        }
    }

    private fun validateStringChoices(
        path: String,
        text: String,
        schema: JsonObject,
        errors: MutableList<McpFieldValidationError>,
    ) {
        (schema["enum"] as? JsonArray)?.let { enumArr ->
            val allowed = enumArr.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.toSet()
            if (text !in allowed) {
                errors += McpFieldValidationError(path, McpValidationErrorCodes.ENUM_MISMATCH, "Value '$text' is not one of the allowed enum values.")
            }
        }
        (schema["oneOf"] as? JsonArray)?.let { oneOfArr ->
            val allowed = extractConstOptionValues(oneOfArr)
            if (text !in allowed) {
                errors += McpFieldValidationError(path, McpValidationErrorCodes.ONE_OF_MISMATCH, "Value '$text' does not match any allowed oneOf option.")
            }
        }
        (schema["anyOf"] as? JsonArray)?.let { anyOfArr ->
            val allowed = extractConstOptionValues(anyOfArr)
            if (text !in allowed) {
                errors += McpFieldValidationError(path, McpValidationErrorCodes.ENUM_MISMATCH, "Value '$text' does not match any allowed option.")
            }
        }
    }

    private fun validateIntegerValue(
        path: String,
        value: JsonElement,
        schema: JsonObject,
        errors: MutableList<McpFieldValidationError>,
    ) {
        val parsed = extractValidatedNumber(path, value, errors) ?: return
        if (!parsed.isExactInteger) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.NON_INTEGER_NUMBER, "Expected an integer without a fractional part.")
            return
        }
        validateNumericBounds(path, parsed, schema, errors)
    }

    private fun validateNumberValue(
        path: String,
        value: JsonElement,
        schema: JsonObject,
        errors: MutableList<McpFieldValidationError>,
    ) {
        val parsed = extractValidatedNumber(path, value, errors) ?: return
        validateNumericBounds(path, parsed, schema, errors)
    }

    private fun extractValidatedNumber(
        path: String,
        value: JsonElement,
        errors: MutableList<McpFieldValidationError>,
    ): ParsedJsonNumber? {
        val primitive = value as? JsonPrimitive
        val parsed = primitive?.let(::parseJsonNumber)
        if (parsed == null) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.TYPE_MISMATCH, "Expected a numeric value.")
            return null
        }
        if (!parsed.isFinite) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.NON_FINITE_NUMBER, "Number must be finite.")
            return null
        }
        return parsed
    }

    private fun validateNumericBounds(
        path: String,
        value: ParsedJsonNumber,
        schema: JsonObject,
        errors: MutableList<McpFieldValidationError>,
    ) {
        (schema["minimum"] as? JsonPrimitive)?.let(::parseJsonNumber)?.takeIf { it.isFinite }?.let { min ->
            if (compareNumberToBound(value, min) < 0) {
                errors += McpFieldValidationError(path, McpValidationErrorCodes.MINIMUM_VIOLATION, "Value is below minimum ${schema["minimum"]}.")
            }
        }
        (schema["maximum"] as? JsonPrimitive)?.let(::parseJsonNumber)?.takeIf { it.isFinite }?.let { max ->
            if (compareNumberToBound(value, max) > 0) {
                errors += McpFieldValidationError(path, McpValidationErrorCodes.MAXIMUM_VIOLATION, "Value exceeds maximum ${schema["maximum"]}.")
            }
        }
    }

    private fun validateBooleanValue(
        path: String,
        value: JsonElement,
        errors: MutableList<McpFieldValidationError>,
    ) {
        val primitive = value as? JsonPrimitive
        if (primitive == null || primitive.strictBooleanOrNull() == null) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.TYPE_MISMATCH, "Expected a boolean value.")
        }
    }

    private fun validateArrayValue(
        path: String,
        value: JsonElement,
        schema: JsonObject,
        errors: MutableList<McpFieldValidationError>,
    ) {
        val array = value as? JsonArray
        if (array == null) {
            errors += McpFieldValidationError(path, McpValidationErrorCodes.TYPE_MISMATCH, "Expected an array value.")
            return
        }
        schema.nonNegativeInt("minItems")?.let { min ->
            if (array.size < min) errors += McpFieldValidationError(path, McpValidationErrorCodes.MIN_ITEMS_VIOLATION, "Array has ${array.size} items, minimum is $min.")
        }
        schema.nonNegativeInt("maxItems")?.let { max ->
            if (array.size > max) errors += McpFieldValidationError(path, McpValidationErrorCodes.MAX_ITEMS_VIOLATION, "Array has ${array.size} items, maximum is $max.")
        }
        val requireUnique = schema.strictBoolean("uniqueItems") == true
        val seen = if (requireUnique) mutableSetOf<JsonElement>() else null
        val itemSchema = schema["items"] as JsonObject
        array.forEachIndexed { idx, elem ->
            val itemPath = indexPath(path, idx)
            if (elem is JsonNull) {
                errors += McpFieldValidationError(itemPath, McpValidationErrorCodes.NULL_VALUE_NOT_ALLOWED, "Array item must not be null.")
                return@forEachIndexed
            }
            if (seen != null && !seen.add(elem)) {
                errors += McpFieldValidationError(itemPath, McpValidationErrorCodes.DUPLICATE_ITEMS, "Duplicate array item is not allowed when uniqueItems=true.")
            }
            validateStringValue(itemPath, elem, itemSchema, errors)
        }
    }

    private fun checkUnsupportedKeywords(
        path: String,
        obj: JsonObject,
        forbidden: Set<String>,
        errors: MutableList<McpFieldValidationError>,
    ) {
        for (key in obj.keys) {
            if (key in forbidden) {
                errors += McpFieldValidationError(
                    fieldPath(path, key),
                    McpValidationErrorCodes.UNSUPPORTED_SCHEMA_KEYWORD,
                    "Schema keyword '$key' is not supported in MCP elicitation schemas.",
                )
            }
        }
    }

    private fun validateNonNegativeIntConstraint(
        path: String,
        obj: JsonObject,
        keyword: String,
        errors: MutableList<McpFieldValidationError>,
    ): Int? {
        val raw = obj[keyword] ?: return null
        val primitive = raw as? JsonPrimitive
        val parsed = primitive?.let(::parseJsonNumber)
        val exact = parsed?.takeIf { it.isFinite && it.isExactInteger }?.exactLong
        if (exact == null || exact < 0L || exact > Int.MAX_VALUE) {
            errors += McpFieldValidationError(fieldPath(path, keyword), McpValidationErrorCodes.INVALID_SCHEMA, "$keyword must be a non-negative integer.")
            return null
        }
        return exact.toInt()
    }

    private fun validateFiniteNumberConstraint(
        path: String,
        obj: JsonObject,
        keyword: String,
        errors: MutableList<McpFieldValidationError>,
    ): ParsedJsonNumber? {
        val raw = obj[keyword] ?: return null
        val parsed = (raw as? JsonPrimitive)?.let(::parseJsonNumber)
        if (parsed == null || !parsed.isFinite) {
            errors += McpFieldValidationError(fieldPath(path, keyword), McpValidationErrorCodes.INVALID_SCHEMA, "$keyword must be a finite number.")
            return null
        }
        return parsed
    }
}

private fun extractRequiredKeys(schema: JsonObject): Set<String> =
    (schema["required"] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        .toSet()

private fun extractConstOptionValues(options: JsonArray): Set<String> =
    options.mapNotNull { (it as? JsonObject)?.strictString("const") }.toSet()

internal fun JsonObject.strictString(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.strictBoolean(name: String): Boolean? =
    (this[name] as? JsonPrimitive)?.strictBooleanOrNull()

internal fun JsonPrimitive.strictBooleanOrNull(): Boolean? = when {
    isString -> null
    content == "true" -> true
    content == "false" -> false
    else -> null
}

private fun JsonObject.nonNegativeInt(name: String): Int? =
    (this[name] as? JsonPrimitive)?.let(::parseJsonNumber)
        ?.takeIf { it.isFinite && it.isExactInteger }
        ?.exactLong
        ?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }
        ?.toInt()

private val UNSUPPORTED_ROOT_KEYWORDS = setOf(
    "\$ref", "\$defs", "definitions", "\$dynamicRef", "\$recursiveRef", "\$anchor", "\$id",
    "allOf", "anyOf", "oneOf", "not", "if", "then", "else",
    "patternProperties", "dependentSchemas", "dependentRequired", "unevaluatedProperties",
    "prefixItems", "contains", "items", "const", "enum",
)

private val UNSUPPORTED_PROPERTY_KEYWORDS = setOf(
    "\$ref", "\$defs", "definitions", "\$dynamicRef", "\$recursiveRef", "\$anchor", "\$id",
    "allOf", "not", "if", "then", "else",
    "properties", "patternProperties", "additionalProperties", "dependentSchemas",
    "dependentRequired", "unevaluatedProperties", "prefixItems", "contains",
)
