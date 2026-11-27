package cc.noharry.agent.appserver.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoadedLogSweepTest {
    @Test fun requestsDuringASweepScheduleExactlyOneFollowUp() = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val firstSweep = CompletableDeferred<Unit>()
        val seen = mutableListOf<Int>()
        val sweep = LoadedLogSweep<Int>(CoroutineScope(SupervisorJob() + dispatcher)) { id ->
            seen += id
            if (id == 1) firstSweep.await()
        }
        try {
            sweep.request(1)
            scheduler.advanceTimeBy(250)
            scheduler.runCurrent()
            assertEquals(listOf(1), seen)
            for (id in 2..100) sweep.request(id)
            firstSweep.complete(Unit)
            scheduler.runCurrent()
            scheduler.advanceTimeBy(250)
            scheduler.runCurrent()
            assertEquals(listOf(1, 100), seen)
        } finally {
            firstSweep.complete(Unit)
            val closing = async(dispatcher) { sweep.closeAndJoin() }
            scheduler.runCurrent()
            closing.await()
        }
    }

    @Test fun closeWaitsForTheInFlightSweepAndDropsItsFollowUp() = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val firstSweep = CompletableDeferred<Unit>()
        val seen = mutableListOf<Int>()
        val sweep = LoadedLogSweep<Int>(CoroutineScope(SupervisorJob() + dispatcher)) { id ->
            seen += id
            withContext(NonCancellable) { firstSweep.await() }
        }
        sweep.request(1)
        scheduler.advanceTimeBy(250)
        scheduler.runCurrent()
        assertEquals(listOf(1), seen)
        sweep.request(2)
        val closing = async(dispatcher) { sweep.closeAndJoin() }
        try {
            scheduler.runCurrent()
            assertFalse(closing.isCompleted)
        } finally {
            firstSweep.complete(Unit)
            scheduler.runCurrent()
            closing.await()
        }
        assertEquals(listOf(1), seen)
    }
}
