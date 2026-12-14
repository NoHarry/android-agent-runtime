package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnError
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.ModelBlockRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.SearchJson
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelResponseMetadata
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** `BlockAssembler` (`docs/design/log-as-source-detail.md` 2.3): a response as it arrives, logged as blocks and calls. */
class BlockAssemblerTest {
    private val book = RecordBook()
    private val span = SpanRef("s1", "t1")
    private var now = 100L
    private var ids = 0
    private val assembler = BlockAssembler(REQUEST, { book.append(it, span) }, { now }, { "made-${ids++}" })

    @Test
    fun aResponseIsLoggedAsItsBlocksCallsAndResponse() {
        now = 130
        listOf(
            ModelEvent.ThinkingDelta("The person "), ModelEvent.ThinkingDelta("wants air.", "sig-1"), ModelEvent.ThinkingDelta("", "sig-2"),
            ModelEvent.UsageDelta(inputTokens = 900), ModelEvent.TextDelta("Opening "), ModelResponseMetadata("model-a-2026", "fp"),
            ModelEvent.TextDelta("it."), ModelEvent.ToolCall("call_1", "window", """{"open":true}"""),
            ModelEvent.ToolCall("call_1", "window", "{}"), ModelEvent.ToolCall("", "seat", "{}"),
            ModelEvent.SearchActivity("web", "weather", 2), ModelEvent.TextDelta(""), ModelEvent.ThinkingDelta("Done."),
            ModelEvent.UsageDelta(outputTokens = 40, cacheReadTokens = 512), ModelEvent.Completed,
        ).forEach { assembler.accept(it) }
        now = 400
        val response = assembler.end(ResponseStatus.COMPLETED, flushMs = 3)

        assertEquals(
            listOf(
                ModelBlockRecord(REQUEST, 0, BlockKind.REASONING, "The person wants air.", "sig-2"),
                ModelBlockRecord(REQUEST, 1, BlockKind.TEXT, "Opening it."),
                ToolCallRecord(REQUEST, 2, "call_1", name = "window", arguments = """{"open":true}"""),
                ToolCallRecord(REQUEST, 3, "made-0", "call_1", "window", "{}"),
                ToolCallRecord(REQUEST, 4, "made-1", "", "seat", "{}"),
                ModelBlockRecord(REQUEST, 5, BlockKind.SEARCH, search = SearchJson("web", "weather", 2)),
                ModelBlockRecord(REQUEST, 6, BlockKind.REASONING, "Done."),
                ModelResponseRecord(
                    REQUEST, ResponseStatus.COMPLETED, 7, usage = LoggedUsage(input = 900, output = 40, cacheRead = 512),
                    model = "model-a-2026", fingerprint = "fp", flushMs = 3, firstEventMs = 30, durationMs = 300,
                ),
            ),
            book.records.map { it.payload() },
        )
        assertEquals(response, book.records.last())
        assertEquals("The person wants air.Done.", assembler.reasoningText.toString())
        assertEquals("Opening it.", assembler.visibleText.toString())
        assertEquals("sig-2", assembler.signature)
        assertThrows(IllegalStateException::class.java) { assembler.accept(ModelEvent.TextDelta("late")) }
    }

    @Test
    fun aCutResponseLogsItsOpenBlockThenTheResponse() {
        assembler.accept(ModelEvent.TextDelta("Half"))
        assertEquals(0, assembler.openIndex)
        assembler.end(ResponseStatus.CANCELLED, TurnError("CANCELLED", "cut", recoverable = true))

        assertEquals(ModelBlockRecord(REQUEST, 0, BlockKind.TEXT, "Half"), book.records[0].payload())
        val response = book.records[1].payload() as ModelResponseRecord
        assertEquals(ResponseStatus.CANCELLED, response.status)
        assertEquals(1, response.blocks)
        assertNull(assembler.openIndex)
    }

    @Test
    fun aRoundsMessagesReferToTheResponsesRecords() {
        assembler.accept(ModelEvent.ThinkingDelta("why"))
        val call = assembler.accept(ModelEvent.ToolCall("c", "window", """{"open":true}""")) as ModelEvent.ToolCall
        assembler.accept(ModelEvent.ThinkingDelta("still open"))
        val message = LoggedMessage.of(
            ModelMessage("assistant", "", toolCallId = call.id, toolName = "window", toolArgumentsJson = """{"open":true}""", reasoningContent = "why"),
        ) { error("no images") }
        val other = LoggedMessage.of(ModelMessage("assistant", "", toolCallId = "c", toolArgumentsJson = "{}", reasoningContent = "why still open")) { error("no images") }

        assertEquals(LoggedText.Ref(1), assembler.referring(message).args)
        assertEquals(LoggedText.Ref(0), assembler.referring(message).reasoning)
        assertEquals(other, assembler.referring(other))
    }

    @Test
    fun randomStreamsReassembleFromTheirBlocks() {
        for (seed in listOf(20261115, 3, 5)) {
            val random = Random(seed)
            repeat(200) {
                val book = RecordBook()
                val assembler = BlockAssembler(REQUEST, { book.append(it, span) })
                val events = (0 until random.nextInt(30)).map { randomEvent(random) }
                val thinking = StringBuilder()
                val text = StringBuilder()
                val calls = ArrayList<ModelEvent.ToolCall>()
                events.forEach { event ->
                    when (val accepted = assembler.accept(event)) {
                        is ModelEvent.ThinkingDelta -> thinking.append(accepted.text)
                        is ModelEvent.TextDelta -> text.append(accepted.text)
                        is ModelEvent.ToolCall -> calls += accepted
                        else -> Unit
                    }
                }
                assembler.end(ResponseStatus.COMPLETED)
                val payloads = book.records.map { it.payload() }
                val blocks = payloads.filterIsInstance<ModelBlockRecord>()
                val logged = payloads.filterIsInstance<ToolCallRecord>()
                val indexes = payloads.dropLast(1).map { (it as? ModelBlockRecord)?.index ?: (it as ToolCallRecord).index }
                assertEquals(indexes.indices.toList(), indexes)
                assertEquals(indexes.size, (payloads.last() as ModelResponseRecord).blocks)
                assertEquals(thinking.toString(), blocks.filter { it.kind == BlockKind.REASONING }.joinToString("") { it.text.orEmpty() })
                assertEquals(text.toString(), blocks.filter { it.kind == BlockKind.TEXT }.joinToString("") { it.text.orEmpty() })
                assertEquals(calls.map { it.id }, logged.map { it.callId })
                assertEquals(calls.map { it.id }.distinct(), calls.map { it.id })
                assertEquals(events.filterIsInstance<ModelEvent.ToolCall>().map { it.argumentsJson }, logged.map { it.arguments })
                blocks.zipWithNext().forEach { (a, b) -> assertTrue(a.kind != b.kind || a.index + 1 != b.index || a.kind == BlockKind.SEARCH) }
                assertEquals(textRuns(events), blocks.count { it.kind == BlockKind.TEXT })
                assertEquals(signatures(events).lastOrNull(), assembler.signature)
                assertEquals("the signature before each call", signaturesBeforeCalls(events), logged.map { call ->
                    blocks.filter { it.kind == BlockKind.REASONING && it.index < call.index }.mapNotNull { it.signature }.lastOrNull()
                })
            }
        }
    }

    /** How many text blocks [events] make: text deltas between reasoning with text, calls and searches. */
    private fun textRuns(events: List<ModelEvent>): Int {
        var runs = 0
        var inText = false
        for (event in events) {
            when {
                event is ModelEvent.TextDelta && event.text.isNotEmpty() -> if (!inText) runs++.also { inText = true }
                event is ModelEvent.ThinkingDelta && event.text.isNotEmpty() -> inText = false
                event is ModelEvent.ToolCall || event is ModelEvent.SearchActivity -> inText = false
            }
        }
        return runs
    }

    private fun signatures(events: List<ModelEvent>): List<String> =
        events.mapNotNull { (it as? ModelEvent.ThinkingDelta)?.signature?.takeIf(String::isNotBlank) }

    /** For each call of [events], the last non-blank signature before it: what the loop's tracker gives the call. */
    private fun signaturesBeforeCalls(events: List<ModelEvent>): List<String?> =
        events.indices.filter { events[it] is ModelEvent.ToolCall }.map { signatures(events.take(it)).lastOrNull() }

    @Test
    fun aSignatureAloneDoesNotSplitText() {
        listOf(
            ModelEvent.ThinkingDelta("Why."), ModelEvent.TextDelta("Open"), ModelEvent.ThinkingDelta("", "sig-1"),
            ModelEvent.TextDelta("ing."), ModelEvent.ToolCall("c1", "window", "{}"),
            ModelEvent.TextDelta("Done"), ModelEvent.ThinkingDelta("", "sig-2"), ModelEvent.ThinkingDelta("More."),
        ).forEach { assembler.accept(it) }
        assembler.end(ResponseStatus.COMPLETED)

        assertEquals(
            listOf(
                ModelBlockRecord(REQUEST, 0, BlockKind.REASONING, "Why."),
                ModelBlockRecord(REQUEST, 1, BlockKind.TEXT, "Opening."),
                ModelBlockRecord(REQUEST, 2, BlockKind.REASONING, "", "sig-1"),
                ToolCallRecord(REQUEST, 3, "c1", name = "window", arguments = "{}"),
                ModelBlockRecord(REQUEST, 4, BlockKind.TEXT, "Done"),
                ModelBlockRecord(REQUEST, 5, BlockKind.REASONING, "More.", "sig-2"),
            ),
            book.records.dropLast(1).map { it.payload() },
        )
    }

    @Test
    fun usageCountsFromZeroUpAsTheLoopsBudgetTookIt() {
        assembler.accept(ModelEvent.UsageDelta(inputTokens = 900, outputTokens = -5))
        assembler.accept(ModelEvent.UsageDelta(inputTokens = -100, cacheReadTokens = 7))
        val response = assembler.end(ResponseStatus.COMPLETED).payload() as ModelResponseRecord

        assertEquals(LoggedUsage(input = 900, cacheRead = 7), response.usage)
    }

    private fun randomEvent(random: Random): ModelEvent = when (random.nextInt(7)) {
        0, 1 -> ModelEvent.ThinkingDelta(listOf("", "a", "bc ").random(random), listOf(null, "", "s").random(random))
        2, 3 -> ModelEvent.TextDelta(listOf("", "x", "yz").random(random))
        4 -> ModelEvent.ToolCall(listOf("", "same", "id-${random.nextInt(99)}").random(random), "t", "{\"n\":${random.nextInt(9)}}")
        5 -> ModelEvent.UsageDelta(inputTokens = random.nextInt(5))
        else -> ModelEvent.SearchActivity("web", "q")
    }

    private companion object {
        const val REQUEST = 41L
    }
}
