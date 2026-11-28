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
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** P8: usage is never replaced by what a log that could not be read holds (nothing). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class UsageReadFailureTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient
    @Volatile private var unreadable: String? = null
    /** Commits that touch this conversation's log fail as on a full disk, each first waiting for [gate] when set. */
    @Volatile private var full: String? = null
    @Volatile private var gate: java.util.concurrent.CountDownLatch? = null

    /** Reads of [unreadable]'s log fail as a disk I/O error would, commits of [full]'s as a full disk; the rest goes through. */
    private inner class Faulty(private val real: LogStorageFactory) : LogStorageFactory by real {
        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = real.open(database, readOnly, init)
            return object : LogStorage by storage {
                private fun of(log: Long, target: String?) = target != null && storage.logs().any { it.log == log && it.thread == target }

                private fun failing(log: Long): Boolean = of(log, unreadable)

                override fun commit(batch: CommitBatch) {
                    if ((batch.rows.map { it.log } + batch.blobs.map { it.log }).toSet().any { of(it, full) }) {
                        gate?.await(15, java.util.concurrent.TimeUnit.SECONDS)
                        throw java.sql.SQLException("[SQLITE_FULL] database or disk is full (simulated)")
                    }
                    storage.commit(batch)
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

    @Before fun resetServer() { AppServerTesting.reset(); model.onCall = null; full = null; gate = null; unreadable = null }

    @Test fun aLogThatCannotBeReadKeepsTheUsageReadBeforeAndIsReadAgainLater() {
        val spent = cc.noharry.agent.SideUsage("image", "a-model", cc.noharry.agent.Usage(inputTokens = 120, outputTokens = 30))
        start()
        onMain { store().record("conv-u", RecordedTurn("draw", "drawn", "chat", usage = listOf(spent))) }
        onMain { delay(1_000) }
        stop()
        unreadable = "conv-u"
        start()
        onMain { cc.noharry.agent.appserver.usage.UsageStore.refresh() }
        assertEquals("read from the stored rows at the start", 120, cc.noharry.agent.appserver.usage.UsageStore.sessionUsage("conv-u").inputTokens)
        // A change in it is read from its log, which does not load now.
        onMain { cc.noharry.agent.appserver.usage.UsageStore.refreshThread("conv-u") }
        assertEquals("a failed read keeps what was read before (P8)", 120, cc.noharry.agent.appserver.usage.UsageStore.sessionUsage("conv-u").inputTokens)
        unreadable = null
        stop()
    }

    @Test fun aLogThatStaysUnreadableIsReadAgainLessAndLessOftenWithOneWarning() {
        // audit17 should-fix 2: every 500 ms, a warning with its stack each time.
        start()
        onMain { store().record("conv-w", RecordedTurn("draw", "drawn", "chat")) }
        stop()
        unreadable = "conv-w"
        start()
        org.robolectric.shadows.ShadowLog.clear()
        onMain { runCatching { cc.noharry.agent.appserver.usage.UsageStore.refreshThread("conv-w") } }
        onMain { delay(5_000) }
        val failed = org.robolectric.shadows.ShadowLog.getLogs().filter { it.tag == "AppServer" && "could not be read" in it.msg }
        unreadable = null
        stop()
        assertEquals("one warning for the streak", 1, failed.count { it.type == android.util.Log.WARN })
        assertTrue("read again after 0.5, 1 and 2 s, not every 0.5 s: ${failed.size} failed reads", failed.size in 2..5)
    }

    @Test fun aCommitTheFullDiskRefusedShowsOnlyTheCommittedUsageWhileTheDiskStaysFull() {
        // audit17 should-fix 2 (U1b): the repair cannot commit either, so the log reloads read-only with what is committed.
        model.input = 100; model.output = 10
        start()
        val id = onMain { client.request(ClientRequests.THREAD_START, Empty).threadId }
        turn(id, "first")
        assertEquals(100, cc.noharry.agent.appserver.usage.UsageStore.sessionUsage(id).inputTokens)
        model.input = 50_000; model.output = 5_000
        val latch = java.util.concurrent.CountDownLatch(1)
        model.onCall = { gate = latch; full = id; model.onCall = null }
        onMain { client.request(ClientRequests.TURN_START, cc.noharry.agent.appserver.protocol.TurnStartParams("second")) }
        onMain { withTimeoutOrNull(5_000) { while (cc.noharry.agent.appserver.usage.UsageStore.sessionUsage(id).inputTokens < 50_000) delay(10) } }
        latch.countDown()
        onMain { delay(100); withTimeout(30_000) { while (client.state.value.isRunning) delay(10) } }
        org.robolectric.shadows.ShadowLog.clear()
        onMain { delay(1_500) }
        val shown = cc.noharry.agent.appserver.usage.UsageStore.sessionUsage(id)
        val warnings = org.robolectric.shadows.ShadowLog.getLogs().count { it.tag == "AppServer" && "could not be read" in it.msg }
        full = null; gate = null
        stop()
        assertEquals("the committed answer only, the disk still full", 100, shown.inputTokens)
        assertEquals(1, shown.requestCount)
        assertEquals("no read-again loop on a log that read fine", 0, warnings)
    }

    private fun turn(threadId: String, text: String) = onMain {
        withTimeout(30_000) {
            val completed = async(start = CoroutineStart.UNDISPATCHED) {
                client.notifications.first { notification ->
                    if (notification.method != ServerNotifications.TURN_COMPLETED.name) return@first false
                    val params = notification.params ?: return@first false
                    ProtocolJson.decodeFromJsonElement(ServerNotifications.TURN_COMPLETED.params, params).threadId == threadId
                }
            }
            client.request(ClientRequests.TURN_START, TurnStartParams(text, threadId))
            completed.await()
        }
    }

    /** [input] and [output] tokens, then finish; [onCall] runs as the call starts. */
    private object model : cc.noharry.agent.spi.model.ModelClient {
        override val providerConcurrency = cc.noharry.agent.spi.ProviderConcurrencyDeclaration.threadSafe()
        @Volatile var input = 100
        @Volatile var output = 10
        @Volatile var onCall: (() -> Unit)? = null
        override fun complete(request: cc.noharry.agent.spi.model.ModelRequest) = kotlinx.coroutines.flow.flow {
            onCall?.invoke()
            emit(cc.noharry.agent.spi.model.ModelEvent.UsageDelta(inputTokens = input, outputTokens = output))
            emit(cc.noharry.agent.spi.model.ModelEvent.ToolCall("fin", "finish", """{"response":"ok","outcome":"success"}"""))
            emit(cc.noharry.agent.spi.model.ModelEvent.Completed)
        }
    }

    private fun store() = AppConversationStores.forContext(app)

    private fun start() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppConversationStores.storageForTests = Faulty(JdbcLogStorage.Factory())
        AppServer.install(app, AppServerConfig(name = "usage-read", simulatedBackend = true, simulatedModel = { model }))
        client = ServerClient(AppServer.connect(app), ClientInfo("usage-read"), scope = scope)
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
