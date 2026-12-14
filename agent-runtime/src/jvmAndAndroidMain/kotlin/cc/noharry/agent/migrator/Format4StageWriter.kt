package cc.noharry.agent.migrator

import cc.noharry.agent.runtime.log.BLOB_STRING_BYTES
import cc.noharry.agent.runtime.log.BlobFoldContext
import cc.noharry.agent.runtime.log.DecodedRow
import cc.noharry.agent.runtime.log.LOG_FORMAT_VERSION
import cc.noharry.agent.runtime.log.LOG_SDK_VERSION
import cc.noharry.agent.runtime.log.LogCodec
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.LongStrings
import cc.noharry.agent.runtime.log.MAX_RECORD_BYTES
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.SHRINK_TARGET_BYTES
import cc.noharry.agent.runtime.log.ThreadExportCodec
import cc.noharry.agent.runtime.log.store.CasBlobStore
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.RecordRow
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Types
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Writes a complete Format 4 (`user_version = 2`, CAS `blobs/`) store into an isolated staging directory. */
internal class Format4StageWriter(
    private val stagingDir: File,
    private val syncDir: (File) -> Unit,
    private val syncFile: (File) -> Unit,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val blobsDir = File(stagingDir, LogSchema.BLOBS_DIR)
    private val cas = CasBlobStore(blobsDir, syncDir)
    private val objectGenerations = HashMap<String, Long>()
    private var nextGeneration = 0L
    private var foldedStrings = 0

    fun writeFrom(v1: LegacyV1Reader): Int {
        ensureDirectorySynced(blobsDir)
        val v1Meta = v1.metaEntries()
        val liveLogs = v1.liveLogs()
        val floor = v1.lastLogId(v1Meta)
        val now = nowMillis()
        val db = File(stagingDir, LogSchema.DATABASE)
        openWriter(db).use { conn ->
            writeSchemaAndContent(conn, v1, liveLogs, v1Meta, floor, now)
            checkpointTruncate(conn)
        }
        finalizeStagingFiles(db)
        return foldedStrings
    }

    private fun openWriter(db: File): Connection {
        runCatching { Class.forName(JdbcLogStorage.DRIVER_CLASS) }
        val conn = DriverManager.getConnection("jdbc:sqlite:${db.absolutePath}")
        try {
            configureWriterConnection(conn, db)
            return conn
        } catch (failure: Throwable) {
            runCatching { conn.close() }
            throw failure
        }
    }

    private fun configureWriterConnection(conn: Connection, db: File) {
        conn.createStatement().use { st ->
            st.execute("PRAGMA page_size = ${LogSchema.PAGE_SIZE}")
            st.execute("PRAGMA auto_vacuum = ${LogSchema.AUTO_VACUUM_INCREMENTAL}")
            val journal = st.executeQuery("PRAGMA journal_mode = WAL").use { if (it.next()) it.getString(1) else null }
            if (!journal.equals("wal", ignoreCase = true)) {
                throw Format4MigrationException("${db.path} could not enter WAL mode ($journal).")
            }
            WRITER_PRAGMAS.forEach(st::execute)
            val autoVacuum = st.executeQuery("PRAGMA auto_vacuum").use { if (it.next()) it.getLong(1) else -1L }
            if (autoVacuum != LogSchema.AUTO_VACUUM_INCREMENTAL.toLong()) {
                st.execute("PRAGMA auto_vacuum = ${LogSchema.AUTO_VACUUM_INCREMENTAL}")
                st.execute("VACUUM")
            }
        }
    }

    private fun writeSchemaAndContent(
        conn: Connection,
        v1: LegacyV1Reader,
        liveLogs: List<LogRow>,
        v1Meta: Map<String, String>,
        floor: Long,
        now: Long,
    ) {
        conn.createStatement().use { it.execute("BEGIN IMMEDIATE") }
        try {
            conn.createStatement().use { st ->
                LogSchema.TABLES.forEach { (_, ddl) -> st.execute(ddl) }
                st.execute("PRAGMA user_version = ${LogSchema.USER_VERSION}")
                st.execute("PRAGMA application_id = ${LogSchema.APPLICATION_ID}")
            }
            liveLogs.forEach { logRow -> copyLog(conn, v1, logRow, now) }
            writeMeta(conn, v1Meta, floor, now)
            conn.createStatement().use { it.execute("COMMIT") }
        } catch (failure: Throwable) {
            runCatching { conn.createStatement().use { it.execute("ROLLBACK") } }
            throw failure
        }
    }

    private fun copyLog(conn: Connection, v1: LegacyV1Reader, logRow: LogRow, now: Long) {
        conn.prepareStatement("INSERT INTO logs (log, thread, created, deleting) VALUES (?, ?, ?, 0)").use { ps ->
            ps.setLong(1, logRow.log)
            if (logRow.thread == null) ps.setNull(2, Types.VARCHAR) else ps.setString(2, logRow.thread)
            ps.setLong(3, logRow.created)
            ps.executeUpdate()
        }
        val ownedSizes = copyExistingBlobs(conn, v1, logRow.log, now)
        copyRecords(conn, v1, logRow, ownedSizes, now)
    }

    private fun copyExistingBlobs(conn: Connection, v1: LegacyV1Reader, logId: Long, now: Long): MutableMap<String, Long> {
        val owned = LinkedHashMap<String, Long>()
        for (sha in v1.blobHashes(logId)) {
            val bytes = v1.readBlob(logId, sha)
                ?: throw Format4MigrationException("Legacy log $logId references missing blob $sha.")
            putCasAndRef(conn, logId, sha, bytes, now)
            owned[sha] = bytes.size.toLong()
        }
        return owned
    }

    private fun copyRecords(
        conn: Connection,
        v1: LegacyV1Reader,
        logRow: LogRow,
        ownedSizes: MutableMap<String, Long>,
        now: Long,
    ) {
        val rows = v1.records(logRow.log)
        if (rows.isEmpty()) throw Format4MigrationException("Legacy log ${logRow.log} has zero records.")
        val sql = "INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        conn.prepareStatement(sql).use { insertRow ->
            rows.forEachIndexed { index, row ->
                validateRowPosition(logRow, row, index.toLong())
                val refolded = refoldRow(row)
                for ((sha, bytes) in refolded.newBlobs) {
                    putCasAndRef(conn, logRow.log, sha, bytes, now)
                    ownedSizes[sha] = bytes.size.toLong()
                }
                verifyOwnedRefs(logRow.log, row.seq, refolded.requiredRefs, ownedSizes)
                insertRow.bindRecord(row, refolded.dataText)
                insertRow.executeUpdate()
            }
        }
    }

    private fun validateRowPosition(logRow: LogRow, row: RecordRow, expectedSeq: Long) {
        if (row.seq != expectedSeq) {
            throw Format4MigrationException("Legacy log ${logRow.log} has seq gap: expected $expectedSeq, found ${row.seq}.")
        }
        if (expectedSeq == 0L) {
            val expectedType = if (logRow.thread == null) RecordType.HOST_CREATED else RecordType.THREAD_CREATED
            if (row.type != expectedType.wireName) {
                throw Format4MigrationException("Legacy log ${logRow.log} seq 0 is ${row.type}, expected ${expectedType.wireName}.")
            }
        }
    }

    private fun refoldRow(row: RecordRow): RefoldedRow {
        val parsed = parseRecordJson(row) ?: return RefoldedRow(row.data, emptyMap(), emptyMap())
        val context = BlobFoldContext()
        var foldedData = LongStrings.extract(parsed, context)
        var text = if (foldedData === parsed) row.data else foldedData.toString()
        var size = text.encodeToByteArray().size
        if (size > SHRINK_TARGET_BYTES) {
            val shrunk = LongStrings.shrink(foldedData, size, SHRINK_TARGET_BYTES, context)
            if (shrunk !== foldedData) {
                foldedData = shrunk
                text = foldedData.toString()
                size = text.encodeToByteArray().size
            }
        }
        if (size > MAX_RECORD_BYTES) {
            throw Format4MigrationException("Record ${row.type} seq ${row.seq} ($size bytes) exceeds $MAX_RECORD_BYTES limit.")
        }
        if (!context.isEmpty) foldedStrings += countNewlyFolded(parsed, foldedData)
        val required = LinkedHashMap<String, Long?>()
        val decodedRecord = LogRecord(row.seq, row.t, row.type, row.span, row.turn, emptyList(), row.ign, foldedData)
        ThreadExportCodec.collectBlobRefs(decodedRecord, required, HashSet())
        return RefoldedRow(text, context.blobs, required)
    }

    private fun parseRecordJson(row: RecordRow): JsonObject? {
        val decoded = LogCodec.read(row)
        return when (decoded) {
            is DecodedRow.Record -> {
                val rawObj = runCatching { Json.parseToJsonElement(row.data) as? JsonObject }.getOrNull()
                if (rawObj == null && row.ign) null else decoded.record.data
            }
            is DecodedRow.Corrupt -> throw Format4MigrationException("Legacy log ${row.log} seq ${row.seq} corrupt: ${decoded.reason}")
            is DecodedRow.Newer -> throw Format4MigrationException("Legacy log ${row.log} seq ${row.seq} newer: ${decoded.reason}")
        }
    }

    private fun verifyOwnedRefs(logId: Long, seq: Long, required: Map<String, Long?>, owned: Map<String, Long>) {
        for ((sha, expectedSize) in required) {
            val actualSize = owned[sha]
                ?: throw Format4MigrationException("Legacy log $logId seq $seq references blob $sha not owned by its blob_refs.")
            if (expectedSize != null && actualSize != expectedSize) {
                throw Format4MigrationException(
                    "Legacy log $logId seq $seq blob $sha size mismatch: record=$expectedSize, actual=$actualSize.",
                )
            }
        }
    }

    private fun putCasAndRef(conn: Connection, logId: Long, sha: String, bytes: ByteArray, now: Long) {
        val written = cas.put(bytes, sha)
        if (sha !in objectGenerations) {
            val gen = ++nextGeneration
            objectGenerations[sha] = gen
            val sql = "INSERT INTO blob_objects (sha256, bytes, generation, storage_format, created) VALUES (?, ?, ?, ?, ?)"
            conn.prepareStatement(sql).use { ps ->
                ps.setBytes(1, written.shaBytes)
                ps.setLong(2, written.bytes)
                ps.setLong(3, gen)
                ps.setInt(4, LogSchema.BLOB_STORAGE_FORMAT_RAW)
                ps.setLong(5, now)
                ps.executeUpdate()
            }
        }
        conn.prepareStatement("INSERT OR IGNORE INTO blob_refs (log, sha256) VALUES (?, ?)").use { ps ->
            ps.setLong(1, logId)
            ps.setBytes(2, written.shaBytes)
            ps.executeUpdate()
        }
    }

    private fun writeMeta(conn: Connection, v1Meta: Map<String, String>, floor: Long, now: Long) {
        val merged = LinkedHashMap<String, String>()
        v1Meta.forEach { (key, value) ->
            if (key !in OVERRIDDEN_META_KEYS) merged[key] = value
        }
        merged.putIfAbsent(LogSchema.META_CREATED, now.toString())
        merged[LogSchema.META_SDK] = LOG_SDK_VERSION
        merged[META_FORMAT_VERSION] = LOG_FORMAT_VERSION.toString()
        merged[LogSchema.META_EPOCH] = UUID.randomUUID().toString()
        merged[LogSchema.META_LOG_ID_FLOOR] = floor.toString()
        merged[LogSchema.META_BLOB_GENERATION] = maxOf(1L, nextGeneration).toString()
        conn.prepareStatement("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)").use { ps ->
            merged.forEach { (key, value) ->
                ps.setString(1, key)
                ps.setString(2, value)
                ps.executeUpdate()
            }
        }
    }

    private fun checkpointTruncate(conn: Connection) {
        conn.createStatement().use { st ->
            st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use { rs ->
                if (rs.next()) {
                    val busy = rs.getLong(1)
                    val logPages = rs.getLong(2)
                    val ckptPages = rs.getLong(3)
                    if (busy != 0L || logPages != ckptPages) {
                        throw Format4MigrationException("Staged WAL checkpoint incomplete: busy=$busy log=$logPages ckpt=$ckptPages.")
                    }
                }
            }
        }
    }

    private fun finalizeStagingFiles(db: File) {
        cas.cleanTempFiles()
        val tmpDir = File(blobsDir, LogSchema.BLOBS_TMP_DIR)
        if (tmpDir.isDirectory && tmpDir.list().orEmpty().isEmpty()) tmpDir.delete()
        listOf("-wal", "-shm").forEach { suffix ->
            val side = File(stagingDir, LogSchema.DATABASE + suffix)
            if (side.isFile && side.length() == 0L) side.delete()
        }
        val wal = File(stagingDir, "${LogSchema.DATABASE}-wal")
        if (wal.exists() && wal.length() > 0L) {
            throw Format4MigrationException("Staged database WAL is non-empty (${wal.length()} bytes).")
        }
        syncFile(db)
        syncDir(blobsDir)
        syncDir(stagingDir)
    }

    private fun ensureDirectorySynced(dir: File) {
        if (dir.isDirectory) return
        val missing = generateSequence(dir.absoluteFile) { it.parentFile }.takeWhile { !it.exists() }.toList().asReversed()
        for (created in missing) {
            if (!created.mkdir() && !created.isDirectory) {
                throw Format4MigrationException("Cannot create staging directory ${created.path}.")
            }
            syncDir(created)
            created.parentFile?.let(syncDir)
        }
    }

    private fun PreparedStatement.bindRecord(row: RecordRow, dataText: String) {
        setLong(1, LogSchema.recordId(row.log, row.seq))
        setLong(2, row.t)
        setString(3, row.type)
        if (row.span == null) setNull(4, Types.VARCHAR) else setString(4, row.span)
        if (row.turn == null) setNull(5, Types.VARCHAR) else setString(5, row.turn)
        if (row.cause == null) setNull(6, Types.VARCHAR) else setString(6, row.cause)
        setInt(7, if (row.ign) 1 else 0)
        setString(8, dataText)
    }

    private fun countNewlyFolded(before: JsonObject, after: JsonObject): Int =
        countBlobRefNodes(after) - countBlobRefNodes(before)

    private fun countBlobRefNodes(element: kotlinx.serialization.json.JsonElement): Int = when (element) {
        is JsonObject -> if (cc.noharry.agent.runtime.log.records.BlobRefs.isReference(element)) 1 else element.values.sumOf(::countBlobRefNodes)
        is kotlinx.serialization.json.JsonArray -> element.sumOf(::countBlobRefNodes)
        else -> 0
    }

    private class RefoldedRow(
        val dataText: String,
        val newBlobs: Map<String, ByteArray>,
        val requiredRefs: Map<String, Long?>,
    )

    companion object {
        const val META_FORMAT_VERSION = "format_version"
        private val OVERRIDDEN_META_KEYS = setOf(
            LogSchema.META_EPOCH,
            LogSchema.META_BLOB_GENERATION,
            META_FORMAT_VERSION,
            "wal_sync",
        )
        private val WRITER_PRAGMAS = listOf(
            "PRAGMA synchronous = FULL",
            "PRAGMA wal_autocheckpoint = 0",
            "PRAGMA journal_size_limit = ${LogSchema.JOURNAL_SIZE_LIMIT}",
            "PRAGMA secure_delete = ON",
            "PRAGMA fullfsync = ON",
            "PRAGMA checkpoint_fullfsync = ON",
        )
    }
}
