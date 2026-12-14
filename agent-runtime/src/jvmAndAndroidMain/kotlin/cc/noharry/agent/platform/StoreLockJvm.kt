package cc.noharry.agent.platform

import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean

actual object PlatformStoreLocks {
    actual fun tryAcquire(lockFilePath: String): StoreLock? {
        require(lockFilePath.isNotBlank()) { "lockFilePath must not be blank." }
        val path = Paths.get(lockFilePath)
        path.parent?.let(Files::createDirectories)
        val channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        return try {
            val fileLock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (fileLock == null) {
                channel.close()
                null
            } else {
                JvmStoreLock(channel, fileLock)
            }
        } catch (failure: Throwable) {
            runCatching { channel.close() }
            throw failure
        }
    }
}

private class JvmStoreLock(
    private val channel: FileChannel,
    private val fileLock: FileLock,
) : StoreLock {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        var firstFailure: Throwable? = null
        try {
            if (fileLock.isValid) {
                fileLock.release()
            }
        } catch (failure: Throwable) {
            firstFailure = failure
        } finally {
            try {
                channel.close()
            } catch (failure: Throwable) {
                if (firstFailure == null) firstFailure = failure else firstFailure.addSuppressed(failure)
            }
        }
        firstFailure?.let { throw it }
    }
}
