@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.InputPart
import cc.noharry.agent.Question
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.protocol.ToolCallStatus
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload

/** Compose the audited SDK item shape with record-derived metadata, never wall-clock guesses. */
internal fun transcriptRows(
    state: TranscriptState,
    sdk: List<ThreadItem>,
    turns: Set<String>,
    redactExtra: (ConversationItem) -> ConversationItem = { it.publicView(patternView) },
    publicText: (String) -> String = patternView,
    renderFacts: (SessionEvent, SessionEventPayload.Fact) -> List<ConversationItem> = ::renderTranscriptFact,
): List<ConversationItem> {
    val byTurn = sdk.groupBy { it.turnId }
    return state.turns.filter { it.turnId in turns }.flatMap { turn ->
        val all = byTurn[turn.turnId].orEmpty()
        val items = all.filterNot { item ->
            item is Question && !item.async && all.any {
                it is ThreadItem.AgentMessage && it.text.trim() == item.text.trim()
            }
        }
        val rows = items.mapNotNull { item ->
            projectTranscriptItem(item, sdkTranscriptId(item.id), turn, state)?.publicSdkRow(item, publicText)
        }
        val factSeqs = state.factSeqs[turn.turnId].orEmpty().toHashSet()
        val facts = state.facts.filter { it.seq in factSeqs }
            .flatMap { renderFacts(it, it.payload as SessionEventPayload.Fact) }
        val extra = state.extraRows.filter { it.turnId == turn.turnId }.map(redactExtra)
        mergeTranscriptRows(rows, extra + facts)
    }
}

/** SDK message bodies are already public. Host labels, joined inputs and constructed payloads are new text. */
private fun ConversationItem.publicSdkRow(item: ThreadItem, view: (String) -> String): ConversationItem = when {
    this is ConversationItem.TurnHeader && item is ThreadItem.UserMessage -> {
        val joined = item.shown == null && item.input.count { it is InputPart.Text } > 1
        val safe = if (joined) view(fullText) else fullText
        copy(label = view(label), preview = view(if (joined) safe.takeWhole(TURN_PREVIEW_CHARS) else preview), fullText = safe)
    }
    this is ConversationItem.MessageItem && item !is ThreadItem.Error -> this
    this is ConversationItem.ToolCallItem && item is ThreadItem.ToolCall -> copy(
        toolName = view(toolName),
        argumentsJson = if (argumentsJson == item.arguments) argumentsJson else argumentsJson?.let(view),
        resultJson = if (resultJson == item.output) resultJson else resultJson?.let(view),
    )
    else -> publicView(view)
}

internal fun projectTranscriptItem(item: ThreadItem, id: Long, turn: SessionTurn, state: TranscriptState): ConversationItem? {
    if (item is ThreadItem.UserMessage && item.steer && item.shown == null) return null
    val mode = when (state.approvals[item.id]?.policy) {
        "REMEMBER" -> ConfirmationMode.ALLOW_CONFIRMED_DOMAINS
        "APPROVE_ALL" -> ConfirmationMode.ALLOW_ALL_SESSION
        "DENY_ALL" -> ConfirmationMode.DENY_ALL
        else -> ConfirmationMode.ASK_EVERY_TIME
    }
    val shown = (item as? ThreadItem.UserMessage)?.shown
    val projected = projectSdkItem(item, id, mode, null, shown) ?: return null
    val seq = item.id.substringBefore('.').toLongOrNull()
    val at = seq?.let(state.recordTimes::get) ?: turn.startedAtEpochMillis
    val final = if (
        projected is ConversationItem.MessageItem && projected.role == TranscriptRole.ASSISTANT &&
        turn.finalStatus == "WAITING_USER_INPUT" && projected.content.trim() == turn.finalResponse.trim()
    ) projected.copy(final = true) else projected
    return final.loggedMetadata(turn.turnId, at, item, state)
}

internal fun sdkTranscriptId(id: String): Long {
    val parts = id.split('.', limit = 2)
    return transcriptId(parts[0].toLong(), parts.getOrNull(1)?.toInt() ?: 0)
}

private fun ConversationItem.loggedMetadata(turn: String, at: Long, sdk: ThreadItem, state: TranscriptState): ConversationItem = when (this) {
    is ConversationItem.TurnHeader -> copy(turnId = turn, at = at)
    is ConversationItem.MessageItem -> copy(turnId = turn, at = at)
    is ConversationItem.RuntimePhaseItem -> copy(turnId = turn, at = at)
    is ConversationItem.ToolCallItem -> {
        val timing = (sdk as? ThreadItem.ToolCall)?.let { state.tools[it.id] ?: state.tools[toolCallId] }
        copy(
            turnId = turn,
            at = at,
            startedAt = timing?.at ?: at,
            finishedAt = if (status == ToolCallStatus.RUNNING) null else timing?.end ?: at,
        )
    }
    is ConversationItem.ConfirmationItem -> {
        val timing = state.approvals[sdk.id]
        copy(turnId = turn, at = timing?.at ?: at, createdAt = timing?.at ?: at, resolvedAt = timing?.end)
    }
}

/** Runtime items retain P4 order; app rows join at their record position, never by numeric row-id sorting. */
private fun mergeTranscriptRows(runtime: List<ConversationItem>, extra: List<ConversationItem>): List<ConversationItem> {
    val result = runtime.toMutableList()
    for (row in extra) {
        val at = result.indexOfFirst { transcriptSequence(it.id) > transcriptSequence(row.id) }
        if (at < 0) result += row else result.add(at, row)
    }
    return result
}
