package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.Projection
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.Values
import java.util.TreeMap
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** A keyed fact's place in its log. */
internal data class FactKey(val ns: String, val kind: String, val key: String) : Comparable<FactKey> {
    override fun compareTo(other: FactKey): Int = compareValuesBy(this, other, FactKey::ns, FactKey::kind, FactKey::key)
}

/** P10's state: the seq of the first fact of each key ([FactKey]) in the log. */
internal class FactsState {
    internal val keyed = TreeMap<FactKey, Long>()

    /** The seq of the first fact keyed [key]; null when the log has none. */
    fun seqOf(key: FactKey): Long? = keyed[key]
}

/**
 * P10, the fact index (`docs/design/log-as-source-detail.md` 3.3, 6.3), of a thread's log or the host stream: within a
 * log `(namespace, kind, key)` names one fact, the first appended, whose seq a repeated append with the same key returns
 * without writing anything.
 */
internal object FactsProjection : Projection<FactsState> {
    override val id: String = "facts"
    override val version: Int = 1

    override fun initial(): FactsState = FactsState()

    override fun apply(state: FactsState, record: LogRecord, ctx: FoldContext): FactsState {
        if (record.recordType != RecordType.FACT) return state
        val (ns, kind, key) = try {
            FactRecord.decodeKey(record, BlobSource { ctx.blob(it) })
        } catch (e: RuntimeException) {
            // D10: an unreadable ignorable fact must not prevent opening or folding the log.
            if (record.ignorable) return state else throw e
        }
        if (key == null) return state
        state.keyed.putIfAbsent(FactKey(ns, kind, key), record.seq)
        return state
    }

    override fun encode(state: FactsState): JsonElement = StateShape.encode(state)

    override fun decode(json: JsonElement): FactsState =
        StateShape.decode(json as? JsonObject ?: throw RecordFormatException("a facts state is an object"))

    private object Keyed : Shape<Pair<FactKey, Long>>() {
        private val ns = required("ns", Values.STRING)
        private val kind = required("kind", Values.STRING)
        private val key = required("key", Values.STRING)
        private val seq = required("seq", Values.LONG)

        override fun write(value: Pair<FactKey, Long>, out: FieldWriter) {
            out[ns] = value.first.ns
            out[kind] = value.first.kind
            out[key] = value.first.key
            out[seq] = value.second
        }

        override fun read(fields: FieldReader) = FactKey(fields[ns], fields[kind], fields[key]) to fields[seq]
    }

    private object StateShape : Shape<FactsState>() {
        private val keyed = optionalList("keyed", Keyed.asValue)

        override fun write(value: FactsState, out: FieldWriter) {
            out[keyed] = value.keyed.entries.map { it.key to it.value }
        }

        override fun read(fields: FieldReader) = FactsState().apply { fields[this@StateShape.keyed].forEach { (key, seq) -> keyed[key] = seq } }
    }
}
