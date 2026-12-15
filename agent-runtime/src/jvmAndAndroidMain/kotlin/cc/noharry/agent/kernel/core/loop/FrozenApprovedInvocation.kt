@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.state.canonicalActionArguments
import cc.noharry.agent.kernel.core.state.canonicalJsonElement
import cc.noharry.agent.kernel.core.state.hasDuplicateJsonKeys
import cc.noharry.agent.kernel.core.tools.DynamicToolSet
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.McpToolRef
import cc.noharry.agent.kernel.core.tools.ToolArgumentValidationResult
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.tools.parseCompletionImpact
import cc.noharry.agent.kernel.core.tools.validateBackendToolArguments
import cc.noharry.agent.platform.PlatformSha256
import cc.noharry.agent.runtime.thread.approvalDomain
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val APPROVAL_DRIFT_REJECTED_CODE = "APPROVAL_DRIFT_REJECTED"

/** Semantic execution policy fields frozen into an approved invocation snapshot (excluding raw schemaDigest). */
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

internal fun canonicalSchemaJson(schemaJson: String?): String? =
    schemaJson?.takeIf { it.isNotBlank() }?.let(::canonicalActionArguments)

/**
 * Cryptographically bound snapshot of the exact tool invocation the user approved.
 * Post-confirmation execution verifies canonical arguments, routed target identity, canonical schema,
 * effective execution policy, completion impact, scope, and digest against this snapshot.
 */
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
    fun verifyIntegrity(): Boolean =
        digest == frozenInvocationDigest(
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
    context: MaterializerContext,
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
    context: MaterializerContext,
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
        executionPolicy?.let { policy ->
            put("policyEffectKind", policy.effectKind.name)
            put("policyFlushBeforeCall", policy.flushBeforeCall)
            put("policyParallelReadOnlySafe", policy.parallelReadOnlySafe)
            put("policyRequiresApproval", policy.requiresApproval)
            put("policyRetryableOnTransportLoss", policy.retryableOnTransportLoss)
            put("policyTrustLevel", policy.trustLevel.name)
        }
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

internal fun duplicateJsonKeysResult(toolName: String): String = buildJsonObject {
    put("ok", false)
    put("code", RuntimeErrorCode.SCHEMA_VALIDATION_FAILED.wireCode)
    put("tool", toolName)
    put("message", "Tool $toolName arguments must not contain duplicate JSON object keys.")
    put("commitStatus", RuntimeCommitStatus.NOT_COMMITTED.name)
    put("retryable", false)
}.toString()

internal sealed interface ConfirmedCandidateValidation {
    data class Valid(
        val resolvedRef: McpToolRef?,
        val canonicalArgumentsJson: String,
    ) : ConfirmedCandidateValidation

    data class Rejected(val resultJson: String) : ConfirmedCandidateValidation
}

internal suspend fun validateConfirmedCandidate(
    pending: PendingNativeToolUse,
    candidate: ToolUse,
    toolSet: DynamicToolSet?,
    descriptor: RuntimeActionDescriptor?,
    mcpRegistry: ToolProviderRegistry,
    activations: ToolActivationStore?,
): ConfirmedCandidateValidation {
    if (hasDuplicateJsonKeys(candidate.argumentsJson) || hasDuplicateJsonKeys(pending.toolUse.argumentsJson)) {
        return ConfirmedCandidateValidation.Rejected(duplicateJsonKeysResult(candidate.toolName))
    }
    val isBackend = pending.toolUse.source == ToolSource.BACKEND || candidate.source == ToolSource.BACKEND
    val qualifiedName = pending.backendToolName ?: candidate.toolName
    val verifyBackend = isBackend && mcpRegistry.isConfigured
    val liveRef = if (verifyBackend) mcpRegistry.resolveForConfirmation(qualifiedName, pending.context, activations) else null
    val approved = pending.approvedInvocation
    if (verifyBackend && liveRef == null && approved.hasFrozenBackendTarget()) {
        return ConfirmedCandidateValidation.Rejected(approvalDriftRejectedResult(
            candidate.toolName, "Approved backend tool target is no longer present in the live catalog; fresh confirmation required.",
        ))
    }
    val pendingImpact = pending.actionDescriptor?.impact
    val liveImpact = liveRef?.let { parseCompletionImpact(it.descriptor.completionImpact) } ?: pendingImpact
    if (isBackend && (pendingImpact != approved.completionImpact || liveImpact != approved.completionImpact)) {
        return ConfirmedCandidateValidation.Rejected(approvalDriftRejectedResult(
            candidate.toolName, "The action's completion impact changed. Fresh confirmation is required.",
        ))
    }
    val liveSchema = liveRef?.descriptor?.inputSchemaJson
    if (isBackend) {
        validateBackendConfirmedSchema(pending, candidate, toolSet, liveSchema)?.let {
            return ConfirmedCandidateValidation.Rejected(it)
        }
    }
    val driftError = verifyApprovedInvocation(
        approved = approved,
        candidate = candidate,
        context = pending.context,
        backendToolName = pending.backendToolName,
        providerId = if (isBackend && approved.providerId != null) liveRef?.serverId ?: descriptor?.providerId else approved.providerId,
        originalToolName = if (isBackend && approved.originalToolName != null) liveRef?.originalToolName ?: descriptor?.actionName else approved.originalToolName,
        schemaJson = if (approved.schemaJson != null) liveSchema ?: approved.schemaJson else null,
        completionImpact = liveImpact,
        executionPolicy = if (isBackend && approved.executionPolicy != null) {
            liveRef?.executionPolicy ?: toolSet?.executionPolicy(candidate.toolName)
        } else null,
    )
    return if (driftError != null) ConfirmedCandidateValidation.Rejected(driftError)
    else ConfirmedCandidateValidation.Valid(liveRef, approved.canonicalArgumentsJson)
}

private fun FrozenApprovedInvocation.hasFrozenBackendTarget(): Boolean =
    providerId != null || originalToolName != null || executionPolicy != null

private fun validateBackendConfirmedSchema(
    pending: PendingNativeToolUse,
    candidate: ToolUse,
    toolSet: DynamicToolSet?,
    liveSchema: String?,
): String? {
    val frozenSchema = pending.approvedInvocation.schemaJson
    val schemaToValidate = frozenSchema ?: toolSet?.schemaJson(candidate.toolName) ?: liveSchema
    val primary = validateBackendToolArguments(candidate.toolName, candidate.argumentsJson, schemaToValidate)
    if (primary is ToolArgumentValidationResult.Invalid) return primary.resultJson()
    if (liveSchema != null && schemaToValidate != null && canonicalSchemaJson(liveSchema) != canonicalSchemaJson(schemaToValidate)) {
        val live = validateBackendToolArguments(candidate.toolName, candidate.argumentsJson, liveSchema)
        if (live is ToolArgumentValidationResult.Invalid) return live.resultJson()
    }
    return null
}
