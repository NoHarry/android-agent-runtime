package cc.noharry.agent.appserver.model
import android.content.Context
import cc.noharry.agent.appserver.protocol.normalizeProviderModels

/** A complete local snapshot, replaced before the session publishes a configuration change. */
internal class ModelOptionsController {
    private var optionsByProfile = emptyMap<String, ProviderModelCatalog>()

    fun hasSavedModels(profile: ProviderProfile): Boolean = optionsByProfile[profile.id]?.curated == true

    fun options(profile: ProviderProfile, selectedModel: String): List<String> {
        val models = optionsByProfile[profile.id]?.models.orEmpty()
        if (selectedModel.isBlank() || models.firstOrNull() == selectedModel) return models
        return normalizeProviderModels(listOf(selectedModel) + models)
    }

    fun refresh(context: Context, config: ProviderConfig) {
        optionsByProfile = config.profiles.associate { profile ->
            val catalog = providerModelCatalog(context, config.profileEditor(profile))
            profile.id to catalog.copy(models = normalizeProviderModels(listOf(profile.model) + catalog.models))
        }
    }
}
