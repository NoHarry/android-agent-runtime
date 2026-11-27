@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * H2: a deletion whose mark fails leaves the thread exactly as it was (listed, readable, usable, deletable, and so after
 * a restart); a retried deletion really deletes, and a deletion that returned is gone after a restart. The mark fails
 * in the database itself: the update of the thread's `logs` row throws, as a full disk makes it.
 */
class FailedDeleteTest {
    private val fixtures = ArrayList<LogFixture>()

    private fun fixture(settings: LogSettings = LogFixture.QUICK) = LogFixture(JdbcDriver, settings).also { fixtures += it }

    @After
    fun close() = fixtures.forEach { runCatching { it.close() } }

    /**
     * Once [armed], makes the next write of a `logs` row (a deletion mark here) wait for [release], then fail if asked;
     * the writes after it pass.
     */
    private class MarkGate(fixture: LogFixture) {
        private val reached = CountDownLatch(1)
        private val released = CountDownLatch(1)

        @Volatile
        private var failIt = true

        @Volatile
        var armed = false

        init {
            fixture.faults.hook = { table, _ ->
                if (table == "logs" && armed) {
                    armed = false
                    reached.countDown()
                    released.await(30, TimeUnit.SECONDS)
                    if (failIt) throw IOException("database or disk is full (injected)")
                }
            }
        }

        /** The next mark fails at once. */
        fun failNow() {
            armed = true
            released.countDown()
        }

        fun awaitReached() = assertTrue("the mark reached the database", reached.await(10, TimeUnit.SECONDS))

        /** Lets the waiting write through: it fails when [fails], else commits. */
        fun release(fails: Boolean) {
            failIt = fails
            released.countDown()
        }
    }

    private fun ThreadLogs.withMessages(id: String, count: Int): ThreadLog {
        val log = create(id, obj("id" to id))
        repeat(count) { n -> log.append(RecordType.MESSAGE, obj("text" to "$id-$n")) }
        log.flushNow()
        return log
    }

    private fun texts(log: ThreadLog): List<String> = log.records(1).use { cursor ->
        generateSequence { cursor.next() }.map { it.data["text"].toString().trim('"') }.toList()
    }

    @Test
    fun aDeleteWhoseMarkFailsLeavesTheThreadAsItWasAndARetryReallyDeletes() {
        val fixture = fixture()
        val gate = MarkGate(fixture)
        val before = fixture.logs.withMessages("p", 3)
        gate.failNow()
        val thrown = runCatching { fixture.logs.delete("p") }.exceptionOrNull()
        assertEquals(LogErrorCodes.STORAGE_FAILED, (thrown as? LogFailedException)?.code)
        assertTrue("still listed", "p" in fixture.logs.threads())
        val opened = fixture.logs.open("p")
        assertNotNull("still readable", opened)
        val again = opened!!
        assertEquals("the same log", before.logId, again.logId)
        assertEquals(listOf("p-0", "p-1", "p-2"), texts(again))
        again.append(RecordType.MESSAGE, obj("text" to "p-3"))
        again.flushNow()
        assertSame("getting or creating it gets it", again, fixture.logs.create("p", obj("id" to "p")))
        val restarted = fixture.reopen()
        assertTrue("listed after a restart", "p" in restarted.threads())
        assertEquals(listOf("p-0", "p-1", "p-2", "p-3"), texts(restarted.open("p")!!))
        assertTrue("a retry deletes", restarted.delete("p"))
        assertFalse(restarted.threads().contains("p"))
        val afterRetry = fixture.reopen()
        assertFalse("gone after a restart", "p" in afterRetry.threads())
        assertNull(afterRetry.open("p"))
    }

    /**
     * The mark is still running when the deletion gives up waiting: the thread stays hidden until it is done, a creator of
     * its id waits for it, and a mark that then fails leaves the thread as it was; the retry's own mark, late as well,
     * commits: the id is free again, for a new log, and the old thread is gone after a restart.
     */
    @Test
    fun aMarkThatFailsAfterTheDeleteGaveUpLeavesTheThreadAndALateRetryFreesTheId() {
        val fixture = fixture(LogFixture.QUICK.copy(deleteWaitMillis = 1_500))
        val first = MarkGate(fixture)
        val before = fixture.logs.withMessages("p", 2)
        first.armed = true
        assertEquals(LogErrorCodes.STORAGE_FAILED, (runCatching { fixture.logs.delete("p") }.exceptionOrNull() as? LogFailedException)?.code)
        first.awaitReached()
        assertFalse("hidden while its mark runs", "p" in fixture.logs.threads())
        assertNull(fixture.logs.open("p"))
        val creator = creatorOf(fixture.logs, "p")
        first.release(fails = true)
        val kept = creator.result()
        assertEquals("a failed mark leaves the thread: its creator gets it", before.logId, kept.logId)
        assertEquals(listOf("p-0", "p-1"), texts(kept))
        assertTrue("listed again", "p" in fixture.logs.threads())

        val second = MarkGate(fixture)
        second.armed = true
        assertEquals(LogErrorCodes.STORAGE_FAILED, (runCatching { fixture.logs.delete("p") }.exceptionOrNull() as? LogFailedException)?.code)
        second.awaitReached()
        val recreator = creatorOf(fixture.logs, "p")
        second.release(fails = false)
        val made = recreator.result()
        assertNotEquals("a committed mark frees the id: its creator makes a new log", before.logId, made.logId)
        assertEquals(emptyList<String>(), texts(made))
        val restarted = fixture.reopen()
        assertEquals(made.logId, restarted.open("p")!!.logId)
        assertEquals(emptyList<String>(), texts(restarted.open("p")!!))
    }

    /**
     * A creator that gives up waiting for a deletion still marking fails at once, and never gets the thread being
     * deleted; once that mark fails, the thread is listed again with nothing else asking for it first.
     */
    @Test
    fun aCreatorThatGivesUpOnAPendingDeletionFailsAndTheThreadComesBackWhenTheMarkFails() {
        val fixture = fixture(LogFixture.QUICK.copy(deleteWaitMillis = 1_500))
        val gate = MarkGate(fixture)
        val before = fixture.logs.withMessages("p", 2)
        gate.armed = true
        try {
            assertEquals(LogErrorCodes.STORAGE_FAILED, (runCatching { fixture.logs.delete("p") }.exceptionOrNull() as? LogFailedException)?.code)
            gate.awaitReached()
            val creator = creatorOf(fixture.logs, "p")
            val outcome = creator.outcome(5)
            assertTrue("the creator gives up while the mark still runs: $outcome", outcome is LogFailedException)
            assertEquals(LogErrorCodes.STORAGE_FAILED, (outcome as LogFailedException).code)
        } finally {
            gate.release(fails = true)
        }
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while ("p" !in fixture.logs.threads() && System.nanoTime() < until) Thread.sleep(10)
        assertTrue("listed again once the mark failed", "p" in fixture.logs.threads())
        val kept = fixture.logs.open("p")!!
        assertEquals(before.logId, kept.logId)
        assertEquals(listOf("p-0", "p-1"), texts(kept))
    }

    /** `create(id)` on a thread of its own. */
    private class Creator(logs: ThreadLogs, id: String) {
        private val made = AtomicReference<Any?>()
        private val done = CountDownLatch(1)

        init {
            thread(isDaemon = true) {
                made.set(runCatching { logs.create(id, obj("id" to id)) }.getOrElse { it })
                done.countDown()
            }
        }

        /** What `create` returned or threw; null when it has not finished within [seconds]. */
        fun outcome(seconds: Long): Any? = if (done.await(seconds, TimeUnit.SECONDS)) made.get() else null

        fun result(): ThreadLog {
            assertTrue("the creator finishes", done.await(10, TimeUnit.SECONDS))
            return when (val value = made.get()) {
                is ThreadLog -> value
                is Throwable -> throw AssertionError("the creator failed", value)
                else -> fail("no result") as Nothing
            }
        }
    }

    private fun creatorOf(logs: ThreadLogs, id: String) = Creator(logs, id)

    /** Through the public API, on a store whose commits fail while [OutageRuntime.outage] is set. */
    @Test
    fun aDeleteThreadThatFailsLeavesTheConversationAndARetryReallyDeletesIt(): Unit = runBlocking {
        val dir = Files.createTempDirectory("failed-delete-").toFile()
        try {
            val outage = OutageRuntime(dir)
            var rt = outage.runtime()
            try {
                rt.startThread(ThreadOptions(threadId = "p")).run("first")
                val items = rt.resumeThread("p").items().size
                outage.failing = true
                val thrown = runCatching { rt.deleteThread("p") }.exceptionOrNull()
                outage.failing = false
                assertTrue("deleteThread throws STORAGE_FAILED: $thrown", thrown?.message?.startsWith(LogErrorCodes.STORAGE_FAILED) == true)
                assertEquals("still listed", listOf("p"), rt.listThreads().map { it.id })
                assertEquals("still readable", items, rt.resumeThread("p").items().size)
                rt.resumeThread("p").run("second")
                val grown = rt.resumeThread("p").items().size
                assertTrue("still usable", grown > items)
                rt.closeAndJoin()
                rt = outage.runtime()
                assertEquals("listed after a restart", listOf("p"), rt.listThreads().map { it.id })
                assertEquals(grown, rt.resumeThread("p").items().size)
                rt.deleteThread("p")
                assertEquals(emptyList<String>(), rt.listThreads().map { it.id })
                rt.closeAndJoin()
                rt = outage.runtime()
                assertEquals("gone after a restart", emptyList<String>(), rt.listThreads().map { it.id })
            } finally {
                runCatching { rt.closeAndJoin() }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Runtimes on one root whose `logs` row writes fail while [failing] is set. */
    private class OutageRuntime(private val dir: File) {
        @Volatile
        var failing = false

        fun runtime(): AgentRuntime = AgentRuntimeBuilder.create().storage(File(dir, "s")).workspaceRoot(File(dir, "ws"))
            .storageDriver(JdbcLogStorage.Factory { table, _ -> if (failing && table == "logs") throw IOException("database or disk is full (injected)") })
            .model(TextModel).build()
    }

    private object TextModel : ModelClient {
        override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            emit(ModelEvent.TextDelta("ok"))
            emit(ModelEvent.Completed)
        }
    }
}
