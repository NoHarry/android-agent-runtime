package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.protocol.CalendarDate
import cc.noharry.agent.appserver.protocol.ModelFacts
import cc.noharry.agent.appserver.protocol.ModelPrice
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceEndpointView
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.spi.reliability.RuntimeErrorCode

/**
 * Multiplatform model service metadata read from `services.json` (connection defaults, known models with facts and
 * regional/scheduled prices, failure rules, retry hints, and service capabilities).
 */
@AppServerPluginApi
class ModelServiceDescriptor(
    val id: String,
    val label: String,
    val endpoints: List<ModelServiceEndpoint>,
    val hosts: Set<String> = emptySet(),
    val keyHint: String = "",
    val models: List<ModelServiceEntry> = emptyList(),
    val modelsUrl: String? = null,
    val listsModels: Boolean = true,
    val listedIdPrefix: String = "",
    val usageFields: ModelUsageFields? = null,
    val errors: List<ModelErrorRule> = emptyList(),
    val retry: ModelRetryPolicy? = null,
    val balance: Boolean = false,
    val relayCheck: Boolean = false,
    val source: String = "",
    val asOf: String = "",
    val defaultModel: String? = null,
    val hostRegions: Map<String, String> = emptyMap(),
    val keyPages: Map<String, String> = emptyMap(),
) {
    init {
        require(id.isNotBlank() && label.isNotBlank()) { "A model service needs an id and a label." }
        require(endpoints.isNotEmpty()) { "Model service $id names no endpoint." }
        require(defaultModel == null || models.any { it.id == defaultModel }) {
            "Model service $id's default model $defaultModel is not among its models."
        }
    }

    /** Every host a profile on this service may use: its endpoints' hosts plus [hosts]. */
    val allHosts: Set<String> = hosts.map { it.lowercase() }.toSet() + endpoints.mapNotNull { it.baseUrl.modelUrlHost() }

    /** Region of its default (first) endpoint; blank when the service has one global region. */
    val defaultRegion: String get() = endpoints.first().region

    /** Whether [baseUrl] belongs to this service's hosts (exact match or leading-dot suffix match). */
    fun serves(baseUrl: String): Boolean = baseUrl.modelUrlHost()?.let { host ->
        host in allHosts || allHosts.any { it.startsWith('.') && host.endsWith(it) }
    } == true

    /** Region for [baseUrl] from its matching endpoint or [hostRegions]; null when unknown or not served here. */
    fun regionOf(baseUrl: String): String? {
        val host = baseUrl.modelUrlHost() ?: return null
        endpoints.firstOrNull { it.baseUrl.modelUrlHost() == host }?.let { return it.region }
        return hostRegions.entries.firstOrNull { (named, _) ->
            val lower = named.lowercase()
            host == lower || (lower.startsWith('.') && host.endsWith(lower))
        }?.value
    }

    /** Entry in [models] matching [id] (exact id first, then case-insensitive id or alias). */
    fun model(id: String): ModelServiceEntry? =
        models.firstOrNull { it.id == id } ?: models.firstOrNull { it.isNamed(id) }

    /** Endpoint matching [endpoint] if present, otherwise [defaultEndpointFor] [provider]. */
    fun endpointFor(provider: ModelProvider, endpoint: ProviderEndpoint? = null): ModelServiceEndpoint? =
        endpoints.firstOrNull { it.endpoint == endpoint } ?: defaultEndpointFor(provider)

    /** First endpoint speaking [provider]'s wire protocol, or null if unsupported. */
    fun defaultEndpointFor(provider: ModelProvider): ModelServiceEndpoint? =
        endpoints.firstOrNull { it.endpoint.provider == provider }

    /** Key creation page for [region], falling back to the service-wide key page (`""`). */
    fun keyPageFor(region: String): String? = keyPages[region] ?: keyPages[""]

    /** Protocol view of this service for `services/list`. */
    fun view(): ServiceView = ServiceView(
        id = id,
        label = label,
        endpoints = endpoints.map { ServiceEndpointView(it.endpoint, it.baseUrl, it.region) },
        keyHint = keyHint,
        models = models.map { it.id },
        balance = balance,
        relayCheck = relayCheck,
        defaultModel = defaultModel.orEmpty(),
        listsModels = listsModels,
        keyPages = keyPages,
    )

    override fun toString(): String = "ModelServiceDescriptor($id)"
}

/** One way a model service is reached: wire [endpoint], [baseUrl], and optional [region]. */
@AppServerPluginApi
data class ModelServiceEndpoint(
    val endpoint: ProviderEndpoint,
    val baseUrl: String,
    val region: String = "",
)

/** One documented model offered by a service, with [facts], [aliases], and regional/scheduled prices. */
@AppServerPluginApi
class ModelServiceEntry(
    val id: String,
    val facts: ModelFacts = ModelFacts(),
    val price: ModelPrice? = null,
    val aliases: Set<String> = emptySet(),
    val prices: List<ModelPrice> = emptyList(),
) {
    init {
        (listOfNotNull(price) + prices).forEach { entry ->
            require(entry.effectiveFrom == null || CalendarDate.parseIso(entry.effectiveFrom!!) != null) {
                "$id: a price's effectiveFrom is not a date."
            }
        }
    }

    /** Whether [id] matches this model's id or any alias (case-insensitive). */
    fun isNamed(id: String): Boolean =
        this.id.equals(id, ignoreCase = true) || aliases.any { it.equals(id, ignoreCase = true) }

    /** Applicable price in [region] on [day], taking the latest effective entry whose date has arrived. */
    fun priceIn(region: String?, day: CalendarDate): ModelPrice? = (listOfNotNull(price) + prices)
        .filter { it.region.isNullOrEmpty() || it.region == region }
        .filter { entry -> entry.effectiveFrom?.let { CalendarDate.parseIso(it)?.let { d -> d <= day } ?: false } ?: true }
        .maxWithOrNull(compareBy({ it.effectiveFrom.orEmpty() }, { !it.region.isNullOrEmpty() }))
}

/** Non-standard cached-input usage field names reported by a service. */
@AppServerPluginApi
data class ModelUsageFields(val cacheHit: String, val cacheMiss: String? = null)

/** Retry policy documented for a service. */
@AppServerPluginApi
data class ModelRetryPolicy(val attempts: Int, val initialBackoffMillis: Long, val maxBackoffMillis: Long) {
    init {
        require(attempts >= 1 && initialBackoffMillis >= 0L && maxBackoffMillis >= initialBackoffMillis) {
            "A retry policy needs one attempt or more."
        }
    }
}

/** Stable classification of a failed model call. */
@AppServerPluginApi
enum class ModelServiceFailureKind(val code: RuntimeErrorCode, val recoverable: Boolean) {
    AUTH(RuntimeErrorCode.PROVIDER_AUTH_FAILED, recoverable = false),
    QUOTA(RuntimeErrorCode.PROVIDER_QUOTA_EXCEEDED, recoverable = false),
    RATE_LIMIT(RuntimeErrorCode.PROVIDER_RATE_LIMITED, recoverable = true),
    CONTEXT_WINDOW(RuntimeErrorCode.PROVIDER_CONTEXT_WINDOW_EXCEEDED, recoverable = false),
    SERVER(RuntimeErrorCode.PROVIDER_SERVER_ERROR, recoverable = true),
    TIMEOUT(RuntimeErrorCode.PROVIDER_TIMEOUT, recoverable = true),
}

/** Observed failure details from a model call. */
@AppServerPluginApi
data class ModelServiceFailure(
    val status: Int?,
    val body: String,
    val code: RuntimeErrorCode,
    val timedOut: Boolean = false,
)

/** Matches a failed model call by HTTP [status] and/or case-insensitive regex [pattern] in the response body. */
@AppServerPluginApi
class ModelErrorRule(
    val kind: ModelServiceFailureKind,
    val status: Int? = null,
    val pattern: String? = null,
) {
    private val regex = pattern?.let { Regex(it, RegexOption.IGNORE_CASE) }

    init {
        require(status != null || !pattern.isNullOrBlank()) {
            "An error rule needs a status or a pattern to match."
        }
    }

    fun matches(failure: ModelServiceFailure): Boolean =
        (status == null || status == failure.status) && (regex == null || regex.containsMatchIn(failure.body))
}
