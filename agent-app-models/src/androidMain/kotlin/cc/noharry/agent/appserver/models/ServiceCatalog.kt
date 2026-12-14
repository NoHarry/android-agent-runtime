package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.model.ErrorRule
import cc.noharry.agent.appserver.model.ModelFailureKind
import cc.noharry.agent.appserver.model.ModelService
import cc.noharry.agent.appserver.model.RetryPolicy
import cc.noharry.agent.appserver.model.ServiceEndpoint
import cc.noharry.agent.appserver.model.ServiceModel
import cc.noharry.agent.appserver.model.UsageFields
import cc.noharry.agent.appserver.protocol.ModelFacts
import cc.noharry.agent.appserver.protocol.ProviderEndpoint

/**
 * Android bridge over the canonical `services.json` resource and shared [CatalogData] schema from `commonMain`.
 * Preserves Java classpath resource verification (detecting packaging/R8 stripping) and maps into Android
 * `agent-app-server`'s [ModelService] contract.
 */
internal object ServiceCatalog {
    /** Every service, in the file's order. */
    val services: List<ModelService> by lazy { read(load()) }

    /** The service [id]; it must be in the file. */
    fun service(id: String): ModelService =
        services.firstOrNull { it.id == id } ?: error("No model service $id in $RESOURCE.")

    /**
     * The file as data, from [loader]. A file missing from the app (left out when it was packaged or shrunk) is an
     * [IllegalStateException] that says so: the models plugin does not start, and `plugins/list` shows why.
     */
    fun load(loader: ClassLoader? = ServiceCatalog::class.java.classLoader): CatalogData {
        val text = checkNotNull(loader?.getResourceAsStream(RESOURCE)) {
            "agent-app-models: its data file $RESOURCE is not in the app (left out when packaging or shrinking it); the models plugin cannot start."
        }.use { it.readBytes().toString(Charsets.UTF_8) }
        return decodeCatalogData(text)
    }

    fun read(data: CatalogData): List<ModelService> = data.services.map { it.toAndroidModelService() }

    /** Where the file is, from the class path's root (a path R8 does not move). */
    const val RESOURCE: String = CoreServiceCatalog.RESOURCE
}

private fun ServiceData.toAndroidModelService(): ModelService = ModelService(
    id = id,
    label = label,
    endpoints = endpoints.map { ServiceEndpoint(ProviderEndpoint.entries.single { e -> e.wireName == it.endpoint }, it.baseUrl, it.region) },
    hosts = hosts.toSet(),
    keyHint = keyHint,
    keyPages = keyPages,
    models = models.map { it.toAndroidServiceModel(this) },
    modelsUrl = modelsUrl,
    listsModels = listsModels,
    listedIdPrefix = listedIdPrefix,
    usageFields = usageFields?.let { UsageFields(it.cacheHit, it.cacheMiss) },
    errors = errors.map { ErrorRule(ModelFailureKind.valueOf(it.kind), it.status, it.pattern) },
    retry = retry?.let { RetryPolicy(it.attempts, it.initialBackoffMillis, it.maxBackoffMillis) },
    balance = balance,
    relayCheck = relayCheck,
    source = source,
    asOf = asOf,
    defaultModel = defaultModel,
    hostRegions = hostRegions,
)

private fun ModelData.toAndroidServiceModel(service: ServiceData): ServiceModel = ServiceModel(
    id = id,
    facts = ModelFacts(contextWindow, maxOutputTokens, imageInput, toolCalls, reasoning, reasoningEfforts, requestOutputTokens),
    price = price?.let(service::price),
    aliases = aliases.toSet(),
    prices = prices.map(service::price),
)
