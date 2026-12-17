@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.session

import cc.noharry.agent.InputPart
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.TurnStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionContractsTest {
    @Test
    fun idsAndCursorsValidateNonBlankAndNonNegative() {
        assertEquals("s1", SessionId("s1").toString())
        assertEquals("t1", TurnId("t1").toString())
        assertEquals("i1", ItemId("i1").toString())
        assertEquals(0L, SessionCursor.START.seq)
        assertFailsWith<IllegalArgumentException> { SessionId(" ") }
        assertFailsWith<IllegalArgumentException> { TurnId("") }
        assertFailsWith<IllegalArgumentException> { ItemId("\t") }
        assertFailsWith<IllegalArgumentException> { SessionCursor(-1L) }
    }

    @Test
    fun sessionSummaryPageAndEventsConstructCleanly() {
        val sid = SessionId("sess-1")
        val tid = TurnId("turn-1")
        val summary = SessionSummary(id = sid, title = "Demo", createdAtEpochMillis = 10L, updatedAtEpochMillis = 20L)
        val page = SessionPage(items = listOf(summary), nextCursor = "next", partial = true)
        assertTrue(page.partial)
        assertEquals(1, page.items.size)

        val item = SessionItem.AgentMessage(ItemId("1.0"), tid, "Hello", MessagePhase.FINAL, ItemStatus.COMPLETED)
        val user = SessionItem.UserMessage(ItemId("1"), tid, listOf(InputPart.Text("Hi")))
        val result = TurnResult(tid, TurnStatus.COMPLETED, "Hello", listOf(user, item))
        val ext = SessionEvent.Extension(sid, SessionCursor(2L), 30L, "collab", "task.claimed", "{\"id\":\"k1\"}")
        val snapshot = SessionSnapshot(summary, SessionCursor(2L), activeTurnId = null, items = result.items)

        assertEquals(2, snapshot.items.size)
        assertEquals(2L, ext.sequence)
        assertEquals("collab", ext.namespace)
        assertEquals("task.claimed", ext.eventType)
        assertFalse(SessionQuery().includeDeleted)

        val challenge = CompletionDecision.Challenge("missing_check", "Run verification")
        assertEquals("missing_check", challenge.reason)
        val contribution = ExtensionContribution(
            operationId = "ext-op-1",
            streamId = "ext-stream",
            events = listOf(ExtensionEventRecord("collab", "task.claimed", "{}")),
            work = listOf(ExtensionWorkRequest("d1", "sess-1", "wakeup", "{}")),
        )
        assertEquals(ExtensionDurability.BARRIER, contribution.durability)
    }
}
