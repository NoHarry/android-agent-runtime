package cc.noharry.agent.appserver.delivery

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.CreateTreeResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WorkChange
import cc.noharry.agent.store.WorkItem
import cc.noharry.agent.store.WorkStatus
import cc.noharry.agent.store.WriteAuthority
import kotlin.time.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** One cross-tree delivery task persisted on `TreeId.HOST` targeting a single session tree. */
internal data class HostDeliveryEnvelope(
    val deliveryId: DeliveryId,
    val targetTreeId: TreeId,
    val targetSessionId: SessionId,
    val kind: String,
    val payloadJson: String,
) {
    init {
        require(targetTreeId != TreeId.HOST) { "Delivery targetTreeId must not be reserved TreeId.HOST." }
        require(targetSessionId != HostDeliveryLoop.HOST_ROOT_SESSION_ID) {
            "Delivery targetSessionId must not be reserved host root session."
        }
    }
}

/** Summary of one non-blocking delivery pass over pending `TreeId.HOST` work items. */
internal data class DeliveryPassReport(
    val deliveredIds: List<DeliveryId> = emptyList(),
    val cancelledIds: List<DeliveryId> = emptyList(),
    val deferredBusyIds: List<DeliveryId> = emptyList(),
)

/** Produces durable target-stream effect events for one cross-tree delivery (pure or side-effect-safe). */
internal fun interface TargetDeliveryEffectBuilder {
    suspend fun buildEffects(envelope: HostDeliveryEnvelope, nowEpochMillis: Long): List<PendingEvent>
}

/**
 * Pure-KMP 3-step crash-safe, idempotent cross-tree delivery loop (`app-server-v2.md` §2):
 * 1. `TreeId.HOST`: commits `v2.host.reminder_due` + `WorkChange.Enqueue(deliveryId)` and releases host lease.
 * 2. Target tree (holding ZERO host lease): commits `[DeliveryAccepted, ...effects, ConsumptionReceipt]`
 *    under idempotent `OperationId("delivery:${deliveryId.value}")` and releases target lease.
 * 3. `TreeId.HOST` (holding ZERO target lease): commits `v2.host.delivery_completed` + `WorkChange.Complete(deliveryId)`
 *    and releases host lease.
 *
 * Guarantees two tree locks are NEVER held simultaneously, eliminating cross-tree deadlocks.
 */
internal class HostDeliveryLoop(
    private val store: SessionStore,
    private val holderHint: String = "v2-host-delivery",
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    /** Ensures the dedicated `TreeId.HOST` tree exists before host-scoped writes. */
    suspend fun ensureHostTree() {
        when (
            val res = store.createTree(
                CreateTreeRequest(
                    treeId = TreeId.HOST,
                    rootSessionId = HOST_ROOT_SESSION_ID,
                    title = "host",
                    createdAtEpochMillis = nowMillis(),
                ),
            )
        ) {
            is CreateTreeResult.Created, is CreateTreeResult.AlreadyExists -> Unit
            is CreateTreeResult.Tombstoned -> throw IllegalStateException("Host tree is tombstoned.")
            is CreateTreeResult.Conflict -> throw IllegalStateException("Host tree conflict: ${res.reason}")
        }
    }

    /** Step 1: Durably schedules a cross-tree delivery on `TreeId.HOST` and immediately releases the host lease. */
    suspend fun scheduleDelivery(
        envelope: HostDeliveryEnvelope,
        operationId: OperationId = OperationId("host-schedule:${envelope.deliveryId.value}"),
    ): CommitResult {
        ensureHostTree()
        val now = nowMillis()
        val payload = encodeEnvelope(envelope)
        val dueEvent = PendingEvent(
            streamId = StreamId.HOST,
            type = EVENT_REMINDER_DUE,
            payloadJson = payload,
            recordedAtEpochMillis = now,
        )
        val work = WorkChange.Enqueue(
            deliveryId = envelope.deliveryId,
            targetStreamId = StreamId.HOST,
            kind = envelope.kind,
            payloadJson = payload,
            recordedAtEpochMillis = now,
        )
        return withHostLease { epoch ->
            store.commit(
                TreeId.HOST,
                SessionChange(
                    operationId = operationId,
                    inputDigest = "schedule:${envelope.deliveryId.value}:${envelope.targetTreeId.value}:${envelope.targetSessionId.value}:${envelope.kind}:${payloadDigest(envelope.payloadJson)}",
                    authority = WriteAuthority.HostOwner(epoch),
                    durability = DurabilityMode.BARRIER_SYNC,
                    events = listOf(dueEvent),
                    work = listOf(work),
                    committedAtEpochMillis = now,
                ),
            )
        }
    }

    /**
     * Executes Steps 2 & 3 for every pending `TreeId.HOST` delivery item without ever holding two leases at once.
     * Safe to re-run after crashes at any point between Steps 1, 2, and 3.
     */
    suspend fun deliverPendingOnce(effectBuilder: TargetDeliveryEffectBuilder): DeliveryPassReport {
        val pending = store.listPendingWork(TreeId.HOST, StreamId.HOST)
            .filter { it.status == WorkStatus.PENDING || it.status == WorkStatus.CLAIMED }
        if (pending.isEmpty()) return DeliveryPassReport()
        val delivered = mutableListOf<DeliveryId>()
        val cancelled = mutableListOf<DeliveryId>()
        val busy = mutableListOf<DeliveryId>()
        for (item in pending) {
            val env = decodeEnvelope(item) ?: continue
            when (deliverToTargetTree(env, effectBuilder)) {
                TargetStepOutcome.APPLIED -> {
                    completeOnHost(env.deliveryId, cancelled = false)
                    delivered += env.deliveryId
                }
                TargetStepOutcome.TARGET_DELETED -> {
                    completeOnHost(env.deliveryId, cancelled = true)
                    cancelled += env.deliveryId
                }
                TargetStepOutcome.BUSY -> busy += env.deliveryId
            }
        }
        return DeliveryPassReport(delivered, cancelled, busy)
    }

    /** Step 2 ONLY: commits `[DeliveryAccepted, ...effects, ConsumptionReceipt]` on the target tree. */
    internal suspend fun deliverToTargetTree(
        envelope: HostDeliveryEnvelope,
        effectBuilder: TargetDeliveryEffectBuilder,
    ): TargetStepOutcome {
        val lease = when (val acq = store.acquire(envelope.targetTreeId, holderHint)) {
            is AcquireResult.Acquired -> acq.lease
            is AcquireResult.Busy -> return TargetStepOutcome.BUSY
            is AcquireResult.Deleted -> return TargetStepOutcome.TARGET_DELETED
            is AcquireResult.Corrupt -> throw IllegalStateException("Target tree '${envelope.targetTreeId.value}' corrupt: ${acq.reason}")
        }
        return try {
            val now = nowMillis()
            val targetStream = StreamId.forSession(envelope.targetSessionId)
            val opId = OperationId("delivery:${envelope.deliveryId.value}")
            val accepted = PendingEvent(targetStream, EVENT_DELIVERY_ACCEPTED, encodeEnvelope(envelope), recordedAtEpochMillis = now)
            val effects = effectBuilder.buildEffects(envelope, now)
            val receipt = PendingEvent(targetStream, EVENT_CONSUMPTION_RECEIPT, encodeReceipt(envelope.deliveryId), recordedAtEpochMillis = now)
            val res = store.commit(
                envelope.targetTreeId,
                SessionChange(
                    operationId = opId,
                    inputDigest = "deliver:${envelope.deliveryId.value}:${envelope.targetSessionId.value}:${envelope.kind}:${payloadDigest(envelope.payloadJson)}",
                    authority = WriteAuthority.TreeOwner(envelope.targetTreeId, lease.epoch),
                    durability = DurabilityMode.BARRIER_SYNC,
                    events = listOf(accepted) + effects + receipt,
                    committedAtEpochMillis = now,
                ),
            )
            when (res) {
                is CommitResult.Committed, is CommitResult.Duplicate -> TargetStepOutcome.APPLIED
                is CommitResult.StoreBusy -> TargetStepOutcome.BUSY
                else -> throw IllegalStateException("Target delivery commit failed for '${envelope.deliveryId.value}': $res")
            }
        } finally {
            runCatching { lease.release() }
        }
    }

    /** Step 3 ONLY: marks `deliveryId` completed/cancelled on `TreeId.HOST` and releases host lease. */
    internal suspend fun completeOnHost(deliveryId: DeliveryId, cancelled: Boolean): CommitResult {
        val now = nowMillis()
        val eventType = if (cancelled) EVENT_DELIVERY_CANCELLED else EVENT_DELIVERY_COMPLETED
        val workChange = if (cancelled) WorkChange.Cancel(deliveryId, "target_deleted", now) else WorkChange.Complete(deliveryId, recordedAtEpochMillis = now)
        val opId = OperationId("host-finish:${deliveryId.value}:$cancelled")
        return withHostLease { epoch ->
            store.commit(
                TreeId.HOST,
                SessionChange(
                    operationId = opId,
                    inputDigest = "host-finish:${deliveryId.value}:$cancelled",
                    authority = WriteAuthority.HostOwner(epoch),
                    durability = DurabilityMode.BARRIER_SYNC,
                    events = listOf(PendingEvent(StreamId.HOST, eventType, encodeReceipt(deliveryId), recordedAtEpochMillis = now)),
                    work = listOf(workChange),
                    committedAtEpochMillis = now,
                ),
            )
        }
    }

    private suspend fun <T> withHostLease(block: suspend (Long) -> T): T {
        val lease = when (val acq = store.acquire(TreeId.HOST, holderHint)) {
            is AcquireResult.Acquired -> acq.lease
            is AcquireResult.Busy -> throw IllegalStateException("Host tree is busy (${acq.holderHint}).")
            is AcquireResult.Deleted -> throw IllegalStateException("Host tree was deleted.")
            is AcquireResult.Corrupt -> throw IllegalStateException("Host tree is corrupt: ${acq.reason}")
        }
        return try { block(lease.epoch) } finally { runCatching { lease.release() } }
    }

    internal enum class TargetStepOutcome { APPLIED, TARGET_DELETED, BUSY }

    companion object {
        val HOST_ROOT_SESSION_ID: SessionId = SessionId("__host_root__")
        const val EVENT_REMINDER_DUE: String = "v2.host.reminder_due"
        const val EVENT_DELIVERY_ACCEPTED: String = "v2.host.delivery_accepted"
        const val EVENT_CONSUMPTION_RECEIPT: String = "v2.host.consumption_receipt"
        const val EVENT_DELIVERY_COMPLETED: String = "v2.host.delivery_completed"
        const val EVENT_DELIVERY_CANCELLED: String = "v2.host.delivery_cancelled"

        internal fun encodeEnvelope(e: HostDeliveryEnvelope): String = buildJsonObject {
            put("deliveryId", e.deliveryId.value)
            put("targetTreeId", e.targetTreeId.value)
            put("targetSessionId", e.targetSessionId.value)
            put("kind", e.kind)
            put("payloadJson", e.payloadJson)
        }.toString()

        internal fun decodeEnvelope(item: WorkItem): HostDeliveryEnvelope? = runCatching {
            val o = Json.parseToJsonElement(item.payloadJson).jsonObject
            HostDeliveryEnvelope(
                deliveryId = item.deliveryId,
                targetTreeId = TreeId(o.reqStr("targetTreeId")),
                targetSessionId = SessionId(o.reqStr("targetSessionId")),
                kind = o.str("kind") ?: item.kind,
                payloadJson = o.str("payloadJson") ?: item.payloadJson,
            )
        }.getOrNull()

        internal fun payloadDigest(payloadJson: String): String {
            val bytes = payloadJson.encodeToByteArray()
            var h1 = 0xcbf29ce484222325uL
            var h2 = 0x84222325cbf29ce4uL
            for (b in bytes) {
                val u = (b.toInt() and 0xff).toULong()
                h1 = (h1 xor u) * 0x100000001b3uL
                h2 = (h2 * 0x100000001b3uL) xor u
            }
            return "${bytes.size}:${h1.toString(16).padStart(16, '0')}${h2.toString(16).padStart(16, '0')}"
        }

        private fun encodeReceipt(deliveryId: DeliveryId): String =
            buildJsonObject { put("deliveryId", deliveryId.value) }.toString()

        private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonObject.reqStr(k: String): String = str(k) ?: error("Missing '$k'")
    }
}
