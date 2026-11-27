package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H1: getting or creating a thread never closes the cycle store lock -> a log's lock -> a commit -> the writer -> the
 * store lock. A creator that finds the thread made meanwhile waits for that log's lock with the store's lock released,
 * and the writer completes a `FULL` commit without the store's lock. Every wait here is bounded, so a deadlock fails
 * the test instead of hanging it.
 */
class CreateLockOrderTest {
    @Test fun aFullCommitCompletesWhileAnotherThreadHoldsTheStoresLock() {
        ThreadLogs.inMemory().use { logs ->
            val other = logs.create("other", created("other"))
            val appended = other.append(RecordType.FACT, fact(1))
            val storeLock = storeLockOf(logs)
            storeLock.lock()
            try {
                val flushed = CountDownLatch(1)
                thread(isDaemon = true) { runCatching { other.flushBlocking(appended.seq) }; flushed.countDown() }
                assertTrue("a FULL commit completes while the store's lock is held elsewhere", flushed.await(5, TimeUnit.SECONDS))
            } finally {
                storeLock.unlock()
            }
        }
    }

    @Test fun aCreatorThatFindsTheThreadMadeMeanwhileWaitsWithoutTheStoresLock() {
        val logs = ThreadLogs(root = null, settings = LogSettings(deleteWaitMillis = 20))
        val t = logs.create("T", created("T"))
        val holder = LockHolder(t.lock)
        val missed = forceLookupMiss(logs, "T")
        val creator = Creator(logs, "T")
        try {
            assertTrue("the creator waits for T's lock", waitUntil { t.lock.hasQueuedThreads() })
            val listed = CountDownLatch(1)
            thread(isDaemon = true) { runCatching { logs.threads() }; listed.countDown() }
            assertTrue("the store's lock is free while a creator waits for a log's lock", listed.await(5, TimeUnit.SECONDS))
        } finally {
            holder.release()
            missed.complete()
        }
        assertSame("the creator gets the thread made meanwhile", t, creator.result(5))
        logs.close()
    }

    /**
     * The whole cycle, forced: a thread holds T's lock and waits for a commit, a creator that missed T in its lookup and
     * found it made meanwhile waits for T's lock, and the writer completes that commit. On 9a64319d the creator held the
     * store's lock, which the writer needed after the `FULL` commit: nothing finished again.
     */
    @Test fun theCycleOfACreatorAWaitingLogAndTheWriterCannotClose() {
        val logs = ThreadLogs(root = null, settings = LogSettings(deleteWaitMillis = 20))
        val t = logs.create("T", created("T"))
        val other = logs.create("other", created("other"))
        val gate = CountDownLatch(1)
        val waited = CountDownLatch(1)
        val missed = forceLookupMiss(logs, "T")
        val holder = thread(isDaemon = true) {
            t.lock.lock()
            try {
                gate.await(10, TimeUnit.SECONDS)
                val appended = other.append(RecordType.FACT, fact(2))
                runCatching { other.flushBlocking(appended.seq) }
                waited.countDown()
            } finally {
                t.lock.unlock()
            }
        }
        assertTrue(waitUntil { t.lock.isLocked })
        val creator = Creator(logs, "T")
        assertTrue("the creator waits for T's lock", waitUntil { t.lock.hasQueuedThreads() })
        gate.countDown()
        assertTrue("the commit the lock's holder waits for completes", waited.await(5, TimeUnit.SECONDS))
        missed.complete()
        holder.join(5_000)
        assertSame(t, creator.result(5))
        logs.close()
    }

    /** Many rounds of three creators of one new id at once, while another log commits `FULL` all along. */
    @Test fun concurrentCreatorsOfOneIdNeverWedgeTheStore() {
        val root = Files.createTempDirectory("h1-stress-").toFile()
        try {
            repeat(STRESS_ROUNDS) { round ->
                val onDisk = round % 2 == 1
                val logs = if (onDisk) ThreadLogs(java.io.File(root, "s$round"), JdbcLogStorage.Factory()) else ThreadLogs.inMemory()
                val stop = AtomicBoolean(false)
                val bg = logs.create("bg", created("bg"))
                val traffic = thread(isDaemon = true) {
                    var k = 0
                    while (!stop.get()) runCatching { val r = bg.append(RecordType.FACT, fact(k++)); bg.flushBlocking(r.seq) }
                }
                val barrier = CyclicBarrier(3)
                val done = CountDownLatch(3)
                repeat(3) {
                    thread(isDaemon = true) {
                        try {
                            barrier.await()
                            logs.create("T", created("T"), syncFull = !onDisk)
                        } finally {
                            done.countDown()
                        }
                    }
                }
                assertTrue("round $round: three creators of one id finish", done.await(5, TimeUnit.SECONDS))
                stop.set(true)
                traffic.join(5_000)
                logs.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** A thread that takes [lock] now and gives it up on [release]. */
    private class LockHolder(lock: ReentrantLock) {
        private val release = CountDownLatch(1)
        private val worker = thread(isDaemon = true) {
            lock.lock()
            try { release.await(30, TimeUnit.SECONDS) } finally { lock.unlock() }
        }

        init {
            check(waitUntil { lock.isLocked })
        }

        fun release() {
            release.countDown()
            worker.join(5_000)
        }
    }

    /** `create(id)` on a thread of its own. */
    private class Creator(logs: ThreadLogs, id: String) {
        private val made = AtomicReference<Any?>()
        private val done = CountDownLatch(1)

        init {
            thread(isDaemon = true) {
                made.set(runCatching { logs.create(id, created(id)) }.getOrElse { it })
                done.countDown()
            }
        }

        fun result(seconds: Long): Any? {
            assertTrue("the creator finishes", done.await(seconds, TimeUnit.SECONDS))
            return made.get()
        }
    }

    private companion object {
        const val STRESS_ROUNDS = 100

        fun storeLockOf(logs: ThreadLogs): ReentrantLock =
            ThreadLogs::class.java.getDeclaredField("storeLock").apply { isAccessible = true }.get(logs) as ReentrantLock

        /**
         * Makes [id]'s next lookup miss while its handle stays published, as a creator's lookup does when another creator
         * publishes the thread right after it: a deletion of [id] that is still pending. Complete it to end that.
         */
        @Suppress("UNCHECKED_CAST")
        fun forceLookupMiss(logs: ThreadLogs, id: String): Completion {
            val tombstones = ThreadLogs::class.java.getDeclaredField("tombstones").apply { isAccessible = true }.get(logs)
                as HashMap<String, Tombstone>
            val pending = Completion()
            storeLockOf(logs).let { lock -> lock.lock(); try { tombstones[id] = Tombstone(pending, -1) } finally { lock.unlock() } }
            return pending
        }

        fun waitUntil(condition: () -> Boolean): Boolean {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < until) {
                if (condition()) return true
                Thread.sleep(5)
            }
            return condition()
        }

        fun created(id: String) =
            RecordCodecs.encode(ThreadCreatedRecord(id, 1, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)))

        fun fact(n: Int) = buildJsonObject {
            put("ns", "test")
            put("kind", "k")
            put("body", buildJsonObject { put("n", n) })
        }
    }
}
