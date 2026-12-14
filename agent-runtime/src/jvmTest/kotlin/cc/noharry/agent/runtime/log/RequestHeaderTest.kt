package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.HeaderReason
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.LoggedTool
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.RequestToolsRecord
import cc.noharry.agent.runtime.log.records.SystemPart
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The request header's fold and diff (`docs/design/log-as-source-detail.md` 2.2). */
class RequestHeaderTest {
    @Test
    fun randomChangesRoundTripThroughTheRecordsThatTheDiffWrites() {
        for (seed in SEEDS) {
            val random = Random(seed)
            var inForce: RequestHeader? = null
            var wanted = header(tools = (0 until 5).map { randomTool(random, it) })
            repeat(STEPS) { step ->
                val record = RequestHeaders.changes(inForce, wanted, fallback = random.nextInt(4) == 0)
                val context = "seed $seed, step $step"
                if (inForce == wanted) {
                    assertNull(context, record)
                } else {
                    val read = RecordCodecs.decode(record!!.asRecord())!!
                    assertEquals(context, record, read)
                    expectKind(inForce, wanted, read, context)
                    inForce = RequestHeaders.fold(inForce, read)
                    assertEquals(context, wanted, inForce)
                }
                wanted = mutate(wanted, random)
            }
        }
    }

    @Test
    fun aToolsRecordWritesTheOrderOnlyWhenItIsNotTheDefault() {
        val inForce = header(tools = listOf(tool("a"), tool("b"), tool("c")))

        val appended = RequestHeaders.changes(inForce, inForce.copy(tools = listOf(tool("a"), tool("c"), tool("d")))) as RequestToolsRecord
        assertEquals(listOf("b"), appended.removed)
        assertEquals(listOf("d"), appended.added.map { it.name })
        assertEquals(emptyList<String>(), appended.order)

        val reordered = RequestHeaders.changes(inForce, inForce.copy(tools = listOf(tool("c"), tool("a"), tool("b")))) as RequestToolsRecord
        assertEquals(emptyList<String>(), reordered.removed)
        assertEquals(listOf("c", "a", "b"), reordered.order)

        val changed = RequestHeaders.changes(inForce, inForce.copy(tools = listOf(tool("a"), tool("b", description = "Bee."), tool("c")))) as RequestToolsRecord
        assertEquals(listOf("b"), changed.removed)
        assertEquals(listOf(LoggedTool("b", tool("b").schemaJson, "Bee.")), changed.added)
        assertEquals(listOf("a", "b", "c"), changed.order)
    }

    @Test
    fun unchangedSystemPartsAreWrittenAsSame() {
        val first = header(parts = listOf("base", "context A"))
        val second = first.copy(systemParts = listOf("base", "context B"), model = MODEL)
        val third = second.copy(systemParts = listOf("context B", "base", "new"))

        assertEquals(HeaderReason.INITIAL, (RequestHeaders.changes(null, first) as RequestHeaderRecord).reason)
        val changed = RequestHeaders.changes(first, second) as RequestHeaderRecord
        assertEquals(HeaderReason.CHANGE, changed.reason)
        assertEquals(listOf(SystemPart.Same(0), SystemPart.Text("context B")), changed.system)
        val moved = RequestHeaders.changes(second, third, fallback = true) as RequestHeaderRecord
        assertEquals(HeaderReason.FALLBACK, moved.reason)
        assertEquals(listOf(SystemPart.Same(1), SystemPart.Same(0), SystemPart.Text("new")), moved.system)
        assertEquals(third, RequestHeaders.fold(second, moved))
        assertEquals("context B\n\nbase\n\nnew", third.system)
        assertNull(first.copy(systemParts = emptyList()).system)
    }

    @Test
    fun toolsNamedTwiceTakeAFullHeader() {
        val inForce = header(tools = listOf(tool("a"), tool("b")))
        val twice = inForce.copy(tools = listOf(tool("a"), tool("a", description = "again")))

        val record = RequestHeaders.changes(inForce, twice) as RequestHeaderRecord
        assertEquals(twice, RequestHeaders.fold(inForce, record))
        val next = twice.copy(tools = listOf(tool("a")))
        assertTrue(RequestHeaders.changes(twice, next) is RequestHeaderRecord)
        assertThrows(RecordFormatException::class.java) { RequestHeaders.fold(twice, RequestToolsRecord(emptyList(), listOf("a"))) }
    }

    @Test
    fun recordsThatDoNotFitTheHeaderInForceAreRefused() {
        val inForce = header(tools = listOf(tool("a"), tool("b")))

        assertThrows(RecordFormatException::class.java) { RequestHeaders.fold(null, RequestToolsRecord(listOf(LoggedTool.of(tool("c"))), emptyList())) }
        assertThrows(RecordFormatException::class.java) { RequestHeaders.fold(inForce, RequestToolsRecord(emptyList(), listOf("c"))) }
        assertThrows(RecordFormatException::class.java) { RequestHeaders.fold(inForce, RequestToolsRecord(listOf(LoggedTool.of(tool("a"))), emptyList())) }
        assertThrows(RecordFormatException::class.java) { RequestHeaders.fold(inForce, RequestToolsRecord(emptyList(), emptyList(), listOf("b"))) }
        assertThrows(RecordFormatException::class.java) { RequestHeaders.fold(inForce, RequestToolsRecord(emptyList(), listOf("a", "a"))) }
        val sameTooFar = RequestHeaders.header(null, inForce, HeaderReason.CHANGE).copy(system = listOf(SystemPart.Same(2)))
        assertThrows(RecordFormatException::class.java) { RequestHeaders.fold(inForce, sameTooFar) }
    }

    /** Review probe: a header whose image view cannot be built is refused when folded, not at every request after it. */
    @Test
    fun aHeaderWithANegativeImageViewIsRefusedWhenFolded() {
        val record = RequestHeaders.header(null, header(imageView = ImageViewJson(true, -1)), HeaderReason.INITIAL)
        assertThrows(RecordFormatException::class.java) { RequestHeaders.fold(null, record) }
    }

    @Test
    fun aPreparedRequestKeepsItsPartsOnlyWhenTheyMakeItsSystemPrompt() {
        val view = ImageViewJson(enabled = false, keepNewest = 0)
        val request = ModelRequest(listOf(ModelMessage("user", "hi")), listOf(tool("a")), "base\n\nsuffix", MODEL, "key", "auto")

        val header = RequestHeader.of(request, listOf("base", "suffix"), "wire", view)
        assertEquals(listOf("base", "suffix"), header.systemParts)
        assertEquals(request, header.request(request.messages))
        assertEquals(listOf("base\n\nsuffix"), RequestHeader.of(request, listOf("base", "other"), "wire", view).systemParts)
        assertEquals(emptyList<String>(), RequestHeader.of(request.copy(system = null), listOf("base"), "wire", view).systemParts)
        assertEquals(listOf(""), RequestHeader.of(request.copy(system = ""), emptyList(), "wire", view).systemParts)
        assertEquals("", RequestHeader.of(request.copy(system = ""), emptyList(), "wire", view).system)
    }

    private fun expectKind(inForce: RequestHeader?, wanted: RequestHeader, record: RecordPayload, context: String) {
        val onlyTools = inForce != null && inForce.copy(tools = wanted.tools) == wanted &&
            inForce.tools.distinctBy { it.name }.size == inForce.tools.size && wanted.tools.distinctBy { it.name }.size == wanted.tools.size
        assertEquals(context, onlyTools, record is RequestToolsRecord)
        if (record is RequestToolsRecord && record.order.isNotEmpty()) {
            val names = inForce!!.tools.map { it.name }.filter { it !in record.removed } + record.added.map { it.name }
            assertTrue(context, names != wanted.tools.map { it.name })
        }
    }

    /** One to three random changes: tools added, removed, changed or moved, or another field. */
    private fun mutate(header: RequestHeader, random: Random): RequestHeader {
        var next = header
        repeat(1 + random.nextInt(3)) {
            val tools = next.tools.toMutableList()
            next = when (random.nextInt(12)) {
                0, 1 -> next.copy(tools = tools.apply { add(random.nextInt(size + 1), randomTool(random, random.nextInt(40))) }.distinctBy { it.name })
                2, 3 -> next.copy(tools = tools.apply { if (isNotEmpty()) removeAt(random.nextInt(size)) })
                4 -> next.copy(tools = tools.apply { if (isNotEmpty()) set(random.nextInt(size), get(random.nextInt(size)).let { randomTool(random, it.name) }) }.distinctBy { it.name })
                5 -> next.copy(tools = tools.shuffled(random))
                6 -> next.copy(systemParts = randomParts(next.systemParts, random))
                7 -> next.copy(model = if (random.nextBoolean()) null else ModelRef("p", "m${random.nextInt(3)}", null))
                8 -> next.copy(promptCacheKey = listOf(null, "", "k1", "k2").random(random))
                9 -> next.copy(toolChoice = listOf(null, "auto", "required").random(random))
                10 -> next.copy(imageView = ImageViewJson(random.nextBoolean(), random.nextInt(4)))
                else -> next.copy(wire = "wire-${random.nextInt(3)}")
            }
        }
        return next
    }

    private fun randomParts(parts: List<String>, random: Random): List<String> = when (random.nextInt(4)) {
        0 -> parts + "extra ${random.nextInt(5)}"
        1 -> parts.dropLast(1)
        2 -> parts.shuffled(random)
        else -> listOf("base", "context ${random.nextInt(4)}")
    }

    private fun randomTool(random: Random, number: Int): ModelTool = randomTool(random, "tool_$number")

    private fun randomTool(random: Random, name: String): ModelTool = tool(
        name,
        schema = """{"type":"object","v":${random.nextInt(3)}}""",
        description = listOf("", "Does $name.", "Does $name better.").random(random),
        deferred = random.nextInt(4) == 0,
    )

    private fun RecordPayload.asRecord() = LogRecord(1, 0, type.wireName, data = RecordCodecs.encode(this))

    private companion object {
        val SEEDS = listOf(20261115, 1, 2, 3, 42)
        const val STEPS = 300
        val MODEL = ModelRef("p", "m", null)
    }
}
