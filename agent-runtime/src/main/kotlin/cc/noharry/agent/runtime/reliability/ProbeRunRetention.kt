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
import kotlinx.serialization.json.longOrNull

/**
 * Keeps the host's evidence root (`runtimeEvidence`) bounded: the probe files of each run, in `runs/<run>/`, which are
 * host evidence and not conversation state (a run's state is its span's, P7). After each probe run is written, the oldest
 * run folders go past [ReliabilityRetentionPolicy.maxRunDirectories] and, when the root's size is known, past
 * [ReliabilityRetentionPolicy.maxStorageBytes] (never the newest). Only a folder whose probe run finished (its
 * `run-meta.json` is written as it ends) is deleted, as 0.5's store deleted only the folders of terminal runs. A deletion
 * that fails stops the pass and is reported in the cleanup marker ([ReliabilityCleanupScheduler]). Its target is
 * recorded outside the run directory before the first child is removed, so the next pass retries it first, even
 * after a restart. The runtimes of one root in a process take turns ([lockOf]); one process writes a root (1.9).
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
    private val pendingDeletes = File(root, "probe-retention-pending")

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
        val retried = retryPendingDelete(failures)
        // Count retention is independent of disk-size measurement completeness.
        val deletedByCount = if (failures.isEmpty()) enforceMaxRunDirectories(failures) else 0
        val deletedByDisk = if (failures.isEmpty()) enforceDiskLimit(failures) else 0
        val after = root.measureStorageBytes(directoryLister)
        if (!after.complete) failures += measurementFailures(after.failures)
        return ReliabilityCleanupResult(
            deletedRunDirectories = retried + deletedByCount + deletedByDisk,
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
            if (!startDelete(target.runFolder, failures)) return deleted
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
            if (!startDelete(target.runFolder, failures)) return deleted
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
            .map { folder ->
                val meta = File(folder, RUN_META_JSON)
                val finished = meta.isFile
                RunFolder(folder, if (finished) runStartedAt(meta) else Long.MIN_VALUE, canDelete = finished)
            }
            .sortedWith(compareByDescending<RunFolder> { it.startedAtEpochMillis }.thenBy { it.runFolder.name })

    private fun runStartedAt(meta: File): Long {
        val recorded = runCatching {
            val fields = Json.parseToJsonElement(meta.readText()) as? JsonObject
            (fields?.get("startedAtEpochMillis") as? JsonPrimitive)?.longOrNull
        }.getOrNull()
        // Older evidence may lack the field. A sidecar deletion leaves the metadata file's time alone.
        return recorded ?: meta.lastModified()
    }

    private fun retryPendingDelete(failures: MutableList<ReliabilityDeleteFailure>): Int {
        if (!pendingDeletes.exists()) return 0
        val markers = pendingDeletes.listFiles()
        if (markers == null || markers.size > 1 || markers.any { !it.isDirectory }) {
            failures += ReliabilityDeleteFailure(STORAGE_MEASUREMENT_FAILURE_RUN_ID, "probe_retention_intent_unreadable")
            return 0
        }
        val marker = markers.singleOrNull() ?: return 0
        val target = File(runsDir(), marker.name)
        val wasPresent = target.exists()
        return if (finishDelete(target, marker, failures) && wasPresent) 1 else 0
    }

    private fun startDelete(target: File, failures: MutableList<ReliabilityDeleteFailure>): Boolean {
        val marker = File(pendingDeletes, target.name)
        // mkdir records the name in one operation, with no partially written file to decode after interruption.
        if ((!pendingDeletes.isDirectory && !pendingDeletes.mkdirs()) || !marker.mkdir()) {
            failures += ReliabilityDeleteFailure(target.name, "probe_retention_intent_create_failed")
            return false
        }
        return finishDelete(target, marker, failures)
    }

    private fun finishDelete(target: File, marker: File, failures: MutableList<ReliabilityDeleteFailure>): Boolean {
        val reason = try {
            when {
                !target.deleteTreeWith(fileDeleter, directoryLister) || target.exists() -> "run_directory_still_present_after_delete"
                !marker.delete() && marker.exists() -> "probe_retention_intent_clear_failed"
                else -> return true
            }
        } catch (error: Exception) {
            "run_dir_delete_exception:${error.javaClass.simpleName}"
        }
        failures += ReliabilityDeleteFailure(target.name, reason)
        return false
    }

    private fun runsDir(): File = File(root, RUNS_DIR)

    private data class RunFolder(val runFolder: File, val startedAtEpochMillis: Long, val canDelete: Boolean)

    private companion object {
        private val LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()

        /** The lock the runtimes of a process share for [root]. */
        fun lockOf(root: File): Any = LOCKS.computeIfAbsent(root.absoluteFile.normalize().path) { Any() }
    }
}

/** Synthetic run id for storage measurement fail-closed records (not a real run directory). */
internal const val STORAGE_MEASUREMENT_FAILURE_RUN_ID = "*"
