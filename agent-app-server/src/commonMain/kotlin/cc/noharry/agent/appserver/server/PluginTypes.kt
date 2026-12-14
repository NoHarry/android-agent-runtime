package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.InternalAppServerApi
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.protocol.jsonrpc.resultOf
import cc.noharry.agent.platform.PlatformReentrantLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

/** What the server publishes, as a plugin adds to it: each change goes out at once. Main dispatcher. */
interface PublishedState {
    /** What features published so far (their sections). */
    val current: ServerState

    fun update(change: ServerState.() -> ServerState)

    /** Every value of [flow] into what is published. */
    fun <T> follow(flow: Flow<T>, into: ServerState.(T) -> ServerState)

    /** A notification beside the state, to every client. */
    fun broadcast(notification: JsonRpcNotification)
}

/** The published state as one plugin sees it: what it follows ends with the plugin. */
internal class ScopedPublishedState(
    private val state: PublishedState,
    private val scope: CoroutineScope,
    private val onWarning: (String, Throwable) -> Unit = { _, _ -> },
) : PublishedState {
    override val current: ServerState get() = state.current

    override fun update(change: ServerState.() -> ServerState) = state.update(change)

    override fun <T> follow(flow: Flow<T>, into: ServerState.(T) -> ServerState) {
        scope.launch {
            try {
                flow.collect { value ->
                    state.update {
                        try {
                            into(value)
                        } catch (failure: Exception) {
                            onWarning("plugin state reducer failed", failure)
                            this
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onWarning("plugin state flow failed", failure)
            }
        }
    }

    override fun broadcast(notification: JsonRpcNotification) = state.broadcast(notification)
}

/** Where a part of the server says which requests it answers. */
interface RouteTable {
    fun <P, R> on(method: RequestMethod<P, R>, block: suspend (P) -> R)
}

/** A part of the server with requests of its own, installed beside the core routes. */
fun interface RouteModule {
    fun RouteTable.install()
}

@InternalAppServerApi
typealias PluginRoute = suspend (JsonRpcRequest) -> JsonElement

/** The requests one plugin answers, kept apart so they go when it stops. */
internal class RouteMap : RouteTable {
    private val routes = LinkedHashMap<String, PluginRoute>()

    val entries: Set<Map.Entry<String, PluginRoute>> get() = routes.entries

    override fun <P, R> on(method: RequestMethod<P, R>, block: suspend (P) -> R) {
        check(method.name !in routes) { "two routes for ${method.name}" }
        routes[method.name] = { request -> resultOf(method, block(request.paramsOf(method))) }
    }
}

/**
 * A plugin's routes: a fatal fault of its own code in a handler stops the plugin ([fault]) and is answered as the
 * plugin's failure instead of taking down the process; a VM failure still propagates.
 */
internal class GuardedRoutes(
    private val table: RouteTable,
    private val id: String,
    private val fault: (Throwable) -> Unit,
    private val isVmFailure: (Throwable) -> Boolean = { false },
    private val isFatal: (Throwable) -> Boolean = { false },
) : RouteTable {
    override fun <P, R> on(method: RequestMethod<P, R>, block: suspend (P) -> R) = table.on(method) { params ->
        try {
            block(params)
        } catch (error: Throwable) {
            if (isVmFailure(error) || !isFatal(error)) throw error
            fault(error)
            val name = error::class.simpleName ?: "Throwable"
            throw IllegalStateException("The plugin $id failed: $name: ${error.message.orEmpty()}", error)
        }
    }
}

/** Which plugins the person left on; one never chosen is on. */
interface PluginSwitches {
    fun isOn(id: String): Boolean

    fun set(id: String, on: Boolean)

    /** The plugin is gone: a new one under its id starts on. */
    fun forget(id: String) = set(id, true)
}

/** Thread-safe in-memory [PluginSwitches] suitable for JVM, iOS, and tests. */
class InMemoryPluginSwitches : PluginSwitches {
    private val lock = PlatformReentrantLock()
    private val values = HashMap<String, Boolean>()

    override fun isOn(id: String): Boolean = lock.withLock { values[id] ?: true }

    override fun set(id: String, on: Boolean) = lock.withLock {
        values[id] = on
    }

    override fun forget(id: String) = lock.withLock {
        values.remove(id)
        Unit
    }
}

/**
 * What is being deleted (`onClearData`): the conversation [sessionId] when the person deletes it, or every
 * conversation (null) when the app's runtime data is cleared, and then also what the plugins named in [also] keep
 * beyond conversations (`data/clear {also: ["memory"]}`).
 */
class DataClearing(val sessionId: String?, val also: Set<String> = emptySet()) {
    /** Whether plugin [id]'s own data beyond conversations goes too: every conversation is cleared, and it is named. */
    fun alsoClears(id: String): Boolean = sessionId == null && id in also
}

/**
 * A skill a plugin brings: [name] as the skill catalog lists it and the model reads it
 * (`/.agents/skills/<name>/SKILL.md`, so one path segment), [description] what the catalog says of it, [text] the
 * whole SKILL.md. The model reads it when it needs it, or with every run when [preload].
 */
class PluginSkill(val name: String, val description: String, val text: String, val preload: Boolean = false)

/**
 * An MCP server a plugin brings, reached over Streamable HTTP at [url]: its tools are `mcp__<name>__<tool>` in each
 * run while the plugin runs.
 */
class PluginMcpServer(
    val name: String,
    val label: String,
    val url: String,
    val headers: () -> Map<String, String> = { emptyMap() },
    val query: () -> Map<String, String> = { emptyMap() },
    val askBeforeActions: Boolean = false,
    val readOnlyHints: Boolean = true,
)
