@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.*
import cc.noharry.agent.runtime.log.projections.*
import cc.noharry.agent.runtime.log.records.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.experimental.runners.Enclosed
import org.junit.runner.RunWith

/** A durable wait claim is not proof that the model received the result. */
@RunWith(Enclosed::class)
class SubagentDeliveryClaimTest {
    class OnMemory : Suite(MemoryDriver)
    class OnJdbc : Suite(JdbcDriver)

    abstract class Suite internal constructor(driver: StoreDriver) {
        private val fixture = LogFixture(driver, LogFixture.QUICK, registered = { listOf(ThreadProjection, SubagentsProjection) })
        private val span = SpanRef("run-a", "turn-a")
        @After fun close() = fixture.close()

        private fun claimed(): ThreadLog {
            val log = fixture.logs.create("parent", ThreadCreatedRecord("parent", 1, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)))
            log.append(SubagentSpawnedRecord("child", label = "child", task = "task", callId = "spawn"))
            log.append(SubagentSettledRecord("child", SettledState.COMPLETED, result = "answer", usage = LoggedUsage()))
            log.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK), span)
            log.append(SubagentDeliveredRecord(listOf("child"), DeliveredVia.WAIT_AGENT, callId = "wait"), span)
            log.flushNow()
            return log
        }

        @Test fun aClaimSurvivesReopenAndAnUnknownRepairResultDoesNotAcknowledgeIt() {
            claimed()
            val log = fixture.reopen().open("parent")!!
            assertFalse(log.read(SubagentsProjection) { it.children.getValue("child").delivered })
            assertEquals(1, log.read(ThreadProjection) { it.pendingChildReports })
            log.append(ToolResultRecord("wait", "wait_agent", """{"ok":false,"code":"TOOL_OUTCOME_UNKNOWN"}""",
                ok = false, code = "TOOL_OUTCOME_UNKNOWN", durationMs = 0), span)
            log.flushNow()
            assertFalse(log.read(SubagentsProjection) { it.children.getValue("child").delivered })
            assertEquals(1, log.read(ThreadProjection) { it.pendingChildReports })
            ProjectionTestHarness.check(log, SubagentsProjection)
            ProjectionTestHarness.check(log, ThreadProjection)
        }

        @Test fun onlyTheSuccessfulResultOfTheSameCallAndSpanAcknowledges() {
            val log = claimed()
            log.append(ToolResultRecord("wait", "wait_agent", """{"ok":true}""", ok = true, durationMs = 0), SpanRef("another", "turn-b"))
            log.append(ToolResultRecord("another-call", "wait_agent", """{"ok":true}""", ok = true, durationMs = 0), span)
            assertEquals(1, log.read(ThreadProjection) { it.pendingChildReports })
            log.append(ToolResultRecord("wait", "wait_agent", """{"ok":true,"agents":[{"id":"child","result":"answer"}]}""", ok = true, durationMs = 0), span)
            log.flushNow()
            assertTrue(log.read(SubagentsProjection) { it.children.getValue("child").delivered })
            assertEquals(0, log.read(ThreadProjection) { it.pendingChildReports })
            val again = fixture.reopen().open("parent")!!
            assertTrue(again.read(SubagentsProjection) { it.children.getValue("child").delivered })
            ProjectionTestHarness.check(again, SubagentsProjection)
            ProjectionTestHarness.check(again, ThreadProjection)
        }
    }
}
