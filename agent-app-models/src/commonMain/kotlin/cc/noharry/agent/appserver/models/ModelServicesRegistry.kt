package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.models.deepseek.CoreDeepSeekAdapter
import cc.noharry.agent.appserver.protocol.CalendarDate
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.ModelFacts
import cc.noharry.agent.appserver.protocol.ModelPrice
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.server.ServiceKey
import cc.noharry.agent.appserver.server.serviceKey
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.transport.HttpTransport

/**
 * Multiplatform registry of model services and adapters exposed via [SERVICE_KEY] when [CoreModelsPlugin] is running.
 */
@ExperimentalAppServerApi
class ModelServicesRegistry(
    val adapters: List<CoreModelServiceAdapter>,
    val transport: HttpTransport = defaultModelsHttpTransport(),
) {
    private val servicePairs: List<Pair<CoreModelServiceAdapter, ModelServiceDescriptor>> =
        adapters.flatMap { adapter -> adapter.services.map { adapter to it } }.distinctBy { it.second.id }

    /** Every known model service, each id once, in adapter order. */
    val services: List<ModelServiceDescriptor> = servicePairs.map { it.second }

    /** Service by [id], or null when unknown. */
    fun service(id: String): ModelServiceDescriptor? = servicePairs.firstOrNull { it.second.id == id }?.second

    /** First adapter and service serving [baseUrl], or null. */
    fun adapterFor(baseUrl: String): Pair<CoreModelServiceAdapter, ModelServiceDescriptor>? =
        adapters.firstNotNullOfOrNull { adapter -> adapter.serviceOf(baseUrl)?.let { adapter to it } }

    /** Adapter and service matching [id], or null. */
    fun adapterNamed(id: String): Pair<CoreModelServiceAdapter, ModelServiceDescriptor>? =
        servicePairs.firstOrNull { it.second.id == id }

    /**
     * Known facts for [model]: [overrides] win over the service at [baseUrl], falling back to any registered service
     * listing [model] or its bare id (`relay/model` -> `model`).
     */
    fun facts(
        model: String,
        baseUrl: String? = null,
        overrides: Map<String, ModelFacts> = emptyMap(),
    ): ModelFacts {
        val bare = model.bareModelId()
        val host = overrides[model] ?: overrides[bare]
        val atService = baseUrl?.let(::adapterFor)?.let { (adapter, service) ->
            adapter.facts(service, model) ?: adapter.facts(service, bare)
        }
        val byName = atService ?: listOf(model, bare).firstNotNullOfOrNull { name ->
            servicePairs.firstNotNullOfOrNull { (adapter, service) -> adapter.facts(service, name) }
        }
        return (host ?: ModelFacts()).over(byName ?: ModelFacts())
    }

    /**
     * Price for [model] on [day]: [overrides] win, then the service at [baseUrl] in its endpoint's region, else the
     * first service pricing [model] or its bare id in that service's default region.
     */
    fun price(
        model: String,
        baseUrl: String? = null,
        day: CalendarDate = CoreServiceCatalog.currentUtcDate(),
        overrides: Map<String, ModelPrice> = emptyMap(),
    ): ModelPrice? {
        val bare = model.bareModelId()
        overrides[model]?.let { return it }
        overrides[bare]?.let { return it }
        baseUrl?.let(::adapterFor)?.let { (adapter, service) ->
            val region = service.regionOf(baseUrl)
            return adapter.price(service, model, region, day) ?: adapter.price(service, bare, region, day)
        }
        return listOf(model, bare).firstNotNullOfOrNull { name ->
            servicePairs.firstNotNullOfOrNull { (adapter, service) -> adapter.price(service, name, service.defaultRegion, day) }
        }
    }

    /** Classifies [failure] using the adapter serving [baseUrl], falling back to generic wire rules. */
    fun classify(baseUrl: String, failure: ModelServiceFailure): ModelServiceFailureKind? =
        adapterFor(baseUrl)?.let { (adapter, service) -> adapter.classify(service, failure) } ?: failure.genericKind()

    /** Applies all adapters' key-sharing rules across [profiles]. */
    fun shareKeys(profiles: List<ModelConnectionConfig>): List<ModelConnectionConfig> =
        adapters.fold(profiles) { current, adapter -> adapter.shareKeys(current) }

    /** Fills blank connection defaults from matching services in this registry. */
    fun resolveDefaults(config: ModelConnectionConfig, serviceId: String? = null): ModelConnectionConfig =
        ModelClientFactory.resolveDefaults(config, serviceId = serviceId, services = services)

    /** Builds a KMP [ModelClient] for [config], resolving defaults and wiring failure classification. */
    fun createClient(
        config: ModelConnectionConfig,
        transport: HttpTransport = this.transport,
    ): ModelClient {
        val resolved = resolveDefaults(config)
        val adapter = adapterFor(resolved.baseUrl)?.first
        return adapter?.createClient(resolved, transport)
            ?: ModelClientFactory.createClient(resolved, adapter = null, transport = transport)
    }

    /** Lists models for [config] using the matching adapter (if any) over [transport]. */
    suspend fun listModels(
        config: ModelConnectionConfig,
        transport: HttpTransport = this.transport,
    ): List<String> {
        val resolved = resolveDefaults(config)
        val matched = adapterFor(resolved.baseUrl)
        return matched?.let { (adapter, service) -> adapter.listModels(service, resolved, transport) }
            ?: ModelClientFactory.fetchModels(resolved, service = null, transport = transport)
    }

    /** Protocol views for `services/list`. */
    fun serviceViews(): List<ServiceView> = services.map { it.view() }

    companion object {
        /** Typed [ServiceKey] under which [CoreModelsPlugin] registers this [ModelServicesRegistry]. */
        val SERVICE_KEY: ServiceKey<ModelServicesRegistry> = serviceKey("cc.noharry.agent.appserver.models.registry")

        /** Default multiplatform registry containing every service from `services.json` plus DeepSeek's extras. */
        fun default(transport: HttpTransport = defaultModelsHttpTransport()): ModelServicesRegistry =
            ModelServicesRegistry(defaultAdapters(), transport)

        @AppServerPluginApi
        fun defaultAdapters(): List<CoreModelServiceAdapter> =
            CoreServiceCatalog.services.map { service ->
                if (service.id == CoreDeepSeekAdapter.SERVICE_ID) CoreDeepSeekAdapter else DefaultModelServiceAdapter(service)
            }
    }
}
