@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.*
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.projections.plus
import cc.noharry.agent.runtime.log.records.*
import java.util.UUID
import kotlin.concurrent.withLock

/** F8 is one writer group: its blobs, history edits, usage and final response commit together. */
internal object RecordedSpans {
    fun write(log: ThreadLog, turn: RecordedTurn, turnId: String, defaults: ThreadOptions, attempt: Int, historyLimit: Int): Long = log.lock.withLock {
        val recovery = RecordedRecovery.read(log, turnId)
        val span = SpanRef(UUID.randomUUID().toString(), turnId)
        val entries = ArrayList<GroupEntry>()
        fun add(payload: RecordPayload) { entries += GroupEntry(payload.type, RecordCodecs.encode(payload), span) }

        add(RunStartedRecord(RunKind.RECORDED, attempt, turn.tag, model = defaults.model,
            scene = defaults.scene, workspace = defaults.workspace, approvalPolicy = defaults.approvalPolicy ?: ApprovalPolicy.ASK,
            zoneOffsetMin = LocalDays.offsetMinutes(log.store.clock())))
        recovery.nodes.forEach { add(HistoryEditRecord(EditOp.REPLACE, it, reason = EditReason.CLOSER)) }
        val edits = log.read(HistoryProjection) { HistoryTrim.edits(it.nodes, it.runs(), historyLimit) }
        edits.forEach(::add)
        val inputSeq = log.lastSeq + 1 + entries.size
        add(UserMessageRecord(text = turn.shown))
        turn.forModel?.let { text ->
            val message = LoggedMessage("user", LoggedText.Inline(text)).referring(RefField.CONTENT, inputSeq, turn.shown)
            add(MessageRecord(MessageOrigin.EXTERNAL, message))
        }
        val previous = recovery.usage.toMutableList()
        turn.usage.forEach { usage ->
            val payload = Facts.usage(usage, about = null, now = log.store.clock())
            val index = previous.indexOfFirst { it.copy(about = null, zoneOffsetMin = null) == payload.copy(zoneOffsetMin = null) }
            if (index >= 0) previous.removeAt(index) else add(payload)
        }
        val usage = turn.usage.fold(LoggedUsage()) { sum, side -> sum + Facts.logged(side.usage) }
        add(RunFinishedRecord(turn.status, turn.reply, turn.error, rounds = 0, toolCalls = 0, usage = usage))
        log.appendGroup(entries, snapshotsOutsideGroup = true).last().seq
    }
}

/** Repair left these earlier recorded attempts incomplete. Their model nodes are replaced by the retried exchange. */
private class RecordedRecovery(val nodes: List<NodeId>, val usage: List<UsageRecordedRecord>) {
    companion object {
        fun read(log: ThreadLog, turnId: String): RecordedRecovery {
            val spans = log.read(ItemsProjection) { state -> state.turn(turnId)?.takeIf { it.recovered }?.spans.orEmpty() }
            val recorded = spans.filter { span ->
                val first = log.records(span.from, span.from).toList().single()
                (first.payload(log.blobSource) as? RunStartedRecord)?.kind == RunKind.RECORDED
            }
            val ids = recorded.mapTo(HashSet()) { it.span }
            val nodes = log.read(HistoryProjection) { state -> state.nodes.filter { it.span in ids }.map { it.id } }
            val usage = recorded.flatMap { span -> log.records(span.from, span.to).toList() }
                .filter { it.span in ids && it.recordType == RecordType.USAGE_RECORDED }
                .map { UsageRecordedRecord.decode(it, log.blobSource) }
            return RecordedRecovery(nodes, usage)
        }
    }
}
