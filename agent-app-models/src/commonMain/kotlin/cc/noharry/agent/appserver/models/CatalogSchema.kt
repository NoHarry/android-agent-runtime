package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.protocol.ModelFacts
import cc.noharry.agent.appserver.protocol.ModelPrice
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal fun decodeCatalogData(text: String): CatalogData =
    CATALOG_JSON.decodeFromString(CatalogData.serializer(), text)

@Serializable
internal class CatalogData(val format: Int, val services: List<ServiceData>)

/** One service in `services.json`; see the data file for what each field holds. */
@Serializable
internal class ServiceData(
    val id: String,
    val label: String,
    val source: String,
    val asOf: String,
    val endpoints: List<EndpointData>,
    val hosts: List<String> = emptyList(),
    val hostRegions: Map<String, String> = emptyMap(),
    val keyHint: String = "",
    val keyPages: Map<String, String> = emptyMap(),
    val modelsUrl: String? = null,
    val listsModels: Boolean = true,
    val listedIdPrefix: String = "",
    val usageFields: UsageFieldsData? = null,
    val errors: List<ErrorData> = emptyList(),
    val retry: RetryData? = null,
    val balance: Boolean = false,
    val relayCheck: Boolean = false,
    val defaultModel: String? = null,
    val defaultModelReason: String = "",
    val currency: String,
    val pricesSource: String = "",
    val pricesRegion: String = "",
    val priceLists: List<PriceListData> = emptyList(),
    val notes: List<String> = emptyList(),
    val models: List<ModelData> = emptyList(),
) {
    fun toCoreService(): ModelServiceDescriptor = ModelServiceDescriptor(
        id = id,
        label = label,
        endpoints = endpoints.map {
            ModelServiceEndpoint(ProviderEndpoint.entries.single { e -> e.wireName == it.endpoint }, it.baseUrl, it.region)
        },
        hosts = hosts.toSet(),
        keyHint = keyHint,
        keyPages = keyPages,
        models = models.map { it.toCoreModel(this) },
        modelsUrl = modelsUrl,
        listsModels = listsModels,
        listedIdPrefix = listedIdPrefix,
        usageFields = usageFields?.let { ModelUsageFields(it.cacheHit, it.cacheMiss) },
        errors = errors.map { ModelErrorRule(ModelServiceFailureKind.valueOf(it.kind), it.status, it.pattern) },
        retry = retry?.let { ModelRetryPolicy(it.attempts, it.initialBackoffMillis, it.maxBackoffMillis) },
        balance = balance,
        relayCheck = relayCheck,
        source = source,
        asOf = asOf,
        defaultModel = defaultModel,
        hostRegions = hostRegions,
    )

    /** [price] in its region's list (the service's own [pricesRegion] unless overridden). */
    fun price(price: PriceData): ModelPrice {
        val region = price.region.ifEmpty { pricesRegion }
        val list = priceLists.firstOrNull { it.region == region }
        return ModelPrice(
            input = price.input,
            output = price.output,
            cacheRead = price.cachedInput,
            cacheWrite = price.cacheWrite,
            source = id,
            currency = list?.currency ?: currency,
            asOf = list?.asOf ?: asOf,
            region = region.ifEmpty { null },
            effectiveFrom = price.effectiveFrom,
        )
    }
}

@Serializable
internal class EndpointData(val endpoint: String, val baseUrl: String, val region: String = "")

/** A service's price list for an additional region beyond [ServiceData.pricesRegion]. */
@Serializable
internal class PriceListData(val region: String, val currency: String, val source: String, val asOf: String)

@Serializable
internal class UsageFieldsData(val cacheHit: String, val cacheMiss: String? = null)

@Serializable
internal class ErrorData(val kind: String, val status: Int? = null, val pattern: String? = null, val source: String)

@Serializable
internal class RetryData(val attempts: Int, val initialBackoffMillis: Long, val maxBackoffMillis: Long, val source: String)

@Serializable
internal class ModelData(
    val id: String,
    val aliases: List<String> = emptyList(),
    val source: String,
    val contextWindow: Long? = null,
    val maxOutputTokens: Long? = null,
    val requestOutputTokens: Long? = null,
    val requestOutputSource: String = "",
    val imageInput: Boolean? = null,
    val toolCalls: Boolean? = null,
    val reasoning: Boolean? = null,
    val reasoningEfforts: List<String> = emptyList(),
    val price: PriceData? = null,
    val prices: List<PriceData> = emptyList(),
    val note: String = "",
) {
    fun toCoreModel(service: ServiceData): ModelServiceEntry = ModelServiceEntry(
        id = id,
        facts = ModelFacts(contextWindow, maxOutputTokens, imageInput, toolCalls, reasoning, reasoningEfforts, requestOutputTokens),
        price = price?.let(service::price),
        aliases = aliases.toSet(),
        prices = prices.map(service::price),
    )
}

@Serializable
internal class PriceData(
    val input: Double,
    val output: Double,
    val cachedInput: Double? = null,
    val cacheWrite: Double? = null,
    val tier: String = "",
    val region: String = "",
    val effectiveFrom: String? = null,
    val source: String = "",
)

private val CATALOG_JSON = Json { ignoreUnknownKeys = false }
