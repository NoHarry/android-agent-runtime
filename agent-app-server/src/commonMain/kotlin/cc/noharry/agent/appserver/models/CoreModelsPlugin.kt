package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.core.OfficialProviderEndpoint
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.model.DefaultWireModelClientFactory
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.models.ModelProviderCatalog

/**
 * Pure-KMP canonical models plugin bridging `:agent-models` ([DefaultWireModelClientFactory] and
 * [ModelProviderCatalog]) into [cc.noharry.agent.appserver.core.AppServer].
 */
@ExperimentalAppServerApi
object CoreModelsPlugin : AppServerPlugin {
    override val pluginId: String = "models"

    /** Default multi-wire model client factory backed by `:agent-models`. */
    fun clientFactory(): WireModelClientFactory = DefaultWireModelClientFactory()

    /** Authoritative official `(providerId, baseUrl, wire)` endpoints from `:agent-models`' embedded catalog. */
    fun officialEndpoints(): List<OfficialProviderEndpoint> =
        ModelProviderCatalog.builtIn.flatMap { spec ->
            spec.endpoints.map { ep -> OfficialProviderEndpoint(spec.id, ep.baseUrl, ep.api) }
        }

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addFeatureFlag("models")
    }
}
