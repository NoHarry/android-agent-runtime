package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal actual fun canonicalizeTaskStorePath(path: String): String {
    val raw = Paths.get(path).toAbsolutePath().normalize()
    if (Files.exists(raw)) return raw.toRealPath().toString()
    val parent = raw.parent
    val resolvedParent = if (parent != null && Files.exists(parent)) parent.toRealPath() else parent
    return if (resolvedParent != null) resolvedParent.resolve(raw.fileName).toString() else raw.toString()
}

internal actual fun defaultMcpTaskPersistencePort(rootDir: String, fileName: String): McpTaskPersistencePort =
    JvmFileMcpTaskPersistencePort(canonicalizeTaskStorePath(joinTaskPath(rootDir, fileName)), fileName)

private class JvmFileMcpTaskPersistencePort(
    private val canonicalPath: String,
    private val fileName: String,
) : McpTaskPersistencePort {
    private val path: Path = Paths.get(canonicalPath)
    private val mutex: Mutex = mutexForPath(canonicalPath)

    override suspend fun readBytes(): ByteArray? = withContext(Dispatchers.IO) {
        mutex.withLock { if (Files.exists(path)) Files.readAllBytes(path) else null }
    }

    override suspend fun writeBytesAtomically(bytes: ByteArray) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val dir = path.parent ?: Paths.get(".")
            Files.createDirectories(dir)
            val tmp = dir.resolve(".$fileName.${TEMP_SEQ.incrementAndGet()}.tmp")
            var moved = false
            try {
                FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                    val buf = ByteBuffer.wrap(bytes)
                    while (buf.hasRemaining()) ch.write(buf)
                    ch.force(true)
                }
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                moved = true
            } finally {
                if (!moved) runCatching { Files.deleteIfExists(tmp) }
            }
        }
    }

    override suspend fun cleanupStaleTempFiles(): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val dir = path.parent ?: return@withLock
            if (!Files.isDirectory(dir)) return@withLock
            runCatching {
                Files.newDirectoryStream(dir).use { stream ->
                    for (entry in stream) {
                        val name = entry.fileName.toString()
                        if (isStaleTaskTempFile(name, fileName)) runCatching { Files.deleteIfExists(entry) }
                    }
                }
            }
            Unit
        }
    }

    private companion object {
        val TEMP_SEQ = AtomicLong(0L)
        val registryLock = KitReentrantLock()
        val pathMutexes = LinkedHashMap<String, Mutex>()

        fun mutexForPath(canonical: String): Mutex = registryLock.withLock {
            pathMutexes.getOrPut(canonical) { Mutex() }
        }
    }
}

private fun joinTaskPath(rootDir: String, child: String): String {
    val clean = rootDir.trimEnd('/', '\\')
    return if (clean.isEmpty()) "/$child" else "$clean/$child"
}
