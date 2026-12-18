@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalState
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.RespondResult
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Coordinates deadline-bounded and interruptible waits for approvals and user answers. */
internal class TurnWaitCoordinator(
    private val coordinator: TreeCoordinator,
    private val emitBoth: suspend (SessionId, DefaultTurnHandle, TurnEvent) -> Unit,
) {
    suspend fun awaitApproval(state: TurnState, approval: PendingApproval, exec: TurnExecCtx): TurnCommand {
        val decisionDeferred = CompletableDeferred<ApprovalInput>()
        val live = LiveApproval(
            ItemId(approval.approvalId), state.turnId, approval.call.toolName,
            coordinator.redactor.redactHostView(approval.call.argumentsJson), approval.domain,
            coordinator.redactor.redactHostView(approval.reason), approval.alwaysAsk, approval.expiresAtEpochMillis, decisionDeferred,
        )
        emitBoth(state.sessionId, exec.handle, TurnEvent.ItemStarted(live))
        val timeout = effectiveWaitTimeout(state, approval.expiresAtEpochMillis)
        return try {
            if (timeout != null && timeout <= 0L) {
                return TurnCommand.BudgetExceeded(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Approval wait timed out.")
            }
            val waitBody: suspend () -> TurnCommand = {
                select {
                    decisionDeferred.onAwait { input -> TurnCommand.ApprovalResolved(approval.approvalId, input.approved, input.scope, "USER", input.reason) }
                    exec.active.interruptSignal.onAwait { reason -> TurnCommand.InterruptRequested(reason) }
                }
            }
            if (timeout != null) withTimeout(timeout) { waitBody() } else waitBody()
        } catch (_: TimeoutCancellationException) {
            TurnCommand.BudgetExceeded(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Turn deadline expired while waiting for approval.")
        } finally {
            withContext(NonCancellable) { live.markClosed() }
        }
    }

    suspend fun awaitAnswer(state: TurnState, questionId: String, exec: TurnExecCtx): TurnCommand {
        val timeout = remainingMillis(state)
        if (timeout != null && timeout <= 0L) {
            return TurnCommand.BudgetExceeded(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Turn deadline expired while waiting for answer.")
        }
        val waitBody: suspend () -> TurnCommand = {
            select {
                exec.active.committedSteers.onReceive { steer ->
                    TurnCommand.SteerQueued(steer.requestId, steer.text, steer.answering ?: questionId, steer.shown, alreadyCommitted = true)
                }
                exec.active.interruptSignal.onAwait { reason -> TurnCommand.InterruptRequested(reason) }
            }
        }
        return try {
            if (timeout != null) withTimeout(timeout) { waitBody() } else waitBody()
        } catch (_: TimeoutCancellationException) {
            TurnCommand.BudgetExceeded(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Turn deadline expired while waiting for answer.")
        }
    }

    fun remainingMillis(state: TurnState): Long? = state.deadlineEpochMillis?.let { it - coordinator.nowMillis() }

    private fun effectiveWaitTimeout(state: TurnState, expiresAtEpochMillis: Long?): Long? {
        val now = coordinator.nowMillis()
        val turnRem = state.deadlineEpochMillis?.let { it - now }
        val expRem = expiresAtEpochMillis?.let { it - now }
        return when {
            turnRem != null && expRem != null -> minOf(turnRem, expRem)
            turnRem != null -> turnRem
            else -> expRem
        }
    }

    private data class ApprovalInput(val approved: Boolean, val scope: SessionApprovalScope?, val reason: String?)

    private class LiveApproval(
        override val id: ItemId,
        override val turnId: TurnId,
        override val tool: String,
        override val arguments: String,
        override val domain: String,
        override val reason: String,
        override val alwaysAsk: Boolean,
        override val expiresAtEpochMillis: Long?,
        private val decision: CompletableDeferred<ApprovalInput>,
    ) : SessionItem.Approval() {
        private val mutex = Mutex()
        private var currentState: ApprovalState = ApprovalState.PENDING
        private var closed: Boolean = false

        override val state: ApprovalState get() = currentState
        override val status: ItemStatus get() = if (currentState == ApprovalState.PENDING) ItemStatus.IN_PROGRESS else ItemStatus.COMPLETED

        override suspend fun approve(scope: SessionApprovalScope): RespondResult = respond(true, scope, null)
        override suspend fun deny(reason: String?): RespondResult = respond(false, null, reason)
        suspend fun markClosed() { mutex.withLock { closed = true } }

        private suspend fun respond(approved: Boolean, scope: SessionApprovalScope?, reason: String?): RespondResult {
            val result = mutex.withLock {
                when {
                    closed && currentState == ApprovalState.PENDING -> RespondResult.NOT_FOUND
                    currentState != ApprovalState.PENDING -> RespondResult.ALREADY_ANSWERED
                    else -> {
                        currentState = if (approved) ApprovalState.APPROVED else ApprovalState.DENIED
                        RespondResult.ACCEPTED
                    }
                }
            }
            if (result == RespondResult.ACCEPTED) decision.complete(ApprovalInput(approved, scope, reason))
            return result
        }
    }
}
