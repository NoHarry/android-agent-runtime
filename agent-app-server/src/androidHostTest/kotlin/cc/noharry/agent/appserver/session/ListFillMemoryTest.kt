@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import android.app.Application
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Q10: the list fill after a start lets the logs it read for the list alone go again; the open one stays. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ListFillMemoryTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun store(root: java.io.File) =
        AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })

    @Test fun theLogsReadForTheListAloneAreLetGoAndTheOpenOneStays() = runBlocking {
        val root = temporary.newFolder()
        val ids = (0 until 30).map { "conv-$it" }
        store(root).let { seed ->
            ids.forEach { id -> repeat(2) { t -> seed.record(id, RecordedTurn("question $t of $id", "answer $t of $id", "chat")) } }
            seed.closeAndJoin()
        }
        val store = store(root)
        try {
            store.open()
            val cache = ConversationInputsCache.forTest(store)
            cache.refresh(ids.last(), progress = {})
            assertEquals("every conversation listed", ids.toSet(), cache.listSessions().map { it.sessionId }.toSet())
            val left = withTimeoutOrNull(10_000) {
                while (ids.count(store::isLoaded) > 1) delay(20)
                ids.filter(store::isLoaded)
            } ?: ids.filter(store::isLoaded)
            assertEquals("only the open conversation stays in memory", listOf(ids.last()), left)
            // A list let go is read again on use as before.
            assertTrue(store.readOrNull(ids.first(), TranscriptProjection)?.turns?.size == 2)
        } finally { store.closeAndJoin() }
    }
}
