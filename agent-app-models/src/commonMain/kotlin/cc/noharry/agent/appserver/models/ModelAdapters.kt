package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.protocol.BalanceView
import cc.noharry.agent.appserver.protocol.CalendarDate
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.ModelFacts
import cc.noharry.agent.appserver.protocol.ModelPrice
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceCheckView
import cc.noharry.agent.model.AnthropicModelClient
import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.model.ServerSideSearchCapability
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Platform-neutral model connection configuration used to resolve service defaults, share keys, list remote models,
 * and instantiate KMP [ModelClient]s backed by [HttpTransport].
 */
@ExperimentalAppServerApi
data class ModelConnectionConfig(
    val profileId: String = "",
    val provider: ModelProvider = ModelProvider.OPENAI,
    val endpoint: ProviderEndpoint = ProviderEndpoint.defaultFor(provider),
    val baseUrl: String = "",
    val model: String = "",
    val apiKey: String = "",
    val stream: Boolean = true,
    val serverSideSearch: Boolean = false,
    val searchCapability: ServerSideSearchCapability? = null,
    val promptCaching: Boolean? = null,
    val maxOutputTokens: Int? = null,
    val endpointGiven: Boolean = false,
)

/**
 * Platform-neutral service adapter contract for JVM, Android, and iOS hosts using [CoreModelsPlugin].
 */
@AppServerPluginApi
interface CoreModelServiceAdapter {
    /** Model services handled by this adapter. */
    val services: List<ModelServiceDescriptor>

    /** Service of [services] serving [baseUrl], or null. */
    fun serviceOf(baseUrl: String): ModelServiceDescriptor? = services.firstOrNull { it.serves(baseUrl) }

    /** Documented facts for [model] at [service], or null when unlisted. */
    fun facts(service: ModelServiceDescriptor, model: String): ModelFacts? = service.model(model)?.facts

    /** Documented price for [model] at [service] in [region] on [day], or null when unlisted. */
    fun price(
        service: ModelServiceDescriptor,
        model: String,
        region: String?,
        day: CalendarDate = CoreServiceCatalog.currentUtcDate(),
    ): ModelPrice? = service.model(model)?.priceIn(region, day)

    /** Failure classification for [failure] on [service], or null for generic wire rules. */
    fun classify(service: ModelServiceDescriptor, failure: ModelServiceFailure): ModelServiceFailureKind? =
        failure.kindBy(service.errors)

    /** Shares API keys across profiles belonging to a single-site service. */
    fun shareKeys(profiles: List<ModelConnectionConfig>): List<ModelConnectionConfig> = profiles

    /** Creates a KMP [HttpTransport]-backed [ModelClient] with service-aware defaults and failure classification. */
    fun createClient(
        config: ModelConnectionConfig,
        transport: HttpTransport = defaultModelsHttpTransport(),
    ): ModelClient = ModelClientFactory.createClient(config, adapter = this, transport = transport)

    /** Fetches model ids offered by [service] via [transport], or returns documented catalog ids when unlisted remotely. */
    suspend fun listModels(
        service: ModelServiceDescriptor,
        config: ModelConnectionConfig,
        transport: HttpTransport = defaultModelsHttpTransport(),
    ): List<String> = ModelClientFactory.fetchModels(config, service = service, transport = transport)

    /** Optional key balance query for services with [ModelServiceDescriptor.balance]. */
    suspend fun balance(
        apiKey: String,
        relayUrl: String? = null,
        transport: HttpTransport = defaultModelsHttpTransport(),
    ): BalanceView? = null

    /** Optional relay capability probe for services with [ModelServiceDescriptor.relayCheck]. */
    suspend fun checkRelay(
        endpoint: ProviderEndpoint,
        baseUrl: String,
        apiKey: String,
        model: String,
        transport: HttpTransport = defaultModelsHttpTransport(),
    ): ServiceCheckView? = null

    /** Whether [endpoint] at [baseUrl] natively supports this service's history updates. */
    fun supportsNativeUpdates(endpoint: ProviderEndpoint, baseUrl: String): Boolean = false
}

/** Data-driven [CoreModelServiceAdapter] backed directly by a [ModelServiceDescriptor] from `services.json`. */
@AppServerPluginApi
open class DefaultModelServiceAdapter(service: ModelServiceDescriptor) : CoreModelServiceAdapter {
    override val services: List<ModelServiceDescriptor> = listOf(service)

    override fun shareKeys(profiles: List<ModelConnectionConfig>): List<ModelConnectionConfig> {
        val service = services.single()
        if (service.keyPages.values.distinct().size > 1) return profiles
        val key = profiles.firstOrNull { service.serves(it.baseUrl) && it.apiKey.isNotBlank() }?.apiKey ?: return profiles
        return profiles.map { profile ->
            if (service.serves(profile.baseUrl) && profile.apiKey.isBlank()) profile.copy(apiKey = key) else profile
        }
    }

    override fun toString(): String = "DefaultModelServiceAdapter(${services.single().id})"
}

/**
 * Multiplatform factory for resolving service defaults, listing models over [HttpTransport], and building
 * OpenAI Chat Completions, OpenAI Responses, and Anthropic Messages [ModelClient]s.
 */
@ExperimentalAppServerApi
object ModelClientFactory {
    /** Default server-side search wire capability for [endpoint]. */
    fun defaultSearchCapability(endpoint: ProviderEndpoint): ServerSideSearchCapability = when (endpoint) {
        ProviderEndpoint.CHAT_COMPLETIONS -> ServerSideSearchCapability.OPENAI_CHAT_OPTIONS
        ProviderEndpoint.RESPONSES -> ServerSideSearchCapability.OPENAI_RESPONSES_TOOL
        ProviderEndpoint.MESSAGES -> ServerSideSearchCapability.ANTHROPIC_SERVER_TOOL
    }

    /**
     * Fills blank `baseUrl`, `endpoint`, `model`, and `searchCapability` from a matching catalog service without
     * overwriting explicit values supplied by the caller.
     */
    fun resolveDefaults(
        config: ModelConnectionConfig,
        serviceId: String? = null,
        services: List<ModelServiceDescriptor> = CoreServiceCatalog.services,
    ): ModelConnectionConfig {
        val targetId = serviceId ?: config.profileId.takeIf { it.isNotBlank() }
        val service = targetId?.let { id -> services.firstOrNull { it.id == id } }
            ?: config.baseUrl.takeIf { it.isNotBlank() }?.let { url -> services.firstOrNull { it.serves(url) } }
            ?: return config
        if (config.baseUrl.isNotBlank()) return config
        val defaultEndpoint = service.defaultEndpointFor(config.provider)
        val chosen = (if (config.endpointGiven) service.endpointFor(config.provider, config.endpoint) else defaultEndpoint)
            ?: return config
        return config.copy(
            baseUrl = chosen.baseUrl,
            endpoint = chosen.endpoint,
            searchCapability = config.searchCapability ?: defaultSearchCapability(chosen.endpoint),
            model = config.model.ifBlank { service.defaultModel?.takeIf { chosen == defaultEndpoint }.orEmpty() },
        )
    }

    /** Builds the HTTP request to list remote models for [config] according to [service]'s wire metadata. */
    fun buildModelsListRequest(
        service: ModelServiceDescriptor?,
        config: ModelConnectionConfig,
    ): HttpRequest {
        val url = service?.modelsUrl ?: "${config.baseUrl.trim().trimEnd('/')}/models"
        val useAnthropicAuth = config.endpoint == ProviderEndpoint.MESSAGES && service?.modelsUrl == null
        val key = config.apiKey.trim()
        val headers = if (useAnthropicAuth) {
            mapOf("x-api-key" to key, "anthropic-version" to ANTHROPIC_API_VERSION, "Accept" to JSON_ACCEPT)
        } else {
            buildMap {
                put("Accept", JSON_ACCEPT)
                if (key.isNotEmpty()) put("Authorization", "Bearer $key")
            }
        }
        return HttpRequest(method = "GET", url = url, headers = headers)
    }

    /** Lists models from [service] (either directly from catalog data or via [transport]). */
    suspend fun fetchModels(
        config: ModelConnectionConfig,
        service: ModelServiceDescriptor? = null,
        transport: HttpTransport = defaultModelsHttpTransport(),
    ): List<String> {
        if (service != null && !service.listsModels) return service.models.map { it.id }
        val response = transport.execute(buildModelsListRequest(service, config))
        val body = response.body.decodeToString()
        if (response.statusCode !in HTTP_OK_RANGE) {
            throw IllegalStateException("Model list failed with HTTP ${response.statusCode}: ${body.take(MAX_ERR_CHARS)}")
        }
        val prefix = service?.listedIdPrefix.orEmpty()
        return parseModelIds(body, prefix)
    }

    /** Instantiates a KMP [ModelClient] for [config] over [transport], wrapped with service failure classification. */
    fun createClient(
        config: ModelConnectionConfig,
        adapter: CoreModelServiceAdapter? = null,
        transport: HttpTransport = defaultModelsHttpTransport(),
    ): ModelClient {
        val services = adapter?.services ?: CoreServiceCatalog.services
        val resolved = resolveDefaults(config, services = services)
        val matchedService = adapter?.serviceOf(resolved.baseUrl) ?: CoreServiceCatalog.serviceAt(resolved.baseUrl)
        val facts = matchedService?.let { svc ->
            adapter?.facts(svc, resolved.model) ?: svc.model(resolved.model)?.facts
        } ?: ModelFacts()
        val effectiveMaxOutput = resolved.maxOutputTokens ?: facts.requestOutputTokens?.toInt()
        val wire = buildWireClient(resolved, effectiveMaxOutput, transport)
        return ClassifiedCoreModelClient(wire, knownHost = matchedService != null) { failure ->
            matchedService?.let { svc -> adapter?.classify(svc, failure) ?: failure.kindBy(svc.errors) }
        }
    }

    private fun buildWireClient(
        config: ModelConnectionConfig,
        maxOutputTokens: Int?,
        transport: HttpTransport,
    ): ModelClient {
        val searchCap = config.searchCapability ?: defaultSearchCapability(config.endpoint)
        return when (config.endpoint) {
            ProviderEndpoint.CHAT_COMPLETIONS -> OpenAiModelClient(
                apiKeyProvider = { config.apiKey },
                model = config.model,
                baseUrl = config.baseUrl,
                stream = config.stream,
                serverSideSearch = config.serverSideSearch,
                searchCapability = searchCap,
                transport = transport,
                maxOutputTokens = maxOutputTokens,
            )
            ProviderEndpoint.RESPONSES -> OpenAiModelClient(
                apiKeyProvider = { config.apiKey },
                model = config.model,
                baseUrl = config.baseUrl,
                stream = config.stream,
                endpoint = ProviderEndpoint.RESPONSES.wireName,
                serverSideSearch = config.serverSideSearch,
                searchCapability = searchCap,
                transport = transport,
                maxOutputTokens = maxOutputTokens,
            )
            ProviderEndpoint.MESSAGES -> AnthropicModelClient(
                apiKeyProvider = { config.apiKey },
                model = config.model,
                baseUrl = config.baseUrl,
                stream = config.stream,
                serverSideSearch = config.serverSideSearch,
                searchCapability = searchCap,
                transport = transport,
                promptCaching = config.promptCaching ?: (config.baseUrl.modelUrlHost() == ANTHROPIC_HOST),
                maxOutputTokens = maxOutputTokens,
            )
        }
    }

    private fun parseModelIds(body: String, prefix: String): List<String> {
        val root = Json.parseToJsonElement(body) as? JsonObject ?: return emptyList()
        val entries = (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray) ?: return emptyList()
        return entries.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val rawId = (obj["id"] ?: obj["name"])?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            rawId.removePrefix(prefix).takeIf { it.isNotEmpty() }
        }.distinct().sorted()
    }

    private const val ANTHROPIC_API_VERSION = "2023-06-01"
    private const val ANTHROPIC_HOST = "api.anthropic.com"
    private const val JSON_ACCEPT = "application/json"
    private val HTTP_OK_RANGE = 200..299
    private const val MAX_ERR_CHARS = 160
}
