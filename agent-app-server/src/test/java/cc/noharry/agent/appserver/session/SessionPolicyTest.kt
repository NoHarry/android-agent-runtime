@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
)

package cc.noharry.agent.appserver.session

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.PreferenceRequests
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SessionPolicyTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient
    private val store get() = AppConversationStores.forContext(app)

    @Test fun legacyPolicyFieldsKeepAllConversationsThroughNewChatsAndRestart() {
        AppServerTesting.reset()
        assertTrue(sessionPrefs().edit().putBoolean("max_sessions_on", true).putInt("max_sessions", 5).commit())
        lateinit var ids: List<String>
        withServer {
            ids = conversations(25)
            repeat(2) { onMain { client.request(ClientRequests.THREAD_START, Empty) } }
            prune()
            assertEquals("new chats with stored legacy fields", ids.toSet(), remaining(ids))
        }
        withServer {
            assertEquals("after restarting", ids.toSet(), remaining(ids))
            val legacyRequest = RequestMethod(PreferenceRequests.SET_SESSION_POLICY.name, JsonObject.serializer(), Empty.serializer())
            onMain {
                client.request(legacyRequest, buildJsonObject {
                    put("everyWake", true)
                    put("idleMinutes", 17)
                    put("maxSessions", 5)
                    put("limitSessions", true)
                })
            }
            assertTrue(SessionSettings.policy.value.everyWake)
            assertEquals(17, SessionSettings.policy.value.idleMinutes)
            repeat(2) { onMain { client.request(ClientRequests.THREAD_START, Empty) } }
            prune()
            assertEquals("new chats with legacy request fields", ids.toSet(), remaining(ids))
        }
    }

    @Test fun withDefaultSettingsTwentyFiveConversationsAllStay() = withServer {
        val ids = conversations(25)
        onMain { RuntimeSession.selectSession(app, ids.last()) }
        prune()
        assertEquals(ids.toSet(), remaining(ids))
    }

    @Test fun allConversationsStayWhenUpgradingWithAnOldStoredCount() {
        sessionPrefs().edit().clear().putBoolean("new_session_every_wake", false).putInt("new_session_idle_minutes", 5)
            .putInt("max_sessions", 20).commit()
        withServer {
            val ids = conversations(25)
            onMain { RuntimeSession.selectSession(app, ids.last()) }
            prune()
            assertEquals(ids.toSet(), remaining(ids))
        }
    }

    @Test fun changingIdleMinutesKeepsAllConversations() = withServer {
        val ids = conversations(22)
        onMain { RuntimeSession.selectSession(app, ids.last()) }
        val policy = SessionSettings.policy.value
        onMain { client.request(PreferenceRequests.SET_SESSION_POLICY, policy.copy(idleMinutes = policy.idleMinutes + 5)) }
        onMain { delay(500) }
        assertEquals("saving idle minutes keeps all conversations", ids.toSet(), remaining(ids))
    }

    private fun conversations(count: Int): List<String> = onMain {
        (1..count).map { i -> "conversation-$i".also { id -> store.record(id, RecordedTurn("q$i", "a$i", "chat")); delay(2) } }
            .also { ConversationInputsCache.forContext(app).refresh(it.last()) }
    }

    private fun prune() = onMain(virtualStepMs = 50) { RuntimeSession.pruneSessions(app).join() }

    private fun remaining(ids: List<String>): Set<String> = onMain { store.listThreads().map { it.id }.filter { it in ids }.toSet() }

    private fun sessionPrefs() = app.getSharedPreferences("app_server_sessions", Context.MODE_PRIVATE)

    private fun withServer(block: () -> Unit) {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppServer.install(app, AppServerConfig(name = "session-policy", simulatedBackend = true))
        client = ServerClient(AppServer.connect(app), ClientInfo("session-policy"), scope = scope)
        try {
            onMain { client.connect() }
            onMain { withTimeout(30_000) { while (RuntimeSession.currentThread() == null) delay(10) } }
            block()
        } finally {
            runCatching { onMain { RuntimeSession.stopAllRuns().join(); client.close() } }
            scope.cancel()
            AppServerTesting.reset()
        }
    }

    private fun <T> onMain(virtualStepMs: Long = 5, block: suspend CoroutineScope.() -> T): T {
        val task = scope.async(block = block)
        val deadline = System.nanoTime() + 45_000_000_000L
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(virtualStepMs))
            Thread.sleep(5)
        }
        return runBlocking { withTimeout(1_000) { task.await() } }
    }
}
