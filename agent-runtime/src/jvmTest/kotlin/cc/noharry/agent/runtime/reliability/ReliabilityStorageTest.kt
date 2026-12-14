@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.reliability

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.runtime.ThreadScriptModel
import cc.noharry.agent.runtime.threadBuilder
import cc.noharry.agent.runtime.threadRoot
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.reliability.RuntimeEvidenceType
import cc.noharry.agent.spi.reliability.RuntimeRunPhase
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import kotlinx.coroutines.runBlocking
import cc.noharry.agent.runtime.log.all
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A run's state, result and diagnostics are kept by its thread's log (P7, `docs/design/log-as-source-detail.md` 3.3):
 * a later runtime on the storage root reads them back through the thread's diagnostics, nothing of them in files.
 */
class ReliabilityStorageTest {
    @Test
    fun aTurnsRunStateResultAndDiagnosticsAreReadBackFromItsLogAfterARestart() = runBlocking {
        val root = threadRoot()
        val model = ThreadScriptModel(
            listOf(
                listOf(
                    ModelEvent.ToolCall("tool-1", "finish", """{"response":"done token=$FAKE_SECRET_KEY phone=13800138000"}"""),
                    ModelEvent.Completed,
                ),
            ),
        )
        val first = threadBuilder(model, root).build()
        first.startThread(ThreadOptions(threadId = "kept")).run("run", TurnOptions(turnId = "turn-1"))
        val live = checkNotNull(first.diagnostics.getRuntimeResult("kept", "turn-1"))
        first.closeAndJoin()

        threadBuilder(ThreadScriptModel(emptyList()), root).build().use { restored ->
            val diagnostics = restored.diagnostics
            assertEquals(live, diagnostics.getRuntimeResult("kept", "turn-1"))
            assertEquals(RuntimeRunStatus.COMPLETED, diagnostics.getRunState("kept", "turn-1")?.status)
            val evidence = checkNotNull(diagnostics.getRuntimeEvidence(live.evidenceIds.single()))
            val traceNames = diagnostics.getRuntimeTraceEvents("kept", "turn-1").map { it.eventName }
            val engine = (restored as DefaultThreadRuntime).engine
            assertEquals(RuntimeEvidenceType.RESULT_WRITTEN, evidence.type)
            assertTrue(traceNames.contains("RUN_CREATED"))
            assertTrue(traceNames.contains("RESULT_WRITTEN"))
            assertEquals(RuntimeRunPhase.TERMINAL, engine.getRunEnvelope(live.runId)?.phase)
            // The workpad is kept in the runtime's memory only: no reader needs it once that let the run go.
            assertNull(engine.getRuntimeWorkpad(live.runId))
            assertRedacted(evidence.summary)
        }
        assertFalse("no reliability files", java.io.File(root, "storage/runtime").exists())
    }

    @Test
    fun evidenceIsFoundByItsIdInALaterRuntime() = runBlocking {
        val root = threadRoot()
        val first = threadBuilder(ThreadScriptModel(listOf(listOf(ModelEvent.ToolCall("f", "finish", """{"response":"done"}"""), ModelEvent.Completed))), root).build()
        first.startThread(ThreadOptions(threadId = "kept")).run("run", TurnOptions(turnId = "turn-1"))
        val evidenceId = checkNotNull(first.diagnostics.getRuntimeResult("kept", "turn-1")).evidenceIds.single()
        first.closeAndJoin()

        threadBuilder(ThreadScriptModel(emptyList()), root).build().use { restored ->
            // By its id alone, before any other diagnostics call names the turn: the id names its run and thread.
            val evidence = checkNotNull(restored.diagnostics.getRuntimeEvidence(evidenceId)) { "evidence $evidenceId read by id alone" }
            assertEquals(RuntimeEvidenceType.RESULT_WRITTEN, evidence.type)
            assertEquals("RuntimeResult COMPLETED: done", evidence.summary)
        }
    }

    @Test
    fun aLaterRuntimeReadsTheRunsItLists() {
        RunLogFixture().use { fixture ->
            for (id in listOf("run-1", "run-2")) {
                fixture.start(id, "s")
                fixture.storage.saveResult(RuntimeResult(id, RuntimeRunStatus.COMPLETED, "done $id"))
                fixture.finish(id)
            }
            // A later runtime running in the session again: it knows its own run alone. A run of the session that nobody
            // listed yet is found through the session's log.
            val later = fixture.reopened(runningIn = "s")
            assertEquals("done run-1", later.readResult("run-1")?.response)
            val listed = later.recentRunsForSession("s", 10).map { it.runId }
            assertEquals(listOf("run-2", "run-1"), listed.filter { it.startsWith("run-") })
            assertEquals("done run-1", later.readResult("run-1")?.response)
            assertEquals(RuntimeRunStatus.COMPLETED, later.readSnapshot("run-2")?.status)
            // What the model reads of the session's earlier turns (`/context/session/current.json`).
            val current = cc.noharry.agent.runtime.workspace.sessionCurrentJson("s", later.recentRunsForSession("s", 3), later)
            assertTrue(current, current.contains("done run-1") && current.contains("done run-2"))
        }
    }

    @Test
    fun aSpanLogsOnlyTheDiagnosticsAReaderNeedsAndAtMostItsBound() {
        RunLogFixture().use { fixture ->
            val span = fixture.start("run-1", "s")
            val storage = fixture.storage
            storage.saveWorkpad(cc.noharry.agent.spi.reliability.RuntimeWorkpad("run-1", updatedAtEpochMillis = 1L))
            storage.saveOpenConfusion(cc.noharry.agent.spi.reliability.OpenConfusion("run-1", "s", "Which?", cc.noharry.agent.spi.reliability.SuggestedNextAction.START_NEW_AGENT_REQUEST))
            storage.saveEvidence(cc.noharry.agent.spi.reliability.RuntimeEvidence("e-workpad", "run-1", RuntimeEvidenceType.WORKPAD_UPDATED, "updated", 1L))
            storage.appendTrace(cc.noharry.agent.spi.reliability.RuntimeTraceEvent("run-1", "RUN_STATUS_CHANGED", 1L))
            storage.appendTrace(cc.noharry.agent.spi.reliability.RuntimeTraceEvent("run-1", "WORKPAD_UPDATED", 1L, evidenceId = "e-workpad"))
            assertEquals("nothing a reader needs later", 0, span.log.all().count { it.type == "diag" })

            repeat(MAX_SPAN_DIAGNOSTICS + 8) { index ->
                storage.appendTrace(cc.noharry.agent.spi.reliability.RuntimeTraceEvent("run-1", "EMPTY_COMPLETION_OBSERVED", index.toLong(), details = mapOf("modelRound" to "$index")))
            }
            val diag = span.log.all().filter { it.type == "diag" }
            assertEquals(MAX_SPAN_DIAGNOSTICS, diag.size)
            assertTrue(diag.all { it.ignorable && it.span == "run-1" })
        }
    }

    private fun assertRedacted(summary: String) {
        assertFalse(summary.contains(FAKE_SECRET_KEY))
        assertFalse(summary.contains("13800138000"))
        assertTrue(summary.contains("[REDACTED_SECRET]") || summary.contains("[REDACTED_PHONE]"))
    }
}

private const val MAX_SPAN_DIAGNOSTICS = cc.noharry.agent.runtime.log.TurnLog.MAX_DIAGNOSTICS

/** A made-up key the redaction must catch; built at run time so the source never holds a key-shaped literal. */
private val FAKE_SECRET_KEY = "sk-" + "storagesecret123"
