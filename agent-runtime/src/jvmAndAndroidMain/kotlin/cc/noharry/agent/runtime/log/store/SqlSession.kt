package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.spi.InternalAgentRuntimeApi

/**
 * One SQLite connection as a driver hands it to [SqlLogStorage], used by one thread at a time. Numbers are written into
 * the SQL text; strings are bound ([query]'s args, [SqlStatement.bind]). A call that meets a corrupt database throws
 * [StorageCorruptException].
 */
@InternalAgentRuntimeApi
interface SqlSession {
    /** `BEGIN IMMEDIATE`. */
    fun begin()

    /** `COMMIT`; returns once the transaction is durable at the connection's `synchronous` level. */
    fun commit()

    /** `ROLLBACK`; a rollback when none is open, or one SQLite already did, is ignored. */
    fun rollback()

    /** Runs [sql] to its end, rows it returns included (most `PRAGMA`s return one). */
    fun execute(sql: String)

    /** Runs [sql] with [args] bound to its `?`s and hands its rows to [read]. */
    fun <T> query(sql: String, args: List<String> = emptyList(), read: (SqlRows) -> T): T

    /** A statement to run many times with other values; close it before the transaction ends. */
    fun prepare(sql: String): SqlStatement
}

/** The rows of a query, read forward; columns are numbered from 0. */
@InternalAgentRuntimeApi
interface SqlRows {
    fun next(): Boolean

    fun isNull(column: Int): Boolean

    fun long(column: Int): Long

    fun string(column: Int): String?

    fun bytes(column: Int): ByteArray?
}

/** A prepared statement: [bind] each `?` (from 1) to a Long, Int, String, ByteArray or null, then [execute]. */
@InternalAgentRuntimeApi
interface SqlStatement : AutoCloseable {
    fun bind(index: Int, value: Any?)

    fun execute()

    override fun close()
}

/** A test's hook on a commit: called before each row a transaction writes, by table, with the rows written so far. */
@InternalAgentRuntimeApi
fun interface StorageFaults {
    fun beforeWrite(table: String, written: Int)
}

/** The first column of the first row of [sql] as a Long; null when it has no row or the value is null. */
@InternalAgentRuntimeApi
fun SqlSession.long(sql: String, args: List<String> = emptyList()): Long? =
    query(sql, args) { rows -> if (rows.next() && !rows.isNull(0)) rows.long(0) else null }

/** The first column of the first row of [sql] as text; null when it has no row or the value is null. */
@InternalAgentRuntimeApi
fun SqlSession.text(sql: String, args: List<String> = emptyList()): String? =
    query(sql, args) { rows -> if (rows.next()) rows.string(0) else null }

/** The first column of every row of [sql] as text. */
@InternalAgentRuntimeApi
fun SqlSession.texts(sql: String, args: List<String> = emptyList()): List<String> = query(sql, args) { rows ->
    buildList { while (rows.next()) add(rows.string(0).orEmpty()) }
}

/** Runs [block] with a statement of [sql], closed afterwards. */
@InternalAgentRuntimeApi
inline fun <T> SqlSession.withStatement(sql: String, block: (SqlStatement) -> T): T = prepare(sql).use(block)
