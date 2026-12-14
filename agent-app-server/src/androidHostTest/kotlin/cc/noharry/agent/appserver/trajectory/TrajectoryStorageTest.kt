@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.*
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.appserver.session.appConversationRoot
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TrajectoryStorageTest {
    @Test fun everyConversationUsesOneNoBackupRootWithoutPathResolutionSideEffects() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = appConversationRoot(context)
        assertEquals(File(context.noBackupFilesDir, "app-server").canonicalFile, root)
        assertFalse(root.path.startsWith(context.filesDir.path))
        val legacy = File(context.noBackupFilesDir, "debug-session-event-log/legacy/session-events/v1/old")
        legacy.mkdirs()
        File(legacy, "kept").writeText("old")
        assertEquals(root, appConversationRoot(context))
        assertTrue(File(legacy, "kept").isFile)
    }

    @Test fun oneStoreQueriesAndDeletesConversationsIndependentlyAndClearsAfterClosing() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = appConversationRoot(context)
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val gateway = TrajectoryEventLogGateway(store)
        try {
            store.record("first", RecordedTurn("hello", "first reply", "external", turnId = "a"))
            store.record("second", RecordedTurn("hello", "second reply", "external", turnId = "b"))
            val first = gateway.query(SessionEventQuery("first"))
            val second = gateway.query(SessionEventQuery("second"))
            assertTrue(first.isNotEmpty())
            assertTrue(second.isNotEmpty())
            assertTrue(first.all { it.threadId == "first" })
            assertTrue(second.all { it.threadId == "second" })
            assertEquals(first.filter { it.turnId == "a" }, gateway.replay("first", "a"))
            assertTrue(gateway.deleteSessionRoot("first"))
            assertTrue(root.isDirectory)
            assertTrue(gateway.query(SessionEventQuery("first")).isEmpty())
            assertEquals(second, gateway.query(SessionEventQuery("second")))
            assertTrue(gateway.deleteAllRoots())
            assertFalse(root.exists())
        } finally { store.closeAndJoin() }
    }

    @Test fun queryFailuresHaveABoundedReasonAndTheirOriginalCause() = runBlocking {
        val failure = IllegalStateException("store unavailable")
        val access = object : TrajectoryLogAccess {
            override suspend fun query(query: SessionEventQuery): List<SessionEvent> = throw failure
            override suspend fun replay(id: String, turn: String): List<SessionEvent> = emptyList()
            override suspend fun health(id: String) = ThreadLogStatus(id, false, false, false)
            override suspend fun delete(id: String) = true
            override suspend fun clear() = true
        }
        val caught = runCatching { TrajectoryEventLogGateway(access).query(SessionEventQuery("failed")) }.exceptionOrNull()
        assertTrue(caught is TrajectoryEventLogFailure)
        assertEquals(TrajectoryEventLogReason.QUERY_FAILED, (caught as TrajectoryEventLogFailure).reasonCode)
        assertSame(failure, caught.cause)
    }
}
