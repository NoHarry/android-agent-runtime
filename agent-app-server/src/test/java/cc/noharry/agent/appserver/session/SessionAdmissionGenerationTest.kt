@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.server.AppServerTesting
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A storage result cannot publish into a replacement generation while its caller was suspended. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SessionAdmissionGenerationTest {
    @Test fun aReturnedPublicViewCannotOverwriteTheResetViewBeforeItsOldContinuationResumes() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        val coordinator = SessionCoordinator(TranscriptStore())
        val queued = LinkedBlockingQueue<Runnable>()
        val caller = CoroutineScope(SupervisorJob() + object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { queued.add(block) }
        })
        try {
            AppConversationStores.forContext(app).open()
            val old = caller.async { coordinator.ensureReady(app) }
            checkNotNull(queued.poll(10, TimeUnit.SECONDS)) { "The old admission did not start." }.run()
            // publicView completed on IO; hold its continuation before it can publish the returned credential view.
            val resume = checkNotNull(queued.poll(10, TimeUnit.SECONDS)) { "The public view did not return from storage." }
            coordinator.invalidate()
            val expected = view(coordinator)
            resume.run()
            assertTrue(withTimeout(10_000) { runCatching { old.await() }.exceptionOrNull() } is IllegalStateException)
            assertSame("A rejected old generation must not overwrite even the public text view", expected, view(coordinator))
        } finally { coordinator.invalidate(); caller.cancel(); AppServerTesting.reset() }
    }

    private fun view(coordinator: SessionCoordinator): Any {
        val fields = coordinator.javaClass.getDeclaredField("fields").apply { isAccessible = true }.get(coordinator)
        return fields.javaClass.getDeclaredField("publicText").apply { isAccessible = true }.get(fields)
    }
}
