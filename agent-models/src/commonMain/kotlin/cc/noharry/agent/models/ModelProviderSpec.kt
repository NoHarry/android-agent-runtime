package cc.noharry.agent.models

/** Wire authentication scheme expected by a provider endpoint. */
enum class ProviderAuthScheme {
    BEARER,
    ANTHROPIC_API_KEY,
    GOOGLE_API_KEY,
    AZURE_API_KEY,
    AWS_BEDROCK,
    GOOGLE_VERTEX,
    OPENAI_CODEX_OAUTH,
    GITHUB_COPILOT,
    OPTIONAL_BEARER,
}

/** One reachable wire endpoint for a [ModelProviderSpec]. */
data class ProviderEndpointSpec(
    val api: String,
    val baseUrl: String,
    val region: String = "",
    val headers: Map<String, String> = emptyMap(),
) {
    override fun toString(): String = "ProviderEndpointSpec(api=$api, region=$region, headers=<redacted>)"
}

/**
 * Multiplatform provider metadata describing wire APIs, official default endpoints,
 * host-scoped credential boundaries, and environment variable conventions.
 */
data class ModelProviderSpec(
    val id: String,
    val displayName: String,
    val defaultApi: String,
    val endpoints: List<ProviderEndpointSpec>,
    val authScheme: ProviderAuthScheme = ProviderAuthScheme.BEARER,
    val envVars: List<String> = emptyList(),
    val aliases: Set<String> = emptySet(),
    val allowedHosts: Set<String> = emptySet(),
    val defaultHeaders: Map<String, String> = emptyMap(),
    val requiresApiKey: Boolean = true,
) {
    init {
        require(id.isNotBlank() && displayName.isNotBlank()) { "Provider requires non-blank id and displayName." }
        require(defaultApi.isNotBlank()) { "Provider $id requires non-blank defaultApi." }
    }

    override fun toString(): String =
        "ModelProviderSpec(id=$id, defaultApi=$defaultApi, defaultHeaders=<redacted>)"

    val supportedApis: Set<String>
        get() = (endpoints.map { it.api } + defaultApi).toSet()

    val effectiveAllowedHosts: Set<String>
        get() = allowedHosts.map { it.lowercase() }.toSet() +
            endpoints.mapNotNull { extractValidatedHttpHost(it.baseUrl) }.toSet()

    fun matchesName(name: String): Boolean {
        val needle = name.trim().lowercase()
        return id.equals(needle, ignoreCase = true) || aliases.any { it.equals(needle, ignoreCase = true) }
    }

    fun endpointFor(api: String? = null, region: String? = null): ProviderEndpointSpec? {
        val targetApi = api?.let(ModelApi::normalize)
        val byRegion = if (!region.isNullOrBlank()) {
            endpoints.filter { it.region.equals(region, ignoreCase = true) }
        } else {
            emptyList()
        }
        if (targetApi != null) {
            return byRegion.firstOrNull { it.api == targetApi }
                ?: endpoints.firstOrNull { it.api == targetApi }
        }
        return byRegion.firstOrNull()
            ?: endpoints.firstOrNull { it.api == defaultApi }
            ?: endpoints.firstOrNull()
    }

    /** Whether this HTTPS origin may receive the provider's implicit credentials. */
    fun ownsUrl(url: String): Boolean {
        val origin = httpOrigin(url) ?: return false
        if (!origin.isDefaultHttps) return false
        val host = origin.host
        if (id == "amazon-bedrock" && BEDROCK_HOST.matches(host)) return true
        if (id == "google-vertex" && VERTEX_HOST.matches(host)) return true
        return effectiveAllowedHosts.any { allowed ->
            host == allowed || (allowed.startsWith('.') && host.endsWith(allowed) && isDnsLabel(host.removeSuffix(allowed)))
        }
    }
}

private val BEDROCK_HOST = Regex("""bedrock-runtime\.[a-z][a-z](-[a-z]+)+-[0-9]+\.amazonaws\.com""")
private val VERTEX_HOST = Regex("""[a-z][a-z0-9-]*-aiplatform\.googleapis\.com""")
