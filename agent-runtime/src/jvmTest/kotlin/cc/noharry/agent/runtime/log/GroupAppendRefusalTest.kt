package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.UsageProjection
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.thread.RecordedSpans
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for S4: a refusal inside a grouped append must never drop earlier accepted queued records. */
class GroupAppendRefusalTest {
    private val slow = LogFixture.QUICK.copy(lingerMillis = 3_000)
    private fun fact(n: Int) = obj("ns" to "test", "kind" to "k", "body" to obj("n" to n))
    private val badUsage = obj("purpose" to "x")

    @Test fun midGroupFoldRefusalPreservesEarlierAcceptedQueuedRecordsAndDeliversNothingFromRefusedGroup() {
        LogFixture(JdbcDriver, slow, registered = { listOf(UsageProjection) }).use { fixture ->
            val log = fixture.create()
            log.flushNow()
            val heard = CopyOnWriteArrayList<Long>()
            val sub = log.subscribe { heard += it.seq }
            val accepted = log.append(RecordType.FACT, fact(1))
            val failure = runCatching {
                log.appendGroup(
                    listOf(
                        GroupEntry(RecordType.FACT, fact(2)),
                        GroupEntry(RecordType.USAGE_RECORDED, badUsage),
                    ),
                )
            }.exceptionOrNull()
            assertTrue("refused group must throw LOG_CORRUPT: $failure", (failure as? LogFailedException)?.code == LogErrorCodes.LOG_CORRUPT)
            assertTrue("accepted queued writes must remain enabled", log.acceptsQueuedWrites)
            assertEquals(accepted.seq, log.lastSeq)
            assertEquals(0L, log.read(UsageProjection) { it.total.requests })
            fixture.logs.delivery.awaitIdle()
            sub.close()
            assertEquals(listOf(accepted.seq), heard.toList())

            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals("accepted record before refused group must survive reopen", accepted.seq, reopened.lastSeq)
            assertEquals(LogState.Open, reopened.state)
            assertEquals(accepted.seq + 1, reopened.append(RecordType.FACT, fact(3)).seq)
        }
    }

    @Test fun preValidationRefusalInsideGroupLeavesLogOpenAndPreservesQueuedPrefix() {
        LogFixture(JdbcDriver, slow, registered = { listOf(UsageProjection) }).use { fixture ->
            val log = fixture.create()
            log.flushNow()
            val accepted = log.append(RecordType.FACT, fact(1))
            val refused = runCatching {
                log.appendGroup(
                    listOf(
                        GroupEntry(RecordType.FACT, fact(2)),
                        GroupEntry(RecordType.FACT, fact(3), cause = listOf(999L)),
                    ),
                )
            }.exceptionOrNull()
            assertTrue(refused is IllegalArgumentException)
            assertEquals(LogState.Open, log.state)
            assertEquals(accepted.seq, log.lastSeq)
            val next = log.append(RecordType.FACT, fact(4))
            assertEquals(accepted.seq + 1, next.seq)
            log.flushNow()
            assertEquals(next.seq, fixture.reopen().open(LogFixture.THREAD)!!.lastSeq)
        }
    }

    @Test fun appendReportStartRefusalPreservesEarlierAcceptedQueuedRecord() {
        val rejectInput = RejectRecordProjection(RecordType.USER_MESSAGE.wireName)
        LogFixture(JdbcDriver, slow, registered = { listOf(rejectInput) }).use { fixture ->
            val log = fixture.create()
            log.flushNow()
            val accepted = log.append(RecordType.FACT, fact(1))
            val failure = runCatching {
                log.appendReportStart(
                    RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK),
                    UserMessageRecord("report payload"),
                    SpanRef("s-report", "t-report"),
                )
            }.exceptionOrNull()
            assertTrue(failure is LogFailedException)
            assertEquals(accepted.seq, log.lastSeq)
            assertEquals(0, log.read(rejectInput) { it })

            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(accepted.seq, reopened.lastSeq)
            assertEquals(LogState.Open, reopened.state)
            assertFalse(reopened.all().any { it.type == RecordType.RUN_STARTED.wireName })
        }
    }

    @Test fun recordedSpansRefusalPreservesEarlierAcceptedQueuedRecord() {
        val rejectFinish = RejectRecordProjection(RecordType.RUN_FINISHED.wireName)
        LogFixture(JdbcDriver, slow, registered = { listOf(HistoryProjection, ItemsProjection, RunsProjection, UsageProjection, rejectFinish) }).use { fixture ->
            val log = fixture.create()
            log.flushNow()
            val accepted = log.append(RecordType.FACT, fact(1))
            val failure = runCatching {
                RecordedSpans.write(
                    log, RecordedTurn("hello", "world", "test"), "turn-1",
                    ThreadOptions(approvalPolicy = ApprovalPolicy.ASK), attempt = 1, historyLimit = Int.MAX_VALUE,
                )
            }.exceptionOrNull()
            assertTrue(failure is LogFailedException)
            assertEquals(accepted.seq, log.lastSeq)
            assertEquals(0, log.read(rejectFinish) { it })

            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(accepted.seq, reopened.lastSeq)
            assertEquals(LogState.Open, reopened.state)
            assertFalse(reopened.all().any { it.type == RecordType.RUN_STARTED.wireName })
        }
    }

    private class RejectRecordProjection(private val rejectType: String) : Projection<Int> {
        override val id = "reject-${rejectType.replace('.', '-')}"
        override val version = 1
        override fun initial() = 0
        override fun apply(state: Int, record: LogRecord, ctx: FoldContext): Int {
            if (record.type == rejectType) error("synthetic refusal of $rejectType")
            return state + if (record.type == RecordType.RUN_STARTED.wireName) 1 else 0
        }
        override fun encode(state: Int): JsonElement = JsonPrimitive(state)
        override fun decode(json: JsonElement): Int = (json as JsonPrimitive).content.toInt()
    }
}
