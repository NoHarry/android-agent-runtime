package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.HistoryState
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.create
import cc.noharry.agent.runtime.log.records.putImage
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import org.junit.Assert.assertEquals

/**
 * Writes a thread's log as the loop will (`docs/design/log-as-source-detail.md` 2.3): spans, header records before a
 * request, `message` records and edits, all appended to a store with P1 registered. [span] is the span appends go to.
 */
internal class HistoryLog(val log: ThreadLog) {
    var span: SpanRef? = null
    var header: RequestHeader? = null
        private set

    val blobs: BlobSource get() = log.blobSource

    fun append(payload: RecordPayload): LogRecord = log.append(payload, span)

    fun start(span: String, continues: String? = null): LogRecord {
        this.span = SpanRef(span, "turn-$span")
        return append(RunStartedRecord(RunKind.MODEL, 1, continues = continues, approvalPolicy = ApprovalPolicy.ASK))
    }

    fun finish(): LogRecord = append(RunFinishedRecord(TurnStatus.COMPLETED, "done", rounds = 1, toolCalls = 0, usage = LoggedUsage()))
        .also { span = null }

    /** Appends what turns the header in force into [wanted], if anything. */
    fun header(wanted: RequestHeader, fallback: Boolean = false): LogRecord? {
        val record = RequestHeaders.changes(header, wanted, fallback)?.let(::append)
        header = wanted
        return record
    }

    /** Appends [message] as a `message` record, its images stored as blobs. */
    fun message(message: ModelMessage, origin: MessageOrigin = MessageOrigin.ROUND, refer: (LoggedMessage) -> LoggedMessage = { it }): LogRecord =
        append(MessageRecord(origin, refer(LoggedMessage.of(message, log::putImage))))

    /** P1's state as the log holds it now; read under the log's lock and not kept past it. */
    fun <R> state(block: (HistoryState) -> R): R = log.read(HistoryProjection, block)

    /** The surface as model messages now. */
    fun surface(): List<ModelMessage> = state { it.messages(blobs) }
}

/** A store with P1 registered, on [driver]. */
internal fun historyFixture(driver: StoreDriver = MemoryDriver): LogFixture =
    LogFixture(driver, LogFixture.QUICK, registered = { listOf(HistoryProjection) })

/** A thread with a well-formed record 0. */
internal fun LogFixture.historyLog(threadId: String = LogFixture.THREAD): HistoryLog = HistoryLog(
    logs.create(threadId, ThreadCreatedRecord(threadId, LogFixture.START_MILLIS, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))),
)

/**
 * s1 asks a question and waits; a recorded turn r1 (its message with a picture) comes in; s2 continues s1 with the
 * answer: one run with another run's node between its own.
 */
internal fun LogFixture.interruptedRun(): HistoryLog {
    val history = historyLog()
    history.start("s1")
    history.message(ModelMessage("user", "book a table"), MessageOrigin.INPUT)
    history.message(ModelMessage("assistant", "", toolCallId = "q", toolName = "ask", toolArgumentsJson = """{"question":"when?"}"""))
    history.message(ModelMessage("tool", """{"ok":true,"waitingForUser":true}""", toolCallId = "q", toolName = "ask"))
    history.finish()
    history.span = SpanRef("r1", "turn-r1")
    history.append(RunStartedRecord(RunKind.RECORDED, 1, approvalPolicy = ApprovalPolicy.ASK))
    history.message(ModelMessage("user", "(豆包) what's the weather", images = listOf(image(9))), MessageOrigin.EXTERNAL)
    history.finish()
    history.start("s2", continues = "s1")
    history.message(ModelMessage("user", "at eight"), MessageOrigin.ANSWER)
    return history
}

/** A header as the loop's requests have it: the base prompt, the run's suffix, these tools. */
internal fun header(
    tools: List<ModelTool> = listOf(tool("read_file"), tool("finish")),
    parts: List<String> = listOf("You are a helpful agent.", "Context: today is Sunday."),
    imageView: ImageViewJson = ImageViewJson(enabled = true, keepNewest = 3),
) = RequestHeader(parts, tools, null, "agent-runtime:thread", null, imageView, "test-client stream=true")

internal fun tool(name: String, schema: String = """{"type":"object","properties":{}}""", description: String = "", deferred: Boolean = false) =
    ModelTool(name, schema, deferred, description)

/** An image of [size] bytes, distinct by [seed]. */
internal fun image(seed: Int, size: Int = 8, path: String = "/workspace/$seed.png"): ModelImage =
    ModelImage(ByteArray(size) { (seed * 31 + it).toByte() }, "image/png", path)

/** Asserts two requests have the same canonical bytes (2.1). */
internal fun assertSameRequest(expected: ModelRequest, actual: ModelRequest) {
    assertEquals(ModelRequestCodec.canonical(expected).decodeToString(), ModelRequestCodec.canonical(actual).decodeToString())
}

/** Asserts two lists of messages are the same, images by their bytes (2.1). */
internal fun assertSameMessages(expected: List<ModelMessage>, actual: List<ModelMessage>) =
    assertSameRequest(ModelRequest(expected), ModelRequest(actual))

/** Records in memory, without a store: for checks that need no blobs and no durability. */
internal class RecordBook {
    val records = ArrayList<LogRecord>()

    fun append(payload: RecordPayload, span: SpanRef?): LogRecord =
        LogRecord(records.size.toLong(), 0, payload.type.wireName, span?.span, span?.turn, data = RecordCodecs.encode(payload))
            .also { records += it }
}
