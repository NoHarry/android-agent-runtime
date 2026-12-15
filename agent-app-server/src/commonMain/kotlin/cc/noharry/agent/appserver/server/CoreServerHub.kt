package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ClientCapabilities
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.PluginNotifications
import cc.noharry.agent.appserver.protocol.PresentationReports
import cc.noharry.agent.appserver.protocol.PresentationState
import cc.noharry.agent.appserver.protocol.ServerFeaturesParams
import cc.noharry.agent.appserver.protocol.ServerInfo
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.ServerSnapshot
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.appserver.protocol.TrajectorySection
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.DEFAULT_CHANNEL_CAPACITY
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.platform.PlatformReentrantLock
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel

/**
 * Multiplatform server hub owning connected [ServerConnection]s, [StatePublisher] diffs, [CoreServerRoutes],
 * [PresentationLink], and [InteractionRouter] (elicitations). Zero Android or JVM dependencies.
 */
@OptIn(ExperimentalAtomicApi::class)
@ExperimentalAppServerApi
class CoreServerHub internal constructor(
    internal val backend: ServerBackend,
    internal val settings: SettingsBackend,
    internal val main: CoroutineDispatcher,
    internal val scope: CoroutineScope,
    serverInfo: ServerInfo,
    modules: List<RouteModule> = emptyList(),
    internal val strings: AppServerStrings = AppServerStrings.DEFAULT,
    private val hooks: AppServerPlatformHooks = AppServerPlatformHooks.NONE,
    private val startSources: () -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
    private val features: (() -> Set<String>)? = null,
    private val closeSources: () -> Unit = {},
    includeSubagents: Boolean = false,
    dynamicRoute: (String) -> PluginRoute? = { null },
    pluginOverridesBuiltIn: (String) -> Boolean = { false },
    mapFetchModelsError: (Throwable) -> JsonRpcException? = { null },
    private val errorMapper: ((String, Throwable) -> Throwable)? = null,
) {
    private val baseInfo = serverInfo
    private val lock = PlatformReentrantLock()
    private val approvalLock = PlatformReentrantLock()
    private val publisher = StatePublisher()
    private val connections = LinkedHashSet<ServerConnection>()
    private val opened = LinkedHashSet<ServerConnection>()
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val nextConnectionId = AtomicLong(1L)

    private val interactionRouter = InteractionRouter(
        strings = { strings },
        deliverNotification = ::deliverInteractionNotification,
    )

    /** Multiplatform user interaction / MCP elicitation broker wired to interaction requests and notifications. */
    val interactions: InteractionBroker get() = interactionRouter

    internal val routes: CoreServerRoutes = CoreServerRoutes(
        hub = this,
        modules = modules,
        includeSubagents = includeSubagents,
        dynamicRoute = dynamicRoute,
        pluginOverridesBuiltIn = pluginOverridesBuiltIn,
        mapFetchModelsError = mapFetchModelsError,
    )

    internal val presentation: PresentationLink = PresentationLink(this) { strings }

    val serverInfo: ServerInfo get() = features?.let { baseInfo.copy(features = it()) } ?: baseInfo

    val published: ServerState? get() = publisher.published

    val isClosed: Boolean get() = closed.load()

    val connectionCount: Int get() = lock.withLock { connections.size }

    fun featuresChanged() = broadcast(
        JsonRpcNotification(
            PluginNotifications.FEATURES.name,
            ProtocolJson.encodeToJsonElement(
                PluginNotifications.FEATURES.params,
                ServerFeaturesParams(serverInfo.features),
            ),
        ),
    )

    internal fun ensureStarted() {
        check(!closed.load()) { strings.serverClosed }
        if (started.compareAndSet(expectedValue = false, newValue = true)) startSources()
    }

    fun publish(state: ServerState) = publish(state, emptyMap())

    internal fun publish(state: ServerState, removedItemIds: Map<String, Set<Long>>) {
        val publication = publisher.publish(state, removedItemIds)
        val activePendingIds = state.pendingApprovalIds()
        connectionSnapshot().forEach { connection ->
            connection.retainPendingApprovals(activePendingIds)
            connection.deliver(publication)
        }
    }

    fun broadcast(notification: JsonRpcNotification) {
        if (notification.method == ServerNotifications.APPROVAL_RESOLVED.name) {
            runCatching { notification.paramsOf(ServerNotifications.APPROVAL_RESOLVED).pendingId }
                .getOrNull()
                ?.let { cancelPendingApprovals(setOf(it)) }
        }
        val publication = Publication(listOf(Outgoing(notification)), emptyList(), published?.activeSessionId.orEmpty())
        connectionSnapshot().forEach { it.deliver(publication) }
    }

    internal fun respondApproval(pendingId: String, decision: ApprovalDecision) {
        if (pendingId.isBlank()) return
        cancelPendingApprovals(setOf(pendingId))
        approvalLock.withLock {
            if (published?.stillPending(pendingId) != true) return
            backend.respondApproval(pendingId, decision)
        }
    }

    internal fun deleteThread(threadId: String) {
        cancelPendingApprovalsForThread(threadId)
        backend.deleteThread(threadId)
    }

    /** Attaches a client [channel] (such as a [BoundedMessageChannel]) with explicit [queueLimit]. */
    fun attach(channel: MessageChannel, queueLimit: Int = defaultQueueLimit(channel)) {
        connect(channel, queueLimit)
    }

    internal fun connect(channel: MessageChannel, queueLimit: Int = defaultQueueLimit(channel)): ServerConnection = lock.withLock {
        check(!closed.load()) { strings.serverClosed }
        val connId = "conn-${nextConnectionId.fetchAndAdd(1L)}"
        ServerConnection(connId, this, channel, onError, queueLimit).also {
            opened += it
            it.start()
        }
    }

    internal suspend fun follow(connection: ServerConnection, threadId: String): ThreadSnapshot {
        if (connection.isClosed) throw JsonRpcException(JsonRpcErrorCodes.CONNECTION_CLOSED, "connection closed")
        requireReadableThread(threadId)
        val loaded = backend.followTranscript(threadId)
        val now = published
        val items = if (threadId == now?.activeSessionId) now.items else now?.threads?.get(threadId) ?: loaded.items
        connection.addFollowed(threadId)
        if (connection.capabilities?.interactions == true) {
            interactionRouter.onClientSubscribed(connection.id, { it == threadId }, connection::queueNotification)
        }
        return ThreadSnapshot(threadId, items, loaded.hasOlder)
    }

    internal suspend fun requireReadableThread(threadId: String) {
        val readable = backend.threadReadable(threadId) ?: (published?.sessions?.any { it.sessionId == threadId } == true)
        if (!readable) throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "${strings.threadNotFound} $threadId")
    }

    internal fun unfollow(connection: ServerConnection, threadId: String) {
        connection.removeFollowed(threadId)
        if (threadId != published?.activeSessionId) {
            connection.cancelPendingApprovalsForThread(threadId)
        }
        if (!isFollowed(threadId)) backend.unfollowThread(threadId)
    }

    internal fun isFollowed(threadId: String): Boolean = connectionSnapshot().any { it.isFollowing(threadId) }

    internal fun subscribe(connection: ServerConnection, capabilities: ClientCapabilities): ServerSnapshot {
        if (connection.isClosed) throw JsonRpcException(JsonRpcErrorCodes.CONNECTION_CLOSED, "connection closed")
        if (!capabilities.state) {
            lock.withLock { connections += connection }
            replayPendingInteractions(connection, capabilities)
            return ServerSnapshot()
        }
        ensureStarted()
        backend.clientJoined()
        val state = published ?: ServerState()
        lock.withLock { connections += connection }
        replayPendingInteractions(connection, capabilities)
        return state.snapshot().let { snapshot ->
            snapshot.copy(sections = snapshot.sections.filter { capabilities.trajectory || it !is TrajectorySection })
        }
    }

    internal fun onConnectionDisconnected(connection: ServerConnection) {
        interactionRouter.onConnectionClosed(connection.id)
    }

    internal fun remove(connection: ServerConnection) {
        lock.withLock {
            opened -= connection
            connections -= connection
        }
        interactionRouter.onConnectionClosed(connection.id)
        if (connection.capabilities?.presentation == true && presenter() == null) {
            presentation.reported(PresentationState())
        }
        connection.followedSnapshot().filterNot(::isFollowed).forEach(backend::unfollowThread)
    }

    internal fun presenter(): ServerConnection? = connectionSnapshot().lastOrNull { it.capabilities?.presentation == true }

    internal fun clientNotified(connection: ServerConnection, notification: JsonRpcNotification) {
        if (notification.method == PresentationReports.STATE.name && connection == presenter()) {
            presentation.reported(notification.paramsOf(PresentationReports.STATE))
        }
    }

    internal fun isFatalError(error: Throwable): Boolean = hooks.isFatalError(error)

    internal fun mapRequestError(method: String, error: Throwable): Throwable {
        errorMapper?.let { return it(method, error) }
        return when {
            error is CancellationException || error is JsonRpcException || hooks.isFatalError(error) -> error
            hooks.isStorageFailure(error) -> JsonRpcException(JsonRpcErrorCodes.STORAGE_FAILED, error.message ?: strings.storageFailed)
                .also { hooks.logError(TAG, "request $method failed", error) }
            else -> error.also { hooks.logError(TAG, "request $method failed", it) }
        }
    }

    fun close() {
        val toClose = lock.withLock {
            if (!closed.compareAndSet(expectedValue = false, newValue = true)) return
            val snapshot = opened.toList()
            opened.clear()
            connections.clear()
            snapshot
        }
        interactionRouter.close()
        closeSources()
        toClose.forEach { it.close() }
        scope.cancel()
    }

    private fun replayPendingInteractions(connection: ServerConnection, capabilities: ClientCapabilities) {
        if (!capabilities.interactions) return
        interactionRouter.onClientSubscribed(
            connectionId = connection.id,
            acceptsThread = { threadId -> acceptsInteractionThread(connection, threadId) },
            send = connection::queueNotification,
        )
    }

    private fun deliverInteractionNotification(threadId: String, notification: JsonRpcNotification): Set<String> {
        val delivered = LinkedHashSet<String>()
        connectionSnapshot().forEach { conn ->
            if (!conn.isClosed && acceptsInteractionThread(conn, threadId)) {
                conn.queueNotification(notification)
                delivered += conn.id
            }
        }
        return delivered
    }

    private fun acceptsInteractionThread(connection: ServerConnection, threadId: String): Boolean {
        val caps = connection.capabilities ?: return false
        if (!caps.interactions) return false
        val focus = published?.activeSessionId.orEmpty()
        return threadId.isEmpty() || focus.isEmpty() || threadId == focus || connection.isFollowing(threadId)
    }

    private fun cancelPendingApprovals(pendingIds: Set<String>) {
        connectionSnapshot().forEach { it.cancelPendingApprovals(pendingIds) }
    }

    private fun cancelPendingApprovalsForThread(threadId: String) {
        connectionSnapshot().forEach { it.cancelPendingApprovalsForThread(threadId) }
    }

    private fun connectionSnapshot(): List<ServerConnection> = lock.withLock { connections.toList() }

    internal fun defaultQueueLimit(channel: MessageChannel): Int =
        if (channel is BoundedMessageChannel && channel.capacity > 0) channel.capacity else DEFAULT_CHANNEL_CAPACITY

    private companion object {
        const val TAG = "AppServer"
    }
}
