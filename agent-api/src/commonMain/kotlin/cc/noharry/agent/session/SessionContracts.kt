@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.session

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.InputOrigin
import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary
import kotlinx.coroutines.flow.Flow

/** Configuration for creating or updating a durable session. */
@ExperimentalAgentRuntimeApi
data class SessionOptions(
    val sessionId: SessionId? = null,
    val alias: String? = null,
    val model: ModelRef? = null,
    val workspaceId: String? = null,
    val scene: String? = null,
    val instructions: String? = null,
    val approvalPolicy: ApprovalPolicy? = null,
    val title: String? = null,
    val reset: Set<SessionOptionReset> = emptySet(),
) {
    init {
        require(alias == null || alias.isNotBlank()) { "Session alias must not be blank." }
        require(workspaceId == null || workspaceId.isNotBlank()) { "Workspace id must not be blank." }
    }
}

/** Query filter and keyset pagination options for listing sessions. */
@ExperimentalAgentRuntimeApi
data class SessionQuery(
    val workspaceId: String? = null,
    val parentSessionId: SessionId? = null,
    val includeSubagents: Boolean = true,
    val includeDeleted: Boolean = false,
    val pinnedFirst: Boolean = true,
    val cursor: String? = null,
    val limit: Int = DEFAULT_LIMIT,
) {
    init {
        require(limit > 0) { "SessionQuery limit must be positive." }
        require(cursor == null || cursor.isNotBlank()) { "SessionQuery cursor must not be blank." }
    }

    companion object {
        const val DEFAULT_LIMIT: Int = 50
    }
}

/** Public summary metadata of a session. */
@ExperimentalAgentRuntimeApi
data class SessionSummary(
    val id: SessionId,
    val parentSessionId: SessionId? = null,
    val alias: String? = null,
    val workspaceId: String? = null,
    val title: String? = null,
    val userTitleSet: Boolean = false,
    val pinned: Boolean = false,
    val status: SessionStatus = SessionStatus.IDLE,
    val headSeq: Long = 0L,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
    val pendingChildReports: Int = 0,
    val lastOutcome: RuntimeCompletionOutcome? = null,
    val approvalPolicy: ApprovalPolicy? = null,
    val instructions: String? = null,
    val model: ModelRef? = null,
) {
    init {
        require(headSeq >= 0L) { "headSeq must not be negative." }
        require(pendingChildReports >= 0) { "pendingChildReports must not be negative." }
    }
}

/** One page of session summaries; [partial] is true when the backing catalog is rebuilding asynchronously. */
@ExperimentalAgentRuntimeApi
data class SessionPage(
    val items: List<SessionSummary>,
    val nextCursor: String? = null,
    val partial: Boolean = false,
)

/** Consistent point-in-time read view of a session's projected state and items. */
@ExperimentalAgentRuntimeApi
data class SessionSnapshot(
    val summary: SessionSummary,
    val cursor: SessionCursor,
    val activeTurnId: TurnId? = null,
    val items: List<SessionItem> = emptyList(),
    val pendingRequests: List<SessionItem.PendingRequest> = emptyList(),
)

/** Terminal snapshot of one completed, waiting, interrupted, or failed turn. */
@ExperimentalAgentRuntimeApi
data class TurnResult(
    val turnId: TurnId,
    val status: TurnStatus,
    val finalResponse: String,
    val items: List<SessionItem>,
    val usage: Usage? = null,
    val pending: SessionItem.PendingRequest? = null,
    val error: TurnError? = null,
    val completion: RuntimeCompletionSummary? = null,
)

/** Optional metadata when steering an active turn via [TurnHandle.steer]. */
@ExperimentalAgentRuntimeApi
data class SessionSteerOptions(
    val requestId: String? = null,
    val answering: String? = null,
    val shown: String? = null,
    val origin: InputOrigin? = null,
) {
    init {
        require(requestId == null || requestId.isNotBlank()) { "Steering requestId must not be blank." }
    }
}

/**
 * A durable conversation session with decoupled execution and observation.
 *
 * Starting a turn via [startTurn] runs it once; subscribing to [events] only observes the stream, so cancelling a
 * collector never implicitly terminates an active turn.
 */
@ExperimentalAgentRuntimeApi
interface AgentSession {
    val id: SessionId

    suspend fun startTurn(
        input: TurnInput,
        options: TurnOptions = TurnOptions(),
        binding: TurnExecutionBinding? = null,
    ): TurnHandle

    suspend fun snapshot(): SessionSnapshot

    fun events(after: SessionCursor? = null): Flow<SessionEvent>
}

/** Handle to one admitted turn execution, providing decoupled observation, steering, and interruption. */
@ExperimentalAgentRuntimeApi
interface TurnHandle {
    val id: TurnId
    val events: Flow<TurnEvent>

    suspend fun await(): TurnResult

    suspend fun steer(input: TurnInput, options: SessionSteerOptions = SessionSteerOptions()): SteerResult

    suspend fun interrupt()
}
