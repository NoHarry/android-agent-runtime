package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.SnapshotRow
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull

/**
 * Checks a projection against a log (`docs/design/log-as-source-detail.md` 10.1): its live state, its state folded from
 * record 0, and its state restored from a snapshot at random seqs with the rest folded on top encode to the same
 * bytes. The snapshot goes through the rows a store writes and its trust rules, and the fold after it sees only the
 * records from the snapshot's `from_seq`, as a load does, so a projection that reads outside its span, encodes
 * nondeterministically or loses something in [Projection.decode] fails here.
 */
internal object ProjectionTestHarness {
    /** Checks [projection] as [log] holds it now; nothing may append to the log meanwhile. */
    fun <S : Any> check(log: ThreadLog, projection: Projection<S>, random: Random = Random(SEED), snapshots: Int = 3) {
        val live = log.read(projection) { projection.encode(it).toString() }
        check(log.all(), live, projection, log.threadId, log::readBlob, random, snapshots)
    }

    /** Checks that [live], a state of [projection] encoded, is what [records] (from record 0) fold to, by every path. */
    fun check(
        records: List<LogRecord>,
        live: String,
        projection: Projection<*>,
        threadId: String?,
        blobs: (String) -> ByteArray?,
        random: Random = Random(SEED),
        snapshots: Int = 3,
    ) {
        assertEquals("records from 0", records.indices.map { it.toLong() }, records.map { it.seq })
        assertEquals("${projection.id}: live = fold from record 0", live, fold(records, projection, threadId, blobs))
        for (seq in records.map { it.seq }.shuffled(random).take(snapshots).sorted()) {
            val restored = foldFrom(snapshotAt(records, seq, projection, threadId, blobs), records, projection, threadId, blobs)
            assertEquals("${projection.id}: live = snapshot at $seq + the rest", live, restored)
        }
    }

    /** [projection]'s state folded over [records] from record 0, encoded. */
    fun fold(records: List<LogRecord>, projection: Projection<*>, threadId: String?, blobs: (String) -> ByteArray?): String {
        val folder = ProjectionFolder(threadId, listOf(projection), blobs)
        records.forEach(folder::apply)
        return folder.encode(projection).toString()
    }

    /** The snapshot rows of [projection]'s state at [seq], as a store writes them for log 1. */
    fun snapshotAt(
        records: List<LogRecord>,
        seq: Long,
        projection: Projection<*>,
        threadId: String?,
        blobs: (String) -> ByteArray?,
    ): List<SnapshotRow> {
        val folder = ProjectionFolder(threadId, listOf(projection), blobs)
        records.takeWhile { it.seq <= seq }.forEach(folder::apply)
        return SnapshotRows.rows(LOG, SnapshotCapture(seq, folder.from, listOf(projection to folder.encodeBytes(projection))))
    }

    /** [rows] read back as a load trusts them, then the records from their `from_seq` folded on top; encoded. */
    fun foldFrom(
        rows: List<SnapshotRow>,
        records: List<LogRecord>,
        projection: Projection<*>,
        threadId: String?,
        blobs: (String) -> ByteArray?,
    ): String {
        val read = SnapshotRows.read(rows, listOf(projection), records.last().seq).trusted.singleOrNull()
        assertNotNull("the snapshot is trusted", read)
        val folder = ProjectionFolder(threadId, listOf(projection), blobs)
        assertEquals("the snapshot decodes", true, folder.restore(projection.id, read!!.seq, read.state))
        records.filter { it.seq >= read.fromSeq }.forEach(folder::apply)
        return folder.encode(projection).toString()
    }

    private const val SEED = 20261115
    private const val LOG = 1L
}
