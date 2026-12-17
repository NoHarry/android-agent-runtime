@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.tools

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val APPROVAL_DRIFT_REJECTED_CODE = "APPROVAL_DRIFT_REJECTED"

/** Minimal scope context bound into a [FrozenApprovedInvocation] digest. */
internal data class ApprovalScopeContext(
    val sessionId: String = "",
    val runId: String = "",
    val requestId: String = "",
    val approvalPolicy: ApprovalPolicy = ApprovalPolicy.ASK,
)

/** Semantic execution policy fields frozen into an approved invocation snapshot. */
internal data class FrozenExecutionPolicySnapshot(
    val effectKind: RuntimeEffectKind,
    val trustLevel: ToolExecutionTrustLevel,
    val requiresApproval: Boolean,
    val parallelReadOnlySafe: Boolean,
    val flushBeforeCall: Boolean,
    val retryableOnTransportLoss: Boolean,
)

internal fun EffectiveToolExecutionPolicy.toFrozenSnapshot(): FrozenExecutionPolicySnapshot =
    FrozenExecutionPolicySnapshot(
        effectKind = effectKind,
        trustLevel = trustLevel,
        requiresApproval = requiresApproval,
        parallelReadOnlySafe = parallelReadOnlySafe,
        flushBeforeCall = flushBeforeCall,
        retryableOnTransportLoss = retryableOnTransportLoss,
    )

/** Cryptographically bound snapshot of the exact tool invocation the user approved. */
internal data class FrozenApprovedInvocation(
    val providerId: String? = null,
    val originalToolName: String? = null,
    val toolName: String,
    val backendToolName: String? = null,
    val source: ToolSource,
    val canonicalArgumentsJson: String,
    val schemaJson: String? = null,
    val executionPolicy: FrozenExecutionPolicySnapshot? = null,
    val completionImpact: CompletionImpact? = null,
    val authScope: String,
    val digest: String,
) {
    fun verifyIntegrity(): Boolean = digest == frozenInvocationDigest(
        providerId = providerId,
        originalToolName = originalToolName,
        toolName = toolName,
        backendToolName = backendToolName,
        source = source,
        canonicalArgumentsJson = canonicalArgumentsJson,
        schemaJson = canonicalSchemaJson(schemaJson),
        executionPolicy = executionPolicy,
        completionImpact = completionImpact,
        authScope = authScope,
    )
}

internal fun freezeApprovedInvocation(
    toolUse: ToolUse,
    context: ApprovalScopeContext,
    backendToolName: String? = null,
    providerId: String? = null,
    originalToolName: String? = null,
    schemaJson: String? = null,
    executionPolicy: EffectiveToolExecutionPolicy? = null,
    completionImpact: CompletionImpact? = null,
): FrozenApprovedInvocation {
    val canonicalArgs = canonicalActionArguments(toolUse.argumentsJson)
    val canonicalSchema = canonicalSchemaJson(schemaJson)
    val frozenPolicy = executionPolicy?.toFrozenSnapshot()
    val scope = approvalAuthScope(context, toolUse.toolName, canonicalArgs)
    val digest = frozenInvocationDigest(
        providerId = providerId,
        originalToolName = originalToolName,
        toolName = toolUse.toolName,
        backendToolName = backendToolName,
        source = toolUse.source,
        canonicalArgumentsJson = canonicalArgs,
        schemaJson = canonicalSchema,
        executionPolicy = frozenPolicy,
        completionImpact = completionImpact,
        authScope = scope,
    )
    return FrozenApprovedInvocation(
        providerId = providerId,
        originalToolName = originalToolName,
        toolName = toolUse.toolName,
        backendToolName = backendToolName,
        source = toolUse.source,
        canonicalArgumentsJson = canonicalArgs,
        schemaJson = canonicalSchema,
        executionPolicy = frozenPolicy,
        completionImpact = completionImpact,
        authScope = scope,
        digest = digest,
    )
}

internal fun verifyApprovedInvocation(
    approved: FrozenApprovedInvocation,
    candidate: ToolUse,
    context: ApprovalScopeContext,
    backendToolName: String?,
    providerId: String?,
    originalToolName: String? = approved.originalToolName,
    schemaJson: String?,
    executionPolicy: EffectiveToolExecutionPolicy? = null,
    completionImpact: CompletionImpact? = null,
): String? {
    if (!approved.verifyIntegrity()) {
        return approvalDriftRejectedResult(candidate.toolName, "Approved invocation digest is invalid; fresh confirmation required.")
    }
    if (hasDuplicateJsonKeys(candidate.argumentsJson)) {
        return approvalDriftRejectedResult(candidate.toolName, "Confirmed invocation arguments contain duplicate JSON keys; fresh confirmation required.")
    }
    val actual = freezeApprovedInvocation(
        toolUse = candidate,
        context = context,
        backendToolName = backendToolName,
        providerId = providerId,
        originalToolName = originalToolName,
        schemaJson = schemaJson,
        executionPolicy = executionPolicy,
        completionImpact = completionImpact,
    )
    val policyMatches = approved.executionPolicy == null || actual.executionPolicy == approved.executionPolicy
    if (!policyMatches || actual.canonicalArgumentsJson != approved.canonicalArgumentsJson || actual.digest != approved.digest) {
        return approvalDriftRejectedResult(
            candidate.toolName,
            "Confirmed invocation drifted from approved target, policy, arguments, or scope; fresh confirmation required.",
        )
    }
    return null
}

/** Pure-KMP approval domain derivation consistent across JVM, Android, and iOS. */
internal fun resolveApprovalDomain(tool: String, arguments: String): String? {
    if (tool.startsWith("mcp__")) {
        val qualified = tool.removePrefix("mcp__")
        return "mcp:${qualified.substringBefore("__")}:${qualified.substringAfter("__", "")}"
    }
    if (tool == "web_fetch") return webFetchApprovalHost(arguments)?.let { "web_fetch:$it" }
    return "tool:$tool"
}

internal fun canonicalActionArguments(argumentsJson: String): String {
    val element = runCatching { Json.parseToJsonElement(argumentsJson) }.getOrNull() ?: return argumentsJson.trim()
    return canonicalJsonElement(element)
}

internal fun canonicalJsonElement(element: JsonElement): String = when (element) {
    is JsonObject -> element.entries.sortedBy { it.key }
        .joinToString(separator = ",", prefix = "{", postfix = "}") { (k, v) -> "${JsonPrimitive(k)}:${canonicalJsonElement(v)}" }
    is JsonArray -> element.joinToString(separator = ",", prefix = "[", postfix = "]") { canonicalJsonElement(it) }
    is JsonPrimitive -> element.toString()
}

internal fun hasDuplicateJsonKeys(rawJson: String): Boolean =
    cc.noharry.agent.model.hasDuplicateJsonKeys(rawJson)

internal fun approvalDriftRejectedResult(toolName: String, message: String): String = buildJsonObject {
    put("ok", false)
    put("code", APPROVAL_DRIFT_REJECTED_CODE)
    put("tool", toolName)
    put("message", message)
    put("commitStatus", RuntimeCommitStatus.NOT_COMMITTED.name)
    put("retryable", false)
}.toString()

internal fun duplicateJsonKeysResult(toolName: String): String = buildJsonObject {
    put("ok", false)
    put("code", RuntimeErrorCode.SCHEMA_VALIDATION_FAILED.wireCode)
    put("tool", toolName)
    put("message", "Tool $toolName arguments must not contain duplicate JSON object keys.")
    put("commitStatus", RuntimeCommitStatus.NOT_COMMITTED.name)
    put("retryable", false)
}.toString()

private fun canonicalSchemaJson(schemaJson: String?): String? =
    schemaJson?.takeIf { it.isNotBlank() }?.let(::canonicalActionArguments)

private fun approvalAuthScope(
    context: ApprovalScopeContext,
    toolName: String,
    canonicalArgumentsJson: String,
): String {
    val domain = resolveApprovalDomain(toolName, canonicalArgumentsJson).orEmpty()
    return "${context.sessionId}\u001f${context.runId}\u001f${context.approvalPolicy.name}\u001f$domain"
}

private fun frozenInvocationDigest(
    providerId: String?,
    originalToolName: String? = null,
    toolName: String,
    backendToolName: String?,
    source: ToolSource,
    canonicalArgumentsJson: String,
    schemaJson: String?,
    executionPolicy: FrozenExecutionPolicySnapshot? = null,
    authScope: String,
    completionImpact: CompletionImpact? = null,
): String {
    val payload = buildJsonObject {
        put("authScope", authScope)
        backendToolName?.let { put("backendToolName", it) }
        put("canonicalArgumentsJson", canonicalArgumentsJson)
        completionImpact?.let { put("completionImpact", it.name) }
        originalToolName?.let { put("originalToolName", it) }
        executionPolicy?.let { p ->
            put("policyEffectKind", p.effectKind.name)
            put("policyFlushBeforeCall", p.flushBeforeCall)
            put("policyParallelReadOnlySafe", p.parallelReadOnlySafe)
            put("policyRequiresApproval", p.requiresApproval)
            put("policyRetryableOnTransportLoss", p.retryableOnTransportLoss)
            put("policyTrustLevel", p.trustLevel.name)
        }
        providerId?.let { put("providerId", it) }
        schemaJson?.let { put("schemaJson", it) }
        put("source", source.name)
        put("toolName", toolName)
    }
    return sha256Hex(canonicalJsonElement(payload).encodeToByteArray())
}

private fun webFetchApprovalHost(argumentsJson: String): String? {
    val root = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull() ?: return null
    val url = (root["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: return null
    val afterScheme = when {
        url.startsWith("http://", ignoreCase = true) -> url.substring(7)
        url.startsWith("https://", ignoreCase = true) -> url.substring(8)
        else -> return null
    }
    val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isBlank() || '@' in authority) return null
    val rawHost = if (authority.startsWith('[')) {
        authority.substringAfter('[').substringBefore(']', "")
    } else {
        authority.substringBefore(':')
    }
    val host = rawHost.trimEnd('.').lowercase()
    return host.takeIf { it.isNotBlank() && !isPrivateLiteralHost(it) }
}

private fun isPrivateLiteralHost(host: String): Boolean =
    host == "localhost" || host == "0.0.0.0" || host == "::1" || host == "::" ||
        host.startsWith("127.") || host.startsWith("10.") ||
        host.startsWith("192.168.") || host.startsWith("169.254.")
