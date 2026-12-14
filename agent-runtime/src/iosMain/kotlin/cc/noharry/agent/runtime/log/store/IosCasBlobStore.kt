package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.platform.DurableFileOps
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.platform.posixError
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.posix.EEXIST
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.ENOTSUP
import platform.posix.F_FULLFSYNC
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_DIRECTORY
import platform.posix.O_EXCL
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.fsync
import platform.posix.mkdir
import platform.posix.open
import platform.posix.rename
import platform.posix.stat
import platform.posix.unlink
import platform.posix.write

data class IosBlobPinKey(val sha256: String, val generation: Long)

class IosWrittenCasBlob(val sha256: String, val shaBytes: ByteArray, val bytes: Long)

sealed class IosCasReadResult {
    class Ok(val bytes: ByteArray) : IosCasReadResult()

    data object Missing : IosCasReadResult()

    class Corrupt(val reason: String) : IosCasReadResult()
}

sealed class IosCasUnlinkOutcome {
    data object Pinned : IosCasUnlinkOutcome()

    data object AlreadyGone : IosCasUnlinkOutcome()

    class Deleted(val shardDir: String) : IosCasUnlinkOutcome()
}

/**
 * Unidirectional crash-consistent Format 4 Content-Addressed Storage (CAS) backend for iOS.
 *
 * Physical layout:
 * - `<blobsDir>/<2-hex>/<64-hex>` for durable content-addressed blobs
 * - `<blobsDir>/.tmp/<sha256>-<seq>.tmp` for same-filesystem atomic staging
 *
 * Uses Apple `F_FULLFSYNC` on both staged blob files and shard directories before SQLite commits.
 */
@OptIn(ExperimentalForeignApi::class)
class IosCasBlobStore(
    val blobsDir: String,
) {
    private val tmpDir: String = joinStoragePath(blobsDir, IosLogSchema.BLOBS_TMP_DIR)
    private val counterLock = PlatformReentrantLock()
    private var tmpCounter: Long = 0L
    private val pinLock = PlatformReentrantLock()
    private val activePins = HashMap<IosBlobPinKey, Int>()
    private val syncLock = PlatformReentrantLock()
    private val confirmedSynced = HashSet<String>()
    private val confirmedDirs = HashSet<String>()
    private var syncDirectoryOverride: ((String) -> Unit)? = null

    internal constructor(blobsDir: String, syncDirectory: (String) -> Unit) : this(blobsDir) {
        this.syncDirectoryOverride = syncDirectory
    }

    fun blobPath(sha256: String): String = companionBlobPath(blobsDir, sha256)

    fun put(bytes: ByteArray, expectedSha256: String? = null): IosWrittenCasBlob {
        val shaBytes = IosLogSchema.sha256Bytes(bytes)
        val shaHex = IosLogSchema.hex(shaBytes)
        if (expectedSha256 != null) {
            require(shaHex == expectedSha256) { "Blob SHA-256 mismatch: expected $expectedSha256, got $shaHex." }
        }
        val targetPath = blobPath(shaHex)
        if (regularFileSizeOrNull(targetPath) == bytes.size.toLong() &&
            readVerified(shaHex, bytes.size.toLong()) is IosCasReadResult.Ok
        ) {
            ensureSynced(shaHex, parentPathOf(targetPath))
            return IosWrittenCasBlob(shaHex, shaBytes, bytes.size.toLong())
        }
        clearSynced(shaHex)
        writeAtomically(targetPath, shaHex, bytes)
        markSynced(shaHex)
        return IosWrittenCasBlob(shaHex, shaBytes, bytes.size.toLong())
    }

    private fun ensureSynced(shaHex: String, shardDir: String) {
        if (syncLock.withLock { shaHex in confirmedSynced }) return
        ensureShardDir(shardDir)
        syncDirectory(shardDir)
        markSynced(shaHex)
    }

    private fun markSynced(shaHex: String) {
        syncLock.withLock { confirmedSynced += shaHex }
    }

    private fun clearSynced(shaHex: String) {
        syncLock.withLock { confirmedSynced -= shaHex }
    }

    fun <T> withReadPin(sha256: String, generation: Long, block: () -> T): T {
        pin(sha256, generation)
        return try {
            block()
        } finally {
            unpin(sha256, generation)
        }
    }

    fun pin(sha256: String, generation: Long) {
        val key = IosBlobPinKey(sha256, generation)
        pinLock.withLock { activePins[key] = (activePins[key] ?: 0) + 1 }
    }

    fun unpin(sha256: String, generation: Long) {
        val key = IosBlobPinKey(sha256, generation)
        pinLock.withLock {
            val left = (activePins[key] ?: 0) - 1
            if (left <= 0) activePins.remove(key) else activePins[key] = left
        }
    }

    fun isPinned(sha256: String, generation: Long): Boolean =
        pinLock.withLock { (activePins[IosBlobPinKey(sha256, generation)] ?: 0) > 0 }

    fun isAnyGenerationPinned(sha256: String): Boolean =
        pinLock.withLock { activePins.any { (key, count) -> key.sha256 == sha256 && count > 0 } }

    fun readVerified(sha256: String, expectedBytes: Long): IosCasReadResult {
        val bytes = DurableFileOps.readBytesOrNull(blobPath(sha256)) ?: return IosCasReadResult.Missing
        if (bytes.size.toLong() != expectedBytes) {
            return IosCasReadResult.Corrupt("expected $expectedBytes bytes, found ${bytes.size}")
        }
        val actual = IosLogSchema.sha256Hex(bytes)
        if (actual != sha256) {
            return IosCasReadResult.Corrupt("SHA-256 mismatch (found $actual)")
        }
        return IosCasReadResult.Ok(bytes)
    }

    fun unlinkIfUnpinned(sha256: String, generation: Long): IosCasUnlinkOutcome = pinLock.withLock {
        if (activePins.any { (key, count) -> key.sha256 == sha256 && count > 0 }) return IosCasUnlinkOutcome.Pinned
        val path = blobPath(sha256)
        if (!DurableFileOps.exists(path)) {
            clearSynced(sha256)
            return IosCasUnlinkOutcome.AlreadyGone
        }
        if (!DurableFileOps.deleteIfExists(path) && DurableFileOps.exists(path)) {
            throw IllegalStateException("Cannot delete CAS blob '$path'.")
        }
        clearSynced(sha256)
        IosCasUnlinkOutcome.Deleted(parentPathOf(path))
    }

    fun unlinkOrphanIfUnpinned(sha256: String): String? = pinLock.withLock {
        if (activePins.any { (key, count) -> key.sha256 == sha256 && count > 0 }) return null
        val path = blobPath(sha256)
        if (!DurableFileOps.exists(path)) {
            clearSynced(sha256)
            return null
        }
        if (!DurableFileOps.deleteIfExists(path) && DurableFileOps.exists(path)) {
            throw IllegalStateException("Cannot delete orphan CAS blob '$path'.")
        }
        clearSynced(sha256)
        parentPathOf(path)
    }

    fun cleanTempFiles(): Int {
        if (!DurableFileOps.exists(tmpDir)) return 0
        var removed = 0
        DurableFileOps.listFileNames(tmpDir).forEach { name ->
            if (DurableFileOps.deleteIfExists(joinStoragePath(tmpDir, name))) removed++
        }
        if (removed > 0) syncDirectory(tmpDir)
        return removed
    }

    fun listBlobShas(): List<String> {
        if (!DurableFileOps.exists(blobsDir)) return emptyList()
        return buildList {
            DurableFileOps.listFileNames(blobsDir).forEach { shard ->
                if (!isHexShard(shard)) return@forEach
                val shardPath = joinStoragePath(blobsDir, shard)
                DurableFileOps.listFileNames(shardPath).forEach { name ->
                    if (IosLogSchema.isSha256(name) && name.startsWith(shard)) add(name)
                }
            }
        }
    }

    fun syncDirectory(dirPath: String) {
        syncDirectoryOverride?.let { override ->
            override(dirPath)
            return
        }
        syncDirectoryNative(dirPath)
    }

    private fun syncDirectoryNative(dirPath: String) {
        if (!DurableFileOps.exists(dirPath)) return
        val fd = retryOpen { open(dirPath, O_RDONLY or O_DIRECTORY or O_CLOEXEC) }
        if (fd < 0) {
            throw IllegalStateException("open dir '$dirPath' for F_FULLFSYNC failed: ${posixError(errno)}")
        }
        try {
            fullFsyncOrThrow(fd, dirPath)
        } finally {
            close(fd)
        }
    }

    fun totalBlobBytes(): Long {
        if (!DurableFileOps.exists(blobsDir)) return 0L
        var total = 0L
        DurableFileOps.listFileNames(blobsDir).forEach { shard ->
            if (!isHexShard(shard)) return@forEach
            val shardPath = joinStoragePath(blobsDir, shard)
            DurableFileOps.listFileNames(shardPath).forEach { name ->
                if (IosLogSchema.isSha256(name)) {
                    total += regularFileSizeOrNull(joinStoragePath(shardPath, name)) ?: 0L
                }
            }
        }
        return total
    }

    private fun writeAtomically(targetPath: String, shaHex: String, bytes: ByteArray) {
        val shardDir = parentPathOf(targetPath)
        ensureShardDir(shardDir)
        createDirectoryIfMissing(tmpDir)
        val tmpPath = joinStoragePath(tmpDir, "$shaHex-${PlatformClock.monotonicNanos()}-${nextTempId()}.tmp")
        var renamed = false
        try {
            writeAndFullFsyncTemp(tmpPath, bytes)
            if (rename(tmpPath, targetPath) != 0) {
                throw IllegalStateException("rename('$tmpPath', '$targetPath') failed: ${posixError(errno)}")
            }
            renamed = true
            syncDirectory(shardDir)
        } finally {
            if (!renamed) unlink(tmpPath)
        }
    }

    private fun ensureShardDir(shardDir: String) {
        val blobsKey = normalizeDirPath(blobsDir)
        if (!isDirConfirmed(blobsKey) || !isDirectoryPath(blobsDir)) {
            val rootDir = parentPathOf(blobsDir)
            if (!isDirectoryPath(rootDir)) {
                DurableFileOps.mkdirs(rootDir)
            }
            createDirectoryIfMissing(blobsDir)
            syncDirectory(rootDir)
            confirmDir(blobsKey)
        }
        val shardKey = normalizeDirPath(shardDir)
        if (!isDirConfirmed(shardKey) || !isDirectoryPath(shardDir)) {
            createDirectoryIfMissing(shardDir)
            syncDirectory(blobsDir)
            confirmDir(shardKey)
        }
    }

    private fun createDirectoryIfMissing(dirPath: String) {
        if (isDirectoryPath(dirPath)) return
        if (mkdir(dirPath, DIR_MODE_0755.convert()) != 0) {
            val err = errno
            if (err != EEXIST || !isDirectoryPath(dirPath)) {
                throw IllegalStateException("mkdir('$dirPath') failed: ${posixError(err)}")
            }
        }
    }

    private fun isDirConfirmed(key: String): Boolean = syncLock.withLock { key in confirmedDirs }

    private fun confirmDir(key: String) {
        syncLock.withLock { confirmedDirs += key }
    }

    private fun writeAndFullFsyncTemp(tmpPath: String, bytes: ByteArray) {
        val fd = retryOpen { open(tmpPath, O_WRONLY or O_CREAT or O_EXCL or O_CLOEXEC, FILE_MODE_0600) }
        if (fd < 0) throw IllegalStateException("open('$tmpPath') failed: ${posixError(errno)}")
        var closed = false
        try {
            writeAll(fd, bytes, tmpPath)
            fullFsyncOrThrow(fd, tmpPath)
            closed = true
            if (close(fd) != 0) throw IllegalStateException("close('$tmpPath') failed: ${posixError(errno)}")
        } finally {
            if (!closed) close(fd)
        }
    }

    private fun writeAll(fd: Int, bytes: ByteArray, path: String) {
        if (bytes.isEmpty()) return
        bytes.usePinned { pinned ->
            var offset = 0
            while (offset < bytes.size) {
                val written = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert())
                if (written < 0) {
                    val err = errno
                    if (err == EINTR) continue
                    throw IllegalStateException("write('$path') failed: ${posixError(err)}")
                }
                if (written == 0L) throw IllegalStateException("write('$path') returned 0 bytes.")
                offset += written.toInt()
            }
        }
    }

    private fun fullFsyncOrThrow(fd: Int, path: String) {
        while (true) {
            if (fcntl(fd, F_FULLFSYNC, 0) == 0) return
            val err = errno
            if (err == EINTR) continue
            if (err == ENOTSUP || err == EINVAL) {
                fsyncFallbackOrThrow(fd, path)
                return
            }
            throw IllegalStateException("fcntl(F_FULLFSYNC, '$path') failed: ${posixError(err)}")
        }
    }

    private fun fsyncFallbackOrThrow(fd: Int, path: String) {
        while (true) {
            if (fsync(fd) == 0) return
            val err = errno
            if (err == EINTR) continue
            throw IllegalStateException("fsync('$path') failed: ${posixError(err)}")
        }
    }

    private fun nextTempId(): Long = counterLock.withLock {
        tmpCounter += 1L
        tmpCounter
    }

    companion object {
        fun blobPath(blobsDir: String, sha256: String): String = companionBlobPath(blobsDir, sha256)

        fun sqliteFilesBytes(databasePath: String): Long =
            listOf("", "-wal", "-shm").sumOf { suffix -> regularFileSizeOrNull(databasePath + suffix) ?: 0L }

        private fun companionBlobPath(blobsDir: String, sha256: String): String {
            require(IosLogSchema.isSha256(sha256)) { "A blob is named by a lowercase hex SHA-256: $sha256" }
            return joinStoragePath(joinStoragePath(blobsDir, sha256.substring(0, 2)), sha256)
        }

        private fun isHexShard(name: String): Boolean =
            name.length == 2 && name.all { c -> c in '0'..'9' || c in 'a'..'f' }

        private fun regularFileSizeOrNull(path: String): Long? = memScoped {
            val st = alloc<stat>()
            if (stat(path, st.ptr) != 0) return null
            if ((st.st_mode.toInt() and S_IFMT) != S_IFREG) return null
            st.st_size
        }

        private fun isDirectoryPath(path: String): Boolean = memScoped {
            val st = alloc<stat>()
            stat(path, st.ptr) == 0 && (st.st_mode.toInt() and S_IFMT) == S_IFDIR
        }

        private fun normalizeDirPath(path: String): String {
            val absolute = path.startsWith('/')
            val parts = ArrayList<String>()
            for (part in path.split('/')) {
                if (part.isEmpty() || part == ".") continue
                if (part == ".." && parts.isNotEmpty() && parts.last() != "..") {
                    parts.removeAt(parts.lastIndex)
                } else {
                    parts += part
                }
            }
            return if (absolute) "/" + parts.joinToString("/") else parts.joinToString("/").ifEmpty { "." }
        }

        private inline fun retryOpen(call: () -> Int): Int {
            while (true) {
                val fd = call()
                if (fd >= 0 || errno != EINTR) return fd
            }
        }

        private const val FILE_MODE_0600 = 0x180
        private const val DIR_MODE_0755 = 0x1ED
    }
}
