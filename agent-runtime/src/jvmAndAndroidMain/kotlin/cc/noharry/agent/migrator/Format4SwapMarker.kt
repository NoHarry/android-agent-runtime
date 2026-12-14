package cc.noharry.agent.migrator

import cc.noharry.agent.runtime.log.store.LogSchema
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Durable crash-recovery marker for in-place Format 4 swaps.
 *
 * Written and fsynced in `root.parentFile` as `.<rootName>.format4-migration.json` BEFORE moving `root -> backup`,
 * and deleted ONLY AFTER `staging -> root` and parent directory fsync complete. Matches `tools/migrate_format4.py`.
 */
internal object Format4SwapMarker {
    const val PHASE_SWAPPING = "SWAPPING"
    const val SUFFIX = ".format4-migration.json"

    internal data class Payload(
        val rootName: String,
        val stagingName: String,
        val backupName: String,
        val phase: String,
        val createdAt: String,
        val backupPath: String? = null,
    )

    fun markerFile(root: File): File {
        val abs = root.absoluteFile
        val parent = abs.parentFile ?: throw Format4MigrationException("Storage root has no parent: ${abs.path}")
        return File(parent, ".${abs.name}$SUFFIX")
    }

    fun write(root: File, staging: File, backup: File, syncDir: (File) -> Unit): File {
        val absRoot = root.absoluteFile
        val parent = absRoot.parentFile ?: throw Format4MigrationException("Storage root has no parent: ${absRoot.path}")
        val marker = File(parent, ".${absRoot.name}$SUFFIX")
        val nonce = UUID.randomUUID().toString().replace("-", "").take(12)
        val temp = File(parent, ".${absRoot.name}$SUFFIX.$nonce.tmp")
        val json = encodePayload(absRoot, staging.absoluteFile, backup.absoluteFile, parent)
        try {
            FileOutputStream(temp).use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            moveReplace(temp, marker)
            syncDir(parent)
            return marker
        } catch (failure: Throwable) {
            runCatching { temp.delete() }
            throw failure
        }
    }

    fun delete(marker: File, parent: File, syncDir: (File) -> Unit) {
        Files.deleteIfExists(marker.toPath())
        syncDir(parent)
    }

    /**
     * Deterministically completes or rolls back an interrupted in-place Format 4 swap before opening or creating
     * [root]. Returns true when a marker was found and recovered.
     */
    fun recover(root: File, syncDir: (File) -> Unit): Boolean {
        val absRoot = root.absoluteFile
        val parent = absRoot.parentFile ?: return false
        val marker = File(parent, ".${absRoot.name}$SUFFIX")
        if (!marker.isFile) return false
        val payload = readAndValidate(marker, absRoot.name)
        val staging = File(parent, payload.stagingName)
        val backup = payload.backupPath?.let(::File) ?: File(parent, payload.backupName)
        when {
            absRoot.exists() || Files.isSymbolicLink(absRoot.toPath()) ->
                recoverCaseExistingRoot(absRoot, staging, backup, marker, parent, syncDir)
            staging.exists() -> recoverCaseMoveIntoRoot(staging, absRoot, marker, parent, syncDir)
            backup.exists() -> recoverCaseMoveIntoRoot(backup, absRoot, marker, parent, syncDir)
            else -> throw Format4MigrationException(
                "Interrupted Format 4 migration marker ${marker.path} found, but root (${absRoot.path}), " +
                    "staging (${staging.path}), and backup (${backup.path}) are all missing.",
            )
        }
        return true
    }

    private data class DbHeader(val applicationId: Int, val userVersion: Int)

    private fun recoverCaseExistingRoot(
        absRoot: File,
        staging: File,
        backup: File,
        marker: File,
        parent: File,
        syncDir: (File) -> Unit,
    ) {
        if (isEmptyDirectory(absRoot) && isFormat4Db(staging)) {
            deleteEmptyRootForPromotion(absRoot)
            recoverCaseMoveIntoRoot(staging, absRoot, marker, parent, syncDir)
            return
        }
        val rootHeader = probeDbHeader(absRoot)
        val stagingHasDb = hasDatabaseEntry(staging)
        val backupExists = pathExistsStrict(backup)
        val isRootFormat4Unambiguous = rootHeader != null &&
            rootHeader.applicationId == LogSchema.APPLICATION_ID &&
            rootHeader.userVersion == LogSchema.USER_VERSION &&
            !stagingHasDb
        val isRootLegacyV1WithoutBackup = rootHeader != null &&
            rootHeader.applicationId == LogSchema.APPLICATION_ID &&
            rootHeader.userVersion == LogSchema.LEGACY_USER_VERSION &&
            !backupExists
        if (isRootFormat4Unambiguous || isRootLegacyV1WithoutBackup) {
            if (staging.exists() && !staging.deleteRecursively()) {
                throw Format4MigrationException("Cannot remove stale staging directory ${staging.path}.")
            }
            delete(marker, parent, syncDir)
            return
        }
        throw Format4MigrationException(
            "Ambiguous Format 4 migration recovery state for ${absRoot.path}: marker ${marker.path} is active " +
                "while root exists in an unexpected state (header=$rootHeader, stagingExists=${staging.exists()}, " +
                "backupExists=$backupExists). Preserving staging, backup, and marker untouched.",
        )
    }

    private fun deleteEmptyRootForPromotion(absRoot: File) {
        try {
            Files.delete(absRoot.toPath())
        } catch (io: IOException) {
            throw Format4MigrationException(
                "Cannot remove empty directory ${absRoot.path} during migration recovery: ${io.message}",
                io,
            )
        }
    }

    private fun isEmptyDirectory(dir: File): Boolean {
        val path = dir.toPath()
        if (Files.isSymbolicLink(path) || !dir.isDirectory) return false
        return try {
            Files.newDirectoryStream(path).use { stream -> !stream.iterator().hasNext() }
        } catch (_: IOException) {
            false
        }
    }

    private fun readAttributesStrict(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    } catch (io: IOException) {
        throw Format4MigrationException(
            "Cannot inspect ${file.path} during migration recovery: ${io.message}",
            io,
        )
    }

    private fun pathExistsStrict(file: File): Boolean = readAttributesStrict(file) != null

    private fun hasDatabaseEntry(dir: File): Boolean {
        val dirAttrs = readAttributesStrict(dir) ?: return false
        if (dirAttrs.isSymbolicLink || !dirAttrs.isDirectory) return false
        return pathExistsStrict(File(dir, LogSchema.DATABASE))
    }

    private fun isFormat4Db(dir: File): Boolean {
        val header = probeDbHeader(dir) ?: return false
        return header.applicationId == LogSchema.APPLICATION_ID && header.userVersion == LogSchema.USER_VERSION
    }

    private fun probeDbHeader(dir: File): DbHeader? {
        val dirAttrs = readAttributesStrict(dir) ?: return null
        if (dirAttrs.isSymbolicLink || !dirAttrs.isDirectory) return null
        val dbFile = File(dir, LogSchema.DATABASE)
        val dbAttrs = readAttributesStrict(dbFile) ?: return null
        if (dbAttrs.isSymbolicLink || !dbAttrs.isRegularFile) return null
        val header = readHeaderBytes(dbFile) ?: return null
        if (!hasSqliteMagic(header)) return null
        return DbHeader(
            applicationId = readIntBigEndian(header, OFFSET_APPLICATION_ID),
            userVersion = readIntBigEndian(header, OFFSET_USER_VERSION),
        )
    }

    private fun readHeaderBytes(dbFile: File): ByteArray? {
        val header = ByteArray(SQLITE_HEADER_BYTES)
        return try {
            Files.newInputStream(dbFile.toPath()).use { input ->
                var offset = 0
                while (offset < header.size) {
                    val read = input.read(header, offset, header.size - offset)
                    if (read < 0) return null
                    offset += read
                }
            }
            header
        } catch (_: NoSuchFileException) {
            null
        } catch (io: IOException) {
            throw Format4MigrationException(
                "Cannot read database header ${dbFile.path} during migration recovery: ${io.message}",
                io,
            )
        }
    }

    private fun hasSqliteMagic(header: ByteArray): Boolean {
        for (index in SQLITE_MAGIC.indices) {
            if (header[index] != SQLITE_MAGIC[index]) return false
        }
        return true
    }

    private fun readIntBigEndian(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun recoverCaseMoveIntoRoot(
        source: File,
        absRoot: File,
        marker: File,
        parent: File,
        syncDir: (File) -> Unit,
    ) {
        try {
            moveAtomicDir(source, absRoot)
        } catch (failure: Throwable) {
            if (source.exists() || !absRoot.exists()) throw failure
        }
        syncDir(parent)
        delete(marker, parent, syncDir)
    }

    private fun encodePayload(absRoot: File, absStaging: File, absBackup: File, parent: File): String {
        val fields = LinkedHashMap<String, JsonPrimitive>()
        fields["rootName"] = JsonPrimitive(absRoot.name)
        fields["stagingName"] = JsonPrimitive(absStaging.name)
        fields["backupName"] = JsonPrimitive(absBackup.name)
        fields["phase"] = JsonPrimitive(PHASE_SWAPPING)
        fields["createdAt"] = JsonPrimitive(Instant.now().toString())
        if (absBackup.parentFile != parent) {
            fields["backupPath"] = JsonPrimitive(absBackup.path)
        }
        return JsonObject(fields).toString()
    }

    private fun readAndValidate(marker: File, expectedRootName: String): Payload {
        val raw = try {
            Files.readAllBytes(marker.toPath()).toString(Charsets.UTF_8)
        } catch (io: IOException) {
            throw Format4MigrationException("Cannot read migration marker ${marker.path}: ${io.message}", io)
        }
        val obj = try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (failure: Throwable) {
            throw Format4MigrationException("Corrupt migration marker ${marker.path}: ${failure.message}", failure)
        } ?: throw Format4MigrationException("Migration marker ${marker.path} is not a JSON object.")
        val rootName = requireField(obj, "rootName", marker)
        val stagingName = requireSingleName(obj, "stagingName", marker)
        val backupName = requireSingleName(obj, "backupName", marker)
        val phase = requireField(obj, "phase", marker)
        val createdAt = obj["createdAt"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val backupPath = obj["backupPath"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        if (rootName != expectedRootName) {
            throw Format4MigrationException("Migration marker ${marker.path} rootName '$rootName' != '$expectedRootName'.")
        }
        if (phase != PHASE_SWAPPING) {
            throw Format4MigrationException("Migration marker ${marker.path} has unsupported phase '$phase'.")
        }
        return Payload(rootName, stagingName, backupName, phase, createdAt, backupPath)
    }

    private fun requireField(obj: JsonObject, key: String, marker: File): String =
        obj[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw Format4MigrationException("Migration marker ${marker.path} is missing required field '$key'.")

    private fun requireSingleName(obj: JsonObject, key: String, marker: File): String {
        val value = requireField(obj, key, marker)
        if ('/' in value || '\\' in value || value == "." || value == "..") {
            throw Format4MigrationException("Migration marker ${marker.path} has invalid $key '$value'.")
        }
        return value
    }

    private fun moveReplace(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun moveAtomicDir(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath())
        } catch (race: NoSuchFileException) {
            if (from.exists() || !to.exists()) {
                throw Format4MigrationException("Cannot move ${from.path} to ${to.path}: ${race.message}", race)
            }
        } catch (race: FileAlreadyExistsException) {
            if (from.exists() || !to.exists()) {
                throw Format4MigrationException("Cannot move ${from.path} to ${to.path}: ${race.message}", race)
            }
        } catch (io: IOException) {
            throw Format4MigrationException("Cannot move ${from.path} to ${to.path}: ${io.message}", io)
        }
    }

    private const val SQLITE_HEADER_BYTES = 100
    private const val OFFSET_USER_VERSION = 60
    private const val OFFSET_APPLICATION_ID = 68
    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
}
