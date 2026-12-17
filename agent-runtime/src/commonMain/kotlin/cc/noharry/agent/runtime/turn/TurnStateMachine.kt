@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.ApprovalState
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.NoticeKind
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.runtime.session.KernelEvent
import cc.noharry.agent.runtime.tools.REQUIRED_ACTION_UNRESOLVED_CODE

/**
 * Pure functional Ring-1 turn state machine (`decide(state, cmd) -> TurnDecision`, ZERO I/O).
 *
 * Enforces commit-before-effect barriers (F4/F5/F6/F10), hard round/tool/wall budgets,
 * and kernel precedence (interrupts, deadlines, and unresolved required obligations always
 * outrank `CompletionHook` verdicts).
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
            is TurnCommand.SubagentWaitStarted -> onSubagentWaitStarted(state, cmd)
            is TurnCommand.SubagentWaitCompleted -> onSubagentWaitCompleted(state)
            is TurnCommand.SteerQueued -> onSteerQueued(state, cmd)
            is TurnCommand.CompletionHookEvaluated -> onCompletionEvaluated(state, cmd)
            is TurnCommand.BudgetExceeded -> onTerminalFailure(state, cmd.code, cmd.message, recoverable = false)
            is TurnCommand.InterruptRequested -> onInterrupt(state, cmd)
        }
    }

    private fun onStart(state: TurnState, cmd: TurnCommand.Start): TurnDecision {
        if (state.phase != TurnPhase.READY) return TurnDecision(state)
        val started = KernelEvent.TurnStarted(state.turnId, state.spanId, cmd.inputText, cmd.shown)
        val next = state.copy(phase = TurnPhase.RUNNING, round = 1)
        return TurnDecision(
            nextState = next,
            durability = DurabilityMode.BARRIER_SYNC,
            eventsToCommit = listOf(started),
            effects = listOf(TurnEffect.RunModelRound(round = 1)),
        )
    }

    private fun onModelProduced(state: TurnState, cmd: TurnCommand.ModelProduced): TurnDecision {
        if (state.interrupted) return onInterrupt(state, TurnCommand.InterruptRequested())
        val updatedUsage = cmd.usage?.let { state.usage.plusUsage(it) } ?: state.usage
        val usageEvents = if (cmd.usage != null || cmd.durationMillis != null) {
            listOf(
                KernelEvent.UsageRecorded(
                    turnId = state.turnId,
                    usage = cmd.usage ?: cc.noharry.agent.Usage(),
                    isTerminal = false,
                    round = state.round,
                    durationMillis = cmd.durationMillis,
                    firstEventMillis = cmd.firstEventMillis,
                    modelId = cmd.modelId,
                    status = "COMPLETED",
                ),
            )
        } else {
            emptyList()
        }
        if (cmd.toolCalls.isNotEmpty()) {
            return scheduleToolCalls(state, cmd, updatedUsage, usageEvents)
        }
        val assistantEv = KernelEvent.AssistantMessage(
            turnId = state.turnId,
            text = cmd.text,
            phase = if (state.pendingSteers.isNotEmpty()) MessagePhase.COMMENTARY else MessagePhase.FINAL,
            reasoning = cmd.reasoning,
            thinkingSignature = cmd.thinkingSignature,
        )
        if (state.pendingSteers.isNotEmpty()) {
            return advanceRoundOrFail(
                state.copy(usage = updatedUsage, pendingSteers = emptyList()),
                events = usageEvents + assistantEv,
                durability = DurabilityMode.NO_SYNC,
            )
        }
        val verifying = state.copy(phase = TurnPhase.VERIFYING, proposedFinalText = cmd.text, usage = updatedUsage)
        return TurnDecision(
            nextState = verifying,
            durability = DurabilityMode.NO_SYNC,
            eventsToCommit = usageEvents + assistantEv,
            effects = listOf(TurnEffect.EvaluateCompletionHooks(cmd.text, state.round)),
        )
    }

    private fun scheduleToolCalls(
        state: TurnState,
        cmd: TurnCommand.ModelProduced,
        updatedUsage: cc.noharry.agent.Usage,
        usageEvents: List<KernelEvent>,
    ): TurnDecision {
        if (state.toolCallCount >= state.budget.maxToolCalls) {
            return onTerminalFailure(
                state.copy(usage = updatedUsage),
                code = RuntimeErrorCode.MODEL_LOOP_BUDGET_EXCEEDED.wireCode,
                message = "Exceeded maxToolCalls (${state.budget.maxToolCalls}).",
                recoverable = false,
            )
        }
        val first = cmd.toolCalls.first()
        val remaining = cmd.toolCalls.drop(1)
        val next = state.copy(
            phase = TurnPhase.RUNNING,
            toolCallCount = state.toolCallCount + 1,
            pendingToolQueue = remaining,
            usage = updatedUsage,
        )
        return TurnDecision(
            nextState = next,
            durability = DurabilityMode.NO_SYNC,
            eventsToCommit = usageEvents,
            effects = listOf(TurnEffect.DispatchTool(first)),
        )
    }

    private fun onToolRequiresApproval(state: TurnState, cmd: TurnCommand.ToolRequiresApproval): TurnDecision {
        val a = cmd.approval
        val asked = KernelEvent.ApprovalAsked(
            turnId = state.turnId, approvalId = a.approvalId, callId = a.call.callId, tool = a.call.toolName,
            argumentsJson = a.call.argumentsJson, domain = a.domain, reason = a.reason,
            invocationDigest = a.frozen.digest, alwaysAsk = a.alwaysAsk, expiresAtEpochMillis = a.expiresAtEpochMillis,
        )
        val next = state.copy(phase = TurnPhase.WAITING_APPROVAL, activeApproval = a)
        return TurnDecision(
            nextState = next,
            durability = DurabilityMode.BARRIER_SYNC,
            eventsToCommit = listOf(asked),
            effects = listOf(TurnEffect.AwaitApproval(a)),
        )
    }

    private fun onApprovalResolved(state: TurnState, cmd: TurnCommand.ApprovalResolved): TurnDecision {
        val pending = state.activeApproval ?: return TurnDecision(state)
        if (pending.approvalId != cmd.approvalId) return TurnDecision(state)
        val decided = KernelEvent.ApprovalDecided(
            turnId = state.turnId, approvalId = cmd.approvalId,
            state = if (cmd.approved) ApprovalState.APPROVED else ApprovalState.DENIED,
            scope = cmd.scope, decidedBy = cmd.decidedBy, reason = cmd.reason,
        )
        if (cmd.approved) {
            val nextRemembered = if (cmd.scope == SessionApprovalScope.SESSION && !pending.alwaysAsk) {
                state.rememberedDomains + pending.domain
            } else {
                state.rememberedDomains
            }
            val next = state.copy(phase = TurnPhase.RUNNING, activeApproval = null, rememberedDomains = nextRemembered)
            return TurnDecision(
                nextState = next,
                durability = DurabilityMode.BARRIER_SYNC,
                eventsToCommit = listOf(decided),
                effects = listOf(TurnEffect.DispatchTool(pending.call, pending.frozen, ApprovalSource.USER)),
            )
        }
        val deniedOutput = """{"ok":false,"code":"APPROVAL_DENIED","message":"${(cmd.reason ?: "Denied by user").replace("\"", "'")}"}"""
        val toolStarted = synthesizedToolStart(state.turnId, pending.call)
        val toolResult = KernelEvent.ToolResult(
            turnId = state.turnId, callId = pending.call.callId, tool = pending.call.toolName,
            output = deniedOutput, status = ItemStatus.FAILED, errorCode = "APPROVAL_DENIED", commitStatus = "NOT_COMMITTED",
        )
        return continueAfterTool(
            state.copy(phase = TurnPhase.RUNNING, activeApproval = null),
            listOf(decided, toolStarted, toolResult),
            DurabilityMode.BARRIER_SYNC,
        )
    }

    private fun onToolCompleted(state: TurnState, cmd: TurnCommand.ToolCompleted): TurnDecision {
        val resultEvent = KernelEvent.ToolResult(
            turnId = state.turnId, callId = cmd.callId, tool = cmd.toolName, output = cmd.output,
            status = cmd.status, errorCode = cmd.errorCode, commitStatus = cmd.commitStatus,
            providerId = cmd.providerId, operationId = cmd.operationId,
        )
        val events = buildList {
            cmd.synthesizedStart?.let { add(synthesizedToolStart(state.turnId, it)) }
            add(resultEvent)
        }
        return continueAfterTool(state, events, DurabilityMode.NO_SYNC)
    }

    private fun synthesizedToolStart(turnId: cc.noharry.agent.session.TurnId, call: PendingToolCall): KernelEvent.ToolStarted =
        KernelEvent.ToolStarted(
            turnId = turnId, callId = call.callId, tool = call.toolName, source = ToolSource.BACKEND,
            argumentsJson = call.argumentsJson, acting = false, assistantText = call.assistantText,
            reasoning = call.reasoning, thinkingSignature = call.thinkingSignature,
        )

    private fun continueAfterTool(state: TurnState, events: List<KernelEvent>, durability: DurabilityMode): TurnDecision {
        if (state.interrupted) {
            val finished = finishEvent(state, TurnStatus.INTERRUPTED, "", errorCode = "INTERRUPTED", errorMessage = "Interrupted")
            val next = state.copy(phase = TurnPhase.TERMINAL, activeApproval = null, pendingToolQueue = emptyList(), finalStatus = TurnStatus.INTERRUPTED)
            val allEvents = events + closeActiveApprovalEvent(state, "Interrupted") + finished
            return TurnDecision(next, DurabilityMode.BARRIER_SYNC, allEvents, listOf(TurnEffect.Finalize(TurnStatus.INTERRUPTED, "")))
        }
        val nextCall = state.pendingToolQueue.firstOrNull()
        if (nextCall != null) {
            if (state.toolCallCount >= state.budget.maxToolCalls) {
                val failed = onTerminalFailure(
                    state,
                    code = RuntimeErrorCode.MODEL_LOOP_BUDGET_EXCEEDED.wireCode,
                    message = "Exceeded maxToolCalls (${state.budget.maxToolCalls}).",
                    recoverable = false,
                )
                return failed.copy(eventsToCommit = events + failed.eventsToCommit)
            }
            val next = state.copy(
                phase = TurnPhase.RUNNING,
                toolCallCount = state.toolCallCount + 1,
                pendingToolQueue = state.pendingToolQueue.drop(1),
            )
            return TurnDecision(next, durability, events, listOf(TurnEffect.DispatchTool(nextCall)))
        }
        return advanceRoundOrFail(state, events, durability)
    }

    private fun onQuestionAsked(state: TurnState, cmd: TurnCommand.QuestionAsked): TurnDecision {
        val ev = KernelEvent.QuestionAsked(state.turnId, cmd.questionId, cmd.text, cmd.choices, cmd.async, cmd.expiresAtEpochMillis)
        if (cmd.async) {
            return TurnDecision(state, DurabilityMode.BARRIER_SYNC, listOf(ev))
        }
        val next = state.copy(phase = TurnPhase.WAITING_ANSWER, activeQuestionId = cmd.questionId)
        return TurnDecision(next, DurabilityMode.BARRIER_SYNC, listOf(ev), listOf(TurnEffect.AwaitAnswer(cmd.questionId)))
    }

    private fun onQuestionAnswered(state: TurnState, cmd: TurnCommand.QuestionAnswered): TurnDecision {
        if (state.phase != TurnPhase.WAITING_ANSWER || state.activeQuestionId != cmd.questionId) return TurnDecision(state)
        val ev = KernelEvent.QuestionAnswered(state.turnId, cmd.questionId, cmd.answerText)
        return advanceRoundOrFail(state.copy(phase = TurnPhase.RUNNING, activeQuestionId = null), listOf(ev), DurabilityMode.BARRIER_SYNC)
    }

    private fun onSubagentWaitStarted(state: TurnState, cmd: TurnCommand.SubagentWaitStarted): TurnDecision {
        val next = state.copy(phase = TurnPhase.WAITING_SUBAGENT, waitingSubagentId = cmd.childSessionId)
        return TurnDecision(next, DurabilityMode.NO_SYNC, effects = listOf(TurnEffect.AwaitSubagent(cmd.callId, cmd.childSessionId)))
    }

    private fun onSubagentWaitCompleted(state: TurnState): TurnDecision {
        if (state.phase != TurnPhase.WAITING_SUBAGENT) return TurnDecision(state)
        return advanceRoundOrFail(state.copy(phase = TurnPhase.RUNNING, waitingSubagentId = null), emptyList(), DurabilityMode.NO_SYNC)
    }

    private fun onSteerQueued(state: TurnState, cmd: TurnCommand.SteerQueued): TurnDecision {
        val steerEv = if (cmd.alreadyCommitted) null else KernelEvent.SteerReceived(state.turnId, cmd.requestId, cmd.text, cmd.answering, cmd.shown)
        if (state.phase == TurnPhase.WAITING_ANSWER && (cmd.answering == null || cmd.answering == state.activeQuestionId)) {
            val answered = state.activeQuestionId?.let { KernelEvent.QuestionAnswered(state.turnId, it, cmd.text) }
            val cleared = state.copy(phase = TurnPhase.RUNNING, activeQuestionId = null)
            return advanceRoundOrFail(cleared, listOfNotNull(steerEv, answered), DurabilityMode.BARRIER_SYNC)
        }
        val queued = state.copy(pendingSteers = state.pendingSteers + QueuedSteer(cmd.requestId, cmd.text, cmd.answering, cmd.shown))
        return TurnDecision(queued, DurabilityMode.BARRIER_SYNC, listOfNotNull(steerEv))
    }

    private fun onCompletionEvaluated(state: TurnState, cmd: TurnCommand.CompletionHookEvaluated): TurnDecision {
        if (state.interrupted) return onInterrupt(state, TurnCommand.InterruptRequested())
        if (cmd.deadlineExpired) {
            return onTerminalFailure(state, RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Turn deadline expired.", recoverable = false)
        }
        if (cmd.hasUnresolvedObligations) {
            return onTerminalFailure(
                state,
                code = REQUIRED_ACTION_UNRESOLVED_CODE,
                message = "One or more required mutating operations remain unresolved.",
                recoverable = false,
                unresolvedCodes = cmd.unresolvedCodes,
            )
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
            phase = TurnPhase.RUNNING,
            completionChallenges = state.completionChallenges + 1,
            pendingChallengeHints = state.pendingChallengeHints + challenge.promptHint,
        )
        return advanceRoundOrFail(next, listOf(notice), DurabilityMode.NO_SYNC)
    }

    private fun finalizeSuccess(state: TurnState): TurnDecision {
        val finished = finishEvent(state, TurnStatus.COMPLETED, state.proposedFinalText, outcome = RuntimeCompletionOutcome.SUCCEEDED)
        val next = state.copy(phase = TurnPhase.TERMINAL, finalStatus = TurnStatus.COMPLETED)
        return TurnDecision(
            nextState = next,
            durability = DurabilityMode.BARRIER_SYNC,
            eventsToCommit = listOf(finished),
            effects = listOf(TurnEffect.Finalize(TurnStatus.COMPLETED, state.proposedFinalText)),
        )
    }

    private fun onInterrupt(state: TurnState, cmd: TurnCommand.InterruptRequested): TurnDecision {
        val error = TurnError("INTERRUPTED", cmd.reason, recoverable = true)
        val finished = finishEvent(
            state, TurnStatus.INTERRUPTED, state.proposedFinalText,
            errorCode = error.code, errorMessage = error.message, recoverable = true, outcome = RuntimeCompletionOutcome.BLOCKED,
        )
        val next = state.copy(
            phase = TurnPhase.TERMINAL, interrupted = true, activeApproval = null,
            activeQuestionId = null, pendingToolQueue = emptyList(), finalStatus = TurnStatus.INTERRUPTED, error = error,
        )
        return TurnDecision(
            nextState = next,
            durability = DurabilityMode.BARRIER_SYNC,
            eventsToCommit = closeActiveApprovalEvent(state, cmd.reason) + finished,
            effects = listOf(TurnEffect.Finalize(TurnStatus.INTERRUPTED, state.proposedFinalText, error)),
        )
    }

    private fun onTerminalFailure(
        state: TurnState,
        code: String,
        message: String,
        recoverable: Boolean,
        unresolvedCodes: List<String> = emptyList(),
    ): TurnDecision {
        val error = TurnError(code, message, recoverable)
        val finished = finishEvent(
            state, TurnStatus.FAILED, state.proposedFinalText, errorCode = code, errorMessage = message,
            recoverable = recoverable, outcome = RuntimeCompletionOutcome.FAILED, unresolvedCodes = unresolvedCodes,
        )
        val next = state.copy(
            phase = TurnPhase.TERMINAL, activeApproval = null, activeQuestionId = null,
            pendingToolQueue = emptyList(), finalStatus = TurnStatus.FAILED, error = error,
        )
        return TurnDecision(
            nextState = next,
            durability = DurabilityMode.BARRIER_SYNC,
            eventsToCommit = closeActiveApprovalEvent(state, message) + finished,
            effects = listOf(TurnEffect.Finalize(TurnStatus.FAILED, state.proposedFinalText, error, unresolvedCodes)),
        )
    }

    private fun closeActiveApprovalEvent(state: TurnState, reason: String): List<KernelEvent> =
        state.activeApproval?.let { pending ->
            listOf(
                KernelEvent.ApprovalDecided(
                    turnId = state.turnId,
                    approvalId = pending.approvalId,
                    state = ApprovalState.DENIED,
                    decidedBy = "SYSTEM",
                    reason = reason,
                ),
            )
        } ?: emptyList()

    private fun advanceRoundOrFail(state: TurnState, events: List<KernelEvent>, durability: DurabilityMode): TurnDecision {
        val nextRound = state.round + 1
        if (nextRound > state.budget.maxRounds) {
            val err = TurnError(RuntimeErrorCode.MODEL_LOOP_BUDGET_EXCEEDED.wireCode, "Exceeded maxRounds (${state.budget.maxRounds}).", false)
            val finished = finishEvent(state, TurnStatus.FAILED, state.proposedFinalText, err.code, err.message, outcome = RuntimeCompletionOutcome.FAILED)
            val terminal = state.copy(phase = TurnPhase.TERMINAL, activeApproval = null, finalStatus = TurnStatus.FAILED, error = err)
            return TurnDecision(terminal, DurabilityMode.BARRIER_SYNC, events + closeActiveApprovalEvent(state, err.message) + finished, listOf(TurnEffect.Finalize(TurnStatus.FAILED, state.proposedFinalText, err)))
        }
        val next = state.copy(phase = TurnPhase.RUNNING, round = nextRound)
        return TurnDecision(next, durability, events, listOf(TurnEffect.RunModelRound(nextRound)))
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
        turnId = state.turnId, spanId = state.spanId, status = status, finalResponse = finalResponse,
        errorCode = errorCode, errorMessage = errorMessage, recoverable = recoverable,
        usage = state.usage, outcome = outcome, unresolvedCodes = unresolvedCodes,
    )
}
