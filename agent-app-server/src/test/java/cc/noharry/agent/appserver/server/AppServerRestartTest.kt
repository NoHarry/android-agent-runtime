@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.model.CONTEXT_WINDOW_PREFS
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.session.AppConversationStores
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Reset must release the actual server, rather than only reopen its database under an old publisher. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AppServerRestartTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root = Files.createTempDirectory("app-server-restart").toFile()
    private val base: Application = ApplicationProvider.getApplicationContext()

    @Test fun resetDropsTheOldPublisherConnectionsAndRuntimeListenerLeases() {
        val before = listenerCounts()
        val app = RestartApplication(base, File(root, "first"))
        val stopped = AtomicInteger()
        val client = connect(app, listOf(object : AppServerPlugin {
            override val id = "restart-stop"
            override fun apply(ctx: PluginContext) { ctx.onStop { stopped.incrementAndGet() } }
        }))
        val original = checkNotNull(hub())
        try {
            assertEquals(before.map { it + 1 }, listenerCounts())
            assertEquals(1, original.connectionCount)
            assertEquals(1, app.windowListeners.size)
            AppServerTesting.reset()
            assertNull("The next connection must construct a new server and publisher", hub())
            assertEquals("Both runtime listener leases must be detached", before, listenerCounts())
            assertFalse("The old hub's transport jobs must be cancelled", original.scope.isActive)
            assertEquals(0, original.connectionCount)
            assertTrue("The context-window preferences listener must be unregistered", app.windowListeners.isEmpty())
            assertEquals(1, stopped.get())
            AppServerTesting.reset()
            assertEquals("A repeated reset must not stop the plugin twice", 1, stopped.get())
        } finally {
            client.close(); AppServerTesting.reset(); scope.cancel(); root.deleteRecursively()
        }
    }

    @Test fun aFreshServerUsesTheNewApplicationsStoreWithoutRetainingTheFirstRoot() {
        val first = RestartApplication(base, File(root, "first"))
        val second = RestartApplication(base, File(root, "second"))
        var client = connect(first)
        val original = hub()
        try {
            onMain { AppConversationStores.forContext(first).startThread("first-root") }
            client.close(); AppServerTesting.reset()
            client = connect(second)
            assertNotSame("Restart must replace the publisher and backend", original, hub())
            onMain { AppConversationStores.forContext(second).startThread("second-root") }
            assertFalse(onMain { AppConversationStores.forContext(second).logStatus("first-root").exists })
            assertTrue(onMain { AppConversationStores.forContext(second).logStatus("second-root").exists })
        } finally {
            client.close(); AppServerTesting.reset(); scope.cancel(); root.deleteRecursively()
        }
    }

    private fun connect(app: Application, plugins: List<AppServerPlugin> = emptyList()): ServerClient {
        AppServer.install(app, AppServerConfig("restart-test", plugins = plugins))
        return ServerClient(AppServer.connect(app), ClientInfo("restart-test"), scope = scope).also {
            onMain { it.connect() }
        }
    }

    private fun hub(): ServerHub? = AppServer.javaClass.getDeclaredField("hub").apply { isAccessible = true }.get(AppServer) as ServerHub?

    private fun listenerCounts(): List<Int> = listOf("listeners", "unstartedListeners").map {
        (RuntimeSession.javaClass.getDeclaredField(it).apply { isAccessible = true }.get(RuntimeSession) as Collection<*>).size
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val running = scope.async { block() }
        val until = System.nanoTime() + 30_000_000_000
        while (!running.isCompleted && System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5)); Thread.sleep(5)
        }
        return running.getCompleted()
    }
}

private class RestartApplication(base: Application, private val root: File) : Application() {
    val windowListeners = linkedSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
    init { attachBaseContext(base) }
    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
    override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
    override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val original = super.getSharedPreferences(name, mode)
        if (name != CONTEXT_WINDOW_PREFS) return original
        return object : SharedPreferences by original {
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
                windowListeners += listener
                original.registerOnSharedPreferenceChangeListener(listener)
            }
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
                windowListeners -= listener
                original.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
    }
}
