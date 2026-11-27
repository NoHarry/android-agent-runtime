@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.SteerOptions
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.appserver.server.Delivery
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.LogProjectionHarness
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeliveryJournalTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun queueAndClaimAreDurableAndIdempotentAcrossRepeatedRestarts() = runBlocking {
        val root = temporary.newFolder()
        repeat(3) { round ->
            val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
            val journal = DeliveryJournal { store }
            try {
                val first = journal.enqueue("plans", delivery("same"))
                assertEquals("same", first.key)
                assertNull(first.completed)
                assertEquals(1, journal.pending().size)
                if (round == 0) journal.claim("same", "parent", steering = false)
                assertEquals(DeliveryJournal.turnId("same"), journal.get("same")?.claim?.turn)
                assertNull(journal.completeIfRecorded("same"))
                assertEquals(1, journal.recover().size)
                assertEquals(1, store.hostLog.events().count { it.payload is SessionEventPayload.DeliveryQueued })
            } finally { journal.closeAndJoin(); store.closeAndJoin() }
        }
    }

    @Test fun aRecordedTurnCommittedBeforeDoneIsAcknowledgedOnRestartWithoutRecordingAgain() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val journal = DeliveryJournal { store }
        journal.enqueue("plans", delivery("recorded", said = "spoken reply"))
        val claimed = journal.claim("recorded", "parent", steering = false)!!
        store.record("parent", RecordedTurn(claimed.shown, "spoken reply", "delivery", forModel = claimed.forModel,
            turnId = claimed.claim!!.turn))
        journal.closeAndJoin(); store.closeAndJoin()
        val reopened = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val restored = DeliveryJournal { reopened }
        try {
            assertTrue(restored.recover().isEmpty())
            assertEquals("RECORDED", restored.completion("recorded")?.outcome)
            assertNotNull(restored.enqueue("plans", delivery("recorded")).completed)
            assertEquals(1, reopened.query(SessionEventQuery("parent", types = setOf(SessionEventType.RUN_STARTED))).size)
            val events = reopened.hostLog.events()
            assertEquals(1, events.count { it.payload is SessionEventPayload.DeliveryDone })
            LogProjectionHarness.check(DeliveriesProjection, events, reopened.hostLog.read(DeliveriesProjection), snapshots = events.size)
        } finally { restored.closeAndJoin(); reopened.closeAndJoin() }
    }

    @Test fun realTurnStartAndSteeringRequestsAreAcceptedOnlyForTheClaimedThreadAndIdentity() = runBlocking {
        val root = temporary.newFolder()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest) = flow {
                entered.complete(Unit); release.await()
                emit(ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""))
                emit(ModelEvent.Completed)
            }
        }
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val journal = DeliveryJournal { store }
        val runtime = AgentRuntimeBuilder.create().model(model).storage(root).build()
        val thread = runtime.startThread(ThreadOptions(threadId = "parent"))
        val running = async { thread.run("start") }
        try {
            withTimeout(10_000) { entered.await() }
            journal.enqueue("plans", delivery("steering"))
            journal.claim("steering", "another", steering = true)
            val id = DeliveryJournal.turnId("steering")
            thread.steer("report", SteerOptions(requestId = id, shown = "display"))
            assertNull(journal.completeIfRecorded("steering"))
            journal.claim("steering", "parent", steering = true)
            assertNull("Queued steering can still be dropped before the model sees it", journal.completeIfRecorded("steering"))
            journal.enqueue("plans", delivery("turn"))
            journal.claim("turn", "parent", steering = false)
            assertNull(journal.completeIfRecorded("turn"))
            release.complete(Unit); running.await()
            assertEquals("STEERED", journal.completeIfRecorded("steering")?.outcome)
            thread.run("report", cc.noharry.agent.TurnOptions(turnId = DeliveryJournal.turnId("turn")))
            assertEquals("TURN", journal.completeIfRecorded("turn")?.outcome)
        } finally { release.complete(Unit); running.cancelAndJoin(); runtime.closeAndJoin(); journal.closeAndJoin(); store.closeAndJoin() }
    }

    @Test fun distinctPluginsCannotTakeOverAQueuedOrCompletedKey() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val journal = DeliveryJournal { store }
        try {
            journal.enqueue("plans", delivery("owned", said = "reply"))
            assertTrue(runCatching { journal.enqueue("another", delivery("owned")) }.exceptionOrNull() is IllegalArgumentException)
            val row = journal.claim("owned", "parent", steering = false)!!
            store.record("parent", RecordedTurn("shown", "reply", "delivery", turnId = row.claim!!.turn))
            journal.completeIfRecorded("owned")
            assertTrue(runCatching { journal.enqueue("another", delivery("owned")) }.exceptionOrNull() is IllegalArgumentException)
        } finally { journal.closeAndJoin(); store.closeAndJoin() }
    }

    @Test fun aReadOnlyStartupLeavesPendingAcknowledgementsUntilTheWriterBecomesAvailable() = runBlocking {
        val root = temporary.newFolder()
        var store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        var journal = DeliveryJournal { store }
        journal.enqueue("plans", delivery("locked", said = "reply"))
        val row = journal.claim("locked", "parent", steering = false)!!
        store.record("parent", RecordedTurn("shown", "reply", "delivery", turnId = row.claim!!.turn))
        journal.closeAndJoin(); store.closeAndJoin()
        val channel = FileChannel.open(java.io.File(root, "writer.lock").toPath(), StandardOpenOption.WRITE, StandardOpenOption.CREATE)
        val held = channel.lock()
        store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        journal = DeliveryJournal { store }
        try {
            assertFalse(journal.writable())
            assertEquals(1, journal.recover().size)
            assertNull(journal.completeIfRecorded("locked"))
            held.release(); channel.close()
            withTimeout(10_000) { while (journal.recover().isNotEmpty()) delay(20) }
            assertEquals("RECORDED", journal.completion("locked")?.outcome)
        } finally { if (held.isValid) held.release(); channel.close(); journal.closeAndJoin(); store.closeAndJoin() }
    }

    @Test fun aRecordedStartupFailureCannotConsumeAModelDelivery() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val journal = DeliveryJournal { store }
        try {
            journal.enqueue("plans", delivery("startup"))
            val row = journal.claim("startup", "parent", steering = false)!!
            store.record("parent", RecordedTurn("shown", "", "startup", status = cc.noharry.agent.TurnStatus.FAILED,
                error = cc.noharry.agent.TurnError("RUNTIME_INIT_FAILED", "fixture failure"), turnId = row.claim!!.turn))
            assertNull(journal.completeIfRecorded("startup"))
            assertEquals(1, journal.recover().size)
        } finally { journal.closeAndJoin(); store.closeAndJoin() }
    }

    @Test fun canonicalKeysKeepIdempotencyAndOwnershipWhenCredentialsAreMasked() = runBlocking {
        val root = temporary.newFolder()
        val credential = "delivery-credential-fixture"
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val lease = store.registerCredentials { listOf(credential) }
        val journal = DeliveryJournal { store }
        try {
            val delivery = delivery("plans:$credential")
            val key = journal.enqueue("plans", delivery).key
            assertFalse(key.contains(credential))
            assertEquals(key, journal.enqueue("plans", delivery).key)
            assertEquals(1, store.hostLog.events().count { it.payload is SessionEventPayload.DeliveryQueued })
            assertTrue(runCatching { journal.enqueue("another", delivery) }.exceptionOrNull() is IllegalArgumentException)
        } finally { lease.close(); journal.closeAndJoin(); store.closeAndJoin() }
    }

    @Test fun ensureThreadAndEnqueueFlushTargetThreadAndProtectFromPrune() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("delivery-target-durability-").toFile()
        try {
            val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
            val journal = DeliveryJournal { store }
            try {
                store.ensureThread("parent")
                val ensured = store.logStatus("parent")
                assertTrue("ensureThread must create thread.created before returning (D12): $ensured", ensured.exists && ensured.lastSeq >= 0L)
                assertTrue(
                    "ensureThread must commit thread.created into SQLite log.db before returning (D12 / T5)",
                    sqliteRecordCount(java.io.File(root, "log.db"), "parent", "thread.created") >= 1,
                )

                journal.enqueue("plans", delivery("k-durability"))
                val afterEnqueue = store.logStatus("parent")
                assertTrue("dependent delivery.queued must sync target thread to durableSeq >= 0 (D12): $afterEnqueue", afterEnqueue.durable && afterEnqueue.durableSeq >= 0L)
                assertTrue(
                    "enqueue must commit delivery.queued into SQLite log.db before returning",
                    sqliteRecordCount(java.io.File(root, "log.db"), null, "delivery.queued") >= 1,
                )
                assertTrue("pending delivery must protect its target thread from maintenance prune", "parent" in store.pendingDeliveryThreads())
            } finally {
                journal.closeAndJoin()
                store.closeAndJoin()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun sqliteRecordCount(db: java.io.File, threadId: String?, recordType: String): Int =
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.path}").use { conn ->
            val logId = if (threadId == null) {
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT log FROM logs WHERE thread IS NULL").use { if (it.next()) it.getLong(1) else return 0 }
                }
            } else {
                conn.prepareStatement("SELECT log FROM logs WHERE thread = ?").use { ps ->
                    ps.setString(1, threadId)
                    ps.executeQuery().use { if (it.next()) it.getLong(1) else return 0 }
                }
            }
            val lo = logId shl 40
            val hi = lo or ((1L shl 40) - 1L)
            conn.prepareStatement("SELECT COUNT(*) FROM records WHERE id BETWEEN ? AND ? AND type = ?").use { ps ->
                ps.setLong(1, lo); ps.setLong(2, hi); ps.setString(3, recordType)
                ps.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
            }
        }

    private fun delivery(key: String, said: String? = null) = Delivery("shown", "title", "model", said = said, key = key, threadId = "parent")
}
