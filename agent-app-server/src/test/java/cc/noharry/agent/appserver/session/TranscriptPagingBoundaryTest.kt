@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
package cc.noharry.agent.appserver.session

import cc.noharry.agent.ThreadItem
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.spi.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TranscriptPagingBoundaryTest {
    @Test fun standaloneFactsPageBeforeTheFirstTurnAndKeepTheirRawEvents() = runBlocking {
        val raw = (10L until 360L).map { seq -> event(seq, null, SessionEventPayload.Fact("app", "note",
            body = SessionJson.Object(mapOf("text" to SessionJson.Text("note $seq"))))) }.associateBy { it.seq }
        val state = raw.values.fold(TranscriptState(threadId = "th"), TranscriptProjection::apply)
        val latest = transcriptPage(state, null, 300, { emptyList() }, { error("no turns") }, { raw[it] })
        assertEquals(300, latest.items.size)
        assertTrue(latest.hasOlder)
        val older = transcriptPage(state, latest.items.first().id, 300, { emptyList() }, { error("no turns") }, { raw[it] })
        assertEquals(50, older.items.size)
        assertFalse(older.hasOlder)
        assertEquals(350, (older.items + latest.items).map { it.id }.distinct().size)
        assertTrue(state.facts.all { it.turnId == null })
    }

    @Test fun everyRenderedFactCanBeUsedAsAnOlderPageCursor() = runBlocking {
        val raw = fact(10, null, "t", "note")
        val state = TranscriptProjection.apply(base("t"), raw)
        val sdk = listOf(message(2, "t"))
        val first = transcriptPage(state, null, 100, { sdk }, { error("not old") }, { raw })
        assertEquals(2, first.items.size)
        val preceding = transcriptPage(state, first.items.last().id, 100, { sdk }, { error("not old") }, { raw })
        assertEquals(listOf(transcriptId(2)), preceding.items.map { it.id })
    }

    @Test fun moreThanThreeHundredFactsInOneTurnRemainReachableFromTheLog() = runBlocking {
        val raw = (10L until 360L).map { fact(it, "t", "t", "note $it") }.associateBy { it.seq }
        val state = raw.values.fold(base("t"), TranscriptProjection::apply)
        val page = transcriptPage(state, null, 1000, { listOf(message(2, "t")) }, { error("not old") }, { raw[it] })
        assertEquals(351, page.items.size)
        assertEquals(351, page.items.map { it.id }.distinct().size)
        assertFalse(page.hasOlder)
    }

    @Test fun anUnscopedChildLifecycleRowAppearsOnceAcrossMultipleTurns() = runBlocking {
        val settled = event(25, null, SessionEventPayload.SubagentSettled("th-sub-1", "COMPLETED", usage = SessionEventPayload.Tokens(0, 0, 0, 0, 0)))
        val state = TranscriptProjection.apply(base("a", "b"), settled)
        val sdk = mapOf("a" to message(2, "a"), "b" to message(12, "b"))
        val page = transcriptPage(state, null, 1000, { turns -> turns.map { sdk.getValue(it) } }, { error("not old") }, { settled })
        assertEquals(listOf(transcriptId(2), transcriptId(12), transcriptId(25)), page.items.map { it.id })
        assertEquals(page.items.size, page.items.map { it.id }.distinct().size)
    }

    private fun base(vararg ids: String) = TranscriptState(threadId = "th", turns = ids.mapIndexed { index, id ->
        SessionTurn(id, id, id, "th", "", "", index * 10L + 1, index * 10L + 5, "COMPLETED", "", emptyList())
    }, starts = ids.mapIndexed { index, id -> id to (index * 10L + 1) }.toMap())
    private fun message(seq: Long, turn: String) = ThreadItem.AgentMessage(seq.toString(), turn, "reply $turn")
    private fun fact(seq: Long, spanTurn: String?, bodyTurn: String, text: String) = event(seq, spanTurn,
        SessionEventPayload.Fact("app", "note", body = SessionJson.Object(mapOf("text" to SessionJson.Text(text), "turn" to SessionJson.Text(bodyTurn)))))
    private fun event(seq: Long, turn: String?, payload: SessionEventPayload) = SessionEvent(threadId = "th", seq = seq,
        recordedAtEpochMillis = seq, type = SessionEventType.DIAG, turnId = turn, spanId = turn, payload = payload)
}
