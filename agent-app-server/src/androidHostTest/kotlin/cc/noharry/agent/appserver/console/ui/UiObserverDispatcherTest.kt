package cc.noharry.agent.appserver.console.ui
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UiObserverDispatcherTest {
    @Test
    fun awaitedActionFailsWhenAnEarlierActionStopsTheWorker() = runTest {
        val original = IllegalArgumentException("Fixture UI action failed.")
        val reported = CompletableDeferred<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) +
            CoroutineExceptionHandler { _, failure -> reported.complete(failure) })
        val dispatcher = UiObserverDispatcher(scope) {}
        try {
            dispatcher.dispatch { throw original }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    withTimeout(100) { dispatcher.dispatchAndAwait { error("The later action should never run.") } }
                }.exceptionOrNull()
            }
            assertSame(original, withTimeout(100) { reported.await() })
            val failure = waiting.await()
            assertTrue("Expected a stopped dispatcher error within 100 ms, got $failure", failure is IllegalStateException)
            assertEquals("The UI observer stopped before applying the action.", failure?.message)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun dispatchQueuesUiWorkWithoutBlockingCallerAndPreservesOrder() = runBlocking {
        val owner = Job(coroutineContext.job)
        val scope = CoroutineScope(Dispatchers.Default + owner)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondHandled = CountDownLatch(1)
        val handled = CopyOnWriteArrayList<String>()
        val dispatcher = UiObserverDispatcher(scope) {}

        try {
            dispatcher.dispatch {
                firstStarted.countDown()
                assertTrue(releaseFirst.await(2, TimeUnit.SECONDS))
                handled += "first"
            }
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))

            dispatcher.dispatch {
                handled += "second"
                secondHandled.countDown()
            }

            assertFalse(secondHandled.await(100, TimeUnit.MILLISECONDS))
            releaseFirst.countDown()

            assertTrue(secondHandled.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("first", "second"), handled)
        } finally {
            releaseFirst.countDown()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun dispatchNotifyingCoalescesConsecutiveRefreshes() = runBlocking {
        val owner = Job(coroutineContext.job)
        val scope = CoroutineScope(Dispatchers.Default + owner)
        val notifyCount = AtomicInteger(0)
        val notified = CountDownLatch(1)
        val handled = CopyOnWriteArrayList<String>()
        val dispatcher = UiObserverDispatcher(scope) {
            notifyCount.incrementAndGet()
            notified.countDown()
        }

        try {
            dispatcher.dispatchNotifying { handled += "a" }
            dispatcher.dispatchNotifying { handled += "b" }

            assertTrue(notified.await(2, TimeUnit.SECONDS))
            Thread.sleep(100)

            assertEquals(listOf("a", "b"), handled)
            assertEquals(1, notifyCount.get())
        } finally {
            owner.cancelAndJoin()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun resettingDiscardsTheOldNotificationAndAllowsANewOne() {
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val notifiedAt = mutableListOf<Long>()
        val dispatcher = UiObserverDispatcher(scope) { notifiedAt += scheduler.currentTime }
        val previousStore = dispatcher.notificationRequest()
        try {
            previousStore()
            scheduler.advanceTimeBy(8)
            dispatcher.resetPendingNotification()
            previousStore()
            scheduler.advanceTimeBy(4)
            dispatcher.notificationRequest().invoke()
            scheduler.advanceTimeBy(17)
            assertEquals(listOf(28L), notifiedAt)
        } finally {
            scope.cancel()
            scheduler.runCurrent()
        }
    }
}
