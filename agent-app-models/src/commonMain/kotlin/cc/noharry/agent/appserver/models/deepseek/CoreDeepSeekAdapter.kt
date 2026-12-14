package cc.noharry.agent.appserver.models.deepseek

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.models.CoreModelServiceAdapter
import cc.noharry.agent.appserver.models.CoreServiceCatalog
import cc.noharry.agent.appserver.models.ModelConnectionConfig
import cc.noharry.agent.appserver.models.ModelServiceDescriptor
import cc.noharry.agent.appserver.models.ModelServiceEntry
import cc.noharry.agent.appserver.models.defaultModelsHttpTransport
import cc.noharry.agent.appserver.protocol.BalanceView
import cc.noharry.agent.appserver.protocol.CalendarDate
import cc.noharry.agent.appserver.protocol.ModelPrice
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceCheckView
import cc.noharry.agent.transport.HttpTransport

/**
 * Multiplatform DeepSeek adapter for JVM, Android, and iOS: catalog data plus DeepSeek's fallback pricing for unlisted
 * models, shared official-host API key handling, native Messages update detection, balance query, relay probe, and
 * Search/Fetch tools client.
 */
@AppServerPluginApi
object CoreDeepSeekAdapter : CoreModelServiceAdapter {
    /** DeepSeek's id in `services.json`. */
    const val SERVICE_ID: String = "deepseek"

    override val services: List<ModelServiceDescriptor> by lazy { listOf(CoreServiceCatalog.service(SERVICE_ID)) }

    override fun price(
        service: ModelServiceDescriptor,
        model: String,
        region: String?,
        day: CalendarDate,
    ): ModelPrice? = priceDeepSeekModel(service.models, model, region, day)

    override fun shareKeys(profiles: List<ModelConnectionConfig>): List<ModelConnectionConfig> {
        val key = profiles.firstOrNull { it.baseUrl.isDeepSeekUrl() && it.apiKey.isNotBlank() }?.apiKey ?: return profiles
        return profiles.map { profile ->
            if (profile.baseUrl.isDeepSeekUrl() && profile.apiKey.isBlank()) profile.copy(apiKey = key) else profile
        }
    }

    override fun supportsNativeUpdates(endpoint: ProviderEndpoint, baseUrl: String): Boolean =
        endpoint == ProviderEndpoint.MESSAGES && baseUrl.isDeepSeekUrl()

    override suspend fun balance(
        apiKey: String,
        relayUrl: String?,
        transport: HttpTransport,
    ): BalanceView = fetchDeepSeekBalance(
        apiKey = apiKey,
        transport = transport,
        url = relayUrl ?: DEEPSEEK_BALANCE_URL,
    ).getOrThrow().view()

    override suspend fun checkRelay(
        endpoint: ProviderEndpoint,
        baseUrl: String,
        apiKey: String,
        model: String,
        transport: HttpTransport,
    ): ServiceCheckView {
        val probe = probeDeepSeek(endpoint, baseUrl, apiKey, model, transport)
        return deepSeekProbeView(probe, deepSeekProbeFingerprint(endpoint, baseUrl, apiKey, model), apiKey.isNotBlank())
    }

    /** Creates a KMP [DeepSeekToolsClient] for DeepSeek's Search & Fetch APIs over [transport]. */
    fun toolsClient(
        apiKey: () -> String,
        baseUrl: String = DEEPSEEK_TOOLS_URL,
        transport: HttpTransport = defaultModelsHttpTransport(),
    ): DeepSeekToolsClient = DeepSeekToolsClient(apiKey = apiKey, baseUrl = baseUrl, transport = transport)

    private const val FLASH = "flash"

    /**
     * DeepSeek pricing shared by both multiplatform [CoreDeepSeekAdapter] and Android's `DeepSeekAdapter`: listed models
     * use their exact list price; unlisted `deepseek*` names (without `/`) match flash or same trailing tier by longest
     * common prefix.
     */
    internal fun priceDeepSeekModel(
        models: List<ModelServiceEntry>,
        model: String,
        region: String?,
        day: CalendarDate,
    ): ModelPrice? {
        models.firstOrNull { it.id == model || it.isNamed(model) }?.let { return it.priceIn(region, day) }
        val key = model.lowercase()
        if (!key.startsWith(SERVICE_ID) || '/' in key) return null
        val tier = if (key.split('-', '.').contains(FLASH)) FLASH else key.substringAfterLast('-')
        val best = models.filter { it.priceIn(region, day) != null && it.id.split('-').contains(tier) }
            .maxWithOrNull(compareBy({ it.id.commonPrefixWith(key).length }, { -it.id.length }))
            ?: return null
        return best.priceIn(region, day)?.copy(pricedAs = best.id)
    }
}
