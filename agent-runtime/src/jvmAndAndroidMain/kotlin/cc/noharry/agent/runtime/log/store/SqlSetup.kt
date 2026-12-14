package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.spi.InternalAgentRuntimeApi
import java.io.File

/**
 * Opening a log database, the same for every SQL driver (`docs/design/log-as-source-detail.md` 1.8, 1.10 step 3): what
 * the file holds, the settings a new database needs before its first table, the checks of `application_id` and
 * `user_version`, and the settings read back for diagnostics.
 */
@InternalAgentRuntimeApi
object SqlSetup {
    /** What a database holds: its `application_id`, `user_version` and number of tables. */
    @InternalAgentRuntimeApi
    class Found(val applicationId: Long, val userVersion: Long, val tables: Long) {
        /** A database nothing has been created in. */
        val isNew: Boolean get() = userVersion == 0L && tables == 0L
    }

    fun inspect(session: SqlSession): Found = Found(
        applicationId = session.long("PRAGMA application_id") ?: 0,
        userVersion = session.long("PRAGMA user_version") ?: 0,
        tables = session.long("SELECT count(*) FROM sqlite_master") ?: 0,
    )

    /**
     * What a database that is not new opens as: [StorageMode.WRITER] for this schema, [StorageMode.NEWER_FORMAT] for a
     * newer one, or [StorageMode.NEEDS_MIGRATION] for legacy schema v1 (left untouched for offline migration). Throws,
     * naming [file], for another application's database or an unrecognized legacy schema.
     */
    fun modeOf(found: Found, file: File): StorageMode {
        check(found.applicationId == LogSchema.APPLICATION_ID.toLong()) {
            "${file.path} is not a session log database (application_id ${found.applicationId}); it is left as it is."
        }
        return when {
            found.userVersion > LogSchema.USER_VERSION -> StorageMode.NEWER_FORMAT
            found.userVersion == LogSchema.USER_VERSION.toLong() -> StorageMode.WRITER
            found.userVersion == LogSchema.LEGACY_USER_VERSION.toLong() -> StorageMode.NEEDS_MIGRATION
            else -> error("${file.path} has schema ${found.userVersion}, which no migration knows.")
        }
    }

    /** Before anything else is written to a new database: its page size and incremental auto-vacuum. */
    fun prepareNew(session: SqlSession) {
        session.execute("PRAGMA page_size = ${LogSchema.PAGE_SIZE}")
        session.execute("PRAGMA auto_vacuum = ${LogSchema.AUTO_VACUUM_INCREMENTAL}")
    }

    /**
     * Makes a new database's auto-vacuum incremental when its journal mode was set first (the platform's WAL flag
     * writes the header on open, after which only `VACUUM` of the empty file changes it).
     */
    fun ensureIncrementalVacuum(session: SqlSession) {
        if (session.long("PRAGMA auto_vacuum") == LogSchema.AUTO_VACUUM_INCREMENTAL.toLong()) return
        session.execute("PRAGMA auto_vacuum = ${LogSchema.AUTO_VACUUM_INCREMENTAL}")
        session.execute("VACUUM")
    }

    /** The writing connection's settings as SQLite reports them (1.8), and the library's version. */
    fun settings(session: SqlSession): Map<String, String> = buildMap {
        SETTINGS.forEach { name -> runCatching { session.text("PRAGMA $name") }.getOrNull()?.let { put(name, it) } }
        session.text("SELECT sqlite_version()")?.let { put("sqlite_version", it) }
    }

    /** The settings read back at open; `synchronous` is also checked at every commit. */
    val SETTINGS = listOf(
        "journal_mode", "synchronous", "wal_autocheckpoint", "journal_size_limit", "page_size", "auto_vacuum",
        "secure_delete", "busy_timeout",
    )
}
