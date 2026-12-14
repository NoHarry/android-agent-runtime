@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.server.Delivery
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Queue shutdown can log a closed wake channel while the worker cancellation catches up.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DeliveryQueueTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun durableQueueOrderWinsEvenWhenTheLaterProducerStartsItsWorkerFirst() = runBlocking {
        val fixture = Fixture(temporary.newFolder())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val performed = CopyOnWriteArrayList<String>()
        val notified = CopyOnWriteArrayList<String>()
        val queue = fixture.queue(executor(fixture) { row ->
            performed += row.key
            if (row.key == "first") { entered.complete(Unit); release.await() }
        })
        try {
            fixture.enqueue("first"); fixture.enqueue("second")
            queue.submit("second") { notified += "second" }
            withTimeout(10_000) { entered.await() }
            queue.submit("first") { notified += "first" }
            release.complete(Unit)
            await { notified.size == 2 }
            assertEquals(listOf("first", "second"), performed.toList())
            assertEquals(listOf("first", "second"), notified.toList())
            assertNotNull(fixture.enqueue("first").completed)
            queue.submit("first") { notified += "duplicate" }
            delay(30)
            assertEquals(listOf("first", "second"), notified.toList())
            assertEquals(2, fixture.starts())
        } finally { release.complete(Unit); queue.closeAndJoin(); fixture.close() }
    }

    @Test fun aClaimWithoutItsTargetRecordIsRetriedAfterRestart() = runBlocking {
        val root = temporary.newFolder()
        val before = Fixture(root)
        val entered = CompletableDeferred<Unit>()
        val queue = before.queue(object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.RECORDED)
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                entered.complete(Unit); awaitCancellation()
            }
        })
        try {
            before.enqueue("cut-before-record")
            queue.submit("cut-before-record")
            withTimeout(10_000) { entered.await() }
        } finally { queue.closeAndJoin(); before.close() }
        val after = Fixture(root)
        val calls = AtomicInteger()
        val restored = after.queue(executor(after) { calls.incrementAndGet() })
        try {
            restored.restore()
            await { after.journal.completion("cut-before-record") != null }
            assertEquals(1, calls.get())
            assertEquals(1, after.starts())
        } finally { restored.closeAndJoin(); after.close() }
    }

    @Test fun aTargetRecordCommittedBeforeDoneIsRecoveredWithoutRepeatingTheEffect() = runBlocking {
        val root = temporary.newFolder()
        val before = Fixture(root)
        val recorded = CompletableDeferred<Unit>()
        val queue = before.queue(object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.RECORDED)
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                before.record(row); recorded.complete(Unit); awaitCancellation()
            }
        })
        try {
            before.enqueue("cut-after-record")
            queue.submit("cut-after-record")
            withTimeout(10_000) { recorded.await() }
        } finally { queue.closeAndJoin(); before.close() }
        val after = Fixture(root)
        val effects = AtomicInteger()
        val notices = AtomicInteger()
        val restored = after.queue(executor(after) { effects.incrementAndGet() })
        try {
            restored.restore()
            assertNotNull(after.journal.completion("cut-after-record"))
            assertNotNull(after.enqueue("cut-after-record").completed)
            restored.submit("cut-after-record") { notices.incrementAndGet() }
            await { notices.get() == 1 }
            assertEquals(0, effects.get())
            assertEquals(1, after.starts())
        } finally { restored.closeAndJoin(); after.close() }
    }

    @Test fun busyAdmissionRetriesWithoutConsumingOrDuplicatingTheDelivery() = runBlocking {
        val fixture = Fixture(temporary.newFolder())
        val attempts = AtomicInteger()
        val notices = AtomicInteger()
        val queue = fixture.queue(object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.RECORDED)
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                if (attempts.incrementAndGet() == 1) { assertNull(fixture.journal.completion(row.key)); return false }
                fixture.record(row); return true
            }
        })
        try {
            fixture.enqueue("busy")
            queue.submit("busy") { notices.incrementAndGet() }
            await { notices.get() == 1 }
            assertEquals(2, attempts.get())
            assertEquals(1, fixture.starts())
        } finally { queue.closeAndJoin(); fixture.close() }
    }

    @Test fun admittedButNotYetDurableTurnKeepsItsClaimInsteadOfBeingSteeredASecondCopy() = runBlocking {
        val fixture = Fixture(temporary.newFolder())
        val running = AtomicBoolean(false)
        val attempts = AtomicInteger()
        val notices = AtomicInteger()
        val queue = fixture.queue(object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", if (running.get()) DeliveryMode.STEERED else DeliveryMode.TURN)
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean { attempts.incrementAndGet(); running.set(true); return true }
            override fun awaitingRecord(attempt: DeliveryAttempt, key: String) = running.get()
        })
        try {
            fixture.enqueue("slow-start")
            queue.submit("slow-start") { notices.incrementAndGet() }
            await { running.get() }
            delay(30)
            assertEquals(1, attempts.get())
            assertEquals(DeliveryJournal.turnId("slow-start"), fixture.journal.get("slow-start")?.claim?.turn)
            fixture.record(fixture.journal.get("slow-start")!!)
            running.set(false)
            await { notices.get() == 1 }
            assertEquals(1, attempts.get())
        } finally { queue.closeAndJoin(); fixture.close() }
    }

    @Test fun stoppingAnObserverDropsItsClosureAndANewPluginGenerationCanObserveTheCommittedResult() = runBlocking {
        val fixture = Fixture(temporary.newFolder())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val oldOwner = Any()
        val newOwner = Any()
        val oldCallbacks = AtomicInteger()
        val newCallbacks = AtomicInteger()
        val queue = fixture.queue(executor(fixture) { entered.complete(Unit); release.await() })
        try {
            fixture.enqueue("generation")
            queue.submit("generation", observer = oldOwner) { oldCallbacks.incrementAndGet() }
            withTimeout(10_000) { entered.await() }
            queue.forgetObserver(oldOwner)
            release.complete(Unit)
            await { fixture.journal.completion("generation") != null }
            assertEquals(0, oldCallbacks.get())
            queue.submit("generation", observer = newOwner) { newCallbacks.incrementAndGet() }
            await { newCallbacks.get() == 1 }
            queue.submit("generation", observer = newOwner) { newCallbacks.incrementAndGet() }
            delay(30)
            assertEquals(1, newCallbacks.get())
            assertEquals(1, fixture.starts())
        } finally { release.complete(Unit); queue.closeAndJoin(); fixture.close() }
    }

    @Test fun stoppingTheQueueCancelsItsRestoreWhileTheInitialImportIsStillPending() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val requested = CompletableDeferred<Unit>()
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() },
            initialize = { entered.complete(Unit); release.await() })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val requests = AtomicInteger()
        val journal = DeliveryJournal { requests.incrementAndGet(); requested.complete(Unit); store }
        val queue = DeliveryQueue(scope, journal, Mutex(), {}, object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery): DeliveryAttempt? = error("No effect before import")
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery) = error("No effect before import")
        })
        try {
            store.begin()
            entered.await()
            queue.restoreAsync()
            withTimeout(1_000) { requested.await() }
            queue.restoreAsync()
            assertEquals("concurrent startup restores coalesce", 1, requests.get())
            withTimeout(1_000) { queue.closeAndJoin() }
            assertFalse("stopping a consumer must not cancel the store's import", release.isCompleted)
        } finally {
            release.complete(Unit)
            queue.closeAndJoin()
            scope.cancel()
            store.closeAndJoin()
        }
    }

    @Test fun aFailedAttemptBacksOffWithoutBlockingALaterDelivery() = runBlocking {
        val fixture = Fixture(temporary.newFolder())
        val failed = AtomicInteger()
        val queue = fixture.queue(object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.RECORDED)
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                if (row.key == "failing") failed.incrementAndGet() else fixture.record(row)
                return true
            }
        })
        try {
            fixture.enqueue("failing"); fixture.enqueue("later")
            queue.submit("failing")
            await { fixture.journal.completion("later") != null }
            delay(100)
            assertEquals("A failed admission must not create an unbounded series of failure turns", 1, failed.get())
            assertNotNull(fixture.journal.get("failing"))
            assertNull(fixture.journal.completion("failing"))
            assertEquals(1, fixture.starts())
        } finally { queue.closeAndJoin(); fixture.close() }
    }

    @Test fun waitingForOneAdmittedTurnsFirstRecordDoesNotBlockAnotherTarget() = runBlocking {
        val fixture = Fixture(temporary.newFolder())
        val attempts = AtomicInteger()
        val queue = fixture.queue(object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.TURN)
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                if (row.key == "starting") attempts.incrementAndGet() else fixture.record(row)
                return true
            }
            override fun awaitingRecord(attempt: DeliveryAttempt, key: String) = key == "starting"
        })
        try {
            fixture.enqueue("starting"); fixture.enqueue("other")
            queue.submit("starting")
            await { fixture.journal.completion("other") != null }
            delay(30)
            assertEquals(1, attempts.get())
            assertNotNull(fixture.journal.get("starting")?.claim)
            assertNull(fixture.journal.completion("starting"))
        } finally { queue.closeAndJoin(); fixture.close() }
    }

    @Test fun exhaustingTheFailureBudgetParksOnlyThatKeyUntilItIsExplicitlyResubmitted() = runBlocking {
        val fixture = Fixture(temporary.newFolder())
        val attempts = AtomicInteger()
        val callbacks = AtomicInteger()
        val queue = fixture.queue(object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.RECORDED)
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                if (row.key == "failed") attempts.incrementAndGet() else fixture.record(row)
                return true
            }
        }, failedRetryMillis = 5, maxFailedAttempts = 2)
        try {
            fixture.enqueue("failed")
            queue.submit("failed") { callbacks.incrementAndGet() }
            await { attempts.get() == 2 }
            delay(50)
            assertEquals("an exhausted key must not retry on its own", 2, attempts.get())
            assertEquals(0, callbacks.get())
            assertNotNull(fixture.journal.get("failed"))
            fixture.enqueue("later"); queue.submit("later")
            await { fixture.journal.completion("later") != null }
            assertEquals("another producer must not reset the parked key's budget", 2, attempts.get())
            queue.submit("failed")
            await { attempts.get() == 4 }
            delay(50)
            assertEquals(4, attempts.get())
            assertEquals(0, callbacks.get())
            assertNull(fixture.journal.completion("failed"))
        } finally { queue.closeAndJoin(); fixture.close() }
    }

    private fun executor(fixture: Fixture, before: suspend (QueuedDelivery) -> Unit) = object : DeliveryExecutor {
        override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.RECORDED)
        override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean { before(row); fixture.record(row); return true }
    }

    private class Fixture(root: File) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val journal = DeliveryJournal { store }
        fun queue(executor: DeliveryExecutor, failedRetryMillis: Long = 30_000, maxFailedAttempts: Int = 6) =
            DeliveryQueue(scope, journal, Mutex(), {}, executor, retryMillis = 5,
                failedRetryMillis = failedRetryMillis, maxFailedAttempts = maxFailedAttempts)
        suspend fun enqueue(key: String) = journal.enqueue("plans", Delivery("shown", "title", "model", said = "reply", key = key, threadId = "parent"))
        suspend fun record(row: QueuedDelivery) = store.record("parent", RecordedTurn(row.shown, row.said.orEmpty(), "delivery", turnId = DeliveryJournal.turnId(row.key)))
        suspend fun starts() = store.query(SessionEventQuery("parent", types = setOf(SessionEventType.RUN_STARTED))).size
        suspend fun close() { scope.cancel(); journal.closeAndJoin(); store.closeAndJoin() }
    }

    private suspend fun await(condition: suspend () -> Boolean) { withTimeout(10_000) { while (!condition()) delay(5) } }
}
