package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.models.deepseek.DeepSeekFindingException
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.ServiceBalanceParams
import cc.noharry.agent.appserver.protocol.ServiceBalanceResult
import cc.noharry.agent.appserver.protocol.ServiceCheckParams
import cc.noharry.agent.appserver.protocol.ServiceCheckView
import cc.noharry.agent.appserver.protocol.ServiceListResult
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.text
import cc.noharry.agent.appserver.server.CoreAppServerPlugin
import cc.noharry.agent.appserver.server.CorePluginContext
import cc.noharry.agent.appserver.server.RouteModule
import cc.noharry.agent.appserver.server.ServiceKey
import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.platform.PlatformSha256
import cc.noharry.agent.transport.HttpTransport
import kotlin.coroutines.cancellation.CancellationException

/**
 * Multiplatform model services plugin for JVM, Android, and iOS hosts using `AppServer.start(...)` and explicit
 * registration (`CoreAppServerConfig.plugins` or `PluginRegistry`).
 *
 * Publishes [ModelServicesRegistry] under [SERVICE_KEY], offers the `"models"` feature, and installs platform-neutral
 * `services/list`, `services/balance`, `services/check`, and `services/checked` JSON-RPC routes backed by KMP
 * [HttpTransport].
 */
@ExperimentalAppServerApi
class CoreModelsPlugin(
    private val transport: HttpTransport = defaultModelsHttpTransport(),
    private val extraAdapters: List<CoreModelServiceAdapter> = emptyList(),
) : CoreAppServerPlugin {
    override val id: String = PLUGIN_ID

    override fun apply(ctx: CorePluginContext) {
        val registry = ModelServicesRegistry(extraAdapters + defaultAdapters(), transport)
        val checksLock = PlatformReentrantLock()
        val storedChecks = LinkedHashMap<String, StoredCheck>()
        ctx.offer(FEATURE_ID)
        ctx.provide(SERVICE_KEY, registry)
        ctx.routes(CoreServiceRoutes(registry, transport, checksLock, storedChecks))
        ctx.onStop { checksLock.withLock { storedChecks.clear() } }
    }

    companion object {
        const val PLUGIN_ID: String = "models"
        const val FEATURE_ID: String = "models"

        /** Typed [ServiceKey] to look up [ModelServicesRegistry] from `AppServerInstance.service(...)`. */
        val SERVICE_KEY: ServiceKey<ModelServicesRegistry> = ModelServicesRegistry.SERVICE_KEY

        /** One KMP adapter per service in `services.json`, with DeepSeek's extras. */
        fun defaultAdapters(): List<CoreModelServiceAdapter> = ModelServicesRegistry.defaultAdapters()
    }
}

private data class StoredCheck(
    val serviceId: String,
    val fingerprint: String,
    val view: ServiceCheckView,
)

@ExperimentalAppServerApi
private class CoreServiceRoutes(
    private val registry: ModelServicesRegistry,
    private val transport: HttpTransport,
    private val lock: PlatformReentrantLock,
    private val stored: MutableMap<String, StoredCheck>,
) : RouteModule {
    override fun cc.noharry.agent.appserver.server.RouteTable.install() {
        on(ServiceRequests.LIST) { ServiceListResult(registry.serviceViews()) }
        on(ServiceRequests.BALANCE) { handleBalance(it) }
        on(ServiceRequests.CHECKED) { handleChecked(it) }
        on(ServiceRequests.CHECK) { handleCheck(it) }
    }

    private suspend fun handleBalance(params: ServiceBalanceParams): ServiceBalanceResult {
        val (adapter, _) = requireOffering(params.service, ModelServiceDescriptor::balance)
        val key = params.apiKey.trim().ifEmpty { params.connection?.apiKey?.trim().orEmpty() }
        if (key.isEmpty()) throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, NO_KEY_MESSAGE)
        val relayUrl = params.url?.takeIf { params.connection != null }
        return try {
            val view = adapter.balance(key, relayUrl, transport)
            view?.let { ServiceBalanceResult(balance = it) } ?: balanceFailed(finding(FindingCode.MODEL_PROBE_NOT_BALANCE))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: DeepSeekFindingException) {
            balanceFailed(error.finding)
        } catch (error: Exception) {
            balanceFailed(text(error.message ?: error::class.simpleName ?: "Exception"))
        }
    }

    private fun handleChecked(params: ServiceCheckParams): ServiceCheckView {
        requireOffering(params.service, ModelServiceDescriptor::relayCheck)
        val conn = params.connection
        val key = conn.apiKey.trim()
        val existing = lock.withLock { stored[conn.profileId] }
            ?.takeIf { it.serviceId == params.service }
            ?: return ServiceCheckView(checked = false, current = false, hasKey = key.isNotEmpty())
        val fingerprint = checkFingerprint(params.service, conn.endpoint.wireName, conn.baseUrl, conn.model, key)
        return if (existing.fingerprint == fingerprint) {
            existing.view
        } else {
            ServiceCheckView(checked = true, current = false, hasKey = key.isNotEmpty())
        }
    }

    private suspend fun handleCheck(params: ServiceCheckParams): ServiceCheckView {
        val (adapter, _) = requireOffering(params.service, ModelServiceDescriptor::relayCheck)
        val conn = params.connection
        val key = conn.apiKey.trim()
        if (key.isEmpty()) return ServiceCheckView(checked = false, current = false, hasKey = false)
        val view = adapter.checkRelay(conn.endpoint, conn.baseUrl, key, conn.model, transport)
            ?: ServiceCheckView(hasKey = true)
        val fingerprint = checkFingerprint(params.service, conn.endpoint.wireName, conn.baseUrl, conn.model, key)
        lock.withLock {
            stored[conn.profileId] = StoredCheck(serviceId = params.service, fingerprint = fingerprint, view = view)
        }
        return view
    }

    private fun checkFingerprint(serviceId: String, endpoint: String, baseUrl: String, model: String, key: String): String =
        PlatformSha256.hex(
            listOf(serviceId, endpoint, baseUrl.trim().trimEnd('/'), model.trim(), key).joinToString("\n").encodeToByteArray(),
        )

    private fun requireOffering(
        id: String,
        predicate: (ModelServiceDescriptor) -> Boolean,
    ): Pair<CoreModelServiceAdapter, ModelServiceDescriptor> {
        val matched = registry.adapterNamed(id)
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "No adapter knows the model service $id.")
        if (!predicate(matched.second)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "The model service $id does not answer this request.")
        }
        return matched
    }

    private fun balanceFailed(cause: Finding): ServiceBalanceResult =
        ServiceBalanceResult(failure = Finding(FindingCode.MODEL_BALANCE_FAILED, more = listOf(cause)))

    private companion object {
        const val NO_KEY_MESSAGE = "services/balance needs apiKey or connection.apiKey"
    }
}
