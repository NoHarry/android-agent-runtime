@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.BlobRefs
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.MessageRefs
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RefField
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The public mirror of the log's records (`docs/design/log-as-source-detail.md` 1.12, section 9): a [LogRecord] as a
 * [SessionEvent], its payload the [SessionEventPayload] of its type with every field of the catalogue under its name.
 * This is the one mapping; `PublicEventsTest` checks every catalogued type and field round-trips through it.
 */
internal object PublicEvents {
    /**
     * [record] of [threadId]'s log; strings stored as blobs are read from [blobs], and a message's reference to an
     * earlier record is resolved with [record] (`refs`), which gives that record of the same log.
     */
    fun of(threadId: String, record: LogRecord, blobs: BlobSource, refs: (Long) -> LogRecord?): SessionEvent {
        val type = record.recordType?.let { SessionEventType.of(it.wireName) } ?: SessionEventType.UNKNOWN
        val data = try {
            BlobRefs.resolveAll(record.data, blobs) as JsonObject
        } catch (e: RuntimeException) {
            if (!record.ignorable) throw e
            return SessionEvent(
                threadId = threadId,
                seq = record.seq,
                recordedAtEpochMillis = record.at,
                type = SessionEventType.UNKNOWN,
                spanId = record.span,
                turnId = record.turn,
                causes = record.cause,
                ignorable = true,
                payload = SessionEventPayload.Unknown(record.type, json(record.data)),
            )
        }
        val (effectiveType, payload) = try {
            if (type == SessionEventType.UNKNOWN) {
                SessionEventType.UNKNOWN to SessionEventPayload.Unknown(record.type, json(data))
            } else {
                type to payload(type, Fields(data), Refs(record, blobs, refs))
            }
        } catch (e: RecordFormatException) {
            if (record.ignorable) {
                SessionEventType.UNKNOWN to SessionEventPayload.Unknown(record.type, json(data))
            } else {
                throw RecordFormatException("${record.type} at seq ${record.seq}: ${e.message}", e)
            }
        }
        return SessionEvent(
            threadId = threadId,
            seq = record.seq,
            recordedAtEpochMillis = record.at,
            type = effectiveType,
            spanId = record.span,
            turnId = record.turn,
            causes = record.cause,
            ignorable = record.ignorable,
            payload = payload,
        )
    }

    /** [element] as a [SessionJson], numbers keeping their literal text. */
    fun json(element: JsonElement): SessionJson = when (element) {
        is JsonNull -> SessionJson.Null
        is JsonPrimitive -> when {
            element.isString -> SessionJson.Text(element.content)
            element.content == "true" -> SessionJson.Bool(true)
            element.content == "false" -> SessionJson.Bool(false)
            else -> SessionJson.Number(element.content)
        }
        is JsonArray -> SessionJson.Array(element.map(::json))
        is JsonObject -> SessionJson.Object(element.mapValuesTo(LinkedHashMap()) { (_, value) -> json(value) })
    }

    private fun payload(type: SessionEventType, f: Fields, refs: Refs): SessionEventPayload =
        PublicPayloads.thread(type, f) ?: PublicPayloads.input(type, f) ?: PublicPayloads.model(type, f)
            ?: PublicPayloads.surface(type, f, refs) ?: PublicPayloads.tools(type, f) ?: PublicPayloads.interaction(type, f)
            ?: PublicPayloads.host(type, f) ?: throw RecordFormatException("no mirror for ${type.wireName}")
}

/** Resolves a message field's reference to the record that holds its value. */
internal class Refs(private val current: LogRecord, private val blobs: BlobSource, private val record: (Long) -> LogRecord?) {
    fun text(field: RefField, element: JsonElement): SessionEventPayload.Text {
        val read = LoggedText.read(element, blobs)
        return when (read) {
            is LoggedText.Inline -> SessionEventPayload.Text(read.text)
            is LoggedText.Ref -> {
                val named = record(read.seq) ?: throw RecordFormatException("the record ${read.seq} a reference names is missing")
                if (named.seq >= current.seq || named.span != current.span) {
                    throw RecordFormatException("a message reference must name an earlier record of its span")
                }
                SessionEventPayload.Text(MessageRefs.value(field, named, blobs), read.seq)
            }
        }
    }
}

/** A payload object's fields by the catalogue's names; a field that is missing or of another JSON type fails the read. */
internal class Fields(internal val obj: JsonObject) {
    private fun primitive(key: String): JsonPrimitive? = when (val value = obj[key]) {
        null -> null
        is JsonPrimitive -> value.takeUnless { it is JsonNull }
        else -> throw RecordFormatException("$key: not a JSON literal")
    }

    fun strOrNull(key: String): String? = primitive(key)?.let { if (it.isString) it.content else throw RecordFormatException("$key: not a string") }

    fun str(key: String): String = strOrNull(key) ?: throw RecordFormatException("$key: missing")

    fun longOrNull(key: String): Long? =
        primitive(key)?.let { if (it.isString) null else it.content.toLongOrNull() ?: throw RecordFormatException("$key: not a number") }

    fun long(key: String): Long = longOrNull(key) ?: throw RecordFormatException("$key: missing")

    fun intOrNull(key: String): Int? = longOrNull(key)?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else throw RecordFormatException("$key: not an int") }

    fun int(key: String): Int = intOrNull(key) ?: throw RecordFormatException("$key: missing")

    fun boolOrNull(key: String): Boolean? = primitive(key)?.let {
        when {
            it.isString -> throw RecordFormatException("$key: not a boolean")
            it.content == "true" -> true
            it.content == "false" -> false
            else -> throw RecordFormatException("$key: not a boolean")
        }
    }

    fun bool(key: String): Boolean = boolOrNull(key) ?: throw RecordFormatException("$key: missing")

    /** A flag the log writes only when true. */
    fun flag(key: String): Boolean = boolOrNull(key) ?: false

    fun objOrNull(key: String): Fields? = obj[key]?.let { Fields(it as? JsonObject ?: throw RecordFormatException("$key: not an object")) }

    fun obj(key: String): Fields = objOrNull(key) ?: throw RecordFormatException("$key: missing")

    fun element(key: String): JsonElement = obj[key] ?: throw RecordFormatException("$key: missing")

    fun elementOrNull(key: String): JsonElement? = obj[key]

}
