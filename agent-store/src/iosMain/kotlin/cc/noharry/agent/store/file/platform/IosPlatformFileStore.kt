package cc.noharry.agent.store.file.platform

import cc.noharry.agent.spi.InternalAgentRuntimeApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.Foundation.NSRecursiveLock
import platform.posix.*

@InternalAgentRuntimeApi
actual fun defaultPlatformFileStore(): PlatformFileStore = IosPlatformFileStore

@InternalAgentRuntimeApi
actual val defaultFileIoDispatcher: CoroutineDispatcher get() = Dispatchers.IO

/** Pure Kotlin/Native POSIX `PlatformFileStore` for iOS (`iosArm64`, `iosSimulatorArm64`) — zero custom `.def` cinterop. */
@OptIn(ExperimentalForeignApi::class)
internal object IosPlatformFileStore : PlatformFileStore {
    private val counterLock = NSRecursiveLock()
    private var tempCounter = 0L

    override val capabilities: PlatformFsCapabilities = PlatformFsCapabilities(
        supportsDirSync = true, isCopyOnWrite = true, supportsFullFsync = true, defaultSectorAlignBarriers = false,
    )

    override fun canonicalize(path: String): String = canonicalizeIosPath(path)

    override fun mkdirs(dirPath: String, syncNewParents: Boolean) {
        val normalized = dirPath.trimEnd('/')
        if (normalized.isEmpty()) return
        var current = if (dirPath.startsWith('/')) "" else "."
        for (segment in normalized.split('/').filter { it.isNotEmpty() }) {
            val parent = if (current.isEmpty()) "/" else current
            current = if (current.isEmpty()) "/$segment" else "$current/$segment"
            if (isIosDirectory(current)) continue
            if (mkdir(current, IOS_DIR_MODE_0755.convert()) == 0) {
                if (syncNewParents) runCatching { syncDirectory(parent) }
            } else {
                val err = errno
                if (err != EEXIST || !isIosDirectory(current)) throw classifyPosixError("mkdir('$current')", err)
            }
        }
    }

    override fun exists(path: String): Boolean = memScoped { stat(path, alloc<stat>().ptr) == 0 }

    override fun statFile(path: String): FileFingerprint? = memScoped {
        val st = alloc<stat>()
        if (stat(path, st.ptr) != 0) return@memScoped null
        if ((st.st_mode.toInt() and S_IFMT) != S_IFREG) return@memScoped null
        val mtimeMs = st.st_mtimespec.tv_sec * 1000L + st.st_mtimespec.tv_nsec / 1_000_000L
        FileFingerprint(st.st_size, mtimeMs)
    }

    override fun listNames(dirPath: String): List<String> {
        val dir = opendir(dirPath) ?: return emptyList()
        return try {
            buildList {
                while (true) {
                    val name = readdir(dir)?.pointed?.d_name?.toKString() ?: break
                    if (name != "." && name != "..") add(name)
                }
            }.sorted()
        } finally {
            closedir(dir)
        }
    }

    override fun deleteIfExists(path: String): Boolean {
        if (unlink(path) == 0) return true
        val err = errno
        if (err == ENOENT || err == ENOTDIR) return false
        throw classifyPosixError("unlink('$path')", err)
    }

    override fun atomicWriteFile(dirPath: String, fileName: String, bytes: ByteArray) {
        require(fileName.isNotBlank() && '/' !in fileName && fileName != "." && fileName != "..") { "Invalid fileName '$fileName'." }
        mkdirs(dirPath, syncNewParents = true)
        val target = FlogPaths.join(dirPath, fileName)
        val tmp = FlogPaths.join(dirPath, ".$fileName.${counterLock.withIosLock { ++tempCounter }}.tmp")
        var moved = false
        try {
            writeAndFullSyncTemp(tmp, bytes)
            if (rename(tmp, target) != 0) throw classifyPosixError("rename('$tmp', '$target')", errno)
            moved = true
            syncDirectory(dirPath)
        } finally {
            if (!moved) unlink(tmp)
        }
    }

    override fun syncDirectory(dirPath: String) {
        val fd = retryPosixInt { open(dirPath, O_RDONLY or O_DIRECTORY or O_CLOEXEC) }
        if (fd < 0) throw classifyPosixError("open dir '$dirPath' for sync", errno)
        try { iosFullFsync(fd, dirPath) } finally { close(fd) }
    }

    override fun tryAcquireLock(lockFilePath: String, ownerId: String): OwnerLockHandle? =
        IosCanonicalLockRegistry.tryAcquire(lockFilePath, ownerId)

    override fun readLockEpochHint(lockFilePath: String): Long? =
        IosCanonicalLockRegistry.readEpochHint(lockFilePath)

    override fun openAppendChannel(path: String, createIfMissing: Boolean): PlatformAppendChannel {
        if (createIfMissing) FlogPaths.parentOf(path)?.let { mkdirs(it, syncNewParents = true) }
        val flags = if (createIfMissing) O_RDWR or O_CREAT or O_CLOEXEC else O_RDWR or O_CLOEXEC
        val fd = retryPosixInt { open(path, flags, IOS_FILE_MODE_0600) }
        if (fd < 0) throw classifyPosixError("open('$path') for append", errno)
        return IosAppendChannel(path, fd)
    }

    override fun openReadChannel(path: String): PlatformReadChannel? {
        val fd = retryPosixInt { open(path, O_RDONLY or O_CLOEXEC) }
        if (fd < 0) {
            val err = errno
            if (err == ENOENT || err == ENOTDIR) return null
            throw classifyPosixError("open('$path') for read", err)
        }
        return IosReadChannel(path, fd)
    }

    override fun activeLockCount(ownerId: String?): Int = IosCanonicalLockRegistry.activeLockCount(ownerId)
    override fun quiesceForSuspension(ownerId: String?): Int = IosCanonicalLockRegistry.quiesceForSuspension(ownerId)

    private fun writeAndFullSyncTemp(tmpPath: String, bytes: ByteArray) {
        val fd = retryPosixInt { open(tmpPath, O_WRONLY or O_CREAT or O_EXCL or O_CLOEXEC, IOS_FILE_MODE_0600) }
        if (fd < 0) throw classifyPosixError("open('$tmpPath')", errno)
        var closed = false
        try {
            pwriteAllToFd(fd, tmpPath, 0L, bytes, 0, bytes.size)
            iosFullFsync(fd, tmpPath)
            closed = true
            if (close(fd) != 0) throw classifyPosixError("close('$tmpPath')", errno)
        } finally {
            if (!closed) close(fd)
        }
    }

    private fun isIosDirectory(path: String): Boolean = memScoped {
        val st = alloc<stat>()
        stat(path, st.ptr) == 0 && (st.st_mode.toInt() and S_IFMT) == S_IFDIR
    }
}

@OptIn(ExperimentalForeignApi::class)
private open class IosReadChannel(protected val path: String, protected val fd: Int) : PlatformReadChannel {
    private var closed = false

    override fun size(): Long = memScoped {
        val st = alloc<stat>()
        if (fstat(fd, st.ptr) != 0) throw classifyPosixError("fstat('$path')", errno)
        st.st_size
    }

    override fun pread(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
        require(offset >= 0L && dstOffset >= 0 && length >= 0 && dstOffset + length <= dst.size) { "Invalid pread bounds." }
        return preadFromFd(fd, path, offset, dst, dstOffset, length)
    }

    override fun close() {
        if (closed) return
        closed = true
        if (close(fd) != 0) throw classifyPosixError("close('$path')", errno)
    }
}

@OptIn(ExperimentalForeignApi::class)
private class IosAppendChannel(path: String, fd: Int) : IosReadChannel(path, fd), PlatformAppendChannel {
    override fun pwriteAll(offset: Long, src: ByteArray, srcOffset: Int, length: Int) {
        require(offset >= 0L && srcOffset >= 0 && length >= 0 && srcOffset + length <= src.size) { "Invalid pwrite bounds." }
        pwriteAllToFd(fd, path, offset, src, srcOffset, length)
    }

    override fun appendAll(src: ByteArray, srcOffset: Int, length: Int): Long {
        val start = size(); pwriteAll(start, src, srcOffset, length); return start
    }

    override fun force(fullSync: Boolean): SyncOutcome = if (fullSync) iosFullFsync(fd, path) else iosPlainFsync(fd, path)

    override fun truncate(newSize: Long) {
        require(newSize >= 0L) { "newSize must not be negative: $newSize." }
        if (retryPosixInt { ftruncate(fd, newSize) } != 0) throw classifyPosixError("ftruncate('$path', $newSize)", errno)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun preadFromFd(fd: Int, path: String, offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
    if (length == 0) return 0
    var total = 0
    dst.usePinned { pinned ->
        while (total < length) {
            val n = pread(fd, pinned.addressOf(dstOffset + total), (length - total).convert(), offset + total)
            if (n < 0L) { if (errno == EINTR) continue; throw classifyPosixError("pread('$path')", errno) }
            if (n == 0L) break
            total += n.toInt()
        }
    }
    return total
}

@OptIn(ExperimentalForeignApi::class)
internal fun pwriteAllToFd(fd: Int, path: String, offset: Long, src: ByteArray, srcOffset: Int, length: Int) {
    if (length == 0) return
    var written = 0
    src.usePinned { pinned ->
        while (written < length) {
            val n = pwrite(fd, pinned.addressOf(srcOffset + written), (length - written).convert(), offset + written)
            if (n < 0L) { if (errno == EINTR) continue; throw classifyPosixError("pwrite('$path')", errno) }
            if (n == 0L) throw StorageIoException("pwrite('$path') returned 0 bytes.")
            written += n.toInt()
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun iosFullFsync(fd: Int, path: String): SyncOutcome {
    while (true) {
        if (fcntl(fd, F_FULLFSYNC, 0) == 0) return SyncOutcome.FULL_SYNC
        val err = errno
        if (err == EINTR) continue
        if (err == ENOTSUP || err == EINVAL) return iosPlainFsync(fd, path)
        throw classifyPosixError("fcntl(F_FULLFSYNC, '$path')", err)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun iosPlainFsync(fd: Int, path: String): SyncOutcome {
    while (true) {
        if (fsync(fd) == 0) return SyncOutcome.FALLBACK_FSYNC
        val err = errno
        if (err == EINTR) continue
        throw classifyPosixError("fsync('$path')", err)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal inline fun retryPosixInt(call: () -> Int): Int {
    while (true) { val rc = call(); if (rc >= 0 || errno != EINTR) return rc }
}

@OptIn(ExperimentalForeignApi::class)
internal fun classifyPosixError(context: String, err: Int): RuntimeException {
    val detail = strerror(err)?.toKString() ?: "errno=$err"
    return when (err) {
        ENOSPC, EDQUOT -> StorageDiskFullException("$context: $detail")
        EPERM, EACCES -> StorageProtectedUnavailableException("$context: $detail")
        else -> StorageIoException("$context: $detail")
    }
}
