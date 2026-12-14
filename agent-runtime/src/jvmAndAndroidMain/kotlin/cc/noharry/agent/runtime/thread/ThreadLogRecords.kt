package cc.noharry.agent.runtime.thread

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.InputPart
import cc.noharry.agent.TurnInput
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.records.InputPart as LoggedPart
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.UserInputOrigin
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.model.ModelMessage

// The thread's records the conversation facade writes (`docs/design/log-as-source-detail.md` 1.12, Thread, Spans, Input).

/** `thread.created` for [record], defaulting to a user-started thread or [origin] (e.g. `EXTERNAL` for hidden ACP). */
internal fun threadCreated(record: ThreadRecord, origin: ThreadOrigin = ThreadOrigin.USER): ThreadCreatedRecord = ThreadCreatedRecord(
    id = record.id,
    createdAt = record.createdAt,
    origin = origin,
    options = ThreadOptionsJson(
        model = record.options.model,
        workspace = record.options.workspace,
        scene = record.options.scene,
        instructions = record.options.instructions,
        approvalPolicy = record.options.approvalPolicy ?: ApprovalPolicy.ASK,
    ),
)

/**
 * Opens the turn's span (F10): `run.started` with what the run is given (its obligation ids' salt among it), its
 * [attempt] of the turn, the host's [tag] and the device's offset from UTC (the local day of its usage, P6), then
 * `user.message`: the input as the model gets it ([AgentRequest.input]), as the host showed it ([TurnInput.shown]), and
 * its parts as given, its images stored as blobs and its attachments named (its text parts only when they are not the
 * model's text alone). [resolved] is [input] with its attachments read. A blocking question still [pending] in the
 * thread closes: answered when the input [answers] it, else given up (the thread no longer waits for it). Durable when
 * this returns.
 */
internal suspend fun TurnLog.start(
    request: AgentRequest,
    input: TurnInput,
    resolved: TurnInput,
    pending: Boolean = false,
    answers: Boolean = false,
    attempt: Int = 1,
    tag: String? = null,
    historyLimit: Int = cc.noharry.agent.kernel.core.loop.DEFAULT_HISTORY_LIMIT_BYTES,
) {
    val start = RunStartedRecord(
        kind = RunKind.MODEL,
        attempt = attempt,
        tag = tag,
        model = request.modelRef,
        scene = request.scene,
        workspace = request.workspaceId,
        approvalPolicy = request.approvalPolicy,
        ledgerSalt = ledgerSalt,
        zoneOffsetMin = cc.noharry.agent.runtime.log.LocalDays.offsetMinutes(log.store.clock()),
    )
    val report = log.reportStarts[span.turn]
    val texts = input.parts.filterIsInstance<InputPart.Text>()
    // One text part, first, that the model gets as it is: the record's text is that part.
    val implied = texts.size == 1 && input.parts.first() === texts.single() && texts.single().text == request.input && request.input.isNotEmpty()
    var image = 0
    val parts = input.parts.zip(resolved.parts).mapNotNull { (given, used) ->
        val sent = if (used is InputPart.Image) request.inputImages[image++] else null
        when (given) {
            is InputPart.Text -> if (implied) null else LoggedPart.Text(given.text)
            is InputPart.Attachment -> LoggedPart.Attachment(given.ref)
            is InputPart.Image -> LoggedPart.Image(putImage(checkNotNull(sent)))
        }
    }
    val inputRecord = UserMessageRecord(
        text = request.input,
        shown = input.shown,
        parts = parts,
        origin = if (input.answering != null) UserInputOrigin.ANSWER else UserInputOrigin.TURN,
        answering = input.answering,
        report = report,
    )
    val inputMessage = LoggedMessage.of(ModelMessage(role = "user", content = request.input, images = request.inputImages), ::putImage)
    val turnId = span.turn
    val deadAttemptSpans = if (attempt > 1 && turnId != null) {
        val prevSpans = log.readOrNull(ItemsProjection) { state -> state.turn(turnId)?.spans.orEmpty() }.orEmpty()
        prevSpans.filter { prev ->
            prev.to >= prev.from && log.records(prev.from, prev.to).use { cursor ->
                generateSequence { cursor.next() }.none { it.span == prev.span && it.recordType == RecordType.MODEL_REQUEST }
            }
        }.mapTo(LinkedHashSet()) { it.span }
    } else emptySet()
    startSpan(
        start = start,
        input = inputRecord,
        inputMessage = inputMessage,
        pendingQuestion = pending,
        answersQuestion = answers,
        deadAttemptSpans = deadAttemptSpans,
        historyLimit = historyLimit,
    )
    flush()
    if (report != null) log.reportStarts.remove(span.turn, report)
}
