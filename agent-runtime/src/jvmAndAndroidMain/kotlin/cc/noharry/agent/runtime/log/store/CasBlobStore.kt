package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.spi.InternalAgentRuntimeApi
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/** Key identifying an active read pin on a specific `(sha256, generation)` CAS object. */
@InternalAgentRuntimeApi
data class BlobPinKey(val sha256: String, val generation: Long)

/** Outcome of staging/writing a blob to [CasBlobStore]. */
@InternalAgentRuntimeApi
class WrittenCasBlob(val sha256: String, val shaBytes: ByteArray, val bytes: Long)

/** Outcome of reading and verifying a CAS blob file. */
@InternalAgentRuntimeApi
sealed class CasReadResult {
    @InternalAgentRuntimeApi
    class Ok(val bytes: ByteArray) : CasReadResult()

    @InternalAgentRuntimeApi
    data object Missing : CasReadResult()

    @InternalAgentRuntimeApi
    class Corrupt(val reason: String) : CasReadResult()
}

/** Outcome of attempting to unlink a CAS blob under read-pin protection. */
@InternalAgentRuntimeApi
sealed class CasUnlinkOutcome {
    @InternalAgentRuntimeApi
    data object Pinned : CasUnlinkOutcome()

    @InternalAgentRuntimeApi
    data object AlreadyGone : CasUnlinkOutcome()

    @InternalAgentRuntimeApi
    class Deleted(val shardDir: File) : CasUnlinkOutcome()
}

/**
 * Unidirectional crash-consistent Content-Addressed Storage (CAS) backend for Format 4 session logs.
 *
 * Physical layout:
 * - `<blobsDir>/<first-2-hex>/<64-char-sha256-hex>` for committed/staged blobs.
 * - `<blobsDir>/.tmp/<sha256>-<seq>.tmp` for same-filesystem atomic staging.
 *
 * Write chain: compute SHA-256 -> if missing or size differs, write temp file -> `fsync` file -> atomic rename ->
 * `fsync` parent shard directory. Orphan CAS files left before SQLite commit are harmless and cleaned by GC;
 * committed SQLite `blob_refs` must never point to a missing file.
 */
@InternalAgentRuntimeApi
class CasBlobStore(
    val blobsDir: File,
    private val syncDirectory: (File) -> Unit,
) {
    private val tmpDir: File = File(blobsDir, LogSchema.BLOBS_TMP_DIR)
    private val tmpCounter = AtomicLong(0L)
    private val pinLock = Any()
    private val activePins = HashMap<BlobPinKey, Int>()
    private val syncLock = Any()
    private val confirmedSynced = HashSet<String>()
    private val confirmedDirs = HashSet<String>()

    /** Physical path of [sha256] inside [blobsDir]. */
    fun blobFile(sha256: String): File = companionBlobFile(blobsDir, sha256)

    /** Ensures [bytes] exist durably on disk at `<blobsDir>/<prefix>/<sha256>`. */
    fun put(bytes: ByteArray, expectedSha256: String? = null): WrittenCasBlob {
        val shaBytes = LogSchema.sha256Bytes(bytes)
        val shaHex = LogSchema.hex(shaBytes)
        if (expectedSha256 != null) {
            require(shaHex == expectedSha256) { "Blob SHA-256 mismatch: expected $expectedSha256, got $shaHex." }
        }
        val target = blobFile(shaHex)
        if (target.isFile && target.length() == bytes.size.toLong() &&
            readVerified(shaHex, bytes.size.toLong()) is CasReadResult.Ok
        ) {
            ensureSynced(shaHex, target.parentFile)
            return WrittenCasBlob(shaHex, shaBytes, bytes.size.toLong())
        }
        clearSynced(shaHex)
        writeAtomically(target, shaHex, bytes)
        markSynced(shaHex)
        return WrittenCasBlob(shaHex, shaBytes, bytes.size.toLong())
    }

    private fun ensureSynced(shaHex: String, shardDir: File?) {
        if (synchronized(syncLock) { shaHex in confirmedSynced }) return
        val dir = shardDir ?: throw IOException("CAS blob target has no parent directory for $shaHex.")
        ensureShardDir(dir)
        syncDirectory(dir)
        markSynced(shaHex)
    }

    private fun markSynced(shaHex: String) {
        synchronized(syncLock) { confirmedSynced += shaHex }
    }

    private fun clearSynced(shaHex: String) {
        synchronized(syncLock) { confirmedSynced -= shaHex }
    }

    private fun writeAtomically(target: File, shaHex: String, bytes: ByteArray) {
        val shardDir = target.parentFile ?: throw IOException("CAS blob target has no parent: ${target.path}")
        ensureShardDir(shardDir)
        ensureTmpDir()
        val temp = File(tmpDir, "$shaHex-${tmpCounter.incrementAndGet()}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            moveAtomically(temp, target)
            syncDirectory(shardDir)
        } catch (failure: Throwable) {
            runCatching { temp.delete() }
            throw failure
        }
    }

    private fun moveAtomically(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun ensureShardDir(shardDir: File) {
        val blobsKey = dirKey(blobsDir)
        if (!isDirConfirmed(blobsKey) || !blobsDir.isDirectory) {
            createDirWithAncestors(blobsDir)
            blobsDir.absoluteFile.parentFile?.let(syncDirectory)
            confirmDir(blobsKey)
        }
        val shardKey = dirKey(shardDir)
        if (!isDirConfirmed(shardKey) || !shardDir.isDirectory) {
            if (!shardDir.isDirectory && !shardDir.mkdir() && !shardDir.isDirectory) {
                throw IOException("Cannot create CAS directory ${shardDir.path}.")
            }
            syncDirectory(blobsDir)
            confirmDir(shardKey)
        }
    }

    private fun ensureTmpDir() {
        if (!tmpDir.isDirectory && !tmpDir.mkdirs() && !tmpDir.isDirectory) {
            throw IOException("Cannot create CAS temp directory ${tmpDir.path}.")
        }
    }

    private fun createDirWithAncestors(dir: File) {
        if (dir.isDirectory) return
        val absDir = dir.absoluteFile
        val parent = absDir.parentFile
        if (parent != null && !parent.isDirectory) {
            val missingParents = generateSequence(parent) { it.parentFile }
                .takeWhile { !it.exists() }
                .toList()
                .asReversed()
            for (created in missingParents) {
                if (!created.mkdir() && !created.isDirectory) {
                    throw IOException("Cannot create CAS directory ${created.path}.")
                }
                created.parentFile?.let(syncDirectory)
            }
        }
        if (!absDir.mkdir() && !absDir.isDirectory) {
            throw IOException("Cannot create CAS directory ${absDir.path}.")
        }
    }

    private fun dirKey(dir: File): String = dir.toPath().toAbsolutePath().normalize().toString()

    private fun isDirConfirmed(key: String): Boolean = synchronized(syncLock) { key in confirmedDirs }

    private fun confirmDir(key: String) {
        synchronized(syncLock) { confirmedDirs += key }
    }

    /** Executes [block] while holding an active read pin on `(sha256, generation)`. */
    fun <T> withReadPin(sha256: String, generation: Long, block: () -> T): T {
        pin(sha256, generation)
        try {
            return block()
        } finally {
            unpin(sha256, generation)
        }
    }

    /** Acquires an active read pin preventing GC unlink of `(sha256, generation)`. */
    fun pin(sha256: String, generation: Long) {
        val key = BlobPinKey(sha256, generation)
        synchronized(pinLock) { activePins[key] = activePins.getOrDefault(key, 0) + 1 }
    }

    /** Releases a previously acquired active read pin on `(sha256, generation)`. */
    fun unpin(sha256: String, generation: Long) {
        val key = BlobPinKey(sha256, generation)
        synchronized(pinLock) {
            val left = (activePins[key] ?: 0) - 1
            if (left <= 0) activePins.remove(key) else activePins[key] = left
        }
    }

    fun isPinned(sha256: String, generation: Long): Boolean =
        synchronized(pinLock) { activePins.getOrDefault(BlobPinKey(sha256, generation), 0) > 0 }

    fun isAnyGenerationPinned(sha256: String): Boolean =
        synchronized(pinLock) { activePins.any { (key, count) -> key.sha256 == sha256 && count > 0 } }

    /** Reads `<blobsDir>/<prefix>/<sha256>` and verifies exact byte length and SHA-256 digest. */
    fun readVerified(sha256: String, expectedBytes: Long): CasReadResult {
        val file = blobFile(sha256)
        val bytes = try {
            if (!file.isFile) return CasReadResult.Missing
            Files.readAllBytes(file.toPath())
        } catch (_: NoSuchFileException) {
            return CasReadResult.Missing
        } catch (_: FileNotFoundException) {
            return CasReadResult.Missing
        }
        if (bytes.size.toLong() != expectedBytes) {
            return CasReadResult.Corrupt("expected $expectedBytes bytes, found ${bytes.size}")
        }
        val actual = LogSchema.sha256Hex(bytes)
        if (actual != sha256) {
            return CasReadResult.Corrupt("SHA-256 mismatch (found $actual)")
        }
        return CasReadResult.Ok(bytes)
    }

    /**
     * Atomically checks all generation pins for [sha256] and unlinks the shared physical CAS pathname only when no
     * generation referencing [sha256] is actively pinned.
     */
    fun unlinkIfUnpinned(sha256: String, generation: Long): CasUnlinkOutcome = synchronized(pinLock) {
        if (activePins.any { (key, count) -> key.sha256 == sha256 && count > 0 }) return CasUnlinkOutcome.Pinned
        val file = blobFile(sha256)
        if (!file.exists()) {
            clearSynced(sha256)
            return CasUnlinkOutcome.AlreadyGone
        }
        if (!file.delete() && file.exists()) throw IOException("Cannot delete CAS blob ${file.path}.")
        clearSynced(sha256)
        CasUnlinkOutcome.Deleted(file.parentFile)
    }

    /** Atomically checks all generation pins and unlinks an orphan CAS file [sha256]. */
    fun unlinkOrphanIfUnpinned(sha256: String): File? = synchronized(pinLock) {
        if (activePins.any { (key, count) -> key.sha256 == sha256 && count > 0 }) return null
        val file = blobFile(sha256)
        if (!file.exists()) {
            clearSynced(sha256)
            return null
        }
        if (!file.delete() && file.exists()) throw IOException("Cannot delete orphan CAS blob ${file.path}.")
        clearSynced(sha256)
        file.parentFile
    }

    /** Removes all stale temp files in `<blobsDir>/.tmp` (called only under exclusive writer ownership). */
    fun cleanTempFiles(): Int {
        if (!tmpDir.isDirectory) return 0
        var removed = 0
        tmpDir.listFiles().orEmpty().forEach { entry ->
            val deleted = if (entry.isDirectory) entry.deleteRecursively() else entry.delete()
            if (deleted) removed++
        }
        if (removed > 0) syncDirectory(tmpDir)
        return removed
    }

    /** Lists all 64-char hex blob hashes present on disk under shard subdirectories. */
    fun listBlobShas(): List<String> {
        if (!blobsDir.isDirectory) return emptyList()
        return buildList {
            blobsDir.listFiles().orEmpty().forEach { shard ->
                if (!shard.isDirectory || !SHARD_DIR.matches(shard.name)) return@forEach
                shard.listFiles().orEmpty().forEach { file ->
                    if (file.isFile && LogSchema.isSha256(file.name) && file.name.startsWith(shard.name)) {
                        add(file.name)
                    }
                }
            }
        }
    }

    /** Syncs [dir] if it exists. */
    fun syncDir(dir: File) {
        if (dir.isDirectory) syncDirectory(dir)
    }

    /** Total bytes of physical CAS blob files under shard directories (excluding `.tmp`). */
    fun totalBlobBytes(): Long {
        if (!blobsDir.isDirectory) return 0L
        var total = 0L
        blobsDir.listFiles().orEmpty().forEach { shard ->
            if (!shard.isDirectory || !SHARD_DIR.matches(shard.name)) return@forEach
            shard.listFiles().orEmpty().forEach { file ->
                if (file.isFile && LogSchema.isSha256(file.name)) total += file.length()
            }
        }
        return total
    }

    @InternalAgentRuntimeApi
    companion object {
        private val SHARD_DIR = Regex("[0-9a-f]{2}")

        fun blobFile(blobsDir: File, sha256: String): File = companionBlobFile(blobsDir, sha256)

        private fun companionBlobFile(blobsDir: File, sha256: String): File {
            require(LogSchema.isSha256(sha256)) { "A blob is named by a lowercase hex SHA-256: $sha256" }
            return File(File(blobsDir, sha256.substring(0, 2)), sha256)
        }

        /** Total bytes of SQLite database, WAL, and SHM files for [database]. */
        fun sqliteFilesBytes(database: File): Long {
            val parent = database.absoluteFile.parentFile ?: return 0L
            return listOf("", "-wal", "-shm").sumOf { suffix ->
                File(parent, database.name + suffix).takeIf { it.isFile }?.length() ?: 0L
            }
        }
    }
}
