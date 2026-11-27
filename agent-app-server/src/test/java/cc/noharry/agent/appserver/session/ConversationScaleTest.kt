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
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.appserver.server.RuntimePerTurn
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.RowCursor
import cc.noharry.agent.runtime.log.store.SnapshotRow
import java.io.File
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The cost of a start, a turn and a new chat does not grow with the number of conversations (round 8): what each asks
 * the store about the other conversations' logs, counted on the storage.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ConversationScaleTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient

    /** Reads of each thread's log: "load" (its snapshots, or records past its first), "seq" (its last seq), "first". */
    private val reads = ConcurrentHashMap<String, MutableList<String>>()
    /** Loading these threads' logs waits for [gate]. */
    @Volatile private var gated: Set<String> = emptySet()
    private var gate = CountDownLatch(0)

    private inner class Counting(private val real: LogStorageFactory) : LogStorageFactory by real {
        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = real.open(database, readOnly, init)
            val threads = ConcurrentHashMap<Long, String>()
            fun thread(log: Long): String = threads[log] ?: storage.logs().firstOrNull { it.log == log }?.thread?.also { threads[log] = it } ?: "#$log"
            fun read(log: Long, what: String) {
                val id = thread(log)
                reads.computeIfAbsent(id) { java.util.Collections.synchronizedList(ArrayList()) } += what
                if (what == "load" && id in gated) gate.await(30, TimeUnit.SECONDS)
            }
            return object : LogStorage by storage {
                override fun lastSeq(log: Long): Long = storage.lastSeq(log).also { read(log, "seq") }
                override fun records(log: Long, from: Long, to: Long): RowCursor =
                    storage.records(log, from, to).also { read(log, if (from == 0L && to == 0L) "first" else "load") }
                override fun snapshots(log: Long): List<SnapshotRow> = storage.snapshots(log).also { read(log, "load") }
            }
        }
    }

    @Before fun resetServer() = AppServerTesting.reset()

    @After fun openGate() { gate.countDown(); gated = emptySet() }

    @Test fun aNewChatAndATurnInItAskTheStoreNothingAboutTheOtherConversations() {
        val others = (1..40).map { "conv-%02d".format(it) }
        start()
        val open = requireNotNull(RuntimeSession.currentThread())
        // A blank startup draft can trigger child-log discovery when the new chat abandons it.
        val existing = others + open
        onMain { existing.forEach { id -> repeat(2) { t -> store().record(id, RecordedTurn("$id q$t", "$id a$t", "chat")) } } }
        stop()

        start()
        awaitListed(existing)
        onMain { RuntimeSession.pruneSessions(app).join() }
        assertEquals("the start reopens the populated conversation", open, RuntimeSession.currentThread())
        reads.clear()
        val started = onMain { client.request(ClientRequests.THREAD_START, Empty) }.threadId
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("hello")) }
        onMain { withTimeout(20_000) { while (store().readOrNull(started, TranscriptProjection)?.turns?.size != 1) delay(20) }; delay(1_500) }
        val touched = reads.filterKeys { it in others }.mapValues { it.value.toSet() }
        assertEquals("a new chat and its turn read no other conversation's log", emptyMap<String, Set<String>>(), touched)
        stop()
    }

    @Test fun hiddenThreadsAreNotLoadedAtAStart() {
        val hidden = (1..30).map { "acp-%02d".format(it) }
        start()
        onMain { repeat(2) { t -> store().record("mine", RecordedTurn("q$t", "a$t", "chat")) } }
        onMain { openAcpSessions(hidden) }
        stop()

        reads.clear()
        start()
        awaitListed(listOf("mine"))
        onMain { delay(1_500) }
        val loaded = reads.filterKeys { it in hidden }.filterValues { "load" in it }.keys
        assertEquals("no hidden thread's log is loaded at a start", emptySet<String>(), loaded)
        stop()
    }

    @Test fun theOpenConversationTakesATurnBeforeTheOthersAreRead() {
        val others = (1..20).map { "conv-%02d".format(it) }
        start()
        onMain { others.forEach { id -> store().record(id, RecordedTurn("$id q", "$id a", "chat")) } }
        onMain { store().record("open", RecordedTurn("open q", "open a", "chat")) }
        stop()
        // A start writes the list rows of what was recorded without a run; the next start finds them current.
        start()
        awaitListed(others + "open")
        stop()

        gate = CountDownLatch(1)
        gated = others.toSet()
        start(awaitCurrent = false)
        val current = onMain { withTimeoutOrNull(15_000) { var id: String? = null; while (id == null) { delay(20); id = RuntimeSession.currentThread() }; id } }
        assertTrue("the conversation open at the start is usable while the others are unread", current != null)
        onMain { client.request(ClientRequests.TURN_START, TurnStartParams("while the list is read")) }
        val answered = onMain {
            withTimeoutOrNull(15_000) { while (store().readOrNull(current!!, TranscriptProjection)?.turns.isNullOrEmpty()) delay(20); true } ?: false
        }
        assertTrue("the open conversation answered while the others were still unread", answered)
        gate.countDown()
        awaitListed(others + "open")
        stop()
    }

    @Test fun aConversationThatChangesWhileTheListFillsShowsItsNewRow() {
        val ids = (1..30).map { "conv-%02d".format(it) }
        start()
        onMain { ids.forEach { id -> store().record(id, RecordedTurn("$id q", "$id a", "chat")) } }
        stop()
        start()
        awaitListed(ids)
        stop()

        // The second step of the fill (after the newest few) holds at conv-05, before it reaches conv-02.
        gate = CountDownLatch(1)
        gated = setOf("conv-05")
        start(awaitCurrent = false)
        onMain { withTimeout(20_000) { while (client.request(ClientRequests.THREAD_LIST, Empty).threads.size < ConversationInputsCache.STEP) delay(20) }; delay(500) }
        onMain { store().record("conv-02", RecordedTurn("conv-02 later", "conv-02 reply", "chat")) }
        gate.countDown()
        awaitListed(ids)
        val listed = onMain {
            withTimeout(20_000) { while (client.request(ClientRequests.THREAD_LIST, Empty).loading) delay(20) }
            client.request(ClientRequests.THREAD_LIST, Empty).threads
        }
        assertEquals("the conversation changed while the list filled is the newest", "conv-02", listed.first().sessionId)
        assertEquals(2, listed.first().turnCount)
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

    private fun awaitListed(ids: List<String>) = onMain {
        withTimeout(30_000) {
            while (!client.request(ClientRequests.THREAD_LIST, Empty).threads.map { it.sessionId }.containsAll(ids)) delay(50)
        }
    }

    private fun store() = AppConversationStores.forContext(app)

    private fun start(awaitCurrent: Boolean = true) {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppConversationStores.storageForTests = Counting(JdbcLogStorage.Factory())
        AppServer.install(app, AppServerConfig(name = "scale", simulatedBackend = true))
        client = ServerClient(AppServer.connect(app), ClientInfo("scale"), scope = scope)
        onMain { client.connect() }
        if (awaitCurrent) onMain { withTimeoutOrNull(30_000) { while (RuntimeSession.currentThread() == null) delay(10) }; delay(1_000) }
    }

    private fun stop() {
        gate.countDown()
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
