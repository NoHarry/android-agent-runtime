@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.server.AppServerTesting
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An attached host takes over a headless coordinator's feed and its notifications. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SessionBindingAttachTest {
    @Test fun attachingAfterHeadlessReadinessReplacesItsCallbackAndParentsTheFeedToTheAttachedHost() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        val coordinator = SessionCoordinator(TranscriptStore())
        val headless = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val attached = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val changed = AtomicInteger()
        val store = AppConversationStores.forContext(app)
        try {
            store.open()
            coordinator.bindFeed(app, headless) {}
            val id = coordinator.activeSessionId
            withTimeout(10_000) { while (!coordinator.isAdmitted(id)) delay(5) }
            coordinator.bindFeed(app, attached) { changed.incrementAndGet() }
            store.record(id, RecordedTurn("first question", "first answer", "fixture"))
            awaitAnswer(coordinator, id, changed, "first answer")
            headless.cancel() // Its lifetime must no longer own the feed after a host attaches.
            val before = changed.get()
            store.record(id, RecordedTurn("second question", "second answer", "fixture"))
            awaitAnswer(coordinator, id, changed, "second answer", before)
            assertTrue("Replacing a binding must not cancel the new host's parent", attached.isActive)
        } finally {
            coordinator.closeFeed(); headless.cancel(); attached.cancel(); AppServerTesting.reset()
        }
    }

    private suspend fun awaitAnswer(coordinator: SessionCoordinator, id: String, changed: AtomicInteger, text: String, after: Int = 0) {
        withTimeout(10_000) {
            while (changed.get() <= after || coordinator.storedItems(id).none {
                it is ConversationItem.MessageItem && it.content == text
            }) delay(5)
        }
    }
}
