package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.create
import cc.noharry.agent.runtime.log.store.MemoryLogStorage
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import java.util.concurrent.ConcurrentHashMap
import cc.noharry.agent.runtime.log.records.InputPart as LoggedPart

/**
 * The spans of the runs an engine makes outside any thread (its own `run`, which only the runtime's tests reach;
 * `docs/design/log-as-source-detail.md` section 12, L8). Every run's requests are built from a log (2.4), so each such
 * run writes a span of a log of its session, as a thread's turn does, in a store of the engine's own in memory: the
 * runs of one session share that log's history, and nothing of it outlives the engine.
 */
internal class DetachedSpans(private val clock: () -> Long) : AutoCloseable {
    private val lock = Any()
    private var store: RuntimeLogs? = null
    private val spans = ConcurrentHashMap<String, TurnLog>()

    /**
     * Opens run [runId]'s span with `run.started` and its input (`user.message`), in the log of [threadId], its session's
     * unless given.
     */
    fun open(request: AgentRequest, runId: String, threadId: String = request.sessionId): TurnLog {
        val logs = synchronized(lock) { store ?: RuntimeLogs.open(null, MemoryLogStorage.Factory()).also { store = it } }.logs
        val log = logs.open(threadId) ?: logs.create(threadId, created(threadId))
        // A span an earlier run of the session left open (it waited for approval and was then dropped) ends first.
        log.openSpan?.let { stale -> log.append(interrupted(), stale) }
        val span = TurnLog(log, SpanRef(runId, request.requestId.takeIf { it.isNotEmpty() }))
        span.append(
            RunStartedRecord(
                kind = RunKind.MODEL, attempt = 1, model = request.modelRef, scene = request.scene, workspace = request.workspaceId,
                approvalPolicy = request.approvalPolicy, ledgerSalt = span.ledgerSalt,
                zoneOffsetMin = LocalDays.offsetMinutes(log.store.clock()),
            ),
        )
        span.userMessage(UserMessageRecord(text = request.input, parts = request.inputImages.map { LoggedPart.Image(span.putImage(it)) }))
        spans[runId] = span
        return span
    }

    /**
     * Run [runId] took [status]: when it ended, or waits for an answer nothing outside a thread can give, [log], its
     * span, ends with `run.finished`. False when [log] is not such a span or the run goes on.
     */
    /** Whether [log] is run [runId]'s span here. */
    fun owns(runId: String, log: TurnLog): Boolean = spans[runId] === log

    fun ends(runId: String, status: RuntimeRunStatus, log: TurnLog): Boolean {
        if (spans[runId] !== log) return false
        val ended = when (status) {
            RuntimeRunStatus.COMPLETED -> TurnStatus.COMPLETED
            RuntimeRunStatus.FAILED -> TurnStatus.FAILED
            RuntimeRunStatus.CANCELLED -> TurnStatus.INTERRUPTED
            RuntimeRunStatus.WAITING_USER_INPUT -> TurnStatus.WAITING_FOR_ANSWER
            else -> return false
        }
        val result = log.result
        val error = result?.errorCode?.takeIf { ended == TurnStatus.FAILED || ended == TurnStatus.INTERRUPTED }
            ?.let { TurnError(it, result.response, result.recoverable) }
        log.close(ended, result?.response?.takeIf { ended == TurnStatus.COMPLETED }.orEmpty(), error)
        spans.remove(runId, log)
        return true
    }

    override fun close() {
        spans.clear()
        synchronized(lock) { store?.close().also { store = null } }
    }

    private fun created(sessionId: String) = ThreadCreatedRecord(
        id = sessionId,
        createdAt = clock(),
        origin = ThreadOrigin.USER,
        options = ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK),
    )

    private fun interrupted() = RunFinishedRecord(
        status = TurnStatus.INTERRUPTED,
        finalResponse = "",
        error = TurnError("INTERRUPTED", "The run ended before its end was logged.", recoverable = true),
        rounds = 0,
        toolCalls = 0,
        usage = LoggedUsage(),
        recovered = true,
    )
}
