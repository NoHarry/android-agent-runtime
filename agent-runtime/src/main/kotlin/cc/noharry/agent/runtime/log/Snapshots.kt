package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.SnapshotKey
import cc.noharry.agent.runtime.log.store.SnapshotPartKey
import cc.noharry.agent.runtime.log.store.SnapshotRow

/**
 * A projection's snapshot of a log as the `snapshots` table holds it (`docs/design/log-as-source-detail.md` 3.2): the
 * projection's [version], the [seq] of the record the state reflects, where a load reads from to go on ([fromSeq]),
 * and the [state] bytes (or multi-part [parts] for an [IncrementalSnapshotProjection]).
 */
internal class ProjectionSnapshot(
    val projection: String,
    val version: Int,
    val seq: Long,
    val fromSeq: Long,
    val state: ByteArray,
    val parts: Map<Int, ByteArray>? = null,
)

/** The snapshots of a log's projections at one record, taken under the log's lock. */
internal class SnapshotCapture(
    val seq: Long,
    val fromSeq: Long,
    val states: List<Pair<Projection<*>, ByteArray>>,
)

/** One projection's encoded snapshot payload: either a full blob or an incremental delta/full part set. */
internal class EncodedSnapshot(
    val projection: Projection<*>,
    val bytes: ByteArray? = null,
    val incremental: IncrementalEncodeResult? = null,
)

/** Materialized rows, incremental keys, evicted parts, and new checkpoints for a snapshot capture. */
internal class EncodedSnapshotRows(
    val rows: List<SnapshotRow>,
    val incrementalKeys: Set<SnapshotKey>,
    val dropParts: List<SnapshotPartKey>,
    val checkpoints: Map<String, Any>,
    val projectionIds: List<String>,
)

/** What a load found: the snapshots it trusts, and the projection ids of every snapshot stored for the log. */
internal class SnapshotLoad(val trusted: List<ProjectionSnapshot>, val stored: Set<String>)

/** A snapshot to and from the rows of `snapshots`: raw snapshot bytes in [LogSchema.PART_BYTES] parts. */
internal object SnapshotRows {
    /** The rows of every snapshot of [capture], for [log]. */
    fun rows(log: Long, capture: SnapshotCapture): List<SnapshotRow> = capture.states.flatMap { (projection, state) ->
        LogSchema.parts(state).mapIndexed { part, bytes ->
            SnapshotRow(log, projection.id, part, projection.version, capture.seq, capture.fromSeq, bytes)
        }
    }

    /** Materializes mixed full and incremental projection snapshots for [log] at `(seq, fromSeq)`. */
    fun encode(log: Long, seq: Long, fromSeq: Long, states: List<EncodedSnapshot>): EncodedSnapshotRows {
        val rows = ArrayList<SnapshotRow>()
        val incrementalKeys = HashSet<SnapshotKey>()
        val dropParts = ArrayList<SnapshotPartKey>()
        val checkpoints = HashMap<String, Any>()
        val ids = ArrayList<String>(states.size)
        for (entry in states) {
            val proj = entry.projection
            ids += proj.id
            val inc = entry.incremental
            if (inc != null) {
                for ((part, bytes) in inc.parts) {
                    rows += SnapshotRow(log, proj.id, part, proj.version, seq, fromSeq, bytes)
                }
                if (inc.incremental) {
                    incrementalKeys += SnapshotKey(log, proj.id)
                    for (dropPart in inc.dropParts) {
                        dropParts += SnapshotPartKey(log, proj.id, dropPart)
                    }
                }
                checkpoints[proj.id] = inc.checkpoint
            } else if (entry.bytes != null) {
                LogSchema.parts(entry.bytes).forEachIndexed { part, bytes ->
                    rows += SnapshotRow(log, proj.id, part, proj.version, seq, fromSeq, bytes)
                }
            }
        }
        return EncodedSnapshotRows(rows, incrementalKeys, dropParts, checkpoints, ids)
    }

    /**
     * The snapshots of [rows] that are trusted for [projections] of a log whose last committed seq is [lastSeq]: of
     * the projection's version, with `0 <= from_seq <= seq + 1`, `seq` at most [lastSeq], and every part present and
     * agreeing. Whether the payload decodes is checked when the projection is restored.
     */
    fun read(rows: List<SnapshotRow>, projections: List<Projection<*>>, lastSeq: Long): SnapshotLoad {
        val byProjection = rows.groupBy { it.projection }
        val trusted = projections.mapNotNull { projection ->
            byProjection[projection.id]?.let { parts -> trusted(projection, parts, lastSeq) }
        }
        return SnapshotLoad(trusted, byProjection.keys)
    }

    private fun trusted(projection: Projection<*>, parts: List<SnapshotRow>, lastSeq: Long): ProjectionSnapshot? {
        if (projection is IncrementalSnapshotProjection<*>) {
            val manifest = parts.firstOrNull { it.part == 0 } ?: return null
            if (manifest.version != projection.version) return null
            if (manifest.seq > lastSeq || manifest.fromSeq < 0 || manifest.fromSeq > manifest.seq + 1) return null
            if (parts.any { it.version != manifest.version || it.seq > manifest.seq }) return null
            val partMap = HashMap<Int, ByteArray>(parts.size * 2)
            for (row in parts) partMap[row.part] = row.state
            return ProjectionSnapshot(projection.id, manifest.version, manifest.seq, manifest.fromSeq, manifest.state, partMap)
        }
        val first = parts.first()
        val agree = parts.all { it.version == first.version && it.seq == first.seq && it.fromSeq == first.fromSeq }
        if (!agree || first.version != projection.version) return null
        if (first.seq > lastSeq || first.fromSeq < 0 || first.fromSeq > first.seq + 1) return null
        val bytes = LogSchema.join(parts.sortedBy { it.part }.map { it.part to it.state }) ?: return null
        return ProjectionSnapshot(projection.id, projection.version, first.seq, first.fromSeq, bytes)
    }

    /** The snapshots stored for [log] of projections in [stored] that [registered] no longer has. */
    fun unregistered(log: Long, stored: Set<String>, registered: List<Projection<*>>): List<SnapshotKey> =
        unregisteredIds(log, stored, registered.mapTo(HashSet()) { it.id })

    /** The snapshots stored for [log] of projections in [stored] not in [registeredIds]. */
    fun unregisteredIds(log: Long, stored: Set<String>, registeredIds: Set<String>): List<SnapshotKey> =
        stored.filter { it !in registeredIds }.map { SnapshotKey(log, it) }
}
