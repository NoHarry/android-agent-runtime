@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.server.Delivery
import cc.noharry.agent.appserver.server.logKeyHash
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class DeliveryReceipt(val key: String, val completed: DeliveryCompletion?)

/** Durable steps only. Timers, callbacks and idle admission are disposable consumers of this host-stream journal. */
internal class DeliveryJournal(
    private val store: () -> AppConversations,
) {
    private val lock = Mutex()
    private var bound: AppConversations? = null
    private var projection: AutoCloseable? = null
    private var closed = false

    suspend fun enqueue(plugin: String, delivery: Delivery): DeliveryReceipt = locked {
        val storage = storage()
        val key = storage.deliveryKey(delivery.key ?: "$plugin:${UUID.randomUUID()}")
        require(key.isNotBlank()) { "A delivery key must not be blank." }
        require(delivery.said != null || delivery.forModel.isNotBlank()) { "A model delivery needs model input." }
        val before = storage.deliveryHostRead(DeliveriesProjection)
        val owner = before.entries[key]?.plugin ?: before.completed[key]?.plugin
        require(owner == null || owner == plugin) { "A delivery key is already owned by another plugin." }
        if (owner != null) return@locked DeliveryReceipt(key, before.completed[key])
        // A queued delivery causally depends on its requested target thread being durable before delivery.queued commits.
        delivery.threadId?.let { target ->
            if (storage.deliveryLogStatus(target).exists) storage.deliveryFlushThread(target)
        }
        val metadata = if (delivery.showCard) SessionJson.Object(mapOf("showCard" to SessionJson.Bool(true))) else null
        val seq = storage.appendDelivery(SessionEventPayload.DeliveryQueued(key, plugin, delivery.threadId,
            delivery.shown, delivery.title, delivery.forModel, delivery.said, metadata))
        val queued = storage.deliveryHostEvents(afterSeq = seq - 1, limit = 1).single().payload as SessionEventPayload.DeliveryQueued
        val after = storage.deliveryHostRead(DeliveriesProjection)
        val recordedOwner = after.entries[queued.key]?.plugin ?: after.completed[queued.key]?.plugin
        require(recordedOwner == plugin) { "A delivery key is already owned by another plugin." }
        DeliveryReceipt(queued.key, after.completed[queued.key])
    }

    suspend fun pending(): List<QueuedDelivery> = locked { storage().deliveryHostRead(DeliveriesProjection).pending }

    suspend fun get(key: String): QueuedDelivery? = locked { storage().deliveryHostRead(DeliveriesProjection).entries[key] }

    suspend fun completion(key: String): DeliveryCompletion? = locked { storage().deliveryHostRead(DeliveriesProjection).completed[key] }

    suspend fun writable(): Boolean = locked { storage().deliveryWritable() }

    /** Claims are flushed before the consumer starts, records or steers the target turn. */
    suspend fun claim(key: String, thread: String, steering: Boolean): QueuedDelivery? = locked {
        val storage = storage()
        val current = storage.deliveryHostRead(DeliveriesProjection).entries[key] ?: return@locked null
        val id = turnId(key)
        val claim = DeliveryClaim(thread, if (steering) null else id, if (steering) id else null)
        if (current.claim != claim) storage.appendDelivery(SessionEventPayload.DeliveryClaimed(key, thread, claim.turn, claim.requestId))
        storage.deliveryHostRead(DeliveriesProjection).entries[key]
    }

    /** A claim alone never consumes delivery: require a model turn, a consumed steering input, or a recorded reply. */
    suspend fun completeIfRecorded(key: String): DeliveryCompletion? = locked {
        val storage = storage()
        val state = storage.deliveryHostRead(DeliveriesProjection)
        state.completed[key]?.let { return@locked it }
        if (!storage.deliveryWritable()) return@locked null
        val row = state.entries[key] ?: return@locked null
        val evidence = evidence(storage, row) ?: return@locked null
        storage.appendDelivery(SessionEventPayload.DeliveryDone(key, evidence.thread, evidence.turn, evidence.outcome))
        storage.deliveryHostRead(DeliveriesProjection).completed[key]
    }

    /** Startup repairs only acknowledgements whose actual target record already committed. */
    suspend fun recover(): List<QueuedDelivery> {
        // Wait for startup initialization (legacy cleanup, subagent attachment) before replaying pending deliveries;
        // enqueue() bypasses initialization so deliver() inside plugin apply() never deadlocks (R5).
        locked { storage(awaitInitialization = true) }
        if (!writable()) return pending()
        pending().forEach { completeIfRecorded(it.key) }
        return pending()
    }

    suspend fun closeAndJoin() = locked {
        if (closed) return@locked
        closed = true
        projection?.close()
        projection = null
        bound = null
    }

    /** The caller never owns this mutex on Main across a storage suspension. */
    private suspend fun <T> locked(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { block() }
    }

    private suspend fun storage(awaitInitialization: Boolean = false): AppConversations {
        check(!closed) { "The delivery journal is closed." }
        val current = store()
        if (awaitInitialization) current.open()
        if (current !== bound) {
            projection?.close()
            projection = current.registerDeliveryProjection(DeliveriesProjection)
            bound = current
        }
        return current
    }

    private suspend fun evidence(storage: AppConversations, row: QueuedDelivery): DeliveryCompletion? {
        val claim = row.claim ?: return null
        val status = storage.deliveryLogStatus(claim.thread)
        if (!status.exists) return null
        val events = storage.deliveryQuery(SessionEventQuery(claim.thread, turnId = claim.turn,
            types = setOf(SessionEventType.RUN_STARTED, SessionEventType.MODEL_REQUEST, SessionEventType.RUN_FINISHED, SessionEventType.INPUT_CONSUMED)))
        var requiredSeq: Long? = null
        val record = events.firstOrNull { event -> when (val payload = event.payload) {
            is SessionEventPayload.RunStarted -> {
                if (claim.turn == null || event.turnId != claim.turn) return@firstOrNull false
                if (payload.kind == "RECORDED") {
                    if (row.said == null) return@firstOrNull false
                    val end = recordedEnd(events, event) ?: return@firstOrNull false
                    requiredSeq = end.seq
                    true
                } else {
                    // C1: A model delivery is consumed only once its request reached the model (F2) or the turn
                    // finished without crash recovery — never merely because run.started committed before the model call.
                    val reached = modelTurnEvidence(events, event) ?: return@firstOrNull false
                    requiredSeq = reached.seq
                    true
                }
            }
            is SessionEventPayload.InputConsumed -> if (claim.requestId != null && payload.requestId == claim.requestId) {
                requiredSeq = event.seq
                true
            } else false
            else -> false
        } } ?: return null
        val required = checkNotNull(requiredSeq)
        // A store whose opening barrier failed or came late counts nothing durable until a FULL commit, and an idle
        // recovery makes none: a waited flush (a real barrier) decides. One that fails throws, so no effect runs (G2).
        if (storage.deliveryLogStatus(claim.thread).durableSeq < required) storage.deliveryFlushThread(claim.thread)
        if (storage.deliveryLogStatus(claim.thread).durableSeq < required) return null
        val outcome = when (val payload = record.payload) {
            is SessionEventPayload.InputConsumed -> "STEERED"
            is SessionEventPayload.RunStarted -> if (payload.kind == "RECORDED") "RECORDED" else "TURN"
            else -> return null
        }
        return DeliveryCompletion(row.plugin, claim.thread, record.turnId, outcome)
    }

    /** Model turn evidence: a durable `model.request` in the span or a non-recovered `run.finished`. */
    private fun modelTurnEvidence(events: List<SessionEvent>, started: SessionEvent): SessionEvent? = events.firstOrNull {
        it.spanId == started.spanId && it.turnId == started.turnId && it.seq > started.seq && (
            it.payload is SessionEventPayload.ModelRequest ||
                (it.payload as? SessionEventPayload.RunFinished)?.recovered == false
            )
    }

    /** Repair's PROCESS_ENDED closer is not the recorded reply that F8 promised. */
    private fun recordedEnd(events: List<SessionEvent>, started: SessionEvent): SessionEvent? = events.firstOrNull {
        it.spanId == started.spanId && it.turnId == started.turnId && it.seq > started.seq &&
            (it.payload as? SessionEventPayload.RunFinished)?.recovered == false
    }

    companion object {
        fun turnId(key: String): String = "dlv-" + logKeyHash(key).take(16)
    }
}
