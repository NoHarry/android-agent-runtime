package cc.noharry.agent.mcp.interaction

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class McpElicitationSchemaValidatorTest {
    private val validator = McpElicitationSchemaValidator()

    @Test
    fun validatesAllSupportedFieldTypesAndFormatsWhenValid() {
        val schema = fullFeaturedSchema()
        val content = buildJsonObject {
            put("name", "Alice")
            put("email", "alice.smith+tag@sub.example.com")
            put("homepage", "https://example.com/docs?v=1#top")
            put("birthDate", "2024-02-29")
            put("scheduledAt", "2026-07-28T14:30:00.250+08:00")
            put("role", "admin")
            put("priority", "high")
            put("age", 30)
            put("score", 98.5)
            put("confirm", true)
            put("tags", buildJsonArray { add(JsonPrimitive("alpha")); add(JsonPrimitive("beta")) })
            put("channels", buildJsonArray { add(JsonPrimitive("sms")); add(JsonPrimitive("email")) })
        }

        assertIs<McpValidationResult.Valid>(validator.validateSchema(schema))
        assertIs<McpValidationResult.Valid>(validator.validateContent(content, schema))
    }

    @Test
    fun rejectsMissingRequiredNullValuesAndUnknownAdditionalProperties() {
        val schema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("required", buildJsonArray { add(JsonPrimitive("name")); add(JsonPrimitive("email")) })
            put(
                "properties",
                buildJsonObject {
                    put("name", buildJsonObject { put("type", "string") })
                    put("email", buildJsonObject { put("type", "string") })
                    put("note", buildJsonObject { put("type", "string") })
                },
            )
        }
        val content = buildJsonObject {
            put("name", JsonNull)
            put("note", JsonNull)
            put("unexpected", "extra")
        }

        val result = assertIs<McpValidationResult.Invalid>(validator.validateContent(content, schema))
        val byPath = result.errors.associate { it.path to it.code }
        assertEquals(McpValidationErrorCodes.NULL_VALUE_NOT_ALLOWED, byPath["$.name"])
        assertEquals(McpValidationErrorCodes.REQUIRED_FIELD_MISSING, byPath["$.email"])
        assertEquals(McpValidationErrorCodes.NULL_VALUE_NOT_ALLOWED, byPath["$.note"])
        assertEquals(McpValidationErrorCodes.ADDITIONAL_PROPERTY_NOT_ALLOWED, byPath["$.unexpected"])
    }

    @Test
    fun validatesStringLengthsUnicodeCodePointsEnumAndOneOfConstTitle() {
        val schema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("code", buildJsonObject { put("type", "string"); put("minLength", 2); put("maxLength", 3) })
                    put("env", buildJsonObject { put("type", "string"); put("enum", buildJsonArray { add(JsonPrimitive("dev")); add(JsonPrimitive("prod")) }) })
                    put(
                        "tier",
                        buildJsonObject {
                            put("type", "string")
                            put(
                                "oneOf",
                                buildJsonArray {
                                    add(buildJsonObject { put("const", "free"); put("title", "Free Tier") })
                                    add(buildJsonObject { put("const", "pro"); put("title", "Pro Tier") })
                                },
                            )
                        },
                    )
                },
            )
        }
        val emojiOk = buildJsonObject {
            put("code", "\uD83D\uDE80\uD83D\uDE80") // 2 Unicode code points (4 UTF-16 code units)
            put("env", "dev")
            put("tier", "pro")
        }
        assertIs<McpValidationResult.Valid>(validator.validateContent(emojiOk, schema))

        val invalid = buildJsonObject {
            put("code", "toolong")
            put("env", "staging")
            put("tier", "enterprise")
        }
        val res = assertIs<McpValidationResult.Invalid>(validator.validateContent(invalid, schema))
        val byPath = res.errors.associate { it.path to it.code }
        assertEquals(McpValidationErrorCodes.MAX_LENGTH_VIOLATION, byPath["$.code"])
        assertEquals(McpValidationErrorCodes.ENUM_MISMATCH, byPath["$.env"])
        assertEquals(McpValidationErrorCodes.ONE_OF_MISMATCH, byPath["$.tier"])

        val tooShort = buildJsonObject { put("code", "a") }
        val shortRes = assertIs<McpValidationResult.Invalid>(validator.validateContent(tooShort, schema))
        assertEquals(McpValidationErrorCodes.MIN_LENGTH_VIOLATION, shortRes.errors.single().code)
    }

    @Test
    fun validatesStringFormatsEmailUriDateAndDateTimeStrictly() {
        val schema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("email", buildJsonObject { put("type", "string"); put("format", "email") })
                    put("uri", buildJsonObject { put("type", "string"); put("format", "uri") })
                    put("date", buildJsonObject { put("type", "string"); put("format", "date") })
                    put("dateTime", buildJsonObject { put("type", "string"); put("format", "date-time") })
                },
            )
        }
        val badValues = buildJsonObject {
            put("email", "alice..bob@localhost")
            put("uri", "https://example.com/bad space")
            put("date", "2025-02-29")
            put("dateTime", "2026-07-28T14:30:00") // missing timezone
        }
        val res = assertIs<McpValidationResult.Invalid>(validator.validateContent(badValues, schema))
        assertEquals(4, res.errors.size)
        assertTrue(res.errors.all { it.code == McpValidationErrorCodes.INVALID_FORMAT })

        val badDateAndTime = buildJsonObject {
            put("email", "bad@domain-.com")
            put("uri", "https:///missing-host")
            put("date", "2026-04-31")
            put("dateTime", "2026-07-28T25:00:00Z")
        }
        val res2 = assertIs<McpValidationResult.Invalid>(validator.validateContent(badDateAndTime, schema))
        assertEquals(4, res2.errors.size)
        assertTrue(res2.errors.all { it.code == McpValidationErrorCodes.INVALID_FORMAT })
    }

    @Test
    fun validatesIntegerNumberAndBooleanConstraintsStrictly() {
        val schema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("count", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 10) })
                    put("ratio", buildJsonObject { put("type", "number"); put("minimum", 0.0); put("maximum", 1.0) })
                    put("enabled", buildJsonObject { put("type", "boolean") })
                },
            )
        }
        val bad = buildJsonObject {
            put("count", 3.5)
            put("ratio", Double.NaN)
            put("enabled", "true")
        }
        val res = assertIs<McpValidationResult.Invalid>(validator.validateContent(bad, schema))
        val byPath = res.errors.associate { it.path to it.code }
        assertEquals(McpValidationErrorCodes.NON_INTEGER_NUMBER, byPath["$.count"])
        assertEquals(McpValidationErrorCodes.NON_FINITE_NUMBER, byPath["$.ratio"])
        assertEquals(McpValidationErrorCodes.TYPE_MISMATCH, byPath["$.enabled"])

        val outOfBounds = buildJsonObject {
            put("count", 11)
            put("ratio", -0.25)
            put("enabled", 1)
        }
        val boundsRes = assertIs<McpValidationResult.Invalid>(validator.validateContent(outOfBounds, schema))
        val boundsByPath = boundsRes.errors.associate { it.path to it.code }
        assertEquals(McpValidationErrorCodes.MAXIMUM_VIOLATION, boundsByPath["$.count"])
        assertEquals(McpValidationErrorCodes.MINIMUM_VIOLATION, boundsByPath["$.ratio"])
        assertEquals(McpValidationErrorCodes.TYPE_MISMATCH, boundsByPath["$.enabled"])
    }

    @Test
    fun validatesMultiSelectArraysMinMaxItemsUniqueItemsAndItemOptions() {
        val schema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put(
                        "scopes",
                        buildJsonObject {
                            put("type", "array")
                            put("minItems", 1)
                            put("maxItems", 2)
                            put("uniqueItems", true)
                            put(
                                "items",
                                buildJsonObject {
                                    put("type", "string")
                                    put("enum", buildJsonArray { add(JsonPrimitive("read")); add(JsonPrimitive("write")); add(JsonPrimitive("admin")) })
                                },
                            )
                        },
                    )
                },
            )
        }
        val emptyRes = assertIs<McpValidationResult.Invalid>(
            validator.validateContent(buildJsonObject { put("scopes", JsonArray(emptyList())) }, schema),
        )
        assertEquals(McpValidationErrorCodes.MIN_ITEMS_VIOLATION, emptyRes.errors.single().code)

        val tooManyDupAndUnknown = buildJsonObject {
            put("scopes", buildJsonArray { add(JsonPrimitive("read")); add(JsonPrimitive("read")); add(JsonPrimitive("delete")) })
        }
        val res = assertIs<McpValidationResult.Invalid>(validator.validateContent(tooManyDupAndUnknown, schema))
        val codes = res.errors.map { it.path to it.code }
        assertTrue(("$.scopes" to McpValidationErrorCodes.MAX_ITEMS_VIOLATION) in codes)
        assertTrue(("$.scopes[1]" to McpValidationErrorCodes.DUPLICATE_ITEMS) in codes)
        assertTrue(("$.scopes[2]" to McpValidationErrorCodes.ENUM_MISMATCH) in codes)
    }

    @Test
    fun rejectsMaliciousDeeplyNestedAndUnsupportedIncomingSchemas() {
        val nestedObjectProp = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("profile", buildJsonObject { put("type", "object"); put("properties", JsonObject(emptyMap())) })
                },
            )
        }
        val nestedRes = assertIs<McpValidationResult.Invalid>(validator.validateSchema(nestedObjectProp))
        assertTrue(nestedRes.errors.any { it.code == McpValidationErrorCodes.UNSUPPORTED_PROPERTY_TYPE })

        val refSchema = buildJsonObject {
            put("type", "object")
            put("\$defs", buildJsonObject { put("x", buildJsonObject { put("type", "string") }) })
            put("properties", buildJsonObject { put("a", buildJsonObject { put("\$ref", "#/\$defs/x") }) })
        }
        val refRes = assertIs<McpValidationResult.Invalid>(validator.validateSchema(refSchema))
        assertTrue(refRes.errors.any { it.code == McpValidationErrorCodes.UNSUPPORTED_SCHEMA_KEYWORD })

        val deepSchema = buildDeeplyNestedObject(depth = 100)
        val deepRes = assertIs<McpValidationResult.Invalid>(validator.validateSchema(deepSchema))
        assertEquals(McpValidationErrorCodes.SCHEMA_DEPTH_EXCEEDED, deepRes.errors.single().code)
    }

    @Test
    fun rejectsNonObjectRootAndContradictoryBoundsInRequestedSchema() {
        val wrongRoot = buildJsonObject { put("type", "array") }
        val wrongRootRes = assertIs<McpValidationResult.Invalid>(validator.validateSchema(wrongRoot))
        assertTrue(wrongRootRes.errors.any { it.path == "$.type" && it.code == McpValidationErrorCodes.INVALID_SCHEMA })

        val badBounds = buildJsonObject {
            put("type", "object")
            put("additionalProperties", buildJsonObject { put("type", "string") })
            put(
                "properties",
                buildJsonObject {
                    put("name", buildJsonObject { put("type", "string"); put("minLength", 10); put("maxLength", 3) })
                    put("age", buildJsonObject { put("type", "integer"); put("minimum", 50); put("maximum", 10) })
                },
            )
        }
        val res = assertIs<McpValidationResult.Invalid>(validator.validateSchema(badBounds))
        val paths = res.errors.map { it.path }.toSet()
        assertTrue("$.additionalProperties" in paths)
        assertTrue("$.properties.name" in paths)
        assertTrue("$.properties.age" in paths)
    }

    private fun fullFeaturedSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        put("required", buildJsonArray { add(JsonPrimitive("name")); add(JsonPrimitive("email")); add(JsonPrimitive("age")) })
        put(
            "properties",
            buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 50) })
                put("email", buildJsonObject { put("type", "string"); put("format", "email") })
                put("homepage", buildJsonObject { put("type", "string"); put("format", "uri") })
                put("birthDate", buildJsonObject { put("type", "string"); put("format", "date") })
                put("scheduledAt", buildJsonObject { put("type", "string"); put("format", "date-time") })
                put("role", buildJsonObject { put("type", "string"); put("enum", buildJsonArray { add(JsonPrimitive("user")); add(JsonPrimitive("admin")) }) })
                put("priority", oneOfPrioritySchema())
                put("age", buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 150) })
                put("score", buildJsonObject { put("type", "number"); put("minimum", 0.0); put("maximum", 100.0) })
                put("confirm", buildJsonObject { put("type", "boolean") })
                put("tags", enumArraySchema())
                put("channels", titledAnyOfArraySchema())
            },
        )
    }

    private fun oneOfPrioritySchema(): JsonObject = buildJsonObject {
        put("type", "string")
        put(
            "oneOf",
            buildJsonArray {
                add(buildJsonObject { put("const", "low"); put("title", "Low") })
                add(buildJsonObject { put("const", "high"); put("title", "High") })
            },
        )
    }

    private fun enumArraySchema(): JsonObject = buildJsonObject {
        put("type", "array")
        put("minItems", 1)
        put("maxItems", 3)
        put("uniqueItems", true)
        put("items", buildJsonObject { put("type", "string"); put("enum", buildJsonArray { add(JsonPrimitive("alpha")); add(JsonPrimitive("beta")) }) })
    }

    private fun titledAnyOfArraySchema(): JsonObject = buildJsonObject {
        put("type", "array")
        put("uniqueItems", true)
        put(
            "items",
            buildJsonObject {
                put(
                    "anyOf",
                    buildJsonArray {
                        add(buildJsonObject { put("const", "sms"); put("title", "SMS") })
                        add(buildJsonObject { put("const", "email"); put("title", "Email") })
                    },
                )
            },
        )
    }

    private fun buildDeeplyNestedObject(depth: Int): JsonObject {
        var current = buildJsonObject { put("type", "string") }
        repeat(depth) {
            val child = current
            current = buildJsonObject { put("type", "object"); put("properties", buildJsonObject { put("nested", child) }) }
        }
        return current
    }
}
