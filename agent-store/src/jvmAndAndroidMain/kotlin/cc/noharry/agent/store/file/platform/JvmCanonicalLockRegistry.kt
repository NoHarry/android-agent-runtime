package cc.noharry.agent.store.file.platform

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide canonical-path OS lock registry for JVM and Android.
 *
 * Refuses same-process re-acquisition before opening a second `FileChannel`, preventing POSIX `fcntl` lock drops.
 */
internal object JvmCanonicalLockRegistry {
    private val guard = Any()
    private val held = HashMap<String, JvmOwnerLockHandle>()

    fun tryAcquire(lockFilePath: String, isWindows: Boolean, ownerId: String = PlatformFileStore.DEFAULT_LOCK_OWNER): OwnerLockHandle? {
        require(lockFilePath.isNotBlank()) { "lockFilePath must not be blank." }
        val canonical = canonicalizeLockPath(lockFilePath)
        val key = if (isWindows) canonical.lowercase(Locale.ROOT) else canonical
        synchronized(guard) {
            if (key in held) return null
            val channel = openLockChannel(canonical)
            val fileLock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            } catch (failure: Throwable) {
                runCatching { channel.close() }
                throw classifyJvmIo("Failed to lock '$canonical'", failure)
            }
            if (fileLock == null) {
                runCatching { channel.close() }
                return null
            }
            return JvmOwnerLockHandle(key, canonical, ownerId, channel, fileLock).also { held[key] = it }
        }
    }

    /**
     * Reads lock epoch metadata safely without ever opening+closing a second FD on an in-process held lock,
     * eliminating POSIX `fcntl` lock-drop hazards across `FlogSessionStore` instances in the same JVM.
     */
    fun readEpochHint(lockFilePath: String, isWindows: Boolean): Long? {
        if (lockFilePath.isBlank()) return null
        val canonical = canonicalizeLockPathIfExists(lockFilePath) ?: return null
        val key = if (isWindows) canonical.lowercase(Locale.ROOT) else canonical
        synchronized(guard) {
            held[key]?.let { return it.readEpochHeader() }
            val path = Paths.get(canonical)
            if (!Files.exists(path)) return null
            return try {
                FileChannel.open(path, StandardOpenOption.READ).use { ch -> readEpochFromChannel(ch, canonical) }
            } catch (_: NoSuchFileException) {
                null
            } catch (failure: IOException) {
                throw classifyJvmIo("Failed reading lock epoch hint '$canonical'", failure)
            }
        }
    }

    fun activeLockCount(ownerId: String? = null): Int = synchronized(guard) {
        if (ownerId == null) held.size else held.values.count { it.ownerId == ownerId }
    }

    fun quiesceForSuspension(ownerId: String? = null): Int = synchronized(guard) {
        held.values.filter { ownerId == null || it.ownerId == ownerId }
    }.count { it.closeInternal() }

    internal fun releaseEntry(key: String, handle: JvmOwnerLockHandle, channel: FileChannel, fileLock: FileLock) {
        var firstFailure: Throwable? = null
        synchronized(guard) {
            try {
                if (fileLock.isValid) fileLock.release()
            } catch (failure: Throwable) {
                firstFailure = failure
            } finally {
                try {
                    channel.close()
                } catch (failure: Throwable) {
                    if (firstFailure == null) firstFailure = failure else firstFailure.addSuppressed(failure)
                } finally {
                    if (held[key] === handle) held.remove(key)
                }
            }
        }
        firstFailure?.let { throw classifyJvmIo("Failed closing lock '${handle.canonicalPath}'", it) }
    }

    private fun canonicalizeLockPath(lockFilePath: String): String {
        val abs = Paths.get(lockFilePath).toAbsolutePath().normalize()
        val resolvedParent = abs.parent?.also(Files::createDirectories)?.toRealPath() ?: abs.root
        return resolvedParent.resolve(abs.fileName).toString()
    }

    private fun canonicalizeLockPathIfExists(lockFilePath: String): String? {
        val abs = Paths.get(lockFilePath).toAbsolutePath().normalize()
        val parent = abs.parent ?: return abs.toString()
        if (!Files.exists(parent)) return null
        return parent.toRealPath().resolve(abs.fileName).toString()
    }

    private fun openLockChannel(canonical: String): FileChannel = try {
        FileChannel.open(Paths.get(canonical), StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
    } catch (failure: IOException) {
        throw classifyJvmIo("Failed opening lock file '$canonical'", failure)
    }
}

internal fun readEpochFromChannel(channel: FileChannel, canonicalPath: String): Long? = try {
    val bytes = ByteArray(LockEpochHeader.SIZE_BYTES)
    val buf = ByteBuffer.wrap(bytes)
    var pos = 0L
    while (buf.hasRemaining()) {
        val n = channel.read(buf, pos)
        if (n <= 0) break
        pos += n
    }
    if (pos < LockEpochHeader.SIZE_BYTES) null else LockEpochHeader.decode(bytes)
} catch (failure: IOException) {
    throw classifyJvmIo("Failed reading epoch header from '$canonicalPath'", failure)
}

internal class JvmOwnerLockHandle(
    private val key: String,
    override val canonicalPath: String,
    internal val ownerId: String,
    private val channel: FileChannel,
    private val fileLock: FileLock,
) : OwnerLockHandle {
    private val closed = AtomicBoolean(false)

    override val isHeld: Boolean get() = !closed.get() && fileLock.isValid

    override fun readEpochHeader(): Long? {
        check(!closed.get()) { "Lock handle for '$canonicalPath' is closed." }
        return readEpochFromChannel(channel, canonicalPath)
    }

    override fun writeEpochHeader(epoch: Long) {
        check(!closed.get()) { "Lock handle for '$canonicalPath' is closed." }
        val buf = ByteBuffer.wrap(LockEpochHeader.encode(epoch))
        try {
            var pos = 0L
            while (buf.hasRemaining()) {
                val n = channel.write(buf, pos)
                if (n <= 0) throw StorageIoException("Short write (0 bytes) to lock epoch '$canonicalPath'.")
                pos += n
            }
            channel.force(false)
        } catch (failure: IOException) {
            throw classifyJvmIo("Failed writing epoch header to '$canonicalPath'", failure)
        }
    }

    override fun close() { closeInternal() }

    internal fun closeInternal(): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        JvmCanonicalLockRegistry.releaseEntry(key, this, channel, fileLock)
        return true
    }
}
