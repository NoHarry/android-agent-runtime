package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock

/**
 * Format 4 transactional commit helper for [IosSqliteSession] and [IosCasBlobStore].
 *
 * Enforces the unidirectional crash-consistent write chain:
 * CAS staging (`F_FULLFSYNC` temp -> atomic rename -> `F_FULLFSYNC` shard dir) ALWAYS completes
 * before `BEGIN IMMEDIATE ... COMMIT` writes SQLite `blob_objects`, `blob_refs`, and `records`.
 */
internal object IosSqlCommit {
    private const val META_WAL_SYNC = "wal_sync"
    private val syncLock = PlatformReentrantLock()
    private var walSyncCounter = 0L

    fun commit(session: IosSqliteSession, batch: IosCommitBatch, cas: IosCasBlobStore?) {
        stageBlobs(batch.blobs, cas)
        if (!batch.syncFull && !batch.syncWal) {
            commitNormal(session, batch)
            return
        }
        try {
            beginFull(session)
            write(session, batch)
            val needsWalFrame = batch.syncWal || (batch.newLogs.isEmpty() && batch.rows.isEmpty())
            if (needsWalFrame) {
                val token = "${PlatformClock.monotonicNanos()}-${nextSyncToken()}"
                session.withStatement("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)") {
                    it.run(META_WAL_SYNC, token)
                }
            }
            session.commit()
        } catch (failure: Throwable) {
            session.rollback()
            throw failure
        }
    }

    fun transaction(
        session: IosSqliteSession,
        cas: IosCasBlobStore?,
        block: (write: (IosCommitBatch) -> Unit) -> Unit,
    ) {
        try {
            beginFull(session)
            block { batch ->
                stageBlobs(batch.blobs, cas)
                write(session, batch)
            }
            session.commit()
        } catch (failure: Throwable) {
            session.rollback()
            throw failure
        }
    }

    fun create(session: IosSqliteSession, init: IosCommitBatch, cas: IosCasBlobStore?) {
        stageBlobs(init.blobs, cas)
        try {
            beginFull(session)
            IosLogSchema.TABLES.forEach { (_, ddl) -> session.execute(ddl) }
            session.execute("PRAGMA user_version = ${IosLogSchema.USER_VERSION}")
            session.execute("PRAGMA application_id = ${IosLogSchema.APPLICATION_ID}")
            write(session, init)
            session.commit()
        } catch (failure: Throwable) {
            session.rollback()
            throw failure
        }
    }

    fun lastSeq(session: IosSqliteSession, log: Long): Long {
        val range = IosLogSchema.idRange(log)
        val id = session.long("SELECT max(id) FROM records WHERE id BETWEEN ${range.first} AND ${range.last}")
        return id?.let(IosLogSchema::seqOf) ?: -1L
    }

    private fun commitNormal(session: IosSqliteSession, batch: IosCommitBatch) {
        session.execute("PRAGMA synchronous = NORMAL")
        try {
            session.begin()
            val level = session.long("PRAGMA synchronous")
            check(level == IosLogSchema.SYNCHRONOUS_NORMAL.toLong() || level == IosLogSchema.SYNCHRONOUS_FULL.toLong()) {
                "PRAGMA synchronous is $level on the writing connection, below NORMAL."
            }
            write(session, batch)
            session.commit()
        } catch (failure: Throwable) {
            session.rollback()
            throw failure
        } finally {
            runCatching { session.execute("PRAGMA synchronous = FULL") }
        }
    }

    private fun beginFull(session: IosSqliteSession) {
        session.begin()
        if (session.long("PRAGMA synchronous") == IosLogSchema.SYNCHRONOUS_FULL.toLong()) return
        session.rollback()
        session.execute("PRAGMA synchronous = FULL")
        session.begin()
        val level = session.long("PRAGMA synchronous")
        check(level == IosLogSchema.SYNCHRONOUS_FULL.toLong()) {
            "PRAGMA synchronous is $level on the writing connection, not FULL."
        }
    }

    private fun stageBlobs(blobs: List<IosBlobPut>, cas: IosCasBlobStore?) {
        if (blobs.isEmpty()) return
        val seen = HashSet<String>(blobs.size)
        blobs.forEach { blob ->
            if (!seen.add(blob.sha256)) return@forEach
            if (cas != null) {
                cas.put(blob.bytes, blob.sha256)
            } else {
                val actual = IosLogSchema.sha256Hex(blob.bytes)
                require(actual == blob.sha256) { "Blob SHA-256 mismatch: expected ${blob.sha256}, got $actual." }
            }
        }
    }

    private fun write(session: IosSqliteSession, batch: IosCommitBatch) {
        insertLogs(session, batch.newLogs)
        insertBlobs(session, batch.blobs)
        insertRows(session, batch.rows)
        replaceSnapshots(session, batch)
        writeIndexes(session, batch.indexes)
        applyDeletions(session, batch.deletions)
        writeMeta(session, batch.meta)
    }

    private fun insertLogs(session: IosSqliteSession, logs: List<IosLogRow>) {
        if (logs.isEmpty()) return
        session.withStatement("INSERT INTO logs (log, thread, created, deleting) VALUES (?, ?, ?, 0)") { insert ->
            logs.forEach { row ->
                require(row.log in 0L..IosLogSchema.MAX_LOG) { "A log id is below 2^23: ${row.log}" }
                insert.run(row.log, row.thread, row.created)
            }
        }
    }

    private fun insertBlobs(session: IosSqliteSession, blobs: List<IosBlobPut>) {
        if (blobs.isEmpty()) return
        val now = PlatformClock.currentTimeMillis()
        var latestGen: Long? = null
        val upsertSql = "INSERT OR REPLACE INTO blob_objects (sha256, bytes, generation, storage_format, created) " +
            "VALUES (?, ?, ?, ?, ?)"
        session.withStatement(upsertSql) { upsertObj ->
            session.withStatement("DELETE FROM blob_gc WHERE sha256 = ?") { clearGc ->
                session.withStatement("INSERT OR IGNORE INTO blob_refs (log, sha256) VALUES (?, ?)") { insertRef ->
                    blobs.forEach { blob ->
                        latestGen = writeBlobMetadata(session, blob, now, latestGen, upsertObj, clearGc, insertRef)
                    }
                }
            }
        }
        latestGen?.let { gen ->
            session.withStatement("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)") { meta ->
                meta.run(IosLogSchema.META_BLOB_GENERATION, gen.toString())
            }
        }
    }

    private fun writeBlobMetadata(
        session: IosSqliteSession,
        blob: IosBlobPut,
        now: Long,
        currentLatest: Long?,
        upsertObj: IosSqlStatement,
        clearGc: IosSqlStatement,
        insertRef: IosSqlStatement,
    ): Long? {
        val sha = IosLogSchema.shaBytes(blob.sha256)
        val hasObject = session.long("SELECT 1 FROM blob_objects WHERE sha256 = X'${blob.sha256}'") != null
        val queuedForGc = session.long("SELECT 1 FROM blob_gc WHERE sha256 = X'${blob.sha256}' LIMIT 1") != null
        var latest = currentLatest
        if (!hasObject || queuedForGc) {
            val generation = (latest ?: currentGeneration(session)) + 1L
            latest = generation
            upsertObj.run(sha, blob.bytes.size.toLong(), generation, IosLogSchema.BLOB_STORAGE_FORMAT_RAW, now)
            if (queuedForGc) clearGc.run(sha)
        }
        insertRef.run(blob.log, sha)
        return latest
    }

    private fun currentGeneration(session: IosSqliteSession): Long {
        val fromMeta = session.text("SELECT value FROM meta WHERE key = ?", listOf(IosLogSchema.META_BLOB_GENERATION))
            ?.toLongOrNull() ?: 0L
        val fromObjects = session.long("SELECT max(generation) FROM blob_objects") ?: 0L
        val fromGc = session.long("SELECT max(generation) FROM blob_gc") ?: 0L
        return maxOf(fromMeta, fromObjects, fromGc)
    }

    private fun insertRows(session: IosSqliteSession, rows: List<IosRecordRow>) {
        if (rows.isEmpty()) return
        val expected = HashMap<Long, Long>()
        val sql = "INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        session.withStatement(sql) { insert ->
            rows.forEach { row ->
                val next = expected.getOrPut(row.log) {
                    val deleting = session.long("SELECT deleting FROM logs WHERE log = ${row.log}")
                    check(deleting == 0L) {
                        "Log ${row.log} is ${if (deleting == null) "not there" else "being deleted"}; it takes no records."
                    }
                    lastSeq(session, row.log) + 1L
                }
                check(row.seq == next) { "Log ${row.log} would get seq ${row.seq} where $next is next." }
                expected[row.log] = next + 1L
                insert.run(
                    IosLogSchema.recordId(row.log, row.seq), row.t, row.type, row.span, row.turn, row.cause,
                    if (row.ign) 1 else 0, row.data,
                )
            }
        }
    }

    private fun replaceSnapshots(session: IosSqliteSession, batch: IosCommitBatch) {
        val replaced = batch.snapshots.map { IosSnapshotKey(it.log, it.projection) }.distinct()
            .filter { it !in batch.incrementalSnapshots }
        (batch.dropSnapshots + replaced).distinct().forEach { key ->
            session.withStatement("DELETE FROM snapshots WHERE log = ${key.log} AND projection = ?") {
                it.run(key.projection)
            }
        }
        batch.dropSnapshotParts.forEach { part ->
            val sql = "DELETE FROM snapshots WHERE log = ${part.log} AND projection = ? AND part = ${part.part}"
            session.withStatement(sql) { it.run(part.projection) }
        }
        if (batch.snapshots.isEmpty()) return
        val sql = "INSERT OR REPLACE INTO snapshots (log, projection, part, version, seq, from_seq, state) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?)"
        session.withStatement(sql) { insert ->
            batch.snapshots.forEach { row ->
                insert.run(row.log, row.projection, row.part, row.version, row.seq, row.fromSeq, row.state)
            }
        }
    }

    private fun writeIndexes(session: IosSqliteSession, indexes: List<IosIndexRow>) {
        if (indexes.isEmpty()) return
        session.withStatement("INSERT OR REPLACE INTO indexes (name, log, seq, state) VALUES (?, ?, ?, ?)") { insert ->
            indexes.forEach { row -> insert.run(row.name, row.log, row.seq, row.state) }
        }
    }

    private fun applyDeletions(session: IosSqliteSession, deletions: List<Long>) {
        deletions.forEach { log ->
            session.execute("UPDATE logs SET deleting = 1, thread = NULL WHERE log = $log")
            session.execute("DELETE FROM indexes WHERE log = $log")
        }
    }

    private fun writeMeta(session: IosSqliteSession, meta: Map<String, String?>) {
        meta.forEach { (key, value) ->
            if (value == null) {
                session.withStatement("DELETE FROM meta WHERE key = ?") { it.run(key) }
            } else {
                session.withStatement("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)") { it.run(key, value) }
            }
        }
    }

    private fun IosSqlStatement.run(vararg values: Any?) {
        values.forEachIndexed { index, value -> bind(index + 1, value) }
        execute()
    }

    private fun nextSyncToken(): Long = syncLock.withLock {
        walSyncCounter += 1L
        walSyncCounter
    }
}
