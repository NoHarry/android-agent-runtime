package cc.noharry.agent.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import okio.Buffer
import platform.Foundation.NSTemporaryDirectory
import platform.posix.EEXIST
import platform.posix.EINTR
import platform.posix.EISDIR
import platform.posix.ENOENT
import platform.posix.ENOTDIR
import platform.posix.EPERM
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
import platform.posix.closedir
import platform.posix.errno
import platform.posix.fstat
import platform.posix.fsync
import platform.posix.mkdir
import platform.posix.open
import platform.posix.opendir
import platform.posix.read
import platform.posix.readdir
import platform.posix.rename
import platform.posix.rmdir
import platform.posix.stat
import platform.posix.strerror
import platform.posix.unlink
import platform.posix.write

@OptIn(ExperimentalForeignApi::class)
actual object DurableFileOps {
    private val counterLock = PlatformReentrantLock()
    private var tempCounter = 0L

    actual fun writeAtomically(dirPath: String, fileName: String, bytes: ByteArray) {
        validateAtomicFileName(fileName)
        mkdirs(dirPath)
        val targetPath = joinPath(dirPath, fileName)
        val tmpName = ".$fileName.${PlatformClock.monotonicNanos()}.${nextTempId()}.tmp"
        val tmpPath = joinPath(dirPath, tmpName)
        var renamed = false
        try {
            writeAndSyncTempFile(tmpPath, bytes)
            if (rename(tmpPath, targetPath) != 0) {
                throw IllegalStateException("rename('$tmpPath', '$targetPath') failed: ${posixError(errno)}")
            }
            renamed = true
            syncDirectory(dirPath)
        } finally {
            if (!renamed) {
                unlink(tmpPath)
            }
        }
    }

    actual fun syncDirectory(dirPath: String) {
        val fd = retryOpen { open(dirPath, O_RDONLY or O_DIRECTORY or O_CLOEXEC) }
        if (fd < 0) {
            throw IllegalStateException("open dir '$dirPath' for fsync failed: ${posixError(errno)}")
        }
        try {
            fsyncOrThrow(fd, dirPath)
        } finally {
            close(fd)
        }
    }

    actual fun readBytesOrNull(path: String): ByteArray? {
        val fd = retryOpen { open(path, O_RDONLY or O_CLOEXEC) }
        if (fd < 0) {
            val err = errno
            if (err == ENOENT || err == ENOTDIR) return null
            throw IllegalStateException("open('$path') for read failed: ${posixError(err)}")
        }
        return try {
            if (!isRegularFileDescriptor(fd)) return null
            readAllFromFd(fd, path)
        } finally {
            close(fd)
        }
    }

    actual fun deleteIfExists(path: String): Boolean {
        if (unlink(path) == 0) return true
        val err = errno
        if (err == ENOENT) return false
        if (err == EISDIR || err == EPERM) {
            if (rmdir(path) == 0) return true
            val rmdirErr = errno
            if (rmdirErr == ENOENT) return false
            throw IllegalStateException("rmdir('$path') failed: ${posixError(rmdirErr)}")
        }
        throw IllegalStateException("unlink('$path') failed: ${posixError(err)}")
    }

    actual fun exists(path: String): Boolean = memScoped {
        stat(path, alloc<stat>().ptr) == 0
    }

    actual fun listFileNames(dirPath: String): List<String> {
        val dir = opendir(dirPath) ?: return emptyList()
        return try {
            val names = mutableListOf<String>()
            while (true) {
                val entry = readdir(dir) ?: break
                val name = entry.pointed.d_name.toKString()
                if (name != "." && name != "..") {
                    names += name
                }
            }
            names.sorted()
        } finally {
            closedir(dir)
        }
    }

    actual fun mkdirs(dirPath: String) {
        val normalized = dirPath.trimEnd('/')
        if (normalized.isEmpty()) return
        val absolute = dirPath.startsWith('/')
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        var current = if (absolute) "" else "."
        for (segment in segments) {
            val parent = if (current.isEmpty()) "/" else current
            current = if (current.isEmpty()) "/$segment" else "$current/$segment"
            if (isDirectoryPath(current)) continue
            if (mkdir(current, DIR_MODE_0755.convert()) == 0) {
                syncDirectory(parent)
            } else {
                val err = errno
                if (err != EEXIST || !isDirectoryPath(current)) {
                    throw IllegalStateException("mkdir('$current') failed: ${posixError(err)}")
                }
            }
        }
    }

    private fun writeAndSyncTempFile(tmpPath: String, bytes: ByteArray) {
        val fd = retryOpen { open(tmpPath, O_WRONLY or O_CREAT or O_EXCL or O_CLOEXEC, FILE_MODE_0600) }
        if (fd < 0) {
            throw IllegalStateException("open('$tmpPath') failed: ${posixError(errno)}")
        }
        var closed = false
        try {
            writeAllToFd(fd, bytes, tmpPath)
            fsyncOrThrow(fd, tmpPath)
            closed = true
            if (close(fd) != 0) {
                throw IllegalStateException("close('$tmpPath') failed: ${posixError(errno)}")
            }
        } finally {
            if (!closed) {
                close(fd)
            }
        }
    }

    private fun writeAllToFd(fd: Int, bytes: ByteArray, path: String) {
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
                if (written == 0L) {
                    throw IllegalStateException("write('$path') returned 0 bytes.")
                }
                offset += written.toInt()
            }
        }
    }

    private fun readAllFromFd(fd: Int, path: String): ByteArray {
        val buffer = Buffer()
        val chunk = ByteArray(READ_CHUNK_BYTES)
        chunk.usePinned { pinned ->
            while (true) {
                val count = read(fd, pinned.addressOf(0), chunk.size.convert())
                if (count < 0) {
                    val err = errno
                    if (err == EINTR) continue
                    throw IllegalStateException("read('$path') failed: ${posixError(err)}")
                }
                if (count == 0L) break
                buffer.write(chunk, 0, count.toInt())
            }
        }
        return buffer.readByteArray()
    }

    private fun fsyncOrThrow(fd: Int, path: String) {
        while (true) {
            if (fsync(fd) == 0) return
            val err = errno
            if (err == EINTR) continue
            throw IllegalStateException("fsync('$path') failed: ${posixError(err)}")
        }
    }

    private fun isRegularFileDescriptor(fd: Int): Boolean = memScoped {
        val st = alloc<stat>()
        fstat(fd, st.ptr) == 0 && (st.st_mode.toInt() and S_IFMT) == S_IFREG
    }

    private fun isDirectoryPath(path: String): Boolean = memScoped {
        val st = alloc<stat>()
        stat(path, st.ptr) == 0 && (st.st_mode.toInt() and S_IFMT) == S_IFDIR
    }

    private fun nextTempId(): Long = counterLock.withLock {
        tempCounter += 1L
        tempCounter
    }
}

internal actual fun platformTempDirectoryPath(): String =
    NSTemporaryDirectory().trimEnd('/').ifEmpty { "/tmp" }

@OptIn(ExperimentalForeignApi::class)
internal fun posixError(err: Int): String =
    strerror(err)?.toKString() ?: "errno=$err"

internal fun parentDirectoryOf(path: String): String? {
    val trimmed = path.trimEnd('/')
    val slash = trimmed.lastIndexOf('/')
    return when {
        slash < 0 -> null
        slash == 0 -> "/"
        else -> trimmed.substring(0, slash)
    }
}

private inline fun retryOpen(call: () -> Int): Int {
    while (true) {
        val fd = call()
        if (fd >= 0 || errno != EINTR) return fd
    }
}

private fun joinPath(dirPath: String, fileName: String): String {
    val cleanDir = dirPath.trimEnd('/')
    return if (cleanDir.isEmpty()) "/$fileName" else "$cleanDir/$fileName"
}

private const val READ_CHUNK_BYTES = 8192
private const val FILE_MODE_0600 = 0x180
private const val DIR_MODE_0755 = 0x1ED
