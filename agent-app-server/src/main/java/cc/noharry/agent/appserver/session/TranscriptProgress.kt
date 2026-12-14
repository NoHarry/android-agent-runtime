package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.ConfirmationStatus
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.ToolCallStatus

/** A page read and a native event can cross in flight. Neither may undo progress already shown for the same item. */
internal fun retainTranscriptProgress(before: ConversationItem?, next: ConversationItem): ConversationItem = when {
    before is ConversationItem.ConfirmationItem && next is ConversationItem.ConfirmationItem && before.pendingId == next.pendingId &&
        before.status != ConfirmationStatus.PENDING && next.status == ConfirmationStatus.PENDING ->
        next.copy(status = before.status, resolvedAt = before.resolvedAt, mode = before.mode)
    before is ConversationItem.MessageItem && next is ConversationItem.MessageItem && before.role == next.role -> {
        val longer = before.content.length > next.content.length && before.content.startsWith(next.content)
        if (longer || before.final && !next.final) next.copy(
            content = if (longer) before.content else next.content, final = before.final || next.final,
        ) else next
    }
    before is ConversationItem.ToolCallItem && next is ConversationItem.ToolCallItem && before.toolCallId == next.toolCallId ->
        mergeToolProgress(before, next)
    else -> next
}

private fun mergeToolProgress(before: ConversationItem.ToolCallItem, next: ConversationItem.ToolCallItem): ConversationItem.ToolCallItem = when {
    before.status != ToolCallStatus.RUNNING && next.status == ToolCallStatus.RUNNING ->
        next.copy(status = before.status, resultJson = before.resultJson, finishedAt = before.finishedAt)
    next.status == ToolCallStatus.RUNNING && before.resultJson?.startsWith(next.resultJson.orEmpty()) == true ->
        next.copy(resultJson = before.resultJson)
    else -> next
}
