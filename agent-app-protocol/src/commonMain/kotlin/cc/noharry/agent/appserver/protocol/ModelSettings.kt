package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import kotlinx.serialization.Serializable

/** A context window as typed: `128000`, `128K` or `1M`; null when it is not a positive whole number of tokens. */
fun parseContextWindow(text: String): Long? {
    val value = text.trim().uppercase()
    val zeros = when (value.lastOrNull()) {
        'K' -> 3
        'M' -> 6
        else -> 0
    }
    val raw = if (zeros == 0) value else value.dropLast(1)
    val normalized = if (raw.startsWith('+')) raw.substring(1) else raw
    if (normalized.isEmpty() || normalized.startsWith('-')) return null
    val dot = normalized.indexOf('.')
    val wholePart = if (dot >= 0) normalized.substring(0, dot) else normalized
    val fracPart = if (dot >= 0) normalized.substring(dot + 1) else ""
    if ('.' in fracPart || (wholePart.isEmpty() && fracPart.isEmpty())) return null
    if (!wholePart.all { it in '0'..'9' } || !fracPart.all { it in '0'..'9' }) return null
    val trimmedFrac = fracPart.trimEnd('0')
    if (trimmedFrac.length > zeros) return null
    val scaled = (wholePart + trimmedFrac + "0".repeat(zeros - trimmedFrac.length)).trimStart('0')
    return scaled.takeIf { it.isNotEmpty() }?.toLongOrNull()?.takeIf { it > 0L }
}

/** Model IDs trimmed, blanks dropped, each once, in their order. */
fun normalizeProviderModels(models: List<String>): List<String> =
    models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

/**
 * One model of a profile: the context window set for it (null: its default), the default, whether it takes images, the
 * output tokens its requests ask for set for it ([outputOverride], null: [ModelFacts.requestOutputTokens], else the wire
 * client's default), and what is known of it ([facts]: its service's, with the host's own over them; read only, not
 * saved; its reasoning efforts are those the runtime's variant menu can send).
 */
@Serializable
data class ModelSettingsView(
    val model: String,
    val windowOverride: Long? = null,
    val defaultWindow: Long = 0,
    val imageInput: Boolean = true,
    val facts: ModelFacts = ModelFacts(),
    val outputOverride: Long? = null,
)

/** The profile (as [ProviderEditState] names it) and the models whose settings are asked for. */
@Serializable
data class ModelSettingsParams(val profile: ProviderEditState, val models: List<String>)

@Serializable
data class ModelSettingsResult(val models: List<ModelSettingsView>)

/**
 * Each model's window ([ModelSettingsView.windowOverride], null for the default), image input and output tokens
 * ([ModelSettingsView.outputOverride], null for the default), saved for [profile].
 */
@Serializable
data class ModelSettingsSaveParams(val profile: ProviderEditState, val models: List<ModelSettingsView>)

/**
 * Web search and the fetch fallback for the active profile: whether it searches through a service's search API, whether it
 * has a search of its own, whether pages refused by the device go through a service's fetch API, and whether any
 * profile has a key for those ([lookupKey]).
 */
@Serializable
data class WebLookupView(
    val profileId: String = "",
    val profileLabel: String = "",
    val searchApi: Boolean = false,
    val ownSearch: Boolean = true,
    val fetchFallback: Boolean = true,
    val lookupKey: Boolean = false,
)

/** Model and service settings beyond the profile itself. */
object ModelSettingsRequests {
    val MODELS_READ = RequestMethod("modelSettings/read", ModelSettingsParams.serializer(), ModelSettingsResult.serializer())
    val MODELS_SAVE = RequestMethod("modelSettings/save", ModelSettingsSaveParams.serializer(), Empty.serializer())
    val LOOKUP_READ = RequestMethod("webLookup/read", Empty.serializer(), WebLookupView.serializer())
    val LOOKUP_SET_SEARCH_API = RequestMethod("webLookup/setSearchApi", FlagParams.serializer(), WebLookupView.serializer())
    val LOOKUP_SET_FETCH_FALLBACK = RequestMethod("webLookup/setFetchFallback", FlagParams.serializer(), WebLookupView.serializer())
}
