@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.reliability

import cc.noharry.agent.kernel.core.state.RUNS_DIR
import cc.noharry.agent.kernel.core.state.ReliabilityFileDeleter
import cc.noharry.agent.kernel.core.state.deleteTreeWith
import cc.noharry.agent.kernel.core.state.encodeFileName
import cc.noharry.agent.runtime.probe.PROBES_JSONL
import cc.noharry.agent.runtime.probe.RUN_META_JSON
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A deleted conversation's run state goes with its log; what the host's evidence root keeps of its runs (the probes'
 * files) goes with it, folder by folder.
 */
class SessionArtifactDeletionTest {
    @Test fun aDeletedConversationsProbeFoldersGoAndOthersStay() {
        val root = Files.createTempDirectory("delete-probe-runs-").toFile()
        probeRun(root, "one", "removed")
        probeRun(root, "two", "kept")
        probeRun(root, "three", "kept")
        // A run the deleted conversation's thread names, and one whose folder names the conversation (as 0.5 scanned).
        val gone = ProbeRunRetention(root).deleteSession("removed", setOf("two"))
        assertEquals(setOf("two", encodeFileName("one")), gone)
        assertFalse(runDir(root, "one").exists())
        assertFalse(runDir(root, "two").exists())
        assertTrue(runDir(root, "three").isDirectory)
    }

    @Test fun failedDeletesAreReportedAndCanBeRetried() {
        val root = Files.createTempDirectory("delete-failing-probe-run-").toFile()
        probeRun(root, "one", "removed")
        assertEquals(emptySet<String>(), ProbeRunRetention(root, fileDeleter = ReliabilityFileDeleter { false }).deleteSession("removed", setOf("one")))
        assertTrue(runDir(root, "one").isDirectory)
        assertEquals(setOf("one"), ProbeRunRetention(root).deleteSession("removed", setOf("one")))
    }

    @Test fun aTreeDeletionNeverFollowsNestedLinks() {
        val root = Files.createTempDirectory("delete-tree-").toFile()
        val outside = Files.createTempDirectory("retained-workspace-").toFile()
        val retained = File(outside, "keep.txt").apply { writeText("keep") }
        val directory = File(root, "with-link").apply { mkdirs() }
        Files.createSymbolicLink(File(directory, "workspace").toPath(), outside.toPath())
        assertTrue(directory.deleteTreeWith())
        assertEquals("keep", retained.readText())
    }

    private fun runDir(root: File, runId: String) = File(File(root, RUNS_DIR), encodeFileName(runId))

    private fun probeRun(root: File, runId: String, sessionId: String) {
        val dir = runDir(root, runId).apply { mkdirs() }
        File(dir, PROBES_JSONL).writeText("{}\n")
        File(dir, RUN_META_JSON).writeText("""{"runId":"$runId","sessionId":"$sessionId"}""")
    }
}
