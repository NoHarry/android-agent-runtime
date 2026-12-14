package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.spi.InternalAgentRuntimeApi
import java.io.File

/**
 * How the log store reaches its database (`docs/design/log-as-source-detail.md` 1.2, 1.7): one SQLite database per
 * storage root, through a driver. The store calls [commit] from its writer thread only; the reads may come from any
 * thread. Every query names its columns, so a database with an additive newer schema still reads.
 *
 * - [MemoryLogStorage]: kept in memory, for a runtime without storage and for tests.
 * - [JdbcLogStorage]: SQLite through `java.sql`, with the SQLite JDBC driver on the classpath.
 * - `AndroidLogStorage` (`agent-runtime-android`): the platform's SQLite.
 *
 * A call that meets a corrupt database throws [StorageCorruptException]; any other failure throws what it met. A
 * failed [commit] has rolled back before it throws.
 */
@InternalAgentRuntimeApi
interface LogStorage : AutoCloseable {
    /** Whether this storage writes, and if not, why. */
    val mode: StorageMode

    /** One transaction, all or nothing; durable on power loss when it returns; rolled back before it throws. */
    fun commit(batch: CommitBatch)

    /** Every row of `logs`, those being deleted included, by log id. */
    fun logs(): List<LogRow>

    /** The row for [log], including a deletion mark, or null if the row is absent. */
    fun logRow(log: Long): LogRow? = logs().firstOrNull { it.log == log }

    /** The highest log id ever given, deleted ones included; ids are never reused. */
    fun lastLogId(): Long

    /** The last committed seq of [log]; -1 when it has no record. */
    fun lastSeq(log: Long): Long

    /** The records of [log] with seq from [from] to [to], ascending, read [RowCursor.PAGE] rows a query. */
    fun records(log: Long, from: Long, to: Long): RowCursor

    /**
     * The bytes of the blob [sha256] (lowercase hex), only when [log] holds a reference in `blob_refs`; null otherwise.
     * Verified against byte length and SHA-256; a referenced blob whose CAS object is missing or corrupt throws
     * [StorageCorruptException].
     */
    fun blob(log: Long, sha256: String): ByteArray?

    /** Every blob held by [log], including one put by the host but not named in a record yet (store migration). */
    fun blobHashes(log: Long): List<String> = throw UnsupportedOperationException("This storage does not enumerate blobs.")

    /** The snapshot parts of [log], each projection's in part order. */
    fun snapshots(log: Long): List<SnapshotRow>

    /** The rows of the cross-log index [name]. */
    fun index(name: String): List<IndexRow>

    /**
     * Deletes up to [maxRows] records of [log], a log marked deleting, in one transaction; once none is left, also its
     * snapshots, its blob references, the blobs no other log holds and its `logs` row. True once nothing of it is left.
     */
    fun purge(log: Long, maxRows: Int): Boolean

    /** Runs a maintenance [task] outside any transaction. */
    fun maintain(task: Maintenance): MaintenanceResult

    /** The value of [key] in `meta`; null when it has none. */
    fun meta(key: String): String?

    /** The settings read back from the writing connection when it opened, for diagnostics (1.8). */
    fun settings(): Map<String, String>

    /**
     * One transaction that [block] writes in parts: each [CommitBatch] it passes to `write` is written into the open
     * transaction, which commits when [block] returns and rolls back when it throws (an import's whole thread, 8.1, too
     * large for one batch in memory). Durable on power loss when it returns.
     */
    fun transaction(block: (write: (CommitBatch) -> Unit) -> Unit): Unit =
        throw UnsupportedOperationException("This storage commits whole batches only.")

    /** Every entry of `meta` (salvage copies them, 1.10). */
    fun metaEntries(): Map<String, String> = emptyMap()

    /** Separates SQLite database/WAL bytes from CAS blob directory bytes for maintenance metrics. */
    fun byteStats(): StorageByteStats = StorageByteStats()
}

/** Opens the database of a storage root with one driver (`docs/design/log-as-source-detail.md` 1.2, 1.10). */
@InternalAgentRuntimeApi
interface LogStorageFactory {
    /** The driver's name, as diagnostics and a mismatch between runtimes on one root name it. */
    val name: String

    /**
     * Opens [database] with the settings of 1.8. A new database (no table, `user_version` 0) is created when
     * [readOnly] is false: `auto_vacuum`, then one transaction with the schema ([LogSchema]), `user_version`,
     * `application_id` and [init]. A database of another application, or older than any migration known, fails the
     * open naming the file; a newer `user_version` opens read-only, [StorageMode.NEWER_FORMAT].
     */
    fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage

    /** Makes the entries created, renamed or removed in [dir] durable; throws when it cannot. */
    fun syncDirectory(dir: File)

    /**
     * Whether the calling thread is one that must not wait on the disk: Android's main thread, for the platform's
     * driver. A runtime's `build()` there refuses to open a root this process has not imported yet (8.1), which can take
     * seconds. False for a driver without such a thread.
     */
    fun onMainThread(): Boolean = false
}

/**
 * Whether a storage writes ([WRITER]), or reads only because another process writes it ([LOCKED]), its schema is newer
 * ([NEWER_FORMAT]), or its schema is a legacy version requiring explicit offline migration ([NEEDS_MIGRATION]).
 */
@InternalAgentRuntimeApi
enum class StorageMode {
    WRITER,
    LOCKED,
    NEWER_FORMAT,
    NEEDS_MIGRATION,
}

/**
 * What one transaction writes, in this order: new logs, blobs with the logs that hold them, record rows (each log's a
 * prefix of its pending records, in seq order), snapshot parts, index rows, deletion marks, `meta` entries (a null value
 * removes the key). [dropSnapshots] removes the snapshots of projections no longer registered, before the new parts.
 */
@InternalAgentRuntimeApi
class CommitBatch(
    val newLogs: List<LogRow> = emptyList(),
    val blobs: List<BlobPut> = emptyList(),
    val rows: List<RecordRow> = emptyList(),
    val snapshots: List<SnapshotRow> = emptyList(),
    val indexes: List<IndexRow> = emptyList(),
    val deletions: List<Long> = emptyList(),
    val meta: Map<String, String?> = emptyMap(),
    val dropSnapshots: List<SnapshotKey> = emptyList(),
    val incrementalSnapshots: Set<SnapshotKey> = emptySet(),
    val dropSnapshotParts: List<SnapshotPartKey> = emptyList(),
    val syncFull: Boolean = true,
    val syncWal: Boolean = false,
) {
    /** Whether the batch writes nothing and performs no WAL sync. */
    val isEmpty: Boolean
        get() = !syncWal && newLogs.isEmpty() && blobs.isEmpty() && rows.isEmpty() && snapshots.isEmpty() && indexes.isEmpty() &&
            deletions.isEmpty() && meta.isEmpty() && dropSnapshots.isEmpty() && dropSnapshotParts.isEmpty()
}

/** A row of `logs`: the log id, its thread (null for the host stream and a log being deleted), record 0's time. */
@InternalAgentRuntimeApi
data class LogRow(val log: Long, val thread: String?, val created: Long, val deleting: Boolean = false)

/** A blob [log] holds: its SHA-256 (lowercase hex, of [bytes]) and its bytes, which the storage keeps in parts. */
@InternalAgentRuntimeApi
class BlobPut(val log: Long, val sha256: String, val bytes: ByteArray)

/** A row of `records` (1.3): the payload as compact JSON text, the causes as a JSON array or null for none. */
@InternalAgentRuntimeApi
data class RecordRow(
    val log: Long,
    val seq: Long,
    val t: Long,
    val type: String,
    val span: String?,
    val turn: String?,
    val cause: String?,
    val ign: Boolean,
    val data: String,
)

/** One part of a projection's snapshot of a log (3.2): [state] is UTF-8 JSON, in [LogSchema.PART_BYTES] parts. */
@InternalAgentRuntimeApi
class SnapshotRow(
    val log: Long,
    val projection: String,
    val part: Int,
    val version: Int,
    val seq: Long,
    val fromSeq: Long,
    val state: ByteArray,
)

/** A projection's snapshot of a log, as a whole. */
@InternalAgentRuntimeApi
data class SnapshotKey(val log: Long, val projection: String)

/** A single part of an incremental snapshot of a log. */
@InternalAgentRuntimeApi
data class SnapshotPartKey(val log: Long, val projection: String, val part: Int)

/** A row of a cross-log index (`threads`, `usage`): the log's last seq it reflects and its state, UTF-8 JSON. */
@InternalAgentRuntimeApi
class IndexRow(val name: String, val log: Long, val seq: Long, val state: ByteArray)

/** Rows read a page at a time; [next] gives null after the last. Close it when done. */
@InternalAgentRuntimeApi
interface RowCursor : AutoCloseable {
    fun next(): RecordRow?

    override fun close() {}

    @InternalAgentRuntimeApi
    companion object {
        /** The rows a query reads: each query is a read transaction of its own. */
        const val PAGE = 256
    }
}

/** Work the writer does while nobody waits (1.8, 1.10). */
@InternalAgentRuntimeApi
sealed class Maintenance {
    /** `PRAGMA wal_checkpoint(PASSIVE)`, or `(TRUNCATE)` when [truncate]. */
    @InternalAgentRuntimeApi
    data class Checkpoint(val truncate: Boolean) : Maintenance()

    /** `PRAGMA incremental_vacuum(pages)`. */
    @InternalAgentRuntimeApi
    data class IncrementalVacuum(val pages: Int) : Maintenance()

    /** `PRAGMA quick_check`. */
    @InternalAgentRuntimeApi
    data object QuickCheck : Maintenance()

    /** Exclusive-writer CAS garbage collection sweep (`blob_gc`, stale `.tmp`, and optional orphan CAS files). */
    @InternalAgentRuntimeApi
    data class GcBlobs(val sweepOrphans: Boolean = true) : Maintenance()
}

/**
 * Physical byte accounting separating SQLite database/WAL/SHM bytes from CAS blob directory bytes.
 */
@InternalAgentRuntimeApi
data class StorageByteStats(val sqliteBytes: Long = 0L, val casBlobBytes: Long = 0L)

/**
 * What a [Maintenance] task left: for a checkpoint, the frames still in the WAL; for a vacuum, the free pages left;
 * for a quick check, its messages, empty when the database is sound.
 */
@InternalAgentRuntimeApi
class MaintenanceResult(val pages: Long = 0, val problems: List<String> = emptyList())

/** The database is corrupt (`SQLITE_CORRUPT`) or not a database (`SQLITE_NOTADB`). */
@InternalAgentRuntimeApi
class StorageCorruptException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
