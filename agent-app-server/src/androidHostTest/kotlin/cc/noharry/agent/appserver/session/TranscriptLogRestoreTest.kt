@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.*
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranscriptLogRestoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun previewsKeepWholeCodePointsAndTheProjectionKeepsTheShownInput() {
        val words = "x".repeat(4095) + "🙂shown"
        val arguments = "a".repeat(1023) + "🙂args"
        val result = "b".repeat(65535) + "🙂result"
        val records = listOf(
            event(1, "t", SessionEventPayload.RunStarted("MODEL", 1, approvalPolicy = "ASK")),
            event(2, "t", SessionEventPayload.UserMessage("model text", words, emptyList(), "USER")),
            event(3, "t", SessionEventPayload.ToolStarted("call", "prefetch_tools", arguments, "HOST", readOnly = true)),
            event(4, "t", SessionEventPayload.ToolResult("call", "prefetch_tools", result, ok = true, durationMs = 3)),
        )
        val turn = records.fold(TranscriptProjection.initial(), TranscriptProjection::apply).turns.single()
        assertEquals(words, turn.userText)
        assertEquals("x".repeat(4095), ListedTurns(listOf(turn)).previews.single().userText)
        assertEquals("a".repeat(1023), turn.tools.single().argumentsPreview)
        assertEquals("b".repeat(65535), turn.tools.single().resultPreview)
        assertEquals("🙂", "🙂a".takeWhole(2))
        assertEquals("a", "🙂a".takeLastWhole(2))
        assertEquals("🙂", "a🙂".takeLastWhole(2))
    }

    @Test fun hostGeneratedLabelsJoinedInputsAndToolNamesUseThePublicView() {
        val state = TranscriptState(threadId = "th", turns = listOf(turn("t", 1)))
        val user = ThreadItem.UserMessage("2", "t", listOf(InputPart.Text("first"), InputPart.Text("second")))
        val tool = ThreadItem.ToolCall("3", "t", "private-name", ToolSource.NATIVE_READ)
        val rows = transcriptRows(state, listOf(user, tool), setOf("t"), publicText = { value ->
            when (value) {
                "first\nsecond", "private-name", turnLabel("first\nsecond") -> "[redacted]"
                else -> value
            }
        })
        val header = rows.filterIsInstance<ConversationItem.TurnHeader>().single()
        assertEquals("[redacted]", header.label)
        assertEquals("[redacted]", header.preview)
        assertEquals("[redacted]", header.fullText)
        assertEquals("[redacted]", rows.filterIsInstance<ConversationItem.ToolCallItem>().single().toolName)
    }

    @Test fun recentWindowAndOlderPagesKeepTheirIdsAfterReopen() = runBlocking {
        val root = temporary.newFolder()
        fun open() = AppConversations(root, create = {
            AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore()
        })
        val first = open()
        repeat(220) { first.record("th", RecordedTurn("input $it", "reply $it", "doubao", turnId = "t$it")) }
        val all = first.transcript("th", limit = 1000)
        assertEquals(440, all.items.size)
        val latest = first.transcript("th")
        assertEquals(300, latest.items.size)
        assertTrue(latest.hasOlder)
        assertEquals(all.items.takeLast(300), latest.items)
        val older = first.transcript("th", latest.items.first().id, 200)
        assertEquals(all.items.take(140), older.items)
        assertFalse(older.hasOlder)
        assertEquals(all.items.size, (older.items + latest.items).map { it.id }.distinct().size)
        first.closeAndJoin()
        val reopened = open()
        try {
            assertEquals(latest, reopened.transcript("th"))
            assertEquals(older, reopened.transcript("th", latest.items.first().id, 200))
        } finally { reopened.closeAndJoin() }
    }

    @Test fun aCursorInsideALargeTurnReadsOnlyThatTurnAndItsPredecessor() = runBlocking {
        val a = turn("a", 10)
        val b = turn("b", 20)
        val c = turn("c", 30)
        val state = TranscriptState(threadId = "th", turns = listOf(a, b, c), starts = mapOf("a" to 10, "b" to 20, "c" to 30))
        val byTurn = mapOf("a" to listOf(message("10.1", "a", "earlier")),
            "b" to (1..350).map { message("20.$it", "b", "row $it") }, "c" to listOf(message("30.1", "c", "later")))
        val read = mutableListOf<String>()
        val page = transcriptPage(state, transcriptId(20, 101), 150,
            items = { ids -> read += ids; ids.flatMap { byTurn[it].orEmpty() } },
            events = { error("recent metadata needs no refold") }, event = { event(20, "b", SessionEventPayload.Diagnostic("test", SessionJson.Null)) })
        assertEquals(listOf("b", "a"), read)
        assertEquals(101, page.items.size)
        assertEquals("earlier", (page.items.first() as ConversationItem.MessageItem).content)
        assertEquals("row 100", (page.items.last() as ConversationItem.MessageItem).content)
        assertFalse(page.hasOlder)
    }

    @Test fun approvalPolicyAndToolTimesComeFromTheirRecords() {
        val records = listOf(
            event(1, "t", SessionEventPayload.RunStarted("MODEL", 1, approvalPolicy = "ASK")),
            event(2, "t", SessionEventPayload.UserMessage("model text", "shown words", emptyList(), "USER")),
            event(3, "t", SessionEventPayload.ToolCall(2, 0, "call", name = "read", arguments = "{}")),
            event(4, "t", SessionEventPayload.ToolStarted("call", "read", "{}", "HOST", readOnly = true)),
            event(5, "t", SessionEventPayload.ApprovalAsked("call", "read", "{}", reason = "ask", alwaysAsk = false, policy = "DENY_ALL", expiresAt = 900)),
            event(6, "t", SessionEventPayload.ApprovalDecided(asked = 5, state = "DENIED", by = "POLICY")),
            event(7, "t", SessionEventPayload.ToolResult("call", "read", "denied", ok = false, durationMs = 3)),
        )
        val original = TranscriptProjection.initial()
        val state = records.fold(original, TranscriptProjection::apply)
        assertTrue(original.turns.isEmpty())
        val tool = ThreadItem.ToolCall("2.1", "t", "read", cc.noharry.agent.spi.ToolSource.BACKEND,
            output = "denied", status = ItemStatus.FAILED)
        val rows = transcriptRows(state, listOf(tool, TestApproval()), setOf("t"))
        val toolRow = rows.filterIsInstance<ConversationItem.ToolCallItem>().single()
        assertEquals(40L, toolRow.startedAt)
        assertEquals(70L, toolRow.finishedAt)
        val approval = rows.filterIsInstance<ConversationItem.ConfirmationItem>().single()
        assertEquals(ConfirmationMode.DENY_ALL, approval.mode)
        assertEquals(50L, approval.createdAt)
        assertEquals(60L, approval.resolvedAt)
    }

    @Test fun factRenderingIsStableAndKeepsRawFacts() {
        val start = event(8, "t1", SessionEventPayload.RunStarted("MODEL", 1, approvalPolicy = "ASK"))
        val finish = event(9, "t1", SessionEventPayload.RunFinished("COMPLETED", "after", rounds = 1, toolCalls = 0, usage = SessionEventPayload.Tokens()))
        val body = SessionJson.Object(mapOf("turn" to SessionJson.Text("t1"), "text" to SessionJson.Text("note")))
        val note = event(10, null, SessionEventPayload.Fact("app", "note", body = body))
        val state = listOf(start, finish, note).fold(TranscriptProjection.initial().copy(threadId = "th"), TranscriptProjection::apply)
        val rows = transcriptRows(state, listOf(message("9", "t1", "after")), setOf("t1"))
        assertEquals(listOf(transcriptId(9), transcriptId(10)), rows.map { it.id })
        assertEquals("t1", rows.last().turnId)
        val next = transcriptRows(state, emptyList(), setOf("t1")) { record, _ ->
            listOf(ConversationItem.MessageItem(transcriptId(record.seq), TranscriptRole.NOTICE, "new renderer"))
        }
        assertEquals("new renderer", (next.last() as ConversationItem.MessageItem).content)
        assertEquals(note, state.facts.single())
    }

    private fun message(id: String, turn: String, text: String) = ThreadItem.AgentMessage(id, turn, text, status = ItemStatus.COMPLETED)
    private fun turn(id: String, at: Long) = SessionTurn(id, id, id, "th", "", "", at, at, "COMPLETED", "", emptyList())
    private fun event(seq: Long, turn: String?, payload: SessionEventPayload) = SessionEvent(threadId = "th", seq = seq,
        recordedAtEpochMillis = seq * 10, type = SessionEventType.DIAG, turnId = turn, spanId = turn, payload = payload)
}

private class TestApproval : Approval() {
    override val id = "5"
    override val turnId = "t"
    override val tool = "read"
    override val arguments = "{}"
    override val domain = ""
    override val reason = "ask"
    override val expiresAt = 900L
    override val status = ItemStatus.DECLINED
    override val state = ApprovalState.DENIED
    override suspend fun approve(scope: ApprovalScope) = RespondResult.ALREADY_ANSWERED
    override suspend fun deny(reason: String?) = RespondResult.ALREADY_ANSWERED
}

private fun String.sessionJson(): SessionJson {
    fun convert(value: kotlinx.serialization.json.JsonElement): SessionJson = when (value) {
        kotlinx.serialization.json.JsonNull -> SessionJson.Null
        is kotlinx.serialization.json.JsonObject -> SessionJson.Object(value.mapValues { convert(it.value) })
        is kotlinx.serialization.json.JsonArray -> SessionJson.Array(value.map(::convert))
        is kotlinx.serialization.json.JsonPrimitive -> when {
            value.isString -> SessionJson.Text(value.content)
            value.content == "true" || value.content == "false" -> SessionJson.Bool(value.content.toBoolean())
            else -> SessionJson.Number(value.content)
        }
    }
    return convert(kotlinx.serialization.json.Json.parseToJsonElement(this))
}
