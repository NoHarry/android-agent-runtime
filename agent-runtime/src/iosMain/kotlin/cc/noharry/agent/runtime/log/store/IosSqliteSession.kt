package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.platform.sqlite3.SQLITE_CORRUPT
import cc.noharry.agent.platform.sqlite3.SQLITE_DONE
import cc.noharry.agent.platform.sqlite3.SQLITE_NOTADB
import cc.noharry.agent.platform.sqlite3.SQLITE_NULL
import cc.noharry.agent.platform.sqlite3.SQLITE_OK
import cc.noharry.agent.platform.sqlite3.SQLITE_OPEN_CREATE
import cc.noharry.agent.platform.sqlite3.SQLITE_OPEN_FULLMUTEX
import cc.noharry.agent.platform.sqlite3.SQLITE_OPEN_READONLY
import cc.noharry.agent.platform.sqlite3.SQLITE_OPEN_READWRITE
import cc.noharry.agent.platform.sqlite3.SQLITE_ROW
import cc.noharry.agent.platform.sqlite3.agent_sqlite3_bind_blob_copy
import cc.noharry.agent.platform.sqlite3.agent_sqlite3_bind_text_copy
import cc.noharry.agent.platform.sqlite3.sqlite3_bind_int64
import cc.noharry.agent.platform.sqlite3.sqlite3_bind_null
import cc.noharry.agent.platform.sqlite3.sqlite3_clear_bindings
import cc.noharry.agent.platform.sqlite3.sqlite3_close_v2
import cc.noharry.agent.platform.sqlite3.sqlite3_column_blob
import cc.noharry.agent.platform.sqlite3.sqlite3_column_bytes
import cc.noharry.agent.platform.sqlite3.sqlite3_column_int64
import cc.noharry.agent.platform.sqlite3.sqlite3_column_text
import cc.noharry.agent.platform.sqlite3.sqlite3_column_type
import cc.noharry.agent.platform.sqlite3.sqlite3_errmsg
import cc.noharry.agent.platform.sqlite3.sqlite3_errstr
import cc.noharry.agent.platform.sqlite3.sqlite3_finalize
import cc.noharry.agent.platform.sqlite3.sqlite3_open_v2
import cc.noharry.agent.platform.sqlite3.sqlite3_prepare_v2
import cc.noharry.agent.platform.sqlite3.sqlite3_reset
import cc.noharry.agent.platform.sqlite3.sqlite3_step
import cnames.structs.sqlite3
import cnames.structs.sqlite3_stmt
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.memcpy

/**
 * Native Apple `libsqlite3` session wrapper for iOS targets.
 *
 * Guarantees deterministic statement finalization (`sqlite3_finalize` in `finally`), proper UTF-8/BLOB
 * binding via `SQLITE_TRANSIENT` copies, and mapping of `SQLITE_CORRUPT` / `SQLITE_NOTADB` to
 * [IosStorageCorruptException].
 */
@OptIn(ExperimentalForeignApi::class)
class IosSqliteSession private constructor(
    private val db: CPointer<sqlite3>,
    val path: String,
    val readOnly: Boolean,
) : AutoCloseable {
    private val closeLock = PlatformReentrantLock()
    private var closed = false

    fun begin() = execute("BEGIN IMMEDIATE")

    fun commit() = execute("COMMIT")

    fun rollback() {
        runCatching { execute("ROLLBACK") }
    }

    /** Configures standard iOS WAL, synchronous, foreign_keys, and busy_timeout pragmas. */
    fun configureDefaults(
        busyTimeoutMillis: Int = IosLogSchema.BUSY_TIMEOUT_MILLIS,
        synchronous: String = "NORMAL",
        enableWal: Boolean = !readOnly,
    ) {
        execute("PRAGMA busy_timeout = $busyTimeoutMillis")
        execute("PRAGMA foreign_keys = ON")
        if (enableWal) {
            val journal = text("PRAGMA journal_mode = WAL")
            check(journal.equals("wal", ignoreCase = true)) { "$path could not enter WAL mode ($journal)." }
            execute("PRAGMA synchronous = $synchronous")
        }
    }

    fun execute(sql: String) {
        ensureOpen()
        val stmt = prepareRaw(sql) ?: return
        try {
            stepToDone(stmt, sql)
        } finally {
            sqlite3_finalize(stmt)
        }
    }

    fun <T> query(sql: String, args: List<String> = emptyList(), read: (IosSqlRows) -> T): T {
        ensureOpen()
        val stmt = prepareRaw(sql) ?: error("Query SQL produced no statement: $sql")
        try {
            args.forEachIndexed { index, value -> bindText(db, stmt, index + 1, value) }
            return read(IosSqlRows(db, stmt))
        } finally {
            sqlite3_finalize(stmt)
        }
    }

    fun prepare(sql: String): IosSqlStatement {
        ensureOpen()
        val stmt = prepareRaw(sql) ?: error("Prepared SQL produced no statement: $sql")
        return IosSqlStatement(db, stmt, sql)
    }

    override fun close() {
        val shouldClose = closeLock.withLock {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (shouldClose) {
            sqlite3_close_v2(db)
        }
    }

    private fun ensureOpen() {
        closeLock.withLock { check(!closed) { "SQLite session for '$path' is closed." } }
    }

    private fun prepareRaw(sql: String): CPointer<sqlite3_stmt>? = memScoped {
        val stmtVar = alloc<CPointerVar<sqlite3_stmt>>()
        val rc = sqlite3_prepare_v2(db, sql, -1, stmtVar.ptr, null)
        if (rc != SQLITE_OK) {
            stmtVar.value?.let { sqlite3_finalize(it) }
            throw sqliteError(db, rc, "sqlite3_prepare_v2($sql)")
        }
        stmtVar.value
    }

    private fun stepToDone(stmt: CPointer<sqlite3_stmt>, sql: String) {
        while (true) {
            when (val rc = sqlite3_step(stmt)) {
                SQLITE_ROW -> continue
                SQLITE_DONE -> return
                else -> throw sqliteError(db, rc, "sqlite3_step($sql)")
            }
        }
    }

    companion object {
        fun openReadWrite(path: String): IosSqliteSession =
            open(path, readOnly = false)

        fun openReadOnly(path: String): IosSqliteSession =
            open(path, readOnly = true)

        fun open(path: String, readOnly: Boolean): IosSqliteSession = memScoped {
            require(path.isNotBlank()) { "SQLite database path must not be blank." }
            val dbVar = alloc<CPointerVar<sqlite3>>()
            val flags = if (readOnly) {
                SQLITE_OPEN_READONLY or SQLITE_OPEN_FULLMUTEX
            } else {
                SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE or SQLITE_OPEN_FULLMUTEX
            }
            val rc = sqlite3_open_v2(path, dbVar.ptr, flags, null)
            val handle = dbVar.value
            if (rc != SQLITE_OK || handle == null) {
                val failure = sqliteError(handle, rc, "sqlite3_open_v2($path)")
                if (handle != null) sqlite3_close_v2(handle)
                throw failure
            }
            IosSqliteSession(handle, path, readOnly)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
class IosSqlRows internal constructor(
    private val db: CPointer<sqlite3>,
    private val stmt: CPointer<sqlite3_stmt>,
) {
    fun next(): Boolean = when (val rc = sqlite3_step(stmt)) {
        SQLITE_ROW -> true
        SQLITE_DONE -> false
        else -> throw sqliteError(db, rc, "sqlite3_step")
    }

    fun isNull(column: Int): Boolean = sqlite3_column_type(stmt, column) == SQLITE_NULL

    fun long(column: Int): Long = sqlite3_column_int64(stmt, column)

    fun string(column: Int): String? {
        if (isNull(column)) return null
        val len = sqlite3_column_bytes(stmt, column)
        if (len <= 0) return ""
        val ptr = sqlite3_column_text(stmt, column) ?: return ""
        val out = ByteArray(len)
        out.usePinned { pinned -> memcpy(pinned.addressOf(0), ptr, len.convert()) }
        return out.decodeToString()
    }

    fun bytes(column: Int): ByteArray? {
        if (isNull(column)) return null
        val len = sqlite3_column_bytes(stmt, column)
        if (len <= 0) return ByteArray(0)
        val ptr = sqlite3_column_blob(stmt, column) ?: return ByteArray(0)
        val out = ByteArray(len)
        out.usePinned { pinned -> memcpy(pinned.addressOf(0), ptr, len.convert()) }
        return out
    }
}

@OptIn(ExperimentalForeignApi::class)
class IosSqlStatement internal constructor(
    private val db: CPointer<sqlite3>,
    private val stmt: CPointer<sqlite3_stmt>,
    private val sql: String,
) : AutoCloseable {
    private var closed = false

    fun bind(index: Int, value: Any?) {
        check(!closed) { "SQLite statement is closed." }
        when (value) {
            null -> checkBind(sqlite3_bind_null(stmt, index), index)
            is Long -> checkBind(sqlite3_bind_int64(stmt, index, value), index)
            is Int -> checkBind(sqlite3_bind_int64(stmt, index, value.toLong()), index)
            is String -> bindText(db, stmt, index, value)
            is ByteArray -> bindBlob(db, stmt, index, value)
            else -> throw IllegalArgumentException("Cannot bind value of type ${value::class.simpleName}.")
        }
    }

    fun execute() {
        check(!closed) { "SQLite statement is closed." }
        try {
            while (true) {
                when (val rc = sqlite3_step(stmt)) {
                    SQLITE_ROW -> continue
                    SQLITE_DONE -> return
                    else -> throw sqliteError(db, rc, "sqlite3_step($sql)")
                }
            }
        } finally {
            sqlite3_reset(stmt)
            sqlite3_clear_bindings(stmt)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        sqlite3_finalize(stmt)
    }

    private fun checkBind(rc: Int, index: Int) {
        if (rc != SQLITE_OK) throw sqliteError(db, rc, "sqlite3_bind($index)")
    }
}

fun IosSqliteSession.long(sql: String, args: List<String> = emptyList()): Long? =
    query(sql, args) { rows -> if (rows.next() && !rows.isNull(0)) rows.long(0) else null }

fun IosSqliteSession.text(sql: String, args: List<String> = emptyList()): String? =
    query(sql, args) { rows -> if (rows.next()) rows.string(0) else null }

fun IosSqliteSession.texts(sql: String, args: List<String> = emptyList()): List<String> =
    query(sql, args) { rows -> buildList { while (rows.next()) add(rows.string(0).orEmpty()) } }

inline fun <T> IosSqliteSession.withStatement(sql: String, block: (IosSqlStatement) -> T): T =
    prepare(sql).use(block)

@OptIn(ExperimentalForeignApi::class)
private fun bindText(db: CPointer<sqlite3>, stmt: CPointer<sqlite3_stmt>, index: Int, value: String) {
    val utf8 = value.encodeToByteArray()
    val rc = if (utf8.isEmpty()) {
        agent_sqlite3_bind_text_copy(stmt, index, null, 0)
    } else {
        utf8.usePinned { pinned ->
            agent_sqlite3_bind_text_copy(stmt, index, pinned.addressOf(0), utf8.size)
        }
    }
    if (rc != SQLITE_OK) throw sqliteError(db, rc, "sqlite3_bind_text($index)")
}

@OptIn(ExperimentalForeignApi::class)
private fun bindBlob(db: CPointer<sqlite3>, stmt: CPointer<sqlite3_stmt>, index: Int, value: ByteArray) {
    val rc = if (value.isEmpty()) {
        agent_sqlite3_bind_blob_copy(stmt, index, null, 0)
    } else {
        value.usePinned { pinned ->
            agent_sqlite3_bind_blob_copy(stmt, index, pinned.addressOf(0), value.size)
        }
    }
    if (rc != SQLITE_OK) throw sqliteError(db, rc, "sqlite3_bind_blob($index)")
}

@OptIn(ExperimentalForeignApi::class)
private fun sqliteError(db: CPointer<sqlite3>?, rc: Int, context: String): RuntimeException {
    val primary = rc and 0xFF
    val detail = db?.let { sqlite3_errmsg(it)?.toKString() }
        ?: sqlite3_errstr(rc)?.toKString()
        ?: "SQLite error $rc"
    val message = "$context failed ($rc): $detail"
    return if (primary == SQLITE_CORRUPT || primary == SQLITE_NOTADB) {
        IosStorageCorruptException(message)
    } else {
        IosSqliteException(rc, message)
    }
}
