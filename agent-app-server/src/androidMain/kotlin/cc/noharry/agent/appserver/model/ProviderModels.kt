package cc.noharry.agent.appserver.model

import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ProviderProfileOption

data class ProviderProfile(
    val id: String,
    val label: String,
    val provider: ModelProvider,
    val apiKey: String,
    val model: String,
    val baseUrl: String,
    val endpoint: ProviderEndpoint = ProviderEndpoint.defaultFor(provider),
    val variant: String = "",
    val streamEnabled: Boolean? = null,
    val serverSideSearch: Boolean = true,
    val searchCapability: String = "",
    /**
     * Whether [endpoint] was given (by the host's presets or the person); one that was not is its wire's default, which
     * a service's own default endpoint replaces for a profile that names a service and no base URL.
     */
    val endpointGiven: Boolean = true,
) {
    val displayLabel: String = label.ifBlank { provider.label }

    internal fun withModel(model: String): ProviderProfile =
        copy(model = model.trim().ifBlank { this.model })

    internal fun toOption(activeProfileId: String, models: List<String> = emptyList(), ready: Boolean = false): ProviderProfileOption =
        ProviderProfileOption(
            id = id,
            label = displayLabel,
            provider = provider,
            endpoint = endpoint,
            model = model,
            selected = id == activeProfileId,
            canDelete = id.isManualProfileId(),
            models = models,
            ready = ready,
        )
}

internal data class ProviderSelection(
    val defaultProfileId: String,
    val activeProfile: ProviderProfile,
)
