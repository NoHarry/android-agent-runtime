package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.InteractionDecision
import cc.noharry.agent.appserver.protocol.InteractionNotifications
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.agent.appserver.protocol.InteractionRequestedNotification
import cc.noharry.agent.appserver.protocol.InteractionResolvedNotification
import cc.noharry.agent.appserver.protocol.InteractionRespondParams
import cc.noharry.agent.appserver.protocol.InteractionResponse
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * Multiplatform broker for interactive user elicitations (`interaction/requested`, `interaction/respond`,
 * `interaction/resolved`), completely separate from security tool approvals.
 */
interface InteractionBroker {
    /** Emits `interaction/requested` to eligible clients and suspends until resolved, cancelled, or closed. */
    suspend fun ask(request: InteractionRequest): InteractionResponse

    /** Resolves a pending interaction from a client's `interaction/respond` request. */
    fun respond(params: InteractionRespondParams)

    /** Cancels a pending interaction by id, broadcasting `interaction/resolved` with [InteractionDecision.CANCEL]. */
    fun cancel(interactionId: String, reason: String? = null): Boolean

    /** Snapshot of currently pending interactions waiting for user input. */
    fun pending(): List<InteractionRequest>
}

/**
 * Pending interaction correlation table wired to `CoreServerHub` connections.
 *
 * - Correlates client `interaction/respond` calls to pending `ask` coroutines race-freely.
 * - Broadcasts `interaction/requested` and `interaction/resolved` only to interaction-capable clients.
 * - Replays pending interactions when an eligible client connects late.
 * - Cancels any pending interaction whose delivered clients all disconnect, or when the server closes.
 */
internal class InteractionRouter(
    private val strings: () -> AppServerStrings = { AppServerStrings.DEFAULT },
    private val nowMillis: () -> Long = { PlatformClock.currentTimeMillis() },
    private val deliverNotification: (threadId: String, notification: JsonRpcNotification) -> Set<String>,
) : InteractionBroker {
    private val lock = PlatformReentrantLock()
    private val pendingEntries = LinkedHashMap<String, PendingInteraction>()
    private val resolvedIds = LinkedHashSet<String>()
    private var closed = false

    override suspend fun ask(request: InteractionRequest): InteractionResponse {
        require(request.interactionId.isNotBlank()) { "interactionId must not be blank." }
        val entry = register(request)
        val delivered = deliverNotification(request.threadId, encode(InteractionNotifications.REQUESTED, InteractionRequestedNotification(request)))
        recordDelivery(request.interactionId, delivered)
        return try {
            entry.deferred.await()
        } catch (cancelled: CancellationException) {
            resolveInternal(
                interactionId = request.interactionId,
                response = InteractionResponse(InteractionDecision.CANCEL, reason = cancelled.message),
                broadcast = true,
            )
            throw cancelled
        }
    }

    override fun respond(params: InteractionRespondParams) {
        val resolved = lock.withLock {
            val entry = pendingEntries.remove(params.interactionId)
            if (entry == null) {
                if (params.interactionId in resolvedIds) {
                    throw JsonRpcException(JsonRpcErrorCodes.REJECTED, strings().interactionAlreadyResolved)
                }
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, strings().interactionNotFound)
            }
            rememberResolvedLocked(params.interactionId)
            entry
        }
        resolved.deferred.complete(params.response)
        broadcastResolved(resolved.request, params.response)
    }

    override fun cancel(interactionId: String, reason: String?): Boolean =
        resolveInternal(interactionId, InteractionResponse(InteractionDecision.CANCEL, reason = reason), broadcast = true)

    override fun pending(): List<InteractionRequest> = lock.withLock {
        pendingEntries.values.map { it.request }
    }

    /** Delivers currently pending interactions to a newly subscribed interaction-capable client. */
    fun onClientSubscribed(connectionId: String, acceptsThread: (String) -> Boolean, send: (JsonRpcNotification) -> Unit) {
        val toSend = lock.withLock {
            if (closed) return@withLock emptyList<InteractionRequest>()
            pendingEntries.values.filter { acceptsThread(it.request.threadId) }.map { entry ->
                entry.deliveredTo += connectionId
                entry.request
            }
        }
        toSend.forEach { request ->
            send(encode(InteractionNotifications.REQUESTED, InteractionRequestedNotification(request)))
        }
    }

    /** Cancels pending interactions whose last delivered client just disconnected. */
    fun onConnectionClosed(connectionId: String) {
        val orphaned = lock.withLock {
            val ids = mutableListOf<PendingInteraction>()
            val iterator = pendingEntries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                if (entry.deliveredTo.remove(connectionId) && entry.deliveredTo.isEmpty()) {
                    iterator.remove()
                    rememberResolvedLocked(entry.request.interactionId)
                    ids += entry
                }
            }
            ids
        }
        val response = InteractionResponse(InteractionDecision.CANCEL, reason = strings().interactionCancelledOnDisconnect)
        orphaned.forEach { entry ->
            entry.deferred.complete(response)
            broadcastResolved(entry.request, response)
        }
    }

    /** Cancels every remaining pending interaction when the hub or server shuts down. */
    fun close() {
        val remaining = lock.withLock {
            closed = true
            val drained = pendingEntries.values.toList()
            pendingEntries.clear()
            drained.forEach { rememberResolvedLocked(it.request.interactionId) }
            drained
        }
        val response = InteractionResponse(InteractionDecision.CANCEL, reason = strings().interactionCancelledOnShutdown)
        remaining.forEach { entry ->
            entry.deferred.complete(response)
            broadcastResolved(entry.request, response)
        }
    }

    private fun register(request: InteractionRequest): PendingInteraction = lock.withLock {
        check(!closed) { strings().serverClosed }
        require(request.interactionId !in pendingEntries) { "Duplicate pending interaction '${request.interactionId}'." }
        val normalized = if (request.createdAtEpochMillis == 0L) request.copy(createdAtEpochMillis = nowMillis()) else request
        PendingInteraction(normalized).also { pendingEntries[normalized.interactionId] = it }
    }

    private fun recordDelivery(interactionId: String, delivered: Set<String>) {
        if (delivered.isEmpty()) return
        lock.withLock {
            pendingEntries[interactionId]?.deliveredTo?.addAll(delivered)
        }
    }

    private fun resolveInternal(interactionId: String, response: InteractionResponse, broadcast: Boolean): Boolean {
        val removed = lock.withLock {
            val entry = pendingEntries.remove(interactionId) ?: return false
            rememberResolvedLocked(interactionId)
            entry
        }
        removed.deferred.complete(response)
        if (broadcast) broadcastResolved(removed.request, response)
        return true
    }

    private fun broadcastResolved(request: InteractionRequest, response: InteractionResponse) {
        val payload = InteractionResolvedNotification(
            interactionId = request.interactionId,
            threadId = request.threadId,
            decision = response.decision,
            resolvedAtEpochMillis = nowMillis(),
            reason = response.reason,
        )
        deliverNotification(request.threadId, encode(InteractionNotifications.RESOLVED, payload))
    }

    private fun rememberResolvedLocked(id: String) {
        resolvedIds += id
        while (resolvedIds.size > MAX_REMEMBERED_RESOLVED) {
            resolvedIds.remove(resolvedIds.first())
        }
    }

    private fun <P> encode(method: NotificationMethod<P>, params: P): JsonRpcNotification =
        JsonRpcNotification(method.name, ProtocolJson.encodeToJsonElement(method.params, params))

    private class PendingInteraction(
        val request: InteractionRequest,
        val deferred: CompletableDeferred<InteractionResponse> = CompletableDeferred(),
        val deliveredTo: MutableSet<String> = LinkedHashSet(),
    )

    private companion object {
        const val MAX_REMEMBERED_RESOLVED = 256
    }
}
