package cc.noharry.agent.store.file.platform

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

@InternalAgentRuntimeApi
actual fun defaultPlatformFileStore(): PlatformFileStore = JvmPlatformFileStore

@InternalAgentRuntimeApi
actual val defaultFileIoDispatcher: CoroutineDispatcher get() = Dispatchers.IO

/** JVM and Android API 26+ `PlatformFileStore` over JDK 17 `FileChannel` and `JvmCanonicalLockRegistry`. */
internal object JvmPlatformFileStore : PlatformFileStore {
    private val osLower: String = (System.getProperty("os.name") ?: "").lowercase(Locale.ROOT)
    private val isWindows: Boolean = "win" in osLower
    private val isMac: Boolean = "mac" in osLower
    private val tempCounter = AtomicLong(0L)
    private val confirmedDirs = ConcurrentHashMap.newKeySet<String>()

    override val capabilities: PlatformFsCapabilities = PlatformFsCapabilities(
        supportsDirSync = !isWindows,
        isCopyOnWrite = isMac,
        supportsFullFsync = isMac,
        defaultSectorAlignBarriers = !isMac,
    )

    override fun canonicalize(path: String): String {
        val raw = Paths.get(path).toAbsolutePath().normalize()
        if (Files.exists(raw)) return raw.toRealPath().toString()
        val tail = ArrayDeque<Path>()
        var cur: Path? = raw
        while (cur != null && !Files.exists(cur)) {
            cur.fileName?.let(tail::addFirst)
            cur = cur.parent
        }
        var base = cur?.toRealPath() ?: return raw.toString()
        while (tail.isNotEmpty()) base = base.resolve(tail.removeFirst())
        return base.normalize().toString()
    }

    override fun mkdirs(dirPath: String, syncNewParents: Boolean) {
        if (dirPath.isBlank()) return
        val target = Paths.get(dirPath).toAbsolutePath().normalize()
        val key = target.toString()
        if (key in confirmedDirs && Files.isDirectory(target)) return
        val missing = ArrayDeque<Path>()
        var cur: Path? = target
        while (cur != null && !Files.exists(cur)) { missing.addFirst(cur); cur = cur.parent }
        runIo("Failed creating dir '$dirPath'") { Files.createDirectories(target) }
        if (syncNewParents && capabilities.supportsDirSync) {
            missing.forEach { it.parent?.let { p -> runCatching { syncDirectory(p.toString()) } } }
        }
        confirmedDirs += key
    }

    override fun exists(path: String): Boolean = Files.exists(Paths.get(path))

    override fun statFile(path: String): FileFingerprint? = try {
        val attrs = Files.readAttributes(Paths.get(path), BasicFileAttributes::class.java)
        if (!attrs.isRegularFile) null else FileFingerprint(attrs.size(), attrs.lastModifiedTime().toMillis())
    } catch (_: NoSuchFileException) {
        null
    } catch (failure: IOException) {
        throw classifyJvmIo("Failed stat '$path'", failure)
    }

    override fun listNames(dirPath: String): List<String> {
        val dir = Paths.get(dirPath)
        if (!Files.isDirectory(dir)) return emptyList()
        return try {
            Files.newDirectoryStream(dir).use { s -> s.map { it.fileName.toString() }.sorted() }
        } catch (_: NoSuchFileException) {
            emptyList()
        } catch (failure: IOException) {
            throw classifyJvmIo("Failed listing '$dirPath'", failure)
        }
    }

    override fun deleteIfExists(path: String): Boolean = runIo("Failed deleting '$path'") { Files.deleteIfExists(Paths.get(path)) }

    override fun atomicWriteFile(dirPath: String, fileName: String, bytes: ByteArray) {
        require(fileName.isNotBlank() && '/' !in fileName && '\\' !in fileName && fileName != "." && fileName != "..") {
            "Invalid atomic fileName: '$fileName'."
        }
        mkdirs(dirPath, syncNewParents = true)
        val dir = Paths.get(dirPath)
        val target = dir.resolve(fileName)
        val tmp = dir.resolve(".$fileName.${System.nanoTime()}.${tempCounter.incrementAndGet()}.tmp")
        var moved = false
        try {
            runIo("Failed writing temp '$tmp'") {
                FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                    writeChannelAll(ch, tmp.toString(), 0L, bytes, 0, bytes.size)
                    ch.force(true)
                }
            }
            atomicMoveStrict(tmp, target)
            moved = true
            syncDirectory(dirPath)
        } finally {
            if (!moved) runCatching { Files.deleteIfExists(tmp) }
        }
    }

    override fun syncDirectory(dirPath: String) {
        if (!capabilities.supportsDirSync) return
        val dir = Paths.get(dirPath)
        if (!Files.isDirectory(dir)) return
        runIo("Failed syncing dir '$dirPath'") { FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) } }
    }

    override fun tryAcquireLock(lockFilePath: String, ownerId: String): OwnerLockHandle? =
        JvmCanonicalLockRegistry.tryAcquire(lockFilePath, isWindows, ownerId)

    override fun readLockEpochHint(lockFilePath: String): Long? =
        JvmCanonicalLockRegistry.readEpochHint(lockFilePath, isWindows)

    override fun openAppendChannel(path: String, createIfMissing: Boolean): PlatformAppendChannel {
        val target = Paths.get(path)
        if (createIfMissing) target.parent?.let { mkdirs(it.toString(), syncNewParents = true) }
        val opts = if (createIfMissing) arrayOf(StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
        else arrayOf(StandardOpenOption.READ, StandardOpenOption.WRITE)
        return JvmAppendChannel(path, runIo("Failed opening '$path'") { FileChannel.open(target, *opts) })
    }

    override fun openReadChannel(path: String): PlatformReadChannel? = try {
        JvmReadChannel(path, FileChannel.open(Paths.get(path), StandardOpenOption.READ))
    } catch (_: NoSuchFileException) {
        null
    } catch (failure: IOException) {
        throw classifyJvmIo("Failed opening read channel '$path'", failure)
    }

    override fun activeLockCount(ownerId: String?): Int = JvmCanonicalLockRegistry.activeLockCount(ownerId)
    override fun quiesceForSuspension(ownerId: String?): Int = JvmCanonicalLockRegistry.quiesceForSuspension(ownerId)

    private fun atomicMoveStrict(source: Path, target: Path) {
        var backoffMs = 10L
        for (attempt in 1..5) {
            try {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                return
            } catch (denied: AccessDeniedException) {
                if (!isWindows || attempt == 5) throw classifyJvmIo("Atomic move denied '$target'", denied)
                LockSupport.parkNanos(backoffMs * 1_000_000L)
                if (Thread.currentThread().isInterrupted) throw StorageIoException("Interrupted retrying move '$target'.", denied)
                backoffMs *= 2L
            } catch (failure: IOException) {
                throw classifyJvmIo("Atomic move failed '$source' -> '$target'", failure)
            }
        }
    }
}

private open class JvmReadChannel(protected val path: String, protected val channel: FileChannel) : PlatformReadChannel {
    override fun size(): Long = runIo("Failed sizing '$path'") { channel.size() }

    override fun pread(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
        require(offset >= 0L && dstOffset >= 0 && length >= 0 && dstOffset + length <= dst.size) { "Invalid pread bounds." }
        if (length == 0) return 0
        val buf = ByteBuffer.wrap(dst, dstOffset, length)
        var pos = offset
        return runIo("Failed reading '$path' at $offset") {
            while (buf.hasRemaining()) {
                val n = channel.read(buf, pos)
                if (n <= 0) break
                pos += n
            }
            (pos - offset).toInt()
        }
    }

    override fun close() = runIo("Failed closing '$path'") { channel.close() }
}

private class JvmAppendChannel(path: String, channel: FileChannel) : JvmReadChannel(path, channel), PlatformAppendChannel {
    override fun pwriteAll(offset: Long, src: ByteArray, srcOffset: Int, length: Int) {
        require(offset >= 0L && srcOffset >= 0 && length >= 0 && srcOffset + length <= src.size) { "Invalid pwrite bounds." }
        runIo("Failed writing '$path' at $offset") { writeChannelAll(channel, path, offset, src, srcOffset, length) }
    }

    override fun appendAll(src: ByteArray, srcOffset: Int, length: Int): Long {
        val start = size()
        pwriteAll(start, src, srcOffset, length)
        return start
    }

    override fun force(fullSync: Boolean): SyncOutcome = runIo("Failed force($fullSync) on '$path'") {
        channel.force(fullSync); SyncOutcome.FULL_SYNC
    }

    override fun truncate(newSize: Long) {
        require(newSize >= 0L) { "newSize must not be negative: $newSize." }
        runIo("Failed truncating '$path' to $newSize") { channel.truncate(newSize) }
    }
}

private fun writeChannelAll(ch: FileChannel, path: String, offset: Long, src: ByteArray, srcOffset: Int, length: Int) {
    if (length == 0) return
    val buf = ByteBuffer.wrap(src, srcOffset, length)
    var pos = offset
    while (buf.hasRemaining()) {
        val n = ch.write(buf, pos)
        if (n <= 0) throw StorageIoException("Short write (0 bytes) to '$path' at $pos.")
        pos += n
    }
}

private inline fun <T> runIo(context: String, block: () -> T): T = try {
    block()
} catch (failure: IOException) {
    throw classifyJvmIo(context, failure)
}

internal fun classifyJvmIo(context: String, cause: Throwable): RuntimeException {
    if (cause is StorageDiskFullException || cause is StorageProtectedUnavailableException || cause is StorageIoException) return cause
    val msg = cause.message?.lowercase(Locale.ROOT).orEmpty()
    if ("no space" in msg || "disk quota" in msg || "not enough space" in msg || "enospc" in msg || "edquot" in msg) {
        return StorageDiskFullException("$context: ${cause.message}", cause)
    }
    return StorageIoException("$context: ${cause.message}", cause)
}
