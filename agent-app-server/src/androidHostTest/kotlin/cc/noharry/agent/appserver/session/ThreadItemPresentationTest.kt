package cc.noharry.agent.appserver.session

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ConversationItem
import org.junit.Assert.*
import org.junit.Test

class ThreadItemPresentationTest {
    @Test fun aStreamedReplyBecomesTheFinalMessageOnTheSameItem() {
        val store = TranscriptStore()
        val mode = ConfirmationMode.ASK_EVERY_TIME
        val item = ThreadItem.AgentMessage("answer", "turn", "")
        store.recordThreadEvent(ThreadEvent.ItemStarted(item), mode)
        store.recordThreadEvent(ThreadEvent.ItemDelta(item.id, "Which station?\n"), mode)
        val firstId = store.snapshot().single().id
        store.recordThreadEvent(ThreadEvent.ItemCompleted(item.copy(
            text = "Which station?\n1. North\n2. South", phase = MessagePhase.FINAL, status = ItemStatus.COMPLETED,
        )), mode)
        val shown = store.snapshot().single() as ConversationItem.MessageItem
        assertEquals(firstId, shown.id)
        assertEquals("Which station?\n1. North\n2. South", shown.content)
        assertTrue(shown.final)
    }

    @OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
    @Test fun outputInvalidatedDiscardsProvisionalAttemptItems() {
        val store = TranscriptStore()
        val mode = ConfirmationMode.ASK_EVERY_TIME
        val first = ThreadItem.AgentMessage("10.1", "turn", "")
        store.recordThreadEvent(ThreadEvent.ItemStarted(first), mode)
        store.recordThreadEvent(ThreadEvent.ItemDelta(first.id, "Provisional text", attemptId = "r1-a1"), mode)
        store.recordThreadEvent(ThreadEvent.ItemCompleted(first.copy(text = "Provisional text", status = ItemStatus.FAILED)), mode)
        store.recordThreadEvent(ThreadEvent.OutputInvalidated("turn", "r1-a1", listOf(first.id), "PROVIDER_TRANSPORT_FAILED"), mode)
        assertTrue(store.snapshot().isEmpty())

        val second = ThreadItem.AgentMessage("15.1", "turn", "")
        store.recordThreadEvent(ThreadEvent.ItemStarted(second), mode)
        store.recordThreadEvent(ThreadEvent.ItemDelta(second.id, "Clean answer", attemptId = "r1-a2"), mode)
        store.recordThreadEvent(ThreadEvent.ItemCompleted(second.copy(text = "Clean answer", phase = MessagePhase.FINAL, status = ItemStatus.COMPLETED)), mode)
        val shown = store.snapshot().single() as ConversationItem.MessageItem
        assertEquals("Clean answer", shown.content)
        assertTrue(shown.final)
    }
}
