package cc.noharry.agent.runtime.reliability

import cc.noharry.agent.kernel.core.state.DefaultReliabilityDirectoryLister
import cc.noharry.agent.kernel.core.state.DefaultReliabilityFileDeleter
import cc.noharry.agent.kernel.core.state.RUNS_DIR
import cc.noharry.agent.kernel.core.state.ReliabilityDirectoryLister
import cc.noharry.agent.kernel.core.state.ReliabilityFileDeleter
import cc.noharry.agent.kernel.core.state.ReliabilityRetentionPolicy
import cc.noharry.agent.kernel.core.state.deleteTreeWith
import cc.noharry.agent.kernel.core.state.encodeFileName
import cc.noharry.agent.kernel.core.state.measureStorageBytes
import cc.noharry.agent.runtime.probe.RUN_META_JSON
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Keeps the host's evidence root (`runtimeEvidence`) bounded: the probe files of each run, in `runs/<run>/`, which are
 * host evidence and not conversation state (a run's state is its span's, P7). After each probe run is written, the oldest
 * run folders go past [ReliabilityRetentionPolicy.maxRunDirectories] and, when the root's size is known, past
 * [ReliabilityRetentionPolicy.maxStorageBytes] (never the newest). Only a folder whose probe run finished (its
 * `run-meta.json` is written as it ends) is deleted, as 0.5's store deleted only the folders of terminal runs. A deletion
 * that fails stops the pass and is reported in the cleanup marker ([ReliabilityCleanupScheduler]); the next pass tries
 * again. The runtimes of one root in a process take turns ([lockOf]); one process writes a root (1.9).
 */
internal class ProbeRunRetention(
    private val root: File,
    private val retentionPolicy: ReliabilityRetentionPolicy = ReliabilityRetentionPolicy(),
    /** Tests may inject a failing deleter for deterministic fail-closed coverage. */
    private val fileDeleter: ReliabilityFileDeleter = DefaultReliabilityFileDeleter,
    private val directoryLister: ReliabilityDirectoryLister = DefaultReliabilityDirectoryLister,
) {
    private val cleanupScheduler = ReliabilityCleanupScheduler(
        root = root,
        policy = retentionPolicy,
        cleanup = ::enforceRetentionNow,
    )

    private val lock = lockOf(root)

    /** A probe run's files were written. */
    fun onRunWritten() = synchronized(lock) {
        cleanupScheduler.onStorageMutation()
    }

    /**
     * Deletes a deleted conversation's run folders: those of [runIds] and those whose `run-meta.json` names [sessionId];
     * the run ids and folder names whose folder is gone.
     */
    fun deleteSession(sessionId: String, runIds: Set<String>): Set<String> = synchronized(lock) {
        val named = runIds.associateBy { encodeFileName(it) }
        val folders = runsDir().listFiles().orEmpty().filter { it.isDirectory && (it.name in named || sessionOf(it) == sessionId) }
        folders.filter { it.deleteTreeWith(fileDeleter, directoryLister) }.mapTo(linkedSetOf()) { named[it.name] ?: it.name }
    }

    /** The session a finished probe run's `run-meta.json` names; null when it has none or it does not read. */
    private fun sessionOf(folder: File): String? = try {
        val meta = File(folder, RUN_META_JSON).takeIf { it.isFile }?.readText() ?: return null
        ((Json.parseToJsonElement(meta) as? JsonObject)?.get("sessionId") as? JsonPrimitive)?.takeIf { it.isString }?.content
    } catch (_: Exception) {
        null
    }

    private fun enforceRetentionNow(): ReliabilityCleanupResult {
        val failures = mutableListOf<ReliabilityDeleteFailure>()
        // Count retention is independent of disk-size measurement completeness.
        val deletedByCount = enforceMaxRunDirectories(failures)
        val deletedByDisk = enforceDiskLimit(failures)
        val after = root.measureStorageBytes(directoryLister)
        if (!after.complete) failures += measurementFailures(after.failures)
        return ReliabilityCleanupResult(
            deletedRunDirectories = deletedByCount + deletedByDisk,
            storageBytesAfter = after.bytes,
            deleteFailures = failures.toList(),
        )
    }

    private fun enforceMaxRunDirectories(failures: MutableList<ReliabilityDeleteFailure>): Int {
        var deleted = 0
        // Bound attempts so a stuck folder cannot spin forever.
        var attempts = 0
        val maxAttempts = records().size + 2
        while (records().size > retentionPolicy.maxRunDirectories && attempts < maxAttempts) {
            attempts += 1
            val target = records().asReversed().firstOrNull { it.canDelete } ?: return deleted
            // Fail-closed: a folder that does not go stops count-based deletes for this pass.
            if (!delete(target, failures)) return deleted
            deleted += 1
        }
        return deleted
    }

    /** Disk-limit retention: when the root's size cannot be measured, nothing is deleted on its account. */
    private fun enforceDiskLimit(failures: MutableList<ReliabilityDeleteFailure>): Int {
        val maxBytes = retentionPolicy.maxStorageBytes ?: return 0
        var deleted = 0
        var attempts = 0
        val maxAttempts = records().size + 2
        while (attempts < maxAttempts) {
            attempts += 1
            val measurement = root.measureStorageBytes(directoryLister)
            if (!measurement.complete) {
                failures += measurementFailures(measurement.failures)
                return deleted
            }
            if (measurement.bytes <= maxBytes) return deleted
            val records = records()
            val newest = records.firstOrNull()?.runFolder
            val target = records.asReversed().firstOrNull { it.canDelete && it.runFolder != newest } ?: return deleted
            if (!delete(target, failures)) return deleted
            deleted += 1
        }
        return deleted
    }

    private fun measurementFailures(reasons: List<String>): List<ReliabilityDeleteFailure> =
        reasons.ifEmpty { listOf("storage_bytes_incomplete") }.map { ReliabilityDeleteFailure(STORAGE_MEASUREMENT_FAILURE_RUN_ID, it) }

    /** The run folders, newest first. */
    private fun records(): List<RunFolder> =
        runsDir().listFiles().orEmpty()
            .filter { it.isDirectory }
            .map { RunFolder(it, it.lastModified(), canDelete = File(it, RUN_META_JSON).isFile) }
            .sortedByDescending { it.updatedAtEpochMillis }

    private fun delete(folder: RunFolder, failures: MutableList<ReliabilityDeleteFailure>): Boolean {
        val removed = try {
            folder.runFolder.deleteTreeWith(fileDeleter, directoryLister)
        } catch (error: Exception) {
            failures += ReliabilityDeleteFailure(folder.runFolder.name, "run_dir_delete_exception:${error.javaClass.simpleName}")
            return false
        }
        if (!removed || folder.runFolder.exists()) {
            failures += ReliabilityDeleteFailure(folder.runFolder.name, "run_directory_still_present_after_delete")
            return false
        }
        return true
    }

    private fun runsDir(): File = File(root, RUNS_DIR)

    private data class RunFolder(val runFolder: File, val updatedAtEpochMillis: Long, val canDelete: Boolean)

    private companion object {
        private val LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()

        /** The lock the runtimes of a process share for [root]. */
        fun lockOf(root: File): Any = LOCKS.computeIfAbsent(root.absoluteFile.normalize().path) { Any() }
    }
}

/** Synthetic run id for storage measurement fail-closed records (not a real run directory). */
internal const val STORAGE_MEASUREMENT_FAILURE_RUN_ID = "*"
