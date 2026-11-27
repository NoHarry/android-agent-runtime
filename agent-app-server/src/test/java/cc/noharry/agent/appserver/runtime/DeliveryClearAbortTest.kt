@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
package cc.noharry.agent.appserver.runtime

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.model.*
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class DeliveryClearAbortTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Test fun aRefusedClearRestartsItsExistingPendingDeliveryWithoutAnotherProducerCall() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Boolean>()
        lateinit var ctx: PluginContext
        val model = object : ModelClient {
            override fun complete(request: ModelRequest) = flow {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                emit(ModelEvent.ToolCall("finish", "finish", """{"response":"done"}"""))
                emit(ModelEvent.Completed)
            }
        }
        AppServer.install(app, AppServerConfig("clear-abort-probe", simulatedBackend = true, simulatedModel = { model },
            plugins = listOf(object : AppServerPlugin {
                override val id = "clear-abort-probe"
                override fun apply(context: PluginContext) { ctx = context }
            })))
        val client = ServerClient(AppServer.connect(app), ClientInfo("clear-abort-probe"), scope = scope)
        try {
            onMain {
                client.connect()
                client.request(ClientRequests.TURN_START, TurnStartParams("hold while clear starts"))
                withTimeout(10_000) { entered.await() }
                ctx.deliver(Delivery("preserved request", "Reminder", "quoted context", said = "preserved reply", key = "preserved-clear"))
                RuntimeSession.clearRuntimeData(app) { done.complete(it) }
                // Drain's 250ms timeout expires while the model ignores cancellation; its storage lease then drains.
                delay(600)
                release.complete(Unit)
                assertFalse(withTimeout(10_000) { done.await() })
                val storage = AppConversationStores.forContext(app)
                val delivered = withTimeoutOrNull(3000) {
                    while (storage.hostLog.events().none { (it.payload as? SessionEventPayload.DeliveryDone)?.key == "preserved-clear" }) delay(10)
                    true
                } ?: false
                assertTrue("A refused clear must resume the preserved queue without another deliver call", delivered)
            }
        } finally {
            release.complete(Unit)
            onMain { RuntimeSession.stopAllRuns().join(); client.close() }
            scope.cancel()
            AppServerTesting.reset()
        }
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val result = scope.async { block() }
        val until = System.currentTimeMillis() + 30_000
        while (!result.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            Thread.sleep(5)
        }
        return result.getCompleted()
    }
}
