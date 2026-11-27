@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.runtime.ActiveRunResources
import cc.noharry.agent.appserver.runtime.clearRuntimeDataDirs
import cc.noharry.agent.builder
import cc.noharry.agent.runtime.log.LogStoreRoots
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A storage root is deleted only once the log stores of this process have let go of it (`docs/design/log-as-source-detail.md`
 * 5.6): a runtime's `close()` returns before its store has closed, so session deletion and "clear runtime data" wait
 * for the stores on the roots they delete, and keep a root whose store stays open (a connection's runtime, such as the
 * ACP server's) instead of deleting it under that store, where its writes would be lost.
 */
class RootDeletionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun deletingAThreadKeepsTheSharedRootUntilTheStoreIsClosed() = runBlocking {
        val base = temporary.newFolder()
        val root = base
        val runtime = runtimeOn(root)
        assertEquals(TurnStatus.COMPLETED, runtime.startThread(ThreadOptions(threadId = SESSION)).run("hello").status)
        runtime.close()
        val gateway = TrajectoryEventLogGateway({ base }, { File(base, it) })
        assertTrue(gateway.deleteSessionRoot(SESSION))
        assertTrue(root.exists())
        assertTrue(gateway.deleteAllRoots())
        assertTrue(LogStoreRoots.busyUnder(root).isEmpty())
        assertFalse(root.exists())
    }

    @Test
    fun aRootWhoseStoreStaysOpenIsKeptAndReported() = runBlocking {
        val base = temporary.newFolder()
        val root = base
        val runtime = runtimeOn(root)
        try {
            runtime.startThread(ThreadOptions(threadId = SESSION))
            val gateway = TrajectoryEventLogGateway({ base }, { File(base, it) }, storeWaitMillis = 50)
            assertFalse(gateway.deleteAllRoots())
            assertTrue(root.isDirectory)
        } finally {
            runtime.closeAndJoin()
        }
    }

    /** "Clear runtime data" deletes every root but one a store still holds open (the ACP server's), and says so. */
    @Test
    fun clearingKeepsTheRootOfAStoreStillOpen() = runBlocking {
        val base = temporary.newFolder("debug-session-event-log")
        val closed = File(base, "closed").also { root -> runtimeOn(root).also { it.startThread() }.closeAndJoin() }
        val acp = File(base, "acp")
        val open = runtimeOn(acp).also { it.startThread() }
        try {
            val result = clearRuntimeDataDirs(listOf(base))
            assertEquals(listOf(base.name), result.failedPaths)
            assertFalse(closed.exists())
            assertTrue(acp.isDirectory)
        } finally {
            open.closeAndJoin()
        }
        assertTrue(clearRuntimeDataDirs(listOf(base)).ok)
        assertFalse(base.exists())
    }

    /** A run's resources joined before a deletion wait for the runtime's store, after closing it. */
    @Test
    fun aRunsResourcesJoinTheirRuntimeAfterClosingIt() = runBlocking {
        val steps = ArrayList<String>()
        val resources = ActiveRunResources(closeRuntime = { steps += "close" }, closeMemorySession = {}, joinRuntime = { steps += "join" })
        resources.closeAndJoin()
        resources.closeAndJoin()
        assertEquals(listOf("close", "join", "join"), steps)
    }

    private fun runtimeOn(root: File): AgentRuntime = AgentRuntime.builder().model(Finish()).storage(root).build()

    private class Finish : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        override fun complete(request: ModelRequest) = flowOf(
            ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""), ModelEvent.Completed,
        )
    }

    private companion object {
        const val SESSION = "a-session"
    }
}
