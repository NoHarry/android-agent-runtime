@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.Field
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RecordSamples
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ValueCodec
import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import java.lang.reflect.Modifier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The public mirror of the record catalogue (`docs/design/log-as-source-detail.md` 1.12, section 9), kept complete as
 * `logCatalogCheck` keeps the catalogue: every record type has its [SessionEventType] by wire name and its
 * [SessionEventPayload] subclass, every declared field of every type (nested ones included) is a property of the same
 * name there and nothing else is, and every sample record of the catalogue, all fields set or only the required ones,
 * round-trips: its public payload written back by the codec's declarations is the record's `data`.
 */
class PublicEventsTest {
    @Test
    fun everyRecordTypeHasItsPublicTypeByName() {
        val public = SessionEventType.entries.filter { it != SessionEventType.UNKNOWN }
        assertEquals(RecordType.entries.map { it.name to it.wireName }, public.map { it.name to it.wireName })
        RecordType.entries.forEach { assertEquals(it.name, SessionEventType.of(it.wireName).name) }
        assertEquals(SessionEventType.UNKNOWN, SessionEventType.of("plugin.newer"))
    }

    @Test
    fun everyRecordTypeHasOnePayloadClassAndEveryClassOneType() {
        val subclasses = SessionEventPayload::class.java.declaredClasses.filter {
            SessionEventPayload::class.java.isAssignableFrom(it) && it != SessionEventPayload::class.java
        }.toSet()
        val mirrored = RecordSamples.full.associate { it.type to mirror(it).javaClass }
        assertEquals(RecordType.entries.toSet(), mirrored.keys)
        assertEquals(RecordType.entries.size, mirrored.values.toSet().size)
        assertEquals(subclasses - SessionEventPayload.Unknown::class.java, mirrored.values.toSet())
    }

    @Test
    fun everyFieldOfTheCatalogueHasItsPropertyAndRoundTrips() {
        for (payload in RecordSamples.full + RecordSamples.minimal) {
            val data = RecordCodecs.encode(payload)
            val written = write(mirror(payload), RecordCodecs.codec(payload.type), payload.type.wireName)
            assertEquals(payload.type.wireName, data, written)
        }
    }

    @Test
    fun theEnvelopeIsTheRecords() {
        val record = LogRecord(9, 1_234, RecordType.RUN_STATUS.wireName, "span-1", "turn-1", listOf(3, 4), false, RecordCodecs.encode(RecordSamples.full.first { it.type == RecordType.RUN_STATUS }))
        val event = PublicEvents.of("thread-1", record, BlobSource.NONE) { null }
        assertEquals(cc.noharry.agent.spi.SessionEvent.SCHEMA_VERSION, event.schemaVersion)
        assertEquals(listOf("thread-1", 9L, 1_234L, SessionEventType.RUN_STATUS, "span-1", "turn-1", listOf(3L, 4L), false),
            listOf(event.threadId, event.seq, event.recordedAtEpochMillis, event.type, event.spanId, event.turnId, event.causes, event.ignorable))
    }

    @Test
    fun anIgnorableRecordOfAnUnknownTypeIsUnknownWithItsPayload() {
        val data = Json.parseToJsonElement("""{"n":1.50,"s":"x"}""") as JsonObject
        val event = PublicEvents.of("t", LogRecord(4, 0, "plugin.newer", ignorable = true, data = data), BlobSource.NONE) { null }
        assertEquals(SessionEventType.UNKNOWN, event.type)
        assertEquals(
            SessionEventPayload.Unknown("plugin.newer", SessionJson.Object(mapOf("n" to SessionJson.Number("1.50"), "s" to SessionJson.Text("x")))),
            event.payload,
        )
    }

    @Test
    fun aMessagesReferenceIsTheValueOfTheRecordItNames() {
        val message = mirror(RecordSamples.full.first { it.type == RecordType.MESSAGE }) as SessionEventPayload.Message
        assertEquals(SessionEventPayload.Text(TOOL_RESULT.content, 7), message.m.content)
        assertEquals(SessionEventPayload.Text(TOOL_CALL.arguments, 5), message.m.args)
        assertEquals(null, message.m.reasoning?.ref)
    }

    @Test
    fun aMessageReferenceCannotReadAnotherSpanOrALaterRecord() {
        val payload = RecordSamples.full.first { it.type == RecordType.MESSAGE }
        val record = LogRecord(10, 1_000, payload.type.wireName, span = "current", data = RecordCodecs.encode(payload))
        org.junit.Assert.assertThrows(cc.noharry.agent.runtime.log.records.RecordFormatException::class.java) {
            PublicEvents.of("t", record, BlobSource.NONE) { seq -> referred(seq)?.copy(span = "other") }
        }
        org.junit.Assert.assertThrows(cc.noharry.agent.runtime.log.records.RecordFormatException::class.java) {
            PublicEvents.of("t", record.copy(seq = 5), BlobSource.NONE) { seq -> referred(seq)?.copy(span = "current") }
        }
    }

    @Test
    fun aLongStringIsReadBackFromItsBlob() {
        val text = "长".repeat(20_000)
        val bytes = text.toByteArray(Charsets.UTF_8)
        val sha = sha256Hex(bytes)
        val data = JsonObject(mapOf("title" to JsonObject(mapOf("\$blob" to JsonPrimitive(sha), "n" to JsonPrimitive(bytes.size))), "source" to JsonPrimitive("AUTO")))
        val event = PublicEvents.of("t", LogRecord(1, 0, RecordType.THREAD_TITLE.wireName, data = data), BlobSource { if (it == sha) bytes else null }) { null }
        assertEquals(SessionEventPayload.ThreadTitle(text, "AUTO"), event.payload)
    }

    private fun mirror(payload: RecordPayload): SessionEventPayload {
        val record = LogRecord(10, 1_000, payload.type.wireName, ignorable = payload.type.ignorable, data = RecordCodecs.encode(payload))
        return PublicEvents.of("thread-1", record, BlobSource.NONE, ::referred).payload
    }

    /** The records the samples' references name: seq 7 a tool result, seq 5 a call. */
    private fun referred(seq: Long): LogRecord? = when (seq) {
        7L -> LogRecord(7, 0, RecordType.TOOL_RESULT.wireName, data = RecordCodecs.encode(TOOL_RESULT))
        5L -> LogRecord(5, 0, RecordType.TOOL_CALL.wireName, data = RecordCodecs.encode(TOOL_CALL))
        else -> null
    }

    /** [value], a public class mirroring [shape], written back through the shape's declared fields. */
    private fun write(value: Any, shape: Shape<*>, path: String): JsonObject {
        val properties = value.javaClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.associateBy { it.name }
        assertEquals("$path: the public properties", shape.fields.map { publicName(it.name) }.toSet(), properties.keys)
        val out = LinkedHashMap<String, JsonElement>()
        for (field in shape.fields) {
            val property = properties.getValue(publicName(field.name)).apply { isAccessible = true }
            element(property.get(value), field, "$path.${field.name}")?.let { out[field.name] = it }
        }
        return JsonObject(out)
    }

    private fun element(value: Any?, field: Field<*>, path: String): JsonElement? {
        if (value == null) return null.also { assertTrue("$path is required", field.optional) }
        if (field.array) {
            val list = value as List<*>
            return if (list.isEmpty() && field.optional) null else JsonArray(list.mapIndexed { index, item -> value(checkNotNull(item), field.codec, "$path[$index]") })
        }
        if (field.optional && field.codec.typeName == "boolean" && value == false) return null
        if (field.codec.typeName.startsWith("map(")) {
            @Suppress("UNCHECKED_CAST") val map = value as Map<String, String>
            return if (map.isEmpty() && field.optional) null else JsonObject(map.toSortedMap().mapValues { JsonPrimitive(it.value) })
        }
        return value(value, field.codec, path)
    }

    private fun value(value: Any, codec: ValueCodec<*>, path: String): JsonElement {
        codec.shape?.let { return write(value, it, path) }
        return when (value) {
            is SessionEventPayload.Text -> value.ref?.let { JsonObject(mapOf("\$ref" to JsonPrimitive(it))) } ?: JsonPrimitive(value.value)
            is SessionJson -> json(value)
            is SessionAttachmentRef -> error("$path: an attachment is a declared object")
            is String -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            else -> error("$path: ${value.javaClass}")
        }
    }

    private fun json(value: SessionJson): JsonElement = when (value) {
        SessionJson.Null -> JsonNull
        is SessionJson.Bool -> JsonPrimitive(value.value)
        is SessionJson.Number -> Json.parseToJsonElement(value.literal)
        is SessionJson.Text -> JsonPrimitive(value.value)
        is SessionJson.Array -> JsonArray(value.values.map(::json))
        is SessionJson.Object -> JsonObject(value.values.mapValues { json(it.value) })
    }

    private fun publicName(field: String): String = RENAMED[field] ?: field

    private companion object {
        /** The catalogue's names that are not Kotlin property names: UsageJson's `in` and `out`. */
        val RENAMED = mapOf("in" to "input", "out" to "output")
        val TOOL_RESULT = RecordSamples.full.first { it.type == RecordType.TOOL_RESULT } as ToolResultRecord
        val TOOL_CALL = RecordSamples.full.first { it.type == RecordType.TOOL_CALL } as ToolCallRecord
    }
}
