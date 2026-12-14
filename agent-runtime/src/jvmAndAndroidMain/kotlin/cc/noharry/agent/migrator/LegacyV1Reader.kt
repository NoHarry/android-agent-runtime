package cc.noharry.agent.migrator

import cc.noharry.agent.runtime.log.DecodedRow
import cc.noharry.agent.runtime.log.LogCodec
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.RecordRow
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.Properties

/** Strict read-only snapshot reader for legacy v1 (Format 3) SQLite session log databases. */
internal class LegacyV1Reader private constructor(
    private val connection: Connection,
    val database: File,
) : AutoCloseable {
    val userVersion: Long = queryLong("PRAGMA user_version") ?: 0L

    fun quickCheckOk(): Boolean = queryStrings("PRAGMA quick_check") == listOf("ok")

    fun metaEntries(): Map<String, String> = buildMap {
        connection.createStatement().use { st ->
            st.executeQuery("SELECT key, value FROM meta ORDER BY key").use { rs ->
                while (rs.next()) put(rs.getString(1).orEmpty(), rs.getString(2).orEmpty())
            }
        }
    }

    fun liveLogs(): List<LogRow> = buildList {
        connection.createStatement().use { st ->
            st.executeQuery("SELECT log, thread, created, deleting FROM logs WHERE deleting = 0 ORDER BY log").use { rs ->
                while (rs.next()) add(LogRow(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4) != 0L))
            }
        }
    }

    fun lastLogId(meta: Map<String, String>): Long {
        val maxLog = queryLong("SELECT max(log) FROM logs") ?: -1L
        val floor = meta[LogSchema.META_LOG_ID_FLOOR]?.toLongOrNull() ?: -1L
        val hasSeq = queryLong("SELECT 1 FROM sqlite_master WHERE name = 'sqlite_sequence'") != null
        val seq = if (hasSeq) queryLong("SELECT seq FROM sqlite_sequence WHERE name = 'logs'") ?: -1L else -1L
        return maxOf(maxLog, floor, seq)
    }

    fun blobHashes(logId: Long): List<String> = buildList {
        connection.prepareStatement("SELECT lower(hex(sha256)) FROM blob_refs WHERE log = ? ORDER BY sha256").use { ps ->
            ps.setLong(1, logId)
            ps.executeQuery().use { rs -> while (rs.next()) add(rs.getString(1)) }
        }
    }

    fun readBlob(logId: Long, sha256: String): ByteArray? {
        if (!LogSchema.isSha256(sha256)) return null
        val key = LogSchema.shaBytes(sha256)
        if (!holdsBlobRef(logId, key)) return null
        val parts = readBlobParts(key)
        val joined = LogSchema.join(parts)
            ?: throw Format4MigrationException("Legacy v1 blob $sha256 for log $logId has missing or invalid parts.")
        val actual = LogSchema.sha256Hex(joined)
        if (actual != sha256) {
            throw Format4MigrationException("Legacy v1 blob $sha256 for log $logId failed SHA-256 verification (found $actual).")
        }
        return joined
    }

    fun blobSource(logId: Long): BlobSource = BlobSource { sha -> readBlob(logId, sha) }

    fun records(logId: Long): List<RecordRow> = buildList {
        val range = LogSchema.idRange(logId)
        val sql = "SELECT id, t, type, span, turn, cause, ign, data FROM records WHERE id BETWEEN ? AND ? ORDER BY id"
        connection.prepareStatement(sql).use { ps ->
            ps.setLong(1, range.first)
            ps.setLong(2, range.last)
            ps.executeQuery().use { rs -> while (rs.next()) add(rs.toRecordRow()) }
        }
    }

    fun decodedRecords(logId: Long): List<LogRecord> = records(logId).map { row ->
        when (val decoded = LogCodec.read(row)) {
            is DecodedRow.Record -> decoded.record
            is DecodedRow.Corrupt -> throw Format4MigrationException("Legacy log $logId seq ${row.seq} corrupt: ${decoded.reason}")
            is DecodedRow.Newer -> throw Format4MigrationException("Legacy log $logId seq ${row.seq} newer format: ${decoded.reason}")
        }
    }

    override fun close() {
        runCatching { connection.close() }
    }

    private fun holdsBlobRef(logId: Long, key: ByteArray): Boolean =
        connection.prepareStatement("SELECT 1 FROM blob_refs WHERE log = ? AND sha256 = ?").use { ps ->
            ps.setLong(1, logId)
            ps.setBytes(2, key)
            ps.executeQuery().use { it.next() }
        }

    private fun readBlobParts(key: ByteArray): List<Pair<Int, ByteArray>> = buildList {
        connection.prepareStatement("SELECT part, bytes FROM blobs WHERE sha256 = ? ORDER BY part").use { ps ->
            ps.setBytes(1, key)
            ps.executeQuery().use { rs ->
                while (rs.next()) add(rs.getInt(1) to (rs.getBytes(2) ?: ByteArray(0)))
            }
        }
    }

    private fun queryLong(sql: String): Long? = connection.createStatement().use { st ->
        st.executeQuery(sql).use { rs -> if (rs.next() && rs.getObject(1) != null) rs.getLong(1) else null }
    }

    private fun queryStrings(sql: String): List<String> = buildList {
        connection.createStatement().use { st ->
            st.executeQuery(sql).use { rs -> while (rs.next()) add(rs.getString(1).orEmpty()) }
        }
    }

    companion object {
        private const val SQLITE_OPEN_READONLY = "1"

        fun open(root: File): LegacyV1Reader {
            val db = File(root, LogSchema.DATABASE)
            if (!db.isFile) throw Format4MigrationException("Session log database does not exist: ${db.path}")
            val connection = openReadOnlyConnection(db)
            try {
                val appId = queryLongOn(connection, "PRAGMA application_id") ?: 0L
                if (appId != LogSchema.APPLICATION_ID.toLong()) {
                    throw Format4MigrationException("${db.path} is not a session log database (application_id=$appId).")
                }
                return LegacyV1Reader(connection, db)
            } catch (failure: Throwable) {
                runCatching { connection.close() }
                throw failure
            }
        }

        internal fun openReadOnlyConnection(db: File): Connection {
            runCatching { Class.forName(JdbcLogStorage.DRIVER_CLASS) }
            val props = Properties().apply { setProperty("open_mode", SQLITE_OPEN_READONLY) }
            val conn = DriverManager.getConnection("jdbc:sqlite:${db.absolutePath}", props)
            try {
                conn.createStatement().use { st ->
                    st.execute("PRAGMA query_only = 1")
                    st.execute("BEGIN")
                }
                return conn
            } catch (failure: Throwable) {
                runCatching { conn.close() }
                throw failure
            }
        }

        private fun queryLongOn(connection: Connection, sql: String): Long? = connection.createStatement().use { st ->
            st.executeQuery(sql).use { rs -> if (rs.next() && rs.getObject(1) != null) rs.getLong(1) else null }
        }

        private fun ResultSet.toRecordRow(): RecordRow {
            val id = getLong(1)
            return RecordRow(
                log = LogSchema.logOf(id),
                seq = LogSchema.seqOf(id),
                t = getLong(2),
                type = getString(3).orEmpty(),
                span = getString(4),
                turn = getString(5),
                cause = getString(6),
                ign = getLong(7) != 0L,
                data = getString(8).orEmpty(),
            )
        }
    }
}
