@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.*
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.runtime.*
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test

/**
 * G2: a store whose opening barrier failed or came after its 250 ms bound counts nothing durable until a FULL commit,
 * and recovery that makes no write never makes one. Recovery that decides on durability flushes first (a real barrier):
 * a delivery killed after its recorded turn committed completes without its effect running again, and a report turn
 * that reached the model is acknowledged, not run again; while that flush fails, nothing runs.
 */
class RecoveryFlushBeforeDecideTest {
    @Test fun aRecordedDeliveryCompletesWithoutItsEffectAfterASlowOpeningBarrier() = recordedDelivery(OpeningBarrier.SLOW)

    @Test fun aRecordedDeliveryCompletesWithoutItsEffectAfterAFailedOpeningBarrier() = recordedDelivery(OpeningBarrier.FAILED)

    @Test fun aRecordedDeliveryRunsNoEffectWhileItsFlushFails() = recordedDelivery(OpeningBarrier.FAILED, flushFailsFirst = true)

    @Test fun aReportTurnThatReachedTheModelIsAcknowledgedAfterAFailedOpeningBarrier() = runBlocking {
        val root = Files.createTempDirectory("report-barrier-").toFile()
        try {
            val storage = File(root, "storage")
            val runtime = AgentRuntimeBuilder.create().storage(storage).workspaceRoot(File(root, "workspace")).model(FinishModel).build()
            try {
                val turn = runtime.startThread(ThreadOptions(threadId = "parent")).run("child report", TurnOptions(turnId = "report-1"))
                assertEquals(TurnStatus.COMPLETED, turn.status)
            } finally { runtime.closeAndJoin() }
            val driver = BarrierDriver(OpeningBarrier.FAILED)
            val store = AppConversations(storage, create = { AgentRuntimeBuilder.create().storage(storage).storageDriver(driver).buildStore() })
            try {
                val acknowledged = AtomicInteger()
                val recovered = recoverStartedSubagentReport(store, "parent", "report-1") { acknowledged.incrementAndGet() }
                assertTrue("the opening barrier failed (${driver.openings.get()} openings)", driver.openingFailed.get())
                assertTrue("a report turn whose model.request committed is acknowledged, not run again", recovered)
                assertEquals(1, acknowledged.get())
            } finally { store.closeAndJoin() }
        } finally { root.deleteRecursively() }
    }

    /**
     * H4: while the flush fails, report recovery decides nothing: it throws, acknowledges nothing and reports no turn
     * run; once the flush succeeds, the same turn is acknowledged once. Swallowing the failure would either take the
     * turn as not having reached the model (the report turn runs again) or take everything as durable.
     */
    @Test fun aReportTurnRecoveryWhoseFlushFailsDecidesNothing() = runBlocking {
        val root = Files.createTempDirectory("report-flush-fails-").toFile()
        try {
            val storage = File(root, "storage")
            val runtime = AgentRuntimeBuilder.create().storage(storage).workspaceRoot(File(root, "workspace")).model(FinishModel).build()
            try {
                val turn = runtime.startThread(ThreadOptions(threadId = "parent")).run("child report", TurnOptions(turnId = "report-1"))
                assertEquals(TurnStatus.COMPLETED, turn.status)
            } finally { runtime.closeAndJoin() }
            val driver = BarrierDriver(OpeningBarrier.FAILED, failAll = true)
            val store = AppConversations(storage, create = { AgentRuntimeBuilder.create().storage(storage).storageDriver(driver).buildStore() })
            try {
                val acknowledged = AtomicInteger()
                repeat(2) {
                    val outcome = runCatching { recoverStartedSubagentReport(store, "parent", "report-1") { acknowledged.incrementAndGet() } }
                    assertNotNull("recovery whose flush fails throws, deciding nothing: $outcome", outcome.exceptionOrNull())
                }
                assertEquals("nothing acknowledged while the flush fails", 0, acknowledged.get())
                driver.failAll = false
                assertTrue(recoverStartedSubagentReport(store, "parent", "report-1") { acknowledged.incrementAndGet() })
                assertEquals(1, acknowledged.get())
            } finally { store.closeAndJoin() }
        } finally { root.deleteRecursively() }
    }

    private fun recordedDelivery(opening: OpeningBarrier, flushFailsFirst: Boolean = false) = runBlocking {
        val root = Files.createTempDirectory("delivery-barrier-").toFile()
        try {
            killDeliveryProcess(root, DeliveryCrashWorkload::class.java.name, "recorded")
            val driver = BarrierDriver(opening, failAll = flushFailsFirst)
            val storage = File(root, "storage")
            val store = AppConversations(storage, create = { AgentRuntimeBuilder.create().storage(storage).storageDriver(driver).buildStore() })
            val journal = DeliveryJournal { store }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val effects = AtomicInteger()
            val queue = DeliveryQueue(scope, journal, Mutex(), {}, object : DeliveryExecutor {
                override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.RECORDED)
                override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                    effects.incrementAndGet()
                    store.record("parent", RecordedTurn(row.shown, requireNotNull(row.said), "delivery", turnId = DeliveryJournal.turnId(row.key)))
                    return true
                }
            }, retryMillis = 5)
            try {
                if (flushFailsFirst) {
                    repeat(3) { assertNotNull("restore is refused while the flush fails", runCatching { queue.restore() }.exceptionOrNull()) }
                    delay(500)
                    assertEquals("no effect while the flush fails", 0, effects.get())
                    assertNull("nothing completes while the flush fails", journal.completion("crash"))
                    driver.failAll = false
                }
                queue.restore()
                withTimeout(15_000) { while (journal.completion("crash") == null) delay(5) }
                delay(1_000)
                assertTrue("the opening barrier was $opening (${driver.openings.get()} openings)", driver.openingSeen.get())
                assertEquals("$opening: effects after restart", 0, effects.get())
                assertEquals("RECORDED", journal.completion("crash")?.outcome)
                assertTrue(journal.pending().isEmpty())
                assertEquals(1, store.query(SessionEventQuery("parent", turnId = DeliveryJournal.turnId("crash"),
                    types = setOf(SessionEventType.RUN_STARTED))).size)
            } finally { queue.closeAndJoin(); scope.cancel(); store.closeAndJoin() }
        } finally { root.deleteRecursively() }
    }

    private enum class OpeningBarrier { SLOW, FAILED }

    /**
     * A JDBC store whose opening barrier (the first WAL-sync commit of each database it opens) takes 400 ms or fails;
     * with [failAll], every WAL-sync commit fails, as on a disk that cannot sync.
     */
    private class BarrierDriver(private val opening: OpeningBarrier, @Volatile var failAll: Boolean = false) :
        LogStorageFactory by JdbcLogStorage.Factory() {
        private val delegate = JdbcLogStorage.Factory()
        val openings = AtomicInteger()
        val openingSeen = AtomicBoolean()
        val openingFailed = AtomicBoolean()

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage = delegate.open(database, readOnly, init).let { real ->
            val first = AtomicBoolean(true)
            object : LogStorage by real {
                override fun commit(batch: CommitBatch) {
                    if (batch.syncWal && first.getAndSet(false)) {
                        openings.incrementAndGet()
                        openingSeen.set(true)
                        if (opening == OpeningBarrier.FAILED) {
                            openingFailed.set(true)
                            throw java.sql.SQLException("[SQLITE_IOERR] disk I/O error (injected)")
                        }
                        Thread.sleep(400)
                    }
                    if (batch.syncWal && failAll) throw java.sql.SQLException("[SQLITE_IOERR] disk I/O error (injected)")
                    real.commit(batch)
                }
            }
        }
    }

    private object FinishModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flowOf(
            ModelEvent.ToolCall("finish", "finish", """{"response":"noted","outcome":"success"}"""), ModelEvent.Completed)
    }
}
