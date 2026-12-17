package cc.noharry.agent.appserver.core

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionResyncRequiredNotification
import cc.noharry.agent.appserver.rpc.RpcErrorMapper
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionId
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/** Backpressure and delivery telemetry for one [ServerConnectionSession]. */
internal data class ConnectionStreamMetrics(
    val sentDurable: Long, val sentProvisional: Long, val droppedProvisional: Long, val durableOverflows: Long,
)

/**
 * Per-connection state for one JSON-RPC client connected to [AppServer].
 *
 * Strictly separates Channel A (durable queue — never silently dropped; emits `session/resyncRequired` with
 * exact `lastCursorSeq` on overflow) from Channel B (provisional queue — bounded & droppable under backpressure).
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ServerConnectionSession(
    val connectionId: String,
    private val sendRawNotification: suspend (JsonRpcNotification) -> Unit,
    private val sendRawRequest: suspend (String, JsonElement?) -> JsonElement?,
    scope: CoroutineScope,
    provisionalCapacity: Int = DEFAULT_OUTBOUND_CAPACITY,
    durableCapacity: Int = DEFAULT_DURABLE_CAPACITY,
) {
    private val stateMutex = Mutex()
    private var initialized: Boolean = false
    private var boundCeiling: ConnectionCeiling = ConnectionCeiling(interactive = false)
    private var pinnedCanonicalEndpoint: String? = null
    private var focusedSessionId: SessionId? = null
    private val subscriptions = LinkedHashMap<SessionId, SessionCursor>()
    private val overflowedSessions = LinkedHashSet<SessionId>()
    private var closed: Boolean = false

    private val sentDurable = AtomicLong(0L)
    private val sentProvisional = AtomicLong(0L)
    private val droppedProvisional = AtomicLong(0L)
    private val durableOverflows = AtomicLong(0L)

    private data class DurableEntry(val notif: JsonRpcNotification, val sessionId: SessionId?, val cursorSeq: Long?)

    private val resyncOutbound = Channel<JsonRpcNotification>(capacity = Channel.UNLIMITED)
    private val durableOutbound = Channel<DurableEntry>(capacity = durableCapacity.coerceAtLeast(1))
    private val provisionalOutbound = Channel<JsonRpcNotification>(capacity = provisionalCapacity.coerceAtLeast(1))
    private val pumpJob: Job = scope.launch { drainOutbound() }

    suspend fun bindInitialize(ceiling: ConnectionCeiling, currentCanonicalEndpoint: String?): ConnectionCeiling =
        stateMutex.withLock {
            if (initialized) throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_CONFLICT, "Connection '$connectionId' is already initialized.")
            val effectiveEndpoint = ceiling.pinnedCanonicalEndpoint ?: currentCanonicalEndpoint
            boundCeiling = ceiling.copy(pinnedCanonicalEndpoint = effectiveEndpoint)
            pinnedCanonicalEndpoint = effectiveEndpoint
            initialized = true
            boundCeiling
        }

    suspend fun requireInitialized(method: String): ConnectionCeiling = stateMutex.withLock {
        if (!initialized) throw RpcErrorMapper.notInitialized(method)
        boundCeiling
    }

    /** Fails closed when a competing connection switched the server's active canonical endpoint. */
    suspend fun requireEndpointUnchanged(currentCanonicalEndpoint: String?, method: String) {
        val pinned = stateMutex.withLock { pinnedCanonicalEndpoint }
        if (pinned != null && currentCanonicalEndpoint != null && pinned != currentCanonicalEndpoint) {
            throw RpcErrorMapper.rejected(
                RpcErrorMapper.CODE_ENDPOINT_CHANGED,
                "Active endpoint changed from '$pinned' to '$currentCanonicalEndpoint'; re-connect before calling '$method'.",
                mapOf("pinnedEndpoint" to pinned, "currentEndpoint" to currentCanonicalEndpoint),
            )
        }
    }

    suspend fun setFocus(sessionId: SessionId?) = stateMutex.withLock { focusedSessionId = sessionId }
    suspend fun focusedSession(): SessionId? = stateMutex.withLock { focusedSessionId }
    suspend fun subscribe(sessionId: SessionId, cursor: SessionCursor) = stateMutex.withLock {
        overflowedSessions.remove(sessionId)
        subscriptions[sessionId] = cursor
        if (focusedSessionId == null) focusedSessionId = sessionId
    }
    suspend fun unsubscribe(sessionId: SessionId): Boolean = stateMutex.withLock {
        overflowedSessions.remove(sessionId)
        subscriptions.remove(sessionId) != null
    }
    suspend fun isSubscribed(sessionId: SessionId): Boolean = stateMutex.withLock { sessionId in subscriptions }
    suspend fun subscriptionCursor(sessionId: SessionId): SessionCursor? = stateMutex.withLock { subscriptions[sessionId] }
    suspend fun isInteractiveSubscriber(sessionId: SessionId): Boolean = stateMutex.withLock {
        initialized && boundCeiling.interactive && sessionId in subscriptions
    }
    suspend fun isInitialized(): Boolean = stateMutex.withLock { initialized }
    suspend fun ceiling(): ConnectionCeiling = stateMutex.withLock { boundCeiling }

    /**
     * Enqueues a Channel A durable notification; cursor advances ONLY AFTER wire delivery succeeds.
     * On overflow, does NOT silently drop or advance cursor; marks session resync-pending and emits `session/resyncRequired`.
     */
    suspend fun <P> deliverDurable(
        method: NotificationMethod<P>, params: P, sessionId: SessionId? = null, cursorSeq: Long? = null,
    ): Boolean {
        val notif = JsonRpcNotification(method.name, ProtocolJson.encodeToJsonElement(method.params, params))
        if (durableOutbound.trySend(DurableEntry(notif, sessionId, cursorSeq)).isSuccess) return true
        durableOverflows.fetchAndAdd(1L)
        val lastCursor = stateMutex.withLock {
            if (sessionId != null) { overflowedSessions += sessionId; subscriptions[sessionId]?.seq ?: 0L } else 0L
        }
        val resyncPayload = ProtocolJson.encodeToJsonElement(
            ServerNotifications.SESSION_RESYNC_REQUIRED.params,
            SessionResyncRequiredNotification(sessionId?.value, lastCursor, "DURABLE_QUEUE_OVERFLOW"),
        )
        resyncOutbound.trySend(JsonRpcNotification(ServerNotifications.SESSION_RESYNC_REQUIRED.name, resyncPayload))
        return false
    }

    /** Enqueues a Channel B provisional notification (drops immediately under backpressure; never blocks turns). */
    fun <P> tryNotifyProvisional(method: NotificationMethod<P>, params: P): Boolean {
        val notif = JsonRpcNotification(method.name, ProtocolJson.encodeToJsonElement(method.params, params))
        if (provisionalOutbound.trySend(notif).isSuccess) return true
        droppedProvisional.fetchAndAdd(1L)
        return false
    }

    /** Sends a typed server->client JSON-RPC request (e.g. `approval/request`). */
    suspend fun <P, R> requestClient(method: RequestMethod<P, R>, params: P): R {
        val encoded = ProtocolJson.encodeToJsonElement(method.params, params)
        val raw = sendRawRequest(method.name, encoded)
            ?: throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_INTERACTION_UNAVAILABLE, "Empty client response for '${method.name}'.")
        return ProtocolJson.decodeFromJsonElement(method.result, raw)
    }

    fun metrics(): ConnectionStreamMetrics =
        ConnectionStreamMetrics(sentDurable.load(), sentProvisional.load(), droppedProvisional.load(), durableOverflows.load())

    suspend fun close() {
        val shouldCancel = stateMutex.withLock { if (closed) return; closed = true; subscriptions.clear(); true }
        if (shouldCancel) { resyncOutbound.close(); durableOutbound.close(); provisionalOutbound.close(); pumpJob.cancel() }
    }

    private suspend fun drainOutbound() {
        try {
            while (true) {
                val (entry, isDurable) = select<Pair<DurableEntry, Boolean>?> {
                    resyncOutbound.onReceiveCatching { it.getOrNull()?.let { n -> DurableEntry(n, null, null) to true } }
                    durableOutbound.onReceiveCatching { it.getOrNull()?.let { e -> e to true } }
                    provisionalOutbound.onReceiveCatching { it.getOrNull()?.let { n -> DurableEntry(n, null, null) to false } }
                } ?: break
                if (isDurable && entry.sessionId != null && stateMutex.withLock { entry.sessionId in overflowedSessions }) continue
                val ok = try {
                    sendRawNotification(entry.notif); true
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }
                if (!ok) {
                    if (isDurable) break
                    continue
                }
                if (isDurable) {
                    sentDurable.fetchAndAdd(1L)
                    advanceCursor(entry.sessionId, entry.cursorSeq)
                } else {
                    sentProvisional.fetchAndAdd(1L)
                }
            }
        } catch (_: CancellationException) {
            // Normal disconnect teardown; never cancels running turns.
        }
    }

    private suspend fun advanceCursor(sessionId: SessionId?, cursorSeq: Long?) {
        if (sessionId == null || cursorSeq == null) return
        stateMutex.withLock {
            val prev = subscriptions[sessionId]
            if (prev != null && cursorSeq > prev.seq) subscriptions[sessionId] = SessionCursor(cursorSeq)
        }
    }

    companion object {
        const val DEFAULT_OUTBOUND_CAPACITY: Int = 64
        const val DEFAULT_DURABLE_CAPACITY: Int = 256

        fun overPeer(
            connectionId: String, peer: JsonRpcPeer, scope: CoroutineScope,
            provisionalCapacity: Int = DEFAULT_OUTBOUND_CAPACITY, durableCapacity: Int = DEFAULT_DURABLE_CAPACITY,
        ): ServerConnectionSession = ServerConnectionSession(
            connectionId = connectionId,
            sendRawNotification = { n -> peer.notify(NotificationMethod(n.method, JsonElement.serializer()), n.params ?: JsonNull) },
            sendRawRequest = { name, params -> peer.request(RequestMethod(name, JsonElement.serializer(), JsonElement.serializer()), params ?: JsonNull) },
            scope = scope, provisionalCapacity = provisionalCapacity, durableCapacity = durableCapacity,
        )
    }
}
