@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.subagent

import cc.noharry.agent.Usage
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.runtime.session.SessionDirectory
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.runtime.session.RecordRedactor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SubagentCoordinatorTest {
    @Test
    fun spawnIsAtomicAndMonotonicChildIdsAreNeverReusedAcrossRestarts() = runTest {
        val store = MemorySessionStore()
        var clock = 1000L
        fun newHarness(): Triple<TreeCoordinator, SessionDirectory, SubagentCoordinator> {
            val c = TreeCoordinator(store, RecordRedactor(), backgroundScope, nowMillis = { ++clock })
            val d = SessionDirectory(c)
            return Triple(c, d, SubagentCoordinator(c, d))
        }

        val (c1, d1, sub1) = newHarness()
        val root = d1.createSession(SessionOptions(sessionId = SessionId("s-parent"), workspaceId = "ws1"))
        val treeId = TreeId(root.id.value)

        val child1 = sub1.spawnChild(SubagentSpawnRequest(treeId, root.id, "call-1", "task 1"))
        assertEquals("sub-1", child1.localId)
        assertEquals(root.id, d1.openSession(child1.childSessionId).parentSessionId)
        assertEquals(1, store.listPendingWork(treeId, StreamId.forSession(child1.childSessionId)).size)

        val settled = sub1.settleChild(SubagentSettleRequest(treeId, root.id, child1.childSessionId, SubagentReportStatus.COMPLETED, "ok"))
        sub1.claimPendingReports(treeId, root.id, "call-wait", TurnId("t1"), "sp1")
        assertTrue(sub1.acknowledgeDelivery(treeId, root.id, settled.reportKey, "call-wait", TurnId("t1"), "sp1", reportTurnCreated = true))
        c1.quiesceAll()

        // Simulate restart with fresh coordinator & subagent coordinator on same store
        val (c2, _, sub2) = newHarness()
        val child2 = sub2.spawnChild(SubagentSpawnRequest(treeId, root.id, "call-2", "task 2"))
        assertEquals("sub-2", child2.localId)
        sub2.cancelChild(treeId, root.id, child2.childSessionId, "user aborted")
        val child3 = sub2.spawnChild(SubagentSpawnRequest(treeId, root.id, "call-3", "task 3"))
        assertEquals("sub-3", child3.localId)
        c2.quiesceAll()
    }

    @Test
    fun claimDoesNotConsumeEnforcesExactCoordsPreTurnGuardAndIdempotentAck() = runTest {
        val store = MemorySessionStore()
        var clock = 2000L
        val c1 = TreeCoordinator(store, RecordRedactor(), backgroundScope, nowMillis = { ++clock })
        val d1 = SessionDirectory(c1)
        val sub1 = SubagentCoordinator(c1, d1)
        val root = d1.createSession(SessionOptions(sessionId = SessionId("s-claim")))
        val treeId = TreeId(root.id.value)

        val child = sub1.spawnChild(SubagentSpawnRequest(treeId, root.id, "call-s", "work"))
        val report = sub1.settleChild(
            SubagentSettleRequest(treeId, root.id, child.childSessionId, SubagentReportStatus.COMPLETED, "done", usage = Usage(12, 8)),
        )
        assertEquals(0, store.listPendingWork(treeId, StreamId.forSession(child.childSessionId)).size)

        val claimed1 = sub1.claimPendingReports(treeId, root.id, "call-a", TurnId("t1"), "sp1")
        assertEquals(listOf(report.reportKey), claimed1.map { it.reportKey })
        // Claim != Consume: report still visible as pending
        assertEquals(1, sub1.inspectPendingReports(treeId, root.id).size)

        // Pre-turn guard throws and does NOT consume
        assertFailsWith<IllegalStateException> {
            sub1.acknowledgeDelivery(treeId, root.id, report.reportKey, "call-a", TurnId("t1"), "sp1", reportTurnCreated = false)
        }
        // Mismatched callId / turnId / spanId returns false and does NOT consume
        assertFalse(sub1.acknowledgeDelivery(treeId, root.id, report.reportKey, "wrong-call", TurnId("t1"), "sp1", reportTurnCreated = true))
        assertFalse(sub1.acknowledgeDelivery(treeId, root.id, report.reportKey, "call-a", TurnId("t2"), "sp1", reportTurnCreated = true))
        assertFalse(sub1.acknowledgeDelivery(treeId, root.id, report.reportKey, "call-a", TurnId("t1"), "sp2", reportTurnCreated = true))
        assertEquals(1, sub1.inspectPendingReports(treeId, root.id).size)
        c1.quiesceAll()

        // Crash & restart -> new turn reclaims the still-undelivered report and acknowledges validly
        val c2 = TreeCoordinator(store, RecordRedactor(), backgroundScope, nowMillis = { ++clock })
        val sub2 = SubagentCoordinator(c2, SessionDirectory(c2))
        val reclaimed = sub2.claimPendingReports(treeId, root.id, "call-b", TurnId("t2"), "sp2")
        assertEquals(1, reclaimed.size)
        assertTrue(sub2.acknowledgeDelivery(treeId, root.id, report.reportKey, "call-b", TurnId("t2"), "sp2", reportTurnCreated = true))
        assertTrue(sub2.acknowledgeDelivery(treeId, root.id, report.reportKey, "call-b", TurnId("t2"), "sp2", reportTurnCreated = true))
        assertTrue(sub2.inspectPendingReports(treeId, root.id).isEmpty())
        c2.quiesceAll()
    }

    @Test
    fun stalledReportIsolatedFromTerminalAndEnforcesHostVsModelRedactionSplit() = runTest {
        val store = MemorySessionStore()
        val redactor = RecordRedactor()
        redactor.register { listOf("registered-secret-777") }
        val coordinator = TreeCoordinator(store, redactor, backgroundScope, nowMillis = { 3000L })
        val dir = SessionDirectory(coordinator)
        val sub = SubagentCoordinator(coordinator, dir, maxSubagentDepth = 2)
        val root = dir.createSession(SessionOptions(sessionId = SessionId("s-stall")))
        val treeId = TreeId(root.id.value)

        val child = sub.spawnChild(SubagentSpawnRequest(treeId, root.id, "call-1", "scan"))
        val raw = "token=Bearer hdr-secret-555 reg=registered-secret-777"
        val stall = sub.recordChildStall(SubagentStallRequest(treeId, root.id, child.childSessionId, stallIndex = 1, rawOutput = raw))
        val done = sub.settleChild(SubagentSettleRequest(treeId, root.id, child.childSessionId, SubagentReportStatus.COMPLETED, raw))

        assertFalse(stall.reportKey == done.reportKey)
        assertTrue("Bearer hdr-secret-555" in done.modelPayload)
        assertFalse("registered-secret-777" in done.modelPayload)
        assertFalse("hdr-secret-555" in done.hostSummary)
        assertFalse("registered-secret-777" in done.hostSummary)

        val claimed = sub.claimPendingReports(treeId, root.id, "c-ack", TurnId("t1"), "sp1")
        assertEquals(2, claimed.size)
        assertTrue(sub.acknowledgeDelivery(treeId, root.id, stall.reportKey, "c-ack", TurnId("t1"), "sp1", reportTurnCreated = true))
        val remaining = sub.inspectPendingReports(treeId, root.id)
        assertEquals(listOf(done.reportKey), remaining.map { it.reportKey })
        coordinator.quiesceAll()
    }

    @Test
    fun cancelPersistsReadOnlyInspectNeverLocksAndAncestorDeletionBlocked() = runTest {
        val store = MemorySessionStore()
        val coordinator = TreeCoordinator(store, RecordRedactor(), backgroundScope, nowMillis = { 4000L })
        val dir = SessionDirectory(coordinator)
        val sub = SubagentCoordinator(coordinator, dir, maxSubagentDepth = 2)
        val root = dir.createSession(SessionOptions(sessionId = SessionId("s-anc")))
        val treeId = TreeId(root.id.value)

        val child = sub.spawnChild(SubagentSpawnRequest(treeId, root.id, "c1", "child"))
        val grand = sub.spawnChild(SubagentSpawnRequest(treeId, child.childSessionId, "c2", "grand"))

        // Ancestor deletion guard blocks self, parent, and grandparent deletion
        assertFailsWith<IllegalStateException> { sub.assertCanDelete(root.id, child.childSessionId) }
        assertFailsWith<IllegalStateException> { sub.assertCanDelete(root.id, grand.childSessionId) }
        assertFailsWith<IllegalStateException> { dir.deleteSession(root.id, callerSessionId = grand.childSessionId) }

        val cancelled = sub.cancelChild(treeId, root.id, child.childSessionId, "aborted")
        assertEquals(SubagentReportStatus.CANCELLED, cancelled.status)
        assertEquals(cancelled.reportKey, sub.cancelChild(treeId, root.id, child.childSessionId, "again").reportKey)
        assertTrue(sub.isChildSettled(treeId, root.id, child.childSessionId))
        assertEquals(0, coordinator.activeTreeCount())

        // External lease held -> read-only inspectPendingReports still succeeds lock-free!
        val externalLease = assertIs<AcquireResult.Acquired>(store.acquire(treeId, "other-owner")).lease
        assertEquals(1, sub.inspectPendingReports(treeId, root.id).size)
        externalLease.release()
        coordinator.quiesceAll()
    }
}
