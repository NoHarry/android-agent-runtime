@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.*
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** AUDIT PROBE: item id part overflow (part >= 4096) and restart stability with a real SDK turn. */
class TranscriptOverflowTest {
    @get:Rule val temporary = TemporaryFolder()

    /** A response with > 4095 blocks (alternating thinking/text) gives SDK ids "<seq>.<4096+>". */
    @Test fun manyBlocksInOneResponseStillReadable() = runBlocking {
        val root = temporary.newFolder()
        var calls = 0
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest) = flow {
                if (calls++ == 0) {
                    repeat(2100) { emit(ModelEvent.ThinkingDelta("t$it ")); emit(ModelEvent.TextDelta("x$it ")) }
                }
                emit(ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""))
                emit(ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).model(model).build()
        var expected = emptyList<Long>()
        try {
            runtime.startThread(ThreadOptions(threadId = "t")).run("hello", TurnOptions(turnId = "turn"))
            val ids = runtime.resumeThread("t").items().map { it.id }
            val maxPart = ids.mapNotNull { it.substringAfter('.', "").toIntOrNull() }.maxOrNull()
            assertTrue("Fixture must exercise overflow ids", maxPart!! > 4095)
            expected = ids.map(::sdkTranscriptId)
        } finally { runtime.closeAndJoin() }
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })
        try { assertOverflowPages(store, expected) } finally { store.closeAndJoin() }
    }

    private suspend fun assertOverflowPages(store: AppConversations, expected: List<Long>) {
        val pages = mutableListOf(store.transcript("t", limit = 1000))
        while (pages.last().hasOlder) {
            val cursor = pages.last().items.first().id
            pages += store.transcript("t", cursor, 1000).also { assertTrue(it.items.isNotEmpty()) }
        }
        val ids = pages.asReversed().flatMap { it.items }.map { it.id }
        assertEquals(expected, ids)
        assertEquals(ids.size, ids.distinct().size)
        writeWireFixture(pages)
        for (id in ids) assertEquals("A JSON Number must preserve the complete row identity", id, id.toDouble().toLong())
        for ((index, page) in pages.dropLast(1).withIndex()) {
            val request = ThreadReadOlderParams("t", page.items.first().id, 1000)
            val wire = ProtocolJson.encodeToString(ThreadReadOlderParams.serializer(), request)
            val cursor = Json.parseToJsonElement(wire).jsonObject.getValue("beforeItemId").jsonPrimitive.double.toLong()
            assertEquals(pages[index + 1], store.transcript("t", cursor, 1000))
        }
        val overflow = store.transcript("t", limit = 100)
        assertEquals(100, store.transcript("t", overflow.items.first().id.toDouble().toLong(), 100).items.size)
    }

    private fun writeWireFixture(pages: List<ThreadSnapshot>) {
        val wire = JsonArray(pages.map { page -> buildJsonObject {
            put("expectedIds", JsonArray(page.items.map { JsonPrimitive(it.id.toString()) }))
            put("snapshot", ProtocolJson.encodeToString(ThreadSnapshot.serializer(), page))
            if (page.hasOlder) put("olderRequest", ProtocolJson.encodeToString(ThreadReadOlderParams.serializer(),
                ThreadReadOlderParams("t", page.items.first().id, 1000)))
        } })
        File("build/reports/transcript-overflow").apply { mkdirs() }.resolve("real-wire.json").writeText(wire.toString())
    }

    @Test fun overflowIdsSurviveJavaScriptNumberAndJsonRoundTrips() {
        val ids = (4096..6195).map { transcriptId(42, it) }
        val wire = JsonArray(ids.map(::JsonPrimitive)).toString()
        val numbers = Json.parseToJsonElement(wire).jsonArray.map { it.jsonPrimitive.double }
        assertEquals("Every overflow row must retain its own JavaScript identity", ids.size, numbers.distinct().size)
        assertEquals(ids, numbers.map(Double::toLong))
    }

    /** A turn with > 4095 items on one record sequence overflows cleanly without colliding. */
    @Test fun turnWithManyItemsStillReadable() {
        val state = TranscriptState(threadId = "th", turns = listOf(SessionTurn("t1", "t1", "t1", "th", "", "", 1, 1, "COMPLETED", "", emptyList())),
            starts = mapOf("t1" to 7L))
        val items = (1..4100).map { ThreadItem.AgentMessage("7.$it", "t1", "row $it", status = ItemStatus.COMPLETED) }
        val read = runCatching { transcriptRows(state, items, setOf("t1")) }

        assertNull(read.exceptionOrNull())
        assertEquals(4100, read.getOrThrow().map { it.id }.distinct().size)
    }

    @Test fun ordinaryOverflowAndEphemeralNamespacesAreDisjoint() {
        val lastSequence = (1L shl 40) - 1
        val lastOverflowSequence = (1L shl 30) - 1
        val ordinary = transcriptId(lastSequence, 4095)
        val firstOverflow = transcriptId(0, 4096)
        val overflow = transcriptId(lastOverflowSequence, (1 shl 22) - 1)
        assertEquals((1L shl 52) - 1, ordinary)
        assertEquals((1L shl 52) + 4096, firstOverflow)
        assertEquals((1L shl 53) - 1, overflow)
        val boundaries = listOf(transcriptId(0, 4095), ordinary, firstOverflow, overflow)
        assertEquals(boundaries.size, boundaries.distinct().size)
        boundaries.forEach { assertEquals(it, it.toDouble().toLong()) }
        assertEquals(lastSequence, transcriptSequence(ordinary))
        assertEquals(0, transcriptSequence(firstOverflow))
        assertEquals(lastOverflowSequence, transcriptSequence(overflow))
        assertEquals(1L shl 30, transcriptSequence(transcriptId(1L shl 30, 4095)))
        assertThrows(IllegalArgumentException::class.java) { transcriptId(1L shl 30, 4096) }
        assertThrows(IllegalArgumentException::class.java) { transcriptSequence(1L shl 53) }
        assertThrows(IllegalArgumentException::class.java) { transcriptSequence(Long.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { transcriptSequence(-1) }
    }
}
