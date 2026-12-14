package cc.noharry.agent.migrator

import cc.noharry.agent.runtime.log.store.LogSchema
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Configuration options for [Format4Migrator]. */
data class Format4MigrationOptions(
    /** When true, preserves the isolated `.migrating-*` staging directory on error for forensic inspection. */
    val keepStagingOnFailure: Boolean = false,
    /** When true, opens the staged Format 4 store through `ThreadLogs` + `HistoryProjection` to verify rebuild parity. */
    val verifyHistoryRebuild: Boolean = true,
)

/** Outcome status returned by [Format4Migrator.migrate] and [Format4Migrator.migrateInPlace]. */
enum class Format4MigrationStatus {
    MIGRATED,
    ALREADY_MIGRATED,
}

/** Verification metrics produced by the pre-swap gate or standalone verification. */
data class Format4MigrationReport(
    val logCount: Int,
    val threadCount: Int,
    val recordCount: Long,
    val blobCount: Int,
    val foldedStringCount: Int,
    val verifiedThreads: Int,
    val verifiedModelRequests: Int,
)

/** Result of migrating a legacy v1 (Format 3) session log store to Format 4 (v2 CAS). */
data class Format4MigrationResult(
    val status: Format4MigrationStatus,
    val targetRoot: File,
    val backupRoot: File?,
    val report: Format4MigrationReport?,
)

/** Raised when offline migration or pre-swap verification fails; the original v1 root is left untouched. */
class Format4MigrationException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Internal fault-injection hooks for deterministic crash/rollback unit testing. */
internal enum class MigrationFaultPoint {
    DURING_STAGING,
    AFTER_BUILD_BEFORE_VERIFY,
    BEFORE_SWAP,
    AFTER_BACKUP_MOVE_BEFORE_PROMOTE,
}

/**
 * Standalone crash-safe offline migrator from legacy v1 (Format 3, `user_version = 1`) to Format 4
 * (`user_version = 2`, physical CAS `blobs/`).
 *
 * Guarantees:
 * - Opens the legacy v1 database strictly read-only (`SQLITE_OPEN_READONLY` + `PRAGMA query_only = 1`), never mutating
 *   the v1 root in place.
 * - Stages the Format 4 store in an isolated sibling directory `<dest>.migrating-<nonce>`, migrating all live threads,
 *   host stream, multi-part v1 blobs, and re-folding strings over 4096 UTF-8 bytes into CAS files with exact per-thread
 *   `blob_refs` isolation while omitting stale v1 snapshots.
 * - Runs a mandatory pre-swap verification gate (SQLite integrity, 1:1 record & seq parity, CAS SHA-256 verification,
 *   complete `blob_refs` closure, and full `ThreadLogs` + `HistoryProjection` + `RequestRebuild` parity).
 * - Swaps atomically with backup (`<root>.v1-backup-<timestamp>`) and rolls back automatically if promotion fails.
 * - Rejects or cleanly short-circuits already-migrated Format 4 stores (`Format4MigrationStatus.ALREADY_MIGRATED`).
 */
object Format4Migrator {
    /** Migrates [sourceRoot] into a new Format 4 store at [targetRoot], leaving [sourceRoot] untouched. */
    fun migrate(
        sourceRoot: File,
        targetRoot: File,
        options: Format4MigrationOptions = Format4MigrationOptions(),
    ): Format4MigrationResult = migrateInternal(sourceRoot, targetRoot, options, faultHook = null)

    /** Atomically migrates [root] in place after verifying the staged copy, moving the v1 store to [backupRoot]. */
    fun migrateInPlace(
        root: File,
        backupRoot: File? = null,
        options: Format4MigrationOptions = Format4MigrationOptions(),
    ): Format4MigrationResult = migrateInPlaceInternal(root, backupRoot, options, faultHook = null)

    /** Verifies a migrated Format 4 store at [targetRoot] against its original v1 [sourceRoot]. */
    fun verifyMigrated(
        sourceRoot: File,
        targetRoot: File,
        verifyHistoryRebuild: Boolean = true,
    ): Format4MigrationReport = Format4MigrationVerifier.verify(
        targetRoot = targetRoot.absoluteFile,
        sourceRoot = sourceRoot.absoluteFile,
        verifyHistoryRebuild = verifyHistoryRebuild,
        expectEmptySnapshots = false,
    )

    /** Verifies an existing Format 4 store at [root] strictly read-only. */
    fun verifyFormat4(
        root: File,
        verifyHistoryRebuild: Boolean = true,
    ): Format4MigrationReport = Format4MigrationVerifier.verify(
        targetRoot = root.absoluteFile,
        sourceRoot = null,
        verifyHistoryRebuild = verifyHistoryRebuild,
        expectEmptySnapshots = false,
    )

    internal fun recoverInterruptedSwap(
        root: File,
        syncDir: (File) -> Unit = ::defaultSyncDirectory,
    ): Boolean = Format4SwapMarker.recover(root, syncDir)

    internal fun migrateInternal(
        sourceRoot: File,
        targetRoot: File,
        options: Format4MigrationOptions = Format4MigrationOptions(),
        syncDir: (File) -> Unit = ::defaultSyncDirectory,
        faultHook: ((MigrationFaultPoint, File) -> Unit)? = null,
    ): Format4MigrationResult {
        val src = sourceRoot.absoluteFile
        val dst = targetRoot.absoluteFile
        if (src == dst) return migrateInPlaceInternal(src, backupRoot = null, options = options, syncDir = syncDir, faultHook = faultHook)
        recoverInterruptedSwap(src, syncDir)
        validateEmptyTarget(dst)
        return runMigration(src, dst, inPlace = false, backupRoot = null, options = options, syncDir = syncDir, faultHook = faultHook)
    }

    internal fun migrateInPlaceInternal(
        root: File,
        backupRoot: File? = null,
        options: Format4MigrationOptions = Format4MigrationOptions(),
        syncDir: (File) -> Unit = ::defaultSyncDirectory,
        faultHook: ((MigrationFaultPoint, File) -> Unit)? = null,
    ): Format4MigrationResult {
        val src = root.absoluteFile
        val backup = backupRoot?.absoluteFile
        recoverInterruptedSwap(src, syncDir)
        if (backup != null && backup.exists()) {
            throw Format4MigrationException("Backup path already exists: ${backup.path}")
        }
        return runMigration(src, src, inPlace = true, backupRoot = backup, options = options, syncDir = syncDir, faultHook = faultHook)
    }

    private fun runMigration(
        src: File,
        dst: File,
        inPlace: Boolean,
        backupRoot: File?,
        options: Format4MigrationOptions,
        syncDir: (File) -> Unit,
        faultHook: ((MigrationFaultPoint, File) -> Unit)?,
    ): Format4MigrationResult {
        val probeVersion = LegacyV1Reader.open(src).use { it.userVersion }
        if (probeVersion == LogSchema.USER_VERSION.toLong()) {
            val report = verifyFormat4(src, options.verifyHistoryRebuild)
            return Format4MigrationResult(Format4MigrationStatus.ALREADY_MIGRATED, src, backupRoot = null, report = report)
        }
        if (probeVersion != LogSchema.LEGACY_USER_VERSION.toLong()) {
            throw Format4MigrationException("Unsupported session log schema user_version=$probeVersion in ${src.path}.")
        }
        val staging = LegacyV1Reader.open(src).use { v1 ->
            if (!v1.quickCheckOk()) {
                throw Format4MigrationException("Legacy v1 database failed PRAGMA quick_check: ${v1.database.path}")
            }
            val dir = createStagingDir(dst, syncDir)
            try {
                faultHook?.invoke(MigrationFaultPoint.DURING_STAGING, dir)
                val folded = Format4StageWriter(dir, syncDir, ::syncFile).writeFrom(v1)
                dir to folded
            } catch (failure: Throwable) {
                cleanupStagingOnFailure(src, dir, options)
                throw wrapFailure(failure)
            }
        }
        return verifyAndSwap(src, dst, staging.first, staging.second, inPlace, backupRoot, options, syncDir, faultHook)
    }

    private fun verifyAndSwap(
        src: File,
        dst: File,
        staging: File,
        foldedStrings: Int,
        inPlace: Boolean,
        backupRoot: File?,
        options: Format4MigrationOptions,
        syncDir: (File) -> Unit,
        faultHook: ((MigrationFaultPoint, File) -> Unit)?,
    ): Format4MigrationResult = try {
        faultHook?.invoke(MigrationFaultPoint.AFTER_BUILD_BEFORE_VERIFY, staging)
        val report = Format4MigrationVerifier.verify(
            targetRoot = staging,
            sourceRoot = src,
            foldedStrings = foldedStrings,
            verifyHistoryRebuild = options.verifyHistoryRebuild,
            expectEmptySnapshots = true,
        )
        faultHook?.invoke(MigrationFaultPoint.BEFORE_SWAP, staging)
        if (inPlace) {
            val chosenBackup = swapInPlace(src, staging, backupRoot, syncDir, faultHook)
            Format4MigrationResult(Format4MigrationStatus.MIGRATED, src, chosenBackup, report)
        } else {
            promoteOutOfPlace(staging, dst, syncDir)
            Format4MigrationResult(Format4MigrationStatus.MIGRATED, dst, backupRoot = null, report = report)
        }
    } catch (failure: Throwable) {
        cleanupStagingOnFailure(src, staging, options)
        throw wrapFailure(failure)
    }

    private fun swapInPlace(
        root: File,
        staging: File,
        requestedBackup: File?,
        syncDir: (File) -> Unit,
        faultHook: ((MigrationFaultPoint, File) -> Unit)?,
    ): File {
        val parent = root.parentFile ?: throw Format4MigrationException("Storage root has no parent: ${root.path}")
        val backup = requestedBackup ?: defaultBackupPath(root)
        if (backup.exists()) throw Format4MigrationException("Backup path already exists: ${backup.path}")
        val marker = Format4SwapMarker.write(root, staging, backup, syncDir)
        var promoted = false
        try {
            moveAtomic(root, backup)
            backup.parentFile?.let(syncDir)
            if (backup.parentFile != parent) syncDir(parent)
            faultHook?.invoke(MigrationFaultPoint.AFTER_BACKUP_MOVE_BEFORE_PROMOTE, staging)
            moveAtomic(staging, root)
            promoted = true
            syncDir(parent)
            Format4SwapMarker.delete(marker, parent, syncDir)
        } catch (failure: Throwable) {
            if (!promoted) rollbackInterruptedSwap(root, backup, marker, parent, syncDir, failure)
            throw failure
        }
        return backup
    }

    private fun rollbackInterruptedSwap(
        root: File,
        backup: File,
        marker: File,
        parent: File,
        syncDir: (File) -> Unit,
        cause: Throwable,
    ) {
        if (!root.exists() && backup.exists()) {
            runCatching {
                moveAtomic(backup, root)
                syncDir(parent)
            }.onFailure { cause.addSuppressed(it) }
        }
        if (root.exists()) {
            runCatching { Format4SwapMarker.delete(marker, parent, syncDir) }
                .onFailure { cause.addSuppressed(it) }
        }
    }

    private fun promoteOutOfPlace(staging: File, target: File, syncDir: (File) -> Unit) {
        if (target.isDirectory && target.list().orEmpty().isEmpty() && !target.delete()) {
            throw Format4MigrationException("Cannot replace empty target directory ${target.path}.")
        }
        moveAtomic(staging, target)
        target.parentFile?.let(syncDir)
    }

    private fun validateEmptyTarget(target: File) {
        if (!target.exists()) return
        if (!target.isDirectory || target.list().orEmpty().isNotEmpty()) {
            throw Format4MigrationException("Target path already exists and is not an empty directory: ${target.path}")
        }
    }

    private fun createStagingDir(destination: File, syncDir: (File) -> Unit): File {
        val parent = destination.parentFile ?: throw Format4MigrationException("Destination has no parent: ${destination.path}")
        try {
            ensureParentDirs(parent, syncDir)
        } catch (failure: Throwable) {
            throw wrapFailure(failure)
        }
        val nonce = UUID.randomUUID().toString().replace("-", "").take(12)
        val staging = File(parent, "${destination.name}.migrating-$nonce")
        if (!staging.mkdir()) throw Format4MigrationException("Cannot create staging directory: ${staging.path}")
        try {
            syncDir(staging)
            syncDir(parent)
        } catch (failure: Throwable) {
            runCatching { staging.deleteRecursively() }
            throw wrapFailure(failure)
        }
        return staging
    }

    private fun defaultBackupPath(root: File): File {
        val stamp = TIMESTAMP_FORMAT.format(Instant.now())
        val base = File(root.parentFile, "${root.name}.v1-backup-$stamp")
        if (!base.exists()) return base
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        return File(root.parentFile, "${root.name}.v1-backup-$stamp-$suffix")
    }

    private fun cleanupStagingOnFailure(src: File, staging: File, options: Format4MigrationOptions) {
        val markerActive = runCatching { Format4SwapMarker.markerFile(src).isFile }.getOrDefault(false)
        if (markerActive && !src.exists()) return
        if (!options.keepStagingOnFailure && staging.exists()) {
            runCatching { staging.deleteRecursively() }
        }
    }

    private fun wrapFailure(failure: Throwable): Format4MigrationException = when (failure) {
        is Format4MigrationException -> failure
        else -> Format4MigrationException("Format 4 migration failed: ${failure.message}", failure)
    }

    private fun ensureParentDirs(dir: File, syncDir: (File) -> Unit) {
        if (dir.isDirectory) return
        val missing = generateSequence(dir.absoluteFile) { it.parentFile }.takeWhile { !it.exists() }.toList().asReversed()
        for (created in missing) {
            if (!created.mkdir() && !created.isDirectory) {
                throw Format4MigrationException("Cannot create parent directory ${created.path}.")
            }
            syncDir(created)
            created.parentFile?.let(syncDir)
        }
    }

    private fun moveAtomic(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath())
        } catch (io: IOException) {
            throw Format4MigrationException("Cannot move ${from.path} to ${to.path}: ${io.message}", io)
        }
    }

    internal fun defaultSyncDirectory(dir: File) {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows")) return
        if (!dir.isDirectory) throw IOException("Cannot sync non-directory path: ${dir.path}")
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    private fun syncFile(file: File) {
        FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { it.force(true) }
    }

    private val TIMESTAMP_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
}
