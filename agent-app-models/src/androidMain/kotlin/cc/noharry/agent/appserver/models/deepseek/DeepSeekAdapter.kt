package cc.noharry.agent.appserver.models.deepseek

import android.content.Context
import cc.noharry.agent.appserver.model.ConnectionKey
import cc.noharry.agent.appserver.model.ModelService
import cc.noharry.agent.appserver.model.ProviderAdapter
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.model.ProviderProfile
import cc.noharry.agent.appserver.model.WebLookup
import cc.noharry.agent.appserver.models.ModelServiceEntry
import cc.noharry.agent.appserver.models.ServiceCatalog
import cc.noharry.agent.appserver.protocol.BalanceView
import cc.noharry.agent.appserver.protocol.CalendarDate
import cc.noharry.agent.appserver.protocol.ModelPrice
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceCheckView
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * DeepSeek ([ProviderAdapter]): its service as the data file has it, and beyond chat its Search and Fetch APIs (on its
 * own host, or behind a relay a check found them behind), its system updates and `tool_addition` in a run's history on
 * its Anthropic-compatible endpoint (or a relay that passes them on), its balance, the check of a relay
 * ([DeepSeekProbes]), one key for every profile on its host, and its own pricing of models it does not list.
 */
@cc.noharry.agent.appserver.AppServerPluginApi
object DeepSeekAdapter : ProviderAdapter {
    /** DeepSeek's id among the services. */
    const val SERVICE_ID: String = CoreDeepSeekAdapter.SERVICE_ID

    override val services: List<ModelService> by lazy { listOf(ServiceCatalog.service(SERVICE_ID)) }

    override fun price(service: ModelService, model: String, region: String?, day: LocalDate): ModelPrice? {
        val entries = service.models.map { ModelServiceEntry(it.id, it.facts, it.price, it.aliases, it.prices) }
        return CoreDeepSeekAdapter.priceDeepSeekModel(entries, model, region, CalendarDate(day.year, day.monthValue, day.dayOfMonth))
    }

    override fun lookup(context: Context, config: ProviderConfig, profile: ProviderProfile): WebLookup? =
        config.deepSeekToolsOf(context, profile)

    // Only where the APIs are: a relay's client waits for the trust store, which start-up loads off the main thread.
    override fun hasLookup(context: Context, config: ProviderConfig, profile: ProviderProfile): Boolean =
        config.deepSeekToolsUrl(context, profile) != null

    override fun nativeUpdates(context: Context, config: ProviderConfig, profile: ProviderProfile): Boolean =
        profile.usesDeepSeekNativeUpdates() || profile.endpoint == ProviderEndpoint.MESSAGES &&
            DeepSeekProbes.current(context, profile, config.effectiveApiKey(profile))?.passthrough?.passed == true

    override suspend fun balance(context: Context, service: ModelService, apiKey: ConnectionKey, relayUrl: String?): BalanceView {
        val balance = if (relayUrl == null) {
            fetchDeepSeekBalance(apiKey.sendTo(DEEPSEEK_BALANCE_URL))
        } else {
            fetchDeepSeekBalance(apiKey.sendTo(relayUrl), withContext(Dispatchers.IO) { deepSeekRelayClient(context) }, relayUrl)
        }
        return balance.getOrThrow().view()
    }

    override fun checked(context: Context, service: ModelService, profile: ProviderProfile, apiKey: ConnectionKey): ServiceCheckView =
        DeepSeekProbes.saved(context, profile.id).view(profile, apiKey)

    override suspend fun check(context: Context, service: ModelService, profile: ProviderProfile, apiKey: ConnectionKey): ServiceCheckView =
        DeepSeekProbes.check(context, profile, apiKey).view(profile, apiKey)

    override fun shareKeys(profiles: List<ProviderProfile>): List<ProviderProfile> = profiles.withSharedDeepSeekApiKeys()
}

/** DeepSeek's own Anthropic-compatible endpoint: system updates and `tool_addition` in history, `defer_loading` declarations. */
internal fun ProviderProfile.usesDeepSeekNativeUpdates(): Boolean = endpoint == ProviderEndpoint.MESSAGES && isDeepSeek()

/**
 * DeepSeek's endpoints (OpenAI-compatible and Anthropic-compatible) take one key: a profile on its host with no key of
 * its own takes the key of the first profile there that has one.
 */
internal fun List<ProviderProfile>.withSharedDeepSeekApiKeys(): List<ProviderProfile> {
    val key = firstOrNull { it.isDeepSeek() && it.apiKey.isNotBlank() }?.apiKey ?: return this
    return map { profile -> if (profile.isDeepSeek() && profile.apiKey.isBlank()) profile.copy(apiKey = key) else profile }
}

/**
 * [this] check (null: none made) as the screens see it for [profile] with [apiKey] as now filled in: its parts only when
 * it was made for that endpoint, address, model and key.
 */
internal fun DeepSeekProbe?.view(profile: ProviderProfile, apiKey: ConnectionKey): ServiceCheckView =
    deepSeekProbeView(this, deepSeekProbeFingerprint(profile.endpoint, profile.baseUrl, apiKey, profile.model), !apiKey.isBlank)
