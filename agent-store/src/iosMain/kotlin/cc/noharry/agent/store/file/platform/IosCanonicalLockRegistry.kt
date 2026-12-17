package cc.noharry.agent.store.file.platform

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.Foundation.NSRecursiveLock
import platform.posix.*

/**
 * Process-wide canonical-path BSD `flock` lock registry for iOS (`iosArm64`, `iosSimulatorArm64`).
 *
 * Tracks every active lock FD for Apple `0xdead10cc` `quiesceForSuspension()` draining and verifies `(st_dev, st_ino)`.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosCanonicalLockRegistry {
    private val guard = NSRecursiveLock()
    private val held = HashMap<String, IosOwnerLockHandle>()

    fun tryAcquire(lockFilePath: String, ownerId: String = PlatformFileStore.DEFAULT_LOCK_OWNER): OwnerLockHandle? {
        require(lockFilePath.isNotBlank()) { "lockFilePath must not be blank." }
        FlogPaths.parentOf(lockFilePath)?.let { IosPlatformFileStore.mkdirs(it, syncNewParents = true) }
        val canonical = canonicalizeIosPath(lockFilePath)
        return guard.withIosLock {
            if (canonical in held) return@withIosLock null
            val fd = acquireVerifiedFlock(canonical) ?: return@withIosLock null
            IosOwnerLockHandle(canonical, ownerId, fd).also { held[canonical] = it }
        }
    }

    /** Reads lock epoch metadata through the held FD if owned in-process, or safely under the registry lock if unheld. */
    fun readEpochHint(lockFilePath: String): Long? {
        if (lockFilePath.isBlank()) return null
        val canonical = canonicalizeIosPath(lockFilePath)
        return guard.withIosLock {
            held[canonical]?.let { return@withIosLock it.readEpochHeader() }
            val fd = retryPosixInt { open(canonical, O_RDONLY or O_CLOEXEC) }
            if (fd < 0) {
                val err = errno
                if (err == ENOENT || err == ENOTDIR) return@withIosLock null
                throw classifyPosixError("open('$canonical') for lock hint", err)
            }
            try {
                val bytes = ByteArray(LockEpochHeader.SIZE_BYTES)
                val n = preadFromFd(fd, canonical, 0L, bytes, 0, bytes.size)
                if (n < LockEpochHeader.SIZE_BYTES) null else LockEpochHeader.decode(bytes)
            } finally {
                close(fd)
            }
        }
    }

    fun activeLockCount(ownerId: String? = null): Int = guard.withIosLock {
        if (ownerId == null) held.size else held.values.count { it.ownerId == ownerId }
    }

    fun quiesceForSuspension(ownerId: String? = null): Int = guard.withIosLock {
        held.values.filter { ownerId == null || it.ownerId == ownerId }
    }.count { it.closeInternal() }

    internal fun releaseEntry(canonical: String, handle: IosOwnerLockHandle, fd: Int) {
        var firstErr: RuntimeException? = null
        guard.withIosLock {
            if (retryPosixInt { flock(fd, LOCK_UN) } != 0) firstErr = classifyPosixError("flock(LOCK_UN) '$canonical'", errno)
            if (close(fd) != 0 && firstErr == null) firstErr = classifyPosixError("close '$canonical'", errno)
            if (held[canonical] === handle) held.remove(canonical)
        }
        firstErr?.let { throw it }
    }

    private fun acquireVerifiedFlock(canonical: String): Int? {
        repeat(2) {
            val fd = retryPosixInt { open(canonical, O_CREAT or O_RDWR or O_CLOEXEC, IOS_FILE_MODE_0600) }
            if (fd < 0) throw classifyPosixError("open('$canonical') for lock failed", errno)
            if (retryPosixInt { flock(fd, LOCK_EX or LOCK_NB) } != 0) {
                val err = errno; close(fd)
                if (err == EWOULDBLOCK || err == EAGAIN) return null
                throw classifyPosixError("flock('$canonical') failed", err)
            }
            if (sameInode(fd, canonical)) return fd
            retryPosixInt { flock(fd, LOCK_UN) }; close(fd)
        }
        return null
    }

    private fun sameInode(fd: Int, path: String): Boolean = memScoped {
        val a = alloc<stat>(); val b = alloc<stat>()
        fstat(fd, a.ptr) == 0 && stat(path, b.ptr) == 0 && a.st_dev == b.st_dev && a.st_ino == b.st_ino
    }
}

@OptIn(ExperimentalForeignApi::class)
internal class IosOwnerLockHandle(
    override val canonicalPath: String,
    internal val ownerId: String,
    private val fd: Int,
) : OwnerLockHandle {
    private val lock = NSRecursiveLock()
    private var closed = false

    override val isHeld: Boolean get() = lock.withIosLock { !closed }

    override fun readEpochHeader(): Long? {
        check(isHeld) { "Lock handle for '$canonicalPath' is closed." }
        val bytes = ByteArray(LockEpochHeader.SIZE_BYTES)
        val n = preadFromFd(fd, canonicalPath, 0L, bytes, 0, bytes.size)
        return if (n < LockEpochHeader.SIZE_BYTES) null else LockEpochHeader.decode(bytes)
    }

    override fun writeEpochHeader(epoch: Long) {
        check(isHeld) { "Lock handle for '$canonicalPath' is closed." }
        val bytes = LockEpochHeader.encode(epoch)
        pwriteAllToFd(fd, canonicalPath, 0L, bytes, 0, bytes.size)
        iosPlainFsync(fd, canonicalPath)
    }

    override fun close() { closeInternal() }

    internal fun closeInternal(): Boolean {
        val doClose = lock.withIosLock { if (closed) false else { closed = true; true } }
        if (!doClose) return false
        IosCanonicalLockRegistry.releaseEntry(canonicalPath, this, fd)
        return true
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun canonicalizeIosPath(path: String): String {
    val raw = path.replace('\\', '/')
    val abs = if (raw.startsWith('/')) raw else "${currentIosCwd().trimEnd('/')}/$raw"
    resolveIosRealPath(abs)?.let { return it }
    val parts = abs.split('/').filter { it.isNotEmpty() }
    val tail = ArrayDeque<String>()
    var idx = parts.size
    var base: String? = null
    while (idx > 0) {
        tail.addFirst(parts[--idx])
        val prefix = if (idx == 0) "/" else "/" + parts.subList(0, idx).joinToString("/")
        resolveIosRealPath(prefix)?.let { base = it; break }
    }
    val segs = ArrayList<String>()
    (base ?: "/").split('/').forEach { if (it.isNotEmpty() && it != ".") segs += it }
    for (p in tail) when {
        p.isEmpty() || p == "." -> Unit
        p == ".." -> if (segs.isNotEmpty()) segs.removeAt(segs.lastIndex)
        else -> segs += p
    }
    return "/" + segs.joinToString("/")
}

@OptIn(ExperimentalForeignApi::class)
private fun currentIosCwd(): String = memScoped {
    val buf = allocArray<ByteVar>(4096)
    getcwd(buf, 4096.convert())?.toKString()?.ifEmpty { "/" } ?: "/"
}

@OptIn(ExperimentalForeignApi::class)
private fun resolveIosRealPath(path: String): String? {
    val resolved = realpath(path, null) ?: return null
    return try { resolved.toKString() } finally { free(resolved) }
}

internal inline fun <T> NSRecursiveLock.withIosLock(block: () -> T): T {
    lock()
    return try { block() } finally { unlock() }
}

internal const val IOS_FILE_MODE_0600: Int = 0x180
internal const val IOS_DIR_MODE_0755: Int = 0x1ED
