package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.posix.EEXIST
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.close
import platform.posix.closedir
import platform.posix.errno
import platform.posix.fsync
import platform.posix.mkdir
import platform.posix.open
import platform.posix.opendir
import platform.posix.read
import platform.posix.readdir
import platform.posix.rename
import platform.posix.unlink
import platform.posix.write

internal actual fun canonicalizeTaskStorePath(path: String): String =
    path.replace('\\', '/').replace(Regex("/+"), "/").trimEnd('/').ifEmpty { "/" }

internal actual fun defaultMcpTaskPersistencePort(rootDir: String, fileName: String): McpTaskPersistencePort =
    IosFileMcpTaskPersistencePort(canonicalizeTaskStorePath("${rootDir.trimEnd('/')}/$fileName"), fileName)

@OptIn(ExperimentalForeignApi::class)
private class IosFileMcpTaskPersistencePort(
    private val canonicalPath: String,
    private val fileName: String,
) : McpTaskPersistencePort {
    private val dirPath: String = canonicalPath.substringBeforeLast('/', "/")
    private val mutex: Mutex = mutexForPath(canonicalPath)

    override suspend fun readBytes(): ByteArray? = withContext(Dispatchers.IO) {
        mutex.withLock { readAllIosBytes(canonicalPath) }
    }

    override suspend fun writeBytesAtomically(bytes: ByteArray) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureIosDirs(dirPath)
            val tmp = "$dirPath/.$fileName.${nextTempId()}.tmp"
            var moved = false
            try {
                writeIosFileAndSync(tmp, bytes)
                if (rename(tmp, canonicalPath) != 0) throw IllegalStateException("rename('$tmp' -> '$canonicalPath') failed: errno=$errno")
                moved = true
            } finally {
                if (!moved) unlink(tmp)
            }
        }
    }

    override suspend fun cleanupStaleTempFiles() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val dir = opendir(dirPath) ?: return@withLock
            try {
                while (true) {
                    val name = readdir(dir)?.pointed?.d_name?.toKString() ?: break
                    if (isStaleTaskTempFile(name, fileName)) unlink("$dirPath/$name")
                }
            } finally {
                closedir(dir)
            }
        }
    }

    private companion object {
        val registryLock = KitReentrantLock()
        val pathMutexes = LinkedHashMap<String, Mutex>()
        var tempSeq = 0L

        fun mutexForPath(canonical: String): Mutex = registryLock.withLock {
            pathMutexes.getOrPut(canonical) { Mutex() }
        }

        fun nextTempId(): Long = registryLock.withLock { ++tempSeq }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun ensureIosDirs(dirPath: String) {
    val parts = dirPath.split('/').filter { it.isNotEmpty() }
    var cur = if (dirPath.startsWith('/')) "" else "."
    for (p in parts) {
        cur = if (cur.isEmpty()) "/$p" else "$cur/$p"
        if (mkdir(cur, 0x1ED.convert()) != 0 && errno != EEXIST) continue
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun readAllIosBytes(path: String): ByteArray? {
    val fd = open(path, O_RDONLY or O_CLOEXEC)
    if (fd < 0) return null
    return try {
        val chunks = mutableListOf<ByteArray>()
        var total = 0
        val buf = ByteArray(8192)
        while (true) {
            val n = buf.usePinned { read(fd, it.addressOf(0), buf.size.convert()).toInt() }
            if (n <= 0) break
            chunks += buf.copyOf(n)
            total += n
        }
        ByteArray(total).also { out ->
            var off = 0
            for (c in chunks) { c.copyInto(out, off); off += c.size }
        }
    } finally {
        close(fd)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun writeIosFileAndSync(path: String, bytes: ByteArray) {
    val fd = open(path, O_WRONLY or O_CREAT or O_EXCL or O_CLOEXEC, 0x180)
    if (fd < 0) throw IllegalStateException("open('$path') failed: errno=$errno")
    try {
        var off = 0
        bytes.usePinned { pinned ->
            while (off < bytes.size) {
                val n = write(fd, pinned.addressOf(off), (bytes.size - off).convert()).toInt()
                if (n <= 0) throw IllegalStateException("write('$path') failed: errno=$errno")
                off += n
            }
        }
        fsync(fd)
    } finally {
        close(fd)
    }
}
