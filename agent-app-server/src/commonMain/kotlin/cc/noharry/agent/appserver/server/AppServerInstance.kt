package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ClientCapabilities
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.InteractionRequests
import cc.noharry.agent.appserver.protocol.ServerInfo
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.DEFAULT_CHANNEL_CAPACITY
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.platform.PlatformReentrantLock
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

/**
 * Platform-neutral configuration for starting a scoped [AppServerInstance] via [AppServer.start].
 */
@ExperimentalAppServerApi
data class CoreAppServerConfig(
    val name: String = "app-server",
    val version: String = "",
    val features: Set<String> = emptySet(),
    val approvals: ConfirmationMode = ConfirmationMode.ASK_EVERY_TIME,
    val plugins: List<CoreAppServerPlugin> = emptyList(),
    val pluginRegistry: PluginRegistry? = null,
    val ignoredPlugins: Set<String> = emptySet(),
    val modules: List<RouteModule> = emptyList(),
    val channelCapacity: Int = DEFAULT_CHANNEL_CAPACITY,
    val onError: (Throwable) -> Unit = {},
    val turnExecutor: CoreTurnExecutor? = null,
) {
    init {
        require(name.isNotBlank()) { "App server name must not be blank." }
        val validSpecial = channelCapacity == Channel.RENDEZVOUS || channelCapacity == Channel.BUFFERED || channelCapacity == Channel.UNLIMITED
        require(channelCapacity > 0 || validSpecial) {
            "channelCapacity must be positive or a standard Channel capacity constant, got $channelCapacity"
        }
    }

    internal fun resolvedPlugins(): List<CoreAppServerPlugin> {
        val combined = LinkedHashMap<String, CoreAppServerPlugin>()
        pluginRegistry?.all()?.forEach { combined[it.id] = it }
        plugins.forEach { plugin ->
            require(plugin.id !in combined) { "Two plugins share an id: ${plugin.id}" }
            combined[plugin.id] = plugin
        }
        return combined.values.filterNot { !it.required && it.id in ignoredPlugins }
    }
}

/**
 * Scoped, instance-owned multiplatform app-server lifecycle without global singleton state.
 * Owns its [CorePluginHost], [CoreServerHub], [InteractionBroker], and attached channels until [close] is called.
 */
@OptIn(ExperimentalAtomicApi::class)
@ExperimentalAppServerApi
class AppServerInstance internal constructor(
    val platform: AppServerPlatform,
    val config: CoreAppServerConfig,
    private val scope: CoroutineScope,
    val plugins: CorePluginHost,
    val hub: CoreServerHub,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val ownRequestIds = AtomicLong(1L)
    private val clientLock = PlatformReentrantLock()
    private val ownedClients = mutableListOf<OwnedClient>()

    val interactions: InteractionBroker get() = hub.interactions

    val serverInfo: ServerInfo get() = hub.serverInfo

    val isClosed: Boolean get() = closed.load()

    /** Looks up a typed service published by any running plugin in this server instance. */
    fun <T : Any> service(key: ServiceKey<T>): T? = plugins.service(key)

    /** Creates an in-process [BoundedMessageChannel] pair, attaches the server end, and returns the client end. */
    fun openChannel(capacity: Int = config.channelCapacity): BoundedMessageChannel {
        checkOpen()
        val (clientEnd, serverEnd) = BoundedMessageChannel.pair(capacity = capacity)
        hub.attach(serverEnd, queueLimit = capacity)
        return clientEnd
    }

    /** Attaches an external or bridge [MessageChannel] (such as a [BoundedMessageChannel]) to this server. */
    fun attach(channel: MessageChannel, queueLimit: Int = config.channelCapacity) {
        checkOpen()
        hub.attach(channel, queueLimit = queueLimit)
    }

    /**
     * Opens an in-process [ServerClient] bound to this server over a [BoundedMessageChannel].
     * Call [ServerClient.connect] after configuring any optional client-side handlers (`approvals`, `handle`).
     */
    fun connect(
        clientInfo: ClientInfo = ClientInfo(name = config.name, version = serverInfo.version),
        capabilities: ClientCapabilities = ClientCapabilities(),
        clientScope: CoroutineScope? = null,
        onError: (Throwable) -> Unit = config.onError,
    ): ServerClient {
        checkOpen()
        val channel = openChannel(config.channelCapacity)
        val ownedScope = if (clientScope == null) CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + platform.ioDispatcher) else null
        val client = ServerClient(channel, clientInfo, capabilities, clientScope ?: ownedScope!!, onError)
        clientLock.withLock { ownedClients += OwnedClient(client, ownedScope) }
        return client
    }

    /** Dispatches a single JSON-RPC request directly through this instance's routes on [AppServerPlatform.mainDispatcher]. */
    suspend fun <P, R> request(method: RequestMethod<P, R>, params: P): R {
        checkOpen()
        return withContext(platform.mainDispatcher) {
            val id = JsonPrimitive(ownRequestIds.fetchAndAdd(1L))
            val req = JsonRpcRequest(id, method.name, ProtocolJson.encodeToJsonElement(method.params, params))
            ProtocolJson.decodeFromJsonElement(method.result, hub.routes.handle(req))
        }
    }

    /** Closes every attached connection, cancels pending interactions, stops plugins, and cancels this instance's scope. */
    override fun close() {
        if (!closed.compareAndSet(expectedValue = false, newValue = true)) return
        val clients = clientLock.withLock {
            val copy = ownedClients.toList()
            ownedClients.clear()
            copy
        }
        runCatching { hub.close() }
        clients.forEach { entry ->
            runCatching { entry.client.close() }
            entry.ownedScope?.cancel()
        }
        runCatching { plugins.close() }
        platform.hooks.onStartOnBootChanged(false)
        scope.cancel()
    }

    private fun checkOpen() {
        check(!closed.load()) { platform.strings.serverClosed }
    }

    private class OwnedClient(val client: ServerClient, val ownedScope: CoroutineScope?)
}

@OptIn(ExperimentalAtomicApi::class)
@ExperimentalAppServerApi
internal fun startCoreAppServer(
    platform: AppServerPlatform,
    config: CoreAppServerConfig,
): AppServerInstance {
    val errorHandler = CoroutineExceptionHandler { _, error ->
        if (platform.hooks.isVmFailure(error)) throw error
        platform.hooks.logError("AppServer", "Server scope failure", error)
        config.onError(error)
    }
    val instanceScope = CoroutineScope(SupervisorJob() + platform.ioDispatcher + errorHandler)
    lateinit var hub: CoreServerHub
    var pluginHost: CorePluginHost? = null
    val turnExecutorProvider: () -> CoreTurnExecutor? = {
        config.turnExecutor ?: pluginHost?.service(CoreTurnExecutor.SERVICE_KEY)
    }
    val backend = InMemoryCoreBackend(
        strings = platform.strings,
        defaultConfirmationMode = config.approvals,
        scope = instanceScope,
        mainDispatcher = platform.mainDispatcher,
        ioDispatcher = platform.ioDispatcher,
        turnExecutorProvider = turnExecutorProvider,
        clearPluginData = { clearing -> pluginHost?.clearData(clearing) ?: true },
        isVmFailure = platform.hooks::isVmFailure,
        publishState = { next -> hub.publish(next) },
        currentState = { hub.published ?: ServerState(confirmationMode = config.approvals) },
    )
    hub = buildCoreHub(platform, config, instanceScope, errorHandler, backend, turnExecutorProvider) { checkNotNull(pluginHost) }
    try {
        val host = buildCorePluginHost(platform, config, hub)
        pluginHost = host
        host.onChange = { additions -> onCorePluginAdditionsChanged(platform, hub, additions) }
        host.startAll()
        return AppServerInstance(platform, config, instanceScope, host, hub)
    } catch (failure: Throwable) {
        cleanupFailedStart(platform, pluginHost, hub, instanceScope)
        throw failure
    }
}

private fun onCorePluginAdditionsChanged(
    platform: AppServerPlatform,
    hub: CoreServerHub,
    additions: CorePluginAdditions,
) {
    val shadowed = additions.routes.keys.filter { it in SCOPED_CORE_OWNED_ROUTES || it in CONNECTION_METHODS }
    if (shadowed.isNotEmpty()) {
        platform.hooks.logWarning("AppServer", "Plugin routes shadowed by core routes: $shadowed")
    }
    platform.hooks.onStartOnBootChanged(additions.startsOnBoot)
    if (!hub.isClosed) hub.featuresChanged()
}

private fun cleanupFailedStart(
    platform: AppServerPlatform,
    pluginHost: CorePluginHost?,
    hub: CoreServerHub,
    instanceScope: CoroutineScope,
) {
    runCatching { pluginHost?.close() }
    runCatching { hub.close() }
    runCatching { platform.hooks.onStartOnBootChanged(false) }
    instanceScope.cancel()
}

@ExperimentalAppServerApi
private fun buildCoreHub(
    platform: AppServerPlatform,
    config: CoreAppServerConfig,
    instanceScope: CoroutineScope,
    errorHandler: CoroutineExceptionHandler,
    backend: InMemoryCoreBackend,
    turnExecutorProvider: () -> CoreTurnExecutor?,
    pluginsProvider: () -> CorePluginHost,
): CoreServerHub {
    lateinit var hub: CoreServerHub
    val publishedAdapter = HubPublishedState(
        readState = { hub.published ?: backend.initialState() },
        publish = { next -> hub.publish(next) },
        broadcastNotification = { note -> hub.broadcast(note) },
        scope = instanceScope,
        platform = platform,
    )
    val version = config.version.ifBlank { platform.appVersion }
    hub = CoreServerHub(
        backend = backend,
        settings = backend,
        main = platform.mainDispatcher,
        scope = CoroutineScope(SupervisorJob(instanceScope.coroutineContext[Job]) + platform.ioDispatcher + errorHandler),
        serverInfo = ServerInfo(config.name, version, config.features),
        modules = config.modules,
        strings = platform.strings,
        hooks = platform.hooks,
        startSources = {
            if (hub.published == null) hub.publish(backend.initialState())
            pluginsProvider().publishInto(publishedAdapter)
        },
        onError = config.onError,
        features = { config.features + pluginsProvider().additions.offers },
        dynamicRoute = { method -> pluginsProvider().additions.routes[method] },
        pluginOverridesBuiltIn = { method ->
            method !in SCOPED_CORE_OWNED_ROUTES &&
                (method !in SCOPED_TURN_ROUTES || turnExecutorProvider() == null)
        },
    )
    return hub
}

@OptIn(ExperimentalAtomicApi::class)
@ExperimentalAppServerApi
private fun buildCorePluginHost(
    platform: AppServerPlatform,
    config: CoreAppServerConfig,
    hub: CoreServerHub,
): CorePluginHost {
    val requestIds = AtomicLong(1L)
    return CorePluginHost(
        platform = platform,
        plugins = config.resolvedPlugins(),
        store = platform.pluginSwitches,
        interactions = hub.interactions,
        baseFeatures = { config.features },
        requestHandler = { method, params ->
            dispatchTypedRequest(platform, hub, requestIds, method, params)
        },
    )
}

@OptIn(ExperimentalAtomicApi::class)
@Suppress("UNCHECKED_CAST")
private suspend fun dispatchTypedRequest(
    platform: AppServerPlatform,
    hub: CoreServerHub,
    requestIds: AtomicLong,
    method: RequestMethod<*, *>,
    params: Any?,
): Any? {
    val typed = method as RequestMethod<Any?, Any?>
    return withContext(platform.mainDispatcher) {
        val req = JsonRpcRequest(
            id = JsonPrimitive(requestIds.fetchAndAdd(1L)),
            method = typed.name,
            params = ProtocolJson.encodeToJsonElement(typed.params, params),
        )
        ProtocolJson.decodeFromJsonElement(typed.result, hub.routes.handle(req))
    }
}

private class HubPublishedState(
    private val readState: () -> ServerState,
    private val publish: (ServerState) -> Unit,
    private val broadcastNotification: (JsonRpcNotification) -> Unit,
    private val scope: CoroutineScope,
    private val platform: AppServerPlatform,
) : PublishedState {
    override val current: ServerState get() = readState()

    override fun update(change: ServerState.() -> ServerState) {
        publish(readState().change())
    }

    override fun <T> follow(flow: Flow<T>, into: ServerState.(T) -> ServerState) {
        scope.launch(platform.mainDispatcher) {
            try {
                flow.collect { value -> update { into(value) } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                platform.hooks.logWarning("AppServer", "state follow failed", failure)
            }
        }
    }

    override fun broadcast(notification: JsonRpcNotification) = broadcastNotification(notification)
}

private val SCOPED_CORE_OWNED_ROUTES = setOf(
    ClientRequests.THREAD_LIST.name,
    ClientRequests.THREAD_START.name,
    ClientRequests.THREAD_SELECT.name,
    ClientRequests.THREAD_DELETE.name,
    ClientRequests.THREAD_READ.name,
    ClientRequests.THREAD_READ_OLDER.name,
    ClientRequests.APPROVAL_RESPOND.name,
    InteractionRequests.RESPOND.name,
    SettingsRequests.DATA_CLEAR.name,
    SettingsRequests.RUN_SET.name,
)

private val SCOPED_TURN_ROUTES = setOf(
    ClientRequests.TURN_START.name,
    ClientRequests.TURN_STEER.name,
    ClientRequests.TURN_INTERRUPT.name,
)
