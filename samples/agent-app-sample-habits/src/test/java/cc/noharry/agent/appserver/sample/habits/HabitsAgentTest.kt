package cc.noharry.agent.appserver.sample.habits

// guide:start test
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
 * Tally's turns offline over canonical [AndroidAppServerHost] and `.flog` storage. All shared-server
 * scenarios run in one test method with [AppServerTesting.reset] before and after.
 */
@OptIn(InternalAppServerApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HabitsAgentTest {
    @Test
    fun habitsAndPluginChangesInOneApplicationProcess() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        onMain {
            HabitsAgent.resetForTests()
            AppServerTesting.reset()
        }
        val host = installHabitsHost(app)
        try {
            val scenarios: List<(Application) -> Unit> = listOf(
                ::aResetNobodyAllowedChangesNothing,
                ::aConversationThatNeverFoundThePluginsToolFindsItOnceThePluginIsOn,
                ::aPluginsToolWorksAgainInTheConversationThatCalledItWhileItWasOff,
                ::loggingTwiceOnOneDayCountsOneDay,
            )
            scenarios.forEach { scenario ->
                onMain {
                    HabitsAgent.newConversation(app)
                    HabitsAgent.setPlugin(app, HabitListPlugin.PLUGIN_ID, true)
                }
                scenario(app)
            }
        } finally {
            onMain {
                HabitsAgent.resetForTests()
                AppServerTesting.reset()
                host.profileDir.deleteRecursively()
            }
        }
    }

    private fun loggingTwiceOnOneDayCountsOneDay(app: Application) {
        assertEquals("Logged running; streak 1.", ask(app, "log running"))
        assertEquals("Logged running; streak 1.", ask(app, "log running"))
        assertEquals("Streak for running: 1.", ask(app, "streak for running"))
    }

    private fun aResetNobodyAllowedChangesNothing(app: Application) {
        ask(app, "log swimming")
        assertEquals("Not done: forgetting a habit was not allowed.", ask(app, "reset swimming"))
        assertEquals("Streak for swimming: 1.", ask(app, "streak for swimming"))
        assertEquals("Reset swimming.", ask(app, "reset swimming", allowReset = true))
        assertEquals("Streak for swimming: 0.", ask(app, "streak for swimming"))
    }

    private fun aPluginsToolWorksAgainInTheConversationThatCalledItWhileItWasOff(app: Application) {
        ask(app, "log reading")
        assertTrue(ask(app, "list my habits").contains("reading"))
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.PLUGIN_ID, false) }
        assertEquals("Not done: that is turned off right now.", ask(app, "list my habits"))
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.PLUGIN_ID, true) }
        assertTrue(ask(app, "list my habits").contains("reading"))
    }

    private fun aConversationThatNeverFoundThePluginsToolFindsItOnceThePluginIsOn(app: Application) {
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.PLUGIN_ID, false) }
        ask(app, "log cycling")
        assertEquals("Not done: that is turned off right now.", ask(app, "list my habits"))
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.PLUGIN_ID, true) }
        assertTrue(ask(app, "list my habits").contains("cycling"))
    }

    private fun ask(app: Application, text: String, allowReset: Boolean = false): String =
        onMain { HabitsAgent.ask(app, text, allowReset) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val running = CoroutineScope(Dispatchers.Main).async { block() }
        val until = System.currentTimeMillis() + WAIT_MS
        while (!running.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(IDLE_MS))
            Thread.sleep(IDLE_MS)
        }
        return running.getCompleted()
    }

    private companion object {
        const val WAIT_MS = 20_000L
        const val IDLE_MS = 5L
    }
}
// guide:end test
