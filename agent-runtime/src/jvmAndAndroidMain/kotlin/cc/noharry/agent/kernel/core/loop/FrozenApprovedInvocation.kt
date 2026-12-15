@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.state.canonicalActionArguments
import cc.noharry.agent.kernel.core.state.canonicalJsonElement
import cc.noharry.agent.kernel.core.tools.DynamicToolSet
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolArgumentValidationResult
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.tools.validateBackendToolArguments
import cc.noharry.agent.platform.PlatformSha256
import cc.noharry.agent.runtime.thread.approvalDomain
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val APPROVAL_DRIFT_REJECTED_CODE = "APPROVAL_DRIFT_REJECTED"

/**
 * Cryptographically bound snapshot of the exact tool invocation the user approved.
 * Post-confirmation execution verifies canonical arguments, identity, scope, and digest against this snapshot.
 */
internal data class FrozenApprovedInvocation(
    val providerId: String? = null,
    val toolName: String,
    val backendToolName: String? = null,
    val source: ToolSource,
    val canonicalArgumentsJson: String,
    val schemaJson: String? = null,
    val authScope: String,
    val digest: String,
) {
    fun verifyIntegrity(): Boolean =
        digest == frozenInvocationDigest(
            providerId = providerId,
            toolName = toolName,
            backendToolName = backendToolName,
            source = source,
            canonicalArgumentsJson = canonicalArgumentsJson,
            schemaJson = schemaJson,
            authScope = authScope,
        )
}

internal fun freezeApprovedInvocation(
    toolUse: ToolUse,
    context: MaterializerContext,
    backendToolName: String? = null,
    providerId: String? = null,
    schemaJson: String? = null,
): FrozenApprovedInvocation {
    val canonicalArgs = canonicalActionArguments(toolUse.argumentsJson)
    val scope = approvalAuthScope(context, toolUse.toolName, canonicalArgs)
    val digest = frozenInvocationDigest(
        providerId = providerId,
        toolName = toolUse.toolName,
        backendToolName = backendToolName,
        source = toolUse.source,
        canonicalArgumentsJson = canonicalArgs,
        schemaJson = schemaJson,
        authScope = scope,
    )
    return FrozenApprovedInvocation(
        providerId = providerId,
        toolName = toolUse.toolName,
        backendToolName = backendToolName,
        source = toolUse.source,
        canonicalArgumentsJson = canonicalArgs,
        schemaJson = schemaJson,
        authScope = scope,
        digest = digest,
    )
}

internal fun verifyApprovedInvocation(
    approved: FrozenApprovedInvocation,
    candidate: ToolUse,
    context: MaterializerContext,
    backendToolName: String?,
    providerId: String?,
    schemaJson: String?,
): String? {
    if (!approved.verifyIntegrity()) {
        return approvalDriftRejectedResult(candidate.toolName, "Approved invocation digest is invalid; fresh confirmation required.")
    }
    val actual = freezeApprovedInvocation(
        toolUse = candidate,
        context = context,
        backendToolName = backendToolName,
        providerId = providerId,
        schemaJson = schemaJson,
    )
    if (actual.canonicalArgumentsJson != approved.canonicalArgumentsJson || actual.digest != approved.digest) {
        return approvalDriftRejectedResult(
            candidate.toolName,
            "Confirmed invocation drifted from approved arguments or scope; fresh confirmation required.",
        )
    }
    return null
}

internal fun approvalAuthScope(
    context: MaterializerContext,
    toolName: String,
    canonicalArgumentsJson: String,
): String {
    val domain = approvalDomain(toolName, canonicalArgumentsJson).orEmpty()
    return "${context.sessionId}\u001f${context.runId}\u001f${context.approvalPolicy.name}\u001f$domain"
}

internal fun frozenInvocationDigest(
    providerId: String?,
    toolName: String,
    backendToolName: String?,
    source: ToolSource,
    canonicalArgumentsJson: String,
    schemaJson: String?,
    authScope: String,
): String {
    val payload = buildJsonObject {
        put("authScope", authScope)
        backendToolName?.let { put("backendToolName", it) }
        put("canonicalArgumentsJson", canonicalArgumentsJson)
        providerId?.let { put("providerId", it) }
        schemaJson?.let { put("schemaJson", it) }
        put("source", source.name)
        put("toolName", toolName)
    }
    return PlatformSha256.hex(canonicalJsonElement(payload).encodeToByteArray())
}

internal fun approvalDriftRejectedResult(toolName: String, message: String): String = buildJsonObject {
    put("ok", false)
    put("code", APPROVAL_DRIFT_REJECTED_CODE)
    put("tool", toolName)
    put("message", message)
    put("commitStatus", RuntimeCommitStatus.NOT_COMMITTED.name)
    put("retryable", false)
}.toString()

internal suspend fun validateConfirmedCandidate(
    pending: PendingNativeToolUse,
    candidate: ToolUse,
    toolSet: DynamicToolSet?,
    descriptor: RuntimeActionDescriptor?,
    mcpRegistry: ToolProviderRegistry,
): String? {
    val isBackend = pending.toolUse.source == ToolSource.BACKEND || candidate.source == ToolSource.BACKEND
    val qualifiedName = pending.backendToolName ?: candidate.toolName
    val liveSchema = if (isBackend && mcpRegistry.isConfigured) {
        mcpRegistry.toolSchema(qualifiedName, pending.context)?.schemaJson
    } else {
        null
    }
    val frozenSchema = pending.approvedInvocation.schemaJson
    if (isBackend) {
        val schemaToValidate = frozenSchema ?: toolSet?.schemaJson(candidate.toolName) ?: liveSchema
        val primary = validateBackendToolArguments(candidate.toolName, candidate.argumentsJson, schemaToValidate)
        if (primary is ToolArgumentValidationResult.Invalid) return primary.resultJson()
        if (liveSchema != null && schemaToValidate != null && liveSchema != schemaToValidate) {
            val live = validateBackendToolArguments(candidate.toolName, candidate.argumentsJson, liveSchema)
            if (live is ToolArgumentValidationResult.Invalid) return live.resultJson()
        }
    }
    val driftSchema = if (frozenSchema != null) liveSchema ?: frozenSchema else null
    val driftProviderId = if (isBackend) {
        descriptor?.providerId ?: pending.approvedInvocation.providerId
    } else {
        pending.approvedInvocation.providerId
    }
    return verifyApprovedInvocation(
        approved = pending.approvedInvocation,
        candidate = candidate,
        context = pending.context,
        backendToolName = pending.backendToolName,
        providerId = driftProviderId,
        schemaJson = driftSchema,
    )
}
