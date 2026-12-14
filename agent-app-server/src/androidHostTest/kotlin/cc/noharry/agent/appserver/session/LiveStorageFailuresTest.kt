package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.TranscriptRole
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Q4: a turn id names a turn only within its conversation; another conversation's real process end stays as it is. */
class LiveStorageFailuresTest {
    private fun ended(id: Long, turn: String) =
        ConversationItem.MessageItem(id, TranscriptRole.ERROR, "PROCESS_ENDED: The app stopped before the turn ended.", turnId = turn)

    @After fun forget() = LiveStorageFailures.forget(null)

    @Test fun aReplacementErrorUsesTheCredentialViewEvenBeforeAStoreOpens() {
        LiveStorageFailures.record("th", "turn", "STORAGE_FAILED", "Basic YTpi")
        val row = LiveStorageFailures.shown("th", listOf(ended(1, "turn"))).single() as ConversationItem.MessageItem
        assertEquals("STORAGE_FAILED: Basic [redacted]", row.content)
    }

    @Test fun aStorageFailureInOneConversationNeverRelabelsAnotherConversationsTurnOfTheSameId() {
        LiveStorageFailures.record("conv-b", "task-1", "STORAGE_FAILED", "The turn could not be logged.")
        val other = LiveStorageFailures.shown("conv-a", listOf(ended(1, "task-1")))
        assertEquals("conv-a's real process end stays", "PROCESS_ENDED: The app stopped before the turn ended.", (other.single() as ConversationItem.MessageItem).content)
        val own = LiveStorageFailures.shown("conv-b", listOf(ended(2, "task-1")))
        assertEquals("conv-b's own turn says the storage", "STORAGE_FAILED: The turn could not be logged.", (own.single() as ConversationItem.MessageItem).content)
        LiveStorageFailures.forget("conv-b")
        assertEquals("forgotten with its conversation", "PROCESS_ENDED: The app stopped before the turn ended.",
            (LiveStorageFailures.shown("conv-b", listOf(ended(3, "task-1"))).single() as ConversationItem.MessageItem).content)
    }
}
