@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.FactInput
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.SideUsage
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnErrorCodes
import cc.noharry.agent.TurnResult
import cc.noharry.agent.UsageBucket
import cc.noharry.agent.runtime.log.LocalDays
import cc.noharry.agent.runtime.log.HistoryTrim
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.SpanRef
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.ToolCallElement
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.log.projections.FactKey
import cc.noharry.agent.runtime.log.projections.FactsProjection
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.plus
import cc.noharry.agent.runtime.log.Facts
import cc.noharry.agent.runtime.log.HostProjections
import cc.noharry.agent.runtime.log.records.FactAbout
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RefField
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.UsageAbout
import cc.noharry.agent.runtime.log.records.UsageRecordedRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionAttachmentRef
import java.util.UUID
import kotlin.concurrent.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * The thread API's extension members (`docs/design/log-as-source-detail.md` 5.4, 6.1, 6.3): turns a host recorded, facts,
 * side calls' usage, blobs and a host's projections, on a thread's log. While a turn of the thread runs, what a host
 * appends goes in its span, through its [TurnLog] (in seq order with the turn's records, which its events hear; a span
 * whose log failed is not touched, so a log is never loaded again under the turn still ending); otherwise outside any
 * span. What a tool's own code appends names its call ([ToolCallElement]). A failure to write is
 * [IllegalStateException], its message starting with the log's code.
 */
internal class ThreadLogAccess(
    private val runtime: DefaultThreadRuntime,
) {
    /** Appends [fact] to [thread]'s log; its seq, the first fact's for a key the log has. */
    suspend fun appendFact(thread: DefaultAgentThread, fact: FactInput): Long = writing(thread) {
        val call = currentCoroutineContext()[ToolCallElement]
        val own = call?.takeIf { it.logs === runtime.logs.logs && it.threadId == thread.id }
        val about = call?.let { if (own != null) FactAbout(it.threadId, it.callId) else FactAbout(it.threadId, it.callId, it.turn, it.span) }
        val payload = Facts.record(fact, about)
        val key = fact.key?.let { FactKey(fact.namespace, fact.kind, Facts.storedKey(runtime.logs.logs, it)) }
        val existing = { log: ThreadLog -> key?.let { k -> log.read(FactsProjection) { state -> state.seqOf(k) } } }
        val (log, seq) = withContext(Dispatchers.IO) {
            if (!fact.durable) {
                runtime.logs.logs.writer.withSpace(payload.body.toString().length) {
                    append(thread, payload, listOfNotNull(own?.startedSeq?.takeIf { it >= 0 }), existing)
                }
            } else {
                append(thread, payload, listOfNotNull(own?.startedSeq?.takeIf { it >= 0 }), existing)
            }
        }
        if (fact.durable) logged { log.flush(seq) }
        seq
    }

    /**
     * Keeps [usage] in [thread]'s log, committed when this returns: in the span of the turn [turnId] (the running call's
     * turn, from inside a tool call, when null) while that turn runs, else outside any span, naming the turn.
     */
    suspend fun recordUsage(thread: DefaultAgentThread, usage: SideUsage, turnId: String?): Long = writing(thread) {
        val call = currentCoroutineContext()[ToolCallElement]?.takeIf { it.logs === runtime.logs.logs && it.threadId == thread.id }
        val turn = turnId ?: call?.turn
        // Bind before dispatch: if this turn ends meanwhile, the usage stays outside its successor's span.
        val span = activeTurn(thread)?.takeIf { turn != null && it.id == turn }?.log
        val payload = Facts.usage(usage, turn?.let { UsageAbout(turn = it) }, runtime.logs.logs.clock())
        val (log, seq, inSpan) = withContext(Dispatchers.IO) {
            val seq = span?.let { logged { it.appendHost(payload, emptyList()) { null } } }
            if (seq != null) Triple(span.log, seq, true)
            else appendOutside(thread, payload).let { (log, outside) -> Triple(log, outside, false) }
        }
        logged { log.flush(seq) }
        if (!inSpan) withContext(Dispatchers.IO) { runCatching { runtime.logs.index.refresh(log) } }
        seq
    }

    /** Keeps [bytes] in [thread]'s blobs; the reference names them. */
    suspend fun putBlob(thread: DefaultAgentThread, bytes: ByteArray, mediaType: String): SessionAttachmentRef = writing(thread) {
        withContext(Dispatchers.IO) {
            val (sha, size) = logged { writable(thread).putStored(bytes, mediaType) }
            SessionAttachmentRef(sha, mediaType, size.toLong())
        }
    }

    /** The blob [sha256] of [thread]'s log; null when it holds none. */
    suspend fun readBlob(thread: DefaultAgentThread, sha256: String): ByteArray? = writing(thread) {
        val bytes = withContext(Dispatchers.IO) { logged { readable(thread)?.readBlob(sha256) } }
        thread.checkHandle()
        bytes
    }

    /**
     * [projection]'s state over [thread]'s log; its initial state for a thread with no log.
     * Runs outside [writing] (`enterLog`/`turnsWriting`) so a slow or permanently blocked plugin callback
     * (`apply`/`encode`) never delays or blocks [DefaultThreadRuntime.closeAndJoin] (R2 / C5).
     */
    suspend fun <S : Any> read(thread: DefaultAgentThread, projection: LogProjection<S>): S {
        runtime.checkOpen()
        thread.checkHandle()
        val registered = HostProjections.registered(runtime.logs.logs, projection, thread.id)
        val result = withContext(Dispatchers.IO) {
            val log = logged { readable(thread) }
            thread.checkHandle()
            if (log == null) return@withContext projection.initial()
            logged { log.read(registered) { state -> registered.stateOf(state) } }
        }
        thread.checkHandle()
        return result
    }

    /** Usage per local day and model across the store's logs (P6's rows). */
    suspend fun usage(): List<UsageBucket> {
        runtime.checkOpen()
        return withContext(Dispatchers.IO) {
            logged { runtime.logs.usage.days() }.map { day ->
                UsageBucket(day.day, day.model, day.tally.requests.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), day.tally.usage.toUsage())
            }
        }
    }

    /**
     * Records [turn] as a turn of [thread] (5.4): behind a running turn, its own span written whole under the log's lock
     * (`run.started{RECORDED}`, `user.message`, the `EXTERNAL` message, `usage.recorded`, `run.finished`) and committed
     * (F8); a turn its id names that ended before is returned as it ended.
     */
    suspend fun record(thread: DefaultAgentThread, turn: RecordedTurn): TurnResult {
        runtime.checkOpen()
        checkGenerationFence(thread, turn.expectedGeneration)
        return writing(thread, turn.expectedGeneration) {
            checkNotFromItsOwnTurn(thread)
            val turnId = turn.turnId ?: UUID.randomUUID().toString()
            val admitted = checkNotNull(runtime.admission.enter(
                owner = runtime,
                threadId = thread.id,
                generation = thread.handleGeneration,
                turnId = turnId,
                expectedGeneration = turn.expectedGeneration,
            ))
            val ticket = when (admitted) {
                is ThreadAdmissionResult.Granted -> admitted.ticket
                is ThreadAdmissionResult.Rejected -> throw IllegalStateException("${admitted.code}: ${admitted.message}")
            }
            try {
                checkGenerationFence(thread, turn.expectedGeneration)
                withContext(Dispatchers.IO) {
                    finished(thread, turnId) ?: recordAdmitted(thread, turn, turnId)
                }
            } finally {
                runtime.admission.release(ticket)
            }
        }
    }

    private fun checkGenerationFence(thread: DefaultAgentThread, expectedGeneration: Long?) {
        val status = synchronized(runtime.coordination.lock) {
            val slot = runtime.coordination.slot(thread.id)
            when {
                expectedGeneration != null && (slot.deleting || slot.generation != expectedGeneration || thread.handleGeneration != expectedGeneration) ->
                    TurnErrorCodes.GENERATION_MISMATCH
                slot.deleting || slot.generation != thread.handleGeneration ->
                    TurnErrorCodes.THREAD_DELETED
                else -> null
            }
        }
        when (status) {
            TurnErrorCodes.GENERATION_MISMATCH -> throw IllegalStateException(
                "${TurnErrorCodes.GENERATION_MISMATCH}: thread ${thread.id} generation does not match expected $expectedGeneration.",
            )
            TurnErrorCodes.THREAD_DELETED -> throw IllegalStateException("Thread was deleted")
        }
    }

    private suspend fun recordAdmitted(thread: DefaultAgentThread, turn: RecordedTurn, turnId: String): TurnResult {
        val log = logged { runtime.threadLog(thread.id, thread.currentDefaults) }
        val last = logged { RecordedSpans.write(log, turn, turnId, thread.currentDefaults, runtime.reads.attempts(log, turnId) + 1, runtime.historyLimit) }
        logged { log.flush(last) }
        runCatching { runtime.logs.index.refresh(log) }
        return checkNotNull(logged { runtime.reads.finished(log, turnId) }) { "The recorded turn $turnId did not end." }
    }

    private suspend fun finished(thread: DefaultAgentThread, turnId: String): TurnResult? =
        withContext(Dispatchers.IO) { logged { runtime.threadLogOrNull(thread.id)?.let { runtime.reads.finished(it, turnId) } } }

    /** A turn recorded from inside the thread's own running turn would wait for that turn, which waits for it. */
    private suspend fun checkNotFromItsOwnTurn(thread: DefaultAgentThread) {
        val context = currentCoroutineContext()
        val owns = context[ThreadExecutionContext]?.ownsActiveTurn(runtime.coordination, thread.id) == true
        val call = context[ToolCallElement]
        check(!owns && (call == null || call.logs !== runtime.logs.logs || call.threadId != thread.id)) {
            "THREAD_BUSY: a turn cannot be recorded from its own thread's running turn."
        }
    }

    /**
     * Appends [payload] in the running turn's span when there is one, else outside any span; [existing] (under the log's
     * lock) gives the seq of a record that makes the append needless. The log and the seq.
     */
    private fun append(thread: DefaultAgentThread, payload: RecordPayload, cause: List<Long>, existing: (ThreadLog) -> Long?): Pair<ThreadLog, Long> {
        val span = activeTurn(thread)?.log
        if (span != null) {
            val seq = logged { span.appendHost(payload, cause) { existing(span.log) } }
            if (seq != null) return span.log to seq
        }
        val log = logged { span?.log ?: runtime.threadLog(thread.id, thread.currentDefaults) }
        return log to logged { log.lock.withLock { existing(log) ?: log.append(payload, cause = cause).seq } }
    }

    private fun appendOutside(thread: DefaultAgentThread, payload: RecordPayload): Pair<ThreadLog, Long> {
        val log = writable(thread)
        return log to logged { log.append(payload).seq }
    }

    /** The thread's log to write: the running turn's, unless its span failed (then its failure), else the thread's. */
    private fun writable(thread: DefaultAgentThread): ThreadLog = logged {
        activeTurn(thread)?.log?.let { span -> span.check(); span.log } ?: runtime.threadLog(thread.id, thread.currentDefaults)
    }

    /** The thread's log to read: as [writable], or null when the thread has none (its 0.5 data did not import). */
    private fun readable(thread: DefaultAgentThread): ThreadLog? =
        activeTurn(thread)?.log?.let { span -> span.check(); span.log } ?: runtime.threadLogOrNull(thread.id)

    private fun activeTurn(thread: DefaultAgentThread): ActiveThreadTurn? =
        runtime.coordination.slot(thread.id).active?.takeIf { it.generation == thread.handleGeneration }

    /** [block] for [thread] as a writer of its log: the runtime's storage stays open until it ends. */
    private suspend fun <T> writing(
        thread: DefaultAgentThread,
        expectedGeneration: Long? = null,
        block: suspend () -> T,
    ): T {
        runtime.checkOpen()
        if (expectedGeneration != null) checkGenerationFence(thread, expectedGeneration) else thread.checkHandle()
        runtime.enterLog(thread.id)
        try {
            return block()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runtime.leaveLog(thread.id) }
        }
    }
}

/** [block] on a log; its [LogFailedException] as the [IllegalStateException] the API documents, code first. */
internal inline fun <T> logged(block: () -> T): T = try {
    block()
} catch (failure: LogFailedException) {
    throw IllegalStateException("${failure.code}: the log could not be written or read. ${failure.message}", failure)
}
