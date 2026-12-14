package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.InternalAppServerApi

import android.app.Application
import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.model.ProviderAdapter
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.PackageProblem
import cc.noharry.agent.appserver.protocol.PackageRefusal
import cc.noharry.agent.appserver.protocol.PluginView
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.runtime.AppHost
import cc.noharry.agent.appserver.runtime.PreviousExchange
import cc.noharry.agent.appserver.runtime.ExecutionEvents
import cc.noharry.agent.appserver.runtime.ExecutionSubscription
import cc.noharry.agent.appserver.runtime.RunFacts
import cc.noharry.agent.appserver.runtime.RunIntake
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.runtime.RuntimeVoice
import cc.noharry.agent.appserver.runtime.VoicePort
import cc.noharry.agent.appserver.runtime.toolServerName
import cc.noharry.agent.appserver.session.ApprovalSettings
import cc.noharry.agent.appserver.tools.isCallFailure
import cc.noharry.agent.SteerResult
import cc.noharry.agent.spi.RuntimeContextProvider
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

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
    /** Each name once: the first plugin's, in the order they started. */
    val skills: List<PluginSkill> = emptyList(),
    val rules: List<String> = emptyList(),
    val mcpServers: List<PluginMcpServer> = emptyList(),
    /** Each id once: the first plugin's. */
    val toolServers: List<PluginToolServer> = emptyList(),
    val runTools: List<(RunFacts) -> List<ToolProvider>> = emptyList(),
    val contextLines: List<(RunFacts) -> List<String>> = emptyList(),
    val contextProviders: List<(RunFacts) -> List<RuntimeContextProvider>> = emptyList(),
    /**
     * The tool servers running plugins name as their own ([PluginContext.ownToolServer]; one ending in `*` names those
     * whose id starts with the rest), each with what the plugin says of it.
     */
    val ownToolServers: Map<String, OwnToolServer> = emptyMap(),
    /** Every listed plugin's: a running one's [PluginContext.onClearData], one that is off its [AppServerPlugin.clearWhileOff]. */
    val dataClearers: List<(DataClearing) -> Boolean> = emptyList(),
    /** Registered plugins whose host-stream facts and deliveries survive "Clear runtime data" ([AppServerPlugin.preserveHostDataOnClear]). */
    val preservedHostNamespaces: Set<String> = emptySet(),
    /** What each running plugin that asked to start after boot does when the clock is set ([PluginContext.startOnBoot]). */
    val clockChanged: List<() -> Unit> = emptyList(),
    val runHooks: List<(RunFacts) -> List<RuntimeHook>> = emptyList(),
    val skillSections: List<(Context) -> Set<String>> = emptyList(),
    val turnLabels: List<(String) -> String?> = emptyList(),
    val localTurns: List<() -> Unit> = emptyList(),
    /** What running plugins offer the server ([PluginContext.provide]), by type; the first plugin's of each. */
    private val services: Map<Class<*>, Any> = emptyMap(),
) {
    internal var credentialSources: List<() -> Collection<String>> = emptyList()

    /** Whether a running plugin asked that the app start after a reboot ([PluginContext.startOnBoot]). */
    val startsOnBoot: Boolean get() = clockChanged.isNotEmpty()

    /** Whether a call of [tool] of the plugin tool server [server] acts, when its plugin decides it; null leaves it to its `effectKind`. */
    fun acts(server: String, tool: String, arguments: String): Boolean? = try {
        own(server)?.acts?.invoke(tool, arguments)
    } catch (failure: Exception) {
        Log.w(TAG, "plugin acts callback failed for $server/$tool", failure)
        null
    }

    /** Whether [server] is a tool server a running plugin names as its own. */
    fun ownsToolServer(server: String): Boolean = own(server) != null

    /** Whether [server]'s tools are the main agent's alone ([PluginContext.ownToolServer]'s `mainAgentOnly`). */
    fun mainAgentOnly(server: String): Boolean = own(server)?.mainAgentOnly == true

    /** Whether a call of [server]'s tools counts as using a service: false for a plugin's own that says it does not. */
    internal fun isService(server: String): Boolean = own(server)?.let { it.service && !it.mainAgentOnly } ?: true

    /** The tool servers whose tools work things around the person: the plugins' own and listed ones that say so. */
    internal val deviceServers: Set<String>
        get() = ownToolServers.filter { (id, own) -> own.worksDevice && !id.endsWith(ANY_REST) }.keys + toolServers.filter { it.worksDevice }.map { it.id }

    private fun own(server: String): OwnToolServer? = ownToolServers.entries.firstOrNull { (id, _) -> names(id, server) }?.value

    /** Whether a running plugin names every tool server whose id starts as [server]'s does (`id*`) as its own. */
    fun ownsByPrefix(server: String): Boolean = ownToolServers.keys.any { it.endsWith(ANY_REST) && names(it, server) }

    /** The keys of skills' conditional sections the running plugins say hold now ([PluginContext.skillSections]). */
    fun skillSections(context: Context): Set<String> = skillSections.flatMapTo(linkedSetOf()) { read ->
        try { read(context) } catch (failure: Exception) { Log.w(TAG, "plugin skillSections failed", failure); emptySet() }
    }

    /** Who opened a turn with [text], as a running plugin recognizes it ([PluginContext.turnLabel]); null for the person. */
    fun turnLabel(text: String): String? = turnLabels.firstNotNullOfOrNull { label ->
        try { label(text) } catch (failure: Exception) { Log.w(TAG, "plugin turnLabel failed", failure); null }
    }

    /** A turn started on the device itself: the running plugins hear it ([PluginContext.onLocalTurn]). */
    fun localTurnStarted() = localTurns.forEach { block ->
        try { block() } catch (failure: Exception) { Log.w(TAG, "plugin onLocalTurn failed", failure) }
    }

    /** Has every running plugin delete what it keeps of [clearing]; false when one of them left something. */
    fun clearData(clearing: DataClearing): Boolean = dataClearers.map { clear ->
        runCatching { clear(clearing) }.onFailure { android.util.Log.w("AppServer", "a plugin did not clear its data", it) }.getOrDefault(false)
    }.all { it }

    /** The service of [type] a running plugin offers, or null. */
    fun <T : Any> service(type: Class<T>): T? = services[type]?.let(type::cast)

    companion object {
        val NONE = PluginAdditions()

        /** Whether the own tool server [id] ([PluginContext.ownToolServer]) names [server]. */
        private fun names(id: String, server: String): Boolean =
            if (id.endsWith(ANY_REST)) server.startsWith(id.dropLast(1)) else id == server

        private const val ANY_REST = "*"
    }
}

/** What a running plugin says of a tool server of its own ([PluginContext.ownToolServer]). */
@InternalAppServerApi
class OwnToolServer(val mainAgentOnly: Boolean = false, val service: Boolean = true, val worksDevice: Boolean = false, val acts: ToolActs? = null)

/** Tools a running plugin gives each run ([PluginContext.tools]): [provide] makes its providers for one run. */
@InternalAppServerApi
class PluginTools(val askBeforeActions: Boolean, val provide: (Context, List<ToolProvider>) -> List<ToolProvider>)

@InternalAppServerApi
typealias PluginRoute = suspend (cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest) -> kotlinx.serialization.json.JsonElement

/** Whether a call of a tool (its name, its arguments as JSON) acts ([PluginContext.ownToolServer]); null: as its `effectKind` says. */
internal typealias ToolActs = (tool: String, arguments: String) -> Boolean?

/**
 * The host's plugins: which are on (kept in [store]), which run, and starting and stopping them. A plugin runs when it
 * is on and every plugin it needs runs; stopping one stops those that need it first. Plugins can be added and removed
 * while the server runs ([add], [remove]); one that failed to start is not tried again until it is turned on or added
 * again. All of it on the main thread.
 */
@InternalAppServerApi
class PluginHost(
    private val app: Application,
    plugins: List<AppServerPlugin>,
    private val store: PluginSwitches = PreferenceSwitches(app),
    private val main: kotlin.coroutines.CoroutineContext = Dispatchers.Main.immediate,
    /** Where a plugin's deliveries go ([PluginContext.deliver]): the server's conversation; tests keep their own. */
    private val conversation: suspend (Context, Delivery) -> Unit = { context, delivery -> RuntimeSession.deliver(context, delivery) },
    /**
     * Plugins the app's libraries declare ([PluginDiscovery]), after [plugins]. Unlike the host's own, one that needs a
     * plugin the app does not have is left out, and one that fails to start is noted ([PluginView.problem]) and logged,
     * not thrown: the host did not ask for them.
     */
    discovered: List<AppServerPlugin> = emptyList(),
) {
    private val leftOut = LinkedHashMap<AppServerPlugin, PackageRefusal>()
    private val discoveredIds: Set<String>
    private val plugins: MutableList<AppServerPlugin>
    private val running = LinkedHashMap<String, RunningPlugin>()
    private val failed = HashSet<String>()
    private val problems = HashMap<String, PackageRefusal>()
    private var state: PublishedState? = null

    /** Told after the running plugins changed. */
    internal var onChange: (PluginAdditions) -> Unit = {}

    @Volatile
    var additions: PluginAdditions = PluginAdditions.NONE
        private set

    init {
        val listed = plugins.map { it.id }
        require(listed.size == listed.toSet().size) { "Two plugins share an id: $listed" }
        var kept = discovered.filter { it.id !in listed }
        while (true) {
            val known = listed.toSet() + kept.map { it.id }
            val unmet = kept.filterNot { known.containsAll(it.needs) }
            if (unmet.isEmpty()) break
            unmet.forEach { plugin ->
                val missing = (plugin.needs - known).sorted()
                Log.w(TAG, "The library plugin ${plugin.id} needs $missing, which the app does not have; it is left out.")
                leftOut[plugin] = PackageRefusal(PackageProblem.NEEDS_MISSING, missing.joinToString())
            }
            kept = kept - unmet.toSet()
        }
        this.plugins = (plugins + kept).toMutableList()
        discoveredIds = kept.mapTo(hashSetOf()) { it.id }
        val ids = this.plugins.map { it.id }.toSet()
        plugins.forEach { plugin -> require(ids.containsAll(plugin.needs)) { "${plugin.id} needs a plugin the host does not list: ${plugin.needs - ids}" } }
    }

    /** Starts every plugin that is on, those others need first. Optional plugins that fail stay off instead of taking the server down. */
    fun startAll() {
        startAll(failFastOptional = false)
    }

    private fun startAll(failFastOptional: Boolean, targetId: String? = null) {
        try {
            settle(failFastOptional, targetId)
        } finally {
            refresh()
        }
    }

    /** Releases plugin publishers and their jobs when tests simulate the end of the process. */
    internal fun closeForTests() {
        onChange = {}
        running.keys.toList().forEach(::stop)
        state = null
        additions = PluginAdditions.NONE
    }

    internal fun baseViews(): List<Pair<AppServerPlugin?, PluginView>> = plugins.map { plugin ->
        plugin to PluginView(plugin.id, isOn(plugin), plugin.id in running, plugin.required, plugin.needs.sorted(), problem = problems[plugin.id])
    } + leftOut.map { (plugin, problem) ->
        null to PluginView(plugin.id, enabled = false, running = false, needs = plugin.needs.sorted(), problem = problem)
    }

    internal fun views(): List<PluginView> = describePluginViews(baseViews())

    /** The plugin registered as [id], or null. */
    internal fun plugin(id: String): AppServerPlugin? = plugins.firstOrNull { it.id == id }

    /** Every plugin registered, running or not. */
    internal fun plugins(): List<AppServerPlugin> = plugins.toList()

    /**
     * The names the tool servers of the running plugins that [included] picks go by in a run: their MCP servers', their
     * tool servers' and their tool providers' (each provider made once here, for its id; one that fails to be made is
     * left out).
     */
    internal fun runningToolServerNames(context: Context, included: (AppServerPlugin) -> Boolean): Set<String> =
        running.filterKeys { id -> plugin(id)?.let(included) == true }.values.flatMapTo(hashSetOf()) { plugin ->
            plugin.mcpServers.map { toolServerName(it.name) } + plugin.toolServers.map { it.id } + plugin.tools.flatMap { registration ->
                try {
                    registration.provide(context, emptyList()).map { it.providerId }
                } catch (failed: Throwable) {
                    if (!failed.isCallFailure()) throw failed
                    emptyList()
                }
            }
        }

    /**
     * Registers [plugin] while the server runs, and starts it (and what was waiting for it) when it is on and what it
     * needs runs. Its id must be new and what it needs registered. When it fails to start it stays registered but
     * stopped, and the failure is thrown.
     */
    internal fun add(plugin: AppServerPlugin) {
        require(plugins.none { it.id == plugin.id }) { "Two plugins share an id: ${plugin.id}" }
        val ids = plugins.map { it.id }.toSet()
        require(ids.containsAll(plugin.needs)) { "${plugin.id} needs a plugin the host does not list: ${plugin.needs - ids}" }
        plugins += plugin
        failed -= plugin.id
        startAll(failFastOptional = true, targetId = plugin.id)
    }

    /**
     * Puts [plugin] in place of the one registered under its id, keeping the person's switch: the old one stops (those
     * that need it with it), then [plugin] starts as [add] starts one. Returns the one it replaced, so a caller can put
     * it back when [plugin] fails.
     */
    internal fun replace(plugin: AppServerPlugin): AppServerPlugin {
        val index = plugins.indexOfFirst { it.id == plugin.id }
        require(index >= 0) { "no plugin ${plugin.id}" }
        val ids = plugins.map { it.id }.toSet()
        require(ids.containsAll(plugin.needs)) { "${plugin.id} needs a plugin the host does not list: ${plugin.needs - ids}" }
        val old = plugins[index]
        require(plugin.required == old.required) { "${plugin.id} would change whether it can be turned off" }
        try {
            stop(plugin.id)
        } finally {
            plugins[index] = plugin
            failed -= plugin.id
        }
        startAll(failFastOptional = true, targetId = plugin.id)
        return old
    }

    /**
     * Stops [id] and forgets it, its switch included. Refused for a required plugin and for one another plugin needs:
     * that one is removed first.
     */
    internal fun remove(id: String) {
        val plugin = plugin(id) ?: throw IllegalArgumentException("no plugin $id")
        require(!plugin.required) { "$id cannot be removed" }
        val dependents = plugins.filter { id in it.needs }.map { it.id }
        require(dependents.isEmpty()) { "$dependents need $id" }
        try {
            stop(id)
        } finally {
            plugins.remove(plugin)
            failed -= id
            store.forget(id)
            refresh()
        }
    }

    /** Turns [id] on or off, keeps the choice, and starts or stops what follows from it. */
    fun setEnabled(id: String, enabled: Boolean): List<PluginView> {
        leftOut.entries.firstOrNull { it.key.id == id }?.let { throw IllegalArgumentException("$id is left out: it needs ${it.value.detail}, which the app does not have") }
        val plugin = plugin(id) ?: throw IllegalArgumentException("no plugin $id")
        require(enabled || !plugin.required) { "$id cannot be turned off" }
        store.set(id, enabled)
        if (enabled) failed -= id else stop(id)
        startAll(failFastOptional = enabled, targetId = if (enabled) id else null)
        return views()
    }

    /** The server publishes state from now on: the running plugins' sections start. */
    fun publishInto(published: PublishedState) {
        state = published
        // A copy: a plugin's own fault while it starts publishing stops it at once, which changes [running] (Q5).
        running.values.toList().forEach { if (it in running.values) it.startPublishing(published) }
    }

    internal fun appInFront(inFront: Boolean) = running.values.toList().forEach { plugin ->
        plugin.front.forEach { block -> try { block(inFront) } catch (failure: Exception) { Log.w(TAG, "plugin onAppInFront failed", failure) } }
    }

    internal fun presenterReady(ready: Boolean) = running.values.toList().forEach { plugin ->
        plugin.presenter.forEach { block -> try { block(ready) } catch (failure: Exception) { Log.w(TAG, "plugin onPresenterReady failed", failure) } }
    }

    private fun isOn(plugin: AppServerPlugin): Boolean = plugin.required || store.isOn(plugin.id)

    /** Starts what can run and does not yet, until nothing more can. */
    private fun settle(failFastOptional: Boolean, targetId: String?) {
        do {
            val next = plugins.firstOrNull { it.id !in running && it.id !in failed && isOn(it) && running.keys.containsAll(it.needs) }
            next?.let { start(it, failFastOptional && (targetId == null || it.id == targetId)) }
        } while (next != null)
    }

    private fun start(plugin: AppServerPlugin, failFastOptional: Boolean) {
        // A plugin's own fault in its background work stays its own; only the VM failing ends the process.
        val handler = kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
            if (ServerFaults.isVmFailure(error)) throw error
            ServerFaults.report("Plugin ${plugin.id}", error, showAll = false)
            if (ServerFaults.isFatal(error)) faulted(plugin.id, error)
        }
        val context = RunningPlugin(
            plugin.id,
            app,
            CoroutineScope(SupervisorJob() + main + handler),
            ::serviceOf,
            conversation,
            fault = { error -> faulted(plugin.id, error) },
        )
        running[plugin.id] = context
        try {
            plugin.apply(context)
        } catch (failure: Throwable) {
            stop(plugin.id)
            failed += plugin.id
            problems[plugin.id] = PackageRefusal(PackageProblem.START_FAILED, failure.message ?: failure.javaClass.simpleName)
            // Its stack overflowing is its own fault, as a class missing is; only the VM failing goes on up (P12).
            if (ServerFaults.isVmFailure(failure)) throw failure
            // Required plugins always fail fast; explicit add/replace/enable fail fast for that target plugin.
            // During server startup, an optional plugin (host-listed or discovered) stays off instead of taking the server down (D8 / B5).
            val mustThrow = plugin.required || (failFastOptional && plugin.id !in discoveredIds) || (plugin.id in discoveredIds && failure !is Exception)
            if (mustThrow) throw failure
            Log.w(TAG, "The optional plugin ${plugin.id} did not start; it stays off until it is turned on again.", failure)
            return
        }
        // A fault of its own in work apply() started stopped it already, with its problem kept (Q5).
        if (running[plugin.id] !== context) return
        problems -= plugin.id
        state?.let(context::startPublishing)
    }

    /**
     * [id] hit a fault of its own code in its background work or a request (a class or method missing, its stack
     * overflowing): it is stopped and listed with the problem, not left half-running; it starts again when turned on
     * (P12). On the main thread, as starting and stopping are.
     */
    private fun faulted(id: String, error: Throwable) {
        CoroutineScope(main).launch {
            if (id !in running) return@launch
            Log.w(TAG, "The plugin $id stopped after a fault of its own.", error)
            stop(id)
            failed += id
            problems[id] = PackageRefusal(PackageProblem.START_FAILED, "stopped: ${error.message ?: error.javaClass.simpleName}")
            refresh()
        }
    }

    private fun stop(id: String) {
        if (id !in running) return
        plugins.filter { id in it.needs }.forEach { stop(it.id) }
        running.remove(id)?.stop()
    }

    private fun serviceOf(type: Class<*>): Any? = running.values.toList().firstNotNullOfOrNull { it.services[type] }

    private fun refresh() {
        val all = running.values.toList()
        additions = PluginAdditions(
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
            // A plugin that is off still deletes what it kept, so a clearing leaves nothing of it behind.
            dataClearers = all.flatMap { it.clearers } + plugins.filter { it.id !in running }.map { plugin -> { clearing: DataClearing -> plugin.clearWhileOff(app, clearing) } },
            preservedHostNamespaces = plugins.filter { it.preserveHostDataOnClear }.mapTo(linkedSetOf()) { it.id },
            clockChanged = all.flatMap { it.clocks },
            runHooks = all.flatMap { it.runHooks },
            skillSections = all.flatMap { it.sections },
            turnLabels = all.flatMap { it.turnLabels },
            localTurns = all.flatMap { it.localTurns },
            services = all.asReversed().fold(emptyMap<Class<*>, Any>()) { found, plugin -> found + plugin.services },
        ).also { it.credentialSources = PluginLogBindings.snapshot() }
        onChange(additions)
    }
}

private const val TAG = "AppServer"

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

/** A plugin that says more of itself than the host's list does (where it came from, its version). */
internal interface DescribedPlugin {
    fun describe(view: PluginView): PluginView
}

/** Which plugins the person left on; one never chosen is on. */
@InternalAppServerApi
interface PluginSwitches {
    fun isOn(id: String): Boolean

    fun set(id: String, on: Boolean)

    /** The plugin is gone: a new one under its id starts on. */
    fun forget(id: String) = set(id, true)
}

private class PreferenceSwitches(context: Context) : PluginSwitches {
    private val preferences = context.getSharedPreferences("app_server_plugins", Context.MODE_PRIVATE)

    override fun isOn(id: String): Boolean = preferences.getBoolean(id, true)

    override fun set(id: String, on: Boolean) {
        preferences.edit().putBoolean(id, on).apply()
    }

    override fun forget(id: String) {
        preferences.edit().remove(id).apply()
    }
}

/** One running plugin's context: what it added, kept so it can be taken back. */
private class RunningPlugin(
    private val id: String,
    override val app: Application,
    override val scope: CoroutineScope,
    private val lookup: (Class<*>) -> Any?,
    private val conversation: suspend (Context, Delivery) -> Unit,
    /** Stops this plugin after a fault of its own code (P12). */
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
    private val publishers = mutableListOf<PublishedState.() -> Unit>()
    private val stops = mutableListOf<() -> Unit>()
    private var published: PublishedState? = null
    private val logFacts = ServerPluginFacts(
        id,
        scope,
        storeVersion = { cc.noharry.agent.appserver.session.AppConversationStores.storeVersion(app) },
        listFilled = { cc.noharry.agent.appserver.session.ConversationInputsCache.forContext(app).awaitFilled() },
        openThread = { cc.noharry.agent.appserver.runtime.RuntimeSession.currentThread() },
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

    override fun routes(module: RouteModule) = with(module) { GuardedRoutes(routes, id, fault).install() }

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
        // F7: deliver() validates synchronously, preserves issue order, and returns only once delivery.queued is durable.
        // Background startup cleanup runs in AppConversations.initialize (outside the delivery journal path), keeping
        // even synchronous deliver() inside apply() fast without dropping durability (R5 / S3).
        conversation(app, owned)
    }

    override val outsideTurns: OutsideTurns = ServerOutsideTurns(app)

    override val turns: Turns = ServerTurns(app)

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
        published?.let {
            try { ScopedState(it, scope).block() } catch (failure: Exception) { Log.w(TAG, "plugin $id publisher failed", failure) }
        }
    }

    override fun onAppInFront(block: (inFront: Boolean) -> Unit) { front += block }

    override fun onPresenterReady(block: (ready: Boolean) -> Unit) { presenter += block }

    override fun <T : Any> provide(type: Class<T>, service: T) { services[type] = service }

    override fun <T : Any> service(type: Class<T>): T? = type.cast(lookup(type))

    fun startPublishing(state: PublishedState) {
        if (published != null) return
        published = state
        val scoped = ScopedState(state, scope)
        publishers.toList().forEach { block ->
            try { scoped.block() } catch (failure: Exception) { Log.w(TAG, "plugin $id publisher failed", failure) }
        }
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
            stops.asReversed().forEach { block -> runCatching(block).onFailure { android.util.Log.w("AppServer", "plugin $id did not stop cleanly", it) } }
        }
    }
}

/** The published state as one plugin sees it: what it follows ends with the plugin. */
private class ScopedState(private val state: PublishedState, private val scope: CoroutineScope) : PublishedState {
    override val current: ServerState get() = state.current

    override fun update(change: ServerState.() -> ServerState) = state.update(change)

    override fun <T> follow(flow: Flow<T>, into: ServerState.(T) -> ServerState) {
        scope.launch {
            try {
                flow.collect { value ->
                    state.update {
                        try { into(value) } catch (failure: Exception) { Log.w(TAG, "plugin state reducer failed", failure); this }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "plugin state flow failed", failure)
            }
        }
    }

    override fun broadcast(notification: JsonRpcNotification) = state.broadcast(notification)
}

/** Another agent's turns, run through the server's runtime ([OutsideTurns]). */
private class ServerOutsideTurns(private val app: Context) : OutsideTurns {
    override fun follow(runId: String): ExecutionSubscription = ExecutionEvents.subscribe(runId)

    override suspend fun run(text: String, runId: String, sessionId: String) =
        RuntimeSession.submitExternal(app, text, RunIntake(runId, sessionId, external = true))

    override suspend fun input(sessionId: String, runId: String, messageId: String, text: String, questionId: String?): SteerResult =
        RuntimeSession.postExternalInput(sessionId, runId, messageId, text, questionId)

    override suspend fun cancel(sessionId: String, runId: String) = RuntimeSession.cancelExternal(sessionId, runId)
}

/**
 * A plugin's routes: a fault of its own code in a handler (a class or method missing, its stack overflowing) stops the
 * plugin ([fault]) and is answered as the plugin's failure, instead of going on up and ending the process (P12); the VM
 * failing still goes on up.
 */
private class GuardedRoutes(private val table: RouteTable, private val id: String, private val fault: (Throwable) -> Unit) : RouteTable {
    override fun <P, R> on(method: RequestMethod<P, R>, block: suspend (P) -> R) = table.on(method) { params ->
        try {
            block(params)
        } catch (error: Throwable) {
            if (ServerFaults.isVmFailure(error) || !ServerFaults.isFatal(error)) throw error
            fault(error)
            throw IllegalStateException("The plugin $id failed: ${error.javaClass.simpleName}: ${error.message.orEmpty()}", error)
        }
    }
}
