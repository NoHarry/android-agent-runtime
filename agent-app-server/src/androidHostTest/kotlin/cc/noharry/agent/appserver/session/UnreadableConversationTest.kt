@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
)

package cc.noharry.agent.appserver.session

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.RowCursor
import cc.noharry.agent.runtime.log.store.SnapshotRow
import java.io.File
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

/**
 * N1 (audit15 MF-1): a conversation whose log cannot be read when a new chat runs the cleanup holds an empty state, no
 * turns, as an abandoned draft would; it must stay, and be whole once it reads again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class UnreadableConversationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient
    @Volatile private var unreadable: String? = null

    /** Reads of [unreadable]'s log fail as a disk I/O error would; everything else goes through. */
    private inner class Faulty(private val real: LogStorageFactory) : LogStorageFactory by real {
        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = real.open(database, readOnly, init)
            return object : LogStorage by storage {
                private fun failing(log: Long): Boolean {
                    val target = unreadable ?: return false
                    return storage.logs().any { it.log == log && it.thread == target }
                }

                override fun records(log: Long, from: Long, to: Long): RowCursor {
                    if (failing(log)) throw java.sql.SQLException("[SQLITE_IOERR] disk I/O error (simulated read)")
                    return storage.records(log, from, to)
                }

                override fun snapshots(log: Long): List<SnapshotRow> {
                    if (failing(log)) throw java.sql.SQLException("[SQLITE_IOERR] disk I/O error (simulated read)")
                    return storage.snapshots(log)
                }
            }
        }
    }

    @Before fun resetServer() = AppServerTesting.reset()

    @Test fun aConversationThatCannotBeReadIsNotTakenForAnEmptyDraftAndDeleted() {
        val ids = listOf("conv-A", "conv-B", "conv-C")
        start()
        onMain { ids.forEach { id -> repeat(2) { t -> store().record(id, RecordedTurn("$id q$t", "$id a$t", "chat")) } } }
        stop()

        unreadable = "conv-B"
        start()
        val listed = onMain { client.request(ClientRequests.THREAD_LIST, Empty) }.threads.map { it.sessionId }
        assertTrue("the others are listed while conv-B cannot be read: $listed", listed.containsAll(listOf("conv-A", "conv-C")))
        onMain { client.request(ClientRequests.THREAD_START, Empty) }
        onMain { RuntimeSession.pruneSessions(app).join() }
        unreadable = null
        assertTrue("conv-B is still in the store", "conv-B" in onMain { store().listThreads().map { it.id } })
        stop()

        start()
        val turns = onMain { client.request(ClientRequests.THREAD_LIST, Empty) }.threads.associate { it.sessionId to it.turnCount }
        assertEquals("every conversation is back whole after a restart", ids.associateWith { 2 }, turns.filterKeys { it in ids })
        stop()
    }

    private fun store() = AppConversationStores.forContext(app)

    private fun start() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppConversationStores.storageForTests = Faulty(JdbcLogStorage.Factory())
        AppServer.install(app, AppServerConfig(name = "unreadable", simulatedBackend = true))
        client = ServerClient(AppServer.connect(app), ClientInfo("unreadable"), scope = scope)
        onMain { client.connect() }
        onMain { withTimeoutOrNull(30_000) { while (RuntimeSession.currentThread() == null) delay(10) } }
        onMain { delay(1_500) }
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
