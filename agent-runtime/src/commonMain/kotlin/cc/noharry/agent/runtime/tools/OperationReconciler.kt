@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.tools

import cc.noharry.agent.spi.OperationResolution
import cc.noharry.agent.spi.RuntimeActionStatus
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary

internal const val REQUIRED_ACTION_UNRESOLVED_CODE: String = "REQUIRED_ACTION_UNRESOLVED"

/** One run-scoped tracked operation bound strictly to `(providerId, operationId)` (`BC-4`). */
internal data class TrackedOperation(
    val operationId: String,
    val providerId: String,
    val toolName: String,
    val requiredOnCall: Boolean,
    val status: RuntimeActionStatus,
    val commitStatus: RuntimeCommitStatus,
    val failureCode: String? = null,
) {
    val isSatisfied: Boolean
        get() = status == RuntimeActionStatus.SUCCEEDED &&
            (commitStatus == RuntimeCommitStatus.COMMITTED || commitStatus == RuntimeCommitStatus.NO_CHANGE_REQUIRED)
}

/**
 * Pure per-turn asynchronous operation ledger enforcing `BC-4` and `BC-5`:
 * - Required mutating operations (`REQUIRED_ON_CALL`) must reach `COMMITTED` or `NO_CHANGE_REQUIRED`.
 * - Reconciliation receipts strictly bind `(providerId, operationId)`; another provider can never
 *   resolve an operation even with the exact `operationId`.
 * - Timed-out dispatched operations settle as `UNKNOWN` and fail completion closed unless explicitly reconciled.
 */
internal class OperationReconciler {
    private val operations = linkedMapOf<String, TrackedOperation>()

    fun declareRequired(operationId: String, providerId: String, toolName: String): TrackedOperation {
        val existing = operations[operationId]
        if (existing != null && existing.isSatisfied) return existing
        return TrackedOperation(
            operationId = operationId,
            providerId = providerId,
            toolName = toolName,
            requiredOnCall = true,
            status = RuntimeActionStatus.DECLARED,
            commitStatus = RuntimeCommitStatus.NOT_COMMITTED,
        ).also { operations[operationId] = it }
    }

    fun recordDispatched(operationId: String) {
        val existing = operations[operationId] ?: return
        if (existing.isSatisfied) return
        operations[operationId] = existing.copy(
            status = RuntimeActionStatus.STARTED,
            commitStatus = RuntimeCommitStatus.UNKNOWN,
        )
    }

    fun recordTimedOutAfterDispatch(operationId: String, code: String = "TOOL_TIMEOUT") {
        val existing = operations[operationId] ?: return
        if (existing.isSatisfied) return
        operations[operationId] = existing.copy(
            status = RuntimeActionStatus.UNKNOWN,
            commitStatus = RuntimeCommitStatus.UNKNOWN,
            failureCode = code,
        )
    }

    fun recordOutcome(
        operationId: String,
        providerId: String,
        success: Boolean,
        commitStatus: RuntimeCommitStatus?,
        errorCode: String? = null,
    ) {
        val existing = operations[operationId] ?: return
        if (existing.providerId != providerId || existing.isSatisfied) return
        val effectiveCommit = commitStatus ?: if (success) RuntimeCommitStatus.COMMITTED else RuntimeCommitStatus.NOT_COMMITTED
        val nextStatus = when {
            effectiveCommit == RuntimeCommitStatus.UNKNOWN -> RuntimeActionStatus.UNKNOWN
            success && isTerminalSuccessCommit(effectiveCommit) -> RuntimeActionStatus.SUCCEEDED
            else -> RuntimeActionStatus.FAILED
        }
        val nextCode = when (nextStatus) {
            RuntimeActionStatus.SUCCEEDED -> null
            else -> errorCode ?: existing.failureCode
        }
        operations[operationId] = existing.copy(status = nextStatus, commitStatus = effectiveCommit, failureCode = nextCode)
    }

    fun applyResolutions(providerId: String, resolutions: List<OperationResolution>) {
        for (res in resolutions) {
            val existing = operations[res.operationId] ?: continue
            if (existing.providerId != providerId || existing.isSatisfied) continue
            if (res.commitStatus == RuntimeCommitStatus.UNKNOWN) {
                operations[res.operationId] = existing.copy(
                    status = RuntimeActionStatus.UNKNOWN,
                    commitStatus = RuntimeCommitStatus.UNKNOWN,
                    failureCode = res.safeCode ?: existing.failureCode,
                )
                continue
            }
            if (res.success && isTerminalSuccessCommit(res.commitStatus)) {
                operations[res.operationId] = existing.copy(
                    status = RuntimeActionStatus.SUCCEEDED,
                    commitStatus = res.commitStatus,
                    failureCode = null,
                )
            } else {
                operations[res.operationId] = existing.copy(
                    status = RuntimeActionStatus.FAILED,
                    commitStatus = res.commitStatus,
                    failureCode = res.safeCode ?: existing.failureCode,
                )
            }
        }
    }

    fun snapshot(): List<TrackedOperation> = operations.values.toList()

    fun hasUnresolvedRequired(): Boolean =
        operations.values.any { it.requiredOnCall && !it.isSatisfied }

    fun unresolvedCodes(): List<String> =
        operations.values
            .filter { it.requiredOnCall && !it.isSatisfied }
            .mapNotNull { it.failureCode?.takeIf(String::isNotBlank) }
            .distinct()

    fun completionSummary(interrupted: Boolean = false, failed: Boolean = false): RuntimeCompletionSummary {
        val required = operations.values.filter { it.requiredOnCall }
        val succeeded = required.count { it.isSatisfied }
        val unresolved = required.size - succeeded
        val outcome = when {
            interrupted -> if (succeeded > 0) RuntimeCompletionOutcome.PARTIAL else RuntimeCompletionOutcome.BLOCKED
            unresolved > 0 || failed -> RuntimeCompletionOutcome.FAILED
            else -> RuntimeCompletionOutcome.SUCCEEDED
        }
        return RuntimeCompletionSummary(
            outcome = outcome,
            requiredTotal = required.size,
            requiredSucceeded = succeeded,
            requiredUnresolved = unresolved,
            unresolvedCodes = unresolvedCodes(),
        )
    }

    private fun isTerminalSuccessCommit(commitStatus: RuntimeCommitStatus): Boolean =
        commitStatus == RuntimeCommitStatus.COMMITTED || commitStatus == RuntimeCommitStatus.NO_CHANGE_REQUIRED
}
