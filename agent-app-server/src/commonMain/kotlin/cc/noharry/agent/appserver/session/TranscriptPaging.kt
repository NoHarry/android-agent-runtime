@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.ThreadItem
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import kotlinx.serialization.json.JsonObject

/** Pure-Kotlin facade for transcript paging and deterministic row identity across JVM, Android, and iOS. */
internal object TranscriptPaging {
    fun itemId(seq: Long, part: Int = 0): Long = transcriptId(seq, part)

    fun sequenceOf(itemId: Long): Long = transcriptSequence(itemId)

    suspend fun page(
        state: TranscriptState,
        beforeItemId: Long?,
        limit: Int,
        items: suspend (Set<String>) -> List<ThreadItem>,
        events: suspend (String) -> List<SessionEvent>,
        event: suspend (Long) -> SessionEvent?,
        redactExtra: (ConversationItem) -> ConversationItem = { it.publicView(patternView) },
        publicText: (String) -> String = patternView,
        renderFacts: (SessionEvent, SessionEventPayload.Fact) -> List<ConversationItem> = ::renderTranscriptFact,
    ): ThreadSnapshot = transcriptPage(
        state = state,
        beforeItemId = beforeItemId,
        limit = limit,
        items = items,
        events = events,
        event = event,
        redactExtra = redactExtra,
        publicText = publicText,
        renderFacts = renderFacts,
    )
}

/** Pages by transcript order. Reading an old page never folds the later turns merely to discard them. */
internal suspend fun transcriptPage(
    state: TranscriptState,
    beforeItemId: Long?,
    limit: Int,
    items: suspend (Set<String>) -> List<ThreadItem>,
    events: suspend (String) -> List<SessionEvent>,
    event: suspend (Long) -> SessionEvent?,
    redactExtra: (ConversationItem) -> ConversationItem = { it.publicView(patternView) },
    publicText: (String) -> String = patternView,
    renderFacts: (SessionEvent, SessionEventPayload.Fact) -> List<ConversationItem> = ::renderTranscriptFact,
): ThreadSnapshot {
    require(limit in 1..1000) { "Transcript page limit must be between 1 and 1000." }
    val beforeTurn = beforeItemId?.let { cursorTurn(state, it, event) }
    var index = if (beforeTurn == "") -1 else beforeTurn?.let { id ->
        state.turns.indexOfLast { it.turnId == id }.also { require(it >= 0) { "Unknown transcript cursor." } }
    } ?: state.turns.lastIndex
    var rows = emptyList<ConversationItem>()
    while (index >= 0 && rows.size <= limit) {
        val turn = state.turns[index--]
        val metadata = turnMetadata(state, turn.turnId, events, event)
        val current = transcriptRows(metadata, items(setOf(turn.turnId)), setOf(turn.turnId), redactExtra, publicText, renderFacts)
        rows = beforeCursor(current, beforeItemId.takeIf { turn.turnId == beforeTurn }) + rows
    }
    var unscopedRemain = false
    if (index < 0 && rows.size <= limit) {
        val prefix = standaloneRows(state, beforeItemId.takeIf { beforeTurn == "" }, limit + 1 - rows.size, event, redactExtra, renderFacts)
        rows = prefix.first + rows
        unscopedRemain = prefix.second
    }
    return ThreadSnapshot(state.threadId, rows.takeLast(limit), hasOlder = index >= 0 || unscopedRemain || rows.size > limit)
}

private suspend fun cursorTurn(state: TranscriptState, before: Long, event: suspend (Long) -> SessionEvent?): String {
    val seq = transcriptSequence(before)
    val row = event(seq) ?: throw IllegalArgumentException("Unknown transcript cursor.")
    val fact = row.payload as? SessionEventPayload.Fact
    return state.factSeqs.entries.firstOrNull { seq in it.value }?.key
        ?: fact?.about?.turn ?: (fact?.body?.json() as? JsonObject)?.text("turn") ?: row.turnId
        ?: "".takeIf { seq in state.unscopedSeqs }
        ?: throw IllegalArgumentException("Unknown transcript cursor.")
}

private suspend fun turnMetadata(
    state: TranscriptState,
    id: String,
    events: suspend (String) -> List<SessionEvent>,
    event: suspend (Long) -> SessionEvent?,
): TranscriptState {
    var metadata = if ((state.starts[id] ?: Long.MAX_VALUE) < state.metadataFrom) {
        events(id).fold(TranscriptProjection.initial(), TranscriptProjection::apply)
    } else state
    val loaded = metadata.facts.mapTo(hashSetOf()) { it.seq }
    val older = state.factSeqs[id].orEmpty().filterNot { it in loaded }.mapNotNull { event(it) }
    metadata = metadata.copy(facts = metadata.facts + older, factSeqs = metadata.factSeqs + (id to state.factSeqs[id].orEmpty()))
    return metadata
}

private fun beforeCursor(rows: List<ConversationItem>, cursor: Long?): List<ConversationItem> {
    if (cursor == null) return rows
    val boundary = rows.indexOfFirst { it.id == cursor }
    require(boundary >= 0) { "Unknown transcript cursor." }
    return rows.take(boundary)
}

private suspend fun standaloneRows(
    state: TranscriptState,
    cursor: Long?,
    needed: Int,
    event: suspend (Long) -> SessionEvent?,
    redactExtra: (ConversationItem) -> ConversationItem,
    renderFacts: (SessionEvent, SessionEventPayload.Fact) -> List<ConversationItem>,
): Pair<List<ConversationItem>, Boolean> {
    val seqs = (state.factSeqs[""].orEmpty() + state.unscopedSeqs).distinct().sorted()
        .let { all -> if (cursor == null) all else all.takeWhile { it <= transcriptSequence(cursor) } }
    var index = seqs.lastIndex
    var rows = emptyList<ConversationItem>()
    while (index >= 0 && rows.size < needed) {
        val seq = seqs[index--]
        val raw = state.facts.firstOrNull { it.seq == seq } ?: event(seq) ?: continue
        val current = (raw.payload as? SessionEventPayload.Fact)?.let { renderFacts(raw, it) }
            ?: state.extraRows.filter { transcriptSequence(it.id) == seq }.ifEmpty {
                TranscriptProjection.apply(TranscriptProjection.initial(), raw).extraRows
            }.map(redactExtra)
        rows = beforeCursor(current, cursor?.takeIf { transcriptSequence(it) == seq }) + rows
    }
    return rows to (index >= 0)
}
