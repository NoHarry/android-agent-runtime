@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.appserver.session.appConversationRoot
import cc.noharry.agent.runtime.android.AndroidAgentRuntime
import cc.noharry.agent.spi.SessionEventQuery
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The same long-lived facade over Android's platform SQLite driver, including close-before-delete. */
@RunWith(AndroidJUnit4::class)
class TrajectoryColdReadDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun recordsReplayFromAReopenedSharedDatabaseAndDeletionKeepsTheOtherConversation() = runBlocking {
        val root = File(context.noBackupFilesDir, "store-test-${UUID.randomUUID()}")
        fun store() = AppConversations(root, create = { AndroidAgentRuntime.builder(context).storage(root).buildStore() })
        val first = store()
        first.record("one", RecordedTurn("hello", "one", "external", turnId = "turn-one"))
        first.record("two", RecordedTurn("hello", "two", "external", turnId = "turn-two"))
        val expected = first.query(SessionEventQuery("one"))
        val other = first.query(SessionEventQuery("two"))
        first.closeAndJoin()
        val second = store()
        val gateway = TrajectoryEventLogGateway(second)
        try {
            assertEquals(expected, gateway.query(SessionEventQuery("one")))
            assertEquals(expected.filter { it.turnId == "turn-one" }, gateway.replay("one", "turn-one"))
            assertTrue(gateway.deleteSessionRoot("one"))
            assertTrue(root.isDirectory)
            assertEquals(other, gateway.query(SessionEventQuery("two")))
            assertTrue(gateway.deleteAllRoots())
            assertFalse(root.exists())
        } finally { second.closeAndJoin() }
    }

    @Test fun theAppRootIsOneNoBackupDirectory() {
        assertEquals(File(context.noBackupFilesDir, "app-server").canonicalFile, appConversationRoot(context))
    }
}
