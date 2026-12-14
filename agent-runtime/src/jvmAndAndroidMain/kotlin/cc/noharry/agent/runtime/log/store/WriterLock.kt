package cc.noharry.agent.runtime.log.store

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

/**
 * The lock of the process that writes a storage root (`docs/design/log-as-source-detail.md` 1.9): `<root>/writer.lock`,
 * locked with `FileChannel.tryLock` on a [RandomAccessFile] opened once per process and root and kept open while the
 * lock is held. Closing any channel of a locked file releases the process's lock on it, so the file is never opened
 * twice in a process; a second holder in the same process is refused, as one in another process is.
 */
internal fun interface WriterLocks {
    /** The lock of [file]; null when another holder has it. Throws when the file cannot be opened. */
    fun tryAcquire(file: File): HeldWriterLock?

    companion object {
        /** The process's locks, by canonical path. */
        val PROCESS: WriterLocks = ProcessWriterLocks()
    }
}

/** A writer lock held; [release] gives it up, once. */
internal fun interface HeldWriterLock {
    fun release()
}

private class ProcessWriterLocks : WriterLocks {
    private val held = HashMap<String, Held>()

    override fun tryAcquire(file: File): HeldWriterLock? {
        val path = file.canonicalPath
        synchronized(held) {
            if (path in held) return null
            val access = RandomAccessFile(file, "rw")
            val lock: FileLock? = try {
                access.channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            } catch (failure: Throwable) {
                runCatching { access.close() }
                throw failure
            }
            if (lock == null) {
                access.close()
                return null
            }
            val entry = Held(path, access, lock)
            held[path] = entry
            return entry
        }
    }

    private inner class Held(val path: String, val access: RandomAccessFile, val lock: FileLock) : HeldWriterLock {
        private var released = false

        override fun release() {
            synchronized(held) {
                if (released) return
                released = true
                held.remove(path)
                runCatching { lock.release() }
                runCatching { access.close() }
            }
        }
    }
}
