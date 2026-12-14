package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.AWAITING_CONFIRMATION_RESULT
import cc.noharry.agent.kernel.core.loop.INTERRUPTED_CONFIRMATION_RESULT
import cc.noharry.agent.kernel.core.loop.processEndedRunNotice
import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.ApprovalAskedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecidedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecision
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.ClosedCounts
import cc.noharry.agent.runtime.log.records.CompletionJson
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.reliability.RunRecords
import cc.noharry.agent.runtime.log.records.DecidedBy
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.InputConsumedRecord
import cc.noharry.agent.runtime.log.records.InputDroppedRecord
import cc.noharry.agent.runtime.log.records.InputPart
import cc.noharry.agent.runtime.log.records.InputReceivedRecord
import cc.noharry.agent.runtime.log.records.LogRepairedRecord
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelBlockRecord
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.records.QuestionAskedRecord
import cc.noharry.agent.runtime.log.records.QuestionClosedBy
import cc.noharry.agent.runtime.log.records.QuestionClosedRecord
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.payload

/**
 * Repair on open (`docs/design/log-as-source-detail.md` 4.1): the records that close what the durable log of a thread
 * leaves open, computed from P1 and the records of the open span, which the loaded log keeps (a run's records cannot be
 * folded into a state that tells which round, call or approval is open without them). They come in the table's order:
 * pending approvals cancelled, placeholders replaced, the request without a response ended, the last round's unsettled
 * calls closed, standalone started calls closed, async questions and steering given up, then other unanswered calls, its end, and
 * `log.repaired`. A crash during repair repairs again only what is still open, since each closer closes its work.
 */
internal object LogRepair : Repair {
    override fun closers(view: RepairView): List<Closer> {
        val span = view.openSpan
        val closers = ArrayList<Closer>()
        var counts = ClosedCounts(0, 0, 0, 0, 0)
        if (span != null) {
            val repair = SpanRepair(view, span)
            closers += repair.closers()
            counts = repair.counts
        }
        if (closers.isEmpty() && view.salvagedFrom == null) return emptyList()
        return closers + Closer(RecordType.LOG_REPAIRED, RecordCodecs.encode(LogRepairedRecord(counts, view.salvagedFrom,
            view.stateOrNull(cc.noharry.agent.runtime.log.projections.ThreadProjection)?.updatedAt)))
    }
}

/** What repair closes of the open span [span] of [view]'s log. */
private class SpanRepair(
    private val view: RepairView,
    private val span: SpanRef,
) {
    private val blobs: BlobSource = view.blobs
    private val records = view.records.filter { it.span == span.span }
    // A record a thread's log never holds (a store's own tests write such) is passed over.
    private val payloads: List<Pair<LogRecord, RecordPayload>> =
        records.mapNotNull { record -> runCatching { record.payload(blobs) }.getOrNull()?.let { record to it } }
    private val nodes: List<HistoryNode> = view.stateOrNull(HistoryProjection)?.run(span.span)?.nodes.orEmpty()
    private val out = ArrayList<Closer>()
    private var calls = 0
    private var approvals = 0
    private var questions = 0
    private var inputs = 0

    val counts: ClosedCounts get() = ClosedCounts(calls, approvals, questions, inputs, spans = 1)

    fun closers(): List<Closer> {
        val recorded = (payloads.firstOrNull { it.second is RunStartedRecord }?.second as? RunStartedRecord)?.kind == RunKind.RECORDED
        if (!recorded) {
            approvals()
            placeholders()
            response()
            lastRound()
            standaloneCalls()
            questions()
            inputs()
        }
        end(recorded)
        return out
    }

    private inline fun <reified P : RecordPayload> all(): List<Pair<LogRecord, P>> =
        payloads.mapNotNull { (record, payload) -> (payload as? P)?.let { record to it } }

    private fun add(payload: RecordPayload) {
        out += Closer(payload.type, RecordCodecs.encode(payload), span)
    }

    /** An approval asked and not decided: cancelled by the process's end. */
    private fun approvals() {
        val decided = all<ApprovalDecidedRecord>().mapNotNullTo(HashSet()) { it.second.asked }
        for ((record, asked) in all<ApprovalAskedRecord>()) {
            if (record.seq in decided) continue
            add(ApprovalDecidedRecord(record.seq, asked.callId, ApprovalDecision.CANCELLED, DecidedBy.PROCESS_ENDED, policy = asked.policy))
            approvals++
        }
    }

    /**
     * A placeholder of the run: by what its call came to once approved ([RoundSurface.result]), else by
     * [INTERRUPTED_CONFIRMATION_RESULT].
     */
    private fun placeholders() {
        val approved = all<ApprovalDecidedRecord>().filter { it.second.state == ApprovalDecision.APPROVED }.mapNotNullTo(HashSet()) { it.second.callId }
        for (node in nodes.filter { it.origin == MessageOrigin.PLACEHOLDER }) {
            val callId = node.message.toolCallId ?: continue
            val call = callRecord(callId)
            val result = if (callId in approved && call != null) RoundSurface.result(call, records, cancelled = false, blobs)
                else LoggedMessage("tool", LoggedText.Inline(INTERRUPTED_CONFIRMATION_RESULT), toolCallId = callId, toolName = node.message.toolName)
            add(HistoryEditRecord(EditOp.REPLACE, node.id, messages = listOf(MessageRecord(MessageOrigin.CLOSER, result)), reason = EditReason.APPROVAL))
            calls++
        }
    }

    /** The request whose response never came: ended as cancelled, its blocks and calls so far counted. */
    private fun response() {
        val answered = all<ModelResponseRecord>().mapTo(HashSet()) { it.second.request }
        for ((record, _) in all<ModelRequestRecord>()) {
            if (record.seq in answered) continue
            val parts = all<ModelBlockRecord>().filter { it.second.request == record.seq }.map { it.second.index } +
                all<ToolCallRecord>().filter { it.second.request == record.seq }.map { it.second.index }
            add(
                ModelResponseRecord(
                    request = record.seq, status = ResponseStatus.CANCELLED, blocks = (parts.maxOrNull() ?: -1) + 1,
                    usage = LoggedUsage(), durationMs = 0L, error = PROCESS_ENDED,
                ),
            )
        }
    }

    /** The calls of the span's last round nothing settles ([RoundSurface.closers]): what is known of each. */
    private fun lastRound() {
        val round = RoundSurface.lastRound(records, blobs) ?: return
        val closers = RoundSurface.closers(round, records, cancelled = false, blobs)
        closers.forEach(::add)
        calls += closers.size / 2
    }

    /** Prefetch and nested calls have no model call/history pair; their starts still need a durable outcome. */
    private fun standaloneCalls() {
        val modeled = all<ToolCallRecord>().mapTo(HashSet()) { it.second.callId }
        val answered = all<ToolResultRecord>().mapTo(HashSet()) { it.second.callId }
        nodes.filter { it.message.role == "tool" }.mapNotNullTo(answered) { it.message.toolCallId }
        for ((_, started) in all<ToolStartedRecord>()) {
            if (started.callId in modeled || !answered.add(started.callId)) continue
            add(ToolResultRecord(started.callId, started.name, toolOutcomeUnknownResult(started.name),
                ok = false, code = TOOL_OUTCOME_UNKNOWN_CODE, durationMs = 0))
            calls++
        }
    }

    /**
     * A question of the span still open, closed by the process's end: an async one, and a blocking one whose span never
     * ended (the death came before its `run.finished WAITING_FOR_ANSWER`), which the interrupted run no longer waits on.
     */
    private fun questions() {
        val closed = all<QuestionClosedRecord>().mapTo(HashSet()) { it.second.question }
        for ((record, _) in all<QuestionAskedRecord>()) {
            if (record.seq in closed) continue
            add(QuestionClosedRecord(record.seq, QuestionClosedBy.PROCESS_ENDED))
            questions++
        }
    }

    /**
     * Steering received and not yet settled (C2):
     * - If its `message(STEER)` entered history and a `model.request(TURN)` after it already committed (F2), the model
     *   has already been handed the steering input (the kill happened before `input.consumed` committed): close it with
     *   `input.consumed` so delivery recovery never re-sends it a second time.
     * - If its `message(STEER)` entered history without any subsequent `model.request`, remove that never-sent node
     *   from history before emitting `input.dropped`, so retrying the delivery does not duplicate it in history.
     * - Otherwise emit `input.dropped` as before.
     */
    private fun inputs() {
        val settled = all<InputConsumedRecord>().mapTo(HashSet()) { it.second.requestId } + all<InputDroppedRecord>().map { it.second.requestId }
        val turnRequests = all<ModelRequestRecord>().filter { it.second.purpose == RequestPurpose.TURN }.map { it.first.seq }
        val steerMessages = all<MessageRecord>().filter { it.second.origin == MessageOrigin.STEER }
        for ((receivedRecord, received) in all<InputReceivedRecord>()) {
            if (received.requestId in settled) continue
            val steerMsg = steerMessages.firstOrNull { (msgRecord, _) -> receivedRecord.seq in msgRecord.cause }
            val sentRequest = steerMsg?.let { (msgRecord, _) -> turnRequests.firstOrNull { it > msgRecord.seq } }
            if (sentRequest != null) {
                add(InputConsumedRecord(received.requestId, sentRequest))
            } else {
                if (steerMsg != null && nodes.any { it.id == NodeId(steerMsg.first.seq) }) {
                    add(HistoryEditRecord(EditOp.REPLACE, NodeId(steerMsg.first.seq), messages = emptyList(), reason = EditReason.CLOSER))
                }
                add(InputDroppedRecord(received.requestId, PROCESS_ENDED_CODE))
            }
            inputs++
        }
    }

    /**
     * The span's end: a run whose history ends with its answer completed; any other ensures the turn's input is present
     * in history (C1 belt-and-suspenders when `user.message` committed without `message(INPUT)`), adds the interruption
     * notice, closes unanswered calls, and ends interrupted. A recorded span ends interrupted.
     */
    private fun end(recorded: Boolean) {
        val answer = nodes.lastOrNull()?.takeIf { !recorded && it.origin == MessageOrigin.FINAL }
        if (!recorded && answer == null) {
            val userMsg = all<UserMessageRecord>().firstOrNull()
            if (userMsg != null && nodes.none { it.origin == MessageOrigin.INPUT }) {
                val images = userMsg.second.parts.mapNotNull { (it as? InputPart.Image)?.image }
                val content = if (userMsg.second.text.isNotEmpty()) LoggedText.Ref(userMsg.first.seq) else LoggedText.Inline("")
                add(MessageRecord(MessageOrigin.INPUT, LoggedMessage("user", content, images)))
            }
            add(MessageRecord(MessageOrigin.CANCEL_NOTICE, LoggedMessage.of(processEndedRunNotice()) { error("A notice has no image.") }))
        }
        if (!recorded) unansweredCalls()
        val status = if (answer != null) TurnStatus.COMPLETED else TurnStatus.INTERRUPTED
        val requests = all<ModelRequestRecord>().map { it.second }.filter { it.purpose == RequestPurpose.TURN && it.attempt == 1 }
        val usage = all<ModelResponseRecord>().map { it.second.usage }.fold(LoggedUsage()) { sum, used ->
            LoggedUsage(sum.input + used.input, sum.output + used.output, sum.reasoning + used.reasoning, sum.cacheRead + used.cacheRead, sum.cacheWrite + used.cacheWrite)
        }
        add(
            RunFinishedRecord(
                status = status,
                finalResponse = (answer?.message?.content as? LoggedText.Inline)?.text.orEmpty(),
                error = PROCESS_ENDED.takeIf { answer == null },
                completion = answer?.let { completion() },
                rounds = requests.size,
                toolCalls = all<ToolCallRecord>().size,
                usage = usage,
                recovered = true,
            ),
        )
    }

    /** The run's calls no result follows (one of a round whose messages a death cut short): what is known of each. */
    private fun unansweredCalls() {
        for (index in SurfaceInvariant.violations(nodes)) {
            val node = nodes[index]
            val callId = node.message.toolCallId ?: continue
            if (nodes.any { it.message.role == "tool" && it.message.toolCallId == callId }) continue
            val result = callRecord(callId)?.let { RoundSurface.result(it, records, cancelled = false, blobs) }
                ?: LoggedMessage("tool", LoggedText.Inline(UNANSWERED_CALL_RESULT), toolCallId = callId, toolName = node.message.toolName)
            add(HistoryEditRecord(EditOp.INSERT_AFTER, node.id, messages = listOf(MessageRecord(MessageOrigin.CLOSER, result)), reason = EditReason.CLOSER))
            calls++
        }
    }

    /**
     * The completion of a run whose answer is in its history: P7's ledger of the span with the outcome its last finished
     * round asked for (none on a store that does not fold P7).
     */
    private fun completion(): CompletionJson? {
        val run = view.stateOrNull(RunsProjection)?.span(span.span) ?: return null
        val summary = RunRecords.completion(run)
        return CompletionJson(
            summary.outcome, summary.requiredTotal, summary.requiredSucceeded, summary.requiredUnresolved, summary.unresolvedCodes,
            summary.projectionDigest,
        )
    }

    private fun callRecord(callId: String): LogRecord? = all<ToolCallRecord>().firstOrNull { it.second.callId == callId }?.first

    private companion object {
        const val PROCESS_ENDED_CODE = "PROCESS_ENDED"
        val PROCESS_ENDED = TurnError(PROCESS_ENDED_CODE, "The app stopped before the turn ended.", recoverable = true)
    }
}
