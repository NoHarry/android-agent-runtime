@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.reliability

import cc.noharry.agent.kernel.core.state.DefaultReliabilityFileDeleter
import cc.noharry.agent.kernel.core.state.RELIABILITY_CLEANUP_MARKER_FILE
import cc.noharry.agent.kernel.core.state.RUNS_DIR
import cc.noharry.agent.kernel.core.state.ReliabilityDirectoryLister
import cc.noharry.agent.kernel.core.state.ReliabilityFileDeleter
import cc.noharry.agent.kernel.core.state.ReliabilityRetentionPolicy
import cc.noharry.agent.kernel.core.state.deleteTreeWith
import cc.noharry.agent.kernel.core.state.encodeFileName
import cc.noharry.agent.kernel.core.state.measureStorageBytes
import cc.noharry.agent.kernel.core.state.saturatingAdd
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.FakeModelClient
import cc.noharry.agent.runtime.probe.PROBES_JSONL
import cc.noharry.agent.runtime.probe.PROBE_COMPLETENESS_JSON
import cc.noharry.agent.runtime.probe.RUN_META_JSON
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.RuntimeEvidenceConfig
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The host's evidence root stays bounded on its own: each probe run written is followed by a retention pass over the
 * run folders ([ProbeRunRetention]), which deletes the oldest finished ones past the policy, never one whose probe run
 * has not finished, and fails closed when a folder cannot go or the root cannot be measured.
 */
class ReliabilityProbeRetentionProductionTest {
    @Test
    fun productionRetentionDeletesOldFinishedProbeRunsAndKeepsTheNewest() = runBlocking {
        val root = Files.createTempDirectory("ret-prod-probe-").toFile()
        val unrelated = File(root.parentFile, "host-unrelated-credentials-${root.name}.json")
        try {
            unrelated.writeText("""{"apiKey":"do-not-delete"}""")
            evidenceRuntime(root, tightPolicy(maxRuns = 32)).run(req("term-old", "finish terminal old")).toList()
            val oldDir = requireRunDir(root, "term-old").also { it.setLastModified(1_000L) }
            assertProbeSidecarSetPresent(oldDir)
            val waiting = unfinishedProbeRun(root, "wait-conf", 1_500L)

            evidenceRuntime(root, tightPolicy(maxRuns = 2)).run(req("term-new", "finish terminal new")).toList()

            val newDir = requireRunDir(root, "term-new")
            assertFalse(oldDir.exists())
            assertTrue(waiting.isDirectory)
            assertProbeSidecarSetPresent(newDir)
            val markerText = File(root, RELIABILITY_CLEANUP_MARKER_FILE).readText()
            assertTrue(markerText.contains("lastCleanupSuccess=true"))
            assertTrue(markerText.contains("lastDeleteFailures=0"))
            assertEquals("""{"apiKey":"do-not-delete"}""", unrelated.readText())
        } finally {
            root.deleteRecursively()
            unrelated.delete()
        }
    }

    @Test
    fun onlyAFinishedProbeRunsFolderIsDeleted() {
        val root = Files.createTempDirectory("ret-prod-terminal-only-").toFile()
        try {
            // A folder with neither probe events nor run-meta (what 0.5 left, or a run just opened) is not a finished run.
            val unknown = runDir(root, "unknown").apply { mkdirs(); setLastModified(1_000L) }
            val running = unfinishedProbeRun(root, "running", 1_500L)
            val old = finishedProbeRun(root, "old-finished", 1_700L)
            finishedProbeRun(root, "new-finished", 2_000L)
            ProbeRunRetention(root, tightPolicy(maxRuns = 1)).onRunWritten()

            assertTrue(unknown.isDirectory)
            assertTrue(running.isDirectory)
            assertFalse(old.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aFolderThatCannotBeDeletedFailsClosedAndIsDeletedOnTheNextPass() {
        val root = Files.createTempDirectory("ret-prod-fail-").toFile()
        try {
            val policy = tightPolicy(maxRuns = 1)
            val block = AtomicBoolean(true)
            val oldDir = finishedProbeRun(root, "old-finished", 1_000L)
            val blocked = File(oldDir, RUN_META_JSON)
            val deleter = ReliabilityFileDeleter { file ->
                if (block.get() && file.canonicalPath == blocked.canonicalPath) false else file.delete()
            }
            val retention = ProbeRunRetention(root, policy, fileDeleter = deleter)
            finishedProbeRun(root, "new-finished", 2_000L)
            retention.onRunWritten()

            val marker = File(root, RELIABILITY_CLEANUP_MARKER_FILE).readText()
            assertTrue(oldDir.isDirectory)
            assertTrue(marker.contains("lastCleanupSuccess=false"))
            assertTrue(Regex("lastDeleteFailures=[1-9]").containsMatchIn(marker))
            assertTrue(marker.contains("lastDeleteFailedRunIds=") && marker.contains(encodeFileName("old-finished")))

            block.set(false)
            retention.onRunWritten()
            assertFalse(oldDir.exists())
            val ok = File(root, RELIABILITY_CLEANUP_MARKER_FILE).readText()
            assertTrue(ok.contains("lastCleanupSuccess=true"))
            assertTrue(ok.contains("lastDeleteFailures=0"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun retryKeepsTheNewerRunAfterDeletingAnOlderRunsSidecar() =
        retryAfterPartialDelete(PROBES_JSONL, RUN_META_JSON)

    @Test
    fun retryKeepsTheOriginalTargetAfterDeletingItsCompletionMarker() =
        retryAfterPartialDelete(RUN_META_JSON, PROBES_JSONL)

    private fun retryAfterPartialDelete(firstChild: String, blockedChild: String) {
        val root = Files.createTempDirectory("ret-prod-retry-").toFile()
        try {
            val old = finishedProbeRun(root, "old", 1_000L)
            val newer = finishedProbeRun(root, "newer", 2_000L)
            var blocked = true
            val lister = ReliabilityDirectoryLister { dir ->
                val listed = dir.listFiles()
                if (dir == old) listed?.sortedBy { it.name != firstChild }?.toTypedArray() else listed
            }
            val deleter = ReliabilityFileDeleter { file ->
                if (blocked && file == File(old, blockedChild)) false else file.delete()
            }
            val marker = File(root, RELIABILITY_CLEANUP_MARKER_FILE)
            fun cleanup() = ProbeRunRetention(root, tightPolicy(maxRuns = 1), deleter, lister).onRunWritten()

            cleanup()
            assertTrue(marker.readText().contains("lastCleanupSuccess=false"))
            assertFalse(File(old, firstChild).exists())
            assertTrue(File(old, blockedChild).isFile)
            assertTrue("removing the first child advanced the directory mtime", old.lastModified() > newer.lastModified())

            // Recreate the retention object to exercise recovery of a previously selected target.
            cleanup()
            assertTrue(marker.readText().contains("lastCleanupSuccess=false"))
            assertTrue(old.isDirectory)
            assertTrue(newer.isDirectory)

            blocked = false
            cleanup()
            assertFalse(old.exists())
            assertTrue(File(newer, RUN_META_JSON).isFile)
            assertTrue(File(newer, PROBES_JSONL).isFile)
            assertTrue(marker.readText().contains("lastCleanupSuccess=true"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deleteTreeWithListFilesNullDoesNotTreatDirectoryAsEmpty() {
        val root = Files.createTempDirectory("ret-delete-tree-null-").toFile()
        try {
            val dir = File(root, "run-dir")
            assertTrue(dir.mkdirs())
            val child = File(dir, "keep-me.txt")
            child.writeText("x")
            val nullLister = ReliabilityDirectoryLister { null }
            assertFalse("listFiles==null must fail closed", dir.deleteTreeWith(DefaultReliabilityFileDeleter, nullLister))
            assertTrue(dir.isDirectory)
            assertTrue(child.isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun measureStorageBytesListFailureIsIncompleteNotHugeSentinel() {
        val root = Files.createTempDirectory("ret-storage-bytes-").toFile()
        try {
            File(root, "a.bin").writeBytes(ByteArray(8))
            val m = root.measureStorageBytes(ReliabilityDirectoryLister { null })
            assertFalse(m.complete)
            assertTrue(m.failures.any { it.startsWith("storage_bytes_list_failed:") })
            // Incomplete must not encode as a huge comparable capacity.
            assertTrue(m.bytes < (1L shl 40))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun anIncompleteStorageMeasureDeletesNoRun() {
        val root = Files.createTempDirectory("ret-disk-incomplete-").toFile()
        try {
            val policy = diskPolicy(maxBytes = 50L * 1024L * 1024L)
            val poison = File(root, "misc-cache").also {
                assertTrue(it.mkdirs())
                File(it, "blob.bin").writeBytes(ByteArray(16))
            }
            val lister = ReliabilityDirectoryLister { dir -> if (dir.canonicalPath == poison.canonicalPath) null else dir.listFiles() }
            val oldDir = finishedProbeRun(root, "old-finished", 1_000L)
            finishedProbeRun(root, "new-finished", 2_000L)
            ProbeRunRetention(root, policy, directoryLister = lister).onRunWritten()

            val marker = File(root, RELIABILITY_CLEANUP_MARKER_FILE).readText()
            assertTrue(oldDir.isDirectory)
            assertTrue(marker.contains("lastCleanupSuccess=false"))
            assertTrue(marker.contains("storage_bytes_list_failed"))

            ProbeRunRetention(root, policy).onRunWritten()
            assertTrue(oldDir.isDirectory)
            assertTrue(File(root, RELIABILITY_CLEANUP_MARKER_FILE).readText().contains("lastCleanupSuccess=true"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aCompleteDiskLimitDeletesTheOldestFinishedRun() {
        val root = Files.createTempDirectory("ret-disk-complete-").toFile()
        try {
            val oldDir = finishedProbeRun(root, "old-finished", 1_000L)
            File(oldDir, PROBES_JSONL).writeText("x".repeat(2_000))
            val newDir = finishedProbeRun(root, "new-finished", 2_000L)
            ProbeRunRetention(root, diskPolicy(maxBytes = 400L)).onRunWritten()

            assertFalse(oldDir.exists())
            assertTrue(newDir.isDirectory)
            val marker = File(root, RELIABILITY_CLEANUP_MARKER_FILE).readText()
            assertTrue(marker.contains("lastCleanupSuccess=true"))
            assertTrue(marker.contains("lastDeleteFailures=0"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun saturatingAddDoesNotOverflow() {
        assertEquals(Long.MAX_VALUE, saturatingAdd(Long.MAX_VALUE, 1L))
        assertEquals(Long.MAX_VALUE, saturatingAdd(Long.MAX_VALUE - 10L, 100L))
        assertEquals(30L, saturatingAdd(10L, 20L))
        val deep = Files.createTempDirectory("ret-sat-nest-").toFile()
        try {
            File(deep, "a.bin").writeBytes(ByteArray(8))
            File(deep, "b.bin").writeBytes(ByteArray(8))
            val m = deep.measureStorageBytes()
            assertTrue(m.complete)
            assertEquals(16L, m.bytes)
        } finally {
            deep.deleteRecursively()
        }
    }

    private fun tightPolicy(maxRuns: Int) = ReliabilityRetentionPolicy(
        maxRunDirectories = maxRuns,
        maxStartupScanRunDirectories = 40,
        maxStorageBytes = null,
        cleanupEveryMutations = 1,
    )

    private fun diskPolicy(maxBytes: Long) = ReliabilityRetentionPolicy(
        maxRunDirectories = 32,
        maxStartupScanRunDirectories = 40,
        maxStorageBytes = maxBytes,
        cleanupEveryMutations = 1,
    )

    private fun evidenceRuntime(root: File, policy: ReliabilityRetentionPolicy): DefaultAgentRuntime =
        AgentRuntimeBuilder.create()
            .modelClient(
                FakeModelClient(
                    eventsByRound = listOf(
                        listOf(ModelEvent.ToolCall("finish-1", "finish", """{"response":"done"}"""), ModelEvent.Completed),
                    ),
                ),
            )
            .runtimeEvidence(RuntimeEvidenceConfig(storageRoot = root, enabledProbePackIds = setOf("bench_core"), casePackId = "none"))
            .reliabilityRetentionPolicy(policy)
            .buildEngine() as DefaultAgentRuntime

    private fun req(id: String, input: String) = AgentRequest(requestId = id, sessionId = "sess-ret", input = input)

    private fun runDir(root: File, runId: String) = File(File(root, RUNS_DIR), encodeFileName(runId))

    private fun requireRunDir(root: File, runId: String): File {
        val dir = runDir(root, runId)
        assertTrue("expected run dir for $runId under $root; present=${File(root, RUNS_DIR).listFiles()?.map { it.name }}", dir.isDirectory)
        return dir
    }

    private fun finishedProbeRun(root: File, runId: String, modified: Long): File {
        val dir = unfinishedProbeRun(root, runId, modified)
        File(dir, RUN_META_JSON).writeText("""{"startedAtEpochMillis":$modified}""")
        dir.setLastModified(modified)
        return dir
    }

    /** A probe run still going (a run waiting for approval): probe events, no `run-meta.json`. */
    private fun unfinishedProbeRun(root: File, runId: String, modified: Long): File {
        val dir = runDir(root, runId).apply { mkdirs() }
        File(dir, PROBES_JSONL).writeText("{}\n")
        dir.setLastModified(modified)
        return dir
    }

    private fun assertProbeSidecarSetPresent(runDir: File) {
        assertTrue(File(runDir, PROBES_JSONL).isFile)
        assertTrue(File(runDir, PROBE_COMPLETENESS_JSON).isFile)
        assertTrue(File(runDir, RUN_META_JSON).isFile)
    }
}
