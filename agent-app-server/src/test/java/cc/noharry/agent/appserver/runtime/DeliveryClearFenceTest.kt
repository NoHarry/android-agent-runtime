@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.appserver.server.Delivery
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import java.util.concurrent.atomic.AtomicBoolean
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
class DeliveryClearFenceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun clearDrainsWorkersAndRejectsCapturedProducersBeforeTheDeletedRootCanBeOpenedAgain() = runBlocking {
        val root = temporary.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val entered = CompletableDeferred<Unit>()
        val released = AtomicBoolean()
        val executor = object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery) = DeliveryAttempt("parent", DeliveryMode.RECORDED)
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                try { entered.complete(Unit); awaitCancellation() } finally { released.set(true) }
            }
        }
        fun engine() = AppDeliveryEngines.forRoot(root, { store }) { DeliveryQueue(scope, it, Mutex(), {}, executor, retryMillis = 5) }
        val first = engine()
        var second: AppDeliveryEngine? = null
        try {
            first.journal.enqueue("plans", Delivery("shown", "title", "model", key = "clear"))
            first.queue.submit("clear")
            withTimeout(10_000) { entered.await() }
            AppDeliveryEngines.closeForClear(root)
            assertTrue(released.get())
            store.closeAndJoin(); root.deleteRecursively()
            assertTrue(runCatching { engine() }.isFailure)
            assertTrue(runCatching { first.journal.enqueue("plans", Delivery("old", "title", "model", key = "late")) }.isFailure)
            first.queue.submit("clear")
            delay(20)
            assertFalse(root.exists())
            AppDeliveryEngines.reopen(root)
            store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
            second = engine()
            second.queue.restore()
            assertTrue(second.journal.pending().isEmpty())
        } finally {
            AppDeliveryEngines.reopen(root)
            first.queue.closeAndJoin(); second?.queue?.closeAndJoin()
            scope.cancel(); store.closeAndJoin(); AppDeliveryEngines.resetForTests()
        }
    }

    @Test fun anAbortedClearReopensThePreservedJournalAndRestoresItsPendingDelivery() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val available = AtomicBoolean()
        val planned = CompletableDeferred<Unit>()
        val executor = object : DeliveryExecutor {
            override suspend fun plan(row: QueuedDelivery): DeliveryAttempt? {
                planned.complete(Unit)
                return if (available.get()) DeliveryAttempt("target", DeliveryMode.RECORDED) else null
            }
            override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
                store.record("target", cc.noharry.agent.RecordedTurn(row.shown, row.said!!, "plan", turnId = DeliveryJournal.turnId(row.key)))
                return true
            }
        }
        fun engine() = AppDeliveryEngines.forRoot(root, { store }) { DeliveryQueue(scope, it, Mutex(), {}, executor, retryMillis = 5) }
        val before = engine()
        var restored: AppDeliveryEngine? = null
        try {
            before.journal.enqueue("plans", Delivery("shown", "title", "model", said = "reply", key = "preserved"))
            before.queue.submit("preserved")
            withTimeout(10_000) { planned.await() }
            AppDeliveryEngines.closeForClear(root)
            // A live writer refused to stop, so storage remains. Reopen must also restart its disposable queue.
            AppDeliveryEngines.reopen(root)
            available.set(true)
            restored = engine()
            restored.queue.restore()
            withTimeout(10_000) { while (restored.journal.completion("preserved") == null) delay(5) }
            assertTrue(restored.journal.pending().isEmpty())
            assertEquals("RECORDED", restored.journal.completion("preserved")?.outcome)
        } finally {
            AppDeliveryEngines.reopen(root); before.queue.closeAndJoin(); restored?.queue?.closeAndJoin()
            scope.cancel(); store.closeAndJoin(); AppDeliveryEngines.resetForTests()
        }
    }
}
