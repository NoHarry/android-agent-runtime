package cc.noharry.agent.appserver.android

import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.TreeId

/**
 * Bounded Android background/WorkManager wakeup bridge.
 *
 * Submits wakeup envelopes via `WriteAuthority.Ingress` into `host/events.flog` without acquiring any
 * target session tree lock, and runs bounded pending delivery passes on wakeup before releasing FDs.
 */
@ExperimentalAppServerApi
object WorkManagerWakeup {
    suspend fun submitWakeup(
        host: AndroidAppServerHost,
        operationId: OperationId,
        deliveryId: DeliveryId,
        source: String,
        targetTreeId: TreeId,
        targetSessionId: SessionId,
        kind: String,
        payloadJson: String,
    ): CommitResult = host.submitBackgroundIngress(
        operationId = operationId,
        deliveryId = deliveryId,
        source = source,
        targetTreeId = targetTreeId,
        targetSessionId = targetSessionId,
        kind = kind,
        payloadJson = payloadJson,
    )

    suspend fun drainDeliveriesOnce(
        host: AndroidAppServerHost,
        effectBuilder: suspend (DeliveryId, TreeId, SessionId, String, String, Long) -> List<PendingEvent>,
    ): Int = host.server.runHostDeliveryPass(effectBuilder)
}
