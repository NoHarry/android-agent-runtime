@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.state.normalizeTransportResult
import cc.noharry.agent.kernel.core.tools.DynamicToolSet
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.McpDebugCallRecord
import cc.noharry.agent.kernel.core.tools.McpRoutedCallResult
import cc.noharry.agent.kernel.core.tools.McpToolRef
import cc.noharry.agent.kernel.core.tools.ParsedToolArguments
import cc.noharry.agent.kernel.core.tools.RuntimeMcpDebugTraceSink
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.tools.cancelledToolResult
import cc.noharry.agent.kernel.core.tools.parseToolArguments
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.ExecRequest
import cc.noharry.agent.spi.RuntimeActionOutcome
import cc.noharry.agent.spi.RuntimeActionStatus
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.ToolUseResult
import cc.noharry.agent.spi.model.ModelImage
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal fun RuntimeObligationLedger.requiredObligationId(
    runId: String,
    descriptor: RuntimeActionDescriptor?,
    argumentsJson: String,
): String? {
    if (descriptor == null) return null
    if (descriptor.effectKind != RuntimeEffectKind.MUTATING) return null
    if (descriptor.impact != CompletionImpact.REQUIRED_ON_CALL) return null
    return obligationId(runId, descriptor, argumentsJson)
}

internal fun RuntimeObligationLedger.recordBackendOutcome(
    descriptor: RuntimeActionDescriptor?,
    obligationId: String?,
    resultJson: String,
    success: Boolean = true,
    explicitCommitStatus: RuntimeCommitStatus? = null,
) {
    if (descriptor == null || obligationId == null) return
    recordOutcome(
        normalizeTransportResult(
            obligationId = obligationId,
            actionName = descriptor.actionName,
            success = success,
            resultJson = resultJson,
            explicitCommitStatus = explicitCommitStatus,
        ),
    )
}

internal fun RuntimeObligationLedger.recordBackendDenied(
    descriptor: RuntimeActionDescriptor,
    obligationId: String,
    resultJson: String,
    status: RuntimeActionStatus,
    commitStatus: RuntimeCommitStatus,
) {
    recordOutcome(
        RuntimeActionOutcome(
            obligationId = obligationId,
            actionName = descriptor.actionName,
            status = status,
            commitStatus = commitStatus,
            safeCode = normalizeTransportResult(obligationId, descriptor.actionName, false, resultJson).safeCode,
            retryable = false,
        ),
    )
}

internal fun RuntimeObligationLedger.recordBackendCancellation(
    descriptor: RuntimeActionDescriptor?,
    obligationId: String?,
    toolName: String,
    unknownCommit: Boolean,
) {
    if (descriptor == null || obligationId == null) return
    val commit = if (unknownCommit) RuntimeCommitStatus.UNKNOWN else RuntimeCommitStatus.NOT_COMMITTED
    val cancelledJson = cancelledToolResult(toolName, commit.name.takeIf { unknownCommit })
    recordBackendDenied(descriptor, obligationId, cancelledJson, RuntimeActionStatus.CANCELLED, commit)
}

internal fun RuntimeObligationLedger.recordBackendException(
    descriptor: RuntimeActionDescriptor?,
    obligationId: String?,
    failure: RuntimeException,
    allowTransportRetry: Boolean,
    dispatched: Boolean,
) {
    if (descriptor == null || obligationId == null) return
    val message = failure.message ?: "MCP provider call failed."
    if (dispatched) {
        recordBackendOutcome(
            descriptor = descriptor,
            obligationId = obligationId,
            resultJson = backendUnknownCommitResult(message),
            success = false,
            explicitCommitStatus = RuntimeCommitStatus.UNKNOWN,
        )
    } else {
        recordBackendOutcome(
            descriptor = descriptor,
            obligationId = obligationId,
            resultJson = backendFailedResult(message, allowTransportRetry),
            success = false,
        )
    }
}

internal sealed interface PreparedToolUse {
    data class Allowed(val toolUse: ToolUse) : PreparedToolUse

    data class Denied(val resultJson: String) : PreparedToolUse

    data class RequiresConfirmation(val outcome: RoundOutcome) : PreparedToolUse
}

internal data class ConfirmedToolUseResult(
    val resultJson: String,
    val parsed: ToolUseResult,
    /** Images the provider returned with the confirmed call, for the tool-result message. */
    val images: List<ModelImage> = emptyList(),
)

internal sealed interface ConfirmedAuthorization {
    data class Approved(
        val toolUse: ToolUse,
        val descriptor: RuntimeActionDescriptor?,
        val resolvedRef: McpToolRef? = null,
        val canonicalArgumentsJson: String? = null,
    ) : ConfirmedAuthorization

    data class Rejected(val resultJson: String) : ConfirmedAuthorization
}

internal fun PendingNativeToolUse.effectiveObligationArgumentsJson(): String =
    obligationArgumentsJson ?: written?.argumentsJson ?: toolUse.argumentsJson

internal fun RuntimeObligationLedger.resolveConfirmedObligationId(
    pending: PendingNativeToolUse,
    descriptor: RuntimeActionDescriptor?,
): String? = pending.obligationId ?: requiredObligationId(
    pending.context.runId,
    descriptor,
    pending.effectiveObligationArgumentsJson(),
)

internal fun RuntimeObligationLedger.recordConfirmedDeniedObligation(
    pending: PendingNativeToolUse,
    descriptor: RuntimeActionDescriptor?,
    resultJson: String,
) {
    val resolvedDescriptor = descriptor ?: return
    val obligationId = resolveConfirmedObligationId(pending, resolvedDescriptor) ?: return
    recordBackendDenied(resolvedDescriptor, obligationId, resultJson, RuntimeActionStatus.DENIED, RuntimeCommitStatus.NOT_COMMITTED)
}

internal fun RuntimeObligationLedger.declarePendingBackendObligation(
    pending: PendingNativeToolUse,
    toolSet: DynamicToolSet?,
) {
    if (pending.toolUse.source != cc.noharry.agent.spi.ToolSource.BACKEND) return
    val descriptor = pending.actionDescriptor ?: toolSet?.actionDescriptor(pending.toolUse.toolName) ?: return
    declareRequiredMutating(pending.context.runId, descriptor, pending.effectiveObligationArgumentsJson())
}

internal suspend fun ToolProviderRegistry.dispatchBackendCall(
    resolvedRef: McpToolRef?,
    qualifiedName: String,
    argumentsJson: String,
    context: MaterializerContext,
    operationId: String,
    beforeDispatchContext: suspend () -> CoroutineContext,
    expectedSnapshotVersion: Long? = null,
    onBeforeDispatch: () -> Unit,
): McpRoutedCallResult? = if (resolvedRef != null) {
    callResolvedTool(
        resolvedRef, argumentsJson, context, operationId, onBeforeDispatch, beforeDispatchContext, expectedSnapshotVersion,
    )
} else {
    callTool(qualifiedName, argumentsJson, context, operationId, onBeforeDispatch, beforeDispatchContext)
}

internal suspend fun RuntimeMcpDebugTraceSink.recordRoutedTrace(
    routed: McpRoutedCallResult,
    context: MaterializerContext,
    argumentsJson: String,
) {
    val trace = routed.result.trace ?: return
    record(
        McpDebugCallRecord(
            runId = context.runId,
            toolName = routed.tool.qualifiedName,
            callJson = mcpToolsCallJson(context.requestId.ifBlank { context.runId }, routed.tool.originalToolName, argumentsJson),
            validationOk = trace.validationOk,
            validationCode = trace.validationCode,
            validationMessage = trace.validationMessage,
            validationSchemaPath = trace.validationSchemaPath,
        ),
    )
}

internal fun elapsedMs(startNanos: Long): Long =
    (PlatformClock.monotonicNanos() - startNanos).coerceAtLeast(0L) / 1_000_000L

internal const val NETWORK_ACTIVITY_ALLOWED = "allowed"
internal const val NETWORK_ACTIVITY_CONFIRMATION_REQUIRED = "confirmation_required"
internal const val NETWORK_ACTIVITY_HOOK_CONFIRMATION = "hook_confirmation_required"
internal const val NETWORK_ACTIVITY_HOOK_DENIED = "hook_denied"
internal const val NETWORK_ACTIVITY_POLICY_DENIED = "policy_denied"

internal class ExecBridgePausedException(val outcome: RoundOutcome) : RuntimeException("Exec bridge paused.")

internal fun execRequest(runId: String, argumentsJson: String): ExecRequest {
    val json = when (val parsed = parseToolArguments("exec_js", argumentsJson)) {
        is ParsedToolArguments.Valid -> parsed.arguments
        is ParsedToolArguments.Invalid -> return ExecRequest(runId, "", DEFAULT_EXEC_TIMEOUT_MS, DEFAULT_EXEC_OUTPUT_TOKEN_BUDGET)
    }
    return ExecRequest(
        runId = runId,
        code = json.stringField("code").orEmpty(),
        timeoutMillis = json.stringField("timeout_ms")?.toLongOrNull() ?: DEFAULT_EXEC_TIMEOUT_MS,
        outputTokenBudget = json.stringField("output_token_budget")?.toIntOrNull() ?: DEFAULT_EXEC_OUTPUT_TOKEN_BUDGET,
    )
}

private fun kotlinx.serialization.json.JsonObject.stringField(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private val execToolIdLock = PlatformReentrantLock()
private var execToolId = 0
internal fun nextExecToolId(): Int = execToolIdLock.withLock { ++execToolId }

private val operationIdLock = PlatformReentrantLock()
private var operationSeq = 0L
internal fun nextLogicalOperationId(runId: String, toolCallId: String, qualifiedName: String): String {
    val seq = operationIdLock.withLock { ++operationSeq }
    val runPart = runId.ifBlank { "run" }
    val callPart = toolCallId.ifBlank { qualifiedName }
    return "$runPart:$callPart:$seq"
}

private const val DEFAULT_EXEC_TIMEOUT_MS = 5_000L
private const val DEFAULT_EXEC_OUTPUT_TOKEN_BUDGET = 512
