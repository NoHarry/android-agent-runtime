@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.noharry.agent.appserver.session

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.skills.AppSubagents
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A queued new-session job belongs to the store generation that scheduled it, even before its body starts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SessionScopeClearRegressionTest {
    @Test fun clearingAndRebindingCannotRunAnOldQueuedSessionCreationAgainstTheNewStore() = runTest {
        val app: Application = ApplicationProvider.getApplicationContext()
        val parent = SupervisorJob()
        val scheduler = TestCoroutineScheduler()
        val controlled = CoroutineScope(parent + StandardTestDispatcher(scheduler))
        val coordinator = SessionCoordinator(TranscriptStore())
        try {
            AppConversationStores.forContext(app).open()
            coordinator.bindFeed(app, controlled) {}
            coordinator.newSession(app) // startSelected is queued, but its body has not read fields.conversations yet.
            val staleId = coordinator.activeSessionId
            AppConversationStores.close(app)
            AppSubagents.forgetAndJoin()
            assertTrue(coordinator.clearAllRuntimeData(app).ok)
            AppConversationStores.reopen(app)
            coordinator.bindFeed(app, controlled) {}
            val current = AppConversationStores.forContext(app)
            // Let queued work run on the test dispatcher and finish its real storage operations on IO.
            withContext(Dispatchers.Default) {
                withTimeout(10_000) {
                    repeat(20) { scheduler.runCurrent(); delay(10) }
                    while (!coordinator.isAdmitted(coordinator.activeSessionId)) { scheduler.runCurrent(); delay(10) }
                }
            }
            assertFalse("the old queued startSelected must not resurrect its id in the cleared store", current.logStatus(staleId).exists)
            assertTrue("the new generation still admits its selected thread", current.logStatus(coordinator.activeSessionId).exists)
            assertTrue("invalidation must not cancel the host's parent scope", parent.isActive)
        } finally {
            coordinator.invalidate()
            parent.cancel()
            scheduler.runCurrent()
            AppConversationStores.reopen(app)
            AppConversationStores.resetForTests()
            AppSubagents.forgetAndJoin()
        }
    }
}
