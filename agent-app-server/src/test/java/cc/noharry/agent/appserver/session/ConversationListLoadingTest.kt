@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
)

package cc.noharry.agent.appserver.session

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.IndexRow
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.SnapshotRow
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ConversationListLoadingTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val clients = mutableListOf<ServerClient>()
    private val storage = SlowStore(JdbcLogStorage.Factory())

    @Before fun reset() = AppServerTesting.reset()

    @After fun stop() {
        storage.startup.release()
        storage.oldest.release()
        clients.forEach(ServerClient::close)
        scope.cancel()
        AppServerTesting.reset()
    }

    @Test fun aColdStartShowsLoadingUntilTheLastRowIsRead() = onMain {
        checkFill(seed())
    }

    @Test fun aStoreResetStartsASecondFill() = onMain {
        val ids = seed()
        install()
        val prior = client()
        prior.connect()
        await { prior.sample() == Sample(false, ids) }
        prior.close()
        AppServerTesting.reset()
        checkFill(ids)
    }

    @Test fun anEmptyStoreIsCompleteBeforeStartupReadsTheIndex() = onMain {
        storage.startup = Gate()
        install()
        val client = client()
        val snapshot = client.connect().snapshot
        storage.startup.awaitEntry()
        assertEquals(Sample(false, emptySet()), Sample(snapshot.threadsLoading, snapshot.threads.map { it.sessionId }.toSet()))
        assertEquals(Sample(false, emptySet()), client.list())
        assertEquals(Sample(false, emptySet()), client.sample())
    }

    @Test fun aClearPublishesTheEmptyReplacementBeforeItsFirstConversationRead() = onMain {
        val ids = seed()
        install()
        val existing = client()
        existing.connect()
        await { existing.sample() == Sample(false, ids) }
        val versions = AppConversationStores.storeVersion(app)
        val priorVersion = versions.value
        storage.startup = Gate(enabled = { versions.value > priorVersion })
        val clear = async { existing.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }
        storage.startup.awaitEntry()
        val expected = Sample(false, emptySet())
        try {
            await { existing.sample() == expected }
            assertEquals("request on the existing connection", expected, existing.list())
        } finally {
            storage.startup.release()
        }
        assertTrue(clear.await().cleared)
        checkConnection(expected)
        assertEquals(expected, existing.list())
    }

    private suspend fun checkFill(ids: Set<String>) {
        storage.startup = Gate()
        storage.oldest = Gate()
        install()
        val first = client()
        val changes = mutableListOf<Sample>()
        val notifications = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            first.notifications.collect { event ->
                if (event.method == ServerNotifications.THREAD_LIST_CHANGED.name) {
                    val change = event.paramsOf(ServerNotifications.THREAD_LIST_CHANGED)
                    changes += Sample(change.loading, change.threads.map { it.sessionId }.toSet())
                }
            }
        }
        try {
            val snapshot = first.connect().snapshot
            storage.startup.awaitEntry()
            val beforeFill = listOf(Sample(snapshot.threadsLoading, snapshot.threads.map { it.sessionId }.toSet()), first.list(), first.sample())
            assertEquals("snapshot, list request and client state before the fill", List(3) { Sample(true, emptySet()) }, beforeFill)
            storage.startup.release()
            storage.oldest.awaitEntry()
            await { first.sample().ids.isNotEmpty() }
            val during = first.sample()
            assertTrue(during.loading)
            assertTrue(during.ids.size < ids.size)
            checkConnection(during)
            assertEquals(during, first.list())
            storage.oldest.release()
            val complete = Sample(false, ids)
            await { first.sample() == complete && changes.lastOrNull() == complete }
            checkConnection(complete)
            assertEquals(complete, first.list())
            assertEquals(complete, changes.last())
            assertEquals("one complete publication", 1, changes.count { !it.loading })
            assertTrue(changes.dropLast(1).any { it.loading && it.ids.isNotEmpty() && it.ids.size < ids.size })
        } finally {
            notifications.cancel()
        }
    }

    private suspend fun checkConnection(expected: Sample) {
        val client = client()
        val snapshot = client.connect().snapshot
        assertEquals(expected, Sample(snapshot.threadsLoading, snapshot.threads.map { it.sessionId }.toSet()))
        assertEquals(expected, client.list())
        assertEquals(expected, client.sample())
    }

    private suspend fun seed(): Set<String> {
        val root = appConversationRoot(app)
        val runtime = kotlinx.coroutines.withContext(Dispatchers.IO) {
            AgentRuntimeBuilder.create().storage(root).storageDriver(JdbcLogStorage.Factory()).projection(TranscriptProjection).buildStore()
        }
        try {
            val ids = (1..ConversationInputsCache.STEP + 3).map { "stored-$it" }
            for (id in ids) {
                runtime.startThread(ThreadOptions(threadId = id)).record(RecordedTurn("question", "answer", "fixture"))
                delay(10)
            }
            storage.oldestId = runtime.listThreads().last().id
            return ids.toSet()
        } finally {
            runtime.closeAndJoin()
        }
    }

    private fun install() {
        AppConversationStores.storageForTests = storage
        AppServer.install(app, AppServerConfig(name = "list-loading", simulatedBackend = true))
    }

    private fun client() = ServerClient(AppServer.connect(app), ClientInfo("list-loading"), scope = scope).also { clients += it }

    private suspend fun ServerClient.list() = request(ClientRequests.THREAD_LIST, Empty).let {
        Sample(it.loading, it.threads.map { row -> row.sessionId }.toSet())
    }

    private fun ServerClient.sample() = state.value.let { Sample(it.sessionsLoading, it.sessions.map { row -> row.sessionId }.toSet()) }

    private data class Sample(val loading: Boolean, val ids: Set<String>)

    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T {
        val task = scope.async(block = block)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(5)
        }
        return runBlocking { withTimeout(1_000) { task.await() } }
    }

    private class SlowStore(private val delegate: LogStorageFactory) : LogStorageFactory by delegate {
        @Volatile var startup = Gate(open = true)
        @Volatile var oldest = Gate(open = true)
        @Volatile var oldestId: String? = null

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val real = delegate.open(database, readOnly, init)
            val beforeFill = startup
            val duringFill = oldest
            return object : LogStorage by real {
                override fun index(name: String): List<IndexRow> {
                    if (name == "threads") beforeFill.hold()
                    return real.index(name)
                }

                override fun snapshots(log: Long): List<SnapshotRow> {
                    val id = oldestId
                    if (id != null && real.logRow(log)?.thread == id) duringFill.hold()
                    return real.snapshots(log)
                }
            }
        }
    }

    private class Gate(open: Boolean = false, private val enabled: () -> Boolean = { true }) {
        private val entered = CountDownLatch(1)
        private val opened = CountDownLatch(if (open) 0 else 1)
        fun hold() {
            if (!enabled()) return
            entered.countDown()
            check(opened.await(30, TimeUnit.SECONDS)) { "Storage gate was never released." }
        }
        suspend fun awaitEntry() = await { entered.count == 0L }
        fun release() = opened.countDown()
    }
}

private suspend fun await(condition: () -> Boolean) = withTimeout(10_000) {
    while (!condition()) delay(10)
}
