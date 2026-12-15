package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ApprovalRequest
import cc.noharry.agent.appserver.protocol.ClientCapabilities
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfirmationStatus
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.PROTOCOL_VERSION
import cc.noharry.agent.appserver.protocol.ServerRequests
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.protocol.jsonrpc.resultOf
import cc.noharry.agent.appserver.protocol.transport.DEFAULT_CHANNEL_CAPACITY
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.platform.PlatformReentrantLock
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement

/**
 * One client of [hub]: answers its requests through the hub's backend and routes, and sends it what each publication
 * or interaction notification holds for it, in order. Wired directly to P1-02's bounded [MessageChannel].
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ServerConnection(
    internal val id: String,
    private val hub: CoreServerHub,
    private val channel: MessageChannel,
    private val onError: (Throwable) -> Unit,
    queueLimit: Int = DEFAULT_CHANNEL_CAPACITY,
) {
    private val followLock = PlatformReentrantLock()
    private val followedSet = LinkedHashSet<String>()
    private val approvalLock = PlatformReentrantLock()
    private val pendingApprovals = LinkedHashMap<String, PendingApproval>()

    private data class PendingApproval(val threadId: String, val job: Job)

    /** What the client took on in its handshake; null until then. */
    @Volatile var capabilities: ClientCapabilities? = null
        private set

    private val closedFlag = AtomicBoolean(false)

    /** The client went away; the hub no longer counts it, or never will. */
    internal val isClosed: Boolean get() = closedFlag.load()

    private val outgoing = Channel<JsonRpcMessage>(queueLimit)
    @Volatile private var senderJob: Job? = null
    private val peer = JsonRpcPeer(
        channel = channel,
        scope = hub.scope,
        onRequest = ::answer,
        onNotification = { notification -> withContext(hub.main) { hub.clientNotified(this@ServerConnection, notification) } },
        onClosed = ::closed,
        onError = ::reportPeerError,
    )

    internal fun addFollowed(threadId: String) = followLock.withLock {
        followedSet += threadId
    }

    internal fun removeFollowed(threadId: String) = followLock.withLock {
        followedSet -= threadId
    }

    internal fun isFollowing(threadId: String): Boolean = followLock.withLock {
        threadId in followedSet
    }

    internal fun followedSnapshot(): Set<String> = followLock.withLock {
        LinkedHashSet(followedSet)
    }

    fun start() {
        peer.start()
        senderJob = hub.scope.launch {
            try {
                for (message in outgoing) channel.send(message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (gone: ClosedSendChannelException) {
                if (closedFlag.compareAndSet(expectedValue = false, newValue = true)) {
                    onError(gone)
                    finishClose(null)
                }
            } catch (failed: Throwable) {
                if (hub.isFatalError(failed)) throw failed
                if (closedFlag.compareAndSet(expectedValue = false, newValue = true)) {
                    onError(failed)
                    finishClose(null)
                }
            }
        }
    }

    internal fun deliver(publication: Publication) {
        val taken = capabilities?.takeIf { it.state } ?: return
        publication.notifications.forEach { item ->
            if (item.trajectory && !taken.trajectory) return@forEach
            if (item.thread != null && !isFollowing(item.thread)) return@forEach
            queue(item.notification)
        }
        if (taken.approvals) {
            publication.asks
                .filter { it.threadId == publication.focusThreadId || isFollowing(it.threadId) }
                .forEach(::ask)
        }
    }

    internal val peerForTest: JsonRpcPeer get() = peer

    internal fun pendingApprovalCountForTest(): Int = approvalLock.withLock { pendingApprovals.size }

    internal fun cancelPendingApprovals(pendingIds: Set<String>) {
        if (pendingIds.isEmpty()) return
        val cancelled = approvalLock.withLock {
            pendingIds.mapNotNull { pendingApprovals.remove(it)?.job }
        }
        cancelled.forEach { it.cancel() }
    }

    internal fun retainPendingApprovals(activePendingIds: Set<String>) {
        val cancelled = approvalLock.withLock {
            val stale = pendingApprovals.keys.filter { it !in activePendingIds }
            stale.mapNotNull { pendingApprovals.remove(it)?.job }
        }
        cancelled.forEach { it.cancel() }
    }

    internal fun cancelPendingApprovalsForThread(threadId: String) {
        val cancelled = approvalLock.withLock {
            val matching = pendingApprovals.entries.filter { it.value.threadId == threadId }.map { it.key }
            matching.mapNotNull { pendingApprovals.remove(it)?.job }
        }
        cancelled.forEach { it.cancel() }
    }

    internal fun cancelAllPendingApprovals() {
        val cancelled = approvalLock.withLock {
            val jobs = pendingApprovals.values.map { it.job }
            pendingApprovals.clear()
            jobs
        }
        cancelled.forEach { it.cancel() }
    }

    fun close(cause: Throwable? = null) {
        if (closedFlag.compareAndSet(expectedValue = false, newValue = true)) {
            finishClose(cause)
        } else {
            cancelAllPendingApprovals()
            outgoing.cancel()
            if (cause != null) channel.close(cause)
            senderJob?.cancel()
            peer.close()
        }
    }

    suspend fun <P, R> request(method: RequestMethod<P, R>, params: P): R = peer.request(method, params)

    internal fun <P> notify(method: NotificationMethod<P>, params: P) {
        queue(JsonRpcNotification(method.name, ProtocolJson.encodeToJsonElement(method.params, params)))
    }

    internal fun queueNotification(notification: JsonRpcNotification) {
        queue(notification)
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun queue(message: JsonRpcMessage) {
        if (isClosed) return
        if (outgoing.trySend(message).isFailure && !outgoing.isClosedForSend) {
            val overflow = IllegalStateException("client stopped reading; disconnected")
            if (closedFlag.compareAndSet(expectedValue = false, newValue = true)) {
                onError(overflow)
                finishClose(overflow)
            }
        }
    }

    private fun ask(request: ApprovalRequest) {
        if (isClosed) return
        val launched = hub.scope.launch(start = CoroutineStart.LAZY) {
            try {
                val answer = try {
                    peer.request(ServerRequests.APPROVAL_REQUEST, request)
                } catch (error: JsonRpcException) {
                    onError(error)
                    return@launch
                }
                removePendingApproval(request.pendingId, coroutineContext[Job])
                withContext(hub.main) {
                    if (hub.published?.stillPending(request.pendingId) == true) {
                        hub.respondApproval(request.pendingId, answer.decision)
                    }
                }
            } finally {
                removePendingApproval(request.pendingId, coroutineContext[Job])
            }
        }
        var replaced: Job? = null
        val shouldStart = approvalLock.withLock {
            if (isClosed) {
                false
            } else {
                replaced = pendingApprovals.put(request.pendingId, PendingApproval(request.threadId, launched))?.job
                true
            }
        }
        replaced?.cancel()
        if (shouldStart) launched.start() else launched.cancel()
    }

    private fun removePendingApproval(pendingId: String, job: Job?) {
        approvalLock.withLock {
            if (pendingApprovals[pendingId]?.job === job) {
                pendingApprovals.remove(pendingId)
            }
        }
    }

    private suspend fun answer(request: JsonRpcRequest): JsonElement? = try {
        handle(request)
    } catch (failure: Throwable) {
        throw hub.mapRequestError(request.method, failure)
    }

    private suspend fun handle(request: JsonRpcRequest): JsonElement? {
        if (request.method == ClientRequests.INITIALIZE.name) return initialize(request)
        if (capabilities == null) throw JsonRpcException(JsonRpcErrorCodes.NOT_INITIALIZED, hub.strings.notInitialized)
        return withContext(hub.main) {
            when (request.method) {
                ClientRequests.THREAD_SUBSCRIBE.name ->
                    resultOf(
                        ClientRequests.THREAD_SUBSCRIBE,
                        hub.follow(this@ServerConnection, request.paramsOf(ClientRequests.THREAD_SUBSCRIBE).threadId),
                    )
                ClientRequests.THREAD_UNSUBSCRIBE.name -> {
                    hub.unfollow(this@ServerConnection, request.paramsOf(ClientRequests.THREAD_UNSUBSCRIBE).threadId)
                    resultOf(ClientRequests.THREAD_UNSUBSCRIBE, Empty)
                }
                else -> hub.routes.handle(request)
            }
        }
    }

    private suspend fun initialize(request: JsonRpcRequest): JsonElement {
        val params = request.paramsOf(ClientRequests.INITIALIZE)
        hub.backend.ready()
        val snapshot = withContext(hub.main) {
            capabilities = params.capabilities
            hub.subscribe(this@ServerConnection, params.capabilities)
        }
        return resultOf(ClientRequests.INITIALIZE, InitializeResult(PROTOCOL_VERSION, hub.serverInfo, snapshot))
    }

    private fun reportPeerError(error: Throwable) {
        if (!isClosed) onError(error)
    }

    private fun closed() {
        if (closedFlag.compareAndSet(expectedValue = false, newValue = true)) {
            finishClose(null)
        }
    }

    private fun finishClose(cause: Throwable?) {
        cancelAllPendingApprovals()
        outgoing.cancel()
        if (cause != null) channel.close(cause) else channel.close()
        senderJob?.cancel()
        peer.close()
        hub.onConnectionDisconnected(this)
        hub.scope.launch(hub.main) { hub.remove(this@ServerConnection) }
    }
}

internal fun ServerState.pendingApprovalIds(): Set<String> = liveItems().values.asSequence()
    .flatten()
    .filterIsInstance<ConversationItem.ConfirmationItem>()
    .filter { it.status == ConfirmationStatus.PENDING }
    .mapTo(HashSet()) { it.pendingId }

private fun ServerState.stillPending(pendingId: String): Boolean = liveItems().values.any { items ->
    items.any { it is ConversationItem.ConfirmationItem && it.pendingId == pendingId && it.status == ConfirmationStatus.PENDING }
}

/** Requests a connection answers itself, beside the server's routes ([CoreServerRoutes]). */
internal val CONNECTION_METHODS = setOf(
    ClientRequests.INITIALIZE.name,
    ClientRequests.THREAD_SUBSCRIBE.name,
    ClientRequests.THREAD_UNSUBSCRIBE.name,
)
