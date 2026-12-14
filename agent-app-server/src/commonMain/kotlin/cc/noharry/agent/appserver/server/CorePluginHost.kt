package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.PluginView
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolProvider
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel

/**
 * Multiplatform app-server plugin registered explicitly through [PluginRegistry] or [CoreAppServerConfig.plugins].
 * Zero Android or JVM reflection dependencies: runs identically on JVM, Android, and iOS.
 */
@ExperimentalAppServerApi
interface CoreAppServerPlugin {
    /** Stable unique identifier for this plugin across versions. */
    val id: String

    /** Plugin ids that must be running before this plugin starts; stopping one stops this plugin first. */
    val needs: Set<String> get() = emptySet()

    /** Required plugins cannot be disabled or removed and fail startup fast on error. */
    val required: Boolean get() = false

    /** Registers this plugin's contributions into [ctx]; all contributions are revoked when stopped. */
    fun apply(ctx: CorePluginContext)

    /** Clears conversation/host data while this plugin is disabled; returns false if data could not be removed. */
    fun clearWhileOff(platform: AppServerPlatform, clearing: DataClearing): Boolean = true

    /** Whether host-stream data under [id] survives runtime-data clears unless explicitly named in [DataClearing.also]. */
    val preserveHostDataOnClear: Boolean get() = false
}

/** Platform-neutral context passed to [CoreAppServerPlugin.apply]. */
@ExperimentalAppServerApi
interface CorePluginContext : ServiceLookup {
    val platform: AppServerPlatform
    val scope: CoroutineScope
    val interactions: InteractionBroker

    fun onStop(block: () -> Unit)
    fun routes(module: RouteModule)
    fun offer(feature: String)
    fun offers(feature: String): Boolean
    fun tools(askBeforeActions: Boolean = false, provide: (mounted: List<ToolProvider>) -> List<ToolProvider>)
    fun wrapTools(wrap: (ToolProvider) -> ToolProvider)
    fun skills(skills: List<PluginSkill>)
    fun rules(rules: List<String>)
    fun mcpServers(servers: List<PluginMcpServer>)
    fun hooks(hooks: List<RuntimeHook>)
    fun startOnBoot(clockChanged: () -> Unit = {})
    fun onClearData(clear: (DataClearing) -> Boolean)
    fun publish(block: PublishedState.() -> Unit)
    fun <T : Any> provide(key: ServiceKey<T>, service: T)
    suspend fun <P, R> request(method: RequestMethod<P, R>, params: P): R
}

/** Tool providers registered by a running [CoreAppServerPlugin]. */
class CorePluginTools(
    val askBeforeActions: Boolean,
    val provide: (List<ToolProvider>) -> List<ToolProvider>,
)

/** Immutable snapshot of everything currently running [CoreAppServerPlugin]s contribute to the server. */
class CorePluginAdditions(
    val offers: Set<String> = emptySet(),
    val routes: Map<String, PluginRoute> = emptyMap(),
    val skills: List<PluginSkill> = emptyList(),
    val rules: List<String> = emptyList(),
    val mcpServers: List<PluginMcpServer> = emptyList(),
    val hooks: List<RuntimeHook> = emptyList(),
    val tools: List<CorePluginTools> = emptyList(),
    val toolWrappers: List<(ToolProvider) -> ToolProvider> = emptyList(),
    val dataClearers: List<(DataClearing) -> Boolean> = emptyList(),
    val preservedHostNamespaces: Set<String> = emptySet(),
    val clockChanged: List<() -> Unit> = emptyList(),
    private val services: Map<ServiceKey<*>, Any> = emptyMap(),
) : ServiceLookup {
    val startsOnBoot: Boolean get() = clockChanged.isNotEmpty()

    override fun <T : Any> service(key: ServiceKey<T>): T? = services[key]?.let(key::cast)

    fun clearData(clearing: DataClearing, onWarning: (String, Throwable) -> Unit = { _, _ -> }): Boolean =
        dataClearers.map { clear ->
            runCatching { clear(clearing) }.onFailure { onWarning("a plugin did not clear its data", it) }.getOrDefault(false)
        }.all { it }

    companion object {
        val NONE: CorePluginAdditions = CorePluginAdditions()
    }
}

/**
 * Explicit programmatic registry for multiplatform [CoreAppServerPlugin]s (no manifest/reflection discovery).
 */
@ExperimentalAppServerApi
class PluginRegistry {
    private val lock = PlatformReentrantLock()
    private val plugins = LinkedHashMap<String, CoreAppServerPlugin>()

    fun register(plugin: CoreAppServerPlugin): PluginRegistry = apply {
        require(plugin.id.isNotBlank()) { "Plugin id must not be blank." }
        lock.withLock {
            require(plugin.id !in plugins) { "Two plugins share an id: ${plugin.id}" }
            plugins[plugin.id] = plugin
        }
    }

    fun registerAll(items: Iterable<CoreAppServerPlugin>): PluginRegistry = apply {
        items.forEach(::register)
    }

    fun unregister(id: String): Boolean = lock.withLock { plugins.remove(id) != null }

    operator fun get(id: String): CoreAppServerPlugin? = lock.withLock { plugins[id] }

    operator fun contains(id: String): Boolean = lock.withLock { id in plugins }

    fun all(): List<CoreAppServerPlugin> = lock.withLock { plugins.values.toList() }

    val size: Int get() = lock.withLock { plugins.size }

    companion object {
        fun of(vararg plugins: CoreAppServerPlugin): PluginRegistry = PluginRegistry().registerAll(plugins.asList())
    }
}

/**
 * Platform-neutral plugin host managing explicit [CoreAppServerPlugin] registration, topological dependency
 * lifecycle, fault isolation, and typed [ServiceKey] service lookup across JVM, Android, and iOS.
 */
@ExperimentalAppServerApi
class CorePluginHost(
    private val platform: AppServerPlatform,
    plugins: List<CoreAppServerPlugin> = emptyList(),
    discovered: List<CoreAppServerPlugin> = emptyList(),
    private val store: PluginSwitches = platform.pluginSwitches,
    private val interactions: InteractionBroker = NoOpInteractionBroker,
    private val baseFeatures: () -> Set<String> = { emptySet() },
    private val requestHandler: suspend (RequestMethod<*, *>, Any?) -> Any? = { method, _ ->
        throw JsonRpcException(JsonRpcErrorCodes.METHOD_NOT_FOUND, method.name)
    },
) : ServiceLookup {
    @Volatile
    var additions: CorePluginAdditions = CorePluginAdditions.NONE
        private set

    var onChange: (CorePluginAdditions) -> Unit = {}

    private val engine = PluginLifecycleEngine(
        listedPlugins = plugins,
        discoveredPlugins = discovered,
        store = store,
        main = platform.mainDispatcher,
        adapter = CoreAdapter(),
    )

    fun startAll() = engine.startAll()

    fun add(plugin: CoreAppServerPlugin) = engine.add(plugin)

    fun replace(plugin: CoreAppServerPlugin): CoreAppServerPlugin = engine.replace(plugin)

    fun remove(id: String) = engine.remove(id)

    fun setEnabled(id: String, enabled: Boolean): List<PluginView> {
        engine.setEnabled(id, enabled)
        return views()
    }

    fun publishInto(published: PublishedState) = engine.publishInto(published)

    fun views(): List<PluginView> = engine.baseViews().map { it.second }

    fun stateOf(id: String): PluginState? = engine.stateOf(id)

    fun plugin(id: String): CoreAppServerPlugin? = engine.plugin(id)

    fun plugins(): List<CoreAppServerPlugin> = engine.allPlugins()

    override fun <T : Any> service(key: ServiceKey<T>): T? =
        engine.runningValues().firstNotNullOfOrNull { it.services[key] }?.let(key::cast)

    /**
     * Invokes every registered plugin's data clearing hook: active plugins via `onClearData`, and
     * disabled/stopped plugins via [CoreAppServerPlugin.clearWhileOff]. Returns true only if every clearer succeeded.
     */
    fun clearData(clearing: DataClearing): Boolean {
        val current = additions
        val clearers = if (current === CorePluginAdditions.NONE && plugins().isNotEmpty()) {
            plugins().map { plugin -> { request: DataClearing -> plugin.clearWhileOff(platform, request) } }
        } else {
            current.dataClearers
        }
        return clearers.map { clear ->
            runCatching { clear(clearing) }
                .onFailure { platform.hooks.logWarning(TAG, "a plugin did not clear its data", it) }
                .getOrDefault(false)
        }.all { it }
    }

    fun close() {
        onChange = {}
        engine.close()
        additions = CorePluginAdditions.NONE
    }

    private inner class CoreAdapter : PluginLifecycleAdapter<CoreAppServerPlugin, RunningCorePlugin> {
        override fun idOf(plugin: CoreAppServerPlugin): String = plugin.id
        override fun needsOf(plugin: CoreAppServerPlugin): Set<String> = plugin.needs
        override fun isRequired(plugin: CoreAppServerPlugin): Boolean = plugin.required

        override fun createRunning(
            plugin: CoreAppServerPlugin,
            scope: CoroutineScope,
            fault: (Throwable) -> Unit,
        ): RunningCorePlugin = RunningCorePlugin(
            id = plugin.id,
            platform = platform,
            scope = scope,
            interactions = interactions,
            lookup = { key -> service(key) },
            offersCheck = { feature -> feature in baseFeatures() || feature in additions.offers },
            requestHandler = requestHandler,
            fault = fault,
        )

        override fun applyPlugin(plugin: CoreAppServerPlugin, running: RunningCorePlugin) = plugin.apply(running)

        override fun startPublishing(running: RunningCorePlugin, state: PublishedState) = running.startPublishing(state)

        override fun stopRunning(running: RunningCorePlugin) = running.stop()

        override fun onRefresh(allPlugins: List<CoreAppServerPlugin>, running: Map<String, RunningCorePlugin>) {
            additions = buildAdditions(allPlugins, running)
            onChange(additions)
        }

        override fun isVmFailure(error: Throwable): Boolean = platform.hooks.isVmFailure(error)
        override fun isFatal(error: Throwable): Boolean = platform.hooks.isFatalError(error)
        override fun reportFault(pluginId: String, error: Throwable) = platform.hooks.logError(TAG, "Plugin $pluginId failed", error)
        override fun logWarning(message: String, error: Throwable?) = platform.hooks.logWarning(TAG, message, error)
    }

    private fun buildAdditions(
        allPlugins: List<CoreAppServerPlugin>,
        running: Map<String, RunningCorePlugin>,
    ): CorePluginAdditions {
        val active = running.values.toList()
        val offClearers = allPlugins.filter { it.id !in running }.map { plugin ->
            { clearing: DataClearing -> plugin.clearWhileOff(platform, clearing) }
        }
        return CorePluginAdditions(
            offers = active.flatMapTo(LinkedHashSet()) { it.offers },
            routes = active.flatMap { it.routes.entries }.associate { it.key to it.value },
            skills = active.flatMap { it.skills }.distinctBy { it.name },
            rules = active.flatMap { it.rules },
            mcpServers = active.flatMap { it.mcpServers },
            hooks = active.flatMap { it.hooks },
            tools = active.flatMap { it.tools },
            toolWrappers = active.flatMap { it.wrappers },
            dataClearers = active.flatMap { it.clearers } + offClearers,
            preservedHostNamespaces = allPlugins.filter { it.preserveHostDataOnClear }.mapTo(LinkedHashSet()) { it.id },
            clockChanged = active.flatMap { it.clocks },
            services = active.asReversed().fold(emptyMap()) { acc, plugin -> acc + plugin.services },
        )
    }

    private companion object {
        const val TAG = "AppServer"
    }
}

@ExperimentalAppServerApi
private class RunningCorePlugin(
    private val id: String,
    override val platform: AppServerPlatform,
    override val scope: CoroutineScope,
    override val interactions: InteractionBroker,
    private val lookup: (ServiceKey<*>) -> Any?,
    private val offersCheck: (String) -> Boolean,
    private val requestHandler: suspend (RequestMethod<*, *>, Any?) -> Any?,
    private val fault: (Throwable) -> Unit,
) : CorePluginContext {
    val offers = LinkedHashSet<String>()
    val routes = RouteMap()
    val skills = mutableListOf<PluginSkill>()
    val rules = mutableListOf<String>()
    val mcpServers = mutableListOf<PluginMcpServer>()
    val hooks = mutableListOf<RuntimeHook>()
    val tools = mutableListOf<CorePluginTools>()
    val wrappers = mutableListOf<(ToolProvider) -> ToolProvider>()
    val clearers = mutableListOf<(DataClearing) -> Boolean>()
    val clocks = mutableListOf<() -> Unit>()
    val services = LinkedHashMap<ServiceKey<*>, Any>()
    private val publishers = mutableListOf<PublishedState.() -> Unit>()
    private val stops = mutableListOf<() -> Unit>()
    private var published: PublishedState? = null

    override fun onStop(block: () -> Unit) { stops += block }

    override fun routes(module: RouteModule) = with(module) {
        GuardedRoutes(routes, id, fault, platform.hooks::isVmFailure, platform.hooks::isFatalError).install()
    }

    override fun offer(feature: String) { offers += feature }
    override fun offers(feature: String): Boolean = offersCheck(feature)
    override fun tools(askBeforeActions: Boolean, provide: (mounted: List<ToolProvider>) -> List<ToolProvider>) {
        tools += CorePluginTools(askBeforeActions, provide)
    }

    override fun wrapTools(wrap: (ToolProvider) -> ToolProvider) { wrappers += wrap }
    override fun skills(skills: List<PluginSkill>) { this.skills += skills }
    override fun rules(rules: List<String>) { this.rules += rules }
    override fun mcpServers(servers: List<PluginMcpServer>) { mcpServers += servers }
    override fun hooks(hooks: List<RuntimeHook>) { this.hooks += hooks }
    override fun startOnBoot(clockChanged: () -> Unit) { clocks += clockChanged }
    override fun onClearData(clear: (DataClearing) -> Boolean) { clearers += clear }

    override fun publish(block: PublishedState.() -> Unit) {
        publishers += block
        published?.let { invokePublisher(it, block) }
    }

    override fun <T : Any> provide(key: ServiceKey<T>, service: T) {
        services[key] = key.cast(service)
    }

    override fun <T : Any> service(key: ServiceKey<T>): T? = lookup(key)?.let(key::cast)

    @Suppress("UNCHECKED_CAST")
    override suspend fun <P, R> request(method: RequestMethod<P, R>, params: P): R =
        requestHandler(method, params) as R

    fun startPublishing(state: PublishedState) {
        if (published != null) return
        published = state
        publishers.toList().forEach { invokePublisher(state, it) }
    }

    fun stop() {
        scope.cancel()
        stops.asReversed().forEach { block ->
            runCatching(block).onFailure { platform.hooks.logWarning("AppServer", "plugin $id did not stop cleanly", it) }
        }
    }

    private fun invokePublisher(state: PublishedState, block: PublishedState.() -> Unit) {
        try {
            ScopedPublishedState(state, scope) { msg, err -> platform.hooks.logWarning("AppServer", msg, err) }.block()
        } catch (failure: Exception) {
            platform.hooks.logWarning("AppServer", "plugin $id publisher failed", failure)
        }
    }
}

private object NoOpInteractionBroker : InteractionBroker {
    override suspend fun ask(request: cc.noharry.agent.appserver.protocol.InteractionRequest): cc.noharry.agent.appserver.protocol.InteractionResponse =
        error("No interaction router is attached to this plugin host.")

    override fun respond(params: cc.noharry.agent.appserver.protocol.InteractionRespondParams) =
        throw JsonRpcException(JsonRpcErrorCodes.METHOD_NOT_FOUND, "interaction/respond")

    override fun cancel(interactionId: String, reason: String?): Boolean = false
    override fun pending(): List<cc.noharry.agent.appserver.protocol.InteractionRequest> = emptyList()
}
