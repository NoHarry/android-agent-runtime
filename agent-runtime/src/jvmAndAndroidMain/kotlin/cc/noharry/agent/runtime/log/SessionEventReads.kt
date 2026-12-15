@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.ThreadLogStatus

/**
 * The diagnostics' reads of a thread's log as [SessionEvent]s (`docs/design/log-as-source-detail.md` 1.12, 4.4):
 * P4 locates the first requested span. A read-only log serves these reads too, including in-memory closers.
 * Call off the main thread.
 */
internal object SessionEventReads {
    /** The records [query] selects, in seq order. */
    fun query(log: ThreadLog, query: SessionEventQuery): List<SessionEvent> {
        val limit = query.limit ?: Int.MAX_VALUE
        if (limit == 0) return emptyList()
        val after = query.afterSeq ?: -1
        if (after == Long.MAX_VALUE) return emptyList()
        val from = firstSeq(log, query)
        val events = ArrayList<SessionEvent>()
        val refs = refLookup(log)
        // A span's run.finished ends its execution, but matching diagnostics may follow even during later turns.
        // One cursor keeps interleaved spans and post-terminal records in seq order without overlapping ranges.
        log.records(maxOf(from, after + 1)).use { cursor ->
            while (events.size < limit) {
                val record = cursor.next() ?: break
                if (query.spanId != null && record.span != query.spanId) continue
                if (query.turnId != null && record.turn != query.turnId) continue
                val event = PublicEvents.of(log.threadId.orEmpty(), record, log.blobSource, refs)
                if (query.types.isEmpty() || event.type in query.types) events += event
            }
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

    private fun firstSeq(log: ThreadLog, query: SessionEventQuery): Long {
        val turnId = query.turnId
        if (turnId == null && query.spanId == null) return 0
        return log.readOrNull(ItemsProjection) { state ->
            if (turnId != null) state.turn(turnId)?.spans?.firstOrNull()?.from
            else state.turns.firstNotNullOfOrNull { turn -> turn.spans.firstOrNull { it.span == query.spanId }?.from }
        } ?: 0
    }

    /** Reads the record a message's reference names, an earlier one of the same log. */
    internal fun refLookup(log: ThreadLog): (Long) -> LogRecord? = { seq -> log.records(seq, seq).use { it.next() } }
}
