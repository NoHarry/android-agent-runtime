package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ToolResultOffloadTest {
    private val image = ModelImage(byteArrayOf(1, 2, 3), "image/png", "result.png")
    private val text = "h".repeat(1023) + "😀" + "文".repeat(32_000) + "middle-needle" + "🦉" + "t".repeat(1023)
    private val result = ModelMessage("tool", text, images = listOf(image), toolName = "lookup", toolCallId = "call")

    @Test fun roundPreservesImagesAndEveryCodePointInTheBlob() = runBlocking {
        historyFixture(JdbcDriver).use { fixture ->
            val history = fixture.historyLog()
            history.start("round")
            val turn = TurnLog(history.log, history.span!!)
            turn.round(listOf(result))
            turn.flush()
            val records = history.log.all()
            val source = records[records.lastIndex - 1]
            assertEquals(RecordType.MESSAGE, source.recordType)
            assertTrue(source.data.getValue("m").jsonObject["content"] is JsonObject)
            verifyOffload(turn, history, NodeId(source.seq))
        }
    }

    @Test fun approvedOutputIsRecalledFromTheSingleMessageEdit() = runBlocking {
        historyFixture(JdbcDriver).use { fixture ->
            val history = fixture.historyLog()
            history.start("approval")
            val turn = TurnLog(history.log, history.span!!)
            val placeholder = turn.message(MessageOrigin.PLACEHOLDER, result.copy(content = "waiting", images = emptyList()))
            assertTrue(turn.replacePlaceholder("call", result))
            assertFalse(turn.replacePlaceholder("call", result))
            turn.flush()
            val approval = history.log.all().first { it.recordType == RecordType.HISTORY_EDIT }
            assertEquals(NodeId(placeholder.seq), HistoryEditRecord.decode(approval, history.blobs).from)
            verifyOffload(turn, history, NodeId(approval.seq, 0))
        }
    }

    private suspend fun verifyOffload(turn: TurnLog, history: HistoryLog, source: NodeId) {
        val last = history.log.all().last()
        val edit = HistoryEditRecord.decode(last, history.blobs)
        assertEquals(EditOp.REPLACE, edit.op)
        assertEquals(source, edit.from)
        assertEquals(source, edit.to)
        assertEquals(MessageOrigin.ROUND, edit.messages.single().origin)
        val shown = history.surface().single()
        assertEquals(result.toolCallId, shown.toolCallId)
        assertEquals(result.toolName, shown.toolName)
        assertArrayEquals(image.bytes, shown.images.single().bytes)
        assertEquals(image.sourcePath, shown.images.single().sourcePath)
        assertTrue(shown.content.startsWith(OFFLOADED_RESULT_PREFIX))
        val preview = Json.parseToJsonElement(shown.content).jsonObject.getValue("offloadedToolResult").jsonObject
        assertEquals(source.seq, preview.getValue("seq").jsonPrimitive.long)
        assertEquals("lookup", preview.getValue("tool").jsonPrimitive.content)
        assertEquals(text.length, preview.getValue("totalChars").jsonPrimitive.int)
        val head = preview.getValue("head").jsonPrimitive.content
        val tail = preview.getValue("tail").jsonPrimitive.content
        assertEquals("h".repeat(1023), head)
        assertEquals("🦉" + "t".repeat(1023), tail)
        assertEquals(text.length - head.length - tail.length, preview.getValue("omittedChars").jsonPrimitive.int)
        assertTrue("search_history(seq=${source.seq}" in preview.getValue("recall").jsonPrimitive.content)
        for (query in listOf("middle-needle", "🦉")) {
            val match = turn.lookup("""{"query":"$query"}""").getValue("matches").jsonArray.single().jsonObject
            assertEquals(source.seq, match.getValue("seq").jsonPrimitive.long)
            assertTrue(query in match.getValue("snippet").jsonPrimitive.content)
        }
        assertFalse(turn.lookup("""{"seq":${last.seq}}""").getValue("ok").jsonPrimitive.boolean)
        val restored = StringBuilder()
        do {
            val page = turn.lookup("""{"seq":${source.seq},"offset":${restored.length},"max_chars":1024}""")
            restored.append(page.getValue("content").jsonPrimitive.content)
        } while (page.getValue("hasMore").jsonPrimitive.boolean)
        assertEquals(text, restored.toString())
    }

    @Test fun previewAndRecallUseTheRedactedTextEvenWhenASecretStraddlesTheCut() = runBlocking {
        historyFixture().use { fixture ->
            val secret = "private-credential-value-4268"
            fixture.logs.secrets.register { listOf(secret) }
            val history = fixture.historyLog()
            history.start("redacted")
            val turn = TurnLog(history.log, history.span!!)
            val raw = "a".repeat(1015) + secret + text
            turn.round(listOf(result.copy(content = raw)))
            val shown = history.surface().single().content
            val preview = Json.parseToJsonElement(shown).jsonObject.getValue("offloadedToolResult").jsonObject
            val expected = raw.replace(secret, "[redacted]")
            assertEquals(expected.take(1024), preview.getValue("head").jsonPrimitive.content)
            assertEquals(expected.length, preview.getValue("totalChars").jsonPrimitive.int)
            val page = turn.lookup("""{"seq":${preview["seq"]},"offset":1015,"max_chars":10}""")
            assertEquals("[redacted]", page.getValue("content").jsonPrimitive.content)
        }
    }

    @Test fun anOversizedResultThatRedactsToAShortValueStaysInline() = runBlocking {
        historyFixture().use { fixture ->
            val secret = "private-value-".repeat(3000)
            assertTrue(secret.length > MAX_INLINE_TOOL_RESULT_CHARS)
            fixture.logs.secrets.register { listOf(secret) }
            val history = fixture.historyLog()
            history.start("short-after-redaction")
            val turn = TurnLog(history.log, history.span!!)
            turn.round(listOf(result.copy(content = secret)))
            assertEquals("[redacted]", history.surface().single().content)
            assertTrue(history.log.all().none { it.recordType == RecordType.HISTORY_EDIT })
        }
    }

    @Test fun exactLimitHistoryRepliesExistingPointersAndNonToolsStayInline() = runBlocking {
        historyFixture().use { fixture ->
            val history = fixture.historyLog()
            history.start("limits")
            val turn = TurnLog(history.log, history.span!!)
            val messages = listOf(
                result.copy(content = text.take(MAX_INLINE_TOOL_RESULT_CHARS)),
                result.copy(toolName = "search_history"),
                result.copy(content = OFFLOADED_RESULT_PREFIX + text),
                result.copy(content = CLEARED_RESULT_PREFIX + text),
                ModelMessage("user", text),
            ).map { it.copy(images = emptyList()) }
            turn.round(messages)
            assertEquals(messages, history.surface())
            assertTrue(history.log.all().none { it.recordType == RecordType.HISTORY_EDIT })
            turn.round(listOf(result.copy(content = text.take(MAX_INLINE_TOOL_RESULT_CHARS + 1))))
            assertTrue(history.surface().last().content.startsWith(OFFLOADED_RESULT_PREFIX))
        }
    }

    private suspend fun TurnLog.lookup(args: String) = Json.parseToJsonElement(searchHistory(args)).jsonObject
}
