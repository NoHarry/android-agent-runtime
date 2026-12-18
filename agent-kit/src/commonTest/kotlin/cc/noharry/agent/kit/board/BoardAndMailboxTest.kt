package cc.noharry.agent.kit.board

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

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
        assertEquals(service.fullReplaySnapshot(treeId), service.snapshot(treeId))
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
    fun mailboxLeavesZeroDanglingWorkItemsAndSupportsAck() = runTest {
        val store = MemorySessionStore()
        val treeId = TreeId("tree-mail-1")
        store.createTree(CreateTreeRequest(treeId, SessionId("s-root"), createdAtEpochMillis = 10L))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val authority = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val service = BoardService(store, BoardService.directStoreSubmitter(store, { authority }, { 50L }), clock = { 50L })

        service.postMail(treeId, "m-1", from = "worker-a", to = "worker-b", topic = "handoff", body = "Ready for review", targetStream = "session-b")
        service.postMail(treeId, "m-2", from = "lead", to = null, topic = "broadcast", body = "Freeze starts now")

        assertTrue(store.listPendingWork(treeId, StreamId("session-b")).isEmpty(), "Unified board wakeups must not leave dangling mailbox_wakeup work items")
        val beforeAck = service.snapshot(treeId)
        assertEquals(2, beforeAck.unreadMailFor("worker-b").size)
        assertEquals(1, beforeAck.unreadMailFor("worker-c").size)

        service.ackMail(treeId, "m-1", actor = "worker-b")
        val afterAck = service.snapshot(treeId)
        assertEquals(1, afterAck.unreadMailFor("worker-b").size)
        assertTrue("worker-b" in afterAck.mail.first { it.mailId == "m-1" }.ackedBy)
        assertEquals(service.fullReplaySnapshot(treeId), afterAck)
        lease.release()
    }

    @Test
    fun unifiedBoardMessagesMentionsAndDirectedVisibility() = runTest {
        var now = 1_000L
        val store = MemorySessionStore()
        val treeId = TreeId("tree-unified-msg")
        store.createTree(CreateTreeRequest(treeId, SessionId("s-root"), createdAtEpochMillis = now))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val service = BoardService(store, BoardService.directStoreSubmitter(store, { auth }, { now }), clock = { now })

        service.registerMember(treeId, BoardMemberRecord("m-w1", "worker-1", "WORKER", "s-root:sub-1", "ws-1"))
        service.registerMember(treeId, BoardMemberRecord("m-v1", "verifier", "VERIFIER", "s-root:sub-2"))
        service.registerMember(treeId, BoardMemberRecord("m-e1", "explorer", "EXPLORER", "s-root:sub-3"))

        now += 100L
        val posted = assertIs<BoardMutationResult.Applied>(
            service.postMessage(treeId, fromMemberId = "m-w1", body = "@verifier @worker-1 please check"),
        )
        val msg1 = posted.snapshot.messages.single()
        assertEquals(listOf("m-v1"), msg1.mentions)
        assertFalse(msg1.matchesWakeupFor("m-w1", mentionsOnly = false))
        assertTrue(msg1.matchesWakeupFor("m-v1", mentionsOnly = true))

        now += 100L
        service.postMessage(treeId, fromMemberId = "m-w1", body = "secret handoff", directedTo = "verifier")
        val afterDirect = service.snapshot(treeId)
        assertEquals(2, afterDirect.visibleMessagesFor("m-v1").size)
        assertEquals(1, afterDirect.visibleMessagesFor("m-e1").size)
        assertEquals(service.fullReplaySnapshot(treeId), afterDirect)
        lease.release()
    }

    @Test
    fun unifiedBoardMemberLifecycleCasWakesAndCacheEviction() = runTest {
        var now = 1_000L
        val store = MemorySessionStore()
        val treeId = TreeId("tree-unified-wake")
        store.createTree(CreateTreeRequest(treeId, SessionId("s-root"), createdAtEpochMillis = now))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val service = BoardService(store, BoardService.directStoreSubmitter(store, { auth }, { now }), clock = { now })

        service.registerMember(treeId, BoardMemberRecord("m-v1", "verifier", "VERIFIER", "s-root:sub-2"))
        service.registerMember(treeId, BoardMemberRecord("m-e1", "explorer", "EXPLORER", "s-root:sub-3"))
        val parkRes = assertIs<BoardMutationResult.Applied>(
            service.parkMember(treeId, "m-v1", generation = 1L, parkedSinceSeq = service.snapshot(treeId).headSeq, mentionsOnly = true, turnId = "t-1"),
        )
        assertEquals(BoardMemberState.PARKED, parkRes.snapshot.members["m-v1"]?.state)

        val posted = assertIs<BoardMutationResult.Applied>(service.postMessage(treeId, fromMemberId = "m-e1", body = "@verifier go"))
        val msgSeq = posted.snapshot.messages.single().seq
        val staleWake = assertIs<BoardMutationResult.Rejected>(
            service.reserveWake(treeId, "w-stale", "m-v1", 1L, 3L, posted.headSeq, listOf(msgSeq), expectedHeadSeq = 1L, operationId = "op-stale"),
        )
        assertEquals("BOARD_CONFLICT", staleWake.code)
        val reserved = assertIs<BoardMutationResult.Applied>(
            service.reserveWake(treeId, "w-1", "m-v1", 1L, 3L, posted.headSeq, listOf(msgSeq), expectedHeadSeq = posted.headSeq),
        )
        assertEquals(BoardMemberState.READY, reserved.snapshot.members["m-v1"]?.state)
        assertIs<BoardMutationResult.Applied>(service.completeWake(treeId, "w-1", "m-v1", 1L, turnId = "t-2"))
        assertIs<BoardMutationResult.Applied>(service.closeMember(treeId, "m-e1", reason = "done"))

        val incremental = service.snapshot(treeId)
        assertEquals(service.fullReplaySnapshot(treeId), incremental)
        now += 5_000L
        service.evictIdleCaches(maxIdleMillis = 1_000L)
        assertEquals(incremental, service.snapshot(treeId))
        lease.release()
    }
}
