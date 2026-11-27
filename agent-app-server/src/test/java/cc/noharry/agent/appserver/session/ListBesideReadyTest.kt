@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** P7: at a start the list fills beside the readying of the open conversation, not after it. */
class ListBesideReadyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun theListFillsWhileTheOpenConversationIsStillBeingReadied() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })
        try {
            (1..5).forEach { store.record("c$it", RecordedTurn("q$it", "a$it", "chat")) }
            val fields = SessionFields(TranscriptStore()).apply {
                conversations = store
                this.store = ConversationInputsCache.forTest(store)
                activeSessionId = "c5"
            }
            val binding = SessionFeedBinding(fields, store, coroutineContext.job, fields.generation.get())
            // Readying the open conversation takes as long as it takes; the list does not wait for it.
            val starting = launch { binding.initialize { awaitCancellation() } }
            val listed = try {
                withTimeoutOrNull(10_000) { while (fields.sessions.size < 5) delay(10); fields.sessions.size }
            } finally {
                starting.cancelAndJoin()
            }
            assertEquals("every conversation listed while the open one was still being readied", 5, listed)
        } finally {
            store.closeAndJoin()
        }
    }
}
