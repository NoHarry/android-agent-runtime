package cc.noharry.agent.models

import cc.noharry.agent.model.AnthropicModelClient
import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.model.ServerSideSearchCapability
import cc.noharry.agent.models.wire.AzureOpenAiModelClient
import cc.noharry.agent.models.wire.BedrockConverseModelClient
import cc.noharry.agent.models.wire.GoogleGenerativeAiModelClient
import cc.noharry.agent.models.wire.MistralModelClient
import cc.noharry.agent.models.wire.OpenAiCodexModelClient
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.transport.HttpTransport

/** Pluggable wire API factory allowing hosts or plugins to register custom wire protocols into [ModelClientRegistry]. */
fun interface ModelApiAdapter {
    fun create(
        connection: ResolvedModelConnection,
        config: ModelClientConfig,
        transport: HttpTransport,
    ): ModelClient
}

/**
 * Multiplatform model adapter registry (JVM, Android, iOS) combining all built-in `pi-ai` wire APIs
 * and provider specs with runtime extensibility and strict host-scoped credential isolation.
 */
class ModelClientRegistry private constructor(
    initialProviders: List<ModelProviderSpec>,
    initialAdapters: Map<String, ModelApiAdapter>,
) {
    private val providers = initialProviders.associateByTo(LinkedHashMap()) { it.id.lowercase() }
    private val adapters = LinkedHashMap(initialAdapters)

    fun listProviders(): List<ModelProviderSpec> = providers.values.toList()

    fun findProvider(providerIdOrAlias: String): ModelProviderSpec? =
        providers[providerIdOrAlias.trim().lowercase()]
            ?: providers.values.firstOrNull { it.matchesName(providerIdOrAlias) }

    fun registerProvider(spec: ModelProviderSpec) {
        providers[spec.id.lowercase()] = spec
    }

    fun registerApi(apiId: String, adapter: ModelApiAdapter) {
        adapters[ModelApi.normalize(apiId)] = adapter
    }

    fun supportedApis(): Set<String> = adapters.keys.toSet()

    /**
     * Resolves endpoint URL, wire API, headers, and host-scoped credentials for [config] without
     * ever leaking one provider's implicit environment variable to another provider or custom host.
     */
    fun resolve(
        config: ModelClientConfig,
        envLookup: (String) -> String? = { null },
    ): ResolvedModelConnection {
        val provider = findProvider(config.providerId)
        val api = resolveApi(config, provider)
        require(provider == null || api !in ModelApi.KNOWN || api in provider.supportedApis) {
            "Provider '${config.providerId}' does not support wire API '$api'."
        }
        val region = resolveRegion(config, api, envLookup)
        val endpointSpec = provider?.endpointFor(api, region)
        val baseUrl = resolveBaseUrl(config, api, endpointSpec, region, envLookup)
        val localOllama = provider?.id == "ollama" &&
            extractValidatedHttpHost(baseUrl) in setOf("localhost", "127.0.0.1", "::1")
        if (config.auth == null && config.apiKeyEnv.isNullOrBlank() && !localOllama) {
            check(provider?.ownsUrl(baseUrl) == true) {
                "Unapproved origin for provider '${config.providerId}'. Supply explicit auth or apiKeyEnv."
            }
        }
        val effectiveRegion = if (api == ModelApi.GOOGLE_VERTEX) {
            GoogleGenerativeAiModelClient.validateVertexBaseUrl(baseUrl)
        } else region
        val auth = resolveAuth(config, provider, api, localOllama, effectiveRegion, envLookup)
        val headers = LinkedHashMap<String, String>()
        provider?.defaultHeaders?.let { headers.putAll(it) }
        endpointSpec?.headers?.let { headers.putAll(it) }
        headers.putAll(config.headers)
        return ResolvedModelConnection(provider, api, baseUrl, config.model, auth, headers, effectiveRegion)
    }

    fun createClient(
        config: ModelClientConfig,
        transport: HttpTransport = defaultAgentModelsHttpTransport(),
        envLookup: (String) -> String? = { null },
    ): ModelClient {
        val resolved = resolve(config, envLookup)
        val adapter = adapters[resolved.api]
            ?: throw IllegalArgumentException("Unsupported model wire API '${resolved.api}'. Registered: ${adapters.keys.sorted()}")
        return adapter.create(resolved, config, transport)
    }

    private fun resolveApi(config: ModelClientConfig, provider: ModelProviderSpec?): String {
        config.api?.takeIf { it.isNotBlank() }?.let { return ModelApi.normalize(it) }
        return when (val id = config.providerId.trim().lowercase()) {
            in ModelApi.KNOWN -> id
            "ollama_anthropic" -> ModelApi.ANTHROPIC_MESSAGES
            "ollama_responses" -> ModelApi.OPENAI_RESPONSES
            else -> provider?.defaultApi ?: ModelApi.normalize(config.providerId)
        }
    }

    private fun resolveRegion(config: ModelClientConfig, api: String, env: (String) -> String?): String? {
        val region = config.region?.trim()?.ifEmpty { null }
        return when (api) {
            ModelApi.BEDROCK_CONVERSE_STREAM -> resolveBedrockRegion(region, config.auth, env)
            ModelApi.GOOGLE_VERTEX -> if (!config.baseUrl.isNullOrBlank()) null else {
                config.vertexLocation?.trim()?.ifEmpty { null }
                    ?: region ?: env("GOOGLE_CLOUD_LOCATION")?.trim()?.ifEmpty { null } ?: "global"
            }
            else -> region
        }
    }

    private fun resolveBaseUrl(
        config: ModelClientConfig,
        api: String,
        endpointSpec: ProviderEndpointSpec?,
        region: String?,
        envLookup: (String) -> String?,
    ): String {
        val explicit = config.baseUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) {
            requireNotNull(extractValidatedHttpHost(explicit)) { "Invalid HTTP(S) baseUrl." }
            return explicit.trimEnd('/')
        }
        if (api == ModelApi.GOOGLE_VERTEX) {
            val project = config.vertexProject?.takeIf { it.isNotBlank() }
                ?: envLookup("GOOGLE_CLOUD_PROJECT")
                ?: envLookup("GCLOUD_PROJECT")
                ?: throw IllegalStateException("Google Vertex AI requires vertexProject or GOOGLE_CLOUD_PROJECT.")
            return GoogleGenerativeAiModelClient.vertexBaseUrl(project, checkNotNull(region))
        }
        if (api == ModelApi.BEDROCK_CONVERSE_STREAM) {
            return BedrockConverseModelClient.defaultBedrockBaseUrl(checkNotNull(region))
        }
        return endpointSpec?.baseUrl?.trimEnd('/')
            ?: throw IllegalStateException("No default baseUrl for provider '${config.providerId}' (api='$api'). Supply baseUrl explicitly.")
    }

    private fun resolveAuth(
        config: ModelClientConfig,
        provider: ModelProviderSpec?,
        api: String,
        localOllama: Boolean,
        region: String?,
        envLookup: (String) -> String?,
    ): ModelAuth {
        config.auth?.let {
            return if (it is ModelAuth.AwsSigV4 && api == ModelApi.BEDROCK_CONVERSE_STREAM) {
                it.copy(region = checkNotNull(region))
            } else it
        }
        val explicitEnv = config.apiKeyEnv?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitEnv != null) {
            val value = envLookup(explicitEnv)?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("API key env var '$explicitEnv' is not set for provider '${config.providerId}'.")
            return wrapRawCredential(value, provider?.authScheme, api)
        }
        if (localOllama) return ModelAuth.None
        return resolveImplicitProviderAuth(checkNotNull(provider), api, region, envLookup)
    }

    private fun resolveImplicitProviderAuth(
        provider: ModelProviderSpec,
        api: String,
        region: String?,
        envLookup: (String) -> String?,
    ): ModelAuth {
        if (provider.authScheme == ProviderAuthScheme.AWS_BEDROCK) {
            envLookup("AWS_BEARER_TOKEN_BEDROCK")?.takeIf { it.isNotBlank() }?.let { return ModelAuth.Bearer(it) }
            val access = envLookup("AWS_ACCESS_KEY_ID")?.takeIf { it.isNotBlank() }
            val secret = envLookup("AWS_SECRET_ACCESS_KEY")?.takeIf { it.isNotBlank() }
            if (access != null && secret != null) {
                return ModelAuth.AwsSigV4(
                    accessKeyId = access,
                    secretAccessKey = secret,
                    sessionToken = envLookup("AWS_SESSION_TOKEN")?.takeIf { it.isNotBlank() },
                    region = checkNotNull(region),
                )
            }
            throw IllegalStateException("Missing AWS Bedrock credentials (set AWS_BEARER_TOKEN_BEDROCK or AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY).")
        }
        for (envName in provider.envVars) {
            val value = envLookup(envName)?.takeIf { it.isNotBlank() } ?: continue
            if (provider.id == "anthropic" && envName in setOf("ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_OAUTH_TOKEN")) {
                return ModelAuth.Bearer(value)
            }
            return wrapRawCredential(value, provider.authScheme, api)
        }
        if (!provider.requiresApiKey) return ModelAuth.None
        val hint = provider.envVars.joinToString(" / ").ifEmpty { "explicit auth" }
        throw IllegalStateException("Missing credentials for provider '${provider.id}'. Set $hint or pass explicit auth/apiKeyEnv.")
    }

    private fun wrapRawCredential(value: String, scheme: ProviderAuthScheme?, api: String): ModelAuth = when {
        api == ModelApi.OPENAI_CODEX_RESPONSES || scheme == ProviderAuthScheme.OPENAI_CODEX_OAUTH -> ModelAuth.OpenAiCodexOAuth(value)
        scheme == ProviderAuthScheme.GOOGLE_API_KEY || scheme == ProviderAuthScheme.GOOGLE_VERTEX ||
            scheme == ProviderAuthScheme.AZURE_API_KEY ||
            scheme == ProviderAuthScheme.ANTHROPIC_API_KEY -> ModelAuth.ApiKey(value)
        else -> ModelAuth.Bearer(value)
    }

    companion object {
        fun default(): ModelClientRegistry = ModelClientRegistry(
            initialProviders = ModelProviderCatalog.builtIn,
            initialAdapters = defaultAdapters(),
        )

        private fun defaultAdapters(): Map<String, ModelApiAdapter> = mapOf(
            ModelApi.OPENAI_COMPLETIONS to ModelApiAdapter { conn, cfg, http ->
                when (conn.provider?.id) {
                    "azure" -> buildAzureClient(conn, cfg, http)
                    "mistral" -> buildMistralClient(conn, cfg, http)
                    else -> buildOpenAiClient(conn, cfg, http, "chat_completions")
                }
            },
            ModelApi.OPENAI_RESPONSES to ModelApiAdapter { conn, cfg, http ->
                if (conn.provider?.id == "azure") buildAzureClient(conn, cfg, http)
                else buildOpenAiClient(conn, cfg, http, "responses")
            },
            ModelApi.ANTHROPIC_MESSAGES to ModelApiAdapter { conn, cfg, http -> buildAnthropicClient(conn, cfg, http) },
            ModelApi.GOOGLE_GENERATIVE_AI to ModelApiAdapter { conn, cfg, http -> buildGoogleClient(conn, cfg, http, isVertex = false) },
            ModelApi.GOOGLE_VERTEX to ModelApiAdapter { conn, cfg, http -> buildGoogleClient(conn, cfg, http, isVertex = true) },
            ModelApi.AZURE_OPENAI_RESPONSES to ModelApiAdapter { conn, cfg, http -> buildAzureClient(conn, cfg, http) },
            ModelApi.OPENAI_CODEX_RESPONSES to ModelApiAdapter { conn, cfg, http -> buildCodexClient(conn, cfg, http) },
            ModelApi.MISTRAL_CONVERSATIONS to ModelApiAdapter { conn, cfg, http -> buildMistralClient(conn, cfg, http) },
            ModelApi.BEDROCK_CONVERSE_STREAM to ModelApiAdapter { conn, cfg, http -> buildBedrockClient(conn, cfg, http) },
        )

        private fun buildOpenAiClient(
            conn: ResolvedModelConnection,
            cfg: ModelClientConfig,
            http: HttpTransport,
            endpoint: String,
        ): ModelClient {
            val wrapped = runtimeTransport(http, conn)
            val searchCap = cfg.searchCapability ?: if (endpoint == "responses") {
                ServerSideSearchCapability.OPENAI_RESPONSES_TOOL
            } else {
                ServerSideSearchCapability.OPENAI_CHAT_OPTIONS
            }
            return OpenAiModelClient(
                apiKeyProvider = { runtimeToken(conn.auth) },
                model = conn.model,
                baseUrl = conn.baseUrl,
                stream = cfg.stream,
                endpoint = endpoint,
                serverSideSearch = cfg.serverSideSearch,
                searchCapability = searchCap,
                transport = wrapped,
                maxOutputTokens = cfg.maxOutputTokens,
                reasoningEffort = cfg.reasoningEffort,
            )
        }

        private fun buildAnthropicClient(conn: ResolvedModelConnection, cfg: ModelClientConfig, http: HttpTransport): ModelClient {
            val transport = runtimeTransport(http, conn, anthropic = true)
            val host = extractValidatedHttpHost(conn.baseUrl)
            return AnthropicModelClient(
                apiKeyProvider = { runtimeToken(conn.auth) },
                model = conn.model,
                baseUrl = conn.baseUrl,
                stream = cfg.stream,
                serverSideSearch = cfg.serverSideSearch,
                searchCapability = cfg.searchCapability ?: ServerSideSearchCapability.ANTHROPIC_SERVER_TOOL,
                transport = transport,
                promptCaching = cfg.promptCaching ?: (host == "api.anthropic.com" || host == "ollama.com"),
                maxOutputTokens = cfg.maxOutputTokens,
                reasoningEffort = cfg.reasoningEffort,
            )
        }

        private fun buildGoogleClient(conn: ResolvedModelConnection, cfg: ModelClientConfig, http: HttpTransport, isVertex: Boolean): ModelClient =
            GoogleGenerativeAiModelClient(
                model = conn.model,
                baseUrl = conn.baseUrl,
                auth = conn.auth,
                stream = cfg.stream,
                maxOutputTokens = cfg.maxOutputTokens,
                extraHeaders = conn.headers,
                transport = http,
                isVertex = isVertex,
                reasoningEffort = cfg.reasoningEffort,
            )

        private fun buildAzureClient(conn: ResolvedModelConnection, cfg: ModelClientConfig, http: HttpTransport): ModelClient =
            AzureOpenAiModelClient(
                model = conn.model,
                baseUrl = conn.baseUrl,
                auth = conn.auth,
                useResponsesApi = conn.api != ModelApi.OPENAI_COMPLETIONS,
                apiVersion = cfg.azureApiVersion,
                deployment = cfg.azureDeployment,
                stream = cfg.stream,
                maxOutputTokens = cfg.maxOutputTokens,
                extraHeaders = conn.headers,
                transport = http,
                reasoningEffort = cfg.reasoningEffort,
            )

        private fun buildCodexClient(conn: ResolvedModelConnection, cfg: ModelClientConfig, http: HttpTransport): ModelClient {
            val codexAuth = conn.auth as? ModelAuth.OpenAiCodexOAuth
                ?: ModelAuth.OpenAiCodexOAuth(rawToken(conn.auth))
            return OpenAiCodexModelClient(
                model = conn.model,
                baseUrl = conn.baseUrl,
                auth = codexAuth,
                stream = cfg.stream,
                maxOutputTokens = cfg.maxOutputTokens,
                extraHeaders = conn.headers,
                transport = http,
                reasoningEffort = cfg.reasoningEffort,
            )
        }

        private fun buildMistralClient(conn: ResolvedModelConnection, cfg: ModelClientConfig, http: HttpTransport): ModelClient =
            MistralModelClient(
                apiKey = rawToken(conn.auth),
                model = conn.model,
                baseUrl = conn.baseUrl,
                stream = cfg.stream,
                maxOutputTokens = cfg.maxOutputTokens,
                reasoningEffort = cfg.reasoningEffort,
                extraHeaders = conn.headers,
                transport = http,
            )

        private fun buildBedrockClient(conn: ResolvedModelConnection, cfg: ModelClientConfig, http: HttpTransport): ModelClient =
            BedrockConverseModelClient(
                model = conn.model,
                region = checkNotNull(conn.region),
                baseUrl = conn.baseUrl,
                auth = conn.auth,
                stream = cfg.stream,
                maxOutputTokens = cfg.maxOutputTokens,
                promptCaching = cfg.promptCaching == true,
                extraHeaders = conn.headers,
                transport = http,
            )

        // The runtime clients require a non-blank key even for unauthenticated local servers.
        private fun runtimeToken(auth: ModelAuth): String =
            if (auth == ModelAuth.None) "local" else rawToken(auth)

        private fun runtimeTransport(
            http: HttpTransport,
            conn: ResolvedModelConnection,
            anthropic: Boolean = false,
        ): HttpTransport = DecoratingHttpTransport(http) { req ->
            val headers = (conn.headers + req.headers).toMutableMap()
            if (conn.auth == ModelAuth.None) {
                headers.keys.removeAll { it.equals("Authorization", true) || it.equals("x-api-key", true) }
            } else if (anthropic && conn.auth is ModelAuth.Bearer) {
                headers.keys.removeAll { it.equals("x-api-key", true) }
                headers["Authorization"] = "Bearer ${conn.auth.token}"
            }
            req.copy(headers = headers)
        }

        private fun rawToken(auth: ModelAuth): String = when (auth) {
            is ModelAuth.ApiKey -> auth.value
            is ModelAuth.Bearer -> auth.token
            is ModelAuth.OpenAiCodexOAuth -> auth.accessToken
            else -> ""
        }
    }
}

/** Shared default [ModelClientRegistry] singleton for one-line client creation across JVM, Android, and iOS. */
object ModelClients {
    private val defaultRegistry: ModelClientRegistry = ModelClientRegistry.default()

    fun providers(): List<ModelProviderSpec> = defaultRegistry.listProviders()
    fun provider(idOrAlias: String): ModelProviderSpec? = defaultRegistry.findProvider(idOrAlias)
    fun supportedApis(): Set<String> = defaultRegistry.supportedApis()

    fun resolve(config: ModelClientConfig, envLookup: (String) -> String? = { null }): ResolvedModelConnection =
        defaultRegistry.resolve(config, envLookup)

    fun create(
        config: ModelClientConfig,
        transport: HttpTransport = defaultAgentModelsHttpTransport(),
        envLookup: (String) -> String? = { null },
    ): ModelClient = defaultRegistry.createClient(config, transport, envLookup)
}
