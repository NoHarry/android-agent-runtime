package cc.noharry.agent.runtime.android.log

import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteStatement
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import cc.noharry.agent.runtime.log.store.CasBlobStore
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.SqlCommit
import cc.noharry.agent.runtime.log.store.SqlLogStorage
import cc.noharry.agent.runtime.log.store.SqlRows
import cc.noharry.agent.runtime.log.store.SqlSession
import cc.noharry.agent.runtime.log.store.SqlSetup
import cc.noharry.agent.runtime.log.store.SqlStatement
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import cc.noharry.agent.runtime.log.store.StorageFaults
import cc.noharry.agent.runtime.log.store.StorageMode
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The session log's database on the platform's SQLite (`docs/design/log-as-source-detail.md` 1.2, 1.8). One
 * [SQLiteDatabase] in WAL mode: its primary connection serves every transaction, which the writer begins with
 * `beginTransactionNonExclusive()` (`BEGIN IMMEDIATE`) on its own thread; reads outside transactions go to the pool's
 * other connections. The database is opened with an error handler that leaves a corrupt file where it is (the
 * framework's default deletes it), so the store can salvage it.
 */
internal class AndroidLogStorage private constructor(
    mode: StorageMode,
    database: SQLiteDatabase,
    private val opened: Map<String, String>,
    faults: StorageFaults?,
    cas: CasBlobStore,
    databaseFile: File,
    private val reopen: () -> SQLiteDatabase,
) : SqlLogStorage(mode, faults, cas, databaseFile) {
    private val writeLock = ReentrantLock()

    @Volatile
    private var db: SQLiteDatabase = database

    override fun <T> reading(block: (SqlSession) -> T): T = block(AndroidSession(db))

    /**
     * Runs [block] on the primary connection. When ending a transaction failed the database is opened again: when
     * `COMMIT` fails (a busy database), the framework hands its connection back to the pool with SQLite's transaction
     * still open, and every later `BEGIN` would fail; closing that connection rolls it back. Other failures (a statement,
     * a busy checkpoint) leave the connection as it was and the database open.
     */
    override fun <T> writing(block: (SqlSession) -> T): T {
        check(mode == StorageMode.WRITER) { "This storage only reads ($mode)." }
        return writeLock.withLock {
            val session = AndroidSession(db)
            try {
                block(session)
            } catch (failure: Exception) {
                if (session.endFailed) runCatching { reopenDatabase() }
                throw failure
            }
        }
    }

    private fun reopenDatabase() {
        val old = db
        db = reopen()
        runCatching { old.close() }
    }

    override fun settings(): Map<String, String> = opened

    override fun close() = db.close()

    /** Opens databases on the platform's SQLite; [faults] is a test's hook on commits. */
    class Factory(private val faults: StorageFaults? = null) : LogStorageFactory {
        override val name: String get() = NAME

        override fun onMainThread(): Boolean = android.os.Looper.getMainLooper().isCurrentThread

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            if (readOnly && !database.isFile) throw FileNotFoundException("${database.path} does not exist yet.")
            val cas = CasBlobStore(LogSchema.blobsDirForDatabase(database), ::syncDirectory)
            if (!readOnly && database.isFile) {
                probeNonWriter(database, cas)?.let { return it }
            }
            val db = corruptOr { openDatabase(database, readOnly) }
            try {
                val session = AndroidSession(db)
                val mode = if (readOnly) readMode(session, database) else openWriter(db, session, database, init, cas)
                val settings = if (mode == StorageMode.WRITER) readBack(session) else emptyMap()
                val reopen = {
                    openDatabase(database, readOnly).also { again -> if (!readOnly) applySettings(again, AndroidSession(again)) }
                }
                return AndroidLogStorage(mode, db, settings, faults, cas, database, reopen)
            } catch (failure: Throwable) {
                runCatching { db.close() }
                throw failure
            }
        }

        /**
         * Inspects an existing database read-only before opening read-write so a legacy v1 (`NEEDS_MIGRATION`) or
         * newer-format database is never modified by WAL initialization.
         */
        private fun probeNonWriter(database: File, cas: CasBlobStore): LogStorage? {
            val probe = corruptOr { openDatabase(database, readOnly = true) }
            try {
                val found = SqlSetup.inspect(AndroidSession(probe))
                if (found.isNew) {
                    probe.close()
                    return null
                }
                val mode = SqlSetup.modeOf(found, database)
                if (mode == StorageMode.WRITER) {
                    probe.close()
                    return null
                }
                return AndroidLogStorage(mode, probe, emptyMap(), faults, cas, database) { openDatabase(database, readOnly = true) }
            } catch (failure: Throwable) {
                runCatching { probe.close() }
                throw failure
            }
        }

        /**
         * `CREATE_IF_NECESSARY | ENABLE_WRITE_AHEAD_LOGGING | NO_LOCALIZED_COLLATORS` (the last so no `android_metadata`
         * table exists before `auto_vacuum` is set), `synchronous` FULL through the open parameters from API 28; read
         * only with `OPEN_READONLY`.
         */
        private fun openDatabase(file: File, readOnly: Boolean): SQLiteDatabase {
            val flags = if (readOnly) {
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            } else {
                SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val params = SQLiteDatabase.OpenParams.Builder().setOpenFlags(flags).setErrorHandler(KEEP_CORRUPT_FILE)
                if (!readOnly) params.setSynchronousMode("FULL")
                return SQLiteDatabase.openDatabase(file, params.build())
            }
            return SQLiteDatabase.openDatabase(file.path, null, flags, KEEP_CORRUPT_FILE)
        }

        /** The writing database's settings (1.8) and, when it is new, its creation; what it opens as. */
        private fun openWriter(
            db: SQLiteDatabase,
            session: AndroidSession,
            database: File,
            init: () -> CommitBatch,
            cas: CasBlobStore,
        ): StorageMode {
            val found = SqlSetup.inspect(session)
            if (found.isNew) {
                // The WAL flag wrote the header on open; only VACUUM of the empty file makes auto-vacuum incremental.
                session.execute("PRAGMA auto_vacuum = ${LogSchema.AUTO_VACUUM_INCREMENTAL}")
                session.execute("VACUUM")
            }
            applySettings(db, session)
            if (!found.isNew) return SqlSetup.modeOf(found, database)
            SqlCommit.create(session, init(), cas)
            return StorageMode.WRITER
        }

        /**
         * `synchronous`, `wal_autocheckpoint`, `journal_size_limit` and `secure_delete` on the primary connection now
         * (a pragma's setting is applied where it is prepared, which for a pragma is the primary connection), and from
         * API 33 on every connection the pool opens later. Before API 33 the framework runs a per-connection pragma as a
         * statement that must not return a row, and three of these return one: the pool logs the failure, closes the
         * connection and keeps the statement, so every connection it opens afterwards fails. Every transaction checks
         * `synchronous` again (1.7).
         */
        private fun applySettings(db: SQLiteDatabase, session: AndroidSession) {
            CONNECTION_SETTINGS.forEach(session::execute)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                CONNECTION_SETTINGS.forEach { sql -> runCatching { db.execPerConnectionSQL(sql, null) } }
            }
        }

        private fun readMode(session: AndroidSession, database: File): StorageMode {
            val found = SqlSetup.inspect(session)
            if (found.isNew) throw FileNotFoundException("${database.path} has not been created yet.")
            return when (val mode = SqlSetup.modeOf(found, database)) {
                StorageMode.NEWER_FORMAT, StorageMode.NEEDS_MIGRATION -> mode
                else -> StorageMode.LOCKED
            }
        }

        /** The settings as the primary connection has them: read inside a transaction, which runs on it. */
        private fun readBack(session: AndroidSession): Map<String, String> {
            session.begin()
            try {
                return SqlSetup.settings(session) + ("api_level" to Build.VERSION.SDK_INT.toString())
            } finally {
                session.rollback()
            }
        }

        /** fsync of [dir] through an `O_RDONLY` descriptor; desugared `java.nio` cannot open a directory. */
        override fun syncDirectory(dir: File) {
            try {
                val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
                try {
                    Os.fsync(fd)
                } finally {
                    Os.close(fd)
                }
            } catch (e: ErrnoException) {
                throw IOException("Cannot sync the directory ${dir.path}.", e)
            }
        }
    }

    companion object {
        const val NAME = "android"

        private val CONNECTION_SETTINGS = listOf(
            "PRAGMA synchronous = FULL",
            "PRAGMA wal_autocheckpoint = 0",
            "PRAGMA journal_size_limit = ${LogSchema.JOURNAL_SIZE_LIMIT}",
            "PRAGMA secure_delete = ON",
        )

        /** Leaves a corrupt database where it is; the framework's default handler deletes the file. */
        private val KEEP_CORRUPT_FILE = DatabaseErrorHandler { }
    }
}

/** The factory `agent-runtime` finds by name on ART (`LogStorageDrivers`); the consumer rules keep it. */
internal class AndroidLogStorageFactory : LogStorageFactory by AndroidLogStorage.Factory()

/** A [SQLiteDatabase] as a [SqlSession]; transactions belong to the calling thread. */
internal class AndroidSession(private val db: SQLiteDatabase) : SqlSession {
    /** Whether ending a transaction (its `COMMIT` or `ROLLBACK`) failed: the connection may hold it open still. */
    var endFailed = false
        private set

    override fun begin() = corruptOr { db.beginTransactionNonExclusive() }

    override fun commit() = corruptOr {
        db.setTransactionSuccessful()
        try {
            db.endTransaction()
        } catch (failure: RuntimeException) {
            endFailed = true
            throw failure
        }
    }

    override fun rollback() {
        try {
            if (db.inTransaction()) db.endTransaction()
        } catch (_: RuntimeException) {
            // SQLite may have rolled back by itself (1.7); if not, the connection is opened again.
            endFailed = true
        }
    }

    /** A pragma through a query, which steps it to its end whatever it returns; anything else through `execSQL`. */
    override fun execute(sql: String) = corruptOr {
        if (sql.trimStart().startsWith("PRAGMA", ignoreCase = true)) {
            db.rawQuery(sql, null).use { cursor -> while (cursor.moveToNext()) Unit }
        } else {
            db.execSQL(sql)
        }
    }

    override fun <T> query(sql: String, args: List<String>, read: (SqlRows) -> T): T = corruptOr {
        db.rawQuery(sql, args.toTypedArray()).use { cursor -> read(CursorRows(cursor)) }
    }

    override fun prepare(sql: String): SqlStatement = AndroidStatement(corruptOr { db.compileStatement(sql) })
}

private class CursorRows(private val cursor: Cursor) : SqlRows {
    override fun next(): Boolean = corruptOr { cursor.moveToNext() }

    override fun isNull(column: Int): Boolean = cursor.isNull(column)

    override fun long(column: Int): Long = cursor.getLong(column)

    override fun string(column: Int): String? = cursor.getString(column)

    override fun bytes(column: Int): ByteArray? = cursor.getBlob(column)
}

private class AndroidStatement(private val statement: SQLiteStatement) : SqlStatement {
    override fun bind(index: Int, value: Any?) {
        when (value) {
            null -> statement.bindNull(index)
            is Long -> statement.bindLong(index, value)
            is Int -> statement.bindLong(index, value.toLong())
            is String -> statement.bindString(index, value)
            is ByteArray -> statement.bindBlob(index, value)
            else -> throw IllegalArgumentException("Cannot bind ${value::class.java.name}")
        }
    }

    override fun execute() = corruptOr { statement.execute() }

    override fun close() = statement.close()
}

/** Runs [block], turning the platform's corruption exception (`SQLITE_CORRUPT`, `SQLITE_NOTADB`) into the store's. */
private inline fun <T> corruptOr(block: () -> T): T = try {
    block()
} catch (e: SQLiteDatabaseCorruptException) {
    throw StorageCorruptException(e.message ?: "corrupt", e)
}
