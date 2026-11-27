package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.LogFixture.Companion.THREAD
import cc.noharry.agent.runtime.log.store.LogSchema
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The log store's write path (`docs/design/log-as-source-detail.md` 1.3 to 1.9) on one driver: records, group commit,
 * failures, listeners, eviction, blobs, deletion. No assertion depends on timing: what must happen together is held
 * together with the commit hook.
 */
internal abstract class LogStoreTest {
    abstract val driver: StoreDriver

    private val fixtures = ArrayList<LogFixture>()

    protected fun fixture(settings: LogSettings = LogFixture.QUICK, repair: Repair = Repair.STUB, projections: () -> List<Projection<*>> = { emptyList() }): LogFixture =
        LogFixture(driver, settings, repair, projections).also { fixtures += it }

    @After
    fun closeFixtures() = fixtures.forEach { it.close() }

    @Test
    fun aCreatedThreadIsCommittedWithItsRowAndRecordZero() {
        val fixture = fixture()
        val log = fixture.create(data = obj("id" to THREAD, "origin" to "USER"))

        assertEquals(LogState.Open, log.state)
        assertEquals(0L, log.lastSeq)
        assertEquals(0L, log.durableSeq)
        assertEquals(listOf(THREAD), fixture.logs.threads())
        fixture.raw().use { raw ->
            assertEquals(listOf(0L, log.logId), raw.logIds())
            assertEquals(1L, raw.recordCount(log.logId))
        }
        assertEquals(obj("id" to THREAD, "origin" to "USER"), log.all().single().data)
        if (driver.onDisk) assertTrue(File(fixture.root, ThreadLogs.WRITER_LOCK).exists())
    }

    @Test
    fun recordsReadBackFromTheDatabaseEqualTheRecordsAppended() {
        val fixture = fixture()
        val log = fixture.create()
        val span = SpanRef("9f2c", "req-42")
        val appended = listOf(
            log.append(RecordType.RUN_STARTED, obj("kind" to "MODEL", "attempt" to 1), span),
            log.append(RecordType.TOOL_CALL, obj("callId" to "c1", "name" to "read", "arguments" to "{\"path\":\"a\"}"), span),
            log.append(RecordType.TOOL_RESULT, obj("callId" to "c1", "content" to "line\nwith \"quotes\" and 中文 😀"), span, listOf(2)),
            log.append(RecordType.FACT, obj("ns" to "plans", "kind" to "fired", "body" to obj("price" to json(JsonPrimitive(1.50)))), span),
            log.append(RecordType.RUN_FINISHED, obj("status" to "COMPLETED"), span),
        )
        log.flushNow()

        assertEquals(appended, log.all(from = 1))
        val reopened = fixture.reopen().open(THREAD)!!
        assertNotSame(log, reopened)
        assertEquals(appended, reopened.all(from = 1))
        assertEquals(5L, reopened.lastSeq)
        assertTrue("fact carries ign", appended[3].ignorable)
        assertNull(reopened.openSpan)
    }

    @Test
    fun aRowIsAPureFunctionOfItsRecordAndKeepsNumberLiterals() {
        val fixture = fixture()
        val log = fixture.create()
        val body = Json.parseToJsonElement("""{"a":1.50,"b":1e3,"c":-0,"d":12345678901234567890}""")
        val record = log.append(RecordType.FACT, obj("ns" to "x", "kind" to "y", "body" to body), cause = listOf(0))
        log.flushNow()

        val row = LogCodec.row(log.logId, record)
        assertEquals("""{"ns":"x","kind":"y","body":{"a":1.50,"b":1e3,"c":-0,"d":12345678901234567890}}""", row.data)
        assertEquals("[0]", row.cause)
        assertTrue(row.ign)
        val reopened = fixture.reopen().open(THREAD)!!
        assertEquals(record, reopened.all(from = 1).single())
        assertEquals(row, LogCodec.row(log.logId, reopened.all(from = 1).single()))
    }

    @Test
    fun creatingAThreadTwiceReturnsTheExistingOneAndAnotherStoreReadsIt() {
        val fixture = fixture()
        val first = fixture.create()
        first.appendMessages(2)

        assertSame(first, fixture.create(data = obj("id" to "other")))
        assertEquals(2L, first.lastSeq)
        val other = fixture.store()
        val reader = other.create(THREAD, obj("id" to "again"))
        assertEquals(ReadOnlyReason.LOCKED, reader.readOnlyReason)
        assertEquals(obj("id" to THREAD), reader.all().first().data)
        assertEquals(LogErrorCodes.LOG_LOCKED, assertThrows(LogFailedException::class.java) { other.create("new-thread", obj()) }.code)
        assertNull(fixture.logs.open("missing-thread"))
    }

    @Test
    fun concurrentAppendersOnManyLogsAreCommittedInOrder() {
        val fixture = fixture()
        val threads = (1..4).map { "thread-$it" }
        val logs = threads.map { fixture.create(it) }
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val work = (0 until 8).map { worker ->
            pool.submit {
                start.await()
                val log = logs[worker % logs.size]
                repeat(60) { round ->
                    val record = log.append(RecordType.MESSAGE, obj("worker" to worker, "round" to round))
                    if (round % 5 == 0) {
                        log.flushNow(record.seq)
                        assertTrue(log.durableSeq >= record.seq)
                    }
                }
            }
        }
        start.countDown()
        work.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        logs.forEach { it.flushNow() }
        val inMemory = logs.map { it.all() }

        val reopened = fixture.reopen()
        for ((index, id) in threads.withIndex()) {
            val records = reopened.open(id)!!.all()
            assertEquals((0L..120L).toList(), records.map { it.seq })
            assertEquals(inMemory[index], records)
            records.drop(1).groupBy { it.data["worker"].toString() }.values.forEach { rows ->
                assertEquals((0 until 60).map { "$it" }, rows.map { it.data["round"].toString() })
            }
        }
    }

    @Test
    fun flushesQueuedWhileACommitRunsShareTheNextOne() {
        val fixture = fixture(LogFixture.QUICK.copy(lingerMillis = 60_000))
        val logs = (1..4).map { fixture.create("thread-$it") }
        val held = AtomicBoolean(true)
        val inFirst = CountDownLatch(1)
        fixture.faults.hook = { table, _ ->
            if (table == "records" && held.get()) {
                inFirst.countDown()
                check(eventually { fixture.logs.writer.waiting.get() >= 4 }) { "the flushes did not queue" }
                held.set(false)
            }
        }
        val before = fixture.logs.writer.commits
        val pool = Executors.newFixedThreadPool(4)
        val first = pool.submit { logs[0].append(RecordType.MESSAGE, obj("n" to 0)); logs[0].flushNow() }
        assertTrue(inFirst.await(10, TimeUnit.SECONDS))
        val others = logs.drop(1).map { log -> pool.submit { log.append(RecordType.MESSAGE, obj("n" to 1)); log.flushNow() } }
        (listOf(first) + others).forEach { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals("the held commit, then one for the three that queued", 2L, fixture.logs.writer.commits - before)
        logs.forEach { assertEquals(1L, it.durableSeq) }
    }

    @Test
    fun recordsAreCommittedWithinTheLingerWindowWithoutAFlush() {
        val fixture = fixture()
        val log = fixture.create()
        val record = log.append(RecordType.MESSAGE, obj("m" to obj("role" to "user")))

        assertTrue(eventually { log.durableSeq == record.seq })
        fixture.raw().use { assertEquals(2L, it.recordCount(log.logId)) }
    }

    @Test
    fun anErrorInACommitFailsItsWaitersAndLeavesNothing() {
        val fixture = fixture(LogFixture.QUICK.copy(lingerMillis = 60_000))
        val log = fixture.create()
        log.appendMessages(1)
        val armed = AtomicBoolean(true)
        fixture.faults.hook = { table, written -> if (table == "records" && written >= 1 && armed.getAndSet(false)) throw OutOfMemoryError("probe") }
        log.append(RecordType.MESSAGE, obj("n" to 2))
        val lost = log.append(RecordType.MESSAGE, obj("n" to 3))

        val failure = assertThrows(LogFailedException::class.java) { log.flushNow(lost.seq) }
        assertEquals(LogErrorCodes.STORAGE_FAILED, failure.code)
        assertTrue(failure.cause is OutOfMemoryError)
        assertTrue(log.state is LogState.Failed)
        fixture.raw().use { assertEquals("nothing of the batch", 2L, it.recordCount(log.logId)) }

        val again = log.append(RecordType.MESSAGE, obj("n" to "again"))
        assertEquals("the lost seqs are given out again", 2L, again.seq)
        log.flushNow()
        assertEquals(LogState.Open, log.state)
        val records = fixture.reopen().open(THREAD)!!.all()
        assertEquals((0L..2L).toList(), records.map { it.seq })
        assertEquals(obj("n" to "again"), records.last().data)
    }

    @Test
    fun theWriterRestartsAfterAnError() {
        val fixture = fixture()
        val failing = fixture.create("failing")
        val other = fixture.create("other")
        val armed = AtomicBoolean(true)
        fixture.faults.hook = { table, _ -> if (table == "records" && armed.getAndSet(false)) throw StackOverflowError("probe") }
        failing.append(RecordType.MESSAGE, obj("n" to 1))
        assertThrows(LogFailedException::class.java) { failing.flushNow() }

        val record = other.append(RecordType.MESSAGE, obj("n" to 1))
        other.flushNow()
        assertEquals(record.seq, other.durableSeq)
        assertEquals(1L, failing.append(RecordType.MESSAGE, obj("n" to 2)).seq)
        failing.flushNow()
        assertEquals(LogState.Open, failing.state)
    }

    @Test
    fun aFailedCommitThenReloadHasNoGap() {
        val fixture = fixture(LogFixture.QUICK.copy(lingerMillis = 60_000))
        val a = fixture.create("a")
        val b = fixture.create("b")
        val untouched = fixture.create("untouched")
        a.appendMessages(2)
        fixture.faults.hook = { table, _ -> if (table == "records") throw IllegalStateException("disk full") }
        a.append(RecordType.MESSAGE, obj("a" to 3))
        b.append(RecordType.MESSAGE, obj("b" to 1))
        assertThrows(LogFailedException::class.java) { a.flushNow() }
        assertThrows(LogFailedException::class.java) { b.flushNow() }
        fixture.faults.hook = { _, _ -> }

        assertTrue(a.state is LogState.Failed)
        assertTrue(b.state is LogState.Failed)
        assertEquals(LogState.Open, untouched.state)
        assertEquals(3L, a.append(RecordType.MESSAGE, obj("a" to "3 again")).seq)
        assertEquals(1L, b.append(RecordType.MESSAGE, obj("b" to "1 again")).seq)
        a.flushNow()
        b.flushNow()
        val reopened = fixture.reopen()
        assertEquals((0L..3L).toList(), reopened.open("a")!!.all().map { it.seq })
        assertEquals((0L..1L).toList(), reopened.open("b")!!.all().map { it.seq })
    }

    @Test
    fun listenersRunOnTheDeliveryThreadInSeqOrderAcrossLogs() {
        val fixture = fixture()
        val a = fixture.create("a")
        val b = fixture.create("b")
        val seen = Collections.synchronizedList(ArrayList<Long>())
        val threads = Collections.synchronizedSet(HashSet<Thread>())
        b.subscribe { record -> if (record.data["from"] != null) a.append(RecordType.MESSAGE, obj("via" to "b")) }
        a.subscribe { record -> if (record.seq == 1L) b.append(RecordType.MESSAGE, obj("from" to "a")) }
        a.subscribe { record ->
            seen += record.seq
            threads += Thread.currentThread()
            if (record.seq == 2L) a.append(RecordType.MESSAGE, obj("own" to true))
        }
        a.append(RecordType.MESSAGE, obj("n" to 1))

        assertTrue(eventually { seen.size == 3 })
        fixture.logs.delivery.awaitIdle()
        assertEquals(listOf(1L, 2L, 3L), seen.toList())
        assertFalse(Thread.currentThread() in threads)
    }

    @Test
    fun aListenerMayWaitForAnotherThreadsAppend() {
        val fixture = fixture()
        val a = fixture.create("a")
        val b = fixture.create("b")
        val appended = CountDownLatch(1)
        val waited = AtomicBoolean(false)
        a.subscribe { waited.set(appended.await(10, TimeUnit.SECONDS)) }
        a.append(RecordType.MESSAGE, obj("n" to 1))
        val other = Thread {
            b.append(RecordType.MESSAGE, obj("n" to 1))
            b.flushNow()
            appended.countDown()
        }.apply { start() }
        other.join(10_000)

        assertFalse(other.isAlive)
        assertTrue(eventually { waited.get() })
    }

    @Test
    fun aListenerThatThrowsStaysSubscribed() {
        val fixture = fixture()
        val log = fixture.create()
        val seen = AtomicInteger()
        log.subscribe {
            seen.incrementAndGet()
            error("listener failure")
        }
        repeat(3) { log.append(RecordType.MESSAGE, obj("n" to it)) }

        assertTrue(eventually { seen.get() == 3 })
    }

    @Test
    fun aFlushDuringEvictionNeverFails() {
        val fixture = fixture()
        val log = fixture.create()
        val stop = AtomicBoolean(false)
        val evictions = AtomicInteger()
        val evictor = Thread {
            while (!stop.get()) if (log.evictIfIdle(System.nanoTime(), 0)) evictions.incrementAndGet()
        }.apply { start() }
        var evictedSoFar = 0
        try {
            repeat(300) { n ->
                val record = log.append(RecordType.MESSAGE, obj("n" to n))
                log.flushNow(record.seq)
                runBlocking { log.flush(record.seq) }
                // A store without projections commits a sync token while it evicts (K1), and the next append nearly
                // always lands in that window and calls the eviction off. Every 50 records the loop lets one eviction
                // finish, so the flushes keep running across evictions and reloads rather than only beside attempts.
                if (n % 50 == 49) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (evictions.get() == evictedSoFar && System.nanoTime() < deadline) Thread.sleep(1)
                    evictedSoFar = evictions.get()
                }
            }
        } finally {
            stop.set(true)
            evictor.join(10_000)
        }

        assertTrue("evicted at least once: ${evictions.get()}", evictions.get() > 0)
        assertEquals(LogState.Open, log.state)
        assertEquals((0L..300L).toList(), fixture.reopen().open(THREAD)!!.all().map { it.seq })
    }

    @Test
    fun anIdleLogIsEvictedAndItsHandleLoadsItAgain() {
        val fixture = fixture()
        val busy = fixture.create("busy")
        busy.append(RecordType.RUN_STARTED, obj(), SpanRef("open"))
        busy.flushNow()
        val watched = fixture.create("watched")
        val subscription = watched.subscribe { }
        val idle = fixture.create("idle")
        idle.appendMessages(2)

        val now = System.nanoTime() + TimeUnit.HOURS.toNanos(1)
        assertTrue(idle.evictIfIdle(now, 0))
        assertFalse(busy.evictIfIdle(now, 0))
        assertFalse(watched.evictIfIdle(now, 0))
        assertNull(idle.loaded)
        assertEquals(LogState.Open, idle.state)
        assertEquals(3L, idle.append(RecordType.MESSAGE, obj("after" to true)).seq)
        subscription.close()
        assertTrue(watched.evictIfIdle(now, 0))
    }

    @Test
    fun aBlobIsVerifiedOncePerProcess() {
        val fixture = fixture()
        val log = fixture.create()
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        val sha = log.putBlob(bytes, "application/octet-stream")
        assertTrue(log.readBlob(sha)!!.contentEquals(bytes))
        log.append(RecordType.TOOL_RESULT, obj("blob" to sha))
        log.flushNow()

        val reopened = fixture.reopen().open(THREAD)!!
        assertEquals(0, fixture.logs.blobChecks.get())
        assertTrue(reopened.readBlob(sha)!!.contentEquals(bytes))
        assertTrue(reopened.readBlob(sha)!!.contentEquals(bytes))
        assertEquals(1, fixture.logs.blobChecks.get())
        assertNull("another log does not hold it", fixture.logs.create("other", obj()).readBlob(sha))
    }

    @Test
    fun aCorruptBlobIsMissing() {
        val fixture = fixture()
        val log = fixture.create()
        val sha = log.putBlob("picture bytes".toByteArray(), "image/png")
        log.append(RecordType.TOOL_RESULT, obj("blob" to sha))
        log.flushNow()
        fixture.logs.close()
        fixture.raw().use { it.damageBlob(sha) }

        val reopened = fixture.reopen().open(THREAD)!!
        assertNull(reopened.readBlob(sha))
    }

    @Test
    fun recordsStreamInPages() {
        val count = 50_000
        val folded = AtomicInteger()
        val fixture = fixture(projections = { listOf(SeqsProjection(id = "count") { folded.incrementAndGet() }) })
        val log = fixture.create()
        repeat(count) { log.append(RecordType.MESSAGE, obj("n" to it)) }
        log.flushNow()
        fixture.logs.close()
        folded.set(0)
        val ahead = AtomicInteger()
        val counting = CountingFactory(fixture.factory)
        fixture.registered = { listOf(SeqsProjection(id = "fresh") { ahead.set(maxOf(ahead.get(), counting.rowsRead.get() - folded.incrementAndGet())) }) }
        val store = fixture.store(factory = counting)
        val reopened = store.open(THREAD)!!

        assertEquals(count.toLong(), reopened.lastSeq)
        assertTrue("the load folds a row as it reads it: ${ahead.get()} ahead", ahead.get() <= 1)
        assertTrue("the tail holds no span: ${reopened.loaded!!.tail.size}", reopened.loaded!!.tail.isEmpty())
        var seen = 0L
        reopened.records(from = 0).use { cursor -> while (cursor.next() != null) seen++ }
        assertEquals(count + 1L, seen)
        assertEquals("every row was read once by the load", count + 1, folded.get())
    }

    @Test
    fun aLateProjectionIsFoldedIntoLoadedLogs() {
        val fixture = fixture()
        val log = fixture.create()
        log.appendToyTurns(4)
        val host = fixture.logs.host()
        host.append(RecordType.FACT, obj("ns" to "toy", "kind" to "k", "body" to obj()))
        val toy = ToyProjection()

        fixture.logs.register(toy, threads = true, hostStream = true)
        assertEquals(log.scratch(toy), log.encoded(toy))
        assertEquals(host.scratch(toy), host.encoded(toy))
        log.appendToyTurns(1, first = 5)
        ProjectionTestHarness.check(log, toy)
        assertThrows(IllegalArgumentException::class.java) { fixture.logs.register(ToyProjection(version = 2)) }
    }

    @Test
    fun aThreadHasAtMostOneOpenSpanAndItSurvivesAReopen() {
        val fixture = fixture()
        val log = fixture.create()
        val first = SpanRef("span-1", "turn-1")
        log.append(RecordType.RUN_STARTED, obj("kind" to "MODEL"), first)
        assertThrows(IllegalStateException::class.java) { log.append(RecordType.RUN_STARTED, obj(), SpanRef("span-2")) }
        log.flushNow()

        val reopened = fixture.reopen().open(THREAD)!!
        assertEquals(first, reopened.openSpan)
        reopened.append(RecordType.RUN_FINISHED, obj("status" to "INTERRUPTED"), first)
        assertNull(reopened.openSpan)
        assertThrows(IllegalArgumentException::class.java) { reopened.append(RecordType.THREAD_CREATED, obj()) }
        assertThrows(IllegalArgumentException::class.java) { reopened.append(RecordType.MESSAGE, obj(), cause = listOf(99)) }
        assertThrows(IllegalArgumentException::class.java) { fixture.logs.host().append(RecordType.MESSAGE, obj(), SpanRef("s")) }
    }

    @Test
    fun recordsBeforeThePreviousSpanAreReadBackFromTheDatabase() {
        val fixture = fixture()
        val log = fixture.create()
        val appended = ArrayList<LogRecord>()
        for (n in 1..4) {
            val span = SpanRef("span-$n", "turn-$n")
            appended += log.append(RecordType.RUN_STARTED, obj("kind" to "MODEL"), span)
            appended += log.appendMessages(3, span)
            appended += log.append(RecordType.RUN_FINISHED, obj("status" to "COMPLETED"), span)
            log.flushNow()
        }
        appended += log.append(RecordType.RUN_STARTED, obj("kind" to "MODEL"), SpanRef("span-5"))

        assertTrue("memory keeps two spans: ${log.loaded!!.tail.size}", log.loaded!!.tail.size <= 11)
        assertEquals(appended, log.all(from = 1))
        assertEquals(appended.subList(5, 8), log.records(from = 6, to = 8).toList())
    }

    @Test
    fun deletingAThreadFreesItsIdAtOnceAndPurgesItsRows() {
        val fixture = fixture(LogFixture.QUICK.copy(purgeRows = 7))
        val log = fixture.create()
        val sha = log.putBlob("only here".toByteArray(), "text/plain")
        log.append(RecordType.TOOL_RESULT, obj("blob" to sha))
        log.appendMessages(30)
        val shared = fixture.create("keeps-its-blob")
        assertEquals(sha, shared.putBlob("only here".toByteArray(), "text/plain"))
        shared.appendMessages(1)

        assertTrue(fixture.logs.delete(THREAD))
        assertEquals(LogState.Deleted, log.state)
        assertNull(fixture.logs.open(THREAD))
        assertFalse(fixture.logs.delete(THREAD))
        val again = fixture.create()
        assertNotEquals(log.logId, again.logId)
        assertTrue(eventually { fixture.raw().use { it.logIds() } == listOf(0L, shared.logId, again.logId) })
        fixture.raw().use { assertEquals(0L, it.recordCount(log.logId)) }
        assertTrue(fixture.reopen().open("keeps-its-blob")!!.readBlob(sha)!!.contentEquals("only here".toByteArray()))
        assertEquals(LogErrorCodes.STORAGE_FAILED, assertThrows(LogFailedException::class.java) { log.append(RecordType.MESSAGE, obj()) }.code)
    }

    @Test
    fun aSecondStoreOnTheRootReadsAndTakesOverOnceTheLockIsFree() {
        val fixture = fixture()
        val writer = fixture.create()
        val records = writer.appendMessages(2)
        val other = fixture.store()

        val reader = other.open(THREAD)!!
        assertEquals(ReadOnlyReason.LOCKED, reader.readOnlyReason)
        assertEquals(records, reader.all(from = 1))
        assertEquals(LogErrorCodes.LOG_LOCKED, assertThrows(LogFailedException::class.java) { reader.append(RecordType.MESSAGE, obj()) }.code)
        writer.appendMessages(1)
        assertEquals("a read-only log catches up on use", 3L, reader.all().last().seq)

        fixture.logs.close()
        assertEquals(LogState.Closed, writer.state)
        assertEquals(4L, reader.append(RecordType.MESSAGE, obj("by" to "taker")).seq)
        assertEquals(LogState.Open, reader.state)
        reader.flushNow()
    }

    @Test
    fun flushReturnsAtOnceForWhatIsCommittedAndRefusesWhatWasNeverAppended() {
        val fixture = fixture()
        val log = fixture.create()
        runBlocking { log.flush(0) }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { log.flush(5) } }
        val data: JsonObject = obj("k" to "v")
        assertEquals(data, log.append(RecordType.MESSAGE, data).data)
    }

    @Test
    fun longStringsBecomeBlobsAndRecordsOverTheLimitsAreRefused() {
        val fixture = fixture()
        val log = fixture.create()
        val long = log.append(RecordType.TOOL_RESULT, obj("content" to "x".repeat(40_000)))
        assertEquals(setOf(LongStrings.BLOB_KEY, LongStrings.BLOB_BYTES_KEY), (long.data["content"] as JsonObject).keys)
        val many = log.append(RecordType.FACT, obj("ns" to "x", "kind" to "y", "body" to obj(*(1..200).map { "k$it" to "v".repeat(2_000) }.toTypedArray())))
        assertTrue("shrunk to 256 KiB: ${many.data.toString().length}", many.data.toString().length <= 256 * 1024)
        val small = (1..60_000).map { "s$it" to "short-$it" }.toTypedArray()
        val refused = assertThrows(LogFailedException::class.java) { log.append(RecordType.FACT, obj("ns" to "x", "kind" to "y", "body" to obj(*small))) }
        assertEquals(LogErrorCodes.STORAGE_FAILED, refused.code)
        assertTrue(refused.message!!, refused.message!!.contains("bytes"))
        assertThrows(IllegalArgumentException::class.java) { log.putBlob(ByteArray(16 * 1024 * 1024 + 1), "image/png") }
        log.flushNow()
        val reopened = fixture.reopen().open(THREAD)!!
        assertEquals(listOf(long, many), reopened.all(from = 1))
        assertEquals("x".repeat(40_000), reopened.readBlob((long.data["content"] as JsonObject)[LongStrings.BLOB_KEY]!!.toString().trim('"'))!!.decodeToString())
    }

    @Test
    fun projectionsSeeEveryRecordLiveAndOnReopenAndAFailingOneMakesTheLogCorrupt() {
        val folded = Collections.synchronizedList(ArrayList<Long>())
        var failAt = -1L
        val fixture = fixture(projections = { listOf(SeqsProjection { seq -> check(seq != failAt); folded += seq }) })
        val log = fixture.create()
        log.appendMessages(3)
        assertEquals(listOf(0L, 1L, 2L, 3L), folded.toList())

        folded.clear()
        val reopened = fixture.reopen().open(THREAD)!!
        assertTrue("from the snapshot at close: $folded", folded.isEmpty())
        failAt = 4
        val failure = assertThrows(LogFailedException::class.java) { reopened.append(RecordType.MESSAGE, obj()) }
        assertEquals(LogErrorCodes.LOG_CORRUPT, failure.code)
        assertEquals(ReadOnlyReason.CORRUPT, reopened.readOnlyReason)
        assertEquals(3L, reopened.lastSeq)
    }

    @Test
    fun theSchemaKeepsEachLogsRecordsInOneKeyRange() {
        assertEquals(1L shl 40, LogSchema.recordId(1, 0))
        assertEquals(LogSchema.recordId(3, 7), (3L shl 40) or 7)
        assertEquals(3L, LogSchema.logOf(LogSchema.recordId(3, 7)))
        assertEquals(7L, LogSchema.seqOf(LogSchema.recordId(3, 7)))
        val parts = LogSchema.parts(ByteArray(LogSchema.PART_BYTES * 2))
        assertEquals(listOf(LogSchema.PART_BYTES, LogSchema.PART_BYTES, 0), parts.map { it.size })
        assertEquals(LogSchema.PART_BYTES * 2, LogSchema.join(parts.mapIndexed { i, p -> i to p })!!.size)
        assertNull(LogSchema.join(parts.dropLast(1).mapIndexed { i, p -> i to p }))
    }
}
