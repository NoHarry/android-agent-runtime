@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.ApprovalState
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.NoticeKind
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.runtime.session.KernelEvent
import cc.noharry.agent.runtime.tools.REQUIRED_ACTION_UNRESOLVED_CODE
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.store.DurabilityMode

/**
 * Pure functional Ring-1 turn state machine (`decide(state, cmd) -> TurnDecision`, ZERO I/O).
 *
 * Enforces commit-before-effect barriers (F4/F5/F6/F10), hard round/tool/wall budgets,
 * trusted standalone tool-proposed completion, and kernel precedence (interrupts, deadlines,
 * pending steers, and unresolved required obligations always outrank completion).
 */
internal object TurnStateMachine {
    fun decide(state: TurnState, cmd: TurnCommand): TurnDecision {
        if (state.phase == TurnPhase.TERMINAL) return TurnDecision(state)
        return when (cmd) {
            is TurnCommand.Start -> onStart(state, cmd)
            is TurnCommand.ModelProduced -> onModelProduced(state, cmd)
            is TurnCommand.ModelFailed -> onTerminalFailure(state, cmd.code, cmd.message, cmd.recoverable)
            is TurnCommand.ToolRequiresApproval -> onToolRequiresApproval(state, cmd)
            is TurnCommand.ApprovalResolved -> onApprovalResolved(state, cmd)
            is TurnCommand.ToolCompleted -> onToolCompleted(state, cmd)
            is TurnCommand.QuestionAsked -> onQuestionAsked(state, cmd)
            is TurnCommand.QuestionAnswered -> onQuestionAnswered(state, cmd)
            is TurnCommand.SteerQueued -> onSteerQueued(state, cmd)
            is TurnCommand.CompletionHookEvaluated -> onCompletionEvaluated(state, cmd)
            is TurnCommand.BudgetExceeded -> onTerminalFailure(state, cmd.code, cmd.message, recoverable = false)
            is TurnCommand.InterruptRequested -> onInterrupt(state, cmd)
        }
    }

    private fun onStart(state: TurnState, cmd: TurnCommand.Start): TurnDecision {
        if (state.phase != TurnPhase.READY) return TurnDecision(state)
        val started = KernelEvent.TurnStarted(state.turnId, state.spanId, cmd.inputText, cmd.shown)
        return TurnDecision(state.copy(phase = TurnPhase.RUNNING, round = 1), DurabilityMode.BARRIER_SYNC, listOf(started), listOf(TurnEffect.RunModelRound(1)))
    }

    private fun onModelProduced(state: TurnState, cmd: TurnCommand.ModelProduced): TurnDecision {
        if (state.interrupted) return onInterrupt(state, TurnCommand.InterruptRequested())
        val updatedUsage = cmd.usage?.let { state.usage.plusUsage(it) } ?: state.usage
        val usageEvents = if (cmd.usage != null || cmd.durationMillis != null) {
            listOf(KernelEvent.UsageRecorded(state.turnId, cmd.usage ?: Usage(), false, state.round, cmd.durationMillis, cmd.firstEventMillis, cmd.modelId, "COMPLETED"))
        } else emptyList()
        if (cmd.toolCalls.isNotEmpty()) return scheduleToolCalls(state, cmd, updatedUsage, usageEvents)
        val phase = if (state.pendingSteers.isNotEmpty()) MessagePhase.COMMENTARY else MessagePhase.FINAL
        val assistantEv = KernelEvent.AssistantMessage(state.turnId, cmd.text, phase, cmd.reasoning, cmd.thinkingSignature)
        if (state.pendingSteers.isNotEmpty()) {
            return advanceRoundOrFail(state.copy(usage = updatedUsage, pendingSteers = emptyList()), usageEvents + assistantEv, DurabilityMode.NO_SYNC)
        }
        val verifying = state.copy(phase = TurnPhase.VERIFYING, proposedFinalText = cmd.text, usage = updatedUsage, roundToolBatchSize = 0)
        return TurnDecision(verifying, DurabilityMode.NO_SYNC, usageEvents + assistantEv, listOf(TurnEffect.EvaluateCompletionHooks(cmd.text, state.round)))
    }

    private fun scheduleToolCalls(
        state: TurnState,
        cmd: TurnCommand.ModelProduced,
        updatedUsage: Usage,
        usageEvents: List<KernelEvent>,
    ): TurnDecision {
        if (state.toolCallCount >= state.budget.maxToolCalls) {
            return onTerminalFailure(
                state.copy(usage = updatedUsage), RuntimeErrorCode.MODEL_LOOP_BUDGET_EXCEEDED.wireCode,
                "Exceeded maxToolCalls (${state.budget.maxToolCalls}).", recoverable = false,
            )
        }
        val next = state.copy(
            phase = TurnPhase.RUNNING, toolCallCount = state.toolCallCount + 1, roundToolBatchSize = cmd.toolCalls.size,
            pendingToolQueue = cmd.toolCalls.drop(1), usage = updatedUsage,
        )
        return TurnDecision(next, DurabilityMode.NO_SYNC, usageEvents, listOf(TurnEffect.DispatchTool(cmd.toolCalls.first())))
    }

    private fun onToolRequiresApproval(state: TurnState, cmd: TurnCommand.ToolRequiresApproval): TurnDecision {
        val a = cmd.approval
        val asked = KernelEvent.ApprovalAsked(
            state.turnId, a.approvalId, a.call.callId, a.call.toolName, a.call.argumentsJson,
            a.domain, a.reason, a.frozen.digest, a.alwaysAsk, a.expiresAtEpochMillis,
        )
        return TurnDecision(state.copy(phase = TurnPhase.WAITING_APPROVAL, activeApproval = a), DurabilityMode.BARRIER_SYNC, listOf(asked), listOf(TurnEffect.AwaitApproval(a)))
    }

    private fun onApprovalResolved(state: TurnState, cmd: TurnCommand.ApprovalResolved): TurnDecision {
        val pending = state.activeApproval ?: return TurnDecision(state)
        if (pending.approvalId != cmd.approvalId) return TurnDecision(state)
        val decided = KernelEvent.ApprovalDecided(
            state.turnId, cmd.approvalId, if (cmd.approved) ApprovalState.APPROVED else ApprovalState.DENIED,
            cmd.scope, cmd.decidedBy, cmd.reason,
        )
        if (cmd.approved) {
            val remembered = if (cmd.scope == SessionApprovalScope.SESSION && !pending.alwaysAsk) state.rememberedDomains + pending.domain else state.rememberedDomains
            val next = state.copy(phase = TurnPhase.RUNNING, activeApproval = null, rememberedDomains = remembered)
            return TurnDecision(next, DurabilityMode.BARRIER_SYNC, listOf(decided), listOf(TurnEffect.DispatchTool(pending.call, pending.frozen, ApprovalSource.USER)))
        }
        val deniedOutput = """{"ok":false,"code":"APPROVAL_DENIED","message":"${(cmd.reason ?: "Denied by user").replace("\"", "'")}"}"""
        val events = listOf(
            decided,
            synthesizedToolStart(state.turnId, pending.call),
            KernelEvent.ToolResult(state.turnId, pending.call.callId, pending.call.toolName, deniedOutput, ItemStatus.FAILED, "APPROVAL_DENIED", "NOT_COMMITTED"),
        )
        return continueAfterTool(state.copy(phase = TurnPhase.RUNNING, activeApproval = null), events, DurabilityMode.BARRIER_SYNC)
    }

    private fun onToolCompleted(state: TurnState, cmd: TurnCommand.ToolCompleted): TurnDecision {
        val resultEvent = KernelEvent.ToolResult(
            state.turnId, cmd.callId, cmd.toolName, cmd.output, cmd.status,
            cmd.errorCode, cmd.commitStatus, cmd.providerId, cmd.operationId,
        )
        val events = buildList { cmd.synthesizedStart?.let { add(synthesizedToolStart(state.turnId, it)) }; add(resultEvent) }
        val standaloneProposal = cmd.proposeTurnCompletion && state.roundToolBatchSize == 1 && state.pendingToolQueue.isEmpty()
        return continueAfterTool(state, events, DurabilityMode.NO_SYNC, standaloneProposal, cmd.proposedCompletionText)
    }

    private fun synthesizedToolStart(turnId: TurnId, call: PendingToolCall): KernelEvent.ToolStarted =
        KernelEvent.ToolStarted(turnId, call.callId, call.toolName, ToolSource.BACKEND, argumentsJson = call.argumentsJson, acting = false, assistantText = call.assistantText, reasoning = call.reasoning, thinkingSignature = call.thinkingSignature)

    private fun continueAfterTool(
        state: TurnState,
        events: List<KernelEvent>,
        durability: DurabilityMode,
        proposeTurnCompletion: Boolean = false,
        proposedCompletionText: String? = null,
    ): TurnDecision {
        if (state.interrupted) {
            val finished = finishEvent(state, TurnStatus.INTERRUPTED, "", errorCode = "INTERRUPTED", errorMessage = "Interrupted")
            val next = state.copy(phase = TurnPhase.TERMINAL, activeApproval = null, pendingToolQueue = emptyList(), finalStatus = TurnStatus.INTERRUPTED)
            return TurnDecision(next, DurabilityMode.BARRIER_SYNC, events + closeActiveApprovalEvent(state, "Interrupted") + finished, listOf(TurnEffect.Finalize(TurnStatus.INTERRUPTED, "")))
        }
        val nextCall = state.pendingToolQueue.firstOrNull()
        if (nextCall != null) {
            if (state.toolCallCount >= state.budget.maxToolCalls) {
                val failed = onTerminalFailure(state, RuntimeErrorCode.MODEL_LOOP_BUDGET_EXCEEDED.wireCode, "Exceeded maxToolCalls (${state.budget.maxToolCalls}).", recoverable = false)
                return failed.copy(eventsToCommit = events + failed.eventsToCommit)
            }
            val next = state.copy(phase = TurnPhase.RUNNING, toolCallCount = state.toolCallCount + 1, pendingToolQueue = state.pendingToolQueue.drop(1))
            return TurnDecision(next, durability, events, listOf(TurnEffect.DispatchTool(nextCall)))
        }
        if (proposeTurnCompletion) {
            if (state.pendingSteers.isNotEmpty()) {
                return advanceRoundOrFail(state.copy(pendingSteers = emptyList(), roundToolBatchSize = 0), events, durability)
            }
            val proposed = proposedCompletionText.orEmpty()
            val verifying = state.copy(phase = TurnPhase.VERIFYING, proposedFinalText = proposed, roundToolBatchSize = 0)
            return TurnDecision(verifying, durability, events, listOf(TurnEffect.EvaluateCompletionHooks(proposed, state.round)))
        }
        return advanceRoundOrFail(state.copy(roundToolBatchSize = 0), events, durability)
    }

    private fun onQuestionAsked(state: TurnState, cmd: TurnCommand.QuestionAsked): TurnDecision {
        val ev = KernelEvent.QuestionAsked(state.turnId, cmd.questionId, cmd.text, cmd.choices, cmd.async, cmd.expiresAtEpochMillis)
        if (cmd.async) return TurnDecision(state, DurabilityMode.BARRIER_SYNC, listOf(ev))
        return TurnDecision(state.copy(phase = TurnPhase.WAITING_ANSWER, activeQuestionId = cmd.questionId), DurabilityMode.BARRIER_SYNC, listOf(ev), listOf(TurnEffect.AwaitAnswer(cmd.questionId)))
    }

    private fun onQuestionAnswered(state: TurnState, cmd: TurnCommand.QuestionAnswered): TurnDecision {
        if (state.phase != TurnPhase.WAITING_ANSWER || state.activeQuestionId != cmd.questionId) return TurnDecision(state)
        val ev = KernelEvent.QuestionAnswered(state.turnId, cmd.questionId, cmd.answerText)
        return advanceRoundOrFail(state.copy(phase = TurnPhase.RUNNING, activeQuestionId = null), listOf(ev), DurabilityMode.BARRIER_SYNC)
    }

    private fun onSteerQueued(state: TurnState, cmd: TurnCommand.SteerQueued): TurnDecision {
        val steerEv = if (cmd.alreadyCommitted) null else KernelEvent.SteerReceived(state.turnId, cmd.requestId, cmd.text, cmd.answering, cmd.shown)
        if (state.phase == TurnPhase.WAITING_ANSWER && (cmd.answering == null || cmd.answering == state.activeQuestionId)) {
            val answered = state.activeQuestionId?.let { KernelEvent.QuestionAnswered(state.turnId, it, cmd.text) }
            return advanceRoundOrFail(state.copy(phase = TurnPhase.RUNNING, activeQuestionId = null), listOfNotNull(steerEv, answered), DurabilityMode.BARRIER_SYNC)
        }
        val queued = state.copy(pendingSteers = state.pendingSteers + QueuedSteer(cmd.requestId, cmd.text, cmd.answering, cmd.shown))
        return TurnDecision(queued, DurabilityMode.BARRIER_SYNC, listOfNotNull(steerEv))
    }

    private fun onCompletionEvaluated(state: TurnState, cmd: TurnCommand.CompletionHookEvaluated): TurnDecision {
        if (state.interrupted) return onInterrupt(state, TurnCommand.InterruptRequested())
        if (cmd.deadlineExpired) return onTerminalFailure(state, RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Turn deadline expired.", recoverable = false)
        if (cmd.hasUnresolvedObligations) {
            return onTerminalFailure(state, REQUIRED_ACTION_UNRESOLVED_CODE, "One or more required mutating operations remain unresolved.", false, cmd.unresolvedCodes)
        }
        return when (val verdict = cmd.decision) {
            CompletionDecision.Allow -> finalizeSuccess(state)
            is CompletionDecision.Reject -> onTerminalFailure(state, "COMPLETION_REJECTED", verdict.reason, recoverable = false)
            is CompletionDecision.Challenge -> handleChallenge(state, verdict)
        }
    }

    private fun handleChallenge(state: TurnState, challenge: CompletionDecision.Challenge): TurnDecision {
        if (state.completionChallenges >= state.budget.maxCompletionChallenges) {
            return onTerminalFailure(state, "COMPLETION_REJECTED", challenge.reason, recoverable = false)
        }
        val notice = KernelEvent.NoticeRecorded(state.turnId, NoticeKind.RETRY, challenge.reason)
        val next = state.copy(
            phase = TurnPhase.RUNNING, completionChallenges = state.completionChallenges + 1,
            pendingChallengeHints = state.pendingChallengeHints + challenge.promptHint,
        )
        return advanceRoundOrFail(next, listOf(notice), DurabilityMode.NO_SYNC)
    }

    private fun finalizeSuccess(state: TurnState): TurnDecision {
        val finished = finishEvent(state, TurnStatus.COMPLETED, state.proposedFinalText, outcome = RuntimeCompletionOutcome.SUCCEEDED)
        return TurnDecision(
            state.copy(phase = TurnPhase.TERMINAL, finalStatus = TurnStatus.COMPLETED), DurabilityMode.BARRIER_SYNC,
            listOf(finished), listOf(TurnEffect.Finalize(TurnStatus.COMPLETED, state.proposedFinalText)),
        )
    }

    private fun onInterrupt(state: TurnState, cmd: TurnCommand.InterruptRequested): TurnDecision {
        val error = TurnError("INTERRUPTED", cmd.reason, recoverable = true)
        val finished = finishEvent(state, TurnStatus.INTERRUPTED, state.proposedFinalText, error.code, error.message, true, RuntimeCompletionOutcome.BLOCKED)
        val next = state.copy(
            phase = TurnPhase.TERMINAL, interrupted = true, activeApproval = null, activeQuestionId = null,
            pendingToolQueue = emptyList(), finalStatus = TurnStatus.INTERRUPTED, error = error,
        )
        return TurnDecision(next, DurabilityMode.BARRIER_SYNC, closeActiveApprovalEvent(state, cmd.reason) + finished, listOf(TurnEffect.Finalize(TurnStatus.INTERRUPTED, state.proposedFinalText, error)))
    }

    private fun onTerminalFailure(
        state: TurnState,
        code: String,
        message: String,
        recoverable: Boolean,
        unresolvedCodes: List<String> = emptyList(),
    ): TurnDecision {
        val error = TurnError(code, message, recoverable)
        val finished = finishEvent(state, TurnStatus.FAILED, state.proposedFinalText, code, message, recoverable, RuntimeCompletionOutcome.FAILED, unresolvedCodes)
        val next = state.copy(
            phase = TurnPhase.TERMINAL, activeApproval = null, activeQuestionId = null,
            pendingToolQueue = emptyList(), finalStatus = TurnStatus.FAILED, error = error,
        )
        return TurnDecision(next, DurabilityMode.BARRIER_SYNC, closeActiveApprovalEvent(state, message) + finished, listOf(TurnEffect.Finalize(TurnStatus.FAILED, state.proposedFinalText, error, unresolvedCodes)))
    }

    private fun closeActiveApprovalEvent(state: TurnState, reason: String): List<KernelEvent> =
        state.activeApproval?.let { pending ->
            listOf(KernelEvent.ApprovalDecided(state.turnId, pending.approvalId, ApprovalState.DENIED, decidedBy = "SYSTEM", reason = reason))
        } ?: emptyList()

    private fun advanceRoundOrFail(state: TurnState, events: List<KernelEvent>, durability: DurabilityMode): TurnDecision {
        if (state.round >= state.budget.maxRounds) {
            val err = TurnError(RuntimeErrorCode.MODEL_LOOP_BUDGET_EXCEEDED.wireCode, "Exceeded maxRounds (${state.budget.maxRounds}).", false)
            val finished = finishEvent(state, TurnStatus.FAILED, state.proposedFinalText, err.code, err.message, outcome = RuntimeCompletionOutcome.FAILED)
            val terminal = state.copy(phase = TurnPhase.TERMINAL, activeApproval = null, finalStatus = TurnStatus.FAILED, error = err)
            return TurnDecision(terminal, DurabilityMode.BARRIER_SYNC, events + closeActiveApprovalEvent(state, err.message) + finished, listOf(TurnEffect.Finalize(TurnStatus.FAILED, state.proposedFinalText, err)))
        }
        val nextRound = state.round + 1
        return TurnDecision(state.copy(phase = TurnPhase.RUNNING, round = nextRound), durability, events, listOf(TurnEffect.RunModelRound(nextRound)))
    }

    private fun finishEvent(
        state: TurnState,
        status: TurnStatus,
        finalResponse: String,
        errorCode: String? = null,
        errorMessage: String? = null,
        recoverable: Boolean = false,
        outcome: RuntimeCompletionOutcome? = null,
        unresolvedCodes: List<String> = emptyList(),
    ): KernelEvent.TurnFinished = KernelEvent.TurnFinished(
        state.turnId, state.spanId, status, finalResponse, errorCode, errorMessage, recoverable, state.usage, outcome, unresolvedCodes,
    )
}
