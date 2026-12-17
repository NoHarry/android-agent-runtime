package cc.noharry.agent.store

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/**
 * Reusable backend-agnostic contract suite for every [SessionStore] implementation.
 * Covers all 11 semantic invariants plus multi-coroutine contention and host/ingress semantics.
 */
@ExperimentalAgentRuntimeApi
abstract class SessionStoreConformanceTest {
    protected abstract suspend fun createStore(): SessionStore

    private suspend fun withStore(block: suspend (SessionStore) -> Unit) {
        val store = createStore()
        try {
            block(store)
        } finally {
            store.close()
        }
    }

    private suspend fun SessionStore.createBasicTree(
        treeId: String = "tree-1",
        sessionId: String = "sess-1",
        alias: String? = null,
        workspaceId: String? = "ws-1",
        title: String? = null,
        userTitleSet: Boolean = false,
        pinned: Boolean = false,
        createdAt: Long = 100L,
    ): TreeId {
        val tid = TreeId(treeId)
        val created = createTree(
            CreateTreeRequest(tid, SessionId(sessionId), alias, workspaceId, title, userTitleSet, pinned, createdAt),
        )
        assertIs<CreateTreeResult.Created>(created)
        return tid
    }

    @Test
    fun invariant1_activeOnlyLeaseOwnershipAndNonBlockingReads() = runTest {
        withStore { store ->
            val treeId = store.createBasicTree()
            val sid = SessionId("sess-1")
            val stream = StreamId.forSession(sid)

            val lease1 = assertIs<AcquireResult.Acquired>(store.acquire(treeId, "worker-A")).lease
            assertEquals(1L, lease1.epoch)
            val busy = assertIs<AcquireResult.Busy>(store.acquire(treeId, "worker-B"))
            assertEquals("worker-A", busy.holderHint)

            // Listing and reading never acquire a lease and succeed while held.
            assertEquals(1, store.listSessions().items.size)
            assertNotNull(store.getSummary(sid))
            assertEquals(emptyList(), store.loadEvents(treeId, stream))
            assertNull(store.readEvent(treeId, stream, 1L))
            assertEquals(emptyList(), store.listPendingWork(treeId))

            lease1.release()
            val lease2 = assertIs<AcquireResult.Acquired>(store.acquire(treeId, "worker-B")).lease
            assertEquals(2L, lease2.epoch)

            // Stale release must be idempotent and never revoke lease2.
            lease1.release()
            assertIs<AcquireResult.Busy>(store.acquire(treeId, "worker-C"))
            lease2.release()
        }
    }

    @Test
    fun invariant2_monotonicEpochFencingRejectsStaleOwners() = runTest {
        withStore { store ->
            val tree1 = store.createBasicTree("tree-1", "sess-1")
            val tree2 = store.createBasicTree("tree-2", "sess-2")
            val stream = StreamId("sess-1")

            val lease1 = assertIs<AcquireResult.Acquired>(store.acquire(tree1, "w1")).lease
            lease1.release()
            val afterRelease = store.commit(
                tree1,
                SessionChange(OperationId("op-rel"), "d0", WriteAuthority.TreeOwner(tree1, lease1.epoch)),
            )
            assertEquals(CommitResult.StaleEpoch(1L), afterRelease)

            val lease2 = assertIs<AcquireResult.Acquired>(store.acquire(tree1, "w2")).lease
            assertEquals(2L, lease2.epoch)
            val staleCommit = store.commit(
                tree1,
                SessionChange(OperationId("op-stale"), "d1", WriteAuthority.TreeOwner(tree1, lease1.epoch)),
            )
            assertEquals(CommitResult.StaleEpoch(2L), staleCommit)

            val staleStage = store.stageObjectChunk(
                tree1, WriteAuthority.TreeOwner(tree1, lease1.epoch), stream, ObjectId("obj-1"), 0, byteArrayOf(1, 2),
            )
            assertEquals(StageChunkResult.StaleEpoch(2L), staleStage)

            val wrongTree = store.commit(
                tree1,
                SessionChange(OperationId("op-wrong"), "d2", WriteAuthority.TreeOwner(tree2, lease2.epoch)),
            )
            assertIs<CommitResult.Conflict>(wrongTree)
            lease2.release()
        }
    }

    @Test
    fun invariant3_idempotentReceiptsAndDigestConflict() = runTest {
        withStore { store ->
            val tree = store.createBasicTree()
            val stream = StreamId("sess-1")
            val lease = assertIs<AcquireResult.Acquired>(store.acquire(tree)).lease
            val auth = WriteAuthority.TreeOwner(tree, lease.epoch)
            val change = SessionChange(
                operationId = OperationId("op-1"),
                inputDigest = "digest-A",
                authority = auth,
                expectedHeads = mapOf(stream to 0L),
                events = listOf(PendingEvent(stream, "turn.started", "{}", TurnId("t1"), "sp1", 200L)),
                committedAtEpochMillis = 200L,
            )

            val first = assertIs<CommitResult.Committed>(store.commit(tree, change))
            assertEquals(1L, first.treeRevision)
            assertEquals(mapOf(stream to 1L), first.assignedSeqs)
            assertEquals(first.receipt, store.receipt(tree, OperationId("op-1")))

            // Same op + same digest returns Duplicate even though head has moved past expectedHeads=0.
            val dup = assertIs<CommitResult.Duplicate>(store.commit(tree, change))
            assertEquals(first.receipt, dup.receipt)
            assertEquals(1, store.loadEvents(tree, stream).size)

            // Same op + different digest returns Conflict without mutating state.
            val mismatch = store.commit(tree, change.copy(inputDigest = "digest-B"))
            assertIs<CommitResult.Conflict>(mismatch)
            assertEquals(1, store.loadEvents(tree, stream).size)
            lease.release()
        }
    }

    @Test
    fun invariant4_expectedHeadsCheckAndContiguousSequences() = runTest {
        withStore { store ->
            val tree = store.createBasicTree()
            val stream = StreamId("sess-1")
            val lease = assertIs<AcquireResult.Acquired>(store.acquire(tree)).lease
            val auth = WriteAuthority.TreeOwner(tree, lease.epoch)

            val first = assertIs<CommitResult.Committed>(
                store.commit(
                    tree,
                    SessionChange(
                        OperationId("op-batch"), "d1", auth, expectedHeads = mapOf(stream to 0L),
                        events = listOf(
                            PendingEvent(stream, "e1", "{\"n\":1}", TurnId("t1"), null, 10L),
                            PendingEvent(stream, "e2", "{\"n\":2}", TurnId("t1"), null, 11L),
                            PendingEvent(stream, "e3", "{\"n\":3}", TurnId("t1"), null, 12L),
                        ),
                        committedAtEpochMillis = 12L,
                    ),
                ),
            )
            assertEquals(mapOf(stream to 3L), first.assignedSeqs)
            assertEquals(listOf(1L, 2L, 3L), store.loadEvents(tree, stream).map { it.seq })

            val staleHead = store.commit(
                tree,
                SessionChange(
                    OperationId("op-bad-head"), "d2", auth, expectedHeads = mapOf(stream to 2L),
                    events = listOf(PendingEvent(stream, "e4", "{}", TurnId("t2"), null, 20L)),
                    work = listOf(WorkChange.Enqueue(DeliveryId("w-rollback"), stream, "job", "{}", 20L)),
                ),
            )
            assertIs<CommitResult.Conflict>(staleHead)
            assertEquals(3, store.loadEvents(tree, stream).size)
            assertTrue(store.listPendingWork(tree).isEmpty())
            assertNull(store.receipt(tree, OperationId("op-bad-head")))
            lease.release()
        }
    }

    @Test
    fun invariant5_atomicParentSpawnChildCreationAndRollback() = runTest {
        withStore { store ->
            val tree = store.createBasicTree("tree-1", "parent-1", workspaceId = "ws-1")
            val parentId = SessionId("parent-1")
            val childId = SessionId("child-1")
            val parentStream = StreamId.forSession(parentId)
            val childStream = StreamId.forSession(childId)
            val lease = assertIs<AcquireResult.Acquired>(store.acquire(tree)).lease
            val auth = WriteAuthority.TreeOwner(tree, lease.epoch)

            val spawn = SessionChange(
                OperationId("op-spawn"), "spawn-1", auth,
                expectedHeads = mapOf(parentStream to 0L, childStream to 0L),
                events = listOf(
                    PendingEvent(parentStream, "session.spawned", "{\"child\":\"child-1\"}", TurnId("t1"), null, 300L),
                    PendingEvent(childStream, "session.created", "{\"parent\":\"parent-1\"}", null, null, 300L),
                ),
                work = listOf(WorkChange.Enqueue(DeliveryId("run-child-1"), childStream, "subagent.run", "{}", 300L)),
                summaryPatch = SummaryPatch(
                    sessionId = parentId, updatedAtEpochMillis = 300L,
                    createdSessions = listOf(NewSessionSummary(childId, parentId, workspaceId = "ws-1", title = "Worker", createdAtEpochMillis = 300L)),
                ),
                committedAtEpochMillis = 300L,
            )
            val committed = assertIs<CommitResult.Committed>(store.commit(tree, spawn))
            assertEquals(1L, committed.treeRevision)
            assertEquals(mapOf(parentStream to 1L, childStream to 1L), committed.assignedSeqs)
            assertEquals(parentId, store.getSummary(childId)?.parentSessionId)
            assertEquals(1L, store.getSummary(childId)?.headSeq)
            assertEquals(1, store.listPendingWork(tree, childStream).size)

            val dupChild = SessionChange(
                OperationId("op-bad-spawn"), "spawn-bad", auth, expectedHeads = mapOf(parentStream to 1L),
                events = listOf(PendingEvent(parentStream, "session.spawned", "{}", TurnId("t1"), null, 400L)),
                summaryPatch = SummaryPatch(createdSessions = listOf(NewSessionSummary(childId, parentId, createdAtEpochMillis = 400L))),
            )
            assertIs<CommitResult.Conflict>(store.commit(tree, dupChild))
            assertEquals(1, store.loadEvents(tree, parentStream).size)
            lease.release()
        }
    }

    @Test
    fun invariant6_atomicChildFinishAndParentSettlement() = runTest {
        withStore { store ->
            val tree = store.createBasicTree("tree-1", "parent-1")
            val parentId = SessionId("parent-1")
            val childId = SessionId("child-1")
            val parentStream = StreamId.forSession(parentId)
            val childStream = StreamId.forSession(childId)
            val lease = assertIs<AcquireResult.Acquired>(store.acquire(tree)).lease
            val auth = WriteAuthority.TreeOwner(tree, lease.epoch)

            val spawn = SessionChange(
                OperationId("op-spawn"), "d1", auth,
                events = listOf(PendingEvent(childStream, "session.created", "{}", null, null, 100L)),
                work = listOf(WorkChange.Enqueue(DeliveryId("child-exec"), childStream, "subagent.run", "{}", 100L)),
                summaryPatch = SummaryPatch(createdSessions = listOf(NewSessionSummary(childId, parentId, createdAtEpochMillis = 100L))),
                committedAtEpochMillis = 100L,
            )
            assertIs<CommitResult.Committed>(store.commit(tree, spawn))

            val settleChange = SessionChange(
                OperationId("op-settle"), "d2", auth, expectedHeads = mapOf(childStream to 1L, parentStream to 0L),
                events = listOf(
                    PendingEvent(childStream, "turn.completed", "{\"ok\":true}", TurnId("ct1"), null, 250L),
                    PendingEvent(parentStream, "subagent.settled", "{\"child\":\"child-1\"}", null, null, 250L),
                ),
                work = listOf(
                    WorkChange.Complete(DeliveryId("child-exec"), recordedAtEpochMillis = 250L),
                    WorkChange.Enqueue(DeliveryId("parent-notify"), parentStream, "subagent.report", "{}", 250L),
                ),
                summaryPatch = SummaryPatch(
                    sessionId = childId, updatedAtEpochMillis = 250L,
                    additionalPatches = listOf(SummaryPatch(sessionId = parentId, updatedAtEpochMillis = 250L)),
                ),
                committedAtEpochMillis = 250L,
            )
            val settle = assertIs<CommitResult.Committed>(store.commit(tree, settleChange))
            assertEquals(2L, settle.treeRevision)
            assertEquals(2L, store.getSummary(childId)?.headSeq)
            assertEquals(1L, store.getSummary(parentId)?.headSeq)
            assertEquals(listOf(DeliveryId("parent-notify")), store.listPendingWork(tree).map { it.deliveryId })
            lease.release()
        }
    }

    @Test
    fun invariant7_workLifecycleClaimDoesNotConsume() = runTest {
        withStore { store ->
            val tree = store.createBasicTree()
            val stream = StreamId("sess-1")
            val delivery = DeliveryId("deliv-1")
            val lease = assertIs<AcquireResult.Acquired>(store.acquire(tree)).lease
            val auth = WriteAuthority.TreeOwner(tree, lease.epoch)

            assertIs<CommitResult.Committed>(
                store.commit(tree, SessionChange(OperationId("w1"), "d1", auth, work = listOf(WorkChange.Enqueue(delivery, stream, "reminder", "{}", 10L)))),
            )
            assertEquals(WorkStatus.PENDING, store.listPendingWork(tree).single().status)

            // Claiming must NOT consume the item; it stays in listPendingWork as CLAIMED.
            assertIs<CommitResult.Committed>(
                store.commit(tree, SessionChange(OperationId("w2"), "d2", auth, work = listOf(WorkChange.Claim(delivery, "tok-1", "worker-1", 20L)))),
            )
            val claimed = store.listPendingWork(tree).single()
            assertEquals(WorkStatus.CLAIMED, claimed.status)
            assertEquals("tok-1", claimed.claimToken)

            // Wrong claim token cannot consume.
            assertIs<CommitResult.Conflict>(
                store.commit(tree, SessionChange(OperationId("w-bad"), "db", auth, work = listOf(WorkChange.Consume(delivery, "wrong-tok", 25L)))),
            )
            assertEquals(1, store.listPendingWork(tree).size)

            // Explicit Consume removes from pending work; double Consume fails; Complete finishes lifecycle.
            assertIs<CommitResult.Committed>(
                store.commit(tree, SessionChange(OperationId("w3"), "d3", auth, work = listOf(WorkChange.Consume(delivery, "tok-1", 30L)))),
            )
            assertTrue(store.listPendingWork(tree).isEmpty())
            assertIs<CommitResult.Conflict>(
                store.commit(tree, SessionChange(OperationId("w-dup-consume"), "dc", auth, work = listOf(WorkChange.Consume(delivery, "tok-1", 35L)))),
            )
            assertIs<CommitResult.Committed>(
                store.commit(tree, SessionChange(OperationId("w4"), "d4", auth, work = listOf(WorkChange.Complete(delivery, recordedAtEpochMillis = 40L)))),
            )
            lease.release()
        }
    }

    @Test
    fun invariant8_userTitlePrecedenceOverAutoTitles() = runTest {
        withStore { store ->
            val tree = store.createBasicTree()
            val sid = SessionId("sess-1")
            val lease = assertIs<AcquireResult.Acquired>(store.acquire(tree)).lease
            val auth = WriteAuthority.TreeOwner(tree, lease.epoch)

            assertIs<CommitResult.Committed>(
                store.commit(tree, SessionChange(OperationId("t1"), "d1", auth, summaryPatch = SummaryPatch(sid, title = "Auto 1", titleIsUserSet = false))),
            )
            assertEquals("Auto 1", store.getSummary(sid)?.title)
            assertFalse(store.getSummary(sid)!!.userTitleSet)

            assertIs<CommitResult.Committed>(
                store.commit(tree, SessionChange(OperationId("t2"), "d2", auth, summaryPatch = SummaryPatch(sid, title = "User Title", titleIsUserSet = true))),
            )
            assertEquals("User Title", store.getSummary(sid)?.title)
            assertTrue(store.getSummary(sid)!!.userTitleSet)

            // Auto title must never overwrite user title.
            assertIs<CommitResult.Committed>(
                store.commit(tree, SessionChange(OperationId("t3"), "d3", auth, summaryPatch = SummaryPatch(sid, title = "Auto 2", titleIsUserSet = false))),
            )
            assertEquals("User Title", store.getSummary(sid)?.title)
            assertTrue(store.getSummary(sid)!!.userTitleSet)

            // User rename still succeeds.
            assertIs<CommitResult.Committed>(
                store.commit(tree, SessionChange(OperationId("t4"), "d4", auth, summaryPatch = SummaryPatch(sid, title = "User Renamed", titleIsUserSet = true))),
            )
            assertEquals("User Renamed", store.getSummary(sid)?.title)
            lease.release()
        }
    }

    @Test
    fun invariant9_treeDeletionTombstonesInvalidateOldHandleEvenWhenAliasRecreated() = runTest {
        withStore { store ->
            val oldTree = store.createBasicTree("tree-old", "sess-old", alias = "daily")
            val lease = assertIs<AcquireResult.Acquired>(store.acquire(oldTree, "w1")).lease
            assertIs<DeleteTreeResult.Busy>(store.deleteTree(oldTree, authority = null))
            assertIs<DeleteTreeResult.Deleted>(store.deleteTree(oldTree, WriteAuthority.TreeOwner(oldTree, lease.epoch), 500L))

            assertEquals(AcquireResult.Deleted, store.acquire(oldTree))
            assertIs<CommitResult.Conflict>(
                store.commit(oldTree, SessionChange(OperationId("after-del"), "d1", WriteAuthority.TreeOwner(oldTree, lease.epoch))),
            )
            assertEquals(CreateTreeResult.Tombstoned(oldTree), store.createTree(CreateTreeRequest(oldTree, SessionId("sess-old-2"))))
            assertNull(store.getSummary(SessionId("sess-old")))
            assertTrue(store.getSummary(SessionId("sess-old"), includeDeleted = true)?.deleted == true)

            // Recreating the same alias under a new tree succeeds while old tree stays tombstoned.
            val newTree = store.createBasicTree("tree-new", "sess-new", alias = "daily", createdAt = 600L)
            assertEquals(newTree, store.getSummary(SessionId("sess-new"))?.treeId)
            assertEquals(AcquireResult.Deleted, store.acquire(oldTree))
            assertEquals(listOf(SessionId("sess-new")), store.listSessions(SessionQuery(alias = "daily")).items.map { it.sessionId })
        }
    }

    @Test
    fun invariant10_streamScopedObjectsStagingPublicationAndIsolation() = runTest {
        withStore { store ->
            val treeA = store.createBasicTree("tree-a", "stream-a")
            val treeB = store.createBasicTree("tree-b", "stream-b")
            val streamA = StreamId("stream-a")
            val objStaged = ObjectId("obj-staged")
            val objInline = ObjectId("obj-inline")
            val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeA)).lease
            val auth = WriteAuthority.TreeOwner(treeA, lease.epoch)

            val part0 = "hello-".encodeToByteArray()
            val part1 = "world!".encodeToByteArray()
            val combined = part0 + part1
            assertIs<StageChunkResult.Staged>(store.stageObjectChunk(treeA, auth, streamA, objStaged, 0, part0))
            assertIs<StageChunkResult.Staged>(store.stageObjectChunk(treeA, auth, streamA, objStaged, 1, part1))
            assertNull(store.readObject(treeA, streamA, objStaged))

            val badObj = SessionChange(OperationId("bad-obj"), "d0", auth, objects = listOf(PendingObject.Staged(objStaged, streamA, "text/plain", 999L)))
            assertIs<CommitResult.Conflict>(store.commit(treeA, badObj))
            assertNull(store.readObject(treeA, streamA, objStaged))

            val inlineBytes = "inline-data".encodeToByteArray()
            val pub = SessionChange(
                OperationId("pub-obj"), "d1", auth,
                objects = listOf(
                    PendingObject.Staged(objStaged, streamA, "text/plain", combined.size.toLong()),
                    PendingObject.Inline(objInline, streamA, "application/octet-stream", inlineBytes),
                ),
            )
            assertEquals(2, assertIs<CommitResult.Committed>(store.commit(treeA, pub)).receipt.publishedObjects.size)
            assertContentEquals(combined, store.readObject(treeA, streamA, objStaged))
            assertContentEquals(inlineBytes, store.readObject(treeA, streamA, objInline))
            assertNull(store.readObject(treeA, StreamId("stream-child"), objStaged))
            assertNull(store.readObject(treeB, streamA, objStaged))

            val halfPlusOne = ByteArray((StoreLimits.MAX_OBJECT_BYTES / 2L + 1L).toInt())
            assertIs<StageChunkResult.Staged>(store.stageObjectChunk(treeA, auth, streamA, ObjectId("too-big"), 0, halfPlusOne))
            assertIs<StageChunkResult.Conflict>(store.stageObjectChunk(treeA, auth, streamA, ObjectId("too-big"), 1, halfPlusOne))
            lease.release()
        }
    }

    @Test
    fun invariant11_sessionQueryOrderingKeysetPaginationAndTrajectoryReadLoad() = runTest {
        withStore { store ->
            store.createBasicTree("t1", "s1", workspaceId = "ws-a", pinned = false, createdAt = 300L)
            store.createBasicTree("t2", "s2", workspaceId = "ws-a", pinned = true, createdAt = 100L)
            store.createBasicTree("t3", "s3", workspaceId = "ws-a", pinned = false, createdAt = 300L)
            store.createBasicTree("t4", "s4", workspaceId = "ws-b", pinned = true, createdAt = 500L)

            val page1 = store.listSessions(SessionQuery(workspaceId = "ws-a", pinnedFirst = true, limit = 2))
            assertFalse(page1.partial)
            assertEquals(listOf(SessionId("s2"), SessionId("s1")), page1.items.map { it.sessionId })
            assertNotNull(page1.nextCursor)
            val page2 = store.listSessions(SessionQuery(workspaceId = "ws-a", pinnedFirst = true, cursor = page1.nextCursor, limit = 2))
            assertEquals(listOf(SessionId("s3")), page2.items.map { it.sessionId })
            assertNull(page2.nextCursor)

            val unpinnedOrder = store.listSessions(SessionQuery(workspaceId = "ws-a", pinnedFirst = false))
            assertEquals(listOf(SessionId("s1"), SessionId("s3"), SessionId("s2")), unpinnedOrder.items.map { it.sessionId })

            // Trajectory loadEvents/readEvent + board/mailbox events.
            val tid = TreeId("t1")
            val stream = StreamId("s1")
            val lease = assertIs<AcquireResult.Acquired>(store.acquire(tid)).lease
            val auth = WriteAuthority.TreeOwner(tid, lease.epoch)
            assertIs<CommitResult.Committed>(
                store.commit(
                    tid,
                    SessionChange(
                        OperationId("traj"), "d1", auth,
                        events = listOf(
                            PendingEvent(stream, "turn.started", "{}", TurnId("turn-1"), "sp-1", 10L),
                            PendingEvent(stream, "board.updated", "{\"task\":\"k1\"}", TurnId("turn-1"), "sp-1", 11L),
                            PendingEvent(stream, "mailbox.message", "{\"msg\":\"hi\"}", TurnId("turn-2"), "sp-2", 12L),
                        ),
                    ),
                ),
            )
            assertEquals("board.updated", store.readEvent(tid, stream, 2L)?.type)
            assertNull(store.readEvent(tid, stream, 4L))
            assertEquals(listOf(1L, 2L), store.loadEvents(tid, stream, afterSeq = 0L, turnId = TurnId("turn-1")).map { it.seq })
            assertEquals(listOf(2L), store.loadEvents(tid, stream, afterSeq = 1L, limit = 1).map { it.seq })
            lease.release()
        }
    }

    @Test
    fun concurrentMultiCoroutineContentionAndHostIngressClose() = runTest {
        withStore { store ->
            val tree = store.createBasicTree("t-race", "s-race")
            val stream = StreamId("s-race")
            val results = withContext(Dispatchers.Default) {
                (1..16).map { worker ->
                    async { runFencedWorkerRound(store, tree, stream, worker) }
                }.awaitAll()
            }
            val committedCount = results.count { it }
            assertTrue(committedCount in 1..16)
            val events = store.loadEvents(tree, stream)
            assertEquals(committedCount, events.size)
            assertEquals((1L..committedCount.toLong()).toList(), events.map { it.seq })

            // Ingress write works without holding a lease; HostOwner uses tree lease epoch.
            val hostTree = store.createBasicTree(TreeId.HOST.value, "host-root")
            assertIs<CommitResult.Committed>(
                store.commit(
                    hostTree,
                    SessionChange(OperationId("ing-1"), "di", WriteAuthority.Ingress, events = listOf(PendingEvent(StreamId.HOST, "ingress", "{}", null, null, 1L))),
                ),
            )
            val hostLease = assertIs<AcquireResult.Acquired>(store.acquire(hostTree)).lease
            assertIs<CommitResult.Committed>(
                store.commit(
                    hostTree,
                    SessionChange(OperationId("host-1"), "dh", WriteAuthority.HostOwner(hostLease.epoch), events = listOf(PendingEvent(StreamId.HOST, "host.tick", "{}", null, null, 2L))),
                ),
            )
            hostLease.release()

            // HostOwner must be rejected on non-host trees (commit, stage, delete), even when epochs match.
            val nonHostLease = assertIs<AcquireResult.Acquired>(store.acquire(tree)).lease
            val bogusHost = WriteAuthority.HostOwner(nonHostLease.epoch)
            assertIs<CommitResult.Conflict>(store.commit(tree, SessionChange(OperationId("bad-host"), "db", bogusHost)))
            assertIs<StageChunkResult.Conflict>(store.stageObjectChunk(tree, bogusHost, stream, ObjectId("bh"), 0, byteArrayOf(1)))
            assertIs<DeleteTreeResult.StaleEpoch>(store.deleteTree(tree, bogusHost))
            nonHostLease.release()

            store.close()
            assertFailsWith<IllegalStateException> { store.listSessions() }
        }
    }

    private suspend fun runFencedWorkerRound(store: SessionStore, tree: TreeId, stream: StreamId, worker: Int): Boolean {
        val acq = store.acquire(tree, "worker-$worker")
        if (acq !is AcquireResult.Acquired) return false
        val lease = acq.lease
        try {
            val head = store.loadEvents(tree, stream).size.toLong()
            val res = store.commit(
                tree,
                SessionChange(
                    OperationId("race-$worker"), "d-$worker", WriteAuthority.TreeOwner(tree, lease.epoch),
                    expectedHeads = mapOf(stream to head),
                    events = listOf(PendingEvent(stream, "race.event", "{\"w\":$worker}", null, null, worker.toLong())),
                ),
            )
            return res is CommitResult.Committed
        } finally {
            lease.release()
        }
    }
}
