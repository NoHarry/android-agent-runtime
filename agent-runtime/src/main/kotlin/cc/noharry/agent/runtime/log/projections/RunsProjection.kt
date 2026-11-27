package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.Projection
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.ObligationRecord
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.RoundCorrection
import cc.noharry.agent.runtime.log.records.RoundOutcomeKind
import cc.noharry.agent.runtime.log.records.RoundOutcomeRecord
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.RunStatus
import cc.noharry.agent.runtime.log.records.RunStatusRecord
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.Values
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One span of P7 ([RunsProjection]): a run (or a recorded turn) as its records tell it. [from] is its `run.started`,
 * [to] its `run.finished` (-1 while it is open). While it is open, [rounds] and [toolCalls] approximate the loop's budget
 * (TURN requests of attempt 1; the calls of its taken rounds the round did not drop, but `update_todo`); once it ended
 * they are the loop's own counts from `run.finished`. [requested] is the outcome the last round it took as finished
 * asked for (its `finish` call's, or success for a text answer), which with [ledger] gives the completion a run ended by
 * a process death after its answer is recorded with (4.1).
 */
internal class SpanRun(
    val span: String,
    val turn: String?,
    val kind: RunKind,
    val attempt: Int,
    val from: Long,
    val startedAt: Long,
    val ledgerSalt: String?,
    val continues: String?,
) {
    var to: Long = -1
        internal set

    /** The last `run.status` while it ran; null before the runtime gave it one. */
    var status: RunStatus? = null
        internal set

    /** When its status last changed (the record's time). */
    var updatedAt: Long = startedAt
        internal set

    var finished: RunFinishedRecord? = null
        internal set

    var rounds: Int = 0
        internal set

    var toolCalls: Int = 0
        internal set

    /** The input tokens of its latest response. */
    var latestUsageTokens: Long = 0
        internal set

    /** Whether its loop took a round (`round.outcome`) or closed one it was cut in (`message` `ROUND` or `CLOSER`). */
    var tookARound: Boolean = false
        internal set

    var requested: RuntimeCompletionOutcome? = null
        internal set

    /** Its obligation ledger: the latest `obligation` record of each id, in the order the ids came. */
    internal val ledgerEntries = LinkedHashMap<String, ObligationRecord>()

    /** The once-a-run corrections its rounds used, in order. */
    internal val correctionList = ArrayList<RoundCorrection>()

    /** The calls of its requests whose round is not taken yet: what [toolCalls] and [requested] are counted from. */
    internal val pendingCalls = ArrayList<PendingCall>()

    val open: Boolean get() = to < 0
    val ledger: List<ObligationRecord> get() = ledgerEntries.values.toList()
    val corrections: List<RoundCorrection> get() = correctionList.toList()

    /** A copy of this span, which a reader keeps past the log's lock while the open span goes on changing (3.1). */
    fun copy(): SpanRun = SpanRun(span, turn, kind, attempt, from, startedAt, ledgerSalt, continues).also { copy ->
        copy.to = to
        copy.status = status
        copy.updatedAt = updatedAt
        copy.finished = finished
        copy.rounds = rounds
        copy.toolCalls = toolCalls
        copy.latestUsageTokens = latestUsageTokens
        copy.tookARound = tookARound
        copy.requested = requested
        copy.ledgerEntries.putAll(ledgerEntries)
        copy.correctionList += correctionList
        copy.pendingCalls += pendingCalls
    }

    /** A call of a request whose round was not taken yet; [outcome] is a `finish` call's `outcome` token. */
    internal data class PendingCall(val request: Long, val callId: String, val name: String, val outcome: String?)
}

/**
 * P7's state: the open span and the [RunsProjection.RECENT_SPANS] spans before it, oldest first, and where each of the
 * [RunsProjection.INDEXED_SPANS] spans before those starts ([older], span to its `run.started` seq): a reader of such a
 * span folds its records from there on demand (`RunRecords`), as P4's older turns are read. A run before them is not
 * read back, as 0.5's store kept the folders of its newest 256 runs.
 */
internal class RunsState {
    internal val spanList = ArrayList<SpanRun>()
    internal val olderSpans = LinkedHashMap<String, Long>()

    val spans: List<SpanRun> get() = spanList.toList()

    /** Span id to its `run.started` seq, for the spans before the recent ones, oldest first. */
    val older: Map<String, Long> get() = LinkedHashMap(olderSpans)

    /** The span open now, if any. */
    val open: SpanRun? get() = spanList.lastOrNull()?.takeIf { it.open }

    /** The span [id], when it is one of the recent ones. */
    fun span(id: String): SpanRun? = spanList.lastOrNull { it.span == id }
}

/**
 * P7, the runs (`docs/design/log-as-source-detail.md` 3.3): per span its status, its end and the `RuntimeResult` it ended
 * with, its obligation ledger, its budget and the corrections its rounds used. Folded from `run.*`, `model.request`,
 * `model.response`, `tool.call`, `round.outcome`, `message` (only whether a cut round was closed) and `obligation`. It
 * keeps the open span and the [RECENT_SPANS] before it, and where the [INDEXED_SPANS] before those start. A run's
 * diagnostics (`diag`) are not in it: a reader folds them from the span's records (`RunRecords.diagnostics`).
 */
internal object RunsProjection : Projection<RunsState> {
    override val id: String = "runs"
    override val version: Int = 2

    /** The finished spans kept besides the open one. */
    const val RECENT_SPANS = 16

    /** The spans before the recent ones whose start is kept, as many as the run folders 0.5's store kept. */
    const val INDEXED_SPANS = 256

    private const val UPDATE_TODO = "update_todo"
    private const val FINISH = "finish"

    override fun initial(): RunsState = RunsState()

    override fun apply(state: RunsState, record: LogRecord, ctx: FoldContext): RunsState {
        val type = record.recordType ?: return state
        if (type == RecordType.RUN_STARTED) {
            started(state, record, RunStartedRecord.decode(record, BlobSource { ctx.blob(it) }))
            return state
        }
        val span = state.open?.takeIf { it.span == record.span } ?: return state
        val blobs = BlobSource { ctx.blob(it) }
        when (type) {
            RecordType.RUN_STATUS -> {
                span.status = RunStatusRecord.decode(record, blobs).status
                span.updatedAt = record.at
            }
            RecordType.RUN_FINISHED -> {
                val finished = RunFinishedRecord.decode(record, blobs)
                span.finished = finished
                span.to = record.seq
                span.updatedAt = record.at
                span.rounds = finished.rounds
                span.toolCalls = finished.toolCalls
                span.pendingCalls.clear()
            }
            RecordType.MODEL_REQUEST -> {
                val request = ModelRequestRecord.decode(record, blobs)
                if (request.purpose == RequestPurpose.TURN && request.attempt == 1) span.rounds++
            }
            RecordType.MODEL_RESPONSE -> {
                val input = ModelResponseRecord.decode(record, blobs).usage.input
                if (input > 0) span.latestUsageTokens = input
            }
            RecordType.TOOL_CALL -> {
                val call = ToolCallRecord.decode(record, blobs)
                val outcome = if (call.name == FINISH) outcomeToken(call.arguments) else null
                span.pendingCalls += SpanRun.PendingCall(call.request, call.callId, call.name, outcome)
            }
            RecordType.ROUND_OUTCOME -> taken(span, RoundOutcomeRecord.decode(record, blobs))
            RecordType.MESSAGE -> {
                val origin = (record.data["origin"] as? JsonPrimitive)?.content
                if (origin == MessageOrigin.ROUND.name || origin == MessageOrigin.CLOSER.name) span.tookARound = true
            }
            RecordType.OBLIGATION -> ObligationRecord.decode(record, blobs).let { span.ledgerEntries[it.id] = it }
            else -> Unit
        }
        return state
    }

    private fun started(state: RunsState, record: LogRecord, started: RunStartedRecord) {
        val id = record.span ?: throw RecordFormatException("run.started at ${record.seq} names no span")
        val run = SpanRun(id, record.turn, started.kind, started.attempt, record.seq, record.at, started.ledgerSalt, started.continues)
        // A span that continues another starts from its ledger and budget (nothing writes one now: 1.4).
        started.continues?.let(state::span)?.let { earlier ->
            run.ledgerEntries.putAll(earlier.ledgerEntries)
            run.rounds = earlier.rounds
            run.toolCalls = earlier.toolCalls
        }
        state.spanList += run
        while (state.spanList.size > RECENT_SPANS + 1) {
            val older = state.spanList.removeAt(0)
            state.olderSpans.remove(older.span)
            state.olderSpans[older.span] = older.from
        }
        while (state.olderSpans.size > INDEXED_SPANS) state.olderSpans.remove(state.olderSpans.keys.first())
    }

    /** The round of [outcome.request] is taken: its calls it did not drop count, and a finished one says what it asked. */
    private fun taken(span: SpanRun, outcome: RoundOutcomeRecord) {
        span.tookARound = true
        span.correctionList += outcome.corrections
        val calls = span.pendingCalls.filter { it.request == outcome.request }
        span.toolCalls += calls.count { it.callId !in outcome.dropped && it.name != UPDATE_TODO }
        if (outcome.outcome == RoundOutcomeKind.FINISHED) {
            span.requested = when (calls.firstOrNull { it.name == FINISH }?.outcome) {
                "partial" -> RuntimeCompletionOutcome.PARTIAL
                "blocked" -> RuntimeCompletionOutcome.BLOCKED
                else -> RuntimeCompletionOutcome.SUCCEEDED
            }
        }
        // Calls of the round's earlier attempts, which failed, are settled with it.
        span.pendingCalls.removeAll { it.request <= outcome.request }
    }

    /** A `finish` call's `outcome`, trimmed and lower case, as the loop reads it; null when it gives none. */
    private fun outcomeToken(arguments: String): String? = try {
        ((kotlinx.serialization.json.Json.parseToJsonElement(arguments) as? JsonObject)?.get("outcome") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    } catch (_: kotlinx.serialization.SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    override fun encode(state: RunsState): JsonElement = StateShape.encode(state)

    override fun decode(json: JsonElement): RunsState =
        StateShape.decode(json as? JsonObject ?: throw RecordFormatException("a runs state is an object"))

    private object CallShape : Shape<SpanRun.PendingCall>() {
        private val request = required("request", Values.LONG)
        private val callId = required("callId", Values.STRING)
        private val name = required("name", Values.STRING)
        private val outcome = optional("outcome", Values.STRING)

        override fun write(value: SpanRun.PendingCall, out: FieldWriter) {
            out[request] = value.request
            out[callId] = value.callId
            out[name] = value.name
            out[outcome] = value.outcome
        }

        override fun read(fields: FieldReader) = SpanRun.PendingCall(fields[request], fields[callId], fields[name], fields[outcome])
    }

    private object SpanShape : Shape<SpanRun>() {
        private val span = required("span", Values.STRING)
        private val turn = optional("turn", Values.STRING)
        private val kind = required("kind", Values.enum<RunKind>())
        private val attempt = required("attempt", Values.INT)
        private val from = required("from", Values.LONG)
        private val to = required("to", Values.LONG)
        private val startedAt = required("startedAt", Values.LONG)
        private val ledgerSalt = optional("ledgerSalt", Values.STRING)
        private val continues = optional("continues", Values.STRING)
        private val status = optional("status", Values.enum<RunStatus>())
        private val updatedAt = required("updatedAt", Values.LONG)
        private val finished = optional("finished", RunFinishedRecord.asValue)
        private val rounds = required("rounds", Values.INT)
        private val toolCalls = required("toolCalls", Values.INT)
        private val latestUsageTokens = required("latestUsageTokens", Values.LONG)
        private val tookARound = flag("tookARound")
        private val requested = optional("requested", Values.enum<RuntimeCompletionOutcome>())
        private val ledger = optionalList("ledger", ObligationRecord.asValue)
        private val corrections = optionalList("corrections", Values.enum<RoundCorrection>())
        private val calls = optionalList("calls", CallShape.asValue)

        override fun write(value: SpanRun, out: FieldWriter) {
            out[span] = value.span
            out[turn] = value.turn
            out[kind] = value.kind
            out[attempt] = value.attempt
            out[from] = value.from
            out[to] = value.to
            out[startedAt] = value.startedAt
            out[ledgerSalt] = value.ledgerSalt
            out[continues] = value.continues
            out[status] = value.status
            out[updatedAt] = value.updatedAt
            out[finished] = value.finished
            out[rounds] = value.rounds
            out[toolCalls] = value.toolCalls
            out[latestUsageTokens] = value.latestUsageTokens
            out[tookARound] = value.tookARound
            out[requested] = value.requested
            out[ledger] = value.ledger
            out[corrections] = value.correctionList
            out[calls] = value.pendingCalls
        }

        override fun read(fields: FieldReader): SpanRun = SpanRun(
            fields[span], fields[turn], fields[kind], fields[attempt], fields[from], fields[startedAt], fields[ledgerSalt],
            fields[continues],
        ).apply {
            to = fields[this@SpanShape.to]
            status = fields[this@SpanShape.status]
            updatedAt = fields[this@SpanShape.updatedAt]
            finished = fields[this@SpanShape.finished]
            rounds = fields[this@SpanShape.rounds]
            toolCalls = fields[this@SpanShape.toolCalls]
            latestUsageTokens = fields[this@SpanShape.latestUsageTokens]
            tookARound = fields[this@SpanShape.tookARound]
            requested = fields[this@SpanShape.requested]
            fields[this@SpanShape.ledger].forEach { ledgerEntries[it.id] = it }
            correctionList += fields[this@SpanShape.corrections]
            pendingCalls += fields[this@SpanShape.calls]
        }
    }

    /** A span before the recent ones: its id and where it starts. */
    private object OlderShape : Shape<Pair<String, Long>>() {
        private val span = required("span", Values.STRING)
        private val from = required("from", Values.LONG)

        override fun write(value: Pair<String, Long>, out: FieldWriter) {
            out[span] = value.first
            out[from] = value.second
        }

        override fun read(fields: FieldReader) = fields[span] to fields[from]
    }

    private object StateShape : Shape<RunsState>() {
        private val spans = list("spans", SpanShape.asValue)
        private val older = optionalList("older", OlderShape.asValue)

        override fun write(value: RunsState, out: FieldWriter) {
            out[spans] = value.spanList
            out[older] = value.olderSpans.entries.map { it.key to it.value }
        }

        override fun read(fields: FieldReader) = RunsState().apply {
            spanList += fields[this@StateShape.spans]
            fields[this@StateShape.older].forEach { (span, from) -> olderSpans[span] = from }
        }
    }
}
