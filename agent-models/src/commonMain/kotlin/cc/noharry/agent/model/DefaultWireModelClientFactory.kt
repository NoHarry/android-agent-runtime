package cc.noharry.agent.model

import cc.noharry.agent.models.DecoratingHttpTransport
import cc.noharry.agent.models.ModelApi
import cc.noharry.agent.models.ModelAuth
import cc.noharry.agent.models.ModelClientConfig
import cc.noharry.agent.models.ModelClientRegistry
import cc.noharry.agent.models.extractValidatedHttpHost
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.transport.HttpTransport

/**
 * Built-in [WireModelClientFactory] backed by `:agent-models`'s wire adapters ([OpenAiModelClient],
 * [AnthropicModelClient], and [ModelClientRegistry]).
 *
 * Routes by explicit wire family (`openai-completions`, `chat_completions`, `openai-responses`, `responses`,
 * `anthropic-messages`, `messages`, etc.) as well as known provider IDs (`openai`, `anthropic`, `deepseek`,
 * `ollama`, etc.), injecting [WireModelClientSpec.headers] and supporting unauthenticated local servers.
 */
@ExperimentalAgentRuntimeApi
class DefaultWireModelClientFactory : WireModelClientFactory {
    override fun create(spec: WireModelClientSpec): ModelClient {
        val baseTransport = spec.transport ?: defaultModelHttpTransport()
        val resolvedApi = resolveWireApi(spec.providerWireName, spec.endpointWireName)
        val localHost = extractValidatedHttpHost(spec.baseUrl) in LOCAL_HOSTS
        val effectiveKeyProvider = buildKeyProvider(spec.apiKeyProvider, localHost)
        val transport = wrapTransport(baseTransport, spec.headers, localHost, spec.apiKeyProvider)
        return when (resolvedApi) {
            ModelApi.ANTHROPIC_MESSAGES -> AnthropicModelClient(
                apiKeyProvider = effectiveKeyProvider,
                model = spec.model,
                baseUrl = spec.baseUrl,
                stream = spec.stream,
                serverSideSearch = spec.serverSideSearch,
                searchCapability = spec.searchCapability,
                transport = transport,
                maxOutputTokens = spec.maxOutputTokens,
                reasoningEffort = spec.reasoningEffort,
            )
            ModelApi.OPENAI_COMPLETIONS -> OpenAiModelClient(
                apiKeyProvider = effectiveKeyProvider,
                model = spec.model,
                baseUrl = spec.baseUrl,
                stream = spec.stream,
                endpoint = "chat_completions",
                serverSideSearch = spec.serverSideSearch,
                searchCapability = spec.searchCapability,
                transport = transport,
                maxOutputTokens = spec.maxOutputTokens,
                reasoningEffort = spec.reasoningEffort,
            )
            ModelApi.OPENAI_RESPONSES -> OpenAiModelClient(
                apiKeyProvider = effectiveKeyProvider,
                model = spec.model,
                baseUrl = spec.baseUrl,
                stream = spec.stream,
                endpoint = "responses",
                serverSideSearch = spec.serverSideSearch,
                searchCapability = spec.searchCapability,
                transport = transport,
                maxOutputTokens = spec.maxOutputTokens,
                reasoningEffort = spec.reasoningEffort,
            )
            else -> createViaRegistry(spec, resolvedApi, baseTransport)
        }
    }

    private fun resolveWireApi(providerWireName: String, endpointWireName: String): String {
        val rawProvider = providerWireName.trim().lowercase()
        val rawEndpoint = endpointWireName.trim().lowercase()
        val normEndpoint = if (rawEndpoint.isNotEmpty()) ModelApi.normalize(rawEndpoint) else ""
        if (rawProvider == "openai") {
            return if (normEndpoint == ModelApi.OPENAI_RESPONSES) ModelApi.OPENAI_RESPONSES else ModelApi.OPENAI_COMPLETIONS
        }
        val normProvider = ModelApi.normalize(rawProvider)
        if (normProvider in ModelApi.KNOWN) return normProvider
        if (rawProvider == "ollama_anthropic") return ModelApi.ANTHROPIC_MESSAGES
        if (rawProvider == "ollama_responses") return ModelApi.OPENAI_RESPONSES
        val catalogProvider = ModelClientRegistry.default().findProvider(rawProvider)
            ?: throw IllegalArgumentException("Unsupported wire provider '$providerWireName'.")
        return if (normEndpoint in ModelApi.KNOWN) normEndpoint else catalogProvider.defaultApi
    }

    private fun createViaRegistry(spec: WireModelClientSpec, api: String, baseTransport: HttpTransport): ModelClient {
        val key = spec.apiKeyProvider()
        val auth = when {
            key.isBlank() -> ModelAuth.None
            api == ModelApi.GOOGLE_GENERATIVE_AI || api == ModelApi.GOOGLE_VERTEX || api == ModelApi.AZURE_OPENAI_RESPONSES ->
                ModelAuth.ApiKey(key)
            api == ModelApi.OPENAI_CODEX_RESPONSES -> ModelAuth.OpenAiCodexOAuth(key)
            else -> ModelAuth.Bearer(key)
        }
        val cfg = ModelClientConfig(
            providerId = api,
            model = spec.model,
            api = api,
            baseUrl = spec.baseUrl,
            auth = auth,
            headers = spec.headers,
            stream = spec.stream,
            serverSideSearch = spec.serverSideSearch,
            searchCapability = spec.searchCapability,
            maxOutputTokens = spec.maxOutputTokens,
            reasoningEffort = spec.reasoningEffort,
        )
        return ModelClientRegistry.default().createClient(cfg, transport = baseTransport)
    }

    private fun buildKeyProvider(raw: () -> String, allowBlankLocal: Boolean): () -> String =
        if (!allowBlankLocal) raw else { { raw().ifBlank { "local" } } }

    private fun wrapTransport(
        base: HttpTransport,
        headers: Map<String, String>,
        allowBlankLocal: Boolean,
        rawKeyProvider: () -> String,
    ): HttpTransport {
        if (headers.isEmpty() && !allowBlankLocal) return base
        return DecoratingHttpTransport(base) { req ->
            val merged = LinkedHashMap<String, String>(headers.size + req.headers.size)
            merged.putAll(headers)
            merged.putAll(req.headers)
            if (allowBlankLocal && rawKeyProvider().isBlank()) {
                merged.keys.removeAll { it.equals("Authorization", ignoreCase = true) || it.equals("x-api-key", ignoreCase = true) }
            }
            req.copy(headers = merged)
        }
    }

    private companion object {
        val LOCAL_HOSTS: Set<String> = setOf("localhost", "127.0.0.1", "::1")
    }
}
