@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranscriptFeedTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun knownEphemeralCursorsResolveTheirSourceBoundaryAndUnknownOnesAreRefused() {
        val store = TranscriptStore()
        store.appendStatus("before history loaded")
        val before = store.snapshot().single().id
        val row = ConversationItem.MessageItem(transcriptId(2), cc.noharry.agent.appserver.protocol.TranscriptRole.ASSISTANT, "logged")
        store.reconcile(ThreadSnapshot("th", listOf(row)), TranscriptState(threadId = "th"))
        assertEquals(row.id, store.persistentCursor(before))
        store.appendStatus("after logged row")
        assertNull(store.persistentCursor(store.snapshot().last().id))
        assertTrue(runCatching { store.persistentCursor(Long.MIN_VALUE) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun followedRecordsRefreshTheSameIdsAndAReleasedFeedCannotPublish() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val published = MutableStateFlow(ThreadSnapshot("th", emptyList()))
        var publications = 0
        val feed = TranscriptFeed(store, scope, publish = { _, page, _ -> publications++; published.value = page.snapshot; page })
        try {
            store.record("th", RecordedTurn("first title", "first reply", "doubao", turnId = "one"))
            val first = feed.follow("th")
            store.record("th", RecordedTurn("second", "second reply", "doubao", turnId = "two"))
            val second = withTimeout(5_000) { published.first { page -> page.items.any {
                it is ConversationItem.MessageItem && it.content == "second reply"
            } } }
            assertEquals(first.items, second.items.take(first.items.size))
            assertEquals(second.items.size, second.items.map { it.id }.distinct().size)
            assertEquals("first title", store.listThreads().single().title)
            feed.release("th")
            val count = publications
            store.record("th", RecordedTurn("third", "third reply", "doubao", turnId = "three"))
            assertEquals(6, feed.refresh("th").items.size)
            assertEquals(count, publications)
        } finally { feed.closeAndJoin(); scope.cancel(); store.closeAndJoin() }
    }

    @Test fun reconciliationPreservesAStreamingRowAndAnchorsEphemeralRowsWithoutReassigningIds() {
        val store = TranscriptStore()
        val header = ConversationItem.TurnHeader(transcriptId(2), "You", "hello", "hello", "one", 20)
        val state = TranscriptState(threadId = "th")
        store.reconcile(ThreadSnapshot("th", listOf(header)), state)
        store.recordThreadEvent(cc.noharry.agent.ThreadEvent.ItemStarted(cc.noharry.agent.ThreadItem.AgentMessage("3.1", "one", "stream")),
            cc.noharry.agent.appserver.protocol.ConfirmationMode.ASK_EVERY_TIME)
        store.appendStatus("ephemeral")
        val before = store.snapshot()
        store.reconcile(ThreadSnapshot("th", listOf(header)), state)
        assertEquals(before.map { it.id }, store.snapshot().map { it.id })
        assertEquals("stream", (store.snapshot()[1] as ConversationItem.MessageItem).content)
        assertTrue(store.snapshot().last().id < 0)
    }
}
