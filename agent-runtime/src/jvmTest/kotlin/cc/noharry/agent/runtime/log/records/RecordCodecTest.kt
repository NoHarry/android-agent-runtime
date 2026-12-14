package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.BLOB_STRING_BYTES
import cc.noharry.agent.runtime.log.DecodedRow
import cc.noharry.agent.runtime.log.LogCodec
import cc.noharry.agent.runtime.log.LogFixture
import cc.noharry.agent.runtime.log.MemoryDriver
import cc.noharry.agent.runtime.log.all
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.LongStrings
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.flushNow
import cc.noharry.agent.runtime.log.obj
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every record type's payload class and codec (`docs/design/log-as-source-detail.md` 1.5, 1.12). */
class RecordCodecTest {
    private val fixtures = ArrayList<LogFixture>()

    private fun fixture(): LogFixture = LogFixture(MemoryDriver).also { fixtures += it }

    @After
    fun closeFixtures() = fixtures.forEach { it.close() }

    @Test
    fun theSamplesCoverEveryRecordType() {
        assertEquals(RecordType.entries.toSet(), RecordSamples.full.map { it.type }.toSet())
        assertEquals(RecordType.entries.size, RecordSamples.full.size)
        assertEquals(RecordType.entries.toList(), RecordCodecs.all.map { it.type })
    }

    @Test
    fun everyPayloadRoundTripsToIdenticalBytes() {
        (RecordSamples.full + RecordSamples.minimal).forEachIndexed { index, payload ->
            val data = RecordCodecs.encode(payload)
            val row = LogCodec.row(1, LogRecord(index.toLong(), 1, payload.type.wireName, data = data))

            val read = (LogCodec.read(row) as DecodedRow.Record).record
            val decoded = RecordCodecs.decode(read)

            assertEquals(payload.type.wireName, payload, decoded)
            assertEquals(payload.type.wireName, row, LogCodec.row(1, read.copy(data = RecordCodecs.encode(decoded!!))))
        }
    }

    @Test
    fun everyPayloadReadsBackFromDiskAsAppended() {
        val fixture = fixture()
        val created = fixture.logs.create(LogFixture.THREAD, created(LogFixture.THREAD))
        val appended = (RecordSamples.full + RecordSamples.minimal)
            .filter { it.type != RecordType.THREAD_CREATED && it.type != RecordType.HOST_CREATED }
            .map { payload -> created.append(payload) to payload }
        created.flushNow()

        val log = fixture.reopen().open(LogFixture.THREAD)!!
        assertEquals(created(LogFixture.THREAD), log.records(to = 0).toList().single().payload())
        val read = log.all(from = 1)
        assertEquals(appended.size, read.size)
        appended.zip(read).forEach { (written, record) ->
            assertEquals(written.first, record)
            assertEquals(written.second, record.payload(log.blobSource))
        }
        assertEquals(appended.map { LogCodec.row(log.logId, it.first) }, read.map { LogCodec.row(log.logId, it) })
    }

    @Test
    fun theHostStreamsFirstRecordIsHostCreated() {
        val fixture = fixture()
        val host = fixture.logs.host()

        assertEquals(HostCreatedRecord(LogFixture.START_MILLIS), host.all().single().payload())
    }

    @Test
    fun longStringsAreReadBackFromTheirBlobs() {
        val fixture = fixture()
        val log = fixture.logs.create(LogFixture.THREAD, created(LogFixture.THREAD))
        val long = "x".repeat(BLOB_STRING_BYTES + 1)
        val body = obj("text" to long, "list" to listOf(long))
        val payloads = listOf(
            ToolResultRecord("c", "n", long, ok = true, durationMs = 1),
            FactRecord("plans", "note", body = body),
            MessageRecord(MessageOrigin.ROUND, LoggedMessage("tool", LoggedText.Inline(long), args = LoggedText.Inline(long))),
        )
        val records = payloads.map { log.append(it) }
        log.flushNow()

        records.zip(payloads).forEach { (record, payload) ->
            assertTrue(record.data.toString(), LongStrings.BLOB_KEY in record.data.toString())
            assertEquals(payload, record.payload(log.blobSource))
            val stored = LongStrings.extract(RecordCodecs.encode(payload)) { _, _ -> }
            assertEquals(LogCodec.row(1, record), LogCodec.row(1, record.copy(data = stored)))
            assertThrows(RecordFormatException::class.java) { record.payload(BlobSource.NONE) }
        }
        val reopened = fixture.reopen().open(LogFixture.THREAD)!!
        assertEquals(payloads, reopened.all(from = 1).map { it.payload(reopened.blobSource) })
    }

    @Test
    fun imagesAreBlobsOfTheLog() {
        val fixture = fixture()
        val log = fixture.logs.create(LogFixture.THREAD, created(LogFixture.THREAD))
        val image = cc.noharry.agent.spi.model.ModelImage(byteArrayOf(1, 2, 3, 4), "image/png", "/w/shot.png", "low")

        val logged = log.putImage(image)
        log.append(UserMessageRecord("look", parts = listOf(InputPart.Image(logged))))
        log.flushNow()

        assertEquals(LoggedImage.describe(image), logged)
        val reopened = fixture.reopen().open(LogFixture.THREAD)!!
        val part = (reopened.all().last().payload(reopened.blobSource) as UserMessageRecord).parts.single() as InputPart.Image
        val back = part.image.toModelImage(reopened.blobSource)
        assertTrue(back.bytes.contentEquals(image.bytes))
        assertEquals(image.copy(bytes = back.bytes), back)
    }

    @Test
    fun anUnknownIgnorableTypeHasNoPayload() {
        val record = LogRecord(3, 1, "plugin.newer", ignorable = true, data = obj("a" to 1))

        assertNull(record.payload())
    }

    @Test
    fun fieldsANewerBuildAddedAreIgnored() {
        val data = JsonObject(RecordCodecs.encode(InputDroppedRecord("r", "GONE")) + ("since" to JsonPrimitive(7)))

        assertEquals(InputDroppedRecord("r", "GONE"), InputDroppedRecord.decode(data))
    }

    @Test
    fun aPayloadThatIsNotItsTypesDoesNotDecode() {
        val cases = listOf(
            RecordType.INPUT_DROPPED to """{"requestId":"r"}""",
            RecordType.INPUT_CONSUMED to """{"requestId":"r","request":"5"}""",
            RecordType.INPUT_CONSUMED to """{"requestId":"r","request":5.5}""",
            RecordType.MODEL_BLOCK to """{"request":1,"index":0,"kind":"PICTURE"}""",
            RecordType.TOOL_STARTED to """{"callId":"c","name":"n","source":"BACKEND","readOnly":"yes"}""",
            RecordType.MESSAGE to """{"origin":"INPUT","m":{"role":"user","content":{"${'$'}ref":-1}}}""",
            RecordType.REQUEST_HEADER to """{"reason":"INITIAL","system":[{}],"tools":[],"imageView":{"enabled":true,"keepNewest":1},"wire":""}""",
            RecordType.HISTORY_EDIT to """{"op":"REPLACE","from":"7.x","reason":"TRIM"}""",
            RecordType.FACT to """{"ns":"a","kind":"b","body":[]}""",
        )
        cases.forEach { (type, data) ->
            val record = LogRecord(9, 1, type.wireName, data = Json.parseToJsonElement(data) as JsonObject)
            assertThrows(data, RecordFormatException::class.java) { record.payload() }
        }
    }

    @Test
    fun aJsonValueShapedLikeABlobReferenceIsRefused() {
        val reference = LongStrings.reference("e".repeat(64), 3)

        assertThrows(IllegalArgumentException::class.java) {
            RecordCodecs.encode(FactRecord("app", "note", body = obj("x" to reference)))
        }
    }

    @Test
    fun optionalValuesAreLeftOutAndEmptyOnesKept() {
        val data = RecordCodecs.encode(ToolCallRecord(1, 0, "c", name = "", arguments = ""))
        val message = RecordCodecs.encode(MessageRecord(MessageOrigin.INPUT, LoggedMessage("user", LoggedText.Inline(""), toolCallId = "")))

        assertEquals("""{"request":1,"index":0,"callId":"c","name":"","arguments":""}""", data.toString())
        assertEquals("""{"origin":"INPUT","m":{"role":"user","content":"","toolCallId":""}}""", message.toString())
    }

    private fun created(id: String) =
        ThreadCreatedRecord(id, LogFixture.START_MILLIS, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))
}
