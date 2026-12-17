package cc.noharry.agent.model

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.model.ServerSideSearchCapability
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow

/**
 * An OpenAI-format model service: Chat Completions, or the Responses API with `endpoint`. [serverSideSearch] is off unless
 * set: OpenAI accepts its search options only on some models (Chat Completions' `web_search_options` on the search
 * models) and refuses the request on the others.
 */
class OpenAiModelClient(
    private val apiKeyProvider: () -> String,
    private val transport: HttpTransport = defaultModelHttpTransport(),
) : ModelClient {
    @OptIn(ExperimentalAgentRuntimeApi::class)
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe()
    private var model: String = DEFAULT_OPENAI_MODEL
    private var baseUrl: String = DEFAULT_OPENAI_BASE_URL
    private var stream: Boolean = false
    private var endpointMode: OpenAiEndpointMode = OpenAiEndpointMode.CHAT_COMPLETIONS
    private var serverSideSearch: Boolean = false
    private var searchCapability: ServerSideSearchCapability = ServerSideSearchCapability.OPENAI_CHAT_OPTIONS
    private var maxOutputTokens: Int? = null
    private var reasoningEffort: String? = null

    /**
     * @param maxOutputTokens the output limit requests send (`max_completion_tokens` on OpenAI's own API, `max_tokens`
     * elsewhere, `max_output_tokens` on Responses); null sends the model's own limit where the runtime knows one
     * (DeepSeek's, by name), else none. A gateway that caps output lower than a model's own limit needs it set.
     */
    constructor(
        apiKeyProvider: () -> String,
        model: String,
        baseUrl: String = DEFAULT_OPENAI_BASE_URL,
        stream: Boolean = false,
        serverSideSearch: Boolean = false,
        searchCapability: ServerSideSearchCapability = ServerSideSearchCapability.OPENAI_CHAT_OPTIONS,
        transport: HttpTransport = defaultModelHttpTransport(),
        maxOutputTokens: Int? = null,
        reasoningEffort: String? = null,
    ) : this(apiKeyProvider, transport) {
        configure(model, baseUrl, stream, OpenAiEndpointMode.CHAT_COMPLETIONS, serverSideSearch, searchCapability, maxOutputTokens, reasoningEffort)
    }

    /** As above, on the endpoint named by [endpoint] (`chat_completions` or `responses`). */
    constructor(
        apiKeyProvider: () -> String,
        model: String,
        baseUrl: String = DEFAULT_OPENAI_BASE_URL,
        stream: Boolean = false,
        endpoint: String,
        serverSideSearch: Boolean = false,
        searchCapability: ServerSideSearchCapability = ServerSideSearchCapability.OPENAI_RESPONSES_TOOL,
        transport: HttpTransport = defaultModelHttpTransport(),
        maxOutputTokens: Int? = null,
        reasoningEffort: String? = null,
    ) : this(apiKeyProvider, transport) {
        configure(model, baseUrl, stream, OpenAiEndpointMode.from(endpoint), serverSideSearch, searchCapability, maxOutputTokens, reasoningEffort)
    }

    private fun configure(
        model: String,
        baseUrl: String,
        stream: Boolean,
        endpointMode: OpenAiEndpointMode,
        serverSideSearch: Boolean,
        searchCapability: ServerSideSearchCapability,
        maxOutputTokens: Int?,
        reasoningEffort: String?,
    ) {
        require(model.isNotBlank()) { "OpenAI model must not be blank." }
        require(maxOutputTokens == null || maxOutputTokens > 0) { "OpenAI max output tokens must be positive." }
        require(baseUrl.isNotBlank()) { "OpenAI base URL must not be blank." }
        this.model = model
        this.baseUrl = baseUrl
        this.stream = stream
        this.endpointMode = endpointMode
        this.serverSideSearch = serverSideSearch
        this.searchCapability = searchCapability
        this.maxOutputTokens = maxOutputTokens
        this.reasoningEffort = reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }
    }

    override fun supportsImageInput(model: ModelRef?): Boolean {
        val selected = model?.modelId?.takeIf { it.isNotBlank() } ?: this.model
        val normalized = selected.lowercase()
        if (isDeepSeekModel(normalized)) return "deepseek-v4" in normalized || "deepseek-flash" in normalized
        return !normalized.startsWith("gpt-3.5") &&
            normalized != "gpt-4" && !normalized.startsWith("gpt-4-0613") && !normalized.startsWith("gpt-4-0314")
    }

    /**
     * The endpoint, the model id, the output limit as the body names it, the server-side search setting, streaming and
     * the fields the request's variant sends as this SDK maps it: `openai-chat model=… max_tokens=… search=… stream=…
     * variant={…}`, or `openai-responses …`.
     */
    @ExperimentalAgentRuntimeApi
    override fun wireProfile(request: ModelRequest): String {
        val effectiveModel = request.modelRef?.modelId?.takeIf { it.isNotBlank() } ?: model
        val effectiveEffort = request.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() } ?: reasoningEffort
        return when (endpointMode) {
            OpenAiEndpointMode.RESPONSES ->
                openAiResponsesWireProfile(baseUrl, effectiveModel, request, stream, serverSideSearch, searchCapability, maxOutputTokens, effectiveEffort)
            OpenAiEndpointMode.CHAT_COMPLETIONS ->
                openAiWireProfile(baseUrl, effectiveModel, request, stream, serverSideSearch, searchCapability, maxOutputTokens, effectiveEffort)
        }
    }

    @OptIn(ExperimentalAgentRuntimeApi::class)
    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        val apiKey = requireProviderApiKey(OPENAI_PROVIDER_NAME, apiKeyProvider)
        val effectiveModel = request.modelRef?.modelId?.takeIf { it.isNotBlank() } ?: model
        val effectiveEffort = request.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() } ?: reasoningEffort
        val responses = endpointMode == OpenAiEndpointMode.RESPONSES
        val httpRequest = if (responses) {
            openAiResponsesRequest(
                apiKey, baseUrl, effectiveModel, request, stream, serverSideSearch, searchCapability, maxOutputTokens, effectiveEffort,
            )
        } else {
            openAiRequest(
                apiKey, baseUrl, effectiveModel, request, stream, serverSideSearch, searchCapability, maxOutputTokens, effectiveEffort,
            )
        }
        if (stream) {
            val source = streamProviderRequest(OPENAI_PROVIDER_NAME, transport, httpRequest)
            val events = if (responses) openAiResponsesStreamEvents(source) else openAiStreamEvents(source)
            events.collect { emit(it) }
        } else {
            val response = executeProviderRequest(OPENAI_PROVIDER_NAME, transport, httpRequest)
            val events = if (responses) openAiResponsesEvents(response) else openAiEvents(response)
            for (event in events) emit(event)
        }
        emit(ModelEvent.Completed)
    }
}

class AnthropicModelClient(
    private val apiKeyProvider: () -> String,
    private val transport: HttpTransport = defaultModelHttpTransport(),
) : ModelClient {
    @OptIn(ExperimentalAgentRuntimeApi::class)
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe()
    private var model: String = DEFAULT_ANTHROPIC_MODEL
    private var baseUrl: String = DEFAULT_ANTHROPIC_BASE_URL
    private var stream: Boolean = false
    private var serverSideSearch: Boolean = true
    private var searchCapability: ServerSideSearchCapability = ServerSideSearchCapability.ANTHROPIC_SERVER_TOOL
    private var promptCaching: Boolean = true
    private var maxOutputTokens: Int? = null
    private var reasoningEffort: String? = null

    /**
     * @param promptCaching asks the API to cache the request's prefix (a top-level `cache_control`). Claude caches only
     * what a request marks; DeepSeek and other compatible services cache on their own and may not take the field, so it
     * is on only for Anthropic's own API unless set.
     * @param serverSideSearch adds Anthropic's web search server tool; on only for Anthropic's own API unless set, since
     * compatible services do not know it. A request whose tools already have a `web_search` leaves it out.
     * @param maxOutputTokens the `max_tokens` requests send, which the Messages API requires; null takes the model's own
     * limit where the runtime knows one (DeepSeek's), else 16000, with an older Claude's thinking budget on top. Set,
     * it is raised only as far as a thinking budget needs room for an answer. Long answers want `stream = true`.
     */
    constructor(
        apiKeyProvider: () -> String,
        model: String,
        baseUrl: String = DEFAULT_ANTHROPIC_BASE_URL,
        stream: Boolean = false,
        serverSideSearch: Boolean = isAnthropicApi(baseUrl),
        searchCapability: ServerSideSearchCapability = ServerSideSearchCapability.ANTHROPIC_SERVER_TOOL,
        transport: HttpTransport = defaultModelHttpTransport(),
        promptCaching: Boolean = isAnthropicApi(baseUrl),
        maxOutputTokens: Int? = null,
        reasoningEffort: String? = null,
    ) : this(apiKeyProvider, transport) {
        require(model.isNotBlank()) { "Anthropic model must not be blank." }
        require(maxOutputTokens == null || maxOutputTokens > 0) { "Anthropic max output tokens must be positive." }
        require(baseUrl.isNotBlank()) { "Anthropic base URL must not be blank." }
        this.model = model
        this.baseUrl = baseUrl
        this.stream = stream
        this.serverSideSearch = serverSideSearch
        this.searchCapability = searchCapability
        this.promptCaching = promptCaching
        this.maxOutputTokens = maxOutputTokens
        this.reasoningEffort = reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** DeepSeek, known by its model's name or by its own endpoint (a model behind another name), may write DSML. */
    private fun writesDsml(model: String): Boolean = isDeepSeekModel(model) || baseUrl.contains("deepseek.com", ignoreCase = true)

    /**
     * The model id, this request's `max_tokens`, the server-side search setting, prompt caching, streaming and the
     * thinking fields the request's variant sends as this SDK maps it: `anthropic model=… max_tokens=… search=… cache=…
     * stream=… variant={…}`.
     */
    @ExperimentalAgentRuntimeApi
    override fun wireProfile(request: ModelRequest): String {
        val effectiveModel = request.modelRef?.modelId?.takeIf { it.isNotBlank() } ?: model
        val effectiveEffort = request.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() } ?: reasoningEffort
        return anthropicWireProfile(effectiveModel, request, stream, serverSideSearch, searchCapability, promptCaching, maxOutputTokens, effectiveEffort)
    }

    @OptIn(ExperimentalAgentRuntimeApi::class)
    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        val apiKey = requireProviderApiKey(ANTHROPIC_PROVIDER_NAME, apiKeyProvider)
        val effectiveModel = request.modelRef?.modelId?.takeIf { it.isNotBlank() } ?: model
        val effectiveEffort = request.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() } ?: reasoningEffort
        if (stream) {
            anthropicStreamEvents(
                textToolCalls = writesDsml(effectiveModel),
                events = streamProviderRequest(
                    ANTHROPIC_PROVIDER_NAME,
                    transport,
                    anthropicRequest(
                        apiKey,
                        baseUrl,
                        effectiveModel,
                        request,
                        stream = true,
                        serverSideSearch = serverSideSearch,
                        searchCapability = searchCapability,
                        promptCaching = promptCaching,
                        maxOutputTokens = maxOutputTokens,
                        reasoningEffort = effectiveEffort,
                    ),
                ),
            ).collect { emit(it) }
        } else {
            val events = anthropicEvents(
                textToolCalls = writesDsml(effectiveModel),
                response = executeProviderRequest(
                    ANTHROPIC_PROVIDER_NAME,
                    transport,
                    anthropicRequest(
                        apiKey,
                        baseUrl,
                        effectiveModel,
                        request,
                        serverSideSearch = serverSideSearch,
                        searchCapability = searchCapability,
                        promptCaching = promptCaching,
                        maxOutputTokens = maxOutputTokens,
                        reasoningEffort = effectiveEffort,
                    ),
                ),
            )
            for (event in events) {
                emit(event)
            }
        }
        emit(ModelEvent.Completed)
    }
}

private const val DEFAULT_OPENAI_MODEL = "gpt-4o-mini"
private const val DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/v1"
private const val DEFAULT_ANTHROPIC_MODEL = "claude-haiku-5-5"
private const val DEFAULT_ANTHROPIC_BASE_URL = "https://api.anthropic.com/v1"

private fun isAnthropicApi(baseUrl: String): Boolean =
    parseUrlAuthority(baseUrl)?.host == "api.anthropic.com"
private const val ANTHROPIC_PROVIDER_NAME = "Anthropic"

internal enum class OpenAiEndpointMode(val wireName: String) {
    CHAT_COMPLETIONS("chat_completions"),
    RESPONSES("responses"),
    ;

    companion object {
        fun from(value: String): OpenAiEndpointMode =
            entries.firstOrNull { it.wireName == value.trim().lowercase() } ?: CHAT_COMPLETIONS
    }
}
