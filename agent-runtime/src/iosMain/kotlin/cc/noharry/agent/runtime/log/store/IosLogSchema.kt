package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.platform.PlatformSha256
import cc.noharry.agent.runtime.log.isSha256Hex

/**
 * Format 4 session log SQLite schema constants, record-id encoding, and path conventions for iOS.
 * Matches `LogSchema` (Format 4, `user_version = 2`, `application_id = 0x41474C47`) table-for-table.
 */
object IosLogSchema {
    const val USER_VERSION: Int = 2
    const val LEGACY_USER_VERSION: Int = 1
    const val APPLICATION_ID: Int = 0x41474C47
    const val PAGE_SIZE: Int = 4096
    const val AUTO_VACUUM_INCREMENTAL: Int = 2
    const val SYNCHRONOUS_NORMAL: Int = 1
    const val SYNCHRONOUS_FULL: Int = 2
    const val JOURNAL_SIZE_LIMIT: Long = 16L * 1024L * 1024L
    const val BUSY_TIMEOUT_MILLIS: Int = 5_000
    const val PART_BYTES: Int = 256 * 1024
    const val PAGE_READ_BYTES: Int = 4 * 1024 * 1024

    const val DATABASE: String = "log.db"
    const val SALVAGE_DATABASE: String = "log.db.salvage"
    const val LOCK_FILE: String = "log.lock"
    const val BLOBS_DIR: String = "blobs"
    const val SALVAGE_BLOBS_DIR: String = "blobs.salvage"
    const val BLOBS_TMP_DIR: String = ".tmp"
    const val BLOB_STORAGE_FORMAT_RAW: Int = 1

    const val SEQ_BITS: Int = 40
    const val MAX_SEQ: Long = (1L shl SEQ_BITS) - 1L
    const val MAX_LOG: Long = (1L shl 23) - 1L

    const val META_CREATED: String = "created"
    const val META_SDK: String = "sdk"
    const val META_EPOCH: String = "epoch"
    const val META_LOG_ID_FLOOR: String = "log-id-floor"
    const val META_BLOB_GENERATION: String = "blob-generation"

    val TABLES: List<Pair<String, String>> = listOf(
        "logs" to "CREATE TABLE logs (log INTEGER PRIMARY KEY AUTOINCREMENT, thread TEXT UNIQUE, " +
            "created INTEGER NOT NULL, deleting INTEGER NOT NULL DEFAULT 0)",
        "records" to "CREATE TABLE records (id INTEGER PRIMARY KEY, t INTEGER NOT NULL, type TEXT NOT NULL, span TEXT, " +
            "turn TEXT, cause TEXT, ign INTEGER NOT NULL, data TEXT NOT NULL)",
        "blob_objects" to "CREATE TABLE blob_objects (sha256 BLOB PRIMARY KEY, bytes INTEGER NOT NULL, " +
            "generation INTEGER NOT NULL, storage_format INTEGER NOT NULL, created INTEGER NOT NULL) WITHOUT ROWID",
        "blob_refs" to "CREATE TABLE blob_refs (log INTEGER NOT NULL, sha256 BLOB NOT NULL, PRIMARY KEY (log, sha256)) " +
            "WITHOUT ROWID",
        "idx_blob_refs_sha" to "CREATE INDEX IF NOT EXISTS idx_blob_refs_sha ON blob_refs (sha256, log)",
        "blob_gc" to "CREATE TABLE blob_gc (sha256 BLOB NOT NULL, generation INTEGER NOT NULL, queued_at INTEGER NOT NULL, " +
            "PRIMARY KEY (sha256, generation)) WITHOUT ROWID",
        "snapshots" to "CREATE TABLE snapshots (log INTEGER NOT NULL, projection TEXT NOT NULL, part INTEGER NOT NULL, " +
            "version INTEGER NOT NULL, seq INTEGER NOT NULL, from_seq INTEGER NOT NULL, state BLOB NOT NULL, " +
            "PRIMARY KEY (log, projection, part)) WITHOUT ROWID",
        "indexes" to "CREATE TABLE indexes (name TEXT NOT NULL, log INTEGER NOT NULL, seq INTEGER NOT NULL, " +
            "state BLOB NOT NULL, PRIMARY KEY (name, log)) WITHOUT ROWID",
        "meta" to "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID",
    )

    fun recordId(log: Long, seq: Long): Long = (log shl SEQ_BITS) or seq

    fun idRange(log: Long): LongRange = recordId(log, 0L)..recordId(log, MAX_SEQ)

    fun logOf(id: Long): Long = id ushr SEQ_BITS

    fun seqOf(id: Long): Long = id and MAX_SEQ

    fun isSha256(value: String): Boolean = isSha256Hex(value)

    fun shaBytes(sha256: String): ByteArray {
        require(isSha256(sha256)) { "A blob is named by a lowercase hex SHA-256: $sha256" }
        return ByteArray(32) { index -> sha256.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }

    fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        bytes.forEach { byte -> append(HEX[(byte.toInt() ushr 4) and 0xf]).append(HEX[byte.toInt() and 0xf]) }
    }

    fun sha256Bytes(bytes: ByteArray): ByteArray = PlatformSha256.digest(bytes)

    fun sha256Hex(bytes: ByteArray): String = PlatformSha256.hex(bytes)

    fun databasePathInRoot(rootPath: String): String = joinStoragePath(rootPath, DATABASE)

    fun blobsDirForDatabase(databasePath: String): String {
        val parent = parentPathOf(databasePath)
        val fileName = fileNameOf(databasePath)
        val dirName = if (fileName == SALVAGE_DATABASE) SALVAGE_BLOBS_DIR else BLOBS_DIR
        return joinStoragePath(parent, dirName)
    }

    fun lockFileForDatabase(databasePath: String): String =
        joinStoragePath(parentPathOf(databasePath), LOCK_FILE)

    private const val HEX = "0123456789abcdef"
}

enum class IosStorageMode {
    WRITER,
    LOCKED,
    NEWER_FORMAT,
    NEEDS_MIGRATION,
}

data class IosLogRow(
    val log: Long,
    val thread: String?,
    val created: Long,
    val deleting: Boolean = false,
)

class IosBlobPut(
    val log: Long,
    val sha256: String,
    val bytes: ByteArray,
)

data class IosRecordRow(
    val log: Long,
    val seq: Long,
    val t: Long,
    val type: String,
    val span: String? = null,
    val turn: String? = null,
    val cause: String? = null,
    val ign: Boolean = false,
    val data: String,
)

class IosSnapshotRow(
    val log: Long,
    val projection: String,
    val part: Int,
    val version: Int,
    val seq: Long,
    val fromSeq: Long,
    val state: ByteArray,
)

data class IosSnapshotKey(val log: Long, val projection: String)

data class IosSnapshotPartKey(val log: Long, val projection: String, val part: Int)

class IosIndexRow(
    val name: String,
    val log: Long,
    val seq: Long,
    val state: ByteArray,
)

class IosCommitBatch(
    val newLogs: List<IosLogRow> = emptyList(),
    val blobs: List<IosBlobPut> = emptyList(),
    val rows: List<IosRecordRow> = emptyList(),
    val snapshots: List<IosSnapshotRow> = emptyList(),
    val indexes: List<IosIndexRow> = emptyList(),
    val deletions: List<Long> = emptyList(),
    val meta: Map<String, String?> = emptyMap(),
    val dropSnapshots: List<IosSnapshotKey> = emptyList(),
    val incrementalSnapshots: Set<IosSnapshotKey> = emptySet(),
    val dropSnapshotParts: List<IosSnapshotPartKey> = emptyList(),
    val syncFull: Boolean = true,
    val syncWal: Boolean = false,
) {
    val isEmpty: Boolean
        get() = !syncWal && newLogs.isEmpty() && blobs.isEmpty() && rows.isEmpty() && snapshots.isEmpty() &&
            indexes.isEmpty() && deletions.isEmpty() && meta.isEmpty() && dropSnapshots.isEmpty() &&
            dropSnapshotParts.isEmpty()
}

interface IosRowCursor : AutoCloseable {
    fun next(): IosRecordRow?

    override fun close() {}

    companion object {
        const val PAGE: Int = 256
    }
}

sealed class IosMaintenance {
    data class Checkpoint(val truncate: Boolean) : IosMaintenance()

    data class IncrementalVacuum(val pages: Int) : IosMaintenance()

    data object QuickCheck : IosMaintenance()

    data class GcBlobs(val sweepOrphans: Boolean = true) : IosMaintenance()
}

data class IosStorageByteStats(
    val sqliteBytes: Long = 0L,
    val casBlobBytes: Long = 0L,
)

class IosMaintenanceResult(
    val pages: Long = 0L,
    val problems: List<String> = emptyList(),
)

class IosStorageCorruptException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class IosSqliteException(
    val errorCode: Int,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

internal fun parentPathOf(path: String): String {
    val trimmed = path.trimEnd('/')
    val slash = trimmed.lastIndexOf('/')
    return when {
        slash < 0 -> "."
        slash == 0 -> "/"
        else -> trimmed.substring(0, slash)
    }
}

internal fun fileNameOf(path: String): String {
    val trimmed = path.trimEnd('/')
    val slash = trimmed.lastIndexOf('/')
    return if (slash < 0) trimmed else trimmed.substring(slash + 1)
}

internal fun joinStoragePath(dir: String, child: String): String {
    val cleanDir = dir.trimEnd('/')
    return if (cleanDir.isEmpty()) "/$child" else "$cleanDir/$child"
}
