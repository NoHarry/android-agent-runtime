package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.SubagentsProjection
import cc.noharry.agent.runtime.log.records.DeliveredVia
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.SettledState
import cc.noharry.agent.runtime.log.records.SubagentDeliveredRecord
import cc.noharry.agent.runtime.log.records.SubagentSettledRecord
import cc.noharry.agent.runtime.log.records.SubagentSpawnedRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.append
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.runners.Enclosed
import org.junit.runner.RunWith

/** A child's result survives a reopen until its parent's model has received it, including after snapshots are lost. */
@RunWith(Enclosed::class)
class SubagentsProjectionTest {
    class OnMemory : Suite(MemoryDriver)
    class OnJdbc : Suite(JdbcDriver)

    abstract class Suite internal constructor(driver: StoreDriver) {
        private val fixture = LogFixture(driver, LogFixture.QUICK, registered = { listOf(SubagentsProjection) })

        @After
        fun close() = fixture.close()

        @Test
        fun pendingReportsSurviveReopenAndOnlyNamedDeliveriesAcknowledgeThem() {
            val log = fixture.create()
            log.append(SubagentSpawnedRecord("child-a", label = "A", task = "first", callId = "call-a"))
            log.append(SubagentSpawnedRecord("child-b", label = "B", task = "second", callId = "call-b"))
            val before = log.read(SubagentsProjection) { it }
            val usage = LoggedUsage(input = 120, output = 40, cacheRead = 20)
            log.append(SubagentSettledRecord("child-a", SettledState.COMPLETED, result = "answer", childSeq = 7, usage = usage))
            log.append(SubagentSettledRecord("child-b", SettledState.INTERRUPTED, error = "Interrupted.", usage = LoggedUsage()))
            log.flushNow()
            assertTrue(before.pending.isEmpty())
            ProjectionTestHarness.check(log, SubagentsProjection)

            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals(listOf("child-a", "child-b"), reopened.read(SubagentsProjection) { it.pending.map { child -> child.spawned.child } })
            reopened.append(SubagentDeliveredRecord(listOf("child-a"), DeliveredVia.WAIT_AGENT, callId = "wait-a"))
            assertEquals("a claim without its result is still pending", 2, reopened.read(SubagentsProjection) { it.pending.size })
            reopened.append(ToolResultRecord("wait-a", "wait_agent", """{"ok":true}""", ok = true, durationMs = 0))
            reopened.flushNow()
            val after = fixture.reopen().open(LogFixture.THREAD)!!
            val state = after.read(SubagentsProjection) { it }
            assertEquals(listOf("child-b"), state.pending.map { it.spawned.child })
            assertEquals(usage, state.children.getValue("child-a").settled?.usage)
            assertTrue(state.children.getValue("child-a").delivered)
            assertFalse(state.children.getValue("child-b").delivered)
            ProjectionTestHarness.check(after, SubagentsProjection)
        }
    }
}
