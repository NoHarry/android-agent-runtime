package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.platform.DurableFileOps
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.platform.PlatformStoreLocks
import cc.noharry.agent.platform.StoreLock

/** Factory interface for opening Format 4 [IosLogStorage] roots on iOS. */
fun interface IosLogStorageFactory {
    fun open(
        rootPath: String,
        readOnly: Boolean,
        init: () -> IosCommitBatch,
    ): IosLogStorage
}

/**
 * Native Apple `libsqlite3` + Format 4 Pure CAS session log storage for iOS.
 *
 * Enforces:
 * - Exclusive writer locking via `PlatformStoreLocks` (`flock`).
 * - Read-only pre-probing of existing databases so legacy `user_version = 1` databases return
 *   [IosStorageMode.NEEDS_MIGRATION] without touching or upgrading the database file.
 * - Strict per-thread `blob_refs` read isolation, active read pins, and SHA-256 verification on read.
 * - Apple `F_FULLFSYNC` durability on CAS writes and SQLite WAL commits.
 */
class IosLogStorage private constructor(
    val mode: IosStorageMode,
    val databasePath: String,
    val casBlobStore: IosCasBlobStore,
    private val writer: IosSqliteSession?,
    private val reader: IosSqliteSession,
    private val storeLock: StoreLock?,
    private val openedSettings: Map<String, String>,
) : AutoCloseable {
    private val writeLock = PlatformReentrantLock()
    private val readLock = PlatformReentrantLock()
    private val closeLock = PlatformReentrantLock()
    private var closed = false

    val blobsDirPath: String get() = casBlobStore.blobsDir

    fun commit(batch: IosCommitBatch) {
        requireWriter()
        if (batch.isEmpty && !batch.syncFull) return
        writing { session -> IosSqlCommit.commit(session, batch, casBlobStore) }
    }

    fun transaction(block: (write: (IosCommitBatch) -> Unit) -> Unit) {
        requireWriter()
        writing { session -> IosSqlCommit.transaction(session, casBlobStore, block) }
    }

    fun logs(): List<IosLogRow> = reading { session ->
        session.query("SELECT log, thread, created, deleting FROM logs ORDER BY log") { rows ->
            buildList { while (rows.next()) add(rows.logRow()) }
        }
    }

    fun logRow(log: Long): IosLogRow? = reading { session ->
        session.query("SELECT log, thread, created, deleting FROM logs WHERE log = $log") { rows ->
            if (rows.next()) rows.logRow() else null
        }
    }

    fun lastLogId(): Long = reading { session ->
        val counted = session.long("SELECT 1 FROM sqlite_master WHERE name = 'sqlite_sequence'") != null
        val sequence = if (counted) session.long("SELECT seq FROM sqlite_sequence WHERE name = 'logs'") ?: -1L else -1L
        val floor = session.text("SELECT value FROM meta WHERE key = ?", listOf(IosLogSchema.META_LOG_ID_FLOOR))
            ?.toLongOrNull() ?: -1L
        maxOf(sequence, floor, session.long("SELECT max(log) FROM logs") ?: -1L)
    }

    fun lastSeq(log: Long): Long = reading { session -> IosSqlCommit.lastSeq(session, log) }

    fun records(log: Long, from: Long, to: Long): IosRowCursor = PagedCursor(log, from, to)

    fun blobHashes(log: Long): List<String> = reading { session ->
        session.query("SELECT lower(hex(sha256)) FROM blob_refs WHERE log = $log ORDER BY sha256") { rows ->
            buildList { while (rows.next()) add(checkNotNull(rows.string(0))) }
        }
    }

    fun blob(log: Long, sha256: String): ByteArray? {
        if (mode == IosStorageMode.NEEDS_MIGRATION) {
            error("This log store uses legacy schema v1 and requires offline migration to v${IosLogSchema.USER_VERSION}.")
        }
        if (!IosLogSchema.isSha256(sha256)) return null
        val meta = readBlobRef(log, sha256) ?: return null
        if (meta.storageFormat != IosLogSchema.BLOB_STORAGE_FORMAT_RAW) {
            throw IosStorageCorruptException("Unsupported blob storage_format ${meta.storageFormat} for $sha256 of log $log.")
        }
        return casBlobStore.withReadPin(sha256, meta.generation) {
            when (val result = casBlobStore.readVerified(sha256, meta.bytes)) {
                is IosCasReadResult.Ok -> result.bytes
                is IosCasReadResult.Missing -> {
                    if (!isBlobRefHeld(log, sha256)) return@withReadPin null
                    throw IosStorageCorruptException("The CAS blob $sha256 (generation ${meta.generation}) of log $log is missing.")
                }
                is IosCasReadResult.Corrupt -> {
                    throw IosStorageCorruptException(
                        "The CAS blob $sha256 (generation ${meta.generation}) of log $log is corrupt: ${result.reason}.",
                    )
                }
            }
        }
    }

    fun snapshots(log: Long): List<IosSnapshotRow> = reading { session ->
        val sql = "SELECT projection, part, version, seq, from_seq, state FROM snapshots WHERE log = $log " +
            "ORDER BY projection, part"
        session.query(sql) { rows ->
            buildList {
                while (rows.next()) {
                    add(
                        IosSnapshotRow(
                            log = log,
                            projection = rows.string(0).orEmpty(),
                            part = rows.long(1).toInt(),
                            version = rows.long(2).toInt(),
                            seq = rows.long(3),
                            fromSeq = rows.long(4),
                            state = rows.bytes(5) ?: ByteArray(0),
                        ),
                    )
                }
            }
        }
    }

    fun index(name: String): List<IosIndexRow> = reading { session ->
        session.query("SELECT log, seq, state FROM indexes WHERE name = ? ORDER BY log", listOf(name)) { rows ->
            buildList { while (rows.next()) add(IosIndexRow(name, rows.long(0), rows.long(1), rows.bytes(2) ?: ByteArray(0))) }
        }
    }

    fun meta(key: String): String? =
        reading { session -> session.text("SELECT value FROM meta WHERE key = ?", listOf(key)) }

    fun metaEntries(): Map<String, String> = reading { session ->
        session.query("SELECT key, value FROM meta ORDER BY key") { rows ->
            buildMap { while (rows.next()) put(rows.string(0).orEmpty(), rows.string(1).orEmpty()) }
        }
    }

    fun settings(): Map<String, String> = openedSettings

    fun byteStats(): IosStorageByteStats = IosStorageByteStats(
        sqliteBytes = IosCasBlobStore.sqliteFilesBytes(databasePath),
        casBlobBytes = casBlobStore.totalBlobBytes(),
    )

    fun purge(log: Long, maxRows: Int): Boolean {
        requireWriter()
        require(maxRows > 0) { "A purge removes at least one row." }
        return writing { session ->
            try {
                session.begin()
                val done = purgeIn(session, log, maxRows)
                session.commit()
                done
            } catch (failure: Throwable) {
                session.rollback()
                throw failure
            }
        }
    }

    fun maintain(task: IosMaintenance): IosMaintenanceResult = when (task) {
        is IosMaintenance.QuickCheck -> reading { session ->
            val lines = session.texts("PRAGMA quick_check")
            IosMaintenanceResult(problems = if (lines == listOf("ok")) emptyList() else lines)
        }
        is IosMaintenance.Checkpoint -> {
            requireWriter()
            writing { session ->
                val modeName = if (task.truncate) "TRUNCATE" else "PASSIVE"
                session.query("PRAGMA wal_checkpoint($modeName)") { rows ->
                    if (!rows.next()) IosMaintenanceResult() else IosMaintenanceResult(pages = maxOf(0L, rows.long(1) - rows.long(2)))
                }
            }
        }
        is IosMaintenance.IncrementalVacuum -> {
            requireWriter()
            writing { session ->
                session.execute("PRAGMA incremental_vacuum(${task.pages})")
                IosMaintenanceResult(pages = session.long("PRAGMA freelist_count") ?: 0L)
            }
        }
        is IosMaintenance.GcBlobs -> {
            requireWriter()
            writing { session -> gcBlobs(session, task.sweepOrphans) }
        }
    }

    override fun close() {
        val shouldClose = closeLock.withLock {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (!shouldClose) return
        writeLock.withLock { runCatching { writer?.close() } }
        readLock.withLock { runCatching { reader.close() } }
        runCatching { storeLock?.close() }
    }

    private fun requireWriter() {
        if (mode == IosStorageMode.NEEDS_MIGRATION) {
            error("This log store uses legacy schema v1 and requires offline migration to v${IosLogSchema.USER_VERSION}.")
        }
        check(mode == IosStorageMode.WRITER) { "This storage only reads ($mode)." }
    }

    private fun <T> reading(block: (IosSqliteSession) -> T): T =
        readLock.withLock { block(reader) }

    private fun <T> writing(block: (IosSqliteSession) -> T): T {
        val session = checkNotNull(writer) { "This storage only reads ($mode)." }
        return writeLock.withLock { block(session) }
    }

    private fun readBlobRef(log: Long, sha256: String): BlobObjectMeta? = reading { session ->
        val sql = "SELECT o.bytes, o.generation, o.storage_format " +
            "FROM blob_refs r LEFT JOIN blob_objects o ON o.sha256 = r.sha256 " +
            "WHERE r.log = $log AND r.sha256 = X'$sha256'"
        session.query(sql) { rows ->
            if (!rows.next()) return@query null
            if (rows.isNull(0) || rows.isNull(1) || rows.isNull(2)) {
                throw IosStorageCorruptException("The blob $sha256 of log $log is missing its blob_objects entry.")
            }
            BlobObjectMeta(rows.long(0), rows.long(1), rows.long(2).toInt())
        }
    }

    private fun isBlobRefHeld(log: Long, sha256: String): Boolean = reading { session ->
        session.long("SELECT 1 FROM blob_refs WHERE log = $log AND sha256 = X'$sha256'") != null
    }

    private fun purgeIn(session: IosSqliteSession, log: Long, maxRows: Int): Boolean {
        val deleting = session.long("SELECT deleting FROM logs WHERE log = $log")
        check(deleting == null || deleting == 1L) { "Log $log is not marked deleting." }
        val range = IosLogSchema.idRange(log)
        val bound = session.long(
            "SELECT id FROM records WHERE id BETWEEN ${range.first} AND ${range.last} ORDER BY id LIMIT 1 OFFSET ${maxRows - 1}",
        )
        if (bound != null && bound < range.last) {
            session.execute("DELETE FROM records WHERE id BETWEEN ${range.first} AND $bound")
            if (session.long("SELECT 1 FROM records WHERE id BETWEEN ${bound + 1} AND ${range.last} LIMIT 1") != null) return false
        }
        session.execute("DELETE FROM records WHERE id BETWEEN ${range.first} AND ${range.last}")
        session.execute("DELETE FROM snapshots WHERE log = $log")
        val now = PlatformClock.currentTimeMillis()
        session.execute(
            "INSERT OR IGNORE INTO blob_gc (sha256, generation, queued_at) " +
                "SELECT o.sha256, o.generation, $now FROM blob_refs r " +
                "JOIN blob_objects o ON o.sha256 = r.sha256 " +
                "WHERE r.log = $log AND NOT EXISTS (" +
                "SELECT 1 FROM blob_refs other WHERE other.sha256 = r.sha256 AND other.log <> $log)",
        )
        session.execute("DELETE FROM blob_refs WHERE log = $log")
        session.execute("DELETE FROM indexes WHERE log = $log")
        session.execute("DELETE FROM logs WHERE log = $log")
        return true
    }

    private fun gcBlobs(session: IosSqliteSession, sweepOrphans: Boolean): IosMaintenanceResult {
        val candidates = readGcCandidates(session)
        var deferred = 0L
        val dirsToSync = LinkedHashSet<String>()
        val removeGcOnly = ArrayList<GcCandidate>()
        val removeObjectAndGc = ArrayList<GcCandidate>()
        for (entry in candidates) {
            if (isReferencedOrSuperseded(session, entry)) {
                removeGcOnly += entry
                continue
            }
            when (val outcome = casBlobStore.unlinkIfUnpinned(entry.sha256, entry.generation)) {
                is IosCasUnlinkOutcome.Pinned -> deferred++
                is IosCasUnlinkOutcome.AlreadyGone -> removeObjectAndGc += entry
                is IosCasUnlinkOutcome.Deleted -> {
                    dirsToSync += outcome.shardDir
                    removeObjectAndGc += entry
                }
            }
        }
        dirsToSync.forEach(casBlobStore::syncDirectory)
        if (removeGcOnly.isNotEmpty() || removeObjectAndGc.isNotEmpty()) {
            commitGcDeletes(session, removeGcOnly, removeObjectAndGc)
        }
        if (sweepOrphans) sweepOrphanFiles(session)
        return IosMaintenanceResult(pages = deferred)
    }

    private fun readGcCandidates(session: IosSqliteSession): List<GcCandidate> =
        session.query("SELECT lower(hex(sha256)), generation FROM blob_gc ORDER BY queued_at, sha256, generation") { rows ->
            buildList { while (rows.next()) add(GcCandidate(checkNotNull(rows.string(0)), rows.long(1))) }
        }

    private fun isReferencedOrSuperseded(session: IosSqliteSession, entry: GcCandidate): Boolean {
        if (session.long("SELECT 1 FROM blob_refs WHERE sha256 = X'${entry.sha256}' LIMIT 1") != null) return true
        val currentGen = session.long("SELECT generation FROM blob_objects WHERE sha256 = X'${entry.sha256}'")
        return currentGen != null && currentGen != entry.generation
    }

    private fun commitGcDeletes(
        session: IosSqliteSession,
        gcOnly: List<GcCandidate>,
        objectAndGc: List<GcCandidate>,
    ) {
        try {
            session.begin()
            session.withStatement("DELETE FROM blob_gc WHERE sha256 = ? AND generation = ?") { deleteGc ->
                session.withStatement("DELETE FROM blob_objects WHERE sha256 = ? AND generation = ?") { deleteObj ->
                    gcOnly.forEach { entry ->
                        val sha = IosLogSchema.shaBytes(entry.sha256)
                        deleteGc.bind(1, sha); deleteGc.bind(2, entry.generation); deleteGc.execute()
                    }
                    objectAndGc.forEach { entry ->
                        val sha = IosLogSchema.shaBytes(entry.sha256)
                        deleteObj.bind(1, sha); deleteObj.bind(2, entry.generation); deleteObj.execute()
                        deleteGc.bind(1, sha); deleteGc.bind(2, entry.generation); deleteGc.execute()
                    }
                }
            }
            session.commit()
        } catch (failure: Throwable) {
            session.rollback()
            throw failure
        }
    }

    private fun sweepOrphanFiles(session: IosSqliteSession) {
        casBlobStore.cleanTempFiles()
        val dirsToSync = LinkedHashSet<String>()
        casBlobStore.listBlobShas().forEach { sha ->
            if (casBlobStore.isAnyGenerationPinned(sha)) return@forEach
            val tracked = session.long("SELECT 1 FROM blob_objects WHERE sha256 = X'$sha' LIMIT 1") != null ||
                session.long("SELECT 1 FROM blob_refs WHERE sha256 = X'$sha' LIMIT 1") != null
            if (!tracked) casBlobStore.unlinkOrphanIfUnpinned(sha)?.let { dirsToSync += it }
        }
        dirsToSync.forEach(casBlobStore::syncDirectory)
    }

    private fun IosSqlRows.logRow(): IosLogRow =
        IosLogRow(long(0), string(1), long(2), long(3) != 0L)

    private class BlobObjectMeta(val bytes: Long, val generation: Long, val storageFormat: Int)

    private class GcCandidate(val sha256: String, val generation: Long)

    private inner class PagedCursor(private val log: Long, from: Long, private val to: Long) : IosRowCursor {
        private var next = maxOf(0L, from)
        private var page: ArrayDeque<IosRecordRow> = ArrayDeque()
        private var done = to < next

        override fun next(): IosRecordRow? {
            if (page.isEmpty() && !done) fetch()
            return page.removeFirstOrNull()
        }

        private fun fetch() {
            val first = IosLogSchema.recordId(log, next)
            val last = IosLogSchema.recordId(log, minOf(to, IosLogSchema.MAX_SEQ))
            val sql = "SELECT id, t, type, span, turn, cause, ign, data FROM records WHERE id BETWEEN $first AND $last " +
                "ORDER BY id LIMIT ${IosRowCursor.PAGE}"
            val rows = reading { session -> session.query(sql) { readRows(it) } }
            page = ArrayDeque(rows)
            val full = rows.size == IosRowCursor.PAGE || rows.sumOf { it.data.length.toLong() } >= IosLogSchema.PAGE_READ_BYTES
            if (!full) done = true
            rows.lastOrNull()?.let { next = it.seq + 1L }
            if (next > to) done = true
        }

        private fun readRows(rows: IosSqlRows): List<IosRecordRow> = buildList {
            var bytes = 0L
            while (bytes < IosLogSchema.PAGE_READ_BYTES && rows.next()) {
                val id = rows.long(0)
                val row = IosRecordRow(
                    log = IosLogSchema.logOf(id),
                    seq = IosLogSchema.seqOf(id),
                    t = rows.long(1),
                    type = rows.string(2).orEmpty(),
                    span = rows.string(3),
                    turn = rows.string(4),
                    cause = rows.string(5),
                    ign = rows.long(6) != 0L,
                    data = rows.string(7).orEmpty(),
                )
                add(row)
                bytes += row.data.length
            }
        }
    }

    companion object {
        const val NAME: String = "ios-sqlite3"

        val DefaultFactory: IosLogStorageFactory = IosLogStorageFactory { rootPath, readOnly, init ->
            open(rootPath = rootPath, readOnly = readOnly, init = init)
        }

        fun open(
            rootPath: String,
            readOnly: Boolean = false,
            init: () -> IosCommitBatch = { IosCommitBatch() },
        ): IosLogStorage = openDatabase(
            databasePath = IosLogSchema.databasePathInRoot(rootPath),
            readOnly = readOnly,
            init = init,
        )

        fun openDatabase(
            databasePath: String,
            readOnly: Boolean = false,
            init: () -> IosCommitBatch = { IosCommitBatch() },
        ): IosLogStorage {
            if (!readOnly) DurableFileOps.mkdirs(parentPathOf(databasePath))
            if (readOnly && !DurableFileOps.exists(databasePath)) {
                throw IllegalStateException("$databasePath does not exist yet.")
            }
            val cas = IosCasBlobStore(IosLogSchema.blobsDirForDatabase(databasePath))
            val lock = if (readOnly) null else PlatformStoreLocks.tryAcquire(IosLogSchema.lockFileForDatabase(databasePath))
            return try {
                openWithLock(databasePath, readOnly, init, cas, lock)
            } catch (failure: Throwable) {
                runCatching { lock?.close() }
                throw failure
            }
        }

        private fun openWithLock(
            databasePath: String,
            readOnly: Boolean,
            init: () -> IosCommitBatch,
            cas: IosCasBlobStore,
            lock: StoreLock?,
        ): IosLogStorage {
            if (DurableFileOps.exists(databasePath)) {
                probeExisting(databasePath, readOnly, cas, lock)?.let { return it }
            } else if (lock == null) {
                throw IllegalStateException("$databasePath has not been created yet.")
            }
            val writer = IosSqliteSession.openReadWrite(databasePath)
            var reader: IosSqliteSession? = null
            try {
                val settings = configureWriter(writer, databasePath, init, cas)
                reader = openConfiguredReader(databasePath)
                return IosLogStorage(IosStorageMode.WRITER, databasePath, cas, writer, reader, lock, settings)
            } catch (failure: Throwable) {
                runCatching { reader?.close() }
                runCatching { writer.close() }
                throw failure
            }
        }

        private fun probeExisting(
            databasePath: String,
            readOnly: Boolean,
            cas: IosCasBlobStore,
            lock: StoreLock?,
        ): IosLogStorage? {
            val probe = openConfiguredReader(databasePath)
            try {
                val found = inspect(probe)
                if (found.isNew) {
                    if (readOnly || lock == null) throw IllegalStateException("$databasePath has not been created yet.")
                    probe.close()
                    return null
                }
                val mode = modeOf(found, databasePath)
                val finalMode = when {
                    mode == IosStorageMode.NEEDS_MIGRATION || mode == IosStorageMode.NEWER_FORMAT -> mode
                    readOnly || lock == null -> IosStorageMode.LOCKED
                    else -> null
                }
                if (finalMode != null) {
                    runCatching { lock?.close() }
                    return IosLogStorage(finalMode, databasePath, cas, null, probe, null, emptyMap())
                }
                probe.close()
                return null
            } catch (failure: Throwable) {
                runCatching { probe.close() }
                throw failure
            }
        }

        private fun configureWriter(
            session: IosSqliteSession,
            databasePath: String,
            init: () -> IosCommitBatch,
            cas: IosCasBlobStore,
        ): Map<String, String> {
            session.execute("PRAGMA busy_timeout = ${IosLogSchema.BUSY_TIMEOUT_MILLIS}")
            val found = inspect(session)
            if (found.isNew) {
                session.execute("PRAGMA page_size = ${IosLogSchema.PAGE_SIZE}")
                session.execute("PRAGMA auto_vacuum = ${IosLogSchema.AUTO_VACUUM_INCREMENTAL}")
            }
            val journal = session.text("PRAGMA journal_mode = WAL")
            check(journal.equals("wal", ignoreCase = true)) { "$databasePath could not enter WAL mode ($journal)." }
            WRITER_SETTINGS.forEach(session::execute)
            if (found.isNew) {
                ensureIncrementalVacuum(session)
                IosSqlCommit.create(session, init(), cas)
            }
            return readSettings(session)
        }

        private fun openConfiguredReader(databasePath: String): IosSqliteSession {
            val session = IosSqliteSession.openReadOnly(databasePath)
            try {
                session.execute("PRAGMA busy_timeout = ${IosLogSchema.BUSY_TIMEOUT_MILLIS}")
                session.execute("PRAGMA query_only = 1")
                return session
            } catch (failure: Throwable) {
                runCatching { session.close() }
                throw failure
            }
        }

        private fun ensureIncrementalVacuum(session: IosSqliteSession) {
            if (session.long("PRAGMA auto_vacuum") == IosLogSchema.AUTO_VACUUM_INCREMENTAL.toLong()) return
            session.execute("PRAGMA auto_vacuum = ${IosLogSchema.AUTO_VACUUM_INCREMENTAL}")
            session.execute("VACUUM")
        }

        private fun inspect(session: IosSqliteSession): FoundSchema = FoundSchema(
            applicationId = session.long("PRAGMA application_id") ?: 0L,
            userVersion = session.long("PRAGMA user_version") ?: 0L,
            tables = session.long("SELECT count(*) FROM sqlite_master") ?: 0L,
        )

        private fun modeOf(found: FoundSchema, path: String): IosStorageMode {
            check(found.applicationId == IosLogSchema.APPLICATION_ID.toLong()) {
                "$path is not a session log database (application_id ${found.applicationId}); it is left as it is."
            }
            return when {
                found.userVersion > IosLogSchema.USER_VERSION -> IosStorageMode.NEWER_FORMAT
                found.userVersion == IosLogSchema.USER_VERSION.toLong() -> IosStorageMode.WRITER
                found.userVersion == IosLogSchema.LEGACY_USER_VERSION.toLong() -> IosStorageMode.NEEDS_MIGRATION
                else -> error("$path has schema ${found.userVersion}, which no migration knows.")
            }
        }

        private fun readSettings(session: IosSqliteSession): Map<String, String> = buildMap {
            READBACK_SETTINGS.forEach { name ->
                runCatching { session.text("PRAGMA $name") }.getOrNull()?.let { put(name, it) }
            }
            session.text("SELECT sqlite_version()")?.let { put("sqlite_version", it) }
        }

        private class FoundSchema(val applicationId: Long, val userVersion: Long, val tables: Long) {
            val isNew: Boolean get() = userVersion == 0L && tables == 0L
        }

        private val WRITER_SETTINGS = listOf(
            "PRAGMA foreign_keys = ON",
            "PRAGMA synchronous = FULL",
            "PRAGMA wal_autocheckpoint = 0",
            "PRAGMA journal_size_limit = ${IosLogSchema.JOURNAL_SIZE_LIMIT}",
            "PRAGMA secure_delete = ON",
            "PRAGMA fullfsync = ON",
            "PRAGMA checkpoint_fullfsync = ON",
        )

        private val READBACK_SETTINGS = listOf(
            "journal_mode",
            "synchronous",
            "foreign_keys",
            "wal_autocheckpoint",
            "journal_size_limit",
            "page_size",
            "auto_vacuum",
            "secure_delete",
            "busy_timeout",
            "fullfsync",
        )
    }
}
