@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.kernel.core.loop.DEDUPED_REASONING_MARKER
import cc.noharry.agent.kernel.core.tools.cancelledToolResult
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelBlockRecord
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.RoundOutcomeRecord
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The surface of a round whose calls were cut off (`docs/design/log-as-source-detail.md` 2.3): the cancellation path
 * and repair (4.1) both close a round with [closers], so a cut stream and a dead process leave the same shape.
 *
 * A `tool.call` is settled when a message after it in its span carries its id (a `message`, or one a `history.edit`
 * inserts), when the round's `round.outcome` drops it (the loop took the round and will not show the call: written
 * after a paused call, an `ask`, a `finish` or a failure), or when the loop is past the round: a `model.request`
 * follows it (the next round, or a retry of a failed attempt) or the span finished. A call the loop took and has not
 * yet shown is not settled: the process died between the `round.outcome` and the round's messages. Approvals do not
 * settle calls, asked or decided automatically; the `round.outcome` of the paused round does.
 */
internal object RoundSurface {
    /**
     * The closers of the round of [request], a `model.request`, given [records], the records of its span after it (others
     * are not read): for each call of the round nothing settles, in block order, the call as the model wrote it, then a
     * result. The call's reasoning is the text of the reasoning blocks before it with the signature of the last signed
     * one, unsigned reasoning given once a round and [DEDUPED_REASONING_MARKER] after, as 0.5's loop gave it to a cut
     * round's calls. The result is the `tool.result`'s content when there is one, else [cancelledToolResult] when the run is
     * being [cancelled] live, else [toolOutcomeUnknownResult] when the call has a `tool.started`, else
     * [toolNotStartedResult]. Fields equal to a record's refer to it (1.5): the messages are for the same span.
     */
    fun closers(request: LogRecord, records: List<LogRecord>, cancelled: Boolean, blobs: BlobSource): List<MessageRecord> {
        val round = Round(request, records.filter { it.seq > request.seq && it.span == request.span }, blobs)
        val closers = ArrayList<MessageRecord>()
        var unsignedGiven = false
        for ((record, call) in round.calls) {
            val reasoning = round.reasoningBefore(call.index)
            // Every call of the round counts for the dedupe, settled or not, as the tracker observes them all.
            val shown = reasoning.text.takeIf { it.isNotBlank() }?.let { text ->
                when {
                    !reasoning.signature.isNullOrBlank() -> text
                    unsignedGiven -> DEDUPED_REASONING_MARKER
                    else -> text.also { unsignedGiven = true }
                }
            }
            if (round.settled(record.seq, call.callId)) continue
            closers += callMessage(record, call, shown, reasoning)
            closers += resultMessage(round, record, cancelled)
        }
        return closers
    }

    /** The last `model.request` of purpose `TURN` among [records]; the round repair closes. */
    fun lastRound(records: List<LogRecord>, blobs: BlobSource): LogRecord? = records.lastOrNull {
        it.recordType == RecordType.MODEL_REQUEST && ModelRequestRecord.decode(it, blobs).purpose == RequestPurpose.TURN
    }

    private fun callMessage(record: LogRecord, call: ToolCallRecord, shown: String?, reasoning: Reasoning) = MessageRecord(
        MessageOrigin.CLOSER,
        LoggedMessage(
            role = "assistant",
            content = LoggedText.Inline(""),
            toolCallId = call.callId,
            toolName = call.name,
            args = LoggedText.Ref(record.seq),
            signature = reasoning.signature,
            reasoning = shown?.let { LoggedText.of(it, reasoning.single?.seq, reasoning.single?.let { _ -> reasoning.text }) },
        ),
    )

    /**
     * The tool message that ends [call], a `tool.call`, given [records], the records of its span after it: its
     * `tool.result`'s content (a reference), images and tool as run when there is one, else [cancelledToolResult] when
     * the run is being [cancelled] live, else [toolOutcomeUnknownResult] when it has a `tool.started`, else
     * [toolNotStartedResult], naming the call as written. It replaces an approved call's placeholder when the call was
     * cut or the process died (4.1, 4.2), as it closes a cut round's calls.
     */
    fun result(call: LogRecord, records: List<LogRecord>, cancelled: Boolean, blobs: BlobSource): LoggedMessage {
        val written = ToolCallRecord.decode(call, blobs)
        val after = records.filter { it.seq > call.seq && it.span == call.span }
        val result = after.filter { it.recordType == RecordType.TOOL_RESULT }.map { it to ToolResultRecord.decode(it, blobs) }
            .firstOrNull { it.second.callId == written.callId }
        if (result != null) {
            return LoggedMessage("tool", LoggedText.Ref(result.first.seq), result.second.images, written.callId, result.second.name)
        }
        val started = after.any { it.recordType == RecordType.TOOL_STARTED && ToolStartedRecord.decode(it, blobs).callId == written.callId }
        val content = when {
            cancelled && started -> cancelledToolResult(written.name, RuntimeCommitStatus.UNKNOWN.name)
            cancelled -> cancelledToolResult(written.name)
            started -> toolOutcomeUnknownResult(written.name)
            else -> toolNotStartedResult(written.name)
        }
        return LoggedMessage("tool", LoggedText.Inline(content), toolCallId = written.callId, toolName = written.name)
    }

    private fun resultMessage(round: Round, record: LogRecord, cancelled: Boolean): MessageRecord =
        MessageRecord(MessageOrigin.CLOSER, result(record, round.after, cancelled, round.blobs))

    /** The reasoning before a call: the text of the reasoning blocks, the last signature, the block when only one. */
    private class Reasoning(val text: String, val signature: String?, val single: LogRecord?)

    /** A round's records after its request, read once. */
    private class Round(request: LogRecord, val after: List<LogRecord>, val blobs: BlobSource) {
        val calls: List<Pair<LogRecord, ToolCallRecord>> = after.filter { it.recordType == RecordType.TOOL_CALL }
            .map { it to ToolCallRecord.decode(it, blobs) }.filter { it.second.request == request.seq }.sortedBy { it.second.index }
        private val reasoningBlocks: List<Pair<LogRecord, ModelBlockRecord>> = after
            .filter { it.recordType == RecordType.MODEL_BLOCK }.map { it to ModelBlockRecord.decode(it, blobs) }
            .filter { it.second.request == request.seq && it.second.kind == BlockKind.REASONING }.sortedBy { it.second.index }
        /** Whether the loop is past the round: a request follows it, or its span finished. */
        private val over: Boolean = after.any { it.recordType == RecordType.MODEL_REQUEST || it.recordType == RecordType.RUN_FINISHED }

        /** The calls the round's `round.outcome` drops. */
        private val dropped: Set<String> = after.filter { it.recordType == RecordType.ROUND_OUTCOME }
            .map { RoundOutcomeRecord.decode(it, blobs) }.filter { it.request == request.seq }.flatMapTo(HashSet()) { it.dropped }
        private val messages: List<Pair<Long, String>> = after.flatMap { record ->
            when (record.recordType) {
                RecordType.MESSAGE -> listOfNotNull(MessageRecord.decode(record, blobs).m.toolCallId?.let { record.seq to it })
                RecordType.HISTORY_EDIT -> HistoryEditRecord.decode(record, blobs).messages.mapNotNull { it.m.toolCallId?.let { id -> record.seq to id } }
                else -> emptyList()
            }
        }

        fun reasoningBefore(index: Int): Reasoning {
            val blocks = reasoningBlocks.filter { it.second.index < index }
            val signature = blocks.mapNotNull { it.second.signature?.takeIf(String::isNotBlank) }.lastOrNull()
            return Reasoning(blocks.joinToString("") { it.second.text.orEmpty() }, signature, blocks.singleOrNull()?.first)
        }

        fun settled(seq: Long, callId: String): Boolean =
            over || callId in dropped || messages.any { (at, id) -> at > seq && id == callId }
    }
}

/** A call's result when the process ended while it ran: it may have partly taken effect. */
internal fun toolOutcomeUnknownResult(toolName: String): String =
    closerResult(
        code = TOOL_OUTCOME_UNKNOWN_CODE,
        toolName = toolName,
        message = "The app stopped while this call ran; it may have partly taken effect.",
        commitStatus = RuntimeCommitStatus.UNKNOWN.name,
    )

/** A call's result when the process ended before it started: it did not run. */
internal fun toolNotStartedResult(toolName: String): String =
    closerResult(TOOL_NOT_STARTED_CODE, toolName, "The app stopped before this call started, so it did not run.")

private fun closerResult(
    code: String,
    toolName: String,
    message: String,
    commitStatus: String? = null,
): String = buildJsonObject {
    put("ok", false)
    put("code", code)
    put("tool", toolName)
    put("message", message)
    commitStatus?.let { put("commitStatus", it) }
    put("retryable", false)
}.toString()

internal const val TOOL_OUTCOME_UNKNOWN_CODE = "TOOL_OUTCOME_UNKNOWN"
internal const val TOOL_NOT_STARTED_CODE = "TOOL_NOT_STARTED"
