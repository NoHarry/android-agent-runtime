@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.runtime.tools.FrozenApprovedInvocation
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.runtime.session.KernelEvent

/** Single unified Ring-1 turn lifecycle state machine phases. */
internal enum class TurnPhase {
    READY,
    RUNNING,
    WAITING_APPROVAL,
    WAITING_ANSWER,
    WAITING_SUBAGENT,
    VERIFYING,
    FINALIZING,
    TERMINAL,
}

/** Hard kernel-enforced turn execution bounds. */
internal data class TurnBudget(
    val maxRounds: Int = 20,
    val maxToolCalls: Int = 64,
    val wallClockTimeoutMillis: Long? = null,
    val maxCompletionChallenges: Int = 2,
) {
    init {
        require(maxRounds >= 1) { "maxRounds must be >= 1." }
        require(maxToolCalls >= 0) { "maxToolCalls must be >= 0." }
        require(wallClockTimeoutMillis == null || wallClockTimeoutMillis > 0L) { "wallClockTimeoutMillis must be > 0." }
        require(maxCompletionChallenges >= 0) { "maxCompletionChallenges must be >= 0." }
    }
}

/** One tool call requested by a model round awaiting dispatch. */
internal data class PendingToolCall(
    val callId: String,
    val toolName: String,
    val argumentsJson: String,
    val assistantText: String = "",
    val reasoning: String? = null,
    val thinkingSignature: String? = null,
)

/** One approval request frozen cryptographically before pausing the turn. */
internal data class PendingApproval(
    val approvalId: String,
    val call: PendingToolCall,
    val domain: String,
    val reason: String,
    val frozen: FrozenApprovedInvocation,
    val alwaysAsk: Boolean = false,
    val expiresAtEpochMillis: Long? = null,
)

/** One live steering message queued while the turn is active. */
internal data class QueuedSteer(
    val requestId: String,
    val text: String,
    val answering: String? = null,
    val shown: String? = null,
)

/** Immutable state snapshot fed into pure [TurnStateMachine.decide]. */
internal data class TurnState(
    val sessionId: SessionId,
    val treeId: TreeId,
    val turnId: TurnId,
    val spanId: String,
    val phase: TurnPhase = TurnPhase.READY,
    val round: Int = 0,
    val toolCallCount: Int = 0,
    val completionChallenges: Int = 0,
    val approvalPolicy: ApprovalPolicy = ApprovalPolicy.ASK,
    val rememberedDomains: Set<String> = emptySet(),
    val budget: TurnBudget = TurnBudget(),
    val pendingToolQueue: List<PendingToolCall> = emptyList(),
    val activeApproval: PendingApproval? = null,
    val activeQuestionId: String? = null,
    val waitingSubagentId: SessionId? = null,
    val pendingSteers: List<QueuedSteer> = emptyList(),
    val pendingChallengeHints: List<String> = emptyList(),
    val proposedFinalText: String = "",
    val usage: Usage = Usage(),
    val deadlineEpochMillis: Long? = null,
    val interrupted: Boolean = false,
    val finalStatus: TurnStatus? = null,
    val error: TurnError? = null,
)

/** Input events processed deterministically by [TurnStateMachine.decide]. */
internal sealed interface TurnCommand {
    data class Start(val inputText: String, val shown: String? = null) : TurnCommand
    data class ModelProduced(
        val text: String,
        val reasoning: String? = null,
        val thinkingSignature: String? = null,
        val toolCalls: List<PendingToolCall> = emptyList(),
        val usage: Usage? = null,
        val durationMillis: Long? = null,
        val firstEventMillis: Long? = null,
        val modelId: String? = null,
    ) : TurnCommand
    data class ModelFailed(val code: String, val message: String, val recoverable: Boolean) : TurnCommand
    data class ToolRequiresApproval(val approval: PendingApproval) : TurnCommand
    data class ApprovalResolved(
        val approvalId: String,
        val approved: Boolean,
        val scope: SessionApprovalScope? = null,
        val decidedBy: String = "USER",
        val reason: String? = null,
    ) : TurnCommand
    data class ToolCompleted(
        val callId: String,
        val toolName: String,
        val output: String,
        val status: ItemStatus = ItemStatus.COMPLETED,
        val errorCode: String? = null,
        val commitStatus: String? = null,
        val providerId: String? = null,
        val operationId: String? = null,
        val synthesizedStart: PendingToolCall? = null,
    ) : TurnCommand
    data class QuestionAsked(
        val questionId: String,
        val text: String,
        val choices: List<String> = emptyList(),
        val async: Boolean = false,
        val expiresAtEpochMillis: Long? = null,
    ) : TurnCommand
    data class QuestionAnswered(val questionId: String, val answerText: String) : TurnCommand
    data class SubagentWaitStarted(val callId: String, val childSessionId: SessionId) : TurnCommand
    data class SubagentWaitCompleted(val childSessionId: SessionId) : TurnCommand
    data class SteerQueued(
        val requestId: String,
        val text: String,
        val answering: String? = null,
        val shown: String? = null,
        val alreadyCommitted: Boolean = false,
    ) : TurnCommand
    data class CompletionHookEvaluated(
        val decision: CompletionDecision,
        val hasUnresolvedObligations: Boolean,
        val unresolvedCodes: List<String> = emptyList(),
        val deadlineExpired: Boolean = false,
    ) : TurnCommand
    data class BudgetExceeded(val code: String, val message: String) : TurnCommand
    data class InterruptRequested(val reason: String = "Interrupted") : TurnCommand
}

/** Side effects interpreted by [TurnEngine] strictly AFTER [TurnDecision.eventsToCommit] are persisted. */
internal sealed interface TurnEffect {
    data class RunModelRound(val round: Int) : TurnEffect
    data class DispatchTool(
        val call: PendingToolCall,
        val approvedSnapshot: FrozenApprovedInvocation? = null,
        val approvedBy: ApprovalSource? = null,
    ) : TurnEffect
    data class AwaitApproval(val approval: PendingApproval) : TurnEffect
    data class AwaitAnswer(val questionId: String) : TurnEffect
    data class AwaitSubagent(val callId: String, val childSessionId: SessionId) : TurnEffect
    data class EvaluateCompletionHooks(val proposedResponse: String, val round: Int) : TurnEffect
    data class Finalize(
        val status: TurnStatus,
        val finalResponse: String,
        val error: TurnError? = null,
        val unresolvedCodes: List<String> = emptyList(),
    ) : TurnEffect
}

/** Output of pure [TurnStateMachine.decide]. */
internal data class TurnDecision(
    val nextState: TurnState,
    val durability: DurabilityMode = DurabilityMode.BARRIER_SYNC,
    val eventsToCommit: List<KernelEvent> = emptyList(),
    val effects: List<TurnEffect> = emptyList(),
)

internal fun Usage.plusUsage(delta: Usage): Usage = Usage(
    inputTokens = inputTokens + delta.inputTokens,
    outputTokens = outputTokens + delta.outputTokens,
    reasoningTokens = reasoningTokens + delta.reasoningTokens,
    cacheReadTokens = cacheReadTokens + delta.cacheReadTokens,
    cacheWriteTokens = cacheWriteTokens + delta.cacheWriteTokens,
)
