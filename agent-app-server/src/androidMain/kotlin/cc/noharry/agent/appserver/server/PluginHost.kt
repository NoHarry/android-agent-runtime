package cc.noharry.agent.appserver.server

import android.app.Application
import android.content.Context
import android.util.Log
import cc.noharry.agent.SteerResult
import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.InternalAppServerApi
import cc.noharry.agent.appserver.model.ProviderAdapter
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.PluginView
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.runtime.AppHost
import cc.noharry.agent.appserver.runtime.ExecutionEvents
import cc.noharry.agent.appserver.runtime.ExecutionSubscription
import cc.noharry.agent.appserver.runtime.PreviousExchange
import cc.noharry.agent.appserver.runtime.RunFacts
import cc.noharry.agent.appserver.runtime.RunIntake
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.runtime.RuntimeVoice
import cc.noharry.agent.appserver.runtime.VoicePort
import cc.noharry.agent.appserver.runtime.toolServerName
import cc.noharry.agent.appserver.session.ApprovalSettings
import cc.noharry.agent.appserver.tools.isCallFailure
import cc.noharry.agent.spi.RuntimeContextProvider
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

/**
 * What the running plugins add to the server, as its own code reads it: one value, replaced whole when a plugin starts
 * or stops, so a run or a request sees the plugins of one moment.
 */
@InternalAppServerApi
class PluginAdditions(
    val offers: Set<String> = emptySet(),
    val providerAdapters: List<ProviderAdapter> = emptyList(),
    val tools: List<PluginTools> = emptyList(),
    val toolWrappers: List<(ToolProvider) -> ToolProvider> = emptyList(),
    val inputs: List<suspend (String, String, PreviousExchange?) -> String?> = emptyList(),
    val routes: Map<String, PluginRoute> = emptyMap(),
    val skills: List<PluginSkill> = emptyList(),
    val rules: List<String> = emptyList(),
    val mcpServers: List<PluginMcpServer> = emptyList(),
    val toolServers: List<PluginToolServer> = emptyList(),
    val runTools: List<(RunFacts) -> List<ToolProvider>> = emptyList(),
    val contextLines: List<(RunFacts) -> List<String>> = emptyList(),
    val contextProviders: List<(RunFacts) -> List<RuntimeContextProvider>> = emptyList(),
    val ownToolServers: Map<String, OwnToolServer> = emptyMap(),
    val dataClearers: List<(DataClearing) -> Boolean> = emptyList(),
    val preservedHostNamespaces: Set<String> = emptySet(),
    val clockChanged: List<() -> Unit> = emptyList(),
    val runHooks: List<(RunFacts) -> List<RuntimeHook>> = emptyList(),
    val skillSections: List<(Context) -> Set<String>> = emptyList(),
    val turnLabels: List<(String) -> String?> = emptyList(),
    val localTurns: List<() -> Unit> = emptyList(),
    private val services: Map<Class<*>, Any> = emptyMap(),
) {
    internal var credentialSources: List<() -> Collection<String>> = emptyList()
    internal var keyedServices: Map<ServiceKey<*>, Any> = emptyMap()

    val startsOnBoot: Boolean get() = clockChanged.isNotEmpty()

    fun acts(server: String, tool: String, arguments: String): Boolean? = try {
        own(server)?.acts?.invoke(tool, arguments)
    } catch (failure: Exception) {
        Log.w(TAG, "plugin acts callback failed for $server/$tool", failure)
        null
    }

    fun ownsToolServer(server: String): Boolean = own(server) != null

    fun mainAgentOnly(server: String): Boolean = own(server)?.mainAgentOnly == true

    internal fun isService(server: String): Boolean = own(server)?.let { it.service && !it.mainAgentOnly } ?: true

    internal val deviceServers: Set<String>
        get() = ownToolServers.filter { (id, own) -> own.worksDevice && !id.endsWith(ANY_REST) }.keys + toolServers.filter { it.worksDevice }.map { it.id }

    private fun own(server: String): OwnToolServer? = ownToolServers.entries.firstOrNull { (id, _) -> names(id, server) }?.value

    fun ownsByPrefix(server: String): Boolean = ownToolServers.keys.any { it.endsWith(ANY_REST) && names(it, server) }

    fun skillSections(context: Context): Set<String> = skillSections.flatMapTo(linkedSetOf()) { read ->
        try { read(context) } catch (failure: Exception) { Log.w(TAG, "plugin skillSections failed", failure); emptySet() }
    }

    fun turnLabel(text: String): String? = turnLabels.firstNotNullOfOrNull { label ->
        try { label(text) } catch (failure: Exception) { Log.w(TAG, "plugin turnLabel failed", failure); null }
    }

    fun localTurnStarted() = localTurns.forEach { block ->
        try { block() } catch (failure: Exception) { Log.w(TAG, "plugin onLocalTurn failed", failure) }
    }

    fun clearData(clearing: DataClearing): Boolean = dataClearers.map { clear ->
        runCatching { clear(clearing) }.onFailure { Log.w(TAG, "a plugin did not clear its data", it) }.getOrDefault(false)
    }.all { it }

    fun <T : Any> service(type: Class<T>): T? =
        services[type]?.let(type::cast) ?: service(classServiceKey(type))

    fun <T : Any> service(key: ServiceKey<T>): T? = keyedServices[key]?.let(key::cast)

    companion object {
        val NONE = PluginAdditions()

        private fun names(id: String, server: String): Boolean =
            if (id.endsWith(ANY_REST)) server.startsWith(id.dropLast(1)) else id == server

        private const val ANY_REST = "*"
    }
}

@InternalAppServerApi
class OwnToolServer(val mainAgentOnly: Boolean = false, val service: Boolean = true, val worksDevice: Boolean = false, val acts: ToolActs? = null)

@InternalAppServerApi
class PluginTools(val askBeforeActions: Boolean, val provide: (Context, List<ToolProvider>) -> List<ToolProvider>)

internal typealias ToolActs = (tool: String, arguments: String) -> Boolean?

/**
 * Android plugin host delegating its lifecycle state machine to [PluginLifecycleEngine] in `commonMain` while
 * preserving full Android [AppServerPlugin] / [PluginContext] compatibility and [ServiceKey] lookup.
 */
@InternalAppServerApi
class PluginHost(
    private val app: Application,
    plugins: List<AppServerPlugin>,
    store: PluginSwitches = PreferenceSwitches(app),
    main: CoroutineContext = Dispatchers.Main.immediate,
    private val conversation: suspend (Context, Delivery) -> Unit = { context, delivery -> RuntimeSession.deliver(context, delivery) },
    discovered: List<AppServerPlugin> = emptyList(),
) {
    internal var onChange: (PluginAdditions) -> Unit = {}

    @Volatile
    var additions: PluginAdditions = PluginAdditions.NONE
        private set

    private val engine = PluginLifecycleEngine(
        listedPlugins = plugins,
        discoveredPlugins = discovered,
        store = store,
        main = main,
        adapter = AndroidLifecycleAdapter(),
    )

    fun startAll() = engine.startAll()

    internal fun closeForTests() {
        onChange = {}
        engine.close()
        additions = PluginAdditions.NONE
    }

    internal fun baseViews(): List<Pair<AppServerPlugin?, PluginView>> = engine.baseViews()

    internal fun views(): List<PluginView> = describePluginViews(baseViews())

    internal fun plugin(id: String): AppServerPlugin? = engine.plugin(id)

    internal fun plugins(): List<AppServerPlugin> = engine.allPlugins()

    internal fun runningToolServerNames(context: Context, included: (AppServerPlugin) -> Boolean): Set<String> =
        engine.runningEntries().filterKeys { id -> plugin(id)?.let(included) == true }.values.flatMapTo(hashSetOf()) { plugin ->
            plugin.mcpServers.map { toolServerName(it.name) } + plugin.toolServers.map { it.id } + plugin.tools.flatMap { registration ->
                try {
                    registration.provide(context, emptyList()).map { it.providerId }
                } catch (failed: Throwable) {
                    if (!failed.isCallFailure()) throw failed
                    emptyList()
                }
            }
        }

    internal fun add(plugin: AppServerPlugin) = engine.add(plugin)

    internal fun replace(plugin: AppServerPlugin): AppServerPlugin = engine.replace(plugin)

    internal fun remove(id: String) = engine.remove(id)

    fun setEnabled(id: String, enabled: Boolean): List<PluginView> {
        engine.setEnabled(id, enabled)
        return views()
    }

    fun publishInto(published: PublishedState) = engine.publishInto(published)

    internal fun appInFront(inFront: Boolean) = engine.runningValues().forEach { plugin ->
        plugin.front.forEach { block -> try { block(inFront) } catch (failure: Exception) { Log.w(TAG, "plugin onAppInFront failed", failure) } }
    }

    internal fun presenterReady(ready: Boolean) = engine.runningValues().forEach { plugin ->
        plugin.presenter.forEach { block -> try { block(ready) } catch (failure: Exception) { Log.w(TAG, "plugin onPresenterReady failed", failure) } }
    }

    private fun serviceByKey(key: ServiceKey<*>): Any? =
        engine.runningValues().firstNotNullOfOrNull { it.keyedServices[key] }

    private fun serviceOf(type: Class<*>): Any? =
        engine.runningValues().firstNotNullOfOrNull { it.services[type] ?: it.keyedServices[classServiceKey(type)] }

    private inner class AndroidLifecycleAdapter : PluginLifecycleAdapter<AppServerPlugin, RunningPlugin> {
        override fun idOf(plugin: AppServerPlugin): String = plugin.id
        override fun needsOf(plugin: AppServerPlugin): Set<String> = plugin.needs
        override fun isRequired(plugin: AppServerPlugin): Boolean = plugin.required

        override fun createRunning(plugin: AppServerPlugin, scope: CoroutineScope, fault: (Throwable) -> Unit): RunningPlugin =
            RunningPlugin(plugin.id, app, scope, ::serviceOf, ::serviceByKey, conversation, fault)

        override fun applyPlugin(plugin: AppServerPlugin, running: RunningPlugin) = plugin.apply(running)
        override fun startPublishing(running: RunningPlugin, state: PublishedState) = running.startPublishing(state)
        override fun stopRunning(running: RunningPlugin) = running.stop()

        override fun onRefresh(allPlugins: List<AppServerPlugin>, running: Map<String, RunningPlugin>) {
            additions = buildAdditions(allPlugins, running)
            onChange(additions)
        }

        override fun isVmFailure(error: Throwable): Boolean = ServerFaults.isVmFailure(error)
        override fun isFatal(error: Throwable): Boolean = ServerFaults.isFatal(error)
        override fun reportFault(pluginId: String, error: Throwable) = ServerFaults.report("Plugin $pluginId", error, showAll = false)
        override fun logWarning(message: String, error: Throwable?) {
            if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
        }
    }

    private fun buildAdditions(
        allPlugins: List<AppServerPlugin>,
        running: Map<String, RunningPlugin>,
    ): PluginAdditions {
        val all = running.values.toList()
        val offClearers = allPlugins.filter { it.id !in running }.map { plugin ->
            { clearing: DataClearing -> plugin.clearWhileOff(app, clearing) }
        }
        return PluginAdditions(
            offers = all.flatMapTo(linkedSetOf()) { it.offers },
            providerAdapters = all.flatMap { it.adapters },
            tools = all.flatMap { it.tools },
            toolWrappers = all.flatMap { it.wrappers },
            inputs = all.flatMap { it.inputs },
            routes = all.flatMap { it.routes.entries }.associate { it.key to it.value },
            skills = all.flatMap { it.skills }.distinctBy { it.name },
            rules = all.flatMap { it.rules },
            mcpServers = all.flatMap { it.mcpServers },
            toolServers = all.flatMap { it.toolServers }.distinctBy { it.id },
            runTools = all.flatMap { it.runTools },
            contextLines = all.flatMap { it.contextLines },
            contextProviders = all.flatMap { it.contextProviders },
            ownToolServers = all.flatMap { it.ownToolServers.entries }.associate { it.key to it.value },
            dataClearers = all.flatMap { it.clearers } + offClearers,
            preservedHostNamespaces = allPlugins.filter { it.preserveHostDataOnClear }.mapTo(linkedSetOf()) { it.id },
            clockChanged = all.flatMap { it.clocks },
            runHooks = all.flatMap { it.runHooks },
            skillSections = all.flatMap { it.sections },
            turnLabels = all.flatMap { it.turnLabels },
            localTurns = all.flatMap { it.localTurns },
            services = all.asReversed().fold(emptyMap<Class<*>, Any>()) { found, plugin -> found + plugin.services },
        ).also {
            it.credentialSources = PluginLogBindings.snapshot()
            it.keyedServices = all.asReversed().fold(emptyMap()) { found, plugin -> found + plugin.keyedServices }
        }
    }
}

private const val TAG = "AppServer"

internal fun <T : Any> classServiceKey(type: Class<T>): ServiceKey<T> = ServiceKey(type.name, type.kotlin)

internal fun describePluginViews(entries: List<Pair<AppServerPlugin?, PluginView>>): List<PluginView> =
    entries.map { (plugin, view) ->
        if (plugin !is DescribedPlugin) view
        else try {
            plugin.describe(view)
        } catch (failure: Exception) {
            Log.w(TAG, "plugin ${plugin.id} describe() failed", failure)
            view
        }
    }

internal interface DescribedPlugin {
    fun describe(view: PluginView): PluginView
}

/** One running plugin's context: what it added, kept so it can be taken back. */
private class RunningPlugin(
    private val id: String,
    override val app: Application,
    override val scope: CoroutineScope,
    private val lookup: (Class<*>) -> Any?,
    private val lookupByKey: (ServiceKey<*>) -> Any?,
    private val conversation: suspend (Context, Delivery) -> Unit,
    private val fault: (Throwable) -> Unit = {},
) : PluginContext {
    override val usage = cc.noharry.agent.appserver.usage.PluginUsageBuffers.open(app)
    val offers = linkedSetOf<String>()
    val adapters = mutableListOf<ProviderAdapter>()
    val tools = mutableListOf<PluginTools>()
    val wrappers = mutableListOf<(ToolProvider) -> ToolProvider>()
    val inputs = mutableListOf<suspend (String, String, PreviousExchange?) -> String?>()
    val skills = mutableListOf<PluginSkill>()
    val rules = mutableListOf<String>()
    val mcpServers = mutableListOf<PluginMcpServer>()
    val toolServers = mutableListOf<PluginToolServer>()
    val runTools = mutableListOf<(RunFacts) -> List<ToolProvider>>()
    val contextLines = mutableListOf<(RunFacts) -> List<String>>()
    val contextProviders = mutableListOf<(RunFacts) -> List<RuntimeContextProvider>>()
    val ownToolServers = LinkedHashMap<String, OwnToolServer>()
    val clearers = mutableListOf<(DataClearing) -> Boolean>()
    val clocks = mutableListOf<() -> Unit>()
    val runHooks = mutableListOf<(RunFacts) -> List<RuntimeHook>>()
    val sections = mutableListOf<(Context) -> Set<String>>()
    val turnLabels = mutableListOf<(String) -> String?>()
    val localTurns = mutableListOf<() -> Unit>()
    val routes = RouteMap()
    val front = mutableListOf<(Boolean) -> Unit>()
    val presenter = mutableListOf<(Boolean) -> Unit>()
    val services = HashMap<Class<*>, Any>()
    val keyedServices = LinkedHashMap<ServiceKey<*>, Any>()
    private val publishers = mutableListOf<PublishedState.() -> Unit>()
    private val stops = mutableListOf<() -> Unit>()
    private var published: PublishedState? = null
    private val logFacts = ServerPluginFacts(
        id,
        scope,
        storeVersion = { cc.noharry.agent.appserver.session.AppConversationStores.storeVersion(app) },
        listFilled = { cc.noharry.agent.appserver.session.ConversationInputsCache.forContext(app).awaitFilled() },
        openThread = { RuntimeSession.currentThread() },
    ) { cc.noharry.agent.appserver.session.AppConversationStores.forContext(app) }
    private val credentialLeases = java.util.concurrent.CopyOnWriteArrayList<AutoCloseable>()
    private val credentialLock = Any()

    override val facts: PluginFacts get() = logFacts

    override fun redact(values: () -> Collection<String>) = synchronized(credentialLock) {
        check(scope.coroutineContext[kotlinx.coroutines.Job]?.isActive == true) { "The plugin is stopped." }
        credentialLeases += PluginLogBindings.register(app, values)
    }

    override fun currentThread(): String? = RuntimeSession.currentThread()

    override fun reportFailure(where: String, error: Throwable) = ServerFaults.report("Plugin $id: $where", error, showAll = false)

    override fun onStop(block: () -> Unit) { stops += block }

    override fun routes(module: RouteModule) = with(module) {
        GuardedRoutes(routes, id, fault, ServerFaults::isVmFailure, ServerFaults::isFatal).install()
    }

    override fun offer(feature: String) { offers += feature }

    override fun providerAdapter(adapter: ProviderAdapter) {
        adapters += adapter
        adapter.routes(app).forEach(::routes)
    }

    override fun tools(askBeforeActions: Boolean, provide: (context: Context, mounted: List<ToolProvider>) -> List<ToolProvider>) {
        tools += PluginTools(askBeforeActions, provide)
    }

    override fun wrapTools(wrap: (ToolProvider) -> ToolProvider) { wrappers += wrap }
    override fun skills(skills: List<PluginSkill>) { this.skills += skills }
    override fun rules(rules: List<String>) { this.rules += rules }
    override fun mcpServers(servers: List<PluginMcpServer>) { mcpServers += servers }
    override fun toolServers(servers: List<PluginToolServer>) { toolServers += servers }
    override fun runTools(provide: (RunFacts) -> List<ToolProvider>) { runTools += provide }
    override fun contextLines(lines: (RunFacts) -> List<String>) { contextLines += lines }
    override fun contextProviders(provide: (RunFacts) -> List<RuntimeContextProvider>) { contextProviders += provide }

    override fun ownToolServer(id: String, mainAgentOnly: Boolean, service: Boolean, worksDevice: Boolean, acts: ToolActs?) {
        ownToolServers[id] = OwnToolServer(mainAgentOnly, service, worksDevice, acts)
    }

    override fun describeTool(tool: ToolDescriptor): ToolDescriptor = AppHost.runs.describeTool(tool)
    override fun startOnBoot(clockChanged: () -> Unit) { clocks += clockChanged }
    override val approvalMode: ConfirmationMode get() = ApprovalSettings.mode
    override val voice: VoicePort get() = RuntimeVoice.port

    override suspend fun deliver(delivery: Delivery) {
        val owned = delivery.ownedBy(
            id,
            scope.coroutineContext[kotlinx.coroutines.Job] ?: scope,
        ) { scope.coroutineContext[kotlinx.coroutines.Job]?.isActive == true }
        conversation(app, owned)
    }

    override val outsideTurns: OutsideTurns = ServerOutsideTurns(app)
    override val turns: Turns = ServerTurns(app) {
        scope.coroutineContext[kotlinx.coroutines.Job]?.isActive == true && AppServer.isOpenForPlugins()
    }
    override val speech: Speech = ServerSpeech(app)
    override val assistant: Assistant get() = ServerAssistant
    override suspend fun <P, R> request(method: RequestMethod<P, R>, params: P): R = AppServer.request(app, method, params)
    override fun runHooks(provide: (RunFacts) -> List<RuntimeHook>) { runHooks += provide }
    override fun skillSections(on: (Context) -> Set<String>) { sections += on }
    override fun turnLabel(label: (text: String) -> String?) { turnLabels += label }
    override fun onLocalTurn(block: () -> Unit) { localTurns += block }
    override fun onClearData(clear: (DataClearing) -> Boolean) { clearers += clear }
    override fun offers(feature: String): Boolean = AppHost.offers(feature)

    @AppServerPluginApi
    override fun prepareInput(prepare: suspend (sessionId: String, text: String, previous: PreviousExchange?) -> String?) { inputs += prepare }

    override fun publish(block: PublishedState.() -> Unit) {
        publishers += block
        published?.let { invokePublisher(it, block) }
    }

    override fun onAppInFront(block: (inFront: Boolean) -> Unit) { front += block }
    override fun onPresenterReady(block: (ready: Boolean) -> Unit) { presenter += block }

    override fun <T : Any> provide(type: Class<T>, service: T) {
        services[type] = service
        keyedServices[classServiceKey(type)] = service
    }

    override fun <T : Any> service(type: Class<T>): T? = lookup(type)?.let(type::cast)

    override fun <T : Any> provide(key: ServiceKey<T>, service: T) {
        keyedServices[key] = key.cast(service)
    }

    override fun <T : Any> service(key: ServiceKey<T>): T? = lookupByKey(key)?.let(key::cast)

    fun startPublishing(state: PublishedState) {
        if (published != null) return
        published = state
        publishers.toList().forEach { invokePublisher(state, it) }
    }

    fun stop() {
        try {
            cc.noharry.agent.appserver.usage.PluginUsageBuffers.closeAsync(usage)
        } finally {
            cc.noharry.agent.appserver.runtime.AppDeliveryEngines.forgetObserver(scope.coroutineContext[kotlinx.coroutines.Job] ?: scope)
            logFacts.close()
            scope.cancel()
            synchronized(credentialLock) {
                credentialLeases.forEach { it.close() }
                credentialLeases.clear()
            }
            stops.asReversed().forEach { block -> runCatching(block).onFailure { Log.w(TAG, "plugin $id did not stop cleanly", it) } }
        }
    }

    private fun invokePublisher(state: PublishedState, block: PublishedState.() -> Unit) {
        try {
            ScopedPublishedState(state, scope) { msg, err -> Log.w(TAG, msg, err) }.block()
        } catch (failure: Exception) {
            Log.w(TAG, "plugin $id publisher failed", failure)
        }
    }
}

private class ServerOutsideTurns(private val app: Context) : OutsideTurns {
    override fun follow(runId: String): ExecutionSubscription = ExecutionEvents.subscribe(runId)

    override suspend fun run(text: String, runId: String, sessionId: String) =
        RuntimeSession.submitExternal(app, text, RunIntake(runId, sessionId, external = true))

    override suspend fun input(sessionId: String, runId: String, messageId: String, text: String, questionId: String?): SteerResult =
        RuntimeSession.postExternalInput(sessionId, runId, messageId, text, questionId)

    override suspend fun cancel(sessionId: String, runId: String) = RuntimeSession.cancelExternal(sessionId, runId)
}
