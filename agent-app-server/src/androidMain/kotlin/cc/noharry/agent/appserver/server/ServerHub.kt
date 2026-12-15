package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ClientCapabilities
import cc.noharry.agent.appserver.protocol.ServerInfo
import cc.noharry.agent.appserver.protocol.ServerSnapshot
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.appserver.runtime.AppHost
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

/**
 * Android facade delegating directly to the multiplatform [CoreServerHub] in `commonMain`.
 */
internal class ServerHub(
    val backend: ServerBackend,
    val settings: SettingsBackend,
    val main: CoroutineDispatcher,
    val scope: CoroutineScope,
    serverInfo: ServerInfo,
    modules: List<RouteModule> = emptyList(),
    startSources: () -> Unit = {},
    onError: (Throwable) -> Unit = {},
    features: (() -> Set<String>)? = null,
    closeSourcesForTests: () -> Unit = {},
    strings: AppServerStrings = AppServerStrings.DEFAULT,
    hooks: AppServerPlatformHooks = AppServerPlatformHooks.NONE,
) {
    internal val core: CoreServerHub = CoreServerHub(
        backend = backend,
        settings = settings,
        main = main,
        scope = scope,
        serverInfo = serverInfo,
        modules = modules,
        strings = strings,
        hooks = hooks,
        startSources = startSources,
        onError = onError,
        features = features,
        closeSources = closeSourcesForTests,
        includeSubagents = AppHost.builtIns.subagents,
        dynamicRoute = { method -> AppHost.additions.routes[method] },
        mapFetchModelsError = ::mapAndroidFetchModelsError,
        errorMapper = ServerFaults::answerOf,
    )

    val serverInfo: ServerInfo get() = core.serverInfo
    val routes: CoreServerRoutes get() = core.routes
    val presentation: PresentationLink get() = core.presentation
    val interactions: InteractionBroker get() = core.interactions
    val published: ServerState? get() = core.published
    internal val connectionCount: Int get() = core.connectionCount

    fun featuresChanged() = core.featuresChanged()

    internal fun ensureStarted() = core.ensureStarted()

    internal fun closeForTests() = core.close()

    fun publish(state: ServerState, removedItemIds: Map<String, Set<Long>> = emptyMap()) = core.publish(state, removedItemIds)

    fun broadcast(notification: JsonRpcNotification) = core.broadcast(notification)

    suspend fun follow(connection: ServerConnection, threadId: String): ThreadSnapshot = core.follow(connection, threadId)

    internal suspend fun requireReadableThread(threadId: String) = core.requireReadableThread(threadId)

    internal fun unfollow(connection: ServerConnection, threadId: String) = core.unfollow(connection, threadId)

    internal fun isFollowed(threadId: String): Boolean = core.isFollowed(threadId)

    fun connect(channel: MessageChannel, queueLimit: Int = core.defaultQueueLimit(channel)): ServerConnection = core.connect(channel, queueLimit)

    fun subscribe(connection: ServerConnection, capabilities: ClientCapabilities): ServerSnapshot = core.subscribe(connection, capabilities)

    fun remove(connection: ServerConnection) = core.remove(connection)

    internal fun presenter(): ServerConnection? = core.presenter()

    internal fun clientNotified(connection: ServerConnection, notification: JsonRpcNotification) = core.clientNotified(connection, notification)
}
