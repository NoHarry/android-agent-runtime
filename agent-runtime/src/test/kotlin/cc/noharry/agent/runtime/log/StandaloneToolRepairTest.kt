package cc.noharry.agent.runtime.log

import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.spi.model.ModelMessage
import org.junit.Assert.*
import org.junit.Test

/** Prefetch and nested tools can start before any model call or model-history pair exists. */
class StandaloneToolRepairTest {
    @Test fun aPrefetchCutBeforeTheFirstModelRequestGetsAResultWithoutInventingHistoryCalls() {
        fixture().use { fixture ->
            val history = fixture.historyLog()
            history.start("s1")
            history.message(ModelMessage("user", "open the window"), MessageOrigin.INPUT)
            history.append(started("run:prefetch:car:local"))
            history.log.flushNow()
            fixture.reopen()
            val log = checkNotNull(checkRepaired(fixture.logs, LogFixture.THREAD, "prefetch before first request"))
            val result = log.all().mapNotNull { it.payload(log.blobSource) as? ToolResultRecord }.single()
            assertEquals("run:prefetch:car:local", result.callId)
            assertEquals(TOOL_OUTCOME_UNKNOWN_CODE, result.code)
            assertFalse(result.ok)
            assertTrue(result.content.contains(TOOL_OUTCOME_UNKNOWN_CODE))
            assertFalse(log.read(HistoryProjection) { it.nodes }.any { it.message.toolName == "prefetch_tools" })
            val repaired = log.all().mapNotNull { it.payload(log.blobSource) as? LogRepairedRecord }.single()
            assertEquals(1, repaired.closed.calls)
            val once = log.all()
            fixture.reopen()
            assertEquals(once, fixture.logs.open(LogFixture.THREAD)!!.all())
        }
    }

    @Test fun aResultFromAnEarlierSpanCannotSettleTheSameStandaloneCallIdInTheOpenSpan() {
        fixture().use { fixture ->
            val history = fixture.historyLog()
            history.start("s1")
            history.append(started("same"))
            history.append(ToolResultRecord("same", "prefetch_tools", "old result", ok = true, durationMs = 1))
            history.finish()
            history.start("s2")
            history.append(started("same"))
            history.log.flushNow()
            fixture.reopen()
            val log = checkNotNull(checkRepaired(fixture.logs, LogFixture.THREAD, "standalone id reused across spans"))
            val results = log.all().mapNotNull { it.payload(log.blobSource) as? ToolResultRecord }
            assertEquals(listOf("old result", toolOutcomeUnknownResult("prefetch_tools")), results.map { it.content })
        }
    }

    @Test fun aRepairCutAfterTheStandaloneCloserKeepsItsResultAndOnlyFinishesTheSpan() {
        fixture().use { fixture ->
            val history = fixture.historyLog()
            history.start("s1")
            history.append(started("prefetch"))
            val unknown = ToolResultRecord("prefetch", "prefetch_tools", toolOutcomeUnknownResult("prefetch_tools"),
                ok = false, code = TOOL_OUTCOME_UNKNOWN_CODE, durationMs = 0)
            history.append(unknown)
            history.log.flushNow()
            fixture.reopen()
            val log = checkNotNull(checkRepaired(fixture.logs, LogFixture.THREAD, "partial standalone repair"))
            assertEquals(listOf(unknown), log.all().mapNotNull { it.payload(log.blobSource) as? ToolResultRecord })
        }
    }

    private fun fixture() = LogFixture(JdbcDriver, LogFixture.QUICK, repair = LogRepair,
        registered = { RuntimeLogs.THREAD_PROJECTIONS })
    private fun started(id: String) = ToolStartedRecord(id, "prefetch_tools", "{}", DynamicToolSource.NATIVE_READ, readOnly = true)
}
