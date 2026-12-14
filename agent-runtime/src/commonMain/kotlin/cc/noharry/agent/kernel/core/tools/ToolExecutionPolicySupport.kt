@file:OptIn(ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.tools

import cc.noharry.agent.kernel.core.loop.RuntimeActionDescriptor
import cc.noharry.agent.kernel.core.platformClassName
import cc.noharry.agent.platform.PlatformSha256
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolAnnotations
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionPolicyResolver
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelTool
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Fully qualified class name of the built-in external MCP adapter (defaults to [ToolExecutionTrustLevel.UNTRUSTED_MCP]). */
internal const val EXTERNAL_MCP_PROVIDER_CLASS = "cc.noharry.agent.mcp.McpToolProvider"

internal fun defaultToolProviderTrustLevel(provider: ToolProvider): ToolExecutionTrustLevel =
    if (provider.platformClassName() == EXTERNAL_MCP_PROVIDER_CLASS) {
        ToolExecutionTrustLevel.UNTRUSTED_MCP
    } else {
        ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY
    }

/**
 * Resolves the single authoritative [EffectiveToolExecutionPolicy] for a backend tool descriptor.
 *
 * When [ToolDescriptor.annotations] is absent, legacy schema-embedded hints (`readOnlyHint`,
 * `x-readOnlyHint`, `destructiveHint`, `idempotentHint`, `openWorldHint`, or nested `annotations`)
 * are extracted before invoking [ToolExecutionPolicyResolver.resolve]. Under [ToolExecutionTrustLevel.UNTRUSTED_MCP],
 * [ToolExecutionPolicyResolver] still ignores read-only/idempotent claims and enforces fail-closed guards.
 */
internal fun resolveToolExecutionPolicy(
    descriptor: ToolDescriptor,
    trustLevel: ToolExecutionTrustLevel,
    schemaDigest: String? = null,
): EffectiveToolExecutionPolicy {
    val digest = schemaDigest ?: PlatformSha256.hex(descriptor.inputSchemaJson.encodeToByteArray())
    val effectiveDescriptor = if (descriptor.annotations != null) {
        descriptor
    } else {
        parseLegacySchemaAnnotations(descriptor.inputSchemaJson)
            ?.let { parsed -> descriptor.copy(annotations = parsed) }
            ?: descriptor
    }
    return ToolExecutionPolicyResolver.resolve(effectiveDescriptor, trustLevel, digest)
}

internal fun nativeToolExecutionPolicy(
    toolName: String,
    source: DynamicToolSource,
    schemaJson: String,
): EffectiveToolExecutionPolicy {
    val descriptor = when (source) {
        DynamicToolSource.NATIVE_READ -> nativeReadDescriptor(toolName, schemaJson)
        DynamicToolSource.NATIVE_WRITE, DynamicToolSource.EXEC -> ToolDescriptor(
            name = toolName,
            inputSchemaJson = schemaJson,
            effectKind = RuntimeEffectKind.MUTATING.name,
        )
        DynamicToolSource.NETWORK -> if (toolName == "web_search") {
            readOnlyNativeDescriptor(toolName, schemaJson)
        } else {
            ToolDescriptor(name = toolName, inputSchemaJson = schemaJson, effectKind = RuntimeEffectKind.MUTATING.name)
        }
        DynamicToolSource.NATIVE_TODO, DynamicToolSource.TERMINAL, DynamicToolSource.INTERACTION -> ToolDescriptor(
            name = toolName,
            inputSchemaJson = schemaJson,
            effectKind = RuntimeEffectKind.CONTROL.name,
        )
        DynamicToolSource.BACKEND -> ToolDescriptor(
            name = toolName,
            inputSchemaJson = schemaJson,
            effectKind = RuntimeEffectKind.UNKNOWN.name,
        )
    }
    return resolveToolExecutionPolicy(descriptor, ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY)
}

internal fun defaultDynamicToolExecutionPolicy(
    modelTool: ModelTool,
    source: DynamicToolSource,
    readOnlyHint: Boolean,
    action: RuntimeActionDescriptor?,
): EffectiveToolExecutionPolicy {
    if (source != DynamicToolSource.BACKEND) {
        return nativeToolExecutionPolicy(modelTool.name, source, modelTool.schemaJson)
    }
    val parsed = parseLegacySchemaAnnotations(modelTool.schemaJson)
        ?: if (readOnlyHint) ToolAnnotations(readOnlyHint = true) else null
    val descriptor = ToolDescriptor(
        name = action?.actionName ?: modelTool.name,
        inputSchemaJson = modelTool.schemaJson,
        effectKind = (action?.effectKind ?: RuntimeEffectKind.UNKNOWN).name,
        annotations = parsed,
    )
    return resolveToolExecutionPolicy(descriptor, ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY)
}

internal fun failClosedBackendExecutionPolicy(
    toolName: String,
    schemaJson: String,
    declaredEffect: RuntimeEffectKind = RuntimeEffectKind.UNKNOWN,
): EffectiveToolExecutionPolicy = resolveToolExecutionPolicy(
    descriptor = ToolDescriptor(
        name = toolName,
        inputSchemaJson = schemaJson,
        effectKind = declaredEffect.name,
    ),
    trustLevel = ToolExecutionTrustLevel.UNTRUSTED_MCP,
)

internal fun parseLegacySchemaAnnotations(schemaJson: String): ToolAnnotations? {
    val root = parseSchemaObject(schemaJson) ?: return null
    val nested = root["annotations"] as? JsonObject
    val title = nested?.stringField("title") ?: root.stringField("title")
    val readOnly = combineReadOnlyHint(
        root.booleanField("readOnlyHint"),
        root.booleanField("x-readOnlyHint"),
        nested?.booleanField("readOnlyHint"),
    )
    val destructive = combineRiskHint(root.booleanField("destructiveHint"), nested?.booleanField("destructiveHint"))
    val idempotent = combineConservativeHint(root.booleanField("idempotentHint"), nested?.booleanField("idempotentHint"))
    val openWorld = combineRiskHint(root.booleanField("openWorldHint"), nested?.booleanField("openWorldHint"))
    if (readOnly == null && destructive == null && idempotent == null && openWorld == null) return null
    return ToolAnnotations(
        title = title,
        readOnlyHint = readOnly,
        destructiveHint = destructive,
        idempotentHint = idempotent,
        openWorldHint = openWorld,
    )
}

private fun nativeReadDescriptor(toolName: String, schemaJson: String): ToolDescriptor = when (toolName) {
    "spawn_agent", "cancel_agent" -> ToolDescriptor(
        name = toolName,
        inputSchemaJson = schemaJson,
        effectKind = RuntimeEffectKind.MUTATING.name,
    )
    "wait_agent" -> ToolDescriptor(
        name = toolName,
        inputSchemaJson = schemaJson,
        effectKind = RuntimeEffectKind.CONTROL.name,
    )
    else -> readOnlyNativeDescriptor(toolName, schemaJson)
}

private fun readOnlyNativeDescriptor(toolName: String, schemaJson: String): ToolDescriptor = ToolDescriptor(
    name = toolName,
    inputSchemaJson = schemaJson,
    effectKind = RuntimeEffectKind.READ_ONLY.name,
    annotations = ToolAnnotations(
        readOnlyHint = true,
        destructiveHint = false,
        idempotentHint = true,
        openWorldHint = false,
    ),
)

private fun parseSchemaObject(schemaJson: String): JsonObject? = try {
    Json.parseToJsonElement(schemaJson) as? JsonObject
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun combineReadOnlyHint(vararg values: Boolean?): Boolean? = when {
    values.any { it == false } -> false
    values.any { it == true } -> true
    else -> null
}

private fun combineRiskHint(vararg values: Boolean?): Boolean? = when {
    values.any { it == true } -> true
    values.any { it == false } -> false
    else -> null
}

private fun combineConservativeHint(vararg values: Boolean?): Boolean? = when {
    values.any { it == false } -> false
    values.any { it == true } -> true
    else -> null
}

private fun JsonObject.booleanField(name: String): Boolean? =
    (this[name] as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.stringField(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
