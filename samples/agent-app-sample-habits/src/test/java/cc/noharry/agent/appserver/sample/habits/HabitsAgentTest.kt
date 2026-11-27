package cc.noharry.agent.appserver.sample.habits

// guide:start test
import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.server.AppServer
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
 * Tally's turns, offline: the same [habitsConfig] as [HabitsApplication] installs the server with its script, and each turn goes
 * in and comes out through the protocol, as the service's do on a device.
 *
 * The scenarios run in one test, sharing the Application, server, client and main looper for one process lifetime.
 * Robolectric resets the looper between test methods, which can strand this process's suspended client or refresh.
 * The fixture installs the public config once; each scenario starts its own conversation, turns the plugin on and
 * uses habits no other scenario does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HabitsAgentTest {
    private val app: Application get() = sharedApp ?: ApplicationProvider.getApplicationContext<Application>().also { sharedApp = it }

    private fun aConversationOfItsOwn() = onMain {
        if (!installed) {
            AppServer.install(app, habitsConfig())
            installed = true
        }
        HabitsAgent.newConversation(app)
        HabitsAgent.setPlugin(app, HabitListPlugin.id, true)
    }

    @Test
    fun habitsAndPluginChangesInOneApplicationProcess() {
        val scenarios = listOf(
            ::aResetNobodyAllowedChangesNothing,
            ::aConversationThatNeverFoundThePluginsToolFindsItOnceThePluginIsOn,
            ::aPluginsToolWorksAgainInTheConversationThatCalledItWhileItWasOff,
            ::loggingTwiceOnOneDayCountsOneDay,
        )
        scenarios.forEach { scenario -> aConversationOfItsOwn(); scenario() }
    }

    private fun loggingTwiceOnOneDayCountsOneDay() {
        assertEquals("Logged running; streak 1.", ask("log running"))
        assertEquals("Logged running; streak 1.", ask("log running"))
        assertEquals("Streak for running: 1.", ask("streak for running"))
    }

    private fun aResetNobodyAllowedChangesNothing() {
        ask("log swimming")
        // HabitsAgent refuses the approval; the model is told CONFIRMATION_DENIED and the tool does not run.
        assertEquals("Not done: forgetting a habit was not allowed.", ask("reset swimming"))
        assertEquals("Streak for swimming: 1.", ask("streak for swimming"))
        assertEquals("Reset swimming.", ask("reset swimming", allowReset = true))
        assertEquals("Streak for swimming: 0.", ask("streak for swimming"))
    }

    private fun aPluginsToolWorksAgainInTheConversationThatCalledItWhileItWasOff() {
        ask("log reading")
        assertTrue(ask("list my habits").contains("reading"))
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.id, false) }
        // The conversation found the tool before: the call is refused as TOOL_UNAVAILABLE, its server being off.
        assertEquals("Not done: that is turned off right now.", ask("list my habits"))
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.id, true) }
        assertTrue(ask("list my habits").contains("reading"))
    }

    private fun aConversationThatNeverFoundThePluginsToolFindsItOnceThePluginIsOn() {
        // Off from the start: no search of this conversation shows the plugin's tool.
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.id, false) }
        ask("log cycling")
        // Its search does not find the tool: the script ends the turn saying so.
        assertTrue(ask("list my habits").contains("mcp__habit_list__list_habits is not among the tools search_tools found"))
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.id, true) }
        assertTrue(ask("list my habits").contains("cycling"))
    }

    /** One turn. */
    private fun ask(text: String, allowReset: Boolean = false): String = onMain { HabitsAgent.ask(app, text, allowReset) }

    /** [block] on the main thread, which the test is: the main looper is turned until it is done. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val running = CoroutineScope(Dispatchers.Main).async { block() }
        val until = System.currentTimeMillis() + WAIT_MS
        while (!running.isCompleted && System.currentTimeMillis() < until) {
            // Its clock moves only when told: a delay on the main thread waits for this.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(IDLE_MS))
            Thread.sleep(IDLE_MS)
        }
        return running.getCompleted()
    }

    private companion object {
        var sharedApp: Application? = null
        var installed = false
        const val WAIT_MS = 20_000L
        const val IDLE_MS = 5L
    }
}
// guide:end test
