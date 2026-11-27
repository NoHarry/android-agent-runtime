package cc.noharry.agent.runtime.log

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull

/** What [ToyProjection] keeps; changed in place. */
internal class ToyState {
    var records = 0L
    val types = LinkedHashMap<String, Long>()
    val texts = ArrayList<String>()
    var blobBytes = 0L
    var open: String? = null
    var spans = 0L
}

/**
 * A projection over the store's records, as the real ones will be: the records per type in the order first seen, the
 * texts that `ref`s name (resolved through the fold context, long ones from their blob), the bytes of the blobs records
 * name, the open span and the spans finished. It counts its applies in [applied].
 */
internal class ToyProjection(override val id: String = "toy", override val version: Int = 1) : Projection<ToyState> {
    val applied = AtomicInteger()

    override fun initial() = ToyState()

    override fun apply(state: ToyState, record: LogRecord, ctx: FoldContext): ToyState {
        applied.incrementAndGet()
        state.records++
        state.types[record.type] = (state.types[record.type] ?: 0) + 1
        (record.data["ref"] as? JsonPrimitive)?.longOrNull?.let { ref ->
            state.texts += text(ctx.record(ref).data["text"], ctx)
        }
        (record.data["blob"] as? JsonPrimitive)?.contentOrNull?.let { sha -> state.blobBytes += ctx.blob(sha).size }
        when (record.type) {
            RecordType.RUN_STARTED.wireName -> state.open = record.span
            RecordType.RUN_FINISHED.wireName -> {
                state.open = null
                state.spans++
            }
        }
        return state
    }

    override fun encode(state: ToyState): JsonElement = obj(
        "records" to state.records,
        "types" to JsonObject(state.types.mapValues { JsonPrimitive(it.value) }),
        "texts" to state.texts,
        "blobBytes" to state.blobBytes,
        "open" to state.open,
        "spans" to state.spans,
    )

    override fun decode(json: JsonElement): ToyState = ToyState().apply {
        val obj = json.jsonObject
        records = obj.getValue("records").jsonPrimitive.long
        obj.getValue("types").jsonObject.forEach { (type, count) -> types[type] = count.jsonPrimitive.long }
        obj.getValue("texts").jsonArray.mapTo(texts) { it.jsonPrimitive.content }
        blobBytes = obj.getValue("blobBytes").jsonPrimitive.long
        open = obj.getValue("open").takeIf { it != JsonNull }?.jsonPrimitive?.content
        spans = obj.getValue("spans").jsonPrimitive.long
    }

    private fun text(value: JsonElement?, ctx: FoldContext): String = when (value) {
        is JsonObject -> ctx.blob(value.getValue(LongStrings.BLOB_KEY).jsonPrimitive.content).decodeToString()
        is JsonPrimitive -> value.content
        else -> ""
    }
}

/** The seqs of the records folded, in order; [onApply] sees each first and may throw. */
internal class SeqsProjection(
    override val id: String = "seqs",
    override val version: Int = 1,
    private val onApply: (Long) -> Unit = {},
) : Projection<MutableList<Long>> {
    override fun initial(): MutableList<Long> = ArrayList()

    override fun apply(state: MutableList<Long>, record: LogRecord, ctx: FoldContext): MutableList<Long> {
        onApply(record.seq)
        state += record.seq
        return state
    }

    override fun encode(state: MutableList<Long>): JsonElement = JsonArray(state.map { JsonPrimitive(it) })

    override fun decode(json: JsonElement): MutableList<Long> = json.jsonArray.mapTo(ArrayList()) { it.jsonPrimitive.long }
}

/**
 * Appends [turns] turns, numbered from [first]: each a span with a message, a tool result naming a blob, a message
 * referring to the first one and its `run.finished`, then a fact outside any span. Flushes at the end when [flush].
 */
internal fun ThreadLog.appendToyTurns(turns: Int, first: Int = 1, flush: Boolean = true) {
    for (turn in first until first + turns) {
        val span = SpanRef("span-$turn", "turn-$turn")
        append(RecordType.RUN_STARTED, obj("kind" to "MODEL", "attempt" to 1), span)
        val message = append(RecordType.MESSAGE, obj("origin" to "INPUT", "text" to "turn $turn"), span)
        val sha = putBlob("picture of turn $turn".toByteArray(), "application/octet-stream")
        append(RecordType.TOOL_RESULT, obj("callId" to "c$turn", "blob" to sha, "ok" to true), span)
        append(RecordType.MESSAGE, obj("origin" to "ROUND", "ref" to message.seq), span)
        append(RecordType.RUN_FINISHED, obj("status" to "COMPLETED"), span)
        append(RecordType.FACT, obj("ns" to "toy", "kind" to "between", "body" to obj("turn" to turn)))
    }
    if (flush) flushNow()
}

/** [projection]'s live state on [this], encoded. */
internal fun <S : Any> ThreadLog.encoded(projection: Projection<S>): String = read(projection) { projection.encode(it).toString() }

/** [projection]'s state folded from record 0 over everything [this] holds, encoded. */
internal fun ThreadLog.scratch(projection: Projection<*>): String =
    ProjectionTestHarness.fold(all(), projection, threadId, ::readBlob)
