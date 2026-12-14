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
import cc.noharry.agent.SideUsage
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.Usage
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.appserver.server.ServerTurns
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.RowCursor
import cc.noharry.agent.runtime.log.store.SnapshotRow
import cc.noharry.agent.FactInput
import cc.noharry.agent.spi.SessionJson
import java.io.File
import java.sql.SQLException
import java.time.Duration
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * P13: the deletion of an empty draft is atomic with its emptiness (an exchange recorded meanwhile keeps it), and a
 * conversation whose log did not load is never taken for an empty draft.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class DraftDeletionTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: ServerClient
    @Volatile private var unreadable: String? = null
    @Volatile private var refuseDeletion: String? = null
    private val refusedDeletions = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var stalledDeletion: StalledDeletion? = null
    /** Run on the writer's thread right after a commit that deletes this conversation's log (Q8's window). */
    @Volatile private var onDeleted: Pair<String, () -> Unit>? = null

    private class StalledDeletion(val id: String) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    /** Reads of [unreadable]'s log fail as a disk I/O error would; everything else goes through. */
    private inner class Faulty(private val real: LogStorageFactory) : LogStorageFactory by real {
        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = real.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun commit(batch: CommitBatch) {
                    val stall = stalledDeletion
                    if (stall != null && batch.deletions.isNotEmpty() &&
                        storage.logs().any { it.thread == stall.id && it.log in batch.deletions }) {
                        stall.entered.countDown()
                        check(stall.release.await(90, TimeUnit.SECONDS))
                        throw SQLException("simulated late deletion failure", null, 13)
                    }
                    val refuse = refuseDeletion
                    if (refuse != null && batch.deletions.isNotEmpty() &&
                        storage.logs().any { it.thread == refuse && it.log in batch.deletions }) {
                        refusedDeletions.incrementAndGet()
                        throw java.sql.SQLException("simulated deletion failure", null, 13)
                    }
                    val hook = onDeleted?.takeIf { (thread, _) -> batch.deletions.any { log -> storage.logs().any { it.log == log && it.thread == thread } } }
                    storage.commit(batch)
                    hook?.let { onDeleted = null; it.second() }
                }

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

    /** A failed test never leaves its server and store to the next. */
    @After fun leaveNothing() {
        stalledDeletion?.release?.countDown()
        stalledDeletion = null
        unreadable = null
        onDeleted = null
        runCatching { stop() }
    }

    @Test fun anExchangeForADraftThePruneJustDeletedIsRefusedAndSaidNeverWrittenAndThenLost() {
        // audit17 should-fix 10 (r1, c4): an exchange asked for right as the draft's log is deleted, before its side data.
        start()
        onMain { store().record("conv-a", RecordedTurn("q", "a", "chat")); store().startThread("draft-r"); store().flushThread("draft-r") }
        onMain { ConversationInputsCache.forContext(app).refreshOne("draft-r") }
        val landed = java.util.concurrent.atomic.AtomicBoolean()
        val events = onMain { store().subscribeAll { e -> if (e.threadId == "draft-r" && e.type == cc.noharry.agent.spi.SessionEventType.RUN_FINISHED) landed.set(true) } }
        org.robolectric.shadows.ShadowLog.clear()
        var exchange: kotlinx.coroutines.Job? = null
        onDeleted = "draft-r" to {
            exchange = RuntimeSession.recordExternalTurn(app, "in the window", "answered", "probe", speak = false, threadId = "draft-r")
            Thread.sleep(300) // the exchange reaches the store before the deletion lets it go
        }
        onMain { RuntimeSession.pruneSessions(app).join(); exchange?.join(); delay(200) }
        events.close()
        val exists = onMain { store().logStatus("draft-r").exists }
        val turns = onMain { store().readOrNull("draft-r", TranscriptProjection)?.turns?.size ?: 0 }
        assertTrue("the exchange was asked for in the window", exchange != null)
        assertFalse("an exchange that landed is never deleted after (exists=$exists, turns=$turns)", landed.get() && !(exists && turns == 1))
        assertFalse("the draft is gone, not made anew by the exchange", exists)
        assertTrue("the refused exchange is said", org.robolectric.shadows.ShadowLog.getLogs().any { it.tag == "AppServer" && "draft-r was not recorded" in it.msg })
        stop()
    }

    @Test fun aLibraryRecordIntoADeletedDraftReconcilesTheListWithoutRestart() {
        start()
        val id = "draft-record"
        onMain {
            makePrunableDraft(id)
            RuntimeSession.pruneSessions(app).join()
            assertFalse(store().logStatus(id).exists)
            store().record(id, RecordedTurn("q", "a", "chat"))
            assertEquals(1, store().readOrNull(id, TranscriptProjection)?.turns?.size)
            awaitListed(id)
        }
    }

    @Test fun aLibraryFactIntoADeletedDraftRestoresItsWriteAdmissionWithoutRestart() {
        start()
        val id = "draft-fact"
        onMain {
            makePrunableDraft(id)
            RuntimeSession.pruneSessions(app).join()
            assertFalse(store().logStatus(id).exists)
            store().appendFact(id, FactInput("probe", "saved", SessionJson.Object(emptyMap())))
            assertTrue(store().logStatus(id).exists)
            assertFalse("a fact alone still has zero turns", client.request(ClientRequests.THREAD_LIST, Empty).threads.any { it.sessionId == id })
            RuntimeSession.recordExternalTurn(app, "q", "a", "chat", speak = false, threadId = id)?.join()
            assertEquals("the new fact-only log accepts a guarded exchange", 1,
                store().readOrNull(id, TranscriptProjection)?.turns?.size)
            awaitListed(id)
        }
    }

    @Test fun aFailedDraftDeletionKeepsTheConversationUsableWithoutRestart() {
        start()
        val id = "draft-failed-delete"
        onMain { makePrunableDraft(id) }
        refuseDeletion = id
        try {
            onMain { RuntimeSession.pruneSessions(app).join() }
        } finally {
            refuseDeletion = null
        }
        assertTrue("the deletion transaction was attempted", refusedDeletions.get() > 0)
        assertTrue("the log remains on disk", onMain { id in store().storedThreads() })
        onMain { RuntimeSession.recordExternalTurn(app, "q", "a", "probe", speak = false, threadId = id)?.join() }
        assertEquals("guarded recording recovers after the failed deletion", 1,
            onMain { store().readOrNull(id, TranscriptProjection)?.turns?.size })
        onMain { awaitListed(id) }
    }

    @Test fun recordInReconcilesADraftRecreatedByABlob() = recordInAfterRecreation("draft-blob", 0) { id ->
        store().putBlob(id, byteArrayOf(1, 2, 3), "application/octet-stream")
    }

    @Test fun recordInReconcilesADraftRecreatedByUsage() = recordInAfterRecreation("draft-usage", 0) { id ->
        store().recordUsage(id, SideUsage("probe", "m", Usage(3, 4)))
    }

    @Test fun recordInReconcilesADraftRecreatedByAnotherRuntime() = recordInAfterRecreation("draft-other", 1) { id ->
        val other = AgentRuntimeBuilder.create().storage(appConversationRoot(app)).projection(TranscriptProjection)
            .storageDriver(checkNotNull(AppConversationStores.storageForTests)).buildStore()
        try {
            other.startThread(ThreadOptions(threadId = id)).record(RecordedTurn("other q", "other a", "chat"))
        } finally {
            other.closeAndJoin()
        }
    }

    private fun recordInAfterRecreation(id: String, priorTurns: Int, recreate: suspend (String) -> Unit) {
        start()
        onMain {
            makePrunableDraft(id)
            RuntimeSession.pruneSessions(app).join()
            assertFalse(store().logStatus(id).exists)
            recreate(id)
            assertTrue("the recreated log exists before recordIn", store().logStatus(id).exists)
            ServerTurns(app).recordIn(id, "q", "a", "probe")
            withTimeoutOrNull(3_000) {
                while (store().readOrNull(id, TranscriptProjection)?.turns?.size != priorTurns + 1) delay(25)
            }
            assertEquals("the recreated log accepts the exchange", priorTurns + 1,
                store().readOrNull(id, TranscriptProjection)?.turns?.size)
            awaitListed(id, priorTurns + 1)
        }
    }

    @Test fun recordInReportsRefusalWhenATimedOutDraftDeletionLaterFails() {
        start()
        val id = "draft-late-failure"
        onMain { makePrunableDraft(id) }
        val stall = StalledDeletion(id).also { stalledDeletion = it }
        val prune = onMain { RuntimeSession.pruneSessions(app) }
        val refused = try {
            onMain(waitSeconds = 80) {
                withTimeout(10_000) { while (stall.entered.count > 0) delay(10) }
                prune.join()
                assertTrue("the writer still owns the deletion mark", stall.release.count > 0)
                assertFalse("the pending mark masks the log", store().logStatus(id).exists)
                runCatching { ServerTurns(app).recordIn(id, "pending q", "pending a", "probe") }.exceptionOrNull()
            }
        } finally {
            stall.release.countDown()
        }
        onMain {
            withTimeout(10_000) { while (!store().logStatus(id).exists) delay(10) }
            assertEquals("the failed deletion leaves the original empty draft", 0,
                store().readOrNull(id, TranscriptProjection)?.turns?.size)
        }
        assertEquals("recordIn tells the caller it was refused", "The conversation was deleted.", refused?.message)
        assertTrue(refused is IllegalStateException)
    }

    private suspend fun makePrunableDraft(id: String) {
        store().record("conv-anchor", RecordedTurn("q", "a", "chat"))
        store().startThread(id)
        store().flushThread(id)
        ConversationInputsCache.forContext(app).refreshOne(id)
    }

    private suspend fun awaitListed(id: String, turnCount: Int = 1) {
        val listed = withTimeoutOrNull(3_000) {
            while (client.request(ClientRequests.THREAD_LIST, Empty).threads.none { it.sessionId == id && it.turnCount == turnCount }) delay(25)
            true
        }
        assertEquals("the conversation appears in the live list", true, listed)
    }

    @Test fun anExchangeRecordedIntoADraftWhileItIsPrunedKeepsIt() {
        start()
        onMain { store().startThread("draft-d") }
        var calls = 0
        // The prune's third look at what is protected comes after it judged the draft empty: the exchange lands then.
        val protectedIds = {
            if (++calls == 3) runBlocking { store().record("draft-d", RecordedTurn("recorded", "kept", "plugin")) }
            emptySet<String>()
        }
        onMain {
            cc.noharry.agent.appserver.runtime.launchPruneSessions(
                CoroutineScope(coroutineContext + Dispatchers.IO), app, setOf("draft-d"), protectedIds,
                deleteSession = { id -> store().deleteThread(id) }, onPruned = {},
            ).join()
        }
        assertEquals("the recorded exchange is kept with its conversation", 1,
            onMain { store().readOrNull("draft-d", TranscriptProjection)?.turns?.size })
        stop()
    }

    @Test fun maintenanceKeepsAConversationWhoseLogDidNotLoad() {
        start()
        onMain { repeat(2) { t -> store().record("conv-x", RecordedTurn("q$t", "a$t", "chat")) } }
        onMain { repeat(2) { t -> store().record("conv-y", RecordedTurn("q$t", "a$t", "chat")) } }
        stop()
        unreadable = "conv-x"
        start()
        val judged = onMain { store().prunableMaintenanceThreads(emptySet(), setOf("conv-x")) }
        assertEquals("a log whose read failed is never judged an empty draft", emptyList<String>(), judged)
        onMain {
            cc.noharry.agent.appserver.runtime.launchPruneSessions(
                CoroutineScope(coroutineContext + Dispatchers.IO), app, setOf("conv-x"), { emptySet() },
                deleteSession = { id -> store().deleteThread(id) }, onPruned = {},
            ).join()
        }
        unreadable = null
        stop()
        start()
        assertEquals("the unreadable conversation keeps both turns", 2, onMain { store().readOrNull("conv-x", TranscriptProjection)?.turns?.size })
        stop()
    }

    @Test fun aConversationWhoseLogDidNotLoadIsNotDeletedAsAnEmptyDraft() {
        start()
        onMain { repeat(2) { t -> store().record("conv-x", RecordedTurn("q$t", "a$t", "chat")) } }
        stop()
        unreadable = "conv-x"
        start()
        val deleted = onMain { store().deleteThreadIfIdleEmpty("conv-x") { true } }
        unreadable = null
        assertFalse("its read failed, so its 0 turns say nothing", deleted)
        stop()
        start()
        assertEquals(2, onMain { store().readOrNull("conv-x", TranscriptProjection)?.turns?.size })
        stop()
    }

    private fun store() = AppConversationStores.forContext(app)

    private fun start() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppConversationStores.storageForTests = Faulty(JdbcLogStorage.Factory())
        AppServer.install(app, AppServerConfig(name = "draft-deletion", simulatedBackend = true))
        client = ServerClient(AppServer.connect(app), ClientInfo("draft-deletion"), scope = scope)
        onMain { client.connect() }
        onMain { withTimeoutOrNull(30_000) { while (RuntimeSession.currentThread() == null) delay(10) } }
        onMain { delay(1_500) }
    }

    private fun stop() {
        runCatching { onMain { RuntimeSession.stopAllRuns().join(); client.close() } }
        scope.cancel()
        AppServerTesting.reset()
    }

    private fun <T> onMain(waitSeconds: Long = 60, block: suspend CoroutineScope.() -> T): T {
        val task = scope.async(block = block)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(waitSeconds)
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(5)
        }
        return runBlocking { withTimeout(1_000) { task.await() } }
    }
}
