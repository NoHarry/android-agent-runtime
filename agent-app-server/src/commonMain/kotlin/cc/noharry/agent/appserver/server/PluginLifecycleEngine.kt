package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.PackageProblem
import cc.noharry.agent.appserver.protocol.PackageRefusal
import cc.noharry.agent.appserver.protocol.PluginView
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Explicit lifecycle state of a plugin registered in a plugin host. */
enum class PluginState {
    REGISTERED,
    RUNNING,
    STOPPED,
    FAILED,
    LEFT_OUT,
}

/** Descriptor and lifecycle operations supplied by a host implementation to [PluginLifecycleEngine]. */
internal interface PluginLifecycleAdapter<P : Any, R : Any> {
    fun idOf(plugin: P): String
    fun needsOf(plugin: P): Set<String>
    fun isRequired(plugin: P): Boolean
    fun createRunning(plugin: P, scope: CoroutineScope, fault: (Throwable) -> Unit): R
    fun applyPlugin(plugin: P, running: R)
    fun startPublishing(running: R, state: PublishedState)
    fun stopRunning(running: R)
    fun onRefresh(allPlugins: List<P>, running: Map<String, R>)
    fun isVmFailure(error: Throwable): Boolean = false
    fun isFatal(error: Throwable): Boolean = false
    fun reportFault(pluginId: String, error: Throwable) = Unit
    fun logWarning(message: String, error: Throwable? = null) = Unit
}

/**
 * Shared pure-Kotlin plugin lifecycle state machine (topological dependency startup, dynamic add/replace/remove,
 * enable/disable switches, fault isolation, and state publisher attachment).
 */
internal class PluginLifecycleEngine<P : Any, R : Any>(
    listedPlugins: List<P>,
    discoveredPlugins: List<P> = emptyList(),
    private val store: PluginSwitches,
    private val main: CoroutineContext,
    private val adapter: PluginLifecycleAdapter<P, R>,
) {
    private val leftOut = LinkedHashMap<P, PackageRefusal>()
    private val discoveredIds: Set<String>
    private val plugins: MutableList<P>
    private val running = LinkedHashMap<String, R>()
    private val failed = HashSet<String>()
    private val problems = HashMap<String, PackageRefusal>()
    private var publishedState: PublishedState? = null

    init {
        val listedIds = listedPlugins.map(adapter::idOf)
        require(listedIds.size == listedIds.toSet().size) { "Two plugins share an id: $listedIds" }
        val kept = pruneDiscovered(listedIds.toSet(), discoveredPlugins)
        this.plugins = (listedPlugins + kept).toMutableList()
        this.discoveredIds = kept.mapTo(HashSet(), adapter::idOf)
        val allIds = this.plugins.map(adapter::idOf).toSet()
        listedPlugins.forEach { plugin ->
            val missing = adapter.needsOf(plugin) - allIds
            require(missing.isEmpty()) { "${adapter.idOf(plugin)} needs a plugin the host does not list: $missing" }
        }
    }

    fun startAll() = startAll(failFastOptional = false)

    fun close() {
        running.keys.toList().asReversed().forEach(::stop)
        publishedState = null
    }

    fun baseViews(): List<Pair<P?, PluginView>> = plugins.map { plugin ->
        val id = adapter.idOf(plugin)
        plugin to PluginView(id, isOn(plugin), id in running, adapter.isRequired(plugin), adapter.needsOf(plugin).sorted(), problem = problems[id])
    } + leftOut.map { (plugin, problem) ->
        null to PluginView(adapter.idOf(plugin), enabled = false, running = false, needs = adapter.needsOf(plugin).sorted(), problem = problem)
    }

    fun stateOf(id: String): PluginState? = when {
        id in running -> PluginState.RUNNING
        id in failed -> PluginState.FAILED
        leftOut.keys.any { adapter.idOf(it) == id } -> PluginState.LEFT_OUT
        plugin(id) != null -> if (isOn(plugin(id)!!)) PluginState.REGISTERED else PluginState.STOPPED
        else -> null
    }

    fun plugin(id: String): P? = plugins.firstOrNull { adapter.idOf(it) == id }

    fun allPlugins(): List<P> = plugins.toList()

    fun runningEntries(): Map<String, R> = LinkedHashMap(running)

    fun runningValues(): List<R> = running.values.toList()

    fun add(plugin: P) {
        val id = adapter.idOf(plugin)
        require(plugins.none { adapter.idOf(it) == id }) { "Two plugins share an id: $id" }
        val ids = plugins.map(adapter::idOf).toSet()
        val missing = adapter.needsOf(plugin) - ids
        require(missing.isEmpty()) { "$id needs a plugin the host does not list: $missing" }
        plugins += plugin
        failed -= id
        startAll(failFastOptional = true, targetId = id)
    }

    fun replace(plugin: P): P {
        val id = adapter.idOf(plugin)
        val index = plugins.indexOfFirst { adapter.idOf(it) == id }
        require(index >= 0) { "no plugin $id" }
        val ids = plugins.map(adapter::idOf).toSet()
        val missing = adapter.needsOf(plugin) - ids
        require(missing.isEmpty()) { "$id needs a plugin the host does not list: $missing" }
        val old = plugins[index]
        require(adapter.isRequired(plugin) == adapter.isRequired(old)) { "$id would change whether it can be turned off" }
        try {
            stop(id)
        } finally {
            plugins[index] = plugin
            failed -= id
        }
        startAll(failFastOptional = true, targetId = id)
        return old
    }

    fun remove(id: String) {
        val target = plugin(id) ?: throw IllegalArgumentException("no plugin $id")
        require(!adapter.isRequired(target)) { "$id cannot be removed" }
        val dependents = plugins.filter { id in adapter.needsOf(it) }.map(adapter::idOf)
        require(dependents.isEmpty()) { "$dependents need $id" }
        try {
            stop(id)
        } finally {
            plugins.remove(target)
            failed -= id
            store.forget(id)
            refresh()
        }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        leftOut.entries.firstOrNull { adapter.idOf(it.key) == id }?.let {
            throw IllegalArgumentException("$id is left out: it needs ${it.value.detail}, which the app does not have")
        }
        val target = plugin(id) ?: throw IllegalArgumentException("no plugin $id")
        require(enabled || !adapter.isRequired(target)) { "$id cannot be turned off" }
        store.set(id, enabled)
        if (enabled) failed -= id else stop(id)
        startAll(failFastOptional = enabled, targetId = if (enabled) id else null)
    }

    fun publishInto(published: PublishedState) {
        publishedState = published
        running.values.toList().forEach { instance ->
            if (instance in running.values) adapter.startPublishing(instance, published)
        }
    }

    fun stop(id: String) {
        if (id !in running) return
        plugins.filter { id in adapter.needsOf(it) }.forEach { stop(adapter.idOf(it)) }
        running.remove(id)?.let(adapter::stopRunning)
    }

    private fun startAll(failFastOptional: Boolean, targetId: String? = null) {
        val startedInPass = mutableListOf<String>()
        try {
            settle(failFastOptional, targetId, startedInPass)
        } catch (failure: Throwable) {
            rollbackStarted(startedInPass)
            throw failure
        } finally {
            refresh()
        }
    }

    private fun rollbackStarted(startedIds: List<String>) {
        startedIds.asReversed().forEach { id ->
            runCatching { stop(id) }.onFailure { error ->
                adapter.logWarning("The plugin $id did not roll back cleanly after startup failure.", error)
            }
        }
    }

    private fun pruneDiscovered(listedIds: Set<String>, discovered: List<P>): List<P> {
        var kept = discovered.filter { adapter.idOf(it) !in listedIds }
        while (true) {
            val known = listedIds + kept.map(adapter::idOf)
            val unmet = kept.filterNot { known.containsAll(adapter.needsOf(it)) }
            if (unmet.isEmpty()) return kept
            unmet.forEach { plugin ->
                val missing = (adapter.needsOf(plugin) - known).sorted()
                adapter.logWarning("The library plugin ${adapter.idOf(plugin)} needs $missing, which the app does not have; it is left out.")
                leftOut[plugin] = PackageRefusal(PackageProblem.NEEDS_MISSING, missing.joinToString())
            }
            kept = kept - unmet.toSet()
        }
    }

    private fun isOn(plugin: P): Boolean = adapter.isRequired(plugin) || store.isOn(adapter.idOf(plugin))

    private fun settle(failFastOptional: Boolean, targetId: String?, startedInPass: MutableList<String>) {
        do {
            val next = plugins.firstOrNull { plugin ->
                val id = adapter.idOf(plugin)
                id !in running && id !in failed && isOn(plugin) && running.keys.containsAll(adapter.needsOf(plugin))
            }
            next?.let { plugin ->
                val id = adapter.idOf(plugin)
                start(plugin, failFastOptional && (targetId == null || id == targetId), startedInPass)
            }
        } while (next != null)
    }

    private fun start(plugin: P, failFastOptional: Boolean, startedInPass: MutableList<String>) {
        val id = adapter.idOf(plugin)
        val handler = CoroutineExceptionHandler { _, error ->
            if (adapter.isVmFailure(error)) throw error
            adapter.reportFault(id, error)
            if (adapter.isFatal(error)) faulted(id, error)
        }
        val scope = CoroutineScope(SupervisorJob() + main + handler)
        val instance = try {
            adapter.createRunning(plugin, scope) { error -> faulted(id, error) }
        } catch (failure: Throwable) {
            scope.cancel()
            throw failure
        }
        running[id] = instance
        startedInPass += id
        try {
            adapter.applyPlugin(plugin, instance)
        } catch (failure: Throwable) {
            handleApplyFailure(plugin, id, failure, failFastOptional)
            return
        }
        if (running[id] !== instance) return
        problems -= id
        publishedState?.let { adapter.startPublishing(instance, it) }
    }

    private fun handleApplyFailure(plugin: P, id: String, failure: Throwable, failFastOptional: Boolean) {
        stop(id)
        failed += id
        problems[id] = PackageRefusal(PackageProblem.START_FAILED, failure.message ?: (failure::class.simpleName ?: "Throwable"))
        if (adapter.isVmFailure(failure)) throw failure
        val mustThrow = adapter.isRequired(plugin) ||
            (failFastOptional && id !in discoveredIds) ||
            (id in discoveredIds && failure !is Exception)
        if (mustThrow) throw failure
        adapter.logWarning("The optional plugin $id did not start; it stays off until it is turned on again.", failure)
    }

    private fun faulted(id: String, error: Throwable) {
        CoroutineScope(main).launch {
            if (id !in running) return@launch
            adapter.logWarning("The plugin $id stopped after a fault of its own.", error)
            stop(id)
            failed += id
            problems[id] = PackageRefusal(PackageProblem.START_FAILED, "stopped: ${error.message ?: (error::class.simpleName ?: "Throwable")}")
            refresh()
        }
    }

    private fun refresh() = adapter.onRefresh(plugins.toList(), LinkedHashMap(running))
}
