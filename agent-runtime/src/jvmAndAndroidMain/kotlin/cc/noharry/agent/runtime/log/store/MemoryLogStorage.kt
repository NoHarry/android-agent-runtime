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
internal class MemoryBlobObject(
    val sha256: String,
    val bytes: ByteArray,
    val generation: Long,
    val storageFormat: Int,
    val created: Long,
)

internal data class MemoryBlobGcEntry(
    val sha256: String,
    val generation: Long,
    val queuedAt: Long,
)

internal class MemoryDatabase {
    val lock = ReentrantLock()
    val writeLock = ReentrantLock()
    val logs = TreeMap<Long, LogRow>()
    var lastLogId = -1L
    val records = TreeMap<Long, RecordRow>()
    val blobObjects = HashMap<String, MemoryBlobObject>()
    val blobRefs = HashMap<Long, LinkedHashSet<String>>()
    val blobGc = LinkedHashSet<MemoryBlobGcEntry>()
    val activeBlobPins = HashMap<BlobPinKey, Int>()
    var blobGeneration = 0L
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
        requireWriter()
        database.writeLock.withLock {
            val commit = MemoryCommit(database, faults)
            block { batch -> commit.stage(batch) }
            commit.applyAll()
        }
    }

    private fun requireWriter() {
        if (mode == StorageMode.NEEDS_MIGRATION) {
            error("This log store uses legacy schema v1 and requires offline migration to v${LogSchema.USER_VERSION}.")
        }
        check(mode == StorageMode.WRITER) { "This storage only reads ($mode)." }
    }

    override fun logs(): List<LogRow> = read { database.logs.values.toList() }

    override fun logRow(log: Long): LogRow? = read { database.logs[log] }

    /** What each live thread's log holds in memory, its rows' text and its blobs' bytes, and when it last appended. */
    fun usage(): List<MemoryLogUsage> = read {
        database.logs.values.filter { it.thread != null && !it.deleting }.map { row ->
            val records = database.records.subMap(LogSchema.recordId(row.log, 0), true, LogSchema.recordId(row.log, LogSchema.MAX_SEQ), true).values
            val text = records.sumOf { it.data.length.toLong() * 2 }
            val blobs = database.blobRefs[row.log].orEmpty().sumOf { database.blobObjects[it]?.bytes?.size?.toLong() ?: 0 }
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

    override fun blob(log: Long, sha256: String): ByteArray? {
        open()
        if (mode == StorageMode.NEEDS_MIGRATION) {
            error("This log store uses legacy schema v1 and requires offline migration to v${LogSchema.USER_VERSION}.")
        }
        if (!LogSchema.isSha256(sha256)) return null
        val snapshot = read {
            if (database.blobRefs[log]?.contains(sha256) != true) return@read null
            val obj = database.blobObjects[sha256]
                ?: throw StorageCorruptException("The blob $sha256 of log $log is missing its blob_objects entry.")
            if (obj.storageFormat != LogSchema.BLOB_STORAGE_FORMAT_RAW) {
                throw StorageCorruptException("Unsupported blob storage_format ${obj.storageFormat} for $sha256.")
            }
            val key = BlobPinKey(sha256, obj.generation)
            database.activeBlobPins[key] = database.activeBlobPins.getOrDefault(key, 0) + 1
            key to obj.bytes.copyOf()
        } ?: return null
        val (key, bytes) = snapshot
        try {
            val actual = LogSchema.sha256Hex(bytes)
            if (actual != sha256) {
                throw StorageCorruptException("The CAS blob $sha256 (generation ${key.generation}) of log $log is corrupt.")
            }
            return bytes
        } finally {
            database.lock.withLock {
                val left = (database.activeBlobPins[key] ?: 0) - 1
                if (left <= 0) database.activeBlobPins.remove(key) else database.activeBlobPins[key] = left
            }
        }
    }

    /** Acquires an active read pin in memory (used by tests to verify GC pin protection). */
    fun pinBlob(sha256: String, generation: Long) = database.lock.withLock {
        val key = BlobPinKey(sha256, generation)
        database.activeBlobPins[key] = database.activeBlobPins.getOrDefault(key, 0) + 1
    }

    /** Releases a previously acquired active read pin in memory. */
    fun unpinBlob(sha256: String, generation: Long) = database.lock.withLock {
        val key = BlobPinKey(sha256, generation)
        val left = (database.activeBlobPins[key] ?: 0) - 1
        if (left <= 0) database.activeBlobPins.remove(key) else database.activeBlobPins[key] = left
    }

    override fun blobHashes(log: Long): List<String> = read { database.blobRefs[log].orEmpty().sorted() }

    override fun snapshots(log: Long): List<SnapshotRow> = read { database.snapshots.filterKeys { it.log == log }.values.flatten() }

    override fun index(name: String): List<IndexRow> = read { database.indexes.values.filter { it.name == name } }

    override fun purge(log: Long, maxRows: Int): Boolean {
        open()
        requireWriter()
        require(maxRows > 0) { "A purge removes at least one row." }
        return database.writeLock.withLock {
            database.lock.withLock {
                val row = database.logs[log]
                check(row == null || row.deleting) { "Log $log is not marked deleting." }
                val range = database.records.subMap(LogSchema.recordId(log, 0), true, LogSchema.recordId(log, LogSchema.MAX_SEQ), true)
                range.keys.take(maxRows).forEach(database.records::remove)
                if (range.isNotEmpty()) return@withLock false
                database.snapshots.keys.removeAll { it.log == log }
                val now = System.currentTimeMillis()
                val held = database.blobRefs.remove(log).orEmpty()
                held.filter { sha -> database.blobRefs.values.none { sha in it } }.forEach { sha ->
                    database.blobObjects[sha]?.let { obj -> database.blobGc += MemoryBlobGcEntry(sha, obj.generation, now) }
                }
                database.indexes.keys.removeAll { it.second == log }
                database.logs.remove(log)
                true
            }
        }
    }

    override fun maintain(task: Maintenance): MaintenanceResult {
        open()
        if (task is Maintenance.GcBlobs) {
            requireWriter()
            return database.writeLock.withLock { database.lock.withLock { gcBlobsLocked() } }
        }
        return MaintenanceResult()
    }

    private fun gcBlobsLocked(): MaintenanceResult {
        var deferred = 0L
        val iterator = database.blobGc.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val hasRef = database.blobRefs.values.any { entry.sha256 in it }
            val current = database.blobObjects[entry.sha256]
            if (hasRef || (current != null && current.generation != entry.generation)) {
                iterator.remove()
                continue
            }
            if (database.activeBlobPins.getOrDefault(BlobPinKey(entry.sha256, entry.generation), 0) > 0) {
                deferred++
                continue
            }
            if (current != null && current.generation == entry.generation) database.blobObjects.remove(entry.sha256)
            iterator.remove()
        }
        return MaintenanceResult(pages = deferred)
    }

    override fun byteStats(): StorageByteStats = read {
        val sqlBytes = database.records.values.sumOf { it.data.length.toLong() } +
            database.snapshots.values.sumOf { rows -> rows.sumOf { it.state.size.toLong() } } +
            database.indexes.values.sumOf { it.state.size.toLong() }
        val blobBytes = database.blobObjects.values.sumOf { it.bytes.size.toLong() }
        StorageByteStats(sqliteBytes = sqlBytes, casBlobBytes = blobBytes)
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
                stored.userVersion == LogSchema.LEGACY_USER_VERSION -> StorageMode.NEEDS_MIGRATION
                stored.userVersion < LogSchema.USER_VERSION -> error("${database.path} has schema ${stored.userVersion}, which no migration knows.")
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
    private val stagedBlobs = HashSet<String>()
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
        batch.blobs.forEach(::stageBlob)
        batch.rows.forEach(::stageRow)
        stageRest(batch)
    }

    private fun stageBlob(blob: BlobPut) {
        val actual = LogSchema.sha256Hex(blob.bytes)
        require(actual == blob.sha256) { "Blob SHA-256 mismatch: expected ${blob.sha256}, got $actual." }
        val bytes = blob.bytes.copyOf()
        val now = System.currentTimeMillis()
        val needsObject = blob.sha256 !in stagedBlobs && database.lock.withLock {
            blob.sha256 !in database.blobObjects || database.blobGc.any { it.sha256 == blob.sha256 }
        }
        if (needsObject) {
            stagedBlobs += blob.sha256
            change("blob_objects") {
                val base = maxOf(
                    database.blobGeneration,
                    database.meta[LogSchema.META_BLOB_GENERATION]?.toLongOrNull() ?: 0L,
                    database.blobObjects.values.maxOfOrNull { it.generation } ?: 0L,
                    database.blobGc.maxOfOrNull { it.generation } ?: 0L,
                )
                val gen = base + 1L
                database.blobGeneration = gen
                database.meta[LogSchema.META_BLOB_GENERATION] = gen.toString()
                database.blobObjects[blob.sha256] = MemoryBlobObject(
                    blob.sha256, bytes, gen, LogSchema.BLOB_STORAGE_FORMAT_RAW, now,
                )
                database.blobGc.removeAll { it.sha256 == blob.sha256 }
            }
        }
        change("blob_refs") {
            database.blobRefs.getOrPut(blob.log) { LinkedHashSet() } += blob.sha256
        }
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
