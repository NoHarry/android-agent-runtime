@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.projections.TurnSpan
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.ThreadLogStatus

/**
 * The diagnostics' reads of a thread's log as [SessionEvent]s (`docs/design/log-as-source-detail.md` 1.12, 4.4):
 * a span or a turn reads the seq ranges P4 keeps for it ([ItemsProjection]), anything else the log from its start; a
 * log that only reads serves them as well, closers in memory included. Blocking: call off the main thread.
 */
internal object SessionEventReads {
    /** The records [query] selects, in seq order. */
    fun query(log: ThreadLog, query: SessionEventQuery): List<SessionEvent> {
        val limit = query.limit ?: Int.MAX_VALUE
        if (limit == 0) return emptyList()
        val after = query.afterSeq ?: -1
        if (after == Long.MAX_VALUE) return emptyList()
        val ranges = ranges(log, query) ?: listOf(Range(0, Long.MAX_VALUE, null))
        val events = ArrayList<SessionEvent>()
        val refs = refLookup(log)
        for (range in ranges) {
            log.records(maxOf(range.from, after + 1), range.to).use { cursor ->
                while (events.size < limit) {
                    val record = cursor.next() ?: break
                    if (!selected(record, query, range)) continue
                    val event = PublicEvents.of(log.threadId.orEmpty(), record, log.blobSource, refs)
                    if (query.types.isEmpty() || event.type in query.types) events += event
                }
            }
            if (events.size >= limit) break
        }
        return events
    }

    /** Every span of [turnId] (its attempts), in seq order. */
    fun replay(log: ThreadLog, turnId: String): List<SessionEvent> = query(log, SessionEventQuery(log.threadId.orEmpty(), turnId = turnId))

    /** Where [log] stands; [durable] for a log of a storage root's database. */
    fun status(threadId: String, log: ThreadLog?, durable: Boolean): ThreadLogStatus {
        if (log == null) return ThreadLogStatus(threadId, exists = false, durable = durable, writable = false)
        try {
            log.openSpan // loads the log, so its state and seqs are current
        } catch (e: LogFailedException) {
            return ThreadLogStatus(threadId, true, durable, writable = false, lastSeq = log.lastSeq, durableSeq = log.durableSeq, code = e.code)
        }
        val code = when (val state = log.state) {
            LogState.Open -> if (log.store.corrupt) LogErrorCodes.LOG_CORRUPT else null
            is LogState.ReadOnly -> state.reason.code
            else -> LogErrorCodes.STORAGE_FAILED
        }
        return ThreadLogStatus(threadId, true, durable, writable = code == null, lastSeq = log.lastSeq, durableSeq = log.durableSeq, code = code)
    }

    /** A seq range to read and the span its records must belong to (null: any). */
    private class Range(val from: Long, val to: Long, val span: String?)

    /** The ranges of the query's span or turn, from P4; null to read the whole log. */
    private fun ranges(log: ThreadLog, query: SessionEventQuery): List<Range>? {
        if (query.spanId == null && query.turnId == null) return null
        val turnId = query.turnId
        val spans: List<TurnSpan>? = log.readOrNull(ItemsProjection) { state ->
            when {
                turnId != null -> state.turn(turnId)?.spans.orEmpty().filter { query.spanId == null || it.span == query.spanId }
                else -> state.turns.firstNotNullOfOrNull { turn -> turn.spans.firstOrNull { it.span == query.spanId } }?.let(::listOf).orEmpty()
            }
        }
        // A store without P4 (a store's own tests): the whole log, filtered. A turn P4 does not know has no records.
        if (spans == null) return listOf(Range(0, Long.MAX_VALUE, query.spanId))
        if (spans.isEmpty()) return if (query.turnId == null) listOf(Range(0, Long.MAX_VALUE, query.spanId)) else emptyList()
        return spans.map { Range(it.from, if (it.to >= 0) it.to else Long.MAX_VALUE, it.span) }
    }

    private fun selected(record: LogRecord, query: SessionEventQuery, range: Range): Boolean =
        (range.span == null || record.span == range.span) && (query.turnId == null || record.turn == query.turnId) &&
            (query.spanId == null || record.span == query.spanId)

    /** Reads the record a message's reference names, an earlier one of the same log. */
    internal fun refLookup(log: ThreadLog): (Long) -> LogRecord? = { seq -> log.records(seq, seq).use { it.next() } }
}
