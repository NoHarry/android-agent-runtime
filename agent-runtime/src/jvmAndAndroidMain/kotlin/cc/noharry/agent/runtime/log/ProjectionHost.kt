package cc.noharry.agent.runtime.log

/**
 * The projections of a loaded [ThreadLog] (`docs/design/log-as-source-detail.md` 3.1, 3.2, 1.10): every record is folded
 * into [folder] under the log's lock, in seq order, those read on load and those appended alike; there is no other way
 * to fill a projection. For a log loaded for reading only, [folder] is `base`, folded from the committed rows, and
 * [view] the copy with the closers folded in memory. It also keeps the records of the open span and the span before
 * it, and when the last snapshot was taken or restored; the log takes the snapshots ([ThreadLog.snapshotItem]). A
 * host belongs to one load of its log ([generation]): the next load makes a new one.
 */
internal class ProjectionHost(
    val generation: Int,
    val folder: ProjectionFolder,
    val writable: Boolean,
) {
    var view: ProjectionFolder? = null
    /** Repair closers folded into [view] in memory on a read-only log; empty when open or no closers. */
    var viewClosers: List<LogRecord> = emptyList()
    val tail = ArrayDeque<LogRecord>()
    var openSpan: SpanRef? = null
    var openDiagnostics = 0
        private set
    private var spanStart = -1L
    private var previousSpanStart = -1L

    /** The last seq a snapshot was taken or restored at; -1 for none. */
    var snapshotSeq = -1L

    /** Whether records were folded since the last snapshot. */
    var foldedSince = false

    /** The projections with snapshot rows in the database for this log. */
    var storedSnapshots: Set<String> = emptySet()

    /** Last durably committed incremental snapshot checkpoints, keyed by projection id -> (seq, checkpoint). */
    val committedCheckpoints = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Any>>()

    fun committedCheckpointMap(): Map<String, Any> = committedCheckpoints.mapValues { it.value.second }

    fun markCheckpointsCommitted(seq: Long, checkpoints: Map<String, Any>) {
        for ((id, cp) in checkpoints) {
            committedCheckpoints.compute(id) { _, prev ->
                if (prev == null || seq >= prev.first) seq to cp else prev
            }
        }
    }

    /** What a reader reads: the view with the closers when there is one. */
    val readable: ProjectionFolder get() = view ?: folder

    /** The records of the open span, from its `run.started`; none when no span is open. */
    fun openSpanRecords(): List<LogRecord> = if (openSpan == null) emptyList() else tail.filter { it.seq >= spanStart }

    /** Keeps [record] in the tail and follows its span; records before the previous span go once durable. */
    fun remember(record: LogRecord, durableSeq: Long, hostStream: Boolean) {
        if (record.type == RecordType.RUN_STARTED.wireName && record.span != null) {
            previousSpanStart = spanStart
            spanStart = record.seq
            openSpan = SpanRef(record.span, record.turn)
            openDiagnostics = 0
        } else if (record.type == RecordType.DIAG.wireName && record.span != null && record.span == openSpan?.span) {
            openDiagnostics++
        } else if (record.type == RecordType.RUN_FINISHED.wireName && record.span == openSpan?.span) {
            openSpan = null
        }
        tail.addLast(record)
        trim(durableSeq, hostStream)
    }

    /** Drops the durable records before the span before the open one; the host stream keeps none that is durable. */
    fun trim(durableSeq: Long, hostStream: Boolean) {
        val keepFrom = when {
            hostStream -> Long.MAX_VALUE
            previousSpanStart >= 0 -> previousSpanStart
            spanStart >= 0 -> spanStart
            else -> Long.MAX_VALUE
        }
        while (tail.isNotEmpty() && tail.first().seq < keepFrom && tail.first().seq <= durableSeq) tail.removeFirst()
    }
}
