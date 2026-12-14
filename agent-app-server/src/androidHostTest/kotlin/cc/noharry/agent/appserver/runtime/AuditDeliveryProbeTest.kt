@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * AUDIT PROBES for RuntimeSession.deliver / DeliveryQueue.
 * 1. deliver() on the main thread while the worker (RuntimeSession scope = Main.immediate) holds the journal lock.
 * 2. A model delivery whose runtime never constructs: unbounded retries, and does it block a later said delivery?
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AuditDeliveryProbeTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val constructions = AtomicInteger()
    private lateinit var context: PluginContext
    private lateinit var client: ServerClient
    private val store get() = AppConversationStores.forContext(app)

    @Test fun twoDeliveriesOnTheMainThread() {
        start()
        try {
            onMain { store.startThread(TARGET); store.startThread(OTHER) }
            val main = Thread.currentThread()
            val watchdog = Thread { try { Thread.sleep(15_000); main.interrupt() } catch (_: InterruptedException) {} }
            watchdog.start()
            val outcome = runCatching {
                onMain {
                    context.deliver(Delivery("first", "First", "model text", key = "first", threadId = TARGET) { })
                    context.deliver(Delivery("second", "Second", "said framing", said = "spoken", key = "second", threadId = OTHER) { })
                }
            }
            watchdog.interrupt()
            Thread.interrupted()
            assertNull("deliver() on main must not deadlock", outcome.exceptionOrNull())
        } finally { stop() }
    }

    @Test fun persistentStartupFailure() {
        start()
        try {
            onMain { store.startThread(TARGET); store.startThread(OTHER) }
            val said = AtomicInteger()
            // Off the main thread so the probe matches the original audit probe structure.
            onMain { withContext(Dispatchers.IO) {
                context.deliver(Delivery("shown model request", "Model", "model text", key = "model", threadId = TARGET) { })
                context.deliver(Delivery("shown said", "Said", "said framing", said = "spoken words", key = "said", threadId = OTHER) { said.incrementAndGet() })
            } }
            onMain { delay(20_000) }
            val startups = onMain { store.query(SessionEventQuery(TARGET, types = setOf(SessionEventType.RUN_STARTED))) }
                .count { (it.payload as SessionEventPayload.RunStarted).tag == "startup" }
            val completed = onMain { store.hostLog.read(DeliveriesProjection).completed }
            assertTrue("a later said delivery to another thread should not wait behind a failing one", "said" in completed)
            assertTrue("a persistently failing delivery should not record unbounded failure turns ($startups)", startups <= 2)
        } finally { stop() }
    }

    private fun start() {
        AppServer.install(app, AppServerConfig(name = "audit-delivery", simulatedBackend = true,
            simulatedModel = { constructions.incrementAndGet(); error("fixture constructor failed") },
            plugins = listOf(object : AppServerPlugin {
                override val id = "audit-delivery"
                override fun apply(ctx: PluginContext) { context = ctx }
            })))
        client = ServerClient(AppServer.connect(app), ClientInfo("audit-delivery"), scope = scope)
        onMain { client.connect() }
        onMain { withTimeout(WAIT_MS) { while (RuntimeSession.currentThread() == null) delay(10) } }
    }

    private fun stop() {
        runCatching { onMain { RuntimeSession.stopAllRuns().join(); client.close() } }
        scope.cancel()
        AppServerTesting.reset()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val running = scope.async { block() }
        val until = System.currentTimeMillis() + WAIT_MS
        while (!running.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            Thread.sleep(5)
        }
        return running.getCompleted()
    }

    private companion object { const val TARGET = "audit-target"; const val OTHER = "audit-other"; const val WAIT_MS = 60_000L }
}
