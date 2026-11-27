@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.SideUsage
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.agent.appserver.protocol.UsageRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.usage.BufferedPluginUsage
import cc.noharry.agent.appserver.usage.UsageStore
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An explicit usage read waits for an accepted stop batch without blocking the caller's thread. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class UsageReadFenceTest {
    @Before fun resetBefore() = AppServerTesting.reset()
    @After fun resetAfter() = AppServerTesting.reset()

    @Test fun aReadSuspendsUntilTheStoppedPluginsAcceptedUsageBecomesDurable() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        UsageStore.init(app)
        lateinit var usage: BufferedPluginUsage
        val host = PluginHost(app, listOf(object : AppServerPlugin {
            override val id = "usage-read"
            override fun apply(ctx: PluginContext) { usage = ctx.usage as BufferedPluginUsage }
        }))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            host.startAll()
            gateAppend(usage, entered, release)
            usage.record(null, "fixture", "fixture-model", ModelUsage(1, 9))
            host.setEnabled("usage-read", false)
            withTimeout(10_000) { entered.await() }
            val reading = async(start = CoroutineStart.UNDISPATCHED) { readUsage(app) }
            assertFalse("READ must suspend rather than return the ledger before the accepted batch", reading.isCompleted)
            assertNull("READ must wait for the suspended storage append", withTimeoutOrNull(500) { reading.await() })
            release.complete(Unit)
            val result = withTimeout(10_000) { reading.await() }
            assertEquals(9, result.days.values.sumOf { it["fixture-model"]?.inputTokens ?: 0L })
        } finally {
            release.complete(Unit)
            host.closeForTests()
        }
    }

    /** Pause the real buffer at its storage boundary; all production registry, route and log paths still run. */
    @Suppress("UNCHECKED_CAST")
    private fun gateAppend(usage: BufferedPluginUsage, entered: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) {
        val field = usage.javaClass.getDeclaredField("append").apply { isAccessible = true }
        val original = field.get(usage) as suspend (String?, SideUsage) -> Unit
        val gated: suspend (String?, SideUsage) -> Unit = { thread, value ->
            entered.complete(Unit); release.await(); original(thread, value)
        }
        field.set(usage, gated)
    }

    private suspend fun readUsage(app: Application): UsageData {
        var read: (suspend (Empty) -> UsageData)? = null
        with(UsageRoutes(app)) { object : RouteTable {
            @Suppress("UNCHECKED_CAST")
            override fun <P, R> on(method: RequestMethod<P, R>, block: suspend (P) -> R) {
                if (method.name == UsageRequests.READ.name) read = block as suspend (Empty) -> UsageData
            }
        }.install() }
        return checkNotNull(read)(Empty)
    }
}
