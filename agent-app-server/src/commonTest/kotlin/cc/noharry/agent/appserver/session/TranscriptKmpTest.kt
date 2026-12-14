@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.InputPart
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class TranscriptKmpTest {
    @Test
    fun transcriptProjectionFoldsEventsAndDetectsWaitingUserInput() {
        val events = listOf(
            event(1, null, SessionEventPayload.ThreadCreated("th-kmp", 100L, "app", SessionEventPayload.Options())),
            event(2, "turn-1", runStarted("default")),
            event(3, "turn-1", userMsg("check weather")),
            event(4, "turn-1", SessionEventPayload.ToolCall(request = 4, index = 0, callId = "c1", name = "weather", arguments = """{"city":"SF"}""")),
            event(5, "turn-1", SessionEventPayload.ToolStarted(callId = "c1", name = "weather", source = "mcp", readOnly = true)),
            event(6, "turn-1", SessionEventPayload.ToolResult(callId = "c1", name = "weather", content = """{"ok":true}""", ok = true, durationMs = 12L)),
            event(
                7,
                "turn-1",
                runFinished(
                    response = "Which date would you like?",
                    outcome = "PARTIAL",
                    usage = SessionEventPayload.Tokens(input = 10, output = 5, reasoning = 0, cacheRead = 2, cacheWrite = 0),
                ),
            ),
        )
        val state = events.fold(TranscriptProjection.initial(), TranscriptProjection::apply)
        assertEquals("th-kmp", state.threadId)
        val turn = state.turn("turn-1")!!
        assertEquals("check weather", turn.userText)
        assertEquals("WAITING_USER_INPUT", turn.finalStatus)
        assertEquals("OK", turn.tools.single().status)
        assertEquals(15, turn.usage.totalTokens)
        assertEquals(2, turn.usage.cachedInputTokens)
    }

    @Test
    fun transcriptPagingPagesAcrossTurnsAndStandaloneFactsInOrder() = runTest {
        val rawFacts = (1L..5L).map { seq ->
            event(seq, null, SessionEventPayload.Fact("app", "note", body = SessionJson.Object(mapOf("text" to SessionJson.Text("note-$seq")))))
        }
        val turnEvents = listOf(
            event(10, "t1", runStarted()),
            event(11, "t1", userMsg("first")),
            event(12, "t1", runFinished("answer-1")),
            event(20, "t2", runStarted()),
            event(21, "t2", userMsg("second")),
            event(22, "t2", runFinished("answer-2")),
        )
        val allEvents = (rawFacts + turnEvents).associateBy { it.seq }
        val state = (rawFacts + turnEvents).fold(TranscriptProjection.initial().copy(threadId = "th-kmp"), TranscriptProjection::apply)
        val sdkByTurn = mapOf(
            "t1" to listOf(
                ThreadItem.UserMessage("11", "t1", listOf(InputPart.Text("first"))),
                ThreadItem.AgentMessage("12", "t1", "answer-1", phase = MessagePhase.FINAL, status = ItemStatus.COMPLETED),
            ),
            "t2" to listOf(
                ThreadItem.UserMessage("21", "t2", listOf(InputPart.Text("second"))),
                ThreadItem.AgentMessage("22", "t2", "answer-2", phase = MessagePhase.FINAL, status = ItemStatus.COMPLETED),
            ),
        )
        val collected = collectAllPages(state, sdkByTurn, allEvents, pageSize = 3)
        assertEquals(9, collected.size)
        assertEquals(9, collected.map { it.id }.distinct().size)
        assertEquals("note-1", (collected.first() as ConversationItem.MessageItem).content)
        assertEquals("answer-2", (collected.last() as ConversationItem.MessageItem).content)
        assertEquals(TranscriptRole.NOTICE, (collected.first() as ConversationItem.MessageItem).role)
    }

    private suspend fun collectAllPages(
        state: TranscriptState,
        sdkByTurn: Map<String, List<ThreadItem>>,
        allEvents: Map<Long, SessionEvent>,
        pageSize: Int,
    ): List<ConversationItem> {
        val collected = mutableListOf<ConversationItem>()
        var cursor: Long? = null
        while (true) {
            val page = TranscriptPaging.page(
                state = state,
                beforeItemId = cursor,
                limit = pageSize,
                items = { turns -> turns.flatMap { sdkByTurn[it].orEmpty() } },
                events = { emptyList() },
                event = { seq -> allEvents[seq] },
            )
            collected.addAll(0, page.items)
            if (!page.hasOlder) return collected
            cursor = page.items.first().id
        }
    }

    @Test
    fun overflowRowIdsPreserveExactJsonIntegerIdentity() {
        val ordinary = TranscriptPaging.itemId(42L, 7)
        val overflow = TranscriptPaging.itemId(42L, 5000)
        assertEquals(42L, TranscriptPaging.sequenceOf(ordinary))
        assertEquals(42L, TranscriptPaging.sequenceOf(overflow))
        assertEquals(overflow, overflow.toDouble().toLong())
        assertFalse(ordinary == overflow)
        assertTrue(TranscriptPaging.itemId(1L, 4096) > TranscriptPaging.itemId(1L, 4095))
    }

    private fun runStarted(scene: String? = null) = SessionEventPayload.RunStarted(
        kind = "turn",
        attempt = 1,
        scene = scene,
        approvalPolicy = "ASK",
    )

    private fun userMsg(text: String) = SessionEventPayload.UserMessage(
        text = text,
        parts = listOf(SessionEventPayload.InputPart(text = text)),
        origin = "user",
    )

    private fun runFinished(
        response: String,
        outcome: String? = null,
        usage: SessionEventPayload.Tokens = SessionEventPayload.Tokens(1, 1, 0, 0, 0),
    ) = SessionEventPayload.RunFinished(
        status = "COMPLETED",
        finalResponse = response,
        completion = outcome?.let { SessionEventPayload.Completion(it, 0, 0, 0, emptyList(), "") },
        rounds = 1,
        toolCalls = 0,
        usage = usage,
    )

    private fun event(seq: Long, turnId: String?, payload: SessionEventPayload) = SessionEvent(
        threadId = "th-kmp",
        seq = seq,
        recordedAtEpochMillis = seq * 100L,
        type = SessionEventType.DIAG,
        turnId = turnId,
        spanId = turnId,
        payload = payload,
    )
}
