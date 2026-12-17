package cc.noharry.agent.appserver.sample.timer

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.InternalAppServerApi
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Pip's turns offline over canonical [AndroidAppServerHost] and `.flog` storage, including dynamic plugin
 * install/uninstall. Shared-server scenarios run in one test method with [AppServerTesting.reset] before and after.
 */
@OptIn(InternalAppServerApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TimerAgentTest {
    @Test
    fun timersAndDynamicPluginInOneProcess() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        onMain {
            TimerAgent.resetForTests()
            AppServerTesting.reset()
        }
        try {
            val host = installTimerHost(app)
            verifyPluginLifecycle(app)
            verifyTimerCommands(app)
            onMain {
                TimerAgent.resetForTests()
                AppServerTesting.reset()
                host.profileDir.deleteRecursively()
            }
        } finally {
            onMain {
                TimerAgent.resetForTests()
                AppServerTesting.reset()
            }
        }
    }

    private fun verifyPluginLifecycle(app: Application) {
        assertTrue(ask(app, "how many ml in 2 cups").contains("Unknown tool 'cups_to_ml'"))
        // guide:start install-test
        assertEquals("installed com.example.kitchen.measures", onMain { TimerAgent.installMeasures(app) })
        assertEquals("That is 473 ml.", ask(app, "how many ml in 2 cups"))
        assertTrue(onMain { TimerAgent.removeMeasures() })
        // guide:end install-test
        assertTrue(ask(app, "how many ml in 2 cups").contains("Unknown tool 'cups_to_ml'"))
    }

    private fun verifyTimerCommands(app: Application) {
        assertEquals("Started the egg timer for 300 seconds.", ask(app, "start a 5 minute egg timer"))
        assertTrue(ask(app, "list my timers").startsWith("Running: egg ("))
        assertEquals("Cancelled the egg timer.", ask(app, "cancel the egg timer"))
        assertEquals("No timers are running.", ask(app, "list my timers"))
        assertEquals("That didn't work: timers longer than 4 hours are not allowed.", ask(app, "start a 6 hour brisket timer"))
        assertEquals("I'm Pip, the kitchen timer. Ask me to start, list or cancel a timer.", ask(app, "hello"))
    }

    private fun ask(app: Application, text: String): String = onMain { TimerAgent.ask(app, text) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val running = CoroutineScope(Dispatchers.Main).async { block() }
        val until = System.currentTimeMillis() + TURN_MS
        while (!running.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(IDLE_MS))
            Thread.sleep(IDLE_MS)
        }
        return running.getCompleted()
    }

    private companion object {
        const val TURN_MS = 20_000L
        const val IDLE_MS = 5L
    }
}
