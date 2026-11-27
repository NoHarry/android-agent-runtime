package cc.noharry.agent.runtime.reliability

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.LoopBudgetSnapshot
import cc.noharry.agent.kernel.core.loop.RuntimeObligationLedger
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.LogState
import cc.noharry.agent.runtime.log.ProjectionFolder
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.SpanRun
import cc.noharry.agent.runtime.log.records.CompletionJson
import cc.noharry.agent.runtime.log.records.DiagKind
import cc.noharry.agent.runtime.log.records.DiagRecord
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStatus
import cc.noharry.agent.spi.RuntimeActionOutcome
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary
import cc.noharry.agent.spi.reliability.RuntimeEvidence
import cc.noharry.agent.spi.reliability.RuntimeEvidenceType
import cc.noharry.agent.spi.reliability.RuntimeHandoff
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.spi.reliability.RuntimeRunEnvelope
import cc.noharry.agent.spi.reliability.RuntimeRunPhase
import cc.noharry.agent.spi.reliability.RuntimeRunSnapshot
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.agent.spi.reliability.RuntimeTraceEvent
import cc.noharry.agent.spi.reliability.SuggestedNextAction

/**
 * What the runtime's readers of a run get from P7 (`docs/design/log-as-source-detail.md` 3.3): a span of a thread's log
 * as the run state, result, ledger, budget and diagnostics the reliability store kept in 0.5. A span is read from P7's
 * state while it is among the recent ones, else by folding its own records ([fold]).
 */
internal object RunRecords {
    /** The status the span's run had: its end's, else the last its runtime gave it; null before it gave one. */
    fun status(span: SpanRun): RuntimeRunStatus? {
        span.finished?.let { finished ->
            (finished.result?.get("status") as? kotlinx.serialization.json.JsonPrimitive)?.content
                ?.let { stored -> RuntimeRunStatus.entries.firstOrNull { it.name == stored } }?.let { return it }
            return when (finished.status) {
                TurnStatus.COMPLETED -> RuntimeRunStatus.COMPLETED
                TurnStatus.FAILED -> RuntimeRunStatus.FAILED
                TurnStatus.INTERRUPTED -> RuntimeRunStatus.CANCELLED
                TurnStatus.WAITING_FOR_ANSWER -> RuntimeRunStatus.WAITING_USER_INPUT
            }
        }
        return when (span.status) {
            RunStatus.QUEUED -> RuntimeRunStatus.QUEUED
            RunStatus.RUNNING, RunStatus.RESUMED -> RuntimeRunStatus.RUNNING
            RunStatus.WAITING_FOR_APPROVAL -> RuntimeRunStatus.WAITING_CONFIRMATION
            RunStatus.WAITING_FOR_ANSWER -> RuntimeRunStatus.WAITING_USER_INPUT
            null -> null
        }
    }

    /** The run state of [span] in the log of thread [threadId]; null for a span its runtime never gave a status. */
    fun snapshot(span: SpanRun, threadId: String): RuntimeRunSnapshot? {
        if (span.kind != RunKind.MODEL) return null
        if (span.status == null && span.finished == null) return null
        val status = status(span) ?: return null
        return RuntimeRunSnapshot(
            runId = span.span,
            sessionId = threadId,
            status = status,
            updatedAtEpochMillis = span.updatedAt,
            suggestedNextAction = when (status.takeIf { span.open }) {
                RuntimeRunStatus.WAITING_CONFIRMATION -> SuggestedNextAction.RESUME_CONFIRMATION
                RuntimeRunStatus.WAITING_USER_INPUT -> SuggestedNextAction.START_NEW_AGENT_REQUEST
                else -> null
            },
        )
    }

    fun envelope(span: SpanRun, threadId: String): RuntimeRunEnvelope? {
        val snapshot = snapshot(span, threadId) ?: return null
        return RuntimeRunEnvelope(
            runId = span.span,
            requestId = span.turn.orEmpty(),
            sessionId = threadId,
            status = snapshot.status,
            phase = when (snapshot.status) {
                RuntimeRunStatus.QUEUED -> RuntimeRunPhase.QUEUED
                RuntimeRunStatus.WAITING_CONFIRMATION -> RuntimeRunPhase.WAITING_CONFIRMATION
                RuntimeRunStatus.WAITING_USER_INPUT -> if (span.open) RuntimeRunPhase.WAITING_USER_INPUT else RuntimeRunPhase.TERMINAL
                RuntimeRunStatus.COMPLETED, RuntimeRunStatus.FAILED, RuntimeRunStatus.CANCELLED -> RuntimeRunPhase.TERMINAL
                else -> RuntimeRunPhase.MODEL_RUNNING
            },
            createdAtEpochMillis = span.startedAt,
            updatedAtEpochMillis = span.updatedAt,
        )
    }

    /**
     * The result the run ended with (`run.finished.result`); a run a process death ended (`recovered`, which repair
     * records without one) gets one from its end: cancelled, with the end's error and completion.
     */
    fun result(span: SpanRun): RuntimeResult? {
        val finished = span.finished ?: return null
        finished.result?.let { return ReliabilityJsonCodecs.decodeResult(it.toString()) }
        if (!finished.recovered || span.kind != RunKind.MODEL) return null
        val error = finished.error
        return RuntimeResult(
            runId = span.span,
            status = status(span) ?: RuntimeRunStatus.CANCELLED,
            response = finished.finalResponse.ifEmpty { error?.message.orEmpty() },
            errorCode = error?.code,
            recoverable = error?.recoverable ?: true,
            completion = finished.completion?.let(::summary) ?: RuntimeCompletionSummary.unknown(),
        )
    }

    /** The run's obligation ledger, the latest entry of each id. */
    fun ledger(span: SpanRun): List<RuntimeActionOutcome> = span.ledger.map {
        RuntimeActionOutcome(it.id, it.action, it.status, it.commit, it.code, it.retryable)
    }

    /**
     * The completion the run's ledger gives the outcome its last finished round asked for (success for a text answer, or
     * when none finished): what a run whose answer is in its history but whose end is not was completed with.
     */
    fun completion(span: SpanRun): RuntimeCompletionSummary =
        RuntimeObligationLedger(span.ledgerSalt.orEmpty()).also { it.restore(ledger(span)) }
            .summarize(span.requested ?: RuntimeCompletionOutcome.SUCCEEDED)

    /** The run's budget: the loop's own counts once it ended, an approximation while it runs (3.3). */
    fun budget(span: SpanRun): LoopBudgetSnapshot = LoopBudgetSnapshot(
        roundsStarted = span.rounds,
        toolCallsUsed = span.toolCalls,
        startedAtEpochMillis = span.startedAt,
        latestUsageTokens = span.latestUsageTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
    )

    fun summary(completion: CompletionJson): RuntimeCompletionSummary = RuntimeCompletionSummary(
        completion.outcome, completion.requiredTotal, completion.requiredSucceeded, completion.requiredUnresolved,
        completion.unresolvedCodes, completion.digest,
    )

    /**
     * Span [runId] of [log], a copy: from P7's state when it is a recent one, else folded from its records when P7 keeps
     * where it starts (the [RunsProjection.INDEXED_SPANS] spans before the recent ones); null when the log holds no such
     * span, an older one, does not fold P7 or cannot be read. A log whose commit failed is not read: it loads again, and
     * repairs its open span, on its next use, a turn's.
     */
    fun span(log: ThreadLog, runId: String): SpanRun? = if (log.state is LogState.Failed) null else try {
        val (recent, from) = log.readOrNull(RunsProjection) { state -> state.span(runId)?.copy() to state.older[runId] } ?: (null to null)
        recent ?: from?.let { fold(log, runId, it) }
    } catch (_: LogFailedException) {
        null
    }

    /** Whether [log] holds span [runId] among the spans P7 keeps or indexes; it reads no record. */
    fun holds(log: ThreadLog, runId: String): Boolean = log.state !is LogState.Failed && try {
        log.readOrNull(RunsProjection) { state -> state.span(runId) != null || runId in state.older } == true
    } catch (_: LogFailedException) {
        false
    }

    /** The recent spans of [log], newest first, copies; empty when it cannot be read. */
    fun recent(log: ThreadLog): List<SpanRun> = if (log.state is LogState.Failed) emptyList() else try {
        log.readOrNull(RunsProjection) { state -> state.spans.asReversed().map(SpanRun::copy) }.orEmpty()
    } catch (_: LogFailedException) {
        emptyList()
    }

    /**
     * What the runtime kept of [span]'s run in [log] (`diag`, 1.12), folded from the span's own records: its handoff, the
     * evidence it logged, and its trace, where its creation and status changes come from `run.started`, `run.status` and
     * `run.finished`, a logged evidence's event from that evidence, and its result's evidence (`RESULT_WRITTEN`) from the
     * result `run.finished` carries.
     */
    fun diagnostics(log: ThreadLog, span: SpanRun): RunDiagnostics {
        val diagnostics = RunDiagnostics()
        if (log.state is LogState.Failed) return diagnostics
        val to = if (span.open) log.lastSeq else span.to
        try {
            log.records(span.from, to).use { cursor ->
                while (true) diagnostics.add(cursor.next() ?: break, span.span, log)
            }
        } catch (_: LogFailedException) {
            // What was read stands; the log loads again on its next use.
        }
        return diagnostics
    }

    /** Span [runId] folded from its own records, from its `run.started` at [from] to its `run.finished`. */
    private fun fold(log: ThreadLog, runId: String, from: Long): SpanRun? {
        val folder = ProjectionFolder(log.threadId, listOf(RunsProjection), log::readBlob)
        log.records(from).use { cursor ->
            while (true) {
                val record = cursor.next() ?: break
                folder.apply(record)
                if (record.recordType == RecordType.RUN_FINISHED && record.span == runId) break
            }
        }
        return folder.state(RunsProjection).span(runId)
    }
}

/** A run's diagnostics as its span's records give them back ([RunRecords.diagnostics]). */
internal class RunDiagnostics {
    private val traceEvents = ArrayList<RuntimeTraceEvent>()
    private val evidenceItems = ArrayList<RuntimeEvidence>()
    var handoff: RuntimeHandoff? = null
        private set

    val trace: List<RuntimeTraceEvent> get() = traceEvents.toList()
    val evidence: List<RuntimeEvidence> get() = evidenceItems.toList()

    internal fun add(record: LogRecord, runId: String, log: ThreadLog) {
        if (record.span != runId) return
        when (record.recordType) {
            RecordType.RUN_STARTED -> traceEvents += RuntimeTraceEvent(runId, RUN_CREATED, record.at)
            RecordType.RUN_STATUS -> traceEvents += RuntimeTraceEvent(runId, RUN_STATUS_CHANGED, record.at)
            RecordType.DIAG -> try {
                diag(DiagRecord.decode(record, log.blobSource), runId)
            } catch (e: RuntimeException) {
                // D10: an unreadable or truncated ignorable diagnostic record must not break reading run diagnostics.
                if (!record.ignorable) throw e
            }
            RecordType.RUN_FINISHED -> finished(RunFinishedRecord.decode(record, log.blobSource), runId, record.at)
            else -> Unit
        }
    }

    private fun diag(diag: DiagRecord, runId: String) {
        val body = diag.body.toString()
        when (diag.kind) {
            DiagKind.HANDOFF -> handoff = ReliabilityJsonCodecs.decodeHandoff(body)
            DiagKind.TRACE -> traceEvents += ReliabilityJsonCodecs.decodeTrace(body)
            DiagKind.EVIDENCE -> ReliabilityJsonCodecs.decodeEvidence(body).let { evidence ->
                evidenceItems += evidence
                traceEvents += RuntimeTraceEvent(runId, evidence.traceEventName ?: evidence.type.name, evidence.createdAtEpochMillis, evidence.evidenceId)
            }
            else -> Unit
        }
    }

    /** The run's end: its result's evidence, when the result names one, and the change to its last status. */
    private fun finished(finished: RunFinishedRecord, runId: String, at: Long) {
        val result = finished.result?.let { ReliabilityJsonCodecs.decodeResult(it.toString()) }
        result?.evidenceIds?.lastOrNull { it.contains(RESULT_EVIDENCE) }?.let { id ->
            evidenceItems += RuntimeEvidence(id, runId, RuntimeEvidenceType.RESULT_WRITTEN, "RuntimeResult ${result.status}: ${result.response}", at, RESULT_WRITTEN)
            traceEvents += RuntimeTraceEvent(runId, RESULT_WRITTEN, at, id)
        }
        traceEvents += RuntimeTraceEvent(runId, RUN_STATUS_CHANGED, at)
    }

    private companion object {
        const val RUN_CREATED = "RUN_CREATED"
        const val RUN_STATUS_CHANGED = "RUN_STATUS_CHANGED"
        const val RESULT_WRITTEN = "RESULT_WRITTEN"
        /** What an id of a result's evidence holds (`EvidenceIds`). */
        const val RESULT_EVIDENCE = "-result_written-"
    }
}
