package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.core.OfficialProviderEndpoint
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.model.WireModelClientFactory

/**
 * Android manifest-discoverable models plugin (`agent-models/src/androidMain/AndroidManifest.xml`),
 * delegating directly to pure-KMP [CoreModelsPlugin] and `:agent-models`' embedded `services.json` catalog.
 */
@ExperimentalAppServerApi
object ModelsPlugin : AppServerPlugin {
    override val pluginId: String = CoreModelsPlugin.pluginId

    fun clientFactory(): WireModelClientFactory = CoreModelsPlugin.clientFactory()

    fun officialEndpoints(): List<OfficialProviderEndpoint> = CoreModelsPlugin.officialEndpoints()

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        CoreModelsPlugin.register(registrar, runtimeBridge)
    }
}
