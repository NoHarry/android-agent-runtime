@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.LoopBudgetSnapshot
import cc.noharry.agent.kernel.core.tools.DynamicToolSet
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.kernel.core.tools.ToolActivationRecord
import cc.noharry.agent.kernel.core.tools.cancelledToolResult
import cc.noharry.agent.kernel.core.trace.PreparationTimings
import cc.noharry.agent.runtime.ACTING_SUBAGENT_TOOL_NAMES
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.HistoryState
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.SpanRun
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.reliability.RunRecords
import cc.noharry.agent.runtime.log.records.ActivatedTool
import cc.noharry.agent.runtime.log.records.ApprovalAskedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecidedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecision
import cc.noharry.agent.runtime.log.records.CompletionJson
import cc.noharry.agent.runtime.log.records.DiagKind
import cc.noharry.agent.runtime.log.records.DecidedBy
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.FileJson
import cc.noharry.agent.runtime.log.records.NetworkJson
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.InputConsumedRecord
import cc.noharry.agent.runtime.log.records.InputDroppedRecord
import cc.noharry.agent.runtime.log.records.InputReceivedRecord
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.records.QuestionAskedRecord
import cc.noharry.agent.runtime.log.records.QuestionClosedBy
import cc.noharry.agent.runtime.log.records.QuestionClosedRecord
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RefField
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.RoundCorrection
import cc.noharry.agent.runtime.log.records.RoundOutcomeKind
import cc.noharry.agent.runtime.log.records.RoundOutcomeRecord
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.RunStatus
import cc.noharry.agent.runtime.log.records.RunStatusRecord
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.ToolsActivationRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.putImage
import cc.noharry.agent.runtime.reliability.ReliabilityJsonCodecs
import cc.noharry.agent.spi.RuntimeActionOutcome
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Hears a span's records as they are appended, in seq order, and the text of its open blocks as it streams, which is
 * not logged ([TurnLog.live]): what a running turn's events are made of (`docs/design/log-as-source-detail.md` 3.3, P4).
 * Called on the appending thread, under the span's append lock: it must not block.
 */
internal interface LiveSink {
    fun record(record: LogRecord)

    /** [text] streamed into the open block that will be the item [itemId]: thinking when [reasoning], else text. */
    fun delta(itemId: String, reasoning: Boolean, text: String, attemptId: String? = null)

    /** Provisional streamed items of a failed [attemptId] are discarded before a retry or fallback attempt starts. */
    fun invalidateAttempt(attemptId: String, itemIds: List<String>, reason: String) {}
}

/**
 * One turn's span of its thread's log, as the loop writes it (`docs/design/log-as-source-detail.md` 2.3, section 12 L5
 * and L6): the records of the span, the messages that enter the model's history with the references that keep them
 * small and the edits that change it, the tools as they pass their gate and return, approvals, steering and questions,
 * and what `run.finished` closes it with. The loop keeps no history of its own: what it sends and what it reads of its
 * history come from P1 ([history]).
 *
 * A record that does not reach the log fails the span: the [LogFailedException] is kept, and every later append and
 * flush throws it again, so the turn stops at its next flush point (1.7) and appends nothing more. Writers that cannot
 * stop the work themselves (the tool hooks, the status listener, the steering queue) record the failure and leave the
 * throw to that point.
 */
internal class TurnLog(
    val log: ThreadLog,
    val span: SpanRef,
) {
    private val lock = Any()

    /** Held while a record is appended and handed to [live], so the sink hears the span's records in seq order. */
    private val appendLock = Any()

    @Volatile
    var failure: LogFailedException? = null
        private set

    /** Hears the span's records and its blocks' streamed text: the running turn's events, when a thread listens. */
    @Volatile
    var live: LiveSink? = null

    /** The text a steering input was shown as (`SteerOptions.shown`), by its request id. */
    @Volatile
    var steeringShown: (String) -> String? = { null }

    /** The tools of the round being sent, to tell a backend tool that only reads. */
    @Volatile
    var toolSet: DynamicToolSet? = null

    /** The latest response's assembler, whose calls and reasoning a round's messages refer to. */
    @Volatile
    var response: BlockAssembler? = null

    /** The run's budget as its loop last counted it, for `run.finished` ([finish]). */
    @Volatile
    var budget: LoopBudgetSnapshot? = null

    /** The run's result as the runtime ended it (completion, evidence), for `run.finished` ([finish]). */
    @Volatile
    var result: RuntimeResult? = null

    /** Whether `run.finished` is appended: the writers that keep quiet stop. */
    @Volatile
    private var finished = false

    /** Owned by the loop until F2. A retry, resume or later tool cannot contribute another sample. */
    private val activePreparation = AtomicReference<PreparationTimings?>()
    var preparation: PreparationTimings?
        get() = activePreparation.get()
        set(value) = activePreparation.set(value)

    fun finishPreparation(reachedRequest: Boolean) {
        val sample = activePreparation.getAndSet(null) ?: return
        diagnostic(DiagKind.TIMING, JsonObject(sample.finish(reachedRequest).mapValues { JsonPrimitive(it.value) }))
    }

    /** The display-only loop notices this span logged ([loopNotice]). */
    private val loopNotices = java.util.concurrent.atomic.AtomicInteger()

    /** The salt of the run's obligation ids (`run.started.ledgerSalt`): the ledger of every loop of the run takes it. */
    val ledgerSalt: String = UUID.randomUUID().toString()

    private var started = false
    @Volatile
    internal var inputLogged = false
        private set
    private var userMessage: Pair<Long, String>? = null
    private var rounds = 0
    private var toolCalls = 0
    private var usage = LoggedUsage()
    private val callArguments = HashMap<String, String>()
    private val callSeqs = HashMap<String, Long>()
    private val responseCalls = HashMap<Long, MutableList<String>>()
    private val results = HashMap<String, Pair<Long, String>>()
    private val startedAt = HashMap<String, Long>()
    private val startedSeqs = HashMap<String, Long>()
    private val pendingStarts = HashMap<String, ToolStartedRecord>()
    private val blockStarts = HashMap<Pair<Long, Int>, Long>()
    private val approvals = HashMap<String, ApprovalSource>()
    private val placeholders = HashMap<String, Long>()
    private val inputs = HashMap<String, Long>()
    private val questions = HashMap<String, Long>()
    private val networks = HashMap<String, NetworkJson>()
    private var lastTurnRequest = -1L

    val blobs get() = log.blobSource

    /** Appends [payload] to the span; throws the span's failure, or the one this append meets. */
    fun append(payload: RecordPayload, cause: List<Long> = emptyList()): LogRecord {
        failure?.let { throw it }
        val record = try {
            synchronized(appendLock) {
                val kept = if (payload is cc.noharry.agent.runtime.log.records.ModelBlockRecord) {
                    payload.copy(startedAfter = blockStarts.remove(payload.request to payload.index) ?: payload.startedAfter)
                } else payload
                log.append(kept, span, cause).also { live?.record(it) }
            }
        } catch (failed: LogFailedException) {
            failure = failed
            throw failed
        }
        noted(payload, record)
        return record
    }

    /**
     * [text] streamed into the block at [index] of the response to the request at [request] (its item's id is
     * `"<request>.<index + 1>"`); passed to [live] without being logged: the block is logged when it closes.
     */
    fun delta(request: Long, index: Int, kind: BlockKind, text: String, attemptId: String? = null) {
        if (text.isEmpty() || kind == BlockKind.SEARCH) return
        synchronized(appendLock) {
            blockStarts.putIfAbsent(request to index, log.lastSeq)
            live?.delta("$request.${index + 1}", kind == BlockKind.REASONING, text, attemptId)
        }
    }

    /** Discards provisional streamed items of a failed attempt before retrying or switching fallback model. */
    fun invalidateAttempt(attemptId: String, itemIds: List<String>, reason: String) {
        if (itemIds.isEmpty()) return
        synchronized(appendLock) {
            live?.invalidateAttempt(attemptId, itemIds, reason)
        }
    }

    /** What call [callId] reached on the network, which its `tool.result` carries. */
    fun network(callId: String, domain: String, decision: String, status: Int?, truncated: Boolean) {
        synchronized(lock) { networks[callId] = NetworkJson(domain, decision, status, truncated) }
    }

    /** Waits until every record of the span so far is committed; the milliseconds it waited. */
    suspend fun flush(): Long {
        failure?.let { throw it }
        val started = System.nanoTime()
        try {
            log.flush()
        } catch (failed: LogFailedException) {
            failure = failed
            throw failed
        }
        return (System.nanoTime() - started) / NANOS_PER_MILLI
    }

    /** Throws the span's failure, if a writer met one. */
    fun check() {
        failure?.let { throw it }
    }

    /** Whether the span opened (`run.started`) and no write of it failed since: its end will be logged. */
    fun spanOpen(): Boolean = failure == null && synchronized(lock) { started }

    /**
     * Runs [write], keeping a failure for the next flush point instead of throwing it here. Nothing is written once the
     * span finished: what its run's stores say after its end (a steering queue closing again) is not the span's.
     */
    fun quietly(write: () -> Unit) {
        if (failure != null || finished) return
        try {
            write()
        } catch (_: LogFailedException) {
            // Kept in [failure]; the next flush point stops the turn.
        }
    }

    /** Reads P1's state under the log's lock. */
    fun <R> history(block: (HistoryState) -> R): R {
        failure?.let { throw it }
        return try {
            log.read(HistoryProjection, block)
        } catch (failed: LogFailedException) {
            failure = failed
            throw failed
        }
    }

    /** The turn's input (`user.message`); the first message refers to its text. */
    fun userMessage(record: UserMessageRecord): LogRecord = append(record).also { userMessage = it.seq to record.text }

    /**
     * Atomically opens the span (`run.started`), records the user's input (`user.message`), closes any pending
     * blocking question, removes dead 0-request prior attempts of the same turn (if retrying after a pre-request
     * crash), applies [HistoryTrim], and appends `message(INPUT)` in a single writer group transaction (C1 / F10).
     */
    fun startSpan(
        start: RunStartedRecord,
        input: UserMessageRecord,
        inputMessage: LoggedMessage,
        pendingQuestion: Boolean,
        answersQuestion: Boolean,
        deadAttemptSpans: Set<String>,
        historyLimit: Int,
    ): LogRecord {
        failure?.let { throw it }
        return try {
            synchronized(appendLock) {
                val payloads = ArrayList<RecordPayload>()
                val records = log.appendGroupLocked { baseSeq, current ->
                    payloads.clear()
                    val entries = ArrayList<GroupEntry>()
                    fun addEntry(payload: RecordPayload) {
                        payloads += payload
                        entries += GroupEntry(payload.type, cc.noharry.agent.runtime.log.records.RecordCodecs.encode(payload), span)
                    }
                    val userMsgSeq = baseSeq + 2L
                    addEntry(start)
                    addEntry(input)
                    addInputEdits(current, pendingQuestion, answersQuestion, userMsgSeq, deadAttemptSpans, historyLimit, ::addEntry)
                    val referenced = inputMessage.referring(RefField.CONTENT, userMsgSeq, input.text)
                    addEntry(MessageRecord(MessageOrigin.INPUT, referenced))
                    entries
                }
                records.forEachIndexed { idx, record ->
                    noted(payloads[idx], record)
                    live?.record(record)
                }
                val userMsgRecord = records[1]
                userMessage = userMsgRecord.seq to input.text
                inputLogged = true
                userMsgRecord
            }
        } catch (failed: LogFailedException) {
            failure = failed
            throw failed
        }
    }

    private fun addInputEdits(
        current: ProjectionHost,
        pendingQuestion: Boolean,
        answersQuestion: Boolean,
        userMsgSeq: Long,
        deadAttemptSpans: Set<String>,
        historyLimit: Int,
        addEntry: (RecordPayload) -> Unit,
    ) {
        if (pendingQuestion) {
            val asked = if (current.folder.projections.any { it.id == ThreadProjection.id }) {
                current.folder.state(ThreadProjection).pending?.seq
            } else null
            if (asked != null) {
                addEntry(
                    QuestionClosedRecord(
                        asked,
                        if (answersQuestion) QuestionClosedBy.ANSWER else QuestionClosedBy.CANCELLED,
                        userMsgSeq.takeIf { answersQuestion },
                    ),
                )
            }
        }
        if (current.folder.projections.any { it.id == HistoryProjection.id }) {
            val historyState = current.folder.state(HistoryProjection)
            val removedIds = HashSet<NodeId>()
            if (deadAttemptSpans.isNotEmpty()) {
                val surface = historyState.nodes
                for (deadSpan in deadAttemptSpans) {
                    val deadNodes = surface.filter { it.span == deadSpan }
                    if (deadNodes.isNotEmpty()) {
                        val ids = deadNodes.mapTo(HashSet()) { it.id }
                        val first = surface.indexOfFirst { it.id == deadNodes.first().id }
                        val last = surface.indexOfFirst { it.id == deadNodes.last().id }
                        val except = surface.subList(first, last + 1).filter { it.id !in ids }.map { it.id }
                        addEntry(HistoryEditRecord(EditOp.REPLACE, deadNodes.first().id, deadNodes.last().id, reason = EditReason.CLOSER, except = except))
                        removedIds += ids
                    }
                }
            }
            val remainingNodes = if (removedIds.isEmpty()) historyState.nodes else historyState.nodes.filterNot { it.id in removedIds }
            val remainingRuns = if (removedIds.isEmpty()) historyState.runs() else historyState.runs().mapNotNull { run ->
                val kept = run.nodes.filterNot { it.id in removedIds }
                if (kept.isEmpty()) null else run.copy(nodes = kept)
            }
            HistoryTrim.edits(remainingNodes, remainingRuns, historyLimit).forEach(addEntry)
        }
    }

    /** Keeps the registered report input and its F10 start together even if the writer wakes between appends. */
    fun reportStart(start: RunStartedRecord, input: UserMessageRecord): LogRecord {
        failure?.let { throw it }
        return try {
            synchronized(appendLock) {
                val (opened, message) = log.appendReportStart(start, input, span)
                noted(start, opened)
                live?.record(opened)
                live?.record(message)
                userMessage = message.seq to input.text
                message
            }
        } catch (failed: LogFailedException) {
            failure = failed
            throw failed
        }
    }

    /** Stores [image] as a blob of the log, committed no later than the next record. */
    fun putImage(image: ModelImage) = try {
        failure?.let { throw it }
        log.putImage(image)
    } catch (failed: LogFailedException) {
        failure = failed
        throw failed
    }

    /**
     * [message] entering the model's history as [origin]: its text refers to the turn's input, a call's arguments and
     * reasoning to the response that made it, and a tool's result to its `tool.result`, each when equal (1.5). [cause]
     * names the records it answers (a steering message's `input.received`).
     */
    fun message(origin: MessageOrigin, message: ModelMessage, cause: List<Long> = emptyList()): LogRecord {
        val record = append(MessageRecord(origin, logged(origin, message)), cause)
        if (origin == MessageOrigin.PLACEHOLDER) message.toolCallId?.let { synchronized(lock) { placeholders[it] = record.seq } }
        return record
    }

    /** [message] as a `message` record holds it, with the references [message] describes. */
    private fun logged(origin: MessageOrigin, message: ModelMessage): LoggedMessage {
        var logged = LoggedMessage.of(message, ::putImage)
        if (origin == MessageOrigin.INPUT) userMessage?.let { (seq, text) -> logged = logged.referring(RefField.CONTENT, seq, text) }
        if (message.role == ASSISTANT && message.toolCallId != null) response?.let { logged = it.referring(logged) }
        if (message.role == TOOL && message.toolCallId != null) {
            // Taken once: the result's message refers to it, and the text is not held for the rest of the turn.
            synchronized(lock) { results.remove(message.toolCallId) }?.let { (seq, content) -> logged = logged.referring(RefField.CONTENT, seq, content) }
        }
        return logged
    }

    /** The seq of the `input.received` of steering request [requestId], when the span received it. */
    fun inputReceived(requestId: String): Long? = synchronized(lock) { inputs[requestId] }

    /**
     * The paused call [callId]'s placeholder gives way to [result] (`history.edit REPLACE`, reason `APPROVAL`; 2.3, "A
     * paused round"): the call's result once approved, its refusal otherwise. False when the span shows no placeholder of
     * it.
     */
    fun replacePlaceholder(callId: String, result: ModelMessage, origin: MessageOrigin = MessageOrigin.ROUND): Boolean {
        val placeholder = synchronized(lock) { placeholders.remove(callId) } ?: return false
        val replacement = MessageRecord(origin, logged(origin, result))
        val edit = append(HistoryEditRecord(EditOp.REPLACE, NodeId(placeholder), messages = listOf(replacement), reason = EditReason.APPROVAL))
        offloadToolResult(result, NodeId(edit.seq, 0))
        return true
    }

    /**
     * The approved call [callId], cut ([cancelled]) or failed while it ran: its placeholder gives way to what the span
     * knows of it as a cut call ([RoundSurface.result]: its result when it returned, else `TOOL_CALL_CANCELLED`, or after a
     * failure `TOOL_OUTCOME_UNKNOWN` or `TOOL_NOT_STARTED`). The message as the model will read it, or null when the span
     * shows no placeholder of it.
     */
    fun replacePlaceholderCut(callId: String, cancelled: Boolean): ModelMessage? {
        val (placeholder, call) = synchronized(lock) { placeholders[callId] to callSeqs[callId] }
        if (placeholder == null || call == null) return null
        val records = log.records(call).toList()
        val result = RoundSurface.result(records.first(), records, cancelled, blobs)
        synchronized(lock) { placeholders.remove(callId) }
        val edit = append(HistoryEditRecord(EditOp.REPLACE, NodeId(placeholder), messages = listOf(MessageRecord(MessageOrigin.CLOSER, result)), reason = EditReason.APPROVAL))
        return history { state -> state.nodes.first { it.id == NodeId(edit.seq, 0) }.toModelMessage(blobs) }
    }

    /**
     * A round cut while it streamed or ran its calls (2.3, "Settled calls"): [held], the messages of the calls it finished,
     * as `ROUND`, then [RoundSurface.closers] for the calls of its request [request] nothing settles, as `CLOSER`. The
     * messages appended, as the model will read them.
     */
    fun cutRound(held: List<ModelMessage>, request: Long): List<ModelMessage> {
        round(held)
        val records = log.records(request).toList()
        val closers = RoundSurface.closers(records.first(), records, cancelled = true, blobs)
        closers.forEach { append(it) }
        return held + history { state -> state.nodes.takeLast(closers.size).map { it.toModelMessage(blobs) } }
    }

    /** Each of [messages] as [origin]. */
    fun messages(origin: MessageOrigin, messages: List<ModelMessage>) = messages.forEach { message(origin, it) }

    /**
     * A round's messages: calls and their results as `ROUND`, and the runtime's own notes in a round (a retry's nudge, an
     * empty completion's continuation) as `CORRECTION`.
     */
    fun round(messages: List<ModelMessage>) = messages.forEach { next ->
        val origin = if (next.toolCallId != null || next.role == TOOL) MessageOrigin.ROUND else MessageOrigin.CORRECTION
        val original = message(origin, next)
        offloadToolResult(next, NodeId(original.seq))
    }

    /** Appends [edits] in order. */
    fun edits(edits: List<HistoryEditRecord>) = edits.forEach { append(it) }

    /**
     * The calls of the span's run that no result answers get one right after them, as the history store closed them
     * when it recorded the run (2.3, `SurfaceInvariant.closers`).
     */
    fun closeCalls() = edits(history { state -> SurfaceInvariant.closers(state.run(span.span).nodes) })

    /**
     * The loop took the outcome of the round whose last request is [request] (`round.outcome`, 2.3 "A round taken"),
     * before it appends the round's [messages]: the calls of that request's response that none of them shows are
     * dropped, but [paused], the call waiting for approval, which gets its own messages.
     */
    fun roundTaken(request: Long, outcome: RoundOutcomeKind, messages: List<ModelMessage>, paused: String?, corrections: List<RoundCorrection>) {
        val shown = messages.mapNotNullTo(HashSet()) { it.toolCallId }
        val calls = synchronized(lock) {
            // The paused call has not passed its gate: it starts, if ever, once approved.
            paused?.let(pendingStarts::remove)
            responseCalls[request].orEmpty().toList()
        }
        append(RoundOutcomeRecord(request, outcome, calls.filter { it !in shown && it != paused }, corrections))
    }

    /**
     * A diagnostic the runtime kept of the run (`diag`, 1.12, D10): log-only, never-to-model, ignorable, bounded to
     * [MAX_DIAGNOSTICS] per span and [MAX_DIAG_BYTES] per payload; a failure is kept for the next flush point.
     */
    fun diagnostic(kind: DiagKind, body: JsonObject): DiagnosticAppend =
        synchronized(appendLock) {
            if (failure != null) return@synchronized DiagnosticAppend.FAILED
            if (finished) return@synchronized DiagnosticAppend.SPAN_FINISHED
            try {
                val record = log.appendDiagnostic(span, kind, body) ?: return@synchronized DiagnosticAppend.BUDGET_EXHAUSTED
                live?.record(record)
                DiagnosticAppend.RECORDED
            } catch (failed: LogFailedException) {
                failure = failed
                DiagnosticAppend.FAILED
            }
        }

    /**
     * A display-only loop notice (`loop.notice`, 1.12, D10): log-only, never-to-model, ignorable, bounded to
     * [MAX_LOOP_NOTICES] per span and [MAX_DIAG_BYTES] per payload.
     */
    fun loopNotice(kind: cc.noharry.agent.runtime.log.records.LoopNoticeKind, details: JsonObject) = quietly {
        if (loopNotices.incrementAndGet() <= MAX_LOOP_NOTICES) {
            append(cc.noharry.agent.runtime.log.records.LoopNoticeRecord(kind, boundDiagnosticBody(details)))
        }
    }

    /**
     * The run's tools as they are now are what its thread's next run that inherits starts with (`tools.activation`
     * `inheritable`, P2): written where 0.5 snapshotted its session's tools, as a run that inherited them ends.
     */
    fun toolsInheritable() = quietly { append(ToolsActivationRecord(emptyList(), emptyList(), inheritable = true)) }

    /** A status of the run other than its end ([RunStatus]). */
    fun status(status: RunStatus) = quietly { append(RunStatusRecord(status)) }

    /**
     * [event] is to start as [source] (`tool.started`): the call as it runs, with its arguments when they differ from the
     * call as written. The record waits for the call's gate: it is appended when the body starts ([beforeToolBody]) or,
     * for a call with no body or one its gate refused, before its result ([toolFinished]); a call the round pauses on
     * for approval never starts here ([roundTaken]), but once approved ([confirmed]).
     */
    fun toolStarted(event: ModelEvent.ToolCall, source: DynamicToolSource?) {
        if (source == null) return
        synchronized(lock) { pendingStarts[event.id] = startOf(event, source, approvedBy = null) }
    }

    /** Apply the policy resolved at execution before F3 appends the queued start. */
    fun backendReadOnly(callId: String, readOnly: Boolean) {
        synchronized(lock) {
            val start = pendingStarts[callId] ?: return
            if (start.readOnly != readOnly) pendingStarts[callId] = start.copy(readOnly = readOnly)
        }
    }

    /**
     * The paused call [event], approved, is to start as [source], with who approved it (`tool.started.approvedBy`, from
     * the span's `approval.decided`).
     */
    fun confirmed(event: ModelEvent.ToolCall, source: DynamicToolSource?) {
        if (source == null) return
        synchronized(lock) { pendingStarts[event.id] = startOf(event, source, approvals[event.id]) }
    }

    private fun startOf(event: ModelEvent.ToolCall, source: DynamicToolSource, approvedBy: ApprovalSource?): ToolStartedRecord {
        val written = callArguments[event.id]
        return ToolStartedRecord(
            callId = event.id,
            name = event.name,
            arguments = event.argumentsJson.takeIf { it != written },
            source = source,
            server = toolSet?.backendToolName(event.name)?.takeIf { source == DynamicToolSource.BACKEND && it != event.name },
            readOnly = readOnly(source, event.name),
            approvedBy = approvedBy,
        )
    }

    /** Appends and returns the waiting `tool.started` of [callId], if any. */
    private fun started(callId: String): ToolStartedRecord? {
        val start = synchronized(lock) { pendingStarts.remove(callId) } ?: return null
        // Prefetch has no tool body. Its pending start is actually appended here, at toolFinished.
        if (start.name == "prefetch_tools") preparation?.firstPrefetch()
        val record = preparation?.measure("toolStartedAppendMs") { append(start) } ?: append(start)
        synchronized(lock) {
            startedAt[callId] = System.nanoTime()
            startedSeqs[callId] = record.seq
        }
        return start
    }

    /** [event] returned [result] (`tool.result`), the raw content the model reads; its waiting start goes first. */
    fun toolFinished(event: ModelEvent.ToolCall, result: String, images: List<ModelImage> = emptyList()) = quietly {
        started(event.id)
        toolResult(event.id, event.name, result, images)
    }

    private fun toolResult(callId: String, name: String, result: String, images: List<ModelImage>) {
        val started = synchronized(lock) {
            startedSeqs.remove(callId)
            startedAt.remove(callId)
        }
        val parsed = runCatching { Json.parseToJsonElement(result) as? JsonObject }.getOrNull()
        val record = append(
            ToolResultRecord(
                callId = callId,
                name = name,
                content = result,
                images = images.map(::putImage),
                ok = parsed.flag("ok") != false && parsed.flag("isError") != true,
                code = parsed.text("code"),
                status = parsed.text("status"),
                durationMs = started?.let { (System.nanoTime() - it) / NANOS_PER_MILLI } ?: 0,
                network = synchronized(lock) { networks.remove(callId) },
                file = fileChange(name, parsed),
            ),
        )
        synchronized(lock) { results[callId] = record.seq to result }
    }

    /**
     * The body of call [callId] starts: its `tool.started` is appended, and when the tool acts on something it is
     * committed before the body runs (F3). The context the body runs in: the call ([ToolCallElement]), which a fact or
     * usage the tool's own code appends names (6.1).
     */
    suspend fun beforeToolBody(callId: String, flushBeforeCall: Boolean = false): ToolCallElement {
        failure?.let { throw it }
        currentCoroutineContext().ensureActive()
        var target: ToolStartedRecord? = null
        quietly { target = started(callId) }
        failure?.let { throw it }
        val element = ToolCallElement(log.store, log.threadId, span.span, span.turn, callId, synchronized(lock) { startedSeqs[callId] } ?: -1)
        val start = target ?: return element
        try {
            if ((flushBeforeCall || !start.readOnly) && log.durableSeq < element.startedSeq) log.flush(element.startedSeq)
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            // F3 recorded intent, but the body never ran. Give live cancellation and repair an explicit result
            // so neither infers an unknown outcome from the otherwise unpaired start.
            val result = cancelledToolResult(start.name, RuntimeCommitStatus.NOT_COMMITTED.name)
            quietly { toolResult(callId, start.name, result, emptyList()) }
            throw cancelled
        } catch (failed: LogFailedException) {
            failure = failed
            throw failed
        }
        return element
    }

    /**
     * Appends [payload] for the host (a fact, side calls' usage) to the span while it is open, in seq order with the
     * span's own records, which [live] hears; [cause] names earlier records. [existing] runs under the log's lock first:
     * the seq it gives (a fact whose key the log has) is returned and nothing is appended. Null, appending nothing, when
     * the span is no longer open (its end appended, or never started): the caller appends outside it.
     */
    fun appendHost(payload: RecordPayload, cause: List<Long>, existing: () -> Long?): Long? {
        failure?.let { throw it }
        if (!spanOpen()) return null
        return try {
            synchronized(appendLock) {
                if (finished) return null
                val record = log.lock.withLock {
                    existing()?.let { return it }
                    log.append(payload, span, cause)
                }
                live?.record(record)
                record.seq
            }
        } catch (failed: LogFailedException) {
            failure = failed
            throw failed
        }
    }

    /**
     * The run's tools changed (`tools.activation`): [activated] with their schemas kept as blobs, and those [unavailable]
     * in it.
     */
    fun activations(activated: List<ToolActivationRecord>, unavailable: List<String>) = quietly {
        val tools = activated.map { tool ->
            ActivatedTool(
                name = tool.toolName,
                server = tool.serverId.takeIf { it.isNotBlank() },
                source = tool.metadata.source,
                schema = log.putBlob(tool.schemaJson.toByteArray(Charsets.UTF_8), SCHEMA_MEDIA_TYPE),
            )
        }
        append(ToolsActivationRecord(tools, unavailable))
    }

    /** `approval.asked` (2.3, "A paused round"), then F5: durable before the approval is shown. */
    suspend fun approvalAsked(record: ApprovalAskedRecord): LogRecord = append(record).also { flush() }

    /**
     * `approval.decided`; an approval a person or a rule gave is what the call's `tool.started` names. A failure is kept
     * for the next flush point, so a decision made while the turn is cut ends the turn as the cut does.
     */
    fun approvalDecided(record: ApprovalDecidedRecord) = quietly { append(record) }

    /**
     * `question.asked` of [callId] (`ask` blocks the run; [async] questions arrive by steering); [questionId] is the
     * steering queue's id of an async question, which its answer and its expiry name.
     */
    fun questionAsked(callId: String?, text: String, choices: List<String>, async: Boolean, questionId: String? = null) {
        // The interaction is part of the tool's execution, including tools without a separately dispatched body.
        callId?.let(::started)
        val record = append(QuestionAskedRecord(callId = callId, text = text, choices = choices, async = async))
        questionId?.let { synchronized(lock) { questions[it] = record.seq } }
    }

    /**
     * What the run's steering queue records of its inputs and async questions ([fact], 1.12 Input and Interaction):
     * `input.received` (its seq kept for the `STEER` message that shows it), `input.consumed` by the latest request,
     * `input.dropped`, `question.asked` of [callId], `question.closed` when answered or expired. A write that fails is
     * kept for the next flush point (F6 waits for the receipt).
     */
    fun interaction(fact: cc.noharry.agent.kernel.core.loop.InteractionFact, callId: String?) = quietly {
        when (fact.kind) {
            "INPUT" -> when (fact.state) {
                "RECEIVED" -> {
                    val answering = fact.questionId.takeIf { it.isNotBlank() }?.let { synchronized(lock) { questions[it] } }?.toString()
                    val shown = steeringShown(fact.inputRequestId)
                    val record = append(InputReceivedRecord(fact.inputRequestId, fact.text, shown, answering))
                    synchronized(lock) { inputs[fact.inputRequestId] = record.seq }
                }
                "CONSUMED" -> synchronized(lock) { lastTurnRequest }.takeIf { it >= 0 }?.let { append(InputConsumedRecord(fact.inputRequestId, it)) }
                "UNCONSUMED" -> append(InputDroppedRecord(fact.inputRequestId, fact.reason.ifBlank { "RUN_CLOSED" }))
                else -> Unit
            }
            "QUESTION" -> when (fact.state) {
                "PENDING" -> questionAsked(callId, fact.text, fact.options, async = true, questionId = fact.questionId)
                "ANSWERED", "EXPIRED" -> {
                    val asked = synchronized(lock) { questions.remove(fact.questionId) } ?: return@quietly
                    val by = when {
                        fact.state == "ANSWERED" -> QuestionClosedBy.ANSWER
                        fact.reason == CANCELLED -> QuestionClosedBy.CANCELLED
                        else -> QuestionClosedBy.EXPIRED
                    }
                    val answer = fact.inputRequestId.takeIf { by == QuestionClosedBy.ANSWER }?.let { synchronized(lock) { inputs[it] } }
                    append(QuestionClosedRecord(asked, by, answer))
                }
                else -> Unit
            }
        }
    }

    /** The steering queue's id of the async question whose item is [itemId]; null when the span did not ask it. */
    fun questionId(itemId: String): String? = synchronized(lock) { questions.entries.firstOrNull { it.value.toString() == itemId }?.key }

    /**
     * The thread's blocking question still open when this turn started is closed (`question.closed`): answered by the
     * turn's input at [answer], the seq of its `user.message`, else given up. The question is the one the thread waits
     * on (P3's pending question).
     */
    fun closePendingQuestion(answer: Long?) {
        val asked = log.readOrNull(ThreadProjection) { it.pending?.seq } ?: return
        append(QuestionClosedRecord(asked, if (answer != null) QuestionClosedBy.ANSWER else QuestionClosedBy.CANCELLED, answer))
    }

    /**
     * `run.finished` for [result], then F4; nothing when the span already failed or never started (`run.started`). With the run's [budget] (the rounds and
     * calls its loop counted) and its [result][TurnLog.result] (the completion summary and the result itself) when the
     * runtime gave them.
     */
    suspend fun finish(result: TurnResult) {
        if (!finishing(result.status, result.finalResponse, result.error, result.completion)) return
        flush()
    }

    /**
     * `run.finished` of a run outside any thread ([status], [finalResponse], [error]), whose store keeps nothing beyond
     * the process: appended without waiting for its commit, a failure kept by the span.
     */
    fun close(status: TurnStatus, finalResponse: String, error: TurnError?) = quietly { finishing(status, finalResponse, error) }

    /** Appends `run.finished`; false when the span already failed, finished or never started. */
    private fun finishing(
        status: TurnStatus,
        finalResponse: String,
        error: TurnError?,
        fallbackCompletion: RuntimeCompletionSummary? = null,
    ): Boolean = synchronized(appendLock) {
        if (failure != null || finished || !synchronized(lock) { started }) return false
        finished = true
        val (counted, toolCalls, usage) = synchronized(lock) { Triple(rounds, toolCalls, usage) }
        val budget = budget
        val runResult = this.result
        append(
            RunFinishedRecord(
                status, finalResponse, error,
                completion = (runResult?.completion ?: fallbackCompletion)?.let(::completionJson),
                result = runResult?.let { Json.parseToJsonElement(ReliabilityJsonCodecs.encodeResult(it)) as JsonObject },
                rounds = budget?.roundsStarted ?: counted,
                toolCalls = budget?.toolCallsUsed ?: toolCalls,
                usage = usage,
            ),
        )
        return true
    }

    /**
     * The run's obligation ledger as P7 folds its span's `obligation` records (the latest of each id), under the span's
     * [ledgerSalt]: what a loop that resumes the run starts from (4.2).
     */
    fun obligations(): List<RuntimeActionOutcome> = spanRun { RunRecords.ledger(it) }.orEmpty()

    /** Whether the run's loop took a round (`round.outcome`) or closed one it was cut in, as P7 folds its span. */
    fun tookARound(): Boolean = spanRun { it.tookARound } == true

    /**
     * P7's state of this span; null when the log does not fold P7, or the span or its log failed: a failed log loads
     * again, and repairs the span, on its next use, which is the next turn's, never a reader's while this turn ends.
     */
    fun runState(): SpanRun? {
        if (failure != null || log.state is LogState.Failed) return null
        return try {
            log.readOrNull(RunsProjection) { state -> state.span(span.span)?.copy() }
        } catch (failed: LogFailedException) {
            failure = failed
            null
        }
    }

    /** [block] on [runState]. */
    private fun <R> spanRun(block: (SpanRun) -> R): R? = runState()?.let(block)

    private fun completionJson(summary: RuntimeCompletionSummary) = CompletionJson(
        summary.outcome, summary.requiredTotal, summary.requiredSucceeded, summary.requiredUnresolved, summary.unresolvedCodes,
        summary.projectionDigest,
    )

    private fun noted(payload: RecordPayload, record: LogRecord) {
        when (payload) {
            is RunStartedRecord -> synchronized(lock) { started = true }
            is ToolCallRecord -> synchronized(lock) {
                callArguments[payload.callId] = payload.arguments
                callSeqs[payload.callId] = record.seq
                responseCalls.getOrPut(payload.request) { ArrayList() } += payload.callId
                toolCalls++
            }
            is ModelRequestRecord -> if (payload.purpose == RequestPurpose.TURN) synchronized(lock) {
                lastTurnRequest = record.seq
                if (payload.attempt == 1) rounds++
            }
            is ApprovalDecidedRecord -> if (payload.state == ApprovalDecision.APPROVED) payload.callId?.let { callId ->
                val by = when (payload.by) {
                    DecidedBy.REMEMBERED -> ApprovalSource.REMEMBERED
                    DecidedBy.AUTOMATIC -> ApprovalSource.AUTOMATIC
                    else -> ApprovalSource.USER
                }
                synchronized(lock) { approvals[callId] = by }
            }
            is ModelResponseRecord -> synchronized(lock) {
                usage = LoggedUsage(
                    usage.input + payload.usage.input, usage.output + payload.usage.output, usage.reasoning + payload.usage.reasoning,
                    usage.cacheRead + payload.usage.cacheRead, usage.cacheWrite + payload.usage.cacheWrite,
                )
            }
            else -> Unit
        }
    }

    /**
     * Whether a tool only reads (1.8, F3): native reads, `search_tools`, `web_search`, `update_todo`, backend tools whose
     * descriptor says so, and the tools with no body that acts (`finish`, `ask`, `ask_async`).
     */
    private fun readOnly(source: DynamicToolSource, name: String): Boolean = when (source) {
        // A subagent tool is registered with the native reads, but spawn_agent starts a child that acts (F3).
        DynamicToolSource.NATIVE_READ -> name !in ACTING_SUBAGENT_TOOL_NAMES
        DynamicToolSource.NATIVE_TODO, DynamicToolSource.TERMINAL, DynamicToolSource.INTERACTION -> true
        DynamicToolSource.NETWORK -> name == WEB_SEARCH
        DynamicToolSource.BACKEND -> toolSet?.isReadOnlyBackendTool(name) == true
        DynamicToolSource.NATIVE_WRITE, DynamicToolSource.EXEC -> false
    }

    private fun JsonObject?.flag(key: String): Boolean? = (this?.get(key) as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject?.text(key: String): String? = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    companion object {
        /** The most `diag` records a span carries (D10); what a run saves beyond them stays in memory. */
        const val MAX_DIAGNOSTICS = 32
        /** The most display-only `loop.notice` records a span carries (D10). */
        const val MAX_LOOP_NOTICES = 32
        /** Maximum serialized UTF-8 bytes for a single log-only diagnostic/notice payload (D10). */
        const val MAX_DIAG_BYTES = 4096

        internal fun boundDiagnosticBody(body: JsonObject): JsonObject {
            val encoded = body.toString().toByteArray(Charsets.UTF_8)
            if (encoded.size <= MAX_DIAG_BYTES) return body
            // Preserve short scalar envelope fields (e.g. runId, eventName, evidenceId, type, createdAtEpochMillis, code)
            // within the byte cap so truncated diagnostics remain structured and identifiable (D10).
            val preserved = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
            preserved["truncated"] = JsonPrimitive(true)
            preserved["originalBytes"] = JsonPrimitive(encoded.size)
            preserved["keys"] = JsonPrimitive(body.keys.take(16).joinToString(","))
            var usedBytes = JsonObject(preserved).toString().toByteArray(Charsets.UTF_8).size
            for ((k, v) in body) {
                if (k in preserved) continue
                if (v is JsonPrimitive && (!v.isString || v.content.length <= 128)) {
                    val entryBytes = k.length + v.toString().toByteArray(Charsets.UTF_8).size + 4
                    if (usedBytes + entryBytes <= MAX_DIAG_BYTES) {
                        preserved[k] = v
                        usedBytes += entryBytes
                    }
                }
            }
            return JsonObject(preserved)
        }
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val ASSISTANT = "assistant"
        private const val TOOL = "tool"
        private const val WEB_SEARCH = "web_search"
        private const val CANCELLED = "CANCELLED"
        private const val SCHEMA_MEDIA_TYPE = "application/json"
        private val FILE_TOOLS = setOf("write_file", "edit_file")

        /** The file a successful `write_file` or `edit_file` changed, from its result, as the run's event tells it. */
        private fun fileChange(name: String, result: JsonObject?): FileJson? {
            if (name !in FILE_TOOLS || result == null) return null
            if ((result["ok"] as? JsonPrimitive)?.contentOrNull != "true") return null
            val path = (result["path"] as? JsonPrimitive)?.contentOrNull ?: return null
            fun number(key: String) = (result[key] as? JsonPrimitive)?.contentOrNull
            return FileJson(path, number("added_lines")?.toIntOrNull() ?: 0, number("removed_lines")?.toIntOrNull() ?: 0, number("bytes")?.toLongOrNull() ?: 0)
        }
    }
}

/**
 * The `run.status` a run's status change writes (1.12): the statuses a span passes through before it ends; a run
 * running again after it waited is `RESUMED`. Null for the rest, which `run.finished` records.
 */
internal fun runStatus(status: RuntimeRunStatus, previous: RuntimeRunStatus?): RunStatus? = when {
    status == previous -> null
    status == RuntimeRunStatus.QUEUED -> RunStatus.QUEUED
    status == RuntimeRunStatus.RUNNING && (previous == RuntimeRunStatus.WAITING_CONFIRMATION || previous == RuntimeRunStatus.WAITING_USER_INPUT) ->
        RunStatus.RESUMED
    status == RuntimeRunStatus.RUNNING -> RunStatus.RUNNING
    status == RuntimeRunStatus.WAITING_CONFIRMATION -> RunStatus.WAITING_FOR_APPROVAL
    status == RuntimeRunStatus.WAITING_USER_INPUT -> RunStatus.WAITING_FOR_ANSWER
    else -> null
}

internal enum class DiagnosticAppend { RECORDED, BUDGET_EXHAUSTED, SPAN_FINISHED, FAILED }
