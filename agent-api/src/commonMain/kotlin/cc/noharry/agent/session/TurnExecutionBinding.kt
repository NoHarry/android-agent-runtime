@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.session

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary

/** Deterministic decision returned by a host-supplied [ToolPolicyEvaluator] before tool execution. */
@ExperimentalAgentRuntimeApi
sealed interface ToolPolicyDecision {
    /** Allow tool execution immediately without interactive approval. */
    @ExperimentalAgentRuntimeApi
    data object Allow : ToolPolicyDecision

    /** Pause the turn and request interactive approval before executing the tool. */
    @ExperimentalAgentRuntimeApi
    data class Ask(
        val reason: String,
        val alwaysAsk: Boolean = false,
        val domain: String? = null,
    ) : ToolPolicyDecision {
        init {
            require(reason.isNotBlank()) { "Ask reason must not be blank." }
            require(domain == null || domain.isNotBlank()) { "Ask domain must not be blank." }
        }
    }

    /** Reject tool execution fail-closed before dispatch; never overridden by approval policy. */
    @ExperimentalAgentRuntimeApi
    data class Deny(
        val reason: String,
        val code: String = DEFAULT_DENY_CODE,
    ) : ToolPolicyDecision {
        init {
            require(reason.isNotBlank()) { "Deny reason must not be blank." }
            require(code.isNotBlank()) { "Deny code must not be blank." }
        }

        companion object {
            const val DEFAULT_DENY_CODE: String = "PERMISSION_DENIED"
        }
    }
}

/**
 * Host policy gate invoked by Ring-1 BEFORE every tool dispatch whenever supplied on [TurnExecutionBinding].
 *
 * Never bypassed by first-party trust defaults or `ApprovalPolicy.APPROVE_ALL`.
 */
@ExperimentalAgentRuntimeApi
fun interface ToolPolicyEvaluator {
    suspend fun evaluate(
        toolName: String,
        toolRisk: RuntimeEffectKind,
        sourceTrust: ToolExecutionTrustLevel,
        argumentsJson: String,
        providerId: String,
    ): ToolPolicyDecision
}

/** Immutable outcome delivered to [TurnLifecycleHook.afterTurn] in `NonCancellable` cleanup. */
@ExperimentalAgentRuntimeApi
data class TurnLifecycleOutcome(
    val status: TurnStatus,
    val error: TurnError? = null,
    val completion: RuntimeCompletionSummary? = null,
)

/**
 * Suspending host lifecycle seam for turn-scoped resources (such as workspace checkpoints).
 *
 * Ring-1 guarantees [afterTurn] runs inside `NonCancellable` cleanup whenever [beforeTurn] completes,
 * even on turn failure, explicit interruption, or coroutine cancellation.
 */
@ExperimentalAgentRuntimeApi
interface TurnLifecycleHook {
    suspend fun beforeTurn(sessionId: SessionId, turnId: TurnId, interactive: Boolean) {}

    suspend fun afterTurn(sessionId: SessionId, turnId: TurnId, outcome: TurnLifecycleOutcome) {}

    suspend fun beforeDeleteSession(sessionId: SessionId) {}
}

/** Canonical immutable summary of one completed or rejected tool invocation within a turn. */
@ExperimentalAgentRuntimeApi
data class ToolOutcomeEvent(
    val sessionId: SessionId,
    val turnId: TurnId,
    val round: Int,
    val callId: String,
    val toolName: String,
    val providerId: String?,
    val operationId: String?,
    val argumentsJson: String,
    val outputJson: String,
    val status: ItemStatus,
    val errorCode: String? = null,
    val recordedAtEpochMillis: Long = 0L,
) {
    init {
        require(round >= 0) { "round must not be negative." }
        require(callId.isNotBlank()) { "callId must not be blank." }
        require(toolName.isNotBlank()) { "toolName must not be blank." }
    }
}

/**
 * Turn-scoped observer invoked by Ring-1 after every tool outcome so Ring-2 hooks
 * (such as `CodingVerificationHook`) record evidence strictly isolated to a single turn.
 */
@ExperimentalAgentRuntimeApi
fun interface ToolOutcomeListener {
    suspend fun onToolOutcome(event: ToolOutcomeEvent)
}

/**
 * Immutable per-turn execution binding supplied at [AgentSession.startTurn].
 *
 * Replaces `ModelRef.variant = "env:..."` indirection with direct, type-safe per-turn bindings:
 * - Any `null` collection or capability falls back to the runtime's default configuration.
 * - Non-null [toolProviders] or [contextContributors] (including `emptyList()`) override defaults for this turn.
 * - [deadlineMillis] specifies a relative wall-clock budget converted once at turn start to a single absolute deadline;
 *   [deadlineEpochMillis] specifies an already-computed absolute epoch deadline (when both are set, the earlier wins).
 * - [requestId] provides a deterministic caller-supplied idempotency key for turn admission.
 */
@ExperimentalAgentRuntimeApi
data class TurnExecutionBinding(
    val modelClient: ModelClient? = null,
    val modelRef: ModelRef? = null,
    val providerConcurrency: Int? = null,
    val toolProviders: List<ToolProvider>? = null,
    val providerTrustLevels: Map<String, ToolExecutionTrustLevel> = emptyMap(),
    val toolPolicyEvaluator: ToolPolicyEvaluator? = null,
    val maxRounds: Int? = null,
    val maxToolCallsPerTurn: Int? = null,
    val reasoningEffort: String? = null,
    val requiredProviderIds: Set<String> = emptySet(),
    val deadlineMillis: Long? = null,
    val deadlineEpochMillis: Long? = null,
    val contextContributors: List<ContextContributor>? = null,
    val completionHookFactory: (() -> List<CompletionHook>)? = null,
    val compactionStrategy: CompactionStrategy? = null,
    val turnLifecycleHook: TurnLifecycleHook? = null,
    val toolOutcomeListener: ToolOutcomeListener? = null,
    val requestId: String? = null,
) {
    init {
        require(providerConcurrency == null || providerConcurrency > 0) { "providerConcurrency must be positive." }
        require(maxRounds == null || maxRounds >= 1) { "maxRounds must be >= 1." }
        require(maxToolCallsPerTurn == null || maxToolCallsPerTurn >= 0) { "maxToolCallsPerTurn must not be negative." }
        require(reasoningEffort == null || reasoningEffort.isNotBlank()) { "reasoningEffort must not be blank." }
        require(deadlineMillis == null || deadlineMillis > 0L) { "deadlineMillis must be positive." }
        require(deadlineEpochMillis == null || deadlineEpochMillis > 0L) { "deadlineEpochMillis must be positive." }
        require(requestId == null || requestId.isNotBlank()) { "requestId must not be blank." }
    }
}
