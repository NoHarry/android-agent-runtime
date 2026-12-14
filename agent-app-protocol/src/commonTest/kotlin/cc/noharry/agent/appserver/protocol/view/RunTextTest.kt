package cc.noharry.agent.appserver.protocol.view

import cc.noharry.agent.appserver.protocol.A2aOutcome
import cc.noharry.agent.appserver.protocol.A2aTaskStatus
import cc.noharry.agent.appserver.protocol.RunOutcome
import cc.noharry.agent.appserver.protocol.RunResult
import kotlin.test.Test
import kotlin.test.assertEquals

/** Pure-Kotlin run duration and outcome labels across JVM, Android, and iOS. */
class RunTextTest {
    @Test
    fun durationsFormatWithAsciiDigits() {
        assertEquals("0s", formatWorkedDuration(-500))
        assertEquals("0s", formatWorkedDuration(0))
        assertEquals("9s", formatWorkedDuration(9_400))
        assertEquals("1m 00s", formatWorkedDuration(60_000))
        assertEquals("2m 05s", formatWorkedDuration(125_000))
        assertEquals("1h 0m 5s", formatWorkedDuration(3_605_000))
    }

    @Test
    fun runResultAndA2aOutcomeLabelsFormatCleanly() {
        assertEquals("Worked for 12s · partial", RunResult(RunOutcome.PARTIAL, 12_000).label())
        assertEquals("Failed after 2m 05s", RunResult(RunOutcome.FAILED, 125_000).label())
        assertEquals("completed · 12s", A2aOutcome(A2aTaskStatus.COMPLETED, 12_000).line())
    }
}
