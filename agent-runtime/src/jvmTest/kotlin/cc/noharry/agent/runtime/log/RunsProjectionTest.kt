@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.context.TodoStatus
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.TodoProjection
import cc.noharry.agent.runtime.log.records.DiagKind
import cc.noharry.agent.runtime.log.records.DiagRecord
import cc.noharry.agent.runtime.log.records.ActivatedTool
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.ToolsActivationRecord
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.ObligationRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.RoundCorrection
import cc.noharry.agent.runtime.log.records.RoundOutcomeKind
import cc.noharry.agent.runtime.log.records.RoundOutcomeRecord
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.RunStatus
import cc.noharry.agent.runtime.log.records.RunStatusRecord
import cc.noharry.agent.runtime.log.records.TodoJson
import cc.noharry.agent.runtime.log.records.TodoReason
import cc.noharry.agent.runtime.log.records.TodoSetRecord
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.reliability.ReliabilityJsonCodecs
import cc.noharry.agent.runtime.reliability.RunRecords
import cc.noharry.agent.spi.RuntimeActionStatus
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.spi.reliability.RuntimeRunPhase
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.agent.spi.reliability.RuntimeTraceEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P7 and P8 on a log (`docs/design/log-as-source-detail.md` 3.3): what a span's records fold to (status, end and result,
 * ledger, budget, corrections, diagnostics), the recent spans kept and an older one folded on demand, the completion a
 * run ended by a process death after its answer is repaired with (4.1), and the todo list; each passing
 * [ProjectionTestHarness].
 */
class RunsProjectionTest {
    private val fixture = LogFixture(
        JdbcDriver, LogFixture.QUICK, repair = LogRepair,
        registered = { listOf(HistoryProjection, RunsProjection, TodoProjection) },
    )

    @After
    fun close() = fixture.close()

    @Test
    fun aSpansStatusLedgerBudgetDiagnosticsAndEndAreFolded() {
        val history = fixture.historyLog()
        val span = start(history, "s1")
        history.append(RunStatusRecord(RunStatus.QUEUED))
        history.append(RunStatusRecord(RunStatus.RUNNING))
        history.header(header())
        val request = history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, header().request(history.surface())))
        history.append(ToolCallRecord(request.seq, 0, "c1", name = "set", arguments = "{}"))
        history.append(ToolCallRecord(request.seq, 1, "t1", name = "update_todo", arguments = "{}"))
        history.append(ToolCallRecord(request.seq, 2, "f1", name = "finish", arguments = """{"response":"Half.","outcome":" Partial "}"""))
        history.append(ObligationRecord("o1", "set", RuntimeActionStatus.DECLARED, RuntimeCommitStatus.NOT_COMMITTED))
        history.append(ObligationRecord("o1", "set", RuntimeActionStatus.SUCCEEDED, RuntimeCommitStatus.COMMITTED))
        history.append(RoundOutcomeRecord(request.seq, RoundOutcomeKind.FINISHED, listOf("f1"), listOf(RoundCorrection.FINISH_RETRY)))
        history.append(DiagRecord(DiagKind.TRACE, trace("RUN_CREATED")))
        history.append(DiagRecord(DiagKind.TRACE, trace("RESULT_WRITTEN")))
        history.append(RunStatusRecord(RunStatus.WAITING_FOR_APPROVAL))

        val open = state { it.span("s1") }!!
        assertEquals(RuntimeRunStatus.WAITING_CONFIRMATION, RunRecords.status(open))
        assertEquals(RuntimeRunPhase.WAITING_CONFIRMATION, RunRecords.envelope(open, LogFixture.THREAD)?.phase)
        assertEquals(1 to 1, open.rounds to open.toolCalls)
        assertEquals(RuntimeCompletionOutcome.PARTIAL, open.requested)
        assertEquals(listOf(RuntimeActionStatus.SUCCEEDED), RunRecords.ledger(open).map { it.status })
        assertEquals(listOf(RoundCorrection.FINISH_RETRY), open.corrections)
        // The trace a reader folds from the span: its creation and status changes from its records, the logged events.
        assertEquals(
            listOf("RUN_CREATED", "RUN_STATUS_CHANGED", "RUN_STATUS_CHANGED", "RUN_CREATED", "RESULT_WRITTEN", "RUN_STATUS_CHANGED"),
            RunRecords.diagnostics(history.log, open).trace.map { it.eventName },
        )
        assertTrue(open.tookARound)
        assertEquals(span.seq, open.from)

        val result = RuntimeResult("s1", RuntimeRunStatus.COMPLETED, "Half.")
        history.append(RunStatusRecord(RunStatus.RESUMED))
        history.append(
            RunFinishedRecord(
                TurnStatus.COMPLETED, "Half.", result = Json.parseToJsonElement(ReliabilityJsonCodecs.encodeResult(result)) as JsonObject,
                rounds = 3, toolCalls = 4, usage = LoggedUsage(),
            ),
        )

        val ended = state { it.span("s1") }!!
        assertEquals(result, RunRecords.result(ended))
        assertEquals(RuntimeRunStatus.COMPLETED, RunRecords.snapshot(ended, LogFixture.THREAD)?.status)
        assertEquals(RuntimeRunPhase.TERMINAL, RunRecords.envelope(ended, LogFixture.THREAD)?.phase)
        assertEquals(3 to 4, RunRecords.budget(ended).roundsStarted to RunRecords.budget(ended).toolCallsUsed)
        assertNull(state { it.open })
        ProjectionTestHarness.check(history.log, RunsProjection)
    }

    @Test
    fun aSpanReadOutOfTheLogDoesNotChangeAsTheLogGoesOn() {
        val history = fixture.historyLog()
        start(history, "s1")
        history.append(ObligationRecord("o1", "set", RuntimeActionStatus.DECLARED, RuntimeCommitStatus.NOT_COMMITTED))
        val read = RunRecords.span(history.log, "s1")!!
        history.append(ObligationRecord("o2", "set", RuntimeActionStatus.DECLARED, RuntimeCommitStatus.NOT_COMMITTED))
        assertEquals(listOf("o1"), RunRecords.ledger(read).map { it.obligationId })
        assertEquals(listOf("o1", "o2"), RunRecords.ledger(RunRecords.span(history.log, "s1")!!).map { it.obligationId })
    }

    @Test
    fun recordsOfASpanNoLongerOpenChangeNeitherItsRunNorItsTools() {
        // As a fold reads them (a store never appends them: 1.4): a span's records after its end, then another span's.
        val records = listOf(
            record(0, null, ThreadCreatedRecord("t", 0L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))),
            record(1, "s1", RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK)),
            record(2, "s1", RunFinishedRecord(TurnStatus.COMPLETED, "", rounds = 0, toolCalls = 0, usage = LoggedUsage())),
            record(3, "s1", ObligationRecord("late", "set", RuntimeActionStatus.DECLARED, RuntimeCommitStatus.NOT_COMMITTED)),
            record(4, "s1", ToolsActivationRecord(listOf(ActivatedTool("late_tool", source = "schema_json", schema = "sha")), emptyList(), inheritable = true)),
            record(5, "s1", RunStatusRecord(RunStatus.RUNNING)),
        )
        val folder = ProjectionFolder("t", listOf(RunsProjection, cc.noharry.agent.runtime.log.projections.ActivationProjection)) { null }
        records.forEach(folder::apply)
        val run = folder.state(RunsProjection).span("s1")!!
        assertEquals(emptyList<String>(), RunRecords.ledger(run).map { it.obligationId })
        assertEquals(RuntimeRunStatus.COMPLETED, RunRecords.status(run))
        val tools = folder.state(cc.noharry.agent.runtime.log.projections.ActivationProjection)
        assertEquals(emptyList<String>(), tools.inherited.map { it.name } + tools.tools.map { it.name })
    }

    @Test
    fun theRecentSpansAreKeptAndAnOlderOneIsFoldedFromItsRecords() {
        val history = fixture.historyLog()
        val spans = (1..RunsProjection.RECENT_SPANS + 4).map { "run-$it" }
        spans.forEach { id ->
            start(history, id)
            val result = RuntimeResult(id, RuntimeRunStatus.COMPLETED, "answer $id")
            history.append(
                RunFinishedRecord(
                    TurnStatus.COMPLETED, "answer $id", result = Json.parseToJsonElement(ReliabilityJsonCodecs.encodeResult(result)) as JsonObject,
                    rounds = 1, toolCalls = 0, usage = LoggedUsage(),
                ),
            )
            history.span = null
        }

        assertEquals(spans.takeLast(RunsProjection.RECENT_SPANS + 1), state { it.spans }.map { it.span })
        assertEquals(spans.take(3), state { it.older.keys.toList() })
        assertNull(state { it.span("run-1") })
        assertEquals("answer run-1", RunRecords.span(history.log, "run-1")?.let(RunRecords::result)?.response)
        assertNull(RunRecords.span(history.log, "no-such-run"))
        ProjectionTestHarness.check(history.log, RunsProjection)
    }

    @Test
    fun aRunBeforeTheIndexedOnesIsNotReadBack() {
        val history = fixture.historyLog()
        val spans = (1..RunsProjection.RECENT_SPANS + 1 + RunsProjection.INDEXED_SPANS + 2).map { "run-$it" }
        spans.forEach { id ->
            start(history, id)
            history.append(RunFinishedRecord(TurnStatus.COMPLETED, "answer $id", rounds = 1, toolCalls = 0, usage = LoggedUsage()))
            history.span = null
        }
        assertEquals(RunsProjection.INDEXED_SPANS, state { it.older.size })
        // As 0.5's store kept the folders of its newest 256 runs.
        assertNull(RunRecords.span(history.log, "run-1"))
        assertEquals("run-3", state { it.older.keys.first() })
        assertEquals("answer run-3", RunRecords.span(history.log, "run-3")?.finished?.finalResponse)
    }

    @Test
    fun aRunADeathEndedAfterItsAnswerIsRepairedWithTheCompletionItsLedgerGives() {
        val history = fixture.historyLog()
        start(history, "s1")
        history.message(ModelMessage("user", "unlock the car"), MessageOrigin.INPUT)
        history.header(header())
        val request = history.append(RequestRebuild.record(RequestPurpose.TURN, 1, 1, header().request(history.surface())))
        history.append(ToolCallRecord(request.seq, 0, "f1", name = "finish", arguments = """{"response":"Unlocked.","outcome":"success"}"""))
        history.append(ObligationRecord("o1", "unlock", RuntimeActionStatus.DECLARED, RuntimeCommitStatus.NOT_COMMITTED, code = "LOCKED"))
        history.append(RoundOutcomeRecord(request.seq, RoundOutcomeKind.FINISHED, listOf("f1")))
        history.message(ModelMessage("assistant", "Unlocked."), MessageOrigin.FINAL)
        history.log.flushNow()

        fixture.reopen()
        val log = fixture.logs.open(LogFixture.THREAD)!!
        val finished = log.all().mapNotNull { it.payload() as? RunFinishedRecord }.single()

        assertTrue(finished.recovered)
        assertEquals(TurnStatus.COMPLETED, finished.status)
        // A finish asking for success with a required action unresolved completes as failed, as the loop's ledger had it.
        val completion = checkNotNull(finished.completion)
        assertEquals(RuntimeCompletionOutcome.FAILED to 1, completion.outcome to completion.requiredUnresolved)
        assertEquals(listOf("LOCKED"), completion.unresolvedCodes)
        val repaired = log.read(RunsProjection) { it.span("s1") }!!
        assertEquals(RuntimeRunStatus.COMPLETED, RunRecords.result(repaired)?.status)
        assertEquals(RuntimeCompletionOutcome.FAILED, RunRecords.result(repaired)?.completion?.outcome)
        ProjectionTestHarness.check(log, RunsProjection)
    }

    @Test
    fun theTodoListIsTheLatestOneSet() {
        val history = fixture.historyLog()
        start(history, "s1")
        assertEquals(-1L, history.log.read(TodoProjection) { it.at })
        history.append(TodoSetRecord(listOf(TodoJson("Find parking", TodoStatus.in_progress)), TodoReason.TOOL))
        val closed = history.append(TodoSetRecord(listOf(TodoJson("Find parking", TodoStatus.completed)), TodoReason.CLOSED_ON_SUCCESS))

        assertEquals(listOf(TodoJson("Find parking", TodoStatus.completed)), history.log.read(TodoProjection) { it.items })
        assertEquals(closed.at, history.log.read(TodoProjection) { it.at })
        ProjectionTestHarness.check(history.log, TodoProjection)
    }

    private fun record(seq: Long, span: String?, payload: RecordPayload) =
        LogRecord(seq, seq, payload.type.wireName, span, span, data = RecordCodecs.encode(payload), ignorable = payload.type.ignorable)

    private fun start(history: HistoryLog, id: String): LogRecord {
        history.span = SpanRef(id, "turn-$id")
        return history.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK, ledgerSalt = "salt-$id"))
    }

    private fun <R> state(block: (cc.noharry.agent.runtime.log.projections.RunsState) -> R): R =
        fixture.logs.open(LogFixture.THREAD)!!.read(RunsProjection, block)

    private fun trace(name: String): JsonObject =
        Json.parseToJsonElement(ReliabilityJsonCodecs.encodeTrace(RuntimeTraceEvent("s1", name, 1L))) as JsonObject
}
