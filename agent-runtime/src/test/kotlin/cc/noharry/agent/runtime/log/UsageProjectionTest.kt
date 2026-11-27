@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.projections.FactKey
import cc.noharry.agent.runtime.log.projections.FactsProjection
import cc.noharry.agent.runtime.log.projections.FactsState
import cc.noharry.agent.runtime.log.projections.UsageDay
import cc.noharry.agent.runtime.log.projections.UsageProjection
import cc.noharry.agent.runtime.log.projections.UsageState
import cc.noharry.agent.runtime.log.projections.UsageTally
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.HeaderReason
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.UsageRecordedRecord
import cc.noharry.agent.spi.model.ModelRef
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P6 and P10 (`docs/design/log-as-source-detail.md` 3.3): usage per local day and model, each record's day a function of
 * the record alone (its time at the offset from UTC it or its span's `run.started` carries), so the same records fold
 * to the same days whatever the zone is when they fold; and the index of keyed facts. Each passes
 * [ProjectionTestHarness].
 */
class UsageProjectionTest {
    @Test
    fun aRecordsDayIsItsTimeAtTheOffsetItCarriesWhateverTheZoneWhenFolded() {
        val records = usageLog()
        val zone = TimeZone.getDefault()
        val folded = try {
            listOf("Pacific/Kiritimati", "Etc/GMT+12", "UTC").map { id ->
                TimeZone.setDefault(TimeZone.getTimeZone(id))
                ProjectionTestHarness.fold(records, UsageProjection, THREAD, ::noBlob)
            }
        } finally {
            TimeZone.setDefault(zone)
        }
        assertEquals("the zone a fold runs in changes nothing", 1, folded.toSet().size)
        val state = state(records)
        assertEquals(
            listOf(
                // A span opened at +08:00: its responses at 23:50 and 00:10 local fall on two days.
                UsageDay("2024-11-15", "model-a", UsageTally(1, LoggedUsage(10, 1))),
                // The same instant as the first response, at -05:00 (the zone changed): the day before; side calls.
                UsageDay("2024-11-15", "judge-1", UsageTally(2, LoggedUsage(5, 5))),
                UsageDay("2024-11-16", "model-a", UsageTally(1, LoggedUsage(20, 2))),
                // A fallback's header names another model; a cancelled response that reported nothing is not a request.
                UsageDay("2024-11-16", "model-b", UsageTally(1, LoggedUsage(30, 3))),
                // A span from before the offset was written counts in UTC (16:21Z); a header without a model and a
                // response that names none: unknown.
                UsageDay("2024-11-15", "unknown", UsageTally(1, LoggedUsage(1, 1))),
            ).sortedWith(compareBy({ it.day }, { it.model })),
            state.days,
        )
        assertEquals(UsageTally(6, LoggedUsage(66, 12)), state.total)
        ProjectionTestHarness.check(records, ProjectionTestHarness.fold(records, UsageProjection, THREAD, ::noBlob), UsageProjection, THREAD, ::noBlob)
    }

    @Test
    fun aDayIsTheCivilDateOfTheLocalTime() {
        assertEquals("1970-01-01", LocalDays.day(0, null))
        assertEquals("1969-12-31", LocalDays.day(0, -1))
        assertEquals("2000-02-29", LocalDays.day(951_782_400_000, 0))
        assertEquals("2024-03-01", LocalDays.day(1_709_251_200_000, 0))
        assertEquals("2024-02-29", LocalDays.day(1_709_251_200_000, -60))
        assertEquals("2100-03-01", LocalDays.day(4_107_542_400_000, 0))
    }

    @Test
    fun theFirstFactOfEachKeyIsIndexedAndUnkeyedFactsAreNot() {
        val records = listOf(
            record(0, null, created()),
            record(1, null, FactRecord("plans", "fired", "fired:p1:9", obj("plan" to "p1"))),
            record(2, null, FactRecord("plans", "fired", "fired:p1:9", obj("plan" to "again"))),
            record(3, null, FactRecord("plans", "fired", null, obj("plan" to "unkeyed"))),
            record(4, null, FactRecord("voice", "fired", "fired:p1:9", obj())),
        )
        val folder = ProjectionFolder(THREAD, listOf(FactsProjection), ::noBlob)
        records.forEach(folder::apply)
        val state: FactsState = folder.state(FactsProjection)
        assertEquals(1L, state.seqOf(FactKey("plans", "fired", "fired:p1:9")))
        assertEquals(4L, state.seqOf(FactKey("voice", "fired", "fired:p1:9")))
        assertNull(state.seqOf(FactKey("plans", "fired", "unkeyed")))
        ProjectionTestHarness.check(records, folder.encode(FactsProjection).toString(), FactsProjection, THREAD, ::noBlob)
    }

    /** A thread's usage over two days and a zone change. */
    private fun usageLog(): List<LogRecord> {
        val midnight = 1_731_686_400_000L // 2024-11-15T16:00Z, 00:00 of the 16th at +08:00.
        val minute = 60_000L
        val header = RequestHeaderRecord(HeaderReason.INITIAL, emptyList(), emptyList(), ModelRef("p", "model-a"), imageView = ImageViewJson(false, 0), wire = "w")
        val fallback = header.copy(reason = HeaderReason.FALLBACK, model = ModelRef("p", "model-b"))
        return listOf(
            record(0, null, created()),
            record(1, "s1", RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK, zoneOffsetMin = 480), midnight - 15 * minute),
            record(2, "s1", header, midnight - 12 * minute),
            record(3, "s1", response(LoggedUsage(10, 1)), midnight - 10 * minute),
            record(4, "s1", response(LoggedUsage(20, 2)), midnight + 10 * minute),
            record(5, "s1", fallback, midnight + 11 * minute),
            record(6, "s1", response(LoggedUsage(30, 3)), midnight + 12 * minute),
            record(7, "s1", response(LoggedUsage(), ResponseStatus.CANCELLED), midnight + 13 * minute),
            record(8, "s1", RunFinishedRecord(TurnStatus.COMPLETED, "", rounds = 2, toolCalls = 0, usage = LoggedUsage(60, 6)), midnight + 14 * minute),
            record(9, null, UsageRecordedRecord("judge", "judge-1", LoggedUsage(5, 5), 2, zoneOffsetMin = -300), midnight - 10 * minute),
            record(10, "s2", RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK), midnight + 20 * minute),
            record(11, "s2", RequestHeaderRecord(HeaderReason.CHANGE, emptyList(), emptyList(), imageView = ImageViewJson(false, 0), wire = "w"), midnight + 20 * minute),
            record(12, "s2", response(LoggedUsage(1, 1)), midnight + 21 * minute),
        )
    }

    private fun state(records: List<LogRecord>): UsageState {
        val folder = ProjectionFolder(THREAD, listOf(UsageProjection), ::noBlob)
        records.forEach(folder::apply)
        return folder.state(UsageProjection)
    }

    private fun response(usage: LoggedUsage, status: ResponseStatus = ResponseStatus.COMPLETED) =
        ModelResponseRecord(request = 0, status = status, blocks = 0, usage = usage, durationMs = 1)

    private fun created() = ThreadCreatedRecord(THREAD, 0L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))

    private fun record(seq: Long, span: String?, payload: RecordPayload, at: Long = seq) =
        LogRecord(seq, at, payload.type.wireName, span, span, data = RecordCodecs.encode(payload), ignorable = payload.type.ignorable)

    private fun noBlob(@Suppress("UNUSED_PARAMETER") sha: String): ByteArray? = null

    private companion object {
        const val THREAD = "usage-thread"
    }
}
