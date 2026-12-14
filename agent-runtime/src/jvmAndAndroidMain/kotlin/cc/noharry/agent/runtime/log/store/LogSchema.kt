package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.spi.InternalAgentRuntimeApi
import java.io.File
import java.security.MessageDigest

/**
 * The database of a storage root (`docs/design/log-as-source-detail.md` 1.3, 1.8): its schema, as every driver creates
 * it and as `log-catalog.txt` lists it, and what the drivers share.
 */
@InternalAgentRuntimeApi
object LogSchema {
    /** The schema's version (`PRAGMA user_version`); each additive change is a step with a migration (1.10). */
    const val USER_VERSION = 2

    /** Legacy 0.6.x inline-blob schema version requiring explicit offline migration. */
    const val LEGACY_USER_VERSION = 1

    /** `PRAGMA application_id`: 'AGLG'. */
    const val APPLICATION_ID = 0x41474C47

    const val PAGE_SIZE = 4096

    /** `PRAGMA auto_vacuum` INCREMENTAL. */
    const val AUTO_VACUUM_INCREMENTAL = 2

    /** `PRAGMA synchronous` NORMAL, used only for initial empty-thread creation commits (D12). */
    const val SYNCHRONOUS_NORMAL = 1

    /** `PRAGMA synchronous` FULL, which every durable transaction checks on its own connection (1.7). */
    const val SYNCHRONOUS_FULL = 2

    const val JOURNAL_SIZE_LIMIT = 16L * 1024 * 1024
    const val BUSY_TIMEOUT_MILLIS = 5_000

    /** Blob bytes and snapshot states are kept in parts of this size, the last one shorter. */
    const val PART_BYTES = 256 * 1024

    /** The database file of a root, and its WAL and shared-memory files beside it. */
    const val DATABASE = "log.db"
    const val SALVAGE_DATABASE = "log.db.salvage"
    val DATABASE_FILES = listOf(DATABASE, "$DATABASE-wal", "$DATABASE-shm")

    /** Directory layout for the content-addressed blob store beside [DATABASE]. */
    const val BLOBS_DIR = "blobs"
    const val SALVAGE_BLOBS_DIR = "blobs.salvage"
    const val BLOBS_TMP_DIR = ".tmp"

    /** `blob_objects.storage_format` value for raw uncompressed CAS files. */
    const val BLOB_STORAGE_FORMAT_RAW = 1

    /** Each table and index, in creation order, by name. */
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

    /** The schema as `log-catalog.txt` ends with it (10.2): versions, settings, then each table and index. */
    fun catalogue(): List<String> = buildList {
        add("user_version $USER_VERSION")
        add("application_id 0x" + APPLICATION_ID.toString(16).uppercase())
        add("page_size $PAGE_SIZE")
        add("auto_vacuum INCREMENTAL")
        TABLES.forEach { (name, ddl) -> add("$name $ddl") }
    }

    /** The `records.id` of [seq] in [log]: a log's records are one contiguous key range (1.3). */
    fun recordId(log: Long, seq: Long): Long = (log shl SEQ_BITS) or seq

    /** The first and last `records.id` [log] may hold. */
    fun idRange(log: Long): LongRange = recordId(log, 0)..recordId(log, MAX_SEQ)

    fun logOf(id: Long): Long = id ushr SEQ_BITS

    fun seqOf(id: Long): Long = id and MAX_SEQ

    /** Seqs are below 2^40 (`LOG_FULL`, 5.2), log ids below 2^23. */
    const val SEQ_BITS = 40
    const val MAX_SEQ = (1L shl SEQ_BITS) - 1
    const val MAX_LOG = (1L shl 23) - 1

    /** [bytes] in parts of [PART_BYTES], the last one always shorter (empty when the size is a multiple). */
    fun parts(bytes: ByteArray): List<ByteArray> {
        val count = bytes.size / PART_BYTES + 1
        return List(count) { index ->
            val start = index * PART_BYTES
            bytes.copyOfRange(start, minOf(bytes.size, start + PART_BYTES))
        }
    }

    /**
     * The value [parts] (in part order, numbered from 0) were split from; null when one is missing: a part's number
     * is not its place, a part but the last is not whole, or the last is.
     */
    fun join(parts: List<Pair<Int, ByteArray>>): ByteArray? {
        if (parts.isEmpty()) return null
        parts.forEachIndexed { index, (part, bytes) ->
            if (part != index) return null
            val last = index == parts.lastIndex
            if (!last && bytes.size != PART_BYTES) return null
            if (last && bytes.size >= PART_BYTES) return null
        }
        val out = ByteArray(parts.sumOf { it.second.size })
        var at = 0
        parts.forEach { (_, bytes) ->
            bytes.copyInto(out, at)
            at += bytes.size
        }
        return out
    }

    /** [sha256] as its 32 bytes. */
    fun shaBytes(sha256: String): ByteArray {
        require(SHA256.matches(sha256)) { "A blob is named by a lowercase hex SHA-256: $sha256" }
        return ByteArray(32) { index -> sha256.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }

    /** [bytes] as lowercase hex. */
    fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        bytes.forEach { byte -> append(HEX[(byte.toInt() ushr 4) and 0xf]).append(HEX[byte.toInt() and 0xf]) }
    }

    fun isSha256(value: String): Boolean = SHA256.matches(value)

    /** The 32-byte SHA-256 digest of [bytes]. */
    fun sha256Bytes(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** Lowercase hex SHA-256 of [bytes]. */
    fun sha256Hex(bytes: ByteArray): String = hex(sha256Bytes(bytes))

    /** The CAS blobs directory paired with [database] (`blobs.salvage` while building a salvage DB, `blobs` otherwise). */
    fun blobsDirForDatabase(database: File): File {
        val root = database.absoluteFile.parentFile ?: File(".")
        val name = if (database.name == SALVAGE_DATABASE) SALVAGE_BLOBS_DIR else BLOBS_DIR
        return File(root, name)
    }

    /** The key of the `meta` entry that names the first seq of [log] a salvage lost (1.10). */
    fun salvagedKey(log: Long): String = "salvaged-$log"

    const val META_CREATED = "created"
    const val META_SDK = "sdk"

    /** A random value each database is created or salvaged with: a reader that sees it change opens the root again. */
    const val META_EPOCH = "epoch"

    /** The highest log id the database it was salvaged from had given: ids are never reused (1.3, 1.10). */
    const val META_LOG_ID_FLOOR = "log-id-floor"

    /** Monotonically increasing generation counter for `blob_objects` so reused hashes always get a fresh generation. */
    const val META_BLOB_GENERATION = "blob-generation"

    /** A page of rows read in one query holds at most this many bytes of payload, or [RowCursor.PAGE] rows. */
    const val PAGE_READ_BYTES = 4 * 1024 * 1024

    /** A blob's parts read in one query (1 MiB). */
    const val BLOB_PARTS_PER_QUERY = 4

    private val SHA256 = Regex("[0-9a-f]{64}")
    private const val HEX = "0123456789abcdef"
}
