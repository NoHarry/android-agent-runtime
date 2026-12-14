package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.LogFixture.Companion.THREAD
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The projection test harness (`docs/design/log-as-source-detail.md` 10.1) on a toy projection: a sound projection
 * passes on a log of many records, spans, references and blobs, live and after a load from snapshots; the ways a
 * projection can be wrong fail it.
 */
class ProjectionTestHarnessTest {
    private val toy = ToyProjection()
    private val seqs = SeqsProjection()
    private var registered: () -> List<Projection<*>> = { listOf(toy, seqs) }
    private val fixture by lazy { LogFixture(MemoryDriver, LogFixture.QUICK.copy(snapshotRecords = 16), registered = { registered() }) }

    @After
    fun close() = fixture.close()

    /** Toy turns, then a span left open with a long message, references to it and facts within it. */
    private fun scenario(): ThreadLog {
        val log = fixture.create()
        log.appendToyTurns(12)
        val span = SpanRef("open", "turn-open")
        log.append(RecordType.RUN_STARTED, obj("kind" to "MODEL"), span)
        val long = log.append(RecordType.MESSAGE, obj("text" to "y".repeat(33_000)), span)
        repeat(5) {
            log.append(RecordType.FACT, obj("ns" to "toy", "kind" to "inside", "body" to obj("n" to it)))
            log.append(RecordType.MESSAGE, obj("ref" to long.seq), span)
        }
        log.flushNow()
        return log
    }

    @Test
    fun aSoundProjectionPassesLiveAndAfterAnOpenFromSnapshots() {
        val log = scenario()
        ProjectionTestHarness.check(log, toy, snapshots = 20)
        ProjectionTestHarness.check(log, seqs, snapshots = 20)

        val reopened = fixture.reopen().open(THREAD)!!
        ProjectionTestHarness.check(reopened, toy, snapshots = 20)
        ProjectionTestHarness.check(reopened, seqs, snapshots = 20)
        reopened.append(RecordType.RUN_FINISHED, obj("status" to "COMPLETED"), reopened.openSpan)
        reopened.appendToyTurns(2, first = 13)
        ProjectionTestHarness.check(reopened, toy, snapshots = 20)
    }

    @Test
    fun aProjectionThatLosesSomethingInDecodeFails() {
        val lossy = object : Projection<ToyState> by ToyProjection(id = "lossy") {
            override fun decode(json: JsonElement): ToyState = toy.decode(json).apply { texts.clear() }
        }
        registered = { listOf(lossy) }
        val log = scenario()
        assertThrows(AssertionError::class.java) { ProjectionTestHarness.check(log, lossy, snapshots = 20) }
    }

    @Test
    fun aProjectionThatEncodesNondeterministicallyFails() {
        val identity = object : Projection<ToyState> by ToyProjection(id = "identity") {
            override fun encode(state: ToyState): JsonElement =
                JsonObject(mapOf("id" to JsonPrimitive(System.identityHashCode(state)), "toy" to toy.encode(state)))

            override fun decode(json: JsonElement): ToyState = toy.decode((json as JsonObject).getValue("toy"))
        }
        registered = { listOf(identity) }
        val log = scenario()
        assertThrows(AssertionError::class.java) { ProjectionTestHarness.check(log, identity) }
    }

    @Test
    fun aProjectionThatKeepsStateOutsideItsStateFails() {
        val outside = object : Projection<MutableList<Long>> by SeqsProjection(id = "outside") {
            var folded = 0L

            override fun apply(state: MutableList<Long>, record: LogRecord, ctx: FoldContext): MutableList<Long> {
                state += folded++
                return state
            }
        }
        registered = { listOf(outside) }
        val log = scenario()
        assertThrows(AssertionError::class.java) { ProjectionTestHarness.check(log, outside) }
    }
}
