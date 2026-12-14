package cc.noharry.agent.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.EWOULDBLOCK
import platform.posix.LOCK_EX
import platform.posix.LOCK_NB
import platform.posix.LOCK_UN
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_RDWR
import platform.posix.close
import platform.posix.errno
import platform.posix.flock
import platform.posix.open

@OptIn(ExperimentalForeignApi::class)
actual object PlatformStoreLocks {
    actual fun tryAcquire(lockFilePath: String): StoreLock? {
        require(lockFilePath.isNotBlank()) { "lockFilePath must not be blank." }
        parentDirectoryOf(lockFilePath)?.let(DurableFileOps::mkdirs)
        val fd = retryIntOnEintr { open(lockFilePath, O_CREAT or O_RDWR or O_CLOEXEC, FILE_MODE_0600) }
        if (fd < 0) {
            throw IllegalStateException("Failed to open lock file '$lockFilePath': ${posixError(errno)}")
        }
        val locked = retryIntOnEintr { flock(fd, LOCK_EX or LOCK_NB) }
        if (locked == 0) {
            return IosStoreLock(fd)
        }
        val err = errno
        close(fd)
        if (err == EWOULDBLOCK || err == EAGAIN) return null
        throw IllegalStateException("Failed to lock '$lockFilePath': ${posixError(err)}")
    }
}

@OptIn(ExperimentalForeignApi::class)
private class IosStoreLock(
    private val fd: Int,
) : StoreLock {
    private val closeLock = PlatformReentrantLock()
    private var closed = false

    override fun close() {
        val shouldClose = closeLock.withLock {
            if (closed) {
                false
            } else {
                closed = true
                true
            }
        }
        if (!shouldClose) return
        retryIntOnEintr { flock(fd, LOCK_UN) }
        close(fd)
    }
}

private inline fun retryIntOnEintr(call: () -> Int): Int {
    while (true) {
        val result = call()
        if (result >= 0 || errno != EINTR) return result
    }
}

private const val FILE_MODE_0600 = 0x180
