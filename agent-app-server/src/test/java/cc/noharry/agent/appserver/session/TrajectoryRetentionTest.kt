@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
)

package cc.noharry.agent.appserver.session

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.*
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A short version of the audit's single-process turn/read/switch churn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class TrajectoryRetentionTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var scope: CoroutineScope
    private lateinit var client: ServerClient

    @Test fun leftConversationsReleaseTrajectoryAndReopenFromTheSameLog() {
        AppServerTesting.reset()
        start()
        val first: String
        val before: Pair<ThreadSnapshot, List<TrajectoryRunGroup>>
        try {
            first = newTurn(0)
            runTurn(first, 1, count = 2)
            before = read(first)
            val olderEvent = before.second.last().records.firstNotNullOf { it.eventId }
            val raw = readRaw(first, olderEvent)
            assertNotNull(raw.text)
            val used = List(55) { newTurn(it + 2) } + first
            onMain { delay(1_000) }
            assertTrue("left conversations still retain ${retainedCount()} trajectory states", retainedCount() <= 1)
            onMain { withTimeout(10_000) { while (used.count { AppConversationStores.forContext(app).isLoaded(it) } > 48) delay(10) } }
            assertEquals(raw, readRaw(first, olderEvent))
            assertEquals(before, read(first))
        } finally {
            stop()
        }

        start()
        try {
            onMain { withTimeout(30_000) { while (client.state.value.sessions.none { it.sessionId == first }) delay(10) } }
            assertEquals(before, read(first))
        } finally {
            stop()
        }
    }

    private fun read(id: String): Pair<ThreadSnapshot, List<TrajectoryRunGroup>> = onMain {
        client.request(ClientRequests.THREAD_SELECT, ThreadIdParams(id))
        withTimeout(15_000) {
            while (client.state.value.trajectory.let { it.sessionId != id || it.refreshing || it.runGroups.size != 2 }) delay(10)
        }
        client.state.value.trajectory.runGroups.forEach {
            client.request(SettingsRequests.TRAJECTORY_LOAD_RUN, IdParams(it.runId))
        }
        withTimeout(15_000) {
            while (client.state.value.trajectory.runGroups.any { group -> group.records.none { it.id.value.endsWith(":replay") } }) delay(10)
        }
        val snapshot = client.request(ClientRequests.THREAD_READ, ThreadIdParams(id))
        snapshot to client.state.value.trajectory.runGroups
    }

    private fun readRaw(id: String, eventId: String) = onMain {
        client.request(SettingsRequests.TRAJECTORY_RAW, TrajectoryRawParams(id, eventId))
    }

    private fun newTurn(turn: Int): String =
        onMain { client.request(ClientRequests.THREAD_START, Empty).threadId }.also { runTurn(it, turn, count = 1) }

    private fun runTurn(id: String, turn: Int, count: Int) = onMain {
        client.request(ClientRequests.TURN_START, TurnStartParams("question $turn"))
        withTimeout(15_000) {
            while (client.state.value.sessions.none { it.sessionId == id && it.turnCount == count } ||
                id in client.state.value.runningThreads) delay(10)
        }
    }

    private fun retainedCount(): Int {
        val repository = RuntimeSession.javaClass.getDeclaredField("trajectoryRepository").apply { isAccessible = true }.get(RuntimeSession)
        val states = repository.javaClass.getDeclaredField("sessions").apply { isAccessible = true }.get(repository) as Map<*, *>
        return states.size
    }

    private fun start() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppConversationStores.storageForTests = JdbcLogStorage.Factory()
        AppServer.install(app, AppServerConfig(name = "trajectory-retention", simulatedBackend = true, simulatedModel = { FinishModel }))
        client = ServerClient(AppServer.connect(app), ClientInfo("trajectory-retention"), ClientCapabilities(trajectory = true), scope = scope)
        onMain { client.connect() }
        onMain { withTimeout(30_000) { while (RuntimeSession.currentThread() == null) delay(10) } }
    }

    private fun stop() {
        onMain { RuntimeSession.stopAllRuns().join(); client.close() }
        scope.cancel()
        AppServerTesting.reset()
    }

    private fun <T> onMain(block: suspend () -> T): T {
        val running = scope.async { block() }
        val until = System.nanoTime() + Duration.ofSeconds(40).toNanos()
        while (!running.isCompleted && System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            Thread.sleep(2)
        }
        check(running.isCompleted) { "Main dispatcher timed out" }
        return runBlocking { running.await() }
    }

    private object FinishModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flowOf(
            ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""),
            ModelEvent.Completed,
        )
    }
}
