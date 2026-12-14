package cc.noharry.agent.platform

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicLong

actual object DurableFileOps {
    private val tempCounter = AtomicLong(0L)

    actual fun writeAtomically(dirPath: String, fileName: String, bytes: ByteArray) {
        validateAtomicFileName(fileName)
        val dir = Paths.get(dirPath)
        Files.createDirectories(dir)
        val target = dir.resolve(fileName)
        val temp = dir.resolve(".$fileName.${PlatformClock.monotonicNanos()}.${tempCounter.incrementAndGet()}.tmp")
        var renamed = false
        try {
            writeAndSyncFile(temp, bytes)
            atomicMove(temp, target)
            renamed = true
            syncDirectory(dirPath)
        } finally {
            if (!renamed) {
                runCatching { Files.deleteIfExists(temp) }
            }
        }
    }

    actual fun syncDirectory(dirPath: String) {
        val dir = Paths.get(dirPath)
        FileChannel.open(dir, StandardOpenOption.READ).use { channel ->
            channel.force(true)
        }
    }

    actual fun readBytesOrNull(path: String): ByteArray? {
        val target = Paths.get(path)
        if (!Files.isRegularFile(target)) return null
        return try {
            Files.readAllBytes(target)
        } catch (_: NoSuchFileException) {
            null
        }
    }

    actual fun deleteIfExists(path: String): Boolean =
        Files.deleteIfExists(Paths.get(path))

    actual fun exists(path: String): Boolean =
        Files.exists(Paths.get(path))

    actual fun listFileNames(dirPath: String): List<String> {
        val dir = Paths.get(dirPath)
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.newDirectoryStream(dir).use { stream ->
            stream.map { entry -> entry.fileName.toString() }.sorted()
        }
    }

    actual fun mkdirs(dirPath: String) {
        if (dirPath.isBlank()) return
        Files.createDirectories(Paths.get(dirPath))
    }

    private fun writeAndSyncFile(path: Path, bytes: ByteArray) {
        FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
            channel.force(true)
        }
    }

    private fun atomicMove(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

internal actual fun platformTempDirectoryPath(): String =
    System.getProperty("java.io.tmpdir") ?: "/tmp"
