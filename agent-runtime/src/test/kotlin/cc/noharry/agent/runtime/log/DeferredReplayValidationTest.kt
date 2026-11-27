@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
package cc.noharry.agent.runtime.log

import cc.noharry.agent.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.UsageProjection
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DeferredReplayValidationTest {
    @Test fun lateCoreProjectionRegistrationValidatesItsReplayBeforeReturning() {
        for (driver in listOf(MemoryDriver, JdbcDriver)) {
            LogFixture(driver).use { fixture ->
                val log = fixture.create()
                log.append(RunStartedRecord(RunKind.RECORDED, 1, approvalPolicy = ApprovalPolicy.ASK))
                log.flushNow()
                fixture.logs.register(RunsProjection, threads = true, hostStream = false).use {
                    assertEquals("Late registration must eagerly validate replayed records", ReadOnlyReason.CORRUPT, log.readOnlyReason)
                }
            }
        }
    }

    @Test fun failedRecordedGroupPreservesExistingHistoryAndRetriesAfterAColdReopen() = runBlocking {
        for (driver in listOf(MemoryDriver, JdbcDriver)) {
            val root = driver.newRoot()
            val faults = MutableFaults()
            val factory = driver.factory(faults)
            val runtime = AgentRuntimeBuilder.create().storage(root).storageDriver(factory).buildStore()
            val failed = RecordedTurn("new fixture input", "new fixture reply ".repeat(3000), "plan", turnId = "new-turn",
                forModel = "new quoted fixture ".repeat(3000), usage = listOf(SideUsage("review", "review-model", Usage(13, 5))))
            try {
                val thread = runtime.startThread(ThreadOptions(threadId = "target"))
                thread.record(RecordedTurn("old fixture input", "old fixture reply", "plan", turnId = "old-turn",
                    forModel = "old quoted fixture", usage = listOf(SideUsage("review", "review-model", Usage(7, 2)))))
                val before = (runtime as DefaultThreadRuntime).logs.logs.open("target")!!
                assertEquals(1L, before.read(UsageProjection) { it.total.requests })
                val rows = AtomicInteger()
                faults.hook = { table, _ -> if (table == "records" && rows.incrementAndGet() == 3) error("review atomic loss") }
                assertTrue(runCatching { thread.record(failed) }.isFailure)
                assertEquals(1L, before.read(UsageProjection) { it.total.requests })
                assertEquals(listOf("old-turn"), before.read(RunsProjection) { it.spans.map { s -> s.turn } })
                assertEquals(1, before.read(HistoryProjection) { it.nodes.count { n -> n.origin == MessageOrigin.EXTERNAL } })
            } finally { runtime.closeAndJoin() }
            val reopened = AgentRuntimeBuilder.create().storage(root).storageDriver(factory).buildStore()
            try {
                val thread = reopened.resumeThread("target")
                val log = (reopened as DefaultThreadRuntime).logs.logs.open("target")!!
                assertEquals(1L, log.read(UsageProjection) { it.total.requests })
                assertEquals(TurnStatus.COMPLETED, thread.record(failed).status)
                assertEquals(TurnStatus.COMPLETED, thread.record(failed).status)
                assertEquals(2L, log.read(UsageProjection) { it.total.requests })
                assertEquals(listOf("old-turn", "new-turn"), log.read(RunsProjection) { it.spans.map { s -> s.turn } })
                assertEquals(2, log.read(HistoryProjection) { it.nodes.count { n -> n.origin == MessageOrigin.EXTERNAL } })
            } finally { reopened.closeAndJoin(); root.deleteRecursively() }
        }
    }
}
