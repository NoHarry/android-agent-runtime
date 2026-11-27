package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.UsageProjection
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.runtime.log.store.SnapshotRow
import cc.noharry.agent.runtime.log.store.WriterLocks
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Regression coverage for P6/P7 after restoring validation on the append path. */
class DeferredCoreProjectionsTest {
    private val fixtures = ArrayList<LogFixture>()
    private val core = listOf(RunsProjection, UsageProjection)
    @After fun close() = fixtures.forEach { it.close() }

    private fun fixture(driver: StoreDriver, cadence: Int = 1000): LogFixture =
        LogFixture(driver, LogFixture.QUICK.copy(lingerMillis = 60_000, snapshotRecords = cadence),
            registered = { core }).also { fixtures += it }

    @Test fun coreUsageAndRunsFoldStagedBlobsBeforeTheyCanBeCommitted() {
        val fixture = fixture(MemoryDriver)
        val salt = "fixture salt ".repeat(4000)
        val encoded = fixture.logs.encoder.encode(LogRecord(0, 1, RecordType.RUN_STARTED.wireName, "span", "turn",
            data = RecordCodecs.encode(started(salt))))
        var reads = 0
        val eager = ToyProjection()
        val folder = ProjectionFolder("thread", core + eager) { sha -> reads++; encoded.blobs[sha] }
        folder.apply(encoded.record)
        folder.apply(LogRecord(1, 2, RecordType.RUN_FINISHED.wireName, "span", "turn",
            data = RecordCodecs.encode(RunFinishedRecord(TurnStatus.COMPLETED, "done", rounds = 0, toolCalls = 0, usage = LoggedUsage()))))
        assertEquals("Unrelated projections still fold on append", 2, eager.applied.get())
        assertEquals("Both reducers consume the staged blob on append", 2, reads)
        assertEquals(salt, folder.state(RunsProjection).spans.single().ledgerSalt)
        assertEquals(2, reads)
        assertNull(folder.state(UsageProjection).span)
        assertEquals(2, reads)
        folder.encodeAll()
        assertEquals("Reads and snapshots never re-read the committed blob", 2, reads)
    }

    @Test fun stateAndEncodingDrainPendingRecordsAndCadenceSnapshotsBoundTheTail() {
        for (driver in listOf(MemoryDriver, JdbcDriver)) {
            val fixture = fixture(driver, cadence = 4)
            val log = fixture.create()
            repeat(3) { log.append(side()) }
            log.flushNow()
            assertTrue(eventually { fixture.raw().use { raw -> raw.snapshots(log.logId).any { it.projection == "usage" && it.seq == 3L } } })
            val snapshot = fixture.raw().use { raw -> raw.snapshots(log.logId).single { it.projection == "usage" } }
            assertEquals("${driver.name}: first cadence drains through its own watermark", 3L, snapshot.seq)
            assertEquals(3L, UsageProjection.decode(Json.parseToJsonElement(snapshot.state.decodeToString())).total.requests)
            repeat(2) { log.append(side()) }
            assertEquals(5L, log.read(UsageProjection) { it.total.requests })
            log.append(side())
            val encoded = log.loaded!!.folder.encode(UsageProjection)
            assertEquals(6L, UsageProjection.decode(encoded).total.requests)
            repeat(6) { log.append(side()) }
            log.flushNow()
            assertTrue(eventually { fixture.raw().use { raw -> raw.snapshots(log.logId).any { it.projection == "usage" && log.lastSeq - it.seq < 4 } } })
            val latest = fixture.raw().use { raw -> raw.snapshots(log.logId).single { it.projection == "usage" } }
            assertTrue("${driver.name}: snapshots prevent an unbounded pending tail", log.lastSeq - latest.seq < 4)
            val expected = log.encoded(UsageProjection)
            assertEquals(expected, fixture.reopen().open(LogFixture.THREAD)!!.encoded(UsageProjection))
        }
    }

    @Test fun invalidCoreRecordsAreRefusedBeforeCommitAndCannotHideLaterRecordsAfterRestart() {
        for (driver in listOf(MemoryDriver, JdbcDriver)) for (usage in listOf(true, false)) {
            val fixture = fixture(driver)
            val log = fixture.create()
            log.append(side())
            log.flushNow()
            val last = log.lastSeq
            val failure = assertThrows(LogFailedException::class.java) {
                if (usage) log.append(RecordType.USAGE_RECORDED, obj())
                else log.append(RecordType.RUN_STARTED, obj("kind" to "invalid"), SpanRef("span", "turn"))
            }
            assertEquals(LogErrorCodes.LOG_CORRUPT, failure.code)
            assertEquals("Invalid input never reaches the writer", last, log.lastSeq)
            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(LogState.Open, reopened.state)
            reopened.append(side())
            reopened.flushNow()
            assertEquals(2L, reopened.read(UsageProjection) { it.total.requests })
        }
    }

    @Test fun aDeferredSnapshotFailureRejectsItsRowAndOnlyItsNewStagedBlobs() {
        for (driver in listOf(MemoryDriver, JdbcDriver)) {
            val log = fixture(driver, cadence = 2).create()
            val retained = "earlier fixture".repeat(3000).toByteArray()
            val retainedSha = log.putBlob(retained, "text/plain")
            val rejected = "rejected fixture".repeat(3000)
            val failure = assertThrows(LogFailedException::class.java) {
                log.append(RecordType.USAGE_RECORDED, obj("purpose" to "fixture", "model" to rejected,
                    "usage" to "invalid", "requests" to 1))
            }
            assertEquals(LogErrorCodes.LOG_CORRUPT, failure.code)
            assertEquals(ReadOnlyReason.CORRUPT, log.readOnlyReason)
            assertEquals("A failed snapshot cannot publish its triggering row", 0L, log.lastSeq)
            assertNull(log.readBlob(sha256Hex(rejected.toByteArray())))
            assertArrayEquals(retained, log.readBlob(retainedSha))
        }
    }

    @Test fun failedCommitDropsBothPendingQueuesAndRetryCountsOnlyTheSuccessfulAttempt() {
        for (driver in listOf(MemoryDriver, JdbcDriver)) {
            val fixture = fixture(driver)
            val log = fixture.create()
            val failed = AtomicBoolean(true)
            fixture.faults.hook = { table, _ -> if (table == "records" && failed.getAndSet(false)) error("fixture commit loss") }
            log.append(started("old fixture ".repeat(4000)), SpanRef("old", "old"))
            log.append(side())
            assertThrows(LogFailedException::class.java) { log.flushNow() }
            log.append(started("new fixture ".repeat(4000)), SpanRef("new", "new"))
            log.append(side())
            log.append(RunFinishedRecord(TurnStatus.COMPLETED, "done", rounds = 0, toolCalls = 0, usage = LoggedUsage()), SpanRef("new", "new"))
            log.flushNow()
            assertEquals(1L, log.read(UsageProjection) { it.total.requests })
            assertEquals(listOf("new"), log.read(RunsProjection) { it.spans.map { span -> span.span } })
            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(1L, reopened.read(UsageProjection) { it.total.requests })
            assertEquals(listOf("new"), reopened.read(RunsProjection) { it.spans.map { span -> span.span } })
        }
    }

    @Test fun readonlyCatchupKeepsTheSameUsageAndRunStateAsTheWriter() {
        for (driver in listOf(MemoryDriver, JdbcDriver)) {
            val fixture = fixture(driver)
            val log = fixture.create()
            val span = SpanRef("span", "turn")
            log.append(started("fixture"), span)
            log.append(side())
            log.flushNow()
            val reader = fixture.store(locks = WriterLocks { null }).open(LogFixture.THREAD)!!
            assertEquals(ReadOnlyReason.LOCKED, reader.readOnlyReason)
            assertEquals(1L, reader.read(UsageProjection) { it.total.requests })
            assertNull(reader.read(RunsProjection) { it.spans.single().finished })
            log.append(side())
            log.append(RunFinishedRecord(TurnStatus.COMPLETED, "done", rounds = 0, toolCalls = 0, usage = LoggedUsage()), span)
            log.flushNow()
            assertEquals(2L, reader.read(UsageProjection) { it.total.requests })
            assertEquals(TurnStatus.COMPLETED, reader.read(RunsProjection) { it.spans.single().finished?.status })
            assertEquals(log.encoded(UsageProjection), reader.encoded(UsageProjection))
            assertEquals(log.encoded(RunsProjection), reader.encoded(RunsProjection))
        }
    }

    @Test fun aBadCoreSnapshotStillRebuildsFromRecordsBeforeTheLogOpens() {
        for (driver in listOf(MemoryDriver, JdbcDriver)) {
            val fixture = fixture(driver, cadence = 2)
            val log = fixture.create()
            repeat(3) { log.append(side()) }
            log.flushNow()
            val expected = log.encoded(UsageProjection)
            fixture.logs.close()
            fixture.raw().use { raw ->
                val row = raw.snapshots(log.logId).single { it.projection == "usage" }
                raw.putSnapshot(log.logId, "usage", listOf(SnapshotRow(log.logId, "usage", 0, row.version,
                    row.seq, row.fromSeq, "{}".toByteArray())))
            }
            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(LogState.Open, reopened.state)
            assertEquals(expected, reopened.encoded(UsageProjection))
        }
    }

    private fun started(salt: String) = RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK, ledgerSalt = salt)
    private fun side() = UsageRecordedRecord("fixture.side", "fixture-model", LoggedUsage(7, 3), 1, zoneOffsetMin = 0)
}
