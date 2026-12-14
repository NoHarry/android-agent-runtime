@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.skills.AppSubagents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AppEmptyThreadTest {
    @Test(timeout = 60_000) fun aNewEmptyThreadRemainsAdmittedForVoiceAndDeliveryWhileTheListHidesIt() = runBlocking(Dispatchers.IO) {
        val app: Application = ApplicationProvider.getApplicationContext()
        val coordinator = SessionCoordinator(TranscriptStore())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            coordinator.adoptActiveSessionId("empty")
            coordinator.bindFeed(app, scope) {}
            coordinator.ensureReady(app)
            assertTrue(coordinator.isAdmitted("empty"))
            assertTrue(coordinator.sessions.isEmpty())
            coordinator.markSessionDeleted("empty")
            assertFalse(coordinator.isAdmitted("empty"))
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            coordinator.closeFeed()
            AppSubagents.forgetAndJoin()
            AppConversationStores.resetForTests()
        }
    }
}
