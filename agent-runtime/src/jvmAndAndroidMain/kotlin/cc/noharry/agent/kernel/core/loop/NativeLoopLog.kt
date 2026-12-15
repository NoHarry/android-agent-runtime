package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.context.TodoItem
import cc.noharry.agent.kernel.core.context.RUN_CONTEXT_HEADER
import cc.noharry.agent.kernel.core.context.RuntimeContextRenderer
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.kernel.core.tools.cancelledToolResult
import cc.noharry.agent.runtime.log.CompactionLog
import cc.noharry.agent.runtime.log.HistoryTrim
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.ModelCalls
import cc.noharry.agent.runtime.log.RoundRequest
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.log.toolOutcomeUnknownResult
import cc.noharry.agent.runtime.log.wellFormed
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoopNoticeKind
import cc.noharry.agent.runtime.log.records.LoopNoticeRecord
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.ObligationRecord
import cc.noharry.agent.runtime.log.records.RoundCorrection
import cc.noharry.agent.runtime.log.records.RoundOutcomeKind
import cc.noharry.agent.runtime.log.records.TodoJson
import cc.noharry.agent.runtime.log.records.TodoReason
import cc.noharry.agent.runtime.log.records.TodoSetRecord
import cc.noharry.agent.spi.RuntimeActionOutcome
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import kotlinx.serialization.json.JsonObject

/**
 * The run's span of its thread's log, as the loop writes and reads it (`docs/design/log-as-source-detail.md` 2.3): the
 * `message` records with their origins at each place the history changes, `round.outcome` where the loop takes a round,
 * a cut round and its closers, the paused call's placeholder and what replaces it, the closers at a run's end,
 * trimming before the input, and the loop's other records (notices, obligations, todo lists). The loop keeps no list of
 * its own: what it reads of its history ([own], [earlier], [conversation], [last]) is P1's, and every request is built
 * from P1 ([calls]).
 */
internal class NativeLoopLog(
    private val log: TurnLog,
    val imageView: ModelImageRequestView,
) {
    val calls = ModelCalls(log, imageView)

    /** The latest round request before the round being sent: [taken] tells by it whether the round sent one. */
    private var before = -1L

    /**
     * Whether the run's history has its end: an answer, a failure or cancellation notice, a question or a pause. A
     * failure or cancellation after it (a hook at the run's end) leaves the history as it is.
     */
    @Volatile
    var ended = false
        private set

    /** The salt of the run's obligation ids, as its span records it. */
    val ledgerSalt: String get() = log.ledgerSalt

    /** The run's own messages so far (`HistoryState.run`), images left out: what the loop's checks of its history read. */
    fun own(): List<ModelMessage> = log.history { state -> state.run(log.span.span).nodes.map { it.textMessage() } }

    /** The history's messages before the run's own, images left out: the earlier runs. */
    fun earlier(): List<ModelMessage> = log.history { state ->
        val chain = state.chainOf(log.span.span)
        state.nodes.filter { node -> node.span?.let(state::chainOf) != chain }.map { it.textMessage() }
    }

    /** The whole history, images left out: the earlier runs and the run's own, in order. */
    fun conversation(): List<ModelMessage> = log.history { state -> state.nodes.map { it.textMessage() } }

    /** The run's last message, images left out; null before its first. */
    fun last(): ModelMessage? = log.history { state -> state.run(log.span.span).nodes.lastOrNull()?.textMessage() }

    /** The input tokens of the history's latest round taken: the previous run's last, before this run's first. */
    fun lastInputTokens(): Long? = log.history { state -> state.lastInputTokens }

    /** Whether the run already replaced earlier runs by a checkpoint (one conversation compaction a run). */
    fun checkpointed(): Boolean = log.history { state -> state.checkpointed(log.span.span) }

    /** The run's obligation ledger as its span records it: what a resumed loop starts from (4.2). */
    fun obligations(): List<RuntimeActionOutcome> = log.obligations()

    /** A round's requests: their system prompt as the parts [system] joins, [suffix] the last (2.2); the run's [round]. */
    fun request(system: String, suffix: String, round: Int): RoundRequest {
        before = calls.lastTurnRequest
        return RoundRequest(ModelCalls.systemParts(system, suffix), round)
    }

    /** The run's input, after the history over [limit] bytes is trimmed before it ("Other state"). */
    fun input(message: ModelMessage, limit: Int) {
        if (log.inputLogged) return
        HistoryTrim.atRunStart(log, limit)
        log.message(MessageOrigin.INPUT, message)
    }

    fun runContext(message: ModelMessage) = append(MessageOrigin.RUN_CONTEXT, message)

    /** Only surviving runtime-authored snapshots count. A quoted snapshot in user input or a
     * checkpoint cannot suppress the next update. P1 restores the same origins after a restart. */
    fun latestHostContext(): ModelMessage? = log.history { state ->
        val prefix = "$RUN_CONTEXT_HEADER\n${RuntimeContextRenderer.SNAPSHOT_HEADER}\n"
        state.nodeList.lastOrNull { node ->
            node.origin == MessageOrigin.RUN_CONTEXT &&
                (node.message.content as? LoggedText.Inline)?.text?.startsWith(prefix) == true
        }?.textMessage()
    }

    /** Compare the text P1 will actually keep, including the store's credential substitutions. */
    fun hasHostContext(message: ModelMessage): Boolean {
        val latest = latestHostContext() ?: return false
        return latest.content == log.log.store.encoder.redactor.redactText(wellFormed(message.content))
    }

    fun announced(message: ModelMessage) = append(MessageOrigin.TOOL_ANNOUNCE, message)

    fun notice(message: ModelMessage) = append(MessageOrigin.NOTICE, message)

    /**
     * A steering input drained into the history, naming the `input.received` of its [requestId] as its cause (its text is
     * framed, so it cannot refer to it); the note framing inputs after a withheld finish is a notice.
     */
    fun steered(message: ModelMessage, framing: Boolean, requestId: String?) {
        if (framing) return append(MessageOrigin.NOTICE, message)
        log.message(MessageOrigin.STEER, message, listOfNotNull(requestId?.let(log::inputReceived)))
    }

    /**
     * A round cut while it streamed or ran its calls: the results it held, then the closers of the calls it did not
     * finish, from the span's records (`RoundSurface`). The round's messages as the history now shows them.
     */
    fun cut(error: LegalHistoryCancellationException, budget: LoopBudgetSnapshot): List<ModelMessage> {
        log.budget = budget
        val request = calls.lastTurnRequest.takeIf { it >= 0 && it != before } ?: return error.held.also { held ->
            log.quietly { log.round(held) }
        }
        return try {
            log.cutRound(error.held, request)
        } catch (_: LogFailedException) {
            error.held // Kept by the span; the turn stops at its next flush point.
        }
    }

    /** The run was cancelled: the notice ending it, and closers for any call left without a result. */
    fun cancelled(notice: ModelMessage) {
        ended = true
        log.quietly {
            log.message(MessageOrigin.CANCEL_NOTICE, notice)
            log.closeCalls()
        }
    }

    /**
     * `round.outcome` (2.3, "A round taken"), when the round sent a request: its kind, the once-a-run corrections it used,
     * and the calls of its last attempt's response that its messages do not show, but the one waiting for approval; and
     * the run's [budget] after it.
     */
    fun taken(outcome: RoundOutcome, budget: LoopBudgetSnapshot) {
        log.budget = budget
        val request = calls.lastTurnRequest.takeIf { it != before } ?: return
        val (kind, messages) = when (outcome) {
            is RoundOutcome.ToolResults -> RoundOutcomeKind.TOOL_RESULTS to outcome.messages
            is RoundOutcome.Finished -> RoundOutcomeKind.FINISHED to outcome.messages
            is RoundOutcome.NeedsUserInput -> RoundOutcomeKind.NEEDS_INPUT to outcome.messages
            is RoundOutcome.RequiresConfirmation -> RoundOutcomeKind.PAUSED to outcome.messages
            is RoundOutcome.Failed -> RoundOutcomeKind.FAILED to outcome.messages
        }
        val corrections = (outcome as? RoundOutcome.ToolResults)?.let { round ->
            listOfNotNull(
                RoundCorrection.FINISH_RETRY.takeIf { round.usedFinishResponseRetry },
                RoundCorrection.EMPTY_CONTINUE.takeIf { round.usedEmptyCompletionContinue },
                RoundCorrection.OBLIGATION_CORRECTION.takeIf { round.usedObligationCorrection },
            )
        }.orEmpty()
        val paused = (outcome as? RoundOutcome.RequiresConfirmation)?.pendingToolUse?.toolCallId
        log.roundTaken(request, kind, messages, paused, corrections)
    }

    /** A round's calls and results, and the runtime's notes in it. */
    fun round(messages: List<ModelMessage>) = log.round(messages)

    /** A finish withheld for input that arrived meanwhile: the round, then the answer; the loop goes on. */
    fun continued(round: List<ModelMessage>, answer: ModelMessage) {
        log.round(round)
        append(MessageOrigin.FINAL, answer)
    }

    /** The run's answer: the round, the answer, and the run's closers. */
    fun finished(round: List<ModelMessage>, answer: ModelMessage) = ended(round, MessageOrigin.FINAL to answer)

    /** The run failed: the calls the round ran, the notice ending it, and the run's closers. */
    fun failed(round: List<ModelMessage>, notice: ModelMessage) = ended(round, MessageOrigin.FAILURE_NOTICE to notice)

    /**
     * The run fell back to the finish it withheld (its `FINAL` already shown): the calls the failing round ran, if any,
     * the [notice] that tells what happened (the earlier note said that answer was not delivered), and the run's closers.
     */
    fun fellBack(round: List<ModelMessage>, notice: ModelMessage) = ended(round, MessageOrigin.NOTICE to notice)

    /** The run waits for an answer: the round, its question among it, and the run's closers. */
    fun waiting(round: List<ModelMessage>) = ended(round, null)

    /** The run waits for approval: the round, the paused call and its placeholder result, and the run's closers. */
    fun paused(round: List<ModelMessage>, pending: PendingNativeToolUse?) {
        log.round(round)
        pending?.awaitingConfirmationMessages()?.let { (call, placeholder) ->
            log.message(MessageOrigin.ROUND, call)
            log.message(MessageOrigin.PLACEHOLDER, placeholder)
        }
        log.closeCalls()
    }

    /** The paused call, approved, is about to run as [event] from [source]: its start names who approved it. */
    fun confirmed(event: ModelEvent.ToolCall, source: DynamicToolSource?) = log.confirmed(event, source)

    /**
     * The paused call's placeholder gives way to [result], the result it ran to or the refusal it got (2.3, "A paused
     * round").
     */
    fun resumed(pending: PendingNativeToolUse, result: ModelMessage) {
        log.replacePlaceholder(pending.toolCallId, result)
    }

    /**
     * The approved call was cut ([cancelled]) or the run failed while it ran: its placeholder gives way to what the span
     * knows of it, as a cut call's (its result when it returned, else `TOOL_CALL_CANCELLED`, or `TOOL_OUTCOME_UNKNOWN`
     * after a failure).
     */
    fun resumeCut(pending: PendingNativeToolUse, cancelled: Boolean) {
        val call = pending.written ?: pending.toToolCallEvent()
        try {
            if (log.replacePlaceholderCut(pending.toolCallId, cancelled) == null) {
                // No placeholder in the span (it was never shown): the call is shown as a cut call.
                val result = call.toToolResultMessage(if (cancelled) cancelledToolResult(call.name) else toolOutcomeUnknownResult(call.name))
                log.round(listOf(pending.toCallMessage(), result))
            }
        } catch (_: LogFailedException) {
            // Kept by the span; the turn stops at its next flush point.
        }
    }

    /** What call [callId] reached on the network, for its `tool.result`. */
    fun network(callId: String, domain: String, decision: String, status: Int?, truncated: Boolean) =
        log.network(callId, domain, decision, status, truncated)

    /** `loop.notice` of [kind] (1.12, D10), where the loop emits the public notice. */
    fun loopNotice(kind: LoopNoticeKind, details: JsonObject) {
        log.loopNotice(kind, details)
    }

    /** `obligation`: an entry of the run's ledger changed to [outcome]. */
    fun obligation(outcome: RuntimeActionOutcome) {
        log.quietly {
            log.append(
                ObligationRecord(
                    outcome.obligationId, outcome.actionName, outcome.status, outcome.commitStatus, outcome.safeCode, outcome.retryable,
                ),
            )
        }
    }

    /** `todo.set`: the run's todo list is now [items], set by `update_todo` or closed when the run succeeded. */
    fun todo(items: List<TodoItem>, reason: TodoReason) {
        log.quietly { log.append(TodoSetRecord(items.map { TodoJson(it.content, it.status) }, reason)) }
    }

    /** `question.asked` of the blocking question [callId] asks. */
    fun asked(callId: String, question: String) {
        log.quietly { log.questionAsked(callId, question, emptyList(), async = false) }
    }

    /** `model.retry`: the round's last request failed; [attempt] follows after [delayMillis], on [fallback] when set. */
    fun retry(attempt: Int, delayMillis: Long, model: ModelRef?, fallback: ModelRef?, noticeAttempt: Int = attempt) =
        calls.retry(attempt, delayMillis, model, fallback, noticeAttempt)

    /** Discards provisional streamed items of a failed attempt before a retry or fallback attempt starts. */
    fun invalidateAttempt(attemptId: String, itemIds: List<String>, reason: String) =
        log.invalidateAttempt(attemptId, itemIds, reason)

    /** What the compactors log with after the run's model [round]; [suffix] is the context the prompt was joined with. */
    fun compaction(round: Int, client: ModelClient?, suffix: () -> String): CompactionLog =
        CompactionLog(calls, round, client) { prompt -> ModelCalls.systemParts(prompt, suffix()) }

    /**
     * F3: the body of call [callId] is about to run; its start is logged, durable first when the tool acts or when
     * [flushBeforeCall] is required by its resolved [cc.noharry.agent.spi.EffectiveToolExecutionPolicy].
     */
    suspend fun beforeToolBody(
        callId: String,
        flushBeforeCall: Boolean = false,
    ): kotlin.coroutines.CoroutineContext {
        val element = log.beforeToolBody(callId)
        if (flushBeforeCall && element.startedSeq >= 0 && log.log.durableSeq < element.startedSeq) {
            log.log.flush(element.startedSeq)
        }
        return element
    }

    private fun ended(round: List<ModelMessage>, last: Pair<MessageOrigin, ModelMessage>?) {
        ended = true
        log.round(round)
        last?.let { (origin, message) -> log.message(origin, message) }
        log.closeCalls()
    }

    private fun append(origin: MessageOrigin, message: ModelMessage) {
        log.message(origin, message)
    }
}
