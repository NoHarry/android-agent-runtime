@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.session

import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.ApprovalState
import cc.noharry.agent.InputOrigin
import cc.noharry.agent.InputPart
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.NetworkActivity
import cc.noharry.agent.NoticeDetails
import cc.noharry.agent.NoticeKind
import cc.noharry.agent.RespondResult
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ToolSource

/** Immutable snapshot of a visible item produced within a session turn. */
@ExperimentalAgentRuntimeApi
sealed interface SessionItem {
    val id: ItemId
    val turnId: TurnId
    val status: ItemStatus

    @ExperimentalAgentRuntimeApi
    data class UserMessage(
        override val id: ItemId,
        override val turnId: TurnId,
        val input: List<InputPart>,
        val steer: Boolean = false,
        override val status: ItemStatus = ItemStatus.COMPLETED,
        val requestId: String? = null,
        val shown: String? = null,
    ) : SessionItem

    @ExperimentalAgentRuntimeApi
    data class AgentMessage(
        override val id: ItemId,
        override val turnId: TurnId,
        val text: String,
        val phase: MessagePhase = MessagePhase.COMMENTARY,
        override val status: ItemStatus = ItemStatus.IN_PROGRESS,
    ) : SessionItem

    @ExperimentalAgentRuntimeApi
    data class Reasoning(
        override val id: ItemId,
        override val turnId: TurnId,
        val text: String,
        override val status: ItemStatus = ItemStatus.IN_PROGRESS,
    ) : SessionItem

    @ExperimentalAgentRuntimeApi
    data class ToolCall(
        override val id: ItemId,
        override val turnId: TurnId,
        val tool: String,
        val source: ToolSource,
        val server: String? = null,
        val arguments: String = "{}",
        val output: String? = null,
        override val status: ItemStatus = ItemStatus.IN_PROGRESS,
        val network: NetworkActivity? = null,
        val approvedBy: ApprovalSource? = null,
    ) : SessionItem

    @ExperimentalAgentRuntimeApi
    data class WebSearch(
        override val id: ItemId,
        override val turnId: TurnId,
        val provider: String,
        val query: String,
        val resultCount: Int? = null,
        override val status: ItemStatus = ItemStatus.COMPLETED,
    ) : SessionItem

    @ExperimentalAgentRuntimeApi
    data class FileChange(
        override val id: ItemId,
        override val turnId: TurnId,
        val path: String,
        val added: Int,
        val removed: Int,
        val tool: String,
        override val status: ItemStatus = ItemStatus.COMPLETED,
    ) : SessionItem

    @ExperimentalAgentRuntimeApi
    data class Notice(
        override val id: ItemId,
        override val turnId: TurnId,
        val kind: NoticeKind,
        val message: String,
        override val status: ItemStatus = ItemStatus.COMPLETED,
        val details: NoticeDetails = NoticeDetails(),
    ) : SessionItem

    @ExperimentalAgentRuntimeApi
    data class Error(
        override val id: ItemId,
        override val turnId: TurnId,
        val code: String,
        val message: String,
        val recoverable: Boolean,
        override val status: ItemStatus = ItemStatus.FAILED,
    ) : SessionItem

    /** An approval gate or user question waiting on an external response. */
    @ExperimentalAgentRuntimeApi
    sealed interface PendingRequest : SessionItem {
        val expiresAtEpochMillis: Long?
    }

    /** Idempotent approval gate for a pending tool call. */
    @ExperimentalAgentRuntimeApi
    abstract class Approval : PendingRequest {
        open val state: ApprovalState get() = ApprovalState.PENDING
        abstract val tool: String
        abstract val arguments: String
        abstract val domain: String
        abstract val reason: String
        open val alwaysAsk: Boolean get() = false
        open val origin: InputOrigin? get() = null

        abstract suspend fun approve(scope: SessionApprovalScope = SessionApprovalScope.ONCE): RespondResult
        abstract suspend fun deny(reason: String? = null): RespondResult
    }

    /** Blocking or asynchronous question awaiting user input. */
    @ExperimentalAgentRuntimeApi
    data class Question(
        override val id: ItemId,
        override val turnId: TurnId,
        val text: String,
        val choices: List<String> = emptyList(),
        val async: Boolean = false,
        override val expiresAtEpochMillis: Long? = null,
        override val status: ItemStatus = ItemStatus.COMPLETED,
    ) : PendingRequest
}
