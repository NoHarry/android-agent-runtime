package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.LogFixture.Companion.THREAD
import cc.noharry.agent.runtime.log.store.IndexRow
import cc.noharry.agent.runtime.log.store.RecordRow
import cc.noharry.agent.runtime.log.store.StorageMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The failure paths the review of the store (`docs/design/log-as-source-detail.md` 1.7, 1.9, 5.6) found, each from its
 * probe, and the store's calls for the next units (an import, a child thread, shared stores, async forms), on one
 * driver.
 */
internal abstract class StoreFailureTest {
    abstract val driver: StoreDriver

    private val fixtures = ArrayList<LogFixture>()

    protected fun fixture(settings: LogSettings = LogFixture.QUICK, projections: () -> List<Projection<*>> = { emptyList() }): LogFixture =
        LogFixture(driver, settings, registered = projections).also { fixtures += it }

    @After
    fun closeFixtures() = fixtures.forEach { runCatching { it.close() } }

    /** A projection that waits in its fold for records marked `block` while [armed], so a test can hold an append. */
    private class Blocker : Projection<Int> {
        val armed = AtomicBoolean(false)
        val inApply = CountDownLatch(1)
        val gate = CountDownLatch(1)
        override val id = "blocker"
        override val version = 1

        override fun initial() = 0

        override fun apply(state: Int, record: LogRecord, ctx: FoldContext): Int {
            if (armed.get() && record.data["block"] != null) {
                inApply.countDown()
                gate.await(10, TimeUnit.SECONDS)
            }
            return state + 1
        }

        override fun encode(state: Int): JsonElement = JsonPrimitive(state)

        override fun decode(json: JsonElement): Int = json.jsonPrimitive.int
    }

    @Test
    fun aLateAppendOfAFailedLogNeverFailsAnotherLog() {
        val blocker = Blocker()
        val fixture = fixture(LogFixture.QUICK.copy(lingerMillis = 60_000)) { listOf(blocker) }
        val a = fixture.create("a")
        val b = fixture.create("b")
        a.appendMessages(1)
        val failNext = AtomicBoolean(true)
        fixture.faults.hook = { table, _ -> if (table == "records" && failNext.getAndSet(false)) throw IllegalStateException("disk full") }
        val doomed = a.append(RecordType.MESSAGE, obj("n" to 2))
        blocker.armed.set(true)
        val late = AtomicReference<Result<LogRecord>>()
        val appender = Thread { late.set(runCatching { a.append(RecordType.MESSAGE, obj("block" to true)) }) }.apply { start() }
        assertTrue(blocker.inApply.await(10, TimeUnit.SECONDS))
        assertThrows(LogFailedException::class.java) { a.flushNow(doomed.seq) }
        blocker.gate.countDown()
        appender.join(10_000)
        blocker.armed.set(false)

        b.append(RecordType.MESSAGE, obj("innocent" to true))
        b.flushNow()
        assertEquals(1L, b.durableSeq)
        assertEquals("a loads again from what was committed", 2L, a.append(RecordType.MESSAGE, obj("n" to "again")).seq)
        a.flushNow()
    }

    @Test
    fun aRecordNamingABlobLostWithAFailedCommitIsRefused() {
        val fixture = fixture(LogFixture.QUICK.copy(lingerMillis = 60_000))
        val log = fixture.create()
        val bytes = "picture bytes".toByteArray()
        val sha = log.putBlob(bytes, "image/png")
        val failNext = AtomicBoolean(true)
        fixture.faults.hook = { table, _ -> if (table == "blob_objects" && failNext.getAndSet(false)) throw IllegalStateException("disk full") }
        val other = log.append(RecordType.MESSAGE, obj("by" to "another caller"))
        assertThrows(LogFailedException::class.java) { log.flushNow(other.seq) }

        val refused = assertThrows(LogFailedException::class.java) { log.append(RecordType.TOOL_RESULT, obj("blob" to sha)) }
        assertTrue(refused.message!!, refused.message!!.contains(sha))
        assertEquals(sha, log.putBlob(bytes, "image/png"))
        log.append(RecordType.TOOL_RESULT, obj("blob" to sha))
        log.flushNow()
        fixture.registered = { listOf(ToyProjection()) }
        val reopened = fixture.reopen().open(THREAD)!!
        assertEquals(LogState.Open, reopened.state)
        assertTrue(reopened.readBlob(sha)!!.contentEquals(bytes))
    }

    @Test
    fun aPurgeThatKeepsFailingIsPutOff() {
        val fixture = fixture()
        fixture.logs.close()
        val flaky = FlakyFactory(fixture.factory)
        val logs = fixture.store(factory = flaky)
        val doomed = logs.create("doomed", obj("id" to "doomed"))
        doomed.appendMessages(5)
        flaky.failPurge = true
        assertTrue(logs.delete("doomed"))
        Thread.sleep(500)
        val tries = flaky.purges.get()
        assertTrue("a purge failing with a full disk was tried $tries times in 0.5 s", tries in 1..3)
        flaky.failPurge = false
        assertTrue("the purge runs again once it is due", eventually(15_000) { logs.storage().logs().none { it.log == doomed.logId } })
    }

    @Test
    fun aLiveLogIsNeverPurged() {
        val fixture = fixture()
        val log = fixture.create()
        log.appendMessages(1)
        assertThrows(IllegalStateException::class.java) { fixture.logs.storage().purge(log.logId, 10) }
        assertEquals(2, log.all().size)
    }

    @Test
    fun aThreadOpenedWhileItIsDeletedIsNeverHandedOut() {
        val fixture = fixture()
        val original = fixture.create("x")
        original.appendMessages(2)
        val inMark = CountDownLatch(1)
        val release = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        fixture.faults.hook = { table, _ ->
            if (table == "logs" && armed.getAndSet(false)) {
                inMark.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        val deleter = Thread { fixture.logs.delete("x") }.apply { start() }
        assertTrue(inMark.await(10, TimeUnit.SECONDS))
        assertNull("a thread being deleted opens as missing", fixture.logs.open("x"))
        assertFalse("nor is it listed", "x" in fixture.logs.threads())
        val created = AtomicReference<ThreadLog>()
        val creator = Thread { created.set(fixture.logs.create("x", obj("id" to "x again"))) }.apply { start() }
        release.countDown()
        deleter.join(10_000)
        creator.join(10_000)

        assertNotEquals("create after the deletion makes a new log", original.logId, created.get().logId)
        assertEquals(LogState.Deleted, original.state)
        assertThrows(LogFailedException::class.java) { original.append(RecordType.MESSAGE, obj("lost" to true)) }
        assertSame(created.get(), fixture.logs.open("x"))
        assertEquals(0L, created.get().lastSeq)
    }

    @Test
    fun aDeletionThatCannotCommitInTimeFailsInsteadOfWaitingForEver() {
        val fixture = fixture(LogFixture.QUICK.copy(deleteWaitMillis = 200))
        fixture.create("x").appendMessages(1)
        val release = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        fixture.faults.hook = { table, _ -> if (table == "logs" && armed.getAndSet(false)) release.await(10, TimeUnit.SECONDS) }
        assertEquals(LogErrorCodes.STORAGE_FAILED, assertThrows(LogFailedException::class.java) { fixture.logs.delete("x") }.code)
        release.countDown()
        assertTrue(eventually { fixture.logs.storage().logs().none { it.thread == "x" } })
    }

    @Test
    fun appendsAfterAFlushStillLingerTogether() {
        val fixture = fixture(LogFixture.QUICK.copy(lingerMillis = 60_000))
        val log = fixture.create()
        var split = 0
        repeat(200) { n ->
            log.appendMessages(1)
            val before = fixture.logs.writer.commits
            log.append(RecordType.MESSAGE, obj("n" to "$n-a"))
            log.append(RecordType.MESSAGE, obj("n" to "$n-b"))
            log.flushNow()
            if (fixture.logs.writer.commits - before > 1) split++
        }
        assertEquals("pairs appended after a flush and committed in two transactions", 0, split)
    }

    @Test
    fun aChildThreadAndItsParentsRecordCommitTogetherOrNotAtAll() {
        val fixture = fixture()
        val parent = fixture.create("parent")
        val made = fixture.logs.createChild("child", obj("id" to "child"), parent, RecordType.SUBAGENT_SPAWNED, obj("child" to "child"))
        assertEquals(0L, made.child.durableSeq)
        assertEquals(made.parentRecord.seq, parent.durableSeq)

        val failNext = AtomicBoolean(true)
        fixture.faults.hook = { table, _ -> if (table == "records" && failNext.getAndSet(false)) throw IllegalStateException("disk full") }
        assertThrows(LogFailedException::class.java) {
            fixture.logs.createChild("second", obj("id" to "second"), parent, RecordType.SUBAGENT_SPAWNED, obj("child" to "second"))
        }
        val reopened = fixture.reopen()
        assertNull(reopened.open("second"))
        assertEquals(listOf(0L, 1L), reopened.open("parent")!!.all().map { it.seq })
        assertEquals(0L, reopened.open("child")!!.lastSeq)
    }

    @Test
    fun aStoreSharedByTwoRuntimesClosesWithTheLastLease() {
        val fixture = fixture()
        val root = File(fixture.root, "shared")
        val first = ThreadLogs.forRoot(root, fixture.factory)
        val second = ThreadLogs.forRoot(root, fixture.factory)
        assertSame(first.logs, second.logs)
        val log = first.logs.create("t", obj("id" to "t"))
        first.close()
        assertEquals(1L, log.append(RecordType.MESSAGE, obj("still" to "open")).seq)
        log.flushNow()
        second.close()
        assertEquals(LogState.Closed, log.state)
        val third = ThreadLogs.forRoot(root, fixture.factory)
        try {
            assertEquals(1L, third.logs.open("t")!!.lastSeq)
        } finally {
            third.close()
        }
    }

    @Test
    fun aSecondCloseOfOneLeaseLeavesTheOtherRuntimesStoreOpen() {
        val fixture = fixture()
        val root = File(fixture.root, "shared")
        val first = ThreadLogs.forRoot(root, fixture.factory)
        val second = ThreadLogs.forRoot(root, fixture.factory)
        val log = second.logs.create("t", obj("id" to "t"))
        first.close()
        first.close()
        assertEquals(1L, log.append(RecordType.MESSAGE, obj("by" to "second")).seq)
        log.flushNow()
        second.close()
        second.close()
        assertEquals(LogState.Closed, log.state)
    }

    @Test
    fun forRootDuringTheLastCloseNeverHandsOutAClosedStore() {
        val fixture = fixture()
        val root = File(fixture.root, "shared")
        val first = ThreadLogs.forRoot(root, fixture.factory)
        val log = first.logs.create("t", obj("id" to "t"))
        var again: StoreLease? = null
        val made = AtomicReference<Result<ThreadLog>>()
        var creator: Thread? = null
        // The last close is held at the log's final snapshot, which waits for the log's lock.
        log.lock.lock()
        val closer = Thread { first.close() }.apply { start() }
        try {
            assertTrue(eventually(5_000) { closer.state == Thread.State.WAITING })
            val lease = ThreadLogs.forRoot(root, fixture.factory)
            again = lease
            assertNotSame(first.logs, lease.logs)
            creator = Thread { made.set(runCatching { lease.logs.create("u", obj("id" to "u")) }) }.apply { start() }
            Thread.sleep(200)
            assertNull("the new store's first use waits for the old one's close", made.get())
        } finally {
            log.lock.unlock()
        }
        closer.join(20_000)
        creator!!.join(20_000)
        try {
            assertTrue("${made.get()}", made.get()!!.isSuccess)
            assertEquals(StorageMode.WRITER, again!!.logs.mode)
            assertEquals(0L, again.logs.open("t")!!.lastSeq)
        } finally {
            again?.close()
        }
    }

    /** A projection that waits in its fold of a `thread.created` marked `slow` while [armed]. */
    private class SlowChild : Projection<Int> {
        val armed = AtomicBoolean(false)
        val inApply = CountDownLatch(1)
        val gate = CountDownLatch(1)
        override val id = "slow-child"
        override val version = 1

        override fun initial() = 0

        override fun apply(state: Int, record: LogRecord, ctx: FoldContext): Int {
            if (armed.get() && record.type == RecordType.THREAD_CREATED.wireName && record.data["slow"] != null) {
                inApply.countDown()
                gate.await(10, TimeUnit.SECONDS)
            }
            return state + 1
        }

        override fun encode(state: Int): JsonElement = JsonPrimitive(state)

        override fun decode(json: JsonElement): Int = json.jsonPrimitive.int
    }

    /** Starts making child `c1` of [parent], held in the fold of its record 0 until [SlowChild.gate] opens. */
    private fun slowChild(fixture: LogFixture, slow: SlowChild, parent: ThreadLog): Pair<Thread, AtomicReference<Result<CreatedChild>>> {
        slow.armed.set(true)
        val made = AtomicReference<Result<CreatedChild>>()
        val spawner = Thread {
            made.set(runCatching { fixture.logs.createChild("c1", obj("id" to "c1", "slow" to true), parent, RecordType.SUBAGENT_SPAWNED, obj("child" to "c1")) })
        }.apply { start() }
        assertTrue(slow.inApply.await(10, TimeUnit.SECONDS))
        return spawner to made
    }

    @Test
    fun twoChildrenSpawnedAtOnceFromOneParentBothCommit() {
        val slow = SlowChild()
        val fixture = fixture { listOf(slow) }
        val parent = fixture.create("parent")
        val (spawner, first) = slowChild(fixture, slow, parent)
        val second = runCatching { fixture.logs.createChild("c2", obj("id" to "c2"), parent, RecordType.SUBAGENT_SPAWNED, obj("child" to "c2")) }
        slow.gate.countDown()
        spawner.join(10_000)
        assertTrue("first: ${first.get()}; second: $second; parent ${parent.state}", first.get()!!.isSuccess && second.isSuccess)
        assertEquals(LogState.Open, parent.state)
        val spawned = fixture.reopen().open("parent")!!.all().drop(1).map { it.data["child"].toString() }
        assertEquals(listOf("\"c2\"", "\"c1\""), spawned)
    }

    @Test
    fun anAppendToTheParentWhileAChildIsMadeFailsNeither() {
        val slow = SlowChild()
        val fixture = fixture { listOf(slow) }
        val parent = fixture.create("parent")
        val (spawner, made) = slowChild(fixture, slow, parent)
        val fact = runCatching {
            parent.append(RecordType.FACT, obj("ns" to "plugin", "kind" to "k", "body" to obj()))
            parent.flushNow()
        }
        slow.gate.countDown()
        spawner.join(10_000)
        assertTrue("spawn: ${made.get()}; the parent's fact: $fact", made.get()!!.isSuccess && fact.isSuccess)
        assertEquals(listOf(0L, 1L, 2L), fixture.reopen().open("parent")!!.all().map { it.seq })
    }

    @Test
    fun aSlowListenerOfAReadOnlyLogHearsEveryRecordItCatchesUp() {
        val fixture = fixture()
        val writer = fixture.create()
        writer.appendMessages(1)
        val reader = fixture.store().open(THREAD)!!
        assertEquals(ReadOnlyReason.LOCKED, reader.readOnlyReason)
        val heard = java.util.Collections.synchronizedList(ArrayList<Long>())
        reader.subscribe { record ->
            Thread.sleep(50)
            heard += record.seq
        }
        repeat(5) {
            writer.appendMessages(1)
            reader.all()
        }
        assertTrue("heard: $heard", eventually(5_000) { heard.size >= 5 })
        Thread.sleep(300)
        assertEquals((2L..6L).toList(), heard.toList())
    }

    @Test
    fun aDeletionThatTimedOutIsStillPurgedOnceItsMarkCommits() {
        val fixture = fixture(LogFixture.QUICK.copy(deleteWaitMillis = 300))
        val log = fixture.create("x")
        log.appendMessages(3)
        val armed = AtomicBoolean(true)
        fixture.faults.hook = { table, _ -> if (table == "logs" && armed.getAndSet(false)) Thread.sleep(1_000) }
        assertThrows(LogFailedException::class.java) { fixture.logs.delete("x") }
        assertTrue("the log's rows are purged once its mark commits", eventually(5_000) { fixture.logs.storage().logs().none { it.log == log.logId } })
        fixture.raw().use { assertEquals(0L, it.recordCount(log.logId)) }
    }

    @Test
    fun anErrorWhileRetryingOnePartFailsTheRestInsteadOfLeavingThemWaiting() {
        val fixture = fixture(LogFixture.QUICK.copy(lingerMillis = 60_000))
        val a = fixture.create("a")
        val b = fixture.create("b")
        val writes = AtomicInteger()
        val armed = AtomicBoolean(true)
        // The batch fails on what only the database sees; retrying a's part alone then meets an Error.
        fixture.faults.hook = { table, _ ->
            if (table == "records" && armed.get()) {
                when (writes.incrementAndGet()) {
                    1 -> throw IllegalStateException("a constraint only the database sees")
                    2 -> {
                        armed.set(false)
                        throw OutOfMemoryError("while retrying a's part")
                    }
                }
            }
        }
        a.append(RecordType.MESSAGE, obj("n" to 1))
        b.append(RecordType.MESSAGE, obj("n" to 1))
        val bFlush = AtomicReference<Result<Unit>>()
        val flusher = Thread { bFlush.set(runCatching { b.flushNow() }) }.apply { start() }
        assertThrows(LogFailedException::class.java) { a.flushNow() }
        flusher.join(5_000)
        assertFalse("b's flush still waits (b ${b.state}, durable ${b.durableSeq})", flusher.isAlive)
        assertTrue("b's part was never tried: it fails with the Error", bFlush.get().exceptionOrNull() is LogFailedException)
        assertEquals("b loads again and takes appends", 1L, b.append(RecordType.MESSAGE, obj("n" to "again")).seq)
        b.flushNow()
    }

    @Test
    fun aListenerOfAReadOnlyLogHearsTheRecordsCommittedBeforeItsStoreTookOver() {
        val fixture = fixture()
        val writer = fixture.create()
        writer.appendMessages(1)
        val reader = fixture.store().open(THREAD)!!
        assertEquals(ReadOnlyReason.LOCKED, reader.readOnlyReason)
        val heard = java.util.Collections.synchronizedList(ArrayList<Long>())
        reader.subscribe { heard += it.seq }
        writer.appendMessages(2)
        // The writer goes before the reader catches up: the reader's next use takes the store over and loads again.
        fixture.logs.close()
        reader.all()
        assertEquals("the reader took over", LogState.Open, reader.state)
        assertTrue("heard: $heard", eventually(3_000) { heard.size >= 2 })
        Thread.sleep(100)
        assertEquals(listOf(2L, 3L), heard.toList())
    }

    @Test
    fun aRetriedBatchsIndexRowGoesWithItsLogsPart() {
        val fixture = fixture()
        val a = fixture.create("a")
        val b = fixture.create("b")
        fun row(log: ThreadLog) = WriteItem.Row(log, RecordRow(log.logId, 1, 0, RecordType.MESSAGE.wireName, null, null, null, false, "{}"))
        val rowA = row(a)
        val rowB = row(b)
        val indexB = WriteItem.Index(IndexRow("toy", b.logId, 1, ByteArray(0)))
        val noLog = WriteItem.Index(IndexRow("toy", 999, 1, ByteArray(0)))
        val parts = BatchCheck.parts(listOf(indexB, rowA, noLog, rowB))
        assertEquals(listOf(listOf<WriteItem>(rowA), listOf(rowB, indexB), listOf<WriteItem>(noLog)), parts)
    }

    @Test
    fun aFailureOnlyOneLogsRowsCauseFailsThatLogAlone() {
        val fixture = fixture(LogFixture.QUICK.copy(lingerMillis = 60_000))
        fixture.logs.close()
        val flaky = FlakyFactory(fixture.factory)
        val logs = fixture.store(factory = flaky)
        val bad = logs.create("bad", obj("id" to "bad"))
        val good = logs.create("good", obj("id" to "good"))
        flaky.failLog = bad.logId
        val doomed = bad.append(RecordType.MESSAGE, obj("n" to 1))
        val kept = good.append(RecordType.MESSAGE, obj("n" to 1))
        assertThrows(LogFailedException::class.java) { bad.flushNow(doomed.seq) }
        good.flushNow(kept.seq)
        assertEquals(LogState.Open, good.state)
        assertEquals(kept.seq, good.durableSeq)
        flaky.failLog = null
        assertEquals(1L, bad.append(RecordType.MESSAGE, obj("n" to "again")).seq)
        bad.flushNow()
    }

    @Test
    fun theAsyncFormsOpenCreateAndDelete() = runBlocking {
        val fixture = fixture()
        assertNotNull(fixture.logs.awaitOpen())
        val log = fixture.logs.createAsync("async", obj("id" to "async"))
        assertSame(log, fixture.logs.openAsync("async"))
        assertEquals(0L, fixture.logs.hostAsync().lastSeq)
        assertTrue(fixture.logs.deleteAsync("async"))
        assertNull(fixture.logs.openAsync("async"))
    }

    @Test
    fun aReadOnlyLogTellsItsListenersWhatItCatchesUp() {
        val fixture = fixture()
        val writer = fixture.create()
        writer.appendMessages(1)
        val reader = fixture.store().open(THREAD)!!
        assertEquals(ReadOnlyReason.LOCKED, reader.readOnlyReason)
        val heard = java.util.Collections.synchronizedList(ArrayList<Long>())
        reader.subscribe { heard += it.seq }
        writer.appendMessages(2)
        reader.all()
        assertTrue("caught up: $heard", eventually { heard.toList() == listOf(2L, 3L) })
    }

    @Test
    fun anotherRuntimesInstanceOfAProjectionSharesItsStateAndAnotherClassIsRefused() {
        val fixture = fixture()
        val first = ToyProjection()
        fixture.logs.register(first)
        val log = fixture.create()
        log.appendToyTurns(1)
        val second = ToyProjection()
        val secondHandle = fixture.logs.register(second)
        assertEquals(log.read(first) { it.records }, log.read(second) { it.records })
        val impostor = SeqsProjection(id = "toy")
        assertThrows(IllegalArgumentException::class.java) { fixture.logs.register(impostor) }

        // One runtime closing its registration twice gives back one registration: the other's still folds.
        secondHandle.close()
        secondHandle.close()
        val before = log.read(first) { it.records }
        log.appendToyTurns(1)
        assertTrue(log.read(first) { it.records } > before)
    }

    @Test
    fun aStorageErrorReachesCallersAsALogFailure() {
        val fixture = fixture()
        fixture.create("x").appendMessages(2)
        fixture.logs.close()
        val flaky = FlakyFactory(fixture.factory)
        val logs = fixture.store(factory = flaky)
        flaky.failReads = true
        val log = logs.open("x")!!
        assertEquals(ReadOnlyReason.STORAGE_FAILED, log.readOnlyReason)
        val append = assertThrows(LogFailedException::class.java) { log.append(RecordType.MESSAGE, obj("n" to 3)) }
        assertEquals(LogErrorCodes.STORAGE_FAILED, append.code)
        assertEquals(LogErrorCodes.STORAGE_FAILED, assertThrows(LogFailedException::class.java) { log.readBlob("0".repeat(64)) }.code)

        flaky.failReads = false
        log.retryAt = 0
        assertEquals("it loads again once its retry is due", 3L, log.append(RecordType.MESSAGE, obj("n" to 3)).seq)
        log.flushNow()
    }

    @Test
    fun noThreadIsCreatedInADatabaseReportedCorrupt() {
        val fixture = fixture()
        fixture.logs.corrupt = true
        assertEquals(LogErrorCodes.LOG_CORRUPT, assertThrows(LogFailedException::class.java) { fixture.create("x") }.code)
        fixture.logs.corrupt = false
        assertNull(fixture.logs.open("x"))
    }

    @Test
    fun aWaiterResumedWithoutADispatcherMayBlockOnAnotherFlush() {
        val log = fixture(LogFixture.QUICK.copy(lingerMillis = 50)).create()
        val resumedOn = AtomicReference<String>()
        val done = CountDownLatch(1)
        CoroutineScope(Dispatchers.Unconfined).launch {
            log.flush(log.append(RecordType.MESSAGE, obj("n" to 1)).seq)
            resumedOn.set(Thread.currentThread().name)
            log.flushNow(log.append(RecordType.MESSAGE, obj("n" to 2)).seq)
            done.countDown()
        }
        assertTrue("a blocking flush in a resumed waiter returns", done.await(10, TimeUnit.SECONDS))
        assertNotEquals("agent-log-writer", resumedOn.get())
    }
}
