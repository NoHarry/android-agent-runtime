package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.UsageProjection
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.runtime.log.store.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class AppendProjectionIoTest {
    @Test fun aRejectedRecordCannotExposeAPartiallyMutatedReducerState() {
        val seqs = SeqsProjection("accepted-records")
        LogFixture(JdbcDriver, LogFixture.QUICK.copy(lingerMillis = 60_000), registered = { listOf(seqs, UsageProjection) }).use { fixture ->
            val log = fixture.create()
            log.append(UsageRecordedRecord("fixture.side", "m", LoggedUsage(7, 3), 1))
            val failure = assertThrows(LogFailedException::class.java) {
                log.append(RecordType.RUN_STARTED, obj("kind" to "invalid"), SpanRef("rejected", "turn"))
            }
            assertEquals(LogErrorCodes.LOG_CORRUPT, failure.code)
            assertEquals(1L, log.lastSeq)
            assertEquals("Only accepted rows are visible to projections", listOf(0L, 1L), log.read(seqs) { it.toList() })
            assertNull("A reducer modified before it threw must not escape", log.read(UsageProjection) { it.span })
            assertEquals(7L, log.read(UsageProjection) { it.total.usage.input })
            assertEquals(ReadOnlyReason.CORRUPT, (log.state as LogState.ReadOnly).reason)
            assertEquals(LogErrorCodes.LOG_CORRUPT, assertThrows(LogFailedException::class.java) {
                log.append(UsageRecordedRecord("fixture.side", "m", LoggedUsage(1, 0), 1))
            }.code)
            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(LogState.Open, reopened.state)
            assertNull(reopened.read(UsageProjection) { it.span })
            assertEquals(listOf(0L, 1L), reopened.read(seqs) { it.toList() })
        }
    }

    @Test fun completionOfAnEarlierSameBlobCommitCannotMakeAnAppendReadTheDatabase() {
        val salt = "shared fixture salt ".repeat(4000)
        val bytes = salt.toByteArray()
        val sha = sha256Hex(bytes)
        lateinit var log: ThreadLog
        val sequence = SeqsProjection("commit-race")
        val race = object : Projection<MutableList<Long>> by sequence {
            override fun apply(state: MutableList<Long>, record: LogRecord, ctx: FoldContext): MutableList<Long> {
                if (record.recordType == RecordType.RUN_STARTED) log.blobCommitted(sha, bytes)
                return sequence.apply(state, record, ctx)
            }
        }
        LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(race, RunsProjection, UsageProjection) }).use { fixture ->
            fixture.logs.close()
            val counted = CountingBlobs(fixture.factory)
            val store = fixture.store(factory = counted)
            log = store.create(LogFixture.THREAD, obj("id" to LogFixture.THREAD))
            log.putBlob(bytes, "text/plain")
            log.append(UsageRecordedRecord("fixture.side", "m", LoggedUsage(), 1))
            log.flushNow()
            val field = ThreadLog::class.java.getDeclaredField("pendingBlobs").also { it.isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val pending = field.get(log) as MutableMap<String, ByteArray>
            assertTrue(eventually { pending.isEmpty() })
            // The preceding commit is durable; its completion removes this SHA after the next append staged it.
            pending[sha] = bytes
            val before = counted.reads.get()
            log.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK, ledgerSalt = salt), SpanRef("s", "t"))
            assertEquals(before, counted.reads.get())
            assertEquals(salt, log.read(RunsProjection) { it.spans.single().ledgerSalt })
        }
    }

    @Test fun aFinishedAppendAndSnapshotNeverReadPreviouslyCommittedBlobs() {
        LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(RunsProjection, UsageProjection) }).use { fixture ->
            fixture.logs.close()
            val counted = CountingBlobs(fixture.factory)
            val store = fixture.store(factory = counted)
            val log = store.create(LogFixture.THREAD, obj("id" to LogFixture.THREAD))
            val span = SpanRef("span", "turn")
            val salt = "fixture salt ".repeat(4000)
            log.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK, ledgerSalt = salt), span)
            log.append(UsageRecordedRecord("fixture.side", "m", LoggedUsage(7, 3), 1), span)
            log.flushNow()
            counted.failReads = true
            val before = counted.reads.get()
            log.append(RunFinishedRecord(TurnStatus.COMPLETED, "done", rounds = 1, toolCalls = 0, usage = LoggedUsage()), span)
            log.flushNow()
            assertEquals("Appends and their snapshots perform no database blob reads", before, counted.reads.get())
            assertEquals(LogState.Open, log.state)
            assertEquals(salt, log.read(RunsProjection) { it.spans.single().ledgerSalt })
            assertEquals(1L, log.read(UsageProjection) { it.total.requests })
            counted.failReads = false
        }
    }

    private class CountingBlobs(private val delegate: LogStorageFactory) : LogStorageFactory by delegate {
        val reads = AtomicInteger()
        var failReads = false
        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = delegate.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun blob(log: Long, sha256: String): ByteArray? {
                    reads.incrementAndGet()
                    check(!failReads) { "fixture transient read error" }
                    return storage.blob(log, sha256)
                }
            }
        }
    }
}
