package cc.noharry.agent.appserver.delivery

import cc.noharry.agent.appserver.protocol.QuestionAskedNotification
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.TreeLease
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

class V2HostDeliveryTest {
    @Test
    fun threeStepDeliveryNeverHoldsTwoTreeLeasesSimultaneously() = runTest {
        val tracking = SingleLeaseAssertingStore(MemorySessionStore())
        val targetTree = TreeId("s-target-1")
        val targetSession = SessionId("s-target-1")
        tracking.createTree(CreateTreeRequest(targetTree, targetSession, createdAtEpochMillis = 100L))

        val loop = HostDeliveryLoop(tracking, nowMillis = { 200L })
        val env = HostDeliveryEnvelope(DeliveryId("rem-1"), targetTree, targetSession, "reminder", """{"msg":"stretch"}""")
        assertIs<CommitResult.Committed>(loop.scheduleDelivery(env))
        assertEquals(0, tracking.activeLeases.size)

        val report = loop.deliverPendingOnce { e, ts ->
            listOf(PendingEvent(StreamId.forSession(e.targetSessionId), "v2.test.reminder_applied", e.payloadJson, recordedAtEpochMillis = ts))
        }
        assertEquals(listOf(DeliveryId("rem-1")), report.deliveredIds)
        assertEquals(1, tracking.maxConcurrentLeases)
        assertEquals(0, tracking.activeLeases.size)
        assertTrue(tracking.listPendingWork(TreeId.HOST, StreamId.HOST).isEmpty())

        val targetEvents = tracking.loadEvents(targetTree, StreamId.forSession(targetSession))
        assertEquals(
            listOf(HostDeliveryLoop.EVENT_DELIVERY_ACCEPTED, "v2.test.reminder_applied", HostDeliveryLoop.EVENT_CONSUMPTION_RECEIPT),
            targetEvents.map { it.type },
        )
    }

    @Test
    fun crashAfterStep2BeforeStep3IsIdempotentWithZeroDuplicateTargetEffects() = runTest {
        val store = MemorySessionStore()
        val targetTree = TreeId("s-crash")
        val targetSession = SessionId("s-crash")
        store.createTree(CreateTreeRequest(targetTree, targetSession, createdAtEpochMillis = 100L))

        val loop = HostDeliveryLoop(store, nowMillis = { 300L })
        val env = HostDeliveryEnvelope(DeliveryId("rem-crash"), targetTree, targetSession, "reminder", """{"n":1}""")
        assertIs<CommitResult.Committed>(loop.scheduleDelivery(env))

        val effectBuilder = TargetDeliveryEffectBuilder { e, ts ->
            listOf(PendingEvent(StreamId.forSession(e.targetSessionId), "v2.test.effect", e.payloadJson, recordedAtEpochMillis = ts))
        }
        // Execute Step 2 ONLY and simulate crash before Step 3
        assertEquals(HostDeliveryLoop.TargetStepOutcome.APPLIED, loop.deliverToTargetTree(env, effectBuilder))
        assertEquals(1, store.listPendingWork(TreeId.HOST, StreamId.HOST).size)
        assertEquals(3, store.loadEvents(targetTree, StreamId.forSession(targetSession)).size)

        // Recovery pass re-runs Steps 2 & 3 -> Step 2 is Duplicate (0 extra target events!), Step 3 finishes on host
        val recovered = loop.deliverPendingOnce(effectBuilder)
        assertEquals(listOf(DeliveryId("rem-crash")), recovered.deliveredIds)
        assertEquals(3, store.loadEvents(targetTree, StreamId.forSession(targetSession)).size)
        assertTrue(store.listPendingWork(TreeId.HOST, StreamId.HOST).isEmpty())
    }

    @Test
    fun busyTargetDeferredAndDeletedTargetCancelledCleanly() = runTest {
        val store = MemorySessionStore()
        val busyTree = TreeId("s-busy")
        val delTree = TreeId("s-del")
        store.createTree(CreateTreeRequest(busyTree, SessionId("s-busy"), createdAtEpochMillis = 100L))
        store.createTree(CreateTreeRequest(delTree, SessionId("s-del"), createdAtEpochMillis = 100L))
        val loop = HostDeliveryLoop(store, nowMillis = { 400L })
        loop.scheduleDelivery(HostDeliveryEnvelope(DeliveryId("d-busy"), busyTree, SessionId("s-busy"), "ping", "{}"))
        loop.scheduleDelivery(HostDeliveryEnvelope(DeliveryId("d-del"), delTree, SessionId("s-del"), "ping", "{}"))

        val extLease = assertIs<AcquireResult.Acquired>(store.acquire(busyTree, "active-turn")).lease
        store.deleteTree(delTree, deletedAtEpochMillis = 401L)
        val pass1 = loop.deliverPendingOnce { _, _ -> emptyList() }
        assertEquals(listOf(DeliveryId("d-busy")), pass1.deferredBusyIds)
        assertEquals(listOf(DeliveryId("d-del")), pass1.cancelledIds)
        extLease.release()

        val pass2 = loop.deliverPendingOnce { _, _ -> emptyList() }
        assertEquals(listOf(DeliveryId("d-busy")), pass2.deliveredIds)
        assertTrue(store.listPendingWork(TreeId.HOST, StreamId.HOST).isEmpty())
    }

    @Test
    fun ingressEnforcesPayloadLimitAndInteractionRouterScopesBySession() = runTest {
        val store = MemorySessionStore()
        val targetTree = TreeId("s-ing")
        val targetSession = SessionId("s-ing")
        store.createTree(CreateTreeRequest(targetTree, targetSession, createdAtEpochMillis = 100L))
        val loop = HostDeliveryLoop(store, nowMillis = { 500L })
        val ingress = HostIngressService(store, loop, maxPayloadBytes = 64, nowMillis = { 500L })

        assertFailsWith<IllegalArgumentException> {
            ingress.submitIngress(HostIngressRequest(OperationId("big"), DeliveryId("d-big"), "ios-share", targetTree, targetSession, "share", "x".repeat(100)))
        }
        val res = ingress.submitIngress(HostIngressRequest(OperationId("ing-1"), DeliveryId("d-ing-1"), "ios-share", targetTree, targetSession, "share", """{"url":"https://a.test"}"""))
        assertIs<CommitResult.Committed>(res)
        val pass = loop.deliverPendingOnce { _, _ -> emptyList() }
        assertEquals(listOf(DeliveryId("d-ing-1")), pass.deliveredIds)

        val router = InteractionRouter()
        val deferred = router.registerQuestion(QuestionAskedNotification("s-1", "t-1", "q-1", "Confirm?"))
        assertFalse(router.answerQuestion(SessionId("s-other"), "q-1", "yes"))
        assertTrue(router.answerQuestion(SessionId("s-1"), "q-1", "yes"))
        assertEquals("yes", deferred.await())

        val cancelled = router.registerQuestion(QuestionAskedNotification("s-2", "t-2", "q-2", "Which?"))
        assertEquals(1, router.cancelSession(SessionId("s-2")))
        assertFailsWith<CancellationException> { cancelled.await() }
    }

    @Test
    fun sameOperationIdWithDifferentSameLengthPayloadReturnsConflict() = runTest {
        val store = MemorySessionStore()
        val targetTree = TreeId("s-digest")
        val targetSession = SessionId("s-digest")
        store.createTree(CreateTreeRequest(targetTree, targetSession, createdAtEpochMillis = 100L))
        val loop = HostDeliveryLoop(store, nowMillis = { 600L })
        val ingress = HostIngressService(store, loop, nowMillis = { 600L })

        // 1. HostIngressService: identical payload -> Duplicate; different same-length payload -> Conflict
        val ingOp = OperationId("ing-digest-op")
        val ingA = HostIngressRequest(ingOp, DeliveryId("d-ing-a"), "ios-share", targetTree, targetSession, "share", """{"v":"aaaa"}""")
        val ingB = ingA.copy(payloadJson = """{"v":"bbbb"}""")
        assertIs<CommitResult.Committed>(ingress.submitIngress(ingA))
        assertIs<CommitResult.Duplicate>(ingress.submitIngress(ingA))
        assertIs<CommitResult.Conflict>(ingress.submitIngress(ingB))

        // 2. HostDeliveryLoop.scheduleDelivery: identical payload -> Duplicate; different same-length -> Conflict
        val schedOp = OperationId("sched-digest-op")
        val envA = HostDeliveryEnvelope(DeliveryId("d-sched-a"), targetTree, targetSession, "reminder", """{"k":"1111"}""")
        val envB = envA.copy(payloadJson = """{"k":"2222"}""")
        assertIs<CommitResult.Committed>(loop.scheduleDelivery(envA, operationId = schedOp))
        assertIs<CommitResult.Duplicate>(loop.scheduleDelivery(envA, operationId = schedOp))
        assertIs<CommitResult.Conflict>(loop.scheduleDelivery(envB, operationId = schedOp))

        // 3. HostDeliveryLoop.deliverToTargetTree: identical payload -> APPLIED (Duplicate); different same-length -> Conflict failure
        val targetEnvA = HostDeliveryEnvelope(DeliveryId("d-target-dup"), targetTree, targetSession, "reminder", """{"x":"xxxx"}""")
        val targetEnvB = targetEnvA.copy(payloadJson = """{"x":"yyyy"}""")
        assertEquals(HostDeliveryLoop.TargetStepOutcome.APPLIED, loop.deliverToTargetTree(targetEnvA) { _, _ -> emptyList() })
        assertEquals(HostDeliveryLoop.TargetStepOutcome.APPLIED, loop.deliverToTargetTree(targetEnvA) { _, _ -> emptyList() })
        val ex = assertFailsWith<IllegalStateException> {
            loop.deliverToTargetTree(targetEnvB) { _, _ -> emptyList() }
        }
        assertTrue("Conflict" in (ex.message ?: ""), "Expected Conflict in error message: ${ex.message}")
        assertEquals(2, store.loadEvents(targetTree, StreamId.forSession(targetSession)).size)
    }

    @Test
    fun deliveryAndIngressRejectReservedHostTreeAndHostRootSession() {
        assertFailsWith<IllegalArgumentException> {
            HostDeliveryEnvelope(DeliveryId("bad-1"), TreeId.HOST, SessionId("s-1"), "reminder", "{}")
        }
        assertFailsWith<IllegalArgumentException> {
            HostDeliveryEnvelope(DeliveryId("bad-2"), TreeId("s-1"), HostDeliveryLoop.HOST_ROOT_SESSION_ID, "reminder", "{}")
        }
        assertFailsWith<IllegalArgumentException> {
            HostIngressRequest(OperationId("op-1"), DeliveryId("bad-3"), "ios-share", TreeId.HOST, SessionId("s-1"), "share", "{}")
        }
        assertFailsWith<IllegalArgumentException> {
            HostIngressRequest(OperationId("op-2"), DeliveryId("bad-4"), "ios-share", TreeId("s-1"), HostDeliveryLoop.HOST_ROOT_SESSION_ID, "share", "{}")
        }
    }
}

private class SingleLeaseAssertingStore(private val delegate: SessionStore) : SessionStore by delegate {
    val activeLeases = linkedSetOf<TreeId>()
    var maxConcurrentLeases: Int = 0

    override suspend fun acquire(treeId: TreeId, holderHint: String?): AcquireResult {
        val res = delegate.acquire(treeId, holderHint)
        if (res !is AcquireResult.Acquired) return res
        activeLeases += treeId
        maxConcurrentLeases = maxOf(maxConcurrentLeases, activeLeases.size)
        check(activeLeases.size <= 1) { "Held multiple tree leases concurrently: $activeLeases" }
        return AcquireResult.Acquired(
            object : TreeLease by res.lease {
                override suspend fun release() {
                    activeLeases -= treeId
                    res.lease.release()
                }
            },
        )
    }
}
