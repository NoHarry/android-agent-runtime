package cc.noharry.agent.appserver.model
import android.content.Context
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.normalizeProviderModels
import cc.noharry.agent.appserver.runtime.AppHost
import java.security.MessageDigest
import org.json.JSONArray

/** A preset's default model and service catalog alone do not indicate a saved selection. */
internal data class ProviderModelCatalog(val models: List<String>, val curated: Boolean = false)

internal fun loadProviderModels(context: Context, profile: ProviderEditState): List<String> =
    providerModelCatalog(context, profile).models

internal fun providerModelCatalog(context: Context, profile: ProviderEditState): ProviderModelCatalog {
    // The on-device profile offers the models the app can download, each picked like any other model.
    if (AppHost.models.owns(profile.profileId)) return ProviderModelCatalog(AppHost.models.models(profile.profileId))
    val raw = context.getSharedPreferences(PROVIDER_MODELS_PREFS, Context.MODE_PRIVATE)
        .getString(providerModelsKey(profile), null)
        ?: return ProviderModelCatalog(serviceAt(profile.baseUrl)?.second?.models.orEmpty().map { it.id })
    val saved = runCatching {
        val array = JSONArray(raw)
        normalizeProviderModels((0 until array.length()).map { array.getString(it) })
    }.getOrDefault(emptyList())
    return ProviderModelCatalog(saved, curated = saved.isNotEmpty())
}

internal fun saveProviderModelList(context: Context, profile: ProviderEditState, models: List<String>) {
    context.getSharedPreferences(PROVIDER_MODELS_PREFS, Context.MODE_PRIVATE).edit()
        .putString(providerModelsKey(profile), JSONArray(normalizeProviderModels(models)).toString()).apply()
}

/** A list saved for a different connection must never change this profile's current model. */
internal fun ProviderConfig.saveCuratedModels(context: Context, editor: ProviderEditState, models: List<String>): ProviderConfig {
    val kept = normalizeProviderModels(models)
    saveProviderModelList(context, editor, kept)
    val id = editor.profileId.matchProfileId(profiles)
    val profile = profiles.firstOrNull { it.id == id } ?: return this
    if (AppHost.models.owns(profile.id) || profile.model.isBlank() || profile.model in kept) return this
    if (providerModelsKey(editor) != providerModelsKey(profileEditor(profile))) return this
    return ProviderConfig.saveProfileModel(context, profile, kept.firstOrNull().orEmpty(), select = false)
}

internal fun deleteProviderModels(context: Context, profileId: String) {
    val prefs = context.getSharedPreferences(PROVIDER_MODELS_PREFS, Context.MODE_PRIVATE)
    val prefix = "${profileId.preferenceKey()}:"
    prefs.edit().apply { prefs.all.keys.filter { it.startsWith(prefix) }.forEach { remove(it) } }.apply()
}

private fun providerModelsKey(profile: ProviderEditState): String {
    val connection = listOf(profile.provider.wireName, profile.endpoint.wireName, profile.baseUrl.trim()).joinToString("\u0000")
    val digest = MessageDigest.getInstance("SHA-256").digest(connection.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    return "${profile.profileId.preferenceKey()}:$digest"
}

private const val PROVIDER_MODELS_PREFS = "app_server_provider_models"
