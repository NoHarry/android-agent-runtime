package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.CurrentRequest
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.agent.appserver.protocol.RunOutcome
import cc.noharry.agent.appserver.protocol.SessionBoardState
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.SessionToolCall
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.protocol.ToolCallStatus
import cc.noharry.agent.appserver.protocol.TranscriptRole
import kotlinx.coroutines.Job

/**
 * Events emitted by a [CoreTurnExecutor] while executing a turn on a scoped [AppServerInstance].
 */
@ExperimentalAppServerApi
sealed interface CoreTurnEvent {
    /** Appends streamed text to the active assistant message for this turn (creating one if needed). */
    data class AssistantDelta(val delta: String) : CoreTurnEvent

    /** Appends or finalizes a transcript message item in this turn. */
    data class Message(
        val content: String,
        val role: TranscriptRole = TranscriptRole.ASSISTANT,
        val final: Boolean = role == TranscriptRole.ASSISTANT,
    ) : CoreTurnEvent

    /** Records a tool call start or state update in this turn. */
    data class ToolCall(
        val toolCallId: String,
        val toolName: String,
        val argumentsJson: String? = null,
        val resultJson: String? = null,
        val status: ToolCallStatus = ToolCallStatus.RUNNING,
    ) : CoreTurnEvent

    /** Appends or updates an explicit [ConversationItem] in this turn. */
    data class Item(val item: ConversationItem) : CoreTurnEvent

    /** Updates the current run activity/status published in server state. */
    data class Activity(
        val activity: RunActivity,
        val tool: String = "",
        val runtimeStatus: String = "",
    ) : CoreTurnEvent

    /** Overrides the terminal [RunOutcome] recorded when the turn completes normally. */
    data class Completed(val outcome: RunOutcome) : CoreTurnEvent
}

/**
 * Pluggable turn execution runtime for scoped [AppServer.start] instances.
 * Hosts may provide an implementation via [CoreAppServerConfig.turnExecutor] or via a plugin service registered
 * under [SERVICE_KEY].
 */
@ExperimentalAppServerApi
fun interface CoreTurnExecutor {
    /**
     * Runs one turn for [threadId] / [turnId] given user [input], emitting live transcript and activity updates via
     * [emitEvent]. Cooperative cancellation signals `turn/interrupt` or server shutdown.
     */
    suspend fun executeTurn(
        threadId: String,
        turnId: String,
        input: String,
        emitEvent: suspend (CoreTurnEvent) -> Unit,
    )

    /** Optional hook called when `turn/steer` arrives for a running turn; returns true if handled. */
    fun steer(threadId: String, turnId: String, text: String): Boolean = false

    /** Optional hook called when `turn/interrupt` stops a running turn before cancelling its coroutine. */
    fun interrupt(threadId: String, turnId: String) = Unit

    companion object {
        /** Typed [ServiceKey] allowing a [CoreAppServerPlugin] to supply turn execution for a scoped server. */
        val SERVICE_KEY: ServiceKey<CoreTurnExecutor> = serviceKey("appserver.core.turnExecutor")
    }
}

internal const val TURN_EXECUTION_NOT_CONFIGURED =
    "Turn execution is not configured on this scoped AppServerInstance."

internal const val SESSION_LIFECYCLE_RUNNING = "RUNNING"

internal class ActiveCoreTurn(
    val generation: Long,
    val threadId: String,
    val turnId: String,
    val input: String,
    val startedAt: Long,
) {
    val request: CurrentRequest = CurrentRequest(requestId = turnId, text = input)
    var job: Job? = null
    var streamingMessageId: Long? = null
    var finalResponse: String = ""
    var activity: RunActivity = RunActivity.STARTING
    var activityTool: String = ""
    var runtimeStatus: String = ""
    var explicitOutcome: RunOutcome? = null
    val tools: MutableList<SessionToolCall> = mutableListOf()
}

internal fun turnPreview(text: String): String =
    text.trim().lineSequence().firstOrNull().orEmpty().take(PREVIEW_MAX_CHARS)

internal fun upsertToolCallItem(
    items: MutableList<ConversationItem>,
    turn: ActiveCoreTurn,
    event: CoreTurnEvent.ToolCall,
    now: Long,
    nextId: () -> Long,
) {
    val existingIndex = if (event.toolCallId.isNotBlank()) {
        items.indexOfLast { it is ConversationItem.ToolCallItem && it.turnId == turn.turnId && it.toolCallId == event.toolCallId }
    } else -1
    val finishedAt = if (event.status == ToolCallStatus.RUNNING) null else now
    if (existingIndex >= 0) {
        val prev = items[existingIndex] as ConversationItem.ToolCallItem
        items[existingIndex] = prev.copy(
            toolName = event.toolName.ifBlank { prev.toolName },
            argumentsJson = event.argumentsJson ?: prev.argumentsJson,
            resultJson = event.resultJson ?: prev.resultJson,
            status = event.status,
            finishedAt = finishedAt ?: prev.finishedAt,
        )
    } else {
        items += ConversationItem.ToolCallItem(
            id = nextId(),
            toolCallId = event.toolCallId,
            toolName = event.toolName,
            argumentsJson = event.argumentsJson,
            resultJson = event.resultJson,
            status = event.status,
            startedAt = now,
            finishedAt = finishedAt,
            turnId = turn.turnId,
            at = now,
        )
    }
    upsertSessionToolCall(turn.tools, event)
}

internal fun upsertSessionToolCall(tools: MutableList<SessionToolCall>, event: CoreTurnEvent.ToolCall) {
    val existingIndex = if (event.toolCallId.isNotBlank()) {
        tools.indexOfLast { it.toolCallId == event.toolCallId }
    } else -1
    val sequence = if (existingIndex >= 0) tools[existingIndex].sequence else tools.size + 1
    val prev = tools.getOrNull(existingIndex)
    val record = SessionToolCall(
        sequence = sequence,
        toolName = event.toolName.ifBlank { prev?.toolName.orEmpty() },
        argumentsPreview = (event.argumentsJson ?: prev?.argumentsPreview.orEmpty()).take(PREVIEW_MAX_CHARS),
        resultPreview = (event.resultJson ?: prev?.resultPreview.orEmpty()).take(PREVIEW_MAX_CHARS),
        status = event.status.name,
        toolCallId = event.toolCallId,
    )
    if (existingIndex >= 0) tools[existingIndex] = record else tools += record
}

internal fun normalizeTurnItem(
    item: ConversationItem,
    turnId: String,
    now: Long,
    allocateId: (Long) -> Long,
): ConversationItem {
    val id = allocateId(item.id)
    val resolvedTurnId = item.turnId ?: turnId
    val resolvedAt = item.at ?: now
    return when (item) {
        is ConversationItem.TurnHeader -> item.copy(id = id, turnId = resolvedTurnId, at = resolvedAt)
        is ConversationItem.MessageItem -> item.copy(id = id, turnId = resolvedTurnId, at = resolvedAt)
        is ConversationItem.ToolCallItem -> item.copy(id = id, turnId = resolvedTurnId, at = resolvedAt)
        is ConversationItem.ConfirmationItem -> item.copy(id = id, turnId = resolvedTurnId, at = resolvedAt)
        is ConversationItem.RuntimePhaseItem -> item.copy(id = id, turnId = resolvedTurnId, at = resolvedAt)
    }
}

internal fun buildBoardState(
    activeSessionId: String,
    sessions: List<SessionSummary>,
    turns: List<SessionTurn>,
): SessionBoardState {
    val active = sessions.firstOrNull { it.sessionId == activeSessionId }
    val lastAction = turns.asReversed().firstNotNullOfOrNull { it.tools.lastOrNull() }
    return SessionBoardState(activeSession = active, recentTurns = turns.toList(), lastAction = lastAction)
}

internal fun finalActivityFor(outcome: RunOutcome): RunActivity = when (outcome) {
    RunOutcome.FAILED -> RunActivity.FAILED
    RunOutcome.STOPPED -> RunActivity.STOPPED
    RunOutcome.BLOCKED -> RunActivity.BLOCKED
    RunOutcome.COMPLETED, RunOutcome.PARTIAL, RunOutcome.REPLAY_FAILED -> RunActivity.IDLE
}

private const val PREVIEW_MAX_CHARS = 120
