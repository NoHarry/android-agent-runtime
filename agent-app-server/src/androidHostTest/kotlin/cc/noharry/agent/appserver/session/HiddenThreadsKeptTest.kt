@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
)

package cc.noharry.agent.appserver.session

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.appserver.server.RuntimePerTurn
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** An ACP client's hidden threads survive app chat creation and restart. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class HiddenThreadsKeptTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient

    @Before fun resetServer() = AppServerTesting.reset()

    @Test fun everyHiddenAcpThreadStaysThroughNewSessionsNewChatsAndARestart() {
        start()
        onMain { openAcpSessions((1..25).map { "acp-%02d".format(it) }) }
        stop()

        start()
        onMain { openAcpSessions(listOf("acp-26", "acp-27")) }
        repeat(2) { onMain { client.request(ClientRequests.THREAD_START, Empty) } }
        onMain { RuntimeSession.pruneSessions(app).join() }
        stop()

        start()
        onMain { RuntimeSession.pruneSessions(app).join() }
        val hidden = onMain { AppConversationStores.forContext(app).listThreads().map { it.id }.filter { it.startsWith("acp-") } }
        assertEquals("every hidden ACP thread is kept", 27, hidden.size)
        val listed = onMain { client.request(ClientRequests.THREAD_LIST, Empty) }.threads.map { it.sessionId }
        assertTrue("and none is listed: $listed", listed.none { it.startsWith("acp-") })
        stop()
    }

    /** What an ACP client's session/new does: a hidden thread on its own runtime over the app's store. */
    private suspend fun openAcpSessions(ids: List<String>) {
        val acp = RuntimePerTurn(externalThreads = true) {
            AgentRuntimeBuilder.create().storage(appConversationRoot(app)).projection(TranscriptProjection)
                .apply { AppConversationStores.storageForTests?.let(::storageDriver) }.buildStore()
        }
        try { ids.forEach { acp.startThread(ThreadOptions(threadId = it)) } } finally { acp.closeAndJoin() }
    }

    private fun start() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppConversationStores.storageForTests = JdbcLogStorage.Factory()
        AppServer.install(app, AppServerConfig(name = "hidden", simulatedBackend = true))
        client = ServerClient(AppServer.connect(app), ClientInfo("hidden"), scope = scope)
        onMain { client.connect() }
        onMain { withTimeoutOrNull(30_000) { while (RuntimeSession.currentThread() == null) delay(10) } }
        onMain { delay(1_000) }
    }

    private fun stop() {
        runCatching { onMain { RuntimeSession.stopAllRuns().join(); client.close() } }
        scope.cancel()
        AppServerTesting.reset()
    }

    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T {
        val task = scope.async(block = block)
        val deadline = System.nanoTime() + 60_000_000_000L
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(5)
        }
        return runBlocking { withTimeout(1_000) { task.await() } }
    }
}
