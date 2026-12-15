@file:OptIn(ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.state.hasDuplicateJsonKeys
import cc.noharry.agent.kernel.core.state.isUnsatisfyingTransportCode
import cc.noharry.agent.kernel.core.tools.CatalogVersionStaleException
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.McpRoutedCallResult
import cc.noharry.agent.kernel.core.tools.McpToolRef
import cc.noharry.agent.kernel.core.tools.ToolArgumentValidationResult
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.tools.backendToolCallResult
import cc.noharry.agent.kernel.core.tools.callFailureMessage
import cc.noharry.agent.kernel.core.tools.isCallFailure
import cc.noharry.agent.kernel.core.tools.parseCompletionImpact
import cc.noharry.agent.kernel.core.tools.toolUseResult
import cc.noharry.agent.kernel.core.tools.validateBackendToolArguments
import cc.noharry.agent.mcp.MCP_TRANSPORT_CODE
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ServiceAnswerCheck
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelImage
import kotlinx.coroutines.CancellationException
import okio.IOException

internal fun finalizeBackendAuthorization(
    authorized: ToolAuthorization,
    event: ModelEvent.ToolCall,
    context: MaterializerContext,
    backendToolName: String,
    policy: EffectiveToolExecutionPolicy?,
    liveRef: McpToolRef?,
    schemaJson: String?,
    actionDescriptor: RuntimeActionDescriptor?,
    obligationArgumentsJson: String,
    obligationId: String?,
): ToolAuthorization {
    val frozenPolicy = liveRef?.executionPolicy ?: policy
    val frozenSchema = liveRef?.descriptor?.inputSchemaJson ?: schemaJson
    return when (authorized) {
        is ToolAuthorization.Denied -> authorized
        is ToolAuthorization.RequiresConfirmation -> authorized.copy(
            pending = authorized.pending.copy(
                backendToolName = backendToolName,
                approvedInvocation = freezeApprovedInvocation(
                    toolUse = authorized.pending.toolUse,
                    context = context,
                    backendToolName = backendToolName,
                    providerId = liveRef?.serverId ?: actionDescriptor?.providerId,
                    originalToolName = liveRef?.originalToolName ?: actionDescriptor?.actionName,
                    schemaJson = frozenSchema,
                    executionPolicy = frozenPolicy,
                    completionImpact = actionDescriptor?.impact,
                ),
                executionPolicy = policy ?: liveRef?.executionPolicy,
                actionDescriptor = actionDescriptor,
                obligationArgumentsJson = obligationArgumentsJson,
                obligationId = obligationId,
            ),
        )
        is ToolAuthorization.Allowed -> applyExecutionPolicyAuthorization(
            authorization = authorized,
            event = event,
            context = context,
            backendToolName = backendToolName,
            policy = policy ?: liveRef?.executionPolicy,
            liveRef = liveRef,
            schemaJson = frozenSchema,
            actionDescriptor = actionDescriptor,
            obligationArgumentsJson = obligationArgumentsJson,
            obligationId = obligationId,
        )
    }
}

internal fun applyExecutionPolicyAuthorization(
    authorization: ToolAuthorization,
    event: ModelEvent.ToolCall,
    context: MaterializerContext,
    backendToolName: String,
    policy: EffectiveToolExecutionPolicy?,
    liveRef: McpToolRef? = null,
    schemaJson: String? = null,
    actionDescriptor: RuntimeActionDescriptor? = null,
    obligationArgumentsJson: String? = null,
    obligationId: String? = null,
): ToolAuthorization {
    if (authorization !is ToolAuthorization.Allowed) return authorization
    val effectivePolicy = policy ?: liveRef?.executionPolicy
    val approvalPolicy = policy?.takeIf { it.requiresApproval } ?: liveRef?.executionPolicy?.takeIf { it.requiresApproval }
        ?: return authorization.copy(resolvedRef = liveRef, executionPolicy = effectivePolicy)
    val frozenPolicy = liveRef?.executionPolicy ?: policy
    return ToolAuthorization.RequiresConfirmation(
        prompt = executionPolicyApprovalPrompt(event.name, approvalPolicy),
        pending = PendingNativeToolUse(
            toolUse = authorization.toolUse,
            context = context,
            backendToolName = backendToolName,
            toolCallId = event.id,
            alwaysAsk = false,
            approvedInvocation = freezeApprovedInvocation(
                toolUse = authorization.toolUse,
                context = context,
                backendToolName = backendToolName,
                providerId = liveRef?.serverId ?: actionDescriptor?.providerId,
                originalToolName = liveRef?.originalToolName ?: actionDescriptor?.actionName,
                schemaJson = liveRef?.descriptor?.inputSchemaJson ?: schemaJson,
                executionPolicy = frozenPolicy,
                completionImpact = actionDescriptor?.impact,
            ),
            executionPolicy = policy ?: liveRef?.executionPolicy,
            actionDescriptor = actionDescriptor,
            obligationArgumentsJson = obligationArgumentsJson,
            obligationId = obligationId,
        ),
    )
}

internal fun executionPolicyApprovalPrompt(
    toolName: String,
    policy: EffectiveToolExecutionPolicy,
): String {
    val effect = policy.effectKind.name.lowercase()
    return when {
        policy.trustLevel == ToolExecutionTrustLevel.UNTRUSTED_MCP ->
            "Approve tool $toolName from an untrusted MCP server (effect: $effect)?"
        policy.effectKind == RuntimeEffectKind.MUTATING ->
            "Approve mutating tool $toolName (effect: $effect)?"
        else ->
            "Approve tool $toolName (effect: $effect)?"
    }
}

internal suspend fun executeWithTransportLossRetry(
    allowTransportRetry: Boolean,
    serviceAnswer: ServiceAnswerCheck,
    notFound: () -> BackendOutcome,
    onAttemptRouted: suspend (McpRoutedCallResult) -> Unit,
    onFinalRouted: (McpRoutedCallResult) -> Unit,
    wasDispatched: () -> Boolean = { false },
    mayMutate: Boolean = true,
    verifyTarget: suspend () -> DispatchTargetCheck,
    invoke: suspend (DispatchTargetCheck.Ready) -> McpRoutedCallResult?,
): BackendOutcome {
    val maxAttempts = if (allowTransportRetry) MAX_TRANSPORT_LOSS_ATTEMPTS else 1
    var uncertain = false
    var attempt = 0
    while (true) {
        attempt += 1
        val target = when (val checked = verifyTarget()) {
            is DispatchTargetCheck.Ready -> checked
            is DispatchTargetCheck.Rejected -> return checked.outcome.afterLostReceipt(uncertain)
        }
        val routed = try {
            invoke(target)
        } catch (_: CatalogVersionStaleException) {
            attempt -= 1
            continue
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!error.isCallFailure()) throw error
            if (mayMutate && wasDispatched()) uncertain = true
            if (attempt < maxAttempts && error.isTransportLossFailure()) continue
            val message = error.callFailureMessage("MCP provider call failed.")
            if (uncertain) {
                return BackendOutcome(backendUnknownCommitResult(message), commitStatus = RuntimeCommitStatus.UNKNOWN)
            }
            return BackendOutcome(backendFailedResult(message, retryable = allowTransportRetry && error is Exception))
        } ?: return notFound().afterLostReceipt(uncertain)
        onAttemptRouted(routed)
        val outcome = routed.result.backendOutcome(serviceAnswer, allowRetryable = allowTransportRetry)
        val failed = !routed.result.success && !outcome.serviceAnswered
        if (failed && outcome.commitStatus == null && mayMutate && wasDispatched() &&
            backendToolCallResult(routed.result.resultJson).code == MCP_TRANSPORT_CODE
        ) uncertain = true
        if (attempt < maxAttempts && failed && routed.result.retryable && !outcome.commitStatus.blocksAutomaticRetry()) continue
        onFinalRouted(routed)
        return outcome.afterLostReceipt(uncertain, routed.result.success)
    }
}

// A refusal on a later attempt says nothing about an earlier dispatch that lost its receipt.
private fun BackendOutcome.afterLostReceipt(uncertain: Boolean, success: Boolean = false): BackendOutcome {
    if (!uncertain || commitStatus != null) return this
    val report = backendToolCallResult(json)
    return if (success && report.ok && !isUnsatisfyingTransportCode(report.code)) this
    else failedWithReceipt(json, RuntimeCommitStatus.UNKNOWN)
}

private fun Throwable.isTransportLossFailure(): Boolean = this is IOException

private const val MAX_TRANSPORT_LOSS_ATTEMPTS = 2

internal fun confirmedResult(
    resultJson: String,
    source: ToolSource,
    images: List<ModelImage> = emptyList(),
): ConfirmedToolUseResult = ConfirmedToolUseResult(
    resultJson = resultJson,
    parsed = if (source == ToolSource.BACKEND) backendToolCallResult(resultJson) else toolUseResult(resultJson),
    images = images,
)

internal fun ToolAuthorization.validatedBackendRewrite(
    toolName: String,
    schemaJson: String?,
): ToolAuthorization = when (this) {
    is ToolAuthorization.Allowed -> validateBackendToolUse(toolUse, toolName, schemaJson) ?: this
    is ToolAuthorization.RequiresConfirmation -> validateBackendToolUse(pending.toolUse, toolName, schemaJson) ?: this
    is ToolAuthorization.Denied -> this
}

internal fun ToolAuthorization.rejectDuplicateKeys(toolName: String): ToolAuthorization = when (this) {
    is ToolAuthorization.Allowed ->
        if (hasDuplicateJsonKeys(toolUse.argumentsJson)) ToolAuthorization.Denied(duplicateJsonKeysResult(toolName)) else this
    is ToolAuthorization.RequiresConfirmation ->
        if (hasDuplicateJsonKeys(pending.toolUse.argumentsJson)) ToolAuthorization.Denied(duplicateJsonKeysResult(toolName)) else this
    is ToolAuthorization.Denied -> this
}

private fun validateBackendToolUse(
    toolUse: ToolUse,
    toolName: String,
    schemaJson: String?,
): ToolAuthorization.Denied? {
    if (hasDuplicateJsonKeys(toolUse.argumentsJson)) {
        return ToolAuthorization.Denied(duplicateJsonKeysResult(toolName))
    }
    return when (val validation = validateBackendToolArguments(toolName, toolUse.argumentsJson, schemaJson)) {
        is ToolArgumentValidationResult.Invalid -> ToolAuthorization.Denied(validation.resultJson())
        is ToolArgumentValidationResult.Valid -> null
    }
}

internal fun PendingNativeToolUse.toToolCallEvent(toolUse: ToolUse): ModelEvent.ToolCall =
    ModelEvent.ToolCall(id = toolCallId, name = toolUse.toolName, argumentsJson = toolUse.argumentsJson)

internal fun mcpToolsCallJson(id: String, toolName: String, argumentsJson: String): String =
    """{"jsonrpc":"2.0","id":"${id.escapeJsonAttr()}","method":"tools/call","params":{"name":"${toolName.escapeJsonAttr()}","arguments":${argumentsJson.asJsonObjectLiteral()}}}"""

private fun String.asJsonObjectLiteral(): String {
    val trimmed = trim()
    return if (trimmed.startsWith("{") && trimmed.endsWith("}")) trimmed else "{}"
}

private fun String.escapeJsonAttr(): String = replace("\\", "\\\\").replace("\"", "\\\"")

internal sealed interface DispatchTargetCheck {
    data class Ready(val ref: McpToolRef?, val snapshotVersion: Long? = null) : DispatchTargetCheck
    data class Rejected(val outcome: BackendOutcome) : DispatchTargetCheck
}

internal suspend fun ToolProviderRegistry.verifyAuthorizedDispatchTarget(
    qualifiedName: String,
    context: MaterializerContext,
    resolvedRef: McpToolRef?,
    verifyAuthorizedRef: Boolean,
): DispatchTargetCheck {
    if (resolvedRef == null) return DispatchTargetCheck.Ready(null)
    if (!verifyAuthorizedRef) {
        currentConfirmationVersion(resolvedRef)?.let { return DispatchTargetCheck.Ready(resolvedRef, it) }
    }
    val (current, version) = toolRefWithVersion(qualifiedName, context)
    if (current == null) return DispatchTargetCheck.Rejected(BackendOutcome(unknownBackendToolResult(qualifiedName)))
    if (current !== resolvedRef && !current.matchesAuthorizedTarget(resolvedRef)) {
        val rejected = approvalDriftRejectedResult(
            qualifiedName,
            "Tool descriptor or execution policy changed before dispatch; re-authorization is required.",
        )
        return DispatchTargetCheck.Rejected(BackendOutcome(rejected))
    }
    return DispatchTargetCheck.Ready(current, version)
}

private fun McpToolRef.matchesAuthorizedTarget(authorized: McpToolRef): Boolean =
    provider === authorized.provider &&
        serverId == authorized.serverId &&
        originalToolName == authorized.originalToolName &&
        executionPolicy.toFrozenSnapshot() == authorized.executionPolicy.toFrozenSnapshot() &&
        parseCompletionImpact(descriptor.completionImpact) == parseCompletionImpact(authorized.descriptor.completionImpact) &&
        canonicalSchemaJson(descriptor.inputSchemaJson) == canonicalSchemaJson(authorized.descriptor.inputSchemaJson)
