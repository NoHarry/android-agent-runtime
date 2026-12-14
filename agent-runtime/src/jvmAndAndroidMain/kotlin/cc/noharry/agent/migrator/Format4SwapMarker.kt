package cc.noharry.agent.migrator

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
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
            absRoot.exists() -> recoverCaseExistingRoot(staging, marker, parent, syncDir)
            staging.exists() -> recoverCaseMoveIntoRoot(staging, absRoot, marker, parent, syncDir)
            backup.exists() -> recoverCaseMoveIntoRoot(backup, absRoot, marker, parent, syncDir)
            else -> throw Format4MigrationException(
                "Interrupted Format 4 migration marker ${marker.path} found, but root (${absRoot.path}), " +
                    "staging (${staging.path}), and backup (${backup.path}) are all missing.",
            )
        }
        return true
    }

    private fun recoverCaseExistingRoot(staging: File, marker: File, parent: File, syncDir: (File) -> Unit) {
        if (staging.exists()) {
            staging.deleteRecursively()
        }
        delete(marker, parent, syncDir)
    }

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
            if (!absRoot.exists()) throw failure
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
            if (!to.exists()) throw Format4MigrationException("Cannot move ${from.path} to ${to.path}: ${race.message}", race)
        } catch (race: FileAlreadyExistsException) {
            if (!to.exists()) throw Format4MigrationException("Cannot move ${from.path} to ${to.path}: ${race.message}", race)
        } catch (io: IOException) {
            throw Format4MigrationException("Cannot move ${from.path} to ${to.path}: ${io.message}", io)
        }
    }
}
