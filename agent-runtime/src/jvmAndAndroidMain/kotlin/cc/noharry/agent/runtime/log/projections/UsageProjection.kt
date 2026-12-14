package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.LocalDays
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.Projection
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.UsageRecordedRecord
import cc.noharry.agent.runtime.log.records.Values
import java.util.TreeMap
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Requests and their token counts. */
internal data class UsageTally(val requests: Long = 0, val usage: LoggedUsage = LoggedUsage()) {
    operator fun plus(other: UsageTally) = UsageTally(requests + other.requests, usage + other.usage)

    companion object : Shape<UsageTally>() {
        private val requests = required("requests", Values.LONG)
        private val usage = required("usage", LoggedUsage.asValue)

        override fun write(value: UsageTally, out: FieldWriter) {
            out[requests] = value.requests
            out[usage] = value.usage
        }

        override fun read(fields: FieldReader) = UsageTally(fields[requests], fields[usage])
    }
}

/** One local day's usage of one model ([day] `YYYY-MM-DD`). */
internal data class UsageDay(val day: String, val model: String, val tally: UsageTally) {
    companion object : Shape<UsageDay>() {
        private val day = required("day", Values.STRING)
        private val model = required("model", Values.STRING)
        private val tally = required("tally", UsageTally.asValue)

        override fun write(value: UsageDay, out: FieldWriter) {
            out[day] = value.day
            out[model] = value.model
            out[tally] = value.tally
        }

        override fun read(fields: FieldReader) = UsageDay(fields[day], fields[model], fields[tally])
    }
}

/**
 * P6's state of one log: what it used in all ([total]) and per local day and model ([days], in day and model order),
 * with what the fold needs to place a response: the model of the request header in force ([model]) and the open span
 * with the device's offset from UTC it opened at.
 */
internal class UsageState {
    var model: String? = null
        internal set
    var span: String? = null
        internal set
    var spanOffset: Int? = null
        internal set
    var total = UsageTally()
        internal set
    internal val dayMap = TreeMap<Pair<String, String>, UsageTally>(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })

    /** Each local day's usage of each model, in day and model order. */
    val days: List<UsageDay> get() = dayMap.map { (key, tally) -> UsageDay(key.first, key.second, tally) }

    internal fun add(day: String, model: String, tally: UsageTally) {
        dayMap.merge(day to model, tally, UsageTally::plus)
        total += tally
    }
}

/**
 * P6, usage (`docs/design/log-as-source-detail.md` 3.3), of a thread's log or the host stream: every model response's
 * usage (one request each, but a response that failed or was cancelled before it reported any: those the service did not
 * bill), under the model of the request header in force (else the model the service reported, else `unknown`), side
 * calls' usage (`usage.recorded`) and the usage imported from 0.5's ledger (`usage.imported`), each in its local day: the
 * record's time at the device's offset from UTC that the record carries (its span's `run.started`, or its own), so a
 * fold gives the same days whatever the zone is when it folds. A turn's own usage is P4's.
 */
internal object UsageProjection : Projection<UsageState> {
    override val id: String = "usage"
    override val version: Int = 1

    const val UNKNOWN_MODEL = "unknown"

    override fun initial(): UsageState = UsageState()

    override fun apply(state: UsageState, record: LogRecord, ctx: FoldContext): UsageState {
        val type = record.recordType ?: return state
        val blobs = BlobSource { ctx.blob(it) }
        when (type) {
            RecordType.REQUEST_HEADER -> state.model = RequestHeaderRecord.decode(record, blobs).model?.modelId
            RecordType.RUN_STARTED -> {
                state.span = record.span
                state.spanOffset = RunStartedRecord.decode(record, blobs).zoneOffsetMin
            }
            RecordType.RUN_FINISHED -> if (record.span != null && record.span == state.span) {
                state.span = null
                state.spanOffset = null
            }
            RecordType.MODEL_RESPONSE -> response(state, record, ModelResponseRecord.decode(record, blobs))
            RecordType.USAGE_RECORDED -> UsageRecordedRecord.decode(record, blobs).let { side ->
                state.add(LocalDays.day(record.at, side.zoneOffsetMin), side.model.ifBlank { UNKNOWN_MODEL }, UsageTally(side.requests.toLong(), side.usage))
            }
            else -> Unit
        }
        return state
    }

    private fun response(state: UsageState, record: LogRecord, response: ModelResponseRecord) {
        if (response.status != ResponseStatus.COMPLETED && response.usage == LoggedUsage()) return
        val offset = state.spanOffset.takeIf { record.span != null && record.span == state.span }
        val model = state.model ?: response.model?.takeIf { it.isNotBlank() } ?: UNKNOWN_MODEL
        state.add(LocalDays.day(record.at, offset), model, UsageTally(1, response.usage))
    }

    override fun encode(state: UsageState): JsonElement = StateShape.encode(state)

    override fun decode(json: JsonElement): UsageState =
        StateShape.decode(json as? JsonObject ?: throw RecordFormatException("a usage state is an object"))

    private object StateShape : Shape<UsageState>() {
        private val model = optional("model", Values.STRING)
        private val span = optional("span", Values.STRING)
        private val spanOffset = optional("spanOffset", Values.INT)
        private val total = required("total", UsageTally.asValue)
        private val days = optionalList("days", UsageDay.asValue)

        override fun write(value: UsageState, out: FieldWriter) {
            out[model] = value.model
            out[span] = value.span
            out[spanOffset] = value.spanOffset
            out[total] = value.total
            out[days] = value.days
        }

        override fun read(fields: FieldReader) = UsageState().apply {
            model = fields[this@StateShape.model]
            span = fields[this@StateShape.span]
            spanOffset = fields[this@StateShape.spanOffset]
            fields[this@StateShape.days].forEach { day -> dayMap[day.day to day.model] = day.tally }
            total = fields[this@StateShape.total]
        }
    }
}
