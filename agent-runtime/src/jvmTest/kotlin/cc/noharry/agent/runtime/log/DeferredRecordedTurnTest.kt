@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
package cc.noharry.agent.runtime.log

import cc.noharry.agent.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.UsageProjection
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DeferredRecordedTurnTest {
    @Test fun anAtomicRecordedGroupRollsBackDrainedUsageAndRunSnapshotsAndCanBeRetriedOnce() = runBlocking {
        for (driver in listOf(MemoryDriver, JdbcDriver)) for (failAt in listOf(1, 4)) {
            val root = driver.newRoot()
            val faults = MutableFaults()
            val runtime = AgentRuntimeBuilder.create().storage(root).storageDriver(driver.factory(faults)).buildStore()
            try {
                val thread = runtime.startThread(ThreadOptions(threadId = "target"))
                val armed = AtomicBoolean(true)
                val rows = AtomicInteger()
                faults.hook = { table, _ ->
                    if (table == "records" && rows.incrementAndGet() == failAt && armed.getAndSet(false)) error("fixture F8 loss")
                }
                val turn = RecordedTurn("fixture input", "fixture reply ".repeat(4000), "plan",
                    forModel = "fixture quoted ".repeat(4000), turnId = "stable",
                    usage = listOf(SideUsage("fixture.side", "fixture-model", Usage(7, 3))))
                assertTrue(runCatching { thread.record(turn) }.isFailure)
                val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open("target"))
                assertEquals(0L, log.read(UsageProjection) { it.total.requests })
                assertTrue(log.read(RunsProjection) { it.spans.isEmpty() })
                assertTrue(log.read(HistoryProjection) { it.nodes.isEmpty() })
                val result = thread.record(turn)
                assertEquals(TurnStatus.COMPLETED, result.status)
                assertEquals(result, thread.record(turn))
                assertEquals(1L, log.read(UsageProjection) { it.total.requests })
                assertEquals(1, log.read(RunsProjection) { it.spans.size })
                assertEquals(1, log.read(HistoryProjection) { it.nodes.count { node -> node.origin == MessageOrigin.EXTERNAL } })
            } finally { runtime.closeAndJoin(); root.deleteRecursively() }
        }
    }
}
