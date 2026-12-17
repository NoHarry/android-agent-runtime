package cc.noharry.agent.appserver.config

import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.model.WireModelClientSpec
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.transport.HttpTransport

/** Resolved, immutable model binding captured into a per-turn `TurnEnvironment` / `TurnExecutionBinding` snapshot. */
internal data class ResolvedModelProfile(
    val configRevision: Long,
    val canonicalEndpoint: CanonicalEndpoint,
    val modelRef: ModelRef,
    val client: ModelClient,
    val headers: Map<String, String>,
    val providerConcurrency: Int = client.providerConcurrency.maxConcurrentCalls,
)

/** Optional model-list fetcher used by `config/fetchModels` without coupling to concrete HTTP/vendor modules. */
internal fun interface RemoteModelListFetcher {
    suspend fun fetchModels(endpoint: CanonicalEndpoint, apiKey: String, headers: Map<String, String>): List<String>
}

/**
 * Resolves a [ModelClient] from an immutable [ServerConfigSnapshot] strictly through `:agent-api`'s
 * [WireModelClientFactory] seam — zero `:agent-app-server -> :agent-models` coupling and zero vendor names.
 *
 * Always re-verifies `{env:...}` trust against the host-controlled [OfficialEndpointRegistry] on the exact
 * immutable [ServerConfigSnapshot] revision being resolved, and passes the explicit wire family plus resolved headers.
 */
internal class ModelProfileResolver(
    private val clientFactory: WireModelClientFactory,
    private val envLookup: (String) -> String? = { null },
    private val transport: HttpTransport? = null,
    private val streamDefault: Boolean = true,
    private val officialRegistry: OfficialEndpointRegistry = OfficialEndpointRegistry.EMPTY,
    private val providerConcurrencyLookup: ((String) -> Int?)? = null,
) {
    fun resolve(
        snapshot: ServerConfigSnapshot,
        providerOverride: String? = null,
        modelOverride: String? = null,
        stream: Boolean = streamDefault,
        maxOutputTokens: Int? = null,
        reasoningEffort: String? = null,
    ): ResolvedModelProfile {
        val unit = selectUnit(snapshot, providerOverride, modelOverride)
        val trustedOfficial = officialRegistry.isOfficial(unit.providerId, unit.canonicalEndpoint, unit.wire)
        val resolvedKey = resolveSecretValue(unit.apiKey, trustedOfficial, fieldName = "apiKey")
        val resolvedHeaders = unit.headers.mapValues { (k, v) ->
            resolveSecretValue(v, trustedOfficial, fieldName = "header '$k'")
        }
        val spec = WireModelClientSpec(
            providerWireName = unit.wire,
            apiKeyProvider = { resolvedKey },
            model = unit.model,
            baseUrl = unit.baseUrl,
            stream = stream,
            endpointWireName = unit.wire,
            transport = transport,
            maxOutputTokens = maxOutputTokens,
            headers = resolvedHeaders,
            reasoningEffort = reasoningEffort,
        )
        val client = clientFactory.create(spec)
        val concurrency = providerConcurrencyLookup?.invoke(unit.providerId)?.takeIf { it > 0 }
            ?: client.providerConcurrency.maxConcurrentCalls
        return ResolvedModelProfile(
            configRevision = snapshot.revision,
            canonicalEndpoint = unit.canonicalEndpoint,
            modelRef = ModelRef(providerId = unit.providerId, modelId = unit.model),
            client = client,
            headers = resolvedHeaders,
            providerConcurrency = concurrency,
        )
    }

    suspend fun fetchModels(
        snapshot: ServerConfigSnapshot,
        fetcher: RemoteModelListFetcher,
        providerOverride: String? = null,
        baseUrlOverride: String? = null,
    ): Pair<CanonicalEndpoint, List<String>> {
        val base = selectUnit(snapshot, providerOverride, modelOverride = null)
        val effective = if (baseUrlOverride != null) {
            // Endpoint override scrubs prior secrets unconditionally (`BC-6`).
            base.update(newBaseUrl = baseUrlOverride, clearApiKey = true, newHeaders = emptyMap(), newOfficialProvider = false)
        } else {
            base
        }
        val trustedOfficial = baseUrlOverride == null &&
            officialRegistry.isOfficial(effective.providerId, effective.canonicalEndpoint, effective.wire)
        val resolvedKey = resolveSecretValue(effective.apiKey, trustedOfficial, fieldName = "apiKey")
        val resolvedHeaders = effective.headers.mapValues { (k, v) ->
            resolveSecretValue(v, trustedOfficial, fieldName = "header '$k'")
        }
        val models = fetcher.fetchModels(effective.canonicalEndpoint, resolvedKey, resolvedHeaders)
        return effective.canonicalEndpoint to models
    }

    /** Collects non-blank raw and resolved secret strings across [snapshot] for runtime redaction registration. */
    fun collectConfiguredSecrets(snapshot: ServerConfigSnapshot): Set<String> {
        val out = linkedSetOf<String>()
        fun collectUnit(u: EndpointCredentialUnit) {
            val trusted = officialRegistry.isOfficial(u.providerId, u.canonicalEndpoint, u.wire)
            u.apiKey?.takeIf { it.isNotBlank() }?.let { raw ->
                if (!EndpointCredentialUnit.containsEnvPlaceholder(raw)) out += raw
                runCatching { resolveSecretValue(raw, trusted, "apiKey") }.getOrNull()?.takeIf { it.isNotBlank() }?.let(out::add)
            }
            for ((k, raw) in u.headers) {
                if (raw.isBlank()) continue
                if (!EndpointCredentialUnit.containsEnvPlaceholder(raw)) out += raw
                runCatching { resolveSecretValue(raw, trusted, "header '$k'") }.getOrNull()?.takeIf { it.isNotBlank() }?.let(out::add)
            }
        }
        collectUnit(snapshot.activeEndpoint)
        snapshot.providers.values.forEach { collectUnit(it.toUnit()) }
        return out
    }

    private fun selectUnit(
        snapshot: ServerConfigSnapshot,
        providerOverride: String?,
        modelOverride: String?,
    ): EndpointCredentialUnit {
        val base = if (providerOverride.isNullOrBlank()) {
            snapshot.activeEndpoint
        } else {
            val key = asciiLowercase(providerOverride.trim())
            if (key == asciiLowercase(snapshot.activeEndpoint.providerId)) snapshot.activeEndpoint
            else snapshot.providers[key]?.toUnit()
                ?: throw NoSuchElementException("Unknown model provider '$providerOverride'.")
        }
        return if (modelOverride.isNullOrBlank()) base else base.update(newModel = modelOverride)
    }

    private fun resolveSecretValue(raw: String?, officialProvider: Boolean, fieldName: String): String {
        if (raw.isNullOrEmpty()) return ""
        if (!EndpointCredentialUnit.containsEnvPlaceholder(raw)) return raw
        if (!officialProvider) {
            throw IllegalArgumentException("Custom endpoint $fieldName must not interpolate {env:...}.")
        }
        return ENV_TOKEN.replace(raw) { match ->
            val envName = match.groupValues[1]
            envLookup(envName) ?: throw IllegalStateException("Missing environment variable '$envName' for $fieldName.")
        }
    }

    private companion object {
        val ENV_TOKEN = Regex("""\{env:([^}]+)\}""")
    }
}
