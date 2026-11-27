package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.spi.InternalAgentRuntimeApi
import java.util.concurrent.atomic.AtomicLong

/**
 * What a transaction of the log store writes, the same on every SQL driver (`docs/design/log-as-source-detail.md` 1.7):
 * the checked `synchronous` level, then the batch in its order, then `COMMIT`. A failure anywhere rolls back before it
 * propagates.
 */
@InternalAgentRuntimeApi
object SqlCommit {
    private const val META_WAL_SYNC = "wal_sync"
    private val walSyncCounter = AtomicLong(0L)

    /** Commits [batch] on [session] in one transaction (steps 1 to 6 of 1.7; NORMAL sync only when [CommitBatch.syncFull] is false, D12). */
    fun commit(session: SqlSession, batch: CommitBatch, faults: StorageFaults?) {
        if (!batch.syncFull && !batch.syncWal) {
            commitNormal(session, batch, faults)
            return
        }
        try {
            beginFull(session)
            write(session, batch, faults)
            // Every FULL commit without record rows writes the token: its other writes (a meta, index or snapshot row
            // rewritten as it was, or nothing at all) may leave every page as it was, and a commit without a WAL frame
            // syncs nothing, so the writer would count a sync that did not happen (K1). With rows it writes frames.
            val needsWalFrame = batch.syncWal || (batch.newLogs.isEmpty() && batch.rows.isEmpty())
            if (needsWalFrame) {
                // Write a unique meta token under synchronous=FULL so SQLite dirties the meta page, appends >=1 WAL
                // frame, and runs a real FULL fsync covering all prior NORMAL-committed frames before durableSeq moves.
                val token = "${System.nanoTime()}-${walSyncCounter.incrementAndGet()}"
                session.withStatement("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)") {
                    it.run(META_WAL_SYNC, token)
                }
            }
            session.commit()
        } catch (failure: Throwable) {
            runCatching { session.rollback() }
            throw failure
        }
    }

    /**
     * Process-kill-durable commit (`PRAGMA synchronous = NORMAL`) reserved solely for empty-thread `startThread`
     * record 0 commits (D12). Always restores `PRAGMA synchronous = FULL` immediately afterwards so every other
     * transaction and maintenance operation runs with full power-loss durability.
     */
    private fun commitNormal(session: SqlSession, batch: CommitBatch, faults: StorageFaults?) {
        session.execute("PRAGMA synchronous = NORMAL")
        try {
            session.begin()
            val level = session.long("PRAGMA synchronous")
            check(level == LogSchema.SYNCHRONOUS_NORMAL.toLong() || level == LogSchema.SYNCHRONOUS_FULL.toLong()) {
                "PRAGMA synchronous is $level on the writing connection, below NORMAL."
            }
            write(session, batch, faults)
            session.commit()
        } catch (failure: Throwable) {
            runCatching { session.rollback() }
            throw failure
        } finally {
            runCatching { session.execute("PRAGMA synchronous = FULL") }
        }
    }

    /** A transaction [block] writes in parts ([LogStorage.transaction]): each batch it passes goes in as [write] puts it. */
    fun transaction(session: SqlSession, faults: StorageFaults?, block: (write: (CommitBatch) -> Unit) -> Unit) {
        try {
            beginFull(session)
            block { batch -> write(session, batch, faults) }
            session.commit()
        } catch (failure: Throwable) {
            runCatching { session.rollback() }
            throw failure
        }
    }

    /**
     * Step 1: `BEGIN IMMEDIATE`, then `synchronous` read on the transaction's own connection. Any value but FULL rolls
     * back, sets it again outside the transaction (the level cannot change inside one) and retries once.
     */
    private fun beginFull(session: SqlSession) {
        session.begin()
        if (session.long("PRAGMA synchronous") == LogSchema.SYNCHRONOUS_FULL.toLong()) return
        session.rollback()
        session.execute("PRAGMA synchronous = FULL")
        session.begin()
        val level = session.long("PRAGMA synchronous")
        check(level == LogSchema.SYNCHRONOUS_FULL.toLong()) { "PRAGMA synchronous is $level on the writing connection, not FULL." }
    }

    /** Steps 2 to 5, inside a transaction. */
    fun write(session: SqlSession, batch: CommitBatch, faults: StorageFaults?) {
        val counter = Counter(faults)
        insertLogs(session, batch.newLogs, counter)
        insertBlobs(session, batch.blobs, counter)
        insertRows(session, batch.rows, counter)
        replaceSnapshots(session, batch, counter)
        if (batch.indexes.isNotEmpty()) {
            session.withStatement("INSERT OR REPLACE INTO indexes (name, log, seq, state) VALUES (?, ?, ?, ?)") { insert ->
                batch.indexes.forEach { row -> counter.write("indexes") { insert.run(row.name, row.log, row.seq, row.state) } }
            }
        }
        batch.deletions.forEach { log ->
            counter.write("logs") { session.execute("UPDATE logs SET deleting = 1, thread = NULL WHERE log = $log") }
            session.execute("DELETE FROM indexes WHERE log = $log")
        }
        batch.meta.forEach { (key, value) ->
            counter.write("meta") {
                if (value == null) {
                    session.withStatement("DELETE FROM meta WHERE key = ?") { it.run(key) }
                } else {
                    session.withStatement("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)") { it.run(key, value) }
                }
            }
        }
    }

    private fun insertLogs(session: SqlSession, logs: List<LogRow>, counter: Counter) {
        if (logs.isEmpty()) return
        session.withStatement("INSERT INTO logs (log, thread, created, deleting) VALUES (?, ?, ?, 0)") { insert ->
            logs.forEach { row ->
                require(row.log in 0..LogSchema.MAX_LOG) { "A log id is below 2^23: ${row.log}" }
                counter.write("logs") { insert.run(row.log, row.thread, row.created) }
            }
        }
    }

    /** Each blob's parts unless its hash is stored already, then the log's reference to it. */
    private fun insertBlobs(session: SqlSession, blobs: List<BlobPut>, counter: Counter) {
        if (blobs.isEmpty()) return
        session.withStatement("INSERT OR IGNORE INTO blobs (sha256, part, bytes) VALUES (?, ?, ?)") { part ->
            session.withStatement("INSERT OR IGNORE INTO blob_refs (log, sha256) VALUES (?, ?)") { ref ->
                blobs.forEach { blob ->
                    val sha = LogSchema.shaBytes(blob.sha256)
                    val stored = session.long("SELECT 1 FROM blobs WHERE sha256 = X'${blob.sha256}' AND part = 0") != null
                    if (!stored) {
                        LogSchema.parts(blob.bytes).forEachIndexed { index, bytes ->
                            counter.write("blobs") { part.run(sha, index, bytes) }
                        }
                    }
                    counter.write("blob_refs") { ref.run(blob.log, sha) }
                }
            }
        }
    }

    /** Record rows in queue order; each log's first row must follow its last committed one. */
    private fun insertRows(session: SqlSession, rows: List<RecordRow>, counter: Counter) {
        if (rows.isEmpty()) return
        val expected = HashMap<Long, Long>()
        session.withStatement("INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?)") { insert ->
            rows.forEach { row ->
                val next = expected.getOrPut(row.log) {
                    val deleting = session.long("SELECT deleting FROM logs WHERE log = ${row.log}")
                    check(deleting == 0L) { "Log ${row.log} is ${if (deleting == null) "not there" else "being deleted"}; it takes no records." }
                    lastSeq(session, row.log) + 1
                }
                check(row.seq == next) { "Log ${row.log} would get seq ${row.seq} where $next is next." }
                expected[row.log] = next + 1
                counter.write("records") {
                    insert.run(
                        LogSchema.recordId(row.log, row.seq), row.t, row.type, row.span, row.turn, row.cause,
                        if (row.ign) 1 else 0, row.data,
                    )
                }
            }
        }
    }

    private fun replaceSnapshots(session: SqlSession, batch: CommitBatch, counter: Counter) {
        val replaced = batch.snapshots.map { SnapshotKey(it.log, it.projection) }.distinct()
            .filter { it !in batch.incrementalSnapshots }
        (batch.dropSnapshots + replaced).distinct().forEach { key ->
            session.withStatement("DELETE FROM snapshots WHERE log = ${key.log} AND projection = ?") { it.run(key.projection) }
        }
        batch.dropSnapshotParts.forEach { part ->
            session.withStatement("DELETE FROM snapshots WHERE log = ${part.log} AND projection = ? AND part = ${part.part}") { it.run(part.projection) }
        }
        if (batch.snapshots.isEmpty()) return
        val sql = "INSERT OR REPLACE INTO snapshots (log, projection, part, version, seq, from_seq, state) VALUES (?, ?, ?, ?, ?, ?, ?)"
        session.withStatement(sql) { insert ->
            batch.snapshots.forEach { row ->
                counter.write("snapshots") {
                    insert.run(row.log, row.projection, row.part, row.version, row.seq, row.fromSeq, row.state)
                }
            }
        }
    }

    /** The last committed seq of [log], -1 for none: one descent of the key. */
    fun lastSeq(session: SqlSession, log: Long): Long {
        val range = LogSchema.idRange(log)
        val id = session.long("SELECT max(id) FROM records WHERE id BETWEEN ${range.first} AND ${range.last}")
        return id?.let(LogSchema::seqOf) ?: -1
    }

    /** Creates the schema and the database's first content in one transaction (1.10, step 3). */
    fun create(session: SqlSession, init: CommitBatch) {
        try {
            beginFull(session)
            LogSchema.TABLES.forEach { (_, ddl) -> session.execute(ddl) }
            session.execute("PRAGMA user_version = ${LogSchema.USER_VERSION}")
            session.execute("PRAGMA application_id = ${LogSchema.APPLICATION_ID}")
            write(session, init, faults = null)
            session.commit()
        } catch (failure: Throwable) {
            runCatching { session.rollback() }
            throw failure
        }
    }

    private fun SqlStatement.run(vararg values: Any?) {
        values.forEachIndexed { index, value -> bind(index + 1, value) }
        execute()
    }

    private class Counter(private val faults: StorageFaults?) {
        private var written = 0

        inline fun write(table: String, block: () -> Unit) {
            faults?.beforeWrite(table, written)
            block()
            written++
        }
    }
}
