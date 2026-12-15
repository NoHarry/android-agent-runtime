@file:OptIn(ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.McpRoutedCallResult
import cc.noharry.agent.kernel.core.tools.ToolArgumentValidationResult
import cc.noharry.agent.kernel.core.tools.backendToolCallResult
import cc.noharry.agent.kernel.core.tools.callFailureMessage
import cc.noharry.agent.kernel.core.tools.isCallFailure
import cc.noharry.agent.kernel.core.tools.toolUseResult
import cc.noharry.agent.kernel.core.tools.validateBackendToolArguments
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

internal fun applyExecutionPolicyAuthorization(
    authorization: ToolAuthorization,
    event: ModelEvent.ToolCall,
    context: MaterializerContext,
    backendToolName: String,
    policy: EffectiveToolExecutionPolicy?,
    schemaJson: String? = null,
    actionDescriptor: RuntimeActionDescriptor? = null,
): ToolAuthorization {
    if (authorization !is ToolAuthorization.Allowed) return authorization
    if (policy == null || !policy.requiresApproval) return authorization
    return ToolAuthorization.RequiresConfirmation(
        prompt = executionPolicyApprovalPrompt(event.name, policy),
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
                providerId = actionDescriptor?.providerId,
                schemaJson = schemaJson,
            ),
            executionPolicy = policy,
            actionDescriptor = actionDescriptor,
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
    invoke: suspend () -> McpRoutedCallResult?,
): BackendOutcome {
    val maxAttempts = if (allowTransportRetry) MAX_TRANSPORT_LOSS_ATTEMPTS else 1
    var attempt = 0
    while (true) {
        attempt += 1
        val routed = try {
            invoke()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!error.isCallFailure()) throw error
            if (attempt < maxAttempts && error.isTransportLossFailure()) continue
            val message = error.callFailureMessage("MCP provider call failed.")
            if (wasDispatched() && !allowTransportRetry) {
                return BackendOutcome(backendUnknownCommitResult(message), commitStatus = RuntimeCommitStatus.UNKNOWN)
            }
            return BackendOutcome(backendFailedResult(message, retryable = allowTransportRetry && error is Exception))
        } ?: return notFound()
        onAttemptRouted(routed)
        val unknownCommit = routed.result.hasUnknownCommitStatus()
        val outcome = routed.result.backendOutcome(serviceAnswer, allowRetryable = allowTransportRetry)
        val shouldRetryResult = !unknownCommit && !routed.result.success && !outcome.serviceAnswered && routed.result.retryable
        if (attempt < maxAttempts && shouldRetryResult) continue
        onFinalRouted(routed)
        return outcome
    }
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

private fun validateBackendToolUse(
    toolUse: ToolUse,
    toolName: String,
    schemaJson: String?,
): ToolAuthorization.Denied? = when (val validation = validateBackendToolArguments(toolName, toolUse.argumentsJson, schemaJson)) {
    is ToolArgumentValidationResult.Invalid -> ToolAuthorization.Denied(validation.resultJson())
    is ToolArgumentValidationResult.Valid -> null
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
