package cc.noharry.agent.appserver.rpc

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.core.ConnectionCeiling
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement

/** Context supplied to dynamic plugin or platform-shell RPC handlers registered on [ExtensionRpcRouter]. */
@ExperimentalAppServerApi
@AppServerPluginApi
data class ExtensionRpcContext(
    val connectionId: String,
    val method: String,
    val ceiling: ConnectionCeiling,
    val focusedSessionId: String?,
)

/** Handler for one dynamic extension JSON-RPC method (`turn/undo`, `checkpoint/list`, platform routes, etc.). */
@ExperimentalAppServerApi
@AppServerPluginApi
fun interface ExtensionRpcHandler {
    suspend fun handle(params: JsonElement?, context: ExtensionRpcContext): JsonElement?
}

/** Descriptor for one dynamically registered plugin or platform-shell JSON-RPC route. */
@ExperimentalAppServerApi
@AppServerPluginApi
data class ExtensionRoute(
    val method: String,
    val ownerId: String,
    val requiresInteractive: Boolean = false,
    val handler: ExtensionRpcHandler,
) {
    init {
        require(method.isNotBlank() && '/' in method) { "Extension RPC method '$method' must be namespaced (e.g. 'turn/undo')." }
        require(ownerId.isNotBlank()) { "Extension route ownerId must not be blank." }
    }
}

/**
 * Dynamic JSON-RPC route table for plugin and platform-shell extensions.
 * Core canonical methods (`initialize`, `session/...`, `turn/{start,steer,interrupt}`, `approval/...`, `question/...`,
 * `config/...`) are reserved and cannot be hijacked by extensions.
 */
internal class ExtensionRpcRouter {
    private val mutex = Mutex()
    private val routes = LinkedHashMap<String, ExtensionRoute>()

    suspend fun register(route: ExtensionRoute) = mutex.withLock {
        require(route.method !in RESERVED_CORE_METHODS) {
            "Extension '${route.ownerId}' cannot override reserved core RPC method '${route.method}'."
        }
        val existing = routes[route.method]
        require(existing == null || existing.ownerId == route.ownerId) {
            "Extension RPC method '${route.method}' is already owned by '${existing?.ownerId}'."
        }
        routes[route.method] = route
    }

    suspend fun unregisterOwner(ownerId: String): Int = mutex.withLock {
        val toRemove = routes.entries.filter { it.value.ownerId == ownerId }.map { it.key }
        toRemove.forEach(routes::remove)
        toRemove.size
    }

    suspend fun listMethods(): Set<String> = mutex.withLock { routes.keys.toSet() }

    suspend fun dispatch(
        method: String,
        params: JsonElement?,
        context: ExtensionRpcContext,
    ): Pair<Boolean, JsonElement?> {
        val route = mutex.withLock { routes[method] } ?: return false to null
        if (route.requiresInteractive && !context.ceiling.interactive) {
            throw RpcErrorMapper.rejected(
                RpcErrorMapper.CODE_INTERACTION_UNAVAILABLE,
                "Extension method '$method' requires an interactive connection.",
                mapOf("method" to method, "owner" to route.ownerId),
            )
        }
        return true to route.handler.handle(params, context)
    }

    companion object {
        private val RESERVED_CORE_METHODS: Set<String> = setOf(
            "initialize",
            "initialized",
            "session/create",
            "session/open",
            "session/list",
            "session/read",
            "session/fork",
            "session/delete",
            "session/updateMetadata",
            "session/subscribe",
            "session/unsubscribe",
            "session/exportMetrics",
            "turn/start",
            "turn/steer",
            "turn/interrupt",
            "approval/respond",
            "question/answer",
            "swarm/status",
            "swarm/board",
            "swarm/post",
            "swarm/close",
            "config/get",
            "config/setOption",
            "config/setModel",
            "config/connect",
            "config/reload",
            "config/fetchModels",
        )
    }
}
