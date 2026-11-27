package cc.noharry.agent.runtime.reliability

import cc.noharry.agent.kernel.core.state.RELIABILITY_CLEANUP_MARKER_FILE
import cc.noharry.agent.kernel.core.state.RUNS_DIR
import cc.noharry.agent.kernel.core.state.ReliabilityRetentionPolicy
import cc.noharry.agent.kernel.core.state.encodeFileName
import cc.noharry.agent.runtime.probe.PROBES_JSONL
import cc.noharry.agent.runtime.probe.RUN_META_JSON
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReliabilityCleanupSchedulerTest {
    @Test
    fun cleanupSchedulerWritesMarkerAndHonorsMutationCadence() {
        val storageRoot = Files.createTempDirectory("agent-runtime-cleanup-").toFile()
        val cleanupMarker = File(storageRoot, RELIABILITY_CLEANUP_MARKER_FILE)
        val retention = ProbeRunRetention(
            storageRoot,
            ReliabilityRetentionPolicy(
                maxRunDirectories = 1,
                maxStartupScanRunDirectories = 10,
                maxStorageBytes = null,
                cleanupEveryMutations = 2,
            ),
        )

        val old = probeRun(storageRoot, "old-finished", 1_000L)
        retention.onRunWritten()
        assertFalse(cleanupMarker.exists())

        val new = probeRun(storageRoot, "new-finished", 2_000L)
        retention.onRunWritten()
        val markerText = cleanupMarker.readText()

        assertFalse(old.exists())
        assertTrue(new.isDirectory)
        assertTrue(markerText.contains("cleanupMode=ON_STORAGE_MUTATION"))
        assertTrue(markerText.contains("cleanupEveryMutations=2"))
        assertTrue(markerText.contains("cleanupSequence=1"))
        assertTrue(markerText.contains("lastDeletedRunDirectories=1"))
        assertTrue(markerText.contains("lastDeleteFailures=0"))
        assertTrue(markerText.contains("lastCleanupSuccess=true"))
        assertTrue(markerText.contains("storageBytesAfter="))
    }

    @Test
    fun cleanupMarkerRecordsFailClosedDeleteFailures() {
        val storageRoot = Files.createTempDirectory("agent-runtime-cleanup-fail-").toFile()
        val cleanupMarker = File(storageRoot, RELIABILITY_CLEANUP_MARKER_FILE)
        val scheduler = ReliabilityCleanupScheduler(
            root = storageRoot,
            policy = ReliabilityRetentionPolicy(
                maxRunDirectories = 1,
                maxStartupScanRunDirectories = 10,
                maxStorageBytes = null,
                cleanupEveryMutations = 1,
            ),
            cleanup = {
                ReliabilityCleanupResult(
                    deletedRunDirectories = 0,
                    storageBytesAfter = 0L,
                    deleteFailures = listOf(
                        ReliabilityDeleteFailure(
                            runId = "stuck-run",
                            reason = "run_directory_still_present_after_delete",
                        ),
                    ),
                )
            },
        )

        scheduler.onStorageMutation()
        val markerText = cleanupMarker.readText()
        assertTrue(markerText.contains("lastCleanupSuccess=false"))
        assertTrue(markerText.contains("lastDeleteFailures=1"))
        assertTrue(markerText.contains("lastDeleteFailedRunIds=stuck-run"))
        assertTrue(markerText.contains("lastDeleteFailureReasons=stuck-run:run_directory_still_present_after_delete"))
        // Fail-closed: never claim success when failures are present.
        assertFalse(markerText.contains("lastCleanupSuccess=true"))
    }

    /** A finished probe run's folder, last changed at [modified]. */
    private fun probeRun(root: File, runId: String, modified: Long): File {
        val dir = File(File(root, RUNS_DIR), encodeFileName(runId)).apply { mkdirs() }
        File(dir, PROBES_JSONL).writeText("{}\n")
        File(dir, RUN_META_JSON).writeText("{}")
        dir.setLastModified(modified)
        return dir
    }
}
