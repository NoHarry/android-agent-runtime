package cc.noharry.agent.kit.board

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WorkStatus
import cc.noharry.agent.store.WriteAuthority
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BoardAndMailboxTest {
    @Test
    fun taskLifecycleAndOptimisticVersionClaimYieldSingleWinner() = runTest {
        val store = MemorySessionStore()
        val treeId = TreeId("tree-board-1")
        store.createTree(CreateTreeRequest(treeId, SessionId("s-root"), createdAtEpochMillis = 100L))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val authority = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val service = BoardService(store, BoardService.directStoreSubmitter(store, { authority }, { 200L }), clock = { 200L })

        val created = assertIs<BoardMutationResult.Applied>(
            service.createTask(treeId, "t-1", "Implement compaction", "3-tier compaction", createdBy = "coordinator"),
        )
        assertEquals(BoardTaskStatus.OPEN, created.snapshot.tasks["t-1"]?.status)
        assertEquals(1L, created.snapshot.tasks["t-1"]?.version)

        val winner = assertIs<BoardClaimResult.Claimed>(
            service.claimTask(treeId, "t-1", claimant = "worker-a", expectedVersion = 1L),
        )
        assertEquals("worker-a", winner.task.assignee)
        assertEquals(BoardTaskStatus.IN_PROGRESS, winner.task.status)
        assertEquals(2L, winner.task.version)

        // Competing claimant with stale expectedVersion gets deterministic TASK_ALREADY_CLAIMED.
        val loser = assertIs<BoardClaimResult.AlreadyClaimed>(
            service.claimTask(treeId, "t-1", claimant = "worker-b", expectedVersion = 1L),
        )
        assertEquals(BoardClaimResult.CODE_TASK_ALREADY_CLAIMED, loser.code)
        assertEquals("worker-a", loser.currentAssignee)
        assertEquals(2L, loser.currentVersion)

        val done = assertIs<BoardMutationResult.Applied>(
            service.updateTask(treeId, "t-1", actor = "worker-a", expectedVersion = 2L, status = BoardTaskStatus.DONE, notes = "Verified"),
        )
        assertEquals(BoardTaskStatus.DONE, done.snapshot.tasks["t-1"]?.status)
        assertEquals(3L, done.snapshot.tasks["t-1"]?.version)
        lease.release()
    }

    @Test
    fun concurrentClaimRaceResolvesCommitConflictToAlreadyClaimed() = runTest {
        val store = MemorySessionStore()
        val treeId = TreeId("tree-board-race")
        store.createTree(CreateTreeRequest(treeId, SessionId("s-root"), createdAtEpochMillis = 10L))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val authority = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val baseSubmitter = BoardService.directStoreSubmitter(store, { authority }, { 20L })
        val direct = BoardService(store, baseSubmitter, clock = { 20L })
        direct.createTask(treeId, "t-race", "Claim race", createdBy = "lead")

        // Simulate worker-a winning the commit right before worker-b submits with stale headSeq.
        var injected = false
        val racingSubmitter = ExtensionContributionSubmitter { tid, contrib, expectedHead ->
            if (!injected) {
                injected = true
                assertIs<BoardClaimResult.Claimed>(direct.claimTask(tid, "t-race", claimant = "worker-a", expectedVersion = 1L))
            }
            baseSubmitter.submit(tid, contrib, expectedHead)
        }
        val racingService = BoardService(store, racingSubmitter, clock = { 25L })
        val lost = assertIs<BoardClaimResult.AlreadyClaimed>(
            racingService.claimTask(treeId, "t-race", claimant = "worker-b", expectedVersion = 1L),
        )
        assertEquals("worker-a", lost.currentAssignee)
        assertEquals(BoardClaimResult.CODE_TASK_ALREADY_CLAIMED, lost.code)
        lease.release()
    }

    @Test
    fun directedMailboxEnqueuesAtomicWakeupWorkAndSupportsAck() = runTest {
        val store = MemorySessionStore()
        val treeId = TreeId("tree-mail-1")
        store.createTree(CreateTreeRequest(treeId, SessionId("s-root"), createdAtEpochMillis = 10L))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val authority = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val service = BoardService(store, BoardService.directStoreSubmitter(store, { authority }, { 50L }), clock = { 50L })

        service.postMail(treeId, "m-1", from = "worker-a", to = "worker-b", topic = "handoff", body = "Ready for review", targetStream = "session-b")
        service.postMail(treeId, "m-2", from = "lead", to = null, topic = "broadcast", body = "Freeze starts now")

        val pendingWork = store.listPendingWork(treeId, StreamId("session-b"))
        assertEquals(1, pendingWork.size)
        assertEquals(BoardNamespaces.MAILBOX_WAKEUP_KIND, pendingWork.single().kind)
        assertEquals(WorkStatus.PENDING, pendingWork.single().status)

        val beforeAck = service.snapshot(treeId)
        assertEquals(2, beforeAck.unreadMailFor("worker-b").size)
        assertEquals(1, beforeAck.unreadMailFor("worker-c").size)

        service.ackMail(treeId, "m-1", actor = "worker-b")
        val afterAck = service.snapshot(treeId)
        assertEquals(1, afterAck.unreadMailFor("worker-b").size)
        assertTrue("worker-b" in afterAck.mail.first { it.mailId == "m-1" }.ackedBy)
        lease.release()
    }
}
