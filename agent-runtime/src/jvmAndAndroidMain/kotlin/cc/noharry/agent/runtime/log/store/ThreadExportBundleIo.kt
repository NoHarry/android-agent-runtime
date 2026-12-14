package cc.noharry.agent.runtime.log.store

import cc.noharry.agent.runtime.log.ThreadExportCodec
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Physical filesystem I/O helper strictly for `ThreadExporter` portable export bundles.
 * Lives under `runtime/log/store/` to satisfy `ConversationFileRules`.
 */
internal object ThreadExportBundleIo {
    /** Prepares [bundleDir], creating it if missing and validating it is not a regular file. */
    fun prepareDirectory(bundleDir: File) {
        if (bundleDir.exists() && !bundleDir.isDirectory) {
            throw IOException("Export bundle path is not a directory: ${bundleDir.path}")
        }
        if (!bundleDir.isDirectory && !bundleDir.mkdirs() && !bundleDir.isDirectory) {
            throw IOException("Cannot create export bundle directory: ${bundleDir.path}")
        }
    }

    /** Writes `records.jsonl` atomically into [bundleDir]. */
    fun writeRecords(bundleDir: File, bytes: ByteArray) {
        writeAtomicFile(File(bundleDir, ThreadExportCodec.RECORDS_FILE), bytes)
    }

    /** Writes one blob atomically into `<bundleDir>/blobs/<2-hex>/<sha256>`. */
    fun writeBlob(bundleDir: File, sha256: String, bytes: ByteArray) {
        require(LogSchema.isSha256(sha256)) { "Invalid blob hash: $sha256" }
        val shardDir = File(File(bundleDir, ThreadExportCodec.BLOBS_DIR), sha256.substring(0, 2))
        if (!shardDir.isDirectory && !shardDir.mkdirs() && !shardDir.isDirectory) {
            throw IOException("Cannot create export blob shard directory: ${shardDir.path}")
        }
        writeAtomicFile(File(shardDir, sha256), bytes)
    }

    /** Writes `manifest.json` atomically into [bundleDir]. */
    fun writeManifest(bundleDir: File, bytes: ByteArray) {
        writeAtomicFile(File(bundleDir, ThreadExportCodec.MANIFEST_FILE), bytes)
    }

    /** Reads `manifest.json` bytes from [bundleDir], or null when absent. */
    fun readManifest(bundleDir: File): ByteArray? = readRegularFile(File(bundleDir, ThreadExportCodec.MANIFEST_FILE))

    /** Reads `records.jsonl` bytes from [bundleDir], or null when absent. */
    fun readRecords(bundleDir: File): ByteArray? = readRegularFile(File(bundleDir, ThreadExportCodec.RECORDS_FILE))

    /** Reads `<bundleDir>/blobs/<2-hex>/<sha256>` bytes, or null when absent. */
    fun readBlob(bundleDir: File, sha256: String): ByteArray? {
        if (!LogSchema.isSha256(sha256)) return null
        val target = File(File(File(bundleDir, ThreadExportCodec.BLOBS_DIR), sha256.substring(0, 2)), sha256)
        return readRegularFile(target)
    }

    /** Lists every regular file relative path under `<bundleDir>/blobs/` (using `/`). */
    fun listBlobRelativePaths(bundleDir: File): List<String> {
        val blobsRoot = File(bundleDir, ThreadExportCodec.BLOBS_DIR)
        if (!blobsRoot.exists()) return emptyList()
        if (!blobsRoot.isDirectory) return listOf(ThreadExportCodec.BLOBS_DIR)
        val out = ArrayList<String>()
        collectRelativeFiles(blobsRoot, blobsRoot, out)
        out.sort()
        return out
    }

    /** True when [bundleDir] exists as a directory. */
    fun isDirectory(bundleDir: File): Boolean = bundleDir.isDirectory

    private fun collectRelativeFiles(root: File, dir: File, out: MutableList<String>) {
        dir.listFiles().orEmpty().forEach { child ->
            if (child.isDirectory) {
                collectRelativeFiles(root, child, out)
            } else {
                out += child.relativeTo(root).path.replace(File.separatorChar, '/')
            }
        }
    }

    private fun readRegularFile(file: File): ByteArray? =
        if (file.isFile) Files.readAllBytes(file.toPath()) else null

    private fun writeAtomicFile(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("Target has no parent: ${target.path}")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Cannot create directory: ${parent.path}")
        }
        val temp = File(parent, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            moveAtomically(temp, target)
        } catch (failure: Throwable) {
            runCatching { temp.delete() }
            throw failure
        }
    }

    private fun moveAtomically(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
