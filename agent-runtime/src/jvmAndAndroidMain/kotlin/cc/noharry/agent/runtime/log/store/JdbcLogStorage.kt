package cc.noharry.agent.runtime.log.store

import java.io.File
import java.io.FileNotFoundException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.util.Properties
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The log's database through `java.sql` (`docs/design/log-as-source-detail.md` 1.2, 1.8), for a plain JVM with the
 * SQLite JDBC driver (`org.xerial:sqlite-jdbc`) on the classpath. It names no driver class: it opens a `jdbc:sqlite:`
 * URL through [DriverManager]. One writing connection (auto-commit on; it sends `BEGIN IMMEDIATE`, `COMMIT` and
 * `ROLLBACK` itself) and [READERS] reading connections with `query_only`, each used by one thread at a time.
 */
internal class JdbcLogStorage private constructor(
    mode: StorageMode,
    private val writer: Connection?,
    private val readers: ArrayBlockingQueue<Connection>,
    private val opened: Map<String, String>,
    faults: StorageFaults?,
    cas: CasBlobStore,
    database: File,
) : SqlLogStorage(mode, faults, cas, database) {
    private val writeLock = ReentrantLock()
    private val all = listOfNotNull(writer) + readers.toList()

    override fun <T> reading(block: (SqlSession) -> T): T {
        val connection = readers.take()
        try {
            return block(JdbcSession(connection))
        } finally {
            readers.put(connection)
        }
    }

    override fun <T> writing(block: (SqlSession) -> T): T {
        val connection = checkNotNull(writer) { "This storage only reads ($mode)." }
        return writeLock.withLock { block(JdbcSession(connection)) }
    }

    override fun settings(): Map<String, String> = opened

    override fun close() {
        all.forEach { connection -> runCatching { connection.close() } }
    }

    /** Opens databases with the JDBC driver; [faults] is a test's hook on commits. */
    class Factory(private val faults: StorageFaults? = null) : LogStorageFactory {
        override val name: String get() = NAME

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val opened = ArrayList<Connection>()
            try {
                return openAll(database, readOnly, init, opened)
            } catch (failure: Throwable) {
                opened.forEach { runCatching { it.close() } }
                throw failure
            }
        }

        private fun openAll(database: File, readOnly: Boolean, init: () -> CommitBatch, opened: MutableList<Connection>): LogStorage {
            if (readOnly && !database.isFile) throw FileNotFoundException("${database.path} does not exist yet.")
            val cas = CasBlobStore(LogSchema.blobsDirForDatabase(database), ::syncDirectory)
            val url = "jdbc:sqlite:${database.path}"
            if (database.isFile) {
                probeExisting(url, database, readOnly, cas, opened)?.let { return it }
            }
            var mode = StorageMode.LOCKED
            var settings = emptyMap<String, String>()
            val writer = if (readOnly) null else connect(url, opened).also { connection ->
                val session = JdbcSession(connection)
                mode = openWriter(session, database, init, cas)
                if (mode == StorageMode.WRITER) settings = SqlSetup.settings(session)
            }
            val readers = openReaders(url, opened, first = null)
            if (writer == null) mode = readMode(JdbcSession(readers.peek()), database)
            if (mode != StorageMode.WRITER && writer != null) {
                opened.remove(writer)
                writer.close()
            }
            return JdbcLogStorage(mode, writer.takeIf { mode == StorageMode.WRITER }, readers, settings, faults, cas, database)
        }

        private fun probeExisting(
            url: String,
            database: File,
            readOnly: Boolean,
            cas: CasBlobStore,
            opened: MutableList<Connection>,
        ): LogStorage? {
            val probe = connectReadOnly(url, opened).also(::configureReader)
            val found = SqlSetup.inspect(JdbcSession(probe))
            if (found.isNew) {
                if (readOnly) throw FileNotFoundException("${database.path} has not been created yet.")
                opened.remove(probe)
                probe.close()
                return null
            }
            val probedMode = SqlSetup.modeOf(found, database)
            val finalMode = when {
                probedMode == StorageMode.NEEDS_MIGRATION || probedMode == StorageMode.NEWER_FORMAT -> probedMode
                readOnly -> StorageMode.LOCKED
                else -> null
            }
            if (finalMode != null) {
                val readers = openReaders(url, opened, first = probe)
                return JdbcLogStorage(finalMode, null, readers, emptyMap(), faults, cas, database)
            }
            opened.remove(probe)
            probe.close()
            return null
        }

        private fun openReaders(url: String, opened: MutableList<Connection>, first: Connection?): ArrayBlockingQueue<Connection> {
            val readers = ArrayBlockingQueue<Connection>(READERS)
            if (first != null) readers.put(first)
            val remaining = if (first != null) READERS - 1 else READERS
            repeat(remaining) { readers.put(connectReadOnly(url, opened).also(::configureReader)) }
            return readers
        }

        /** Sets the writing connection up (1.8) and creates the database when it is new; returns what it opens as. */
        private fun openWriter(session: JdbcSession, database: File, init: () -> CommitBatch, cas: CasBlobStore): StorageMode {
            session.execute("PRAGMA busy_timeout = ${LogSchema.BUSY_TIMEOUT_MILLIS}")
            val found = SqlSetup.inspect(session)
            if (!found.isNew) {
                val mode = SqlSetup.modeOf(found, database)
                if (mode != StorageMode.WRITER) return mode
            } else {
                SqlSetup.prepareNew(session)
            }
            val journal = session.text("PRAGMA journal_mode = WAL")
            check(journal.equals("wal", ignoreCase = true)) { "${database.path} could not enter WAL mode ($journal)." }
            WRITER_SETTINGS.forEach(session::execute)
            if (found.isNew) {
                SqlSetup.ensureIncrementalVacuum(session)
                SqlCommit.create(session, init(), cas)
            }
            return StorageMode.WRITER
        }

        private fun readMode(session: JdbcSession, database: File): StorageMode {
            val found = SqlSetup.inspect(session)
            if (found.isNew) throw FileNotFoundException("${database.path} has not been created yet.")
            return when (val mode = SqlSetup.modeOf(found, database)) {
                StorageMode.NEWER_FORMAT, StorageMode.NEEDS_MIGRATION -> mode
                else -> StorageMode.LOCKED
            }
        }

        private fun configureReader(connection: Connection) {
            val session = JdbcSession(connection)
            session.execute("PRAGMA busy_timeout = ${LogSchema.BUSY_TIMEOUT_MILLIS}")
            session.execute("PRAGMA query_only = 1")
        }

        private fun connect(url: String, opened: MutableList<Connection>): Connection =
            corruptOr { DriverManager.getConnection(url) }.also { opened += it }

        private fun connectReadOnly(url: String, opened: MutableList<Connection>): Connection {
            val props = Properties().apply { setProperty("open_mode", SQLITE_OPEN_READONLY) }
            return corruptOr { DriverManager.getConnection(url, props) }.also { opened += it }
        }

        /** fsync of [dir]'s entries; Windows opens no directory and keeps its entries without it. */
        override fun syncDirectory(dir: File) {
            if (System.getProperty("os.name").orEmpty().startsWith("Windows")) return
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
    }

    companion object {
        const val NAME = "jdbc"
        const val READERS = 2

        /** The class that makes the SQLite JDBC driver available; [DriverManager] finds it by itself. */
        const val DRIVER_CLASS = "org.sqlite.JDBC"

        private const val SQLITE_OPEN_READONLY = "1"

        private val WRITER_SETTINGS = listOf(
            "PRAGMA synchronous = FULL",
            "PRAGMA wal_autocheckpoint = 0",
            "PRAGMA journal_size_limit = ${LogSchema.JOURNAL_SIZE_LIMIT}",
            "PRAGMA secure_delete = ON",
            "PRAGMA fullfsync = ON",
            "PRAGMA checkpoint_fullfsync = ON",
        )
    }
}

/** A JDBC connection as a [SqlSession]; tests reach a database through one too. */
internal class JdbcSession(private val connection: Connection) : SqlSession {
    override fun begin() = execute("BEGIN IMMEDIATE")

    override fun commit() = execute("COMMIT")

    override fun rollback() {
        try {
            connection.createStatement().use { it.execute("ROLLBACK") }
        } catch (_: SQLException) {
            // None was open, or SQLite rolled back by itself (1.7).
        }
    }

    override fun execute(sql: String) {
        corruptOr {
            connection.createStatement().use { statement ->
                if (statement.execute(sql)) statement.resultSet.use { rows -> while (rows.next()) Unit }
            }
        }
    }

    override fun <T> query(sql: String, args: List<String>, read: (SqlRows) -> T): T = corruptOr {
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, arg -> statement.setString(index + 1, arg) }
            statement.executeQuery().use { rows -> read(JdbcRows(rows)) }
        }
    }

    override fun prepare(sql: String): SqlStatement = JdbcStatement(corruptOr { connection.prepareStatement(sql) })
}

private class JdbcRows(private val rows: ResultSet) : SqlRows {
    override fun next(): Boolean = corruptOr { rows.next() }

    override fun isNull(column: Int): Boolean = rows.getObject(column + 1) == null

    override fun long(column: Int): Long = rows.getLong(column + 1)

    override fun string(column: Int): String? = rows.getString(column + 1)

    override fun bytes(column: Int): ByteArray? = rows.getBytes(column + 1)
}

private class JdbcStatement(private val statement: PreparedStatement) : SqlStatement {
    override fun bind(index: Int, value: Any?) {
        when (value) {
            null -> statement.setNull(index, Types.NULL)
            is Long -> statement.setLong(index, value)
            is Int -> statement.setLong(index, value.toLong())
            is String -> statement.setString(index, value)
            is ByteArray -> statement.setBytes(index, value)
            else -> throw IllegalArgumentException("Cannot bind ${value::class.java.name}")
        }
    }

    override fun execute() {
        corruptOr { statement.executeUpdate() }
    }

    override fun close() = statement.close()
}

/** Runs [block], turning SQLite's `SQLITE_CORRUPT` (11) and `SQLITE_NOTADB` (26) into [StorageCorruptException]. */
private inline fun <T> corruptOr(block: () -> T): T = try {
    block()
} catch (e: SQLException) {
    val code = e.errorCode and 0xff
    if (code == SQLITE_CORRUPT || code == SQLITE_NOTADB) throw StorageCorruptException(e.message ?: "corrupt", e)
    throw e
}

private const val SQLITE_CORRUPT = 11
private const val SQLITE_NOTADB = 26
