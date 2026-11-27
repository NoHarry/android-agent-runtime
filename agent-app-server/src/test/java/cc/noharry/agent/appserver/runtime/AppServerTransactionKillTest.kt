@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.server.Delivery
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.StorageFaults
import cc.noharry.agent.spi.*
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** SIGKILL inside each delivery transaction while its writes are still uncommitted. */
class AppServerTransactionKillTest {
    @Test fun partialQueueAndRecordedReplyTransactionsRollBackAsWholeUnits() = verifyCuts(listOf("queued", "recorded"))

    @Test fun partialClaimAndDoneTransactionsRollBackAsWholeUnits() = verifyCuts(listOf("claimed", "done"))

    private fun verifyCuts(cuts: List<String>) = runBlocking {
        for (cut in cuts) {
            val root = Files.createTempDirectory("app-transaction-kill-").toFile()
            try {
                killDeliveryProcess(root, AppTransactionWorkload::class.java.name, cut)
                verifyAndRetry(root, cut)
            } finally { root.deleteRecursively() }
        }
    }

    private suspend fun verifyAndRetry(root: File, cut: String) {
        val store = transactionStore(root)
        val journal = DeliveryJournal { store }
        try {
            val prior = journal.pending()
            assertEquals(if (cut == "queued") 0 else 1, prior.size)
            assertEquals(cut, cut in setOf("recorded", "done"), prior.singleOrNull()?.claim != null)
            assertNull(journal.completion("atomic"))
            val started = SessionEventQuery("parent", turnId = DeliveryJournal.turnId("atomic"),
                types = setOf(SessionEventType.RUN_STARTED))
            assertEquals(if (cut == "done") 1 else 0, store.query(started).size)
            verifyTransaction(root, cut)
            assertEquals(1, store.query(SessionEventQuery("parent", types = setOf(SessionEventType.FACT))).size)
            assertEquals(1, store.hostLog.events().count { it.payload is SessionEventPayload.Fact })
            journal.enqueue("fixture", transactionDelivery())
            val row = requireNotNull(journal.claim("atomic", "parent", steering = false))
            if (cut != "done") recordTransactionDelivery(store, row)
            assertEquals("RECORDED", journal.completeIfRecorded("atomic")?.outcome)
            assertEquals(1, store.query(started).size)
            val events = store.hostLog.events()
            assertEquals(1, events.count { it.payload is SessionEventPayload.DeliveryQueued })
            assertEquals(1, events.count { it.payload is SessionEventPayload.DeliveryClaimed })
            assertEquals(1, events.count { it.payload is SessionEventPayload.DeliveryDone })
            assertTrue(journal.pending().isEmpty())
        } finally { journal.closeAndJoin(); store.closeAndJoin() }
    }

    private fun verifyTransaction(root: File, cut: String) {
        DriverManager.getConnection("jdbc:sqlite:${File(root, "storage/log.db")}").use { db ->
            db.createStatement().use { statement ->
                statement.executeQuery("PRAGMA integrity_check").use { assertTrue(it.next()); assertEquals("ok", it.getString(1)) }
                statement.executeQuery("PRAGMA foreign_key_check").use { assertFalse(it.next()) }
                if (cut == "queued" || cut == "recorded") {
                    val sha = MessageDigest.getInstance("SHA-256").digest(ATOMIC_TEXT.toByteArray())
                        .joinToString("") { "%02x".format(it) }
                    val owner = if (cut == "queued") "thread IS NULL" else "thread='parent'"
                    statement.executeQuery("SELECT COUNT(*) FROM blob_refs WHERE sha256=X'$sha' AND log IN (SELECT log FROM logs WHERE $owner)").use {
                        assertTrue(it.next())
                        assertEquals("a killed transaction must not leave its blob reference", 0, it.getInt(1))
                    }
                }
            }
        }
    }
}

internal object AppTransactionWorkload {
    @JvmStatic fun main(args: Array<String>): Unit = runBlocking {
        val root = File(args[0])
        val cut = args[1]
        val armed = AtomicBoolean()
        val minimumWritten = if (cut == "queued" || cut == "recorded") 1 else 0
        val faults = StorageFaults { table, written ->
            if (armed.get() && table == "records" && written >= minimumWritten) {
                markDeliveryKillBoundary(root, cut)
                CountDownLatch(1).await() // SIGKILL abandons the real open transaction; no close or rollback runs.
            }
        }
        val store = AppConversations(File(root, "storage"), create = {
            AgentRuntimeBuilder.create().storage(File(root, "storage")).storageDriver(JdbcLogStorage.Factory(faults)).buildStore()
        })
        store.ensureThread("parent")
        store.appendFact("parent", cc.noharry.agent.FactInput("fixture", "kept", SessionJson.Object(emptyMap())))
        store.hostLog.appendFact(cc.noharry.agent.FactInput("fixture", "host", SessionJson.Object(emptyMap())))
        val journal = DeliveryJournal { store }
        if (cut == "queued") armed.set(true)
        journal.enqueue("fixture", transactionDelivery())
        if (cut == "claimed") armed.set(true)
        val row = requireNotNull(journal.claim("atomic", "parent", steering = false))
        if (cut == "recorded") armed.set(true)
        recordTransactionDelivery(store, row)
        if (cut == "done") armed.set(true)
        journal.completeIfRecorded("atomic")
        error("The fault hook did not stop inside the target transaction")
    }
}

private val ATOMIC_TEXT = "uncommitted conversation payload ".repeat(4_000)
private fun transactionDelivery() = Delivery("shown", "title", ATOMIC_TEXT, said = ATOMIC_TEXT, key = "atomic", threadId = "parent")
private suspend fun recordTransactionDelivery(store: AppConversations, row: QueuedDelivery) {
    store.record("parent", RecordedTurn(row.shown, requireNotNull(row.said), "delivery", turnId = row.claim!!.turn))
}
private fun transactionStore(root: File) = AppConversations(File(root, "storage"), create = {
    AgentRuntimeBuilder.create().storage(File(root, "storage")).buildStore()
})
