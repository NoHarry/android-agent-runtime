package cc.noharry.agent.runtime.reliability

import cc.noharry.agent.kernel.core.state.EvidenceIds
import cc.noharry.agent.kernel.core.state.ReliabilityStorage
import cc.noharry.agent.runtime.log.DiagnosticAppend
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.LogState
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.log.runStatus
import cc.noharry.agent.runtime.log.projections.SpanRun
import cc.noharry.agent.runtime.log.records.DiagKind
import cc.noharry.agent.runtime.log.records.DiagRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.spi.reliability.OpenConfusion
import cc.noharry.agent.spi.reliability.RuntimeEvidence
import cc.noharry.agent.spi.reliability.RuntimeEvidenceType
import cc.noharry.agent.spi.reliability.RuntimeHandoff
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.spi.reliability.RuntimeRunEnvelope
import cc.noharry.agent.spi.reliability.RuntimeRunSnapshot
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.agent.spi.reliability.RuntimeTraceEvent
import cc.noharry.agent.spi.reliability.RuntimeWorkpad
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The reliability store on the log (`docs/design/log-as-source-detail.md` 3.3, P7), which replaces 0.5's tree of run
 * files. The runtime's memory serves a run while it holds it; what is saved here is what a reader needs once it no longer
 * does (after a restart, or once the run left the memory's 64): a run's status is its span's `run.status` ([saveRun],
 * when it changed), its result is carried by its `run.finished` ([saveResult]), and of its diagnostics only what the
 * public diagnostics and the app server read back are `diag` records of its span ([saveHandoff], the evidence a handoff,
 * a blocker or an MCP debug call names, and the trace events with details), at most [TurnLog.MAX_DIAGNOSTICS] a span.
 * The rest is derived from the span's records when read (its creation, status changes and result evidence) or kept in
 * memory only (its workpad, open confusion, and the evidence and trace of its workpad's updates). A run with no span
 * being written (an engine's own run before its span opens) saves only to the runtime's memory. Deleting a thread
 * deletes its log, and with it all of this.
 */
internal class LogBackedReliabilityStorage(private val spans: RunSpans) : ReliabilityStorage {
    private val lateDiagnosticWriter = AtomicReference<((String?, String, DiagKind, JsonObject) -> Boolean)?>(null)
    private val runSessions = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > MAX_RUN_SESSIONS
    }

    fun bindLateDiagnosticWriter(writer: ((String?, String, DiagKind, JsonObject) -> Boolean)?) {
        lateDiagnosticWriter.set(writer)
    }

    fun rememberSession(runId: String, sessionId: String) {
        if (sessionId.isBlank()) return
        synchronized(runSessions) { runSessions[runId] = sessionId }
    }

    override fun deleteSession(sessionId: String, knownRunIds: Set<String>): Set<String> {
        spans.forget(sessionId)
        synchronized(runSessions) { runSessions.entries.removeAll { it.value == sessionId || it.key in knownRunIds } }
        return knownRunIds
    }

    /** A status the run's span does not show yet is its `run.status`; a run running again after it waited is `RESUMED`. */
    override fun saveRun(snapshot: RuntimeRunSnapshot, envelope: RuntimeRunEnvelope) {
        val log = spans.span(snapshot.runId) ?: return
        val shown = log.runState()?.takeIf { it.finished == null }?.let(RunRecords::status)
        runStatus(snapshot.status, shown)?.let(log::status)
    }

    override fun readSnapshot(runId: String): RuntimeRunSnapshot? = read(runId) { span, log -> log.threadId?.let { RunRecords.snapshot(span, it) } }

    override fun readEnvelope(runId: String): RuntimeRunEnvelope? = read(runId) { span, log -> log.threadId?.let { RunRecords.envelope(span, it) } }

    override fun latestSnapshot(sessionId: String, status: RuntimeRunStatus): RuntimeRunSnapshot? =
        sessionRuns(sessionId).filter { it.status == status }.maxByOrNull { it.updatedAtEpochMillis }

    override fun recentRunsForSession(sessionId: String, limit: Int): List<RuntimeRunSnapshot> =
        sessionRuns(sessionId).sortedByDescending { it.updatedAtEpochMillis }.take(limit)

    /** Kept in the runtime's memory only: no reader needs a run's workpad once the memory let the run go. */
    override fun saveWorkpad(workpad: RuntimeWorkpad) = Unit

    override fun readWorkpad(runId: String): RuntimeWorkpad? = null

    /** The run's span carries [result] in its `run.finished`. */
    override fun saveResult(result: RuntimeResult) = spans.ended(result)

    override fun readResult(runId: String): RuntimeResult? = read(runId) { span, _ -> RunRecords.result(span) }

    override fun saveHandoff(handoff: RuntimeHandoff) = diag(handoff.runId, DiagKind.HANDOFF, ReliabilityJsonCodecs.encodeHandoff(handoff))

    override fun readHandoff(runId: String): RuntimeHandoff? = read(runId) { span, log -> RunRecords.diagnostics(log, span).handoff }

    /** Kept in the runtime's memory only: a run that waits for an answer does not survive a process death (4.1). */
    override fun saveOpenConfusion(confusion: OpenConfusion) = Unit

    override fun readOpenConfusion(runId: String): OpenConfusion? = null

    /** The evidence a handoff, a blocker or an MCP debug call names; a result's comes from the result itself. */
    override fun saveEvidence(evidence: RuntimeEvidence) {
        if (evidence.type in LOGGED_EVIDENCE) diag(evidence.runId, DiagKind.EVIDENCE, ReliabilityJsonCodecs.encodeEvidence(evidence))
    }

    override fun readEvidence(evidenceId: String): RuntimeEvidence? {
        val runId = EvidenceIds.run(evidenceId) ?: return null
        return read(runId) { span, log -> RunRecords.diagnostics(log, span).evidence.lastOrNull { it.evidenceId == evidenceId } }
    }

    /** A trace event with details (an observation); the others come from the span's records or from logged evidence. */
    override fun appendTrace(event: RuntimeTraceEvent) {
        if (event.evidenceId == null && event.eventName !in DERIVED_TRACE) diag(event.runId, DiagKind.TRACE, ReliabilityJsonCodecs.encodeTrace(event))
    }

    override fun readTrace(runId: String): List<RuntimeTraceEvent> = read(runId) { span, log ->
        val base = RunRecords.diagnostics(log, span).trace
        if (span.open || span.to >= log.lastSeq) base else base + readLateTraces(log, span)
    }.orEmpty()

    /** Run [runId] is in [log]: what it saved is read from there. */
    fun locate(runId: String, log: ThreadLog) = spans.locate(runId, log)

    private fun diag(runId: String, kind: DiagKind, body: String) {
        val json = Json.parseToJsonElement(body) as JsonObject
        val live = spans.span(runId)
        // The span may finish between lookup and append. Only this disposition transfers ownership.
        if (live != null && live.diagnostic(kind, json) != DiagnosticAppend.SPAN_FINISHED) return
        if (kind == DiagKind.TRACE) {
            val sessionId = live?.log?.threadId ?: spans.log(runId)?.threadId ?: synchronized(runSessions) { runSessions[runId] }
            lateDiagnosticWriter.get()?.invoke(sessionId, runId, kind, json)
        }
    }

    private fun readLateTraces(log: ThreadLog, span: SpanRun): List<RuntimeTraceEvent> {
        if (log.state is LogState.Failed || span.to < 0 || span.to >= log.lastSeq) return emptyList()
        val late = ArrayList<RuntimeTraceEvent>()
        try {
            log.records(span.to + 1, log.lastSeq).use { cursor ->
                while (true) {
                    val record = cursor.next() ?: break
                    if (record.span != span.span || record.recordType != RecordType.DIAG) continue
                    decodeLateTrace(record, log)?.let(late::add)
                }
            }
        } catch (_: LogFailedException) {
            // Keep already-read span diagnostics if reading late records fails.
        }
        return late
    }

    private fun decodeLateTrace(record: cc.noharry.agent.runtime.log.LogRecord, log: ThreadLog): RuntimeTraceEvent? = try {
        val diag = DiagRecord.decode(record, log.blobSource)
        if (diag.kind == DiagKind.TRACE) ReliabilityJsonCodecs.decodeTrace(diag.body.toString()) else null
    } catch (e: RuntimeException) {
        if (!record.ignorable) throw e
        null
    }

    /**
     * [block] on run [runId] and its log: a run being written through its span (which reads nothing once the span
     * failed), else in the log this runtime knows holds it, else in the log of a session it ran in that holds it.
     */
    private fun <T> read(runId: String, block: (SpanRun, ThreadLog) -> T?): T? {
        spans.span(runId)?.let { live -> return live.runState()?.let { block(it, live.log) } }
        val log = spans.log(runId) ?: spans.sessionLogs().firstOrNull { RunRecords.holds(it, runId) }?.also { spans.locate(runId, it) } ?: return null
        val span = RunRecords.span(log, runId) ?: return null
        return block(span, log)
    }

    /** The session's runs P7 keeps, each then readable by its id: a later runtime knows the log they are in. */
    private fun sessionRuns(sessionId: String): List<RuntimeRunSnapshot> {
        val log = spans.sessionLog(sessionId) ?: return emptyList()
        return RunRecords.recent(log).mapNotNull { span ->
            spans.locate(span.span, log)
            RunRecords.snapshot(span, sessionId)
        }
    }

    private companion object {
        /** The evidence a reader names by id once the runtime's memory let its run go. */
        val LOGGED_EVIDENCE = setOf(RuntimeEvidenceType.HANDOFF_WRITTEN, RuntimeEvidenceType.BLOCKER_RECORDED, RuntimeEvidenceType.MCP_DEBUG_CALL)

        /** Trace events read back from the span's own records. */
        val DERIVED_TRACE = setOf("RUN_CREATED", "RUN_STATUS_CHANGED")

        const val MAX_RUN_SESSIONS = 256
    }
}
