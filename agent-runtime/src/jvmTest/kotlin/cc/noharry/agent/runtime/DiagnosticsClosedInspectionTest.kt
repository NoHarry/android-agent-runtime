@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.RuntimeDiagnostics
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.SessionEventQuery
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Execution inspection keeps its original best-effort shutdown behavior; raw log reads still require an open owner. */
class DiagnosticsClosedInspectionTest {
    @Test fun heldDiagnosticsAfterJoiningReturnAbsentExecutionButKeepCachedEvidence() = runBlocking {
        val root = threadRoot()
        val runtime = threadBuilder(ThreadScriptModel(listOf(finishEvents("done"))), root).build()
        val diagnostics = runtime.diagnostics
        try {
            runtime.startThread(ThreadOptions(threadId = "known")).run("hello", TurnOptions(turnId = "one"))
            val evidenceId = checkNotNull(diagnostics.getRuntimeResult("known", "one")).evidenceIds.single()
            val evidence = checkNotNull(diagnostics.getRuntimeEvidence(evidenceId))
            runtime.closeAndJoin()
            assertEquals(absent(), inspect(diagnostics, "known", "one"))
            assertEquals(absent(), inspect(diagnostics, "unknown", "missing"))
            assertEquals(evidence, diagnostics.getRuntimeEvidence(evidenceId))
            assertNull(diagnostics.getRuntimeEvidence("unknown-evidence"))
            assertRawReadsClosed(diagnostics)
        } finally { runtime.closeAndJoin(); root.deleteRecursively() }
    }

    @Test fun closedWhileAnAcceptedOperationDrainsCanStillInspectAvailableTerminalExecution() = runBlocking {
        val root = threadRoot()
        val runtime = threadBuilder(ThreadScriptModel(listOf(finishEvents("done"))), root).build() as DefaultThreadRuntime
        val diagnostics = runtime.diagnostics
        try {
            runtime.startThread(ThreadOptions(threadId = "known")).run("hello", TurnOptions(turnId = "one"))
            val expected = inspect(diagnostics, "known", "one")
            assertNotNull(expected[0])
            // Simulate an already admitted host operation retaining the owner's log-store hold during shutdown.
            runtime.enterLog()
            try {
                runtime.close()
                assertEquals(expected, inspect(diagnostics, "known", "one"))
                assertEquals(absent(), inspect(diagnostics, "known", "queued-but-never-started"))
                assertRawReadsClosed(diagnostics)
            } finally { runtime.leaveLog() }
            runtime.closeAndJoin()
        } finally { runtime.closeAndJoin(); root.deleteRecursively() }
    }

    @Test fun heldDiagnosticsCanInspectASharedRootAfterTheirOwnerHasJoined() = runBlocking {
        val root = threadRoot()
        val owner = threadBuilder(ThreadScriptModel(listOf(finishEvents("done"))), root).build()
        val sibling = threadBuilder(ThreadScriptModel(emptyList()), root).build()
        val diagnostics = owner.diagnostics
        try {
            owner.startThread(ThreadOptions(threadId = "known")).run("hello", TurnOptions(turnId = "one"))
            val expected = inspect(diagnostics, "known", "one")
            assertNotNull(expected[0])
            val evidenceId = checkNotNull(diagnostics.getRuntimeResult("known", "one")).evidenceIds.single()
            val evidence = checkNotNull(diagnostics.getRuntimeEvidence(evidenceId))
            owner.closeAndJoin()
            assertEquals(expected, inspect(diagnostics, "known", "one"))
            assertEquals(absent(), inspect(diagnostics, "unknown", "missing"))
            assertEquals(evidence, diagnostics.getRuntimeEvidence(evidenceId))
            assertRawReadsClosed(diagnostics)
        } finally { owner.closeAndJoin(); sibling.closeAndJoin(); root.deleteRecursively() }
    }

    private suspend fun inspect(diagnostics: RuntimeDiagnostics, thread: String, turn: String): List<Any?> = listOf(
        diagnostics.getRunState(thread, turn), diagnostics.getRuntimeResult(thread, turn),
        diagnostics.getRuntimeHandoff(thread, turn), diagnostics.getRuntimeTraceEvents(thread, turn),
    )

    private fun absent(): List<Any?> = listOf(null, null, null, emptyList<Any>())

    private suspend fun assertRawReadsClosed(diagnostics: RuntimeDiagnostics) {
        val reads: List<suspend () -> Any> = listOf(
            { diagnostics.querySessionEvents(SessionEventQuery("known")) },
            { diagnostics.replaySessionEvents("known", "one") },
            { diagnostics.logStatus("known") },
        )
        reads.forEach { read ->
            val failure = runCatching { read() }.exceptionOrNull()
            assertTrue("closed raw reads must reject before touching the store", failure is IllegalStateException)
            assertEquals("STORAGE_FAILED: Runtime is closed", failure?.message)
        }
    }
}
