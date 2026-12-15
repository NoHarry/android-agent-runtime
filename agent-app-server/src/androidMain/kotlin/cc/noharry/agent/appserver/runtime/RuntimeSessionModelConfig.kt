package cc.noharry.agent.appserver.runtime
import android.content.Context
import cc.noharry.agent.appserver.FoundException
import cc.noharry.agent.appserver.model.ConnectionKey
import cc.noharry.agent.appserver.model.DEFAULT_LOCAL_API_KEY
import cc.noharry.agent.appserver.model.ModelOptionsController
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.model.ProviderProfile
import cc.noharry.agent.appserver.model.connectionKey
import cc.noharry.agent.appserver.model.isLocalBaseUrl
import cc.noharry.agent.appserver.model.sameOrigin
import cc.noharry.agent.appserver.model.urlHost
import cc.noharry.agent.appserver.protocol.DEFAULT_DEBUG_VARIANT_ID
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.model.ModelVariantRegistry

internal fun saveSelectedModel(
    context: Context,
    profile: ProviderProfile,
    config: ProviderConfig,
    model: String,
): ProviderConfig? {
    val selectedModel = model.trim()
    if (selectedModel.isEmpty()) return null
    if (profile.model == selectedModel) {
        if (profile.id == config.activeProfileId) return null
        return ProviderConfig.saveSelectedProfile(context, profile.id)
    }
    return ProviderConfig.saveProfileModel(context, profile, selectedModel, select = true)
}

internal fun saveSelectedVariant(
    context: Context,
    profile: ProviderProfile,
    config: ProviderConfig,
    variant: String,
): ProviderConfig? {
    val selectedVariant = variant.trim().takeUnless { it.equals(DEFAULT_DEBUG_VARIANT_ID, ignoreCase = true) }.orEmpty()
    val editor = config.editState(profile)
    if (editor.variant == selectedVariant) return null
    ProviderConfig.saveVariantOverride(context, profile.withModel(editor.model), selectedVariant)
    return ProviderConfig.load(context)
}

/**
 * Refuses moving [profile]'s saved API key to a different origin or provider type when [apiKey] is blank.
 * Same-origin edits keep the saved key; changing origin (scheme, host, effective port) or [provider]
 * without retyping the key returns [FindingCode.MODEL_KEY_TYPE_AGAIN].
 */
internal fun savedKeyMoveFinding(
    profile: ProviderProfile,
    apiKey: String?,
    baseUrl: String?,
    provider: ModelProvider? = null,
): Finding? {
    if (!apiKey.isNullOrBlank()) return null
    if (profile.apiKey.isBlank()) return null
    val destination = (baseUrl ?: profile.baseUrl).trim()
    val providerChanged = provider != null && provider != profile.provider
    if (!providerChanged && profile.baseUrl.isBlank() && destination.isBlank()) return null
    if (!providerChanged && profile.baseUrl.isNotBlank() && sameOrigin(profile.baseUrl, destination)) return null
    return finding(FindingCode.MODEL_KEY_TYPE_AGAIN, destination.urlHost() ?: destination)
}

internal fun saveProviderOverrideChoice(
    context: Context,
    profile: ProviderProfile,
    config: ProviderConfig?,
    apiKey: String? = null,
    model: String? = null,
    baseUrl: String? = null,
    endpoint: ProviderEndpoint? = null,
    selectedProvider: ModelProvider? = null,
): ProviderConfig {
    val editor = config?.editState(profile) ?: ProviderEditState()
    val targetProvider = selectedProvider ?: profile.provider
    val targetEndpoint = (endpoint ?: editor.endpoint).takeIf { it.provider == targetProvider }
        ?: ProviderEndpoint.defaultFor(targetProvider)
    val targetBaseUrl = baseUrl ?: editor.baseUrl
    savedKeyMoveFinding(profile, apiKey, targetBaseUrl)?.let { throw FoundException(it) }
    ProviderConfig.saveProfileOverride(
        context,
        profile.copy(provider = targetProvider),
        apiKey = apiKey?.takeIf { it.isNotBlank() } ?: profile.apiKey,
        model = model ?: editor.model,
        baseUrl = targetBaseUrl,
        endpoint = targetEndpoint,
    )
    return ProviderConfig.load(context)
}

internal fun appConfigEditor(
    profile: ProviderProfile?,
    config: ProviderConfig?,
    modelOptions: ModelOptionsController,
): ProviderEditState {
    if (config == null) return ProviderEditState()
    val editor = config.editState(profile ?: config.activeProfile, modelOptions)
    val variants = ModelVariantRegistry.variants(editor.provider.wireName, editor.model).map { it.id }
    return editor.copy(
        variant = editor.variant.takeIf { it in variants }.orEmpty(),
        variantOptions = variants,
        defaultVariant = ModelVariantRegistry.defaultVariant(editor.provider.wireName, editor.model),
    )
}

/**
 * The key a model list is fetched with: [typed], else the one saved for [profileId] (which goes only where it may,
 * [cc.noharry.agent.appserver.model.ConnectionKey]), else a local server's stand-in.
 */
internal fun catalogKey(context: Context, config: ProviderConfig?, profileId: String, typed: String, baseUrl: String): ConnectionKey =
    config?.connectionKey(context, profileId, typed, baseUrl)
        ?: ConnectionKey.typed(typed.ifBlank { DEFAULT_LOCAL_API_KEY.takeIf { baseUrl.isLocalBaseUrl() }.orEmpty() })
