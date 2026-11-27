package cc.noharry.agent.runtime.log.store

import java.io.File
import java.io.FileNotFoundException
import java.util.TreeMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The tables of one log database kept in memory (`docs/design/log-as-source-detail.md` 1.2): what a runtime without
 * storage uses, and what tests run the store on. [lock] guards the tables, held only while reading them or while a
 * commit applies its changes; [writeLock] keeps one commit at a time and is held through a whole commit, test hooks
 * included, so reads never wait for a commit to be written, as SQLite's readers in WAL mode do not.
 */
internal class MemoryDatabase {
    val lock = ReentrantLock()
    val writeLock = ReentrantLock()
    val logs = TreeMap<Long, LogRow>()
    var lastLogId = -1L
    val records = TreeMap<Long, RecordRow>()
    val blobs = HashMap<String, ByteArray>()
    val blobRefs = HashMap<Long, LinkedHashSet<String>>()
    val snapshots = TreeMap<SnapshotKey, List<SnapshotRow>>(compareBy<SnapshotKey>({ it.log }, { it.projection }))
    val indexes = TreeMap<Pair<String, Long>, IndexRow>(compareBy<Pair<String, Long>>({ it.first }, { it.second }))
    val meta = TreeMap<String, String>()
    var userVersion = 0
}

/** A thread's log in memory: its [bytes] and when it last appended ([lastAt]). */
internal class MemoryLogUsage(val thread: String, val bytes: Long, val lastAt: Long)

/**
 * A [LogStorage] over a [MemoryDatabase]; [faults] is a test's hook on commits. It behaves as the SQL drivers do where a
 * test could tell: a commit is all or nothing, reads see the last commit and never wait for one being written, a purge
 * refuses a log not marked deleting, a closed storage refuses every call. It differs in what memory has not: no WAL
 * (checkpoints and vacuum find nothing to do), no pages and no corruption. Tests of those run on JDBC and the platform.
 */
internal class MemoryLogStorage(
    val database: MemoryDatabase = MemoryDatabase().also { it.userVersion = LogSchema.USER_VERSION },
    override val mode: StorageMode = StorageMode.WRITER,
    private val faults: StorageFaults? = null,
) : LogStorage {
    @Volatile
    private var closed = false

    override fun commit(batch: CommitBatch) = transaction { write -> write(batch) }

    override fun transaction(block: (write: (CommitBatch) -> Unit) -> Unit) {
        open()
        check(mode == StorageMode.WRITER) { "This storage only reads ($mode)." }
        database.writeLock.withLock {
            val commit = MemoryCommit(database, faults)
            block { batch -> commit.stage(batch) }
            commit.applyAll()
        }
    }

    override fun logs(): List<LogRow> = read { database.logs.values.toList() }

    override fun logRow(log: Long): LogRow? = read { database.logs[log] }

    /** What each live thread's log holds in memory, its rows' text and its blobs' bytes, and when it last appended. */
    fun usage(): List<MemoryLogUsage> = read {
        database.logs.values.filter { it.thread != null && !it.deleting }.map { row ->
            val records = database.records.subMap(LogSchema.recordId(row.log, 0), true, LogSchema.recordId(row.log, LogSchema.MAX_SEQ), true).values
            val text = records.sumOf { it.data.length.toLong() * 2 }
            val blobs = database.blobRefs[row.log].orEmpty().sumOf { database.blobs[it]?.size?.toLong() ?: 0 }
            MemoryLogUsage(checkNotNull(row.thread), text + blobs, records.lastOrNull()?.t ?: row.created)
        }
    }

    override fun lastLogId(): Long = read {
        maxOf(database.lastLogId, database.meta[LogSchema.META_LOG_ID_FLOOR]?.toLongOrNull() ?: -1)
    }

    override fun lastSeq(log: Long): Long = read { lastSeqOf(database, log) }

    override fun records(log: Long, from: Long, to: Long): RowCursor = object : RowCursor {
        private var next = maxOf(0, from)
        private var page = ArrayDeque<RecordRow>()

        override fun next(): RecordRow? {
            if (page.isEmpty() && next <= to) {
                val rows = read {
                    database.records.subMap(LogSchema.recordId(log, next), true, LogSchema.recordId(log, minOf(to, LogSchema.MAX_SEQ)), true)
                        .values.take(RowCursor.PAGE)
                }
                page = ArrayDeque(rows)
                next = if (rows.size < RowCursor.PAGE) to + 1 else rows.last().seq + 1
            }
            return page.removeFirstOrNull()
        }
    }

    override fun blob(log: Long, sha256: String): ByteArray? = read {
        if (database.blobRefs[log]?.contains(sha256) != true) null else database.blobs[sha256]?.copyOf()
    }

    override fun blobHashes(log: Long): List<String> = read { database.blobRefs[log].orEmpty().sorted() }

    override fun snapshots(log: Long): List<SnapshotRow> = read { database.snapshots.filterKeys { it.log == log }.values.flatten() }

    override fun index(name: String): List<IndexRow> = read { database.indexes.values.filter { it.name == name } }

    override fun purge(log: Long, maxRows: Int): Boolean {
        open()
        check(mode == StorageMode.WRITER) { "This storage only reads ($mode)." }
        require(maxRows > 0) { "A purge removes at least one row." }
        return database.writeLock.withLock {
            database.lock.withLock {
                val row = database.logs[log]
                check(row == null || row.deleting) { "Log $log is not marked deleting." }
                val range = database.records.subMap(LogSchema.recordId(log, 0), true, LogSchema.recordId(log, LogSchema.MAX_SEQ), true)
                range.keys.take(maxRows).forEach(database.records::remove)
                if (range.isNotEmpty()) return@withLock false
                database.snapshots.keys.removeAll { it.log == log }
                val held = database.blobRefs.remove(log).orEmpty()
                held.filter { sha -> database.blobRefs.values.none { sha in it } }.forEach(database.blobs::remove)
                database.indexes.keys.removeAll { it.second == log }
                database.logs.remove(log)
                true
            }
        }
    }

    override fun maintain(task: Maintenance): MaintenanceResult {
        open()
        return MaintenanceResult()
    }

    override fun meta(key: String): String? = read { database.meta[key] }

    override fun metaEntries(): Map<String, String> = read { database.meta.toMap() }

    override fun settings(): Map<String, String> = mapOf("driver" to NAME)

    override fun close() {
        closed = true
    }

    private fun open() = check(!closed) { "The memory storage is closed." }

    private inline fun <T> read(block: () -> T): T {
        open()
        return database.lock.withLock(block)
    }

    /**
     * Opens databases kept in memory by path, so a store opened again on a root finds what an earlier one committed, as
     * on a disk; [faults] is a test's hook on commits.
     */
    class Factory(private val faults: StorageFaults? = null) : LogStorageFactory {
        private val databases = HashMap<String, MemoryDatabase>()

        override val name: String get() = NAME

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val stored = synchronized(databases) { databases.getOrPut(database.path) { MemoryDatabase() } }
            stored.writeLock.withLock {
                if (stored.userVersion == 0) {
                    if (readOnly) throw FileNotFoundException("${database.path} has not been created yet.")
                    val creation = MemoryCommit(stored, faults = null)
                    creation.stage(init())
                    creation.applyAll()
                    stored.userVersion = LogSchema.USER_VERSION
                }
            }
            val mode = when {
                stored.userVersion > LogSchema.USER_VERSION -> StorageMode.NEWER_FORMAT
                readOnly -> StorageMode.LOCKED
                else -> StorageMode.WRITER
            }
            return MemoryLogStorage(stored, mode, faults)
        }

        /** The database kept for [database], if one was opened. */
        fun database(database: File): MemoryDatabase? = synchronized(databases) { databases[database.path] }

        override fun syncDirectory(dir: File) = Unit
    }

    companion object {
        const val NAME = "memory"
    }
}

private fun lastSeqOf(database: MemoryDatabase, log: Long): Long {
    val last = database.records.floorKey(LogSchema.recordId(log, LogSchema.MAX_SEQ)) ?: return -1
    return if (LogSchema.logOf(last) == log) LogSchema.seqOf(last) else -1
}

/**
 * One commit on a [MemoryDatabase]: [stage] checks each batch against the tables and what was staged before it and
 * calls the test hooks, holding only the write lock; [applyAll] then makes every change at once under the lock, so a
 * failure anywhere leaves nothing and no reader sees half of it.
 */
private class MemoryCommit(
    private val database: MemoryDatabase,
    private val faults: StorageFaults?,
) {
    private val changes = ArrayList<() -> Unit>()
    private val next = HashMap<Long, Long>()
    private val newLogs = HashMap<Long, LogRow>()
    private var written = 0

    fun stage(batch: CommitBatch) {
        batch.newLogs.forEach { row ->
            val taken = database.lock.withLock {
                row.log in database.logs || row.thread != null && database.logs.values.any { it.thread == row.thread }
            }
            check(!taken && row.log !in newLogs) { "Log ${row.log} or its thread exists." }
            newLogs[row.log] = row
            change("logs") {
                database.logs[row.log] = row
                database.lastLogId = maxOf(database.lastLogId, row.log)
            }
        }
        batch.blobs.forEach { blob ->
            val bytes = blob.bytes.copyOf()
            change("blobs") {
                database.blobs.putIfAbsent(blob.sha256, bytes)
                database.blobRefs.getOrPut(blob.log) { LinkedHashSet() } += blob.sha256
            }
        }
        batch.rows.forEach(::stageRow)
        stageRest(batch)
    }

    private fun stageRow(row: RecordRow) {
        val expected = next.getOrPut(row.log) {
            database.lock.withLock {
                val existing = database.logs[row.log] ?: newLogs[row.log]
                check(existing != null && !existing.deleting) { "Log ${row.log} is not there or being deleted; it takes no records." }
                lastSeqOf(database, row.log) + 1
            }
        }
        check(row.seq == expected) { "Log ${row.log} would get seq ${row.seq} where $expected is next." }
        next[row.log] = expected + 1
        change("records") { database.records[LogSchema.recordId(row.log, row.seq)] = row }
    }

    private fun stageRest(batch: CommitBatch) {
        val replaced = (
            batch.dropSnapshots + batch.snapshots.map { SnapshotKey(it.log, it.projection) }.filter { it !in batch.incrementalSnapshots }
            ).distinct()
        if (replaced.isNotEmpty()) changes += { replaced.forEach { database.snapshots.remove(it) } }
        batch.dropSnapshotParts.groupBy { SnapshotKey(it.log, it.projection) }.forEach { (key, parts) ->
            val dropIds = parts.mapTo(HashSet()) { it.part }
            changes += {
                val existing = database.snapshots[key]
                if (existing != null) {
                    val kept = existing.filter { it.part !in dropIds }
                    if (kept.isEmpty()) database.snapshots.remove(key) else database.snapshots[key] = kept
                }
            }
        }
        batch.snapshots.groupBy { SnapshotKey(it.log, it.projection) }.forEach { (key, parts) ->
            change("snapshots") {
                if (key in batch.incrementalSnapshots) {
                    val merged = TreeMap<Int, SnapshotRow>()
                    database.snapshots[key]?.forEach { merged[it.part] = it }
                    parts.forEach { merged[it.part] = it }
                    database.snapshots[key] = merged.values.toList()
                } else {
                    database.snapshots[key] = parts
                }
            }
        }
        batch.indexes.forEach { row -> change("indexes") { database.indexes[row.name to row.log] = row } }
        batch.deletions.forEach { log ->
            change("logs") {
                database.logs[log]?.let { row -> database.logs[log] = row.copy(thread = null, deleting = true) }
                database.indexes.keys.removeAll { it.second == log }
            }
        }
        batch.meta.forEach { (key, value) ->
            change("meta") { if (value == null) database.meta.remove(key) else database.meta[key] = value }
        }
    }

    private fun change(table: String, block: () -> Unit) {
        faults?.beforeWrite(table, written)
        changes += block
        written++
    }

    /** Applies every staged change at once. */
    fun applyAll() = database.lock.withLock { changes.forEach { it() } }
}
