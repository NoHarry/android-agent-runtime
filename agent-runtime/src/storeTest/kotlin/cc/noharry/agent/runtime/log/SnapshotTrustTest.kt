package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.LogFixture.Companion.THREAD
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.SnapshotRow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Snapshots in the `snapshots` table and their trust rules (`docs/design/log-as-source-detail.md` 3.2, 1.10 steps 1
 * to 4): a trusted snapshot is restored and the load reads from its `from_seq`; one of another version, ahead of the
 * log, with a part missing or a state that does not decode is folded from 0 and replaced by the next snapshot.
 */
internal abstract class SnapshotTrustTest {
    abstract val driver: StoreDriver

    private var toy = ToyProjection()
    private var registered: () -> List<Projection<*>> = { listOf(toy) }
    private val fixture by lazy { LogFixture(driver, LogFixture.QUICK, registered = { registered() }) }

    @After
    fun close() = fixture.close()

    private fun open(): ThreadLog = fixture.reopen().open(THREAD)!!

    /** A thread of [turns] toy turns (six records each, after record 0), its store closed; its state encoded. */
    private fun closedThread(turns: Int = 20): String {
        val log = fixture.create()
        log.appendToyTurns(turns)
        val state = log.encoded(toy)
        fixture.logs.close()
        return state
    }

    private fun stored(id: String = "toy"): List<SnapshotRow> = fixture.raw().use { raw -> raw.snapshots(1).filter { it.projection == id } }

    private fun rows(seq: Long, from: Long, state: String, version: Int = 1, id: String = "toy"): List<SnapshotRow> =
        LogSchema.parts(state.toByteArray()).mapIndexed { part, bytes -> SnapshotRow(1, id, part, version, seq, from, bytes) }

    @Test
    fun aTrustedSnapshotIsRestoredAndTheLoadReadsFromItsFromSeq() {
        val expected = closedThread()
        val snapshot = stored().single()
        assertEquals(120L, snapshot.seq)
        assertEquals(121L, snapshot.fromSeq)
        assertEquals(expected, snapshot.state.decodeToString())

        toy.applied.set(0)
        val counting = CountingFactory(fixture.factory)
        val reopened = fixture.store(factory = counting).open(THREAD)!!
        assertEquals(LogState.Open, reopened.state)
        assertEquals(0, toy.applied.get())
        assertEquals(0, counting.rowsRead.get())
        assertEquals(expected, reopened.encoded(toy))
        ProjectionTestHarness.check(reopened, toy)
        toy.applied.set(0)
        reopened.appendToyTurns(3, first = 21)
        assertEquals(18, toy.applied.get())
        ProjectionTestHarness.check(reopened, toy)
    }

    @Test
    fun aSnapshotInsideASpanReadsFromTheSpanStartSoItsReferencesResolve() {
        val log = fixture.create()
        log.appendToyTurns(10)
        val span = SpanRef("long", "turn-long")
        val started = log.append(RecordType.RUN_STARTED, obj("kind" to "MODEL"), span)
        val early = log.append(RecordType.MESSAGE, obj("text" to "early"), span)
        repeat(40) { log.append(RecordType.MESSAGE, obj("text" to "message $it"), span) }
        log.flushNow()
        fixture.logs.close()
        val snapshot = stored().single()
        assertEquals(log.lastSeq, snapshot.seq)
        assertEquals(started.seq, snapshot.fromSeq)

        toy.applied.set(0)
        val counting = CountingFactory(fixture.factory)
        val reopened = fixture.store(factory = counting).open(THREAD)!!
        assertEquals(span, reopened.openSpan)
        assertEquals("the span read again, folded by none", 42, counting.rowsRead.get())
        reopened.append(RecordType.MESSAGE, obj("ref" to early.seq), span)
        reopened.append(RecordType.RUN_FINISHED, obj("status" to "COMPLETED"), span)
        assertEquals(2, toy.applied.get())
        assertEquals("early", reopened.read(toy) { it.texts.last() })
        ProjectionTestHarness.check(reopened, toy)
    }

    @Test
    fun aSnapshotThatIsNotTrustedIsFoldedFromZeroAndReplaced() {
        val expected = closedThread(5)
        val good = stored().single().state.decodeToString()
        val untrusted = listOf(
            "ahead of the log" to rows(31, 32, good),
            "of another version" to rows(30, 31, good, version = 7),
            "from_seq past seq + 1" to rows(30, 40, good),
            "a negative from_seq" to rows(30, -1, good),
            "not JSON" to rows(30, 31, "not json"),
            "a state that does not decode" to rows(30, 31, """{"records":"many"}"""),
            "a part missing" to rows(30, 31, good + " ".repeat(LogSchema.PART_BYTES)).take(1),
            "parts that disagree" to rows(30, 31, good + " ".repeat(LogSchema.PART_BYTES)).mapIndexed { i, r -> if (i == 1) SnapshotRow(1, "toy", 1, 1, 29, 30, r.state) else r },
        )
        for ((what, rows) in untrusted) {
            fixture.raw().use { it.putSnapshot(1, "toy", rows) }
            toy.applied.set(0)
            val reopened = open()
            assertEquals(what, LogState.Open, reopened.state)
            assertEquals(what, 31, toy.applied.get())
            assertEquals(what, expected, reopened.encoded(toy))
            fixture.logs.close()
            assertEquals("$what: replaced at close", good, stored().single().state.decodeToString())
        }
    }

    @Test
    fun aMultiPartSnapshotIsRestored() {
        val log = fixture.create()
        val span = SpanRef("s", "t")
        log.append(RecordType.RUN_STARTED, obj("kind" to "MODEL"), span)
        val longs = (0 until 3).map { log.append(RecordType.MESSAGE, obj("text" to "y".repeat(LogSchema.PART_BYTES) + it), span) }
        longs.forEach { log.append(RecordType.MESSAGE, obj("ref" to it.seq), span) }
        log.append(RecordType.RUN_FINISHED, obj("status" to "COMPLETED"), span)
        val expected = log.encoded(toy)
        fixture.logs.close()
        assertTrue("several parts", stored().size > 1)

        toy.applied.set(0)
        assertEquals(expected, open().encoded(toy))
        assertEquals(0, toy.applied.get())
    }

    @Test
    fun aVersionBumpRebuildsThatProjectionAndKeepsTheOthers() {
        var seqsApplied = 0
        val seqs = SeqsProjection { seqsApplied++ }
        registered = { listOf(toy, seqs) }
        closedThread(10)
        toy = ToyProjection(version = 2)
        seqsApplied = 0

        val reopened = open()
        assertEquals(61, toy.applied.get())
        assertEquals(0, seqsApplied)
        assertEquals(reopened.scratch(seqs), reopened.encoded(seqs))
        assertEquals(reopened.scratch(toy), reopened.encoded(toy))
        fixture.logs.close()
        assertEquals(2, stored().single().version)
    }

    @Test
    fun aProjectionThatThrowsAfterItsSnapshotIsFoldedFromZeroInstead() {
        val lossy = LossyProjection()
        registered = { listOf(toy, lossy) }
        val log = fixture.create()
        log.appendToyTurns(5)
        log.append(RecordType.FACT, obj("ns" to "toy", "kind" to "after", "body" to obj()))
        log.flushNow()
        assertTrue(eventually { stored("lossy").singleOrNull()?.seq == 29L })
        fixture.logs.abandon()

        val reopened = open()
        assertEquals(LogState.Open, reopened.state)
        assertEquals((0L..31L).toList(), reopened.read(lossy) { it.toList() })
        assertEquals(reopened.scratch(toy), reopened.encoded(toy))
        ProjectionTestHarness.check(reopened, toy)
    }

    @Test
    fun aReadOnlyLogRestoresTrustedSnapshotsButWritesNone() {
        val writer = fixture.create()
        writer.appendToyTurns(5)
        writer.append(RecordType.FACT, obj("ns" to "toy", "kind" to "k", "body" to obj()))
        writer.flushNow()
        assertTrue(eventually { stored().singleOrNull()?.seq == 29L })

        toy.applied.set(0)
        val reader = fixture.store().open(THREAD)!!
        assertEquals(ReadOnlyReason.LOCKED, reader.readOnlyReason)
        assertEquals("the records after the last run.finished", 2, toy.applied.get())
        assertEquals(writer.encoded(toy), reader.encoded(toy))
        assertEquals(29L, stored().single().seq)
    }

    @Test
    fun theHostStreamKeepsSnapshots() {
        val host = fixture.logs.host()
        repeat(20) { host.append(RecordType.FACT, obj("ns" to "toy", "kind" to "k", "body" to obj("n" to it))) }
        host.flushNow()
        val expected = host.encoded(toy)
        fixture.logs.close()
        assertEquals(20L, fixture.raw().use { raw -> raw.snapshots(0).single().seq })

        toy.applied.set(0)
        val reopened = fixture.reopen().host()
        assertEquals(0, toy.applied.get())
        assertEquals(expected, reopened.encoded(toy))
        ProjectionTestHarness.check(reopened, toy)
    }

    @Test
    fun snapshotsAreTakenAfterRunFinishedEveryNRecordsAndAtCloseAndUnregisteredOnesGo() {
        val seqs = SeqsProjection()
        registered = { listOf(toy, seqs) }
        val log = fixture.create()
        log.appendToyTurns(1)
        assertTrue(eventually { stored().singleOrNull()?.seq == 5L })
        repeat(600) { log.append(RecordType.FACT, obj("ns" to "toy", "kind" to "k", "body" to obj("n" to it))) }
        log.flushNow()
        assertTrue("every 512 records", eventually { stored().singleOrNull()?.seq == 517L })
        fixture.logs.close()
        assertEquals("at close", 606L, stored().single().seq)

        registered = { listOf(toy) }
        val reopened = open()
        reopened.appendToyTurns(1, first = 2)
        assertTrue("the next snapshot drops the unregistered one", eventually { stored("seqs").isEmpty() && stored().singleOrNull()?.seq == 611L })
    }

    /** The seqs folded, but its decode loses them: the record after a snapshot finds them missing and throws. */
    private class LossyProjection : Projection<MutableList<Long>> {
        private val seqs = SeqsProjection(id = "lossy")
        override val id = "lossy"
        override val version = 1

        override fun initial() = seqs.initial()

        override fun apply(state: MutableList<Long>, record: LogRecord, ctx: FoldContext): MutableList<Long> {
            check(state.size.toLong() == record.seq) { "Seqs before ${record.seq} are missing." }
            return seqs.apply(state, record, ctx)
        }

        override fun encode(state: MutableList<Long>) = seqs.encode(state)

        override fun decode(json: JsonElement): MutableList<Long> = if (json is JsonPrimitive) error("no") else ArrayList()
    }
}
