package cc.noharry.agent.appserver.delivery

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Proves 3-step `HostDeliveryLoop` and `WriteAuthority.Ingress` crash recovery on real on-disk `FlogSessionStore`. */
class HostDeliveryFlogTest {
    @Test
    fun ingressAndThreeStepDeliverySurviveColdFlogReopenBetweenSteps() = runTest {
        val dir = Files.createTempDirectory("v2-host-delivery-flog").toFile()
        try {
            val targetTree = TreeId("s-flog-target")
            val targetSession = SessionId("s-flog-target")
            val effectBuilder = TargetDeliveryEffectBuilder { e, ts ->
                listOf(PendingEvent(StreamId.forSession(e.targetSessionId), "v2.test.delivered", e.payloadJson, recordedAtEpochMillis = ts))
            }

            // Process 1: create target + submit bounded WriteAuthority.Ingress, then close store (cold crash before delivery)
            val s1 = FlogSessionStore(dir.absolutePath, FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
            s1.createTree(CreateTreeRequest(targetTree, targetSession, createdAtEpochMillis = 1000L))
            val loop1 = HostDeliveryLoop(s1, nowMillis = { 1001L })
            val ingress1 = HostIngressService(s1, loop1, nowMillis = { 1001L })
            val req = HostIngressRequest(OperationId("ing-disk-1"), DeliveryId("d-disk-1"), "workmanager", targetTree, targetSession, "reminder", """{"task":"backup"}""")
            assertIs<CommitResult.Committed>(ingress1.submitIngress(req))
            s1.close()

            // Process 2: cold reopen -> execute Step 2 ONLY, then close store (crash before Step 3 host completion)
            val s2 = FlogSessionStore(dir.absolutePath, FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
            val loop2 = HostDeliveryLoop(s2, nowMillis = { 2000L })
            val pendingItem = s2.listPendingWork(TreeId.HOST, StreamId.HOST).single()
            val env = HostDeliveryLoop.decodeEnvelope(pendingItem)!!
            assertEquals(HostDeliveryLoop.TargetStepOutcome.APPLIED, loop2.deliverToTargetTree(env, effectBuilder))
            s2.close()

            // Process 3: cold reopen -> deliverPendingOnce recovers cleanly with 0 duplicate target effects
            val s3 = FlogSessionStore(dir.absolutePath, FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
            val loop3 = HostDeliveryLoop(s3, nowMillis = { 3000L })
            val report = loop3.deliverPendingOnce(effectBuilder)
            assertEquals(listOf(DeliveryId("d-disk-1")), report.deliveredIds)
            assertTrue(s3.listPendingWork(TreeId.HOST, StreamId.HOST).isEmpty())
            val events = s3.loadEvents(targetTree, StreamId.forSession(targetSession))
            assertEquals(3, events.size)
            assertEquals("v2.test.delivered", events[1].type)
            s3.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
