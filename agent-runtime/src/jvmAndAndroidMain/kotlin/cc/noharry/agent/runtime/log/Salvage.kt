package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.store.BlobPut
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogRow
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.RecordRow
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Salvages a corrupt database (`docs/design/log-as-source-detail.md` 1.10), only in the process that holds
 * `writer.lock`. [build] makes `log.db.salvage` in the root with the schema and copies every log of the old database
 * into it under its own id: its `logs` row, its records from 0 up to the first that cannot be read or breaks the seq
 * order, and the blobs those name that read back to their hash (a record naming a lost blob ends what is kept of its
 * log); no snapshots and no indexes. It copies `meta`, keeps the old database's highest log id
 * ([LogSchema.META_LOG_ID_FLOOR]) and gives the new one a new [LogSchema.META_EPOCH]; it ends with a TRUNCATE checkpoint
 * that must leave the salvaged file's WAL empty, or the salvage fails. A log cut short gets a `meta`
 * entry naming the first seq lost, which its repair logs (`log.repaired.salvagedFrom`); a log whose record 0 cannot be
 * read is left out and named in the new host stream as `import.failed{source = "salvage"}`.
 *
 * [replace] then puts it in place, crash-safe: a marker file naming the folder the old files go to is written and
 * synced, the old `log.db-wal` and `log.db-shm` move there before `log.db` (SQLite never meets a WAL beside a missing
 * database), `log.db.salvage` is renamed to `log.db`, the root is synced and the marker removed. [rollForward], at
 * every open by the writer, finishes a replacement a death interrupted, and removes a salvage file that has no marker
 * (a salvage that never finished, never put in place). Only the newest `corrupt-*` folder is kept.
 */
internal class Salvage(
    private val store: ThreadLogs,
    private val root: File,
    private val factory: LogStorageFactory,
    private val move: (from: File, to: File) -> Unit = ::rename,
) {
    private val failures = ArrayList<FactRecord>()
    private val target = File(root, SALVAGE_DATABASE)
    private val targetBlobs = File(root, SALVAGE_BLOBS)

    /** Copies what [old] (the store's open storage, or null to open the root's file read-only) still reads. */
    fun build(cause: Throwable, old: LogStorage?) {
        filesOf(target).forEach { it.delete() }
        targetBlobs.deleteRecursively()
        val source = old ?: runCatching { factory.open(File(root, LogSchema.DATABASE), readOnly = true) { CommitBatch() } }.getOrNull()
        try {
            if (!targetBlobs.mkdirs() && !targetBlobs.isDirectory) {
                throw IOException("Cannot create salvage CAS directory ${targetBlobs.path}.")
            }
            val fresh = factory.open(target, readOnly = false) { CommitBatch() }
            try {
                copyAll(source, fresh, cause)
                val left = fresh.maintain(Maintenance.Checkpoint(truncate = true)).pages
                if (left > 0) throw IOException("The salvaged database's checkpoint left $left frames in its WAL.")
            } finally {
                runCatching { fresh.close() }
            }
            checkWalEmpty()
        } catch (failure: Throwable) {
            filesOf(target).forEach { it.delete() }
            targetBlobs.deleteRecursively()
            throw failure
        } finally {
            if (old == null) runCatching { source?.close() }
        }
    }

    /**
     * Every frame of the salvaged database is in its file: only then may the marker be written, since the replacement
     * moves `log.db.salvage` alone. A checkpoint that failed (a full disk) fails the salvage instead of shortening it.
     */
    private fun checkWalEmpty() {
        val wal = File(root, "$SALVAGE_DATABASE-wal")
        if (wal.exists() && wal.length() > 0) throw IOException("The salvaged database's WAL still holds ${wal.length()} bytes.")
    }

    private fun copyAll(source: LogStorage?, fresh: LogStorage, cause: Throwable) {
        val logs = try {
            source?.logs() ?: throw IOException("The database could not be opened: $cause")
        } catch (e: Exception) {
            failures += salvageFailure(LogSchema.DATABASE, e.toString())
            emptyList()
        }
        logs.filter { !it.deleting }.forEach { row -> copy(source!!, fresh, row) }
        finishHost(fresh)
        val kept = runCatching { source?.metaEntries().orEmpty() }.getOrDefault(emptyMap())
            .filterKeys { !it.startsWith(SALVAGED_PREFIX) && it != LogSchema.META_EPOCH }
        val floor = runCatching { source?.lastLogId() }.getOrNull() ?: logs.maxOfOrNull { it.log } ?: -1
        val oldBlobGen = kept[LogSchema.META_BLOB_GENERATION]?.toLongOrNull() ?: 0L
        val freshBlobGen = runCatching { fresh.meta(LogSchema.META_BLOB_GENERATION)?.toLongOrNull() }.getOrNull() ?: 0L
        val blobGenMeta = maxOf(oldBlobGen, freshBlobGen).takeIf { it > 0L }
            ?.let { mapOf(LogSchema.META_BLOB_GENERATION to it.toString()) }.orEmpty()
        val meta = kept + blobGenMeta + mapOf(
            LogSchema.META_LOG_ID_FLOOR to maxOf(floor, kept[LogSchema.META_LOG_ID_FLOOR]?.toLongOrNull() ?: -1).toString(),
            LogSchema.META_EPOCH to UUID.randomUUID().toString(),
        )
        fresh.commit(CommitBatch(meta = meta))
    }

    /** Copies [row]'s log in transactions of about [CHUNK_BYTES], its `logs` row with the first. */
    private fun copy(source: LogStorage, fresh: LogStorage, row: LogRow) {
        val rows = ArrayList<RecordRow>()
        val blobs = LinkedHashMap<String, BlobPut>()
        var bytes = 0L
        var committed = false
        var expected = 0L
        var lost: Long? = null
        try {
            source.records(row.log, 0, LogSchema.MAX_SEQ).use { cursor ->
                while (true) {
                    val next = cursor.next() ?: break
                    val named = if (next.seq == expected && LogCodec.read(next) !is DecodedRow.Corrupt) blobsOf(source, row.log, next) else null
                    if (named == null) {
                        lost = expected
                        break
                    }
                    rows += next
                    named.forEach { blobs.putIfAbsent(it.sha256, it) }
                    bytes += next.data.length + named.sumOf { it.bytes.size.toLong() }
                    expected++
                    if (bytes >= CHUNK_BYTES) {
                        fresh.commit(chunk(row, rows, blobs, first = !committed))
                        committed = true
                        rows.clear()
                        blobs.clear()
                        bytes = 0
                    }
                }
            }
        } catch (e: Exception) {
            lost = expected
        }
        if (expected == 0L) {
            failures += salvageFailure(row.thread ?: "host", "record 0 cannot be read")
            return
        }
        val meta = lost?.let { mapOf(LogSchema.salvagedKey(row.log) to it.toString()) }.orEmpty()
        fresh.commit(chunk(row, rows, blobs, first = !committed, meta))
    }

    private fun chunk(row: LogRow, rows: List<RecordRow>, blobs: Map<String, BlobPut>, first: Boolean, meta: Map<String, String> = emptyMap()) =
        CommitBatch(newLogs = if (first) listOf(row.copy(deleting = false)) else emptyList(), blobs = blobs.values.toList(), rows = rows.toList(), meta = meta)

    /**
     * The blobs [row] names that [log] holds, read back to their hash; null when one it holds is lost. A name is any
     * SHA-256 in the payload's text that the log holds as a blob.
     */
    private fun blobsOf(source: LogStorage, log: Long, row: RecordRow): List<BlobPut>? {
        val named = SHA256.findAll(row.data).map { it.value }.distinct().toList()
        return named.mapNotNull { sha ->
            val bytes = try {
                source.blob(log, sha)
            } catch (_: Exception) {
                return null
            } ?: return@mapNotNull null
            if (sha256Hex(bytes) != sha) return null
            BlobPut(log, sha, bytes)
        }
    }

    /** The new host stream: copied, or a new one; then each log that could not be copied named in it. */
    private fun finishHost(fresh: LogStorage) {
        val now = store.clock()
        val hasHost = fresh.logs().any { it.log == ThreadLogs.HOST_LOG }
        if (!hasHost) {
            val first = LogRecord(0, now, RecordType.HOST_CREATED.wireName, data = JsonObject(mapOf("createdAt" to JsonPrimitive(now))))
            fresh.commit(CommitBatch(newLogs = listOf(LogRow(ThreadLogs.HOST_LOG, null, now)), rows = listOf(LogCodec.row(ThreadLogs.HOST_LOG, first))))
        }
        if (failures.isEmpty()) return
        var seq = fresh.lastSeq(ThreadLogs.HOST_LOG)
        val rows = failures.map { failure ->
            seq++
            LogCodec.row(ThreadLogs.HOST_LOG, LogRecord(seq, now, RecordType.FACT.wireName, ignorable = true, data = FactRecord.encode(failure)))
        }
        fresh.commit(CommitBatch(rows = rows))
    }

    private fun salvageFailure(path: String, error: String): FactRecord = FactRecord(
        ns = "runtime",
        kind = SALVAGE_FAILED_KIND,
        body = JsonObject(mapOf("source" to JsonPrimitive(SOURCE), "path" to JsonPrimitive(path), "error" to JsonPrimitive(error))),
    )

    /** Puts the built database in place (the store's storage closed first), crash-safe; then older copies go. */
    fun replace() {
        val aside = File(root, "$CORRUPT_PREFIX${store.clock()}")
        writeMarker(root, aside.name, factory)
        finish(root, aside, factory, move)
        root.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith(CORRUPT_PREFIX) && it.name != aside.name }
            .forEach { it.deleteRecursively() }
    }

    companion object {
        const val SALVAGE_DATABASE = LogSchema.SALVAGE_DATABASE
        const val SALVAGE_BLOBS = LogSchema.SALVAGE_BLOBS_DIR

        /** The marker of a salvage whose database is complete and is being put in place; it names the folder. */
        const val MARKER = "log.db.salvage-complete"
        const val SOURCE = "salvage"
        const val SALVAGE_FAILED_KIND = "salvage.failed"
        const val CORRUPT_PREFIX = "corrupt-"
        private const val SALVAGED_PREFIX = "salvaged-"
        private const val CHUNK_BYTES = 4L * 1024 * 1024
        private val SHA256 = Regex("[0-9a-f]{64}")

        /**
         * At an open by the process holding `writer.lock` (1.10, step 2): finishes a replacement the marker says was
         * under way, or removes a salvage file and staged CAS directory without a marker. True when it changed anything.
         */
        fun rollForward(root: File, factory: LogStorageFactory, move: (File, File) -> Unit = ::rename): Boolean {
            val marker = File(root, MARKER)
            if (marker.isFile) {
                val aside = File(root, marker.readText().trim().ifEmpty { "$CORRUPT_PREFIX${System.currentTimeMillis()}" })
                finish(root, aside, factory, move)
                return true
            }
            // No marker: a salvage that never finished, possibly cut short. It is never put in place.
            val leftovers = filesOf(File(root, SALVAGE_DATABASE)).filter { it.exists() }
            leftovers.forEach { it.delete() }
            val leftoverBlobs = File(root, SALVAGE_BLOBS)
            val hadBlobs = leftoverBlobs.exists()
            if (hadBlobs) leftoverBlobs.deleteRecursively()
            return leftovers.isNotEmpty() || hadBlobs
        }

        private fun writeMarker(root: File, aside: String, factory: LogStorageFactory) {
            val temporary = File(root, "$MARKER.tmp")
            java.io.FileOutputStream(temporary).use { out ->
                out.write(aside.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            rename(temporary, File(root, MARKER))
            factory.syncDirectory(root)
        }

        /**
         * The moves of a replacement, each skipped when done already: the old WAL, shared memory, database, and CAS
         * `blobs/` directory move aside into [aside]; `blobs.salvage` moves into `blobs/`; the salvaged database moves
         * into `log.db`; the root is synced; the marker is removed.
         */
        private fun finish(root: File, aside: File, factory: LogStorageFactory, move: (File, File) -> Unit) {
            val salvaged = File(root, SALVAGE_DATABASE)
            val database = File(root, LogSchema.DATABASE)
            val salvagedBlobs = File(root, SALVAGE_BLOBS)
            val liveBlobs = File(root, LogSchema.BLOBS_DIR)
            val asideBlobs = File(aside, LogSchema.BLOBS_DIR)
            if ((salvaged.isFile || salvagedBlobs.exists()) && !aside.isDirectory && !aside.mkdir()) {
                throw IOException("Cannot create ${aside.path}.")
            }
            if (salvaged.isFile) {
                listOf("-wal", "-shm", "").map { File(root, LogSchema.DATABASE + it) }.filter { it.exists() }
                    .forEach { file -> move(file, File(aside, file.name)) }
            }
            if (salvagedBlobs.exists()) {
                if (liveBlobs.exists() && !asideBlobs.exists()) move(liveBlobs, asideBlobs)
                factory.syncDirectory(aside)
                move(salvagedBlobs, liveBlobs)
            }
            if (salvaged.isFile) {
                factory.syncDirectory(aside)
                // The salvaged database was checkpointed and closed before the marker was written: its WAL is empty.
                listOf("-wal", "-shm").map { File(root, SALVAGE_DATABASE + it) }.forEach { it.delete() }
                move(salvaged, database)
            }
            factory.syncDirectory(root)
            File(root, MARKER).delete()
            factory.syncDirectory(root)
        }

        private fun rename(from: File, to: File) {
            if (!from.renameTo(to)) throw IOException("Cannot move ${from.path} to ${to.path}.")
        }

        private fun filesOf(database: File): List<File> = listOf("", "-wal", "-shm").map { File(database.parentFile, database.name + it) }
    }
}
