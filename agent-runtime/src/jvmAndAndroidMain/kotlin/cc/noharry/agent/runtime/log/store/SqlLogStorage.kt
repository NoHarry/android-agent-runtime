package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.spi.InternalAgentRuntimeApi
import java.io.File

/**
 * A [LogStorage] over SQL, the same for every SQLite driver (`docs/design/log-as-source-detail.md` 1.3, 1.7, 1.8): the
 * driver hands it a writing session (one connection, the writer thread's) and reading sessions. Every read query is a
 * read transaction of its own, so a long fold never holds an old view of the database that keeps a checkpoint from
 * finishing.
 */
@InternalAgentRuntimeApi
abstract class SqlLogStorage(
    final override val mode: StorageMode,
    private val faults: StorageFaults?,
    internal val casBlobStore: CasBlobStore? = null,
    private val databaseFile: File? = null,
) : LogStorage {
    /** Runs [block] on a reading session. */
    protected abstract fun <T> reading(block: (SqlSession) -> T): T

    /** Runs [block] on the writing session; throws when this storage only reads. */
    protected abstract fun <T> writing(block: (SqlSession) -> T): T

    private fun requireWriter() {
        if (mode == StorageMode.NEEDS_MIGRATION) {
            error("This log store uses legacy schema v1 and requires offline migration to v${LogSchema.USER_VERSION}.")
        }
        check(mode == StorageMode.WRITER) { "This storage only reads ($mode)." }
    }

    override fun commit(batch: CommitBatch) {
        requireWriter()
        // A FULL batch with nothing to write still commits its sync token (K1); only a NORMAL one is skipped.
        if (batch.isEmpty && !batch.syncFull) return
        writing { session -> SqlCommit.commit(session, batch, faults, casBlobStore) }
    }

    override fun logs(): List<LogRow> = reading { session ->
        session.query("SELECT log, thread, created, deleting FROM logs ORDER BY log") { rows ->
            buildList { while (rows.next()) add(rows.logRow()) }
        }
    }

    override fun logRow(log: Long): LogRow? = reading { session ->
        session.query("SELECT log, thread, created, deleting FROM logs WHERE log = $log") { rows ->
            if (rows.next()) rows.logRow() else null
        }
    }

    private fun SqlRows.logRow() = LogRow(long(0), string(1), long(2), long(3) != 0L)

    override fun lastLogId(): Long = reading { session ->
        val counted = session.long("SELECT 1 FROM sqlite_master WHERE name = 'sqlite_sequence'") != null
        val sequence = if (counted) session.long("SELECT seq FROM sqlite_sequence WHERE name = 'logs'") ?: -1 else -1
        val floor = session.text("SELECT value FROM meta WHERE key = ?", listOf(LogSchema.META_LOG_ID_FLOOR))?.toLongOrNull() ?: -1
        maxOf(sequence, floor, session.long("SELECT max(log) FROM logs") ?: -1)
    }

    override fun lastSeq(log: Long): Long = reading { session -> SqlCommit.lastSeq(session, log) }

    override fun records(log: Long, from: Long, to: Long): RowCursor = PagedCursor(log, from, to)

    override fun blobHashes(log: Long): List<String> = reading { session ->
        session.query("SELECT lower(hex(sha256)) FROM blob_refs WHERE log = $log ORDER BY sha256") { rows ->
            buildList { while (rows.next()) add(checkNotNull(rows.string(0))) }
        }
    }

    /**
     * Strict per-thread isolated CAS read: queries `blob_refs` + `blob_objects` for `(log, sha256)` first, acquires an
     * active read pin on `(sha256, generation)`, reads the CAS file and verifies exact byte length & SHA-256. Never
     * falls back to raw CAS lookup across threads; missing or tampered referenced files throw [StorageCorruptException].
     */
    override fun blob(log: Long, sha256: String): ByteArray? {
        if (mode == StorageMode.NEEDS_MIGRATION) {
            error("This log store uses legacy schema v1 and requires offline migration to v${LogSchema.USER_VERSION}.")
        }
        if (!LogSchema.isSha256(sha256)) return null
        val meta = readBlobRef(log, sha256) ?: return null
        if (meta.storageFormat != LogSchema.BLOB_STORAGE_FORMAT_RAW) {
            throw StorageCorruptException("Unsupported blob storage_format ${meta.storageFormat} for $sha256 of log $log.")
        }
        val cas = casBlobStore
            ?: throw StorageCorruptException("CAS blob store is unavailable for blob $sha256 of log $log.")
        return cas.withReadPin(sha256, meta.generation) {
            when (val result = cas.readVerified(sha256, meta.bytes)) {
                is CasReadResult.Ok -> result.bytes
                is CasReadResult.Missing -> {
                    if (!isBlobRefHeld(log, sha256)) return@withReadPin null
                    throw StorageCorruptException("The CAS blob $sha256 (generation ${meta.generation}) of log $log is missing.")
                }
                is CasReadResult.Corrupt -> {
                    throw StorageCorruptException("The CAS blob $sha256 (generation ${meta.generation}) of log $log is corrupt: ${result.reason}.")
                }
            }
        }
    }

    private fun readBlobRef(log: Long, sha256: String): BlobObjectMeta? = reading { session ->
        val sql = "SELECT o.bytes, o.generation, o.storage_format " +
            "FROM blob_refs r LEFT JOIN blob_objects o ON o.sha256 = r.sha256 " +
            "WHERE r.log = $log AND r.sha256 = X'$sha256'"
        session.query(sql) { rows ->
            if (!rows.next()) return@query null
            if (rows.isNull(0) || rows.isNull(1) || rows.isNull(2)) {
                throw StorageCorruptException("The blob $sha256 of log $log is missing its blob_objects entry.")
            }
            BlobObjectMeta(rows.long(0), rows.long(1), rows.long(2).toInt())
        }
    }

    private fun isBlobRefHeld(log: Long, sha256: String): Boolean = reading { session ->
        session.long("SELECT 1 FROM blob_refs WHERE log = $log AND sha256 = X'$sha256'") != null
    }

    override fun snapshots(log: Long): List<SnapshotRow> = reading { session ->
        val sql = "SELECT projection, part, version, seq, from_seq, state FROM snapshots WHERE log = $log ORDER BY projection, part"
        session.query(sql) { rows ->
            buildList {
                while (rows.next()) {
                    add(SnapshotRow(log, rows.string(0).orEmpty(), rows.long(1).toInt(), rows.long(2).toInt(), rows.long(3), rows.long(4), rows.bytes(5) ?: ByteArray(0)))
                }
            }
        }
    }

    override fun index(name: String): List<IndexRow> = reading { session ->
        session.query("SELECT log, seq, state FROM indexes WHERE name = ? ORDER BY log", listOf(name)) { rows ->
            buildList { while (rows.next()) add(IndexRow(name, rows.long(0), rows.long(1), rows.bytes(2) ?: ByteArray(0))) }
        }
    }

    override fun meta(key: String): String? = reading { session -> session.text("SELECT value FROM meta WHERE key = ?", listOf(key)) }

    override fun metaEntries(): Map<String, String> = reading { session ->
        session.query("SELECT key, value FROM meta ORDER BY key") { rows ->
            buildMap { while (rows.next()) put(rows.string(0).orEmpty(), rows.string(1).orEmpty()) }
        }
    }

    override fun transaction(block: (write: (CommitBatch) -> Unit) -> Unit) {
        requireWriter()
        writing { session -> SqlCommit.transaction(session, faults, casBlobStore, block) }
    }

    override fun purge(log: Long, maxRows: Int): Boolean {
        requireWriter()
        require(maxRows > 0) { "A purge removes at least one row." }
        return writing { session ->
            try {
                session.begin()
                val done = purgeIn(session, log, maxRows)
                session.commit()
                done
            } catch (failure: Throwable) {
                runCatching { session.rollback() }
                throw failure
            }
        }
    }

    private fun purgeIn(session: SqlSession, log: Long, maxRows: Int): Boolean {
        val deleting = session.long("SELECT deleting FROM logs WHERE log = $log")
        check(deleting == null || deleting == 1L) { "Log $log is not marked deleting." }
        val range = LogSchema.idRange(log)
        val bound = session.long(
            "SELECT id FROM records WHERE id BETWEEN ${range.first} AND ${range.last} ORDER BY id LIMIT 1 OFFSET ${maxRows - 1}",
        )
        if (bound != null && bound < range.last) {
            session.execute("DELETE FROM records WHERE id BETWEEN ${range.first} AND $bound")
            if (session.long("SELECT 1 FROM records WHERE id BETWEEN ${bound + 1} AND ${range.last} LIMIT 1") != null) return false
        }
        session.execute("DELETE FROM records WHERE id BETWEEN ${range.first} AND ${range.last}")
        session.execute("DELETE FROM snapshots WHERE log = $log")
        val now = System.currentTimeMillis()
        session.execute(
            "INSERT OR IGNORE INTO blob_gc (sha256, generation, queued_at) " +
                "SELECT o.sha256, o.generation, $now FROM blob_refs r " +
                "JOIN blob_objects o ON o.sha256 = r.sha256 " +
                "WHERE r.log = $log AND NOT EXISTS (" +
                "SELECT 1 FROM blob_refs other WHERE other.sha256 = r.sha256 AND other.log <> $log" +
                ")",
        )
        session.execute("DELETE FROM blob_refs WHERE log = $log")
        session.execute("DELETE FROM indexes WHERE log = $log")
        session.execute("DELETE FROM logs WHERE log = $log")
        return true
    }

    override fun maintain(task: Maintenance): MaintenanceResult = when (task) {
        is Maintenance.QuickCheck -> reading { session ->
            val lines = session.texts("PRAGMA quick_check")
            MaintenanceResult(problems = if (lines == listOf("ok")) emptyList() else lines)
        }
        is Maintenance.Checkpoint -> {
            requireWriter()
            writing { session ->
                val mode = if (task.truncate) "TRUNCATE" else "PASSIVE"
                session.query("PRAGMA wal_checkpoint($mode)") { rows ->
                    if (!rows.next()) MaintenanceResult() else MaintenanceResult(pages = maxOf(0, rows.long(1) - rows.long(2)))
                }
            }
        }
        is Maintenance.IncrementalVacuum -> {
            requireWriter()
            writing { session ->
                session.execute("PRAGMA incremental_vacuum(${task.pages})")
                MaintenanceResult(pages = session.long("PRAGMA freelist_count") ?: 0)
            }
        }
        is Maintenance.GcBlobs -> {
            requireWriter()
            writing { session -> gcBlobs(session, task.sweepOrphans) }
        }
    }

    override fun byteStats(): StorageByteStats = StorageByteStats(
        sqliteBytes = databaseFile?.let(CasBlobStore::sqliteFilesBytes) ?: 0L,
        casBlobBytes = casBlobStore?.totalBlobBytes() ?: 0L,
    )

    private fun gcBlobs(session: SqlSession, sweepOrphans: Boolean): MaintenanceResult {
        val cas = casBlobStore ?: return MaintenanceResult()
        val candidates = readGcCandidates(session)
        var deferred = 0L
        val dirsToSync = LinkedHashSet<File>()
        val removeGcOnly = ArrayList<GcCandidate>()
        val removeObjectAndGc = ArrayList<GcCandidate>()
        for (entry in candidates) {
            if (isReferencedOrSuperseded(session, entry)) {
                removeGcOnly += entry
                continue
            }
            when (val outcome = cas.unlinkIfUnpinned(entry.sha256, entry.generation)) {
                is CasUnlinkOutcome.Pinned -> deferred++
                is CasUnlinkOutcome.AlreadyGone -> removeObjectAndGc += entry
                is CasUnlinkOutcome.Deleted -> {
                    dirsToSync += outcome.shardDir
                    removeObjectAndGc += entry
                }
            }
        }
        dirsToSync.forEach(cas::syncDir)
        if (removeGcOnly.isNotEmpty() || removeObjectAndGc.isNotEmpty()) {
            commitGcDeletes(session, removeGcOnly, removeObjectAndGc)
        }
        if (sweepOrphans) sweepOrphanFiles(session, cas)
        return MaintenanceResult(pages = deferred)
    }

    private fun readGcCandidates(session: SqlSession): List<GcCandidate> =
        session.query("SELECT lower(hex(sha256)), generation FROM blob_gc ORDER BY queued_at, sha256, generation") { rows ->
            buildList { while (rows.next()) add(GcCandidate(checkNotNull(rows.string(0)), rows.long(1))) }
        }

    private fun isReferencedOrSuperseded(session: SqlSession, entry: GcCandidate): Boolean {
        if (session.long("SELECT 1 FROM blob_refs WHERE sha256 = X'${entry.sha256}' LIMIT 1") != null) return true
        val currentGen = session.long("SELECT generation FROM blob_objects WHERE sha256 = X'${entry.sha256}'")
        return currentGen != null && currentGen != entry.generation
    }

    private fun commitGcDeletes(session: SqlSession, gcOnly: List<GcCandidate>, objectAndGc: List<GcCandidate>) {
        try {
            session.begin()
            session.withStatement("DELETE FROM blob_gc WHERE sha256 = ? AND generation = ?") { deleteGc ->
                session.withStatement("DELETE FROM blob_objects WHERE sha256 = ? AND generation = ?") { deleteObj ->
                    gcOnly.forEach { entry ->
                        val sha = LogSchema.shaBytes(entry.sha256)
                        deleteGc.bind(1, sha); deleteGc.bind(2, entry.generation); deleteGc.execute()
                    }
                    objectAndGc.forEach { entry ->
                        val sha = LogSchema.shaBytes(entry.sha256)
                        deleteObj.bind(1, sha); deleteObj.bind(2, entry.generation); deleteObj.execute()
                        deleteGc.bind(1, sha); deleteGc.bind(2, entry.generation); deleteGc.execute()
                    }
                }
            }
            session.commit()
        } catch (failure: Throwable) {
            runCatching { session.rollback() }
            throw failure
        }
    }

    private fun sweepOrphanFiles(session: SqlSession, cas: CasBlobStore) {
        cas.cleanTempFiles()
        val dirsToSync = LinkedHashSet<File>()
        cas.listBlobShas().forEach { sha ->
            if (cas.isAnyGenerationPinned(sha)) return@forEach
            val tracked = session.long("SELECT 1 FROM blob_objects WHERE sha256 = X'$sha' LIMIT 1") != null ||
                session.long("SELECT 1 FROM blob_refs WHERE sha256 = X'$sha' LIMIT 1") != null
            if (!tracked) cas.unlinkOrphanIfUnpinned(sha)?.let { dirsToSync += it }
        }
        dirsToSync.forEach(cas::syncDir)
    }

    private class BlobObjectMeta(val bytes: Long, val generation: Long, val storageFormat: Int)

    private class GcCandidate(val sha256: String, val generation: Long)

    /** Reads [RowCursor.PAGE] rows a query, each query in a reading session of its own. */
    private inner class PagedCursor(private val log: Long, from: Long, private val to: Long) : RowCursor {
        private var next = maxOf(0, from)
        private var page: ArrayDeque<RecordRow> = ArrayDeque()
        private var done = to < next

        override fun next(): RecordRow? {
            if (page.isEmpty() && !done) fetch()
            return page.removeFirstOrNull()
        }

        private fun fetch() {
            val first = LogSchema.recordId(log, next)
            val last = LogSchema.recordId(log, minOf(to, LogSchema.MAX_SEQ))
            val sql = "SELECT id, t, type, span, turn, cause, ign, data FROM records WHERE id BETWEEN $first AND $last " +
                "ORDER BY id LIMIT ${RowCursor.PAGE}"
            val rows = reading { session -> session.query(sql) { rows -> readRows(rows) } }
            page = ArrayDeque(rows)
            val full = rows.size == RowCursor.PAGE || rows.sumOf { it.data.length.toLong() } >= LogSchema.PAGE_READ_BYTES
            if (!full) done = true
            rows.lastOrNull()?.let { next = it.seq + 1 }
            if (next > to) done = true
        }

        /** The query's rows, stopping early once [LogSchema.PAGE_READ_BYTES] of payload are read. */
        private fun readRows(rows: SqlRows): List<RecordRow> = buildList {
            var bytes = 0L
            while (bytes < LogSchema.PAGE_READ_BYTES && rows.next()) {
                val id = rows.long(0)
                val row = RecordRow(
                    LogSchema.logOf(id), LogSchema.seqOf(id), rows.long(1), rows.string(2).orEmpty(), rows.string(3),
                    rows.string(4), rows.string(5), rows.long(6) != 0L, rows.string(7).orEmpty(),
                )
                add(row)
                bytes += row.data.length
            }
        }
    }
}
