package cc.noharry.agent.appserver.session

import cc.noharry.agent.InputPart
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.TurnError
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.appserver.protocol.TranscriptRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M2: a send whose own records could not be logged (the storage full) shows its error, and a refresh of the logged rows
 * keeps it; before, the error row hung on the send's live row, which the log never had, and went with it.
 */
class UnloggedTurnErrorTest {
    private val mode = ConfirmationMode.ASK_EVERY_TIME
    private val header = ConversationItem.TurnHeader(transcriptId(2), "You", "hello", "hello", "t1", 20)
    private val reply = ConversationItem.MessageItem(transcriptId(3), TranscriptRole.ASSISTANT, "hi", final = true, turnId = "t1")
    private val logged = ThreadSnapshot("th", listOf(header, reply))

    @Test fun theErrorOfASendTheLogNeverHadStaysAfterTheLoggedRows() {
        val store = TranscriptStore()
        val state = TranscriptState(threadId = "th")
        store.reconcile(logged, state)
        store.recordThreadEvent(ThreadEvent.ItemStarted(ThreadItem.UserMessage("9.1", "t2", listOf(InputPart.Text("while full")))), mode)
        store.recordThreadEvent(ThreadEvent.TurnFailed("t2", TurnError("STORAGE_FAILED", "The turn could not be logged.", recoverable = true)), mode)
        store.appendStatus("Failed after 0s")
        store.reconcile(logged, state)
        val rows = store.snapshot()
        val errors = rows.filterIsInstance<ConversationItem.MessageItem>().filter { it.role == TranscriptRole.ERROR }
        assertEquals(listOf("STORAGE_FAILED: The turn could not be logged."), errors.map { it.content })
        assertTrue("the error comes after the logged rows", rows.indexOf(errors.single()) > rows.indexOfFirst { it.id == reply.id })
        assertTrue("the send's own live row went: the log never had it", rows.none { it.id == sdkTranscriptId("9.1") })
    }

    @Test fun rowsOfTurnsThatLeftTheWindowDoNotComeBackWhenItMoves() {
        val store = TranscriptStore()
        val state = TranscriptState(threadId = "th")
        store.appendStatus("session opened")
        val q1 = ConversationItem.TurnHeader(transcriptId(2), "You", "q1", "q1", "t1", 20)
        val r1 = ConversationItem.MessageItem(transcriptId(3), TranscriptRole.ASSISTANT, "r1", final = true, turnId = "t1")
        store.reconcile(ThreadSnapshot("th", listOf(q1, r1)), state)
        store.appendError("STORAGE_FAILED", "about turn 1")
        store.appendStatus("Worked for 1s (turn 1)")
        val q2 = ConversationItem.TurnHeader(transcriptId(5), "You", "q2", "q2", "t2", 40)
        val r2 = ConversationItem.MessageItem(transcriptId(6), TranscriptRole.ASSISTANT, "r2", final = true, turnId = "t2")
        store.reconcile(ThreadSnapshot("th", listOf(q1, r1, q2, r2)), state)
        store.appendStatus("Worked for 2s (turn 2)")
        val q3 = ConversationItem.TurnHeader(transcriptId(8), "You", "q3", "q3", "t3", 60)
        val r3 = ConversationItem.MessageItem(transcriptId(9), TranscriptRole.ASSISTANT, "r3", final = true, turnId = "t3")
        store.reconcile(ThreadSnapshot("th", listOf(q3, r3)), state)
        val shown = store.snapshot().map { (it as? ConversationItem.MessageItem)?.content ?: (it as ConversationItem.TurnHeader).fullText }
        assertEquals(listOf("session opened", "q3", "r3"), shown)
    }

    @Test fun aRowWhoseLoggedNeighboursAllLeftTheWindowStillGoes() {
        val store = TranscriptStore()
        val state = TranscriptState(threadId = "th")
        store.reconcile(logged, state)
        store.appendStatus("about the old turn")
        val newer = ConversationItem.TurnHeader(transcriptId(40), "You", "later", "later", "t9", 90)
        store.reconcile(ThreadSnapshot("th", listOf(newer)), state)
        assertEquals(listOf(newer.id), store.snapshot().map { it.id })
    }
}
