package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.LogFixture.Companion.THREAD
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The projections of a log (`docs/design/log-as-source-detail.md` 3.1, 3.2): what a fold may read, how a load reads
 * through them, and that a snapshot never commits ahead of the records it covers.
 */
class ProjectionHostTest {
    private val toy = ToyProjection()
    private var registered: () -> List<Projection<*>> = { listOf(toy) }
    private val fixtures = ArrayList<LogFixture>()

    private fun fixture(driver: StoreDriver = MemoryDriver, settings: LogSettings = LogFixture.QUICK): LogFixture =
        LogFixture(driver, settings, registered = { registered() }).also { fixtures += it }

    @After
    fun closeFixtures() = fixtures.forEach { it.close() }

    @Test
    fun aFoldReadsBlobsAndTheRecordsOfItsOwnSpan() {
        val log = fixture().create()
        log.appendToyTurns(3)
        val long = "x".repeat(40_000)
        val span = SpanRef("long", "turn-long")
        log.append(RecordType.RUN_STARTED, obj("kind" to "MODEL"), span)
        val message = log.append(RecordType.MESSAGE, obj("text" to long), span)
        log.append(RecordType.MESSAGE, obj("ref" to message.seq), span)

        assertTrue("the store moved it to a blob", message.data["text"] is JsonObject)
        assertEquals(listOf("turn 1", "turn 2", "turn 3", long), log.read(toy) { it.texts.toList() })
        assertEquals((1..3).sumOf { "picture of turn $it".length }.toLong(), log.read(toy) { it.blobBytes })
        assertEquals("long", log.read(toy) { it.open })
        ProjectionTestHarness.check(log, toy)
    }

    @Test
    fun aReferenceOutsideTheSpanOrAMissingBlobMakesTheLogCorrupt() {
        val failures = listOf<(ThreadLog) -> Unit>(
            { log -> log.append(RecordType.MESSAGE, obj("ref" to 2), SpanRef("other")) },
            { log -> log.append(RecordType.MESSAGE, obj("ref" to 1)) },
            { log -> log.append(RecordType.TOOL_RESULT, obj("blob" to "0".repeat(64))) },
        )
        for (fail in failures) {
            val log = fixture().create()
            log.appendToyTurns(1)
            val failure = assertThrows(LogFailedException::class.java) { fail(log) }
            assertEquals(LogErrorCodes.LOG_CORRUPT, failure.code)
            assertEquals(ReadOnlyReason.CORRUPT, log.readOnlyReason)
            assertEquals(6L, log.lastSeq)
        }
    }

    @Test
    fun aRecordThatFailsToFoldOnLoadMakesTheLogCorrupt() {
        registered = { emptyList() }
        val fixture = fixture()
        val log = fixture.create()
        log.appendToyTurns(2)
        log.append(RecordType.TOOL_RESULT, obj("blob" to "0".repeat(64)))
        log.flushNow()

        registered = { listOf(toy) }
        val reopened = fixture.reopen().open(THREAD)!!
        assertEquals(ReadOnlyReason.CORRUPT, reopened.readOnlyReason)
        assertEquals(12L, reopened.lastSeq)
        fixture.raw().use { assertTrue(it.snapshots(reopened.logId).isEmpty()) }
    }

    @Test
    fun readServesRegisteredProjectionsOnly() {
        val log = fixture().create()
        log.appendToyTurns(1)

        assertEquals(7L, log.read(toy) { it.records })
        assertThrows(IllegalArgumentException::class.java) { log.read(SeqsProjection()) { it } }
        assertThrows(IllegalArgumentException::class.java) { log.read(ToyProjection(version = 2)) { it } }
        val badId = listOf(SeqsProjection(id = "No Id"))
        assertThrows(IllegalArgumentException::class.java) { ProjectionFolder(null, badId) { null } }
        assertThrows(IllegalArgumentException::class.java) { ProjectionFolder(null, listOf(toy, ToyProjection())) { null } }
    }

    @Test
    fun aSnapshotNeverCommitsAheadOfItsRecordsAndEachIsAFoldAtItsSeq() {
        for (driver in listOf(MemoryDriver, JdbcDriver)) {
            val fixture = fixture(driver, LogFixture.QUICK.copy(snapshotRecords = 8))
            fixture.logs.close()
            val ahead = Collections.synchronizedList(ArrayList<String>())
            val committed = Collections.synchronizedList(ArrayList<Pair<Long, String>>())
            val checking = CheckingFactory(fixture.factory) { storage, batch ->
                batch.snapshots.filter { it.part == 0 }.forEach { row ->
                    val inBatch = batch.rows.any { it.log == row.log && it.seq == row.seq }
                    if (!inBatch && storage.lastSeq(row.log) < row.seq) ahead += "${row.projection}@${row.seq}"
                    committed += row.seq to row.state.decodeToString()
                }
            }
            val log = fixture.store(factory = checking).create(THREAD, obj("id" to THREAD))
            concurrentWork(log)
            log.flushNow()
            val records = log.all()
            assertEquals("${driver.name}: the log leads, the snapshot follows", emptyList<String>(), ahead.toList())
            assertTrue("${driver.name}: snapshots committed: ${committed.size}", committed.size >= 3)
            committed.toList().forEach { (seq, state) ->
                val folded = ProjectionTestHarness.snapshotAt(records, seq, toy, THREAD, log::readBlob).first()
                assertEquals("${driver.name}: snapshot at $seq", folded.state.decodeToString(), state)
            }
            ProjectionTestHarness.check(log, toy, snapshots = 10)
        }
    }

    /** Toy turns on one thread and facts with flushes on three others, appending to [log] at once. */
    private fun concurrentWork(log: ThreadLog) {
        val done = AtomicBoolean(false)
        val pool = Executors.newFixedThreadPool(5)
        val start = CountDownLatch(1)
        val work = listOf(pool.submit { start.await(); for (turn in 1..30) log.appendToyTurns(1, first = turn) }) +
            (1..3).map { worker ->
                pool.submit {
                    start.await()
                    repeat(100) { n ->
                        log.append(RecordType.FACT, obj("ns" to "toy", "kind" to "w$worker", "body" to obj("n" to n)))
                        if (n % 10 == 0) log.flushNow()
                    }
                }
            }
        val reader = pool.submit { start.await(); while (!done.get()) log.read(toy) { toy.encode(it) } }
        start.countDown()
        work.forEach { it.get(60, TimeUnit.SECONDS) }
        done.set(true)
        reader.get(10, TimeUnit.SECONDS)
        pool.shutdown()
    }

    @Test
    fun aDeletedThreadTakesItsSnapshotsWithIt() {
        val fixture = fixture()
        val log = fixture.create()
        log.appendToyTurns(2)
        assertTrue(eventually { fixture.raw().use { it.snapshots(log.logId).isNotEmpty() } })

        assertTrue(fixture.logs.delete(THREAD))
        assertTrue(eventually { fixture.raw().use { it.snapshots(log.logId).isEmpty() && log.logId !in it.logIds() } })
        val again = fixture.create()
        again.appendToyTurns(1)
        assertEquals(7L, again.read(toy) { it.records })
    }

    /** A factory whose storages call [check] with each batch before committing it. */
    private class CheckingFactory(
        private val delegate: LogStorageFactory,
        private val check: (LogStorage, CommitBatch) -> Unit,
    ) : LogStorageFactory by delegate {
        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = delegate.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun commit(batch: CommitBatch) {
                    check(storage, batch)
                    storage.commit(batch)
                }
            }
        }
    }
}
