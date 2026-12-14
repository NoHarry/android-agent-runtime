package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.spi.InternalAgentRuntimeApi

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
) : LogStorage {
    /** Runs [block] on a reading session. */
    protected abstract fun <T> reading(block: (SqlSession) -> T): T

    /** Runs [block] on the writing session; throws when this storage only reads. */
    protected abstract fun <T> writing(block: (SqlSession) -> T): T

    override fun commit(batch: CommitBatch) {
        check(mode == StorageMode.WRITER) { "This storage only reads ($mode)." }
        // A FULL batch with nothing to write still commits its sync token (K1); only a NORMAL one is skipped.
        if (batch.isEmpty && !batch.syncFull) return
        writing { session -> SqlCommit.commit(session, batch, faults) }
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
     * The blob's parts, a few a query, each query asking for the log's reference in the same statement, so a purge
     * between two queries reads as "not held", never as parts missing. Parts that do not join while the reference is
     * still there are corruption.
     */
    override fun blob(log: Long, sha256: String): ByteArray? {
        if (!LogSchema.isSha256(sha256)) return null
        val parts = ArrayList<Pair<Int, ByteArray>>()
        while (true) {
            val from = parts.size
            val page = reading { session ->
                val sql = "SELECT part, bytes FROM blobs WHERE sha256 = X'$sha256' AND part BETWEEN $from AND " +
                    "${from + LogSchema.BLOB_PARTS_PER_QUERY - 1} AND EXISTS (SELECT 1 FROM blob_refs WHERE log = $log AND " +
                    "sha256 = X'$sha256') ORDER BY part"
                session.query(sql) { rows -> buildList { while (rows.next()) add(rows.long(0).toInt() to (rows.bytes(1) ?: ByteArray(0))) } }
            }
            parts += page
            if (page.size < LogSchema.BLOB_PARTS_PER_QUERY) break
        }
        if (parts.isEmpty()) return null
        LogSchema.join(parts)?.let { return it }
        val held = reading { session -> session.long("SELECT 1 FROM blob_refs WHERE log = $log AND sha256 = X'$sha256'") != null }
        if (!held) return null
        throw StorageCorruptException("The blob $sha256 of log $log has parts missing.")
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
        check(mode == StorageMode.WRITER) { "This storage only reads ($mode)." }
        writing { session -> SqlCommit.transaction(session, faults, block) }
    }

    override fun purge(log: Long, maxRows: Int): Boolean {
        check(mode == StorageMode.WRITER) { "This storage only reads ($mode)." }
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
        session.execute(
            "DELETE FROM blobs WHERE sha256 IN (SELECT sha256 FROM blob_refs WHERE log = $log) AND NOT EXISTS " +
                "(SELECT 1 FROM blob_refs r WHERE r.sha256 = blobs.sha256 AND r.log <> $log)",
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
        is Maintenance.Checkpoint -> writing { session ->
            val mode = if (task.truncate) "TRUNCATE" else "PASSIVE"
            session.query("PRAGMA wal_checkpoint($mode)") { rows ->
                if (!rows.next()) MaintenanceResult() else MaintenanceResult(pages = maxOf(0, rows.long(1) - rows.long(2)))
            }
        }
        is Maintenance.IncrementalVacuum -> writing { session ->
            session.execute("PRAGMA incremental_vacuum(${task.pages})")
            MaintenanceResult(pages = session.long("PRAGMA freelist_count") ?: 0)
        }
    }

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
