package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.ClosedCounts
import cc.noharry.agent.runtime.log.records.LogRepairedRecord
import kotlinx.serialization.json.JsonObject

/**
 * Computes the records that close what a loaded log leaves open (`docs/design/log-as-source-detail.md` 4.1), from its
 * projections alone, so a crash during repair repairs again only what is still open. A log loaded for writing appends
 * them and flushes before anyone uses it; a log loaded for reading folds them in memory only (4.4).
 *
 * [closers] runs under the log's lock, and the flush that follows waits there for the writer: it reads this log's
 * projections only and never opens or uses another log (another log's load may be waiting on a lock this one holds).
 */
internal fun interface Repair {
    fun closers(view: RepairView): List<Closer>

    companion object {
        /**
         * Closes nothing but a salvaged log, which gets its `log.repaired` naming the first seq lost: for the store's own
         * tests, whose records are not a run's. A thread's store repairs with [LogRepair].
         */
        val STUB = Repair { view ->
            val lost = view.salvagedFrom ?: return@Repair emptyList()
            val repaired = LogRepairedRecord(ClosedCounts(0, 0, 0, 0, 0), salvagedFrom = lost)
            listOf(Closer(RecordType.LOG_REPAIRED, LogRepairedRecord.encode(repaired)))
        }
    }
}

/**
 * What a repair sees: the loaded log's projections, its last committed seq, its open span and that span's [records] from
 * its `run.started` (the loaded log keeps them), the log's [blobs], and what a salvage lost.
 */
internal class RepairView(
    val threadId: String?,
    val lastSeq: Long,
    val openSpan: SpanRef?,
    val salvagedFrom: Long?,
    private val folder: ProjectionFolder,
    val records: List<LogRecord> = emptyList(),
    val blobs: BlobSource = BlobSource.NONE,
) {
    /** [projection]'s state; it must not be changed. */
    fun <S : Any> state(projection: Projection<S>): S = folder.state(projection)

    /** [projection]'s state, or null when the log does not fold it (a store's own tests register none). */
    fun <S : Any> stateOrNull(projection: Projection<S>): S? =
        if (folder.projections.any { it.id == projection.id }) folder.state(projection) else null
}

/** A record repair appends. */
internal class Closer(
    val type: RecordType,
    val data: JsonObject,
    val span: SpanRef? = null,
    val cause: List<Long> = emptyList(),
)
