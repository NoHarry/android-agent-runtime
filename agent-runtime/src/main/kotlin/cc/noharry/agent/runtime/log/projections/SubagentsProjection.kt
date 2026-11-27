package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.Projection
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.SubagentDeliveredRecord
import cc.noharry.agent.runtime.log.records.SubagentSettledRecord
import cc.noharry.agent.runtime.log.records.SubagentSpawnedRecord
import cc.noharry.agent.runtime.log.records.StartedSubagentReport
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.Values
import cc.noharry.agent.runtime.log.records.DeliveredVia
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * One child in its parent's P9, with the result and whether a model has received it; [deliveredSeq] is the record that
 * acknowledged it, so a reader can leave out a delivery not committed yet (F2).
 */
internal data class LoggedSubagent(
    val spawned: SubagentSpawnedRecord,
    val startedAt: Long,
    val ownerRun: String?,
    val spawnSeq: Long = -1,
    val settled: SubagentSettledRecord? = null,
    val settledSeq: Long? = null,
    val finishedAt: Long? = null,
    val delivered: Boolean = false,
    val deliveredAt: Long? = null,
    val deliveredSeq: Long? = null,
)

/** P9's immutable view, in spawn order. A report remains pending until a delivery is logged. */
internal data class SubagentsState(
    val children: Map<String, LoggedSubagent> = emptyMap(),
    val claims: Map<String, SubagentDeliveryClaim> = emptyMap(),
    val reports: Map<String, StartedSubagentReport> = emptyMap(),
) {
    val pending: List<LoggedSubagent> get() = children.values.filter { it.settled != null && !it.delivered }
}

/** P9: `subagent.*` and the real tool results proving a wait consumed its result (design section 7). */
internal object SubagentsProjection : Projection<SubagentsState> {
    override val id: String = "subagents"

    /** 5: a delivered child keeps the seq of the record that acknowledged it (`deliveredSeq`, F2), which 4 lacked. */
    override val version: Int = 5

    override fun initial(): SubagentsState = SubagentsState()

    override fun apply(state: SubagentsState, record: LogRecord, ctx: FoldContext): SubagentsState {
        val blobs = BlobSource { ctx.blob(it) }
        return when (record.recordType) {
            RecordType.SUBAGENT_SPAWNED -> {
                val spawned = SubagentSpawnedRecord.decode(record, blobs)
                check(spawned.child !in state.children) { "A child is spawned only once." }
                state.copy(children = state.children + (spawned.child to LoggedSubagent(spawned, record.at, record.span, spawnSeq = record.seq)))
            }
            RecordType.SUBAGENT_SETTLED -> {
                val settled = SubagentSettledRecord.decode(record, blobs)
                val child = checkNotNull(state.children[settled.child]) { "A settled child must have been spawned." }
                check(child.settled == null) { "A child settles only once." }
                state.copy(children = state.children + (settled.child to child.copy(settled = settled, settledSeq = record.seq, finishedAt = record.at)))
            }
            RecordType.SUBAGENT_DELIVERED -> {
                val delivery = SubagentDeliveredRecord.decode(record, blobs)
                val ids = delivery.children.toSet()
                check(ids.all { it in state.children }) { "A delivered child must have been spawned." }
                val call = delivery.callId?.takeIf { it.isNotBlank() }
                if (delivery.via == DeliveredVia.WAIT_AGENT && call != null) {
                    val claim = SubagentDeliveryClaim(record.span, call, delivery.children)
                    state.copy(claims = state.claims + (claim.key to claim))
                } else acknowledge(state, ids, record)
            }
            RecordType.USER_MESSAGE -> {
                if ("report" !in record.data) return state
                val report = UserMessageRecord.decode(record, blobs).report ?: return state
                if (report.children.none { state.children[it]?.let { child -> child.settled != null && !child.delivered } == true }) return state
                state.copy(reports = state.reports + (report.key to report))
            }
            RecordType.TOOL_RESULT -> {
                if (state.claims.isEmpty()) return state
                val result = ToolResultRecord.decode(record, blobs)
                val key = SubagentDeliveryClaim.key(record.span, result.callId)
                val claim = state.claims[key] ?: return state
                val next = state.copy(claims = state.claims - key)
                if (SubagentDeliveryClaim.isReceipt(result)) acknowledge(next, claim.children.toSet(), record) else next
            }
            RecordType.RUN_FINISHED -> state.copy(claims = state.claims.filterValues { it.span != record.span })
            else -> state
        }
    }

    private fun acknowledge(state: SubagentsState, ids: Set<String>, record: LogRecord): SubagentsState {
        val children = state.children.mapValues { (id, child) ->
            if (id in ids && !child.delivered) child.copy(delivered = true, deliveredAt = record.at, deliveredSeq = record.seq) else child
        }
        return state.copy(children = children, reports = state.reports.filterValues { report ->
            report.children.any { children[it]?.delivered == false }
        })
    }

    override fun encode(state: SubagentsState): JsonElement = StateShape.encode(state)

    override fun decode(json: JsonElement): SubagentsState =
        StateShape.decode(json as? JsonObject ?: throw RecordFormatException("a subagents state is an object"))

    private object ChildShape : Shape<LoggedSubagent>() {
        private val spawned = required("spawned", SubagentSpawnedRecord.asValue)
        private val startedAt = required("startedAt", Values.LONG)
        private val ownerRun = optional("ownerRun", Values.STRING)
        private val spawnSeq = required("spawnSeq", Values.LONG)
        private val settled = optional("settled", SubagentSettledRecord.asValue)
        private val settledSeq = optional("settledSeq", Values.LONG)
        private val finishedAt = optional("finishedAt", Values.LONG)
        private val delivered = flag("delivered")
        private val deliveredAt = optional("deliveredAt", Values.LONG)
        private val deliveredSeq = optional("deliveredSeq", Values.LONG)

        override fun write(value: LoggedSubagent, out: FieldWriter) {
            out[spawned] = value.spawned
            out[startedAt] = value.startedAt
            out[ownerRun] = value.ownerRun
            out[spawnSeq] = value.spawnSeq
            out[settled] = value.settled
            out[settledSeq] = value.settledSeq
            out[finishedAt] = value.finishedAt
            out[delivered] = value.delivered
            out[deliveredAt] = value.deliveredAt
            out[deliveredSeq] = value.deliveredSeq
        }

        override fun read(fields: FieldReader) = LoggedSubagent(
            fields[spawned], fields[startedAt], fields[ownerRun], fields[spawnSeq], fields[settled], fields[settledSeq],
            fields[finishedAt], fields[delivered], fields[deliveredAt], fields[deliveredSeq],
        )
    }

    private object StateShape : Shape<SubagentsState>() {
        private val children = list("children", ChildShape.asValue)
        private val claims = optionalList("claims", SubagentDeliveryClaim.asValue)
        private val reports = optionalList("reports", StartedSubagentReport.asValue)

        override fun write(value: SubagentsState, out: FieldWriter) {
            out[children] = value.children.values.toList()
            out[claims] = value.claims.values.toList()
            out[reports] = value.reports.values.toList()
        }

        override fun read(fields: FieldReader) = SubagentsState(
            fields[children].associateBy { it.spawned.child }, fields[claims].associateBy { it.key }, fields[reports].associateBy { it.key },
        )
    }
}
