package cc.noharry.agent.kernel.core.state
import java.io.File
import java.util.Base64

internal fun File.writeReliabilityText(value: String) {
    parentFile?.mkdirs()
    writeText(value)
}

internal fun <T> File.decodeOrNull(decode: (String) -> T): T? =
    readTextOrNull()?.let { decodeOrNull(it, decode) }

/**
 * Production file delete seam (default = [File.delete]).
 * Tests may inject a failing implementation for deterministic fail-closed coverage.
 */
internal fun interface ReliabilityFileDeleter {
    fun delete(file: File): Boolean
}

internal val DefaultReliabilityFileDeleter: ReliabilityFileDeleter =
    ReliabilityFileDeleter { file -> file.delete() }

/**
 * Production directory listing seam (default = [File.listFiles]).
 * [File.listFiles] returns null when the path is not a directory or enumeration fails —
 * callers must never treat null as empty without checking path kind.
 */
internal fun interface ReliabilityDirectoryLister {
    fun listFiles(dir: File): Array<File>?
}

internal val DefaultReliabilityDirectoryLister: ReliabilityDirectoryLister =
    ReliabilityDirectoryLister { dir -> dir.listFiles() }

/**
 * Recursively delete a file tree using [fileDeleter] / [directoryLister].
 * Directory exists but [listFiles]==null → false (do not treat as empty and delete parent).
 */
internal fun File.deleteTreeWith(
    fileDeleter: ReliabilityFileDeleter = DefaultReliabilityFileDeleter,
    directoryLister: ReliabilityDirectoryLister = DefaultReliabilityDirectoryLister,
): Boolean {
    if (java.nio.file.Files.isSymbolicLink(toPath())) return try { fileDeleter.delete(this) } catch (_: Exception) { false }
    if (!exists()) return true
    if (isDirectory) {
        val children = try {
            directoryLister.listFiles(this)
        } catch (_: Exception) {
            return false
        }
        if (children == null) {
            // Enumeration failure: must not proceed as if the directory were empty.
            return false
        }
        for (child in children) {
            if (!child.deleteTreeWith(fileDeleter, directoryLister)) return false
        }
    }
    return try {
        val deleted = fileDeleter.delete(this)
        deleted || !exists()
    } catch (_: Exception) {
        false
    }
}

/**
 * Structured recursive storage measurement for retention decisions.
 *
 * Never encode "unknown capacity" as a huge [Long] that participates in maxStorageBytes
 * comparisons. When [complete] is false, callers must fail-closed and must not delete runs
 * based on [bytes].
 */
internal data class StorageBytesMeasurement(
    val bytes: Long,
    val complete: Boolean,
    val failures: List<String> = emptyList(),
)

/** Saturating non-negative add (no Long overflow wrap). */
internal fun saturatingAdd(a: Long, b: Long): Long {
    require(a >= 0L && b >= 0L) { "saturatingAdd expects non-negative operands" }
    val sum = a + b
    return if (sum < a) Long.MAX_VALUE else sum
}

/**
 * Measure recursive size under this path.
 *
 * - complete=true: [bytes] is accurate (saturated on overflow of partial sums)
 * - complete=false: enumeration failed; [failures] includes path + reason; [bytes] may be a
 *   partial lower bound only and must not drive disk-limit deletes
 */
internal fun File.measureStorageBytes(
    directoryLister: ReliabilityDirectoryLister = DefaultReliabilityDirectoryLister,
): StorageBytesMeasurement {
    if (!exists()) {
        return StorageBytesMeasurement(bytes = 0L, complete = true)
    }
    if (isFile) {
        return StorageBytesMeasurement(bytes = length().coerceAtLeast(0L), complete = true)
    }
    if (!isDirectory) {
        return StorageBytesMeasurement(bytes = 0L, complete = true)
    }
    val children = try {
        directoryLister.listFiles(this)
    } catch (error: Exception) {
        return StorageBytesMeasurement(
            bytes = 0L,
            complete = false,
            failures = listOf(
                "storage_bytes_list_exception:${absolutePath}:${error.javaClass.simpleName}",
            ),
        )
    }
    if (children == null) {
        return StorageBytesMeasurement(
            bytes = 0L,
            complete = false,
            failures = listOf("storage_bytes_list_failed:${absolutePath}"),
        )
    }
    var total = 0L
    val failures = mutableListOf<String>()
    var complete = true
    for (child in children) {
        val childMeasure = child.measureStorageBytes(directoryLister)
        total = saturatingAdd(total, childMeasure.bytes.coerceAtLeast(0L))
        if (!childMeasure.complete) {
            complete = false
            failures += childMeasure.failures
        }
    }
    return StorageBytesMeasurement(
        bytes = total,
        complete = complete,
        failures = failures,
    )
}

internal fun <T> decodeOrNull(value: String, decode: (String) -> T): T? =
    try {
        decode(value)
    } catch (_: RuntimeException) {
        null
    }

internal fun encodeFileName(value: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

/** Fail-closed text read for retention ownership classification (never throws). */
internal fun File.readReliabilityTextOrNull(): String? =
    try {
        if (isFile) readText() else null
    } catch (_: Exception) {
        null
    }

private fun File.readTextOrNull(): String? = readReliabilityTextOrNull()

internal const val RUNS_DIR = "runs"
internal const val RELIABILITY_CLEANUP_MARKER_FILE = "cleanup-schedule.properties"
