package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.LogFixture
import cc.noharry.agent.runtime.log.MemoryDriver
import cc.noharry.agent.runtime.log.all
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.flushNow
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** References in a message's `m` (`docs/design/log-as-source-detail.md` 1.5) and `m` as a `ModelMessage`. */
class MessageRefsTest {
    private val fixture = LogFixture(MemoryDriver)

    @After
    fun close() = fixture.close()

    @Test
    fun referencesNameTheFieldsTheyRepeatAndResolveToThem() {
        val log = fixture.logs.create(LogFixture.THREAD, created())
        val input = log.append(UserMessageRecord("open the window"))
        val reasoning = log.append(ModelBlockRecord(9, 0, BlockKind.REASONING, text = "The person wants air."))
        val call = log.append(ToolCallRecord(9, 1, "call_1", name = "window", arguments = """{"open":true}"""))
        val result = log.append(ToolResultRecord("call_1", "window", "opened", ok = true, durationMs = 3))
        val steer = log.append(InputReceivedRecord("req-1", "only halfway"))
        val callMessage = ModelMessage(
            "assistant", "", toolCallId = "call_1", toolName = "window", toolArgumentsJson = """{"open":true}""",
            reasoningContent = "The person wants air.",
        )
        val written = listOf(
            message(ModelMessage("user", "open the window")).referring(RefField.CONTENT, input.seq, "open the window"),
            message(callMessage).referring(RefField.ARGS, call.seq, """{"open":true}""").referring(RefField.REASONING, reasoning.seq, "The person wants air."),
            message(ModelMessage("tool", "opened", toolCallId = "call_1", toolName = "window")).referring(RefField.CONTENT, result.seq, "opened"),
            message(ModelMessage("user", "only halfway")).referring(RefField.CONTENT, steer.seq, "only halfway"),
        )
        written.forEach { log.append(MessageRecord(MessageOrigin.ROUND, it)) }
        log.flushNow()

        assertTrue(written.all { it.hasRefs })
        assertEquals(LoggedText.Ref(call.seq), written[1].args)
        assertEquals("""{"${'$'}ref":${result.seq}}""", LoggedText.Ref(result.seq).toJson().toString())
        val reopened = fixture.reopen().open(LogFixture.THREAD)!!
        val records = reopened.all()
        val messages = records.takeLast(4).map { (it.payload(reopened.blobSource) as MessageRecord).m }
        assertEquals(written, messages)
        val resolved = messages.map { it.resolve({ seq -> records[seq.toInt()] }, reopened.blobSource) }
        assertEquals(
            listOf(ModelMessage("user", "open the window"), callMessage, ModelMessage("tool", "opened", toolCallId = "call_1", toolName = "window"), ModelMessage("user", "only halfway")),
            resolved.map { m -> m.toModelMessage { error("no images") } },
        )
    }

    @Test
    fun aValueIsReferredToOnlyWhenEqual() {
        val logged = message(ModelMessage("tool", "opened")).referring(RefField.CONTENT, 4, "opened ")

        assertEquals(LoggedText.Inline("opened"), logged.content)
        assertFalse(logged.hasRefs)
        assertSame(logged, logged.resolve({ error("not read") }, BlobSource.NONE))
        assertEquals(LoggedText.Ref(4), LoggedText.of("x", 4, "x"))
        assertEquals(LoggedText.Inline("x"), LoggedText.of("x", 4, "y"))
    }

    @Test
    fun aReferenceToARecordWithoutThatFieldDoesNotResolve() {
        val record = LogRecord(2, 1, "tool.call", data = RecordCodecs.encode(ToolCallRecord(1, 0, "c", name = "n", arguments = "{}")))
        val block = LogRecord(3, 1, "model.block", data = RecordCodecs.encode(ModelBlockRecord(1, 0, BlockKind.TEXT)))

        assertEquals("{}", MessageRefs.value(RefField.ARGS, record, BlobSource.NONE))
        assertThrows(RecordFormatException::class.java) { MessageRefs.value(RefField.CONTENT, record, BlobSource.NONE) }
        assertThrows(RecordFormatException::class.java) { MessageRefs.value(RefField.REASONING, block, BlobSource.NONE) }
        val unresolved = LoggedMessage("tool", LoggedText.Ref(2))
        assertThrows(IllegalStateException::class.java) { unresolved.toModelMessage { error("no images") } }
    }

    @Test
    fun aModelMessageSurvivesTheLoggedForm() {
        val image = ModelImage(byteArrayOf(9, 8, 7), "image/jpeg", "/w/a.jpg", "high")
        val messages = listOf(
            ModelMessage("user", "look", images = listOf(image)),
            ModelMessage(
                "assistant", "x", toolCallId = "", toolName = "t", toolArgumentsJson = "", thinkingSignature = "s",
                toolAdditions = listOf("a", "b"), assistantText = "said", reasoningContent = "",
            ),
        )
        val blobs = BlobSource { image.bytes }

        messages.forEach { message ->
            val logged = LoggedMessage.of(message, LoggedImage::describe)
            val back = LoggedMessage.decode(LoggedMessage.encode(logged)).toModelMessage { it.toModelImage(blobs) }
            assertEquals(message, back)
        }
    }

    private fun message(message: ModelMessage) = LoggedMessage.of(message) { error("no images") }

    private fun created() =
        ThreadCreatedRecord(LogFixture.THREAD, LogFixture.START_MILLIS, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))
}
