package cc.noharry.agent.runtime.reliability

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.RuntimeLogs
import cc.noharry.agent.runtime.log.SpanRef
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.create
import cc.noharry.agent.runtime.log.store.MemoryLogStorage
import cc.noharry.agent.spi.reliability.RuntimeRunStatus

/**
 * The runs' reliability store as a runtime has it (P7, `docs/design/log-as-source-detail.md` 3.3): a store of logs in
 * memory folding P1 and P7, the spans of the runs a test starts ([start]), and a [LogBackedReliabilityStorage] over them.
 * [reopened] reads the same logs as a later process would, finding each run through its thread's log.
 */
internal class RunLogFixture : AutoCloseable {
    val logs: RuntimeLogs = RuntimeLogs.open(null, MemoryLogStorage.Factory())
    val spans = RunSpans()
    val storage = LogBackedReliabilityStorage(spans)
    private val started = LinkedHashMap<String, TurnLog>()

    /** Session [sessionId]'s log, made when it has none. */
    fun log(sessionId: String): ThreadLog = logs.logs.open(sessionId) ?: logs.logs.create(
        sessionId,
        ThreadCreatedRecord(sessionId, 0L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
    )

    /** Opens run [runId]'s span (`run.started`) in session [sessionId]'s log; the run writes it from now on. */
    fun start(runId: String, sessionId: String, turnId: String = runId): TurnLog {
        val span = TurnLog(log(sessionId), SpanRef(runId, turnId))
        span.append(RunStartedRecord(RunKind.MODEL, attempt = 1, approvalPolicy = ApprovalPolicy.ASK, ledgerSalt = span.ledgerSalt))
        spans.attach(runId, span)
        started[runId] = span
        return span
    }

    /** Ends run [runId]'s span (`run.finished`) with the result saved for it, as a thread's turn ends it. */
    fun finish(runId: String) {
        val span = checkNotNull(started[runId]) { "Run $runId was not started here." }
        val result = span.result
        val status = when (result?.status) {
            RuntimeRunStatus.COMPLETED -> TurnStatus.COMPLETED
            RuntimeRunStatus.FAILED -> TurnStatus.FAILED
            else -> TurnStatus.INTERRUPTED
        }
        val error = result?.errorCode?.let { TurnError(it, result.response, result.recoverable) }
        span.close(status, result?.response.orEmpty().takeIf { status == TurnStatus.COMPLETED }.orEmpty(), error)
        spans.detach(runId, span)
    }

    /**
     * A store reading these logs as a later runtime does: it knows no run but those it is told of, as a thread's
     * diagnostics tell the engine where a turn's execution is ([located]), and the runs of a session it runs in again,
     * which it lists from that session's log ([runningIn]: a run of its own there is being written).
     */
    fun reopened(located: Collection<String> = emptyList(), runningIn: String? = null): LogBackedReliabilityStorage {
        val later = RunSpans()
        located.forEach { runId -> later.locate(runId, checkNotNull(started[runId]) { "Run $runId was not started here." }.log) }
        runningIn?.let { session ->
            val current = TurnLog(log(session), SpanRef("later-$session", "later-$session"))
            current.append(RunStartedRecord(RunKind.MODEL, attempt = 1, approvalPolicy = ApprovalPolicy.ASK, ledgerSalt = current.ledgerSalt))
            later.attach(current.span.span, current)
        }
        return LogBackedReliabilityStorage(later)
    }

    override fun close() = logs.close()
}
